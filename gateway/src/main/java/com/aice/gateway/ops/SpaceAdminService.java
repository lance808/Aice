package com.aice.gateway.ops; // 声明空间重命名与删除服务

import com.aice.gateway.changelog.ChangeLogService; // 变更审计
import com.aice.gateway.common.HttpException; // 统一业务错误
import com.aice.gateway.index.ReindexService; // 重命名后重建索引
import com.aice.gateway.key.SpaceResolver; // 文件系统与白名单
import java.util.LinkedHashMap; // 稳定响应字段
import java.util.List; // 需要级联更新/删除的表
import java.util.Map; // 返回对象
import org.springframework.jdbc.core.JdbcTemplate; // 参数化 SQL
import org.springframework.stereotype.Service; // 注册服务

@Service // 只处理自动发现空间；配置型空间拒绝
public class SpaceAdminService {
    private static final List<String> TABLES = List.of("doc", "staged_ingest", "conversation", "index_task", "document_meta"); // 带 space 列的业务表
    private final SpaceResolver resolver; // 目录移动与白名单
    private final JdbcTemplate jdbc; // 级联元数据
    private final ChangeLogService changes; // 变更审计
    private final ReindexService reindex; // 索引重建

    public SpaceAdminService(SpaceResolver resolver, JdbcTemplate jdbc, ChangeLogService changes, ReindexService reindex) {
        this.resolver = resolver;
        this.jdbc = jdbc;
        this.changes = changes;
        this.reindex = reindex;
    }

    public Map<String, Object> rename(long userId, String space, String newName) {
        String renamed = resolver.renameSpace(space, newName); // 先移动目录
        try {
            for (String table : TABLES) { // 元数据级联到新编号
                jdbc.update("UPDATE " + table + " SET space=? WHERE space=?", renamed, space);
            } // 表级联结束
            jdbc.update("UPDATE api_key SET space=? WHERE space=?", renamed, space); // 已绑定的工具同步改绑
        } catch (RuntimeException error) {
            try {
                resolver.renameSpace(renamed, space); // 数据库失败时尽量把目录移回
            } catch (RuntimeException ignored) {
                // 回滚失败保留原始错误
            } // 回滚结束
            throw new HttpException(500, 50086, "重命名空间失败，请人工核对目录与数据库");
        } // 级联失败处理结束
        changes.record(userId, "HUMAN", "人工", "重命名空间", space + " → " + renamed, "SUCCESS",
                null, ChangeLogService.TYPE_CONFIG, "空间目录与元数据已级联更新", null);
        try {
            reindex.start(userId, renamed, true); // 异步重建新空间索引
        } catch (RuntimeException ignored) {
            // 索引排队失败不影响重命名结果
        } // 索引异常处理结束
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", renamed);
        result.put("name", renamed);
        result.put("restartRequired", false);
        return result;
    }

    public Map<String, Object> delete(long userId, String space, String confirm) {
        if (space == null || confirm == null || !space.equals(confirm)) {
            throw new HttpException(400, 40001, "确认名称与空间不一致");
        } // 强确认检查结束
        Integer bound = jdbc.queryForObject("SELECT COUNT(*) FROM api_key WHERE space=? AND revoked=0", Integer.class, space);
        if (bound != null && bound > 0) {
            throw new HttpException(409, 40901, "空间仍被工具绑定，请先吊销或改绑相关令牌");
        } // 绑定检查结束
        resolver.deleteEmptySpace(space); // 只删除空目录或仅含 index.md
        for (String table : TABLES) { // 清理该空间的元数据
            jdbc.update("DELETE FROM " + table + " WHERE space=?", space);
        } // 表清理结束
        changes.record(userId, "HUMAN", "人工", "删除空间", space, "SUCCESS",
                null, ChangeLogService.TYPE_CONFIG, "空空间目录与元数据已删除", null);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deleted", true);
        result.put("space", space);
        return result;
    }
}