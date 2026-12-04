package com.applooma.rtc

/**
 * When the engine joins again by itself after the transport has given up.
 *
 * The transport stops after ten failed reconnects, and without any network
 * those all fail within about 38 s: a phone that came out of a lift or
 * switched from Wi-Fi to a slow mobile connection a little later found itself
 * out of the room. The engine now waits for the phone's network and joins
 * again with the same token, until [AppEngineOptions.reconnectTimeoutMs] has
 * passed since the connection was lost.
 *
 * Pure Kotlin, covered by RejoinPolicyTest.
 */
internal object RejoinPolicy {
    /** How often to look whether the phone has a network again. */
    const val NETWORK_POLL_MS = 500L
    /** A join counts only when its media connection is up within this time. */
    const val MEDIA_WAIT_MS = 10_000L
    /**
     * How long the transport may go on reconnecting while the phone has a
     * network. An attempt it started just before the network changed holds it
     * up for 20 s and more, so it gets less time once the network was away.
     */
    fun stuckAfterMs(networkWasAway: Boolean): Long = if (networkWasAway) 12_000L else 30_000L
    private const val MAX_TIMEOUT_MS = 10 * 60_000L

    private val REFUSED = Regex("\\b40[13]\\b|unauthori[sz]ed|forbidden|invalid token|token is expired", RegexOption.IGNORE_CASE)

    /** The connection ended because reconnecting gave up, not because the server or the app ended it. */
    fun gaveUp(wasReconnecting: Boolean, reason: AppConnectionReason): Boolean =
        wasReconnecting && (reason == AppConnectionReason.UNKNOWN || reason == AppConnectionReason.NETWORK_LOST)

    /** Time left to come back, 0 when it is over or the app turned this off. */
    fun timeLeftMs(lostAt: Long, now: Long, timeoutMs: Long): Long =
        (timeoutMs.coerceIn(0L, MAX_TIMEOUT_MS) - (now - lostAt)).coerceAtLeast(0L)

    /** Wait before try [attempt] (from 1): soon at first, then every 5 s. */
    fun delayMs(attempt: Int): Long = when (attempt) { 1 -> 300L; 2 -> 1_000L; 3 -> 2_000L; else -> 5_000L }

    /** The server said no to the token: trying again cannot help. */
    fun isRefused(error: Throwable): Boolean {
        var t: Throwable? = error
        while (t != null) {
            if (REFUSED.containsMatchIn(t.message ?: "")) return true
            t = t.cause.takeIf { it !== t }
        }
        return false
    }
}

/**
 * Holds an instant connection failure back for a moment. Without any network
 * a connection fails in the same millisecond, and the transport then ignored
 * the failure of a socket it had not stored yet and waited for it for ever:
 * the phone stayed in RECONNECTING (or in joinChannel) even after the network
 * was back. Seen in about one of four tests with the network switched off.
 */
internal object NoInstantFailure : okhttp3.Interceptor {
    const val MIN_MS = 250L

    override fun intercept(chain: okhttp3.Interceptor.Chain): okhttp3.Response {
        val start = System.nanoTime()
        try {
            return chain.proceed(chain.request())
        } catch (e: java.io.IOException) {
            val left = MIN_MS - (System.nanoTime() - start) / 1_000_000
            if (left > 0) try { Thread.sleep(left) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            throw e
        }
    }
}
