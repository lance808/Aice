import test from 'node:test'; // 使用Node内置测试执行器无需安装依赖。
import assert from 'node:assert/strict'; // 使用严格断言检查安全边界和真实文本结果。
import { normalizeBaseURL, createSSEParser, diffLines, reviewTextPair, isReviewPending, citationLabel, taskResultText } from '../src/helpers.js'; // 测试实际页面共用的纯函数与真实引用、任务和审阅协议边界。
test('真实引用定位转换为可读字符串并保留安全展示所需原文', () => { // 防止只有真实蛇形字段的来源降级为未知或对象字符串。
  assert.equal(citationLabel({ number: 2, space: 'personal', doc_id: '事件/睡眠.md', heading_path: ['睡眠记录', '调整计划'], line_start: 12, line_end: 18, chunk_id: 'chunk-42' }), '[2] personal / 事件/睡眠.md · 睡眠记录 › 调整计划 · 第 12–18 行 · 片段 chunk-42'); // 编号、空间、文档、标题层级、行区间和片段全部对应真实字段。
  assert.equal(citationLabel({ number: 1, doc_id: '<img src=x onerror=alert(1)>.md', heading_path: ['<script>原文</script>'], line_start: 3, line_end: 3 }), '[1] <img src=x onerror=alert(1)>.md · <script>原文</script> · 第 3 行'); // 格式化只返回字符串，保留由textContent安全呈现的原文且不重复单行号。
  assert.equal(citationLabel({ space: 'team', doc_id: '真实.md', title: '旧名称', heading_path: '单标题', line_start: 9, line_end: 2 }), 'team / 真实.md · 单标题 · 第 9 行'); // 真实文档优先，反向行区间不伪造可用范围。
  for (const key of ['title', 'source', 'path', 'docId']) assert.equal(citationLabel({ [key]: '旧来源' }), '旧来源'); // 保留已有四类引用字段兼容。
  assert.equal(citationLabel(' 字符串来源 '), '字符串来源'); assert.equal(citationLabel({ number: 4, chunk_id: 'only-chunk' }), '[4] 片段 only-chunk'); // 字符串及只剩片段的来源也提供可读结果。
  for (const item of [null, undefined, [], 12, {}, { doc_id: {}, title: [], heading_path: [{}, null], line_start: -1, line_end: '2', number: NaN }]) assert.equal(citationLabel(item), '知识来源'); // 无效字段不会隐式泄露对象字符串或生成虚假定位。
}); // 真实引用展示测试结束。
test('真实任务嵌套结果显示中文阶段统计且只保留约定字段', () => { // 防止真实reindex和sync结果被丢弃或直接暴露内部对象。
  assert.equal(taskResultText({ reindex: { documents: 3, chunks: 7, secret: '隐藏' }, sync: { added: 2, updated_documents: 1, unchanged_documents: 0 }, private: '隐藏' }), '全文整理\n文档数量：3\n片段数量：7\n向量同步\n已新增：2\n已更新文档：1\n未变化文档：0'); // 验证真实两个阶段及零值统计完整展示。
  assert.equal(taskResultText({ indexed: 4, chunks: 8 }), '已整理文档：4\n片段数量：8'); assert.equal(taskResultText('<script>仅文字</script>'), '<script>仅文字</script>'); // 旧版平铺结果与纯文本说明继续兼容。
  for (const result of [null, [], {}, { reindex: { secret: '隐藏' }, chunks: {} }]) assert.equal(taskResultText(result), '整理结果已保存'); // 不把嵌套未知字段和异常类型转换成对象字符串。
}); // 真实任务结果展示测试结束。
test('审阅协议兼容真实正文、逐行差异和终态审批限制', () => { // 防止实际网关响应导致正文为空或终态再次审批。
  assert.deepEqual(reviewTextPair({ beforeContent: '旧文', afterContent: '新文', before: '过期旧文', content: '过期新文' }), { before: '旧文', after: '新文' }); // 真实正文优先于兼容字段。
  assert.deepEqual(reviewTextPair({ beforeContent: '', afterContent: '', diff: { before: ['错误回退'], after: ['错误回退'] } }), { before: '', after: '' }); // 空正文是有效内容，不能被回退覆盖。
  assert.deepEqual(reviewTextPair({ diff: { before: ['旧一', '旧二'], after: ['<script>原文</script>', '新二'] } }), { before: '旧一\n旧二', after: '<script>原文</script>\n新二' }); // 逐行差异只重建纯文本并保留可疑字符串原文。
  assert.deepEqual(reviewTextPair({ before: '旧', content: '新' }), { before: '旧', after: '新' }); assert.throws(() => reviewTextPair({ diff: { before: [12], after: [] } })); // 旧字段仍兼容但损坏行数组拒绝审批。
  for (const status of ['STAGED', 'staged', 'pending']) assert.equal(isReviewPending(status), true); // 真实暂存状态及旧版待处理状态允许审批。
  for (const status of ['COMMITTED', 'REJECTED', 'CONFLICT', 'ERROR', 'approved', '', undefined, 'UNKNOWN']) assert.equal(isReviewPending(status), false); // 已完成、冲突、错误和未知状态均禁止审批。
}); // 真实审阅协议测试结束。
test('本机地址白名单拒绝远程主机、别名绕过与附加路径', () => { // 防止令牌通过可配置地址泄漏。
  assert.equal(normalizeBaseURL(' http://localhost:8080/ '), 'http://localhost:8080'); // 允许明确本机地址与合法端口。
  assert.equal(normalizeBaseURL('http://127.0.0.1:65535'), 'http://127.0.0.1:65535'); // 允许合法端口上界。
  for (const value of ['https://localhost:8080', 'http://example.com', 'http://localhost.evil.test', 'http://127.1:8080', 'http://2130706433', 'http://user@localhost', 'http://localhost:8080/v1', 'http://localhost:8080?x=1', 'http://localhost:8080#x', 'http://localhost:65536', 'http://localhost:0']) assert.throws(() => normalizeBaseURL(value)); // 覆盖协议、主机、用户信息、路径及越界端口攻击。
}); // 地址白名单测试结束。
test('事件流在每个可能字节边界拆包仍保留中文和多行JSON', () => { // 覆盖UTF8字符与回车换行被网络包拆开的情况。
  const source = '\uFEFF:心跳\r\nevent: token\r\ndata: {"token":"中文🙂"}\r\n\r\nevent: done\ndata: {"answer":\ndata: "最终回答"}\n\n'; // 混用标准多行数据与不同换行符。
  const bytes = new TextEncoder().encode(source); // 按真实网络二进制格式编码。
  for (let boundary = 0; boundary <= bytes.length; boundary += 1) { // 穷举所有两包拆分位置。
    const events = []; const parser = createSSEParser((event) => events.push(event)); parser.push(bytes.slice(0, boundary)); parser.push(bytes.slice(boundary)); parser.finish(); // 从任意拆分边界重建事件。
    assert.equal(events.length, 2); assert.equal(events[0].event, 'token'); assert.equal(JSON.parse(events[0].data).token, '中文🙂'); assert.equal(JSON.parse(events[1].data).answer, '最终回答'); // 验证字符、事件名与多行JSON均无损。
  } // 拆分位置枚举结束。
  const events = []; const parser = createSSEParser((event) => events.push(event)); for (const byte of bytes) parser.push(Uint8Array.of(byte)); parser.finish(); assert.equal(JSON.parse(events[1].data).answer, '最终回答'); // 逐字节传输也必须正确。
}); // 分包解析测试结束。
test('事件流支持独立回车、缺少末尾空行并拒绝损坏UTF8', () => { // 覆盖非理想服务端结束行为。
  const events = []; const parser = createSSEParser((event) => events.push(event)); parser.push(new TextEncoder().encode('event: meta\rdata: {"conversationId":"对话"}\r\revent: done\rdata: {"answer":"结束"}')); parser.finish(); // 最后事件没有换行仍可提交。
  assert.deepEqual(events.map((event) => event.event), ['meta', 'done']); assert.equal(JSON.parse(events[0].data).conversationId, '对话'); // 验证独立回车和尾部事件。
  assert.throws(() => { const broken = createSSEParser(() => {}); broken.push(Uint8Array.of(0xe4)); broken.finish(); }); // 截断中文编码不能静默产生替换字符。
}); // 流尾部与损坏编码测试结束。
test('差异算法保留恶意HTML原文并对齐新增删除行', () => { // 直接检查真实渲染数据而不是快照。
  const attack = '<img src=x onerror=alert(1)>'; const rows = diffLines(`标题\n旧段落\n${attack}\n尾行`, `标题\n新段落\n${attack}\n新增\n尾行`); // 文件中包含必须原样显示的HTML字符串。
  assert.deepEqual(rows.filter((row) => row.left !== null).map((row) => row.left), ['标题', '旧段落', attack, '尾行']); // 旧文本按行完整保留。
  assert.deepEqual(rows.filter((row) => row.right !== null).map((row) => row.right), ['标题', '新段落', attack, '新增', '尾行']); // 新文本按行完整保留。
  assert.ok(rows.some((row) => row.kind === 'change' && row.left === '旧段落' && row.right === '新段落')); // 替换行按左右并排对齐。
  assert.ok(rows.some((row) => row.kind === 'same' && row.left === attack)); assert.equal(rows.find((row) => row.right === '新增').rightNo, 4); // 原文不被转义为HTML字符串且行号来自真实文件。
}); // 安全差异测试结束。
test('差异算法高亮冲突且大文本回退仍保留双侧顺序', () => { // 验证预算回退与冲突标记的可用性。
  const rows = diffLines('旧\n<<<<<<< ours\n尾', '新\n=======\n尾', 0); // 强制走大文件有界回退分支。
  assert.ok(rows.some((row) => row.conflict)); const block = diffLines('<<<<<<< ours\n冲突正文\n=======\n另一侧\n>>>>>>> theirs\n正常行', '<<<<<<< ours\n冲突正文\n=======\n另一侧\n>>>>>>> theirs\n正常行'); assert.equal(block[1].conflict, true); assert.equal(block.at(-1).conflict, false); // 冲突标记与正文必须高亮且结束后恢复正常。
  assert.deepEqual(rows.filter((row) => row.left !== null).map((row) => row.left), ['旧', '<<<<<<< ours', '尾']); // 回退不丢失旧侧内容。
  assert.deepEqual(rows.filter((row) => row.right !== null).map((row) => row.right), ['新', '=======', '尾']); // 回退不丢失新侧内容。
}); // 冲突与预算回退测试结束。
