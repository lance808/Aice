# Aice — 本地优先个人 AI 记忆库 <!-- 项目名 + 定位 -->

Markdown 是唯一真相源，Git 管版本；Java 网关统一鉴权与审计，Python 负责切片、检索与生成。 <!-- 核心设计：真理在文件，索引可重建 -->

## 目录结构 <!-- 一级目录总览 -->

```text
d:\Aice\
├── memory-vault\      # Markdown 记忆树，独立 Git 仓库（Day 1-3 成果）
├── gateway\           # Java Spring Boot 网关（Day 4-5 成果）
├── docs\              # 计划、周复盘、文件说明
└── .gitignore         # 根仓库忽略规则
```

## 第 1 周已交付 <!-- 对照 docs/计划 的 Day 1-6 -->

- Day 1：Git 环境确认、根 `.gitignore`、`memory-vault` 空仓、本 README。 <!-- 环境与骨架 -->
- Day 2：`AGENTS.md` 导航契约、两层 `_index.md`、`pending/` 暂存区占位。 <!-- 记忆树骨架 -->
- Day 3：3 篇带日期的真实记忆，并把摘要回填到两层 index。 <!-- 首批内容 -->
- Day 4：Spring Boot 最小可运行工程 + `/v1/health`。 <!-- 后端启动 -->
- Day 5：统一响应 `ApiResponse`、业务异常 `BizException`、全局异常处理。 <!-- 统一契约 -->
- Day 6：`docs/weekly/w1.md` 周复盘。 <!-- 收尾 -->

## 第 2 周已交付 <!-- 对照计划 Day 7–12 -->

- Day 7：SQLite 单文件业务库，六张基础表与两个版本审计表，全部带创建和更新时间。 <!-- 业务持久化 -->
- Day 8–9：首次启动预置用户、BCrypt 密码哈希、JWT 登录和当前用户查询；健康检查与登录免认证。 <!-- 会话与鉴权 -->
- Day 10–11：人设增删改查、乐观锁版本号、旧版本快照和同事务审计；软删除后仍可追溯历史。 <!-- 人设与一致性 -->
- Day 12：[可复现请求集](docs/api/gateway.http)、[第 2 周验收记录](docs/weekly/w2.md)和真实 SQLite 集成测试。 <!-- 本周验收入口 -->

## 第 3 周已交付 <!-- 对照计划 Day 13–18 -->

- API Key 生成、元数据列表与即时吊销，明文仅创建时返回，库内保存 SHA256。 <!-- 凭证生命周期 -->
- read/write 权限与空间目录白名单，每个 Key 独立令牌桶、429 与 Retry-After。 <!-- 授权与限流 -->
- 异步查询和写入统计审计、时间区间过滤、两个模型的能力配置面。 <!-- 审计与模型 -->
- 完整[接口说明](docs/api/gateway.md)与[第 3 周记录](docs/weekly/w3.md)。默认空间编号为 personal，对应记忆树的主空间目录。 <!-- 使用入口 -->

## 第 4 周已交付 <!-- 对照计划 Day 19–24 -->

- Python 内部服务支持令牌保护的解析、关键词查询和原子重建，所有空间受目录白名单约束。 <!-- 内部能力层 -->
- Markdown frontmatter、h1/h2 标题路径、源行号、重叠窗口与完整代码块，SQLite FTS5 trigram 支持中文检索。 <!-- 解析与中文检索 -->
- 启动与重建命令见[第 4 周记录](docs/weekly/w4.md)，合成语料效果见[FTS 基线](docs/evaluation/fts-baseline.md)。 <!-- 本周入口 -->

## 第 5 周已交付 <!-- 对照计划 Day 25–30 -->

- 真实 FastEmbed 多语言 ONNX 嵌入、384 维归一化向量、按模型和文本指纹缓存；持久 Chroma 保存带源定位的空间隔离向量。 <!-- 向量能力 -->
- FTS、Vector、RRF 三种检索模式，Java 统一鉴权审计和透传，错误与超时保持明确状态。 <!-- 外部检索 -->
- 模型配置、增量同步和验收方式见[第 5 周记录](docs/weekly/w5.md)，三路实际指标见[比较报告](docs/evaluation/retrieval-comparison.md)。 <!-- 本周入口 -->

## 第 6 周已交付 <!-- 对照计划 Day 31–36 -->

- RAG 提示词与真实上游 SSE；空检索直接拒答，引用终验失败撤销暂态回答。 <!-- 有证据的问答 -->
- 网关流式透传、取消释放、完整回合会话租约与 CAS、最近六轮及有界旧历史摘录。 <!-- 会话与资源管理 -->
- 生成环境配置见[第 6 周记录](docs/weekly/w6.md)，十问协议回归与人工质量边界见[问答矩阵](scripts/eval_chat.md)。 <!-- 本周使用入口 -->

