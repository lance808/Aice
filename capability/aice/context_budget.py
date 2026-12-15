"""上下文预算：参考 DeepSeek Harness 压缩策略的阈值、保留尾部与输出余量。

DSH 的压缩后端以 `W × 0.8`、`W - O - headroom` 取更小值作为触发阈值，并把
`(W - O) × 0.16` 留给逐字保留的近期历史。Aice 没有多轮压缩代理，但可以在每次
请求前用同一套比例决定：输入资料预算、近期历史预算、输出上限与回答字符上限。

`chars_per_token` 取 1.5：中英混排时比 DSH 的四字符启发式更保守，避免低估中文
token 数导致上游上下文溢出。
"""

CHARS_PER_TOKEN = 1.5  # 每个 token 折算的字符数，保守覆盖中文。
DEFAULT_WINDOW = 32768  # 缺少模型配置时的默认上下文窗口。
MIN_WINDOW = 512  # 低于该值的窗口无法同时保留资料与回答。
MAX_WINDOW = 2_000_000  # 防御异常配置造成的无界预算。
THRESHOLD_RATIO = 0.8  # 与 DSH 默认 thresholdRatio 一致。
RETAIN_RATIO = 0.16  # 与 DSH 默认 retainRatio 一致。
HEADROOM_CAP = 65536  # 与 DSH 默认 headroomTokens 一致的上限。
AUTO_OUTPUT_MIN = 2048  # 自动输出下限，保证中文长回答不被轻易截断。
AUTO_OUTPUT_MAX = 16384  # 自动输出上限，避免小窗口被输出预留挤占。
MIN_USEFUL_OUTPUT = 512  # 低于该值的显式上限视为配置错误并按自动处理。
MAX_OUTPUT = 32768  # 与网关配置校验保持一致。
MAX_INPUT_CHARS = 1_000_000  # 与提示词预算的公共上限一致。
MIN_INPUT_CHARS = 2000  # 至少保留一段可引用资料的空间。


def _bounded(value, default, minimum, maximum):  # 只接受真实整数并约束在闭区间。
    if type(value) is not int:  # 布尔与浮点数都不能伪装成整数。
        return default  # 缺省使用安全默认值。
    return max(minimum, min(maximum, value))  # 保证结果在公开边界内。


def output_tokens(config_max, window):  # 决定本轮输出预留。
    window = _bounded(window, DEFAULT_WINDOW, MIN_WINDOW, MAX_WINDOW)  # 先规范化窗口。
    if type(config_max) is int and config_max >= MIN_USEFUL_OUTPUT:  # 显式且可用的上限优先。
        return min(config_max, MAX_OUTPUT)  # 不超过网关允许的上限。
    return min(AUTO_OUTPUT_MAX, max(AUTO_OUTPUT_MIN, window // 16))  # 自动按窗口大小的十六分之一。


def plan(context_window=None, max_tokens=None):  # 计算本轮全部预算，供提示词与生成共用。
    window = _bounded(context_window, DEFAULT_WINDOW, MIN_WINDOW, MAX_WINDOW)  # 上下文窗口来自模型配置。
    output = output_tokens(max_tokens, window)  # 输出预留同时参与剩余窗口计算。
    headroom = min(HEADROOM_CAP, max(AUTO_OUTPUT_MIN, window // 8))  # 小窗口使用按比例收缩的余量。
    pressure = min(int(window * THRESHOLD_RATIO), window - output - headroom)  # 与 DSH 一致的阈值取小。
    if pressure <= MIN_INPUT_CHARS:  # 窗口过小或输出预留过大时退化为半个窗口。
        pressure = max(1, window // 2)  # 保证仍能构造非空上下文。
    input_chars = min(MAX_INPUT_CHARS, max(MIN_INPUT_CHARS, int(pressure * CHARS_PER_TOKEN)))  # 资料与问题共用的字符预算。
    history_chars = max(1200, int((window - output) * RETAIN_RATIO * CHARS_PER_TOKEN))  # 逐字保留的近期历史预算。
    answer_chars = max(4000, min(MAX_INPUT_CHARS, int(output * 2)))  # 聚合回答的字符上限。
    return {"contextWindow": window, "outputTokens": output, "thresholdTokens": pressure, "inputChars": input_chars, "historyChars": history_chars, "answerChars": answer_chars, "autoOutput": not (type(max_tokens) is int and max_tokens >= MIN_USEFUL_OUTPUT)}  # 调用方据此设置提示词预算、max_tokens 与字符上限。
