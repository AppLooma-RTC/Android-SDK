package com.applooma.rtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceProtectionTest {
    private fun s(loss: Float?, rtt: Int = 100, uplink: Int = 0) = VoiceSample(loss, rtt, uplink)

    @Test fun cleanLinkKeepsFullRate() {
        val c = VoiceBitrateController(128_000)
        for (t in 0L..120_000L step 2000) assertEquals(128_000, c.onSample(t, s(0.01f)))
    }

    @Test fun oneBadSampleIsIgnoredTwoStepDown() {
        val c = VoiceBitrateController(128_000)
        assertEquals(128_000, c.onSample(0, s(0.08f)))
        assertEquals(128_000, c.onSample(2000, s(0.0f)))
        assertEquals(128_000, c.onSample(4000, s(0.08f)))
        assertEquals(64_000, c.onSample(6000, s(0.08f)))
    }

    @Test fun severeLossDropsTwoStepsAtOnceAndEndsAtTheFloor() {
        val c = VoiceBitrateController(128_000)
        assertEquals(32_000, c.onSample(0, s(0.3f)))
        assertEquals(32_000, c.onSample(2000, s(0.3f))) // the queue is still draining
        assertEquals(20_000, c.onSample(4000, s(0.3f)))
        assertEquals(20_000, c.onSample(8000, s(0.3f)))
    }

    @Test fun ballooningRoundTripStepsDownButAFarServerDoesNot() {
        val far = VoiceBitrateController(128_000)
        for (t in 0L..20_000L step 2000) assertEquals(128_000, far.onSample(t, s(0f, rtt = 600)))
        val queue = VoiceBitrateController(128_000)
        queue.onSample(0, s(0f, rtt = 150)); queue.onSample(2000, s(0f, rtt = 900))
        assertEquals(64_000, queue.onSample(4000, s(0f, rtt = 900)))
    }

    @Test fun climbsOneStepAtATime() {
        val c = VoiceBitrateController(128_000)
        c.onSample(0, s(0.3f))
        var t = 2000L
        while (c.onSample(t, s(0f)) == 32_000) t += 2000
        assertEquals(64_000, c.current); assertEquals(12_000L, t)
        while (c.onSample(t, s(0f)) == 64_000) t += 2000
        assertEquals(128_000, c.current); assertEquals(60_000L, t) // the rate that failed waits a minute
    }

    @Test fun aBitrateThatFailsAgainWaitsTwiceAsLong() {
        val c = VoiceBitrateController(64_000)
        c.onSample(0, s(0.1f)); c.onSample(2000, s(0.1f)); assertEquals(32_000, c.current)
        var t = 4000L
        while (c.onSample(t, s(0f)) == 32_000) t += 2000
        assertEquals(62_000L, t)
        c.onSample(t + 2000, s(0.1f)); c.onSample(t + 4000, s(0.1f)); assertEquals(32_000, c.current)
        val failed = t + 4000; t = failed + 2000
        while (c.onSample(t, s(0f)) == 32_000) t += 2000
        assertEquals(120_000L, t - failed)
    }

    @Test fun noNewReportNeitherClimbsNorDrops() {
        val c = VoiceBitrateController(128_000)
        c.onSample(0, s(0.3f))
        for (t in 2000L..60_000L step 2000) assertEquals(32_000, c.onSample(t, s(null)))
    }

    @Test fun aQuietSpeakerStillClimbsBack() {
        val c = VoiceBitrateController(64_000)
        c.onSample(0, s(0.1f)); c.onSample(2000, s(0.1f))
        for (t in 4000L..80_000L step 2000) c.onSample(t, s(if (t % 8000 == 0L) 0f else null))
        assertEquals(64_000, c.current)
    }

    @Test fun oneOldRoundTripMeasurementIsCountedOnce() {
        val c = VoiceBitrateController(128_000)
        c.onSample(0, s(0f, rtt = 20))
        c.onSample(2000, VoiceSample(0f, 900))
        for (t in 4000L..20_000L step 2000) assertEquals(128_000, c.onSample(t, VoiceSample(0f, 900, rttFresh = false)))
        assertEquals(64_000, c.onSample(22_000, VoiceSample(0f, 900)))
    }

    @Test fun cameraShortOfBandwidthMakesVoiceGiveWayOnlyWhenItIsHeavy() {
        val c = VoiceBitrateController(128_000)
        c.onSample(0, s(0f, uplink = 400)); assertEquals(64_000, c.onSample(2000, s(0f, uplink = 400)))
        for (t in 4000L..60_000L step 2000) assertEquals(64_000, c.onSample(t, s(0f, uplink = 400)))
    }

    @Test fun ladders() {
        val speech = VoiceBitrateController(32_000)
        speech.onSample(0, s(0.5f)); assertEquals(20_000, speech.current)
        val music = VoiceBitrateController(128_000, music = true)
        repeat(6) { music.onSample(it * 2000L, s(0.5f)) }; assertEquals(48_000, music.current)
    }

    @Test fun roomCap() {
        assertEquals(0, VoiceBitrateController.roomCap(2))
        assertEquals(64_000, VoiceBitrateController.roomCap(3))
        assertEquals(48_000, VoiceBitrateController.roomCap(8))
    }

    @Test fun concealmentIsMeasuredPerStreamAndInterval() {
        val m = ConcealmentMeter()
        assertEquals(emptyList<Float>(), m.onSample(mapOf("a" to HeardVoice(1_000_000, 500_000, 900))))
        assertEquals(listOf(0.25f), m.onSample(mapOf("a" to HeardVoice(1_096_000, 524_000, 1000))))
        // A muted speaker sends no packets and is not judged; nor is a new stream's history or a restarted counter.
        assertEquals(emptyList<Float>(), m.onSample(mapOf("a" to HeardVoice(1_192_000, 600_000, 1000), "b" to HeardVoice(9_000_000, 9_000_000, 9000))))
        assertEquals(emptyList<Float>(), m.onSample(mapOf("a" to HeardVoice(10, 0, 1))))
    }

    @Test fun oneSpeakersBadUplinkIsNotOurNetwork() {
        assertFalse(ConcealmentMeter.ours(listOf(0.5f, 0f, 0.01f), ownLinkPoor = false))
        assertFalse(ConcealmentMeter.ours(listOf(0.5f, 0f), ownLinkPoor = true))
        assertFalse(ConcealmentMeter.ours(listOf(0.5f), ownLinkPoor = false))
        assertTrue(ConcealmentMeter.ours(listOf(0.5f), ownLinkPoor = true))
        assertTrue(ConcealmentMeter.ours(listOf(0.3f, 0.4f, 0.2f), ownLinkPoor = false))
        assertTrue(ConcealmentMeter.ours(listOf(0.06f), ownLinkPoor = true, downloadLoss = 0.6f))
        assertFalse(ConcealmentMeter.ours(listOf(0.06f), ownLinkPoor = false, downloadLoss = 0.6f))
        assertNull(ConcealmentMeter.typical(emptyList()))
    }

    @Test fun guardNeedsSustainedTroubleAndBacksOff() {
        val g = VoiceGuard()
        assertNull(g.onSample(0, true, false)); assertNull(g.onSample(4000, true, false))
        assertEquals(true, g.onSample(6000, true, false))
        assertNull(g.onSample(8000, false, true)); assertEquals(false, g.onSample(23_000, false, true))
        g.onSample(25_000, true, false); assertEquals(true, g.onSample(31_000, true, false))
        assertEquals(30_000L, g.exitMs)
        assertNull(g.onSample(32_000, false, true)); assertNull(g.onSample(47_000, false, true))
        assertEquals(false, g.onSample(62_000, false, true))
        assertFalse(g.active)
    }

    @Test fun qualityIsNeverBetterThanMeasured() {
        val e = AppNetworkQuality.EXCELLENT
        assertEquals(e, HonestQuality.of(e, 0.01f, 100, 0f))
        assertEquals(AppNetworkQuality.POOR, HonestQuality.of(e, 0.15f, 100, null))
        assertEquals(AppNetworkQuality.GOOD, HonestQuality.of(e, 0f, 450, null))
        assertEquals(AppNetworkQuality.POOR, HonestQuality.of(AppNetworkQuality.GOOD, 0f, 100, 0.2f))
        assertEquals(AppNetworkQuality.LOST, HonestQuality.of(AppNetworkQuality.LOST, 0f, 100, 0f))
        assertEquals(AppNetworkQuality.POOR, HonestQuality.of(AppNetworkQuality.POOR, 0.04f, 100, 0f))
        assertTrue(HonestQuality.of(AppNetworkQuality.UNKNOWN, 0f, 50, null) == AppNetworkQuality.UNKNOWN)
    }

    @Test fun `quality is LOST while reconnecting`() {
        assertEquals(AppNetworkQuality.LOST, HonestQuality.of(AppNetworkQuality.EXCELLENT, 0f, 50, null, reconnecting = true))
    }
}
