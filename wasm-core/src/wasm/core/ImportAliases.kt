package io.heapy.kwasm

/**
 * A module index identifies a binding, not necessarily a distinct object.
 * Only repeated bindings need a record. Each refers to its first index in
 * the same index space, in module order. Detached snapshots keep only ints.
 */
@InternalKwasmApi
public class ImportAliases private constructor(
    public val memories: Map<Int, Int>,
    public val tables: Map<Int, Int>,
    public val globals: Map<Int, Int>,
    public val tags: Map<Int, Int>,
) {
    internal fun requireMatch(other: ImportAliases) {
        if (memories != other.memories || tables != other.tables ||
            globals != other.globals || tags != other.tags
        ) {
            throw SnapshotStateException("import aliases differ from the snapshot")
        }
    }

    public companion object {
        public val NONE: ImportAliases = ImportAliases(emptyMap(), emptyMap(), emptyMap(), emptyMap())

        internal fun of(imports: ResolvedImports): ImportAliases {
            val memories = aliases(imports.memories)
            val tables = aliases(imports.tables)
            val globals = aliases(imports.globals)
            val tags = aliases(imports.tags)
            if (memories.isEmpty() && tables.isEmpty() && globals.isEmpty() && tags.isEmpty()) return NONE
            return ImportAliases(memories, tables, globals, tags)
        }

        // All four final binding classes have identity equality.
        private fun <T : Any> aliases(bindings: List<T>): Map<Int, Int> {
            if (bindings.size < 2) return emptyMap()
            val first = HashMap<T, Int>()
            return buildMap {
                bindings.forEachIndexed { index, binding ->
                    val original = first.getOrPut(binding) { index }
                    if (index != original) put(index, original)
                }
            }
        }
    }
}

internal fun <T> List<T>.distinctBindings(aliases: Map<Int, Int>): List<T> =
    if (aliases.isEmpty()) this else filterIndexed { index, _ -> index !in aliases }
