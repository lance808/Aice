package com.aice.gateway.ops; // 声明桌面客户端所需的最小跨域配置

import java.net.URI; // 只允许规范的完整源而非任意匹配模式
import java.util.ArrayList; // 保存经过验证的显式源列表
import java.util.List; // 固定请求方法与头字段白名单
import org.springframework.beans.factory.annotation.Value; // 读取可选CSV源配置
import org.springframework.context.annotation.Bean; // 将跨域过滤器注册到Servlet链路
import org.springframework.context.annotation.Configuration; // 注册配置而不启用额外MVC配置
import org.springframework.core.Ordered; // 确保过滤器在MVC身份拦截之前工作
import org.springframework.core.annotation.Order; // 明确过滤器的最高优先级
import org.springframework.web.cors.CorsConfiguration; // 描述精确跨域策略
import org.springframework.web.cors.UrlBasedCorsConfigurationSource; // 将策略应用于所有版本化端点
import org.springframework.web.filter.CorsFilter; // 使用标准过滤器处理预检与未知来源

@Configuration(proxyBeanMethods = false) // 保留Boot现有MVC自动配置
public class CorsConfig { // 默认仅允许桌面和本机开发源
    private static final String DEFAULT_ORIGINS = "http://tauri.localhost,tauri://localhost,http://127.0.0.1:1430,http://localhost:1430"; // 缺省不开放任意远程网页

    @Bean // 由Boot自动注册Servlet过滤器
    @Order(Ordered.HIGHEST_PRECEDENCE) // 标准预检在JWT拦截器执行前完成
    public CorsFilter corsFilter(@Value("${aice.cors.allowed-origins:" + DEFAULT_ORIGINS + "}") String configured) { // 可配置CSV精确源以支持未来网页
        CorsConfiguration cors = new CorsConfiguration(); // 不继承任何通配默认配置
        List<String> origins = new ArrayList<>(); // 每个源必须先经过结构校验
        for (String value : configured.split(",", -1)) { // 显式空项目也视为启动配置错误
            String origin = value.strip(); // 允许CSV项目周围的配置空格
            if (!validOrigin(origin)) { // 拒绝通配、路径、凭证以及非HTTP远程协议
                throw new IllegalStateException("aice.cors.allowed-origins必须为合法完整源且不得使用通配符"); // 错误信息不回显配置内容
            } // 结束单源校验
            if (!origins.contains(origin)) { // 避免重复源导致无意义配置膨胀
                origins.add(origin); // 保存精确允许源而非匹配表达式
            } // 结束源去重
        } // 结束CSV源验证
        cors.setAllowedOrigins(origins); // 未列出的Origin不会得到允许源响应头
        cors.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")); // 工具开关与空间重命名使用 PATCH，必须列入预检白名单
        cors.setAllowedHeaders(List.of("Authorization", "Content-Type", "X-API-Key")); // 显式允许登录令牌与业务Key头
        cors.setAllowCredentials(false); // 身份只使用请求头且不依赖跨站Cookie
        cors.setMaxAge(600L); // 浏览器可缓存合法预检十分钟
        cors.setExposedHeaders(List.of("Retry-After")); // 客户端可以读取密钥限流重试提示
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource(); // 使用标准Spring预检判断逻辑
        source.registerCorsConfiguration("/**", cors); // 所有MVC路由在身份认证之前应用同一边界
        return new CorsFilter(source); // 合法预检直接完成而未知源标准拒绝
    } // 结束跨域过滤器创建

    private static boolean validOrigin(String origin) { // 验证配置只表示单一源
        try { // 非法URI统一转为启动配置错误
            if (origin.isBlank() || origin.contains("*") || origin.indexOf('\\') >= 0 || origin.chars().anyMatch(character -> Character.isWhitespace(character) || Character.isISOControl(character))) { // 不接受通配和含控制字符的头值
                return false; // 失败关闭而非默默扩大来源
            } // 结束基础源格式检查
            if ("tauri://localhost".equals(origin)) { // 桌面协议仅允许这个明确本机源
                return true; // 不开放任意tauri主机
            } // 结束本机桌面协议检查
            URI uri = URI.create(origin); // 解析HTTP源结构
            return ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) && uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null && uri.getRawPath().isEmpty() && uri.getPort() >= -1 && uri.getPort() <= 65535 && !uri.getRawAuthority().endsWith(":"); // 远程网页必须明确配置合法HTTP完整源
        } catch (IllegalArgumentException error) { // 语法错误不能降级为任意源
            return false; // 由配置入口统一报告固定错误
        } // 结束URI错误处理
    } // 结束精确源结构校验
} // 结束最小跨域配置
