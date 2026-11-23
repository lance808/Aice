# 中文 FTS 合成评测基线 <!-- 合成评测配置或实际结果 -->

本报告使用开发者合成的固定文档、问题与预期相关文档，仅供机器核验和后续第五周回归复用。 <!-- 合成评测配置或实际结果 -->
这不是用户人工标注集，结果不代表真实用户检索质量；语义改写故意用于暴露关键词检索的局限。 <!-- 合成评测配置或实际结果 -->

- 文档：8 篇，覆盖技术、健康、效率、财务、出行、烹饪与园艺。 <!-- 合成评测配置或实际结果 -->
- 问题：20 条，前十五条覆盖关键词、短词和多文档相关性，后五条为语义改写。 <!-- 合成评测配置或实际结果 -->
- 构建：临时知识库，空间映射 `personal=notes`；无随机采样，不读取 memory-vault。 <!-- 合成评测配置或实际结果 -->
- 索引重建统计：文档 8，分块 16。 <!-- 合成评测配置或实际结果 -->
- 检索窗口：每条问题最多五个分块，映射为文档后去重，不为补足五篇而继续取数。 <!-- 合成评测配置或实际结果 -->
- Recall@5：每条问题的命中文档数 / 预期文档数，再对二十条问题取宏平均。 <!-- 合成评测配置或实际结果 -->
- Hit@5：前五个分块至少包含一个预期文档的问题数 / 问题总数。 <!-- 合成评测配置或实际结果 -->

| 指标 | 数值 | <!-- 合成评测配置或实际结果 -->
| --- | ---: | <!-- 合成评测配置或实际结果 -->
| Recall@5 | 0.7500 (75.00%) | <!-- 合成评测配置或实际结果 -->
| Hit@5 | 0.7500 (75.00%) | <!-- 合成评测配置或实际结果 -->

| 序号 | 合成问题 | 预期文档 | 实际前五分块的文档（去重） | Recall@5 | Hit@5 | <!-- 合成评测配置或实际结果 -->
| ---: | --- | --- | --- | ---: | ---: | <!-- 合成评测配置或实际结果 -->
| 1 | SQLite 中文全文检索 | engineering/sqlite.md | engineering/sqlite.md | 1.0000 | 1 | <!-- 合成评测配置或实际结果 -->
| 2 | 连续三个字符 | engineering/sqlite.md | engineering/sqlite.md | 1.0000 | 1 | <!-- 合成评测配置或实际结果 -->
| 3 | 缓存穿透 | engineering/redis.md | engineering/redis.md | 1.0000 | 1 | <!-- 合成评测配置或实际结果 -->
| 4 | 缓存雪崩 | engineering/redis.md | engineering/redis.md | 1.0000 | 1 | <!-- 合成评测配置或实际结果 -->
| 5 | 改善入睡习惯 | health/sleep.md | health/sleep.md | 1.0000 | 1 | <!-- 合成评测配置或实际结果 -->
| 6 | 咖啡因 | health/sleep.md | health/sleep.md | 1.0000 | 1 | <!-- 合成评测配置或实际结果 -->
| 7 | 番茄工作法 | productivity/focus.md | productivity/focus.md | 1.0000 | 1 | <!-- 合成评测配置或实际结果 -->
| 8 | 应急金 | finance/budget.md | finance/budget.md | 1.0000 | 1 | <!-- 合成评测配置或实际结果 -->
| 9 | 徒步装备 | travel/hiking.md | travel/hiking.md | 1.0000 | 1 | <!-- 合成评测配置或实际结果 -->
| 10 | 离线地图 | travel/hiking.md | travel/hiking.md | 1.0000 | 1 | <!-- 合成评测配置或实际结果 -->
| 11 | 番茄炖牛肉 | cooking/beef.md | cooking/beef.md | 1.0000 | 1 | <!-- 合成评测配置或实际结果 -->
| 12 | 薄荷养护 | gardening/mint.md | gardening/mint.md | 1.0000 | 1 | <!-- 合成评测配置或实际结果 -->
| 13 | 水培扦插 | gardening/mint.md | gardening/mint.md | 1.0000 | 1 | <!-- 合成评测配置或实际结果 -->
| 14 | 时间 | engineering/redis.md, health/sleep.md, productivity/focus.md, travel/hiking.md | health/sleep.md, engineering/redis.md, productivity/focus.md, travel/hiking.md | 1.0000 | 1 | <!-- 合成评测配置或实际结果 -->
| 15 | 番茄 | cooking/beef.md, productivity/focus.md | productivity/focus.md, cooking/beef.md | 1.0000 | 1 | <!-- 合成评测配置或实际结果 -->
| 16 | 感觉白天老打瞌睡该怎么调整生活 | health/sleep.md | （无命中） | 0.0000 | 0 | <!-- 合成评测配置或实际结果 -->
| 17 | 做事总被消息打断怎样集中注意力 | productivity/focus.md | （无命中） | 0.0000 | 0 | <!-- 合成评测配置或实际结果 -->
| 18 | 刚发工资怎样留够突然失业时的生活费 | finance/budget.md | （无命中） | 0.0000 | 0 | <!-- 合成评测配置或实际结果 -->
| 19 | 第一次进山走一整天背包该装什么 | travel/hiking.md | （无命中） | 0.0000 | 0 | <!-- 合成评测配置或实际结果 -->
| 20 | 阳台香草盆里一直湿着会不会坏掉 | gardening/mint.md | （无命中） | 0.0000 | 0 | <!-- 合成评测配置或实际结果 -->

复现：`python scripts/eval_fts.py`；保存：`python scripts/eval_fts.py --output docs/evaluation/fts-baseline.md`。 <!-- 合成评测配置或实际结果 -->
