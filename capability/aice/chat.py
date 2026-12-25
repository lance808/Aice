import asyncio  # 同时监测客户端断连与上游读取。
import inspect  # 接受同步检索器以及显式注入的异步检索器。
import json  # 编解码严格的 SSE 数据载荷。
import os  # 从环境读取真实上游连接与生成限制。
import re  # 只从实际回答提取数字引用。
from contextlib import suppress  # 取消任务时清理预期的取消异常。
import httpx  # 使用真实 OpenAI 兼容流式 HTTP 请求。
from . import context_budget  # 复用按模型窗口计算的自动上下文与输出预算。
from .config import Settings  # 复用既有授权空间与索引配置。
from .prompt_builder import assistant_rules, build_general_prompt, build_prompt, refusal_text  # 提示词与引用映射共享同一来源选择逻辑。
from .retrieve import Retriever  # 复用既有统一检索入口且不修改其他模块。


class ChatError(Exception):  # 只携带可公开的错误分类与固定文案。
    def __init__(self, code, message, retryable=False):  # 不存储包含凭证或路径的底层异常。
        self.code, self.message, self.retryable = code, message, retryable  # 用 HTTP 语义整数表示 SSE 错误码并标记是否可安全重试。
        super().__init__(message)  # 异常消息本身同样可安全公开。


REASONING_LIMIT = 20000  # 单轮思考过程最多展示的字符数，避免长推理占满前端。


def _event(name, payload):  # 每个事件严格以空行终止。
    return f"event: {name}\ndata: {json.dumps(payload, ensure_ascii=False)}\n\n"  # 多行正文由 JSON 转义防止破坏 SSE。


def _integer(name, default, minimum, maximum):  # 校验生成与内存保护环境配置。
    try:  # 不让原始环境值进入错误事件。
        value = int(os.environ.get(name, str(default)))  # 缺省使用明确的保护上限。
    except ValueError:  # 不合法值按配置不可用处理。
        raise ChatError(503, "生成限制配置不合法") from None  # 不泄露实际配置内容。
    if not minimum <= value <= maximum:  # 防止负数或过大限制绕过保护。
        raise ChatError(503, "生成限制配置不合法")  # 保持统一脱敏文案。
    return value  # 返回通过校验的整数。


