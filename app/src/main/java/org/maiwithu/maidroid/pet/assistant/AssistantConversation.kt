package org.maiwithu.maidroid.pet.assistant

import org.maiwithu.maidroid.pet.PetReply

/** 仅接受本次唤起的首个截图回调；用户选中后，提交一次即撤销授权并释放引用。 */
internal class AssistantScreen<T : Any>(private var expected: Boolean) {
    var preview: T? = null
        private set
    var attached = false
        private set

    fun receive(image: T?) {
        if (!expected) return
        expected = false
        preview = image
    }

    fun toggle() {
        attached = !attached && preview != null
    }

    fun consume(): T? {
        if (!attached) return null
        return preview.also { clear() }
    }

    fun clear() {
        expected = false
        attached = false
        preview = null
    }
}

/** 每次唤起单独创建。HTTP 确认和 WS 回复可能乱序，确认前不播报任何消息。 */
internal class AssistantConversation(private val botId: String) {
    private val seen = mutableSetOf<String>()
    private val early = mutableListOf<PetReply>()
    private var sending = false
    private var accepted = false
    var turn = 0
        private set

    fun begin(): Int {
        reset()
        sending = true
        return turn
    }

    fun reset() {
        turn++
        sending = false
        accepted = false
        early.clear()
    }

    fun confirm(id: Int): List<PetReply> {
        if (turn != id || !sending) return emptyList()
        sending = false
        accepted = true
        return early.toList().also { early.clear() }
    }

    fun receive(reply: PetReply): Boolean {
        if (reply.botId != botId || reply.messageId.isBlank() || !seen.add(reply.messageId)) return false
        if (sending) early.add(reply)
        return accepted
    }
}
