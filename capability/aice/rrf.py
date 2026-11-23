import math  # 验证融合常数有限且非负。


def fuse(rankings: list[list[dict]], k=60, top_k=5) -> list[dict]:  # 仅按去重名次执行倒数排名融合。
    if not isinstance(k, (int, float)) or not math.isfinite(k) or k < 0:  # 每个倒数分母必须为有效正数。
        raise ValueError("k 必须是有限非负数")  # 提前拒绝无意义的融合参数。
    if top_k <= 0:  # 零结果请求不需要遍历候选。
        return []  # 与各检索分支边界保持一致。
    scores = {}  # 公共分块标识对应累计融合分数。
    chunks = {}  # 同标识以第一次出现的公共字典为输出基础。
    for ranking in rankings:  # 不同检索路由各自提供一份有序列表。
        seen = set()  # 同一路重复分块只能贡献一次排名。
        rank = 0  # 有效去重排名从一开始计算。
        for chunk in ranking:  # 完全忽略原始 score 数值。
            identifier = chunk["chunk_id"]  # 统一通过公共标识合并相同分块。
            if identifier in seen:  # 重复候选既不贡献分数也不挤占后续名次。
                continue  # 跳过同一路重复记录。
            seen.add(identifier)  # 标记当前路由已计分。
            rank += 1  # 下一条唯一分块获得连续排名。
            chunks.setdefault(identifier, dict(chunk))  # 保留第一次命中的完整公共字段而不修改输入。
            scores[identifier] = scores.get(identifier, 0.0) + 1.0 / (k + rank)  # 标准 RRF 使用从一开始的名次。
    identifiers = sorted(scores, key=lambda identifier: (-scores[identifier], identifier))[:top_k]  # 分数平分时以 chunk_id 稳定排序。
    return [{**chunks[identifier], "score": scores[identifier]} for identifier in identifiers]  # 输出融合分数且保留公共分块结构。
