package com.aice.gateway.persona; // 包声明：人设历史响应位于人设模块

public record PersonaHistoryResponse( // 历史快照响应：保存每次修改或删除之前的业务状态
        long id, // 历史记录标识
        long personaId, // 所属人设标识
        int version, // 快照对应的变更前版本
        String name, // 变更前名称
        String tone, // 变更前自由语气文本
        String citationPolicy, // 变更前引用策略
        String refusalPolicy, // 变更前拒答策略
        String createdAt, // 原人设的创建时间
        String updatedAt // 该版本人设最后一次更新的时间
) { // 历史快照记录体开始
} // 历史快照记录结束
