package com.aice.gateway; // 使用应用根包加载真实网关上下文

import com.aice.gateway.auth.JwtUtil; // 为真实测试用户签发令牌
import com.aice.gateway.auth.PasswordService; // 生成测试用户密码哈希
import com.aice.gateway.db.UserMapper; // 创建与查询真实用户
import com.aice.gateway.ingest.IngestPaths; // 复用生产摘要算法做断言
import com.fasterxml.jackson.databind.JsonNode; // 解析统一响应与 MCP 结果
import com.fasterxml.jackson.databind.ObjectMapper; // 构造请求体
import java.io.IOException; // 声明测试目录准备异常
import java.nio.charset.StandardCharsets; // 按 UTF-8 读取中文响应
import java.nio.file.Files; // 创建隔离测试记忆树
import java.nio.file.Path; // 将测试产物限制在构建目录
import java.util.Map; // 构造请求数据
import java.util.UUID; // 生成独立标识
import org.junit.jupiter.api.Test; // 标记独立集成用例
import org.springframework.beans.factory.annotation.Autowired; // 注入应用真实组件
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc; // 启用真实拦截器链路
import org.springframework.boot.test.context.SpringBootTest; // 启动真实应用与 SQLite
import org.springframework.test.context.DynamicPropertyRegistry; // 注册本类测试配置
import org.springframework.test.context.DynamicPropertySource; // 在应用初始化前准备环境
import org.springframework.test.web.servlet.MockMvc; // 执行真实 MVC 请求
import org.springframework.test.web.servlet.MvcResult; // 保存原始响应
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder; // 复用请求构造器
import static org.assertj.core.api.Assertions.assertThat; // 集合与字段断言
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*; // HTTP 请求入口
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status; // 状态断言

@SpringBootTest(properties = {
        "aice.jwt.secret=ai-access-test-secret-more-than-32-bytes-long",
        "aice.bootstrap.username=admin",
        "aice.bootstrap.password=testpassword",
        "aice.spaces.personal=个人",
        "aice.spaces.other=其他",
        "aice.api-key.rate-limit.capacity=10",
        "aice.api-key.rate-limit.refill-per-second=5"
}) // 使用独立数据库、记忆树与测试凭证
@AutoConfigureMockMvc // 保留真实认证、授权与异常处理
class AiAccessIntegrationTest {
    private static final String RUN = UUID.randomUUID().toString(); // 本次容器唯一标识
    private static final Path DB = Path.of("target", "ai-access-" + RUN + ".db").toAbsolutePath(); // 独立业务库
    private static final Path VAULT = Path.of("target", "ai-access-vault-" + RUN).toAbsolutePath(); // 独立记忆树

    @DynamicPropertySource // 在组件初始化前准备目录与样例文档
    static void properties(DynamicPropertyRegistry registry) throws IOException {
        Files.createDirectories(DB.getParent()); // 确保数据库父目录存在
        Files.createDirectories(VAULT.resolve("个人")); // 个人空间目录
        Files.createDirectories(VAULT.resolve("其他")); // 第二个授权空间
        Files.createDirectories(VAULT.resolve("pending")); // 暂存正文目录
        Files.writeString(VAULT.resolve("个人").resolve("note.md"), "第一版正文\n", StandardCharsets.UTF_8); // 固定摘要样例
        registry.add("aice.db.path", () -> DB.toString()); // 隔离业务库
        registry.add("aice.vault.path", () -> VAULT.toString()); // 隔离记忆树
    }

    @Autowired MockMvc mvc; // 完整请求链路
    @Autowired ObjectMapper json; // 应用 JSON 配置
    @Autowired UserMapper users; // 真实用户存储
    @Autowired JwtUtil jwt; // 真实 JWT 工具
    @Autowired PasswordService passwords; // 真实密码散列

