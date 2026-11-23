import importlib.util  # 检查真实 Chroma 是否安装并明确报告可选依赖跳过。
import math  # 独立验证向量单位长度。
from pathlib import Path  # 构造临时缓存和持久化目录。
from tempfile import TemporaryDirectory  # 测试不触碰真实知识仓库或下载模型。
from types import SimpleNamespace  # 显式注入仅包含公共字段的配置。
import unittest  # 全部测试使用标准库 unittest。
from unittest.mock import patch  # 验证缺依赖时关键词路径与真实模型加载选项。
from aice.embedder import DEFAULT_MODEL, FALLBACK_MODEL, Embedder  # 模块导入本身不得加载 FastEmbed。
from aice.fts_index import FTSIndex  # 使用真实全文索引验证同步协议。
from aice.retrieve import Retriever  # 验证统一路由与增量对账。
from aice.rrf import fuse  # 独立手算排名融合结果。
from aice.vector_store import VectorStore  # 模块导入本身不得加载 Chroma。


class SyntheticBackend:  # 明确合成后端仅用于数值与缓存测试，不能代表语义能力。
    model_id = "unittest-synthetic-v1"  # 跨实例稳定缓存身份由测试显式指定。

    def __init__(self):  # 每个测试独立记录后端调用。
        self.calls = []  # 记录批次以核验去重和缓存命中。

    def __call__(self, texts):  # 接收文本批次并返回明确合成的非零向量。
        self.calls.append(list(texts))  # 原样记录批量输入。
        return [[3.0, 4.0] if text != "另一条" else [4.0, 3.0] for text in texts]  # 固定数值只测试归一化和路由。


def make_chunk(identifier="甲", space="personal", doc_id="文档.md", text="测试正文", doc_hash="哈希一"):  # 构造与 FTS 一致的完整公共字典。
    return {"chunk_id": identifier, "space": space, "doc_id": doc_id, "text": text, "heading_path": ["父标题", "子标题"], "line_start": 3, "line_end": 5, "hash": doc_hash, "metadata": {"hash": doc_hash, "tags": ["中文", "测试"], "nested": {"enabled": True}}, "extra": [1, {"保留": "扩展"}]}  # 覆盖多层 JSON 元数据与额外公共字段。


