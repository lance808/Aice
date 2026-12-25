package com.aice.gateway; // 使用应用根包启动真实上下文

import com.aice.gateway.auth.JwtUtil; // 真实 JWT 工具
import com.aice.gateway.db.UserMapper; // 真实用户存储
import com.fasterxml.jackson.databind.JsonNode; // 响应解析
import com.fasterxml.jackson.databind.ObjectMapper; // 请求体序列化
import java.io.IOException; // 目录准备
import java.nio.charset.StandardCharsets; // Git 输出
import java.nio.file.Files; // 创建隔离仓库
import java.nio.file.Path; // 测试路径
import java.util.ArrayList; // 命令参数
import java.util.List; // 参数列表
import java.util.Map; // 请求体
import java.util.UUID; // 独立标识
import java.util.concurrent.TimeUnit; // Git 超时
import org.junit.jupiter.api.Test; // 独立用例
import org.springframework.beans.factory.annotation.Autowired; // 注入组件
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc; // 真实拦截器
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
        "aice.jwt.secret=delete-sync-test-secret-more-than-32-bytes-long",
        "aice.bootstrap.username=admin",
        "aice.bootstrap.password=testpassword",
        "aice.spaces.personal=个人",
        "aice.capability.base-url=http://127.0.0.1:1"
}) // 使用独立数据库、工作树与裸远程
@AutoConfigureMockMvc // 保留真实认证与异常处理
class DeleteSyncIntegrationTest {
    private static final String RUN = UUID.randomUUID().toString().substring(0, 8); // 本次唯一标识
    private static final Path DB = Path.of("target", "delete-sync-" + RUN + ".db").toAbsolutePath(); // 独立业务库
    private static final Path VAULT = Path.of("target", "delete-sync-vault-" + RUN).toAbsolutePath(); // 独立工作树
    private static final Path REMOTE = Path.of("target", "delete-sync-remote-" + RUN + ".git").toAbsolutePath(); // 独立裸远程

    @DynamicPropertySource // 在容器启动前准备真实 Git 仓库与远程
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
        Files.createDirectories(REMOTE);
        git(REMOTE, "init", "--bare");
        git(VAULT, "remote", "add", "origin", REMOTE.toString());
        git(VAULT, "push", "-u", "origin", "HEAD");
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserMapper users;
    @Autowired JwtUtil jwt;

    @Test // 删除文档后自动推送到云端；随后拉取不会把已删除的文档重建
    void deleteDocumentPushesToRemoteAndPullKeepsItDeleted() throws Exception {
        String token = adminToken();
        String folder = "待办" + RUN;
        String path = folder + "/删除我.md";
        JsonNode imported = call(authorized(post("/v1/documents/import"), token)
                .content(json.writeValueAsString(Map.of("space", "personal", "path", path,
                        "content", "---\nsummary: 待删除文档\ntags: [测试]\nlast_updated: 2026-12-23\n---\n\n# 待删除\n\n正文\n",
                        "message", "test"))), 200).path("data");
        String id = imported.path("id").asText();
        String beforeDelete = git(VAULT, "rev-parse", "HEAD").strip();

        JsonNode deleted = call(authorized(delete("/v1/documents/" + id), token), 200).path("data");
        assertThat(deleted.path("status").asText()).isEqualTo("DELETED");
        assertThat(deleted.path("syncStatus").asText()).isEqualTo("PUSHED");
        assertThat(deleted.path("pushed").asBoolean()).isTrue();
        assertThat(deleted.path("commitHash").asText()).isNotEqualTo(beforeDelete);
        assertThat(Files.exists(VAULT.resolve("个人").resolve(path))).isFalse();

        String localHead = git(VAULT, "rev-parse", "HEAD").strip();
        String branch = git(VAULT, "symbolic-ref", "--short", "HEAD").strip();
        assertThat(git(REMOTE, "rev-parse", "refs/heads/" + branch).strip()).isEqualTo(localHead); // 云端已有删除提交
        assertThat(git(REMOTE, "ls-tree", "-r", "--name-only", branch)).doesNotContain(path); // 云端文件已删除

        JsonNode pulled = call(authorized(post("/v1/git/pull"), token).contentType("application/json").content("{}"), 200).path("data");
        assertThat(pulled.path("pulled").asInt()).isZero(); // 已是最新，没有可快进的云端提交
        assertThat(Files.exists(VAULT.resolve("个人").resolve(path))).isFalse(); // 拉取后不再重建已删除文档
        assertThat(git(VAULT, "rev-parse", "HEAD").strip()).isEqualTo(localHead);
    }

