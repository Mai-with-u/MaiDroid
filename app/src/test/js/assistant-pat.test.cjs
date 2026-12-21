const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { runInNewContext } = require('node:vm');

// 直接运行舞台加载的手势逻辑，测试无需用户模型和 WebGL。
const source = readFileSync(join(__dirname, '../../main/assets/assistant/pat.js'), 'utf8');
const HeadPat = runInNewContext(source + '\nHeadPat');
const touch = (pat, kind, time, x = 170, y = 95, id = 1) =>
  pat.touch('pointer' + kind, id, x, y, 340, 366, time);

test('轻点先受惊再脸红，抬手后恢复', () => {
  const pat = new HeadPat();
  touch(pat, 'down', 0);
  touch(pat, 'up', 30);
  assert.equal(pat.sample(120, 33).surprise, 1);
  assert.equal(pat.sample(120, 33).blush, 0);
  assert.ok(pat.sample(820, 33).shy > .7);
  assert.equal(pat.sample(820, 33).relaxed, 0);
  assert.equal(pat.sample(1800, 33), null);
});

test('顺着头发摸更快放松，短暂停顿后继续摸不会重复受惊', () => {
  const pat = new HeadPat();
  const still = new HeadPat();
  touch(pat, 'down', 0);
  touch(still, 'down', 0);
  touch(pat, 'move', 600, 90);
  touch(pat, 'move', 900, 240);
  assert.ok(pat.sample(1600, 33).relaxed > still.sample(1600, 33).relaxed);
  assert.equal(pat.sample(2400, 33).relaxed, 1);
  assert.ok(pat.sample(2400, 33).side > 0);
  touch(pat, 'up', 2500);
  touch(pat, 'down', 2700);
  assert.equal(pat.sample(2820, 33).surprise, 0);
  assert.equal(pat.sample(2820, 33).relaxed, 1);
});

test('害羞时脸红，闭眼微笑时褪净，松手睁眼也不返红', () => {
  const pat = new HeadPat();
  touch(pat, 'down', 0);
  assert.equal(pat.sample(900, 33).blush, 1);
  const midway = pat.sample(1875, 33);
  assert.ok(midway.blush > 0 && midway.blush < 1);
  assert.equal(pat.sample(2600, 33).blush, 0);
  touch(pat, 'up', 2800);
  assert.equal(pat.sample(3800, 33).blush, 0);
  assert.equal(pat.sample(4600, 33), null);
});

test('肩膀、窗沿、横屏空白和第二根手指不会误触，滑出和离场结束动作', () => {
  const pat = new HeadPat();
  assert.equal(touch(pat, 'down', 0, 170, 275), false);
  assert.equal(touch(pat, 'down', 0, 170, 365), false);
  assert.equal(pat.touch('pointerdown', 1, 80, 50, 550, 140, 10), false);
  assert.equal(touch(pat, 'down', 80), true);
  assert.equal(touch(pat, 'down', 90, 140, 100, 2), false);
  touch(pat, 'up', 100, 140, 100, 2);
  assert.equal(pat.pointer, 1);
  touch(pat, 'move', 120, 170, 330);
  assert.equal(pat.pointer, null);
  touch(pat, 'down', 3200);
  touch(pat, 'cancel', 3300);
  assert.equal(pat.pointer, null);
  pat.reset();
  assert.equal(pat.sample(3400, 33), null);
});
