package com.aice.gateway.ingest; // 声明所有审批共用的串行Git提交服务
import com.aice.gateway.common.HttpException; // 保留状态机和冲突错误
import jakarta.annotation.PreDestroy; // 在关闭时停止唯一提交线程
import java.io.IOException; // 区分文件和Git失败
import java.nio.ByteBuffer; // 写入完整原始UTF八字节
import java.nio.channels.FileChannel; // 在目标写入前再次核对同一文件句柄的内容
import java.nio.charset.StandardCharsets; // 固定正文编码
import java.nio.file.Files; // 读取原文并创建必要目录
import java.nio.file.LinkOption; // 拒绝跟随链接访问目标
import java.nio.file.Path; // 保存安全目标路径
import java.nio.file.StandardOpenOption; // 明确现存和新建文件打开语义
import java.util.ArrayList; // 组合本次提交的正文与索引路径
import java.util.LinkedHashMap; // 响应包含可空的提交编号
import java.util.List; // 同一提交涉及的目标与派生索引
import java.util.Map; // 公开状态元数据响应
import java.util.concurrent.CompletableFuture; // 控制器等待任务而不在请求线程执行Git
import java.util.concurrent.ExecutorService; // 所有审批共享一个串行执行器
import java.util.concurrent.Executors; // 创建唯一平台提交线程
import java.util.concurrent.TimeUnit; // 等待服务关闭时完成已接受任务
import org.slf4j.Logger; // 对数据库恢复和索引重试保留可观测日志
import org.slf4j.LoggerFactory; // 构建无正文日志句柄
import org.springframework.context.ApplicationEventPublisher; // 通过公共事件接入主代理索引服务
import org.springframework.stereotype.Service; // 注册唯一提交者
import com.aice.gateway.ops.DirectoryIndexService; // 正文写入同一提交前刷新目录索引
@Service // 此服务构造时不扫描或自动提交STAGED记录
public class CommitterService { // 审批、拒绝与恢复均排入同一全局队列
    private static final Logger LOG = LoggerFactory.getLogger(CommitterService.class); // 不在日志输出任何用户正文
    private final ExecutorService executor = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("aice-committer-").factory()); // 跨全部用户与空间串行执行审批
    private final DocumentService documents; // 可信状态和归属唯一来源
    private final PendingStore pending; // 从受保护JSON读取经数据库校验的原文
    private final IngestPaths paths; // 重新验证所有目标路径
    private final GitExecutor git; // 执行固定目标Git命令
    private final ApplicationEventPublisher events; // 提交成功后触发增量索引钩子
    private final DirectoryIndexService directoryIndex; // 目录与父级索引自动维护
    public CommitterService(DocumentService documents, PendingStore pending, IngestPaths paths, GitExecutor git,
            ApplicationEventPublisher events, DirectoryIndexService directoryIndex) { // 注入既有容器依赖
        this.documents = documents; // 保存元数据服务
        this.pending = pending; // 保存暂存正文存储
        this.paths = paths; // 保存安全路径解析器
        this.git = git; // 保存固定Git执行器
        this.events = events; // 不直接依赖尚未实现的索引类
        this.directoryIndex = directoryIndex; // 保存目录索引服务
    } // 结束构造
    public CompletableFuture<Map<String, Object>> approve(String id, long user) { // HTTP控制器必须先确认JWT人工身份
        return CompletableFuture.supplyAsync(() -> commit(id, user), executor); // 请求可等待future而所有写入仍由唯一线程执行
    } // 结束审批入队
    public CompletableFuture<Map<String, Object>> reject(String id, long user) { // 拒绝同样与审批互斥
        return CompletableFuture.supplyAsync(() -> { // 在单线程中检查并更新状态
            StagedIngest row = documents.owned(id, user); // 不读取其他用户暂存原文
            documents.requireStaged(row); // 不允许提交后再拒绝
            documents.finish(row, "REJECTED", null, null); // 拒绝不写原始Markdown或创建Git提交
            return result(row, "REJECTED", null, false); // 返回稳定文档编号与最终状态
        }, executor); // 使用与审批相同的队列
    } // 结束拒绝入队
    private Map<String, Object> commit(String id, long user) { // 所有原文变更只发生在本方法
        StagedIngest row = documents.owned(id, user); // 先验证用户所有权
        documents.requireStaged(row); // 非法状态流转保持原有状态并返回409
        boolean deleting = "DELETE".equals(row.operation()); // 删除操作只移除目标文件，不写入暂存正文
        Path target = null; // 路径验证完成后才允许文件操作
        byte[] before = null; // 保存精确原始字节供失败补偿
        boolean existed = false; // 新文件补偿需要删除而非写空内容
        boolean wrote = false; // 未写目标时不可执行回滚
        String originalHead = null; // 仅用于撤销本次单目标索引
        String committed = null; // 一旦Git成功便禁止回滚有效提交
        byte[] desired = null; // 回滚前验证文件仍属于本次写入
        GitExecutor.Lease lease = null; // 失败补偿结束前也必须持续持有仓库互斥
        DirectoryIndexService.IndexRefresh indexRefresh = null; // 已写索引的原件快照供失败回滚
        List<Path> submittedPaths = new ArrayList<>(); // 正文与本次索引变化组成同一个提交
        try { // 统一分类冲突、Git失败和元数据恢复
            target = paths.target(row.space(), row.targetPath()); // 不信任先前stage时的目录状态
            PendingStore.Payload payload = pending.read(row); // 必须与DB归属、空间、路径和contentHash完全一致
            desired = payload.content().getBytes(StandardCharsets.UTF_8); // 写入字节与DB摘要一致
            lease = git.lock(); // 从冲突检查直到失败补偿完成持续持有跨进程应用锁
            { // 将正常审批局部变量限制在持锁流程中
                String recovered = deleting ? git.recoverDeleted(row, target) : git.recover(row, target); // 先识别此前Git成功但DB提交失败的证据
                if (recovered != null) { // 已生效提交不允许再次写文件或创建提交
                    return complete(row, recovered); // 显式人工审批调用负责恢复元数据
                } // 结束已提交恢复分支
                existed = Files.exists(target, LinkOption.NOFOLLOW_LINKS); // 保存审批时实际存在性
                before = existed ? Files.readAllBytes(target) : null; // 精确读取待对比原始内容
                if (!baseMatches(row.baseHash(), before) || (deleting && !existed)) { // 新文件只接受空基线且旧文件必须提供精确SHA256，删除必须命中现存文件
                    Map<String, Object> conflict = new LinkedHashMap<>(result(row, "CONFLICT", null, false)); // 冲突JSON包含数据库可信身份与目标
                    conflict.put("userId", row.userId()); // 归属仅供服务器读取时校验
                    conflict.put("space", row.space()); // 空间绑定数据库
                    conflict.put("targetPath", row.targetPath()); // 目标绑定数据库
                    conflict.put("baseHash", row.baseHash()); // 保留客户端原始基线
                    conflict.put("currentHash", before == null ? null : IngestPaths.hash(before)); // 报告当前真相摘要
                    conflict.put("contentHash", row.contentHash()); // 保存提议正文可信摘要
                    pending.writeJson("conflicts", row.id(), conflict); // 冲突信息原子落盘且不修改原文
                    documents.finish(row, "CONFLICT", null, "BASE_HASH_MISMATCH"); // 数据库状态终结为冲突
                    throw new HttpException(409, 40972, "基线摘要冲突，请读取暂存详情并重新暂存"); // 原始HTTP请求明确返回409
                } // 结束基线冲突处理
                git.clean(); // 任何用户dirty变更都会在写目标之前阻止提交
                originalHead = git.head(); // 保存本次操作前仓库提交
                if (deleting) { // 删除只移除目标并整理目录索引，不写入暂存正文
                    target = paths.target(row.space(), row.targetPath()); // 紧邻删除前再次检查所有路径与链接
                    if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(target)) {
                        throw new IOException("目标文档不存在");
                    }
                    wrote = true; // 删除后失败需要恢复原始字节
                    Files.delete(target);
                    indexRefresh = directoryIndex.refreshForCommit(row.space(), parentPath(row.targetPath())); // 受影响目录与所有父级写入可回滚快照
                    submittedPaths.add(target);
                    for (Path index : indexRefresh.changed()) {
                        if (!submittedPaths.contains(index)) {
                            submittedPaths.add(index);
                        }
                    }
                    if (!java.util.Objects.equals(originalHead, git.head())) {
                        throw new IOException("Git HEAD已被外部修改");
                    }
                    git.onlyPathsDeleted(target, indexRefresh.changed()); // 删除之后只允许目标删除与目录索引变化
                    committed = git.commitPaths(submittedPaths, row.id()); // 删除与目录索引同一提交
                    return complete(row, committed);
                }
                Files.createDirectories(target.getParent()); // 仅在已经授权的目标空间建立缺失父目录
                target = paths.target(row.space(), row.targetPath()); // 创建后且紧邻写入前再次检查所有路径与链接
                wrote = true; // 写入可能中途失败也需要依据内容执行安全补偿
                writeChecked(target, before, desired); // 使用同一句柄重新校验原文后才写入
                if (!row.contentHash().equals(IngestPaths.hash(Files.readAllBytes(target)))) { // 外部写者抢占时停止提交
                    throw new IOException("目标在提交前被外部修改"); // 不把外部改动提交为本次正文
                } // 结束提交前文件摘要校验
                indexRefresh = directoryIndex.refreshForCommit(row.space(), parentPath(row.targetPath())); // 受影响目录与所有父级写入可回滚快照
                submittedPaths.add(target);
                for (Path index : indexRefresh.changed()) {
                    if (!submittedPaths.contains(index)) {
                        submittedPaths.add(index); // 正文与派生索引随同一个 Git 提交落盘
                    }
                }
                if (!java.util.Objects.equals(originalHead, git.head())) { // 外部Git提交与本次审批并发时不能忽略分支移动
                    throw new IOException("Git HEAD已被外部修改"); // 不把意外历史当作本次提交基础
                } // 结束提交前HEAD检查
                git.onlyPathsChanged(submittedPaths); // 写入之后再次确认变化仅属于正文与本次索引
                committed = git.commitPaths(submittedPaths, row.id()); // 正文与目录索引同一提交
                return complete(row, committed); // Git成功后只处理元数据和索引，不回滚Git
            } // 释放仓库锁
        } catch (HttpException error) { // 预期冲突和路径拒绝保持HTTP语义
            if (error.getStatus() != 409) { // 已完成冲突状态不允许被ERROR覆盖
                markError(row, "VALIDATION_FAILED"); // 磁盘篡改或非法路径属于失败终结
            } // 结束路径错误终结
            throw error; // 所有权与非法流转均不可吞掉
        } catch (Exception error) { // 文件、Git和数据库异常需要区分是否已生效
            if (wrote && target != null && committed == null) { // Git进程超时或返回编号失败也可能已有生效提交
                try { // 在任何原文回滚前先检查真实Git证据
                    committed = deleting ? git.recoverDeleted(row, target) : git.recover(row, target); // 已生效提交永远不能作为失败文件回滚
                } catch (Exception recoveryError) { // 不能证明Git结果时保持现场供人工恢复
                    LOG.error("Git结果核验失败，保留现场待恢复，ingestId={}", row.id()); // 不冒险把可能已提交内容回滚
                    markError(row, "GIT_RESULT_UNKNOWN_MANUAL_RECOVERY"); // 明确标记需要人工核验的失败
                    throw new HttpException(500, 50074, "Git结果待人工核验，已保留文件现场"); // 不对未知提交结果宣称原文已恢复
                } // 结束Git结果核验错误处理
            } // 结束回滚前生效提交检查
            if (committed != null) { // Git已经成功时即使关闭锁失败也不恢复原文
                LOG.error("Git已提交但后续处理待恢复，ingestId={}", row.id()); // UUID足以定位恢复而不输出正文
                return complete(row, committed); // 用实际Git证据终结元数据而不回滚已提交正文
            } // 结束Git已成功分支
            boolean restored = true; // 记录是否安全完成本次补偿
            if (indexRefresh != null) {
                try {
                    if (!directoryIndex.rollback(indexRefresh)) {
                        restored = false; // 外部已改索引时不覆盖对方内容
                    }
                } catch (RuntimeException rollback) {
                    restored = false;
                    LOG.error("目录索引回滚失败，ingestId={}", row.id());
                }
            }
            if (wrote && target != null && deleting) { // 删除后失败需要恢复原始字节
                try {
                    paths.target(row.space(), row.targetPath());
                    if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                        writeChecked(target, null, before); // 目标仍缺失时重建原始内容
                    } else if (before == null || !IngestPaths.hash(Files.readAllBytes(target)).equals(IngestPaths.hash(before))) {
                        restored = false; // 外部已重建不同内容时保留现场
                    }
                } catch (Exception rollback) {
                    restored = false;
                    LOG.error("删除提交补偿失败，ingestId={}", row.id());
                }
            } else if (wrote && target != null && desired != null) { // 只回滚本次可能写过的文件
                try { // 外部并发修改时停止补偿以免覆盖他人内容
                    paths.target(row.space(), row.targetPath()); // 恢复前再次验证真实路径
                    if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && IngestPaths.hash(Files.readAllBytes(target)).equals(IngestPaths.hash(desired))) { // 仅在目标仍是本次内容时允许恢复
                        if (existed) { // 原文件存在则恢复精确原始字节
                            writeChecked(target, desired, before); // 二次哈希验证后才恢复
                        } else { // 新文件失败时删除本次创建的目标
                            Files.delete(target); // 已验证该绝对目标当前仍属于本次写入
                        } // 结束原文恢复分支
                    } else { // 检测到外部编辑时保留现场而不覆盖
                        restored = false; // 将恢复受阻明确记录到数据库
                    } // 结束补偿归属检查
                } catch (Exception rollback) { // 补偿失败必须可观测且不可假装成功
                    restored = false; // 保留恢复阻塞信息
                    LOG.error("暂存提交补偿失败，ingestId={}", row.id()); // 不在日志中附带文件内容
                } // 结束补偿错误处理
            } // 结束写入后补偿
            if (wrote && target != null) {
                try {
                    List<Path> unstage = new ArrayList<>();
                    unstage.add(target);
                    if (indexRefresh != null) {
                        unstage.addAll(indexRefresh.changed());
                    }
                    git.unstagePaths(unstage, originalHead); // 只撤销本次正文与索引暂存
                } catch (Exception rollback) {
                    restored = false;
                    LOG.error("暂存提交索引撤销失败，ingestId={}", row.id());
                }
            }
            markError(row, restored ? "COMMIT_FAILED" : "ROLLBACK_BLOCKED_EXTERNAL_CHANGE"); // 失败终结为ERROR且说明是否需要人工恢复
            throw new HttpException(500, 50071, restored ? "提交失败，原文已保留" : "提交失败，检测到外部变更需人工恢复"); // 不向客户端暴露Git钩子或文件系统细节
        } finally { // 原文补偿、元数据和恢复核验完成后才释放仓库互斥
            if (lease != null) { // 只有成功取得锁时才释放
                try { // 锁清理异常不可覆盖已经确定的Git结果
                    lease.close(); // 释放应用仓库锁与文件句柄
                } catch (IOException closeError) { // 清理故障必须保留可观测日志
                    LOG.error("仓库锁释放失败，ingestId={}", row.id()); // 不更改已确定的提交和数据库状态
                } // 结束锁释放异常处理
            } // 结束租约存在性检查
        } // 结束审批失败与互斥清理
    } // 结束串行提交
    private Map<String, Object> complete(StagedIngest row, String commit) { // 仅在Git提交证据已确定时调用
        try { // Git不可与SQLite同一事务，数据库故障保留恢复路径
            documents.finish(row, "COMMITTED", commit, "INDEX_RETRY_REQUIRED"); // 在发布事件前原子保留可恢复索引标记避免进程崩溃丢失钩子
        } catch (Exception error) { // Git成功但DB失败绝不能恢复文件或重置历史
            LOG.error("Git成功但元数据待恢复，ingestId={},commit={}", row.id(), commit); // 保留可通过UUID提交主题恢复的证据
            return result(row, "COMMITTED", commit, true); // 下次人工approve验证Git对象后重试元数据事务
        } // 结束元数据失败处理
        try { // 监听器失败不能掩盖已经完成的Git提交
            events.publishEvent(new MemoryCommitted(row.space(), row.targetPath())); // 主代理通过EventListener触发增量索引
            documents.note(row.id(), null); // 同步监听器全部完成后才清除索引重试标记
        } catch (Exception error) { // 同步事件监听器异常仅设置索引重试标记
            try { // 索引提示写库失败也不得改写Git成功响应
                documents.note(row.id(), "INDEX_RETRY_REQUIRED"); // 主代理可扫描此提示执行安全索引重试
            } catch (Exception noteError) { // 数据库同时失败时保留日志可观测性
                LOG.error("索引重试标记待恢复，ingestId={}", row.id()); // 不输出原文或监听器异常正文
            } // 结束提示写库错误处理
            Map<String, Object> response = result(row, "COMMITTED", commit, false); // 成功状态与提交编号保持不变
            response.put("indexRetryRequired", true); // 客户端可区分正文成功与索引待恢复
            return response; // 不把索引失败改成Git失败
        } // 结束索引失败处理
        return result(row, "COMMITTED", commit, false); // 正常审批返回稳定提交信息
    } // 结束Git成功后处理
    private void markError(StagedIngest row, String message) { // ERROR状态的数据库失败不能被静默丢弃
        try { // 仅对仍为STAGED的原始记录执行终结
            documents.finish(row, "ERROR", null, message); // 保存安全的错误分类而不保存正文
        } catch (Exception error) { // 若DB不可写明确保留恢复日志
            LOG.error("暂存错误状态待恢复，ingestId={},reason={}", row.id(), message); // 记录失败而不吞掉原始HTTP异常
        } // 结束错误状态持久化处理
    } // 结束ERROR状态更新
    private static boolean baseMatches(String base, byte[] current) { // 新文件与已有文件采用不同强度的基线约束
        return current == null ? base == null || base.isEmpty() : base != null && !base.isEmpty() && base.equals(IngestPaths.hash(current)); // 已有正文缺省hash永远不可覆盖
    } // 结束基线判断
    private static String parentPath(String path) { // 目标所在目录，根目录为空串
        if (path == null) {
            return "";
        }
        String normalized = path.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        return slash < 0 ? "" : normalized.substring(0, slash);
    }
    private static void writeChecked(Path target, byte[] expected, byte[] desired) throws IOException { // 缩短检查与写入之间的竞态并拒绝链接
        if (expected == null) { // 新文件必须由本次操作独占创建
            try (FileChannel channel = FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) { // 外部文件抢先出现则失败而非覆盖
                put(channel, desired); // 将完整正文同步到新文件
            } // 结束新文件句柄
        } else { // 现存文件以同一打开句柄检查和写入
            try (FileChannel channel = FileChannel.open(target, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) { // 不采用TRUNCATE以免校验前破坏内容
                if (channel.size() != expected.length || channel.size() > 2 * 1024 * 1024) { // 文件大小变化意味着基线已经失效
                    throw new IOException("目标基线已变化"); // 不写入外部修改后的目标
                } // 结束长度检查
                ByteBuffer current = ByteBuffer.allocate(expected.length); // 只读取预期大小正文
                while (current.hasRemaining() && channel.read(current) >= 0) { // 同一句柄完成精确原文核对
                    continue; // 继续读取剩余字节
                } // 结束原文读取
                if (current.hasRemaining() || !java.util.Arrays.equals(expected, current.array())) { // 写入前最后一次逐字节校验
                    throw new IOException("目标基线已变化"); // 不覆盖并发外部编辑
                } // 结束原文字节校验
                channel.position(0); // 基线验证成功后才回到文件开头
                put(channel, desired); // 写入本次审批确认正文
                channel.truncate(desired.length); // 移除原文件较长尾部
                channel.force(true); // 完成长度变更后再次同步
            } // 结束现存文件句柄
        } // 结束新旧目标写入分支
    } // 结束检查后写入
    private static void put(FileChannel channel, byte[] value) throws IOException { // 完整写入并同步有限正文
        ByteBuffer bytes = ByteBuffer.wrap(value); // 不经换行转换写入原始字节
        while (bytes.hasRemaining()) { // 处理部分写入
            channel.write(bytes); // 写完当前内容
        } // 结束完整写入
        channel.force(true); // 将本次正文同步到磁盘
    } // 结束强制落盘写入
    public static Map<String, Object> result(StagedIngest row, String status, String commit, boolean metadataPending) { // 用允许空值的映射构造稳定结果
        Map<String, Object> value = new LinkedHashMap<>(); // 保持JSON字段顺序且允许空commitHash
        value.put("id", row.id()); // 返回仅服务器生成的暂存编号
        value.put("status", status); // 返回明确状态机结果
        value.put("commitHash", commit); // 未提交状态保持空提交编号
        value.put("docId", row.docId()); // 暂存与提交使用同一个稳定文档编号
        value.put("metadataPending", metadataPending); // Git已生效但SQLite待恢复时公开恢复信号
        return value; // 交给控制器统一成功外壳
    } // 结束状态响应
    @PreDestroy public void close() { // 应用停止时不启动任何恢复任务
        executor.shutdown(); // 拒绝新审批并让已接受任务完成
        try { // 允许有限时间排空串行提交
            if (!executor.awaitTermination(35, TimeUnit.SECONDS)) { // Git命令本身也有三十秒截止
                executor.shutdownNow(); // 中断超时等待避免进程挂起
            } // 结束关闭超时处理
        } catch (InterruptedException error) { // 容器关闭被中断时保留信号
            executor.shutdownNow(); // 停止仍在等待的任务
            Thread.currentThread().interrupt(); // 恢复中断状态
        } // 结束关闭异常处理
    } // 结束服务关闭
} // 结束全局单线程审批提交服务
