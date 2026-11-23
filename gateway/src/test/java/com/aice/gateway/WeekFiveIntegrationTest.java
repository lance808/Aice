package com.aice.gateway; // 使用网关根包加载真实Spring应用与认证链路

import com.aice.gateway.audit.AuditService; // 等待真实串行审计队列以确定落库结果
import com.aice.gateway.auth.JwtUtil; // 为真实数据库用户签发测试JWT
import com.aice.gateway.auth.PasswordService; // 通过真实密码算法创建隔离用户
import com.aice.gateway.db.UserMapper; // 在真实SQLite中准备独立测试账号
import com.aice.gateway.common.HttpException; // 检查客户端对配置与网络失败的明确状态
import com.aice.gateway.retrieve.CapabilityClient; // 直接补充固定路径和未配置凭证契约检查
import com.fasterxml.jackson.databind.JsonNode; // 对比完整上游JSON与网关业务数据
import com.fasterxml.jackson.databind.ObjectMapper; // 使用应用实际JSON序列化与解析配置
import com.sun.net.httpserver.HttpExchange; // 读取假Python请求并写入受控HTTP响应
import com.sun.net.httpserver.HttpServer; // 使用JDK随机端口HTTP服务验证真实网络代理
import java.io.IOException; // 明确处理测试服务器与目录准备失败
import java.net.InetSocketAddress; // 将假Python仅绑定本机随机端口
import java.nio.charset.StandardCharsets; // 正确编码中文问题与引用文本
import java.nio.file.Files; // 在构建目录准备独立的真实空间目录
import java.nio.file.Path; // 将SQLite和vault限制在测试构建目录
import java.util.ArrayList; // 组合包含空值的非法请求样本
import java.util.LinkedHashMap; // 构造允许显式空值的请求参数
import java.util.List; // 检查上游chunks和真实审计记录集合
import java.util.Map; // 构建请求对象与假Python公共响应
import java.util.UUID; // 隔离每次运行的数据库、空间树与用户
import java.util.concurrent.ConcurrentLinkedQueue; // 安全捕获网络线程收到的请求
import java.util.concurrent.ExecutorService; // 管理假Python线程并在测试完成后关闭
import java.util.concurrent.Executors; // 支持慢响应时并发处理后续请求
import java.util.concurrent.atomic.AtomicInteger; // 精确计数到达假Python的请求
import org.junit.jupiter.api.AfterAll; // 完成所有用例后停止假Python服务
import org.junit.jupiter.api.BeforeEach; // 为每个用例准备独立身份与捕获状态
import org.junit.jupiter.api.Test; // 声明代理契约集成用例
import org.junit.jupiter.api.parallel.Execution; // 避免共享假服务捕获状态被并行用例覆盖
import org.junit.jupiter.api.parallel.ExecutionMode; // 显式选择同线程用例执行顺序
import org.springframework.beans.factory.annotation.Autowired; // 注入真实应用组件而非模拟业务服务
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc; // 启用完整MockMvc拦截器与异常处理
import org.springframework.boot.test.context.SpringBootTest; // 使用真实SpringBoot和SQLite上下文
import org.springframework.jdbc.core.JdbcTemplate; // 对真实审计表执行精确断言
import org.springframework.test.context.DynamicPropertyRegistry; // 注册随机端口、凭证和临时目录
import org.springframework.test.context.DynamicPropertySource; // 在应用启动前准备隔离测试环境
import org.springframework.test.web.servlet.MockMvc; // 运行真实控制器、鉴权与统一外壳
import org.springframework.test.web.servlet.MvcResult; // 获取状态检查后的JSON响应
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder; // 组合JWT或APIKey认证请求
import static org.assertj.core.api.Assertions.assertThat; // 引入对象、集合和JSON字段断言
import static org.assertj.core.api.Assertions.assertThatThrownBy; // 检查客户端调用抛出的明确异常
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post; // 构造对外HTTP提交请求
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath; // 检查统一外壳稳定字段
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status; // 检查最终HTTP映射状态

