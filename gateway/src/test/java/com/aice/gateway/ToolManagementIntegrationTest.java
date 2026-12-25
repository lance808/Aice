package com.aice.gateway; // 使用真实随机端口应用根包启动上下文

import com.aice.gateway.auth.JwtUtil; // 真实 JWT 登录令牌
import com.aice.gateway.db.UserMapper; // 真实用户查询
import com.fasterxml.jackson.databind.JsonNode; // 响应解析
import com.fasterxml.jackson.databind.ObjectMapper; // 请求构造
import java.net.URI; // 实际随机端口地址
import java.net.http.HttpClient; // 真实回环 HTTP 调用
import java.net.http.HttpRequest; // 请求
import java.net.http.HttpResponse; // 响应
import java.nio.charset.StandardCharsets; // UTF-8 编码
import java.nio.file.Files; // 目录准备
import java.nio.file.Path; // 测试路径
import java.time.Duration; // 超时
import java.util.LinkedHashMap; // 稳定请求字段
import java.util.Map; // 请求体
import java.util.UUID; // 唯一名称
import org.junit.jupiter.api.Test; // 独立用例
import org.springframework.beans.factory.annotation.Autowired; // 注入真实组件
import org.springframework.boot.test.context.SpringBootTest; // 启动真实服务器
import org.springframework.boot.test.web.server.LocalServerPort; // 随机端口
import org.springframework.test.context.DynamicPropertyRegistry; // 动态配置
import org.springframework.test.context.DynamicPropertySource; // 启动前准备
import static org.assertj.core.api.Assertions.assertThat; // 字段断言

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "aice.jwt.secret=tool-management-test-secret-more-than-32-bytes-long",
        "aice.bootstrap.username=admin",
        "aice.bootstrap.password=testpassword",
        "aice.spaces.personal=个人"
}) // 使用独立数据库、记忆树与随机 Web 端口
class ToolManagementIntegrationTest {
    private static final String RUN = UUID.randomUUID().toString(); // 本次唯一标识
    private static final Path DB = Path.of("target", "tool-management-" + RUN + ".db").toAbsolutePath(); // 独立业务库
    private static final Path VAULT = Path.of("target", "tool-management-vault-" + RUN).toAbsolutePath(); // 独立记忆树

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

