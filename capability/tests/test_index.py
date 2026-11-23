from contextlib import closing  # 独立数据库核验也必须显式关闭连接。
import hashlib  # 验证文档与分块标识的可复现计算。
import json  # 验证命令行返回的 JSON 统计。
import os  # 为命令行子进程传递指定模块路径。
from pathlib import Path  # 在临时目录构造真实 Markdown 仓库。
import sqlite3  # 独立核验全文表记录不会重复。
import subprocess  # 使用当前解释器执行模块命令。
import sys  # 复用 Python 3.11 当前解释器。
from tempfile import TemporaryDirectory  # 所有索引及源文档均使用隔离临时目录。
from concurrent.futures import ThreadPoolExecutor  # 验证同实例并发写入受到同步保护。
import unittest  # 严格使用标准库测试框架。
from unittest.mock import patch  # 在没有链接权限时仍验证路径解析越界保护。
import yaml  # 验证不安全 YAML 标签被安全加载器拒绝。
from aice.parser import load_doc, split_by_heading  # 测试统一解析接口。
from aice.chunker import chunk_sections, window_split  # 测试标题分块与字符滑窗。
from aice.fts_index import FTSIndex  # 测试 SQLite 持久化索引。
from aice.reindex import rebuild  # 测试完整重建及安全扫描。


class ParserTests(unittest.TestCase):  # 覆盖元数据、安全解析和源文件行号。
    def test_frontmatter_lines_and_body(self):  # 前置块结束后正文行号必须保持源编号。
        with TemporaryDirectory() as temporary:  # 创建隔离测试文档。
            path = Path(temporary) / "文档.md"  # 使用中文文件名覆盖路径编码。
            path.write_bytes(b"\xef\xbb\xbf" + "---\r\ntitle: 测试\r\n---\r\n# 大标题\r\n正文\r\n".encode("utf-8"))  # 使用 BOM 和 CRLF 验证字符保真。
            document = load_doc(path)  # 调用公开加载接口。
            self.assertEqual(document["metadata"], {"title": "测试"})  # 元数据由安全 YAML 映射解析。
            self.assertEqual(document["start_line"], 4)  # 正文第一行位于源文件第四行。
            self.assertEqual(document["text"], "# 大标题\r\n正文\r\n")  # 保留正文原始换行。
            self.assertEqual(split_by_heading(document["text"], document["start_line"])[0]["line_end"], 5)  # 尾部换行不产生虚假末行。

    def test_heading_paths_and_fences(self):  # 只有围栏外一二级标题构成层级。
        text = "引言\n# 一级\n正文\n## 二级\n```md\n# 假标题\n## 假二级\n```\n### 三级正文\n## 同级\n~~~\n# 仍是代码\n~~~\n# 新一级\n结束"  # 包含两种围栏及三级标题。
        sections = split_by_heading(text, 5)  # 将正文起点偏移到第五行。
        self.assertEqual([item["heading_path"] for item in sections], [[], ["一级"], ["一级", "二级"], ["一级", "同级"], ["新一级"]])  # 验证完整标题路径及父标题重置。
        self.assertEqual([(item["line_start"], item["line_end"]) for item in sections], [(5, 5), (6, 7), (8, 13), (14, 17), (18, 19)])  # 验证每个区段的源行范围。
        self.assertEqual("".join(item["text"] for item in sections), text)  # 切分不能丢失或重排字符。
        self.assertEqual([item["heading_path"] for item in split_by_heading("## 独立\n甲\n## 次级\n乙")], [["独立"], ["次级"]])  # 无一级标题时二级标题不能互相继承。

    def test_safe_frontmatter_and_missing_frontmatter(self):  # 拒绝 YAML 对象标签和非映射前置块。
        with TemporaryDirectory() as temporary:  # 所有边界情况复用临时文件。
            path = Path(temporary) / "安全.md"  # 准备单个可覆写测试文档。
            for content, error in [("---\n!!python/object/apply:os.system [echo bad]\n---\n正文", yaml.YAMLError), ("---\n- 列表\n---\n正文", ValueError), ("---\ntitle: 未闭合", ValueError)]:  # 覆盖危险标签、类型错误和缺少结束标记。
                with self.subTest(content=content):  # 明确区分失败的输入。
                    path.write_text(content, encoding="utf-8")  # 写入当前安全测试案例。
                    with self.assertRaises(error):  # 所有无效前置块必须明确失败。
                        load_doc(path)  # 调用安全 YAML 加载器。
            path.write_bytes("无前置块\n".encode("utf-8"))  # 使用明确字节防止 Windows 自动转换换行。
            self.assertEqual(load_doc(path), {"metadata": {}, "text": "无前置块\n", "start_line": 1})  # 普通正文从第一行开始。
            path.write_text("", encoding="utf-8")  # 覆盖完全空文档。
            self.assertEqual(load_doc(path)["text"], "")  # 空文档能被正常加载。


