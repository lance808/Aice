/* Aice 迁移桥接层：把 DS版-V2 原型接到真实网关。 */
(function () {
  'use strict';
  const api = window.AiceAPI;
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

  function esc(value) {
    return String(value == null ? '' : value).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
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
    state.loggedIn = false;
    openLogin();
    setLoginStatus(message || '本地服务已就绪', ok);
    setServiceButton(ok === false);
    const hint = $el('#loginLayer .login-hint');
    if (hint) hint.textContent = ok ? '使用本机管理员账户登录' : '本地服务未就绪，请先启动服务或重置密码';
    const user = $el('#loginUser');
    if (user) user.value = username || 'admin';
    const pass = $el('#loginPass');
    if (pass) pass.value = '';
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
            try { await api.invoke('start_local'); } catch (error) { /* 启动失败由状态轮询提示 */ }
            const ready = await waitForReady();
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
    setLoginStatus('正在启动本地服务…', false);
    try {
      await api.invoke('start_local');
      const ready = await waitForReady();
      if (ready) {
        showLogin('本地服务已就绪', true, ready.username);
        toast('本地服务已启动');
      } else {
        setLoginStatus('本地服务启动失败，请检查 runtime/logs 后重试', false);
        setServiceButton(true);
      }
    } catch (error) {
      setLoginStatus(error.message || '本地服务启动失败', false);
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
      }, 10000);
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
          setLoginStatus('本地服务未启动，正在启动…', false);
          try { await api.invoke('start_local'); } catch (error) { /* 统一由等待结果提示 */ }
          const ready = await waitForReady();
          if (!ready) throw new Error('本地服务未能启动，请点击“启动本地服务”重试');
        }
      }
      api.clearToken();
      const data = await api.request('/v1/auth/login', { method: 'POST', body: { username, password } });
      if (!data?.token) throw new Error('登录结果不完整');
      api.setToken(data.token, keep);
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
  async function loadAll() {
    const results = await Promise.allSettled([
      api.request('/v1/dashboard/overview?days=30'),
      api.request('/v1/system/health'),
      api.request('/v1/system/status'),
      api.request('/v1/spaces'),
      api.request('/v1/conversations'),
      api.request('/v1/documents?size=100'),
      api.request('/v1/pending'),
      api.request('/v1/pending/stats'),
      api.request('/v1/tools'),
      api.request('/v1/tools/calls?size=30'),
      api.request('/v1/changes?size=50'),
      api.request('/v1/models/manage'),
      api.request('/v1/personas'),
      api.request('/v1/notifications'),
      api.request('/v1/settings'),
    ]);
    const value = (index) => results[index].status === 'fulfilled' ? results[index].value : null;
    overview = value(0) || { kpi: {}, trend: [], spaces: [] };
    const healthData = value(1);
    const statusData = value(2);
    const rawSpaces = value(3) || [];
    spaces = rawSpaces.map((item) => ({ id: item.id, name: item.name }));
    if (rawSpaces.length) {
      const options = state.docFilter;
      // 空间筛选项保持原型静态按钮；数据映射用名称。
    }
    fillConversations(value(4) || []);
    fillDocs(value(5) || { items: [] });
    fillApprovals(value(6) || []);
    state.pendingStats = value(7) || { pending: 0, todayApproved: 0, avgHandleMs: 0, blocked: 0 };
    fillTools(value(8) || []);
    fillCalls(value(9) || { items: [] });
    fillLogs(value(10) || { items: [] });
    fillModels(value(11) || []);
    fillPersonas(value(12) || []);
    notificationsCache = value(13) || [];
    state.remoteSettings = value(14) || {};
    applyRemoteSettings(state.remoteSettings);
    fillHealth(healthData);
    fillOverview(statusData);
    syncSpaces();
    renderAll();
    renderService();
    updateBadges();
    renderNotificationsBadge();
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

  function syncSpaces() {
    const list = $el('#spaceList');
    if (!list) return;
    const total = docs.length;
    const items = [{ id: 'all', name: '全部文档', mark: '全', cls: 'blue', count: total }]
      .concat(spaces.map((space, index) => ({ id: space.id, name: space.name, mark: space.name.slice(0, 1), cls: ['teal', 'violet', 'amber'][index % 3], count: docs.filter((doc) => doc.spaceId === space.id).length })));
    list.innerHTML = items.map((item) => `<button type="button" class="space-item ${item.id === state.docFilter.space ? 'is-active' : ''}" data-space="${esc(item.id)}"><span class="space-mark ${item.cls}">${esc(item.mark)}</span><span>${esc(item.name)}</span><b>${item.count}</b></button>`).join('');
    const tree = $el('.tree-block');
    if (tree) {
      const folders = Array.from(new Set(docs.map((doc) => doc.folder).filter(Boolean))).slice(0, 8);
      const existing = tree.querySelectorAll('.tree-item');
      existing.forEach((node, index) => { if (index > folders.length) node.remove(); });
      const all = tree.querySelector('[data-folder="all"]');
      if (all) all.classList.toggle('is-active', state.docFilter.folder === 'all');
      // 目录项保留原型结构，只更新计数与名称。
      $all('.tree-item', tree).forEach((node, index) => {
        if (index === 0) { const em = node.querySelector('em'); if (em) em.textContent = String(total); return; }
        const folder = folders[index - 1];
        if (!folder) { node.hidden = true; return; }
        node.hidden = false;
        node.dataset.folder = folder;
        const span = node.querySelector('span');
        if (span) span.textContent = folder;
        const em = node.querySelector('em');
        if (em) em.textContent = String(docs.filter((doc) => doc.folder === folder).length);
        node.classList.toggle('is-active', state.docFilter.folder === folder);
      });
    }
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
        messages: [],
        _loaded: false,
        _loading: false,
      });
    });
  }
  function messageHtml(text, citations) {
    let safe = esc(text).replace(/\n/g, '<br>');
    if (Array.isArray(citations)) {
      citations.forEach((citation) => {
        if (citation && citation.number) {
          safe = safe.split(`[${citation.number}]`).join(`<button type="button" class="cite" data-cite-num="${citation.number}">${citation.number}</button>`);
        }
      });
    }
    return `<p>${safe}</p>`;
  }
  function fillMessages(detail) {
    const list = [];
    (detail.messages || []).forEach((message) => {
      if (message.role === 'user') {
        list.push({ role: 'user', text: message.content });
      } else {
        let citations = [];
        try { citations = JSON.parse(message.citations_json || '[]'); } catch (error) { citations = []; }
        list.push({
          role: 'assistant',
          html: messageHtml(message.content, citations),
          plain: message.content,
          sources: citations.length,
          citations,
          meta: message.duration_ms ? `${(message.duration_ms / 1000).toFixed(1)}s` : '已保存',
          followUps: [],
          refused: message.refused === 1,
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
    items.forEach((item) => {
      const folder = item.path && item.path.includes('/') ? item.path.split('/')[0] : '根目录';
      docs.push({
        id: item.id,
        spaceId: item.space,
        space: spaceName(item.space),
        folder,
        path: `${spaceName(item.space)} / ${item.path.replace(/\//g, ' / ')}`,
        title: item.title,
        tags: item.tags || [],
        updated: relTime(item.updatedAt),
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
      const status = item.status === 'COMMITTED' ? 'approved' : item.status === 'REJECTED' ? 'rejected' : 'pending';
      approvals.push({
        id: item.id,
        title: `${item.operation === 'DELETE' ? '删除' : '更新'}「${item.targetPath}」`,
        source: item.clientId || (item.sourceType === 'HUMAN' ? '人工' : '外部工具'),
        sourceType: item.sourceType === 'HUMAN' ? 'human' : 'aice',
        file: item.targetPath,
        op: item.operation === 'DELETE' ? '删除' : item.operation === 'CONFIG' ? '配置' : '写入',
        risk: item.risk === 'HIGH' ? 'high' : item.risk === 'MEDIUM' ? 'mid' : 'low',
        riskText: item.risk === 'HIGH' ? '高风险' : item.risk === 'MEDIUM' ? '中风险' : '低风险',
        time: relTime(item.createdAt),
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
      tools.push({
        id: item.id,
        name: item.name,
        kind: (item.kind === 'HTTP' ? 'HTTP 接入' : 'MCP 客户端'),
        icon: (item.name || 'T').slice(0, 2).toUpperCase(),
        color: ['#151a23', '#9a6b3f', '#6c4fd3', '#4d6bfe'][index % 4],
        status: item.status === 'paused' ? 'paused' : item.status === 'disconnected' ? 'disconnected' : 'connected',
        caps: mapToolCaps(item.caps),
        capsRaw: item.caps || [],
        calls: String(item.calls || 0),
        last: item.lastUsedAt ? relTime(item.lastUsedAt) : '从未连接',
        endpoint: item.endpoint || 'mcp://local',
        rateLimitPerMin: item.rateLimitPerMin || 120,
      });
    });
  }
  function fillCalls(payload) {
    calls.length = 0;
    (payload.items || []).forEach((item) => {
      calls.push({
        tool: item.tool || item.tool_id || '工具',
        cap: mapToolCaps([item.capability])[0] || item.capability || '调用',
        target: item.target || '—',
        cost: item.durationMs ? item.durationMs + ' ms' : '—',
        result: item.result === 'FAIL' ? '失败' : item.result === 'PENDING' ? '待审批' : '成功',
        time: hhmm(item.at) || relTime(item.at),
      });
    });
  }
  function fillLogs(payload) {
    logs.length = 0;
    (payload.items || []).forEach((item) => {
      const created = Date.parse(item.createdAt);
      const today = Number.isFinite(created) && new Date(created).toDateString() === new Date().toDateString();
      logs.push({
        id: String(item.id),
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
        max: item.maxTokens,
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
    const addModel = $el('#addModelBtn');
    const modelCount = addModel?.closest('.panel')?.querySelector('.panel-head p');
    if (modelCount) modelCount.textContent = `${models.length} 个`;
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
  function fillOverview(statusData) {
    const kpi = overview.kpi || {};
    const pending = Number(kpi.pending || 0);
    state.kpi = { chat: Number(kpi.chatToday || 0), docs: Number(kpi.docs || 0), chunks: Number(kpi.chunks || 0), pending };
    const trend = (overview.trend || []).map((item) => Number(item.count || 0));
    const padded = trend.length ? trend : [0];
    const tail = (count) => {
      const values = padded.slice(-count);
      while (values.length < count) values.unshift(0);
      return values;
    };
    TREND_DATA[7] = tail(7);
    TREND_DATA[14] = tail(14);
    TREND_DATA[30] = tail(30);
    donutData.length = 0;
    const palette = ['var(--teal)', 'var(--accent)', 'var(--amber)', 'var(--violet)'];
    (overview.spaces || []).forEach((item, index) => {
      donutData.push({ label: spaceName(item.id), value: Number(item.chunks || 0), color: palette[index % palette.length] });
    });
    const storage = overview.storage || {};
    const storageFoot = document.querySelector('.storage-foot');
    if (storageFoot) {
      const b = storageFoot.querySelector('b');
      const meter = storageFoot.querySelector('.meter i');
      if (b) b.textContent = `${fmtBytes(storage.usedBytes)} / ${fmtBytes(storage.totalBytes || 12 * 1024 * 1024 * 1024)}`;
      if (meter) meter.style.width = `${Math.min(100, Math.round((storage.usedBytes || 0) / (storage.totalBytes || 1) * 100))}%`;
    }
    renderKpis(true);
    renderTrendChart();
    renderDonut();
    renderHealth();
    applySystemStatus(statusData);
  }

  renderKpis = function (animate = false) {
    const pairs = [
      ['#kpiChat', state.kpi?.chat || 0],
      ['#kpiDocs', state.kpi?.docs || 0],
      ['#kpiChunks', state.kpi?.chunks || 0],
      ['#kpiPending', approvals.filter((item) => item.status === 'pending').length],
    ];
    pairs.forEach(([selector, value]) => {
      const node = $el(selector);
      if (!node) return;
      if (animate) animateNumber(node, value); else node.textContent = value.toLocaleString('en-US');
    });
    sparkline($el('#sparkChat'), TREND_DATA[14].slice(-10), 'var(--accent)', 'chat');
    sparkline($el('#sparkDocs'), TREND_DATA[14].slice(-10), 'var(--teal)', 'docs');
    sparkline($el('#sparkChunks'), TREND_DATA[14].slice(-10), 'var(--violet)', 'chunks');
    sparkline($el('#sparkPending'), TREND_DATA[14].slice(-10), 'var(--amber)', 'pending');
  };
  updateBadges = function () {
    const pending = approvals.filter((item) => item.status === 'pending').length;
    const nav = $el('#navApprovalBadge');
    if (nav) { nav.textContent = String(pending); nav.hidden = pending === 0; }
    ['#kpiPending', '#sbPending', '#approvalTabCount', '#apprStatPending'].forEach((selector) => {
      const node = $el(selector);
      if (node) node.textContent = String(pending);
    });
    renderNotificationsBadge(pending);
    const sideSync = document.querySelector('.statusbar .sb-item.muted');
    if (sideSync && overview.latestCommit?.at) sideSync.textContent = `已同步 · ${relTime(overview.latestCommit.at)}`;
  };
  function renderNotificationsBadge(pendingCount) {
    const pending = pendingCount == null ? approvals.filter((item) => item.status === 'pending').length : pendingCount;
    const unread = notificationsCache.filter((item) => !item.read).length;
    const badge = $el('#notifBtn i');
    if (badge) { badge.textContent = String(unread + (pending ? 0 : 0)); badge.style.display = unread ? '' : 'none'; }
    const sideSync = document.querySelector('.statusbar .sb-item.muted');
    if (sideSync && overview.latestCommit?.at) sideSync.textContent = `已同步 · ${relTime(overview.latestCommit.at)}`;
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
    let text = esc(message.plain || '').replace(/\n/g, '<br>');
    (message.citations || []).forEach((citation) => {
      if (citation && citation.number) {
        text = text.split(`[${citation.number}]`).join(`<button type="button" class="cite" data-cite-num="${citation.number}">${citation.number}</button>`);
      }
    });
    let html = `<p>${text}</p>`;
    if (message.refused) html += `<p style="font-size:9px;color:var(--text-4);margin-top:6px">本次未找到足够证据，已明确拒答</p>`;
    return html;
  }
  sendChat = function () {
    if (state.chatGenerating) { toast('正在生成，请先停止或稍候', 'warn'); return; }
    const input = $el('#chatInput');
    const text = input?.value.trim();
    if (!text) { input?.focus(); return; }
    let conv = conversations.find((item) => item.id === state.currentConv);
    if (!conv) conv = appendTempConversation(text);
    conv.messages.push({ role: 'user', text });
    const reply = { role: 'assistant', streaming: true, plain: '', html: '', sources: 0, citations: [], meta: '', followUps: [] };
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
    const payload = { query: text, space: state.space || (spaces[0]?.id || 'personal'), topK: 5, mode: state.chatMode === 'mix' ? 'rrf' : 'fts', model: models.find((item) => item.id === state.defaultModelId)?.id || models[0]?.id };
    let streamed = '';
    let throttled = null;
    const paint = () => {
      reply.plain = streamed;
      reply.html = `<p>${esc(streamed).replace(/\n/g, '<br>')}${reply.streaming ? '<span class="stream-caret"></span>' : ''}</p>`;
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
        } else if (event === 'token' && typeof parsed.text === 'string') {
          streamed += parsed.text;
          schedule();
        } else if (event === 'citations' && Array.isArray(parsed.citations)) {
          reply.citations = parsed.citations;
          reply.sources = parsed.citations.length;
          lastCitations = parsed.citations;
        } else if (event === 'error') {
          toast(parsed.message || '生成失败', 'danger');
        } else if (event === 'done') {
          streamed = typeof parsed.answer === 'string' ? parsed.answer : streamed;
          reply.streaming = false;
          reply.plain = streamed;
          reply.refused = parsed.refused === true;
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
        reply.html = `<p>${esc(streamed || '已停止生成')}…</p><p style="font-size:9px;color:var(--text-4);margin-top:6px">已停止生成</p>`;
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
      reply.html = `<p>${esc(streamed || '生成失败')}</p><p style="font-size:9px;color:var(--danger);margin-top:6px">${esc(error.message || '生成失败')}</p>`;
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
        <button type="button" class="suggestion" data-suggest="总结本周的变更日志">总结本周的变更日志</button>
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
      const sourceBar = message.meta && !message.streaming
        ? `<div class="source-bar">${icon('quote', 'ic ic-12')}<b>${message.sources || 0} 条引用</b><span>${esc(message.meta)}</span><button type="button" data-open-sources>查看来源</button><span class="dot-sep"></span><button type="button" data-open-trace>检索过程</button></div>`
        : '';
      return `<div class="msg assistant ${message.streaming ? 'streaming' : ''}" data-msg="${index}">
        <span class="msg-avatar">A</span>
        <div class="msg-body">
          <div class="msg-name"><b>Aice</b><span>${esc(modelName)}</span></div>
          ${message.streaming
            ? `<div class="answer streaming"><span class="stream-text">${esc(message.plain || '')}</span><span class="stream-cursor"></span></div>`
            : `<div class="answer">${message.html || ''}</div>`}
          ${tools}
          ${sourceBar}
        </div>
      </div>`;
    }).join('')}</div>`;
    box.scrollTop = box.scrollHeight;
    const metaText = $el('#chatMetaText');
    if (metaText) metaText.textContent = isGenerating ? '检索与生成中…' : (lastAssistant ? `${lastAssistant.sources || 0} 条引用 · ${lastAssistant.meta || ''}` : '未开始');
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
      conversations.length = 0;
      items.forEach((item) => {
        const existing = current === item.id ? null : null;
        conversations.push({ id: item.id, group: dayGroup(item.updated_at), title: item.title || '新对话', preview: item.preview || '尚无消息', time: relTime(item.updated_at), messages: [], _loaded: false, _loading: false });
      });
      state.currentConv = current;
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
      <td><span class="status-dot ${item.status}"><i></i>${item.status === 'pending' ? '待处理' : item.status === 'approved' ? '已通过' : '已拒绝'}</span></td>
      <td><span class="row-go">${icon('chev-r', 'ic ic-12')}</span></td>
    </tr>`).join('') : `<tr><td colspan="8"><div class="empty-mini">${state.approvalFilter === 'pending' ? '没有待处理的审批' : '暂无记录'}</div></td></tr>`;
    const pendingCount = approvals.filter((item) => item.status === 'pending').length;
    if ($el('#approvalTabCount')) $el('#approvalTabCount').textContent = String(pendingCount);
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
      const pending = detail.status === 'STAGED';
      openModal({
        title: '审批请求', sub: `${item.op} · ${detail.targetPath}`, size: 'lg',
        body: `<div class="modal-meta-grid">
          <div><span>来源</span><b>${esc(detail.clientId || item.source)}</b></div>
          <div><span>风险等级</span><b>${item.riskText}</b></div>
          <div><span>请求时间</span><b>${esc(relTime(detail.createdAt))}</b></div>
          <div><span>变更规模</span><b>+${rows.filter((row) => row.t === 'add').length} / -${rows.filter((row) => row.t === 'del').length}</b></div>
        </div>
        <div class="modal-section-title">变更目的</div>
        <p style="margin:0 0 4px;font-size:11px;color:var(--text-2);line-height:1.6">${esc(detail.reason || '未填写')}</p>
        <div class="modal-section-title">差异预览</div>
        ${diffHTML(rows)}
        ${pending ? '' : `<div style="margin-top:12px" class="modal-note">${icon('info', 'ic ic-14')}<span>该请求已处理${detail.commitHash ? `，提交 ${esc(detail.commitHash)}` : ''}。</span></div>`}`,
        footer: pending
          ? `<button type="button" class="btn danger-ghost" id="rejectApproval">拒绝</button><span class="spacer"></span><button type="button" class="btn ghost" data-close>稍后处理</button><button type="button" class="btn primary" id="approveApproval">批准并提交</button>`
          : `<span class="status-dot ${item.status}" style="margin-right:auto"><i></i>${item.status === 'approved' ? '已通过' : '已拒绝'}</span><button type="button" class="btn ghost" data-close>关闭</button>`,
        onMount(root) {
          root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
          root.querySelector('#approveApproval')?.addEventListener('click', async () => {
            try {
              const result = await api.request(`/v1/pending/${encodeURIComponent(id)}/approve`, { method: 'POST', body: {} });
              closeModal();
              toast(`已批准并提交 · ${result.commitHash || ''}`);
              await loadAll();
            } catch (error) { toast(error.message || '批准失败', 'danger'); }
          });
          root.querySelector('#rejectApproval')?.addEventListener('click', () => openRejectModal(item));
        }
      });
    } catch (error) { toast(error.message || '加载审批详情失败', 'danger'); }
  };
  openRejectModal = function (item) {
    openModal({
      title: '拒绝审批', sub: item.title, size: 'sm',
      body: `<div class="form-modal"><label class="field"><span>拒绝原因（会写入变更日志）</span><textarea id="rejectReason" placeholder="例如：未提供备份，暂不允许删除"></textarea></label></div>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn danger" id="confirmReject">确认拒绝</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        root.querySelector('#confirmReject')?.addEventListener('click', async () => {
          const reason = root.querySelector('#rejectReason').value.trim();
          if (!reason) { toast('请填写拒绝原因', 'warn'); return; }
          try {
            await api.request(`/v1/pending/${encodeURIComponent(item.id)}/reject`, { method: 'POST', body: { reason } });
            closeModal();
            toast('已拒绝该请求', 'warn');
            await loadAll();
          } catch (error) { toast(error.message || '拒绝失败', 'danger'); }
        });
      }
    });
  };
  batchApproveSelected = async function () {
    const ids = [...state.selectedApprovals];
    if (!ids.length) { toast('请先选择审批项', 'warn'); return; }
    if (!confirm(`批准 ${ids.length} 条请求并提交？高风险项会以红色标记，但仍可批量批准。`)) return;
    try {
      const results = await api.request('/v1/pending/batch-approve', { method: 'POST', body: { ids } });
      const ok = (results || []).filter((item) => item.status !== 'ERROR').length;
      const failed = (results || []).length - ok;
      state.selectedApprovals.clear();
      toast(`已批准 ${ok} 项${failed ? `，${failed} 项失败` : ''}`, failed ? 'warn' : 'ok');
      await loadAll();
    } catch (error) { toast(error.message || '批量批准失败', 'danger'); }
  };

  /* ---------------- 文档 ---------------- */
  function simpleMarkdown(text) {
    const escaped = esc(text);
    const lines = escaped.split('\n');
    let html = '';
    let inList = false;
    lines.forEach((line) => {
      const trimmed = line.trim();
      if (trimmed.startsWith('### ')) { html += `<h3>${trimmed.slice(4)}</h3>`; inList = false; }
      else if (trimmed.startsWith('## ')) { html += `<h2>${trimmed.slice(3)}</h2>`; inList = false; }
      else if (trimmed.startsWith('# ')) { html += `<h1>${trimmed.slice(2)}</h1>`; inList = false; }
      else if (/^[-*] /.test(trimmed)) { if (!inList) { html += '<ul>'; inList = true; } html += `<li>${trimmed.slice(2)}</li>`; }
      else if (trimmed === '') { if (inList) { html += '</ul>'; inList = false; } }
      else { if (inList) { html += '</ul>'; inList = false; } html += `<p>${trimmed}</p>`; }
    });
    if (inList) html += '</ul>';
    return html || '<p class="muted">空文档</p>';
  }
  openDocModal = async function (id) {
    const doc = docs.find((item) => item.id === id);
    if (!doc) return;
    currentDoc = doc;
    try {
      const detail = await api.request(`/v1/documents/${encodeURIComponent(id)}`);
      const content = await api.request(`/v1/vault/document?space=${encodeURIComponent(doc.spaceId)}&path=${encodeURIComponent(detail.path)}`);
      openModal({
        title: esc(detail.title), sub: esc(`${doc.space} / ${detail.path}`), size: 'lg',
        body: `<div class="modal-meta-grid">
          <div><span>空间</span><b>${esc(doc.space)}</b></div>
          <div><span>更新时间</span><b>${esc(relTime(detail.updatedAt))}</b></div>
          <div><span>状态</span><b>${esc(detail.status === 'INDEXED' ? '已索引' : detail.status === 'FAILED' ? '索引失败' : '待索引')}</b></div>
          <div><span>检索块</span><b>${detail.chunkCount || 0} 块 · ${fmtBytes(detail.sizeBytes)}</b></div>
        </div>
        <div class="reader-tabs" id="readerTabs"><button type="button" data-reader="preview" class="is-active">预览</button><button type="button" data-reader="versions">版本</button><button type="button" data-reader="info">信息</button></div>
        <div class="reader-panel" id="readerPreview"><div class="doc-preview">${simpleMarkdown(content.content || '')}</div></div>
        <div class="reader-panel" id="readerVersions" hidden><div class="empty-mini">正在读取 Git 历史…</div></div>
        <div class="reader-panel" id="readerInfo" hidden><div class="doc-info-grid"><div><span>路径</span><b>${esc(detail.path)}</b></div><div><span>标签</span><b>${esc((detail.tags || []).join(' · ') || '无')}</b></div><div><span>内容摘要</span><b>${esc((detail.contentHash || '').slice(0, 12))}</b></div><div><span>提交</span><b>${esc(detail.commit || '—')}</b></div></div></div>`,
        footer: `<button type="button" class="btn ghost reader-fav-btn ${detail.favorite ? 'is-on' : ''}" id="docFavModal">${icon('star', 'ic ic-14')}<span>${detail.favorite ? '已收藏' : '收藏'}</span></button><button type="button" class="btn ghost" id="docRebuild">${icon('refresh', 'ic ic-14')}重建索引</button><span class="spacer"></span><button type="button" class="btn ghost" data-close>关闭</button>`,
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
    } catch (error) { toast(error.message || '加载文档失败', 'danger'); }
  };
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
    const folderOptions = Array.from(new Set(docs.map((doc) => doc.folder).filter(Boolean))).map((folder) => `<option>${esc(folder)}</option>`).join('');
    openModal({
      title: '导入文档', sub: '可先进入待审批，也可人工直接导入', size: 'md',
      body: `<div class="form-modal">
        <div class="drop-zone" id="dropZone"><span class="drop-ico">${icon('upload')}</span><b>选择 Markdown 文件</b><span>或 <button type="button" class="link-btn" id="pickFile">浏览文件</button></span><small>支持 .md · 单文件不超过 5 MB</small></div>
        <div id="fileList" class="file-list"></div>
        <div class="form-row" style="margin-top:14px"><label class="field" style="margin:0"><span>目标空间</span><select id="importSpace">${spaceOptions || '<option value="personal">个人</option>'}</select></label><label class="field" style="margin:0"><span>目录</span><input id="importFolder" type="text" placeholder="例如：规范" value="${esc(folderOptions ? '' : '')}"></label></div>
        <div class="form-row" style="margin-top:12px"><label class="check"><input type="checkbox" id="importDirect"><i></i><span>人工直接导入（跳过审批，立即提交 Git）</span></label></div>
        <div class="modal-note" style="margin-top:12px">${icon('shield', 'ic ic-14')}<span>默认进入待审批；直接导入仅建议在人工确认内容后使用。</span></div>
      </div>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="doImport">开始导入</button>`,
      onMount(root) {
        let file = null;
        const fileList = root.querySelector('#fileList');
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        const input = document.createElement('input');
        input.type = 'file';
        input.accept = '.md,text/markdown';
        input.style.display = 'none';
        document.body.appendChild(input);
        input.addEventListener('change', async () => {
          const selected = input.files && input.files[0];
          if (!selected) return;
          if (selected.size > 5 * 1024 * 1024) { toast('单文件不能超过 5 MB', 'warn'); return; }
          file = { name: selected.name, content: await selected.text() };
          fileList.innerHTML = `<div class="file-row">${icon('file', 'ic ic-14')}<span>${esc(file.name)}</span><b>${fmtBytes(selected.size)}</b></div>`;
        });
        root.querySelector('#pickFile')?.addEventListener('click', () => input.click());
        root.querySelector('#dropZone')?.addEventListener('click', (event) => { if (!event.target.closest('button')) input.click(); });
        root.querySelector('#doImport')?.addEventListener('click', async () => {
          if (!file) { toast('请先选择文件', 'warn'); return; }
          const space = root.querySelector('#importSpace').value;
          const folder = root.querySelector('#importFolder').value.trim();
          const path = (folder ? folder + '/' : '') + file.name;
          const direct = root.querySelector('#importDirect').checked;
          try {
            if (direct) {
              await api.request('/v1/documents/import', { method: 'POST', body: { space, path, content: file.content, message: '人工直接导入' } });
              toast('已直接导入并提交');
            } else {
              await api.request('/v1/ingest', { method: 'POST', body: { clientId: 'manual', space, targetPath: path, baseHash: null, content: file.content, reason: '人工导入', operation: 'WRITE' } });
              toast('已提交审批，等待人工确认');
            }
            input.remove();
            closeModal();
            await loadAll();
            navigate('docs');
          } catch (error) { toast(error.message || '导入失败', 'danger'); }
        });
      }
    });
  };

  /* ---------------- 工具、日志、模型、人设、设置 ---------------- */
  openToolConfig = function (id) {
    const tool = tools.find((item) => item.id === id);
    if (!tool) return;
    const options = [
      ['read', '读取', '检索与读取正文'],
      ['write', '写入', '写入 pending 暂存区'],
      ['delete', '删除', '删除文档，需人工审批'],
      ['sql', 'SQL', '查询业务数据库，需审批'],
      ['script', '脚本', '执行本地脚本，需审批'],
      ['network', '联网', '访问外部网络'],
    ];
    openModal({
      title: `${tool.name} 权限配置`, sub: tool.kind, size: 'md',
      body: `<div class="toggle-list">${options.map(([cap, label, desc]) => `<div class="toggle-row"><div><b>${label}</b><span>${desc}</span></div><label class="switch"><input type="checkbox" data-cap="${cap}" ${tool.capsRaw.includes(cap) ? 'checked' : ''}><i></i></label></div>`).join('')}</div>
        <div class="form-row" style="margin-top:14px"><label class="field" style="margin:0"><span>每分钟限流</span><div class="input-suffix"><input type="number" id="toolRate" value="${tool.rateLimitPerMin || 120}"><em>次</em></div></label><label class="field" style="margin:0"><span>允许空间</span><select id="toolSpace">${spaces.map((space) => `<option value="${esc(space.id)}">${esc(space.name)}</option>`).join('')}</select></label></div>
        <div class="modal-note" style="margin-top:14px">${icon('shield', 'ic ic-14')}<span>删除、SQL 与脚本执行即使授权，仍会进入人工审批。</span></div>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="saveToolCaps">保存权限</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        root.querySelector('#saveToolCaps')?.addEventListener('click', async () => {
          const caps = [...root.querySelectorAll('[data-cap]:checked')].map((input) => input.dataset.cap);
          const rateLimitPerMin = Number(root.querySelector('#toolRate').value) || 120;
          try {
            await api.request(`/v1/tools/${encodeURIComponent(id)}/capabilities`, { method: 'PUT', body: { caps, rateLimitPerMin, spaces: [root.querySelector('#toolSpace').value] } });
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
      toast(`${result.ok ? '连接正常' : '连接失败'} · ${result.latencyMs} ms${result.message ? ' · ' + result.message : ''}`, result.ok ? 'ok' : 'danger');
    } catch (error) { toast(error.message || '测试失败', 'danger'); }
    finally { button.classList.remove('is-testing'); button.innerHTML = original; }
  };
  openAddToolModal = function () {
    openModal({
      title: '新增工具', sub: '通过 MCP 或 HTTP 接入，令牌只显示一次', size: 'md',
      body: `<div class="form-modal">
        <div class="form-row"><label class="field"><span>工具名称</span><input type="text" id="newToolName" placeholder="例如：Raycast"></label><label class="field"><span>接入方式</span><select id="newToolKind"><option value="MCP">MCP</option><option value="HTTP">HTTP</option></select></label></div>
        <label class="field"><span>服务端点</span><input type="text" id="newToolEndpoint" placeholder="mcp://local-tool 或 http://127.0.0.1:27123"></label>
        <label class="field"><span>说明</span><input type="text" id="newToolDesc" placeholder="可选"></label>
        <div class="modal-section-title">初始能力</div>
        <div class="cap-picker">${['read', 'write', 'delete', 'sql', 'script', 'network'].map((cap, index) => `<label class="cap-check"><input type="checkbox" data-new-cap="${cap}" ${index === 0 ? 'checked' : ''}><span>${({ read: '读取', write: '写入', delete: '删除', sql: 'SQL', script: '脚本', network: '联网' })[cap]}</span></label>`).join('')}</div>
      </div>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="createTool">创建并签发令牌</button>`,
      onMount(root) {
        root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
        root.querySelector('#createTool')?.addEventListener('click', async () => {
          const name = root.querySelector('#newToolName').value.trim();
          if (!name) { toast('请输入工具名称', 'warn'); return; }
          const caps = [...root.querySelectorAll('[data-new-cap]:checked')].map((input) => input.dataset.newCap);
          try {
            const result = await api.request('/v1/tools', { method: 'POST', body: { name, kind: root.querySelector('#newToolKind').value, endpoint: root.querySelector('#newToolEndpoint').value.trim(), description: root.querySelector('#newToolDesc').value.trim(), caps, space: spaces[0]?.id || 'personal' } });
            closeModal();
            openModal({
              title: '工具已接入', sub: '请立即保存令牌，之后只能看到掩码', size: 'sm',
              body: `<div class="modal-note">${icon('key', 'ic ic-14')}<span>明文令牌只显示这一次：</span></div><div class="boot-log" style="margin-top:10px"><div>${esc(result.key || '')}</div></div>`,
              footer: `<button type="button" class="btn primary" id="copyToolKey">复制令牌</button><button type="button" class="btn ghost" data-close>完成</button>`,
              onMount(inner) {
                inner.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
                inner.querySelector('#copyToolKey')?.addEventListener('click', () => copyText(result.key || ''));
              }
            });
            await loadAll();
          } catch (error) { toast(error.message || '创建工具失败', 'danger'); }
        });
      }
    });
  };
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
        toast('已导出变更日志');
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
    const log = logs.find((item) => String(item.id) === String(id));
    if (!log) return;
    api.request(`/v1/changes/${encodeURIComponent(id)}`).then((detail) => {
      openModal({
        title: '变更详情', sub: `${detail.action} · ${detail.target}`, size: 'lg',
        body: `<div class="modal-meta-grid"><div><span>时间</span><b>${esc(relTime(detail.createdAt))}</b></div><div><span>来源</span><b>${esc(detail.actor)}</b></div><div><span>类型</span><b>${esc(changeType(detail.type))}</b></div><div><span>提交</span><b>${esc(detail.commit || '无')}</b></div></div>
          <div class="modal-section-title">说明</div><p style="margin:0;font-size:11px;color:var(--text-2);line-height:1.6">${esc(detail.detail || '')}</p>
          ${detail.diffJson ? `<div class="modal-section-title">差异预览</div><pre class="boot-log">${esc(detail.diffJson)}</pre>` : ''}`,
        footer: `${detail.commit && ['写入', '审批'].includes(changeType(detail.type)) ? `<button type="button" class="btn ghost danger-text" id="rollbackBtn">${icon('history', 'ic ic-14')}回滚此提交</button>` : ''}<span class="spacer"></span><button type="button" class="btn ghost" data-close>关闭</button>`,
        onMount(root) {
          root.querySelectorAll('[data-close]').forEach((button) => button.addEventListener('click', closeModal));
          root.querySelector('#rollbackBtn')?.addEventListener('click', () => { closeModal(); rollbackCommit({ ...log, commit: detail.commit || log.commit, commitFull: detail.commit || log.commitFull }); });
        }
      });
    }).catch((error) => toast(error.message || '加载变更详情失败', 'danger'));
  };
  fillModelForm = function () {
    const model = models[state.selectedModel];
    if (!model) return;
    $el('#modelFormName').textContent = model.name;
    $el('#modelFormProvider').textContent = `${model.provider} · ${model.base || '未配置'}`;
    $el('#modelBase').value = model.base;
    $el('#modelKey').value = model.key;
    $el('#modelName').value = model.name;
    $el('#modelCtx').value = model.ctx;
    $el('#modelTemp').value = model.temp;
    $el('#tempVal').textContent = Number(model.temp).toFixed(1);
    $el('#modelMax').value = model.max;
    $el('#modelTimeout').value = model.timeout;
    $el('#modelUse').value = model.use;
    $el('#modelEnabled').checked = model.enabled;
    const pill = $el('#modelFormName')?.parentElement?.querySelector('.pill');
    if (pill) { pill.className = `pill ${model.status === 'ok' ? 'ok' : 'subtle'} tiny`; pill.innerHTML = `<i></i>${model.statusText}`; }
    const defaultButton = $el('#setDefaultModel');
    if (defaultButton) {
      const isDefault = model.id === state.defaultModelId;
      defaultButton.disabled = isDefault;
      defaultButton.innerHTML = `${icon('star', 'ic ic-12')}<span>${isDefault ? '当前默认' : '设为默认'}</span>`;
    }
    const hint = $el('#modelTabHint');
    if (hint) hint.textContent = `默认问答模型 · ${models.find((item) => item.id === state.defaultModelId)?.name || '未设置'}`;
    api.request(`/v1/models/${encodeURIComponent(model.id)}/stats`).then((stats) => {
      if ($el('#modelStatCalls')) $el('#modelStatCalls').textContent = String(stats.calls || 0);
      if ($el('#modelStatLatency')) $el('#modelStatLatency').textContent = String(stats.avgLatencyMs || 0);
      if ($el('#modelStatFail')) $el('#modelStatFail').textContent = String(stats.errorRate || 0);
      if ($el('#modelGpuText')) $el('#modelGpuText').textContent = stats.gpuTemp == null ? '本地推理 · GPU 不可用' : `本地推理 · GPU ${stats.gpuTemp}°C`;
    }).catch(() => { /* 统计不可用不影响配置表单 */ });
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
      language: $el('.settings-section[data-panel="general"] select')?.value || 'zh-CN',
    };
    const service = {
      logLevel: ($el('#settingLogLevel')?.value || 'info').toLowerCase(),
      autoRestart: String(Boolean($el('#settingAutoRestart')?.checked)),
    };
    const ttlText = $el('#settingJwtTtl')?.value || '1 小时';
    const jwtTtl = ttlText.includes('24') ? '86400' : ttlText.includes('8') ? '28800' : '3600';
    const auditText = $el('#settingAuditRetention')?.value || '180 天';
    const auditRetention = auditText.includes('永久') ? '0' : (auditText.replace(/[^0-9]/g, '') || '180');
    const security = {
      jwtTtl,
      auditRetention,
      requireApproval: String(Boolean($el('#settingRequireApproval')?.checked)),
      apiAccess: String(Boolean($el('#settingApiAccess')?.checked)),
    };
    const port = Number($el('#settingPort')?.value);
    if (Number.isInteger(port) && port >= 1 && port <= 65535 && port !== api.currentPort()) {
      await setPort(port);
    }
    try {
      state.remoteSettings = await api.request('/v1/settings', { method: 'PUT', body: { general, service, security } });
      const saveButton = $el('#saveSettingsBtn');
      if (saveButton) { saveButton.textContent = '保存更改'; saveButton.dataset.dirty = '0'; saveButton.classList.remove('is-dirty'); }
      toast('设置已保存');
    } catch (error) { toast(error.message || '保存设置失败', 'danger'); }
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
    const ttl = $el('#settingJwtTtl');
    if (ttl) ttl.value = String(security.jwtTtl) === '86400' ? '24 小时' : String(security.jwtTtl) === '28800' ? '8 小时' : '1 小时';
    const retention = $el('#settingAuditRetention');
    if (retention) retention.value = String(security.auditRetention) === '0' ? '永久' : String(security.auditRetention) === '90' ? '90 天' : '180 天';
    const requireApproval = $el('#settingRequireApproval');
    if (requireApproval) requireApproval.checked = String(security.requireApproval) !== 'false';
    const apiAccess = $el('#settingApiAccess');
    if (apiAccess) apiAccess.checked = String(security.apiAccess) !== 'false';
  }
  function rebind(selector, event, handler) {
    const element = document.querySelector(selector);
    if (!element) return;
    const clone = element.cloneNode(true);
    element.replaceWith(clone);
    clone.addEventListener(event, handler);
  }
  function wireStaticButtons() {
    rebind('#saveSettingsBtn', 'click', saveSettingsToServer);
    rebind('#backupBtn', 'click', async () => {
      try { const result = await api.request('/v1/system/backup', { method: 'POST', body: {} }); toast(`备份完成 · ${fmtBytes(result.bytes)}`); await loadAll(); }
      catch (error) { toast(error.message || '备份失败', 'danger'); }
    });
    rebind('#rebuildBtn', 'click', async () => {
      try { await api.request('/v1/ops/reindex', { method: 'POST', body: { space: spaces[0]?.id || 'personal', full: true } }); toast('索引重建已开始'); }
      catch (error) { toast(error.message || '重建失败', 'danger'); }
    });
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
    rebind('#saveModelBtn', 'click', async () => {
      const model = models[state.selectedModel];
      if (!model) return;
      const body = {
        name: $el('#modelName').value.trim(),
        baseUrl: $el('#modelBase').value.trim(),
        modelName: $el('#modelName').value.trim(),
        contextWindow: Number(String($el('#modelCtx').value).replace('K', '')) * 1024,
        temperature: Number($el('#modelTemp').value),
        maxTokens: Number($el('#modelMax').value),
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
  }

  /* ---------------- 通知与提示 ---------------- */
  openNotifications = function () {
    state.notifRead = true;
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
  renderDocs = function () {
    const body = $el('#docRows');
    if (!body) return;
    const filter = state.docFilter;
    let list = docs.filter((doc) => {
      if (filter.space !== 'all' && doc.spaceId !== filter.space) return false;
      if (filter.folder !== 'all' && doc.folder !== filter.folder) return false;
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
    body.innerHTML = list.length ? list.map((doc) => `<tr data-doc="${doc.id}">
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
    </tr>`).join('') : `<tr><td colspan="6"><div class="empty-mini">没有匹配的文档</div></td></tr>`;
    const count = $el('#docCount');
    if (count) count.textContent = `${list.length} 篇文档 · ${list.reduce((sum, doc) => sum + Number(doc.chunkCount || 0), 0)} 个检索块`;
    const favCount = $el('#docFavCount');
    if (favCount) favCount.textContent = String(docs.filter((doc) => doc.fav).length);
    const favButton = $el('#docFavBtn');
    if (favButton) favButton.classList.toggle('is-active', Boolean(filter.fav));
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
      .test-result.danger { color: var(--danger); }
      #loginLayer .login-hint { color: var(--text-3); }
    `;
    document.head.appendChild(style);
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
    const donutCard = $el('#donutChart')?.closest('.card');
    const donutSub = donutCard ? donutCard.querySelector('.ch-left p') : null;
    if (donutSub) donutSub.textContent = `${chunks.toLocaleString('en-US')} 个检索块`;
    const commitButton = $el('#latestCommitBtn');
    if (commitButton && overview.latestCommit) {
      const code = commitButton.querySelector('code');
      const span = commitButton.querySelector('span');
      if (code) code.textContent = overview.latestCommit.shortHash || '—';
      if (span) span.textContent = overview.latestCommit.at ? relTime(overview.latestCommit.at) : '尚未提交';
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
    const deltas = $all('.kpi-head .delta');
    deltas.forEach((node, index) => {
      if (index < 3) { node.hidden = true; return; }
      const pending = approvals.filter((item) => item.status === 'pending').length;
      node.hidden = false;
      node.textContent = pending > 0 ? '需处理' : '已处理';
      node.className = 'delta' + (pending > 0 ? ' warn' : '');
    });
    const docCount = $el('#docCount');
    if (docCount) docCount.textContent = `${docsCount} 篇文档 · ${chunks.toLocaleString('en-US')} 个检索块`;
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
  };
  const baseRenderAll = renderAll;
  renderAll = function () {
    baseRenderAll();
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
      toolsGrid.addEventListener('change', async (event) => {
        const toggle = event.target.closest('[data-tool-toggle]');
        if (!toggle) return;
        const tool = tools.find((item) => item.id === toggle.dataset.toolToggle);
        if (!tool) return;
        try {
          await api.request(`/v1/tools/${encodeURIComponent(tool.id)}`, { method: 'PATCH', body: { status: toggle.checked ? 'connected' : 'paused' } });
          toast(`${tool.name} 已${toggle.checked ? '启用' : '暂停'}`, toggle.checked ? 'ok' : 'warn');
          await loadAll();
        } catch (error) { toast(error.message || '更新工具状态失败', 'danger'); }
      });
    }
    const chatScroll = $el('#chatScroll');
    if (chatScroll) {
      chatScroll.addEventListener('click', (event) => {
        if (event.target.closest('[data-cite-num]')) openSourcesModal('citations');
      });
    }
    const chatMode = $el('#chatMode');
    if (chatMode) {
      state.chatMode = 'kb';
      chatMode.querySelectorAll('button').forEach((button) => button.classList.toggle('is-active', button.dataset.mode === 'kb'));
      chatMode.addEventListener('click', (event) => {
        const button = event.target.closest('button');
        if (!button) return;
        state.chatMode = button.dataset.mode;
        if (button.dataset.mode === 'web') toast('联网兜底暂未开放，本次使用知识库检索', 'warn');
        if (button.dataset.mode === 'mix') toast('混合检索需要向量模型；未就绪时会拒答', 'warn');
      });
    }
    document.querySelectorAll('.table-foot .pager').forEach((pager) => { pager.hidden = true; });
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

  /* ---------------- 初始化 ---------------- */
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

  async function bootstrap() {
    injectStyles();
    try { sessionStorage.removeItem('aice-authed'); } catch (error) { /* 清除原型演示登录态 */ }
    try { sessionStorage.removeItem('aice.token'); } catch (error) { /* 会话令牌由 api 层管理 */ }
    state.loggedIn = false;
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
    if (native) {
      try {
        const status = await api.invoke('local_status');
        api.setPort(status.port || 1008);
        applyService(status, null);
        if (!status.configured) { showSetupWizard(status); return; }
        if (status.phase !== 'ready') {
          showLogin(status.message || '服务未启动，正在尝试启动…', false, status.username);
          setServiceButton(true);
          try { await api.invoke('start_local'); } catch (error) { /* 启动失败由等待结果提示 */ }
          const ready = await waitForReady();
          if (ready) { showLogin('本地服务已就绪', true, ready.username); }
          else {
            setLoginStatus('本地服务启动失败，请点击“启动本地服务”重试', false);
            setServiceButton(true);
          }
          return;
        }
        showLogin('本地服务已就绪', true, status.username);
      } catch (error) {
        showLogin(error.message || '无法读取本机服务状态', false);
        setServiceButton(true);
        return;
      }
    } else {
      applyService({ phase: 'ready', port: api.currentPort() }, null);
      showLogin('浏览器预览：请确认网关已启动', true);
    }
    if (api.getToken()) {
      try {
        const me = await api.request('/v1/auth/me');
        await enterApp(me);
        return;
      } catch (error) { api.clearToken(); }
    }
  }
  function wireWindowControls() {
    const controls = $el('.win-controls');
    if (!native) { controls?.remove(); return; }
    if (!controls) return;
    if (controls.parentElement !== document.body) document.body.appendChild(controls); // 提升到登录遮罩之上
    controls.querySelectorAll('.win-btn').forEach((button) => {
      button.addEventListener('click', async () => {
        const action = button.dataset.win;
        try {
          if (action === 'min') await api.invoke('window_minimize');
          else if (action === 'max') {
            await api.invoke('window_toggle_maximize');
            $el('.app-window')?.classList.toggle('is-maximized');
          } else if (action === 'close') await api.invoke('window_close');
        } catch (error) { toast(error.message || '窗口操作失败', 'danger'); }
      });
    });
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

  document.addEventListener('DOMContentLoaded', () => {
    wireStaticButtons();
    wireExtraDelegates();
    wireWindowControls();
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