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
import java.util.Arrays; // 校验回滚时文件仍为本次生成内容
import java.util.Collections; // 只读快照
import java.util.Comparator; // 稳定排序
import java.util.LinkedHashMap; // 保存失败回滚原件
import java.util.List; // 返回变更文件
import java.util.Map; // 索引路径与原始内容
import org.springframework.stereotype.Service; // 注册服务

@Service // 只维护带自动标记的 index.md，手写索引原样保留
public class DirectoryIndexService {
    private static final String MARKER = "<!-- auto-index -->"; // 自动生成标记
    private static final int MAX_READ = 64 * 1024; // 读取摘要的正文上限
    private static final int MAX_DEPTH = 10; // 自动补索引的最大嵌套深度
    private final SpaceResolver resolver;
    private final IngestPaths paths;

    public record IndexRefresh(List<Path> changed, Map<Path, byte[]> originals, Map<Path, byte[]> written) {} // 一次可回滚的刷新快照

    public DirectoryIndexService(SpaceResolver resolver, IngestPaths paths) {
        this.resolver = resolver;
        this.paths = paths;
    }

    public List<Path> refreshCascade(String space, String folder) { // 刷新当前目录及所有父目录（兼容顺序调用）
        try {
            return cascadeInto(space, folder, null, null);
        } catch (IOException | RuntimeException error) {
            return List.of(); // 常规维护失败不阻断已完成的用户操作
        }
    }

