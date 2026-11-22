package com.aice.gateway.common; // 声明可指定 HTTP 状态的业务异常所在包
public class HttpException extends RuntimeException { // 将预期的鉴权与资源错误交给统一处理器
    private final int status; // 保存 HTTP 状态码
    private final int code; // 保存统一响应中的业务错误码
    public HttpException(int status, int code, String message) { // 接收状态码、业务码和可读原因
        super(message); // 由父类保存错误原因
        this.status = status; // 记录 HTTP 状态
        this.code = code; // 记录业务码
    } // 结束构造器
    public int getStatus() { // 向异常处理器暴露 HTTP 状态
        return status; // 返回调用时指定的 HTTP 状态
    } // 结束状态读取
    public int getCode() { // 向异常处理器暴露业务错误码
        return code; // 返回稳定的业务码
    } // 结束业务码读取
} // 结束异常类
