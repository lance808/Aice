package com.aice.gateway.chat; // 声明聊天与会话管理的公开网关入口

import com.aice.gateway.audit.AuditService; // 记录前置拒绝与引用统计的聊天审计
import com.aice.gateway.auth.UserContext; // 从已认证请求读取用户及密钥身份
import com.aice.gateway.common.ApiResponse; // 管理接口沿用统一JSON外壳
import com.aice.gateway.common.HttpException; // 前置验证失败由统一处理器输出JSON
import com.aice.gateway.key.ScopeChecker; // 复用统一空间与read权限校验
import com.aice.gateway.model.ModelConfigService; // 模型配置成为真实上游来源
import com.aice.gateway.ops.RuntimeSettings; // 问答权限与自定义提示词来自设置
import com.aice.gateway.persona.PersonaResponse; // 从数据库所属人设读取受控字段
import com.aice.gateway.persona.PersonaService; // 复用已有用户归属和软删除校验
import jakarta.servlet.http.HttpServletRequest; // 获取可信请求身份上下文
import java.util.List; // 表达当前用户会话与引用审计
import java.util.Map; // 组装仅来自可信人设的上游字段
import java.util.Set; // 固定公开检索模式白名单
import java.util.concurrent.TimeUnit; // 将完整业务耗时转换为毫秒
import org.springframework.http.MediaType; // 声明聊天返回标准事件流媒体类型
import org.springframework.web.bind.annotation.GetMapping; // 开放JWT会话管理读取
import org.springframework.web.bind.annotation.PathVariable; // 读取待访问会话标识
import org.springframework.web.bind.annotation.PostMapping; // 公开固定版本化聊天提交入口
import org.springframework.web.bind.annotation.RequestBody; // 绑定明确请求字段禁止外部任意人设
import org.springframework.web.bind.annotation.RestController; // 注册MVC控制器
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter; // 返回由后台虚拟线程驱动的SSE响应

@RestController // 不在控制器执行检索算法或调用外部模型
public class ChatController { // 仅承担前置验证、可信人设解析和代理任务交接
    public record ChatRequest(String query, String space, Integer topK, String mode, String model, Long personaId, String conversationId, Boolean web) {} // personaId必须是所属人设编号且history不接受外部传入；web是联网开关
    private static final Set<String> MODES = Set.of("fts", "vector", "rrf"); // 固定三种公开检索模式
    private final ScopeChecker scopes; // 保存统一空间权限组件
    private final PersonaService personas; // 保存已实现归属检查的人设服务
    private final ModelConfigService modelConfigs; // 模型配置成为真实上游来源
    private final ConversationService conversations; // 保存带租约的会话服务
    private final ChatProxy proxy; // 保存固定内部聊天代理
    private final AuditService audit; // 保存前置失败的单次审计入口
    private final RuntimeSettings settings; // 保存问答权限与提示词设置

    public ChatController(ScopeChecker scopes, PersonaService personas, ModelConfigService modelConfigs, ConversationService conversations, ChatProxy proxy, AuditService audit, RuntimeSettings settings) { // 容器注入已有服务与新增聊天服务
        this.scopes = scopes; // 所有授权沿用统一read规则
        this.personas = personas; // 不复制人设所有权判断
        this.modelConfigs = modelConfigs; // 模型必须来自数据库配置
        this.conversations = conversations; // 会话只通过明确归属入口使用
        this.proxy = proxy; // 网络处理交给可取消异步代理
        this.audit = audit; // 前置失败与代理流完成分别负责独占审计路径
        this.settings = settings; // 保存可热更新的问答设置
    } // 控制器初始化结束

