package com.aice.gateway.persona; // 包声明：人设模块的数据库访问层

import java.sql.ResultSet; // 引入结果集接口用于显式映射数据库字段
import java.sql.SQLException; // 引入数据库异常类型用于行映射签名
import java.util.List; // 引入列表类型用于查询结果
import java.util.Optional; // 引入可空结果类型表达资源不存在
import org.springframework.dao.DataIntegrityViolationException; // 引入完整性异常确保不完整的写入触发事务回滚
import org.springframework.jdbc.core.JdbcTemplate; // 引入模板类执行绑定参数的数据库操作
import org.springframework.jdbc.core.RowMapper; // 引入行映射接口复用当前人设映射
import org.springframework.stereotype.Repository; // 引入仓储注解供容器发现数据库访问类

@Repository // 声明仓储组件：统一使用模板类访问数据库
public class PersonaMapper { // 人设仓储：每条资源查询及修改均包含用户条件
    private static final String PERSONA_COLUMNS = "id, name, tone, citation_policy, refusal_policy, version, description, prompt, model_id, temperature, avatar, is_default, created_at, updated_at"; // 当前人设公开字段集合
    private static final RowMapper<PersonaResponse> PERSONA_ROW = PersonaMapper::mapPersona; // 复用数据库列到驼峰响应的映射
    private final JdbcTemplate jdbcTemplate; // 数据库访问模板，由容器提供并加入当前事务

    public PersonaMapper(JdbcTemplate jdbcTemplate) { // 构造器注入模板，统一执行人设数据访问
        this.jdbcTemplate = jdbcTemplate; // 保存数据库操作依赖
    } // 仓储构造器结束

    public long insert(long userId, PersonaCreateRequest request) { // 创建人设并可靠获取数据库生成的标识
        Long id = jdbcTemplate.queryForObject("INSERT INTO persona (user_id, name, tone, citation_policy, refusal_policy, version, deleted, description, prompt, model_id, temperature, avatar, is_default) VALUES (?, ?, ?, ?, ?, 1, 0, ?, ?, ?, ?, ?, ?) RETURNING id", Long.class, userId, request.name(), request.tone(), request.citationPolicy(), request.refusalPolicy(), text(request.description()), text(request.prompt()), text(request.modelId()), request.temperature() == null ? 0.3 : request.temperature(), text(request.avatar()), Boolean.TRUE.equals(request.isDefault()) ? 1 : 0); // 使用返回子句规避驱动生成键接口的限制
        if (id == null) { // 返回标识缺失表示插入结果不完整
            throw new DataIntegrityViolationException("创建人设未返回标识"); // 让异常传播并回滚当前事务
        } // 返回标识检查结束
        if (Boolean.TRUE.equals(request.isDefault())) { // 新默认人设必须替换旧默认
            jdbcTemplate.update("UPDATE persona SET is_default=0 WHERE user_id=? AND id<>?", userId, id);
        } // 默认标记互斥结束
        return id; // 返回数据库实际生成的主键
    } // 创建仓储方法结束

    public List<PersonaResponse> list(long userId) { // 查询当前用户未删除的人设
        return jdbcTemplate.query("SELECT " + PERSONA_COLUMNS + " FROM persona WHERE user_id = ? AND deleted = 0 ORDER BY id DESC", PERSONA_ROW, userId); // 仅返回所属用户的有效资源并稳定排序
    } // 列表仓储方法结束

    public Optional<PersonaResponse> findActive(long userId, long id) { // 查询当前用户未删除的单个人设
        return jdbcTemplate.query("SELECT " + PERSONA_COLUMNS + " FROM persona WHERE id = ? AND user_id = ? AND deleted = 0", PERSONA_ROW, id, userId).stream().findFirst(); // 无所有权或已删除都返回空结果
    } // 有效人设查询结束

    public Optional<PersonaResponse> findOwned(long userId, long id) { // 查询所有权并允许已经软删除的人设
        return jdbcTemplate.query("SELECT " + PERSONA_COLUMNS + " FROM persona WHERE id = ? AND user_id = ?", PERSONA_ROW, id, userId).stream().findFirst(); // 历史与审计入口复用此查询验证所有权
    } // 所有人设查询结束

    public int update(long userId, long id, PersonaUpdateRequest request) { // 使用客户端版本执行乐观锁全量更新
        return jdbcTemplate.update("UPDATE persona SET name = ?, tone = ?, citation_policy = ?, refusal_policy = ?, description=?, prompt=?, model_id=?, temperature=?, avatar=?, is_default=?, version = version + 1, updated_at = strftime('%Y-%m-%dT%H:%M:%fZ','now') WHERE id = ? AND user_id = ? AND version = ? AND deleted = 0", request.name(), request.tone(), request.citationPolicy(), request.refusalPolicy(), text(request.description()), text(request.prompt()), text(request.modelId()), request.temperature() == null ? 0.3 : request.temperature(), text(request.avatar()), Boolean.TRUE.equals(request.isDefault()) ? 1 : 0, id, userId, request.version()); // 原子比较版本并递增，影响零行由服务映射为冲突
    } // 乐观锁更新结束

