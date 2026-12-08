/*
 * Salt ASMR One - native UI integration.
 *
 * v6 offline downloads: a downloaded work lives in
 *   <download.dir>/<workId>-<sanitized title>/
 * with the original folder structure, `cover.jpg` and a `work.json` index that lets the
 * 「已下载」tab render and play the work completely offline (no AsmrApi required).
 *
 * The JSON parser is the already-shipped AsmrJson (same format rules as the API layer); the
 * writer is intentionally tiny because the schema is fixed and owned by this plugin.
 */
package io.github.saltasmr.plugin;

import io.github.saltasmr.asmr.AsmrJson;
import io.github.saltasmr.asmr.AsmrWork;
import io.github.saltasmr.plugin.AsmrService.FileEntry;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** v6：已下载作品的本地索引（work.json + cover.jpg + 目录结构）。 */
public final class AsmrLocalStore {

    public static final String META_FILE = "work.json";
    public static final String COVER_FILE = "cover.jpg";
    private static final int SCHEMA = 1;

    private AsmrLocalStore() {
    }

    /** 本地文件条目（work.json 的 files[]）。 */
    public record LocalFile(String title, String type, String hash, String folder, String localPath,
                            long size, boolean audio, boolean text) {
        public LocalFile {
            title = title == null ? "" : title;
            type = type == null ? "other" : type;
            hash = hash == null ? "" : hash;
            folder = folder == null ? "" : folder;
            localPath = localPath == null ? "" : localPath;
        }
    }

    /** 已下载作品。 */
    public record LocalWork(long workId, String title, String circleName, List<String> tags,
                            String coverPath, long downloadedAt, Path dir, List<LocalFile> files,
                            String sourceId, String sourceType, boolean nsfw, String ageCategory,
                            long dlCount, long price, long duration) {
        public LocalWork {
            title = title == null ? "" : title;
            circleName = circleName == null ? "" : circleName;
            tags = tags == null ? List.of() : List.copyOf(tags);
            coverPath = coverPath == null ? "" : coverPath;
            files = files == null ? List.of() : List.copyOf(files);
            sourceId = sourceId == null ? "" : sourceId;
            sourceType = sourceType == null ? "" : sourceType;
            ageCategory = ageCategory == null ? "" : ageCategory.trim();
            dlCount = Math.max(0L, dlCount);
            price = price < 0L ? -1L : price;
            duration = duration < 0L ? -1L : duration;
        }

        /** v23：兼容无 duration 的旧调用（duration 未知 = -1）。 */
        public LocalWork(long workId, String title, String circleName, List<String> tags,
                         String coverPath, long downloadedAt, Path dir, List<LocalFile> files,
                         String sourceId, String sourceType, boolean nsfw, String ageCategory,
                         long dlCount, long price) {
            this(workId, title, circleName, tags, coverPath, downloadedAt, dir, files,
                    sourceId, sourceType, nsfw, ageCategory, dlCount, price, -1L);
        }

        /** v18：兼容旧调用（无 sourceId/sourceType/年龄分级/销量/价格）。 */
        public LocalWork(long workId, String title, String circleName, List<String> tags,
                         String coverPath, long downloadedAt, Path dir, List<LocalFile> files) {
            this(workId, title, circleName, tags, coverPath, downloadedAt, dir, files,
                    "", "", false, "", 0L, -1L);
        }

        /** v22：兼容 v22 下载元数据（无年龄分级/销量/价格）。 */
        public LocalWork(long workId, String title, String circleName, List<String> tags,
                         String coverPath, long downloadedAt, Path dir, List<LocalFile> files,
                         String sourceId, String sourceType) {
            this(workId, title, circleName, tags, coverPath, downloadedAt, dir, files,
                    sourceId, sourceType, false, "", 0L, -1L);
        }

        /** v23：兼容 v23 早期下载元数据（无销量/价格）。 */
        public LocalWork(long workId, String title, String circleName, List<String> tags,
                         String coverPath, long downloadedAt, Path dir, List<LocalFile> files,
                         String sourceId, String sourceType, boolean nsfw, String ageCategory) {
            this(workId, title, circleName, tags, coverPath, downloadedAt, dir, files,
                    sourceId, sourceType, nsfw, ageCategory, 0L, -1L);
        }

        /** v18：DLsite 作品编号（RJ/VJ/BJ 等），缺失为空串。 */
        public String rj() {
            return sourceId;
        }

        public List<LocalFile> audioFiles() {
            List<LocalFile> result = new ArrayList<>();
            for (LocalFile file : files) {
                if (file.audio()) {
                    result.add(file);
                }
            }
            return List.copyOf(result);
        }

        /** 该作品的本地文件 key（hash|title|folder），用于与 FileEntry 对齐。 */
        public Map<String, LocalFile> byKey() {
            Map<String, LocalFile> map = new LinkedHashMap<>();
            for (LocalFile file : files) {
                map.put(keyOf(file.hash(), file.title(), file.folder()), file);
            }
            return map;
        }
    }

