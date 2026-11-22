package com.aice.gateway; // 使用与应用相同的根包启动集成测试
import com.aice.gateway.auth.JwtUtil; // 调用真实签发器生成测试令牌
import com.aice.gateway.auth.PasswordService; // 使用真实 BCrypt 验证数据库只存哈希
import com.aice.gateway.db.UserMapper; // 检查计划中的 mapper 与用户持久化
import com.fasterxml.jackson.databind.JsonNode; // 读取接口返回的业务数据
import com.fasterxml.jackson.databind.ObjectMapper; // 构造和解析测试 JSON
import io.jsonwebtoken.Jwts; // 构造过期与错误签名的边界令牌
import io.jsonwebtoken.security.Keys; // 为边界令牌生成签名密钥
import java.nio.charset.StandardCharsets; // 固定测试签名密钥编码
import java.nio.file.Path; // 指定测试独占的 SQLite 文件
import java.time.Instant; // 构造已经过期的时间点
import java.util.Date; // 转换令牌库接收的时间类型
import java.util.Map; // 生成请求对象
import org.junit.jupiter.api.Test; // 声明独立的验收用例
import org.springframework.beans.factory.annotation.Autowired; // 注入真实应用组件
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc; // 通过 MVC 全链路执行控制器和拦截器
import org.springframework.boot.test.context.SpringBootTest; // 加载真实 Spring 数据源和事务配置
import org.springframework.jdbc.core.JdbcTemplate; // 查询数据库及安装失败注入触发器
import org.springframework.test.context.DynamicPropertyRegistry; // 覆盖测试专用数据库路径
import org.springframework.test.context.DynamicPropertySource; // 声明动态配置入口
import org.springframework.test.web.servlet.MockMvc; // 不占用端口的 HTTP 接口执行器
import org.springframework.test.web.servlet.MvcResult; // 保存原始响应供额外检查
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder; // 复用各种请求构造器
import static org.assertj.core.api.Assertions.assertThat; // 使用可读断言检查响应和数据库
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*; // 引入请求构造入口
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*; // 引入状态与 JSON 断言
@SpringBootTest(properties = {"aice.jwt.secret=week-two-test-secret-at-least-32-bytes-long", "aice.bootstrap.username=admin", "aice.bootstrap.password=WeekTwo-test-password"}) // 仅测试配置使用固定账号与密钥
@AutoConfigureMockMvc // 包含真实拦截器和统一异常处理
class WeekTwoIntegrationTest { // 覆盖本周业务闭环及安全和事务边界
    private static final String SECRET = "week-two-test-secret-at-least-32-bytes-long"; // 与测试容器签名配置保持一致
    private static final String DB = Path.of("target", "week-two-" + java.util.UUID.randomUUID() + ".db").toAbsolutePath().toString(); // 每次运行使用新的文件避免污染用户业务库
    @DynamicPropertySource // 在容器初始化之前指定独立数据库
    static void database(DynamicPropertyRegistry registry) { // 提供 SQLite 文件路径配置
        registry.add("aice.db.path", () -> DB); // 测试产物统一放在已忽略的 target 中
    } // 结束测试数据源配置
    @Autowired MockMvc mvc; // 执行包含鉴权的实际 MVC 请求
    @Autowired ObjectMapper json; // 使用应用同一 JSON 序列化规则
    @Autowired JdbcTemplate jdbc; // 查询真实 SQLite 数据库
    @Autowired UserMapper users; // 验证用户数据访问组件
    @Autowired JwtUtil jwt; // 为已存在用户签发正常令牌
    @Autowired PasswordService passwords; // 验证密码哈希不可作为明文返回
    @Test // Day 7：数据库结构与密码存储验收
    void schemaAndPasswordStorage() throws Exception { // 检查六张基础表和两张版本审计表
        assertThat(users.selectOne()).isEqualTo(1); // 证明 mapper 真正连接成功
        for (String table : new String[]{"user", "persona", "api_key", "doc", "ingest_task", "audit", "persona_history", "action_log"}) { // 对计划中的每一张表检查字段
            assertThat(jdbc.queryForList("PRAGMA table_info(" + table + ")").stream().map(row -> row.get("name"))).contains("created_at", "updated_at"); // 所有表都有双时间戳
        } // 结束表结构检查
        var user = users.findByUsername("admin").orElseThrow(); // 首次启动应创建预置用户
        assertThat(user.passwordHash()).startsWith("$2").isNotEqualTo("WeekTwo-test-password"); // 数据库没有保存密码明文
        assertThat(passwords.matches("WeekTwo-test-password", user.passwordHash())).isTrue(); // 哈希仍能用于正确登录
        assertThat(jdbc.queryForObject("PRAGMA foreign_keys", Integer.class)).isEqualTo(1); // 新建连接也启用外键保护
    } // 结束数据库验收
    @Test // Day 8–9：真实登录和认证失败边界
    void loginAndAuthentication() throws Exception { // 检查令牌可用与错误统一返回
        mvc.perform(get("/v1/health")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ok")); // 精确健康检查白名单可以匿名访问
        JsonNode loggedIn = call(post("/v1/auth/login").contentType("application/json").content(json.writeValueAsString(Map.of("username", "admin", "password", "WeekTwo-test-password"))), 200); // 使用预置用户实际登录
        String token = loggedIn.path("data").path("token").asText(); // 从统一外壳提取令牌
        mvc.perform(get("/v1/auth/me").header("Authorization", "Bearer " + token)).andExpect(status().isOk()).andExpect(jsonPath("$.data.username").value("admin")).andExpect(jsonPath("$.data.passwordHash").doesNotExist()); // 用户接口仅暴露安全字段
        call(post("/v1/auth/login").contentType("application/json").content("{\"username\":\"admin\",\"password\":\"wrong\"}"), 401); // 错误密码返回统一 401
        call(post("/v1/auth/login").contentType("application/json").content("{\"username\":\"absent\",\"password\":\"wrong\"}"), 401); // 不存在的用户使用相同状态
        call(get("/v1/auth/me"), 401); // 缺少认证头拒绝访问
        call(get("/v1/personas"), 401); // 人设接口同样强制认证
        call(get("/v1/auth/me").header("Authorization", "Bearer nonsense"), 401); // 格式错误令牌不触发 500
        call(get("/v1/auth/me").header("Authorization", "Bearer " + token, "Bearer " + token), 401); // 重复认证头拒绝歧义
        String expired = Jwts.builder().subject("1").issuer("aice-gateway").expiration(Date.from(Instant.now().minusSeconds(60))).signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), Jwts.SIG.HS256).compact(); // 使用正确密钥签一个过期令牌
        call(get("/v1/auth/me").header("Authorization", "Bearer " + expired), 401); // 过期会话必须拒绝
        String forged = Jwts.builder().subject("1").issuer("aice-gateway").expiration(Date.from(Instant.now().plusSeconds(60))).signWith(Keys.hmacShaKeyFor("different-secret-at-least-32-bytes-long".getBytes(StandardCharsets.UTF_8)), Jwts.SIG.HS256).compact(); // 使用错误密钥签名
        call(get("/v1/auth/me").header("Authorization", "Bearer " + forged), 401); // 签名伪造必须拒绝
        String missingExpiration = Jwts.builder().subject("1").issuer("aice-gateway").signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), Jwts.SIG.HS256).compact(); // 构造缺少过期时间的签名令牌
        call(get("/v1/auth/me").header("Authorization", "Bearer " + missingExpiration), 401); // 有签名也必须包含 exp
        call(post("/v1/auth/login").contentType("application/json").content("{"), 400); // 非法 JSON 归一化为参数错误
        call(get("/v1/auth/me"), 401); // 上一个已登录请求不会向后续匿名请求泄露身份
    } // 结束认证验收
    @Test // Day 10–11：CRUD、三条历史、审计对应和用户隔离
    void personaVersionsAndOwnership() throws Exception { // 验证每一次成功变更的持久化结果
        String token = adminToken(); // 使用管理员的有效 JWT
        JsonNode created = call(authorized(post("/v1/personas"), token).content(body("版本验收", 0)), 201).path("data"); // 创建初始版本
        long id = created.path("id").asLong(); // 获取数据库分配的人设编号
        assertThat(created.path("version").asInt()).isEqualTo(1); // 初始版本为一
        for (int version = 1; version <= 3; version++) { // 连续更新三次，以形成三条旧快照
            JsonNode updated = call(authorized(put("/v1/personas/" + id), token).content(body("第" + version + "次修改", version)), 200).path("data"); // 请求携带客户端已知版本
            assertThat(updated.path("version").asInt()).isEqualTo(version + 1); // 每次只递增一个版本
        } // 结束连续更新
        JsonNode history = call(authorized(get("/v1/personas/" + id + "/history"), token), 200).path("data"); // 查询用户可见历史
        assertThat(history.size()).isEqualTo(3); // 三次修改留存三份修改前快照
        assertThat(jdbc.queryForObject("SELECT name FROM persona_history WHERE persona_id=? AND version=1", String.class, id)).isEqualTo("版本验收"); // 快照确实保存变更前名称
        JsonNode actions = call(authorized(get("/v1/personas/" + id + "/actions"), token), 200).path("data"); // 查询对应审计记录
        assertThat(actions.size()).isEqualTo(4); // 创建一条加三次修改共四条
        assertThat(jdbc.queryForObject("SELECT count(*) FROM persona_history h JOIN action_log a ON a.persona_id=h.persona_id AND a.from_version=h.version AND a.to_version=h.version+1 WHERE h.persona_id=?", Integer.class, id)).isEqualTo(3); // 每条快照都能一一关联到成功修改审计
        call(authorized(put("/v1/personas/" + id), token).content(body("过期客户端", 1)), 409); // 陈旧版本不得覆盖新版本
        call(authorized(post("/v1/personas"), token).content("{\"name\":\"非法\",\"tone\":\"温和\",\"citationPolicy\":\"INVALID\",\"refusalPolicy\":\"STRICT\"}"), 400); // 非法策略值不得落库
        call(authorized(get("/v1/personas"), token), 200); // 列表接口可以读取现有人设
        call(authorized(get("/v1/personas/" + id), token), 200); // 单条详情接口可读
        String otherName = "other-" + java.util.UUID.randomUUID(); // 为隔离用例创建独立账号
        users.insert(otherName, passwords.hash("Another-user-password")); // 通过真实哈希保存另一个用户
        String other = jwt.createToken(users.findByUsername(otherName).orElseThrow().id()); // 为另一个用户签发真实令牌
        for (String suffix : new String[]{"", "/history", "/actions"}) { // 检查详情及两类历史都不越权
            call(authorized(get("/v1/personas/" + id + suffix), other), 404); // 外部用户看不到资源是否存在
        } // 结束越权读取检查
        call(authorized(put("/v1/personas/" + id), other).content(body("越权修改", 4)), 404); // 越权修改不得成功
        call(authorized(delete("/v1/personas/" + id), other), 404); // 越权删除不得成功
        call(authorized(delete("/v1/personas/" + id), token), 200); // 所有者能够软删除
        call(authorized(get("/v1/personas/" + id), token), 404); // 已删除人设不再对普通查询可见
        assertThat(call(authorized(get("/v1/personas/" + id + "/history"), token), 200).path("data").size()).isEqualTo(4); // 删除也留下一份旧版本快照
        assertThat(call(authorized(get("/v1/personas/" + id + "/actions"), token), 200).path("data").size()).isEqualTo(5); // 删除审计仍然可追溯
    } // 结束版本与归属验收
    @Test // Day 11：故障注入验证业务、快照和审计同事务
    void auditFailureRollsBackEntireChange() throws Exception { // 用真实数据库触发器模拟审计落库失败
        String token = adminToken(); // 获取有效用户身份
        long id = call(authorized(post("/v1/personas"), token).content(body("回滚前名称", 0)), 201).path("data").path("id").asLong(); // 准备独立人设
        jdbc.execute("CREATE TRIGGER fail_week_two_audit BEFORE INSERT ON action_log WHEN NEW.persona_id=" + id + " AND NEW.action='UPDATE' BEGIN SELECT RAISE(ABORT, 'injected audit failure'); END"); // 在 UPDATE 审计写入点制造真实失败
        try { // 确保故障触发器最终清除
            int status = mvc.perform(authorized(put("/v1/personas/" + id), token).content(body("不应保存的名称", 1))).andReturn().getResponse().getStatus(); // 执行应整体回滚的变更
            assertThat(status).isBetween(400, 599); // 故障请求不得返回成功
        } finally { // 无论断言是否通过都撤销故障注入
            jdbc.execute("DROP TRIGGER fail_week_two_audit"); // 恢复正常数据库行为
        } // 结束故障注入范围
        assertThat(jdbc.queryForObject("SELECT name FROM persona WHERE id=?", String.class, id)).isEqualTo("回滚前名称"); // 人设正文未提交
        assertThat(jdbc.queryForObject("SELECT version FROM persona WHERE id=?", Integer.class, id)).isEqualTo(1); // 版本号未递增
        assertThat(jdbc.queryForObject("SELECT count(*) FROM persona_history WHERE persona_id=?", Integer.class, id)).isZero(); // 失败变更没有孤立快照
        assertThat(jdbc.queryForObject("SELECT count(*) FROM action_log WHERE persona_id=?", Integer.class, id)).isEqualTo(1); // 只保留最初创建的审计
    } // 结束事务回滚验收
    private String adminToken() { // 在不重复 BCrypt 登录的场景生成有效管理员令牌
        return jwt.createToken(users.findByUsername("admin").orElseThrow().id()); // 用户必须真实存在
    } // 结束管理员令牌辅助方法
    private MockHttpServletRequestBuilder authorized(MockHttpServletRequestBuilder request, String token) { // 为业务请求添加统一认证与 JSON 类型
        return request.header("Authorization", "Bearer " + token).contentType("application/json"); // 同时保持请求方法与路径
    } // 结束请求认证辅助方法
    private String body(String name, int version) throws Exception { // 创建字段完整的请求体
        return json.writeValueAsString(Map.of("name", name, "tone", "温和简洁", "citationPolicy", "REQUIRED", "refusalPolicy", "STRICT", "version", version)); // POST 忽略额外版本字段，PUT 使用显式版本
    } // 结束请求体辅助方法
    private JsonNode call(MockHttpServletRequestBuilder request, int expectedStatus) throws Exception { // 统一检查状态与响应外壳
        MvcResult result = mvc.perform(request).andExpect(status().is(expectedStatus)).andExpect(jsonPath("$.code").exists()).andExpect(jsonPath("$.message").exists()).andReturn(); // 所有业务接口必须保持统一 JSON
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)); // 按 UTF-8 返回可断言 JSON
    } // 结束请求执行辅助方法
} // 结束本周集成测试
