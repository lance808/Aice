package com.aice.gateway.key; // 声明密钥管理接口所在包

import com.aice.gateway.auth.UserContext; // 引入可信请求身份读取工具
import com.aice.gateway.common.ApiResponse; // 引入统一接口响应外壳
import com.aice.gateway.common.HttpException; // 引入管理接口权限异常
import jakarta.servlet.http.HttpServletRequest; // 引入当前请求参数类型
import jakarta.servlet.http.HttpServletResponse; // 引入禁止缓存响应头设置接口
import java.util.List; // 引入元数据列表响应类型
import org.springframework.http.HttpStatus; // 引入创建成功状态常量
import org.springframework.web.bind.annotation.DeleteMapping; // 引入吊销接口映射注解
import org.springframework.web.bind.annotation.GetMapping; // 引入列表接口映射注解
import org.springframework.web.bind.annotation.PathVariable; // 引入资源标识绑定注解
import org.springframework.web.bind.annotation.PostMapping; // 引入创建接口映射注解
import org.springframework.web.bind.annotation.RequestBody; // 引入创建请求体绑定注解
import org.springframework.web.bind.annotation.RequestMapping; // 引入资源基础路径映射注解
import org.springframework.web.bind.annotation.ResponseStatus; // 引入响应状态声明注解
import org.springframework.web.bind.annotation.RestController; // 引入控制器注册注解

@RestController // 注册使用统一响应结构的密钥管理接口
@RequestMapping("/v1/api-keys") // 所有密钥管理操作统一位于版本化资源路径
public class ApiKeyController { // 管理入口仅允许登录令牌身份
    private final ApiKeyService service; // 保存密钥生命周期业务依赖

    public ApiKeyController(ApiKeyService service) { // 通过构造器注入密钥业务服务
        this.service = service; // 保存唯一业务入口
    } // 控制器初始化结束

    @PostMapping // 创建当前用户的单空间密钥
    @ResponseStatus(HttpStatus.CREATED) // 创建成功返回标准创建状态
    public ApiResponse<ApiKeyService.Created> create(HttpServletRequest request, HttpServletResponse response, @RequestBody ApiKeyService.CreateRequest body) { // 明文只随本次创建响应返回
        long userId = jwtUser(request); // 在控制器层再次保证仅使用登录令牌
        response.setHeader("Cache-Control", "no-store"); // 禁止浏览器与代理缓存唯一明文响应
        response.setHeader("Pragma", "no-cache"); // 为旧代理提供明确的不缓存提示
        return ApiResponse.ok(service.create(userId, body)); // 业务层仅将摘要写入库中
    } // 密钥创建接口结束

    @GetMapping // 列出当前用户拥有的密钥元数据
    public ApiResponse<List<ApiKeyService.Metadata>> list(HttpServletRequest request) { // 列表响应类型不含摘要和明文属性
        return ApiResponse.ok(service.list(jwtUser(request))); // 只以可信认证用户编号过滤查询
    } // 密钥列表接口结束

    @DeleteMapping("/{id}") // 吊销指定编号的所属密钥
    public ApiResponse<Void> revoke(HttpServletRequest request, @PathVariable("id") long id) { // 路径编号不能替代用户归属验证
        service.revoke(jwtUser(request), id); // 在业务层执行归属判断与幂等吊销
        return ApiResponse.ok(); // 保持统一成功外壳且不再返回任何密钥内容
    } // 密钥吊销接口结束

    private static long jwtUser(HttpServletRequest request) { // 防止控制器被直接调用时绕过管理权限约束
        long userId = UserContext.currentId(request); // 首先要求当前请求已经通过身份认证
        if (UserContext.keyId(request) != null) { // 密钥身份不得创建、列出或吊销管理资源
            throw new HttpException(403, 40301, "该认证方式无权访问此接口"); // 不披露管理路由内部信息
        } // 管理身份检查结束
        return userId; // 返回已经验证的登录用户编号
    } // 登录身份读取结束
} // 密钥管理控制器结束
