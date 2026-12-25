package com.aice.gateway; // 使用应用根包启动真实上下文

import com.aice.gateway.auth.JwtUtil; // 真实 JWT 工具
import com.aice.gateway.db.UserMapper; // 真实用户存储
import com.fasterxml.jackson.databind.JsonNode; // 解析响应
import com.fasterxml.jackson.databind.ObjectMapper; // 构造请求
import java.io.IOException; // 目录准备
import java.nio.charset.StandardCharsets; // 读取 Git 输出与响应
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
        "aice.jwt.secret=git-control-test-secret-more-than-32-bytes-long",
        "aice.bootstrap.username=admin",
        "aice.bootstrap.password=testpassword",
        "aice.spaces.personal=个人"
}) // 使用独立数据库与仓库
@AutoConfigureMockMvc // 保留真实认证与异常处理
class GitControlIntegrationTest {
    private static final String RUN = UUID.randomUUID().toString(); // 本次唯一标识
    private static final Path DB = Path.of("target", "git-control-" + RUN + ".db").toAbsolutePath(); // 独立业务库
    private static final Path VAULT = Path.of("target", "git-control-vault-" + RUN).toAbsolutePath(); // 独立工作树
    private static final Path REMOTE = Path.of("target", "git-control-remote-" + RUN + ".git").toAbsolutePath(); // 独立裸远程
    private static final Path SSH = Path.of("target", "git-control-ssh-" + RUN).toAbsolutePath(); // 隔离密钥目录

    @DynamicPropertySource // 在容器启动前准备真实 Git 仓库
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        Files.createDirectories(DB.getParent());
        Files.createDirectories(VAULT.resolve("个人"));
        Files.createDirectories(REMOTE);
        registry.add("aice.db.path", () -> DB.toString());
        registry.add("aice.vault.path", () -> VAULT.toString());
        registry.add("aice.git.ssh-dir", () -> SSH.toString());
        git(VAULT, "init");
        git(VAULT, "config", "user.name", "Test");
        git(VAULT, "config", "user.email", "test@localhost");
        Files.writeString(VAULT.resolve("readme.md"), "# 初始\n", StandardCharsets.UTF_8);
        git(VAULT, "add", "-A");
        git(VAULT, "commit", "-m", "init");
        git(REMOTE, "init", "--bare");
        git(VAULT, "remote", "add", "origin", REMOTE.toString());
        git(VAULT, "push", "-u", "origin", "HEAD");
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserMapper users;
    @Autowired JwtUtil jwt;

    @Test // 匿名与 API Key 都不能控制仓库
    void gitControlRequiresJwt() throws Exception {
        mvc.perform(get("/v1/git/status")).andExpect(status().isUnauthorized());
        String key = call(post("/v1/api-keys").header("Authorization", "Bearer " + adminToken())
                .contentType("application/json").content("{\"scope\":\"read\",\"space\":\"personal\"}"), 201)
                .path("data").path("key").asText();
        mvc.perform(get("/v1/git/status").header("X-API-Key", key)).andExpect(status().isForbidden());
        mvc.perform(post("/v1/git/commit").header("X-API-Key", key).contentType("application/json")
                .content("{\"message\":\"x\"}")).andExpect(status().isForbidden());
    }

    @Test // 状态、提交、空提交、推送、快进拉取与无 upstream
    void statusCommitPushPullFlow() throws Exception {
        String token = adminToken();
        JsonNode clean = call(authorized(get("/v1/git/status"), token), 200).path("data");
        assertThat(clean.path("dirty").asBoolean()).isFalse();
        assertThat(clean.path("upstream").asText()).isNotBlank();

        Path note = VAULT.resolve("个人").resolve("新增.md");
        Files.writeString(note, "# 新增\n\n内容\n", StandardCharsets.UTF_8);
        JsonNode dirty = call(authorized(get("/v1/git/status"), token), 200).path("data");
        assertThat(dirty.path("dirty").asBoolean()).isTrue();
        assertThat(dirty.toString()).contains("新增.md");

        JsonNode committed = call(authorized(post("/v1/git/commit"), token).contentType("application/json")
                .content(json.writeValueAsString(Map.of("message", "测试提交"))), 200).path("data");
        assertThat(committed.path("commit").asText()).hasSizeGreaterThan(8);
        assertThat(committed.path("dirty").asBoolean()).isFalse();

        call(authorized(post("/v1/git/commit"), token).contentType("application/json")
                .content(json.writeValueAsString(Map.of("message", "空提交"))), 409);
        call(authorized(post("/v1/git/commit"), token).contentType("application/json")
                .content("{\"message\":\"\"}"), 400);

        Files.writeString(note, "# 新增\n\n第二版\n", StandardCharsets.UTF_8);
        call(authorized(post("/v1/git/commit"), token).contentType("application/json")
                .content(json.writeValueAsString(Map.of("message", "第二版"))), 200);
        call(authorized(post("/v1/git/push"), token).contentType("application/json").content("{}"), 200);
        String head = git(VAULT, "rev-parse", "HEAD").strip();
        String branch = call(authorized(get("/v1/git/status"), token), 200).path("data").path("branch").asText();
        assertThat(git(REMOTE, "rev-parse", branch).strip()).isEqualTo(head); // 远程已收到提交

        call(authorized(post("/v1/git/pull"), token).contentType("application/json").content("{}"), 200);

        Files.writeString(note, "# 新增\n\n未提交\n", StandardCharsets.UTF_8);
        call(authorized(post("/v1/git/pull"), token).contentType("application/json").content("{}"), 409); // 脏工作区不能拉取
        git(VAULT, "checkout", "--", "个人/新增.md");
    }

