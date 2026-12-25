package com.aice.gateway.auth; // 包声明：认证模块中的请求用户上下文

import com.aice.gateway.common.HttpException; // 引入统一未认证异常
import jakarta.servlet.http.HttpServletRequest; // 引入请求对象以保存请求级身份
import java.util.Collections; // 引入不可变映射包装
import java.util.LinkedHashMap; // 保留授权空间顺序
import java.util.Map; // 保存按空间分配的权限

public final class UserContext { // 提供不依赖线程局部变量的请求身份工具

    private static final String USER_ID_ATTRIBUTE = UserContext.class.getName() + ".userId"; // 使用类全名降低请求属性命名冲突风险
    private static final String KEY_ID_ATTRIBUTE = UserContext.class.getName() + ".keyId"; // 单独保存可空的密钥认证标识
    private static final String SPACE_ATTRIBUTE = UserContext.class.getName() + ".space"; // 保存密钥绑定的逻辑空间
    private static final String SCOPE_ATTRIBUTE = UserContext.class.getName() + ".scope"; // 保存密钥允许的权限档位
    private static final String CAPABILITIES_ATTRIBUTE = UserContext.class.getName() + ".capabilities"; // 保存工具声明的细粒度能力
    private static final String SPACE_GRANTS_ATTRIBUTE = UserContext.class.getName() + ".spaceGrants"; // 保存按空间拆分的最小权限

    public record SpaceGrant(String space, boolean canRead, boolean canWrite, boolean canDelete) { // 单个空间的稳定权限快照
        public boolean permits(String requiredScope) { // 统一解释读取、写入与删除的包含关系
            return switch (requiredScope) {
                case "read" -> canRead || canWrite || canDelete;
                case "write" -> canWrite || canDelete;
                case "delete" -> canDelete;
                default -> false;
            };
        } // 结束权限判断
    } // 结束空间权限记录

    private UserContext() { // 隐藏构造器以明确静态工具用途
    } // 私有构造器结束

    public static long currentId(HttpServletRequest request) { // 从当前请求读取已验证的用户主键
        Object value = request.getAttribute(USER_ID_ATTRIBUTE); // 获取拦截器写入的身份属性
        if (!(value instanceof Long userId) || userId <= 0) { // 拒绝缺失或类型不正确的上下文
            throw new HttpException(401, 40101, "认证失败，请重新登录"); // 使直接访问受保护业务也得到明确认证错误
        } // 请求身份检查结束
        return userId; // 返回只属于当前请求的用户主键
    } // 请求身份读取结束

    public static void set(HttpServletRequest request, long userId) { // 在令牌验证通过后写入请求身份
        if (userId <= 0) { // 防止错误调用写入无效主键
            throw new IllegalArgumentException("用户ID必须大于0"); // 提示内部调用方修正参数
        } // 用户主键检查结束
        clear(request); // 写入新用户身份前清除可能残留的密钥授权属性
        request.setAttribute(USER_ID_ATTRIBUTE, userId); // 将身份绑定到请求而非共享工作线程
    } // 请求身份写入结束

    public static Long keyId(HttpServletRequest request) { // 读取当前请求的密钥编号且登录令牌身份返回空值
        Object value = request.getAttribute(KEY_ID_ATTRIBUTE); // 读取认证拦截器写入的密钥属性
        return value instanceof Long keyId ? keyId : null; // 不将错误类型当作有效密钥编号
    } // 密钥编号读取结束

    public static String space(HttpServletRequest request) { // 读取密钥绑定的空间且登录令牌身份返回空值
        Object value = request.getAttribute(SPACE_ATTRIBUTE); // 读取请求级空间属性
        return value instanceof String space ? space : null; // 返回可空的逻辑空间名称
    } // 认证空间读取结束

    public static String scope(HttpServletRequest request) { // 读取密钥权限且登录令牌身份返回空值
        Object value = request.getAttribute(SCOPE_ATTRIBUTE); // 读取请求级权限属性
        return value instanceof String scope ? scope : null; // 返回可空的权限档位
    } // 认证权限读取结束

    public static String capabilities(HttpServletRequest request) { // 读取工具声明的能力 JSON
        Object value = request.getAttribute(CAPABILITIES_ATTRIBUTE); // 读取请求级能力属性
        return value instanceof String capabilities ? capabilities : null; // 普通 Key 返回空值
    } // 认证能力读取结束

    public static Map<String, SpaceGrant> spaceGrants(HttpServletRequest request) { // 读取按空间权限；旧令牌返回空映射
        Object value = request.getAttribute(SPACE_GRANTS_ATTRIBUTE); // 读取认证阶段写入的可信映射
        if (!(value instanceof Map<?, ?> map)) { // 普通 Key 与登录令牌没有按空间拆分
            return Map.of();
        } // 结束映射类型检查
        Map<String, SpaceGrant> grants = new LinkedHashMap<>();
        map.forEach((space, grant) -> {
            if (space instanceof String id && grant instanceof SpaceGrant item) {
                grants.put(id, item);
            }
        });
        return Collections.unmodifiableMap(grants);
    } // 按空间权限读取结束

    public static void setKey(HttpServletRequest request, long keyId, String space, String scope) { // 兼容只带粗粒度档位的内部调用
        setKey(request, keyId, space, scope, null); // 缺少工具能力时退化为空能力集合
    } // 兼容重载结束

    public static void setKey(HttpServletRequest request, long keyId, String space, String scope, String capabilities) { // 在用户身份已建立后补充经过验证的密钥授权
        setKey(request, keyId, space, scope, capabilities, Map.of());
    } // 结束兼容重载

    public static void setKey(HttpServletRequest request, long keyId, String space, String scope, String capabilities,
            Map<String, SpaceGrant> spaceGrants) { // 写入完整认证上下文
        currentId(request); // 要求密钥授权始终依附于已经认证的用户身份
        if (keyId <= 0 || space == null || space.isBlank() || !("read".equals(scope) || "write".equals(scope))) { // 防止内部调用写入不完整或非法密钥身份
            throw new IllegalArgumentException("密钥上下文参数不合法"); // 只提示内部参数错误而不输出实际输入
        } // 密钥上下文参数检查结束
        request.setAttribute(KEY_ID_ATTRIBUTE, keyId); // 将密钥编号绑定到当前请求
        request.setAttribute(SPACE_ATTRIBUTE, space); // 将逻辑空间绑定到当前请求
        request.setAttribute(SCOPE_ATTRIBUTE, scope); // 将权限档位绑定到当前请求
        request.setAttribute(CAPABILITIES_ATTRIBUTE, capabilities == null ? "" : capabilities); // 保存工具声明的细粒度能力
        request.setAttribute(SPACE_GRANTS_ATTRIBUTE, spaceGrants == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(spaceGrants))); // 保存不可变空间权限
    } // 密钥授权写入结束

    public static void clear(HttpServletRequest request) { // 显式清理全部请求身份与授权
        request.removeAttribute(USER_ID_ATTRIBUTE); // 防止重复分派时读取到上次校验的属性
        request.removeAttribute(KEY_ID_ATTRIBUTE); // 清除密钥编号以免误判认证方式
        request.removeAttribute(SPACE_ATTRIBUTE); // 清除密钥绑定的空间
        request.removeAttribute(SCOPE_ATTRIBUTE); // 清除密钥的权限档位
        request.removeAttribute(CAPABILITIES_ATTRIBUTE); // 清除工具能力声明
        request.removeAttribute(SPACE_GRANTS_ATTRIBUTE); // 清除按空间最小权限
    } // 请求身份清理结束
} // 用户上下文工具结束
