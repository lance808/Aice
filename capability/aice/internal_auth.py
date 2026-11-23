import secrets  # 使用常量时间字符串比较避免凭证前缀泄露
from fastapi import Header, HTTPException  # 读取内部认证头并返回规范错误
from .config import Settings  # 共享环境配置
async def require_internal(x_internal_token: str | None = Header(default=None)):  # 内部接口统一声明认证依赖
    configured = Settings().internal_token  # 每次读取可由部署注入的服务间密钥
    if not configured:  # 服务缺配置时不能退化为匿名开放
        raise HTTPException(status_code=503, detail="内部认证未配置")  # 运维应先设置服务间密钥
    if x_internal_token is None or not secrets.compare_digest(x_internal_token.encode(), configured.encode()):  # 防止 Unicode 非 ASCII 输入触发比较异常
        raise HTTPException(status_code=401, detail="内部认证失败")  # 缺失与错误令牌统一拒绝
