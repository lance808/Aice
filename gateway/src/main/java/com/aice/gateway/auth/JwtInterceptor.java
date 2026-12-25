package com.aice.gateway.auth; // 包声明：认证模块中的请求拦截器

import com.aice.gateway.audit.AuditService; // 记录已识别身份的权限拒绝与限流结果
import com.aice.gateway.common.HttpException; // 引入统一认证错误类型
import com.aice.gateway.db.UserMapper; // 引入用户存储以确认令牌主体仍然存在
import com.aice.gateway.key.ApiKeyService; // 引入有效密钥认证入口
import com.aice.gateway.key.RateLimitInterceptor; // 引入密钥认证专用令牌桶限流器
import com.aice.gateway.key.ScopeChecker; // 引入统一空间与权限检查组件
import jakarta.servlet.http.HttpServletRequest; // 引入请求读取方法与身份属性
import jakarta.servlet.http.HttpServletResponse; // 引入拦截器要求的响应参数
import java.util.Collections; // 引入枚举转集合工具以识别重复认证头
import java.util.List; // 引入请求头值集合类型
import org.springframework.stereotype.Component; // 引入组件注册注解
import org.springframework.web.servlet.HandlerInterceptor; // 引入请求处理前后拦截契约
import org.springframework.web.servlet.HandlerMapping; // 引入路径模板变量请求属性名

@Component // 注册认证拦截器供配置类复用
public class JwtInterceptor implements HandlerInterceptor { // 为版本化接口执行登录令牌与密钥认证检查
    private final JwtUtil jwtUtil; // 保存统一登录令牌验证工具
    private final UserMapper userMapper; // 保存用户查询组件以检查身份是否仍然有效
    private final ApiKeyService apiKeyService; // 保存密钥摘要查找与有效状态验证组件
    private final ScopeChecker scopeChecker; // 保存业务空间与权限验证组件
    private final RateLimitInterceptor limiter; // 保存只用于密钥请求的限流组件

    private final AuditService audit; // 对已验证 Key 的拒绝结果做异步留痕
    public JwtInterceptor(JwtUtil jwtUtil, UserMapper userMapper, ApiKeyService apiKeyService, ScopeChecker scopeChecker, RateLimitInterceptor limiter, AuditService audit) { // 通过构造器注入认证与授权依赖
        this.jwtUtil = jwtUtil; // 保存不可变登录令牌验证依赖
        this.userMapper = userMapper; // 保存不可变用户查询依赖
        this.apiKeyService = apiKeyService; // 保存不可变密钥验证依赖
        this.scopeChecker = scopeChecker; // 保存不可变空间授权依赖
        this.limiter = limiter; // 保存不可变密钥限流依赖
        this.audit = audit; // 共享统计审计服务
    } // 拦截器初始化结束

