# Gateway API：第 2 周与第 3 周 <!-- 说明本文覆盖范围 -->

本文描述网关 HTTP 契约；示例基础地址为 `http://localhost:8080`，编号和凭证均为占位值。接口文档和契约测试不代表已经完成运行验收。<!-- 说明示例环境和验证边界 -->
所有 JSON 请求发送 `Content-Type: application/json`；除健康检查外，响应统一包含 `code`、`message`、`data`，成功业务码为 `0`，错误时 `data` 为 `null`。<!-- 说明通用请求与响应格式 -->
下例是无业务数据的成功响应，适用于删除和吊销等操作。<!-- 独立解释合法JSON示例 -->
```json
{"code":0,"message":"ok","data":null}
```

## 鉴权与权限边界 <!-- 说明两种凭证的职责 -->
JWT 使用 `Authorization: Bearer <token>`，供用户登录后的管理操作；API Key 使用 `X-API-Key: <key>`，供限定空间的外部访问。同一请求同时提交两种凭证返回 HTTP `400`、业务码 `40001`。<!-- 说明认证头与混用错误 -->
匿名只允许 `GET /v1/health` 与 `POST /v1/auth/login`；其他接口缺少凭证、凭证无效、JWT 过期或 Key 已吊销时返回 HTTP `401`、业务码 `40101`。<!-- 说明公开白名单与认证失败 -->
JWT 专用接口包括 `/v1/auth/me`、全部 `/v1/personas`、全部 `/v1/api-keys` 和全部 `/v1/audit`；有效 API Key 请求这些管理接口返回 HTTP `403`、业务码 `40301`。<!-- 说明管理接口禁止外部凭证访问 -->
`GET /v1/models` 与 `/v1/spaces/{space}/access` 接受 JWT 或 API Key；Key 必须绑定目标空间，`write` 包含读取能力，`read` 不能执行写操作。<!-- 说明外部可用接口与权限包含关系 -->
空间访问先检查 permission，再检查或使用空间目录；访问其他空间与访问不存在的未授权空间均返回相同 HTTP `403`、业务码 `40301` 和错误内容，避免泄露空间存在性。不能通过响应差异枚举空间。<!-- 明确空间权限检查顺序与不泄露存在性要求 -->
用户隔离取自可信认证上下文，客户端不能通过传入 `userId` 读取他人数据；人设与 Key 的归属失败使用 HTTP `404` 隐藏资源是否存在。<!-- 说明不同资源的归属隔离语义 -->
下例是未授权空间访问的错误外壳；调用方按业务码处理，提示文本以运行实现为准。<!-- 独立解释权限错误示例 -->
```json
{"code":40301,"message":"无权访问此资源","data":null}
```

## 通用错误码 <!-- 列出调用方需要处理的错误分类 -->
HTTP `400`：`40000` 表示 JSON、路径或时间格式不合法，`40001` 表示业务字段不合法或认证方式混用。<!-- 说明参数错误的两类业务码 -->
HTTP `401`：`40101` 表示用户名或密码错误，或请求身份凭证无效。<!-- 说明认证失败业务码 -->
HTTP `403`：`40301` 表示凭证有效但接口、空间或 scope 权限不足。<!-- 说明授权失败业务码 -->
HTTP `404`：`40401` 表示资源不存在或不属于当前用户，不能据此区分资源存在性。<!-- 说明资源隐藏错误 -->
HTTP `409`：`40901` 表示人设版本冲突，`40900` 表示数据库约束冲突；读取最新状态后再决定是否重试。<!-- 说明并发和约束冲突 -->
HTTP `429`：`42901` 表示该 Key 的令牌桶耗尽，响应包含正整数秒的 `Retry-After`；调用方应退避重试。<!-- 说明限流错误与重试头 -->
HTTP `500`：`50000` 表示未预期的服务器错误，响应不包含内部堆栈或 SQL。<!-- 说明系统错误的公开信息边界 -->
下例是非法 JSON 的错误响应；各接口列出的错误均使用相同外壳。<!-- 独立解释参数错误示例 -->
```json
{"code":40000,"message":"请求格式或参数不合法","data":null}
```

## 第 2 周：健康与认证 <!-- 介绍已有认证接口 -->

### GET /v1/health <!-- 定义健康检查接口 -->
鉴权：匿名；入参：无；成功 HTTP `200`，直接返回 `status`，不套统一外壳；该接口用于探活。<!-- 说明健康检查鉴权参数和响应 -->
```json
{"status":"ok"}
```

### POST /v1/auth/login <!-- 定义账号登录接口 -->
鉴权：匿名；JSON 入参为 `username`、`password`，均必填且非空；密码按 BCrypt 输入约束不得超过 72 字节。正确凭证返回 HTTP `200`；空字段或非法 JSON 返回 `400`，未知账号与错误密码均返回 `40101`，不暴露账号是否存在。<!-- 说明登录参数校验和错误 -->
请求示例中的账号须已经存在；首次启动由部署环境提供 bootstrap 配置创建账号。<!-- 独立解释登录请求示例 -->
```json
{"username":"admin","password":"testpassword"}
```
成功响应包含 `token`、`tokenType`、`expiresIn`，有效期单位为秒；后续请求使用返回的令牌，不使用示例文本。<!-- 独立解释登录响应示例 -->
```json
{"code":0,"message":"ok","data":{"token":"<signed-jwt>","tokenType":"Bearer","expiresIn":3600}}
```
登录失败响应示例，账号不存在时保持相同结果。<!-- 独立解释登录失败示例 -->
```json
{"code":40101,"message":"用户名或密码错误","data":null}
```

