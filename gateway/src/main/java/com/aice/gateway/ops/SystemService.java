package com.aice.gateway.ops; // 概览、系统状态与设置服务
import com.aice.gateway.changelog.ChangeLogService; // 设置与备份写变更日志
import com.aice.gateway.common.HttpException; // 统一业务异常
import com.aice.gateway.ingest.IngestPaths; // 数据根目录
import com.aice.gateway.model.ModelConfigService; // 模型健康检查
import com.aice.gateway.retrieve.CapabilityClient; // 探测 Python 能力层
import java.io.IOException; // 文件错误
import java.lang.management.ManagementFactory; // JVM 运行信息
import java.net.URI; // 健康探测地址
import java.net.http.HttpClient; // 本机探测
import java.net.http.HttpRequest; // 请求
import java.net.http.HttpResponse; // 响应
import java.nio.charset.StandardCharsets; // 日志解码
import java.nio.file.Files; // 文件操作
import java.nio.file.Path; // 路径
import java.time.Duration; // 超时
import java.time.Instant; // 时间
import java.time.ZoneId; // 文件名时间
import java.time.format.DateTimeFormatter; // 格式化
import java.util.ArrayList; // 列表
import java.util.Comparator; // 排序
import java.util.LinkedHashMap; // 可空字段
import java.util.List; // 返回列表
import java.util.Locale; // 小写
import java.util.Map; // 返回对象
import java.util.Set; // 白名单
import java.util.stream.Stream; // 文件遍历
import org.springframework.beans.factory.annotation.Value; // 读取端口与日志路径
import org.springframework.jdbc.core.JdbcTemplate; // 业务库
import org.springframework.stereotype.Service; // 注册服务

@Service // 概览与系统信息只读聚合，备份与设置写操作保留审计
public class SystemService {
    private final JdbcTemplate jdbc;
    private final DocumentCatalogService documents;
    private final GitReadService git;
    private final ModelConfigService models;
    private final CapabilityClient capability;
    private final IngestPaths paths;
    private final ChangeLogService changes;
    private final String port;
    private final Path logDir;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private volatile long storageAt = 0; // 存储统计缓存
    private volatile Map<String, Object> storageCache = Map.of();

    public SystemService(JdbcTemplate jdbc, DocumentCatalogService documents, GitReadService git, ModelConfigService models,
            CapabilityClient capability, IngestPaths paths, ChangeLogService changes,
            @Value("${server.port:1008}") String port,
            @Value("${aice.logs.path:../runtime/logs}") String logPath) {
        this.jdbc = jdbc;
        this.documents = documents;
        this.git = git;
        this.models = models;
        this.capability = capability;
        this.paths = paths;
        this.changes = changes;
        this.port = port;
        this.logDir = Path.of(logPath).toAbsolutePath().normalize();
    }

