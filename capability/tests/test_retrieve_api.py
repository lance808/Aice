import os  # 控制临时能力服务配置
import sys  # 允许根目录发现测试时导入生产模块
import tempfile  # 隔离全部索引与文档
import unittest  # 使用标准库验收框架
from pathlib import Path  # 构造跨平台临时目录
from unittest.mock import patch  # 显式注入调用边界和错误，不模拟真实检索质量
from fastapi.testclient import TestClient  # 执行真实 FastAPI 认证与请求模型
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))  # 从仓库测试位置定位能力包
from aice.main import app, _retriever  # 复用生产路由并清理跨测试缓存
class RetrieveAPITest(unittest.TestCase):  # 验证新增混合检索入口的协议边界
    def setUp(self):  # 每例独立环境，禁止接触个人记忆
        self.temporary = tempfile.TemporaryDirectory()  # 临时存放合成源文档和索引
        self.addCleanup(self.temporary.cleanup)  # 最终清理所有测试产物
        root = Path(self.temporary.name)  # 当前测试专用根目录
        (root / "vault" / "notes").mkdir(parents=True)  # 创建白名单对应空间
        (root / "vault" / "notes" / "sample.md").write_text("# 中文检索\n中文检索保留完整来源。\n", encoding="utf-8")  # 生成无隐私合成文档
        self.enterContext(patch.dict(os.environ, {"AICE_INTERNAL_TOKEN": "test-internal", "AICE_VAULT_PATH": str(root / "vault"), "AICE_INDEX_PATH": str(root / "fts.db"), "AICE_VECTOR_PATH": str(root / "chroma"), "AICE_EMBED_CACHE": str(root / "embed.db"), "AICE_SPACES": '{"personal":"notes"}'}))  # 运行时配置完全隔离
        self.client = self.enterContext(TestClient(app))  # 测试真实 HTTP 请求栈
        self.headers = {"X-Internal-Token": "test-internal"}  # 仅使用本例测试密钥
        self.addCleanup(_retriever.cache_clear)  # 不让临时配置在测试后继续保留
    def test_fts_mode_returns_source_without_model(self):  # 关键词模式不加载真实模型或 Chroma
        self.assertEqual(self.client.post("/reindex", json={}, headers=self.headers).status_code, 200)  # 先按生产链建立关键词索引
        response = self.client.post("/retrieve", json={"query": "中文检索", "space": "personal", "mode": "fts"}, headers=self.headers)  # 选择无需向量依赖的明确模式
        self.assertEqual(response.status_code, 200, response.text)  # 验证模式可独立工作
        payload = response.json()  # 读取实际检索结果
        self.assertEqual(payload["mode"], "fts")  # 不允许默默改写检索方式
        self.assertTrue(payload["chunks"])  # 中文关键词应召回合成文档
        self.assertEqual(payload["chunks"][0]["doc_id"], "sample.md")  # 引用只暴露空间相对路径
        self.assertEqual(payload["chunks"][0]["heading_path"], ["中文检索"])  # 标题路径保持真实源定位
        self.assertIn("line_start", payload["chunks"][0])  # 结果必须保留源行号
    def test_auth_space_and_mode_validation(self):  # 认证、授权与字段枚举在检索之前生效
        body = {"query": "中文检索", "space": "personal", "mode": "fts"}  # 准备合法基础请求
        self.assertEqual(self.client.post("/retrieve", json=body).status_code, 401)  # 内部入口不允许匿名
        self.assertEqual(self.client.post("/retrieve", json={**body, "space": "unknown"}, headers=self.headers).status_code, 403)  # 未配置空间不能读取模型或索引
        self.assertEqual(self.client.post("/retrieve", json={**body, "mode": "fake"}, headers=self.headers).status_code, 422)  # 未声明模式不能静默回退
    def test_unavailable_model_is_explicit(self):  # 真实依赖失败不得伪装成成功空数组
        with patch("aice.main.get_retriever", side_effect=RuntimeError("private model path")):  # 只在测试中明确注入运行错误
            response = self.client.post("/retrieve", json={"query": "问题", "space": "personal", "mode": "vector"}, headers=self.headers)  # 请求真实向量分支
        self.assertEqual(response.status_code, 503)  # 返回可处理的能力不可用状态
        self.assertNotIn("private model path", response.text)  # 对外错误不泄露模型目录
if __name__ == "__main__":  # 支持独立执行单文件测试
    unittest.main()  # 运行本周新增接口契约
