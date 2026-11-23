package com.aice.gateway.db; // 业务库的向前兼容迁移模块
import javax.sql.DataSource; // 绑定与初始化器相同的数据源
import org.springframework.boot.autoconfigure.sql.init.SqlDataSourceScriptDatabaseInitializer; // 在幂等建表完成后接续小型结构迁移
import org.springframework.boot.sql.init.DatabaseInitializationSettings; // 复用 Spring SQL 资源设置
import org.springframework.context.annotation.Bean; // 声明替代默认脚本初始化器
import org.springframework.context.annotation.Configuration; // 注册迁移配置
import org.springframework.jdbc.core.JdbcTemplate; // 读取 SQLite 已有字段
@Configuration // 确保旧版本业务库升级时也具备引用审计列
public class SchemaMigration { // 当前仅执行可重复的增列迁移，不删除旧数据
    @Bean // 显式定义初始化器让 Spring 自动建立组件依赖顺序
    public SqlDataSourceScriptDatabaseInitializer dataSourceScriptDatabaseInitializer(DataSource dataSource) { // 所有数据访问组件启动前完成 schema 与迁移
        DatabaseInitializationSettings settings = new DatabaseInitializationSettings(); // 使用官方 SQL 初始化参数
        settings.setSchemaLocations(java.util.List.of("classpath:schema.sql")); // 继续执行现有幂等建表资源
        settings.setMode(org.springframework.boot.sql.init.DatabaseInitializationMode.ALWAYS); // SQLite 也必须执行初始化
        settings.setEncoding(java.nio.charset.StandardCharsets.UTF_8); // 中文注释与建表语句统一 UTF-8
        return new SqlDataSourceScriptDatabaseInitializer(dataSource, settings) { // 在同一个框架初始化生命周期追加兼容迁移
            @Override // 初始化完成之前执行旧表字段探测
            public boolean initializeDatabase() { // Spring 的数据库初始化依赖会等待此方法完成
                boolean initialized = super.initializeDatabase(); // 先创建新表，保留已存在的用户与数据
                JdbcTemplate jdbc = new JdbcTemplate(dataSource); // 使用同一数据源查询实际表结构
                boolean found = jdbc.queryForList("PRAGMA table_info(query_log)").stream().anyMatch(row -> "citations_json".equals(row.get("name"))); // 老版本没有引用字段时才迁移
                if (!found) { // 允许第 3–5 周已有数据库无损升级
                    jdbc.execute("ALTER TABLE query_log ADD COLUMN citations_json TEXT NOT NULL DEFAULT '[]'"); // 为历史记录提供空引用默认值
                } // 结束增列判断
                return initialized; // 保持框架数据库初始化完成信号
            } // 结束幂等升级方法
        }; // 返回框架管理的初始化器
    } // 结束初始化器配置
} // 结束数据库迁移配置
