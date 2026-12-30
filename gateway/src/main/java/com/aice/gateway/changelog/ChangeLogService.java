package com.aice.gateway.changelog; // 统一变更日志
import com.aice.gateway.common.HttpException; // 统一资源错误
import com.aice.gateway.common.ApiResponse; // 控制器响应外壳
import com.aice.gateway.auth.UserContext; // 当前用户
import jakarta.servlet.http.HttpServletRequest; // 请求身份
import java.time.Instant; // 时间过滤
import java.util.ArrayList; // 参数拼接
import java.util.LinkedHashMap; // 可空字段
import java.util.List; // 返回列表
import java.util.Map; // 返回对象
import org.springframework.jdbc.core.JdbcTemplate; // 业务库
import org.springframework.stereotype.Service; // 注册服务

@Service // 所有模块通过同一入口写变更历史
public class ChangeLogService {
    public static final String TYPE_WRITE = "WRITE"; // 写入
    public static final String TYPE_APPROVE = "APPROVE"; // 审批
    public static final String TYPE_INDEX = "INDEX"; // 索引
    public static final String TYPE_CONFIG = "CONFIG"; // 配置
    public static final String TYPE_TOOL = "TOOL"; // 工具
    public static final String TYPE_SECURITY = "SECURITY"; // 安全
    private final JdbcTemplate jdbc;

    public ChangeLogService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Actor(String type, String name) {} // 变更来源类型与展示名

