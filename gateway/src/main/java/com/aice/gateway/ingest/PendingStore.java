package com.aice.gateway.ingest; // 声明受保护暂存JSON存储组件
import com.fasterxml.jackson.databind.ObjectMapper; // 使用应用JSON序列化
import java.io.IOException; // 明确传播落盘与权限设置失败
import java.nio.ByteBuffer; // 将JSON字节写入可强制同步的通道
import java.nio.channels.FileChannel; // 在原子改名前将正文同步到磁盘
import java.nio.file.Files; // 创建受保护目录与原子文件
import java.nio.file.LinkOption; // 权限与文件类型检查不跟随链接
import java.nio.file.Path; // 描述暂存文件位置
import java.nio.file.StandardCopyOption; // 强制使用原子改名
import java.nio.file.StandardOpenOption; // 以新建方式防止覆盖临时文件
import java.nio.file.attribute.AclEntry; // Windows平台设置仅当前用户可读写的访问控制项
import java.nio.file.attribute.AclEntryPermission; // 声明当前用户所需权限集合
import java.nio.file.attribute.AclEntryType; // 使用允许型访问控制项
import java.nio.file.attribute.AclFileAttributeView; // 获取Windows原生访问控制视图
import java.nio.file.attribute.PosixFilePermissions; // 在支持平台使用所有者权限
import java.util.EnumSet; // 构造完整用户权限集合
import java.util.List; // 设置唯一受信任用户ACL
import java.util.UUID; // 为写入临时文件分配不可预测名称
import org.springframework.stereotype.Component; // 注册JSON存储组件
@Component // 正文仅落在忽略目录中的受保护JSON
public class PendingStore { // 原子改名不可用时拒绝降级为非原子写入
    public record Payload(String id, long userId, Long keyId, String clientId, String space, String targetPath, String baseHash, String contentHash, long docId, String content) {} // 正文与可信元数据一起存储并在读取时逐字段核对
    private final IngestPaths paths; // 保存固定目录校验器
    private final ObjectMapper json; // 保存JSON编解码契约
    public PendingStore(IngestPaths paths, ObjectMapper json) { // 通过构造器注入受信任依赖
        this.paths = paths; // 所有文件路径都通过同一校验
        this.json = json; // 避免另建不一致的序列化配置
    } // 结束构造
    public void write(Payload payload) throws IOException { // 将服务器产生的暂存记录原子写入
        writeJson("pending", payload.id(), payload); // 固定暂存目录而不接受外部路径
    } // 结束暂存写入
    public void writeJson(String directory, String id, Object value) throws IOException { // 用于暂存和冲突JSON的共用保护操作
        Path destination = paths.internal(directory, id); // 先校验现存祖先避免目录创建穿过链接
        Files.createDirectories(destination.getParent()); // 只创建内部受控目录
        paths.internal(directory, id); // 创建之后重新核对真实路径
        protect(destination.getParent(), true); // 限制目录读取和列举权限
        Path temporary = destination.resolveSibling(id + "." + UUID.randomUUID() + ".tmp"); // 防止并发写入共享临时名称
        try { // 成功和失败都清理尚未改名的临时文件
            Files.createFile(temporary); // 不覆盖任何已有临时文件
            protect(temporary, false); // 写入敏感正文之前收紧权限
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { // 独占当前新建文件写入
                ByteBuffer bytes = ByteBuffer.wrap(json.writeValueAsBytes(value)); // 在内存编码受保护内容
                while (bytes.hasRemaining()) { // FileChannel可能单次只写入一部分
                    channel.write(bytes); // 写完全部JSON字节
                } // 结束完整写入
                channel.force(true); // 改名前同步正文与文件元数据
            } // 关闭文件句柄以兼容Windows原子移动
            paths.internal(directory, id); // 移动前再次验证目录边界
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); // 只接受文件系统支持的原子替换
        } finally { // 不保留包含正文的半成品文件
            Files.deleteIfExists(temporary); // 删除的路径是本方法刚创建并确认的临时文件
        } // 结束临时文件清理
    } // 结束受保护原子JSON落盘
    public Payload read(StagedIngest row) throws IOException { // 磁盘记录不是授权来源而只保存候选内容
        Path source = paths.internal("pending", row.id()); // UUID来自数据库记录
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || Files.size(source) > 13 * 1024 * 1024) { // 拒绝链接、设备和超大篡改记录
            throw new IOException("暂存文件缺失或不合法"); // 不读取任意外部文件
        } // 结束文件类型和长度校验
        Payload payload = json.readValue(Files.readAllBytes(source), Payload.class); // 解析本次临时记录
        if (payload == null || !row.id().equals(payload.id()) || row.userId() != payload.userId() || !java.util.Objects.equals(row.keyId(), payload.keyId()) || !row.clientId().equals(payload.clientId()) || !row.space().equals(payload.space()) || !row.targetPath().equals(payload.targetPath()) || !java.util.Objects.equals(row.baseHash(), payload.baseHash()) || !row.contentHash().equals(payload.contentHash()) || row.docId() != payload.docId() || payload.content() == null || !row.contentHash().equals(IngestPaths.hash(payload.content()))) { // 完整核对归属、空间、路径和实际正文摘要
            throw new IOException("暂存文件与数据库元数据不符"); // 不信任攻击者修改的磁盘身份或正文
        } // 结束数据库绑定核验
        paths.target(row.space(), row.targetPath()); // 读取前同样验证空间路径没有被链接替换
        IngestPaths.markdown(row.targetPath(), payload.content()); // 再验证正文规则防止存储篡改绕过
        return payload; // 返回绑定数据库的可信内容
    } // 结束暂存读取
    public void delete(String id) throws IOException { // 仅用于数据库暂存失败后的本次文件补偿
        Path source = paths.internal("pending", id); // 验证将删除的绝对目标
        Files.deleteIfExists(source); // 只删除当前服务器生成的UUID记录
    } // 结束暂存失败补偿
    private void protect(Path path, boolean directory) throws IOException { // 敏感正文在所有支持平台仅授予进程用户权限
        if (Files.getFileAttributeView(path, java.nio.file.attribute.PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS) != null) { // 类Unix平台使用标准所有者权限
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------")); // 目录仅所有者进入且文件仅所有者读写
        } else { // Windows平台使用实际ACL而非无效POSIX模拟
            AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS); // 不跟随链接读取ACL
            if (view == null) { // 无法保护权限时拒绝落盘敏感内容
                throw new IOException("文件系统不支持受保护暂存"); // 不允许静默产生世界可读正文
            } // 结束ACL支持检查
            var principal = path.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(System.getProperty("user.name")); // 获取当前运行用户身份
            view.setAcl(List.of(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(principal).setPermissions(EnumSet.allOf(AclEntryPermission.class)).build())); // 仅保留当前进程用户的访问授权
        } // 结束平台权限分支
    } // 结束保护权限设置
} // 结束受保护JSON存储
