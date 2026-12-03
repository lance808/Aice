package com.aice.gateway.chat; // 声明受用户、空间及密钥共同约束的会话模块

import com.aice.gateway.common.HttpException; // 复用统一资源、冲突与参数异常
import java.util.ArrayList; // 构建有界历史与确定性摘录
import java.util.List; // 表达按时间排序的历史消息
import java.util.Map; // 返回管理接口的数据库元数据
import java.util.Objects; // 严格比较可空密钥编号
import java.util.UUID; // 生成不可预测的会话标识
import java.util.concurrent.ConcurrentHashMap; // 安全维护仍在使用的会话租约
import java.util.concurrent.Semaphore; // 允许准备线程与虚拟工作线程跨线程交接租约
import java.util.concurrent.TimeUnit; // 为租约竞争设置两秒上限
import java.util.concurrent.atomic.AtomicBoolean; // 保证租约只被释放一次
import org.springframework.beans.factory.annotation.Value; // 读取最近历史轮数配置
import org.springframework.jdbc.core.JdbcTemplate; // 使用已有业务数据库与参数化查询
import org.springframework.stereotype.Service; // 注册会话业务组件
import org.springframework.transaction.PlatformTransactionManager; // 复用网关统一事务管理器
import org.springframework.transaction.support.TransactionTemplate; // 将写事务严格限定在本地数据库操作

@Service // 会话服务不创建数据库表且不跨网络持有事务
public class ConversationService { // 通过内存租约与数据库版本比较避免同会话覆盖
    public record Message(String role, String content) {} // 内部历史只允许角色与内容两个公共字段
    private record State(String id, long userId, String space, Long keyId, String summary, long version) {} // 保存准备时读取的可信归属和版本
    private record Stored(long id, String role, String content) {} // 保留消息主键供压缩时精确删除
    private static final int MAX_HISTORY_CHARS = 24000; // 限制每次传给上游的原始历史字符预算
    private static final int MAX_SUMMARY_CHARS = 6000; // 为确定性历史摘录设置固定上限
    private static final java.util.regex.Pattern CONVERSATION_ID = java.util.regex.Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"); // 只接受标准 UUID 作为可重建的会话编号
    private final JdbcTemplate jdbc; // 保存共享参数化数据库入口
    private final TransactionTemplate transactions; // 仅用于追加和历史压缩的短事务
    private final int messageLimit; // 最近轮数转换成消息数后保持有界
    private final ConcurrentHashMap<String, Slot> leases = new ConcurrentHashMap<>(); // 请求结束后移除空闲租约避免会话数造成内存泄漏

    private static final class Slot { // 引用计数只在对应映射的原子计算中修改
        private final Semaphore permit = new Semaphore(1, true); // 公平信号量保证完整一轮独占同会话
        private int references; // 同时记录租约拥有者与等待者
    } // 租约槽定义结束

    public final class Prepared implements AutoCloseable { // 可跨线程转交但只能完成一次的会话租约
        private final State state; // 固定准备时的归属与CAS版本
        private final List<Message> history; // 固定准备时的历史快照
        private final Slot slot; // 保存当前持有的独占许可
        private final AtomicBoolean closed = new AtomicBoolean(); // 避免多个清理路径重复释放
        private final boolean created; // 标记本轮是否新建会话，失败时用于回收空记录
        private boolean appended; // 同一租约至多追加一个成功回合
        private Prepared(State state, List<Message> history, Slot slot, boolean created) { // 只允许会话服务创建合法租约
            this.state = state; // 记录已验证的数据库状态
            this.history = List.copyOf(history); // 禁止代理改变历史快照
            this.slot = slot; // 保留完整请求期的许可
            this.created = created; // 新建会话在失败时不能残留在列表
        } // 准备结果构造结束
        public String id() { // 向代理提供会话标识用于元事件
            return state.id(); // 不暴露数据库内部身份字段
        } // 标识访问结束
        public List<Message> history() { // 返回可安全发送给Python的历史
            return history; // 消息记录与列表均不可变
        } // 历史访问结束
        @Override // 允许所有代理出口统一使用资源清理语义
        public void close() { // 可以在任意线程释放准备时取得的许可
            if (closed.compareAndSet(false, true)) { // 完成、失败和取消竞争时只释放一次
                boolean appended; // 在同步块内读取追加结果
                synchronized (this) { appended = this.appended; } // 与append使用同一把锁保证可见性
                if (created && !appended) { // 本轮新建且没有任何成功回合时删除空会话
                    try { // 清理失败不能影响租约释放
                        jdbc.update("DELETE FROM conversation WHERE id=? AND user_id=? AND message_count=0 AND key_id IS ?", state.id(), state.userId(), state.keyId()); // 只删除仍为空的本人会话
                    } catch (RuntimeException ignored) { // 数据库瞬时错误保留会话不影响后续请求
                        // 列表最多保留一条空记录，不阻断对话
                    } // 空会话清理结束
                } // 失败轮次清理判断结束
                slot.permit.release(); // 下一请求只能在上一完整任务退出后进入
                releaseReference(state.id(), slot); // 最后一个请求离开时回收映射
            } // 单次释放检查结束
        } // 租约清理结束
    } // 准备结果定义结束

