/* ============================================================
   Aice — DS 版原型交互
   ============================================================ */
'use strict';

const $ = (sel, root = document) => root.querySelector(sel);
const $$ = (sel, root = document) => Array.from(root.querySelectorAll(sel));

/* ---------------- 基础数据 ---------------- */
const state = {
  view: 'home',
  theme: 'light',
  accent: 'blue',
  sideCollapsed: false,
  motion: 'full',
  density: 'comfortable',
  loggedIn: false,
  service: {
    running: true,
    starting: false,
    port: 1008,
    appliedPort: 1008,
    pending: false,
    startedAt: Date.now(),
    pid: 0,
    memory: '—',
    latency: '—',
    rpm: 0
  },
  trendDays: 14,
  trendMetric: 'calls',
  currentConv: 'c1',
  chatGenerating: false,
  chatTimer: null,
  docFilter: { space: 'all', folder: 'all', status: 'all', q: '', sort: 'updated', fav: false, includeIndex: false },
  approvalFilter: 'pending',
  selectedApprovals: new Set(),
  logFilter: { q: '', actor: 'all', type: 'all', range: 'today' },
  toolTokenVisible: false,
  modelTab: 'access',
  selectedModel: 0,
  defaultModelId: 'm1',
  settingsSection: 'general',
  notifRead: false,
  paletteRecents: []
};

const VIEW_META = {
  home: { title: '概览', sub: '服务与知识库状态' },
  chat: { title: '问答', sub: '基于本地知识的可溯源回答' },
  docs: { title: '文档', sub: 'Markdown 记忆树与索引' },
  approvals: { title: '审批', sub: '外部写入与高风险操作' },
  tools: { title: '接入', sub: 'MCP 客户端与能力授权' },
  toolbox: { title: '工具', sub: '应用提供的工具与规则文本' },
  logs: { title: '日志', sub: '完整审计与版本记录' },
  models: { title: '模型', sub: '问答模型接入与回答风格' },
  settings: { title: '设置', sub: '应用与服务偏好' }
};

const TREND_DATA = {
  7: [21, 26, 24, 30, 28, 34, 37],
  14: [18, 22, 21, 26, 24, 31, 28, 33, 30, 35, 32, 38, 34, 37],
  30: [12, 15, 13, 18, 16, 21, 19, 24, 22, 27, 23, 29, 26, 31, 27, 33, 30, 36, 32, 38, 34, 31, 36, 33, 39, 35, 41, 38, 43, 37]
};

const conversations = [
  {
    id: 'c1', group: '今天', title: 'RAG 检索与索引策略', preview: '外部写入为什么要先进入 pending？', time: '10:24',
    messages: [
      { role: 'user', text: '外部 AI 工具写记忆树时，为什么要先进入 pending？' },
      {
        role: 'assistant',
        html: `<p>外部写入不会直接改正文，而是先落到 <code>pending/</code> 暂存区；审批通过后由网关串行提交到 Git，并触发 FTS 与向量索引的增量同步。<button type="button" class="cite" data-cite-doc="d5">1</button><button type="button" class="cite" data-cite-doc="d1">2</button></p><ul><li>正文始终可追溯，失败可回滚；</li><li>索引只在提交成功后更新，不会读到半成品。</li></ul>`,
        sources: 3, meta: '检索 8 块 · 1.6s'
      },
      { role: 'user', text: '删除操作也走同一流程吗？' },
      {
        role: 'assistant',
        html: `<p>是。删除属于高风险能力，即使工具已授权，也需要人工审批；提交失败时保留原文件并撤销本次提交。<button type="button" class="cite" data-cite-doc="d5">3</button></p>`,
        sources: 2, meta: '检索 5 块 · 1.2s',
        followUps: ['高风险审批需要几个人复核？', '提交失败会怎么回滚？']
      }
    ]
  },
  {
    id: 'c2', group: '今天', title: '切片为什么按标题层级', preview: '标题路径会影响召回质量吗？', time: '09:42',
    messages: [
      { role: 'user', text: '为什么文档切片要保留标题层级？' },
      {
        role: 'assistant',
        html: `<p>标题路径是低成本的语义边界。切片携带 <code>h1/h2</code> 路径后，召回时能区分同名章节，回答也能定位到原文行号。<button type="button" class="cite" data-cite-doc="d3">1</button></p><p>当前按 512 token 重叠窗口切分，并保留完整代码块。</p>`,
        sources: 1, meta: '检索 4 块 · 1.1s'
      }
    ]
  },
  {
    id: 'c3', group: '今天', title: 'API Key 权限与限流', preview: '每个 Key 独立令牌桶', time: '08:16',
    messages: [
      { role: 'user', text: 'API Key 的读写权限是怎么限制的？' },
      {
        role: 'assistant',
        html: `<p>每个 Key 绑定 read / write 权限和空间目录白名单，限流使用独立令牌桶；超限返回 <code>429</code> 并带 <code>Retry-After</code>。<button type="button" class="cite" data-cite-doc="d2">1</button></p>`,
        sources: 2, meta: '检索 6 块 · 1.4s'
      }
    ]
  },
  {
    id: 'c4', group: '昨天', title: '第 4 周检索指标复盘', preview: 'FTS、Vector、RRF 三路结果对比', time: '昨天',
    messages: [
      { role: 'user', text: '三种检索模式各有什么取舍？' },
      {
        role: 'assistant',
        html: `<p>FTS 快且可解释，向量召回语义相近内容，RRF 融合后整体更稳。当前默认使用混合模式，空检索时直接拒答。<button type="button" class="cite" data-cite-doc="d9">1</button></p>`,
        sources: 1, meta: '检索 7 块 · 1.5s'
      }
    ]
  }
];

const docs = [
  {
    id: 'd1', title: 'AGENTS.md 导航契约', path: '个人 / 规范 / AGENTS.md', space: '个人', folder: '规范',
    tags: ['规范', '导航'], updated: '10 分钟前', status: '已索引', size: '8 KB', ver: 'v6',
    body: `<h1>AGENTS.md 导航契约</h1><blockquote>任何 AI 工具进入记忆树前，先读本文件。</blockquote><h2>目录约定</h2><ul><li><code>personal/</code> — 个人长期记忆</li><li><code>work/</code> — 工作与项目资料</li><li><code>pending/</code> — 外部写入暂存区</li></ul><h2>写入规则</h2><p>外部工具不直接改正文。写入请求先落到 <code>pending/</code>，由人工在审批页确认后提交。</p><h2>索引规则</h2><p>提交成功后只重切变化文档，并持久排队同步 FTS 与向量索引。</p>`
  },
  {
    id: 'd2', title: 'API Key 权限与限流设计', path: '工作 / 网关 / ApiKey.md', space: '工作', folder: '网关',
    tags: ['网关', '权限'], updated: '32 分钟前', status: '已索引', size: '12 KB', ver: 'v4',
    body: `<h1>API Key 权限与限流设计</h1><p>每个 Key 绑定权限范围、空间白名单和独立令牌桶。</p><h2>权限模型</h2><ul><li><code>read</code> — 检索与读取正文</li><li><code>write</code> — 写入 pending 暂存区</li></ul><h2>限流</h2><p>每个 Key 独立计数，超限返回 HTTP 429 与 Retry-After。明文密钥仅在创建时返回一次，库内保存 SHA256。</p><h2>审计</h2><p>查询与写入都异步记录，支持时间区间过滤。</p>`
  },
  {
    id: 'd3', title: '文档解析与切片规范', path: '工作 / 网关 / 解析规范.md', space: '工作', folder: '网关',
    tags: ['检索', '切片'], updated: '1 小时前', status: '已索引', size: '18 KB', ver: 'v3',
    body: `<h1>文档解析与切片规范</h1><h2>解析顺序</h2><p>先解析 frontmatter，再按 h1 / h2 标题建立章节路径，记录源文件行号。</p><h2>切片窗口</h2><ul><li>窗口 512 token，重叠 64 token</li><li>完整代码块不跨切片切断</li><li>每个切片保留标题路径与源定位</li></ul><h2>中文检索</h2><p>SQLite FTS5 trigram 支持中文子串检索；空检索直接拒答，不允许模型自由发挥。</p>`
  },
  {
    id: 'd4', title: 'RAG 提示词与引用校验', path: '工作 / 网关 / RAG.md', space: '工作', folder: '网关',
    tags: ['RAG', '提示词'], updated: '2 小时前', status: '已索引', size: '15 KB', ver: 'v2',
    body: `<h1>RAG 提示词与引用校验</h1><p>回答只允许基于检索证据，引用编号必须能回到原文切片。</p><h2>生成约束</h2><ul><li>空检索直接拒答</li><li>引用终验失败时撤销暂态回答</li><li>最近六轮对话作为上下文</li></ul><h2>输出格式</h2><p>先给结论，再给证据；不编造来源，不合并引用。</p>`
  },
  {
    id: 'd5', title: '外部写入审批流程', path: '个人 / 规范 / 审批.md', space: '个人', folder: '规范',
    tags: ['审批', '安全'], updated: '今天 09:12', status: '已索引', size: '7 KB', ver: 'v5',
    body: `<h1>外部写入审批流程</h1><blockquote>外部 AI 工具不许直接改记忆树正文。</blockquote><h2>流程</h2><ul><li>工具写入 <code>pending/</code>，生成差异快照</li><li>人工在审批页查看 diff 并批准或拒绝</li><li>批准后串行提交 Git，基线冲突不覆盖</li><li>提交成功后增量同步索引</li></ul><h2>高风险能力</h2><p>删除、SQL、脚本执行始终需要人工审批，失败时保留原文件并补偿。</p>`
  },
  {
    id: 'd6', title: '2026-10 产品评审纪要', path: '工作 / 会议 / 评审.md', space: '工作', folder: '会议',
    tags: ['会议'], updated: '昨天', status: '已索引', size: '22 KB', ver: 'v1',
    body: `<h1>2026-10 产品评审纪要</h1><h2>结论</h2><ul><li>问答默认走混合检索，引用必须可回溯</li><li>工具接入统一走 MCP，能力逐项授权</li><li>首页只保留服务、状态和趋势</li></ul><h2>待办</h2><p>补充模型降级策略；整理审批拒绝原因枚举。</p>`
  },
  {
    id: 'd7', title: '模型能力与版本对照', path: '资料 / 手册 / 模型矩阵.md', space: '资料', folder: '手册',
    tags: ['模型'], updated: '昨天', status: '已索引', size: '9 KB', ver: 'v2',
    body: `<h1>模型能力与版本对照</h1><table><thead><tr><th>模型</th><th>上下文</th><th>本地</th></tr></thead><tbody><tr><td>Qwen2.5-14B</td><td>32K</td><td>是</td></tr><tr><td>DeepSeek-V3</td><td>64K</td><td>否</td></tr><tr><td>GPT-4o</td><td>128K</td><td>否</td></tr></tbody></table><p>默认问答模型优先本地推理，云端模型仅在手动切换后使用。</p>`
  },
  {
    id: 'd8', title: '部署与端口配置', path: '工作 / 网关 / 部署.md', space: '工作', folder: '网关',
    tags: ['部署'], updated: '2 天前', status: '已索引', size: '14 KB', ver: 'v7',
    body: `<h1>部署与端口配置</h1><h2>默认端口</h2><p>网关只监听回环地址，默认 1008；修改端口后需要重启服务，原账号与数据不变。</p><h2>目录</h2><ul><li>正文 <code>memory-vault/</code></li><li>业务库 <code>runtime/gateway/</code></li><li>索引 <code>runtime/index/</code></li></ul><h2>启动</h2><p>双击 Aice.exe，按向导完成管理员和端口设置后启动。</p>`
  },
  {
    id: 'd9', title: '第 4 周检索指标复盘', path: '个人 / 项目 / 周复盘.md', space: '个人', folder: '项目',
    tags: ['复盘', '检索'], updated: '3 天前', status: '待索引', size: '11 KB', ver: 'v1',
    body: `<h1>第 4 周检索指标复盘</h1><h2>结果</h2><ul><li>FTS 命中率 86%，延迟最低</li><li>Vector 语义召回更好，偶有漂移</li><li>RRF 融合后整体最稳定</li></ul><h2>下一周</h2><p>补充中文评测集，观察引用终验失败率。</p>`
  },
  {
    id: 'd10', title: 'MCP 工具接入指南', path: '资料 / 手册 / MCP.md', space: '资料', folder: '手册',
    tags: ['MCP', '工具'], updated: '4 天前', status: '已索引', size: '16 KB', ver: 'v3',
    body: `<h1>MCP 工具接入指南</h1><p>MCP 端点统一为 <code>http://127.0.0.1:1008/mcp</code>，每个客户端独立签发令牌。</p><h2>能力授权</h2><ul><li>默认只读</li><li>写入、删除、SQL、脚本执行逐项开启</li><li>高风险能力始终进入人工审批</li></ul><h2>限流</h2><p>每个工具独立令牌桶，默认每分钟 120 次。</p>`
  },
  {
    id: 'd11', title: '个人知识库命名约定', path: '个人 / 规范 / 命名.md', space: '个人', folder: '规范',
    tags: ['规范'], updated: '5 天前', status: '已索引', size: '5 KB', ver: 'v2',
    body: `<h1>个人知识库命名约定</h1><ul><li>文件名使用中文短标题</li><li>目录不超过两层</li><li>一篇文档一个主题</li><li>日期统一 YYYY-MM-DD</li></ul>`
  },
  {
    id: 'd12', title: '权限模型与审批边界', path: '个人 / 规范 / 权限.md', space: '个人', folder: '规范',
    tags: ['权限', '审批'], updated: '6 天前', status: '已索引', size: '7 KB', ver: 'v2',
    body: `<h1>权限模型与审批边界</h1><p>外部工具采用「工具 × 能力」的最小权限模型。</p><h2>能力分级</h2><ul><li>低风险：读取、检索</li><li>中风险：写入、新增</li><li>高风险：删除、SQL、脚本执行</li></ul><p>中高风险统一进入审批队列，结果写入变更日志并保留 180 天。</p>`
  }
];

const favoriteDocs = new Set(['d1', 'd5', 'd7']);
docs.forEach((d) => { d.fav = favoriteDocs.has(d.id); });

const approvals = [
  {
    id: 'a1', title: '更新「API Key 权限与限流设计」', source: 'Cursor', sourceType: 'cursor',
    file: '工作/网关/ApiKey.md', op: '写入', risk: 'mid', riskText: '中风险', time: '12 分钟前', status: 'pending',
    reason: '补充每个 Key 独立令牌桶、429 与 Retry-After 说明。', add: 12, del: 3, commit: '',
    diff: [
      { t: 'hunk', text: '@@ -18,6 +18,15 @@' },
      { t: 'ctx', text: ' ## 限流' },
      { t: 'ctx', text: ' 每个 Key 独立计数。' },
      { t: 'add', text: '+### 令牌桶' },
      { t: 'add', text: '+每个 Key 独立令牌桶，默认容量 120，按分钟补充。' },
      { t: 'add', text: '+超限返回 HTTP 429，并携带 Retry-After。' },
      { t: 'del', text: '-超限时直接拒绝。' },
      { t: 'ctx', text: ' ## 审计' }
    ]
  },
  {
    id: 'a2', title: '新增「10 月产品评审纪要」', source: 'Claude Desktop', sourceType: 'claude',
    file: '工作/会议/评审.md', op: '新增', risk: 'low', riskText: '低风险', time: '2 小时前', status: 'pending',
    reason: '导入会议记录并整理三条结论与待办。', add: 34, del: 0, commit: '',
    diff: [
      { t: 'hunk', text: '@@ -0,0 +1,34 @@' },
      { t: 'add', text: '+# 2026-10 产品评审纪要' },
      { t: 'add', text: '+## 结论' },
      { t: 'add', text: '+ - 问答默认走混合检索，引用必须可回溯。' },
      { t: 'add', text: '+ - 工具接入统一走 MCP，能力逐项授权。' },
      { t: 'add', text: '+ - 首页只保留服务、状态和趋势。' },
      { t: 'add', text: '+## 待办' },
      { t: 'add', text: '+补充模型降级策略；整理审批拒绝原因枚举。' }
    ]
  },
  {
    id: 'a3', title: '调整「检索参数」默认值', source: 'Aice Agent', sourceType: 'aice',
    file: '工作/网关/配置.md', op: '写入', risk: 'mid', riskText: '中风险', time: '今天 08:40', status: 'approved',
    reason: '将混合检索默认权重从 0.5 调整为 0.6。', add: 2, del: 2, commit: '8f3a2c1',
    diff: [
      { t: 'hunk', text: '@@ -7,4 +7,4 @@' },
      { t: 'ctx', text: ' retrieval:' },
      { t: 'del', text: '-  rrf_weight: 0.5' },
      { t: 'add', text: '+  rrf_weight: 0.6' },
      { t: 'ctx', text: '  top_k: 8' }
    ]
  },
  {
    id: 'a4', title: '清理过期项目草稿', source: 'Cursor', sourceType: 'cursor',
    file: '个人/项目/草稿.md', op: '删除', risk: 'high', riskText: '高风险', time: '昨天 17:22', status: 'rejected',
    reason: '工具判断该草稿已过期，请求删除。', add: 0, del: 26, commit: '',
    diff: [
      { t: 'hunk', text: '@@ -1,26 +0,0 @@' },
      { t: 'del', text: '-# 项目草稿' },
      { t: 'del', text: '-临时想法与未整理片段…' },
      { t: 'del', text: '-（共 26 行）' }
    ]
  },
  {
    id: 'a5', title: '更新「模型能力矩阵」', source: '人工', sourceType: 'human',
    file: '资料/手册/模型矩阵.md', op: '写入', risk: 'low', riskText: '低风险', time: '昨天 15:10', status: 'approved',
    reason: '补充 Qwen2.5 与 DeepSeek-V3 的上下文长度。', add: 3, del: 1, commit: '2c9d81a',
    diff: [
      { t: 'hunk', text: '@@ -9,4 +9,6 @@' },
      { t: 'ctx', text: ' | Qwen2.5-14B | 32K | 是 |' },
      { t: 'add', text: '+| DeepSeek-V3 | 64K | 否 |' },
      { t: 'del', text: '-| GPT-4o | 32K | 否 |' },
      { t: 'add', text: '+| GPT-4o | 128K | 否 |' }
    ]
  },
  {
    id: 'a6', title: '批量重命名标签', source: '系统', sourceType: 'system',
    file: '索引 / 标签', op: '配置', risk: 'low', riskText: '低风险', time: '昨天 11:06', status: 'approved',
    reason: '统一标签命名：检索 → RAG。', add: 0, del: 0, commit: 'a71f30e',
    diff: [{ t: 'meta', text: '批量更新 8 个文档的 frontmatter 标签，未改动正文。' }]
  }
];

const tools = [
  { id: 't1', name: 'Cursor', kind: '代码编辑器 · MCP', icon: 'C', color: '#151a23', status: 'connected', caps: ['读取', '写入'], calls: '1,284', last: '2 分钟前', endpoint: 'mcp://cursor' },
  { id: 't2', name: 'Claude Desktop', kind: '桌面客户端 · MCP', icon: 'CL', color: '#9a6b3f', status: 'connected', caps: ['读取'], calls: '214', last: '1 小时前', endpoint: 'mcp://claude-desktop' },
  { id: 't3', name: 'Obsidian Sync', kind: '本地同步 · HTTP', icon: 'O', color: '#6c4fd3', status: 'paused', caps: ['读取', '写入'], calls: '86', last: '昨天 18:20', endpoint: 'http://127.0.0.1:27123' },
  { id: 't4', name: '自建 Agent', kind: '自定义 · MCP', icon: 'A', color: '#4d6bfe', status: 'disconnected', caps: ['读取', '查询'], calls: '0', last: '从未连接', endpoint: 'mcp://local-agent' }
];

const calls = [
  { tool: 'Cursor', cap: '读取', target: '工作/网关/ApiKey.md', cost: '84 ms', result: '成功', time: '10:28' },
  { tool: 'Claude Desktop', cap: '读取', target: '个人/规范/AGENTS.md', cost: '112 ms', result: '成功', time: '10:21' },
  { tool: 'Cursor', cap: '写入', target: 'pending/a1-ApiKey.diff', cost: '96 ms', result: '待审批', time: '10:18' },
  { tool: 'Obsidian Sync', cap: '读取', target: '资料/手册/MCP.md', cost: '—', result: '已暂停', time: '09:44' }
];