## 第 7 周已交付 <!-- 对照计划 Day 37–42 -->

- 外部写入先暂存，JWT 人工批准或拒绝；串行 Git 单目标提交、基线冲突不覆盖、失败补偿与已生效提交恢复。 <!-- 写入一致性 -->
- 按源文件摘要只重切变化文档，提交成功后持久排队同步 FTS 和向量，失败任务保留可查询状态。 <!-- 增量索引 -->
- 详细恢复边界与隔离压测步骤见[第 7 周记录](docs/weekly/w7.md)。 <!-- 本周入口 -->

## 第 8 周已交付 <!-- 对照计划 Day 43–48 -->

- 原生 HTML/CSS/JavaScript 的 Tauri 工作台：登录、知识目录与原文、流式问答、逐行差异审阅和索引运维三页。 <!-- 桌面薄壳 -->
- JWT 管理接口提供白名单内正文和目录、持久任务进度；精确桌面来源 CORS、路径与大小限制、界面内容纯文本展示。 <!-- 管理边界 -->
- Windows 一键启动和核验停止、Compose 健康依赖与独立数据挂载、两个镜像定义；详细配置见[部署指南](docs/deployment.md)。 <!-- 可运行交付 -->
- 演示链路、三条事实项目描述与限制见[演示说明](docs/demo.md)，实际验收记录见[第 8 周记录](docs/weekly/w8.md)。 <!-- 最终交付入口 -->

## 内置问答的权限 <!-- 设置 → 问答：会话有效期、权限与 AI 提示词 -->

- 设置页新增「问答」分组：会话有效期（JWT 过期时间，与「安全」共用同一设置）、权限（只读 / 可提交变更）、AI 提示词；详见[内置问答说明](docs/builtin-chat.md)。
- 放开「可提交变更」后，内置问答只会把候选正文写入 `pending/`，仍由人在「审批」页批准；它不能直接改正文、不能提交删除、不能批准自己的提交。
- 提交使用受控代码块，网关解析并剥离后按既有暂存、审计、Git 与索引流程处理。

## 运行时便携化 <!-- 应用数据统一保存在自己的根目录 -->

根目录已生成便携程序 Aice.exe，可直接双击；首次无配置时按向导填写管理员和确认密码、选择默认1008端口，点击保存并启动即可等待本地后端就绪；已有配置时可在窗口启动和停止服务。桌面默认将 WebView2 数据写到应用根的 runtime/desktop，临时文件写 runtime/tmp/desktop，启动错误写 runtime/logs；独立 exe 以自身目录为根，项目 target 构建产物自动识别项目根，也可设置绝对 AICE_HOME。不会再向 C 盘用户目录或系统 TEMP 降级；根不可写时明确记录失败。 <!-- 桌面便携布局 -->

后端启动脚本使用同一 AICE_HOME，默认正文 memory-vault、业务库 runtime/gateway、索引 runtime/index、模型缓存 runtime/model-cache 和临时 runtime/tmp；Java 运行显式指定自身临时目录。旧 desktop-data 需要关闭程序后按[桌面指南](desktop/CONFIG.md)复制，程序不自动迁移或清理。Windows 系统与 WebView2 Runtime、Maven/npm/Cargo 构建缓存不在本轮迁移范围。 <!-- 后端与迁移范围 -->

## 托盘常驻与开机自启 <!-- 关闭窗口保持服务，真正退出前回收服务 -->

- 点击主窗口关闭按钮只把窗口隐藏到系统托盘，桌面程序和本地服务继续运行；最小化按钮仍最小化到任务栏。左键单击托盘图标或选择托盘菜单「显示主窗口」可恢复窗口（最小化后也会还原并聚焦）。
- 右键托盘图标打开菜单：「显示主窗口」、随服务状态切换的「启动服务 / 停止服务」、「重启本地服务」、「开机自启」勾选项和「退出 Aice（停止服务）」。操作进行中会临时禁用相关菜单项，托盘悬停提示同步显示运行中、已停止或操作中状态。
- 只有「退出 Aice（停止服务）」才真正退出。它会等待正在进行的启停操作结束，再调用启动脚本核验进程归属并停止全部已登记的本地服务（网关与内部能力层），停服成功后才退出；停服失败会弹窗提示并继续留在托盘，不遗留无人管理的后台服务。
- 「开机自启」默认关闭，开启后仅写当前用户注册表 `HKCU\Software\Microsoft\Windows\CurrentVersion\Run` 的 `Aice` 值，指向当前 `Aice.exe`。托盘菜单与「设置 → 通用 → 开机自启」双向同步并显示真实注册表状态。

## 一键运行完整应用 <!-- 首次下载所需时间取决于工具与网络 -->

