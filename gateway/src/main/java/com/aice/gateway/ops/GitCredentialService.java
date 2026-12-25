package com.aice.gateway.ops; // 声明推送凭据与 SSH 密钥服务所在包

import com.aice.gateway.changelog.ChangeLogService; // 记录只含动作与远程名的审计
import com.aice.gateway.common.HttpException; // 统一业务错误
import com.aice.gateway.ingest.IngestPaths; // 唯一授权仓库根目录
import java.io.IOException; // 进程与文件错误
import java.io.OutputStream; // 凭据通过标准输入一次性交给系统助手
import java.nio.charset.StandardCharsets; // 固定 UTF-8 编码
import java.nio.file.Files; // 读取公钥与检查密钥文件
import java.nio.file.LinkOption; // 不跟随链接判断文件
import java.nio.file.Path; // 密钥与仓库路径
import java.util.ArrayList; // 组合固定命令参数
import java.util.LinkedHashMap; // 有序响应字段
import java.util.List; // 命令参数列表
import java.util.Locale; // 协议名小写比较
import java.util.Map; // 返回对象
import java.util.concurrent.TimeUnit; // 命令超时
import org.slf4j.Logger; // 记录不含凭据的命令故障
import org.slf4j.LoggerFactory; // 建立固定日志句柄
import org.springframework.beans.factory.annotation.Value; // 可配置密钥目录
import org.springframework.stereotype.Service; // 注册服务

@Service // 凭据只一次性转交系统 Git 助手，Aice 不保存明文
public class GitCredentialService {
    private static final Logger LOG = LoggerFactory.getLogger(GitCredentialService.class); // 日志不包含密码与命令输入
    private static final int MAX_OUTPUT = 64 * 1024; // 单次命令输出上限
    private final IngestPaths paths; // 固定唯一授权仓库
    private final ChangeLogService changes; // 审计入口
    private final String sshDirectory; // 可配置的密钥目录，便于测试隔离

    public GitCredentialService(IngestPaths paths, ChangeLogService changes,
            @Value("${aice.git.ssh-dir:}") String sshDirectory) { // 注入仓库与可空密钥目录
        this.paths = paths;
        this.changes = changes;
        this.sshDirectory = sshDirectory;
    }

    public Map<String, Object> status() { // 只返回助手名称与密钥状态，不回显任何隐私值
        Map<String, Object> https = new LinkedHashMap<>();
        String helper = config("credential.helper");
        https.put("helper", helper.isBlank() ? null : helper); // 未配置时明确返回 null
        https.putAll(savedHttps()); // 只读探测已保存凭据的用户名与是否存在，密码永不进入响应
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("https", https);
        result.put("ssh", sshStatus());
        return result;
    }

    private Map<String, Object> savedHttps() { // 通过 git credential fill 读取系统凭据管理器中的登录名，只保留 username 与是否存在密码
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("saved", false);
        info.put("host", null);
        info.put("username", null);
        if (config("credential.helper").isBlank()) {
            return info;
        }
        String url = remoteUrl("origin"); // 页面固定为 origin 保存 HTTPS 凭据
        String host = httpsHost(url);
        if (host == null) {
            return info; // 无远程、SSH 或本地路径远程无需探测
        }
        info.put("host", host);
        try {
            String input = "protocol=" + protocolOf(url) + "\nhost=" + host + "\n\n";
            Result result = run(List.of("credential", "fill"), input, 5);
            if (result.code() != 0) {
                return info;
            }
            String username = null;
            boolean hasPassword = false;
            for (String line : result.output().split("\\R")) {
                int separator = line.indexOf('=');
                if (separator <= 0) {
                    continue;
                }
                String key = line.substring(0, separator);
                String value = line.substring(separator + 1);
                if ("username".equals(key)) {
                    username = value;
                } else if ("password".equals(key)) {
                    hasPassword = !value.isEmpty(); // 密码仅在内存中判断存在性，不保存、不返回、不写日志
                }
            }
            if (hasPassword) {
                info.put("saved", true);
                info.put("username", username == null || username.isBlank() ? null : username);
            }
        } catch (HttpException error) {
            // 凭据助手不可用或超时视为未探测到，不影响其余 Git 状态展示
        }
        return info;
    }

