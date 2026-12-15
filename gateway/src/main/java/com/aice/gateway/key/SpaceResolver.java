package com.aice.gateway.key; // 声明空间白名单与目录解析组件所在包

import com.aice.gateway.common.HttpException; // 引入统一空间拒绝异常
import java.io.IOException; // 引入真实目录解析的受检异常
import java.nio.file.DirectoryStream; // 流式读取记忆库根目录的一级目录
import java.nio.file.Files; // 引入符号链接与现存目录检测工具
import java.nio.file.LinkOption; // 引入不跟随符号链接的存在性检查选项
import java.nio.file.Path; // 引入跨平台路径类型
import java.util.Collections; // 引入只读映射包装工具
import java.util.LinkedHashMap; // 引入保留配置顺序的映射
import java.util.Map; // 引入空间到相对目录的映射契约
import org.springframework.beans.factory.annotation.Value; // 引入记忆库根目录配置绑定注解
import org.springframework.boot.context.properties.bind.Bindable; // 引入配置映射的目标类型描述
import org.springframework.boot.context.properties.bind.Binder; // 引入完整配置映射绑定工具
import org.springframework.core.env.Environment; // 引入当前应用环境供配置绑定使用
import org.springframework.stereotype.Component; // 引入容器组件注册注解

@Component // 将空间解析器注册为可复用组件
public class SpaceResolver { // 只解析配置白名单中的空间且阻止目录越界
    private static final long DISCOVERY_TTL_MS = 2000; // 目录发现结果短缓存，避免每次请求都扫描磁盘
    private final Path vaultRoot; // 保存记忆库的绝对规范根目录
    private final Map<String, String> configured; // 保存不可变配置白名单
    private volatile Map<String, String> discovered = Map.of(); // 保存记忆库根目录下自动发现的一级目录
    private volatile long discoveredAt = 0; // 记录最近一次目录发现时间

    public SpaceResolver(@Value("${aice.vault.path:../memory-vault}") String vaultPath, Environment environment) { // 通过构造器读取根目录与完整空间映射
        this.vaultRoot = Path.of(vaultPath).toAbsolutePath().normalize(); // 将相对根目录固定为应用工作目录下的绝对路径
        Map<String, String> raw = Binder.get(environment).bind("aice.spaces", Bindable.mapOf(String.class, String.class)).orElse(Map.of("personal", "个人")); // 未配置空间时使用个人空间默认映射
        Map<String, String> checked = new LinkedHashMap<>(); // 收集经过结构校验的配置
        raw.forEach((space, mapped) -> { // 逐项验证空间名称与相对目录
            if (!validSpaceId(space)) { // 空间标识不得含路径分隔符或相对目录别名
                throw new IllegalStateException("aice.spaces包含不合法的空间标识"); // 在启动阶段明确拒绝无效白名单
            } // 空间名称配置检查结束
            if (!validRelative(mapped)) { // 白名单映射必须是纯相对目录且不得包含上跳片段
                throw new IllegalStateException("aice.spaces必须配置记忆库内的相对目录"); // 不将配置目录内容泄露到业务响应
            } // 映射目录结构检查结束
            checked.put(space, mapped); // 保留配置中的逻辑空间与展示目录映射
        }); // 空间配置遍历结束
        this.configured = Collections.unmodifiableMap(checked); // 禁止调用方修改授权边界
    } // 空间解析器构造结束

    public String requireAllowed(String space) { // 检查空间白名单与真实目录边界并返回配置中的相对目录
        String mapped = space == null ? null : spaces().get(space); // 精确匹配空间名称而不接受任意目录输入
        if (mapped == null) { // 未配置的空间与越权空间采用同样的拒绝响应
            throw forbidden(); // 返回统一空间权限错误
        } // 白名单匹配检查结束
        checkedPath(mapped); // 每次调用重查现存符号链接以防启动后目录被替换
        return mapped; // 返回供下游服务使用的已授权相对目录
    } // 空间白名单检查结束

