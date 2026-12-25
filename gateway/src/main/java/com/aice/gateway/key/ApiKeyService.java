package com.aice.gateway.key; // 声明密钥生命周期业务组件所在包

import com.aice.gateway.common.HttpException; // 引入统一认证与资源异常
import com.aice.gateway.auth.UserContext; // 复用请求级空间权限记录
import java.nio.charset.StandardCharsets; // 引入密钥摘要的固定编码
import java.security.MessageDigest; // 引入安全散列算法入口
import java.security.NoSuchAlgorithmException; // 引入算法不可用异常类型
import java.security.SecureRandom; // 引入密码学安全随机数生成器
import java.util.ArrayList; // 收集规范化后的空间权限
import java.util.Base64; // 引入密钥随机字节的传输编码
import java.util.HexFormat; // 引入摘要的十六进制编码工具
import java.util.LinkedHashMap; // 保持空间授权顺序
import java.util.LinkedHashSet; // 去重能力并保持展示顺序
import java.util.List; // 引入元数据列表类型
import java.util.Map; // 表达按空间授权集合
import java.util.Set; // 校验支持的能力枚举
import org.springframework.jdbc.core.JdbcTemplate; // 引入参数化数据库访问模板
import org.springframework.jdbc.core.RowMapper; // 引入数据库行映射契约
import org.springframework.stereotype.Service; // 引入业务组件注册注解
import org.springframework.transaction.annotation.Transactional; // 引入生命周期写入事务边界

@Service // 将密钥服务交给容器统一注入
public class ApiKeyService { // 负责安全生成、仅摘要存储、认证与归属吊销
    public record SpacePermission(String space, List<String> caps) {} // 单个空间的显式能力集合
    public record CreateRequest(String scope, String space, List<SpacePermission> spacePermissions) { // 创建请求支持旧单空间与新按空间授权
        public CreateRequest(String scope, String space) { // 保留既有调用和 JSON 旧格式
            this(scope, space, null);
        } // 结束兼容构造
    } // 结束创建请求
    public record PermissionSummary(String space, String scope, List<SpacePermission> spacePermissions, String capabilities) {} // 规范化后的空间权限
    public record Metadata(long id, String prefix, String scope, String space, boolean revoked, String createdAt, String updatedAt) {} // 可公开元数据不包含摘要或明文
    public record Created(long id, String key, String prefix, String scope, String space, boolean revoked, String createdAt, String updatedAt) {} // 创建响应是唯一包含明文密钥的返回类型
    public record Identity(long id, long userId, String space, String scope, String capabilities, Map<String, UserContext.SpaceGrant> spaceGrants) {} // 认证后传递空间、粗粒度档位与按空间权限
    private static final String PUBLIC_COLUMNS = "id, prefix, scope, space, revoked, created_at, updated_at"; // 公开查询显式排除摘要列
    private static final RowMapper<Metadata> METADATA_ROW = (result, row) -> new Metadata(result.getLong("id"), result.getString("prefix"), result.getString("scope"), result.getString("space"), result.getBoolean("revoked"), result.getString("created_at"), result.getString("updated_at")); // 只映射允许对外展示的元数据
    private final SecureRandom random = new SecureRandom(); // 复用线程安全的密码学安全随机源
    private final JdbcTemplate jdbc; // 保存数据库访问依赖
    private final SpaceResolver resolver; // 保存空间白名单校验依赖
    private final RateLimitInterceptor limiter; // 保存吊销时清理令牌桶的依赖

    public ApiKeyService(JdbcTemplate jdbc, SpaceResolver resolver, RateLimitInterceptor limiter) { // 通过构造器注入数据库与授权组件
        this.jdbc = jdbc; // 保存参数化数据库模板
        this.resolver = resolver; // 保存统一空间解析入口
        this.limiter = limiter; // 保存令牌桶生命周期清理入口
    } // 密钥业务服务初始化结束

