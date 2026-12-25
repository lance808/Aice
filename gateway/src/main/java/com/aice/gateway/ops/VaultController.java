package com.aice.gateway.ops; // 声明第八周只读记忆库管理接口

import com.aice.gateway.auth.UserContext; // 只信任既有认证链路建立的身份
import com.aice.gateway.common.ApiResponse; // 沿用统一接口响应外壳
import com.aice.gateway.common.HttpException; // 返回不含磁盘路径的业务错误
import com.aice.gateway.ingest.GitExecutor; // 目录删除与 Git 提交串行
import com.aice.gateway.ingest.IngestPaths; // 复用Markdown路径边界与摘要规则
import com.aice.gateway.key.ScopeChecker; // 复用逻辑空间访问校验
import com.aice.gateway.key.SpaceResolver; // 目录与展示名称只来自空间白名单
import jakarta.servlet.http.HttpServletRequest; // 读取当前认证上下文
import java.io.IOException; // 处理受限目录和正文读取失败
import java.nio.ByteBuffer; // 在不跟随叶子链接的通道内有界读取正文
import java.nio.channels.SeekableByteChannel; // 显式控制文件读取选项与最大读取量
import java.nio.charset.StandardCharsets; // 正文固定按UTF八解码
import java.nio.file.DirectoryStream; // 流式遍历以避免提前加载任意大小目录
import java.nio.file.Files; // 查询文件类型与隐藏属性
import java.nio.file.LinkOption; // 所有文件类型与打开操作禁止跟随链接
import java.nio.file.NoSuchFileException; // 将缺失文件转换成资源不存在
import java.nio.file.Path; // 使用经过校验的文件系统路径
import java.nio.file.StandardOpenOption; // 文件通道仅允许只读打开
import java.util.ArrayList; // 收集有限的目录树节点
import java.util.Comparator; // 使目录树的展示顺序保持确定
import java.util.LinkedHashMap; // 目录删除响应同时保留提交与同步字段
import java.util.List; // 表达空间列表与树节点列表
import java.util.Map; // 返回明确白名单字段
import java.util.Set; // 指定安全打开选项
import java.util.UUID; // 目录删除提交标识
import org.slf4j.Logger; // 记录受控目录创建失败的固定分类
import org.slf4j.LoggerFactory; // 建立不输出用户路径的日志句柄
import org.springframework.web.bind.annotation.DeleteMapping; // 开放受控目录删除
import org.springframework.web.bind.annotation.GetMapping; // 开放只读管理路由
import org.springframework.web.bind.annotation.PatchMapping; // 空间重命名
import org.springframework.web.bind.annotation.PathVariable; // 空间编号
import org.springframework.web.bind.annotation.PostMapping; // 开放受控目录创建
import org.springframework.web.bind.annotation.RequestBody; // 绑定目录创建请求体
import org.springframework.web.bind.annotation.RequestParam; // 显式接收逻辑空间和相对路径
import org.springframework.web.bind.annotation.RestController; // 注册统一JSON控制器

@RestController // 管理端点同时受既有JWT拦截器保护
public class VaultController { // 只向登录用户展示授权空间内的Markdown
    private static final Logger LOG = LoggerFactory.getLogger(VaultController.class); // 日志只记录异常类型便于排查
    private static final int MAX_DEPTH = 20; // 限制树的最大相对路径层级
    private static final int MAX_ENTRIES = 5000; // 限制一次遍历可检查的总目录项
    private static final int MAX_BYTES = 2 * 1024 * 1024; // 单次文档读取最多二MiB
    private final SpaceResolver resolver; // 保存唯一空间配置来源
    private final ScopeChecker scopes; // 保存既有空间权限入口
    private final IngestPaths paths; // 保存既有路径安全规则
    private final DocumentCatalogService catalog; // 目录变化后让文档列表立即重新扫描
    private final DocumentHashService hashes; // 只读摘要服务，供外部 AI 取得 baseHash
    private final com.aice.gateway.audit.AuditService audit; // 记录外部读取正文的行为
    private final SpaceAdminService spaceAdmin; // 空间重命名与删除
    private final DirectoryIndexService directoryIndex; // 目录索引自动维护
    private final GitExecutor git; // 目录删除与 Git 提交串行
    private final GitControlService gitControl; // 目录删除提交后自动推送云端