const logs = [
  { id: 'l1', time: '10:28:14', actorType: 'system', actor: '系统', action: '索引增量同步', target: '9 篇文档 · 312 块', result: 'success', commit: '—', type: '索引', range: 'today', detail: '提交成功后仅重切变化文档，FTS 与向量索引同步完成。' },
  { id: 'l2', time: '10:24:02', actorType: 'human', actor: '人工', action: '批准写入', target: '工作/网关/ApiKey.md', result: 'success', commit: '8f3a2c1', type: '审批', range: 'today', detail: '审批通过后串行提交 Git，基线校验通过。', diff: [{ t: 'hunk', text: '@@ -18,6 +18,10 @@' }, { t: 'add', text: '+### 令牌桶' }, { t: 'add', text: '+每个 Key 独立令牌桶，默认容量 120。' }] },
  { id: 'l3', time: '10:18:47', actorType: 'ai', actor: 'AI · Cursor', action: '提交写入请求', target: 'pending/a1-ApiKey.diff', result: 'pending', commit: '—', type: '写入', range: 'today', detail: '外部工具写入暂存区，等待人工审批。' },
  { id: 'l4', time: '10:12:33', actorType: 'system', actor: '系统', action: '自动提交', target: '3 files · 42 lines', result: 'success', commit: '2c9d81a', type: '写入', range: 'today', detail: '审批批次自动提交，提交后触发增量索引。' },
  { id: 'l5', time: '09:58:19', actorType: 'human', actor: '人工', action: '修改检索参数', target: 'runtime/config.json', result: 'success', commit: '—', type: '配置', range: 'today', detail: 'rrf_weight: 0.5 → 0.6，top_k 保持 8。' },
  { id: 'l6', time: '09:44:56', actorType: 'ai', actor: 'AI · Claude Desktop', action: '读取文档', target: '个人/规范/AGENTS.md', result: 'success', commit: '—', type: '工具', range: 'today', detail: '工具调用读取正文，未写入。' },
  { id: 'l7', time: '09:12:08', actorType: 'system', actor: '系统', action: '重建 FTS 索引', target: '12,480 块', result: 'success', commit: '—', type: '索引', range: 'today', detail: '全量重建完成，耗时 28 秒。' },
  { id: 'l8', time: '08:40:21', actorType: 'ai', actor: 'AI · Aice Agent', action: '更新默认模型', target: 'runtime/models.json', result: 'fail', commit: '—', type: '配置', range: 'today', detail: '上游连接超时，配置未写入；已保留原模型。' },
  { id: 'l9', time: '昨天 18:02', actorType: 'human', actor: '人工', action: '拒绝删除', target: '个人/项目/草稿.md', result: 'fail', commit: '—', type: '审批', range: 'week', detail: '拒绝原因：未提供备份，高风险操作不允许批量删除。' },
  { id: 'l10', time: '昨天 17:22', actorType: 'ai', actor: 'AI · Cursor', action: '请求删除', target: '个人/项目/草稿.md', result: 'pending', commit: '—', type: '写入', range: 'week', detail: '工具判断草稿过期，发起删除请求并进入审批。' },
  { id: 'l11', time: '昨天 15:10', actorType: 'human', actor: '人工', action: '更新模型矩阵', target: '资料/手册/模型矩阵.md', result: 'success', commit: '2c9d81a', type: '写入', range: 'week', detail: '补充模型版本与上下文长度。' },
  { id: 'l12', time: '11-27 11:06', actorType: 'system', actor: '系统', action: '批量重命名标签', target: '8 篇文档', result: 'success', commit: 'a71f30e', type: '配置', range: 'week', detail: '标签「检索」统一为「RAG」。' },
  { id: 'l13', time: '07:58:44', actorType: 'human', actor: '人工', action: '登录工作台', target: '127.0.0.1', result: 'success', commit: '—', type: '安全', range: 'today', detail: '管理员 admin 从本机登录，JWT 有效期 1 小时。' },
  { id: 'l14', time: '07:55:12', actorType: 'system', actor: '系统', action: '清理临时文件', target: 'runtime/tmp/desktop', result: 'success', commit: '—', type: '配置', range: 'today', detail: '释放 1.2 GB 临时空间，运行数据未受影响。' },
  { id: 'l15', time: '07:51:38', actorType: 'human', actor: '人工', action: '修改人设', target: '人设「严谨研究员」', result: 'success', commit: '—', type: '配置', range: 'today', detail: '补充「证据不足时明确拒答」约束。' },
  { id: 'l16', time: '07:42:05', actorType: 'ai', actor: 'AI · Aice Agent', action: '查询检索指标', target: '近 14 天 · 3 种模式', result: 'success', commit: '—', type: '工具', range: 'today', detail: '只读查询，返回 FTS / Vector / RRF 三组指标。' },
  { id: 'l17', time: '07:33:27', actorType: 'system', actor: '系统', action: '向量增量同步', target: '3 docs · 82 chunks', result: 'success', commit: '—', type: '索引', range: 'today', detail: '仅处理变更文档，向量集合已更新。' },
  { id: 'l18', time: '07:24:10', actorType: 'ai', actor: 'AI · Cursor', action: '读取文档', target: '工作/网关/部署.md', result: 'success', commit: '—', type: '工具', range: 'today', detail: '读取正文 14 KB，未执行写入。' },
  { id: 'l19', time: '07:12:55', actorType: 'human', actor: '人工', action: '批准新增文档', target: '工作/会议/评审.md', result: 'success', commit: '71d2c9a', type: '审批', range: 'today', detail: '审批通过，文档已提交并进入索引队列。' },
  { id: 'l20', time: '06:58:03', actorType: 'system', actor: '系统', action: '健康检查', target: '5 项依赖', result: 'success', commit: '—', type: '配置', range: 'today', detail: 'JDK、Python、Git、嵌入模型与网关均正常。' }
];

const models = [
  { id: 'm1', name: 'Qwen2.5-14B-Instruct', provider: 'llama.cpp · 本地', status: 'ok', statusText: '运行中', ctx: '32K', temp: 0.3, max: 2048, timeout: 60, base: 'http://127.0.0.1:8080/v1', key: 'sk-local-qwen-2f8a', use: '问答生成', enabled: true },
  { id: 'm2', name: 'DeepSeek-V3', provider: 'OpenAI 兼容', status: 'ok', statusText: '已配置', ctx: '64K', temp: 0.5, max: 4096, timeout: 90, base: 'https://api.deepseek.com/v1', key: 'sk-••••••••7c1e', use: '问答生成', enabled: true },
  { id: 'm3', name: 'GPT-4o', provider: 'OpenAI', status: 'idle', statusText: '未配置', ctx: '128K', temp: 0.7, max: 4096, timeout: 60, base: '', key: '', use: '问答生成', enabled: false }
];

const personas = [
  { id: 'p1', name: '严谨研究员', tone: '证据优先', avatar: 'a', desc: '先检索、后回答，引用不足时明确拒答。', prompt: '你是严谨的本地知识库研究员。仅根据检索到的内容回答，每个结论都要给出引用；证据不足时直接说明无法回答，不要编造。', model: 'Qwen2.5-14B', temp: 0.2, citation: '强制引用', isDefault: true },
  { id: 'p2', name: '简洁助手', tone: '短答', avatar: 'b', desc: '用最少的话给出结论，适合日常速查。', prompt: '你是简洁的本地助手。先用一句话回答，再列出不超过三条证据；不展开无关背景。', model: 'Qwen2.5-14B', temp: 0.4, citation: '引用可选', isDefault: false },
  { id: 'p3', name: '知识库管理员', tone: '维护', avatar: 'c', desc: '帮助整理目录、检查索引与待审批变更。', prompt: '你是 Aice 的知识库管理员。帮助用户检查文档结构、索引状态与待审批写入；回答中给出可执行的操作建议。', model: 'DeepSeek-V3', temp: 0.3, citation: '强制引用', isDefault: false }
];

const health = [
  { name: 'JDK', version: '21.0.4 LTS', state: 'ok', text: '正常' },
  { name: 'Python', version: '3.11.9 · venv', state: 'ok', text: '正常' },
  { name: 'Git', version: '2.43.0', state: 'ok', text: '正常' },
  { name: '嵌入模型', version: 'bge-m3 · 384d', state: 'ok', text: '正常' },
  { name: '云端模型', version: '未配置 API Key', state: 'warn', text: '待配置', action: 'models' }
];

const donutData = [];
const donutSources = { folders: [], spaces: [] }; // 次级目录 / 空间两种占比数据
let donutMode = 'folders'; // 默认按次级目录占比展示
let donutFlipping = false;
const TREND_METRICS = { // 趋势板块配置：默认调用趋势，点击顶部板块切换
  calls: { title: '调用趋势', unit: '次', color: 'var(--accent)' },
  chat: { title: '问答趋势', unit: '次', color: 'var(--teal)' },
  docs: { title: '知识文档', unit: '篇', color: 'var(--violet)' },
  chunks: { title: '检索块', unit: '块', color: 'var(--amber)' },
  approvals: { title: '审批', unit: '条', color: '#e0699a' },
};
const TREND_SERIES = { calls: [], chat: [], docs: [], chunks: [], approvals: [] };

/* 原型数组只保留结构，登录后全部由 bridge.js 用真实接口数据重建。 */
conversations.length = 0;
docs.length = 0;
favoriteDocs.clear();
approvals.length = 0;
tools.length = 0;
calls.length = 0;
logs.length = 0;
models.length = 0;
personas.length = 0;
health.length = 0;
donutData.length = 0;
TREND_DATA[7] = [0, 0, 0, 0, 0, 0, 0];
TREND_DATA[14] = Array(14).fill(0);
TREND_DATA[30] = Array(30).fill(0);