    @PostMapping(value = "/v1/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE) // 公开POST事件流而非缓冲后的普通JSON
    public SseEmitter chat(HttpServletRequest request, @RequestBody(required = false) ChatRequest body) { // 所有可预判请求错误在创建SSE之前处理
        long started = System.nanoTime(); // 计算包括授权与校验在内的总耗时
        long userId = UserContext.currentId(request); // 用户编号只由已验证认证上下文提供
        Long keyId = UserContext.keyId(request); // JWT为空且工具调用固定为真实Key编号
        String space = body == null ? "" : body.space(); // 空请求也使用安全审计空间值
        ConversationService.Prepared prepared = null; // 保留尚未交接代理的租约用于失败释放
        boolean handedOff = false; // 成功返回代理后仅由代理写一次审计
        int status = 500; // 未知前置异常仍记录为真实失败
        try { // 同一请求只有一个前置失败处理与审计出口
            if (body == null) { // 空JSON正文不能进入异步代理
                throw new HttpException(400, 40001, "聊天请求不能为空"); // 通过统一异常处理器返回JSON参数错误
            } // 正文存在性检查结束
            scopes.require(request, space, "read"); // JWT与Key均须通过空间白名单且Key不得跨空间
            if (body.query() == null || body.query().isBlank() || body.query().length() > 2000) { // 查询必填且最多两千字符
                throw new HttpException(400, 40001, "query不能为空且长度不能超过2000"); // 不在错误中回显用户问题
            } // 查询边界校验结束
            int topK = body.topK() == null ? 5 : body.topK(); // 未指定检索条数时默认五条
            if (topK < 1 || topK > 50) { // 对显式条数执行闭区间校验
                throw new HttpException(400, 40001, "topK必须在1到50之间"); // 非法条数不会抵达Python
            } // 检索条数校验结束
            String mode = body.mode() == null ? "rrf" : body.mode(); // 缺省使用融合模式
            if (!MODES.contains(mode)) { // 其他字符串不被转换成任意内部模式
                throw new HttpException(400, 40001, "mode必须为fts、vector或rrf"); // 前置失败返回统一JSON
            } // 模式白名单检查结束
            if (body.model() != null && body.model().length() > 100) { // 模型编号长度保护
                throw new HttpException(400, 40001, "model长度不能超过100"); // 不能注入任意供应商模型或URL
            } // 模型边界校验结束
            ModelConfigService.Upstream upstream = modelConfigs.upstream(userId, body.model()); // 真实上游来自数据库配置，空值使用默认模型
            String model = body.model() == null || body.model().isBlank() ? upstream.model() : body.model(); // 事件与历史记录统一保存实际模型编号
            Map<String, Object> modelConfig = Map.of("baseUrl", upstream.baseUrl(), "apiKey", upstream.apiKey() == null ? "" : upstream.apiKey(), "model", upstream.model(), "maxTokens", upstream.maxTokens(), "contextWindow", upstream.contextWindow(), "timeoutSeconds", upstream.timeoutSeconds(), "temperature", upstream.temperature()); // 只向内部服务发送受控字段，上下文窗口用于自动预算
            Map<String, String> persona = Map.of("name", "默认人设", "tone", "温和", "citationPolicy", "REQUIRED", "refusalPolicy", "STRICT"); // 默认采用必须引用与严格拒答策略
            if (body.personaId() != null) { // 外部仅能引用已持久化的所属人设编号
                PersonaResponse owned = personas.get(userId, body.personaId()); // 已删除或他人所属人设统一返回404
                persona = Map.of("name", owned.name(), "tone", owned.tone(), "citationPolicy", owned.citationPolicy(), "refusalPolicy", owned.refusalPolicy()); // Python人设字段精确沿用camelCase契约
            } // 人设选择结束
            proxy.validateConfiguration(); // 已知配置缺失仍在流开始前返回统一JSON
            prepared = conversations.prepare(userId, keyId, space, body.conversationId(), body.query()); // 严格验证三项归属并限时取得同会话租约
            boolean allowChanges = keyId == null && settings.chatCanWrite(); // 只有内置登录问答按设置获得待审批提交能力
            SseEmitter emitter = proxy.stream(userId, keyId, space, body.query(), topK, mode, model, modelConfig, persona, prepared, started,
                    Boolean.TRUE.equals(body.web()), settings.chatSystemPrompt(), allowChanges); // 只将受控设置与联网开关交给虚拟线程处理
            handedOff = true; // 从此由代理负责所有结果的审计与租约释放
            return emitter; // 当前Servlet线程立即结束同步处理
        } catch (HttpException failure) { // 预期拒绝保留确切HTTP状态
            status = failure.getStatus(); // 前置审计记录参数、权限、归属或配置失败
            throw failure; // 统一异常处理器负责JSON外壳
        } finally { // 交接之前的任何失败都释放已有资源并写一次审计
            if (!handedOff) { // 代理已接管的请求不能重复写入或提前释放租约
                if (prepared != null) { // 仅清理已经取得但没有成功交接的会话许可
                    prepared.close(); // 请求构造失败也不能阻塞后续轮次
                } // 前置租约清理结束
                audit.recordChat(userId, keyId, space == null ? "" : space, status, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), List.of()); // 失败不保存问题正文且引用为空
            } // 前置单次审计结束
        } // 入口资源交接结束
    } // 聊天公开入口结束

    @GetMapping("/v1/conversations") // 会话列表只允许JWT管理身份读取
    public ApiResponse<List<Map<String, Object>>> list(HttpServletRequest request) { // 返回当前用户所属的会话元数据
        requireJwt(request); // 即使脱离现有拦截器直接调用也拒绝Key管理
        return ApiResponse.ok(conversations.list(UserContext.currentId(request))); // 不允许正文或查询参数指定其他用户
    } // 会话列表入口结束

    @GetMapping("/v1/conversations/{id}") // 会话详情包含当前保留消息与确定性摘要
    public ApiResponse<Map<String, Object>> detail(HttpServletRequest request, @PathVariable String id) { // 标识本身不授予任何资源访问权限
        requireJwt(request); // 工具不能借此读取同用户其他工具的会话
        return ApiResponse.ok(conversations.detail(UserContext.currentId(request), id)); // 数据库查询继续检查当前用户所有权
    } // 会话详情入口结束

    private static void requireJwt(HttpServletRequest request) { // 明确禁止Key进入管理接口
        UserContext.currentId(request); // 直接调用时仍要求真实认证上下文
        if (UserContext.keyId(request) != null) { // 只读和写入Key都不具有管理权限
            throw new HttpException(403, 40301, "该认证方式无权管理会话"); // 与现有JwtInterceptor的路由边界一致
        } // JWT身份检查结束
    } // 管理身份校验结束
} // 聊天控制器结束
