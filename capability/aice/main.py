import hashlib  # 为文档与切片构造稳定标识
import tempfile  # 使用临时源文件复用同一 Markdown 解析逻辑
from pathlib import Path  # 处理临时文件路径
from fastapi import Depends, FastAPI, HTTPException  # 创建内部 HTTP 服务和认证依赖
from .chunker import chunk_sections  # 把标题段落切为带定位信息的窗口
from .config import Settings  # 读取白名单和索引路径
from .fts_index import FTSIndex  # 访问可重建中文关键词索引
from .internal_auth import require_internal  # 所有能力调用必须通过服务间认证
from .parser import load_doc, split_by_heading  # 复用 frontmatter 和标题解析器
from .reindex import rebuild  # 调用原子全量重建逻辑
from .schemas import ParseRequest, QueryRequest, ReindexRequest  # 严格校验服务输入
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
@app.post("/reindex", dependencies=[Depends(require_internal)])  # 重建只能由受信任的网关发起
def reindex(body: ReindexRequest):  # 全量解析和写入在工作线程中完成
    settings = Settings()  # 构造本次重建的路径和白名单
    selected = settings.spaces if body.space is None else {body.space: settings.spaces.get(body.space)}  # 可按单空间触发
    for space in selected:  # 所有将被重建的空间都必须通过授权路径检查
        settings.space_path(space)  # 禁止未知空间与链接越界
    return rebuild(settings.vault, FTSIndex(settings.index), selected)  # 原子替换派生内容，不修改 Markdown
