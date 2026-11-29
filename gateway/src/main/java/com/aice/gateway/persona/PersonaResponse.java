package com.aice.gateway.persona; // 包声明：人设公开响应位于人设模块

public record PersonaResponse( // 当前人设响应：不暴露用户标识和内部删除标记
        long id, // 人设标识
        String name, // 人设名称
        String tone, // 自由语气文本
        String citationPolicy, // 引用策略：字段统一采用驼峰命名
        String refusalPolicy, // 拒答策略：字段统一采用驼峰命名
        int version, // 当前乐观锁版本
        String description, // 简介
        String prompt, // 系统提示词
        String modelId, // 绑定模型编号
        double temperature, // 生成温度
        String avatar, // 头像标记
        boolean isDefault, // 是否默认人设
        String createdAt, // 创建时间
        String updatedAt // 最近更新时间
) { // 人设响应记录体开始
} // 人设响应记录结束