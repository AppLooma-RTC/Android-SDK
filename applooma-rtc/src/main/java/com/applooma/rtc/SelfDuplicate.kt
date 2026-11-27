package com.applooma.rtc

/**
 * Whether a DUPLICATE_IDENTITY disconnect was caused by this phone's own
 * reconnect rather than by the same user joining from another device.
 *
 * When the server asks a struggling phone to reconnect (a negotiation that
 * timed out on a busy multi-host room, a dropped link), the phone joins again
 * with the same identity and the server closes the old session with
 * DUPLICATE_IDENTITY. That close could reach the phone and end the new
 * session too, and apps treat DUPLICATE_IDENTITY as "signed in elsewhere" and
 * take the user out of the room (City Live, 27 Nov: 109 in one room in six
 * hours). Seen within [WINDOW_MS] of our own reconnect, it is ours: the
 * engine rejoins silently, at most [MAX_REJOINS] times in [BUDGET_MS], so a
 * real second device still wins.
 *
 * Pure Kotlin, covered by SelfDuplicateTest.
 */
internal class SelfDuplicate(private val now: () -> Long = System::currentTimeMillis) {
    companion object {
        const val WINDOW_MS = 30_000L
        const val MAX_REJOINS = 3
        const val BUDGET_MS = 10 * 60_000L
    }

    @Volatile private var lastReconnectAt = 0L
    private val rejoins = ArrayDeque<Long>()

    /** A reconnect started or finished (also a resume). */
    fun onReconnectActivity() { lastReconnectAt = now() }

    /** A new join by the app: forget everything. */
    @Synchronized fun reset() { lastReconnectAt = 0L; rejoins.clear() }

    /**
     * Called for a DUPLICATE_IDENTITY disconnect. True: rejoin silently (and
     * the attempt is counted). False: report it to the app.
     */
    @Synchronized fun shouldRejoin(): Boolean {
        val t = now()
        if (lastReconnectAt == 0L || t - lastReconnectAt > WINDOW_MS) return false
        while (rejoins.isNotEmpty() && t - rejoins.first() > BUDGET_MS) rejoins.removeFirst()
        if (rejoins.size >= MAX_REJOINS) return false
        rejoins.addLast(t)
        return true
    }
}
