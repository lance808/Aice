# 桌面工作台配置与接口约定

此目录对应第 8 周 Day43–45。前端为原生 HTML、CSS、JavaScript，无框架、无前端打包器；三个页面使用同一入口的三个 `section` 显隐切换。所有非空代码行附有中文注释。JSON 语法不允许注释，以下按实际物理行逐行登记；括号与数组结束行同样登记。

## 新文件用途

| 文件 | 用途 |
| --- | --- |
| [package.json](./package.json) | 提供桌面开发、发布与纯 JS 测试命令，只依赖 Tauri CLI。 |
| [index.html](./src/index.html) | 登录、知识目录与问答、内容审阅、运行维护三个页面区块及静态预览 CSP。 |
| [app.js](./src/app.js) | 会话、白名单 API 请求、目录文件正文读取、审批、POST 事件流、任务轮询与统一错误处理。 |
| [helpers.js](./src/helpers.js) | 可独立测试的本机地址校验、UTF8 事件流解析、真实引用与任务结果格式化、审阅正文与状态兼容及有计算预算的逐行差异算法。 |
| [helpers.test.js](./tests/helpers.test.js) | 验证真实引用定位与任务嵌套结果、审阅协议、地址绕过拒绝、跨包中文、多种换行、流尾部、损坏编码、恶意 HTML 原文和差异回退。 |
| [Cargo.toml](./src-tauri/Cargo.toml) | 最小 Tauri2 Rust 依赖和内置资源协议特性。 |
| [build.rs](./src-tauri/build.rs) | 官方 Tauri 构建入口。 |
| [main.rs](./src-tauri/src/main.rs) | 单窗口桌面壳、导航白名单和禁止新窗口；不注册原生业务命令。 |
| [tauri.conf.json](./src-tauri/tauri.conf.json) | 静态资源目录、主窗口、安全策略和 Windows 安装目标。 |
| [default.json](./src-tauri/capabilities/default.json) | 只给主窗口授予 `core:default`。 |
| [icon.ico](./src-tauri/icons/icon.ico) | 自制多尺寸 Windows 图标，供编译资源和安装包使用，二进制资源无需逐行注释。 |
| [CONFIG.md](./CONFIG.md) | 本文件，登记所有配置行、接口约定、运行方式及浏览器验收流程。 |

## JSON 逐行说明

[package.json](./package.json) 的每一行：

| 行 | 字段或结构 | 中文说明 |
| --- | --- | --- |
| 1 | `{` | 包配置对象开始。 |
| 2 | `name` | 桌面前端包名，仅供本地开发工具识别。 |
| 3 | `version` | 桌面版本，与 Rust 和 Tauri 配置一致。 |
| 4 | `private` | 防止误发布到包仓库。 |
| 5 | `type` | 使用浏览器与 Node 共用的 ES 模块。 |
| 6 | `scripts` | 开发命令对象开始。 |
| 7 | `dev` | 由 Tauri CLI 启动静态前端开发服务和桌面壳。 |
| 8 | `build` | 由 Tauri CLI 生成发布程序与 Windows NSIS 安装包。 |
| 9 | `test` | 使用 Node 内置测试器；同进程模式避免受限环境创建子进程。 |
| 10 | `},` | 开发命令对象结束。 |
| 11 | `devDependencies` | 开发依赖对象开始。 |
| 12 | `@tauri-apps/cli` | 仅使用 Tauri2 官方命令行工具，无前端框架与打包器。 |
| 13 | `}` | 开发依赖对象结束。 |
| 14 | `}` | 包配置对象结束。 |

[tauri.conf.json](./src-tauri/tauri.conf.json) 的每一行：

