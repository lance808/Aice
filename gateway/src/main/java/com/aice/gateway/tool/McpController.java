package com.aice.gateway.tool; // MCP 协议入口

import com.aice.gateway.audit.AuditService; // 复用查询审计
import com.aice.gateway.auth.UserContext; // 只读取认证链路建立的身份
import com.aice.gateway.common.HttpException; // 统一业务异常
import com.aice.gateway.ingest.DocumentService; // 查询自己提交的暂存状态
import com.aice.gateway.ingest.IngestController; // 复用暂存与人工审批边界
import com.aice.gateway.ingest.StagedIngest; // 暂存元数据
import com.aice.gateway.key.ScopeChecker; // 复用空间与读写权限检查
import com.aice.gateway.ops.DocumentHashService; // 只返回摘要不返回正文
import com.aice.gateway.ops.VaultListService; // 只读目录枚举
import com.aice.gateway.retrieve.CapabilityClient; // 复用内部检索客户端
import com.fasterxml.jackson.databind.ObjectMapper; // 把结果序列化为 MCP 文本内容
import jakarta.servlet.http.HttpServletRequest; // 当前认证上下文
import java.util.ArrayList; // 有序列表
import java.util.LinkedHashMap; // 稳定响应字段并允许空值
import java.util.List; // 工具定义与内容数组
import java.util.Map; // JSON-RPC 请求与结果
import java.util.Set; // 固定枚举
import java.util.concurrent.TimeUnit; // 查询审计耗时单位
import org.springframework.http.ResponseEntity; // 通知类请求返回空响应
import org.springframework.web.bind.annotation.PostMapping; // JSON-RPC 单端点
import org.springframework.web.bind.annotation.RequestBody; // 请求体
import org.springframework.web.bind.annotation.RestController; // 控制器

@RestController // MCP 客户端通过 API Key 或 JWT 调用
public class McpController {
    private static final String PROTOCOL = "2024-11-05"; // 保持既有协议版本
    private static final Set<String> MODES = Set.of("fts", "vector", "rrf"); // 与 /v1/retrieve 一致
    private record ResolvedSpace(String space, String source) {} // 每次调用解析出的目标空间与来源
    private final ScopeChecker scopes; // 空间与权限检查
    private final CapabilityClient capability; // 检索能力
    private final AuditService audit; // 检索审计
    private final DocumentHashService hashes; // 文档摘要
    private final DocumentService documents; // 暂存元数据
    private final IngestController ingest; // 暂存写入
    private final com.aice.gateway.ops.VaultController vault; // 整篇正文读取
    private final ObjectMapper json; // JSON 序列化
    private final ToolService tools; // 记录真实 tools/call 调用
    private final VaultListService tree; // 只读目录枚举
    private final BootRuleService rules; // aice_boot 规则文本

    public McpController(ScopeChecker scopes, CapabilityClient capability, AuditService audit,
            DocumentHashService hashes, DocumentService documents, IngestController ingest,
            com.aice.gateway.ops.VaultController vault, ObjectMapper json, ToolService tools,
            VaultListService tree, BootRuleService rules) {
        this.scopes = scopes;
        this.capability = capability;
        this.audit = audit;
        this.hashes = hashes;
        this.documents = documents;
        this.ingest = ingest;
        this.vault = vault;
        this.json = json;
        this.tools = tools;
        this.tree = tree;
        this.rules = rules;
    }

