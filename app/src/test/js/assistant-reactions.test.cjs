const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { runInNewContext } = require('node:vm');

const source = readFileSync(join(__dirname, '../../main/assets/assistant/reactions.js'), 'utf8');
const Reactions = runInNewContext(source + '\nReactions');

test('躲闪后原地连戳和左右交替仍能命中，换部位或停手后取消落点', () => {
  const actor = new Reactions();
  const hit = (part, x, y, t) => actor.hit(part, x, y, 340, 366, t);
  assert.equal(hit('cheek', 195, 208, 0), 'cheek');
  assert.equal(hit(null, 195, 208, 160), 'cheek');
  assert.equal(hit(null, 140, 210, 320), 'cheek');
  assert.equal(hit(null, 195, 208, 480), 'cheek');
  assert.equal(hit(null, 170, 105, 540), null);
  assert.equal(hit(null, 195, 208, 600), null);
  assert.equal(hit('leaf', 150, 32, 700), 'leaf');
  assert.equal(hit(null, 150, 32, 860), 'leaf');
  assert.equal(hit(null, 150, 32, 1500), null);
  hit('cheek', 195, 208, 1600);
  actor.reset(1610);
  assert.equal(hit(null, 195, 208, 1620), null);
});

test('连续戳同侧不会回正，换边途中再打断从刚画出的角度接上', () => {
  const actor = new Reactions();
  const frame = t => actor.sample(t, 40, true, null);
  const recoil = m => m.side * (m.poke + m.annoyed);
  for (let i = 0; i < 8; i++) {
    const now = i * 160;
    const previous = frame(now);
    actor.act('cheek', now, 1);
    const next = frame(now);
    assert.equal(recoil(next), recoil(previous));
    if (i > 3) assert.ok(next.annoyed > .5);
    for (let t = 40; t < 160; t += 40) frame(now + t);
  }
  const start = frame(1280);
  actor.act('cheek', 1280, -1);
  assert.equal(recoil(frame(1280)), recoil(start));
  const mid = frame(1400);
  assert.ok(recoil(mid) < recoil(start));
  actor.act('cheek', 1400, 1);
  assert.equal(recoil(frame(1400)), recoil(mid));
  assert.ok(recoil(frame(1800)) > .4);
  assert.equal(recoil(frame(4300)), 0);
});

test('摸头闭眼笑可以平滑接到戳脸，收起时不保留过渡', () => {
  const actor = new Reactions();
  const held = { relaxed: 1, shy: 0, surprise: 0, blush: 0, side: .6 };
  actor.sample(3000, 40, true, held);
  actor.act('cheek', 3000, 1);
  assert.equal(actor.sample(3000, 40, true, null).head.relaxed, 1);
  const mid = actor.sample(3100, 40, true, null);
  assert.ok(mid.head.relaxed > 0 && mid.head.relaxed < 1);
  assert.ok(mid.poke > 0);
  actor.reset(3120);
  const stopped = actor.sample(3160, 40, true, null);
  assert.equal(stopped.head, null);
  assert.equal(stopped.poke, 0);
});

test('摸舒服再碰脸会笑，连戳三次扭头，冷静或收起后回到普通反应', () => {
  const actor = new Reactions();
  actor.sample(3000, 33, true, { relaxed: 1 });
  actor.act('cheek', 3400, -1);
  assert.ok(actor.sample(3900, 33, true).happy > .9);
  actor.act('cheek', 4000, 1);
  assert.ok(actor.sample(4120, 33, true).puff > 0);
  assert.ok(actor.sample(4200, 33, true).puff > .8);
  actor.act('cheek', 4500, 1);
  assert.ok(actor.sample(4700, 33, true).annoyed > .8);
  actor.act('cheek', 12000, 1);
  assert.equal(actor.action, 'puff');
  actor.sample(12100, 33, true, { relaxed: 1 });
  actor.reset(12120);
  actor.act('cheek', 12300, -1);
  assert.equal(actor.action, 'puff');
});

test('叶片回弹后停下，抬眼动作不会重复播放', () => {
  const actor = new Reactions();
  actor.act('leaf', 1000);
  assert.ok(actor.sample(1100, 33, true).leaf > 0);
  assert.ok(actor.sample(1300, 33, true).leaf < 0);
  assert.ok(actor.sample(1520, 33, true).peek > .95);
  assert.equal(actor.sample(2300, 33, true).leaf, 0);
  assert.equal(actor.sample(2300, 33, true).peek, 0);
});

test('待机会左右看、点头、打哈欠和打盹，开始对话即唤醒', () => {
  const actor = new Reactions(() => 0);
  actor.sample(5600, 33, true);
  assert.ok(actor.sample(6500, 33, true).glance < -.9);
  const other = new Reactions(() => .8);
  other.sample(10000, 33, true);
  assert.ok(other.sample(10650, 33, true).nod > .9);
  actor.sample(20050, 33, true);
  assert.ok(actor.sample(21350, 33, true).yawn > .95);
  for (let t = 45000; t < 49000; t += 40) actor.sample(t, 40, true);
  assert.ok(actor.sample(49000, 40, true).sleep > .99);
  for (let t = 49040; t < 99000; t += 40) actor.sample(t, 40, false);
  const awake = actor.sample(99000, 40, false);
  assert.ok(awake.sleep < .01);
  assert.equal(awake.yawn, 0);
});

test('持续倾斜、摇晃和突然下拉各自触发，传感器重复帧不会重启摇晃', () => {
  const actor = new Reactions();
  actor.motion(0, -1, 0, 0);
  assert.ok(actor.sample(40, 40, true).tilt < 0);
  actor.motion(0, 1, 1, 400);
  assert.ok(actor.sample(640, 40, true).startled > .8);
  actor.motion(0, 0, 1, 3000);
  assert.equal(Math.abs(actor.sample(3100, 33, true).dizzy), 0);
  actor.motion(-.85, 0, 1, 3300);
  assert.ok(actor.sample(3550, 33, true).startled > .9);
  actor.reset(3650);
  assert.equal(actor.sample(3700, 33, true).startled, 0);
});
