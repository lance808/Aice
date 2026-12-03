import os  # 读取无需修改现有配置类的向量路径覆盖值。
from pathlib import Path  # 从全文索引目录推导派生索引位置。
from threading import RLock  # 同一检索器的同步流程串行执行。
from .rrf import fuse  # 纯标准库融合模块不加载可选模型依赖。


_SYNC_LOCK = RLock()  # 同进程不同请求的检索器共享同步锁防止清单交错覆盖。


class Retriever:  # 统一全文、向量和倒数排名融合的公共检索入口。
    def __init__(self, settings=None, embedder=None, store=None):  # 测试可注入显式嵌入器和真实临时存储。
        self._settings = settings  # 未提供配置时也延迟读取环境。
        self._embedder = embedder  # 默认真实嵌入器只在向量操作时构造。
        self._store = store  # 默认 Chroma 存储只在向量操作时构造。
        self._index = None  # 全文索引首次需要时再构造。
        self._lock = _SYNC_LOCK  # 跨请求实例共享同步锁防止向量和清单交错更新。

    @property  # 对外暴露实际使用配置。
    def settings(self):  # 没有显式注入时按既有配置公共接口读取。
        if self._settings is None:  # 只有真正开始检索时才读取配置。
            from .config import Settings  # 保持模块导入无模型依赖。
            self._settings = Settings()  # 保存本实例一致的空间白名单和路径。
        return self._settings  # 返回调用方配置或现有配置类。

    @property  # 保留可注入与惰性创建的标准全文索引入口。
    def index(self):  # 关键词分支固定使用既有 FTSIndex。
        if self._index is None:  # 仅在第一次全文操作时打开数据库。
            from .fts_index import FTSIndex  # 标准库索引不依赖 Chroma 或 FastEmbed。
            self._index = FTSIndex(self.settings.index)  # 始终复用公共配置中的全文路径。
        return self._index  # 返回复用的索引实例。

    @property  # 暴露实际嵌入器以便检查模型身份。
    def embedder(self):  # 首次使用向量功能时创建真实语义后端。
        if self._embedder is None:  # 关键词模式无需构造缓存或加载依赖。
            from .embedder import Embedder  # 此模块本身仍然只导入标准库。
            default = Path(self.settings.index).parent / "embeddings.db"  # 缓存与公共 Settings 默认路径一致并明确属于派生数据。
            path = Path(os.environ.get("AICE_EMBED_CACHE_PATH", getattr(self.settings, "embedding_cache", default)))  # 支持公共配置类的缓存路径及环境覆盖。
            self._embedder = Embedder(path)  # 缺省真实模式绝不注入合成后端。
        return self._embedder  # 返回显式注入或真实缓存嵌入器。

    @property  # 存储仅在向量查询和同步时需要。
    def store(self):  # 以持久化 Chroma 保存检索派生索引。
        if self._store is None:  # 模块导入和全文检索不要求可选依赖已安装。
            from .vector_store import VectorStore  # Chroma 在构造内部才真正导入。
            default = Path(self.settings.index).parent / "chroma"  # 默认使用全文数据库旁的独立目录。
            path = Path(os.environ.get("AICE_VECTOR_PATH", getattr(self.settings, "vector", default)))  # 使用公共配置类的向量路径及环境覆盖。
            self._store = VectorStore(path)  # 初始化显式向量持久化集合。
        return self._store  # 返回注入或默认向量存储。

    def _check_space(self, space):  # 统一检索与同步的空间授权边界。
        if hasattr(self.settings, "space_path"):  # 真实配置同时负责白名单与符号链接边界。
            self.settings.space_path(space)  # 未授权空间在访问任何索引前失败。
        elif space not in self.settings.spaces:  # 轻量测试配置仍需显式空间白名单。
            raise PermissionError("无权访问该空间")  # 不因依赖注入放宽跨空间访问。

    def retrieve(self, query, space, top_k=5, mode="rrf") -> dict:  # 返回完整公共分块列表和实际采用模式。
        if mode not in {"fts", "keyword", "vector", "rrf"}:  # 可保留直调者使用的关键词别名。
            raise ValueError("mode 必须为 fts、keyword、vector 或 rrf")  # 失败时绝不自动改变用户选择。
        self._check_space(space)  # 在加载模型前执行授权校验。
        if not isinstance(query, str):  # 公共接口也独立校验查询类型。
            raise ValueError("query 必须是字符串")  # 避免后端抛出模糊类型异常。
        if not query.strip() or top_k <= 0:  # 空查询和零结果无需加载模型。
            return {"chunks": [], "mode": mode}  # 清楚保留调用方所选模式。
        keywords = self.index.query_keyword(query, space, top_k) if mode in {"fts", "keyword", "rrf"} else []  # 关键词路由始终使用既有中文 FTS 实现。
        if mode in {"fts", "keyword"}:  # 关键词分支完全独立于向量依赖。
            return {"chunks": keywords, "mode": mode}  # 所有公共字段由既有索引保全。
        vector = self.embedder.embed_batch([query])[0]  # 查询使用与文档相同真实模型及归一化缓存。
        vectors = self.store.query(vector, space, top_k=top_k)  # 存储层强制空间过滤和默认距离阈值。
        chunks = vectors if mode == "vector" else fuse([keywords, vectors], k=60, top_k=top_k)  # 融合仅使用每条路由名次。
        return {"chunks": chunks, "mode": mode}  # 对调用方如实报告当前检索模式。

    def sync(self, space=None) -> dict:  # 从全文真相清单增量同步新增变更文档及所有失效分块。
        spaces = [space] if space is not None else sorted(self.settings.spaces)  # 省略空间时仅扫描显式授权空间。
        for selected in spaces:  # 在任何向量更新前验证所有目标空间。
            self._check_space(selected)  # 路径越界和未知空间均立即拒绝。
        totals = {"spaces": len(spaces), "documents": 0, "chunks": 0, "updated_documents": 0, "unchanged_documents": 0, "deleted_chunks": 0}  # 返回可验收的实际增量统计。
        with self._lock:  # 同一实例同步整体串行执行。
            for selected in spaces:  # 逐空间对账以保持查询边界明确。
                documents = self.index.all_docs(selected)  # 独立清单包含完全空的文档。
                chunks = [item for item in self.index.chunks(selected) if str(item.get("text", "")).strip()]  # 纯空白切片不能进入嵌入后端。
                model_id = str(self.embedder.model_id)  # 模型变化也使文档成为待更新项。
                previous = self.store.all_docs(selected, model_id=model_id)  # 只信任同一真实模型已同步的哈希。
                existing = self.store.list_chunks(selected)  # 向量分块清单用于删除消失及缩短文档的旧窗口。
                current_ids = {item["chunk_id"] for item in chunks}  # 当前真相中的全部稳定公共主键。
                existing_ids = {item["chunk_id"] for item in existing}  # 存储实际拥有的稳定公共主键。
                changed = {doc_id for doc_id, doc_hash in documents.items() if previous.get(doc_id) != doc_hash}  # 新增和变更文档需要处理。
                changed.update(item["doc_id"] for item in chunks if item["chunk_id"] not in existing_ids)  # 修复向量存储缺失分块而不重算其他文档。
                changed.update(item["doc_id"] for item in existing if item["doc_id"] in documents and item["hash"] != documents[item["doc_id"]])  # 修复残存旧哈希与清单不一致的文档。
                pending = [item for item in chunks if item["doc_id"] in changed]  # 未变化文档完全不调用嵌入接口。
                if pending:  # 文档变空时无需生成任何虚假向量。
                    embeddings = self.embedder.embed_batch([item["text"] for item in pending])  # 所有变更文档统一批量计算并复用文本缓存。
                    self.store.upsert(pending, embeddings)  # 新向量成功后才清理过期主键。
                stale_ids = existing_ids - current_ids  # 删除文档、变空文档及减少窗口均产生失效主键。
                self.store.delete_ids(selected, stale_ids)  # 只删除当前空间实际过期分块。
                self.store.record_docs(selected, documents, model_id)  # 所有向量操作成功后提交包含空文档的同步清单。
                totals["documents"] += len(documents)  # 当前真相文档总数包含空文档。
                totals["chunks"] += len(pending)  # 实际送入嵌入及写入流程的分块数。
                totals["updated_documents"] += len(changed)  # 新增、变更和修复的文档数量。
                totals["unchanged_documents"] += len(documents) - len(changed)  # 可确认增量跳过的文档数量。
                totals["deleted_chunks"] += len(stale_ids)  # 实际删除的过期向量主键数量。
        return totals  # 同步失败时不会错误提交新的空间文档哈希。