class ChunkerTests(unittest.TestCase):  # 覆盖字符重叠、重复文本和代码原子性。
    def test_short_and_long_overlap(self):  # 普通文本按照指定字符数滑动。
        self.assertEqual(window_split("短正文", 8, 2), ["短正文"])  # 短于窗口时保持完整。
        self.assertEqual(window_split("abcdefghijklmno", 8, 2), ["abcdefgh", "ghijklmn", "mno"])  # 长文本精确重叠两个字符。
        self.assertEqual(window_split("", 8, 2), [])  # 空正文不生成空块。
        for size, overlap in [(0, 0), (8, -1), (8, 8)]:  # 覆盖不会前进的错误参数。
            with self.assertRaises(ValueError):  # 参数错误必须明确报告。
                window_split("正文", size, overlap)  # 调用公开滑窗接口。

    def test_code_blocks_are_atomic(self):  # 超长代码必须在每个涉及的窗口里保持完整。
        code = "```python\n" + "print('代码')\n" * 20 + "```\n"  # 构造超过窗口大小的代码块。
        text = "前言\n" + code + "结语很长需要继续切分" * 5  # 代码前后均有普通正文。
        pieces = window_split(text, 24, 7)  # 使用小窗口覆盖边界。
        self.assertTrue(any(code in piece and len(piece) > 24 for piece in pieces))  # 原子代码允许超过窗口上限。
        for piece in pieces:  # 任一含代码字符的片段都必须包含完整代码。
            if "print(" in piece or "```" in piece:  # 检查代码块相关片段。
                self.assertIn(code, piece)  # 禁止把围栏或代码正文独立切开。
        self.assertEqual(window_split("~~~\n" + "代码" * 30, 10, 2), ["~~~\n" + "代码" * 30])  # 未闭合围栏也保持到文末完整。

    def test_repeated_pieces_keep_real_line_numbers(self):  # 重复内容不能总是匹配到第一次出现的位置。
        text = "重复\n" * 6  # 每行字符完全一致便于制造重复片段。
        sections = [{"text": text, "heading_path": ["父", "子"], "line_start": 10, "line_end": 15}]  # 模拟源文件中间的区段。
        chunks = chunk_sections(sections, 6, 3)  # 每块两行并重叠一行。
        self.assertEqual([item["line_start"] for item in chunks], [10, 11, 12, 13, 14])  # 重复片段仍逐行前进。
        self.assertEqual([item["line_end"] for item in chunks], [11, 12, 13, 14, 15])  # 末行编号与实际源内容一致。
        self.assertTrue(all(item["heading_path"] == ["父", "子"] for item in chunks))  # 所有子片段继承完整标题路径。


def make_chunk(identifier="一", space="personal", doc_id="文档.md", text="这是中文知识库索引测试") -> dict:  # 构造统一公共字段的测试分块。
    return {"chunk_id": identifier, "doc_id": doc_id, "space": space, "text": text, "heading_path": ["标题"], "line_start": 3, "line_end": 4, "hash": "文档哈希", "metadata": {"hash": "文档哈希"}}  # 默认中文文本同时支持长短检索。


