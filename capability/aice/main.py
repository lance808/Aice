from functools import lru_cache  # 同一部署复用模型和连接组件，避免每次新问题重新加载 ONNX
import hashlib  # 为文档与切片构造稳定标识
import tempfile  # 使用临时源文件复用同一 Markdown 解析逻辑
from pathlib import Path  # 处理临时文件路径
from fastapi import Depends, FastAPI, HTTPException, Request  # 创建内部 HTTP 服务和认证依赖
from .chunker import chunk_sections  # 把标题段落切为带定位信息的窗口
from .config import Settings  # 读取白名单和索引路径
from .fts_index import FTSIndex  # 访问可重建中文关键词索引
from .incremental import INDEX_LOCK, sync_changed  # 重建、同步与增量共享一致性锁
from .internal_auth import require_internal  # 所有能力调用必须通过服务间认证
from .parser import load_doc, split_by_heading  # 复用 frontmatter 和标题解析器
from .reindex import rebuild  # 调用原子全量重建逻辑
from .schemas import ParseRequest, QueryRequest, ReindexRequest, RetrieveRequest, ChatRequest, IncrementalRequest, DocumentsRequest, StatsRequest  # 严格校验服务输入
app = FastAPI(title="Aice internal capability", docs_url=None, redoc_url=None)  # 内部能力服务默认不开放交互文档
@app.exception_handler(PermissionError)  # 白名单拒绝统一为权限错误
async def forbidden(request, error):  # 不将本地目录暴露给调用方
    from fastapi.responses import JSONResponse  # 仅在错误路径构造安全响应
    return JSONResponse(status_code=403, content={"detail": "无权访问该空间"})  # 未知与越界空间保持一致
@app.exception_handler(ValueError)  # 无效 frontmatter 和配置输入统一错误响应
async def invalid_input(request, error):  # 防止返回源文件路径与解析器内部细节
    from fastapi.responses import JSONResponse  # 构造稳定的参数错误
    return JSONResponse(status_code=400, content={"detail": "文档内容或配置不合法"})  # 对外仅保留可处理的错误分类
@app.get("/health")  # 允许容器探活，无需内部令牌
async def health():  # 健康检查不访问文档正文
    return {"status": "ok"}  # 返回稳定探活契约
@app.post("/parse", dependencies=[Depends(require_internal)])  # 内部认证成功后才解析内容
async def parse(body: ParseRequest):  # 返回完整标题路径和源行号
    Settings().space_path(body.space)  # 先验证空间，不允许借解析请求扩展目录范围
    with tempfile.TemporaryDirectory(prefix="aice-parse-") as temporary:  # 输入文件仅在本次请求期间存在
        path = Path(temporary) / "source.md"  # 不把客户端文档标识当作磁盘路径
        path.write_text(body.content, encoding="utf-8")  # 保持输入文本和行号语义
        loaded = load_doc(path)  # 解析 frontmatter 与正文起始行
    sections = split_by_heading(loaded["text"], loaded["start_line"])  # 保留源文件真实行号
    pieces = chunk_sections(sections, body.size, body.overlap)  # 代码块保持原子完整
    content_hash = hashlib.sha256(body.content.encode()).hexdigest()  # 完整内容指纹供增量索引使用
    for ordinal, piece in enumerate(pieces):  # 为每个切片补充稳定引用元数据
        seed = f"{body.space}\0{body.doc_id}\0{ordinal}\0{piece['text']}"  # 相同输入重试应得到同一切片编号
        piece.update(chunk_id=hashlib.sha256(seed.encode()).hexdigest(), doc_id=body.doc_id, space=body.space, hash=content_hash)  # 元数据不包含绝对路径
    return {"metadata": loaded["metadata"], "chunks": pieces}  # 网关可直接透传或交给后续嵌入流程
@app.post("/query", dependencies=[Depends(require_internal)])  # 仅供已授权网关或内部验收执行关键词检索
def query(body: QueryRequest):  # 同步端点由 FastAPI 工作线程处理 SQLite I/O
    settings = Settings()  # 每次读取当前部署配置
    settings.space_path(body.space)  # 空间未授权时不触碰索引
    return {"chunks": FTSIndex(settings.index).query_keyword(body.query, body.space, body.top_k)}  # 所有查询强制空间过滤
@lru_cache(maxsize=8)  # 只缓存有限组独立数据目录的检索器
def _retriever(index, vector, cache, vault, spaces):  # 配置指纹确保测试与不同部署不串用模型状态
    from .retrieve import Retriever  # 模型模块直到第一次使用才导入
    return Retriever(Settings())  # 共享批量嵌入缓存与已加载模型
def get_retriever(settings):  # 主接口通过配置指纹选择共享检索器
    return _retriever(str(settings.index), str(settings.vector), str(settings.embedding_cache), str(settings.vault), tuple(sorted(settings.spaces.items())))  # 所有文件边界均纳入缓存键
@app.post("/retrieve", dependencies=[Depends(require_internal)])  # 为网关提供空间隔离的统一检索契约
def retrieve(body: RetrieveRequest):  # 模型和索引 I/O 在线程池执行
    from .retrieve import Retriever  # 惰性导入使纯 FTS 功能不依赖向量库安装状态
    settings = Settings()  # 取得本次请求的授权边界
    settings.space_path(body.space)  # 未授权时不加载模型也不读取索引
    try:  # 向量依赖或模型不可用时给出可恢复的服务状态
        return get_retriever(settings).retrieve(body.query, body.space, body.top_k, body.mode)  # 向量与融合使用真实嵌入后端
    except (ImportError, RuntimeError, OSError) as error:  # 不把模型路径、网络凭证与堆栈泄露出去
        raise HTTPException(status_code=503, detail="检索能力暂不可用，请检查模型与索引配置") from None  # 禁止静默降级并误标为语义检索
