package org.maiwithu.maidroid.pet.assistant

/** 舞台一次只接一帧。渲染慢时合并中间动作，松手后的零位也必须送达。 */
internal class AssistantSway(private val send: (Float, () -> Unit) -> Unit) {
    private var requested = 0f
    private var last = 0f
    private var sending = false
    private var generation = 0

    fun offer(value: Float) {
        requested = value
        if (sending || value == last) return
        val session = generation
        sending = true
        last = value
        send(value) {
            if (generation == session) {
                sending = false
                offer(requested)
            }
        }
    }

    fun reset() {
        generation++
        sending = false
        last = 0f
        requested = 0f
    }
}
