package com.aice.gateway.model; // 模型配置管理与问答上游解析
import com.aice.gateway.common.HttpException; // 复用统一业务异常
import com.fasterxml.jackson.databind.JsonNode; // 解析 OpenAI 兼容模型列表
import com.fasterxml.jackson.databind.ObjectMapper; // 序列化模型能力供轻量接口使用
import java.net.URI; // 校验 OpenAI 兼容地址
import java.net.http.HttpClient; // 使用真实连接测试
import java.net.http.HttpRequest; // 构造最小探测请求
import java.net.http.HttpResponse; // 读取探测状态
import java.time.Duration; // 控制测试超时
import java.time.Instant; // 记录测试时间
import java.util.ArrayList; // 组装返回列表
import java.util.LinkedHashMap; // 保留可空字段
import java.util.List; // 表达模型集合
import java.util.Map; // 表达轻量能力对象
import java.util.UUID; // 生成稳定模型编号
import java.util.concurrent.TimeUnit; // 统一毫秒耗时
import org.springframework.beans.factory.annotation.Value; // 读取部署环境中的默认上游
import org.springframework.jdbc.core.JdbcTemplate; // 访问业务库
import org.springframework.stereotype.Service; // 注册服务

@Service // 模型配置成为问答模型的唯一真实来源
public class ModelConfigService {
    public record Upstream(String model, String baseUrl, String apiKey, int maxTokens, int contextWindow, int timeoutSeconds, double temperature) {} // 传给 Python 的真实上游参数含上下文窗口
    private final JdbcTemplate jdbc; // 共享业务库
    private final ObjectMapper json; // 轻量能力接口复用
    private final String defaultBase; // 部署环境默认地址
    private final String defaultKey; // 部署环境默认密钥
    private final String defaultModel; // 部署环境默认模型名
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build(); // 测试连接不跟随重定向

    public ModelConfigService(JdbcTemplate jdbc, ObjectMapper json,
            @Value("${AICE_LLM_BASE_URL:}") String defaultBase,
            @Value("${AICE_LLM_API_KEY:}") String defaultKey,
            @Value("${AICE_LLM_MODEL:}") String defaultModel) {
        this.jdbc = jdbc;
        this.json = json;
        this.defaultBase = defaultBase == null ? "" : defaultBase.trim();
        this.defaultKey = defaultKey == null ? "" : defaultKey.trim();
        this.defaultModel = defaultModel == null ? "" : defaultModel.trim();
    }

    public synchronized void ensureDefaults(long userId) { // 首次访问时预置两条可用模型，避免空列表
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM model_config WHERE user_id=?", Integer.class, userId);
        if (count != null && count > 0) {
            return;
        }
        String base = defaultBase;
        String suffix = "-u" + userId; // 默认模型编号按用户隔离，避免多账户主键冲突
        insert(userId, "aice-chat" + suffix, defaultModel.isBlank() ? "本地问答模型" : defaultModel,
                "OpenAI 兼容", base, defaultKey, defaultModel.isBlank() ? "aice-chat" : defaultModel,
                8192, 0.3, 2048, 60, "chat", true, true);
        insert(userId, "aice-chat-long" + suffix, "长上下文模型", "OpenAI 兼容", base, defaultKey,
                defaultModel.isBlank() ? "aice-chat-long" : defaultModel, 32768, 0.5, 4096, 90, "chat", true, false);
    }

    private void insert(long userId, String id, String name, String provider, String base, String key,
            String modelName, int context, double temperature, int maxTokens, int timeout, String purpose,
            boolean enabled, boolean isDefault) {
        jdbc.update("INSERT INTO model_config(id,user_id,name,provider,base_url,api_key,model_name,context_window,temperature,max_tokens,timeout_seconds,purpose,enabled,is_default,status) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                id, userId, name, provider, base, key, modelName, context, temperature, maxTokens, timeout, purpose,
                enabled ? 1 : 0, isDefault ? 1 : 0, base.isBlank() ? "unconfigured" : "unknown");
    }

    public List<Map<String, Object>> manage(long userId) { // 管理页完整配置，密钥只返回掩码
        ensureDefaults(userId);
        return jdbc.queryForList("SELECT id,name,provider,base_url,api_key,model_name,context_window,temperature,max_tokens,timeout_seconds,purpose,enabled,is_default,status,last_tested_at,last_latency_ms,created_at,updated_at FROM model_config WHERE user_id=? ORDER BY is_default DESC, created_at, id", userId)
                .stream().map(this::shape).toList();
    }

