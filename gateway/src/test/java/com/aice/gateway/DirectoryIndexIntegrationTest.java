package com.aice.gateway; // 应用根包启动真实上下文

import com.aice.gateway.auth.JwtUtil; // 真实 JWT
import com.aice.gateway.db.UserMapper; // 真实用户
import com.fasterxml.jackson.databind.JsonNode; // 响应解析
import com.fasterxml.jackson.databind.ObjectMapper; // 请求构造
import java.io.IOException; // 目录准备
import java.nio.charset.StandardCharsets; // Git 输出
import java.nio.file.Files; // 文件断言
import java.nio.file.Path; // 测试路径
import java.util.ArrayList; // 命令参数
import java.util.List; // 参数
import java.util.Map; // 请求体
import java.util.UUID; // 唯一标识
import java.util.concurrent.TimeUnit; // Git 超时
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
        "aice.jwt.secret=directory-index-test-secret-more-than-32-bytes",
        "aice.bootstrap.username=admin",
        "aice.bootstrap.password=testpassword",
        "aice.spaces.personal=个人",
        "aice.capability.base-url=http://127.0.0.1:1"
}) // 独立库与 Git 仓库
@AutoConfigureMockMvc
class DirectoryIndexIntegrationTest {
    private static final String RUN = UUID.randomUUID().toString().substring(0, 8);
    private static final Path DB = Path.of("target", "directory-index-" + RUN + ".db").toAbsolutePath();
    private static final Path VAULT = Path.of("target", "directory-index-vault-" + RUN).toAbsolutePath();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        Files.createDirectories(DB.getParent());
        Files.createDirectories(VAULT.resolve("个人"));
        registry.add("aice.db.path", () -> DB.toString());
        registry.add("aice.vault.path", () -> VAULT.toString());
        git(VAULT, "init");
        git(VAULT, "config", "user.name", "Test");
        git(VAULT, "config", "user.email", "test@localhost");
        Files.writeString(VAULT.resolve("readme.md"), "# 初始\n", StandardCharsets.UTF_8);
        git(VAULT, "add", "-A");
        git(VAULT, "commit", "-m", "init");
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserMapper users;
    @Autowired JwtUtil jwt;

    @Test // 新建目录自动生成索引，默认列表不展示、切换后展示
    void folderIndexIsGeneratedAndHiddenByDefault() throws Exception {
        String folder = "指南" + RUN;
        call(post("/v1/vault/folder").header("Authorization", bearer()).contentType("application/json")
                .content(json.writeValueAsString(Map.of("space", "personal", "path", folder))), 200);
        Path index = VAULT.resolve("个人").resolve(folder).resolve("index.md");
        assertThat(Files.exists(index)).isTrue();
        String content = Files.readString(index, StandardCharsets.UTF_8);
        assertThat(content).contains("<!-- auto-index -->");
        assertThat(content).contains("summary:").contains("last_updated:");
        JsonNode hidden = call(get("/v1/documents").param("size", "100").header("Authorization", bearer()), 200).path("data");
        assertThat(hidden.path("items").toString()).doesNotContain(folder + "/index.md");
        JsonNode shown = call(get("/v1/documents").param("size", "100").param("includeIndex", "true").header("Authorization", bearer()), 200).path("data");
        assertThat(shown.path("items").toString()).contains(folder + "/index.md");
    }

    @Test // 导入与删除文档后目录索引自动更新
    void importAndDeleteRefreshDirectoryIndex() throws Exception {
        String folder = "动态" + RUN;
        call(post("/v1/vault/folder").header("Authorization", bearer()).contentType("application/json")
                .content(json.writeValueAsString(Map.of("space", "personal", "path", folder))), 200);
        JsonNode imported = call(post("/v1/documents/import").header("Authorization", bearer()).contentType("application/json")
                .content(json.writeValueAsString(Map.of("space", "personal", "path", folder + "/a.md", "content", "---\nsummary: 甲摘要\ntags: []\nlast_updated: 2026-12-09\n---\n\n# A\n", "message", "test"))), 200).path("data");
        String index = Files.readString(VAULT.resolve("个人").resolve(folder).resolve("index.md"), StandardCharsets.UTF_8);
        assertThat(index).contains("甲摘要").contains("a.md");
        call(delete("/v1/documents/" + imported.path("id").asText()).header("Authorization", bearer()), 200);
        String after = Files.readString(VAULT.resolve("个人").resolve(folder).resolve("index.md"), StandardCharsets.UTF_8);
        assertThat(after).doesNotContain("a.md").doesNotContain("甲摘要");
    }

    @Test // 新建目录可带摘要，子目录进入父索引表且缺索引时自动补生成
    void folderSummaryAndSubdirectoriesAppearInParentIndex() throws Exception {
        String parent = "父" + RUN;
        String child = parent + "/子";
        call(post("/v1/vault/folder").header("Authorization", bearer()).contentType("application/json")
                .content(json.writeValueAsString(Map.of("space", "personal", "path", child, "summary", "子目录摘要"))), 200);
        String childIndex = Files.readString(VAULT.resolve("个人").resolve(parent).resolve("子").resolve("index.md"), StandardCharsets.UTF_8);
        assertThat(childIndex).contains("summary: 子目录摘要");
        String parentIndex = Files.readString(VAULT.resolve("个人").resolve(parent).resolve("index.md"), StandardCharsets.UTF_8);
        assertThat(parentIndex).contains("| 名称 | 摘要 | 最近更新 |").contains("| [子/](子/index.md) | 子目录摘要 |");

        String auto = "自动" + RUN;
        Files.createDirectories(VAULT.resolve("个人").resolve(auto).resolve("孙"));
        call(post("/v1/documents/import").header("Authorization", bearer()).contentType("application/json")
                .content(json.writeValueAsString(Map.of("space", "personal", "path", auto + "/a.md", "content", "# A\n", "message", "test"))), 200);
        assertThat(Files.exists(VAULT.resolve("个人").resolve(auto).resolve("孙").resolve("index.md"))).isTrue();
        assertThat(Files.readString(VAULT.resolve("个人").resolve(auto).resolve("index.md"), StandardCharsets.UTF_8)).contains("孙/");
    }

    @Test // 手写索引不会被自动覆盖
    void manualIndexIsPreserved() throws Exception {
        String folder = "手写" + RUN;
        Files.createDirectories(VAULT.resolve("个人").resolve(folder));
        Files.writeString(VAULT.resolve("个人").resolve(folder).resolve("index.md"), "# 手写索引\n\n保留我。\n", StandardCharsets.UTF_8);
        call(post("/v1/documents/import").header("Authorization", bearer()).contentType("application/json")
                .content(json.writeValueAsString(Map.of("space", "personal", "path", folder + "/b.md", "content", "# B\n", "message", "test"))), 200);
        String index = Files.readString(VAULT.resolve("个人").resolve(folder).resolve("index.md"), StandardCharsets.UTF_8);
        assertThat(index).isEqualTo("# 手写索引\n\n保留我。\n");
    }

    private String bearer() {
        return "Bearer " + jwt.createToken(users.findByUsername("admin").orElseThrow().id());
    }

    private JsonNode call(MockHttpServletRequestBuilder request, int expected) throws Exception {
        MvcResult result = mvc.perform(request).andExpect(status().is(expected)).andReturn();
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static String git(Path directory, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-C", directory.toString()));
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
