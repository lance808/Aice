package com.aice.gateway.common; // 包声明：与统一响应放在同一个 common 包

/**
 * 业务异常。
 * 关键点：只用来表达"请求本身不合法或业务规则不满足"，由 GlobalExceptionHandler 统一转成 400 + 统一 JSON；
 * 继承 RuntimeException 是为了不强迫每个调用点写 try/catch。
 */
public class BizException extends RuntimeException { // 非受检异常：可以一路向上抛到全局处理器

    private final int code; // 业务错误码：会原样出现在响应体的 code 字段里

    public BizException(int code, String message) { // 构造器：业务码 + 可读原因
        super(message); // 把原因交给父类保存，异常日志里也能看到
        this.code = code; // 保存业务码
    } // 构造器结束

    public int getCode() { // 供全局异常处理器读取业务码
        return code; // 返回业务码
    } // getCode 结束

} // 类结束
