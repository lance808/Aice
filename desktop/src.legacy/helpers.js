export function normalizeBaseURL(value) { // 只接收本机网关地址并返回规范来源。
  const text = String(value ?? '').trim(); // 清理用户输入两端空白。
  if (!/^http:\/\/(localhost|127\.0\.0\.1)(:\d{1,5})?\/?$/i.test(text)) throw new Error('服务地址只能填写 http://localhost:端口 或 http://127.0.0.1:端口'); // 用原始字符串白名单拒绝账号、路径、查询和变体地址。
  let url; try { url = new URL(text); } catch { throw new Error('服务端口必须是 1 到 65535 之间的整数'); } if (url.port === '0') throw new Error('服务端口必须是 1 到 65535 之间的整数'); // 用中文提示越界端口并拒绝不可连接的零端口。
  return url.origin; // 只返回来源以避免拼接出其他路径。
} // 地址规范化结束。
export function portAddress(value = 1008) { // 将严格整数端口转换为唯一的本机服务来源，省略时使用默认端口。
  if (!['string', 'number'].includes(typeof value) || (typeof value === 'string' && !/^\d+$/.test(value))) throw new Error('服务端口必须是 1 到 65535 之间的整数'); // 拒绝空值、空白、指数、小数与包含地址片段的输入。
  const port = Number(value); if (!Number.isSafeInteger(port) || port < 1 || port > 65535) throw new Error('服务端口必须是 1 到 65535 之间的整数'); // 数值转换后仍检查整数与有效范围。
  if (port === 8000) throw new Error('8000 为内部服务端口，请选择其他端口'); // 避免占用原生后端专用端口。
  return `http://127.0.0.1:${port}`; // 端口只以已验证的数字进入固定回环地址。
} // 端口地址生成结束。
export function validateSetupInput(input) { // 在进入原生命令前校验首次配置且返回规范参数。
  if (!input || typeof input !== 'object' || Array.isArray(input)) throw new Error('请填写首次配置'); // 拒绝缺失或异常表单对象。
  const username = typeof input.username === 'string' ? input.username.trim() : ''; if (!username || Array.from(username).length > 128 || !/^[A-Za-z0-9_\u3400-\u4dbf\u4e00-\u9fff.-]+$/u.test(username)) throw new Error('用户名需为 1 到 128 个字符，仅限字母、数字、中文、下划线、点和横线'); // 与原生规则一致去除空白并拒绝换行或配置分隔符。
  const password = input.password; if (typeof password !== 'string' || Array.from(password).length < 12 || new TextEncoder().encode(password).length > 72) throw new Error('密码至少 12 个字符，且 UTF-8 编码不能超过 72 字节'); // 同时按字符与真实编码字节检查密码边界。
  if (password !== input.confirmPassword) throw new Error('两次输入的密码不一致'); // 确认密码必须逐字符一致。
  portAddress(input.port); const port = Number(input.port === undefined ? 1008 : input.port); return { username, password, confirmPassword: input.confirmPassword, port }; // 只返回协议声明字段并将端口转换为数值，保留标准HTTP端口。
} // 首次配置校验结束。
export function createSSEParser(onEvent) { // 构造支持任意网络分包和多行数据的事件解析器。
  const decoder = new TextDecoder('utf-8', { fatal: true }); // 跨包保留中文多字节状态并拒绝损坏编码。
  let buffer = ''; // 保留尚未组成完整行的数据。
  let event = 'message'; // 未声明名称时使用标准默认事件。
  let data = []; // 收集同一事件的所有数据行。
  let initial = true; // 仅在流开头处理字节序标记。
  function emit() { // 在空行或结束时发出完整事件。
    if (data.length) onEvent({ event, data: data.join('\n') }); // 仅对包含数据的事件回调。
    event = 'message'; // 为下一事件恢复默认名称。
    data = []; // 清空已消费的数据行。
  } // 事件提交结束。
  function line(text) { // 处理一条已经移除行分隔符的文本行。
    if (text === '') { emit(); return; } // 空行提交当前事件。
    if (text.startsWith(':')) return; // 忽略心跳与注释。
    const colon = text.indexOf(':'); // 查找标准字段和值的分界。
    const field = colon < 0 ? text : text.slice(0, colon); // 没有冒号时字段值为空。
    let value = colon < 0 ? '' : text.slice(colon + 1); // 保留字段数据的原始空白。
    if (value.startsWith(' ')) value = value.slice(1); // 标准协议只去掉一个前导空格。
    if (field === 'event') event = value || 'message'; // 保存显式事件名称。
    if (field === 'data') data.push(value); // 合并多行数据但不解析或执行内容。
  } // 单行解析结束。
  function consume(final) { // 同时支持换行、回车和跨包回车换行。
    if (initial && buffer.length) { buffer = buffer.replace(/^\uFEFF/, ''); initial = false; } // 仅去掉首个字节序标记。
    let start = 0; // 标记当前尚未处理的行开头。
    for (let index = 0; index < buffer.length; index += 1) { // 扫描已解码文本的行分隔符。
      const char = buffer[index]; // 读取当前字符。
      if (char !== '\r' && char !== '\n') continue; // 普通字符属于当前数据行。
      if (char === '\r' && index === buffer.length - 1 && !final) break; // 暂存包尾回车等待可能到来的换行。
      line(buffer.slice(start, index)); // 将完整行送入字段解析器。
      if (char === '\r' && buffer[index + 1] === '\n') index += 1; // 将回车换行作为一个分隔符。
      start = index + 1; // 下一行从分隔符后开始。
    } // 行扫描结束。
    buffer = buffer.slice(start); // 只保留尚未完成的一行。
    if (buffer.length > 2 * 1024 * 1024 || data.join('\n').length > 2 * 1024 * 1024) throw new Error('回答数据过大，请缩小问题范围'); // 限制异常事件占用内存。
    if (final) { if (buffer.length) line(buffer); buffer = ''; emit(); } // 在流结束时提交最后一条完整数据。
  } // 缓冲消费结束。
  return { // 暴露最小流式接口便于浏览器与测试复用。
    push(chunk) { buffer += decoder.decode(chunk, { stream: true }); consume(false); }, // 以流模式解码二进制分包。
    finish() { buffer += decoder.decode(); consume(true); }, // 刷新解码器并提交尾部事件。
  }; // 返回解析器。
} // 流解析器结束。
export function citationLabel(citation) { // 将真实引用定位及旧字段整理成可直接赋给textContent的可读字符串。
  if (typeof citation === 'string') return citation.trim() || '知识来源'; // 保留旧版字符串引用且为空内容提供说明。
  if (!citation || typeof citation !== 'object' || Array.isArray(citation)) return '知识来源'; // 不将数组、空值或其他类型隐式展示为对象字符串。
  const text = (value) => typeof value === 'string' ? value.trim() : ''; const integer = (value) => Number.isSafeInteger(value) && value > 0 ? value : null; // 定位文字仅接受字符串，编号与行号仅接受正整数。
  const number = integer(citation.number); const space = text(citation.space); const document = text(citation.doc_id) || text(citation.path) || text(citation.docId); // 优先使用真实网关文档编号并兼容旧字段。
  const heading = Array.isArray(citation.heading_path) ? citation.heading_path.map(text).filter(Boolean).join(' › ') : text(citation.heading_path); // 标题路径按层级连接，拒绝把对象转换为无意义字符串。
  const start = integer(citation.line_start); const end = integer(citation.line_end); const chunk = text(citation.chunk_id); // 读取真实源行号与片段编号。
  const location = [space, document].filter(Boolean).join(' / ') || text(citation.title) || text(citation.source); // 可用空间或文档即可形成来源，不再遗漏真实字段。
  const lines = start ? `第 ${start}${end && end >= start && end !== start ? `–${end}` : ''} 行` : end ? `截至第 ${end} 行` : ''; // 合法行区间保持可读，异常反向区间只显示起始行。
  return `${number ? `[${number}] ` : ''}${[location, heading, lines, chunk ? `片段 ${chunk}` : ''].filter(Boolean).join(' · ') || '知识来源'}`; // 始终返回字符串，原始HTML文字由调用方安全展示。
} // 引用来源格式化结束。
export function taskResultText(result) { // 展示真实任务的嵌套阶段统计并过滤未约定内部字段。
  if (typeof result === 'string') return result; if (!result || typeof result !== 'object' || Array.isArray(result)) return '整理结果已保存'; // 兼容旧版说明字符串并为缺省结果提供用户提示。
  const labels = { indexed: '已整理文档', indexedCount: '已整理文档', documentCount: '文档数量', documents: '文档数量', files: '文件数量', fileCount: '文件数量', chunks: '片段数量', chunkCount: '片段数量', skipped: '已跳过', failed: '未完成', added: '已新增', updated: '已更新', deleted: '已删除', unchanged: '未变化', changed_documents: '已变更文档', updated_documents: '已更新文档', unchanged_documents: '未变化文档', deleted_documents: '已删除文档', deleted_chunks: '已删除片段', message: '处理说明' }; // 仅允许用户可理解的统计名称进入界面。
  const fields = (value) => Object.entries(value).filter(([key, entry]) => labels[key] && ['string', 'number'].includes(typeof entry)).map(([key, entry]) => `${labels[key]}：${entry}`); // 保留标量原文并拒绝对象隐式转换。
  const lines = fields(result); for (const [key, title] of [['reindex', '全文整理'], ['sync', '向量同步']]) { const stage = result[key]; if (stage && typeof stage === 'object' && !Array.isArray(stage)) { const entries = fields(stage); if (entries.length) lines.push(`${title}\n${entries.join('\n')}`); } } // 按真实服务的两个阶段整理白名单统计。
  return lines.join('\n') || '整理结果已保存'; // 无可展示字段时避免向用户暴露内部结构。
} // 任务结果格式化结束。
export function reviewTextPair(detail) { // 按实际网关字段读取正文并兼容旧版与逐行差异响应。
  const fromLines = (lines) => { if (lines === undefined || lines === null) return ''; if (!Array.isArray(lines) || !lines.every((line) => typeof line === 'string')) throw new Error('修改内容格式不正确'); return lines.join('\n'); }; // 逐行数组只接受字符串，避免隐式转换掩盖协议错误。
  const before = detail.beforeContent ?? detail.before ?? fromLines(detail.diff?.before); // 优先使用实际网关原文并保留空字符串。
  const after = detail.afterContent ?? detail.content ?? detail.after ?? fromLines(detail.diff?.after); // 优先使用实际网关新文并兼容旧字段。
  if (typeof before !== 'string' || typeof after !== 'string') throw new Error('修改内容格式不正确'); // 禁止非文本响应进入可审批状态。
  return { before, after }; // 返回可交给纯文本差异渲染的双侧正文。
} // 审阅正文兼容处理结束。
export function isReviewPending(status) { // 集中判定可审批状态供加载与错误恢复共同使用。
  return ['staged', 'pending'].includes(String(status ?? '').toLowerCase()); // 实际STAGED与旧版pending可审批，其他终态与未知状态一律禁用。
} // 审阅状态判定结束。
export function diffLines(before, after, maxCells = 1000000) { // 输出安全纯文本的左右并排差异，避免生成HTML。
  const left = String(before ?? '').split('\n'); // 将旧内容按行拆分并保留尾部空行。
  const right = String(after ?? '').split('\n'); // 将新内容按行拆分并保留尾部空行。
  const rows = []; // 收集界面所需的差异行。
  const removed = []; // 暂存一个连续差异块的删除行。
  const added = []; // 暂存同一差异块的新增行。
  const conflict = (text) => /^(<{7}|={7}|>{7}|\|{7})/.test(text ?? ''); // 标识常见合并冲突边界。
  function flush() { // 将连续新增删除行配对显示。
    for (let index = 0; index < Math.max(removed.length, added.length); index += 1) { // 遍历当前差异块的最长一侧。
      const oldLine = removed[index]; // 读取可能缺省的旧行。
      const newLine = added[index]; // 读取可能缺省的新行。
      rows.push({ kind: 'change', left: oldLine?.text ?? null, right: newLine?.text ?? null, leftNo: oldLine?.number ?? null, rightNo: newLine?.number ?? null, conflict: conflict(oldLine?.text) || conflict(newLine?.text) }); // 只返回原始文本与元信息。
    } // 差异行配对结束。
    removed.length = 0; added.length = 0; // 清理已显示的暂存行。
  } // 差异块提交结束。
  let i = 0; let j = 0; // 维护左右文件的当前位置。
  let lengths = null; // 小文件使用最长公共子序列表。
  if ((left.length + 1) * (right.length + 1) <= maxCells) { // 超过预算时避免二次方空间开销。
    lengths = Array.from({ length: left.length + 1 }, () => new Uint32Array(right.length + 1)); // 创建有界动态规划矩阵。
    for (let a = left.length - 1; a >= 0; a -= 1) { // 从末尾倒序计算公共子序列。
      for (let b = right.length - 1; b >= 0; b -= 1) lengths[a][b] = left[a] === right[b] ? lengths[a + 1][b + 1] + 1 : Math.max(lengths[a + 1][b], lengths[a][b + 1]); // 保存最优公共行数。
    } // 矩阵填充结束。
  } // 精确算法预算检查结束。
  while (i < left.length || j < right.length) { // 依次生成保留原顺序的文本行。
    if (i < left.length && j < right.length && left[i] === right[j]) { // 相同行提供上下文。
      flush(); rows.push({ kind: 'same', left: left[i], right: right[j], leftNo: i + 1, rightNo: j + 1, conflict: conflict(left[i]) }); i += 1; j += 1; // 提交差异块并推进两侧。
    } else if (i < left.length && (j >= right.length || !lengths || lengths[i + 1][j] >= lengths[i][j + 1])) { // 删除优先且大文件退化为有界整块替换。
      removed.push({ text: left[i], number: i + 1 }); i += 1; // 记录旧行及其原始行号。
    } else { // 其余行属于新增内容。
      added.push({ text: right[j], number: j + 1 }); j += 1; // 记录新行及其原始行号。
    } // 当前差异分支结束。
  } // 文本行遍历结束。
  flush(); // 提交文件末尾差异块。
  let inConflict = false; // 在行级结果上追踪完整冲突块。
  for (const row of rows) { if (/^<{7}/.test(row.left ?? '') || /^<{7}/.test(row.right ?? '')) inConflict = true; row.conflict = row.conflict || inConflict; if (/^>{7}/.test(row.left ?? '') || /^>{7}/.test(row.right ?? '')) inConflict = false; } // 冲突正文与边界一并高亮，保持原始内容不变。
  return rows; // 返回可直接使用textContent的安全数据。
} // 逐行差异算法结束。
