import hashlib  # 使用原始文件字节计算与完整重建一致的摘要。
from pathlib import Path  # 校验白名单目录及生成相对文档标识。
from threading import RLock  # 增量与入口层完整重建共享同一把可重入锁。
from .chunker import chunk_sections  # 只为新增或变更文档生成窗口。
from .fts_index import FTSIndex  # 复用既有全文表及元数据序列化行为。
from .parser import load_doc, split_by_heading  # 保持安全解析和源行引用一致。
from .reindex import _excluded, _markdown_files  # 内部模块契约复用完整重建的安全扫描规则。
from .retrieve import Retriever  # 默认按既有清单增量同步向量且不依赖入口模块。


INDEX_LOCK = RLock()  # 入口层重建及同步必须复用此锁并保持先取此锁再取检索器锁的顺序。


def _delete_doc(connection, space: str, doc_id: str) -> None:  # 内部模块契约要求调用方传入同一全文索引事务连接。
    connection.execute("DELETE FROM fts WHERE chunk_id IN (SELECT chunk_id FROM chunks WHERE space = ? AND doc_id = ?)", (space, doc_id))  # 先删旧全文引用避免遗留孤立记录。
    connection.execute("DELETE FROM chunks WHERE space = ? AND doc_id = ?", (space, doc_id))  # 删除缩短文档的所有旧窗口。
    connection.execute("DELETE FROM documents WHERE space = ? AND doc_id = ?", (space, doc_id))  # 空文档也必须移除旧清单。