    public Actor stagedActor(long userId, Long keyId, String sourceType, String clientId) { // 审批结果归属到提交该变更的接入工具
        if (keyId != null) {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT COALESCE(NULLIF(t.name,''), NULLIF(k.name,''), NULLIF(?,''), '外部工具') AS name FROM api_key k LEFT JOIN tool t ON t.id=k.tool_id WHERE k.id=? AND k.user_id=?",
                    clientId == null ? "" : clientId, keyId, userId);
            if (!rows.isEmpty()) {
                return new Actor("AI", String.valueOf(rows.getFirst().get("name")));
            }
        }
        if ("ASSISTANT".equalsIgnoreCase(sourceType)) {
            return new Actor("AI", "内置问答");
        }
        if ("TOOL".equalsIgnoreCase(sourceType)) {
            return new Actor("AI", clientId == null || clientId.isBlank() ? "外部工具" : clientId);
        }
        return new Actor("HUMAN", "人工");
    }

    public void record(long userId, String actorType, String actor, String action, String target,
            String result, String commit, String type, String detail, String diffJson) {
        jdbc.update("INSERT INTO change_log(user_id,actor_type,actor,action,target,result,commit_hash,type,detail,diff_json,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                userId, actorType == null ? "SYSTEM" : actorType, actor == null ? "" : actor, action == null ? "" : action,
                target == null ? "" : target, result == null ? "SUCCESS" : result, commit, type == null ? TYPE_CONFIG : type,
                detail == null ? "" : detail, diffJson, Instant.now().toString(), Instant.now().toString());
    }

    public Map<String, Object> list(long userId, String actor, String type, String from, String to, String q, int page, int size) {
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(" WHERE user_id=?");
        args.add(userId);
        if (actor != null && !actor.isBlank() && !"all".equals(actor)) {
            where.append(" AND actor_type=?");
            args.add(actor.toUpperCase());
        }
        if (type != null && !type.isBlank() && !"all".equals(type)) {
            where.append(" AND type=?");
            args.add(type.toUpperCase());
        }
        if (from != null && !from.isBlank()) {
            where.append(" AND julianday(created_at)>=julianday(?)");
            args.add(from);
        }
        if (to != null && !to.isBlank()) {
            where.append(" AND julianday(created_at)<=julianday(?)");
            args.add(to);
        }
        if (q != null && !q.isBlank()) {
            where.append(" AND (action LIKE ? OR target LIKE ? OR detail LIKE ? OR COALESCE(commit_hash,'') LIKE ?)");
            String like = "%" + q.trim() + "%";
            args.add(like);
            args.add(like);
            args.add(like);
            args.add(like);
        }
        int total = jdbc.queryForObject("SELECT COUNT(*) FROM change_log" + where, Integer.class, args.toArray());
        int safeSize = Math.max(1, Math.min(100, size));
        int safePage = Math.max(1, page);
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(safeSize);
        pageArgs.add((safePage - 1) * safeSize);
        List<Map<String, Object>> items = jdbc.queryForList("SELECT id,actor_type,actor,action,target,result,commit_hash,type,detail,diff_json,created_at FROM change_log" + where + " ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?", pageArgs.toArray())
                .stream().map(this::shape).toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", total);
        result.put("page", safePage);
        result.put("size", safeSize);
        result.put("items", items);
        return result;
    }

    public Map<String, Object> stats(long userId, String from, String to) {
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(" WHERE user_id=?");
        args.add(userId);
        if (from != null && !from.isBlank()) {
            where.append(" AND julianday(created_at)>=julianday(?)");
            args.add(from);
        }
        if (to != null && !to.isBlank()) {
            where.append(" AND julianday(created_at)<=julianday(?)");
            args.add(to);
        }
        Map<String, Object> row = jdbc.queryForMap("SELECT COUNT(*) AS total, SUM(CASE WHEN actor_type='SYSTEM' THEN 1 ELSE 0 END) AS system, SUM(CASE WHEN actor_type='HUMAN' THEN 1 ELSE 0 END) AS human, SUM(CASE WHEN actor_type='AI' THEN 1 ELSE 0 END) AS ai, SUM(CASE WHEN result='FAIL' THEN 1 ELSE 0 END) AS fail FROM change_log" + where, args.toArray());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", number(row.get("total")));
        result.put("system", number(row.get("system")));
        result.put("human", number(row.get("human")));
        result.put("ai", number(row.get("ai")));
        result.put("fail", number(row.get("fail")));
        return result;
    }

    public Map<String, Object> get(long userId, long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id,actor_type,actor,action,target,result,commit_hash,type,detail,diff_json,created_at FROM change_log WHERE id=? AND user_id=?", id, userId);
        if (rows.isEmpty()) {
            throw new HttpException(404, 40401, "变更记录不存在");
        }
        return shape(rows.getFirst());
    }

    public String export(long userId, String from, String to) {
        Map<String, Object> page = list(userId, "all", "all", from, to, "", 1, 100);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) page.get("items");
        StringBuilder csv = new StringBuilder("\uFEFF时间,来源,操作,目标,结果,提交,类型,说明\r\n");
        for (Map<String, Object> item : items) {
            csv.append(csv(item.get("createdAt"))).append(',').append(csv(item.get("actor")))
                    .append(',').append(csv(item.get("action"))).append(',').append(csv(item.get("target")))
                    .append(',').append(csv(item.get("result"))).append(',').append(csv(item.get("commit")))
                    .append(',').append(csv(item.get("type"))).append(',').append(csv(item.get("detail"))).append("\r\n");
        }
        return csv.toString();
    }

    private Map<String, Object> shape(Map<String, Object> row) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", row.get("id"));
        item.put("actorType", row.get("actor_type"));
        item.put("actor", row.get("actor"));
        item.put("action", row.get("action"));
        item.put("target", row.get("target"));
        item.put("result", row.get("result"));
        item.put("commit", row.get("commit_hash"));
        item.put("type", row.get("type"));
        item.put("detail", row.get("detail"));
        item.put("diffJson", row.get("diff_json"));
        item.put("createdAt", row.get("created_at"));
        return item;
    }

    private static long number(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    private static String csv(Object value) {
        return "\"" + String.valueOf(value == null ? "" : value).replace("\"", "\"\"") + "\"";
    }
}