class IndexTests(unittest.TestCase):  # 验证真实 FTS5 三元组检索及事务行为。
    def setUp(self):  # 为每个测试建立独立数据库。
        self.temporary = TemporaryDirectory()  # 隔离数据库文件。
        self.addCleanup(self.temporary.cleanup)  # 即使断言失败也释放临时资源。
        self.index = FTSIndex(Path(self.temporary.name) / "index.sqlite3")  # 建立真实持久化索引。

    def test_chinese_queries_and_space_isolation(self):  # 三字使用 MATCH，两字使用显式 LIKE 回退。
        self.index.upsert([make_chunk(), make_chunk("二", "work"), make_chunk("三", text="含有100%与a_b的文字")])  # 在两个空间写入相同正文并覆盖通配符。
        for query in ["中文知", "中文", "中"]:  # 同时测试三元组、两字符和单字符查询。
            with self.subTest(query=query):  # 区分查询长度覆盖情况。
                results = self.index.query_keyword(query, "personal")  # 只检索个人空间。
                self.assertEqual([item["chunk_id"] for item in results], ["一"])  # 不返回其他空间同文本记录。
                self.assertTrue({"chunk_id", "doc_id", "space", "text", "heading_path", "line_start", "line_end", "hash", "score"} <= results[0].keys())  # 所有结果具有契约公共键。
        self.assertEqual([item["chunk_id"] for item in self.index.query_keyword("%", "personal")], ["三"])  # LIKE 百分号按字面匹配。
        self.assertEqual([item["chunk_id"] for item in self.index.query_keyword("_", "personal")], ["三"])  # LIKE 下划线按字面匹配。
        self.assertEqual(self.index.query_keyword('中文知" OR text:*', "personal"), [])  # 用户输入不能注入 FTS 运算符。
        self.assertEqual(self.index.query_keyword(" ", "personal"), [])  # 空查询明确没有结果。
        self.assertEqual(self.index.query_keyword("中文", "personal", 0), [])  # 零条上限明确没有结果。

    def test_idempotent_upsert_and_delete(self):  # 重复写入和文档删除同步常规表与全文表。
        chunk = make_chunk()  # 固定主键用于重复写入。
        self.assertEqual(self.index.upsert([chunk]), 1)  # 写入计数按输入分块数返回。
        self.index.upsert([chunk, chunk])  # 同次及多次写入都不得增加重复记录。
        self.assertEqual(len(self.index.chunks("personal")), 1)  # 常规表主键保持唯一。
        self.assertEqual(len(self.index.query_keyword("中文知", "personal")), 1)  # 全文结果也保持唯一。
        with closing(sqlite3.connect(self.index.path)) as connection:  # 独立核验后显式关闭底层连接。
            self.assertEqual(connection.execute("SELECT count(*) FROM fts").fetchone()[0], 1)  # 全文表没有隐藏重复记录。
        chunk["text"] = "更新后的独立内容"  # 同主键内容更新后旧词应消失。
        self.index.upsert([chunk])  # 覆盖旧的常规表和全文记录。
        self.assertEqual(self.index.query_keyword("中文知", "personal"), [])  # 旧词无法继续命中。
        self.assertEqual(self.index.delete_by_doc("personal", "文档.md"), 1)  # 返回删除的真实分块数。
        self.assertEqual(self.index.all_docs("personal"), {})  # 删除同时清理独立文档清单。
        self.assertEqual(self.index.query_keyword("独立内", "personal"), [])  # 删除同时清理全文表。

    def test_replace_is_atomic_and_preserves_other_space(self):  # 替换失败应完整回滚旧空间数据。
        self.index.upsert([make_chunk(), make_chunk("其他", "work")])  # 建立两个空间的旧数据。
        broken = make_chunk("损坏")  # 构造事务中途才会失败的输入。
        cycle = []  # 构造无法被字符串兜底处理的循环 JSON 结构。
        cycle.append(cycle)  # 循环引用必须触发序列化失败。
        broken["metadata"] = {"循环": cycle}  # JSON 编码错误触发事务回滚。
        with self.assertRaises(ValueError):  # 捕获预期输入错误。
            self.index.replace_space("personal", [broken])  # 删除旧索引后编码失败仍应回滚。
        self.assertEqual(len(self.index.query_keyword("中文知", "personal")), 1)  # 原全文记录在回滚后仍可查询。
        self.index.replace_space("personal", [], {"空.md": "空哈希"})  # 替换为空分块但保留空文档清单。
        self.assertEqual(self.index.all_docs("personal"), {"空.md": "空哈希"})  # 独立清单确实区分空文档。
        self.assertEqual(self.index.chunks("personal"), [])  # 个人空间旧块完全删除。
        self.assertEqual(len(self.index.query_keyword("中文知", "work")), 1)  # 其他空间未被清理。
        self.index.record_doc("personal", "另空.md", "新哈希")  # 增量接口也能记录空文档。
        self.assertIn("另空.md", self.index.all_docs("personal"))  # 记录结果立即可读取。

    def test_threaded_upsert_stays_idempotent(self):  # 同一实例跨线程写入不重复或锁死。
        with ThreadPoolExecutor(max_workers=4) as pool:  # 并发使用统一实例。
            list(pool.map(lambda number: self.index.upsert([make_chunk()]), range(12)))  # 多线程重复写入同一主键。
        self.assertEqual(len(self.index.query_keyword("中文知", "personal")), 1)  # 同步保护后仍仅有一条全文记录。


