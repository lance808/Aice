from contextlib import closing  # 独立检查事务可见性时确保关闭读取连接。
import hashlib  # 独立复算原始文件摘要及稳定分块标识。
from pathlib import Path  # 构造隔离的真实临时仓库。
import sqlite3  # 从第二连接核验替换事务不暴露中间删除。
from tempfile import TemporaryDirectory  # 测试不触碰真实记忆树。
from types import SimpleNamespace  # 显式提供无需环境变量的轻量配置。
import unittest  # 使用现有标准库单元测试框架。
from unittest.mock import Mock, patch  # 显式注入向量同步替身并观察真实切片调用。
import yaml  # 核验损坏前置元数据会保留旧索引。
from aice.chunker import chunk_sections  # 以真实切片器包裹调用计数。
from aice.fts_index import FTSIndex  # 全部索引读写使用真实临时全文数据库。
from aice.incremental import INDEX_LOCK, sync_changed  # 验证公共同步入口及共享锁契约。
from aice.reindex import rebuild  # 对比完整重建的引用和标识一致性。


class IncrementalTests(unittest.TestCase):  # 覆盖仅变更切片、删除、事务回滚和向量注入。
    def setUp(self):  # 每个案例使用独立临时真相源和派生索引。
        self.temporary = TemporaryDirectory()  # 测试结束时清理自身创建的全部资源。
        self.addCleanup(self.temporary.cleanup)  # 断言失败也释放数据库和文档。
        self.root = Path(self.temporary.name).resolve()  # 保存已确认的临时目录边界。
        self.vault = self.root / "vault"  # 真相源与派生数据库分别存放。
        self.personal = self.vault / "个人"  # 中文目录覆盖实际路径编码。
        self.personal.mkdir(parents=True)  # 创建第一个白名单空间。
        (self.vault / "工作").mkdir()  # 第二个白名单空间用于验证隔离。
        self.settings = SimpleNamespace(vault=self.vault, index=self.root / "fts.db", spaces={"personal": "个人", "work": "工作"})  # 不读取开发环境配置。
        self.source = self.personal / "变化.md"  # 保存可修改的测试文档路径。
        self.source.write_bytes("---\nlast_updated: 2026-11-23\n---\n# 原标题\n旧文档知识\n## 旧子标题\n旧尾块知识\n".encode("utf-8"))  # 原始多块文档包含日期元数据。
        (self.personal / "保持.md").write_bytes("# 保持标题\n不变正文知识\n".encode("utf-8"))  # 此篇不能因为邻居变化重新切片。
        (self.personal / "空.md").write_bytes(b"")  # 独立清单必须包含完全空文件。
        self.index = FTSIndex(self.settings.index)  # 每个测试使用真正的SQLite全文索引。
        self.retriever = Mock(spec=["sync"])  # 明确限制替身仅有公共同步接口。
        self.retriever.sync.return_value = {"updated_documents": 1, "chunks": 1}  # 固定统计证明向量结果未经改写。

    def test_changed_only_and_rebuild_identical_references(self):  # 修改一篇时只解析切分该篇且旧块彻底消失。
        initial = sync_changed(self.settings, "personal", vector=False)  # 首次构建包含三篇文档和三个正文块。
        self.assertEqual(initial, {"documents": 3, "changed_documents": 3, "unchanged_documents": 0, "deleted_documents": 0, "chunks": 3})  # 空文档计入变化但没有分块。
        old_ids = {item["chunk_id"] for item in self.index.chunks("personal") if item["doc_id"] == "变化.md"}  # 捕获所有待失效的旧主键。
        kept = [item for item in self.index.chunks("personal") if item["doc_id"] == "保持.md"]  # 未变化引用需逐字段保持一致。
        raw = b"\xef\xbb\xbf" + "---\r\nlast_updated: 2026-11-24\r\n---\r\n# 新标题\r\n新知识只有一块\r\n".encode("utf-8")  # 同时覆盖原始字节、日期及源行偏移。
        self.source.write_bytes(raw)  # 只改一篇真实临时文档。
        with patch("aice.incremental.chunk_sections", wraps=chunk_sections) as chunker:  # 不替换真实切片算法，仅记录调用次数。
            changed = sync_changed(self.settings, "personal", retriever=self.retriever)  # 注入替身确保不下载或构造模型。
        self.assertEqual(chunker.call_count, 1)  # 未变和空文档完全跳过切片。
        self.assertEqual(changed, {"documents": 3, "changed_documents": 1, "unchanged_documents": 2, "deleted_documents": 0, "chunks": 1, "vector": self.retriever.sync.return_value})  # 统计只报告实际本轮工作。
        self.retriever.sync.assert_called_once_with("personal")  # 不把单空间请求扩大到全部空间。
        current = self.index.chunks("personal")  # 读取持久化后公共字段。
        self.assertTrue(old_ids.isdisjoint(item["chunk_id"] for item in current))  # 缩短文档的旧窗口没有残留。
        self.assertEqual([item for item in current if item["doc_id"] == "保持.md"], kept)  # 邻居的引用与元数据完整保持。
        self.assertEqual(self.index.query_keyword("旧尾块", "personal"), [])  # 全文表也清除被缩短的旧尾块。
        updated = next(item for item in current if item["doc_id"] == "变化.md")  # 找到唯一新块独立核验摘要。
        digest = hashlib.sha256(raw).hexdigest()  # 摘要直接针对BOM和CRLF原始字节。
        self.assertEqual((updated["hash"], updated["metadata"]["hash"]), (digest, digest))  # 清单与元数据哈希一致。
        self.assertEqual(updated["metadata"]["last_updated"], "2026-11-24")  # 既有默认字符串编码支持YAML日期。
        self.assertEqual((updated["heading_path"], updated["line_start"], updated["line_end"]), (["新标题"], 4, 5))  # 引用真实源行而非正文局部行。
        identity = "\0".join(("personal", "变化.md", "0", updated["text"]))  # 按完整重建公式构造主键输入。
        self.assertEqual(updated["chunk_id"], hashlib.sha256(identity.encode("utf-8")).hexdigest())  # 哈希标识严格复现。
        rebuilt = FTSIndex(self.root / "rebuilt.db")  # 使用第二份真实索引比较完整重建。
        rebuild(self.vault, rebuilt, {"personal": "个人"})  # 运行现有完整重建实现。
        self.assertEqual(current, rebuilt.chunks("personal"))  # 两种流程的所有引用、日期和主键完全一致。
        with patch("aice.incremental.chunk_sections", wraps=chunk_sections) as chunker:  # 观察完全未变化情况下的实际工作。
            repeated = sync_changed(self.settings, "personal", vector=False)  # 重复同步不需要任何向量依赖。
        chunker.assert_not_called()  # 未变化文档零次切片。
        self.assertEqual((repeated["changed_documents"], repeated["unchanged_documents"], repeated["chunks"]), (0, 3, 0))  # 重跑没有伪造写入统计。

    def test_gone_empty_and_space_isolation(self):  # 删除和正文变空同时维护清单与全文表。
        work = self.vault / "工作" / "工作.md"  # 为另一个白名单空间创建独立文档。
        work.write_bytes("# 工作标题\n工作空间知识\n".encode("utf-8"))  # 该空间不能被个人同步清理。
        sync_changed(self.settings, vector=False)  # 初始构建全部白名单空间。
        work_before = self.index.chunks("work")  # 捕获另一个空间的完整状态。
        self.assertTrue(self.source.resolve().is_relative_to(self.root))  # 删除前确认绝对目标属于本测试临时目录。
        self.source.unlink()  # 仅移除已经核验的测试文档。
        (self.personal / "保持.md").write_bytes(b"")  # 另一篇文档变空仍需保存摘要。
        result = sync_changed(self.settings, "personal", vector=False, retriever=self.retriever)  # 全文模式即使注入检索器也不能调用它。
        self.assertEqual(result, {"documents": 2, "changed_documents": 1, "unchanged_documents": 1, "deleted_documents": 1, "chunks": 0})  # 已删除文档与变空文档分别统计。
        self.retriever.sync.assert_not_called()  # 关闭向量时完全不调用模型相关入口。
        self.assertEqual(self.index.all_docs("personal"), {"保持.md": hashlib.sha256(b"").hexdigest(), "空.md": hashlib.sha256(b"").hexdigest()})  # 空清单记录真实原始摘要。
        self.assertEqual(self.index.chunks("personal"), [])  # 消失文档和变空文档均没有旧窗口。
        self.assertEqual(self.index.query_keyword("旧文档", "personal"), [])  # 已删除全文内容不再可查询。
        self.assertEqual(self.index.chunks("work"), work_before)  # 其他空间保持原有数据。

    def test_whitelist_and_prepare_failure_preserve_old_index(self):  # 扫描规则和解析失败不能清空可用索引。
        for name in ["pending", "conflicts", ".hidden"]:  # 检查既有扫描器全部禁止目录类型。
            folder = self.personal / name  # 仅在临时空间内创建目录。
            folder.mkdir()  # 为排除内容准备实际目录。
            (folder / "秘密.md").write_bytes("不能索引的秘密知识".encode("utf-8"))  # 如扫描泄漏可通过清单发现。
        (self.personal / ".秘密.md").write_bytes(b"hidden")  # 隐藏文件同样不能进入清单。
        (self.personal / "忽略.txt").write_bytes(b"text")  # 非Markdown文件不能进入清单。
        sync_changed(self.settings, "personal", vector=False)  # 建立可查询旧索引。
        self.assertEqual(set(self.index.all_docs("personal")), {"变化.md", "保持.md", "空.md"})  # 只枚举明确允许的Markdown源。
        before = self.index.chunks("personal")  # 捕获全部旧数据供失败后比对。
        self.source.write_bytes("# 合法变更\n变更正文".encode("utf-8"))  # 第一个空间已有合法待更新文档。
        (self.vault / "工作" / "损坏.md").write_bytes(b"---\n[\n---\n")  # 第二个空间安全YAML解析必须失败。
        with self.assertRaises(yaml.YAMLError):  # 明确传播源内容错误。
            sync_changed(self.settings, vector=False)  # 在所有空间准备完毕之前不得写入。
        self.assertEqual(self.index.chunks("personal"), before)  # 已准备的第一个空间仍保持原索引。
        with self.assertRaises(PermissionError):  # 未知逻辑空间不能成为任意路径。
            sync_changed(self.settings, "outside", vector=False)  # 未授权请求必须在写入前失败。
        bad = SimpleNamespace(vault=self.vault, index=self.settings.index, spaces={"bad": "个人/../工作"})  # 模拟绕过Settings类构造的危险映射。
        with self.assertRaises(ValueError):  # 注入配置也不放宽父级穿越规则。
            sync_changed(bad, "bad", vector=False)  # 即便解析仍在仓库内也拒绝危险映射。

    def test_replace_is_one_transaction_and_rolls_back_on_failure(self):  # 第二读取连接始终看见旧内容直到整篇替换完成。
        sync_changed(self.settings, "personal", vector=False)  # 建立真实旧全文记录。
        before = self.index.chunks("personal")  # 保存旧分块及元数据。
        manifest = self.index.all_docs("personal")  # 保存独立文档清单供回滚验证。
        self.source.write_bytes("# 替换标题\n替换后的新知识".encode("utf-8"))  # 准备不同主键的新文档。
        original = FTSIndex._upsert  # 保存真实事务内写入实现。
        def observe_and_fail(index, connection, chunks):  # 在删除完成而插入前检查外部可见性并制造失败。
            with closing(sqlite3.connect(index.path)) as observer:  # 使用不同连接模拟并发读取者。
                texts = [row[0] for row in observer.execute("SELECT text FROM chunks WHERE space=? AND doc_id=?", ("personal", "变化.md"))]  # 未提交删除不应暴露给读取者。
                self.assertTrue(any("旧文档知识" in text for text in texts))  # 并发读仍然看见完整旧文档。
            original(index, connection, chunks)  # 真实插入成功后再触发异常覆盖更深失败位置。
            raise RuntimeError("测试写入失败")  # 事务必须回滚删除、全文写入及清单更新。
        with patch.object(FTSIndex, "_upsert", observe_and_fail):  # 仅故障注入既有内部接口。
            with self.assertRaisesRegex(RuntimeError, "测试写入失败"):  # 失败必须向调用方传播。
                sync_changed(self.settings, "personal", vector=False)  # 执行真实事务替换。
        self.assertEqual(self.index.chunks("personal"), before)  # 所有旧窗口恢复且没有部分新块。
        self.assertEqual(self.index.all_docs("personal"), manifest)  # 文档摘要也完整回滚。
        self.assertTrue(self.index.query_keyword("旧文档", "personal"))  # 旧全文索引仍然可用。
        self.assertEqual(self.index.query_keyword("替换后", "personal"), [])  # 新全文内容没有部分泄漏。

    def test_vector_failure_can_retry_and_shared_lock_is_reentrant(self):  # 全文提交后向量失败可通过重跑恢复且共享锁支持入口嵌套。
        self.retriever.sync.side_effect = RuntimeError("向量后端失败")  # 只模拟同步失败而不构造模型。
        with INDEX_LOCK:  # 入口层可以先持有同一把锁再调用增量函数。
            with self.assertRaisesRegex(RuntimeError, "向量后端失败"):  # 不把部分派生索引成功伪装成全部成功。
                sync_changed(self.settings, "personal", retriever=self.retriever)  # 全文已更新且失败明确传播。
        self.assertEqual(len(self.index.all_docs("personal")), 3)  # 向量失败不破坏已经成功的全文真相清单。
        self.retriever.sync.side_effect = None  # 重试时后端恢复正常。
        result = sync_changed(self.settings, "personal", retriever=self.retriever)  # 即使全文未变化仍需调用向量对账恢复。
        self.assertEqual((result["changed_documents"], result["chunks"]), (0, 0))  # 重试无需再次切片。
        self.assertEqual(self.retriever.sync.call_args.args, ("personal",))  # 恢复仍限定到原始单空间。
        self.assertEqual(result["vector"], self.retriever.sync.return_value)  # 同步统计完整返回调用方。


if __name__ == "__main__":  # 支持单独运行当前测试文件。
    unittest.main()  # 交给标准库执行真实临时索引验收。