    @Test // 删除目录会生成删除提交并推送云端；后续拉取不会恢复
    void deleteFolderCommitsPushesAndPullDoesNotRestore() throws Exception {
        String token = adminToken();
        String folder = "空目录" + RUN;
        call(authorized(post("/v1/vault/folder"), token).content(json.writeValueAsString(Map.of("space", "personal", "path", folder))), 200);
        call(authorized(post("/v1/git/commit"), token).content(json.writeValueAsString(Map.of("message", "准备目录"))), 200); // 把新建目录索引纳入版本控制
        call(authorized(post("/v1/git/push"), token).contentType("application/json").content("{}"), 200);
        Path target = VAULT.resolve("个人").resolve(folder);
        assertThat(Files.isDirectory(target)).isTrue();

        JsonNode deleted = call(authorized(delete("/v1/vault/folder").param("space", "personal").param("path", folder), token), 200).path("data");
        assertThat(deleted.path("deleted").asBoolean()).isTrue();
        assertThat(deleted.path("commitHash").asText()).isNotBlank();
        assertThat(deleted.path("syncStatus").asText()).isEqualTo("PUSHED");
        assertThat(Files.exists(target)).isFalse();
        String branch = git(VAULT, "symbolic-ref", "--short", "HEAD").strip();
        assertThat(git(REMOTE, "rev-parse", "refs/heads/" + branch).strip()).isEqualTo(git(VAULT, "rev-parse", "HEAD").strip());
        assertThat(git(REMOTE, "ls-tree", "-r", "--name-only", branch)).doesNotContain(folder + "/index.md");

        call(authorized(post("/v1/git/pull"), token).contentType("application/json").content("{}"), 200);
        assertThat(Files.exists(target)).isFalse(); // 拉取后空目录不重建
    }

    @Test // 删除空间会生成删除提交并推送云端；后续拉取不会恢复
    void deleteSpaceCommitsPushesAndPullDoesNotRestore() throws Exception {
        String token = adminToken();
        String space = "空空间" + RUN;
        call(authorized(post("/v1/spaces"), token).content(json.writeValueAsString(Map.of("name", space))), 200);
        call(authorized(post("/v1/git/commit"), token).content(json.writeValueAsString(Map.of("message", "准备空间"))), 200);
        call(authorized(post("/v1/git/push"), token).contentType("application/json").content("{}"), 200);
        Path directory = VAULT.resolve(space);
        assertThat(Files.isDirectory(directory)).isTrue();

        JsonNode deleted = call(authorized(delete("/v1/spaces/" + space).param("confirm", space), token), 200).path("data");
        assertThat(deleted.path("deleted").asBoolean()).isTrue();
        assertThat(deleted.path("commitHash").asText()).isNotBlank();
        assertThat(deleted.path("syncStatus").asText()).isEqualTo("PUSHED");
        assertThat(Files.exists(directory)).isFalse();
        String branch = git(VAULT, "symbolic-ref", "--short", "HEAD").strip();
        assertThat(git(REMOTE, "rev-parse", "refs/heads/" + branch).strip()).isEqualTo(git(VAULT, "rev-parse", "HEAD").strip());
        assertThat(git(REMOTE, "ls-tree", "-r", "--name-only", branch)).doesNotContain(space + "/index.md");

        call(authorized(post("/v1/git/pull"), token).contentType("application/json").content("{}"), 200);
        assertThat(Files.exists(directory)).isFalse(); // 拉取后空间不重建
    }

    private String adminToken() {
        return jwt.createToken(users.findByUsername("admin").orElseThrow().id());
    }

    private MockHttpServletRequestBuilder authorized(MockHttpServletRequestBuilder request, String token) {
        return request.header("Authorization", "Bearer " + token).contentType("application/json");
    }

    private JsonNode call(MockHttpServletRequestBuilder request, int expected) throws Exception {
        MvcResult result = mvc.perform(request).andExpect(status().is(expected)).andReturn();
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static String git(Path directory, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-C", directory.toString(), "-c", "core.quotePath=false"));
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
