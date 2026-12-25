package com.aice.gateway; // 使用应用根包启动真实上下文

import com.aice.gateway.auth.JwtUtil; // 真实 JWT
import com.aice.gateway.db.UserMapper; // 真实用户
import com.fasterxml.jackson.databind.JsonNode; // 响应解析
import com.fasterxml.jackson.databind.ObjectMapper; // 请求构造
import java.nio.charset.StandardCharsets; // 中文响应
import java.nio.file.Files; // 目录准备
import java.nio.file.Path; // 测试路径
import java.util.Map; // 请求体
import java.util.UUID; // 唯一名称
import org.junit.jupiter.api.Test; // 独立用例
import org.springframework.beans.factory.annotation.Autowired; // 注入
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc; // 真实链路
import org.springframework.boot.test.context.SpringBootTest; // 真实上下文
import org.springframework.test.context.DynamicPropertyRegistry; // 动态配置
import org.springframework.test.context.DynamicPropertySource; // 启动前准备
import org.springframework.test.web.servlet.MockMvc; // MockMvc
import org.springframework.test.web.servlet.MvcResult; // 原始响应
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder; // 请求构造
import static org.assertj.core.api.Assertions.assertThat; // 断言
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*; // 请求入口
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status; // 状态断言

@SpringBootTest(properties = {
        "aice.jwt.secret=tool-create-test-secret-more-than-32-bytes-long",
        "aice.bootstrap.username=admin",
        "aice.bootstrap.password=testpassword",
        "aice.spaces.personal=个人"
}) // 独立数据库与记忆树
@AutoConfigureMockMvc // 保留真实认证
class ToolCreateIntegrationTest {
    private static final String RUN = UUID.randomUUID().toString(); // 本次唯一标识
    private static final Path DB = Path.of("target", "tool-create-" + RUN + ".db").toAbsolutePath(); // 独立库
    private static final Path VAULT = Path.of("target", "tool-create-vault-" + RUN).toAbsolutePath(); // 独立树

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        Files.createDirectories(DB.getParent());
        Files.createDirectories(VAULT.resolve("个人"));
        registry.add("aice.db.path", () -> DB.toString());
        registry.add("aice.vault.path", () -> VAULT.toString());
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserMapper users;
    @Autowired JwtUtil jwt;

    @Test // MCP 工具默认端点、限流、令牌与配置信息
    void mcpToolGetsDefaultEndpointAndToken() throws Exception {
        String name = "mcp-" + UUID.randomUUID();
        JsonNode data = call(post("/v1/tools").header("Authorization", bearer())
                .contentType("application/json")
                .content(json.writeValueAsString(Map.of(
                        "name", name,
                        "kind", "MCP",
                        "caps", new String[]{"read", "write"},
                        "space", "personal",
                        "rateLimitPerMin", 30))), 200).path("data");
        assertThat(data.path("endpoint").asText()).isEqualTo("mcp://local"); // 不需要用户填外部地址
        assertThat(data.path("mcpEndpoint").asText()).endsWith("/mcp");
        assertThat(data.path("mcpHeader").asText()).isEqualTo("X-API-Key");
        assertThat(data.path("key").asText()).startsWith("ak_");
        assertThat(data.path("rateLimitPerMin").asInt()).isEqualTo(30);
        String raw = data.path("key").asText();
        JsonNode listed = call(get("/v1/tools").header("Authorization", bearer()), 200);
        assertThat(listed.path("data").toString()).doesNotContain(raw); // 列表不回显明文
    }

    @Test // 同名工具拒绝重复签发
    void duplicateToolNameIsRejected() throws Exception {
        String name = "dup-" + UUID.randomUUID();
        JsonNode body = json.valueToTree(Map.of("name", name, "kind", "MCP", "caps", new String[]{"read"}, "space", "personal"));
        call(post("/v1/tools").header("Authorization", bearer()).contentType("application/json").content(json.writeValueAsString(body)), 200);
        call(post("/v1/tools").header("Authorization", bearer()).contentType("application/json").content(json.writeValueAsString(body)), 409);
    }


    @Test // HTTP 端点必须是可用的 http(s) 地址且不能带凭据
    void httpEndpointIsValidated() throws Exception {
        String base = "http-" + UUID.randomUUID();
        call(post("/v1/tools").header("Authorization", bearer()).contentType("application/json")
                .content(json.writeValueAsString(Map.of("name", base, "kind", "HTTP", "endpoint", "ftp://example.com", "caps", new String[]{"read"}, "space", "personal"))), 400);
        call(post("/v1/tools").header("Authorization", bearer()).contentType("application/json")
                .content(json.writeValueAsString(Map.of("name", base, "kind", "HTTP", "endpoint", "http://user:pass@example.com", "caps", new String[]{"read"}, "space", "personal"))), 400);
        call(post("/v1/tools").header("Authorization", bearer()).contentType("application/json")
                .content(json.writeValueAsString(Map.of("name", base, "kind", "HTTP", "endpoint", "http://127.0.0.1:27123", "caps", new String[]{"read"}, "space", "personal"))), 200);
    }

    private String bearer() {
        return "Bearer " + jwt.createToken(users.findByUsername("admin").orElseThrow().id());
    }

    private JsonNode call(MockHttpServletRequestBuilder request, int expected) throws Exception {
        MvcResult result = mvc.perform(request).andExpect(status().is(expected)).andReturn();
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }
}