@SpringBootTest(properties = {"aice.jwt.secret=week-five-test-secret-more-than-32-bytes-long", "aice.bootstrap.username=admin", "aice.bootstrap.password=testpassword", "aice.spaces.personal=个人", "aice.spaces.other=其他", "aice.api-key.rate-limit.capacity=100", "aice.api-key.rate-limit.refill-per-second=100"}) // 固定测试认证和空间配置并避免契约断言被限流干扰
@AutoConfigureMockMvc // 保留真实JWT、APIKey、空间授权和异常转换链路
@Execution(ExecutionMode.SAME_THREAD) // 同一假Python捕获队列只供当前用例使用
class WeekFiveIntegrationTest { // 只验证检索代理契约并不证明真实模型或检索算法
    private static final String RUN = UUID.randomUUID().toString(); // 为本轮测试分配唯一文件标识
    private static final Path DB = Path.of("target", "week-five-" + RUN + ".db").toAbsolutePath(); // 使用真实且独占的SQLite文件
    private static final Path VAULT = Path.of("target", "week-five-vault-" + RUN).toAbsolutePath(); // 不接触用户实际记忆树
    private static final String INTERNAL_TOKEN = "week-five-internal-test-token"; // 仅用于假Python认证头的测试凭证
    private static final ObjectMapper UPSTREAM_JSON = new ObjectMapper(); // 假Python独立编码响应以验证跨HTTP契约
    private static final AtomicInteger UPSTREAM_CALLS = new AtomicInteger(); // 统计实际到达内部端点的请求
    private static final ConcurrentLinkedQueue<Captured> CAPTURED = new ConcurrentLinkedQueue<>(); // 保留收到的认证头和JSON而不写日志
    private static final ExecutorService SERVER_THREADS = Executors.newVirtualThreadPerTaskExecutor(); // 慢请求不会阻塞其他独立测试请求
    private static HttpServer upstream; // 保存唯一随机端口假Python服务以便测试结束时释放
    private record Captured(String token, JsonNode body, String method, String path) {} // 捕获内部协议必要字段且不进入业务日志
    @Autowired MockMvc mvc; // 执行真实网关请求链路
    @Autowired ObjectMapper json; // 使用应用JSON契约解析外壳
    @Autowired JdbcTemplate jdbc; // 校验真实数据库中的审计字段
    @Autowired UserMapper users; // 为每个用例创建真实用户
    @Autowired JwtUtil jwt; // 签发对应当前真实用户的JWT
    @Autowired PasswordService passwords; // 避免向数据库插入明文密码
    @Autowired AuditService audit; // 对审计队列建立确定性完成屏障
    private long userId; // 当前用例拥有独立审计归属
    private String token; // 当前用例使用真实JWT管理密钥和调用检索

