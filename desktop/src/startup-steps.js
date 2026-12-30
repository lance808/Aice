/* Aice 启动步骤：把 startup-timing.json 的真实时间戳映射为启动页步骤耗时；无有效记录时返回 null 由页面回退动画估算。 */
(function () {
  'use strict';
  const STEPS = [
    { key: 'config', label: '读取本地配置', detail: 'config loaded' },
    { key: 'env', label: '检查运行环境', detail: 'env ready' },
    { key: 'gateway', label: '启动本地网关', detail: 'gateway listening' },
    { key: 'capability', label: '启动能力服务', detail: 'capability ready' },
    { key: 'ready', label: '等待服务就绪', detail: 'health check ok' },
  ];
  function marksOf(timing) { // 提取真实阶段时间戳并计算双服务共同就绪时刻。
    if (!timing || !timing.script || !Array.isArray(timing.script.marks)) return null;
    const marks = {};
    timing.script.marks.forEach((mark) => {
      if (mark && typeof mark.name === 'string' && Number.isFinite(Number(mark.at))) marks[mark.name] = Number(mark.at);
    });
    if (!marks.scriptStart) return null;
    if (marks.capabilityHealthy && marks.gatewayHealthy) marks.serviceReady = Math.max(marks.capabilityHealthy, marks.gatewayHealthy);
    return marks;
  }
  function isFresh(timing, requestedAt) { // requestedAt 为本次启动发起时刻；早于它的记录属于上一次启动，不能展示。
    if (!timing) return false;
    if (!requestedAt) return true;
    const helper = timing.helper || {};
    const started = Number(helper.helperStarted || (timing.script && timing.script.startedAt) || 0);
    return !started || started >= requestedAt - 1500;
  }
  function compute(timing, requestedAt, variant) { // 返回真实步骤视图；无有效时间戳时返回 null。
    if (!isFresh(timing, requestedAt)) return null;
    const marks = marksOf(timing);
    if (!marks) return null;
    const helper = timing.helper || {};
    const finished = Number(helper.helperFinished || 0);
    const defs = [
      ['config', marks.scriptStart, marks.envLoaded],
      ['env', marks.envLoaded, marks.dependenciesReady],
      ['gateway', marks.gatewaySpawned, marks.gatewayHealthy],
      ['capability', marks.capabilitySpawned, marks.capabilityHealthy],
      ['ready', marks.serviceReady, finished || null],
    ];
    const ready = variant === 'ready';
    const steps = STEPS.map((step, index) => {
      const startAt = Number(defs[index][1]);
      const endAt = Number(defs[index][2]);
      const started = Number.isFinite(startAt) && startAt > 0;
      const done = ready || (started && Number.isFinite(endAt) && endAt >= startAt);
      return { key: step.key, label: step.label, detail: step.detail, started, done, durationMs: done && started && Number.isFinite(endAt) ? Math.max(0, endAt - startAt) : null };
    });
    const failIndex = variant === 'failed' ? steps.findIndex((step) => !step.done) : -1;
    const view = steps.map((step, index) => {
      let state = 'pending';
      let timeText = '—';
      if (step.done) {
        state = 'done';
        timeText = step.durationMs != null ? `${(step.durationMs / 1000).toFixed(1)}s` : '已完成';
      } else if (variant === 'failed' && index === failIndex) {
        state = 'fail';
        timeText = '失败';
      } else if (step.started) {
        state = 'active';
        timeText = '进行中';
      }
      return { key: step.key, label: step.label, detail: step.detail, state, timeText };
    });
    const doneCount = view.filter((step) => step.state === 'done').length;
    const progress = variant === 'ready' ? 100 : Math.max(8, Math.min(99, Math.round((doneCount / view.length) * 100)));
    return { steps: view, done: doneCount, progress };
  }
  window.AiceStartupSteps = { STEPS, compute, marksOf, isFresh };
})();