| 行 | 字段或结构 | 中文说明 |
| --- | --- | --- |
| 1 | `{` | 桌面配置对象开始。 |
| 2 | `$schema` | Tauri2 配置模式，仅供编辑器校验，不在运行时访问远程地址。 |
| 3 | `productName` | 中文应用名与安装包显示名。 |
| 4 | `version` | 桌面发布版本。 |
| 5 | `identifier` | 稳定的应用唯一标识。 |
| 6 | `build` | 构建配置开始。 |
| 7 | `frontendDist` | 相对 Rust 项目指向静态前端目录，发布时直接内嵌。 |
| 8 | `},` | 构建配置结束；故意不设置 `devUrl`、前置开发或构建命令。 |
| 9 | `app` | 桌面运行配置开始。 |
| 10 | `withGlobalTauri` | 不向页面暴露全局 Tauri JavaScript 接口。 |
| 11 | `windows` | 唯一窗口配置数组开始。 |
| 12 | `{` | 主窗口配置开始。 |
| 13 | `label` | 与最小权限文件匹配的窗口标识。 |
| 14 | `title` | 中文窗口标题。 |
| 15 | `url` | 只加载本地入口页面。 |
| 16 | `create` | 禁止自动创建窗口，由 Rust 创建以安装导航限制。 |
| 17 | `width` | 默认逻辑像素宽度。 |
| 18 | `height` | 默认逻辑像素高度。 |
| 19 | `minWidth` | 最小窗口宽度，布局可自行换为单列。 |
| 20 | `minHeight` | 最小窗口高度。 |
| 21 | `resizable` | 允许用户调整窗口尺寸。 |
| 22 | `devtools` | 不开放内置开发工具。 |
| 23 | `}` | 主窗口配置结束。 |
| 24 | `],` | 窗口数组结束。 |
| 25 | `security` | 安全配置开始。 |
| 26 | `csp` | 默认只读取本地资源；连接仅允许应用自身、本机 IPv4 和 localhost 端口；禁止对象、基础地址覆盖、表单提交与被其他页面嵌入。 |
| 27 | `capabilities` | 显式只载入默认最小权限文件。 |
| 28 | `}` | 安全配置结束。 |
| 29 | `},` | 桌面运行配置结束。 |
| 30 | `bundle` | 发布包配置开始。 |
| 31 | `active` | 允许 CLI 发布阶段生成安装包。 |
| 32 | `targets` | 目标为 Windows NSIS 安装包。 |
| 33 | `icon` | 使用本目录提供的多尺寸 Windows 图标。 |
| 34 | `}` | 发布包配置结束。 |
| 35 | `}` | 桌面配置对象结束。 |

[default.json](./src-tauri/capabilities/default.json) 的每一行：

| 行 | 字段或结构 | 中文说明 |
| --- | --- | --- |
| 1 | `{` | 权限对象开始。 |
| 2 | `identifier` | 被 Tauri 安全配置引用的能力名称。 |
| 3 | `description` | 说明主窗口基本权限与固定服务命令，不授予任意文件或shell执行。 |
| 4 | `windows` | 能力仅适用于主窗口。 |
| 5 | `permissions` | 只有 `core:default`；没有文件系统、Shell、原生 HTTP 或其他插件权限。 |
| 6 | `}` | 权限对象结束。 |

## 会话与安全边界

本地网关默认 `http://127.0.0.1:1008`，界面只选择数字端口并自动生成127.0.0.1地址，拒绝8000内部端口、非整数和越界值；旧会话可解析合法localhost地址，但新登录固定使用规范回环地址。每次请求重新校验来源，拒绝 HTTP 重定向，不带浏览器 Cookie；令牌只通过 `Authorization: Bearer` 发送到该来源。

令牌与绑定的服务来源只保存在当前窗口 `sessionStorage`；存储不可用时回退内存。不使用 `localStorage`，密码不写入任何存储且每次登录结束立即清空。退出和 HTTP 401 会清除目录、对话、审阅、任务状态及空间建议，并取消请求、聊天和轮询。启动恢复令牌后必须先调用当前用户接口重新校验。

目录名、文件正文、回答、来源与错误均使用 `textContent`；没有用户内容 `innerHTML`。引用来源只显示为文字，不创建任意 URL 链接。Rust 窗口只允许应用内置来源或 CLI 注入的精确本机开发来源中的 `/`、`/index.html`，禁止其他页面导航、查询参数和新窗口。普通请求等待上限 20 秒；聊天成功握手后按 60 秒无数据超时取消。

静态入口和Tauri配置CSP明确放行 ipc: 与 http://ipc.localhost，只用于五个固定首次配置和服务命令：local_status、initialize_local、start_local、stop_local、set_local_port。原生状态固定应用数据根与代码根，页面不能传任意路径、PID、命令或脚本；不授予fs/shell插件权限，普通浏览器无法调用该原生桥。

## 接口形状假设

除聊天事件流外，接口均返回 `{code:0,message:"ok",data:...}`；非零业务码、HTTP 错误或不合法 JSON 均收敛为提示。HTTP 401 返回登录，409 原样保留已加载对照并显示冲突文字。

