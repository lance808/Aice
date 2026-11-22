# Aice — 本地优先个人 AI 记忆库 <!-- 项目名 + 定位 -->

Markdown 是唯一真相源，Git 管版本；Java 网关统一鉴权与审计，Python 负责切片、检索与生成。 <!-- 核心设计：真理在文件，索引可重建 -->

## 目录结构 <!-- 一级目录总览 -->

```text
d:\Aice\
├── memory-vault\      # Markdown 记忆树，独立 Git 仓库（Day 1-3 成果）
├── gateway\           # Java Spring Boot 网关（Day 4-5 成果）
├── docs\              # 计划、周复盘、文件说明
└── .gitignore         # 根仓库忽略规则
```

## 第 1 周已交付 <!-- 对照 docs/计划 的 Day 1-6 -->

- Day 1：Git 环境确认、根 `.gitignore`、`memory-vault` 空仓、本 README。 <!-- 环境与骨架 -->
- Day 2：`AGENTS.md` 导航契约、两层 `_index.md`、`pending/` 暂存区占位。 <!-- 记忆树骨架 -->
- Day 3：3 篇带日期的真实记忆，并把摘要回填到两层 index。 <!-- 首批内容 -->
- Day 4：Spring Boot 最小可运行工程 + `/v1/health`。 <!-- 后端启动 -->
- Day 5：统一响应 `ApiResponse`、业务异常 `BizException`、全局异常处理。 <!-- 统一契约 -->
- Day 6：`docs/weekly/w1.md` 周复盘。 <!-- 收尾 -->

## 本地启动网关 <!-- 换台机器照着做即可 -->

```powershell
cd d:\Aice\gateway                   # 进入网关模块目录
mvn spring-boot:run                  # 启动内嵌 Tomcat，默认端口 8080
```

```powershell
curl.exe http://localhost:8080/v1/health           # 期望输出 {"status":"ok"}
curl.exe http://localhost:8080/v1/demo/biz-error   # 期望 HTTP 400 + code=40001
curl.exe http://localhost:8080/v1/demo/system-error # 期望 HTTP 500 + code=50000
```

## 两条硬约束 <!-- 后面所有周都靠这两条保持可维护 -->

- 派生索引（SQLite / Chroma）删掉可以从 `.md` 重建，绝不当作真相源。 <!-- 可重建 -->
- 外部 AI 工具不许直接改记忆树正文，必须先写 `pending/` 由人工确认。 <!-- 写入口收口 -->
