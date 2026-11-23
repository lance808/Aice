package com.aice.gateway.audit; // 查询和写入审计所属模块
import jakarta.annotation.PreDestroy; // 在容器关闭时等待日志写完
import java.time.Instant; // 校验查询时间范围
import java.util.List; // 返回审计记录列表
import java.util.Map; // 表达数据库查询结果
import java.util.concurrent.CompletableFuture; // 向测试和调用方暴露异步完成状态
import java.util.concurrent.ExecutorService; // 管理不阻塞主链路的审计线程
import java.util.concurrent.Executors; // 创建串行日志工作线程
import java.util.concurrent.TimeUnit; // 设置关闭等待时间
import java.util.concurrent.atomic.AtomicLong; // 记录可观测的审计写入失败次数
import org.slf4j.Logger; // 输出无凭证的错误摘要
import org.slf4j.LoggerFactory; // 创建审计日志句柄
import org.springframework.jdbc.core.JdbcTemplate; // 使用真实业务库写入审计
import org.springframework.stereotype.Service; // 注册审计服务
@Service // 提供查询和写入统一审计入口
public class AuditService { // 独立线程串行落库，避免主链路等待 SQLite 写锁
    private static final Logger LOG = LoggerFactory.getLogger(AuditService.class); // 不打印请求体和认证头
    private final JdbcTemplate jdbc; // 保存参数化数据库访问器
    private final ExecutorService executor = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("aice-audit-").factory()); // 单写者保持日志顺序
    private final AtomicLong failures = new AtomicLong(); // 异步失败必须可监测
    public AuditService(JdbcTemplate jdbc) { // 注入容器共享的数据访问组件
        this.jdbc = jdbc; // 保存 JDBC 模板
    } // 结束构造器
    public CompletableFuture<Void> recordQuery(long userId, Long keyId, String space, String operation, int status, long durationMs, int hitCount) { // 记录检索或问答调用
        return record("query_log", userId, keyId, space, operation, status, durationMs, hitCount); // 统一异步写入实现
    } // 结束查询日志入口
    public CompletableFuture<Void> recordChat(long userId, Long keyId, String space, int status, long durationMs, List<?> citations) { // 问答结束后把实际引用映射与统计同一行落库
        List<?> safe = citations == null ? List.of() : List.copyOf(citations); // 固定异步提交时引用快照
        return CompletableFuture.runAsync(() -> { // 不阻塞 SSE 最终事件发送
            try { // 引用序列化失败也进入可观察审计错误
                String encoded = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(safe); // 引用仅包含公开定位字段
                jdbc.update("INSERT INTO query_log(user_id,key_id,space,operation,status,duration_ms,hit_count,citations_json) VALUES (?,?,?,'chat',?,?,?,?)", userId, keyId, space, status, Math.max(0, durationMs), safe.size(), encoded); // 审计与引用使用一次原子 SQL
            } catch (com.fasterxml.jackson.core.JsonProcessingException error) { // 不泄露引用正文或配置
                throw new IllegalStateException("引用审计序列化失败"); // future 保持失败语义
            } // 结束序列化错误处理
        }, executor).whenComplete((result, error) -> { // 与其他审计保持同样可观测性
            if (error != null) { // 任何落库错误都需要运维信号
                failures.incrementAndGet(); // 累加失败次数
                LOG.error("引用审计写入失败，累计失败次数={}", failures.get()); // 不输出认证头或 SQL 参数
            } // 结束失败统计
        }); // 返回可等待完成的异步结果
    } // 结束问答审计入口
    public CompletableFuture<Void> recordIngest(long userId, Long keyId, String space, String operation, int status, long durationMs, int hitCount) { // 记录暂存、审批和索引调用
        return record("ingest_log", userId, keyId, space, operation, status, durationMs, hitCount); // 统一异步写入实现
    } // 结束写入日志入口
    private CompletableFuture<Void> record(String table, long userId, Long keyId, String space, String operation, int status, long durationMs, int hitCount) { // 表名仅由内部固定常量提供
        return CompletableFuture.runAsync(() -> { // 调用方获得 future 后立即继续处理响应
            jdbc.update("INSERT INTO " + table + " (user_id,key_id,space,operation,status,duration_ms,hit_count) VALUES (?,?,?,?,?,?,?)", userId, keyId, space, operation, status, Math.max(0, durationMs), Math.max(0, hitCount)); // 仅保存标识、状态和统计，不保存凭证明文
        }, executor).whenComplete((result, error) -> { // 异步错误不影响已完成的业务请求
            if (error != null) { // 写入失败时保留可观测信号
                failures.incrementAndGet(); // 增加失败计数
                LOG.error("审计写入失败，累计失败次数={}", failures.get()); // 不打印可能带敏感参数的 SQL 异常
            } // 结束错误观察
        }); // 返回原失败语义以便验收明确失败
    } // 结束通用异步落库
    public List<Map<String, Object>> query(long userId, boolean ingest, String from, String to) { // 按当前用户和时间查询最近审计
        String start = from == null ? "0001-01-01T00:00:00Z" : parseTime(from); // 将输入规范为可比较的 UTC 时间
        String end = to == null ? "9999-12-31T23:59:59Z" : parseTime(to); // 空结束时间覆盖未来范围
        if (Instant.parse(start).isAfter(Instant.parse(end))) { // 拒绝反向时间区间
            throw new IllegalArgumentException("from不能晚于to"); // 由统一处理器返回参数错误
        } // 结束范围验证
        String table = ingest ? "ingest_log" : "query_log"; // 表名来自内部布尔枚举选择
        return jdbc.queryForList("SELECT id,key_id,space,operation,status,duration_ms,hit_count,created_at" + (ingest ? "" : ",citations_json") + " FROM " + table + " WHERE user_id=? AND julianday(created_at)>=julianday(?) AND julianday(created_at)<=julianday(?) ORDER BY id DESC LIMIT 500", userId, start, end); // 用日期函数避免小数秒字符串排序的歧义
    } // 结束审计查询
    private String parseTime(String value) { // 将时间解析异常转换成统一参数错误
        try { // 仅接受带时区的 ISO 时间
            return Instant.parse(value).toString(); // 规范化为 UTC
        } catch (java.time.format.DateTimeParseException error) { // 不把无效时间当作服务器异常
            throw new IllegalArgumentException("时间参数必须为ISO-8601 UTC格式"); // 统一映射为 HTTP 400
        } // 结束时间解析错误处理
    } // 结束时间规范化
    public long failureCount() { // 供健康和运维监测日志故障
        return failures.get(); // 返回原子计数
    } // 结束计数读取
    @PreDestroy // 容器退出时优先完成已接受的审计工作
    public void close() { // 关闭后台线程避免 JVM 残留
        executor.shutdown(); // 不再接受新日志
        try { // 等待已提交日志完成
            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) { // 防止异常数据库无限拖延关闭
                executor.shutdownNow(); // 中止长时间阻塞的写入
            } // 结束超时处理
        } catch (InterruptedException error) { // 收到关闭中断时立即返回
            executor.shutdownNow(); // 停止工作线程
            Thread.currentThread().interrupt(); // 保留中断状态
        } // 结束等待异常处理
    } // 结束关闭回调
} // 结束审计服务
