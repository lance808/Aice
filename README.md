# Aice

**本地优先的个人 AI 知识工作台。** Aice 以 Markdown 记忆树作为唯一事实来源，用 Git 管理知识版本，通过全文与语义混合检索为大模型提供可溯源上下文，并让外部 AI 工具在人工审批下写入知识。正文、索引与运行数据均保存在本机，适用于个人知识管理、经验沉淀与 AI 工具接入。

> 项目处于活跃开发阶段，接口、配置与数据结构可能随版本演进。

## 核心特性

- **本地优先，Markdown + Git 为真相源**：知识正文是普通 Markdown 文件，保存在独立的 Git 记忆树中；检索索引与向量缓存均为可重建的派生数据。
- **可溯源问答**：支持 SQLite FTS5 全文检索、FastEmbed + Chroma 语义检索与 RRF 融合检索；回答仅依据检索到的本地知识并附带引用，需配置 OpenAI 兼容接口的上游模型。
- **受控写入与审批**：来自外部 AI 或内置问答的变更先进入暂存区，不会直接改写正文；人工批准后由网关串行写入文件并提交 Git。支持写入与删除、基线冲突检测、删除后同步目录索引、失败补偿与已生效提交恢复。
- **空间与权限隔离**：知识按逻辑空间管理，空间映射到目录白名单；API Key 可按空间与操作能力授权，并支持限流、即时吊销和 JWT 管理会话。
- **MCP 工具服务**：网关通过 `/mcp` 提供 8 个内置 MCP 工具，外部 AI 客户端可读取身份、目录、文档与规则文本，或提交经审批的写入、删除请求。
- **可编辑的 `aice_boot` 规则**：桌面“工具”页展示应用提供的内置工具，可编辑模型调用 `aice_boot` 时获得的规则文本；保存带长度校验与审计日志，外部 Key 仅可读取。
- **桌面工作台**：基于 Tauri 2 与原生 HTML/CSS/JavaScript，包含问答、文档、审批、接入、工具、日志、模型与设置等模块；支持系统托盘常驻、开机自启和 Windows 便携运行。
- **审计与版本追溯**：记录变更日志、工具调用、检索与问答日志；支持日志筛选与导出、Git 版本历史与补偿提交、运维任务状态查询。
- **两种部署方式**：Windows 一键本地启动脚本，以及 Docker Compose 编排。

## 系统架构

```mermaid
flowchart LR
    user["用户"] --> desktop["Aice 桌面工作台<br/>Tauri 2 + 原生 Web"]
    ext["外部 AI / MCP 客户端"] -->|X-API-Key| gateway["Java 网关<br/>Spring Boot · 默认 1008"]
    desktop -->|"JWT / SSE"| gateway
    gateway -->|内部令牌| capability["Python 能力层<br/>FastAPI · 内部 8000"]
    gateway --> bizdb[("SQLite 业务库")]
    gateway -->|审批后提交| vault[("memory-vault<br/>Markdown + Git")]
    capability -->|只读| vault
    capability --> index[("FTS5 · Chroma · 嵌入缓存")]
    capability -.->|Chat Completions| llm["兼容 OpenAI 的上游模型"]
```

Java 网关是所有访问的统一入口，负责认证与权限、审批、Git 提交、审计以及 MCP 服务；Python 能力层负责文档解析、索引、检索与生成，不写入正文；桌面端只连接本机网关。

## 仓库结构

```text
.
├── capability/        Python 内部能力层（FastAPI）
│   └── aice/          解析、切分、检索、索引与问答
├── gateway/           Java 网关（Spring Boot 3.5 / JDK 21）
│   └── src/           鉴权、审批提交、MCP、审计与空间管理
├── desktop/           Tauri 2 桌面工作台
│   ├── src/           原生 HTML / CSS / JavaScript
│   ├── src-tauri/     桌面壳与打包配置
│   └── CONFIG.md      桌面配置、安全边界与运行说明
├── scripts/           评测、压测与桌面辅助脚本
├── docker-compose.yml
├── start.ps1          Windows 本地启动与停止脚本
├── .env.example       环境变量模板
└── README.md
```

