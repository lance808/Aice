# 从仓库根目录运行：python scripts/eval_fts.py，可附加 --output docs/evaluation/fts-baseline.md。
from __future__ import annotations  # 延后解析类型注解，方便跨版本运行。
import argparse  # 解析报告输出路径。
import sys  # 将本地能力服务加入模块搜索路径。
import tempfile  # 隔离合成文档和索引，禁止扫描真实知识库。
from pathlib import Path  # 使用跨平台路径操作。
from typing import Any  # 描述检索接口返回的公共字段。

REPOSITORY_ROOT = Path(__file__).resolve().parents[1]  # 根据脚本位置定位仓库，不依赖当前目录。
sys.path.insert(0, str(REPOSITORY_ROOT / "capability"))  # 允许从根目录直接导入 aice。
from aice.fts_index import FTSIndex  # 导入实际全文索引，评测不模拟检索结果。
from aice.reindex import rebuild  # 导入实际 Markdown 扫描和索引重建流程。
from eval_dataset import CASES, DOCUMENTS  # 复用固定合成文档和开发者设定的合成预期。

TOP_K = 5  # 固定第四周基线的检索窗口。
SPACE = "personal"  # 所有评测文档位于独立的个人空间。


def markdown_cell(value: str) -> str:  # 防止问题和文档标识破坏 Markdown 表格。
    return value.replace("|", "\\|").replace("\n", " ").replace("\r", " ")  # 转义分隔符并折叠换行。