    @Override // 实现请求处理前的身份验证
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) { // 在控制器运行前建立请求身份
        UserContext.clear(request); // 每次进入都先清理旧属性以避免分派复用身份
        String path = request.getRequestURI().substring(request.getContextPath().length()); // 获取去掉部署上下文后的精确路径
        String method = request.getMethod(); // 获取实际请求方法以限制公开接口范围
        List<String> authorizationHeaders = Collections.list(request.getHeaders("Authorization")); // 同时读取全部登录认证头以拒绝重复输入
        List<String> keyHeaders = Collections.list(request.getHeaders("X-API-Key")); // 同时读取全部密钥认证头以拒绝歧义输入
        if (!authorizationHeaders.isEmpty() && !keyHeaders.isEmpty()) { // 任一路由都不得混用两种认证方式
            throw new HttpException(400, 40001, "不能同时使用两种认证方式"); // 在解析凭证前明确拒绝混合认证
        } // 混合认证检查结束
        if ((("GET".equals(method) && "/v1/health".equals(path)) || ("POST".equals(method) && "/v1/auth/login".equals(path))) && keyHeaders.isEmpty()) { // 仅允许没有密钥认证的指定公开接口免登录认证
            return true; // 健康检查和登录请求进入对应控制器
        } // 精确公开接口检查结束
        try { // 保证认证、权限或限流失败时立即清理已建立的属性
            if (!keyHeaders.isEmpty()) { // 明确选择密钥认证分支且不允许回退登录令牌
                authenticateKey(request, response, path, method, keyHeaders); // 完成有效密钥、用户、路由、空间与限流检查
                return true; // 所有密钥检查成功后允许业务执行
            } // 密钥认证分支结束
            if (authorizationHeaders.size() != 1) { // 登录认证头必须存在且不能重复
                throw unauthorized(); // 缺失或重复认证头统一拒绝
            } // 登录认证头数量检查结束
            String authorization = authorizationHeaders.getFirst(); // 获取唯一的登录认证头值
            if (authorization.length() <= 7 || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) { // 验证持有者令牌格式
                throw unauthorized(); // 不接受其他认证方案或空令牌
            } // 登录认证方案检查结束
            String credential = authorization.substring(7); // 取得 Bearer 后的完整凭证
            if ("POST".equals(method) && "/mcp".equals(path) && credential.matches("ak_[A-Za-z0-9_-]{43}")) { // MCP 客户端常用 Bearer 头承载 API Key，前缀可无歧义区分 JWT
                authenticateKey(request, response, path, method, List.of(credential)); // 复用密钥认证、空间、限流与审计链路，不扩大管理接口权限
                return true; // Bearer 形式的 MCP 工具令牌认证成功
            } // MCP Bearer API Key 兼容分支结束
            long userId = jwtUtil.parseUserId(credential); // 验证完整登录令牌并读取用户主键
            requireUser(userId); // 删除用户后令牌立即失效
            UserContext.set(request, userId); // 仅在验证成功后写入请求上下文
            return true; // 允许受保护接口继续执行
        } catch (RuntimeException exception) { // 前置拦截失败时框架不会调用本拦截器完成回调
            if (UserContext.keyId(request) != null && exception instanceof HttpException failure) { // 仅在已识别有效 Key 的拒绝路径记录审计
                if (path.equals("/v1/ingest") || path.endsWith("/access") && "POST".equals(method)) { // 写入类拒绝进入写入日志
                    audit.recordIngest(UserContext.currentId(request), UserContext.keyId(request), UserContext.space(request), "rejected", failure.getStatus(), 0, 0); // 不保留原始凭证或输入正文
                } else { // 其他已识别请求使用查询统计
                    audit.recordQuery(UserContext.currentId(request), UserContext.keyId(request), UserContext.space(request), "rejected", failure.getStatus(), 0, 0); // 权限不足与限流也有可追溯状态
                } // 结束审计类别选择
            } // 结束已识别失败审计
            UserContext.clear(request); // 主动清除失败请求中已写入的身份与密钥授权
            throw exception; // 保持原统一异常状态与业务码
        } // 认证失败上下文清理结束
    } // 请求前置认证结束

    private void authenticateKey(HttpServletRequest request, HttpServletResponse response, String path, String method, List<String> headers) { // 执行严格单密钥认证与最小路由授权
        if (headers.size() != 1) { // 多个密钥头不得由代理或容器隐式合并
            throw unauthorized(); // 重复密钥头返回统一认证失败
        } // 密钥头数量检查结束
        ApiKeyService.Identity identity = apiKeyService.authenticate(headers.getFirst()); // 检查格式、摘要、吊销状态与空间配置
        requireUser(identity.userId()); // 密钥拥有者删除后立即拒绝该密钥
        UserContext.set(request, identity.userId()); // 建立与登录身份一致的当前用户属性
        UserContext.setKey(request, identity.id(), identity.space(), identity.scope(), identity.capabilities(), identity.spaceGrants()); // 绑定经数据库验证的密钥编号、空间、档位、工具能力与按空间权限
        boolean models = "GET".equals(method) && "/v1/models".equals(path); // 模型发现仅允许读取请求
        boolean retrieve = "POST".equals(method) && "/v1/retrieve".equals(path); // 检索接口仅允许规定的提交方法
        boolean ingest = "POST".equals(method) && "/v1/ingest".equals(path); // 写入接口仅允许规定的提交方法
        boolean ingestStatus = "GET".equals(method) && ("/v1/ingest".equals(path) || path.matches("/v1/ingest/[^/]+")); // AI 只能按 Key 归属查询自己提交的审批结果，永不返回正文
        boolean vaultHash = "GET".equals(method) && "/v1/vault/hash".equals(path); // 更新已有文档前取得当前基线摘要，不返回正文
        boolean vaultDocument = "GET".equals(method) && "/v1/vault/document".equals(path); // 读 Key 可以读取绑定空间内整篇正文
        boolean data = "GET".equals(method) && path.startsWith("/v1/data/"); // 受控结构化只读，不暴露原始 SQL
        boolean chat = "POST".equals(method) && "/v1/chat".equals(path); // 对话接口仅允许规定的提交方法
        boolean access = ("GET".equals(method) || "POST".equals(method)) && path.matches("/v1/spaces/[^/]+/access"); // 授权检查只开放单个空间路径与读写方法
        boolean mcp = "POST".equals(method) && "/mcp".equals(path); // MCP 客户端使用同一 Key 身份，仅开放内建只读工具
        if (!(models || retrieve || ingest || ingestStatus || vaultHash || vaultDocument || data || chat || access || mcp)) { // 所有人设、密钥和其他管理路由均拒绝密钥认证
            throw new HttpException(403, 40301, "该认证方式无权访问此接口"); // 不将有效密钥扩大为管理凭证
        } // 密钥业务路由白名单检查结束
        String requiredScope = ingest || access && "POST".equals(method) ? "write" : "read"; // 写入与写授权检查要求写权限，状态、摘要、检索、对话和 MCP 只要求读权限
        scopeChecker.requireBinding(request, requiredScope); // 先校验凭证自身权限档位；目标空间在读取正文后由业务再次校验
        String[] spaces = request.getParameterValues("space"); // 查询串或已解析表单中的空间能够在不读取正文流的情况下校验
        if (spaces != null) { // 所有显式空间参数都必须符合绑定空间以避免重复参数歧义
            for (String space : spaces) { // 逐个检查参数而不只信任容器选择的第一个值
                scopeChecker.require(request, space, requiredScope); // 未知空间、空空间与跨空间统一拒绝
            } // 显式空间参数遍历结束
        } // 可见空间参数检查结束
        Object variables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE); // 读取框架已经解析的路径变量以避免手工解码歧义
        if (access && variables instanceof java.util.Map<?, ?> values && values.get("space") instanceof String space) { // 对授权检查路径提前验证逻辑空间
            scopeChecker.require(request, space, requiredScope); // 控制器仍会进行相同的正式权限检查
        } // 路径空间预检结束
        limiter.require(request, response); // 仅在有效密钥与路由权限通过后消费对应令牌桶
    } // 密钥前置认证与权限校验结束

    private void requireUser(long userId) { // 验证两类认证主体对应的用户仍存在
        if (userMapper.findById(userId).isEmpty()) { // 防止已删除用户继续访问下游业务
            throw unauthorized(); // 不向客户端暴露用户是否存在
        } // 认证用户存在性检查结束
    } // 用户存在性检查结束

    @Override // 实现请求完成后的身份清理
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception exception) { // 无论控制器成功或失败都清除身份
        UserContext.clear(request); // 移除全部用户、密钥、空间与权限请求属性
    } // 请求完成回调结束

    private static HttpException unauthorized() { // 集中构造认证头错误
        return new HttpException(401, 40101, "认证失败，请重新登录"); // 与登录令牌错误采用相同客户端响应
    } // 认证异常构造结束
} // 双认证方式拦截器结束
