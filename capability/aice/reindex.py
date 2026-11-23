import argparse  # 使用标准库提供模块命令行入口。
import hashlib  # 计算可复现的文档和分块标识。
import json  # 输出便于脚本读取的重建统计。
import os  # 使用可裁剪目录的安全遍历。
from pathlib import Path  # 统一处理空间及文档路径。
from .chunker import chunk_sections  # 将标题区段转换为可索引窗口。
from .fts_index import FTSIndex  # 使用事务型全文索引。
from .parser import load_doc, split_by_heading  # 复用安全 YAML 解析和标题分段。


def _excluded(name: str) -> bool:  # 统一排除临时、冲突和隐藏路径。
    return name.startswith(".") or name.casefold() in {"pending", "conflicts"}  # 隐藏规则同时覆盖版本控制目录。


def _markdown_files(root: Path) -> list[Path]:  # 只枚举空间内部的普通 Markdown 文件。
    files = []  # 收集后按相对路径稳定排序。
    for current, directories, names in os.walk(root, followlinks=False):  # 不跟随目录符号链接避免循环和越界。
        current_path = Path(current)  # 将遍历位置转换为路径对象。
        directories[:] = sorted(name for name in directories if not _excluded(name) and not (current_path / name).is_symlink() and (current_path / name).resolve().is_relative_to(root))  # 在进入目录前裁剪隐藏及越界路径。
        for name in sorted(names):  # 固定同目录文件顺序。
            path = current_path / name  # 构造待检查文档路径。
            if _excluded(name) or path.suffix.casefold() != ".md" or path.is_symlink():  # 跳过隐藏文件、非 Markdown 及文件符号链接。
                continue  # 仅处理明确的普通文档。
            if path.is_file() and path.resolve().is_relative_to(root):  # 再次验证实际目标没有越出空间。
                files.append(path)  # 保留词法路径用于稳定文档标识。
    return sorted(files, key=lambda path: path.relative_to(root).as_posix())  # 平台无关的路径顺序。