    @Test // 全部空间 Key 可以跨配置空间，单空间 Key 仍被隔离
    void allSpacesKeyCanCrossConfiguredSpaces() throws Exception {
        String token = adminToken();
        String all = createKey(token, "read", "*");
        assertThat(call(withKey(get("/v1/spaces/other/access"), all), 200).path("data").path("space").asText()).isEqualTo("other"); // 全部空间允许访问其他配置空间
        String single = createKey(token, "read", "personal");
        call(withKey(get("/v1/spaces/other/access"), single), 403); // 单空间 Key 不能跨空间
        call(withKey(get("/v1/spaces/personal/access"), single), 200); // 绑定空间仍然可用
    }

    @Test // 写入 Key 不能提交删除，显式 delete 能力才行
    void deleteRequiresExplicitCapability() throws Exception {
        JsonNode writer = createTool(adminToken(), "personal", new String[]{"read", "write"});
        String writeKey = writer.path("key").asText();
        call(withKey(post("/v1/ingest"), writeKey).content(json.writeValueAsString(Map.of(
                "clientId", "ai-access-test",
                "space", "personal",
                "targetPath", "AI/待删除.md",
                "content", "# 待删除\n\n候选内容\n",
                "operation", "DELETE"
        ))), 403); // 只有写能力不能删除
        JsonNode deleter = createTool(adminToken(), "personal", new String[]{"read", "delete"});
        call(withKey(post("/v1/ingest"), deleter.path("key").asText()).content(json.writeValueAsString(Map.of(
                "clientId", "ai-access-test",
                "space", "personal",
                "targetPath", "AI/待删除.md",
                "content", "# 待删除\n\n候选内容\n",
                "operation", "DELETE"
        ))), 201); // 显式删除能力可以提交候选
    }

    @Test // 结构化只读返回本人空间元数据，不接受跨空间与任意 SQL
    void structuredReadStaysScopedAndMasked() throws Exception {
        String writer = createTool(adminToken(), "personal", new String[]{"read", "write"}).path("key").asText();
        call(withKey(post("/v1/ingest"), writer).content(json.writeValueAsString(Map.of(
                "clientId", "ai-access-test",
                "space", "personal",
                "targetPath", "AI/数据.md",
                "content", "# 数据\n\n结构化只读样例\n"
        ))), 201); // 暂存后才有 doc 元数据
        String read = createKey(adminToken(), "read", "personal");
        JsonNode documents = call(withKey(get("/v1/data/documents").param("space", "personal"), read), 200).path("data");
        boolean found = false;
        for (JsonNode item : documents) {
            found |= "AI/数据.md".equals(item.path("path").asText()); // 只返回元数据
            assertThat(item.has("content")).isFalse();
        }
        assertThat(found).isTrue();
        JsonNode overview = call(withKey(get("/v1/data/overview").param("space", "personal"), read), 200).path("data");
        assertThat(overview.path("documents").asInt()).isPositive();
        call(withKey(get("/v1/data/documents").param("space", "other"), read), 403); // 单空间 Key 不能跨空间
        call(withKey(get("/v1/data/pending"), read), 200); // 只读 Key 可以查看自己的审批状态列表
    }

    @Test // MCP 暴露整篇正文读取
    void mcpCanReadWholeDocument() throws Exception {
        JsonNode tool = createTool(adminToken(), "personal", new String[]{"read"});
        JsonNode result = rpc(tool.path("key").asText(), "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"aice_get_document\",\"arguments\":{\"path\":\"note.md\"}}}");
        assertThat(result.path("result").path("isError").asBoolean()).isFalse();
        assertThat(result.path("result").path("content").get(0).path("text").asText()).contains("第一版正文");
    }

