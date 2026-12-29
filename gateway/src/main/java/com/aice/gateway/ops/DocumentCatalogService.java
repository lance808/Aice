package com.aice.gateway.ops; // 文档中心服务
import com.aice.gateway.changelog.ChangeLogService; // 统一变更日志
import com.aice.gateway.common.HttpException; // 统一业务异常
import com.aice.gateway.index.ReindexService; // 单文档重建复用增量任务
import com.aice.gateway.ingest.GitExecutor; // 直接导入复用串行 Git 提交
import com.aice.gateway.ingest.IngestPaths; // 路径与 Markdown 校验
import com.aice.gateway.key.SpaceResolver; // 空间白名单
import com.aice.gateway.retrieve.CapabilityClient; // 读取真实索引切片数
import java.io.IOException; // 文件与 Git 错误
import java.nio.charset.StandardCharsets; // UTF-8
import java.nio.file.Files; // 读写文档
import java.nio.file.LinkOption; // 不跟随链接
import java.nio.file.Path; // 路径类型
import java.nio.file.StandardCopyOption; // 备份原文件
import java.nio.file.StandardOpenOption; // 覆盖写入
import java.time.Instant; // 时间戳
import java.time.ZoneOffset; // 文件时间
import java.time.format.DateTimeFormatter; // ISO 时间
import java.util.ArrayList; // 参数拼接
import java.util.LinkedHashMap; // 可空字段
import java.util.List; // 返回列表
import java.util.Locale; // 小写比较
import java.util.Map; // 返回对象
import java.util.Set; // 记录已触发过索引的空间
import java.util.UUID; // 直接导入提交标识
import java.util.concurrent.ConcurrentHashMap; // 线程安全记录新发现的空间
import org.springframework.jdbc.core.JdbcTemplate; // 业务库
import org.slf4j.Logger; // 记录直接导入失败的固定分类
import org.slf4j.LoggerFactory; // 建立不输出用户路径的日志句柄
import org.springframework.stereotype.Service; // 注册服务

@Service // 文档列表与直接导入只由网关管理
public class DocumentCatalogService {
    private static final Logger LOG = LoggerFactory.getLogger(DocumentCatalogService.class); // 日志只记录异常类型便于排查
    private static final int MAX_DOC_BYTES = 2 * 1024 * 1024; // 单篇上限
    private static final int MAX_DOCS = 5000; // 单次扫描上限
    private static final long SCAN_TTL_MS = 20_000; // 列表扫描缓存
    private final JdbcTemplate jdbc;
    private final SpaceResolver spaces;
    private final IngestPaths paths;
    private final CapabilityClient capability;
    private final GitExecutor git;
    private final ReindexService reindex;
    private final ChangeLogService changes;
    private final DirectoryIndexService directoryIndex; // 自动维护目录索引
    private final GitControlService gitControl; // 删除提交后自动推送到云端
    private final Set<String> indexedSpaces = ConcurrentHashMap.newKeySet(); // 只对新发现的空间排队一次索引
    private volatile long lastScan = 0; // 简单缓存避免每次列表都全量扫描

    public DocumentCatalogService(JdbcTemplate jdbc, SpaceResolver spaces, IngestPaths paths, CapabilityClient capability,
            GitExecutor git, ReindexService reindex, ChangeLogService changes, DirectoryIndexService directoryIndex,
            GitControlService gitControl) {
        this.jdbc = jdbc;
        this.spaces = spaces;
        this.paths = paths;
        this.capability = capability;
        this.git = git;
        this.reindex = reindex;
        this.changes = changes;
        this.directoryIndex = directoryIndex;
        this.gitControl = gitControl;
    }

