package com.aice.gateway; // 使用真实随机端口应用上下文

import com.aice.gateway.auth.JwtUtil; // 真实 JWT 登录令牌
import com.aice.gateway.db.UserMapper; // 真实用户查询
import com.fasterxml.jackson.databind.JsonNode; // 响应解析
import com.fasterxml.jackson.databind.ObjectMapper; // JSON 解析
import java.nio.charset.StandardCharsets; // UTF-8 文本
import java.nio.file.Files; // 隔离仓库与凭据文件
import java.nio.file.Path; // 测试路径
import java.util.ArrayList; // Git 参数
import java.util.List; // 命令参数
import java.util.UUID; // 唯一标识
import java.util.concurrent.TimeUnit; // 命令超时
import org.junit.jupiter.api.Test; // 独立用例
import org.springframework.beans.factory.annotation.Autowired; // 注入组件
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc; // 真实拦截器
import org.springframework.boot.test.context.SpringBootTest; // 真实上下文
import org.springframework.test.context.DynamicPropertyRegistry; // 动态配置
import org.springframework.test.context.DynamicPropertySource; // 启动前准备
import org.springframework.test.web.servlet.MockMvc; // MockMvc
import org.springframework.test.web.servlet.MvcResult; // 原始响应
import static org.assertj.core.api.Assertions.assertThat; // 断言
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get; // 请求入口
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status; // 状态断言

@SpringBootTest(properties = {
        "aice.jwt.secret=git-credential-status-secret-more-than-32-bytes-long",
        "aice.bootstrap.username=admin",
        "aice.bootstrap.password=testpassword",
        "aice.spaces.personal=个人"
}) // 使用独立数据库、仓库与凭据文件
@AutoConfigureMockMvc // 保留真实认证与异常处理
class GitCredentialStatusIntegrationTest {
    private static final String RUN = UUID.randomUUID().toString(); // 本次唯一标识
    private static final Path DB = Path.of("target", "git-credential-status-" + RUN + ".db").toAbsolutePath(); // 独立业务库
    private static final Path VAULT = Path.of("target", "git-credential-status-vault-" + RUN).toAbsolutePath(); // 独立仓库
    private static final Path SSH = Path.of("target", "git-credential-status-ssh-" + RUN).toAbsolutePath(); // 隔离密钥目录
    private static final Path CREDENTIALS = Path.of("target", "git-credential-status-store-" + RUN + ".txt").toAbsolutePath(); // 本地 store 助手文件

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        Files.createDirectories(DB.getParent());
        Files.createDirectories(VAULT.resolve("个人"));
        git(VAULT, "init");
        git(VAULT, "config", "user.name", "Test");
        git(VAULT, "config", "user.email", "test@localhost");
        git(VAULT, "config", "--local", "credential.helper", "");
        git(VAULT, "config", "--local", "--add", "credential.helper", "store --file=" + CREDENTIALS.toString().replace('\\', '/'));
        git(VAULT, "remote", "add", "origin", "https://github.com/example/memory-vault.git");
        registry.add("aice.db.path", () -> DB.toString());
        registry.add("aice.vault.path", () -> VAULT.toString());
        registry.add("aice.git.ssh-dir", () -> SSH.toString());
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserMapper users;
    @Autowired JwtUtil jwt;

    @Test // 已保存的 HTTPS 凭据只返回是否存在与用户名，绝不回显密码
    void savedHttpsCredentialReportsUsernameWithoutPassword() throws Exception {
        String token = "Bearer " + jwt.createToken(users.findByUsername("admin").orElseThrow().id());
        JsonNode empty = call(token);
        assertThat(empty.path("https").path("helper").asText()).contains("store --file=");
        assertThat(empty.path("https").path("host").asText()).isEqualTo("github.com");
        assertThat(empty.path("https").path("saved").asBoolean()).isFalse();
        assertThat(empty.path("https").path("username").isNull()).isTrue();

        Files.writeString(CREDENTIALS, "https://octocat:unit-test-secret@github.com\n", StandardCharsets.UTF_8);
        MvcResult result = mvc.perform(get("/v1/git/credentials").header("Authorization", token)).andExpect(status().isOk()).andReturn();
        String raw = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode saved = json.readTree(raw).path("data").path("https");
        assertThat(saved.path("saved").asBoolean()).isTrue();
        assertThat(saved.path("username").asText()).isEqualTo("octocat");
        assertThat(saved.path("host").asText()).isEqualTo("github.com");
        assertThat(raw).doesNotContain("unit-test-secret"); // 密码只在内存中判断存在性

        Files.deleteIfExists(CREDENTIALS);
        JsonNode removed = call(token);
        assertThat(removed.path("https").path("saved").asBoolean()).isFalse();
        assertThat(removed.path("https").path("username").isNull()).isTrue();
    }

    private JsonNode call(String token) throws Exception {
        MvcResult result = mvc.perform(get("/v1/git/credentials").header("Authorization", token)).andExpect(status().isOk()).andReturn();
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    private static void git(Path directory, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-C", directory.toString()));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("git timeout");
        }
        if (process.exitValue() != 0) {
            throw new IllegalStateException("git failed: " + output);
        }
    }
}
