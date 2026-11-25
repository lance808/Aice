# 部署与本地运行

默认使用 Windows 本地模式，也可显式选择 Docker Compose。本地Java默认入口为 `http://127.0.0.1:1008`，可在原生登录面板选择并保存其他空闲端口；容器暂保留宿主8080。Python 本地只监听 `127.0.0.1:8000`，容器中仅通过项目网络访问，没有宿主机端口映射。

## 文件与数据边界

| 文件 | 用途 |
| --- | --- |
| [start.ps1](../start.ps1) | 配置解析、独立路径、依赖检查、打包、启动、探活及身份核验停止。 |
| [docker-compose.yml](../docker-compose.yml) | 根目录构建上下文、回环网关端口、健康依赖、持久数据与只读模型挂载。 |
| [网关 Dockerfile](../gateway/Dockerfile) | Maven/JDK 21 多阶段打包，运行时提供 Java、Git 与 curl。 |
| [能力层 Dockerfile](../capability/Dockerfile) | Python 3.11 固定依赖及内部 ASGI 入口。 |
| [环境模板](../.env.example) | 无真实凭证的配置示例。 |
| [构建忽略规则](../.dockerignore) | 排除正文、凭证、虚拟环境、模型、运行数据和宿主机构建产物。 |

Dockerfile 与忽略规则的中文注释放在指令前一行，以免破坏语法；其余配置和命令示例在非空代码行附中文注释。根[Git 忽略规则](../.gitignore)已排除 `runtime/`、`models/`、`.venv/` 和本地环境文件。自定义配置、运行目录和模型缓存也应放在忽略路径中；不要提交正文之外的索引、权重或凭证。

## 推荐：exe首次向导 <!-- 无需手工配置明文管理员密码 -->

直接打开根目录 Aice.exe。无配置且无用户时填写管理员、密码和确认密码，服务端口默认1008，点击保存并启动；程序生成内部密钥、仅存BCrypt哈希并启动两项服务。就绪后输入密码登录。日常启动、停止和改端口都在登录面板完成，关闭窗口不自动停服务；完整步骤见[首次向导说明](first-run.md)。 <!-- 图形入口 -->

原生命令仅管理当前完整项目的固定脚本与程序，不开放任意文件或命令执行。图形模式需要随项目已有的 .venv、已打包Jar、JDK和Git，不在每次启动重新编译；缺资源明确报错。已有用户不能通过向导覆盖或重置。 <!-- 资源与安全边界 -->

## 手工配置准备

需要 Windows PowerShell 5.1 或更新版本、完整 JDK 21 或更新版本、Maven 3.9、Python 3.11 和 Git。设置了 `JAVA_HOME` 时必须指向同时包含 `java.exe`、`javac.exe` 的完整 JDK；未设置时从 `javac` 路径推导。应用编译目标为 Java 21，本地可使用更高版本 JDK；容器固定使用 21。

```powershell
Copy-Item .env.example .env # 仅首次创建；已有配置时使用编辑器修改，避免覆盖。
$random = New-Object byte[] 32 # 分配三十二字节随机缓冲区，兼容 Windows PowerShell 五点一。
$generator = [Security.Cryptography.RandomNumberGenerator]::Create() # 使用系统密码学随机源。
try { $generator.GetBytes($random); -join ($random | ForEach-Object { $_.ToString('x2') }) } finally { $generator.Dispose() } # 每次生成一个随机十六进制值，分别准备三个凭证。
```

以下仅适用于仍选择手工首次初始化的方式；图形向导已经生成这些密钥且不保存明文管理员密码，无需再次复制模板。手工方式必须替换模板中的 `AICE_JWT_SECRET`、`AICE_INTERNAL_TOKEN`、`AICE_ADMIN_PASSWORD` 三个占位值。签名密钥至少 32 个 UTF-8 字节，初始密码至少 12 字符，三个值应独立随机生成；真实值不要贴到聊天、日志或公开文档。`AICE_ADMIN_USERNAME` 默认 `admin`，账号密码仅在首次创建用户时生效；修改配置不会重置已有密码。替换 JWT 密钥会使原登录令牌失效。