运行已打包桌面服务需 JDK 21 或更高、项目内 Python 3.11 虚拟环境和 Git；从源码打包另需 Maven 3.9；桌面构建另需 Node、Rust MSVC、Windows SDK、WebView2。先保留已有独立记忆树 Git 仓库，确保工作树干净且忽略 pending/、conflicts/ 和 .index/；脚本不会替你初始化或提交记忆树。 <!-- 工具与正文前提 -->

```powershell
.\Aice.exe # 首次在图形界面创建账号、确认密码并选择1008端口，保存并启动后输入密码登录
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\start.ps1 -DesktopMode -SkipBuild # 已完成图形初始化时也可手动启动已打包后端
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\start.ps1 -Stop # 核实进程身份后停止两服务，保留全部数据
```

启动成功后，地址自动为 `http://127.0.0.1:1008`，登录页只选择数字端口；停止服务后可保存其他空闲端口再启动，原账号不变。首次配置与恢复边界见[图形向导指南](docs/first-run.md)。完整本地模型可通过 AICE_EMBED_MODEL_PATH 指定，未提供时首次向量功能尝试联网下载；实际生成问答还需要 AICE_LLM_BASE_URL 与真实模型配置，未配置时明确提示不可用。 <!-- 首次功能条件 -->

```powershell
cd desktop # 进入桌面构建目录
npm ci # 使用依赖锁安装Tauri命令行工具
npm test # 验证流解析、引用、差异和协议边界
npm run dev # 打开开发窗口并连接已启动的本机网关
npm run build # 构建发布程序与Windows安装包
```

Docker 机器可在根仓库执行 `docker compose up --build -d`，网关仅发布回环 8080，Python 仅内部可见；当前本机无 Docker Engine，配置检查通过不等于容器实跑。依赖、模型和构建工具预先准备后可按上述步骤启动，干净机器的首次网络安装时间不作固定承诺。 <!-- 容器与时间边界 -->

## 单独启动网关 <!-- 保留早期学习与接口调试方式 -->

```powershell
cd d:\Aice\gateway                   # 进入网关模块目录
$env:AICE_ADMIN_USERNAME = 'admin'   # 首次创建用户的账号名，默认 admin
$env:AICE_ADMIN_PASSWORD = 'WeekTwo-local-demo-password' # 本地请求集示例密码，实际使用请替换
$env:AICE_JWT_SECRET = python -c "import secrets; print(secrets.token_urlsafe(48))" # 生成至少 32 字节的签名密钥，并在后续启动复用同一个值
mvn spring-boot:run                  # 启动网关，首次自动建表并将预置密码哈希入库
```

```powershell
curl.exe http://localhost:8080/v1/health           # 期望输出 {"status":"ok"}
$login = Invoke-RestMethod -Method Post -Uri http://localhost:8080/v1/auth/login -ContentType 'application/json' -Body (@{username=$env:AICE_ADMIN_USERNAME;password=$env:AICE_ADMIN_PASSWORD} | ConvertTo-Json) # 登录取得 JWT
$headers = @{Authorization="Bearer $($login.data.token)"} # 后续接口通过认证头携带会话
Invoke-RestMethod http://localhost:8080/v1/auth/me -Headers $headers # 读取当前用户，不包含密码哈希
curl.exe -H "Authorization: Bearer $($login.data.token)" http://localhost:8080/v1/demo/biz-error # 期望 HTTP 400 + code=40001
curl.exe -H "Authorization: Bearer $($login.data.token)" http://localhost:8080/v1/demo/system-error # 期望 HTTP 500 + code=50000
```

默认在网关工作目录生成 SQLite 业务数据库，可用 `AICE_DB_PATH` 指定绝对路径；JWT 默认有效一小时，可用 `AICE_JWT_TTL_SECONDS` 调整。首次创建用户后，后续启动可以省略初始密码；环境变量改密码不会重置已有用户。签名密钥需要妥善保存并持续复用，替换它会使已签发会话失效。 <!-- 运行约定 -->

在 VS Code 安装 REST Client，打开[请求集](docs/api/gateway.http)，将密码变量设成首次启动时使用的值，从上到下运行即可验证全部接口。JSON 语法不允许行尾注释，请求体的解释写在请求块前的注释中。 <!-- 手工验收 -->

```powershell
mvn test                            # 在 gateway 目录执行；测试独占 target 下的新数据库，不改动个人业务库
mvn package                         # 执行验收并生成可执行 jar
java -jar target/gateway-0.0.1-SNAPSHOT.jar # 复用以上环境变量启动打包产物
```

## 数据约束 <!-- 区分可重建索引与需要备份的业务记录 -->

- 检索派生索引（后续 FTS / Chroma）可以从 Markdown 重建；第 2 周 SQLite 业务库中的用户、人设与审计不能从正文重建，需要单独备份，禁止当作可删缓存。 <!-- 持久化边界 -->
- 外部 AI 工具不许直接改记忆树正文，必须先写 `pending/` 由人工确认。 <!-- 写入口收口 -->
