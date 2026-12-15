package com.aice.gateway.ops; // 声明结构化只读数据接口所在包

import com.aice.gateway.audit.AuditService; // 复用异步查询审计
import com.aice.gateway.auth.UserContext; // 只读取认证上下文身份
import com.aice.gateway.common.ApiResponse; // 统一响应外壳
import com.aice.gateway.common.HttpException; // 参数错误
import com.aice.gateway.ingest.DocumentService; // 查询自己提交的暂存状态
import com.aice.gateway.ingest.IngestController; // 复用脱敏状态视图
import com.aice.gateway.key.ScopeChecker; // 空间与读权限检查
import jakarta.servlet.http.HttpServletRequest; // 当前请求
import java.util.LinkedHashMap; // 稳定字段顺序
import java.util.List; // 列表响应
import java.util.Map; // 对象响应
import java.util.concurrent.TimeUnit; // 审计耗时单位
import org.springframework.jdbc.core.JdbcTemplate; // 参数化 SQL
import org.springframework.web.bind.annotation.GetMapping; // 只读请求
import org.springframework.web.bind.annotation.RequestParam; // 空间与条数参数
import org.springframework.web.bind.annotation.RestController; // 控制器

@RestController // 外部 AI 的结构化只读代替任意 SQL
public class DataController { // 只返回本人、绑定空间、脱敏字段
    private final ScopeChecker scopes; // 统一空间授权
    private final JdbcTemplate jdbc; // 只执行固定 SQL
    private final DocumentService documents; // 暂存元数据
    private final AuditService audit; // 查询审计

    public DataController(ScopeChecker scopes, JdbcTemplate jdbc, DocumentService documents, AuditService audit) {
        this.scopes = scopes;
        this.jdbc = jdbc;
        this.documents = documents;
        this.audit = audit;
    }

    @GetMapping("/v1/data/overview") // 当前空间与 Key 的聚合计数
    public ApiResponse<Map<String, Object>> overview(HttpServletRequest request,
            @RequestParam(defaultValue = "personal") String space) {
        long userId = UserContext.currentId(request);
        Long keyId = UserContext.keyId(request);
        scopes.require(request, space, "read"); // 读权限即可
        long started = System.nanoTime();
        long documentCount = count("SELECT COUNT(*) FROM doc WHERE user_id=? AND space=?", userId, space);
        Map<String, Long> staged = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT status, COUNT(*) AS total FROM staged_ingest WHERE user_id=? AND (? IS NULL OR key_id=?) GROUP BY status",
                userId, keyId, keyId)) {
            staged.put(String.valueOf(row.get("status")), ((Number) row.get("total")).longValue());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("space", space);
        result.put("documents", documentCount); // 当前空间文档数
        result.put("pending", staged); // 自己提交的暂存状态计数
        result.put("lastUpdated", jdbc.queryForObject("SELECT MAX(updated_at) FROM doc WHERE user_id=? AND space=?", String.class, userId, space)); // 最近更新时间
        audit.recordQuery(userId, keyId, space, "data_overview", 200, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), 1);
        return ApiResponse.ok(result);
    }

    @GetMapping("/v1/data/documents") // 文档元数据列表，不返回正文
    public ApiResponse<List<Map<String, Object>>> documents(HttpServletRequest request,
            @RequestParam(defaultValue = "personal") String space,
            @RequestParam(defaultValue = "50") int limit) {
        long userId = UserContext.currentId(request);
        Long keyId = UserContext.keyId(request);
        scopes.require(request, space, "read");
        int safeLimit = Math.max(1, Math.min(200, limit)); // 单次最多 200 条
        long started = System.nanoTime();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, target_path, status, content_hash, updated_at FROM doc WHERE user_id=? AND space=? ORDER BY updated_at DESC, id DESC LIMIT ?",
                userId, space, safeLimit);
        List<Map<String, Object>> result = new java.util.ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.get("id"));
            item.put("path", row.get("target_path")); // 空间内相对路径
            item.put("status", row.get("status")); // 文档状态
            item.put("contentHash", row.get("content_hash")); // 可用于后续 baseHash 比对
            item.put("updatedAt", row.get("updated_at"));
            result.add(item);
        }
        audit.recordQuery(userId, keyId, space, "data_documents", 200, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), result.size());
        return ApiResponse.ok(result);
    }

    @GetMapping("/v1/data/pending") // 自己提交的审批状态，与 /v1/ingest 同源
    public ApiResponse<List<Map<String, Object>>> pending(HttpServletRequest request,
            @RequestParam(defaultValue = "50") int limit) {
        long userId = UserContext.currentId(request);
        Long keyId = UserContext.keyId(request);
        int safeLimit = Math.max(1, Math.min(200, limit));
        long started = System.nanoTime();
        List<Map<String, Object>> result = documents.listByKey(userId, keyId).stream()
                .limit(safeLimit)
                .map(IngestController::statusView)
                .toList(); // 不返回 before/after/diff
        String space = UserContext.space(request); // Key 的绑定空间或登录用户的默认空间
        if (space == null || "*".equals(space)) {
            space = "personal";
        }
        audit.recordQuery(userId, keyId, space, "data_pending", 200, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), result.size());
        return ApiResponse.ok(result);
    }

    private long count(String sql, Object... args) { // 聚合为空时返回零
        Long value = jdbc.queryForObject(sql, Long.class, args);
        return value == null ? 0 : value; // 固定 SQL 来自本类常量位置
    }
}
