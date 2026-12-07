package com.applooma.rtc

/**
 * What to do about a remote picture stuck at 0 fps, and how often.
 *
 * Until 1.0.0 every recovery dropped and re-took the subscription. That
 * renegotiates the connection, and two of them close together (the watchdog
 * plus an app calling [AppEngine.resubscribe], or two users stalled in the
 * same second) could remove the same stream twice and abort the process in
 * the media library ("unexpected stream"): the user was thrown out of the
 * room. It was also the wrong remedy while the server itself had paused the
 * video for a weak downlink, which is most stalls in a crowded room.
 *
 * Now:
 *  - nothing while the server reports the stream paused; it resumes it itself;
 *  - first a REFRESH: the stream is switched off and on again without
 *    touching the subscription, so nothing is renegotiated and the sender is
 *    asked for a new key frame;
 *  - only after two refreshes did not bring the picture back, one RESUBSCRIBE,
 *    never two at once and at most one a minute for the whole room;
 *  - at most one recovery per user in 15 s, whoever asks for it.
 *
 * Pure Kotlin, covered by StallRecoveryTest.
 */
internal class StallRecovery {
    enum class Action { NONE, REFRESH, RESUBSCRIBE }

    companion object {
        const val PER_USER_GAP_MS = 15_000L
        /** Between any two recoveries, so two stalled users are not handled in the same moment. */
        const val BETWEEN_USERS_GAP_MS = 2_000L
        const val RESUBSCRIBE_GAP_MS = 60_000L
        const val REFRESHES_BEFORE_RESUBSCRIBE = 2
        /** A recovery that never reported back stops blocking the others after this. */
        const val IN_FLIGHT_MAX_MS = 10_000L
    }

    private val lastAt = HashMap<String, Long>()
    private val refreshes = HashMap<String, Int>()
    private var inFlightSince = 0L
    private var inFlight = false
    private var lastAnyAt = Long.MIN_VALUE / 2
    private var lastResubscribeAt = Long.MIN_VALUE / 2

    /**
     * The recovery to run now for [uid]; the caller must call [finished]
     * when a REFRESH or RESUBSCRIBE is over. [canRefresh] is false where
     * switching the stream off and on has no effect (adaptive stream).
     */
    @Synchronized
    fun next(uid: String, now: Long, serverPaused: Boolean, canRefresh: Boolean = true): Action {
        if (serverPaused) return Action.NONE
        if (inFlight && now - inFlightSince < IN_FLIGHT_MAX_MS) return Action.NONE
        if (now - (lastAt[uid] ?: Long.MIN_VALUE / 2) < PER_USER_GAP_MS) return Action.NONE
        if (now - lastAnyAt < BETWEEN_USERS_GAP_MS) return Action.NONE
        val tried = refreshes[uid] ?: 0
        val action = when {
            canRefresh && tried < REFRESHES_BEFORE_RESUBSCRIBE -> Action.REFRESH
            now - lastResubscribeAt >= RESUBSCRIBE_GAP_MS -> Action.RESUBSCRIBE
            canRefresh -> Action.REFRESH
            else -> Action.NONE
        }
        if (action == Action.NONE) return action
        if (action == Action.REFRESH) refreshes[uid] = tried + 1 else { refreshes.remove(uid); lastResubscribeAt = now }
        lastAt[uid] = now; lastAnyAt = now; inFlight = true; inFlightSince = now
        return action
    }

    @Synchronized fun finished() { inFlight = false }

    /** Frames are arriving again: the next stall starts with a refresh. */
    @Synchronized fun recovered(uid: String) { refreshes.remove(uid) }

    @Synchronized fun forget(uid: String) { refreshes.remove(uid); lastAt.remove(uid) }

    @Synchronized fun clear() {
        lastAt.clear(); refreshes.clear(); inFlight = false
        lastAnyAt = Long.MIN_VALUE / 2; lastResubscribeAt = Long.MIN_VALUE / 2
    }
}