### GET /v1/auth/me <!-- 定义当前用户接口 -->
鉴权：仅 JWT；入参：无；成功 HTTP `200`，返回 `id`、`username`、`createdAt`、`updatedAt`，不返回密码或哈希；未认证返回 `40101`，使用 Key 返回 `40301`。<!-- 说明用户查询参数和鉴权错误 -->
```json
{"code":0,"message":"ok","data":{"id":1,"username":"admin","createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:00Z"}}
```

## 第 2 周：人设、版本与操作记录 <!-- 介绍人设管理接口 -->
全部人设接口仅接受 JWT，缺少或无效 JWT 返回 `40101`，有效 Key 返回 `40301`；所有读写按当前用户隔离。<!-- 说明人设接口共用认证边界 -->
业务字段为 `name`（必填、非空、最多 100 字符）、`tone`（必填、非空、最多 2000 字符）、`citationPolicy`（`REQUIRED` 或 `OPTIONAL`）、`refusalPolicy`（`STRICT` 或 `EXPLAIN`）；不合法返回 HTTP `400`、业务码 `40001`。<!-- 说明创建更新共用字段规则 -->

### POST /v1/personas <!-- 定义创建人设接口 -->
鉴权：仅 JWT；入参：以上四个业务字段；成功 HTTP `201`，返回完整人设，初始 `version=1`；字段校验失败返回 `40001`，非法 JSON 返回 `40000`。<!-- 说明创建参数状态与错误 -->
```json
{"name":"学习助手","tone":"温和简洁","citationPolicy":"REQUIRED","refusalPolicy":"STRICT"}
```
创建和详情使用相同资源结构，`id` 与时间由服务端生成。<!-- 独立解释人设资源响应示例 -->
```json
{"code":0,"message":"ok","data":{"id":1,"name":"学习助手","tone":"温和简洁","citationPolicy":"REQUIRED","refusalPolicy":"STRICT","version":1,"createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:00Z"}}
```

### GET /v1/personas <!-- 定义人设列表接口 -->
鉴权：仅 JWT；入参：无；成功 HTTP `200`，`data` 为当前用户未删除人设数组，每项使用上述资源结构，空列表返回 `[]`；认证错误遵循本节通用约定。<!-- 说明列表参数返回与鉴权错误 -->
```json
{"code":0,"message":"ok","data":[]}
```

### GET /v1/personas/{id} <!-- 定义单个人设详情接口 -->
鉴权：仅 JWT；路径入参 `id` 为人设编号；成功 HTTP `200`，返回上述完整资源；非数字编号返回 `40000`，不存在、他人或已删除人设统一返回 HTTP `404`、业务码 `40401`。<!-- 说明详情参数与资源隐藏错误 -->
```json
{"code":40401,"message":"人设不存在","data":null}
```

### PUT /v1/personas/{id} <!-- 定义人设全量更新接口 -->
鉴权：仅 JWT；路径 `id` 为人设编号；JSON 必须包含四个业务字段和客户端刚读取的正整数 `version`，采用全量更新；成功 HTTP `200`，资源版本加一，同时保存修改前快照与 `UPDATE` 操作记录。<!-- 说明更新输入和成功变更行为 -->
字段或版本缺失返回 `40001`，非法 JSON 或编号返回 `40000`，非所属或不存在返回 `40401`，陈旧版本返回 HTTP `409`、业务码 `40901`；失败不增加版本、快照或操作记录。<!-- 说明更新错误与事务边界 -->
```json
{"name":"学习助手 v2","tone":"耐心解释","citationPolicy":"REQUIRED","refusalPolicy":"EXPLAIN","version":1}
```
版本冲突示例，客户端应重新读取详情后决定如何合并。<!-- 独立解释版本冲突响应 -->
```json
{"code":40901,"message":"人设版本冲突，请重新获取后重试","data":null}
```

### DELETE /v1/personas/{id} <!-- 定义人设软删除接口 -->
鉴权：仅 JWT；路径入参 `id`；成功 HTTP `200`、`data=null`，执行软删除、版本递增、保存删除前快照和 `DELETE` 记录；非法编号返回 `40000`，他人、不存在或已删除资源返回 `40401`，并发版本冲突返回 `40901`。<!-- 说明删除参数响应与错误 -->
删除后普通详情和列表不可见，但所有者仍可查询下面的历史与操作记录。<!-- 说明软删除后的查询行为 -->
```json
{"code":0,"message":"ok","data":null}
```

### GET /v1/personas/{id}/history <!-- 定义历史快照查询接口 -->
鉴权：仅 JWT；路径入参 `id`；成功 HTTP `200`，`data` 为按版本倒序排列的变更前快照数组，包含 `id`、`personaId`、`version`、四个业务字段和时间；创建动作不产生旧快照。<!-- 说明历史输入和返回内容 -->
非法编号返回 `40000`，不存在或他人人设返回 `40401`；所有者可查看自己已删除人设的历史。<!-- 说明历史错误与软删除权限 -->
```json
{"code":0,"message":"ok","data":[{"id":1,"personaId":1,"version":1,"name":"学习助手","tone":"温和简洁","citationPolicy":"REQUIRED","refusalPolicy":"STRICT","createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:00Z"}]}
```

