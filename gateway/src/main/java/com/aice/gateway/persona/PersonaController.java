package com.aice.gateway.persona; // 包声明：人设模块的接口层

import com.aice.gateway.auth.UserContext; // 引入认证上下文，从可信请求属性取得当前用户
import com.aice.gateway.common.ApiResponse; // 引入项目已有的统一响应外壳
import jakarta.servlet.http.HttpServletRequest; // 引入请求类型供用户上下文读取认证结果
import java.util.List; // 引入列表类型描述列表、历史和审计响应
import org.springframework.http.HttpStatus; // 引入状态常量以表达创建成功
import org.springframework.web.bind.annotation.DeleteMapping; // 引入删除请求映射
import org.springframework.web.bind.annotation.GetMapping; // 引入读取请求映射
import org.springframework.web.bind.annotation.PathVariable; // 引入路径变量绑定注解
import org.springframework.web.bind.annotation.PostMapping; // 引入创建请求映射
import org.springframework.web.bind.annotation.PutMapping; // 引入全量更新请求映射
import org.springframework.web.bind.annotation.RequestBody; // 引入请求体绑定注解
import org.springframework.web.bind.annotation.RequestMapping; // 引入统一资源路径映射
import org.springframework.web.bind.annotation.ResponseStatus; // 引入成功状态码声明注解
import org.springframework.web.bind.annotation.RestController; // 引入接口控制器注解

@RestController // 声明返回统一响应的接口控制器
@RequestMapping("/v1/personas") // 人设接口统一使用版本化复数资源路径
public class PersonaController { // 控制器只负责认证身份传递和请求响应适配
    private final PersonaService service; // 事务业务服务依赖

    public PersonaController(PersonaService service) { // 构造器注入人设业务服务
        this.service = service; // 保存业务调用入口
    } // 控制器构造器结束

    @PostMapping // 创建当前用户的人设
    @ResponseStatus(HttpStatus.CREATED) // 创建成功返回创建状态和完整资源
    public ApiResponse<PersonaResponse> create(HttpServletRequest request, @RequestBody PersonaCreateRequest body) { // 接收驼峰字段的创建请求
        return ApiResponse.ok(service.create(UserContext.currentId(request), body)); // 用户标识只取认证上下文，禁止请求体指定所属用户
    } // 创建接口结束

    @GetMapping // 返回当前用户未删除的人设列表
    public ApiResponse<List<PersonaResponse>> list(HttpServletRequest request) { // 列表接口无需客户端提供用户条件
        return ApiResponse.ok(service.list(UserContext.currentId(request))); // 数据库层使用当前认证用户进行隔离
    } // 列表接口结束

    @GetMapping("/{id}") // 查询单个人设详情
    public ApiResponse<PersonaResponse> get(HttpServletRequest request, @PathVariable("id") long id) { // 显式绑定人设路径标识
        return ApiResponse.ok(service.get(UserContext.currentId(request), id)); // 非所属和已删除资源均由业务层返回未找到
    } // 详情接口结束

    @PutMapping("/{id}") // 按必填版本执行乐观锁全量更新
    public ApiResponse<PersonaResponse> update(HttpServletRequest request, @PathVariable("id") long id, @RequestBody PersonaUpdateRequest body) { // 接收完整业务字段和当前版本
        return ApiResponse.ok(service.update(UserContext.currentId(request), id, body)); // 版本冲突由统一异常处理输出冲突响应
    } // 更新接口结束

    @DeleteMapping("/{id}") // 软删除人设并保留历史与审计
    public ApiResponse<Void> delete(HttpServletRequest request, @PathVariable("id") long id) { // 删除操作的版本比较由事务内读取决定
        service.delete(UserContext.currentId(request), id); // 同一事务内完成软删除、版本递增和审计
        return ApiResponse.ok(); // 保持项目统一响应外壳，成功数据为空
    } // 删除接口结束

    @GetMapping("/{id}/history") // 查询变更前快照，软删除后所有者仍可访问
    public ApiResponse<List<PersonaHistoryResponse>> history(HttpServletRequest request, @PathVariable("id") long id) { // 绑定需要查看历史的人设标识
        return ApiResponse.ok(service.history(UserContext.currentId(request), id)); // 返回按版本倒序排列的旧版本且不暴露用户标识
    } // 历史接口结束

    @GetMapping("/{id}/actions") // 查询创建、更新和删除操作审计
    public ApiResponse<List<PersonaActionResponse>> actions(HttpServletRequest request, @PathVariable("id") long id) { // 绑定需要查看审计的人设标识
        return ApiResponse.ok(service.actions(UserContext.currentId(request), id)); // 软删除后仍通过所有权验证并返回审计链
    } // 审计接口结束

    @PostMapping("/{id}/default") // 设置默认人设
    public ApiResponse<PersonaResponse> setDefault(HttpServletRequest request, @PathVariable("id") long id) { // 同一用户只保留一个默认
        return ApiResponse.ok(service.setDefault(UserContext.currentId(request), id)); // 不存在或已删除统一 404
    } // 默认人设接口结束
} // 人设接口控制器结束