def sync_changed(settings, space=None, vector=True, retriever=None) -> dict:  # 允许入口注入缓存检索器且全文模式不会创建模型。
    with INDEX_LOCK:  # 从读取旧清单直到可选向量同步完成持续排斥完整重建。
        spaces = [space] if space is not None else sorted(settings.spaces)  # 未指定时仅扫描配置明确授权的空间。
        vault = Path(settings.vault).resolve(strict=True)  # 不接受不存在的真相源。
        if not vault.is_dir():  # 仓库必须是目录而非普通文件。
            raise ValueError("vault 必须是目录")  # 在任何索引改动前失败。
        roots = {}  # 先验证全部目标再构造索引或切片。
        for selected in spaces:  # 单空间与全白名单具有相同校验。
            if selected not in settings.spaces:  # 禁止通过传入空间探测其他目录。
                raise PermissionError("无权访问该空间")  # 与现有检索器保持权限语义一致。
            mapped = Path(settings.spaces[selected])  # 即使注入轻量配置也验证相对映射。
            if mapped.is_absolute() or mapped.drive or ".." in mapped.parts:  # 与完整重建一致拒绝驱动器和父级穿越。
                raise ValueError("空间必须使用无父级穿越的相对目录")  # 不把危险配置交给扫描器。
            if hasattr(settings, "space_path"):  # 真实配置另有空间权限和真实路径保护。
                settings.space_path(selected)  # 不绕过既有配置的访问边界。
            root = (vault / mapped).resolve(strict=True)  # 解析符号链接后再次校验物理边界。
            if root == vault or not root.is_relative_to(vault) or not root.is_dir():  # 空间必须是仓库内部独立目录。
                raise ValueError("空间路径越界或不是目录")  # 路径错误不允许删除旧索引。
            roots[selected] = root  # 保存经过验证的实际扫描根目录。
        index = FTSIndex(settings.index)  # 所有数据库连接均由既有索引管理关闭。
        prepared = {}  # 全部文档解析成功后才修改持久状态。
        totals = {"documents": 0, "changed_documents": 0, "unchanged_documents": 0, "deleted_documents": 0, "chunks": 0}  # 分块数表示本次实际重切数量。
        for selected, root in roots.items():  # 按已验证空间顺序准备改动。
            previous = index.all_docs(selected)  # 独立文档清单包含完全空白的文件。
            current = {}  # 当前扫描文档全部参与消失文件对账。
            changed = {}  # 仅保存新文档和字节摘要改变文档的块。
            files = [] if any(_excluded(part) for part in root.relative_to(vault).parts) else _markdown_files(root)  # 与完整重建共用隐藏及临时目录白名单规则。
            for path in files:  # 稳定路径顺序与完整重建保持一致。
                raw = path.read_bytes()  # 摘要覆盖元数据、字节序标记和原始换行。
                doc_id = path.relative_to(root).as_posix()  # 公共文档标识相对所属空间。
                doc_hash = hashlib.sha256(raw).hexdigest()  # 禁止仅按正文哈希跳过元数据变化。
                current[doc_id] = doc_hash  # 无正文文件同样进入清单。
                if previous.get(doc_id) == doc_hash:  # 未变化文档完全不解析也不重新切片。
                    continue  # 保留已有公共引用和分块。
                document = load_doc(path)  # 只安全解析当前新增或变更文档。
                if path.read_bytes() != raw:  # 防止哈希对应旧字节而正文来自新字节。
                    raise RuntimeError(f"索引期间文档发生变化: {path}")  # 失败发生在数据库写入之前。
                sections = split_by_heading(document["text"], document["start_line"])  # 源行号包含前置元数据偏移。
                chunks = []  # 每篇文档单独记录完整新分块。
                for ordinal, chunk in enumerate(chunk_sections(sections)):  # 使用与完整重建相同的默认窗口参数。
                    identity = "\0".join((selected, doc_id, str(ordinal), chunk["text"]))  # 稳定主键算法严格复用完整重建契约。
                    metadata = dict(document["metadata"])  # 日期对象交由全文索引既有默认字符串编码处理。
                    metadata["hash"] = doc_hash  # 所有公共哈希均来自原始文件字节。
                    chunks.append({**chunk, "chunk_id": hashlib.sha256(identity.encode("utf-8")).hexdigest(), "doc_id": doc_id, "space": selected, "hash": doc_hash, "metadata": metadata})  # 保留完整标题及引用行号。
                changed[doc_id] = chunks  # 空文档也保留待替换记录。
            gone = previous.keys() - current.keys()  # 删除已消失及已被扫描规则排除的旧文档。
            prepared[selected] = (current, changed, gone)  # 完整准备结果不依赖后续再次读取源文件。
            totals["documents"] += len(current)  # 当前文档总数包含空文档。
            totals["changed_documents"] += len(changed)  # 新增文档同样计入变化。
            totals["unchanged_documents"] += len(current) - len(changed)  # 可直接观察跳过解析的文档数。
            totals["deleted_documents"] += len(gone)  # 删除计数按文档而非旧块数量。
            totals["chunks"] += sum(len(chunks) for chunks in changed.values())  # 只统计实际生成的新块。
        with index._connection() as connection:  # 内部模块契约依赖此上下文提供锁、提交和失败回滚。
            for selected, (current, changed, gone) in prepared.items():  # 所有删除及替换共用同一事务避免中间空索引。
                for doc_id in gone:  # 先清理已消失的旧文档。
                    _delete_doc(connection, selected, doc_id)  # 不调用会另开事务的公开删除接口。
                for doc_id, chunks in changed.items():  # 每篇变化文档替换全部旧窗口。
                    _delete_doc(connection, selected, doc_id)  # 删除与后续写入对其他连接原子可见。
                    index._upsert(connection, chunks)  # 内部模块契约复用既有表结构和元数据序列化。
                    connection.execute("INSERT INTO documents(space, doc_id, hash) VALUES (?, ?, ?) ON CONFLICT(space, doc_id) DO UPDATE SET hash=excluded.hash", (selected, doc_id, current[doc_id]))  # 同事务记录空文档且避免公开清单接口另开事务。
        if vector:  # 全文已提交后才让向量检索器按哈希对账。
            selected_retriever = retriever if retriever is not None else Retriever(settings)  # 入口可注入模型缓存实例且不产生循环依赖。
            totals["vector"] = selected_retriever.sync(space)  # 固定传递调用空间并由既有同步器只嵌入变更文档。
        return totals  # 向量失败传播且已提交全文可在下次同步时继续对账。
