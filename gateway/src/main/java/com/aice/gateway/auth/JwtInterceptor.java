package com.aice.gateway.auth; // 包声明：认证模块中的请求拦截器

import com.aice.gateway.common.HttpException; // 引入统一认证错误类型
import com.aice.gateway.db.UserMapper; // 引入用户存储以确认令牌主体仍然存在
import jakarta.servlet.http.HttpServletRequest; // 引入请求读取方法与身份属性
import jakarta.servlet.http.HttpServletResponse; // 引入拦截器要求的响应参数
import java.util.Collections; // 引入枚举转集合工具以识别重复认证头
import java.util.List; // 引入请求头值集合类型
import org.springframework.stereotype.Component; // 引入组件注册注解
import org.springframework.web.servlet.HandlerInterceptor; // 引入请求处理前后拦截契约

@Component // 注册令牌拦截器供配置类复用
public class JwtInterceptor implements HandlerInterceptor { // 为版本化接口执行认证检查

    private final JwtUtil jwtUtil; // 保存统一令牌验证工具
    private final UserMapper userMapper; // 保存用户查询组件以检查身份是否仍然有效

    public JwtInterceptor(JwtUtil jwtUtil, UserMapper userMapper) { // 通过构造器注入令牌工具和用户存储
        this.jwtUtil = jwtUtil; // 保存不可变令牌验证依赖
        this.userMapper = userMapper; // 保存不可变用户查询依赖
    } // 拦截器初始化结束

    @Override // 实现请求处理前的身份验证
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) { // 在控制器运行前建立请求身份
        UserContext.clear(request); // 每次进入都先清理旧属性以避免分派复用身份
        String path = request.getRequestURI().substring(request.getContextPath().length()); // 获取去掉部署上下文后的精确路径
        String method = request.getMethod(); // 获取实际请求方法以限制公开接口范围
        if (("GET".equals(method) && "/v1/health".equals(path)) || ("POST".equals(method) && "/v1/auth/login".equals(path))) { // 仅允许明确指定的方法与路径免认证
            return true; // 健康检查和登录请求进入对应控制器
        } // 精确公开接口检查结束
        List<String> headers = Collections.list(request.getHeaders("Authorization")); // 同时读取所有认证头以拒绝歧义输入
        if (headers.size() != 1) { // 认证头必须存在且不能重复
            throw unauthorized(); // 缺失或重复认证头统一拒绝
        } // 认证头数量检查结束
        String authorization = headers.getFirst(); // 获取唯一的认证头值
        if (authorization.length() <= 7 || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) { // 按大小写不敏感的协议名验证持有者令牌格式
            throw unauthorized(); // 不接受其他认证方案或空令牌
        } // 认证方案检查结束
        long userId = jwtUtil.parseUserId(authorization.substring(7)); // 验证完整令牌并读取用户主键
        if (userMapper.findById(userId).isEmpty()) { // 删除用户后令牌立即失效以保护下游用户外键操作
            throw unauthorized(); // 不允许不存在的用户访问任何受保护接口
        } // 令牌主体存在性检查结束
        UserContext.set(request, userId); // 仅在验证成功后写入请求上下文
        return true; // 允许受保护接口继续执行
    } // 请求前置认证结束

    @Override // 实现请求完成后的身份清理
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception exception) { // 无论控制器成功或失败都清除身份
        UserContext.clear(request); // 移除请求属性以明确身份生命周期结束
    } // 请求完成回调结束

    private static HttpException unauthorized() { // 集中构造认证头错误
        return new HttpException(401, 40101, "认证失败，请重新登录"); // 与令牌错误采用相同客户端响应
    } // 认证异常构造结束
} // 令牌拦截器结束
