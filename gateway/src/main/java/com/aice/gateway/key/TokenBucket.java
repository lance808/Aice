package com.aice.gateway.key; // 声明单密钥令牌桶所在包

public final class TokenBucket { // 使用单调时钟与同步余额实现线程安全限流
    private final double capacity; // 保存突发请求最大容量
    private final double refillPerSecond; // 保存每秒补充令牌数
    private double tokens; // 保存允许小数补充的当前余额
    private long lastNanos; // 保存最近一次补充的单调时间

    public TokenBucket(double capacity, double refillPerSecond) { // 初始化单个密钥的满额令牌桶
        if (!Double.isFinite(capacity) || !Double.isFinite(refillPerSecond) || capacity < 1 || refillPerSecond <= 0) { // 拒绝无法形成有效桶的配置
            throw new IllegalArgumentException("令牌桶容量至少为1且补充速度必须为有限正数"); // 提示配置方修正限流参数
        } // 限流参数检查结束
        this.capacity = capacity; // 固定令牌桶的最大容量
        this.refillPerSecond = refillPerSecond; // 固定令牌补充速度
        this.tokens = capacity; // 新密钥允许一次完整突发
        this.lastNanos = System.nanoTime(); // 以单调时间建立首次补充基准
    } // 令牌桶初始化结束

    public synchronized long consume() { // 原子补充并消费一个令牌且返回重试等待秒数
        long now = System.nanoTime(); // 读取不受系统时钟调整影响的时间
        long elapsed = now - lastNanos; // 计算自上次请求以来的纳秒差值
        if (elapsed > 0) { // 仅对正向经过的时间补充余额
            tokens = Math.min(capacity, tokens + elapsed / 1_000_000_000.0 * refillPerSecond); // 允许小数累积但余额不超过容量
            lastNanos = now; // 将补充基准推进到本次请求
        } // 令牌补充结束
        if (tokens >= 1.0) { // 余额足够时只扣除本次消耗
            tokens -= 1.0; // 原子扣减防止并发请求超发
            return 0; // 零表示请求可以继续执行
        } // 可消费令牌检查结束
        return Math.max(1L, (long) Math.ceil((1.0 - tokens) / refillPerSecond)); // 拒绝时返回至少一秒的合法重试响应头值
    } // 令牌消费结束
} // 单密钥令牌桶结束
