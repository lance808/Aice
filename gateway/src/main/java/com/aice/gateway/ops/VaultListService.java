package com.aice.gateway.ops; // 只读目录枚举服务

import com.aice.gateway.common.HttpException; // 复用统一业务异常
import com.aice.gateway.ingest.IngestPaths; // 复用路径与链接安全边界
import com.aice.gateway.key.SpaceResolver; // 空间白名单解析
import java.io.BufferedReader; // 只读正文前部提取摘要
import java.io.IOException; // 文件系统错误
import java.nio.charset.StandardCharsets; // 固定 UTF-8
import java.nio.file.DirectoryStream; // 流式列目录
import java.nio.file.Files; // 只读元数据
import java.nio.file.LinkOption; // 不跟随链接
import java.nio.file.Path; // 路径
import java.time.Instant; // 回退文件时间
import java.time.LocalDate; // 验证 frontmatter 日期
import java.time.ZoneId; // 系统时区
import java.time.format.DateTimeParseException; // 日期解析失败
import java.util.ArrayList; // 收集条目
import java.util.Comparator; // 稳定排序
import java.util.LinkedHashMap; // 可空字段
import java.util.List; // 条目列表
import java.util.Locale; // 忽略大小写比较扩展名
import java.util.Map; // 返回对象
import org.springframework.stereotype.Service; // 注册只读服务

@Service // 只返回空间内相对路径与摘要，不返回正文或绝对路径
public class VaultListService {
    private static final int MAX_ENTRIES = 5000; // 单次扫描安全上限
    private static final int MAX_READ = 64 * 1024; // 提取摘要读取的字符上限
    private record Meta(String title, String summary, String updatedAt) {} // 文件或索引的轻量元数据

    private final SpaceResolver resolver;
    private final IngestPaths paths;

    public VaultListService(SpaceResolver resolver, IngestPaths paths) {
        this.resolver = resolver;
        this.paths = paths;
    }

    public Map<String, Object> list(String space, String folder, int depth, int limit, boolean includeIndexes, String after) {
        String normalized = folder == null ? "" : folder.trim();
        Path root;
        Path start;
        try {
            root = resolver.resolve(space);
            start = normalized.isBlank() ? root : paths.directory(space, normalized);
            paths.checked(root, start);
            if (!Files.isDirectory(start, LinkOption.NOFOLLOW_LINKS)) {
                if (normalized.isBlank()) { // 配置空间尚未创建时返回空列表
                    return result(space, normalized, depth, includeIndexes, limit, List.of(), 0, false, null);
                }
                throw new HttpException(404, 40482, "目录不存在");
            }
            Scan scan = new Scan(root, normalized, depth, includeIndexes);
            scan.walk(start, normalized, 0);
            scan.entries.sort(Comparator.comparing(entry -> String.valueOf(entry.get("path"))));
            List<Map<String, Object>> eligible = new ArrayList<>();
            for (Map<String, Object> entry : scan.entries) {
                String path = String.valueOf(entry.get("path"));
                if (after == null || after.isBlank() || path.compareTo(after) > 0) {
                    eligible.add(entry);
                }
            }
            boolean truncated = eligible.size() > limit;
            List<Map<String, Object>> page = new ArrayList<>(eligible.subList(0, Math.min(limit, eligible.size())));
            String nextAfter = truncated && !page.isEmpty() ? String.valueOf(page.getLast().get("path")) : null;
            return result(space, normalized, depth, includeIndexes, limit, page, scan.entries.size(), truncated, nextAfter);
        } catch (HttpException error) {
            throw error;
        } catch (IOException | SecurityException error) {
            throw new HttpException(500, 50082, "读取目录失败");
        }
    }