def _validate(body):  # 路由直接调用字典接口时同样校验输入契约。
    if not isinstance(body, dict):  # 不能接受隐式转换的任意请求体。
        raise ChatError(422, "聊天请求格式不合法")  # 可由主路由直接映射为参数错误。
    query, space = body.get("query"), body.get("space")  # 空间必须由网关明确传入。
    if not isinstance(query, str) or not query.strip() or len(query) > 2000 or not isinstance(space, str) or not space or len(space) > 100:  # 与公共查询边界保持一致。
        raise ChatError(422, "问题或空间参数不合法")  # 不回显用户输入或真实目录。
    top_k, mode = body.get("top_k", 5), body.get("mode", "rrf")  # 接受契约规定的检索默认参数。
    if type(top_k) is not int or not 1 <= top_k <= 50 or mode not in ("fts", "keyword", "vector", "rrf"):  # 禁止非法窗口与静默切换模式。
        raise ChatError(422, "检索参数不合法")  # 只返回稳定公开说明。
    persona, history, model = body.get("persona") or {}, body.get("history") or [], body.get("model", "aice-chat")  # 缺省模型名只用于真实模型环境未覆盖时。
    if not isinstance(persona, dict) or not isinstance(history, list) or not isinstance(model, str) or not model or len(model) > 200:  # 输入必须符合调用契约。
        raise ChatError(422, "人设、历史或模型参数不合法")  # 防止低层类型异常泄露细节。
    config = body.get("modelConfig") or body.get("model_config") or {}  # 网关数据库中的真实上游配置。
    if not isinstance(config, dict):  # 只接受对象而不是任意字符串。
        raise ChatError(422, "模型配置参数不合法")  # 不把异常结构送入网络层。
    for key_name, limit in (("baseUrl", 2000), ("apiKey", 2000), ("model", 200)):  # 三个字符串字段设置边界。
        value = config.get(key_name, "")
        if not isinstance(value, str) or len(value) > limit:  # 拒绝非文本与超长凭证。
            raise ChatError(422, "模型配置参数不合法")  # 不回显任何密钥。
    for key_name, minimum, maximum in (("maxTokens", 0, 32768), ("timeoutSeconds", 1, 600), ("contextWindow", 512, 2_000_000)):  # 生成与窗口限制使用明确闭区间。
        value = config.get(key_name)
        if value is not None and (type(value) is not int or not minimum <= value <= maximum):  # 布尔与小数不能伪装成整数。
            raise ChatError(422, "模型配置参数不合法")  # 保持统一参数错误。
    temperature = config.get("temperature")  # 温度允许缺省。
    if temperature is not None and (type(temperature) not in (int, float) or not 0 <= temperature <= 2):  # 防止极端采样配置。
        raise ChatError(422, "模型配置参数不合法")  # 不接受字符串温度。
    if any(not isinstance(persona.get(key, ""), str) or len(persona.get(key, "")) > 2000 for key in ("name", "tone", "citationPolicy", "refusalPolicy")):  # 对人设大小设定边界。
        raise ChatError(422, "人设参数不合法")  # 不把任意对象送入提示词。
    if len(history) > 100 or any(not isinstance(item, dict) or item.get("role") not in ("user", "assistant") or not isinstance(item.get("content"), str) or len(item["content"]) > 20000 for item in history):  # 只允许有界的实际对话历史。
        raise ChatError(422, "历史参数不合法")  # 拒绝把历史系统消息提升为指令。
    web = body.get("web", False)  # 联网开关；关闭时保持原有严格拒答。
    if type(web) is not bool:  # 不接受字符串或数字造成的隐式真值。
        raise ChatError(422, "联网参数不合法")  # 在访问索引前返回稳定错误。
    system_prompt = body.get("systemPrompt", "")  # 设置中的自定义要求只能影响表达与组织方式。
    if not isinstance(system_prompt, str) or len(system_prompt) > 8000:  # 与网关保存上限保持同一边界。
        raise ChatError(422, "自定义提示词参数不合法")  # 不把异常结构送入提示词。
    allow_changes = body.get("allowChanges", False)  # 只有网关依据权限设置显式放开才为真。
    if type(allow_changes) is not bool:  # 不接受字符串或数字造成的隐式真值。
        raise ChatError(422, "提交权限参数不合法")  # 在访问索引前返回稳定错误。
    return query, space, top_k, mode, persona, history, model, config, web, system_prompt, allow_changes  # 返回规范化的完整调用参数。


def _context_override():  # 显式环境变量仍可覆盖按模型窗口计算的自动预算。
    raw = os.environ.get("AICE_CONTEXT_CHARS")  # 保留为高级调优入口。
    if raw is None or not raw.strip():  # 未配置时使用自动上下文。
        return None  # 调用方按模型窗口计算预算。
    try:  # 只接受明确整数。
        value = int(raw)  # 允许 0 表示不纳入任何资料。
    except ValueError:  # 非法值不能静默退化。
        raise ChatError(503, "上下文预算配置不合法") from None  # 不回显原始配置。
    if not 0 <= value <= 1_000_000:  # 与提示词预算边界一致。
        raise ChatError(503, "上下文预算配置不合法")  # 保持统一脱敏文案。
    return value  # 返回显式预算。


def _upstream_failure(status):  # 将上游 HTTP 状态映射为可公开且可操作的错误分类。
    if status in (401, 403):  # 密钥或账号权限问题不应被当成临时故障重试。
        return ChatError(502, "模型服务认证失败，请检查 API Key 与账号权限", retryable=False)  # 明确指向配置而不是笼统失败。
    if status == 404:  # 接口路径或模型名不存在通常来自配置错误。
        return ChatError(502, "模型服务地址或模型名称不存在，请检查模型配置", retryable=False)  # 不回显上游地址。
    if status == 429:  # 限流或额度不足允许短暂等待后重试。
        return ChatError(503, "模型服务请求过于频繁或额度不足，请稍后重试", retryable=True)  # 保留可重试语义。
    if status >= 500:  # 上游临时故障可重试一次。
        return ChatError(503, "模型服务暂时不可用，请稍后重试", retryable=True)  # 不暴露供应商堆栈。
    return ChatError(502, f"模型服务返回错误（HTTP {status}）", retryable=False)  # 其他 4xx 属于确定失败。


