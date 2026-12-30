/* Aice 启动器：独立启动页窗口，负责拉起本地服务、展示启动进度与启动器设置。 */
(function () {
  'use strict';
  const api = window.AiceAPI;
  const native = typeof window.__TAURI_INTERNALS__?.invoke === 'function';
  const $el = (selector) => document.querySelector(selector);
  const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
  const esc = (value) => String(value == null ? '' : value).replace(/[&<>"']/g, (char) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[char]));
  function icon(name, cls = 'ic') { return `<svg class="${cls}"><use href="#i-${name}"/></svg>`; }
  function toast(message, type = 'ok', duration = 2600) {
    const root = $el('#toastRoot');
    if (!root) return;
    const item = document.createElement('div');
    item.className = `toast ${type === 'ok' ? '' : type}`;
    item.innerHTML = `${icon(type === 'ok' ? 'check' : 'warning', 'ic')}<span>${esc(message)}</span>`;
    root.appendChild(item);
    setTimeout(() => { item.classList.add('leaving'); setTimeout(() => item.remove(), 200); }, duration);
  }

  const BOOT_STEPS = [
    { key: 'config', label: '读取本地配置', detail: 'config loaded' },
    { key: 'env', label: '检查运行环境', detail: 'env ready' },
    { key: 'gateway', label: '启动本地网关', detail: 'gateway listening' },
    { key: 'capability', label: '启动能力服务', detail: 'capability ready' },
    { key: 'ready', label: '等待服务就绪', detail: 'health check ok' },
  ];
  let bootShownAt = Date.now();
  let bootTimer = null;
  let bootLastLog = '';
  let bootStepTimes = [];
  let bootActiveKey = '';
  let bootStatus = null;
  let bootPhaseKey = '';
  let bootFlow = false; // 是否处于同一次启动流程；只有新流程才重置进度
  let bootStepsShown = 0; // 已展示的最大步骤，避免状态抖动让进度退回第一项
  let bootProgressShown = 0; // 已展示的最大进度，只允许前进
  let currentMode = 'starting'; // starting | ready | failed | stopped | unconfigured
  let flowRunning = false; // 正在轮询启动状态时，定时同步不打断当前流程
  let watcherTimer = null;
  let settings = { autostart: false, silentStart: false };
  let settingsBusy = false;
  let startupTiming = null; // 最近一次读取的启动耗时记录，用于显示真实步骤耗时
  let bootRequestedAt = 0; // 本次启动发起时刻；早于它的时间戳记录视为上一次启动
  let bootLoggedKeys = new Set(); // 已写入日志的真实阶段，避免重复刷屏

  function bootLog(text, isError = false) {
    if (!text || text === bootLastLog) return;
    bootLastLog = text;
    const box = $el('#bootLog');
    if (!box) return;
    const time = new Date().toLocaleTimeString('zh-CN', { hour12: false });
    const row = document.createElement('div');
    if (isError) row.className = 'is-error';
    row.innerHTML = `<span class="boot-log-time">${time}</span>${esc(text)}`;
    box.appendChild(row);
    while (box.children.length > 5) box.removeChild(box.firstChild);
  }

  function setActions(mode) { // 根据当前阶段切换按钮组合与文案
    const hide = $el('#launcherHide');
    const main = $el('#launcherMain');
    const stop = $el('#launcherStop');
    const retry = $el('#bootRetry');
    const show = (element, visible) => { if (element) element.hidden = !visible; };
    show(hide, mode === 'starting');
    show(stop, mode === 'ready');
    show(main, mode === 'ready' || mode === 'failed' || mode === 'stopped' || mode === 'unconfigured');
    show(retry, mode === 'failed' || mode === 'stopped');
    if (main) {
      const primary = mode === 'ready' || mode === 'unconfigured'; // 就绪与未配置时主操作是打开主程序
      main.classList.toggle('primary', primary);
      main.classList.toggle('ghost', !primary);
      main.disabled = false;
    }
    if (retry) {
      retry.disabled = false;
      const label = retry.querySelector('span');
      if (label) label.textContent = mode === 'failed' ? '重试启动' : '启动服务';
    }
    const foot = $el('#launcherFoot');
    if (foot) {
      foot.textContent = ({
        starting: '启动完成后可从托盘打开主程序',
        ready: '服务已就绪，可从托盘打开主程序',
        failed: '启动失败，可重试或查看运行日志',
        stopped: '本地服务已停止，可重新启动',
        unconfigured: '请打开主程序完成首次配置',
      })[mode] || '本地模式';
    }
  }

  function renderCard(status, elapsedMs, variant) {
    const card = $el('#launcherShell');
    if (!card) return;
    bootStatus = status;
    currentMode = variant;
    const phase = status?.phase || 'starting';
    const ready = variant === 'ready';
    const failed = variant === 'failed' || variant === 'stopped' || variant === 'unconfigured';
    const port = status?.port || api.currentPort();
    card.classList.toggle('is-failed', failed);
    card.classList.toggle('is-ready', ready);
    const title = $el('#bootTitle');
    const sub = $el('#bootSub');
    const badge = $el('#bootBadge');
    const bar = $el('#bootBar');
    const percent = $el('#bootPercent');
    const elapsed = $el('#bootElapsed');
    if (title) title.textContent = ({ starting: '正在启动本地服务', ready: '本地服务已启动', failed: '本地服务启动失败', stopped: '本地服务已停止', unconfigured: '尚未完成首次配置' })[variant] || '正在启动本地服务';
    if (sub) sub.textContent = `127.0.0.1:${port} · ${({ starting: '冷启动', ready: '服务已就绪', failed: '需要重试', stopped: '等待启动', unconfigured: '需要配置' })[variant] || '冷启动'}`;
    if (badge) badge.textContent = ({ starting: '启动中', ready: '已就绪', failed: '启动失败', stopped: '已停止', unconfigured: '未配置' })[variant] || '启动中';
    const elapsedSec = Math.max(0, elapsedMs / 1000);
    const real = window.AiceStartupSteps ? window.AiceStartupSteps.compute(startupTiming, bootRequestedAt, variant) : null; // 有真实时间戳时按真实耗时显示
    let done = 0;
    let active = -1;
    let progress = 0;
    let listHtml = '';
    if (real && (variant === 'starting' || variant === 'ready' || variant === 'failed')) {
      done = real.done;
      active = real.steps.findIndex((step) => step.state === 'active' || step.state === 'fail');
      progress = real.progress; // 真实进度按已完成阶段数计算，不再叠加动画估算
      bootStepsShown = done;
      bootProgressShown = progress;
      if (variant === 'failed') bootFlow = false;
      real.steps.forEach((step) => {
        if (step.state === 'done' && !bootLoggedKeys.has(step.key)) { // 真实阶段完成时写入日志，不重复刷屏
          bootLoggedKeys.add(step.key);
          bootLog(`${step.detail} · 127.0.0.1:${port}`);
        }
      });
      listHtml = real.steps.map((step) => {
        const cls = step.state === 'done' ? 'is-done' : step.state === 'active' ? 'is-active' : step.state === 'fail' ? 'is-fail' : '';
        const name = step.state === 'fail' ? 'x' : 'check';
        return `<li class="boot-step ${cls}"><i>${icon(name, 'ic ic-12')}</i><em>${esc(step.label)}</em><time>${esc(step.timeText)}</time></li>`;
      }).join('');
    } else {
      if (variant === 'ready') {
        done = BOOT_STEPS.length; active = -1; progress = 100;
        bootStepsShown = done; bootProgressShown = progress;
      } else if (variant === 'failed') {
        done = 3; active = 3; progress = 55;
        bootFlow = false;
        bootStepsShown = 3; bootProgressShown = 55;
      } else if (variant === 'stopped' || variant === 'unconfigured') {
        done = 0; active = -1; progress = 0;
        bootStepsShown = 0; bootProgressShown = 0;
      } else if (phase === 'stopped' || phase === 'stopping') { // 启动途中短暂回落到停止：沿用已展示的步骤
        done = Math.max(0, bootStepsShown);
        active = done;
        progress = Math.max(8, bootProgressShown);
      } else { // 没有时间戳时回退：按等待时间推进步骤，进度上限保持保守，等待真实时间戳接管
        const advanced = Math.min(BOOT_STEPS.length - 1, Math.floor(elapsedSec / 0.8));
        done = Math.max(bootStepsShown, advanced);
        active = done;
        progress = Math.max(bootProgressShown, Math.min(40, Math.round(((advanced + 0.5) / BOOT_STEPS.length) * 100)));
        bootStepsShown = done; bootProgressShown = progress;
      }
      BOOT_STEPS.forEach((step, index) => {
        if (index < done && bootStepTimes[index] == null) bootStepTimes[index] = `${elapsedSec.toFixed(1)}s`;
      });
      listHtml = BOOT_STEPS.map((step, index) => {
        const cls = variant === 'failed' && index === active ? 'is-fail' : index < done ? 'is-done' : index === active ? 'is-active' : '';
        const time = index < done ? (bootStepTimes[index] || '已完成') : index === active ? '进行中' : '—';
        return `<li class="boot-step ${cls}"><i>${icon(variant === 'failed' && index === active ? 'x' : 'check', 'ic ic-12')}</i><em>${esc(step.label)}</em><time>${esc(time)}</time></li>`;
      }).join('');
    }
    if (bar) bar.style.width = `${progress}%`;
    if (percent) percent.textContent = `${progress}%`;
    if (elapsed) elapsed.textContent = `${elapsedSec.toFixed(1)}s`;
    const list = $el('#bootSteps');
    if (list) list.innerHTML = listHtml;
    setActions(variant);
  }

  function resetBoot(status) {
    bootShownAt = Date.now();
    bootLastLog = '';
    bootStepTimes = [];
    bootActiveKey = '';
    bootPhaseKey = status?.phase || 'starting';
    bootStepsShown = 0;
    bootProgressShown = 0;
    bootLoggedKeys = new Set();
    const log = $el('#bootLog');
    if (log) log.innerHTML = '';
  }
  function showBoot(status, keep = false) { // keep 为真表示同一次启动流程已展示过启动页，只更新状态不重置进度
    if (!keep) {
      resetBoot(status);
      bootLog(`本地服务 ${status?.phase || 'starting'} · 端口 ${status?.port || api.currentPort()}`);
      bootLog(status?.message || '正在等待本地服务就绪');
    }
    bootFlow = true;
    clearInterval(bootTimer);
    renderCard(status, Date.now() - bootShownAt, 'starting');
    bootTimer = setInterval(() => { renderCard(bootStatus || status, Date.now() - bootShownAt, 'starting'); }, 250);
  }
  function showReady(status) {
    clearInterval(bootTimer);
    bootFlow = false;
    renderCard(status, Date.now() - bootShownAt, 'ready');
    bootLog(`服务已就绪 · 127.0.0.1:${status.port}`);
    bootLog('可从托盘或下方按钮打开主程序');
  }
  function showFailed(status, message) {
    clearInterval(bootTimer);
    bootFlow = false;
    renderCard(status, Date.now() - bootShownAt, 'failed');
    bootLog(message || status?.message || '本地服务启动失败', true);
  }
  function showStopped(status) {
    clearInterval(bootTimer);
    bootFlow = false;
    renderCard(status, Date.now() - bootShownAt, 'stopped');
    bootLog('本地服务已停止，可点击启动服务重新拉起');
  }
  function showUnconfigured(status) {
    clearInterval(bootTimer);
    bootFlow = false;
    renderCard(status, Date.now() - bootShownAt, 'unconfigured');
    bootLog('尚未完成首次配置，请打开主程序完成配置', true);
  }

  async function fetchTiming() { // 读取真实启动时间戳；失败时保留上次记录并回退动画
    if (!native) return;
    try { startupTiming = await api.invoke('startup_timing'); } catch (error) { /* 保留上次记录 */ }
  }

  async function bootUntilReady(initial) { // 与原应用启动页一致：必要时启动服务并轮询到就绪或失败
    if (flowRunning) return null;
    flowRunning = true;
    try {
      let status = initial || { phase: 'stopped', port: api.currentPort() };
      bootRequestedAt = status.phase === 'starting' ? 0 : Date.now(); // 区分本次启动与上一次启动留下的时间戳
      if (status.phase === 'stopping') { // 上一次停止尚未结束时只等待其完成，不自动重启服务
        showBoot(status, false);
        for (let wait = 0; wait < 120; wait += 1) {
          await sleep(500);
          try { status = await api.invoke('local_status'); } catch (error) { continue; }
          if (status.phase !== 'stopping') break;
        }
        if (status.phase === 'stopping') { showFailed(status, '等待上一次停止超时'); return null; }
        if (status.phase === 'stopped') { showStopped(status); return null; } // 用户主动停止后保持停止状态
      }
      if (status.phase === 'ready') { await fetchTiming(); showReady(status); return status; }
      if (status.phase === 'unconfigured') { showUnconfigured(status); return null; }
      showBoot(status, bootFlow && currentMode === 'starting');
      if (status.phase !== 'starting') api.invoke('start_local').catch(() => { /* 失败由状态轮询显示 */ });
      for (let attempt = 0; attempt < 240; attempt += 1) {
        await sleep(500);
        let latest;
        try { latest = await api.invoke('local_status'); } catch (error) { continue; }
        await fetchTiming(); // 每次轮询同步真实阶段时间戳
        const elapsed = Date.now() - bootShownAt;
        if (latest.phase === 'ready') {
          api.setPort(latest.port);
          await fetchTiming(); // 就绪后再取一次，包含 helper 收尾耗时
          showReady(latest);
          return latest;
        }
        if (latest.phase === 'error' || latest.phase === 'unconfigured') {
          showFailed(latest, latest.message);
          return null;
        }
        renderCard(latest, elapsed, 'starting');
        if (latest.phase !== bootPhaseKey) {
          bootPhaseKey = latest.phase;
          bootLog(latest.message || `服务状态：${latest.phase}`);
        }
      }
      showFailed({ ...initial, phase: 'error' }, '等待服务就绪超时');
      return null;
    } finally {
      flowRunning = false;
    }
  }

  function followStatus(status) { // 外部（托盘或主程序）改变服务状态后同步启动器界面
    const phase = status.phase;
    if (phase === 'ready') { if (currentMode !== 'ready') showReady(status); }
    else if (phase === 'starting') { if (currentMode !== 'starting') bootUntilReady(status); } // 只有启动中才跟随启动流程
    else if (phase === 'stopping') { /* 停止中只等待结果，绝不触发启动 */ }
    else if (phase === 'error') { if (currentMode !== 'failed') showFailed(status); }
    else if (phase === 'stopped') { if (currentMode !== 'stopped' && currentMode !== 'failed') showStopped(status); }
    else if (currentMode !== 'unconfigured') showUnconfigured(status);
  }

  async function refreshOnce() {
    if (!native || flowRunning) return;
    let status;
    try { status = await api.invoke('local_status'); } catch (error) { return; }
    if (flowRunning) return;
    followStatus(status);
  }

  function applySettings(view) {
    if (!view || typeof view !== 'object') return;
    settings = { autostart: view.autostart === true, silentStart: view.silentStart === true };
    const autostart = $el('#launcherAutostart');
    const silent = $el('#launcherSilent');
    if (autostart) autostart.checked = settings.autostart;
    if (silent) silent.checked = settings.silentStart;
  }
  async function syncSettings() {
    if (!native || settingsBusy) return;
    try { applySettings(await api.invoke('get_launcher_settings')); } catch (error) { /* 读取失败保留上次显示 */ }
  }
  async function onAutostartChange(event) {
    const toggle = event.target;
    if (!native) { toggle.checked = settings.autostart; toast('浏览器预览无法修改开机自启', 'warn'); return; }
    const desired = toggle.checked;
    settingsBusy = true;
    toggle.disabled = true;
    try {
      const view = await api.invoke('set_launcher_autostart', { enabled: desired });
      applySettings(view);
      toast(view.autostart ? '已开启开机自启' : '已关闭开机自启');
      if (view.autostart) { // 延迟复查：启动项被系统或安全软件移除时提示重新勾选并在弹窗中允许
        setTimeout(async () => {
          try {
            const latest = await api.invoke('get_launcher_settings');
            applySettings(latest);
            if (!latest.autostart) toast('启动项被系统或安全软件移除，请重新勾选并在弹窗中选择允许', 'warn', 4200);
          } catch (error) { /* 复查失败不覆盖当前显示 */ }
        }, 3000);
      }
    } catch (error) {
      toggle.checked = !desired;
      toast(error.message || '修改开机自启失败', 'danger');
    } finally {
      settingsBusy = false;
      toggle.disabled = false;
    }
  }
  async function onSilentChange(event) {
    const toggle = event.target;
    if (!native) { toggle.checked = settings.silentStart; toast('浏览器预览无法修改静默启动', 'warn'); return; }
    const desired = toggle.checked;
    settingsBusy = true;
    toggle.disabled = true;
    try {
      const view = await api.invoke('set_launcher_silent_start', { enabled: desired });
      applySettings(view);
      toast(view.silentStart ? '已开启静默启动' : '已关闭静默启动');
    } catch (error) {
      toggle.checked = !desired;
      toast(error.message || '修改静默启动失败', 'danger');
    } finally {
      settingsBusy = false;
      toggle.disabled = false;
    }
  }

  function listenNative(eventName, handler) { // 只订阅桌面宿主事件；浏览器预览保持空操作
    if (!native) return;
    const internals = window.__TAURI_INTERNALS__;
    if (typeof internals.transformCallback !== 'function') return;
    try {
      const callback = internals.transformCallback((message) => {
        try { handler(message?.payload); } catch (error) { /* 单次同步失败不阻断事件分发 */ }
      });
      Promise.resolve(internals.invoke('plugin:event|listen', { event: eventName, target: { kind: 'Any' }, handler: callback })).catch(() => { /* 宿主未提供事件时保持原有界面能力 */ });
    } catch (error) { /* 状态事件不可用不阻断界面 */ }
  }

  function setSettingsPop(open) { // 启动器设置弹层显隐；打开时同步一次真实设置
    const pop = $el('#launcherSettingsPop');
    if (!pop) return;
    pop.hidden = !open;
    if (open) syncSettings();
  }

  function wireWindowChrome() { // 无系统边框窗口：右上角自定义最小化/关闭，空白区域拖动窗口
    const shell = $el('#launcherShell');
    if (shell) {
      shell.addEventListener('mousedown', (event) => {
        if (!native || event.button !== 0) return;
        if (event.target.closest('button,input,a,select,textarea,label,.launcher-pop-panel')) return;
        api.invoke('window_start_drag').catch(() => { /* 拖动失败不阻断界面 */ });
      });
    }
    $el('#launcherMin')?.addEventListener('click', async () => {
      if (!native) return;
      try { await api.invoke('window_minimize'); } catch (error) { toast(error.message || '无法最小化窗口', 'danger'); }
    });
    $el('#launcherClose')?.addEventListener('click', async () => {
      if (!native) return;
      try { await api.invoke('window_close'); } catch (error) { toast(error.message || '无法关闭窗口', 'danger'); }
    });
  }

  function wireSettingsPop() { // 设置按钮弹出启动器设置，点击遮罩或按 Esc 关闭
    const pop = $el('#launcherSettingsPop');
    $el('#launcherSettingsBtn')?.addEventListener('click', () => setSettingsPop(pop?.hidden === true));
    $el('#launcherSettingsClose')?.addEventListener('click', () => setSettingsPop(false));
    pop?.addEventListener('mousedown', (event) => { if (event.target === pop) setSettingsPop(false); });
    document.addEventListener('keydown', (event) => { if (event.key === 'Escape' && pop && !pop.hidden) setSettingsPop(false); });
  }

  function wire() {
    wireWindowChrome();
    wireSettingsPop();
    $el('#bootRetry')?.addEventListener('click', async () => {
      const retry = $el('#bootRetry');
      if (retry) retry.disabled = true;
      let status;
      try { status = await api.invoke('local_status'); } catch (error) { status = { phase: 'stopped', port: api.currentPort() }; }
      if (status.phase === 'ready') { showReady(status); return; }
      await bootUntilReady(status);
    });
    $el('#launcherMain')?.addEventListener('click', async () => {
      if (!native) { toast('浏览器预览无法打开主程序', 'warn'); return; }
      try { await api.invoke('open_main_program'); } catch (error) { toast(error.message || '无法打开主程序', 'danger'); }
    });
    $el('#launcherStop')?.addEventListener('click', async () => {
      const stop = $el('#launcherStop');
      const label = stop?.querySelector('span');
      if (stop) stop.disabled = true;
      if (label) label.textContent = '正在停止…';
      try {
        const status = await api.invoke('stop_local');
        if (status?.phase === 'ready') showReady(status);
        else showStopped(status || { phase: 'stopped', port: api.currentPort() });
      } catch (error) {
        toast(error.message || '停止服务失败', 'danger');
        await refreshOnce();
      } finally {
        if (stop) stop.disabled = false;
        if (label) label.textContent = '停止服务';
      }
    });
    $el('#launcherHide')?.addEventListener('click', async () => {
      if (!native) return;
      try { await api.invoke('window_hide'); } catch (error) { toast(error.message || '无法隐藏窗口', 'danger'); }
    });
    $el('#launcherAutostart')?.addEventListener('change', onAutostartChange);
    $el('#launcherSilent')?.addEventListener('change', onSilentChange);
  }

  function startWatcher() {
    clearInterval(watcherTimer);
    watcherTimer = setInterval(async () => {
      if (!native || flowRunning) return;
      let status;
      try { status = await api.invoke('local_status'); } catch (error) { return; }
      if (flowRunning) return;
      await fetchTiming();
      followStatus(status);
      syncSettings();
    }, 2000);
  }

  function renderPreview() { // 浏览器预览：展示就绪态卡片便于检查布局
    resetBoot({ phase: 'ready' });
    showReady({ phase: 'ready', port: 1008 });
    bootLog('浏览器预览：桌面命令不可用');
    const autostart = $el('#launcherAutostart');
    const silent = $el('#launcherSilent');
    if (autostart) autostart.disabled = true;
    if (silent) silent.disabled = true;
    if (new URLSearchParams(location.search).get('settings') === '1') setSettingsPop(true); // 预览弹层布局用
  }

  async function init() {
    wire();
    if (!native) { renderPreview(); return; }
    listenNative('aice-service-changed', () => { refreshOnce(); });
    listenNative('aice-launcher-settings-changed', (payload) => { applySettings(payload); });
    syncSettings();
    let status;
    try { status = await api.invoke('local_status'); } catch (error) { status = { phase: 'error', port: api.currentPort(), message: error.message || '无法读取本地服务状态' }; }
    if (status.phase === 'ready') { await fetchTiming(); showReady(status); }
    else if (status.phase === 'unconfigured') showUnconfigured(status);
    else await bootUntilReady(status);
    startWatcher();
  }

  document.addEventListener('DOMContentLoaded', () => {
    init().catch((error) => {
      console.error(error);
      showFailed({ phase: 'error', port: api.currentPort() }, error.message || '启动器初始化失败');
    });
  });
})();
