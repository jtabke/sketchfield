package org.sketchfield.core.persistence

/**
 * Pure-Kotlin deterministic planner for two-way Syncthing-friendly folder sync.
 * Never overwrites conflicting edits silently: when both local and remote changed since
 * the last sync stamp, keeps local intact and pulls remote as a separate conflict copy.
 */
object SyncFolderPlan {
    enum class Action { UNCHANGED, PUSH, PULL_NEW, PULL_UPDATE, CONFLICT }

    data class LocalState(
        val id: String,
        val title: String,
        val modifiedAtMs: Long,
        val lastSyncedAtMs: Long?,
    )

    data class RemoteState(
        val id: String,
        val title: String,
        val fileName: String,
        val folderId: String?,
        val pinned: Boolean,
        val paperGridWire: Int,
        val modifiedAtMs: Long,
    )

    data class Decision(
        val id: String,
        val action: Action,
        val local: LocalState? = null,
        val remote: RemoteState? = null,
    )

    fun plan(
        locals: Map<String, LocalState>,
        remotes: Map<String, RemoteState>,
    ): List<Decision> {
        val allIds = LinkedHashSet<String>(locals.size + remotes.size)
        allIds.addAll(locals.keys)
        allIds.addAll(remotes.keys)

        val decisions = ArrayList<Decision>(allIds.size)
        for (id in allIds) {
            val local = locals[id]
            val remote = remotes[id]
            val action = when {
                local != null && remote == null -> Action.PUSH
                local == null && remote != null -> Action.PULL_NEW
                local != null && remote != null -> {
                    val last = local.lastSyncedAtMs
                    val localChanged = last == null || local.modifiedAtMs > last
                    val remoteChanged = last == null || remote.modifiedAtMs > last
                    when {
                        !localChanged && !remoteChanged -> Action.UNCHANGED
                        localChanged && !remoteChanged -> Action.PUSH
                        !localChanged && remoteChanged -> Action.PULL_UPDATE
                        local.modifiedAtMs == remote.modifiedAtMs -> Action.UNCHANGED
                        else -> Action.CONFLICT
                    }
                }
                else -> Action.UNCHANGED
            }
            decisions.add(Decision(id, action, local, remote))
        }
        return decisions
    }

    /** Build a non-destructive title for a conflict copy that respects the max title length. */
    fun conflictTitle(baseTitle: String, maxLength: Int = 32): String {
        val suffix = " (Sync)"
        val clean = baseTitle.trim().ifEmpty { "Sketch" }
        val room = (maxLength - suffix.length).coerceAtLeast(1)
        val trimmed = if (clean.length <= room) clean else clean.substring(0, room).trimEnd()
        return "$trimmed$suffix"
    }
}