    @Transactional // 创建与读取返回元数据在同一事务内完成
    public Created create(long userId, CreateRequest body) { // 创建用户拥有的单空间密钥
        if (body == null || (!("read".equals(body.scope()) || "write".equals(body.scope())) && (body.spacePermissions() == null || body.spacePermissions().isEmpty()))) { // 新格式可由各空间能力推导档位
            throw new HttpException(400, 40001, "scope必须为read或write"); // 不将请求体或密钥内容带入错误
        } // 权限参数检查结束
        PermissionSummary summary = summarize(body.spacePermissions()); // 先规范化新格式并校验空间
        String scope;
        String space;
        if (summary != null) { // 新格式以按空间授权为准
            scope = summary.scope();
            space = summary.space();
        } else { // 旧格式保持原有的单空间与通配符语义
            if (body.space() == null || body.space().isBlank()) { // 创建请求必须明确指定逻辑空间而不能省略或只传空白
                throw new HttpException(400, 40001, "space不能为空"); // 缺失必填字段属于请求格式错误
            } // 必填空间参数检查结束
            if ("*".equals(body.space())) { // 星号表示显式授权全部已配置空间
                if (resolver.spaces().isEmpty()) { // 没有任何配置空间时通配绑定没有意义
                    throw SpaceResolver.forbidden(); // 保持空间白名单拒绝语义
                } // 空白名单检查结束
            } else { // 普通 Key 仍只能绑定一个现存空间
                resolver.requireAllowed(body.space()); // 非空但未知的空间统一返回权限不足
            } // 空间绑定检查结束
            scope = body.scope();
            space = body.space();
        } // 结束空间与档位推导
        byte[] bytes = new byte[32]; // 使用二百五十六位随机熵生成密钥
        random.nextBytes(bytes); // 填充密码学安全随机字节
        String plaintext = "ak_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); // 生成适合请求头传输的无填充密钥
        String prefix = plaintext.substring(0, 11); // 仅保存少量可展示前缀以辨认密钥
        Long id = jdbc.queryForObject("INSERT INTO api_key (user_id, key_hash, prefix, scope, space, capabilities_json) VALUES (?, ?, ?, ?, ?, ?) RETURNING id", Long.class, userId, hash(plaintext), prefix, scope, space, summary == null ? "[]" : summary.capabilities()); // 只将安全摘要和公开元数据写入数据库
        if (id == null) { // 插入成功却缺失标识时禁止返回不完整资源
            throw new IllegalStateException("创建密钥失败"); // 触发事务回滚且不输出任何密钥内容
        } // 新主键检查结束
        if (summary != null) { // 新格式在同一事务写入按空间权限
            replaceSpacePermissions(id, summary.spacePermissions());
        } // 结束空间权限写入
        Metadata metadata = owned(userId, id); // 在同一事务内读取数据库生成的时间戳
        return new Created(metadata.id(), plaintext, metadata.prefix(), metadata.scope(), metadata.space(), metadata.revoked(), metadata.createdAt(), metadata.updatedAt()); // 仅此处将明文交给当前创建响应
    } // 密钥创建结束