async def _single_stream(endpoint, headers, payload, timeout):  # 单次真实上游请求，异常由外层决定是否重试。
    async with asyncio.timeout(timeout):  # 限制整轮生成总时长，推理型模型持续输出思考过程也不会让网关无限等待。
        async for kind, text in _stream_once(endpoint, headers, payload, timeout):  # 复用唯一网络读取实现。
            yield kind, text  # 保留思考过程与正文两种增量。


async def _stream_once(endpoint, headers, payload, timeout):  # 单次真实上游请求实现。
    async with httpx.AsyncClient(timeout=httpx.Timeout(timeout), follow_redirects=False) as client:  # 客户端由生成器关闭路径负责释放。
        async with client.stream("POST", endpoint, headers=headers, json=payload) as response:  # 保持响应流直到完成或取消。
            if response.status_code >= 400:  # 不能将上游错误正文或凭证透传。
                raise _upstream_failure(response.status_code)  # 统一错误避免暴露供应商详情。
            content_type = (response.headers.get("content-type") or "").lower()  # 兼容部分网关省略媒体类型的情况。
            if content_type and not content_type.startswith("text/event-stream") and "json" in content_type:  # 200 下的 JSON 通常是错误说明而不是流。
                raise ChatError(502, "模型服务未返回流式数据，请检查接口地址与模型配置", retryable=False)  # 明确指向接口而不是重试同样请求。
            finished = False  # 只有显式完成标记才认可正常终止。
            async for line in response.aiter_lines():  # 按 SSE 行处理真实增量事件。
                if len(line) > 1_000_000:  # 单个错误上游数据行也需要保护。
                    raise ChatError(502, "模型服务流式数据不合法")  # 拒绝异常大的协议载荷。
                if not line.startswith("data:"):  # 跳过注释、空行与事件名称。
                    continue  # 标准上游控制行不属于回答。
                data = line[5:].strip()  # 兼容冒号后有无空格。
                if data == "[DONE]":  # OpenAI 标准终止事件。
                    finished = True  # 标记完整回答已结束。
                    break  # 不再读取后续无关数据。
                try:  # 错误协议不泄露原始响应内容。
                    item = json.loads(data)  # 只解码有效 JSON 数据行。
                    if not isinstance(item, dict):  # 上游数据行必须是对象。
                        raise ValueError("invalid stream")  # 转换为统一协议错误。
                    if item.get("error") is not None:  # 部分兼容服务在 200 流内返回错误对象。
                        raise ChatError(502, "模型服务返回错误，请检查模型配置或稍后重试", retryable=True)  # 保留可重试语义而不泄露错误正文。
                    choices = item.get("choices") or []  # 用量事件可以没有选项。
                    if not isinstance(choices, list):  # 协议字段类型必须严格。
                        raise ValueError("invalid choices")  # 交给统一协议错误处理。
                    if not choices:  # 正常允许独立用量事件。
                        continue  # 用量与回答文本分离。
                    choice = choices[0]  # 请求只生成一个候选回答。
                    if not isinstance(choice, dict):  # 候选必须是对象。
                        raise ValueError("invalid choice")  # 交给统一协议错误处理。
                    if choice.get("finish_reason") is not None:  # 部分兼容服务仅通过结束原因终止。
                        reason = choice["finish_reason"]  # 保留真实结束原因供调用方区分。
                        if reason == "length":  # 输出达到上限时保留已生成部分而不是整轮失败。
                            yield "truncated", ""  # 专用增量只标记截断，不携带正文。
                            finished = True  # 截断同样属于上游正常终止。
                        elif reason != "stop":  # 内容过滤等异常终止不能假装回答完整。
                            raise ChatError(422, f"模型回答被终止（{reason}），请调整问题后重试", retryable=False)  # 区分不同终止原因。
                        else:
                            finished = True  # 接受正常完成原因。
                    delta = choice.get("delta") or {}  # 推理型模型在同一增量对象中区分思考与正文。
                    if not isinstance(delta, dict):  # 增量必须是对象。
                        raise ValueError("invalid delta")  # 交给协议错误路径处理。
                    reasoning = delta.get("reasoning_content")  # 兼容 DeepSeek 风格思考过程字段。
                    text = delta.get("content")  # 只取标准正文增量。
                    if text is not None and not isinstance(text, str):  # 禁止隐式转换非文本响应。
                        raise ValueError("invalid content")  # 交给协议错误路径处理。
                    if reasoning is not None and not isinstance(reasoning, str):  # 思考过程同样必须是文本。
                        raise ValueError("invalid reasoning")  # 交给协议错误路径处理。
                except (ValueError, TypeError, KeyError, IndexError, AttributeError):  # 严格约束上游数据形状。
                    raise ChatError(502, "模型服务流式数据不合法", retryable=True) from None  # 不回显异常载荷。
                if reasoning:  # 思考过程先于正文输出时立即透传。
                    yield "reasoning", reasoning  # 前端可展示真实思考过程。
                if text:  # 空增量无需产生额外 token 事件。
                    yield "content", text  # 立即交给调用方而不缓存后再模拟流式。
            if not finished:  # 突然 EOF 不能作为成功生成。
                raise ChatError(502, "模型服务流意外中断", retryable=True)  # 保留完整性失败的明确语义。