    public void setDefault(long userId, long id) { // 同一用户只保留一个默认人设
        jdbcTemplate.update("UPDATE persona SET is_default=CASE WHEN id=? THEN 1 ELSE 0 END, updated_at=strftime('%Y-%m-%dT%H:%M:%fZ','now') WHERE user_id=? AND deleted=0", id, userId);
    } // 默认人设切换结束

    public int softDelete(long userId, long id, int version) { // 软删除也使用读取到的版本执行乐观锁更新
        return jdbcTemplate.update("UPDATE persona SET deleted = 1, version = version + 1, updated_at = strftime('%Y-%m-%dT%H:%M:%fZ','now') WHERE id = ? AND user_id = ? AND version = ? AND deleted = 0", id, userId, version); // 删除保留资源归属并记录新的版本
    } // 软删除仓储方法结束

    public void insertHistory(long userId, PersonaResponse before) { // 写入变更前的完整业务状态和该版本时间
        int rows = jdbcTemplate.update("INSERT INTO persona_history (persona_id, user_id, version, name, tone, citation_policy, refusal_policy, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", before.id(), userId, before.version(), before.name(), before.tone(), before.citationPolicy(), before.refusalPolicy(), before.createdAt(), before.updatedAt()); // 唯一约束防止同一版本重复入历史
        requireSingleWrite(rows, "写入人设历史失败"); // 无实际写入也必须作为事务失败处理
    } // 历史写入结束

    public void insertAction(long userId, long personaId, String action, Integer fromVersion, int toVersion) { // 写入当前变更的版本流转审计
        int rows = jdbcTemplate.update("INSERT INTO action_log (user_id, persona_id, action, from_version, to_version) VALUES (?, ?, ?, ?, ?)", userId, personaId, action, fromVersion, toVersion); // 创建时前版本绑定为空值，时间使用数据库默认值
        requireSingleWrite(rows, "写入人设审计失败"); // 不吞掉日志失败，确保业务修改一起回滚
    } // 审计写入结束

    public List<PersonaHistoryResponse> history(long userId, long personaId) { // 查询指定用户的指定人设历史
        return jdbcTemplate.query("SELECT id, persona_id, version, name, tone, citation_policy, refusal_policy, created_at, updated_at FROM persona_history WHERE persona_id = ? AND user_id = ? ORDER BY version DESC, id DESC", PersonaMapper::mapHistory, personaId, userId); // 双重归属条件阻止历史数据跨用户泄露
    } // 历史列表查询结束

    public List<PersonaActionResponse> actions(long userId, long personaId) { // 查询指定用户的指定人设操作日志
        return jdbcTemplate.query("SELECT id, persona_id, action, from_version, to_version, created_at, updated_at FROM action_log WHERE persona_id = ? AND user_id = ? ORDER BY id DESC", PersonaMapper::mapAction, personaId, userId); // 保留删除日志并按最新操作优先返回
    } // 审计列表查询结束

    private static PersonaResponse mapPersona(ResultSet result, int rowNumber) throws SQLException { // 显式映射当前人设字段避免暴露内部用户标识
        return new PersonaResponse(result.getLong("id"), result.getString("name"), result.getString("tone"), result.getString("citation_policy"), result.getString("refusal_policy"), result.getInt("version"), result.getString("description"), result.getString("prompt"), result.getString("model_id"), result.getDouble("temperature"), result.getString("avatar"), result.getInt("is_default") == 1, result.getString("created_at"), result.getString("updated_at")); // 数据库下划线字段映射为记录中的驼峰字段
    } // 当前人设行映射结束

    private static String text(String value) { // 可空文本统一为空串
        return value == null ? "" : value;
    } // 文本默认值结束

    private static PersonaHistoryResponse mapHistory(ResultSet result, int rowNumber) throws SQLException { // 显式映射历史快照字段
        return new PersonaHistoryResponse(result.getLong("id"), result.getLong("persona_id"), result.getInt("version"), result.getString("name"), result.getString("tone"), result.getString("citation_policy"), result.getString("refusal_policy"), result.getString("created_at"), result.getString("updated_at")); // 历史响应不包含用户标识
    } // 历史快照行映射结束

    private static PersonaActionResponse mapAction(ResultSet result, int rowNumber) throws SQLException { // 显式映射操作日志并保留创建记录的空前版本
        int rawVersion = result.getInt("from_version"); // 先读取可空整数列
        Integer fromVersion = result.wasNull() ? null : rawVersion; // 通过结果集空值标记区分空值与数字零
        return new PersonaActionResponse(result.getLong("id"), result.getLong("persona_id"), result.getString("action"), fromVersion, result.getInt("to_version"), result.getString("created_at"), result.getString("updated_at")); // 日志响应只提供业务必要字段
    } // 操作日志行映射结束

    private static void requireSingleWrite(int rows, String message) { // 防止历史或审计写入无效却提交事务
        if (rows != 1) { // 每次快照和审计都必须恰好产生一行
            throw new DataIntegrityViolationException(message); // 非受检异常交由事务拦截器回滚
        } // 影响行数检查结束
    } // 单行写入检查结束
} // 人设仓储类结束
