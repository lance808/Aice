from .parser import _fence_closes, _fence_marker  # 复用一致的 Markdown 围栏判断。


def _code_ranges(text: str) -> list[tuple[int, int]]:  # 返回不允许从内部切开的代码字符区间。
    ranges = []  # 保存全部代码块的起止偏移。
    opened = None  # 追踪尚未闭合的围栏。
    begin = 0  # 保存当前代码块的起点。
    offset = 0  # 累计原始字符偏移。
    for line in text.splitlines(keepends=True):  # 按原始行识别完整代码块。
        marker = _fence_marker(line)  # 获取围栏标记及信息串。
        if opened is not None:  # 已进入代码块时只识别对应结束标记。
            if _fence_closes(marker, opened):  # 确认围栏字符和长度相符。
                ranges.append((begin, offset + len(line)))  # 将闭合围栏及换行一起纳入原子块。
                opened = None  # 允许后续新代码块。
        elif marker and (marker[0][0] != "`" or "`" not in marker[1]):  # 识别合法起始围栏。
            opened = marker[0]  # 保存围栏字符与长度。
            begin = offset  # 原子区间从围栏起始行开始。
        offset += len(line)  # 保留换行在内的精确偏移。
    if opened is not None:  # 未闭合围栏保留到文本末尾。
        ranges.append((begin, len(text)))  # 避免把残缺代码再次切碎。
    return ranges  # 返回有序且互不重叠的代码区间。


def _window_ranges(text: str, size: int, overlap: int) -> list[tuple[int, int]]:  # 使用字符偏移切片以精确映射源行。
    if size <= 0 or overlap < 0 or overlap >= size:  # 保证窗口能够前进。
        raise ValueError("size 必须为正且 0 <= overlap < size")  # 明确报告无效窗口参数。
    if not text:  # 空文档无需生成索引块。
        return []  # 使用空列表表示无正文。
    code_ranges = _code_ranges(text)  # 预先识别所有原子代码块。
    windows = []  # 保存每个片段的原始字符区间。
    begin = 0  # 从文本首字符开始。
    while begin < len(text):  # 持续生成窗口直至覆盖末尾。
        end = min(begin + size, len(text))  # 普通文本使用固定字符窗口。
        for code_begin, code_end in code_ranges:  # 检查窗口终点是否切入代码。
            if code_begin < end < code_end:  # 终点位于代码内部时扩大窗口。
                end = code_end  # 允许原子代码使窗口超过 size。
                break  # 互不重叠区间只会命中一次。
        windows.append((begin, end))  # 记录精确源偏移。
        if end == len(text):  # 已覆盖整个文本时停止。
            break  # 避免产生只有重叠内容的尾块。
        next_begin = end - overlap  # 普通文本保留指定字符重叠。
        for code_begin, code_end in code_ranges:  # 防止下一窗口从代码内部开始。
            if code_begin < next_begin < code_end:  # 重叠位置落在代码块内部。
                next_begin = code_begin if code_begin > begin else code_end  # 优先完整重复代码，否则从代码后继续。
                break  # 当前偏移最多落在一个代码块中。
        begin = max(begin + 1, next_begin)  # 强制前进并防止超长代码造成死循环。
    return windows  # 返回覆盖全文的字符窗口。


def window_split(text: str, size: int = 800, overlap: int = 100) -> list[str]:  # 暴露稳定的字符滑窗接口。
    return [text[begin:end] for begin, end in _window_ranges(text, size, overlap)]  # 短文本完整保留且代码块保持原子。


def chunk_sections(sections: list[dict], size: int = 800, overlap: int = 100) -> list[dict]:  # 切分标题区段并继承完整标题与源行。
    chunks = []  # 收集全部区段的子切片。
    for section in sections:  # 保持原始区段顺序。
        text = section["text"]  # 获取保留换行的区段正文。
        previous = -1  # 下一次匹配必须越过上一个片段起点。
        for expected, end in _window_ranges(text, size, overlap):  # 精确偏移同时解决重复文本歧义。
            piece = text[expected:end]  # 根据实际窗口提取内容。
            if not piece.strip():  # 纯空白窗口没有语义，也不能进入嵌入后端。
                continue  # 跳过空切片避免污染全文与向量索引。
            begin = text.find(piece, max(previous + 1, expected))  # 从上个起点之后查找且不回退到重复旧内容。
            previous = begin  # 保存本次片段起点供下一片使用。
            line_start = section["line_start"] + text[:begin].count("\n")  # 累计片段之前的源换行。
            line_end = section["line_start"] + text[:end - 1].count("\n")  # 尾部换行本身仍属于当前源行。
            chunks.append({"text": piece, "heading_path": list(section["heading_path"]), "line_start": line_start, "line_end": line_end})  # 每片保留独立路径列表。
    return chunks  # 返回可直接附加文档标识的索引块。
