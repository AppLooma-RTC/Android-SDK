package com.applooma.rtc

/**
 * Rules that keep speech understandable on a weak network. Pure Kotlin, no
 * Android types, covered by JVM tests (VoiceProtectionTest); the engine feeds
 * them one sample per stats tick (2 s) and applies what they return.
 */

/** One stats tick, as far as voice is concerned. Fractions are 0..1. */
internal data class VoiceSample(
    /** Share of our audio packets the server reported lost, or null when it reported nothing new. */
    val uploadLoss: Float?,
    val rttMs: Int,
    /** The camera is limited by bandwidth and this is the uplink estimate (0 = not limited or unknown). */
    val limitedUplinkKbps: Int = 0,
    /** False when [rttMs] is the previous measurement again: it is not counted as trouble twice. */
    val rttFresh: Boolean = true,
)

/**
 * The microphone's bitrate. Starts at the profile's full rate, steps down when
 * our voice packets are lost or the round trip balloons (the queue in front of
 * the mobile link is filling), and climbs back one step at a time once the
 * link has been clean for a while. A bitrate that failed is not tried again for
 * a minute, and for twice as long each time it fails again, so a link that only
 * just fits does not break up every few seconds while we probe it.
 *
 * The redundancy the engine adds doubles what is on the wire, so 128 kbps of
 * voice is about 280 kbps per speaker: more than many 4G uplinks hold.
 */
internal class VoiceBitrateController(val full: Int, music: Boolean = false) {
    private val ladder: List<Int> = (listOf(full) + (if (music) MUSIC_STEPS else VOICE_STEPS).filter { it < full })
    private var step = 0
    private var badInRow = 0
    private var droppedAt = -1L
    private var cleanSince = -1L
    /** Per step: when it last failed and how long to stay below it. */
    private val failedAt = LongArray(ladder.size) { -1L }
    private val avoidMs = LongArray(ladder.size)
    private var minRtt = Int.MAX_VALUE

    val current: Int get() = ladder[step]
    val reduced: Boolean get() = step > 0

    /** Returns the bitrate to use from now on. */
    fun onSample(nowMs: Long, s: VoiceSample): Int {
        if (s.rttMs > 0) minRtt = minOf(minRtt, s.rttMs)
        val loss = s.uploadLoss ?: 0f
        val queueing = s.rttMs >= HIGH_RTT_MS && s.rttMs >= minRtt.toLong() * 2
        // Voice with its redundancy should not take more than half of what the camera leaves room for.
        val crowded = s.limitedUplinkKbps > 0 && wireKbps(current) * 2 > s.limitedUplinkKbps
        val severe = loss >= SEVERE_LOSS
        val bad = loss >= BAD_LOSS || (queueing && s.rttFresh) || crowded
        if (queueing && !bad) return current // wait for the next measurement
        val clean = s.uploadLoss != null && loss <= CLEAN_LOSS && !queueing && !crowded
        // Right after a step down the old bitrate's queue is still draining; judge the new one after that.
        if (bad && droppedAt >= 0 && nowMs - droppedAt < SETTLE_MS) { cleanSince = -1L; return current }
        if (bad) {
            cleanSince = -1L
            badInRow++
            if (step < ladder.lastIndex && (severe || badInRow >= 2)) {
                avoidMs[step] = if (failedAt[step] >= 0 && nowMs - failedAt[step] < avoidMs[step] + RELAPSE_MS) minOf(avoidMs[step] * 2, MAX_AVOID_MS) else AVOID_MS
                failedAt[step] = nowMs
                droppedAt = nowMs
                step = if (severe) minOf(step + 2, ladder.lastIndex) else step + 1
                badInRow = 0
            }
        } else {
            badInRow = 0
            // No new report (a silent speaker sends few packets) says nothing either way.
            if (!clean) { if (s.uploadLoss != null) cleanSince = -1L }
            else {
                if (cleanSince < 0) cleanSince = nowMs
                if (step > 0 && nowMs - cleanSince >= CLIMB_MS && mayTry(step - 1, nowMs) && roomToClimb(s)) {
                    step--
                    cleanSince = nowMs
                }
            }
        }
        return current
    }

    private fun mayTry(target: Int, nowMs: Long) = failedAt[target] < 0 || nowMs - failedAt[target] >= avoidMs[target]
    private fun roomToClimb(s: VoiceSample) = s.limitedUplinkKbps <= 0 || wireKbps(ladder[step - 1]) * 2 <= s.limitedUplinkKbps

    companion object {
        private val VOICE_STEPS = listOf(64_000, 32_000, 20_000)
        private val MUSIC_STEPS = listOf(96_000, 64_000, 48_000)
        const val BAD_LOSS = 0.05f
        const val SEVERE_LOSS = 0.20f
        const val CLEAN_LOSS = 0.02f
        const val HIGH_RTT_MS = 500
        const val CLIMB_MS = 10_000L
        const val SETTLE_MS = 3_500L
        const val AVOID_MS = 60_000L
        const val MAX_AVOID_MS = 480_000L
        /** Failing again this soon after a retry counts as the same weak link. */
        const val RELAPSE_MS = 60_000L

        /** Kilobits per second on the wire for one voice stream: payload sent twice plus packet headers. */
        fun wireKbps(bitrate: Int): Int = bitrate * 2 / 1000 + 24

        /**
         * The ceiling for a voice room: every listener receives every open
         * microphone, so eight at 128 kbps are over 2 Mbps down. 0 = no cap.
         */
        fun roomCap(openMicrophones: Int): Int = when {
            openMicrophones >= 5 -> 48_000
            openMicrophones >= 3 -> 64_000
            else -> 0
        }
    }
}

