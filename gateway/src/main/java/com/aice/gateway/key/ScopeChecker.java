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

    public void requireBinding(HttpServletRequest request, String requiredScope) { // 只校验当前凭证自身的权限档位与绑定合法性
        UserContext.currentId(request); // 未认证请求不可借用空密钥属性
        requireScope(requiredScope); // 拒绝未知权限需求
        if (UserContext.keyId(request) == null) { // 登录令牌拥有全部配置空间
            return; // 绑定检查只针对外部 Key
        } // 登录令牌检查结束
        String bound = UserContext.space(request); // 认证阶段固定的绑定空间
        if (bound != null && !"*".equals(bound)) { // 单空间 Key 的绑定必须仍然存在于白名单
            resolver.requireAllowed(bound); // 配置移除空间后已有 Key 立即失效
        } // 单空间检查结束
    } // 凭证自身权限检查结束

    public void require(HttpServletRequest request, String space, String requiredScope) { // 为检索、写入与问答接口执行统一空间授权
        UserContext.currentId(request); // 未认证请求不可借用空密钥属性获得登录令牌权限
        requireScope(requiredScope); // 防止业务调用方传入未知权限导致意外放行
        if (space == null || space.isBlank() || "*".equals(space)) { // 通配符不是可访问的目标空间
            throw SpaceResolver.forbidden(); // 未知空间统一拒绝
        } // 目标空间格式检查结束
        resolver.requireAllowed(space); // 未知空间与非法真实目录一律返回统一权限拒绝
        if (UserContext.keyId(request) == null) { // 已验证的登录令牌保留所有配置空间访问能力
            return; // 空间白名单检查完成后允许登录用户访问
        } // 登录令牌身份检查结束
        String bound = UserContext.space(request); // 读取认证时固定的密钥空间绑定
        String grantedScope = UserContext.scope(request); // 读取认证时固定的密钥权限
        boolean spaceAllowed = "*".equals(bound) || space.equals(bound); // 全部空间绑定允许访问任意配置空间
        if (!spaceAllowed) { // 单空间 Key 不得跨空间
            throw SpaceResolver.forbidden(); // 统一空间拒绝
        } // 空间检查结束
        if ("delete".equals(requiredScope)) { // 删除需要显式的工具能力
            if (!"write".equals(grantedScope) || !hasCapability(UserContext.capabilities(request), "delete")) { // 写入 Key 默认不含删除
                throw SpaceResolver.forbidden(); // 未显式授权的删除统一拒绝
            } // 删除能力检查结束
            return; // 通过空间与删除能力检查
        } // 删除档位检查结束
        boolean scopeAllowed = "write".equals(grantedScope) || "read".equals(grantedScope) && "read".equals(requiredScope); // 写权限包含读权限
        if (!scopeAllowed) { // 读 Key 不得写入
            throw SpaceResolver.forbidden(); // 统一权限拒绝
        } // 权限档位检查结束
    } // 统一空间授权结束

    private static void requireScope(String requiredScope) { // 统一校验调用方声明的权限档位
        if (!("read".equals(requiredScope) || "write".equals(requiredScope) || "delete".equals(requiredScope))) { // 只接受三档最小权限
            throw SpaceResolver.forbidden(); // 对未知权限需求采用拒绝策略
        } // 需求权限枚举检查结束
    } // 权限档位检查结束

    private static boolean hasCapability(String json, String capability) { // 只从受控能力数组判断删除授权
        if (json == null || json.isBlank()) { // 普通 API Key 没有工具能力
            return false; // 默认不能删除
        } // 空能力检查结束
        for (String item : json.replace("[", "").replace("]", "").replace("\"", "").split(",")) { // 能力数组来自服务端写入
            if (capability.equals(item.trim())) { // 精确匹配能力名
                return true; // 找到显式授权
            } // 匹配检查结束
        } // 能力项遍历结束
        return false; // 未显式声明
    } // 能力解析结束
} // 业务权限检查组件结束
