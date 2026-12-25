/* Aice 前端 API 客户端：统一鉴权、JSON、SSE 与 Tauri 命令。 */
(function () {
  'use strict';
  const TOKEN_KEY = 'aice.token';
  const PORT_KEY = 'aice.port';
  const queryPort = new URLSearchParams(location.search).get('port');
  if (queryPort && /^\d{1,5}$/.test(queryPort)) localStorage.setItem(PORT_KEY, queryPort);
  let base = 'http://127.0.0.1:' + (queryPort || localStorage.getItem(PORT_KEY) || '1008');
  let token = sessionStorage.getItem(TOKEN_KEY) || localStorage.getItem(TOKEN_KEY) || '';

  function setPort(port) {
    const value = Number(port);
    if (!Number.isInteger(value) || value < 1 || value > 65535) return;
    base = 'http://127.0.0.1:' + value;
    localStorage.setItem(PORT_KEY, String(value));
  }
  function currentPort() { return Number(base.split(':').pop()); }
  function getBase() { return base; }
  function getToken() { return token; }
  function setToken(value, persist) {
    token = value || '';
    sessionStorage.removeItem(TOKEN_KEY);
    localStorage.removeItem(TOKEN_KEY);
    if (token) (persist ? localStorage : sessionStorage).setItem(TOKEN_KEY, token);
  }
  function clearToken() { token = ''; sessionStorage.removeItem(TOKEN_KEY); localStorage.removeItem(TOKEN_KEY); }

  async function request(path, options = {}) {
    const headers = Object.assign({ 'Accept': 'application/json' }, options.headers || {});
    if (options.body !== undefined && !(options.body instanceof FormData)) headers['Content-Type'] = 'application/json';
    if (token) headers['Authorization'] = 'Bearer ' + token;
    let response;
    try {
      response = await fetch(base + path, {
        method: options.method || 'GET',
        headers,
        body: options.body === undefined ? undefined : (options.body instanceof FormData ? options.body : JSON.stringify(options.body)),
        signal: options.signal,
        redirect: 'error',
        credentials: 'omit',
        cache: 'no-store',
      });
    } catch (error) {
      if (error?.name === 'AbortError') throw error;
      const failure = new Error('无法连接本地服务，请确认服务正在运行'); // 浏览器原生的 Failed to fetch 对用户不可读
      failure.cause = error;
      throw failure;
    }
    const text = await response.text();
    let payload = null;
    try { payload = text ? JSON.parse(text) : null; } catch (error) { payload = null; }
    if (!response.ok) {
      if (response.status === 401) { clearToken(); if (window.AiceBridge && window.AiceBridge.onUnauthorized) window.AiceBridge.onUnauthorized(); }
      const message = payload && payload.message ? payload.message : ('请求失败：HTTP ' + response.status);
      const failure = new Error(message);
      failure.status = response.status;
      failure.code = payload && payload.code;
      throw failure;
    }
    return payload ? payload.data : null;
  }

  async function chatStream(payload, handlers = {}) {
    const response = await fetch(base + '/v1/chat', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'Accept': 'text/event-stream', ...(token ? { 'Authorization': 'Bearer ' + token } : {}) },
      body: JSON.stringify(payload),
      signal: handlers.signal,
      redirect: 'error',
      credentials: 'omit',
      cache: 'no-store',
    });
    if (!response.ok) {
      const text = await response.text();
      let message = '请求失败：HTTP ' + response.status;
      let code = null;
      try { const parsed = JSON.parse(text); if (parsed && parsed.message) message = parsed.message; if (parsed && parsed.code) code = parsed.code; } catch (error) { /* 保留默认错误 */ }
      const failure = new Error(message);
      failure.status = response.status; // 供界面区分会话失效与网络失败
      failure.code = code;
      throw failure;
    }
    const reader = response.body.getReader();
    const decoder = new TextDecoder('utf-8', { fatal: true });
    let buffer = '';
    let event = 'message';
    let data = [];
    function emit() {
      if (data.length && handlers.onEvent) handlers.onEvent(event, data.join('\n'));
      event = 'message';
      data = [];
    }
    function line(text) {
      if (text === '') { emit(); return; }
      if (text.startsWith(':')) return;
      const colon = text.indexOf(':');
      const field = colon < 0 ? text : text.slice(0, colon);
      let value = colon < 0 ? '' : text.slice(colon + 1);
      if (value.startsWith(' ')) value = value.slice(1);
      if (field === 'event') event = value || 'message';
      if (field === 'data') data.push(value);
    }
    for (;;) {
      const chunk = await reader.read();
      if (chunk.done) break;
      buffer += decoder.decode(chunk.value, { stream: true });
      let start = 0;
      for (let index = 0; index < buffer.length; index += 1) {
        const char = buffer[index];
        if (char !== '\r' && char !== '\n') continue;
        if (char === '\r' && index === buffer.length - 1) break;
        line(buffer.slice(start, index));
        if (char === '\r' && buffer[index + 1] === '\n') index += 1;
        start = index + 1;
      }
      buffer = buffer.slice(start);
      if (buffer.length > 2 * 1024 * 1024) throw new Error('回答数据过大，请缩小问题范围');
    }
    buffer += decoder.decode();
    if (buffer.length) line(buffer);
    emit();
  }

  function invoke(command, args) {
    if (typeof window.__TAURI_INTERNALS__?.invoke !== 'function') return Promise.reject(new Error('当前环境不支持桌面命令'));
    return window.__TAURI_INTERNALS__.invoke(command, args).catch((error) => {
      if (error instanceof Error) throw error;
      const failure = new Error(typeof error === 'string' ? error : (error?.message || '桌面命令执行失败'));
      failure.cause = error;
      throw failure;
    });
  }

  window.AiceAPI = { request, chatStream, invoke, setPort, currentPort, getBase, getToken, setToken, clearToken };
})();
