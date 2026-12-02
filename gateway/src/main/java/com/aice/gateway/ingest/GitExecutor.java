package com.aice.gateway.ingest; // 声明固定参数Git命令与仓库互斥组件
import java.io.IOException; // 显式传播Git进程与文件失败
import java.nio.channels.FileChannel; // 以跨进程文件锁保护本应用的提交者
import java.nio.channels.FileLock; // 在整个审批临界区持有仓库级锁
import java.nio.charset.StandardCharsets; // 固定Git命令输出解码
import java.nio.file.Files; // 读取进程输出与仓库元数据
import java.nio.file.Path; // 表达已验证的仓库路径
import java.nio.file.StandardOpenOption; // 创建应用专属锁文件
import java.util.ArrayList; // 组合固定命令参数列表
import java.util.List; // 不通过shell传递参数
import java.util.concurrent.TimeUnit; // 给Git进程设置明确超时
import org.springframework.stereotype.Component; // 注册唯一Git执行器
import org.slf4j.Logger; // 仅记录固定子命令和耗时诊断
import org.slf4j.LoggerFactory; // 建立不会输出正文和目标路径的日志句柄
@Component // 所有Git操作均为ProcessBuilder直接执行且从不修改全局配置
public class GitExecutor { // 不提供任意命令或任意仓库参数的公共接口
    private static final Logger LOG = LoggerFactory.getLogger(GitExecutor.class); // 日志禁止携带用户目标、正文和动态参数
    private final IngestPaths paths; // 固定本应用已授权的vault根目录
    public GitExecutor(IngestPaths paths) { // 注入安全路径组件
        this.paths = paths; // 后续命令均使用同一根目录
    } // 结束构造
    public final class Lease implements AutoCloseable { // 封装应用锁生命周期
        private final FileChannel channel; // 保存锁文件句柄
        private final FileLock lock; // 保存操作系统文件锁
        private Lease(FileChannel channel, FileLock lock) { // 只允许执行器建立租约
            this.channel = channel; // 锁的文件句柄由租约拥有
            this.lock = lock; // 锁本身由租约拥有
        } // 结束租约构造
        @Override public void close() throws IOException { // 成功与失败都释放应用锁
            try { // 即使释放锁失败也关闭句柄
                lock.release(); // 释放跨进程互斥
            } finally { // 不遗留打开的锁文件
                channel.close(); // 关闭所属句柄
            } // 结束释放清理
        } // 结束租约关闭
    } // 结束锁租约类型
    public Lease lock() throws IOException { // 在检查工作树之前建立应用级跨进程互斥
        Path directory = paths.root().resolve(".git"); // 本模块只支持根目录中的普通Git仓库
        if (!Files.isDirectory(directory, java.nio.file.LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(directory) || !directory.toRealPath().equals(directory.toAbsolutePath().normalize())) { // 拒绝工作树链接和重定向Git目录
            throw new IOException("需要独立Git vault仓库"); // 不对错误仓库执行任何Git写入
        } // 结束仓库边界校验
        FileChannel channel = FileChannel.open(directory.resolve("aice-ingest.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE); // 专属文件锁不占用Git内部index锁
        try { // 加锁失败必须关闭本次句柄
            FileLock lock = channel.tryLock(); // 外部应用提交者占用时立即失败而不盲目等待
            if (lock == null) { // 当前仓库已有其他应用写者
                throw new IOException("vault提交者正忙"); // 不允许并行写同一仓库
            } // 结束占用判断
            return new Lease(channel, lock); // 调用者在整个审批流程持有租约
        } catch (RuntimeException | IOException error) { // 同JVM重叠锁与文件错误均必须释放句柄
            channel.close(); // 关闭未成功交出的资源
            throw error; // 不吞掉互斥失败
        } // 结束加锁失败处理
    } // 结束仓库互斥获取
    public void clean() throws IOException { // 任何用户未提交变更都阻止自动提交
        ensureInternalExcludes(); // 保证内部目录被本仓库本地忽略，不修改用户工作树
        if (!command(List.of("status", "--porcelain=v1", "--untracked-files=all", "--ignore-submodules=none"), false).isBlank()) { // 同时检查工作树、暂存区和未追踪文件
            throw new IOException("Git工作树必须干净"); // 不会把用户的dirty内容混入提交
        } // 结束工作树检查
        for (String entry : List.of("pending/probe.json", "conflicts/probe.json", ".index/probe")) { // 内部派生目录必须已由仓库忽略规则保护
            if (run(List.of("check-ignore", "-q", "--", entry)).code() != 0) { // 不在运行时修改用户忽略文件
                throw new IOException("pending/conflicts/.index必须由仓库忽略"); // 缺失保护时失败关闭
            } // 结束忽略规则检查
        } // 结束所有派生目录检查
    } // 结束提交前仓库检查

    private void ensureInternalExcludes() throws IOException { // 用 .git/info/exclude 补齐内部目录规则
        Path info = paths.root().resolve(".git").resolve("info"); // 仓库本地忽略不会进入工作树
        Path exclude = info.resolve("exclude"); // 标准本地排除文件
        String existing = Files.isRegularFile(exclude) ? Files.readString(exclude, StandardCharsets.UTF_8) : ""; // 保留用户已有规则
        StringBuilder append = new StringBuilder(); // 只追加缺失条目
        for (String rule : List.of("pending/", "conflicts/", ".index/")) { // 三类内部目录均不能被提交
            if (!existing.lines().anyMatch(line -> line.trim().equals(rule))) { // 精确检查完整规则行
                append.append(System.lineSeparator()).append(rule); // 追加到文件末尾
            } // 结束缺失判断
        } // 结束规则遍历
        if (!append.isEmpty()) { // 没有缺失时不改写文件
            Files.createDirectories(info); // 标准仓库已存在 info，兼容极简初始化
            Files.writeString(exclude, existing + append, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE); // 幂等写入本地排除
        } // 结束写入
    } // 结束本地排除补齐
    public void onlyTargetChanged(Path target) throws IOException { // 写入之后再次排除外部用户新增的dirty内容
        String relative = relative(target); // 以字面路径确定本次唯一允许变化项
        String output = command(List.of("status", "--porcelain=v1", "-z", "--untracked-files=all", "--ignore-submodules=none"), false); // NUL格式避免中文引号与空格歧义
        for (String entry : output.split("\\u0000")) { // 每个状态记录必须独立验证
            if (entry.length() < 4 || !entry.substring(3).equals(relative) || !(entry.startsWith(" M ") || entry.startsWith("?? "))) { // 本次写入只允许目标工作树变更或新建未跟踪项
                throw new IOException("检测到外部工作树或索引变化"); // 不提交夹杂其他用户dirty状态的工作树
            } // 结束单条状态限制
        } // 结束全部状态检查
    } // 结束单目标变化校验
    public void onlyTargetDeleted(Path target) throws IOException { // 删除之后只允许目标工作树出现删除项
        String relative = relative(target); // 以字面路径确定本次唯一允许变化项
        String output = command(List.of("status", "--porcelain=v1", "-z", "--untracked-files=all", "--ignore-submodules=none"), false); // NUL格式避免中文引号与空格歧义
        boolean seen = false; // 必须真实检测到目标删除
        for (String entry : output.split("\\u0000")) { // 每个状态记录必须独立验证
            if (entry.length() < 4 || !entry.substring(3).equals(relative) || !entry.startsWith(" D ")) { // 本次删除只允许目标工作树删除项
                throw new IOException("检测到外部工作树或索引变化"); // 不提交夹杂其他用户dirty状态的工作树
            } // 结束单条状态限制
            seen = true; // 记录已出现目标删除项
        } // 结束全部状态检查
        if (!seen) {
            throw new IOException("未检测到目标删除项");
        }
    }
    public String head() throws IOException { // 允许新初始化且还没有提交的仓库
        Result result = run(List.of("rev-parse", "--verify", "HEAD")); // 只读取本仓库当前提交
        return result.code() == 0 ? result.output().trim() : null; // 空仓库以空HEAD表示
    } // 结束HEAD读取
    public String commit(Path target, String id) throws IOException { // 仅将本次目标路径加入并提交
        String relative = relative(target); // 目标必须是vault中的安全相对路径
        command(List.of("add", "--", relative), false); // 不允许点号或整个工作树暂存
        List<String> arguments = new ArrayList<>(); // 身份参数只在本次命令生效
        if (run(List.of("config", "--local", "--get", "user.name")).code() != 0 || run(List.of("config", "--local", "--get", "user.email")).code() != 0) { // 仓库没有完整本地身份时使用单次备用值
            arguments.addAll(List.of("-c", "user.name=Aice", "-c", "user.email=aice@localhost")); // 不运行git config写入用户全局配置
        } // 结束备用身份配置
        arguments.addAll(List.of("commit", "--only", "-m", "Aice ingest " + id, "--", relative)); // 固定提交消息绑定服务器UUID且只提交自己的目标
        command(arguments, false); // 提交失败必须交给上层恢复原文件
        return command(List.of("rev-parse", "--verify", "HEAD"), false).trim(); // 返回实际生效的Git提交编号
    } // 结束目标提交
    public void unstage(Path target, String originalHead) throws IOException { // 失败时只撤销自己的目标暂存
        String relative = relative(target); // 再验证待清理的单一路径
        if (originalHead == null) { // 空仓库没有可恢复的HEAD条目
            command(List.of("rm", "--cached", "--ignore-unmatch", "--", relative), false); // 只清除自己新加的索引项且保留文件
        } else { // 已有仓库只将目标索引恢复到此前HEAD
            command(List.of("reset", "-q", originalHead, "--", relative), false); // 绝不执行hard reset或清理其他路径
        } // 结束初始仓库分支
    } // 结束单目标暂存撤销
    public String recover(StagedIngest row, Path target) throws IOException { // 数据库失败后以Git对象本身证明已生效提交
        String commits = command(List.of("log", "--all", "--format=%H", "--fixed-strings", "--grep=Aice ingest " + row.id()), true); // UUID由服务器生成且不接受磁盘提供的commitHash
        for (String commit : commits.lines().toList()) { // 极少量精确UUID匹配提交逐个验证
            if (!commit.matches("[0-9a-f]{40,64}")) { // 不信任异常命令输出作为后续参数
                continue; // 忽略非Git对象编号
            } // 结束提交编号检查
            String message = command(List.of("show", "-s", "--format=%s", commit), false).trim(); // 再精确检查提交主题避免部分匹配
            String changed = command(List.of("diff-tree", "--root", "--no-commit-id", "--name-only", "-r", commit), false).trim(); // 证明该提交只改动约定目标
            if (message.equals("Aice ingest " + row.id()) && changed.equals(relative(target)) && run(List.of("merge-base", "--is-ancestor", commit, "HEAD")).code() == 0) { // 只恢复当前分支已包含的本次唯一目标提交
                Result content = run(List.of("show", commit + ":" + relative(target))); // 从Git对象读取真实提交正文
                Result latest = run(List.of("show", "HEAD:" + relative(target))); // 恢复不得把更晚提交的文档摘要回退成旧版本
                if (content.code() == 0 && latest.code() == 0 && row.contentHash().equals(IngestPaths.hash(content.bytes())) && row.contentHash().equals(IngestPaths.hash(latest.bytes()))) { // 提交证据与当前分支目标正文必须同时匹配数据库摘要
                    return commit; // 已存在提交不再重写或再次提交
                } // 结束Git正文摘要核验
                if (content.code() == 0 && row.contentHash().equals(IngestPaths.hash(content.bytes()))) { // 已有历史成功但后续目标变化时禁止当作未提交任务重写
                    throw new IOException("已生效历史提交之后目标已变化，需要人工恢复元数据"); // 保留历史成功证据而不回退当前文档
                } // 结束历史提交后目标变化保护
            } // 结束提交证据检查
        } // 结束恢复候选扫描
        return null; // 无提交证据时执行普通审批冲突检查
    } // 结束Git成功恢复验证
    private String relative(Path target) throws IOException { // 保证所有Git路径位于固定根目录内
        if (!target.startsWith(paths.root()) || target.equals(paths.root())) { // 不允许仓库根或库外路径
            throw new IOException("Git目标越界"); // 不执行危险宽泛路径命令
        } // 结束目标边界检查
        return paths.root().relativize(target).toString().replace('\\', '/'); // 以Git标准斜杠表示单一目标
    } // 结束相对路径解析
    private String command(List<String> arguments, boolean allowEmptyRepository) throws IOException { // 仅供本类固定命令使用
        Result result = run(arguments); // 直接启动Git而非任何shell
        if (result.code() != 0 && !(allowEmptyRepository && head() == null)) { // 空仓库日志没有提交可恢复
            throw new IOException("Git操作失败"); // 不把钩子输出或正文传到外部错误消息
        } // 结束Git退出码检查
        return result.output(); // 将受限命令输出交给内部解析
    } // 结束成功命令包装
    private record Result(int code, byte[] bytes) { // 用原始字节保留Git正文精确摘要
        String output() { // 元数据命令才执行UTF八解码
            return new String(bytes, StandardCharsets.UTF_8); // 防止正文摘要因换行或编码转换失真
        } // 结束输出解码
    } // 结束进程结果类型
    private static String operation(List<String> arguments) { // 日志操作名称只允许内部固定枚举
        java.util.Set<String> names = java.util.Set.of("status", "check-ignore", "rev-parse", "add", "config", "commit", "rm", "reset", "log", "show", "diff-tree", "merge-base"); // 不把任何动态路径识别为日志字段
        int index = 0; // 备用身份可能在子命令前加入固定配置项
        while (index < arguments.size() && arguments.get(index).equals("-c")) { // 跳过明确的单次配置键值对
            index += 2; // 配置值永远不写日志
        } // 结束固定配置前缀跳过
        return index < arguments.size() && names.contains(arguments.get(index)) ? arguments.get(index).toUpperCase(java.util.Locale.ROOT).replace('-', '_') : "UNKNOWN"; // 仅输出白名单子命令枚举
    } // 结束安全命令分类
    private Result run(List<String> arguments) throws IOException { // 不暴露任意参数入口给HTTP或其他模块
        List<String> command = new ArrayList<>(List.of("git", "-C", paths.root().toString())); // 固定唯一授权仓库
        if (!arguments.getFirst().equals("check-ignore")) { // check-ignore 不支持 pathspec magic，固定探测路径无需额外模式
            command.add("--literal-pathspecs"); // 其他命令继续阻止客户端路径被解释为模式
        } // 结束 Git 子命令能力分支
        command.addAll(List.of("-c", "core.quotePath=false", "-c", "core.autocrlf=false")); // 固定 UTF 八输出并禁止正文换行隐式转换
        command.addAll(arguments); // 只追加本类固定子命令与受信任参数
        Path output = Files.createTempFile(paths.root().resolve(".git"), "aice-git-", ".out"); // 重定向文件避免管道阻塞和无界输出内存
        Process process = null; // 超时和中断路径均能够停止已启动进程
        String operation = operation(arguments); // 只映射内部固定枚举不记录动态参数
        long started = System.nanoTime(); // 进程启动和等待共用单调计时
        String outcome = "FAILED"; // 启动异常也要留下有限故障类别
        LOG.debug("Git命令开始，operation={}", operation); // 调试日志定位卡住命令且默认不刷屏
        try { // 无论退出码如何都回收进程输出文件
            ProcessBuilder builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).redirectInput(ProcessBuilder.Redirect.from(new java.io.File(System.getProperty("os.name").startsWith("Windows") ? "NUL" : "/dev/null"))).redirectOutput(output.toFile()); // 不经过shell且错误输出不进入正文摘要
            builder.environment().keySet().removeIf(name -> name.startsWith("GIT_")); // 不允许继承外部索引、工作树或配置注入参数
            builder.environment().put("GIT_TERMINAL_PROMPT", "0"); // 服务端禁止弹出交互认证
            process = builder.start(); // 以参数数组执行唯一Git程序
            LOG.debug("Git进程已启动，operation={},startMs={}", operation, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)); // 区分启动开销与退出等待，不输出动态参数
            if (!process.waitFor(30, TimeUnit.SECONDS)) { // 每个固定Git命令最多运行三十秒
                outcome = "TIMEOUT"; // 固定分类区分进程超时和非零退出
                throw new IOException("Git操作超时:" + operation); // 异常只包含固定枚举不包含用户参数
            } // 结束超时检查
            if (Files.size(output) > 4 * 1024 * 1024) { // 日志或异常钩子不能无限扩大响应内存
                throw new IOException("Git输出超限"); // 不读取异常大型输出
            } // 结束输出限制
            outcome = "EXIT_" + process.exitValue(); // 退出码不含敏感输出且可区分预期空查询
            return new Result(process.exitValue(), Files.readAllBytes(output)); // 返回退出码与有限输出
        } catch (InterruptedException error) { // 关闭服务时允许中断正在等待的Git
            Thread.currentThread().interrupt(); // 保留上层取消信号
            outcome = "INTERRUPTED"; // 将中断和超时分别记录为固定类别
            throw new IOException("Git操作已中断:" + operation, error); // 不在异常中附带完整命令
        } finally { // 所有错误路径必须释放子进程与临时文件
            LOG.debug("Git命令结束，operation={},outcome={},durationMs={}", operation, outcome, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)); // 仅固定枚举、退出码和耗时不泄露任何正文或路径
            if (process != null && process.isAlive()) { // 避免超时进程继续写工作树
                process.destroyForcibly(); // 中止未完成Git命令
            } // 结束活动子进程清理
            Files.deleteIfExists(output); // 删除本方法实际创建的唯一输出文件
        } // 结束进程资源清理
    } // 结束直接Git执行
} // 结束Git固定命令组件
