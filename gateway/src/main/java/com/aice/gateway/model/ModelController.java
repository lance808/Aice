package com.aice.gateway.model; // 模型接口所属模块
import com.aice.gateway.common.ApiResponse; // 使用统一 JSON 外壳
import java.util.List; // 返回多个模型配置
import org.springframework.web.bind.annotation.GetMapping; // 映射只读模型接口
import org.springframework.web.bind.annotation.RestController; // 注册接口控制器
@RestController // 由统一拦截器执行 JWT 或 Key 认证
public class ModelController { // 对外仅展示配置面能力
    private final ModelCatalog catalog; // 注入已校验的模型目录
    public ModelController(ModelCatalog catalog) { // 构造器保存依赖
        this.catalog = catalog; // 复用单例目录
    } // 结束构造器
    @GetMapping("/v1/models") // 提供计划中的模型能力列表
    public ApiResponse<List<ModelCatalog.Model>> models() { // 客户端可选择支持流式的模型
        return ApiResponse.ok(catalog.list()); // 不执行探测请求
    } // 结束模型查询
} // 结束模型控制器