    @Test // 工具开关：跨域预检放行 PATCH，真实写库，暂停期间令牌不可调用，重新启用后恢复
    void toggleToolStatusThroughPatchAndPreflight() throws Exception {
        HttpResponse<String> preflight = send(HttpRequest.newBuilder(URI.create(url("/v1/tools/tool-example")))
                .header("Origin", "http://tauri.localhost")
                .header("Access-Control-Request-Method", "PATCH")
                .header("Access-Control-Request-Headers", "authorization,content-type")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build(), 200);
        assertThat(preflight.headers().firstValue("Access-Control-Allow-Methods").orElse("")).contains("PATCH");
        assertThat(preflight.headers().firstValue("Access-Control-Allow-Origin").orElse("")).isEqualTo("http://tauri.localhost");

        JsonNode created = createTool("toggle-" + UUID.randomUUID(), "read");
        String id = created.path("id").asText();
        String key = created.path("key").asText();

        HttpResponse<String> paused = send(jwtRequest("PATCH", "/v1/tools/" + id, Map.of("status", "paused")), 200);
        assertThat(json.readTree(paused.body()).path("data").path("status").asText()).isEqualTo("paused");
        assertThat(mcp(key, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}").statusCode()).isEqualTo(401); // 暂停后旧令牌立即失效

        HttpResponse<String> resumed = send(jwtRequest("PATCH", "/v1/tools/" + id, Map.of("status", "connected")), 200);
        assertThat(json.readTree(resumed.body()).path("data").path("status").asText()).isEqualTo("connected");
        HttpResponse<String> listed = mcp(key, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
        assertThat(listed.statusCode()).isEqualTo(200);
        assertThat(listed.body()).contains("aice_search");
    }

    @Test // 最近调用：真实 tools/call 写入记录，成功与失败均可见并按工具过滤
    void mcpToolCallsAreRecordedForRecentCalls() throws Exception {
        JsonNode created = createTool("calls-" + UUID.randomUUID(), "read");
        String id = created.path("id").asText();
        String key = created.path("key").asText();
        HttpResponse<String> ok = mcp(key, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"aice_document_hash\",\"arguments\":{\"path\":\"note.md\"}}}");
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(json.readTree(ok.body()).path("result").path("isError").asBoolean()).isFalse();

        JsonNode calls = json.readTree(send(jwtRequest("GET", "/v1/tools/calls?size=30", null), 200).body()).path("data");
        assertThat(calls.path("total").asInt()).isGreaterThanOrEqualTo(1);
        JsonNode latest = calls.path("items").get(0);
        assertThat(latest.path("tool").asText()).isEqualTo(created.path("name").asText());
        assertThat(latest.path("capability").asText()).isEqualTo("read");
        assertThat(latest.path("target").asText()).isEqualTo("note.md");
        assertThat(latest.path("result").asText()).isEqualTo("SUCCESS");
        assertThat(latest.has("durationMs")).isTrue();
        assertThat(latest.path("at").asText()).isNotBlank();

        JsonNode filtered = json.readTree(send(jwtRequest("GET", "/v1/tools/calls?toolId=" + id + "&size=30", null), 200).body()).path("data");
        assertThat(filtered.path("total").asInt()).isEqualTo(1);

        HttpResponse<String> failed = mcp(key, "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"aice_missing_tool\",\"arguments\":{}}}");
        assertThat(failed.statusCode()).isEqualTo(200);
        assertThat(json.readTree(failed.body()).path("result").path("isError").asBoolean()).isTrue();
        JsonNode after = json.readTree(send(jwtRequest("GET", "/v1/tools/calls?toolId=" + id + "&size=30", null), 200).body()).path("data");
        assertThat(after.path("items").get(0).path("result").asText()).isEqualTo("FAIL");

        JsonNode stats = json.readTree(send(jwtRequest("GET", "/v1/tools/stats", null), 200).body()).path("data");
        assertThat(stats.path("calls").asLong()).isGreaterThanOrEqualTo(2);
        assertThat(stats.path("tools").asLong()).isGreaterThanOrEqualTo(1);
    }

    @Test // 删除工具：立即吊销令牌，保留历史调用，同名工具可以重新创建
    void deleteToolRevokesTokenAndKeepsHistory() throws Exception {
        String name = "delete-" + UUID.randomUUID();
        JsonNode created = createTool(name, "read");
        String id = created.path("id").asText();
        String key = created.path("key").asText();
        assertThat(mcp(key, "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"aice_document_hash\",\"arguments\":{\"path\":\"gone.md\"}}}").statusCode()).isEqualTo(200);

        HttpResponse<String> removed = send(jwtRequest("DELETE", "/v1/tools/" + id, null), 200);
        assertThat(json.readTree(removed.body()).path("data").path("id").asText()).isEqualTo(id);
        JsonNode listed = json.readTree(send(jwtRequest("GET", "/v1/tools", null), 200).body()).path("data");
        for (JsonNode item : listed) {
            assertThat(item.path("id").asText()).isNotEqualTo(id);
        }
        assertThat(mcp(key, "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/list\"}").statusCode()).isEqualTo(401); // 删除后令牌立即失效

        JsonNode calls = json.readTree(send(jwtRequest("GET", "/v1/tools/calls?toolId=" + id + "&size=30", null), 200).body()).path("data");
        assertThat(calls.path("total").asInt()).isEqualTo(1);
        assertThat(calls.path("items").get(0).path("tool").asText()).isEqualTo("已删除工具");

        send(jwtRequest("DELETE", "/v1/tools/" + id, null), 404);
        createTool(name, "read"); // 删除后同名工具可以重新创建
    }

    private String url(String path) {
        return "http://127.0.0.1:" + port + path;
    }

    private HttpRequest jwtRequest(String method, String path, Object body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url(path)))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + jwt.createToken(users.findByUsername("admin").orElseThrow().id()));
        if (body == null) {
            return builder.method(method, HttpRequest.BodyPublishers.noBody()).build();
        }
        return builder.header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body), StandardCharsets.UTF_8)).build();
    }

    private JsonNode createTool(String name, String... caps) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("kind", "MCP");
        body.put("caps", caps);
        body.put("space", "personal");
        JsonNode response = json.readTree(send(jwtRequest("POST", "/v1/tools", body), 200).body());
        return response.path("data");
    }

    private HttpResponse<String> mcp(String key, String payload) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url("/mcp")))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .header("X-API-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8)).build();
        return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> send(HttpRequest request, int expected) throws Exception {
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(response.statusCode()).as("body: %s", response.body()).isEqualTo(expected);
        return response;
    }
}
