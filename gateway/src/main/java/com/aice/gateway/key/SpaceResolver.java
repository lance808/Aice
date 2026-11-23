package com.aice.gateway.key; // 声明空间白名单与目录解析组件所在包

import com.aice.gateway.common.HttpException; // 引入统一空间拒绝异常
import java.io.IOException; // 引入真实目录解析的受检异常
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
    private final Path vaultRoot; // 保存记忆库的绝对规范根目录
    private final Map<String, String> spaces; // 保存不可变空间白名单

    public SpaceResolver(@Value("${aice.vault.path:../memory-vault}") String vaultPath, Environment environment) { // 通过构造器读取根目录与完整空间映射
        this.vaultRoot = Path.of(vaultPath).toAbsolutePath().normalize(); // 将相对根目录固定为应用工作目录下的绝对路径
        Map<String, String> configured = Binder.get(environment).bind("aice.spaces", Bindable.mapOf(String.class, String.class)).orElse(Map.of("personal", "个人")); // 未配置空间时使用个人空间默认映射
        Map<String, String> checked = new LinkedHashMap<>(); // 收集经过结构校验的配置
        configured.forEach((space, mapped) -> { // 逐项验证空间名称与相对目录
            if (space == null || space.isBlank() || !space.equals(space.trim()) || space.contains("/") || space.contains("\\") || space.equals(".") || space.equals("..")) { // 空间标识不得含路径分隔符或相对目录别名
                throw new IllegalStateException("aice.spaces包含不合法的空间标识"); // 在启动阶段明确拒绝无效白名单
            } // 空间名称配置检查结束
            if (!validRelative(mapped)) { // 白名单映射必须是纯相对目录且不得包含上跳片段
                throw new IllegalStateException("aice.spaces必须配置记忆库内的相对目录"); // 不将配置目录内容泄露到业务响应
            } // 映射目录结构检查结束
            checked.put(space, mapped); // 保留配置中的逻辑空间与展示目录映射
        }); // 空间配置遍历结束
        this.spaces = Collections.unmodifiableMap(checked); // 禁止调用方修改授权边界
    } // 空间解析器构造结束

    public String requireAllowed(String space) { // 检查空间白名单与真实目录边界并返回配置中的相对目录
        String mapped = space == null ? null : spaces.get(space); // 精确匹配空间名称而不接受任意目录输入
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

    public Map<String, String> spaces() { // 暴露配置白名单供受信任业务读取
        return spaces; // 返回不可变映射以防运行时扩大授权范围
    } // 空间映射读取结束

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

    static HttpException forbidden() { // 集中生成统一空间与权限错误
        return new HttpException(403, 40301, "无权访问该空间或权限不足"); // 未知空间、跨空间与权限不足不披露内部差异
    } // 权限异常构造结束
} // 空间白名单解析组件结束
