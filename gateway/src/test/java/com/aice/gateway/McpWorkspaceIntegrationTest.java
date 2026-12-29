package com.aice.gateway; // 验证按空间工具令牌、whoami 与只读目录枚举

import com.aice.gateway.auth.JwtUtil;
import com.aice.gateway.db.UserMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "aice.jwt.secret=mcp-workspace-test-secret-more-than-32-bytes",
        "aice.bootstrap.username=admin",
        "aice.bootstrap.password=testpassword",
        "aice.spaces.personal=个人",
        "aice.spaces.other=其他",
        "aice.api-key.rate-limit.capacity=1000",
        "aice.api-key.rate-limit.refill-per-second=1000",
        "aice.capability.base-url=http://127.0.0.1:1"
})
@AutoConfigureMockMvc
class McpWorkspaceIntegrationTest {
    private static final String RUN = UUID.randomUUID().toString().substring(0, 8);
    private static final Path DB = Path.of("target", "mcp-workspace-" + RUN + ".db").toAbsolutePath();
    private static final Path VAULT = Path.of("target", "mcp-workspace-vault-" + RUN).toAbsolutePath();
    private static final List<String> TOOL_NAMES = List.of("aice_whoami", "aice_search", "aice_list_tree",
            "aice_document_hash", "aice_get_document", "aice_ingest", "aice_ingest_status", "aice_boot");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws IOException {
        Files.createDirectories(DB.getParent());
        Files.createDirectories(VAULT.resolve("个人").resolve("指南"));
        Files.createDirectories(VAULT.resolve("其他"));
        registry.add("aice.db.path", () -> DB.toString());
        registry.add("aice.vault.path", () -> VAULT.toString());
        Files.writeString(VAULT.resolve("个人").resolve("note.md"), "# 根文档\n\n正文\n", StandardCharsets.UTF_8);
        Files.writeString(VAULT.resolve("个人").resolve("指南").resolve("index.md"),
                "---\nsummary: 指南摘要\ntags: [指南]\nlast_updated: 2026-12-20\n---\n\n# 指南\n", StandardCharsets.UTF_8);
        Files.writeString(VAULT.resolve("个人").resolve("指南").resolve("a.md"),
                "---\nsummary: 甲摘要\ntags: []\nlast_updated: 2026-12-19\n---\n\n# 甲标题\n\n正文\n", StandardCharsets.UTF_8);
        Files.writeString(VAULT.resolve("其他").resolve("note.md"), "# 其他文档\n", StandardCharsets.UTF_8);
        Files.writeString(VAULT.resolve("个人").resolve(".secret.md"), "# 隐藏\n", StandardCharsets.UTF_8);
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserMapper users;
    @Autowired JwtUtil jwt;

    @Test
    void whoamiAndSchemasDescribeSpaceBinding() throws Exception {
        String key = createLegacyTool("personal", List.of("read", "write", "delete")).path("key").asText();
        JsonNode listed = rpc(key, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}").path("result").path("tools");
        Map<String, JsonNode> byName = new LinkedHashMap<>();
        for (JsonNode tool : listed) {
            byName.put(tool.path("name").asText(), tool);
        }
        assertThat(byName.keySet()).containsExactlyInAnyOrderElementsOf(TOOL_NAMES);
        for (String name : List.of("aice_search", "aice_list_tree", "aice_document_hash", "aice_get_document", "aice_ingest")) {
            assertThat(byName.get(name).path("inputSchema").path("properties").has("space")).as("%s must expose space", name).isTrue();
        }
        assertThat(byName.get("aice_list_tree").path("inputSchema").path("properties").has("folder")).isTrue();
        assertThat(byName.get("aice_whoami").path("inputSchema").path("properties").size()).isZero();

        JsonNode who = payload(tool(key, "aice_whoami", Map.of()));
        assertThat(who.path("authType").asText()).isEqualTo("tool");
        assertThat(who.path("binding").path("space").asText()).isEqualTo("personal");
        assertThat(who.path("binding").path("scope").asText()).isEqualTo("write");
        assertThat(who.path("defaultSpace").asText()).isEqualTo("personal");
        assertThat(who.path("spaces")).hasSize(1);
        assertThat(who.path("spaces").get(0).path("id").asText()).isEqualTo("personal");
        assertThat(who.path("spaces").get(0).path("delete").asBoolean()).isTrue();

        JsonNode defaultRead = payload(tool(key, "aice_document_hash", Map.of("path", "note.md")));
        assertThat(defaultRead.path("space").asText()).isEqualTo("personal");
        assertThat(defaultRead.path("spaceSource").asText()).isEqualTo("binding");
        assertThat(defaultRead.path("exists").asBoolean()).isTrue();
        JsonNode denied = tool(key, "aice_list_tree", Map.of("space", "other"));
        assertThat(denied.path("isError").asBoolean()).isTrue();
        assertThat(denied.path("content").get(0).path("text").asText()).contains("绑定空间之外");
    }

    @Test
    void bootRuleIsReadableThroughMcpAndEditableOnlyByJwt() throws Exception {
        String key = createLegacyTool("personal", List.of("read")).path("key").asText();
        JsonNode listed = rpc(key, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}").path("result").path("tools");
        JsonNode bootTool = null;
        for (JsonNode candidate : listed) {
            if ("aice_boot".equals(candidate.path("name").asText())) {
                bootTool = candidate;
            }
        }
        assertThat(bootTool).isNotNull();
        assertThat(bootTool.path("inputSchema").path("properties").size()).isZero();

        JsonNode initial = payload(tool(key, "aice_boot", Map.of()));
        assertThat(initial.path("content").asText()).contains("Aice 规则");
        assertThat(initial.path("hash").asText()).hasSize(64);
        assertThat(initial.path("customized").asBoolean()).isFalse();

        String admin = adminToken();
        JsonNode listedAdmin = call(authorized(get("/v1/builtin-tools"), admin), 200).path("data");
        assertThat(listedAdmin.path("tools")).hasSize(8);
        assertThat(listedAdmin.path("bootRule").path("hash").asText()).isEqualTo(initial.path("hash").asText());

        String updated = "# 测试规则\n\n1. 只回答规则内的内容";
        JsonNode saved = call(authorized(put("/v1/builtin-tools/aice_boot/rule"), admin)
                .content(json.writeValueAsString(Map.of("content", updated + "\n"))), 200).path("data");
        assertThat(saved.path("content").asText()).isEqualTo(updated);
        assertThat(saved.path("customized").asBoolean()).isTrue();
        assertThat(saved.path("updatedAt").isNull()).isFalse();

        JsonNode after = payload(tool(key, "aice_boot", Map.of()));
        assertThat(after.path("content").asText()).isEqualTo(updated);
        assertThat(after.path("hash").asText()).isEqualTo(saved.path("hash").asText());

        call(authorized(put("/v1/builtin-tools/aice_boot/rule"), admin).content("{\"content\":\"   \"}"), 400);
        call(get("/v1/builtin-tools").header("X-API-Key", key), 403);
    }

    @Test
    void perSpacePermissionsLimitReadsWritesDeletesAndSurviveTokenRotation() throws Exception {
        String admin = adminToken();
        LinkedHashMap<String, Object> request = new LinkedHashMap<>();
        request.put("name", "multi-" + UUID.randomUUID());
        request.put("kind", "MCP");
        request.put("endpoint", "mcp://local");
        request.put("caps", List.of("read", "write", "delete"));
        request.put("rateLimitPerMin", 240);
        request.put("spacePermissions", List.of(
                Map.of("space", "personal", "caps", List.of("read", "delete")),
                Map.of("space", "other", "caps", List.of("write"))));
        JsonNode tool = call(authorized(post("/v1/tools"), admin).content(json.writeValueAsString(request)), 200).path("data");
        String id = tool.path("id").asText();
        String key = tool.path("key").asText();
        assertThat(tool.path("spacePermissions").findValuesAsText("space")).contains("personal", "other");

        JsonNode who = payload(tool(key, "aice_whoami", Map.of()));
        assertThat(who.path("binding").path("space").asText()).isEqualTo("*");
        JsonNode personal = space(who, "personal");
        JsonNode other = space(who, "other");
        assertThat(personal.path("read").asBoolean()).isTrue();
        assertThat(personal.path("write").asBoolean()).isTrue(); // 现有模型：删除是高危写入子集
        assertThat(personal.path("delete").asBoolean()).isTrue();
        assertThat(other.path("read").asBoolean()).isTrue(); // 写入隐含读取
        assertThat(other.path("write").asBoolean()).isTrue();
        assertThat(other.path("delete").asBoolean()).isFalse();

        JsonNode missing = tool(key, "aice_ingest", Map.of("targetPath", "隐式写入.md", "content", "# 不得落盘\n"));
        assertThat(missing.path("isError").asBoolean()).isTrue();
        assertThat(missing.path("content").get(0).path("text").asText()).contains("SPACE_REQUIRED");
        assertThat(Files.readString(VAULT.resolve("个人").resolve("note.md"))).contains("根文档"); // 未被隐式写入覆盖

        JsonNode stagedOther = payload(tool(key, "aice_ingest", Map.of("space", "other",
                "targetPath", "候选.md", "content", "# 其他候选\n\n待审批正文\n")));
        assertThat(stagedOther.path("space").asText()).isEqualTo("other");
        assertThat(stagedOther.path("spaceSource").asText()).isEqualTo("argument");
        assertThat(stagedOther.path("status").asText()).isEqualTo("STAGED");
        JsonNode detail = payload(tool(key, "aice_ingest_status", Map.of("space", "other", "id", stagedOther.path("id").asText())));
        assertThat(detail.path("space").asText()).isEqualTo("other");
        assertThat(detail.path("targetPath").asText()).isEqualTo("候选.md");

        JsonNode deleteOther = tool(key, "aice_ingest", Map.of("space", "other", "operation", "DELETE",
                "targetPath", "note.md", "baseHash", "x", "content", "# 删除候选\n"));
        assertThat(deleteOther.path("isError").asBoolean()).isTrue();
        assertThat(deleteOther.path("content").get(0).path("text").asText()).contains("无权访问");
        JsonNode stagedPersonal = payload(tool(key, "aice_ingest", Map.of("space", "personal",
                "targetPath", "候选.md", "content", "# 个人候选\n\n待审批正文\n")));
        assertThat(stagedPersonal.path("space").asText()).isEqualTo("personal");

        JsonNode rotated = call(authorized(post("/v1/tools/" + id + "/rotate-token"), admin), 200).path("data");
        String newKey = rotated.path("key").asText();
        assertThat(newKey).isNotBlank().isNotEqualTo(key);
        assertThat(mcpStatus(key, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}")).isEqualTo(401);
        JsonNode whoAfter = payload(tool(newKey, "aice_whoami", Map.of()));
        assertThat(space(whoAfter, "personal").path("delete").asBoolean()).isTrue();
        assertThat(space(whoAfter, "other").path("write").asBoolean()).isTrue();
        assertThat(tool(newKey, "aice_ingest", Map.of("targetPath", "x.md", "content", "# x\n")).path("isError").asBoolean()).isTrue();

        LinkedHashMap<String, Object> update = new LinkedHashMap<>();
        update.put("caps", List.of("read"));
        update.put("rateLimitPerMin", 120);
        update.put("spacePermissions", List.of(Map.of("space", "other", "caps", List.of("read"))));
        call(authorized(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/v1/tools/" + id + "/capabilities"), admin)
                .content(json.writeValueAsString(update)), 200);
        JsonNode afterUpdate = payload(tool(newKey, "aice_whoami", Map.of()));
        assertThat(afterUpdate.path("spaces")).hasSize(1);
        assertThat(afterUpdate.path("spaces").get(0).path("id").asText()).isEqualTo("other");
        assertThat(afterUpdate.path("spaces").get(0).path("write").asBoolean()).isFalse();
        JsonNode removedPersonal = tool(newKey, "aice_list_tree", Map.of("space", "personal"));
        assertThat(removedPersonal.path("isError").asBoolean()).isTrue();
    }

    @Test
    void listTreeIsReadOnlyScopedFilteredAndPaginated() throws Exception {
        String key = createLegacyTool("personal", List.of("read")).path("key").asText();
        JsonNode listed = payload(tool(key, "aice_list_tree", Map.of("depth", 1)));
        assertThat(listed.path("space").asText()).isEqualTo("personal");
        assertThat(listed.path("spaceSource").asText()).isEqualTo("binding");
        List<String> paths = new ArrayList<>();
        for (JsonNode entry : listed.path("entries")) {
            paths.add(entry.path("path").asText());
        }
        assertThat(paths).contains("note.md", "指南", "指南/a.md").doesNotContain("指南/index.md", ".secret.md", "其他/note.md");
        assertThat(paths).allMatch(path -> !path.startsWith("/") && !path.contains(":\\") && !path.contains(".."));
        JsonNode folder = find(listed.path("entries"), "指南");
        assertThat(folder.path("type").asText()).isEqualTo("folder");
        assertThat(folder.path("hasIndex").asBoolean()).isTrue();
        assertThat(folder.path("summary").asText()).isEqualTo("指南摘要");
        assertThat(folder.path("updatedAt").asText()).isEqualTo("2026-12-20");
        JsonNode file = find(listed.path("entries"), "指南/a.md");
        assertThat(file.path("type").asText()).isEqualTo("file");
        assertThat(file.path("title").asText()).isEqualTo("甲标题");
        assertThat(file.path("summary").asText()).isEqualTo("甲摘要");
        assertThat(file.path("sizeBytes").asLong()).isGreaterThan(0);
        assertThat(file.path("updatedAt").asText()).isEqualTo("2026-12-19");

        JsonNode withIndexes = payload(tool(key, "aice_list_tree", Map.of("folder", "指南", "depth", 0, "includeIndexes", true)));
        assertThat(withIndexes.path("entries").findValuesAsText("path")).contains("指南/index.md", "指南/a.md");
        JsonNode shallow = payload(tool(key, "aice_list_tree", Map.of("folder", "指南", "depth", 0)));
        assertThat(shallow.path("entries").findValuesAsText("path")).containsOnly("指南/a.md");
        JsonNode deniedFolder = tool(key, "aice_list_tree", Map.of("folder", "../其他"));
        assertThat(deniedFolder.path("isError").asBoolean()).isTrue();

        JsonNode first = payload(tool(key, "aice_list_tree", Map.of("depth", 1, "limit", 1)));
        assertThat(first.path("count").asInt()).isEqualTo(1);
        assertThat(first.path("truncated").asBoolean()).isTrue();
        String cursor = first.path("nextAfter").asText();
        assertThat(cursor).isEqualTo(first.path("entries").get(0).path("path").asText());
        JsonNode second = payload(tool(key, "aice_list_tree", Map.of("depth", 1, "limit", 1, "after", cursor)));
        assertThat(second.path("entries").get(0).path("path").asText()).isNotEqualTo(cursor);
        assertThat(second.path("entries").get(0).path("path").asText()).isGreaterThan(cursor);
        JsonNode badDepth = tool(key, "aice_list_tree", Map.of("depth", 99));
        assertThat(badDepth.path("isError").asBoolean()).isTrue();
    }

    private static JsonNode space(JsonNode who, String id) {
        for (JsonNode item : who.path("spaces")) {
            if (id.equals(item.path("id").asText())) {
                return item;
            }
        }
        throw new AssertionError("space not found: " + id);
    }

    private static JsonNode find(JsonNode entries, String path) {
        for (JsonNode entry : entries) {
            if (path.equals(entry.path("path").asText())) {
                return entry;
            }
        }
        throw new AssertionError("entry not found: " + path);
    }

    private String adminToken() {
        return jwt.createToken(users.findByUsername("admin").orElseThrow().id());
    }

    private JsonNode createLegacyTool(String space, List<String> caps) throws Exception {
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("name", "mcp-workspace-" + UUID.randomUUID());
        body.put("kind", "MCP");
        body.put("endpoint", "mcp://local");
        body.put("caps", caps);
        body.put("space", space);
        body.put("rateLimitPerMin", 120);
        return call(authorized(post("/v1/tools"), adminToken()).content(json.writeValueAsString(body)), 200).path("data");
    }

    private JsonNode tool(String key, String name, Map<String, Object> args) throws Exception {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", name);
        params.put("arguments", args);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jsonrpc", "2.0");
        body.put("id", 1);
        body.put("method", "tools/call");
        body.put("params", params);
        return rpc(key, json.writeValueAsString(body)).path("result");
    }

    private JsonNode payload(JsonNode result) throws Exception {
        assertThat(result.path("isError").asBoolean()).as("tool error: %s", result).isFalse();
        return json.readTree(result.path("content").get(0).path("text").asText());
    }

    private JsonNode rpc(String key, String content) throws Exception {
        MvcResult result = mvc.perform(post("/mcp").header("X-API-Key", key).contentType("application/json").content(content))
                .andExpect(status().isOk()).andReturn();
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private int mcpStatus(String key, String content) throws Exception {
        return mvc.perform(post("/mcp").header("X-API-Key", key).contentType("application/json").content(content)).andReturn().getResponse().getStatus();
    }

    private MockHttpServletRequestBuilder authorized(MockHttpServletRequestBuilder request, String token) {
        return request.header("Authorization", "Bearer " + token).contentType("application/json");
    }

    private JsonNode call(MockHttpServletRequestBuilder request, int expected) throws Exception {
        MvcResult result = mvc.perform(request).andExpect(status().is(expected)).andReturn();
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }
}
