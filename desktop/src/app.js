import { normalizeBaseURL, portAddress, validateSetupInput, createSSEParser, diffLines, reviewTextPair, isReviewPending, citationLabel, taskResultText } from './helpers.js'; // 引入无框架的安全端口、首次配置、流事件、差异、引用与真实协议工具。
const $ = (id) => document.getElementById(id); // 用固定标识查询已有界面元素。
const SESSION_KEY = 'aice.desktop.session'; // 令牌仅进入当前页面会话存储。
const state = { token: '', port: 1008, baseURL: portAddress(), space: 'personal', generation: 0, requests: new Set(), selected: null, reviewSequence: 0, treeSequence: 0, documentSequence: 0, documentController: null, pendingSequence: 0, chat: null, conversationId: null, task: null, taskTimer: null, taskStarted: 0 }; // 集中维护会话、数字端口、并发请求与页面状态。
const service = { native: typeof window.__TAURI_INTERNALS__?.invoke === 'function', status: null, busy: false, loginBusy: false, setupUnknown: false, booting: true, timer: null, pollVersion: 0, disposed: false, transition: false }; // 原生生命周期不持有任何密码或令牌。
const nativeInvoke = (command, args) => window.__TAURI_INTERNALS__.invoke(command, args); // 无打包器环境直接使用Tauri二代内部桥且仅由固定命令入口调用。
function changePort(value, message = '') { // 端口变化先清除全部会话与读取状态，避免令牌发送到另一服务。
  const address = portAddress(value); const port = Number(value); if (port !== state.port) resetSession(message); state.port = port; state.baseURL = address; $('service-port').value = String(port); $('service-port').setCustomValidity(''); $('service-address').textContent = address; // 只使用规范数值重建登录来源并清除旧输入校验状态。
} // 服务来源切换结束。
function stopServicePoll() { clearTimeout(service.timer); service.timer = null; service.pollVersion += 1; } // 轮询结束或窗口销毁时使已发出的状态请求失效。
function renderService() { // 根据原生真实状态渲染首次配置、登录和生命周期按钮。
  const status = service.status; const setup = service.native && status?.configured === false; const locked = service.busy || service.booting || service.loginBusy; const phase = status?.phase; // 未取得状态时不假定已经配置。
  $('setup-form').hidden = !setup; $('login-form').hidden = Boolean(state.token) || setup || (service.native && !status) || service.booting; $('service-port-controls').hidden = setup; // 原生初始化和普通登录互斥。
  $('service-native-controls').hidden = !service.native || Boolean(state.token); $('service-save-port').hidden = !service.native || setup; $('service-port').disabled = locked || (service.native && (!status?.configured || !['stopped', 'error'].includes(phase))); $('landing-session').hidden = !state.token; // 停止或可恢复错误允许编辑，实际保存仍由原生检查运行记录与端口；登录后才显示返回工作台入口。
  $('service-save-port').disabled = locked || !status?.configured || !['stopped', 'error'].includes(phase); $('service-start').disabled = locked || !status?.configured || !['stopped', 'error'].includes(phase); $('service-stop').disabled = locked || !status?.configured || !['ready', 'error'].includes(phase); $('service-refresh').disabled = locked; // 错误态可选择空闲端口恢复，原生拒绝任何仍有运行记录的修改。
  for (const id of ['setup-username', 'setup-password', 'setup-confirm', 'setup-port', 'setup-submit']) $(id).disabled = locked || service.setupUnknown || !setup || phase !== 'unconfigured'; $('login-submit').disabled = locked || (service.native && phase !== 'ready'); // 初始化结果不明时必须刷新状态确认，长启动期间禁止重复初始化。
  $('service-progress').hidden = !service.booting && !service.transition && phase !== 'starting'; $('service-panel').setAttribute('aria-busy', String(service.booting || service.transition || phase === 'starting')); // 启动期间展示真实不定进度。
  $('service-state').dataset.phase = phase || (service.native ? 'checking' : 'browser'); $('service-state').textContent = service.native ? `${({ unconfigured: '等待首次配置', stopped: '服务已停止', starting: '服务正在启动…', stopping: '服务正在停止…', ready: '服务已就绪', error: '服务发生错误' })[phase] || '正在检查本机服务…'}${status?.message ? ` · ${status.message}` : ''}` : '浏览器连接模式'; // 原生消息仅以文本显示且保留配置为真时的错误状态。
  $('service-description').textContent = service.native ? '关闭窗口或退出登录后服务仍会运行；需要停止时请先退出登录，再点击停止服务。' : '请先在桌面应用完成首次配置并启动服务，再填写端口连接已有本机服务。普通浏览器不能配置、启动或停止服务。'; // 明确窗口关闭不隐式停止后端。
  $('service-port-hint').textContent = service.native && status?.configured && !['stopped', 'error'].includes(phase) ? '修改端口前请先停止服务；运行期间端口已锁定。' : '默认端口 1008，8000 为内部服务保留。'; // 提供端口禁用原因。
} // 服务界面渲染结束。
function applyServiceStatus(status) { // 校验原生命令返回值并将配置来源同步到登录。
  if (!status || status.native !== true || typeof status.configured !== 'boolean' || !['unconfigured', 'stopped', 'starting', 'stopping', 'ready', 'error'].includes(status.phase)) throw new Error('本机服务状态格式不正确，请刷新状态'); // 不将未知协议误认成可以覆盖的首次配置。
  portAddress(status.port); const previous = service.status; service.status = status; service.setupUnknown = false; // 只有完整合法新状态才能解除初始化结果不明的保护。
  if (!status.configured) { if (previous?.configured !== false) { resetSession(); $('setup-username').value = status.username || 'admin'; $('setup-port').value = String(status.port); } } else { changePort(status.port, '服务端口已变化，请重新登录'); if (status.username) $('username').value = status.username; if (state.token && status.phase !== 'ready') resetSession('本机服务未就绪，请启动服务后重新登录'); } // 未配置状态强制清理旧令牌且刷新不覆盖用户输入，已配置错误仍保留登录入口。
  if (status.configured && !previous?.configured) { $('setup-password').value = ''; $('setup-confirm').value = ''; } renderService(); return status; // 已完成配置时立即清除初始化密码并切换页面。
} // 原生状态同步结束。
async function refreshServiceStatus() { // 每次服务操作前都直接读取后端新状态，不依赖界面缓存。
  if (!service.native || service.disposed) throw new Error('当前环境不支持原生服务管理'); const status = await nativeInvoke('local_status'); if (service.disposed) throw new DOMException('窗口已关闭', 'AbortError'); return applyServiceStatus(status); // 状态查询本身就是新鲜状态获取，不递归执行前置查询。
} // 状态刷新结束。
function scheduleServicePoll() { // 启动中的状态每秒查询一次，终态立即销毁计时器。
  if (service.disposed || service.timer || (!service.transition && service.status?.phase !== 'starting')) return; const version = service.pollVersion; // 保证只有一个轮询链且窗口销毁后不会重建。
  service.timer = setTimeout(() => { service.timer = null; run(async () => { try { const status = await nativeInvoke('local_status'); if (service.disposed || version !== service.pollVersion) return; applyServiceStatus(status); if (status.phase !== 'starting' && !service.transition) stopServicePoll(); else scheduleServicePoll(); } catch (error) { stopServicePoll(); if (!service.disposed) throw error; } }); }, 1000); // 每次查询返回后再排下一秒，避免重叠状态请求。
} // 原生服务轮询结束。
async function startServiceChecked() { // 启动必须使用最新的已配置且停止状态。
  const status = await refreshServiceStatus(); if (!status.configured || !['stopped', 'error'].includes(status.phase)) { if (status.phase === 'starting') scheduleServicePoll(); throw new Error('仅已配置且停止或出错的服务可以启动，请刷新状态'); } // 错误重试由原生核验运行记录，存在未清理记录时必须先停止。
  service.transition = true; service.status = { ...status, phase: 'starting', message: '正在等待本机服务健康检查' }; renderService(); scheduleServicePoll(); // 在异步命令完成前持续呈现启动进度。
  try { const result = await nativeInvoke('start_local'); if (service.disposed) return; applyServiceStatus(result); if (result.phase !== 'ready') throw new Error(result.message || '服务尚未就绪，请刷新状态'); notice('服务已就绪，请输入密码登录'); } finally { service.transition = false; stopServicePoll(); if (!service.disposed) renderService(); } // 命令返回健康终态后立即释放轮询。
} // 受控启动结束。
async function serviceAction(action) { // 将所有原生修改串行化并在错误后重新获取是否已经配置。
  if (service.busy || service.loginBusy || service.booting || service.disposed) return; service.busy = true; notice(); renderService(); // 在首个异步等待前锁住全部原生修改入口。
  try { await action(); } catch (error) { try { await refreshServiceStatus(); if (service.status?.phase === 'starting') scheduleServicePoll(); } catch { /* 保留最后一个已知配置状态，状态查询失败不能重新开放覆盖。 */ } throw typeof error === 'string' ? new Error(error) : error; } finally { service.busy = false; $('setup-password').value = ''; $('setup-confirm').value = ''; if (!service.disposed) renderService(); } // 错误字符串转为中文通知且所有提交路径清除密码。
} // 原生命令互斥入口结束。
function notice(text = '', error = false) { // 统一显示用户可读通知。
  $('notice').textContent = text; $('notice').hidden = !text; $('notice').classList.toggle('error', error); // 文本赋值避免注入内容。
} // 通知函数结束。
function quiet(error) { return error?.name === 'AbortError'; } // 主动取消请求无需显示错误弹窗。
function run(action) { // 将所有界面异步错误收敛到同一出口。
  return Promise.resolve().then(action).catch((error) => { if (!quiet(error)) notice(typeof error === 'string' ? error : error?.message || '操作失败，请稍后重试', true); }); // 原生命令中文错误字符串与普通异常均进入同一通知出口。
} // 安全异步入口结束。
function saveSession() { // 仅保存令牌与其绑定的本机服务来源。
  try { sessionStorage.setItem(SESSION_KEY, JSON.stringify({ token: state.token, port: state.port, baseURL: state.baseURL })); } catch { notice('当前窗口无法保留会话，关闭或刷新后需要重新登录'); } // 端口与来源同时保存以兼容旧会话，密码从不进入存储。
} // 会话保存结束。
function resetSession(message = '') { // 清除全部敏感状态并使旧请求失效。
  state.generation += 1; state.token = ''; state.selected = null; state.conversationId = null; state.task = null; state.space = 'personal'; state.treeSequence += 1; state.pendingSequence += 1; state.reviewSequence += 1; // 递增版本并清空空间选择以拒绝迟到响应。
  state.requests.forEach((controller) => controller.abort()); state.requests.clear(); // 取消所有正在读取的请求。
  if (state.chat) state.chat.controller.abort(); state.chat = null; // 取消进行中的回答。
  clearTimeout(state.taskTimer); state.taskTimer = null; // 停止后台任务轮询。
  try { sessionStorage.removeItem(SESSION_KEY); } catch { /* 浏览器禁用存储时没有可清理的持久会话。 */ } // 退出不依赖存储是否可用。
  $('password').value = ''; $('account-name').textContent = '尚未登录'; $('logout').hidden = true; $('login-form').hidden = false; $('workspace').hidden = true; // 恢复登录界面并清除密码。
  $('vault-tree').replaceChildren(); $('chat-history').replaceChildren(); $('diff').replaceChildren(); $('pending-list').replaceChildren(); clearDocument(); // 清理上一个用户的内容并使旧正文请求失效。
  $('review-title').textContent = '选择一条修改'; $('review-meta').textContent = ''; $('review-message').textContent = ''; // 清理审阅元信息。
  $('task-result').textContent = ''; $('task-status').textContent = '尚未开始任务'; $('task-progress').value = 0; $('task-elapsed').textContent = '耗时：—'; // 清理维护状态。
  $('approve').disabled = true; $('reject').disabled = true; $('chat-submit').disabled = false; $('chat-stop').disabled = true; $('reindex').disabled = false; $('space').value = 'personal'; $('ops-space').textContent = 'personal'; $('space-options').replaceChildren(); // 恢复默认空间与按钮并清除旧账户空间建议。
  showPage('landing'); renderService(); notice(message, Boolean(message)); // 未登录时始终回到首页并恢复原生服务面板。
} // 会话清理结束。
async function request(path, { method = 'GET', body, signal, stream = false, authenticated = true } = {}) { // 所有请求统一使用白名单来源和鉴权。
  const base = normalizeBaseURL(state.baseURL); const generation = state.generation; // 每次请求均重新验证服务地址。
  const controller = new AbortController(); state.requests.add(controller); // 跟踪请求便于退出时统一取消。
  const abort = () => controller.abort(); if (signal?.aborted) controller.abort(); else signal?.addEventListener('abort', abort, { once: true }); // 将聊天取消信号传递到真实请求。
  let timedOut = false; const timer = setTimeout(() => { timedOut = true; controller.abort(); }, 20000); // 限制连接和普通响应等待时间。
  let handedOff = false; // 仅成功交付的事件流由调用者释放资源。
  const headers = { Accept: stream ? 'text/event-stream' : 'application/json' }; // 明确请求期望的内容类型。
  if (body !== undefined) headers['Content-Type'] = 'application/json'; // 仅在存在请求体时声明JSON。
  if (authenticated && state.token) headers.Authorization = `Bearer ${state.token}`; // 令牌仅发往已验证的本机网关。
  const release = () => { clearTimeout(timer); state.requests.delete(controller); signal?.removeEventListener('abort', abort); }; // 释放定时器与监听器。
  try { // 将网络错误与业务错误集中转换。
    const response = await fetch(`${base}${path}`, { method, headers, body: body === undefined ? undefined : JSON.stringify(body), signal: controller.signal, redirect: 'error', credentials: 'omit', cache: 'no-store' }); // 禁止重定向携带身份或跳转到远程主机。
    if (generation !== state.generation) throw new DOMException('会话已切换', 'AbortError'); // 丢弃旧会话响应。
    if (response.status === 401) { resetSession('登录已失效，请重新登录'); throw new DOMException('登录已失效', 'AbortError'); } // 任何接口返回未认证都回到登录页。
    if (response.status === 409) { const error = new Error('内容发生冲突，请核对当前修改后再处理。原内容已保留。'); error.status = 409; throw error; } // 冲突只提示不覆盖审阅内容。
    if (stream && response.ok) { // 成功的流请求由调用者消费响应体。
      if (!response.headers.get('content-type')?.toLowerCase().includes('text/event-stream')) throw new Error('回答格式不正确，请检查本机服务'); // 拒绝将普通错误页面当作事件流。
      clearTimeout(timer); handedOff = true; return { response, release, controller }; // 将流生命周期交给读取函数。
    } // 流成功分支结束。
    const payload = await response.json().catch(() => null); // 非JSON响应转换成统一错误。
    if (generation !== state.generation) throw new DOMException('会话已切换', 'AbortError'); // 解析响应体期间退出也不能重新显示旧账户内容。
    if (!response.ok || !payload || (payload.code !== undefined && payload.code !== 0)) { const error = new Error(payload?.message || `请求未完成（${response.status}），请检查本机服务`); error.status = response.status; throw error; } // 使用统一响应业务码判定成功。
    return payload.data; // 前端业务逻辑只读取统一数据字段。
  } catch (error) { // 补充连接失败和超时提示。
    controller.abort(); // 失败时关闭未消费的响应体，避免错误流继续占用连接。
    if (timedOut) throw new Error('连接超时，请确认本机服务正在运行'); // 超时属于可操作错误。
    if (error instanceof TypeError) throw new Error('无法连接本机服务，请确认地址、服务状态与跨域设置'); // 隐藏底层网络异常细节。
    throw error; // 已规范的业务错误交由统一出口处理。
  } finally { if (!handedOff) release(); } // 普通请求与流握手失败立即释放，成功流在读取结束时释放。
} // 网络请求结束。
function showPage(page) { // 四个固定页面通过隐藏属性切换。
  if (!state.token && page !== 'landing') { notice('请先登录后再继续', true); return; } // 未登录只能停留在承载登录的首页。
  for (const name of ['landing', 'home', 'pending', 'ops']) $(`page-${name}`).hidden = name !== page; // 同一时刻只显示一个页面。
  document.querySelectorAll('[data-page]').forEach((button) => { if (button.dataset.page === page) button.setAttribute('aria-current', 'page'); else button.removeAttribute('aria-current'); }); // 同步无障碍导航状态。
} // 页面切换结束。
function clearDocument() { // 清空正文并立即取消上一次文档读取。
  state.documentSequence += 1; state.documentController?.abort(); state.documentController = null; // 文档版本使已完成但迟到的请求同样失效。
  $('document-title').textContent = '文档正文'; $('document-meta').textContent = ''; $('document-status').textContent = '点击目录中的文件阅读正文。'; $('document-content').textContent = ''; // 不保留其他空间或会话的正文。
  document.querySelectorAll('#vault-tree .file-name').forEach((button) => button.setAttribute('aria-pressed', 'false')); // 清除文件选择状态。
} // 文档状态清理结束。
async function loadDocument(path, space) { // 只通过鉴权HTTP接口读取授权空间内文档。
  if (space !== state.space) return; state.documentController?.abort(); const controller = new AbortController(); state.documentController = controller; const sequence = ++state.documentSequence; // 快速选择时取消旧请求并绑定当前空间版本。
  $('document-title').textContent = path.split(/[\\/]/).filter(Boolean).pop() || '文档正文'; $('document-meta').textContent = `${space} / ${path}`; $('document-status').textContent = '正在读取正文…'; $('document-content').textContent = ''; // 新文件读取期间清除旧正文，避免误认文件内容。
  document.querySelectorAll('#vault-tree .file-name').forEach((button) => button.setAttribute('aria-pressed', String(button.dataset.path === path))); // 用固定数据属性标记当前文档供键盘与验收定位。
  try { // 正文错误只更新当前选择，过期请求不影响新文件。
    const data = await request(`/v1/vault/document?space=${encodeURIComponent(space)}&path=${encodeURIComponent(path)}`, { signal: controller.signal }); // 空间和相对路径分别编码，不把路径作为浏览器导航。
    if (sequence !== state.documentSequence || space !== state.space) return; if (!data || typeof data.content !== 'string') throw new Error('文档正文格式不正确'); // 服务成功但缺少文本时不得静默显示空白。
    $('document-content').textContent = data.content; $('document-status').textContent = data.content.length ? '正文已加载' : '这是一个空文档'; // Markdown与HTML均作为原始文本显示。
  } catch (error) { if (sequence !== state.documentSequence || space !== state.space || quiet(error)) return; $('document-status').textContent = '正文读取未完成，请重新点击文件重试'; throw error; } // 禁止旧文档失败覆盖当前选择。
  finally { if (state.documentController === controller) state.documentController = null; } // 只有当前读取释放正文控制器。
} // 文档正文读取结束。
async function loadTree() { // 拉取当前空间的知识目录。
  const sequence = ++state.treeSequence; const space = state.space; // 防止多次加载的旧响应覆盖新空间。
  $('tree-status').textContent = '正在加载目录…'; clearDocument(); $('vault-tree').replaceChildren(); // 重载目录时清除正文与旧选择并取消正在读取的文件。
  try { // 局部呈现加载失败并保留全局错误出口。
    const data = await request(`/v1/vault/tree?space=${encodeURIComponent(space)}`); // 对空间参数进行URL编码。
    if (sequence !== state.treeSequence || space !== state.space) return; // 过滤迟到目录响应。
    if (!Array.isArray(data)) throw new Error('目录数据暂不可用'); // 拒绝错误数据结构。
    let count = 0; // 限制异常目录节点数量。
    function render(nodes, depth = 0) { // 递归构造纯文本目录树。
      const list = document.createElement('ul'); // 每层目录独立列表。
      for (const node of nodes) { // 遍历可信结构但不信任内容文本。
        if (!node || ++count > 10000 || depth > 40) throw new Error('目录过大，请缩小空间范围'); // 避免无限递归或渲染过载。
        const item = document.createElement('li'); const path = String(node.path ?? ''); const name = path.split(/[\\/]/).filter(Boolean).pop() || path || '未命名'; // 从文件路径提取展示名称。
        if (node.type === 'directory') { // 目录以可展开控件显示。
          const details = document.createElement('details'); const title = document.createElement('summary'); title.textContent = name; title.title = path; details.append(title); // 目录名始终使用纯文本。
          if (Array.isArray(node.children)) details.append(render(node.children, depth + 1)); details.open = depth === 0; item.append(details); // 默认展开根目录。
        } else if (node.type === 'file' && path) { const button = document.createElement('button'); button.type = 'button'; button.className = 'file-name'; button.textContent = name; button.title = path; button.dataset.path = path; button.setAttribute('aria-pressed', 'false'); button.addEventListener('click', () => run(() => loadDocument(path, space))); item.append(button); } // 文件按钮只通过受限接口读取正文，不导航到任意路径。
        list.append(item); // 加入当前层列表。
      } // 当前层遍历结束。
      return list; // 返回完整安全DOM。
    } // 目录递归函数结束。
    $('vault-tree').replaceChildren(render(data)); $('tree-status').textContent = data.length ? `已加载 ${count} 个项目` : '这个空间还没有内容'; // 显示目录或空状态。
  } catch (error) { if (sequence === state.treeSequence) $('tree-status').textContent = '目录加载未完成，可稍后重新加载'; throw error; } // 保留可重试提示。
} // 目录加载结束。
async function loadSpaces() { // 空间列表接口未就绪时允许默认个人空间继续工作。
  try { // 将可选列表失败限制在本控件。
    const spaces = await request('/v1/spaces'); // 请求当前用户可访问空间。
    if (!Array.isArray(spaces)) return; // 不可识别格式沿用手动输入。
    const options = spaces.filter((space) => space?.id).map((space) => { const option = document.createElement('option'); option.value = String(space.id); option.textContent = String(space.name || space.id); return option; }); // 空间标识作为输入值，名称作为文本说明。
    $('space-options').replaceChildren(...options); $('space-description').textContent = '可选择或输入有权限的空间'; // 更新建议列表。
  } catch (error) { if (!quiet(error) && state.token) $('space-description').textContent = '可输入空间名称，默认 personal'; } // 旧网关没有空间列表时平稳回退。
} // 空间列表加载结束。
async function enterWorkspace() { // 验证已保存令牌后打开工作台。
  const me = await request('/v1/auth/me'); // 不仅依赖本地是否存在令牌。
  $('account-name').textContent = String(me?.username || '已登录'); $('logout').hidden = false; $('login-form').hidden = true; $('workspace').hidden = false; showPage('home'); // 展示验证后的身份并直接进入知识页。
  await Promise.all([run(loadSpaces), run(loadTree)]); // 独立加载目录与空间建议并收敛各自错误。
} // 工作台初始化结束。
async function loadPending() { // 加载待审批列表。
  const sequence = ++state.pendingSequence; $('pending-list').textContent = '正在加载待处理修改…'; // 显示列表加载状态。
  const items = await request('/v1/pending'); // 使用约定的待处理列表接口。
  if (sequence !== state.pendingSequence) return; // 丢弃过期列表响应。
  if (!Array.isArray(items)) throw new Error('待审阅列表格式不正确'); // 不静默接受未知返回结构。
  const fragment = document.createDocumentFragment(); // 在离线片段中构建所有按钮。
  for (const item of items) { // 展示服务返回的所有待处理条目。
    const button = document.createElement('button'); button.type = 'button'; button.className = 'pending-item'; button.dataset.id = String(item.id); button.setAttribute('aria-pressed', String(String(state.selected?.id) === String(item.id))); // 为条目设置安全内部标识。
    const title = document.createElement('span'); title.textContent = String(item.targetPath || '未命名修改'); const meta = document.createElement('small'); meta.textContent = `${item.space || '未知空间'} · ${statusLabel(item.status)} · ${item.createdAt || ''}`; button.append(title, meta); // 路径和状态均以纯文本显示。
    button.addEventListener('click', () => run(() => loadReview(item.id))); fragment.append(button); // 每个条目绑定单次详情加载。
  } // 列表条目构造结束。
  $('pending-list').replaceChildren(fragment); if (!items.length) $('pending-list').textContent = '目前没有待处理修改'; // 空列表提供中文提示。
} // 列表加载结束。
function statusLabel(status) { // 将服务状态转换为用户可理解的中文。
  return ({ staged: '待审阅', pending: '待审阅', committed: '已批准', approved: '已批准', rejected: '已拒绝', conflict: '存在冲突', running: '进行中', done: '已完成', error: '未完成' })[String(status ?? '').toLowerCase()] || '待确认'; // 统一兼容大写网关状态和旧版小写状态，不向界面暴露内部字段。
} // 状态翻译结束。
function renderDiff(before, after) { // 使用DOM与textContent渲染左右逐行差异。
  const fragment = document.createDocumentFragment(); // 减少实际页面重复重排。
  for (const row of diffLines(before, after)) { // 算法只提供文本与行号。
    const element = document.createElement('div'); element.className = `diff-row${row.conflict ? ' conflict' : ''}`; // 对冲突标记使用明显高亮。
    for (const side of ['left', 'right']) { // 为旧新两侧创建相同结构。
      const cell = document.createElement('div'); cell.className = 'diff-cell'; if (row.kind === 'change' && row[side] !== null) cell.classList.add(side === 'left' ? 'removed' : 'added'); // 仅有真实行的一侧标记增加或删除。
      const number = document.createElement('span'); number.className = 'line-number'; number.textContent = row[`${side}No`] === null ? '' : String(row[`${side}No`]); const text = document.createElement('code'); text.textContent = row[side] ?? ''; cell.append(number, text); element.append(cell); // 不对审阅内容使用HTML解析。
    } // 左右单元格创建结束。
    fragment.append(element); // 加入完整差异行。
  } // 差异遍历结束。
  $('diff').replaceChildren(fragment); // 一次性提交安全内容。
} // 差异渲染结束。
async function loadReview(id) { // 选中一条待处理修改。
  const sequence = ++state.reviewSequence; state.selected = null; $('approve').disabled = true; $('reject').disabled = true; $('review-message').textContent = '正在加载修改内容…'; $('diff').replaceChildren(); $('review-title').textContent = '正在加载修改'; $('review-meta').textContent = ''; // 新条目加载期间禁止审批并清理旧条目展示。
  const detail = await request(`/v1/pending/${encodeURIComponent(id)}`); // 详情标识始终编码后再拼入路径。
  if (sequence !== state.reviewSequence) return; // 快速切换时仅保留最后一次选择。
  if (!detail || detail.id === undefined) throw new Error('修改详情暂不可用'); // 检查必要标识。
  state.selected = detail; $('review-title').textContent = String(detail.targetPath || '修改内容'); $('review-meta').textContent = `${detail.space || '未知空间'} · ${statusLabel(detail.status)}`; // 展示当前审阅对象。
  const { before, after } = reviewTextPair(detail); // 读取真实beforeContent与afterContent并兼容逐行diff和旧字段。
  const hasConflict = String(detail.status ?? '').toLowerCase() === 'conflict'; // 大小写冲突状态采用一致展示规则。
  renderDiff(before, after); $('review-message').textContent = hasConflict ? '存在冲突，请先核对高亮内容。' : ''; $('review-message').classList.toggle('error', hasConflict); // 保留服务标记的冲突提示。
  const actionable = isReviewPending(detail.status); $('approve').disabled = !actionable; $('reject').disabled = !actionable; // 只有STAGED或旧版pending可审批，终态与未知状态禁用。
  document.querySelectorAll('.pending-item').forEach((button) => button.setAttribute('aria-pressed', String(button.dataset.id === String(id)))); // 同步列表选中状态。
} // 审阅详情加载结束。
async function decide(action) { // 执行批准或拒绝操作并等待同步审批完成。
  const selected = state.selected; if (!selected || $('approve').disabled) return; // 避免重复提交或不存在的选择。
  $('approve').disabled = true; $('reject').disabled = true; $('pending-refresh').disabled = true; document.querySelectorAll('.pending-item').forEach((button) => { button.disabled = true; }); // 等待期间锁定当前审阅对象。
  $('review-message').classList.remove('error'); $('review-message').textContent = action === 'approve' ? '正在批准，请稍候…' : '正在拒绝，请稍候…'; // 明确后台同步处理状态。
  try { // 冲突错误在详情内呈现，保留原始内容。
    const result = await request(`/v1/pending/${encodeURIComponent(selected.id)}/${action}`, { method: 'POST', body: {} }); // 审批请求始终发送空JSON对象。
    if (state.selected !== selected) return; // 退出或切换会话后不写入旧详情。
    selected.status = result?.status || (action === 'approve' ? 'COMMITTED' : 'REJECTED'); $('review-meta').textContent = `${selected.space || '未知空间'} · ${statusLabel(selected.status)}`; $('review-message').textContent = action === 'approve' ? '已批准修改' : '已拒绝修改'; // 完成后更新状态而不替换对照内容。
    await loadPending(); // 从列表移除或更新已处理条目。
  } catch (error) { // 失败时允许重试且不丢失当前对照。
    if (!quiet(error) && state.selected === selected) { if (error.status === 409) { selected.status = 'CONFLICT'; $('review-meta').textContent = `${selected.space || '未知空间'} · ${statusLabel(selected.status)}`; } $('review-message').textContent = error.message; $('review-message').classList.add('error'); const retryable = isReviewPending(selected.status); $('approve').disabled = !retryable; $('reject').disabled = !retryable; } // 409保留正文并禁用冲突对象，其他失败仅在仍待处理时开放重试。
    throw error; // 交由统一通知收敛。
  } finally { $('pending-refresh').disabled = false; document.querySelectorAll('.pending-item').forEach((button) => { button.disabled = false; }); } // 解锁审阅列表。
} // 审批流程结束。
function addMessage(label, text, kind = '') { // 创建纯文本问答消息。
  const article = document.createElement('article'); article.className = `chat-message ${kind}`; const title = document.createElement('strong'); title.textContent = label; const content = document.createElement('p'); content.textContent = text; article.append(title, content); $('chat-history').append(article); return { article, content }; // 返回节点便于流式替换。
} // 消息构造结束。
function renderCitations(article, citations) { // 来源仅作为文字展示，不打开用户提供的URL。
  article.querySelector('.citations')?.remove(); if (!Array.isArray(citations) || !citations.length) return; // 无来源时不创建空列表。
  const list = document.createElement('ul'); list.className = 'citations'; list.setAttribute('aria-label', '回答来源'); // 来源列表支持屏幕阅读器。
  for (const citation of citations) { const item = document.createElement('li'); item.textContent = citationLabel(citation); list.append(item); } // 真实文档、标题路径、源行号及片段均安全转换为可读纯文本。
  article.append(list); // 将来源附在回答下方。
} // 来源渲染结束。
async function sendChat() { // 通过可取消的鉴权POST读取回答事件流。
  if (state.chat) return; const query = $('query').value.trim(); if (!query) return; // 拒绝空问题与重复发送。
  const turn = { controller: new AbortController(), done: false, failed: false, draft: '', citations: [] }; state.chat = turn; const generation = state.generation; // 每轮回答拥有独立取消信号。
  $('chat-submit').disabled = true; $('chat-stop').disabled = false; addMessage('你', query, 'question'); const answer = addMessage('艾斯', '正在查找知识…'); $('query').value = ''; // 立即显示问题与等待状态。
  let transport; let reader; let idleTimer; // 跟踪流资源和无数据超时。
  function idle() { clearTimeout(idleTimer); idleTimer = setTimeout(() => { turn.failed = true; turn.controller.abort(); }, 60000); } // 网络长期无响应时主动清理。
  try { // 流错误在当前回答内收敛。
    const body = { query, space: state.space, mode: 'rrf' }; if (state.conversationId) body.conversationId = state.conversationId; // 同一空间对话附带已有会话标识。
    transport = await request('/v1/chat', { method: 'POST', body, signal: turn.controller.signal, stream: true }); // 普通EventSource无法满足POST与身份要求。
    if (!transport.response.body) throw new Error('当前环境无法读取回答，请稍后重试'); reader = transport.response.body.getReader(); // 获取原始二进制流。
    const parser = createSSEParser(({ event, data }) => { // 在完整事件边界上解析JSON。
      if (generation !== state.generation || turn.done || turn.failed) return; // 丢弃旧会话与终态之后的数据。
      let payload; try { payload = JSON.parse(data); } catch { throw new Error('回答数据不完整，请重新提问'); } if (payload === null) throw new Error('回答数据不完整，请重新提问'); const name = event === 'message' ? (payload.type || payload.event || 'message') : event; // 兼容标准命名事件和显式类型字段并用中文收敛格式错误。
      if (name === 'meta' && payload.conversationId) state.conversationId = String(payload.conversationId); // 保留后续轮次所需会话标识。
      if (name === 'token') { const token = typeof payload === 'string' ? payload : payload.token ?? payload.text ?? payload.delta ?? payload.content ?? ''; if (typeof token !== 'string') throw new Error('回答内容格式不正确'); turn.draft += token; if (turn.draft.length > 2 * 1024 * 1024) throw new Error('回答过长，请缩小问题范围'); answer.content.textContent = turn.draft; } // 暂态内容只追加到文本节点。
      if (name === 'citations') { turn.citations = Array.isArray(payload) ? payload : payload.citations || []; renderCitations(answer.article, turn.citations); } // 兼容独立来源事件。
      if (name === 'done') { if (typeof payload.answer !== 'string') throw new Error('回答尚未完整，请重新提问'); turn.done = true; answer.content.textContent = payload.answer; if (payload.conversationId) state.conversationId = String(payload.conversationId); renderCitations(answer.article, payload.citations || turn.citations); } // 最终答案覆盖暂态文本避免重复。
      if (name === 'error') { const error = new Error(payload.message || payload.error || '回答未完成，请重新提问'); if (payload.status === 401 || payload.code === 401 || payload.code === 40101) { resetSession('登录已失效，请重新登录'); throw new DOMException('登录已失效', 'AbortError'); } throw error; } // 流内错误也可触发身份失效。
      $('chat-history').scrollTop = $('chat-history').scrollHeight; // 让最新回答保持可见。
    }); // 完整事件处理结束。
    idle(); // 首个事件同样需要等待上限。
    while (!turn.done) { const { value, done } = await reader.read(); if (done) { parser.finish(); break; } idle(); parser.push(value); } // 持续读取并跨包解码直到最终答案。
    if (!turn.done) throw new Error('回答连接已结束，请重新提问'); // 无最终事件时不将半截内容当作完成。
  } catch (error) { // 清理暂态回答与来源以避免误认半成品。
    if (generation === state.generation) { answer.content.textContent = quiet(error) && !turn.failed ? '已断开回答，可以重新提问。' : turn.failed ? '等待回答超时，请重新提问。' : error instanceof TypeError ? '回答连接异常，请确认服务状态后重新提问' : error.message || '回答未完成，请重新提问'; answer.article.querySelector('.citations')?.remove(); if (!quiet(error)) notice(answer.content.textContent, true); } // 中断与错误都不保留暂态答案，底层解码和网络错误转换为中文。
  } finally { // 无论正常结束、失败或取消都释放流资源。
    clearTimeout(idleTimer); if (reader) { await reader.cancel().catch(() => {}); reader.releaseLock(); } transport?.release(); // 取消未读数据并释放请求追踪。
    if (state.chat === turn) { state.chat = null; $('chat-submit').disabled = false; $('chat-stop').disabled = true; } // 仅由当前轮次恢复发送按钮。
  } // 流资源清理结束。
} // 聊天发送结束。
function updateTask(task) { // 将后台任务状态转换为进度和耗时。
  const status = task.status; const localElapsed = Date.now() - state.taskStarted; const elapsed = Number.isFinite(task.elapsedMs) ? status === 'running' ? Math.max(task.elapsedMs, localElapsed) : task.elapsedMs : localElapsed; // 运行中用本轮计时补足服务尚未落库的耗时，终态优先使用服务真实耗时。
  $('task-status').textContent = status === 'running' ? '正在重新整理知识，请稍候…' : status === 'done' ? '知识整理已完成' : '知识整理未完成'; $('task-elapsed').textContent = `耗时：${(Math.max(0, elapsed) / 1000).toFixed(1)} 秒`; // 界面不暴露内部状态名称。
  if (status === 'running') $('task-progress').removeAttribute('value'); else $('task-progress').value = status === 'done' ? 1 : 0; // 无百分比接口时使用真实不定进度。
  const summary = taskResultText(task.result); // 真实全文整理与向量同步的嵌套结果转换为中文统计。
  $('task-result').textContent = status === 'error' ? String(task.error?.message || task.error || '任务发生错误，可重新尝试') : status === 'done' ? summary : ''; // 结果和错误仅以文本呈现。
} // 任务状态渲染结束。
async function pollTask(id, generation) { // 轮询任务且在会话改变时立即失效。
  try { // 捕获轮询中的网络异常。
    const task = await request(`/v1/ops/tasks/${encodeURIComponent(id)}`); if (generation !== state.generation || state.task !== id) return; // 防止旧任务覆盖新任务。
    if (!task || !['running', 'done', 'error'].includes(task.status)) throw new Error('任务状态暂不可用'); updateTask(task); // 严格检查服务约定状态。
    if (task.status === 'running') state.taskTimer = setTimeout(() => run(() => pollTask(id, generation)), 1000); else { state.task = null; $('reindex').disabled = false; } // 终态停止轮询并恢复入口。
  } catch (error) { if (generation === state.generation) { state.task = null; $('reindex').disabled = false; updateTask({ status: 'error', error: error.message }); } throw error; } // 失败停止轮询避免无界请求。
} // 任务轮询结束。
async function startReindex() { // 为当前空间创建一个后台整理任务。
  if (state.task || $('reindex').disabled) return; $('reindex').disabled = true; state.taskStarted = Date.now(); updateTask({ status: 'running', elapsedMs: 0 }); // 在创建请求期间也禁止重复点击。
  try { const task = await request('/v1/ops/reindex', { method: 'POST', body: { space: state.space } }); if (!task?.id || !['running', 'done', 'error'].includes(task.status)) throw new Error('任务状态暂不可用，请重新尝试'); state.task = String(task.id); updateTask(task); if (task.status === 'running') await pollTask(state.task, state.generation); else { state.task = null; $('reindex').disabled = false; } } catch (error) { if (state.token) { state.task = null; $('reindex').disabled = false; updateTask({ status: 'error', error: error.message }); } throw error; } // 创建成功后沿用服务任务标识轮询。
} // 创建任务结束。
$('service-port').addEventListener('input', () => { // 任何编辑都立即使另一端口的会话、任务和正文失效。
  if (service.native && (service.busy || !['stopped', 'error'].includes(service.status?.phase))) { $('service-port').value = String(state.port); return; } if (state.token || Number($('service-port').value) !== state.port) resetSession(); // 拒绝原生运行中绕过禁用属性切换端口。
  try { const address = portAddress($('service-port').value); $('service-address').textContent = address; $('service-port').setCustomValidity(''); if (!service.native) changePort($('service-port').value); } catch (error) { $('service-address').textContent = '请输入有效端口'; $('service-port').setCustomValidity(error.message); } // 编辑中的非法值不能成为任何HTTP请求来源。
}); // 数字端口编辑事件结束。
$('setup-form').addEventListener('submit', (event) => { // 首次配置从原生状态确认到初始化和启动始终串行。
  event.preventDefault(); run(() => serviceAction(async () => { // 原生命令互斥锁在读取状态之前立即锁定提交。
    let input = validateSetupInput({ username: $('setup-username').value, password: $('setup-password').value, confirmPassword: $('setup-confirm').value, port: $('setup-port').value }); // 密码只保存在此次异步函数的局部变量中。
    try { const status = await refreshServiceStatus(); if (status.configured || status.phase !== 'unconfigured') throw new Error('本机配置状态已经变化，请按当前服务状态继续'); service.setupUnknown = true; await nativeInvoke('initialize_local', { input }); } finally { input.password = ''; input.confirmPassword = ''; input = null; $('setup-password').value = ''; $('setup-confirm').value = ''; } // 保存成功或异常立即销毁密码，启动等待不保留秘密。
    await startServiceChecked(); // 初始化完成后再次读取最新状态，随后执行健康检查启动。
  })); // 初始化错误后统一刷新配置，避免已写入配置却继续开放覆盖。
}); // 首次配置提交绑定结束。
$('service-start').addEventListener('click', () => run(() => serviceAction(startServiceChecked))); // 已有配置默认不自动启动，明确点击才进入原生启动。
$('service-stop').addEventListener('click', () => run(() => serviceAction(async () => { const status = await refreshServiceStatus(); if (!status.configured || !['ready', 'error'].includes(status.phase)) throw new Error('仅已就绪或出错的服务可以停止'); resetSession(); applyServiceStatus(await nativeInvoke('stop_local')); stopServicePoll(); notice('服务已停止，可修改端口或重新启动'); }))); // 停止前使用新鲜状态并清除鉴权与后台读取。
$('service-save-port').addEventListener('click', () => run(() => serviceAction(async () => { const value = $('service-port').value; portAddress(value); const port = Number(value); const status = await refreshServiceStatus(); if (!status.configured || !['stopped', 'error'].includes(status.phase)) throw new Error('请先停止服务，再保存端口'); await nativeInvoke('set_local_port', { port }); const result = await refreshServiceStatus(); if (result.port !== port) throw new Error('端口尚未保存，请刷新状态后重试'); notice('端口已保存，请启动服务后登录'); }))); // 只有真实停止状态允许修改原生配置且保存结果再从状态读取。
$('service-refresh').addEventListener('click', () => run(() => serviceAction(async () => { const status = await refreshServiceStatus(); if (status.phase === 'starting') scheduleServicePoll(); }))); // 异常状态可主动重新检查但不能覆盖已有配置。
$('login-form').addEventListener('submit', (event) => { // 表单提交同时覆盖点击与回车。
  event.preventDefault(); if ($('login-submit').disabled || service.loginBusy) return; service.loginBusy = true; renderService(); // 同一时刻只允许一个登录请求且状态刷新不得解除登录锁。
  run(async () => { try { if (service.native) { const status = await refreshServiceStatus(); if (!status.configured || status.phase !== 'ready') throw new Error('请先启动本机服务，等待就绪后登录'); } else changePort($('service-port').value); $('login-submit').disabled = true; const data = await request('/v1/auth/login', { method: 'POST', body: { username: $('username').value.trim(), password: $('password').value }, authenticated: false }); if (!data?.token || typeof data.token !== 'string') throw new Error('登录结果不完整，请重试'); state.token = data.token; saveSession(); $('password').value = ''; notice(); await enterWorkspace(); } finally { $('password').value = ''; service.loginBusy = false; renderService(); } }); // 登录仅发往当前规范端口，完成或失败都清除密码并按真实状态恢复按钮。
}); // 登录事件绑定结束。
$('logout').addEventListener('click', () => resetSession()); // 主动退出立即清除页面会话。
document.querySelectorAll('[data-page]').forEach((button) => button.addEventListener('click', () => { showPage(button.dataset.page); if (state.token && button.dataset.page === 'pending') run(loadPending); })); // 审阅页每次进入刷新列表。
$('landing-workspace').addEventListener('click', () => showPage('home')); // 登录后从首页一键返回知识页。
$('space-form').addEventListener('submit', (event) => { event.preventDefault(); run(async () => { const space = $('space').value.trim(); if (!space) throw new Error('请填写知识空间'); if (state.chat) throw new Error('请先断开当前回答，再切换空间'); if (space !== state.space) { state.space = space; state.conversationId = null; $('chat-history').replaceChildren(); } $('ops-space').textContent = space; await loadTree(); }); }); // 空间变化时开始全新对话避免混用上下文。
$('pending-refresh').addEventListener('click', () => run(loadPending)); // 用户可重试列表加载。
$('approve').addEventListener('click', () => run(() => decide('approve'))); // 通过固定动作执行批准。
$('reject').addEventListener('click', () => run(() => decide('reject'))); // 通过固定动作执行拒绝。
$('chat-form').addEventListener('submit', (event) => { event.preventDefault(); run(sendChat); }); // 发送问题统一进入异步错误出口。
$('chat-stop').addEventListener('click', () => state.chat?.controller.abort()); // 断开按钮主动终止POST读取。
$('chat-reset').addEventListener('click', () => { if (state.chat) { notice('请先断开当前回答，再开始新对话', true); return; } state.conversationId = null; $('chat-history').replaceChildren(); notice('已开始新对话'); }); // 重置历史和服务会话标识。
$('reindex').addEventListener('click', () => run(startReindex)); // 后台任务只由用户点击创建。
window.addEventListener('beforeunload', () => { service.disposed = true; stopServicePoll(); state.requests.forEach((controller) => controller.abort()); clearTimeout(state.taskTimer); $('password').value = ''; $('setup-password').value = ''; $('setup-confirm').value = ''; }); // 关闭仅释放界面请求、轮询与密码，绝不自动停止后端服务。
async function boot() { // 单一启动入口先确认原生配置，再决定是否恢复同端口会话。
  let saved = null; try { saved = JSON.parse(sessionStorage.getItem(SESSION_KEY) || 'null'); } catch { resetSession(); } // 先读取会话副本，原生端口同步时不得误用旧来源。
  try { // 原生初始化失败时不回退成可覆盖的未配置状态。
    if (service.native) { const status = await refreshServiceStatus(); if (!status.configured) return; if (status.phase === 'starting') scheduleServicePoll(); if (status.phase !== 'ready') { resetSession(); return; } } // 已有配置检查后留在登录页，只有用户明确点击才启动。
    if (!saved) return; try { // 浏览器旧会话与原生会话都通过严格端口重新构造来源。
      if (typeof saved.token !== 'string' || !saved.token) throw new Error('会话无效'); let port; // 令牌必须属于可验证的合法端口。
      if (saved.port !== undefined) { portAddress(saved.port); port = Number(saved.port); } else { const old = new URL(normalizeBaseURL(saved.baseURL)); port = Number(old.port || 80); portAddress(port); } // 兼容旧版只保存localhost或127地址的会话并正确处理HTTP默认端口。
      if (saved.baseURL !== undefined) { const old = new URL(normalizeBaseURL(saved.baseURL)); if (Number(old.port || 80) !== port) throw new Error('会话端口不一致'); } // 损坏的来源与端口组合不得恢复。
      if (service.native && port !== state.port) throw new Error('服务端口已变化，请重新登录'); if (!service.native) changePort(port); state.token = saved.token; // 原生令牌只能恢复到状态检查确认的相同端口。
    } catch { resetSession(); return; } // 无效旧会话统一清理且不尝试向新服务验证旧令牌。
    await enterWorkspace(); // 令牌仍须由真实鉴权接口验证后才能展示工作区。
  } catch (error) { if (state.token) resetSession(); throw typeof error === 'string' ? new Error(error) : error; } finally { service.booting = false; renderService(); } // 启动结束后统一解除界面锁，无并行自动登录竞争。
} // 页面启动入口结束。
renderService(); run(boot); // 首次渲染仅显示检查状态，随后按序确认原生配置与窗口会话。
