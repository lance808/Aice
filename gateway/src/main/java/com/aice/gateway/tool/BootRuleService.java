package com.aice.gateway.tool; // 内置工具规则文本

import com.aice.gateway.changelog.ChangeLogService; // 规则修改写日志
import com.aice.gateway.common.HttpException; // 统一业务异常
import java.nio.charset.StandardCharsets; // 规则文本 UTF-8
import java.security.MessageDigest; // 规则摘要
import java.security.NoSuchAlgorithmException; // 固定算法不可用时明确失败
import java.time.Instant; // 更新时间
import java.util.HexFormat; // 摘要转十六进制
import java.util.LinkedHashMap; // 稳定响应字段
import java.util.List; // 查询结果
import java.util.Map; // 响应对象
import org.springframework.jdbc.core.JdbcTemplate; // 业务库
import org.springframework.stereotype.Service; // 注册服务

@Service // aice_boot 规则文本的读取与保存
public class BootRuleService {
    public static final String TOOL = "aice_boot"; // 对应 MCP 工具名
    public static final int MAX_CHARS = 20000; // 规则文本上限，避免撑爆模型上下文
    private static final String DEFAULT_RULE = """
            # Aice 规则

            （此文本尚未自定义，可在桌面端「管理 → 工具」中编辑。）

            - 需要回顾长期记忆时，先调用 aice_search 检索，再作答。
            - 需要写入记忆或工作经验时，调用 aice_ingest 提交候选，等待桌面端人工批准。
            """;
    private final JdbcTemplate jdbc;
    private final ChangeLogService changes;

    public BootRuleService(JdbcTemplate jdbc, ChangeLogService changes) {
        this.jdbc = jdbc;
        this.changes = changes;
    }

    public Map<String, Object> payload() { // aice_boot 返回值与桌面编辑页共用同一结构
        List<String[]> rows = jdbc.query("SELECT content, updated_at FROM tool_rule WHERE tool=?",
                (rs, index) -> new String[]{rs.getString("content"), rs.getString("updated_at")}, TOOL);
        String content = rows.isEmpty() || rows.getFirst()[0] == null ? DEFAULT_RULE : rows.getFirst()[0];
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", content);
        result.put("hash", sha256(content));
        result.put("updatedAt", rows.isEmpty() ? null : rows.getFirst()[1]);
        result.put("customized", !rows.isEmpty());
        return result;
    }

    public Map<String, Object> save(long userId, String raw) {
        if (raw == null || raw.isBlank()) {
            throw new HttpException(400, 40001, "规则文本不能为空");
        }
        String content = raw.strip();
        if (content.length() > MAX_CHARS) {
            throw new HttpException(400, 40001, "规则文本最多 " + MAX_CHARS + " 字");
        }
        String now = Instant.now().toString();
        jdbc.update("INSERT INTO tool_rule(tool,content,updated_by,updated_at) VALUES(?,?,?,?) ON CONFLICT(tool) DO UPDATE SET content=excluded.content,updated_by=excluded.updated_by,updated_at=excluded.updated_at",
                TOOL, content, userId, now);
        changes.record(userId, "HUMAN", "人工", "更新工具规则", TOOL, "SUCCESS", null,
                ChangeLogService.TYPE_TOOL, "规则文本已更新（" + content.length() + " 字）", null);
        return payload();
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 不可用", error);
        }
    }
}