    public PermissionSummary summarize(List<SpacePermission> values) { // 校验并规范化按空间权限
        if (values == null || values.isEmpty()) {
            return null;
        }
        Map<String, Set<String>> normalized = new LinkedHashMap<>(); // 保持请求空间顺序
        for (SpacePermission value : values) {
            if (value == null || value.space() == null || value.space().isBlank() || "*".equals(value.space())) {
                throw new HttpException(400, 40001, "spacePermissions中的space必须为具体空间编号");
            }
            resolver.requireAllowed(value.space()); // 空间必须在当前白名单中
            Set<String> caps = new LinkedHashSet<>();
            if (value.caps() != null) {
                for (String cap : value.caps()) {
                    String text = cap == null ? "" : cap.trim().toLowerCase(java.util.Locale.ROOT);
                    if (!Set.of("read", "write", "delete").contains(text)) {
                        throw new HttpException(400, 40001, "空间能力仅支持read、write与delete");
                    }
                    caps.add(text);
                }
            }
            if (caps.isEmpty()) {
                throw new HttpException(400, 40001, "每个空间至少选择一项能力");
            }
            if (caps.contains("write") || caps.contains("delete")) {
                caps.add("read"); // 写入与删除隐含读取
            }
            if (normalized.containsKey(value.space())) {
                throw new HttpException(400, 40001, "spacePermissions不能重复授权同一空间");
            }
            normalized.put(value.space(), caps);
        }
        boolean writer = normalized.values().stream().anyMatch(caps -> caps.contains("write") || caps.contains("delete"));
        String scope = writer ? "write" : "read";
        String space = normalized.size() == 1 ? normalized.keySet().iterator().next() : "*";
        List<SpacePermission> permissions = new ArrayList<>();
        Set<String> union = new LinkedHashSet<>();
        for (Map.Entry<String, Set<String>> entry : normalized.entrySet()) {
            permissions.add(new SpacePermission(entry.getKey(), List.copyOf(entry.getValue())));
            union.addAll(entry.getValue());
        }
        String capabilities = capabilities(union);
        return new PermissionSummary(space, scope, permissions, capabilities);
    } // 结束权限规范化

    public void replaceSpacePermissions(long keyId, List<SpacePermission> permissions) { // 用完整集合替换一个令牌的空间权限
        jdbc.update("DELETE FROM api_key_space WHERE key_id=?", keyId);
        for (SpacePermission permission : permissions) {
            List<String> caps = permission.caps() == null ? List.of() : permission.caps();
            boolean write = caps.contains("write") || caps.contains("delete");
            boolean delete = caps.contains("delete");
            boolean read = caps.contains("read") || write || delete;
            jdbc.update("INSERT INTO api_key_space(key_id,space,can_read,can_write,can_delete) VALUES(?,?,?,?,?)",
                    keyId, permission.space(), read ? 1 : 0, write ? 1 : 0, delete ? 1 : 0);
        }
    } // 结束空间权限替换

    public List<Metadata> list(long userId) { // 列出当前用户所有密钥状态供管理页面展示
        return jdbc.query("SELECT " + PUBLIC_COLUMNS + " FROM api_key WHERE user_id = ? ORDER BY id DESC", METADATA_ROW, userId); // 显式字段与用户条件阻止摘要及跨用户数据泄露
    } // 密钥元数据列表结束

    @Transactional // 归属校验与吊销更新在一个事务中执行
    public void revoke(long userId, long id) { // 幂等吊销用户拥有的密钥
        owned(userId, id); // 不存在与非所属资源均返回相同的未找到状态
        jdbc.update("UPDATE api_key SET revoked = 1, updated_at = strftime('%Y-%m-%dT%H:%M:%fZ','now') WHERE id = ? AND user_id = ? AND revoked = 0", id, userId); // 仅首次吊销更新时间且始终包含归属条件
        limiter.revoke(id); // 主动删除吊销密钥的限流桶以释放内存
    } // 密钥吊销结束

    public Identity authenticate(String plaintext) { // 验证密钥格式和库内有效状态但不回传敏感材料
        if (plaintext == null || !plaintext.matches("ak_[A-Za-z0-9_-]{43}")) { // 限制输入为系统生成的二百五十六位编码格式
            throw unauthorized(); // 所有密钥格式错误统一返回认证失败
        } // 密钥格式检查结束
        List<Identity> found = jdbc.query("SELECT k.id, k.user_id, k.space, k.scope, k.capabilities_json FROM api_key k LEFT JOIN tool t ON t.id = k.tool_id WHERE k.key_hash = ? AND k.revoked = 0 AND (k.tool_id IS NULL OR (t.id IS NOT NULL AND t.status = 'connected'))", (result, row) -> new Identity(result.getLong("id"), result.getLong("user_id"), result.getString("space"), result.getString("scope"), result.getString("capabilities_json"), Map.of()), hash(plaintext)).stream().map(identity -> new Identity(identity.id(), identity.userId(), identity.space(), identity.scope(), identity.capabilities(), spaceGrants(identity.id()))).toList(); // 在认证时加载按空间权限
        if (found.isEmpty()) { // 错误与已吊销密钥不向外区分
            throw unauthorized(); // 不在异常中包含原始输入
        } // 密钥有效状态检查结束
        Identity identity = found.getFirst(); // 唯一摘要索引保证最多一条身份
        if (!"*".equals(identity.space())) { // 全部空间绑定不依赖单一空间目录
            resolver.requireAllowed(identity.space()); // 配置移除空间后已有密钥也立即失去空间访问能力
        } // 空间绑定检查结束
        if (!("read".equals(identity.scope()) || "write".equals(identity.scope()))) { // 防御数据库外部修改产生非法权限值
            throw unauthorized(); // 非法权限身份不得进入业务链路
        } // 存储权限枚举检查结束
        return identity; // 返回无密钥明文与摘要的认证身份
    } // 密钥认证结束

