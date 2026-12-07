package com.applooma.rtc

import com.applooma.rtc.StallRecovery.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class StallRecoveryTest {
    private fun StallRecovery.run(uid: String, now: Long, paused: Boolean = false, canRefresh: Boolean = true): Action =
        next(uid, now, paused, canRefresh).also { if (it != Action.NONE) finished() }

    @Test fun `a stream the server paused is left alone`() {
        val r = StallRecovery()
        assertEquals(Action.NONE, r.run("a", 0, paused = true))
        assertEquals(Action.REFRESH, r.run("a", 1))
    }

    @Test fun `a second request for the same user within 15 s does nothing`() {
        val r = StallRecovery()
        assertEquals(Action.REFRESH, r.run("a", 0))
        assertEquals(Action.NONE, r.run("a", 3))          // the app's own call 3 ms later
        assertEquals(Action.NONE, r.run("a", 2_600))      // or 2.6 s later
        assertEquals(Action.REFRESH, r.run("a", 15_000))
    }

    @Test fun `nothing starts while another recovery is running`() {
        val r = StallRecovery()
        assertEquals(Action.REFRESH, r.next("a", 0, false))
        assertEquals(Action.NONE, r.next("b", 5_000, false))
        r.finished()
        assertEquals(Action.REFRESH, r.next("b", 5_001, false))
    }

    @Test fun `a recovery that never reported back stops blocking after 10 s`() {
        val r = StallRecovery()
        assertEquals(Action.REFRESH, r.next("a", 0, false))
        assertEquals(Action.REFRESH, r.next("b", 10_000, false))
    }

    @Test fun `two users stalled in the same moment are handled apart`() {
        val r = StallRecovery()
        assertEquals(Action.REFRESH, r.run("a", 0))
        assertEquals(Action.NONE, r.run("b", 4))
        assertEquals(Action.REFRESH, r.run("b", 2_000))
    }

    @Test fun `resubscribe only after two refreshes, and once a minute for the room`() {
        val r = StallRecovery()
        assertEquals(Action.REFRESH, r.run("a", 0))
        assertEquals(Action.REFRESH, r.run("a", 15_000))
        assertEquals(Action.RESUBSCRIBE, r.run("a", 30_000))
        // another user reaches the same point inside the minute: refresh again, no second renegotiation
        assertEquals(Action.REFRESH, r.run("b", 32_000))
        assertEquals(Action.REFRESH, r.run("b", 47_000))
        assertEquals(Action.REFRESH, r.run("b", 62_000))
        assertEquals(Action.RESUBSCRIBE, r.run("b", 90_000))
    }

    @Test fun `frames coming back start the next stall with a refresh`() {
        val r = StallRecovery()
        r.run("a", 0); r.run("a", 15_000)
        r.recovered("a")
        assertEquals(Action.REFRESH, r.run("a", 30_000))
    }

    @Test fun `where a refresh has no effect the resubscribe is still rate limited`() {
        val r = StallRecovery()
        assertEquals(Action.RESUBSCRIBE, r.run("a", 0, canRefresh = false))
        assertEquals(Action.NONE, r.run("a", 15_000, canRefresh = false))
        assertEquals(Action.NONE, r.run("b", 20_000, canRefresh = false))
        assertEquals(Action.RESUBSCRIBE, r.run("b", 60_000, canRefresh = false))
    }

    @Test fun `clear starts over`() {
        val r = StallRecovery()
        r.next("a", 0, false)
        r.clear()
        assertEquals(Action.REFRESH, r.run("a", 1))
    }
}
