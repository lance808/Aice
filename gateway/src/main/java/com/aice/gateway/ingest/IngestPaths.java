package com.aice.gateway.ingest; // 声明写入路径与Markdown校验组件所在包
import com.aice.gateway.common.HttpException; // 使用统一路径拒绝与参数错误
import com.aice.gateway.key.SpaceResolver; // 所有空间目录必须由既有解析器确定
import java.io.IOException; // 识别文件与真实路径校验失败
import java.nio.charset.StandardCharsets; // 固定正文的摘要与落盘编码
import java.nio.file.Files; // 检查现存路径和真实目录
import java.nio.file.LinkOption; // 不跟随链接判断路径存在性
import java.nio.file.Path; // 使用平台路径类型
import java.security.MessageDigest; // 计算原始UTF八字节摘要
import java.security.NoSuchAlgorithmException; // 处理标准算法缺失的内部故障
import java.time.LocalDate; // 校验索引日期字段
import java.util.HashSet; // 检测重复前置字段
import java.util.HexFormat; // 将摘要规范为小写十六进制
import java.util.Set; // 固定索引允许字段集合
import org.springframework.beans.factory.annotation.Value; // 读取与空间解析器相同的根目录配置
import org.springframework.stereotype.Component; // 注册安全路径组件
@Component // 将路径校验入口供暂存和审批共同使用
public class IngestPaths { // 每次访问重新检查所有现存目录片段
    private final Path root; // 保存配置中唯一记忆库根目录
    private final SpaceResolver spaces; // 保持空间白名单只有一个来源
    public IngestPaths(SpaceResolver spaces, @Value("${aice.vault.path:../memory-vault}") String vault) { // 注入既有空间解析器与根目录
        this.spaces = spaces; // 不自行复制空间映射
        this.root = Path.of(vault).toAbsolutePath().normalize(); // 固定相对配置的绝对位置
    } // 结束构造
    public Path root() { // 仅向可信Git组件提供根路径
        return root; // 返回规范绝对根目录
    } // 结束根路径读取
    public Path target(String space, String value) { // 只接收空间内无歧义的Markdown相对路径
        if (value == null || value.isBlank() || value.contains("\\") || value.contains(":") || value.contains("\u0000") || value.startsWith("/") || !value.endsWith(".md")) { // 拒绝跨平台绝对路径和非Markdown目标
            throw invalid(); // 不回显用户路径
        } // 结束基本格式校验
        for (String part : value.split("/", -1)) { // 在规范化之前检查每个原始片段
            if (part.isBlank() || part.startsWith(".") || part.endsWith(".") || part.endsWith(" ") || part.equalsIgnoreCase("pending") || part.equalsIgnoreCase("conflicts") || part.startsWith("-") || part.chars().anyMatch(valueChar -> valueChar < 32 || valueChar == 127 || "<>\"|?*".indexOf(valueChar) >= 0) || part.matches("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\\..*)?")) { // 禁止隐藏、控制字符、Windows设备别名与内部暂存区
                throw invalid(); // 拒绝非法目标
            } // 结束片段校验
        } // 结束所有路径片段校验
        Path directory = spaces.resolve(space); // 唯一使用SpaceResolver取得授权空间
        Path target = directory.resolve(value).normalize(); // 将路径限制在授权空间
        checked(directory, target); // 同时阻止符号链接和Windows联接越界
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) { // 现存目标必须是普通文件
            throw invalid(); // 不能用目录或设备代替Markdown
        } // 结束目标类型校验
        return target; // 返回当前已经验证的路径
    } // 结束空间内目标解析
    public Path directory(String space, String value) { // 只接收空间内无歧义的目录相对路径
        if (value == null || value.isBlank() || value.contains("\\") || value.contains(":") || value.contains("\u0000") || value.startsWith("/") || value.endsWith("/") || value.length() > 400) { // 拒绝绝对路径与空片段目录
            throw invalid(); // 不回显用户路径
        } // 结束基本格式校验
        for (String part : value.split("/", -1)) { // 与文档目标使用同一片段规则
            if (part.isBlank() || part.startsWith(".") || part.endsWith(".") || part.endsWith(" ") || part.equalsIgnoreCase("pending") || part.equalsIgnoreCase("conflicts") || part.startsWith("-") || part.chars().anyMatch(valueChar -> valueChar < 32 || valueChar == 127 || "<>\"|?*".indexOf(valueChar) >= 0) || part.matches("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\\..*)?")) { // 禁止隐藏、控制字符、Windows设备别名与内部暂存区
                throw invalid(); // 拒绝非法目录片段
            } // 结束片段校验
        } // 结束所有目录片段校验
        Path parent = spaces.resolve(space); // 唯一使用SpaceResolver取得授权空间
        Path target = parent.resolve(value).normalize(); // 将目录限制在授权空间内
        checked(parent, target); // 同时阻止符号链接和Windows联接越界
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) { // 现存目标必须是普通目录
            throw invalid(); // 不能用文件或设备代替目录
        } // 结束目标类型校验
        return target; // 返回当前已经验证的目录路径
    } // 结束空间内目录解析
    public Path internal(String directory, String id) { // 只供服务器生成的UUID记录使用
        try { // UUID与真实路径失败统一拒绝
            if (!java.util.UUID.fromString(id).toString().equals(id) || !Set.of("pending", "conflicts").contains(directory)) { // 拒绝任意内部目录和非规范编号
                throw invalid(); // 防止磁盘记录位置由客户端指定
            } // 结束内部位置校验
            Path target = root.resolve(directory).resolve(id + ".json"); // 内部正文仅存根目录下的JSON
            checked(root, target); // 重新检查暂存目录未被替换成链接
            return target; // 返回固定内部文件名
        } catch (IllegalArgumentException error) { // UUID解析失败属于非法路径
            throw invalid(); // 统一返回无路径细节的错误
        } // 结束编号错误处理
    } // 结束内部文件解析
    public void checked(Path boundary, Path target) { // 拒绝所有现存链接且用真实路径识别联接
        try { // 文件系统异常采用失败关闭策略
            if (!target.startsWith(boundary) || !boundary.startsWith(root) || Files.isSymbolicLink(root)) { // 字面路径必须保持在配置根目录内
                throw invalid(); // 拒绝根链接与路径逃逸
            } // 结束字面边界校验
            Path realRoot = root.toRealPath(); // 实际业务根目录必须已存在
            Path cursor = root; // 从根目录逐段验证现存路径
            for (Path part : root.relativize(target)) { // 不只检查最终叶子
                cursor = cursor.resolve(part); // 进入下一个路径片段
                if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS) && (Files.isSymbolicLink(cursor) || !cursor.toRealPath().startsWith(realRoot) || !cursor.toRealPath().equals(cursor.toAbsolutePath().normalize()))) { // 联接或其他路径重定向全部拒绝
                    throw invalid(); // 防止库内跨空间链接及库外逃逸
                } // 结束当前真实路径检查
            } // 结束路径遍历
        } catch (IOException | SecurityException error) { // 不能验证的路径一律不访问
            throw invalid(); // 不泄露文件系统位置
        } // 结束路径错误处理
    } // 结束真实路径校验
    public static String hash(byte[] bytes) { // Git文件与暂存正文采用同一摘要算法
        try { // SHA256是JDK必须提供的算法
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); // 返回精确字节的摘要
        } catch (NoSuchAlgorithmException error) { // 缺失算法属于不可恢复运行环境故障
            throw new IllegalStateException("SHA256不可用", error); // 不静默降低校验强度
        } // 结束摘要异常处理
    } // 结束摘要计算
    public static String hash(String content) { // 对外正文按UTF八编码后计算
        return hash(content.getBytes(StandardCharsets.UTF_8)); // 保持写文件与摘要一致
    } // 结束字符串摘要
    public static void markdown(String target, String content) { // 执行导航契约要求的轻量文本检查
        if (content == null || content.isBlank() || content.getBytes(StandardCharsets.UTF_8).length > 2 * 1024 * 1024 || content.indexOf('\u0000') >= 0) { // 拒绝空正文、二进制标记和超大正文
            throw new IllegalArgumentException("content必须为非空且不超过2MiB的Markdown文本"); // 参数错误不包含正文
        } // 结束正文大小校验
        int headings = 0; // 统计围栏外一级标题
        char fence = 0; // 保存当前代码围栏字符
        int fenceLength = 0; // 结束围栏不得短于开始围栏
        String previous = ""; // Setext一级标题必须拥有前一行实际正文
        for (String line : content.split("\\R", -1)) { // 按文本行检查Markdown标题
            String trimmed = line.stripLeading(); // 允许代码围栏前最多三个缩进空格
            int indent = line.length() - trimmed.length(); // 四空格缩进视为代码块
            char marker = trimmed.startsWith("```") ? '`' : trimmed.startsWith("~~~") ? '~' : 0; // 同时支持反引号与波浪围栏
            int length = 0; // 计算围栏连续字符长度
            while (marker != 0 && length < trimmed.length() && trimmed.charAt(length) == marker) { // 获取完整围栏长度
                length++; // 累计围栏字符
            } // 结束长度计算
            if (indent <= 3 && marker != 0 && fence == 0) { // 只在非代码状态开启围栏
                fence = marker; // 保存围栏种类
                fenceLength = length; // 保存开始围栏长度
            } else if (indent <= 3 && marker == fence && fence != 0 && length >= fenceLength && trimmed.substring(length).isBlank()) { // 只允许相同且足够长的围栏结束
                fence = 0; // 返回正文状态
            } else if (fence == 0 && indent <= 3 && trimmed.matches("#(?:\\s.*|$)")) { // 代码围栏和缩进代码中的井号不计入标题
                headings++; // 累计真实一级标题
            } else if (fence == 0 && indent <= 3 && trimmed.matches("=+\\s*") && !previous.isBlank() && !previous.startsWith("#") && !previous.matches("[-=]+")) { // 正文后的等号下划线同样形成一级标题
                headings++; // Setext标题也纳入总数约束
            } // 结束当前行分类
            previous = fence == 0 && indent <= 3 ? trimmed : ""; // 围栏和缩进代码不作为下划线标题前文
        } // 结束所有正文检查
        if (headings > 1) { // 契约允许零或一个一级标题
            throw new IllegalArgumentException("Markdown只能有至多一个一级标题"); // 拒绝双标题
        } // 结束标题数量检查
        String fileName = target.substring(target.lastIndexOf('/') + 1); // 统一索引写法同时兼容旧 _index.md
        if (fileName.equals("index.md") || fileName.equals("_index.md")) { // 仅索引文档额外要求frontmatter
            String[] lines = content.split("\\R", -1); // 逐行读取有限字段
            if (!lines[0].equals("---")) { // 索引必须以frontmatter开始
                throw new IllegalArgumentException("index.md必须包含frontmatter"); // 拒绝缺失导航字段
            } // 结束起始分隔符检查
            Set<String> found = new HashSet<>(); // 禁止重复字段和额外字段
            boolean ended = false; // 必须存在结束分隔符
            for (int i = 1; i < lines.length; i++) { // 在frontmatter内检查字段
                if (lines[i].equals("---")) { // 找到前置元数据结束行
                    ended = true; // 标记完整frontmatter
                    break; // 正文不继续按字段解析
                } // 结束分隔符判断
                String[] pair = lines[i].split(":", 2); // 只允许简单单行字段形式
                if (pair.length != 2 || !Set.of("summary", "tags", "last_updated").contains(pair[0]) || !found.add(pair[0])) { // 拒绝未知字段、重复字段和复杂结构
                    throw new IllegalArgumentException("frontmatter必须只含summary/tags/last_updated三个单行字段"); // 明确受支持的简易文本格式
                } // 结束字段名称校验
                String value = pair[1].trim(); // 读取字段值并去除格式空格
                if (pair[0].equals("summary") && (value.replaceAll("^[\"']|[\"']$", "").isBlank() || value.replaceAll("^[\"']|[\"']$", "").length() > 50) || pair[0].equals("tags") && !value.matches("\\[.*\\]")) { // 摘要最多五十字且标签必须为内联数组
                    throw new IllegalArgumentException("summary不能为空且最多50字，tags必须为数组"); // 保持导航字段可用
                } // 结束摘要与标签验证
                if (pair[0].equals("last_updated")) { // 日期字段必须是实际存在的日历日期
                    try { // 将解析错误转换为参数错误
                        LocalDate.parse(value.replaceAll("^[\"']|[\"']$", "")); // 接受普通或加引号的ISO日期
                    } catch (java.time.format.DateTimeParseException error) { // 无效日期不可进入真相源
                        throw new IllegalArgumentException("last_updated必须为YYYY-MM-DD日期"); // 返回不含用户正文的提示
                    } // 结束日期错误处理
                } // 结束日期字段检查
            } // 结束元数据字段遍历
            if (!ended || found.size() != 3) { // 三个必需字段必须全部出现
                throw new IllegalArgumentException("frontmatter必须完整包含三个导航字段"); // 拒绝残缺索引
            } // 结束完整性校验
        } // 结束索引专用验证
    } // 结束Markdown规则检查
    private static HttpException invalid() { // 统一路径拒绝响应
        return new HttpException(400, 40071, "目标路径不合法或含链接"); // 不向外泄露真实目录
    } // 结束异常构造
} // 结束安全路径与Markdown组件
