package org.maiwithu.maidroid.pet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maiwithu.maidroid.pet.assistant.AssistantConversation
import org.maiwithu.maidroid.pet.assistant.AssistantScreen

class AssistantConversationTest {
    private val session = AssistantConversation("bot")
    private val reply = PetReply("bot", "message", "你好")

    @Test
    fun screenshotRequiresExplicitSelectionAndIsUsedOnce() {
        val screen = AssistantScreen<String>(true)
        screen.receive("first")
        assertNull(screen.consume())
        screen.toggle()
        screen.toggle()
        assertNull(screen.consume())
        screen.toggle()
        screen.receive("late")
        assertEquals("first", screen.consume())
        assertNull(screen.preview)
        screen.toggle()
        assertNull(screen.consume())
    }

    @Test
    fun closingSessionDiscardsEvenSelectedScreenshot() {
        val screen = AssistantScreen<String>(true)
        screen.receive("private")
        screen.toggle()
        screen.clear()
        assertNull(screen.preview)
        assertNull(screen.consume())
    }

    @Test
    fun disabledOrProtectedScreenNeverAttaches() {
        for (expected in listOf(false, true)) {
            val screen = AssistantScreen<String>(expected)
            screen.receive(null)
            screen.receive("late")
            screen.toggle()
            assertFalse(screen.attached)
            assertNull(screen.consume())
        }
    }

    @Test
    fun earlyReplyWaitsForReceiptAndIsSpokenOnce() {
        val id = session.begin()
        assertFalse(session.receive(reply))
        assertFalse(session.receive(reply))
        assertEquals(listOf(reply), session.confirm(id))
        assertFalse(session.receive(reply))
        assertTrue(session.receive(reply.copy(messageId = "second")))
    }

    @Test
    fun interruptedTurnCannotResumeFromLateReceipt() {
        val old = session.begin()
        assertFalse(session.receive(reply))
        session.reset()
        val fresh = session.begin()
        assertTrue(session.confirm(old).isEmpty())
        assertTrue(session.confirm(fresh).isEmpty())
        assertFalse(session.receive(reply))
        session.reset()
        assertFalse(session.receive(reply.copy(messageId = "late")))
    }

    @Test
    fun ignoresUnsolicitedDuplicateAndOtherBotReplies() {
        assertFalse(session.receive(reply))
        session.confirm(session.begin())
        assertFalse(session.receive(reply))
        assertFalse(session.receive(reply.copy(botId = "other", messageId = "new")))
        assertFalse(session.receive(reply.copy(messageId = "")))
        assertTrue(session.receive(reply.copy(messageId = "new")))
    }
}
