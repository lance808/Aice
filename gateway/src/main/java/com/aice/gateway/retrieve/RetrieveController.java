package com.aice.gateway.retrieve; // 声明只提供鉴权、审计和Python结果透传的检索入口

import com.aice.gateway.audit.AuditService; // 复用现有异步查询审计契约
import com.aice.gateway.auth.UserContext; // 只从已认证的请求属性读取身份
import com.aice.gateway.common.ApiResponse; // 使用统一成功与失败响应外壳
import com.aice.gateway.common.HttpException; // 明确表达参数错误与上游状态
import com.aice.gateway.key.ScopeChecker; // 复用空间白名单与读权限检查
import jakarta.servlet.http.HttpServletRequest; // 取得当前请求的可信身份上下文
import java.util.List; // 仅为审计统计上游返回的命中数
import java.util.Map; // 原样包装Python的对象响应
import java.util.Set; // 固定允许的检索模式枚举
import java.util.concurrent.TimeUnit; // 将单调时钟耗时转换为毫秒
import org.springframework.web.bind.annotation.PostMapping; // 只开放契约规定的提交方法
import org.springframework.web.bind.annotation.RequestBody; // 将外部JSON绑定为明确的记录类型
import org.springframework.web.bind.annotation.RestController; // 将检索控制器注册为MVC接口

@RestController // 让统一异常处理器负责失败响应状态和外壳
public class RetrieveController { // Java侧不执行检索、融合或引用重建
    public record RetrieveRequest(String query, String space, Integer topK, String mode) {} // 使用包装整数区分缺省值并在业务入口安全处理空值
    private static final Set<String> MODES = Set.of("fts", "vector", "rrf"); // 只允许Python契约规定的三种模式
    private final ScopeChecker scopes; // 保存唯一的业务空间授权入口
    private final CapabilityClient client; // 保存受限的内部HTTP客户端
    private final AuditService audit; // 保存查询统计审计入口

    public RetrieveController(ScopeChecker scopes, CapabilityClient client, AuditService audit) { // 通过构造器注入真实鉴权、代理和审计依赖
        this.scopes = scopes; // 避免控制器自行复制权限判断
        this.client = client; // 所有上游状态转换集中到内部客户端
        this.audit = audit; // 不记录查询正文或任何认证材料
    } // 控制器构造结束

    @PostMapping("/v1/retrieve") // 对外仅开放版本化检索端点
    public ApiResponse<Map<String, Object>> retrieve(HttpServletRequest request, @RequestBody(required = false) RetrieveRequest body) { // 包装Python响应对象而不重塑公共字段
        long started = System.nanoTime(); // 使用单调时钟统计完整授权与代理耗时
        long userId = UserContext.currentId(request); // 要求已认证用户且不信任正文中的身份字段
        Long keyId = UserContext.keyId(request); // 登录令牌请求保持空密钥编号
        String space = body == null ? null : body.space(); // 正文中的逻辑空间必须重新执行正式授权
        int status = 500; // 未预期异常也必须以失败状态写入审计
        int hitCount = 0; // 所有失败默认没有成功命中
        try { // 用一个最终路径确保本次业务调用只提交一次审计
            scopes.require(request, space, "read"); // 先执行空间和最小读权限检查再接触上游
            if (body.query() == null || body.query().isBlank() || body.query().length() > 2000) { // 拒绝空查询和超过两千字符的输入
                throw new HttpException(400, 40001, "query不能为空且长度不能超过2000"); // 错误文本不回显用户问题
            } // 查询必填与长度校验结束
            int topK = body.topK() == null ? 5 : body.topK(); // 缺省或空包装值明确使用五条而不产生拆箱异常
            if (topK < 1 || topK > 50) { // 检索条数只能位于一至五十的闭区间
                throw new HttpException(400, 40001, "topK必须在1到50之间"); // 参数错误保留统一四百响应
            } // 命中数边界校验结束
            String mode = body.mode() == null ? "rrf" : body.mode(); // 未指定模式时采用融合检索契约默认值
            if (!MODES.contains(mode)) { // 空字符串和未知模式都不传给Python
                throw new HttpException(400, 40001, "mode必须为fts、vector或rrf"); // 不在异常中输出任意输入
            } // 检索模式校验结束
            Map<String, Object> payload = client.retrieve(body.query(), space, topK, mode); // 只代理已经授权且完成参数校验的检索请求
            hitCount = payload.get("chunks") instanceof List<?> chunks ? chunks.size() : 0; // 只读取命中数量而不更改上游字段
            status = 200; // 只有上游调用完整成功才记录成功状态
            return ApiResponse.ok(payload); // Python的chunks、嵌套来源元数据和mode原样置于统一外壳
        } catch (HttpException failure) { // 保留前置拒绝和上游五百零二、五百零三、五百零四状态
            status = failure.getStatus(); // 审计使用最终向客户端返回的HTTP状态
            throw failure; // 失败必须进入统一异常处理器而不能伪造成功结果
        } finally { // 授权失败、参数失败和代理失败都只经过这一处业务审计
            audit.recordQuery(userId, keyId, space == null ? "" : space, "retrieve", status, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), hitCount); // 只保存可信身份、空间、状态、耗时与条数
        } // 单次查询审计提交结束
    } // 检索接口结束
} // 检索控制器结束