    public Map<String, Object> list(long userId, String space, String folder, String status, boolean favorite,
            String q, String sort, int page, int size, boolean includeIndex) {
        refresh(userId);
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(" WHERE d.user_id=?");
        args.add(userId);
        if (!includeIndex) { // 目录索引默认不作为普通文档展示
            where.append(" AND lower(d.path) <> 'index.md' AND lower(d.path) NOT LIKE '%/index.md'");
        }
        if (space != null && !space.isBlank() && !"all".equals(space)) {
            spaces.requireAllowed(space); // 早失败，避免统计未授权空间
            where.append(" AND d.space=?");
            args.add(space);
        }
        if (folder != null && !folder.isBlank() && !"all".equals(folder)) {
            where.append(" AND (d.path LIKE ? OR d.path LIKE ?)");
            args.add(folder + "/%");
            args.add("%/" + folder + "/%");
        }
        if (status != null && !status.isBlank() && !"all".equals(status)) {
            where.append(" AND d.status=?");
            args.add(status.toUpperCase(Locale.ROOT));
        }
        if (favorite) {
            where.append(" AND f.document_id IS NOT NULL");
        }
        if (q != null && !q.isBlank()) {
            String like = "%" + q.trim() + "%";
            where.append(" AND (d.title LIKE ? OR d.path LIKE ? OR d.tags_json LIKE ?)");
            args.add(like);
            args.add(like);
            args.add(like);
        }
        String order = switch (sort == null ? "" : sort) {
            case "name" -> " ORDER BY d.title COLLATE NOCASE";
            case "size" -> " ORDER BY d.size_bytes DESC";
            default -> " ORDER BY d.updated_at DESC";
        };
        Integer total = jdbc.queryForObject("SELECT COUNT(*) FROM document_meta d LEFT JOIN document_favorite f ON f.user_id=d.user_id AND f.document_id=d.id" + where, Integer.class, args.toArray());
        int safeSize = Math.max(1, Math.min(100, size));
        int safePage = Math.max(1, page);
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(safeSize);
        pageArgs.add((safePage - 1) * safeSize);
        List<Map<String, Object>> items = jdbc.queryForList("SELECT d.id,d.space,d.path,d.title,d.tags_json,d.status,d.size_bytes,d.chunk_count,d.content_hash,d.commit_hash,d.indexed_at,d.updated_at, CASE WHEN f.document_id IS NULL THEN 0 ELSE 1 END AS favorite FROM document_meta d LEFT JOIN document_favorite f ON f.user_id=d.user_id AND f.document_id=d.id" + where + order + " LIMIT ? OFFSET ?", pageArgs.toArray())
                .stream().map(this::shape).toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", total == null ? 0 : total);
        result.put("page", safePage);
        result.put("size", safeSize);
        result.put("items", items);
        return result;
    }

    public Map<String, Object> get(long userId, String id) {
        refresh(userId);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT d.id,d.space,d.path,d.title,d.tags_json,d.status,d.size_bytes,d.chunk_count,d.content_hash,d.commit_hash,d.indexed_at,d.updated_at, CASE WHEN f.document_id IS NULL THEN 0 ELSE 1 END AS favorite FROM document_meta d LEFT JOIN document_favorite f ON f.user_id=d.user_id AND f.document_id=d.id WHERE d.user_id=? AND d.id=?", userId, id);
        if (rows.isEmpty()) {
            throw new HttpException(404, 40482, "文档不存在");
        }
        return shape(rows.getFirst());
    }