    @Test // 多个远程、修改、测试连接、设置上游与删除
    void multipleRemotesCanBeManaged() throws Exception {
        String token = adminToken();
        String repo = REMOTE.toString();
        call(authorized(post("/v1/git/remote"), token).content(json.writeValueAsString(Map.of("name", "mirror", "url", repo))), 200);
        JsonNode listed = call(authorized(get("/v1/git/remote"), token), 200).path("data");
        assertThat(listed.path("remotes").toString()).contains("mirror").contains("origin");
        call(authorized(put("/v1/git/remote/mirror"), token).content(json.writeValueAsString(Map.of("url", repo))), 200);
        JsonNode tested = call(authorized(post("/v1/git/remote/mirror/test"), token).contentType("application/json").content("{}"), 200).path("data");
        assertThat(tested.path("ok").asBoolean()).isTrue();
        JsonNode upstream = call(authorized(post("/v1/git/upstream"), token).contentType("application/json")
                .content(json.writeValueAsString(Map.of("remote", "origin"))), 200).path("data");
        assertThat(upstream.path("upstream").asText()).contains("origin/");
        call(authorized(delete("/v1/git/remote/mirror"), token), 200);
        assertThat(call(authorized(get("/v1/git/remote"), token), 200).path("data").path("remotes").toString()).doesNotContain("mirror");
        call(authorized(post("/v1/git/remote"), token).contentType("application/json")
                .content(json.writeValueAsString(Map.of("name", "bad", "url", "https://user:secret@example.com/repo.git"))), 400);
        call(authorized(post("/v1/git/remote"), token).contentType("application/json")
                .content(json.writeValueAsString(Map.of("name", "-bad", "url", repo))), 400);
        call(authorized(post("/v1/git/remote"), token).contentType("application/json")
                .content(json.writeValueAsString(Map.of("name", "bad2", "url", "-evil"))), 400);
    }

    @Test // 变更列表最多返回有限条目且不包含凭据
    void statusIsBounded() throws Exception {
        JsonNode data = call(authorized(get("/v1/git/status"), adminToken()), 200).path("data");
        assertThat(data.path("files").isArray()).isTrue();
        assertThat(data.path("files").size()).isLessThanOrEqualTo(200);
        if (data.path("remote").isTextual()) {
            assertThat(data.path("remote").asText()).doesNotContain("@");
        }
    }

    @Test // 凭据状态与 SSH 密钥只暴露存在性和公钥
    void credentialsStatusAndSshKeyLifecycle() throws Exception {
        String token = adminToken();
        JsonNode status = call(authorized(get("/v1/git/credentials"), token), 200).path("data");
        assertThat(status.path("https").has("helper")).isTrue();
        assertThat(status.path("ssh").path("keyExists").asBoolean()).isFalse();

        JsonNode generated = call(authorized(post("/v1/git/credentials/ssh"), token)
                .contentType("application/json").content("{}"), 200).path("data");
        assertThat(generated.path("ssh").path("keyExists").asBoolean()).isTrue();
        assertThat(generated.path("ssh").path("configured").asBoolean()).isTrue(); // 只绑定本仓库
        assertThat(generated.path("ssh").path("publicKey").asText()).startsWith("ssh-ed25519 "); // 公钥可复制

        call(authorized(post("/v1/git/credentials/ssh"), token).contentType("application/json").content("{}"), 409); // 不静默覆盖

        JsonNode deleted = call(authorized(delete("/v1/git/credentials/ssh"), token), 200).path("data");
        assertThat(deleted.path("ssh").path("keyExists").asBoolean()).isFalse();
        assertThat(deleted.path("ssh").path("configured").asBoolean()).isFalse(); // 仓库级命令同时移除
    }

    @Test // HTTPS 凭据只接受安全的字段组合与 HTTPS 远程
    void httpsCredentialValidationRejectsUnsafeInput() throws Exception {
        String token = adminToken();
        call(authorized(post("/v1/git/credentials/https"), token).contentType("application/json")
                .content("{\"username\":\"\",\"password\":\"x\"}"), 400);
        call(authorized(post("/v1/git/credentials/https"), token).contentType("application/json")
                .content("{\"username\":\"user\",\"password\":\"line\\nbreak\"}"), 400);
        call(authorized(post("/v1/git/credentials/https"), token).contentType("application/json")
                .content(json.writeValueAsString(Map.of("remote", "origin", "username", "user", "password", "token"))), 400); // 本地远程不属于 HTTP(S)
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
