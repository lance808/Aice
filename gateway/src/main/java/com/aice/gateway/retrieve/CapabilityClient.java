package com.aice.gateway.retrieve; // 声明只负责内部能力服务通信的模块

import com.aice.gateway.common.HttpException; // 使用网关统一状态异常避免泄露上游内容
import com.fasterxml.jackson.core.type.TypeReference; // 保留响应对象中嵌套集合的类型信息
import com.fasterxml.jackson.databind.DeserializationFeature; // 拒绝多个根对象组成的非法响应
import com.fasterxml.jackson.databind.ObjectMapper; // 复用应用的JSON编解码契约
import java.io.IOException; // 识别网络与响应流读取失败
import java.io.InputStream; // 流式读取并显式关闭上游正文
import java.net.URI; // 使用经过检查的固定上游地址
import java.net.http.HttpClient; // 使用JDK标准HTTP客户端
import java.net.http.HttpRequest; // 构造受限的内部POST请求
import java.net.http.HttpResponse; // 接收流式上游响应
import java.net.http.HttpTimeoutException; // 区分上游请求超时与普通网络失败
import java.time.Duration; // 表达连接与请求超时配置
import java.util.Map; // 保留Python原始对象响应
import java.util.Set; // 固定内部端点白名单
import java.util.concurrent.ExecutionException; // 解包独立请求任务中的已分类失败
import java.util.concurrent.FutureTask; // 让正文读取也受同一次请求截止时间限制
import java.util.concurrent.TimeUnit; // 使用秒为单位等待配置的截止时间
import java.util.concurrent.TimeoutException; // 将整体超时转换为网关超时状态
import java.util.concurrent.atomic.AtomicReference; // 超时线程能够关闭已经取得的响应流
import org.springframework.beans.factory.annotation.Value; // 读取内部服务地址、凭证与超时配置
import org.springframework.stereotype.Component; // 注册可供检索和后续索引复用的客户端

@Component // 只暴露经过固定路径检查的内部调用入口
public class CapabilityClient { // 不承担检索算法、模型运行或外部用户鉴权
    private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024; // 单次上游响应最多接受二MiB
    private static final Set<String> PATHS = Set.of("/retrieve", "/reindex", "/sync", "/parse", "/incremental", "/documents", "/stats"); // 禁止调用方传入任意URL或非内部端点
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {}; // JSON根节点必须为对象并保留原始公共字段
    private final ObjectMapper json; // 保存应用共用的JSON配置
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build(); // Uvicorn 使用 HTTP/1.1，禁用 h2c 升级以免首个请求丢失正文
    private final URI base; // 私有保存经过验证的HTTP服务根地址
    private final String token; // 私有保存服务间凭证且不提供日志与公开访问器
    private final long timeoutSeconds; // 保存整个内部调用允许的最大秒数

    public CapabilityClient(ObjectMapper json, @Value("${aice.capability.base-url:http://127.0.0.1:8000}") String baseUrl, @Value("${aice.capability.token:}") String token, @Value("${aice.capability.timeout-seconds:30}") long timeoutSeconds) { // 使用默认地址与三十秒超时且凭证必须显式配置
        this.json = json; // 沿用应用的JSON序列化行为
        this.base = checkedBase(baseUrl); // 无效或空配置在调用时统一返回服务不可用
        this.token = token; // 不向调用方暴露内部认证材料
        this.timeoutSeconds = timeoutSeconds; // 非正数配置同样在调用时拒绝
    } // 客户端初始化结束

    public Map<String, Object> retrieve(String query, String space, int topK, String mode) { // 将外部驼峰字段转换为Python规定的蛇形字段
        return post("/retrieve", Map.of("query", query, "space", space, "top_k", topK, "mode", mode)); // 只发送已授权空间与检索必需参数
    } // 检索包装结束

