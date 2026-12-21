package org.maiwithu.maidroid.pet

import org.junit.Assert.assertEquals
import org.junit.Test
import org.maiwithu.maidroid.pet.assistant.AssistantSway

class AssistantSwayTest {
    private val calls = mutableListOf<Float>()
    private val replies = ArrayDeque<() -> Unit>()
    private val sway = AssistantSway { value, done ->
        calls.add(value.pressure)
        replies.add(done)
    }

    @Test fun motionAndCardShareOneQueueWithoutLosingAShake() {
        val poses = mutableListOf<AssistantSway.Pose>()
        val queue = AssistantSway { pose, done -> poses.add(pose); replies.add(done) }
        queue.offer(-.3f)
        queue.orient(.4f, true)
        repeat(30) { queue.orient(.5f, false) }
        queue.offer(0f)
        assertEquals(1, poses.size)
        replies.removeFirst()()
        assertEquals(AssistantSway.Pose(0f, .5f, 1), poses.last())
        replies.removeFirst()()
        queue.orient(.5f, false)
        assertEquals(2, poses.size)
    }

    @Test fun rapidRegrabsWhileRendererIsStalledKeepOnlyTheLatestPose() {
        sway.offer(.8f)
        repeat(144) { sway.offer(if (it % 2 == 0) -1f else 1f) }
        assertEquals(listOf(.8f), calls)
        replies.removeFirst()()
        assertEquals(listOf(.8f, 1f), calls)
        sway.offer(-.2f)
        sway.offer(0f)
        replies.removeFirst()()
        replies.removeFirst()()
        assertEquals(listOf(.8f, 1f, 0f), calls)
        assertEquals(0, replies.size)
    }

    @Test fun staleCallbackCannotWakeHiddenModelOrOverwriteNextGesture() {
        sway.offer(1f)
        sway.offer(.5f)
        sway.reset()
        sway.offer(-1f)
        sway.offer(0f)
        replies.removeFirst()()
        assertEquals(listOf(1f, -1f), calls)
        replies.removeFirst()()
        assertEquals(listOf(1f, -1f, 0f), calls)
    }
}
