package com.applooma.rtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RejoinPolicyTest {
    @Test fun `only a reconnect that gave up is continued`() {
        assertTrue(RejoinPolicy.gaveUp(true, ConnectionReasons.fromEngineName("UNKNOWN_REASON")))
        assertTrue(RejoinPolicy.gaveUp(true, ConnectionReasons.fromEngineName(null)))
        assertTrue(RejoinPolicy.gaveUp(true, ConnectionReasons.fromEngineName("SIGNAL_CLOSE")))
        assertFalse(RejoinPolicy.gaveUp(false, AppConnectionReason.UNKNOWN))
        for (n in listOf("PARTICIPANT_REMOVED", "ROOM_DELETED", "DUPLICATE_IDENTITY", "CLIENT_INITIATED"))
            assertFalse(n, RejoinPolicy.gaveUp(true, ConnectionReasons.fromEngineName(n)))
    }

    @Test fun `the time counts from when the connection was lost`() {
        assertEquals(82_000L, RejoinPolicy.timeLeftMs(1_000, 39_000, 120_000))
        assertEquals(0L, RejoinPolicy.timeLeftMs(0, 120_000, 120_000))
        assertEquals(0L, RejoinPolicy.timeLeftMs(0, 1, 0))
        assertEquals(600_000L, RejoinPolicy.timeLeftMs(0, 0, Long.MAX_VALUE))
    }

    @Test fun `a refused token stops, a network error does not`() {
        assertTrue(RejoinPolicy.isRefused(RuntimeException("join", RuntimeException("invalid token: token is expired (exp)"))))
        assertTrue(RejoinPolicy.isRefused(RuntimeException("HTTP 401")))
        assertFalse(RejoinPolicy.isRefused(java.net.UnknownHostException("Unable to resolve host")))
        assertFalse(RejoinPolicy.isRefused(java.net.SocketException("socket failed: EACCES (Permission denied)")))
        assertFalse(RejoinPolicy.isRefused(java.net.ConnectException("failed to connect to /10.0.0.1 (port 34013)")))
    }

    @Test fun `an instant connection failure is held back`() {
        val port = java.net.ServerSocket(0).use { it.localPort }
        val http = okhttp3.OkHttpClient.Builder().addInterceptor(NoInstantFailure).build()
        val start = System.nanoTime()
        try {
            http.newCall(okhttp3.Request.Builder().url("http://127.0.0.1:$port/").build()).execute().close()
            org.junit.Assert.fail("nothing listens there")
        } catch (_: java.io.IOException) {}
        assertTrue((System.nanoTime() - start) / 1_000_000 >= NoInstantFailure.MIN_MS - 5)
    }
}