`memory-vault/`、`runtime/`、`.venv/`、`gateway/target/`、`desktop/node_modules/`、`desktop/src-tauri/target/` 与 `Aice.exe` 均为本机生成的数据、依赖或构建产物，不随仓库发布。

## 快速开始

### 环境要求

| 组件 | 要求 |
| --- | --- |
| 操作系统 | Windows 10/11（本地脚本与桌面端） |
| Java | JDK 21 或更高，Maven 3.9 或更高 |
| Python | 3.11（`start.ps1` 会创建 `.venv` 并安装 `capability/requirements.txt`） |
| Git | 用于记忆树版本管理与受控提交 |
| Node.js | 仅开发或构建桌面端时需要 |
| Rust 工具链 | 仅构建桌面端时需要：MSVC、Windows SDK、WebView2 Runtime、NSIS |
| Docker | 仅容器方式需要：Docker Engine 与 Compose v2 |

### 1. 配置环境变量

```powershell
Copy-Item .env.example .env
python -c "import secrets; print(secrets.token_urlsafe(48))"
```

在 `.env` 中填写以下必填项；两个随机密钥请分别生成，不要复用：

- `AICE_JWT_SECRET`：JWT 签名密钥，至少 32 字节，后续启动需保持一致。
- `AICE_INTERNAL_TOKEN`：网关与能力层共用的内部令牌。
- `AICE_ADMIN_PASSWORD`：首次初始化管理员账号的密码，至少 12 个字符。

`start.ps1` 按字面读取 `.env`，值中请勿包含 `$`。`.env` 与 `.env.ai` 含敏感凭证，已被 `.gitignore` 忽略，请勿提交或分享。

### 2. 准备记忆树

`memory-vault/` 是独立于本仓库的 Git 仓库，需要自行准备；`start.ps1` 不会自动初始化或提交正文。默认配置将 `personal` 空间映射到 `主空间` 目录，可执行：

```powershell
New-Item -ItemType Directory -Force memory-vault\主空间 | Out-Null
git -C memory-vault init
Set-Content -Path memory-vault\.gitignore -Value @('pending/', 'conflicts/', '.index/') -Encoding ascii
git -C memory-vault add .gitignore
git -C memory-vault commit -m "chore: initialize memory vault"
```

请确保 Git 已配置 `user.name` 与 `user.email`，并在准备完成后保持记忆树工作区干净。使用已有的记忆树时，将其放在 `memory-vault/` 即可，并确认同样忽略 `pending/`、`conflicts/` 与 `.index/`。

### 3. 启动本地服务

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\start.ps1
```

首次运行会创建 `.venv`、安装能力层依赖并用 Maven 打包网关，然后启动两个服务：

- 网关：`http://127.0.0.1:1008`，监听端口由 `AICE_GATEWAY_PORT` 控制。
- 内部能力层：`127.0.0.1:8000`，仅供网关联调，不对外提供服务。

验证与停止：

```powershell
Invoke-RestMethod http://127.0.0.1:1008/v1/health
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\start.ps1 -Stop
```

常用参数：`-InstallDependencies` 重新对齐 Python 依赖版本，`-SkipBuild` 跳过 Maven 打包并复用现有网关 jar，`-EnvFile`、`-VaultPath`、`-RuntimePath` 分别指定配置文件、记忆树与运行数据目录。

### 4. 启动桌面工作台

```powershell
Set-Location desktop
npm ci
npm run dev
```

桌面端连接已启动的本机网关。生产构建使用 `npm run build`，生成 Windows 程序和安装包；便携程序在缺少配置与用户时会显示首次配置向导，详细行为与数据位置见 [桌面工作台配置](desktop/CONFIG.md)。

### 5. 使用 Docker Compose

```powershell
docker compose up --build -d
docker compose ps
```

Compose 会自动读取根目录的 `.env`，网关仅发布到 `127.0.0.1:8080`，能力层只在容器网络内暴露 8000 端口。桌面端登录时请将网关地址设为 `http://127.0.0.1:8080`。`memory-vault/`、`runtime/gateway/` 与 `runtime/index/` 以目录挂载持久化，模型权重使用独立的 `model-cache` 命名卷；如需复用离线模型，可设置 `AICE_DOCKER_MODEL_ROOT` 与 `AICE_DOCKER_EMBED_MODEL_PATH`。停止服务使用 `docker compose down`，挂载数据与命名卷会保留。

