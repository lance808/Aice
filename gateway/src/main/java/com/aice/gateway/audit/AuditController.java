package com.aice.gateway.audit; // 审计查询接口所属模块
import com.aice.gateway.auth.UserContext; // 读取可信用户身份
import com.aice.gateway.common.ApiResponse; // 复用统一响应外壳
import jakarta.servlet.http.HttpServletRequest; // 传递请求身份
import java.util.List; // 表达多条审计结果
import java.util.Map; // 返回安全数据库字段
import org.springframework.web.bind.annotation.GetMapping; // 声明只读查询
import org.springframework.web.bind.annotation.RequestParam; // 接收可选时间过滤参数
import org.springframework.web.bind.annotation.RestController; // 注册 JSON 控制器
@RestController // 仅 JWT 管理用户可读取自己的审计
public class AuditController { // 不接受客户端指定用户编号
    private final AuditService audit; // 注入异步审计和查询服务
    public AuditController(AuditService audit) { // 保存构造器依赖
        this.audit = audit; // 保留唯一审计入口
    } // 结束构造器
    @GetMapping("/v1/audit/query-logs") // 检索与问答日志查询
    public ApiResponse<List<Map<String, Object>>> queries(HttpServletRequest request, @RequestParam(required = false) String from, @RequestParam(required = false) String to) { // ISO UTC 时间参数可省略
        return ApiResponse.ok(audit.query(UserContext.currentId(request), false, from, to)); // 绑定当前用户，最多返回五百条
    } // 结束查询日志接口
    @GetMapping("/v1/audit/ingest-logs") // 写入调用日志查询
    public ApiResponse<List<Map<String, Object>>> ingests(HttpServletRequest request, @RequestParam(required = false) String from, @RequestParam(required = false) String to) { // 采用相同时间区间语义
        return ApiResponse.ok(audit.query(UserContext.currentId(request), true, from, to)); // 所有权由服务 SQL 强制限定
    } // 结束写入日志接口
} // 结束审计控制器
