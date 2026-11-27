package com.applooma.rtc

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfDuplicateTest {
    private var t = 1_000_000L
    private val d = SelfDuplicate { t }

    @Test fun withoutOwnReconnectItIsAnotherDevice() = assertFalse(d.shouldRejoin())

    @Test fun rightAfterOwnReconnectRejoins() {
        d.onReconnectActivity(); t += 5_000
        assertTrue(d.shouldRejoin())
    }

    @Test fun longAfterOwnReconnectIsAnotherDevice() {
        d.onReconnectActivity(); t += SelfDuplicate.WINDOW_MS + 1
        assertFalse(d.shouldRejoin())
    }

    @Test fun limitedSoARealSecondDeviceWins() {
        repeat(SelfDuplicate.MAX_REJOINS) { d.onReconnectActivity(); t += 1_000; assertTrue(d.shouldRejoin()) }
        d.onReconnectActivity(); t += 1_000
        assertFalse(d.shouldRejoin())
        t += SelfDuplicate.BUDGET_MS
        d.onReconnectActivity()
        assertTrue(d.shouldRejoin())
    }

    @Test fun newJoinForgets() {
        d.onReconnectActivity(); d.reset()
        assertFalse(d.shouldRejoin())
    }
}
