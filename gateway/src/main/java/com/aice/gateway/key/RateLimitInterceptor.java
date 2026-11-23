package com.aice.gateway.key; // 声明密钥认证专用限流组件所在包

import com.aice.gateway.auth.UserContext; // 引入已验证密钥上下文
import com.aice.gateway.common.HttpException; // 引入统一限流异常
import jakarta.servlet.http.HttpServletRequest; // 引入当前请求类型
import jakarta.servlet.http.HttpServletResponse; // 引入重试响应头写入接口
import java.util.Map; // 引入密钥到令牌桶的集合契约
import java.util.concurrent.ConcurrentHashMap; // 引入线程安全令牌桶注册表
import org.springframework.beans.factory.annotation.Value; // 引入限流参数配置注入
import org.springframework.stereotype.Component; // 引入容器组件注册注解

@Component // 注册供认证拦截器直接调用的限流组件
public class RateLimitInterceptor { // 仅为已经完成密钥认证的请求消费令牌
    private final Map<Long, TokenBucket> buckets = new ConcurrentHashMap<>(); // 每个认证过的密钥维护独立桶且吊销时主动清理
    private final double capacity; // 保存单密钥突发容量
    private final double refillPerSecond; // 保存单密钥每秒恢复数量

    public RateLimitInterceptor(@Value("${aice.api-key.rate-limit.capacity:10}") double capacity, @Value("${aice.api-key.rate-limit.refill-per-second:5}") double refillPerSecond) { // 注入允许外部覆盖的默认限流配置
        new TokenBucket(capacity, refillPerSecond); // 在启动阶段统一验证容量与补充速度
        this.capacity = capacity; // 保存后续创建桶使用的容量
        this.refillPerSecond = refillPerSecond; // 保存后续创建桶使用的补充速度
    } // 密钥限流组件初始化结束

    public void require(HttpServletRequest request, HttpServletResponse response) { // 对当前已验证密钥执行请求级限流
        Long keyId = UserContext.keyId(request); // 只读取可信认证属性而不解析原始凭证
        if (keyId == null) { // 普通登录令牌请求不受密钥桶约束
            return; // 无密钥身份时直接放行
        } // 密钥身份检查结束
        long retryAfter = buckets.computeIfAbsent(keyId, ignored -> new TokenBucket(capacity, refillPerSecond)).consume(); // 原子取得独立桶并同步消费余额
        if (retryAfter > 0) { // 余额不足时输出明确的重试等待时间
            response.setHeader("Retry-After", Long.toString(retryAfter)); // 使用标准整数秒响应头指导客户端退避
            throw new HttpException(429, 42901, "请求过于频繁，请稍后重试"); // 限流失败保持统一错误外壳
        } // 限流拒绝检查结束
    } // 请求限流检查结束

    public void revoke(long keyId) { // 在密钥吊销后清理其令牌桶
        buckets.remove(keyId); // 防止已吊销密钥长期占用限流内存
    } // 吊销清理结束
} // 密钥限流组件结束