/* ---------------- 工具函数 ---------------- */
function escapeHTML(s) {
  return String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

function money(n) { return Number(n).toLocaleString('en-US'); }

function icon(name, cls = 'ic') { return `<svg class="${cls}"><use href="#i-${name}"/></svg>`; }

function formatDuration(ms) {
  const mins = Math.max(0, Math.floor(ms / 60000));
  if (mins < 60) return `${mins}m`;
  const h = Math.floor(mins / 60);
  const m = mins % 60;
  return `${h}h ${String(m).padStart(2, '0')}m`;
}

function timeNow() {
  const d = new Date();
  return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`;
}

function toast(msg, type = 'ok', duration = 2600) {
  const root = $('#toastRoot');
  const t = document.createElement('div');
  t.className = `toast ${type === 'ok' ? '' : type}`;
  const iconName = type === 'danger' ? 'warning' : type === 'warn' ? 'warning' : 'check';
  t.innerHTML = `${icon(iconName, 'ic')}<span>${escapeHTML(msg)}</span>`;
  root.appendChild(t);
  setTimeout(() => {
    t.classList.add('leaving');
    setTimeout(() => t.remove(), 200);
  }, duration);
}

function copyText(text) {
  const done = () => toast('已复制到剪贴板');
  if (navigator.clipboard && window.isSecureContext) {
    navigator.clipboard.writeText(text).then(done).catch(() => fallbackCopy(text, done));
  } else {
    fallbackCopy(text, done);
  }
}

function fallbackCopy(text, done) {
  try {
    const ta = document.createElement('textarea');
    ta.value = text;
    ta.style.cssText = 'position:fixed;opacity:0;top:0;left:0';
    document.body.appendChild(ta);
    ta.select();
    document.execCommand('copy');
    ta.remove();
    done();
  } catch (e) {
    toast('复制失败', 'danger');
  }
}

function safeStorageGet(key) {
  try { return localStorage.getItem(key); } catch (e) { return null; }
}
function safeStorageSet(key, val) {
  try { localStorage.setItem(key, val); } catch (e) { /* ignore */ }
}

/* ---------------- 主题 ---------------- */
function resolveTheme(theme) {
  if (theme === 'system') {
    return window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light';
  }
  return theme;
}

function applyTheme(theme, silent = true) {
  state.theme = theme;
  const resolved = resolveTheme(theme);
  document.documentElement.setAttribute('data-theme', resolved);
  const btn = $('#themeBtn');
  if (btn) btn.innerHTML = icon(resolved === 'dark' ? 'sun' : 'moon');
  $$('#themeOptions .theme-option').forEach((opt) => {
    opt.classList.toggle('is-active', opt.dataset.themeChoice === theme);
  });
  safeStorageSet('aice-theme', theme);
  if (!silent) toast(theme === 'system' ? '已跟随系统主题' : `已切换为${theme === 'dark' ? '深色' : '浅色'}主题`);
  requestAnimationFrame(() => {
    renderTrendChart();
  });
}

/* ---------------- 强调色 / 动效 / 侧栏 ---------------- */
function applyAccent(accent, silent = true) {
  state.accent = accent;
  document.documentElement.setAttribute('data-accent', accent);
  $$('#accentOptions .accent-option').forEach((b) => b.classList.toggle('is-active', b.dataset.accentChoice === accent));
  safeStorageSet('aice-accent', accent);
  if (!silent) toast(accent === 'blue' ? '已切换为星蓝' : accent === 'teal' ? '已切换为青碧' : '已切换为紫晶');
  requestAnimationFrame(() => {
    renderKpis(false);
    renderTrendChart();
    renderDonut();
  });
}

function applyDensity(density, silent = true) {
  state.density = density;
  document.documentElement.setAttribute('data-density', density);
  $$('#densitySeg button').forEach((b) => b.classList.toggle('is-active', (density === 'compact') === (b.textContent.trim() === '紧凑')));
  safeStorageSet('aice-density', density);
  if (!silent) toast(density === 'compact' ? '已切换为紧凑界面' : '已切换为舒适界面');
}

function applyMotion(reduced, silent = true) {
  state.motion = reduced ? 'reduced' : 'full';
  document.documentElement.setAttribute('data-motion', state.motion);
  const sw = $('#reduceMotion');
  if (sw) sw.checked = reduced;
  safeStorageSet('aice-motion', state.motion);
  if (!silent) toast(reduced ? '已减少动效' : '已恢复完整动效');
}

function applySidebar(collapsed, silent = true) {
  state.sideCollapsed = collapsed;
  $('#appWindow').classList.toggle('side-collapsed', collapsed);
  const btn = $('#sidebarToggle');
  if (btn) {
    btn.classList.toggle('is-collapsed', collapsed);
    btn.title = collapsed ? '展开侧栏 (Ctrl \\)' : '折叠侧栏 (Ctrl \\)';
  }
  safeStorageSet('aice-side-collapsed', collapsed ? '1' : '0');
  if (!silent) toast(collapsed ? '侧栏已折叠' : '侧栏已展开');
  requestAnimationFrame(renderTrendChart);
  setTimeout(renderTrendChart, 240);
}

/* ---------------- 导航 ---------------- */
function navigate(view, opts = {}) {
  if (!state.loggedIn && !opts.force) {
    openLogin();
    return;
  }
  if (!VIEW_META[view]) view = 'home';
  state.view = view;
  $$('.nav-item').forEach((b) => b.classList.toggle('is-active', b.dataset.view === view));
  $$('.view').forEach((v) => v.classList.toggle('is-active', v.id === `view-${view}`));
  $('#pageTitle').textContent = VIEW_META[view].title;
  $('#pageSub').textContent = VIEW_META[view].sub;
  document.title = `Aice — ${VIEW_META[view].title}`;
  closeMenus();

  if (view === 'chat') renderConversations();
  if (view === 'docs') renderDocs();
  if (view === 'approvals') renderApprovals();
  if (view === 'tools') renderTools();
  if (view === 'logs') renderLogs();
  if (view === 'models') renderModels();
  if (view === 'settings') renderSettings();
  if (view === 'home') requestAnimationFrame(renderTrendChart);
}

function closeMenus() {
  $$('.menu').forEach((m) => m.classList.remove('is-open'));
}

/* ---------------- 登录 ---------------- */
function openLogin() {
  const layer = $('#loginLayer');
  layer.style.display = '';
  layer.classList.remove('is-hidden');
  state.loggedIn = false;
  setTimeout(() => { const u = $('#loginUser'); const p = $('#loginPass'); if (u && !u.value) u.focus(); else if (p) p.focus(); }, 250);
}

function completeLogin() {
  state.loggedIn = true;
  try { sessionStorage.setItem('aice-authed', '1'); } catch (e) { /* ignore */ }
  const layer = $('#loginLayer');
  layer.classList.add('is-hidden');
  renderAll();
  setTimeout(() => animateKpisFromZero(), 380);
  toast('已登录 · 欢迎回来，梁');
}

function logoutToLogin(message = '工作台已锁定') {
  if (state.chatGenerating) finishChatStream(true);
  try { sessionStorage.removeItem('aice-authed'); } catch (e) { /* ignore */ }
  openLogin();
  toast(message, 'warn');
}

/* ---------------- 通用弹窗 ---------------- */
let modalEscHandler = null;

function openModal(opts = {}) {
  const root = $('#modalRoot');
  const {
    title = '', sub = '', body = '', footer = '', size = 'md',
    bodyClass = '', hideHead = false, onMount = null
  } = opts;
  root.classList.add('is-open');
  root.innerHTML = `
    <div class="modal-backdrop" data-close></div>
    <div class="modal-dialog ${size}" role="dialog" aria-modal="true" tabindex="-1">
      ${hideHead ? '' : `<div class="modal-head"><div class="modal-title"><h3>${title}</h3>${sub ? `<p>${sub}</p>` : ''}</div><button type="button" class="modal-close" data-close aria-label="关闭">${icon('x')}</button></div>`}
      <div class="modal-body ${bodyClass}">${body}</div>
      ${footer ? `<div class="modal-foot">${footer}</div>` : ''}
    </div>`;
  root.querySelectorAll('[data-close]').forEach((el) => el.addEventListener('click', closeModal));
  if (onMount) onMount(root);
  const focusEl = root.querySelector('.modal-body input[type="text"], .modal-body input[type="password"], .modal-body input[type="number"], .modal-body textarea') || root.querySelector('.modal-dialog');
  if (focusEl) setTimeout(() => focusEl.focus({ preventScroll: true }), 60);
  return root;
}

function closeModal() {
  const root = $('#modalRoot');
  root.classList.remove('is-open');
  root.innerHTML = '';
}

/* ---------------- 首页渲染 ---------------- */
function sparkline(el, values, color, id) {
  if (!el) return;
  const w = 200, h = 30;
  const min = Math.min(...values), max = Math.max(...values);
  const span = max - min || 1;
  const pts = values.map((v, i) => ({
    x: (i / (values.length - 1)) * w,
    y: h - 3 - ((v - min) / span) * (h - 8)
  }));
  const line = pts.map((p, i) => `${i === 0 ? 'M' : 'L'}${p.x.toFixed(1)},${p.y.toFixed(1)}`).join(' ');
  const area = `${line} L${w},${h} L0,${h} Z`;
  el.innerHTML = `<svg viewBox="0 0 ${w} ${h}" preserveAspectRatio="none"><defs><linearGradient id="sp-${id}" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="${color}" stop-opacity=".32"/><stop offset="1" stop-color="${color}" stop-opacity="0"/></linearGradient></defs><path d="${area}" fill="url(#sp-${id})"/><path d="${line}" fill="none" stroke="${color}" stroke-width="1.4" stroke-linecap="round" stroke-linejoin="round"/></svg>`;
}

function animateNumber(el, target, duration = 680) {
  if (!el) return;
  if (state.motion === 'reduced') { el.textContent = money(target); return; }
  const from = Number(String(el.textContent).replace(/[^\d.]/g, '')) || 0;
  const start = performance.now();
  cancelAnimationFrame(el._animFrame);
  const tick = (now) => {
    const p = Math.min(1, (now - start) / duration);
    const eased = 1 - Math.pow(1 - p, 3);
    const value = Math.round(from + (target - from) * eased);
    el.textContent = money(value);
    if (p < 1) el._animFrame = requestAnimationFrame(tick);
    else el.textContent = money(target);
  };
  el._animFrame = requestAnimationFrame(tick);
}

function renderKpis(animate = false) {
  const pending = approvals.filter((a) => a.status === 'pending').length;
  const pairs = [['#kpiCalls', 0], ['#kpiChat', 37], ['#kpiDocs', 128], ['#kpiChunks', 12480], ['#kpiPending', pending]];
  pairs.forEach(([sel, val]) => {
    const el = $(sel);
    if (!el) return;
    if (animate) animateNumber(el, val);
    else el.textContent = money(val);
  });
  sparkline($('#sparkCalls'), [0, 0, 0, 0, 0, 0, 0, 0, 0, 0], '#2b8fd6', 'calls');
  sparkline($('#sparkChat'), [18, 23, 21, 28, 26, 31, 29, 36, 34, 37], 'var(--accent)', 'chat');
  sparkline($('#sparkDocs'), [108, 111, 110, 115, 118, 119, 121, 124, 126, 128], 'var(--teal)', 'docs');
  sparkline($('#sparkChunks'), [11400, 11520, 11710, 11800, 11920, 12010, 12180, 12260, 12380, 12480], 'var(--violet)', 'chunks');
  sparkline($('#sparkPending'), [2, 3, 1, 4, 3, 2, 3, 2, 2, 2], 'var(--amber)', 'pending');
}

function renderService() {
  const s = state.service;
  const running = s.running;
  const pill = $('#svcPill');
  if (pill) {
    if (running && s.pending) pill.innerHTML = `<i></i><span>运行中 · 待重启</span>`;
    else if (running) pill.innerHTML = `<i></i><span>运行中</span>`;
    else pill.innerHTML = `<i></i><span>已停止</span>`;
    pill.className = `pill ${running ? (s.pending ? 'warn' : 'ok') : 'danger'}`;
  }
  if ($('#svcStateText')) $('#svcStateText').textContent = s.starting ? '启动中' : running ? '运行中' : '已停止';
  if ($('#svcStateHint')) $('#svcStateHint').textContent = running ? (s.pending ? '端口变更，等待重启生效' : '已稳定运行') : '服务未启动';
  if ($('#svcOrb')) $('#svcOrb').classList.toggle('is-stopped', !running || s.starting);
  if ($('#svcRpm')) $('#svcRpm').textContent = running ? s.rpm : 0;
  if ($('#svcSpark')) $('#svcSpark').innerHTML = '';
  if ($('#svcEndpoint')) $('#svcEndpoint').textContent = `http://127.0.0.1:${s.port}`;
  const copyBtn = $('[data-copy^="http://127.0.0.1"]');
  if (copyBtn) copyBtn.dataset.copy = `http://127.0.0.1:${s.port}`;
  if ($('#svcUptime')) $('#svcUptime').textContent = running ? formatDuration(Date.now() - s.startedAt) : '—';
  if ($('#svcPid')) $('#svcPid').textContent = running ? s.pid : '—';
  if ($('#svcMem')) $('#svcMem').textContent = running ? s.memory : '—';
  if ($('#svcLatency')) $('#svcLatency').textContent = running ? s.latency : '—';

  const toggle = $('#svcToggleBtn');
  if (toggle) {
    toggle.className = `btn ${running ? 'danger-ghost' : 'primary'}`;
    toggle.innerHTML = running
      ? `${icon('stop', 'ic ic-14')}<span>停止服务</span>`
      : `${icon('play', 'ic ic-14')}<span>启动服务</span>`;
    toggle.disabled = s.starting;
  }
  const restart = $('#svcRestartBtn');
  if (restart) restart.disabled = !running || s.starting;

  $$('#portChips button').forEach((b) => {
    const p = b.dataset.port;
    b.classList.toggle('is-active', p === String(s.port) || (p === 'custom' && ![1008, 1009].includes(s.port)));
  });

  const tb = $('#tbService');
  if (tb) {
    tb.innerHTML = `<i></i><span>${running ? '服务运行中' : '服务已停止'}</span>`;
    tb.classList.toggle('is-stopped', !running);
  }
  const sbDot = $('#sbDot');
  if (sbDot) sbDot.className = `dot ${running ? 'ok' : 'danger'}`;
  if ($('#sbService')) $('#sbService').textContent = running ? '服务运行中' : '服务已停止';
  if ($('#sbPort')) $('#sbPort').textContent = s.port;
  const sideDot = $('#sideDot');
  if (sideDot) sideDot.className = `dot ${running ? 'ok' : 'danger'}`;
  if ($('#sidePort')) $('#sidePort').textContent = s.port;
}

function renderHealth() {
  const ul = $('#healthList');
  if (!ul) return;
  ul.innerHTML = health.map((h) => `
    <li class="health-row">
      <div class="health-left"><i class="dot ${h.state === 'ok' ? 'ok' : 'warn'}"></i><span>${h.name}</span><small>${h.version}</small></div>
      ${h.action ? `<button type="button" class="link-btn" data-nav="${h.action}">${h.text}</button>` : `<span class="health-state ${h.state}"><i class="dot ${h.state}"></i>${h.text}</span>`}
    </li>`).join('');
  const okCount = health.filter((h) => h.state === 'ok').length;
  if ($('#healthScore')) $('#healthScore').textContent = `${okCount} / ${health.length}`;
}

function updateDonutHeader() { // 同步当前占比维度与检索块总数说明
  const label = donutMode === 'folders' ? '次级目录' : '空间';
  const modeEl = $('#donutMode');
  if (modeEl) {
    const text = modeEl.querySelector('span');
    if (text) text.textContent = label;
  }
  const subEl = $('#donutSub');
  if (subEl) subEl.textContent = `${label}占比 · ${money(Number(state.kpi?.chunks || 0))} 个检索块`;
}

function syncDonutData() { // 将当前维度的占比数据同步给环图渲染
  const source = donutSources[donutMode] || [];
  donutData.length = 0;
  source.forEach((item) => donutData.push(item));
  updateDonutHeader();
}

function flipDonut() { // 点击知识库构成：按中轴线翻转一次并切换占比维度
  const body = $('#storageBody');
  if (!body || donutFlipping) return;
  donutFlipping = true;
  body.classList.remove('is-flipping');
  void body.offsetWidth; // 强制重排以重新触发翻转动画
  body.classList.add('is-flipping');
  setTimeout(() => {
    donutMode = donutMode === 'folders' ? 'spaces' : 'folders';
    syncDonutData();
    renderDonut();
  }, 285);
  const finish = () => {
    body.classList.remove('is-flipping');
    body.removeEventListener('animationend', finish);
    donutFlipping = false;
  };
  body.addEventListener('animationend', finish);
  setTimeout(() => { if (donutFlipping) finish(); }, 720); // 减少动效时兜底结束翻转状态
}

function renderDonut() {
  const el = $('#donutChart');
  if (!el) return;
  const total = donutData.reduce((a, b) => a + b.value, 0);
  const safeTotal = total || 1;
  const r = 54, cx = 80, cy = 80, circumference = 2 * Math.PI * r;
  let offset = 0;
  const arcs = donutData.map((d, i) => {
    const len = (d.value / safeTotal) * circumference;
    const arc = `<circle class="donut-seg" data-idx="${i}" cx="${cx}" cy="${cy}" r="${r}" fill="none" stroke="${d.color}" stroke-width="15" stroke-dasharray="${Math.max(0, len - 3)} ${circumference - Math.max(0, len - 3)}" stroke-dashoffset="${-offset}" transform="rotate(-90 ${cx} ${cy})" stroke-linecap="butt" style="cursor:pointer"/>`;
    offset += len;
    return arc;
  }).join('');
  el.innerHTML = `<svg viewBox="0 0 160 160">
    <circle cx="${cx}" cy="${cy}" r="${r}" fill="none" stroke="var(--panel-3)" stroke-width="15"/>
    ${arcs}
    <text class="donut-value" x="80" y="76" text-anchor="middle" style="font-family:var(--font);font-size:17px;font-weight:700;fill:var(--text);letter-spacing:-.03em">0</text>
    <text class="donut-label" x="80" y="92" text-anchor="middle" style="font-family:var(--font);font-size:8.5px;fill:var(--text-3);letter-spacing:.08em">检索块</text>
  </svg>`;
  const legend = $('#donutLegend');
  if (legend) {
    legend.innerHTML = donutData.map((d, i) => `<li data-donut="${i}"><i style="background:${d.color}"></i><span>${d.label}</span><b>${money(d.value)}</b><em>${Math.round(d.value / safeTotal * 100)}%</em></li>`).join('');
  }
  const valueEl = el.querySelector('.donut-value');
  const labelEl = el.querySelector('.donut-label');
  const segs = $$('.donut-seg', el);
  const focus = (idx) => {
    if (idx == null) {
      valueEl.textContent = money(total);
      labelEl.textContent = '检索块';
      segs.forEach((s) => { s.setAttribute('stroke-width', '15'); s.style.opacity = '1'; });
      return;
    }
    const d = donutData[idx];
    valueEl.textContent = money(d.value);
    labelEl.textContent = `${d.label} · ${Math.round(d.value / safeTotal * 100)}%`;
    segs.forEach((s, i) => {
      s.setAttribute('stroke-width', i === idx ? '18' : '13');
      s.style.opacity = i === idx ? '1' : '.55';
    });
  };
  segs.forEach((s, i) => {
    s.addEventListener('mouseenter', () => focus(i));
    s.addEventListener('mouseleave', () => focus(null));
  });
  if (legend) {
    $$('li[data-donut]', legend).forEach((li) => {
      const i = Number(li.dataset.donut);
      li.addEventListener('mouseenter', () => focus(i));
      li.addEventListener('mouseleave', () => focus(null));
    });
  }
}

function chartDateLabel(daysAgo) {
  const d = new Date();
  d.setDate(d.getDate() - daysAgo);
  return `${d.getMonth() + 1}/${d.getDate()}`;
}

function smoothPath(pts) {
  if (pts.length < 2) return '';
  let d = `M${pts[0].x},${pts[0].y}`;
  for (let i = 0; i < pts.length - 1; i++) {
    const p0 = pts[i - 1] || pts[i];
    const p1 = pts[i];
    const p2 = pts[i + 1];
    const p3 = pts[i + 2] || p2;
    const cp1x = p1.x + (p2.x - p0.x) / 6;
    const cp1y = p1.y + (p2.y - p0.y) / 6;
    const cp2x = p2.x - (p3.x - p1.x) / 6;
    const cp2y = p2.y - (p3.y - p1.y) / 6;
    d += ` C${cp1x.toFixed(1)},${cp1y.toFixed(1)} ${cp2x.toFixed(1)},${cp2y.toFixed(1)} ${p2.x.toFixed(1)},${p2.y.toFixed(1)}`;
  }
  return d;
}

function renderTrendChart() {
  const el = $('#trendChart');
  if (!el) return;
  const metric = TREND_METRICS[state.trendMetric] ? state.trendMetric : 'calls';
  const config = TREND_METRICS[metric];
  const color = config.color;
  const series = TREND_SERIES[metric];
  const values = Array.isArray(series) && series.length
    ? series.slice(-state.trendDays)
    : (TREND_DATA[state.trendDays] || TREND_DATA[14]);
  const w = Math.max(320, el.clientWidth || 620);
  const h = Math.max(120, el.clientHeight || 180);
  const pad = { l: 30, r: 10, t: 10, b: 20 };
  const max = Math.max(...values);
  const yMax = Math.max(1, Math.ceil(max / 10) * 10);
  const plotW = w - pad.l - pad.r;
  const plotH = h - pad.t - pad.b;
  const pts = values.map((v, i) => ({
    x: pad.l + (i / (values.length - 1)) * plotW,
    y: pad.t + plotH - (v / yMax) * plotH,
    v
  }));
  const line = smoothPath(pts);
  const area = `${line} L${(pad.l + plotW).toFixed(1)},${(pad.t + plotH).toFixed(1)} L${pad.l},${(pad.t + plotH).toFixed(1)} Z`;
  const grid = [0, 1, 2, 3].map((i) => {
    const y = pad.t + (plotH / 3) * i;
    const val = Math.round(yMax - (yMax / 3) * i);
    return `<line x1="${pad.l}" y1="${y.toFixed(1)}" x2="${w - pad.r}" y2="${y.toFixed(1)}" stroke="var(--line-soft)" stroke-dasharray="3 4"/><text x="${pad.l - 7}" y="${(y + 3).toFixed(1)}" text-anchor="end" style="font-family:var(--font);font-size:8.5px;fill:var(--text-4)">${val}</text>`;
  }).join('');
  const labelIdx = Array.from(new Set([0, Math.floor((values.length - 1) / 3), Math.floor((values.length - 1) * 2 / 3), values.length - 1]));
  const xLabels = labelIdx.map((idx) => `<text x="${pts[idx].x.toFixed(1)}" y="${h - 4}" text-anchor="middle" style="font-family:var(--font);font-size:8.5px;fill:var(--text-4)">${idx === values.length - 1 ? '今天' : chartDateLabel(values.length - 1 - idx)}</text>`).join('');
  const dots = pts.map((p, i) => `<circle class="chart-dot" cx="${p.x.toFixed(1)}" cy="${p.y.toFixed(1)}" r="${i === pts.length - 1 ? 3.2 : 2.2}" fill="var(--card)" stroke="${color}" stroke-width="${i === pts.length - 1 ? 2 : 1.6}"/>`).join('');
  const hits = pts.map((p, i) => `<circle class="chart-hit" data-index="${i}" cx="${p.x.toFixed(1)}" cy="${p.y.toFixed(1)}" r="11" fill="transparent" style="cursor:crosshair"/>`).join('');
  const avg = values.reduce((a, b) => a + b, 0) / values.length;
  const avgY = pad.t + plotH - (avg / yMax) * plotH;
  const guide = `<line class="trend-hit-guide" id="trendGuide" x1="${pts[0].x}" y1="${pad.t}" x2="${pts[0].x}" y2="${pad.t + plotH}" stroke="${color}" stroke-width="1" stroke-dasharray="3 4"/>`;
  el.innerHTML = `<svg viewBox="0 0 ${w} ${h}" preserveAspectRatio="none">
    <defs><linearGradient id="trendGrad" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="${color}" stop-opacity=".22"/><stop offset="1" stop-color="${color}" stop-opacity="0"/></linearGradient></defs>
    ${grid}
    <path d="${area}" fill="url(#trendGrad)"/>
    <line class="avg-line" x1="${pad.l}" y1="${avgY.toFixed(1)}" x2="${w - pad.r}" y2="${avgY.toFixed(1)}" stroke="var(--text-4)" stroke-width="1" stroke-dasharray="2 4"/>
    <text class="avg-line" x="${w - pad.r - 2}" y="${(avgY - 4).toFixed(1)}" text-anchor="end" style="font-family:var(--font);font-size:8px;fill:var(--text-4)">均值 ${avg.toFixed(1)}</text>
    <path class="trend-line" d="${line}" fill="none" stroke="${color}" stroke-width="2" stroke-linecap="round"/>
    ${dots}
    ${xLabels}
    ${guide}
    ${hits}
  </svg>`;
  el._chart = { pts, values };
  const guideEl = el.querySelector('#trendGuide');
  $$('.chart-hit', el).forEach((hit) => {
    hit.addEventListener('mouseenter', () => {
      const i = Number(hit.dataset.index);
      const p = pts[i];
      const tip = $('#chartTip');
      const rect = el.getBoundingClientRect();
      const appRect = $('#appWindow').getBoundingClientRect();
      tip.innerHTML = `<b>${values[i]}</b> ${config.unit} · ${i === values.length - 1 ? '今天' : chartDateLabel(values.length - 1 - i)}`;
      tip.style.left = `${rect.left - appRect.left + p.x}px`;
      tip.style.top = `${rect.top - appRect.top + p.y - 4}px`;
      tip.classList.add('show');
      if (guideEl) { guideEl.setAttribute('x1', p.x); guideEl.setAttribute('x2', p.x); }
    });
    hit.addEventListener('mouseleave', () => $('#chartTip').classList.remove('show'));
  });
  const today = values[values.length - 1];
  if ($('#chartToday')) $('#chartToday').textContent = today;
  if ($('#chartAvg')) $('#chartAvg').textContent = avg.toFixed(1);
  if ($('#trendSub')) $('#trendSub').textContent = `近 ${state.trendDays} 天`;
  if ($('#trendTitle')) $('#trendTitle').textContent = config.title;
  $$('.kpi-card[data-kpi-trend]').forEach((card) => card.classList.toggle('is-active', card.dataset.kpiTrend === metric));
}

/* ---------------- 会话 ---------------- */
function renderConversations() {
  const box = $('#convList');
  if (!box) return;
  const q = ($('#convSearch')?.value || '').trim().toLowerCase();
  const filtered = conversations.filter((c) => !q || c.title.toLowerCase().includes(q) || c.preview.toLowerCase().includes(q));
  const groups = ['今天', '昨天'];
  let html = '';
  groups.forEach((g) => {
    const items = filtered.filter((c) => c.group === g);
    if (!items.length) return;
    html += `<div class="conv-group">${g}</div>`;
    html += items.map((c) => `
      <button type="button" class="conv-item ${state.currentConv === c.id ? 'is-active' : ''}" data-conv="${c.id}">
        <div class="conv-item-top"><b>${escapeHTML(c.title)}</b><time>${escapeHTML(c.time)}</time></div>
        <p>${escapeHTML(c.preview)}</p>
      </button>`).join('');
  });
  box.innerHTML = html || `<div class="empty-mini">暂无会话</div>`;
}

function defaultModel() {
  return models.find((m) => m.id === state.defaultModelId) || models[0];
}

function syncComposerState() {
  const busy = state.chatGenerating;
  const stop = $('#stopBtn');
  const send = $('#sendBtn');
  const input = $('#chatInput');
  if (stop) stop.hidden = !busy;
  if (send) send.disabled = busy || !input || !input.value.trim();
  const token = $('#composerToken');
  if (token) token.textContent = busy ? '生成中…' : '本地 · 32K';
  const modelName = defaultModel()?.name || '未配置模型';
  if ($('#composerModel')) $('#composerModel').textContent = modelName;
}

function renderChat() {
  const scroll = $('#chatScroll');
  if (!scroll) return;
  const conv = conversations.find((c) => c.id === state.currentConv);
  const modelName = defaultModel()?.name || '未配置模型';
  if (!conv) {
    $('#chatTitle').textContent = '新对话';
    $('#chatMetaText').textContent = '未开始';
    $('#chatSourceCount').textContent = '0';
    $('#chatModelPill').textContent = modelName;
    scroll.innerHTML = `<div class="chat-empty">
      <span class="empty-mark">${icon('spark')}</span>
      <h3>开始新对话</h3>
      <p>答案只来自本地记忆树</p>
      <div class="suggestions">
        <button type="button" class="suggestion" data-suggest="总结本周的日志">总结本周的日志</button>
        <button type="button" class="suggestion" data-suggest="检索权限模型的设计">检索权限模型的设计</button>
        <button type="button" class="suggestion" data-suggest="比较三种检索模式">比较三种检索模式</button>
      </div>
    </div>`;
    syncComposerState();
    return;
  }
  const isGenerating = conv.messages.some((m) => m.streaming);
  const lastAssistant = [...conv.messages].reverse().find((m) => m.role === 'assistant');
  $('#chatTitle').textContent = conv.title;
  $('#chatMetaText').textContent = isGenerating ? '检索与生成中…' : (lastAssistant ? `${lastAssistant.sources || 0} 条引用 · ${lastAssistant.meta}` : '未开始');
  $('#chatSourceCount').textContent = lastAssistant?.sources || 0;
  $('#chatModelPill').textContent = modelName;
  scroll.innerHTML = `<div class="chat-stream">${conv.messages.map((m, idx) => {
    if (m.role === 'user') {
      return `<div class="msg user"><div class="msg-body"><div class="msg-name"><span>梁</span></div><div class="bubble-user">${escapeHTML(m.text)}</div></div><span class="msg-avatar user">梁</span></div>`;
    }
    const followUps = !m.streaming && Array.isArray(m.followUps) && m.followUps.length
      ? `<div class="follow-ups"><span>继续追问</span>${m.followUps.map((q) => `<button type="button" class="follow-up" data-followup="${escapeHTML(q)}">${escapeHTML(q)}</button>`).join('')}</div>`
      : '';
    return `<div class="msg assistant ${m.streaming ? 'streaming' : ''}" data-msg="${idx}">
      <span class="msg-avatar">A</span>
      <div class="msg-body">
        <div class="msg-name"><b>Aice</b><span>${escapeHTML(modelName)}</span></div>
        ${m.streaming
          ? `<div class="answer streaming"><span class="stream-text"></span><span class="stream-cursor"></span></div>`
          : `<div class="answer">${m.html || ''}</div>`}
        ${m.streaming ? '' : `<div class="msg-tools">
          <button type="button" data-copy-text="${escapeHTML((m.html || '').replace(/<[^>]+>/g, ''))}">${icon('copy', 'ic ic-12')}复制</button>
          <button type="button" data-action="regenerate">${icon('refresh', 'ic ic-12')}重试</button>
          <button type="button" data-action="good">${icon('check', 'ic ic-12')}有用</button>
        </div>`}
        ${m.meta && !m.streaming ? `<div class="source-bar">${icon('quote', 'ic ic-12')}<b>${m.sources || 0} 条引用</b><span>${escapeHTML(m.meta)}</span><button type="button" data-open-sources>查看来源</button><span class="dot-sep"></span><button type="button" data-open-trace>检索过程</button></div>` : ''}
        ${followUps}
      </div>
    </div>`;
  }).join('')}</div>`;
  scroll.scrollTop = scroll.scrollHeight;
  syncComposerState();
}

function startChatStream(conv, msg, msgIndex, reply) {
  const host = document.querySelector(`#chatScroll .msg[data-msg="${msgIndex}"]`);
  const textEl = host?.querySelector('.stream-text');
  if (!textEl) {
    msg.streaming = false;
    msg.html = reply.html;
    msg.meta = reply.meta;
    msg.sources = reply.sources;
    msg.followUps = reply.followUps || [];
    state.chatGenerating = false;
    renderChat();
    return;
  }
  const chars = Array.from(reply.plain);
  let cursor = 0;
  state.chatStream = { conv, msg, msgIndex, textEl, reply, chars };
  clearInterval(state.chatTimer);
  setTimeout(() => {
    if (!state.chatGenerating) return;
    state.chatTimer = setInterval(() => {
      if (!state.chatGenerating || !state.chatStream) { clearInterval(state.chatTimer); return; }
      cursor = Math.min(chars.length, cursor + 2 + Math.floor(Math.random() * 3));
      textEl.textContent = chars.slice(0, cursor).join('');
      const scroll = $('#chatScroll');
      if (scroll) scroll.scrollTop = scroll.scrollHeight;
      if (cursor >= chars.length) {
        clearInterval(state.chatTimer);
        state.chatTimer = null;
        setTimeout(() => finishChatStream(false), 120);
      }
    }, 26);
  }, 420);
}

function finishChatStream(early = false) {
  clearInterval(state.chatTimer);
  state.chatTimer = null;
  const stream = state.chatStream;
  state.chatGenerating = false;
  state.chatStream = null;
  if (!stream) { syncComposerState(); return; }
  const { conv, msg, reply, textEl } = stream;
  msg.streaming = false;
  conv.preview = early ? '生成已停止' : reply.plain.slice(0, 34);
  conv.time = timeNow();
  if (early) {
    const partial = (textEl?.textContent || '').trim();
    msg.html = `<p>${escapeHTML(partial || '已停止生成。')}${partial ? '…' : ''}</p><p style="font-size:9px;color:var(--text-4);margin-top:6px">已停止生成</p>`;
    msg.meta = '生成已停止';
    msg.sources = 0;
    msg.followUps = [];
  } else {
    msg.html = reply.html;
    msg.meta = reply.meta;
    msg.sources = reply.sources;
    msg.followUps = reply.followUps || [];
  }
  renderConversations();
  renderChat();
}

function stopChatGeneration() {
  if (!state.chatGenerating) return;
  finishChatStream(true);
  toast('已停止生成', 'warn');
}

function buildChatReply() {
  return {
    role: 'assistant',
    streaming: true,
    html: `<p>已在本地记忆树中检索到相关段落。检索先经过权限与空间白名单校验，回答只使用命中的证据；引用终验失败时，会撤销本次回答并提示证据不足。<button type="button" class="cite" data-cite-doc="d4">1</button><button type="button" class="cite" data-cite-doc="d1">2</button></p><ul><li>检索与生成全程在本地完成；</li><li>每条结论都可回到原文行号。</li></ul>`,
    plain: '已在本地记忆树中检索到相关段落。检索先经过权限与空间白名单校验，回答只使用命中的证据。引用终验失败时，会撤销本次回答并提示证据不足。',
    sources: 2,
    meta: '检索 6 块 · 1.3s',
    followUps: ['引用终验具体检查什么？', '如何切换为仅知识库模式？']
  };
}

function sendChat() {
  if (state.chatGenerating) { toast('正在生成，请先停止或稍候', 'warn'); return; }
  const input = $('#chatInput');
  const text = input.value.trim();
  if (!text) { input.focus(); return; }
  if (!state.currentConv) {
    const id = `c${Date.now()}`;
    const conv = { id, group: '今天', title: text.slice(0, 20), preview: text, time: timeNow(), messages: [] };
    conversations.unshift(conv);
    state.currentConv = id;
  }
  const conv = conversations.find((c) => c.id === state.currentConv);
  conv.preview = '正在生成回答…';
  conv.time = timeNow();
  conv.messages.push({ role: 'user', text });
  const reply = buildChatReply();
  conv.messages.push(reply);
  state.chatGenerating = true;
  input.value = '';
  renderConversations();
  renderChat();
  const msgIndex = conv.messages.length - 1;
  startChatStream(conv, reply, msgIndex, reply);
}

function regenerateAnswer(msgIndex) {
  if (state.chatGenerating) { toast('正在生成，请稍候', 'warn'); return; }
  const conv = conversations.find((c) => c.id === state.currentConv);
  if (!conv) return;
  const assistants = conv.messages.map((m, i) => (m.role === 'assistant' ? i : -1)).filter((i) => i >= 0);
  if (!assistants.length || assistants[assistants.length - 1] !== msgIndex) {
    toast('只能重试最后一条回答', 'warn');
    return;
  }
  conv.messages.splice(msgIndex, 1);
  const reply = buildChatReply();
  conv.messages.push(reply);
  state.chatGenerating = true;
  renderConversations();
  renderChat();
  startChatStream(conv, reply, conv.messages.length - 1, reply);
  toast('正在重新生成');
}

function openSourcesModal(initial = 'citations') {
  const sources = [
    { docId: 'd1', title: 'AGENTS.md 导航契约', path: '个人 / 规范 / AGENTS.md', text: '外部工具不直接改正文。写入请求先落到 pending/，由人工在审批页确认后提交。', score: '0.92' },
    { docId: 'd5', title: '外部写入审批流程', path: '个人 / 规范 / 审批.md', text: '批准后串行提交 Git；基线冲突不覆盖；提交成功后增量同步索引。', score: '0.89' },
    { docId: 'd3', title: '文档解析与切片规范', path: '工作 / 网关 / 解析规范.md', text: '每个切片保留标题路径与源定位，完整代码块不跨切片切断。', score: '0.81' }
  ];
  const trace = [
    { chunk: '外部写入审批流程 / 流程', doc: '审批.md', mode: 'RRF', score: '0.89', lines: 'L18-L26', tokens: '186' },
    { chunk: 'AGENTS.md 导航契约 / 写入规则', doc: 'AGENTS.md', mode: 'Vector', score: '0.92', lines: 'L12-L19', tokens: '142' },
    { chunk: '文档解析与切片规范 / 索引', doc: '解析规范.md', mode: 'FTS', score: '0.81', lines: 'L42-L51', tokens: '204' },
    { chunk: '外部写入审批流程 / 高风险能力', doc: '审批.md', mode: 'RRF', score: '0.78', lines: 'L30-L36', tokens: '118' },
    { chunk: 'AGENTS.md 导航契约 / 目录约定', doc: 'AGENTS.md', mode: 'Vector', score: '0.74', lines: 'L4-L10', tokens: '96' }
  ];
  openModal({
    title: '证据与检索', sub: '3 条引用 · 检索 8 块 · 已通过引用终验', size: 'lg',
    body: `<div class="evidence-tabs" id="evidenceTabs">
        <button type="button" data-evidence="citations" class="${initial === 'citations' ? 'is-active' : ''}">引用 · 3</button>
        <button type="button" data-evidence="trace" class="${initial === 'trace' ? 'is-active' : ''}">检索过程 · 8 块</button>
      </div>
      <div class="reader-panel" id="evidenceCitations" ${initial === 'trace' ? 'hidden' : ''}>
        <div class="source-list">${sources.map((s, i) => `
          <button type="button" class="source-item" data-source-doc="${s.docId}">
            <span class="source-index">${i + 1}</span>
            <span class="source-info"><b>${s.title}</b><p>${s.text}</p><p style="color:var(--text-4);margin-top:3px">${s.path}</p></span>
            <span class="source-score">${s.score}</span>
          </button>`).join('')}</div>
      </div>
      <div class="reader-panel" id="evidenceTrace" ${initial !== 'trace' ? 'hidden' : ''}>
        <table class="trace-table">
          <thead><tr><th>命中切片</th><th>模式</th><th>分数</th><th>源行号</th><th>tokens</th></tr></thead>
          <tbody>${trace.map((t) => `<tr>
            <td><b style="font-weight:600;color:var(--text-2)">${t.chunk}</b><div style="font-size:8.5px;color:var(--text-4);margin-top:1px">${t.doc}</div></td>
            <td><span class="trace-mode ${t.mode.toLowerCase()}">${t.mode}</span></td>
            <td><span class="trace-score"><span class="meter"><i style="width:${Number(t.score) * 100}%"></i></span>${t.score}</span></td>
            <td><span class="log-time">${t.lines}</span></td>
            <td><span class="log-time">${t.tokens}</span></td>
          </tr>`).join('')}</tbody>
        </table>
        <div class="trace-footer-note">FTS 8 块 · Vector 8 块 · RRF 融合后取前 5 块，最终引用 3 块。</div>
      </div>`,
    footer: `<span class="muted small" style="margin-right:auto">点击引用条目查看文档全文</span><button type="button" class="btn ghost" data-close>关闭</button>`,
    onMount(root) {
      const switchTab = (tab) => {
        root.querySelectorAll('[data-evidence]').forEach((b) => b.classList.toggle('is-active', b.dataset.evidence === tab));
        root.querySelector('#evidenceCitations').hidden = tab !== 'citations';
        root.querySelector('#evidenceTrace').hidden = tab !== 'trace';
      };
      root.querySelectorAll('[data-evidence]').forEach((b) => b.addEventListener('click', () => switchTab(b.dataset.evidence)));
      root.querySelectorAll('[data-source-doc]').forEach((b) => b.addEventListener('click', () => openDocModal(b.dataset.sourceDoc)));
    }
  });
}

/* ---------------- 文档 ---------------- */
function renderDocs() {
  const tbody = $('#docRows');
  if (!tbody) return;
  const f = state.docFilter;
  let list = docs.filter((d) => {
    if (f.space !== 'all' && d.space !== f.space) return false;
    if (f.folder !== 'all' && d.folder !== f.folder) return false;
    if (f.status !== 'all' && d.status !== f.status) return false;
    if (f.fav && !d.fav) return false;
    if (f.q) {
      const q = f.q.toLowerCase();
      if (!(`${d.title} ${d.path} ${d.tags.join(' ')}`.toLowerCase().includes(q))) return false;
    }
    return true;
  });
  if (f.sort === 'name') list = list.slice().sort((a, b) => a.title.localeCompare(b.title, 'zh'));
  if (f.sort === 'size') list = list.slice().sort((a, b) => parseFloat(b.size) - parseFloat(a.size));
  tbody.innerHTML = list.length ? list.map((d) => `
    <tr data-doc="${d.id}">
      <td><div class="doc-name-row">
        <button type="button" class="doc-fav ${d.fav ? 'is-on' : ''}" data-fav-doc="${d.id}" title="${d.fav ? '取消收藏' : '收藏'}">${icon('star', 'ic ic-12')}</button>
        <span class="doc-ico">${icon('file')}</span>
        <span class="doc-name-text"><b>${escapeHTML(d.title)}</b><span>${d.tags.join(' · ')}</span></span>
      </div></td>
      <td><span class="doc-path">${escapeHTML(d.path)}</span></td>
      <td><div class="tag-list">${d.tags.map((t) => `<span class="tag">${escapeHTML(t)}</span>`).join('')}</div></td>
      <td><span style="font-size:10px;color:var(--text-3)">${escapeHTML(d.updated)}</span></td>
      <td><span class="pill tiny ${d.status === '已索引' ? 'ok' : 'warn'}"><i></i>${d.status}</span></td>
      <td class="num" style="font-size:10px;color:var(--text-3)">${d.size}</td>
    </tr>`).join('') : `<tr><td colspan="6"><div class="empty-mini">没有匹配的文档</div></td></tr>`;
  if ($('#docCount')) $('#docCount').textContent = `${list.length ? 128 : 0} 篇文档 · 12,480 个检索块`;
  const favCount = docs.filter((d) => d.fav).length;
  if ($('#docFavCount')) $('#docFavCount').textContent = favCount;
  if ($('#docFavBtn')) $('#docFavBtn').classList.toggle('is-active', !!f.fav);
}

function docVersions(d) {
  const current = parseInt(String(d.ver).replace(/[^\d]/g, ''), 10) || 1;
  const list = [{ ver: d.ver, at: d.updated, by: '梁', note: '当前版本', current: true }];
  if (current > 1) list.push({ ver: `v${current - 1}`, at: '昨天 16:20', by: 'AI · Cursor', note: '补充结构与说明' });
  if (current > 2) list.push({ ver: 'v1', at: '11-20 09:14', by: '人工', note: '初始版本' });
  return list;
}

function openVersionHistory(d) {
  const versions = docVersions(d);
  openModal({
    title: '版本历史', sub: `${d.title} · ${d.ver}`, size: 'md',
    body: `<div class="version-list">${versions.map((v) => `<div class="version-item ${v.current ? 'is-current' : ''}">
      <span class="version-dot"></span>
      <div><b>${v.ver}${v.current ? ' · 当前' : ''}</b><div><span>${v.at} · ${v.by}</span><span> · ${v.note}</span></div></div>
      <span class="spacer"></span>
      ${v.current ? '<span class="pill tiny ok"><i></i>已发布</span>' : `<button type="button" class="btn ghost" data-view-version="${v.ver}">查看差异</button>`}
    </div>`).join('')}</div>`,
    footer: `<span class="muted small" style="margin-right:auto">版本快照保存在业务库，可追溯</span><button type="button" class="btn ghost" data-close>关闭</button>`,
    onMount(root) {
      root.querySelectorAll('[data-view-version]').forEach((b) => b.addEventListener('click', () => openVersionDiff(d, b.dataset.viewVersion)));
    }
  });
}

function openVersionDiff(d, ver) {
  const diff = [
    { t: 'hunk', text: `@@ ${ver} → ${d.ver} @@` },
    { t: 'meta', text: `文件：${d.path}` },
    { t: 'ctx', text: '# 章节结构' },
    { t: 'del', text: '-外部工具可直接写入正文。' },
    { t: 'add', text: '+外部工具不直接改正文，写入先进入 pending/。' },
    { t: 'add', text: '+审批通过后串行提交 Git，并触发增量索引。' },
    { t: 'ctx', text: '## 审计' }
  ];
  openModal({
    title: '版本差异', sub: `${d.title} · ${ver} → ${d.ver}`, size: 'lg',
    body: `<div class="diff-toolbar"><span>${ver}</span>${icon('arrow-right', 'ic ic-12')}<span>${d.ver}</span><span class="diff-stats"><span class="add">+${diff.filter((x) => x.t === 'add').length}</span><span class="del">-${diff.filter((x) => x.t === 'del').length}</span></span></div>${diffHTML(diff)}
      <div class="modal-note" style="margin-top:12px">${icon('info', 'ic ic-14')}<span>版本差异只用于审阅，不会回写正文。</span></div>`,
    footer: `<span class="spacer"></span><button type="button" class="btn ghost" data-close>关闭</button>`
  });
}

function openDocModal(id) {
  const d = docs.find((x) => x.id === id);
  if (!d) return;
  const versions = docVersions(d);
  openModal({
    title: escapeHTML(d.title), sub: escapeHTML(d.path), size: 'lg',
    body: `<div class="modal-meta-grid">
      <div><span>空间</span><b>${d.space}</b></div>
      <div><span>更新时间</span><b>${escapeHTML(d.updated)}</b></div>
      <div><span>状态</span><b>${d.status}</b></div>
      <div><span>版本 / 大小</span><b>${d.ver} · ${d.size}</b></div>
    </div>
    <div class="reader-tabs" id="readerTabs">
      <button type="button" data-reader="preview" class="is-active">预览</button>
      <button type="button" data-reader="versions">版本 · ${versions.length}</button>
      <button type="button" data-reader="info">信息</button>
    </div>
    <div class="reader-panel" id="readerPreview"><div class="doc-preview">${d.body}</div></div>
    <div class="reader-panel" id="readerVersions" hidden>
      <div class="version-list">${versions.map((v) => `<div class="version-item ${v.current ? 'is-current' : ''}">
        <span class="version-dot"></span>
        <div><b>${v.ver}${v.current ? ' · 当前' : ''}</b><div><span>${v.at} · ${v.by}</span><span> · ${v.note}</span></div></div>
        <span class="spacer"></span>
        ${v.current ? '<span class="pill tiny ok"><i></i>已发布</span>' : `<button type="button" class="btn ghost" data-doc-version="${v.ver}">查看差异</button>`}
      </div>`).join('')}</div>
    </div>
    <div class="reader-panel" id="readerInfo" hidden>
      <div class="doc-info-grid">
        <div><span>路径</span><b>${escapeHTML(d.path)}</b></div>
        <div><span>检索块</span><b>${Math.round(parseFloat(d.size) * 7.8)} 块</b></div>
        <div><span>标签</span><b>${d.tags.join(' · ')}</b></div>
        <div><span>索引模型</span><b>bge-m3 · 384d</b></div>
        <div><span>最近重建</span><b>今天 10:28</b></div>
        <div><span>提交</span><b>8f3a2c1</b></div>
      </div>
      <div class="modal-note">${icon('shield', 'ic ic-14')}<span>正文来自 Markdown 记忆树，索引可由正文重建。</span></div>
    </div>`,
    footer: `<button type="button" class="btn ghost reader-fav-btn ${d.fav ? 'is-on' : ''}" id="docFavModal">${icon('star', 'ic ic-14')}<span>${d.fav ? '已收藏' : '收藏'}</span></button><button type="button" class="btn ghost" id="docHistoryBtn">${icon('history', 'ic ic-14')}版本历史</button><span class="spacer"></span><button type="button" class="btn ghost" id="docRebuild">${icon('refresh', 'ic ic-14')}重建索引</button>`,
    onMount(root) {
      const switchReader = (tab) => {
        root.querySelectorAll('[data-reader]').forEach((b) => b.classList.toggle('is-active', b.dataset.reader === tab));
        root.querySelector('#readerPreview').hidden = tab !== 'preview';
        root.querySelector('#readerVersions').hidden = tab !== 'versions';
        root.querySelector('#readerInfo').hidden = tab !== 'info';
      };
      root.querySelectorAll('[data-reader]').forEach((b) => b.addEventListener('click', () => switchReader(b.dataset.reader)));
      root.querySelector('#docHistoryBtn')?.addEventListener('click', () => { closeModal(); openVersionHistory(d); });
      root.querySelector('#docFavModal')?.addEventListener('click', () => toggleDocFavorite(d.id, true));
      root.querySelector('#docRebuild')?.addEventListener('click', () => { toast('已排队重建该文档索引'); closeModal(); });
      root.querySelectorAll('[data-doc-version]').forEach((b) => b.addEventListener('click', () => openVersionDiff(d, b.dataset.docVersion)));
    }
  });
}

function toggleDocFavorite(id, fromModal = false) {
  const d = docs.find((x) => x.id === id);
  if (!d) return;
  d.fav = !d.fav;
  if (d.fav) favoriteDocs.add(d.id); else favoriteDocs.delete(d.id);
  renderDocs();
  if (fromModal) {
    const btn = $('#docFavModal');
    if (btn) {
      btn.classList.toggle('is-on', d.fav);
      btn.innerHTML = `${icon('star', 'ic ic-14')}<span>${d.fav ? '已收藏' : '收藏'}</span>`;
    }
  }
  toast(d.fav ? '已收藏该文档' : '已取消收藏', d.fav ? 'ok' : 'warn');
}

function openImportModal() {
  openModal({
    title: '导入文档', sub: 'Markdown 会先进入暂存区，索引可重建', size: 'md',
    body: `<div class="form-modal">
      <div class="drop-zone" id="dropZone">
        <span class="drop-ico">${icon('upload')}</span>
        <b>拖入 Markdown 文件</b>
        <span>或 <button type="button" class="link-btn" id="pickFile">选择文件</button></span>
        <small>支持 .md · 单文件不超过 5 MB</small>
      </div>
      <div id="fileList" class="file-list"></div>
      <div class="form-row" style="margin-top:14px">
        <label class="field" style="margin:0"><span>目标空间</span><select id="importSpace"><option>个人</option><option>工作</option><option>资料</option></select></label>
        <label class="field" style="margin:0"><span>目录</span><select id="importFolder"><option>规范</option><option>项目</option><option>会议</option><option>网关</option><option>手册</option></select></label>
      </div>
      <label class="check" style="margin-top:14px"><input type="checkbox" checked><i></i><span>导入后自动建立索引</span></label>
    </div>`,
    footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="doImport">开始导入</button>`,
    onMount(root) {
      let files = [];
      const list = root.querySelector('#fileList');
      const addFile = () => {
        files.push('2026-11-29-知识库周报.md');
        list.innerHTML = files.map((f, i) => `<div class="file-row">${icon('file', 'ic ic-14')}<span>${f}</span><b>添加成功</b><button type="button" class="mini-icon" data-file="${i}">${icon('x', 'ic ic-12')}</button></div>`).join('');
      };
      root.querySelector('#pickFile')?.addEventListener('click', addFile);
      root.querySelector('#dropZone')?.addEventListener('click', (e) => { if (!e.target.closest('button')) addFile(); });
      root.querySelector('#doImport')?.addEventListener('click', () => {
        if (!files.length) { toast('请先选择文件', 'warn'); return; }
        docs.unshift({
          id: `d${Date.now()}`, title: '2026-11-29 知识库周报', path: `${root.querySelector('#importSpace').value} / ${root.querySelector('#importFolder').value} / 知识库周报.md`,
          space: root.querySelector('#importSpace').value, folder: root.querySelector('#importFolder').value, tags: ['周报'], updated: '刚刚', status: '待索引', size: '6 KB', ver: 'v1',
          body: '<h1>2026-11-29 知识库周报</h1><p>本周新增 6 篇文档，重建索引 312 块。</p><h2>下周计划</h2><ul><li>补充中文评测集</li><li>检查待审批写入</li></ul>'
        });
        renderDocs();
        closeModal();
        toast('已导入 1 篇文档 · 等待索引');
      });
      root.querySelectorAll('[data-file]').forEach((b) => b.addEventListener('click', () => { files.splice(Number(b.dataset.file), 1); b.closest('.file-row').remove(); }));
    }
  });
}

function openFolderModal(kind = 'folder') {
  openModal({
    title: kind === 'space' ? '新建空间' : '新建目录', sub: '目录会映射到记忆树', size: 'sm',
    body: `<div class="form-modal"><label class="field"><span>名称</span><input type="text" id="folderName" placeholder="${kind === 'space' ? '例如：研究' : '例如：实验记录'}"></label></div>`,
    footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="saveFolder">创建</button>`,
    onMount(root) {
      root.querySelector('#saveFolder')?.addEventListener('click', () => {
        const name = root.querySelector('#folderName').value.trim();
        if (!name) { toast('请输入名称', 'warn'); return; }
        closeModal(); toast(`${kind === 'space' ? '空间' : '目录'}「${name}」已创建`);
      });
    }
  });
}

/* ---------------- 审批 ---------------- */
function renderApprovals() {
  const tbody = $('#approvalRows');
  if (!tbody) return;
  const q = ($('#approvalSearch')?.value || '').trim().toLowerCase();
  let list = approvals.filter((a) => {
    if (state.approvalFilter === 'pending' && a.status !== 'pending') return false;
    if (state.approvalFilter === 'approved' && a.status !== 'approved') return false;
    if (state.approvalFilter === 'rejected' && a.status !== 'rejected') return false;
    if (q && !(`${a.title} ${a.file} ${a.source}`.toLowerCase().includes(q))) return false;
    return true;
  });
  const visiblePending = list.filter((a) => a.status === 'pending');
  state.selectedApprovals = new Set([...state.selectedApprovals].filter((id) => visiblePending.some((a) => a.id === id)));
  tbody.innerHTML = list.length ? list.map((a) => `
    <tr data-approval="${a.id}" class="${state.selectedApprovals.has(a.id) ? 'is-selected' : ''}">
      <td class="check-col">${a.status === 'pending' ? `<label class="check"><input type="checkbox" class="row-check" data-check-approval="${a.id}" ${state.selectedApprovals.has(a.id) ? 'checked' : ''}><i></i></label>` : ''}</td>
      <td><div class="request-cell"><b>${escapeHTML(a.title)}</b><span>${a.op} · +${a.add} / -${a.del}</span></div></td>
      <td><span class="source-chip"><span class="source-logo ${a.sourceType}">${a.sourceType === 'cursor' ? 'C' : a.sourceType === 'claude' ? 'CL' : a.sourceType === 'aice' ? 'A' : '人'}</span>${escapeHTML(a.source)}</span></td>
      <td><span class="doc-path">${escapeHTML(a.file)}</span></td>
      <td><span class="risk ${a.risk}">${a.riskText}</span></td>
      <td><span class="log-time">${escapeHTML(a.time)}</span></td>
      <td><span class="status-dot ${a.status}"><i></i>${a.status === 'pending' ? '待处理' : a.status === 'approved' ? '已通过' : '已拒绝'}</span></td>
      <td><span class="row-go">${icon('chev-r', 'ic ic-12')}</span></td>
    </tr>`).join('') : `<tr><td colspan="8"><div class="empty-mini">${state.approvalFilter === 'pending' ? '没有待处理的审批' : '暂无记录'}</div></td></tr>`;
  const pendingCount = approvals.filter((a) => a.status === 'pending').length;
  if ($('#approvalTabCount')) { $('#approvalTabCount').textContent = pendingCount; $('#approvalTabCount').hidden = pendingCount === 0; }
  if ($('#approvalCount')) $('#approvalCount').textContent = state.approvalFilter === 'pending' ? `${pendingCount} 条待处理` : `${list.length} 条记录`;
  updateBulkBar(visiblePending);
  updateBadges();
}

function updateBulkBar(visiblePending = approvals.filter((a) => a.status === 'pending')) {
  const bar = $('#approvalBulk');
  if (!bar) return;
  const count = state.selectedApprovals.size;
  if ($('#approvalSelectedCount')) $('#approvalSelectedCount').textContent = count;
  const selectedHigh = visiblePending.filter((a) => state.selectedApprovals.has(a.id) && a.risk === 'high').length;
  if ($('#approvalBulkHint')) $('#approvalBulkHint').textContent = selectedHigh ? `${selectedHigh} 项高风险需单独审批` : '高风险项需单独审批';
  bar.hidden = count === 0;
  const all = $('#approvalSelectAll');
  if (all) {
    const selectable = visiblePending;
    const sel = selectable.filter((a) => state.selectedApprovals.has(a.id)).length;
    all.checked = selectable.length > 0 && sel === selectable.length;
    all.indeterminate = sel > 0 && sel < selectable.length;
    all.disabled = selectable.length === 0;
  }
}

function batchApproveSelected() {
  const selected = approvals.filter((a) => a.status === 'pending' && state.selectedApprovals.has(a.id));
  const eligible = selected.filter((a) => a.risk !== 'high');
  const blocked = selected.length - eligible.length;
  if (!eligible.length) {
    toast('高风险项需单独审批，请逐条处理', 'warn');
    return;
  }
  eligible.forEach((a) => {
    a.status = 'approved';
    a.commit = Math.random().toString(16).slice(2, 9);
    pushAuditLog(`批量批准${a.op}`, a.file, 'success', a.commit, '批量审批通过，已加入提交队列。', '审批');
  });
  state.selectedApprovals.clear();
  renderApprovals();
  renderKpis();
  toast(`已批准 ${eligible.length} 项${blocked ? `，${blocked} 项高风险需单独处理` : ''}`);
}

function diffHTML(diff) {
  let lineNo = 0;
  const rows = diff.map((l) => {
    if (l.t === 'hunk') return `<div class="diff-line hunk"><span class="ln"></span><span class="tx">${escapeHTML(l.text)}</span></div>`;
    if (l.t === 'meta') return `<div class="diff-line meta"><span class="ln"></span><span class="tx">${escapeHTML(l.text)}</span></div>`;
    lineNo++;
    return `<div class="diff-line ${l.t === 'add' ? 'add' : l.t === 'del' ? 'del' : ''}"><span class="ln">${lineNo}</span><span class="tx">${escapeHTML(l.text)}</span></div>`;
  }).join('');
  return `<div class="diff">${rows}</div>`;
}

function openApprovalModal(id) {
  const a = approvals.find((x) => x.id === id);
  if (!a) return;
  const isPending = a.status === 'pending';
  openModal({
    title: '审批请求', sub: `${a.op} · ${a.file}`, size: 'lg',
    body: `
      <div class="modal-meta-grid">
        <div><span>来源</span><b>${escapeHTML(a.source)}</b></div>
        <div><span>风险等级</span><b>${a.riskText}</b></div>
        <div><span>请求时间</span><b>${escapeHTML(a.time)}</b></div>
        <div><span>变更规模</span><b>+${a.add} / -${a.del}</b></div>
      </div>
      <div class="modal-section-title">变更目的</div>
      <p style="margin:0 0 4px;font-size:11px;color:var(--text-2);line-height:1.6">${escapeHTML(a.reason)}</p>
      <div class="modal-section-title" style="display:flex;align-items:center">差异预览<span class="diff-stats"><span class="add">+${a.add}</span><span class="del">-${a.del}</span></span></div>
      ${diffHTML(a.diff)}
      ${a.status !== 'pending' ? `<div style="margin-top:12px" class="modal-note">${icon('info', 'ic ic-14')}<span>该请求已${a.status === 'approved' ? '通过' : '拒绝'}${a.commit ? `，提交 ${a.commit}` : ''}。</span></div>` : ''}
    `,
    footer: isPending
      ? `<button type="button" class="btn danger-ghost" id="rejectApproval">拒绝</button><span class="spacer"></span><button type="button" class="btn ghost" data-close>稍后处理</button><button type="button" class="btn primary" id="approveApproval">${icon('check', 'ic ic-14')}批准并提交</button>`
      : `<span class="status-dot ${a.status}" style="margin-right:auto"><i></i>${a.status === 'approved' ? '已通过' : '已拒绝'}</span><button type="button" class="btn ghost" data-close>关闭</button>`,
    onMount(root) {
      root.querySelectorAll('[data-close]').forEach((b) => b.addEventListener('click', closeModal));
      root.querySelector('#approveApproval')?.addEventListener('click', () => {
        a.status = 'approved';
        a.commit = Math.random().toString(16).slice(2, 9);
        pushAuditLog(`批准${a.op}`, a.file, 'success', a.commit, '审批通过后串行提交 Git，索引同步已排队。', '审批');
        closeModal();
        renderApprovals();
        renderKpis();
        toast(`已批准并提交 · ${a.commit}`);
      });
      root.querySelector('#rejectApproval')?.addEventListener('click', () => openRejectModal(a));
    }
  });
}

function openRejectModal(a) {
  openModal({
    title: '拒绝审批', sub: a.title, size: 'sm',
    body: `<div class="form-modal"><label class="field"><span>拒绝原因（会写入日志）</span><textarea id="rejectReason" placeholder="例如：未提供备份，暂不允许删除"></textarea></label></div>`,
    footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn danger" id="confirmReject">确认拒绝</button>`,
    onMount(root) {
      root.querySelector('[data-close]')?.addEventListener('click', closeModal);
      root.querySelector('#confirmReject')?.addEventListener('click', () => {
        const reason = root.querySelector('#rejectReason').value.trim() || '未填写原因';
        a.status = 'rejected';
        pushAuditLog(`拒绝${a.op}`, a.file, 'fail', '—', `拒绝原因：${reason}`, '审批');
        closeModal();
        renderApprovals();
        renderKpis();
        toast('已拒绝该请求', 'warn');
      });
    }
  });
}

function pushAuditLog(action, target, result, commit, detail, type) {
  logs.unshift({
    id: `l${Date.now()}`, time: timeNow(), actorType: 'human', actor: '人工', action, target,
    result, commit, type, range: 'today', detail
  });
  renderLogs();
}

function updateBadges() {
  const pending = approvals.filter((a) => a.status === 'pending').length;
  const nav = $('#navApprovalBadge');
  if (nav) { nav.textContent = pending; nav.hidden = pending === 0; }
  if ($('#kpiPending')) $('#kpiPending').textContent = pending;
  if ($('#sbPending')) $('#sbPending').textContent = pending;
  if ($('#approvalTabCount')) { $('#approvalTabCount').textContent = pending; $('#approvalTabCount').hidden = pending === 0; }
  if ($('#apprStatPending')) $('#apprStatPending').textContent = pending;
}

/* ---------------- 工具 ---------------- */
function renderTools() {
  const grid = $('#toolsGrid');
  if (!grid) return;
  grid.innerHTML = tools.map((t) => {
    const statusMap = { connected: ['ok', '已连接'], paused: ['warn', '已暂停'], disconnected: ['subtle', '未连接'] };
    const [cls, text] = statusMap[t.status];
    return `<section class="card tool-card">
      <div class="tool-top">
        <span class="tool-icon" style="background:${t.color}">${t.icon}</span>
        <div class="tool-info"><h3>${escapeHTML(t.name)}<span class="pill ${cls} tiny"><i></i>${text}</span></h3><p>${escapeHTML(t.kind)}</p></div>
        <label class="switch" title="${t.status === 'connected' ? '停用' : '启用'}"><input type="checkbox" data-tool-toggle="${t.id}" ${t.status === 'connected' ? 'checked' : ''}><i></i></label>
      </div>
      <div class="tool-cap-row">${t.caps.map((c) => `<span class="cap ${['删除','SQL','脚本'].includes(c) ? 'high' : ''}">${c}</span>`).join('')}<span class="cap">${escapeHTML(t.endpoint)}</span></div>
      <div class="tool-foot"><div class="tool-meta"><b>${t.calls} 次调用</b><span>最近 ${escapeHTML(t.last)}</span></div><button type="button" class="tool-test" data-tool-test="${t.id}">${icon('flask', 'ic ic-12')}测试</button><button type="button" class="link-btn" data-tool-config="${t.id}">权限配置</button></div>
    </section>`;
  }).join('');
}

function renderCalls() {
  const tbody = $('#callRows');
  if (!tbody) return;
  tbody.innerHTML = calls.length ? calls.map((c) => `
    <tr>
      <td><span class="source-chip"><span class="source-logo" style="background:var(--panel-3)">${c.tool.slice(0, 1)}</span>${escapeHTML(c.tool)}</span></td>
      <td><span class="cap">${c.cap}</span></td>
      <td><span class="doc-path">${escapeHTML(c.target)}</span></td>
      <td><span class="log-time">${c.cost}</span></td>
      <td><span class="result-pill ${c.result === '成功' ? 'success' : c.result === '待审批' ? 'pending' : 'fail'}">${c.result}</span></td>
      <td><span class="log-time">${c.time}</span></td>
    </tr>`).join('') : '<tr><td colspan="6"><div class="empty-mini">暂无工具调用，外部客户端通过 MCP 调用后会显示在这里</div></td></tr>';
}

function testToolConnection(id, btn) {
  const t = tools.find((x) => x.id === id);
  if (!t || !btn) return;
  if (btn.classList.contains('is-testing')) return;
  const original = btn.innerHTML;
  btn.classList.add('is-testing');
  btn.innerHTML = `${icon('refresh', 'ic ic-12')}测试中`;
  setTimeout(() => {
    btn.classList.remove('is-testing');
    btn.innerHTML = original;
    if (t.status === 'disconnected') {
      toast(`${t.name} 连接超时 · 端点无响应`, 'danger');
    } else if (t.status === 'paused') {
      toast(`${t.name} 已暂停，未发起连接`, 'warn');
    } else {
      const ms = 60 + Math.floor(Math.random() * 90);
      t.last = '刚刚';
      renderTools();
      toast(`${t.name} 连接正常 · ${ms} ms`);
    }
  }, 850);
}

function openToolConfig(id) {
  const t = tools.find((x) => x.id === id);
  if (!t) return;
  const caps = [
    { name: '读取', desc: '检索与读取正文', checked: t.caps.includes('读取') },
    { name: '写入', desc: '写入 pending 暂存区', checked: t.caps.includes('写入') },
    { name: '删除', desc: '删除文档，需人工审批', checked: false, high: true },
    { name: 'SQL', desc: '查询业务数据库，需审批', checked: t.caps.includes('查询'), high: true },
    { name: '脚本', desc: '执行本地脚本，需审批', checked: false, high: true },
    { name: '联网', desc: '访问外部网络', checked: false }
  ];
  openModal({
    title: `${t.name} 权限配置`, sub: t.kind, size: 'md',
    body: `<div class="toggle-list">${caps.map((c) => `
      <div class="toggle-row"><div><b>${c.name}${c.high ? ' <span class="risk high" style="margin-left:4px">高风险</span>' : ''}</b><span>${c.desc}</span></div><label class="switch"><input type="checkbox" ${c.checked ? 'checked' : ''}><i></i></label></div>`).join('')}</div>
      <div class="form-row" style="margin-top:14px">
        <label class="field" style="margin:0"><span>每分钟限流</span><div class="input-suffix"><input type="number" value="120"><em>次</em></div></label>
        <label class="field" style="margin:0"><span>允许空间</span><select><option>全部空间</option><option>仅个人</option><option>仅工作</option></select></label>
      </div>
      <div class="modal-note" style="margin-top:14px">${icon('shield', 'ic ic-14')}<span>删除、SQL 与脚本执行即使授权，仍需人工审批。</span></div>`,
    footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="saveToolCaps">保存权限</button>`,
    onMount(root) {
      root.querySelector('[data-close]')?.addEventListener('click', closeModal);
      root.querySelector('#saveToolCaps')?.addEventListener('click', () => { closeModal(); toast(`${t.name} 权限已更新`); });
    }
  });
}

function openAddToolModal() {
  openModal({
    title: '新增工具', sub: '通过 MCP 或 HTTP 接入', size: 'md',
    body: `<div class="form-modal">
      <div class="form-row"><label class="field"><span>工具名称</span><input type="text" placeholder="例如：Raycast"></label><label class="field"><span>接入方式</span><select><option>MCP</option><option>HTTP</option></select></label></div>
      <label class="field"><span>服务端点</span><input type="text" placeholder="mcp://local-tool"></label>
      <label class="field"><span>说明</span><input type="text" placeholder="可选"></label>
      <div class="modal-section-title">初始能力</div>
      <div class="cap-picker">${['读取', '写入', '删除', 'SQL', '脚本', '联网'].map((c) => `<label class="cap-check"><input type="checkbox" ${c === '读取' ? 'checked' : ''}><span>${c}</span></label>`).join('')}</div>
    </div>`,
    footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="createTool">创建并签发令牌</button>`,
    onMount(root) {
      root.querySelector('[data-close]')?.addEventListener('click', closeModal);
      root.querySelector('#createTool')?.addEventListener('click', () => {
        const input = root.querySelector('.form-modal input[type="text"]');
        const name = input.value.trim() || '新工具';
        tools.push({ id: `t${Date.now()}`, name, kind: '自定义 · MCP', icon: name.slice(0, 1).toUpperCase(), color: '#0f9d77', status: 'connected', caps: ['读取'], calls: '0', last: '刚刚', endpoint: 'mcp://local-tool' });
        renderTools();
        closeModal();
        toast(`工具「${name}」已接入`);
      });
    }
  });
}

/* ---------------- 变更日志 ---------------- */
function filteredLogs() {
  const f = state.logFilter;
  return logs.filter((l) => {
    if (f.actor !== 'all' && l.actorType !== f.actor) return false;
    if (f.type !== 'all' && l.type !== f.type) return false;
    if (f.range === 'today' && l.range !== 'today') return false;
    if (f.q && !(`${l.action} ${l.target} ${l.actor} ${l.commit}`.toLowerCase().includes(f.q.toLowerCase()))) return false;
    return true;
  }).slice().sort((a, b) => {
    const A = logTimeValue(a);
    const B = logTimeValue(b);
    if (A.rank !== B.rank) return A.rank - B.rank;
    return B.seconds - A.seconds;
  });
}

function logDayKey(l) {
  if (l.time.startsWith('昨天')) return '昨天';
  const m = l.time.match(/^\d{2}-\d{2}/);
  return m ? m[0] : '今天';
}

function logTimeValue(l) {
  const day = logDayKey(l);
  const rank = day === '今天' ? 0 : day === '昨天' ? 1 : 2;
  const time = l.time.replace(/^昨天\s*/, '').replace(/^\d{2}-\d{2}\s*/, '');
  const parts = time.split(':').map(Number);
  return { rank, seconds: (parts[0] || 0) * 3600 + (parts[1] || 0) * 60 + (parts[2] || 0) };
}

function renderLogs() {
  const tbody = $('#logRows');
  if (!tbody) return;
  const f = state.logFilter;
  const list = filteredLogs();
  let lastDay = '';
  tbody.innerHTML = list.length ? list.map((l) => {
    let groupRow = '';
    const day = logDayKey(l);
    if (f.range !== 'today' && day !== lastDay) {
      lastDay = day;
      groupRow = `<tr class="log-day-row"><td colspan="7"><span>${day}</span><i></i><em>${list.filter((x) => logDayKey(x) === day).length} 条</em></td></tr>`;
    }
    return `${groupRow}<tr data-log="${l.id}">
      <td><span class="log-time">${escapeHTML(l.time)}</span></td>
      <td><span class="log-actor"><span class="actor-mark ${l.actorType}">${l.actorType === 'ai' ? 'AI' : l.actorType === 'human' ? '人' : 'S'}</span>${escapeHTML(l.actor)}</span></td>
      <td><span class="log-action">${escapeHTML(l.action)}</span></td>
      <td><span class="log-target">${escapeHTML(l.target)}</span></td>
      <td><span class="result-pill ${l.result === 'success' ? 'success' : l.result === 'fail' ? 'fail' : 'pending'}">${l.result === 'success' ? '成功' : l.result === 'fail' ? '失败' : '待处理'}</span></td>
      <td>${l.commit !== '—' ? `<span class="commit-pill">${escapeHTML(l.commit)}</span>` : '<span class="muted" style="font-size:9px">—</span>'}</td>
      <td><span class="row-go">${icon('chev-r', 'ic ic-12')}</span></td>
    </tr>`;
  }).join('') : `<tr><td colspan="7"><div class="empty-mini">没有匹配的记录</div></td></tr>`;
  if ($('#logCount')) $('#logCount').textContent = `${f.range === 'today' ? '今天' : f.range === '7' ? '近 7 天' : '近 30 天'} · ${list.length} 条记录`;
  if ($('#logSumTotal')) $('#logSumTotal').textContent = list.length;
  if ($('#logSumAuto')) $('#logSumAuto').textContent = list.filter((l) => l.actorType === 'system').length;
  if ($('#logSumHuman')) $('#logSumHuman').textContent = list.filter((l) => l.actorType === 'human').length;
  if ($('#logSumFail')) $('#logSumFail').textContent = list.filter((l) => l.result === 'fail').length;
}

function exportAuditCsv() {
  const list = filteredLogs();
  const esc = (v) => `"${String(v).replace(/"/g, '""')}"`;
  const rows = [['时间', '来源', '操作', '目标', '结果', '提交', '类型']];
  list.forEach((l) => rows.push([l.time, l.actor, l.action, l.target, l.result === 'success' ? '成功' : l.result === 'fail' ? '失败' : '待处理', l.commit, l.type]));
  const csv = '\uFEFF' + rows.map((r) => r.map(esc).join(',')).join('\r\n');
  const blob = new Blob([csv], { type: 'text/csv;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = `aice-audit-${new Date().toISOString().slice(0, 10)}.csv`;
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
  toast(`已导出 ${list.length} 条审计记录`);
}

function rollbackCommit(l) {
  openModal({
    title: '回滚提交', sub: `${l.commit} · ${l.target}`, size: 'sm',
    body: `<div class="modal-note">${icon('warning', 'ic ic-14')}<span>回滚会生成一次新的补偿提交，不会改写历史。</span></div><p style="margin:10px 0 0;font-size:10.5px;color:var(--text-2)">目标：${escapeHTML(l.target)}</p>`,
    footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn danger" id="confirmRollback">确认回滚</button>`,
    onMount(root) {
      root.querySelector('#confirmRollback')?.addEventListener('click', () => {
        const stamp = Math.random().toString(16).slice(2, 9);
        pushAuditLog('回滚提交', l.target, 'success', stamp, `回滚 ${l.commit}，已生成补偿提交。`, '审批');
        closeModal();
        toast(`已生成补偿提交 · ${stamp}`);
      });
    }
  });
}

function openLogModal(id) {
  const l = logs.find((x) => x.id === id);
  if (!l) return;
  const canRollback = l.commit !== '—' && ['写入', '审批'].includes(l.type);
  openModal({
    title: '变更详情', sub: `${l.action} · ${l.target}`, size: 'lg',
    body: `<div class="modal-meta-grid">
      <div><span>时间</span><b>${escapeHTML(l.time)}</b></div>
      <div><span>来源</span><b>${escapeHTML(l.actor)}</b></div>
      <div><span>类型</span><b>${l.type}</b></div>
      <div><span>提交</span><b>${l.commit === '—' ? '无' : l.commit}</b></div>
    </div>
    <div class="modal-section-title">说明</div>
    <p style="margin:0;font-size:11px;color:var(--text-2);line-height:1.6">${escapeHTML(l.detail)}</p>
    ${l.diff ? `<div class="modal-section-title">差异预览</div>${diffHTML(l.diff)}` : ''}`,
    footer: `${canRollback ? `<button type="button" class="btn ghost danger-text" id="rollbackBtn">${icon('history', 'ic ic-14')}回滚此提交</button>` : ''}<span class="spacer"></span>${l.commit !== '—' ? `<button type="button" class="btn ghost" data-copy="${escapeHTML(l.commit)}">复制提交号</button>` : ''}<button type="button" class="btn ghost" data-close>关闭</button>`,
    onMount(root) {
      root.querySelector('#rollbackBtn')?.addEventListener('click', () => rollbackCommit(l));
    }
  });
}

/* ---------------- 模型与人设 ---------------- */
function syncModelTabUI() {
  const persona = state.modelTab === 'persona';
  $$('#modelTabs button').forEach((b) => b.classList.toggle('is-active', b.dataset.tab === state.modelTab));
  const access = $('#modelAccessPanel');
  const personaPanel = $('#personaPanel');
  if (access) access.hidden = persona;
  if (personaPanel) personaPanel.hidden = !persona;
  if ($('#modelTabHint')) $('#modelTabHint').textContent = persona ? '人设控制回答风格与引用策略' : `默认问答模型 · ${defaultModel()?.name || '未设置'}`;
}

function renderModels() {
  const list = $('#modelList');
  if (!list) return;
  list.innerHTML = models.map((m, i) => `
    <button type="button" class="model-item ${i === state.selectedModel ? 'is-active' : ''}" data-model="${i}">
      <span class="model-mark">${m.name.slice(0, 2).toUpperCase()}</span>
      <span class="model-item-info"><b>${escapeHTML(m.name)}</b><span>${escapeHTML(m.provider)}</span></span>
      ${m.id === state.defaultModelId ? '<span class="default-mark">默认</span>' : ''}
      <span class="status-dot ${m.status === 'ok' ? 'approved' : 'pending'}"><i></i>${m.statusText}</span>
    </button>`).join('');
  fillModelForm();
  syncModelTabUI();
}

function fillModelForm() {
  const m = models[state.selectedModel];
  if (!m) return;
  $('#modelFormName').textContent = m.name;
  $('#modelFormProvider').textContent = m.provider;
  $('#modelBase').value = m.base;
  $('#modelKey').value = m.key;
  $('#modelName').value = m.name;
  $('#modelCtx').value = m.ctx;
  $('#modelTemp').value = m.temp;
  $('#tempVal').textContent = Number(m.temp).toFixed(1);
  $('#modelMax').value = m.max;
  $('#modelTimeout').value = m.timeout;
  $('#modelUse').value = m.use;
  $('#modelEnabled').checked = m.enabled;
  const pill = $('#modelFormName').parentElement.querySelector('.pill');
  if (pill) { pill.className = `pill ${m.status === 'ok' ? 'ok' : 'subtle'} tiny`; pill.innerHTML = `<i></i>${m.statusText}`; }
  const dm = defaultModel();
  if ($('#modelTabHint')) $('#modelTabHint').textContent = `默认问答模型 · ${dm?.name || '未设置'}`;
  const defaultBtn = $('#setDefaultModel');
  if (defaultBtn) {
    const isDefault = m.id === state.defaultModelId;
    defaultBtn.disabled = isDefault;
    defaultBtn.classList.toggle('is-default', isDefault);
    defaultBtn.innerHTML = `${icon('star', 'ic ic-12')}<span>${isDefault ? '当前默认' : '设为默认'}</span>`;
  }
}

function openAddModelModal() {
  openModal({
    title: '添加模型', sub: 'OpenAI 兼容接口', size: 'md',
    body: `<div class="form-modal">
      <div class="form-row"><label class="field"><span>显示名称</span><input type="text" id="newModelName" placeholder="例如：Qwen3-32B"></label><label class="field"><span>服务商</span><input type="text" id="newModelProvider" placeholder="本地 / OpenAI 兼容"></label></div>
      <label class="field"><span>API 地址</span><input type="text" id="newModelBase" placeholder="http://127.0.0.1:8080/v1"></label>
      <label class="field"><span>API Key</span><input type="password" id="newModelKey" placeholder="sk-..."></label>
    </div>`,
    footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="createModel">添加</button>`,
    onMount(root) {
      root.querySelector('[data-close]')?.addEventListener('click', closeModal);
      root.querySelector('#createModel')?.addEventListener('click', () => {
        const name = root.querySelector('#newModelName').value.trim() || '新模型';
        models.push({ id: `m${Date.now()}`, name, provider: root.querySelector('#newModelProvider').value.trim() || 'OpenAI 兼容', status: 'idle', statusText: '已添加', ctx: '32K', temp: 0.5, max: 2048, timeout: 60, base: root.querySelector('#newModelBase').value.trim(), key: root.querySelector('#newModelKey').value, use: '问答生成', enabled: false });
        state.selectedModel = models.length - 1;
        renderModels();
        closeModal();
        toast('模型已添加，请保存配置');
      });
    }
  });
}

function renderPersonas() {
  const grid = $('#personaGrid');
  if (!grid) return;
  grid.innerHTML = personas.map((p) => `
    <section class="card persona-card">
      <div class="persona-top">
        <span class="persona-avatar ${p.avatar}">${escapeHTML(p.name.slice(0, 1))}</span>
        <div class="persona-title"><h4>${escapeHTML(p.name)}</h4><span>${escapeHTML(p.tone)}</span></div>
        ${p.isDefault ? '<span class="pill blue tiny">默认</span>' : ''}
      </div>
      <p class="persona-desc">${escapeHTML(p.desc)}</p>
      <div class="persona-prompt">${escapeHTML(p.prompt)}</div>
      <div class="persona-meta"><span class="cap">${escapeHTML(p.model)}</span><span class="cap">温度 ${p.temp}</span><span class="cap">${escapeHTML(p.citation)}</span></div>
      <div class="persona-foot"><button type="button" class="btn ghost persona-test-btn" data-test-persona="${p.id}">${icon('flask', 'ic ic-12')}试聊</button><button type="button" class="btn ghost" data-edit-persona="${p.id}">${icon('edit', 'ic ic-12')}编辑</button><span class="spacer"></span>${p.isDefault ? '' : `<button type="button" class="link-btn" data-default-persona="${p.id}">设为默认</button>`}</div>
    </section>`).join('') + `<button type="button" class="card add-persona" id="addPersonaCard">${icon('plus')}<span>新建人设</span></button>`;
  grid.querySelectorAll('[data-test-persona]').forEach((b) => b.addEventListener('click', () => openPersonaPreview(b.dataset.testPersona)));
  grid.querySelectorAll('[data-edit-persona]').forEach((b) => b.addEventListener('click', () => openPersonaModal(b.dataset.editPersona)));
  grid.querySelectorAll('[data-default-persona]').forEach((b) => b.addEventListener('click', () => {
    personas.forEach((p) => p.isDefault = p.id === b.dataset.defaultPersona);
    renderPersonas(); toast('默认人设已更新');
  }));
  grid.querySelector('#addPersonaCard')?.addEventListener('click', () => openPersonaModal(null));
}

function openPersonaPreview(id) {
  const p = personas.find((x) => x.id === id);
  if (!p) return;
  openModal({
    title: `试聊 · ${p.name}`, sub: `${p.model} · 温度 ${p.temp} · ${p.citation}`, size: 'md',
    body: `<div class="persona-preview">
      <div class="persona-preview-head"><span class="persona-avatar ${p.avatar}">${escapeHTML(p.name.slice(0, 1))}</span><div><b>${escapeHTML(p.name)}</b><div><span>${escapeHTML(p.tone)} · 演示对话</span></div></div></div>
      <div class="persona-chat" id="previewChat">
        <div class="preview-bubble assistant">${escapeHTML(p.desc)}<br>你可以试着问一个问题，我会按这个人设回答。</div>
      </div>
      <div class="preview-compose"><input type="text" id="previewInput" placeholder="输入一条测试问题…" autocomplete="off"><button type="button" class="btn primary" id="previewSend">${icon('send', 'ic ic-14')}发送</button></div>
    </div>`,
    footer: `<span class="muted small" style="margin-right:auto">仅用于预览人设效果，不写入会话</span><button type="button" class="btn ghost" data-close>关闭</button>`,
    onMount(root) {
      const chat = root.querySelector('#previewChat');
      const input = root.querySelector('#previewInput');
      const send = () => {
        const text = input.value.trim();
        if (!text) { input.focus(); return; }
        const user = document.createElement('div');
        user.className = 'preview-bubble user';
        user.textContent = text;
        chat.appendChild(user);
        input.value = '';
        const typing = document.createElement('div');
        typing.className = 'preview-bubble assistant preview-typing';
        typing.textContent = '正在按人设组织回答…';
        chat.appendChild(typing);
        chat.scrollTop = chat.scrollHeight;
        setTimeout(() => {
          const answer = p.id === 'p2'
            ? '结论：先检索，再回答。引用来自本地记忆树，未命中时会直接说明。'
            : p.id === 'p3'
              ? '建议先检查文档结构，再确认索引状态与待审批写入；两项都正常后再继续。'
              : '根据本地证据，外部写入必须经过 pending 与人工审批；引用不足时不应给出结论。';
          typing.textContent = answer;
          chat.scrollTop = chat.scrollHeight;
        }, 700);
      };
      root.querySelector('#previewSend')?.addEventListener('click', send);
      input?.addEventListener('keydown', (e) => { if (e.key === 'Enter') { e.preventDefault(); send(); } });
      setTimeout(() => input?.focus(), 80);
    }
  });
}

function openPersonaModal(id) {
  const p = id ? personas.find((x) => x.id === id) : null;
  openModal({
    title: p ? '编辑人设' : '新建人设', sub: '控制回答风格与引用策略', size: 'md',
    body: `<div class="form-modal">
      <div class="form-row"><label class="field"><span>名称</span><input type="text" id="personaName" value="${p ? escapeHTML(p.name) : ''}" placeholder="例如：严谨研究员"></label><label class="field"><span>风格标签</span><input type="text" id="personaTone" value="${p ? escapeHTML(p.tone) : ''}" placeholder="例如：证据优先"></label></div>
      <label class="field"><span>简介</span><input type="text" id="personaDesc" value="${p ? escapeHTML(p.desc) : ''}" placeholder="一句话说明"></label>
      <label class="field"><span>系统提示词</span><textarea id="personaPrompt" placeholder="你是一个…">${p ? escapeHTML(p.prompt) : ''}</textarea></label>
      <div class="form-row"><label class="field"><span>绑定模型</span><select id="personaModel">${models.map((m) => `<option ${p && p.model === m.name ? 'selected' : ''}>${escapeHTML(m.name)}</option>`).join('')}</select></label><label class="field"><span>引用策略</span><select id="personaCitation"><option ${p && p.citation === '强制引用' ? 'selected' : ''}>强制引用</option><option ${p && p.citation === '引用可选' ? 'selected' : ''}>引用可选</option></select></label></div>
    </div>`,
    footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="savePersona">保存</button>`,
    onMount(root) {
      root.querySelector('[data-close]')?.addEventListener('click', closeModal);
      root.querySelector('#savePersona')?.addEventListener('click', () => {
        const name = root.querySelector('#personaName').value.trim();
        if (!name) { toast('请输入名称', 'warn'); return; }
        if (p) {
          p.name = name;
          p.tone = root.querySelector('#personaTone').value.trim() || '自定义';
          p.desc = root.querySelector('#personaDesc').value.trim();
          p.prompt = root.querySelector('#personaPrompt').value.trim();
          p.model = root.querySelector('#personaModel').value;
          p.citation = root.querySelector('#personaCitation').value;
        } else {
          personas.push({ id: `p${Date.now()}`, name, tone: root.querySelector('#personaTone').value.trim() || '自定义', avatar: 'a', desc: root.querySelector('#personaDesc').value.trim(), prompt: root.querySelector('#personaPrompt').value.trim(), model: root.querySelector('#personaModel').value, temp: 0.3, citation: root.querySelector('#personaCitation').value, isDefault: false });
        }
        renderPersonas();
        closeModal();
        toast(p ? '人设已保存' : '人设已创建');
      });
    }
  });
}

/* ---------------- 设置 ---------------- */
const SETTINGS_META = {
  general: ['通用', '外观与启动偏好'],
  chat: ['问答', '内置助手的会话、权限与提示词'],
  service: ['服务', '本地网关运行方式'],
  launcher: ['启动器设置', '启动器自启动与静默启动'],
  storage: ['存储', '数据与索引位置'],
  git: ['Git 远程', '远程仓库与上游分支'],
  security: ['安全', '会话与访问控制'],
  about: ['关于', '版本与组件']
};

function setSettingsSection(section) {
  state.settingsSection = section;
  $$('.settings-tab').forEach((b) => b.classList.toggle('is-active', b.dataset.section === section));
  $$('.settings-section').forEach((s) => s.classList.toggle('is-active', s.dataset.panel === section));
  $('#settingsTitle').textContent = SETTINGS_META[section][0];
  $('#settingsSub').textContent = SETTINGS_META[section][1];
}

function renderSettings() {
  setSettingsSection(state.settingsSection);
  $$('#themeOptions .theme-option').forEach((o) => o.classList.toggle('is-active', o.dataset.themeChoice === state.theme));
  $$('#accentOptions .accent-option').forEach((o) => o.classList.toggle('is-active', o.dataset.accentChoice === state.accent));
  const sw = $('#reduceMotion');
  if (sw) sw.checked = state.motion === 'reduced';
  $$('#densitySeg button').forEach((b) => b.classList.toggle('is-active', (state.density === 'compact') === (b.textContent.trim() === '紧凑')));
}

/* ---------------- 命令面板 ---------------- */
function rememberCommand(label) {
  state.paletteRecents = [label, ...state.paletteRecents.filter((x) => x !== label)].slice(0, 4);
  safeStorageSet('aice-recents', JSON.stringify(state.paletteRecents));
}

function openPalette() {
  const baseItems = [
    { group: '页面', label: '概览', icon: 'home', action: () => navigate('home'), key: '1' },
    { group: '页面', label: '问答', icon: 'chat', action: () => navigate('chat'), key: '2' },
    { group: '页面', label: '文档', icon: 'doc', action: () => navigate('docs'), key: '3' },
    { group: '页面', label: '审批', icon: 'approve', action: () => navigate('approvals'), key: '4' },
    { group: '页面', label: '接入', icon: 'plug', action: () => navigate('tools'), key: '5' },
    { group: '页面', label: '工具', icon: 'tool', action: () => navigate('toolbox') },
    { group: '页面', label: '日志', icon: 'log', action: () => navigate('logs'), key: '6' },
    { group: '页面', label: '模型', icon: 'spark', action: () => navigate('models'), key: '7' },
    { group: '页面', label: '设置', icon: 'set', action: () => navigate('settings'), key: '8' },
    { group: '操作', label: '新建对话', icon: 'plus', action: () => { navigate('chat'); newChat(); }, key: 'Ctrl N' },
    { group: '操作', label: '导入文档', icon: 'upload', action: () => { navigate('docs'); openImportModal(); } },
    { group: '操作', label: '新增工具', icon: 'plug', action: () => { navigate('tools'); openAddToolModal(); } },
    { group: '操作', label: '修改监听端口', icon: 'server', action: () => { navigate('home'); openPortModal(); } },
    { group: '操作', label: '切换主题', icon: 'moon', action: () => applyTheme(resolveTheme(state.theme) === 'dark' ? 'light' : 'dark', false), key: 'Ctrl D' },
    { group: '操作', label: '折叠侧栏', icon: 'sidebar', action: () => applySidebar(!state.sideCollapsed), key: 'Ctrl \\' },
    { group: '操作', label: '锁定工作台', icon: 'lock', action: () => logoutToLogin(), key: 'Ctrl L' }
  ];
  const docItems = docs.map((d) => ({
    group: '文档', label: d.title, sub: d.path, icon: 'file', action: () => openDocModal(d.id), key: '↵', keywords: d.tags.join(' ')
  }));
  openModal({
    size: 'md', hideHead: true, bodyClass: 'flush',
    body: `<div class="cmd-dialog">
      <div class="cmd-search">${icon('search', 'ic')}<input id="cmdInput" placeholder="搜索页面、文档或输入命令…" spellcheck="false"><span class="cmd-arrow">↑↓ 选择</span><kbd style="font-size:9px;color:var(--text-4)">Esc 关闭</kbd></div>
      <div class="cmd-list" id="cmdList"></div>
    </div>`,
    onMount(root) {
      const input = root.querySelector('#cmdInput');
      const list = root.querySelector('#cmdList');
      let active = 0;
      let visible = [];
      const highlight = () => {
        list.querySelectorAll('.cmd-item').forEach((b, i) => b.classList.toggle('is-active', i === active));
        const el = list.querySelector('.cmd-item.is-active');
        if (el) el.scrollIntoView({ block: 'nearest' });
      };
      const execute = (it) => {
        if (!it) return;
        rememberCommand(it.label);
        closeModal();
        setTimeout(() => it.action(), 60);
      };
      const build = () => {
        const q = input.value.trim().toLowerCase();
        const pick = (it) => !q || `${it.label} ${it.group} ${it.sub || ''} ${it.keywords || ''}`.toLowerCase().includes(q);
        if (!q) {
          const recent = state.paletteRecents
            .map((label) => [...baseItems, ...docItems].find((it) => it.label === label))
            .filter(Boolean);
          visible = [
            ...recent.map((it) => ({ ...it, group: '最近' })),
            ...baseItems.filter((it) => it.group === '页面'),
            ...baseItems.filter((it) => it.group === '操作')
          ];
        } else {
          visible = [...docItems.filter(pick), ...baseItems.filter(pick)];
        }
        active = Math.min(active, Math.max(0, visible.length - 1));
        let lastGroup = '';
        list.innerHTML = visible.length ? visible.map((it, idx) => {
          let head = '';
          if (it.group !== lastGroup) { lastGroup = it.group; head = `<div class="cmd-group">${it.group}</div>`; }
          const sub = it.sub ? `<span class="cmd-sub">${escapeHTML(it.sub)}</span>` : '';
          return `${head}<button type="button" class="cmd-item ${idx === active ? 'is-active' : ''}" data-cmd="${idx}">${icon(it.icon, 'ic ic-14')}<span>${escapeHTML(it.label)}${sub}</span><kbd>${it.key || ''}</kbd></button>`;
        }).join('') : `<div class="cmd-empty">没有匹配项<br><span style="font-size:8.5px">试试页面名、文档标题或操作</span></div>`;
        list.querySelectorAll('[data-cmd]').forEach((b) => b.addEventListener('click', () => execute(visible[Number(b.dataset.cmd)])));
      };
      input.addEventListener('input', () => { active = 0; build(); });
      input.addEventListener('keydown', (e) => {
        if (e.key === 'ArrowDown') { e.preventDefault(); active = Math.min(visible.length - 1, active + 1); highlight(); }
        if (e.key === 'ArrowUp') { e.preventDefault(); active = Math.max(0, active - 1); highlight(); }
        if (e.key === 'Enter') { e.preventDefault(); execute(visible[active]); }
      });
      build();
      setTimeout(() => input.focus(), 50);
    }
  });
}

/* ---------------- 其他弹窗 ---------------- */
function openAccountModal() {
  openModal({
    title: '账户', sub: '本地管理员账户', size: 'sm',
    body: `<div style="display:flex;align-items:center;gap:12px;padding:2px 0 16px;border-bottom:1px solid var(--line-soft)">
      <span class="avatar" style="width:44px;height:44px;border-radius:11px;font-size:16px">梁</span>
      <div style="display:flex;flex-direction:column;gap:2px"><b style="font-size:14px">梁</b><span style="font-size:10px;color:var(--text-3)">管理员 · admin</span><span class="pill ok tiny" style="width:max-content;margin-top:3px"><i></i>已登录</span></div>
    </div>
    <div class="modal-section-title">会话</div>
    <div style="display:flex;flex-direction:column;gap:4px;font-size:10.5px;color:var(--text-2)">
      <div style="display:flex;justify-content:space-between"><span>登录时间</span><b style="font-weight:500">今天 08:12</b></div>
      <div style="display:flex;justify-content:space-between"><span>会话有效期</span><b style="font-weight:500">1 小时</b></div>
      <div style="display:flex;justify-content:space-between"><span>最近备份</span><b style="font-weight:500">今天 10:02</b></div>
    </div>`,
    footer: `<button type="button" class="btn ghost" id="accountPwd">修改密码</button><span class="spacer"></span><button type="button" class="btn ghost" id="accountLock">${icon('lock', 'ic ic-14')}锁定</button><button type="button" class="btn primary" data-close>完成</button>`,
    onMount(root) {
      root.querySelectorAll('[data-close]').forEach((b) => b.addEventListener('click', closeModal));
      root.querySelector('#accountPwd')?.addEventListener('click', openPasswordModal);
      root.querySelector('#accountLock')?.addEventListener('click', () => { closeModal(); logoutToLogin(); });
    }
  });
}

function openPasswordModal() {
  openModal({
    title: '修改密码', sub: '至少 10 位，包含字母与数字', size: 'sm',
    body: `<div class="form-modal">
      <label class="field"><span>当前密码</span><input type="password" placeholder="••••••••"></label>
      <label class="field"><span>新密码</span><input type="password" placeholder="至少 10 位"></label>
      <label class="field"><span>确认新密码</span><input type="password" placeholder="再次输入"></label>
    </div>`,
    footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="savePassword">更新密码</button>`,
    onMount(root) {
      root.querySelector('[data-close]')?.addEventListener('click', closeModal);
      root.querySelector('#savePassword')?.addEventListener('click', () => { closeModal(); toast('密码已更新'); });
    }
  });
}

function openPortModal() {
  openModal({
    title: '监听端口', sub: '仅监听 127.0.0.1 · 修改后需重启服务', size: 'sm',
    body: `<div class="form-modal"><label class="field"><span>端口号（1 - 65535）</span><input type="number" id="portInput" min="1" max="65535" value="${state.service.port}"></label><div class="modal-note">${icon('info', 'ic ic-14')}<span>端口变更不会影响记忆树和账户数据。</span></div></div>`,
    footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="savePort">保存</button>`,
    onMount(root) {
      root.querySelector('[data-close]')?.addEventListener('click', closeModal);
      root.querySelector('#savePort')?.addEventListener('click', () => {
        const val = Number(root.querySelector('#portInput').value);
        if (!Number.isInteger(val) || val < 1 || val > 65535) { toast('端口号不合法', 'warn'); return; }
        closeModal();
        setPort(val);
      });
    }
  });
}

function setPort(port) {
  state.service.port = port;
  state.service.pending = state.service.running && port !== state.service.appliedPort;
  renderService();
  toast(state.service.pending ? `端口已设为 ${port}，重启后生效` : `端口已设为 ${port}`, 'warn');
}

function openBootLog() {
  openModal({
    title: '启动日志', sub: 'runtime/logs/gateway.log · tail -8', size: 'lg',
    body: `<div class="boot-log"><div>[08:02:11] gateway ready · port ${state.service.port} · jwt ttl 3600s</div><div>[08:02:11] index loaded · 128 docs / 12,480 chunks</div><div>[08:02:12] llm probe ok · qwen2.5-14b-instruct</div><div>[08:02:12] mcp endpoint ready · 4 tools</div><div>[08:12:03] auth ok · admin · 127.0.0.1</div><div>[10:24:02] approval committed · 8f3a2c1</div><div>[10:28:14] index increment · 9 docs / 312 chunks</div><div>[10:32:00] health check · all systems normal</div></div>`,
    footer: `<button type="button" class="btn ghost" data-close>关闭</button><button type="button" class="btn primary" data-close>${icon('external', 'ic ic-14')}打开日志目录</button>`,
    onMount(root) { root.querySelectorAll('[data-close]').forEach((b) => b.addEventListener('click', closeModal)); }
  });
}

function openNotifications() {
  state.notifRead = true;
  const badge = $('#notifBtn');
  const b = badge?.querySelector('i');
  if (b) b.style.display = 'none';
  openModal({
    title: '通知', sub: '2 条未读', size: 'md',
    body: `<div class="notice-list">
      <button type="button" class="notice-item" data-notice-nav="approvals"><span class="notice-ico amber">${icon('approve', 'ic ic-14')}</span><span><b>2 条外部写入待审批</b><small>最早的请求已等待 12 分钟</small></span>${icon('chev-r', 'ic ic-12')}</button>
      <button type="button" class="notice-item" data-notice-nav="models"><span class="notice-ico blue">${icon('cpu', 'ic ic-14')}</span><span><b>云端模型未配置</b><small>本地问答仍可用，云端接入需填写 API Key</small></span>${icon('chev-r', 'ic ic-12')}</button>
    </div>`,
    footer: `<span class="spacer"></span><button type="button" class="btn ghost" data-close>关闭</button>`,
    onMount(root) {
      root.querySelectorAll('[data-close]').forEach((b) => b.addEventListener('click', closeModal));
      root.querySelectorAll('[data-notice-nav]').forEach((b) => b.addEventListener('click', () => { closeModal(); navigate(b.dataset.noticeNav); }));
    }
  });
}

function openShortcuts() {
  openModal({
    title: '键盘快捷键', sub: 'V2 桌面操作', size: 'sm',
    body: `<div class="shortcut-list">
      ${[
        ['Ctrl K', '快速搜索与命令'], ['Ctrl N', '新建对话'], ['Ctrl D', '切换主题'],
        ['Ctrl \\', '折叠 / 展开侧栏'], ['Ctrl L', '锁定工作台'], ['Ctrl 1 - 8', '切换页面'], ['Esc', '关闭弹窗']
      ].map(([k, v]) => `<div class="shortcut-row"><span>${v}</span><kbd>${k}</kbd></div>`).join('')}
    </div>`,
    footer: `<span class="spacer"></span><button type="button" class="btn ghost" data-close>关闭</button>`,
    onMount(root) { root.querySelector('[data-close]')?.addEventListener('click', closeModal); }
  });
}

function openAbout() {
  openModal({
    title: '关于 Aice', sub: '本地优先的个人 AI 记忆库', size: 'sm',
    body: `<div style="display:flex;align-items:center;gap:14px;padding:2px 0 16px;border-bottom:1px solid var(--line-soft)">
      <span class="logo lg"><svg viewBox="0 0 24 24"><path d="M12 3.2 19.6 21h-3.9l-1.6-3.9H9.9L8.3 21H4.4L12 3.2zm0 6.2-1.7 4.4h3.4L12 9.4z"/></svg></span>
      <div><b style="font-size:15px">Aice</b><div style="font-size:10px;color:var(--text-3)">v0.9.0 · build 2026.11.29</div></div>
    </div>
    <div style="display:grid;grid-template-columns:1fr 1fr;gap:12px;padding-top:14px;font-size:10px;color:var(--text-3)"><span>Gateway<br><b style="color:var(--text-2);font-weight:550">Spring Boot 0.9.0</b></span><span>Index<br><b style="color:var(--text-2);font-weight:550">FTS5 · Chroma</b></span><span>Desktop<br><b style="color:var(--text-2);font-weight:550">WebView2</b></span><span>数据根目录<br><b style="color:var(--text-2);font-weight:550">D:\\Aice</b></span></div>`,
    footer: `<span class="spacer"></span><button type="button" class="btn ghost" data-close>关闭</button><button type="button" class="btn primary" id="aboutUpdate">检查更新</button>`,
    onMount(root) {
      root.querySelector('[data-close]')?.addEventListener('click', closeModal);
      root.querySelector('#aboutUpdate')?.addEventListener('click', () => { toast('已是最新版本 v0.9.0'); });
    }
  });
}

function openQuickSearchModal() {
  openPalette();
}

/* ---------------- 服务控制 ---------------- */
function toggleService() {
  const s = state.service;
  if (s.starting) return;
  if (s.running) {
    s.running = false;
    s.pending = false;
    s.starting = false;
    renderService();
    toast('本地服务已停止', 'warn');
  } else {
    s.starting = true;
    renderService();
    setTimeout(() => {
      s.starting = false;
      s.running = true;
      s.pending = false;
      s.appliedPort = s.port;
      s.startedAt = Date.now();
      s.pid = 4800 + Math.floor(Math.random() * 200);
      renderService();
      toast(`服务已启动 · 端口 ${s.port}`);
    }, 900);
  }
}

function restartService() {
  const s = state.service;
  if (!s.running || s.starting) return;
  s.starting = true;
  renderService();
  const btn = $('#svcRestartBtn');
  if (btn) { btn.disabled = true; btn.innerHTML = `${icon('refresh', 'ic ic-14')}<span>重启中…</span>`; }
  setTimeout(() => {
    s.starting = false;
    s.pending = false;
    s.appliedPort = s.port;
    s.startedAt = Date.now();
    renderService();
    toast(`服务已重启 · ${s.port}`);
  }, 1000);
}

/* ---------------- 事件绑定 ---------------- */
function bindEvents() {
  /* 导航 */
  document.addEventListener('click', (e) => {
    const nav = e.target.closest('[data-view], [data-nav]');
    if (nav) {
      const v = nav.dataset.view || nav.dataset.nav;
      if (v) { e.preventDefault(); navigate(v); }
      return;
    }
    const action = e.target.closest('[data-action]');
    if (action) { handleAction(action.dataset.action); return; }
    const copy = e.target.closest('[data-copy], [data-copy-text]');
    if (copy) {
      e.preventDefault();
      copyText(copy.dataset.copy || copy.dataset.copyText || '');
      return;
    }
    const eye = e.target.closest('[data-eye]');
    if (eye) {
      const input = document.getElementById(eye.dataset.eye);
      if (input) { input.type = input.type === 'password' ? 'text' : 'password'; toast(input.type === 'text' ? '已显示内容' : '已隐藏内容'); }
      return;
    }
    const menuBtn = e.target.closest('.menu-btn');
    if (menuBtn) {
      const menu = menuBtn.closest('.menu');
      const wasOpen = menu.classList.contains('is-open');
      closeMenus();
      if (!wasOpen) menu.classList.add('is-open');
      return;
    }
    if (!e.target.closest('.menu')) closeMenus();
  });

  /* 登录 */
  $('#loginForm')?.addEventListener('submit', (e) => { e.preventDefault(); completeLogin(); });
  $('#forgotBtn')?.addEventListener('click', () => {
    openModal({
      title: '重置密码', sub: '本地管理员', size: 'sm',
      body: `<div class="modal-note">${icon('info', 'ic ic-14')}<span>停止服务后，在命令行执行以下命令重置：</span></div><div class="boot-log" style="margin-top:10px"><div>start.ps1 -ResetPassword</div></div>`,
      footer: `<span class="spacer"></span><button type="button" class="btn ghost" data-close>关闭</button>`,
      onMount(root) { root.querySelector('[data-close]')?.addEventListener('click', closeModal); }
    });
  });

  /* 窗口控制 */
  $$('.win-btn').forEach((b) => b.addEventListener('click', () => {
    const type = b.dataset.win;
    if (type === 'min') toast('窗口已最小化（演示）');
    if (type === 'max') {
      const app = $('#appWindow');
      app.classList.toggle('is-maximized');
      requestAnimationFrame(renderTrendChart);
      toast(app.classList.contains('is-maximized') ? '窗口已最大化' : '窗口已还原');
    }
    if (type === 'close') {
      openModal({
        title: '退出 Aice？', sub: '本地服务会保持运行', size: 'sm',
        body: `<p style="margin:0;font-size:11px;color:var(--text-2);line-height:1.6">关闭窗口不会停止本地网关。下次打开时可直接回到工作台。</p>`,
        footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn danger" id="confirmQuit">退出</button>`,
        onMount(root) {
          root.querySelector('[data-close]')?.addEventListener('click', closeModal);
          root.querySelector('#confirmQuit')?.addEventListener('click', () => { closeModal(); logoutToLogin('已退出应用'); });
        }
      });
    }
  }));

  /* 顶部 */
  $('#titlebarSearch')?.addEventListener('click', openPalette);
  $('#sidebarToggle')?.addEventListener('click', () => applySidebar(!state.sideCollapsed));
  $('#lockTopBtn')?.addEventListener('click', () => logoutToLogin());
  $('#themeBtn')?.addEventListener('click', () => {
    const next = resolveTheme(state.theme) === 'dark' ? 'light' : 'dark';
    applyTheme(next, false);
    renderSettings();
  });
  $('#notifBtn')?.addEventListener('click', openNotifications);
  $('#userChip')?.addEventListener('click', openAccountModal);
  $('#accountStrip')?.addEventListener('click', openAccountModal);
  $('#wsSwitch')?.addEventListener('click', () => {
    openModal({
      title: '切换空间', sub: '本地工作区', size: 'sm',
      body: `<div class="space-picker">
        <button type="button" class="space-pick is-active"><span class="space-mark blue">个</span><span><b>个人空间</b><small>Personal · 63 篇文档</small></span>${icon('check', 'ic ic-14')}</button>
        <button type="button" class="space-pick"><span class="space-mark teal">工</span><span><b>工作</b><small>Work · 41 篇文档</small></span></button>
        <button type="button" class="space-pick"><span class="space-mark amber">资</span><span><b>资料</b><small>Reference · 24 篇文档</small></span></button>
      </div>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="switchSpace">切换</button>`,
      onMount(root) {
        root.querySelectorAll('.space-pick').forEach((b) => b.addEventListener('click', () => { root.querySelectorAll('.space-pick').forEach((x) => x.classList.remove('is-active')); b.classList.add('is-active'); }));
        root.querySelector('[data-close]')?.addEventListener('click', closeModal);
        root.querySelector('#switchSpace')?.addEventListener('click', () => { closeModal(); toast('已切换到所选空间'); });
      }
    });
  });

  /* 首页 */
  $('#svcToggleBtn')?.addEventListener('click', toggleService);
  $('#svcRestartBtn')?.addEventListener('click', restartService);
  $('#openBootLog')?.addEventListener('click', openBootLog);
  $('#latestCommitBtn')?.addEventListener('click', () => openLogModal('l2'));
  $('#healthRefresh')?.addEventListener('click', (e) => {
    const btn = e.currentTarget;
    if (btn.classList.contains('is-checking')) return;
    btn.classList.add('is-checking');
    setTimeout(() => {
      btn.classList.remove('is-checking');
      renderHealth();
      toast('环境检查完成 · 4 / 5 正常');
    }, 900);
  });
  $$('#portChips button').forEach((b) => b.addEventListener('click', () => {
    if (b.dataset.port === 'custom') { openPortModal(); return; }
    setPort(Number(b.dataset.port));
  }));
  $$('#trendRange button').forEach((b) => b.addEventListener('click', () => {
    $$('#trendRange button').forEach((x) => x.classList.remove('is-active'));
    b.classList.add('is-active');
    state.trendDays = Number(b.dataset.days);
    renderTrendChart();
  }));
  const kpiRow = $('.kpi-row');
  if (kpiRow) {
    const switchTrend = (target) => {
      const card = target.closest('.kpi-card[data-kpi-trend]');
      if (!card) return;
      state.trendMetric = card.dataset.kpiTrend;
      renderTrendChart();
    };
    kpiRow.addEventListener('click', (e) => switchTrend(e.target));
    kpiRow.addEventListener('keydown', (e) => {
      if (e.key !== 'Enter' && e.key !== ' ') return;
      if (!e.target.closest('.kpi-card[data-kpi-trend]')) return;
      e.preventDefault();
      switchTrend(e.target);
    });
  }
  document.querySelector('.storage-card')?.addEventListener('click', (e) => {
    if (e.target.closest('[data-nav], .link-btn')) return;
    flipDonut();
  });

  /* 问答 */
  $('#newChatBtn')?.addEventListener('click', newChat);
  $('#sendBtn')?.addEventListener('click', sendChat);
  $('#stopBtn')?.addEventListener('click', stopChatGeneration);
  $('#chatInput')?.addEventListener('keydown', (e) => {
    if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); sendChat(); }
  });
  $('#chatInput')?.addEventListener('input', syncComposerState);
  $('#convSearch')?.addEventListener('input', renderConversations);
  $('#convList')?.addEventListener('click', (e) => {
    const b = e.target.closest('[data-conv]');
    if (b) {
      if (state.chatGenerating) finishChatStream(true);
      state.currentConv = b.dataset.conv;
      renderConversations();
      renderChat();
    }
  });
  $('#chatSourcesBtn')?.addEventListener('click', () => openSourcesModal('citations'));
  $('#chatTraceBtn')?.addEventListener('click', () => openSourcesModal('trace'));
  $('#chatMoreBtn')?.addEventListener('click', () => {
    openModal({
      title: '会话操作', sub: '当前会话', size: 'sm',
      body: `<div class="menu-list-modal"><button type="button" class="menu-row">${icon('edit', 'ic ic-14')}重命名会话</button><button type="button" class="menu-row">${icon('download', 'ic ic-14')}导出为 Markdown</button><button type="button" class="menu-row danger-text">${icon('trash', 'ic ic-14')}删除会话</button></div>`,
      footer: `<span class="spacer"></span><button type="button" class="btn ghost" data-close>关闭</button>`,
      onMount(root) { root.querySelector('[data-close]')?.addEventListener('click', closeModal); root.querySelectorAll('.menu-row').forEach((b) => b.addEventListener('click', () => { closeModal(); toast('已执行（演示）'); })); }
    });
  });
  $('#clearChats')?.addEventListener('click', () => {
    openModal({
      title: '清空会话', sub: '仅清空当前展示的历史', size: 'sm',
      body: `<p style="margin:0;font-size:11px;color:var(--text-2)">会话记录将被移除，记忆树与文档不受影响。</p>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn danger" id="confirmClearChats">清空</button>`,
      onMount(root) {
        root.querySelector('[data-close]')?.addEventListener('click', closeModal);
        root.querySelector('#confirmClearChats')?.addEventListener('click', () => {
          if (state.chatGenerating) finishChatStream(true);
          conversations.length = 0; state.currentConv = null; closeModal(); renderConversations(); renderChat(); toast('会话已清空', 'warn');
        });
      }
    });
  });
  $('#chatMode')?.addEventListener('click', (e) => {
    const b = e.target.closest('button');
    if (!b) return;
    $$('#chatMode button').forEach((x) => x.classList.remove('is-active'));
    b.classList.add('is-active');
    $('#chatMetaText').textContent = b.dataset.mode === 'web' ? '联网已开启' : b.dataset.mode === 'kb' ? '仅知识库检索' : '知识库 + 联网';
  });
  $('#composer')?.addEventListener('click', (e) => {
    const chip = e.target.closest('.tool-chip');
    if (chip) chip.classList.toggle('is-on');
  });
  $('#chatScroll')?.addEventListener('click', (e) => {
    const regen = e.target.closest('[data-action="regenerate"]');
    if (regen) {
      e.preventDefault();
      e.stopPropagation();
      const msg = regen.closest('.msg');
      regenerateAnswer(Number(msg?.dataset.msg));
      return;
    }
    const suggest = e.target.closest('[data-suggest]');
    if (suggest) { $('#chatInput').value = suggest.dataset.suggest; syncComposerState(); $('#chatInput').focus(); return; }
    const follow = e.target.closest('[data-followup]');
    if (follow) {
      if (state.chatGenerating) { toast('正在生成，请稍候', 'warn'); return; }
      $('#chatInput').value = follow.dataset.followup;
      sendChat();
      return;
    }
    const cite = e.target.closest('[data-cite-doc]');
    if (cite) { openDocModal(cite.dataset.citeDoc); return; }
    if (e.target.closest('[data-open-sources]')) openSourcesModal('citations');
    if (e.target.closest('[data-open-trace]')) openSourcesModal('trace');
  });

  /* 文档 */
  $('#docSearch')?.addEventListener('input', () => { state.docFilter.q = $('#docSearch').value; renderDocs(); });
  $('#docStatus')?.addEventListener('click', (e) => {
    const b = e.target.closest('button'); if (!b) return;
    $$('#docStatus button').forEach((x) => x.classList.remove('is-active'));
    b.classList.add('is-active');
    state.docFilter.status = b.dataset.status;
    renderDocs();
  });
  $('#docFavBtn')?.addEventListener('click', () => {
    state.docFilter.fav = !state.docFilter.fav;
    renderDocs();
  });
  $('#docSortBtn')?.addEventListener('click', () => {
    const order = ['updated', 'name', 'size'];
    const labels = { updated: '最近更新', name: '名称排序', size: '大小排序' };
    const next = order[(order.indexOf(state.docFilter.sort) + 1) % order.length];
    state.docFilter.sort = next;
    $('#docSortBtn span').textContent = labels[next];
    renderDocs();
  });
  $('#docRows')?.addEventListener('click', (e) => {
    const fav = e.target.closest('[data-fav-doc]');
    if (fav) { e.stopPropagation(); toggleDocFavorite(fav.dataset.favDoc); return; }
    const tr = e.target.closest('[data-doc]');
    if (tr) openDocModal(tr.dataset.doc);
  });
  $('#importDocBtn')?.addEventListener('click', openImportModal);
  $('#newSpaceBtn')?.addEventListener('click', () => openFolderModal('space'));
  $('#spaceList')?.addEventListener('click', (e) => {
    const b = e.target.closest('[data-space]'); if (!b) return;
    $$('#spaceList .space-item').forEach((x) => x.classList.remove('is-active'));
    b.classList.add('is-active');
    state.docFilter.space = b.dataset.space;
    state.docFilter.folder = 'all';
    $$('.tree-item').forEach((x) => x.classList.toggle('is-active', x.dataset.folder === 'all'));
    renderDocs();
  });
  $('.tree-block')?.addEventListener('click', (e) => {
    const b = e.target.closest('[data-folder]'); if (!b) return;
    $$('.tree-item').forEach((x) => x.classList.remove('is-active'));
    b.classList.add('is-active');
    state.docFilter.folder = b.dataset.folder;
    renderDocs();
  });

  /* 审批 */
  $('#approvalTabs')?.addEventListener('click', (e) => {
    const b = e.target.closest('button'); if (!b) return;
    $$('#approvalTabs button').forEach((x) => x.classList.remove('is-active'));
    b.classList.add('is-active');
    state.approvalFilter = b.dataset.status;
    renderApprovals();
  });
  $('#approvalSearch')?.addEventListener('input', renderApprovals);
  $('#approvalRows')?.addEventListener('click', (e) => {
    if (e.target.closest('input, label')) return;
    const tr = e.target.closest('[data-approval]');
    if (tr) openApprovalModal(tr.dataset.approval);
  });
  $('#approvalRows')?.addEventListener('change', (e) => {
    const cb = e.target.closest('[data-check-approval]');
    if (!cb) return;
    if (cb.checked) state.selectedApprovals.add(cb.dataset.checkApproval);
    else state.selectedApprovals.delete(cb.dataset.checkApproval);
    const tr = cb.closest('[data-approval]');
    if (tr) tr.classList.toggle('is-selected', cb.checked);
    updateBulkBar();
  });
  $('#approvalSelectAll')?.addEventListener('change', (e) => {
    state.selectedApprovals.clear();
    if (e.target.checked) {
      $$('#approvalRows [data-check-approval]').forEach((cb) => state.selectedApprovals.add(cb.dataset.checkApproval));
    }
    renderApprovals();
  });
  $('#approvalClearSel')?.addEventListener('click', () => {
    state.selectedApprovals.clear();
    renderApprovals();
  });
  $('#approvalBatchBtn')?.addEventListener('click', batchApproveSelected);
  $('#refreshApprovals')?.addEventListener('click', () => { renderApprovals(); toast('审批队列已刷新'); });

  /* 工具 */
  $('#toggleToken')?.addEventListener('click', () => {
    state.toolTokenVisible = !state.toolTokenVisible;
    $('#toolToken').textContent = state.toolTokenVisible ? 'aice_live_7f3a91c2e8d4' : 'aice_live_••••••••e8d4';
    $('#toggleToken').innerHTML = icon(state.toolTokenVisible ? 'eye-off' : 'eye', 'ic ic-12');
  });
  $('#addToolBtn')?.addEventListener('click', openAddToolModal);
  $('#toolsGrid')?.addEventListener('click', (e) => {
    const test = e.target.closest('[data-tool-test]');
    if (test) { testToolConnection(test.dataset.toolTest, test); return; }
    const cfg = e.target.closest('[data-tool-config]');
    if (cfg) openToolConfig(cfg.dataset.toolConfig);
  });
  $('#openCallsLog')?.addEventListener('click', () => navigate('logs'));

  /* 日志 */
  $('#logSearch')?.addEventListener('input', () => { state.logFilter.q = $('#logSearch').value; renderLogs(); });
  $('#logActor')?.addEventListener('change', () => { state.logFilter.actor = $('#logActor').value; renderLogs(); });
  $('#logType')?.addEventListener('change', () => { state.logFilter.type = $('#logType').value; renderLogs(); });
  $('#logRange')?.addEventListener('click', (e) => {
    const b = e.target.closest('button'); if (!b) return;
    $$('#logRange button').forEach((x) => x.classList.remove('is-active'));
    b.classList.add('is-active');
    state.logFilter.range = b.dataset.range;
    renderLogs();
  });
  $('#logRows')?.addEventListener('click', (e) => {
    const tr = e.target.closest('[data-log]');
    if (tr) openLogModal(tr.dataset.log);
  });
  $('#exportLogsBtn')?.addEventListener('click', exportAuditCsv);

  /* 模型 */
  $('#modelTabs')?.addEventListener('click', (e) => {
    const b = e.target.closest('button'); if (!b) return;
    state.modelTab = b.dataset.tab;
    syncModelTabUI();
  });
  $('#setDefaultModel')?.addEventListener('click', () => {
    const m = models[state.selectedModel];
    if (!m) return;
    state.defaultModelId = m.id;
    safeStorageSet('aice-default-model', m.id);
    renderModels();
    renderChat();
    syncComposerState();
    toast(`已将 ${m.name} 设为默认问答模型`);
  });
  $('#modelList')?.addEventListener('click', (e) => {
    const b = e.target.closest('[data-model]'); if (!b) return;
    state.selectedModel = Number(b.dataset.model);
    renderModels();
  });
  $('#modelTemp')?.addEventListener('input', () => { $('#tempVal').textContent = Number($('#modelTemp').value).toFixed(1); });
  $('#testModelBtn')?.addEventListener('click', () => {
    const result = $('#testResult');
    const btn = $('#testModelBtn');
    btn.disabled = true;
    btn.innerHTML = `${icon('refresh', 'ic ic-14')}<span>测试中…</span>`;
    result.className = 'test-result';
    result.innerHTML = '<i style="background:var(--text-3)"></i>正在连接…';
    setTimeout(() => {
      btn.disabled = false;
      btn.innerHTML = `${icon('activity', 'ic ic-14')}<span>测试连接</span>`;
      result.className = 'test-result ok';
      result.innerHTML = '<i></i>连接正常 · 428 ms';
      toast('模型连接正常');
    }, 900);
  });
  $('#saveModelBtn')?.addEventListener('click', () => {
    const m = models[state.selectedModel];
    if (!m) return;
    m.name = $('#modelName').value.trim() || m.name;
    m.base = $('#modelBase').value.trim();
    m.key = $('#modelKey').value;
    m.ctx = $('#modelCtx').value;
    m.temp = Number($('#modelTemp').value);
    m.max = Number($('#modelMax').value);
    m.timeout = Number($('#modelTimeout').value);
    m.use = $('#modelUse').value;
    m.enabled = $('#modelEnabled').checked;
    m.status = m.enabled ? 'ok' : 'idle';
    m.statusText = m.enabled ? '运行中' : '已停用';
    renderModels();
    toast('模型配置已保存并应用');
  });
  $('#resetModelBtn')?.addEventListener('click', () => {
    state.selectedModel = 0;
    renderModels();
    toast('已恢复默认模型');
  });
  $('#addModelBtn')?.addEventListener('click', openAddModelModal);
  $('#modelEnabled')?.addEventListener('change', () => {
    const m = models[state.selectedModel];
    m.enabled = $('#modelEnabled').checked;
    m.status = m.enabled ? 'ok' : 'idle';
    m.statusText = m.enabled ? '运行中' : '已停用';
    fillModelForm();
    toast(m.enabled ? '模型已启用' : '模型已停用', m.enabled ? 'ok' : 'warn');
  });
  $('#addPersonaBtn')?.addEventListener('click', () => openPersonaModal(null));

  /* 设置 */
  $$('.settings-tab').forEach((b) => b.addEventListener('click', () => setSettingsSection(b.dataset.section)));
  $$('#themeOptions .theme-option').forEach((b) => b.addEventListener('click', () => {
    applyTheme(b.dataset.themeChoice, false);
    renderSettings();
  }));
  $$('#accentOptions .accent-option').forEach((b) => b.addEventListener('click', () => {
    applyAccent(b.dataset.accentChoice, false);
    renderSettings();
  }));
  $('#reduceMotion')?.addEventListener('change', (e) => {
    applyMotion(e.target.checked, false);
  });
  $('#densitySeg')?.addEventListener('click', (e) => {
    const b = e.target.closest('button'); if (!b) return;
    applyDensity(b.textContent.trim() === '紧凑' ? 'compact' : 'comfortable', false);
  });
  $('#saveSettingsBtn')?.addEventListener('click', () => toast('设置已保存'));
  $('#openServiceLog')?.addEventListener('click', openBootLog);
  $('#backupBtn')?.addEventListener('click', () => { toast('正在备份…'); setTimeout(() => toast('备份完成 · 4.8 GB'), 900); });
  $('#rebuildBtn')?.addEventListener('click', () => {
    openModal({
      title: '重建索引', sub: '从 Markdown 重建 FTS 与向量索引', size: 'sm',
      body: `<div class="modal-note">${icon('warning', 'ic ic-14')}<span>重建期间检索可能短暂不可用，正文不会被修改。</span></div><p style="margin:10px 0 0;font-size:10.5px;color:var(--text-2)">预计耗时 30 秒 · 12,480 个检索块</p>`,
      footer: `<button type="button" class="btn ghost" data-close>取消</button><button type="button" class="btn primary" id="confirmRebuild">开始重建</button>`,
      onMount(root) {
        root.querySelector('[data-close]')?.addEventListener('click', closeModal);
        root.querySelector('#confirmRebuild')?.addEventListener('click', () => { closeModal(); toast('索引重建已开始'); setTimeout(() => toast('索引重建完成 · 12,480 块'), 1400); });
      }
    });
  });
  $('#changePwdBtn')?.addEventListener('click', openPasswordModal);
  $('#lockBtn')?.addEventListener('click', () => logoutToLogin());
  $('#checkUpdateBtn')?.addEventListener('click', () => toast('已是最新版本 v0.9.0'));

  /* 键盘 */
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') { closeModal(); closeMenus(); return; }
    if (!state.loggedIn) return;
    const mod = e.ctrlKey || e.metaKey;
    if (mod && e.key.toLowerCase() === 'k') { e.preventDefault(); openPalette(); return; }
    if (mod && e.key.toLowerCase() === 'n') { e.preventDefault(); navigate('chat'); newChat(); return; }
    if (mod && e.key.toLowerCase() === 'd') { e.preventDefault(); applyTheme(resolveTheme(state.theme) === 'dark' ? 'light' : 'dark', false); return; }
    if (mod && e.key.toLowerCase() === 'l') { e.preventDefault(); logoutToLogin(); return; }
    if (mod && e.key === '\\') { e.preventDefault(); applySidebar(!state.sideCollapsed); return; }
    if (mod && /^[1-8]$/.test(e.key)) {
      e.preventDefault();
      const views = ['home', 'chat', 'docs', 'approvals', 'tools', 'logs', 'models', 'settings'];
      navigate(views[Number(e.key) - 1]);
    }
  });

  /* 主题系统监听 */
  if (window.matchMedia) {
    window.matchMedia('(prefers-color-scheme: dark)').addEventListener('change', () => {
      if (state.theme === 'system') applyTheme('system');
    });
  }

  /* 窗口尺寸 */
  let resizeTimer = null;
  window.addEventListener('resize', () => {
    clearTimeout(resizeTimer);
    resizeTimer = setTimeout(() => { if (state.view === 'home') renderTrendChart(); }, 120);
  });
}

