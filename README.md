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
- 完整[接口说明](docs/api/gateway.md)与[第 3 周记录](docs/weekly/w3.md)。默认空间编号为 personal，对应记忆树的个人目录。 <!-- 使用入口 -->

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

## 本地启动网关 <!-- 换台机器照着做即可 -->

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