def rebuild(vault_root: Path, index: FTSIndex, spaces: dict[str, str], size: int = 800, overlap: int = 100) -> dict:  # 构建所有新分块后逐空间原子替换。
    if size <= 0 or overlap < 0 or overlap >= size:  # 空空间也必须检查窗口参数。
        raise ValueError("size 必须为正且 0 <= overlap < size")  # 避免无效参数静默通过。
    vault_root = Path(vault_root).resolve(strict=True)  # 解析真实仓库根目录。
    if not vault_root.is_dir():  # 仓库必须是目录。
        raise ValueError("vault_root 必须是目录")  # 明确拒绝普通文件。
    prepared = {}  # 所有空间构建成功后才触碰持久索引。
    total_documents = 0  # 累计扫描到的有效文档数量。
    total_chunks = 0  # 累计实际生成的分块数量。
    for space, mapped in spaces.items():  # 只扫描调用方明确映射的空间。
        mapping = Path(mapped)  # 先校验词法映射以拒绝绝对路径和父目录穿越。
        if mapping.is_absolute() or mapping.drive or ".." in mapping.parts:  # 不允许任何形式的绝对路径或父级片段。
            raise ValueError(f"空间必须使用无父级穿越的相对目录: {space}")  # 不因解析后仍位于仓库内而接受危险映射。
        root = (vault_root / mapping).resolve(strict=True)  # 解析映射路径以检测符号链接越界。
        if root == vault_root or not root.is_relative_to(vault_root) or not root.is_dir():  # 绝对路径或父目录不能绕过仓库边界。
            raise ValueError(f"空间路径越界或不是目录: {space}")  # 在任何索引修改前报告映射错误。
        documents = {}  # 独立记录空文档和非空文档的哈希。
        chunks = []  # 收集当前空间的所有新分块。
        files = [] if any(_excluded(part) for part in root.relative_to(vault_root).parts) else _markdown_files(root)  # 映射本身位于排除目录时也不索引。
        for path in files:  # 按稳定路径顺序构建文档。
            raw = path.read_bytes()  # 文档哈希覆盖包含前置元数据的原始文件字节。
            document = load_doc(path)  # 安全解析正文及原始正文行号。
            if path.read_bytes() != raw:  # 检测构建期间发生的源文件变化。
                raise RuntimeError(f"索引期间文档发生变化: {path}")  # 保留旧索引供调用方重试。
            doc_id = path.relative_to(root).as_posix()  # 文档标识始终相对所属映射空间。
            doc_hash = hashlib.sha256(raw).hexdigest()  # 全文件字节变化都会触发增量哈希变化。
            documents[doc_id] = doc_hash  # 包括完全空白或只有前置块的文档。
            sections = split_by_heading(document["text"], document["start_line"])  # 标题区段保留源行偏移。
            for ordinal, chunk in enumerate(chunk_sections(sections, size, overlap)):  # 按文档顺序编号确保稳定标识。
                identity = "\0".join((space, doc_id, str(ordinal), chunk["text"]))  # 使用明确零字节边界组合标识输入。
                metadata = dict(document["metadata"])  # 每个分块独立继承前置元数据。
                metadata["hash"] = doc_hash  # 元数据中的哈希固定为文档原始字节哈希。
                chunks.append({**chunk, "chunk_id": hashlib.sha256(identity.encode("utf-8")).hexdigest(), "doc_id": doc_id, "space": space, "hash": doc_hash, "metadata": metadata})  # 生成统一公共分块结构。
        prepared[space] = (chunks, documents)  # 暂存整空间结果防止解析失败留下半构建数据。
        total_documents += len(documents)  # 空文档也计入已扫描文档。
        total_chunks += len(chunks)  # 统计最终可查询的分块数。
    for space, (chunks, documents) in prepared.items():  # 全部构建成功后再提交各空间。
        index.replace_space(space, chunks, documents)  # 每个空间删除与重建处于同一事务。
    return {"documents": total_documents, "chunks": total_chunks}  # 返回约定的最小统计结构。


def main(argv: list[str] | None = None) -> int:  # 支持模块运行及可测试的命令行入口。
    parser = argparse.ArgumentParser(description="重建 Markdown 空间全文索引")  # 用中文描述命令用途。
    parser.add_argument("--vault", required=True, type=Path, help="知识仓库根目录")  # 显式指定知识仓库。
    parser.add_argument("--index", required=True, type=Path, help="SQLite 索引文件")  # 显式指定输出数据库。
    parser.add_argument("--space", action="append", required=True, help="空间标识=相对目录，可重复")  # 支持多空间映射。
    parser.add_argument("--size", type=int, default=800, help="字符窗口大小")  # 可选覆盖默认窗口。
    parser.add_argument("--overlap", type=int, default=100, help="字符重叠长度")  # 可选覆盖默认重叠。
    args = parser.parse_args(argv)  # 交由标准库验证必填参数。
    spaces = {}  # 收集唯一的空间映射。
    for value in args.space:  # 逐条校验可重复参数。
        key, separator, mapped = value.partition("=")  # 仅在第一个等号处分割。
        if not separator or not key.strip() or not mapped.strip() or key in spaces:  # 拒绝空映射和重复空间。
            parser.error("--space 必须使用唯一的 空间标识=相对目录")  # 标准错误消息同时设置非零退出码。
        spaces[key] = mapped  # 保存原始目录文字以支持中文路径。
    result = rebuild(args.vault, FTSIndex(args.index), spaces, args.size, args.overlap)  # 执行与程序接口一致的安全重建。
    print(json.dumps(result, ensure_ascii=False))  # 仅输出最终 JSON 统计。
    return 0  # 正常完成返回成功码。


if __name__ == "__main__":  # 只在模块命令运行时启动 CLI。
    raise SystemExit(main())  # 将入口返回值转换为进程状态。
