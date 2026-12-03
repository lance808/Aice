package com.aice.gateway.index; // 声明持久索引任务模块。

import com.aice.gateway.common.HttpException; // 复用统一的资源隐藏和服务错误响应。
import com.aice.gateway.ingest.MemoryCommitted; // 接收数据库已经提交后的记忆提交事件。
import com.aice.gateway.retrieve.CapabilityClient; // 所有索引操作通过受限内部客户端执行。
import com.fasterxml.jackson.core.JsonProcessingException; // 将结果编码问题转换为脱敏任务错误。
import com.fasterxml.jackson.core.type.TypeReference; // 保留嵌套结果映射类型。
import com.fasterxml.jackson.databind.ObjectMapper; // 沿用应用统一JSON契约。
import jakarta.annotation.PostConstruct; // 在任务服务对外可用前恢复遗留状态。
import jakarta.annotation.PreDestroy; // 容器关闭时停止唯一任务线程。
import java.sql.ResultSet; // 显式读取数据库任务字段。
import java.sql.SQLException; // 保留数据库字段读取失败语义。
import java.time.Instant; // 显式记录不依赖schema默认值的UTC时间。
import java.util.LinkedHashMap; // 任务响应允许结果和错误为空。
import java.util.List; // 返回本人任务列表及事件归属查询结果。
import java.util.Map; // 公开稳定任务响应与上游结果映射。
import java.util.UUID; // 为每个接受的任务分配不可预测编号。
import java.util.concurrent.ExecutorService; // 单线程队列保证全文和向量更新顺序。
import java.util.concurrent.Executors; // 创建唯一后台平台线程。
import java.util.concurrent.RejectedExecutionException; // 明确处理关闭期间排队失败。
import java.util.concurrent.TimeUnit; // 以毫秒记录耗时并有限等待关闭。
import org.slf4j.Logger; // 数据库错误持久化失败时保留无敏感细节日志。
import org.slf4j.LoggerFactory; // 创建当前服务的日志句柄。
import org.springframework.boot.context.event.ApplicationReadyEvent; // 服务就绪后预热向量索引。
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization; // 保证主代理schema初始化后才恢复任务。
import org.springframework.context.event.EventListener; // 同步监听提交事件以先持久接受任务。
import org.springframework.jdbc.core.JdbcTemplate; // 仅使用参数化SQL读写业务库。
import org.springframework.stereotype.Service; // 注册共享任务服务。
import org.springframework.transaction.PlatformTransactionManager; // 使用业务库的既有事务管理器。
import org.springframework.transaction.TransactionDefinition; // 独立提交任务以保证接受后确实落库。
import org.springframework.transaction.support.TransactionTemplate; // 任务接受使用短事务而不包含网络操作。