| 请求 | 当前读取或发送的数据 |
| --- | --- |
| `POST /v1/auth/login` | 请求 `{username,password}`；读取 `data.token`。 |
| `GET /v1/auth/me` | 读取 `data.username`；用于验证会话。 |
| `GET /v1/spaces` | 可选，读取 `data:[{id,name}]`；不可用时仍可手工输入空间，默认 `personal`。 |
| `GET /v1/vault/tree?space=...` | 读取 `data:[{path,type:"file"或"directory",children:[]}]`；每层列表递归渲染，前端最多 10000 节点、40 层，服务端可以采用更严格上限；文件显示为可点击按钮。 |
| `GET /v1/vault/document?space=...&path=...` | 点击文件后读取 `{path,content,hash}`，将 `content` 通过 `textContent` 展示在正文区；空间与相对路径分别编码，空正文显示明确提示；快速切换取消旧读取，切换空间、重载目录及退出清除正文并过滤迟到响应。 |
| `GET /v1/pending` | 读取 `data:[{id,space,targetPath,status,createdAt}]`，后端负责返回当前用户可审阅列表。 |
| `GET /v1/pending/{id}` | 优先读取 `{id,space,targetPath,status,beforeContent,afterContent}`；兼容旧 `before/content/after` 和 `diff:{before:[字符串行],after:[字符串行]}`；显式空正文不会被回退覆盖。 |
| `POST /v1/pending/{id}/approve` | 请求 `{}`；读取 `{status,commitHash,docId}` 中的 `status`，缺省按已批准处理。 |
| `POST /v1/pending/{id}/reject` | 请求 `{}`；读取同类 `status`，缺省按已拒绝处理。 |
| `POST /v1/ops/reindex` | 请求 `{space}`；接受 HTTP 202，读取 `{id,status:"running"}`。 |
| `GET /v1/ops/tasks/{id}` | 读取 `{id,status:"running"或"done"或"error",elapsedMs,result,error}`；运行中每秒轮询一次，无百分比时显示不定进度，终态停止；真实嵌套 `result.reindex/result.sync` 与旧版平铺统计均转换为中文白名单字段。 |
| `POST /v1/chat` | 请求 `{query,space,mode:"rrf",conversationId?}`，返回 `text/event-stream`，附带身份请求头；不使用 EventSource。 |

审阅状态兼容实际网关大写 `STAGED/COMMITTED/REJECTED/CONFLICT/ERROR` 以及旧版小写名称，并全部转换为中文。只有 `STAGED` 或兼容的 `pending` 开放审批；终态、缺失及未知状态禁用。批准响应缺失状态时记为 `COMMITTED`，拒绝缺失时记为 `REJECTED`，列表刷新失败不会重新开放已完成条目的按钮。

聊天每条 `data` 为 JSON：`meta` 读取 `conversationId`；`token` 支持 JSON 字符串或对象的 `token/text/delta/content` 文本；`citations` 支持数组或 `{citations:[]}`；`done` 必须含最终 `answer`，可携带 `conversationId,citations`；`error` 支持 `message/error` 与 `status/code`。未指定 `event` 时也兼容 JSON 对象 `type/event` 名称。来源条目优先支持真实字段 `{number,space,doc_id,heading_path,line_start,line_end,chunk_id}`，示例显示 `[2] personal / 事件/睡眠.md · 睡眠记录 › 调整计划 · 第 12–18 行 · 片段 chunk-42`；`heading_path` 可为字符串或字符串数组，编号与行号仅接受正整数。兼容字符串与旧 `{title,source,path,docId}`，无可读字段时显示“知识来源”，不会把对象隐式变成 `[object Object]`。全部通过 `textContent` 赋值，包含 HTML 的来源仍为原始文字。独立 `citations` 事件与最终 `done.citations` 均支持。

最终 `done.answer` 覆盖暂态累计内容。服务错误、断流、解码失败、损坏 JSON、主动断开或超时均清理暂态回答和来源，显示中文原因。切换知识空间清除对话标识，进行中回答必须先断开。差异算法在百万动态规划单元内进行行级对齐，大文件退化为保序整块并排比较；冲突边界与其间的正文整块高亮。

## 首次向导与服务按钮 <!-- 图形初始化替代手工编辑凭证 -->

原生打开先local_status，无配置且无用户时显示setup-form；填写管理员、两次密码和setup-port默认1008，点击保存并启动，顺序调用initialize_local与start_local并轮询真实健康。成功清空初始密码，回到登录；日常服务停止时点击启动，退出后可点击停止。改service-port后保存端口，仅无运行记录时原生才接受，错误占用可选空闲端口恢复。完整操作与数据保护见[首次向导指南](../docs/first-run.md)。 <!-- 操作流程 -->

## 托盘常驻与退出回收

