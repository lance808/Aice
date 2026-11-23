package com.aice.gateway.key; // 声明统一空间与最小权限校验组件所在包

import com.aice.gateway.auth.UserContext; // 引入已经完成认证的用户与密钥属性
import jakarta.servlet.http.HttpServletRequest; // 引入当前请求授权上下文类型
import org.springframework.stereotype.Component; // 引入容器组件注册注解

@Component // 将未来业务接口共用的授权入口注册到容器
public class ScopeChecker { // 登录令牌可访问配置空间且密钥只能访问绑定空间
    private final SpaceResolver resolver; // 保存唯一空间白名单与目录安全校验入口

    public ScopeChecker(SpaceResolver resolver) { // 通过构造器注入空间校验组件
        this.resolver = resolver; // 保持所有业务接口使用相同授权边界
    } // 权限检查器初始化结束

    public void require(HttpServletRequest request, String space, String requiredScope) { // 为检索、写入与问答接口执行统一空间授权
        UserContext.currentId(request); // 未认证请求不可借用空密钥属性获得登录令牌权限
        resolver.requireAllowed(space); // 未知空间与非法真实目录一律返回统一权限拒绝
        if (!("read".equals(requiredScope) || "write".equals(requiredScope))) { // 防止业务调用方传入未知权限导致意外放行
            throw SpaceResolver.forbidden(); // 对未知权限需求采用拒绝策略
        } // 需求权限枚举检查结束
        if (UserContext.keyId(request) == null) { // 已验证的登录令牌保留所有配置空间访问能力
            return; // 空间白名单检查完成后允许登录用户访问
        } // 登录令牌身份检查结束
        String grantedScope = UserContext.scope(request); // 读取认证时固定的密钥权限
        if (!space.equals(UserContext.space(request)) || !("write".equals(grantedScope) || "read".equals(grantedScope) && "read".equals(requiredScope))) { // 写权限包含读权限但任何密钥都不得跨空间
            throw SpaceResolver.forbidden(); // 所有空间与权限差异采用统一响应
        } // 密钥空间和权限检查结束
    } // 统一空间授权结束
} // 业务权限检查组件结束
