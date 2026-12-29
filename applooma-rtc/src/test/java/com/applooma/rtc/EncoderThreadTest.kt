package com.applooma.rtc

import com.applooma.rtc.AppLoomaVideoEncoderFactory.EncoderThread
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class EncoderThreadTest {
    private val idleMs = 50L

    /** Camera off for longer than the idle time, then leaveChannel. */
    @Test fun releaseAfterALongPauseRunsOnTheEncodersThread() {
        val t = EncoderThread(idleMs)
        val init = t.run { Thread.currentThread() }
        Thread.sleep(idleMs * 6)
        assertSame(init, t.runLast { Thread.currentThread() })
    }

    /** Camera off, on again, several times. */
    @Test fun encodingAfterLongPausesStaysOnTheEncodersThread() {
        val t = EncoderThread(idleMs)
        val init = t.run { Thread.currentThread() }
        repeat(3) {
            Thread.sleep(idleMs * 4)
            assertSame(init, t.run { Thread.currentThread() })
        }
    }

    @Test fun theThreadEndsAfterTheRelease() {
        val t = EncoderThread(idleMs)
        val thread = t.runLast { Thread.currentThread() }
        thread.join(5_000)
        assertFalse(thread.isAlive)
    }

    /** The engine starts the same encoder again after a release. */
    @Test fun startedAgainAfterTheReleaseItHoldsItsNewThread() {
        val t = EncoderThread(idleMs)
        val first = t.runLast { Thread.currentThread() }
        first.join(5_000)
        val second = t.run { Thread.currentThread() }
        assertNotSame(first, second)
        Thread.sleep(idleMs * 6)
        assertSame(second, t.runLast { Thread.currentThread() })
    }

    @Test fun restartedWithinTheIdleTimeTheThreadIsKept() {
        val t = EncoderThread(idleMs)
        repeat(50) {
            t.runLast { }
            val init = t.run { Thread.currentThread() }
            Thread.sleep(3)
            assertSame(init, t.run { Thread.currentThread() })
        }
    }
}
