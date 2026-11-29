package com.aice.gateway.ops; // 概览、系统与设置接口
import com.aice.gateway.auth.UserContext; // 当前用户
import com.aice.gateway.common.ApiResponse; // 统一响应
import com.aice.gateway.common.HttpException; // 管理接口拒绝 Key
import jakarta.servlet.http.HttpServletRequest; // 请求身份
import java.util.List; // 列表
import java.util.Map; // 对象
import org.springframework.web.bind.annotation.GetMapping; // 查询
import org.springframework.web.bind.annotation.PostMapping; // 备份
import org.springframework.web.bind.annotation.PutMapping; // 保存设置
import org.springframework.web.bind.annotation.RequestBody; // 请求体
import org.springframework.web.bind.annotation.RequestParam; // 查询参数
import org.springframework.web.bind.annotation.RestController; // 控制器

@RestController // 概览与系统管理仅允许 JWT
public class SystemController {
    private final SystemService system;
    private final GitReadService git;

    public SystemController(SystemService system, GitReadService git) {
        this.system = system;
        this.git = git;
    }

    @GetMapping("/v1/dashboard/overview") // 概览 KPI/趋势/空间/存储/提交
    public ApiResponse<Map<String, Object>> overview(HttpServletRequest request,
            @RequestParam(defaultValue = "14") int days) {
        return ApiResponse.ok(system.overview(user(request), days));
    }

    @GetMapping("/v1/system/health") // 运行环境健康检查
    public ApiResponse<Map<String, Object>> health(HttpServletRequest request) {
        return ApiResponse.ok(system.health(user(request)));
    }

    @GetMapping("/v1/system/status") // 网关运行态
    public ApiResponse<Map<String, Object>> status(HttpServletRequest request) {
        return ApiResponse.ok(system.status(user(request)));
    }

    @GetMapping("/v1/system/logs") // 启动日志尾部
    public ApiResponse<Map<String, Object>> logs(HttpServletRequest request,
            @RequestParam(defaultValue = "20") int lines) {
        user(request);
        return ApiResponse.ok(system.logs(lines));
    }

    @GetMapping("/v1/system/storage") // 存储占用
    public ApiResponse<Map<String, Object>> storage(HttpServletRequest request) {
        user(request);
        return ApiResponse.ok(system.storage());
    }

    @GetMapping("/v1/system/info") // 版本与组件信息
    public ApiResponse<Map<String, Object>> info(HttpServletRequest request) {
        user(request);
        return ApiResponse.ok(system.info());
    }

    @PostMapping("/v1/system/backup") // SQLite 在线备份
    public ApiResponse<Map<String, Object>> backup(HttpServletRequest request) {
        return ApiResponse.ok(system.backup(user(request)));
    }

    @GetMapping("/v1/notifications") // 动态通知
    public ApiResponse<List<Map<String, Object>>> notifications(HttpServletRequest request) {
        return ApiResponse.ok(system.notifications(user(request)));
    }

    @GetMapping("/v1/settings") // 读取分组设置
    public ApiResponse<Map<String, Object>> settings(HttpServletRequest request) {
        user(request);
        return ApiResponse.ok(system.settings());
    }

    @PutMapping("/v1/settings") // 保存白名单设置项
    public ApiResponse<Map<String, Object>> saveSettings(HttpServletRequest request,
            @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.ok(system.saveSettings(user(request), body));
    }

    @GetMapping("/v1/commits/latest") // 最近提交
    public ApiResponse<Map<String, Object>> latestCommit(HttpServletRequest request) {
        user(request);
        return ApiResponse.ok(git.latest());
    }

    private static long user(HttpServletRequest request) {
        long userId = UserContext.currentId(request);
        if (UserContext.keyId(request) != null) {
            throw new HttpException(403, 40301, "该认证方式无权访问系统接口");
        }
        return userId;
    }
}