    public Map<String, Object> saveHttps(long userId, String remote, String username, String password) { // 一次性写入系统助手
        String name = validRemoteName(remote);
        String user = validUsername(username);
        String secret = validSecret(password);
        String url = remoteUrl(name);
        if (url.isBlank()) {
            throw new HttpException(404, 40401, "远程不存在");
        }
        String host = httpsHost(url);
        if (host == null) {
            throw new HttpException(400, 40001, "该远程不是 HTTP(S) 地址，请改用 SSH 密钥");
        }
        if (config("credential.helper").isBlank()) {
            throw new HttpException(400, 40001, "系统 Git 凭据管理器未配置，无法保存凭据");
        }
        String protocol = protocolOf(url);
        StringBuilder input = new StringBuilder();
        input.append("protocol=").append(protocol).append('\n');
        input.append("host=").append(host).append('\n');
        input.append("username=").append(user).append('\n');
        input.append("password=").append(secret).append("\n\n");
        Result result = run(List.of("credential", "approve"), input.toString(), 30);
        if (result.code() != 0) {
            changes.record(userId, "HUMAN", "人工", "配置推送凭据", name, "FAIL", null,
                    ChangeLogService.TYPE_CONFIG, "系统凭据管理器拒绝", null);
            throw new HttpException(400, 40001, "系统 Git 凭据管理器未接受凭据");
        }
        changes.record(userId, "HUMAN", "人工", "配置推送凭据", name, "SUCCESS", null,
                ChangeLogService.TYPE_CONFIG, "HTTPS 凭据交给系统管理器", null);
        return status();
    }

    public Map<String, Object> revokeHttps(long userId, String remote, String username) { // 请求系统助手清除凭据
        String name = validRemoteName(remote);
        String url = remoteUrl(name);
        if (url.isBlank()) {
            throw new HttpException(404, 40401, "远程不存在");
        }
        String host = httpsHost(url);
        if (host == null) {
            throw new HttpException(400, 40001, "该远程不是 HTTP(S) 地址");
        }
        StringBuilder input = new StringBuilder();
        input.append("protocol=").append(protocolOf(url)).append('\n');
        input.append("host=").append(host).append('\n');
        if (username != null && !username.isBlank()) {
            input.append("username=").append(validUsername(username)).append('\n'); // 助手按用户名精确匹配
        }
        input.append('\n');
        Result result = run(List.of("credential", "reject"), input.toString(), 30);
        if (result.code() != 0) {
            throw new HttpException(400, 40001, "系统 Git 凭据管理器未接受清除请求");
        }
        changes.record(userId, "HUMAN", "人工", "清除推送凭据", name, "SUCCESS", null,
                ChangeLogService.TYPE_CONFIG, "请求系统凭据管理器清除", null);
        return status();
    }

    public Map<String, Object> generateSsh(long userId) { // 生成 ed25519 并只绑定当前仓库
        if (!initialized()) {
            throw new HttpException(409, 40901, "请先初始化 Git 仓库");
        }
        Path key = sshKey();
        Path publicKey = Path.of(key.toString() + ".pub");
        if (Files.exists(key, LinkOption.NOFOLLOW_LINKS) || Files.exists(publicKey, LinkOption.NOFOLLOW_LINKS)) {
            throw new HttpException(409, 40901, "SSH 密钥已存在，请先删除或重建");
        }
        try {
            Files.createDirectories(key.getParent());
            Result created = execute(List.of("ssh-keygen", "-t", "ed25519", "-N", "", "-C", "aice@localhost", "-f", key.toString()), null, 30);
            if (created.code() != 0) {
                Files.deleteIfExists(key);
                Files.deleteIfExists(publicKey);
                throw new HttpException(500, 50000, "生成 SSH 密钥失败");
            }
            Result configured = run(List.of("config", "--local", "core.sshCommand", sshCommand(key)), null, 15);
            if (configured.code() != 0) {
                Files.deleteIfExists(key);
                Files.deleteIfExists(publicKey);
                throw new HttpException(500, 50000, "写入 SSH 命令配置失败");
            }
            tighten(key);
        } catch (IOException error) {
            LOG.warn("SSH 密钥准备失败: {}", error.toString()); // 只记录系统原因，不输出路径细节
            throw new HttpException(503, 50301, "SSH 密钥目录不可用");
        }
        changes.record(userId, "HUMAN", "人工", "生成 SSH 密钥", "runtime/git-ssh", "SUCCESS", null,
                ChangeLogService.TYPE_CONFIG, "ed25519 仅用于本仓库", null);
        return status();
    }

