// 独立透明舞台只接收动作状态，问题、回复、截图和麦克风数据均不进入页面。
(async () => {
  const app = new PIXI.Application({
    view: document.querySelector('canvas'), backgroundAlpha: 0, autoStart: false,
    autoDensity: true, resolution: Math.min(devicePixelRatio, 2), antialias: true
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

  // 按实际可见网格取景，去掉画布空白。长身模型截取上半身，短身模型保留完整轮廓。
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
  function fit() {
    const w = Math.max(1, innerWidth), h = Math.max(1, innerHeight);
    app.renderer.resize(w, h);
    const scale = Math.min(w * 0.84 / (right - left), h * 1.86 / (bottom - top));
    model.scale.set(scale);
    model.position.set(w / 2 - (left + right) * scale / 2,
      Math.max(h * 0.055 - top * scale, h - bottom * scale));
  }
  fit();
  window.addEventListener('resize', fit);

  let state = 'idle', attached = false, start = 0, last = 0, raf = 0;
  let look = 0, mouth = 0, tilt = 0, hand = 0, t = 0;
  const pulse = (x, a, b) => Math.exp(-Math.pow((x - a) / b, 2));
  const sin = Math.sin;
  // 在物理解算前送入头部和躯干姿态，让发梢、饰品自然滞后。眼睛先看窗口，再低头。
  rig.on('afterMotionUpdate', () => {
    const nod = pulse(t, 0.47, 0.20);
    const speaking = state === 'speaking';
    channel('ParamAngleX', -0.12 * look + 0.07 * sin(t * 1.7));
    channel('ParamAngleY', -0.79 * look - 0.21 * nod + 0.05 * sin(t * 2.8));
    channel('ParamAngleZ', tilt + 0.045 * sin(t * 1.8));
    channel('ParamBodyAngleY', -0.20 * look - 0.24 * nod);
    channel('ParamBodyAngleZ', tilt * 0.55);
    channel(names.get('前倾'), 0.44 * look + 0.18 * nod);
    channel('ParamEyeBallY', -0.64 * look - 0.24 * pulse(t, 0.23, 0.17));
    channel('ParamEyeBallX', (attached ? -0.42 : 0.055 * sin(t * 2.4)) * look);
    const blink = 1 - Math.max(pulse(t, 0.54, 0.067), pulse(t % 4.7, 3.6, 0.078), pulse(t % 8, 6.1, 0.06));
    absolute('ParamEyeLOpen', blink);
    absolute('ParamEyeROpen', blink);
    absolute('ParamMouthOpenY', mouth);
    channel('ParamMouthForm', speaking ? 0.58 : 0.25);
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
    t = (now - start) / 1000;
    const follow = 1 - Math.exp(-dt / 135);
    const down = attached || state === 'thinking' || state === 'typing';
    look += ((down ? 0.94 : 0.78 * pulse(t, 0.45, 0.35)) - look) * follow;
    tilt += ((state === 'listening' ? -0.22 : down ? 0.14 : 0) - tilt) * follow;
    hand = pulse(t, 0.62, 0.42) + 0.13 * look;
    mouth = state === 'speaking' ? 0.09 + 0.67 * Math.abs(sin(13*t) * sin(7*t)) : 0;
    model.update(dt);
    app.render();
  }
  window.pose = (next, sharing) => { state = next; attached = sharing; };
  window.play = () => {
    cancelAnimationFrame(raf);
    start = last = performance.now();
    raf = requestAnimationFrame(frame);
    fit();
  };
  window.rest = () => cancelAnimationFrame(raf);
  model.update(16);
  app.render();
  document.title = 'ready';
})().catch(() => { document.title = 'failed'; });
