import json  # 从环境读取多空间白名单而不依赖工作目录配置文件
import os  # 读取服务运行环境
from pathlib import Path  # 构造跨平台文件路径
class Settings:  # 每次请求显式取得当前配置，方便独立测试覆盖环境
    def __init__(self):  # 使用仓库路径作为开发环境默认值
        root = Path(__file__).resolve().parents[2]  # 定位根仓库，不依赖启动工作目录
        self.vault = Path(os.environ.get("AICE_VAULT_PATH", root / "memory-vault")).resolve()  # Markdown 真相源根目录
        self.index = Path(os.environ.get("AICE_INDEX_PATH", self.vault / ".index" / "fts.db")).resolve()  # 派生 FTS 数据库位置
        self.vector = Path(os.environ.get("AICE_VECTOR_PATH", self.vault / ".index" / "chroma")).resolve()  # Chroma 持久派生索引路径
        self.embedding_cache = Path(os.environ.get("AICE_EMBED_CACHE", self.vault / ".index" / "embeddings.db")).resolve()  # 以模型和文本指纹复用嵌入
        self.internal_token = os.environ.get("AICE_INTERNAL_TOKEN", "")  # 无默认凭证，缺失时内部调用不放行
        raw = json.loads(os.environ.get("AICE_SPACES", '{"personal":"个人"}'))  # 配置逻辑空间与相对目录映射
        if not isinstance(raw, dict) or not raw:  # 空白名单不可提供任何文件访问
            raise ValueError("AICE_SPACES必须是非空JSON对象")  # 在配置读取阶段明确拒绝
        self.spaces = {}  # 仅保存已验证的目录映射
        for key, value in raw.items():  # 逐项检查空间编号与路径
            if not isinstance(key, str) or not key or any(char in key for char in "/\\:") or key in (".", "..") or key.strip() != key:  # 空间编号不能成为路径片段
                raise ValueError("空间编号不合法")  # 不泄露原始配置内容
            if not isinstance(value, str) or not value or "\\" in value or ":" in value:  # 禁止平台歧义与驱动器路径
                raise ValueError("空间目录必须是安全相对路径")  # 提供可操作的配置错误
            relative = Path(value)  # 使用路径对象验证白名单目录
            if relative.is_absolute() or any(part in (".", "..") for part in relative.parts) or value == ".":  # 禁止越界和直接暴露根目录
                raise ValueError("空间目录不能越界")  # 防止配置错误扩大读写范围
            self.spaces[key] = value  # 保存规范的字符串映射
    def space_path(self, space):  # 校验逻辑空间与符号链接后的真实路径
        if space not in self.spaces:  # 先检查授权编号，避免探测文件系统
            raise PermissionError("无权访问该空间")  # 与越界空间保持同一对外错误
        result = (self.vault / self.spaces[space]).resolve()  # 跟随现有符号链接得到真实目录
        if not result.is_relative_to(self.vault) or result == self.vault:  # 真路径必须处于独立空间子目录
            raise PermissionError("无权访问该空间")  # 禁止通过符号链接逃逸
        return result  # 返回业务层可读取的授权路径