    public Map<String, Object> post(String path, Object payload) { // 为后续索引任务保留受限的公共POST入口
        if (path == null || !PATHS.contains(path)) { // 传入字符串也必须精确匹配内部路径白名单
            throw new IllegalArgumentException("不允许的内部能力路径"); // 在任何网络操作之前拒绝任意地址和路径穿越
        } // 固定路径检查结束
        if (base == null || token == null || token.isBlank() || token.indexOf('\r') >= 0 || token.indexOf('\n') >= 0 || timeoutSeconds <= 0) { // 未配置凭证或非法连接配置一律失败关闭
            throw new HttpException(503, 50301, "内部能力服务未配置"); // 统一报告服务不可用且不回显配置
        } // 内部调用配置检查结束
        HttpRequest request; // 在启动请求任务前完成安全请求构建
        try { // 序列化失败不能把请求正文输出到异常响应
            request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(timeoutSeconds)).header("Content-Type", "application/json").header("Accept", "application/json").header("X-Internal-Token", token).POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(payload))).build(); // 内部认证头始终附带且端点由白名单确定
        } catch (IOException error) { // JSON编码错误属于网关到上游的协议失败
            throw badGateway(); // 不附加可能包含查询文本的原始异常
        } catch (IllegalArgumentException error) { // 无效的内部HTTP配置不能伪装成用户输入错误
            throw new HttpException(503, 50301, "内部能力服务配置不合法"); // 不披露内部地址或凭证
        } // 请求构造异常处理结束
        AtomicReference<InputStream> stream = new AtomicReference<>(); // 跨线程保存响应流以支持超时主动关闭
        FutureTask<Map<String, Object>> task = new FutureTask<>(() -> exchange(request, stream)); // 将请求和受限正文读取放进同一个可取消任务
        Thread.ofVirtual().name("aice-capability-request").start(task); // 使用独立虚拟线程避免阻塞公共线程池
        try { // 整个调用只等待配置的总时长
            return task.get(timeoutSeconds, TimeUnit.SECONDS); // 包含响应头、正文读取与JSON解析的截止时间
        } catch (TimeoutException error) { // 正文缓慢返回也必须触发确定的超时状态
            throw new HttpException(504, 50401, "内部能力服务请求超时"); // 不向客户端回传上游错误正文
        } catch (InterruptedException error) { // 当前网关请求线程被取消时保留取消信号
            Thread.currentThread().interrupt(); // 恢复中断标记以便容器正确停止工作
            throw badGateway(); // 中断属于代理失败而非成功空结果
        } catch (ExecutionException error) { // 恢复请求任务中已经分类的异常
            if (error.getCause() instanceof HttpException failure) { // 上游状态与超时必须保留既定映射
                throw failure; // 不吞掉失败或改成空数组
            } // 已分类异常检查结束
            throw badGateway(); // 未知通信失败同样采用无敏感细节的统一响应
        } finally { // 无论成功、失败或超时都释放请求任务与响应流
            task.cancel(true); // 中断仍在连接或读取的请求任务
            close(stream.getAndSet(null)); // 关闭已取得的正文流避免连接与内存泄漏
        } // 整体截止时间处理结束
    } // 受限内部POST入口结束

    private Map<String, Object> exchange(HttpRequest request, AtomicReference<InputStream> stream) { // 在独立任务内执行实际HTTP与受限正文解析
        try { // 用统一分类覆盖连接、读取和JSON异常
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream()); // 不让客户端预先把未知长度正文全部装入内存
            try (InputStream body = response.body()) { // 所有状态分支都自动关闭上游响应流
                stream.set(body); // 向截止时间控制线程公布当前可关闭的正文流
                if (Thread.currentThread().isInterrupted()) { // 超时可能发生在响应头到达和公布正文流之间
                    throw badGateway(); // 防止已经取消的请求继续读取正文
                } // 取消状态检查结束
                if (response.statusCode() == 503) { // 上游明确不可用时保留可重试语义
                    throw new HttpException(503, 50302, "内部能力服务暂不可用"); // 不转发上游正文或内部错误细节
                } // 上游不可用状态检查结束
                if (response.statusCode() < 200 || response.statusCode() >= 300) { // 包括上游输入错误和权限拒绝都属于代理契约失败
                    throw badGateway(); // 上游四百和五百状态统一映射为五百零二
                } // 上游成功状态检查结束
                byte[] bytes = body.readNBytes(MAX_RESPONSE_BYTES + 1); // 最多分配上限加一字节以检测超限
                if (bytes.length > MAX_RESPONSE_BYTES) { // 对无长度头和分块响应同样执行大小限制
                    throw badGateway(); // 不能把超大响应当成成功截断数据
                } // 正文大小检查结束
                Map<String, Object> payload = json.readerFor(OBJECT).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(bytes); // 原样解析对象且拒绝多余JSON根节点
                if (payload == null) { // JSON的null不是内部对象响应契约
                    throw badGateway(); // 无效对象响应统一作为上游协议错误
                } // 空根节点检查结束
                return payload; // 保留chunks中的引用字典与其他公共字段
            } // 正文自动关闭结束
        } catch (HttpTimeoutException error) { // JDK请求或连接超时使用独立状态
            throw new HttpException(504, 50401, "内部能力服务请求超时"); // 所有可预期超时统一为五百零四
        } catch (InterruptedException error) { // 任务被整体截止时间或请求取消中断
            Thread.currentThread().interrupt(); // 不能清除线程中断状态
            throw badGateway(); // 当前调用方仍会收到明确的通信失败
        } catch (IOException error) { // 网络断连、无效JSON和响应流失败都不是用户输入错误
            throw badGateway(); // 不在日志和错误外壳中保留正文、问题或凭证
        } // 通信异常分类结束
    } // 实际内部请求结束

    private static URI checkedBase(String value) { // 根地址只接受没有凭证、查询和片段的HTTP服务
        try { // 无效地址不能阻止网关其他功能启动
            URI uri = URI.create(value == null ? "" : value); // 空配置保留为不可用状态
            return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())) && uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null && (uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath())) ? uri : null; // 固定内部端点只相对于服务根地址解析
        } catch (IllegalArgumentException error) { // URI语法错误在调用时映射为服务不可用
            return null; // 不保留可能含敏感配置的异常信息
        } // 根地址解析处理结束
    } // 根地址验证结束

    private static HttpException badGateway() { // 集中定义不泄露上游细节的代理错误
        return new HttpException(502, 50201, "内部能力服务响应失败"); // 与统一异常处理器直接兼容
    } // 代理错误构造结束

    private static void close(InputStream stream) { // 超时清理不能覆盖已经确定的业务失败
        if (stream != null) { // 只有已经取得正文时才需要释放资源
            try { // 关闭操作采用尽力释放语义
                stream.close(); // 释放流和底层连接资源
            } catch (IOException error) { // 关闭失败不改变原始成功或失败分类
                return; // 原始请求结果已经由主异常路径明确保留
            } // 清理异常处理结束
        } // 非空资源检查结束
    } // 响应流清理结束
} // 内部能力客户端结束
