from contextlib import contextmanager  # 确保每次操作都关闭 SQLite 短连接。
import json  # 编码标题路径及扩展元数据。
from pathlib import Path  # 接收索引数据库路径。
import re  # 把自然语言问题切分为可检索短语。
import sqlite3  # 仅使用标准库实现持久化全文检索。
from threading import RLock  # 同一实例的方法通过可重入锁同步。


class FTSIndex:  # 封装分块、全文表和独立文档清单。
    def __init__(self, path: Path):  # 初始化持久化索引及必要表。
        self.path = Path(path)  # 保留调用方指定的数据库位置。
        self.path.parent.mkdir(parents=True, exist_ok=True)  # 为索引创建父目录。
        self._lock = RLock()  # 同步实例内的并发连接和事务。
        with self._connection() as connection:  # 建表也使用短连接事务。
            connection.executescript(  # 固定结构不包含任何用户输入。
                "CREATE TABLE IF NOT EXISTS documents (space TEXT NOT NULL, doc_id TEXT NOT NULL, hash TEXT NOT NULL, PRIMARY KEY(space, doc_id));"  # 独立清单可记录无分块的空文档。
                "CREATE TABLE IF NOT EXISTS chunks (chunk_id TEXT PRIMARY KEY, doc_id TEXT NOT NULL, space TEXT NOT NULL, text TEXT NOT NULL, heading_path TEXT NOT NULL, line_start INTEGER NOT NULL, line_end INTEGER NOT NULL, hash TEXT NOT NULL, metadata TEXT NOT NULL);"  # 保存全部公共字段。
                "CREATE INDEX IF NOT EXISTS chunks_space_doc ON chunks(space, doc_id);"  # 加速空间读取和文档删除。
                "CREATE VIRTUAL TABLE IF NOT EXISTS fts USING fts5(chunk_id UNINDEXED, text, tokenize='trigram');"  # 使用支持连续中文字符的三元组索引。
            )  # 建表操作在连接关闭时提交。

    @contextmanager  # 统一管理加锁、提交、回滚及关闭。
    def _connection(self):  # 每个公共操作只持有一个短连接。
        with self._lock:  # 保证同一实例的事务串行执行。
            connection = sqlite3.connect(str(self.path), timeout=10)  # 等待其他实例写锁最多十秒。
            connection.row_factory = sqlite3.Row  # 通过字段名读取结果。
            try:  # 无论是否异常都确保关闭连接。
                with connection:  # 成功提交且异常自动回滚。
                    yield connection  # 将连接交给当前操作。
            finally:  # 事务结束后释放文件资源。
                connection.close()  # 禁止留下长期持有的数据库连接。

    @staticmethod  # 转换过程无需索引实例状态。
    def _values(chunk: dict) -> tuple:  # 将公共分块结构转换为参数化写入值。
        metadata = dict(chunk.get("metadata", {}))  # 保留调用方扩展字段。
        doc_hash = str(chunk.get("hash", metadata.get("hash", "")))  # 支持元数据中的文档哈希。
        metadata["hash"] = doc_hash  # 统一元数据与公共哈希字段。
        return (str(chunk["chunk_id"]), str(chunk["doc_id"]), str(chunk["space"]), chunk["text"], json.dumps(chunk.get("heading_path", []), ensure_ascii=False), int(chunk.get("line_start", 1)), int(chunk.get("line_end", 1)), doc_hash, json.dumps(metadata, ensure_ascii=False, default=str))  # 只返回参数而不拼接 SQL。

    @staticmethod  # 行解码无需修改实例状态。
    def _item(row) -> dict:  # 为查询和清单提供相同的公共字段。
        item = dict(row)  # 将数据库行转换为普通字典。
        item["heading_path"] = json.loads(item["heading_path"])  # 恢复完整标题路径。
        item["metadata"] = json.loads(item["metadata"])  # 恢复扩展元数据。
        item.setdefault("score", 0.0)  # 非检索读取也提供统一公共键。
        return item  # 交付可序列化的索引分块。

    def _upsert(self, connection, chunks: list[dict]) -> int:  # 在调用方事务中同步常规表和全文表。
        for chunk in chunks:  # 每个稳定分块标识只保留一条记录。
            values = self._values(chunk)  # 预先规范化公共字段。
            connection.execute("INSERT INTO chunks VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(chunk_id) DO UPDATE SET doc_id=excluded.doc_id, space=excluded.space, text=excluded.text, heading_path=excluded.heading_path, line_start=excluded.line_start, line_end=excluded.line_end, hash=excluded.hash, metadata=excluded.metadata", values)  # 参数化插入或覆盖同标识记录。
            connection.execute("DELETE FROM fts WHERE chunk_id = ?", (values[0],))  # 清除同标识的旧全文记录。
            connection.execute("INSERT INTO fts(chunk_id, text) VALUES (?, ?)", (values[0], values[3]))  # 始终只保留一条全文索引记录。
            connection.execute("INSERT INTO documents(space, doc_id, hash) VALUES (?, ?, ?) ON CONFLICT(space, doc_id) DO UPDATE SET hash=excluded.hash", (values[2], values[1], values[7]))  # 同步非空文档清单。
        return len(chunks)  # 返回本次处理的输入分块数。

    def upsert(self, chunks: list[dict]) -> int:  # 幂等写入分块及文档哈希。
        with self._connection() as connection:  # 所有分块在一个事务内提交。
            return self._upsert(connection, chunks)  # 复用同一事务中的写入实现。

    def record_doc(self, space: str, doc_id: str, hash: str) -> None:  # 允许增量流程显式记录空文档。
        with self._connection() as connection:  # 文档清单写入使用独立短事务。
            connection.execute("INSERT INTO documents(space, doc_id, hash) VALUES (?, ?, ?) ON CONFLICT(space, doc_id) DO UPDATE SET hash=excluded.hash", (space, doc_id, hash))  # 哈希变化时覆盖同一文档。

    def delete_by_doc(self, space: str, doc_id: str) -> int:  # 同时移除文档、分块和全文记录。
        with self._connection() as connection:  # 整个文档删除具有事务原子性。
            connection.execute("DELETE FROM fts WHERE chunk_id IN (SELECT chunk_id FROM chunks WHERE space = ? AND doc_id = ?)", (space, doc_id))  # 只删除指定空间文档的全文内容。
            count = connection.execute("DELETE FROM chunks WHERE space = ? AND doc_id = ?", (space, doc_id)).rowcount  # 获取实际删除的分块数量。
            connection.execute("DELETE FROM documents WHERE space = ? AND doc_id = ?", (space, doc_id))  # 空文档也能从清单中移除。
            return count  # 返回分块删除数量。

    def replace_space(self, space: str, chunks: list[dict], documents: dict[str, str] | None = None) -> int:  # 原子替换整个空间并可提供完整文档清单。
        if any(chunk["space"] != space for chunk in chunks):  # 防止将其他空间的块写入替换事务。
            raise ValueError("分块 space 与替换空间不一致")  # 在清理旧数据前报告错误。
        with self._connection() as connection:  # 删除和重建共用一个事务。
            connection.execute("DELETE FROM fts WHERE chunk_id IN (SELECT chunk_id FROM chunks WHERE space = ?)", (space,))  # 移除当前空间旧全文记录。
            connection.execute("DELETE FROM chunks WHERE space = ?", (space,))  # 清除旧分块以删除已移除的源文档。
            connection.execute("DELETE FROM documents WHERE space = ?", (space,))  # 替换旧清单并保留其他空间。
            count = self._upsert(connection, chunks)  # 建立新分块和非空文档清单。
            if documents is not None:  # 完整清单可额外包含空文档。
                connection.executemany("INSERT INTO documents(space, doc_id, hash) VALUES (?, ?, ?) ON CONFLICT(space, doc_id) DO UPDATE SET hash=excluded.hash", [(space, doc_id, doc_hash) for doc_id, doc_hash in documents.items()])  # 参数化记录所有文档哈希。
            return count  # 返回替换后的输入分块数。

    def all_docs(self, space: str) -> dict[str, str]:  # 为增量同步提供文档到哈希映射。
        with self._connection() as connection:  # 单次清单读取使用短连接。
            return {row["doc_id"]: row["hash"] for row in connection.execute("SELECT doc_id, hash FROM documents WHERE space = ? ORDER BY doc_id", (space,))}  # 稳定顺序便于比较和复现。

    def chunks(self, space: str) -> list[dict]:  # 读取某空间的所有公共分块字段。
        with self._connection() as connection:  # 读取完成立即关闭数据库。
            return [self._item(row) for row in connection.execute("SELECT * FROM chunks WHERE space = ? ORDER BY doc_id, line_start, chunk_id", (space,))]  # 稳定排列便于验证重建一致性。

    def list_chunks(self, space: str) -> list[dict]:  # 提供契约允许的增量分块清单别名。
        return self.chunks(space)  # 复用加锁及短连接实现。

    @staticmethod  # 短语切分不依赖索引状态。
    def _phrases(query: str) -> tuple[str, list[str]]:  # 完整短语失败时可退化为滑窗片段。
        whole = query.strip()  # 先保留整句精确检索机会。
        if len(whole) < 3 or re.search(r"\s", whole):  # 太短或含空白的整句不适合短语匹配。
            whole = ""  # 交给片段检索处理。
        segments = []  # 保存按中英文边界切出的候选片段。
        for part in re.findall(r"[\u3400-\u4dbf\u4e00-\u9fff]+|[A-Za-z0-9_]+", query):  # 只在中文连续串与英文数字词边界切分。
            if re.fullmatch(r"[\u3400-\u4dbf\u4e00-\u9fff]+", part):  # 中文没有空格，需要自行生成可匹配窗口。
                if len(part) <= 4:  # 短中文串整体保留。
                    segments.append(part)  # 直接作为候选短语。
                else:  # 长中文串切成重叠四字窗口。
                    for index in range(0, len(part) - 3, 2):  # 步长二保留足够上下文同时控制数量。
                        segments.append(part[index:index + 4])  # 四字窗口能被 trigram 索引命中。
                    segments.append(part[-4:])  # 补上末尾窗口避免丢掉句尾信息。
            elif len(part) >= 2:  # 英文数字词至少两个字符才有检索意义。
                segments.append(part)  # 保留完整词。
        seen, ordered = set(), []  # 去重且保持原顺序便于稳定复现。
        for segment in segments:  # 只保留有检索价值的唯一片段。
            if segment and segment not in seen:  # 重复窗口不重复查询。
                seen.add(segment)  # 记录已使用片段。
                ordered.append(segment)  # 保留首次出现顺序。
        return whole, ordered[:12]  # 限制片段数避免生成过长的 FTS 表达式。

    def query_keyword(self, query: str, space: str, top_k: int = 5) -> list[dict]:  # 在指定空间执行安全精确字符串检索。
        query = query.strip()  # 去掉没有检索意义的首尾空白。
        if not query or top_k <= 0:  # 空查询或零条结果无需打开连接。
            return []  # 明确返回空结果。
        whole, segments = self._phrases(query)  # 生成整句与可退化的检索片段。
        with self._connection() as connection:  # 检索期间持有实例同步锁。
            rows, seen = [], set()  # 逐层补充结果并保持首次命中顺序。

            def collect(items) -> None:  # 同一分块只保留优先级最高的一次命中。
                for row in items:  # 每行都包含统一公共字段。
                    chunk_id = row["chunk_id"]  # 稳定主键用于去重。
                    if chunk_id in seen:  # 已由更高优先级检索命中。
                        continue  # 不重复输出。
                    seen.add(chunk_id)  # 记录已收集分块。
                    rows.append(row)  # 保留原始数据库行。

            def match(expression: str, limit: int):  # 统一参数化 FTS5 短语查询。
                return connection.execute("SELECT chunks.*, -bm25(fts) AS score FROM fts JOIN chunks ON chunks.chunk_id = fts.chunk_id WHERE fts MATCH ? AND chunks.space = ? ORDER BY bm25(fts), chunks.chunk_id LIMIT ?", (expression, space, limit)).fetchall()  # 参数化搜索且结果严格按空间隔离。

            def like(term: str, limit: int):  # 两字符片段使用同空间 LIKE 回退。
                escaped = term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")  # 把 LIKE 通配符转为普通字符。
                return connection.execute("SELECT chunks.*, 0.0 AS score FROM chunks WHERE space = ? AND text LIKE ? ESCAPE '\\' ORDER BY chunk_id LIMIT ?", (space, "%" + escaped + "%", limit)).fetchall()  # 短词明确回退到同空间模糊匹配。

            if whole:  # 第一层优先整句精确命中，精度最高。
                collect(match('"' + whole.replace('"', '""') + '"', top_k))  # 将整段查询引用为字面短语以屏蔽 FTS 语法。
            if not rows:  # 整句未命中时才放宽到四字窗口。
                long_segments = [segment for segment in segments if len(segment) >= 3][:8]  # 三元组索引只接受三字符及以上短语。
                if long_segments:  # 没有可匹配长片段时不构造空表达式。
                    expression = " OR ".join('"' + segment.replace('"', '""') + '"' for segment in long_segments)  # 片段之间按任意命中放宽召回。
                    collect(match(expression, top_k * 2))  # 多取一些候选再按 bm25 排序截断。
            if not rows:  # 长片段仍未命中时使用短词模糊匹配。
                for term in [segment for segment in segments if len(segment) < 3][:6]:  # 只接受有意义的短词。
                    collect(like(term, top_k))  # 逐词补充结果。
            if not rows:  # 所有片段都未命中时保留整句模糊匹配。
                collect(like(query, top_k))  # 兼容含标点或极少字符的问题。
            return [self._item(row) for row in rows[:top_k]]  # 保证所有结果都包含统一公共字段。
