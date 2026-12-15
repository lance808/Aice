package com.aice.gateway; // 应用根包启动真实上下文

import com.aice.gateway.auth.JwtUtil; // 真实 JWT
import com.aice.gateway.db.UserMapper; // 真实用户
import com.fasterxml.jackson.databind.JsonNode; // 响应解析
import com.fasterxml.jackson.databind.ObjectMapper; // 请求体
import java.nio.charset.StandardCharsets; // 响应编码
import java.nio.file.Files; // 目录准备
import java.nio.file.Path; // 测试路径
import java.util.Map; // 请求字段
import java.util.UUID; // 唯一名称
import org.junit.jupiter.api.Test; // 独立用例
import org.springframework.beans.factory.annotation.Autowired; // 注入
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc; // 真实链路
import org.springframework.boot.test.context.SpringBootTest; // 真实上下文
import org.springframework.jdbc.core.JdbcTemplate; // 元数据断言
import org.springframework.test.context.DynamicPropertyRegistry; // 动态配置
import org.springframework.test.context.DynamicPropertySource; // 启动前准备
import org.springframework.test.web.servlet.MockMvc; // MockMvc
import org.springframework.test.web.servlet.MvcResult; // 原始响应
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder; // 请求构造
import static org.assertj.core.api.Assertions.assertThat; // 断言
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*; // 请求入口
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status; // 状态断言

@SpringBootTest(properties = {
        "aice.jwt.secret=space-admin-test-secret-more-than-32-bytes-long",
        "aice.bootstrap.username=admin",
        "aice.bootstrap.password=testpassword",
        "aice.spaces.personal=个人",
        "aice.capability.base-url=http://127.0.0.1:1"
}) // 独立库与记忆树，内部能力指向不可达地址避免真实索引
@AutoConfigureMockMvc
class SpaceAdminIntegrationTest {
    private static final String RUN = UUID.randomUUID().toString().substring(0, 8);
    private static final Path DB = Path.of("target", "space-admin-" + RUN + ".db").toAbsolutePath();
    private static final Path VAULT = Path.of("target", "space-admin-vault-" + RUN).toAbsolutePath();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        Files.createDirectories(DB.getParent());
        Files.createDirectories(VAULT.resolve("个人"));
        Files.createDirectories(VAULT.resolve("空空间"));
        Files.createDirectories(VAULT.resolve("非空空间"));
        Files.writeString(VAULT.resolve("非空空间").resolve("note.md"), "# note\n", StandardCharsets.UTF_8);
        registry.add("aice.db.path", () -> DB.toString());
        registry.add("aice.vault.path", () -> VAULT.toString());
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserMapper users;
    @Autowired JwtUtil jwt;
    @Autowired JdbcTemplate jdbc;

    @Test // 发现型空间可改目录并级联元数据与工具绑定
    void renameDiscoveredSpaceCascades() throws Exception {
        String old = "学" + RUN;
        String next = "新" + RUN;
        call(post("/v1/spaces").header("Authorization", bearer())
                .contentType("application/json").content(json.writeValueAsString(Map.of("name", old))), 200); // 通过接口创建以立即失效发现缓存
        long user = users.findByUsername("admin").orElseThrow().id();
        jdbc.update("INSERT INTO doc(user_id,space,target_path,content_hash,status) VALUES(?,?,?,?,?)", user, old, "a.md", "hash", "STAGED");
        jdbc.update("INSERT INTO api_key(user_id,key_hash,prefix,scope,space,revoked) VALUES(?,?,?,?,?,0)", user, "hash-" + RUN, "ak_test", "read", old);
        JsonNode result = call(patch("/v1/spaces/" + old).header("Authorization", bearer())
                .contentType("application/json").content(json.writeValueAsString(Map.of("name", next))), 200).path("data");
        assertThat(result.path("restartRequired").asBoolean()).isFalse();
        assertThat(Files.isDirectory(VAULT.resolve(next))).isTrue();
        assertThat(Files.exists(VAULT.resolve(old))).isFalse();
        assertThat(jdbc.queryForObject("SELECT space FROM doc WHERE target_path='a.md'", String.class)).isEqualTo(next);
        assertThat(jdbc.queryForObject("SELECT space FROM api_key WHERE key_hash=?", String.class, "hash-" + RUN)).isEqualTo(next);
    }

    @Test // 配置型空间与重名空间拒绝重命名
    void renameRejectsConfiguredAndDuplicate() throws Exception {
        call(patch("/v1/spaces/personal").header("Authorization", bearer())
                .contentType("application/json").content(json.writeValueAsString(Map.of("name", "主空间"))), 400);
        call(patch("/v1/spaces/空空间").header("Authorization", bearer())
                .contentType("application/json").content(json.writeValueAsString(Map.of("name", "个人"))), 409);
    }

    @Test // 删除只允许空空间且必须精确确认
    void deleteRequiresEmptySpaceAndConfirmation() throws Exception {
        String empty = "临" + RUN;
        Files.createDirectories(VAULT.resolve(empty));
        call(delete("/v1/spaces/" + empty).param("confirm", "错误").header("Authorization", bearer()), 400);
        call(delete("/v1/spaces/" + empty).param("confirm", empty).header("Authorization", bearer()), 200);
        assertThat(Files.exists(VAULT.resolve(empty))).isFalse();
        call(delete("/v1/spaces/非空空间").param("confirm", "非空空间").header("Authorization", bearer()), 409);
        call(delete("/v1/spaces/personal").param("confirm", "personal").header("Authorization", bearer()), 400);
    }

    @Test // 仍被工具绑定的空间拒绝删除
    void deleteRejectsBoundSpace() throws Exception {
        String bound = "绑" + RUN;
        Files.createDirectories(VAULT.resolve(bound));
        long user = users.findByUsername("admin").orElseThrow().id();
        jdbc.update("INSERT INTO api_key(user_id,key_hash,prefix,scope,space,revoked) VALUES(?,?,?,?,?,0)", user, "bound-" + RUN, "ak_bind", "read", bound);
        call(delete("/v1/spaces/" + bound).param("confirm", bound).header("Authorization", bearer()), 409);
        assertThat(Files.isDirectory(VAULT.resolve(bound))).isTrue();
    }

    private String bearer() {
        return "Bearer " + jwt.createToken(users.findByUsername("admin").orElseThrow().id());
    }

    private JsonNode call(MockHttpServletRequestBuilder request, int expected) throws Exception {
        MvcResult result = mvc.perform(request).andExpect(status().is(expected)).andReturn();
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }
}