    public List<Map<String, Object>> publicModels(long userId) { // 问答下拉只需要轻量能力
        ensureDefaults(userId);
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT id,model_name,context_window,enabled,is_default FROM model_config WHERE user_id=? AND enabled=1 ORDER BY is_default DESC, created_at, id", userId)) {
            boolean stream = true;
            Map<String, Object> capability = new LinkedHashMap<>();
            capability.put("stream", stream);
            capability.put("tools", false);
            capability.put("context", ((Number) row.get("context_window")).intValue());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.get("id"));
            item.put("name", row.get("model_name"));
            item.put("isDefault", ((Number) row.get("is_default")).intValue() == 1);
            item.put("capability", capability);
            result.add(item);
        }
        return result;
    }

    public Map<String, Object> get(long userId, String id) { // 单个模型详情
        ensureDefaults(userId);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id,name,provider,base_url,api_key,model_name,context_window,temperature,max_tokens,timeout_seconds,purpose,enabled,is_default,status,last_tested_at,last_latency_ms,created_at,updated_at FROM model_config WHERE user_id=? AND id=?", userId, id);
        if (rows.isEmpty()) {
            throw new HttpException(404, 40401, "模型不存在");
        }
        return shape(rows.getFirst());
    }

    public Upstream upstream(long userId, String requestedId) { // 问答真正使用的上游配置
        ensureDefaults(userId);
        String id = requestedId;
        if (id == null || id.isBlank()) {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT id FROM model_config WHERE user_id=? AND enabled=1 ORDER BY is_default DESC, created_at, id LIMIT 1", userId);
            if (rows.isEmpty()) {
                throw new HttpException(400, 40001, "没有可用的问答模型");
            }
            id = String.valueOf(rows.getFirst().get("id"));
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id,base_url,api_key,model_name,max_tokens,context_window,timeout_seconds,temperature FROM model_config WHERE user_id=? AND id=? AND enabled=1", userId, id);
        if (rows.isEmpty() && ("aice-chat".equals(id) || "aice-chat-long".equals(id))) { // 兼容旧前端与静态模型编号
            rows = jdbc.queryForList("SELECT id,base_url,api_key,model_name,max_tokens,context_window,timeout_seconds,temperature FROM model_config WHERE user_id=? AND id=? AND enabled=1", userId, id + "-u" + userId);
        }
        if (rows.isEmpty()) {
            throw new HttpException(400, 40001, "model必须为已启用的模型编号");
        }
        Map<String, Object> row = rows.getFirst();
        String base = text(row.get("base_url"));
        return new Upstream(text(row.get("model_name")), base, text(row.get("api_key")),
                ((Number) row.get("max_tokens")).intValue(), ((Number) row.get("context_window")).intValue(),
                ((Number) row.get("timeout_seconds")).intValue(),
                ((Number) row.get("temperature")).doubleValue()); // 空地址也交给生成层返回统一 503，前置校验不替代真实连接
    }

    public Map<String, Object> create(long userId, Map<String, Object> body) { // 新增模型配置
        ensureDefaults(userId);
        String name = text(body.get("name"));
        if (name.isBlank() || name.length() > 120) {
            throw new HttpException(400, 40001, "name必填且最多120字");
        }
        String base = validatedBase(text(body.get("baseUrl")), true);
        String key = text(body.get("apiKey"));
        String modelName = text(body.get("modelName"));
        if (modelName.isBlank()) {
            modelName = name;
        }
        String id = "model-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO model_config(id,user_id,name,provider,base_url,api_key,model_name,context_window,temperature,max_tokens,timeout_seconds,purpose,enabled,is_default,status) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                id, userId, name, text(body.get("provider")), base, key, modelName,
                integer(body.get("contextWindow"), 8192, 512, 1_000_000), decimal(body.get("temperature"), 0.3),
                integer(body.get("maxTokens"), 0, 0, 32768), integer(body.get("timeoutSeconds"), 60, 1, 600),
                purpose(body.get("purpose")), booleanValue(body.get("enabled"), true), 0, base.isBlank() ? "unconfigured" : "unknown");
        return get(userId, id);
    }

    public Map<String, Object> update(long userId, String id, Map<String, Object> body) { // 保存配置，缺省密钥保留原值
        get(userId, id);
        Map<String, Object> current = jdbc.queryForMap("SELECT api_key FROM model_config WHERE user_id=? AND id=?", userId, id);
        String key = body.containsKey("apiKey") ? text(body.get("apiKey")) : text(current.get("api_key"));
        String base = validatedBase(text(body.get("baseUrl")), true);
        String name = text(body.get("name"));
        if (name.isBlank()) {
            name = text(body.get("modelName"));
        }
        jdbc.update("UPDATE model_config SET name=?,provider=?,base_url=?,api_key=?,model_name=?,context_window=?,temperature=?,max_tokens=?,timeout_seconds=?,purpose=?,enabled=?,status=?,updated_at=? WHERE user_id=? AND id=?",
                name.isBlank() ? id : name, text(body.get("provider")), base, key, text(body.get("modelName")),
                integer(body.get("contextWindow"), 8192, 512, 1_000_000), decimal(body.get("temperature"), 0.3),
                integer(body.get("maxTokens"), 0, 0, 32768), integer(body.get("timeoutSeconds"), 60, 1, 600),
                purpose(body.get("purpose")), booleanValue(body.get("enabled"), true) ? 1 : 0,
                base.isBlank() ? "unconfigured" : "unknown", Instant.now().toString(), userId, id);
        return get(userId, id);
    }

    public Map<String, Object> setDefault(long userId, String id) { // 同一用户只保留一个默认模型
        get(userId, id);
        jdbc.update("UPDATE model_config SET is_default=0 WHERE user_id=?", userId);
        jdbc.update("UPDATE model_config SET is_default=1,enabled=1,updated_at=? WHERE user_id=? AND id=?", Instant.now().toString(), userId, id);
        return get(userId, id);
    }

    public Map<String, Object> test(long userId, String id) { // 真实探测 OpenAI 兼容模型端点
        Map<String, Object> config = get(userId, id);
        String base = text(config.get("baseUrl"));
        if (base.isBlank()) {
            throw new HttpException(400, 40001, "模型未配置 API 地址");
        }
        String key = jdbc.queryForObject("SELECT api_key FROM model_config WHERE user_id=? AND id=?", String.class, userId, id);
        long started = System.nanoTime();
        int status;
        String message;
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + "/models")).timeout(Duration.ofSeconds(5)).GET();
            if (key != null && !key.isBlank()) {
                builder.header("Authorization", "Bearer " + key);
            }
            HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            status = response.statusCode();
            message = status >= 200 && status < 300 ? "连接正常" : "上游返回 " + status;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            status = 0;
            message = "测试被中断";
        } catch (Exception error) {
            status = 0;
            message = "连接失败：地址不可达或超时";
        }
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        String state = status >= 200 && status < 300 ? "ok" : "error";
        jdbc.update("UPDATE model_config SET status=?,last_tested_at=?,last_latency_ms=?,updated_at=? WHERE user_id=? AND id=?",
                state, Instant.now().toString(), elapsed, Instant.now().toString(), userId, id);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", "ok".equals(state));
        result.put("status", status);
        result.put("latencyMs", elapsed);
        result.put("message", message);
        return result;
    }

    public Map<String, Object> probe(long userId, Map<String, Object> body) { // 识别上游可用模型，供“识别上游模型”按钮使用
        String base = text(body.get("baseUrl"));
        String id = text(body.get("id"));
        String key = text(body.get("apiKey"));
        if (base.isBlank() && !id.isBlank()) {
            base = text(get(userId, id).get("baseUrl"));
        }
        if (base.isBlank()) {
            throw new HttpException(400, 40001, "API 地址不能为空");
        }
        if (key.isBlank() && !id.isBlank()) {
            try {
                key = jdbc.queryForObject("SELECT api_key FROM model_config WHERE user_id=? AND id=?", String.class, userId, id);
            } catch (RuntimeException ignored) {
                key = "";
            }
        }
        String address = validatedBase(base, false);
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(address + "/models")).timeout(Duration.ofSeconds(8)).GET();
            if (key != null && !key.isBlank()) {
                builder.header("Authorization", "Bearer " + key);
            }
            HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new HttpException(502, 50201, "上游返回 HTTP " + response.statusCode());
            }
            JsonNode root = json.readTree(response.body());
            List<String> models = new ArrayList<>();
            JsonNode data = root == null ? null : root.get("data");
            if (data != null && data.isArray()) {
                for (JsonNode node : data) {
                    String name = node.path("id").asText("");
                    if (!name.isBlank() && !models.contains(name)) {
                        models.add(name);
                    }
                }
            }
            JsonNode nativeModels = root == null ? null : root.get("models");
            if (nativeModels != null && nativeModels.isArray()) {
                for (JsonNode node : nativeModels) {
                    String name = node.path("name").asText(node.path("model").asText(""));
                    if (!name.isBlank() && !models.contains(name)) {
                        models.add(name);
                    }
                }
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("models", models);
            result.put("count", models.size());
            result.put("baseUrl", address);
            return result;
        } catch (HttpException error) {
            throw error;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new HttpException(502, 50202, "识别被中断");
        } catch (Exception error) {
            throw new HttpException(502, 50203, "无法读取上游模型列表");
        }
    }

    public Map<String, Object> stats(long userId, String id) { // 用问答审计聚合调用数据
        get(userId, id);
        long since = System.currentTimeMillis() - 24L * 3600 * 1000;
        String from = Instant.ofEpochMilli(since).toString();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT COUNT(*) AS calls, COALESCE(AVG(duration_ms),0) AS avg_ms, SUM(CASE WHEN status>=400 THEN 1 ELSE 0 END) AS errors FROM query_log WHERE user_id=? AND operation='chat' AND julianday(created_at)>=julianday(?)", userId, from);
        Map<String, Object> row = rows.getFirst();
        long calls = ((Number) row.get("calls")).longValue();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("calls", calls);
        result.put("avgLatencyMs", ((Number) row.get("avg_ms")).longValue());
        result.put("errorRate", calls == 0 ? 0 : Math.round(((Number) row.get("errors")).doubleValue() / calls * 1000) / 10.0);
        result.put("gpuTemp", null);
        return result;
    }

    public void delete(long userId, String id) { // 仅允许删除非默认模型
        Map<String, Object> config = get(userId, id);
        if (Boolean.TRUE.equals(config.get("isDefault"))) { // shape() 返回布尔标记，不能按数值强制转换
            throw new HttpException(409, 40901, "默认模型不能删除，请先切换默认");
        }
        jdbc.update("DELETE FROM model_config WHERE user_id=? AND id=?", userId, id);
    }

    private Map<String, Object> shape(Map<String, Object> row) { // 把数据库行转换为接口字段
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", row.get("id"));
        item.put("name", row.get("name"));
        item.put("provider", row.get("provider"));
        item.put("baseUrl", row.get("base_url"));
        item.put("keyMasked", mask(text(row.get("api_key"))));
        item.put("modelName", row.get("model_name"));
        item.put("contextWindow", row.get("context_window"));
        item.put("temperature", row.get("temperature"));
        item.put("maxTokens", row.get("max_tokens"));
        item.put("timeoutSeconds", row.get("timeout_seconds"));
        item.put("purpose", row.get("purpose"));
        item.put("enabled", ((Number) row.get("enabled")).intValue() == 1);
        item.put("isDefault", ((Number) row.get("is_default")).intValue() == 1);
        item.put("status", row.get("status"));
        item.put("lastTestedAt", row.get("last_tested_at"));
        item.put("lastLatencyMs", row.get("last_latency_ms"));
        item.put("createdAt", row.get("created_at"));
        item.put("updatedAt", row.get("updated_at"));
        return item;
    }

    private static String mask(String key) {
        if (key == null || key.isBlank()) {
            return "";
        }
        if (key.length() <= 8) {
            return "••••";
        }
        return key.substring(0, 4) + "••••" + key.substring(key.length() - 4);
    }

    private static String validatedBase(String value, boolean allowBlank) { // 只接受 http/https 根地址
        if (value == null || value.isBlank()) {
            if (allowBlank) {
                return "";
            }
            throw new HttpException(400, 40001, "API 地址不能为空");
        }
        try {
            URI uri = URI.create(value.trim());
            if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())) || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                throw new IllegalArgumentException();
            }
            return uri.toString().replaceAll("/$", "");
        } catch (IllegalArgumentException error) {
            throw new HttpException(400, 40001, "API 地址必须是 http(s) 根地址");
        }
    }

    private static String purpose(Object value) {
        String text = text(value);
        return List.of("chat", "embedding", "rerank").contains(text) ? text : "chat";
    }

    private static int integer(Object value, int fallback, int min, int max) {
        try {
            int parsed = value == null ? fallback : Integer.parseInt(String.valueOf(value));
            return Math.max(min, Math.min(max, parsed));
        } catch (NumberFormatException error) {
            return fallback;
        }
    }

    private static double decimal(Object value, double fallback) {
        try {
            double parsed = value == null ? fallback : Double.parseDouble(String.valueOf(value));
            return parsed < 0 ? 0 : Math.min(1, parsed);
        } catch (NumberFormatException error) {
            return fallback;
        }
    }

    private static boolean booleanValue(Object value, boolean fallback) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        return value == null ? fallback : Boolean.parseBoolean(String.valueOf(value));
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }
}