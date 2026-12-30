package com.aice.gateway.db; // 业务库的向前兼容迁移模块
import javax.sql.DataSource; // 绑定与初始化器相同的数据源
import java.util.List; // 保存待检查列清单
import java.util.Map; // 读取 PRAGMA 结果
import org.springframework.boot.autoconfigure.sql.init.SqlDataSourceScriptDatabaseInitializer; // 在幂等建表完成后接续小型结构迁移
import org.springframework.boot.sql.init.DatabaseInitializationSettings; // 复用 Spring SQL 资源设置
import org.springframework.context.annotation.Bean; // 声明替代默认脚本初始化器
import org.springframework.context.annotation.Configuration; // 注册迁移配置
import org.springframework.jdbc.core.JdbcTemplate; // 读取 SQLite 已有字段并执行增列
@Configuration // 确保旧版本业务库升级时也具备新增字段
public class SchemaMigration { // 只执行可重复的增列迁移，不删除旧数据
    private record Column(String table, String name, String definition) {} // 一条可幂等执行的增列定义
    private static final List<Column> COLUMNS = List.of( // 迁移清单覆盖原型替换所需的新字段
            new Column("persona", "description", "TEXT NOT NULL DEFAULT ''"),
            new Column("persona", "prompt", "TEXT NOT NULL DEFAULT ''"),
            new Column("persona", "model_id", "TEXT NOT NULL DEFAULT ''"),
            new Column("persona", "temperature", "REAL NOT NULL DEFAULT 0.3"),
            new Column("persona", "avatar", "TEXT NOT NULL DEFAULT ''"),
            new Column("persona", "is_default", "INTEGER NOT NULL DEFAULT 0"),
            new Column("api_key", "name", "TEXT NOT NULL DEFAULT ''"),
            new Column("api_key", "tool_id", "TEXT"),
            new Column("api_key", "capabilities_json", "TEXT NOT NULL DEFAULT '[]'"),
            new Column("api_key", "rate_limit_per_min", "INTEGER NOT NULL DEFAULT 120"),
            new Column("api_key", "last_used_at", "TEXT"),
            new Column("api_key", "call_count", "INTEGER NOT NULL DEFAULT 0"),
            new Column("conversation", "title", "TEXT NOT NULL DEFAULT ''"),
            new Column("conversation", "preview", "TEXT NOT NULL DEFAULT ''"),
            new Column("conversation", "last_message_at", "TEXT"),
            new Column("conversation", "message_count", "INTEGER NOT NULL DEFAULT 0"),
            new Column("conversation_message", "citations_json", "TEXT NOT NULL DEFAULT '[]'"),
            new Column("conversation_message", "duration_ms", "INTEGER NOT NULL DEFAULT 0"),
            new Column("conversation_message", "model", "TEXT NOT NULL DEFAULT ''"),
            new Column("conversation_message", "refused", "INTEGER NOT NULL DEFAULT 0"),
            new Column("staged_ingest", "reason", "TEXT NOT NULL DEFAULT ''"),
            new Column("staged_ingest", "risk", "TEXT NOT NULL DEFAULT 'LOW'"),
            new Column("staged_ingest", "operation", "TEXT NOT NULL DEFAULT 'WRITE'"),
            new Column("staged_ingest", "source_type", "TEXT NOT NULL DEFAULT 'TOOL'"),
            new Column("index_task", "mode", "TEXT NOT NULL DEFAULT 'incremental'"), // 索引任务记录全量或增量方式
            new Column("index_task", "vector", "INTEGER NOT NULL DEFAULT 1"), // 是否同步向量索引
            new Column("index_task", "phase", "TEXT NOT NULL DEFAULT ''"), // 当前执行阶段
            new Column("index_task", "progress", "INTEGER NOT NULL DEFAULT 0"), // 0 到 100 的进度
            new Column("index_task", "note", "TEXT NOT NULL DEFAULT ''"), // 用户提交的备注
            new Column("index_task", "retry_of", "TEXT") // 重试来源任务编号
    ); // 结束迁移清单

