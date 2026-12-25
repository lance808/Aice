package com.aice.gateway.tool; // 工具接入服务
import com.aice.gateway.changelog.ChangeLogService; // 权限变更写日志
import com.aice.gateway.common.HttpException; // 统一业务异常
import com.aice.gateway.auth.JwtUtil; // MCP 自检使用同一用户的服务端令牌
import com.aice.gateway.key.ApiKeyService; // 复用 API Key 生命周期
import com.fasterxml.jackson.databind.JsonNode; // 解析 MCP 初始化与工具列表响应
import com.fasterxml.jackson.databind.ObjectMapper; // 构造 MCP JSON-RPC 消息
import java.net.URI; // 探测地址
import java.net.http.HttpClient; // 测试连接
import java.net.http.HttpRequest; // 请求
import java.net.http.HttpResponse; // 响应
import java.time.Duration; // 超时
import java.time.Instant; // 时间
import java.util.ArrayList; // 列表
import java.util.LinkedHashMap; // 可空字段
import java.util.LinkedHashSet; // 汇总按空间能力
import java.util.List; // 返回列表
import java.util.Map; // 返回对象
import java.util.Set; // 能力白名单
import java.util.UUID; // 工具编号
import java.util.concurrent.TimeUnit; // 毫秒
import org.springframework.context.ApplicationContext; // 延迟读取实际监听端口
import org.springframework.beans.factory.annotation.Value; // 端口
import org.springframework.jdbc.core.JdbcTemplate; // 业务库
import org.springframework.stereotype.Service; // 注册服务
import org.springframework.transaction.annotation.Transactional; // 删除工具时多表变更保持原子性
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext; // 读取随机端口测试的实际端口

@Service // 工具注册、能力授权与调用记录
public class ToolService {
    private static final Set<String> CAPS = Set.of("read", "write", "delete"); // 读取、写入与需要单独授权的删除
    private record SpaceSelection(List<ApiKeyService.SpacePermission> permissions, String legacySpace) {} // 新按空间权限与旧单空间绑定
    private final JdbcTemplate jdbc;
    private final ApiKeyService keys;
    private final ChangeLogService changes;
    private final com.aice.gateway.key.SpaceResolver resolver; // 校验工具允许空间
    private final JwtUtil jwt; // 为 MCP 端点自检签发短时服务端令牌
    private final ObjectMapper json; // 构造并解析 MCP JSON-RPC 消息
    private final ApplicationContext context; // 在请求时读取实际 web 端口
    private final String port;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build();

    public ToolService(JdbcTemplate jdbc, ApiKeyService keys, ChangeLogService changes,
            com.aice.gateway.key.SpaceResolver resolver,
            JwtUtil jwt, ObjectMapper json, ApplicationContext context,
            @Value("${server.port:1008}") String port) {
        this.jdbc = jdbc;
        this.keys = keys;
        this.changes = changes;
        this.resolver = resolver;
        this.jwt = jwt;
        this.json = json;
        this.context = context;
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

    @Transactional // 新增工具、能力与令牌必须一起成功或一起回滚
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
        SpaceSelection selection = spaceSelection(body, caps);
        ApiKeyService.PermissionSummary summary = selection.permissions().isEmpty() ? null : keys.summarize(selection.permissions());
        Set<String> effectiveCaps = summary == null ? caps : unionCaps(summary.spacePermissions(), Set.of()); // 新格式只以逐空间权限的并集为准
        if (summary == null) { // 旧单空间格式继续校验绑定
            String space = selection.legacySpace();
            if (!"*".equals(space)) {
                resolver.requireAllowed(space);
            }
        }
        String id = "tool-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO tool(id,user_id,name,kind,endpoint,description,status,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?)",
                id, userId, name, kind, endpoint, text(body.get("description")), "connected", Instant.now().toString(), Instant.now().toString());
        for (String capability : effectiveCaps) {
            jdbc.update("INSERT INTO tool_capability(tool_id,capability,enabled) VALUES(?,?,1)", id, capability);
        }
        ApiKeyService.CreateRequest request = summary == null
                ? new ApiKeyService.CreateRequest(writeScope(effectiveCaps) ? "write" : "read", selection.legacySpace())
                : new ApiKeyService.CreateRequest(null, null, summary.spacePermissions());
        ApiKeyService.Created created = keys.create(userId, request);
        jdbc.update("UPDATE api_key SET name=?,tool_id=?,capabilities_json=?,rate_limit_per_min=? WHERE id=?", name, id,
                json(effectiveCaps), intValue(body.get("rateLimitPerMin"), 120), created.id());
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