class EmbedderTests(unittest.TestCase):  # 只用显式合成后端验证缓存数值协议。
    def setUp(self):  # 每个测试创建独立 SQLite 缓存。
        self.temporary = TemporaryDirectory()  # 不复用真实模型缓存。
        self.addCleanup(self.temporary.cleanup)  # 无论成功失败均清理临时文件。
        self.path = Path(self.temporary.name) / "cache.db"  # 缓存明确表示单个 SQLite 文件。

    def test_batch_normalization_dedup_and_persistent_cache(self):  # 同批重复和跨实例重复只能算一次。
        backend = SyntheticBackend()  # 测试中显式选择合成数值后端。
        embedder = Embedder(self.path, backend)  # 不导入或下载任何真实模型。
        vectors = embedder.embed_batch(["中文一", "另一条", "中文一"])  # 重复文本用于核验去重。
        self.assertEqual(backend.calls, [["中文一", "另一条"]])  # 真正批量调用仅含唯一文本。
        self.assertEqual(vectors, [[0.6, 0.8], [0.8, 0.6], [0.6, 0.8]])  # 精确验证每个坐标与输入顺序。
        self.assertTrue(all(math.isclose(math.hypot(*vector), 1.0) for vector in vectors))  # 独立核验单位范数。
        vectors[0][0] = 9  # 修改一个返回值不能污染另一个重复项。
        self.assertEqual(vectors[2], [0.6, 0.8])  # 返回向量拥有独立列表。
        second_backend = SyntheticBackend()  # 新实例代表缓存跨进程复用的协议。
        self.assertEqual(Embedder(self.path, second_backend).embed_batch(["中文一", "另一条"]), [[0.6, 0.8], [0.8, 0.6]])  # 重开缓存保持数值。
        self.assertEqual(second_backend.calls, [])  # 持久缓存命中不能调用后端。
        embedder.embed_batch(["新文本", "中文一"])  # 新旧文本混合只提交缺失项。
        self.assertEqual(backend.calls[-1], ["新文本"])  # 缓存命中项不出现在后端输入。

    def test_bad_inputs_and_outputs_are_not_cached(self):  # 空文本和损坏模型输出必须明确失败。
        backend = SyntheticBackend()  # 合成后端只检查输入前置校验。
        embedder = Embedder(self.path, backend)  # 创建独立测试实例。
        for texts in ([""], ["  "], [1], "整串文本"):  # 覆盖空白、类型错误和错误批次形态。
            with self.subTest(texts=texts), self.assertRaises(ValueError):  # 每种坏输入均明确报告。
                embedder.embed_batch(texts)  # 不允许非法文本传入后端。
        self.assertEqual(backend.calls, [])  # 前置校验不能产生真实计算。
        self.assertEqual(embedder.embed_batch([]), [])  # 空批次合法且不会加载模型。
        for number, vectors in enumerate((None, 1, [[0, 0]], [[float("nan"), 1]], [[float("inf"), 1]], [[]], [[True, 1]], [["3", 4]], [], [[1, 2], [1, 2]])):  # 覆盖非批次、零向量、非有限、非法类型和数量不匹配。
            with self.subTest(vectors=vectors):  # 明确区分每个无效模型输出。
                bad = lambda texts, output=vectors: output  # 返回显式损坏的合成输出。
                bad.model_id = "bad-" + str(number)  # 各类失败使用隔离模型身份。
                with self.assertRaises(ValueError):  # 所有坏结果均不能被缓存。
                    Embedder(self.path, bad).embed_batch(["坏输出"])  # 验证批量完整性。

    def test_dimension_stays_stable_and_models_are_isolated(self):  # 历史维度持久且不同模型不共用结果。
        backend = SyntheticBackend()  # 初次明确返回二维合成向量。
        Embedder(self.path, backend).embed_batch(["已有"])  # 固定该模型的历史维度。
        changed = lambda texts: [[1, 2, 3] for text in texts]  # 模拟同一模型异常输出三维。
        changed.model_id = backend.model_id  # 强制与已记录维度相同的模型身份。
        with self.assertRaises(ValueError):  # 跨实例维度漂移必须失败。
            Embedder(self.path, changed).embed_batch(["新增"])  # 不让坏维度进入缓存。
        changed.model_id = "another-synthetic-model"  # 不同模型拥有独立合法维度。
        self.assertEqual(len(Embedder(self.path, changed).embed_batch(["已有"])[0]), 3)  # 同一文本不能复用另一模型缓存。
        mixed = lambda texts: [[1, 2], [1, 2, 3]]  # 同一批次内部维度也必须一致。
        with self.assertRaises(ValueError):  # 验证批内维度错误。
            Embedder(self.path, mixed).embed_batch(["一", "二"])  # 失败批次整体不提交。

    def test_real_backend_is_lazy_and_uses_existing_local_directory(self):  # 用假模块核验真实加载参数而不执行模型或联网。
        calls = []  # 记录支持列表、模型初始化及嵌入操作。
        local = Path(self.temporary.name) / "existing-model"  # 模拟调用方已有本地模型目录。
        local.mkdir()  # 本地路径必须确实存在。
        class FakeTextEmbedding:  # 仅核验真实后端适配器协议的假依赖。
            @staticmethod  # FastEmbed 公共支持列表是静态入口。
            def list_supported_models():  # 返回受测默认多语模型名称。
                return [{"model": DEFAULT_MODEL}]  # 不需要任何网络或模型数据。
            def __init__(self, **options):  # 保存实际加载参数。
                calls.append(options)  # 验证显式本地加载和禁止联网选项。
            def embed(self, texts):  # 返回可归一化的测试数值。
                calls.append(list(texts))  # 验证真正加载发生在缓存缺失时。
                return [[3, 4] for text in texts]  # 不声称该数值具有语义。
        with patch.dict("sys.modules", {"fastembed": SimpleNamespace(TextEmbedding=FakeTextEmbedding)}), patch.dict("os.environ", {"AICE_EMBED_MODEL": DEFAULT_MODEL, "AICE_EMBED_MODEL_PATH": str(local)}):  # 全程替换依赖避免真实模型请求。
            embedder = Embedder(self.path)  # 构造阶段不加载任何模型。
            self.assertEqual(calls, [])  # 惰性构造成立。
            self.assertIn(DEFAULT_MODEL, embedder.model_id)  # 解析身份只查询支持列表。
            self.assertEqual(calls, [])  # 身份解析也不能实例化模型。
            self.assertEqual(embedder.embed_batch(["本地测试"]), [[0.6, 0.8]])  # 缓存缺失时调用适配器。
            self.assertEqual(calls[0], {"model_name": DEFAULT_MODEL, "specific_model_path": str(local.resolve()), "local_files_only": True})  # 本地路径绝不静默下载替代。

    def test_supported_real_fallback_and_explicit_model_error(self):  # 仅支持另一真实多语模型时回退且明确记录对称前缀。
        calls = []  # 模型适配协议测试不发起网络请求。
        class FakeTextEmbedding:  # 支持列表仅包含真实备用模型的假依赖。
            @staticmethod  # 与 FastEmbed 公共静态列表一致。
            def list_supported_models():  # 模拟当前安装版本不支持建议默认值。
                return [{"model": FALLBACK_MODEL}]  # 备用值仍是明确真实模型名称。
            def __init__(self, **options):  # 记录真实适配器选择的模型。
                calls.append(options)  # 不加载任何权重。
            def embed(self, texts):  # 记录送入模型的前缀文本。
                calls.append(list(texts))  # 显式检查 E5 对称嵌入策略。
                return [[3, 4] for text in texts]  # 固定向量仅用于适配器协议验证。
        with patch.dict("sys.modules", {"fastembed": SimpleNamespace(TextEmbedding=FakeTextEmbedding)}), patch.dict("os.environ", {}, clear=True):  # 环境中没有显式模型覆盖才允许自动选择备用真实模型。
            embedder = Embedder(self.path)  # 缓存身份尚未解析。
            self.assertIn(FALLBACK_MODEL, embedder.model_id)  # 最终模型名称可被调用方验收。
            self.assertIn("symmetric-query-v1", embedder.model_id)  # 前缀策略改变不能复用旧缓存。
            embedder.embed_batch(["中文测试"])  # 只验证适配器参数与输入格式。
            self.assertEqual(calls[0], {"model_name": FALLBACK_MODEL})  # 确认选择受支持备用值。
            self.assertEqual(calls[1], ["query: 中文测试"])  # 查询与文档统一采用 E5 对称查询前缀。
        with patch.dict("sys.modules", {"fastembed": SimpleNamespace(TextEmbedding=FakeTextEmbedding)}), patch.dict("os.environ", {"AICE_EMBED_MODEL": "unsupported-model"}, clear=True):  # 显式错误模型不得悄悄替代。
            with self.assertRaises(RuntimeError):  # 配置错误应由服务层报告能力不可用。
                Embedder(self.path).embed_batch(["中文测试"])  # 禁止伪造或默认合成回退。


