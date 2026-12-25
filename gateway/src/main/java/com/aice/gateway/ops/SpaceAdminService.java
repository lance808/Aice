package com.aice.gateway.ops; // 声明空间重命名与删除服务

import com.aice.gateway.changelog.ChangeLogService; // 变更审计
import com.aice.gateway.common.HttpException; // 统一业务错误
import com.aice.gateway.ingest.GitExecutor; // 空间目录删除后提交 Git
import com.aice.gateway.ingest.IngestPaths; // 仓库根目录
import com.aice.gateway.index.ReindexService; // 重命名后重建索引
import com.aice.gateway.key.SpaceResolver; // 文件系统与白名单
import java.io.IOException; // 目录与 Git 失败
import java.nio.charset.StandardCharsets; // 恢复索引原文
import java.nio.file.Files; // 检查目录与恢复现场
import java.nio.file.LinkOption; // 不跟随链接
import java.nio.file.Path; // 目录路径
import java.nio.file.StandardOpenOption; // 写回文件
import java.util.LinkedHashMap; // 稳定响应字段
import java.util.List; // 需要级联更新/删除的表
import java.util.Map; // 返回对象
import java.util.UUID; // 空间删除提交标识
import org.springframework.jdbc.core.JdbcTemplate; // 参数化 SQL
import org.springframework.stereotype.Service; // 注册服务

@Service // 只处理自动发现空间；配置型空间拒绝
public class SpaceAdminService {
    private static final List<String> TABLES = List.of("doc", "staged_ingest", "conversation", "index_task", "document_meta"); // 带 space 列的业务表
    private final SpaceResolver resolver; // 目录移动与白名单
    private final JdbcTemplate jdbc; // 级联元数据
    private final ChangeLogService changes; // 变更审计
    private final ReindexService reindex; // 索引重建
    private final DirectoryIndexService directoryIndex; // 重命名后刷新根索引
    private final GitExecutor git; // 空间删除与 Git 提交串行
    private final GitControlService gitControl; // 空间删除提交后自动推送云端
    private final IngestPaths paths; // 仅用于确认记忆树仓库根目录

    public SpaceAdminService(SpaceResolver resolver, JdbcTemplate jdbc, ChangeLogService changes, ReindexService reindex,
            DirectoryIndexService directoryIndex, GitExecutor git, GitControlService gitControl, IngestPaths paths) {
        this.resolver = resolver;
        this.jdbc = jdbc;
        this.changes = changes;
        this.reindex = reindex;
        this.directoryIndex = directoryIndex;
        this.git = git; // 复用仓库互斥锁
        this.gitControl = gitControl; // 复用推送实现
        this.paths = paths; // 确认仓库是否已初始化
    }