    public Map<String, Object> overview(long userId, int days) {
        int window = days == 7 || days == 30 ? days : 14;
        String since = "-" + window + " days";
        Map<String, Object> stats = documents.stats(userId, "all");
        Map<String, Object> result = new LinkedHashMap<>();
        Map<String, Object> kpi = new LinkedHashMap<>();
        kpi.put("callsToday", count("SELECT COUNT(*) FROM tool_call WHERE user_id=? AND date(created_at)=date('now')", userId));
        kpi.put("chatToday", count("SELECT COUNT(*) FROM query_log WHERE user_id=? AND operation='chat' AND date(created_at)=date('now')", userId));
        kpi.put("docs", stats.get("docs"));
        kpi.put("chunks", stats.get("chunks"));
        kpi.put("pending", count("SELECT COUNT(*) FROM staged_ingest WHERE user_id=? AND status='STAGED'", userId));
        result.put("kpi", kpi);
        List<Map<String, Object>> chatTrend = jdbc.queryForList("SELECT substr(created_at,1,10) AS date, COUNT(*) AS count FROM query_log WHERE user_id=? AND operation='chat' AND julianday(created_at)>=julianday('now', ?) GROUP BY substr(created_at,1,10) ORDER BY date", userId, since);
        Map<String, Object> trends = new LinkedHashMap<>();
        trends.put("calls", jdbc.queryForList("SELECT substr(created_at,1,10) AS date, COUNT(*) AS count FROM tool_call WHERE user_id=? AND julianday(created_at)>=julianday('now', ?) GROUP BY substr(created_at,1,10) ORDER BY date", userId, since));
        trends.put("chat", chatTrend);
        trends.put("docs", jdbc.queryForList("SELECT substr(updated_at,1,10) AS date, COUNT(*) AS count FROM document_meta WHERE user_id=? AND julianday(updated_at)>=julianday('now', ?) GROUP BY substr(updated_at,1,10) ORDER BY date", userId, since));
        trends.put("chunks", jdbc.queryForList("SELECT substr(updated_at,1,10) AS date, COALESCE(SUM(chunk_count),0) AS count FROM document_meta WHERE user_id=? AND julianday(updated_at)>=julianday('now', ?) GROUP BY substr(updated_at,1,10) ORDER BY date", userId, since));
        trends.put("approvals", jdbc.queryForList("SELECT substr(created_at,1,10) AS date, COUNT(*) AS count FROM staged_ingest WHERE user_id=? AND julianday(created_at)>=julianday('now', ?) GROUP BY substr(created_at,1,10) ORDER BY date", userId, since));
        result.put("trend", chatTrend);
        result.put("trends", trends);
        result.put("spaces", jdbc.queryForList("SELECT space AS id, COUNT(*) AS docs, COALESCE(SUM(chunk_count),0) AS chunks FROM document_meta WHERE user_id=? GROUP BY space ORDER BY space", userId));
        result.put("folders", jdbc.queryForList("SELECT CASE WHEN instr(path,'/')>0 THEN substr(path,1,instr(path,'/')-1) ELSE '根目录' END AS name, COUNT(*) AS docs, COALESCE(SUM(chunk_count),0) AS chunks FROM document_meta WHERE user_id=? GROUP BY name ORDER BY chunks DESC, name", userId));
        result.put("storage", storage());
        result.put("latestCommit", git.latest());
        result.put("syncAt", scalar("SELECT MAX(updated_at) FROM change_log WHERE user_id=?", userId));
        return result;
    }

    public List<Map<String, Object>> notifications(long userId) {
        List<Map<String, Object>> items = new ArrayList<>();
        long pending = count("SELECT COUNT(*) FROM staged_ingest WHERE user_id=? AND status='STAGED'", userId);
        if (pending > 0) {
            items.add(notification("approval", "还有 " + pending + " 条待审批", "外部写入需要人工确认", "approvals"));
        }
        long usableModels = count("SELECT COUNT(*) FROM model_config WHERE user_id=? AND enabled=1 AND base_url IS NOT NULL AND base_url<>''", userId); // 只有至少一个可用模型才算配置完成
        if (usableModels == 0) { // 只有完全没有任何可用模型时才提示
            items.add(notification("model", "模型尚未配置", "在模型设置中填写 API 地址后才能生成回答", "models"));
        }
        long failed = count("SELECT COUNT(*) FROM index_task WHERE user_id=? AND status='error' AND julianday(created_at)>=julianday('now','-1 day')", userId); // 只提示最近的失败
        if (failed > 0) {
            items.add(notification("index", "有 " + failed + " 个索引任务失败", "可在设置或日志中查看并重试", "settings"));
        }
        Map<String, Object> stats = documents.stats(userId, "all"); // 文档存在但尚未建立索引时给出可操作提示
        long docs = stats.get("docs") instanceof Number value ? value.longValue() : 0; // 统计结果由文档服务提供
        long chunks = stats.get("chunks") instanceof Number value ? value.longValue() : 0; // 检索块数量为零表示索引未建立
        if (docs > 0 && chunks == 0) { // 索引为空无法检索
            items.add(notification("index", "知识库尚未建立索引", "在设置中重建索引后才能检索文档", "settings"));
        }
        return items;
    }

