package com.aice.gateway.ops; // 只读 Git 查询服务
import com.aice.gateway.common.HttpException; // 统一资源与冲突错误
import com.aice.gateway.ingest.IngestPaths; // 复用记忆树根目录
import com.aice.gateway.key.SpaceResolver; // 复用空间白名单
import java.io.IOException; // 处理进程与 IO 错误
import java.nio.charset.StandardCharsets; // Git 输出固定 UTF-8
import java.nio.file.Path; // 依赖安全路径
import java.util.ArrayList; // 组装版本与 diff
import java.util.LinkedHashMap; // 保留可空字段
import java.util.List; // 返回列表
import java.util.Map; // 返回对象
import java.util.concurrent.TimeUnit; // 限制命令时长
import org.springframework.stereotype.Service; // 注册只读服务

@Service // 文档版本与提交查询专用，不负责写操作
public class GitReadService {
    private static final int MAX_OUTPUT = 4 * 1024 * 1024; // 单次命令输出上限
    private final IngestPaths paths;
    private final SpaceResolver spaces;

    public GitReadService(IngestPaths paths, SpaceResolver spaces) {
        this.paths = paths;
        this.spaces = spaces;
    }

    public Map<String, Object> latest() { // 最近一次提交供概览与状态栏
        String format = "%H%x1f%h%x1f%an%x1f%aI%x1f%s";
        Result result = run(List.of("log", "-1", "--format=" + format), true);
        if (result.code() != 0 || result.output().isBlank()) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("hash", null);
            empty.put("shortHash", null);
            empty.put("at", null);
            empty.put("message", "尚未提交");
            return empty;
        }
        String[] parts = result.output().strip().split("\u001f", -1);
        Map<String, Object> commit = new LinkedHashMap<>();
        commit.put("hash", part(parts, 0));
        commit.put("shortHash", part(parts, 1));
        commit.put("author", part(parts, 2));
        commit.put("at", part(parts, 3));
        commit.put("message", part(parts, 4));
        return commit;
    }

    public List<Map<String, Object>> versions(String space, String path, int limit) { // 单个文档的提交历史
        String relative = relative(space, path);
        int count = Math.max(1, Math.min(100, limit));
        Result result = run(List.of("log", "-n", String.valueOf(count), "--format=%H%x1f%h%x1f%an%x1f%aI%x1f%s", "--", relative), true);
        if (result.code() != 0 || result.output().isBlank()) {
            return List.of();
        }
        List<Map<String, Object>> items = new ArrayList<>();
        int version = 0;
        for (String line : result.output().strip().split("\n")) {
            String[] parts = line.split("\u001f", -1);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("version", ++version);
            item.put("commit", part(parts, 0));
            item.put("shortHash", part(parts, 1));
            item.put("author", part(parts, 2));
            item.put("at", part(parts, 3));
            item.put("message", part(parts, 4));
            item.put("current", version == 1);
            items.add(item);
        }
        return items;
    }

    public Map<String, Object> diff(String space, String path, String commit) { // 某次提交相对父提交的文件差异
        String relative = relative(space, path);
        String safe = checkedCommit(commit);
        Result before = run(List.of("show", safe + "^:" + relative), true);
        Result after = run(List.of("show", safe + ":" + relative), true);
        if (after.code() != 0) {
            throw new HttpException(404, 40401, "该版本中不存在此文档");
        }
        String oldText = before.code() == 0 ? before.output() : "";
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("from", before.code() == 0 ? safe + "^" : null);
        result.put("to", safe);
        result.put("before", oldText.lines().toList());
        result.put("after", after.output().lines().toList());
        return result;
    }

    public String revert(String commit) { // 生成补偿提交，不改写历史
        String safe = checkedCommit(commit);
        Result result = run(List.of("revert", "--no-edit", safe), false);
        if (result.code() != 0) {
            throw new HttpException(409, 40901, "回滚失败：存在冲突或提交不可回滚");
        }
        Result head = run(List.of("rev-parse", "--verify", "HEAD"), false);
        return head.code() == 0 ? head.output().strip() : "";
    }

    private String relative(String space, String path) { // 只接受白名单空间与安全 Markdown 路径
        Path target = paths.target(space, path); // 复用现有路径与链接校验
        return paths.root().relativize(target).toString().replace('\\', '/');
    }

    private static String checkedCommit(String commit) { // 只接受 Git 对象编号
        if (commit == null || !commit.matches("[0-9a-f]{4,64}")) {
            throw new HttpException(400, 40000, "提交编号不合法");
        }
        return commit;
    }

    private Result run(List<String> arguments, boolean allowFailure) { // 固定 Git 命令与超时
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(arguments);
        try {
            Process process = new ProcessBuilder(command).directory(paths.root().toFile()).redirectErrorStream(true).start();
            byte[] bytes = process.getInputStream().readNBytes(MAX_OUTPUT + 1);
            boolean finished = process.waitFor(10, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new HttpException(504, 50401, "Git 查询超时");
            }
            if (bytes.length > MAX_OUTPUT) {
                throw new HttpException(413, 41301, "Git 输出超过上限");
            }
            int code = process.exitValue();
            if (code != 0 && !allowFailure) {
                throw new IOException("git failed");
            }
            return new Result(code, new String(bytes, StandardCharsets.UTF_8));
        } catch (IOException error) {
            throw new HttpException(503, 50301, "Git 不可用");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new HttpException(503, 50302, "Git 查询被中断");
        }
    }

    private static String part(String[] parts, int index) {
        return parts.length > index ? parts[index] : "";
    }

    private record Result(int code, String output) {} // 命令退出码与文本输出
}