class RRFTests(unittest.TestCase):  # 用手算倒数验证融合与稳定排序。
    def test_hand_calculated_scores_ignore_original_scores(self):  # 路由原始分数大小不能影响融合。
        first = [{"chunk_id": "b", "score": -999}, {"chunk_id": "a", "score": 999}]  # 第一条路由提供反向极端原始分数。
        second = [{"chunk_id": "a", "score": -1}, {"chunk_id": "c", "score": 9999}]  # 第二条路由把共同候选排第一。
        result = fuse([first, second], k=60)  # 使用任务要求的融合常数。
        self.assertEqual([item["chunk_id"] for item in result], ["a", "b", "c"])  # 两路共同出现的候选获得最高分。
        self.assertAlmostEqual(result[0]["score"], 1 / 62 + 1 / 61)  # 手算共同候选的两次贡献。
        self.assertAlmostEqual(result[1]["score"], 1 / 61)  # 独有第一名只贡献一路。
        self.assertAlmostEqual(result[2]["score"], 1 / 62)  # 独有第二名只贡献一路。
        self.assertEqual(first[0]["score"], -999)  # 融合不得修改原输入。

    def test_duplicates_ties_and_limits(self):  # 每路去重后排名连续且平分按标识排序。
        duplicate = [{"chunk_id": "b"}, {"chunk_id": "b"}, {"chunk_id": "a"}]  # 重复候选不能贡献两次或挤占名次。
        result = fuse([duplicate], k=60)  # 单路用于检查精确名次。
        self.assertAlmostEqual(result[1]["score"], 1 / 62)  # 第二个唯一候选是第二名。
        self.assertEqual(len(result), 2)  # 同分块被合并为单条。
        self.assertEqual([item["chunk_id"] for item in fuse([[{"chunk_id": "b"}], [{"chunk_id": "a"}]], top_k=1)], ["a"])  # 平分时稳定选择字典序更小的标识。
        self.assertEqual(fuse([], top_k=5), [])  # 无路由自然返回空列表。
        self.assertEqual(fuse([duplicate], top_k=0), [])  # 零条上限保持空结果。
        with self.assertRaises(ValueError):  # 非法常数必须明确失败。
            fuse([duplicate], k=-1)  # 避免倒数分母为零或负数。