    public Map<String, Object> favorite(long userId, String id, boolean on) {
        get(userId, id); // 先验证归属
        if (on) {
            jdbc.update("INSERT INTO document_favorite(user_id,document_id) VALUES(?,?) ON CONFLICT(user_id,document_id) DO NOTHING", userId, id);
        } else {
            jdbc.update("DELETE FROM document_favorite WHERE user_id=? AND document_id=?", userId, id);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("documentId", id);
        result.put("favorite", on);
        return result;
    }

    public void invalidate() { // 目录结构变化后允许下一次列表立即重新扫描
        lastScan = 0; // 清除扫描缓存时间戳
    } // 缓存失效结束

    public Map<String, Object> stats(long userId, String space) {        refresh(userId);
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(" WHERE user_id=?");
        args.add(userId);
        if (space != null && !space.isBlank() && !"all".equals(space)) {
            spaces.requireAllowed(space);
            where.append(" AND space=?");
            args.add(space);
        }
        Map<String, Object> row = jdbc.queryForMap("SELECT COUNT(*) AS docs, COALESCE(SUM(chunk_count),0) AS chunks, SUM(CASE WHEN status='INDEXED' THEN 1 ELSE 0 END) AS indexed, SUM(CASE WHEN status='PENDING' THEN 1 ELSE 0 END) AS pending, SUM(CASE WHEN status='FAILED' THEN 1 ELSE 0 END) AS failed FROM document_meta" + where, args.toArray());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("docs", number(row.get("docs")));
        result.put("chunks", number(row.get("chunks")));
        result.put("indexed", number(row.get("indexed")));
        result.put("pending", number(row.get("pending")));
        result.put("failed", number(row.get("failed")));
        return result;
    }

    public Map<String, Object> importDirect(long userId, String space, String path, String content, String message) {
        if (content == null || content.isBlank() || content.length() > MAX_DOC_BYTES) {
            throw new HttpException(400, 40001, "content必填且不超过2MiB");
        }
        Path target = paths.target(space, path); // 复用路径穿越与链接校验
        IngestPaths.markdown(path, content); // 校验导航元数据与正文
        String original = null;
        boolean existed = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
        boolean wrote = false;
        String originalHead = null;
        DirectoryIndexService.IndexRefresh indexRefresh = null;
        List<Path> submittedPaths = new ArrayList<>();
        try {
            if (existed) {
                original = Files.readString(target, StandardCharsets.UTF_8);
            }
            String commit = null;
            GitExecutor.Lease lease = null;
            try {
                if (existed && content.equals(original)) { // 内容完全一致时无需重复提交
                    commit = git.head(); // 返回当前版本供前端展示
                } else { // 仅内容变化时进入单目标提交流程
                    lease = git.lock(); // 与审批共用一个串行写锁
                    git.checkTarget(target); // 只要求目标自身没有未提交删除或冲突，允许其他目录存在本地新增
                    originalHead = git.head();
                    Files.createDirectories(target.getParent());
                    wrote = true;
                    Files.writeString(target, content, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
                    indexRefresh = directoryIndex.refreshForCommit(space, parentPath(path)); // 提交前刷新所在目录与所有父级
                    submittedPaths.add(target);
                    for (Path index : indexRefresh.changed()) {
                        if (!submittedPaths.contains(index)) {
                            submittedPaths.add(index);
                        }
                    }
                    git.onlyPathsChanged(submittedPaths);
                    commit = git.commitPaths(submittedPaths, "direct-" + UUID.randomUUID().toString().substring(0, 12)); // 正文与索引同一个提交
                }
            } finally {
                if (lease != null) {
                    lease.close();
                }
            }
            upsert(userId, space, path, content, "INDEXED", documentId(space, path), Instant.now().toString(), IngestPaths.hash(content.getBytes(StandardCharsets.UTF_8)), 0);
            changes.record(userId, "HUMAN", "人工", "直接导入文档", path, "SUCCESS", commit, ChangeLogService.TYPE_WRITE, message == null ? "人工直接导入" : message, null);
            String id = documentId(space, path);
            try {
                reindex.start(userId, space, false); // 只排队增量索引，不阻塞导入响应
            } catch (RuntimeException ignored) {
                // 索引排队失败不影响已完成的 Git 提交；文档状态保留待索引
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", id);
            result.put("path", path);
            result.put("commitHash", commit);
            result.put("status", "COMMITTED");
            return result;
        } catch (IOException error) {
            if (indexRefresh != null && !directoryIndex.rollback(indexRefresh)) {
                LOG.warn("直接导入目录索引回滚受阻，path={}", path);
            }
            if (existed && original != null && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.writeString(target, original, StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING); // 失败恢复原正文
                } catch (IOException ignored) {
                    // 恢复失败也不能覆盖原始错误
                }
            } else if (!existed && wrote && Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(target)) {
                try {
                    if (IngestPaths.hash(Files.readAllBytes(target)).equals(IngestPaths.hash(content.getBytes(StandardCharsets.UTF_8)))) {
                        Files.delete(target); // 新建目标提交失败时只删除本次写入的同一内容
                    }
                } catch (IOException ignored) {
                    // 恢复失败也不能覆盖原始错误
                }
            }
            if (wrote && originalHead != null) {
                try {
                    List<Path> unstage = new ArrayList<>();
                    unstage.add(target);
                    if (indexRefresh != null) {
                        unstage.addAll(indexRefresh.changed());
                    }
                    git.unstagePaths(unstage, originalHead); // 只撤销本次正文与派生索引暂存
                } catch (IOException ignored) {
                    // 尽力恢复索引，不掩盖原始失败
                }
            }
            String detail = error.getMessage() == null ? "" : error.getMessage();
            LOG.warn("直接导入失败: {}: {}", error.getClass().getSimpleName(), detail, error); // 记录完整堆栈用于定位失败点
            if (detail.contains("忽略")) { // 内部派生目录缺少忽略规则属于可操作的仓库配置问题
                throw new HttpException(400, 40072, "记忆树缺少内部目录忽略规则（pending/conflicts/.index），请检查 .gitignore 后再导入"); // 明确需要修正的文件
            } // 忽略规则检查结束
            if (detail.contains("拒绝访问") || detail.toLowerCase(java.util.Locale.ROOT).contains("access denied")) { // 进程令牌无法写记忆树时给出明确恢复方式
                throw new HttpException(500, 50083, "应用没有记忆树写入权限，请关闭应用后用当前用户重新启动，或检查 memory-vault 目录权限"); // 指向可操作的修复方向
            } // 权限错误检查结束
            if (detail.contains("未提交") || detail.contains("冲突")) { // 目标自身被删除或冲突时需要用户先处理
                throw new HttpException(400, 40072, "目标文档存在未提交删除或冲突，请先在本地处理后再导入"); // 不再要求整个记忆树干净
            } // 目标状态检查结束
            throw new HttpException(500, 50072, "直接导入失败，请检查记忆树 Git 与目录权限"); // 其他文件系统失败保持脱敏
        }
    }

    public Map<String, Object> deleteDirect(long userId, String id) {
        Map<String, Object> document = get(userId, id); // 先验证归属与存在
        String space = String.valueOf(document.get("space"));
        String path = String.valueOf(document.get("path"));
        Path target = paths.target(space, path);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new HttpException(404, 40482, "文档不存在");
        }
        String original = null;
        String commit = null;
        String head = null;
        GitExecutor.Lease lease = null;
        DirectoryIndexService.IndexRefresh indexRefresh = null;
        List<Path> submittedPaths = new ArrayList<>();
        try {
            original = Files.readString(target, StandardCharsets.UTF_8);
            lease = git.lock();
            git.checkTarget(target); // 只要求目标自身没有冲突，其他目录的本地变更不阻塞删除
            head = git.head();
            Files.delete(target);
            indexRefresh = directoryIndex.refreshForCommit(space, parentPath(path)); // 提交前刷新所在目录与所有父级
            submittedPaths.add(target);
            for (Path index : indexRefresh.changed()) {
                if (!submittedPaths.contains(index)) {
                    submittedPaths.add(index);
                }
            }
            git.onlyPathsDeleted(target, indexRefresh.changed());
            commit = git.commitPaths(submittedPaths, "delete-" + UUID.randomUUID().toString().substring(0, 12)); // 删除与索引同一个提交
        } catch (IOException error) {
            if (original != null && !Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.writeString(target, original, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                } catch (IOException ignored) {
                    // 恢复失败不能覆盖原始错误
                }
            }
            if (indexRefresh != null && !directoryIndex.rollback(indexRefresh)) {
                LOG.warn("直接删除目录索引回滚受阻，path={}", path);
            }
            try {
                if (head != null && !submittedPaths.isEmpty()) {
                    git.unstagePaths(submittedPaths, head);
                }
            } catch (IOException ignored) {
                // 尽力恢复索引，不掩盖原始失败
            }
            String detail = error.getMessage() == null ? "" : error.getMessage();
            LOG.warn("直接删除失败: {}: {}", error.getClass().getSimpleName(), detail, error); // 记录完整堆栈用于定位失败点
            if (detail.contains("正忙")) { // 同JVM或跨进程已有提交者占用仓库锁时给出可重试提示
                throw new HttpException(409, 40900, "仓库正忙，请稍后重试");
            }
            if (detail.contains("拒绝访问") || detail.toLowerCase(java.util.Locale.ROOT).contains("access denied") || detail.contains("权限")) { // 权限问题需要用户处理目录访问
                throw new HttpException(500, 50083, "应用没有记忆树写入权限，请关闭后用当前用户重新启动应用，或检查 memory-vault 目录权限"); // 明确可操作的修复方向
            } // 权限检查结束
            if (detail.contains("冲突") || detail.contains("未提交") || detail.contains("变更")) { // 目标被外部改动时需要先人工处理
                throw new HttpException(400, 40072, "记忆树存在未提交变更或冲突，请先处理后再删除"); // 不要求整个记忆树干净
            } // 目标状态检查结束
            throw new HttpException(500, 50072, "删除文档失败，请检查记忆树 Git 与目录权限"); // 其他文件系统失败保持脱敏
        } finally {
            if (lease != null) {
                try {
                    lease.close();
                } catch (IOException e) {
                    // Handle the exception appropriately
                }
            }
        }
        jdbc.update("DELETE FROM document_favorite WHERE user_id=? AND document_id=?", userId, id);
        jdbc.update("DELETE FROM document_meta WHERE user_id=? AND id=?", userId, id);
        changes.record(userId, "HUMAN", "人工", "直接删除文档", path, "SUCCESS", commit, ChangeLogService.TYPE_WRITE, "人工确认删除并提交 Git", null);
        try {
            reindex.start(userId, space, false);
        } catch (RuntimeException ignored) {
            // 索引排队失败不影响已完成的删除提交
        }
        GitControlService.AutoPush sync = gitControl.pushAfterCommit(userId, "删除文档后自动同步云端"); // 本地删除提交后同步云端，失败不回滚删除
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        result.put("path", path);
        result.put("status", "DELETED");
        result.put("commitHash", commit);
        result.put("pushed", sync.pushed());
        result.put("syncStatus", sync.status());
        result.put("syncMessage", sync.message());
        return result;
    }

    public Map<String, Object> reindexOne(long userId, String id) {
        Map<String, Object> document = get(userId, id);
        String space = String.valueOf(document.get("space"));
        Map<String, Object> task = reindex.start(userId, space, false); // 单文档暂以空间增量实现
        return task;
    }

    private static String parentPath(String path) { // 返回文档所在目录，根目录为空串
        if (path == null) {
            return "";
        }
        int slash = path.replace('\\', '/').lastIndexOf('/');
        return slash < 0 ? "" : path.replace('\\', '/').substring(0, slash);
    }

    private void refresh(long userId) {
        long now = System.currentTimeMillis();
        if (now - lastScan < SCAN_TTL_MS) {
            return;
        }
        synchronized (this) {
            if (System.currentTimeMillis() - lastScan < SCAN_TTL_MS) {
                return;
            }
            for (String space : spaces.spaces().keySet()) {
                boolean known = !jdbc.queryForList("SELECT 1 FROM document_meta WHERE user_id=? AND space=? LIMIT 1", userId, space).isEmpty(); // 新目录从未录入过文档元数据
                scanSpace(userId, space);
                if (!known && indexedSpaces.add(space)) { // 只对首次出现且目录内有文档的空间排队一次索引
                    try {
                        reindex.start(userId, space, false); // 只排队全文增量，不阻塞文档列表响应
                    } catch (RuntimeException ignored) {
                        // 索引排队失败不影响文档列表，用户仍可在设置中手动重建
                    }
                }
            }
            lastScan = System.currentTimeMillis();
        }
    }

    private void scanSpace(long userId, String space) {
        Path root;
        try {
            root = spaces.resolve(space);
        } catch (RuntimeException error) {
            return;
        }
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Map<String, Integer> chunkCounts = chunkCounts(space);
        Set<String> present = new java.util.HashSet<>(); // 记录本次扫描真实存在的文档路径
        try (var stream = Files.walk(root, 20)) {
            List<Path> files = stream.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md"))
                    .filter(path -> !hidden(root.relativize(path)))
                    .limit(MAX_DOCS)
                    .toList();
            for (Path file : files) {
                String relative = root.relativize(file).toString().replace('\\', '/');
                present.add(relative); // 先登记真实存在再读取内容
                byte[] bytes;
                try {
                    if (Files.size(file) > MAX_DOC_BYTES) {
                        continue;
                    }
                    bytes = Files.readAllBytes(file);
                } catch (IOException error) {
                    continue;
                }
                String content = new String(bytes, StandardCharsets.UTF_8);
                String docId = documentId(space, relative);
                String updated = Instant.ofEpochMilli(Files.getLastModifiedTime(file).toMillis()).atOffset(ZoneOffset.UTC).toString();
                String status = chunkCounts.containsKey(relative) ? "INDEXED" : "PENDING"; // 空文档已在清单中同样算已索引
                upsert(userId, space, relative, content, status, docId, updated, IngestPaths.hash(bytes), chunkCounts.getOrDefault(relative, 0));
            }
            pruneMissing(userId, space, present); // 删除磁盘上已不存在的元数据，避免列表出现"文档不存在"
        } catch (IOException ignored) {
            // 单个空间扫描失败不影响其他空间
        }
    }

    private void pruneMissing(long userId, String space, Set<String> present) { // 只清理本空间已从磁盘消失的记录
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id,path FROM document_meta WHERE user_id=? AND space=?", userId, space); // 读取本空间全部已录入路径
        for (Map<String, Object> row : rows) { // 逐条对照本次真实文件集合
            String path = String.valueOf(row.get("path"));
            if (present.contains(path)) { // 磁盘仍存在的文档保持不变
                continue;
            }
            String id = String.valueOf(row.get("id"));
            jdbc.update("DELETE FROM document_favorite WHERE user_id=? AND document_id=?", userId, id); // 一并清理收藏关联
            jdbc.update("DELETE FROM document_meta WHERE user_id=? AND id=?", userId, id); // 移除失效元数据
        }
    }

    private Map<String, Integer> chunkCounts(String space) {
        try {
            Map<String, Object> payload = capability.post("/documents", Map.of("space", space));
            Object list = payload.get("documents");
            Map<String, Integer> counts = new LinkedHashMap<>();
            if (list instanceof List<?> documents) {
                for (Object item : documents) {
                    if (item instanceof Map<?, ?> doc) {
                        Object id = doc.get("doc_id");
                        Object count = doc.get("chunk_count");
                        if (id instanceof String key && count instanceof Number number) {
                            counts.put(key, number.intValue());
                        }
                    }
                }
            }
            return counts;
        } catch (RuntimeException error) {
            return Map.of();
        }
    }

    private void upsert(long userId, String space, String path, String content, String status) {
        String hash = IngestPaths.hash(content.getBytes(StandardCharsets.UTF_8));
        upsert(userId, space, path, content, status, documentId(space, path), Instant.now().toString(), hash, 0);
    }

    private void upsert(long userId, String space, String path, String content, String status, String id, String updatedAt, String hash, int chunkCount) {
        Frontmatter meta = frontmatter(content);
        jdbc.update("INSERT INTO document_meta(id,user_id,space,path,title,tags_json,status,size_bytes,chunk_count,content_hash,commit_hash,indexed_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET title=excluded.title,tags_json=excluded.tags_json,status=excluded.status,size_bytes=excluded.size_bytes,chunk_count=excluded.chunk_count,content_hash=excluded.content_hash,updated_at=excluded.updated_at,indexed_at=CASE WHEN excluded.status='INDEXED' THEN excluded.indexed_at ELSE document_meta.indexed_at END",
                id, userId, space, path, meta.title(), meta.tagsJson(), status, content.getBytes(StandardCharsets.UTF_8).length,
                chunkCount, hash, "", "INDEXED".equals(status) ? Instant.now().toString() : null, updatedAt);
    }

    private Map<String, Object> shape(Map<String, Object> row) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", row.get("id"));
        item.put("space", row.get("space"));
        item.put("path", row.get("path"));
        item.put("title", row.get("title"));
        item.put("tags", parseTags(String.valueOf(row.get("tags_json"))));
        item.put("status", row.get("status"));
        item.put("sizeBytes", row.get("size_bytes"));
        item.put("chunkCount", row.get("chunk_count"));
        item.put("contentHash", row.get("content_hash"));
        item.put("commit", row.get("commit_hash"));
        item.put("indexedAt", row.get("indexed_at"));
        item.put("updatedAt", row.get("updated_at"));
        item.put("favorite", number(row.get("favorite")) == 1);
        return item;
    }