`AICE_SPACES` 使用模板中的单行 JSON `{"personal":"个人"}`，与 Java 当前固定白名单一致。新增空间须同步应用两端配置，本启动脚本仅接受该默认映射。

调用者进程环境优先于配置文件；命令行路径参数优先于环境。环境文件只接受 `AICE_` 系列键、`FASTEMBED_CACHE_PATH` 与 `HF_HOME` 的单行赋值，空行和注释可用，重复键会被拒绝。不执行脚本或变量插值，不接受美元符号；含 Windows 反斜杠的路径用单引号或不加引号，避免 Compose 双引号转义差异。单引号内原样保留 JSON 和特殊字符。启动结束会恢复调用者原环境，异步服务保留启动时环境副本。

## 默认本地运行

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\start.ps1 # 默认使用根目录环境文件、memory-vault 正文和 runtime 运行目录。
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\start.ps1 -InstallDependencies # 显式重新对齐固定 Python 依赖版本。
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\start.ps1 -Stop # 身份核验后停止默认运行目录记录的本地服务。
```

示例仅为本次独立 PowerShell 进程设置 `ExecutionPolicy Bypass`，适用于未签名脚本受本机执行策略阻止的情况，不修改全局策略；若现有策略已允许，可直接运行脚本。组织组策略仍应遵守，不能保证该开关覆盖组织限制。

本地启动会检查内部8000和配置的 AICE_GATEWAY_PORT（默认1008），检查正文目录含独立 Git 仓库标记，必要时创建项目虚拟环境并安装缺少的依赖，再执行 Maven 打包并异步启动两服务。脚本不安装系统工具、不构建或启动桌面、不初始化正文仓库。依赖下载和 Maven 编译可能需要联网；现有模块齐全时不会自动重新安装固定版本，损坏或版本不符时用依赖开关重新对齐。

代码项目根始终是启动脚本所在目录 `$PSScriptRoot`，用于定位代码、虚拟环境、网关产物和相对 `EnvFile`。本地应用数据根 `appHome` 优先取最终有效的 `AICE_HOME`，否则取代码根；`AICE_HOME` 必须是显式绝对路径，支持当前进程环境或环境文件配置。相对 `VaultPath`、`RuntimePath`、`AICE_VAULT_PATH` 与 `AICE_EMBED_MODEL_PATH` 都相对于 `appHome`。根环境 `AICE_HOME` 会传给后端子服务，桌面使用同一根配置。

需要隔离配置、正文与运行数据时明确指定路径；以下示例未设置 `AICE_HOME`，应用数据根与代码根相同：

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\start.ps1 -EnvFile 'runtime/test/test.env' -VaultPath 'runtime/test/vault' -RuntimePath 'runtime/test/services' # 使用已准备好的独立正文 Git 仓库和配置文件。
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\start.ps1 -Stop -RuntimePath 'runtime/test/services' # 停止必须复用同一运行目录，无需配置文件和凭证。
```

参数 `EnvFile` 默认 `.env`，相对路径保持相对于代码根。`VaultPath` 默认取最终有效的 `AICE_VAULT_PATH`，未配置时为 `appHome/memory-vault`；`RuntimePath` 默认为 `appHome/runtime`。本地启动强制正文与运行目录在应用数据根内，并拒绝运行目录等于正文或位于正文内部；路径约束本身不要求数据目录已存在，实际启动仍要求正文已有独立 Git 标记。已有祖先或运行子路径含链接、重解析点时保守拒绝，避免数据写到根外。旧配置中的根外正文、运行、模型、业务库、索引与缓存路径明确报错；不会自动迁移、删除数据或操作 C 盘目录。根内的业务库、索引、模型缓存旧环境值通过检查后，仍由脚本统一设置到所选运行目录。`AICE_CAPABILITY_URL` 和 Java 监听地址也固定为本地回环地址。

`-Stop` 不加载环境文件，不需要凭证，也不创建或迁移目录。若自定义 `AICE_HOME` 只写在环境文件，停止时必须把同一绝对根设置到当前进程环境，或传入显式绝对 `-RuntimePath` 定位状态；后者仅作为停止旧进程的定位例外，不放宽本地启动的数据根约束。相对停止路径仍相对于当前进程配置的应用数据根。

