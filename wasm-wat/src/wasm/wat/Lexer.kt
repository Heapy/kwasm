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
                c == ';' && src.getOrNull(pos + 1) == ';' -> skipLineComment()
                c == '(' && src.getOrNull(pos + 1) == ';' -> skipBlockComment()
                c == '(' && src.getOrNull(pos + 1) == '@' -> skipAnnotation()
                c == '(' -> { out.add(Token.LParen(pos)); pos++ }
                c == ')' -> { out.add(Token.RParen(pos)); pos++ }
                c == '$' && src.getOrNull(pos + 1) == '"' -> {
                    val start = pos++
                    val literal = readString()
                    requireDelimiter()
                    val name = Sexpr.Str(literal).name()
                    if (name.isEmpty()) throw WatException("empty identifier at $start")
                    out.add(Token.Atom(start, "$" + name))
                }
                c == '"' -> {
                    out.add(readString())
                    requireDelimiter()
                }
                c == ';' -> throw WatException("unexpected ';' at $pos")
                else -> {
                    val start = pos
                    while (pos < src.length) {
                        val cc = src[pos]
                        if (cc == ' ' || cc == '\t' || cc == '\r' || cc == '\n' ||
                            cc == '(' || cc == ')' || cc == '"'
                        ) break
                        if (cc == ';') break
                        if (!cc.isIdChar()) throw WatException("illegal character at $pos")
                        pos++
                    }
                    if (c == '$' && pos == start + 1) throw WatException("empty identifier at $start")
                    requireDelimiter()
                    out.add(Token.Atom(start, src.substring(start, pos)))
                }
            }
        }
        return out
    }

    private fun Char.isIdChar(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' ||
            this in "!#$%&'*+-./:<=>?@\\^_`|~"

    private fun requireDelimiter() {
        val c = src.getOrNull(pos) ?: return
        if (c in " \t\r\n()" || (c == ';' && src.getOrNull(pos + 1) == ';')) return
        throw WatException("missing token separator at $pos")
    }

    private fun skipLineComment() {
        while (pos < src.length && src[pos] != '\n' && src[pos] != '\r') advanceCharacter()
    }

    // Kotlin strings may contain isolated UTF-16 surrogates. Do not silently
    // replace them when encoding the original text to UTF-8.
    private fun advanceCharacter() {
        val c = src[pos++]
        if (c.isHighSurrogate() && src.getOrNull(pos)?.isLowSurrogate() == true) {
            pos++
        } else if (c.isSurrogate()) {
            throw WatException("invalid Unicode character at ${pos - 1}")
        }
    }

    private fun skipBlockComment() {
        var depth = 1
        pos += 2
        while (pos < src.length) {
            when {
                src.startsWith("(;", pos) -> {
                    depth++
                    pos += 2
                }
                src.startsWith(";)", pos) -> {
                    pos += 2
                    if (--depth == 0) return
                }
                else -> advanceCharacter()
            }
        }
        throw WatException("unclosed block comment")
    }

    /** Annotations behave like whitespace. Balance their contents without parsing instructions. */
    private fun skipAnnotation() {
        val start = pos
        pos += 2
        val id = pos
        if (src.getOrNull(pos) == '"') {
            if (Sexpr.Str(readString()).name().isEmpty()) throw WatException("empty annotation id at $start")
        } else {
            while (pos < src.length && src[pos].isIdChar()) pos++
            if (pos == id) throw WatException("empty annotation id at $start")
        }
        var depth = 1
        while (pos < src.length) {
            val c = src[pos]
            when {
                c == '"' -> readString()
                c == ';' && src.getOrNull(pos + 1) == ';' -> skipLineComment()
                c == '(' && src.getOrNull(pos + 1) == ';' -> skipBlockComment()
                c == '(' -> {
                    pos++
                    depth++
                }
                c == ')' -> {
                    pos++
                    if (--depth == 0) return
                }
                c in ' '..'~' || c in "\t\r\n" -> pos++
                else -> throw WatException("illegal character in annotation at $pos")
            }
        }
        throw WatException("unclosed annotation at $start")
    }

    private fun Char.hexDigit(): Int? = if (code < 128) digitToIntOrNull(16) else null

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
                            val hi = c.hexDigit()
                            val lo = src.getOrNull(pos)?.hexDigit()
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
                        advanceCharacter()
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
            hex.startsWith('_') || hex.endsWith('_') || "__" in hex || hex.any { it != '_' && it.hexDigit() == null }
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
    private val input = tokens.iterator()
    private class OpenList(val pos: Int, val parent: ArrayList<Sexpr>)

    public fun readAll(): List<Sexpr> {
        var current = ArrayList<Sexpr>()
        val parents = ArrayDeque<OpenList>()
        for (token in input) {
            when (token) {
                is Token.LParen -> {
                    parents.addLast(OpenList(token.pos, current))
                    current = ArrayList()
                }
                is Token.RParen -> {
                    val open = parents.removeLastOrNull() ?: throw WatException("unexpected ')' at ${token.pos}")
                    val node = Sexpr.Node(open.pos, current)
                    current = open.parent
                    current.add(node)
                }
                is Token.Atom -> current.add(Sexpr.Sym(token.pos, token.text))
                is Token.Str -> current.add(Sexpr.Str(token))
            }
        }
        if (parents.isNotEmpty()) throw WatException("unclosed list at ${parents.last().pos}")
        return current
    }
}

public class WatException(message: String) : RuntimeException(message)