    @PostMapping("/mcp") // initialize/tools/list/tools/call
    public ResponseEntity<Map<String, Object>> rpc(HttpServletRequest request, @RequestBody(required = false) Map<String, Object> body) {
        if (body == null || !"2.0".equals(String.valueOf(body.get("jsonrpc")))) {
            throw new HttpException(400, 40000, "仅支持 JSON-RPC 2.0");
        }
        Object id = body.get("id");
        String method = String.valueOf(body.get("method"));
        if ("notifications/initialized".equals(method) || method.startsWith("notifications/")) {
            return ResponseEntity.accepted().build(); // JSON-RPC 通知不需要响应正文
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("jsonrpc", "2.0");
        response.put("id", id);
        switch (method) {
            case "initialize" -> {
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("protocolVersion", PROTOCOL);
                result.put("serverInfo", Map.of("name", "aice-gateway", "version", "0.10.0"));
                result.put("capabilities", Map.of("tools", Map.of("listChanged", false)));
                result.put("instructions", instructions(request));
                response.put("result", result);
            }
            case "ping" -> response.put("result", Map.of());
            case "tools/list" -> response.put("result", Map.of("tools", McpToolCatalog.definitions()));
            case "tools/call" -> response.put("result", call(request, body.get("params")));
            default -> response.put("error", Map.of("code", -32601, "message", "Method not found"));
        }
        return ResponseEntity.ok(response);
    }

    private String instructions(HttpServletRequest request) { // 初始化响应直接说明当前凭据的真实范围
        Map<String, ScopeChecker.SpaceCapability> accessible = scopes.accessible(request);
        Long keyId = UserContext.keyId(request);
        String binding = keyId == null ? "登录会话（未被 Key 收窄）" : String.valueOf(UserContext.space(request));
        String names = String.join("、", accessible.keySet());
        return "Aice 本地记忆库只读检索与待审写入工具。当前绑定：" + binding + "；可访问空间：" + names
                + "。首次使用先调用 aice_whoami。写入只会进入 pending/，必须由人在桌面批准；多空间 Key 写入或删除必须显式传 space。";
    }

    private Map<String, Object> call(HttpServletRequest request, Object rawParams) {
        Map<String, Object> params = rawParams instanceof Map<?, ?> map ? cast(map) : Map.of();
        String name = text(params.get("name"));
        Map<String, Object> args = params.get("arguments") instanceof Map<?, ?> map ? cast(map) : Map.of();
        long started = System.nanoTime(); // 真实耗时写入调用记录
        Map<String, Object> result;
        try {
            result = switch (name) {
                case "aice_whoami" -> whoami(request);
                case "aice_search" -> search(request, args);
                case "aice_list_tree" -> listTree(request, args);
                case "aice_document_hash" -> hash(request, args);
                case "aice_get_document" -> getDocument(request, args);
                case "aice_ingest" -> stage(request, args);
                case "aice_ingest_status" -> status(request, args);
                case "aice_boot" -> toolText(rules.payload());
                default -> toolError("未知工具: " + name);
            };
        } catch (HttpException error) {
            result = toolError(error.getMessage());
        } catch (RuntimeException error) {
            result = toolError("工具执行失败");
        }
        try {
            boolean failed = Boolean.TRUE.equals(result.get("isError"));
            String outcome = failed ? "FAIL" : "aice_ingest".equals(name) ? "PENDING" : "SUCCESS"; // 成功提交暂存记为待审批
            tools.recordCall(UserContext.currentId(request), UserContext.keyId(request), callCapability(name, args),
                    callTarget(name, args), outcome, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        } catch (RuntimeException error) {
            // 调用记录写入失败不改变已完成的工具响应
        }
        return result;
    }

    private static String callCapability(String name, Map<String, Object> args) { // 按实际工具动作归类只读、写入与删除能力
        return switch (name) {
            case "aice_whoami", "aice_search", "aice_list_tree", "aice_document_hash", "aice_get_document", "aice_ingest_status", "aice_boot" -> "read";
            case "aice_ingest" -> "DELETE".equalsIgnoreCase(text(args.get("operation"))) ? "delete" : "write";
            default -> "";
        };
    }

    private static String callTarget(String name, Map<String, Object> args) { // 最近调用列表里展示的目标，不记录正文
        return switch (name) {
            case "aice_whoami" -> "身份上下文";
            case "aice_search" -> text(args.get("query"));
            case "aice_list_tree" -> {
                String folder = text(args.get("folder"));
                yield folder.isBlank() ? text(args.get("space")) : text(args.get("space")) + "/" + folder;
            }
            case "aice_document_hash", "aice_get_document" -> text(args.get("path"));
            case "aice_ingest" -> text(args.get("targetPath"));
            case "aice_ingest_status" -> text(args.get("id"));
            case "aice_boot" -> "规则文本";
            default -> "";
        };
    }

    private Map<String, Object> whoami(HttpServletRequest request) {
        Map<String, ScopeChecker.SpaceCapability> accessible = scopes.accessible(request);
        boolean session = UserContext.keyId(request) == null;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("server", "aice-gateway");
        result.put("serverVersion", "0.10.0");
        result.put("authType", session ? "session" : "tool");
        Map<String, Object> binding = new LinkedHashMap<>();
        binding.put("space", session ? "*" : UserContext.space(request));
        binding.put("scope", session ? "write" : UserContext.scope(request));
        binding.put("capabilities", session ? List.of("read", "write", "delete") : capabilityList(UserContext.capabilities(request)));
        result.put("binding", binding);
        result.put("defaultSpace", defaultSpace(request, accessible));
        List<Map<String, Object>> spaces = new ArrayList<>();
        for (Map.Entry<String, ScopeChecker.SpaceCapability> entry : accessible.entrySet()) {
            ScopeChecker.SpaceCapability value = entry.getValue();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", value.space());
            item.put("name", scopes.displayName(value.space()));
            item.put("read", value.permits("read"));
            item.put("write", value.permits("write"));
            item.put("delete", value.permits("delete"));
            spaces.add(item);
        }
        result.put("spaces", spaces);
        return toolText(result);
    }

    private List<Object> capabilityList(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            Object parsed = json.readValue(raw, List.class);
            return parsed instanceof List<?> list ? new ArrayList<>(list) : List.of();
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            return List.of();
        }
    }

    private static String defaultSpace(HttpServletRequest request, Map<String, ScopeChecker.SpaceCapability> accessible) {
        String bound = UserContext.space(request);
        if (bound != null && !"*".equals(bound)) {
            return bound;
        }
        return accessible.containsKey("personal") ? "personal" : null;
    }

    private ResolvedSpace space(HttpServletRequest request, Map<String, Object> args, boolean mutating) {
        String bound = UserContext.space(request); // Key 的空间绑定或按空间允许列表
        String requested = text(args.get("space"));
        if (bound != null && !"*".equals(bound)) { // 单空间 Key 只能停留在绑定空间
            if (!requested.isBlank() && !requested.equals(bound)) {
                throw new HttpException(403, 40301, "不能访问绑定空间之外的权限范围");
            }
            return new ResolvedSpace(bound, requested.isBlank() ? "binding" : "argument");
        }
        if (requested.isBlank()) {
            if (mutating) { // 多空间 Key 的隐式落盘必须被禁止
                throw new HttpException(400, 40480, "SPACE_REQUIRED：多空间 Key 写入或删除必须显式传入 space，可调用 aice_whoami 查看可用空间");
            }
            if (!scopes.accessible(request).containsKey("personal")) {
                throw new HttpException(400, 40480, "SPACE_REQUIRED：当前凭据未获准 personal，请显式传入 space");
            }
            return new ResolvedSpace("personal", "default");
        }
        return new ResolvedSpace(requested, "argument");
    }

    private static Map<String, Object> echo(Map<String, Object> data, ResolvedSpace resolved) {
        Map<String, Object> value = new LinkedHashMap<>(data);
        value.put("space", resolved.space());
        value.put("spaceSource", resolved.source());
        return value;
    }

    private Map<String, Object> search(HttpServletRequest request, Map<String, Object> args) {
        ResolvedSpace resolved = space(request, args, false);
        String space = resolved.space();
        scopes.require(request, space, "read"); // 检索只要求读权限
        String query = text(args.get("query"));
        if (query.isBlank() || query.length() > 2000) {
            throw new HttpException(400, 40001, "query 不能为空且最多 2000 字");
        }
        String mode = text(args.get("mode"));
        mode = mode.isBlank() ? "rrf" : mode;
        if (!MODES.contains(mode)) {
            throw new HttpException(400, 40001, "mode 必须为 fts、vector 或 rrf");
        }
        int topK = integer(args.get("topK"), 5);
        if (topK < 1 || topK > 50) {
            throw new HttpException(400, 40001, "topK 必须在 1 到 50 之间");
        }
        long started = System.nanoTime();
        Long keyId = UserContext.keyId(request);
        long userId = UserContext.currentId(request);
        try {
            Map<String, Object> payload = capability.retrieve(query, space, topK, mode);
            int hits = payload.get("chunks") instanceof List<?> chunks ? chunks.size() : 0;
            audit.recordQuery(userId, keyId, space, "mcp_search", 200, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), hits);
            return toolText(echo(payload, resolved));
        } catch (HttpException error) {
            audit.recordQuery(userId, keyId, space, "mcp_search", error.getStatus(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), 0);
            throw error;
        }
    }

