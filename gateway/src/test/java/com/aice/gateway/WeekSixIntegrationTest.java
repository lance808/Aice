package com.aice.gateway; // 使用真实应用上下文验证第六周聊天链路

import com.aice.gateway.audit.AuditService; // 用串行队列屏障确定审计已经落库
import com.aice.gateway.auth.JwtUtil; // 为真实持久化用户签发JWT
import com.aice.gateway.auth.PasswordService; // 通过现有算法保存测试用户密码
import com.aice.gateway.chat.ConversationService; // 直接验证完整回合租约与确定性压缩
import com.aice.gateway.common.HttpException; // 断言租约竞争与归属失败状态
import com.aice.gateway.db.UserMapper; // 使用真实数据库用户而不伪造请求属性
import com.aice.gateway.model.ModelCatalog; // 测试模型编号跟随真实目录
import com.fasterxml.jackson.databind.JsonNode; // 对比完整上游事件与请求字段
import com.fasterxml.jackson.databind.ObjectMapper; // 沿用网关JSON配置
import com.sun.net.httpserver.HttpExchange; // 假Python通过真实HTTP接收并捕获请求
import com.sun.net.httpserver.HttpServer; // 随机端口运行可关闭的JDK测试服务器
import java.io.IOException; // 显式处理网络和目录准备错误
import java.net.InetSocketAddress; // 仅将假服务绑定到本机随机端口
import java.nio.charset.StandardCharsets; // 让中文事件与响应按UTF8往返
import java.nio.file.Files; // 准备独立测试空间目录
import java.nio.file.Path; // 将所有数据库和目录限制在构建输出位置
import java.util.ArrayList; // 收集按顺序解析的SSE事件
import java.util.LinkedHashMap; // 创建可添加会话和人设字段的请求
import java.util.List; // 表达捕获历史与完整引用映射
import java.util.Map; // 构建受控假Python JSON事件
import java.util.UUID; // 隔离每次测试运行与用户
import java.util.concurrent.ConcurrentLinkedQueue; // 跨网络线程安全保存内部请求
import java.util.concurrent.CountDownLatch; // 验证token在done之前真实到达而不依赖睡眠
import java.util.concurrent.ExecutorService; // 管理假Python虚拟线程池
import java.util.concurrent.Executors; // 允许多个真实网络连接并行服务
import java.util.concurrent.TimeUnit; // 为测试等待设置确定截止时间
import org.junit.jupiter.api.AfterAll; // 测试结束释放假Python端口
import org.junit.jupiter.api.BeforeEach; // 独立准备真实用户与请求捕获
import org.junit.jupiter.api.Test; // 声明范围内集成测试
import org.junit.jupiter.api.parallel.Execution; // 避免共享假服务控制状态被并行用例覆盖
import org.junit.jupiter.api.parallel.ExecutionMode; // 明确使用同线程测试顺序
import org.springframework.beans.factory.annotation.Autowired; // 注入真实应用组件
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc; // 保留完整认证和异常处理链路
import org.springframework.boot.test.context.SpringBootTest; // 加载真实SQLite与Spring应用
import org.springframework.jdbc.core.JdbcTemplate; // 精确检查真实历史与审计结果
import org.springframework.test.context.DynamicPropertyRegistry; // 注册独立数据库与随机内部服务地址
import org.springframework.test.context.DynamicPropertySource; // 在应用初始化之前准备测试环境
import org.springframework.test.web.servlet.MockMvc; // 通过真实控制器执行同步与异步请求
import org.springframework.test.web.servlet.MvcResult; // 等待SSE异步完成并读取响应
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder; // 组合JWT或Key请求
import static org.assertj.core.api.Assertions.assertThat; // 对HTTP载荷和数据库状态执行断言
import static org.awaitility.Awaitility.await; // 有界等待实际下游事件而不使用忙轮询
import static org.assertj.core.api.Assertions.assertThatThrownBy; // 检查会话租约与资源拒绝异常
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch; // 通过真实MVC异步分派结束事件流
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get; // 请求JWT管理路由
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post; // 提交外部聊天请求
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request; // 检查SSE确实以异步方式启动
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status; // 检查前置JSON和流HTTP状态

