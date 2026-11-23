# 同一合成评测集比较 FTS、真实向量和 RRF，不以测试替身冒充真实语义效果。
import argparse  # 读取可选报告保存路径
import sys  # 允许从根仓库导入能力包
import tempfile  # 所有语料和索引放入隔离临时目录
from pathlib import Path  # 构造平台独立路径
ROOT = Path(__file__).resolve().parents[1]  # 定位仓库而不依赖工作目录
sys.path.insert(0, str(ROOT / "capability"))  # 引入本地能力服务模块
from aice.config import Settings  # 复用生产索引路径配置
from aice.fts_index import FTSIndex  # 使用真实中文关键词检索
from aice.reindex import rebuild  # 使用同一 Markdown 解析与切片
from aice.retrieve import Retriever  # 调用真实向量后端和 RRF 实现
from eval_dataset import CASES, DOCUMENTS  # 与第四周保持完全相同的相关性标签
from unittest.mock import patch  # 临时配置不会影响用户环境
import json  # 序列化隔离空间白名单
import time  # 记录实际构建与评测耗时

def evaluate():  # 以真实模型进行三组比较
    started = time.monotonic()  # 单调时钟不受系统时间调整影响
    rows = []  # 保存逐题三组召回率
    runtime = ROOT / ".venv" / "evaluation"  # 避免不同权限模式的系统临时目录共享失败
    runtime.mkdir(parents=True, exist_ok=True)  # 所有评测数据库位于已忽略的独立环境目录
    with tempfile.TemporaryDirectory(prefix="aice-retrieval-eval-", dir=runtime) as temporary:  # 自动清理合成索引
        root = Path(temporary)  # 本次评测独占目录
        for doc_id, content in DOCUMENTS.items():  # 保持与第四周相同的文档内容
            path = root / "vault" / "notes" / doc_id  # 文档编号相对空间根目录
            path.parent.mkdir(parents=True, exist_ok=True)  # 建立合成领域目录
            path.write_text(content, encoding="utf-8")  # 不读取用户记忆正文
        environment = {"AICE_VAULT_PATH": str(root / "vault"), "AICE_INDEX_PATH": str(root / "fts.db"), "AICE_VECTOR_PATH": str(root / "chroma"), "AICE_EMBED_CACHE": str(root / "embeddings.db"), "AICE_SPACES": json.dumps({"personal": "notes"})}  # 隔离所有持久化位置
        with patch.dict("os.environ", environment):  # 离开评测后恢复原始部署设置
            settings = Settings()  # 使用实际生产配置对象
            index = FTSIndex(settings.index)  # 关键词索引与向量源清单共享同一分块
            statistics = rebuild(settings.vault, index, settings.spaces)  # 构建八篇合成文档
            retriever = Retriever(settings)  # 默认只允许真实模型，不注入合成后端
            try:  # 无论模型加载成功与否都释放真实 Chroma 资源
                sync = retriever.sync()  # 批量计算全部切片向量并持久化 Chroma
                for case in CASES:  # 同一问题依次查询三种模式
                    recalls = {}  # 保存每种模式文档级召回率
                    expected = set(case["expected"])  # 相关文档标签来自已公开的合成集
                    for mode in ("fts", "vector", "rrf"):  # 三路固定前五条切片
                        chunks = retriever.retrieve(case["query"], "personal", 5, mode)["chunks"]  # 使用生产检索实现
                        actual = {chunk["doc_id"] for chunk in chunks}  # 同一文档多个切片只算一次
                        recalls[mode] = len(actual & expected) / len(expected)  # 逐题文档召回率
                    rows.append((case["query"], recalls))  # 不隐藏未命中和退化问题
            finally:  # 先关闭底层持久连接再清理临时目录
                if retriever._store is not None:  # 嵌入加载失败前可能尚未初始化存储
                    retriever._store._client._system.stop()  # 仅独占评测客户端关闭，不影响生产服务
    means = {mode: sum(row[1][mode] for row in rows) / len(rows) for mode in ("fts", "vector", "rrf")}  # 宏平均 Recall@5
    lines = ["# FTS / Vector / RRF 合成检索比较", "", "使用第四周同一八篇合成文档和二十条中文查询，预期标签由开发者生成；真实模型结果不代表真实用户质量。", f"构建统计：{statistics}；向量同步：{sync}；总耗时 {time.monotonic() - started:.2f} 秒。", "", "| 方法 | Recall@5 |", "| --- | ---: |"]  # 生成真实报告概要
    lines.extend(f"| {mode} | {value:.4f} |" for mode, value in means.items())  # 三组均展示真实数值
    lines.extend(["", "| 问题 | FTS | Vector | RRF |", "| --- | ---: | ---: | ---: | "])  # 逐题结果方便复核
    for query, recall in rows:  # 按原始问题顺序输出
        lines.append(f"| {query.replace('|', '/')} | {recall['fts']:.4f} | {recall['vector']:.4f} | {recall['rrf']:.4f} |")  # 不挑选有利样本
    best = max(means, key=means.get)  # 以真实平均结果生成一句结论
    lines.extend(["", f"本次合成集最高 Recall@5 的方法为 {best}；检索策略仍需在用户标注集重新评估。", ""])  # 不预设融合一定更好
    return "\n".join(line + " <!-- 实际合成评测结果 -->" if line else line for line in lines)  # 每个非空报告行附中文说明

if __name__ == "__main__":  # 命令入口不在导入时加载模型
    parser = argparse.ArgumentParser(description="真实嵌入模型三路检索评测")  # 清楚说明模型要求
    parser.add_argument("--output", type=Path)  # 可选保存报告供交付查阅
    args = parser.parse_args()  # 解析用户明确提供的输出位置
    report = evaluate()  # 模型不可用直接失败，不伪造指标
    if args.output:  # 仅在用户指定路径时生成文件
        args.output.parent.mkdir(parents=True, exist_ok=True)  # 创建报告父目录
        args.output.write_text(report, encoding="utf-8")  # 保存完整可复核结果
    sys.stdout.reconfigure(encoding="utf-8")  # Windows 也输出正确中文
    print(report)  # 默认在终端展示所有结果
