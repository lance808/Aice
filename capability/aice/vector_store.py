import hashlib  # 为不同空间中同名公共分块生成隔离内部标识。
import json  # 无损编码 Chroma 不支持的列表和嵌套元数据。
import math  # 校验查询距离阈值。
from pathlib import Path  # 管理持久化向量目录。
import sqlite3  # 额外保存包含空文档的增量同步清单。
from threading import RLock  # 同一实例串行执行存储与清单更新。
from .embedder import normalize_vectors  # 复用有效性和归一化检查但不加载模型。


class VectorStore:  # 持久化余弦 Chroma 集合和独立文档清单。
    def __init__(self, path: Path, collection_name="aice_chunks"):  # 初始化时禁止任何默认嵌入函数。
        self.path = Path(path)  # 调用方可显式选择向量存储目录。
        self.path.mkdir(parents=True, exist_ok=True)  # 初始化持久化目录。
        self.collection_name = collection_name  # 清单按集合隔离。
        self._lock = RLock()  # 同实例写入和清单操作串行化。
        from chromadb import PersistentClient  # 仅实际构造存储时要求安装 Chroma。
        from chromadb.config import Settings  # 显式关闭非必要的遥测。
        self._client = PersistentClient(path=str(self.path), settings=Settings(anonymized_telemetry=False))  # 使用真实持久化客户端。
        self._collection = self._client.get_or_create_collection(name=collection_name, metadata={"hnsw:space": "cosine"}, embedding_function=None)  # 禁止文本自动嵌入和意外模型下载。
        if (self._collection.metadata or {}).get("hnsw:space") != "cosine":  # 已有同名集合也必须满足余弦距离契约。
            raise ValueError("已有 Chroma 集合必须使用 cosine 距离")  # 避免配置漂移改变阈值语义。
        self._manifest = self.path / "aice_manifest.sqlite3"  # 独立清单可以记录没有向量的空文档。
        connection = sqlite3.connect(str(self._manifest))  # 清单使用标准库短连接。
        try:  # 建表失败也释放连接。
            with connection:  # 在事务中初始化清单表。
                connection.execute("CREATE TABLE IF NOT EXISTS documents (collection_name TEXT NOT NULL, space TEXT NOT NULL, doc_id TEXT NOT NULL, hash TEXT NOT NULL, model_id TEXT NOT NULL, PRIMARY KEY(collection_name, space, doc_id))")  # 清单同时记录文档哈希和真实嵌入模型。
        finally:  # 避免持久持有额外数据库句柄。
            connection.close()  # 清理短连接。

    @staticmethod  # 内部主键编码不依赖实例。
    def _id(space, chunk_id):  # 相同公共标识在不同空间也互不覆盖。
        return hashlib.sha256(json.dumps([space, chunk_id], ensure_ascii=False).encode("utf-8")).hexdigest()  # 使用无歧义编码生成稳定内部键。

    @staticmethod  # 元数据恢复逻辑与存储实例状态无关。
    def _decode(metadata, document=None):  # 将完整 JSON 公共字典还原给检索调用方。
        item = json.loads(metadata["_aice_chunk"])  # 原始扩展字段与非标量字段均完整恢复。
        if document is not None:  # 文本以 Chroma document 作为检索输出来源。
            item["text"] = document  # 保持存储正文与公共字典一致。
        item.setdefault("score", 0.0)  # 普通清单读取也保留公共评分字段。
        return item  # 不泄露内部 JSON 包装字段。

    def upsert(self, chunks, embeddings):  # 显式向量写入且同一空间公共标识幂等。
        chunks = list(chunks)  # 接受迭代输入并固定当前批次。
        embeddings = normalize_vectors(embeddings)  # 拒绝零向量、非有限值和批次维度漂移。
        if len(chunks) != len(embeddings):  # 文本和向量必须逐项对应。
            raise ValueError("chunks 与 embeddings 数量不一致")  # 校验失败前不触碰集合。
        prepared = {}  # 同一次调用重复公共标识只写最后一条。
        for chunk, vector in zip(chunks, embeddings):  # 预先编码完整批次后再写入。
            if any(not isinstance(chunk.get(key), str) or not chunk[key] for key in ("chunk_id", "doc_id", "space", "text")):  # 核心公共字段必须为非空字符串。
                raise ValueError("分块必须包含非空 chunk_id/doc_id/space/text")  # 避免无空间或不可删除的记录。
            item = dict(chunk)  # 不修改调用方共享字典。
            item.setdefault("heading_path", [])  # 补全与 FTS 对齐的常用公共字段。
            item.setdefault("line_start", 1)  # 缺少行号时提供公共默认值。
            item.setdefault("line_end", item["line_start"])  # 末行默认等于首行。
            item.setdefault("metadata", {})  # 扩展元数据保持字典。
            item.setdefault("hash", item["metadata"].get("hash", ""))  # 兼容仅在元数据中提供文档哈希的调用方。
            metadata = {"space": item["space"], "doc_id": item["doc_id"], "chunk_id": item["chunk_id"], "hash": str(item["hash"]), "heading_path": json.dumps(item["heading_path"], ensure_ascii=False), "metadata": json.dumps(item["metadata"], ensure_ascii=False, default=str), "_aice_chunk": json.dumps(item, ensure_ascii=False, default=str, allow_nan=False)}  # 非标量字段全部显式 JSON 编码并保留完整公共字典。
            prepared[self._id(item["space"], item["chunk_id"])] = (item["text"], metadata, vector)  # 稳定内部主键支持空间隔离与幂等覆盖。
        with self._lock:  # 防止同实例写入时被清理操作穿插。
            rows = list(prepared.items())  # 固定后续分批写入顺序。
            batch_size = self._client.get_max_batch_size()  # 遵循安装版 Chroma 的实际批次限制。
            for start in range(0, len(rows), batch_size):  # 大规模同步也不超出 Chroma 单批上限。
                batch = rows[start:start + batch_size]  # 当前合法大小的写入批次。
                self._collection.upsert(ids=[key for key, value in batch], documents=[value[0] for key, value in batch], metadatas=[value[1] for key, value in batch], embeddings=[value[2] for key, value in batch])  # 总是提供显式向量，绝不调用默认嵌入函数。
        return len(prepared)  # 返回实际唯一公共分块数量。

    def list_chunks(self, space):  # 提供空间内完整向量分块清单用于增量对账。
        with self._lock:  # 清单读取与实例内写入串行。
            result = self._collection.get(where={"space": space}, include=["metadatas", "documents"])  # 所有集合查询均显式过滤空间。
            return sorted([self._decode(metadata, document) for metadata, document in zip(result["metadatas"], result["documents"])], key=lambda item: item["chunk_id"])  # 返回稳定顺序的公共字段。

    def chunk_hashes(self, space):  # 暴露后续增量同步可复用的公共分块哈希映射。
        return {item["chunk_id"]: item["hash"] for item in self.list_chunks(space)}  # 文档哈希来自完整公共字典。

    def delete_ids(self, space, chunk_ids):  # 删除指定空间中的过期分块而不影响其他空间同名标识。
        identifiers = sorted(set(chunk_ids))  # 同次重复标识只删除一次。
        if identifiers:  # Chroma 不接受空主键批次。
            with self._lock:  # 删除与同实例写入串行执行。
                self._collection.delete(ids=[self._id(space, identifier) for identifier in identifiers], where={"space": space})  # 内部标识和过滤器双重限定空间。
        return len(identifiers)  # 返回请求清理的唯一分块数。

    def delete_by_doc(self, space, doc_id):  # 清除文档向量和包含空文档的同步清单。
        with self._lock:  # 保持同实例文档清理连续执行。
            where = {"$and": [{"space": space}, {"doc_id": doc_id}]}  # 文档删除严格限定所属空间。
            result = self._collection.get(where=where, include=[])  # 读取实际存在的待删除标识。
            if result["ids"]:  # 没有向量的文档也继续删除清单。
                self._collection.delete(ids=result["ids"], where=where)  # 清除文档全部旧分块。
            self._delete_manifest(space, doc_id)  # 空文档也从独立清单中删除。
            return len(result["ids"])  # 返回实际删除的向量数量。

    def _delete_manifest(self, space, doc_id=None):  # 在短事务中删除指定集合的文档清单。
        connection = sqlite3.connect(str(self._manifest), timeout=30)  # 写入等待其他短事务释放锁。
        try:  # 删除异常仍释放连接。
            with connection:  # 一次提交清单删除。
                if doc_id is None:  # 空间删除清理所有文档及空文档。
                    connection.execute("DELETE FROM documents WHERE collection_name = ? AND space = ?", (self.collection_name, space))  # 不影响其他集合和空间。
                else:  # 只删除明确指定的单个文档。
                    connection.execute("DELETE FROM documents WHERE collection_name = ? AND space = ? AND doc_id = ?", (self.collection_name, space, doc_id))  # 参数化文档过滤。
        finally:  # 释放文件句柄。
            connection.close()  # 保持清单短连接约定。

    def delete_by_space(self, space):  # 提供整空间清理辅助接口。
        with self._lock:  # 同实例删除与写入串行。
            result = self._collection.get(where={"space": space}, include=[])  # 仅统计指定空间向量。
            if result["ids"]:  # 空空间无需调用删除集合记录。
                self._collection.delete(where={"space": space})  # 其他空间完整保留。
            self._delete_manifest(space)  # 同步清除该空间所有文档清单。
            return len(result["ids"])  # 返回真实向量清理数量。

    def all_docs(self, space, model_id=None):  # 提供增量文档哈希映射并可按模型身份限定。
        connection = sqlite3.connect(str(self._manifest), timeout=30)  # 读取清单使用独立短连接。
        try:  # 无论 SQL 是否成功都关闭连接。
            if model_id is None:  # 调试调用可读取所有已同步文档。
                rows = connection.execute("SELECT doc_id, hash FROM documents WHERE collection_name = ? AND space = ? ORDER BY doc_id", (self.collection_name, space)).fetchall()  # 文档清单严格按空间隔离。
            else:  # 模型切换后旧模型文档需要重新生成向量。
                rows = connection.execute("SELECT doc_id, hash FROM documents WHERE collection_name = ? AND space = ? AND model_id = ? ORDER BY doc_id", (self.collection_name, space, model_id)).fetchall()  # 哈希相同也不能跨模型误判未变化。
            return dict(rows)  # 包含没有任何分块的空文档。
        finally:  # 清单查询结束立即释放资源。
            connection.close()  # 不持久占用额外 SQLite 连接。

    def record_docs(self, space, documents, model_id):  # 向量写入清理成功后提交完整空间同步清单。
        connection = sqlite3.connect(str(self._manifest), timeout=30)  # 每次清单替换使用独立短连接。
        try:  # 连接始终得到释放。
            with connection:  # 删除与新清单写入原子提交。
                connection.execute("DELETE FROM documents WHERE collection_name = ? AND space = ?", (self.collection_name, space))  # 先清理同空间过期文档清单。
                connection.executemany("INSERT INTO documents VALUES (?, ?, ?, ?, ?)", [(self.collection_name, space, doc_id, doc_hash, model_id) for doc_id, doc_hash in documents.items()])  # 显式保存空文档和实际嵌入模型身份。
        finally:  # 释放当前清单事务连接。
            connection.close()  # 可安全重复打开存储目录。

    def query(self, vector, space, top_k=5, max_distance=0.8):  # 使用显式查询向量执行空间隔离余弦搜索。
        if top_k <= 0:  # 零结果请求无需向量校验或集合查询。
            return []  # 与全文分支保持相同边界行为。
        if not isinstance(space, str) or not space:  # 不允许不带空间过滤的全局查询。
            raise ValueError("query 必须提供非空 space")  # 阻止意外跨空间搜索。
        if not math.isfinite(max_distance) or max_distance < 0:  # 距离阈值必须是有效非负数。
            raise ValueError("max_distance 必须是有限非负数")  # 错误参数不能静默绕过阈值。
        normalized = normalize_vectors([vector])[0]  # 查询向量也拒绝坏零向量。
        with self._lock:  # 同实例清理和查询串行执行。
            available = self._collection.get(where={"space": space}, limit=top_k, include=[])["ids"]  # 最多读取所需候选数量以避免每次查询扫描并返回整空间主键。
            if not available:  # 没有当前空间候选时无需调用 ANN。
                return []  # 返回明确空结果。
            result = self._collection.query(query_embeddings=[normalized], where={"space": space}, n_results=min(top_k, len(available)), include=["documents", "metadatas", "distances"])  # 直接提供向量且每次 ANN 查询都过滤空间。
        items = []  # 收集通过距离阈值的公共分块。
        for metadata, document, distance in zip(result["metadatas"][0], result["documents"][0], result["distances"][0]):  # Chroma 返回相互对齐的单查询批次。
            if distance > max_distance:  # 排除语义相距过远的候选。
                continue  # 不把无关向量填入结果。
            item = self._decode(metadata, document)  # 恢复全部原始公共字段。
            item["distance"] = float(distance)  # 距离保留用于验收阈值语义。
            item["score"] = 1.0 - float(distance)  # 向量分支分数为余弦相似度。
            items.append(item)  # 收集合法空间内候选。
        return sorted(items, key=lambda item: (item["distance"], item["chunk_id"]))[:top_k]  # 同距离时使用公共标识稳定排序。
