package com.aice.gateway.common; // 包声明：全局异常处理属于通用组件

import org.slf4j.Logger; // 引入日志接口：用于记录异常，排查问题
import org.slf4j.LoggerFactory; // 引入日志工厂：创建 Logger 实例
import org.springframework.http.HttpStatus; // 引入 HTTP 状态常量：BAD_REQUEST / INTERNAL_SERVER_ERROR
import org.springframework.http.ResponseEntity; // 引入响应实体：可以同时指定状态码和响应体
import org.springframework.web.bind.annotation.ExceptionHandler; // 引入异常映射注解：声明某个异常由哪个方法处理
import org.springframework.web.bind.annotation.RestControllerAdvice; // 引入全局控制器通知注解：对所有控制器生效

/**
 * 全局异常处理器。
 * 关键点：把散落在各层的异常收敛成统一 JSON，保证调用方永远只解析一种结构；
 * 业务异常返回 400，未知异常返回 500 且不把内部细节泄露给调用方。
 */
@RestControllerAdvice // 声明为全局异常通知：拦截所有 @RestController 抛出的异常
public class GlobalExceptionHandler { // 异常处理类

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class); // 日志句柄：记录异常摘要与堆栈

    @ExceptionHandler(HttpException.class) // 映射鉴权、资源不存在和版本冲突等预期状态
    public ResponseEntity<ApiResponse<Void>> handleHttp(HttpException e) { // 保留业务指定的 HTTP 状态
        return ResponseEntity.status(e.getStatus()).body(ApiResponse.fail(e.getCode(), e.getMessage())); // 使用统一错误外壳
    } // 结束 HTTP 业务异常处理
    @ExceptionHandler({org.springframework.http.converter.HttpMessageNotReadableException.class, org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class, org.springframework.web.bind.MissingServletRequestParameterException.class}) // 非法 JSON、路径编号和缺少参数都属于请求错误
    public ResponseEntity<ApiResponse<Void>> handleMalformedRequest(Exception e) { // 不向客户端暴露解析器内部细节
        return ResponseEntity.badRequest().body(ApiResponse.fail(40000, "请求格式或参数不合法")); // 统一返回 HTTP 400
    } // 结束格式错误处理
    @ExceptionHandler(org.springframework.dao.DataIntegrityViolationException.class) // 约束冲突不是服务器内部故障
    public ResponseEntity<ApiResponse<Void>> handleConflict(Exception e) { // 避免将 SQL 或敏感字段写入响应
        return ResponseEntity.status(409).body(ApiResponse.fail(40900, "数据冲突，请刷新后重试")); // 使用可恢复的冲突状态
    } // 结束数据冲突处理
    @ExceptionHandler(BizException.class) // 绑定业务异常类型
    public ResponseEntity<ApiResponse<Void>> handleBiz(BizException e) { // 返回 ResponseEntity 以便自定义 HTTP 状态码
        log.warn("业务异常: code={}, message={}", e.getCode(), e.getMessage()); // 业务异常记 warn：属于预期内的失败
        return ResponseEntity.status(HttpStatus.BAD_REQUEST) // 业务错误统一用 HTTP 400 表达
                .body(ApiResponse.fail(e.getCode(), e.getMessage())); // 响应体线程统一外壳，携带业务码与原因
    } // handleBiz 结束

    @ExceptionHandler(IllegalArgumentException.class) // 绑定非法参数异常：框架或手写校验都可能抛出
    public ResponseEntity<ApiResponse<Void>> handleIllegalArgument(IllegalArgumentException e) { // 同样返回统一外壳
        log.warn("参数异常: {}", e.getMessage()); // 记 warn：调用方传错参数
        return ResponseEntity.status(HttpStatus.BAD_REQUEST) // 参数错误属于 400
                .body(ApiResponse.fail(40000, e.getMessage())); // 用统一参数错误码 40000
    } // handleIllegalArgument 结束

    @ExceptionHandler(Exception.class) // 兜底：处理未预料到的异常
    public ResponseEntity<ApiResponse<Void>> handleOther(Exception e) { // 返回统一外壳
        log.error("未处理异常", e); // 系统异常记 error 并带堆栈，便于定位
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR) // 未知异常返回 HTTP 500
                .body(ApiResponse.fail(50000, "服务器内部错误")); // 对外只给模糊提示，不泄露内部信息
    } // handleOther 结束

} // 类结束