    @Transactional
    public Map<String, Object> delete(long userId, String id) { // 移除工具并立即吊销令牌，历史调用与审计保留
        Map<String, Object> tool = owned(userId, id);
        List<Map<String, Object>> activeKeys = jdbc.queryForList("SELECT id FROM api_key WHERE user_id=? AND tool_id=? AND revoked=0", userId, id);
        for (Map<String, Object> key : activeKeys) {
            keys.revoke(userId, ((Number) key.get("id")).longValue()); // 同步清理限流桶并让旧令牌立即失效
        }
        jdbc.update("DELETE FROM tool_capability WHERE tool_id=?", id); // 能力表有指向工具的外键，先移除
        jdbc.update("DELETE FROM tool WHERE user_id=? AND id=?", userId, id);
        changes.record(userId, "HUMAN", "人工", "删除工具", text(tool.get("name")), "SUCCESS", null, ChangeLogService.TYPE_TOOL, "已吊销工具令牌并移除接入", null);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        return result;
    }

    @Transactional // 能力表、令牌摘要与按空间授权必须原子更新
    public Map<String, Object> capabilities(long userId, String id, Map<String, Object> body) {
        owned(userId, id);
        Set<String> caps = caps(body.get("caps"));
        SpaceSelection selection = spaceSelection(body, caps);
        Set<String> effectiveCaps = selection.permissions().isEmpty() ? caps : unionCaps(selection.permissions(), caps);
        String space = selection.legacySpace();
        String scope = writeScope(effectiveCaps) ? "write" : "read";
        ApiKeyService.PermissionSummary summary = null;
        if (!selection.permissions().isEmpty()) {
            summary = keys.summarize(selection.permissions()); // 校验并推导全局档位与展示空间
            space = summary.space();
            scope = summary.scope();
            effectiveCaps = unionCaps(summary.spacePermissions(), Set.of()); // 忽略与逐空间权限无关的旧全局能力，避免扩大范围
        } else if (!space.isBlank() && !"*".equals(space)) {
            resolver.requireAllowed(space); // 旧格式必须仍在白名单内
        }
        jdbc.update("DELETE FROM tool_capability WHERE tool_id=?", id);
        for (String capability : effectiveCaps) {
            jdbc.update("INSERT INTO tool_capability(tool_id,capability,enabled) VALUES(?,?,1)", id, capability);
        }
        Integer rate = intValue(body.get("rateLimitPerMin"), 120);
        jdbc.update("UPDATE api_key SET capabilities_json=?,rate_limit_per_min=?,scope=?,space=? WHERE user_id=? AND tool_id=? AND revoked=0",
                json(effectiveCaps), rate, scope, space, userId, id);
        List<Map<String, Object>> active = jdbc.queryForList("SELECT id FROM api_key WHERE user_id=? AND tool_id=? AND revoked=0 ORDER BY created_at DESC LIMIT 1", userId, id);
        if (!active.isEmpty()) {
            long keyId = ((Number) active.getFirst().get("id")).longValue();
            keys.replaceSpacePermissions(keyId, summary == null ? List.of() : summary.spacePermissions()); // 全量替换显式空间授权
        }
        changes.record(userId, "HUMAN", "人工", "更新工具权限", id, "SUCCESS", null, ChangeLogService.TYPE_TOOL, "能力：" + String.join(",", effectiveCaps), null);
        return shapeTool(userId, jdbc.queryForMap("SELECT id,name,kind,endpoint,description,status,created_at,updated_at FROM tool WHERE id=?", id));
    }

