from typing import Literal  # 约束检索模式为显式可支持值
from pydantic import BaseModel, ConfigDict, Field, model_validator  # 定义严格且可校验的服务间契约
class ParseRequest(BaseModel):  # 接收已由网关授权的文档内容
    model_config = ConfigDict(extra="forbid")  # 拒绝无声明字段，降低契约漂移
    content: str = Field(max_length=2_000_000)  # 限制单篇文档以保护内存
    doc_id: str = Field(default="inline.md", min_length=1, max_length=500)  # 稳定的空间相对文档标识
    space: str = Field(default="personal", min_length=1, max_length=100)  # 逻辑空间白名单编号
    size: int = Field(default=800, ge=32, le=16000)  # 字符窗口大小，代码块可整体超长
    overlap: int = Field(default=100, ge=0)  # 相邻普通文本保留的上下文长度
    @model_validator(mode="after")  # 校验依赖两个字段的窗口条件
    def valid_window(self):  # 防止滑动步长为零或负数
        if self.overlap >= self.size:  # 重叠量必须小于完整窗口
            raise ValueError("overlap必须小于size")  # FastAPI 将其映射为 422
        return self  # 返回通过校验的请求
class QueryRequest(BaseModel):  # FTS 调试检索契约，后续混合检索扩展相同字段
    model_config = ConfigDict(extra="forbid")  # 明确允许的检索参数
    query: str = Field(min_length=1, max_length=2000)  # 防止空问题及无限长表达式
    space: str = Field(default="personal", min_length=1, max_length=100)  # 搜索必须限定单空间
    top_k: int = Field(default=5, ge=1, le=50)  # 限制召回数量
class RetrieveRequest(QueryRequest):  # 对外混合检索在关键词契约上增加模式选择
    mode: Literal["fts", "vector", "rrf"] = "rrf"  # 不允许隐式替换失败的检索方法
class HistoryMessage(BaseModel):  # 服务间只接受真实用户和助手历史
    role: Literal["user", "assistant"]  # 禁止外部历史伪造系统指令
    content: str = Field(max_length=20000)  # 限制单条历史消息预算
class ChatRequest(RetrieveRequest):  # 流式问答复用检索参数
    model: str = Field(default="aice-chat", min_length=1, max_length=200)  # 数据库模型编号，由网关查询配置
    modelConfig: dict = Field(default_factory=dict)  # 网关数据库中的真实上游配置
    persona: dict = Field(default_factory=dict)  # 网关只发送所属人设配置
    history: list[HistoryMessage] = Field(default_factory=list, max_length=100)  # 历史只从服务器会话读取
    web: bool = False  # 联网开关：关闭时严格遵守本地资料拒答，开启时允许基于通用知识回答
    systemPrompt: str = Field(default="", max_length=8000)  # 设置中的自定义要求，不得覆盖事实与引用规则
    allowChanges: bool = False  # 是否允许按受控围栏提交待审批变更
class IncrementalRequest(BaseModel):  # 提交后增量任务支持仅关键词或同时同步向量
    model_config = ConfigDict(extra="forbid")  # 禁止扩展到任意磁盘路径
    space: str | None = None  # 省略时只处理白名单中的全部空间
    vector: bool = True  # 默认更新两种派生索引
class ReindexRequest(BaseModel):  # 显式触发全量重建
    model_config = ConfigDict(extra="forbid")  # 首期请求体仅允许可选空间
    space: str | None = None  # 省略时重建所有配置空间
class DocumentsRequest(BaseModel):  # 网关读取文档清单
    model_config = ConfigDict(extra="forbid")  # 只允许空间字段
    space: str = Field(default="personal", min_length=1, max_length=100)  # 已授权逻辑空间
class StatsRequest(BaseModel):  # 网关读取索引统计
    model_config = ConfigDict(extra="forbid")  # 只允许可选空间
    space: str | None = None  # 省略时统计全部白名单