    @DynamicPropertySource // 在Spring组件读取配置前启动真实内部HTTP服务
    static void properties(DynamicPropertyRegistry registry) throws IOException { // 测试环境准备失败必须明确中止启动
        Files.createDirectories(DB.getParent()); // 确保真实SQLite文件父目录存在
        Files.createDirectories(VAULT.resolve("个人")); // 准备允许检索的真实空间目录
        Files.createDirectories(VAULT.resolve("其他")); // 准备存在但不属于当前Key的跨空间目录
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0); // 使用系统分配的空闲本机端口
        upstream.createContext("/retrieve", WeekFiveIntegrationTest::respond); // 假Python仅实现契约要求的固定检索路径
        upstream.setExecutor(SERVER_THREADS); // 每个请求拥有独立可关闭的执行线程
        upstream.start(); // 在网关容器创建前开始接收真实HTTP请求
        registry.add("aice.db.path", () -> DB.toString()); // 覆盖真实业务库为测试独占库
        registry.add("aice.vault.path", () -> VAULT.toString()); // 将空间检查限制在测试vault
        registry.add("aice.capability.base-url", () -> "http://127.0.0.1:" + upstream.getAddress().getPort()); // 注册随机内部服务地址
        registry.add("aice.capability.token", () -> INTERNAL_TOKEN); // 显式配置必须存在的内部认证头
        registry.add("aice.capability.timeout-seconds", () -> 1); // 一秒总超时用于确定性验证慢上游
    } // 动态配置结束

    @BeforeEach // 每个用例独立计数、捕获和审计归属
    void isolate() { // 不依赖测试执行顺序或上一次的Key状态
        UPSTREAM_CALLS.set(0); // 当前用例仅统计自己的上游调用
        CAPTURED.clear(); // 删除上一次已完成请求的捕获对象
        String username = "week-five-" + UUID.randomUUID(); // 避免不同用例用户名冲突
        users.insert(username, passwords.hash("testpassword")); // 使用真实哈希保存测试用户
        userId = users.findByUsername(username).orElseThrow().id(); // 取得真实持久化用户主键
        token = jwt.createToken(userId); // JWT必须对应数据库中存在的用户
    } // 独立用例准备结束

    @AfterAll // 释放随机端口和后台线程
    static void stopUpstream() { // 不留下影响统一构建退出的服务
        if (upstream != null) { // 容器准备失败时也允许清理
            upstream.stop(0); // 立即关闭假Python监听和未完成连接
        } // 服务存在性检查结束
        SERVER_THREADS.shutdownNow(); // 中断可能仍在等待的慢响应线程
    } // 假服务清理结束

    @Test // JWT请求验证默认值、蛇形JSON、内部凭证和完整结果透传
    void jwtRetrievalPreservesPythonPayloadAndAppliesDefaults() throws Exception { // 使用真实HTTP而非模拟CapabilityClient
        Map<String, Object> request = Map.of("query", "本周记忆来自哪里", "space", "personal"); // 省略可选参数以检验默认五条与融合模式
        JsonNode response = call(authorized(post("/v1/retrieve")).content(json.writeValueAsString(request)), 200); // 运行完整鉴权、代理和外壳链路
        assertThat(response.path("data")).isEqualTo(UPSTREAM_JSON.valueToTree(payload("rrf"))); // chunks引用字典和额外公共字段完整保持上游形状
        Captured captured = nextCapture(); // 读取唯一到达假Python的请求
        assertThat(captured.token()).isEqualTo(INTERNAL_TOKEN); // 必须传递服务间内部认证而非JWT或外部Key
        assertThat(captured.method()).isEqualTo("POST"); // 内部调用使用固定提交方法
        assertThat(captured.path()).isEqualTo("/retrieve"); // 外部版本路径不能透传为任意内部URL
        assertThat(captured.body()).isEqualTo(json.valueToTree(Map.of("query", request.get("query"), "space", "personal", "top_k", 5, "mode", "rrf"))); // 内部请求精确使用蛇形字段且没有额外凭证
        assertThat(captured.body().has("topK")).isFalse(); // Python不能收到外部驼峰条数字段
        assertThat(UPSTREAM_CALLS.get()).isEqualTo(1); // 单次检索只触发一次上游调用
        assertAudit(200, null, "personal", 1); // 真实审计只记录一次成功及一条命中
    } // JWT默认契约用例结束

    @Test // 每种枚举与条数边界都经真实上游接收验证
    void explicitModesAndNullableIntegerUseContractValues() throws Exception { // 包装整数避免缺省值被错误拆箱
        for (String mode : List.of("fts", "vector", "rrf")) { // 覆盖Python规定的三个合法模式
            int topK = "fts".equals(mode) ? 1 : 50; // 同时验证条数闭区间两端
            JsonNode response = call(authorized(post("/v1/retrieve")).content(json.writeValueAsString(Map.of("query", "明确模式", "space", "personal", "topK", topK, "mode", mode))), 200); // 传递明确外部参数
            Captured captured = nextCapture(); // 每个响应都有一个可检查的内部请求
            assertThat(captured.body().path("top_k").asInt()).isEqualTo(topK); // 不擅自修改合法条数
            assertThat(captured.body().path("mode").asText()).isEqualTo(mode); // 模式原值发送给Python
            assertThat(response.path("data")).isEqualTo(UPSTREAM_JSON.valueToTree(payload(mode))); // 模式响应与引用对象仍原样返回
        } // 合法模式逐项检查结束
        call(authorized(post("/v1/retrieve")).content("{\"query\":\"空包装值\",\"space\":\"personal\",\"topK\":null,\"mode\":null}"), 200); // 显式空值与缺省值采用一致默认契约
        Captured defaults = nextCapture(); // 取得空值请求对应的内部参数
        assertThat(defaults.body().path("top_k").asInt()).isEqualTo(5); // 空Integer不能导致拆箱异常或零条检索
        assertThat(defaults.body().path("mode").asText()).isEqualTo("rrf"); // 空模式使用融合默认值
        assertThat(auditRows()).hasSize(4); // 四次成功各自只产生一条检索审计
    } // 合法模式和包装值用例结束

    @Test // 真实创建的只读APIKey允许检索并禁止跨空间和管理路由
    void readOnlyKeyRetrievesButCannotCrossSpaceOrManage() throws Exception { // Key通过真实创建接口获得而不伪造身份上下文
        JsonNode key = createKey("read"); // 管理操作必须由当前JWT完成
        String raw = key.path("key").asText(); // 明文只在测试请求内使用且不写日志
        call(withKey(post("/v1/retrieve"), raw).content(json.writeValueAsString(Map.of("query", "只读检索", "space", "personal", "topK", 3, "mode", "fts"))), 200); // POST检索属于读操作而不是写入
        Captured captured = nextCapture(); // 获取Key请求真正发送给Python的内容
        assertThat(captured.token()).isEqualTo(INTERNAL_TOKEN).isNotEqualTo(raw); // 服务间认证不能泄露外部APIKey
        assertThat(captured.body()).isEqualTo(json.valueToTree(Map.of("query", "只读检索", "space", "personal", "top_k", 3, "mode", "fts"))); // APIKey请求正确转换JSON而不加入身份材料
        assertAudit(200, key.path("id").asLong(), "personal", 1); // 审计保存真实Key主键且只写一次
        int before = UPSTREAM_CALLS.get(); // 记录越权前的实际上游调用数
        call(withKey(post("/v1/retrieve"), raw).content("{\"query\":\"禁止跨空间\",\"space\":\"other\"}"), 403); // 正文中的另一个真实空间必须前置拒绝
        assertThat(UPSTREAM_CALLS.get()).isEqualTo(before); // 跨空间请求不能抵达Python
        List<Map<String, Object>> rows = auditRows(); // 等待真实异步审计并检查成功和失败
        assertThat(rows).hasSize(2); // 一次成功和一次业务拒绝各写一条检索审计
        assertThat(((Number) rows.get(1).get("status")).intValue()).isEqualTo(403); // 权限失败必须保留真实拒绝状态
        assertThat(rows.get(1).get("space")).isEqualTo("other"); // 审计保留被拒绝的逻辑目标空间
        call(withKey(post("/v1/api-keys"), raw).content("{\"scope\":\"write\",\"space\":\"personal\"}"), 403); // 只读Key不能创建新的管理凭证
        call(withKey(post("/v1/admin/unknown"), raw).content("{}"), 403); // 有效Key也不能提交未知管理路由
        assertThat(UPSTREAM_CALLS.get()).isEqualTo(before); // 所有管理拒绝均不增加上游调用
        assertThat(auditRows()).hasSize(2); // 拦截器拒绝不会额外执行控制器的retrieve审计
    } // 只读Key与跨空间边界用例结束

    @Test // 参数错误在调用Python之前返回统一四百且留下一次失败统计
    void invalidRetrievalInputsNeverReachPython() throws Exception { // 测试只校验外部输入契约
        List<Map<String, Object>> invalid = new ArrayList<>(); // 允许组合包含空query的样本
        Map<String, Object> missing = new LinkedHashMap<>(); // 普通不可变映射不能表示显式空值
        missing.put("space", "personal"); // 保持合法空间以便检验查询本身
        missing.put("query", null); // 明确测试必填查询空值
        invalid.add(missing); // 加入空值查询样本
        invalid.add(Map.of("query", "  ", "space", "personal")); // 纯空白查询不允许上游调用
        invalid.add(Map.of("query", "字".repeat(2001), "space", "personal")); // 两千零一字符超过长度限制
        invalid.add(Map.of("query", "条数下界", "space", "personal", "topK", 0)); // 零条检索不属于合法范围
        invalid.add(Map.of("query", "条数上界", "space", "personal", "topK", 51)); // 五十一条超过最大限制
        invalid.add(Map.of("query", "未知模式", "space", "personal", "mode", "unknown")); // 未知模式不可透传内部能力服务
        for (Map<String, Object> body : invalid) { // 每组参数独立走统一请求链路
            call(authorized(post("/v1/retrieve")).content(json.writeValueAsString(body)), 400); // 参数错误采用统一外壳
        } // 非法输入逐项检查结束
        assertThat(UPSTREAM_CALLS.get()).isZero(); // 所有非法参数都必须在网络调用之前被拒绝
        List<Map<String, Object>> rows = auditRows(); // 等待并获取真实参数失败审计
        assertThat(rows).hasSize(invalid.size()); // 每次业务参数失败恰好提交一次审计
        assertThat(rows).allSatisfy(row -> assertThat(((Number) row.get("status")).intValue()).isEqualTo(400)); // 每条审计都保留参数错误状态
    } // 参数验证用例结束

    @Test // 上游服务失败必须保留统一外壳并映射为网关状态
    void upstreamErrorsAndInvalidPayloadsAreMappedWithoutSwallowing() throws Exception { // 不把Python失败伪装成成功空结果
        for (String failure : List.of("status-400", "status-403", "status-500", "invalid-json", "non-object", "too-large")) { // 覆盖内部输入错误、权限错误、服务器失败与协议失败
            JsonNode response = retrieve(failure, 502); // 上游四百与五百错误归为代理失败
            assertThat(response.path("code").asInt()).isEqualTo(50201); // 使用稳定的代理业务码
            assertThat(response.path("data").isNull()).isTrue(); // 失败不携带假成功数据
            assertThat(response.toString()).doesNotContain("private-upstream-detail", INTERNAL_TOKEN); // 上游正文与认证材料都不能泄露
        } // 代理失败逐项检查结束
        JsonNode unavailable = retrieve("status-503", 503); // 上游暂不可用保留五百零三语义
        assertThat(unavailable.path("code").asInt()).isEqualTo(50302); // 区分上游暂不可用与本地未配置
        List<Map<String, Object>> rows = auditRows(); // 获取真实失败审计统计
        assertThat(rows).hasSize(7); // 每次失败只写一条retrieve日志
        assertThat(rows).allSatisfy(row -> assertThat(((Number) row.get("hit_count")).intValue()).isZero()); // 失败命中数始终为零
        assertThat(((Number) rows.get(6).get("status")).intValue()).isEqualTo(503); // 上游不可用也不能误记为成功
    } // 上游失败映射用例结束

    @Test // 上游等待一千五百毫秒而网关只允许一秒
    void delayedUpstreamReturnsGatewayTimeoutAndOneFailureAudit() throws Exception { // 用真实HTTP延迟证明超时配置生效
        JsonNode response = retrieve("slow-headers", 504); // 假服务在发送响应头之前等待一千五百毫秒
        assertThat(response.path("code").asInt()).isEqualTo(50401); // 返回明确的超时业务码
        assertThat(UPSTREAM_CALLS.get()).isEqualTo(1); // 超时不能触发隐藏重试
        assertAudit(504, null, "personal", 0); // 一次超时只写一条失败审计
    } // 响应头超时用例结束

    @Test // 接收响应头之后的缓慢正文也不能无限阻塞
    void delayedBodyAlsoUsesOverallTimeout() throws Exception { // 验证流式正文读取没有绕过请求总超时
        retrieve("slow-body", 504); // 假服务立即发送响应头再等待一千五百毫秒写正文
        assertAudit(504, null, "personal", 0); // 正文超时同样只记录一次明确失败
    } // 正文截止时间用例结束

    @Test // 未配置内部认证与非法地址必须明确不可用且不可请求任意URL
    void clientFailsClosedForMissingConfigurationAndUntrustedPaths() { // 直接补充应用环境无法动态切换的配置边界
        String address = "http://127.0.0.1:" + upstream.getAddress().getPort(); // 指向同一个真实假Python端口
        CapabilityClient noToken = new CapabilityClient(json, address, "", 1); // 空服务间凭证必须禁止调用
        assertThatThrownBy(() -> noToken.retrieve("检查配置", "personal", 5, "rrf")).isInstanceOfSatisfying(HttpException.class, error -> assertThat(error.getStatus()).isEqualTo(503)); // 未配置使用明确五百零三
        CapabilityClient badScheme = new CapabilityClient(json, "file:///tmp/internal", INTERNAL_TOKEN, 1); // 非HTTP协议不能作为内部服务地址
        assertThatThrownBy(() -> badScheme.retrieve("检查协议", "personal", 5, "rrf")).isInstanceOfSatisfying(HttpException.class, error -> assertThat(error.getStatus()).isEqualTo(503)); // 错误协议失败关闭
        CapabilityClient configured = new CapabilityClient(json, address, INTERNAL_TOKEN, 1); // 准备有效配置以隔离路径白名单验证
        for (String path : List.of("https://example.invalid/retrieve", "//example.invalid/retrieve", "/retrieve?space=other", "/../retrieve", "/chat")) { // 任意URL、查询、路径穿越和未授权端点都不能传入通用方法
            assertThatThrownBy(() -> configured.post(path, Map.of())).isInstanceOf(IllegalArgumentException.class); // 仅接受四个精确内部路径
        } // 不可信内部路径逐项检查结束
        assertThat(UPSTREAM_CALLS.get()).isZero(); // 所有配置和路径错误必须在网络层之前拒绝
    } // 内部配置与路径限制用例结束

    private JsonNode retrieve(String query, int expectedStatus) throws Exception { // 统一构造用于故障场景的合法外部请求
        return call(authorized(post("/v1/retrieve")).content(json.writeValueAsString(Map.of("query", query, "space", "personal"))), expectedStatus); // 所有上游故障场景都先通过真实鉴权与参数校验
    } // 故障调用辅助方法结束

    private JsonNode createKey(String scope) throws Exception { // 必须通过真实管理接口创建可认证APIKey
        return call(authorized(post("/v1/api-keys")).content(json.writeValueAsString(Map.of("scope", scope, "space", "personal"))), 201).path("data"); // 返回一次性创建响应中的编号和明文
    } // 真实Key创建辅助方法结束

    private MockHttpServletRequestBuilder authorized(MockHttpServletRequestBuilder request) { // 为当前真实用户附加JWT
        return request.header("Authorization", "Bearer " + token).contentType("application/json"); // 不混入APIKey认证头
    } // JWT请求构造结束

    private MockHttpServletRequestBuilder withKey(MockHttpServletRequestBuilder request, String raw) { // 为外部调用只添加APIKey认证
        return request.header("X-API-Key", raw).contentType("application/json"); // 不通过同时附带JWT掩盖Key权限错误
    } // APIKey请求构造结束

    private JsonNode call(MockHttpServletRequestBuilder request, int expectedStatus) throws Exception { // 每个业务响应都检查统一状态和外壳
        MvcResult result = mvc.perform(request).andExpect(status().is(expectedStatus)).andExpect(jsonPath("$.code").exists()).andExpect(jsonPath("$.message").exists()).andReturn(); // 真实异常处理器决定HTTP状态
        JsonNode response = json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)); // 正确解析中文JSON响应
        assertThat(response.has("data")).isTrue(); // 失败也必须保留统一data字段
        assertThat(response.path("code").asInt() == 0).isEqualTo(expectedStatus < 400); // 业务成功标记与HTTP结果一致
        return response; // 供具体契约断言继续检查业务字段
    } // 统一请求辅助方法结束

    private Captured nextCapture() { // 检查每次成功代理都有对应真实HTTP请求
        Captured captured = CAPTURED.poll(); // 从线程安全队列取出下一个请求
        assertThat(captured).isNotNull(); // 捕获缺失说明实际代理链路没有执行
        return captured; // 返回内部头与JSON给用例检查
    } // 请求捕获读取结束

    private List<Map<String, Object>> auditRows() { // 用真实串行审计队列屏障替代不可靠睡眠
        audit.recordQuery(userId, null, "personal", "test-barrier", 200, 0, 0).join(); // 屏障完成意味着此前所有retrieve审计已落库
        return jdbc.queryForList("SELECT key_id,space,status,duration_ms,hit_count FROM query_log WHERE user_id=? AND operation='retrieve' ORDER BY id", userId); // 排除测试屏障和拦截器独立拒绝事件
    } // 确定性审计读取结束

    private void assertAudit(int status, Long keyId, String space, int hits) { // 检查单次调用的全部统计契约
        List<Map<String, Object>> rows = auditRows(); // 等待真实异步落库
        assertThat(rows).hasSize(1); // 单次成功或失败只能出现一条业务审计
        Map<String, Object> row = rows.get(0); // 获取唯一查询统计
        assertThat(((Number) row.get("status")).intValue()).isEqualTo(status); // 保留最终HTTP结果
        assertThat(row.get("key_id") == null ? null : ((Number) row.get("key_id")).longValue()).isEqualTo(keyId); // JWT为空且Key身份对应真实编号
        assertThat(row.get("space")).isEqualTo(space); // 记录逻辑空间而非任意物理目录
        assertThat(((Number) row.get("hit_count")).intValue()).isEqualTo(hits); // 命中数来自上游chunks数量
        assertThat(((Number) row.get("duration_ms")).longValue()).isGreaterThanOrEqualTo(0); // 使用非负毫秒统计而不记录问题正文
    } // 单次审计断言结束

    private static Map<String, Object> payload(String mode) { // 构造Python公共引用形状以验证透明代理
        Map<String, Object> source = Map.of("path", "个人/周记.md", "heading", "本周记忆", "start_line", 3, "end_line", 5); // 在元数据中放入来源字典验证任意嵌套引用不会被网关改写
        Map<String, Object> chunk = Map.of("chunk_id", "chunk-week-five", "doc_id", "doc-week-five", "space", "personal", "text", "用于验证代理契约的测试片段", "heading_path", List.of("周记", "本周记忆"), "line_start", 3, "line_end", 5, "hash", "test-content-hash", "score", 0.875, "metadata", Map.of("source", source)); // 精确使用Python公共片段字段并保留来源元数据字典
        return Map.of("chunks", List.of(chunk), "mode", mode); // 上游无网关外壳且chunks直接使用公共字段
    } // 假Python公共响应构造结束

    private static void respond(HttpExchange exchange) throws IOException { // 真实HTTP假Python实现受控响应与延迟
        try (exchange) { // 所有分支都释放请求与响应连接
            JsonNode body = UPSTREAM_JSON.readTree(exchange.getRequestBody().readAllBytes()); // 请求体只来自有界的测试输入
            UPSTREAM_CALLS.incrementAndGet(); // 每次收到实际HTTP请求只累计一次
            CAPTURED.add(new Captured(exchange.getRequestHeaders().getFirst("X-Internal-Token"), body, exchange.getRequestMethod(), exchange.getRequestURI().getPath())); // 捕获认证与协议字段供测试线程断言
            String query = body.path("query").asText(); // 使用固定测试标记选择上游故障
            int status = query.startsWith("status-") ? Integer.parseInt(query.substring(7)) : 200; // 明确生成上游四百、五百和五百零三场景
            byte[] response = UPSTREAM_JSON.writeValueAsBytes(status == 200 ? payload(body.path("mode").asText()) : Map.of("detail", "private-upstream-detail")); // 标准响应保持Python公共对象形状
            if ("invalid-json".equals(query)) { // 生成无法解析的上游JSON
                response = "{invalid-json".getBytes(StandardCharsets.UTF_8); // 不能由网关吞掉并转为空结果
            } else if ("non-object".equals(query)) { // 数组不是内部对象响应契约
                response = "[]".getBytes(StandardCharsets.UTF_8); // 根类型错误也必须映射代理失败
            } else if ("too-large".equals(query)) { // 生成超过二MiB限制的合法JSON响应
                response = UPSTREAM_JSON.writeValueAsBytes(Map.of("chunks", List.of(), "mode", "rrf", "padding", "x".repeat(2 * 1024 * 1024))); // 防止完整预读取造成无限内存增长
            } // 上游协议故障选择结束
            if ("slow-headers".equals(query)) { // 在发送响应头之前模拟慢服务
                delay(); // 一千五百毫秒超过动态配置的一秒超时
            } // 响应头延迟结束
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8"); // 假Python显式使用JSON响应
            exchange.sendResponseHeaders(status, response.length); // 发送确定状态和正文长度
            if ("slow-body".equals(query)) { // 响应头已到达但正文仍然阻塞
                delay(); // 验证BodyHandlers流读取也有整体截止时间
            } // 正文延迟结束
            exchange.getResponseBody().write(response); // 写入指定公共响应或故障正文
        } // HTTP连接清理结束
    } // 假Python检索处理结束

    private static void delay() throws IOException { // 只为超时契约模拟短暂受控延迟
        try { // 延迟不能超过测试明确需要的一千五百毫秒
            Thread.sleep(1500); // 比一秒请求截止时间多五百毫秒
        } catch (InterruptedException error) { // 测试清理中断时立即结束慢服务任务
            Thread.currentThread().interrupt(); // 保持工作线程中断信号
            throw new IOException("测试假服务已停止"); // 不把取消当作成功发送
        } // 延迟中断处理结束
    } // 超时延迟辅助方法结束
} // 第五周检索代理集成测试结束