@SpringBootTest(properties = {"aice.jwt.secret=week-six-test-secret-more-than-32-bytes-long", "aice.bootstrap.username=admin", "aice.bootstrap.password=testpassword", "aice.spaces.personal=个人", "aice.spaces.other=其他", "aice.api-key.rate-limit.capacity=100", "aice.api-key.rate-limit.refill-per-second=100", "aice.chat.timeout-seconds=3"}) // 使用真实认证与较短但足够稳定的总截止时间
@AutoConfigureMockMvc // 所有HTTP断言均经过真实认证拦截器
@Execution(ExecutionMode.SAME_THREAD) // 控制型假Python状态不在用例间并发共享
class WeekSixIntegrationTest { // 证明网关流代理与会话行为而不声明调用真实生成模型
    private static final String RUN = UUID.randomUUID().toString(); // 为当前运行分配唯一存储目录
    private static final Path DB = Path.of("target", "week-six-" + RUN + ".db").toAbsolutePath(); // 真实SQLite使用独立文件
    private static final Path VAULT = Path.of("target", "week-six-vault-" + RUN).toAbsolutePath(); // 不访问用户实际记忆树
    private static final String INTERNAL_TOKEN = "week-six-internal-token"; // 仅用于假Python内部头检查
    private static final ObjectMapper PYTHON_JSON = new ObjectMapper(); // 假Python独立编码JSON以验证跨HTTP兼容
    private static final ConcurrentLinkedQueue<Captured> CAPTURED = new ConcurrentLinkedQueue<>(); // 保存真实内部认证头与请求
    private static final ExecutorService SERVER_THREADS = Executors.newVirtualThreadPerTaskExecutor(); // 阻塞用例不占用平台线程
    private static volatile CountDownLatch tokenSent = new CountDownLatch(1); // 通知测试假Python已经输出真实token
    private static volatile CountDownLatch allowDone = new CountDownLatch(1); // 控制done晚于token到达客户端
    private static HttpServer upstream; // 所有用例共享的随机端口服务
    private record Captured(String token, String method, String path, JsonNode body) {} // 只捕获验证所需字段且不输出凭证日志
    private record Event(String name, JsonNode data) {} // 独立SSE解析结果用于逐事件等值断言
    private record ChatResult(String id, List<Event> events) {} // 同时返回元事件编号与上游事件集合
    @Autowired MockMvc mvc; // 使用真实SpringMVC接口
    @Autowired ObjectMapper json; // 编解码网关公开JSON
    @Autowired JdbcTemplate jdbc; // 读取真实消息与审计表
    @Autowired UserMapper users; // 创建真实测试用户
    @Autowired PasswordService passwords; // 保留真实密码哈希约定
    @Autowired JwtUtil jwt; // 签发真实用户JWT
    @Autowired ModelCatalog models; // 按真实配置选择存在的模型
    @Autowired AuditService audit; // 等待审计队列完成而不轮询睡眠
    @Autowired ConversationService conversations; // 验证CAS租约和压缩边界
    private long userId; // 本用例的唯一归属用户
    private String token; // 当前用户真实JWT
    private String model; // 取自当前模型目录的合法编号