```powershell
$env:AICE_HOME = 'D:\Aice' # 为本次进程及其后续桌面子进程选择显式绝对应用数据根。
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\start.ps1 -Stop # 使用当前环境定位应用根下的默认运行记录。
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\start.ps1 -Stop -RuntimePath 'D:\Aice\runtime' # 不读环境文件，直接定位已核验服务的绝对运行目录。
```

在本地依赖创建、安装、打包和子进程版本探测之前，脚本先创建运行目录的 `tmp`、`tmp/java` 与 `python-cache`，再设置子进程 `TEMP`、`TMP`、`TMPDIR` 到共享 `runtime/tmp`；`PYTHONPYCACHEPREFIX` 指向 `runtime/python-cache`，避免基础解释器安装目录写入字节码，`PYTHONNOUSERSITE=1` 禁用用户级包。`HF_HOME` 与 `FASTEMBED_CACHE_PATH` 同样提前设到 `runtime/model-cache` 下。Java 运行另传 `-Djava.io.tmpdir=<runtime/tmp/java>`、`-Dorg.sqlite.tmpdir=<runtime/tmp/java>`，完整属性参数带引号以兼容含空格路径，并使用 `-XX:-UsePerfData` 减少性能数据临时写入。以上均只改当前进程环境，脚本退出恢复调用者原值，已启动的子服务保留环境副本。

每个服务探活最多 60 秒，不包含依赖安装、编译和首次模型推理时间。`/health` 与 `/v1/health` 只表示 HTTP 就绪，不验证模型、索引或上游生成服务。日志位于选定运行目录的 `logs` 子目录，分别记录两服务标准输出与错误。

状态文件 `run.json` 仅在两服务健康且身份核验通过后写入，包含 PID、创建时间、系统报告的真实可执行路径、完整启动命令、固定项目标记以及虚拟环境启动器的实际解释器子记录。Windows 虚拟环境入口与基础解释器路径可能不同，允许路径根据虚拟环境配置读取，不假定系统可执行路径总是虚拟环境入口。

停止前先核验整组记录，核对时间、路径与完整命令，再逐个停止已核验的进程及解释器后代，不按端口杀进程、不盲目强杀整个进程树。PID 已复用、路径或命令不匹配、无法查询系统身份、旧状态缺少字段时会拒绝并保留记录。核验失败时应人工确认真实进程归属，不直接按旧 PID 强杀。启动失败只回收本次创建并核实的进程；现有状态文件会阻止重复启动，应先停止上次实例。

环境文件、状态文件和日志采用当前用户目录权限，不自动放宽 ACL。如果系统无法读取进程命令或目录访问被拒绝，应核查当前账号和实际路径权限；不要使用面向 Everyone 的全权限或递归改写正文仓库权限来绕过错误。

## 模型与生成服务

[现有本地模型目录](../.venv/models/paraphrase-multilingual-MiniLM-L12-v2)已经下载，含 `config.json`、`tokenizer.json`、`tokenizer_config.json`、`special_tokens_map.json` 和 `model_optimized.onnx` 五个文件；ONNX 权重为 235052644 字节。该真实模型的向量路径已经完成实际验证，健康检查仍不代表模型推理已执行。复用该目录可设置：

```dotenv
AICE_EMBED_MODEL_PATH=.venv/models/paraphrase-multilingual-MiniLM-L12-v2 # 本地启动相对于应用数据根解析，并检查目录存在且在根内。
```

离线模型路径相对 `appHome` 解析，绝对路径也必须在 `appHome` 内；当前根为 `D:\Aice` 时，现有 `.venv/models` 模型满足约束。如果应用数据根改到其他目录，需要先关闭服务并人工复制完整模型到新根内再改配置，脚本不会自动搬动真实数据。

模型默认沿用应用的 `sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2`；应用只在默认模型不被安装版支持时允许真实模型回退。完整离线目录应匹配实际模型名及 ONNX/tokenizer 配置，不可只复制权重。显式设置模型目录会启用 `local_files_only`，文件不完整时实际推理会报错；启动脚本仅检查目录存在。