    public Map<String, Object> test(long userId, String id) {
        Map<String, Object> tool = owned(userId, id);
        String endpoint = text(tool.get("endpoint"));
        long started = System.nanoTime();
        Map<String, Object> result = "HTTP".equals(text(tool.get("kind")))
                ? testHttp(endpoint, tool)
                : testMcp(userId, tool);
        result.put("latencyMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        return result;
    }

    private Map<String, Object> testHttp(String endpoint, Map<String, Object> tool) {
        Map<String, Object> result = new LinkedHashMap<>();
        boolean ok;
        String message;
        if (!(endpoint.startsWith("http://") || endpoint.startsWith("https://"))) {
            ok = false;
            message = "HTTP 端点格式不支持";
        } else {
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(3)).GET().build();
                HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
                int status = response.statusCode();
                ok = status < 500;
                message = status < 400 ? "连接正常 · HTTP " + status
                        : status < 500 ? "端点可达 · HTTP " + status + "（可能需要凭据）"
                        : "上游返回 HTTP " + status;
                result.put("statusCode", status);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                ok = false;
                message = "测试被中断";
            } catch (Exception error) {
                ok = false;
                message = "连接失败：端点不可达或超时";
            }
        }
        result.put("ok", ok);
        result.put("message", message);
        result.put("probe", "http");
        result.put("kind", tool.get("kind"));
        return result;
    }

    private Map<String, Object> testMcp(long userId, Map<String, Object> tool) {
        Map<String, Object> result = new LinkedHashMap<>();
        if ("paused".equals(text(tool.get("status")))) {
            result.put("ok", false);
            result.put("message", "工具已暂停，请先启用");
            return result;
        }
        List<Map<String, Object>> activeKeys = jdbc.queryForList(
                "SELECT id,prefix,space FROM api_key WHERE user_id=? AND tool_id=? AND revoked=0 ORDER BY created_at DESC LIMIT 1",
                userId, tool.get("id"));
        if (activeKeys.isEmpty()) {
            result.put("ok", false);
            result.put("message", "未找到有效工具令牌，请轮换令牌后重新连接");
            return result;
        }
        Map<String, Object> activeKey = activeKeys.getFirst();
        URI uri = URI.create("http://127.0.0.1:" + ownPort() + "/mcp");
        String bearer = "Bearer " + jwt.createToken(userId);
        try {
            HttpResponse<String> init = postMcp(uri, bearer,
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},\"clientInfo\":{\"name\":\"aice-tool-test\",\"version\":\"1\"}}}");
            if (init.statusCode() != 200) {
                result.put("ok", false);
                result.put("message", "MCP 端点返回 HTTP " + init.statusCode());
                return result;
            }
            JsonNode initResult = json.readTree(init.body()).path("result");
            if (initResult.isMissingNode()) {
                result.put("ok", false);
                result.put("message", "MCP 初始化响应缺少 result");
                return result;
            }
            postMcp(uri, bearer, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
            HttpResponse<String> listed = postMcp(uri, bearer, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
            List<String> names = new ArrayList<>();
            if (listed.statusCode() == 200) {
                json.readTree(listed.body()).path("result").path("tools").forEach(item -> {
                    String name = item.path("name").asText("");
                    if (!name.isBlank()) {
                        names.add(name);
                    }
                });
            }
            result.put("ok", true);
            result.put("message", "MCP 端点正常 · " + names.size() + " 个工具 · 令牌 " + activeKey.get("prefix") + " 有效");
            result.put("probe", "mcp");
            result.put("protocolVersion", initResult.path("protocolVersion").asText(""));
            result.put("serverName", initResult.path("serverInfo").path("name").asText(""));
            result.put("toolCount", names.size());
            result.put("tools", names);
            result.put("tokenPrefix", activeKey.get("prefix"));
            return result;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            result.put("ok", false);
            result.put("message", "测试被中断");
        } catch (Exception error) {
            result.put("ok", false);
            result.put("message", "连接失败：MCP 端点不可达或响应异常");
        }
        return result;
    }

    private HttpResponse<String> postMcp(URI uri, String authorization, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("Authorization", authorization)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8));
    }

    private int ownPort() {
        if (context instanceof ServletWebServerApplicationContext servlet && servlet.getWebServer() != null) {
            return servlet.getWebServer().getPort();
        }
        return Integer.parseInt(port);
    }

    public Map<String, Object> calls(long userId, String toolId, int page, int size) {
        int safeSize = Math.max(1, Math.min(100, size));
        int safePage = Math.max(1, page);
        String where = toolId == null || toolId.isBlank() ? "" : " AND c.tool_id=?";
        Object[] args = toolId == null || toolId.isBlank() ? new Object[]{userId, safeSize, (safePage - 1) * safeSize}
                : new Object[]{userId, toolId, safeSize, (safePage - 1) * safeSize};
        List<Map<String, Object>> items = jdbc.queryForList("SELECT c.id,CASE WHEN t.name IS NOT NULL THEN t.name WHEN c.tool_id='' THEN '直接调用' ELSE '已删除工具' END AS tool,c.capability,c.target,c.duration_ms AS durationMs,c.result,c.created_at AS at FROM tool_call c LEFT JOIN tool t ON t.id=c.tool_id WHERE c.user_id=?" + where + " ORDER BY c.created_at DESC,c.id DESC LIMIT ? OFFSET ?", args);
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

    public void recordCall(long userId, Long keyId, String capability, String target, String result, long durationMs) { // 记录真实 tools/call 调用，供最近调用与统计使用
        String toolId = "";
        if (keyId != null) { // 只有工具令牌才能关联到具体工具；JWT 与普通 API Key 记为直接调用
            List<String> ids = jdbc.queryForList("SELECT tool_id FROM api_key WHERE id=? AND user_id=?", String.class, keyId, userId);
            if (!ids.isEmpty() && ids.getFirst() != null) {
                toolId = ids.getFirst();
            }
        }
        String safeTarget = target == null ? "" : target;
        if (safeTarget.length() > 200) { // 目标只做摘要展示，避免把超长检索词整段写进记录
            safeTarget = safeTarget.substring(0, 200);
        }
        jdbc.update("INSERT INTO tool_call(user_id,tool_id,capability,target,duration_ms,result) VALUES(?,?,?,?,?,?)",
                userId, toolId, capability == null ? "" : capability, safeTarget, Math.max(0, durationMs), result);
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

    @Transactional // 签发新令牌与吊销旧令牌之间失败时保持旧状态可回滚
    public Map<String, Object> rotate(long userId, String id) {
        owned(userId, id);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id,space,rate_limit_per_min,capabilities_json FROM api_key WHERE user_id=? AND tool_id=? AND revoked=0 ORDER BY created_at DESC LIMIT 1", userId, id);
        long oldKeyId = rows.isEmpty() ? 0L : ((Number) rows.getFirst().get("id")).longValue();
        List<ApiKeyService.SpacePermission> permissions = oldKeyId == 0L ? List.of() : keys.spacePermissions(oldKeyId);
        if (oldKeyId != 0L) {
            keys.revoke(userId, oldKeyId);
        }
        String space = rows.isEmpty() ? "personal" : String.valueOf(rows.getFirst().get("space"));
        List<String> caps = jdbc.queryForList("SELECT capability FROM tool_capability WHERE tool_id=? AND enabled=1", String.class, id);
        ApiKeyService.CreateRequest request = permissions.isEmpty()
                ? new ApiKeyService.CreateRequest(writeScope(caps) ? "write" : "read", space)
                : new ApiKeyService.CreateRequest(null, null, permissions);
        ApiKeyService.Created created = keys.create(userId, request);
        String oldCaps = rows.isEmpty() ? "" : text(rows.getFirst().get("capabilities_json"));
        int rate = rows.isEmpty() ? 120 : intValue(rows.getFirst().get("rate_limit_per_min"), 120);
        jdbc.update("UPDATE api_key SET name=?,tool_id=?,capabilities_json=?,rate_limit_per_min=? WHERE id=?", id, id,
                oldCaps.isBlank() ? json(caps) : oldCaps, rate, created.id());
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
        List<Map<String, Object>> keyRows = jdbc.queryForList("SELECT id, space, rate_limit_per_min FROM api_key WHERE user_id=? AND tool_id=? AND revoked=0 ORDER BY created_at DESC LIMIT 1", userId, id); // 返回桌面权限弹窗需要的当前绑定
        Object boundSpace = keyRows.isEmpty() ? "personal" : keyRows.getFirst().get("space"); // 无有效令牌时回退个人空间
        Object perMinute = keyRows.isEmpty() ? 120 : keyRows.getFirst().get("rate_limit_per_min"); // 展示真实配额
        item.put("space", boundSpace); // "*" 表示全部空间
        item.put("rateLimitPerMin", perMinute instanceof Number number ? number.intValue() : 120);
        List<Map<String, Object>> spacePermissions = new ArrayList<>(); // 新按空间权限回显给桌面权限弹窗
        if (!keyRows.isEmpty()) {
            long keyId = ((Number) keyRows.getFirst().get("id")).longValue();
            for (ApiKeyService.SpacePermission permission : keys.spacePermissions(keyId)) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("space", permission.space());
                row.put("caps", permission.caps());
                spacePermissions.add(row);
            }
        }
        item.put("spacePermissions", spacePermissions);
        return item;
    }

    private Map<String, Object> owned(long userId, String id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id,user_id,name,kind,endpoint,description,status,created_at,updated_at FROM tool WHERE id=? AND user_id=?", id, userId);
        if (rows.isEmpty()) {
            throw new HttpException(404, 40401, "工具不存在");
        }
        return rows.getFirst();
    }

    private static SpaceSelection spaceSelection(Map<String, Object> body, Set<String> caps) { // 同时兼容按空间权限与旧单空间格式
        Object raw = body.get("spacePermissions");
        if (raw != null) {
            if (!(raw instanceof List<?> list) || list.isEmpty()) {
                throw new HttpException(400, 40001, "spacePermissions必须为非空数组，至少为一个空间授权");
            }
            // 新格式：逐空间能力集合
            List<ApiKeyService.SpacePermission> permissions = new ArrayList<>();
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> map)) {
                    throw new HttpException(400, 40001, "spacePermissions格式不合法");
                }
                String space = text(map.get("space"));
                if (space.isBlank() || "*".equals(space)) {
                    throw new HttpException(400, 40001, "spacePermissions中的space必须为具体空间编号");
                }
                Set<String> itemCaps = caps(map.get("caps"));
                if (itemCaps.isEmpty()) {
                    throw new HttpException(400, 40001, "每个空间至少选择一项能力");
                }
                permissions.add(new ApiKeyService.SpacePermission(space, List.copyOf(itemCaps)));
            }
            return new SpaceSelection(permissions, "");
        }
        String space = text(body.get("space")); // 旧格式：单空间字段
        if (body.get("spaces") instanceof List<?> list && !list.isEmpty()) { // 旧权限弹窗使用数组
            space = text(list.getFirst());
        }
        if (space.isBlank()) {
            space = "personal";
        }
        return new SpaceSelection(List.of(), space);
    }

    private static Set<String> unionCaps(List<ApiKeyService.SpacePermission> permissions, Set<String> caps) { // 汇总全局工具能力
        Set<String> union = new LinkedHashSet<>(caps);
        for (ApiKeyService.SpacePermission permission : permissions) {
            if (permission.caps() != null) {
                union.addAll(permission.caps());
            }
        }
        return union;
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
