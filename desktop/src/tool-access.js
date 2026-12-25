/* 工具接入的纯函数：分类、端点与客户端配置生成。 */
(function (root) {
  'use strict';

  const MCP_ENDPOINT_PATH = '/mcp';
  const API_KEY_PLACEHOLDER = '<工具令牌>';
  const AUTH_HEADERS = Object.freeze({
    'x-api-key': 'X-API-Key',
    bearer: 'Authorization'
  });

  function text(value) {
    return value == null ? '' : String(value).trim();
  }

  function safeName(value) {
    const name = text(value);
    return /^[A-Za-z0-9_-]{1,64}$/.test(name) ? name : 'aice';
  }

  function normalizeMcpUrl(value) {
    let url = text(value);
    if (!url) return '';
    url = url.replace(/\/+$/, '');
    if (!/\/mcp$/i.test(url)) url += MCP_ENDPOINT_PATH;
    return url;
  }

  function authHeader(auth, token) {
    const credential = text(token) || API_KEY_PLACEHOLDER;
    const mode = AUTH_HEADERS[auth] ? auth : 'x-api-key';
    return mode === 'bearer'
      ? { Authorization: 'Bearer ' + credential }
      : { 'X-API-Key': credential };
  }

  function buildServerEntry(options) {
    const config = options && typeof options === 'object' ? options : {};
    const url = normalizeMcpUrl(config.url);
    const auth = AUTH_HEADERS[config.auth] ? config.auth : 'x-api-key';
    const entry = {
      type: 'streamable-http',
      url,
      headers: authHeader(auth, config.token)
    };
    return { name: safeName(config.name), key: safeName(config.name), entry };
  }

  function buildMcpConfig(options) {
    const server = buildServerEntry(options);
    const servers = {};
    servers[server.name] = server.entry;
    return { mcpServers: servers };
  }

  function stringifyConfig(options) {
    return JSON.stringify(buildMcpConfig(options), null, 2);
  }

  function buildInitializePayload() {
    return JSON.stringify({
      jsonrpc: '2.0',
      id: 1,
      method: 'initialize',
      params: {
        protocolVersion: '2024-11-05',
        capabilities: {},
        clientInfo: { name: 'aice-connection-check', version: '1' }
      }
    });
  }

  function buildCurl(options) {
    const config = options && typeof options === 'object' ? options : {};
    const url = normalizeMcpUrl(config.url);
    const auth = AUTH_HEADERS[config.auth] ? config.auth : 'x-api-key';
    const header = authHeader(auth, config.token);
    const headerName = Object.keys(header)[0];
    return [
      'curl -X POST ' + JSON.stringify(url),
      '  -H "Content-Type: application/json"',
      '  -H "' + headerName + ': ' + header[headerName] + '"',
      '  -d ' + JSON.stringify(buildInitializePayload())
    ].join(' \\\n');
  }

  function buildClientConfigs(options) {
    const config = options && typeof options === 'object' ? options : {};
    return [
      {
        id: 'json-header',
        label: 'JSON · X-API-Key',
        description: '推荐：Streamable HTTP 端点配合请求头认证',
        language: 'json',
        content: stringifyConfig({ ...config, auth: 'x-api-key' })
      },
      {
        id: 'json-bearer',
        label: 'JSON · Bearer',
        description: '兼容只提供 Authorization 字段的客户端',
        language: 'json',
        content: stringifyConfig({ ...config, auth: 'bearer' })
      },
      {
        id: 'curl',
        label: 'cURL · 初始化探测',
        description: '直接验证 MCP initialize 是否可达',
        language: 'bash',
        content: buildCurl({ ...config, auth: 'x-api-key' })
      }
    ];
  }

  function accessCategory(tool) {
    if (!tool || typeof tool !== 'object') return '未知接入';
    return text(tool.kind).toUpperCase() === 'HTTP' ? 'HTTP · 外部服务端点' : 'MCP · Streamable HTTP';
  }

  function countAccessModes(tools) {
    const list = Array.isArray(tools) ? tools : [];
    return list.reduce((counts, tool) => {
      const key = text(tool && tool.kind).toUpperCase() === 'HTTP' ? 'http' : 'mcp';
      counts[key] += 1;
      return counts;
    }, { mcp: 0, http: 0 });
  }

  function endpointForTool(tool, fallbackUrl) {
    if (!tool || typeof tool !== 'object') return text(fallbackUrl);
    const endpoint = text(tool.endpoint);
    if (text(tool.kind).toUpperCase() === 'HTTP' || endpoint.startsWith('http')) return endpoint;
    return normalizeMcpUrl(fallbackUrl);
  }

  function authHint(tool) {
    return text(tool && tool.kind).toUpperCase() === 'HTTP'
      ? 'Aice 发送 GET 探测；上游可要求凭据'
      : '客户端使用 X-API-Key 或 Authorization: Bearer';
  }

  const PERMISSION_CAPS = Object.freeze(['read', 'write', 'delete']);
  const PERMISSION_LABELS = Object.freeze({ read: '读取', write: '写入', delete: '删除' });

  function normalizePermissionCaps(value) { // 逐空间权限只接受三种已知能力并去重
    if (!Array.isArray(value)) return [];
    return [...new Set(value.map((item) => text(item).toLowerCase()).filter((item) => PERMISSION_CAPS.includes(item)))];
  }

  function permissionDraft(tool, spaces) { // 新格式直接回显；旧单空间令牌转换为当前空间的等价草稿
    const available = Array.isArray(spaces) ? spaces.filter((space) => space && text(space.id)) : [];
    const explicit = new Map();
    if (tool && Array.isArray(tool.spacePermissions)) {
      tool.spacePermissions.forEach((item) => {
        if (item && text(item.space)) explicit.set(text(item.space), normalizePermissionCaps(item.caps));
      });
    }
    const legacyCaps = normalizePermissionCaps(tool && (tool.capsRaw || tool.caps));
    const bound = text(tool && tool.space) || 'personal';
    const hasExplicit = explicit.size > 0; // 一旦使用允许列表，新空间不能被旧通配符自动放行
    return available.map((space) => {
      const id = text(space.id);
      if (explicit.has(id)) return { space: id, caps: explicit.get(id) };
      if (!hasExplicit && (bound === '*' || bound === id)) return { space: id, caps: legacyCaps.slice() };
      return { space: id, caps: [] };
    });
  }

  function collectSpacePermissions(rows) { // 只发送非空空间授权，空空间表示不授权
    if (!Array.isArray(rows)) return [];
    const merged = new Map();
    rows.forEach((row) => {
      const space = text(row && row.space);
      if (!space || space === '*') return;
      const caps = normalizePermissionCaps(row && row.caps);
      if (!caps.length) return;
      const existing = merged.get(space) || [];
      merged.set(space, [...new Set([...existing, ...caps])]);
    });
    return [...merged.entries()].map(([space, caps]) => ({ space, caps }));
  }

  function describeSpacePermissions(permissions, spaces) { // 界面摘要始终按空间分别展示能力
    if (!Array.isArray(permissions) || !permissions.length) return '无';
    const names = new Map((Array.isArray(spaces) ? spaces : []).map((space) => [text(space && space.id), text(space && space.name)]));
    const rows = collectSpacePermissions(permissions);
    return rows.map((item) => `${names.get(item.space) || item.space}：${item.caps.map((cap) => PERMISSION_LABELS[cap] || cap).join('、')}`).join('；') || '无';
  }

  const exported = {
    API_KEY_PLACEHOLDER,
    AUTH_HEADERS,
    normalizeMcpUrl,
    authHeader,
    buildServerEntry,
    buildMcpConfig,
    stringifyConfig,
    buildClientConfigs,
    buildCurl,
    accessCategory,
    countAccessModes,
    endpointForTool,
    authHint,
    PERMISSION_CAPS,
    normalizePermissionCaps,
    permissionDraft,
    collectSpacePermissions,
    describeSpacePermissions
  };

  if (typeof module === 'object' && module && module.exports) module.exports = exported;
  if (root) root.AiceToolAccess = exported;
})(typeof window !== 'undefined' ? window : globalThis);