### GET /v1/personas/{id}/actions <!-- 定义人设操作记录查询接口 -->
鉴权：仅 JWT；路径入参 `id`；成功 HTTP `200`，`data` 为操作数组，包含 `id`、`personaId`、`action`、`fromVersion`、`toVersion` 和双时间戳；`action` 为 `CREATE`、`UPDATE` 或 `DELETE`，创建时 `fromVersion=null`。<!-- 说明操作记录输入与返回字段 -->
非法编号返回 `40000`，不存在或他人人设返回 `40401`；软删除后所有者仍可读取，成功变更与其记录同事务提交。<!-- 说明操作记录错误与一致性 -->
```json
{"code":0,"message":"ok","data":[{"id":1,"personaId":1,"action":"CREATE","fromVersion":null,"toVersion":1,"createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:00Z"}]}
```

### GET /v1/demo/biz-error 与 GET /v1/demo/system-error <!-- 定义保留的异常演示接口 -->
鉴权：仅 JWT；入参：无；业务演示固定 HTTP `400`、`40001`，系统演示固定 HTTP `500`、`50000`；缺少凭证返回 `40101`，Key 请求返回 `40301`。这两个接口仅用于验证统一错误处理。<!-- 说明演示接口的鉴权和固定结果 -->
下面依次为业务异常和系统异常示例。<!-- 独立解释两个合法JSON错误样例 -->
```json
{"code":40001,"message":"演示业务异常","data":null}
```
```json
{"code":50000,"message":"服务器内部错误","data":null}
```

## 第 3 周：API Key 管理 <!-- 介绍外部凭证生命周期接口 -->
管理操作只接受 JWT；Key 的明文仅在创建成功时返回一次，服务端保存摘要，列表只提供元数据，调用方应在创建时自行保存明文。日志和文档示例不得写入真实凭证。<!-- 说明凭证保密与展示边界 -->

### POST /v1/api-keys <!-- 定义创建外部凭证接口 -->
鉴权：仅 JWT；JSON 入参 `scope` 必须为 `read` 或 `write`，`space` 为配置的空间标识，例如 `personal`；成功 HTTP `201`，`data` 至少包含 `id`、`key`、`prefix`、`scope`、`space`。<!-- 说明创建凭证参数和返回契约 -->
缺字段、无效 scope 或非法 JSON 返回 `400`；空间权限检查失败返回 `40301`，不存在的未授权空间使用相同禁止响应；未认证返回 `40101`，Key 访问返回 `40301`。<!-- 说明凭证创建错误与空间隐藏规则 -->
```json
{"scope":"read","space":"personal"}
```
下例中的 `key` 是示意值；实际应使用创建响应的完整明文，不能使用 `prefix` 认证。<!-- 独立解释凭证创建响应 -->
```json
{"code":0,"message":"ok","data":{"id":10,"key":"<one-time-api-key>","prefix":"aice_example","scope":"read","space":"personal"}}
```

### GET /v1/api-keys <!-- 定义凭证元数据列表接口 -->
鉴权：仅 JWT；入参：无；成功 HTTP `200`，`data` 是当前用户 Key 元数据数组，可以含吊销状态和时间，不含 `key`、`hash`、`keyHash` 或 `key_hash`；未认证返回 `40101`，Key 访问返回 `40301`。<!-- 说明列表输出和鉴权错误 -->
```json
{"code":0,"message":"ok","data":[{"id":10,"prefix":"aice_example","scope":"read","space":"personal","revoked":false,"createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:00Z"}]}
```

### DELETE /v1/api-keys/{id} <!-- 定义凭证吊销接口 -->
鉴权：仅 JWT；路径入参 `id` 为 Key 编号；成功 HTTP `200`、`data=null`，持久化吊销状态，此 Key 后续认证返回 `40101`；非数字编号返回 `40000`，不存在或他人 Key 返回 `40401`，未认证返回 `40101`，Key 访问返回 `40301`。<!-- 说明吊销输入与即时失效语义 -->
```json
{"code":0,"message":"ok","data":null}
```

## 第 3 周：空间访问与模型发现 <!-- 介绍外部允许访问的能力 -->
空间标识来自配置，例如 `aice.spaces.personal=个人`、`aice.spaces.other=其他`；标识与记忆树目录名分开，API 传 `personal`，不传中文目录路径。<!-- 说明空间标识和目录映射 -->
`aice.vault.path` 指定记忆树根目录；测试使用构建目录内独占路径，避免访问真实记忆树；部署时仅配置必要的空间。<!-- 说明记忆树路径配置与测试隔离 -->

