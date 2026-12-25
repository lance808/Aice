package com.aice.gateway; // 声明第八周真实网关和持久索引任务集成验收

import com.aice.gateway.auth.JwtUtil; // 为真实持久用户签发JWT
import com.aice.gateway.auth.PasswordService; // 用既有密码算法准备隔离用户
import com.aice.gateway.db.UserMapper; // 所有测试身份都真实存在于SQLite
import com.aice.gateway.ops.CorsConfig; // 独立验证显式源配置拒绝通配符
import com.fasterxml.jackson.databind.JsonNode; // 解析网关和假内部服务真实JSON
import com.fasterxml.jackson.databind.ObjectMapper; // 沿用应用JSON契约
import com.sun.net.httpserver.HttpExchange; // 捕获真实内部HTTP请求与凭证
import com.sun.net.httpserver.HttpServer; // 不依赖真实模型的JDK假内部服务
import java.io.IOException; // 明确处理临时文件和HTTP失败
import java.net.InetSocketAddress; // 假服务只绑定随机本机端口
import java.nio.charset.StandardCharsets; // 中文Markdown与HTTP统一采用UTF八
import java.nio.file.Files; // 在隔离临时vault准备真实文档
import java.nio.file.Path; // 固定所有测试文件的隔离边界
import java.security.MessageDigest; // 独立计算正文摘要以验证公开hash
import java.util.ArrayList; // 收集目录树内每个实际节点
import java.util.HexFormat; // 输出标准小写SHA256摘要
import java.util.List; // 表达捕获端点顺序和递归节点
import java.util.Map; // 构建有限JSON请求与假服务结果
import java.util.UUID; // 隔离数据库用户与内部测试凭证
import java.util.concurrent.ConcurrentLinkedQueue; // 跨HTTP线程安全保存请求证据
import java.util.concurrent.TimeUnit; // 临时Git准备设置明确截止时间
import org.junit.jupiter.api.AfterAll; // 释放随机端口假服务
import org.junit.jupiter.api.BeforeEach; // 每个测试使用独立用户和捕获列表
import org.junit.jupiter.api.Test; // 声明集成验收用例
import org.junit.jupiter.api.parallel.Execution; // 共享假服务状态的测试不得并行执行
import org.junit.jupiter.api.parallel.ExecutionMode; // 显式保证单线程测试顺序
import org.springframework.beans.factory.annotation.Autowired; // 注入真实应用组件
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc; // 保留真实Filter和JWT拦截器
import org.springframework.boot.test.context.SpringBootTest; // 加载完整Boot和真实SQLite
import org.springframework.jdbc.core.JdbcTemplate; // 直接断言任务状态已经真实落库
import org.springframework.test.context.DynamicPropertyRegistry; // 注入随机内部URL和隔离存储
import org.springframework.test.context.DynamicPropertySource; // 在Boot创建组件之前准备环境
import org.springframework.test.web.servlet.MockMvc; // 不启动额外网关端口的完整HTTP链路
import org.springframework.test.web.servlet.MvcResult; // 同时检查HTTP响应头和JSON正文
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder; // 合并登录令牌和具体请求
import static org.assertj.core.api.Assertions.assertThat; // 检查真实响应与持久状态
import static org.assertj.core.api.Assertions.assertThatThrownBy; // 验证非法CORS配置启动失败
import static org.junit.jupiter.api.Assumptions.assumeTrue; // 不支持无权限符号链接的平台仅跳过链接用例
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get; // 构建JWT只读管理请求
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options; // 验证预检不依赖任何身份令牌
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post; // 创建Key和异步索引任务

