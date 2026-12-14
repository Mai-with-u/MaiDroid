// 独立透明舞台只接收动作状态，问题、回复、截图和麦克风数据均不进入页面。
(async () => {
  const app = new PIXI.Application({
    view: document.querySelector('canvas'), backgroundAlpha: 0, autoStart: false,
    // 拖动时还要合成整张透明图层，限制离屏像素并避免额外的多重采样缓冲。
    autoDensity: true, resolution: Math.min(devicePixelRatio, 1.6), antialias: false
  });
  const labels = await fetch('labels.json').then(r => r.ok ? r.json() : {}).catch(() => ({}));
  const model = await PIXI.live2d.Live2DModel.from('model.model3.json', {
    autoInteract: false, autoUpdate: false, motionPreload: 'NONE'
  });
  app.stage.addChild(model);
  const rig = model.internalModel;
  const core = rig.coreModel;
  const parameters = core.getModel().parameters;
  const names = new Map((labels.Parameters || []).map(p => [p.Name, p.Id]));
  const ids = new Map(parameters.ids.map((id, i) => [id, i]));
  const channel = (id, value) => {
    const i = ids.get(id);
    if (i == null) return;
    const mid = parameters.defaultValues[i];
    const end = value >= 0 ? parameters.maximumValues[i] : parameters.minimumValues[i];
    core.setParameterValueByIndex(i, mid + (end - mid) * Math.min(1, Math.abs(value)));
  };
  const absolute = (id, value) => {
    if (ids.has(id)) core.setParameterValueById(id, value);
  };

  // 近景保留头顶和肩线，长身模型将胸口落在窗沿下方。
  const mesh = core.getModel().drawables;
  let left = Infinity, right = -Infinity, top = Infinity, bottom = -Infinity;
  for (let i = 0; i < mesh.count; ++i) {
    if (mesh.opacities[i] < 0.03) continue;
    const b = rig.getDrawableBounds(i);
    left = Math.min(left, b.x);
    right = Math.max(right, b.x + b.width);
    top = Math.min(top, b.y);
    bottom = Math.max(bottom, b.y + b.height);
  }
  if (!(right > left && bottom > top)) throw Error('empty');
  let baseline = 0;
  function fit() {
    const w = Math.max(1, innerWidth), h = Math.max(1, innerHeight);
    app.renderer.resize(w, h);
    const scale = Math.min(w * 1.28 / (right - left), h * 2.58 / (bottom - top));
    model.scale.set(scale);
    baseline = Math.max(h * 0.065 - top * scale, h - bottom * scale);
    model.position.set(w / 2 - (left + right) * scale / 2, baseline);
  }
  fit();
  window.addEventListener('resize', fit);

  let state = 'idle', attached = false, start = 0, last = 0, raf = 0;
  let look = 0, mouth = 0, tilt = 0, hand = 0, t = 0;
  let inertia = 0, load = 0, lid = 1;
  const mood = new Reactions();
  let motion = mood.sample(0, 0, false, null);
  window.sway = (amount, lean = 0, shakes = 0) => {
    load = Math.max(-1, Math.min(1, amount));
    mood.motion(load, lean, shakes, performance.now());
  };
  const pulse = (x, a, b) => Math.exp(-Math.pow((x - a) / b, 2));
  const sin = Math.sin;
  const pat = new HeadPat();
  let reaction = null;
  // 通用近景按头部比例命中。模型有更准确的部位位置时随骨骼更新命中范围。
  let featureAt = (x, y) => {
    const u = (x - innerWidth / 2) / Math.min(innerWidth, innerHeight);
    const v = y / innerHeight;
    if (Math.abs(u) < .105 && v < .16 && names.has('呆毛')) return 'leaf';
    if (Math.hypot(Math.abs(u) - .10, v - .56) < .069) return 'cheek';
    return null;
  };
  const canvas = app.view;
  for (const type of ['pointerdown', 'pointermove', 'pointerup', 'pointercancel', 'lostpointercapture']) {
    canvas.addEventListener(type, e => {
      if (!e.isPrimary || !raf) return;
      const now = performance.now();
      if (type === 'pointerdown') {
        const feature = featureAt(e.clientX, e.clientY);
        if (feature) {
          pat.reset();
          mood.act(feature, now, e.clientX < innerWidth / 2 ? -1 : 1);
          return;
        }
      }
      const accepted = pat.touch(type, e.pointerId, e.clientX, e.clientY, innerWidth, innerHeight, now);
      if (accepted && type === 'pointerdown') mood.act('pat', now);
      if (accepted && type === 'pointerdown') canvas.setPointerCapture(e.pointerId);
    });
  }
  canvas.addEventListener('contextmenu', e => e.preventDefault());
  window.addEventListener('blur', () => pat.reset());
  // 在物理解算前送入头部和躯干姿态，让发梢、饰品自然滞后。眼睛先看窗口，再低头。
  rig.on('afterMotionUpdate', () => {
    const nod = pulse(t, 0.47, 0.20);
    const speaking = state === 'speaking';
    channel('ParamAngleX', -0.12 * look + 0.07 * sin(t * 1.7));
    channel('ParamAngleY', -0.58 * look - 0.21 * nod + 0.05 * sin(t * 2.8) - inertia * .38);
    channel('ParamAngleZ', tilt + 0.045 * sin(t * 1.8) + inertia * .15);
    channel('ParamBodyAngleY', -0.20 * look - 0.24 * nod - inertia * .55);
    channel('ParamBodyAngleZ', tilt * 0.55 - motion.tilt * .28 + motion.dizzy * .22);
    channel(names.get('前倾'), 0.44 * look + 0.18 * nod);
    channel('ParamEyeBallY', .13 - 0.68 * look - 0.24 * pulse(t, 0.23, 0.17));
    channel('ParamEyeBallX', (attached ? -0.42 : .1) * look + .095 * pulse(t % 5.2, 3, .28));
    const blink = 1 - Math.max(pulse(t, 0.54, 0.067), pulse(t % 4.7, 3.6, 0.078), pulse(t % 8, 6.1, 0.06));
    lid = blink * (.66 + .13 * look + .18 * Math.abs(inertia) + .06 * sin(1.4*t));
    absolute('ParamEyeLOpen', lid);
    absolute('ParamEyeROpen', lid * .95);
    channel('ParamBrowLY', .3 - .2 * look);
    channel('ParamBrowRY', -.17);
    absolute('ParamMouthOpenY', mouth);
    channel('ParamMouthForm', speaking ? 0.64 : .94 - .45 * look);
  });
  // 部分模型把手臂设为物理输出，在解算之后叠加扶边的短动作，不切换用户的自定义表情。
  rig.on('beforeModelUpdate', () => {
    for (const side of ['左', '右']) {
      const amount = (side === '左' ? 1 : -1) * (0.18 + 0.74 * hand);
      for (const [key, weight] of [['大臂', 0.78], ['小臂', 0.88], ['手', 0.82]]) {
        const i = ids.get(names.get(side + key));
        if (i == null) continue;
        const value = parameters.values[i];
        const end = amount < 0 ? parameters.minimumValues[i] : parameters.maximumValues[i];
        core.setParameterValueByIndex(i, value + (end - value) * Math.abs(amount) * weight);
      }
    }
  });
  function frame(now) {
    raf = requestAnimationFrame(frame);
    if (now - last < 30) return;
    const dt = Math.min(66, now - last);
    last = now;
    reaction = pat.sample(now, dt);
    motion = mood.sample(now, dt, state === 'idle' && !attached, reaction);
    t = (now - start) / 1000;
    const follow = 1 - Math.exp(-dt / 135);
    inertia += (load - inertia) * (1 - Math.exp(-dt / 46));
    model.y = baseline + inertia * innerHeight * .048;
    const down = attached || state === 'thinking' || state === 'typing';
    look += ((down ? 0.94 : 0.78 * pulse(t, 0.45, 0.35)) - look) * follow;
    tilt += ((down ? -.08 : -.34) - tilt) * follow;
    hand = pulse(t, 0.62, 0.42) + 0.13 * look;
    mouth = state === 'speaking' ? 0.09 + 0.67 * Math.abs(sin(13*t) * sin(7*t)) : 0;
    model.update(dt);
    app.render();
  }

  // 最后在当前姿态上叠加反应，保留托腮支点、卡片惯性和朗读口型。
  const cheek = ids.has('ParamCheek') ? 'ParamCheek' : names.get('脸颊泛红');
  const adjust = (id, offset) => {
    const i = ids.get(id);
    if (i != null) core.setParameterValueByIndex(i, parameters.values[i] + offset);
  };
  rig.on('beforeModelUpdate', () => {
    if (!reaction) return;
    const { surprise, blush, shy, relaxed, side } = reaction;
    const nuzzle = relaxed * sin(t * 3.8);
    adjust('ParamAngleX', -7 * shy + 12 * side * relaxed);
    adjust('ParamAngleY', 9 * surprise - 7 * shy + 5 * relaxed + 2 * nuzzle);
    adjust('ParamAngleZ', 9 * surprise + 5 * shy + 14 * side * relaxed + 2.5 * nuzzle);
    adjust('ParamBodyAngleY', -7 * surprise + 3 * relaxed);
    adjust('ParamEyeBallX', -.55 * shy + side * surprise);
    adjust('ParamEyeBallY', .45 * surprise - .6 * shy);
    adjust('ParamBrowLY', .65 * surprise - .52 * (shy + relaxed));
    adjust('ParamBrowRY', .86 * surprise - .22 * (shy + relaxed));
    const eyes = (lid * (1 - surprise) + 1.52 * surprise) * (1 - shy * .31) * (1 - relaxed);
    absolute('ParamEyeLOpen', eyes);
    absolute('ParamEyeROpen', eyes);
    channel('ParamEyeLSmile', relaxed);
    channel('ParamEyeRSmile', relaxed);
    channel(cheek, blush);
    channel('ParamMouthForm', .94 - .45 * look - 1.25 * surprise - .68 * shy + .22 * relaxed);
    if (state !== 'speaking') absolute('ParamMouthOpenY', .43 * surprise + .1 * relaxed);
  });
  // 触摸表情优先，传感器只叠加小幅平衡动作；说话时不改嘴型。
  rig.on('beforeModelUpdate', () => {
    const { side, tilt, dizzy, puff, poke, annoyed, happy, peek, leaf,
      sleep, glance, nod, yawn, startled } = motion;
    adjust('ParamAngleZ', -9 * tilt + 9 * dizzy + 4 * leaf);
    adjust('ParamHairFront', .32 * tilt - .25 * dizzy);
    adjust('ParamHairSide', .42 * tilt - .4 * dizzy);
    if (reaction) return;
    const recoil = side * (poke + annoyed);
    const doze = sleep * (.95 + .05 * sin(t * 2.4));
    adjust('ParamAngleX', -14 * recoil + 8 * glance + 7 * dizzy);
    adjust('ParamAngleY', 9 * peek + 8 * yawn + 7 * startled - 9 * nod - 14 * doze);
    adjust('ParamAngleZ', -8 * recoil + 4 * glance - 6 * doze + 6 * happy);
    adjust('ParamEyeBallX', side * (.58 * puff - .64 * annoyed) + glance * .66 - dizzy);
    adjust('ParamEyeBallY', peek * .93 - .46 * startled);
    adjust('ParamBrowLY', .55 * startled + .52 * peek - .54 * annoyed);
    adjust('ParamBrowRY', .62 * startled + .55 * peek - .42 * annoyed);
    const closed = Math.max(sleep, yawn, happy);
    const eyes = (lid + .66 * startled + .25 * peek - .36 * annoyed) * (1 - closed);
    absolute('ParamEyeLOpen', eyes * (1 - (side > 0 ? poke : 0)));
    absolute('ParamEyeROpen', eyes * (.95 - (side < 0 ? .95 * poke : 0)));
    channel('ParamEyeLSmile', happy);
    channel('ParamEyeRSmile', happy);
    channel('ParamCheekPuff', puff);
    channel(names.get('呆毛'), leaf);
    channel(names.get('生气'), annoyed);
    if (state !== 'speaking') {
      adjust('ParamMouthForm', -1.7 * puff - 2 * annoyed - .7 * yawn - .68 * doze - .8 * startled);
      adjust('ParamMouthOpenY', .6 * yawn + .32 * startled + .15 * happy + .07 * doze);
    }
  });
  window.pose = (next, sharing) => { state = next; attached = sharing; };
  window.play = () => {
    cancelAnimationFrame(raf);
    pat.reset();
    reaction = null;
    load = inertia = look = 0;
    start = last = performance.now();
    mood.reset(start);
    tilt = 0;
    raf = requestAnimationFrame(frame);
    fit();
  };
  window.rest = () => {
    cancelAnimationFrame(raf);
    raf = 0;
    mood.reset(performance.now());
    pat.reset();
    reaction = null;
  };
  model.update(16);
  app.render();
  document.title = 'ready';
})().catch(() => { document.title = 'failed'; });