    /** 稳定的文件身份（与下载任务/详情树共用）。 */
    public static String keyOf(String hash, String title, String folder) {
        return (hash == null ? "" : hash) + "|" + (title == null ? "" : title)
                + "|" + (folder == null ? "" : folder);
    }

    public static String fileKey(FileEntry entry) {
        return entry == null ? "" : keyOf(entry.hash(), entry.title(), entry.folder());
    }

    /** 作品目录：<base>/<workId>-<清洗后的标题>。 */
    public static Path workDir(Path base, long workId, String title) {
        String safe = AsmrDownloads.sanitizeFileName(title == null ? "" : title);
        return base.resolve(workId + "-" + safe);
    }

    /**
     * 写入/更新作品元数据与封面。
     *
     * @param base      下载根目录（download.dir）
     * @param work      作品元信息
     * @param entries   下载前详情里的文件列表
     * @param savedPath 已成功保存的文件 key → 本地 Path
     * @param cover     封面字节（可为 null：保留已有 cover.jpg）
     */
    public static LocalWork save(Path base, AsmrWork work, List<FileEntry> entries,
                                 Map<String, Path> savedPath, byte[] cover) throws IOException {
        if (base == null || work == null) {
            throw new IOException("下载目录或作品信息为空。");
        }
        Path dir = workDir(base, work.id(), work.title());
        Files.createDirectories(dir);
        LocalWork previous = read(dir);
        Map<String, LocalFile> merged = new LinkedHashMap<>();
        if (previous != null) {
            merged.putAll(previous.byKey());
        }
        for (FileEntry entry : entries) {
            Path local = savedPath == null ? null : savedPath.get(fileKey(entry));
            if (local == null) {
                // 未保存的文件保留上一次元数据（单文件下载/部分失败时不会丢其它文件）。
                continue;
            }
            merged.put(fileKey(entry), new LocalFile(entry.title(), entry.type(), entry.hash(),
                    entry.folder(), local.toAbsolutePath().toString(), entry.size(),
                    entry.audio(), entry.text()));
        }
        String coverName = "";
        if (cover != null && cover.length > 0) {
            Files.write(dir.resolve(COVER_FILE), cover);
            coverName = COVER_FILE;
        } else if (Files.exists(dir.resolve(COVER_FILE))) {
            coverName = COVER_FILE;
        }
        List<LocalFile> files = new ArrayList<>(merged.values());
        String json = writeJson(work, dir, coverName, files);
        Files.writeString(dir.resolve(META_FILE), json, StandardCharsets.UTF_8);
        return read(dir);
    }