@SpringBootTest(properties = {"aice.jwt.secret=week-eight-test-secret-more-than-32-bytes-long", "aice.bootstrap.username=admin", "aice.bootstrap.password=testpassword", "aice.capability.timeout-seconds=3", "aice.spaces.personal=个人"}) // 测试继续使用“个人”作为隔离目录，生产默认由 AICE_SPACES_PERSONAL 注入
@AutoConfigureMockMvc // 真正运行跨域过滤器与双认证拦截器
@Execution(ExecutionMode.SAME_THREAD) // 假内部状态和唯一索引线程按用例隔离
class WeekEightIntegrationTest { // 测试不会调用真实检索模型或实际记忆库
    private static final Path TEMP = temporary(); // 每个上下文独占系统临时目录
    private static final Path VAULT = TEMP.resolve("vault"); // 测试使用真实临时Git记忆库
    private static final Path SPACE = VAULT.resolve("个人"); // 默认逻辑空间映射到中文展示目录
    private static final Path DB = TEMP.resolve("gateway.db"); // 所有任务真实持久化到隔离SQLite
    private static final String CONTENT = "# 第八周\n\n中文正文与换行应精确保留。\n"; // 固定原始字节用于独立摘要检查
    private static final String INTERNAL_TOKEN = "week-eight-" + UUID.randomUUID(); // 内部凭证不与用户JWT混用
    private static final ObjectMapper INTERNAL_JSON = new ObjectMapper(); // 假服务独立JSON编解码
    private static final ConcurrentLinkedQueue<Captured> CAPTURED = new ConcurrentLinkedQueue<>(); // 捕获固定端点的真实请求
    private static volatile String failingPath = ""; // 仅指定的阶段返回带敏感诱饵的失败正文
    private static HttpServer upstream; // 随机本机端口测试服务在测试结束关闭
    private record Captured(String path, String method, String token, JsonNode body) {} // 不记录无关网络细节
    @Autowired MockMvc mvc; // 使用完整Boot控制器链路
    @Autowired ObjectMapper json; // 解析统一响应外壳
    @Autowired UserMapper users; // 准备真实用户记录
    @Autowired JwtUtil jwt; // 使用真实签名验证
    @Autowired PasswordService passwords; // 避免在用户表保存明文密码
    @Autowired JdbcTemplate jdbc; // 断言运行状态与结果确实持久化
    private long userId; // 本用例真实用户主键
    private String token; // 本用例真实登录令牌

    private static Path temporary() { // 只准备操作系统临时目录
        try { // 初始化失败明确终止测试
            return Files.createTempDirectory("aice-week-eight-").toAbsolutePath().normalize(); // 不接触真实项目vault或数据文件
        } catch (IOException error) { // 临时目录不可用不能回退真实目录
            throw new ExceptionInInitializerError(error); // 保留测试环境故障证据
        } // 结束临时目录创建错误处理
    } // 结束隔离根目录创建

