// 情绪只在一次唤起期间保留。所有计时由舞台帧驱动，收起后没有单独的定时器。
class Reactions {
  constructor(random = Math.random) {
    this.random = random;
    this.reset(0);
  }

  reset(now) {
    this.lastPoke = this.warmUntil = this.actionAt = this.dropAt = -Infinity;
    this.action = '';
    this.count = this.shakes = this.tilt = this.lean = this.side = 0;
    this.sleep = 0;
    this.wake(now);
  }

  wake(now) {
    this.active = now;
    this.next = now + 5500 + this.random() * 5200;
    this.idleAt = -Infinity;
    this.yawned = false;
  }

  act(action, now, side = 0) {
    this.wake(now);
    this.side = side;
    this.action = action;
    this.actionAt = now;
    if (action === 'cheek') {
      this.count = now - this.lastPoke < 3000 ? this.count + 1 : 1;
      this.lastPoke = now;
      this.action = this.count >= 3 ? 'annoyed' :
        this.count === 1 && now < this.warmUntil ? 'happy' : 'puff';
    }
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
    return {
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
    };
  }
}
