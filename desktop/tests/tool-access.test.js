import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

const source = readFileSync(new URL('../src/tool-access.js', import.meta.url), 'utf8');
const sandbox = { window: {} };
vm.runInNewContext(source, sandbox, { filename: 'tool-access.js' });
const access = sandbox.window.AiceToolAccess;
const plain = (value) => JSON.parse(JSON.stringify(value));

test('MCP 端点规范化补全路径并收敛重复斜杠', () => {
  assert.equal(access.normalizeMcpUrl('http://127.0.0.1:1008'), 'http://127.0.0.1:1008/mcp');
  assert.equal(access.normalizeMcpUrl('http://127.0.0.1:1008/'), 'http://127.0.0.1:1008/mcp');
  assert.equal(access.normalizeMcpUrl(' http://127.0.0.1:1008/mcp/ '), 'http://127.0.0.1:1008/mcp');
  assert.equal(access.normalizeMcpUrl(''), '');
});

test('两种请求头生成等价凭据且空令牌保留占位符', () => {
  assert.deepEqual(plain(access.authHeader('x-api-key', 'ak_demo')), { 'X-API-Key': 'ak_demo' });
  assert.deepEqual(plain(access.authHeader('bearer', 'ak_demo')), { Authorization: 'Bearer ak_demo' });
  assert.deepEqual(plain(access.authHeader('bearer', '')), { Authorization: 'Bearer ' + access.API_KEY_PLACEHOLDER });
  assert.deepEqual(plain(access.authHeader('unknown', 'ak_demo')), { 'X-API-Key': 'ak_demo' });
});

test('生成的 MCP 配置使用 Streamable HTTP 与可替换令牌', () => {
  const config = access.buildMcpConfig({ name: 'DSH-Agent', url: 'http://127.0.0.1:1008', token: 'ak_demo' });
  assert.deepEqual(plain(config), {
    mcpServers: {
      'DSH-Agent': {
        type: 'streamable-http',
        url: 'http://127.0.0.1:1008/mcp',
        headers: { 'X-API-Key': 'ak_demo' },
      },
    },
  });
  const parsed = JSON.parse(access.stringifyConfig({ name: 'aice', url: 'http://127.0.0.1:1008', token: '' }));
  assert.equal(parsed.mcpServers.aice.headers['X-API-Key'], access.API_KEY_PLACEHOLDER);
  assert.equal(Object.keys(access.buildMcpConfig({ name: '非法 名称', url: '', token: '' }).mcpServers)[0], 'aice');
});

test('客户端接入配置提供请求头、Bearer 与 cURL 三种方式', () => {
  const variants = access.buildClientConfigs({ name: 'aice', url: 'http://127.0.0.1:1008/mcp', token: 'ak_demo' });
  assert.deepEqual(plain(variants.map((item) => item.id)), ['json-header', 'json-bearer', 'curl']);
  assert.match(variants[0].content, /X-API-Key/);
  assert.match(variants[1].content, /Authorization/);
  assert.match(variants[1].content, /Bearer ak_demo/);
  assert.match(variants[2].content, /curl -X POST/);
  assert.match(variants[2].content, /initialize/);
  for (const variant of variants) assert.ok(variant.label && variant.description);
});

test('接入方式分类计数与端点选择保持真实工具类型', () => {
  const tools = [
    { kind: 'MCP', endpoint: 'mcp://local' },
    { kind: 'MCP', endpoint: 'mcp://local' },
    { kind: 'HTTP', endpoint: 'http://127.0.0.1:27123' },
  ];
  assert.deepEqual(plain(access.countAccessModes(tools)), { mcp: 2, http: 1 });
  assert.equal(access.accessCategory(tools[0]), 'MCP · Streamable HTTP');
  assert.equal(access.accessCategory(tools[2]), 'HTTP · 外部服务端点');
  assert.equal(access.endpointForTool(tools[0], 'http://127.0.0.1:1008/mcp'), 'http://127.0.0.1:1008/mcp');
  assert.equal(access.endpointForTool(tools[2], 'http://127.0.0.1:1008/mcp'), 'http://127.0.0.1:27123');
  assert.match(access.authHint(tools[0]), /X-API-Key/);
  assert.match(access.authHint(tools[2]), /GET/);
});

test('按空间权限草稿回显显式授权，旧单空间令牌不扩大范围', () => {
  const spaces = [{ id: 'personal', name: '个人' }, { id: 'other', name: '其他' }, { id: 'later', name: '新空间' }];
  const explicit = access.permissionDraft({
    space: '*',
    capsRaw: ['read', 'write', 'delete'],
    spacePermissions: [
      { space: 'personal', caps: ['delete', 'read'] },
      { space: 'other', caps: ['write'] },
    ],
  }, spaces);
  assert.deepEqual(plain(explicit), [
    { space: 'personal', caps: ['delete', 'read'] },
    { space: 'other', caps: ['write'] },
    { space: 'later', caps: [] },
  ]);
  const legacy = access.permissionDraft({ space: 'personal', capsRaw: ['read'] }, spaces);
  assert.deepEqual(plain(legacy), [
    { space: 'personal', caps: ['read'] },
    { space: 'other', caps: [] },
    { space: 'later', caps: [] },
  ]);
});

test('收集空间权限时过滤空授权、未知能力与通配空间', () => {
  const collected = access.collectSpacePermissions([
    { space: 'personal', caps: ['read', 'delete', 'delete', 'sql'] },
    { space: 'other', caps: ['write'] },
    { space: 'empty', caps: [] },
    { space: '*', caps: ['read'] },
  ]);
  assert.deepEqual(plain(collected), [
    { space: 'personal', caps: ['read', 'delete'] },
    { space: 'other', caps: ['write'] },
  ]);
  assert.equal(access.describeSpacePermissions(collected, [{ id: 'personal', name: '个人' }, { id: 'other', name: '其他' }]), '个人：读取、删除；其他：写入');
  assert.equal(access.describeSpacePermissions([], []), '无');
});
