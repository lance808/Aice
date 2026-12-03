import json  # 从环境读取多空间白名单而不依赖工作目录配置文件
import os  # 读取服务运行环境
from pathlib import Path  # 构造跨平台文件路径


def discover_spaces(vault, configured):  # 把记忆库根目录下真实存在的一级目录补充为可检索空间
    spaces = dict(configured)  # 配置映射始终优先且先复制避免修改调用方数据
    mapped = {value for value in configured.values()}  # 已被配置映射的目录不再生成同名空间
    try:  # 目录扫描失败时只退回配置空间
        if vault.is_dir() and not vault.is_symlink():  # 根目录本身必须是普通目录
            for entry in vault.iterdir():  # 只读取一层，限制工作量
                name = entry.name  # 一级目录名称即自动空间编号
                if name in mapped:  # 配置目录已有逻辑编号
                    continue  # 保持原映射不变
                if not name or name.startswith(".") or len(name) > 100:  # 隐藏目录与超长名称不是空间
                    continue  # 跳过内部目录
                if name.lower() in ("pending", "conflicts"):  # 内部暂存区不进入检索空间
                    continue  # 跳过审批目录
                if any(char in name for char in "/\\:") or name.strip() != name:  # 编号必须能安全出现在路径与接口参数中
                    continue  # 跳过歧义名称
                if any(ord(char) < 32 or ord(char) == 127 for char in name):  # 控制字符不能进入目录或数据库
                    continue  # 跳过不可见名称
                if entry.is_symlink() or not entry.is_dir():  # 不跟随链接也不把文件当空间
                    continue  # 只接受真实一级目录
                spaces.setdefault(name, name)  # 自动发现目录直接使用目录名作为展示名
    except OSError:  # 权限或竞态错误时保持配置视图可用
        pass  # 不因目录扫描失败拒绝服务启动
    return spaces  # 返回配置空间与自动发现目录的合并映射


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
        configured = {}  # 仅保存已验证的目录映射
        for key, value in raw.items():  # 逐项检查空间编号与路径
            if not isinstance(key, str) or not key or any(char in key for char in "/\\:") or key in (".", "..") or key.strip() != key:  # 空间编号不能成为路径片段
                raise ValueError("空间编号不合法")  # 不泄露原始配置内容
            if not isinstance(value, str) or not value or "\\" in value or ":" in value:  # 禁止平台歧义与驱动器路径
                raise ValueError("空间目录必须是安全相对路径")  # 提供可操作的配置错误
            relative = Path(value)  # 使用路径对象验证白名单目录
            if relative.is_absolute() or any(part in (".", "..") for part in relative.parts) or value == ".":  # 禁止越界和直接暴露根目录
                raise ValueError("空间目录不能越界")  # 防止配置错误扩大读写范围
            configured[key] = value  # 保存规范的字符串映射
        self.spaces = discover_spaces(self.vault, configured)  # 自动发现的一级目录与配置空间合并成唯一白名单
    def space_path(self, space):  # 校验逻辑空间与符号链接后的真实路径
        if space not in self.spaces:  # 先检查授权编号，避免探测文件系统
            raise PermissionError("无权访问该空间")  # 与越界空间保持同一对外错误
        result = (self.vault / self.spaces[space]).resolve()  # 跟随现有符号链接得到真实目录
        if not result.is_relative_to(self.vault) or result == self.vault:  # 真路径必须处于独立空间子目录
            raise PermissionError("无权访问该空间")  # 禁止通过符号链接逃逸
        return result  # 返回业务层可读取的授权路径
