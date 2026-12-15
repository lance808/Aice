package com.aice.gateway.tool; // 工具接入服务
import com.aice.gateway.changelog.ChangeLogService; // 权限变更写日志
import com.aice.gateway.common.HttpException; // 统一业务异常
import com.aice.gateway.key.ApiKeyService; // 复用 API Key 生命周期
import java.net.URI; // 探测地址
import java.net.http.HttpClient; // 测试连接
import java.net.http.HttpRequest; // 请求
import java.net.http.HttpResponse; // 响应
import java.time.Duration; // 超时
import java.time.Instant; // 时间
import java.util.ArrayList; // 列表
import java.util.LinkedHashMap; // 可空字段
import java.util.List; // 返回列表
import java.util.Map; // 返回对象
import java.util.Set; // 能力白名单
import java.util.UUID; // 工具编号
import java.util.concurrent.TimeUnit; // 毫秒
import org.springframework.beans.factory.annotation.Value; // 端口
import org.springframework.jdbc.core.JdbcTemplate; // 业务库
import org.springframework.stereotype.Service; // 注册服务

@Service // 工具注册、能力授权与调用记录
public class ToolService {
    private static final Set<String> CAPS = Set.of("read", "write", "delete"); // 读取、写入与需要单独授权的删除
    private final JdbcTemplate jdbc;
    private final ApiKeyService keys;
    private final ChangeLogService changes;
    private final com.aice.gateway.key.SpaceResolver resolver; // 校验工具允许空间
    private final String port;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build();

    public ToolService(JdbcTemplate jdbc, ApiKeyService keys, ChangeLogService changes,
            com.aice.gateway.key.SpaceResolver resolver,
            @Value("${server.port:1008}") String port) {
        this.jdbc = jdbc;
        this.keys = keys;
        this.changes = changes;
        this.resolver = resolver;
        this.port = port;
    }

