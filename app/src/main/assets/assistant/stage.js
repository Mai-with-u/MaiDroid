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
  // 原生侧只传入角色和卡片之间的相对位移，抬升时身体下沉，急停后轻微反弹。
  window.sway = amount => { load = Math.max(-1, Math.min(1, amount)); };
  const pulse = (x, a, b) => Math.exp(-Math.pow((x - a) / b, 2));
  const sin = Math.sin;
  const pat = new HeadPat();
  let reaction = null;
  const canvas = app.view;
  for (const type of ['pointerdown', 'pointermove', 'pointerup', 'pointercancel', 'lostpointercapture']) {
    canvas.addEventListener(type, e => {
      if (!e.isPrimary || !raf) return;
      const accepted = pat.touch(type, e.pointerId, e.clientX, e.clientY, innerWidth, innerHeight, performance.now());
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
    channel('ParamBodyAngleZ', tilt * 0.55);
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
    adjust('ParamBrowLY', .65 * surprise - .52 * blush);
    adjust('ParamBrowRY', .86 * surprise - .22 * blush);
    const eyes = (lid * (1 - surprise) + 1.52 * surprise) * (1 - shy * .31) * (1 - relaxed);
    absolute('ParamEyeLOpen', eyes);
    absolute('ParamEyeROpen', eyes);
    channel('ParamEyeLSmile', relaxed);
    channel('ParamEyeRSmile', relaxed);
    channel(cheek, blush * (1 - .23 * relaxed));
    channel('ParamMouthForm', .94 - .45 * look - 1.25 * surprise - .68 * shy + .22 * relaxed);
    if (state !== 'speaking') absolute('ParamMouthOpenY', .43 * surprise + .1 * relaxed);
  });
  window.pose = (next, sharing) => { state = next; attached = sharing; };
  window.play = () => {
    cancelAnimationFrame(raf);
    pat.reset();
    reaction = null;
    load = inertia = look = 0;
    start = last = performance.now();
    raf = requestAnimationFrame(frame);
    fit();
  };
  window.rest = () => {
    cancelAnimationFrame(raf);
    raf = 0;
    pat.reset();
    reaction = null;
  };
  model.update(16);
  app.render();
  document.title = 'ready';
})().catch(() => { document.title = 'failed'; });
