package com.aice.gateway; // 验证正文与自动维护索引同一次 Git 提交落盘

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
import java.util.concurrent.TimeUnit;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "aice.jwt.secret=index-commit-test-secret-more-than-32-bytes-long",
        "aice.bootstrap.username=admin",
        "aice.bootstrap.password=testpassword",
        "aice.spaces.personal=个人",
        "aice.capability.base-url=http://127.0.0.1:1"
})
@AutoConfigureMockMvc
class IndexCommitIntegrationTest {
    private static final Path TEMP;
    private static final Path DB;
    private static final Path VAULT;

    static {
        try {
            TEMP = Files.createTempDirectory("aice-index-commit-").toAbsolutePath();
        } catch (IOException error) {
            throw new ExceptionInInitializerError(error);
        }
        DB = TEMP.resolve("gateway.db");
        VAULT = TEMP.resolve("vault");
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        Files.createDirectories(VAULT.resolve("个人"));
        Files.writeString(VAULT.resolve(".gitignore"), "pending/\nconflicts/\n.index/\n", StandardCharsets.UTF_8);
        git("init");
        git("config", "user.name", "Aice Test");
        git("config", "user.email", "aice-test@localhost");
        git("config", "core.quotePath", "false");
        git("add", "--", ".gitignore");
        git("commit", "-m", "init");
        registry.add("aice.db.path", () -> DB.toString());
        registry.add("aice.vault.path", () -> VAULT.toString());
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserMapper users;
    @Autowired JwtUtil jwt;

    @Test
    void directImportAndDeleteCommitIndexesWithDocumentAndLeaveTreeClean() throws Exception {
        String folder = "提交索引" + UUID.randomUUID().toString().substring(0, 8);
        Files.createDirectories(VAULT.resolve("个人").resolve(folder));
        String target = folder + "/新文档.md";
        Map<String, Object> body = Map.of("space", "personal", "path", target,
                "content", "# 新文档\n\n正文内容\n", "message", "自动索引提交测试");
        JsonNode imported = call(authorize(post("/v1/documents/import")).content(json.writeValueAsString(body)), 200).path("data");
        String commit = imported.path("commitHash").asText();
        assertThat(git("show", "--pretty=", "--name-only", commit).trim().split("\\R"))
                .containsExactlyInAnyOrder("个人/" + target, "个人/" + folder + "/index.md", "个人/index.md");
        assertThat(git("status", "--porcelain=v1")).isBlank();
        Path folderIndex = VAULT.resolve("个人").resolve(folder).resolve("index.md");
        Path rootIndex = VAULT.resolve("个人").resolve("index.md");
        assertThat(Files.readString(folderIndex, StandardCharsets.UTF_8)).contains("新文档.md", "新文档");
        assertThat(Files.readString(rootIndex, StandardCharsets.UTF_8)).contains(folder + "/index.md");

        JsonNode deleted = call(authorize(delete("/v1/documents/" + imported.path("id").asText())), 200).path("data");
        assertThat(Files.exists(VAULT.resolve("个人").resolve(target))).isFalse();
        String deleteCommit = deleted.path("commitHash").asText();
        assertThat(deleteCommit).isNotEqualTo(commit);
        assertThat(git("show", "--pretty=", "--name-only", deleteCommit))
                .contains("个人/" + target, "个人/" + folder + "/index.md");
        assertThat(git("status", "--porcelain=v1")).isBlank();
        assertThat(Files.readString(folderIndex, StandardCharsets.UTF_8)).doesNotContain("新文档.md", "新文档");
    }

    @Test
    void canonicalIndexRequiresFrontmatterForStageAndImport() throws Exception {
        String folder = "规范索引" + UUID.randomUUID().toString().substring(0, 8);
        String target = folder + "/index.md";
        LinkedHashMap<String, Object> invalid = new LinkedHashMap<>();
        invalid.put("clientId", "index-test");
        invalid.put("space", "personal");
        invalid.put("targetPath", target);
        invalid.put("baseHash", null);
        invalid.put("content", "# 没有导航元数据\n");
        invalid.put("reason", "索引校验");
        call(authorize(post("/v1/ingest")).content(json.writeValueAsString(invalid)), 400);
        Map<String, Object> directInvalid = Map.of("space", "personal", "path", target,
                "content", "# 没有导航元数据\n", "message", "索引校验");
        call(authorize(post("/v1/documents/import")).content(json.writeValueAsString(directInvalid)), 400);

        String valid = "---\nsummary: 规范索引\ntags: [目录]\nlast_updated: 2026-12-22\n---\n\n# 规范索引\n\n| 名称 | 摘要 | 最近更新 |\n| --- | --- | --- |\n";
        invalid.put("content", valid);
        call(authorize(post("/v1/ingest")).content(json.writeValueAsString(invalid)), 201);
    }

    @Test
    void failedDirectImportRestoresNewTargetAndGeneratedIndexFiles() throws Exception {
        String folder = "回滚索引" + UUID.randomUUID().toString().substring(0, 8);
        Files.createDirectories(VAULT.resolve("个人").resolve(folder));
        Path hook = VAULT.resolve(".git").resolve("hooks").resolve("pre-commit");
        Files.writeString(hook, "#!/bin/sh\nexit 1\n", StandardCharsets.UTF_8);
        hook.toFile().setExecutable(true);
        try {
            Path target = VAULT.resolve("个人").resolve(folder).resolve("失败.txt.md");
            Path folderIndex = VAULT.resolve("个人").resolve(folder).resolve("index.md");
            Path rootIndex = VAULT.resolve("个人").resolve("index.md");
            String originalRoot = Files.exists(rootIndex) ? Files.readString(rootIndex, StandardCharsets.UTF_8) : null;
            Map<String, Object> body = Map.of("space", "personal", "path", folder + "/失败.txt.md",
                    "content", "# 本次失败\n\n正文\n", "message", "回滚测试");
            call(authorize(post("/v1/documents/import")).content(json.writeValueAsString(body)), 500);
            assertThat(Files.exists(target)).isFalse();
            assertThat(Files.exists(folderIndex)).isFalse();
            if (originalRoot == null) {
                assertThat(Files.exists(rootIndex)).isFalse();
            } else {
                assertThat(Files.readString(rootIndex, StandardCharsets.UTF_8)).isEqualTo(originalRoot);
            }
            assertThat(git("diff", "--cached", "--name-only")).isBlank();
            assertThat(git("status", "--porcelain=v1")).isBlank();
        } finally {
            Files.deleteIfExists(hook);
            Files.deleteIfExists(VAULT.resolve("个人").resolve(folder).resolve("index.md"));
            Files.deleteIfExists(VAULT.resolve("个人").resolve(folder)); // 清掉本用例手动创建的隔离目录，避免影响其他用例的精确提交断言
        }
    }

    private String adminToken() {
        return jwt.createToken(users.findByUsername("admin").orElseThrow().id());
    }

    private MockHttpServletRequestBuilder authorize(MockHttpServletRequestBuilder request) {
        return request.header("Authorization", "Bearer " + adminToken()).contentType("application/json");
    }

    private JsonNode call(MockHttpServletRequestBuilder request, int expected) throws Exception {
        MvcResult result = mvc.perform(request).andExpect(status().is(expected)).andReturn();
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static String git(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-C", VAULT.toString()));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("git timeout");
        }
        if (process.exitValue() != 0) {
            throw new IOException("git failed: " + output);
        }
        return output;
    }
}
