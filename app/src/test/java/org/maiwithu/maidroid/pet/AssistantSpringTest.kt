package org.maiwithu.maidroid.pet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maiwithu.maidroid.pet.assistant.AssistantSpring

class AssistantSpringTest {
    private val spring = AssistantSpring().apply { resize(260f) }

    @Test fun bodyLagsTheGrabAndReboundsAfterTheWindowStops() {
        spring.grab()
        spring.move(-140f)
        assertEquals(-140f, spring.card, .01f)
        spring.advance(.016f)
        assertTrue(spring.body > spring.card)
        spring.release(0f)
        var overshoot = false
        repeat(120) {
            spring.advance(.016f)
            if (spring.body < spring.card) overshoot = true
        }
        assertTrue(overshoot)
        assertEquals(0f, spring.card, .01f)
        assertEquals(spring.card, spring.body, .01f)
        assertFalse(spring.advance(.016f))
    }

    @Test fun flingKeepsMomentumButReturnsHomeEvenWhenViewportShrinks() {
        spring.grab()
        spring.move(-95f)
        spring.release(-1000f)
        spring.advance(.008f)
        assertTrue(spring.card < -95f)
        spring.resize(52f)
        repeat(90) { spring.advance(.064f) }
        assertEquals(0f, spring.card, 0f)
        spring.grab()
        spring.move(500f)
        assertTrue(spring.card in 0f..48f)
        spring.release(5200f)
        repeat(90) { spring.advance(.064f) }
        assertEquals(0f, spring.card, 0f)
        assertEquals(0f, spring.body, .01f)
    }

    @Test fun longHoldAndInterruptedBounceReturnToTheSameRestingEdge() {
        for (distance in listOf(-300f, -60f, 160f)) {
            spring.grab()
            spring.move(distance)
            val held = spring.card
            repeat(120) { spring.advance(.016f) }
            assertEquals(held, spring.card, 0f)
            spring.release(0f)
            spring.advance(.032f)
            spring.grab()
            spring.move(-38f)
            spring.release(-1800f)
            repeat(160) { spring.advance(.010f) }
            assertFalse(spring.advance(.016f))
            assertEquals(0f, spring.card, 0f)
            assertEquals(0f, spring.body, 0f)
        }
    }

    @Test fun abruptDirectionChangeAndDismissDoNotLeaveMotionForNextShow() {
        spring.grab()
        spring.move(-800f)
        assertTrue(spring.card in -308f..-260f)
        repeat(40) { spring.advance(.016f) }
        spring.move(-90f)
        spring.advance(.016f)
        assertTrue(spring.body < spring.card)
        spring.reset()
        assertFalse(spring.dragging)
        assertFalse(spring.advance(.016f))
        assertEquals(0f, spring.card, 0f)
        assertEquals(0f, spring.body, 0f)
    }
}