    @Test // 摘要端点返回 exists/hash 且不泄露正文，正文接口仍仅限 JWT
    void hashEndpointReturnsDigestWithoutContent() throws Exception {
        String read = createKey(adminToken(), "read", "personal");
        JsonNode existing = call(withKey(get("/v1/vault/hash").param("space", "personal").param("path", "note.md"), read), 200).path("data");
        assertThat(existing.path("exists").asBoolean()).isTrue();
        assertThat(existing.path("hash").asText()).isEqualTo(IngestPaths.hash("第一版正文\n")); // 与生产摘要算法一致
        assertThat(existing.has("content")).isFalse();
        JsonNode missing = call(withKey(get("/v1/vault/hash").param("space", "personal").param("path", "missing.md"), read), 200).path("data");
        assertThat(missing.path("exists").asBoolean()).isFalse();
        assertThat(missing.path("hash").isNull()).isTrue();
        call(withKey(get("/v1/vault/hash").param("space", "other").param("path", "note.md"), read), 403); // 不能跨空间读摘要
        JsonNode document = call(withKey(get("/v1/vault/document").param("space", "personal").param("path", "note.md"), read), 200).path("data");
        assertThat(document.path("content").asText()).isEqualTo("第一版正文\n"); // 读权限可以读取整篇正文
        call(withKey(get("/v1/vault/document").param("space", "other").param("path", "note.md"), read), 403); // 不能跨空间读正文
    }

    @Test // 外部 AI 只能看到同一把 Key 提交的脱敏状态
    void ingestStatusIsOwnedByKeyAndHidesContent() throws Exception {
        JsonNode tool = createTool(adminToken(), "personal", new String[]{"read", "write"});
        String key = tool.path("key").asText();
        JsonNode staged = call(withKey(post("/v1/ingest"), key).content(json.writeValueAsString(Map.of(
                "clientId", "ai-access-test",
                "space", "personal",
                "targetPath", "AI/接入.md",
                "content", "# 接入\n\n候选正文\n"
        ))), 201).path("data");
        String id = staged.path("id").asText();
        assertThat(staged.path("status").asText()).isEqualTo("STAGED");

        JsonNode detail = call(withKey(get("/v1/ingest/" + id), key), 200).path("data");
        assertThat(detail.path("status").asText()).isEqualTo("STAGED");
        assertThat(detail.has("beforeContent")).isFalse(); // 不能通过状态接口读到正文
        assertThat(detail.has("afterContent")).isFalse();
        assertThat(detail.has("diff")).isFalse();
        assertThat(call(withKey(get("/v1/ingest"), key), 200).path("data").size()).isPositive();

        JsonNode otherTool = createTool(adminToken(), "personal", new String[]{"read"});
        call(withKey(get("/v1/ingest/" + id), otherTool.path("key").asText()), 404); // 其他 Key 隐藏记录
        call(authorized(get("/v1/ingest/" + id), adminToken()), 200); // JWT 所有者仍可管理查询
    }

