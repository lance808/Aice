package com.aice.gateway.ingest; // 声明文档元数据与暂存状态持久化组件
import com.aice.gateway.common.HttpException; // 表达归属隐藏和状态冲突
import java.util.List; // 返回当前用户的暂存列表
import java.util.Map; // 返回审批统计与文档对象
import org.springframework.jdbc.core.JdbcTemplate; // 使用参数化SQL读写既有业务库
import org.springframework.jdbc.core.RowMapper; // 明确数据库记录转换契约
import org.springframework.stereotype.Service; // 注册元数据服务
import org.springframework.transaction.support.TransactionTemplate; // 在Git外部完成短数据库事务
@Service // 不在数据库事务中执行慢Git命令
public class DocumentService { // 所有编号和归属读取都依赖数据库而非JSON
    private final JdbcTemplate jdbc; // 保存共享数据库访问器
    private final TransactionTemplate transactions; // 保证暂存和文档元数据变更原子
    private final RowMapper<StagedIngest> mapper = (row, index) -> new StagedIngest(row.getString("id"), row.getLong("user_id"), row.getObject("key_id") == null ? null : row.getLong("key_id"), row.getString("client_id"), row.getString("space"), row.getString("target_path"), row.getString("base_hash"), row.getString("content_hash"), row.getLong("doc_id"), row.getString("status"), row.getString("commit_hash"), row.getString("error_message"), row.getString("reason"), row.getString("risk"), row.getString("operation"), row.getString("source_type"), row.getString("created_at"), row.getString("updated_at")); // 所有元数据显式映射且保留可空字段
    public DocumentService(JdbcTemplate jdbc, org.springframework.transaction.PlatformTransactionManager manager) { // 注入既有JDBC和事务管理器
        this.jdbc = jdbc; // 共享应用SQLite配置
        this.transactions = new TransactionTemplate(manager); // 只在本服务执行必要短事务
    } // 结束构造
    public synchronized StagedIngest stage(String id, long user, Long key, String client, String space, String target, String base, String hash, String reason, String risk, String operation, String sourceType, java.util.function.Consumer<StagedIngest> persist) { // JVM内串行接收避免SQLite读写升级互相锁定
        return transactions.execute(transaction -> { // 文件原子落盘失败时回滚全部元数据
            jdbc.update("INSERT INTO doc(user_id,space,target_path,content_hash,status) VALUES(?,?,?,?,?) ON CONFLICT(user_id,space,target_path) DO NOTHING", user, space, target, hash, "STAGED"); // 同一路径拥有稳定文档编号且不提前覆盖已提交摘要
            Long doc = jdbc.queryForObject("SELECT id FROM doc WHERE user_id=? AND space=? AND target_path=?", Long.class, user, space, target); // 以数据库唯一约束找到稳定编号
            jdbc.update("INSERT INTO staged_ingest(id,user_id,key_id,client_id,space,target_path,base_hash,content_hash,doc_id,status,reason,risk,operation,source_type) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)", id, user, key, client, space, target, base, hash, doc, "STAGED", reason == null ? "" : reason, risk == null ? "LOW" : risk, operation == null ? "WRITE" : operation, sourceType == null ? "TOOL" : sourceType); // 只保存元数据不保存正文
            StagedIngest row = owned(id, user); // 读取数据库生成的时间戳
            persist.accept(row); // 在数据库提交之前先确保完整正文已落盘
            return row; // 返回数据库绑定记录
        }); // 结束暂存事务
    } // 结束暂存持久化
    public Long duplicate(long user, String space, String target, String hash) { // 去重只在同一实际目标已提交时成立
        List<Long> ids = jdbc.queryForList("SELECT id FROM doc WHERE user_id=? AND space=? AND target_path=? AND content_hash=? AND status='COMMITTED'", Long.class, user, space, target, hash); // 不跨路径复用文档编号
        return ids.isEmpty() ? null : ids.getFirst(); // 不存在已提交相同正文则继续正常暂存
    } // 结束已提交去重查询
    public StagedIngest owned(String id, long user) { // 跨用户资源始终隐藏为不存在
        List<StagedIngest> rows = jdbc.query("SELECT * FROM staged_ingest WHERE id=? AND user_id=?", mapper, id, user); // 不先按编号读取其他用户记录
        if (rows.isEmpty()) { // 缺失和越权采用相同响应
            throw new HttpException(404, 40471, "暂存记录不存在"); // 不泄露编号是否有效
        } // 结束归属检查
        return rows.getFirst(); // 返回当前用户可信元数据
    } // 结束所有权查询
    public List<StagedIngest> list(long user) { // 当前用户可查看自己的全部审阅结果
        return jdbc.query("SELECT * FROM staged_ingest WHERE user_id=? ORDER BY created_at DESC,id DESC LIMIT 500", mapper, user); // 按归属限制列表并设置上限
    } // 结束暂存列表
    public List<StagedIngest> listByKey(long user, Long keyId) { // 外部 AI 只能看到同一把 Key 提交的记录
        List<StagedIngest> rows = jdbc.query("SELECT * FROM staged_ingest WHERE user_id=? ORDER BY created_at DESC,id DESC LIMIT 500", mapper, user); // 先按用户读取全部归属
        return keyId == null ? rows : rows.stream().filter(row -> java.util.Objects.equals(row.keyId(), keyId)).toList(); // 非 Key 身份保持管理视图
    } // 结束按 Key 过滤的暂存列表
    public StagedIngest ownedByKey(String id, long user, Long keyId) { // 不暴露其他工具提交的正文与元数据
        StagedIngest row = owned(id, user); // 先执行用户归属检查
        if (keyId != null && !java.util.Objects.equals(row.keyId(), keyId)) { // Key 只能读取自己提交的记录
            throw new HttpException(404, 40471, "暂存记录不存在"); // 与真正缺失保持相同响应
        } // Key 归属检查结束
        return row; // 返回脱敏视图所需的可信元数据
    } // 结束按 Key 归属查询
    public void requireStaged(StagedIngest row) { // 禁止已经终结的任务再次审批或拒绝
        if (!row.status().equals("STAGED")) { // 所有终结状态不可自动重试原始写入
            throw new HttpException(409, 40971, "暂存状态不允许此操作"); // 非法流转明确返回冲突
        } // 结束状态检查
    } // 结束状态机前置验证
    public synchronized void finish(StagedIngest row, String status, String commit, String error) { // 由单提交者调用终结状态变更
        transactions.executeWithoutResult(transaction -> { // 文档与暂存状态同步提交
            int changed = jdbc.update("UPDATE staged_ingest SET status=?,commit_hash=?,error_message=?,updated_at=strftime('%Y-%m-%dT%H:%M:%fZ','now') WHERE id=? AND user_id=? AND status='STAGED'", status, commit, error, row.id(), row.userId()); // 比较并交换阻止状态覆盖
            if (changed != 1) { // 并发终结或非法状态必须可见
                throw new HttpException(409, 40971, "暂存状态不允许此操作"); // 不吞掉非法流转
            } // 结束原子迁移结果检查
            if (status.equals("COMMITTED")) { // 只有Git已成功才更新文档真相摘要
                jdbc.update("UPDATE doc SET content_hash=?,status='COMMITTED',updated_at=strftime('%Y-%m-%dT%H:%M:%fZ','now') WHERE id=? AND user_id=?", row.contentHash(), row.docId(), row.userId()); // 暂存和冲突不可篡改已提交文档摘要
            } // 结束提交文档同步
        }); // 结束状态事务
    } // 结束终结状态持久化
    public synchronized void note(String id, String message) { // 提交成功后索引故障仅保存可重试提示
        jdbc.update("UPDATE staged_ingest SET error_message=?,updated_at=strftime('%Y-%m-%dT%H:%M:%fZ','now') WHERE id=? AND status='COMMITTED'", message, id); // 不改变Git已成功的COMMITTED状态
    } // 结束提交后提示更新
    public void noteReason(String id, long user, String reason) { // 拒绝原因随任务保留供审计与日志
        jdbc.update("UPDATE staged_ingest SET reason=?,updated_at=strftime('%Y-%m-%dT%H:%M:%fZ','now') WHERE id=? AND user_id=? AND status='STAGED'", reason == null ? "" : reason, id, user);
    } // 结束拒绝原因更新
    public Map<String, Object> pendingStats(long user) { // 审批页顶部统计
        Map<String, Object> row = jdbc.queryForMap("SELECT SUM(CASE WHEN status='STAGED' THEN 1 ELSE 0 END) AS pending, SUM(CASE WHEN status='COMMITTED' AND date(updated_at)=date('now') THEN 1 ELSE 0 END) AS today_approved, AVG(CASE WHEN status='COMMITTED' THEN (julianday(updated_at)-julianday(created_at))*86400000 END) AS avg_handle FROM staged_ingest WHERE user_id=?", user);
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("pending", number(row.get("pending")));
        result.put("todayApproved", number(row.get("today_approved")));
        result.put("avgHandleMs", Math.round(row.get("avg_handle") instanceof Number n ? n.doubleValue() : 0));
        result.put("blocked", 0);
        return result;
    } // 结束审批统计
    private static long number(Object value) { // 数据库聚合可能返回空值
        return value instanceof Number number ? number.longValue() : 0L;
    } // 结束数值兼容
} // 结束数据库元数据服务
