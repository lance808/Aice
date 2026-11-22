package com.aice.gateway.web; // 包声明：web 子包专门放对外 HTTP 接口

import java.util.Map; // 引入 Map：用最简单的键值结构拼出 {"status":"ok"}
import org.springframework.web.bind.annotation.GetMapping; // 引入 GET 映射注解：把方法绑定到 HTTP GET
import org.springframework.web.bind.annotation.RequestMapping; // 引入类级路径前缀注解
import org.springframework.web.bind.annotation.RestController; // 引入 REST 控制器注解：方法返回值直接写成响应体

/**
 * 健康检查接口。
 * 关键点：故意不套 ApiResponse，探活只需要最原始的 {"status":"ok"}，避免监控脚本解析额外字段。
 */
@RestController // 声明为 REST 控制器：返回对象由 Jackson 自动转 JSON
@RequestMapping("/v1") // 类级前缀：本类所有接口都在 /v1 下，与计划中的版本约定一致
public class HealthController { // 健康检查控制器

    @GetMapping("/health") // 处理方法绑定 GET /v1/health
    public Map<String, String> health() { // 返回类型用 Map，序列化后正好是 {"status":"ok"}
        return Map.of("status", "ok"); // Map.of 创建不可变单键值，内容固定为 status=ok
    } // health 方法结束

} // 类结束