    @Bean // 显式定义初始化器让 Spring 自动建立组件依赖顺序
    public SqlDataSourceScriptDatabaseInitializer dataSourceScriptDatabaseInitializer(DataSource dataSource) { // 所有数据访问组件启动前完成 schema 与迁移
        DatabaseInitializationSettings settings = new DatabaseInitializationSettings(); // 使用官方 SQL 初始化参数
        settings.setSchemaLocations(List.of("classpath:schema.sql")); // 继续执行现有幂等建表资源
        settings.setMode(org.springframework.boot.sql.init.DatabaseInitializationMode.ALWAYS); // SQLite 也必须执行初始化
        settings.setEncoding(java.nio.charset.StandardCharsets.UTF_8); // 中文注释与建表语句统一 UTF-8
        return new SqlDataSourceScriptDatabaseInitializer(dataSource, settings) { // 在同一个框架初始化生命周期追加兼容迁移
            @Override // 初始化完成之前执行旧表字段探测
            public boolean initializeDatabase() { // Spring 的数据库初始化依赖会等待此方法完成
                boolean initialized = super.initializeDatabase(); // 先创建新表，保留已存在的用户与数据
                JdbcTemplate jdbc = new JdbcTemplate(dataSource); // 使用同一数据源查询实际表结构
                migrateCitations(jdbc); // 保持第 3-5 周旧库的引用列兼容
                for (Column column : COLUMNS) { // 逐列执行幂等检查
                    addColumnIfMissing(jdbc, column); // 旧库补列，新库跳过
                } // 结束增列循环
                migrateApprovalActors(jdbc); // 历史审批日志按暂存记录回填接入工具来源
                return initialized; // 保持框架数据库初始化完成信号
            } // 结束幂等升级方法
        }; // 返回框架管理的初始化器
    } // 结束初始化器配置

    private static void migrateCitations(JdbcTemplate jdbc) { // 旧版 query_log 可能缺少引用列
        boolean found = tables(jdbc, "query_log").stream().anyMatch(row -> "citations_json".equals(row.get("name"))); // 通过 PRAGMA 判断列是否存在
        if (!found) { // 允许第 3-5 周已有数据库无损升级
            jdbc.execute("ALTER TABLE query_log ADD COLUMN citations_json TEXT NOT NULL DEFAULT '[]'"); // 为历史记录提供空引用默认值
        } // 结束判断
    } // 结束旧版引用列迁移

    private static void migrateApprovalActors(JdbcTemplate jdbc) { // 历史审批日志不再统一记为人工，而是归属提交该变更的接入工具
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id,user_id,target,commit_hash,created_at FROM change_log WHERE type='APPROVE' AND actor_type='HUMAN' AND actor='人工'");
        for (Map<String, Object> row : rows) {
            String commit = row.get("commit_hash") == null ? "" : String.valueOf(row.get("commit_hash"));
            List<Map<String, Object>> matches;
            if (!commit.isBlank() && !"null".equals(commit)) { // 已提交记录按提交号与目标精确匹配
                matches = jdbc.queryForList("SELECT COALESCE(NULLIF(t.name,''), NULLIF(k.name,'')) AS name FROM staged_ingest s JOIN api_key k ON k.id=s.key_id LEFT JOIN tool t ON t.id=k.tool_id WHERE s.user_id=? AND s.commit_hash=? AND s.target_path=? LIMIT 1", row.get("user_id"), commit, row.get("target"));
            } else { // 拒绝记录没有提交号，按目标与拒绝时间最近匹配
                matches = jdbc.queryForList("SELECT COALESCE(NULLIF(t.name,''), NULLIF(k.name,'')) AS name FROM staged_ingest s JOIN api_key k ON k.id=s.key_id LEFT JOIN tool t ON t.id=k.tool_id WHERE s.user_id=? AND s.target_path=? AND s.status='REJECTED' ORDER BY abs(julianday(s.updated_at)-julianday(?)) LIMIT 1", row.get("user_id"), row.get("target"), row.get("created_at"));
            }
            if (matches.isEmpty()) {
                continue;
            }
            Object name = matches.getFirst().get("name");
            if (name == null || String.valueOf(name).isBlank()) {
                continue;
            }
            jdbc.update("UPDATE change_log SET actor_type='AI', actor=? WHERE id=?", String.valueOf(name), row.get("id"));
        }
    }

    private static void addColumnIfMissing(JdbcTemplate jdbc, Column column) { // 单列幂等升级
        boolean found = tables(jdbc, column.table()).stream().anyMatch(row -> column.name().equals(row.get("name"))); // 读取真实列名
        if (!found) { // 只在缺失时执行 ALTER，重复启动保持无副作用
            jdbc.execute("ALTER TABLE " + column.table() + " ADD COLUMN " + column.name() + " " + column.definition()); // 表名和定义都来自内部常量
        } // 结束判断
    } // 结束单列升级

    private static List<Map<String, Object>> tables(JdbcTemplate jdbc, String table) { // 读取一张表的列信息
        return jdbc.queryForList("PRAGMA table_info(" + table + ")"); // 表名仅来自内部常量清单
    } // 结束列读取
} // 结束数据库迁移配置