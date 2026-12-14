package org.maiwithu.maidroid.pet.assistant

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import org.maiwithu.maidroid.ui.home.projectScreenGravity

/** 慢速变化决定歪头角度，短时间内连续两次反向加速才算摇晃。 */
internal class AssistantTilt {
    var lean = 0f
        private set
    private var last = -1L
    private var rotation = -1
    private var gravity = 0f
    private var peak = 0f
    private var peakTime = 0L
    private var reversals = 0
    private var quietUntil = 0L

    fun sample(x: Float, y: Float, orientation: Int, ms: Long): Boolean {
        if (!x.isFinite() || !y.isFinite()) return false
        val side = -projectScreenGravity(x, y, orientation).first
        val elapsed = ms - last
        last = ms
        if (orientation != rotation || elapsed !in 0..500) {
            rotation = orientation
            gravity = side
            peak = 0f
        }
        val impulse = side - gravity
        gravity += impulse * (1f - exp(-elapsed.coerceIn(0, 500) / 230f))
        // 量化静止时的噪声，手机放在桌上无需持续向页面发消息。
        lean = if (abs(gravity) < .5f) 0f else (gravity * 3).roundToInt().coerceIn(-20, 20) / 20f
        if (ms < quietUntil || abs(impulse) < 5f) return false
        if (peak == 0f || ms - peakTime > 340) {
            reversals = 0
        } else if (peak * impulse > 0 || ms - peakTime < 55) {
            return false
        } else {
            reversals++
        }
        peak = impulse
        peakTime = ms
        if (reversals < 2) return false
        quietUntil = ms + 2600
        peak = 0f
        return true
    }
}