    private static boolean hidden(Path relative) {
        for (Path part : relative) {
            String name = part.toString();
            if (name.startsWith(".") || "pending".equalsIgnoreCase(name) || "conflicts".equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    private static String documentId(String space, String path) {
        return IngestPaths.hash((space + "\u0000" + path).getBytes(StandardCharsets.UTF_8)).substring(0, 32);
    }

    private record Frontmatter(String title, String tagsJson) {} // 只保留列表需要的两个字段

    private static Frontmatter frontmatter(String content) {
        String title = "";
        String tags = "";
        String text = content;
        if (text.startsWith("---")) {
            int end = text.indexOf("\n---", 3);
            if (end > 0) {
                String block = text.substring(3, end);
                for (String line : block.split("\n")) {
                    int colon = line.indexOf(':');
                    if (colon <= 0) {
                        continue;
                    }
                    String key = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    String value = line.substring(colon + 1).trim();
                    if ("title".equals(key)) {
                        title = clean(value);
                    } else if ("tags".equals(key)) {
                        tags = value;
                    }
                }
                text = text.substring(Math.min(content.length(), end + 3));
            }
        }
        if (title.isBlank()) {
            for (String line : text.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("# ")) {
                    title = clean(trimmed.substring(2));
                    break;
                }
            }
        }
        return new Frontmatter(title.isBlank() ? "未命名文档" : title, tagsJson(tags));
    }

    private static String tagsJson(String raw) {
        List<String> values = new ArrayList<>();
        if (raw != null && !raw.isBlank()) {
            String cleaned = raw.replaceAll("<!--.*?-->", "").replaceAll("#.*$", "").trim().replaceAll("^\\[|\\]$", "");
            for (String item : cleaned.split("[,，]")) {
                String value = item.trim().replaceAll("^[\"']|[\"']$", "");
                if (!value.isBlank()) {
                    values.add(value);
                }
            }
        }
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(values);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            return "[]";
        }
    }

    private static String clean(String value) { // 去掉 Markdown 行尾注释与包裹引号
        if (value == null) {
            return "";
        }
        return value.replaceAll("<!--.*?-->", "").trim().replaceAll("^[\"']|[\"']$", "");
    }

    private static List<String> parseTags(String raw) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readValue(raw == null ? "[]" : raw, new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {});
        } catch (Exception error) {
            return List.of();
        }
    }

    private static long number(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }
}