function handleAction(action) {
  closeMenus();
  switch (action) {
    case 'new-chat': navigate('chat'); newChat(); break;
    case 'import-doc': navigate('docs'); openImportModal(); break;
    case 'palette': openPalette(); break;
    case 'lock': logoutToLogin(); break;
    case 'quit': logoutToLogin('已退出应用'); break;
    case 'theme': applyTheme(resolveTheme(state.theme) === 'dark' ? 'light' : 'dark', false); break;
    case 'shortcuts': openShortcuts(); break;
    case 'about': openAbout(); break;
    case 'regenerate': toast('正在重新生成…'); break;
    case 'good': toast('已记录反馈'); break;
    default: break;
  }
}

function newChat() {
  if (state.chatGenerating) finishChatStream(true);
  state.currentConv = null;
  renderConversations();
  renderChat();
  syncComposerState();
  setTimeout(() => $('#chatInput')?.focus(), 80);
}

/* ---------------- 初始化 ---------------- */
function updateClock() {
  const el = $('#sbClock');
  if (el) el.textContent = timeNow();
}

function animateKpisFromZero() {
  ['#kpiCalls', '#kpiChat', '#kpiDocs', '#kpiChunks', '#kpiPending'].forEach((sel) => {
    const el = $(sel);
    if (el) el.textContent = '0';
  });
  renderKpis(true);
}

