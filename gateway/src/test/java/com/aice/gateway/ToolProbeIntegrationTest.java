package com.aice.gateway; // 使用应用根包启动真实随机端口上下文

import com.aice.gateway.auth.JwtUtil; // 真实 JWT 签发
import com.aice.gateway.db.UserMapper; // 真实用户查询
import com.fasterxml.jackson.databind.JsonNode; // 响应解析
import com.fasterxml.jackson.databind.ObjectMapper; // 请求构造
import java.net.URI; // 实际随机端口
import java.net.http.HttpClient; // 真实回环调用
import java.net.http.HttpRequest; // 请求
import java.net.http.HttpResponse; // 响应
import java.nio.charset.StandardCharsets; // UTF-8 响应
import java.nio.file.Files; // 目录准备
import java.nio.file.Path; // 测试路径
import java.time.Duration; // 超时
import java.util.Map; // 请求字段
import java.util.UUID; // 唯一名称
import org.junit.jupiter.api.Test; // 独立用例
import org.springframework.beans.factory.annotation.Autowired; // 注入真实组件
import org.springframework.boot.test.context.SpringBootTest; // 启动真实服务器
import org.springframework.boot.test.web.server.LocalServerPort; // 随机端口
import org.springframework.test.context.DynamicPropertyRegistry; // 动态配置
import org.springframework.test.context.DynamicPropertySource; // 启动前准备
import static org.assertj.core.api.Assertions.assertThat; // 字段断言

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "aice.jwt.secret=tool-probe-test-secret-more-than-32-bytes-long",
        "aice.bootstrap.username=admin",
        "aice.bootstrap.password=testpassword",
        "aice.spaces.personal=个人"
}) // 使用独立数据库、记忆树与随机 Web 端口
class ToolProbeIntegrationTest {
    private static final String RUN = UUID.randomUUID().toString(); // 本次唯一标识
    private static final Path DB = Path.of("target", "tool-probe-" + RUN + ".db").toAbsolutePath(); // 独立业务库
    private static final Path VAULT = Path.of("target", "tool-probe-vault-" + RUN).toAbsolutePath(); // 独立记忆树

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        Files.createDirectories(DB.getParent());
        Files.createDirectories(VAULT.resolve("个人"));
        registry.add("aice.db.path", () -> DB.toString());
        registry.add("aice.vault.path", () -> VAULT.toString());
    }

    @Autowired ObjectMapper json;
    @Autowired UserMapper users;
    @Autowired JwtUtil jwt;
    @LocalServerPort int port;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @Test // 工具测试按钮完成真实 MCP initialize 与 tools/list，而非固定占位结果
    void mcpToolTestPerformsRealProbe() throws Exception {
        String token = "Bearer " + jwt.createToken(users.findByUsername("admin").orElseThrow().id());
        String created = send(post("/v1/tools", token, json.writeValueAsString(Map.of(
                "name", "probe-" + UUID.randomUUID(),
                "kind", "MCP",
                "caps", new String[]{"read"},
                "space", "personal"))), 200).body();
        String id = json.readTree(created).path("data").path("id").asText();
        JsonNode result = json.readTree(send(post("/v1/tools/" + id + "/test", token, "{}"), 200).body()).path("data");
        assertThat(result.path("ok").asBoolean()).isTrue();
        assertThat(result.path("probe").asText()).isEqualTo("mcp");
        assertThat(result.path("serverName").asText()).isEqualTo("aice-gateway");
        assertThat(result.path("toolCount").asInt()).isGreaterThanOrEqualTo(3);
        assertThat(result.path("tools").toString()).contains("aice_search");
    }

    private HttpRequest.Builder base(String path, String token) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", token)
                .header("Content-Type", "application/json");
    }

    private HttpRequest post(String path, String token, String body) {
        return base(path, token).POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
    }

    private HttpResponse<String> send(HttpRequest request, int expected) throws Exception {
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(response.statusCode()).isEqualTo(expected);
        return response;
    }
}