## 使用流程

1. **登录**：启动本地服务与桌面工作台，使用 `.env` 中配置的管理员账号和密码登录。
2. **管理知识**：在“文档”中浏览目录、阅读 Markdown 原文并管理文档；人工导入与编辑由网关写入 Git 并排队同步索引。
3. **审批变更**：外部 AI 与内置问答提交的写入、删除请求进入“审批”页；查看前后差异后批准或拒绝，批准才会修改正文。
4. **问答**：在“问答”中选择知识空间与检索模式提问；回答以流式事件返回，并附带文档、标题路径与行号引用。未配置上游模型时会明确提示不可用。
5. **接入外部 AI**：在“接入”中创建访问密钥并配置空间与操作权限，让支持 MCP 的客户端连接网关 `/mcp`。
6. **配置工具与规则**：在“工具”查看内置 MCP 工具，编辑并保存 `aice_boot` 规则文本。
7. **审计与配置**：在“日志”查看、筛选与导出变更日志；“模型”与“设置”用于管理上游模型、人设及工作台偏好。

## MCP 工具

MCP 服务端点为 `POST /mcp`（本机默认 `http://127.0.0.1:1008/mcp`，Docker Compose 为 `http://127.0.0.1:8080/mcp`）。协议版本为 `2024-11-05`，使用 JSON-RPC 2.0，支持 `initialize`、`ping`、`tools/list`、`tools/call` 与通知消息。外部客户端通过 `X-API-Key` 请求头认证，管理接口则使用登录后的 JWT。

| 工具 | 能力 | 说明 |
| --- | --- | --- |
| `aice_whoami` | 只读 | 返回认证类型、绑定空间、默认空间与可访问空间列表。 |
| `aice_search` | 只读 | 在指定空间检索记忆切片，支持 `fts`、`vector` 与 `rrf` 模式。 |
| `aice_list_tree` | 只读 | 按目录、深度分页枚举授权空间内的 Markdown 文档，不返回正文。 |
| `aice_document_hash` | 只读 | 返回文档当前 SHA-256，用作更新时的 `baseHash`。 |
| `aice_get_document` | 只读 | 读取指定空间内的整篇 Markdown（最多 2 MiB）及摘要。 |
| `aice_ingest` | 写入 / 删除 | 向暂存区提交候选写入或删除请求，等待人工审批。 |
| `aice_ingest_status` | 只读 | 查询自己提交的审批状态，不返回正文。 |
| `aice_boot` | 只读 | 返回 `aice_boot` 规则正文、SHA-256 摘要与更新时间。 |

`aice_ingest` 的 `operation` 支持 `WRITE`、`DELETE` 与 `CONFIG`；无论哪种操作，最终写入都由人在桌面端批准。`aice_boot` 规则可在桌面“工具”页修改，外部 API Key 无权编辑。

## 配置

完整变量及说明见 [.env.example](.env.example)，常用项如下：

| 变量 | 必填 | 说明 |
| --- | --- | --- |
| `AICE_HOME` | 否 | 应用数据根；留空为启动脚本或程序所在根，设置时必须为绝对路径。 |
| `AICE_JWT_SECRET` | 是 | JWT 签名密钥，至少 32 字节；替换会使已签发会话失效。 |
| `AICE_INTERNAL_TOKEN` | 是 | 网关与能力层共享的内部令牌，两端必须一致。 |
| `AICE_ADMIN_USERNAME` | 否 | 首次初始化的管理员用户名，默认 `admin`。 |
| `AICE_ADMIN_PASSWORD` | 是（首次） | 初始管理员密码，至少 12 个字符；已有用户不会因修改此项被重置。 |
| `AICE_GATEWAY_PORT` | 否 | 网关监听端口，默认 `1008`，不能占用内部端口 `8000`。 |
| `AICE_SPACES` | 是 | 空间编码到目录的 JSON 映射，模板为 `{"personal":"主空间"}`；本地启动脚本要求仅配置 `personal` 到非空目录。 |
| `AICE_EMBED_MODEL_PATH` | 否 | 本地嵌入模型目录（相对应用数据根或数据根内的绝对路径）；留空时按需下载。 |
| `AICE_LLM_BASE_URL` | 否 | OpenAI 兼容接口的模型服务地址。 |
| `AICE_LLM_API_KEY` | 否 | 上游模型服务密钥。 |
| `AICE_LLM_MODEL` | 否 | 生成模型名称。 |
| `AICE_DOCKER_MODEL_ROOT` | 否 | 仅 Compose：离线模型的宿主机目录，默认 `./models`。 |
| `AICE_DOCKER_EMBED_MODEL_PATH` | 否 | 仅 Compose：离线模型在容器内的目录，例如 `/models/paraphrase-multilingual-MiniLM-L12-v2`。 |

