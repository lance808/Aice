package com.aice.gateway.tool; // 最小 MCP 协议入口
import com.aice.gateway.common.HttpException; // 参数错误
import jakarta.servlet.http.HttpServletRequest; // 请求
import java.util.LinkedHashMap; // 返回对象
import java.util.List; // 工具列表
import java.util.Map; // 请求对象
import org.springframework.web.bind.annotation.PostMapping; // JSON-RPC
import org.springframework.web.bind.annotation.RequestBody; // 请求体
import org.springframework.web.bind.annotation.RestController; // 控制器

@RestController // MCP 客户端通过 API Key 或 JWT 调用
public class McpController {
    private final ToolService tools;

    public McpController(ToolService tools) {
        this.tools = tools;
    }

    @PostMapping("/mcp") // 最小 initialize/tools/list/tools/call
    public Map<String, Object> rpc(HttpServletRequest request, @RequestBody(required = false) Map<String, Object> body) {
        if (body == null || !"2.0".equals(String.valueOf(body.get("jsonrpc")))) {
            throw new HttpException(400, 40000, "仅支持 JSON-RPC 2.0");
        }
        Object id = body.get("id");
        String method = String.valueOf(body.get("method"));
        long userId = com.aice.gateway.auth.UserContext.currentId(request);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("jsonrpc", "2.0");
        response.put("id", id);
        switch (method) {
            case "initialize" -> response.put("result", Map.of(
                    "protocolVersion", "2024-11-05",
                    "serverInfo", Map.of("name", "aice-gateway", "version", "0.9.0"),
                    "capabilities", Map.of("tools", Map.of("listChanged", false))));
            case "tools/list" -> {
                List<Map<String, Object>> list = tools.list(userId).stream().map(tool -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("name", tool.get("name"));
                    item.put("description", String.valueOf(tool.get("description")));
                    item.put("inputSchema", Map.of("type", "object", "properties", Map.of()));
                    return item;
                }).toList();
                response.put("result", Map.of("tools", list));
            }
            case "tools/call" -> response.put("result", Map.of(
                    "content", List.of(Map.of("type", "text", "text", "工具调用执行尚未开放")),
                    "isError", true));
            default -> {
                response.put("error", Map.of("code", -32601, "message", "Method not found"));
            }
        }
        return response;
    }
}