    public VaultController(SpaceResolver resolver, ScopeChecker scopes, IngestPaths paths, DocumentCatalogService catalog, DocumentHashService hashes, com.aice.gateway.audit.AuditService audit, SpaceAdminService spaceAdmin, DirectoryIndexService directoryIndex, GitExecutor git, GitControlService gitControl) { // 只注入现有共享组件
        this.resolver = resolver; // 不复制或扩大空间白名单
        this.scopes = scopes; // 保持其他业务一致的授权语义
        this.paths = paths; // 共享所有路径片段的链接检查
        this.catalog = catalog; // 复用同一文档目录服务
        this.hashes = hashes; // 复用同一路径与读取上限
        this.audit = audit; // 复用异步审计
        this.spaceAdmin = spaceAdmin; // 复用空间管理服务
        this.directoryIndex = directoryIndex; // 复用目录索引维护
        this.git = git; // 复用仓库互斥锁
        this.gitControl = gitControl; // 复用推送实现
    } // 结束控制器初始化

    @GetMapping("/v1/spaces") // 列表只允许JWT管理身份
    public ApiResponse<List<Map<String, String>>> spaces(HttpServletRequest request) { // 返回逻辑编号和配置展示名
        jwtOnly(request); // 控制器内再次明确拒绝Key管理访问
        return ApiResponse.ok(resolver.spaces().entrySet().stream().map(entry -> Map.of("id", entry.getKey(), "name", entry.getValue())).toList()); // 不返回记忆库绝对目录
    } // 结束空间列表读取