    public Map<String, Object> deleteSsh(long userId) { // 删除本应用生成的密钥并移除仓库级命令
        Path key = sshKey();
        try {
            boolean existed = Files.deleteIfExists(key);
            Files.deleteIfExists(Path.of(key.toString() + ".pub"));
            Result result = run(List.of("config", "--local", "--unset-all", "core.sshCommand"), null, 15);
            if (result.code() != 0 && result.code() != 5) {
                throw new HttpException(500, 50000, "移除 SSH 命令配置失败");
            }
            if (existed) {
                changes.record(userId, "HUMAN", "人工", "删除 SSH 密钥", "runtime/git-ssh", "SUCCESS", null,
                        ChangeLogService.TYPE_CONFIG, "删除 ed25519 与仓库级命令", null);
            }
        } catch (IOException error) {
            LOG.warn("SSH 密钥删除失败: {}", error.toString()); // 只记录系统原因，不输出路径细节
            throw new HttpException(503, 50301, "SSH 密钥目录不可用");
        }
        return status();
    }

    private Map<String, Object> sshStatus() { // 只暴露文件存在性与公钥，不读取私钥内容
        Path key = sshKey();
        Map<String, Object> ssh = new LinkedHashMap<>();
        boolean exists = Files.isRegularFile(key, LinkOption.NOFOLLOW_LINKS);
        ssh.put("keyExists", exists);
        ssh.put("keyPath", key.toString());
        String command = config("core.sshCommand");
        ssh.put("configured", !command.isBlank());
        String publicKey = "";
        if (exists) {
            try {
                Path pub = Path.of(key.toString() + ".pub");
                publicKey = Files.isRegularFile(pub, LinkOption.NOFOLLOW_LINKS)
                        ? Files.readString(pub, StandardCharsets.UTF_8).strip() : "";
            } catch (IOException error) {
                publicKey = ""; // 公钥读取失败不影响仓库状态展示
            }
        }
        ssh.put("publicKey", publicKey);
        return ssh;
    }

    private boolean initialized() { // 只接受普通 .git 目录，与仓库锁一致
        Path directory = paths.root().resolve(".git");
        try {
            return Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(directory)
                    && directory.toRealPath().equals(directory.toAbsolutePath().normalize());
        } catch (IOException error) {
            return false;
        }
    }

    private Path sshKey() {
        return sshDirectory().resolve("id_ed25519");
    }

    private Path sshDirectory() { // 默认放在应用数据根的 runtime 下
        if (sshDirectory != null && !sshDirectory.isBlank()) {
            return Path.of(sshDirectory).toAbsolutePath().normalize();
        }
        Path parent = paths.root().getParent();
        return (parent == null ? paths.root() : parent).resolve("runtime/git-ssh");
    }

    private static String sshCommand(Path key) { // 只用本密钥并接受首次主机指纹
        String path = key.toAbsolutePath().normalize().toString().replace('\\', '/');
        return "ssh -i \"" + path + "\" -o IdentitiesOnly=yes -o StrictHostKeyChecking=accept-new";
    }