@app.post("/chat", dependencies=[Depends(require_internal)])  # 内部流式问答由网关统一授权
async def chat(body: ChatRequest, request: Request):  # 请求对象用于及时发现网关断连
    from fastapi.responses import StreamingResponse  # 原生 ASGI 流式响应支持取消传播
    from .chat import stream_chat  # 生成逻辑与路由解耦，便于契约测试
    settings = Settings()  # 在流开始前校验空间授权
    settings.space_path(body.space)  # 未授权空间返回明确 HTTP 403 而不启动模型
    return StreamingResponse(stream_chat(body.model_dump(), request=request, retriever=get_retriever(settings)), media_type="text/event-stream", headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"})  # 按真实上游增量透传并显式结束
@app.post("/sync", dependencies=[Depends(require_internal)])  # 关键词重建后显式同步向量派生索引
def sync(body: ReindexRequest):  # 只对变更的文档重新嵌入
    from .retrieve import Retriever  # 延迟导入嵌入与 Chroma 组件
    settings = Settings()  # 读取当前空间与索引路径
    if body.space is not None:  # 指定空间时先验证白名单
        settings.space_path(body.space)  # 拒绝空间编号伪装路径
    try:  # 将缺少模型或存储依赖归一为运行状态
        with INDEX_LOCK:  # 与增量和全量源清单更新互斥
            return get_retriever(settings).sync(body.space)  # 显式返回实际同步统计
    except (ImportError, RuntimeError, OSError):  # 模型未安装或目录不可写均明确报告
        raise HTTPException(status_code=503, detail="向量同步不可用，请检查模型与索引配置") from None  # 保留旧关键词索引可用性
@app.post("/reindex", dependencies=[Depends(require_internal)])  # 重建只能由受信任的网关发起
def reindex(body: ReindexRequest):  # 全量解析和写入在工作线程中完成
    settings = Settings()  # 构造本次重建的路径和白名单
    selected = settings.spaces if body.space is None else {body.space: settings.spaces.get(body.space)}  # 可按单空间触发
    for space in selected:  # 所有将被重建的空间都必须通过授权路径检查
        settings.space_path(space)  # 禁止未知空间与链接越界
    with INDEX_LOCK:  # 全量重建与并发增量和向量同步不能交错写清单
        return rebuild(settings.vault, FTSIndex(settings.index), selected)  # 原子替换派生内容，不修改 Markdown
@app.post("/incremental", dependencies=[Depends(require_internal)])  # Git 提交后只重新处理发生变化的文档
def incremental(body: IncrementalRequest):  # 在工作线程完成扫描与数据库事务
    settings = Settings()  # 固定本次白名单和索引路径
    if body.space is not None:  # 指定空间必须先通过路径授权
        settings.space_path(body.space)  # 不能借增量接口遍历任意目录
    try:  # 模型不可用时任务明确失败，可由运维重新发起
        return sync_changed(settings, body.space, body.vector, get_retriever(settings) if body.vector else None)  # 复用模型和文档指纹实现真正增量
    except (ImportError, RuntimeError, OSError):  # 不输出内部路径和凭证
        raise HTTPException(status_code=503, detail="增量索引不可用，请检查文档与模型配置") from None  # 不把失败伪造成完成
@app.post("/documents", dependencies=[Depends(require_internal)])  # 网关文档列表读取真实索引清单
def documents(body: DocumentsRequest):  # 只允许已授权空间
    settings = Settings()  # 读取当前白名单
    settings.space_path(body.space)  # 未授权空间不读取索引
    index = FTSIndex(settings.index)  # 复用只读索引
    counts = {}  # 统计每个文档的真实切片数
    chunks = index.chunks(body.space)  # 读取当前空间全部公共切片
    for chunk in chunks:  # 只累计内部计数，不返回正文
        doc_id = str(chunk.get("doc_id", ""))
        if doc_id:
            counts[doc_id] = counts.get(doc_id, 0) + 1
    docs = index.all_docs(body.space)  # 文档到摘要的清单包含空文档
    return {"space": body.space, "documents": [{"doc_id": doc_id, "hash": doc_hash, "chunk_count": counts.get(doc_id, 0)} for doc_id, doc_hash in sorted(docs.items())], "total_chunks": len(chunks)}  # 不泄露正文与磁盘位置
@app.post("/stats", dependencies=[Depends(require_internal)])  # 网关概览读取索引统计
def stats(body: StatsRequest):  # 省略空间时统计全部白名单
    settings = Settings()  # 读取当前部署空间
    selected = settings.spaces if body.space is None else {body.space: settings.spaces.get(body.space)}  # 只处理明确空间
    result, total_docs, total_chunks = [], 0, 0  # 逐空间聚合
    index = FTSIndex(settings.index)  # 复用只读索引
    for name in selected:  # 每个空间都必须通过路径授权
        settings.space_path(name)  # 拒绝未知空间与链接越界
        docs = index.all_docs(name)  # 文档清单
        count = len(index.chunks(name))  # 真实切片数
        result.append({"space": name, "documents": len(docs), "chunks": count})  # 只返回统计
        total_docs += len(docs)  # 汇总文档数
        total_chunks += count  # 汇总切片数
    return {"spaces": result, "documents": total_docs, "chunks": total_chunks}  # 供概览与文档页共用
