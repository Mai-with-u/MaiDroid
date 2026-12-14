package org.maiwithu.maidroid.pet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maiwithu.maidroid.pet.assistant.AssistantTilt

class AssistantTiltTest {
    private val tilt = AssistantTilt()

    @Test fun stationaryNoiseAndRotationDoNotTriggerShake() {
        repeat(50) {
            assertFalse(tilt.sample(if (it % 2 == 0) .2f else -.2f, 9f, 0, it * 40L))
            assertEquals(0f, tilt.lean, 0f)
        }
        assertFalse(tilt.sample(0f, 7f, 1, 2000))
        assertEquals(1f, tilt.lean, 0f)
        assertFalse(tilt.sample(0f, 7f, 3, 2040))
        assertEquals(-1f, tilt.lean, 0f)
        assertFalse(tilt.sample(Float.NaN, 7f, 3, 2080))
    }

    @Test fun shakeRequiresReversalsAndHasCooldown() {
        assertFalse(tilt.sample(0f, 9f, 0, 0))
        assertFalse(tilt.sample(8f, 9f, 0, 100))
        assertFalse(tilt.sample(-8f, 9f, 0, 220))
        assertTrue(tilt.sample(8f, 9f, 0, 340))
        repeat(10) { assertFalse(tilt.sample(if (it % 2 == 0) 9f else -9f, 9f, 0, 460L + it * 120)) }
        assertFalse(tilt.sample(0f, 9f, 0, 4000))
        assertFalse(tilt.sample(-8f, 9f, 0, 4100))
    }
}