### GET /v1/spaces/{space}/access <!-- 定义空间读取授权探针 -->
鉴权：JWT 或 API Key；路径 `space` 是目标空间标识，无请求体；Key 至少需要 `read`，成功 HTTP `200`，`data` 包含 `space`；有效 JWT 使用用户管理身份执行空间检查。<!-- 说明读取探针输入与权限 -->
缺少、无效或吊销凭证返回 `40101`；跨空间和不存在的未授权空间统一返回 `40301`；Key 令牌耗尽返回 `42901` 并带 `Retry-After`。<!-- 说明读取探针鉴权授权与限流错误 -->
```json
{"code":0,"message":"ok","data":{"space":"personal","scope":"read"}}
```

### POST /v1/spaces/{space}/access <!-- 定义空间写入授权探针 -->
鉴权：JWT 或 API Key；路径 `space` 是目标空间标识，无业务请求体；Key 必须为 `write`，成功 HTTP `200`，`data` 包含 `space`；该接口检查写权限，不代表已经实现文档写入业务。<!-- 说明写入探针范围与成功返回 -->
只读 Key、跨空间或不存在的未授权空间返回相同类别 `40301`；无效凭证返回 `40101`；限流返回 `42901` 和 `Retry-After`。写 Key 可同时调用 GET 读取探针。<!-- 说明写入授权错误与权限包含关系 -->
```json
{"code":0,"message":"ok","data":{"space":"personal","scope":"write"}}
```

### GET /v1/models <!-- 定义模型发现接口 -->
鉴权：JWT 或 API Key；可选查询参数 `space` 受相同空间权限检查，Key 未传时使用其绑定空间；成功 HTTP `200`，`data` 为两项模型数组，每项有 `id` 和 `capability`，能力包含布尔 `stream`、布尔 `tools` 和正整数 `context`。<!-- 说明模型查询输入与数据结构 -->
缺少或无效凭证返回 `40101`，Key 指定未授权或不存在空间返回 `40301`，Key 限流返回 `42901`；模型标识与具体能力值以服务返回为准。<!-- 说明模型接口错误和示例值性质 -->
下例只展示响应结构，模型标识和上下文容量为示例值。<!-- 独立解释模型能力JSON示例 -->
```json
{"code":0,"message":"ok","data":[{"id":"example-chat","capability":{"stream":true,"tools":true,"context":32768}},{"id":"example-reasoning","capability":{"stream":true,"tools":false,"context":65536}}]}
```

### API Key 限流 <!-- 说明外部凭证调用速率 -->
每个 Key 使用独立令牌桶，配置为 `aice.api-key.rate-limit.capacity` 和 `aice.api-key.rate-limit.refill-per-second`；容量表示可突发额度，补充速率单位为每秒。测试使用容量 `10`、每秒补充 `5`。<!-- 说明限流配置键与单位 -->
余额不足返回 HTTP `429`、业务码 `42901`，并带 `Retry-After: 1` 等正整数秒提示；一个 Key 的额度耗尽不阻塞另一个 Key，冷却补充后可继续访问。<!-- 说明限流隔离和恢复 -->
```json
{"code":42901,"message":"请求过于频繁，请稍后重试","data":null}
```

## 第 3 周：查询与写入审计 <!-- 介绍两类审计查询端点 -->
审计查询仅接受 JWT，返回当前用户日志，不支持通过 `userId` 切换用户；有效 API Key 访问返回 `40301`，缺少或无效 JWT 返回 `40101`。<!-- 说明审计的管理边界和用户隔离 -->
两端点都支持可选 `from`、`to`，类型是 ISO-8601 `Instant`，例如 `2026-01-02T00:00:00Z`；可以只传一端，也可以不传，范围包含起止时间，非法时间或 `from` 晚于 `to` 返回 HTTP `400`。结果按编号倒序，最多返回 500 条。URL 中的偏移符号和其他保留字符应正确编码，优先使用 `Z` 表示 UTC。<!-- 说明时间参数格式和查询范围 -->
示例查询路径为 `/v1/audit/query-logs?from=2026-01-02T00:00:00Z&to=2026-01-03T00:00:00Z`；写入日志使用相同参数替换路径即可。<!-- 说明时间过滤调用样例 -->
日志异步写入，接口返回前可能尚未对查询可见；内部测试调用 `AuditService.recordQuery(...)` 或 `recordIngest(...)` 返回的 `CompletableFuture<Void>` 并执行 `join()`，以确定写入完成后再断言。该内部服务不是 HTTP 接口。<!-- 说明异步可见性和可确定测试方式 -->

### GET /v1/audit/query-logs <!-- 定义查询日志接口 -->
鉴权：仅 JWT；查询参数：可选 `from`、`to`；成功 HTTP `200`，`data` 是当前用户在指定时间范围内的查询日志数组，无匹配时为 `[]`；错误包括认证 `40101`、Key 越权 `40301` 和时间格式 `400`。<!-- 说明查询日志输入输出与错误 -->
日志字段包括 `id`、可空 `key_id`、`space`、`operation`、`status`、`duration_ms`、`hit_count`、`created_at`；审计查询保留数据库的 snake_case 字段命名，`key_id=null` 表示非 Key 来源，不返回原始Key或摘要。<!-- 说明审计字段命名与凭证保密 -->
```json
{"code":0,"message":"ok","data":[{"id":1,"key_id":null,"space":"personal","operation":"query","status":200,"duration_ms":12,"hit_count":3,"created_at":"2026-01-02T12:00:00Z"}]}
```

