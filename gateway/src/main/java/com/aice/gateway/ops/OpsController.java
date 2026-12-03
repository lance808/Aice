package com.aice.gateway.ops; // 声明第八周运维任务HTTP管理入口

import com.aice.gateway.auth.UserContext; // 当前用户只能从已验证身份中读取
import com.aice.gateway.common.ApiResponse; // 使用既有统一响应外壳
import com.aice.gateway.common.HttpException; // 明确拒绝Key管理请求
import com.aice.gateway.index.ReindexService; // 复用持久化且串行执行的任务服务
import com.aice.gateway.key.ScopeChecker; // 创建任务之前执行空间写权限验证
import jakarta.servlet.http.HttpServletRequest; // 获取请求中的可信认证属性
import java.util.List; // 返回本人任务列表
import java.util.Map; // 保留持久任务服务的公共字段
import org.springframework.http.HttpStatus; // 使用标准异步接受状态
import org.springframework.web.bind.annotation.GetMapping; // 声明本人任务只读端点
import org.springframework.web.bind.annotation.PathVariable; // 接收不可预测任务编号
import org.springframework.web.bind.annotation.PostMapping; // 显式提交索引操作
import org.springframework.web.bind.annotation.RequestBody; // 只接收空间和重建类型字段
import org.springframework.web.bind.annotation.ResponseStatus; // 接受任务后明确返回二百零二
import org.springframework.web.bind.annotation.RestController; // 注册运维JSON控制器

@RestController // 现有JWT拦截器首先限制管理路由身份
public class OpsController { // 所有查询归属与执行状态以持久任务服务为准
    public record ReindexRequest(String space, Boolean full, Boolean vector, String note) {} // 空间、方式、向量开关与备注都可省略
    private final ScopeChecker scopes; // 保存既有空间授权组件
    private final ReindexService tasks; // 所有请求共享唯一索引任务队列

    public OpsController(ScopeChecker scopes, ReindexService tasks) { // 构造器只注入既有业务依赖
        this.scopes = scopes; // 不复制授权判断
        this.tasks = tasks; // 不在请求线程直接访问上游索引端点
    } // 结束控制器初始化

    @PostMapping("/v1/ops/reindex") // 手动接受单空间重建任务
    @ResponseStatus(HttpStatus.ACCEPTED) // 已持久化接受的异步任务返回二百零二
    public ApiResponse<Map<String, Object>> reindex(HttpServletRequest request, @RequestBody(required = false) ReindexRequest body) { // 不允许客户端指定owner或任务编号
        long userId = jwtUser(request); // 首先验证为真实登录管理身份
        String space = body == null ? null : body.space(); // 空请求不得扩大为所有空间
        scopes.require(request, space, "write"); // 必须先通过空间写权限再产生任务
        boolean full = body == null || body.full() == null || body.full(); // 省略请求或方式字段默认完整重建
        return ApiResponse.ok(tasks.start(userId, space, full, body == null ? null : body.vector(), body == null ? null : body.note(), null)); // 空间、方式、向量与备注都进入持久任务
    } // 结束索引任务接受

    @PostMapping("/v1/ops/tasks/{id}/retry") // 失败任务按原参数重试
    @ResponseStatus(HttpStatus.ACCEPTED) // 新任务同样异步接受
    public ApiResponse<Map<String, Object>> retry(HttpServletRequest request, @PathVariable String id) { // 只接受任务编号
        return ApiResponse.ok(tasks.retry(jwtUser(request), id)); // 归属与状态由任务服务校验
    } // 结束任务重试

    @PostMapping("/v1/ops/tasks/{id}/cancel") // 取消尚未开始执行的排队任务
    public ApiResponse<Map<String, Object>> cancel(HttpServletRequest request, @PathVariable String id) { // 只接受任务编号
        return ApiResponse.ok(tasks.cancel(jwtUser(request), id)); // 已经开始执行的任务会返回冲突
    } // 结束任务取消

    @GetMapping("/v1/ops/tasks/{id}") // 单任务读取仅面向当前登录用户
    public ApiResponse<Map<String, Object>> task(HttpServletRequest request, @PathVariable String id) { // 任意任务编号仍受owner限定查询
        return ApiResponse.ok(tasks.get(jwtUser(request), id)); // 不存在与其他用户任务由服务统一返回四百零四
    } // 结束本人单任务查询

    @GetMapping("/v1/ops/tasks") // 返回本人有限历史任务列表
    public ApiResponse<List<Map<String, Object>>> tasks(HttpServletRequest request) { // 不接受用户编号查询参数
        return ApiResponse.ok(tasks.list(jwtUser(request))); // 数据库查询始终绑定当前认证用户
    } // 结束本人任务列表

    private static long jwtUser(HttpServletRequest request) { // 管理身份约束在控制器内再次明确执行
        long userId = UserContext.currentId(request); // 未认证请求不可利用空Key属性
        if (UserContext.keyId(request) != null) { // 任意空间和权限档位的Key都不能管理任务
            throw new HttpException(403, 40301, "该认证方式无权访问此接口"); // 不将业务Key提升为管理员凭证
        } // 结束Key管理拒绝
        return userId; // 只有可信JWT主体可用于任务归属
    } // 结束JWT身份读取
} // 结束运维任务控制器