未指定离线模型目录时首次实际向量计算可能下载权重。本地缓存位于所选运行目录的 `model-cache`，容器缓存位于独立命名卷 `/model-cache`；正文目录不存放模型或派生缓存。更换模型或本地路径会改变缓存身份，应通过已鉴权维护接口重建派生索引，不与旧向量混用。

生成服务可选设置 `AICE_LLM_BASE_URL`、`AICE_LLM_MODEL` 和按上游要求填写的 `AICE_LLM_API_KEY`。上游地址必须从实际服务所在环境可达；容器中的 `127.0.0.1` 指容器自身，Docker Desktop 访问宿主机通常使用 `host.docker.internal`。未配置上游时检索仍可运行，生成会明确报告不可用。

### 运行时便携化实际验证 <!-- 本次不改变真实用户数据 -->

四项 Rust 路径测试通过，覆盖独立 exe、开发构建产物、显式根与外部目录拒绝、不可用路径不回退。新版 release 编译成功；指定 AICE_HOME 和未设置环境直接运行根目录 Aice.exe 均打开原生窗口，EBWebView 与桌面临时目录实际位于应用根内，改变工作目录不影响结果。 <!-- 桌面路径与窗口实证 -->

隔离后端使用项目内测试记忆树和新运行目录，启动打包与健康检查通过；真实增量索引返回 200，四篇测试文档生成五块，FTS、Chroma、嵌入缓存及业务库均在根内。进程记录中的 Java 命令包含显式 java.io.tmpdir 和 org.sqlite.tmpdir；安全停止通过，未改真实正文或迁移旧数据。PowerShell 5.1 解析及二十八项隔离静态断言通过，覆盖含空格根目录、边界、停止定位和环境恢复。 <!-- 后端便携路径验收 -->

## Docker Compose