    private static void tighten(Path key) { // Windows 下尽量收紧私钥读取权限
        String user = System.getProperty("user.name");
        if (user == null || user.isBlank() || !System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("windows")) {
            return;
        }
        try {
            Process process = new ProcessBuilder(List.of("icacls", key.toString(), "/inheritance:r", "/grant:r", user + ":(F)"))
                    .redirectErrorStream(true).start();
            process.waitFor(10, TimeUnit.SECONDS); // 失败不阻塞密钥启用
        } catch (IOException error) {
            // 权限收紧失败不改变密钥已生成的事实
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private String remoteUrl(String name) { // 只读取已配置的远程地址
        Result result = run(List.of("remote", "get-url", name), null, 15);
        return result.code() == 0 ? result.output().strip() : "";
    }

    private String config(String key) { // 读取合并后的有效配置值
        Result result = run(List.of("config", "--get", key), null, 15);
        return result.code() == 0 ? result.output().strip() : "";
    }

    private Result run(List<String> arguments, String stdin, int timeout) { // 固定仓库与 UTF-8 参数
        List<String> command = new ArrayList<>(List.of("git", "-C", paths.root().toString(),
                "-c", "core.quotePath=false", "-c", "core.autocrlf=false"));
        command.addAll(arguments);
        return execute(command, stdin, timeout);
    }

    private Result execute(List<String> command, String stdin, int timeout) { // 输出落临时文件，避免管道死锁
        Path output = null;
        Process process = null;
        try {
            Files.createDirectories(temporaryDirectory());
            output = Files.createTempFile(temporaryDirectory(), "aice-gitcred-", ".out");
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
            builder.environment().keySet().removeIf(name -> name.startsWith("GIT_")); // 不接受外部 Git 环境注入
            builder.environment().put("GIT_TERMINAL_PROMPT", "0"); // 禁止交互式认证
            builder.environment().put("GCM_INTERACTIVE", "never"); // Windows 凭据助手只读探测时禁止弹窗与交互
            process = builder.start();
            if (stdin != null) {
                try (OutputStream input = process.getOutputStream()) {
                    input.write(stdin.getBytes(StandardCharsets.UTF_8)); // 凭据仅经内存与标准输入
                }
            } else {
                try {
                    process.getOutputStream().close();
                } catch (IOException ignored) {
                    // 固定命令无需标准输入
                }
            }
            if (!process.waitFor(timeout, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new HttpException(504, 50401, "Git 操作超时");
            }
            String text = Files.size(output) > MAX_OUTPUT ? "" : Files.readString(output, StandardCharsets.UTF_8);
            return new Result(process.exitValue(), text);
        } catch (IOException error) {
            LOG.warn("推送凭据命令执行失败: {}", error.toString()); // 只记录异常类型与系统原因
            throw new HttpException(503, 50301, "Git 或 SSH 工具不可用");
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
                    // 临时输出清理失败不影响结果
                }
            }
        }
    }

    private Path temporaryDirectory() { // 与网关其他临时文件共用运行时目录
        Path parent = paths.root().getParent();
        return (parent == null ? paths.root() : parent).resolve("runtime/tmp");
    }

    private static String validRemoteName(String name) { // 与 Git 控制服务同一命名规则
        String value = name == null ? "" : name.strip();
        if (value.isEmpty()) {
            return "origin";
        }
        if (!value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}")) {
            throw new HttpException(400, 40001, "远程名称只能包含字母、数字、点、下划线和短横线");
        }
        return value;
    }

    private static String validUsername(String value) { // 用户名不能带入换行等协议控制字符
        String text = value == null ? "" : value.strip();
        if (text.isEmpty() || text.length() > 200 || text.chars().anyMatch(ch -> ch < 32 || ch == 127)) {
            throw new HttpException(400, 40001, "用户名必填且不能包含控制字符");
        }
        return text;
    }

    private static String validSecret(String value) { // 密码或令牌只在内存中保留原样
        String text = value == null ? "" : value;
        if (text.isEmpty() || text.length() > 4096 || text.chars().anyMatch(ch -> ch < 32 || ch == 127)) {
            throw new HttpException(400, 40001, "密码或令牌必填且不能包含换行或控制字符");
        }
        return text;
    }

    private static String httpsHost(String url) { // 解析 HTTPS 远程的主机与可选端口
        try {
            java.net.URI uri = java.net.URI.create(url);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!"https".equals(scheme) && !"http".equals(scheme)) {
                return null;
            }
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return null;
            }
            int port = uri.getPort();
            return port > 0 ? host + ":" + port : host;
        } catch (IllegalArgumentException error) {
            return null;
        }
    }

    private static String protocolOf(String url) { // 凭据协议与远程地址保持一致
        return url.toLowerCase(Locale.ROOT).startsWith("http://") ? "http" : "https";
    }

    private record Result(int code, String output) { // 只保留退出码与有限输出
    }
}