### GET /v1/audit/ingest-logs <!-- 定义写入日志接口 -->
鉴权：仅 JWT；查询参数：可选 `from`、`to`，语义与查询日志相同；成功 HTTP `200`，`data` 是当前用户写入日志数组；错误包括认证 `40101`、Key 越权 `40301` 和时间格式 `400`。<!-- 说明写入日志输入输出与错误 -->
字段结构与查询日志相同，`hit_count` 在写入审计中表示处理数量；两个用户在相同时间窗口内的日志仍各自隔离。<!-- 说明写入数量字段与隔离 -->
```json
{"code":0,"message":"ok","data":[{"id":1,"key_id":10,"space":"personal","operation":"ingest","status":201,"duration_ms":18,"hit_count":2,"created_at":"2026-01-02T12:00:00Z"}]}
```

## 第 5 周：POST /v1/retrieve <!-- 外部检索入口 -->

鉴权：JWT 或 X-API-Key 的 read/write；JSON 参数 query 必填且最多 2000 字，space 必须在白名单且符合 Key 绑定，topK 默认 5、范围 1–50，mode 为 fts/vector/rrf，默认 rrf。先校验空间与权限再调用 Python。 <!-- 输入与授权 -->

```json
{"query":"怎样改善睡眠","space":"personal","topK":5,"mode":"rrf"}
```

成功 HTTP 200，data 为 Python 原始对象，含 mode 与 chunks 数组；每个切片包含 chunk_id、doc_id、space、text、heading_path、line_start、line_end、hash 和 score，向量还可带 distance。Java 不改写检索排名和引用定位。 <!-- 检索输出 -->

错误：401 凭证失败，403 空间或权限不足，400 参数错误，429 Key 限流，502 内部响应协议或网络失败，503 内部令牌未配置或模型不可用，504 请求超时。成功与失败均异步记录耗时和命中数量。 <!-- 失败与审计 -->

服务间配置 AICE_INTERNAL_TOKEN 必须一致；Python 的 /retrieve 与 /sync 仅接受内部令牌。先执行 /reindex 建立 FTS，再执行 /sync 同步真实向量；只需要关键词时明确传 mode=fts，无需模型。 <!-- 调用顺序 -->

## 第 6 周：POST /v1/chat 与会话 <!-- 流式问答契约 -->

鉴权：JWT 或 API Key 读权限；参数 query、space、topK、mode 与检索相同，另有 model（模型目录中的别名，默认 aice-chat）、personaId（所属人设编号，可省略）、conversationId（省略则创建，继续必须匹配用户、空间及 Key）、web（联网开关，默认 false；开启后允许没有本地资料时基于通用知识回答并标注）。不能通过正文传入任意人设或历史。 <!-- 服务器管理身份与上下文 -->

```json
{"query":"怎样改善睡眠","space":"personal","mode":"rrf","model":"aice-chat","web":true}
```

成功响应为 text/event-stream：meta 给出 conversationId，token 为暂态增量，citations 给出实际引用定位，done 包含 answer 和 refused；联网开启且本地资料为空时 done 额外带 unreferenced=true，表示回答来自通用知识；输出达到上限时 done 额外带 truncated=true，保留已生成部分并提示调大输出。只有无 error 且 refused=false 的合法 done 才保存完整回合。若 error 或拒答，客户端必须用 done.answer 覆盖之前的半截输出。 <!-- 事件顺序与最终状态 -->

上下文预算参考 DeepSeek Harness 的压缩阈值：窗口 W 取自模型配置 contextWindow，输出预留 O 取自 maxTokens，压力阈值取 `min(W × 0.8, W − O − headroom)`，近期历史按 `(W − O) × 0.16` 保留。maxTokens 为 0 或低于 512 时按自动计算 `min(16384, max(2048, W ÷ 16))`；设置 AICE_CONTEXT_CHARS 可显式覆盖输入预算。 <!-- 自动上下文与输出预算 -->

前置鉴权与参数错误仍为统一 JSON；开始流后错误使用 error 事件的 code/message，随后拒答 done。断流没有 done 会由代理补失败终态；取消和超时会关闭上游。无命中且联网关闭时不请求模型并直接拒答；联网开启时改用无资料提示词请求模型，返回不可用事件或标注为未使用本地资料。 <!-- 流式错误行为 -->

GET /v1/conversations 及 GET /v1/conversations/{id} 仅 JWT，返回当前用户会话列表或消息详情。默认最近六轮原文，旧轮次有界确定性摘录；会话竞争返回 409，不跨网络持有数据库事务。查询审计额外含 citations_json，保存本次实际引用编号与文档定位。 <!-- 历史与审计 -->

## 第 7 周：暂存与人工审阅 <!-- 写入必须先暂存 -->

POST /v1/ingest 接受 JWT 或 write Key，参数 clientId、space、targetPath、baseHash、content；targetPath 为授权空间内相对 .md 路径，新文件基线为空，已有文件必须传当前完整 SHA256。成功 201 返回 id、status=STAGED、docId，不写 Markdown。 <!-- 外部写入契约 -->

```json
{"clientId":"local-tool","space":"personal","targetPath":"事件/example.md","baseHash":null,"content":"# 合成示例\n\n等待人工批准。\n"}
```

