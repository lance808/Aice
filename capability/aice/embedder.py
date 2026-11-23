import hashlib  # 用文本内容摘要作为缓存键。
import json  # 将标准化向量保存为可审查的 JSON。
import math  # 检查有限数值并执行二范数归一化。
import os  # 读取模型名称及本地模型目录配置。
from pathlib import Path  # 统一缓存和模型目录路径。
import sqlite3  # 使用标准库保存跨进程可复用的嵌入缓存。
from threading import RLock  # 同一实例串行校验维度和更新缓存。
from uuid import uuid4  # 无明确身份的注入后端必须独立隔离以免误复用其他测试模型。


DEFAULT_MODEL = "sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2"  # 优先使用真实多语句向量模型。
FALLBACK_MODEL = "intfloat/multilingual-e5-small"  # 仅在默认模型未被安装版支持时选择另一真实多语模型。


def normalize_vectors(vectors, expected_dimension=None):  # 校验并标准化批量向量且拒绝坏零向量。
    result = []  # 输出普通列表以兼容 Chroma 和测试后端。
    dimension = expected_dimension  # 同一模型的维度必须保持稳定。
    try:  # 非批次后端输出应统一报告有效性错误。
        iterator = iter(vectors)  # 保持生成器惰性但检查批次可迭代。
    except TypeError as error:  # 拒绝后端意外返回 None 或标量。
        raise ValueError("vectors 必须是向量序列") from error  # 避免向调用方泄露模糊 TypeError。
    for vector in iterator:  # 支持列表、生成器和真实模型产生的数组。
        try:  # 将错误输入转换为清晰的公共异常。
            values = list(vector)  # 先保留原始类型以拒绝布尔和字符串坐标。
            if any(isinstance(value, (bool, str, bytes)) for value in values):  # 布尔或数字字符串不属于有效模型输出。
                raise ValueError("向量坐标必须是有限数值")  # 避免静默接受编码错误。
            values = [float(value) for value in values]  # 兼容实际模型产生的浮点类型。
        except (TypeError, OverflowError) as error:  # 拒绝不可迭代向量或非数字坐标。
            raise ValueError("向量必须是数值序列") from error  # 对外提供稳定输入错误。
        if not values or not all(math.isfinite(value) for value in values):  # 空向量和非有限坐标没有合法语义。
            raise ValueError("向量不能为空且坐标必须有限")  # 不允许坏数据进入缓存或 Chroma。
        norm = math.hypot(*values)  # 使用稳定范数算法避免普通平方和溢出。
        if not math.isfinite(norm) or norm == 0:  # 零向量无法用于余弦相似度。
            raise ValueError("向量范数必须有限且非零")  # 明确拒绝坏零向量。
        if dimension is None:  # 首个有效向量确定此批次维度。
            dimension = len(values)  # 保存正整数维度。
        if len(values) != dimension:  # 后续向量必须与模型历史维度一致。
            raise ValueError("嵌入向量维度发生变化")  # 不缓存部分错误批次。
        result.append([value / norm for value in values])  # 每个向量归一化到单位长度。
    return result  # 返回可直接交给存储层的批量结果。


