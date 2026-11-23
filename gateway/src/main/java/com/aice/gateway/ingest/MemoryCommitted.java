package com.aice.gateway.ingest; // 声明人工审批提交完成后的跨模块事件所在包
public record MemoryCommitted(String space, String targetPath) {} // 仅公布逻辑空间和空间内路径供增量索引监听且不泄露正文
