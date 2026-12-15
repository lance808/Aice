package com.aice.gateway.tool; // 最小 MCP 协议入口

import com.aice.gateway.audit.AuditService; // 复用查询审计
import com.aice.gateway.auth.UserContext; // 只读取认证链路建立的身份
import com.aice.gateway.common.HttpException; // 统一业务异常
import com.aice.gateway.ingest.DocumentService; // 查询自己提交的暂存状态
import com.aice.gateway.ingest.IngestController; // 复用暂存与人工审批边界
import com.aice.gateway.ingest.StagedIngest; // 暂存元数据
import com.aice.gateway.key.ScopeChecker; // 复用空间与读写权限检查
import com.aice.gateway.ops.DocumentHashService; // 只返回摘要不返回正文
import com.aice.gateway.retrieve.CapabilityClient; // 复用内部检索客户端
import com.fasterxml.jackson.databind.ObjectMapper; // 把结果序列化为 MCP 文本内容
import jakarta.servlet.http.HttpServletRequest; // 当前认证上下文
import java.util.LinkedHashMap; // 稳定响应字段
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
    private final ScopeChecker scopes; // 空间与权限检查
    private final CapabilityClient capability; // 检索能力
    private final AuditService audit; // 检索审计
    private final DocumentHashService hashes; // 文档摘要
    private final DocumentService documents; // 暂存元数据
    private final IngestController ingest; // 暂存写入
    private final com.aice.gateway.ops.VaultController vault; // 整篇正文读取
    private final ObjectMapper json; // JSON 序列化

    public McpController(ScopeChecker scopes, CapabilityClient capability, AuditService audit,
            DocumentHashService hashes, DocumentService documents, IngestController ingest,
            com.aice.gateway.ops.VaultController vault, ObjectMapper json) {
        this.scopes = scopes;
        this.capability = capability;
        this.audit = audit;
        this.hashes = hashes;
        this.documents = documents;
        this.ingest = ingest;
        this.vault = vault;
        this.json = json;
    }

    @PostMapping("/mcp") // 最小 initialize/tools/list/tools/call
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
            case "initialize" -> response.put("result", Map.of(
                    "protocolVersion", PROTOCOL,
                    "serverInfo", Map.of("name", "aice-gateway", "version", "0.10.0"),
                    "capabilities", Map.of("tools", Map.of("listChanged", false)),
                    "instructions", "Aice 本地记忆库只读检索与待审写入工具。写入只会进入 pending/，必须由人在桌面批准。"));
            case "ping" -> response.put("result", Map.of());
            case "tools/list" -> response.put("result", Map.of("tools", tools()));
            case "tools/call" -> response.put("result", call(request, body.get("params")));
            default -> response.put("error", Map.of("code", -32601, "message", "Method not found"));
        }
        return ResponseEntity.ok(response);
    }

    private List<Map<String, Object>> tools() {
        return List.of(
                Map.of("name", "aice_search", "description", "在绑定空间中检索记忆切片，返回带文件与行号的引用。", "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "query", Map.of("type", "string", "description", "检索词或问题，最多 2000 字"),
                                "mode", Map.of("type", "string", "enum", List.of("fts", "vector", "rrf"), "description", "默认 rrf"),
                                "topK", Map.of("type", "integer", "minimum", 1, "maximum", 50, "description", "默认 5")),
                        "required", List.of("query"))),
                Map.of("name", "aice_document_hash", "description", "取得已有 Markdown 的当前 SHA256，用作 ingest 的 baseHash；不返回正文。", "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of("path", Map.of("type", "string", "description", "空间内相对 .md 路径")),
                        "required", List.of("path"))),
                Map.of("name", "aice_get_document", "description", "读取绑定空间内整篇 Markdown，返回 content 与 hash，最多 2 MiB。", "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of("path", Map.of("type", "string", "description", "空间内相对 .md 路径")),
                        "required", List.of("path"))),
                Map.of("name", "aice_ingest", "description", "把候选正文提交到 pending/ 等待人工批准；不会直接修改记忆树。", "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "targetPath", Map.of("type", "string", "description", "空间内相对 .md 路径"),
                                "content", Map.of("type", "string", "description", "完整 Markdown 正文，至多一个 h1"),
                                "baseHash", Map.of("type", "string", "description", "更新已有文件时必填，来自 aice_document_hash"),
                                "reason", Map.of("type", "string", "description", "变更目的，供人工审阅"),
                                "operation", Map.of("type", "string", "enum", List.of("WRITE", "DELETE", "CONFIG"))),
                        "required", List.of("targetPath", "content"))),
                Map.of("name", "aice_ingest_status", "description", "查询自己提交的暂存/审批状态，不返回正文。", "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of("id", Map.of("type", "string", "description", "提交返回的暂存编号")),
                        "required", List.of("id"))));
    }

    private Map<String, Object> call(HttpServletRequest request, Object rawParams) {
        Map<String, Object> params = rawParams instanceof Map<?, ?> map ? cast(map) : Map.of();
        String name = text(params.get("name"));
        Map<String, Object> args = params.get("arguments") instanceof Map<?, ?> map ? cast(map) : Map.of();
        try {
            return switch (name) {
                case "aice_search" -> search(request, args);
                case "aice_document_hash" -> hash(request, args);
                case "aice_get_document" -> getDocument(request, args);
                case "aice_ingest" -> stage(request, args);
                case "aice_ingest_status" -> status(request, args);
                default -> toolError("未知工具: " + name);
            };
        } catch (HttpException error) {
            return toolError(error.getMessage());
        } catch (RuntimeException error) {
            return toolError("工具执行失败");
        }
    }

    private Map<String, Object> search(HttpServletRequest request, Map<String, Object> args) {
        String space = space(request, args);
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
            return toolText(payload);
        } catch (HttpException error) {
            audit.recordQuery(userId, keyId, space, "mcp_search", error.getStatus(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), 0);
            throw error;
        }
    }

    private Map<String, Object> hash(HttpServletRequest request, Map<String, Object> args) {
        String space = space(request, args);
        scopes.require(request, space, "read");
        String path = text(args.get("path"));
        if (path.isBlank()) {
            throw new HttpException(400, 40001, "path 不能为空");
        }
        return toolText(hashes.hash(space, path));
    }

    private Map<String, Object> getDocument(HttpServletRequest request, Map<String, Object> args) {
        String space = space(request, args);
        scopes.require(request, space, "read"); // 整篇正文读取与检索同档
        String path = text(args.get("path"));
        if (path.isBlank()) {
            throw new HttpException(400, 40001, "path 不能为空");
        }
        Map<String, Object> data = vault.document(request, space, path).getData(); // 复用同一路径与大小校验
        return toolText(data == null ? Map.of() : data);
    }

    private Map<String, Object> stage(HttpServletRequest request, Map<String, Object> args) {
        String space = space(request, args);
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
        Map<String, Object> data = response.getBody() == null || response.getBody().getData() == null ? Map.of() : response.getBody().getData();
        return toolText(data);
    }

    private Map<String, Object> status(HttpServletRequest request, Map<String, Object> args) {
        String id = text(args.get("id"));
        if (id.isBlank()) {
            throw new HttpException(400, 40001, "id 不能为空");
        }
        StagedIngest row = documents.ownedByKey(id, UserContext.currentId(request), UserContext.keyId(request));
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", row.id());
        value.put("status", row.status());
        value.put("targetPath", row.targetPath());
        value.put("commitHash", row.commitHash());
        value.put("errorMessage", row.errorMessage());
        value.put("updatedAt", row.updatedAt());
        return toolText(value);
    }

    private String space(HttpServletRequest request, Map<String, Object> args) {
        String bound = UserContext.space(request); // Key 的空间绑定不可协商
        String requested = text(args.get("space"));
        if (bound != null && !"*".equals(bound)) { // 单空间 Key 只能停留在绑定空间
            if (!requested.isBlank() && !requested.equals(bound)) {
                throw new HttpException(403, 40301, "不能访问绑定空间之外的内容");
            }
            return bound;
        }
        return requested.isBlank() ? "personal" : requested; // 全部空间 Key 与 JWT 都必须命中配置白名单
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

    private static int integer(Object value, int fallback) {
        try {
            return value == null ? fallback : Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException error) {
            return fallback;
        }
    }
}