    public Map<String, Object> rename(long userId, String space, String newName) {
        String renamed = resolver.renameSpace(space, newName); // 先移动目录
        try {
            for (String table : TABLES) { // 元数据级联到新编号
                jdbc.update("UPDATE " + table + " SET space=? WHERE space=?", renamed, space);
            } // 表级联结束
            jdbc.update("UPDATE api_key SET space=? WHERE space=?", renamed, space); // 已绑定的工具同步改绑
            jdbc.update("UPDATE api_key_space SET space=? WHERE space=?", renamed, space); // 按空间允许列表随逻辑编号迁移
        } catch (RuntimeException error) {
            try {
                resolver.renameSpace(renamed, space); // 数据库失败时尽量把目录移回
            } catch (RuntimeException ignored) {
                // 回滚失败保留原始错误
            } // 回滚结束
            throw new HttpException(500, 50086, "重命名空间失败，请人工核对目录与数据库");
        } // 级联失败处理结束
        directoryIndex.refreshCascade(renamed, ""); // 自动索引的根标题随展示名刷新，手写索引保持不动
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
        Path directory = null; // 待删除的空间目录
        try {
            directory = resolver.resolve(space); // 先取得目录以便删除失败时恢复与提交
        } catch (RuntimeException ignored) {
            // 未知空间仍由 deleteEmptySpace 给出统一的权限延迟错误
        } // 目录解析结束
        Path index = directory == null ? null : directory.resolve("index.md"); // 空间只允许含该索引
        Path gitDirectory = paths.root().resolve(".git");
        boolean repository = Files.isDirectory(gitDirectory, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(gitDirectory); // 仅普通仓库参与提交
        String originalIndex = null; // 失败恢复原文
        boolean indexExisted = false; // 删除前是否存在 index.md
        String head = null; // 失败时撤销暂存
        String commit = null; // 成功后的删除提交
        GitExecutor.Lease lease = null; // 与审批提交串行
        try {
            if (index != null && Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS)) {
                indexExisted = true;
                originalIndex = Files.readString(index, StandardCharsets.UTF_8);
            }
            if (repository) { // 未初始化 Git 的记忆树仍允许删除空间
                lease = git.lock();
                git.checkTarget(index != null ? index : directory); // 目标有未提交删除或冲突时先拒绝
                head = git.head();
            }
            resolver.deleteEmptySpace(space); // 只删除空目录或仅含 index.md
            if (repository && head != null && index != null && indexExisted && git.isTracked(index)) {
                commit = git.commitPaths(List.of(index), "delete-space-" + UUID.randomUUID().toString().substring(0, 12)); // 空间删除形成一个 Git 提交
            }
            if (lease != null) { // 推送前释放仓库锁；释放失败不影响已生效结果
                try {
                    lease.close();
                } catch (IOException ignored) {
                    // 继续后续元数据清理
                }
                lease = null;
            }
        } catch (IOException | RuntimeException error) {
            if (commit != null) { // 提交已经生效时不得恢复文件
                throw new HttpException(500, 50086, "空间已删除并提交，但元数据清理失败，请人工核对目录与数据库");
            }
            try {
                if (directory != null) {
                    Files.createDirectories(directory); // 目录删除失败时恢复空目录
                    if (indexExisted && originalIndex != null && !Files.exists(index, LinkOption.NOFOLLOW_LINKS)) {
                        Files.writeString(index, originalIndex, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE); // 恢复索引原文
                    }
                }
            } catch (IOException ignored) {
                // 恢复失败保持原始错误
            }
            if (lease != null && head != null && index != null && indexExisted) {
                try {
                    git.unstagePaths(List.of(index), head); // 只撤销本次删除的暂存
                } catch (IOException ignored) {
                    // 尽力恢复索引
                }
            }
            if (error instanceof HttpException http) {
                throw http; // 参数、权限、非空与仓库忙等业务错误保持原始语义
            }
            throw new HttpException(500, 50085, "删除空间失败，请检查记忆树目录与 Git 权限");
        } finally {
            if (lease != null) {
                try {
                    lease.close();
                } catch (IOException ignored) {
                    // 不掩盖原始结果
                }
            }
        }
        for (String table : TABLES) { // 清理该空间的元数据
            jdbc.update("DELETE FROM " + table + " WHERE space=?", space);
        } // 表清理结束
        jdbc.update("DELETE FROM api_key_space WHERE space=?", space); // 清掉历史授权，避免同名新空间继承权限
        changes.record(userId, "HUMAN", "人工", "删除空间", space, "SUCCESS",
                null, ChangeLogService.TYPE_CONFIG, "空空间目录与元数据已删除", null);
        GitControlService.AutoPush sync = commit == null ? null : gitControl.pushAfterCommit(userId, "删除空间后自动同步云端"); // 推送失败不回滚已生效的空间删除
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deleted", true);
        result.put("space", space);
        result.put("commitHash", commit);
        result.put("pushed", sync != null && sync.pushed());
        result.put("syncStatus", sync != null ? sync.status() : (repository ? "NO_CHANGES" : "LOCAL_ONLY"));
        result.put("syncMessage", sync != null ? sync.message() : (repository ? "该空间未纳入 Git 版本控制，仅删除本地目录" : "记忆树未初始化 Git 仓库，仅删除本地目录"));
        return result;
    }

}
