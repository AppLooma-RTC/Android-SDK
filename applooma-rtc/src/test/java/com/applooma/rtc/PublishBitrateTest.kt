package com.applooma.rtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PublishBitrateTest {
    private val now = 1_000_000_000_000L

    @Test fun appStartWins() = assertEquals(1_500_000, PublishBitrate.start(1_500_000, 3000, now, now, 0, 3_500_000))

    @Test fun rememberedEstimateIsUsedBelowWhatWasMeasured() =
        assertEquals(2_270_400, PublishBitrate.start(0, 2838, now - 60_000, now, 0, 3_500_000))

    @Test fun staleEstimateFallsBackToDefault() =
        assertEquals(PublishBitrate.DEFAULT_START_BPS, PublishBitrate.start(0, 2838, now - PublishBitrate.MEMORY_MS - 1, now, 0, 3_500_000))

    @Test fun neverAboveMax() = assertEquals(600_000, PublishBitrate.start(2_000_000, 0, 0, now, 0, 600_000))

    @Test fun neverBelowMinOrFloor() {
        assertEquals(1_200_000, PublishBitrate.start(0, 0, 0, now, 1_200_000, 3_500_000))
        assertEquals(150_000, PublishBitrate.start(50_000, 0, 0, now, 0, 0))
    }

    @Test fun floor() {
        assertNull(PublishBitrate.floor(0, 3_500_000))
        assertEquals(1_500_000, PublishBitrate.floor(1_500_000, 3_500_000))
        assertEquals(1_000_000, PublishBitrate.floor(1_500_000, 1_000_000))
    }

    @Test fun remembering() {
        assertTrue(PublishBitrate.worthRemembering(2838, true))
        assertFalse(PublishBitrate.worthRemembering(2838, false))
        assertFalse(PublishBitrate.worthRemembering(-1, true))
    }
}
