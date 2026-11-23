# 使用 Python 三点一一瘦身运行镜像，能力层不执行 Git。
FROM python:3.11-slim
# 使用固定应用目录作为模块导入根。
WORKDIR /app
# 禁止写入字节码并直接输出日志，便于容器收集。
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
# 单独复制固定依赖清单以复用安装层。
COPY capability/requirements.txt ./requirements.txt
# 只向镜像安装项目依赖，不改动宿主机全局环境。
RUN python -m pip install --no-cache-dir -r requirements.txt
# 复制实际服务包，不复制测试数据和宿主机虚拟环境。
COPY capability/aice ./aice
# 正文只读挂载，索引与模型缓存分别保留可写目录。
RUN mkdir -p /data/vault /data/index /model-cache
# 此端口仅通过 Compose 内部网络供网关访问。
EXPOSE 8000
# 使用执行形式运行单个内部服务进程。
CMD ["python", "-m", "uvicorn", "aice.main:app", "--host", "0.0.0.0", "--port", "8000"]
