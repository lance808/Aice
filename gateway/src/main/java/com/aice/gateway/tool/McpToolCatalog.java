package com.aice.gateway.tool; // 应用内置 MCP 工具目录

import java.util.ArrayList; // 组装桌面端工具清单
import java.util.LinkedHashMap; // 保留目录字段顺序
import java.util.List; // 工具定义列表
import java.util.Map; // JSON Schema 定义

public final class McpToolCatalog { // MCP tools/list 与桌面「工具」页共用同一份内建工具定义
    private McpToolCatalog() {
    }

    public static List<Map<String, Object>> definitions() {
        return List.of(
                Map.of("name", "aice_whoami", "description", "只读身份与权限探针：返回认证类型、绑定空间、全局能力、默认空间及可访问空间列表。", "inputSchema", Map.of("type", "object", "properties", Map.of())),
                Map.of("name", "aice_search", "description", "在指定空间中检索记忆切片，返回带文件与行号的引用。", "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "space", spaceProperty(),
                                "query", Map.of("type", "string", "description", "检索词或问题，最多 2000 字"),
                                "mode", Map.of("type", "string", "enum", List.of("fts", "vector", "rrf"), "description", "默认 rrf"),
                                "topK", Map.of("type", "integer", "minimum", 1, "maximum", 50, "description", "默认 5")),
                        "required", List.of("query"))),
                Map.of("name", "aice_list_tree", "description", "只读枚举授权空间内的目录与 Markdown 文档（不返回正文）。可按目录、深度分页；includeIndexes=true 才把 index.md 作为文件条目返回。", "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "space", spaceProperty(),
                                "folder", Map.of("type", "string", "description", "空间内相对目录，省略或空串表示空间根"),
                                "depth", Map.of("type", "integer", "minimum", 0, "maximum", 10, "description", "相对 folder 的递归深度，默认 3；0 只列当前目录"),
                                "includeIndexes", Map.of("type", "boolean", "description", "是否把 index.md/_index.md 作为文件条目返回，默认 false"),
                                "limit", Map.of("type", "integer", "minimum", 1, "maximum", 500, "description", "单页条目数，默认 200"),
                                "after", Map.of("type", "string", "description", "上一页返回的 nextAfter 路径，用于继续分页")),
                        "required", List.of())),
                Map.of("name", "aice_document_hash", "description", "取得已有 Markdown 的当前 SHA256，用作 ingest 的 baseHash；不返回正文。", "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of("space", spaceProperty(), "path", Map.of("type", "string", "description", "空间内相对 .md 路径")),
                        "required", List.of("path"))),
                Map.of("name", "aice_get_document", "description", "读取指定空间内整篇 Markdown，返回 content 与 hash，最多 2 MiB。", "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of("space", spaceProperty(), "path", Map.of("type", "string", "description", "空间内相对 .md 路径")),
                        "required", List.of("path"))),
                Map.of("name", "aice_ingest", "description", "把候选正文提交到指定空间的 pending/ 等待人工批准；不会直接修改记忆树。多空间 Key 必须显式传 space。", "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "space", spaceProperty(),
                                "targetPath", Map.of("type", "string", "description", "空间内相对 .md 路径"),
                                "content", Map.of("type", "string", "description", "完整 Markdown 正文，至多一个 h1"),
                                "baseHash", Map.of("type", "string", "description", "更新已有文件时必填，来自 aice_document_hash"),
                                "reason", Map.of("type", "string", "description", "变更目的，供人工审阅"),
                                "operation", Map.of("type", "string", "enum", List.of("WRITE", "DELETE", "CONFIG"))),
                        "required", List.of("targetPath", "content"))),
                Map.of("name", "aice_ingest_status", "description", "查询自己提交的暂存/审批状态，不返回正文；可传 space 校验记录空间。", "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of("space", spaceProperty(), "id", Map.of("type", "string", "description", "提交返回的暂存编号")),
                        "required", List.of("id"))),
                Map.of("name", "aice_boot", "description", "读取 aice_boot 规则文本。只读，不访问记忆库；返回规则正文、hash 与更新时间。", "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of())));
    }

    public static List<Map<String, Object>> adminList() { // 桌面「工具」页展示的工具目录
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> item : definitions()) {
            String name = String.valueOf(item.get("name"));
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", name);
            row.put("description", item.get("description"));
            row.put("capability", "aice_ingest".equals(name) ? "write" : "read");
            row.put("ruleEditable", "aice_boot".equals(name));
            result.add(row);
        }
        return result;
    }

    private static Map<String, Object> spaceProperty() {
        return Map.of("type", "string", "description", "目标空间ID。单空间 Key 可省略；多空间 Key 写入/删除必须显式传入，先调用 aice_whoami 查看可用空间");
    }
}
