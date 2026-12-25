package com.aice.gateway.ops; // 声明文档页 Git 控制接口

import com.aice.gateway.auth.UserContext; // 当前用户
import com.aice.gateway.common.ApiResponse; // 统一响应
import com.aice.gateway.common.HttpException; // 拒绝 Key
import jakarta.servlet.http.HttpServletRequest; // 请求身份
import java.util.List; // 提交列表
import java.util.Map; // 状态对象
import org.springframework.web.bind.annotation.DeleteMapping; // 删除远程
import org.springframework.web.bind.annotation.GetMapping; // 查询
import org.springframework.web.bind.annotation.PathVariable; // 远程名称
import org.springframework.web.bind.annotation.PostMapping; // 写操作
import org.springframework.web.bind.annotation.PutMapping; // 修改远程地址
import org.springframework.web.bind.annotation.RequestBody; // 请求体
import org.springframework.web.bind.annotation.RequestParam; // 条数
import org.springframework.web.bind.annotation.RestController; // 控制器

@RestController // 仅 JWT 可控制仓库写操作
public class GitController {
    private final GitControlService git; // 固定命令服务
    private final GitCredentialService credentials; // 推送凭据与 SSH 密钥服务

    public GitController(GitControlService git, GitCredentialService credentials) {
        this.git = git;
        this.credentials = credentials;
    }

    @GetMapping("/v1/git/status") // 分支、远程、ahead/behind 与工作区变更
    public ApiResponse<Map<String, Object>> status(HttpServletRequest request) {
        user(request);
        return ApiResponse.ok(git.status());
    }

    @GetMapping("/v1/git/log") // 最近提交
    public ApiResponse<List<Map<String, Object>>> log(HttpServletRequest request,
            @RequestParam(defaultValue = "10") int limit) {
        user(request);
        return ApiResponse.ok(git.log(limit));
    }

    @PostMapping("/v1/git/commit") // 提交全部工作区变更
    public ApiResponse<Map<String, Object>> commit(HttpServletRequest request,
            @RequestBody(required = false) CommitRequest body) {
        long userId = user(request);
        if (body == null) {
            throw new HttpException(400, 40001, "提交说明必填");
        }
        return ApiResponse.ok(git.commit(userId, body.message()));
    }

    @PostMapping("/v1/git/push") // 推送到当前 upstream
    public ApiResponse<Map<String, Object>> push(HttpServletRequest request) {
        return ApiResponse.ok(git.push(user(request)));
    }

    @PostMapping("/v1/git/pull") // 仅快进拉取
    public ApiResponse<Map<String, Object>> pull(HttpServletRequest request) {
        return ApiResponse.ok(git.pull(user(request)));
    }

    @GetMapping("/v1/git/remote") // 远程列表与当前上游状态
    public ApiResponse<Map<String, Object>> remotes(HttpServletRequest request) {
        user(request);
        return ApiResponse.ok(git.remoteStatus());
    }

    @PostMapping("/v1/git/remote") // 新增远程
    public ApiResponse<Map<String, Object>> addRemote(HttpServletRequest request,
            @RequestBody(required = false) RemoteRequest body) {
        long userId = user(request);
        if (body == null) {
            throw new HttpException(400, 40001, "name 与 url 必填");
        }
        return ApiResponse.ok(git.addRemote(userId, body.name(), body.url()));
    }

    @PutMapping("/v1/git/remote/{name}") // 修改远程地址
    public ApiResponse<Map<String, Object>> updateRemote(HttpServletRequest request, @PathVariable String name,
            @RequestBody(required = false) RemoteUrlRequest body) {
        long userId = user(request);
        if (body == null) {
            throw new HttpException(400, 40001, "url 必填");
        }
        return ApiResponse.ok(git.updateRemote(userId, name, body.url()));
    }

    @DeleteMapping("/v1/git/remote/{name}") // 删除远程
    public ApiResponse<Map<String, Object>> deleteRemote(HttpServletRequest request, @PathVariable String name) {
        return ApiResponse.ok(git.deleteRemote(user(request), name));
    }

    @PostMapping("/v1/git/remote/{name}/test") // 只读测试远程连接
    public ApiResponse<Map<String, Object>> testRemote(HttpServletRequest request, @PathVariable String name) {
        user(request);
        return ApiResponse.ok(git.testRemote(name));
    }

    @PostMapping("/v1/git/upstream") // 设置当前分支上游
    public ApiResponse<Map<String, Object>> setUpstream(HttpServletRequest request,
            @RequestBody(required = false) UpstreamRequest body) {
        long userId = user(request);
        if (body == null || body.remote() == null || body.remote().isBlank()) {
            throw new HttpException(400, 40001, "remote 必填");
        }
        return ApiResponse.ok(git.setUpstream(userId, body.remote(), body.branch()));
    }

    @PostMapping("/v1/git/init") // 只初始化已配置的记忆树目录
    public ApiResponse<Map<String, Object>> init(HttpServletRequest request) {
        long userId = user(request);
        return ApiResponse.ok(git.initRepository(userId));
    }

    @GetMapping("/v1/git/credentials") // 凭据助手与 SSH 密钥状态
    public ApiResponse<Map<String, Object>> credentialStatus(HttpServletRequest request) {
        user(request);
        return ApiResponse.ok(credentials.status());
    }

    @PostMapping("/v1/git/credentials/https") // 一次性交给系统 Git 助手
    public ApiResponse<Map<String, Object>> saveHttps(HttpServletRequest request,
            @RequestBody(required = false) HttpsCredentialRequest body) {
        long userId = user(request);
        if (body == null) {
            throw new HttpException(400, 40001, "username 与 password 必填");
        }
        return ApiResponse.ok(credentials.saveHttps(userId, body.remote(), body.username(), body.password()));
    }

    @PostMapping("/v1/git/credentials/https/revoke") // 请求系统助手清除
    public ApiResponse<Map<String, Object>> revokeHttps(HttpServletRequest request,
            @RequestBody(required = false) RevokeCredentialRequest body) {
        long userId = user(request);
        return ApiResponse.ok(credentials.revokeHttps(userId,
                body == null ? null : body.remote(), body == null ? null : body.username()));
    }

    @PostMapping("/v1/git/credentials/ssh") // 生成 ed25519 并只绑定本仓库
    public ApiResponse<Map<String, Object>> generateSsh(HttpServletRequest request) {
        long userId = user(request);
        return ApiResponse.ok(credentials.generateSsh(userId));
    }

    @DeleteMapping("/v1/git/credentials/ssh") // 删除本应用生成的密钥
    public ApiResponse<Map<String, Object>> deleteSsh(HttpServletRequest request) {
        long userId = user(request);
        return ApiResponse.ok(credentials.deleteSsh(userId));
    }

    public record RemoteRequest(String name, String url) {
    }

    public record RemoteUrlRequest(String url) {
    }

    public record UpstreamRequest(String remote, String branch) {
    }

    public record HttpsCredentialRequest(String remote, String username, String password) {
    }

    public record RevokeCredentialRequest(String remote, String username) {
    }

    public record CommitRequest(String message) {
    }

    private static long user(HttpServletRequest request) {
        long userId = UserContext.currentId(request);
        if (UserContext.keyId(request) != null) {
            throw new HttpException(403, 40301, "该认证方式无权控制 Git");
        }
        return userId;
    }
}