    public List<Map<String, Object>> list(long userId) {
        List<Map<String, Object>> tools = jdbc.queryForList("SELECT id,name,kind,endpoint,description,status,created_at,updated_at FROM tool WHERE user_id=? ORDER BY created_at,id", userId);
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> tool : tools) {
            result.add(shapeTool(userId, tool));
        }
        return result;
    }

    public Map<String, Object> create(long userId, Map<String, Object> body) {
        String name = text(body.get("name")).trim();
        if (name.isBlank() || name.length() > 100) {
            throw new HttpException(400, 40001, "name必填且最多100字");
        }
        String kind = "HTTP".equalsIgnoreCase(text(body.get("kind"))) ? "HTTP" : "MCP";
        String endpoint = text(body.get("endpoint"));
        if ("HTTP".equals(kind)) { // 只有 HTTP 工具需要真实可达地址
            if (endpoint.isBlank()) {
                throw new HttpException(400, 40001, "HTTP 接入必须填写服务端点");
            }
            if (endpoint.length() > 500) {
                throw new HttpException(400, 40001, "endpoint过长");
            }
            validateHttpEndpoint(endpoint);
        } else {
            endpoint = "mcp://local"; // MCP 客户端由 Aice 提供端点，来源标识固定
        }
        Integer duplicates = jdbc.queryForObject("SELECT COUNT(*) FROM tool WHERE user_id=? AND name=?", Integer.class, userId, name);
        if (duplicates != null && duplicates > 0) { // 同一用户工具名唯一，避免令牌无法辨认
            throw new HttpException(409, 40901, "工具名称已存在");
        }
        Set<String> caps = caps(body.get("caps"));
        String space = text(body.get("space"));
        if (space.isBlank()) {
            space = "personal";
        }
        if (!"*".equals(space)) { // 星号表示全部空间，其余标识必须在白名单内
            resolver.requireAllowed(space);
        }
        String id = "tool-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO tool(id,user_id,name,kind,endpoint,description,status,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?)",
                id, userId, name, kind, endpoint, text(body.get("description")), "connected", Instant.now().toString(), Instant.now().toString());
        for (String capability : caps) {
            jdbc.update("INSERT INTO tool_capability(tool_id,capability,enabled) VALUES(?,?,1)", id, capability);
        }
        ApiKeyService.Created created = keys.create(userId, new ApiKeyService.CreateRequest(writeScope(caps) ? "write" : "read", space));
        jdbc.update("UPDATE api_key SET name=?,tool_id=?,capabilities_json=?,rate_limit_per_min=? WHERE id=?", name, id,
                json(caps), intValue(body.get("rateLimitPerMin"), 120), created.id());
        changes.record(userId, "HUMAN", "人工", "新增工具", name, "SUCCESS", null, ChangeLogService.TYPE_TOOL, "签发工具令牌（明文仅本次返回）", null);
        Map<String, Object> result = shapeTool(userId, jdbc.queryForMap("SELECT id,name,kind,endpoint,description,status,created_at,updated_at FROM tool WHERE id=?", id));
        result.put("key", created.key()); // 明文只返回一次
        result.put("mcpEndpoint", "http://127.0.0.1:" + port + "/mcp"); // 直接给出可粘贴的 MCP 地址
        result.put("mcpHeader", "X-API-Key"); // 认证头固定
        return result;
    }

    private static void validateHttpEndpoint(String endpoint) { // 只接受无凭据的 http(s) 地址
        try {
            java.net.URI uri = java.net.URI.create(endpoint);
            boolean http = "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
            if (!http || uri.getHost() == null || uri.getRawUserInfo() != null) {
                throw new HttpException(400, 40001, "HTTP 端点必须是 http(s):// 地址且不能包含用户名密码");
            }
        } catch (IllegalArgumentException error) {
            throw new HttpException(400, 40001, "HTTP 端点格式不合法");
        }
    }

    public Map<String, Object> patch(long userId, String id, Map<String, Object> body) {
        owned(userId, id);
        String status = text(body.get("status"));
        if (!status.isBlank() && !Set.of("connected", "paused", "disconnected").contains(status)) {
            throw new HttpException(400, 40001, "status不合法");
        }
        jdbc.update("UPDATE tool SET name=COALESCE(NULLIF(?,''),name),status=COALESCE(NULLIF(?,''),status),endpoint=COALESCE(NULLIF(?,''),endpoint),updated_at=? WHERE user_id=? AND id=?",
                text(body.get("name")), status, text(body.get("endpoint")), Instant.now().toString(), userId, id);
        return shapeTool(userId, jdbc.queryForMap("SELECT id,name,kind,endpoint,description,status,created_at,updated_at FROM tool WHERE id=?", id));
    }

    public Map<String, Object> capabilities(long userId, String id, Map<String, Object> body) {
        owned(userId, id);
        Set<String> caps = caps(body.get("caps"));
        String space = text(body.get("space")); // 兼容单空间字段
        if (body.get("spaces") instanceof List<?> list && !list.isEmpty()) { // 桌面权限弹窗使用数组
            space = text(list.getFirst());
        }
        if (!space.isBlank() && !"*".equals(space)) { // 全新空间标识必须仍在白名单内
            resolver.requireAllowed(space);
        }
        jdbc.update("DELETE FROM tool_capability WHERE tool_id=?", id);
        for (String capability : caps) {
            jdbc.update("INSERT INTO tool_capability(tool_id,capability,enabled) VALUES(?,?,1)", id, capability);
        }
        Integer rate = intValue(body.get("rateLimitPerMin"), 120);
        jdbc.update("UPDATE api_key SET capabilities_json=?,rate_limit_per_min=?,scope=?,space=COALESCE(NULLIF(?,''),space) WHERE user_id=? AND tool_id=? AND revoked=0",
                json(caps), rate, writeScope(caps) ? "write" : "read", space, userId, id);
        changes.record(userId, "HUMAN", "人工", "更新工具权限", id, "SUCCESS", null, ChangeLogService.TYPE_TOOL, "能力：" + String.join(",", caps), null);
        return shapeTool(userId, jdbc.queryForMap("SELECT id,name,kind,endpoint,description,status,created_at,updated_at FROM tool WHERE id=?", id));
    }

    public Map<String, Object> test(long userId, String id) {
        Map<String, Object> tool = owned(userId, id);
        String endpoint = text(tool.get("endpoint"));
        long started = System.nanoTime();
        boolean ok = false;
        String message;
        if (endpoint.startsWith("http://") || endpoint.startsWith("https://")) {
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(3)).GET().build();
                HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
                ok = response.statusCode() < 500;
                message = ok ? "连接正常" : "上游返回 " + response.statusCode();
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                message = "测试被中断";
            } catch (Exception error) {
                message = "连接失败：端点不可达或超时";
            }
        } else {
            message = "MCP 端点探测暂未实现，请通过客户端验证";
        }
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", ok);
        result.put("latencyMs", elapsed);
        result.put("message", message);
        return result;
    }

    public Map<String, Object> calls(long userId, String toolId, int page, int size) {
        int safeSize = Math.max(1, Math.min(100, size));
        int safePage = Math.max(1, page);
        String where = toolId == null || toolId.isBlank() ? "" : " AND c.tool_id=?";
        Object[] args = toolId == null || toolId.isBlank() ? new Object[]{userId, safeSize, (safePage - 1) * safeSize}
                : new Object[]{userId, toolId, safeSize, (safePage - 1) * safeSize};
        List<Map<String, Object>> items = jdbc.queryForList("SELECT c.id,COALESCE(t.name,c.tool_id) AS tool,c.capability,c.target,c.duration_ms AS durationMs,c.result,c.created_at AS at FROM tool_call c LEFT JOIN tool t ON t.id=c.tool_id WHERE c.user_id=?" + where + " ORDER BY c.created_at DESC,c.id DESC LIMIT ? OFFSET ?", args);
        Integer total = jdbc.queryForObject("SELECT COUNT(*) FROM tool_call WHERE user_id=?" + (toolId == null || toolId.isBlank() ? "" : " AND tool_id=?"), Integer.class, toolId == null || toolId.isBlank() ? new Object[]{userId} : new Object[]{userId, toolId});
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", total == null ? 0 : total);
        result.put("items", items);
        return result;
    }

    public Map<String, Object> stats(long userId) {
        Map<String, Object> row = jdbc.queryForMap("SELECT COUNT(*) AS calls, COUNT(DISTINCT tool_id) AS tools, SUM(CASE WHEN result='FAIL' THEN 1 ELSE 0 END) AS errors FROM tool_call WHERE user_id=? AND julianday(created_at)>=julianday('now','-1 day')", userId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("calls", row.get("calls"));
        result.put("tools", row.get("tools"));
        long calls = row.get("calls") instanceof Number n ? n.longValue() : 0;
        long errors = row.get("errors") instanceof Number n ? n.longValue() : 0;
        result.put("errorRate", calls == 0 ? 0 : Math.round((double) errors / calls * 1000) / 10.0);
        return result;
    }

    public Map<String, Object> endpoint() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("url", "http://127.0.0.1:" + port + "/mcp");
        result.put("enabled", true);
        return result;
    }

    public Map<String, Object> token(long userId, String id) {
        owned(userId, id);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id,prefix,revoked,created_at,last_used_at FROM api_key WHERE user_id=? AND tool_id=? ORDER BY revoked,created_at DESC LIMIT 1", userId, id);
        if (rows.isEmpty()) {
            throw new HttpException(404, 40401, "工具令牌不存在");
        }
        Map<String, Object> key = rows.getFirst();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", key.get("id"));
        result.put("prefix", key.get("prefix"));
        result.put("masked", key.get("prefix") + "••••");
        result.put("revoked", ((Number) key.get("revoked")).intValue() == 1);
        result.put("createdAt", key.get("created_at"));
        result.put("lastUsedAt", key.get("last_used_at"));
        return result;
    }

    public Map<String, Object> rotate(long userId, String id) {
        owned(userId, id);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id,space FROM api_key WHERE user_id=? AND tool_id=? AND revoked=0 ORDER BY created_at DESC LIMIT 1", userId, id);
        if (!rows.isEmpty()) {
            keys.revoke(userId, ((Number) rows.getFirst().get("id")).longValue());
        }
        String space = rows.isEmpty() ? "personal" : String.valueOf(rows.getFirst().get("space"));
        List<String> caps = jdbc.queryForList("SELECT capability FROM tool_capability WHERE tool_id=? AND enabled=1", String.class, id);
        ApiKeyService.Created created = keys.create(userId, new ApiKeyService.CreateRequest(writeScope(caps) ? "write" : "read", space));
        jdbc.update("UPDATE api_key SET name=?,tool_id=?,capabilities_json=?,rate_limit_per_min=120 WHERE id=?", id, id, json(caps), created.id());
        changes.record(userId, "HUMAN", "人工", "轮换工具令牌", id, "SUCCESS", null, ChangeLogService.TYPE_TOOL, "旧令牌已吊销，新令牌明文仅本次返回", null);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("key", created.key());
        result.put("prefix", created.prefix());
        result.put("createdAt", created.createdAt());
        return result;
    }

    private Map<String, Object> shapeTool(long userId, Map<String, Object> tool) {
        String id = String.valueOf(tool.get("id"));
        List<String> caps = jdbc.queryForList("SELECT capability FROM tool_capability WHERE tool_id=? AND enabled=1 ORDER BY capability", String.class, id).stream().filter(CAPS::contains).toList(); // 历史记录中未实现的能力不再对客户端声明
        Integer calls = jdbc.queryForObject("SELECT COUNT(*) FROM tool_call WHERE user_id=? AND tool_id=?", Integer.class, userId, id);
        Object last = jdbc.queryForMap("SELECT COALESCE(MAX(created_at),'') AS last FROM tool_call WHERE user_id=? AND tool_id=?", userId, id).get("last");
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("name", tool.get("name"));
        item.put("kind", tool.get("kind"));
        item.put("endpoint", tool.get("endpoint"));
        item.put("description", tool.get("description"));
        item.put("status", tool.get("status"));
        item.put("caps", caps);
        item.put("calls", calls == null ? 0 : calls);
        item.put("lastUsedAt", last);
        item.put("createdAt", tool.get("created_at"));
        item.put("updatedAt", tool.get("updated_at"));
        List<Map<String, Object>> keyRows = jdbc.queryForList("SELECT space, rate_limit_per_min FROM api_key WHERE user_id=? AND tool_id=? AND revoked=0 ORDER BY created_at DESC LIMIT 1", userId, id); // 返回桌面权限弹窗需要的当前绑定
        Object boundSpace = keyRows.isEmpty() ? "personal" : keyRows.getFirst().get("space"); // 无有效令牌时回退个人空间
        Object perMinute = keyRows.isEmpty() ? 120 : keyRows.getFirst().get("rate_limit_per_min"); // 展示真实配额
        item.put("space", boundSpace); // "*" 表示全部空间
        item.put("rateLimitPerMin", perMinute instanceof Number number ? number.intValue() : 120);
        return item;
    }

    private Map<String, Object> owned(long userId, String id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id,user_id,name,kind,endpoint,description,status,created_at,updated_at FROM tool WHERE id=? AND user_id=?", id, userId);
        if (rows.isEmpty()) {
            throw new HttpException(404, 40401, "工具不存在");
        }
        return rows.getFirst();
    }

    private static Set<String> caps(Object value) { // 只接受当前已经实现的执行能力
        List<String> result = new ArrayList<>();
        if (value instanceof List<?> list) { // 非数组视为空能力
            for (Object item : list) { // 逐项拒绝未实现能力
                String text = text(item).toLowerCase(java.util.Locale.ROOT);
                if (text.isBlank()) { // 忽略空字符串
                    continue;
                } // 空值检查结束
                if (!CAPS.contains(text)) { // 删除、SQL、脚本、联网尚无执行面，不能写入数据库伪造已授权
                    throw new HttpException(400, 40001, "仅支持 read、write 与 delete 能力，其余能力尚未实现"); // 不把能力位当成真实权限
                } // 未实现能力检查结束
                if (!result.contains(text)) { // 去重保存
                    result.add(text);
                } // 去重检查结束
            } // 能力项遍历结束
        } // 输入类型检查结束
        return new java.util.LinkedHashSet<>(result); // 保持请求顺序
    }

    private static String json(Object values) { // 能力集合统一序列化
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(values);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            return "[]";
        }
    }

    private static int intValue(Object value, int fallback) {
        try {
            return value == null ? fallback : Math.max(1, Math.min(6000, Integer.parseInt(String.valueOf(value))));
        } catch (NumberFormatException error) {
            return fallback;
        }
    }

    private static boolean writeScope(java.util.Collection<String> caps) { // 删除属于写入的高风险子集，需要写档位承载
        return caps.contains("write") || caps.contains("delete"); // 任一出现都建立写入档位
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }
}