package org.maiwithu.maidroid.pet.assistant

/** 舞台一次只接一帧。渲染慢时合并中间动作，松手后的零位也必须送达。 */
internal class AssistantSway(private val send: (Pose, () -> Unit) -> Unit) {
    data class Pose(val pressure: Float = 0f, val tilt: Float = 0f, val shakes: Int = 0)
    private var requested = Pose()
    private var last = Pose()
    private var sending = false
    private var generation = 0

    fun offer(pressure: Float) {
        requested = requested.copy(pressure = pressure)
        flush()
    }

    fun orient(tilt: Float, shook: Boolean) {
        requested = requested.copy(tilt = tilt, shakes = requested.shakes + if (shook) 1 else 0)
        flush()
    }

    private fun flush() {
        val value = requested
        if (sending || value == last) return
        val session = generation
        sending = true
        last = value
        send(value) {
            if (generation == session) {
                sending = false
                flush()
            }
        }
    }

    fun reset() {
        generation++
        sending = false
        last = Pose()
        requested = last
    }
}
