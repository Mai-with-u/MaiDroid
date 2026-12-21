package org.maiwithu.maidroid.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SshRecoveryTest {
    @Test fun reportsOnlyExhaustionAndConfirmsOnce() {
        val retry = SshRecovery()
        assertNull(retry.waitMs(1, 0))
        assertFalse(retry.confirmRunning())
        assertEquals(5_000L, retry.waitMs(137, 100))
        assertTrue(retry.confirmRunning())
        assertFalse(retry.confirmRunning())
        assertEquals(30_000L, retry.waitMs(137, 40_000))
        assertNull(retry.waitMs(137, 50))
        assertEquals(5_000L, retry.waitMs(137, 600_000))
        retry.reset()
        assertFalse(retry.confirmRunning())
        assertEquals(5_000L, retry.waitMs(137, 20))
    }
}
