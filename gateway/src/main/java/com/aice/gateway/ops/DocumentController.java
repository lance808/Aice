package com.aice.gateway.ops; // 文档中心接口
import com.aice.gateway.auth.UserContext; // 当前用户
import com.aice.gateway.common.ApiResponse; // 统一响应
import com.aice.gateway.common.HttpException; // 管理接口拒绝 Key
import jakarta.servlet.http.HttpServletRequest; // 请求身份
import java.util.List; // 返回版本列表
import java.util.Map; // 返回对象
import org.springframework.web.bind.annotation.DeleteMapping; // 取消收藏
import org.springframework.web.bind.annotation.GetMapping; // 查询
import org.springframework.web.bind.annotation.PathVariable; // 文档编号
import org.springframework.web.bind.annotation.PostMapping; // 收藏/重建/导入
import org.springframework.web.bind.annotation.RequestBody; // 请求体
import org.springframework.web.bind.annotation.RequestParam; // 查询参数
import org.springframework.web.bind.annotation.RestController; // 控制器

@RestController // 文档中心仅允许 JWT
public class DocumentController {
    private final DocumentCatalogService documents;
    private final GitReadService git;

    public DocumentController(DocumentCatalogService documents, GitReadService git) {
        this.documents = documents;
        this.git = git;
    }

    @GetMapping("/v1/documents") // 列表：搜索/空间/目录/状态/收藏/排序/分页
    public ApiResponse<Map<String, Object>> list(HttpServletRequest request,
            @RequestParam(defaultValue = "all") String space,
            @RequestParam(defaultValue = "all") String folder,
            @RequestParam(defaultValue = "all") String status,
            @RequestParam(defaultValue = "false") boolean fav,
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "updated") String sort,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "false") boolean includeIndex) {
        return ApiResponse.ok(documents.list(user(request), space, folder, status, fav, q, sort, page, size, includeIndex));
    }

    @GetMapping("/v1/documents/stats") // 总数与索引状态
    public ApiResponse<Map<String, Object>> stats(HttpServletRequest request,
            @RequestParam(defaultValue = "all") String space) {
        return ApiResponse.ok(documents.stats(user(request), space));
    }

    @GetMapping("/v1/documents/{id}") // 元数据
    public ApiResponse<Map<String, Object>> get(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.ok(documents.get(user(request), id));
    }

    @GetMapping("/v1/documents/{id}/versions") // Git 版本历史
    public ApiResponse<List<Map<String, Object>>> versions(HttpServletRequest request, @PathVariable String id,
            @RequestParam(defaultValue = "20") int limit) {
        Map<String, Object> document = documents.get(user(request), id);
        return ApiResponse.ok(git.versions(String.valueOf(document.get("space")), String.valueOf(document.get("path")), limit));
    }

    @GetMapping("/v1/documents/{id}/diff") // 版本差异（父提交到指定提交）
    public ApiResponse<Map<String, Object>> diff(HttpServletRequest request, @PathVariable String id,
            @RequestParam String commit) {
        Map<String, Object> document = documents.get(user(request), id);
        return ApiResponse.ok(git.diff(String.valueOf(document.get("space")), String.valueOf(document.get("path")), commit));
    }

    @PostMapping("/v1/documents/{id}/favorite") // 收藏
    public ApiResponse<Map<String, Object>> favorite(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.ok(documents.favorite(user(request), id, true));
    }

    @DeleteMapping("/v1/documents/{id}/favorite") // 取消收藏
    public ApiResponse<Map<String, Object>> unfavorite(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.ok(documents.favorite(user(request), id, false));
    }

    @PostMapping("/v1/documents/{id}/reindex") // 单文档重建（当前以空间增量实现）
    public ApiResponse<Map<String, Object>> reindex(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.ok(documents.reindexOne(user(request), id));
    }

    @DeleteMapping("/v1/documents/{id}") // 人工直接删除文档
    public ApiResponse<Map<String, Object>> delete(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.ok(documents.deleteDirect(user(request), id));
    }

    @PostMapping("/v1/documents/import") // 人工直接导入：写文件、提交 Git、排队索引
    public ApiResponse<Map<String, Object>> importDirect(HttpServletRequest request,
            @RequestBody(required = false) ImportRequest body) {
        if (body == null || body.space() == null || body.space().isBlank() || body.path() == null || body.path().isBlank()) {
            throw new HttpException(400, 40001, "space与path必填");
        }
        return ApiResponse.ok(documents.importDirect(user(request), body.space(), body.path(), body.content(), body.message()));
    }

    public record ImportRequest(String space, String path, String content, String message) {} // 直接导入请求

    private static long user(HttpServletRequest request) {
        long userId = UserContext.currentId(request);
        if (UserContext.keyId(request) != null) {
            throw new HttpException(403, 40301, "该认证方式无权管理文档");
        }
        return userId;
    }
}