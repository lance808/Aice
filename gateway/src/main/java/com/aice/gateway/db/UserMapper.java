package com.aice.gateway.db; // 声明用户数据访问包
import java.util.Optional; // 明确表达用户不存在的情况
import org.springframework.jdbc.core.JdbcTemplate; // 使用参数化 SQL 访问数据库
import org.springframework.jdbc.core.RowMapper; // 将 SQL 行映射为用户对象
import org.springframework.stereotype.Repository; // 注册数据访问组件
@Repository // 将用户映射器交给 Spring 注入
public class UserMapper { // 封装认证使用的最小用户数据库操作
    public record User(long id, String username, String passwordHash, String createdAt, String updatedAt) {} // 内部用户对象包含密码哈希，不直接作为接口响应
    private static final RowMapper<User> ROW = (rs, rowNum) -> new User(rs.getLong("id"), rs.getString("username"), rs.getString("password_hash"), rs.getString("created_at"), rs.getString("updated_at")); // 统一读取数据库字段
    private final JdbcTemplate jdbc; // 保存可参加 Spring 事务的 JDBC 模板
    public UserMapper(JdbcTemplate jdbc) { // 由容器注入数据库访问器
        this.jdbc = jdbc; // 记录 JDBC 模板
    } // 结束构造器
    public int selectOne() { // 提供计划中的 mapper 连通性检查
        return jdbc.queryForObject("SELECT 1", Integer.class); // 真正通过数据源执行查询
    } // 结束连通性检查
    public Optional<User> findByUsername(String username) { // 登录和预置用户检查按用户名查询
        return jdbc.query("SELECT * FROM user WHERE username = ?", ROW, username).stream().findFirst(); // 使用占位符防止 SQL 注入
    } // 结束按用户名查询
    public Optional<User> findById(long id) { // 鉴权时确认 JWT 对应用户仍存在
        return jdbc.query("SELECT * FROM user WHERE id = ?", ROW, id).stream().findFirst(); // 空结果不会触发数据库异常
    } // 结束按编号查询
    public void insert(String username, String passwordHash) { // 仅接收已经计算好的 BCrypt 哈希
        jdbc.update("INSERT INTO user(username, password_hash) VALUES (?, ?)", username, passwordHash); // 数据库负责分配编号和初始时间戳
    } // 结束创建用户
    public void updatePassword(long id, String passwordHash) { // 只更新当前用户的密码散列
        jdbc.update("UPDATE user SET password_hash=?,updated_at=strftime('%Y-%m-%dT%H:%M:%fZ','now') WHERE id=?", passwordHash, id); // 不改变用户名与创建时间
    } // 结束修改密码
} // 结束用户映射器
