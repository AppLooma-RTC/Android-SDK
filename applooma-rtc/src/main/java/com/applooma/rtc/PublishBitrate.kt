package com.applooma.rtc

/**
 * Start and floor of the camera's bitrate (AppVideoConfig.startBitrate and
 * minBitrate). Pure Kotlin so the choices are covered by JVM tests
 * (PublishBitrateTest); the engine applies the result on the publisher
 * connection and the camera's sender.
 *
 * The engine's bandwidth estimate otherwise starts at a few hundred kbps and,
 * on a link with a long round trip, needs a minute or more to reach HD. The
 * last estimate this phone measured is remembered (per network type) and
 * reused as the next start, a little below what was measured.
 */
internal object PublishBitrate {
    const val DEFAULT_START_BPS = 800_000
    /** Remembered estimates older than this are ignored. */
    const val MEMORY_MS = 7L * 24 * 3600 * 1000
    /** Share of the remembered estimate used as the next start. */
    const val MEMORY_SHARE = 0.8

    /**
     * The start estimate in bps. [configured] > 0 wins; otherwise the
     * remembered estimate ([rememberedKbps], measured at [rememberedAt]) when
     * fresh, otherwise [DEFAULT_START_BPS]. Kept within [min]..[max] (each
     * ignored when 0) and never below 150 kbps.
     */
    fun start(configured: Int, rememberedKbps: Int, rememberedAt: Long, now: Long, min: Int, max: Int): Int {
        val fresh = rememberedKbps > 0 && now - rememberedAt in 0..MEMORY_MS
        var bps = when {
            configured > 0 -> configured
            fresh -> (rememberedKbps * 1000 * MEMORY_SHARE).toInt()
            else -> DEFAULT_START_BPS
        }
        if (max > 0) bps = minOf(bps, max)
        if (min > 0) bps = maxOf(bps, min)
        return maxOf(bps, 150_000)
    }

    /** The floor for the sender in bps, or null for none. Never above [max] (when set). */
    fun floor(min: Int, max: Int): Int? = when {
        min <= 0 -> null
        max > 0 -> minOf(min, max)
        else -> min
    }

    /** Whether a measured estimate is worth remembering: a real value, sending video. */
    fun worthRemembering(estimateKbps: Int, sendingVideo: Boolean): Boolean = sendingVideo && estimateKbps in 150..50_000

    private const val PREFS = "applooma_rtc_bwe"

    fun remembered(context: android.content.Context, network: String): Pair<Int, Long> = try {
        val p = context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
        p.getInt("kbps_$network", 0) to p.getLong("at_$network", 0L)
    } catch (_: Throwable) { 0 to 0L }

    fun remember(context: android.content.Context, network: String, kbps: Int, now: Long) {
        try {
            context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).edit()
                .putInt("kbps_$network", kbps).putLong("at_$network", now).apply()
        } catch (_: Throwable) {}
    }

    /** "wifi", "cell" or "other", for keeping one estimate per kind of network. */
    fun networkKind(context: android.content.Context): String = try {
        val cm = context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        when {
            caps == null -> "other"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "wifi"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
            else -> "other"
        }
    } catch (_: Throwable) { "other" }
}
