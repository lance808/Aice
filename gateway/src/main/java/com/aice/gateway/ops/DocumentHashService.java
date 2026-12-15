package com.aice.gateway.ops; // 声明只读摘要服务所在包

import com.aice.gateway.common.HttpException; // 统一业务错误
import com.aice.gateway.ingest.IngestPaths; // 复用路径边界与摘要算法
import com.aice.gateway.key.SpaceResolver; // 复用空间白名单与真实目录
import java.io.IOException; // 处理受限读取失败
import java.nio.ByteBuffer; // 有不读取正文的有界读取
import java.nio.channels.SeekableByteChannel; // 显式控制读取量与链接
import java.nio.file.Files; // 查询存在性与隐藏属性
import java.nio.file.LinkOption; // 不跟随叶子链接
import java.nio.file.Path; // 平台路径类型
import java.nio.file.StandardOpenOption; // 只读打开
import java.util.Arrays; // 复制实际读取字节
import java.util.LinkedHashMap; // 保持稳定字段顺序
import java.util.Map; // 返回摘要结果
import java.util.Set; // 固定打开选项
import org.springframework.stereotype.Service; // 注册共享服务

@Service // 只向授权身份返回摘要，不返回正文
public class DocumentHashService { // 外部 AI 用它在更新已有文档前取得 baseHash
    private static final int MAX_BYTES = 2 * 1024 * 1024; // 与正文读取使用同一大小上限
    private final SpaceResolver resolver; // 唯一空间白名单入口
    private final IngestPaths paths; // 唯一路径与 Markdown 边界入口

    public DocumentHashService(SpaceResolver resolver, IngestPaths paths) { // 只注入既有安全组件
        this.resolver = resolver; // 不复制空间映射
        this.paths = paths; // 不复制路径规则
    } // 服务初始化结束

    public Map<String, Object> hash(String space, String value) { // 返回路径存在性与当前 SHA256
        Path root = resolver.resolve(space).toAbsolutePath().normalize(); // 固定授权空间边界
        try { // 文件系统异常统一映射为权限拒绝
            Path target = paths.target(space, value); // 拒绝上跳、绝对路径、隐藏目录与非 Markdown
            checked(root, target); // 复查空间根与全部现存片段的真实位置
            Path cursor = root; // 单独检查平台隐藏属性
            for (Path part : root.relativize(target)) { // 逐层检查隐藏文件与隐藏父目录
                cursor = cursor.resolve(part); // 进入下一片段
                if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS) && Files.isHidden(cursor)) { // 隐藏项不公开
                    throw forbidden(); // 与正文读取保持相同拒绝
                } // 隐藏检查结束
            } // 片段遍历结束
            boolean exists = Files.exists(target, LinkOption.NOFOLLOW_LINKS); // 新文件允许不存在
            Map<String, Object> result = new LinkedHashMap<>(); // 稳定字段顺序
            result.put("path", value.replace('\\', '/')); // 只返回空间内相对路径
            result.put("exists", exists); // 客户端据此决定 baseHash 是否为空
            result.put("hash", exists ? IngestPaths.hash(read(target)) : null); // 只返回摘要不返回正文
            return result; // 结束摘要结果
        } catch (HttpException error) { // 参数错误在只读入口统一视为权限拒绝
            if (error.getStatus() == 400) { // 与 VaultController 的只读语义保持一致
                throw forbidden(); // 不泄露具体拒绝原因
            } // 参数状态转换结束
            throw error; // 正文超限等明确状态原样保留
        } catch (IOException | SecurityException error) { // 无法验证的路径失败关闭
            throw forbidden(); // 不返回磁盘路径
        } // 异常处理结束
    } // 摘要查询结束

    private void checked(Path root, Path target) throws IOException { // 与只读控制器使用相同真实路径规则
        try { // 复用写入校验器的链接检查
            paths.checked(root, target); // 逐段验证现存路径
        } catch (HttpException error) { // 既有校验器语义转换为只读拒绝
            throw forbidden(); // 不暴露内部路径
        } // 校验异常处理结束
        if (Files.isSymbolicLink(root) || Files.exists(root, LinkOption.NOFOLLOW_LINKS) && !root.toRealPath().equals(root)) { // 空间根本身不得重定向
            throw forbidden(); // 阻止根链接
        } // 根检查结束
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && (Files.isSymbolicLink(target) || !target.toRealPath().equals(target.toAbsolutePath().normalize()) || !target.toRealPath().startsWith(root))) { // 目标必须真实位于空间内
            throw forbidden(); // 阻止联接与库内跨空间链接
        } // 目标检查结束
    } // 真实路径校验结束

    private static byte[] read(Path target) throws IOException { // 只读摘要也需要同一大小上限
        try (SeekableByteChannel channel = Files.newByteChannel(target, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) { // 不跟随叶子链接
            if (channel.size() > MAX_BYTES) { // 先拒绝明显超大文件
                throw new HttpException(413, 41383, "文档超过2MiB读取上限"); // 与正文接口保持相同上限
            } // 初始大小检查结束
            ByteBuffer buffer = ByteBuffer.allocate(MAX_BYTES + 1); // 额外一字节检测增长
            while (buffer.hasRemaining() && channel.read(buffer) != -1) { // 有界读取
                if (buffer.position() > MAX_BYTES) { // 读取期间增长
                    throw new HttpException(413, 41383, "文档超过2MiB读取上限"); // 不返回截断摘要
                } // 运行时检查结束
            } // 读取结束
            return Arrays.copyOf(buffer.array(), buffer.position()); // 只复制实际字节
        } // 通道关闭
    } // 有界读取结束

    private static HttpException forbidden() { // 统一只读拒绝响应
        return new HttpException(403, 40382, "无权读取该文档或目录"); // 不泄露磁盘路径
    } // 拒绝异常构造结束
} // 只读摘要服务结束
