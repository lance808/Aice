package com.aice.gateway.chat; // 声明固定内部聊天端点的流式代理模块

import com.aice.gateway.audit.AuditService; // 复用异步聊天引用审计
import com.aice.gateway.common.HttpException; // 统一前置配置错误与流内代理错误
import com.fasterxml.jackson.databind.DeserializationFeature; // 拒绝多个JSON根节点组成的事件数据
import com.fasterxml.jackson.databind.JsonNode; // 校验事件形状但保留上游公共字段
import com.fasterxml.jackson.databind.ObjectMapper; // 使用应用统一JSON编解码器
import com.fasterxml.jackson.databind.node.ObjectNode; // 完成事件需要替换答案并追加提交结果
import java.io.BufferedReader; // 按SSE空行边界流式读取事件
import java.io.FilterInputStream; // 在读取期间限制上游总字节数
import java.io.IOException; // 统一处理连接、读取与下游断连
import java.io.InputStream; // 保存可立即关闭的上游响应流
import java.io.InputStreamReader; // 明确使用UTF8解码上游中文文本
import java.net.URI; // 固定解析经过验证的内部服务根地址
import java.net.http.HttpClient; // 使用JDK真实HTTP流式客户端
import java.net.http.HttpRequest; // 构造带内部认证的固定POST请求
import java.net.http.HttpResponse; // 不预缓冲上游响应正文
import java.nio.charset.StandardCharsets; // 保持SSE文本UTF8编码
import java.time.Duration; // 指定连接和总请求超时
import java.util.LinkedHashMap; // 保留模型配置中可空字段
import java.util.List; // 保存上游最终引用映射供审计
import java.util.Map; // 构建仅含授权后字段的内部请求体
import java.util.Set; // 白名单限制允许透传的事件名称
import java.util.concurrent.FutureTask; // 为完整流处理提供可取消任务句柄
import java.util.concurrent.TimeUnit; // 统计单调时钟耗时和总截止时间
import java.util.concurrent.TimeoutException; // 区分整体流处理超时
import java.util.concurrent.atomic.AtomicBoolean; // 保证任务清理与审计仅执行一次
import java.util.concurrent.atomic.AtomicReference; // 跨线程关闭响应流与取消工作任务
import org.springframework.beans.factory.annotation.Value; // 读取与CapabilityClient一致的内部地址及凭证
import org.springframework.http.MediaType; // 明确下游事件数据为JSON
import org.springframework.stereotype.Component; // 注册聊天代理供控制器调用
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter; // 使用SpringMVC原生SSE生命周期

@Component // 不修改既有CapabilityClient的端点白名单
public class ChatProxy { // 代理只转发受控事件并在合法完成时提交会话
    private static final Set<String> EVENTS = Set.of("token", "reasoning", "citations", "error", "done"); // 上游思考过程与正文都按白名单实时透传
    private static final long MAX_BYTES = 2L * 1024 * 1024; // 单次上游流最多读取二MiB
    private final ObjectMapper json; // 保存共享JSON配置
    private final ConversationService conversations; // 保存成功历史追加和租约释放入口
    private final AuditService audit; // 保存单次业务审计入口
    private final AssistantChanges changes; // 保存内置问答变更提交入口
    private final URI base; // 只允许配置提供的HTTP服务根地址
    private final String token; // 内部令牌绝不来自外部请求字段
    private final long timeoutSeconds; // 整个网络及流处理的总秒数限制
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build(); // 与 Uvicorn 固定 HTTP/1.1，避免 h2c 升级丢正文且禁止重定向

    public ChatProxy(ObjectMapper json, ConversationService conversations, AuditService audit, AssistantChanges changes, @Value("${aice.capability.base-url:http://127.0.0.1:8000}") String baseUrl, @Value("${aice.capability.token:}") String token, @Value("${aice.chat.timeout-seconds:120}") long timeoutSeconds) { // 默认总超时为一百二十秒
        this.json = json; // 沿用应用公共JSON契约
        this.conversations = conversations; // 所有历史持久化集中到会话服务
        this.audit = audit; // 所有完成路径统一写一次审计
        this.changes = changes; // 内置问答提交与外部工具共用暂存边界
        this.base = checkedBase(baseUrl); // 无效配置延迟至请求前置校验返回JSON
        this.token = token; // 不提供内部认证材料公开访问器
        this.timeoutSeconds = timeoutSeconds; // 请求前拒绝非正数和异常大配置
    } // 代理构造结束

