# 使用 Maven 与 JDK 二十一在独立阶段编译，不把构建工具带入运行镜像。
FROM maven:3.9-eclipse-temurin-21 AS build
# 以网关模块作为构建工作目录。
WORKDIR /build
# 先复制依赖描述，允许 Docker 复用依赖层。
COPY gateway/pom.xml ./pom.xml
# 复制网关源码与资源，不带宿主机构建产物。
COPY gateway/src ./src
# 按部署约定打包并跳过测试，发布前应独立运行应用测试。
RUN mvn -B -DskipTests package
# 使用明确的 Ubuntu Jammy Java 二十一运行时。
FROM eclipse-temurin:21-jre-jammy
# 健康检查需要 curl，审批提交需要 Git；只信任挂载的具体记忆树路径。
RUN apt-get update && apt-get install -y --no-install-recommends curl git && git config --system --add safe.directory /data/vault && rm -rf /var/lib/apt/lists/*
# 使用固定应用目录保存只读应用产物。
WORKDIR /app
# 仅复制本模块的可执行产物，不复制 Maven 缓存和源码。
COPY --from=build /build/target/gateway-0.0.1-SNAPSHOT.jar /app/gateway.jar
# 预建业务数据挂载目录；正文仍由 Compose 单独挂载。
RUN mkdir -p /data/gateway /data/vault
# 声明镜像服务端口，宿主机映射由 Compose 绑定回环地址。
EXPOSE 8080
# 使用执行形式让 Java 接收容器停止信号。
ENTRYPOINT ["java", "-jar", "/app/gateway.jar"]