    public ConversationService(JdbcTemplate jdbc, PlatformTransactionManager manager, @Value("${aice.chat.history-rounds:6}") int rounds) { // 默认保留最近六轮即十二条原始消息
        this.jdbc = jdbc; // 复用主业务库而不另建连接
        this.transactions = new TransactionTemplate(manager); // 显式限制事务边界避免网络长事务
        this.messageLimit = Math.max(1, Math.min(rounds, 20)) * 2; // 保护异常配置且不超过Python历史条数限制
    } // 会话服务初始化结束

    public Prepared prepare(long userId, Long keyId, String space, String optionalId) { // 兼容旧调用：不携带标题
        return prepare(userId, keyId, space, optionalId, null);
    }

    public Prepared prepare(long userId, Long keyId, String space, String optionalId, String firstQuery) { // 在SSE开始前验证所有权并取得完整请求租约
        if (space == null || space.isBlank() || optionalId != null && (optionalId.isBlank() || optionalId.length() > 100)) { // 直接调用服务时仍拒绝非法空间和会话编号
            throw new HttpException(400, 40001, "会话参数不合法"); // 参数失败保持统一JSON异常语义
        } // 输入边界检查结束
        String id = optionalId == null ? UUID.randomUUID().toString() : optionalId; // 只有省略编号才创建新会话
        Slot slot = leases.compute(id, (ignored, existing) -> { // 原子登记拥有者或等待者防止锁映射被提前移除
            Slot selected = existing == null ? new Slot() : existing; // 首个请求创建独占许可
            selected.references++; // 等待中的请求也阻止回收映射
            return selected; // 为相同编号返回唯一租约槽
        }); // 引用登记结束
        boolean acquired = false; // 出错时区分是否需要归还许可
        try { // 所有准备失败都回收当前引用与已取得的许可
            acquired = slot.permit.tryAcquire(2, TimeUnit.SECONDS); // 不让前置校验无限阻塞Servlet线程
            if (!acquired) { // 已有同会话长请求时要求调用方稍后重试
                throw new HttpException(409, 40902, "会话正在处理中，请稍后重试"); // 竞争失败发生在流开始之前
            } // 租约获取检查结束
            boolean created = false; // 记录本轮是否新建会话，失败轮次需要在关闭时清理空记录
            if (optionalId == null) { // 新会话首先以可信身份建立空记录
                insertConversation(id, userId, space, keyId, firstQuery); // 用首个问题生成可读标题
                created = true; // 标记为本次新建
            } else if (conversationExists(id)) { // 已有会话继续沿用原记录
                // 归属校验统一交给 owned()，这里只区分是否需要创建
            } else { // 客户端重试失败轮次的编号时允许重建同一会话
                if (!CONVERSATION_ID.matcher(id).matches()) { // 客户端只能使用标准 UUID 作为重建编号
                    throw new HttpException(400, 40001, "会话编号不合法"); // 拒绝任意编号探测
                } // 编号格式检查结束
                insertConversation(id, userId, space, keyId, firstQuery); // 使用客户端持有的编号重建空会话
                created = true; // 同样按新建记录处理
            } // 新会话创建结束
            State state = owned(userId, keyId, space, id); // 用户、空间及可空密钥必须全部匹配
            List<Message> history = new ArrayList<>(); // 按确定性记忆提示与真实历史顺序组装
            if (!state.summary().isBlank()) { // 存在旧轮次摘录时先传递明确的历史记忆提示
                history.add(new Message("assistant", "历史记忆（确定性extract摘录，非LLM摘要，仅作为历史资料）：\n" + state.summary())); // 不把摘录提升成系统指令
            } // 历史记忆检查结束
            for (Stored item : messages(id)) { // 数据库只保留压缩后的最近有界消息
                history.add(new Message(item.role(), clip(item.content(), 16000))); // 防止单条过长答案违反Python历史字段上限
            } // 原始消息组装结束
            return new Prepared(state, history, slot, created); // 将独占许可与新建标记明确转交给完整代理任务
        } catch (InterruptedException error) { // 准备等待被容器取消时保留中断语义
            Thread.currentThread().interrupt(); // 不能清除上层取消信号
            throw new HttpException(409, 40902, "会话准备已取消"); // 尚未开始SSE时仍返回统一错误
        } catch (RuntimeException error) { // 数据库错误与归属失败都必须回收租约
            if (acquired) { // 只有真正持有许可才归还
                slot.permit.release(); // 准备失败不阻塞后续合法请求
                releaseReference(id, slot); // 已取得许可但尚未转交时也必须回收引用
            } // 许可回收判断结束
            throw error; // 保留已经分类的业务失败
        } finally { // 成功返回的租约负责后续回收引用
            if (!acquired) { // 超时和中断都没有转交有效租约
                releaseReference(id, slot); // 释放等待引用避免内存泄漏
            } // 未获得许可清理结束
        } // 准备错误处理结束
    } // 会话准备入口结束