    private Map<String, Object> listTree(HttpServletRequest request, Map<String, Object> args) {
        ResolvedSpace resolved = space(request, args, false);
        String space = resolved.space();
        scopes.require(request, space, "read"); // 目录枚举只读
        String folder = text(args.get("folder"));
        int depth = strictInteger(args, "depth", 3, 0, 10);
        int limit = strictInteger(args, "limit", 200, 1, 500);
        boolean includeIndexes = booleanArg(args.get("includeIndexes"));
        String after = text(args.get("after"));
        long started = System.nanoTime();
        long userId = UserContext.currentId(request);
        Long keyId = UserContext.keyId(request);
        try {
            Map<String, Object> listed = tree.list(space, folder, depth, limit, includeIndexes, after);
            int hits = listed.get("entries") instanceof List<?> entries ? entries.size() : 0;
            listed.put("space", resolved.space());
            listed.put("spaceSource", resolved.source());
            audit.recordQuery(userId, keyId, space, "mcp_list_tree", 200, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), hits);
            return toolText(listed);
        } catch (HttpException error) {
            audit.recordQuery(userId, keyId, space, "mcp_list_tree", error.getStatus(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), 0);
            throw error;
        }
    }

    private Map<String, Object> hash(HttpServletRequest request, Map<String, Object> args) {
        ResolvedSpace resolved = space(request, args, false);
        String space = resolved.space();
        scopes.require(request, space, "read");
        String path = text(args.get("path"));
        if (path.isBlank()) {
            throw new HttpException(400, 40001, "path 不能为空");
        }
        return toolText(echo(hashes.hash(space, path), resolved));
    }

    private Map<String, Object> getDocument(HttpServletRequest request, Map<String, Object> args) {
        ResolvedSpace resolved = space(request, args, false);
        String space = resolved.space();
        scopes.require(request, space, "read"); // 整篇正文读取与检索同档
        String path = text(args.get("path"));
        if (path.isBlank()) {
            throw new HttpException(400, 40001, "path 不能为空");
        }
        Map<String, Object> data = vault.document(request, space, path).getData(); // 复用同一路径与大小校验
        return toolText(echo(data == null ? Map.of() : data, resolved));
    }

    private Map<String, Object> stage(HttpServletRequest request, Map<String, Object> args) {
        ResolvedSpace resolved = space(request, args, true);
        String space = resolved.space();
        scopes.require(request, space, "write"); // 提交候选正文要求写权限
        String target = text(args.get("targetPath"));
        String content = args.get("content") == null ? "" : String.valueOf(args.get("content")); // 正文不做 trim，避免改变摘要与行尾
        if (target.isBlank() || content.isBlank()) {
            throw new HttpException(400, 40001, "targetPath 与 content 必填");
        }
        String baseHash = text(args.get("baseHash"));
        String operation = text(args.get("operation"));
        operation = operation.isBlank() ? "WRITE" : operation.toUpperCase(java.util.Locale.ROOT);
        if ("DELETE".equals(operation)) { // MCP 删除与写入同样拆分能力
            scopes.require(request, space, "delete");
        }
        ResponseEntity<com.aice.gateway.common.ApiResponse<Map<String, Object>>> response = ingest.stage(request,
                new IngestController.IngestRequest("mcp-client", space, target, baseHash.isBlank() ? null : baseHash,
                        content, text(args.get("reason")), operation));
        Map<String, Object> data = new LinkedHashMap<>();
        if (response.getBody() != null && response.getBody().getData() != null) {
            data.putAll(response.getBody().getData());
        }
        data.put("targetPath", target);
        data.put("operation", operation);
        return toolText(echo(data, resolved));
    }

    private Map<String, Object> status(HttpServletRequest request, Map<String, Object> args) {
        String id = text(args.get("id"));
        if (id.isBlank()) {
            throw new HttpException(400, 40001, "id 不能为空");
        }
        StagedIngest row = documents.ownedByKey(id, UserContext.currentId(request), UserContext.keyId(request));
        String requested = text(args.get("space"));
        if (!requested.isBlank() && !requested.equals(row.space())) { // 可选的显式空间校验，不匹配时不泄露记录
            throw new HttpException(403, 40301, "不能访问绑定空间之外的权限范围");
        }
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", row.id());
        value.put("status", row.status());
        value.put("space", row.space());
        value.put("spaceSource", "record");
        value.put("targetPath", row.targetPath());
        value.put("commitHash", row.commitHash());
        value.put("errorMessage", row.errorMessage());
        value.put("updatedAt", row.updatedAt());
        return toolText(value);
    }

    private Map<String, Object> toolText(Object value) {
        try {
            return Map.of("content", List.of(Map.of("type", "text", "text", json.writeValueAsString(value))), "isError", false);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            return toolError("结果序列化失败");
        }
    }

    private static Map<String, Object> toolError(String message) {
        return Map.of("content", List.of(Map.of("type", "text", "text", message)), "isError", true);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> value) {
        return (Map<String, Object>) value;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static boolean booleanArg(Object value) {
        return value instanceof Boolean bool ? bool : "true".equalsIgnoreCase(text(value));
    }

    private static int strictInteger(Map<String, Object> args, String key, int fallback, int min, int max) {
        Object raw = args.get(key);
        if (raw == null) {
            return fallback;
        }
        try {
            int value = raw instanceof Number number ? number.intValue() : Integer.parseInt(String.valueOf(raw).trim());
            if (value < min || value > max) {
                throw new HttpException(400, 40001, key + " 必须在 " + min + " 到 " + max + " 之间");
            }
            return value;
        } catch (NumberFormatException error) {
            throw new HttpException(400, 40001, key + " 必须为整数");
        }
    }

    private static int integer(Object value, int fallback) {
        try {
            return value == null ? fallback : Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException error) {
            return fallback;
        }
    }
}