    private static Map<String, Object> result(String space, String folder, int depth, boolean includeIndexes, int limit,
            List<Map<String, Object>> entries, int total, boolean truncated, String nextAfter) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("space", space);
        value.put("folder", folder);
        value.put("depth", depth);
        value.put("includeIndexes", includeIndexes);
        value.put("limit", limit);
        value.put("entries", entries);
        value.put("count", entries.size());
        value.put("total", total);
        value.put("truncated", truncated);
        value.put("nextAfter", nextAfter);
        return value;
    }

    private final class Scan {
        private final Path root;
        private final String baseFolder;
        private final int depth;
        private final boolean includeIndexes;
        private final List<Map<String, Object>> entries = new ArrayList<>();
        private int visited = 0;

        private Scan(Path root, String baseFolder, int depth, boolean includeIndexes) {
            this.root = root;
            this.baseFolder = baseFolder;
            this.depth = depth;
            this.includeIndexes = includeIndexes;
        }

        private void walk(Path directory, String relativeDirectory, int level) throws IOException {
            List<Path> children = new ArrayList<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
                for (Path entry : stream) {
                    children.add(entry);
                }
            }
            children.sort(Comparator.comparing(entry -> entry.getFileName().toString()));
            for (Path entry : children) {
                String name = entry.getFileName().toString();
                if (name.startsWith(".") || name.equalsIgnoreCase("pending") || name.equalsIgnoreCase("conflicts")) {
                    continue; // 内部目录与隐藏文件不作为导航项
                }
                if (Files.isSymbolicLink(entry)) {
                    continue; // 链接既不展示也不跟随
                }
                try {
                    if (Files.isHidden(entry)) {
                        continue;
                    }
                } catch (IOException ignored) {
                    continue; // 无法确认隐藏属性时跳过
                }
                visited++;
                if (visited > MAX_ENTRIES) {
                    throw new HttpException(413, 41382, "目录条目超过 5000 上限，请指定更小的 folder 缩小范围");
                }
                String relative = relativeDirectory.isBlank() ? name : relativeDirectory + "/" + name;
                if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                    entries.add(folderEntry(entry, relative));
                    if (level < depth) {
                        walk(entry, relative, level + 1);
                    }
                } else if (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)
                        && name.toLowerCase(Locale.ROOT).endsWith(".md")
                        && (includeIndexes || !isIndexName(name))) {
                    entries.add(fileEntry(entry, relative, name));
                }
            }
        }

        private Map<String, Object> folderEntry(Path directory, String relative) {
            Path index = directory.resolve("index.md");
            if (!Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(index)) {
                index = directory.resolve("_index.md"); // 兼容旧索引，仅作为文件夹摘要来源
            }
            Meta meta = null;
            if (Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(index)) {
                meta = readMeta(index, directory.getFileName().toString());
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("path", relative);
            item.put("type", "folder");
            item.put("title", directory.getFileName().toString());
            item.put("hasIndex", meta != null);
            item.put("summary", meta == null ? null : meta.summary());
            item.put("updatedAt", meta == null ? modifiedDate(directory) : meta.updatedAt());
            return item;
        }

        private Map<String, Object> fileEntry(Path file, String relative, String name) {
            Meta meta = readMeta(file, name.toLowerCase(Locale.ROOT).endsWith(".md") ? name.substring(0, name.length() - 3) : name);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("path", relative);
            item.put("type", "file");
            item.put("title", meta.title());
            item.put("summary", meta.summary());
            try {
                item.put("sizeBytes", Files.size(file));
            } catch (IOException error) {
                item.put("sizeBytes", null);
            }
            item.put("updatedAt", meta.updatedAt() != null ? meta.updatedAt() : modifiedDate(file));
            return item;
        }
    }

    private static boolean isIndexName(String name) {
        return name.equalsIgnoreCase("index.md") || name.equalsIgnoreCase("_index.md");
    }

    private static String modifiedDate(Path path) {
        try {
            return Instant.ofEpochMilli(Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis())
                    .atZone(ZoneId.systemDefault()).toLocalDate().toString();
        } catch (IOException error) {
            return null;
        }
    }

    private static Meta readMeta(Path file, String fallbackTitle) {
        StringBuilder head = new StringBuilder();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            char[] buffer = new char[4096];
            int total = 0;
            int count;
            while (total < MAX_READ && (count = reader.read(buffer, 0, Math.min(buffer.length, MAX_READ - total))) > 0) {
                head.append(buffer, 0, count);
                total += count;
            }
        } catch (IOException | SecurityException ignored) {
            // 无法读取时退化为文件名
        }
        String[] lines = head.toString().split("\\R", -1);
        String summary = null;
        String lastUpdated = null;
        int bodyStart = 0;
        if (lines.length > 1 && lines[0].trim().equals("---")) {
            for (int i = 1; i < lines.length; i++) {
                String line = lines[i].trim();
                if (line.equals("---")) {
                    bodyStart = i + 1;
                    break;
                }
                int colon = line.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String key = line.substring(0, colon).trim();
                String value = cleanScalar(line.substring(colon + 1));
                if (key.equals("summary")) {
                    summary = value;
                } else if (key.equals("last_updated") && value.matches("\\d{4}-\\d{2}-\\d{2}")) {
                    try {
                        LocalDate.parse(value);
                        lastUpdated = value;
                    } catch (DateTimeParseException ignored) {
                        // 无效日期不返回
                    }
                }
            }
        }
        String title = null;
        boolean fenced = false;
        for (int i = bodyStart; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                fenced = !fenced;
                continue;
            }
            if (!fenced && trimmed.startsWith("# ")) {
                title = trimmed.substring(2).trim();
                break;
            }
        }
        if (title == null || title.isBlank()) {
            title = fallbackTitle;
        }
        if (summary == null || summary.isBlank()) {
            summary = title;
        }
        if (summary.length() > 120) {
            summary = summary.substring(0, 120);
        }
        return new Meta(title, summary, lastUpdated);
    }

    private static String cleanScalar(String raw) {
        String value = raw.trim();
        if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\"")) || (value.startsWith("'") && value.endsWith("'")))) {
            value = value.substring(1, value.length() - 1).trim();
        } else {
            int comment = value.indexOf(" #");
            if (comment > 0) {
                value = value.substring(0, comment).trim();
            }
        }
        return value;
    }
}