def run_evaluation() -> str:  # 在临时目录执行完整重建、检索、文档级指标计算。
    if len(CASES) != 20 or len({case["query"] for case in CASES}) != 20:  # 固定二十条互不重复的问题。
        raise ValueError("合成评测集必须包含二十条互不重复的问题")  # 防止无意改变评测口径。
    for case in CASES:  # 检查每条合成预期引用真实存在的固定文档。
        if not case["expected"] or not set(case["expected"]).issubset(DOCUMENTS):  # 每条问题至少一个有效标签。
            raise ValueError("合成预期包含空标签或未知文档")  # 提前说明数据配置错误。
    rows: list[dict[str, Any]] = []  # 保存每条问题的指标及原始返回文档顺序。
    with tempfile.TemporaryDirectory(prefix="aice-synthetic-fts-") as temporary:  # 自动清理且完全隔离真实知识库。
        temporary_root = Path(temporary)  # 保存临时工作区路径。
        vault_root = temporary_root / "vault"  # 仅在此合成知识库内重建索引。
        for doc_id, markdown in DOCUMENTS.items():  # 按固定文档顺序生成 Markdown。
            document_path = vault_root / "notes" / doc_id  # 文档标识相对空间根目录，不包含 notes 前缀。
            document_path.parent.mkdir(parents=True, exist_ok=True)  # 创建对应领域目录。
            document_path.write_text(markdown, encoding="utf-8")  # 写入合成内容，不读取用户数据。
        index = FTSIndex(temporary_root / "fts.sqlite3")  # 索引数据库也只保存在临时目录。
        try:  # 保证索引连接在清理目录前释放。
            statistics = rebuild(vault_root, index, {SPACE: "notes"})  # 真实构建 personal 到 notes 的空间映射。
            for case in CASES:  # 按固定顺序执行二十条问题。
                query = str(case["query"])  # 显式取得中文查询字符串。
                expected = set(case["expected"])  # 以文档标识去重预期相关文档。
                chunks = index.query_keyword(query, SPACE, TOP_K)  # 使用实际关键词检索和五个分块上限。
                retrieved = list(dict.fromkeys(str(chunk["doc_id"]) for chunk in chunks[:TOP_K]))  # 同一文档多个分块仅计一次命中。
                matched = expected.intersection(retrieved)  # 求真实返回与合成预期的文档交集。
                rows.append({"query": query, "expected": sorted(expected), "retrieved": retrieved, "recall": len(matched) / len(expected), "hit": int(bool(matched))})  # 保存逐问题结果。
        finally:  # 即使查询失败也尝试关闭数据库。
            close = getattr(index, "close", None)  # 兼容当前索引是否公开关闭接口。
            if callable(close):  # 仅在存在公开方法时调用。
                close()  # Windows 下释放文件句柄，允许临时目录清理。
    recall = sum(row["recall"] for row in rows) / len(rows)  # Recall@5 为逐问题文档召回率的宏平均。
    hit = sum(row["hit"] for row in rows) / len(rows)  # Hit@5 为至少命中一个预期文档的问题占比。
    lines = [  # 生成稳定的 Markdown，不加入时间戳或临时路径。
        "# 中文 FTS 合成评测基线",  # 报告标题。
        "",  # 分隔标题与说明。
        "本报告使用开发者合成的固定文档、问题与预期相关文档，仅供机器核验和后续第五周回归复用。",  # 明确合成来源。
        "这不是用户人工标注集，结果不代表真实用户检索质量；语义改写故意用于暴露关键词检索的局限。",  # 限定结论外推范围。
        "",  # 分隔说明与配置。
        f"- 文档：{len(DOCUMENTS)} 篇，覆盖技术、健康、效率、财务、出行、烹饪与园艺。",  # 描述固定语料规模。
        f"- 问题：{len(CASES)} 条，前十五条覆盖关键词、短词和多文档相关性，后五条为语义改写。",  # 描述合成问题构成。
        "- 构建：临时知识库，空间映射 `personal=notes`；无随机采样，不读取 memory-vault。",  # 说明隐私隔离与复现条件。
        f"- 索引重建统计：文档 {statistics['documents']}，分块 {statistics['chunks']}。",  # 展示真实重建统计。
        "- 检索窗口：每条问题最多五个分块，映射为文档后去重，不为补足五篇而继续取数。",  # 明确分块检索与文档指标口径。
        "- Recall@5：每条问题的命中文档数 / 预期文档数，再对二十条问题取宏平均。",  # 给出召回率定义。
        "- Hit@5：前五个分块至少包含一个预期文档的问题数 / 问题总数。",  # 给出命中率定义。
        "",  # 分隔配置与指标。
        "| 指标 | 数值 |",  # 开始汇总表。
        "| --- | ---: |",  # 设置表格对齐。
        f"| Recall@5 | {recall:.4f} ({recall:.2%}) |",  # 输出真实召回率。
        f"| Hit@5 | {hit:.4f} ({hit:.2%}) |",  # 输出真实命中率。
        "",  # 分隔汇总与明细。
        "| 序号 | 合成问题 | 预期文档 | 实际前五分块的文档（去重） | Recall@5 | Hit@5 |",  # 逐问题明细表头。
        "| ---: | --- | --- | --- | ---: | ---: |",  # 设置明细表对齐。
    ]  # 报告固定部分结束。
    for number, row in enumerate(rows, start=1):  # 顺序输出全部二十条，不隐藏未命中问题。
        expected_cell = markdown_cell(", ".join(row["expected"]))  # 格式化合成预期标识。
        retrieved_cell = markdown_cell(", ".join(row["retrieved"])) or "（无命中）"  # 显式展示空结果。
        lines.append(f"| {number} | {markdown_cell(row['query'])} | {expected_cell} | {retrieved_cell} | {row['recall']:.4f} | {row['hit']} |")  # 附加真实逐问题指标。
    lines.extend(["", "复现：`python scripts/eval_fts.py`；保存：`python scripts/eval_fts.py --output docs/evaluation/fts-baseline.md`。", ""])  # 提供根目录运行命令。
    return "\n".join(line + " <!-- 合成评测配置或实际结果 -->" if line else line for line in lines)  # 每个非空报告行附注释，保持结果可复现。


def main() -> None:  # 暴露直接运行的命令行入口。
    parser = argparse.ArgumentParser(description="对固定中文合成数据运行 FTS Recall@5 与 Hit@5 评测")  # 提供命令行帮助。
    parser.add_argument("--output", type=Path, help="可选：同时将 Markdown 报告写入此路径")  # 保留标准输出同时支持主代理指定保存路径。
    arguments = parser.parse_args()  # 解析调用者明确传入的选项。
    report = run_evaluation()  # 执行一次完整隔离评测。
    if arguments.output is not None:  # 只有明确提供输出路径时才写报告。
        arguments.output.parent.mkdir(parents=True, exist_ok=True)  # 按用户指定路径创建报告父目录。
        arguments.output.write_text(report, encoding="utf-8")  # 使用 UTF-8 保持中文报告可读。
    if hasattr(sys.stdout, "reconfigure"):  # Windows 控制台和重定向统一使用 UTF-8 编码。
        sys.stdout.reconfigure(encoding="utf-8")  # 避免中文报告依赖本机默认代码页。
    sys.stdout.write(report)  # 始终将 Markdown 报告输出到标准输出。


if __name__ == "__main__":  # 仅直接运行脚本时执行命令行逻辑。
    main()  # 启动合成基线评测。
