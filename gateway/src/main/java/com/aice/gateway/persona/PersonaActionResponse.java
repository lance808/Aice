package com.aice.gateway.persona; // 包声明：人设审计响应位于人设模块

public record PersonaActionResponse( // 审计响应：只返回归属当前用户的人设操作
        long id, // 审计记录标识
        long personaId, // 所属人设标识
        String action, // 操作类型：创建、修改或删除对应的大写标识
        Integer fromVersion, // 变更前版本：创建记录为无值
        int toVersion, // 变更后版本
        String createdAt, // 审计记录创建时间
        String updatedAt // 审计记录更新时间
) { // 审计响应记录体开始
} // 审计响应记录结束
