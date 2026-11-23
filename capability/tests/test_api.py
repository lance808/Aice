# API 契约测试只生成临时合成文档，不读取 memory-vault 或任何真实用户内容。
from __future__ import annotations  # 延后解析注解以便测试工具导入。
import json  # 为环境变量构造空间白名单配置。
import sys  # 支持从仓库根目录直接发现测试。
import tempfile  # 为每个测试隔离知识库和数据库。
import unittest  # 使用标准库测试框架。
from pathlib import Path  # 构造与平台无关的测试路径。
from unittest.mock import patch  # 临时覆盖运行时配置且测试后恢复。
from fastapi.testclient import TestClient  # 通过实际 FastAPI 请求栈验证接口。

CAPABILITY_ROOT = Path(__file__).resolve().parents[1]  # 根据测试位置定位能力服务根目录。
sys.path.insert(0, str(CAPABILITY_ROOT))  # 不要求调用者手工设置 PYTHONPATH。
from aice.main import app  # 使用生产服务应用，测试不替换路由实现。


class CapabilityAPITest(unittest.TestCase):  # 验证内部认证、解析参数、空间边界和真实检索链路。
    def setUp(self) -> None:  # 每条测试使用全新的临时配置。
        temporary = tempfile.TemporaryDirectory(prefix="aice-api-contract-")  # 自动清理合成内容和 SQLite 数据库。
        self.addCleanup(temporary.cleanup)  # 最后清理目录，保证客户端先关闭。
        self.temporary_root = Path(temporary.name)  # 保存本条测试的隔离目录。
        self.vault = self.temporary_root / "vault"  # 默认不创建知识库，验证 parse 无需已有目录。
        self.index = self.temporary_root / "index" / "fts.sqlite3"  # 避免触碰真实索引。
        self.token = "aice-test-internal-token-only"  # 使用固定且仅供测试的内部令牌。
        self.headers = {"X-Internal-Token": self.token}  # 合法内部请求头。
        environment = {"AICE_INTERNAL_TOKEN": self.token, "AICE_VAULT_PATH": str(self.vault), "AICE_INDEX_PATH": str(self.index), "AICE_SPACES": json.dumps({"personal": "notes", "work": "work-notes"})}  # 所有运行时配置均指向隔离环境。
        self.enterContext(patch.dict("os.environ", environment))  # 自动恢复环境，避免测试之间污染。
        self.client = self.enterContext(TestClient(app))  # 每条测试独立启动与关闭应用生命周期。
        self.parse_body = {"content": "# 合成标题\n测试中文内容。\n", "doc_id": "inline.md", "space": "personal"}  # 固定无隐私的解析输入。

    def test_health_is_anonymous(self) -> None:  # 探活无需令牌且不依赖知识库目录。
        response = self.client.get("/health")  # 不发送内部认证头。
        self.assertEqual(response.status_code, 200, response.text)  # 验证匿名探活成功。
        self.assertEqual(response.json().get("status"), "ok")  # 验证稳定状态字段。
        self.assertFalse(self.vault.exists())  # 探活不能产生或扫描知识库。

    def test_missing_token_is_rejected(self) -> None:  # 三个能力入口统一拒绝缺失令牌。
        requests = [("/parse", self.parse_body), ("/query", {"query": "中文检索", "space": "personal", "top_k": 5}), ("/reindex", {})]  # 列举全部受保护接口。
        for endpoint, body in requests:  # 使用相同认证断言覆盖每条路由。
            with self.subTest(endpoint=endpoint):  # 保留失败接口名称。
                response = self.client.post(endpoint, json=body)  # 显式不发送认证头。
                self.assertEqual(response.status_code, 401, response.text)  # 缺失令牌按契约返回未认证。

    def test_wrong_token_is_rejected(self) -> None:  # 不能仅通过请求头存在性判断认证。
        requests = [("/parse", self.parse_body), ("/query", {"query": "中文检索", "space": "personal", "top_k": 5}), ("/reindex", {})]  # 覆盖同一内部权限边界。
        for endpoint, body in requests:  # 逐接口发送错误令牌。
            with self.subTest(endpoint=endpoint):  # 清楚定位认证失效入口。
                response = self.client.post(endpoint, json=body, headers={"X-Internal-Token": "definitely-wrong-token"})  # 使用与测试环境不同的令牌。
                self.assertEqual(response.status_code, 401, response.text)  # 错误令牌必须拒绝。

    def test_parse_preserves_metadata_and_heading_path_without_vault(self) -> None:  # 解析临时文本且保留嵌套标题定位。
        content = "---\ntitle: 合成示例\ntags: [测试]\n---\n# 项目手册\n项目简介。\n## 接口契约\n这里是中文检索接口说明。\n"  # 固定含元数据与两级标题的 Markdown。
        body = {"content": content, "doc_id": "manual/example.md", "space": "personal", "size": 128, "overlap": 16}  # 使用合法且足够容纳段落的窗口。
        response = self.client.post("/parse", json=body, headers=self.headers)  # 通过真实请求模型解析内容。
        self.assertEqual(response.status_code, 200, response.text)  # 解析无需已有知识库。
        payload = response.json()  # 读取实际 API 返回对象。
        self.assertEqual(payload["metadata"]["title"], "合成示例")  # 验证安全解析的元数据透传。
        self.assertEqual(payload["metadata"]["tags"], ["测试"])  # 列表元数据应保持原始类型。
        self.assertTrue(payload["chunks"])  # 非空文档必须产生切片。
        nested = [chunk for chunk in payload["chunks"] if chunk["heading_path"] == ["项目手册", "接口契约"]]  # 查找完整嵌套标题路径。
        self.assertTrue(nested, payload["chunks"])  # 不能只保留最后一级标题。
        self.assertIn("中文检索接口说明", nested[0]["text"])  # 正文应与标题路径对应。
        self.assertEqual(nested[0]["line_start"], 7)  # 源行号应计入四行前置元数据。
        self.assertEqual(nested[0]["line_end"], 8)  # 结束行对应实际源文本。
        for chunk in payload["chunks"]:  # 检查每个分块的公共身份字段。
            self.assertEqual(chunk["doc_id"], "manual/example.md")  # 不泄露临时源文件名。
            self.assertEqual(chunk["space"], "personal")  # 保持请求指定的授权空间。
            self.assertTrue(chunk["chunk_id"])  # 分块必须有稳定标识。
            self.assertTrue(chunk["hash"])  # 分块必须有文档指纹。
        self.assertFalse(self.vault.exists())  # 解析不能要求或创建真实知识库目录。
        self.assertFalse(self.index.exists())  # 解析内容不应隐式写入检索索引。

    def test_parse_rejects_invalid_chunk_parameters(self) -> None:  # 非法窗口应在请求验证阶段返回 422。
        invalid = [{"size": 31, "overlap": 0}, {"size": 0, "overlap": 0}, {"size": 32, "overlap": -1}, {"size": 32, "overlap": 32}, {"size": 32, "overlap": 33}]  # 覆盖最小窗口、负重叠与零负步长。
        for parameters in invalid:  # 每种非法输入都单独验证。
            with self.subTest(parameters=parameters):  # 失败时显示确切边界。
                response = self.client.post("/parse", json={**self.parse_body, **parameters}, headers=self.headers)  # 保留其余字段合法。
                self.assertEqual(response.status_code, 422, response.text)  # 参数错误不能变成服务器异常。

    def test_parse_accepts_smallest_window(self) -> None:  # 验证 size 等于三十二且 overlap 小于 size 的合法边界。
        response = self.client.post("/parse", json={**self.parse_body, "size": 32, "overlap": 31}, headers=self.headers)  # 使用最小允许窗口与最大合法重叠。
        self.assertEqual(response.status_code, 200, response.text)  # 相邻边界应可成功解析。
        self.assertTrue(response.json()["chunks"])  # 仍然返回实际切片。

    def test_query_rejects_unknown_or_path_like_space(self) -> None:  # 客户端不能扩展授权空间白名单。
        for space in ("unknown-space", "../notes", "personal/private"):  # 覆盖未知标识及路径样式输入。
            with self.subTest(space=space):  # 标识具体越界空间。
                response = self.client.post("/query", json={"query": "中文检索", "space": space, "top_k": 5}, headers=self.headers)  # 认证成功后检查授权。
                self.assertEqual(response.status_code, 403, response.text)  # 统一拒绝未经配置的空间。
        self.assertFalse(self.index.exists())  # 未授权请求不能抢先创建数据库。

    def test_query_rejects_invalid_top_k(self) -> None:  # 保护检索窗口边界。
        for top_k in (0, -1, 51):  # 覆盖零、负数及超出当前上限。
            with self.subTest(top_k=top_k):  # 显示具体非法窗口。
                response = self.client.post("/query", json={"query": "中文检索", "space": "personal", "top_k": top_k}, headers=self.headers)  # 其余字段保持合法。
                self.assertEqual(response.status_code, 422, response.text)  # 输入模型应拒绝无效窗口。

    def test_reindex_and_chinese_query_are_space_isolated(self) -> None:  # 端到端执行重建与同词不同空间的检索。
        documents = {"notes/entry.md": "# 个人合成资料\n## 中文检索\n中文检索用于个人空间的独立标记甲。\n", "work-notes/entry.md": "# 工作合成资料\n## 中文检索\n中文检索用于工作空间的独立标记乙。\n"}  # 同文档名同查询词但不同内容。
        for relative_path, content in documents.items():  # 仅生成本测试需要的合成资料。
            path = self.vault / relative_path  # 路径严格位于临时知识库。
            path.parent.mkdir(parents=True, exist_ok=True)  # 创建两个显式授权空间。
            path.write_text(content, encoding="utf-8")  # 写入稳定 UTF-8 测试正文。
        response = self.client.post("/reindex", json={}, headers=self.headers)  # 省略空间时重建环境配置中的全部空间。
        self.assertEqual(response.status_code, 200, response.text)  # 验证实际索引流程成功。
        self.assertEqual(response.json()["documents"], 2)  # 应只扫描两个合成文档。
        self.assertGreaterEqual(response.json()["chunks"], 2)  # 每个非空文档至少产生一个切片。
        self.assertTrue(self.index.exists())  # 数据库必须写入临时配置指定的位置。
        for space, expected, forbidden in (("personal", "独立标记甲", "独立标记乙"), ("work", "独立标记乙", "独立标记甲")):  # 对称验证两个已授权空间。
            with self.subTest(space=space):  # 保留当前验证的逻辑空间。
                body = {"query": "中文检索", "space": space, "top_k": 5}  # 使用实际中文连续字串查询。
                result = self.client.post("/query", json=body, headers=self.headers)  # 调用生产关键词检索路由。
                self.assertEqual(result.status_code, 200, result.text)  # 合法查询应成功。
                chunks = result.json()["chunks"]  # 读取真实返回的切片列表。
                self.assertTrue(chunks, result.text)  # 中文查询必须有结果。
                self.assertLessEqual(len(chunks), 5)  # 必须遵循请求的检索上限。
                self.assertEqual({chunk["space"] for chunk in chunks}, {space})  # 禁止混入另一授权空间的内容。
                self.assertEqual({chunk["doc_id"] for chunk in chunks}, {"entry.md"})  # 文档标识相对空间且无本地路径。
                joined_text = "\n".join(chunk["text"] for chunk in chunks)  # 汇集当前空间命中内容。
                self.assertIn(expected, joined_text)  # 找到当前空间的独立正文。
                self.assertNotIn(forbidden, joined_text)  # 验证不同空间的同词查询仍隔离。
                repeated = self.client.post("/query", json=body, headers=self.headers)  # 在同一索引上重复固定查询。
                self.assertEqual(repeated.json()["chunks"], chunks)  # 相同输入应保持返回与排序可复现。


if __name__ == "__main__":  # 支持直接运行和 unittest discover 两种入口。
    unittest.main()  # 执行当前文件中的全部 API 契约测试。
