package com.aice.gateway.ops; // 声明目录索引自动维护服务

import com.aice.gateway.ingest.IngestPaths; // 路径边界与 Markdown 规则
import com.aice.gateway.key.SpaceResolver; // 空间目录解析
import java.io.IOException; // 文件系统错误
import java.nio.charset.StandardCharsets; // 固定 UTF-8
import java.nio.file.DirectoryStream; // 流式扫描目录
import java.nio.file.Files; // 读写索引
import java.nio.file.LinkOption; // 不跟随链接
import java.nio.file.Path; // 路径
import java.nio.file.StandardOpenOption; // 覆盖写入
import java.time.LocalDate; // 日期
import java.time.ZoneId; // 系统时区
import java.util.ArrayList; // 收集变更
import java.util.Comparator; // 稳定排序
import java.util.List; // 返回变更文件
import org.springframework.stereotype.Service; // 注册服务

@Service // 只维护带自动标记的 index.md
public class DirectoryIndexService {
    private static final String MARKER = "<!-- auto-index -->"; // 自动生成标记
    private static final int MAX_READ = 64 * 1024; // 读取摘要的正文上限
    private static final int MAX_DEPTH = 10; // 自动补索引的最大嵌套深度
    private final SpaceResolver resolver;
    private final IngestPaths paths;

    public DirectoryIndexService(SpaceResolver resolver, IngestPaths paths) {
        this.resolver = resolver;
        this.paths = paths;
    }

    public List<Path> refreshCascade(String space, String folder) { // 刷新当前目录及所有父目录
        List<Path> changed = new ArrayList<>();
        String current = normalize(folder);
        while (true) {
            Path index = refreshOne(space, current, null, 0);
            if (index != null) {
                changed.add(index);
            }
            if (current.isEmpty()) {
                break;
            }
            current = parent(current);
        }
        return changed;
    }

    public void refreshFolder(String space, String folder, String summary) { // 新建目录后写入指定摘要并刷新父级
        String normalized = normalize(folder);
        refreshOne(space, normalized, summary, 0);
        refreshCascade(space, parent(normalized));
    }