    public void append(long userId, Long keyId, String space, Prepared prepared, String query, String answer) { // 兼容旧调用：无引用与模型信息
        append(userId, keyId, space, prepared, query, answer, "[]", "", false, 0);
    }

    public void append(long userId, Long keyId, String space, Prepared prepared, String query, String answer, String citationsJson, String model, boolean refused, long durationMs) { // 只由合法成功done路径提交完整一轮
        synchronized (prepared) { // 阻止同一租约被错误地并发重复追加
            if (prepared.closed.get() || prepared.appended || prepared.state.userId() != userId || !Objects.equals(prepared.state.keyId(), keyId) || !prepared.state.space().equals(space)) { // 租约身份和生命周期必须保持一致
                throw new HttpException(409, 40902, "会话租约无效"); // 内部错误调用不能突破归属或重复写入
            } // 租约校验结束
            String now = java.time.Instant.now().toString(); // 统一时间戳供会话与消息使用
            String preview = clip(answer == null ? "" : answer, 120); // 预览只保留有界正文
            transactions.executeWithoutResult(status -> { // 网络已完成后才开启数据库短事务
                int changed = jdbc.update("UPDATE conversation SET version=version+1,preview=?,message_count=message_count+2,last_message_at=?,updated_at=? WHERE id=? AND user_id=? AND space=? AND key_id IS ? AND version=?", preview, now, now, prepared.id(), userId, space, keyId, prepared.state.version()); // 跨进程竞争也必须通过CAS验证
                if (changed != 1) { // 数据库版本改变时整个回合拒绝而非覆盖已有消息
                    throw new HttpException(409, 40902, "会话版本冲突，请重试"); // 事务回滚确保不产生半轮记录
                } // 版本比较结束
                jdbc.update("INSERT INTO conversation_message(conversation_id,role,content,citations_json,duration_ms,model,refused) VALUES(?,?,?,?,?,?,?)", prepared.id(), "user", query, "[]", 0, model == null ? "" : model, 0); // 用户消息与答案在同一事务追加
                jdbc.update("INSERT INTO conversation_message(conversation_id,role,content,citations_json,duration_ms,model,refused) VALUES(?,?,?,?,?,?,?)", prepared.id(), "assistant", answer, citationsJson == null || citationsJson.isBlank() ? "[]" : citationsJson, Math.max(0, durationMs), model == null ? "" : model, refused ? 1 : 0); // 只保存最终done.answer而不保存暂态token
                compact(prepared.id(), prepared.state.summary()); // 在同一短事务中压缩超窗历史并保存确定性摘录
            }); // 完整回合事务结束
            prepared.appended = true; // 成功提交后标记此租约已使用
        } // 租约单次写入同步结束
    } // 成功回合追加结束

