package com.aice.gateway.ops; // 声明手动 Git 控制服务所在包

import com.aice.gateway.changelog.ChangeLogService; // 记录提交/推送/拉取
import com.aice.gateway.common.HttpException; // 统一业务错误
import com.aice.gateway.ingest.GitExecutor; // 复用仓库互斥锁与排除规则
import com.aice.gateway.ingest.IngestPaths; // 固定授权仓库根目录
import java.io.IOException; // 进程与文件错误
import java.nio.charset.StandardCharsets; // Git 输出固定 UTF-8
import java.nio.file.Files; // 临时输出文件
import java.nio.file.LinkOption; // 不跟随链接判断 Git 目录
import java.nio.file.Path; // 仓库路径
import java.util.ArrayList; // 固定命令参数
import java.util.LinkedHashMap; // 可空字段
import java.util.List; // 变更与提交列表
import java.util.Map; // 返回对象
import java.util.Set; // 冲突状态集合
import java.util.concurrent.TimeUnit; // 命令超时
import org.springframework.stereotype.Service; // 注册服务

@Service // 只执行本类白名单内的固定 Git 子命令
public class GitControlService {
    private static final int MAX_OUTPUT = 4 * 1024 * 1024; // 单次输出上限
    private static final int MAX_FILES = 200; // 状态面板最多返回的变更数
    private static final Set<String> CONFLICTS = Set.of("DD", "AU", "UD", "UA", "DU", "AA", "UU"); // Git 冲突状态
    private final IngestPaths paths; // 唯一授权仓库
    private final GitExecutor git; // 与审批提交共享的仓库锁
    private final ChangeLogService changes; // 审计入口

    public GitControlService(IngestPaths paths, GitExecutor git, ChangeLogService changes) {
        this.paths = paths;
        this.git = git;
        this.changes = changes;
    }