/** Counters of one received voice stream. */
internal data class HeardVoice(val total: Long, val concealed: Long, val packets: Long)

/**
 * How much of each voice we hear was made up by the decoder because the real
 * packets were late or lost, after redundancy has done its part. This is what
 * "I cannot understand them" looks like in numbers; packet loss alone is not.
 */
internal class ConcealmentMeter {
    private val last = HashMap<String, HeardVoice>()

    /** Share 0..1 made up since the previous call, per stream id; only streams that carried voice. */
    fun onSample(streams: Map<String, HeardVoice>): List<Float> {
        val shares = streams.mapNotNull { (id, now) ->
            val was = last[id] ?: return@mapNotNull null
            val total = now.total - was.total
            val packets = now.packets - was.packets
            if (total < MIN_SAMPLES || packets < MIN_PACKETS || now.concealed < was.concealed) null
            else ((now.concealed - was.concealed).toFloat() / total).coerceIn(0f, 1f)
        }
        last.clear()
        last.putAll(streams)
        return shares
    }

    fun reset() = last.clear()

    companion object {
        private const val MIN_SAMPLES = 24_000L // half a second at 48 kHz
        private const val MIN_PACKETS = 10L
        const val DROWNING_LOSS = 0.25f

        /** The lower median: one speaker with a bad uplink does not count as our network. */
        fun typical(shares: List<Float>): Float? = if (shares.isEmpty()) null else shares.sorted()[(shares.size - 1) / 2]

        /**
         * Whether broken voice is our own downlink's doing. Gaps from a speaker's
         * uplink reach every listener and look the same from here, so it takes
         * either several voices breaking up together or a sign on our own link.
         */
        fun ours(shares: List<Float>, ownLinkPoor: Boolean, downloadLoss: Float = 0f): Boolean {
            val t = typical(shares) ?: return false
            // Redundancy hides part of the damage for a while; our own link drowning in video shows it coming.
            if (ownLinkPoor && downloadLoss >= DROWNING_LOSS && t > VoiceGuard.CLEAN) return true
            return t >= VoiceGuard.BROKEN && (ownLinkPoor || shares.size >= 2)
        }
    }
}

/**
 * When to give up video so voice gets through, without the app having asked:
 * only when voice itself is breaking up. The wait before video returns doubles
 * each time it had to be dropped again soon after, up to two minutes.
 */
internal class VoiceGuard(private val enterMs: Long = 6_000) {
    var active = false
        private set
    private var badSince = -1L
    private var goodSince = -1L
    private var restoredAt = -1L
    var exitMs = EXIT_MS
        private set

    /** Returns the new state when it changed on this sample, null otherwise. */
    fun onSample(nowMs: Long, broken: Boolean, clean: Boolean): Boolean? {
        when {
            broken -> {
                goodSince = -1L
                if (badSince < 0) badSince = nowMs
                if (!active && nowMs - badSince >= enterMs) {
                    exitMs = if (restoredAt >= 0 && nowMs - restoredAt < RELAPSE_MS) minOf(exitMs * 2, MAX_EXIT_MS) else EXIT_MS
                    active = true
                    return true
                }
            }
            clean -> {
                badSince = -1L
                if (goodSince < 0) goodSince = nowMs
                if (active && nowMs - goodSince >= exitMs) { active = false; restoredAt = nowMs; return false }
            }
            else -> { badSince = -1L; goodSince = -1L }
        }
        return null
    }

    fun reset() { active = false; badSince = -1L; goodSince = -1L; restoredAt = -1L; exitMs = EXIT_MS }

    companion object {
        const val EXIT_MS = 15_000L
        const val MAX_EXIT_MS = 120_000L
        const val RELAPSE_MS = 60_000L
        /** Voice with this share made up is hard to follow. */
        const val BROKEN = 0.12f
        const val CLEAN = 0.03f
    }
}

/**
 * The quality shown to the app: the server's label, lowered when what this
 * phone measures is worse. The server's label alone stayed at GOOD or
 * EXCELLENT through most of the heavy loss seen in the field.
 */
internal object HonestQuality {
    fun of(server: AppNetworkQuality, loss: Float, rttMs: Int, concealed: Float?, reconnecting: Boolean = false): AppNetworkQuality {
        // Without a connection the server's last label is old news.
        if (reconnecting || server == AppNetworkQuality.LOST) return AppNetworkQuality.LOST
        val c = concealed ?: 0f
        val measured = when {
            loss >= 0.10f || rttMs >= 800 || c >= 0.10f -> AppNetworkQuality.POOR
            loss >= 0.03f || rttMs >= 400 || c >= 0.03f -> AppNetworkQuality.GOOD
            else -> return server
        }
        return if (server == AppNetworkQuality.UNKNOWN || server.ordinal < measured.ordinal) measured else server
    }
}
