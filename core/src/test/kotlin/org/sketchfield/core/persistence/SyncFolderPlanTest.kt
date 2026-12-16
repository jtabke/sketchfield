package org.sketchfield.core.persistence

import org.junit.Assert.assertEquals
import org.junit.Test

class SyncFolderPlanTest {
    @Test
    fun classifiesPushPullUpdateConflictAndUnchanged() {
        val locals = mapOf(
            "only-local" to SyncFolderPlan.LocalState("only-local", "New Local", 2000L, null),
            "unchanged" to SyncFolderPlan.LocalState("unchanged", "Same", 1000L, 1000L),
            "local-edit" to SyncFolderPlan.LocalState("local-edit", "Edited Here", 3000L, 1000L),
            "remote-edit" to SyncFolderPlan.LocalState("remote-edit", "Edited There", 1000L, 1000L),
            "both-edit" to SyncFolderPlan.LocalState("both-edit", "Diverged", 4000L, 1000L),
        )
        val remotes = mapOf(
            "only-remote" to SyncFolderPlan.RemoteState("only-remote", "New Remote", "r.sf-backup", null, false, 0, 2500L),
            "unchanged" to SyncFolderPlan.RemoteState("unchanged", "Same", "u.sf-backup", null, false, 0, 1000L),
            "local-edit" to SyncFolderPlan.RemoteState("local-edit", "Edited Here", "l.sf-backup", null, false, 0, 1000L),
            "remote-edit" to SyncFolderPlan.RemoteState("remote-edit", "Edited There", "re.sf-backup", null, false, 0, 3500L),
            "both-edit" to SyncFolderPlan.RemoteState("both-edit", "Diverged", "b.sf-backup", null, false, 0, 4500L),
        )

        val byId = SyncFolderPlan.plan(locals, remotes).associateBy { it.id }
        assertEquals(SyncFolderPlan.Action.PUSH, byId["only-local"]?.action)
        assertEquals(SyncFolderPlan.Action.PULL_NEW, byId["only-remote"]?.action)
        assertEquals(SyncFolderPlan.Action.UNCHANGED, byId["unchanged"]?.action)
        assertEquals(SyncFolderPlan.Action.PUSH, byId["local-edit"]?.action)
        assertEquals(SyncFolderPlan.Action.PULL_UPDATE, byId["remote-edit"]?.action)
        assertEquals(SyncFolderPlan.Action.CONFLICT, byId["both-edit"]?.action)
    }

    @Test
    fun conflictTitleRespectsMaxLength() {
        assertEquals("Studio Plan (Sync)", SyncFolderPlan.conflictTitle("Studio Plan"))
        val longTitle = "A Very Long Architectural Floorplan Name"
        val res = SyncFolderPlan.conflictTitle(longTitle, 32)
        assertEquals(true, res.length <= 32)
        assertEquals(true, res.endsWith(" (Sync)"))
    }
}