@unittest.skipUnless(importlib.util.find_spec("chromadb"), "需安装真实 chromadb 才运行持久化存储验收")  # 不用假 Chroma 冒充真实存储验证。
class VectorAndRetrieverTests(unittest.TestCase):  # 真实 Chroma 加显式合成嵌入器覆盖存储与协议。
    def setUp(self):  # 每个测试创建隔离的真实持久化集合。
        self.temporary = TemporaryDirectory()  # 临时资源清理错误必须真实暴露以验证 Windows 文件句柄释放。
        self.addCleanup(self.temporary.cleanup)  # 存储停止清理按后进先出顺序先于目录删除执行。
        self.root = Path(self.temporary.name)  # 不操作用户真实知识目录。
        self.store = VectorStore(self.root / "chroma")  # 真正初始化已安装 Chroma。
        self.addCleanup(self.store._client._system.stop)  # 测试结束停止当前临时存储后台资源。
        self.settings = SimpleNamespace(index=self.root / "fts.db", spaces={"personal": "个人", "work": "工作"}, vector=self.root / "chroma", embedding_cache=self.root / "embedding.db")  # 注入明确路径与空间白名单。
        self.backend = SyntheticBackend()  # 合成后端只验证同步协议。
        self.embedder = Embedder(self.settings.embedding_cache, self.backend)  # 无模型下载的显式测试模式。
        self.retriever = Retriever(self.settings, self.embedder, self.store)  # 检索器复用真实全文和向量存储。

    def test_real_chroma_upsert_metadata_isolation_and_deletion(self):  # 真实集合核验幂等、完整公共字段和空间过滤。
        first = make_chunk()  # 包含标题路径及嵌套元数据。
        other = make_chunk(space="work")  # 故意使用相同公共标识检查空间隔离。
        self.assertEqual(self.store.upsert([first, first, other], [[3, 4], [3, 4], [3, 4]]), 2)  # 同批重复分块只写一次。
        self.store.upsert([first], [[3, 4]])  # 多次覆盖同标识也不增加记录。
        self.assertEqual(len(self.store.list_chunks("personal")), 1)  # 主键幂等性在真实集合成立。
        result = self.store.query([3, 4], "personal")  # 显式提供测试向量。
        self.assertEqual(len(result), 1)  # 查询不混入另一个空间相同向量。
        self.assertTrue(all(result[0][key] == value for key, value in first.items()))  # 全部原始公共字段和扩展字段均保全。
        self.assertAlmostEqual(result[0]["score"], 1, places=5)  # 相同单位方向的余弦相似度为一。
        self.assertEqual(self.store.query([-3, -4], "personal"), [])  # 默认距离阈值排除反方向向量。
        self.assertEqual(self.store.query([3, 4], "empty"), [])  # 空空间不能返回其他空间数据。
        self.store.record_docs("personal", {"文档.md": "哈希一", "空.md": "空哈希"}, self.embedder.model_id)  # 空文档也加入独立清单。
        self.assertEqual(self.store.chunk_hashes("personal"), {"甲": "哈希一"})  # 对账接口输出公共哈希。
        self.assertEqual(self.store.delete_by_doc("personal", "文档.md"), 1)  # 删除当前空间指定文档向量。
        self.assertEqual(self.store.query([3, 4], "personal"), [])  # 删除后旧向量彻底消失。
        self.assertEqual(len(self.store.query([3, 4], "work")), 1)  # 其他空间同名文档完整保留。
        self.assertEqual(self.store.delete_by_doc("personal", "空.md"), 0)  # 空文档没有伪造向量。
        self.assertEqual(self.store.all_docs("personal"), {})  # 空文档清单仍可彻底删除。
        self.assertEqual(self.store.delete_by_space("work"), 1)  # 辅助接口清理指定空间。
        self.assertEqual(self.store.list_chunks("work"), [])  # 指定空间完整清空。

    def test_real_chroma_reopen_and_invalid_vectors(self):  # 验证持久化重开和输入拒绝。
        self.store.upsert([make_chunk()], [[3, 4]])  # 初始真实写入。
        reopened = VectorStore(self.root / "chroma")  # 使用同目录持久化客户端重新读取。
        self.assertEqual(reopened.query([3, 4], "personal")[0]["chunk_id"], "甲")  # 重开后记录仍在。
        for vector in ([0, 0], [float("nan"), 1]):  # 坏零向量和非有限值必须在进入存储前拒绝。
            with self.subTest(vector=vector), self.assertRaises(ValueError):  # 独立定位无效向量。
                self.store.upsert([make_chunk("坏")], [vector])  # 真实集合不能接收坏输入。
        with self.assertRaises(ValueError):  # 数量不匹配不能悄悄忽略。
            self.store.upsert([make_chunk()], [])  # 失败前保留已有集合记录。
        self.assertEqual(len(self.store.list_chunks("personal")), 1)  # 失败批次没有写入坏分块。

    def test_incremental_sync_changed_deleted_and_empty_documents(self):  # 文档哈希和分块标识共同对账。
        index = self.retriever.index  # 使用真实 FTSIndex 作为同步真相。
        first = make_chunk(text="第一条正文")  # 第一篇初始文档。
        second = make_chunk("乙", doc_id="二.md", text="第二条正文")  # 第二篇未变化文档。
        index.replace_space("personal", [first, second], {"文档.md": "哈希一", "二.md": "哈希一", "空.md": "空一"})  # 空文档也进入清单。
        initial = self.retriever.sync("personal")  # 首次处理全部新增文档。
        self.assertEqual(initial["chunks"], 2)  # 空文档不生成向量。
        self.assertEqual(initial["updated_documents"], 3)  # 包含空文档的清单首次完整建立。
        self.assertEqual(len(self.backend.calls), 1)  # 首次同步实际只进行一次批量计算。
        self.assertCountEqual(self.backend.calls[0], ["第一条正文", "第二条正文"])  # 文档扫描顺序不影响去重批次内容。
        self.assertEqual(self.retriever.sync("personal")["chunks"], 0)  # 相同哈希再次同步完全跳过嵌入。
        self.assertEqual(len(self.backend.calls), 1)  # 未变化文档不调用合成后端。
        changed = make_chunk("新甲", text="变化后的正文", doc_hash="哈希二")  # 内容变化产生新分块标识及新文档哈希。
        index.replace_space("personal", [changed, second], {"文档.md": "哈希二", "二.md": "哈希一", "空.md": "空一"})  # 第二篇保持原样。
        update = self.retriever.sync("personal")  # 仅嵌入变化文档。
        self.assertEqual(update["chunks"], 1)  # 不为第二篇重复调用嵌入接口。
        self.assertEqual(update["deleted_chunks"], 1)  # 原文档旧分块主键已清理。
        self.assertEqual(self.backend.calls[-1], ["变化后的正文"])  # 实际后端输入只含变化正文。
        index.replace_space("personal", [], {"文档.md": "空二", "空.md": "空一"})  # 第一篇变空、第二篇删除。
        emptied = self.retriever.sync("personal")  # 对账清除全部旧向量但保留空清单。
        self.assertEqual(emptied["deleted_chunks"], 2)  # 变空与删除的旧向量均清理。
        self.assertEqual(self.store.list_chunks("personal"), [])  # 不残留任何已失效向量。
        self.assertEqual(self.store.all_docs("personal"), {"文档.md": "空二", "空.md": "空一"})  # 清单准确表达仍存在的空文档。
        self.assertEqual(len(self.backend.calls), 2)  # 删除与变空不生成无意义语义向量。

    def test_sync_repairs_missing_chunk_and_invalidates_model_manifest(self):  # 清单相同但向量缺失时也修复且模型切换必须重新处理文档。
        chunk = make_chunk(text="保持文本")  # 文档正文与哈希在本测试始终不变。
        self.retriever.index.upsert([chunk])  # 建立真实全文源记录。
        self.retriever.sync("personal")  # 首次建立向量与同步清单。
        self.store.delete_ids("personal", [chunk["chunk_id"]])  # 模拟向量缺失但文档清单仍然存在。
        repaired = self.retriever.sync("personal")  # 对账应发现丢失主键而重新写入。
        self.assertEqual(repaired["chunks"], 1)  # 不把缺失向量误认为已同步。
        self.assertEqual(len(self.backend.calls), 1)  # 修复可直接复用文本嵌入缓存。
        self.assertEqual(len(self.store.list_chunks("personal")), 1)  # 丢失分块已恢复。
        new_backend = SyntheticBackend()  # 相同二维但身份不同的显式测试模型。
        new_backend.model_id = "unittest-synthetic-v2"  # 模型更换必须使旧清单失效。
        new_embedder = Embedder(self.settings.embedding_cache, new_backend)  # 不跨模型复用文本缓存。
        replaced = Retriever(self.settings, new_embedder, self.store).sync("personal")  # 新模型对相同哈希文档仍执行处理。
        self.assertEqual(replaced["updated_documents"], 1)  # 模型身份参与增量判断。
        self.assertEqual(new_backend.calls, [["保持文本"]])  # 新模型确实重新计算而非复用旧语义。
        self.assertEqual(self.store.all_docs("personal", model_id=new_embedder.model_id), {"文档.md": "哈希一"})  # 新清单明确记录新模型身份。

    def test_retriever_routes_and_permission(self):  # 数值路由测试不得被误称为真实语义验收。
        chunk = make_chunk(text="可检索中文正文")  # 为 FTS 提供真实三元组索引文本。
        self.retriever.index.upsert([chunk])  # 全文索引独立于向量存储。
        self.retriever.sync("personal")  # 显式合成嵌入只用于路由协议验证。
        for mode in ("fts", "vector", "rrf"):  # 覆盖三种公共检索模式。
            with self.subTest(mode=mode):  # 明确路由名称。
                result = self.retriever.retrieve("中文正文", "personal", mode=mode)  # 查询仍为合成数值测试。
                self.assertEqual(result["mode"], mode)  # 不偷换实际执行模式。
                self.assertEqual(result["chunks"][0]["chunk_id"], "甲")  # 两路由均返回正确公共主键。
        with self.assertRaises(PermissionError):  # 未授权空间必须在查询模型前失败。
            self.retriever.retrieve("问题", "unknown")  # 明确拒绝跨空间探测。
        with self.assertRaises(ValueError):  # 未知模式不触发静默回退。
            self.retriever.retrieve("问题", "personal", mode="other")  # 严格公共模式契约。
        self.assertEqual(self.retriever.retrieve(" ", "personal")["chunks"], [])  # 空查询无需调用模型。


