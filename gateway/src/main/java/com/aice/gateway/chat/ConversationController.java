package com.aice.gateway.chat; // 会话管理接口
import com.aice.gateway.auth.UserContext; // 当前用户
import com.aice.gateway.common.ApiResponse; // 统一响应
import com.aice.gateway.common.HttpException; // 管理接口拒绝 Key
import jakarta.servlet.http.HttpServletRequest; // 请求身份
import java.util.Map; // 返回对象
import org.springframework.web.bind.annotation.DeleteMapping; // 删除
import org.springframework.web.bind.annotation.PatchMapping; // 重命名
import org.springframework.web.bind.annotation.PathVariable; // 会话编号
import org.springframework.web.bind.annotation.RequestBody; // 请求体
import org.springframework.web.bind.annotation.RestController; // 控制器

@RestController // 会话管理仅允许 JWT
public class ConversationController {
    private final ConversationService conversations;

    public ConversationController(ConversationService conversations) {
        this.conversations = conversations;
    }

    @DeleteMapping("/v1/conversations/{id}") // 删除单个会话
    public ApiResponse<Void> delete(HttpServletRequest request, @PathVariable String id) {
        conversations.delete(user(request), id);
        return ApiResponse.ok(null);
    }

    @DeleteMapping("/v1/conversations") // 清空当前用户全部会话
    public ApiResponse<Map<String, Object>> clear(HttpServletRequest request) {
        long removed = conversations.deleteAll(user(request));
        return ApiResponse.ok(Map.of("removed", removed));
    }

    @PatchMapping("/v1/conversations/{id}") // 重命名会话
    public ApiResponse<Map<String, Object>> rename(HttpServletRequest request, @PathVariable String id,
            @RequestBody(required = false) RenameRequest body) {
        if (body == null || body.title() == null) {
            throw new HttpException(400, 40001, "title不能为空");
        }
        return ApiResponse.ok(conversations.rename(user(request), id, body.title()));
    }

    public record RenameRequest(String title) {} // 只允许改标题

    private static long user(HttpServletRequest request) {
        long userId = UserContext.currentId(request);
        if (UserContext.keyId(request) != null) {
            throw new HttpException(403, 40301, "该认证方式无权管理会话");
        }
        return userId;
    }
}