    @GetMapping("/v1/vault/tree") // 读取单个逻辑空间的有限目录树
    public ApiResponse<List<Map<String, Object>>> tree(HttpServletRequest request, @RequestParam(defaultValue = "personal") String space) { // 未提供空间时只选择个人空间
        jwtOnly(request); // Key不得浏览管理目录
        scopes.require(request, space, "read"); // 验证空间白名单与现存目录边界
        Path root = resolver.resolve(space).toAbsolutePath().normalize(); // 所有响应路径相对于此授权目录
        try { // 不将文件系统异常回传客户端
            checked(root, root); // 即使目录本身被替换为链接也拒绝
            if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) { // 尚未建立的合法空间展示空树
                return ApiResponse.ok(List.of()); // 不因读取而创建空间
            } // 结束空间存在性检查
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) { // 空间根必须是普通目录
                throw forbidden(); // 设备或普通文件不可代替空间
            } // 结束空间类型检查
            return ApiResponse.ok(children(root, root, 0, new int[]{0})); // 全递归共享一个扫描计数器
        } catch (IOException | SecurityException error) { // 无法验证的文件系统状态失败关闭
            throw forbidden(); // 不泄露绝对目录和内部异常正文
        } // 结束树读取异常处理
    } // 结束空间目录树端点

    @GetMapping("/v1/vault/document") // 读取单个空间内Markdown原文
    public ApiResponse<Map<String, Object>> document(HttpServletRequest request, @RequestParam(defaultValue = "personal") String space, @RequestParam String path) { // 客户端只能提交空间内相对路径
        long userId = UserContext.currentId(request); // 身份来自认证上下文
        Long keyId = UserContext.keyId(request); // 登录令牌为空，外部 Key 记录编号
        scopes.require(request, space, "read"); // JWT 与 read Key 都可读取绑定空间正文
        long started = System.nanoTime(); // 记录审计耗时
        int status = 200; // 默认成功
        Path root = resolver.resolve(space).toAbsolutePath().normalize(); // 取得固定授权空间边界
        Path target; // 保存既有校验器认可的Markdown路径
        try { // 现有写入规则的参数拒绝在只读入口统一映射权限拒绝
            target = paths.target(space, path); // 拒绝上跳、绝对路径、非Markdown及隐藏内部目录
            checked(root, target); // 再次校验空间根与全部现存片段
            Path cursor = root; // 保留原始空间边界并单独遍历隐藏属性
            for (Path part : root.relativize(target)) { // 同时阻止Windows隐藏属性文件绕过名称规则
                cursor = cursor.resolve(part); // 逐层取得已经检查过的目录项
                if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS) && Files.isHidden(cursor)) { // 隐藏文件或隐藏父目录都不公开
                    throw forbidden(); // 统一路径拒绝响应
                } // 结束隐藏属性检查
            } // 结束正文路径隐藏属性检查
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) { // 合法但缺失的Markdown具有资源不存在语义
                throw new HttpException(404, 40482, "文档不存在"); // 不回显用户输入和真实路径
            } // 结束正文存在性检查
            byte[] content = read(target); // 实际通道读取同样执行二MiB上限
            return ApiResponse.ok(Map.of("path", path, "content", new String(content, StandardCharsets.UTF_8), "hash", IngestPaths.hash(content))); // 摘要严格对应读取到的原始字节
        } catch (HttpException error) { // 不改变资源缺失和正文超限的明确状态
            status = error.getStatus(); // 审计记录真实状态
            if (error.getStatus() == 400) { // IngestPaths原有写入接口继续保持四百语义
                throw forbidden(); // 只读接口非法路径固定返回四百零三
            } // 结束路径异常状态转换
            throw error; // 已明确分类的业务异常原样保留
        } catch (NoSuchFileException error) { // 校验后文件被删除仍按资源不存在响应
            status = 404; // 资源不存在
            throw new HttpException(404, 40482, "文档不存在"); // 不暴露底层文件路径
        } catch (IOException | SecurityException error) { // 无法安全读取时不返回部分正文
            status = 403; // 路径或权限拒绝
            throw forbidden(); // 所有文件系统细节都留在服务端
        } finally { // 成功与失败都记录一次读取审计
            audit.recordQuery(userId, keyId, space, "document_read", status, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), 1); // 不记录正文
        } // 结束正文读取异常处理
    } // 结束文档读取端点

    @GetMapping("/v1/vault/hash") // 只返回摘要，供外部 AI 更新已有文档时取得 baseHash
    public ApiResponse<Map<String, Object>> hash(HttpServletRequest request, @RequestParam(defaultValue = "personal") String space, @RequestParam String path) { // 路径仍是空间内相对 Markdown
        UserContext.currentId(request); // JWT 与 API Key 都必须是有效身份
        scopes.require(request, space, "read"); // 摘要读取与正文读取使用同一空间权限
        return ApiResponse.ok(hashes.hash(space, path)); // 不返回正文，只返回 path/exists/hash
    } // 结束只读摘要端点

    @GetMapping("/v1/vault/reveal") // 在资源管理器中定位单个文档，仅 JWT
    public ApiResponse<Map<String, Object>> reveal(HttpServletRequest request, @RequestParam(defaultValue = "personal") String space, @RequestParam String path) { // 只接受授权空间内的 Markdown
        jwtOnly(request); // 外部 Key 不能触发本机外壳动作
        scopes.require(request, space, "read"); // 复用空间白名单
        Path root = resolver.resolve(space).toAbsolutePath().normalize(); // 固定授权目录
        try { // 路径与文件系统异常统一脱敏
            Path target = paths.target(space, path); // 拒绝上跳、绝对路径与内部目录
            checked(root, target); // 复查真实路径边界
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) { // 缺失文件不能定位
                throw new HttpException(404, 40482, "文档不存在");
            } // 存在性检查结束
            new ProcessBuilder("explorer.exe", "/select," + target.toAbsolutePath()).start(); // 仅定位，不执行文件
            return ApiResponse.ok(Map.of("revealed", true)); // 不返回绝对磁盘路径
        } catch (HttpException error) { // 参数错误在只读入口固定为权限拒绝
            if (error.getStatus() == 400) {
                throw forbidden();
            } // 参数状态转换结束
            throw error; // 资源缺失与超限保持
        } catch (IOException | SecurityException error) { // 无法启动外壳或路径不可验证
            throw new HttpException(500, 50086, "无法打开资源管理器");
        } // 异常处理结束
    } // 结束定位端点

    @PostMapping("/v1/spaces") // 创建新的记忆空间
    public ApiResponse<Map<String, Object>> createSpace(HttpServletRequest request, @RequestBody(required = false) SpaceRequest body) { // 空间名称直接成为记忆库一级目录
        jwtOnly(request); // Key 不得创建空间
        if (body == null || body.name() == null || body.name().isBlank() || body.name().length() > 100) { // 名称必填且有界
            throw new HttpException(400, 40001, "name必填且最多100字"); // 明确参数错误
        } // 请求字段检查结束
        String name = body.name().trim(); // 去除首尾空白后再校验
        String id = resolver.createSpace(name); // 白名单组件负责名称、重名与目录创建
        try { // 索引文档写入失败单独报告
            directoryIndex.refreshCascade(id, ""); // 自动生成带标记的空间索引
            catalog.invalidate(); // 新空间需要在下一次文档列表请求时立即扫描
        } catch (RuntimeException error) { // 目录已创建时保留现场不自动删除
            LOG.warn("创建空间索引失败: {}: {}", error.getClass().getSimpleName(), error.getMessage()); // 只记录异常类型与系统消息
            throw new HttpException(500, 50084, "空间已创建但索引文档写入失败，请检查记忆库权限"); // 明确可操作的错误
        } // 索引写入异常处理结束
        return ApiResponse.ok(Map.of("id", id, "name", name, "created", true)); // 只返回空间编号与展示名
    } // 空间创建端点结束

    @PatchMapping("/v1/spaces/{space}") // 重命名自动发现空间
    public ApiResponse<Map<String, Object>> renameSpace(HttpServletRequest request, @PathVariable String space,
            @RequestBody(required = false) RenameRequest body) {
        jwtOnly(request); // 仅登录用户可改空间结构
        if (body == null || body.name() == null || body.name().isBlank()) {
            throw new HttpException(400, 40001, "name必填");
        } // 参数检查结束
        return ApiResponse.ok(spaceAdmin.rename(UserContext.currentId(request), space, body.name().trim()));
    }

    @DeleteMapping("/v1/spaces/{space}") // 删除空空间
    public ApiResponse<Map<String, Object>> deleteSpace(HttpServletRequest request, @PathVariable String space,
            @RequestParam String confirm) {
        jwtOnly(request); // 仅登录用户可删除空间
        return ApiResponse.ok(spaceAdmin.delete(UserContext.currentId(request), space, confirm));
    }

    public record RenameRequest(String name) {} // 空间重命名请求

    @PostMapping("/v1/vault/folder") // 创建空间内的新目录，供文档页维护本地目录结构
    public ApiResponse<Map<String, Object>> folder(HttpServletRequest request, @RequestBody(required = false) FolderRequest body) { // 目录路径同样只使用相对片段
        jwtOnly(request); // Key 不得修改目录结构
        if (body == null || body.space() == null || body.space().isBlank() || body.path() == null || body.path().isBlank()) { // 空间与目录都必填
            throw new HttpException(400, 40001, "space与path必填"); // 明确参数错误
        } // 请求字段检查结束
        String summary = body.summary() == null ? "" : body.summary().strip(); // 可选的目录摘要
        if (summary.length() > 50) {
            throw new HttpException(400, 40001, "summary最多50字");
        } // 摘要长度检查结束
        scopes.require(request, body.space(), "write"); // 新建目录属于写入操作
        Path target = paths.directory(body.space(), body.path()); // 复用路径穿越与链接边界校验
        try { // 文件系统异常不暴露绝对路径
            boolean existed = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
            Files.createDirectories(target); // 允许一次创建多级目录
            checked(resolver.resolve(body.space()), target); // 创建后再次验证真实路径仍在空间内
            directoryIndex.refreshFolder(body.space(), body.path().replace('\\', '/'), existed ? null : summary); // 新建目录写入指定摘要并刷新父级
            catalog.invalidate(); // 新目录需要在下一次文档列表请求时立即扫描
            return ApiResponse.ok(Map.of("space", body.space(), "path", body.path().replace('\\', '/'), "created", true)); // 只返回空间内相对路径
        } catch (IOException | SecurityException error) { // 权限或路径状态失败
            LOG.warn("创建目录失败: {}: {}", error.getClass().getSimpleName(), error.getMessage()); // 只记录异常类型与系统消息用于定位
            throw new HttpException(500, 50083, "创建目录失败，请检查记忆树目录权限"); // 保持脱敏错误
        } // 创建异常处理结束
    } // 目录创建端点结束

    @DeleteMapping("/v1/vault/folder") // 删除空间内的空目录或仅含 index.md 的目录
    public ApiResponse<Map<String, Object>> deleteFolder(HttpServletRequest request,
            @RequestParam String space, @RequestParam String path) { // 空间与目录路径都必须是显式参数
        jwtOnly(request); // Key 不得修改目录结构
        scopes.require(request, space, "write"); // 删除目录属于写入操作
        Path root = resolver.resolve(space); // 取得授权空间根目录
        Path target = paths.directory(space, path); // 复用路径穿越与链接边界校验
        Path index = target.resolve("index.md"); // 允许一并清理自动生成的目录索引
        List<Path> submitted = new ArrayList<>(); // 本次删除涉及且允许提交的路径
        DirectoryIndexService.IndexRefresh refresh = null; // 父级自动索引刷新快照
        String originalIndex = null; // 删除失败时恢复目录索引
        boolean indexExisted = false; // 目录内是否存在可删除的索引
        boolean indexRemoved = false; // 索引是否已被本次删除
        boolean directoryRemoved = false; // 目录是否已被本次删除
        GitExecutor.Lease lease = null; // 与审批提交串行
        String head = null; // 失败时撤销暂存需要
        String commit = null; // 成功后的删除提交
        boolean trackedIndex = false; // 只有已跟踪的索引才能通过删除提交到 Git
        GitControlService.AutoPush sync = null; // 自动推送结果
        boolean repository = Files.isDirectory(paths.root().resolve(".git"), LinkOption.NOFOLLOW_LINKS)
                && !Files.isSymbolicLink(paths.root().resolve(".git")); // 仅普通 Git 仓库参与提交
        try { // 文件系统异常不暴露绝对路径
            checked(root, target); // 删除前再次验证真实路径仍在空间内
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) { // 已不存在的目录明确报告
                throw new HttpException(404, 40482, "目录不存在"); // 保持资源不存在语义
            } // 存在性检查结束
            if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(target)) { // 只允许删除普通目录
                throw forbidden(); // 文件与链接不可当作目录删除
            } // 目录类型检查结束
            if (target.equals(root)) { // 空间根目录只能通过删除空间处理
                throw forbidden(); // 不允许直接删除整个空间
            } // 根目录检查结束
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(target)) { // 删除前检查目录内容
                for (Path entry : entries) { // 逐个判断是否可安全删除
                    if (!entry.equals(index) || Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) { // 只允许唯一 index.md 文件
                        throw new HttpException(409, 40984, "目录非空，请先删除其中的文档与子目录"); // 不递归删除用户内容
                    } // 内容检查结束
                } // 目录遍历结束
            } // 目录句柄关闭
            indexExisted = Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS);
            if (indexExisted) {
                originalIndex = Files.readString(index, StandardCharsets.UTF_8);
            }
            if (repository) { // 未初始化 Git 的记忆树仍允许维护目录
                lease = git.lock(); // 目录删除与审批提交、索引刷新串行
                git.checkTarget(indexExisted ? index : target); // 目标自身存在未提交删除或冲突时先拒绝
                head = git.head(); // 空仓库在 checkTarget 建立基线后也有 HEAD
                trackedIndex = indexExisted && head != null && git.isTracked(index); // 新建但从未提交的目录索引不属于删除提交
            }
            if (indexExisted) {
                Files.delete(index); // 先删除可再生的目录索引
                indexRemoved = true;
                if (trackedIndex) {
                    submitted.add(index);
                }
            }
            Files.delete(target); // 最后删除已确认空的目录
            directoryRemoved = true;
            refresh = directoryIndex.refreshForCommit(space, parentPath(path)); // 父目录索引移除该目录，并与删除同一提交
            for (Path changedIndex : refresh.changed()) {
                if (!submitted.contains(changedIndex)) {
                    submitted.add(changedIndex);
                }
            }
            if (repository && head != null && !submitted.isEmpty()) {
                commit = git.commitPaths(submitted, "delete-folder-" + UUID.randomUUID().toString().substring(0, 12)); // 目录索引与父索引同一个删除提交
            }
            if (lease != null) { // 推送前释放仓库锁；锁释放失败也不影响已经生效的删除
                try {
                    lease.close();
                } catch (IOException ignored) {
                    // 继续按已提交结果返回
                }
                lease = null;
            }
            if (commit != null) { // 只有真正生成删除提交才需要同步云端
                sync = gitControl.pushAfterCommit(UserContext.currentId(request), "删除目录后自动同步云端"); // 推送失败不回滚已生效的本地删除
            }
            catalog.invalidate(); // 文档列表下一次请求立即重新扫描
            Map<String, Object> result = new LinkedHashMap<>(); // 保留原有响应字段并补充提交与同步结果
            result.put("space", space);
            result.put("path", path.replace('\\', '/'));
            result.put("deleted", true);
            result.put("commitHash", commit);
            result.put("pushed", sync != null && sync.pushed());
            result.put("syncStatus", sync != null ? sync.status() : (repository ? "NO_CHANGES" : "LOCAL_ONLY"));
            result.put("syncMessage", sync != null ? sync.message() : (repository ? "该目录未纳入 Git 版本控制，仅删除本地目录" : "记忆树未初始化 Git 仓库，仅删除本地目录"));
            return ApiResponse.ok(result); // 只返回空间内相对路径
        } catch (IOException | RuntimeException error) { // 权限、路径、Git 或索引失败统一回滚
            if (commit != null) { // 提交已经生效后不得恢复文件，否则本地与 Git 将不一致
                throw new HttpException(500, 50085, "目录已删除并提交，但同步状态读取失败，请在 Git 同步中核对");
            }
            boolean restored = true; // 记录现场是否完整恢复
            try {
                if (indexRemoved || directoryRemoved) { // 恢复被删除的目录与索引原文
                    Files.createDirectories(target);
                    if (indexExisted && originalIndex != null) {
                        Files.writeString(index, originalIndex, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
                    }
                }
            } catch (IOException restoreError) {
                restored = false;
            }
            if (refresh != null && !directoryIndex.rollback(refresh)) {
                restored = false; // 外部已修改的父索引不覆盖
            }
            if (lease != null && head != null && !submitted.isEmpty()) {
                try {
                    git.unstagePaths(submitted, head); // 只撤销本次目录及其派生索引的暂存
                } catch (IOException ignored) {
                    restored = false;
                }
            }
            if (error instanceof HttpException http) {
                throw http; // 参数、权限、目录非空与仓库忙等业务错误保持原始语义
            }
            String detail = error.getMessage() == null ? "" : error.getMessage();
            LOG.warn("删除目录失败: {}, restored={}: {}", error.getClass().getSimpleName(), restored, detail); // 只记录异常类型与系统消息用于定位
            if (detail.contains("正忙") || detail.contains("正被")) {
                throw new HttpException(409, 40900, "仓库正忙或不可用，请稍后重试");
            }
            if (detail.contains("拒绝访问") || detail.contains("权限")) {
                throw new HttpException(500, 50083, "删除目录失败，请检查记忆树目录权限"); // 保持脱敏错误
            }
            if (detail.contains("冲突") || detail.contains("未提交") || detail.contains("目标文档状态异常")) {
                throw new HttpException(400, 40072, "目录存在未提交变更或冲突，请先处理后再删除");
            }
            throw new HttpException(500, 50085, restored ? "删除目录失败，请检查记忆树 Git 与目录权限" : "删除目录失败且回滚不完整，请检查记忆树目录与 Git 状态");
        } finally {
            if (lease != null) {
                try {
                    lease.close(); // 未提交/失败路径释放仓库锁
                } catch (IOException ignored) {
                    // 不掩盖原始结果
                }
            }
        }
    } // 目录删除端点结束

    private static String parentPath(String path) { // 相对路径的父目录，根目录返回空串
        int slash = path == null ? -1 : path.replace('\\', '/').lastIndexOf('/');
        return slash < 0 ? "" : path.replace('\\', '/').substring(0, slash);
    } // 父目录计算结束

    public record FolderRequest(String space, String path, String summary) {} // 目录创建请求：可选摘要

    public record SpaceRequest(String name) {} // 空间创建请求只包含展示名称

    private List<Map<String, Object>> children(Path root, Path directory, int depth, int[] visited) throws IOException { // 深度与数量上限覆盖所有可见和不可见目录项
        List<Map<String, Object>> nodes = new ArrayList<>(); // 当前目录只收集有限节点
        checked(root, directory); // 在打开目录之前复查真实边界
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) { // 流式扫描不跟随目录链接
            for (Path entry : entries) { // 每项只在授权空间内处理
                if (++visited[0] > MAX_ENTRIES) { // 非Markdown与隐藏项目也计入工作量上限
                    throw new HttpException(413, 41382, "目录项目超过读取上限"); // 不返回不完整且误导的树
                } // 结束遍历数量检查
                String name = entry.getFileName().toString(); // 仅使用叶子名称决定展示资格
                if (name.startsWith(".") || name.equalsIgnoreCase("pending") || name.equalsIgnoreCase("conflicts")) { // 明确隐藏Git元数据和内部审批正文
                    continue; // 不进入排除目录
                } // 结束名称排除检查
                checked(root, entry); // 任何可见符号链接和联接均直接拒绝
                if (Files.isHidden(entry)) { // 同时排除平台隐藏属性
                    continue; // 不公开隐藏元数据
                } // 结束隐藏属性检查
                boolean directoryEntry = Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS); // 只有普通目录可递归
                if (!directoryEntry && (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) || !name.endsWith(".md"))) { // 不公开其他扩展名或特殊文件
                    continue; // 非Markdown不会出现在响应内
                } // 结束节点类型过滤
                String relative = root.relativize(entry).toString().replace('\\', '/'); // 响应永远使用空间内相对路径
                List<Map<String, Object>> nested = directoryEntry && depth + 1 < MAX_DEPTH ? children(root, entry, depth + 1, visited) : List.of(); // 二十层节点可见但不继续深入
                nodes.add(Map.of("path", relative, "name", name, "type", directoryEntry ? "directory" : "file", "children", nested)); // 两种节点都具有稳定children数组
            } // 结束当前目录扫描
        } // 关闭目录句柄
        nodes.sort(Comparator.comparing((Map<String, Object> node) -> !"directory".equals(node.get("type"))).thenComparing(node -> (String) node.get("name"))); // 先目录后文件并按名称稳定排序
        return nodes; // 返回不含磁盘位置的有限树
    } // 结束递归目录映射

    private void checked(Path root, Path target) throws IOException { // 在既有路径校验之外拒绝空间根本身的重定向
        try { // 将写入校验器的路径错误转换成只读权限错误
            paths.checked(root, target); // 复查从vault到目标的每个现存路径片段
        } catch (HttpException error) { // 既有校验器不改变全局语义
            throw forbidden(); // 此入口统一返回权限拒绝
        } // 结束共享校验器异常处理
        if (!target.toAbsolutePath().normalize().startsWith(root) || Files.isSymbolicLink(root) || Files.exists(root, LinkOption.NOFOLLOW_LINKS) && !root.toRealPath().equals(root)) { // 根目录真实位置必须与规范位置相等
            throw forbidden(); // 联接到库内其他空间也不能放行
        } // 结束空间真实边界检查
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && (Files.isSymbolicLink(target) || !target.toRealPath().equals(target.toAbsolutePath().normalize()) || !target.toRealPath().startsWith(root))) { // 目标必须真实位于当前空间且完全无重定向
            throw forbidden(); // 符号链接与Windows联接全部拒绝
        } // 结束目标真实路径检查
    } // 结束安全只读路径校验

    private static byte[] read(Path target) throws IOException { // 限制实际读取量并拒绝叶子符号链接
        try (SeekableByteChannel channel = Files.newByteChannel(target, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) { // 不以普通文件流跟随最后一个链接
            if (channel.size() > MAX_BYTES) { // 先拒绝明显超大文件以减少分配
                throw new HttpException(413, 41383, "文档超过2MiB读取上限"); // 错误响应不包含正文
            } // 结束初始大小检查
            ByteBuffer buffer = ByteBuffer.allocate(MAX_BYTES + 1); // 额外一字节检测读取期间增长的文件
            while (buffer.hasRemaining() && channel.read(buffer) != -1) { // 实际读取也永远不会超出有限缓冲区
                if (buffer.position() > MAX_BYTES) { // 不接受读取期间变大的文件
                    throw new HttpException(413, 41383, "文档超过2MiB读取上限"); // 不返回截断正文
                } // 结束运行时大小检查
            } // 结束有界读取
            return java.util.Arrays.copyOf(buffer.array(), buffer.position()); // 只复制实际读取的正文部分
        } // 关闭文件通道
    } // 结束有界正文读取

    private static void jwtOnly(HttpServletRequest request) { // 管理入口自身也要求已认证JWT身份
        UserContext.currentId(request); // 未认证请求不能借用空Key属性
        if (UserContext.keyId(request) != null) { // Key具有写权限也不能浏览管理资源
            throw new HttpException(403, 40301, "该认证方式无权访问此接口"); // 沿用拦截器的管理拒绝信息
        } // 结束Key身份检查
    } // 结束JWT管理身份校验

    private static HttpException forbidden() { // 统一所有路径与链接拒绝响应
        return new HttpException(403, 40382, "无权读取该文档或目录"); // 不回显磁盘路径与内部目录细节
    } // 结束权限异常构造
} // 结束只读记忆库控制器
