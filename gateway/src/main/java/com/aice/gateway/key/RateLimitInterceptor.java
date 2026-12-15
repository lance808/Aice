package com.aice.gateway.key; // 声明密钥认证专用限流组件所在包

import com.aice.gateway.auth.UserContext; // 引入已验证密钥上下文
import com.aice.gateway.common.HttpException; // 引入统一限流异常
import jakarta.servlet.http.HttpServletRequest; // 引入当前请求类型
import jakarta.servlet.http.HttpServletResponse; // 引入重试响应头写入接口
import java.util.List; // 读取工具密钥的每分钟配额
import java.util.Map; // 读取键值列
import java.util.concurrent.ConcurrentHashMap; // 引入线程安全令牌桶注册表
import org.springframework.beans.factory.annotation.Value; // 引入限流参数配置注入
import org.springframework.jdbc.core.JdbcTemplate; // 读取工具令牌的显式配额
import org.springframework.stereotype.Component; // 引入容器组件注册注解

@Component // 注册供认证拦截器直接调用的限流组件
public class RateLimitInterceptor { // 仅为已经完成密钥认证的请求消费令牌
    private final Map<Long, TokenBucket> buckets = new ConcurrentHashMap<>(); // 每个认证过的密钥维护独立桶且吊销时主动清理
    private final JdbcTemplate jdbc; // 仅用于创建桶时读取工具令牌配额
    private final double capacity; // 保存单密钥突发容量
    private final double refillPerSecond; // 保存单密钥每秒恢复数量

    public RateLimitInterceptor(@Value("${aice.api-key.rate-limit.capacity:10}") double capacity, @Value("${aice.api-key.rate-limit.refill-per-second:5}") double refillPerSecond, JdbcTemplate jdbc) { // 注入允许外部覆盖的默认限流配置与最小数据库访问
        new TokenBucket(capacity, refillPerSecond); // 在启动阶段统一验证容量与补充速度
        this.capacity = capacity; // 保存后续创建桶使用的容量
        this.refillPerSecond = refillPerSecond; // 保存后续创建桶使用的补充速度
        this.jdbc = jdbc; // 复用应用数据库连接池
    } // 密钥限流组件初始化结束

    public void require(HttpServletRequest request, HttpServletResponse response) { // 对当前已验证密钥执行请求级限流
        Long keyId = UserContext.keyId(request); // 只读取可信认证属性而不解析原始凭证
        if (keyId == null) { // 普通登录令牌请求不受密钥桶约束
            return; // 无密钥身份时直接放行
        } // 密钥身份检查结束
        long retryAfter = buckets.computeIfAbsent(keyId, this::newBucket).consume(); // 原子取得独立桶并同步消费余额
        if (retryAfter > 0) { // 余额不足时输出明确的重试等待时间
            response.setHeader("Retry-After", Long.toString(retryAfter)); // 使用标准整数秒响应头指导客户端退避
            throw new HttpException(429, 42901, "请求过于频繁，请稍后重试"); // 限流失败保持统一错误外壳
        } // 限流拒绝检查结束
    } // 请求限流检查结束

    public void revoke(long keyId) { // 在密钥吊销后清理其令牌桶
        buckets.remove(keyId); // 防止已吊销密钥长期占用限流内存
    } // 吊销清理结束

    private TokenBucket newBucket(long keyId) { // 工具令牌可以声明自己的每分钟配额
        try { // 配额读取失败不能阻止合法请求，退化为全局默认值
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT tool_id, rate_limit_per_min FROM api_key WHERE id=?", keyId); // 只按唯一主键读取两列
            if (!rows.isEmpty() && rows.getFirst().get("tool_id") != null) { // 普通 API Key 继续使用全局默认配置
                Object value = rows.getFirst().get("rate_limit_per_min"); // 工具页写入的每分钟请求数
                int perMinute = value instanceof Number number ? number.intValue() : 0; // 非法存储值按默认处理
                if (perMinute > 0) { // 显式配额必须为正整数
                    double refill = perMinute / 60.0; // 持续速率换算为每秒补充
                    double burst = Math.max(1.0, Math.min(600.0, perMinute / 6.0)); // 十秒突发额度并限制极端配置
                    return new TokenBucket(burst, refill); // 工具密钥使用声明配额
                } // 显式配额检查结束
            } // 工具密钥检查结束
        } catch (RuntimeException ignored) { // 数据库暂不可用时不扩大权限也不阻断认证
            return new TokenBucket(capacity, refillPerSecond); // 回退到全局配置
        } // 配额异常处理结束
        return new TokenBucket(capacity, refillPerSecond); // 普通密钥使用既有全局默认
    } // 单密钥桶创建结束
} // 密钥限流组件结束