    public Path resolve(String space) { // 将逻辑空间解析为授权后的绝对目录
        String mapped = requireAllowed(space); // 复用白名单与符号链接检查
        return checkedPath(mapped); // 返回通过本次真实目录边界检查的路径
    } // 空间绝对路径解析结束

    public Map<String, String> spaces() { // 暴露配置白名单与自动发现目录的合并视图
        return merge(discoveredView()); // 返回不可变映射以防运行时扩大授权范围
    } // 空间映射读取结束

    public synchronized String createSpace(String name) { // 在记忆库根目录创建新的普通一级目录
        if (!validSpaceId(name) || name.equalsIgnoreCase("pending") || name.equalsIgnoreCase("conflicts")) { // 复用空间标识规则并排除内部目录
            throw new HttpException(400, 40001, "空间名称不合法"); // 明确参数错误
        } // 名称检查结束
        Map<String, String> current = spaces(); // 读取配置与自动发现的合并视图
        if (current.containsKey(name) || current.containsValue(name)) { // 同名编号或同名目录都不允许重复创建
            throw new HttpException(409, 40901, "空间已存在"); // 不覆盖已有空间
        } // 重名检查结束
        Path target = vaultRoot.resolve(name); // 一级目录必须直接位于记忆库根目录
        try { // 只创建真实普通目录
            Files.createDirectory(target); // 不递归创建也不跟随链接
            if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(target)) { // 创建后复核目录类型
                throw new IOException("目录类型不合法"); // 交给统一错误路径
            } // 复核结束
        } catch (IOException | SecurityException error) { // 文件系统失败不暴露绝对路径
            throw new HttpException(500, 50084, "创建空间失败，请检查记忆库目录权限"); // 保持脱敏错误
        } // 创建异常处理结束
        discoveredAt = 0; // 立即失效发现缓存，下一次列表请求就能看到新空间
        return name; // 空间编号与目录名一致
    } // 空间创建结束

    private Map<String, String> discoveredView() { // 只把记忆库根目录下真实存在的一级目录视为空间
        long now = System.currentTimeMillis();
        Map<String, String> local = discovered;
        if (now - discoveredAt < DISCOVERY_TTL_MS) { // 短缓存避免目录列表与权限检查反复扫描磁盘
            return local;
        } // 缓存命中结束
        synchronized (this) { // 并发请求只允许一个扫描
            if (System.currentTimeMillis() - discoveredAt < DISCOVERY_TTL_MS) {
                return discovered;
            } // 双检缓存命中结束
            Map<String, String> found = new LinkedHashMap<>();
            if (Files.isDirectory(vaultRoot, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(vaultRoot)) { // 根目录本身必须是普通目录
                try (DirectoryStream<Path> entries = Files.newDirectoryStream(vaultRoot)) { // 只读取一层，限制工作量
                    for (Path entry : entries) { // 每个一级目录都可能成为空间
                        String name = entry.getFileName().toString();
                        if (!validSpaceId(name) || name.equalsIgnoreCase("pending") || name.equalsIgnoreCase("conflicts")) { // 排除内部暂存区与非法名称
                            continue;
                        } // 名称检查结束
                        if (Files.isSymbolicLink(entry) || !Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) { // 不跟随链接也不把文件当空间
                            continue;
                        } // 目录类型检查结束
                        if (configured.containsValue(name)) { // 已由配置映射的目录不再生成同名空间
                            continue;
                        } // 配置目录检查结束
                        found.put(name, name); // 自动发现的目录直接使用目录名作为展示名
                    } // 目录遍历结束
                } catch (IOException | SecurityException error) { // 扫描失败时退回配置空间
                    found = new LinkedHashMap<>();
                } // 扫描异常处理结束
            } // 根目录检查结束
            discovered = Collections.unmodifiableMap(found);
            discoveredAt = System.currentTimeMillis();
            return discovered;
        } // 同步扫描结束
    } // 自动发现视图结束

    private Map<String, String> merge(Map<String, String> extra) { // 配置空间优先，自动发现只补充缺失编号
        if (extra.isEmpty()) { // 没有新目录时直接复用配置视图
            return configured;
        } // 空补充检查结束
        Map<String, String> view = new LinkedHashMap<>(configured);
        extra.forEach(view::putIfAbsent); // 配置中的编号优先于同名目录
        return Collections.unmodifiableMap(view);
    } // 合并视图结束

    private Path checkedPath(String mapped) { // 校验规范路径与符号链接最终指向均在记忆库根目录内
        Path candidate = vaultRoot.resolve(mapped.replace('\\', '/')).normalize(); // 将平台分隔符统一后解析到根目录下
        if (!candidate.startsWith(vaultRoot) || candidate.equals(vaultRoot)) { // 防止映射直接访问根目录或越过根目录
            throw forbidden(); // 统一映射为权限不足
        } // 字面路径边界检查结束
        try { // 检查所有已存在路径片段的真实目录位置
            Path realRoot = realWithMissingTail(vaultRoot); // 根目录尚未建立时保留其将来的规范位置
            Path cursor = vaultRoot; // 从白名单根目录逐段检查符号链接
            for (Path part : vaultRoot.relativize(candidate)) { // 逐个目录验证而不只检查最终叶节点
                cursor = cursor.resolve(part); // 进入下一段配置路径
                if (!realWithMissingTail(cursor).startsWith(realRoot)) { // 任一中间符号链接越界都拒绝即使后续又回到库内
                    throw forbidden(); // 禁止利用符号链接绕过空间目录边界
                } // 当前片段真实边界检查结束
            } // 目录片段遍历结束
            return candidate; // 不创建目录并返回可用于后续业务操作的绝对路径
        } catch (IOException | SecurityException exception) { // 链接损坏、无法读取或访问受限均拒绝访问
            throw forbidden(); // 对外不暴露实际目录与文件系统错误
        } // 真实路径错误处理结束
    } // 安全目录检查结束

    private static Path realWithMissingTail(Path path) throws IOException { // 为尚不存在的目录保留已存在父目录的真实路径
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) { // 已存在的符号链接也必须交给真实路径检查
            return path.toRealPath(); // 跟随链接并在损坏链接时明确失败
        } // 现存路径检查结束
        Path parent = path.getParent(); // 找到下一层祖先目录
        if (parent == null) { // 文件系统根目录无法解析时拒绝继续推测路径
            throw new IOException("无法解析记忆库根目录"); // 交由统一权限拒绝逻辑处理
        } // 根目录存在性检查结束
        return realWithMissingTail(parent).resolve(path.getFileName()); // 将缺失的尾部追加到可信真实祖先下
    } // 缺失目录真实路径解析结束

    private static boolean validSpaceId(String space) { // 空间编号必须能安全出现在路径与接口参数中
        if (space == null || space.isBlank() || space.length() > 100 || !space.equals(space.trim())) { // 拒绝空白、超长与首尾空格
            return false; // 明确标记无效编号
        } // 基础长度检查结束
        if (space.startsWith(".") || space.contains("/") || space.contains("\\") || space.contains(":") || space.equals(".") || space.equals("..")) { // 编号不能成为隐藏目录或路径片段
            return false; // 拒绝 Git 元数据目录与相对目录别名
        } // 路径字符检查结束
        return space.chars().noneMatch(ch -> ch < 32 || ch == 127); // 控制字符不能进入目录或数据库
    } // 空间编号验证结束

    private static boolean validRelative(String mapped) { // 验证配置只含无上跳的相对目录
        if (mapped == null || mapped.isBlank() || mapped.contains(":")) { // 拒绝空目录与跨平台驱动器或协议前缀
            return false; // 明确标记无效配置
        } // 基础映射格式检查结束
        try { // 路径解析异常也视为配置不合法
            Path relative = Path.of(mapped.replace('\\', '/')); // 使用统一分隔符识别所有目录片段
            if (relative.isAbsolute()) { // 配置不得指定任意绝对目录
                return false; // 拒绝跨出记忆库的绝对路径
            } // 相对路径检查结束
            for (Path part : relative) { // 检查原始片段而不先规范化隐藏上跳
                if (part.toString().equals("..") || part.toString().equals(".") || part.toString().isBlank()) { // 禁止目录上跳与根目录别名
                    return false; // 拒绝含歧义片段的白名单配置
                } // 单个目录片段检查结束
            } // 目录片段遍历结束
            return relative.getNameCount() > 0; // 至少需要一个真实相对目录片段
        } catch (RuntimeException exception) { // 捕获非法路径字符等解析错误
            return false; // 由构造器统一报告配置错误
        } // 路径配置解析结束
    } // 相对目录验证结束

    public boolean isConfigured(String space) { // 配置映射空间不允许通过接口重命名
        return configured.containsKey(space);
    } // 配置空间判断结束

    public synchronized String renameSpace(String space, String newName) { // 只重命名自动发现的普通一级目录
        if (configured.containsKey(space)) {
            throw new HttpException(400, 40001, "配置型空间不支持重命名，请修改配置后重启");
        } // 配置空间检查结束
        if (!validSpaceId(newName) || newName.equalsIgnoreCase("pending") || newName.equalsIgnoreCase("conflicts")) {
            throw new HttpException(400, 40001, "空间名称不合法");
        } // 新名称检查结束
        Map<String, String> current = spaces();
        if (!current.containsKey(space)) {
            throw forbidden(); // 不存在与未授权统一拒绝
        } // 旧空间检查结束
        if (current.containsKey(newName) || current.containsValue(newName)) {
            throw new HttpException(409, 40901, "空间已存在");
        } // 重名检查结束
        Path source = vaultRoot.resolve(space);
        Path target = vaultRoot.resolve(newName);
        try {
            if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(source)) {
                throw forbidden(); // 只允许普通目录
            } // 源目录检查结束
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new HttpException(409, 40901, "目标目录已存在");
            } // 目标检查结束
            try {
                Files.move(source, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException error) {
                Files.move(source, target); // 同卷文件系统回退到普通移动
            } // 移动结束
            discoveredAt = 0; // 立即失效发现缓存
            return newName;
        } catch (IOException | SecurityException error) {
            throw new HttpException(500, 50084, "重命名空间失败，请检查记忆库目录权限");
        } // 移动异常处理结束
    } // 空间重命名结束

    public synchronized void deleteEmptySpace(String space) { // 只删除空目录或仅含 index.md 的目录
        if (configured.containsKey(space)) {
            throw new HttpException(400, 40001, "配置型空间不能删除");
        } // 配置空间检查结束
        if (!spaces().containsKey(space)) {
            throw forbidden(); // 不存在与未授权统一拒绝
        } // 空间存在性检查结束
        Path directory = vaultRoot.resolve(space);
        try {
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(directory)) {
                throw forbidden(); // 链接与普通文件不能当空间删除
            } // 目录检查结束
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
                for (Path entry : entries) {
                    if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) || !entry.getFileName().toString().equalsIgnoreCase("index.md")) {
                        throw new HttpException(409, 40901, "空间非空，请先删除其中的文档与目录");
                    } // 只允许唯一索引文档
                } // 目录项遍历结束
            } // 目录句柄关闭
            Files.deleteIfExists(directory.resolve("index.md"));
            Files.deleteIfExists(directory);
            discoveredAt = 0; // 立即失效发现缓存
        } catch (IOException | SecurityException error) {
            throw new HttpException(500, 50085, "删除空间失败，请检查记忆库目录权限");
        } // 删除异常处理结束
    } // 空间删除结束

    static HttpException forbidden() { // 集中生成统一空间与权限错误
        return new HttpException(403, 40301, "无权访问该空间或权限不足"); // 未知空间、跨空间与权限不足不披露内部差异
    } // 权限异常构造结束
} // 空间白名单解析组件结束
