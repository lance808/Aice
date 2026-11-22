package com.aice.gateway.common; // 包声明：common 包存放统一响应、异常等跨模块通用组件

/**
 * 统一响应外壳。
 * 关键点：成功和失败都返回同一结构，前端与外部工具只认 code/message/data 三个字段；
 * code=0 表示业务成功，非 0 表示业务失败；HTTP 状态码负责表达传输层结果。
 *
 * @param <T> 业务数据类型，成功时才有值
 */
public class ApiResponse<T> { // 泛型类：同一外壳适配不同返回体

    private final int code; // 业务码：0 表示成功，如 40001 表示业务参数错误
    private final String message; // 提示信息：成功固定 "ok"，失败写可读原因
    private final T data; // 业务数据：成功时的返回体，失败时为 null

    private ApiResponse(int code, String message, T data) { // 构造器私有：只允许通过下面的静态工厂创建，避免出现非法组合
        this.code = code; // 保存业务码
        this.message = message; // 保存提示信息
        this.data = data; // 保存业务数据
    } // 构造器结束

    public static <T> ApiResponse<T> ok(T data) { // 成功工厂（带数据）：如查询、创建后返回结果
        return new ApiResponse<>(0, "ok", data); // 业务码固定 0，message 固定 ok
    } // ok 方法结束

    public static ApiResponse<Void> ok() { // 成功工厂（无数据）：如删除、提交等操作
        return new ApiResponse<>(0, "ok", null); // data 为 null，序列化时因配置 always 仍会输出该字段
    } // ok 重载结束

    public static <T> ApiResponse<T> fail(int code, String message) { // 失败工厂：业务异常统一走这里
        return new ApiResponse<>(code, message, null); // 失败不携带业务数据
    } // fail 方法结束

    public int getCode() { // getter：Jackson 序列化 code 字段必需
        return code; // 返回业务码
    } // getCode 结束

    public String getMessage() { // getter：Jackson 序列化 message 字段必需
        return message; // 返回提示信息
    } // getMessage 结束

    public T getData() { // getter：Jackson 序列化 data 字段必需
        return data; // 返回业务数据
    } // getData 结束

} // 类结束