GET /v1/pending 与 GET /v1/pending/{id} 仅 JWT 所有者；详情包含 beforeContent、afterContent、diff.before/after 行数组、摘要与状态。POST /v1/pending/{id}/approve 或 /reject 仅 JWT 人工决定。Key 即使 write 也不能批准、拒绝或查看管理正文。 <!-- 审阅与决策接口 -->

批准成功 status=COMMITTED 并返回 commitHash；拒绝为 REJECTED。基线冲突返回 409，状态 CONFLICT，原文不变；非法终态迁移返回 409。Git 已生效而数据库待恢复时成功响应 metadataPending=true，再次显式批准核验 Git 证据后恢复，不创建重复提交。 <!-- 状态与恢复响应 -->

同一实际目标的已提交同内容可返回 DEDUPLICATED 与已有 docId；路径穿越、隐藏目录、链接与不合法导航元数据被拒绝。提交后索引先持久排队，运行状态为 running/done/error，错误可通过运维重新发起，不回滚已经成功的 Markdown 提交。 <!-- 去重与索引 -->

## 第 8 周：知识浏览与维护 <!-- 桌面使用的管理接口 -->

所有接口仅 JWT，API Key 即使有 write 权限也不能浏览管理正文或创建维护任务。GET /v1/spaces 返回 [{id,name}] 白名单；GET /v1/vault/tree?space=personal 返回相对路径、name、type 与 children 数组，排除隐藏、Git、pending、conflicts 和非 Markdown。单次遍历最多 5000 项、20 层。 <!-- 浏览目录契约 -->

GET /v1/vault/document?space=personal&path=事件/example.md 返回 {path,content,hash}，hash 为实际读取字节的 SHA256；路径穿越、绝对路径、隐藏内部目录或链接返回 403，合法缺失文档 404，超过二 MiB 返回 413，不返回绝对磁盘路径。 <!-- 原文读取边界 -->

POST /v1/ops/reindex 接受 {space,full?}，省略 full 默认完整 FTS 重建和向量同步，false 仅增量；先校验空间写权限，持久接受后返回 202 {id,status:"running"}。GET /v1/ops/tasks/{id} 和 GET /v1/ops/tasks 只查询本人任务，输出 status、elapsedMs、result、error 和时间，其他用户编号 404。 <!-- 运维任务契约 -->

默认 CORS 只允许 http://tauri.localhost、tauri://localhost、http://127.0.0.1:1430、http://localhost:1430；合法 OPTIONS 无需 JWT，未知来源不返回允许源。可用 aice.cors.allowed-origins 配置精确来源，禁止通配，允许 Authorization/Content-Type/X-API-Key 并公开 Retry-After，不使用跨站 Cookie。 <!-- 桌面跨域边界 -->

Java 与 Uvicorn 间固定 HTTP/1.1，避免 h2c 升级丢失正文；聊天仍保留真实增量 SSE，不重写切片或回答来源。完整运行和备份说明见部署指南。 <!-- 真实联调修复 -->

## 契约测试与运行提示 <!-- 说明自动化测试执行范围 -->
在网关模块执行 `mvn -Dtest=WeekThreeIntegrationTest test`，测试使用真实 SpringBootTest、MockMvc、UUID SQLite 文件、独立测试 vault 和异步 future 完成信号。是否通过以本次实际测试报告为准，本文不作验收结论。<!-- 说明执行命令和验证声明边界 -->
测试容器使用大于 32 字节的 JWT 测试密钥，以及 `admin` / `testpassword` 测试账号；这些值仅用于独立测试环境。<!-- 说明测试固定凭证的限定用途 -->

## AI 用户补充：状态、基线与 MCP <!-- 第 9 周：修复外部 AI 接入缺口 -->

API Key 在原有接口之外新增三类只读能力，正文与管理面仍仅限 JWT。<!-- 说明扩展边界 -->

- `GET /v1/ingest` 与 `GET /v1/ingest/{id}`：返回当前 Key 自己提交的 `STAGED/COMMITTED/REJECTED/CONFLICT` 元数据，字段不含 `beforeContent`、`afterContent` 与 `diff`；其他 Key 或不存在统一 `404 40471`。<!-- 审批结果可见但不泄露正文 -->
- `GET /v1/vault/hash?space=personal&path=个人/笔记.md`：返回 `path`、`exists`、`hash`，不返回正文；新文件 `exists=false` 且 `hash=null`，用于 `POST /v1/ingest` 的 `baseHash`。<!-- 解决更新已有文档拿不到基线 -->
- `POST /mcp`：JSON-RPC 2.0，接受 JWT、`X-API-Key`，以及只配置了 `Authorization` 字段的客户端所使用的 `Authorization: Bearer <API Key>`；Bearer 形式的 Key 仅对 `/mcp` 生效，不能进入版本化管理接口。支持 `initialize`、`ping`、`tools/list`、`tools/call`，通知类请求返回 202。工具为 `aice_whoami`、`aice_search`、`aice_list_tree`、`aice_document_hash`、`aice_get_document`、`aice_ingest`、`aice_ingest_status`，失败以 `isError=true` 的文本返回。<!-- 最小 MCP 服务端并兼容客户端认证头 -->