class LazyRetrieverTests(unittest.TestCase):  # 关键词路径不依赖安装向量库或模型。
    def test_fts_path_does_not_import_optional_dependencies(self):  # 第四周仅安装基础依赖时仍能使用全文 API。
        with TemporaryDirectory() as temporary:  # 建立仅有全文索引的隔离配置。
            settings = SimpleNamespace(index=Path(temporary) / "fts.db", spaces={"personal": "个人"})  # 不需要任何向量配置字段。
            FTSIndex(settings.index).upsert([make_chunk(text="中文全文检索")])  # 写入真实全文索引。
            with patch.dict("sys.modules", {"chromadb": None, "fastembed": None}):  # 模拟可选依赖尚未安装。
                retriever = Retriever(settings)  # 构造时不导入模型或存储。
                self.assertEqual(retriever.retrieve("全文检索", "personal", mode="fts")["chunks"][0]["chunk_id"], "甲")  # 关键词路径保持可用。
                with self.assertRaises(ModuleNotFoundError):  # 真正请求向量功能时必须明确报告缺依赖。
                    retriever.retrieve("问题", "personal", mode="vector")  # 不允许默认合成后端或静默全文回退。


if __name__ == "__main__":  # 允许直接标准库运行本测试文件。
    unittest.main()  # 输出真实测试结果与明确跳过状态。
