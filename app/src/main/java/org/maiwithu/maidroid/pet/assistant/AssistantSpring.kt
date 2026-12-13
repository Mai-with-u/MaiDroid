package org.maiwithu.maidroid.pet.assistant

import kotlin.math.abs
import kotlin.math.min

/** 以 dp 为单位。拖动时手指直接牵引卡片，松手时保留抛速，角色用第二根弹簧追随支点。 */
internal class AssistantSpring {
    var card = 0f
        private set
    var body = 0f
        private set
    var dragging = false
        private set
    private var top = 0f
    private var speed = 0f
    private var bodySpeed = 0f
    private var target = 0f
    private var origin = 0f

    fun resize(travel: Float) {
        top = -travel.coerceAtLeast(0f)
        target = target.coerceIn(top, 0f)
        if (!dragging) card = card.coerceIn(top - 18f, 36f)
    }

    fun grab() {
        origin = card
        speed = 0f
        dragging = true
    }

    fun move(distance: Float) {
        val raw = origin + distance
        val limit = raw.coerceIn(top, 0f)
        val extra = raw - limit
        card = limit + extra / (2.6f + abs(extra) / 48f)
    }

    fun release(velocity: Float) {
        dragging = false
        speed = velocity.coerceIn(-2100f, 2100f)
        target = (card + speed * .088f).coerceIn(top, 0f)
    }

    fun reset() {
        card = 0f
        body = 0f
        dragging = false
        speed = 0f
        bodySpeed = 0f
        target = 0f
    }

    /** 固定上限的小步积分，低帧率下避免弹簧发散。 */
    fun advance(seconds: Float): Boolean {
        var remaining = seconds.coerceIn(0f, .064f)
        while (remaining > 0f) {
            val dt = min(remaining, 1f / 120)
            if (!dragging) {
                speed += ((target - card) * 420 - speed * 32) * dt
                card = (card + speed * dt).coerceIn(top - 24f, 40f)
            }
            bodySpeed += ((card - body) * 315 - bodySpeed * 19) * dt
            body = (body + bodySpeed * dt).coerceIn(card - 52, card + 52)
            remaining -= dt
        }
        if (abs(bodySpeed) > .4f || abs(body - card) > .08f) return true
        if (!dragging && (abs(speed) > .4f || abs(target - card) > .08f)) return true
        if (!dragging) card = target
        body = card
        speed = 0f
        bodySpeed = 0f
        return false
    }
}
