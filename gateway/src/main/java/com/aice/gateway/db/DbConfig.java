package com.aice.gateway.db; // 声明数据库配置所在包
import java.nio.file.Files; // 创建数据库所在目录
import java.nio.file.Path; // 以跨平台方式解析数据库路径
import javax.sql.DataSource; // 使用标准数据源接口
import org.springframework.beans.factory.annotation.Value; // 读取环境变量映射后的应用配置
import org.springframework.context.annotation.Bean; // 声明容器管理的组件
import org.springframework.context.annotation.Configuration; // 声明配置类
import org.sqlite.SQLiteConfig; // 配置 SQLite 连接级别行为
import org.sqlite.SQLiteDataSource; // 使用 SQLite 原生数据源
@Configuration // 交给 Spring 加载数据源配置
public class DbConfig { // 集中约束业务数据库的连接方式
    @Bean // 让 JDBC、事务管理器和建表初始化器共享同一数据源
    public DataSource dataSource(@Value("${aice.db.path:./app.db}") String databasePath) throws Exception { // 默认在网关目录创建单文件业务库
        Path path = Path.of(databasePath).toAbsolutePath().normalize(); // 将配置转换成确定的绝对路径
        Files.createDirectories(path.getParent()); // 允许首次启动时自动创建数据目录
        SQLiteConfig config = new SQLiteConfig(); // 构造每条连接都会应用的参数
        config.enforceForeignKeys(true); // 所有连接强制校验外键，禁止孤立记录
        config.setBusyTimeout(5000); // 等待其他写事务最多五秒，降低瞬时锁冲突
        config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE); // 在事务开始时取得写锁，避免读后升级失败
        SQLiteDataSource source = new SQLiteDataSource(config); // 让每次连接均携带以上数据库配置
        source.setUrl("jdbc:sqlite:" + path); // 所有业务表都落入同一个 app.db 文件
        return source; // 返回给 Spring 的 JDBC 自动配置
    } // 结束数据源创建
} // 结束数据库配置