原生窗口的关闭按钮在捕获阶段由桥接层接管，只调用 `window_close` 隐藏到托盘，不再触发原型脚本的旧退出确认框；最小化仍调用 `window_minimize` 到任务栏。托盘图标左键恢复窗口，右键菜单提供显示主窗口、随状态切换的启动/停止服务、重启本地服务、开机自启和退出。Rust 宿主以同一状态机禁用操作中的菜单项并更新悬停提示；托盘或前端发起的启停成功后通过 `aice-service-changed` 事件刷新窗口状态。退出菜单先等待 `ServiceManager` 的变更 helper 结束，再执行 `desktop_setup.py stop`，由 `start.ps1 -Stop` 核验归属后停止两服务；停服失败或超时会留在托盘并给出原生提示，不直接强退。开机自启默认关闭，Rust 读取 `HKCU\Software\Microsoft\Windows\CurrentVersion\Run` 的 `Aice` 值应答 `get_autostart`；设置页或托盘修改后由 `set_autostart` 统一写入并发送 `aice-autostart-changed` 同步另一处。 <!-- 原生托盘行为 -->

## 运行说明

以下命令从桌面目录执行。前三条检查直接使用已有 Node，无需安装依赖；开发与发布命令要求已有 Tauri CLI 及 Windows 桌面构建环境。

```powershell
Set-Location D:\Aice\desktop # 进入桌面项目目录。
& 'D:\Node\node.exe' --test --test-isolation=none tests/helpers.test.js # 使用同进程模式运行真实辅助函数测试。
& 'D:\Node\node.exe' --check src/app.js # 检查浏览器入口脚本语法。
& 'D:\Node\node.exe' --check src/helpers.js # 检查浏览器与测试共用模块语法。
& 'D:\Node\node.exe' --check tests/helpers.test.js # 检查测试脚本语法。
npm run dev # 在已有依赖和工具链环境下启动Tauri内置静态服务及桌面壳。
npm run build # 在已有依赖和工具链环境下构建Windows程序及NSIS安装包。
```

