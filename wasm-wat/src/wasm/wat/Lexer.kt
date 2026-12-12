package io.heapy.kwasm.wat

/**
 * S-expression tokenizer for the WebAssembly text format.
 *
 * Handles parentheses, string literals, line/inline comments, identifiers,
 * reserved tokens, and numeric literals. The tokenizer is used by [SexprReader]
 * to build a tree of [Sexpr] nodes that the module composer walks.
 */
public class WatLexer(private val src: String) {
    private var pos: Int = 0
    public val tokens: List<Token> = run { tokenize() }

    private fun tokenize(): List<Token> {
        val out = ArrayList<Token>()
        while (pos < src.length) {
            val c = src[pos]
            when {
                c == ' ' || c == '\t' || c == '\r' || c == '\n' -> pos++
                c == ';' && pos + 1 < src.length && src[pos + 1] == ';' -> {
                    // line comment
                    while (pos < src.length && src[pos] != '\n') pos++
                }
                c == '(' && pos + 1 < src.length && src[pos + 1] == ';' -> {
                    // block comment (nestable)
                    var depth = 1
                    pos += 2
                    while (pos < src.length && depth > 0) {
                        if (src[pos] == '(' && pos + 1 < src.length && src[pos + 1] == ';') { depth++; pos += 2 }
                        else if (src[pos] == ';' && pos + 1 < src.length && src[pos + 1] == ')') { depth--; pos += 2 }
                        else pos++
                    }
                    if (depth != 0) throw WatException("unclosed block comment")
                }
                c == '(' -> { out.add(Token.LParen(pos)); pos++ }
                c == ')' -> { out.add(Token.RParen(pos)); pos++ }
                c == '$' && src.getOrNull(pos + 1) == '"' -> {
                    val start = pos++
                    val literal = readString()
                    val name = Sexpr.Str(literal).name()
                    if (name.isEmpty()) throw WatException("empty identifier at $start")
                    out.add(Token.Atom(start, "$" + name))
                }
                c == '"' -> out.add(readString())
                c == ';' -> throw WatException("unexpected ';' at $pos")
                else -> {
                    val start = pos
                    while (pos < src.length) {
                        val cc = src[pos]
                        if (cc == ' ' || cc == '\t' || cc == '\r' || cc == '\n' ||
                            cc == '(' || cc == ')' || cc == '"'
                        ) break
                        if (cc == ';') break
                        pos++
                    }
                    if (c == '$' && pos == start + 1) throw WatException("empty identifier at $start")
                    out.add(Token.Atom(start, src.substring(start, pos)))
                }
            }
        }
        return out
    }

    private fun readString(): Token.Str {
        val start = pos++
        val bytes = BinaryWriter()
        while (pos < src.length) {
            when (src[pos]) {
                '"' -> {
                    pos++
                    return Token.Str(start, bytes.toByteArray())
                }
                '\\' -> {
                    val escape = pos++
                    val c = src.getOrNull(pos++) ?: throw WatException("incomplete escape at $escape")
                    when (c) {
                        'n' -> bytes.writeByte(10)
                        't' -> bytes.writeByte(9)
                        'r' -> bytes.writeByte(13)
                        '"', '\'', '\\' -> bytes.writeByte(c.code)
                        'u' -> bytes.writeBytes(readUnicodeEscape(escape).encodeToByteArray())
                        else -> {
                            val hi = c.digitToIntOrNull(16)
                            val lo = src.getOrNull(pos)?.digitToIntOrNull(16)
                            if (hi == null || lo == null) throw WatException("invalid byte escape at $escape")
                            bytes.writeByte((hi shl 4) or lo)
                            pos++
                        }
                    }
                }
                else -> {
                    val begin = pos
                    while (pos < src.length && src[pos] != '"' && src[pos] != '\\') {
                        if (src[pos].code < 32 || src[pos].code == 127) {
                            throw WatException("control character in string at $pos")
                        }
                        pos++
                    }
                    bytes.writeBytes(src.encodeToByteArray(begin, pos))
                }
            }
        }
        throw WatException("unclosed string at $start")
    }

    private fun readUnicodeEscape(start: Int): String {
        if (src.getOrNull(pos++) != '{') throw WatException("expected '{' at $start")
        val end = src.indexOf('}', pos)
        if (end < 0) throw WatException("unclosed Unicode escape at $start")
        val hex = src.substring(pos, end)
        pos = end + 1
        val code = hex.replace("_", "").toIntOrNull(16)
        if (code == null || code !in 0..0x10ffff || code in 0xd800..0xdfff ||
            hex.startsWith('_') || hex.endsWith('_') || "__" in hex || hex.startsWith('+') || hex.startsWith('-')
        ) {
            throw WatException("invalid Unicode escape at $start")
        }
        if (code <= 0xffff) return code.toChar().toString()
        val bits = code - 0x10000
        return (0xd800 + (bits shr 10)).toChar().toString() + (0xdc00 + (bits and 0x3ff)).toChar()
    }
}

public sealed class Token {
    public abstract val pos: Int
    public data class LParen(override val pos: Int) : Token()
    public data class RParen(override val pos: Int) : Token()
    public data class Str(override val pos: Int, public val value: String) : Token() {
        // Data strings can contain arbitrary bytes, including invalid UTF-8.
        internal var rawBytes: ByteArray? = null
            private set

        internal constructor(pos: Int, bytes: ByteArray) : this(pos, bytes.decodeToString()) {
            rawBytes = bytes
        }
    }
    public data class Atom(override val pos: Int, public val text: String) : Token()
}

/** Either an atom or a nested list. */
public sealed class Sexpr {
    public abstract val pos: Int
    public data class Sym(override val pos: Int, public val text: String) : Sexpr()
    public data class Str(override val pos: Int, public val value: String) : Sexpr() {
        private var rawBytes: ByteArray? = null

        internal constructor(token: Token.Str) : this(token.pos, token.value) {
            rawBytes = token.rawBytes
        }

        internal fun bytes(): ByteArray = rawBytes ?: value.encodeToByteArray()

        internal fun name(): String {
            if (!bytes().contentEquals(value.encodeToByteArray())) throw WatException("invalid UTF-8 name at $pos")
            return value
        }
    }
    public data class Node(override val pos: Int, public val items: kotlin.collections.List<Sexpr>) : Sexpr()
}

/** Reads a flat token stream into an [Sexpr] tree. */
public class SexprReader(tokens: List<Token>) {
    private val it = tokens.iterator()
    private var current: Token? = null

    init { if (it.hasNext()) current = it.next() }

    public fun readAll(): List<Sexpr> {
        val out = ArrayList<Sexpr>()
        while (current != null) {
            val e = readOne() ?: break
            out.add(e)
        }
        return out
    }

    private fun readOne(): Sexpr? {
        val tok = current ?: return null
        return when (tok) {
            is Token.LParen -> {
                val startPos = tok.pos
                advance()
                val items = ArrayList<Sexpr>()
                while (current != null && current !is Token.RParen) {
                    val child = readOne() ?: break
                    items.add(child)
                }
                if (current is Token.RParen) advance()
                else throw WatException("unclosed list at $startPos")
                Sexpr.Node(startPos, items)
            }
            is Token.RParen -> { advance(); throw WatException("unexpected ')' at ${tok.pos}") }
            is Token.Atom -> { advance(); Sexpr.Sym(tok.pos, tok.text) }
            is Token.Str -> { advance(); Sexpr.Str(tok) }
        }
    }

    private fun advance() { current = if (it.hasNext()) it.next() else null }
}

public class WatException(message: String) : RuntimeException(message)
