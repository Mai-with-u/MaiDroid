// 手势留在本地画布。只在模型绘制时采样一次，手指移动不触发额外渲染。
class HeadPat {
  constructor() { this.reset(); }

  reset() {
    this.pointer = null;
    this.start = this.end = -Infinity;
    this.distance = this.direction = this.target = 0;
  }

  // 用舞台高度限定头顶的宽度，键盘弹出后不把两侧空白也算作头发。
  touch(kind, id, x, y, w, h, now) {
    const u = (x - w / 2) / Math.max(1, Math.min(w * .33, h * .31));
    const v = (y / Math.max(h, 1) - .32) / .29;
    const radius = u * u + v * v;
    if (kind === 'pointerdown') {
      if (this.pointer !== null || radius > 1) return false;
      // 短时间换手或抬手再摸，延续刚才的情绪，避免反复受惊。
      if (now - this.end > 650) {
        this.start = now;
        this.distance = 0;
      }
      this.pointer = id;
    } else {
      if (this.pointer !== id) return false;
      if (kind !== 'pointermove' || radius > 1.45) {
        this.pointer = null;
        this.end = now;
        return false;
      }
      this.distance = Math.min(3, this.distance + Math.hypot(u - this.target, v - this.lastY));
    }
    this.target = u;
    this.lastY = v;
    return true;
  }

  sample(now, dt) {
    const ease = x => {
      const k = Math.max(0, Math.min(1, x));
      return k * k * (3 - 2 * k);
    };
    const held = this.pointer !== null;
    const since = now - this.start;
    const duration = held ? since : this.end - this.start;
    const fade = held ? 1 : 1 - ease((now - this.end - 420) / 1250);
    if (!fade) return null;
    this.direction += (this.target - this.direction) * (1 - Math.exp(-dt / 180));
    const surprise = ease(since / 105) * (1 - ease((since - 165) / 270));
    const warmth = ease((since - 210) / 580) * fade;
    // 轻点只会有些害羞；来回抚摸比静静按住更快放松。
    const progress = ease((duration - 1200 + this.distance * 150) / 1350);
    // 红晕在闭眼前褪净。松手时单独淡出表情，不倒放从害羞到放松的过程。
    const blush = warmth * (1 - ease(progress / .85));
    return { surprise, blush, shy: warmth * (1 - progress), relaxed: progress * fade, side: this.direction };
  }
}
