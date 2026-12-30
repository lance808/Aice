/* Aice 迁移桥接层：把 DS版-V2 原型接到真实网关。 */
(function () {
  'use strict';
  const api = window.AiceAPI;
  const toolAccess = window.AiceToolAccess;
  const native = typeof window.__TAURI_INTERNALS__?.invoke === 'function';
  const $el = (selector, root = document) => root.querySelector(selector);
  const $all = (selector, root = document) => Array.from(root.querySelectorAll(selector));
  let spaces = [];
  let overview = { kpi: {}, trend: [], spaces: [], latestCommit: null };
  let lastCitations = [];
  let lastAnswer = '';
  let lastElapsed = 0;
  let abortController = null;
  let currentDoc = null;
  let pendingDetail = null;
  let setupBusy = false;
  let serviceTimer = null;
  let notificationsCache = [];
  let lastQuery = '';
  let storageCache = {};
  let docStatsCache = {};
  let changeStatsCache = {};
  let toolStatsCache = {};
  let toolEndpointCache = {};
  let toolTokenCache = null;
  let builtinToolsCache = [];
  let bootRuleCache = { content: '', hash: '', updatedAt: null, customized: false };
  let bootRuleDirty = false;
  let bootRuleSaving = false;
  let gitRemoteSnapshot = null; // 最近一次 /v1/git/remote 返回，用于把已保存设置回填到表单并判断添加或更新
  let gitRemoteFormDirty = false; // 用户正在编辑远程表单时，后台刷新不覆盖输入
  let systemInfoCache = {};
  let vaultFolders = [];
  let treeOpen = null; // 目录树展开状态；null 表示按首次渲染自动展开全部
  let allDocsTotal = 0;
  let docPage = 1;
  let logPage = 1;
  let logTotal = 0;
  let rpmSamples = [];
  let lastRpmSampleAt = 0;
  let modelLatencySamples = [];
  let modelSamplesId = '';
  let startPageApplied = false;
  let docFilterKey = '';
  let logFilterKey = '';
  let logSearchTimer = null;
  let docsRefreshSignature = ''; // 自动刷新的数据指纹：无变化不重绘文档列表
  let logsRefreshSignature = ''; // 无变化不重绘日志表格
  let homeRefreshSignature = ''; // 无变化不重绘概览图表与 KPI
  let pendingRefreshSignature = ''; // 无变化不重绘审批列表与角标
  let docsAutoBusy = false;
  let logsAutoBusy = false;
  let homeAutoBusy = false;
  let approvalsAutoBusy = false;
  let pendingRefreshInFlight = null;
  let notificationReadKeys = new Set(); // 已在本次会话点开看过的通知，后台轮询不重复点亮铃铛
  const DOC_PAGE_SIZE = 20;
  const LOG_PAGE_SIZE = 20;
  const BOOT_RULE_MAX_CHARS = 20000;

  function esc(value) {
    return String(value == null ? '' : value).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
  }
  function renderMarkdown(text, citations) { // 回答、历史消息与文档预览共用 Markdown 渲染，缺失渲染器时退回转义纯文本
    const source = String(text == null ? '' : text);
    const lib = window.AiceMarkdown;
    if (lib && typeof lib.render === 'function') {
      const html = lib.render(source, { citations: Array.isArray(citations) ? citations : [] });
      if (html) return html;
    }
    return source.trim() ? `<p>${esc(source).replace(/\n/g, '<br>')}</p>` : '';
  }
  function fmtBytes(bytes) {
    const value = Number(bytes || 0);
    if (value >= 1024 * 1024 * 1024) return (value / 1024 / 1024 / 1024).toFixed(1) + ' GB';
    if (value >= 1024 * 1024) return (value / 1024 / 1024).toFixed(1) + ' MB';
    if (value >= 1024) return Math.round(value / 1024) + ' KB';
    return value + ' B';
  }
  function relTime(value) {
    if (!value) return '—';
    const time = Date.parse(value);
    if (!Number.isFinite(time)) return String(value);
    const diff = Math.max(0, Date.now() - time);
    if (diff < 60 * 1000) return '刚刚';
    if (diff < 3600 * 1000) return Math.floor(diff / 60000) + ' 分钟前';
    if (diff < 86400 * 1000) return Math.floor(diff / 3600000) + ' 小时前';
    if (diff < 7 * 86400 * 1000) return Math.floor(diff / 86400000) + ' 天前';
    return new Date(time).toLocaleDateString('zh-CN');
  }
  function dayGroup(value) {
    const time = Date.parse(value);
    if (!Number.isFinite(time)) return '昨天';
    const now = new Date();
    const date = new Date(time);
    const sameDay = now.toDateString() === date.toDateString();
    if (sameDay) return '今天';
    const yesterday = new Date(now.getTime() - 86400000);
    if (yesterday.toDateString() === date.toDateString()) return '昨天';
    return '昨天';
  }
  function hhmm(value) {
    const time = Date.parse(value);
    if (!Number.isFinite(time)) return '';
    const date = new Date(time);
    return String(date.getHours()).padStart(2, '0') + ':' + String(date.getMinutes()).padStart(2, '0');
  }
  function notice(message, type = 'ok') {
    try { toast(message, type); } catch (error) { console.log(message); }
  }
  function requireNative() {
    if (!native) throw new Error('当前为浏览器预览，桌面命令不可用');
  }
  function spaceName(id) {
    const found = spaces.find((item) => item.id === id);
    return found ? found.name : id;
  }
  function modelLabel(item) {
    const context = Number(item.contextWindow || 0);
    return context >= 1024 ? Math.round(context / 1024) + 'K' : String(context);
  }
  function autoOutputHint(window) { // 与 Python 自动输出预算保持一致，仅用于界面提示
    const size = Number(window || 32768);
    const value = Math.min(16384, Math.max(2048, Math.floor(size / 16)));
    return String(value);
  }
  function personaCitation(policy) {
    return policy === 'OPTIONAL' ? '引用可选' : '强制引用';
  }
  function mapToolCaps(caps) {
    const labels = { read: '读取', write: '写入', delete: '删除', sql: 'SQL', script: '脚本', network: '联网' };
    return (caps || []).map((cap) => labels[cap] || cap);
  }
  function changeType(value) {
    return ({ WRITE: '写入', APPROVE: '审批', INDEX: '索引', CONFIG: '配置', TOOL: '工具', SECURITY: '安全' })[value] || value;
  }
  function resultLabel(value) {
    return value === 'FAIL' ? '失败' : value === 'PENDING' ? '待处理' : '成功';
  }

  /* ---------------- 登录与首次配置 ---------------- */
  function setLoginStatus(text, ok = true) {
    const status = $el('#loginLayer .login-status');
    if (!status) return;
    status.innerHTML = `<i class="dot ${ok ? 'ok' : 'danger'}"></i><span>${esc(text)}</span><b>${esc(api.getBase().replace('http://', ''))}</b>`;
  }
  function showLogin(message, ok = true, username = '') {
    const already = state.loginShown === true; // 记录登录页是否已经呈现过。
    clearInterval(bootTimer); // 进入登录页后停止启动进度刷新
    state.loggedIn = false;
    setBootVisible(false);
    openLogin();
    setLoginStatus(message || '本地服务已就绪', ok);
    setServiceButton(ok === false);
    setLoginEnabled(ok === true);
    const hint = $el('#loginLayer .login-hint');
    if (hint) hint.textContent = ok ? '使用本机管理员账户登录' : '本地服务未就绪，请先启动服务或重置密码';
    const user = $el('#loginUser');
    const remembered = (() => { try { return localStorage.getItem('aice.username') || ''; } catch (error) { return ''; } })(); // 保持登录时记住上次账号
    if (user && (!user.value || !already)) user.value = username || remembered || 'admin'; // 已输入账户不被状态刷新覆盖。
    const pass = $el('#loginPass');
    /* 服务状态刷新不重置密码输入，避免用户输入过程中被清空。 */
    state.loginShown = true;
    if (ok === true) setTimeout(() => { try { pass?.focus({ preventScroll: true }); } catch (error) { /* 聚焦失败不影响登录 */ } }, 120);
  }
  function setLoginEnabled(enabled) {
    ['#loginUser', '#loginPass'].forEach((selector) => {
      const input = $el(selector);
      if (input) input.disabled = !enabled;
    });
    const button = $el('#loginBtn');
    if (button) {
      button.disabled = !enabled;
      button.textContent = enabled ? '进入工作台' : '服务未就绪';
    }
    const form = $el('#loginForm');
    if (form) form.classList.toggle('is-locked', !enabled);
  }
  const BOOT_STEPS = [
    { key: 'config', label: '读取本地配置', detail: 'config loaded' },
    { key: 'env', label: '检查运行环境', detail: 'env ready' },
    { key: 'gateway', label: '启动本地网关', detail: 'gateway listening' },
    { key: 'capability', label: '启动能力服务', detail: 'capability ready' },
    { key: 'ready', label: '等待服务就绪', detail: 'health check ok' },
  ];
  let bootShownAt = 0;
  let bootTimer = null;
  let bootLastLog = '';
  let bootStepTimes = [];
  let bootActiveKey = '';
  let bootStatus = null;
  let bootFailed = false;
  let bootPhaseKey = '';
  let bootFlow = false; // 启动页是否仍处于同一次启动流程；只有新流程才允许重置进度
  let bootStepsShown = 0; // 已展示的最大步骤，避免状态抖动让进度退回第一项
  let bootProgressShown = 0; // 已展示的最大进度，只允许前进
  let startupTiming = null; // 最近一次读取的启动耗时记录，用于显示真实步骤耗时
  let bootRequestedAt = 0; // 本次启动发起时刻；早于它的时间戳记录视为上一次启动
  let bootLoggedKeys = new Set(); // 已写入日志的真实阶段，避免重复刷屏
  async function fetchStartupTiming() { // 读取真实启动时间戳供启动页显示；失败保留上次记录
    if (!native) return;
    try { startupTiming = await api.invoke('startup_timing'); } catch (error) { /* 保留上次记录 */ }
  }
  function setBootVisible(visible) {
    const layer = $el('#loginLayer');
    if (layer) { layer.classList.remove('is-hidden'); layer.style.display = ''; }
    const login = $el('#loginCard');
    const boot = $el('#bootCard');
    if (login) login.hidden = visible;
    if (boot) boot.hidden = !visible;
    if (!visible) bootFlow = false; // 离开启动页即结束本次启动流程
  }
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
  function renderBoot(status, elapsedMs, failed = false) {
    const card = $el('#bootCard');
    if (!card) return;
    bootStatus = status;
    bootFailed = failed;
    const phase = status?.phase || 'starting';
    const ready = phase === 'ready';
    const port = status?.port || api.currentPort();
    card.classList.toggle('is-failed', failed);
    card.classList.toggle('is-ready', ready);
    const title = $el('#bootTitle');
    const sub = $el('#bootSub');
    const badge = $el('#bootBadge');
    const bar = $el('#bootBar');
    const percent = $el('#bootPercent');
    const elapsed = $el('#bootElapsed');
    if (title) title.textContent = failed ? '本地服务启动失败' : ready ? '本地服务已启动' : '正在启动本地服务';
    if (sub) sub.textContent = `127.0.0.1:${port} · ${failed ? '需要重试' : ready ? '即将进入登录' : '冷启动'}`;
    if (badge) badge.textContent = failed ? '启动失败' : ready ? '已就绪' : '启动中';
    const elapsedSec = Math.max(0, elapsedMs / 1000);
    const variant = failed || phase === 'error' ? 'failed' : ready ? 'ready' : 'starting';
    const real = window.AiceStartupSteps ? window.AiceStartupSteps.compute(startupTiming, bootRequestedAt, variant) : null; // 有真实时间戳时按真实耗时显示
    let done = 0;
    let active = 0;
    let progress = 8;
    let listHtml = '';
    if (real) {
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
      if (ready) { // 就绪：全部完成
        done = BOOT_STEPS.length; active = -1; progress = 100;
        bootStepsShown = done; bootProgressShown = progress;
      } else if (failed || phase === 'error') { // 失败：本次流程结束，重试时重新从第一项开始
        done = 3; active = 3; progress = 55;
        bootFlow = false;
        bootStepsShown = 3; bootProgressShown = 55;
      } else if (phase === 'stopped' || phase === 'stopping') { // 启动途中状态短暂回落到停止：沿用已展示的步骤，不能跳回第一项
        done = Math.max(0, bootStepsShown);
        active = done;
        progress = Math.max(8, bootProgressShown);
      } else { // 没有时间戳时回退：按等待时间推进步骤，进度上限保持保守，等待真实时间戳接管
        const advanced = Math.min(BOOT_STEPS.length - 1, Math.floor(elapsedSec / 0.8));
        done = Math.max(bootStepsShown, advanced);
        active = done;
        progress = Math.max(bootProgressShown, Math.min(40, Math.round(((advanced + 0.5) / BOOT_STEPS.length) * 100)));
        bootStepsShown = done;
        bootProgressShown = progress;
      }
      BOOT_STEPS.forEach((step, index) => {
        if (index < done && bootStepTimes[index] == null) bootStepTimes[index] = `${elapsedSec.toFixed(1)}s`;
      });
      listHtml = BOOT_STEPS.map((step, index) => {
        const cls = failed && index === active ? 'is-fail' : index < done ? 'is-done' : index === active ? 'is-active' : '';
        const time = index < done ? (bootStepTimes[index] || '已完成') : index === active ? '进行中' : '—';
        return `<li class="boot-step ${cls}"><i>${icon(failed && index === active ? 'x' : 'check', 'ic ic-12')}</i><em>${esc(step.label)}</em><time>${esc(time)}</time></li>`;
      }).join('');
    }
    if (bar) bar.style.width = `${progress}%`;
    if (percent) percent.textContent = `${progress}%`;
    if (elapsed) elapsed.textContent = `${elapsedSec.toFixed(1)}s`;
    const list = $el('#bootSteps');
    if (list) list.innerHTML = listHtml;
  }
  function showBoot(status, keep = false) { // keep 为真表示同一次启动流程已展示过启动页，只更新状态不重置进度
    if (!keep) {
      bootShownAt = Date.now();
      bootLastLog = '';
      bootStepTimes = [];
      bootActiveKey = '';
      bootPhaseKey = status?.phase || 'starting';
      bootStepsShown = 0;
      bootProgressShown = 0;
      bootLoggedKeys = new Set();
      const log = $el('#bootLog'); if (log) log.innerHTML = '';
    }
    bootFlow = true;
    setBootVisible(true);
    if (!keep) {
      bootLog(`本地服务 ${status?.phase || 'starting'} · 端口 ${status?.port || api.currentPort()}`);
      bootLog(status?.message || '正在等待本地服务就绪');
    }
    renderBoot(status, Date.now() - bootShownAt);
    clearInterval(bootTimer);
    bootTimer = setInterval(() => {
      const elapsedMs = Date.now() - bootShownAt;
      renderBoot(bootStatus || status, elapsedMs, bootFailed);
    }, 250);
  }
  async function bootUntilReady(initial, cold = true, opts = {}) {
    bootRequestedAt = initial?.phase === 'starting' ? 0 : Date.now(); // 区分本次启动与上一次启动留下的时间戳
    showBoot(initial, bootFlow); // 已在启动页时不重置已推进的步骤和日志
    if (initial?.phase !== 'starting') {
      api.invoke('start_local').catch(() => { /* 失败由状态轮询显示 */ }); // 启动在后台完成，避免等待命令返回时界面冻结
    }
    for (let attempt = 0; attempt < 240; attempt += 1) {
      await new Promise((resolve) => setTimeout(resolve, 500));
      let status;
      try { status = await api.invoke('local_status'); } catch (error) { continue; }
      if (cold && status.phase === 'stopped') status = { ...status, message: '正在启动本地服务。' }; // 启动命令尚未落到控制文件时按启动中展示
      await fetchStartupTiming(); // 每次轮询同步真实阶段时间戳
      const elapsed = Date.now() - bootShownAt;
      if (status.phase === 'ready') {
        api.setPort(status.port);
        await fetchStartupTiming(); // 就绪后再取一次，包含 helper 收尾耗时
        renderBoot(status, elapsed);
        bootLog(`服务已就绪 · 127.0.0.1:${status.port}`);
        clearInterval(bootTimer);
        await new Promise((resolve) => setTimeout(resolve, 450));
        if (!opts.skipLogin) showLogin('本地服务已就绪', true, status.username); // 只有启动流程负责进入登录
        return status;
      }
      if (status.phase === 'error' || status.phase === 'unconfigured') {
        renderBoot(status, elapsed, true);
        bootLog(status.message || '本地服务启动失败', true);
        clearInterval(bootTimer);
        const retry = $el('#bootRetry'); if (retry) retry.hidden = false;
        return null;
      }
      renderBoot(status, elapsed);
      if (status.phase !== bootPhaseKey) { // 同一阶段的重复提示不刷屏
        bootPhaseKey = status.phase;
        bootLog(status.message || `服务状态：${status.phase}`);
      }
    }
    renderBoot({ ...initial, phase: 'error' }, Date.now() - bootShownAt, true);
    bootLog('等待服务就绪超时', true);
    clearInterval(bootTimer);
    const retry = $el('#bootRetry'); if (retry) retry.hidden = false;
    return null;
  }
  function setServiceButton(visible) {
    const button = $el('#startServiceBtn');
    if (button) {
      button.hidden = !visible;
      button.disabled = false;
      button.textContent = '启动本地服务';
    }
  }
  function showSetupWizard(status, mode = 'setup') {
    const reset = mode === 'reset';
    clearInterval(bootTimer); // 配置向导接管界面时停止启动进度刷新
    bootFlow = false; // 配置向导不是启动流程，离开后重新进入应重置启动页
    state.loggedIn = false;
    const layer = $el('#loginLayer');
    if (layer) { layer.classList.add('is-hidden'); layer.style.display = 'none'; }
    const body = `<div class="login-card" style="box-shadow:none;border:0;background:transparent;width:100%">
      <div class="login-title"><h2>${reset ? '重置管理员密码' : '首次配置'}</h2><span>${reset ? '仅更新本机管理员密码，不覆盖其他数据' : '创建本机管理员并启动服务'}</span></div>
      <label class="login-field"><span>管理员账户</span><div class="login-input"><svg class="ic ic-14"><use href="#i-user"/></svg><input id="setupUser" type="text" value="${esc(status.username || 'admin')}" spellcheck="false" ${reset ? 'readonly' : ''}></div></label>
      <label class="login-field"><span>${reset ? '新密码' : '管理员密码'}</span><div class="login-input"><svg class="ic ic-14"><use href="#i-lock"/></svg><input id="setupPass" type="password" placeholder="至少 12 个字符"></div></label>
      <label class="login-field"><span>确认密码</span><div class="login-input"><svg class="ic ic-14"><use href="#i-lock"/></svg><input id="setupConfirm" type="password" placeholder="再次输入"></div></label>
      ${reset ? '' : `<label class="login-field"><span>监听端口</span><div class="login-input"><svg class="ic ic-14"><use href="#i-server"/></svg><input id="setupPort" type="number" min="1" max="65535" value="${esc(status.port || 1008)}"></div></label>`}
      <div class="login-hint"><i class="dot ok"></i>${reset ? '重置会先停止本地服务，随后自动重新启动' : '密码只保存在本机，8000 为内部服务保留'}</div>
    </div>`;
    openModal({
      title: '', hideHead: true, size: 'sm', bodyClass: 'flush', body,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="setupSubmit">${reset ? '重置密码' : '保存并启动'}</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        const submit = root.querySelector('#setupSubmit');
        submit.addEventListener('click', async () => {
          if (setupBusy) return;
          const username = root.querySelector('#setupUser').value.trim();
          const password = root.querySelector('#setupPass').value;
          const confirmPassword = root.querySelector('#setupConfirm').value;
          const portInput = root.querySelector('#setupPort');
          const port = portInput ? Number(portInput.value) : Number(status.port || 1008);
          if (!username || password.length < 12 || password !== confirmPassword || !Number.isInteger(port) || port < 1 || port > 65535 || port === 8000) {
            toast('请检查用户名、密码与端口', 'warn');
            return;
          }
          setupBusy = true;
          submit.disabled = true;
          submit.textContent = reset ? '正在重置…' : '正在配置…';
          try {
            requireNative();
            const result = reset
              ? await api.invoke('reset_local_password', { input: { username, password, confirmPassword, port } })
              : await api.invoke('initialize_local', { input: { username, password, confirmPassword, port } });
            api.setPort(result.port || port);
            closeModal();
            toast(reset ? '密码已重置，正在启动服务' : '配置完成，正在启动服务');
            const next = await api.invoke('local_status'); // 读取配置后的真实阶段再进入启动页
            const ready = await bootUntilReady(next, true, { skipLogin: true }); // 启动页就绪后由下方统一进入登录
            if (ready) {
              showLogin(reset ? '密码已重置，请使用新密码登录' : '本地服务已就绪', true, username);
            } else {
              showLogin('本地服务未能启动，请点击“启动本地服务”重试', false, username);
              setServiceButton(true);
            }
          } catch (error) {
            console.error('reset/setup failed', error);
            toast(error.message || (reset ? '重置密码失败' : '首次配置失败'), 'danger');
          } finally {
            setupBusy = false;
            submit.disabled = false;
            submit.textContent = reset ? '重置密码' : '保存并启动';
          }
        });
      }
    });
  }
  async function openResetWizard() {
    if (!native) { toast('浏览器预览无法重置本机密码', 'warn'); return; }
    try {
      const status = await api.invoke('local_status');
      showSetupWizard(status, 'reset');
    } catch (error) {
      toast(error.message || '无法读取本机配置', 'danger');
    }
  }
  async function startLocalService() {
    const button = $el('#startServiceBtn');
    if (button) { button.disabled = true; button.textContent = '正在启动…'; }
    let status;
    try { status = await api.invoke('local_status'); } catch (error) { status = { phase: 'stopped', port: api.currentPort() }; }
    setServiceButton(false);
    try {
      const ready = await bootUntilReady(status, status.phase !== 'starting'); // 统一走启动页，就绪后再进入登录
      if (ready) toast('本地服务已启动');
      else setServiceButton(true);
    } catch (error) {
      toast(error.message || '本地服务启动失败', 'danger');
      setServiceButton(true);
    } finally {
      if (button) { button.disabled = false; button.textContent = '启动本地服务'; }
    }
  }
  async function waitForReady() {
    for (let attempt = 0; attempt < 90; attempt += 1) {
      const status = await api.invoke('local_status');
      if (status.phase === 'ready') { api.setPort(status.port); return status; }
      if (status.phase === 'error') { return null; }
      await new Promise((resolve) => setTimeout(resolve, 1000));
    }
    return null;
  }
  async function enterApp(me) {
    state.loggedIn = true;
    state.account = { username: me?.username || 'admin' };
    const layer = $el('#loginLayer');
    if (layer) { layer.classList.add('is-hidden'); layer.style.display = 'none'; }
    const chip = $el('#userChip');
    if (chip) chip.innerHTML = `<span class="avatar">${esc((me?.username || 'A').slice(0, 1))}</span><span class="user-meta"><b>${esc(me?.username || '管理员')}</b><small>管理员</small></span><svg class="ic ic-12"><use href="#i-chev-d"/></svg>`;
    if (!enterApp.timerStarted) {
      enterApp.timerStarted = true;
      setInterval(async () => {
        if (!state.loggedIn) return;
        try { applySystemStatus(await api.request('/v1/system/status')); } catch (error) { /* 状态刷新失败不打断工作台 */ }
        if (state.view === 'tools') refreshToolsLive(); // 停留在工具页时同步外部调用记录与开关状态
      }, 10000);
      setInterval(() => { autoRefreshDocs(); }, 15000); // 文档页静默自动刷新
      setInterval(() => { autoRefreshLogs(); }, 20000); // 日志静默自动刷新（仅第 1 页）
      setInterval(() => { autoRefreshApprovals(); }, 15000); // 审批页静默自动刷新，保留勾选与筛选
      setInterval(() => { autoRefreshHome(); }, 30000); // 概览静默自动刷新，无变化不重绘
      setInterval(() => { autoRefreshGlobalPending(); }, 30000); // 任意页面同步待审批角标与通知
    }
    await loadAll();
  }
  completeLogin = async function () {
    const username = ($el('#loginUser')?.value || '').trim();
    const password = $el('#loginPass')?.value || '';
    const keep = $el('.login-row input[type="checkbox"]')?.checked === true;
    if (!username || !password) { toast('请输入账户与密码', 'warn'); return; }
    const button = $el('#loginBtn');
    if (button) { button.disabled = true; button.textContent = '正在登录…'; }
    try {
      if (native) {
        const status = await api.invoke('local_status');
        if (status.phase !== 'ready') {
          const ready = await bootUntilReady(status, status.phase !== 'starting', { skipLogin: true }); // 先呈现启动过程再继续登录
          if (!ready) throw new Error('本地服务未能启动，请点击“启动本地服务”重试');
          setBootVisible(false); // 启动完成后回到登录卡继续提交凭证
          setLoginStatus('本地服务已就绪', true);
          setLoginEnabled(true);
        }
      }
      api.clearToken();
      const data = await api.request('/v1/auth/login', { method: 'POST', body: { username, password, remember: keep } }); // 勾选保持登录时请求更长有效期的令牌
      if (!data?.token) throw new Error('登录结果不完整');
      api.setToken(data.token, keep);
      if (keep) { try { localStorage.setItem('aice.username', username); } catch (error) { /* 记住账号失败不影响登录 */ } }
      const me = await api.request('/v1/auth/me');
      await enterApp(me);
      setServiceButton(false);
      toast('已登录 · 欢迎回来');
    } catch (error) {
      api.clearToken();
      const message = error?.message || '登录失败';
      const offline = /Failed to fetch|NetworkError|无法连接|Load failed/i.test(message);
      if (offline) {
        setLoginStatus('无法连接本地服务，请点击“启动本地服务”', false);
        setServiceButton(true);
        toast('无法连接本地服务', 'danger');
      } else {
        toast(message, 'danger');
        setLoginStatus(message, false);
        setServiceButton(native);
      }
    } finally {
      const pass = $el('#loginPass');
      if (pass) pass.value = '';
      if (button) { button.disabled = false; button.textContent = '进入工作台'; }
    }
  };
  logoutToLogin = function (message = '工作台已锁定') {
    if (abortController) { abortController.abort(); abortController = null; }
    api.clearToken();
    state.loggedIn = false;
    showLogin();
    toast(message, 'warn');
  };

  /* ---------------- 服务状态 ---------------- */
  function applyService(status, extra) {
    const service = state.service;
    service.running = status?.phase === 'ready' || status?.phase === 'starting';
    service.starting = status?.phase === 'starting';
    service.pending = false;
    service.appliedPort = status?.port || api.currentPort();
    service.port = service.appliedPort;
    if (extra) {
      service.status = extra;
      service.pid = extra.pid || service.pid;
      service.uptimeMs = extra.uptimeMs || 0;
      service.memory = extra.memoryUsedMb ? extra.memoryUsedMb + ' MB' : service.memory;
      service.latency = extra.latencyMs ? extra.latencyMs + ' ms' : service.latency;
      service.rpm = extra.requestsPerMinute || 0;
      service.startedAt = Date.now() - (extra.uptimeMs || 0);
    }
    renderService();
    const sb = $el('#sbService');
    if (sb) sb.textContent = service.running ? '服务运行中' : '服务已停止';
    const sbPort = $el('#sbPort');
    if (sbPort) sbPort.textContent = service.appliedPort;
  }
  async function refreshService() {
    if (!native) { applyService({ phase: 'ready', port: api.currentPort() }); return; }
    try {
      const status = await api.invoke('local_status');
      let extra = null;
      try { extra = await api.request('/v1/system/status'); } catch (error) { extra = null; }
      applyService(status, extra);
      if (status.port && status.port !== api.currentPort()) api.setPort(status.port);
    } catch (error) {
      applyService({ phase: 'error', port: api.currentPort() });
    }
  }
  setPort = async function (port) {
    const value = Number(port);
    if (!Number.isInteger(value) || value < 1 || value > 65535 || value === 8000) { toast('端口号不合法', 'warn'); return; }
    if (!native) { api.setPort(value); state.service.port = value; state.service.appliedPort = value; renderService(); return; }
    try {
      state.service.pending = state.service.running && value !== state.service.appliedPort;
      await api.invoke('set_local_port', { port: value });
      state.service.port = value;
      renderService();
      toast(state.service.pending ? `端口已设为 ${value}，重启后生效` : `端口已设为 ${value}`, 'warn');
    } catch (error) { toast(error.message || '端口保存失败', 'danger'); }
  };
  toggleService = async function () {
    if (!native) { toast('浏览器预览无法控制服务', 'warn'); return; }
    const service = state.service;
    if (service.starting) return;
    try {
      if (service.running) {
        await api.invoke('stop_local');
        applyService(await api.invoke('local_status'));
      } else {
        service.starting = true;
        renderService();
        const status = await api.invoke('start_local');
        applyService(status, null);
        if (status.phase !== 'ready') { await waitForReady(); }
      }
    } catch (error) { toast(error.message || '服务操作失败', 'danger'); service.starting = false; renderService(); }
  };
  restartService = async function () {
    if (!native) { toast('浏览器预览无法控制服务', 'warn'); return; }
    try {
      state.service.starting = true;
      renderService();
      const status = await api.invoke('restart_local');
      applyService(status, null);
      if (status.phase !== 'ready') await waitForReady();
      toast('服务已重启');
    } catch (error) { toast(error.message || '重启失败', 'danger'); }
    finally { state.service.starting = false; renderService(); }
  };

  /* ---------------- 加载与映射 ---------------- */
  async function loadAllDocs() {
    if (typeof state.docFilter?.includeIndex !== 'boolean') state.docFilter.includeIndex = false;
    const suffix = `&includeIndex=${state.docFilter.includeIndex ? 'true' : 'false'}`;
    const first = await api.request(`/v1/documents?size=100&page=1${suffix}`);
    let items = first.items || [];
    const total = Number(first.total || items.length);
    const pages = Math.min(20, Math.ceil(total / 100));
    for (let page = 2; page <= pages; page += 1) {
      const next = await api.request(`/v1/documents?size=100&page=${page}${suffix}`);
      items = items.concat(next.items || []);
    }
    return { items, total, page: 1, size: 100, loaded: items.length };
  }

  async function loadVaultFolders(spaceList) { // 读取各空间真实目录树，供侧栏目录与新建文档下拉使用
    const folders = [];
    for (const space of spaceList) {
      try {
        const tree = await api.request(`/v1/vault/tree?space=${encodeURIComponent(space.id)}`);
        const collect = (nodes) => (nodes || []).forEach((node) => {
          if (node.type !== 'directory') return; // 文件不进入目录树
          const path = node.path || node.name;
          folders.push({ space: space.id, spaceName: space.name, folder: path, path });
          collect(node.children);
        });
        collect(tree);
      } catch (error) { /* 单个空间目录不可读时继续使用其他空间 */ }
    }
    return folders;
  }

  async function refreshDocsLive(options = {}) { // 自动刷新文档页：重新读取文档、空间、目录树与索引统计，保留当前筛选和分页
    const silent = options?.silent === true;
    const [spacePayload, docPayload] = await Promise.all([
      api.request('/v1/spaces'),
      loadAllDocs(),
    ]);
    const nextSpaces = (spacePayload || []).map((item) => ({ id: item.id, name: item.name }));
    const nextFolders = await loadVaultFolders(nextSpaces);
    const stats = await api.request('/v1/documents/stats').catch(() => null);
    const signature = JSON.stringify([nextSpaces, nextFolders, docPayload || {}, stats || null]);
    if (silent && signature === docsRefreshSignature) return false; // 无变化不重绘列表和目录树
    docsRefreshSignature = signature;
    spaces = nextSpaces;
    vaultFolders = nextFolders;
    fillDocs(docPayload || { items: [], total: 0 });
    if (stats) { docStatsCache = stats; applyDocStats(stats); }
    if (state.docFilter.space !== 'all' && !spaces.some((space) => space.id === state.docFilter.space)) {
      state.docFilter.space = 'all';
      state.space = null;
    }
    if (state.docFilter.folder !== 'all') { // 当前文件夹已不存在时退回全部，否则保留目录筛选
      const parsed = parseFolderKey(state.docFilter.folder);
      const node = parsed ? folderTreeData().get(parsed.spaceId) : null;
      if (!parsed || !node || (parsed.path && !node.dirs.has(parsed.path))) state.docFilter.folder = 'all';
    }
    renderDocs(); // 保留当前筛选与页码；文档数量减少时由 renderDocs 收敛到有效页
    return true;
  }

  async function refreshHomeLive(options = {}) { // 自动刷新概览：同步仪表盘、运行状态、存储、文档与待审批，不重置其他页面状态
    const silent = options?.silent === true;
    const results = await Promise.allSettled([
      api.request('/v1/dashboard/overview?days=30'),
      api.request('/v1/system/status'),
      api.request('/v1/system/health'),
      api.request('/v1/system/storage'),
      api.request('/v1/documents/stats'),
      loadAllDocs(),
      api.request('/v1/pending'),
      api.request('/v1/pending/stats'),
    ]);
    if (results[0].status !== 'fulfilled') throw results[0].reason || new Error('加载概览失败');
    const value = (index) => results[index].status === 'fulfilled' ? results[index].value : null;
    const signature = JSON.stringify([results[0].value, value(2), value(3), value(4), value(5), value(6), value(7)]);
    if (silent && signature === homeRefreshSignature) return false; // 无变化不重绘图表，也不触发数字滚动
    homeRefreshSignature = signature;
    const statusData = value(1);
    overview = results[0].value || { kpi: {}, trend: [], spaces: [] };
    if (results[2].status === 'fulfilled') fillHealth(value(2));
    if (results[3].status === 'fulfilled') storageCache = value(3) || {};
    if (results[4].status === 'fulfilled') { docStatsCache = value(4) || {}; applyDocStats(docStatsCache); }
    if (results[5].status === 'fulfilled') fillDocs(value(5) || { items: [], total: 0 });
    if (results[6].status === 'fulfilled') fillApprovals(value(6) || []);
    if (results[7].status === 'fulfilled') state.pendingStats = value(7) || state.pendingStats;
    fillOverview(statusData, !silent); // 静默刷新直接更新数值，不播放数字增长动画
    refreshStaticStats();
    updateBadges();
    return true;
  }

  function canAutoRefreshView(view) { // 页面激活、窗口可见且没有弹窗时自动刷新不打断操作
    return state.loggedIn && !document.hidden && state.view === view && !$el('#modalRoot')?.classList.contains('is-open');
  }
  async function autoRefreshDocs() { // 文档页每 15 秒静默刷新
    if (docsAutoBusy || !canAutoRefreshView('docs')) return;
    docsAutoBusy = true;
    try { await refreshDocsLive({ silent: true }); } catch (error) { /* 保留当前内容，下个周期重试 */ }
    finally { docsAutoBusy = false; }
  }
  async function autoRefreshHome() { // 概览每 30 秒静默刷新
    if (homeAutoBusy || !canAutoRefreshView('home')) return;
    homeAutoBusy = true;
    try { await refreshHomeLive({ silent: true }); } catch (error) { /* 保留当前内容，下个周期重试 */ }
    finally { homeAutoBusy = false; }
  }
  async function autoRefreshApprovals() { // 审批页每 15 秒静默刷新列表、统计与角标
    if (approvalsAutoBusy || !canAutoRefreshView('approvals')) return;
    approvalsAutoBusy = true;
    try { await refreshPendingLive({ silent: true }); } catch (error) { /* 保留当前内容，下个周期重试 */ }
    finally { approvalsAutoBusy = false; }
  }
  async function autoRefreshLogs() { // 日志页每 20 秒静默刷新；只在第 1 页自动刷新，避免翻阅历史页时记录移位
    if (logsAutoBusy || logPage !== 1 || !canAutoRefreshView('logs')) return;
    logsAutoBusy = true;
    try { await loadLogs({ silent: true }); } catch (error) { /* 保留当前内容，下个周期重试 */ }
    finally { logsAutoBusy = false; }
  }
  async function autoRefreshGlobalPending() { // 全局每 30 秒读取待审批与通知，不在该页也能保持角标最新
    if (!state.loggedIn || document.hidden) return;
    await refreshPendingLive({ silent: true });
  }

  async function loadAll() {
    const results = await Promise.allSettled([
      api.request('/v1/dashboard/overview?days=30'),
      api.request('/v1/system/health'),
      api.request('/v1/system/status'),
      api.request('/v1/spaces'),
      api.request('/v1/conversations'),
      loadAllDocs(),
      api.request('/v1/pending'),
      api.request('/v1/pending/stats'),
      api.request('/v1/tools'),
      api.request('/v1/tools/calls?size=30'),
      api.request(`/v1/changes?size=20&page=1&from=${encodeURIComponent(new Date(new Date().setHours(0, 0, 0, 0)).toISOString())}`),
      api.request('/v1/models/manage'),
      api.request('/v1/personas'),
      api.request('/v1/notifications'),
      api.request('/v1/settings'),
      api.request('/v1/tools/stats'),
      api.request('/v1/tools/endpoint'),
      api.request('/v1/tools/token'),
      api.request('/v1/system/storage'),
      api.request('/v1/documents/stats'),
      api.request(`/v1/changes/stats?from=${encodeURIComponent(new Date(new Date().setHours(0, 0, 0, 0)).toISOString())}`),
      api.request('/v1/ops/tasks'),
      api.request('/v1/system/info'),
      api.request('/v1/builtin-tools'),
    ]);
    const value = (index) => results[index].status === 'fulfilled' ? results[index].value : null;
    overview = value(0) || { kpi: {}, trend: [], spaces: [] };
    const healthData = value(1);
    const statusData = value(2);
    const rawSpaces = value(3) || [];
    spaces = rawSpaces.map((item) => ({ id: item.id, name: item.name }));
    vaultFolders = await loadVaultFolders(spaces);
    fillConversations(value(4) || []);
    fillDocs(value(5) || { items: [], total: 0 });
    fillApprovals(value(6) || []);
    state.pendingStats = value(7) || { pending: 0, todayApproved: 0, avgHandleMs: 0, blocked: 0 };
    fillTools(value(8) || []);
    fillBuiltinTools(value(23));
    fillCalls(value(9) || { items: [] });
    fillLogs(value(10) || { items: [], total: 0 });
    fillModels(value(11) || []);
    fillPersonas(value(12) || []);
    notificationsCache = value(13) || [];
    state.remoteSettings = value(14) || {};
    toolStatsCache = value(15) || {};
    toolEndpointCache = value(16) || {};
    toolTokenCache = value(17) || null;
    storageCache = value(18) || overview.storage || {};
    docStatsCache = value(19) || {};
    changeStatsCache = value(20) || {};
    systemInfoCache = value(22) || {};
    applyRemoteSettings(state.remoteSettings);
    if ($el('#view-settings')?.classList.contains('is-active')) loadGitRemotes();
    applyStorage(storageCache);
    applyDocStats(docStatsCache);
    applySystemInfo(systemInfoCache);
    fillToolSummary();
    fillHealth(healthData);
    fillOverview(statusData);
    syncSpaces();
    renderAll();
    renderService();
    updateBadges();
    renderNotificationsBadge();
    if (!startPageApplied) {
      startPageApplied = true;
      const start = state.remoteSettings?.general?.startPage;
      if (start && typeof VIEW_META !== 'undefined' && VIEW_META[start]) navigate(start, { force: true });
    }
    if (state.currentConv && conversations.some((conv) => conv.id === state.currentConv)) {
      loadConversation(state.currentConv);
    } else if (conversations.length) {
      state.currentConv = conversations[0].id;
      renderConversations();
      loadConversation(conversations[0].id);
    } else {
      state.currentConv = null;
      renderConversations();
      renderChat();
    }
  }

  const ROOT_FOLDER = '根目录'; // 文档位于空间根目录时的内部目录标识
  function rootFolderKey(spaceId) { // 树节点筛选键：空间编号 + 空目录路径
    return `${spaceId}::`;
  }
  function parseFolderKey(key) { // 拆分「空间编号::目录路径」；空路径代表空间根目录
    const value = String(key == null ? '' : key);
    const cut = value.indexOf('::');
    if (cut <= 0) return null;
    const path = value.slice(cut + 2);
    return { spaceId: value.slice(0, cut), path, folder: path || ROOT_FOLDER };
  }
  function folderChoicesFor(spaceId) { // 读取某个空间内真实存在的全部文件夹
    const node = folderTreeData().get(spaceId);
    return node ? [...node.dirs].sort((a, b) => a.localeCompare(b, 'zh')) : [];
  }
  function selectDocFolder(key) { // 选中目录：根目录与普通目录共用同一筛选，不把根目录文档漏掉
    const value = key || 'all';
    if (value === 'all') {
      state.docFilter.folder = 'all';
    } else {
      const parsed = parseFolderKey(value);
      if (!parsed) return;
      state.docFilter.folder = value;
      state.docFilter.space = parsed.spaceId; // 目录所属空间同步成为当前空间，避免与顶部空间筛选冲突
      state.space = parsed.spaceId;
      if (parsed.path) { // 选中深层目录时确保所有祖先在侧栏中展开
        if (!treeOpen) treeOpen = new Set();
        const parts = parsed.path.split('/');
        for (let index = 1; index <= parts.length; index += 1) treeOpen.add(`${parsed.spaceId}::${parts.slice(0, index).join('/')}`);
      }
    }
    docPage = 1;
    renderDocs();
  }

  function folderTreeData() { // 汇总空间内真实目录的层级结构
    const map = new Map(); // spaceId -> { name, dirs: Set<相对路径> }
    const ensure = (spaceId, name) => {
      if (!map.has(spaceId)) map.set(spaceId, { name: name || spaceId, dirs: new Set() });
      return map.get(spaceId);
    };
    (spaces || []).forEach((space) => ensure(space.id, space.name)); // 所有已知空间都先建立节点
    const addPath = (spaceId, name, folder) => {
      if (!folder || folder === '根目录') return;
      const node = ensure(spaceId, name);
      const parts = String(folder).split('/').filter(Boolean);
      for (let index = 1; index <= parts.length; index += 1) node.dirs.add(parts.slice(0, index).join('/')); // 补全每一级父目录
    };
    (vaultFolders || []).forEach((item) => addPath(item.space, item.spaceName || item.space, item.folder));
    docs.forEach((doc) => addPath(doc.spaceId, doc.space, doc.folder)); // 文档所在目录也纳入树
    return map;
  }

  function renderFolderNodes(spaceId, node, depthStart = 0) { // 按层级渲染可折叠目录
    const byParent = new Map(); // 父路径 -> 直接子路径
    [...node.dirs].sort().forEach((path) => {
      const cut = path.lastIndexOf('/');
      const parent = cut < 0 ? '' : path.slice(0, cut);
      if (!byParent.has(parent)) byParent.set(parent, []);
      byParent.get(parent).push(path);
    });
    if (byParent.size === 0) return ''; // 没有目录时由调用方显示空态
    const rows = [];
    const walk = (parent, depth) => {
      (byParent.get(parent) || []).forEach((path) => {
        const name = path.slice(path.lastIndexOf('/') + 1);
        const key = `${spaceId}::${path}`;
        const children = byParent.get(path) || [];
        const open = treeOpen.has(key);
        const count = docs.filter((doc) => doc.spaceId === spaceId && doc.folder === path).length;
        const active = state.docFilter.folder === key;
        rows.push(`<div class="tree-row${active ? ' is-active' : ''}" style="--tree-depth:${depth}">
          <button type="button" class="tree-arrow${children.length ? '' : ' is-leaf'}" data-tree-toggle="${esc(key)}" title="${children.length ? (open ? '折叠' : '展开') : ''}">${children.length ? (open ? '▾' : '▸') : ''}</button>
          <button type="button" class="tree-item" data-folder="${esc(key)}">${icon('folder', 'ic ic-12')}<span>${esc(name)}</span>${count ? `<em>${count}</em>` : ''}</button>
          <button type="button" class="tree-del" data-tree-del="${esc(key)}" title="删除目录">${icon('trash', 'ic ic-12')}</button>
        </div>`);
        if (open && children.length) walk(path, depth + 1); // 只渲染已展开的子级
      });
    };
    walk('', depthStart);
    return rows.join('');
  }

  function syncSpaces() {
    const list = $el('#spaceList');
    if (!list) return;
    const total = docs.length;
    const items = [{ id: 'all', name: '全部文档', mark: '全', cls: 'blue', count: total }]
      .concat(spaces.map((space, index) => ({ id: space.id, name: space.name, mark: space.name.slice(0, 1), cls: ['teal', 'violet', 'amber'][index % 3], count: docs.filter((doc) => doc.spaceId === space.id).length })));
    list.innerHTML = items.map((item) => `<button type="button" class="space-item ${item.id === state.docFilter.space ? 'is-active' : ''}" data-space="${esc(item.id)}"><span class="space-mark ${item.cls}">${esc(item.mark)}</span><span>${esc(item.name)}</span><b>${item.count}</b></button>`).join('');
    const tree = $el('.tree-block');
    if (tree) {
      const data = folderTreeData();
      if (treeOpen === null) { // 首次渲染默认展开全部空间的所有目录，之后沿用用户操作
        treeOpen = new Set();
        data.forEach((node, spaceId) => node.dirs.forEach((path) => treeOpen.add(`${spaceId}::${path}`)));
      }
      const allActive = state.docFilter.folder === 'all';
      const allRow = `<div class="tree-row${allActive ? ' is-active' : ''}" style="--tree-depth:0">
        <button type="button" class="tree-arrow is-leaf"></button>
        <button type="button" class="tree-item" data-folder="all">${icon('folder', 'ic ic-14')}<span>全部</span></button>
      </div>`;
      const groups = [...data.entries()].map(([spaceId, node]) => { // 每个空间的根目录本身也是可点击目录，即使没有子文件夹
        const rootKey = rootFolderKey(spaceId);
        const rootActive = state.docFilter.folder === rootKey;
        const rootCount = docs.filter((doc) => doc.spaceId === spaceId && doc.folder === ROOT_FOLDER).length;
        const rows = renderFolderNodes(spaceId, node, 1); // 子文件夹缩进一级，体现根目录与子级的从属关系
        return `<div class="tree-group"><div class="tree-row tree-root-row${rootActive ? ' is-active' : ''}" style="--tree-depth:0">
          <button type="button" class="tree-arrow is-leaf"></button>
          <button type="button" class="tree-item tree-root-item" data-folder="${esc(rootKey)}" title="查看 ${esc(node.name)} 的根目录">${icon('folder', 'ic ic-12')}<span>${esc(node.name)}</span>${rootCount ? `<em>${rootCount}</em>` : ''}</button>
        </div>${rows}</div>`;
      }).join('');
      tree.innerHTML = `<div class="tree-title">目录</div>${allRow}${groups || '<div class="tree-empty">还没有目录</div>'}`;
    }
    updateWorkspaceMeta();
  }

  function fillConversations(items) {
    conversations.length = 0;
    items.forEach((item) => {
      conversations.push({
        id: item.id,
        group: dayGroup(item.updated_at),
        title: item.title || '新对话',
        preview: item.preview || item.summary || '尚无消息',
        time: relTime(item.updated_at),
        updatedAt: item.updated_at || item.created_at || '',
        messages: [],
        _loaded: false,
        _loading: false,
      });
    });
    const weekStart = Date.now() - 7 * 86400000;
    const week = conversations.filter((item) => {
      const at = Date.parse(item.updatedAt);
      return Number.isFinite(at) && at >= weekStart;
    }).length;
    const node = $el('#convWeekCount');
    if (node) node.textContent = `本周 ${week} 次对话`;
  }
  function messageHtml(text, citations) {
    return renderMarkdown(text, citations); // 历史会话与实时回答使用同一套 Markdown 渲染
  }
  function fillMessages(detail) {
    const list = [];
    (detail.messages || []).forEach((message) => {
      if (message.role === 'user') {
        list.push({ role: 'user', text: message.content });
      } else {
        let citations = [];
        try { citations = JSON.parse(message.citations_json || '[]'); } catch (error) { citations = []; }
        const refused = message.refused === 1;
        const content = typeof message.content === 'string' ? message.content : '';
        const unreferenced = !refused && citations.length === 0 && content.trim() !== '' && content !== '没有找到可靠资料，无法回答。' && content !== '当前空间没有找到可引用资料，请补充文档或换一个问题。'; // 历史中恢复通用知识回答标记
        list.push({
          role: 'assistant',
          html: messageHtml(message.content, citations),
          plain: message.content,
          sources: citations.length,
          citations,
          meta: message.duration_ms ? `${(message.duration_ms / 1000).toFixed(1)}s` : '已保存',
          followUps: [],
          refused,
          unreferenced,
        });
      }
    });
    return list;
  }
  function loadConversation(id) {
    const conv = conversations.find((item) => item.id === id);
    if (!conv || conv._loading) return;
    if (conv._loaded) { renderChat(); return; }
    conv._loading = true;
    renderChat();
    api.request(`/v1/conversations/${encodeURIComponent(id)}`).then((detail) => {
      conv._loading = false;
      conv._loaded = true;
      conv.messages = fillMessages(detail);
      conv.title = detail.title || conv.title;
      conv.preview = detail.preview || conv.preview;
      renderConversations();
      renderChat();
    }).catch((error) => {
      conv._loading = false;
      toast(error.message || '加载会话失败', 'danger');
      renderChat();
    });
  }

  function fillDocs(payload) {
    docs.length = 0;
    favoriteDocs.clear();
    const items = payload.items || [];
    allDocsTotal = Number(payload.total || items.length);
    items.forEach((item) => {
      const folder = item.path && item.path.includes('/') ? item.path.slice(0, item.path.lastIndexOf('/')) : '根目录'; // 使用完整目录相对路径以便多级目录筛选
      docs.push({
        id: item.id,
        spaceId: item.space,
        space: spaceName(item.space),
        folder,
        path: `${spaceName(item.space)} / ${item.path.replace(/\//g, ' / ')}`,
        rawPath: item.path,
        title: item.title,
        tags: item.tags || [],
        updated: relTime(item.updatedAt),
        updatedAt: item.updatedAt || '',
        status: item.status === 'INDEXED' ? '已索引' : item.status === 'FAILED' ? '索引失败' : '待索引',
        size: fmtBytes(item.sizeBytes),
        sizeBytes: item.sizeBytes,
        chunkCount: item.chunkCount,
        ver: 'v1',
        contentHash: item.contentHash,
        commit: item.commit,
        fav: item.favorite === true,
        body: '',
      });
      if (item.favorite) favoriteDocs.add(item.id);
    });
  }

  function fillApprovals(payload) {
    approvals.length = 0;
    const items = payload.items || payload || [];
    items.forEach((item) => {
      const status = ({ COMMITTED: 'approved', REJECTED: 'rejected', CONFLICT: 'conflict', ERROR: 'error' })[item.status] || 'pending';
      approvals.push({
        id: item.id,
        title: `${item.operation === 'DELETE' ? '删除' : item.operation === 'CONFIG' ? '配置' : '更新'}「${item.targetPath}」`,
        errorMessage: item.errorMessage || '',
        baseHash: item.baseHash || '',
        contentHash: item.contentHash || '',
        updatedAt: item.updatedAt || '',
        source: item.clientId || (item.sourceType === 'HUMAN' ? '人工' : '外部工具'),
        sourceType: item.sourceType === 'HUMAN' ? 'human' : 'aice',
        file: item.targetPath,
        op: item.operation === 'DELETE' ? '删除' : item.operation === 'CONFIG' ? '配置' : '写入',
        risk: item.risk === 'HIGH' ? 'high' : item.risk === 'MEDIUM' ? 'mid' : 'low',
        riskText: item.risk === 'HIGH' ? '高风险' : item.risk === 'MEDIUM' ? '中风险' : '低风险',
        time: relTime(item.createdAt),
        createdAt: item.createdAt || '',
        status,
        reason: item.reason || '',
        add: 0,
        del: 0,
        commit: item.commitHash || '',
        diff: [],
        raw: item,
      });
    });
  }

  function fillTools(items) {
    tools.length = 0;
    items.forEach((item, index) => {
      const isHttp = item.kind === 'HTTP';
      const fallbackMcp = `http://127.0.0.1:${state.service.appliedPort || api.currentPort()}/mcp`;
      tools.push({
        id: item.id,
        name: item.name,
        kind: toolAccess.accessCategory(item),
        icon: (item.name || 'T').slice(0, 2).toUpperCase(),
        color: ['#151a23', '#9a6b3f', '#6c4fd3', '#4d6bfe'][index % 4],
        status: item.status === 'paused' ? 'paused' : item.status === 'disconnected' ? 'disconnected' : 'connected',
        caps: mapToolCaps(item.caps),
        capsRaw: item.caps || [],
        calls: String(item.calls || 0),
        last: item.lastUsedAt ? relTime(item.lastUsedAt) : '从未连接',
        endpoint: toolAccess.endpointForTool(item, isHttp ? item.endpoint : (toolEndpointCache?.url || fallbackMcp)),
        authHint: toolAccess.authHint(item),
        rateLimitPerMin: item.rateLimitPerMin || 120,
        space: item.space || 'personal',
        spacePermissions: Array.isArray(item.spacePermissions) ? item.spacePermissions : [],
      });
    });
  }
  function fillBuiltinTools(payload) {
    if (!payload) return;
    builtinToolsCache = Array.isArray(payload.tools) ? payload.tools : [];
    if (payload.bootRule) bootRuleCache = payload.bootRule;
  }
  function updateBootRuleMeta() {
    const editor = $el('#bootRuleEditor');
    const content = editor ? editor.value : String(bootRuleCache.content || '');
    const meta = $el('#bootRuleMeta');
    if (meta) {
      const parts = [`${content.length} / ${BOOT_RULE_MAX_CHARS} 字`];
      if (bootRuleCache.hash) parts.push(`hash ${String(bootRuleCache.hash).slice(0, 10)}`);
      if (bootRuleCache.updatedAt) parts.push(`更新于 ${relTime(bootRuleCache.updatedAt)}`);
      else if (!bootRuleCache.customized) parts.push('使用默认规则');
      meta.textContent = parts.join(' · ');
    }
    const status = $el('#bootRuleStatus');
    if (status) {
      if (bootRuleSaving) { status.className = 'pill subtle'; status.innerHTML = '<i></i>保存中'; }
      else if (bootRuleDirty) { status.className = 'pill warn'; status.innerHTML = '<i></i>有未保存修改'; }
      else { status.className = 'pill ok'; status.innerHTML = '<i></i>已同步'; }
    }
    const save = $el('#bootRuleSave');
    if (save) save.disabled = bootRuleSaving || !bootRuleDirty || !content.trim();
    const reload = $el('#bootRuleReload');
    if (reload) reload.disabled = bootRuleSaving || !bootRuleDirty;
  }
  function renderToolbox() {
    const grid = $el('#builtinToolGrid');
    if (grid) {
      grid.innerHTML = builtinToolsCache.map((tool) => {
        const cap = tool.capability === 'write' ? '写入' : '只读';
        const editable = tool.ruleEditable === true;
        return `<article class="builtin-tool${editable ? ' is-editable' : ''}"${editable ? ' data-tool-rule="1"' : ''}>
          <div class="builtin-tool-head"><code class="builtin-tool-name">${esc(tool.name)}</code><span class="cap">${cap}</span>${editable ? '<span class="pill blue tiny"><i></i>规则可编辑</span>' : ''}</div>
          <p>${esc(tool.description || '')}</p>
        </article>`;
      }).join('') || '<div class="empty-mini">暂无内置工具</div>';
      grid.querySelectorAll('[data-tool-rule]').forEach((card) => card.addEventListener('click', () => $el('#bootRuleEditor')?.focus()));
    }
    const count = $el('#builtinToolCount');
    if (count) count.innerHTML = `<i></i>${builtinToolsCache.length} 个工具`;
    const editor = $el('#bootRuleEditor');
    if (editor && !bootRuleDirty) {
      const content = String(bootRuleCache.content || '');
      if (editor.value !== content) editor.value = content;
    }
    updateBootRuleMeta();
  }
  async function refreshToolboxLive() {
    if (!state.loggedIn) return;
    try {
      const payload = await api.request('/v1/builtin-tools');
      fillBuiltinTools(payload);
      renderToolbox();
    } catch (error) { /* 自动刷新失败保留当前显示，下一次导航或轮询再重试 */ }
  }
  async function saveBootRule() {
    const editor = $el('#bootRuleEditor');
    if (!editor || bootRuleSaving) return;
    const content = editor.value;
    if (!content.trim()) { toast('规则文本不能为空', 'warn'); return; }
    if (content.length > BOOT_RULE_MAX_CHARS) { toast(`规则文本最多 ${BOOT_RULE_MAX_CHARS} 字`, 'warn'); return; }
    bootRuleSaving = true;
    updateBootRuleMeta();
    try {
      const saved = await api.request('/v1/builtin-tools/aice_boot/rule', { method: 'PUT', body: { content } });
      if (saved) bootRuleCache = saved;
      bootRuleDirty = false;
      bootRuleSaving = false;
      renderToolbox();
      toast('aice_boot 规则文本已保存');
    } catch (error) {
      bootRuleSaving = false;
      updateBootRuleMeta();
      toast(error.message || '保存规则文本失败', 'danger');
    }
  }
  function resetBootRuleDraft() {
    const editor = $el('#bootRuleEditor');
    if (!editor) return;
    editor.value = String(bootRuleCache.content || '');
    bootRuleDirty = false;
    renderToolbox();
  }
  function fillToolSummary() {
    const count = tools.length;
    const calls = Number(toolStatsCache.calls || 0);
    const errorRate = Number(toolStatsCache.errorRate || 0);
    const countPill = $el('#toolCountPill');
    if (countPill) {
      countPill.className = `pill ${count > 0 ? 'ok' : 'subtle'}`;
      countPill.innerHTML = `<i></i>${count} 个工具`;
    }
    const callsText = $el('#toolCallsText');
    if (callsText) callsText.textContent = `今日 ${calls.toLocaleString('en-US')} 次调用${calls ? ` · 失败率 ${errorRate}%` : ''}`;
    const url = toolEndpointCache.url || `http://127.0.0.1:${state.service.appliedPort || api.currentPort()}/mcp`;
    const endpoint = $el('#mcpEndpoint');
    if (endpoint) endpoint.textContent = url;
    const copyMcp = $el('#copyMcpEndpoint');
    if (copyMcp) copyMcp.dataset.copy = url;
    const token = $el('#toolToken');
    if (token) token.textContent = toolTokenCache?.masked || (count ? '令牌不可用' : '尚未接入工具');
    const copyToken = $el('#copyToolToken');
    if (copyToken) {
      copyToken.dataset.copy = toolTokenCache?.masked || '';
      copyToken.disabled = !toolTokenCache?.masked;
      copyToken.title = toolTokenCache?.masked ? '复制掩码' : '尚无工具令牌';
    }
  }
  async function refreshToolsLive() { // 轻量刷新工具页：外部 MCP 调用后无需重载整个工作台即可看到最近调用
    if (!state.loggedIn) return;
    try {
      const [list, callPayload, stats, endpoint] = await Promise.all([
        api.request('/v1/tools'),
        api.request('/v1/tools/calls?size=30'),
        api.request('/v1/tools/stats'),
        api.request('/v1/tools/endpoint'),
      ]);
      toolStatsCache = stats || {};
      toolEndpointCache = endpoint || {};
      try { toolTokenCache = await api.request('/v1/tools/token'); } catch (error) { toolTokenCache = null; } // 删除全部工具后令牌接口返回 404
      fillTools(list || []);
      fillCalls(callPayload || { items: [] });
      fillToolSummary();
      renderTools();
      renderCalls();
    } catch (error) { /* 自动刷新失败保留当前显示，下一次导航或轮询再重试 */ }
  }
  function fillCalls(payload) {
    calls.length = 0;
    (payload.items || []).forEach((item) => {
      calls.push({
        tool: item.tool || item.tool_id || '工具',
        cap: mapToolCaps([item.capability])[0] || item.capability || '调用',
        target: item.target || '—',
        cost: item.durationMs != null ? item.durationMs + ' ms' : '—',
        result: item.result === 'FAIL' ? '失败' : item.result === 'PENDING' ? '待审批' : '成功',
        time: hhmm(item.at) || relTime(item.at),
      });
    });
  }
  function fillLogs(payload) {
    logs.length = 0;
    logTotal = Number(payload.total || (payload.items || []).length);
    logPage = Number(payload.page || 1);
    (payload.items || []).forEach((item) => {
      const created = Date.parse(item.createdAt);
      const today = Number.isFinite(created) && new Date(created).toDateString() === new Date().toDateString();
      logs.push({
        id: String(item.id),
        createdAt: item.createdAt || '',
        time: today ? (hhmm(item.createdAt) || relTime(item.createdAt)) : relTime(item.createdAt),
        actorType: item.actorType === 'HUMAN' ? 'human' : item.actorType === 'AI' ? 'ai' : 'system',
        actor: item.actor || (item.actorType === 'HUMAN' ? '人工' : item.actorType === 'AI' ? 'AI 工具' : '系统'),
        action: item.action,
        target: item.target,
        result: item.result === 'FAIL' ? 'fail' : item.result === 'PENDING' ? 'pending' : 'success',
        commit: item.commit ? String(item.commit).slice(0, 8) : '—',
        commitFull: item.commit || '',
        type: changeType(item.type),
        range: today ? 'today' : 'week',
        detail: item.detail || '',
        diff: null,
        raw: item,
      });
    });
    state.changeStats = payload;
  }
  function fillModels(items) {
    models.length = 0;
    items.forEach((item) => {
      models.push({
        id: item.id,
        name: item.name,
        provider: item.provider || (item.baseUrl ? 'OpenAI 兼容' : '本地'),
        status: item.status === 'ok' ? 'ok' : item.status === 'error' ? 'error' : 'idle',
        statusText: item.status === 'ok' ? '运行中' : item.status === 'error' ? '异常' : item.baseUrl ? '已配置' : '未配置',
        ctx: modelLabel(item),
        temp: item.temperature,
        max: Number(item.maxTokens || 0), // 0 表示按上下文窗口自动计算
        timeout: item.timeoutSeconds,
        base: item.baseUrl || '',
        key: item.keyMasked || '',
        use: item.purpose === 'embedding' ? '嵌入' : item.purpose === 'rerank' ? '重排序' : '问答生成',
        enabled: item.enabled === true,
        modelName: item.modelName,
        contextWindow: item.contextWindow,
        isDefault: item.isDefault === true,
        lastTestedAt: item.lastTestedAt,
        lastLatencyMs: item.lastLatencyMs,
      });
    });
    const selected = models.find((item) => item.isDefault) || models[0];
    state.defaultModelId = selected ? selected.id : '';
    state.selectedModel = Math.max(0, models.indexOf(selected));
    const modelCount = $el('#modelCount');
    if (modelCount) modelCount.textContent = `${models.length} 个`;
    applyModelLocalState(selected);
  }
  function applyModelLocalState(model) {
    const base = String(model?.base || '');
    const local = /127\.0\.0\.1|localhost|0\.0\.0\.0/i.test(base) || /本地/i.test(String(model?.provider || ''));
    let text = '未配置模型';
    let tone = 'warn';
    if (model) {
      if (!base) { text = '未配置 API 地址'; tone = 'warn'; }
      else if (local) { text = model.enabled ? '本地推理 · 已启用' : '本地推理 · 已停用'; tone = model.enabled ? 'ok' : 'warn'; }
      else { text = model.enabled ? '云端推理 · 已启用' : '云端推理 · 已停用'; tone = model.enabled ? 'ok' : 'warn'; }
    }
    const label = $el('#modelLocalText');
    if (label) label.textContent = text;
    const dot = $el('#modelLocalDot');
    if (dot) dot.className = `dot ${tone}`;
  }
  function renderModelBars(values) {
    const node = $el('#modelBars');
    if (!node) return;
    const list = values.slice(-8);
    if (!list.length) { node.innerHTML = ''; return; }
    const max = Math.max(...list, 1);
    node.innerHTML = list.map((value) => `<i style="height:${Math.max(6, Math.round(value / max * 100))}%" title="${value} ms"></i>`).join('');
  }
  function fillPersonas(items) {
    personas.length = 0;
    items.forEach((item, index) => {
      personas.push({
        id: String(item.id),
        rawId: item.id,
        name: item.name,
        tone: item.tone,
        avatar: ['a', 'b', 'c'][index % 3],
        desc: item.description || item.tone,
        prompt: item.prompt || item.tone,
        model: item.modelId || (models[0]?.name || '默认模型'),
        modelId: item.modelId,
        temp: item.temperature,
        citation: personaCitation(item.citationPolicy),
        isDefault: item.isDefault === true,
        version: item.version,
        description: item.description || '',
      });
    });
  }
  function fillHealth(payload) {
    health.length = 0;
    (payload?.checks || []).forEach((item) => {
      health.push({ name: item.name, version: item.version || '', state: item.state === 'ok' ? 'ok' : 'warn', text: item.text, action: item.action || null });
    });
    const score = $el('#healthScore');
    if (score) score.textContent = payload?.score || `${health.filter((item) => item.state === 'ok').length} / ${health.length}`;
  }
  function lastDayKeys(count) {
    const keys = [];
    const today = new Date();
    today.setHours(0, 0, 0, 0);
    for (let index = count - 1; index >= 0; index -= 1) {
      const day = new Date(today);
      day.setDate(day.getDate() - index);
      keys.push(day.toDateString());
    }
    return keys;
  }
  function dayKeyOf(value) {
    const time = Date.parse(value);
    return Number.isFinite(time) ? new Date(time).toDateString() : '';
  }
  function trendSeries(items, count = 14) {
    const keys = lastDayKeys(count);
    const buckets = new Map(keys.map((key) => [key, 0]));
    (items || []).forEach((item) => {
      const key = item.date ? dayKeyOf(item.date + 'T00:00:00') : '';
      if (buckets.has(key)) buckets.set(key, Number(item.count || 0));
    });
    return keys.map((key) => buckets.get(key));
  }
  function dateSeries(items, field, valueOf, count = 14) {
    const keys = lastDayKeys(count);
    const buckets = new Map(keys.map((key) => [key, 0]));
    (items || []).forEach((item) => {
      const key = dayKeyOf(item[field]);
      if (buckets.has(key)) buckets.set(key, buckets.get(key) + Number(valueOf(item) || 0));
    });
    return keys.map((key) => buckets.get(key));
  }
  function computeKpiSeries() {
    return {
      calls: (TREND_SERIES.calls.length ? TREND_SERIES.calls : Array(14).fill(0)).slice(-14),
      chat: trendSeries(overview.trend || [], 14),
      docs: dateSeries(docs, 'updatedAt', () => 1, 14),
      chunks: dateSeries(docs, 'updatedAt', (doc) => Number(doc.chunkCount || 0), 14),
      pending: dateSeries(approvals, 'createdAt', () => 1, 14),
    };
  }
  function fillOverview(statusData, animate = true) {
    const kpi = overview.kpi || {};
    const pending = Number(kpi.pending || 0);
    state.kpi = { calls: Number(kpi.callsToday || 0), chat: Number(kpi.chatToday || 0), docs: Number(kpi.docs || 0), chunks: Number(kpi.chunks || 0), pending };
    const trends = overview.trends || {};
    TREND_SERIES.calls = trendSeries(trends.calls || [], 30);
    TREND_SERIES.chat = trendSeries(trends.chat || overview.trend || [], 30);
    TREND_SERIES.docs = trendSeries(trends.docs || [], 30);
    TREND_SERIES.chunks = trendSeries(trends.chunks || [], 30);
    TREND_SERIES.approvals = trendSeries(trends.approvals || [], 30);
    TREND_DATA[7] = TREND_SERIES.chat.slice(-7);
    TREND_DATA[14] = TREND_SERIES.chat.slice(-14);
    TREND_DATA[30] = TREND_SERIES.chat.slice(-30);
    const palette = ['var(--teal)', 'var(--accent)', 'var(--amber)', 'var(--violet)', '#e0699a', '#3b9ee8', '#8cbf4a'];
    const folderRows = (overview.folders || []).slice().sort((a, b) => Number(b.chunks || 0) - Number(a.chunks || 0)); // 次级目录按检索块占比降序
    const folderItems = folderRows.slice(0, 6).map((item, index) => ({ label: item.name || '根目录', value: Number(item.chunks || 0), color: palette[index % palette.length] }));
    if (folderRows.length > 6) {
      const rest = folderRows.slice(6).reduce((sum, item) => sum + Number(item.chunks || 0), 0);
      folderItems.push({ label: '其他', value: rest, color: palette[6 % palette.length] });
    }
    donutSources.folders = folderItems;
    donutSources.spaces = (overview.spaces || []).map((item, index) => ({ label: spaceName(item.id), value: Number(item.chunks || 0), color: palette[index % palette.length] }));
    syncDonutData(); // 默认按次级目录占比展示，翻转后切换为空间占比
    applyStorage(storageCache.usedBytes != null ? storageCache : (overview.storage || {}));
    renderKpis(animate);
    renderTrendChart();
    renderDonut();
    renderHealth();
    applySystemStatus(statusData);
  }

  renderKpis = function (animate = false) {
    const series = computeKpiSeries();
    const pairs = [
      ['#kpiCalls', state?.kpi?.calls || 0],
      ['#kpiChat', state?.kpi?.chat || 0],
      ['#kpiDocs', state?.kpi?.docs || 0],
      ['#kpiChunks', state?.kpi?.chunks || 0],
      ['#kpiPending', approvals.filter((item) => item.status === 'pending').length],
    ];
    pairs.forEach(([selector, value]) => {
      const node = $el(selector);
      if (!node) return;
      if (animate) animateNumber(node, value); else node.textContent = value.toLocaleString('en-US');
    });
    sparkline($el('#sparkCalls'), series.calls.slice(-10), '#2b8fd6', 'calls');
    sparkline($el('#sparkChat'), series.chat.slice(-10), 'var(--accent)', 'chat');
    sparkline($el('#sparkDocs'), series.docs.slice(-10), 'var(--teal)', 'docs');
    sparkline($el('#sparkChunks'), series.chunks.slice(-10), 'var(--violet)', 'chunks');
    sparkline($el('#sparkPending'), series.pending.slice(-10), 'var(--amber)', 'pending');
    const setDelta = (selector, value, suffix, tone) => {
      const node = $el(selector);
      if (!node) return;
      node.hidden = false;
      node.textContent = `${value > 0 ? '+' : ''}${value.toLocaleString('en-US')}${suffix || ''}`;
      node.className = `delta ${tone || (value > 0 ? 'up' : value < 0 ? 'down' : '')}`.trim();
    };
    const today = (values) => values[values.length - 1] || 0;
    const yesterday = (values) => values[values.length - 2] || 0;
    setDelta('#deltaCalls', today(series.calls) - yesterday(series.calls), '', today(series.calls) > yesterday(series.calls) ? 'up' : 'down');
    setDelta('#deltaChat', today(series.chat) - yesterday(series.chat), '', today(series.chat) > yesterday(series.chat) ? 'up' : 'down');
    setDelta('#deltaDocs', today(series.docs), ' 更新', 'up');
    setDelta('#deltaChunks', today(series.chunks), ' 更新', 'up');
    const pending = approvals.filter((item) => item.status === 'pending').length;
    const pendingNode = $el('#deltaPending');
    if (pendingNode) {
      pendingNode.hidden = false;
      pendingNode.textContent = pending > 0 ? '需处理' : '已处理';
      pendingNode.className = `delta ${pending > 0 ? 'warn' : ''}`.trim();
    }
  };

  function applyStorage(storage) {
    if (!storage || storage.usedBytes == null) {
      ['#homeMeter', '#docsMeter', '#settingsStorageMeter'].forEach((selector) => {
        const node = $el(selector); if (node) node.style.width = '0%';
      });
      ['#homeStorageText', '#docsStorageText', '#settingsStorageText'].forEach((selector) => {
        const node = $el(selector); if (node) node.textContent = '— / —';
      });
      return;
    }
    const used = Number(storage.usedBytes || 0);
    const total = Number(storage?.totalBytes || 0) || Math.max(used, 1);
    const percent = Math.min(100, Math.round(used / total * 100));
    ['#homeMeter', '#docsMeter', '#settingsStorageMeter'].forEach((selector) => {
      const node = $el(selector);
      if (node) node.style.width = `${percent}%`;
    });
    const text = `${fmtBytes(used)} / ${fmtBytes(total)}`;
    ['#homeStorageText', '#docsStorageText', '#settingsStorageText'].forEach((selector) => {
      const node = $el(selector);
      if (node) node.textContent = text;
    });
    const parts = storage?.parts || {};
    const partText = (selector, value) => { const node = $el(selector); if (node) node.textContent = fmtBytes(value); };
    partText('#storageContentText', parts.content);
    partText('#storageIndexText', parts.index);
    partText('#storageModelText', parts.model);
  }

  function applyDocStats(stats) {
    const dot = $el('#indexHealthDot');
    const text = $el('#indexHealthText');
    if (!stats || stats.docs == null) {
      if (dot) dot.className = 'dot warn';
      if (text) text.textContent = '索引状态不可用';
      return;
    }
    const total = Number(stats.docs || 0);
    const indexed = Number(stats.indexed || 0);
    const pending = Number(stats.pending || 0);
    const failed = Number(stats.failed || 0);
    let stateName = 'ok';
    let label = total === 0 ? '暂无文档' : `索引健康 · ${indexed}/${total}`;
    if (failed > 0) { stateName = 'danger'; label = `${failed} 篇索引失败`; }
    else if (pending > 0) { stateName = 'warn'; label = `${pending} 篇待索引`; }
    if (dot) dot.className = `dot ${stateName}`;
    if (text) text.textContent = label;
  }

  function applySystemInfo(info) {
    info = info || {};
    const version = info.appVersion ? `v${String(info.appVersion).replace(/^v/, '')}` : 'v—';
    ['#aboutVersion', '#settingsVersion', '#sbVersion'].forEach((selector) => {
      const node = $el(selector);
      if (node) node.textContent = version;
    });
    const build = $el('#aboutBuild'); if (build) build.textContent = info.buildTime || '—';
    const runtime = $el('#aboutRuntime'); if (runtime) runtime.textContent = info.runtime || '—';
    const root = $el('#aboutDataRoot'); if (root) root.textContent = info.dataRoot || '—';
    const components = $el('#aboutComponents');
    if (components) components.textContent = Array.isArray(info.components) ? info.components.map((item) => `${item.name} ${item.version}`).join(' · ') : '—';
  }

  function renderSyncStatus() {
    const at = overview.syncAt || overview.latestCommit?.at;
    const text = at ? `已同步 · ${relTime(at)}` : '尚无同步记录';
    const status = $el('#syncStatus'); if (status) status.textContent = text;
    const side = $el('#sideSync'); if (side) side.textContent = at ? '已同步' : '未同步';
  }

  updateBadges = function () {
    const pending = approvals.filter((item) => item.status === 'pending').length;
    const nav = $el('#navApprovalBadge');
    if (nav) { nav.textContent = String(pending); nav.hidden = pending === 0; }
    ['#kpiPending', '#sbPending', '#apprStatPending'].forEach((selector) => {
      const node = $el(selector);
      if (node) node.textContent = String(pending);
    });
    const tabCount = $el('#approvalTabCount');
    if (tabCount) { tabCount.textContent = String(pending); tabCount.hidden = pending === 0; } // 没有待处理时不显示高亮蓝色数量点
    renderNotificationsBadge(pending);
    renderSyncStatus();
  };
  function renderNotificationsBadge(pendingCount) {
    const pending = pendingCount == null ? approvals.filter((item) => item.status === 'pending').length : pendingCount;
    const noticeKey = (item) => `${item?.type || ''}|${item?.title || ''}|${item?.body || ''}|${item?.link || ''}`;
    const unread = state.notifRead
      ? notificationsCache.filter((item) => !item.read && !notificationReadKeys.has(noticeKey(item))).length
      : notificationsCache.filter((item) => !item.read).length;
    const badge = $el('#notifBtn i');
    if (badge) { badge.textContent = String(unread); badge.style.display = unread ? '' : 'none'; }
  }

  /* ---------------- 问答 ---------------- */
  function appendTempConversation(query) {
    const id = 'temp-' + Date.now();
    const conv = { id, group: '今天', title: query.slice(0, 40), preview: query, time: '刚刚', messages: [], _loaded: true, _loading: false };
    conversations.unshift(conv);
    state.currentConv = id;
    return conv;
  }
  function renderAnswer(message) {
    let html = renderMarkdown(message.plain || '', message.citations || []); // 标题、表格、代码块与列表按网页对话样式输出
    if (message.refused) html += `<p style="font-size:9px;color:var(--text-4);margin-top:6px">本次未找到足够证据，已明确拒答</p>`;
    if (message.unreferenced) html += `<p class="general-note">本回答未使用本地资料，来自模型通用知识，请自行核实</p>`; // 与本地引用回答明确区分
    if (message.truncated) html += `<p class="truncate-note">回答达到输出上限，可能不完整；可在模型设置中把「最大输出」设为 0（自动）或增大上限</p>`; // 截断不再整轮拒答
    if (message.error) html += `<p class="answer-error">${esc(message.error)}</p>`; // 保留真实失败原因，避免用户只看到固定拒答文案
    if (Array.isArray(message.changes) && message.changes.length) {
      html += `<div class="change-list">${message.changes.map((item) => {
        const ok = item.status === 'STAGED' || item.status === 'DEDUPLICATED';
        const label = item.status === 'DEDUPLICATED' ? '内容未变化，已复用' : ok ? '已提交待审批' : '未能提交';
        return `<div class="change-item ${ok ? 'is-ok' : 'is-error'}"><span class="change-state">${esc(label)}</span><b>${esc(item.targetPath || '')}</b>${item.message ? `<p>${esc(item.message)}</p>` : ''}</div>`;
      }).join('')}</div>`; // 只展示目标与状态，不重复粘贴正文
    } // 提交结果展示结束
    return html;
  }
  async function refreshPendingAfterChange() {
    try {
      const [pending, stats] = await Promise.all([
        api.request('/v1/pending'),
        api.request('/v1/pending/stats'),
      ]);
      fillApprovals(pending || []);
      state.pendingStats = stats || state.pendingStats;
      updateBadges();
    } catch (error) { /* 提交成功已由回答展示，刷新失败不打断对话 */ }
  }
  async function refreshPendingLive(options = {}) { // 审批列表 + 待审批统计 + 通知共用同一次读取，防止并发重复请求
    const silent = options?.silent === true;
    if (pendingRefreshInFlight) return pendingRefreshInFlight;
    const task = (async () => {
      try {
        const [pending, stats, notices] = await Promise.all([
          api.request('/v1/pending'),
          api.request('/v1/pending/stats'),
          api.request('/v1/notifications').catch(() => null),
        ]);
        const signature = JSON.stringify([pending || [], stats || {}, notices || null]);
        if (silent && signature === pendingRefreshSignature) return false; // 无变化不重绘
        pendingRefreshSignature = signature;
        fillApprovals(pending || []);
        state.pendingStats = stats || state.pendingStats;
        if (Array.isArray(notices)) notificationsCache = notices;
        if (state.view === 'approvals' && !$el('#modalRoot')?.classList.contains('is-open')) renderApprovals();
        else updateBadges();
        return true;
      } catch (error) {
        if (!silent) throw error;
        return false; // 自动刷新失败保留现有显示，下个周期重试
      }
    })();
    pendingRefreshInFlight = task.finally(() => { pendingRefreshInFlight = null; });
    return pendingRefreshInFlight;
  }
  sendChat = function () {
    if (state.chatGenerating) { toast('正在生成，请先停止或稍候', 'warn'); return; }
    const input = $el('#chatInput');
    const text = input?.value.trim();
    if (!text) { input?.focus(); return; }
    lastQuery = text;
    let conv = conversations.find((item) => item.id === state.currentConv);
    if (!conv) conv = appendTempConversation(text);
    conv.messages.push({ role: 'user', text });
    const reply = { role: 'assistant', streaming: true, plain: '', html: '', reasoning: '', sources: 0, citations: [], changes: [], meta: '', followUps: [] };
    conv.messages.push(reply);
    conv.preview = '正在生成回答…';
    conv.time = '刚刚';
    state.chatGenerating = true;
    input.value = '';
    renderConversations();
    renderChat();
    syncComposerState();
    const started = performance.now();
    abortController = new AbortController();
    const webChip = $el('.tool-chip[data-tool="web"]'); // 联网开关直接读取聊天工具条的当前状态
    const payload = { query: text, space: state.space || (spaces[0]?.id || 'personal'), topK: 5, mode: 'rrf', model: models.find((item) => item.id === state.defaultModelId)?.id || models[0]?.id, web: !!(webChip && webChip.classList.contains('is-on')) }; // 固定使用融合检索以获得语义召回
    if (conv.id && !String(conv.id).startsWith('temp-')) payload.conversationId = conv.id; // 同一会话的后续问题必须复用已有会话编号
    let streamed = '';
    let reasoning = '';
    let throttled = null;
    const paint = () => {
      reply.plain = streamed;
      reply.reasoning = reasoning;
      reply.html = renderMarkdown(streamed, reply.citations); // 流式过程同样按 Markdown 渲染，样式不在结束后跳变
      renderChat();
    };
    const schedule = () => {
      if (throttled) return;
      throttled = setTimeout(() => { throttled = null; paint(); }, 60);
    };
    api.chatStream(payload, {
      signal: abortController.signal,
      onEvent(event, data) {
        let parsed = {};
        try { parsed = JSON.parse(data); } catch (error) { return; }
        if (event === 'meta' && parsed.conversationId) {
          const realId = parsed.conversationId;
          if (conv.id !== realId) {
            conv.id = realId;
            conv._loaded = true;
            state.currentConv = realId;
          }
        } else if (event === 'reasoning' && typeof parsed.text === 'string') {
          reasoning += parsed.text; // 思考过程与正文共享同一流式连接
          schedule();
        } else if (event === 'token' && typeof parsed.text === 'string') {
          streamed += parsed.text;
          schedule();
        } else if (event === 'citations' && Array.isArray(parsed.citations)) {
          reply.citations = parsed.citations;
          reply.sources = parsed.citations.length;
          lastCitations = parsed.citations;
        } else if (event === 'error') {
          reply.error = parsed.message || '生成失败'; // 保留失败原因供最终答复与历史展示
          toast(reply.error, 'danger');
        } else if (event === 'done') {
          streamed = typeof parsed.answer === 'string' ? parsed.answer : streamed;
          reply.streaming = false;
          reply.plain = streamed;
          reply.reasoning = reasoning; // 完成后保留思考过程供回看
          reply.citationMissing = parsed.citationMissing === true;
          reply.refused = parsed.refused === true;
          reply.unreferenced = parsed.unreferenced === true; // 联网回答没有本地资料时不再提示引用缺失
          reply.truncated = parsed.truncated === true; // 输出达到上限时保留部分回答并提示
          if (Array.isArray(parsed.changes) && parsed.changes.length) { // 内置问答提交到待审批的结果
            reply.changes = parsed.changes;
            refreshPendingAfterChange(); // 审批页与状态栏立即反映新提交
          } else {
            reply.changes = [];
          }
          reply.html = renderAnswer(reply);
          reply.sources = (reply.citations || []).length;
          lastAnswer = streamed;
          lastElapsed = (performance.now() - started) / 1000;
          reply.meta = `${lastElapsed.toFixed(1)}s`;
          conv.preview = streamed.slice(0, 34) || '已生成回答';
          state.chatGenerating = false;
          abortController = null;
          clearTimeout(throttled); throttled = null;
          renderChat();
          syncComposerState();
          refreshConversations();
        }
      },
    }).catch((error) => {
      if (error.name === 'AbortError') {
        reply.streaming = false;
        reply.plain = streamed;
        reply.html = `${renderMarkdown(streamed || '已停止生成')}<p style="font-size:9px;color:var(--text-4);margin-top:6px">已停止生成</p>`;
        reply.meta = '生成已停止';
        reply.sources = 0;
        conv.preview = '生成已停止';
        state.chatGenerating = false;
        abortController = null;
        renderChat();
        syncComposerState();
        return;
      }
      reply.streaming = false;
      reply.plain = streamed;
      reply.html = `${renderMarkdown(streamed || '生成失败')}<p style="font-size:9px;color:var(--danger);margin-top:6px">${esc(error.message || '生成失败')}</p>`;
      if (error.status === 404 && payload.conversationId) { // 会话已被清理时下一次提问重新建立
        conv.id = 'temp-' + Date.now();
        state.currentConv = conv.id;
      }
      state.chatGenerating = false;
      abortController = null;
      clearTimeout(throttled); throttled = null;
      renderChat();
      syncComposerState();
      toast(error.message || '生成失败', 'danger');
    });
  };
  stopChatGeneration = function () {
    if (!state.chatGenerating) return;
    if (abortController) abortController.abort();
    toast('已停止生成', 'warn');
  };
  regenerateAnswer = function (index) {
    if (state.chatGenerating) { toast('正在生成，请稍候', 'warn'); return; }
    const conv = conversations.find((item) => item.id === state.currentConv);
    if (!conv) return;
    const assistants = conv.messages.map((message, position) => message.role === 'assistant' ? position : -1).filter((position) => position >= 0);
    if (!assistants.length || assistants[assistants.length - 1] !== index) { toast('只能重试最后一条回答', 'warn'); return; }
    const previousUser = [...conv.messages].reverse().find((message) => message.role === 'user');
    conv.messages.splice(index, 1);
    if (previousUser) {
      conv.messages.splice(conv.messages.length - 1, 1);
      $el('#chatInput').value = previousUser.text;
    }
    sendChat();
  };
  renderChat = function () {
    const box = $el('#chatScroll');
    if (!box) return;
    const conv = conversations.find((item) => item.id === state.currentConv);
    const model = models.find((item) => item.id === state.defaultModelId) || models[0];
    const modelName = model?.name || '未配置模型';
    if (!conv) {
      box.innerHTML = `<div class="chat-empty"><span class="empty-mark">${icon('spark')}</span><h3>开始新对话</h3><p>答案只来自本地记忆树</p><div class="suggestions">
        <button type="button" class="suggestion" data-suggest="总结本周的日志">总结本周的日志</button>
        <button type="button" class="suggestion" data-suggest="检索权限模型的设计">检索权限模型的设计</button>
        <button type="button" class="suggestion" data-suggest="比较三种检索模式">比较三种检索模式</button>
      </div></div>`;
      const emptyTitle = $el('#chatTitle');
      if (emptyTitle) emptyTitle.textContent = '新对话';
      const emptyMeta = $el('#chatMetaText');
      if (emptyMeta) emptyMeta.textContent = '未开始';
      const emptyCount = $el('#chatSourceCount');
      if (emptyCount) emptyCount.textContent = '0';
      const emptyPill = $el('#chatModelPill');
      if (emptyPill) emptyPill.textContent = modelName;
      const emptyComposer = $el('#composerModel');
      if (emptyComposer) emptyComposer.textContent = modelName;
      syncComposerState();
      return;
    }
    if (!conv._loaded && !conv._loading) loadConversation(conv.id);
    const title = $el('#chatTitle');
    if (title) title.textContent = conv.title;
    if (conv._loading && !conv.messages.length) { box.innerHTML = `<div class="empty-mini">正在加载会话…</div>`; return; }
    const isGenerating = conv.messages.some((message) => message.streaming);
    const lastAssistant = [...conv.messages].reverse().find((message) => message.role === 'assistant');
    const account = state.account?.username || '我';
    box.innerHTML = `<div class="chat-stream">${conv.messages.map((message, index) => {
      if (message.role === 'user') {
        return `<div class="msg user"><div class="msg-body"><div class="msg-name"><span>${esc(account)}</span></div><div class="bubble-user">${esc(message.text)}</div></div><span class="msg-avatar user">${esc(account.slice(0, 1))}</span></div>`;
      }
      const tools = message.streaming ? '' : `<div class="msg-tools">
        <button type="button" data-copy-text="${esc(message.plain || '')}">${icon('copy', 'ic ic-12')}复制</button>
        <button type="button" data-action="regenerate">${icon('refresh', 'ic ic-12')}重试</button>
        <button type="button" data-action="good">${icon('check', 'ic ic-12')}有用</button>
      </div>`;
      const sourceLabel = message.unreferenced ? '未使用本地资料' : `${message.sources || 0} 条引用`; // 通用知识回答没有本地来源
      const sourceBar = message.meta && !message.streaming
        ? `<div class="source-bar">${icon('quote', 'ic ic-12')}<b>${sourceLabel}</b><span>${esc(message.meta)}</span><button type="button" data-open-sources>查看来源</button><span class="dot-sep"></span><button type="button" data-open-trace>检索过程</button></div>`
        : '';
      const thinking = message.reasoning
        ? `<details class="thinking" ${message.streaming ? 'open' : ''}><summary>思考过程</summary><div class="thinking-body">${esc(message.reasoning).replace(/\n/g, '<br>')}${message.streaming ? '<span class="stream-caret"></span>' : ''}</div></details>`
        : '';
      const noCite = !message.streaming && !message.refused && !message.unreferenced && message.citationMissing
        ? `<p class="no-cite">本次回答未包含资料引用，请谨慎核对</p>`
        : '';
      return `<div class="msg assistant ${message.streaming ? 'streaming' : ''}" data-msg="${index}">
        <span class="msg-avatar">A</span>
        <div class="msg-body">
          <div class="msg-name"><b>Aice</b><span>${esc(modelName)}</span></div>
          ${thinking}
          ${message.streaming
            ? `<div class="answer md streaming">${message.html || (message.plain ? esc(message.plain) : '<p><span class="stream-caret"></span></p>')}</div>`
            : `<div class="answer md">${message.html || ''}</div>`}
          ${noCite}
          ${tools}
          ${sourceBar}
        </div>
      </div>`;
    }).join('')}</div>`;
    box.scrollTop = box.scrollHeight;
    const metaText = $el('#chatMetaText');
    if (metaText) metaText.textContent = isGenerating ? '检索与生成中…' : (lastAssistant ? `${lastAssistant.unreferenced ? '未使用本地资料' : `${lastAssistant.sources || 0} 条引用`} · ${lastAssistant.meta || ''}` : '未开始');
    const count = $el('#chatSourceCount');
    if (count) count.textContent = String(lastAssistant?.sources || 0);
    const modelPill = $el('#chatModelPill');
    if (modelPill) modelPill.textContent = modelName;
    const composerModel = $el('#composerModel');
    if (composerModel) composerModel.textContent = modelName;
    syncComposerState();
  };
  openSourcesModal = function (initial = 'citations') {
    const conv = conversations.find((item) => item.id === state.currentConv);
    if (initial === 'trace') {
      const query = lastQuery || [...(conv?.messages || [])].reverse().find((message) => message.role === 'user')?.text || '';
      if (!query) { toast('尚无可检索的问题', 'warn'); return; }
      api.request('/v1/retrieve', { method: 'POST', body: { query, space: state.space || (spaces[0]?.id || 'personal'), topK: 5, mode: 'rrf' } })
        .then((payload) => {
          const chunks = payload.chunks || [];
          const rows = chunks.map((chunk, index) => `<button type="button" class="source-item" data-source-doc="${esc(chunk.doc_id || '')}">
            <span class="source-index">${index + 1}</span>
            <span class="source-info"><b>${esc(chunk.doc_id || '文档')}</b><p>${esc(chunk.text || '')}</p><p style="color:var(--text-4);margin-top:3px">${esc(spaceName(chunk.space))} · ${esc((chunk.heading_path || []).join(' › '))} · 第 ${chunk.line_start || '?'} 行</p></span>
            <span class="source-score">${chunk.score != null ? Number(chunk.score).toFixed(2) : '—'}</span>
          </button>`).join('');
          openModal({
            title: '检索过程', sub: `${chunks.length} 个命中 · RRF`, size: 'lg',
            body: `<div class="source-list">${rows || '<div class="empty-mini">没有检索命中</div>'}</div>`,
            footer: `<span class="muted small" style="margin-right:auto">来自 /v1/retrieve 的真实检索结果</span><button type="button" class="btn ghost" data-close>关闭</button>`,
            onMount(root) { root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal)); }
          });
        })
        .catch((error) => toast(error.message || '检索失败', 'danger'));
      return;
    }
    const assistant = [...(conv?.messages || [])].reverse().find((message) => message.role === 'assistant');
    const citations = assistant?.citations || lastCitations || [];
    const rows = citations.map((citation, index) => `<button type="button" class="source-item" data-source-doc="${esc(citation.doc_id || '')}">
      <span class="source-index">${index + 1}</span>
      <span class="source-info"><b>${esc(citation.doc_id || '文档')}</b><p>${esc(citation.text || '')}</p><p style="color:var(--text-4);margin-top:3px">${esc(spaceName(citation.space))} · ${esc((citation.heading_path || []).join(' › '))} · 第 ${citation.line_start || '?'} 行</p></span>
      <span class="source-score">${citation.score != null ? Number(citation.score).toFixed(2) : '—'}</span>
    </button>`).join('');
    openModal({
      title: '证据与检索', sub: `${citations.length} 条引用`, size: 'lg',
      body: `<div class="evidence-tabs"><button type="button" class="is-active">引用 · ${citations.length}</button></div>
        <div class="source-list">${rows || '<div class="empty-mini">本条回答没有引用</div>'}</div>`,
      footer: `<span class="muted small" style="margin-right:auto">引用来自本地记忆树，可回到原文定位</span><button type="button" class="btn ghost" data-close>关闭</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        root.querySelectorAll('[data-source-doc]').forEach((button) => button.addEventListener('click', () => {
          const docId = button.dataset.sourceDoc;
          const doc = docs.find((item) => item.title === docId || item.path.endsWith(docId));
          if (doc) { closeModal(); openDocModal(doc.id); }
        }));
      }
    });
  };
  async function refreshConversations() {
    try {
      const items = await api.request('/v1/conversations');
      const current = state.currentConv;
      const existing = current ? conversations.find((conv) => conv.id === current) : null; // 保留当前会话已加载的消息与流式状态
      conversations.length = 0;
      items.forEach((item) => {
        const same = existing && existing.id === item.id; // 只有当前会话沿用内存中的消息
        conversations.push({ id: item.id, group: dayGroup(item.updated_at), title: item.title || '新对话', preview: item.preview || '尚无消息', time: relTime(item.updated_at), messages: same ? existing.messages : [], _loaded: same ? existing._loaded : false, _loading: false });
      });
      if (state.currentConv && !conversations.some((conv) => conv.id === state.currentConv)) { // 列表刷新后当前会话仍存在才保持选中
        state.currentConv = conversations[0]?.id || null;
      }
      renderConversations();
    } catch (error) { /* 静默，主链路不受影响 */ }
  }

  /* ---------------- 审批 ---------------- */
  renderApprovals = function () {
    const body = $el('#approvalRows');
    if (!body) return;
    const query = ($el('#approvalSearch')?.value || '').trim().toLowerCase();
    const list = approvals.filter((item) => {
      if (state.approvalFilter === 'pending' && item.status !== 'pending') return false;
      if (state.approvalFilter === 'approved' && item.status !== 'approved') return false;
      if (state.approvalFilter === 'rejected' && item.status !== 'rejected') return false;
      if (state.approvalFilter === 'conflict' && !['conflict', 'error'].includes(item.status)) return false;
      return !query || `${item.title} ${item.file} ${item.source}`.toLowerCase().includes(query);
    });
    const visiblePending = list.filter((item) => item.status === 'pending');
    state.selectedApprovals = new Set([...state.selectedApprovals].filter((id) => visiblePending.some((item) => item.id === id)));
    body.innerHTML = list.length ? list.map((item) => `<tr data-approval="${item.id}" class="${state.selectedApprovals.has(item.id) ? 'is-selected' : ''}">
      <td class="check-col">${item.status === 'pending' ? `<label class="check"><input type="checkbox" class="row-check" data-check-approval="${item.id}" ${state.selectedApprovals.has(item.id) ? 'checked' : ''}><i></i></label>` : ''}</td>
      <td><div class="request-cell"><b>${esc(item.title)}</b><span>${esc(item.op)} · ${esc(item.reason || '待审阅')}</span></div></td>
      <td><span class="source-chip"><span class="source-logo ${item.sourceType}">${item.sourceType === 'human' ? '人' : 'A'}</span>${esc(item.source)}</span></td>
      <td><span class="doc-path">${esc(item.file)}</span></td>
      <td><span class="risk ${item.risk}">${item.riskText}</span></td>
      <td><span class="log-time">${esc(item.time)}</span></td>
      <td><span class="status-dot ${item.status}"><i></i>${({ pending: '待处理', approved: '已通过', rejected: '已拒绝', conflict: '冲突', error: '失败' })[item.status] || item.status}</span>${item.errorMessage ? `<div class="muted" style="font-size:10px;margin-top:3px">${esc(item.errorMessage)}</div>` : ''}</td>
      <td><span class="row-go">${icon('chev-r', 'ic ic-12')}</span></td>
    </tr>`).join('') : `<tr><td colspan="8"><div class="empty-mini">${state.approvalFilter === 'pending' ? '没有待处理的审批' : '暂无记录'}</div></td></tr>`;
    const pendingCount = approvals.filter((item) => item.status === 'pending').length;
    const tabCount = $el('#approvalTabCount');
    if (tabCount) { tabCount.textContent = String(pendingCount); tabCount.hidden = pendingCount === 0; }
    if ($el('#approvalCount')) $el('#approvalCount').textContent = state.approvalFilter === 'pending' ? `${pendingCount} 条待处理` : `${list.length} 条记录`;
    updateBulkBar(visiblePending);
    refreshApprovalStats();
    const selectAll = $el('#approvalSelectAll');
    if (selectAll) {
      const selectable = list.filter((item) => item.status === 'pending');
      const selected = selectable.filter((item) => state.selectedApprovals.has(item.id)).length;
      selectAll.checked = selectable.length > 0 && selected === selectable.length;
      selectAll.indeterminate = selected > 0 && selected < selectable.length;
    }
    updateBadges();
  };
  function refreshApprovalStats() {
    const stats = $all('.mini-stat b');
    if (stats.length < 4) return;
    const pending = approvals.filter((item) => item.status === 'pending').length;
    const info = state.pendingStats || {};
    stats[0].textContent = String(info.pending != null ? info.pending : pending);
    stats[1].textContent = String(info.todayApproved || 0);
    stats[2].textContent = formatDuration(Number(info.avgHandleMs || 0)) || '—';
    stats[3].textContent = String(info.blocked || 0);
  }
  function diffFromLines(beforeLines, afterLines) {
    const before = (beforeLines || []).map((line) => String(line));
    const after = (afterLines || []).map((line) => String(line));
    const rows = [{ t: 'hunk', text: `@@ -1,${before.length} +1,${after.length} @@` }];
    let prefix = 0;
    while (prefix < before.length && prefix < after.length && before[prefix] === after[prefix]) prefix += 1;
    let suffix = 0;
    while (suffix < before.length - prefix && suffix < after.length - prefix && before[before.length - 1 - suffix] === after[after.length - 1 - suffix]) suffix += 1;
    for (let index = 0; index < prefix; index += 1) rows.push({ t: 'ctx', text: before[index] });
    for (let index = prefix; index < before.length - suffix; index += 1) rows.push({ t: 'del', text: '-' + before[index] });
    for (let index = prefix; index < after.length - suffix; index += 1) rows.push({ t: 'add', text: '+' + after[index] });
    for (let index = before.length - suffix; index < before.length; index += 1) rows.push({ t: 'ctx', text: before[index] });
    return rows;
  }
  openApprovalModal = async function (id) {
    const item = approvals.find((approval) => approval.id === id);
    if (!item) return;
    try {
      const detail = await api.request(`/v1/pending/${encodeURIComponent(id)}`);
      pendingDetail = detail;
      const before = detail.diff?.before || (detail.beforeContent || '').split('\n');
      const after = detail.diff?.after || (detail.afterContent || '').split('\n');
      const rows = diffFromLines(before, after);
      const status = ({ STAGED: 'pending', COMMITTED: 'approved', REJECTED: 'rejected', CONFLICT: 'conflict', ERROR: 'error' })[detail.status] || 'pending';
      const statusText = ({ pending: '待处理', approved: '已通过', rejected: '已拒绝', conflict: '冲突', error: '失败' })[status] || status;
      const pending = status === 'pending';
      const conflict = status === 'conflict';
      const short = (value) => (value ? String(value).slice(0, 12) : '—');
      openModal({
        title: '审批请求', sub: `${item.op} · ${detail.targetPath}`, size: 'lg',
        body: `<div class="modal-meta-grid">
          <div><span>来源</span><b>${esc(detail.clientId || item.source)}</b></div>
          <div><span>风险等级</span><b>${item.riskText}</b></div>
          <div><span>请求时间</span><b>${esc(relTime(detail.createdAt))}</b></div>
          <div><span>状态</span><b><span class="status-dot ${status}"><i></i>${statusText}</span></b></div>
        </div>
        <div class="modal-meta-grid" style="margin-top:8px">
          <div><span>基线 hash</span><b title="${esc(detail.baseHash || '')}">${esc(short(detail.baseHash))}</b></div>
          <div><span>当前 hash</span><b title="${esc(detail.currentHash || '')}">${esc(short(detail.currentHash))}</b></div>
          <div><span>内容 hash</span><b title="${esc(detail.contentHash || '')}">${esc(short(detail.contentHash))}</b></div>
          <div><span>提交</span><b title="${esc(detail.commitHash || '')}">${esc(short(detail.commitHash))}</b></div>
        </div>
        ${detail.errorMessage ? `<div class="modal-note danger" style="margin-top:10px">${icon('shield', 'ic ic-14')}<span>${esc(detail.errorMessage)}</span></div>` : ''}
        <div class="modal-section-title">变更目的</div>
        <p style="margin:0 0 4px;font-size:11px;color:var(--text-2);line-height:1.6">${esc(detail.reason || '未填写')}</p>
        <div class="modal-section-title">差异预览</div>
        ${diffHTML(rows)}
        ${conflict ? `<div class="modal-note" style="margin-top:12px">${icon('info', 'ic ic-14')}<span>基线已变化，本次未写入。可以“以当前文件为基线重新提交”，生成一条新的待审批记录。</span></div>` : ''}
        ${status === 'approved' ? `<div class="modal-note" style="margin-top:12px">${icon('info', 'ic ic-14')}<span>该请求已通过${detail.commitHash ? `，提交 ${esc(detail.commitHash)}` : ''}。</span></div>` : ''}`,
        footer: pending
          ? `<button type="button" class="btn danger-ghost" id="rejectApproval">拒绝</button><span class="spacer"></span><button type="button" class="btn ghost" data-close>稍后处理</button><button type="button" class="btn primary" id="approveApproval">批准并提交</button>`
          : conflict
            ? `<span class="status-dot conflict" style="margin-right:auto"><i></i>冲突</span><button type="button" class="btn ghost" data-close>关闭</button><button type="button" class="btn primary" id="retryApproval">以当前文件为基线重新提交</button>`
            : `<span class="status-dot ${status}" style="margin-right:auto"><i></i>${statusText}</span>${status === 'approved' && detail.commitHash ? '<button type="button" class="btn ghost" id="copyApprovalCommit">复制提交号</button>' : ''}<button type="button" class="btn ghost" data-close>关闭</button>`,
        onMount(root) {
          root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
          root.querySelector('#approveApproval')?.addEventListener('click', async (event) => {
            const button = event.currentTarget;
            button.disabled = true; button.textContent = '提交中…';
            try {
              const result = await api.request(`/v1/pending/${encodeURIComponent(id)}/approve`, { method: 'POST', body: {} });
              closeModal();
              toast(`已批准并提交 · ${result.commitHash || ''}`);
              await loadAll();
            } catch (error) { toast(error.message || '批准失败', 'danger'); button.disabled = false; button.textContent = '批准并提交'; }
          });
          root.querySelector('#rejectApproval')?.addEventListener('click', () => openRejectModal(item));
          root.querySelector('#copyApprovalCommit')?.addEventListener('click', () => copyText(detail.commitHash || ''));
          root.querySelector('#retryApproval')?.addEventListener('click', async (event) => {
            const button = event.currentTarget;
            button.disabled = true; button.textContent = '提交中…';
            try {
              const result = await api.request('/v1/ingest', { method: 'POST', body: {
                clientId: 'retry', space: detail.space, targetPath: detail.targetPath,
                baseHash: detail.currentHash || null, content: detail.afterContent,
                reason: detail.reason || '冲突重试', operation: detail.operation || 'WRITE',
              } });
              closeModal();
              toast(`已重新提交为待审批${result.id ? ' · ' + String(result.id).slice(0, 8) : ''}`);
              await loadAll();
            } catch (error) { toast(error.message || '重新提交失败', 'danger'); button.disabled = false; button.textContent = '以当前文件为基线重新提交'; }
          });
        }
      });
    } catch (error) { toast(error.message || '加载审批详情失败', 'danger'); }
  };
  openRejectModal = function (item) {
    openModal({
      title: '拒绝审批', sub: item.title, size: 'sm',
      body: `<div class="form-modal"><label class="field"><span>拒绝原因（会写入日志）</span><textarea id="rejectReason" placeholder="例如：未提供备份，暂不允许删除"></textarea></label></div>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn danger" id="confirmReject">确认拒绝</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        root.querySelector('#confirmReject')?.addEventListener('click', async (event) => {
          const reason = root.querySelector('#rejectReason').value.trim();
          if (!reason) { toast('请填写拒绝原因', 'warn'); return; }
          const button = event.currentTarget;
          button.disabled = true; button.textContent = '提交中…';
          try {
            await api.request(`/v1/pending/${encodeURIComponent(item.id)}/reject`, { method: 'POST', body: { reason } });
            closeModal();
            toast('已拒绝该请求', 'warn');
            await loadAll();
          } catch (error) { toast(error.message || '拒绝失败', 'danger'); button.disabled = false; button.textContent = '确认拒绝'; }
        });
      }
    });
  };
  batchApproveSelected = async function () {
    const ids = [...state.selectedApprovals];
    if (!ids.length) { toast('请先选择审批项', 'warn'); return; }
    if (!confirm(`批准 ${ids.length} 条请求并提交？高风险项会以红色标记，但仍可批量批准。`)) return;
    const button = $el('#approvalBatchBtn');
    if (button) { button.disabled = true; button.classList.add('is-loading'); }
    try {
      const results = await api.request('/v1/pending/batch-approve', { method: 'POST', body: { ids } });
      const ok = (results || []).filter((item) => item.status !== 'ERROR').length;
      const failed = (results || []).length - ok;
      state.selectedApprovals.clear();
      toast(`已批准 ${ok} 项${failed ? `，${failed} 项失败` : ''}`, failed ? 'warn' : 'ok');
      await loadAll();
    } catch (error) { toast(error.message || '批量批准失败', 'danger'); }
    finally { if (button) { button.disabled = false; button.classList.remove('is-loading'); } }
  };
  async function batchRejectSelected() {
    const ids = [...state.selectedApprovals];
    if (!ids.length) { toast('请先选择审批项', 'warn'); return; }
    openModal({
      title: '批量拒绝', sub: `${ids.length} 条待处理请求`, size: 'sm',
      body: `<div class="form-modal"><label class="field"><span>拒绝原因（会写入每条日志）</span><textarea id="batchRejectReason" placeholder="例如：批量导入内容待重新整理"></textarea></label></div>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn danger" id="confirmBatchReject">拒绝 ${ids.length} 条</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        root.querySelector('#confirmBatchReject')?.addEventListener('click', async (event) => {
          const reason = root.querySelector('#batchRejectReason').value.trim();
          if (!reason) { toast('请填写拒绝原因', 'warn'); return; }
          const button = event.currentTarget;
          button.disabled = true; button.textContent = '提交中…';
          let ok = 0;
          let failed = 0;
          for (const id of ids) {
            try {
              await api.request(`/v1/pending/${encodeURIComponent(id)}/reject`, { method: 'POST', body: { reason } });
              ok += 1;
            } catch (error) { failed += 1; }
          }
          closeModal();
          state.selectedApprovals.clear();
          toast(`已拒绝 ${ok} 项${failed ? `，${failed} 项失败` : ''}`, failed ? 'warn' : 'ok');
          await loadAll();
        });
      }
    });
  };

  /* ---------------- 文档 ---------------- */
  function simpleMarkdown(text) {
    return renderMarkdown(text, []) || '<p class="muted">空文档</p>'; // 文档预览与回答共用渲染器，表格与代码块同样成型
  }
  openDocModal = async function (id) {
    const doc = docs.find((item) => item.id === id);
    if (!doc) return;
    currentDoc = doc;
    try {
      const detail = await api.request(`/v1/documents/${encodeURIComponent(id)}`);
      const content = await api.request(`/v1/vault/document?space=${encodeURIComponent(doc.spaceId)}&path=${encodeURIComponent(detail.path)}`);
      const contentText = content.content || '';
      openModal({
        title: esc(detail.title), sub: esc(`${doc.space} / ${detail.path}`), size: 'lg',
        body: `<div class="modal-meta-grid">
          <div><span>空间</span><b>${esc(doc.space)}</b></div>
          <div><span>更新时间</span><b>${esc(relTime(detail.updatedAt))}</b></div>
          <div><span>状态</span><b>${esc(detail.status === 'INDEXED' ? '已索引' : detail.status === 'FAILED' ? '索引失败' : '待索引')}</b></div>
          <div><span>检索块</span><b>${detail.chunkCount || 0} 块 · ${fmtBytes(detail.sizeBytes)}</b></div>
        </div>
        <div class="reader-tabs" id="readerTabs"><button type="button" data-reader="preview" class="is-active">预览</button><button type="button" data-reader="versions">版本</button><button type="button" data-reader="info">信息</button></div>
        <div class="reader-panel" id="readerPreview"><div class="doc-preview md">${simpleMarkdown(content.content || '')}</div></div>
        <div class="reader-panel" id="readerVersions" hidden><div class="empty-mini">正在读取 Git 历史…</div></div>
        <div class="reader-panel" id="readerInfo" hidden><div class="doc-info-grid"><div><span>路径</span><b>${esc(detail.path)}</b></div><div><span>标签</span><b>${esc((detail.tags || []).join(' · ') || '无')}</b></div><div><span>内容摘要</span><b>${esc((detail.contentHash || '').slice(0, 12))}</b></div><div><span>提交</span><b>${esc(detail.commit || '—')}</b></div></div></div>`,
        footer: `<button type="button" class="btn ghost reader-fav-btn ${detail.favorite ? 'is-on' : ''}" id="docFavModal">${icon('star', 'ic ic-14')}<span>${detail.favorite ? '已收藏' : '收藏'}</span></button><button type="button" class="btn ghost" id="docEdit">${icon('edit', 'ic ic-14')}编辑</button><button type="button" class="btn ghost danger-text" id="docDelete">${icon('trash', 'ic ic-14')}删除</button><button type="button" class="btn ghost" id="docRebuild">${icon('refresh', 'ic ic-14')}重建索引</button><span class="spacer"></span><button type="button" class="btn ghost" data-close>关闭</button>`,
        onMount(root) {
          root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
          const switchReader = (tab) => {
            root.querySelectorAll('[data-reader]').forEach((button) => button.classList.toggle('is-active', button.dataset.reader === tab));
            root.querySelector('#readerPreview').hidden = tab !== 'preview';
            root.querySelector('#readerVersions').hidden = tab !== 'versions';
            root.querySelector('#readerInfo').hidden = tab !== 'info';
          };
          root.querySelectorAll('[data-reader]').forEach((button) => button.addEventListener('click', () => switchReader(button.dataset.reader)));
          root.querySelector('#docFavModal')?.addEventListener('click', async () => {
            try {
              const result = await api.request(`/v1/documents/${encodeURIComponent(id)}/favorite`, { method: 'POST', body: {} });
              doc.fav = result.favorite === true;
              if (doc.fav) favoriteDocs.add(id); else favoriteDocs.delete(id);
              renderDocs();
              closeModal();
              toast(doc.fav ? '已收藏该文档' : '已取消收藏');
            } catch (error) { toast(error.message || '收藏失败', 'danger'); }
          });
          root.querySelector('#docEdit')?.addEventListener('click', () => { closeModal(); openEditDocModal(doc, detail, contentText); });
          root.querySelector('#docDelete')?.addEventListener('click', () => { closeModal(); deleteDoc(doc); });
          root.querySelector('#docRebuild')?.addEventListener('click', async () => {
            try { await api.request(`/v1/documents/${encodeURIComponent(id)}/reindex`, { method: 'POST', body: {} }); toast('已排队重建该文档索引'); closeModal(); }
            catch (error) { toast(error.message || '重建失败', 'danger'); }
          });
          api.request(`/v1/documents/${encodeURIComponent(id)}/versions`).then((versions) => {
            const panel = root.querySelector('#readerVersions');
            panel.innerHTML = versions.length ? `<div class="version-list">${versions.map((version) => `<div class="version-item ${version.current ? 'is-current' : ''}">
              <span class="version-dot"></span><div><b>v${version.version}${version.current ? ' · 当前' : ''}</b><div><span>${esc(relTime(version.at))} · ${esc(version.author)}</span><span> · ${esc(version.message)}</span></div></div>
              <span class="spacer"></span>${version.current ? '<span class="pill tiny ok"><i></i>已发布</span>' : `<button type="button" class="btn ghost" data-version="${esc(version.commit)}">查看差异</button>`}</div>`).join('')}</div>` : '<div class="empty-mini">尚无提交历史</div>';
            panel.querySelectorAll('[data-version]').forEach((button) => button.addEventListener('click', () => openVersionDiff(doc, button.dataset.version)));
          }).catch(() => { const panel = root.querySelector('#readerVersions'); if (panel) panel.innerHTML = '<div class="empty-mini">Git 历史不可用</div>'; });
        }
      });
    } catch (error) {
      if (error.status === 404) { // 元数据残留或文件已被外部删除
        const index = docs.findIndex((item) => item.id === id); // 原数组由原型脚本声明为常量
        if (index >= 0) docs.splice(index, 1); // 原地移除无效条目
        renderDocs();
        toast('文档已不存在，已从列表移除', 'warn');
        try { await loadAll(); } catch (refreshError) { /* 刷新失败时保留本地移除结果 */ }
        return;
      }
      toast(error.message || '加载文档失败', 'danger');
    }
  };
  function showContextMenu(items, x, y) {
    document.querySelector('.ctx-menu')?.remove();
    const menu = document.createElement('div');
    menu.className = 'ctx-menu';
    menu.setAttribute('role', 'menu');
    items.forEach(([label, action, danger]) => {
      const button = document.createElement('button');
      button.type = 'button';
      button.className = `ctx-item${danger ? ' danger' : ''}`;
      button.setAttribute('role', 'menuitem');
      button.textContent = label;
      button.addEventListener('click', () => { menu.remove(); action(); });
      menu.appendChild(button);
    });
    document.body.appendChild(menu);
    const rect = menu.getBoundingClientRect();
    menu.style.left = `${Math.max(8, Math.min(x, window.innerWidth - rect.width - 8))}px`;
    menu.style.top = `${Math.max(8, Math.min(y, window.innerHeight - rect.height - 8))}px`;
  }

  function openDocContextMenu(id, x, y) {
    const doc = docs.find((item) => String(item.id) === String(id));
    if (!doc) return;
    showContextMenu([
      ['打开', () => openDocModal(doc.id)],
      ['复制路径', () => copyText(`${doc.space} / ${doc.rawPath || ''}`)],
      ['在资源管理器打开', () => api.request(`/v1/vault/reveal?space=${encodeURIComponent(doc.spaceId)}&path=${encodeURIComponent(doc.rawPath || '')}`)
        .then(() => toast('已在资源管理器中定位'))
        .catch((error) => toast(error.message || '无法打开资源管理器', 'danger'))],
      ['删除', () => deleteDoc(doc), true],
    ], x, y);
  }

  function openSpaceContextMenu(id, x, y) {
    showContextMenu([
      ['在此新建文档', () => openCreateDocModal(id)],
      ['重命名空间', () => openRenameSpaceModal(id)],
      ['复制空间名', () => copyText(spaceName(id))],
      ['删除空间', () => openDeleteSpaceModal(id), true],
    ], x, y);
  }

  function openRenameSpaceModal(id) {
    openModal({
      title: '重命名空间', sub: `当前：${spaceName(id)}`, size: 'sm',
      body: `<div class="form-modal"><label class="field"><span>新名称</span><input type="text" id="renameSpaceName" maxlength="100" value="${esc(id)}"></label><div class="modal-note" style="margin-top:10px">${icon('info', 'ic ic-14')}<span>只支持自动发现的空间；配置型空间（如个人）请修改配置后重启。</span></div></div>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="renameSpaceConfirm">重命名</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        root.querySelector('#renameSpaceName')?.focus?.();
        root.querySelector('#renameSpaceConfirm')?.addEventListener('click', async () => {
          const name = root.querySelector('#renameSpaceName').value.trim();
          if (!name) { toast('请输入新名称', 'warn'); return; }
          try {
            await api.request(`/v1/spaces/${encodeURIComponent(id)}`, { method: 'PATCH', body: { name } });
            closeModal();
            toast(`空间已重命名为 ${name}`);
            await loadAll();
          } catch (error) { toast(error.message || '重命名失败', 'danger'); }
        });
      }
    });
  }

  function openDeleteSpaceModal(id) {
    openModal({
      title: '删除空间', sub: `仅允许删除空空间：${spaceName(id)}`, size: 'sm',
      body: `<div class="form-modal"><div class="modal-note danger">${icon('shield', 'ic ic-14')}<span>目录中除 index.md 外仍有文件时会被拒绝；仍被工具绑定的空间也不能删除。</span></div><label class="field" style="margin-top:12px"><span>输入空间名确认</span><input type="text" id="deleteSpaceConfirm" placeholder="${esc(id)}"></label></div>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn danger-ghost" id="deleteSpaceConfirmBtn">删除空间</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        root.querySelector('#deleteSpaceConfirm')?.focus?.();
        root.querySelector('#deleteSpaceConfirmBtn')?.addEventListener('click', async () => {
          const confirm = root.querySelector('#deleteSpaceConfirm').value.trim();
          try {
            const result = await api.request(`/v1/spaces/${encodeURIComponent(id)}?confirm=${encodeURIComponent(confirm)}`, { method: 'DELETE' });
            closeModal();
            if (result?.syncStatus === 'PUSHED') toast(`空间 ${spaceName(id)} 已删除 · 已同步到云端`, 'warn');
            else if (result?.syncStatus === 'FAILED') toast(`空间 ${spaceName(id)} 已删除 · 云端同步失败：${result.syncMessage || '请稍后在 Git 同步中手动推送'}`, 'danger', 6000);
            else toast(`空间 ${spaceName(id)} 已删除`, 'warn');
            await loadAll();
          } catch (error) { toast(error.message || '删除失败', 'danger'); }
        });
      }
    });
  }

  const NEW_FOLDER_OPTION = '__new_folder__'; // 新建文档弹窗里手动填写新文件夹的选项值
  function docFolderOptionsHtml(spaceId, selected) { // 目录下拉读取真实文件夹列表，并额外提供新建入口
    const folders = folderChoicesFor(spaceId);
    const current = selected && folders.includes(selected) ? selected : '';
    return `<option value="" ${current ? '' : 'selected'}>空间根目录</option>`
      + folders.map((path) => `<option value="${esc(path)}" ${path === current ? 'selected' : ''}>${esc(path)}</option>`).join('')
      + `<option value="${NEW_FOLDER_OPTION}">＋ 新建文件夹…</option>`;
  }

  function openCreateDocModal(presetSpace) {
    const today = new Date().toISOString().slice(0, 10);
    const filter = state.docFilter;
    let selectedSpace = presetSpace || (filter.space !== 'all' ? filter.space : '');
    let selectedFolder = '';
    if (!presetSpace && filter.folder !== 'all') {
      const parsed = parseFolderKey(filter.folder);
      if (parsed) { selectedSpace = parsed.spaceId; selectedFolder = parsed.path; } // 当前选中的根目录或子目录成为默认目录
    }
    if (!spaces.some((space) => space.id === selectedSpace)) selectedSpace = spaces[0]?.id || 'personal';
    const spaceOptions = spaces.map((space) => `<option value="${esc(space.id)}" ${space.id === selectedSpace ? 'selected' : ''}>${esc(space.name)}</option>`).join('');
    openModal({
      title: '新建文档', sub: '目录索引自动生成；普通文档的元数据可留空', size: 'md',
      body: `<div class="form-modal">
        <div class="form-row"><label class="field"><span>空间</span><select id="createDocSpace">${spaceOptions || '<option value="personal">个人</option>'}</select></label><label class="field"><span>目录</span><select id="createDocFolder">${docFolderOptionsHtml(selectedSpace, selectedFolder)}</select></label></div>
        <label class="field" id="createDocNewFolderField" hidden><span>新文件夹名称</span><input type="text" id="createDocNewFolder" maxlength="200" placeholder="例如：规范/指南，支持多级目录" autocomplete="off"></label>
        <div class="form-row"><label class="field"><span>标题</span><input type="text" id="createDocTitle" placeholder="文档标题"></label><label class="field"><span>文件名</span><input type="text" id="createDocFile" placeholder="留空则用标题.md"></label></div>
        <label class="field"><span>summary（可选）</span><input type="text" id="createDocSummary" placeholder="留空则使用标题"></label>
        <label class="field"><span>tags（可选）</span><input type="text" id="createDocTags" placeholder="例如：[规范, 导航]"></label>
        <label class="field"><span>last_updated</span><input type="text" id="createDocUpdated" value="${today}" placeholder="YYYY-MM-DD"></label>
        <div class="modal-note" style="margin-top:12px">${icon('info', 'ic ic-14')}<span>正文直接提交 Git 并排队索引；目录 index.md 由程序自动维护。</span></div>
      </div>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="createDocConfirm">创建</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        const spaceSelect = root.querySelector('#createDocSpace');
        const folderSelect = root.querySelector('#createDocFolder');
        const newFolderField = root.querySelector('#createDocNewFolderField');
        const newFolderInput = root.querySelector('#createDocNewFolder');
        const syncNewFolder = () => {
          const creating = folderSelect.value === NEW_FOLDER_OPTION;
          newFolderField.hidden = !creating;
          if (!creating) newFolderInput.value = '';
        };
        folderSelect.addEventListener('change', () => {
          syncNewFolder();
          if (folderSelect.value === NEW_FOLDER_OPTION) newFolderInput.focus();
        });
        spaceSelect.addEventListener('change', () => { // 切换空间后目录选项只列该空间的真实文件夹，默认回到根目录
          folderSelect.innerHTML = docFolderOptionsHtml(spaceSelect.value, '');
          syncNewFolder();
        });
        const titleInput = root.querySelector('#createDocTitle');
        const fileInput = root.querySelector('#createDocFile');
        titleInput?.addEventListener('input', () => { if (!fileInput.value.trim()) fileInput.placeholder = `${titleInput.value.trim() || '标题'}.md`; });
        root.querySelector('#createDocConfirm')?.addEventListener('click', async () => {
          const space = spaceSelect.value;
          const title = titleInput.value.trim();
          if (!title) { toast('请填写标题', 'warn'); return; }
          const sanitize = (value) => String(value || '').replace(/[<>:"|?*\u0000-\u001f]/g, '').replace(/^[\s.]+|[\s.]+$/g, ''); // 目录与文件名不能包含 Windows 保留字符
          let folderValue = folderSelect.value;
          if (folderValue === NEW_FOLDER_OPTION) {
            folderValue = newFolderInput.value.trim().replace(/\\/g, '/');
            if (!folderValue) { toast('请填写新文件夹名称', 'warn'); newFolderInput.focus(); return; }
          }
          const folder = folderValue.trim().replace(/\\/g, '/').split('/').map(sanitize).filter(Boolean).join('/');
          let file = sanitize((fileInput.value.trim().replace(/\\/g, '/').split('/').pop()) || '');
          if (!file) file = sanitize(title.replace(/[\\/]/g, ' '));
          if (!file) { toast('请填写有效标题或文件名', 'warn'); return; }
          if (!file.toLowerCase().endsWith('.md')) file += '.md';
          const path = folder ? `${folder}/${file}` : file;
          const summary = root.querySelector('#createDocSummary').value.trim() || title;
          const tagsRaw = root.querySelector('#createDocTags').value.trim();
          const tags = tagsRaw ? (tagsRaw.startsWith('[') ? tagsRaw : `[${tagsRaw}]`) : '[]';
          const updated = root.querySelector('#createDocUpdated').value.trim() || today;
          const content = `---\nsummary: ${summary}\ntags: ${tags}\nlast_updated: ${updated}\n---\n\n# ${title}\n`;
          const confirm = root.querySelector('#createDocConfirm');
          confirm.disabled = true; confirm.textContent = '创建中…';
          try {
            if (folder && !folderChoicesFor(space).includes(folder)) { // 手填的新文件夹先创建（含目录 index.md），再写入文档
              await api.request('/v1/vault/folder', { method: 'POST', body: { space, path: folder, summary: '' } });
            }
            await api.request('/v1/documents/import', { method: 'POST', body: { space, path, content, message: '人工新建文档' } });
            closeModal();
            toast(`已创建 ${path}`);
            await loadAll();
            navigate('docs');
          } catch (error) { toast(error.message || '创建文档失败', 'danger'); }
          finally { confirm.disabled = false; confirm.textContent = '创建'; }
        });
      }
    });
  }

  function openCreateFolderModal() {
    const spaceOptions = spaces.map((space) => `<option value="${esc(space.id)}" ${space.id === (state.docFilter.space !== 'all' ? state.docFilter.space : spaces[0]?.id) ? 'selected' : ''}>${esc(space.name)}</option>`).join(''); // 目录必须落在已授权空间内
    openModal({
      title: '新建目录', sub: '在记忆树中创建目录，随后可把文档写入该目录', size: 'md',
      body: `<div class="form-modal">
        <label class="field"><span>空间</span><select id="createFolderSpace">${spaceOptions || '<option value="personal">个人</option>'}</select></label>
        <label class="field"><span>目录路径</span><input type="text" id="createFolderPath" placeholder="例如：规范/指南，支持多级目录"></label>
        <label class="field"><span>summary（可选，最多50字）</span><input type="text" id="createFolderSummary" maxlength="50" placeholder="留空则使用“目录名目录索引”"></label>
        <div class="modal-note" style="margin-top:12px">${icon('info', 'ic ic-14')}<span>会创建目录并生成 index.md；摘要写入其 frontmatter，并同步到父目录索引。</span></div>
      </div>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="createFolderConfirm">创建</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        root.querySelector('#createFolderPath')?.focus?.();
        root.querySelector('#createFolderConfirm')?.addEventListener('click', async () => {
          const space = root.querySelector('#createFolderSpace').value;
          const raw = root.querySelector('#createFolderPath').value.trim().replace(/\\/g, '/');
          const path = raw.split('/').map((part) => part.trim()).filter(Boolean).join('/'); // 去掉多余分隔符但保留多级结构
          if (!path) { toast('请填写目录路径', 'warn'); return; }
          const summary = root.querySelector('#createFolderSummary').value.trim();
          const confirm = root.querySelector('#createFolderConfirm');
          confirm.disabled = true; confirm.textContent = '创建中…';
          try {
            await api.request('/v1/vault/folder', { method: 'POST', body: { space, path, summary } });
            closeModal();
            toast(`已创建目录 ${path}`);
            await loadAll(); // 立即刷新目录树与文档列表
            navigate('docs');
          } catch (error) { toast(error.message || '创建目录失败', 'danger'); }
          finally { confirm.disabled = false; confirm.textContent = '创建'; }
        });
      }
    });
  }

  function openCreateSpaceModal() {
    openModal({
      title: '新建空间', sub: '在记忆库根目录创建新的知识空间', size: 'sm',
      body: `<div class="form-modal">
        <label class="field"><span>空间名称</span><input type="text" id="createSpaceName" placeholder="例如：工作、学习、规范" maxlength="100"></label>
        <div class="modal-note" style="margin-top:12px">${icon('info', 'ic ic-14')}<span>会创建同名目录，并自动生成 index.md 入口文档。</span></div>
      </div>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="createSpaceConfirm">创建</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        root.querySelector('#createSpaceName')?.focus?.();
        root.querySelector('#createSpaceConfirm')?.addEventListener('click', async () => {
          const name = root.querySelector('#createSpaceName').value.trim();
          if (!name) { toast('请填写空间名称', 'warn'); return; }
          const confirm = root.querySelector('#createSpaceConfirm');
          confirm.disabled = true; confirm.textContent = '创建中…';
          try {
            const result = await api.request('/v1/spaces', { method: 'POST', body: { name } });
            closeModal();
            toast(`已创建空间 ${result.name}`);
            await loadAll(); // 刷新空间列表与使用统计
            state.docFilter.space = result.id;
            state.docFilter.folder = 'all';
            state.space = result.id;
            docPage = 1;
            navigate('docs');
            renderDocs();
          } catch (error) { toast(error.message || '创建空间失败', 'danger'); }
          finally { confirm.disabled = false; confirm.textContent = '创建'; }
        });
      }
    });
  }

  function reindexPhaseLabel(task) { // 任务阶段统一中文展示
    const map = { queued: '排队中', reindex: '重建全文', vector: '同步向量', incremental: '增量处理', done: '已完成', failed: '失败', cancelled: '已取消' };
    return map[task.phase] || (task.status === 'done' ? '已完成' : '处理中');
  }
  function reindexTaskRow(task) { // 单个索引任务行
    const actions = [];
    if (task.status === 'error') actions.push(`<button type="button" class="link-btn" data-reindex-retry="${esc(task.id)}">重试</button>`);
    if (task.status === 'running' && task.phase === 'queued') actions.push(`<button type="button" class="link-btn" data-reindex-cancel="${esc(task.id)}">取消</button>`);
    const pill = task.status === 'done'
      ? '<span class="pill tiny ok"><i></i>完成</span>'
      : task.status === 'error'
        ? (task.phase === 'cancelled' ? '<span class="pill tiny warn"><i></i>已取消</span>' : '<span class="pill tiny danger"><i></i>失败</span>')
        : `<span class="pill tiny"><i></i>${esc(reindexPhaseLabel(task))} ${Number(task.progress || 0)}%</span>`;
    return `<div class="reindex-task">
      <div class="reindex-task-main"><b>${esc(spaceName(task.space))}</b><small>${task.mode === 'full' ? '全量重建' : '增量'}${task.vector ? ' · 含向量' : ''} · ${esc(relTime(task.createdAt))}</small></div>
      <div class="reindex-task-state">${pill}${task.error ? `<small class="danger-text">${esc(task.error)}</small>` : ''}</div>
      <div class="reindex-task-actions">${actions.join('')}</div>
    </div>`;
  }
  function renderGitRemotes(data) {
    const branch = $el('#gitRemoteBranch');
    if (branch) {
      if (data.initialized === false) {
        branch.textContent = '仓库尚未初始化';
      } else {
        const counts = `${data.ahead ? ' · ↑' + data.ahead : ''}${data.behind ? ' · ↓' + data.behind : ''}`;
        branch.textContent = `当前分支 ${data.branch || '—'} · 上游 ${data.upstream || '未设置'}${counts}`;
      }
    }
    const list = $el('#gitRemoteList');
    if (!list) return;
    const remotes = data.remotes || [];
    list.innerHTML = remotes.length ? remotes.map((remote) => `<div class="git-remote-item" data-remote="${esc(remote.name)}">
      <div class="git-remote-head"><b>${esc(remote.name)}</b>${remote.current ? '<span class="pill subtle">默认</span>' : ''}<span class="spacer"></span>
        <button type="button" class="link-btn" data-git-upstream="${esc(remote.name)}">设为上游</button>
        <button type="button" class="link-btn" data-git-test="${esc(remote.name)}">测试</button>
        <button type="button" class="link-btn danger-text" data-git-delete="${esc(remote.name)}">删除</button></div>
      <div class="git-remote-edit"><input class="input sm" data-git-url="${esc(remote.name)}" value="${esc(remote.url || '')}" maxlength="500"><button type="button" class="btn ghost sm" data-git-save="${esc(remote.name)}">保存地址</button></div>
    </div>`).join('') : '<div class="muted">尚未配置任何远程</div>';
  }

  function renderGitRepo(data) {
    const state = $el('#gitRepoState');
    const init = $el('#gitInitBtn');
    const initialized = data.initialized !== false;
    if (state) state.textContent = initialized ? '已初始化，可提交与同步' : '未初始化：当前文件夹还不是 Git 仓库';
    if (init) init.hidden = initialized;
  }

  async function loadGitCredentialStatus() {
    const helper = $el('#gitHttpsHelper');
    if (!helper) return;
    try {
      const data = await api.request('/v1/git/credentials');
      const https = data?.https || {};
      const name = https.helper;
      let summary = name ? `系统助手：${name}` : '未检测到系统 Git 凭据管理器';
      if (https.saved) {
        summary += ` · 已保存${https.host ? ` ${https.host}` : ''} 的登录凭据${https.username ? `（用户名：${https.username}）` : ''}`;
      } else if (name) {
        summary += ' · 尚未保存 HTTPS 凭据';
      }
      helper.textContent = summary;
      const userInput = $el('#gitHttpsUser');
      if (userInput && userInput.dataset.dirty !== '1') userInput.value = https.username || '';
      const passwordInput = $el('#gitHttpsPassword');
      if (passwordInput) passwordInput.placeholder = https.saved ? '已保存，输入新密码或令牌可更新' : '个人访问令牌更安全';
      const ssh = data?.ssh || {};
      const state = $el('#gitSshState');
      if (state) state.textContent = ssh.keyExists ? (ssh.configured ? '已生成，仅绑定本仓库' : '已生成，但仓库未绑定') : '尚未生成';
      const publicKey = $el('#gitSshPublic');
      if (publicKey) publicKey.value = ssh.publicKey || '';
      const generate = $el('#gitSshGen');
      if (generate) generate.disabled = Boolean(ssh.keyExists);
      const remove = $el('#gitSshDel');
      if (remove) remove.disabled = !ssh.keyExists;
    } catch (error) {
      helper.textContent = error.message || '读取凭据状态失败';
    }
  }

  async function loadGitRemotes() {
    const list = $el('#gitRemoteList');
    if (!list) return;
    try {
      const data = await api.request('/v1/git/remote');
      gitRemoteSnapshot = data;
      renderGitRepo(data);
      renderGitRemotes(data);
      const nameInput = $el('#gitRemoteName');
      const urlInput = $el('#gitRemoteUrl');
      const current = (data.remotes || []).find((remote) => remote.current) || (data.remotes || [])[0] || null;
      if (current && nameInput && urlInput && !gitRemoteFormDirty) { // 已保存的远程设置直接显示在表单里，修改后可保存为更新
        nameInput.value = current.name || 'origin';
        urlInput.value = current.url || '';
      }
      await loadGitCredentialStatus();
    } catch (error) {
      list.innerHTML = `<div class="muted">${esc(error.message || '读取远程失败')}</div>`;
    }
  }

  function openGitSyncModal() {
    const defaultMessage = () => `文档更新 ${new Date().toISOString().slice(0, 16).replace('T', ' ')}`;
    openModal({
      title: 'Git 同步', sub: '提交记忆树变更、推送或快进拉取', size: 'lg',
      body: `<span id="gitSyncMarker" hidden></span><div class="modal-meta-grid">
        <div><span>分支</span><b id="gitBranch">—</b></div>
        <div><span>远程</span><b id="gitRemote" style="word-break:break-all">—</b></div>
        <div><span>跟踪</span><b id="gitTrack">—</b></div>
        <div><span>最近提交</span><b id="gitLast">—</b></div>
      </div>
      <div class="modal-section-title">工作区变更 <b id="gitDirtyCount">0</b></div>
      <div class="boot-log" id="gitFiles" style="max-height:150px;overflow:auto;margin-top:6px"><div>读取中…</div></div>
      <label class="field" style="margin-top:14px"><span>提交说明</span><input type="text" id="gitMessage" maxlength="200" value="${esc(defaultMessage())}"></label>
      <div class="modal-note">${icon('shield', 'ic ic-14')}<span>提交包含全部工作区变更（git add -A）；推送使用当前分支的 upstream；拉取只做快进合并，不自动 merge。</span></div>`,
      footer: `<button type="button" class="btn ghost" id="gitRefresh">${icon('refresh', 'ic ic-14')}刷新</button><button type="button" class="btn ghost" id="gitPull">${icon('download', 'ic ic-14')}拉取</button><button type="button" class="btn ghost" id="gitPush">${icon('upload', 'ic ic-14')}推送</button><button type="button" class="btn primary" id="gitCommit">提交全部变更</button><button type="button" class="btn ghost" data-close>关闭</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        const token = {}; // 本次弹窗实例标识；关闭或被其它弹窗替换后，迟到响应不得再写 DOM
        const marker = root.querySelector('#gitSyncMarker');
        if (marker) marker.__aiceGitSyncToken = token;
        const part = (selector) => root.querySelector(selector);
        const active = () => { const current = part('#gitSyncMarker'); return Boolean(current && current.__aiceGitSyncToken === token); };
        const setText = (selector, text) => { const node = part(selector); if (node) node.textContent = text; };
        const render = (status) => {
          if (!active()) return; // 弹窗已关闭或已切换到其它弹窗：忽略过期状态
          const files = status.files || [];
          setText('#gitBranch', status.branch || '—');
          setText('#gitRemote', status.remote || '未配置远程');
          setText('#gitTrack', status.upstream ? `↑${status.ahead || 0}  ↓${status.behind || 0}` : '未配置 upstream');
          const last = status.lastCommit || {};
          setText('#gitLast', last.shortHash ? `${last.shortHash} · ${last.message || ''}` : '尚未提交');
          setText('#gitDirtyCount', String(files.length));
          const list = part('#gitFiles');
          if (list) {
            list.innerHTML = files.length
              ? files.map((file) => `<div>${esc(file.status || '??')}  ${esc(file.path)}</div>`).join('')
              : '<div>工作区干净，没有可提交的变更</div>';
          }
          const commitButton = part('#gitCommit');
          const pushButton = part('#gitPush');
          const pullButton = part('#gitPull');
          if (commitButton) {
            commitButton.disabled = files.length === 0 || (status.conflicts || 0) > 0;
            commitButton.title = status.conflicts ? '存在冲突，请先人工处理' : '';
          }
          if (pushButton) pushButton.disabled = !status.upstream;
          if (pullButton) pullButton.disabled = files.length > 0 || !status.upstream;
        };
        const load = async () => {
          try { render(await api.request('/v1/git/status')); }
          catch (error) { if (active()) toast(error.message || '读取 Git 状态失败', 'danger'); }
        };
        const refreshButton = part('#gitRefresh');
        const commitButton = part('#gitCommit');
        const pushButton = part('#gitPush');
        const pullButton = part('#gitPull');
        refreshButton?.addEventListener('click', load);
        commitButton?.addEventListener('click', async () => {
          const message = part('#gitMessage')?.value.trim() || '';
          if (!message) { toast('请填写提交说明', 'warn'); return; }
          commitButton.disabled = true;
          try {
            const result = await api.request('/v1/git/commit', { method: 'POST', body: { message } });
            if (active()) toast(`已提交 ${String(result.commit || '').slice(0, 8)}`);
            await load();
            await loadAll();
          } catch (error) { if (active()) toast(error.message || '提交失败', 'danger'); await load(); }
        });
        pushButton?.addEventListener('click', async () => {
          pushButton.disabled = true;
          try {
            await api.request('/v1/git/push', { method: 'POST', body: {} });
            if (active()) toast('已推送到远程');
            await load();
          } catch (error) { if (active()) toast(error.message || '推送失败', 'danger'); }
          finally { await load(); }
        });
        pullButton?.addEventListener('click', async () => {
          pullButton.disabled = true;
          try {
            const result = await api.request('/v1/git/pull', { method: 'POST', body: {} });
            if (active()) toast(Number(result?.pulled || 0) > 0 ? `已快进拉取 ${Number(result.pulled)} 个提交` : '已是最新，没有需要拉取的云端提交');
            await load();
            await loadAll();
          } catch (error) { if (active()) toast(error.message || '拉取失败', 'danger'); }
          finally { await load(); }
        });
        load();
      }
    });
  }

  function openReindexModal() {
    const spaceOptions = spaces.map((space) => `<option value="${esc(space.id)}">${esc(space.name)}</option>`).join(''); // 只允许真实空间
    openModal({
      title: '重建索引', sub: '选择范围与方式，任务在后台串行执行', size: 'lg',
      body: `<div class="form-modal">
        <div class="form-row">
          <label class="field"><span>空间</span><select id="reindexSpace"><option value="all">全部空间</option>${spaceOptions}</select></label>
          <label class="field"><span>方式</span><select id="reindexMode"><option value="incremental">增量（只处理变更）</option><option value="full">全量重建</option></select></label>
        </div>
        <label class="check" style="margin:6px 0 10px"><input type="checkbox" id="reindexVector" checked><i></i><span>同时同步向量索引</span></label>
        <label class="field"><span>备注</span><input type="text" id="reindexNote" maxlength="200" placeholder="可选，例如：更新知识库后重建"></label>
        <div class="modal-section-title" style="margin-top:14px">最近任务</div>
        <div id="reindexTaskList" class="reindex-task-list"><div class="empty-mini">加载中…</div></div>
      </div>`,
      footer: `<span class="muted small" style="margin-right:auto" id="reindexHint">任务串行执行，不会同时重建</span><button type="button" class="btn ghost" data-close>关闭</button><button type="button" class="btn primary" id="reindexSubmit">开始索引</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        const list = root.querySelector('#reindexTaskList');
        let timer = null;
        let lastRunning = 0;
        const renderTasks = (items) => {
          if (!list || !list.isConnected) return; // 弹窗关闭后停止渲染
          list.innerHTML = items.length ? items.slice(0, 8).map(reindexTaskRow).join('') : '<div class="empty-mini">还没有索引任务</div>';
          const running = items.filter((task) => task.status === 'running').length;
          if (running !== lastRunning) { // 任务完成或新增时刷新文档与概览
            lastRunning = running;
            if (running === 0) loadAll();
          }
        };
        const refreshTasks = async () => {
          if (!list || !list.isConnected) { if (timer) clearInterval(timer); timer = null; return; }
          try { renderTasks(await api.request('/v1/ops/tasks') || []); } catch (error) { /* 轮询失败继续 */ }
        };
        list.addEventListener('click', async (event) => {
          const retry = event.target.closest('[data-reindex-retry]');
          const cancel = event.target.closest('[data-reindex-cancel]');
          if (!retry && !cancel) return;
          const button = retry || cancel;
          button.disabled = true;
          try {
            await api.request(`/v1/ops/tasks/${encodeURIComponent(button.dataset.reindexRetry || button.dataset.reindexCancel)}/${retry ? 'retry' : 'cancel'}`, { method: 'POST', body: {} });
            toast(retry ? '已重新排队索引任务' : '已取消排队任务');
            await refreshTasks();
          } catch (error) { toast(error.message || '操作失败', 'danger'); }
          finally { button.disabled = false; }
        });
        refreshTasks();
        timer = setInterval(refreshTasks, 1500);
        root.querySelector('#reindexSubmit')?.addEventListener('click', async () => {
          const target = root.querySelector('#reindexSpace').value;
          const full = root.querySelector('#reindexMode').value === 'full';
          const vector = root.querySelector('#reindexVector').checked;
          const note = root.querySelector('#reindexNote').value.trim();
          const targets = target === 'all' ? spaces.map((space) => space.id) : [target];
          if (!targets.length) { toast('没有可用的空间', 'warn'); return; }
          const submit = root.querySelector('#reindexSubmit');
          submit.disabled = true; submit.textContent = '提交中…';
          try {
            for (const space of targets) {
              await api.request('/v1/ops/reindex', { method: 'POST', body: { space, full, vector, note } }); // 逐空间排队，后端串行执行
            }
            toast(targets.length > 1 ? `已提交 ${targets.length} 个索引任务` : '索引任务已提交');
            await refreshTasks();
          } catch (error) { toast(error.message || '提交索引任务失败', 'danger'); }
          finally { submit.disabled = false; submit.textContent = '开始索引'; }
        });
      }
    });
  }

  function confirmDeleteFolder(key) { // 删除目录前明确提示可删除范围
    const [spaceId, ...rest] = String(key).split('::');
    const path = rest.join('::');
    if (!spaceId || !path) return;
    openModal({
      title: '删除目录', sub: `${spaceName(spaceId)} / ${path}`, size: 'sm',
      body: `<div class="modal-note">${icon('info', 'ic ic-14')}<span>只能删除空目录，或只包含自动生成 index.md 的目录。目录中的文档请先单独删除。</span></div>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn danger" id="confirmDelFolder">删除</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        root.querySelector('#confirmDelFolder')?.addEventListener('click', async () => {
          const button = root.querySelector('#confirmDelFolder');
          button.disabled = true; button.textContent = '删除中…';
          try {
            const result = await api.request(`/v1/vault/folder?space=${encodeURIComponent(spaceId)}&path=${encodeURIComponent(path)}`, { method: 'DELETE' });
            closeModal();
            if (result?.syncStatus === 'PUSHED') toast(`已删除目录 ${path} · 已同步到云端`);
            else if (result?.syncStatus === 'FAILED') toast(`已删除目录 ${path} · 云端同步失败：${result.syncMessage || '请稍后在 Git 同步中手动推送'}`, 'danger', 6000);
            else toast(`已删除目录 ${path}`);
            if (state.docFilter.folder === key) state.docFilter.folder = 'all'; // 当前筛选指向被删目录时回到全部
            if (treeOpen) { // 同时移除该节点及其后代的展开状态
              [...treeOpen].forEach((item) => { if (item === key || item.startsWith(`${key}/`)) treeOpen.delete(item); });
            }
            await loadAll();
          } catch (error) { toast(error.message || '删除目录失败', 'danger'); }
          finally { button.disabled = false; button.textContent = '删除'; }
        });
      }
    });
  }

  function splitDocFrontmatter(text) {
    const source = String(text || '');
    const lines = source.split(/\r?\n/);
    if (lines[0] !== '---') return { fields: {}, extras: [], body: source, hasFrontmatter: false };
    let end = -1;
    for (let i = 1; i < lines.length; i += 1) { if (lines[i].trim() === '---') { end = i; break; } }
    if (end < 0) return { fields: {}, extras: [], body: source, hasFrontmatter: false };
    const fields = { summary: '', tags: '', last_updated: '' };
    const extras = [];
    for (let i = 1; i < end; i += 1) {
      const line = lines[i];
      const match = line.match(/^(summary|tags|last_updated)\s*:\s*(.*)$/);
      if (match) fields[match[1]] = match[2].trim();
      else if (line.trim()) extras.push(line);
    }
    return { fields, extras, body: lines.slice(end + 1).join('\n').replace(/^\n+/, ''), hasFrontmatter: true };
  }

  function buildDocContent(fields, body, extras) {
    const summary = String(fields.summary || '').replace(/\r?\n/g, ' ').trim();
    let tags = String(fields.tags || '[]').trim();
    if (tags && !tags.startsWith('[')) tags = `[${tags}]`;
    const updated = String(fields.last_updated || '').trim() || new Date().toISOString().slice(0, 10);
    const extra = (extras || []).filter((line) => line.trim()).join('\n');
    return `---\nsummary: ${summary}\ntags: ${tags || '[]'}\nlast_updated: ${updated}${extra ? '\n' + extra : ''}\n---\n\n${body.replace(/^\n+/, '')}`;
  }

  function openEditDocModal(doc, detail, contentText) {
    const parsed = splitDocFrontmatter(contentText);
    const fields = {
      summary: parsed.fields.summary || '',
      tags: parsed.fields.tags || '[]',
      last_updated: parsed.fields.last_updated || new Date().toISOString().slice(0, 10),
    };
    openModal({
      title: '编辑文档', sub: `${doc.space} / ${detail.path}`, size: 'lg',
      body: `<div class="form-modal">
        <details class="meta-fold" ${parsed.hasFrontmatter ? '' : 'open'}>
          <summary>元数据 summary / tags / last_updated${fields.summary ? ' · ' + esc(fields.summary) : ''}</summary>
          <div class="form-row" style="margin-top:10px"><label class="field"><span>summary</span><input type="text" id="editDocSummary" value="${esc(fields.summary)}" maxlength="200"></label><label class="field"><span>last_updated</span><input type="text" id="editDocUpdated" value="${esc(fields.last_updated)}" placeholder="YYYY-MM-DD"></label></div>
          <label class="field"><span>tags</span><input type="text" id="editDocTags" value="${esc(fields.tags)}" placeholder="[规范, 导航]"></label>
        </details>
        <label class="switch-line" style="display:flex;gap:10px;align-items:center;margin:10px 0"><input type="checkbox" id="editDocRawToggle"><span>原始 Markdown 模式（直接编辑 frontmatter）</span></label>
        <label class="field" id="editDocBodyWrap"><span>正文</span><textarea id="editDocBody" rows="16" spellcheck="false">${esc(parsed.body)}</textarea></label>
        <label class="field" id="editDocRawWrap" hidden><span>完整 Markdown</span><textarea id="editDocContent" rows="18" spellcheck="false">${esc(contentText)}</textarea></label>
      </div>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="editDocConfirm">保存更改</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        const raw = root.querySelector('#editDocRawToggle');
        const bodyWrap = root.querySelector('#editDocBodyWrap');
        const rawWrap = root.querySelector('#editDocRawWrap');
        const collect = () => {
          const body = root.querySelector('#editDocBody').value;
          return buildDocContent({
            summary: root.querySelector('#editDocSummary').value,
            tags: root.querySelector('#editDocTags').value,
            last_updated: root.querySelector('#editDocUpdated').value,
          }, body, parsed.extras);
        };
        raw.addEventListener('change', () => {
          const rawArea = root.querySelector('#editDocContent');
          if (raw.checked) {
            rawArea.value = collect(); // 进入原始模式前把结构化字段合成完整正文
            bodyWrap.hidden = true; rawWrap.hidden = false; rawArea.focus();
          } else {
            const next = splitDocFrontmatter(rawArea.value); // 退出时把原始正文拆回字段
            root.querySelector('#editDocSummary').value = next.fields.summary || '';
            root.querySelector('#editDocTags').value = next.fields.tags || '[]';
            root.querySelector('#editDocUpdated').value = next.fields.last_updated || fields.last_updated;
            root.querySelector('#editDocBody').value = next.body;
            parsed.extras = next.extras;
            bodyWrap.hidden = false; rawWrap.hidden = true;
          }
        });
        root.querySelector('#editDocConfirm')?.addEventListener('click', async () => {
          const content = raw.checked ? root.querySelector('#editDocContent').value : collect();
          if (!content.trim()) { toast('正文不能为空', 'warn'); return; }
          try {
            await api.request('/v1/documents/import', { method: 'POST', body: { space: doc.spaceId, path: detail.path, content, message: '人工编辑文档' } });
            closeModal();
            toast('文档已保存并提交');
            await loadAll();
            navigate('docs');
          } catch (error) { toast(error.message || '保存文档失败', 'danger'); }
        });
      }
    });
  }

  function deleteDoc(doc) {
    if (!confirm(`删除「${doc.title || doc.path}」？会提交一次删除 Git 记录，索引随后增量重建。`)) return;
    api.request(`/v1/documents/${encodeURIComponent(doc.id)}`, { method: 'DELETE' })
      .then(async (result) => {
        const base = `已删除 ${doc.path || doc.title}${result.commitHash ? ' · ' + String(result.commitHash).slice(0, 8) : ''}`;
        if (result.syncStatus === 'PUSHED') toast(`${base} · 已同步到云端`);
        else if (result.syncStatus === 'FAILED') toast(`${base} · 云端同步失败：${result.syncMessage || '请稍后在 Git 同步中手动推送'}`, 'danger', 6000);
        else if (result.syncStatus === 'NO_UPSTREAM') toast(`${base} · 未配置远程，仅删除本地文档`, 'warn', 5000);
        else toast(base);
        await loadAll();
        navigate('docs');
      })
      .catch((error) => toast(error.message || '删除文档失败', 'danger'));
  }

  function openVersionDiff(doc, commit) {
    api.request(`/v1/documents/${encodeURIComponent(doc.id)}/diff?commit=${encodeURIComponent(commit)}`).then((detail) => {
      openModal({
        title: '版本差异', sub: `${doc.title} · ${commit.slice(0, 8)}`, size: 'lg',
        body: `${diffHTML(diffFromLines(detail.before, detail.after))}<div class="modal-note" style="margin-top:12px">${icon('info', 'ic ic-14')}<span>版本差异只用于审阅，不会回写正文。</span></div>`,
        footer: `<span class="spacer"></span><button type="button" class="btn ghost" data-close>关闭</button>`,
        onMount(root) { root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal)); }
      });
    }).catch((error) => toast(error.message || '读取版本差异失败', 'danger'));
  }
  toggleDocFavorite = async function (id) {
    const doc = docs.find((item) => item.id === id);
    if (!doc) return;
    try {
      const method = doc.fav ? 'DELETE' : 'POST';
      const result = await api.request(`/v1/documents/${encodeURIComponent(id)}/favorite`, { method, body: {} });
      doc.fav = result.favorite === true;
      if (doc.fav) favoriteDocs.add(id); else favoriteDocs.delete(id);
      renderDocs();
      toast(doc.fav ? '已收藏该文档' : '已取消收藏', doc.fav ? 'ok' : 'warn');
    } catch (error) { toast(error.message || '收藏失败', 'danger'); }
  };
  openImportModal = function () {
    const spaceOptions = spaces.map((space) => `<option value="${esc(space.id)}">${esc(space.name)}</option>`).join('');
    openModal({
      title: '导入文档', sub: '可拖拽多个 .md，先暂存或直接导入', size: 'md',
      body: `<div class="form-modal">
        <div class="drop-zone" id="dropZone"><span class="drop-ico">${icon('upload')}</span><b>拖拽 Markdown 文件到这里</b><span>或 <button type="button" class="link-btn" id="pickFile">浏览文件</button></span><small>支持 .md · 可多选 · 单文件不超过 5 MB</small></div>
        <div id="fileList" class="file-list"></div>
        <div class="form-row" style="margin-top:14px"><label class="field" style="margin:0"><span>目标空间</span><select id="importSpace">${spaceOptions || '<option value="personal">个人</option>'}</select></label><label class="field" style="margin:0"><span>目录</span><input id="importFolder" type="text" placeholder="例如：规范"></label></div>
        <div class="form-row" style="margin-top:12px"><label class="check"><input type="checkbox" id="importDirect"><i></i><span>人工直接导入（跳过审批，立即提交 Git）</span></label></div>
        <div class="modal-note" style="margin-top:12px">${icon('shield', 'ic ic-14')}<span>默认进入待审批；直接导入仅建议在人工确认内容后使用。</span></div>
      </div>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="doImport">开始导入</button>`,
      onMount(root) {
        const today = new Date().toISOString().slice(0, 10);
        const maxBytes = 5 * 1024 * 1024;
        const files = [];
        const fileList = root.querySelector('#fileList');
        const zone = root.querySelector('#dropZone');
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        const render = () => {
          fileList.innerHTML = files.length ? files.map((file, index) => `<div class="file-row import-file" data-file-index="${index}">
            <div class="import-file-head">${icon('file', 'ic ic-14')}<span>${esc(file.name)}</span><b>${fmtBytes(file.size)}</b><button type="button" class="link-btn danger-text" data-remove-file="${index}">移除</button></div>
            ${file.parsed.hasFrontmatter
              ? '<small class="muted">自带 frontmatter，导入时原样保留</small>'
              : `<div class="import-meta">
                  <input class="input sm" data-import-summary="${index}" value="${esc(file.summary)}" placeholder="summary" maxlength="200">
                  <input class="input sm" data-import-tags="${index}" value="${esc(file.tags)}" placeholder="tags">
                  <input class="input sm" data-import-updated="${index}" value="${esc(file.updated)}" placeholder="last_updated">
                </div>`}
          </div>`).join('') : '<div class="muted">尚未添加文件</div>';
        };
        const addFiles = async (list) => {
          for (const selected of Array.from(list || [])) {
            if (!selected || !selected.name || !selected.name.toLowerCase().endsWith('.md')) {
              toast(`仅支持 .md 文件：${selected?.name || '未知文件'}`, 'warn');
              continue;
            }
            if (selected.size > maxBytes) { toast(`${selected.name} 超过 5 MB`, 'warn'); continue; }
            if (files.some((item) => item.name === selected.name)) { toast(`已添加同名文件：${selected.name}`, 'warn'); continue; }
            const text = await selected.text();
            const parsed = splitDocFrontmatter(text);
            files.push({
              name: selected.name,
              size: selected.size,
              content: text,
              parsed,
              summary: parsed.fields.summary || selected.name.replace(/\.md$/i, ''),
              tags: parsed.fields.tags || '[]',
              updated: parsed.fields.last_updated || today,
            });
          }
          render();
        };
        render();
        const input = document.createElement('input');
        input.type = 'file';
        input.accept = '.md,text/markdown';
        input.multiple = true;
        input.style.display = 'none';
        document.body.appendChild(input);
        input.addEventListener('change', async () => { await addFiles(input.files); input.value = ''; });
        root.querySelector('#pickFile')?.addEventListener('click', (event) => { event.stopPropagation(); input.click(); });
        zone.addEventListener('click', (event) => { if (!event.target.closest('button')) input.click(); });
        ['dragenter', 'dragover'].forEach((name) => zone.addEventListener(name, (event) => {
          event.preventDefault(); event.stopPropagation(); zone.classList.add('is-dragover');
        }));
        zone.addEventListener('dragleave', (event) => { event.preventDefault(); zone.classList.remove('is-dragover'); });
        zone.addEventListener('drop', async (event) => {
          event.preventDefault(); event.stopPropagation(); zone.classList.remove('is-dragover');
          await addFiles(event.dataTransfer?.files);
        });
        fileList.addEventListener('click', (event) => {
          const remove = event.target.closest('[data-remove-file]');
          if (!remove) return;
          files.splice(Number(remove.dataset.removeFile), 1);
          render();
        });
        root.querySelector('#doImport')?.addEventListener('click', async () => {
          if (!files.length) { toast('请先添加文件', 'warn'); return; }
          const space = root.querySelector('#importSpace').value;
          const folder = root.querySelector('#importFolder').value.trim();
          const direct = root.querySelector('#importDirect').checked;
          const button = root.querySelector('#doImport');
          button.disabled = true; button.textContent = '导入中…';
          let imported = 0;
          let failed = 0;
          for (let index = 0; index < files.length; index += 1) {
            const file = files[index];
            let content = file.content;
            if (!file.parsed.hasFrontmatter) { // 无 frontmatter 时按每行字段生成
              content = buildDocContent({
                summary: root.querySelector(`[data-import-summary="${index}"]`)?.value.trim() || file.name.replace(/\.md$/i, ''),
                tags: root.querySelector(`[data-import-tags="${index}"]`)?.value.trim() || '[]',
                last_updated: root.querySelector(`[data-import-updated="${index}"]`)?.value.trim() || today,
              }, file.parsed.body, []);
            }
            const path = (folder ? folder + '/' : '') + file.name;
            try {
              if (direct) {
                await api.request('/v1/documents/import', { method: 'POST', body: { space, path, content, message: '人工直接导入' } });
              } else {
                await api.request('/v1/ingest', { method: 'POST', body: { clientId: 'manual', space, targetPath: path, baseHash: null, content, reason: '人工导入', operation: 'WRITE' } });
              }
              imported += 1;
            } catch (error) {
              failed += 1;
              toast(`${file.name}：${error.message || '导入失败'}`, 'danger');
            }
          }
          input.remove();
          toast(`已导入 ${imported} 个文件${failed ? `，${failed} 个失败` : ''}${direct ? '' : '，等待审批'}`, failed ? 'warn' : 'ok');
          if (imported > 0) {
            closeModal();
            await loadAll();
            navigate('docs');
          } else {
            button.disabled = false; button.textContent = '开始导入';
          }
        });
      }
    });
  };

  /* ---------------- 工具、日志、模型、人设、设置 ---------------- */
  openToolConfig = function (id) {
    const tool = tools.find((item) => item.id === id);
    if (!tool) return;
    const draft = toolAccess.permissionDraft(tool, spaces);
    const labels = { read: '读取', write: '写入', delete: '删除' };
    const rows = draft.map((item, index) => {
      const space = spaces.find((candidate) => candidate.id === item.space) || { id: item.space, name: item.space };
      return `<div data-space-row="${index}" style="display:flex;align-items:center;justify-content:space-between;gap:12px;padding:10px 0;border-bottom:1px solid var(--line, #e7eaf0)">
        <div><b>${esc(space.name)}</b><span style="display:block;color:var(--muted, #7a8291);font-size:12px">${esc(space.id)}</span></div>
        <div class="cap-picker">${toolAccess.PERMISSION_CAPS.map((cap) => `<label class="cap-check"><input type="checkbox" data-space-cap="${cap}" ${item.caps.includes(cap) ? 'checked' : ''}><span>${labels[cap]}</span></label>`).join('')}</div>
      </div>`;
    }).join('') || '<div class="modal-note">当前没有可用空间，请先创建空间。</div>';
    openModal({
      title: `${tool.name} 权限配置`, sub: tool.kind, size: 'md',
      body: `<div class="modal-note" style="margin-bottom:8px">${icon('shield', 'ic ic-14')}<span>按空间分别勾选读取、写入、删除。写入隐含读取；删除是高危能力，提交仍只进入 pending 等待人工批准；未勾选的空间不可访问。</span></div>
        <div>${rows}</div>
        <div class="form-row" style="margin-top:14px"><label class="field" style="margin:0"><span>每分钟限流</span><div class="input-suffix"><input type="number" id="toolRate" value="${tool.rateLimitPerMin || 120}"><em>次</em></div></label></div>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="saveToolCaps">保存权限</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        root.querySelector('#saveToolCaps')?.addEventListener('click', async () => {
          const spacePermissions = toolAccess.collectSpacePermissions([...root.querySelectorAll('[data-space-row]')].map((row) => ({
            space: draft[Number(row.dataset.spaceRow)]?.space,
            caps: [...row.querySelectorAll('[data-space-cap]:checked')].map((input) => input.dataset.spaceCap),
          })));
          if (!spacePermissions.length) { toast('请至少为一个空间勾选能力', 'warn'); return; }
          const caps = [...new Set(spacePermissions.flatMap((item) => item.caps))];
          const rateLimitPerMin = Number(root.querySelector('#toolRate').value) || 120;
          try {
            await api.request(`/v1/tools/${encodeURIComponent(id)}/capabilities`, { method: 'PUT', body: { caps, rateLimitPerMin, spacePermissions } });
            closeModal();
            toast(`${tool.name} 权限已更新`);
            await loadAll();
          } catch (error) { toast(error.message || '保存权限失败', 'danger'); }
        });
      }
    });
  };
  testToolConnection = async function (id, button) {
    if (!button || button.classList.contains('is-testing')) return;
    const original = button.innerHTML;
    button.classList.add('is-testing');
    button.innerHTML = `${icon('refresh', 'ic ic-12')}测试中`;
    try {
      const result = await api.request(`/v1/tools/${encodeURIComponent(id)}/test`, { method: 'POST', body: {} });
      const tool = tools.find((item) => item.id === id);
      if (tool) {
        tool.lastTest = { ok: !!result.ok, message: result.message || (result.ok ? '连接正常' : '连接失败'), latencyMs: result.latencyMs };
        renderTools();
      }
      toast(`${result.ok ? '连接正常' : '连接失败'} · ${result.latencyMs} ms${result.message ? ' · ' + result.message : ''}`, result.ok ? 'ok' : 'danger');
    } catch (error) { toast(error.message || '测试失败', 'danger'); }
    finally { button.classList.remove('is-testing'); button.innerHTML = original; }
  };
  openAddToolModal = function () {
    const labels = { read: '读取', write: '写入', delete: '删除' };
    const permissionRows = spaces.map((space, index) => `<div data-new-space-row="${index}" style="display:flex;align-items:center;justify-content:space-between;gap:12px;padding:10px 0;border-bottom:1px solid var(--line, #e7eaf0)">
      <div><b>${esc(space.name)}</b><span style="display:block;color:var(--muted, #7a8291);font-size:12px">${esc(space.id)}</span></div>
      <div class="cap-picker">${toolAccess.PERMISSION_CAPS.map((cap) => `<label class="cap-check"><input type="checkbox" data-new-space-cap="${cap}" ${index === 0 && cap === 'read' ? 'checked' : ''}><span>${labels[cap]}</span></label>`).join('')}</div>
    </div>`).join('') || '<div class="modal-note">当前没有可用空间，请先创建空间。</div>';
    openModal({
      title: '新增工具', sub: '选择接入方式，令牌只显示一次', size: 'md',
      body: `<div class="form-modal">
        <div class="form-row"><label class="field"><span>工具名称</span><input type="text" id="newToolName" maxlength="100" placeholder="例如：DeepSeek Harness" autofocus></label><label class="field"><span>接入方式</span><select id="newToolKind"><option value="MCP">MCP</option><option value="HTTP">HTTP</option></select></label></div>
        <label class="field" id="newToolEndpointField" hidden><span>服务端点</span><input type="text" id="newToolEndpoint" placeholder="http://127.0.0.1:27123"></label>
        <label class="field" id="newToolAuthField"><span>客户端认证头</span><select id="newToolAuth"><option value="x-api-key">X-API-Key（推荐）</option><option value="bearer">Authorization · Bearer 令牌</option></select></label>
        <label class="field"><span>说明</span><input type="text" id="newToolDesc" maxlength="200" placeholder="可选"></label>
        <div class="modal-section-title">按空间授权</div>
        <div>${permissionRows}</div>
        <div class="form-row" style="margin-top:14px"><label class="field"><span>每分钟限流</span><div class="input-suffix"><input type="number" id="newToolRate" min="1" max="6000" value="120"><em>次</em></div></label></div>
        <div class="modal-note" style="margin-top:10px">${icon('shield', 'ic ic-14')}<span>至少为一个空间勾选能力。写入隐含读取；删除是高危能力，提交仍需人工批准；未列出的空间不可访问。以后新建空间不会自动授权给已有工具。</span></div>
        <div class="modal-note" style="margin-top:10px">${icon('info', 'ic ic-14')}<span>MCP 模式由 Aice 提供 Streamable HTTP 端点，客户端用 URL + 认证头接入；HTTP 模式登记外部服务端点并探测连通性。</span></div>
      </div>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="createTool">创建并签发令牌</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        const kind = root.querySelector('#newToolKind');
        const endpointField = root.querySelector('#newToolEndpointField');
        const authField = root.querySelector('#newToolAuthField');
        const syncKind = () => { endpointField.hidden = kind.value !== 'HTTP'; authField.hidden = kind.value !== 'MCP'; };
        kind.addEventListener('change', syncKind);
        syncKind();
        const submit = async () => {
          const name = root.querySelector('#newToolName').value.trim();
          if (!name) { toast('请输入工具名称', 'warn'); return; }
          const endpoint = root.querySelector('#newToolEndpoint').value.trim();
          if (kind.value === 'HTTP' && !endpoint) { toast('HTTP 接入需要填写服务端点', 'warn'); return; }
          const spacePermissions = toolAccess.collectSpacePermissions([...root.querySelectorAll('[data-new-space-row]')].map((row) => ({
            space: spaces[Number(row.dataset.newSpaceRow)]?.id,
            caps: [...row.querySelectorAll('[data-new-space-cap]:checked')].map((input) => input.dataset.newSpaceCap),
          })));
          if (!spacePermissions.length) { toast('请至少为一个空间勾选能力', 'warn'); return; }
          const caps = [...new Set(spacePermissions.flatMap((item) => item.caps))];
          const body = {
            name,
            kind: kind.value,
            description: root.querySelector('#newToolDesc').value.trim(),
            caps,
            spacePermissions,
            rateLimitPerMin: Math.max(1, Math.min(6000, Number(root.querySelector('#newToolRate').value) || 120)),
          };
          if (kind.value === 'HTTP') body.endpoint = endpoint;
          const button = root.querySelector('#createTool');
          button.disabled = true; button.textContent = '创建中…';
          try {
            const result = await api.request('/v1/tools', { method: 'POST', body });
            const endpointUrl = result.mcpEndpoint || `http://127.0.0.1:${state.service.appliedPort || api.currentPort()}/mcp`;
            const isMcp = kind.value === 'MCP';
            const auth = root.querySelector('#newToolAuth')?.value || 'x-api-key';
            const variants = isMcp ? toolAccess.buildClientConfigs({
              name: result.name || name,
              url: endpointUrl,
              token: result.key || '',
              auth,
            }) : [];
            const configBody = isMcp ? `
                <div class="modal-section-title" style="margin-top:14px">客户端接入配置 <button type="button" class="link-btn" id="copyToolConfig">复制当前</button></div>
                <div class="seg mini tool-config-tabs" id="toolConfigTabs">${variants.map((variant, index) => `<button type="button" data-config-tab="${index}" class="${index === 0 ? 'is-active' : ''}">${esc(variant.label)}</button>`).join('')}</div>
                <div class="modal-note tool-config-desc" id="toolConfigDesc">${icon('info', 'ic ic-14')}<span>${esc(variants[0].description)}</span></div>
                <div class="boot-log" style="max-height:190px;overflow:auto"><pre style="margin:0;white-space:pre-wrap" id="toolConfigPreview">${esc(variants[0].content)}</pre></div>
                <div class="modal-note" style="margin-top:10px">${icon('shield', 'ic ic-14')}<span>令牌只显示这一次。X-API-Key 与 Authorization: Bearer &lt;工具令牌&gt; 均可用于 /mcp；关闭后只能看到掩码，遗失请轮换。</span></div>` : `
                <div class="modal-note" style="margin-top:14px">${icon('info', 'ic ic-14')}<span>HTTP 服务端点已登记。工具页的“测试连接”会向该地址发送 GET 探测，4xx 表示端点可达但可能需要上游凭据。</span></div>`;
            const permissionSummary = toolAccess.describeSpacePermissions(result.spacePermissions, spaces);
            closeModal();
            openModal({
              title: '工具已接入', sub: '令牌只显示这一次，请立即保存', size: 'md',
              body: `<div class="modal-meta-grid"><div><span>名称</span><b>${esc(result.name || name)}</b></div><div><span>授权空间与能力</span><b>${esc(permissionSummary)}</b></div><div><span>限流</span><b>${esc(String(result.rateLimitPerMin || 120))} 次/分</b></div></div>
                <div class="modal-section-title">令牌 <button type="button" class="link-btn" id="copyToolKey">复制</button></div>
                <div class="boot-log"><div>${esc(result.key || '')}</div></div>
                ${configBody}`,
              footer: `<button type="button" class="btn ghost" data-close>完成</button>`,
              onMount(inner) {
                inner.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
                inner.querySelector('#copyToolKey')?.addEventListener('click', () => copyText(result.key || ''));
                let active = 0;
                const tabs = inner.querySelectorAll('[data-config-tab]');
                const preview = inner.querySelector('#toolConfigPreview');
                const desc = inner.querySelector('#toolConfigDesc span');
                tabs.forEach((tab) => tab.addEventListener('click', () => {
                  active = Number(tab.dataset.configTab) || 0;
                  tabs.forEach((item) => item.classList.toggle('is-active', item === tab));
                  if (preview) preview.textContent = variants[active]?.content || '';
                  if (desc) desc.textContent = variants[active]?.description || '';
                }));
                inner.querySelector('#copyToolConfig')?.addEventListener('click', () => copyText(variants[active]?.content || ''));
              }
            });
            await loadAll();
          } catch (error) { toast(error.message || '创建工具失败', 'danger'); }
          finally { button.disabled = false; button.textContent = '创建并签发令牌'; }
        };
        root.querySelector('#createTool').addEventListener('click', submit);
        root.querySelectorAll('#newToolName, #newToolDesc, #newToolRate, #newToolEndpoint').forEach((input) => {
          input.addEventListener('keydown', (event) => { if (event.key === 'Enter') { event.preventDefault(); submit(); } });
        });
        root.querySelector('#newToolName')?.focus?.();
      }
    });
  };
  function showToolClientConfig(tool, title) {
    if (!tool) return;
    const url = tool.endpoint || toolEndpointCache.url || `http://127.0.0.1:${state.service.appliedPort || api.currentPort()}/mcp`;
    const variants = toolAccess.buildClientConfigs({ name: tool.name, url, token: '', auth: 'x-api-key' });
    openModal({
      title: title || `${tool.name} 接入配置`, sub: '令牌不会回显；请在创建或轮换时复制', size: 'md',
      body: `<div class="modal-meta-grid"><div><span>接入方式</span><b>${esc(tool.kind)}</b></div><div><span>认证头</span><b>X-API-Key 或 Bearer</b></div><div><span>传输</span><b>Streamable HTTP</b></div><div><span>端点</span><b>${esc(url)}</b></div></div>
        <div class="seg mini tool-config-tabs" id="toolConfigTabs">${variants.map((variant, index) => `<button type="button" data-config-tab="${index}" class="${index === 0 ? 'is-active' : ''}">${esc(variant.label)}</button>`).join('')}</div>
        <div class="modal-note tool-config-desc" id="toolConfigDesc">${icon('info', 'ic ic-14')}<span>${esc(variants[0].description)}</span></div>
        <div class="boot-log" style="max-height:210px;overflow:auto"><pre style="margin:0;white-space:pre-wrap" id="toolConfigPreview">${esc(variants[0].content)}</pre></div>
        <div class="modal-note" style="margin-top:10px">${icon('shield', 'ic ic-14')}<span>把 ${esc(toolAccess.API_KEY_PLACEHOLDER)} 替换成创建或轮换时只出现一次的令牌。Aice 只在 /mcp 路径接受工具令牌，两种请求头等价。</span></div>`,
      footer: `<button type="button" class="btn ghost" data-close>关闭</button><button type="button" class="btn primary" id="copyClientConfig">复制当前配置</button>`,
      onMount(inner) {
        inner.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        let active = 0;
        const tabs = inner.querySelectorAll('[data-config-tab]');
        const preview = inner.querySelector('#toolConfigPreview');
        const desc = inner.querySelector('#toolConfigDesc span');
        tabs.forEach((tab) => tab.addEventListener('click', () => {
          active = Number(tab.dataset.configTab) || 0;
          tabs.forEach((item) => item.classList.toggle('is-active', item === tab));
          if (preview) preview.textContent = variants[active]?.content || '';
          if (desc) desc.textContent = variants[active]?.description || '';
        }));
        inner.querySelector('#copyClientConfig')?.addEventListener('click', () => copyText(variants[active]?.content || ''));
      }
    });
  }
  function openToolAccessGuide() {
    const counts = toolAccess.countAccessModes(tools);
    const endpoint = toolEndpointCache.url || `http://127.0.0.1:${state.service.appliedPort || api.currentPort()}/mcp`;
    const sample = toolAccess.stringifyConfig({ name: 'aice', url: endpoint, token: '', auth: 'x-api-key' });
    openModal({
      title: '接入指南', sub: '按接入方式选择客户端配置', size: 'md',
      body: `<div class="access-guide-summary"><span class="pill ok tiny"><i></i>MCP ${counts.mcp}</span><span class="pill blue tiny"><i></i>HTTP ${counts.http}</span><span class="muted">已登记工具按接入方式统计</span></div>
        <div class="access-guide-list">
          <div class="access-guide-row"><span class="access-guide-icon">01</span><div><b>Streamable HTTP · X-API-Key</b><p>客户端填写 MCP URL 和请求头 <code>X-API-Key</code>，适用于支持自定义请求头的桌面客户端与 Agent。</p></div><span class="pill ok tiny">推荐</span></div>
          <div class="access-guide-row"><span class="access-guide-icon">02</span><div><b>Streamable HTTP · Bearer</b><p>客户端如果只提供 Authorization 字段，可填写 <code>Bearer &lt;工具令牌&gt;</code>；同一把工具令牌在 /mcp 路径兼容该形式。</p></div><span class="pill subtle tiny">兼容</span></div>
          <div class="access-guide-row"><span class="access-guide-icon">03</span><div><b>JSON 配置导入</b><p>支持 <code>mcpServers</code> 的应用可直接导入下方 JSON；地址为 Streamable HTTP 端点。</p></div><span class="pill subtle tiny">JSON</span></div>
          <div class="access-guide-row"><span class="access-guide-icon">04</span><div><b>本地命令 / STDIO</b><p>Aice 网关不提供 STDIO 子进程协议，只有 MCP 客户端支持远程 URL/HTTP 时才能接入；不要在客户端把传输选成 STDIO。</p></div><span class="pill warn tiny">不支持</span></div>
        </div>
        <div class="modal-section-title">MCP 端点</div>
        <div class="endpoint-value"><code>${esc(endpoint)}</code><button type="button" class="mini-icon" id="copyGuideEndpoint" title="复制端点">${icon('copy', 'ic ic-12')}</button></div>
        <div class="modal-section-title" style="margin-top:14px">JSON 示例 <button type="button" class="link-btn" id="copyGuideConfig">复制</button></div>
        <div class="boot-log" style="max-height:190px;overflow:auto"><pre style="margin:0;white-space:pre-wrap" id="guideConfig">${esc(sample)}</pre></div>
        <div class="modal-note" style="margin-top:10px">${icon('shield', 'ic ic-14')}<span>示例中的 ${esc(toolAccess.API_KEY_PLACEHOLDER)} 需要替换成创建或轮换工具时只显示一次的令牌。令牌遗失时可直接轮换，旧令牌会立即失效。</span></div>`,
      footer: `<button type="button" class="btn ghost" data-close>关闭</button><button type="button" class="btn primary" id="guideCreateTool">新增工具</button>`,
      onMount(inner) {
        inner.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        inner.querySelector('#copyGuideEndpoint')?.addEventListener('click', () => copyText(endpoint));
        inner.querySelector('#copyGuideConfig')?.addEventListener('click', () => copyText(sample));
        inner.querySelector('#guideCreateTool')?.addEventListener('click', () => { closeModal(); openAddToolModal(); });
      }
    });
  }
  exportAuditCsv = function () {
    const from = state.logFilter.range === 'today' ? new Date(new Date().setHours(0, 0, 0, 0)).toISOString() : null;
    const query = new URLSearchParams();
    if (from) query.set('from', from);
    fetch(api.getBase() + '/v1/changes/export?' + query.toString(), { headers: { Authorization: 'Bearer ' + api.getToken() } })
      .then((response) => { if (!response.ok) throw new Error('导出失败'); return response.blob(); })
      .then((blob) => {
        const link = document.createElement('a');
        link.href = URL.createObjectURL(blob);
        link.download = 'aice-changes.csv';
        document.body.appendChild(link);
        link.click();
        link.remove();
        toast('已导出日志');
      })
      .catch((error) => toast(error.message || '导出失败', 'danger'));
  };
  rollbackCommit = function (log) {
    const hash = log.commitFull || log.commit;
    openModal({
      title: '回滚提交', sub: `${String(hash).slice(0, 8)} · ${log.target}`, size: 'sm',
      body: `<div class="modal-note">${icon('warning', 'ic ic-14')}<span>回滚会生成一次新的补偿提交，不会改写历史。</span></div><p style="margin:10px 0 0;font-size:10.5px;color:var(--text-2)">目标：${esc(log.target)}</p>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn danger" id="confirmRollback">确认回滚</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        root.querySelector('#confirmRollback')?.addEventListener('click', async () => {
          try {
            const result = await api.request(`/v1/commits/${encodeURIComponent(hash)}/revert`, { method: 'POST', body: {} });
            closeModal();
            toast(`已生成补偿提交 · ${result.commit || ''}`);
            await loadAll();
          } catch (error) { toast(error.message || '回滚失败', 'danger'); }
        });
      }
    });
  };
  openLogModal = function (id) {
    const log = logs.find((item) => String(item.id) === String(id)) || { id: String(id), target: '', commit: '', commitFull: '' };
    api.request(`/v1/changes/${encodeURIComponent(id)}`).then((detail) => {
      openModal({
        title: '变更详情', sub: `${detail.action} · ${detail.target}`, size: 'lg',
        body: `<div class="modal-meta-grid"><div><span>时间</span><b>${esc(relTime(detail.createdAt))}</b></div><div><span>来源</span><b>${esc(detail.actor)}</b></div><div><span>类型</span><b>${esc(changeType(detail.type))}</b></div><div><span>提交</span><b>${esc(detail.commit || '无')}</b></div></div>
          <div class="modal-section-title">说明</div><p style="margin:0;font-size:11px;color:var(--text-2);line-height:1.6">${esc(detail.detail || '')}</p>
          ${detail.diffJson ? `<div class="modal-section-title">差异预览</div><pre class="boot-log">${esc(detail.diffJson)}</pre>` : ''}`,
        footer: `${detail.commit && ['写入', '审批'].includes(changeType(detail.type)) ? `<button type="button" class="btn ghost danger-text" id="rollbackBtn">${icon('history', 'ic ic-14')}回滚此提交</button>` : ''}<span class="spacer"></span><button type="button" class="btn ghost" data-close>关闭</button>`,
        onMount(root) {
          root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
          root.querySelector('#rollbackBtn')?.addEventListener('click', () => { closeModal(); rollbackCommit({ target: detail.target, commit: detail.commit || log.commit, commitFull: detail.commit || log.commitFull }); });
        }
      });
    }).catch((error) => toast(error.message || '加载变更详情失败', 'danger'));
  };
  fillModelForm = function () {
    const model = models[state.selectedModel];
    if (!model) {
      const name = $el('#modelFormName'); if (name) name.textContent = '未选择模型';
      const provider = $el('#modelFormProvider'); if (provider) provider.textContent = '—';
      applyModelLocalState(null);
      return;
    }
    $el('#modelFormName').textContent = model.name;
    if (modelSamplesId !== model.id) { modelSamplesId = model.id; modelLatencySamples = []; }
    $el('#modelFormProvider').textContent = `${model.provider} · ${model.base || '未配置'}`;
    $el('#modelBase').value = model.base;
    $el('#modelKey').value = model.key;
    $el('#modelName').value = model.name;
    $el('#modelCtx').value = model.ctx;
    $el('#modelTemp').value = model.temp;
    $el('#tempVal').textContent = Number(model.temp).toFixed(1);
    const autoMax = !(Number(model.max) >= 512); // 低于 512 的上限无法产生完整回答，按自动处理
    $el('#modelMax').value = autoMax ? '' : model.max;
    $el('#modelMax').placeholder = autoMax ? `自动 · 约 ${autoOutputHint(model.contextWindow)} tokens` : ''; // 自动模式直接展示按窗口推算的上限
    const maxHint = $el('#modelMaxHint');
    if (maxHint) maxHint.textContent = autoMax ? '自动（按上下文窗口）' : '0 = 自动';
    $el('#modelTimeout').value = model.timeout;
    $el('#modelUse').value = model.use;
    $el('#modelEnabled').checked = model.enabled;
    applyModelLocalState(model);
    const pill = $el('#modelFormName')?.parentElement?.querySelector('.pill');
    if (pill) { pill.className = `pill ${model.status === 'ok' ? 'ok' : 'subtle'} tiny`; pill.innerHTML = `<i></i>${model.statusText}`; }
    const defaultButton = $el('#setDefaultModel');
    if (defaultButton) {
      const isDefault = model.id === state.defaultModelId;
      defaultButton.disabled = isDefault;
      defaultButton.innerHTML = `${icon('star', 'ic ic-12')}<span>${isDefault ? '当前默认' : '设为默认'}</span>`;
    }
    const last = $el('#modelLastTest');
    if (last) last.textContent = model.lastTestedAt ? `上次检测 ${relTime(model.lastTestedAt)}` : '尚未检测';
    const result = $el('#testResult');
    if (result) {
      result.className = 'test-result';
      result.innerHTML = model.lastTestedAt ? `<i></i>上次检测 ${relTime(model.lastTestedAt)}` : '<i></i>尚未测试';
    }
    const hint = $el('#modelTabHint');
    if (hint) hint.textContent = `默认问答模型 · ${models.find((item) => item.id === state.defaultModelId)?.name || '未设置'}`;
    api.request(`/v1/models/${encodeURIComponent(model.id)}/stats`).then((stats) => {
      if ($el('#modelStatCalls')) $el('#modelStatCalls').textContent = String(stats.calls || 0);
      if ($el('#modelStatLatency')) $el('#modelStatLatency').textContent = String(stats.avgLatencyMs || 0);
      if ($el('#modelStatFail')) $el('#modelStatFail').textContent = String(stats.errorRate || 0);
      modelLatencySamples.push(Number(stats.avgLatencyMs || 0));
      if (modelLatencySamples.length > 8) modelLatencySamples.shift();
      renderModelBars(modelLatencySamples);
      const gpu = stats.gpuTemp == null ? 'GPU 状态不可用' : `GPU ${stats.gpuTemp}°C`;
      if ($el('#modelGpuText')) $el('#modelGpuText').textContent = gpu;
      const gpuDot = $el('#modelLocalDotText');
      if (gpuDot) gpuDot.className = `dot ${stats.gpuTemp == null ? 'warn' : 'ok'}`;
    }).catch(() => {
      renderModelBars(modelLatencySamples);
      if ($el('#modelGpuText')) $el('#modelGpuText').textContent = '统计不可用';
    });
  };
  openAddModelModal = function () {
    openModal({
      title: '添加模型', sub: 'OpenAI 兼容接口', size: 'md',
      body: `<div class="form-modal"><div class="form-row"><label class="field"><span>显示名称</span><input type="text" id="newModelName" placeholder="例如：Qwen3-32B"></label><label class="field"><span>服务商</span><input type="text" id="newModelProvider" placeholder="本地 / OpenAI 兼容"></label></div><label class="field"><span>API 地址</span><input type="text" id="newModelBase" placeholder="http://127.0.0.1:8080/v1"></label><div class="form-row"><label class="field"><span>模型名称</span><input type="text" id="newModelModel" placeholder="qwen2.5-14b"></label><label class="field"><span>API Key</span><input type="password" id="newModelKey" placeholder="sk-..."></label></div></div>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="createModel">添加</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        root.querySelector('#createModel')?.addEventListener('click', async () => {
          const name = root.querySelector('#newModelName').value.trim();
          if (!name) { toast('请输入模型名称', 'warn'); return; }
          try {
            await api.request('/v1/models', { method: 'POST', body: { name, provider: root.querySelector('#newModelProvider').value.trim(), baseUrl: root.querySelector('#newModelBase').value.trim(), modelName: root.querySelector('#newModelModel').value.trim(), apiKey: root.querySelector('#newModelKey').value, contextWindow: 32768, temperature: 0.5, maxTokens: 2048, timeoutSeconds: 60, purpose: 'chat', enabled: true } });
            closeModal();
            toast('模型已添加');
            await loadAll();
          } catch (error) { toast(error.message || '添加模型失败', 'danger'); }
        });
      }
    });
  };
  openPersonaModal = function (id) {
    const persona = id ? personas.find((item) => String(item.id) === String(id)) : null;
    openModal({
      title: persona ? '编辑人设' : '新建人设', sub: '控制回答风格与引用策略', size: 'md',
      body: `<div class="form-modal"><div class="form-row"><label class="field"><span>名称</span><input type="text" id="personaName" value="${esc(persona?.name || '')}" placeholder="例如：严谨研究员"></label><label class="field"><span>风格标签</span><input type="text" id="personaTone" value="${esc(persona?.tone || '')}" placeholder="例如：证据优先"></label></div><label class="field"><span>简介</span><input type="text" id="personaDesc" value="${esc(persona?.description || '')}" placeholder="一句话说明"></label><label class="field"><span>系统提示词</span><textarea id="personaPrompt" placeholder="你是一个…">${esc(persona?.prompt || '')}</textarea></label><div class="form-row"><label class="field"><span>绑定模型</span><select id="personaModel">${models.map((model) => `<option value="${esc(model.id)}" ${persona?.modelId === model.id ? 'selected' : ''}>${esc(model.name)}</option>`).join('')}</select></label><label class="field"><span>引用策略</span><select id="personaCitation"><option ${persona?.citation === '强制引用' ? 'selected' : ''} value="REQUIRED">强制引用</option><option ${persona?.citation === '引用可选' ? 'selected' : ''} value="OPTIONAL">引用可选</option></select></label></div></div>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="savePersona">保存</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        root.querySelector('#savePersona')?.addEventListener('click', async () => {
          const name = root.querySelector('#personaName').value.trim();
          if (!name) { toast('请输入名称', 'warn'); return; }
          const body = {
            name,
            tone: root.querySelector('#personaTone').value.trim() || '自定义',
            citationPolicy: root.querySelector('#personaCitation').value,
            refusalPolicy: 'STRICT',
            description: root.querySelector('#personaDesc').value.trim(),
            prompt: root.querySelector('#personaPrompt').value.trim(),
            modelId: root.querySelector('#personaModel').value,
            temperature: 0.3,
            isDefault: false,
          };
          try {
            if (persona) {
              await api.request(`/v1/personas/${persona.rawId}`, { method: 'PUT', body: { ...body, version: persona.version } });
            } else {
              await api.request('/v1/personas', { method: 'POST', body });
            }
            closeModal();
            toast(persona ? '人设已保存' : '人设已创建');
            await loadAll();
          } catch (error) { toast(error.message || '保存人设失败', 'danger'); }
        });
      }
    });
  };
  openPersonaPreview = function (id) {
    const persona = personas.find((item) => String(item.id) === String(id));
    if (!persona) return;
    openModal({
      title: `试聊 · ${persona.name}`, sub: '预览人设效果，不写入会话', size: 'md',
      body: `<div class="persona-preview"><div class="persona-preview-head"><span class="persona-avatar ${persona.avatar}">${esc(persona.name.slice(0, 1))}</span><div><b>${esc(persona.name)}</b><div><span>${esc(persona.tone)}</span></div></div></div><div class="persona-chat"><div class="preview-bubble assistant">${esc(persona.desc || '按该人设回答。')}<br>试聊接口尚未开放，请在问答页选择默认人设使用。</div></div></div>`,
      footer: `<span class="muted small" style="margin-right:auto">预览不写入会话</span><button type="button" class="btn ghost" data-close>关闭</button>`,
      onMount(root) { root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal)); }
    });
  };
  openPasswordModal = function () {
    openModal({
      title: '修改密码', sub: '至少 12 位，UTF-8 不超过 72 字节', size: 'sm',
      body: `<div class="form-modal"><label class="field"><span>当前密码</span><input type="password" id="pwdCurrent"></label><label class="field"><span>新密码</span><input type="password" id="pwdNew" placeholder="至少 12 位"></label><label class="field"><span>确认新密码</span><input type="password" id="pwdConfirm"></label></div>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="savePassword">更新密码</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        root.querySelector('#savePassword')?.addEventListener('click', async () => {
          const currentPassword = root.querySelector('#pwdCurrent').value;
          const newPassword = root.querySelector('#pwdNew').value;
          const confirmPassword = root.querySelector('#pwdConfirm').value;
          if (!currentPassword || newPassword.length < 12 || newPassword !== confirmPassword) { toast('请检查密码长度与两次输入', 'warn'); return; }
          try {
            await api.request('/v1/auth/password', { method: 'POST', body: { currentPassword, newPassword, confirmPassword } });
            closeModal();
            toast('密码已更新');
          } catch (error) { toast(error.message || '修改密码失败', 'danger'); }
        });
      }
    });
  };
  async function saveSettingsToServer() {
    const general = {
      theme: state.theme,
      accent: state.accent,
      density: state.density,
      reduceMotion: String(state.motion === 'reduced'),
      language: $el('#settingLanguage')?.value === '简体中文' ? 'zh-CN' : 'zh-CN',
      startPage: $el('#settingStartPage')?.value || 'home',
    };
    const service = {
      logLevel: ($el('#settingLogLevel')?.value || 'info').toLowerCase(),
      autoRestart: String(Boolean($el('#settingAutoRestart')?.checked)),
      idleTimeout: String(Number($el('#settingIdleTimeout')?.value || 0)),
    };
    const ttlText = $el('#settingQaSessionTtl')?.value || $el('#settingJwtTtl')?.value || '1 小时';
    const jwtTtl = ttlText.includes('24') ? '86400' : ttlText.includes('8') ? '28800' : '3600';
    const auditText = $el('#settingAuditRetention')?.value || '180 天';
    const auditRetention = auditText.includes('永久') ? '0' : (auditText.replace(/[^0-9]/g, '') || '180');
    const security = {
      jwtTtl,
      auditRetention,
      requireApproval: String(Boolean($el('#settingRequireApproval')?.checked)),
      apiAccess: String(Boolean($el('#settingApiAccess')?.checked)),
    };
    const chat = {
      permission: $el('#settingQaPermission')?.value === 'write' ? 'write' : 'read',
      systemPrompt: $el('#settingQaPrompt')?.value || '',
    };
    const port = Number($el('#settingPort')?.value);
    if (Number.isInteger(port) && port >= 1 && port <= 65535 && port !== api.currentPort()) {
      await setPort(port);
    }
    try {
      state.remoteSettings = await api.request('/v1/settings', { method: 'PUT', body: { general, service, security, chat } });
      applyRemoteSettings(state.remoteSettings);
      const saveButton = $el('#saveSettingsBtn');
      if (saveButton) { saveButton.textContent = '保存更改'; saveButton.dataset.dirty = '0'; saveButton.classList.remove('is-dirty'); }
      toast('设置已保存');
    } catch (error) { toast(error.message || '保存设置失败', 'danger'); }
  }
  function applyJwtText(value) {
    const seconds = Number(value || 3600);
    const label = seconds >= 86400 ? '24 小时' : seconds >= 28800 ? '8 小时' : `${Math.max(1, Math.round(seconds / 3600))} 小时`;
    const node = $el('#svcJwt');
    if (node) node.textContent = `JWT ${label}`;
  }
  function applyRemoteSettings(settings) {
    const general = settings?.general || {};
    const service = settings?.service || {};
    const security = settings?.security || {};
    if (general.theme) applyTheme(String(general.theme), true);
    if (general.accent) applyAccent(String(general.accent), true);
    if (general.density) applyDensity(String(general.density), true);
    if (general.reduceMotion) applyMotion(String(general.reduceMotion) === 'true', true);
    const portInput = $el('#settingPort');
    if (portInput) portInput.value = String(state.service.appliedPort || api.currentPort());
    const logLevel = $el('#settingLogLevel');
    if (logLevel) logLevel.value = String(service.logLevel || 'info').toUpperCase();
    const autoRestart = $el('#settingAutoRestart');
    if (autoRestart) autoRestart.checked = String(service.autoRestart) === 'true';
    const idle = $el('#settingIdleTimeout');
    if (idle) idle.value = String(Number(service.idleTimeout || 0));
    const startPage = $el('#settingStartPage');
    if (startPage) startPage.value = String(general.startPage || 'home');
    const language = $el('#settingLanguage');
    if (language) language.value = '简体中文';
    const ttlValue = String(security.jwtTtl) === '86400' ? '24 小时' : String(security.jwtTtl) === '28800' ? '8 小时' : '1 小时';
    const ttl = $el('#settingJwtTtl');
    if (ttl) ttl.value = ttlValue;
    const qaTtl = $el('#settingQaSessionTtl');
    if (qaTtl) qaTtl.value = ttlValue;
    applyJwtText(security.jwtTtl);
    const retention = $el('#settingAuditRetention');
    if (retention) retention.value = String(security.auditRetention) === '0' ? '永久' : String(security.auditRetention) === '90' ? '90 天' : '180 天';
    const requireApproval = $el('#settingRequireApproval');
    if (requireApproval) requireApproval.checked = String(security.requireApproval) !== 'false';
    const apiAccess = $el('#settingApiAccess');
    if (apiAccess) apiAccess.checked = String(security.apiAccess) !== 'false';
    const chat = settings?.chat || {};
    const permission = String(chat.permission) === 'write' ? 'write' : 'read';
    const permissionSelect = $el('#settingQaPermission');
    if (permissionSelect) permissionSelect.value = permission;
    const prompt = $el('#settingQaPrompt');
    if (prompt) prompt.value = String(chat.systemPrompt || '');
    const promptCount = $el('#settingQaPromptCount');
    if (promptCount) promptCount.textContent = `${String(chat.systemPrompt || '').length} / 8000`;
    const permissionPill = $el('#chatPermissionPill');
    if (permissionPill) {
      permissionPill.textContent = permission === 'write' ? '可提交变更' : '只读';
      permissionPill.classList.toggle('is-write', permission === 'write');
    }
  }
  function rebind(selector, event, handler) {
    const element = document.querySelector(selector);
    if (!element) return;
    const clone = element.cloneNode(true);
    element.replaceWith(clone);
    clone.addEventListener(event, handler);
  }
  function wireStaticButtons() {
    rebind('#addToolBtn', 'click', () => openAddToolModal()); // 原型脚本在桥接覆盖前已直接绑定旧函数，必须重新挂载真实接入向导
    rebind('#toolAccessGuideBtn', 'click', () => openToolAccessGuide()); // 接入方式分类与可复制配置入口
    const bootEditor = $el('#bootRuleEditor');
    if (bootEditor) {
      bootEditor.addEventListener('input', () => {
        bootRuleDirty = bootEditor.value !== String(bootRuleCache.content || '');
        updateBootRuleMeta();
      });
    }
    $el('#bootRuleSave')?.addEventListener('click', saveBootRule);
    $el('#bootRuleReload')?.addEventListener('click', resetBootRuleDraft);
    rebind('#saveSettingsBtn', 'click', saveSettingsToServer);
    const qaTtl = document.querySelector('#settingQaSessionTtl');
    const securityTtl = document.querySelector('#settingJwtTtl');
    if (qaTtl && securityTtl) { // 两个入口共用同一个设置值
      qaTtl.addEventListener('change', () => { securityTtl.value = qaTtl.value; });
      securityTtl.addEventListener('change', () => { qaTtl.value = securityTtl.value; });
    }
    const prompt = document.querySelector('#settingQaPrompt');
    if (prompt) {
      prompt.addEventListener('input', () => {
        const count = document.querySelector('#settingQaPromptCount');
        if (count) count.textContent = `${prompt.value.length} / 8000`;
      });
    }
    rebind('#backupBtn', 'click', async () => {
      try { const result = await api.request('/v1/system/backup', { method: 'POST', body: {} }); toast(`备份完成 · ${fmtBytes(result.bytes)}`); await loadAll(); }
      catch (error) { toast(error.message || '备份失败', 'danger'); }
    });
    rebind('#rebuildBtn', 'click', openReindexModal); // 设置页与文档页共用同一索引任务入口
    rebind('#setDefaultModel', 'click', async () => {
      const model = models[state.selectedModel];
      if (!model) return;
      try { await api.request(`/v1/models/${encodeURIComponent(model.id)}/default`, { method: 'POST', body: {} }); toast(`已将 ${model.name} 设为默认`); await loadAll(); }
      catch (error) { toast(error.message || '设置默认模型失败', 'danger'); }
    });
    rebind('#testModelBtn', 'click', async () => {
      const model = models[state.selectedModel];
      if (!model) return;
      const result = $el('#testResult');
      if (result) { result.className = 'test-result'; result.innerHTML = '<i style="background:var(--text-3)"></i>正在连接…'; }
      try {
        const tested = await api.request(`/v1/models/${encodeURIComponent(model.id)}/test`, { method: 'POST', body: {} });
        if (result) { result.className = `test-result ${tested.ok ? 'ok' : 'danger'}`; result.innerHTML = `<i></i>${esc(tested.message)} · ${tested.latencyMs} ms`; }
      } catch (error) { if (result) { result.className = 'test-result danger'; result.innerHTML = `<i></i>${esc(error.message || '测试失败')}`; } }
    });
    rebind('#probeModelBtn', 'click', async () => {
      const model = models[state.selectedModel];
      const result = $el('#probeResult');
      if (result) { result.className = 'test-result'; result.innerHTML = '<i style="background:var(--text-3)"></i>正在识别…'; }
      try {
        const payload = await api.request('/v1/models/probe', {
          method: 'POST',
          body: {
            id: model?.id || '',
            baseUrl: $el('#modelBase')?.value.trim() || '',
            apiKey: (() => { const key = $el('#modelKey')?.value || ''; return key.includes('••') ? '' : key; })(),
          },
        });
        const list = payload?.models || [];
        if (result) {
          result.className = 'test-result ok';
          result.innerHTML = `<i></i>识别到 ${list.length} 个模型`;
        }
        if (!list.length) { toast('上游没有返回可用模型', 'warn'); return; }
        const use = (name) => {
          const input = $el('#modelName');
          if (input) input.value = name;
          closeModal();
          toast(`已填入 ${name}，请保存并应用`);
        };
        if (list.length === 1) { use(list[0]); return; }
        openModal({
          title: '识别上游模型', sub: `${payload.baseUrl || ''} · ${list.length} 个`, size: 'md',
          body: `<div class="source-list">${list.map((name) => `<button type="button" class="source-item" data-probe-model="${esc(name)}"><span class="source-index">${icon('cpu', 'ic ic-12')}</span><span class="source-info"><b>${esc(name)}</b><p>OpenAI 兼容模型编号</p></span><span class="source-score">使用</span></button>`).join('')}</div>`,
          footer: `<span class="spacer"></span><button type="button" class="btn ghost" data-close>关闭</button>`,
          onMount(root) {
            root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
            root.querySelectorAll('[data-probe-model]').forEach((button) => button.addEventListener('click', () => use(button.dataset.probeModel)));
          }
        });
      } catch (error) {
        if (result) { result.className = 'test-result danger'; result.innerHTML = `<i></i>${esc(error.message || '识别失败')}`; }
        toast(error.message || '识别上游模型失败', 'danger');
      }
    });
    rebind('#saveModelBtn', 'click', async () => {
      const model = models[state.selectedModel];
      if (!model) return;
      const body = {
        name: $el('#modelName').value.trim(),
        baseUrl: $el('#modelBase').value.trim(),
        modelName: $el('#modelName').value.trim(),
        contextWindow: Number(String($el('#modelCtx').value).replace('K', '')) * 1024,
        temperature: Number($el('#modelTemp').value),
        maxTokens: (() => { const raw = Math.max(0, Math.floor(Number($el('#modelMax').value) || 0)); return raw >= 512 ? raw : 0; })(), // 0 或过小值表示自动
        timeoutSeconds: Number($el('#modelTimeout').value),
        purpose: $el('#modelUse').value === '嵌入' ? 'embedding' : $el('#modelUse').value === '重排序' ? 'rerank' : 'chat',
        enabled: $el('#modelEnabled').checked,
      };
      const key = $el('#modelKey').value;
      if (key && !key.includes('••')) body.apiKey = key;
      try { await api.request(`/v1/models/${encodeURIComponent(model.id)}`, { method: 'PUT', body }); toast('模型配置已保存'); await loadAll(); }
      catch (error) { toast(error.message || '保存模型失败', 'danger'); }
    });
    rebind('#clearChats', 'click', async () => {
      if (!confirm('清空全部会话？记忆树与文档不受影响。')) return;
      try { await api.request('/v1/conversations', { method: 'DELETE' }); state.currentConv = null; toast('会话已清空', 'warn'); await loadAll(); }
      catch (error) { toast(error.message || '清空会话失败', 'danger'); }
    });
    rebind('#gitInitBtn', 'click', async () => {
      if (!confirm('在记忆树文件夹执行 git init？会创建 .git 目录，不会自动提交现有文件。')) return;
      try {
        await api.request('/v1/git/init', { method: 'POST', body: {} });
        toast('Git 仓库已初始化');
        await loadGitRemotes();
      } catch (error) { toast(error.message || '初始化 Git 仓库失败', 'danger'); }
    });
    rebind('#gitHttpsSave', 'click', async () => {
      const username = $el('#gitHttpsUser')?.value.trim() || '';
      const password = $el('#gitHttpsPassword')?.value || '';
      if (!username || !password) { toast('请填写用户名与密码或令牌', 'warn'); return; }
      try {
        await api.request('/v1/git/credentials/https', { method: 'POST', body: { remote: 'origin', username, password } });
        if ($el('#gitHttpsPassword')) $el('#gitHttpsPassword').value = '';
        const userInput = $el('#gitHttpsUser'); if (userInput) delete userInput.dataset.dirty;
        toast('凭据已交给系统 Git 凭据管理器');
        await loadGitCredentialStatus();
      } catch (error) { toast(error.message || '保存推送凭据失败', 'danger'); }
    });
    rebind('#gitHttpsClear', 'click', async () => {
      const username = $el('#gitHttpsUser')?.value.trim() || '';
      if (!confirm('清除系统 Git 凭据管理器中该远程的凭据？')) return;
      try {
        await api.request('/v1/git/credentials/https/revoke', { method: 'POST', body: { remote: 'origin', username } });
        const userInput = $el('#gitHttpsUser'); if (userInput) delete userInput.dataset.dirty;
        toast('已请求系统凭据管理器清除', 'warn');
        await loadGitCredentialStatus();
      } catch (error) { toast(error.message || '清除推送凭据失败', 'danger'); }
    });
    rebind('#gitSshGen', 'click', async () => {
      if (!confirm('生成新的 ed25519 密钥并只绑定当前记忆树仓库？')) return;
      try {
        await api.request('/v1/git/credentials/ssh', { method: 'POST', body: {} });
        toast('SSH 密钥已生成，请把公钥添加到远程仓库');
        await loadGitCredentialStatus();
      } catch (error) { toast(error.message || '生成 SSH 密钥失败', 'danger'); }
    });
    rebind('#gitSshCopy', 'click', () => {
      const value = $el('#gitSshPublic')?.value || '';
      if (!value) { toast('当前没有可复制的公钥', 'warn'); return; }
      copyText(value);
    });
    rebind('#gitSshDel', 'click', async () => {
      if (!confirm('删除本应用生成的 SSH 密钥？删除后需要重新生成。')) return;
      try {
        await api.request('/v1/git/credentials/ssh', { method: 'DELETE' });
        toast('SSH 密钥已删除', 'warn');
        await loadGitCredentialStatus();
      } catch (error) { toast(error.message || '删除 SSH 密钥失败', 'danger'); }
    });
    ['#gitRemoteName', '#gitRemoteUrl'].forEach((selector) => $el(selector)?.addEventListener('input', () => { gitRemoteFormDirty = true; }));
    $el('#gitHttpsUser')?.addEventListener('input', (event) => { event.currentTarget.dataset.dirty = '1'; });
    rebind('#gitRemoteRefresh', 'click', async () => { gitRemoteFormDirty = false; await loadGitRemotes(); });
    rebind('#gitRemoteAdd', 'click', async () => {
      const name = $el('#gitRemoteName')?.value.trim() || '';
      const url = $el('#gitRemoteUrl')?.value.trim() || '';
      if (!name || !url) { toast('请填写远程名称和地址', 'warn'); return; }
      const existing = (gitRemoteSnapshot?.remotes || []).some((remote) => remote.name === name); // 预填的已保存远程同名保存即更新，新名称仍按添加处理
      try {
        if (existing) {
          await api.request(`/v1/git/remote/${encodeURIComponent(name)}`, { method: 'PUT', body: { url } });
          toast(`已保存远程 ${name}`);
        } else {
          await api.request('/v1/git/remote', { method: 'POST', body: { name, url } });
          toast(`已添加远程 ${name}`);
        }
        gitRemoteFormDirty = false;
        await loadGitRemotes();
      } catch (error) { toast(error.message || (existing ? '保存远程失败' : '添加远程失败'), 'danger'); }
    });
    $el('#gitRemoteList')?.addEventListener('click', async (event) => {
      const test = event.target.closest('[data-git-test]');
      if (test) {
        try {
          const result = await api.request(`/v1/git/remote/${encodeURIComponent(test.dataset.gitTest)}/test`, { method: 'POST', body: {} });
          toast(result.ok ? `连接正常 · ${result.latencyMs} ms` : (result.message || '连接失败'), result.ok ? 'ok' : 'danger');
        } catch (error) { toast(error.message || '测试失败', 'danger'); }
        return;
      }
      const upstream = event.target.closest('[data-git-upstream]');
      if (upstream) {
        try {
          const result = await api.request('/v1/git/upstream', { method: 'POST', body: { remote: upstream.dataset.gitUpstream } });
          toast(`上游已设为 ${result.upstream || ''}`);
          await loadGitRemotes();
        } catch (error) { toast(error.message || '设置上游失败', 'danger'); }
        return;
      }
      const remove = event.target.closest('[data-git-delete]');
      if (remove) {
        if (!confirm(`删除远程 ${remove.dataset.gitDelete}？`)) return;
        try {
          await api.request(`/v1/git/remote/${encodeURIComponent(remove.dataset.gitDelete)}`, { method: 'DELETE' });
          toast('远程已删除', 'warn');
          await loadGitRemotes();
        } catch (error) { toast(error.message || '删除远程失败', 'danger'); }
        return;
      }
      const save = event.target.closest('[data-git-save]');
      if (save) {
        const input = save.closest('.git-remote-item')?.querySelector('[data-git-url]');
        try {
          await api.request(`/v1/git/remote/${encodeURIComponent(save.dataset.gitSave)}`, { method: 'PUT', body: { url: input?.value.trim() || '' } });
          toast('远程地址已保存');
          await loadGitRemotes();
        } catch (error) { toast(error.message || '保存远程失败', 'danger'); }
      }
    });
    document.querySelectorAll('.settings-tab[data-section="git"]').forEach((tab) => tab.addEventListener('click', () => { gitRemoteFormDirty = false; loadGitRemotes(); }));
    rebind('#createDocBtn', 'click', () => openCreateDocModal());
    rebind('#docIndexToggle', 'click', async () => {
      state.docFilter.includeIndex = !state.docFilter.includeIndex;
      $el('#docIndexToggle')?.classList.toggle('is-active', state.docFilter.includeIndex);
      await loadAll(); // 索引是否可见由后端过滤，切换后重新拉取文档列表
    });
    rebind('#createFolderBtn', 'click', openCreateFolderModal);
    rebind('#createSpaceBtn', 'click', openCreateSpaceModal);
    rebind('#reindexBtn', 'click', openReindexModal);
    rebind('#gitSyncBtn', 'click', openGitSyncModal);
    rebind('#healthRefresh', 'click', async () => {
      try {
        const payload = await api.request('/v1/system/health');
        fillHealth(payload);
        renderHealth();
        toast(`环境检查完成 · ${payload?.score || '—'}`);
      } catch (error) { toast(error.message || '环境检查失败', 'danger'); }
    });
    rebind('#approvalBatchRejectBtn', 'click', batchRejectSelected);
    rebind('#refreshApprovals', 'click', async () => {
      try {
        const [pending, stats] = await Promise.all([api.request('/v1/pending'), api.request('/v1/pending/stats')]);
        fillApprovals(pending || []);
        state.pendingStats = stats || state.pendingStats;
        renderApprovals();
        toast('审批队列已刷新');
      } catch (error) { toast(error.message || '刷新审批失败', 'danger'); }
    });
    rebind('#settingRestartBtn', 'click', async () => {
      if (!native) { toast('浏览器预览无法重启服务', 'warn'); return; }
      try { state.service.starting = true; renderService(); await api.invoke('restart_local'); await refreshService(); toast('服务已重启'); }
      catch (error) { state.service.starting = false; renderService(); toast(error.message || '重启失败', 'danger'); }
    });
    rebind('#settingLauncherAutostart', 'change', async (event) => {
      const toggle = event.target;
      if (!native) { toggle.checked = false; toast('浏览器预览无法修改开机自启', 'warn'); return; }
      const desired = toggle.checked;
      toggle.disabled = true;
      try {
        const view = await api.invoke('set_launcher_autostart', { enabled: desired });
        applyLauncherSettings(view);
        toast(view?.autostart ? '已开启启动器开机自启' : '已关闭启动器开机自启');
        if (view?.autostart) setTimeout(async () => { // 延迟复查：启动项被系统或安全软件移除时提示重新勾选并在弹窗中允许
          try {
            const latest = await api.invoke('get_launcher_settings');
            applyLauncherSettings(latest);
            if (!latest?.autostart) toast('启动项被系统或安全软件移除，请重新勾选并在弹窗中选择允许', 'warn');
          } catch (error) { /* 复查失败不覆盖当前显示 */ }
        }, 3000);
      } catch (error) {
        toggle.checked = !desired;
        toast(error.message || '修改开机自启失败', 'danger');
      } finally {
        toggle.disabled = false;
      }
    });
    rebind('#settingLauncherSilent', 'change', async (event) => {
      const toggle = event.target;
      if (!native) { toggle.checked = false; toast('浏览器预览无法修改静默启动', 'warn'); return; }
      const desired = toggle.checked;
      toggle.disabled = true;
      try {
        const view = await api.invoke('set_launcher_silent_start', { enabled: desired });
        applyLauncherSettings(view);
        toast(view?.silentStart ? '已开启静默启动' : '已关闭静默启动');
      } catch (error) {
        toggle.checked = !desired;
        toast(error.message || '修改静默启动失败', 'danger');
      } finally {
        toggle.disabled = false;
      }
    });
    rebind('#openLauncherBtn', 'click', async () => {
      if (!native) { toast('浏览器预览无法打开启动器', 'warn'); return; }
      try { await api.invoke('open_launcher'); } catch (error) { toast(error.message || '无法打开启动器', 'danger'); }
    });
    [['#openDataPath', 'data'], ['#openDbPath', 'db'], ['#openIndexPath', 'index']].forEach(([selector, target]) => {
      rebind(selector, 'click', async () => {
        if (!native) { toast('浏览器预览无法打开目录', 'warn'); return; }
        try { await api.invoke('open_path', { target }); } catch (error) { toast(error.message || '无法打开目录', 'danger'); }
      });
    });
    rebind('#latestCommitBtn', 'click', openLatestCommit);
    rebind('#chatMoreBtn', 'click', openChatMoreModal);
    rebind('#refreshSpacesBtn', 'click', async () => {
      try {
        const items = await api.request('/v1/spaces');
        spaces = (items || []).map((item) => ({ id: item.id, name: item.name }));
        syncSpaces();
        updateWorkspaceMeta();
        toast('空间列表已刷新');
      } catch (error) { toast(error.message || '刷新空间失败', 'danger'); }
    });
    rebind('#refreshDocsBtn', 'click', async (event) => {
      const button = event.currentTarget;
      if (button.disabled) return;
      button.disabled = true;
      button.classList.add('is-loading');
      try {
        await refreshDocsLive();
        toast('文档列表已刷新');
      } catch (error) {
        toast(error.message || '刷新文档失败', 'danger');
      } finally {
        button.disabled = false;
        button.classList.remove('is-loading');
      }
    });
    rebind('#refreshLogsBtn', 'click', async (event) => {
      const button = event.currentTarget;
      if (button.disabled) return;
      button.disabled = true;
      button.classList.add('is-loading');
      try {
        if (await loadLogs()) toast('日志已刷新');
      } finally {
        button.disabled = false;
        button.classList.remove('is-loading');
      }
    });
  }

  /* ---------------- 通知与提示 ---------------- */
  openNotifications = function () {
    state.notifRead = true;
    notificationsCache.forEach((item) => notificationReadKeys.add(`${item?.type || ''}|${item?.title || ''}|${item?.body || ''}|${item?.link || ''}`));
    const badge = $el('#notifBtn i');
    if (badge) badge.style.display = 'none';
    openModal({
      title: '通知', sub: `${notificationsCache.length} 条`, size: 'md',
      body: `<div class="notice-list">${notificationsCache.map((item) => `<button type="button" class="notice-item" data-notice-nav="${esc(item.link || 'home')}"><span class="notice-ico amber">${icon('bell', 'ic ic-14')}</span><span><b>${esc(item.title)}</b><small>${esc(item.body)}</small></span>${icon('chev-r', 'ic ic-12')}</button>`).join('') || '<div class="empty-mini">暂无通知</div>'}</div>`,
      footer: `<span class="spacer"></span><button type="button" class="btn ghost" data-close>关闭</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        root.querySelectorAll('[data-notice-nav]').forEach((button) => button.addEventListener('click', () => { closeModal(); navigate(button.dataset.noticeNav); }));
      }
    });
  };
  function renderPager(container, totalPages, current, attribute) {
    if (!container) return;
    if (totalPages <= 1) { container.innerHTML = ''; return; }
    const pageButton = (page, label, active) => `<button type="button" class="pager-btn ${active ? 'is-active' : ''}" data-${attribute}="${page}" ${active ? 'aria-current="page"' : ''}>${label}</button>`;
    const numbers = [];
    const start = Math.max(1, current - 2);
    const end = Math.min(totalPages, start + 4);
    for (let page = start; page <= end; page += 1) numbers.push(pageButton(page, String(page), page === current));
    container.innerHTML = `${pageButton(Math.max(1, current - 1), icon('chev-l', 'ic ic-12'), false)}${numbers.join('')}${pageButton(Math.min(totalPages, current + 1), icon('chev-r', 'ic ic-12'), false)}`;
  }
  renderDocs = function () {
    const body = $el('#docRows');
    if (!body) return;
    const filter = state.docFilter;
    const key = JSON.stringify(filter);
    if (key !== docFilterKey) { docFilterKey = key; docPage = 1; }
    let list = docs.filter((doc) => {
      if (filter.space !== 'all' && doc.spaceId !== filter.space) return false;
      if (filter.folder !== 'all') {
        const parsed = parseFolderKey(filter.folder); // 目录筛选同时匹配空间与目录路径；空路径映射到根目录文档
        if (!parsed || doc.spaceId !== parsed.spaceId || doc.folder !== parsed.folder) return false;
      }
      if (filter.status !== 'all' && doc.status !== filter.status) return false;
      if (filter.fav && !doc.fav) return false;
      if (filter.q) {
        const query = filter.q.toLowerCase();
        if (!`${doc.title} ${doc.path} ${doc.tags.join(' ')}`.toLowerCase().includes(query)) return false;
      }
      return true;
    });
    if (filter.sort === 'name') list = list.slice().sort((a, b) => a.title.localeCompare(b.title, 'zh'));
    if (filter.sort === 'size') list = list.slice().sort((a, b) => Number(b.sizeBytes || 0) - Number(a.sizeBytes || 0));
    const totalPages = Math.max(1, Math.ceil(list.length / DOC_PAGE_SIZE));
    docPage = Math.min(Math.max(1, docPage), totalPages);
    const pageItems = list.slice((docPage - 1) * DOC_PAGE_SIZE, docPage * DOC_PAGE_SIZE);
    let folderRows = '';
    const plainFolderView = filter.folder !== 'all' && filter.status === 'all' && !filter.fav && !filter.q; // 搜索/筛选时不混入目录，纯目录浏览像文件管理器一样先列子文件夹
    if (plainFolderView) {
      const parsed = parseFolderKey(filter.folder);
      if (parsed) {
        const prefix = parsed.path ? `${parsed.path}/` : '';
        const children = folderChoicesFor(parsed.spaceId).filter((path) => path.startsWith(prefix) && path.length > prefix.length && !path.slice(prefix.length).includes('/'));
        folderRows = children.map((path) => {
          const name = path.slice(path.lastIndexOf('/') + 1);
          const count = docs.filter((doc) => doc.spaceId === parsed.spaceId && doc.folder === path).length;
          const location = [spaceName(parsed.spaceId), ...path.split('/')].join(' / ');
          return `<tr class="doc-folder-row" data-doc-folder="${esc(`${parsed.spaceId}::${path}`)}" title="进入文件夹 ${esc(name)}">
            <td><div class="doc-name-row"><span class="doc-ico doc-folder-ico">${icon('folder', 'ic ic-12')}</span><span class="doc-name-text"><b>${esc(name)}</b><span>文件夹 · 点击进入</span></span></div></td>
            <td><span class="doc-path">${esc(location)}</span></td>
            <td><span class="muted">—</span></td>
            <td><span class="muted">—</span></td>
            <td><span class="pill tiny subtle"><i></i>目录</span></td>
            <td class="num" style="font-size:10px;color:var(--text-3)">${count ? `${count} 篇` : '—'}</td>
          </tr>`;
        }).join('');
      }
    }
    const docRows = pageItems.length ? pageItems.map((doc) => `<tr data-doc="${doc.id}">
      <td><div class="doc-name-row">
        <button type="button" class="doc-fav ${doc.fav ? 'is-on' : ''}" data-fav-doc="${doc.id}" title="${doc.fav ? '取消收藏' : '收藏'}">${icon('star', 'ic ic-12')}</button>
        <span class="doc-ico">${icon('file')}</span>
        <span class="doc-name-text"><b>${esc(doc.title)}</b><span>${esc(doc.tags.join(' · ') || '无标签')}</span></span>
      </div></td>
      <td><span class="doc-path">${esc(doc.path)}</span></td>
      <td><div class="tag-list">${doc.tags.map((tag) => `<span class="tag">${esc(tag)}</span>`).join('')}</div></td>
      <td><span style="font-size:10px;color:var(--text-3)">${esc(doc.updated)}</span></td>
      <td><span class="pill tiny ${doc.status === '已索引' ? 'ok' : 'warn'}"><i></i>${esc(doc.status)}</span></td>
      <td class="num" style="font-size:10px;color:var(--text-3)">${esc(doc.size)}</td>
    </tr>`).join('') : '';
    body.innerHTML = folderRows + (docRows || `<tr><td colspan="6"><div class="empty-mini">${plainFolderView ? '当前文件夹下没有文档' : '没有匹配的文档'}</div></td></tr>`);
    const count = $el('#docCount');
    if (count) count.textContent = `${list.length} 篇文档 · ${list.reduce((sum, doc) => sum + Number(doc.chunkCount || 0), 0)} 个检索块`;
    const favCount = $el('#docFavCount');
    if (favCount) favCount.textContent = String(docs.filter((doc) => doc.fav).length);
    const favButton = $el('#docFavBtn');
    if (favButton) favButton.classList.toggle('is-active', Boolean(filter.fav));
    const indexButton = $el('#docIndexToggle');
    if (indexButton) indexButton.classList.toggle('is-active', Boolean(filter.includeIndex));
    renderPager($el('#docPager'), totalPages, docPage, 'doc-page');
    syncSpaces();
  };
  newChat = function () {
    if (abortController) abortController.abort();
    abortController = null;
    state.chatGenerating = false;
    state.currentConv = null;
    renderConversations();
    renderChat();
    syncComposerState();
    setTimeout(() => $el('#chatInput')?.focus(), 80);
  };

  function injectStyles() {
    const style = document.createElement('style');
    style.textContent = `
      .check input:indeterminate + i { background: var(--accent); border-color: var(--accent); }
      .check input:indeterminate + i::after { content: ""; position: absolute; left: 3px; right: 3px; top: 50%; height: 1.5px; background: #fff; transform: translateY(-50%); }
      .doc-fav:focus-visible { opacity: 1; outline: 2px solid var(--accent); outline-offset: 2px; }
      .doc-name-row:focus-within .doc-fav { opacity: 1; }
      .stream-caret { display:inline-block; width:6px; height:12px; margin-left:2px; background:var(--accent); animation: caret 1s steps(2) infinite; vertical-align: -2px; }
      @keyframes caret { 50% { opacity: 0; } }
      .answer-cites .cite { margin-left: 2px; }
      .answer-error { font-size:10px; color:var(--danger); margin-top:8px; line-height:1.6; }
      .thinking { margin:2px 0 10px; border-left:2px solid var(--border-2, #e3e6ee); padding:2px 0 2px 10px; }
      .thinking summary { cursor:pointer; font-size:10px; color:var(--text-3); user-select:none; }
      .thinking-body { margin-top:6px; font-size:11px; line-height:1.7; color:var(--text-3); white-space:pre-wrap; }
      .no-cite { font-size:10px; color:var(--warn, #b7791f); margin-top:8px; }
      .general-note { font-size:10px; color:var(--text-3); margin-top:8px; }
      .truncate-note { font-size:10px; color:var(--warn, #b7791f); margin-top:8px; }
      .ws-switch.is-brand { cursor:default; }
      .reindex-task-list { display:flex; flex-direction:column; gap:8px; max-height:260px; overflow:auto; }
      .reindex-task { display:flex; align-items:center; gap:10px; padding:8px 10px; border:1px solid var(--border, #e8ebf2); border-radius:10px; }
      .reindex-task-main { flex:1; display:flex; flex-direction:column; gap:2px; min-width:0; }
      .reindex-task-main small { color:var(--text-3); font-size:10px; }
      .reindex-task-state { display:flex; flex-direction:column; align-items:flex-end; gap:3px; max-width:40%; }
      .reindex-task-state small { font-size:10px; }
      .reindex-task-actions { min-width:40px; text-align:right; }
      .tree-block { padding-bottom:10px; }
      .tree-group { margin-top:6px; }
      .tree-space { padding:8px 10px 3px; font-size:10px; letter-spacing:.04em; color:var(--text-4); }
      .tree-row { display:flex; align-items:center; gap:1px; padding-left:calc(4px + var(--tree-depth, 0) * 13px); border-radius:6px; }
      .tree-row:hover { background:var(--surface-2, rgba(15,23,42,.05)); }
      .tree-row.is-active { background:var(--accent-soft, rgba(77,107,254,.1)); }
      .tree-arrow { width:15px; height:22px; flex:0 0 auto; display:flex; align-items:center; justify-content:center; border:0; background:transparent; color:var(--text-4); font-size:9px; cursor:pointer; padding:0; }
      .tree-arrow.is-leaf { cursor:default; }
      .tree-row .tree-item { flex:1 1 auto; min-width:0; display:flex; align-items:center; gap:6px; padding:3px 4px; border:0; background:transparent; color:var(--text-2); font-size:11px; text-align:left; border-radius:4px; cursor:pointer; }
      .tree-row .tree-item span { overflow:hidden; text-overflow:ellipsis; white-space:nowrap; }
      .tree-row .tree-item em { margin-left:auto; font-style:normal; font-size:10px; color:var(--text-4); }
      .tree-row .tree-item svg { flex:0 0 auto; }
      .tree-del { width:20px; height:20px; flex:0 0 auto; display:none; align-items:center; justify-content:center; border:0; background:transparent; color:var(--text-4); border-radius:4px; cursor:pointer; padding:0; }
      .tree-row:hover .tree-del { display:flex; }
      .tree-del:hover { color:var(--danger, #d64545); background:rgba(214,69,69,.12); }
      .tree-empty { padding:10px 12px; font-size:11px; color:var(--text-4); }
      .test-result.danger { color: var(--danger); }
      .ctx-menu { position:fixed; z-index:10000; min-width:170px; padding:4px; background:var(--panel,#fff); border:1px solid var(--border-2,#e3e6ee); border-radius:10px; box-shadow:0 16px 40px rgba(12,18,32,.18); }
      .ctx-item { display:block; width:100%; padding:8px 12px; border:0; background:transparent; text-align:left; font-size:12px; color:var(--text-1,#1a1f2b); border-radius:6px; cursor:pointer; }
      .ctx-item:hover { background:var(--hover,#f2f4f9); }
      .ctx-item.danger { color:var(--danger,#d64545); }
      .modal-root { top:42px; } /* 弹窗遮罩从标题栏下方开始，主窗口标题栏始终可拖动 */
      .login-layer { top:42px; } /* 启动/登录遮罩同样不盖住标题栏 */
      .status-dot.conflict { color:var(--danger,#d64545); } .status-dot.conflict i { background:var(--danger,#d64545); }
      .status-dot.error { color:var(--text-3); } .status-dot.error i { background:var(--text-3); }
      .meta-fold { border:1px solid var(--border-2,#e3e6ee); border-radius:8px; padding:8px 10px; margin-bottom:10px; }
      .meta-fold summary { cursor:pointer; font-size:12px; color:var(--text-2); user-select:none; }
      .meta-fold[open] summary { margin-bottom:2px; }
      .git-remote-list { display:flex; flex-direction:column; gap:10px; }
      .git-remote-item { border:1px solid var(--border-2,#e3e6ee); border-radius:10px; padding:10px 12px; }
      .git-remote-head { display:flex; align-items:center; gap:8px; }
      .git-remote-edit { display:flex; gap:8px; margin-top:8px; }
      .git-remote-edit input { flex:1; min-width:0; }
      .drop-zone.is-dragover { border-color:var(--accent); background:var(--accent-soft, rgba(77,107,254,.08)); }
      .import-file { display:block; }
      .import-file-head { display:flex; align-items:center; gap:8px; }
      .import-meta { display:grid; grid-template-columns:1fr 1fr 1fr; gap:6px; margin-top:6px; }
      #loginLayer .login-hint { color: var(--text-3); }
      input::-webkit-contacts-auto-fill-button,
      input::-webkit-credentials-auto-fill-button { visibility: hidden; display: none !important; pointer-events: none; }
    `;
    document.head.appendChild(style);
    disableAutofill();
  }

  function disableAutofill() { // 关闭 WebView2 表单历史自动填充，避免输入框弹出旧值
    const apply = (element) => {
      if (!(element instanceof HTMLInputElement)) return; // 只处理输入框
      const type = element.type;
      if (type === 'checkbox' || type === 'radio' || type === 'range' || type === 'file') return; // 非文本控件不需要
      element.setAttribute('autocomplete', type === 'password' ? 'new-password' : 'off'); // 密码用 new-password 更可靠地阻止历史
      element.setAttribute('autocorrect', 'off');
      element.setAttribute('autocapitalize', 'off');
      element.setAttribute('spellcheck', 'false');
    };
    document.addEventListener('focusin', (event) => apply(event.target), true); // 覆盖动态创建的弹窗输入框
    document.addEventListener('DOMContentLoaded', () => {
      document.querySelectorAll('input').forEach(apply); // 首屏已有输入框
    });
    if (document.readyState !== 'loading') document.querySelectorAll('input').forEach(apply); // 脚本晚于 DOM 时立即生效
  }

  function applySystemStatus(extra) {
    if (!extra) return;
    const service = state.service;
    service.pid = extra.pid || service.pid;
    service.uptimeMs = extra.uptimeMs || 0;
    service.startedAt = Date.now() - Number(extra.uptimeMs || 0);
    service.memory = extra.memoryUsedMb != null ? extra.memoryUsedMb + ' MB' : service.memory;
    service.latency = extra.latencyMs != null ? extra.latencyMs + ' ms' : service.latency;
    service.rpm = extra.requestsPerMinute != null ? extra.requestsPerMinute : service.rpm;
    if (extra.port) { service.appliedPort = Number(extra.port); service.port = Number(extra.port); }
    service.running = true;
    renderService();
  }
  function refreshStaticStats() {
    const chunks = Number(state.kpi?.chunks || 0);
    const docsCount = Number(state.kpi?.docs || 0);
    ['#sideIndex', '#sbIndex', '#sbChunks'].forEach((selector) => {
      const node = $el(selector);
      if (node) node.textContent = chunks.toLocaleString('en-US');
    });
    updateDonutHeader(); // 同步当前占比维度与检索块总数说明
    const commitButton = $el('#latestCommitBtn');
    if (commitButton) {
      const code = commitButton.querySelector('code');
      const span = commitButton.querySelector('span');
      if (code) code.textContent = overview.latestCommit?.shortHash || '—';
      if (span) span.textContent = overview.latestCommit?.at ? relTime(overview.latestCommit.at) : '尚无提交';
    }
    const chips = $all('#portChips button');
    if (chips.length >= 2) {
      const current = Number(state.service.appliedPort || state.service.port || 1008);
      const alternative = current === 1008 ? 1009 : 1008;
      [current, alternative].forEach((port, index) => {
        chips[index].textContent = String(port);
        chips[index].dataset.port = String(port);
        chips[index].classList.toggle('is-active', port === current);
      });
    }
    const strip = $el('#accountStrip');
    if (strip && state.account) {
      strip.innerHTML = `<span class="avatar">${esc(state.account.username.slice(0, 1))}</span><span class="acct-info"><b>${esc(state.account.username)}</b><small>管理员 · ${esc(state.account.username)}</small></span><span class="pill ok tiny"><i></i>已登录</span><span class="spacer"></span>${icon('chev-r', 'ic ic-12')}`;
    }
    renderSyncStatus();
    updateWorkspaceMeta();
  }
  const baseRenderDonut = renderDonut;
  renderDonut = function () {
    baseRenderDonut();
    const chart = $el('#donutChart');
    if (!chart) return;
    const total = donutData.reduce((sum, item) => sum + Number(item.value || 0), 0);
    const value = chart.querySelector('.donut-value');
    const label = chart.querySelector('.donut-label');
    if (value) value.textContent = total.toLocaleString('en-US');
    if (label) label.textContent = '检索块';
    updateDonutHeader();
  };
  const baseRenderAll = renderAll;
  renderAll = function () {
    baseRenderAll();
    renderToolbox();
    refreshStaticStats();
    updateBadges();
  };
  updateLiveStats = function () { /* 真实运行态由 system/status 定时刷新 */ };
  const baseSyncComposerState = syncComposerState;
  syncComposerState = function () {
    baseSyncComposerState();
    if (state.chatGenerating) return;
    const model = models.find((item) => item.id === state.defaultModelId) || models[0];
    const token = $el('#composerToken');
    if (token) token.textContent = model ? `本地 · ${model.ctx}` : '本地 · 未配置';
  };

  /* 修复 D-02：端点只显示已生效端口，待应用端口单独提示 */
  function updateSideMeter() { // 左下网关活动条随请求吞吐与索引规模变化
    const meter = $el('#sideMeter');
    if (!meter) return;
    const service = state.service || {};
    const rpm = Number(service.rpm || 0);
    const chunks = Number(state.kpi?.chunks || 0);
    let percent = 8; // 服务停止时保持低水位
    if (service.running) {
      if (rpm > 0) percent = Math.min(100, 35 + Math.round(Math.min(rpm, 30) / 30 * 65)); // 有请求时随实际吞吐抬升
      else percent = Math.min(45, Math.max(16, Math.round(Math.log10(chunks + 1) * 12))); // 空闲时体现已建索引规模
    }
    meter.style.width = `${percent}%`;
  }

  const baseRenderService = renderService;
  renderService = function () {
    baseRenderService();
    const service = state.service;
    const endpoint = $el('#svcEndpoint');
    if (endpoint) endpoint.textContent = `http://127.0.0.1:${service.appliedPort || service.port}`;
    const hint = $el('#svcStateHint');
    if (hint && service.pending) hint.textContent = `当前 ${service.appliedPort} · 待应用 ${service.port}`;
    const copy = document.querySelector('[data-copy^="http://127.0.0.1"]');
    if (copy) copy.dataset.copy = `http://127.0.0.1:${service.appliedPort || service.port}`;
    const loginPort = $el('#loginFootPort');
    if (loginPort) loginPort.textContent = `127.0.0.1:${service.appliedPort || service.port || '—'}`;
    const gateway = $el('#gatewayDot');
    if (gateway) gateway.className = `dot ${service.running ? 'ok' : 'warn'}`;
    const now = Date.now();
    if (service.running && now - lastRpmSampleAt > 5000) {
      lastRpmSampleAt = now;
      rpmSamples.push(Number(service.rpm || 0));
      if (rpmSamples.length > 14) rpmSamples.shift();
    }
    const spark = $el('#svcSpark');
    if (spark) {
      if (rpmSamples.length >= 2) sparkline(spark, rpmSamples, 'var(--accent)', 'svc');
      else spark.innerHTML = '<div class="empty-mini">采样中…</div>';
    }
    updateSideMeter(); // 每次服务状态刷新都推动左下活动条
  };
  openBootLog = function () {
    api.request('/v1/system/logs?lines=40').then((payload) => {
      const lines = (payload.lines || []).map((line) => `<div>${esc(line.message)}</div>`).join('');
      openModal({
        title: '启动日志', sub: payload.source || 'runtime/logs', size: 'lg',
        body: `<div class="boot-log">${lines || '<div>暂无日志</div>'}</div>`,
        footer: `<button type="button" class="btn ghost" data-close>关闭</button><button type="button" class="btn primary" id="openLogDir">${icon('external', 'ic ic-14')}打开日志目录</button>`,
        onMount(root) {
          root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
          root.querySelector('#openLogDir')?.addEventListener('click', async () => {
            try { if (native) await api.invoke('open_path', { target: 'logs' }); else toast('浏览器预览无法打开目录', 'warn'); }
            catch (error) { toast(error.message || '无法打开目录', 'danger'); }
          });
        }
      });
    }).catch((error) => toast(error.message || '读取日志失败', 'danger'));
  };

  function wireExtraDelegates() {
    const toolsGrid = $el('#toolsGrid');
    if (toolsGrid) {
      const freshToolsGrid = toolsGrid.cloneNode(false); // 丢弃原型脚本的演示式乐观更新，工具卡片交互统一交给桥接层
      toolsGrid.replaceWith(freshToolsGrid);
      freshToolsGrid.addEventListener('change', async (event) => {
        const toggle = event.target.closest('[data-tool-toggle]');
        if (!toggle) return;
        const tool = tools.find((item) => item.id === toggle.dataset.toolToggle);
        if (!tool) return;
        const next = toggle.checked ? 'connected' : 'paused';
        toggle.disabled = true; // 请求完成前避免重复切换
        try {
          await api.request(`/v1/tools/${encodeURIComponent(tool.id)}`, { method: 'PATCH', body: { status: next } });
          toast(`${tool.name} 已${next === 'connected' ? '启用' : '暂停'}`, next === 'connected' ? 'ok' : 'warn');
          await loadAll();
        } catch (error) {
          toggle.checked = tool.status === 'connected'; // 失败时勾选回到上次读到的真实状态
          toast(error.message || '更新工具状态失败', 'danger');
        } finally { toggle.disabled = false; }
      });
      freshToolsGrid.addEventListener('click', (event) => {
        const test = event.target.closest('[data-tool-test]');
        if (test) { testToolConnection(test.dataset.toolTest, test); return; }
        const config = event.target.closest('[data-tool-config]');
        if (config) { openToolConfig(config.dataset.toolConfig); return; }
        const clients = event.target.closest('[data-tool-clients]');
        if (clients) { showToolClientConfig(tools.find((item) => item.id === clients.dataset.toolClients)); return; }
        const rotate = event.target.closest('[data-tool-rotate]');
        if (rotate) { rotateToolToken(rotate.dataset.toolRotate); return; }
        const remove = event.target.closest('[data-tool-delete]');
        if (remove) deleteTool(remove.dataset.toolDelete);
      });
    }
    const chatScroll = $el('#chatScroll');
    if (chatScroll) {
      chatScroll.addEventListener('click', (event) => {
        if (event.target.closest('[data-cite-num]')) openSourcesModal('citations');
      });
    }
    const spaceList = $el('#spaceList');
    if (spaceList) {
      spaceList.addEventListener('click', (event) => {
        const button = event.target.closest('[data-space]');
        if (!button) return;
        const id = button.dataset.space;
        state.space = id && id !== 'all' ? id : null; // 问答检索跟随文档页选择的真实空间
        state.docFilter.space = id || 'all'; // 文档列表同步切换空间
        if (state.docFilter.folder !== 'all') { // 切换空间后旧目录筛选不再适用
          const [spaceId] = String(state.docFilter.folder).split('::');
          if (id === 'all' || spaceId !== id) state.docFilter.folder = 'all';
        }
        docPage = 1;
        renderDocs();
      });
    }
    const docTree = $el('.tree-block');
    if (docTree) {
      docTree.addEventListener('click', (event) => {
        const toggle = event.target.closest('[data-tree-toggle]'); // 折叠或展开目录
        if (toggle && toggle.dataset.treeToggle) {
          const key = toggle.dataset.treeToggle;
          if (!treeOpen) treeOpen = new Set();
          if (treeOpen.has(key)) treeOpen.delete(key); else treeOpen.add(key);
          syncSpaces();
          return;
        }
        const remove = event.target.closest('[data-tree-del]'); // 删除空目录
        if (remove && remove.dataset.treeDel) {
          confirmDeleteFolder(remove.dataset.treeDel);
          return;
        }
        const button = event.target.closest('[data-folder]');
        if (!button) return;
        selectDocFolder(button.dataset.folder || 'all'); // 根目录与普通目录统一走目录选择，保留根目录中的文档
      });
    }
    const docRows = $el('#docRows');
    if (docRows) {
      docRows.addEventListener('click', (event) => {
        const folder = event.target.closest('[data-doc-folder]');
        if (folder) selectDocFolder(folder.dataset.docFolder); // 右侧目录项点击后进入对应文件夹
      });
    }
    const docPager = $el('#docPager');
    if (docPager) {
      docPager.addEventListener('click', (event) => {
        const button = event.target.closest('[data-doc-page]');
        if (!button) return;
        docPage = Number(button.dataset.docPage);
        renderDocs();
      });
    }
    const logPager = $el('#logPager');
    if (logPager) {
      logPager.addEventListener('click', (event) => {
        const button = event.target.closest('[data-log-page]');
        if (!button) return;
        logPage = Number(button.dataset.logPage);
        loadLogs();
      });
    }
    const logSearch = $el('#logSearch');
    if (logSearch) {
      logSearch.addEventListener('input', () => {
        clearTimeout(logSearchTimer);
        logSearchTimer = setTimeout(loadLogs, 250);
      });
    }
    ['#logActor', '#logType'].forEach((selector) => {
      $el(selector)?.addEventListener('change', loadLogs);
    });
    const logRange = $el('#logRange');
    if (logRange) {
      logRange.addEventListener('click', (event) => {
        const button = event.target.closest('button');
        if (!button) return;
        state.logFilter.range = button.dataset.range;
        logPage = 1;
        loadLogs();
      });
    }
    const settingsPanel = document.querySelector('.settings-panel');
    if (settingsPanel) {
      const markDirty = () => {
        const save = $el('#saveSettingsBtn');
        if (!save) return;
        save.dataset.dirty = '1';
        save.textContent = '保存更改 · 未保存';
        save.classList.add('is-dirty');
      };
      settingsPanel.addEventListener('input', markDirty);
      settingsPanel.addEventListener('change', markDirty);
      settingsPanel.addEventListener('click', (event) => {
        if (event.target.closest('.theme-option, .accent-option, .seg button, .switch')) markDirty();
      });
    }
  }

  /* ---------------- 真实数据补充：日志分页、工具轮换、账户、空间、会话操作 ---------------- */
  function logRangeFrom() {
    const range = state.logFilter.range;
    if (range === 'today') { const start = new Date(); start.setHours(0, 0, 0, 0); return start.toISOString(); }
    return new Date(Date.now() - Number(range || 7) * 86400000).toISOString();
  }
  async function loadLogs(options = {}) {
    const silent = options?.silent === true; // 事件监听会把 Event 传入，此时按用户操作处理
    const filter = state.logFilter;
    const key = JSON.stringify(filter);
    if (key !== logFilterKey) { logFilterKey = key; logPage = 1; }
    const params = new URLSearchParams({ page: String(logPage), size: String(LOG_PAGE_SIZE) });
    if (filter.actor !== 'all') params.set('actor', ({ 人工: 'HUMAN', AI: 'AI', 系统: 'SYSTEM' })[filter.actor] || filter.actor);
    if (filter.type !== 'all') params.set('type', ({ 写入: 'WRITE', 审批: 'APPROVE', 索引: 'INDEX', 配置: 'CONFIG', 工具: 'TOOL', 安全: 'SECURITY' })[filter.type] || filter.type);
    if (filter.q) params.set('q', filter.q);
    params.set('from', logRangeFrom());
    try {
      const [payload, stats] = await Promise.all([
        api.request(`/v1/changes?${params.toString()}`),
        api.request(`/v1/changes/stats?from=${encodeURIComponent(logRangeFrom())}`),
      ]);
      const signature = JSON.stringify([key, logPage, payload || {}, stats || null]);
      if (silent && signature === logsRefreshSignature) return true; // 无变化不重绘表格
      logsRefreshSignature = signature;
      fillLogs(payload || { items: [], total: 0 });
      changeStatsCache = stats || changeStatsCache;
      renderLogs();
      return true;
    } catch (error) { if (!silent) toast(error.message || '加载日志失败', 'danger'); return false; }
  }
  renderLogs = function () {
    const tbody = $el('#logRows');
    if (!tbody) return;
    let lastDay = '';
    tbody.innerHTML = logs.length ? logs.map((log) => {
      const created = Date.parse(log.createdAt);
      const day = Number.isFinite(created) ? new Date(created).toLocaleDateString('zh-CN') : '';
      let group = '';
      if (day && day !== lastDay) { lastDay = day; group = `<tr class="log-day-row"><td colspan="7"><span>${esc(day)}</span><i></i></td></tr>`; }
      return `${group}<tr data-log="${log.id}">
        <td><span class="log-time">${esc(log.time)}</span></td>
        <td><span class="log-actor"><span class="actor-mark ${log.actorType}">${log.actorType === 'ai' ? 'AI' : log.actorType === 'human' ? '人' : 'S'}</span>${esc(log.actor)}</span></td>
        <td><span class="log-action">${esc(log.action)}</span></td>
        <td><span class="log-target">${esc(log.target)}</span></td>
        <td><span class="result-pill ${log.result === 'success' ? 'success' : log.result === 'fail' ? 'fail' : 'pending'}">${log.result === 'success' ? '成功' : log.result === 'fail' ? '失败' : '待处理'}</span></td>
        <td>${log.commit !== '—' ? `<span class="commit-pill">${esc(log.commit)}</span>` : '<span class="muted" style="font-size:9px">—</span>'}</td>
        <td><span class="row-go">${icon('chev-r', 'ic ic-12')}</span></td>
      </tr>`;
    }).join('') : `<tr><td colspan="7"><div class="empty-mini">没有匹配的记录</div></td></tr>`;
    const totalPages = Math.max(1, Math.ceil(logTotal / LOG_PAGE_SIZE));
    renderPager($el('#logPager'), totalPages, logPage, 'log-page');
    const rangeLabel = state.logFilter.range === 'today' ? '今天' : state.logFilter.range === '7' ? '近 7 天' : '近 30 天';
    const count = $el('#logCount'); if (count) count.textContent = `${rangeLabel} · ${logTotal} 条记录`;
    const summary = changeStatsCache || {};
    const set = (selector, value) => { const node = $el(selector); if (node) node.textContent = String(value || 0); };
    set('#logSumTotal', summary.total != null ? summary.total : logTotal);
    set('#logSumAi', summary.ai);
    set('#logSumAuto', summary.system);
    set('#logSumHuman', summary.human);
    set('#logSumFail', summary.fail);
  };

  function updateWorkspaceMeta() {
    const active = spaces.find((item) => item.id === state.docFilter.space) || spaces[0] || null;
    const name = active ? active.name : '本地空间';
    const nameNode = $el('#wsName'); if (nameNode) nameNode.textContent = name;
    const meta = $el('#wsMeta'); if (meta) meta.textContent = active ? `${active.id} · 本地` : '本地';
    const avatar = $el('#wsAvatar'); if (avatar) avatar.textContent = name.slice(0, 1);
  }
  function openWorkspaceModal() {
    const rows = spaces.map((space) => {
      const docsCount = docs.filter((doc) => doc.spaceId === space.id).length;
      return `<button type="button" class="space-pick ${state.docFilter.space === space.id ? 'is-active' : ''}" data-workspace="${esc(space.id)}"><span class="space-mark blue">${esc(space.name.slice(0, 1))}</span><span><b>${esc(space.name)}</b><small>${space.id} · ${docsCount} 篇文档</small></span>${state.docFilter.space === space.id ? icon('check', 'ic ic-14') : ''}</button>`;
    }).join('');
    openModal({
      title: '切换空间', sub: '来自 /v1/spaces 的真实空间', size: 'sm',
      body: `<div class="space-picker">${rows || '<div class="empty-mini">尚未配置空间</div>'}</div>`,
      footer: `<span class="spacer"></span><button type="button" class="btn ghost" data-close>关闭</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        root.querySelectorAll('[data-workspace]').forEach((button) => button.addEventListener('click', () => {
          state.docFilter.space = button.dataset.workspace;
          state.docFilter.folder = 'all';
          docPage = 1;
          closeModal();
          updateWorkspaceMeta();
          navigate('docs');
          renderDocs();
        }));
      }
    });
  }

  function openChatMoreModal() {
    const conv = conversations.find((item) => item.id === state.currentConv);
    if (!conv) { toast('请先选择会话', 'warn'); return; }
    openModal({
      title: '会话操作', sub: conv.title || '当前会话', size: 'sm',
      body: `<div class="menu-list-modal">
        <button type="button" class="menu-row" data-chat-rename>${icon('edit', 'ic ic-14')}重命名会话</button>
        <button type="button" class="menu-row" data-chat-export>${icon('download', 'ic ic-14')}导出为 Markdown</button>
        <button type="button" class="menu-row danger-text" data-chat-delete>${icon('trash', 'ic ic-14')}删除会话</button>
      </div>`,
      footer: `<span class="spacer"></span><button type="button" class="btn ghost" data-close>关闭</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        root.querySelector('[data-chat-rename]')?.addEventListener('click', () => {
          closeModal();
          openModal({
            title: '重命名会话', sub: conv.title || '', size: 'sm',
            body: `<label class="field"><span>标题</span><input type="text" id="renameTitle" value="${esc(conv.title || '')}"></label>`,
            footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="renameConfirm">保存</button>`,
            onMount(inner) {
              inner.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
              inner.querySelector('#renameConfirm')?.addEventListener('click', async () => {
                const title = inner.querySelector('#renameTitle').value.trim();
                if (!title) { toast('标题不能为空', 'warn'); return; }
                try {
                  await api.request(`/v1/conversations/${encodeURIComponent(conv.id)}`, { method: 'PATCH', body: { title } });
                  conv.title = title; closeModal(); renderConversations(); renderChat(); toast('会话已重命名');
                } catch (error) { toast(error.message || '重命名失败', 'danger'); }
              });
            }
          });
        });
        root.querySelector('[data-chat-export]')?.addEventListener('click', () => {
          const lines = [`# ${conv.title || '会话'}`, ''];
          (conv.messages || []).forEach((message) => {
            lines.push(message.role === 'user' ? `**我**：${message.text || ''}` : `**Aice**：${message.plain || ''}`);
            lines.push('');
          });
          const blob = new Blob([lines.join('\n')], { type: 'text/markdown;charset=utf-8' });
          const link = document.createElement('a');
          link.href = URL.createObjectURL(blob);
          link.download = `aice-${conv.id}.md`;
          document.body.appendChild(link); link.click(); link.remove();
          closeModal(); toast('会话已导出');
        });
        root.querySelector('[data-chat-delete]')?.addEventListener('click', async () => {
          if (!confirm('删除当前会话？记忆树与文档不受影响。')) return;
          try {
            await api.request(`/v1/conversations/${encodeURIComponent(conv.id)}`, { method: 'DELETE' });
            closeModal(); state.currentConv = null; toast('会话已删除', 'warn');
            const items = await api.request('/v1/conversations');
            fillConversations(items || []); renderConversations(); renderChat();
          } catch (error) { toast(error.message || '删除会话失败', 'danger'); }
        });
      }
    });
  }

  openAccountModal = async function () {
    try {
      const [me, settings] = await Promise.all([api.request('/v1/auth/me'), api.request('/v1/settings')]);
      const security = settings?.security || {};
      const ttl = Number(security.jwtTtl || 3600);
      const ttlText = ttl >= 86400 ? '24 小时' : ttl >= 28800 ? '8 小时' : `${Math.max(1, Math.round(ttl / 3600))} 小时`;
      openModal({
        title: '账户', sub: '本机管理员账户', size: 'sm',
        body: `<div style="display:flex;align-items:center;gap:12px;padding:2px 0 16px;border-bottom:1px solid var(--line-soft)">
          <span class="avatar" style="width:44px;height:44px;border-radius:11px;font-size:16px">${esc((me?.username || 'A').slice(0, 1))}</span>
          <div style="display:flex;flex-direction:column;gap:2px"><b style="font-size:14px">${esc(me?.username || '—')}</b><span style="font-size:10px;color:var(--text-3)">${esc(me?.role || '管理员')}</span><span class="pill ok tiny" style="width:max-content;margin-top:3px"><i></i>已登录</span></div>
        </div>
        <div class="modal-section-title">会话</div>
        <div style="display:flex;flex-direction:column;gap:4px;font-size:10.5px;color:var(--text-2)">
          <div style="display:flex;justify-content:space-between"><span>创建时间</span><b style="font-weight:500">${esc(relTime(me?.createdAt))}</b></div>
          <div style="display:flex;justify-content:space-between"><span>会话有效期</span><b style="font-weight:500">${esc(ttlText)}</b></div>
          <div style="display:flex;justify-content:space-between"><span>未读通知</span><b style="font-weight:500">${notificationsCache.filter((item) => !item.read).length} 条</b></div>
        </div>`,
        footer: `<button type="button" class="btn ghost" id="accountPwd">修改密码</button><span class="spacer"></span><button type="button" class="btn ghost" id="accountLock">${icon('lock', 'ic ic-14')}锁定</button><button type="button" class="btn primary" data-close>完成</button>`,
        onMount(root) {
          root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
          root.querySelector('#accountPwd')?.addEventListener('click', openPasswordModal);
          root.querySelector('#accountLock')?.addEventListener('click', () => { closeModal(); logoutToLogin(); });
        }
      });
    } catch (error) { toast(error.message || '读取账户失败', 'danger'); }
  };

  openAbout = async function () {
    try {
      const info = await api.request('/v1/system/info');
      applySystemInfo(info);
      const components = Array.isArray(info?.components) ? info.components.map((item) => `${esc(item.name)} ${esc(item.version)}`).join(' · ') : '—';
      openModal({
        title: '关于 Aice', sub: '本地优先的个人 AI 记忆库', size: 'sm',
        body: `<div style="display:flex;align-items:center;gap:14px;padding:2px 0 16px;border-bottom:1px solid var(--line-soft)">
          <span class="logo lg"><svg viewBox="0 0 24 24"><path d="M12 3.2 19.6 21h-3.9l-1.6-3.9H9.9L8.3 21H4.4L12 3.2zm0 6.2-1.7 4.4h3.4L12 9.4z"/></svg></span>
          <div><b style="font-size:15px">Aice</b><div style="font-size:10px;color:var(--text-3)">${esc(info?.appVersion ? 'v' + String(info.appVersion).replace(/^v/, '') : 'v—')} · ${esc(info?.buildTime || '—')}</div></div>
        </div>
        <div style="display:grid;grid-template-columns:1fr 1fr;gap:12px;padding-top:14px;font-size:10px;color:var(--text-3)"><span>组件<br><b style="color:var(--text-2);font-weight:550">${components}</b></span><span>运行环境<br><b style="color:var(--text-2);font-weight:550">${esc(info?.runtime || '—')}</b></span><span>数据根目录<br><b style="color:var(--text-2);font-weight:550">${esc(info?.dataRoot || '—')}</b></span></div>`,
        footer: `<span class="spacer"></span><button type="button" class="btn ghost" data-close>关闭</button>`,
        onMount(root) { root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal)); }
      });
    } catch (error) { toast(error.message || '读取版本信息失败', 'danger'); }
  };

  async function openLatestCommit() {
    const latest = overview.latestCommit;
    if (!latest?.shortHash && !latest?.hash) { toast('尚无提交记录', 'warn'); return; }
    const hash = latest.shortHash || String(latest.hash).slice(0, 8);
    try {
      const payload = await api.request(`/v1/changes?q=${encodeURIComponent(hash)}&size=20`);
      const item = (payload?.items || []).find((row) => String(row.commit || '').startsWith(String(latest.hash || hash)));
      if (item) { openLogModal(item.id); return; }
    } catch (error) { /* 查询失败时回退到日志页 */ }
    navigate('logs');
    toast(`最近提交 ${hash}，可在日志中查看`);
  }

  renderTools = function () {
    const grid = $el('#toolsGrid');
    if (!grid) return;
    grid.innerHTML = tools.map((tool) => {
      const statusMap = { connected: ['ok', '已启用'], paused: ['warn', '已暂停'], disconnected: ['subtle', '已断开'] };
      const [cls, text] = statusMap[tool.status];
      const tested = tool.lastTest;
      return `<section class="card tool-card">
        <div class="tool-top">
          <span class="tool-icon" style="background:${tool.color}">${esc(tool.icon)}</span>
          <div class="tool-info"><h3>${esc(tool.name)}<span class="pill ${cls} tiny"><i></i>${text}</span></h3><p>${esc(tool.kind)}</p></div>
          <label class="switch" title="${tool.status === 'connected' ? '停用' : '启用'}"><input type="checkbox" data-tool-toggle="${esc(tool.id)}" ${tool.status === 'connected' ? 'checked' : ''}><i></i></label>
        </div>
        <div class="tool-cap-row">${tool.caps.map((cap) => `<span class="cap ${['删除', 'SQL', '脚本'].includes(cap) ? 'high' : ''}">${esc(cap)}</span>`).join('')}<span class="cap">${esc(tool.endpoint)}</span></div>
        ${tested ? `<div class="tool-test-note ${tested.ok ? 'ok' : 'danger'}">${icon(tested.ok ? 'check' : 'warning', 'ic ic-12')}<span>${esc(tested.message)}</span><em>${esc(String(tested.latencyMs ?? 0))} ms</em></div>` : ''}
        <div class="tool-foot"><div class="tool-meta"><b>${esc(tool.calls)} 次调用</b><span>最近 ${esc(tool.last)}</span></div><button type="button" class="tool-test" data-tool-test="${esc(tool.id)}">${icon('flask', 'ic ic-12')}测试连接</button>${tool.kind.startsWith('MCP') ? `<button type="button" class="link-btn" data-tool-clients="${esc(tool.id)}">接入配置</button>` : ''}<button type="button" class="link-btn" data-tool-rotate="${esc(tool.id)}">轮换令牌</button><button type="button" class="link-btn" data-tool-config="${esc(tool.id)}">权限配置</button><button type="button" class="link-btn danger-text" data-tool-delete="${esc(tool.id)}">删除</button></div>
      </section>`;
    }).join('');
  };
  const baseNavigate = navigate; // 保留原型导航的视图切换与渲染，再叠加工具页数据刷新
  navigate = function (view, opts = {}) {
    baseNavigate(view, opts);
    if (view === 'tools' && state.loggedIn) refreshToolsLive();
    if (view === 'toolbox' && state.loggedIn) refreshToolboxLive();
    if (view === 'settings' && state.loggedIn && state.settingsSection === 'git') { gitRemoteFormDirty = false; loadGitRemotes(); } // 每次进入 Git 远程页都重新读取已保存配置
    if (state.loggedIn) { // 切换回支持自动刷新的页面时立即静默同步一次，不必等下一个周期
      if (state.view === 'docs') autoRefreshDocs();
      else if (state.view === 'logs') autoRefreshLogs();
      else if (state.view === 'approvals') autoRefreshApprovals();
      else if (state.view === 'home') autoRefreshHome();
    }
  };

  async function deleteTool(id) {
    const tool = tools.find((item) => item.id === id);
    if (!tool) return;
    if (!confirm(`删除工具「${tool.name}」？其令牌会立即失效，历史调用记录会保留。`)) return;
    try {
      await api.request(`/v1/tools/${encodeURIComponent(id)}`, { method: 'DELETE' });
      toast(`已删除工具「${tool.name}」`, 'warn');
      await loadAll();
    } catch (error) { toast(error.message || '删除工具失败', 'danger'); }
  }

  function rotateToolToken(id) {
    const tool = tools.find((item) => item.id === id);
    if (!tool) return;
    if (!confirm(`轮换「${tool.name}」的令牌？旧令牌会立即失效。`)) return;
    api.request(`/v1/tools/${encodeURIComponent(id)}/rotate-token`, { method: 'POST', body: {} }).then((result) => {
      openModal({
        title: '令牌已轮换', sub: '明文只显示这一次', size: 'sm',
        body: `<div class="modal-note">${icon('key', 'ic ic-14')}<span>新令牌：</span></div><div class="boot-log" style="margin-top:10px"><div>${esc(result.key || '')}</div></div>`,
        footer: `<button type="button" class="btn primary" id="copyRotated">复制令牌</button><button type="button" class="btn ghost" data-close>完成</button>`,
        onMount(root) {
          root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
          root.querySelector('#copyRotated')?.addEventListener('click', () => copyText(result.key || ''));
        }
      });
      loadAll();
    }).catch((error) => toast(error.message || '轮换令牌失败', 'danger'));
  }

  renderPersonas = function () {
    const grid = $el('#personaGrid');
    if (!grid) return;
    grid.innerHTML = personas.map((persona) => `
      <section class="card persona-card">
        <div class="persona-top">
          <span class="persona-avatar ${persona.avatar}">${esc(persona.name.slice(0, 1))}</span>
          <div class="persona-title"><h4>${esc(persona.name)}</h4><span>${esc(persona.tone)}</span></div>
          ${persona.isDefault ? '<span class="pill blue tiny">默认</span>' : ''}
        </div>
        <p class="persona-desc">${esc(persona.desc)}</p>
        <div class="persona-prompt">${esc(persona.prompt)}</div>
        <div class="persona-meta"><span class="cap">${esc(persona.model)}</span><span class="cap">温度 ${esc(persona.temp)}</span><span class="cap">${esc(persona.citation)}</span></div>
        <div class="persona-foot">
          <button type="button" class="btn ghost persona-test-btn" data-test-persona="${esc(persona.id)}">${icon('flask', 'ic ic-12')}试聊</button>
          <button type="button" class="btn ghost" data-edit-persona="${esc(persona.id)}">${icon('edit', 'ic ic-12')}编辑</button>
          <button type="button" class="link-btn" data-history-persona="${esc(persona.id)}">历史</button>
          <button type="button" class="link-btn danger-text" data-delete-persona="${esc(persona.id)}">删除</button>
          <span class="spacer"></span>${persona.isDefault ? '' : `<button type="button" class="link-btn" data-default-persona="${esc(persona.id)}">设为默认</button>`}
        </div>
      </section>`).join('') + `<button type="button" class="card add-persona" id="addPersonaCard">${icon('plus')}<span>新建人设</span></button>`;
    grid.querySelectorAll('[data-test-persona]').forEach((button) => button.addEventListener('click', () => openPersonaPreview(button.dataset.testPersona)));
    grid.querySelectorAll('[data-edit-persona]').forEach((button) => button.addEventListener('click', () => openPersonaModal(button.dataset.editPersona)));
    grid.querySelectorAll('[data-default-persona]').forEach((button) => button.addEventListener('click', async () => {
      try {
        await api.request(`/v1/personas/${encodeURIComponent(button.dataset.defaultPersona)}/default`, { method: 'POST', body: {} });
        const items = await api.request('/v1/personas'); fillPersonas(items || []); renderPersonas(); toast('默认人设已更新');
      } catch (error) { toast(error.message || '设置默认人设失败', 'danger'); }
    }));
    grid.querySelectorAll('[data-delete-persona]').forEach((button) => button.addEventListener('click', async () => {
      const persona = personas.find((item) => item.id === button.dataset.deletePersona);
      if (!confirm(`删除人设「${persona?.name || ''}」？`)) return;
      try {
        await api.request(`/v1/personas/${encodeURIComponent(persona.rawId)}`, { method: 'DELETE' });
        const items = await api.request('/v1/personas'); fillPersonas(items || []); renderPersonas(); toast('人设已删除', 'warn');
      } catch (error) { toast(error.message || '删除人设失败', 'danger'); }
    }));
    grid.querySelectorAll('[data-history-persona]').forEach((button) => button.addEventListener('click', async () => {
      const persona = personas.find((item) => item.id === button.dataset.historyPersona);
      try {
        const history = await api.request(`/v1/personas/${encodeURIComponent(persona.rawId)}/history`);
        openModal({
          title: `历史 · ${persona.name}`, sub: '变更前快照', size: 'md',
          body: `<div class="version-list">${(history || []).map((item) => `<div class="version-item"><span class="version-dot"></span><div><b>v${esc(item.version)}</b><div><span>${esc(relTime(item.updatedAt || item.createdAt))}</span><span> · ${esc(item.tone || '')}</span></div></div></div>`).join('') || '<div class="empty-mini">尚无历史版本</div>'}</div>`,
          footer: `<span class="spacer"></span><button type="button" class="btn ghost" data-close>关闭</button>`,
          onMount(root) { root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal)); }
        });
      } catch (error) { toast(error.message || '读取人设历史失败', 'danger'); }
    }));
    grid.querySelector('#addPersonaCard')?.addEventListener('click', () => openPersonaModal(null));
  };


  let modalTrigger = null;
  let modalKeyHandler = null;
  const baseOpenModal = openModal;
  openModal = function (options = {}) {
    modalTrigger = document.activeElement;
    baseOpenModal(options);
    const dialog = $el('#modalRoot .modal-dialog');
    if (!dialog) return;
    const focusable = () => $all('button:not([disabled]), input:not([disabled]), select:not([disabled]), textarea:not([disabled]), a[href]', dialog).filter((element) => element.offsetParent !== null);
    const handler = (event) => {
      if (event.key !== 'Tab') return;
      const nodes = focusable();
      if (!nodes.length) return;
      const first = nodes[0];
      const last = nodes[nodes.length - 1];
      if (event.shiftKey && document.activeElement === first) { event.preventDefault(); last.focus(); }
      else if (!event.shiftKey && document.activeElement === last) { event.preventDefault(); first.focus(); }
    };
    document.addEventListener('keydown', handler);
    modalKeyHandler = handler;
  };
  const baseCloseModal = closeModal;
  closeModal = function () {
    baseCloseModal();
    if (modalKeyHandler) { document.removeEventListener('keydown', modalKeyHandler); modalKeyHandler = null; }
    const trigger = modalTrigger;
    modalTrigger = null;
    if (trigger && typeof trigger.focus === 'function') {
      try { trigger.focus({ preventScroll: true }); } catch (error) { /* 触发元素可能已移除 */ }
    }
  };

  async function tryAutoLogin() { // 使用已持久化的登录令牌直接恢复工作台
    if (!api.getToken()) return false; // 没有保存过令牌时直接进入登录卡
    try {
      const me = await api.request('/v1/auth/me'); // 令牌过期或签名变化会在这里失败
      await enterApp(me); // 恢复账号、数据与工作台
      setBootVisible(false); // 隐藏启动卡与登录卡
      const layer = $el('#loginLayer');
      if (layer) { layer.classList.add('is-hidden'); layer.style.display = 'none'; } // 双保险避免遮罩残留
      return true; // 已进入工作台
    } catch (error) {
      api.clearToken(); // 失效令牌必须清除，避免反复请求 401
      return false; // 交给调用方显示登录卡
    }
  }

  async function bootstrap() {
    injectStyles();
    document.addEventListener('contextmenu', (event) => { // 去掉 WebView 自带的返回/刷新/打印/检查元素菜单
      event.preventDefault();
      document.querySelector('.ctx-menu')?.remove();
      const row = event.target.closest('tr[data-doc]');
      if (row) { openDocContextMenu(row.dataset.doc, event.clientX, event.clientY); return; }
      const space = event.target.closest('[data-space]');
      if (space && space.dataset.space && space.dataset.space !== 'all') openSpaceContextMenu(space.dataset.space, event.clientX, event.clientY);
    });
    document.addEventListener('click', (event) => { // 点击空白关闭自绘菜单
      const menu = document.querySelector('.ctx-menu');
      if (menu && !menu.contains(event.target)) menu.remove();
    }, true);
    document.addEventListener('keydown', (event) => {
      if (event.key === 'Escape') document.querySelector('.ctx-menu')?.remove();
    });
    window.addEventListener('scroll', () => document.querySelector('.ctx-menu')?.remove(), true);
    window.addEventListener('dragover', (event) => event.preventDefault()); // 防止拖到区域外时 WebView 打开文件
    window.addEventListener('drop', (event) => event.preventDefault());
    try { sessionStorage.removeItem('aice-authed'); } catch (error) { /* 清除原型演示登录态 */ }
    try { sessionStorage.removeItem('aice.token'); } catch (error) { /* 会话令牌只由持久存储提供自动登录 */ }
    state.loggedIn = false;
    state.loginShown = false; // 每次页面加载都从启动页重新进入登录
    state.currentConv = null;
    conversations.length = 0; // 清除原型会话，避免登录前请求 mock id
    docs.length = 0; // 清除原型文档
    approvals.length = 0; // 清除原型审批
    tools.length = 0;
    calls.length = 0;
    logs.length = 0;
    models.length = 0;
    personas.length = 0;
    health.length = 0;
    donutData.length = 0;
    favoriteDocs.clear();
    const win = $el('.win-controls'); // 保留原型自绘窗口按钮；内嵌窗口无系统边框。
    let readyStatus = null; // 记录服务就绪状态用于登录提示
    if (native) {
      setBootVisible(false); // 先以登录卡检查状态；启动器已拉起服务时不再显示启动页
      try {
        const status = await api.invoke('local_status');
        api.setPort(status.port || 1008);
        applyService(status, null);
        if (!status.configured) { clearInterval(bootTimer); showSetupWizard(status); return; }
        if (status.phase !== 'ready') {
          showBoot({ phase: status.phase, port: status.port || api.currentPort(), message: status.message || '正在检查本地服务状态' }); // 服务未就绪时才进入启动页兜底
          const ready = await bootUntilReady(status, status.phase !== 'starting', { skipLogin: true }); // 启动完成后不立即显示登录卡
          if (!ready) {
            setServiceButton(false);
            return;
          }
          readyStatus = ready;
        } else {
          readyStatus = status;
          clearInterval(bootTimer);
        }
      } catch (error) {
        clearInterval(bootTimer);
        showLogin(error.message || '无法读取本机服务状态', false);
        setServiceButton(true);
        return;
      }
    } else {
      applyService({ phase: 'ready', port: api.currentPort() }, null);
      readyStatus = { phase: 'ready', port: api.currentPort() };
    }
    if (await tryAutoLogin()) return; // 保存过有效令牌时直接恢复工作台，不再要求密码
    setBootVisible(false);
    showLogin(readyStatus?.phase === 'ready' ? '本地服务已就绪' : '浏览器预览：请确认网关已启动', true, readyStatus?.username);
  }
  function wireBootActions() {
    const retry = $el('#bootRetry');
    if (retry) retry.addEventListener('click', async () => {
      retry.hidden = true;
      let status;
      try { status = await api.invoke('local_status'); } catch (error) { status = { phase: 'stopped', port: api.currentPort() }; }
      if (status.phase === 'starting') { showBoot(status); }
      const ready = await bootUntilReady(status, true);
      if (!ready) setServiceButton(false);
    });
  }

  function wireWindowControls() {
    const controls = $el('.win-controls');
    if (!native) { controls?.remove(); return; }
    if (!controls) return;
    if (controls.parentElement !== document.body) document.body.appendChild(controls); // 提升到登录遮罩之上
    controls.addEventListener('click', async (event) => { // 捕获阶段接管原生窗口按钮，阻止原型脚本再弹出演示提示或旧的退出确认框。
      const button = event.target.closest?.('.win-btn');
      if (!button) return;
      event.preventDefault();
      event.stopPropagation();
      const action = button.dataset.win;
      try {
        if (action === 'min') await api.invoke('window_minimize');
        else if (action === 'max') {
          await api.invoke('window_toggle_maximize');
          $el('.app-window')?.classList.toggle('is-maximized');
        } else if (action === 'close') await api.invoke('window_close');
      } catch (error) { toast(error.message || '窗口操作失败', 'danger'); }
    }, true);
    const bar = $el('.titlebar');
    if (bar) {
      bar.addEventListener('mousedown', (event) => {
        if (event.button !== 0 || event.target.closest('button,input,a,select,textarea')) return;
        api.invoke('window_start_drag').catch(() => { /* 拖动失败不阻断界面 */ });
      });
      bar.addEventListener('dblclick', (event) => {
        if (event.target.closest('button,input,a,select,textarea')) return;
        api.invoke('window_toggle_maximize').then(() => { $el('.app-window')?.classList.toggle('is-maximized'); }).catch(() => {});
      });
    }
  }

  function listenNative(eventName, handler) { // 只订阅桌面宿主发出的状态事件；浏览器预览保持空操作。
    if (!native) return;
    const internals = window.__TAURI_INTERNALS__;
    if (typeof internals.transformCallback !== 'function') return;
    try {
      const callback = internals.transformCallback((message) => {
        try { handler(message?.payload); } catch (error) { /* 单次状态同步失败不阻断事件分发 */ }
      });
      Promise.resolve(internals.invoke('plugin:event|listen', { event: eventName, target: { kind: 'Any' }, handler: callback })).catch(() => { /* 宿主未提供事件时保持原有界面能力 */ });
    } catch (error) { /* 状态事件不可用不阻断界面 */ }
  }

  function applyLauncherSettings(view) { // 启动器设置以注册表与便携配置为准，启动器窗口与设置页共用同一份数据。
    if (!view || typeof view !== 'object') return;
    const autostart = $el('#settingLauncherAutostart');
    const silent = $el('#settingLauncherSilent');
    if (autostart) autostart.checked = view.autostart === true;
    if (silent) silent.checked = view.silentStart === true;
  }
  async function syncLauncherSettings() { // 设置页打开或窗口重新获得焦点时读取启动器真实设置。
    if (!native) return;
    try { applyLauncherSettings(await api.invoke('get_launcher_settings')); } catch (error) { /* 读取失败时保留当前显示 */ }
  }

  function wireNativeEvents() { // 启动器托盘变更服务或设置后同步正在显示的工作台，并在窗口重新获得焦点时复核。
    if (!native) return;
    listenNative('aice-service-changed', () => { refreshService(); });
    listenNative('aice-launcher-settings-changed', (view) => { applyLauncherSettings(view); });
    document.querySelectorAll('.settings-tab[data-section="launcher"]').forEach((tab) => tab.addEventListener('click', () => { syncLauncherSettings(); }));
    window.addEventListener('focus', () => { refreshService(); syncLauncherSettings(); });
    syncLauncherSettings();
  }

  document.addEventListener('DOMContentLoaded', () => {
    wireBootActions();
    wireStaticButtons();
    wireExtraDelegates();
    wireWindowControls();
    wireNativeEvents();
    $el('#startServiceBtn')?.addEventListener('click', startLocalService);
    const reset = $el('#resetPwdBtn');
    if (reset) reset.addEventListener('click', (event) => {
      event.preventDefault();
      openResetWizard();
    });
    bootstrap().catch((error) => {
      console.error(error);
      showLogin(error.message || '初始化失败', false);
      setServiceButton(native);
    });
  });
})();
