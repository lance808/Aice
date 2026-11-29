package com.aice.gateway.ingest; // 声明数据库可信暂存元数据类型
public record StagedIngest(String id, long userId, Long keyId, String clientId, String space, String targetPath,
        String baseHash, String contentHash, long docId, String status, String commitHash, String errorMessage,
        String reason, String risk, String operation, String sourceType, String createdAt, String updatedAt) {} // 数据库不保存原始正文且磁盘记录必须与这些字段一致