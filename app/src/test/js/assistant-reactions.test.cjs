const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { runInNewContext } = require('node:vm');

const source = readFileSync(join(__dirname, '../../main/assets/assistant/reactions.js'), 'utf8');
const Reactions = runInNewContext(source + '\nReactions');

test('摸舒服再碰脸会笑，连戳三次扭头，冷静或收起后回到普通反应', () => {
  const actor = new Reactions();
  actor.sample(3000, 33, true, { relaxed: 1 });
  actor.act('cheek', 3400, -1);
  assert.ok(actor.sample(3900, 33, true).happy > .9);
  actor.act('cheek', 4000, 1);
  assert.ok(actor.sample(4120, 33, true).puff > .8);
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