function updateLiveStats() {
  const s = state.service;
  if (!s.running) return;
  if ($('#svcUptime')) $('#svcUptime').textContent = formatDuration(Date.now() - s.startedAt);
  if ($('#svcRpm')) $('#svcRpm').textContent = s.rpm;
  if ($('#svcLatency')) $('#svcLatency').textContent = s.latency;
}

function renderAll() {
  renderKpis();
  renderService();
  renderHealth();
  renderDonut();
  renderTrendChart();
  renderConversations();
  renderChat();
  renderDocs();
  renderApprovals();
  renderTools();
  renderCalls();
  renderLogs();
  renderModels();
  renderPersonas();
  renderSettings();
  updateBadges();
  updateClock();
}

function init() {
  const params = new URLSearchParams(location.search);
  const storedTheme = params.get('theme') || safeStorageGet('aice-theme') || 'light';
  applyTheme(storedTheme);

  state.accent = params.get('accent') || safeStorageGet('aice-accent') || 'blue';
  document.documentElement.setAttribute('data-accent', state.accent);
  state.motion = safeStorageGet('aice-motion') || 'full';
  document.documentElement.setAttribute('data-motion', state.motion);
  state.density = safeStorageGet('aice-density') || 'comfortable';
  document.documentElement.setAttribute('data-density', state.density);
  state.sideCollapsed = safeStorageGet('aice-side-collapsed') === '1';
  $('#appWindow').classList.toggle('side-collapsed', state.sideCollapsed);
  state.defaultModelId = safeStorageGet('aice-default-model') || 'm1';
  try { state.paletteRecents = JSON.parse(safeStorageGet('aice-recents') || '[]') || []; } catch (e) { state.paletteRecents = []; }

  state.loggedIn = params.has('authed') || (() => { try { return sessionStorage.getItem('aice-authed') === '1'; } catch (e) { return false; } })();
  if (params.has('login')) state.loggedIn = false;
  const loginLayer = $('#loginLayer');
  loginLayer.classList.toggle('is-hidden', state.loggedIn);
  if (state.loggedIn) loginLayer.style.display = 'none';
  renderAll();
  bindEvents();
  applySidebar(state.sideCollapsed, true);
  setTimeout(() => { if (state.loggedIn) animateKpisFromZero(); }, 420);

  /* 便于单独打开某个页面 / 弹窗进行审阅 */
  const viewParam = params.get('view');
  if (viewParam && VIEW_META[viewParam]) {
    navigate(viewParam, { force: true });
  }
  if (viewParam === 'models' && params.get('tab') === 'persona') {
    setTimeout(() => { state.modelTab = 'persona'; syncModelTabUI(); }, 30);
  }
  const modalParam = params.get('modal');
  if (modalParam && state.loggedIn) {
    setTimeout(() => {
      if (modalParam === 'doc') openDocModal(params.get('id') || 'd1');
      if (modalParam === 'approval') openApprovalModal(params.get('id') || 'a1');
      if (modalParam === 'log') openLogModal(params.get('id') || 'l1');
      if (modalParam === 'sources') openSourcesModal();
      if (modalParam === 'port') openPortModal();
      if (modalParam === 'palette') openPalette();
      if (modalParam === 'account') openAccountModal();
      if (modalParam === 'bootlog') openBootLog();
      if (modalParam === 'persona') { navigate('models', { force: true }); setTimeout(() => openPersonaModal('p1'), 30); }
      if (modalParam === 'tool') { navigate('tools', { force: true }); setTimeout(() => openToolConfig(params.get('id') || 't1'), 30); }
      if (modalParam === 'import') { navigate('docs', { force: true }); setTimeout(openImportModal, 30); }
    }, 150);
  }
  if (state.view === 'home') setTimeout(renderTrendChart, 80);
  if (!state.loggedIn) setTimeout(() => { const u = $('#loginUser'); const p = $('#loginPass'); if (u && !u.value) u.focus(); else if (p) p.focus(); }, 350);
  setInterval(updateClock, 20000);
  setInterval(updateLiveStats, 5200);
  if (window.ResizeObserver) {
    const ro = new ResizeObserver(() => {
      if (state.view === 'home') renderTrendChart();
    });
    ro.observe($('#trendChart'));
  }
}

document.addEventListener('DOMContentLoaded', init);