开发配置不设置 `devUrl`，Tauri2 CLI 在检测到 `frontendDist` 目录时自动启动内建静态服务，默认端口 1430，并将实际 `devUrl` 注入运行配置；无需自行启动前端服务。生产资源直接内嵌。此行为已按 [Tauri CLI 官方源码](https://github.com/tauri-apps/tauri/blob/dev/crates/tauri-cli/src/dev.rs) 核对，配置与导航 API 分别参考 [Tauri2 配置](https://v2.tauri.app/reference/config/) 和 [窗口构建器](https://docs.rs/tauri/latest/tauri/webview/struct.WebviewWindowBuilder.html)。

Windows 桌面开发与发布需要 Rust MSVC 工具链、Windows SDK、WebView2 与 NSIS 下载条件。网关必须允许桌面页面实际来源的跨域请求（包括 `Authorization`、`Content-Type` 和 OPTIONS），生产通常是 `http://tauri.localhost`，CLI 内建开发服务通常是 `http://127.0.0.1:1430`；这两个来源应在网关按开发/生产配置明确允许。不要通过放宽任意远程来源解决联调问题。

## 浏览器真实网关验收

所有选择器均来自现有静态 DOM，无需框架或原生命令。测试需使用独立临时记忆库与明确的测试账户，审批 fixture 由真实写入接口暂存；成功审批将真正写入测试 Markdown 并提交到测试仓库。

| 流程 | 实际选择器与期望 |
| --- | --- |
| 登录 | 填写 `#base-url`、`#username`、`#password` 后点击 `#login-submit`；等待 `#workspace` 可见，`#account-name` 显示用户名且密码已清空。 |
| 三页切换 | 点击 `[data-page="home"]`、`[data-page="pending"]`、`[data-page="ops"]`；分别只显示 `#page-home`、`#page-pending`、`#page-ops`，导航 `aria-current="page"` 同步。 |
| 真实正文读取 | 可先填 `#space` 并提交 `#space-form`；必要时展开 `#vault-tree details > summary`，点击 `#vault-tree .file-name[data-path="事件/example.md"]`，等待 `#document-status` 为“正文已加载”，断言 `#document-content` 的 `textContent` 等于接口原始正文，`#document-meta` 显示空间及相对路径，选中文件 `aria-pressed="true"`。 |
| 正文并发与安全 | 快速选择两份文件，最终 `#document-title/#document-content` 只显示后一份；正文含 `<script>` 或 `<img onerror>` 时断言 `#document-content` 内无这些元素且文字完整；重载 `#space-form` 或退出后旧正文清空。 |
| 问答引用 | 填 `#query` 并提交 `#chat-form`；等待 `#chat-submit` 恢复可用，检查 `#chat-history .chat-message:not(.question) p` 为最终答案，`.citations li` 包含真实编号、`space/doc_id`、标题路径、行号与片段，无“未知”或 `[object Object]`；取消用 `#chat-stop`。 |
| 查看待审阅 | 点击 `[data-page="pending"]`，等待 `#pending-list .pending-item[data-id="实际编号"]` 后点击；`#review-meta` 显示“待审阅”，`#diff .diff-cell:first-child code` 与 `.diff-cell:last-child code` 分别重建 `beforeContent/afterContent`，`#approve/#reject` 可用。 |
| 批准或拒绝 | 点击 `#approve` 或 `#reject`，等待 `#review-message` 为“已批准修改”或“已拒绝修改”；核对真实网关及测试文档结果，`#review-meta` 更新且审批按钮保持禁用。 |
| 审批冲突 | 先选中真实 `STAGED` 条目并保存 `#diff` 的 `textContent`，再在测试记忆库更改基线后点击 `#approve`；真实 POST 返回 409，`#review-message.error` 含冲突说明，`#diff` 文本仍与点击前相同，元信息更新为冲突且审批按钮立即禁用；刷新并重新选中真实冲突详情后仍禁用。 |
| 任务运行与完成 | 点击 `[data-page="ops"]` 后点击 `#reindex`；创建及轮询期间按钮禁用，`#task-status` 显示正在整理且 `#task-progress` 无 `value`；`done` 后显示完成、进度值为 1、`#task-result` 为真实全文与向量阶段统计、按钮恢复；`#task-elapsed` 显示耗时。 |
| 任务失败 | 让测试能力服务明确返回失败，重新点击 `#reindex`；最终 `#task-status` 显示未完成，`#task-result` 显示服务端脱敏错误，进度值为 0、按钮恢复；不将失败报告为成功。 |
| 退出与失效 | 点击 `#logout`，或让真实请求返回 401；登录表单恢复，目录、正文、问答、审阅、任务与空间建议清空，活动读取和任务轮询停止。 |

原生窗口采用运行时便携模式：显式绝对 AICE_HOME 优先，否则独立 exe 所在目录为根；仅当 exe 位于完整项目的 desktop/src-tauri/target 下时自动识别项目根。WebView2 数据固定在根下 runtime/desktop，TEMP/TMP/TMPDIR 无条件切到 runtime/tmp/desktop，启动错误写 runtime/logs/startup-error.log；这些初始化在 Tauri 启动前完成，不再回退 LOCALAPPDATA 或系统 TEMP。 <!-- 默认便携路径 -->

已有 AICE_DESKTOP_DATA_DIR 配置仍可使用，但必须是 AICE_HOME 内的绝对目录；外部目录、相对路径和 .. 上跳明确报错。应用根目录必须可写，不能把便携版放进无写权限的 Program Files 后指望自动改写用户目录。Windows 系统日志和已安装 WebView2 Runtime 仍由系统管理，不属于应用数据路径保证。 <!-- 显式覆盖与运行边界 -->

建议把生成的 aice-desktop.exe 复制到 D:\Aice 根目录后双击，或在当前终端设置 $env:AICE_HOME='D:\Aice' 再启动。首次向导会通过原生命令启动固定Java/Python服务；已有配置可点击启动或停止，底层仍复用根启动脚本的进程核验。安装版 exe 如位于其他目录，应通过设置 AICE_HOME 的启动命令明确选择数据根。 <!-- 独立exe运行方式 -->

迁移旧数据前关闭全部 Aice 窗口和后端，将原 exe 旁 desktop-data 的内容复制到新根目录的 runtime/desktop，保留 EBWebView 层级；原 temp 不必复制，新的桌面临时目录会重建。先确认新版本能够启动和阅读数据，再自行处理旧目录；程序不会自动删除或移动旧 desktop-data、业务库、正文或 C 盘目录。 <!-- 旧桌面数据手动迁移 -->

## 本次验证

使用 `D:\Node\node.exe --test --test-isolation=none tests/helpers.test.js`，八项测试全部通过，包含真实引用定位、恶意 HTML 原文、真实任务嵌套统计、真实审阅正文字段、逐行差异兼容与终态审批限制。入口、辅助模块及测试脚本的 `--check` 均通过。完整集成已执行锁定依赖安装、Rust release 编译和 NSIS x64 打包；原生可见窗口标题“艾斯 · 知识工作台”已确认并正常关闭。真实 Edge 加载同一生产页面后完成登录、原文读取、批准一次且仅一条 Git 提交、重建完成与真实 RRF 检索，页面错误为 0。本轮未新增文件，JSON 配置未变，其逐行说明仍对应现有物理行。