    private List<Path> cascadeInto(String space, String folder, Map<Path, byte[]> originals, Map<Path, byte[]> written) throws IOException {
        List<Path> changed = new ArrayList<>();
        String current = normalize(folder);
        while (true) {
            Path index = refreshOneChecked(space, current, null, 0, originals, written);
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

    public IndexRefresh refreshForCommit(String space, String folder) throws IOException { // 写入正文前刷新索引并保留失败回滚需要的原件
        Map<Path, byte[]> originals = new LinkedHashMap<>();
        Map<Path, byte[]> written = new LinkedHashMap<>();
        try {
            cascadeInto(space, folder, originals, written);
            IndexRefresh refresh = new IndexRefresh(List.copyOf(written.keySet()),
                    Collections.unmodifiableMap(new LinkedHashMap<>(originals)),
                    Collections.unmodifiableMap(new LinkedHashMap<>(written)));
            return refresh;
        } catch (IOException | RuntimeException error) {
            boolean restored = rollback(new IndexRefresh(List.of(), originals, written));
            if (!restored) {
                error.addSuppressed(new IOException("目录索引回滚受阻"));
            }
            throw error;
        }
    }

    public boolean rollback(IndexRefresh refresh) { // 仅在磁盘内容仍等于本次生成结果时恢复，避免覆盖外部编辑
        boolean restored = true;
        List<Path> targets = new ArrayList<>(refresh.originals().keySet());
        Collections.reverse(targets);
        for (Path index : targets) {
            try {
                byte[] generated = refresh.written().get(index);
                if (generated != null && (!Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(index)
                        || !Arrays.equals(generated, Files.readAllBytes(index)))) {
                    restored = false;
                    continue;
                }
                byte[] original = refresh.originals().get(index);
                if (original == null) {
                    Files.deleteIfExists(index);
                } else {
                    Files.write(index, original, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
                }
            } catch (IOException | RuntimeException error) {
                restored = false;
            }
        }
        return restored;
    }

    public void refreshFolder(String space, String folder, String summary) { // 新建目录后写入指定摘要并刷新父级
        String normalized = normalize(folder);
        try {
            refreshOneChecked(space, normalized, summary, 0, null, null);
        } catch (IOException | RuntimeException ignored) {
            // 尽力生成，不影响目录创建接口返回
        }
        refreshCascade(space, parent(normalized));
    }

    private Path refreshOneChecked(String space, String folder, String summaryOverride, int depth,
            Map<Path, byte[]> originals, Map<Path, byte[]> written) throws IOException { // 单个目录的严格索引生成
        Path directory = folder.isEmpty() ? resolver.resolve(space) : paths.directory(space, folder);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        Path index = directory.resolve("index.md");
        if (Files.exists(index, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("index.md 不是普通文件");
        }
        byte[] existingBytes = Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS) ? Files.readAllBytes(index) : null;
        String existing = existingBytes == null ? null : new String(existingBytes, StandardCharsets.UTF_8);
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
                if (Files.isSymbolicLink(entry)) {
                    continue;
                }
                try {
                    if (Files.isHidden(entry)) {
                        continue;
                    }
                } catch (IOException ignored) {
                    continue; // 无法确认隐藏属性时不展示
                }
                if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                    if (depth >= MAX_DEPTH) {
                        continue;
                    }
                    String childFolder = folder.isEmpty() ? name : folder + "/" + name; // 子目录的相对路径
                    ensureIndex(space, childFolder, depth + 1, originals, written); // 缺失时自动补生成
                    Path childIndex = entry.resolve("index.md");
                    if (!Files.isRegularFile(childIndex, LinkOption.NOFOLLOW_LINKS)) {
                        continue;
                    }
                    String summary = summary(childIndex, name + "目录");
                    String date = indexDate(childIndex);
                    dirRows.add("| [" + escape(name) + "/](" + escape(name) + "/index.md) | " + escape(summary) + " | " + date + " |");
                    continue;
                }
                if (!name.toLowerCase(java.util.Locale.ROOT).endsWith(".md") || isIndexName(name)) {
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
        String oldSummary = frontmatterValue(existing, "summary");
        String oldTags = frontmatterValue(existing, "tags");
        String frontmatterSummary = summaryOverride != null && !summaryOverride.isBlank() ? summaryOverride.strip()
                : oldSummary != null && !oldSummary.isBlank() ? oldSummary : title + "目录索引";
        if (frontmatterSummary.length() > 50) {
            frontmatterSummary = frontmatterSummary.substring(0, 50);
        }
        String tags = oldTags != null && oldTags.matches("\\[.*\\]") ? oldTags : "[目录]";
        String content = "---\nsummary: " + escape(frontmatterSummary) + "\ntags: " + tags + "\nlast_updated: " + LocalDate.now()
                + "\n---\n\n" + MARKER + "\n\n# " + title + "\n\n| 名称 | 摘要 | 最近更新 |\n| --- | --- | --- |\n" + String.join("\n", rows) + "\n";
        if (content.equals(existing)) {
            return null; // 内容未变化不产生写入
        }
        if (originals != null && !originals.containsKey(index)) {
            originals.put(index, existingBytes); // null 表示本次新建，回滚时删除
        }
        byte[] newBytes = content.getBytes(StandardCharsets.UTF_8);
        Files.write(index, newBytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        if (written != null) {
            written.put(index, newBytes);
        }
        return index;
    }

    private static boolean isIndexName(String name) {
        return name.equalsIgnoreCase("index.md") || name.equalsIgnoreCase("_index.md");
    }

    private static String frontmatterValue(String content, String key) {
        if (content == null || !content.startsWith("---")) {
            return null;
        }
        String[] lines = content.split("\\R", -1);
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.equals("---")) {
                return null;
            }
            if (line.startsWith(key + ":")) {
                return line.substring(key.length() + 1).trim();
            }
        }
        return null;
    }

    private void ensureIndex(String space, String folder, int depth, Map<Path, byte[]> originals, Map<Path, byte[]> written) throws IOException { // 子目录没有 index.md 时自动生成
        Path directory = paths.directory(space, folder);
        if (!Files.exists(directory.resolve("index.md"), LinkOption.NOFOLLOW_LINKS)) {
            refreshOneChecked(space, folder, null, depth, originals, written);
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