    private Map<String, UserContext.SpaceGrant> spaceGrants(long keyId) { // 只读取当前令牌的显式空间权限
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT space,can_read,can_write,can_delete FROM api_key_space WHERE key_id=? ORDER BY space", keyId);
        Map<String, UserContext.SpaceGrant> grants = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String space = String.valueOf(row.get("space"));
            grants.put(space, new UserContext.SpaceGrant(space,
                    number(row.get("can_read")) > 0,
                    number(row.get("can_write")) > 0,
                    number(row.get("can_delete")) > 0));
        }
        return Map.copyOf(grants);
    } // 结束空间权限读取

    public List<SpacePermission> spacePermissions(long keyId) { // 供工具页读取当前令牌的权限集合
        return jdbc.queryForList("SELECT space,can_read,can_write,can_delete FROM api_key_space WHERE key_id=? ORDER BY space", keyId).stream()
                .map(row -> new SpacePermission(String.valueOf(row.get("space")),
                        capabilities(number(row.get("can_read")) > 0, number(row.get("can_write")) > 0, number(row.get("can_delete")) > 0)))
                .toList();
    } // 结束工具权限读取

    private static List<String> capabilities(boolean read, boolean write, boolean delete) {
        List<String> caps = new ArrayList<>();
        if (read || write || delete) caps.add("read");
        if (write || delete) caps.add("write");
        if (delete) caps.add("delete");
        return caps;
    } // 结束能力集合构造

    private static String capabilities(Set<String> caps) { // 序列化全局能力集合供旧字段使用
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(caps);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            return "[]";
        }
    } // 结束能力序列化

    private static int number(Object value) {
        return value instanceof Number number ? number.intValue() : 0;
    } // 结束数据库整数转换

    private Metadata owned(long userId, long id) { // 统一验证资源归属而不暴露他人密钥是否存在
        return jdbc.query("SELECT " + PUBLIC_COLUMNS + " FROM api_key WHERE id = ? AND user_id = ?", METADATA_ROW, id, userId).stream().findFirst().orElseThrow(() -> new HttpException(404, 40401, "密钥不存在")); // 所属用户条件与查询一起执行
    } // 归属校验结束

    private static String hash(String plaintext) { // 对完整密钥生成固定算法摘要
        try { // 标准运行时必须提供安全散列算法
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(plaintext.getBytes(StandardCharsets.UTF_8))); // 保存小写十六进制摘要而不保留原始字节
        } catch (NoSuchAlgorithmException exception) { // 算法缺失属于运行时故障而非认证输入错误
            throw new IllegalStateException("安全摘要算法不可用"); // 不将密钥或摘要带入异常链
        } // 摘要算法错误处理结束
    } // 安全摘要计算结束

    private static HttpException unauthorized() { // 统一生成无敏感细节的密钥认证异常
        return new HttpException(401, 40101, "认证失败，请重新登录"); // 与现有登录令牌认证失败保持一致
    } // 认证异常构造结束
} // 密钥生命周期服务结束
