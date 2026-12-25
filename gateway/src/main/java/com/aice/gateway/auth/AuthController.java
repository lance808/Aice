package com.aice.gateway.auth; // 包声明：认证模块的对外接口

import com.aice.gateway.common.ApiResponse; // 引入项目现有统一响应结构
import com.aice.gateway.common.HttpException; // 引入带状态码的业务异常
import com.aice.gateway.db.UserMapper; // 引入用户数据库访问组件
import com.aice.gateway.db.UserMapper.User; // 引入数据库用户记录类型
import com.aice.gateway.ops.RuntimeSettings; // 引入设置中的会话有效期
import jakarta.servlet.http.HttpServletRequest; // 引入请求以读取认证上下文
import org.springframework.web.bind.annotation.GetMapping; // 引入查询接口映射注解
import org.springframework.web.bind.annotation.PostMapping; // 引入登录接口映射注解
import org.springframework.web.bind.annotation.RequestBody; // 引入请求体反序列化注解
import org.springframework.web.bind.annotation.RequestMapping; // 引入控制器公共路径注解
import org.springframework.web.bind.annotation.RestController; // 引入响应体控制器注解

@RestController // 注册返回统一响应的认证控制器
@RequestMapping("/v1/auth") // 将认证接口统一放在版本化认证路径下
public class AuthController { // 提供登录与当前用户查询能力

    private final UserMapper userMapper; // 保存用户查询组件
    private final PasswordService passwordService; // 保存密码校验服务
    private final JwtUtil jwtUtil; // 保存令牌签发工具
    private final RuntimeSettings settings; // 保存可热更新的设置读取入口

    public AuthController(UserMapper userMapper, PasswordService passwordService, JwtUtil jwtUtil, RuntimeSettings settings) { // 使用构造器声明全部依赖
        this.userMapper = userMapper; // 保存数据库访问组件
        this.passwordService = passwordService; // 保存密码服务
        this.jwtUtil = jwtUtil; // 保存令牌工具
        this.settings = settings; // 保存运行设置读取入口
    } // 控制器初始化结束

    @PostMapping("/login") // 暴露公开的账号密码登录接口
    public ApiResponse<LoginResponse> login(@RequestBody(required = false) LoginRequest input) { // 接收不可变登录请求并手动检查字段
        if (input == null || input.username() == null || input.username().isBlank()) { // 拒绝缺失请求体或空白用户名
            throw new HttpException(400, 40001, "用户名不能为空"); // 返回明确输入错误
        } // 用户名检查结束
        passwordService.validate(input.password()); // 在查询前校验密码非空与字节长度
        User user = userMapper.findByUsername(input.username()).orElse(null); // 按原始用户名查询以保留账号精确匹配语义
        boolean matched = passwordService.matches(input.password(), user == null ? null : user.passwordHash()); // 未知用户同样执行虚拟散列比对
        if (!matched || user == null) { // 统一处理未知用户与密码错误
            throw new HttpException(401, 40101, "用户名或密码错误"); // 不暴露账号是否存在
        } // 账号密码验证结束
        boolean remember = Boolean.TRUE.equals(input.remember()); // 勾选保持登录时签发较长有效期令牌
        long configured = settings.jwtTtlSeconds(jwtUtil.ttlSeconds()); // 设置中的会话有效期对下一次登录立即生效
        long ttl = remember ? Math.max(jwtUtil.rememberTtlSeconds(), configured) : configured; // 保持登录不能因新设置反而更短
        return ApiResponse.ok(new LoginResponse(jwtUtil.createToken(user.id(), ttl), "Bearer", ttl, remember)); // 返回签名令牌及有效期而不包含密码散列
    } // 登录接口结束

    @GetMapping("/me") // 暴露受令牌保护的当前用户查询接口
    public ApiResponse<UserResponse> me(HttpServletRequest request) { // 从当前请求身份定位数据库用户
        long userId = UserContext.currentId(request); // 读取拦截器验证的用户主键
        User user = userMapper.findById(userId).orElseThrow(() -> new HttpException(401, 40101, "认证失败，请重新登录")); // 删除或不存在的用户不能继续读取身份
        return ApiResponse.ok(new UserResponse(user.id(), user.username(), "ADMIN", null, user.createdAt(), user.updatedAt())); // 明确挑选安全字段防止散列泄露
    } // 当前用户接口结束

    @PostMapping("/password") // 修改当前用户密码
    public ApiResponse<Void> password(HttpServletRequest request, @RequestBody(required = false) PasswordRequest input) {
        long userId = UserContext.currentId(request); // 只允许已登录用户修改自己的密码
        if (UserContext.keyId(request) != null) { // API Key 不能修改账号密码
            throw new HttpException(403, 40301, "该认证方式无权修改密码");
        }
        if (input == null || input.currentPassword() == null || input.newPassword() == null || !input.newPassword().equals(input.confirmPassword())) {
            throw new HttpException(400, 40001, "两次输入的新密码不一致");
        }
        passwordService.validate(input.newPassword()); // 复用密码长度与字节边界
        User user = userMapper.findById(userId).orElseThrow(() -> new HttpException(401, 40101, "认证失败，请重新登录"));
        if (!passwordService.matches(input.currentPassword(), user.passwordHash())) {
            throw new HttpException(400, 40001, "当前密码不正确");
        }
        userMapper.updatePassword(userId, passwordService.hash(input.newPassword())); // 只保存新的 BCrypt 散列
        return ApiResponse.ok(null);
    } // 修改密码结束

    public record LoginRequest(String username, String password, Boolean remember) { // 定义仅包含账号密码与保持登录的不可变请求结构
    } // 登录请求结构结束

    public record PasswordRequest(String currentPassword, String newPassword, String confirmPassword) { // 修改密码请求
    } // 修改密码请求结束

    public record LoginResponse(String token, String tokenType, long expiresIn, boolean remember) { // 定义访问令牌、认证方案、秒数有效期与保持登录标记
    } // 登录响应结构结束

    public record UserResponse(long id, String username, String role, String lastLoginAt, String createdAt, String updatedAt) { // 定义绝不包含密码散列的用户响应结构
    } // 用户响应结构结束
} // 认证控制器结束
