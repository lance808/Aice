package com.aice.gateway.tool; // 工具接入接口
import com.aice.gateway.auth.UserContext; // 当前用户
import com.aice.gateway.common.ApiResponse; // 统一响应
import com.aice.gateway.common.HttpException; // 管理接口拒绝 Key
import jakarta.servlet.http.HttpServletRequest; // 请求身份
import java.util.LinkedHashMap; // 稳定响应字段
import java.util.List; // 列表
import java.util.Map; // 对象
import org.springframework.web.bind.annotation.GetMapping; // 查询
import org.springframework.web.bind.annotation.DeleteMapping; // 删除工具
import org.springframework.web.bind.annotation.PatchMapping; // 修改状态
import org.springframework.web.bind.annotation.PathVariable; // 工具编号
import org.springframework.web.bind.annotation.PostMapping; // 新增/测试/轮换
import org.springframework.web.bind.annotation.PutMapping; // 权限
import org.springframework.web.bind.annotation.RequestBody; // 请求体
import org.springframework.web.bind.annotation.RequestParam; // 查询参数
import org.springframework.web.bind.annotation.RestController; // 控制器

@RestController // 工具管理仅允许 JWT
public class ToolController {
    private final ToolService tools;
    private final BootRuleService rules;

    public ToolController(ToolService tools, BootRuleService rules) {
        this.tools = tools;
        this.rules = rules;
    }

    @GetMapping("/v1/tools") // 工具列表
    public ApiResponse<List<Map<String, Object>>> list(HttpServletRequest request) {
        return ApiResponse.ok(tools.list(user(request)));
    }

    @PostMapping("/v1/tools") // 新增工具并签发令牌
    public ApiResponse<Map<String, Object>> create(HttpServletRequest request,
            @RequestBody(required = false) Map<String, Object> body) {
        if (body == null) {
            throw new HttpException(400, 40001, "请求不能为空");
        }
        return ApiResponse.ok(tools.create(user(request), body));
    }

    @PatchMapping("/v1/tools/{id}") // 启用/暂停/编辑
    public ApiResponse<Map<String, Object>> patch(HttpServletRequest request, @PathVariable String id,
            @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.ok(tools.patch(user(request), id, body == null ? Map.of() : body));
    }

    @DeleteMapping("/v1/tools/{id}") // 永久删除工具并吊销其令牌
    public ApiResponse<Map<String, Object>> delete(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.ok(tools.delete(user(request), id));
    }

    @PutMapping("/v1/tools/{id}/capabilities") // 权限配置
    public ApiResponse<Map<String, Object>> capabilities(HttpServletRequest request, @PathVariable String id,
            @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.ok(tools.capabilities(user(request), id, body == null ? Map.of() : body));
    }

    @PostMapping("/v1/tools/{id}/test") // 测试连接
    public ApiResponse<Map<String, Object>> test(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.ok(tools.test(user(request), id));
    }

    @GetMapping("/v1/tools/calls") // 调用记录
    public ApiResponse<Map<String, Object>> calls(HttpServletRequest request,
            @RequestParam(required = false) String toolId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(tools.calls(user(request), toolId, page, size));
    }

    @GetMapping("/v1/tools/stats") // 近 24 小时统计
    public ApiResponse<Map<String, Object>> stats(HttpServletRequest request) {
        return ApiResponse.ok(tools.stats(user(request)));
    }

    @GetMapping("/v1/tools/endpoint") // MCP 端点
    public ApiResponse<Map<String, Object>> endpoint(HttpServletRequest request) {
        user(request);
        return ApiResponse.ok(tools.endpoint());
    }

    @GetMapping("/v1/tools/token") // 令牌掩码（永不回显明文）
    public ApiResponse<Map<String, Object>> token(HttpServletRequest request,
            @RequestParam(required = false) String toolId) {
        long userId = user(request);
        String id = toolId;
        if (id == null || id.isBlank()) {
            List<Map<String, Object>> list = tools.list(userId);
            if (list.isEmpty()) {
                throw new HttpException(404, 40401, "尚未接入工具");
            }
            id = String.valueOf(list.getFirst().get("id"));
        }
        return ApiResponse.ok(tools.token(userId, id));
    }

    @PostMapping("/v1/tools/{id}/rotate-token") // 重新签发令牌
    public ApiResponse<Map<String, Object>> rotate(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.ok(tools.rotate(user(request), id));
    }

    @GetMapping("/v1/builtin-tools") // 应用提供的内置工具与 aice_boot 规则文本
    public ApiResponse<Map<String, Object>> builtin(HttpServletRequest request) {
        user(request);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tools", McpToolCatalog.adminList());
        result.put("bootRule", rules.payload());
        return ApiResponse.ok(result);
    }

    @PutMapping("/v1/builtin-tools/aice_boot/rule") // 保存 aice_boot 返回给模型的规则文本
    public ApiResponse<Map<String, Object>> saveBootRule(HttpServletRequest request,
            @RequestBody(required = false) Map<String, Object> body) {
        long userId = user(request);
        Object raw = body == null ? null : body.get("content");
        if (!(raw instanceof String content)) {
            throw new HttpException(400, 40001, "规则文本不能为空");
        }
        return ApiResponse.ok(rules.save(userId, content));
    }

    private static long user(HttpServletRequest request) {
        long userId = UserContext.currentId(request);
        if (UserContext.keyId(request) != null) {
            throw new HttpException(403, 40301, "该认证方式无权管理工具");
        }
        return userId;
    }
}