class RebuildTests(unittest.TestCase):  # 覆盖完整重建、可复现标识、只读扫描和路径边界。
    def setUp(self):  # 建立临时仓库及两个空间。
        self.temporary = TemporaryDirectory()  # 不触碰用户实际知识文件。
        self.addCleanup(self.temporary.cleanup)  # 保证清理测试生成内容。
        self.root = Path(self.temporary.name)  # 保存测试临时根目录。
        self.vault = self.root / "vault"  # 索引输出与仓库物理分离。
        self.personal = self.vault / "个人"  # 创建中文映射路径。
        self.personal.mkdir(parents=True)  # 初始化空间目录。
        (self.vault / "工作").mkdir()  # 初始化第二空间以验证隔离。
        self.index = FTSIndex(self.root / "index.db")  # 在仓库外创建索引文件。
        self.source = self.personal / "正文.md"  # 普通文档文件。
        self.source.write_text("---\ntitle: 测试文档\n---\n# 一级\n这是中文知识库。\n## 二级\n更多中文知识。\n", encoding="utf-8")  # 前置元数据与两级标题覆盖全部流程。
        (self.personal / "空.md").write_bytes(b"")  # 空文档必须进入独立清单。
        for directory in ["pending", "conflicts", ".git", ".hidden", "子目录/pending"]:  # 覆盖任意深度的禁止路径。
            folder = self.personal / directory  # 构造被排除的子目录。
            folder.mkdir(parents=True)  # 准备嵌套目录。
            (folder / "不应索引.md").write_text("秘密内容", encoding="utf-8")  # 所有隐藏内容都不应命中。
        (self.personal / ".隐藏.md").write_text("秘密内容", encoding="utf-8")  # 隐藏文件同样排除。
        (self.personal / "忽略.txt").write_text("秘密内容", encoding="utf-8")  # 只扫描 Markdown 扩展名。

    def test_reproducible_readonly_and_remove_old_chunks(self):  # 重建相同源内容应得到相同分块和哈希。
        before = {path: path.read_bytes() for path in self.vault.rglob("*") if path.is_file()}  # 捕获全部源文件字节供只读比较。
        result = rebuild(self.vault, self.index, {"personal": "个人"})  # 使用默认窗口构建完整空间。
        self.assertEqual(result, {"documents": 2, "chunks": 2})  # 一篇正文两标题加一篇空文档。
        first = self.index.chunks("personal")  # 捕获第一次构建的全部字段。
        self.assertEqual(rebuild(self.vault, self.index, {"personal": "个人"}), result)  # 相同输入统计可复现。
        self.assertEqual(self.index.chunks("personal"), first)  # 标识、正文、元数据及行号全部可复现。
        self.assertEqual({path: path.read_bytes() for path in before}, before)  # 所有源文档字节保持不变。
        self.assertEqual(set(self.index.all_docs("personal")), {"正文.md", "空.md"})  # 排除目录和非 Markdown 从未进入清单。
        self.assertEqual(self.index.query_keyword("秘密内", "personal"), [])  # 隐藏内容没有建立全文记录。
        expected_hash = hashlib.sha256(before[self.source]).hexdigest()  # 文档哈希基于原始完整文件字节。
        self.assertEqual(self.index.all_docs("personal")["正文.md"], expected_hash)  # 清单保存相同文件哈希。
        self.assertEqual([item["line_start"] for item in first], [4, 6])  # 真实源行号包括 YAML 前置块。
        for ordinal, chunk in enumerate(first):  # 独立重新计算每个稳定分块主键。
            identity = "\0".join(("personal", "正文.md", str(ordinal), chunk["text"]))  # 按契约组合标识材料。
            self.assertEqual(chunk["chunk_id"], hashlib.sha256(identity.encode("utf-8")).hexdigest())  # 主键严格符合指定算法。
            self.assertEqual(chunk["metadata"]["hash"], expected_hash)  # 每个分块元数据继承文档哈希。
        self.source.write_text("# 更新\n新的内容只有这一段", encoding="utf-8")  # 将旧多块文档替换为新单块文档。
        self.assertEqual(rebuild(self.vault, self.index, {"personal": "个人"})["chunks"], 1)  # 新重建移除旧的额外分块。
        self.assertEqual(self.index.query_keyword("中文知", "personal"), [])  # 旧正文关键词全部消失。
        self.source.unlink()  # 删除的是本测试已确认的临时源文件。
        rebuild(self.vault, self.index, {"personal": "个人"})  # 重建时清理已经删除的文档。
        self.assertEqual(self.index.chunks("personal"), [])  # 不保留已删除文件的旧分块。
        self.assertEqual(set(self.index.all_docs("personal")), {"空.md"})  # 空文档仍存在且删除文档清单同步清理。

    def test_failed_parse_preserves_existing_index(self):  # 所有空间构建成功后才允许替换数据库。
        rebuild(self.vault, self.index, {"personal": "个人"})  # 先建立可用旧索引。
        before = self.index.chunks("personal")  # 保存旧索引供失败后比较。
        (self.vault / "工作" / "损坏.md").write_text("---\n[\n---\n", encoding="utf-8")  # 第二空间前置 YAML 故意损坏。
        with self.assertRaises(yaml.YAMLError):  # 解析失败明确传播给调用方。
            rebuild(self.vault, self.index, {"personal": "个人", "work": "工作"})  # 第一空间完成构建后第二空间失败。
        self.assertEqual(self.index.chunks("personal"), before)  # 第一空间也没有提前被替换。
        with self.assertRaises(ValueError):  # 父目录映射不能逃出仓库。
            rebuild(self.vault, self.index, {"outside": ".."})  # 传入越界空间路径。

    def test_yaml_date_and_mapping_validation(self):  # 日期元数据可持久化且严格拒绝危险映射。
        self.source.write_text("---\nlast_updated: 2026-11-23\n---\n# 日期\n日期知识正文", encoding="utf-8")  # 安全 YAML 会将日期解析为日期对象。
        rebuild(self.vault, self.index, {"personal": "个人"})  # 持久化带日期元数据的真实文档。
        self.assertEqual(self.index.chunks("personal")[0]["metadata"]["last_updated"], "2026-11-23")  # 存储时日期按 ISO 字符串序列化。
        for mapped in [".", str(self.personal.resolve()), "个人/../工作"]:  # 覆盖根目录、绝对路径及仍在仓库内部的父级穿越。
            with self.subTest(mapped=mapped):  # 明确标记被拒绝的映射。
                with self.assertRaises(ValueError):  # 所有危险词法路径必须失败。
                    rebuild(self.vault, self.index, {"bad": mapped})  # 即使最终解析位于仓库内也不能放行。

    def test_resolved_paths_cannot_escape_without_symlink_privilege(self):  # 不依赖管理员权限验证实际路径边界。
        escaped_file = self.personal / "解析越界.md"  # 准备模拟指向空间外部的普通文件。
        escaped_file.write_text("越界秘密内容", encoding="utf-8")  # 内容若泄漏可通过唯一关键词发现。
        escaped_directory = self.personal / "目录越界"  # 准备模拟重解析点目录。
        escaped_directory.mkdir()  # 实际目录存在以便进入遍历候选。
        (escaped_directory / "内容.md").write_text("目录秘密内容", encoding="utf-8")  # 目录被正确裁剪后不能进入清单。
        original_resolve = Path.resolve  # 保留真实解析以支持其他正常路径。
        outside = self.root / "外部目标"  # 解析目标在仓库外部但不需要真实符号链接。
        def controlled_resolve(path, *args, **kwargs):  # 仅模拟指定文件和目录的实际路径偏离。
            if path in {escaped_file, escaped_directory}:  # 限定模拟影响范围避免掩盖其他行为。
                return outside  # 真实路径校验必须将该目标认定为越界。
            return original_resolve(path, *args, **kwargs)  # 其他路径继续使用真实系统解析。
        with patch.object(Path, "resolve", controlled_resolve):  # 模拟解析结果而不修改扫描实现。
            rebuild(self.vault, self.index, {"personal": "个人"})  # 文件和目录边界都在同次扫描中受测。
            with self.assertRaises(ValueError):  # 映射根解析越界也必须被拒绝。
                rebuild(self.vault, self.index, {"bad": "个人/目录越界"})  # 词法路径合法但实际目标在仓库外。
        self.assertEqual(set(self.index.all_docs("personal")), {"正文.md", "空.md"})  # 越界文件和目录均未进入清单。
        self.assertEqual(self.index.query_keyword("秘密内", "personal"), [])  # 越界内容与隐藏内容都无法检索。

    def test_symlink_cannot_escape_space(self):  # 符号链接不允许读取空间外正文。
        outside = self.root / "外部.md"  # 目标位于仓库外部。
        outside.write_text("越界秘密内容", encoding="utf-8")  # 使用独立关键词验证是否泄漏。
        link = self.personal / "链接.md"  # 在映射空间内创建文件链接。
        try:  # Windows 可能未开放创建符号链接的权限。
            link.symlink_to(outside)  # 测试真实文件链接越界。
        except OSError as error:  # 环境不支持时明确显示跳过原因。
            self.skipTest(f"当前系统不允许创建符号链接: {error}")  # 不把系统权限限制伪装成通过。
        rebuild(self.vault, self.index, {"personal": "个人"})  # 执行受边界保护的扫描。
        self.assertNotIn("链接.md", self.index.all_docs("personal"))  # 越界目标没有进入文档清单。
        self.assertEqual(self.index.query_keyword("越界秘", "personal"), [])  # 越界文本不可查询。

    def test_module_cli_accepts_repeated_spaces(self):  # 命令行支持多次空间参数及中文映射。
        environment = dict(os.environ)  # 保留当前解释器环境设置。
        environment["PYTHONPATH"] = str(Path(__file__).resolve().parents[1])  # 指向当前 capability 模块根目录。
        result = subprocess.run([sys.executable, "-m", "aice.reindex", "--vault", str(self.vault), "--index", str(self.root / "cli.db"), "--space", "personal=个人", "--space", "work=工作"], env=environment, capture_output=True, text=True, encoding="utf-8", check=True)  # 运行真实 CLI 并检查退出码。
        self.assertEqual(json.loads(result.stdout), {"documents": 2, "chunks": 2})  # 输出约定 JSON 统计且支持两个空间。


if __name__ == "__main__":  # 允许直接运行测试脚本。
    unittest.main()  # 使用标准库启动全部测试。
