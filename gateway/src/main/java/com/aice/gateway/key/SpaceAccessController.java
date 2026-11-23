package com.aice.gateway.key; // 声明显式空间授权检查接口所在包

import com.aice.gateway.audit.AuditService; // 引入异步查询与写入审计服务
import com.aice.gateway.auth.UserContext; // 引入可信用户与密钥认证上下文
import com.aice.gateway.common.ApiResponse; // 引入统一成功响应外壳
import com.aice.gateway.common.HttpException; // 引入可记录状态的业务权限异常
import jakarta.servlet.http.HttpServletRequest; // 引入当前请求授权上下文
import java.util.concurrent.TimeUnit; // 引入单调耗时的毫秒换算工具
import org.springframework.web.bind.annotation.GetMapping; // 引入读授权检查映射注解
import org.springframework.web.bind.annotation.PathVariable; // 引入逻辑空间路径绑定注解
import org.springframework.web.bind.annotation.PostMapping; // 引入写授权检查映射注解
import org.springframework.web.bind.annotation.RequestMapping; // 引入统一空间资源路径映射注解
import org.springframework.web.bind.annotation.RestController; // 引入接口组件注册注解

@RestController // 注册显式空间权限检查接口
@RequestMapping("/v1/spaces/{space}/access") // 空间名称始终使用逻辑白名单标识
public class SpaceAccessController { // 只确认空间授权并异步记录检查结果
    public record Access(String space, String scope) {} // 响应只包含逻辑空间与当前身份拥有的权限
    private final ScopeChecker checker; // 保存与未来业务接口共用的权限检查器
    private final AuditService audit; // 保存不阻塞响应的审计入口

    public SpaceAccessController(ScopeChecker checker, AuditService audit) { // 通过构造器注入权限检查和异步审计组件
        this.checker = checker; // 保存统一授权组件
        this.audit = audit; // 保存统一审计组件
    } // 授权检查控制器初始化结束

    @GetMapping // 读取授权检查要求至少拥有读权限
    public ApiResponse<Access> read(HttpServletRequest request, @PathVariable("space") String space) { // 读取当前身份是否能够访问指定空间
        return check(request, space, "read"); // 登录令牌与写密钥均可通过读检查
    } // 读授权接口结束

    @PostMapping // 写入授权检查要求拥有写权限
    public ApiResponse<Access> write(HttpServletRequest request, @PathVariable("space") String space) { // 写授权检查无需读取业务正文
        return check(request, space, "write"); // 仅读密钥由统一检查器拒绝
    } // 写授权接口结束

    private ApiResponse<Access> check(HttpServletRequest request, String space, String requiredScope) { // 统一授权检查与成功失败审计流程
        long started = System.nanoTime(); // 使用单调时钟记录授权检查耗时
        long userId = UserContext.currentId(request); // 审计使用已经验证的用户编号
        Long keyId = UserContext.keyId(request); // 登录令牌身份允许没有密钥编号
        int status = 200; // 成功授权检查固定记录成功状态
        try { // 将业务权限拒绝状态同步给异步审计入口
            checker.require(request, space, requiredScope); // 执行配置白名单、空间隔离与权限包含检查
            String grantedScope = keyId == null ? "write" : UserContext.scope(request); // 登录用户具备配置空间写权限而密钥返回实际档位
            return ApiResponse.ok(new Access(space, grantedScope)); // 返回明确授权检查结果而不执行真实检索或写入
        } catch (HttpException exception) { // 保持权限错误的原始统一响应
            status = exception.getStatus(); // 审计记录实际拒绝状态
            throw exception; // 继续交给统一异常处理器生成响应
        } finally { // 成功与业务拒绝都尝试异步提交审计
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started); // 将单调经过时间转换为日志毫秒字段
            if ("write".equals(requiredScope)) { // 写授权检查进入写入审计流
                audit.recordIngest(userId, keyId, space, "space-access", status, durationMs, 0); // 不等待审计线程以保护主请求延迟
            } else { // 读授权检查进入查询审计流
                audit.recordQuery(userId, keyId, space, "space-access", status, durationMs, 0); // 不保存请求凭证且不等待异步落库
            } // 审计类型选择结束
        } // 授权检查与审计提交结束
    } // 通用授权检查流程结束
} // 显式空间授权检查控制器结束