    /** 读取单个作品；work.json 缺失/损坏返回 null。 */
    public static LocalWork read(Path dir) {
        if (dir == null) {
            return null;
        }
        Path meta = dir.resolve(META_FILE);
        if (!Files.isRegularFile(meta)) {
            return null;
        }
        try {
            Map<String, Object> object = AsmrJson.parseObject(Files.readAllBytes(meta));
            long workId = AsmrJson.longValue(object.get("workId"), 0L);
            String title = AsmrJson.string(object.get("title"));
            String circle = AsmrJson.string(object.get("circleName"));
            List<String> tags = new ArrayList<>();
            for (Object tag : AsmrJson.array(object.get("tags"))) {
                tags.add(AsmrJson.string(tag));
            }
            String cover = AsmrJson.string(object.get("coverFile"));
            long downloadedAt = AsmrJson.longValue(object.get("downloadedAt"), 0L);
            List<LocalFile> files = new ArrayList<>();
            for (Object raw : AsmrJson.array(object.get("files"))) {
                Map<String, Object> item = AsmrJson.object(raw);
                String localPath = AsmrJson.string(item.get("localPath"));
                String type = AsmrJson.string(item.get("type"));
                if (localPath.isBlank() || !Files.exists(Path.of(localPath))) {
                    continue;
                }
                files.add(new LocalFile(
                        AsmrJson.string(item.get("title")),
                        type,
                        AsmrJson.string(item.get("hash")),
                        AsmrJson.string(item.get("folder")),
                        localPath,
                        AsmrJson.longValue(item.get("size"), -1L),
                        AsmrJson.booleanValue(item.get("audio"), "audio".equals(type)),
                        AsmrJson.booleanValue(item.get("text"), "text".equals(type))));
            }
            return new LocalWork(workId, title, circle, tags,
                    cover.isBlank() ? "" : dir.resolve(cover).toAbsolutePath().toString(),
                    downloadedAt, dir.toAbsolutePath(), files,
                    AsmrJson.string(object.get("sourceId")),
                    AsmrJson.string(object.get("sourceType")),
                    AsmrJson.booleanValue(object.get("nsfw"), false),
                    AsmrJson.string(object.get("ageCategory")),
                    AsmrJson.longValue(object.get("dlCount"), 0L),
                    AsmrJson.longValue(object.get("price"), -1L),
                    AsmrJson.longValue(object.get("duration"), -1L));
        } catch (Throwable failure) {
            return null;
        }
    }

    /** 扫描下载根目录下的全部已下载作品（按下载时间倒序）。 */
    public static List<LocalWork> list(Path base) {
        if (base == null || !Files.isDirectory(base)) {
            return List.of();
        }
        List<LocalWork> result = new ArrayList<>();
        try (var stream = Files.list(base)) {
            for (Path child : stream.toList()) {
                if (!Files.isDirectory(child)) {
                    continue;
                }
                LocalWork work = read(child);
                if (work != null && work.workId() > 0L && !work.files().isEmpty()) {
                    result.add(work);
                }
            }
        } catch (Throwable failure) {
            return List.of();
        }
        result.sort((left, right) -> Long.compare(right.downloadedAt(), left.downloadedAt()));
        return List.copyOf(result);
    }

    /** 删除作品目录（仅限 base 下的子目录）。 */
    public static boolean delete(Path base, LocalWork work) {
        if (base == null || work == null || work.dir() == null) {
            return false;
        }
        try {
            Path target = work.dir().toAbsolutePath().normalize();
            Path root = base.toAbsolutePath().normalize();
            if (!target.startsWith(root) || target.equals(root)) {
                return false;
            }
            deleteRecursively(target);
            return true;
        } catch (Throwable failure) {
            return false;
        }
    }

    /** 读取本地封面字节（不存在返回 null）。 */
    public static byte[] readCover(LocalWork work) {
        if (work == null || work.coverPath().isBlank()) {
            return null;
        }
        try {
            return Files.readAllBytes(Path.of(work.coverPath()));
        } catch (Throwable failure) {
            return null;
        }
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (Files.isDirectory(path)) {
            try (var stream = Files.list(path)) {
                for (Path child : stream.toList()) {
                    deleteRecursively(child);
                }
            }
        }
        Files.deleteIfExists(path);
    }

