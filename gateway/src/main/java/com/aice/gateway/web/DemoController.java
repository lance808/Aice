package com.aice.gateway.web; // 包声明：验证接口和健康检查同属 web 层

import com.aice.gateway.common.ApiResponse; // 引入统一响应：声明返回类型，实际不会返回而是抛异常
import com.aice.gateway.common.BizException; // 引入业务异常：用于演示 400 分支
import org.springframework.web.bind.annotation.GetMapping; // 引入 GET 映射注解
import org.springframework.web.bind.annotation.RequestMapping; // 引入类级路径前缀注解
import org.springframework.web.bind.annotation.RestController; // 引入 REST 控制器注解

/**
 * 异常验证接口（仅用于 Day 5 验收，确认统一 JSON 与 HTTP 状态码正确后即可删除）。
 * 关键点：方法体只负责抛异常，真正的兜底全部交给 GlobalExceptionHandler。
 */
@RestController // 声明为 REST 控制器
@RequestMapping("/v1/demo") // 类级前缀：/v1/demo，避免和正式接口混淆
public class DemoController { // 演示控制器

    @GetMapping("/biz-error") // GET /v1/demo/biz-error → 触发业务异常
    public ApiResponse<Void> bizError() { // 返回类型写成统一外壳，但实际走不到 return
        throw new BizException(40001, "演示业务异常"); // 抛业务异常：期望 HTTP 400 + code=40001
    } // bizError 结束

    @GetMapping("/system-error") // GET /v1/demo/system-error → 触发未知异常
    public ApiResponse<Void> systemError() { // 返回类型同样声明为统一外壳
        throw new IllegalStateException("演示系统异常"); // 抛未预料异常：期望 HTTP 500 + code=50000
    } // systemError 结束

} // 类结束
