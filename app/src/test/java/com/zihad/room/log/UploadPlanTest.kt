package com.zihad.room.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UploadPlanTest {
    private fun e(name: String, size: Long = 100, modified: Long = 1_000) =
        UploadPlan.Entry(name, size, modified)

    @Test fun sendsOldestFirst() {
        val all = listOf(e("ride-c.log", modified = 300), e("ride-a.log", modified = 100), e("ride-b.log", modified = 200))
        val todo = UploadPlan.pending(all, emptySet(), active = null)
        assertEquals(listOf("ride-a.log", "ride-b.log", "ride-c.log"), todo.map { it.name })
    }

    @Test fun skipsSessionStillBeingWritten() {
        val all = listOf(e("ride-a.log"), e("ride-b.log"))
        val todo = UploadPlan.pending(all, emptySet(), active = "ride-b.log")
        assertEquals(listOf("ride-a.log"), todo.map { it.name })
    }

    @Test fun doesNotResendAlreadySentFile() {
        val a = e("ride-a.log")
        val all = listOf(a, e("ride-b.log"))
        val todo = UploadPlan.pending(all, setOf(UploadPlan.stamp(a)), active = null)
        assertEquals(listOf("ride-b.log"), todo.map { it.name })
    }

    @Test fun fileThatGrewIsSentAgain() {
        val before = e("ride-a.log", size = 100)
        val after = e("ride-a.log", size = 250, modified = 5_000)
        val todo = UploadPlan.pending(listOf(after), setOf(UploadPlan.stamp(before)), active = null)
        assertEquals(listOf(after), todo)
    }

    @Test fun pruneDropsStampsOfDeletedFiles() {
        val alive = e("ride-a.log")
        val gone = e("ride-b.log")
        val kept = UploadPlan.prune(setOf(UploadPlan.stamp(alive), UploadPlan.stamp(gone)), listOf(alive))
        assertEquals(setOf(UploadPlan.stamp(alive)), kept)
    }

    @Test fun nothingPendingWhenAllSentAndActiveSkipped() {
        val a = e("ride-a.log")
        val active = e("ride-b.log")
        val todo = UploadPlan.pending(
            listOf(a, active),
            setOf(UploadPlan.stamp(a), UploadPlan.stamp(active)),
            active = "ride-b.log",
        )
        assertTrue(todo.isEmpty())
    }
}