async def _openai_stream(prompt, model, config=None, plan=None):  # 生产路径始终请求真实上游而不提供假模型。
    config = config or {}  # 兼容旧测试与无配置调用。
    plan = plan or context_budget.plan(config.get("contextWindow"), config.get("maxTokens"))  # 复用同一份自动预算。
    base = str(config.get("baseUrl") or "").strip().rstrip("/") or os.environ.get("AICE_LLM_BASE_URL", "").strip().rstrip("/")  # 数据库配置优先于部署环境。
    if not base:  # 有资料也不能伪造生成结果。
        raise ChatError(503, "未配置真实模型服务，请在模型设置中填写 API 地址或设置 AICE_LLM_BASE_URL")  # 明确指出必需的配置。
    url = httpx.URL(base)  # 使用 HTTP 库统一解析地址。
    if url.scheme not in ("http", "https") or not url.host or url.userinfo or url.query or url.fragment:  # 防止歧义配置与凭证嵌入 URL。
        raise ChatError(503, "模型服务地址配置不合法")  # 绝不回显地址与密钥。
    endpoint = base if base.endswith("/chat/completions") else base + "/chat/completions"  # 兼容标准根地址及完整端点。
    headers = {"Accept": "text/event-stream"}  # 明确请求流式协议。
    key = str(config.get("apiKey") or "") or os.environ.get("AICE_LLM_API_KEY", "")  # 数据库配置优先，本地兼容服务允许不配置密钥。
    if key:  # 没有密钥时不发送空认证头。
        headers["Authorization"] = "Bearer " + key  # 凭证只用于上游请求且不进入事件。
    model_id = str(config.get("model") or "").strip() or os.environ.get("AICE_LLM_MODEL", "").strip() or model  # 数据库模型优先于字面量别名。
    maximum = plan["outputTokens"] if config else _integer("AICE_LLM_MAX_TOKENS", plan["outputTokens"], 1, 32768)  # 数据库配置优先，环境变量仅作为无配置时的兼容兜底。
    timeout = int(config.get("timeoutSeconds") or _integer("AICE_LLM_TIMEOUT_SECONDS", 60, 1, 600))  # 网络读取超时可显式配置。
    payload = {"model": model_id, "messages": prompt["messages"], "stream": True, "max_tokens": maximum}  # 使用 OpenAI 兼容真实流式参数。
    if config.get("temperature") is not None:  # 温度由模型配置真实驱动。
        payload["temperature"] = float(config["temperature"])  # 已在校验阶段约束为 0 到 2。
    for attempt in (1, 2):  # 首包前遇到临时故障时自动重试一次，避免偶发抖动变成拒答。
        streamed = False  # 只有已输出 token 才禁止重试，防止重复回答。
        try:  # 区分协议错误与网络错误以决定是否重试。
            async for kind, text in _single_stream(endpoint, headers, payload, timeout):  # 复用唯一真实上游实现。
                streamed = True  # 记录已经向客户端发送过内容。
                yield kind, text  # 保持思考过程与正文的真实流式增量。
            return  # 完整结束时不进入重试分支。
        except ChatError as error:  # 仅对标记为可重试且尚未输出内容的首包失败重试。
            if attempt == 1 and not streamed and error.retryable:  # 第二次失败或已输出内容立即结束。
                await asyncio.sleep(0.6)  # 短暂退避避免瞬时拥塞。
                continue  # 使用同一请求参数重新连接。
            raise  # 保持已分类的公开错误。
        except httpx.ConnectError:  # 连接阶段失败通常来自瞬时网络问题。
            if attempt == 1 and not streamed:  # 尚未输出任何内容才允许重试。
                await asyncio.sleep(0.6)  # 短暂退避后重连。
                continue  # 重新建立连接。
            raise  # 第二次仍失败交由外层统一脱敏。
        except httpx.TimeoutException:  # 读取超时已经消耗完整时限，不再叠加重试。
            raise  # 由调用方映射为 504。
        except httpx.HTTPError:  # 其他协议级错误不再重试。
            raise  # 由调用方统一脱敏为 502。