空间绑定允许旧格式 `"*"`（全部配置白名单）或单空间，也支持 `spacePermissions:[{"space":"规范","caps":["read","delete"]},{"space":"personal","caps":["write"]}]` 按空间最小授权（`api_key_space` 表，随旧库自动建表迁移）；未列出的空间拒绝访问，权限更新全量替换，轮换令牌保留授权，空间重命名/删除同步迁移/清理授权。工具能力只接受 `read`、`write`、`delete`，`sql/script/network` 返回 `400 40001`；写入隐含读取，删除沿用高危写入子集。`DELETE` 操作要求目标空间显式 `delete` 能力，只有 `write` 的 Key 提交删除返回 `403`。工具令牌的 `rateLimitPerMin` 现在换算为令牌桶补充速度（十秒突发），普通 Key 继续使用 `aice.api-key.rate-limit.*`。<!-- 说明空间、能力与限流语义 -->

`aice_whoami` 无参数，返回 `authType`、`binding`（`space`/`scope`/`capabilities`）、`defaultSpace` 和 `spaces:[{id,name,read,write,delete}]`；只列当前凭据实际获准的空间。`aice_search`、`aice_list_tree`、`aice_document_hash`、`aice_get_document`、`aice_ingest` 和 `aice_ingest_status` 的 schema 都声明可选 `space`：单空间 Key 省略时回退绑定；多空间 Key 读取省略时只有获准 personal 才默认该空间，否则要求显式传入；多空间 Key 写入/删除省略返回 `400 40480`（文本以 `SPACE_REQUIRED` 开头），不会隐式写入 personal。成功结果回显解析后的 `space`（列表类工具还带 `spaceSource`；暂存状态带记录自身的 `space`）。`aice_list_tree` 只读，支持 `folder`、`depth`（0–10，默认 3）、`includeIndexes`、`limit`（1–500，默认 200）、`after`；返回 `entries`（`path`、`type`、`title`、`summary`、`updatedAt`、文件夹 `hasIndex` 或文件 `sizeBytes`）、`count`、`total`、`truncated`、`nextAfter`，跳过隐藏项、符号链接和内部目录，单次扫描最多 5000 项。<!-- 身份、空间解析与目录枚举 -->

`GET /v1/vault/document` 已对 `read` Key 开放（仍在 2 MiB 上限与路径边界内，并记录审计），但 `GET /v1/vault/tree` 继续仅限 JWT。<!-- 整篇正文读取边界 -->

结构化只读不开放任意 SQL：`GET /v1/data/overview` 返回当前空间文档数、自己提交的状态计数与最近更新时间；`GET /v1/data/documents` 返回文档路径、状态与摘要；`GET /v1/data/pending` 返回自己提交的脱敏审批状态。全部仅返回本人、绑定空间字段。<!-- SQL 能力的受控替代 -->
## 空间、Git 与目录索引 <!-- 第 9 周：管理面补充 -->

- PATCH /v1/spaces/{space}（仅 JWT）：重命名自动发现空间，目录移动后级联 doc/staged_ingest/conversation/index_task/document_meta/api_key 与 `api_key_space`，刷新自动生成的根索引并排队重建索引；配置型空间返回 400。
- DELETE /v1/spaces/{space}?confirm=（仅 JWT）：只允许删除空目录或仅含 index.md 的空间；personal、仍被工具绑定、非空或确认名不符分别返回 400/409。
- GET/POST /v1/git/status|log|commit|push|pull（仅 JWT）：固定参数执行 Git，commit 使用 dd -A，push 要求 upstream，pull 仅 --ff-only；不接受 force、任意远程或分支参数。
- 人工删除文档、空目录或空空间后，先把删除及其自动索引变化形成一个本地 Git 提交，再尽力推送到当前 upstream（包括此前尚未推送的本地提交）；推送失败不回滚已经生效的删除，响应通过 `commitHash`、`pushed`、`syncStatus`（`PUSHED`/`NO_UPSTREAM`/`FAILED`/`NO_CHANGES`/`LOCAL_ONLY`）与 `syncMessage` 告知结果，前端提示“已同步到云端”或失败原因。`POST /v1/git/pull` 成功时返回 `pulled`（实际快进的提交数），本地领先或已是最新时为 0，不会重建已推送删除的文档。<!-- 删除同步与拉取语义 -->
- GET/POST /v1/git/remote、PUT/DELETE /v1/git/remote/{name}、POST /v1/git/remote/{name}/test、POST /v1/git/upstream（仅 JWT）：支持多个远程；地址只接受 https/ssh/git/file、user@host:path 或本地绝对路径，拒绝内嵌用户名密码与控制字符；凭据交给系统 Git 凭证管理器；test 只执行 ls-remote --heads。
- GET /v1/vault/reveal（仅 JWT）：在资源管理器中定位授权空间内的文档。
- 目录统一使用 `index.md`（带 `<!-- auto-index -->` 标记），`IngestPaths.markdown()` 对 `index.md` 与旧 `_index.md` 都校验三个 frontmatter 字段；旧 `_index.md` 仅兼容读取/暂存，不再生成。手写索引（无自动标记）不覆盖；GET /v1/documents 默认隐藏，includeIndex=true 显示。新建目录、删除目录后立即刷新指定目录及父级；正文**通过审批提交**、人工直接导入或直接删除时，在持有提交锁并写入正文之后、创建 Git 提交之前刷新所在目录及所有父级索引，并把正文/删除与本次变化的索引放进同一个 Git 提交；Git 失败时正文与索引一起回滚，Git 已成功则不再回滚。自动索引保留已有摘要/tags 与未变化的行，正文提交成功后无需另跑刷新。<!-- 索引规则与刷新时机 -->

