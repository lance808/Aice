package com.aice.gateway; // 使用应用根包启动真实上下文

import com.aice.gateway.auth.JwtUtil; // 真实 JWT 工具
import com.aice.gateway.db.UserMapper; // 真实用户存储
import com.fasterxml.jackson.databind.JsonNode; // 解析响应
import com.fasterxml.jackson.databind.ObjectMapper; // 构造请求
import java.nio.charset.StandardCharsets; // 读取响应与排除文件
import java.nio.file.Files; // 检查初始化产物
import java.nio.file.Path; // 测试路径
import java.util.UUID; // 独立标识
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
        "aice.jwt.secret=git-init-test-secret-more-than-32-bytes-long",
        "aice.bootstrap.username=admin",
        "aice.bootstrap.password=testpassword",
        "aice.spaces.personal=个人"
}) // 使用未初始化的空记忆树目录
@AutoConfigureMockMvc // 保留真实认证与异常处理
class GitInitIntegrationTest {
    private static final String RUN = UUID.randomUUID().toString(); // 本次唯一标识
    private static final Path DB = Path.of("target", "git-init-" + RUN + ".db").toAbsolutePath(); // 独立业务库
    private static final Path VAULT = Path.of("target", "git-init-vault-" + RUN).toAbsolutePath(); // 未初始化工作树
    private static final Path SSH = Path.of("target", "git-init-ssh-" + RUN).toAbsolutePath(); // 隔离密钥目录

    @DynamicPropertySource // 在容器启动前准备空目录
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        Files.createDirectories(DB.getParent());
        Files.createDirectories(VAULT.resolve("个人"));
        registry.add("aice.db.path", () -> DB.toString());
        registry.add("aice.vault.path", () -> VAULT.toString());
        registry.add("aice.git.ssh-dir", () -> SSH.toString());
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserMapper users;
    @Autowired JwtUtil jwt;

    @Test // 进程内直接验证空目录状态与初始化后的排除规则
    void initCreatesMainRepositoryAndLocalExcludes() throws Exception {
        String token = adminToken();
        JsonNode before = call(authorized(get("/v1/git/status"), token), 200).path("data");
        assertThat(before.path("initialized").asBoolean()).isFalse(); // 空目录按未初始化展示
        assertThat(before.path("branch").asText()).isEqualTo("未初始化");
        assertThat(before.path("files").size()).isZero();

        JsonNode after = call(authorized(post("/v1/git/init"), token).contentType("application/json").content("{}"), 200).path("data");
        assertThat(after.path("initialized").asBoolean()).isTrue();
        assertThat(after.path("branch").asText()).isEqualTo("main"); // 固定初始分支
        assertThat(Files.isDirectory(VAULT.resolve(".git"))).isTrue();
        String exclude = Files.readString(VAULT.resolve(".git").resolve("info").resolve("exclude"), StandardCharsets.UTF_8);
        assertThat(exclude).contains("pending/").contains("conflicts/").contains(".index/"); // 内部目录默认被忽略

        call(authorized(post("/v1/git/init"), token).contentType("application/json").content("{}"), 409); // 重复初始化拒绝
    }

    @Test // 初始化与普通 Git 路由一样只接受登录身份
    void initRequiresJwt() throws Exception {
        mvc.perform(post("/v1/git/init")).andExpect(status().isUnauthorized());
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
}