    public Map<String, Object> status() {
        Map<String, Object> result = new LinkedHashMap<>();
        boolean initialized = initialized(); // 前端与提交按钮据此区分空目录与真实仓库
        result.put("initialized", initialized); // 明确仓库是否已存在 .git
        if (!initialized) { // 未初始化仓库不执行任何 Git 子命令
            result.put("branch", "未初始化");
            result.put("upstream", null);
            result.put("remote", null);
            result.put("remotes", List.of());
            result.put("ahead", 0);
            result.put("behind", 0);
            result.put("files", List.of());
            result.put("dirty", false);
            result.put("conflicts", 0);
            result.put("lastCommit", emptyCommit());
            return result;
        } // 结束未初始化分支
        String branch = text(run(List.of("symbolic-ref", "--short", "HEAD"), 15)); // 未出生分支也能读到计划名
        if (branch.isBlank()) {
            branch = text(run(List.of("rev-parse", "--abbrev-ref", "HEAD"), 15)); // 兼容分离头状态
        }
        if (branch.isBlank() || "HEAD".equals(branch)) {
            branch = "未初始化";
        }
        result.put("branch", branch);
        String upstream = null;
        Result upstreamResult = run(List.of("rev-parse", "--abbrev-ref", "@{u}"), 15);
        if (upstreamResult.code() == 0 && !upstreamResult.output().isBlank()) {
            upstream = upstreamResult.output().strip();
        }
        result.put("upstream", upstream);
        String remote = null;
        Result remoteResult = run(List.of("remote", "get-url", "origin"), 15);
        if (remoteResult.code() == 0 && !remoteResult.output().isBlank()) {
            remote = sanitize(remoteResult.output().strip()); // 去掉 URL 中的凭据
        }
        List<Map<String, Object>> remoteItems = remoteList();
        if (remote == null && !remoteItems.isEmpty()) { // 没有 origin 时用第一个远程展示
            remote = String.valueOf(remoteItems.get(0).get("url"));
        }
        result.put("remote", remote);
        result.put("remotes", remoteItems);
        int ahead = 0;
        int behind = 0;
        if (upstream != null) {
            Result counts = run(List.of("rev-list", "--left-right", "--count", "@{u}...HEAD"), 15);
            if (counts.code() == 0) {
                String[] parts = counts.output().strip().split("\\s+");
                if (parts.length == 2) {
                    behind = number(parts[0]);
                    ahead = number(parts[1]);
                }
            }
        }
        result.put("ahead", ahead);
        result.put("behind", behind);
        List<Map<String, Object>> files = new ArrayList<>();
        int conflicts = 0;
        Result porcelain = run(List.of("status", "--porcelain=v1", "-z", "--untracked-files=all", "--ignore-submodules=none"), 20);
        String raw = porcelain.output();
        int index = 0;
        while (index < raw.length() && files.size() < MAX_FILES) {
            int split = raw.indexOf('\0', index);
            if (split < 0) {
                split = raw.length();
            }
            String entry = raw.substring(index, split);
            index = split + 1;
            if (entry.length() < 4) {
                continue;
            }
            String state = entry.substring(0, 2);
            String path = entry.substring(3);
            if (state.startsWith("R") || state.startsWith("C")) { // 重命名/复制记录附带原路径
                int original = raw.indexOf('\0', index);
                if (original >= 0) {
                    index = original + 1;
                }
            }
            if (CONFLICTS.contains(state)) {
                conflicts++;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("status", state.trim().isEmpty() ? "??" : state);
            item.put("path", path);
            files.add(item);
        }
        result.put("files", files);
        result.put("dirty", !files.isEmpty());
        result.put("conflicts", conflicts);
        result.put("lastCommit", lastCommit());
        return result;
    }

    public Map<String, Object> initRepository(long userId) { // 只初始化声明目录，不接受任意路径
        Path root = paths.root(); // 固定唯一授权目录
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(root)) { // 拒绝链接与非目录
            throw new HttpException(400, 40001, "记忆树目录不可用"); // 不泄露真实路径
        }
        if (initialized()) { // 已有普通仓库时保持幂等拒绝
            throw new HttpException(409, 40901, "记忆树已是 Git 仓库");
        }
        if (Files.exists(root.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) { // 非普通 .git 需要人工处理
            throw new HttpException(409, 40901, "记忆树已有 .git，但无法识别为普通仓库");
        }
        Path temporary = temporaryDirectory(); // 初始化前 .git 尚不存在，输出不能放在其中
        try {
            Files.createDirectories(temporary); // 与应用其余临时文件共用运行时目录
            Result init = run(List.of("init", "--initial-branch=main"), 60, temporary); // 固定初始分支 main
            if (init.code() != 0) {
                throw new HttpException(500, 50000, "初始化 Git 仓库失败");
            }
            git.prepareForCommit(); // 补齐 pending/conflicts/.index 的本地忽略规则
        } catch (IOException error) { // 文件系统失败与其他 Git 失败区分
            throw new HttpException(503, 50301, "初始化 Git 仓库失败，文件系统不可用");
        }
        changes.record(userId, "HUMAN", "人工", "初始化 Git 仓库", "记忆树", "SUCCESS", null,
                ChangeLogService.TYPE_CONFIG, "git init 与本地忽略规则", null);
        return status();
    }

    private boolean initialized() { // 与仓库锁使用同一普通仓库判定
        Path directory = paths.root().resolve(".git");
        try {
            return Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(directory)
                    && directory.toRealPath().equals(directory.toAbsolutePath().normalize());
        } catch (IOException error) {
            return false; // 无法验证时按未初始化处理，避免误执行 Git 命令
        }
    }

    private Path temporaryDirectory() { // 初始化命令的输出放在仓库外的运行时临时目录
        Path parent = paths.root().getParent();
        return (parent == null ? paths.root() : parent).resolve("runtime/tmp");
    }

    private static Map<String, Object> emptyCommit() { // 未初始化时保持与正常状态相同的字段结构
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("hash", null);
        item.put("shortHash", null);
        item.put("author", null);
        item.put("at", null);
        item.put("message", "尚未提交");
        return item;
    }

    public List<Map<String, Object>> log(int limit) {
        int safe = Math.max(1, Math.min(20, limit));
        Result result = run(List.of("log", "-n", String.valueOf(safe), "--format=%H%x1f%h%x1f%an%x1f%aI%x1f%s"), 15);
        List<Map<String, Object>> items = new ArrayList<>();
        if (result.code() != 0 || result.output().isBlank()) {
            return items;
        }
        for (String line : result.output().strip().split("\n")) {
            String[] parts = line.split("\u001f", -1);
            if (parts.length < 5) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("hash", parts[0]);
            item.put("shortHash", parts[1]);
            item.put("author", parts[2]);
            item.put("at", parts[3]);
            item.put("message", parts[4]);
            items.add(item);
        }
        return items;
    }

    public Map<String, Object> commit(long userId, String message) {
        String text = message == null ? "" : message.strip();
        if (text.isEmpty() || text.length() > 200) {
            throw new HttpException(400, 40001, "提交说明必填且最多 200 字");
        }
        try (GitExecutor.Lease lease = git.lock()) { // 与审批提交串行
            git.prepareForCommit(); // 补齐内部目录排除
            Result state = run(List.of("status", "--porcelain=v1", "-z", "--untracked-files=all", "--ignore-submodules=none"), 20);
            if (state.output().isEmpty()) {
                throw new HttpException(409, 40900, "没有需要提交的变更");
            }
            Result add = run(List.of("add", "-A", "--"), 30);
            if (add.code() != 0) {
                throw new HttpException(409, 40900, "暂存变更失败，请检查 Git 钩子或文件状态");
            }
            List<String> arguments = new ArrayList<>();
            if (run(List.of("config", "--local", "--get", "user.name"), 10).code() != 0
                    || run(List.of("config", "--local", "--get", "user.email"), 10).code() != 0) {
                arguments.addAll(List.of("-c", "user.name=Aice", "-c", "user.email=aice@localhost")); // 不写全局配置
            }
            arguments.addAll(List.of("commit", "-m", text));
            Result commit = run(arguments, 60);
            if (commit.code() != 0) {
                throw new HttpException(409, 40900, "提交失败：" + reason(commit.output()));
            }
            String hash = text(run(List.of("rev-parse", "HEAD"), 15));
            changes.record(userId, "HUMAN", "人工", "Git 提交", "记忆树", "SUCCESS", hash,
                    ChangeLogService.TYPE_CONFIG, "手动提交文档变更", null);
            Map<String, Object> result = status();
            result.put("commit", hash);
            return result;
        } catch (IOException error) {
            throw new HttpException(409, 40900, "仓库正忙或不可用，请稍后重试");
        }
    }

    public Map<String, Object> push(long userId) {
        try (GitExecutor.Lease lease = git.lock()) { // 与审批提交串行
            pushLocked(userId, "手动推送到远程");
            return status();
        } catch (IOException error) {
            throw new HttpException(409, 40900, "仓库正忙或不可用，请稍后重试");
        }
    }

    private void pushLocked(long userId, String detail) { // 调用方必须已持有仓库锁
        Map<String, Object> current = status();
        if (current.get("upstream") == null) {
            throw new HttpException(409, 40900, "当前分支没有 upstream，请先在终端配置远程跟踪分支");
        }
        Result push = run(List.of("push"), 60);
        if (push.code() != 0) {
            changes.record(userId, "HUMAN", "人工", "Git 推送", "记忆树", "FAIL",
                    null, ChangeLogService.TYPE_CONFIG, reason(push.output()), null);
            String output = push.output().toLowerCase(java.util.Locale.ROOT);
            if (output.contains("rejected") || output.contains("non-fast-forward") || output.contains("fetch first")) {
                throw new HttpException(409, 40900, "推送被拒绝：远程有更新的提交，请先拉取");
            }
            throw new HttpException(502, 50200, "推送失败，请检查远程地址与凭据");
        }
        changes.record(userId, "HUMAN", "人工", "Git 推送", "记忆树", "SUCCESS",
                null, ChangeLogService.TYPE_CONFIG, detail == null ? "手动推送到远程" : detail, null);
    }

    public AutoPush pushAfterCommit(long userId, String detail) { // 自动提交成功后尽力同步云端；推送失败不回滚已经生效的本地删除
        try (GitExecutor.Lease lease = git.lock()) {
            try {
                if (status().get("upstream") == null) {
                    return new AutoPush(false, "NO_UPSTREAM", "未配置远程 upstream，仅保存在本地");
                }
                pushLocked(userId, detail);
                return new AutoPush(true, "PUSHED", "已同步到远程");
            } catch (HttpException error) {
                return new AutoPush(false, "FAILED", error.getMessage());
            }
        } catch (IOException error) {
            return new AutoPush(false, "FAILED", "仓库正忙或不可用，稍后可在 Git 同步中手动推送");
        }
    }

    public record AutoPush(boolean pushed, String status, String message) {} // 自动推送结果：PUSHED/NO_UPSTREAM/FAILED

    public Map<String, Object> pull(long userId) {
        try (GitExecutor.Lease lease = git.lock()) { // 与审批提交串行
            Result state = run(List.of("status", "--porcelain=v1", "-z", "--untracked-files=all", "--ignore-submodules=none"), 20);
            if (!state.output().isEmpty()) {
                throw new HttpException(409, 40900, "工作区有未提交变更，请先提交或清理后再拉取");
            }
            String before = text(run(List.of("rev-parse", "--verify", "HEAD"), 15)); // 记录快进前提交以报告实际拉取数量
            Result pull = run(List.of("pull", "--ff-only"), 60);
            if (pull.code() != 0) {
                changes.record(userId, "HUMAN", "人工", "Git 拉取", "记忆树", "FAIL",
                        null, ChangeLogService.TYPE_CONFIG, reason(pull.output()), null);
                throw new HttpException(409, 40900, "无法快进合并，请人工处理分支差异");
            }
            changes.record(userId, "HUMAN", "人工", "Git 拉取", "记忆树", "SUCCESS",
                    null, ChangeLogService.TYPE_CONFIG, "手动拉取远程快进", null);
            Map<String, Object> result = status();
            String after = text(run(List.of("rev-parse", "--verify", "HEAD"), 15));
            int pulled = !before.isBlank() && !before.equals(after)
                    ? number(text(run(List.of("rev-list", "--count", before + ".." + after), 15))) : 0; // 本地已领先或已是最新时为 0
            result.put("pulled", pulled); // 前端据此区分“已快进”与“已是最新”
            return result;
        } catch (IOException error) {
            throw new HttpException(409, 40900, "仓库正忙或不可用，请稍后重试");
        }
    }

    public Map<String, Object> remoteStatus() {
        return status(); // 状态里已包含全部远程与 upstream/ahead/behind
    }

    public Map<String, Object> addRemote(long userId, String name, String url) {
        String safeName = validRemoteName(name);
        String safeUrl = validRemoteUrl(url);
        try (GitExecutor.Lease lease = git.lock()) {
            if (run(List.of("remote", "get-url", safeName), 15).code() == 0) {
                throw new HttpException(409, 40901, "远程名称已存在");
            }
            Result add = run(List.of("remote", "add", safeName, safeUrl), 30);
            if (add.code() != 0) {
                throw new HttpException(400, 40001, "无法添加远程：" + reason(add.output()));
            }
            changes.record(userId, "HUMAN", "人工", "配置 Git 远程", safeName, "SUCCESS", null,
                    ChangeLogService.TYPE_CONFIG, "添加远程", null);
            return status();
        } catch (IOException error) {
            throw new HttpException(409, 40900, "仓库正忙或不可用，请稍后重试");
        }
    }

    public Map<String, Object> updateRemote(long userId, String name, String url) {
        String safeName = validRemoteName(name);
        String safeUrl = validRemoteUrl(url);
        try (GitExecutor.Lease lease = git.lock()) {
            if (run(List.of("remote", "get-url", safeName), 15).code() != 0) {
                throw new HttpException(404, 40401, "远程不存在");
            }
            Result update = run(List.of("remote", "set-url", safeName, safeUrl), 30);
            if (update.code() != 0) {
                throw new HttpException(400, 40001, "无法修改远程地址：" + reason(update.output()));
            }
            changes.record(userId, "HUMAN", "人工", "配置 Git 远程", safeName, "SUCCESS", null,
                    ChangeLogService.TYPE_CONFIG, "修改远程地址", null);
            return status();
        } catch (IOException error) {
            throw new HttpException(409, 40900, "仓库正忙或不可用，请稍后重试");
        }
    }

    public Map<String, Object> deleteRemote(long userId, String name) {
        String safeName = validRemoteName(name);
        try (GitExecutor.Lease lease = git.lock()) {
            if (run(List.of("remote", "get-url", safeName), 15).code() != 0) {
                throw new HttpException(404, 40401, "远程不存在");
            }
            Result remove = run(List.of("remote", "remove", safeName), 30);
            if (remove.code() != 0) {
                throw new HttpException(409, 40900, "无法删除远程：" + reason(remove.output()));
            }
            changes.record(userId, "HUMAN", "人工", "配置 Git 远程", safeName, "SUCCESS", null,
                    ChangeLogService.TYPE_CONFIG, "删除远程", null);
            return status();
        } catch (IOException error) {
            throw new HttpException(409, 40900, "仓库正忙或不可用，请稍后重试");
        }
    }

    public Map<String, Object> testRemote(String name) {
        String safeName = validRemoteName(name);
        if (run(List.of("remote", "get-url", safeName), 15).code() != 0) {
            throw new HttpException(404, 40401, "远程不存在");
        }
        long started = System.nanoTime();
        Result result = run(List.of("ls-remote", "--heads", safeName), 30);
        boolean ok = result.code() == 0;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", ok);
        payload.put("latencyMs", java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        payload.put("message", ok ? "连接正常" : "连接失败：" + reason(result.output()));
        return payload;
    }

    public Map<String, Object> setUpstream(long userId, String name, String branch) {
        String safeName = validRemoteName(name);
        if (run(List.of("remote", "get-url", safeName), 15).code() != 0) {
            throw new HttpException(404, 40401, "远程不存在");
        }
        String current = text(run(List.of("rev-parse", "--abbrev-ref", "HEAD"), 15));
        String target = branch == null || branch.isBlank() ? current : branch.strip();
        if (target.isBlank() || "HEAD".equals(target) || !target.matches("[A-Za-z0-9][A-Za-z0-9._/-]{0,199}")) {
            throw new HttpException(400, 40001, "分支名不合法");
        }
        Result fetch = run(List.of("fetch", safeName), 60);
        if (fetch.code() != 0) {
            throw new HttpException(409, 40900, "拉取远程失败，请先检查远程地址与凭据");
        }
        Result set = run(List.of("branch", "--set-upstream-to=" + safeName + "/" + target, target), 30);
        if (set.code() != 0) {
            throw new HttpException(409, 40900, "远程不存在分支 " + target + "，请先推送该分支");
        }
        changes.record(userId, "HUMAN", "人工", "设置 Git 上游", safeName + "/" + target, "SUCCESS", null,
                ChangeLogService.TYPE_CONFIG, "设置当前分支 upstream", null);
        return status();
    }

    private List<Map<String, Object>> remoteList() {
        List<Map<String, Object>> items = new ArrayList<>();
        Result names = run(List.of("remote"), 15);
        if (names.code() != 0) {
            return items;
        }
        for (String line : names.output().strip().split("\\R")) {
            String name = line.strip();
            if (name.isEmpty()) {
                continue;
            }
            Result url = run(List.of("remote", "get-url", name), 15);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", name);
            item.put("url", url.code() == 0 ? sanitize(url.output().strip()) : "");
            item.put("current", "origin".equals(name));
            items.add(item);
        }
        return items;
    }

    private static String validRemoteName(String name) {
        String value = name == null ? "" : name.strip();
        if (!value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}")) {
            throw new HttpException(400, 40001, "远程名称只能包含字母、数字、点、下划线和短横线");
        }
        return value;
    }

    private static String validRemoteUrl(String url) {
        String value = url == null ? "" : url.strip();
        if (value.isEmpty() || value.length() > 500 || value.startsWith("-")
                || value.chars().anyMatch(ch -> ch < 32 || ch == 127)) {
            throw new HttpException(400, 40001, "远程地址不能为空、不能以 - 开头，且不能包含控制字符");
        }
        if (value.contains("://")) {
            java.net.URI uri;
            try {
                uri = java.net.URI.create(value);
            } catch (IllegalArgumentException error) {
                throw new HttpException(400, 40001, "远程地址格式不合法");
            }
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
            if (!List.of("http", "https", "ssh", "git", "file").contains(scheme)) {
                throw new HttpException(400, 40001, "远程地址只支持 http、https、ssh、git 或 file");
            }
            String userInfo = uri.getRawUserInfo();
            if (userInfo != null && !(scheme.equals("ssh") && !userInfo.contains(":"))) {
                throw new HttpException(400, 40001, "远程地址不能内嵌用户名或密码，请使用系统 Git 凭据管理器");
            }
            if (!scheme.equals("file") && (uri.getHost() == null || uri.getHost().isBlank())) {
                throw new HttpException(400, 40001, "远程地址缺少主机名");
            }
            return value;
        }
        if (value.matches("^[A-Za-z0-9._-]+@[A-Za-z0-9._-]+:.+$")) { // ssh 的 user@host:path 形式
            return value;
        }
        if (value.matches("^[A-Za-z]:[\\\\/].+") || value.startsWith("/")) { // 本地仓库绝对路径
            return value;
        }
        throw new HttpException(400, 40001, "远程地址必须是 https、ssh 地址或本地仓库路径");
    }

    private Map<String, Object> lastCommit() {
        Map<String, Object> item = new LinkedHashMap<>();
        Result result = run(List.of("log", "-1", "--format=%H%x1f%h%x1f%an%x1f%aI%x1f%s"), 15);
        if (result.code() != 0 || result.output().isBlank()) {
            item.put("hash", null);
            item.put("shortHash", null);
            item.put("at", null);
            item.put("message", "尚未提交");
            return item;
        }
        String[] parts = result.output().strip().split("\u001f", -1);
        item.put("hash", part(parts, 0));
        item.put("shortHash", part(parts, 1));
        item.put("author", part(parts, 2));
        item.put("at", part(parts, 3));
        item.put("message", part(parts, 4));
        return item;
    }

    private Result run(List<String> arguments, int timeoutSeconds) {
        return run(arguments, timeoutSeconds, paths.root().resolve(".git")); // 常规命令复用仓库内部临时目录
    }

    private Result run(List<String> arguments, int timeoutSeconds, Path temporaryDirectory) {
        List<String> command = new ArrayList<>(List.of("git", "-C", paths.root().toString(),
                "-c", "core.quotePath=false", "-c", "core.autocrlf=false")); // 固定仓库与输出编码
        command.addAll(arguments); // 只追加本类固定子命令
        Path output = null;
        Process process = null;
        try {
            output = Files.createTempFile(temporaryDirectory, "aice-gitctl-", ".out"); // 初始化时仓库目录尚不存在
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
            builder.environment().keySet().removeIf(name -> name.startsWith("GIT_")); // 不接受外部 Git 环境注入
            builder.environment().put("GIT_TERMINAL_PROMPT", "0"); // 禁止交互式认证
            process = builder.start();
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
                // 固定命令无需标准输入
            }
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new HttpException(504, 50401, "Git 操作超时");
            }
            if (Files.size(output) > MAX_OUTPUT) {
                throw new HttpException(413, 41301, "Git 输出超过上限");
            }
            return new Result(process.exitValue(), Files.readString(output, StandardCharsets.UTF_8));
        } catch (IOException error) {
            throw new HttpException(503, 50301, "Git 不可用");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new HttpException(503, 50302, "Git 操作被中断");
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
            if (output != null) {
                try {
                    Files.deleteIfExists(output);
                } catch (IOException ignored) {
                    // 临时文件清理失败不影响业务结果
                }
            }
        }
    }

    private static String reason(String output) {
        if (output == null) {
            return "未知原因";
        }
        String[] lines = output.strip().split("\\R");
        String last = "";
        for (String line : lines) {
            String value = line.strip();
            if (!value.isEmpty() && !value.startsWith("To ") && !value.startsWith("remote:")) {
                last = value;
            }
        }
        String safe = sanitize(last);
        return safe.length() > 200 ? safe.substring(0, 200) : (safe.isEmpty() ? "未知原因" : safe);
    }

    private static String sanitize(String value) {
        return value == null ? "" : value.replaceAll("://[^/@\\s]+@", "://"); // 移除 URL 中的用户名与令牌
    }

    private static String text(Result result) {
        return result.code() == 0 ? result.output().strip() : "";
    }

    private static int number(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException error) {
            return 0;
        }
    }

    private static String part(String[] parts, int index) {
        return parts.length > index ? parts[index] : "";
    }

    private record Result(int code, String output) {
    }
}