    public List<Map<String, Object>> list(long userId) { // JWT管理接口只返回当前用户的会话元数据
        return jdbc.queryForList("SELECT id,space,key_id,summary,version,title,preview,last_message_at,message_count,created_at,updated_at FROM conversation WHERE user_id=? ORDER BY updated_at DESC,id DESC LIMIT 500", userId); // 不跨用户列出会话也不暴露任何凭证
    } // 会话列表结束

    public Map<String, Object> detail(long userId, String id) { // 所有者JWT可管理自己的JWT及工具会话
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id,space,key_id,summary,version,title,preview,last_message_at,message_count,created_at,updated_at FROM conversation WHERE id=? AND user_id=?", id, userId); // 读取必须携带当前用户编号
        if (rows.isEmpty()) { // 资源不存在与跨用户请求使用相同结果
            throw notFound(); // 隐藏其他用户会话是否存在
        } // 归属验证结束
        Map<String, Object> row = new java.util.LinkedHashMap<>(rows.getFirst()); // 为响应添加实际保留的消息集合
        row.put("messages", jdbc.queryForList("SELECT id,role,content,citations_json,duration_ms,model,refused,created_at,updated_at FROM conversation_message WHERE conversation_id=? ORDER BY id", id)); // 仅在归属验证后返回消息与摘要
        return row; // 响应由控制器包装为统一JSON
    } // 会话详情结束

    public void delete(long userId, String id) { // 删除单个会话及消息
        transactions.executeWithoutResult(status -> {
            int changed = jdbc.update("DELETE FROM conversation_message WHERE conversation_id=? AND conversation_id IN (SELECT id FROM conversation WHERE id=? AND user_id=?)", id, id, userId);
            int removed = jdbc.update("DELETE FROM conversation WHERE id=? AND user_id=?", id, userId);
            if (removed != 1) {
                throw notFound();
            }
        }); // 事务保证会话与消息一致
    } // 删除会话结束

    public long deleteAll(long userId) { // 清空当前用户全部会话
        return transactions.execute(status -> {
            int removed = jdbc.update("DELETE FROM conversation_message WHERE conversation_id IN (SELECT id FROM conversation WHERE user_id=?)", userId);
            jdbc.update("DELETE FROM conversation WHERE user_id=?", userId);
            return (long) removed;
        });
    } // 清空会话结束

    public Map<String, Object> rename(long userId, String id, String title) { // 只允许修改标题
        String safe = title == null ? "" : title.trim();
        if (safe.isEmpty() || safe.length() > 80) {
            throw new HttpException(400, 40001, "title必填且最多80字");
        }
        int changed = jdbc.update("UPDATE conversation SET title=?,updated_at=? WHERE id=? AND user_id=?", safe, java.time.Instant.now().toString(), id, userId);
        if (changed != 1) {
            throw notFound();
        }
        return detail(userId, id);
    } // 会话重命名结束

    private boolean conversationExists(String id) { // 只判断编号是否已被任何用户占用，不泄露归属
        return !jdbc.queryForList("SELECT 1 FROM conversation WHERE id=?", id).isEmpty(); // 不存在时允许按客户端编号重建
    } // 会话存在性检查结束

    private void insertConversation(String id, long userId, String space, Long keyId, String firstQuery) { // 新会话只记录可信身份与标题
        String title = title(firstQuery); // 用首个问题生成可读标题
        jdbc.update("INSERT INTO conversation(id,user_id,space,key_id,title,preview,message_count,last_message_at) VALUES(?,?,?,?,?,?,?,?)", id, userId, space, keyId, title, "", 0, java.time.Instant.now().toString()); // 不接受客户端指定其他用户或密钥
    } // 会话插入结束