    @Test // MCP 端点匿名拒绝，Key 可以初始化、列举与调用只读工具
    void mcpRequiresAuthenticationAndExposesTools() throws Exception {
        call(post("/mcp").contentType("application/json").content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}"), 401);
        String key = createTool(adminToken(), "personal", new String[]{"read", "write"}).path("key").asText();

        JsonNode init = rpc(key, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}");
        assertThat(init.path("result").path("serverInfo").path("name").asText()).isEqualTo("aice-gateway");
        JsonNode listed = rpc(key, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
        boolean search = false;
        for (JsonNode tool : listed.path("result").path("tools")) {
            search |= "aice_search".equals(tool.path("name").asText()); // 暴露真实内建检索工具
        }
        assertThat(search).isTrue();

        JsonNode hash = rpc(key, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"aice_document_hash\",\"arguments\":{\"path\":\"note.md\"}}}");
        assertThat(hash.path("result").path("isError").asBoolean()).isFalse();
        assertThat(hash.path("result").path("content").get(0).path("text").asText()).contains(IngestPaths.hash("第一版正文\n"));

        mvc.perform(post("/mcp").header("X-API-Key", key).contentType("application/json")
                .content("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"))
                .andExpect(status().isAccepted()); // 通知不需要响应正文
    }

    @Test // 只提供 Authorization 的 MCP 客户端也能使用 Aice 工具令牌
    void mcpAcceptsBearerApiKeyOnlyOnRpcRoute() throws Exception {
        String key = createTool(adminToken(), "personal", new String[]{"read"}).path("key").asText();
        MvcResult result = mvc.perform(post("/mcp")
                        .header("Authorization", "Bearer " + key)
                        .contentType("application/json")
                        .content("{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"initialize\"}"))
                .andExpect(status().isOk()).andReturn();
        JsonNode init = json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(init.path("result").path("serverInfo").path("name").asText()).isEqualTo("aice-gateway");
        call(get("/v1/tools").header("Authorization", "Bearer " + key), 401); // 同一凭据不能进入管理接口
    }

    @Test // 未实现能力被拒绝，允许空间可以改为全部空间
    void unsupportedCapabilitiesAreRejectedAndSpaceCanBeWidened() throws Exception {
        String token = adminToken();
        call(authorized(post("/v1/tools"), token).content("{\"name\":\"bad\",\"kind\":\"MCP\",\"caps\":[\"sql\"],\"space\":\"personal\"}"), 400);
        JsonNode tool = createTool(token, "personal", new String[]{"read", "write"});
        String id = tool.path("id").asText();
        call(authorized(put("/v1/tools/" + id + "/capabilities"), token).content("{\"caps\":[\"read\"],\"rateLimitPerMin\":30,\"spaces\":[\"*\"]}"), 200);
        JsonNode listed = call(authorized(get("/v1/tools"), token), 200).path("data");
        JsonNode updated = null;
        for (JsonNode item : listed) {
            if (id.equals(item.path("id").asText())) updated = item;
        }
        assertThat(updated).isNotNull();
        assertThat(updated.path("space").asText()).isEqualTo("*"); // 桌面权限弹窗的全部空间
        assertThat(updated.path("rateLimitPerMin").asInt()).isEqualTo(30);
        call(withKey(get("/v1/spaces/other/access"), tool.path("key").asText()), 200); // 改成全部空间后立即允许其他空间
    }

    @Test // 工具令牌的每分钟配额真实生效
    void toolRateLimitUsesPerMinuteQuota() throws Exception {
        String token = adminToken();
        JsonNode tool = createTool(token, "personal", new String[]{"read"});
        String id = tool.path("id").asText();
        String key = tool.path("key").asText();
        call(authorized(put("/v1/tools/" + id + "/capabilities"), token).content("{\"caps\":[\"read\"],\"rateLimitPerMin\":2,\"spaces\":[\"personal\"]}"), 200);
        assertThat(call(withKey(get("/v1/spaces/personal/access"), key), 200)).isNotNull(); // 第一次消耗唯一令牌
        call(withKey(get("/v1/spaces/personal/access"), key), 429); // 每秒约 0.033 个令牌，第二次立即拒绝
    }

    private JsonNode rpc(String key, String body) throws Exception {
        MvcResult result = mvc.perform(post("/mcp").header("X-API-Key", key).contentType("application/json").content(body))
                .andExpect(status().isOk()).andReturn();
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private String adminToken() {
        return jwt.createToken(users.findByUsername("admin").orElseThrow().id()); // 真实预置用户
    }

    private String createKey(String token, String scope, String space) throws Exception {
        JsonNode response = call(authorized(post("/v1/api-keys"), token).content(json.writeValueAsString(Map.of("scope", scope, "space", space))), 201);
        return response.path("data").path("key").asText(); // 明文只在创建响应出现
    }

    private JsonNode createTool(String token, String space, String[] caps) throws Exception {
        JsonNode response = call(authorized(post("/v1/tools"), token).content(json.writeValueAsString(Map.of(
                "name", "ai-access-" + UUID.randomUUID(),
                "kind", "MCP",
                "endpoint", "mcp://local",
                "caps", caps,
                "space", space
        ))), 200);
        return response.path("data");
    }

    private MockHttpServletRequestBuilder authorized(MockHttpServletRequestBuilder request, String token) {
        return request.header("Authorization", "Bearer " + token).contentType("application/json");
    }

    private MockHttpServletRequestBuilder withKey(MockHttpServletRequestBuilder request, String key) {
        return request.header("X-API-Key", key).contentType("application/json");
    }

    private JsonNode call(MockHttpServletRequestBuilder request, int expectedStatus) throws Exception {
        MvcResult result = mvc.perform(request).andExpect(status().is(expectedStatus)).andReturn();
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }
}
