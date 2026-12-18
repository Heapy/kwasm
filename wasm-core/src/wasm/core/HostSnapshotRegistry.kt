package io.heapy.kwasm

/** Store-wide ids and instance-local ids may never shadow one another. */
internal class HostSnapshotRegistry {
    private val scopes = mutableMapOf<Instance?, MutableMap<String, HostSnapshotParticipant>>()
    val hasState: Boolean get() = scopes.isNotEmpty()

    /** Check the id before claiming storage. No host code may run between preparation and publication. */
    fun prepareRegistration(instance: Instance?, participant: HostSnapshotParticipant): (() -> Unit)? {
        val id = participant.id
        require(id.isNotBlank()) { "host snapshot participant id must not be blank" }
        require('\u0000' !in id) { "host snapshot participant id must not contain NUL" }
        val existing = scopes[instance]?.get(id)
        if (existing === participant) return null
        val shadows = if (instance == null) scopes.values.any { id in it } else scopes[null]?.containsKey(id) == true
        if (existing != null || shadows) {
            throw SnapshotStateException("host snapshot participant '$id' is already registered by a different owner")
        }
        return { scopes.getOrPut(instance) { mutableMapOf() }[id] = participant }
    }

    fun lookup(instance: Instance?, id: String): HostSnapshotParticipant? =
        scopes[instance]?.get(id) ?: scopes[null]?.get(id)

    private fun applicable(instance: Instance?): Map<String, HostSnapshotParticipant> {
        val shared = scopes[null] ?: emptyMap()
        if (instance == null) return shared
        val local = scopes[instance] ?: return shared
        return if (shared.isEmpty()) local else shared + local
    }

    fun capture(
        instance: Instance,
        hooks: HostSnapshotHooks?,
        beforeCapture: ((List<String>) -> Unit)?,
        beforeCopy: ((String, Int) -> Unit)?,
    ): List<RuntimeHostSnapshot> {
        val applicable = applicable(instance)
        val ids = applicable.keys.sorted()
        beforeCapture?.invoke(ids)
        return ids.map { id ->
            val participant = applicable.getValue(id)
            val payload = if (participant is InstanceScopedHostSnapshotParticipant) {
                participant.capture(instance, hooks)
            } else {
                participant.capture(hooks)
            }
            beforeCopy?.invoke(id, payload.size)
            RuntimeHostSnapshot(id, payload)
        }
    }

    fun prepare(
        execution: PreparedExecution?,
        snapshots: List<RuntimeHostSnapshot>,
        hooks: HostSnapshotHooks?,
        checkReady: () -> Unit,
    ): List<HostSnapshotRestore> {
        val ids = snapshots.mapTo(mutableSetOf(), RuntimeHostSnapshot::participantId)
        if (snapshots.size != ids.size) {
            throw SnapshotStateException("snapshot contains duplicate host participant identifiers")
        }
        val applicable = applicable(execution?.instance)
        val registered = applicable.keys
        if (ids != registered) {
            val missing = ids - registered
            val absent = registered - ids
            throw SnapshotStateException(buildString {
                append("host snapshot participants do not match the target store")
                if (missing.isNotEmpty()) append("; unavailable in target: ${missing.sorted().joinToString()}")
                if (absent.isNotEmpty()) append("; absent from snapshot: ${absent.sorted().joinToString()}")
            })
        }
        var target: HostRestoreTarget? = null
        return snapshots.sortedBy(RuntimeHostSnapshot::participantId).map { snapshot ->
            checkReady()
            val participant = applicable.getValue(snapshot.participantId)
            if (participant is InstanceScopedHostSnapshotParticipant && execution != null) {
                val view = target ?: HostRestoreTarget(execution).also { target = it }
                participant.prepareRestore(snapshot.payload(), view, hooks)
            } else {
                participant.prepareRestore(snapshot.payload(), hooks)
            }
        }
    }
}