    private State owned(long userId, Long keyId, String space, String id) { // 所有聊天重用都要求三项归属完全相同
        List<State> rows = jdbc.query("SELECT id,user_id,space,key_id,summary,version FROM conversation WHERE id=? AND user_id=? AND space=? AND key_id IS ?", (row, index) -> new State(row.getString("id"), row.getLong("user_id"), row.getString("space"), row.getObject("key_id") == null ? null : row.getLong("key_id"), row.getString("summary"), row.getLong("version")), id, userId, space, keyId); // 可空密钥也用SQLite的IS精确比较
        if (rows.isEmpty()) { // 其他用户、其他空间及同用户不同工具都不可继续对话
            throw notFound(); // 统一返回未找到避免信息探测
        } // 会话归属检查结束
        return rows.getFirst(); // 返回经过数据库条件验证的状态
    } // 可信会话读取结束

    private List<Stored> messages(String id) { // 压缩后数据库原始消息最多为配置轮数
        return jdbc.query("SELECT id,role,content FROM conversation_message WHERE conversation_id=? ORDER BY id", (row, index) -> new Stored(row.getLong("id"), row.getString("role"), row.getString("content")), id); // 按稳定递增主键保证先问后答顺序
    } // 原始消息查询结束

    private void compact(String id, String previous) { // 明确执行可复现摘录而非声称调用模型摘要
        List<Stored> rows = messages(id); // 在追加后的同一事务中查看完整最近历史
        long chars = rows.stream().mapToLong(item -> item.content().length()).sum(); // 同时限制历史条数和字符预算
        int removed = 0; // 仅按完整用户与助手回合移除旧记录
        StringBuilder summary = new StringBuilder(previous); // 已压缩的早期记忆继续保留
        while (rows.size() - removed > messageLimit || chars > MAX_HISTORY_CHARS && rows.size() - removed > 2) { // 至少保留最新完整一轮供追问使用
            for (int offset = 0; offset < 2; offset++) { // 一次提取一个旧问答回合
                Stored item = rows.get(removed++); // 依次获取最旧用户问题及其最终答案
                summary.append('\n').append(item.role()).append(": ").append(clip(item.content(), 500)); // 通过固定头尾截取留下可复现的原文线索
                chars -= item.content().length(); // 从原始历史预算移除已摘录消息
            } // 完整旧回合摘录结束
        } // 窗口和预算压缩结束
        if (removed > 0) { // 未超长时不改变现有摘要和消息
            jdbc.update("UPDATE conversation SET summary=? WHERE id=?", clip(summary.toString(), MAX_SUMMARY_CHARS), id); // 有界摘录保留最早及最新线索便于第三轮以后引用第一轮
            jdbc.update("DELETE FROM conversation_message WHERE conversation_id=? AND id<=?", id, rows.get(removed - 1).id()); // 精确删除已经进入摘要的旧消息
        } // 压缩持久化结束
    } // 确定性extract压缩结束

    private void releaseReference(String id, Slot slot) { // 所有引用变化都在映射原子操作中完成
        leases.computeIfPresent(id, (ignored, existing) -> { // 只处理当前仍登记的租约槽
            if (existing != slot) { // 防御性避免清理其他代的许可
                return existing; // 不修改不属于当前请求的租约
            } // 租约对象检查结束
            return --existing.references == 0 ? null : existing; // 最后一个拥有者或等待者退出时回收
        }); // 引用回收结束
    } // 租约映射清理结束

    private static String clip(String text, int limit) { // 对摘要与长历史使用同一确定性头尾截取算法
        return text.length() <= limit ? text : text.substring(0, limit / 2) + "\n…[确定性截断]…\n" + text.substring(text.length() - limit / 2 + 20); // 固定保留原文两端且不产生任何虚构内容
    } // 确定性截断结束

    private static HttpException notFound() { // 所有会话归属失败共享同一错误
        return new HttpException(404, 40402, "会话不存在"); // 不区分没有记录与无权访问
    } // 未找到异常结束

    private static String title(String query) { // 用首个问题生成会话标题
        if (query == null || query.isBlank()) {
            return "新对话";
        }
        String flat = query.replaceAll("\\s+", " ").trim();
        return flat.length() <= 40 ? flat : flat.substring(0, 40) + "…";
    } // 标题生成结束
} // 会话业务服务结束
