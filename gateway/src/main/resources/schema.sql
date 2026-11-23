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
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')), -- 创建时间
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')) -- 生命周期变更时间
); -- 结束 Key 表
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
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')), -- 创建时间
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')) -- 最新成功回合时间
); -- 结束会话表
CREATE TABLE IF NOT EXISTS conversation_message ( -- 成功完整回合的原始用户与助手消息
    id INTEGER PRIMARY KEY AUTOINCREMENT, -- 稳定消息顺序编号
    conversation_id TEXT NOT NULL REFERENCES conversation(id), -- 归属会话
    role TEXT NOT NULL CHECK (role IN ('user','assistant')), -- 不允许客户端提升为系统消息
    content TEXT NOT NULL, -- 最终通过引用校验的正文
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