    @DynamicPropertySource // 必须在Spring初始化数据库与代理之前设置
    static void properties(DynamicPropertyRegistry registry) throws IOException { // 任何环境准备失败明确让测试失败
        Files.createDirectories(DB.getParent()); // 创建独立测试数据库父目录
        Files.createDirectories(VAULT.resolve("个人")); // 建立实际允许读取的空间目录
        Files.createDirectories(VAULT.resolve("其他")); // 建立存在但不属于当前Key的另一个空间
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0); // 由操作系统分配空闲本机端口
        upstream.createContext("/chat", WeekSixIntegrationTest::respond); // 假Python仅公开固定内部聊天路径
        upstream.setExecutor(SERVER_THREADS); // 每个请求独立运行方便取消阻塞流
        upstream.start(); // 在网关读取内部URL之前开始接收连接
        registry.add("aice.db.path", DB::toString); // 主代理schema必须真实创建会话表
        registry.add("aice.vault.path", VAULT::toString); // 空间校验只访问当前测试目录
        registry.add("aice.capability.base-url", () -> "http://127.0.0.1:" + upstream.getAddress().getPort()); // 内部服务真实请求随机端口
        registry.add("aice.capability.token", () -> INTERNAL_TOKEN); // 配置服务间凭证不复用外部JWT
    } // 动态环境配置结束

    @BeforeEach // 每个用例使用独立用户避免历史与审计相互污染
    void isolate() { // 同时重置受控流的同步状态
        CAPTURED.clear(); // 清除上一用例已完成的请求捕获
        tokenSent = new CountDownLatch(1); // 重置首token输出信号
        allowDone = new CountDownLatch(1); // 重置done允许信号
        String username = "week-six-" + UUID.randomUUID(); // 避免真实用户唯一索引冲突
        users.insert(username, passwords.hash("testpassword")); // 用现有真实密码算法插入用户
        userId = users.findByUsername(username).orElseThrow().id(); // 查得真实数据库主键
        token = jwt.createToken(userId); // JWT对应真实存在的用户
        model = models.list().getFirst().id(); // 不在测试中硬编码可能改变的模型配置
    } // 用例隔离准备结束

    @AfterAll // 即使断流与超时用例失败也释放所有测试网络资源
    static void stop() { // 不让假服务阻止统一Maven退出
        allowDone.countDown(); // 释放可能仍在等待done信号的处理线程
        if (upstream != null) { // 容器启动前失败时允许安全清理
            upstream.stop(0); // 关闭当前随机端口和所有未完成连接
        } // 假服务存在性检查结束
        SERVER_THREADS.shutdownNow(); // 中断假Python正在阻塞的工作任务
    } // 测试服务清理结束

    @Test // 验证真实内部认证、请求字段和逐事件透传
    void successPreservesEventsAndPersistsOnlyFinalDoneAnswer() throws Exception { // 暂态token与最终answer刻意不同以检查保存来源
        ChatResult result = chat("正常问题", null, token, null); // 使用完整JWT鉴权与真实HTTP上游
        assertThat(result.events().stream().map(Event::name)).containsExactly("meta", "token", "citations", "done"); // 只增加允许的meta事件且保持上游顺序
        assertThat(result.events().get(1).data()).isEqualTo(json.valueToTree(Map.of("text", "暂态回答"))); // token原始JSON字段不被改写
        assertThat(result.events().get(2).data()).isEqualTo(json.valueToTree(Map.of("citations", citations()))); // 引用来源字典完整透传
        assertThat(result.events().getLast().data()).isEqualTo(json.valueToTree(Map.of("answer", "最终完整回答[1]", "refused", false))); // 客户端最终使用done.answer覆盖暂态文本
        Captured captured = capture(); // 必须存在一次真正HTTP请求
        assertThat(captured.token()).isEqualTo(INTERNAL_TOKEN).isNotEqualTo(token); // 只向Python发送服务间认证头
        assertThat(captured.path()).isEqualTo("/chat"); // 内部路径固定不能来自外部任意URL
        assertThat(captured.method()).isEqualTo("POST"); // 内部聊天使用约定提交方法
        java.util.Map<String, Object> expectedBody = new java.util.LinkedHashMap<>(); // 超过 Map.of 十个键值对上限时保留完整字段
        expectedBody.put("query", "正常问题"); // 外部问题原样转发
        expectedBody.put("space", "personal"); // 已授权空间
        expectedBody.put("top_k", 5); // 默认检索条数
        expectedBody.put("mode", "rrf"); // 默认融合模式
        expectedBody.put("model", model); // 数据库模型编号
        expectedBody.put("modelConfig", Map.of("model", model, "baseUrl", "", "apiKey", "", "maxTokens", 2048, "contextWindow", 8192, "timeoutSeconds", 60, "temperature", 0.3)); // 数据库真实上游配置
        expectedBody.put("persona", Map.of("name", "默认人设", "tone", "温和", "citationPolicy", "REQUIRED", "refusalPolicy", "STRICT")); // 默认人设
        expectedBody.put("history", List.of()); // 新会话没有历史
        expectedBody.put("web", false); // 默认不联网
        expectedBody.put("systemPrompt", ""); // 默认没有自定义提示词
        expectedBody.put("allowChanges", false); // 默认只读，不开放提交变更
        assertThat(captured.body()).isEqualTo(json.valueToTree(expectedBody)); // 精确核对默认策略、上下文窗口与问答设置字段
        assertThat(messageContents(result.id())).containsExactly("正常问题", "最终完整回答[1]"); // 只保存最终确认答案而不是暂态token
        assertAudit(200, 1, null); // 完整引用JSON与命中条数恰好记录一次
    } // 成功代理与落库用例结束

    @Test // 证明首token在done释放之前到达MockMvc响应
    void tokenIsForwardedBeforeUpstreamFinishes() throws Exception { // 受控闩锁代替不确定的线程睡眠
        MvcResult pending = mvc.perform(auth(post("/v1/chat"), token).content(json.writeValueAsString(body("分段流", null)))).andExpect(request().asyncStarted()).andReturn(); // 请求保持异步连接
        assertThat(tokenSent.await(2, TimeUnit.SECONDS)).isTrue(); // 假Python已真实写出第一条token
        try { // 无论断言成功与否都允许假Python收尾
            await().atMost(1, TimeUnit.SECONDS).untilAsserted(() -> assertThat(pending.getResponse().getContentAsString(StandardCharsets.UTF_8)).contains("暂态回答")); // 有界等待真实下游输出而不是假定网络已经完成
            assertThat(pending.getResponse().getContentAsString(StandardCharsets.UTF_8)).contains("event:token", "暂态回答").doesNotContain("event:done"); // done尚未允许时已显示token
        } finally { // 不能让失败断言遗留假服务连接
            allowDone.countDown(); // 假Python现在才能输出最终done
        } // 受控流释放结束
        complete(pending); // 等待真实异步响应完全结束
    } // 实时逐事件转发用例结束

    @Test // 空召回拒答与暂态token撤销都不得进入历史
    void refusalAndUpstreamErrorNeverPersistMessages() throws Exception { // 保留Python错误文案与最终拒答
        ChatResult refusal = chat("空召回", null, token, null); // 假Python输出正常拒答done
        assertThat(refusal.events().getLast().data().path("refused").asBoolean()).isTrue(); // 正常拒答为明确终态
        assertThat(messageContents(refusal.id())).isEmpty(); // 空召回拒答不保存用户问题或答案
        ChatResult failure = chat("引用错误", null, token, null); // 先输出旧token后报告422并最终拒答
        assertThat(failure.events().stream().filter(event -> "error".equals(event.name())).map(Event::data)).containsExactly(json.valueToTree(Map.of("code", 422, "message", "回答引用校验失败，已撤销本次回答"))); // Python原始错误完整透传
        assertThat(failure.events().getLast().data().path("answer").asText()).isEqualTo("抱歉，没有足够资料回答。"); // 最终拒答覆盖可能已展示的旧token
        assertThat(messageContents(failure.id())).isEmpty(); // 任何error均禁止成功历史
        List<Map<String, Object>> rows = auditRows(); // 两次独立请求都应有一次审计
        assertThat(rows).hasSize(2); // 拒答和错误不会重复记录
        assertThat(((Number) rows.getLast().get("status")).intValue()).isEqualTo(422); // 审计状态采用上游error.code
    } // 拒答与流错误用例结束

    @Test // 没有done的自然EOF必须补代理错误和拒答终态
    void interruptedStreamSynthesizesErrorAndRefusedDone() throws Exception { // 测试真实HTTP提前结束正文
        ChatResult result = chat("断流", null, token, null); // 假Python仅输出token后关闭连接
        assertThat(result.events().stream().map(Event::name)).containsExactly("meta", "token", "error", "done"); // 未完成流明确补两个终态事件
        assertThat(result.events().get(2).data().path("code").asInt()).isEqualTo(502); // 无done按代理完整性错误记录
        assertThat(result.events().getLast().data().path("refused").asBoolean()).isTrue(); // 客户端不把部分token当成完整答案
        assertThat(messageContents(result.id())).isEmpty(); // 没有合法完成就没有历史
        assertAudit(502, 0, null); // 断流恰好留下一次失败审计
    } // 上游断流用例结束

    @Test // HTTP错误、非法事件和超大流都需要明确终态而不保存历史
    void upstreamProtocolAndSizeFailuresNeverPersist() throws Exception { // 故障通过真实JDK服务器进入生产解析器
        for (String query : List.of("上游503", "非法JSON", "非法done", "超大流")) { // 覆盖状态、编码、终态形状与总字节保护
            ChatResult result = chat(query, null, token, null); // 外部请求参数均合法且已通过真实认证
            List<Event> errors = result.events().stream().filter(event -> "error".equals(event.name())).toList(); // 每种故障只产生一个错误事件
            assertThat(errors).hasSize(1); // 生命周期清理不能重复追加错误
            assertThat(errors.getFirst().data().path("code").asInt()).isEqualTo("上游503".equals(query) ? 503 : 502); // 保留明确不可用与协议失败分类
            assertThat(result.events().getLast().data().path("refused").asBoolean()).isTrue(); // 每种失败均显式拒答终止
            assertThat(messageContents(result.id())).isEmpty(); // 不保存部分token或非法done
        } // 上游故障样本验证结束
        assertThat(auditRows()).hasSize(4); // 每次流失败恰好一条聊天审计
    } // 协议和总字节保护用例结束

    @Test // 上游已发响应头和token后不再输出也必须触发总截止时间
    void blockedResponseBodyUsesOverallTimeout() throws Exception { // 真实阻塞正文不能绕过HttpRequest头部超时
        try { // 无论测试结果如何都释放假服务阻塞
            ChatResult result = chat("慢正文", null, token, null); // 假Python保持连接但不发送done
            assertThat(result.events().stream().filter(event -> "error".equals(event.name())).map(event -> event.data().path("code").asInt())).containsExactly(504); // 三秒整体截止仍然生效
            assertThat(result.events().getLast().data().path("refused").asBoolean()).isTrue(); // 超时覆盖已显示的暂态token
            assertThat(messageContents(result.id())).isEmpty(); // 正文超时没有成功历史
            assertAudit(504, 0, null); // 超时与容器回调不能重复审计
        } finally { // 测试服务器最长等待十秒但及时释放更便于构建结束
            allowDone.countDown(); // 允许假Python退出已经关闭的连接
        } // 假慢正文释放结束
    } // 总正文截止时间用例结束

    @Test // 成功done即使出现在error后面也不能误存成功历史
    void errorFollowedByFalseDoneStillDoesNotPersist() throws Exception { // 防御不一致上游终态
        ChatResult result = chat("错误后成功", null, token, null); // 假Python刻意发送error后refused=false
        assertThat(result.events().getLast().data().path("refused").asBoolean()).isFalse(); // 网关仍保留原始上游事件形状
        assertThat(messageContents(result.id())).isEmpty(); // error标记永久禁止本轮落库
        assertAudit(422, 1, null); // 保存原始错误状态和实际收到的引用映射
    } // 错误优先落库保护用例结束

    @Test // 第三轮必须读取第一轮问题与答案供追问引用
    void thirdRoundReceivesFirstRoundHistory() throws Exception { // 三次请求通过同一真实会话编号串联
        ChatResult first = chat("第一轮记住蓝色项目", null, token, null); // 创建会话并保存第一轮最终答案
        capture(); // 清除已验证的第一轮捕获
        chat("第二轮补充预算", first.id(), token, null); // 第二次请求沿用会话
        Captured second = capture(); // 第二轮历史应包含第一轮完整问答
        assertThat(second.body().path("history").get(0).path("content").asText()).isEqualTo("第一轮记住蓝色项目"); // 第一轮问题没有被遗漏
        chat("第三轮请引用第一轮项目", first.id(), token, null); // 第三轮真实发送前两轮历史
        JsonNode history = capture().body().path("history"); // 读取Python实际收到的第三轮历史
        assertThat(history).hasSize(4); // 默认六轮窗口应保留前两轮四条消息
        assertThat(history.get(0).path("role").asText()).isEqualTo("user"); // 第一条仍是首轮用户问题
        assertThat(history.get(0).path("content").asText()).contains("蓝色项目"); // 第三轮能按第一轮原文追问
        assertThat(messageContents(first.id())).hasSize(6); // 三个合法成功done形成六条按序历史
        mvc.perform(auth(get("/v1/conversations/" + first.id()), token)).andExpect(status().isOk()); // 当前用户可读取消息与摘要
    } // 三轮上下文用例结束

    @Test // 不同用户、同用户不同Key和不同空间都不能借用会话
    void conversationsAreIsolatedByUserSpaceAndKey() throws Exception { // 所有越权均在触发Python前失败
        ChatResult owned = chat("所属会话", null, token, null); // 先建立当前用户JWT会话
        capture(); // 移除唯一成功请求捕获以检测后续越权是否联网
        String otherName = "week-six-other-" + UUID.randomUUID(); // 创建另一个真实用户
        users.insert(otherName, passwords.hash("testpassword")); // 保留真实数据库与认证链路
        String otherToken = jwt.createToken(users.findByUsername(otherName).orElseThrow().id()); // 为其他用户签发独立JWT
        mvc.perform(auth(post("/v1/chat"), otherToken).content(json.writeValueAsString(body("偷看会话", owned.id())))).andExpect(status().isNotFound()); // 不同用户无法重用会话
        mvc.perform(auth(get("/v1/conversations/" + owned.id()), otherToken)).andExpect(status().isNotFound()); // 不同用户无法获取管理详情
        Map<String, Object> wrongSpace = body("跨空间会话", owned.id()); // 当前用户JWT虽可访问两个空间但会话固定空间
        wrongSpace.put("space", "other"); // 明确选择另一个有效空间
        mvc.perform(auth(post("/v1/chat"), token).content(json.writeValueAsString(wrongSpace))).andExpect(status().isNotFound()); // 会话不能跨空间继续
        String firstKey = createKey(); // 当前JWT创建真实只读工具Key
        String secondKey = createKey(); // 同用户另一个工具拥有不同Key编号
        mvc.perform(key(post("/v1/chat"), firstKey).content(json.writeValueAsString(body("Key借用JWT会话", owned.id())))).andExpect(status().isNotFound()); // 工具不能借用JWT会话
        assertThat(CAPTURED).isEmpty(); // 所有前置归属拒绝都没有访问Python
        ChatResult tool = chat("工具自己的会话", null, null, firstKey); // 只读Key可以创建并使用自己的会话
        capture(); // 清除合法工具请求捕获
        mvc.perform(key(post("/v1/chat"), secondKey).content(json.writeValueAsString(body("另一个工具偷看", tool.id())))).andExpect(status().isNotFound()); // 同用户不同工具不能借用历史
        mvc.perform(key(get("/v1/conversations"), firstKey)).andExpect(status().isForbidden()); // Key禁止会话管理路由
        assertThat(CAPTURED).isEmpty(); // 所有工具越权都在上游请求之前拒绝
    } // 三项归属隔离用例结束

    @Test // 参数与所属人设检查必须在事件流开始前返回统一JSON
    void invalidParametersAndForeignPersonaFailBeforeStreaming() throws Exception { // 不依赖假Python修正外部非法字段
        for (Map<String, Object> changes : List.of(Map.<String, Object>of("query", " "), Map.<String, Object>of("query", "字".repeat(2001)), Map.<String, Object>of("topK", 0), Map.<String, Object>of("topK", 51), Map.<String, Object>of("mode", "keyword"), Map.<String, Object>of("model", "unknown"))) { // 覆盖问题、条数、模式与模型白名单
            Map<String, Object> invalid = body("非法参数", null); // 先构建其他字段均合法的请求
            invalid.putAll(changes); // 每个样本只修改待验证字段
            MvcResult result = mvc.perform(auth(post("/v1/chat"), token).content(json.writeValueAsString(invalid))).andExpect(status().isBadRequest()).andReturn(); // 统一参数错误仍为普通JSON
            assertThat(json.readTree(result.getResponse().getContentAsString()).path("code").asInt()).isEqualTo(40001); // 不输出错误事件替代前置HTTP错误
        } // 参数样本校验结束
        String name = "persona-owner-" + UUID.randomUUID(); // 创建他人所属人设用于真实归属断言
        users.insert(name, passwords.hash("testpassword")); // 他人人设有真实存在的数据库用户
        long owner = users.findByUsername(name).orElseThrow().id(); // 获取人设拥有者编号
        jdbc.update("INSERT INTO persona(user_id,name,tone,citation_policy,refusal_policy) VALUES(?,?,?,?,?)", owner, "他人人设", "严谨", "REQUIRED", "STRICT"); // 只在测试库准备归属不同的真实人设
        long personaId = jdbc.queryForObject("SELECT id FROM persona WHERE user_id=?", Long.class, owner); // 获得真实人设编号
        Map<String, Object> foreign = body("他人人设", null); // 保持其余聊天字段有效
        foreign.put("personaId", personaId); // 外部仅引用编号但仍不能绕过所有权
        mvc.perform(auth(post("/v1/chat"), token).content(json.writeValueAsString(foreign))).andExpect(status().isNotFound()); // PersonaService.get负责隐藏他人资源
        assertThat(CAPTURED).isEmpty(); // 所有非法请求均没有实际网络调用
    } // 前置参数与人设归属用例结束

    @Test // 已有所属人设必须从PersonaService获取而不使用外部传入的人设对象
    void ownedPersonaIsLoadedFromStorageAndExternalPersonaCannotOverrideIt() throws Exception { // 真实人设字段与注入对象刻意相反
        jdbc.update("INSERT INTO persona(user_id,name,tone,citation_policy,refusal_policy) VALUES(?,?,?,?,?)", userId, "我的人设", "温和且简洁", "OPTIONAL", "EXPLAIN"); // 在真实测试库创建当前用户有效人设
        long personaId = jdbc.queryForObject("SELECT id FROM persona WHERE user_id=?", Long.class, userId); // 取得真实所属人设编号
        Map<String, Object> requestBody = body("使用已保存人设", null); // 其余聊天字段保持有效
        requestBody.put("personaId", personaId); // 外部只应通过编号选择人设
        requestBody.put("persona", Map.of("tone", "任意外部指令", "citationPolicy", "REQUIRED", "refusalPolicy", "STRICT")); // 额外未知人设对象不得覆盖数据库人设
        MvcResult pending = mvc.perform(auth(post("/v1/chat"), token).content(json.writeValueAsString(requestBody))).andExpect(status().isOk()).andExpect(request().asyncStarted()).andReturn(); // 通过真实控制器完成所属人设选择
        complete(pending); // 等待完整成功done释放会话许可
        assertThat(capture().body().path("persona")).isEqualTo(json.valueToTree(Map.of("name", "我的人设", "tone", "温和且简洁", "citationPolicy", "OPTIONAL", "refusalPolicy", "EXPLAIN"))); // Python仅收到持久化所属人设的可信字段
    } // 所属人设与外部注入保护用例结束

    @Test // 外部版本变化时CAS必须回滚整轮消息而不覆盖已有会话
    void changedVersionRejectsEntireRoundWithoutPartialMessages() { // 模拟另一个进程改变会话版本
        try (ConversationService.Prepared prepared = conversations.prepare(userId, null, "personal", null)) { // 取得原始版本零的真实会话租约
            jdbc.update("UPDATE conversation SET version=version+1 WHERE id=?", prepared.id()); // 绕过当前进程租约模拟跨进程竞争
            assertThatThrownBy(() -> conversations.append(userId, null, "personal", prepared, "不能覆盖的问题", "不能覆盖的答案")).isInstanceOfSatisfying(HttpException.class, error -> assertThat(error.getStatus()).isEqualTo(409)); // CAS失败必须明确冲突
            assertThat(messageContents(prepared.id())).isEmpty(); // 事务失败不会留下用户半轮或助手半轮
            assertThat(((Number) conversations.detail(userId, prepared.id()).get("version")).longValue()).isEqualTo(1); // 竞争方版本保持不变而不被回滚或覆盖
        } // 冲突回合也正常归还许可
    } // 跨进程版本比较保护用例结束

    @Test // 超出窗口时保存可复现原文摘录并在上游历史首条明确标记
    void oldRoundsBecomeBoundedDeterministicMemoryAndLeaseRejectsOverlap() { // 服务层真实SQLite验证压缩与许可不跨网络事务
        String id; // 保存首个租约创建的会话编号
        try (ConversationService.Prepared first = conversations.prepare(userId, null, "personal", null)) { // 创建真实会话并取得完整任务租约
            id = first.id(); // 后续回合使用同一会话
            assertThatThrownBy(() -> conversations.prepare(userId, null, "personal", id)).isInstanceOfSatisfying(HttpException.class, error -> assertThat(error.getStatus()).isEqualTo(409)); // 同会话并发准备最多等两秒后明确拒绝
            conversations.append(userId, null, "personal", first, "第一轮蓝色项目", "第一轮完整答案"); // 第一轮成功后短事务保存
        } // 第一轮租约归还结束
        for (int round = 2; round <= 8; round++) { // 八轮超过默认六轮窗口
            try (ConversationService.Prepared prepared = conversations.prepare(userId, null, "personal", id)) { // 每轮取得新的历史快照与版本令牌
                conversations.append(userId, null, "personal", prepared, "第" + round + "轮问题", "第" + round + "轮答案"); // 按顺序写入完整成功回合
            } // 每轮成功后释放许可
        } // 历史窗口构造结束
        try (ConversationService.Prepared prepared = conversations.prepare(userId, null, "personal", id)) { // 新准备结果应含摘要加最近十二条消息
            assertThat(prepared.history()).hasSize(13); // 一条记忆提示加六轮原始问答
            assertThat(prepared.history().getFirst().role()).isEqualTo("assistant"); // 旧记忆不能伪装成系统指令
            assertThat(prepared.history().getFirst().content()).contains("确定性extract", "非LLM摘要", "第一轮蓝色项目", "第一轮完整答案"); // 早期原文线索仍可用于后续追问
        } // 检查租约释放结束
        assertThat(messageContents(id)).hasSize(12); // 数据库只保留最近N轮原始消息
        assertThat(conversations.detail(userId, id).get("summary").toString().length()).isLessThanOrEqualTo(6000); // 摘录受固定预算限制
    } // 窗口摘要与并发租约用例结束

    private Map<String, Object> body(String query, String conversationId) { // 使用明确允许的公开聊天字段
        Map<String, Object> body = new LinkedHashMap<>(Map.of("query", query, "space", "personal", "model", model)); // 不向请求注入内部用户与人设对象
        if (conversationId != null) { // 首轮省略编号且后续轮次明确传入
            body.put("conversationId", conversationId); // 编号本身仍需要真实归属校验
        } // 可选会话编号处理结束
        return body; // 默认topK和mode由控制器设置
    } // 合法请求构建结束

    private ChatResult chat(String query, String conversationId, String jwtToken, String rawKey) throws Exception { // 使用真实MVC认证及网络代理发起完整一轮
        MockHttpServletRequestBuilder request = rawKey == null ? auth(post("/v1/chat"), jwtToken) : key(post("/v1/chat"), rawKey); // 不混用两种外部认证方式
        MvcResult pending = mvc.perform(request.content(json.writeValueAsString(body(query, conversationId)))).andExpect(status().isOk()).andExpect(request().asyncStarted()).andReturn(); // SSE必须真正以MVC异步方式运行
        List<Event> events = parse(complete(pending)); // 完整事件流由独立测试解析器读取
        assertThat(events.getFirst().name()).isEqualTo("meta"); // 会话标识始终由额外meta提供
        return new ChatResult(events.getFirst().data().path("conversationId").asText(), events); // 后续追问使用真实服务生成编号
    } // 完整聊天辅助方法结束

    private String complete(MvcResult pending) throws Exception { // 等待真实SSE工作线程完成后执行异步分派
        pending.getAsyncResult(6000); // 超过测试配置总超时仍不结束时明确失败
        return mvc.perform(asyncDispatch(pending)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8); // 真实UTF8事件正文用于后续断言
    } // 异步响应完成结束

    private List<Event> parse(String stream) throws IOException { // 测试独立解析SSE而不调用生产解析实现
        List<Event> events = new ArrayList<>(); // 保留精确事件顺序
        for (String block : stream.replace("\r\n", "\n").split("\n\n")) { // 按标准SSE空行切分完整事件
            String name = null; // 每个事件独立寻找名称
            StringBuilder data = new StringBuilder(); // 合并同事件的多个data字段
            for (String line : block.split("\n")) { // 解析一个事件中的各个字段
                if (line.startsWith("event:")) { // 只读取事件名不接受其他控制字段
                    name = line.substring(6).trim(); // 容忍标准可选冒号后空格
                } else if (line.startsWith("data:")) { // 正文必须是JSON数据
                    data.append(line.substring(5).stripLeading()); // 测试数据单行JSON无额外语义空白
                } // 测试事件字段选择结束
            } // 单个事件字段解析结束
            if (name != null) { // 跳过空块
                events.add(new Event(name, json.readTree(data.toString()))); // JSON不能被网关双重编码为字符串
            } // 事件追加结束
        } // 完整事件流解析结束
        return events; // 返回独立解析结果供契约断言
    } // 测试事件解析结束

    private String createKey() throws Exception { // 管理接口由当前真实JWT创建只读Key
        MvcResult response = mvc.perform(auth(post("/v1/api-keys"), token).content("{\"scope\":\"read\",\"space\":\"personal\"}")).andExpect(status().isCreated()).andReturn(); // 不伪造Key身份或绕过摘要认证
        return json.readTree(response.getResponse().getContentAsString()).path("data").path("key").asText(); // 一次性明文仅用于当前测试请求
    } // Key创建结束

    private MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder request, String bearer) { // 添加当前真实用户登录认证
        return request.header("Authorization", "Bearer " + bearer).contentType("application/json"); // 不加入内部认证头或APIKey
    } // JWT请求包装结束

    private MockHttpServletRequestBuilder key(MockHttpServletRequestBuilder request, String raw) { // 添加独立工具密钥认证
        return request.header("X-API-Key", raw).contentType("application/json"); // Key与JWT不可混用
    } // Key请求包装结束

    private Captured capture() { // 读取一次真正到达假Python的内部请求
        Captured captured = CAPTURED.poll(); // 网络捕获队列保证跨线程可见
        assertThat(captured).isNotNull(); // 缺少捕获意味着没有执行真实HTTP代理
        return captured; // 返回内部令牌、路径与JSON用于断言
    } // 内部请求捕获读取结束

    private List<String> messageContents(String id) { // 直接读取真实成功历史而非仅观察接口回显
        return jdbc.queryForList("SELECT content FROM conversation_message WHERE conversation_id=? ORDER BY id", String.class, id); // 稳定主键顺序应保持先问后答
    } // 历史内容读取结束

    private List<Map<String, Object>> auditRows() { // 真实审计异步队列通过屏障确定完成
        audit.recordQuery(userId, null, "personal", "test-barrier", 200, 0, 0).join(); // 当前串行队列中此前所有聊天日志均已提交
        return jdbc.queryForList("SELECT status,key_id,hit_count,citations_json,duration_ms FROM query_log WHERE user_id=? AND operation='chat' ORDER BY id", userId); // 排除测试屏障及拦截器独立拒绝日志
    } // 聊天审计读取结束

    private void assertAudit(int expectedStatus, int hits, Long keyId) throws IOException { // 单次完成精确核对状态、引用和身份
        List<Map<String, Object>> rows = auditRows(); // 同步真实审计写入队列
        assertThat(rows).hasSize(1); // 流完成和回调不能造成重复记录
        Map<String, Object> row = rows.getFirst(); // 读取唯一业务审计
        assertThat(((Number) row.get("status")).intValue()).isEqualTo(expectedStatus); // 状态来自成功或error.code
        assertThat(((Number) row.get("hit_count")).intValue()).isEqualTo(hits); // 引用条数准确记录
        assertThat(row.get("key_id") == null ? null : ((Number) row.get("key_id")).longValue()).isEqualTo(keyId); // 保留可信Key归属
        assertThat(json.readTree(row.get("citations_json").toString())).hasSize(hits); // 完整映射JSON与统计数量一致
        if (hits > 0) { // 有引用时不能只留下计数丢掉来源
            assertThat(json.readTree(row.get("citations_json").toString())).isEqualTo(json.valueToTree(citations())); // 来源字典原样保存
        } // 非空引用映射检查结束
        assertThat(((Number) row.get("duration_ms")).longValue()).isGreaterThanOrEqualTo(0); // 总耗时保持非负毫秒
    } // 单次聊天审计断言结束

    private static List<Map<String, Object>> citations() { // 使用嵌套来源映射检查代理和审计不丢字段
        return List.of(Map.of("number", 1, "chunk_id", "week-six-chunk", "path", "个人/周记.md", "line_start", 3, "line_end", 5, "source", Map.of("heading", "蓝色项目", "hash", "week-six-hash"))); // 引用来自受控假Python而非网关重建
    } // 假引用构造结束

    private static void event(HttpExchange exchange, String name, Object payload) throws IOException { // 按标准SSE编码单个真实上游事件
        String data = "event: " + name + "\ndata: " + PYTHON_JSON.writeValueAsString(payload) + "\n\n"; // 中文JSON保留为UTF8数据
        exchange.getResponseBody().write(data.getBytes(StandardCharsets.UTF_8)); // 直接写入当前HTTP分块响应
        exchange.getResponseBody().flush(); // 每个事件立即送往真实网关
    } // 假事件写入结束

    private static void respond(HttpExchange exchange) throws IOException { // JDK假Python接收真实内部请求并输出受控流
        try (exchange) { // 所有分支都关闭当前连接
            JsonNode body = PYTHON_JSON.readTree(exchange.getRequestBody().readAllBytes()); // 请求来自有界测试输入
            CAPTURED.add(new Captured(exchange.getRequestHeaders().getFirst("X-Internal-Token"), exchange.getRequestMethod(), exchange.getRequestURI().getPath(), body)); // 捕获实际认证头与载荷
            String query = body.path("query").asText(); // 用固定测试标记选择返回行为
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8"); // 明确上游返回SSE协议
            exchange.sendResponseHeaders("上游503".equals(body.path("query").asText()) ? 503 : 200, 0); // 分块发送真实流且可模拟明确不可用状态
            if ("上游503".equals(body.path("query").asText())) { // 非成功状态无需继续生成业务事件
                return; // 网关应报告安全的上游不可用终态
            } // 上游HTTP错误分支结束
            event(exchange, "token", Map.of("text", "暂态回答")); // 首事件故意不同于最终答案
            if ("分段流".equals(query)) { // 控制型用例暂停done而不阻止首token到达
                tokenSent.countDown(); // 通知测试已经写出真实事件
                try { // 等待测试观察实时下游输出
                    if (!allowDone.await(2, TimeUnit.SECONDS)) { // 测试失败也不能永久占用假连接
                        return; // 未释放done则形成明确断流
                    } // 受控截止检查结束
                } catch (InterruptedException error) { // 统一清理时立即结束测试服务
                    Thread.currentThread().interrupt(); // 保留服务工作线程中断标记
                    return; // 不继续向已停止连接写数据
                } // 受控等待取消处理结束
            } // 分段流控制结束
            if ("慢正文".equals(query)) { // 发送token后保持响应正文阻塞以验证总截止时间
                try { // 假服务等待显式释放且有最长等待保护
                    allowDone.await(10, TimeUnit.SECONDS); // 网关三秒总截止必须先触发失败
                } catch (InterruptedException error) { // 假服务关闭时结束受控等待
                    Thread.currentThread().interrupt(); // 保留工作线程中断标记
                } // 受控慢正文取消处理结束
                return; // 超时连接不再输出成功done
            } // 慢正文场景结束
            if ("非法JSON".equals(query) || "超大流".equals(query)) { // 协议与总字节上限通过实际网络字节触发
                String invalid = "超大流".equals(query) ? "x".repeat(2 * 1024 * 1024 + 100) : "{invalid"; // 超大单行也不能绕过底层输入预算
                exchange.getResponseBody().write(("event: token\ndata: " + invalid + "\n\n").getBytes(StandardCharsets.UTF_8)); // 不使用合法JSON编码器掩盖协议故障
                exchange.getResponseBody().flush(); // 立即交给网关触发对应失败
                return; // 不追加可能掩盖故障的正常done
            } // 非法事件与超大流场景结束
            if ("非法done".equals(query)) { // 缺少显式refused标志不能被默认成成功
                event(exchange, "done", Map.of("answer", "缺少完成标记")); // 必须触发代理错误与拒答终态
                return; // 非法终态后立即结束连接
            } // 不完整终态场景结束
            if ("断流".equals(query)) { // 模拟真实上游在done前提前EOF
                return; // 连接关闭将触发网关完整性保护
            } // 断流行为结束
            boolean failed = "引用错误".equals(query) || "错误后成功".equals(query); // 故意生成流内错误和不一致done场景
            if (failed) { // Python错误必须完整透传并禁止历史
                event(exchange, "error", Map.of("code", 422, "message", "回答引用校验失败，已撤销本次回答")); // 预期审计状态为四百二十二
            } // 上游错误事件输出结束
            boolean refused = "空召回".equals(query) || "引用错误".equals(query); // 正常空召回和引用失败都明确拒答
            event(exchange, "citations", Map.of("citations", refused ? List.of() : citations())); // 拒答清空引用且成功保留完整映射
            event(exchange, "done", Map.of("answer", refused ? "抱歉，没有足够资料回答。" : "最终完整回答[1]", "refused", refused)); // 最终唯一答案由done决定
        } // 真实假HTTP连接关闭结束
    } // 假Python端点结束
} // 第六周聊天与会话集成测试结束
