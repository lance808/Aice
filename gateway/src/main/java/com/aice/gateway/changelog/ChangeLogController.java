package com.aice.gateway.changelog; // 变更日志与提交回滚接口
import com.aice.gateway.auth.UserContext; // 当前用户
import com.aice.gateway.common.ApiResponse; // 统一响应
import com.aice.gateway.common.HttpException; // 管理接口拒绝 Key
import com.aice.gateway.ops.GitReadService; // Git 回滚与日志
import jakarta.servlet.http.HttpServletRequest; // 请求身份
import java.util.Map; // 对象
import org.springframework.http.MediaType; // CSV 媒体类型
import org.springframework.http.ResponseEntity; // 自定义响应
import org.springframework.web.bind.annotation.GetMapping; // 查询
import org.springframework.web.bind.annotation.PathVariable; // 编号
import org.springframework.web.bind.annotation.PostMapping; // 回滚
import org.springframework.web.bind.annotation.RequestParam; // 查询参数
import org.springframework.web.bind.annotation.RestController; // 控制器

@RestController // 变更日志仅允许 JWT
public class ChangeLogController {
    private final ChangeLogService changes;
    private final GitReadService git;

    public ChangeLogController(ChangeLogService changes, GitReadService git) {
        this.changes = changes;
        this.git = git;
    }

    @GetMapping("/v1/changes") // 列表：来源/类型/时间/关键字/分页
    public ApiResponse<Map<String, Object>> list(HttpServletRequest request,
            @RequestParam(defaultValue = "all") String actor,
            @RequestParam(defaultValue = "all") String type,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(changes.list(user(request), actor, type, from, to, q, page, size));
    }

    @GetMapping("/v1/changes/stats") // 统计
    public ApiResponse<Map<String, Object>> stats(HttpServletRequest request,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        return ApiResponse.ok(changes.stats(user(request), from, to));
    }

    @GetMapping("/v1/changes/{id}") // 详情
    public ApiResponse<Map<String, Object>> get(HttpServletRequest request, @PathVariable long id) {
        return ApiResponse.ok(changes.get(user(request), id));
    }

    @GetMapping(value = "/v1/changes/export", produces = "text/csv;charset=UTF-8") // CSV 导出
    public ResponseEntity<String> export(HttpServletRequest request,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        String csv = changes.export(user(request), from, to);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .header("Content-Disposition", "attachment; filename=\"aice-changes.csv\"").body(csv);
    }

    @PostMapping("/v1/commits/{hash}/revert") // 生成补偿提交
    public ApiResponse<Map<String, Object>> revert(HttpServletRequest request, @PathVariable String hash) {
        long userId = user(request);
        String newHash = git.revert(hash);
        changes.record(userId, "HUMAN", "人工", "回滚提交", hash, "SUCCESS", newHash, ChangeLogService.TYPE_APPROVE, "生成补偿提交，不改写历史", null);
        return ApiResponse.ok(Map.of("commit", newHash, "reverted", hash));
    }

    private static long user(HttpServletRequest request) {
        long userId = UserContext.currentId(request);
        if (UserContext.keyId(request) != null) {
            throw new HttpException(403, 40301, "该认证方式无权访问变更日志");
        }
        return userId;
    }
}