    @DynamicPropertySource // 随机URL和DB必须在Boot初始化前设置
    static void properties(DynamicPropertyRegistry registry) throws Exception { // 使用真实Git目录但不依赖任何现存仓库
        Files.createDirectories(SPACE.resolve("notes")); // 创建可公开的Markdown父目录
        Files.createDirectories(SPACE.resolve("empty")); // 合法空目录也可显示
        Files.writeString(SPACE.resolve("readme.md"), CONTENT, StandardCharsets.UTF_8); // 存储可读取的真实中文正文
        Files.writeString(SPACE.resolve("notes/note.md"), "# 笔记\n", StandardCharsets.UTF_8); // 验证递归只返回空间内相对路径
        Files.writeString(SPACE.resolve("private.txt"), "非Markdown不得公开", StandardCharsets.UTF_8); // 非Markdown不进入目录树
        for (String excluded : List.of(".hidden", ".git", "pending", "conflicts")) { // 在空间内构造所有明确排除目录
            Files.createDirectories(SPACE.resolve(excluded)); // 排除项目也是真实目录
            Files.writeString(SPACE.resolve(excluded).resolve("secret.md"), "绝不公开的正文", StandardCharsets.UTF_8); // 递归不得进入内部目录
        } // 结束排除目录夹具
        Files.writeString(SPACE.resolve(".secret.md"), "隐藏文档", StandardCharsets.UTF_8); // 隐藏Markdown叶子也被排除
        Process git = new ProcessBuilder("git", "init", VAULT.toString()).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start(); // 仅在测试执行时初始化当前临时vault
        if (!git.waitFor(5, TimeUnit.SECONDS)) { // Git准备不得无限阻塞测试
            git.destroyForcibly(); // 只终止本测试创建的初始化进程
            throw new IOException("临时Git仓库初始化超时"); // 环境故障明确失败
        } // 结束Git初始化截止检查
        if (git.exitValue() != 0) { // 初始化失败不得伪称真实Git环境
            throw new IOException("临时Git仓库初始化失败"); // 不读取或修改任何Git用户配置
        } // 结束Git退出码检查
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0); // 操作系统分配独立本机端口
        upstream.createContext("/", WeekEightIntegrationTest::respond); // 处理器内部仍限定三个已知安全端点
        upstream.start(); // 网关初始化前已经可以连接
        registry.add("aice.db.path", DB::toString); // 数据库初始化使用真实项目schema
        registry.add("aice.vault.path", VAULT::toString); // 所有路径校验都指向隔离目录
        registry.add("aice.capability.base-url", () -> "http://127.0.0.1:" + upstream.getAddress().getPort()); // 动态端口不依赖固定测试服务
        registry.add("aice.capability.token", () -> INTERNAL_TOKEN); // 动态凭证只供内部HTTP使用
    } // 结束测试环境准备

    @BeforeEach // 每个用例都使用独立真实用户
    void runtimeUser() { // 无需反复登录接口或伪造请求身份属性
        CAPTURED.clear(); // 前一用例任务已终结后清除其请求证据
        failingPath = ""; // 默认所有内部阶段成功
        String username = "week-eight-" + UUID.randomUUID(); // 防止真实用户唯一键冲突
        token = loginToken(username); // 简写创建用户与JWT准备步骤
        userId = users.findByUsername(username).orElseThrow().id(); // 归属断言使用持久用户编号
    } // 结束用例身份准备

    private String loginToken(String username) { // 创建真实用户并签发可被拦截器验证的令牌
        users.insert(username, passwords.hash("testpassword")); // 保存真实密码哈希
        return jwt.createToken(users.findByUsername(username).orElseThrow().id()); // 不直接操作认证上下文
    } // 结束登录令牌简写

    @AfterAll // 即使某用例失败也关闭假服务端口
    static void stop() { // 假服务不持有额外自建线程池
        if (upstream != null) { // 上下文初始化失败时允许安全清理
            upstream.stop(0); // 关闭当前测试创建的唯一随机端口
        } // 结束假服务存在性检查
    } // 结束网络资源释放

    @Test // 验证默认空间、有限树节点与精确原文契约
    void jwtListsOnlyConfiguredSpaceAndReadsRelativeMarkdownWithExactHash() throws Exception { // 所有访问都经过真实JWT身份校验
        JsonNode spaces = call(auth(get("/v1/spaces")), 200); // 默认配置没有额外other空间
        assertThat(spaces).isEqualTo(json.valueToTree(List.of(Map.of("id", "personal", "name", "个人")))); // 精确断言resolver映射字段
        JsonNode tree = call(auth(get("/v1/vault/tree").param("space", "personal")), 200); // 读取实际临时目录树
        List<JsonNode> nodes = flatten(tree); // 展平所有层级以检查每个公开节点
        assertThat(nodes.stream().map(node -> node.path("path").asText()).toList()).containsExactly("empty", "notes", "notes/note.md", "readme.md"); // 隐藏与排除目录及非Markdown都不出现
        for (JsonNode node : nodes) { // 验证每个节点的最小展示契约
            assertThat(node.path("name").asText()).isEqualTo(Path.of(node.path("path").asText()).getFileName().toString()); // 展示名称只能是叶子名称
            assertThat(node.path("type").asText()).isIn("directory", "file"); // 类型使用前端约定字符串
            assertThat(node.path("children").isArray()).isTrue(); // 文件与目录都具有children数组
            assertThat(Path.of(node.path("path").asText()).isAbsolute()).isFalse(); // 不允许任何绝对路径
        } // 结束所有节点契约验证
        JsonNode document = call(auth(get("/v1/vault/document").param("space", "personal").param("path", "readme.md")), 200); // 正文由真实文件读取
        assertThat(document).isEqualTo(json.valueToTree(Map.of("path", "readme.md", "content", CONTENT, "hash", sha(CONTENT.getBytes(StandardCharsets.UTF_8))))); // 摘要由测试独立计算且不包含绝对位置
        assertThat(tree.toString()).doesNotContain(VAULT.toString(), "secret.md", "private.txt", "pending", "conflicts", ".git"); // JSON不泄露内部正文位置
        call(get("/v1/spaces"), 401); // 默认空间列表仍要求JWT
        call(auth(get("/v1/vault/tree").param("space", "other")), 403); // 未配置逻辑空间不会被扩展
    } // 结束默认空间与原文验收

    @Test // 文档必须严格通过已有Markdown路径校验
    void documentRejectsTraversalHiddenInternalNonMarkdownAndOversizedFiles() throws Exception { // 非法路径统一返回权限拒绝
        for (String path : List.of("../outside.md", "notes/../../outside.md", "/readme.md", "C:/readme.md", "notes\\note.md", ".secret.md", ".hidden/secret.md", ".git/secret.md", "pending/secret.md", "conflicts/secret.md", "private.txt", "notes//note.md")) { // 覆盖跨平台路径与内部目录攻击
            call(auth(get("/v1/vault/document").param("space", "personal").param("path", path)), 403); // 不回显任意原始路径
        } // 结束拒绝路径矩阵
        call(auth(get("/v1/vault/document").param("path", "missing.md")), 404); // 合法相对路径缺失具有四百零四语义
        Path oversized = SPACE.resolve("oversized.md"); // 只创建当前测试独有的大文件
        Files.write(oversized, new byte[2 * 1024 * 1024 + 1]); // 超过二MiB一字节仍必须拒绝
        try { // 无论断言成功与否都清理本用例夹具
            call(auth(get("/v1/vault/document").param("path", "oversized.md")), 413); // 不接受截断正文
        } finally { // 删除目标是本用例明确创建的固定绝对路径
            Files.deleteIfExists(oversized); // 不遍历或清理其他目录
        } // 结束超限文件清理
    } // 结束路径与读取上限验收

    @Test // 目录内链接即使指向同一空间也完全拒绝
    void visibleSymlinksAreRejectedWithoutFollowingTheirTargets() throws Exception { // 不支持无特权链接的平台仅跳过本用例
        Path link = SPACE.resolve("alias.md"); // 此链接目标位于授权空间内仍不允许
        try { // 不请求系统权限或使用特权创建方式
            Files.createSymbolicLink(link, SPACE.resolve("readme.md")); // 检查真实符号链接而非伪造mock属性
        } catch (IOException | UnsupportedOperationException | SecurityException error) { // Windows可能禁用无特权符号链接
            assumeTrue(false, "当前平台不支持无权限符号链接测试"); // 不扩大测试执行权限
            return; // 假设跳过之后不继续依赖链接夹具
        } // 结束平台链接能力检查
        try { // 两个只读入口都必须失败关闭
            call(auth(get("/v1/vault/document").param("path", "alias.md")), 403); // 文档不能通过链接读取同空间原文
            call(auth(get("/v1/vault/tree")), 403); // 目录树不能跟随或暴露可见链接
        } finally { // 只删除本用例创建的链接本身
            Files.deleteIfExists(link); // 不读取或删除链接目标
        } // 结束链接夹具清理
    } // 结束链接禁止验收

    @Test // 任意权限档位的Key都不具有管理能力
    void readAndWriteKeysCannotBrowseVaultOrManageTasks() throws Exception { // Key必须由真实JWT接口创建
        for (String scope : List.of("read", "write")) { // 读写Key分别检查而非只测试无效凭证
            String key = call(auth(post("/v1/api-keys").contentType("application/json").content(json.writeValueAsBytes(Map.of("scope", scope, "space", "personal")))), 201).path("key").asText(); // 得到数据库实际有效Key
            for (String path : List.of("/v1/spaces", "/v1/vault/tree", "/v1/ops/tasks", "/v1/ops/tasks/unknown")) { // 管理路由与目录树仍应拒绝
                call(get(path).header("X-API-Key", key), 403); // 认证有效但路由不在Key白名单
            } // 结束管理读取拒绝检查
            call(get("/v1/vault/document").param("path", "readme.md").header("X-API-Key", key), 200); // 读权限可读取绑定空间整篇正文
            call(post("/v1/ops/reindex").header("X-API-Key", key).contentType("application/json").content("{\"space\":\"personal\"}"), 403); // write Key也不能创建运维任务
        } // 结束两档Key检查
        assertThat(CAPTURED).isEmpty(); // 被拒绝的管理请求不会访问内部服务
    } // 结束Key管理边界验收

    @Test // 标准Filter必须在JWT拦截器之前处理桌面预检
    void corsPreflightNeedsNoTokenAndUnknownOriginGetsNoAllowOrigin() throws Exception { // 预检请求不携带JWT或Key
        for (String origin : List.of("http://tauri.localhost", "tauri://localhost", "http://127.0.0.1:1430", "http://localhost:1430")) { // 验证全部默认桌面源
            MvcResult result = mvc.perform(options("/v1/ops/reindex").header("Origin", origin).header("Access-Control-Request-Method", "POST").header("Access-Control-Request-Headers", "Authorization,Content-Type,X-API-Key")).andReturn(); // 真实Filter直接完成合法预检
            assertThat(result.getResponse().getStatus()).isEqualTo(200); // 不会进入需要JWT的控制器
            assertThat(result.getResponse().getHeader("Access-Control-Allow-Origin")).isEqualTo(origin); // 精确返回请求匹配的源
            assertThat(result.getResponse().getHeader("Access-Control-Allow-Methods")).contains("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"); // 方法与明确白名单一致
            assertThat(result.getResponse().getHeader("Access-Control-Allow-Headers")).containsIgnoringCase("Authorization").containsIgnoringCase("Content-Type").containsIgnoringCase("X-API-Key"); // 所需认证头被允许
            assertThat(result.getResponse().getHeader("Access-Control-Max-Age")).isEqualTo("600"); // 合法预检只缓存十分钟
            assertThat(result.getResponse().getHeader("Access-Control-Allow-Credentials")).isNull(); // 不开放跨站Cookie凭证
        } // 结束默认来源矩阵
        MvcResult denied = mvc.perform(options("/v1/ops/reindex").header("Origin", "https://unknown.example").header("Access-Control-Request-Method", "POST")).andReturn(); // 未配置远程源没有跨域权限
        assertThat(denied.getResponse().getStatus()).isEqualTo(403); // 标准CorsFilter返回四百零三
        assertThat(denied.getResponse().getHeader("Access-Control-Allow-Origin")).isNull(); // 未知来源绝不返回允许源头
        MvcResult actual = mvc.perform(auth(get("/v1/spaces")).header("Origin", "http://tauri.localhost")).andReturn(); // 实际合法跨域读取同样带公开头
        assertThat(actual.getResponse().getStatus()).isEqualTo(200); // 认证后的实际请求允许成功
        assertThat(actual.getResponse().getHeader("Access-Control-Expose-Headers")).contains("Retry-After"); // 前端能够读取限流重试提示
        assertThat(actual.getResponse().getHeader("Access-Control-Allow-Origin")).isEqualTo("http://tauri.localhost"); // 实际请求精确匹配源
        assertThat(new CorsConfig().corsFilter("https://app.example,http://localhost:1430")).isNotNull(); // 明确配置合法远程网页源可被接受
        for (String invalid : List.of("*", "https://*.example", "https://app.example/path", "https://user@app.example", "https://app.example?x=1", "tauri://remote", "null", "")) { // 不允许通配或非完整源配置
            assertThatThrownBy(() -> new CorsConfig().corsFilter(invalid)).isInstanceOf(IllegalStateException.class); // 无效配置不能静默扩大权限
        } // 结束源配置拒绝矩阵
    } // 结束跨域验收

    @Test // 完整与增量任务必须验证真实内部端点顺序和持久完成状态
    void reindexDefaultsToFullThenIncrementalAndTasksAreOwnerScoped() throws Exception { // 所有任务共享真实单线程执行器
        JsonNode accepted = call(auth(post("/v1/ops/reindex").contentType("application/json").content("{\"space\":\"personal\"}")), 202); // 省略full默认完整重建
        assertThat(accepted.path("status").asText()).isEqualTo("running"); // 接受响应不受后台快速完成影响
        String fullId = accepted.path("id").asText(); // 任务编号必须来自服务器
        assertThat(UUID.fromString(fullId).toString()).isEqualTo(fullId); // 编号具有规范UUID格式
        JsonNode full = finished(fullId, "done"); // 有界轮询真实任务HTTP状态
        assertThat(full.path("result")).isEqualTo(json.valueToTree(Map.of("reindex", Map.of("stage", "reindex", "count", 2), "sync", Map.of("stage", "sync", "count", 2)))); // 结果保存两个已完成阶段的真实JSON
        assertThat(CAPTURED.stream().map(Captured::path).toList()).containsExactly("/reindex", "/sync"); // 全文阶段严格先于向量同步
        assertInternalRequests(false); // 检查固定空间和内部认证头
        CAPTURED.clear(); // 前一任务已经持久done后再独立检查增量调用
        String incrementalId = call(auth(post("/v1/ops/reindex").contentType("application/json").content("{\"space\":\"personal\",\"full\":false}")), 202).path("id").asText(); // 显式false只触发增量
        JsonNode incremental = finished(incrementalId, "done"); // 等待实际持久终结状态
        assertThat(incremental.path("result")).isEqualTo(json.valueToTree(Map.of("stage", "incremental", "count", 2))); // 增量结果不伪造完整阶段外壳
        assertThat(CAPTURED.stream().map(Captured::path).toList()).containsExactly("/incremental"); // 不多调用全文重建或同步
        assertInternalRequests(true); // 增量请求明确开启向量对账
        JsonNode tasks = call(auth(get("/v1/ops/tasks")), 200); // 本人列表来自真实持久任务表
        assertThat(tasks.size()).isEqualTo(2); // 当前用户只能看见自己创建的两个任务
        List<String> ids = new ArrayList<>(); // 收集列表真实编号而不假定跨毫秒排序
        tasks.forEach(task -> ids.add(task.path("id").asText())); // 验证公共响应未丢失任何已接受任务
        assertThat(ids).containsExactlyInAnyOrder(fullId, incrementalId); // 本人列表完整且无其他用户任务
        String otherToken = loginToken("week-eight-other-" + UUID.randomUUID()); // 第二用户同样真实存在并持有有效JWT
        call(get("/v1/ops/tasks/" + fullId).header("Authorization", "Bearer " + otherToken), 404); // 其他用户编号不可被枚举
        assertThat(call(get("/v1/ops/tasks").header("Authorization", "Bearer " + otherToken), 200).size()).isZero(); // 列表也不能泄露其他owner历史
        call(auth(post("/v1/ops/reindex").contentType("application/json").content("{\"space\":\"other\"}")), 403); // 未知空间在接受任务之前被拒绝
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM index_task WHERE user_id=?", Integer.class, userId)).isEqualTo(2); // 授权失败不会留下伪running记录
    } // 结束索引路由与归属验收

    @Test // 上游失败必须成为可查询的持久错误并完全脱敏
    void upstreamFailurePersistsErrorAndKeepsCompletedStageWithoutSecrets() throws Exception { // 用第二阶段失败验证不误报完整成功
        failingPath = "/sync"; // 全文成功后向量同步失败
        String id = call(auth(post("/v1/ops/reindex").contentType("application/json").content("{\"space\":\"personal\",\"full\":true}")), 202).path("id").asText(); // 接受成功不等于执行成功
        JsonNode task = finished(id, "error"); // 必须读取到真实error终态
        assertThat(CAPTURED.stream().map(Captured::path).toList()).containsExactly("/reindex", "/sync"); // 失败仍保持完整任务阶段顺序
        assertThat(task.path("error").asText()).isEqualTo("索引能力服务暂不可用，请重试"); // 错误由服务固定映射而非上游原文
        assertThat(task.path("result")).isEqualTo(json.valueToTree(Map.of("reindex", Map.of("stage", "reindex", "count", 2)))); // 保留已成功阶段而不伪造sync成功
        assertThat(task.toString()).doesNotContain(INTERNAL_TOKEN, "UPSTREAM_SECRET", "127.0.0.1", VAULT.toString(), "Traceback"); // 任务接口不泄露内部地址凭证或栈信息
        assertThat(jdbc.queryForObject("SELECT error FROM index_task WHERE id=?", String.class, id)).isEqualTo(task.path("error").asText()); // 数据库同样只保存脱敏错误
    } // 结束失败状态与错误脱敏验收

    private void assertInternalRequests(boolean incremental) { // 验证真实内部请求而非控制器mock调用
        for (Captured captured : CAPTURED) { // 按实际HTTP证据逐条检查
            assertThat(captured.method()).isEqualTo("POST"); // 内部端点只能使用约定方法
            assertThat(captured.token()).isEqualTo(INTERNAL_TOKEN).isNotEqualTo(token); // 不把外部JWT传给能力服务
            assertThat(captured.body()).isEqualTo(json.valueToTree(incremental ? Map.of("space", "personal", "vector", true) : Map.of("space", "personal"))); // 所有调用必须固定到单个授权空间
        } // 结束内部请求检查
    } // 结束内部请求契约断言

    private JsonNode finished(String id, String expected) throws Exception { // 最多五十次短间隔等待唯一后台队列
        JsonNode task = null; // 保留最后一次真实状态用于失败定位
        for (int attempt = 0; attempt < 50; attempt++) { // 总等待预算最多约一秒而非无限忙轮询
            task = call(auth(get("/v1/ops/tasks/" + id)), 200); // HTTP读取绑定当前真实用户
            if (!"running".equals(task.path("status").asText())) { // 只在持久状态确实终结时停止等待
                break; // 避免任务已经完成仍固定休眠
            } // 结束状态终结判断
            Thread.sleep(20); // 后台SQLite与本机HTTP获得有限执行时间
        } // 结束有界状态轮询
        assertThat(task).isNotNull(); // 至少执行过一次真实HTTP查询
        assertThat(task.path("status").asText()).isEqualTo(expected); // 超时或错误终态明确导致测试失败
        assertThat(task.path("elapsedMs").asLong()).isGreaterThanOrEqualTo(0); // 公开耗时始终为非负毫秒
        assertThat(jdbc.queryForObject("SELECT status FROM index_task WHERE id=? AND user_id=?", String.class, id, userId)).isEqualTo(expected); // 不依赖内存Future宣称完成
        assertThat(task.path("space").asText()).isEqualTo("personal"); // 任务始终归属已授权单空间
        assertThat(task.has("userId")).isFalse(); // 公共任务字段不暴露内部用户编号
        return task; // 返回真实持久结果供具体阶段断言
    } // 结束真实终态等待

    private MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder request) { // 复用JWT请求准备简写
        return request.header("Authorization", "Bearer " + token); // 每次都通过实际拦截器验签
    } // 结束认证请求准备

    private JsonNode call(MockHttpServletRequestBuilder request, int status) throws Exception { // 同时验证HTTP和统一响应契约
        MvcResult result = mvc.perform(request).andReturn(); // 执行真实Filter与MVC流程
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(status); // 状态错误时保留响应帮助定位
        JsonNode envelope = json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)); // 精确解析中文响应
        if (status < 300) { // 成功状态必须具有统一业务成功码
            assertThat(envelope.path("code").asInt()).isZero(); // 防止HTTP成功但业务实际失败
        } // 结束成功外壳检查
        return envelope.path("data"); // 所有具体断言只关注稳定业务字段
    } // 结束HTTP请求辅助

    private static List<JsonNode> flatten(JsonNode nodes) { // 递归检查树内所有公开节点
        List<JsonNode> result = new ArrayList<>(); // 保持控制器返回的先序展示顺序
        for (JsonNode node : nodes) { // 子数组与根数组采用相同处理
            result.add(node); // 当前节点进入契约检查列表
            result.addAll(flatten(node.path("children"))); // 每层均检查而非只验证根节点
        } // 结束当前节点递归
        return result; // 返回实际响应中的所有节点
    } // 结束目录树展平

    private static String sha(byte[] content) throws Exception { // 独立验证SHA256而不复用被测摘要组件
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content)); // 摘要严格对应真实UTF八字节
    } // 结束独立摘要计算

    private static void respond(HttpExchange exchange) throws IOException { // 假内部服务不访问任何模型或真实记忆文件
        try (exchange) { // 每个请求完成后关闭网络资源
            String path = exchange.getRequestURI().getPath(); // 只使用服务器已解析的路径
            if (!List.of("/reindex", "/sync", "/incremental").contains(path)) { // 未预期端点永远不能伪装成功
                exchange.sendResponseHeaders(404, -1); // 固定不存在响应不泄露内部信息
                return; // 不捕获或处理任意外部路径
            } // 结束固定端点校验
            JsonNode body = INTERNAL_JSON.readTree(exchange.getRequestBody().readNBytes(4096)); // 测试请求正文同样设置有限读取量
            CAPTURED.add(new Captured(path, exchange.getRequestMethod(), exchange.getRequestHeaders().getFirst("X-Internal-Token"), body)); // 保存真实顺序和认证头证据
            boolean failure = path.equals(failingPath); // 测试精确控制某个阶段的上游故障
            byte[] response = INTERNAL_JSON.writeValueAsBytes(failure ? Map.of("error", "UPSTREAM_SECRET Traceback http://127.0.0.1/internal " + INTERNAL_TOKEN) : Map.of("stage", path.substring(1), "count", 2)); // 失败诱饵绝不能出现在任务响应或数据库
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8"); // 假服务遵守内部JSON协议
            exchange.sendResponseHeaders(failure ? 503 : 200, response.length); // 真正通过HTTP状态触发失败分类
            exchange.getResponseBody().write(response); // 网关必须解析真实网络字节而非返回mock对象
        } // 结束HTTP交换资源释放
    } // 结束假内部端点处理
} // 结束第八周真实Boot集成验收