class Embedder:  # 真实 FastEmbed 惰性后端与持久化文本缓存。
    def __init__(self, cache_path: Path, backend=None):  # 测试可显式注入批量 callable 而不接触网络。
        self.cache_path = Path(cache_path)  # 缓存路径明确表示 SQLite 文件。
        self.cache_path.parent.mkdir(parents=True, exist_ok=True)  # 创建缓存父目录。
        self._backend = backend  # 缺省值始终代表真实语义模型。
        self._model = None  # 模型仅在首次实际计算时加载。
        self._resolved = False  # 未使用前无需导入可选依赖。
        self._name = os.environ.get("AICE_EMBED_MODEL", DEFAULT_MODEL)  # 配置优先于默认模型。
        self._local = os.environ.get("AICE_EMBED_MODEL_PATH")  # 已有本地模型目录可用于离线加载。
        self._model_id = None  # 支持列表检查完成后才固定真实缓存身份。
        self._lock = RLock()  # 防止同实例重复文本在并发请求下重复计算。
        connection = sqlite3.connect(str(self.cache_path))  # 初始化时只使用标准库。
        try:  # 保证建表失败时连接也关闭。
            with connection:  # 在同一事务创建两张缓存表。
                connection.execute("CREATE TABLE IF NOT EXISTS embeddings (model_id TEXT NOT NULL, text_sha TEXT NOT NULL, vector TEXT NOT NULL, PRIMARY KEY(model_id, text_sha))")  # 模型与文本摘要共同隔离缓存。
                connection.execute("CREATE TABLE IF NOT EXISTS dimensions (model_id TEXT PRIMARY KEY, dimension INTEGER NOT NULL)")  # 跨实例维持同模型维度稳定。
        finally:  # 不长期占用 SQLite 文件句柄。
            connection.close()  # Windows 测试临时目录也可正常释放。

    def _resolve(self):  # 解析模型身份而不下载或实例化模型。
        if self._resolved:  # 已确定的身份不随环境变化。
            return  # 重复调用直接复用。
        if self._backend is not None:  # 仅显式注入时使用测试或外部后端。
            identity = getattr(self._backend, "model_id", None)  # 调用方可提供可复用且语义明确的缓存命名空间。
            self._model_id = "injected:" + str(identity or uuid4().hex)  # 未声明身份的任意 callable 仅在当前实例复用缓存，声明 model_id 才允许跨实例复用。
        else:  # 真实路径不允许偷偷回退到合成向量。
            from fastembed import TextEmbedding  # 只有使用嵌入功能时才要求安装真实依赖。
            supported = {item["model"] for item in TextEmbedding.list_supported_models()}  # 检查当前安装版本明确列出的模型名称。
            if self._name not in supported:  # 默认建议模型可能未被当前 FastEmbed 版本支持。
                if "AICE_EMBED_MODEL" not in os.environ and FALLBACK_MODEL in supported:  # 只有未显式配置的默认值允许真实模型替代。
                    self._name = FALLBACK_MODEL  # 替代模型仍然使用真实 ONNX 推理。
                else:  # 不支持显式配置时必须清晰失败。
                    raise RuntimeError(f"FastEmbed 不支持模型: {self._name}")  # 模型配置错误应由服务层报告能力不可用。
            suffix = ""  # 默认身份由受支持模型名称确定。
            if self._local:  # 本地权重目录应与远程默认权重缓存隔离。
                local = Path(self._local).resolve(strict=True)  # 不允许不存在的本地目录触发意外下载。
                if not local.is_dir():  # 模型路径必须指向完整目录。
                    raise RuntimeError("AICE_EMBED_MODEL_PATH 必须是已有目录")  # 模型路径配置错误属于能力不可用。
                self._local = str(local)  # 保留规范绝对路径给真实加载器。
                suffix = "@" + str(local)  # 不同本地模型目录不能共用文本缓存。
            self._model_id = self._name + suffix + ("#symmetric-query-v1" if self._name == FALLBACK_MODEL else "")  # E5 前缀策略也是缓存与同步身份的一部分。
        self._resolved = True  # 只有成功解析才标记完成。

    @property  # 供增量同步保存和比较模型身份。
    def model_id(self):  # 返回缓存和文档向量清单所用的模型标识。
        self._resolve()  # 检查受支持模型但不实例化权重。
        return self._model_id  # 外部可用于诊断实际默认模型。

    def _compute(self, texts):  # 在缓存未命中时计算真实或显式注入的批量向量。
        if self._backend is not None:  # 测试后端完全由调用方显式选择。
            return self._backend(texts)  # 后端接收去重后的字符串列表。
        try:  # 真实模型配置、下载和推理失败统一报告能力不可用。
            if self._model is None:  # 第一次需要未缓存文本时才加载 ONNX 模型。
                from fastembed import TextEmbedding  # 避免无向量功能的 API 导入依赖失败。
                options = {"model_name": self._name}  # 使用经过支持列表验证的模型名称。
                if self._local:  # 显式本地目录必须禁止下载回退。
                    options.update(specific_model_path=self._local, local_files_only=True)  # FastEmbed 使用已有 tokenizer 和 ONNX 文件。
                self._model = TextEmbedding(**options)  # 初始化真实 CPU ONNX 推理后端。
            prepared = ["query: " + text for text in texts] if self._name == FALLBACK_MODEL else texts  # E5 对称语义检索统一使用官方建议的 query 前缀避免文档查询角色不明。
            return list(self._model.embed(prepared))  # 在异常边界内消费真实推理迭代器。
        except (ValueError, OSError) as error:  # 配置及模型文件错误与调用方坏向量输入区分。
            raise RuntimeError("FastEmbed 模型加载或推理失败") from error  # 服务层可映射为能力暂不可用。

    def embed_batch(self, texts):  # 去重、缓存、批量归一化并恢复原输入顺序。
        if isinstance(texts, (str, bytes)):  # 防止把单个字符串当成字符批次。
            raise ValueError("texts 必须是字符串序列")  # 要求调用方显式提供批次。
        texts = list(texts)  # 支持可迭代批次且只消费一次。
        if any(not isinstance(text, str) or not text.strip() for text in texts):  # 空白文本没有可用语义。
            raise ValueError("每条嵌入文本必须是非空字符串")  # 错误发生在任何后端调用前。
        if not texts:  # 空批次无需导入可选依赖。
            return []  # 保持批量接口的自然边界行为。
        with self._lock:  # 串行执行读取、计算与写入保证同实例去重。
            model_id = self.model_id  # 首次真实请求此时才解析依赖。
            unique = list(dict.fromkeys(texts))  # 重复文本只参与一次后端批量计算。
            keys = {text: hashlib.sha256(text.encode("utf-8")).hexdigest() for text in unique}  # 文本摘要保持字符与换行精确保真。
            connection = sqlite3.connect(str(self.cache_path), timeout=30)  # 每次操作持有短连接。
            try:  # 不论后端还是数据校验失败都释放连接。
                with connection:  # 整个成功批次一次提交。
                    row = connection.execute("SELECT dimension FROM dimensions WHERE model_id = ?", (model_id,)).fetchone()  # 读取持久化模型维度。
                    dimension = row[0] if row else None  # 新模型尚未固定维度。
                    found = {}  # 当前批次命中的标准化向量。
                    for text in unique:  # 按参数查询避免 SQLite 变量数量上限。
                        row = connection.execute("SELECT vector FROM embeddings WHERE model_id = ? AND text_sha = ?", (model_id, keys[text])).fetchone()  # 只读同模型和同文本的缓存。
                        if row:  # 命中结果仍做完整有效性检查。
                            found[text] = normalize_vectors([json.loads(row[0])], dimension)[0]  # 损坏缓存不能绕过零向量和维度校验。
                            dimension = len(found[text])  # 没有维度记录时也从有效缓存恢复。
                    missing = [text for text in unique if text not in found]  # 缓存外文本统一批量提交后端。
                    if missing:  # 无缓存缺失时不加载模型也不调用注入后端。
                        vectors = normalize_vectors(self._compute(missing), dimension)  # 全批次先检查再写入。
                        if len(vectors) != len(missing):  # 模型必须与输入逐条对应。
                            raise ValueError("后端向量数量与文本数量不一致")  # 防止错位缓存污染后续请求。
                        dimension = len(vectors[0])  # 有效非空批次确定维度。
                        found.update(zip(missing, vectors))  # 按去重文本恢复输出关联。
                        connection.execute("INSERT INTO dimensions(model_id, dimension) VALUES (?, ?) ON CONFLICT(model_id) DO NOTHING", (model_id, dimension))  # 首次模型写入持久维度。
                        actual = connection.execute("SELECT dimension FROM dimensions WHERE model_id = ?", (model_id,)).fetchone()[0]  # 再检查其他实例可能已写入的维度。
                        if actual != dimension:  # 并发实例不能悄悄改变模型维度。
                            raise ValueError("嵌入向量维度发生变化")  # 同一事务回滚本批次。
                        connection.executemany("INSERT OR REPLACE INTO embeddings(model_id, text_sha, vector) VALUES (?, ?, ?)", [(model_id, keys[text], json.dumps(found[text], allow_nan=False)) for text in missing])  # 缓存完整验证后的归一化结果。
                    return [list(found[text]) for text in texts]  # 返回独立列表且恢复原始重复项和顺序。
            finally:  # 无论成功失败都关闭短连接。
                connection.close()  # 及时释放数据库资源。
