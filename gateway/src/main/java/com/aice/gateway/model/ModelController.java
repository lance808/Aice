package com.aice.gateway.model; // 模型接口所属模块
import com.aice.gateway.common.ApiResponse; // 使用统一 JSON 外壳
import com.aice.gateway.auth.UserContext; // 读取当前用户
import jakarta.servlet.http.HttpServletRequest; // 获取认证上下文
import java.util.List; // 返回多个模型配置
import java.util.Map; // 能力对象
import org.springframework.web.bind.annotation.GetMapping; // 映射只读模型接口
import org.springframework.web.bind.annotation.RestController; // 注册接口控制器

@RestController // 由统一拦截器执行 JWT 或 Key 认证
public class ModelController { // 对外仅展示可用模型与能力
    private final ModelConfigService configs; // 模型配置成为能力来源

    public ModelController(ModelConfigService configs) {
        this.configs = configs;
    }

    @GetMapping("/v1/models") // 提供问答模型下拉与能力列表
    public ApiResponse<List<Map<String, Object>>> models(HttpServletRequest request) { // 客户端可选择支持流式的模型
        return ApiResponse.ok(configs.publicModels(UserContext.currentId(request))); // 不返回密钥与上游地址
    }
}