需要 Docker Engine 和 Compose 插件，Windows 使用 Linux 容器。构建上下文均为仓库根目录：网关引用真实存在的模块 POM 和 `gateway/src`，能力层引用固定依赖文件和 `capability/aice`；镜像不复制宿主机虚拟环境或已打包产物。本机没有 Docker，因此没有声称镜像构建、Compose 配置解析或容器启动已实际执行。

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\start.ps1 -UseDocker # 使用选定配置文件执行 Compose 构建并异步启动。
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\start.ps1 -UseDocker -EnvFile 'runtime/docker.env' # 自定义配置文件会明确传给 Compose。
docker compose ps # 检查容器及健康状态，启动命令返回不代表已健康。
docker compose logs --tail 100 gateway capability # 读取近期日志，外发前检查业务信息与凭证。
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\start.ps1 -UseDocker -Stop # 使用模板解析编排并停止，不依赖实际凭证，保留持久数据。
```

`VaultPath`、`RuntimePath` 仅适用于本地模式，不能与 `UseDocker` 混用。`UseDocker` 保持原有 Compose 挂载与环境处理，跳过本地 `AICE_HOME` 便携根约束、临时目录及字节码环境重定向。容器正文和运行挂载以 Compose 配置中的根目录路径为准。网关以读写方式挂载正文，Python 为只读；业务库与派生索引分别挂载独立路径。Python 只有内部端口，Java 只发布 `127.0.0.1:8080`。项目桥接网络保留下载权重与调用上游的出站能力，网关等待 Python 健康后启动。

容器模型路径与本地模型路径使用不同变量。默认把 `models` 挂载到容器 `/models`，只读；目录不存在时 Compose 创建空目录，纯联网模式可使用独立下载缓存。复用已经下载的模型时：

```dotenv
AICE_DOCKER_MODEL_ROOT=./.venv/models # 指向宿主机已存在的模型根目录，不会复制权重进镜像。
AICE_DOCKER_EMBED_MODEL_PATH=/models/paraphrase-multilingual-MiniLM-L12-v2 # 指向只读挂载后的完整容器模型目录。
```

Java 运行镜像显式安装 Git 和 curl，前者用于既有审批提交，后者探活。默认 root 容器会带来挂载目录所有者差异；仅在镜像系统 Git 配置中信任具体 `/data/vault`，不使用通配信任，不修改宿主机全局 Git 配置。Python 镜像使用标准库探活，不安装 Git。两端内部令牌必须相同，三个凭证在 Compose 使用必填插值；通过启动脚本可额外校验凭证长度及空间映射。

## 备份、恢复与桌面

| 数据 | 默认位置 | 恢复要求 |
| --- | --- | --- |
| 正文与独立 Git 历史 | `memory-vault`，容器 `/data/vault` | 连同隐藏 Git 信息完整备份，保留历史。 |
| 用户、人设、审计、待审记录与业务任务 | `runtime/gateway`，容器 `/data/gateway` | 必须备份，不能从正文重建。 |
| 全文、向量与嵌入缓存 | `runtime/index`，容器 `/data/index` | 可重建，恢复正文后核对索引一致性。 |
| 下载权重 | `appHome/runtime/model-cache` 或 Compose 命名卷 | 离线环境应保留，避免重复下载。 |
| 本地完整模型 | 应用根内 `.venv/models` 或 `models` | 保留完整配置、tokenizer 与权重文件。 |
| 桌面 WebView2 用户数据 | `appHome/runtime/desktop` | 关闭桌面后完整复制，保留会话；与后端业务库分开。 |
| 桌面临时目录 | `appHome/runtime/tmp/desktop` | 由桌面启动准备，关闭程序后可按需清理临时文件。 |
| 后端共享临时目录与 Java 临时目录 | `appHome/runtime/tmp`、`appHome/runtime/tmp/java` | Python 与工具使用共享目录，Java/SQLite 使用独立子目录。 |
| Python 字节码缓存 | `appHome/runtime/python-cache` | 可重建，不写入基础 Python 安装目录。 |
| 后端日志与受管进程状态 | `appHome/runtime/logs`、`appHome/runtime/run.json` | 停止只删除已核验的进程状态记录，保留日志与业务数据。 |
| 凭证 | 配置文件或外部环境 | 独立加密保管，不写入公开备份。 |

一致性备份前先停止两个服务，再备份正文、Git 历史、业务目录及 SQLite 可能存在的 WAL/SHM 文件。恢复也在服务停止时进行，保持正确凭证与权限；正文或模型发生变化时重建派生索引。不要在仍有写入时仅复制 SQLite 主文件，不把业务库当缓存清空。日常停止不删除容器卷或数据库。

表中本地相对数据目录均相对于 `appHome`，所选 `RuntimePath` 会替代后端默认 `appHome/runtime`。代码项目根与应用数据根可以不同，普通桌面 exe 推荐复制到 `D:\Aice` 根目录运行；Rust 开发产物会自动识别项目根。桌面应用数据根也可通过显式绝对 `AICE_HOME` 配置，WebView2 默认用户数据目录是 `runtime/desktop`，临时目录是 `runtime/tmp/desktop`。桌面不读取后端环境文件时，应从带有同一 `AICE_HOME` 的终端启动，或保持 exe 位于所选根内。

旧 `desktop-data` 中的 `EBWebView` 需要保留时，先关闭桌面及全部 WebView2 子进程，再由用户人工完整复制为 `runtime/desktop/EBWebView`，核对迁移后的桌面状态；程序不会自动移动或删除旧目录。正文、独立 Git 历史和 `runtime/gateway` 业务库应单独备份，不能当作桌面缓存误删。

本地桌面默认连接 `http://127.0.0.1:1008`（容器仍为8080），使用已配置的初始账号登录，不直接访问 Python。桌面单独按照[桌面配置说明](../desktop/CONFIG.md)准备 Node、Rust MSVC、WebView2 并运行；此脚本只管理后端。

本轮只控制用户应用数据位置，不承诺操作系统在 C 盘零写入。Maven、npm、Cargo 的构建依赖系统缓存本轮不迁移；Windows、WebView2 Runtime、JVM attach 及系统组件可能仍使用系统位置。临时环境重定向和关闭 JVM 性能数据不能等同于消除操作系统写入。

静态检查使用 Windows PowerShell 5.1 解析器，并将启动脚本保存为 UTF-8 BOM，确保中文在旧版 PowerShell 正确解析。Docker 构建与容器行为仍需在有 Docker 的机器验证；HTTP 探活不能替代登录、权限、真实检索、生成上游、人工批准写入和重启持久化检查。
