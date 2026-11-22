package com.aice.gateway.auth; // 包声明：认证模块中的请求用户上下文

import com.aice.gateway.common.HttpException; // 引入统一未认证异常
import jakarta.servlet.http.HttpServletRequest; // 引入请求对象以保存请求级身份

public final class UserContext { // 提供不依赖线程局部变量的请求身份工具

    private static final String USER_ID_ATTRIBUTE = UserContext.class.getName() + ".userId"; // 使用类全名降低请求属性命名冲突风险

    private UserContext() { // 隐藏构造器以明确静态工具用途
    } // 私有构造器结束

    public static long currentId(HttpServletRequest request) { // 从当前请求读取已验证的用户主键
        Object value = request.getAttribute(USER_ID_ATTRIBUTE); // 获取拦截器写入的身份属性
        if (!(value instanceof Long userId) || userId <= 0) { // 拒绝缺失或类型不正确的上下文
            throw new HttpException(401, 40101, "认证失败，请重新登录"); // 使直接访问受保护业务也得到明确认证错误
        } // 请求身份检查结束
        return userId; // 返回只属于当前请求的用户主键
    } // 请求身份读取结束

    public static void set(HttpServletRequest request, long userId) { // 在令牌验证通过后写入请求身份
        if (userId <= 0) { // 防止错误调用写入无效主键
            throw new IllegalArgumentException("用户ID必须大于0"); // 提示内部调用方修正参数
        } // 用户主键检查结束
        request.setAttribute(USER_ID_ATTRIBUTE, userId); // 将身份绑定到请求而非共享工作线程
    } // 请求身份写入结束

    public static void clear(HttpServletRequest request) { // 显式清理请求身份
        request.removeAttribute(USER_ID_ATTRIBUTE); // 防止重复分派时读取到上次校验的属性
    } // 请求身份清理结束
} // 用户上下文工具结束