    public void validateConfiguration() { // 在返回SseEmitter之前校验可明确判断的配置错误
        if (base == null || token == null || token.isBlank() || token.indexOf('\r') >= 0 || token.indexOf('\n') >= 0 || timeoutSeconds <= 0 || timeoutSeconds > 86400) { // 与现有内部客户端保持失败关闭策略
            throw new HttpException(503, 50301, "内部聊天服务未配置或配置不合法"); // 不回显地址和内部凭证
        } // 配置边界检查结束
    } // 配置前置校验结束

    public SseEmitter stream(long userId, Long keyId, String space, String query, int topK, String mode, String model, Map<String, Object> modelConfig, Map<String, String> persona, ConversationService.Prepared prepared, long started, boolean web, String systemPrompt, boolean allowChanges) { // 参数都由控制器完成授权与校验
        HttpRequest request; // 必须在创建流之前完成请求编码
        try { // 编码失败仍由统一JSON异常处理器响应
            Map<String, Object> payload = new LinkedHashMap<>(); // 保留可空上游密钥并明确所有内部字段
            payload.put("query", query); // 外部问题只按受控字段发送
            payload.put("space", space); // 空间已通过网关授权
            payload.put("top_k", topK); // 有界检索条数
            payload.put("mode", mode); // 固定检索模式
            payload.put("model", model); // 数据库模型编号用于事件与历史
            payload.put("modelConfig", modelConfig); // 真实上游配置由 Python 使用
            payload.put("persona", persona); // 只传所属人设
            payload.put("history", prepared.history()); // 不允许注入任意历史
            payload.put("web", web); // 联网开关只影响无本地资料时是否允许通用知识回答
            payload.put("systemPrompt", systemPrompt == null ? "" : systemPrompt); // 设置中的自定义提示词只作为附加要求
            payload.put("allowChanges", allowChanges); // 只有配置允许且登录身份调用时才放开提交
            request = HttpRequest.newBuilder(base.resolve("/chat")).timeout(Duration.ofSeconds(timeoutSeconds)).header("Content-Type", "application/json").header("Accept", "text/event-stream").header("X-Internal-Token", token).POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(payload))).build(); // 固定唯一内部路径和内部认证头
        } catch (IOException | IllegalArgumentException error) { // 请求构造错误不能泄露正文与配置
            throw new HttpException(503, 50301, "内部聊天请求配置不合法"); // 控制器负责回收尚未交接的租约
        } // 内部请求构造结束
        SseEmitter emitter = new SseEmitter(TimeUnit.SECONDS.toMillis(timeoutSeconds) + 1000); // 独立总截止线程先于容器兜底超时触发
        Exchange exchange = new Exchange(emitter, prepared, userId, keyId, space, query, model, started, allowChanges); // 请求身份在异步任务启动前复制为可信字段
        FutureTask<Void> worker = new FutureTask<>(() -> { // 将实际连接和逐事件解析放进可中断任务
            exchange.run(request); // 完整请求独占准备时持有的会话许可
            return null; // 工作结果通过SSE发送而非阻塞Servlet线程
        }); // 工作任务构造结束
        exchange.future.set(worker); // 生命周期回调能够取消尚未连接或正在读取的任务
        emitter.onCompletion(exchange::cancel); // 下游完成立即关闭上游连接与取消任务
        emitter.onError(error -> exchange.cancel()); // 下游发送失败同样立即释放上游资源
        emitter.onTimeout(() -> exchange.fail(504, "内部聊天服务请求超时")); // 容器超时仍发送明确拒答终态并清理
        Thread.ofVirtual().name("aice-chat-stream").start(worker); // 真实网络任务使用独立虚拟线程
        Thread.ofVirtual().name("aice-chat-deadline").start(() -> { // 总截止时间同时覆盖响应头等待和正文阻塞
            try { // 有界等待不占用平台线程
                worker.get(timeoutSeconds, TimeUnit.SECONDS); // 一次总超时不能因收到token而重新计时
            } catch (TimeoutException error) { // 慢正文与无限流均在这里被终止
                exchange.fail(504, "内部聊天服务请求超时"); // 先发明确错误终态再取消真实网络任务
            } catch (InterruptedException error) { // 应用停止时传播取消
                Thread.currentThread().interrupt(); // 保留截止线程的中断标志
                exchange.cancel(); // 停止仍在运行的网络调用
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException error) { // 工作线程已自行发送业务终态或取消
                exchange.cancel(); // 幂等清理不追加重复错误事件
            } // 总截止任务异常处理结束
        }); // 截止虚拟线程启动结束
        return emitter; // Servlet线程立即返回并由Spring接管异步响应
    } // 流式代理入口结束

    private final class Exchange { // 一次聊天任务的可取消资源与审计状态
        private final SseEmitter emitter; // 保存当前下游SSE输出
        private final ConversationService.Prepared prepared; // 保存完整请求期的会话租约
        private final long userId; // 固定已认证的用户编号
        private final Long keyId; // 固定可空的工具密钥编号
        private final String space; // 固定通过授权的空间
        private final String query; // 保存最终成功追加所需的当前问题
        private final String model; // 保存本轮模型编号供历史展示
        private final long started; // 计算包含前置校验的完整业务耗时
        private final boolean allowChanges; // 本轮是否允许把受控提案提交到待审批区
        private final StringBuilder pendingLine = new StringBuilder(); // 流式过滤只缓冲未完成的一行
        private boolean changeBlock; // 当前是否位于受控提案围栏内
        private final AtomicReference<InputStream> input = new AtomicReference<>(); // 任何生命周期线程都可关闭当前正文
        private final AtomicReference<FutureTask<Void>> future = new AtomicReference<>(); // 任何生命周期线程都可取消当前任务
        private final AtomicBoolean audited = new AtomicBoolean(); // 同一聊天请求无论多少回调只写一次审计
        private boolean terminal; // 以下业务状态均由当前对象监视器保护
        private boolean cancelled; // 阻止断连后的事件输出和成功落库
        private boolean errorSeen; // 任意error都永久禁止本轮写入历史
        private int status = 200; // 流内error.code将替换此审计状态
        private List<?> citations = List.of(); // 保存完整引用映射并由recordChat计算条数

        private Exchange(SseEmitter emitter, ConversationService.Prepared prepared, long userId, Long keyId, String space, String query, String model, long started, boolean allowChanges) { // 构建一次不可变身份快照
            this.emitter = emitter; // 绑定下游异步输出
            this.prepared = prepared; // 接收控制器已取得的租约
            this.userId = userId; // 不再依赖异步线程中的请求属性
            this.keyId = keyId; // 使工具绑定在整个请求保持稳定
            this.space = space; // 防止后台重新读取不可信请求参数
            this.query = query; // 只在成功完成路径保存
            this.model = model; // 与事件和审计保持一致
            this.started = started; // 审计沿用入口单调时钟
            this.allowChanges = allowChanges; // 决定是否解析并提交受控提案
        } // 请求状态构造结束

        private void run(HttpRequest request) { // 独占会话租约执行完整上游交换
            try { // 所有网络与协议错误在流开始后转为SSE错误终态
                synchronized (this) { // 处理工作线程尚未启动就被取消的情况
                    if (cancelled) { // 下游已经关闭时禁止发送任何上游请求
                        return; // 最终清理仍由finally执行
                    } // 启动前取消检查结束
                    send("meta", Map.of("conversationId", prepared.id())); // 唯一额外事件帮助客户端取得新会话编号
                } // 元事件发送结束
                HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream()); // 获得响应头后逐行消费真实正文
                try (InputStream body = response.body()) { // 每个状态分支都关闭正文连接
                    input.set(body); // 发布流供超时与断连回调立即关闭
                    if (Thread.currentThread().isInterrupted() || isCancelled()) { // 取消可能早于响应流公布
                        return; // 禁止已取消请求继续读取或追加历史
                    } // 响应流取消检查结束
                    if (response.statusCode() < 200 || response.statusCode() >= 300) { // HTTP层错误不能当作正常事件流
                        throw new HttpException(response.statusCode() == 503 ? 503 : 502, 50201, "内部聊天服务响应失败"); // 保持上游不可用语义且不透传错误正文
                    } // 上游HTTP状态校验结束
                    String contentType = response.headers().firstValue("Content-Type").orElse(""); // 防止把普通JSON错误响应当作SSE
                    if (!contentType.toLowerCase(java.util.Locale.ROOT).startsWith("text/event-stream")) { // 固定流协议要求
                        throw new IOException("invalid event stream"); // 由统一安全协议错误处理路径报告
                    } // 响应媒体类型检查结束
                    parse(body); // 按UTF8事件边界逐条透传
                } // 正文自动释放结束
            } catch (InterruptedException error) { // 客户端关闭或总截止时间取消当前HTTP请求
                Thread.currentThread().interrupt(); // 保留任务取消状态
                if (!isCancelled()) { // 仅对仍然连接的客户端报告异常中断
                    fail(502, "内部聊天服务流意外中断"); // 不保存任何部分答案
                } // 中断响应检查结束
            } catch (HttpException error) { // 保留已分类的上游HTTP失败
                fail(error.getStatus(), error.getMessage()); // 进入统一流内错误终态
            } catch (Exception error) { // 网络、JSON、超限、持久化失败都不能伪造成功
                fail(502, "内部聊天服务流响应失败"); // 不泄露底层异常、用户正文或内部令牌
            } finally { // 完成、失败和取消都回收上游与会话许可
                close(input.getAndSet(null)); // 显式关闭正在读的正文资源
                prepared.close(); // 完整任务结束后才允许下一轮使用历史
                finishAudit(); // 正常路径与回调竞争时只提交一次引用审计
            } // 完整交换清理结束
        } // 网络工作任务结束

        private void parse(InputStream body) throws IOException { // SSE按行读取且总字节数由底层包装器强制限制
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(new LimitedInput(body), StandardCharsets.UTF_8))) { // 不使用全量readAllBytes缓冲
                String event = "message"; // 缺少event字段的普通message不会进入白名单
                StringBuilder data = new StringBuilder(); // 一个事件可由多个data行组成
                String line; // 逐行消费UTF8数据
                while ((line = reader.readLine()) != null) { // 保留真正流式行为而不等待整个回答
                    if (line.isEmpty()) { // 空行是SSE事件的唯一提交边界
                        if (!data.isEmpty() && dispatch(event, data.toString())) { // done或取消后不再等待上游关闭连接
                            return; // 防止完整done后继续阻塞网络读取
                        } // 事件提交结束
                        event = "message"; // 每个事件重新初始化事件名
                        data.setLength(0); // 释放前一事件数据长度
                    } else if (line.startsWith("event:")) { // 只解析标准事件名称字段
                        event = value(line, 6); // SSE冒号后最多去掉一个空格
                    } else if (line.startsWith("data:")) { // 合并多行JSON数据
                        if (!data.isEmpty()) { // SSE多data行之间插入换行
                            data.append('\n'); // 保持标准SSE拼接规则
                        } // 多行分隔处理结束
                        data.append(value(line, 5)); // 不修剪JSON正文中的有效空格
                    } // 注释、id和retry字段不影响公共协议
                } // 上游逐行读取结束
                if (!data.isEmpty() && dispatch(event, data.toString())) { // 兼容最后一条合法事件缺少结尾空行
                    return; // 最终done仍可完整完成当前请求
                } // EOF待处理事件结束
                fail(502, "内部聊天服务流意外中断"); // 没有合法done绝不能成功保存历史
            } // 有界读取器关闭结束
        } // SSE解析结束

        private synchronized boolean dispatch(String event, String data) throws IOException { // 序列化事件提交、超时与成功历史保存
            if (cancelled || terminal) { // 下游已结束时禁止继续处理任何上游事件
                return true; // 终止当前读取循环
            } // 终态检查结束
            if (!EVENTS.contains(event)) { // 未授权事件不向客户端暴露
                return false; // 仍继续读取后续合法事件
            } // 事件白名单检查结束
            JsonNode node = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(data); // 校验JSON同时保留原始事件数据以便透传
            if (node == null || !node.isObject()) { // 所有允许事件都必须带对象数据
                throw new IOException("invalid event JSON"); // 非法协议不能被当作可用完成事件
            } // JSON根节点校验结束
            if ("error".equals(event)) { // 上游错误是最终拒答或生成失败的可信分类
                errorSeen = true; // 即使后续done错误声称成功也禁止入库
                status = node.path("code").isIntegralNumber() ? node.path("code").asInt() : 502; // 审计保留Python的error.code
            } else if ("citations".equals(event)) { // 保存完整来源映射而不是仅计算条数
                if (!node.path("citations").isArray()) { // 引用事件必须遵守明确数组契约
                    throw new IOException("invalid citations"); // 协议错误由统一失败终态处理
                } // 引用形状检查结束
                citations = json.convertValue(node.get("citations"), List.class); // 仅复制JSON原始引用字段不进行重建
            } else if ("done".equals(event)) { // 只有具有明确答案和拒答标记的完成才被接受
                if (!node.path("answer").isTextual() || !node.path("refused").isBoolean()) { // 防止缺省false导致假成功
                    throw new IOException("invalid done"); // 不完整done按照上游协议失败拒绝
                } // 完成事件字段检查结束
                boolean refused = node.get("refused").booleanValue(); // 拒答轮次不保存也不提交
                String rawAnswer = node.get("answer").textValue(); // 上游完整回答
                String answer = rawAnswer; // 默认展示原始回答
                List<Map<String, Object>> submitted = List.of(); // 默认没有提交结果
                if (!refused && !errorSeen && allowChanges) { // 只有成功轮次才解析受控提案
                    AssistantChanges.Parsed parsed = AssistantChanges.parse(rawAnswer); // 解析并剥离受控围栏
                    answer = parsed.cleaned(); // 用户看到的是不含提案的正文
                    if (!parsed.proposals().isEmpty()) { // 只有真实提案才进入暂存
                        submitted = changes.submit(userId, space, parsed.proposals()); // 全部进入待审批
                    } // 提案提交结束
                    if (answer.isBlank() && !parsed.proposals().isEmpty()) { // 模型只提交变更时保留可读说明
                        answer = "已提交变更到待审批区，请在「审批」页确认。"; // 不写入空历史
                    } // 空正文兜底结束
                } // 受控提案处理结束
                if (!node.get("refused").booleanValue() && !errorSeen) { // 只有真实成功完成才保存完整问答
                    if (answer.isBlank()) { // 空答案不能作为成功回合持久化
                        throw new IOException("empty successful answer"); // 返回明确拒答终态而不保存空历史
                    } // 成功答案检查结束
                    String citationsJson = json.writeValueAsString(citations); // 完整引用映射随消息持久化
                    long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started); // 记录本轮真实耗时
                    conversations.append(userId, keyId, space, prepared, query, answer, citationsJson, model, false, elapsed); // 短事务CAS写入最后确认的完整答案
                } // 成功回合持久化结束
                ObjectNode done = (ObjectNode) node; // 完成事件已经验证为对象
                done.put("answer", answer); // 覆盖为剥离提案后的正文
                if (!submitted.isEmpty()) { // 只有真实提交才追加结果字段
                    done.set("changes", json.valueToTree(submitted)); // 前端可展示每条暂存状态
                } // 提交结果写入结束
                send(event, done.toString()); // 透传完整对象使客户端以done.answer覆盖暂态token
                terminal = true; // 标记显式合法完成防止重复终态
                finishAudit(); // 在emitter完成回调前提交一次真实结果审计
                emitter.complete(); // 触发下游完成及上游资源回收
                return true; // 不再等待已完成请求的上游EOF
            } // 事件分类处理结束
            if ("token".equals(event) && allowChanges) { // 流式阶段也移除受控提案块
                JsonNode text = node.get("text"); // token事件必须带文本
                if (text != null && text.isTextual()) { // 非法形状继续沿用既有一致性检查
                    String visible = filter(text.textValue()); // 只转发正文行
                    if (visible.isEmpty()) { // 提案块内容不实时显示
                        return false; // 继续读取后续事件
                    } // 空可见内容检查结束
                    send(event, Map.of("text", visible)); // 只发送过滤后的文本
                    return false; // 继续读取
                } // 文本检查结束
            } // 流式过滤结束
            send(event, data); // token、citations与error逐事件实时原样透传
            return false; // 继续读取下一个真实上游事件
        } // 单事件分派结束

        private String filter(String text) { // 按行过滤受控提案并保留其余正文
            pendingLine.append(text); // 合并跨事件的部分行
            StringBuilder visible = new StringBuilder(); // 本轮可立即发送的文本
            int start = 0; // 已消费到当前行首
            while (true) { // 只处理已经完整的一行
                int end = pendingLine.indexOf("\n", start); // 行结束位置
                if (end < 0) { // 剩余不完整行继续缓冲
                    break; // 等待后续事件补全
                } // 行结束检查结束
                String line = pendingLine.substring(start, end); // 不含换行符的完整行
                start = end + 1; // 下一行起点
                if (changeBlock) { // 提案块内不展示任何正文
                    if (AssistantChanges.isClosing(line)) { // 结束围栏关闭块
                        changeBlock = false; // 回到正文状态
                    } // 结束围栏处理结束
                    continue; // 块内行不进入可见正文
                } // 提案块检查结束
                if (AssistantChanges.isOpening(line)) { // 开始围栏进入受控块
                    changeBlock = true; // 后续行全部隐藏
                    continue; // 开始围栏本身也不展示
                } // 开始围栏处理结束
                visible.append(line).append('\n'); // 普通行保留换行
            } // 逐行处理结束
            pendingLine.delete(0, start); // 丢弃已消费部分
            return visible.toString(); // 返回可发送文本
        } // 流式过滤结束

        private synchronized void fail(int code, String message) { // 为流开始后的所有代理故障补明确拒答终态
            if (cancelled || terminal) { // 已完成或已断连时不追加重复事件
                return; // 保持终态单次性
            } // 生命周期检查结束
            if (!errorSeen) { // 已经透传Python错误时保持原始错误分类和文案
                status = code; // 新代理故障保存对应超时或协议错误状态
                errorSeen = true; // 本轮从此禁止写入历史
                try { // 下游可能已断连因此错误发送也需要容错
                    send("error", Map.of("code", code, "message", message)); // 不输出敏感的底层错误正文
                } catch (IOException | IllegalStateException error) { // 下游失联后无需继续写入
                    cancel(); // 立即取消网络任务与关闭上游流
                    return; // 不尝试向已关闭连接重复发送
                } // 错误事件发送结束
            } // 原始上游错误保护结束
            try { // 缺少done必须补明确最终拒答
                send("done", Map.of("answer", "抱歉，本次回答未完整完成，请稍后重试。", "refused", true)); // 客户端覆盖之前的部分token
            } catch (IOException | IllegalStateException error) { // 终态发送失败仍需完整资源清理
                status = status == 200 ? 499 : status; // 没有其他错误分类时记录下游断连
            } // 拒答终态发送结束
            terminal = true; // 禁止其他错误路径再发送终态
            finishAudit(); // 失败也只产生一条引用审计
            emitter.complete(); // 结束下游异步响应
            cancel(); // 即使容器尚未执行回调也立即释放网络任务
        } // 流内故障终态结束

        private synchronized void cancel() { // 生命周期回调立即取消当前网络请求
            if (!terminal && !errorSeen) { // 普通客户端断连不能被记为成功
                status = 499; // 审计明确区分客户端主动关闭
            } // 取消状态分类结束
            cancelled = true; // 之后任何done都不得触发历史写入
            FutureTask<Void> task = future.get(); // 当前任务可能仍在等待响应头
            if (task != null) { // 已发布任务才执行中断取消
                task.cancel(true); // JDK HttpClient收到线程中断释放等待中的连接
            } // 工作任务取消结束
            close(input.getAndSet(null)); // 响应头已到达时立即关闭实际正文连接
            prepared.close(); // 任务已取消且不会再追加时归还同会话许可
            finishAudit(); // 未启动工作线程也必须留下单次失败统计
        } // 生命周期取消结束

        private synchronized boolean isCancelled() { // 跨线程读取取消状态时保持可见性
            return cancelled; // 不清除或改变取消状态
        } // 取消状态读取结束

        private synchronized void finishAudit() { // 所有调用路径通过同一原子标记提交审计
            if (audited.compareAndSet(false, true)) { // 禁止完成、超时、异常回调各写一条重复记录
                audit.recordChat(userId, keyId, space, status, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), citations); // 按既定接口保存引用JSON、条数和总耗时
            } // 单次审计检查结束
        } // 聊天审计提交结束

        private void send(String event, Object data) throws IOException { // 每个白名单事件使用相同SSE名称与JSON数据格式
            emitter.send(SseEmitter.event().name(event).data(data, MediaType.APPLICATION_JSON)); // String数据保持上游JSON原文不重新构造字段
        } // SSE发送包装结束
    } // 单次聊天状态结束

    private static final class LimitedInput extends FilterInputStream { // 在BufferedReader底层限制总读取字节避免单行无限增长
        private long remaining = MAX_BYTES; // 每次代理独立维护二MiB预算
        private LimitedInput(InputStream input) { // 包装真实上游正文而不提前读取
            super(input); // 将关闭行为传递给原始响应流
        } // 有界输入初始化结束
        @Override // 单字节读取也必须计入同一预算
        public int read() throws IOException { // 禁止通过不同读取接口绕过上限
            int value = super.read(); // 读取一个实际字节或EOF
            if (value >= 0 && --remaining < 0) { // 超过总字节上限立即终止
                throw new IOException("event stream too large"); // 不返回不完整的假成功事件
            } // 单字节预算检查结束
            return value; // 返回真实数据或正常EOF
        } // 单字节读取结束
        @Override // BufferedReader实际使用批量读取同样计量
        public int read(byte[] buffer, int offset, int length) throws IOException { // 最多额外读取一个字节用于超限检测
            int count = in.read(buffer, offset, (int) Math.min(length, Math.max(1, remaining + 1))); // 不让任意一行突破二MiB内存保护
            if (count > 0 && (remaining -= count) < 0) { // EOF与零长度读取不扣减预算
                throw new IOException("event stream too large"); // 超限后由代理发送error与拒答done
            } // 批量字节预算检查结束
            return count; // 保持标准InputStream读取契约
        } // 批量读取结束
    } // 总流字节限制结束

    private static String value(String line, int offset) { // 标准SSE字段只去除冒号后一个可选空格
        return line.substring(offset + (line.length() > offset && line.charAt(offset) == ' ' ? 1 : 0)); // 不改变JSON正文或事件名中的其他字符
    } // SSE字段提取结束

    private static URI checkedBase(String value) { // 与CapabilityClient保持同样的固定根URL校验
        try { // 配置错误不能影响其他网关功能启动
            URI uri = URI.create(value == null ? "" : value); // 允许在请求前统一报告空配置
            return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())) && uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null && (uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath())) ? uri : null; // 禁止凭证、查询、片段及任意附加路径
        } catch (IllegalArgumentException error) { // URI格式错误统一视为服务未配置
            return null; // 不保留可能带凭证的原始错误消息
        } // 配置解析异常处理结束
    } // 固定服务根地址验证结束

    private static void close(InputStream stream) { // 所有取消路径尽力关闭真实上游连接
        if (stream != null) { // 尚未获得响应流时由任务中断取消连接
            try { // 关闭异常不能覆盖已有业务结果
                stream.close(); // 立即释放响应流及底层连接
            } catch (IOException error) { // 清理失败不输出内部网络细节
                return; // 业务错误和审计已在主路径处理
            } // 资源关闭异常处理结束
        } // 非空正文检查结束
    } // 上游正文关闭结束
} // 聊天SSE代理结束
