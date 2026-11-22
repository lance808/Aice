package com.aice.gateway.auth; // 包声明：集中维护认证模块的密码处理能力

import com.aice.gateway.common.HttpException; // 引入统一携带状态码的业务异常
import java.nio.charset.StandardCharsets; // 引入字符集以按实际字节数限制密码
import java.util.regex.Pattern; // 引入正则以提前过滤损坏的密码散列
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder; // 引入自适应密码散列实现
import org.springframework.stereotype.Service; // 引入服务组件注解

@Service // 将密码服务交给容器统一管理
public class PasswordService { // 定义密码散列与校验服务

    private static final int MAX_PASSWORD_BYTES = 72; // 明确限制密码长度以避免算法静默截断
    private static final Pattern HASH_PATTERN = Pattern.compile("\\A\\$2[aby]\\$(0[4-9]|[12][0-9]|3[01])\\$[./A-Za-z0-9]{53}\\z"); // 仅接受结构正确的散列值
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(); // 使用框架默认强度生成独立随机盐
    private final String dummyHash = encoder.encode("aice-dummy-password-for-timing"); // 启动时生成虚拟散列以补齐未知用户的校验成本

    public void validate(String password) { // 手动检查密码输入并复用到预置用户流程
        if (password == null || password.isEmpty()) { // 拒绝缺失或空密码但保留密码中的空格语义
            throw new HttpException(400, 40001, "密码不能为空"); // 将输入问题交给全局异常处理映射
        } // 空密码检查结束
        if (password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) { // 根据字符编码后的字节数判断算法上限
            throw new HttpException(400, 40001, "密码不能超过72个UTF-8字节"); // 阻止不同长密码被算法视作相同输入
        } // 字节长度检查结束
    } // 密码输入检查结束

    public String hash(String password) { // 为新用户生成不可逆密码散列
        validate(password); // 写入前重复检查确保所有调用路径都满足长度约束
        return encoder.encode(password); // 返回包含随机盐的完整散列字符串
    } // 密码散列生成结束

    public boolean matches(String password, String passwordHash) { // 校验密码并对未知用户执行相同算法
        validate(password); // 在调用算法之前拒绝会被截断的密码
        boolean usableHash = passwordHash != null && HASH_PATTERN.matcher(passwordHash).matches(); // 识别缺失或损坏的数据库散列
        String candidate = usableHash ? passwordHash : dummyHash; // 未知用户或坏散列同样执行一次昂贵校验
        try { // 屏蔽损坏散列导致的算法参数异常
            boolean matched = encoder.matches(password, candidate); // 执行实际或虚拟散列比对
            return usableHash && matched; // 虚拟散列永远不能产生有效认证
        } catch (IllegalArgumentException exception) { // 过滤算法库抛出的非法散列异常
            encoder.matches(password, dummyHash); // 异常路径也执行有效散列校验
            return false; // 由控制器统一转换为认证失败
        } // 算法异常处理结束
    } // 密码校验结束
} // 密码服务结束