## Git 初始化与推送凭据 <!-- 第 9 周：补齐仓库创建与推送认证 -->

以下路由全部仅接受 JWT，API Key 一律 `403 40301`；路径固定为 `aice.vault.path`，不接受客户端指定目录。<!-- 说明权限与作用域 -->

- `POST /v1/git/init`：只在尚未初始化时执行 `git init --initial-branch=main`，随后补齐 `.git/info/exclude` 的 `pending/`、`conflicts/`、`.index/`；不自动提交现有文件。已有普通 `.git` 返回 `409 40901`，非普通 `.git`（文件或链接）同样拒绝。<!-- 只初始化不提交 -->
- `GET /v1/git/status` 增加 `initialized` 字段；未初始化时返回空工作区外壳（`branch=未初始化`），不执行任何 Git 子命令。<!-- 空目录也能安全展示 -->
- `GET /v1/git/credentials`：返回 `https.helper`（系统助手名称或 null）、`https.saved`、`https.host`、`https.username` 与 `ssh.keyExists/configured/keyPath/publicKey`；已保存的 HTTPS 凭据只回显是否存在与用户名（截至 `origin` 的 HTTP(S) 主机，`git credential fill` 以非交互方式只读探测），密码与私钥永不返回。<!-- 只暴露状态、用户名与公钥 -->
- `POST /v1/git/credentials/https`：请求体 `{remote?, username, password}`，默认远程 `origin`；字段拒绝控制字符与超长值，远程必须是 HTTP(S)。密码仅通过标准输入交给 `git credential approve`，由系统 Git 凭据管理器保存；Aice 不写数据库、不写文件、不记录日志与审计正文。未配置 helper 或远程不是 HTTP(S) 返回 `400`。<!-- 凭据一次性转交系统助手 -->
- `POST /v1/git/credentials/https/revoke`：请求体 `{remote?, username?}`，调用 `git credential reject` 请求系统助手清除；清除按用户名匹配，未填用户名时由助手按主机处理。<!-- 清除由系统助手执行 -->
- `POST /v1/git/credentials/ssh`：在 `runtime/git-ssh/`（可用 `aice.git.ssh-dir` 覆盖）生成 ed25519，只设置本仓库的 `core.sshCommand`（`IdentitiesOnly=yes`、`StrictHostKeyChecking=accept-new`），返回公钥供粘贴到远程仓库；已存在返回 `409`，未初始化仓库返回 `409`。<!-- 密钥只绑定本仓库 -->
- `DELETE /v1/git/credentials/ssh`：删除本应用生成的私钥与公钥，并移除仓库级 `core.sshCommand`；删除前需要界面二次确认。<!-- 管理本应用生成的密钥 -->

安全边界：私钥路径为应用数据根下的 `runtime/git-ssh`，Windows 下生成后用 `icacls` 移除继承并只给当前用户完全控制；HTTPS 密码不进入审计、日志或响应，接口只回显助手名称与掩码式状态。<!-- 说明凭据与私钥的落点 -->

## 工具接入管理 <!-- 工具开关、删除与最近调用 -->

工具管理接口均只接受 JWT，普通 API Key 与工具令牌访问返回 `403 40301`。桌面来源的跨域预检已允许 `PATCH`，工具开关不再出现 `Failed to fetch`。<!-- 管理面与跨域边界 -->

- `PATCH /v1/tools/{id}`：请求体 `{status}`，取 `connected`、`paused` 或 `disconnected`；暂停或断开的工具令牌立即无法调用 `/mcp`（返回 `401`），重新启用后恢复，不必轮换令牌。<!-- 开关立即生效 -->
- `DELETE /v1/tools/{id}`：永久删除当前用户的工具，同时吊销其全部 `api_key`、清理能力配置；已产生的 `tool_call` 调用历史继续保留并显示为“已删除工具”，重复删除或删除他人工具返回 `404 40401`。<!-- 删除与审计保留 -->
- `GET /v1/tools/calls?toolId=&page=1&size=20`：返回 `total` 与按时间倒序的 `items`，字段为 `tool`、`capability`、`target`、`durationMs`、`result`（`SUCCESS`/`PENDING`/`FAIL`）和 `at`。每次 `/mcp` 的 `tools/call` 都会记录一行：`aice_whoami`、`aice_search`、`aice_list_tree`、`aice_document_hash`、`aice_get_document`、`aice_ingest_status` 记为 `read`，`aice_ingest` 按操作记为 `write`/`delete`，成功的 `aice_ingest` 记为 `PENDING`，权限拒绝、参数错误与未知工具记为 `FAIL`。目标只保存工具参数摘要（最长 200 字），不保存正文。<!-- 最近调用的来源 -->
- `GET /v1/tools/stats`：近 24 小时的 `calls`、`tools` 与 `errorRate`，随真实调用记录更新。<!-- 顶部统计 -->