本地启动脚本会将业务库、索引、模型缓存、日志与临时文件集中到 `runtime/`，并让两个服务仅监听 `127.0.0.1`。

## 数据与安全

### 数据布局

| 路径 | 内容 | 备份与重建 |
| --- | --- | --- |
| `memory-vault/` | Markdown 正文，独立 Git 仓库 | 必须单独备份 |
| `runtime/gateway/app.db` | SQLite 业务库：用户、审批、审计、工具与规则配置等 | 必须备份，无法由正文重建 |
| `runtime/index/` | FTS5、Chroma 向量索引与嵌入缓存 | 可从正文重建 |
| `runtime/model-cache/` | FastEmbed 与 Hugging Face 模型缓存 | 可重新下载 |
| `runtime/desktop/`、`runtime/logs/`、`runtime/tmp/` | 桌面数据、运行日志与临时文件 | 按需保留 |

### 安全边界

- **本机优先**：本地模式下网关与能力层仅监听回环地址；Docker Compose 只把网关发布到 `127.0.0.1`，能力层不发布宿主机端口。
- **写入隔离**：外部 AI 不能直接修改记忆树，只能通过 `pending/` 暂存区提交候选变更；审批、拒绝与规则编辑等管理操作只接受 JWT。
- **凭证保护**：API Key 明文只在创建时返回一次，库内保存摘要并支持即时吊销；工具管理与 `aice_boot` 规则编辑拒绝 API Key 访问。
- **一致性保障**：审批提交串行执行，写入前校验基线摘要；仓库被其他提交者占用时返回可重试的冲突状态，失败时按内容补偿或在无法确认结果时保留现场待人工恢复。

### 不要提交或分享的内容

- `.env`、`.env.ai`，以及任何真实密钥、令牌、管理员密码。
- `memory-vault/` 正文与 `runtime/` 下的数据库、索引、日志、模型缓存和桌面数据。
- `.venv/`、`node_modules/`、`target/`、`Aice.exe`、`*.bak` 等依赖、构建产物与备份。
- 含个人信息的截图、导出日志或数据库备份。

仓库的 [.gitignore](.gitignore) 已覆盖上述路径。提交前请检查 `git status`，不要使用 `git add -f` 强行加入被忽略的数据。

## 测试

```powershell
# Java 网关
Set-Location gateway
mvn test

# Python 能力层
Set-Location ..\capability
..\.venv\Scripts\python.exe -m pytest tests

# 桌面端 JavaScript
Set-Location ..\desktop
npm test
```

网关测试在 `target/` 下使用隔离数据库与临时记忆树，不访问个人业务库或真实记忆树。Python 测试需要 `pytest`，如环境中尚未安装，请先在项目 `.venv` 中安装。

## 参与贡献

欢迎通过 Issue 报告问题，或通过 Pull Request 提交改进。提交前建议：

1. 基于最新的 `main` 创建分支，保持改动聚焦，并为行为变化补充测试。
2. 运行受影响模块的测试，确认构建与既有行为未被破坏。
3. 检查 `git diff` 与 `git status`，确保不包含凭证、运行数据、记忆正文或构建产物。

## 许可

本仓库当前未附带开源许可证，也未声明许可条款。如需商用、分发或基于本项目发布衍生作品，请先联系维护者确认授权。
