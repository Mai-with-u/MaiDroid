// 情绪只在一次唤起期间保留。所有计时由舞台帧驱动，收起后没有单独的定时器。
class Reactions {
  constructor(random = Math.random) {
    this.random = random;
    this.reset(0);
  }

  reset(now) {
    this.frame = this.transition = this.contact = null;
    this.lastPoke = this.warmUntil = this.actionAt = this.dropAt = -Infinity;
    this.action = '';
    this.count = this.shakes = this.tilt = this.lean = this.side = 0;
    this.sleep = 0;
    this.wake(now);
  }

  // 躲闪会移动命中区域。连续轻点原处或对侧脸颊时，短暂沿用原落点，不让容差逐次漂移。
  hit(feature, x, y, w, h, now) {
    const prev = this.contact;
    if (!feature && prev && now - prev.time <= 420) {
      const dx = prev.feature === 'cheek' ? Math.min(Math.abs(x - prev.x), Math.abs(w - x - prev.x)) : x - prev.x;
      if (Math.hypot(dx, y - prev.y) <= Math.min(w, h) * .06) {
        prev.time = now;
        return prev.feature;
      }
    }
    this.contact = feature ? { feature, x, y, time: now } : null;
    return feature;
  }

  wake(now) {
    if (this.idleAt > -Infinity && !this.transition) this.interrupt(now);
    this.active = now;
    this.next = now + 5500 + this.random() * 5200;
    this.idleAt = -Infinity;
    this.yawned = false;
  }

  act(action, now, side = 0) {
    this.wake(now);
    if (action === 'cheek') {
      this.count = now - this.lastPoke < 3000 ? this.count + 1 : 1;
      this.lastPoke = now;
      action = this.count >= 3 ? 'annoyed' :
        this.count === 1 && now < this.warmUntil ? 'happy' : 'puff';
      // 同侧连戳延长受力阶段。计数仍然更新，第三下可以直接转为生气。
      if (action === this.action && this.side === side && now - this.actionAt < 350) {
        if (now - this.actionAt > 130) this.interrupt(now, side);
        this.actionAt = Math.max(this.actionAt, now - 130);
        return;
      }
    }
    this.interrupt(now, side);
    this.side = side;
    this.action = action;
    this.actionAt = now;
  }

  interrupt(now, side = 0) {
    const from = this.frame;
    if (!from || !(from.head || from.poke || from.puff || from.annoyed || from.happy ||
        from.leaf || from.peek || from.glance || from.nod || from.yawn || from.dizzy || from.startled)) return;
    // 只保留实际画出的那一帧，不叠加旧动画或排队。左右换向时给头部更多转动时间。
    const duration = this.side * side < 0 && from.poke + from.annoyed > .3 ? 290 : 190;
    this.transition = { from, now, duration };
  }

  blend(target, now) {
    if (this.transition) {
      const { from, now: start, duration } = this.transition;
      const t = Math.max(0, (now - start) / duration);
      if (t >= 1) {
        this.transition = null;
      } else {
        const weight = t * t * (3 - 2 * t);
        const mix = (a, b) => a + (b - a) * weight;
        for (const key of ['side', 'glance', 'nod', 'yawn', 'puff', 'happy', 'annoyed',
          'poke', 'leaf', 'peek', 'dizzy', 'startled']) {
          target[key] = mix(from[key], target[key]);
        }
        if (from.head || target.head) {
          const head = {};
          for (const key of ['surprise', 'blush', 'shy', 'relaxed', 'side']) {
            head[key] = mix(from.head?.[key] ?? 0, target.head?.[key] ?? 0);
          }
          target.head = head;
        }
      }
    }
    this.frame = target;
    return target;
  }

  motion(pressure, tilt, shakes, now) {
    this.lean = tilt;
    if (shakes !== this.shakes) {
      this.shakes = shakes;
      this.act('shake', now);
    }
    if (Math.abs(pressure) > .25) this.wake(now);
    if (pressure < -.55 && now - this.dropAt > 950) this.dropAt = now;
  }

  sample(now, dt, idle, pat) {
    if (pat?.relaxed > .8) {
      this.warmUntil = now + 7000;
      this.lastPoke = -Infinity;
    }
    if ((!idle || pat) && now - this.active > 250) this.wake(now);
    const quiet = idle && !pat ? now - this.active : 0;
    if (quiet > 20000 && !this.yawned) {
      this.yawned = true;
      this.idleAt = now;
      this.idle = 'yawn';
      this.next = now + 8000;
    } else if (quiet < 42000 && now >= this.next) {
      this.idleAt = now;
      this.idle = this.random() < .5 ? 'glance' : 'nod';
      this.gaze = this.random() < .5 ? -1 : 1;
      this.next = now + 6400 + this.random() * 6000;
    }
    const decay = (age, ms) => Math.max(0, 1 - age / ms);
    const arc = (age, ms) => age <= 0 || age >= ms ? 0 : Math.sin(Math.PI * age / ms) ** 2;
    const age = Math.max(0, now - this.actionAt);
    const rest = now - this.idleAt;
    const shake = this.action === 'shake' ? decay(age, 2350) : 0;
    const hit = Math.min(1, age / 90) * decay(age, 950) ** 2;
    this.tilt += (this.lean - this.tilt) * (1 - Math.exp(-dt / 190));
    this.sleep += ((quiet >= 45000 ? 1 : 0) - this.sleep) *
      (1 - Math.exp(-dt / (quiet >= 45000 ? 750 : 115)));
    return this.blend({
      head: pat ?? null,
      side: this.side, tilt: this.tilt, sleep: this.sleep,
      glance: this.idle === 'glance' ? this.gaze * arc(rest, 1850) : 0,
      nod: this.idle === 'nod' ? arc(rest, 1300) : 0,
      yawn: this.idle === 'yawn' ? arc(rest, 2650) : 0,
      puff: this.action === 'puff' ? Math.min(1, age / 90) * decay(age, 1250) : 0,
      happy: this.action === 'happy' ? arc(age, 1100) : 0,
      annoyed: this.action === 'annoyed' ? Math.min(1, age / 130) * decay(age, 2200) : 0,
      poke: ['puff', 'happy', 'annoyed'].includes(this.action) ? hit : 0,
      leaf: this.action === 'leaf' ? Math.sin(age / 66) * decay(age, 1200) ** 2 : 0,
      peek: this.action === 'leaf' ? arc(age, 1050) : 0,
      dizzy: shake ? Math.sin(age / 106) * shake ** 2 : 0,
      startled: Math.max(arc(now - this.dropAt, 510), shake ? arc(age, 580) : 0)
    }, now);
  }
}
