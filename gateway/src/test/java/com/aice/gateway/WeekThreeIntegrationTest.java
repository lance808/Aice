package com.aice.gateway; // 使用应用根包加载真实网关上下文
import com.aice.gateway.audit.AuditService; // 调用真实异步审计服务并等待写入完成
import com.aice.gateway.auth.JwtUtil; // 为数据库中真实存在的用户签发令牌
import com.aice.gateway.auth.PasswordService; // 为独立测试用户生成密码哈希
import com.aice.gateway.db.UserMapper; // 创建隔离用户并查询管理员身份
import com.fasterxml.jackson.databind.JsonNode; // 解析统一响应与业务数组
import com.fasterxml.jackson.databind.ObjectMapper; // 生成合法的请求体并解析响应
import java.io.IOException; // 声明测试目录创建可能产生的异常
import java.nio.charset.StandardCharsets; // 按统一编码读取中文响应
import java.nio.file.Files; // 在容器启动前创建独占的测试记忆树
import java.nio.file.Path; // 将全部测试产物限定到构建目录
import java.time.Instant; // 生成符合接口约定的时间过滤参数
import java.util.ArrayList; // 收集审计结果中的操作标记
import java.util.List; // 描述审计查询的操作名列表
import java.util.Map; // 生成接口请求数据
import java.util.UUID; // 为数据库、目录、用户和事件生成独立标识
import org.junit.jupiter.api.Test; // 标记相互独立的集成用例
import org.springframework.beans.factory.annotation.Autowired; // 注入应用实际使用的组件
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc; // 启用包括真实拦截器的请求链路
import org.springframework.boot.test.context.SpringBootTest; // 启动真实应用和SQLite数据库
import org.springframework.jdbc.core.JdbcTemplate; // 验证哈希存储并固定审计事件时间
import org.springframework.test.context.DynamicPropertyRegistry; // 注册仅作用于本类的测试配置
import org.springframework.test.context.DynamicPropertySource; // 在应用初始化前准备路径与属性
import org.springframework.test.web.servlet.MockMvc; // 不监听端口地执行真实MVC接口
import org.springframework.test.web.servlet.MvcResult; // 保存状态与限流响应头
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder; // 复用认证请求构造器
import static org.assertj.core.api.Assertions.assertThat; // 引入集合与字段断言
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*; // 引入各类HTTP请求构造入口
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*; // 引入响应状态与JSON断言
@SpringBootTest(properties = {"aice.jwt.secret=week-three-test-secret-more-than-32-bytes-long", "aice.bootstrap.username=admin", "aice.bootstrap.password=testpassword", "aice.spaces.personal=个人", "aice.spaces.other=其他", "aice.api-key.rate-limit.capacity=10", "aice.api-key.rate-limit.refill-per-second=5"}) // 使用测试凭证及可快速恢复的独立限流配置
@AutoConfigureMockMvc // 保留真实认证、空间授权和异常处理链路
class WeekThreeIntegrationTest { // 覆盖第三周Key生命周期、权限、限流、模型和审计契约
    private static final String RUN = UUID.randomUUID().toString(); // 为本次容器启动分配唯一标识
    private static final Path DB = Path.of("target", "week-three-" + RUN + ".db").toAbsolutePath(); // SQLite使用测试独占文件
    private static final Path VAULT = Path.of("target", "week-three-vault-" + RUN).toAbsolutePath(); // 记忆树始终限定在测试构建目录
    @DynamicPropertySource // 在数据源与空间服务初始化前创建测试目录
    static void properties(DynamicPropertyRegistry registry) throws IOException { // 将文件系统准备错误明确报告为启动失败
        Files.createDirectories(DB.getParent()); // 确保SQLite父目录已经存在
        Files.createDirectories(VAULT.resolve("个人")); // 为绑定空间准备真实目录
        Files.createDirectories(VAULT.resolve("其他")); // 为跨空间拒绝用例准备存在的另一个空间
        registry.add("aice.db.path", () -> DB.toString()); // 覆盖业务库位置以隔离已有数据库
        registry.add("aice.vault.path", () -> VAULT.toString()); // 禁止测试读取或写入用户的真实记忆树
    } // 结束动态测试配置
    @Autowired MockMvc mvc; // 执行完整请求链路
    @Autowired ObjectMapper json; // 使用应用JSON编解码配置
    @Autowired JdbcTemplate jdbc; // 读取真实数据库持久化状态
    @Autowired UserMapper users; // 定位和创建测试用户
    @Autowired JwtUtil jwt; // 为独立用户签发合法JWT
    @Autowired PasswordService passwords; // 使用真实密码散列服务
    @Autowired AuditService audit; // 直接调用可等待的异步审计接口
    @Test // 验证创建时一次性返回明文以及后续仅展示元数据
    void apiKeyLifecycleKeepsSecretsOutOfMetadata() throws Exception { // 检查创建、持久化、列表与吊销闭环
        String token = adminToken(); // 使用真实管理员JWT管理Key
        JsonNode created = createKey(token, "read"); // 为本用例创建独立的只读Key
        long id = created.path("id").asLong(); // 取得持久化Key编号
        String raw = created.path("key").asText(); // 明文只从创建响应提取
        assertThat(id).isPositive(); // Key必须拥有稳定数据库编号
        assertThat(raw).isNotBlank(); // 创建成功必须提供可用凭证
        assertThat(created.path("prefix").asText()).isNotBlank(); // 创建响应必须包含可安全展示的前缀
        assertThat(created.path("scope").asText()).isEqualTo("read"); // 响应准确反映权限范围
        assertThat(created.path("space").asText()).isEqualTo("personal"); // 响应准确反映空间绑定
        String hash = jdbc.queryForObject("SELECT key_hash FROM api_key WHERE id=?", String.class, id); // 读取真实数据库凭证存储值
        assertThat(hash).isNotBlank().isNotEqualTo(raw); // 数据库不能把原始Key作为凭证字段保存
        JsonNode listed = call(authorized(get("/v1/api-keys"), token), 200).path("data"); // 使用JWT查询Key元数据列表
        assertThat(listed.isArray()).isTrue(); // 列表业务数据必须为数组
        boolean found = false; // 记录本次创建的Key是否出现于列表
        for (JsonNode metadata : listed) { // 对所有可见项检查敏感字段
            assertThat(metadata.has("key")).isFalse(); // 列表不能再次返回明文Key
            assertThat(metadata.has("hash")).isFalse(); // 列表不能暴露通用哈希字段
            assertThat(metadata.has("keyHash")).isFalse(); // 列表不能暴露驼峰命名的存储摘要
            assertThat(metadata.has("key_hash")).isFalse(); // 列表不能暴露数据库命名的摘要
            found |= metadata.path("id").asLong() == id; // 记录当前Key的列表可见性
        } // 结束元数据逐项检查
        assertThat(found).isTrue(); // 当前用户必须能够查看自己新建的Key
        assertThat(listed.toString()).doesNotContain(raw, hash); // 整个列表不能通过额外字段泄露凭证或摘要
        call(withKey(get("/v1/spaces/personal/access"), raw), 200); // 吊销前Key能够访问绑定空间
        call(authorized(delete("/v1/api-keys/" + id), token), 200); // 管理员JWT能够吊销所属Key
        assertThat(jdbc.queryForObject("SELECT revoked FROM api_key WHERE id=?", Integer.class, id)).isEqualTo(1); // 吊销必须持久化
        call(withKey(get("/v1/spaces/personal/access"), raw), 401); // 吊销后相同明文凭证立即失效
    } // 结束Key生命周期用例
    @Test // 验证管理接口只接受JWT并校验创建入参
    void apiKeyManagementRequiresJwtAndValidInput() throws Exception { // 不允许用已有Key扩展自身权限
        String token = adminToken(); // 获取本用例的管理员身份
        JsonNode key = createKey(token, "write"); // 即使写Key也不能管理其他Key
        String raw = key.path("key").asText(); // 提取外部认证凭证
        call(get("/v1/api-keys"), 401); // 匿名访问管理列表被拒绝
        call(post("/v1/api-keys").contentType("application/json").content("{\"scope\":\"read\",\"space\":\"personal\"}"), 401); // 匿名用户不能创建Key
        call(withKey(get("/v1/api-keys"), raw), 403); // Key不能查询管理列表
        call(withKey(post("/v1/api-keys"), raw).content("{\"scope\":\"read\",\"space\":\"personal\"}"), 403); // Key不能签发新凭证
        call(withKey(delete("/v1/api-keys/" + key.path("id").asLong()), raw), 403); // Key不能吊销凭证
        call(authorized(post("/v1/api-keys"), token).content("{\"scope\":\"admin\",\"space\":\"personal\"}"), 400); // 未定义的权限值不能落库
        call(authorized(post("/v1/api-keys"), token).content("{\"scope\":\"read\"}"), 400); // 创建必须明确绑定空间
        call(authorized(post("/v1/api-keys"), token).content("{"), 400); // 非法JSON返回参数错误
    } // 结束Key管理边界用例
    @Test // 验证不同用户的管理列表和吊销操作隔离
    void apiKeysAreOwnedByTheirCreatingUser() throws Exception { // 使用另一个真实用户尝试访问管理员Key
        JsonNode key = createKey(adminToken(), "read"); // 创建一个仅属于管理员的Key
        long otherId = newUser("key-owner"); // 创建独立的外部用户
        String otherToken = jwt.createToken(otherId); // 为另一个用户生成合法JWT
        JsonNode listed = call(authorized(get("/v1/api-keys"), otherToken), 200).path("data"); // 查询另一个用户的Key列表
        assertThat(listed.isArray()).isTrue(); // 空列表仍应保持数组类型
        assertThat(listed.size()).isZero(); // 用户不能看到其他用户的Key元数据
        call(authorized(delete("/v1/api-keys/" + key.path("id").asLong()), otherToken), 404); // 越权吊销隐藏Key的存在性
        call(withKey(get("/v1/spaces/personal/access"), key.path("key").asText()), 200); // 越权操作不能使原Key失效
    } // 结束Key归属隔离用例
    @Test // 验证只读与写权限以及不泄露空间存在性的拒绝结果
    void scopesAndSpacesAreCheckedBeforeSpaceDisclosure() throws Exception { // 对每一组断言使用新Key避免共享限流状态
        String read = createKey(adminToken(), "read").path("key").asText(); // 创建绑定个人空间的只读凭证
        assertThat(call(withKey(get("/v1/spaces/personal/access"), read), 200).path("data").path("space").asText()).isEqualTo("personal"); // 读权限能够读取绑定空间
        call(withKey(post("/v1/spaces/personal/access"), read), 403); // 读权限不能执行写操作
        JsonNode other = call(withKey(get("/v1/spaces/other/access"), read), 403); // 对存在但未授权的空间返回禁止访问
        JsonNode missing = call(withKey(get("/v1/spaces/missing-" + UUID.randomUUID() + "/access"), read), 403); // 对不存在且未授权的空间同样返回禁止访问
        assertThat(missing).isEqualTo(other); // 完整错误响应不应泄露目标空间是否存在
        call(withKey(get("/v1/personas"), read), 403); // 外部Key不能进入人设管理接口
        String write = createKey(adminToken(), "write").path("key").asText(); // 使用另一个Key独立检查写权限
        assertThat(call(withKey(post("/v1/spaces/personal/access"), write), 200).path("data").path("space").asText()).isEqualTo("personal"); // 写权限允许绑定空间写操作
        assertThat(call(withKey(get("/v1/spaces/personal/access"), write), 200).path("data").path("space").asText()).isEqualTo("personal"); // 写权限同时包含读能力
        call(withKey(post("/v1/spaces/other/access"), write), 403); // 写权限也不能跨越空间绑定
        call(get("/v1/spaces/personal/access"), 401); // 空间访问没有凭证时拒绝
        call(withKey(get("/v1/spaces/personal/access"), "invalid-api-key"), 401); // 不存在的Key被识别为认证失败
    } // 结束空间与权限用例
    @Test // 验证模型发现同时支持JWT与APIKey且返回稳定能力结构
    void modelDiscoveryReturnsTwoCapabilityDescriptions() throws Exception { // 分别通过两种认证方式读取同一模型目录
        JsonNode byJwt = call(authorized(get("/v1/models"), adminToken()), 200).path("data"); // 管理端使用JWT查询模型目录
        String raw = createKey(adminToken(), "read").path("key").asText(); // 为外部调用准备独立只读Key
        JsonNode byKey = call(withKey(get("/v1/models"), raw), 200).path("data"); // 外部调用使用Key查询模型目录
        assertThat(byJwt).isEqualTo(byKey); // 认证方式不应改变模型能力描述
        assertThat(byKey.isArray()).isTrue(); // 模型集合直接放在data数组中
        assertThat(byKey.size()).isEqualTo(2); // 第三周模型目录固定提供两项
        for (JsonNode model : byKey) { // 检查每项都包含调用方需要的能力字段
            assertThat(model.path("id").asText()).isNotBlank(); // 模型标识必须非空
            assertThat(model.path("capability").path("stream").isBoolean()).isTrue(); // 流式能力使用布尔类型
            assertThat(model.path("capability").path("tools").isBoolean()).isTrue(); // 工具调用能力使用布尔类型
            assertThat(model.path("capability").path("context").isIntegralNumber()).isTrue(); // 上下文容量使用整数类型
            assertThat(model.path("capability").path("context").asLong()).isPositive(); // 上下文容量必须为正数
        } // 结束模型能力逐项检查
        call(get("/v1/models"), 401); // 模型目录要求有效身份
    } // 结束模型发现用例
    @Test // 验证令牌桶耗尽、重试提示、不同Key隔离及短时间恢复
    void apiKeyRateLimitReturnsRetryAfterAndRecovers() throws Exception { // 不使用超过一分钟的等待或共享测试Key
        String raw = createKey(adminToken(), "read").path("key").asText(); // 新Key初始拥有十个令牌
        int limited = 0; // 统计突发请求中被限制的次数
        for (int attempt = 0; attempt < 20; attempt++) { // 连续发送二十次绑定空间读取请求
            MvcResult result = mvc.perform(withKey(get("/v1/spaces/personal/access"), raw)).andReturn(); // 保留原始响应以检查限流头
            int status = result.getResponse().getStatus(); // 读取本次请求的实际状态
            assertThat(status).isIn(200, 429); // 合法Key突发请求只允许成功或明确限流
            if (status == 429) { // 对每个被限制的响应检查重试约定
                limited++; // 记录已经触发限流
                String retryAfter = result.getResponse().getHeader("Retry-After"); // 读取标准重试等待头
                assertThat(retryAfter).isNotBlank(); // 限流响应必须告知客户端重试时间
                assertThat(Long.parseLong(retryAfter)).isPositive(); // 重试等待按正整数秒给出
                assertThat(json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("code").asInt()).isNotZero(); // 限流仍需返回统一业务错误码
            } // 结束本次限流响应检查
        } // 结束突发访问
        assertThat(limited).isPositive(); // 二十次突发请求必须至少一次触发限流
        String independent = createKey(adminToken(), "read").path("key").asText(); // 生成另一个拥有独立余额的Key
        call(withKey(get("/v1/spaces/personal/access"), independent), 200); // 单个Key耗尽不能影响其他Key
        Thread.sleep(300); // 每秒补充五个令牌时等待三百毫秒足以恢复一次请求
        call(withKey(get("/v1/spaces/personal/access"), raw), 200); // 同一个Key在短冷却后恢复访问
    } // 结束限流与恢复用例
    @Test // 验证两类审计只接受JWT而且时间参数按Instant解析
    void auditEndpointsRequireJwtAndValidTimeFilters() throws Exception { // 不允许外部Key读取用户管理审计
        String raw = createKey(adminToken(), "read").path("key").asText(); // 创建只用于认证边界的独立Key
        for (String path : new String[]{"/v1/audit/query-logs", "/v1/audit/ingest-logs"}) { // 两个审计端点遵守相同契约
            call(get(path), 401); // 匿名访问审计被拒绝
            call(withKey(get(path), raw), 403); // 有效APIKey也不能查询管理审计
            call(authorized(get(path), adminToken()).param("from", "not-an-instant"), 400); // 非法起始时间不能触发服务器异常
            call(authorized(get(path), adminToken()).param("to", "not-an-instant"), 400); // 非法截止时间同样作为参数错误
        } // 结束审计端点认证与参数检查
    } // 结束审计访问边界用例
    @Test // 验证异步查询日志落库、双向时间过滤和用户隔离
    void queryAuditFiltersTimeAndIsolatesUsers() throws Exception { // 固定审计时间以免依赖墙上时钟等待
        assertAuditFiltersAndOwnership(false); // 通过查询日志服务和对应端点执行全部断言
    } // 结束查询日志用例
    @Test // 验证异步写入日志同样支持时间过滤和用户隔离
    void ingestAuditFiltersTimeAndIsolatesUsers() throws Exception { // 与查询日志使用不同用户和不同表
        assertAuditFiltersAndOwnership(true); // 通过写入日志服务和对应端点执行全部断言
    } // 结束写入日志用例
    private void assertAuditFiltersAndOwnership(boolean ingest) throws Exception { // 共用两类审计必须相同的过滤与隔离契约
        long owner = newUser(ingest ? "ingest-owner" : "query-owner"); // 每类日志拥有独立的新用户
        long outsider = newUser(ingest ? "ingest-other" : "query-other"); // 为同一时间窗口创建外部用户
        String table = ingest ? "ingest_log" : "query_log"; // 表名仅由测试内部常量决定
        String endpoint = ingest ? "/v1/audit/ingest-logs" : "/v1/audit/query-logs"; // 选择对应的管理查询端点
        String marker = "week-three-" + UUID.randomUUID(); // 用唯一操作名识别当前事件集合
        String[] operations = {marker + "-before", marker + "-inside", marker + "-after", marker + "-outsider"}; // 构造窗口前、窗口内、窗口后及其他用户事件
        String[] times = {"2026-01-01T00:00:00Z", "2026-01-02T12:00:00Z", "2026-01-04T00:00:00Z", "2026-01-02T12:00:00Z"}; // 使用确定时间避免任何长等待
        for (int index = 0; index < operations.length; index++) { // 经真实异步服务写入四个独立事件
            long userId = index == 3 ? outsider : owner; // 只有最后一条属于另一个用户
            if (ingest) { // 分派写入审计入口
                audit.recordIngest(userId, null, "personal", operations[index], 201, 12L, 3).join(); // 等待真实异步提交完成后继续断言
            } else { // 分派查询审计入口
                audit.recordQuery(userId, null, "personal", operations[index], 200, 12L, 3).join(); // 不用睡眠等待异步写入
            } // 结束审计服务分派
            assertThat(jdbc.update("UPDATE " + table + " SET created_at=?,updated_at=? WHERE user_id=? AND operation=?", times[index], times[index], userId, operations[index])).isEqualTo(1); // 只固定本条已落库事件的时间
        } // 结束确定审计样本准备
        String ownerToken = jwt.createToken(owner); // 签发当前所有者的真实令牌
        String from = Instant.parse("2026-01-02T00:00:00Z").toString(); // 起点过滤应排除窗口前事件
        String to = Instant.parse("2026-01-03T00:00:00Z").toString(); // 终点过滤应排除窗口后事件
        JsonNode filtered = call(authorized(get(endpoint), ownerToken).param("from", from).param("to", to), 200).path("data"); // 查询当前用户在窗口内的日志
        assertThat(operations(filtered)).containsExactly(operations[1]); // 同时排除前后事件和同窗口其他用户事件
        JsonNode entry = filtered.get(0); // 读取唯一匹配事件的业务字段
        assertThat(entry.path("space").asText()).isEqualTo("personal"); // 日志保留空间归属
        assertThat(entry.path("status").asInt()).isEqualTo(ingest ? 201 : 200); // 日志保留真实结果状态
        assertThat(entry.path("duration_ms").asLong()).isEqualTo(12L); // 日志保留主链路耗时
        assertThat(entry.path("hit_count").asInt()).isEqualTo(3); // 日志保留命中或处理数量
        assertThat(operations(call(authorized(get(endpoint), ownerToken).param("from", from), 200).path("data"))).containsExactlyInAnyOrder(operations[1], operations[2]); // 单独提供from也应生效
        assertThat(operations(call(authorized(get(endpoint), ownerToken).param("to", to), 200).path("data"))).containsExactlyInAnyOrder(operations[0], operations[1]); // 单独提供to也应生效
        assertThat(operations(call(authorized(get(endpoint), ownerToken), 200).path("data"))).containsExactlyInAnyOrder(operations[0], operations[1], operations[2]); // 不传时间参数只返回本用户全部样本
        assertThat(operations(call(authorized(get(endpoint), jwt.createToken(outsider)).param("from", from).param("to", to), 200).path("data"))).containsExactly(operations[3]); // 其他用户只能看到自己的同窗口样本
    } // 结束审计过滤与隔离辅助断言
    private List<String> operations(JsonNode data) { // 将审计数组转换为可读的操作名断言对象
        assertThat(data.isArray()).isTrue(); // 所有审计查询的data必须为数组
        List<String> values = new ArrayList<>(); // 保存当前响应中的操作名
        data.forEach(entry -> values.add(entry.path("operation").asText())); // 按响应顺序读取操作字段
        return values; // 返回用于集合比较的列表
    } // 结束审计操作名提取
    private long newUser(String label) { // 每个隔离用例创建数据库中真实存在的账号
        String username = label + "-" + UUID.randomUUID(); // 用户名独立避免测试执行顺序耦合
        users.insert(username, passwords.hash("testpassword")); // 与真实账号一致只存密码哈希
        return users.findByUsername(username).orElseThrow().id(); // 返回用于JWT和审计归属的稳定编号
    } // 结束隔离用户创建
    private String adminToken() { // 无需重复密码登录即可准备有效管理员请求
        return jwt.createToken(users.findByUsername("admin").orElseThrow().id()); // 令牌必须对应真实预置用户
    } // 结束管理员令牌辅助方法
    private JsonNode createKey(String token, String scope) throws Exception { // 统一按给定空间契约创建独立凭证
        return call(authorized(post("/v1/api-keys"), token).content(json.writeValueAsString(Map.of("scope", scope, "space", "personal"))), 201).path("data"); // 校验创建状态后返回业务对象
    } // 结束Key创建辅助方法
    private MockHttpServletRequestBuilder authorized(MockHttpServletRequestBuilder request, String token) { // 使用管理端JWT认证请求
        return request.header("Authorization", "Bearer " + token).contentType("application/json"); // 保持方法与路径并补充标准头
    } // 结束JWT请求辅助方法
    private MockHttpServletRequestBuilder withKey(MockHttpServletRequestBuilder request, String key) { // 使用外部APIKey认证请求
        return request.header("X-API-Key", key).contentType("application/json"); // 不隐式附带JWT以准确验证权限边界
    } // 结束APIKey请求辅助方法
    private JsonNode call(MockHttpServletRequestBuilder request, int expectedStatus) throws Exception { // 统一检查HTTP状态及业务响应外壳
        MvcResult result = mvc.perform(request).andExpect(status().is(expectedStatus)).andExpect(jsonPath("$.code").exists()).andExpect(jsonPath("$.message").exists()).andReturn(); // 每条业务响应都应具有统一外壳
        JsonNode response = json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)); // 使用UTF8正确解析中文字段
        assertThat(response.has("data")).isTrue(); // 即使失败也应保留data字段
        assertThat(response.path("code").asInt() == 0).isEqualTo(expectedStatus < 400); // 成功与失败业务码应匹配HTTP结果
        return response; // 返回完整响应供具体业务字段断言
    } // 结束统一调用辅助方法
} // 结束第三周集成测试
