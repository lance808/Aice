package com.aice.gateway.auth; // 包声明：认证模块中的令牌工具

import com.aice.gateway.common.HttpException; // 引入统一认证异常
import io.jsonwebtoken.Claims; // 引入已验证的令牌声明类型
import io.jsonwebtoken.JwtException; // 引入令牌解析异常基类
import io.jsonwebtoken.JwtParser; // 引入可安全复用的令牌解析器
import io.jsonwebtoken.Jws; // 引入带签名的声明结果
import io.jsonwebtoken.Jwts; // 引入令牌签发与验证入口
import io.jsonwebtoken.security.Keys; // 引入安全密钥构造工具
import java.nio.charset.StandardCharsets; // 引入密钥字节编码规则
import java.time.Instant; // 引入统一时间轴生成过期时间
import java.util.Date; // 引入令牌库接收的日期类型
import javax.crypto.SecretKey; // 引入对称签名密钥类型
import javax.crypto.spec.SecretKeySpec; // 引入明确绑定算法的密钥构造器
import org.springframework.beans.factory.annotation.Value; // 引入外部配置注入注解
import org.springframework.stereotype.Component; // 引入容器组件注解

@Component // 将令牌工具注册为单例组件
public class JwtUtil { // 实现固定签名算法和签发方的令牌协议

    private static final String ISSUER = "aice-gateway"; // 固定签发方以拒绝其他系统的令牌
    private final SecretKey key; // 保存签发和验证共享的对称密钥
    private final long ttlSeconds; // 保存默认令牌生存时间配置
    private final long rememberTtlSeconds; // 保存勾选保持登录时的较长有效期
    private final JwtParser parser; // 复用线程安全的解析器

    public JwtUtil(@Value("${aice.jwt.secret:}") String secret, @Value("${aice.jwt.ttl-seconds:3600}") long ttlSeconds,
            @Value("${aice.jwt.remember-ttl-seconds:2592000}") long rememberTtlSeconds) { // 在组件创建时校验必须配置的密钥和有效期
        byte[] secretBytes = secret.getBytes(StandardCharsets.UTF_8); // 使用原始配置的字节值作为密钥而不隐式裁剪或解码
        if (secret.isBlank() || secretBytes.length < 32) { // 拒绝空白或不足二百五十六位的密钥
            throw new IllegalStateException("请配置aice.jwt.secret（环境变量AICE_JWT_SECRET），至少32个UTF-8字节"); // 在启动阶段明确指出缺失配置
        } // 密钥配置检查结束
        if (ttlSeconds <= 0) { // 拒绝不会产生有效令牌的有效期
            throw new IllegalStateException("aice.jwt.ttl-seconds必须大于0"); // 启动失败并标明需要修正的配置
        } // 有效期检查结束
        if (rememberTtlSeconds < ttlSeconds) { // 保持登录不能短于默认会话
            rememberTtlSeconds = ttlSeconds; // 配置异常时退回默认有效期而不是签发更短令牌
        } // 保持登录有效期检查结束
        try { // 提前验证有效期能够转换为令牌日期
            Date.from(Instant.now().plusSeconds(ttlSeconds)); // 排除溢出配置以避免登录时产生内部错误
            Date.from(Instant.now().plusSeconds(rememberTtlSeconds)); // 同时验证较长有效期不会溢出
        } catch (RuntimeException exception) { // 捕获时间范围或数值溢出问题
            throw new IllegalStateException("aice.jwt有效期超出支持范围", exception); // 报告明确的启动配置错误
        } // 有效期范围检查结束
        Keys.hmacShaKeyFor(secretBytes); // 使用令牌库复核密钥强度
        this.key = new SecretKeySpec(secretBytes, "HmacSHA256"); // 即使密钥更长也固定使用二百五十六位散列签名算法
        this.ttlSeconds = ttlSeconds; // 保存已验证的默认有效期
        this.rememberTtlSeconds = rememberTtlSeconds; // 保存保持登录时的较长有效期
        this.parser = Jwts.parser().verifyWith(key).requireIssuer(ISSUER).build(); // 先验证签名与签发方，解析成功后再明确检查算法为 HS256
    } // 令牌工具初始化结束

    public String createToken(long userId) { // 根据数据库用户主键签发访问令牌
        return createToken(userId, ttlSeconds); // 普通登录沿用默认有效期
    } // 默认令牌签发结束

    public String createToken(long userId, long ttl) { // 勾选保持登录时签发较长有效期的令牌
        if (userId <= 0) { // 避免签发无法用于用户查询的主体
            throw new IllegalArgumentException("用户ID必须大于0"); // 提示调用方提供有效数据库主键
        } // 用户主键检查结束
        Instant issuedAt = Instant.now(); // 使用同一时间基准计算签发和失效时间
        return Jwts.builder().subject(Long.toString(userId)).issuer(ISSUER).issuedAt(Date.from(issuedAt)).expiration(Date.from(issuedAt.plusSeconds(ttl))).signWith(key, Jwts.SIG.HS256).compact(); // 输出带用户主键与有效期的签名令牌
    } // 令牌签发结束

    public long parseUserId(String token) { // 验证令牌并提取用户主键
        try { // 将所有令牌格式与过期问题归一化处理
            Jws<Claims> signedClaims = parser.parseSignedClaims(token); // 检查签名、签发方、过期时间以及允许的算法
            Claims claims = signedClaims.getPayload(); // 获取通过签名校验的声明
            if (!"HS256".equals(signedClaims.getHeader().getAlgorithm()) || claims.getExpiration() == null) { // 额外要求固定算法与明确过期时间
                throw unauthorized(); // 拒绝缺少安全声明的令牌
            } // 必填安全声明检查结束
            long userId = Long.parseLong(claims.getSubject()); // 将主体转换为数据库用户主键
            if (userId <= 0) { // 排除非正数主键
                throw unauthorized(); // 统一返回认证失败
            } // 主体范围检查结束
            return userId; // 仅返回已验证令牌中的主键
        } catch (JwtException | IllegalArgumentException exception) { // 捕获过期、错误签名、错误格式和非法用户主键
            throw unauthorized(); // 不向客户端泄露令牌错误细节
        } // 令牌异常处理结束
    } // 令牌解析结束

    public long ttlSeconds() { // 暴露与实际签发一致的有效期
        return ttlSeconds; // 供登录响应提示客户端刷新时间
    } // 有效期读取结束

    public long rememberTtlSeconds() { // 暴露保持登录使用的较长有效期
        return rememberTtlSeconds; // 登录响应返回实际签发秒数
    } // 保持登录有效期读取结束

    private static HttpException unauthorized() { // 集中构造令牌认证错误
        return new HttpException(401, 40101, "认证失败，请重新登录"); // 非法和过期令牌使用相同状态码及业务码
    } // 认证错误构造结束
} // 令牌工具结束
