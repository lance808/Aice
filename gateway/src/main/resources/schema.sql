CREATE TABLE IF NOT EXISTS user ( -- Day 7：持久化登录用户，密码仅存哈希
    id INTEGER PRIMARY KEY AUTOINCREMENT, -- 用户稳定编号，同时用作 JWT subject
    username TEXT NOT NULL UNIQUE, -- 用户名唯一，防止预置用户重复创建
    password_hash TEXT NOT NULL, -- 保存 BCrypt 编码结果，不保存明文
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')), -- 统一使用 UTC 创建时间
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')) -- 记录最后更新时间
); -- 结束用户表
CREATE TABLE IF NOT EXISTS persona ( -- Day 10：带归属和版本号的人设
    id INTEGER PRIMARY KEY AUTOINCREMENT, -- 人设编号
    user_id INTEGER NOT NULL REFERENCES user(id), -- 所有读写都必须验证用户归属
    name TEXT NOT NULL, -- 人设展示名称
    tone TEXT NOT NULL, -- 表达语气说明
    citation_policy TEXT NOT NULL CHECK (citation_policy IN ('REQUIRED','OPTIONAL')), -- 引用策略受枚举约束
    refusal_policy TEXT NOT NULL CHECK (refusal_policy IN ('STRICT','EXPLAIN')), -- 拒答策略受枚举约束
    version INTEGER NOT NULL DEFAULT 1 CHECK (version >= 1), -- 从一开始，每次变更递增
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0,1)), -- 软删除保留历史和审计关联
    description TEXT NOT NULL DEFAULT '', -- 新增：人设简介，展示在卡片上
    prompt TEXT NOT NULL DEFAULT '', -- 新增：系统提示词，只允许约束表达不覆盖事实规则
    model_id TEXT NOT NULL DEFAULT '', -- 新增：绑定的问答模型编号，空表示使用默认模型
    temperature REAL NOT NULL DEFAULT 0.3, -- 新增：人设温度，范围由服务校验
    avatar TEXT NOT NULL DEFAULT '', -- 新增：头像标记，仅展示
    is_default INTEGER NOT NULL DEFAULT 0, -- 新增：默认人设标记，同一用户最多一个
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')), -- 创建时间保持不变
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')) -- 服务写操作同步更新时间
); -- 结束人设表
CREATE TABLE IF NOT EXISTS api_key ( -- Day 7：预留第 3 周 API Key 元数据
    id INTEGER PRIMARY KEY AUTOINCREMENT, -- Key 编号
    user_id INTEGER NOT NULL REFERENCES user(id), -- 归属用户
    key_hash TEXT NOT NULL UNIQUE, -- 仅存 SHA256 摘要
    prefix TEXT NOT NULL, -- 允许展示的短前缀
    scope TEXT NOT NULL CHECK (scope IN ('read','write')), -- 最小权限档位
    space TEXT NOT NULL, -- 限定的知识空间
    revoked INTEGER NOT NULL DEFAULT 0 CHECK (revoked IN (0,1)), -- 吊销标记
    name TEXT NOT NULL DEFAULT '', -- 新增：工具或用途名称
    tool_id TEXT, -- 新增：绑定工具编号，普通 API Key 为空
    capabilities_json TEXT NOT NULL DEFAULT '[]', -- 新增：允许的能力集合
    rate_limit_per_min INTEGER NOT NULL DEFAULT 120, -- 新增：每分钟限流
    last_used_at TEXT, -- 新增：最近使用时间
    call_count INTEGER NOT NULL DEFAULT 0, -- 新增：累计调用次数
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')), -- 创建时间
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')) -- 生命周期变更时间
); -- 结束 Key 表
CREATE TABLE IF NOT EXISTS api_key_space ( -- 按空间配置工具令牌的最小权限
    key_id INTEGER NOT NULL REFERENCES api_key(id), -- 归属的单一工具令牌
    space TEXT NOT NULL, -- 逻辑空间编号，不接受通配符
    can_read INTEGER NOT NULL DEFAULT 0 CHECK (can_read IN (0,1)), -- 是否允许检索与读取
    can_write INTEGER NOT NULL DEFAULT 0 CHECK (can_write IN (0,1)), -- 是否允许写入暂存区
    can_delete INTEGER NOT NULL DEFAULT 0 CHECK (can_delete IN (0,1)), -- 是否允许提交删除候选
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')), -- 首次授权时间
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')), -- 权限变更时间
    PRIMARY KEY(key_id, space) -- 同一令牌对同一空间只有一组权限
); -- 结束按空间权限表
CREATE TABLE IF NOT EXISTS doc ( -- Day 7：预留文档元数据，正文仍在记忆树
    id INTEGER PRIMARY KEY AUTOINCREMENT, -- 文档编号
    user_id INTEGER NOT NULL REFERENCES user(id), -- 文档归属
    space TEXT NOT NULL, -- 知识空间
    target_path TEXT NOT NULL, -- 相对记忆树路径
    content_hash TEXT NOT NULL, -- 内容摘要供去重和冲突检测
    status TEXT NOT NULL DEFAULT 'UPLOADED', -- 文档处理状态
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')), -- 创建时间
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')), -- 最新状态时间
    UNIQUE(user_id, space, target_path) -- 同一用户空间中的路径唯一
); -- 结束文档表
CREATE TABLE IF NOT EXISTS ingest_task ( -- Day 7：预留暂存写入任务
    id INTEGER PRIMARY KEY AUTOINCREMENT, -- 任务编号
    user_id INTEGER NOT NULL REFERENCES user(id), -- 请求用户
    doc_id INTEGER REFERENCES doc(id), -- 可选的关联文档
    status TEXT NOT NULL DEFAULT 'STAGED', -- 暂存任务初始状态
    error_message TEXT, -- 失败时保存可读错误摘要
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')), -- 接收任务时间
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')) -- 最后状态迁移时间
); -- 结束写入任务表
CREATE TABLE IF NOT EXISTS audit ( -- Day 7：基础审计元数据表，具体人设操作使用 action_log
    id INTEGER PRIMARY KEY AUTOINCREMENT, -- 审计编号
    user_id INTEGER REFERENCES user(id), -- 可为空以覆盖未登录事件
    action TEXT NOT NULL, -- 发生的操作
    target TEXT, -- 被操作资源标识
    outcome TEXT NOT NULL, -- 操作结果
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')), -- 事件创建时间
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')) -- 事件记录更新时间
); -- 结束基础审计表
CREATE TABLE IF NOT EXISTS persona_history ( -- Day 11：保存每次变更之前的完整人设快照
    id INTEGER PRIMARY KEY AUTOINCREMENT, -- 历史行编号
    persona_id INTEGER NOT NULL REFERENCES persona(id), -- 关联原人设
    user_id INTEGER NOT NULL REFERENCES user(id), -- 历史也必须验证用户归属
    version INTEGER NOT NULL, -- 快照对应的旧版本
    name TEXT NOT NULL, -- 旧名称
    tone TEXT NOT NULL, -- 旧语气
    citation_policy TEXT NOT NULL, -- 旧引用策略
    refusal_policy TEXT NOT NULL, -- 旧拒答策略
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')), -- 快照创建时间
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')), -- 快照记录更新时间
    UNIQUE(persona_id, version) -- 同一个旧版本只能留存一次
); -- 结束人设历史表
CREATE TABLE IF NOT EXISTS action_log ( -- Day 11：与人设业务变更同一事务写入的操作日志
    id INTEGER PRIMARY KEY AUTOINCREMENT, -- 日志编号
    user_id INTEGER NOT NULL REFERENCES user(id), -- 操作者编号
    persona_id INTEGER NOT NULL REFERENCES persona(id), -- 目标人设编号
    action TEXT NOT NULL CHECK (action IN ('CREATE','UPDATE','DELETE')), -- 最小操作类型集合
    from_version INTEGER, -- 创建时为空，其他操作记录变更前版本
    to_version INTEGER NOT NULL, -- 变更后的版本
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')), -- 操作发生时间
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')), -- 日志记录更新时间
    UNIQUE(persona_id, to_version) -- 每个人设版本恰好对应一次成功操作
); -- 结束操作日志表
CREATE TABLE IF NOT EXISTS query_log ( -- 第 3 周：检索和问答审计，异步落库
    id INTEGER PRIMARY KEY AUTOINCREMENT, -- 审计编号
    user_id INTEGER NOT NULL REFERENCES user(id), -- 发起请求的用户
    key_id INTEGER REFERENCES api_key(id), -- JWT 请求为空，外部请求记录 Key 编号
    space TEXT NOT NULL, -- 被访问的知识空间
    operation TEXT NOT NULL, -- 操作名，不记录原始凭证
    status INTEGER NOT NULL, -- HTTP 结果状态
    duration_ms INTEGER NOT NULL, -- 主链路耗时毫秒数
    hit_count INTEGER NOT NULL, -- 召回条数
    citations_json TEXT NOT NULL DEFAULT '[]', -- 第 6 周：本次问答实际使用的引用映射
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')), -- UTC 事件时间
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')) -- 审计更新时间
); -- 结束查询日志表
CREATE TABLE IF NOT EXISTS ingest_log ( -- 第 3 周：暂存写入审计
    id INTEGER PRIMARY KEY AUTOINCREMENT, -- 审计编号
    user_id INTEGER NOT NULL REFERENCES user(id), -- 操作用户
    key_id INTEGER REFERENCES api_key(id), -- 外部 Key 编号
    space TEXT NOT NULL, -- 目标空间
    operation TEXT NOT NULL, -- 写入阶段名称
    status INTEGER NOT NULL, -- HTTP 状态
    duration_ms INTEGER NOT NULL, -- 耗时毫秒数
    hit_count INTEGER NOT NULL, -- 本次处理文档数量
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')), -- UTC 事件时间
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')) -- 审计更新时间
); -- 结束写入日志表
CREATE TABLE IF NOT EXISTS conversation ( -- 第 6 周：绑定用户、空间和调用 Key 的会话
    id TEXT PRIMARY KEY, -- 不可预测会话编号
    user_id INTEGER NOT NULL REFERENCES user(id), -- 所有者用户
    space TEXT NOT NULL, -- 会话只允许在创建空间继续
    key_id INTEGER REFERENCES api_key(id), -- JWT 会话为空，外部会话绑定具体工具 Key
    summary TEXT NOT NULL DEFAULT '', -- 超窗历史的有界确定性摘录
    version INTEGER NOT NULL DEFAULT 0, -- 追加回合时进行 CAS 防并发覆盖
    title TEXT NOT NULL DEFAULT '', -- 新增：会话标题
    preview TEXT NOT NULL DEFAULT '', -- 新增：最近一条消息预览
    last_message_at TEXT, -- 新增：最后消息时间
    message_count INTEGER NOT NULL DEFAULT 0, -- 新增：消息条数
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')), -- 创建时间
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')) -- 最新成功回合时间
); -- 结束会话表
CREATE TABLE IF NOT EXISTS conversation_message ( -- 成功完整回合的原始用户与助手消息
    id INTEGER PRIMARY KEY AUTOINCREMENT, -- 稳定消息顺序编号
    conversation_id TEXT NOT NULL REFERENCES conversation(id), -- 归属会话
    role TEXT NOT NULL CHECK (role IN ('user','assistant')), -- 不允许客户端提升为系统消息
    content TEXT NOT NULL, -- 最终通过引用校验的正文
    citations_json TEXT NOT NULL DEFAULT '[]', -- 新增：本条回答实际引用
    duration_ms INTEGER NOT NULL DEFAULT 0, -- 新增：本条回答耗时
    model TEXT NOT NULL DEFAULT '', -- 新增：本条回答使用的模型
    refused INTEGER NOT NULL DEFAULT 0, -- 新增：是否拒答
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')), -- 消息创建时间
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')) -- 消息记录更新时间
); -- 结束会话消息表
CREATE TABLE IF NOT EXISTS staged_ingest ( -- 第 7 周：人工审批暂存元数据，正文仅保存在受保护 JSON
    id TEXT PRIMARY KEY, -- 服务器生成随机任务编号
    user_id INTEGER NOT NULL REFERENCES user(id), -- 可信所有者
    key_id INTEGER REFERENCES api_key(id), -- 外部调用来源 Key，可为空
    client_id TEXT NOT NULL, -- 工具来源标记
    space TEXT NOT NULL, -- 逻辑知识空间
    target_path TEXT NOT NULL, -- 空间目录内相对 Markdown 路径
    base_hash TEXT, -- 新文件为空，更新必须匹配当前版本
    content_hash TEXT NOT NULL, -- 候选正文完整 SHA256
    doc_id INTEGER NOT NULL REFERENCES doc(id), -- 同路径稳定文档元数据编号
    status TEXT NOT NULL CHECK(status IN ('STAGED','COMMITTED','REJECTED','CONFLICT','ERROR')), -- 只允许明确状态
    commit_hash TEXT, -- 实际生效的 Git 提交编号
    error_message TEXT, -- 脱敏失败分类或索引重试提示
    reason TEXT NOT NULL DEFAULT '', -- 新增：变更目的，供人工审阅
    risk TEXT NOT NULL DEFAULT 'LOW', -- 新增：风险等级 LOW/MEDIUM/HIGH
    operation TEXT NOT NULL DEFAULT 'WRITE', -- 新增：操作类型 WRITE/DELETE/CONFIG
    source_type TEXT NOT NULL DEFAULT 'TOOL', -- 新增：来源类型 TOOL/HUMAN/SYSTEM
    created_at TEXT NOT NULL DEFAULT(strftime('%Y-%m-%dT%H:%M:%fZ','now')), -- UTC 暂存创建时间
    updated_at TEXT NOT NULL DEFAULT(strftime('%Y-%m-%dT%H:%M:%fZ','now')) -- UTC 状态迁移时间
); -- 结束待审批记录表
CREATE TABLE IF NOT EXISTS index_task ( -- 第 7 周：持久化的重建或增量索引任务
    id TEXT PRIMARY KEY, -- 服务器生成任务编号
    user_id INTEGER NOT NULL REFERENCES user(id), -- 任务所有者
    space TEXT NOT NULL, -- 被处理的授权空间
    status TEXT NOT NULL CHECK(status IN ('running','done','error')), -- 运维可轮询的任务状态
    elapsed_ms INTEGER NOT NULL DEFAULT 0, -- 本轮已处理耗时
    result_json TEXT, -- 实际索引统计结果
    error TEXT, -- 脱敏错误摘要
    mode TEXT NOT NULL DEFAULT 'incremental', -- 新增：full 或 incremental
    vector INTEGER NOT NULL DEFAULT 1, -- 新增：是否同步向量索引
    phase TEXT NOT NULL DEFAULT '', -- 新增：当前执行阶段
    progress INTEGER NOT NULL DEFAULT 0, -- 新增：0 到 100 的进度
    note TEXT NOT NULL DEFAULT '', -- 新增：用户提交的备注
    retry_of TEXT, -- 新增：重试来源任务编号
    created_at TEXT NOT NULL DEFAULT(strftime('%Y-%m-%dT%H:%M:%fZ','now')), -- 接收时间
    updated_at TEXT NOT NULL DEFAULT(strftime('%Y-%m-%dT%H:%M:%fZ','now')) -- 最新进度时间
); -- 结束索引任务表
CREATE INDEX IF NOT EXISTS idx_staged_owner ON staged_ingest(user_id,created_at,id); -- 加速当前用户待审批列表
CREATE INDEX IF NOT EXISTS idx_index_task_owner ON index_task(user_id,created_at,id); -- 加速运维任务查询
CREATE INDEX IF NOT EXISTS idx_conversation_owner ON conversation(user_id,space,updated_at); -- 加速管理用户会话列表
CREATE INDEX IF NOT EXISTS idx_message_conversation ON conversation_message(conversation_id,id); -- 加速最近消息读取
CREATE INDEX IF NOT EXISTS idx_query_time ON query_log(user_id, created_at, id); -- 加速归属与时间过滤
CREATE INDEX IF NOT EXISTS idx_ingest_time ON ingest_log(user_id, created_at, id); -- 加速写入审计过滤
CREATE INDEX IF NOT EXISTS idx_persona_owner ON persona(user_id, deleted, id); -- 加速用户人设列表
CREATE INDEX IF NOT EXISTS idx_history_owner ON persona_history(user_id, persona_id, version); -- 加速用户历史查询
CREATE INDEX IF NOT EXISTS idx_action_owner ON action_log(user_id, persona_id, to_version); -- 加速用户审计查询
CREATE TABLE IF NOT EXISTS model_config ( -- 迁移：可管理的模型配置，真正驱动问答上游
    id TEXT PRIMARY KEY, -- 模型编号，允许字母数字与短横线
    user_id INTEGER NOT NULL REFERENCES user(id), -- 配置归属用户
    name TEXT NOT NULL, -- 展示名称
    provider TEXT NOT NULL DEFAULT '', -- 供应商说明
    base_url TEXT NOT NULL DEFAULT '', -- OpenAI 兼容基地址
    api_key TEXT NOT NULL DEFAULT '', -- 本机保存的上游密钥，接口只返回掩码
    model_name TEXT NOT NULL DEFAULT '', -- 上游真实模型名
    context_window INTEGER NOT NULL DEFAULT 8192, -- 上下文预算
    temperature REAL NOT NULL DEFAULT 0.3, -- 生成温度
    max_tokens INTEGER NOT NULL DEFAULT 2048, -- 最大输出
    timeout_seconds INTEGER NOT NULL DEFAULT 60, -- 请求超时
    purpose TEXT NOT NULL DEFAULT 'chat', -- chat/embedding/rerank
    enabled INTEGER NOT NULL DEFAULT 1, -- 是否启用
    is_default INTEGER NOT NULL DEFAULT 0, -- 是否默认问答模型
    status TEXT NOT NULL DEFAULT 'unknown', -- ok/error/unknown
    last_tested_at TEXT, -- 最近测试时间
    last_latency_ms INTEGER, -- 最近测试延迟
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')),
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now'))
); -- 结束模型配置表
CREATE TABLE IF NOT EXISTS document_meta ( -- 迁移：文档列表缓存，正文仍在 Markdown
    id TEXT PRIMARY KEY, -- 稳定文档编号：space 与 path 的摘要
    user_id INTEGER NOT NULL REFERENCES user(id),
    space TEXT NOT NULL,
    path TEXT NOT NULL,
    title TEXT NOT NULL DEFAULT '',
    tags_json TEXT NOT NULL DEFAULT '[]',
    status TEXT NOT NULL DEFAULT 'UNKNOWN', -- PENDING/INDEXED/FAILED/UNKNOWN
    size_bytes INTEGER NOT NULL DEFAULT 0,
    chunk_count INTEGER NOT NULL DEFAULT 0,
    content_hash TEXT NOT NULL DEFAULT '',
    commit_hash TEXT NOT NULL DEFAULT '',
    indexed_at TEXT,
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')),
    UNIQUE(user_id, space, path)
); -- 结束文档元数据表
CREATE TABLE IF NOT EXISTS document_favorite ( -- 迁移：文档收藏
    user_id INTEGER NOT NULL REFERENCES user(id),
    document_id TEXT NOT NULL,
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')),
    PRIMARY KEY(user_id, document_id)
); -- 结束收藏表
CREATE TABLE IF NOT EXISTS change_log ( -- 迁移：统一变更日志
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id INTEGER REFERENCES user(id),
    actor_type TEXT NOT NULL DEFAULT 'SYSTEM', -- HUMAN/AI/SYSTEM
    actor TEXT NOT NULL DEFAULT '', -- 展示名
    action TEXT NOT NULL,
    target TEXT NOT NULL DEFAULT '',
    result TEXT NOT NULL DEFAULT 'SUCCESS', -- SUCCESS/FAIL/PENDING
    commit_hash TEXT,
    type TEXT NOT NULL DEFAULT 'CONFIG', -- WRITE/APPROVE/INDEX/CONFIG/TOOL/SECURITY
    detail TEXT NOT NULL DEFAULT '',
    diff_json TEXT,
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')),
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now'))
); -- 结束变更日志表
CREATE TABLE IF NOT EXISTS app_setting ( -- 迁移：应用设置键值
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL DEFAULT '',
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now'))
); -- 结束设置表
CREATE TABLE IF NOT EXISTS tool ( -- 迁移：外部工具注册
    id TEXT PRIMARY KEY,
    user_id INTEGER NOT NULL REFERENCES user(id),
    name TEXT NOT NULL,
    kind TEXT NOT NULL DEFAULT 'MCP', -- MCP/HTTP
    endpoint TEXT NOT NULL DEFAULT '',
    description TEXT NOT NULL DEFAULT '',
    status TEXT NOT NULL DEFAULT 'connected', -- connected/paused/disconnected
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')),
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now'))
); -- 结束工具表
CREATE TABLE IF NOT EXISTS tool_capability ( -- 迁移：工具能力授权
    tool_id TEXT NOT NULL REFERENCES tool(id),
    capability TEXT NOT NULL, -- read/write/delete/sql/script/network
    enabled INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')),
    PRIMARY KEY(tool_id, capability)
); -- 结束工具能力表
CREATE TABLE IF NOT EXISTS tool_call ( -- 迁移：工具调用记录
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id INTEGER NOT NULL REFERENCES user(id),
    tool_id TEXT NOT NULL,
    capability TEXT NOT NULL DEFAULT '',
    target TEXT NOT NULL DEFAULT '',
    duration_ms INTEGER NOT NULL DEFAULT 0,
    result TEXT NOT NULL DEFAULT 'SUCCESS',
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now'))
); -- 结束工具调用表
CREATE TABLE IF NOT EXISTS tool_rule ( -- 内置工具规则文本，如 aice_boot
    tool TEXT PRIMARY KEY,
    content TEXT NOT NULL DEFAULT '',
    updated_by INTEGER,
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now'))
); -- 结束工具规则表
CREATE TABLE IF NOT EXISTS attachment ( -- 迁移：会话附件
    id TEXT PRIMARY KEY,
    user_id INTEGER NOT NULL REFERENCES user(id),
    conversation_id TEXT,
    filename TEXT NOT NULL,
    mime TEXT NOT NULL DEFAULT 'text/markdown',
    size INTEGER NOT NULL DEFAULT 0,
    content TEXT NOT NULL DEFAULT '',
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now'))
); -- 结束附件表
CREATE INDEX IF NOT EXISTS idx_model_owner ON model_config(user_id, is_default);
CREATE INDEX IF NOT EXISTS idx_document_owner ON document_meta(user_id, space, path);
CREATE INDEX IF NOT EXISTS idx_change_owner ON change_log(user_id, created_at, id);
CREATE INDEX IF NOT EXISTS idx_tool_owner ON tool(user_id, status);
CREATE INDEX IF NOT EXISTS idx_tool_call_owner ON tool_call(user_id, created_at, id);