    public Map<String, Object> health(long userId) {
        List<Map<String, Object>> checks = new ArrayList<>();
        checks.add(check("JDK", System.getProperty("java.version"), "ok", "正常", null));
        String gitVersion = processVersion(List.of("git", "--version"));
        checks.add(check("Git", gitVersion, gitVersion.isBlank() ? "warn" : "ok", gitVersion.isBlank() ? "不可用" : "正常", null));
        boolean pythonOk = probePython();
        checks.add(check("Python", "内部能力层", pythonOk ? "ok" : "warn", pythonOk ? "正常" : "未启动", null));
        boolean indexOk = false;
        try {
            capability.post("/stats", Map.of()); // 能返回统计即说明索引可用
            indexOk = true;
        } catch (RuntimeException ignored) {
            // 索引未建立时明确显示待配置
        }
        checks.add(check("嵌入模型", indexOk ? "FTS + Vector" : "索引未就绪", indexOk ? "ok" : "warn", indexOk ? "正常" : "待重建", null));
        List<Map<String, Object>> configured = models.manage(userId);
        boolean modelOk = configured.stream().anyMatch(item -> item.get("baseUrl") instanceof String base && !base.isBlank());
        checks.add(check("云端模型", modelOk ? "已配置" : "未配置 API 地址", modelOk ? "ok" : "warn", modelOk ? "正常" : "待配置", "models"));
        long ok = checks.stream().filter(item -> "ok".equals(item.get("state"))).count();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checks", checks);
        result.put("score", ok + " / " + checks.size());
        return result;
    }

    public Map<String, Object> status(long userId) {
        Runtime runtime = Runtime.getRuntime();
        long used = runtime.totalMemory() - runtime.freeMemory();
        long uptime = ManagementFactory.getRuntimeMXBean().getUptime();
        long requests = count("SELECT COUNT(*) FROM query_log WHERE julianday(created_at)>=julianday('now','-1 minute')");
        Object latency = scalar("SELECT CAST(COALESCE(AVG(duration_ms),0) AS INTEGER) FROM query_log WHERE julianday(created_at)>=julianday('now','-5 minutes')");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("running", true);
        result.put("phase", "ready");
        result.put("port", port);
        result.put("uptimeMs", uptime);
        result.put("pid", ProcessHandle.current().pid());
        result.put("memoryUsedMb", used / (1024 * 1024));
        result.put("latencyMs", latency == null ? 0 : latency);
        result.put("requestsPerMinute", requests);
        result.put("latestCommit", git.latest());
        result.put("syncAt", scalar("SELECT MAX(updated_at) FROM change_log WHERE user_id=?", userId));
        return result;
    }