    /** v25（0.2.8）：读取 AsmrWork.duration（秒）；模型未提供时返回 -1（兼容旧 asmr 包）。 */
    private static long durationSeconds(AsmrWork work) {
        if (work == null) {
            return -1L;
        }
        try {
            java.lang.reflect.Method method = work.getClass().getMethod("duration");
            Object value = method.invoke(work);
            if (value instanceof Number number) {
                return number.longValue();
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // 旧模型没有 duration：保持未知。
        }
        return -1L;
    }

    private static String writeJson(AsmrWork work, Path dir, String coverName,
                                    List<LocalFile> files) {        StringBuilder json = new StringBuilder(512);
        json.append("{\n");
        json.append("  \"schema\": ").append(SCHEMA).append(",\n");
        json.append("  \"workId\": ").append(work.id()).append(",\n");
        json.append("  \"title\": ").append(quote(work.title())).append(",\n");
        json.append("  \"circleName\": ").append(quote(work.circleName())).append(",\n");
        // v18：DLsite 编号/来源类型，供本地详情显示 RJ 与 DLsite 链接。
        json.append("  \"sourceId\": ").append(quote(work.sourceId())).append(",\n");
        json.append("  \"sourceType\": ").append(quote(work.sourceType())).append(",\n");
        // v23：年龄分级 / 销量 / 价格，供本地详情显示徽标与基础信息。
        json.append("  \"nsfw\": ").append(work.nsfw()).append(",\n");
        json.append("  \"ageCategory\": ").append(quote(work.ageCategory())).append(",\n");
        json.append("  \"dlCount\": ").append(work.dlCount()).append(",\n");
        json.append("  \"price\": ").append(work.price()).append(",\n");
        // v25（0.2.8）：音频总时长（秒，未知 -1）；asmr 模型未提供 duration 时保持 -1。
        json.append("  \"duration\": ").append(durationSeconds(work)).append(",\n");
        json.append("  \"tags\": [");
        for (int index = 0; index < work.tags().size(); index++) {
            if (index > 0) {
                json.append(", ");
            }
            json.append(quote(work.tags().get(index)));
        }
        json.append("],\n");
        json.append("  \"coverFile\": ").append(quote(coverName)).append(",\n");
        json.append("  \"downloadedAt\": ").append(System.currentTimeMillis()).append(",\n");
        json.append("  \"dir\": ").append(quote(dir.toAbsolutePath().toString())).append(",\n");
        json.append("  \"files\": [\n");
        for (int index = 0; index < files.size(); index++) {
            LocalFile file = files.get(index);
            json.append("    {\"title\": ").append(quote(file.title()))
                    .append(", \"type\": ").append(quote(file.type()))
                    .append(", \"hash\": ").append(quote(file.hash()))
                    .append(", \"folder\": ").append(quote(file.folder()))
                    .append(", \"localPath\": ").append(quote(file.localPath()))
                    .append(", \"size\": ").append(file.size())
                    .append(", \"audio\": ").append(file.audio())
                    .append(", \"text\": ").append(file.text())
                    .append("}");
            json.append(index + 1 < files.size() ? ",\n" : "\n");
        }
        json.append("  ]\n}\n");
        return json.toString();
    }

    private static String quote(String value) {
        if (value == null) {
            return "\"\"";
        }
        StringBuilder out = new StringBuilder(value.length() + 2).append('"');
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (character < 0x20) {
                        out.append(String.format("\\u%04x", (int) character));
                    } else {
                        out.append(character);
                    }
                }
            }
        }
        return out.append('"').toString();
    }
    /**
     * v11：从已下载作品删除单个文件（磁盘文件 + work.json 条目）。
     *
     * @return 删除后的作品索引；文件全部删完时删除整个作品目录并返回 {@code null}
     */
    public static LocalWork removeFile(Path base, LocalWork work, String fileKey) throws IOException {
        if (base == null || work == null || work.dir() == null || fileKey == null || fileKey.isEmpty()) {
            throw new IOException("删除文件参数为空。");
        }
        LocalFile target = work.byKey().get(fileKey);
        if (target == null) {
            throw new IOException("本地文件不存在。");
        }
        Path dir = work.dir().toAbsolutePath().normalize();
        Path file = Path.of(target.localPath()).toAbsolutePath().normalize();
        if (!file.startsWith(dir) || file.equals(dir)) {
            throw new IOException("文件路径不在作品目录内。");
        }
        Files.deleteIfExists(file);
        cleanEmptyParents(file.getParent(), dir);
        List<LocalFile> remaining = new ArrayList<>();
        for (LocalFile candidate : work.files()) {
            if (!fileKey.equals(keyOf(candidate.hash(), candidate.title(), candidate.folder()))) {
                remaining.add(candidate);
            }
        }
        if (remaining.isEmpty()) {
            delete(base, work);
            return null;
        }
        String coverName = work.coverPath().isBlank()
                ? ""
                : Path.of(work.coverPath()).getFileName().toString();
        String json = writeJson(work, dir, coverName, remaining);
        Files.writeString(dir.resolve(META_FILE), json, StandardCharsets.UTF_8);
        return read(dir);
    }

    private static void cleanEmptyParents(Path start, Path stopAt) {
        try {
            Path current = start;
            while (current != null
                    && current.toAbsolutePath().normalize().startsWith(stopAt)
                    && !current.toAbsolutePath().normalize().equals(stopAt)) {
                try (var stream = Files.list(current)) {
                    if (stream.findAny().isPresent()) {
                        return;
                    }
                }
                Files.deleteIfExists(current);
                current = current.getParent();
            }
        } catch (Throwable ignored) {
            // 清理空目录失败不影响删除结果。
        }
    }

    /** v11：用 LocalWork 重写 work.json（removeFile 使用；字段与 save 一致）。 */
    private static String writeJson(LocalWork work, Path dir, String coverName,
                                    List<LocalFile> files) {
        StringBuilder json = new StringBuilder(512);
        json.append("{\n");
        json.append("  \"schema\": ").append(SCHEMA).append(",\n");
        json.append("  \"workId\": ").append(work.workId()).append(",\n");
        json.append("  \"title\": ").append(quote(work.title())).append(",\n");
        json.append("  \"circleName\": ").append(quote(work.circleName())).append(",\n");
        json.append("  \"sourceId\": ").append(quote(work.sourceId())).append(",\n");
        json.append("  \"sourceType\": ").append(quote(work.sourceType())).append(",\n");
        // v23：保留年龄分级/销量/价格（removeFile 重写时不丢信息）。
        json.append("  \"nsfw\": ").append(work.nsfw()).append(",\n");
        json.append("  \"ageCategory\": ").append(quote(work.ageCategory())).append(",\n");
        json.append("  \"dlCount\": ").append(work.dlCount()).append(",\n");
        json.append("  \"price\": ").append(work.price()).append(",\n");
        json.append("  \"duration\": ").append(work.duration()).append(",\n");
        json.append("  \"tags\": [");
        for (int index = 0; index < work.tags().size(); index++) {
            if (index > 0) {
                json.append(", ");
            }
            json.append(quote(work.tags().get(index)));
        }
        json.append("],\n");
        json.append("  \"coverFile\": ").append(quote(coverName)).append(",\n");
        json.append("  \"downloadedAt\": ").append(System.currentTimeMillis()).append(",\n");
        json.append("  \"dir\": ").append(quote(dir.toAbsolutePath().toString())).append(",\n");
        json.append("  \"files\": [\n");
        for (int index = 0; index < files.size(); index++) {
            LocalFile file = files.get(index);
            json.append("    {\"title\": ").append(quote(file.title()))
                    .append(", \"type\": ").append(quote(file.type()))
                    .append(", \"hash\": ").append(quote(file.hash()))
                    .append(", \"folder\": ").append(quote(file.folder()))
                    .append(", \"localPath\": ").append(quote(file.localPath()))
                    .append(", \"size\": ").append(file.size())
                    .append(", \"audio\": ").append(file.audio())
                    .append(", \"text\": ").append(file.text())
                    .append("}");
            json.append(index + 1 < files.size() ? ",\n" : "\n");
        }
        json.append("  ]\n}\n");
        return json.toString();
    }
}
