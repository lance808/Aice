package com.aice.gateway.auth; // 包声明：认证模块中的网页接口配置

import org.springframework.context.annotation.Configuration; // 引入配置类注册注解
import org.springframework.web.servlet.config.annotation.InterceptorRegistry; // 引入拦截器注册工具
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer; // 引入保留默认自动配置的扩展契约

@Configuration // 注册额外的网页接口配置而不接管框架默认配置
public class WebConfig implements WebMvcConfigurer { // 配置版本化接口的认证拦截范围

    private final JwtInterceptor jwtInterceptor; // 保存容器创建的认证拦截器

    public WebConfig(JwtInterceptor jwtInterceptor) { // 通过构造器接收认证拦截器
        this.jwtInterceptor = jwtInterceptor; // 保存唯一拦截器实例
    } // 配置类初始化结束

    @Override // 扩展框架拦截器注册流程
    public void addInterceptors(InterceptorRegistry registry) { // 注册认证拦截器与路径约束
        registry.addInterceptor(jwtInterceptor).addPathPatterns("/v1/**"); // 统一认证入口内部按密钥身份调用限流器以避免登录令牌请求消耗令牌桶
    } // 拦截器注册结束
} // 网页接口配置结束
