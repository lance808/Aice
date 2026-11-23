from pathlib import Path  # 使用标准路径对象读取文档。
import re  # 使用正则识别标题与围栏。
import yaml  # 使用现有依赖安全解析前置元数据。

_FENCE = re.compile(r"^ {0,3}(`{3,}|~{3,})(.*)$")  # 允许标准 Markdown 的三个前导空格。
_HEADING = re.compile(r"^ {0,3}(#{1,2})(?:[ \t]+(.*?)|[ \t]*)$")  # 只识别一级和二级标题。


def _fence_marker(line: str):  # 返回围栏标记和后缀，供切片模块复用。
    match = _FENCE.match(line.rstrip("\r\n"))  # 去除换行以便识别围栏。
    return (match.group(1), match.group(2)) if match else None  # 保留围栏字符、长度和信息串。


def _fence_closes(marker, opened: str) -> bool:  # 结束围栏必须同字符且不短于起始围栏。
    return bool(marker and marker[0][0] == opened[0] and len(marker[0]) >= len(opened) and not marker[1].strip())  # 结束围栏后只允许空白。


def load_doc(path: Path) -> dict:  # 加载安全 YAML 元数据、正文及正文源行号。
    content = Path(path).read_bytes().decode("utf-8-sig")  # 支持 UTF8 BOM 并保留原始换行。
    lines = content.splitlines(keepends=True)  # 保留正文的全部字符。
    if not lines or lines[0].strip() != "---":  # 没有前置块时正文从第一行开始。
        return {"metadata": {}, "text": content, "start_line": 1}  # 返回统一文档结构。
    end = next((position for position in range(1, len(lines)) if lines[position].strip() in {"---", "..."}), None)  # 寻找 YAML 结束标记。
    if end is None:  # 不接受缺少结束标记的前置块。
        raise ValueError(f"未闭合的 YAML frontmatter: {path}")  # 明确报告损坏文档。
    metadata = yaml.safe_load("".join(lines[1:end]))  # 禁止 YAML 任意对象构造。
    if metadata is None:  # 空前置块等价于空映射。
        metadata = {}  # 确保元数据类型稳定。
    if not isinstance(metadata, dict):  # 契约只接受键值元数据。
        raise ValueError(f"frontmatter 必须为映射: {path}")  # 阻止列表和标量混入接口。
    return {"metadata": metadata, "text": "".join(lines[end + 1:]), "start_line": end + 2}  # 行号使用原文件的一基编号。


def split_by_heading(text: str, start_line: int = 1) -> list[dict]:  # 按一级和二级标题切分并保留完整路径。
    if start_line < 1:  # 源文件行号必须为正。
        raise ValueError("start_line 必须大于零")  # 提前拒绝无效输入。
    lines = text.splitlines(keepends=True)  # 保留换行以保证切分内容可还原。
    sections = []  # 顺序存储各标题区段。
    heading_path = []  # 保存当前完整标题层级。
    parent = None  # 单独记录最近的一级标题。
    opened = None  # 追踪代码围栏状态。
    section_start = 0  # 当前区段的零基起始行。
    for position, line in enumerate(lines):  # 逐行识别围栏和标题。
        marker = _fence_marker(line)  # 获取当前行的围栏信息。
        if opened is not None:  # 围栏中的标题始终作为代码正文。
            if _fence_closes(marker, opened):  # 仅合法结束围栏能够关闭代码块。
                opened = None  # 恢复标题识别。
            continue  # 跳过代码内部标题判断。
        if marker and (marker[0][0] != "`" or "`" not in marker[1]):  # 反引号信息串不能含反引号。
            opened = marker[0]  # 记录代码围栏类型和长度。
            continue  # 围栏行不属于标题。
        heading = _HEADING.match(line.rstrip("\r\n"))  # 仅匹配独立的一二级标题。
        if not heading:  # 普通文本保持在当前区段。
            continue  # 继续扫描下一行。
        if position > section_start:  # 避免首行标题产生空区段。
            sections.append({"text": "".join(lines[section_start:position]), "heading_path": heading_path.copy(), "line_start": start_line + section_start, "line_end": start_line + position - 1})  # 记录前一区段的源范围。
        title = re.sub(r"[ \t]+#+[ \t]*$", "", heading.group(2) or "").strip()  # 去掉标准可选闭合井号。
        if len(heading.group(1)) == 1:  # 一级标题替换整条路径。
            parent = title  # 记录真实的一级标题。
            heading_path = [title]  # 一级路径只包含当前标题。
        else:  # 二级标题仅继承真实一级标题。
            heading_path = ([parent] if parent is not None else []) + [title]  # 不把前一个二级标题当作父级。
        section_start = position  # 新区段从标题行开始。
    if section_start < len(lines):  # 收集最后一个非空区段。
        sections.append({"text": "".join(lines[section_start:]), "heading_path": heading_path.copy(), "line_start": start_line + section_start, "line_end": start_line + len(lines) - 1})  # 末行编号不受尾部换行影响。
    return sections  # 返回源文件顺序的标题区段。