@Service // 手动任务和提交钩子共享唯一持久任务队列。
@DependsOnDatabaseInitialization // index_task由主代理schema创建且本服务不执行建表。
public class ReindexService { // 只负责持久接受、串行执行及本人任务状态读取。
    private static final Logger LOG = LoggerFactory.getLogger(ReindexService.class); // 日志只记录任务编号和固定分类。
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {}; // result_json固定为对象而非不受控文本。
    private final JdbcTemplate jdbc; // 保存应用共用数据源访问器。
    private final ObjectMapper json; // 使用共用结果编码配置。
    private final CapabilityClient capability; // 网络调用仅走固定内部路径。
    private final TransactionTemplate transactions; // 每个任务必须先在独立事务内提交。
    private final ExecutorService executor = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("aice-index-task-").factory()); // 所有用户与空间依次执行任务避免重排。
    private boolean closed; // 与同步接受方法一起阻止关闭后仍持久接受新任务。

    public ReindexService(JdbcTemplate jdbc, ObjectMapper json, CapabilityClient capability, PlatformTransactionManager manager) { // 构造只保存依赖而不启动任何索引操作。
        this.jdbc = jdbc; // 共享SQLite业务库。
        this.json = json; // 保持嵌套结果字段序列化一致。
        this.capability = capability; // 保存受限内部客户端。
        this.transactions = new TransactionTemplate(manager); // 任务落库使用独立短事务。
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW); // 即使调用者在事务内也在排队前确认任务已提交。
    } // 结束依赖初始化。

    @PostConstruct // 数据库初始化完成后且服务接受请求之前执行恢复。
    public void recoverRunning() { // 重启只标记中断任务而不自动重放旧索引操作。
        jdbc.update("UPDATE index_task SET status='error',error=?,updated_at=? WHERE status='running'", "服务重启，请重试", Instant.now().toString()); // 保留已有耗时和结果且显式提示人工重试。
    } // 结束启动状态恢复。

    @EventListener(ApplicationReadyEvent.class) // 就绪后后台对账一次向量索引，避免问答只能拒答。
    public void warmVectorIndex() { // 只做增量对账，未变化文档不会重新嵌入。
        Thread.ofVirtual().name("aice-vector-warmup").start(() -> { // 独立虚拟线程不占用索引任务队列。
            try { // 模型或依赖不可用时保持全文检索可用。
                Thread.sleep(5000); // 等待能力服务完成冷启动再请求。
                capability.post("/sync", java.util.Map.of()); // 省略空间表示对账所有白名单空间。
                LOG.debug("向量索引预热完成"); // 只记录固定文本。
            } catch (InterruptedException error) { // 应用停止时保留中断语义。
                Thread.currentThread().interrupt(); // 不吞掉关闭信号。
            } catch (RuntimeException error) { // 超时或依赖缺失不影响网关运行。
                LOG.debug("向量索引预热失败，后续可在设置中重建"); // 不输出内部地址或凭证。
            } // 异常处理结束。
        }); // 预热线程启动结束。
    } // 结束向量索引预热。

    public synchronized Map<String, Object> start(long userId, String space, boolean full) { // 外部控制器须先以可信身份授权非空的单个空间。
        return start(userId, space, full, true, "", null); // 兼容旧调用，默认同步向量且无备注
    } // 结束持久任务接受。

    public synchronized Map<String, Object> start(long userId, String space, boolean full, Boolean vector, String note, String retryOf) { // 扩展入口承载方式、向量、备注与重试来源
        if (userId <= 0 || space == null || space.isBlank() || !space.equals(space.strip())) { // 绝不让空空间扩大为所有空间重建。
            throw new HttpException(400, 40081, "索引任务必须指定用户和非空空间"); // 参数错误在创建记录前失败。
        } // 结束最小任务输入验证。
        String safeNote = note == null ? "" : note.trim(); // 备注只保留单行有界文本
        if (safeNote.length() > 200) { // 防止备注无限增长
            throw new HttpException(400, 40081, "备注最多200字"); // 明确参数错误
        } // 备注长度检查结束
        boolean syncVector = vector == null || vector; // 省略时默认同步向量
        if (closed) { // 与关闭方法共用实例锁避免停机时接受后无人执行。
            throw new HttpException(503, 50381, "索引任务服务正在关闭，请重试"); // 没有持久任务时同步通知调用方重试。
        } // 结束关闭状态检查。
        String id = UUID.randomUUID().toString(); // 每次显式重试都产生新的可审计任务。
        String now = Instant.now().toString(); // 接受时即写入创建和更新时间。
        String mode = full ? "full" : "incremental"; // 任务方式用于重试时恢复原始参数
        transactions.executeWithoutResult(transaction -> { // 事务只包含任务记录插入而不执行慢网络调用。
            jdbc.update("INSERT INTO index_task(id,user_id,space,status,elapsed_ms,result_json,error,mode,vector,phase,progress,note,retry_of,created_at,updated_at) VALUES(?,?,?,'running',0,NULL,NULL,?,?,'queued',5,?,?,?,?)",
                    id, userId, space, mode, syncVector ? 1 : 0, safeNote, retryOf, now, now); // 插入失败原样抛出使提交者保留索引重试标记。
        }); // 事务成功提交后才允许进入后台队列。
        try { // 排队失败需要终结刚刚持久接受的任务。
            executor.execute(() -> execute(id, space, full, syncVector)); // 唯一后台线程按接受顺序处理全文和向量索引。
        } catch (RejectedExecutionException error) { // 关闭或线程池拒绝不能留下静默running任务。
            fail(id, 0, "索引任务未能排队，请重试"); // 将已持久任务明确更新为可查询错误。
            throw new HttpException(503, 50381, "索引任务未能排队，请重试"); // 同步事件监听器失败让提交者保留重试标记。
        } // 结束后台排队错误处理。
        return Map.of("id", id, "status", "running", "space", space, "mode", mode, "vector", syncVector, "phase", "queued", "progress", 5); // 接受响应包含排队位置
    } // 结束持久任务接受。

    @EventListener // 必须同步监听而不能使用异步注解绕过持久接受保证。
    public void committed(MemoryCommitted event) { // 事件中没有用户编号因此必须查询已提交的可信归属。
        List<Long> owners = jdbc.queryForList("SELECT user_id FROM staged_ingest WHERE space=? AND target_path=? AND status='COMMITTED' ORDER BY updated_at DESC,rowid DESC LIMIT 1", Long.class, event.space(), event.targetPath()); // 提交者在发布事件前已经提交业务数据库。
        if (owners.isEmpty()) { // 没有可信来源时不能猜测任务用户或丢弃失败。
            throw new IllegalStateException("提交事件缺少已提交归属"); // 同步异常使提交者保留INDEX_RETRY_REQUIRED。
        } // 结束事件归属验证。
        start(owners.getFirst(), event.space(), false); // 返回事件前已经持久接受增量任务。
    } // 结束提交事件钩子。

    public Map<String, Object> get(long userId, String id) { // 任意任务编号读取都限制到当前可信用户。
        List<Map<String, Object>> rows = jdbc.query("SELECT * FROM index_task WHERE id=? AND user_id=?", (row, position) -> task(row), id, userId); // 不先查询其他用户数据再判断归属。
        if (rows.isEmpty()) { // 缺失和越权任务具有同一外部语义。
            throw new HttpException(404, 40481, "索引任务不存在"); // 不泄露任务编号是否有效。
        } // 结束本人任务存在性检查。
        return rows.getFirst(); // 返回持久状态而非内存Future快照。
    } // 结束本人任务查询。

    public List<Map<String, Object>> list(long userId) { // 列表只包含本人接受的任务。
        return jdbc.query("SELECT * FROM index_task WHERE user_id=? ORDER BY created_at DESC,rowid DESC LIMIT 500", (row, position) -> task(row), userId); // 设置数量上限避免无限读取历史任务。
    } // 结束本人任务列表。

    public Map<String, Object> cancel(long userId, String id) { // 只允许取消尚未开始执行的排队任务
        Map<String, Object> task = get(userId, id); // 先校验归属
        if (!"running".equals(String.valueOf(task.get("status")))) { // 已结束任务不可取消
            throw new HttpException(409, 40981, "任务已结束，无法取消"); // 明确状态冲突
        } // 状态检查结束
        if (!"queued".equals(String.valueOf(task.get("phase")))) { // 已经开始调用能力服务的任务不能安全取消
            throw new HttpException(409, 40981, "任务已经开始执行，无法取消"); // 保持索引一致性
        } // 阶段检查结束
        int changed = jdbc.update("UPDATE index_task SET status='error',phase='cancelled',progress=0,error='已取消',elapsed_ms=0,updated_at=? WHERE id=? AND user_id=? AND status='running' AND phase='queued'", Instant.now().toString(), id, userId); // 只终结仍在排队的本人任务
        if (changed != 1) { // 并发取消或已开始执行
            throw new HttpException(409, 40981, "任务已经开始执行，无法取消"); // 不覆盖正在运行的索引
        } // 更新结果检查结束
        return get(userId, id); // 返回最新状态
    } // 任务取消结束

    public Map<String, Object> retry(long userId, String id) { // 失败任务按原参数重新排队
        Map<String, Object> task = get(userId, id); // 先校验归属
        if (!"error".equals(String.valueOf(task.get("status")))) { // 只有失败任务可重试
            throw new HttpException(409, 40981, "只有失败任务可以重试"); // 避免重复执行成功任务
        } // 状态检查结束
        String space = String.valueOf(task.get("space")); // 恢复原空间
        boolean full = "full".equals(String.valueOf(task.get("mode"))); // 恢复原方式
        boolean vector = !Boolean.FALSE.equals(task.get("vector")); // 恢复向量开关
        String note = task.get("note") == null ? "" : String.valueOf(task.get("note")); // 保留原备注
        return start(userId, space, full, vector, note, id); // 新任务记录重试来源
    } // 任务重试结束

    private void execute(String id, String space, boolean full, boolean syncVector) { // 此方法只在唯一后台线程内执行。
        long started = System.nanoTime(); // 耗时使用单调时钟且不受系统校时影响。
        Map<String, Object> result = new LinkedHashMap<>(); // 完整重建失败时可保留已完成阶段统计。
        try { // 网络、编码和状态更新失败都必须成为可查询错误。
            if (!active(id)) { // 排队期间被取消的任务不再执行
                return; // 状态已由取消接口终结
            } // 取消检查结束
            if (full) { // 完整重建先刷新全文再以新清单同步向量。
                updatePhase(id, "reindex", 25); // 进入全文重建阶段
                result.put("reindex", capability.post("/reindex", Map.of("space", space))); // 永远传单个已经授权的空间。
                if (!active(id)) { // 阶段之间允许用户取消
                    return; // 不再发起后续向量同步
                } // 取消检查结束
                if (syncVector) { // 用户明确关闭向量同步时只重建全文
                    updatePhase(id, "vector", 65); // 进入向量同步阶段
                    result.put("sync", capability.post("/sync", Map.of("space", space))); // 第二阶段失败不会宣称完整任务成功。
                } // 向量同步开关结束
            } else { // 默认增量由能力端维护全文原子替换及向量对账。
                updatePhase(id, "incremental", 40); // 进入增量处理阶段
                result.putAll(capability.post("/incremental", Map.of("space", space, "vector", syncVector))); // 保留能力端原始增量统计字段。
            } // 结束任务类型路由。
            if (!active(id)) { // 最后一个阶段期间被取消
                return; // 不覆盖取消状态
            } // 取消检查结束
            jdbc.update("UPDATE index_task SET status='done',phase='done',progress=100,elapsed_ms=?,result_json=?,error=NULL,updated_at=? WHERE id=? AND status='running'", elapsed(started), json.writeValueAsString(result), Instant.now().toString(), id); // 仅在全部阶段成功后持久完成状态。
        } catch (Exception error) { // 后台失败不得再抛给已成功提交的原文审批。
            try { // 失败也保留完整重建已经成功阶段的统计。
                String encoded = result.isEmpty() ? null : json.writeValueAsString(result); // 空失败结果保持null而非伪造成功映射。
                jdbc.update("UPDATE index_task SET status='error',phase='failed',progress=0,elapsed_ms=?,result_json=?,error=?,updated_at=? WHERE id=? AND status='running'", elapsed(started), encoded, safeError(error), Instant.now().toString(), id); // 仅保存固定脱敏错误和已知结果。
            } catch (Exception persistenceError) { // 数据库不可写时不能伪装错误状态已经落库。
                LOG.error("索引任务失败状态待持久化，taskId={}", id); // 不输出异常正文、内部地址或凭证。
            } // 结束错误状态持久化保护。
        } // 结束后台任务失败处理。
    } // 结束后台任务执行。

    private void updatePhase(String id, String phase, int progress) { // 只更新仍在运行的任务阶段
        jdbc.update("UPDATE index_task SET phase=?,progress=?,updated_at=? WHERE id=? AND status='running'", phase, progress, Instant.now().toString(), id); // 已取消任务不覆盖状态
    } // 阶段更新结束

    private boolean active(String id) { // 阶段之间复核任务是否仍可执行
        return !jdbc.queryForList("SELECT 1 FROM index_task WHERE id=? AND status='running'", Integer.class, id).isEmpty(); // 取消或结束时返回false
    } // 活动状态检查结束

    private void fail(String id, long elapsedMs, String message) { // 排队拒绝发生在同步接受路径中需明确更新状态。
        jdbc.update("UPDATE index_task SET status='error',elapsed_ms=?,error=?,updated_at=? WHERE id=? AND status='running'", elapsedMs, message, Instant.now().toString(), id); // 此处数据库失败继续向事件调用方抛出。
    } // 结束同步接受失败终结。

    private Map<String, Object> task(ResultSet row) throws SQLException { // 公共字段显式映射避免泄露内部用户编号。
        Map<String, Object> value = new LinkedHashMap<>(); // 结果与错误允许为null。
        value.put("id", row.getString("id")); // 返回服务器生成的稳定任务编号。
        value.put("space", row.getString("space")); // 返回此任务固定的单个逻辑空间。
        value.put("status", row.getString("status")); // 状态契约固定为小写running、done或error。
        value.put("mode", row.getString("mode")); // full 或 incremental
        value.put("vector", row.getInt("vector") == 1); // 是否同步向量索引
        value.put("phase", row.getString("phase")); // 当前阶段：queued/reindex/vector/incremental/done/failed/cancelled
        value.put("progress", row.getInt("progress")); // 0 到 100 的进度
        value.put("note", row.getString("note")); // 用户提交的备注
        value.put("retryOf", row.getString("retry_of")); // 重试来源任务编号
        value.put("elapsedMs", row.getLong("elapsed_ms")); // 公共响应使用约定驼峰耗时字段。
        value.put("error", row.getString("error")); // 只暴露本服务生成的脱敏失败原因。
        value.put("result", decodeResult(row.getString("result_json"))); // 对外结果是映射而非JSON字符串。
        value.put("createdAt", row.getString("created_at")); // 提供任务接受时间用于审计和排序。
        value.put("updatedAt", row.getString("updated_at")); // 提供最近状态更新的UTC时间。
        return value; // 无需保留内存任务对象即可恢复查询。
    } // 结束任务公共字段映射。

    private Map<String, Object> decodeResult(String encoded) { // 空任务结果与实际成功统计严格区分。
        if (encoded == null) { // 运行中或尚未完成任何阶段时没有结果。
            return null; // 不将未执行伪装成空成功对象。
        } // 结束空结果检查。
        try { // 损坏持久结果必须明确返回可操作错误。
            return json.readValue(encoded, OBJECT); // 嵌套统计对象恢复为公共映射。
        } catch (JsonProcessingException error) { // 不向客户端回显数据库里的异常文本。
            throw new HttpException(500, 50081, "索引任务结果无法读取"); // 保持统一错误外壳。
        } // 结束结果解码异常处理。
    } // 结束持久结果解码。

    private static long elapsed(long started) { // 单调纳秒耗时转换成非负整数毫秒。
        return Math.max(0, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)); // 数据库与接口共用同一个毫秒统计。
    } // 结束耗时计算。

    private static String safeError(Exception error) { // 原始异常可能含凭证、URL或用户正文因此不保存消息。
        if (error instanceof HttpException failure && failure.getStatus() == 504) { // 已知超时类别允许提供明确恢复建议。
            return "索引能力服务请求超时，请重试"; // 固定文本不包含任何上游内容。
        } // 结束超时分类。
        if (error instanceof HttpException failure && failure.getStatus() == 503) { // 未配置或暂时不可用保持可重试提示。
            return "索引能力服务暂不可用，请重试"; // 不泄露内部服务地址或配置。
        } // 结束不可用分类。
        return "索引任务执行失败，请重试"; // 其他失败统一脱敏且保持任务可见。
    } // 结束错误脱敏。

    @PreDestroy // 应用停止时不重新接受任务也不自动重放。
    public void close() { // 已入队任务获得有限时间完成持久终结。
        synchronized (this) { // 与start的接受和排队整体互斥。
            closed = true; // 此后同步拒绝新接受任务。
            executor.shutdown(); // 保留已经接受的串行队列。
        } // 释放接受锁后等待后台执行避免锁死。
        try { // 单次完整任务有两次能力调用需要有限排空时间。
            if (!executor.awaitTermination(65, TimeUnit.SECONDS)) { // 关闭不应无限等待不可用上游。
                executor.shutdownNow(); // 未执行任务保留running并在下次启动标记错误。
            } // 结束关闭等待截止处理。
        } catch (InterruptedException error) { // 容器取消关闭等待时保留中断信号。
            executor.shutdownNow(); // 停止等待中的任务但不自动重放。
            Thread.currentThread().interrupt(); // 恢复线程中断状态。
        } // 结束关闭异常处理。
    } // 结束服务生命周期清理。
} // 结束持久索引任务服务。