async def _watch_disconnect(request):  # 即使上游读取阻塞也持续检查客户端状态。
    while True:  # 直到请求断连或外层清理取消监测。
        if await request.is_disconnected():  # 复用 Starlette 请求接口而不依赖具体路由。
            return  # 完成监测任务通知主循环取消读取。
        await asyncio.sleep(0.05)  # 短间隔异步让出执行权。


async def _close(stream):  # 统一清理注入迭代器与真实上游生成器。
    close = getattr(stream, "aclose", None)  # 使用异步迭代器约定的关闭入口。
    if close is not None:  # 自定义迭代器可以不提供关闭方法。
        with suppress(Exception):  # 清理异常不能覆盖既有公开错误。
            await close()  # 强制执行上游 finally 与 HTTP 上下文退出。


async def stream_chat(body, request=None, retriever=None, upstream=None):  # 主代理路由直接转交此异步 SSE 生成器。
    stream, pending, watcher = None, None, None  # 保存所有资源供完成、失败与取消路径共同清理。
    persona = {}  # 无效输入也可以使用安全默认拒答。
    try:  # 所有业务错误都统一为 error 后显式 done。
        query, space, top_k, mode, persona, history, model, config, web, system_prompt, allow_changes = _validate(body)  # 在访问索引与模型前验证输入。
        plan = context_budget.plan(config.get("contextWindow"), config.get("maxTokens"))  # 按模型上下文窗口自动计算资料、历史与输出预算。
        budget = _context_override()  # 显式环境变量仍可覆盖自动上下文。
        if budget is None:  # 未配置覆盖时使用自动预算。
            budget = plan["inputChars"]  # 资料与问题共用的字符预算。
        if request is not None and await request.is_disconnected():  # 已断连时不访问任何上游。
            return  # 断连无需向无人接收的连接发送 done。
        if request is not None:  # 只在存在实际请求时启动独立监测。
            watcher = asyncio.create_task(_watch_disconnect(request))  # 与检索和生成过程并行监测。
        engine = retriever if retriever is not None else Retriever(Settings())  # 默认生产依赖复用既有公共配置。
        result = await asyncio.to_thread(engine.retrieve, query, space, top_k=top_k, mode=mode)  # 同步检索在线程执行以保持事件循环响应断连。
        if inspect.isawaitable(result):  # 测试或未来实现可显式注入异步检索器。
            result = await result  # 仍等待真实检索结果而不默认降级。
        if watcher is not None and watcher.done():  # 检索期间发生断连时禁止开始生成。
            return  # 上游尚未构造无需额外关闭。
        chunks = result.get("chunks", []) if isinstance(result, dict) else result  # 公共检索返回字典也支持显式测试列表。
        chunks = [item for item in chunks if isinstance(item, dict) and item.get("space") == space]  # 再次约束当前空间防止注入结果串空间。
        extra = assistant_rules(system_prompt, allow_changes)  # 权限协议与自定义要求只追加在硬规则之后。
        prompt = build_prompt(persona, chunks, query, history, allow_general=web, budget=budget, history_budget=plan["historyChars"], extra=extra)  # 预算与定位校验由唯一构造函数执行。
        unreferenced = False  # 标记本轮是否使用通用知识而非本地资料。
        if not prompt["selected_chunks"]:  # 空召回或所有资料超预算时不使用本地证据。
            if not web:  # 联网关闭时保持原有严格拒答。
                answer = refusal_text(persona)  # 按策略返回固定拒答。
                yield _event("token", {"text": answer})  # 保持与普通回答相同的 token 契约。
                yield _event("citations", {"citations": []})  # 明确清空引用。
                yield _event("done", {"answer": answer, "refused": True})  # 显式终止并阻止保存为成功历史。
                return  # 空命中且不允许通用回答的路径结束。
            prompt = build_general_prompt(persona, query, history, history_budget=plan["historyChars"], extra=extra)  # 联网开启时改用无资料提示词直接回答。
            unreferenced = True  # 最终 done 事件必须让前端标注未使用本地资料。
        limit = _integer("AICE_LLM_MAX_CHARS", plan["answerChars"], 1, 1_000_000)  # 回答字符上限默认跟随输出预算。
        source = upstream(prompt, model) if callable(upstream) else upstream  # 注入函数接收实际提示词和请求模型名。
        if inspect.isawaitable(source):  # 允许工厂通过协程构造异步迭代器。
            source = await source  # 工厂只在允许生成时调用（有本地资料或联网开启）。
        stream = (source if source is not None else _openai_stream(prompt, model, config, plan)).__aiter__()  # 没有注入时固定使用数据库模型配置与自动预算。
        parts, length = [], 0  # 仅为最终校验保留已实时发送的有界回答。
        reasoning_length = 0  # 思考过程只展示不参与答案校验。
        truncated = False  # 记录输出是否因达到上限被截断。
        while True:  # 对上游每个真实增量立即输出一个 token 事件。
            pending = asyncio.create_task(anext(stream))  # 使等待上游的操作可以被断连抢占。
            waiting = {pending, watcher} if watcher is not None else {pending}  # 无请求时省去断连监测任务。
            done, _ = await asyncio.wait(waiting, return_when=asyncio.FIRST_COMPLETED)  # 同时等待数据或客户端断连。
            if watcher is not None and watcher in done:  # 无论上游是否有数据都优先终止断连请求。
                return  # finally 会取消未完成读取并关闭上游。
            try:  # 获取本次增量或正常结束状态。
                kind, text = pending.result()  # 此时任务已经完成不会额外阻塞。
            except StopAsyncIteration:  # 上游完整迭代结束才进入最终引用校验。
                break  # 不提前把临时 token 标记为成功。
            if kind not in ("reasoning", "content", "truncated") or not isinstance(text, str):  # 注入流也必须满足文本增量契约。
                raise ChatError(502, "模型服务流式数据不合法")  # 不通过隐式转换掩盖协议错误。
            if kind == "truncated":  # 上游因输出上限结束。
                truncated = True  # 保留已生成正文但在终止事件中标注不完整。
                continue  # 截断标记不产生 token 事件。
            if kind == "reasoning":  # 思考过程单独作为实时事件，不进入最终答案。
                reasoning_length += len(text)  # 记录思考过程总长度。
                if reasoning_length <= REASONING_LIMIT:  # 超过展示上限后静默忽略但仍等待正文。
                    yield _event("reasoning", {"text": text})  # 前端实时展示真实思考过程。
                continue  # 思考过程不计入答案长度与引用校验。
            length += len(text)  # 按实际生成字符累计限制。
            if length > limit:  # 在输出超限增量前终止生成。
                raise ChatError(502, "模型回答超过文本上限")  # 后续 done 明确拒绝已输出的部分答案。
            if text:  # 空白控制增量不必输出。
                parts.append(text)  # 为最终答案及跨增量引用提取保存正文。
                yield _event("token", {"text": text})  # 不预缓冲全答案也不逐字伪造模型速度。
        answer = "".join(parts)  # 聚合的答案与前面实际 token 完全一致。
        numbers = [int(value) for value in re.findall(r"\[(\d+)\]", answer)]  # 可正确识别跨 token 边界的引用。
        allowed = {item["number"]: item for item in prompt["citations"]}  # 可引用范围只来自实际上下文。
        if not answer.strip():  # 推理型模型可能只输出思考过程而没有正文
            raise ChatError(422, "模型未生成回答正文，请把最大输出设为自动或增大最大输出")  # 明确指向输出预算而不是引用校验
        valid = [number for number in dict.fromkeys(numbers) if number in allowed]  # 只保留真实存在的引用编号。
        citations = [allowed[number] for number in valid]  # 无效编号不进入引用面板，但保留模型给出的答案。
        by_id = {item.get("chunk_id"): item for item in prompt.get("selected_chunks", []) if item.get("chunk_id")}  # 用真实切片补可展示摘录。
        enriched = []  # 引用顺序保持回答出现顺序。
        for citation in citations:  # 只增强有效引用条目。
            chunk = by_id.get(citation.get("chunk_id")) or {}  # 定位不到时保持原字段。
            text = str(chunk.get("text", ""))[:400]  # 摘录有界，避免大段正文进入事件。
            item = dict(citation)  # 不修改 prompt 内部共享对象。
            item["text"] = text  # 前端引用面板展示的实际摘录。
            item["score"] = chunk.get("score")  # 检索分数可为空。
            item["mode"] = mode  # 本轮检索模式。
            item["tokens"] = max(1, len(text) // 2)  # 有界估算，仅用于检索过程展示。
            enriched.append(item)  # 保存增强后的公开引用。
        yield _event("citations", {"citations": enriched})  # 不泄露未引用的召回来源。
        final = {"answer": answer, "refused": False, "citationMissing": not enriched and not unreferenced}  # 没有引用时保留答案并显式标记，避免整体拒答。
        if unreferenced:  # 通用知识回答让客户端显示未使用本地资料。
            final["unreferenced"] = True  # 只在本次新增分支增加字段，保持既有成功契约不变。
        if truncated:  # 输出达到上限时保留部分回答但明确标注不完整。
            final["truncated"] = True  # 前端据此提示增大输出或改用自动预算。
        yield _event("done", final)  # 显式终止并允许保存带标注的成功回答。
    except asyncio.CancelledError:  # ASGI 或调用方取消时保持取消传播。
        raise  # finally 确保真实上游连接随之关闭。
    except Exception as error:  # 任何失败都不能留下缺少终止事件的业务流。
        if watcher is not None and watcher.done():  # 已断连时不继续向客户端写错误。
            return  # 清理由 finally 完成。
        if isinstance(error, ChatError):  # 业务错误已经具有公开安全文案。
            code, message = error.code, error.message  # 不重新暴露底层内容。
        elif isinstance(error, (TimeoutError, asyncio.TimeoutError)):  # 整轮生成超过配置时限。
            code, message = 504, "模型服务响应超过时限，请增大模型超时或缩短问题"  # 指向可调整的模型配置。
        elif isinstance(error, httpx.TimeoutException):  # 网络超时与连接失败分开报告。
            code, message = 504, "模型服务请求超时"  # 不包含上游地址。
        elif isinstance(error, httpx.HTTPError):  # 连接、协议等底层网络错误统一脱敏。
            code, message = 502, "模型服务连接失败"  # 不回显异常字符串或密钥。
        elif isinstance(error, PermissionError):  # 检索器授权失败保持明确拒绝。
            code, message = 403, "无权访问该空间"  # 不暴露实际路径。
        else:  # 检索依赖、环境和不可预测上游错误统一安全失败。
            code, message = 503, "聊天能力暂不可用，请检查检索与模型配置"  # 保证不输出内部异常详情。
        answer = refusal_text(persona)  # 最终答案始终明确拒答而不提交错误的部分答案。
        yield _event("error", {"code": code, "message": message})  # 客户端收到此事件必须撤销本轮暂态回答。
        yield _event("token", {"text": answer})  # 以拒答文案明确替代失败回答。
        yield _event("citations", {"citations": []})  # 清空先前可能显示的资料状态。
        yield _event("done", {"answer": answer, "refused": True})  # 所有业务错误显式终止且不落成功历史。
    finally:  # 每条路径都释放断连任务和上游连接。
        if pending is not None:  # 包括正在阻塞读取的上游任务。
            if not pending.done():  # 必须先取消读取才能调用异步生成器关闭。
                pending.cancel()  # 注入流和真实 HTTP 读取都会收到取消。
            with suppress(asyncio.CancelledError, Exception):  # 消费任务异常避免事件循环警告。
                await pending  # 等待读取退出后再关闭生成器。
        if stream is not None:  # 上游一旦创建就必须进入关闭流程。
            await _close(stream)  # 调用显式 aclose 以运行所有 finally。
        if watcher is not None:  # 监测任务也不能残留在请求之后。
            watcher.cancel()  # 正常完成时停止后台轮询。
            with suppress(asyncio.CancelledError, Exception):  # 消费预期取消状态。
                await watcher  # 确认监测资源已释放。