    private Path refreshOne(String space, String folder, String summaryOverride, int depth) { // 单个目录的索引
        try {
            Path directory = folder.isEmpty() ? resolver.resolve(space) : paths.directory(space, folder);
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            Path index = directory.resolve("index.md");
            String existing = Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS) ? Files.readString(index, StandardCharsets.UTF_8) : null;
            boolean auto = existing == null || existing.contains(MARKER) || existing.contains("由 Aice 创建的目录索引"); // 兼容旧版自动索引
            if (!auto) { // 手写索引原样保留
                return null;
            }
            String title = folder.isEmpty() ? resolver.spaces().getOrDefault(space, space) : folder.substring(folder.lastIndexOf('/') + 1);
            List<String> dirRows = new ArrayList<>();
            List<String> fileRows = new ArrayList<>();
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
                for (Path entry : entries) {
                    String name = entry.getFileName().toString();
                    if (name.startsWith(".") || name.equalsIgnoreCase("pending") || name.equalsIgnoreCase("conflicts")) {
                        continue; // 内部缓存与暂存目录不作为索引目标
                    }
                    if (Files.isSymbolicLink(entry) || Files.isHidden(entry)) {
                        continue;
                    }
                    if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                        if (depth >= MAX_DEPTH) {
                            continue;
                        }
                        String childFolder = folder.isEmpty() ? name : folder + "/" + name; // 子目录的相对路径
                        ensureIndex(space, childFolder, depth + 1); // 缺失时自动补生成
                        Path childIndex = entry.resolve("index.md");
                        if (!Files.isRegularFile(childIndex, LinkOption.NOFOLLOW_LINKS)) {
                            continue;
                        }
                        String summary = summary(childIndex, name + "目录");
                        String date = indexDate(childIndex);
                        dirRows.add("| [" + escape(name) + "/](" + escape(name) + "/index.md) | " + escape(summary) + " | " + date + " |");
                        continue;
                    }
                    if (!name.toLowerCase(java.util.Locale.ROOT).endsWith(".md") || name.equalsIgnoreCase("index.md") || name.equalsIgnoreCase("_index.md")) {
                        continue;
                    }
                    if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                        continue;
                    }
                    String summary = summary(entry, name);
                    String date = Files.getLastModifiedTime(entry, LinkOption.NOFOLLOW_LINKS).toInstant().atZone(ZoneId.systemDefault()).toLocalDate().toString();
                    fileRows.add("| [" + escape(name) + "](" + escape(name) + ") | " + escape(summary) + " | " + date + " |");
                }
            }
            dirRows.sort(Comparator.naturalOrder());
            fileRows.sort(Comparator.naturalOrder());
            List<String> rows = new ArrayList<>();
            rows.addAll(dirRows); // 子目录在前
            rows.addAll(fileRows);
            String frontmatterSummary = summaryOverride == null || summaryOverride.isBlank() ? title + "目录索引" : summaryOverride.strip();
            if (frontmatterSummary.length() > 50) {
                frontmatterSummary = frontmatterSummary.substring(0, 50);
            }
            String content = "---\nsummary: " + escape(frontmatterSummary) + "\ntags: [目录]\nlast_updated: " + LocalDate.now() + "\n---\n\n" + MARKER + "\n\n# " + title + "\n\n| 名称 | 摘要 | 最近更新 |\n| --- | --- | --- |\n" + String.join("\n", rows) + "\n";
            if (content.equals(existing)) {
                return null; // 内容未变化不产生写入
            }
            Files.writeString(index, content, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            return index;
        } catch (IOException | SecurityException error) {
            return null; // 索引维护失败不阻断文档写入
        }
    }

    private void ensureIndex(String space, String folder, int depth) { // 子目录没有 index.md 时自动生成
        try {
            Path directory = paths.directory(space, folder);
            if (!Files.exists(directory.resolve("index.md"), LinkOption.NOFOLLOW_LINKS)) {
                refreshOne(space, folder, null, depth);
            }
        } catch (RuntimeException ignored) {
            // 非法或不可访问的目录跳过
        }
    }

    private String indexDate(Path index) { // 子目录索引的 last_updated，缺失时用文件修改日期
        try {
            String text = Files.readString(index, StandardCharsets.UTF_8);
            if (text.startsWith("---")) {
                for (String line : text.split("\\R")) {
                    String trimmed = line.trim();
                    if (trimmed.startsWith("last_updated:")) {
                        String value = trimmed.substring("last_updated:".length()).trim().replaceAll("^[\"']|[\"']$", "");
                        if (value.matches("\\d{4}-\\d{2}-\\d{2}")) {
                            return value;
                        }
                    }
                }
            }
        } catch (IOException | SecurityException ignored) {
            // 回退到文件时间
        }
        try {
            return Files.getLastModifiedTime(index, LinkOption.NOFOLLOW_LINKS).toInstant().atZone(ZoneId.systemDefault()).toLocalDate().toString();
        } catch (IOException | SecurityException error) {
            return LocalDate.now().toString(); // 极端情况下退回今天
        }
    }

    private static String summary(Path file, String name) { // 读取 frontmatter summary 或首个一级标题
        try {
            byte[] bytes;
            try (var stream = Files.newInputStream(file)) { // 最多读取 64 KiB
                bytes = stream.readNBytes(MAX_READ);
            }
            String text = new String(bytes, StandardCharsets.UTF_8);
            if (text.startsWith("---")) {
                String[] lines = text.split("\\R", -1);
                boolean closed = false;
                for (int i = 1; i < lines.length; i++) {
                    if (lines[i].trim().equals("---")) {
                        closed = true;
                        break;
                    }
                    String line = lines[i].trim();
                    if (line.startsWith("summary:")) {
                        String value = line.substring("summary:".length()).trim().replaceAll("^[\"']|[\"']$", "");
                        if (!value.isBlank()) {
                            return value.length() > 50 ? value.substring(0, 50) : value;
                        }
                    }
                }
                if (!closed) {
                    return name;
                }
            }
            for (String line : text.split("\\R")) {
                String trimmed = line.strip();
                if (trimmed.startsWith("# ")) {
                    String value = trimmed.substring(2).trim();
                    if (!value.isBlank()) {
                        return value.length() > 50 ? value.substring(0, 50) : value;
                    }
                }
            }
        } catch (IOException | SecurityException ignored) {
            // 读取失败退化为文件名
        }
        return name;
    }

    private static String normalize(String folder) {
        return folder == null ? "" : folder.replace('\\', '/').replaceAll("^/+|/+$", "");
    }

    private static String parent(String folder) {
        int slash = folder.lastIndexOf('/');
        return slash < 0 ? "" : folder.substring(0, slash);
    }

    private static String escape(String value) { // 表格单元格不能包含换行或竖线
        return value.replace("\r", " ").replace("\n", " ").replace("|", "\\|");
    }
}
