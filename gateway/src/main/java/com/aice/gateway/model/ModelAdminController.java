package com.aice.gateway.model; // 模型管理接口
import com.aice.gateway.auth.UserContext; // 只从认证上下文读取用户
import com.aice.gateway.common.ApiResponse; // 统一响应外壳
import com.aice.gateway.common.HttpException; // 管理接口拒绝 Key
import jakarta.servlet.http.HttpServletRequest; // 读取请求身份
import java.util.List; // 返回模型列表
import java.util.Map; // 返回模型对象
import org.springframework.web.bind.annotation.DeleteMapping; // 删除非默认模型
import org.springframework.web.bind.annotation.GetMapping; // 查询模型
import org.springframework.web.bind.annotation.PathVariable; // 模型编号
import org.springframework.web.bind.annotation.PostMapping; // 新增/默认/测试
import org.springframework.web.bind.annotation.PutMapping; // 保存配置
import org.springframework.web.bind.annotation.RequestBody; // 接收配置
import org.springframework.web.bind.annotation.RestController; // 注册控制器

@RestController // 模型管理仅允许 JWT
public class ModelAdminController {
    private final ModelConfigService models;

    public ModelAdminController(ModelConfigService models) {
        this.models = models;
    }

    @GetMapping("/v1/models/manage") // 管理页完整配置
    public ApiResponse<List<Map<String, Object>>> manage(HttpServletRequest request) {
        return ApiResponse.ok(models.manage(user(request)));
    }

    @PostMapping("/v1/models") // 新增模型
    public ApiResponse<Map<String, Object>> create(HttpServletRequest request, @RequestBody(required = false) Map<String, Object> body) {
        if (body == null) {
            throw new HttpException(400, 40001, "请求不能为空");
        }
        return ApiResponse.ok(models.create(user(request), body));
    }

    @PutMapping("/v1/models/{id}") // 保存模型配置
    public ApiResponse<Map<String, Object>> update(HttpServletRequest request, @PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        if (body == null) {
            throw new HttpException(400, 40001, "请求不能为空");
        }
        return ApiResponse.ok(models.update(user(request), id, body));
    }

    @PostMapping("/v1/models/probe") // 识别上游可用模型
    public ApiResponse<Map<String, Object>> probe(HttpServletRequest request, @RequestBody(required = false) Map<String, Object> body) {
        if (body == null) {
            throw new HttpException(400, 40001, "请求不能为空");
        }
        return ApiResponse.ok(models.probe(user(request), body));
    }

    @DeleteMapping("/v1/models/{id}") // 删除非默认模型
    public ApiResponse<Void> delete(HttpServletRequest request, @PathVariable String id) {
        models.delete(user(request), id);
        return ApiResponse.ok(null);
    }

    @PostMapping("/v1/models/{id}/default") // 设为默认问答模型
    public ApiResponse<Map<String, Object>> setDefault(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.ok(models.setDefault(user(request), id));
    }

    @PostMapping("/v1/models/{id}/test") // 真实测试连接
    public ApiResponse<Map<String, Object>> test(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.ok(models.test(user(request), id));
    }

    @GetMapping("/v1/models/{id}/stats") // 近 24 小时调用统计
    public ApiResponse<Map<String, Object>> stats(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.ok(models.stats(user(request), id));
    }

    private static long user(HttpServletRequest request) { // 模型管理不接受 API Key
        long userId = UserContext.currentId(request);
        if (UserContext.keyId(request) != null) {
            throw new HttpException(403, 40301, "该认证方式无权管理模型");
        }
        return userId;
    }
}