    public Map<String, Object> logs(int lines) {
        int limit = Math.max(1, Math.min(200, lines));
        List<Map<String, Object>> rows = new ArrayList<>();
        try {
            if (!Files.isDirectory(logDir)) {
                return Map.of("lines", rows, "source", logDir.toString(), "available", false);
            }
            List<Path> files;
            try (Stream<Path> stream = Files.list(logDir)) {
                files = stream.filter(Files::isRegularFile)
                        .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).contains("gateway") || path.getFileName().toString().endsWith(".log"))
                        .sorted(Comparator.comparingLong((Path path) -> path.toFile().lastModified()).reversed())
                        .limit(3)
                        .toList();
            }
            for (Path file : files) {
                List<String> content = Files.readAllLines(file, StandardCharsets.UTF_8);
                int from = Math.max(0, content.size() - limit);
                for (String line : content.subList(from, content.size())) {
                    rows.add(Map.of("at", file.getFileName().toString(), "level", "INFO", "message", line));
                }
                if (!rows.isEmpty()) {
                    break;
                }
            }
            return Map.of("lines", rows, "source", logDir.toString(), "available", true);
        } catch (IOException error) {
            return Map.of("lines", rows, "source", logDir.toString(), "available", false);
        }
    }

    public Map<String, Object> storage() {
        long now = System.currentTimeMillis();
        if (now - storageAt < 30_000 && !storageCache.isEmpty()) {
            return storageCache;
        }
        Path root = paths.root().getParent();
        long vault = size(paths.root());
        long index = size(root.resolve("runtime/index"));
        long model = size(root.resolve("runtime/model-cache"));
        long db = size(root.resolve("runtime/gateway"));
        long used = vault + index + model + db;
        Map<String, Object> parts = new LinkedHashMap<>();
        parts.put("content", vault);
        parts.put("index", index);
        parts.put("model", model);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("usedBytes", used);
        result.put("totalBytes", Math.max(used, 12L * 1024 * 1024 * 1024));
        result.put("parts", parts);
        result.put("vaultBytes", vault);
        result.put("indexBytes", index);
        result.put("dbBytes", db);
        storageCache = result;
        storageAt = now;
        return result;
    }

    public Map<String, Object> info() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("appVersion", "0.9.0");
        result.put("buildTime", "本地构建");
        result.put("gatewayVersion", "0.0.1-SNAPSHOT");
        result.put("indexVersion", "0.5.0");
        result.put("runtime", "Java " + System.getProperty("java.version"));
        result.put("dataRoot", paths.root().getParent().toString());
        result.put("components", List.of(
                Map.of("name", "Gateway", "version", "0.9.0"),
                Map.of("name", "Index", "version", "FTS5 + Chroma"),
                Map.of("name", "Desktop", "version", "WebView2")));
        return result;
    }

    public Map<String, Object> backup(long userId) {
        Path directory = paths.root().getParent().resolve("runtime/backups");
        try {
            Files.createDirectories(directory);
            String name = "aice-" + DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault()).format(Instant.now()) + ".db";
            Path target = directory.resolve(name);
            if (Files.exists(target)) {
                throw new HttpException(409, 40901, "备份文件已存在");
            }
            jdbc.execute("VACUUM INTO '" + target.toAbsolutePath().toString().replace("'", "''") + "'");
            long bytes = Files.size(target);
            changes.record(userId, "HUMAN", "人工", "备份数据库", name, "SUCCESS", null, ChangeLogService.TYPE_CONFIG, "生成 SQLite 在线备份", null);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", name);
            result.put("status", "done");
            result.put("path", target.toString());
            result.put("bytes", bytes);
            result.put("createdAt", Instant.now().toString());
            return result;
        } catch (IOException error) {
            throw new HttpException(500, 50072, "备份失败");
        }
    }

    public Map<String, Object> settings() {
        Map<String, Object> values = defaults();
        for (Map<String, Object> row : jdbc.queryForList("SELECT key,value FROM app_setting")) {
            values.put(String.valueOf(row.get("key")), row.get("value"));
        }
        return grouped(values);
    }

    public Map<String, Object> saveSettings(long userId, Map<String, Object> body) {
        if (body == null || body.isEmpty()) {
            throw new HttpException(400, 40001, "设置不能为空");
        }
        Map<String, Object> flat = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : body.entrySet()) {
            if (entry.getValue() instanceof Map<?, ?> group) {
                for (Map.Entry<?, ?> item : group.entrySet()) {
                    flat.put(entry.getKey() + "." + item.getKey(), item.getValue());
                }
            } else {
                flat.put(entry.getKey(), entry.getValue());
            }
        }
        Set<String> allowed = defaults().keySet();
        for (Map.Entry<String, Object> entry : flat.entrySet()) {
            if (!allowed.contains(entry.getKey())) {
                throw new HttpException(400, 40001, "未知设置项：" + entry.getKey());
            }
            String value = String.valueOf(entry.getValue() == null ? "" : entry.getValue());
            if (RuntimeSettings.CHAT_PERMISSION.equals(entry.getKey()) && !Set.of("read", "write").contains(value)) {
                throw new HttpException(400, 40001, "问答权限只能为 read 或 write"); // 只允许真实实现的两档能力
            }
            if (RuntimeSettings.JWT_TTL.equals(entry.getKey())) {
                try { // 会话有效期必须是明确整数秒
                    long seconds = Long.parseLong(value.trim()); // 解析保存值
                    if (seconds < RuntimeSettings.MIN_JWT_TTL || seconds > RuntimeSettings.MAX_JWT_TTL) { // 与读取侧共同约束区间
                        throw new NumberFormatException(); // 统一走参数错误分支
                    }
                } catch (NumberFormatException error) {
                    throw new HttpException(400, 40001, "会话有效期必须是 300 到 2592000 之间的整数秒"); // 不保存不可用配置
                }
            }
            int limit = RuntimeSettings.CHAT_PROMPT.equals(entry.getKey()) ? RuntimeSettings.MAX_PROMPT_CHARS : 500; // 提示词允许更长正文
            if (value.length() > limit) {
                throw new HttpException(400, 40001, "设置值过长");
            }
            jdbc.update("INSERT INTO app_setting(key,value,updated_at) VALUES(?,?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value,updated_at=excluded.updated_at", entry.getKey(), value, Instant.now().toString());
        }
        changes.record(userId, "HUMAN", "人工", "保存设置", String.join(",", flat.keySet()), "SUCCESS", null, ChangeLogService.TYPE_CONFIG, "设置项已更新", null);
        return settings();
    }

    private Map<String, Object> grouped(Map<String, Object> values) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String key : values.keySet()) {
            int dot = key.indexOf('.');
            String group = dot < 0 ? "general" : key.substring(0, dot);
            String name = dot < 0 ? key : key.substring(dot + 1);
            @SuppressWarnings("unchecked")
            Map<String, Object> bucket = (Map<String, Object>) result.computeIfAbsent(group, ignored -> new LinkedHashMap<>());
            bucket.put(name, values.get(key));
        }
        return result;
    }

    private static Map<String, Object> defaults() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("general.theme", "light");
        values.put("general.accent", "blue");
        values.put("general.language", "zh-CN");
        values.put("general.startPage", "home");
        values.put("general.density", "comfortable");
        values.put("general.reduceMotion", "false");
        values.put("service.autoRestart", "false");
        values.put("service.logLevel", "info");
        values.put("service.idleTimeout", "0");
        values.put("storage.backupDir", "runtime/backups");
        values.put("security.jwtTtl", "3600");
        values.put("security.auditRetention", "180");
        values.put("security.requireApproval", "true");
        values.put("security.apiAccess", "true");
        values.put("chat.permission", "read");
        values.put("chat.systemPrompt", "");
        return values;
    }

    private boolean probePython() {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:8000/health")).timeout(Duration.ofSeconds(2)).GET().build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception error) {
            return false;
        }
    }

    private static String processVersion(List<String> command) {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            String text = new String(process.getInputStream().readNBytes(4096), StandardCharsets.UTF_8).strip();
            process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
            return text;
        } catch (Exception error) {
            return "";
        }
    }

    private long size(Path root) {
        if (root == null || !Files.isDirectory(root)) {
            return 0;
        }
        long total = 0;
        int seen = 0;
        try (Stream<Path> stream = Files.walk(root, 12)) {
            for (Path path : stream.toList()) {
                if (++seen > 20_000) {
                    break;
                }
                if (Files.isRegularFile(path)) {
                    try {
                        total += Files.size(path);
                    } catch (IOException ignored) {
                        // 单个文件失败不影响整体统计
                    }
                }
            }
        } catch (IOException | SecurityException ignored) {
            // 不可访问目录不阻塞概览
        }
        return total;
    }

    private long count(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        return value == null ? 0 : value;
    }

    private Object scalar(String sql, Object... args) {
        try {
            return jdbc.queryForObject(sql, Object.class, args);
        } catch (RuntimeException error) {
            return null;
        }
    }

    private static Map<String, Object> notification(String type, String title, String body, String link) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", type + "-" + Math.abs(title.hashCode()));
        item.put("type", type);
        item.put("title", title);
        item.put("body", body);
        item.put("read", false);
        item.put("link", link);
        item.put("createdAt", Instant.now().toString());
        return item;
    }

    private static Map<String, Object> check(String name, String version, String state, String text, String action) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", name);
        item.put("version", version);
        item.put("state", state);
        item.put("text", text);
        item.put("action", action);
        return item;
    }
}
