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
class ReindexRequest(BaseModel):  # 显式触发全量重建
    model_config = ConfigDict(extra="forbid")  # 首期请求体仅允许可选空间
    space: str | None = None  # 省略时重建所有配置空间
