/*
 * Salt ASMR One - native UI integration.
 *
 * v18（0.2.7）：本地字幕存储（用户上传的 .vtt/.lrc/.txt 转成 LRC）。
 *
 * 存储结构（与旧版不兼容，旧版本没有这个功能）：
 *   <存储目录>/subtitles/<RJ 或 workId>/<audioKey>.lrc
 *   <存储目录>/subtitles/index.json
 *
 * audioKey 优先使用音频 hash（稳定、唯一），缺失时退回清洗后的标题；
 * 无法确定音频时使用 {@link #WORK_LEVEL_AUDIO}（作品级字幕，播放时套用到该作品全部音频）。
 */
package io.github.saltasmr.plugin;

import io.github.saltasmr.asmr.AsmrJson;
import io.github.saltasmr.lyrics.AsmrLyrics;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** v18：本地字幕（上传后关联作品/音频）的落盘与索引。 */
public final class AsmrSubtitleStore {

    /** 字幕根目录名（位于存储目录/download.dir 下）。 */
    public static final String SUBTITLES_DIR = "subtitles";
    /** 索引文件名。 */
    public static final String INDEX_FILE = "index.json";
    /** 作品级字幕（无法定位到具体音频时使用）。 */
    public static final String WORK_LEVEL_AUDIO = "work";
    private static final int SCHEMA = 1;
    /** 单条字幕文件大小上限（防止误选超大文本）。 */
    private static final long MAX_FILE_BYTES = 16L * 1024L * 1024L;
    /** 索引读写串行化（UI 线程与 IO 线程都会访问）。 */
    private static final Object LOCK = new Object();

    private AsmrSubtitleStore() {
    }

    /** 一条本地字幕索引。 */
    public record LocalSubtitle(long workId, String sourceId, String workTitle,
                                String audioKey, String audioTitle, String workDir,
                                String fileName, Path path, long uploadedAt, long size) {
        public LocalSubtitle {
            sourceId = sourceId == null ? "" : sourceId;
            workTitle = workTitle == null ? "" : workTitle;
            audioKey = audioKey == null ? "" : audioKey;
            audioTitle = audioTitle == null ? "" : audioTitle;
            workDir = workDir == null ? "" : workDir;
            fileName = fileName == null ? "" : fileName;
        }

        /** 供界面显示的「所属作品」文本。 */
        public String workLabel() {
            String rj = sourceId.isBlank() ? "" : sourceId;
            String title = workTitle;
            if (!rj.isEmpty() && !title.isEmpty()) {
                return rj + " · " + title;
            }
            return !rj.isEmpty() ? rj : (!title.isEmpty() ? title : ("#" + workId));
        }
    }

    /** 字幕根目录。 */
    public static Path root(Path base) {
        return base.resolve(SUBTITLES_DIR);
    }

    /** 稳定的音频文件名键：优先 hash，其次标题；只保留 Windows 合法字符。 */
    public static String audioKey(String hash, String title) {
        String candidate = hash == null ? "" : hash.trim();
        if (candidate.isEmpty()) {
            candidate = title == null ? "" : title.trim();
        }
        String safe = AsmrDownloads.sanitizeFileName(candidate);
        return safe.isBlank() ? WORK_LEVEL_AUDIO : safe;
    }

    private static String workDirName(long workId, String sourceId) {
        String rj = sourceId == null ? "" : sourceId.trim();
        if (!rj.isEmpty()) {
            String safe = AsmrDownloads.sanitizeFileName(rj);
            if (!safe.isBlank()) {
                return safe;
            }
        }
        return String.valueOf(Math.max(0L, workId));
    }

    /**
     * 保存/覆盖一条字幕，并更新 index.json；同名音频再次上传会覆盖旧文件。
     *
     * @param base       存储目录（download.dir）
     * @param workId     作品内部 id（必须 > 0）
     * @param sourceId   RJ/VJ 等 DLsite 编号（可为空）
     * @param workTitle  作品标题
     * @param audioKey   音频键（见 {@link #audioKey(String, String)}；空=作品级）
     * @param audioTitle 关联音频标题（可为空）
     * @param lrcText    规范化 LRC 文本
     * @return 写入后的索引条目
     */
    public static LocalSubtitle save(Path base, long workId, String sourceId, String workTitle,
                                     String audioKey, String audioTitle, String lrcText)
            throws IOException {
        if (base == null) {
            throw new IOException("存储目录为空。");
        }
        if (workId <= 0L) {
            throw new IOException("作品 ID 无效，无法关联字幕。");
        }
        if (lrcText == null || lrcText.isBlank()) {
            throw new IOException("字幕内容为空或无法转换为 LRC。");
        }
        if (lrcText.getBytes(StandardCharsets.UTF_8).length > MAX_FILE_BYTES) {
            throw new IOException("字幕文件过大。");
        }
        synchronized (LOCK) {
            Path root = root(base);
            Files.createDirectories(root);
            String workDir = workDirName(workId, sourceId);
            Path dir = root.resolve(workDir);
            Files.createDirectories(dir);
            String key = audioKey == null || audioKey.isBlank() ? WORK_LEVEL_AUDIO : audioKey;
            String fileName = key + ".lrc";
            Path target = dir.resolve(fileName);
            Files.writeString(target, lrcText, StandardCharsets.UTF_8);
            List<LocalSubtitle> entries = readIndex(base);
            // 同作品同音频只保留最新一条（自定义改名的旧文件一并清掉）。
            for (LocalSubtitle previous : new ArrayList<>(entries)) {
                if (previous.workId() == workId && key.equals(previous.audioKey())
                        && !previous.path().toAbsolutePath().normalize()
                        .equals(target.toAbsolutePath().normalize())) {
                    try {
                        Files.deleteIfExists(previous.path());
                    } catch (Throwable ignored) {
                        // 旧文件删除失败不影响新字幕写入。
                    }
                    entries.remove(previous);
                }
            }
            LocalSubtitle entry = new LocalSubtitle(workId, sourceId, workTitle, key,
                    audioTitle, workDir, fileName, target.toAbsolutePath(),
                    System.currentTimeMillis(), Files.size(target));
            entries.add(entry);
            writeIndex(base, entries);
            return entry;
        }
    }

    /** 读取全部字幕索引（磁盘上不存在的条目会被过滤）。 */
    public static List<LocalSubtitle> list(Path base) {
        synchronized (LOCK) {
            return readIndex(base);
        }
    }

    /** 某作品的全部字幕。 */
    public static List<LocalSubtitle> forWork(Path base, long workId) {
        List<LocalSubtitle> result = new ArrayList<>();
        for (LocalSubtitle entry : list(base)) {
            if (entry.workId() == workId) {
                result.add(entry);
            }
        }
        return List.copyOf(result);
    }

    /** 删除一条字幕（磁盘文件 + 索引）。 */
    public static boolean delete(Path base, LocalSubtitle entry) {
        if (base == null || entry == null) {
            return false;
        }
        synchronized (LOCK) {
            try {
                Files.deleteIfExists(entry.path());
            } catch (Throwable ignored) {
                // 文件被占用时仍从索引移除，下次刷新不再显示。
            }
            List<LocalSubtitle> entries = readIndex(base);
            entries.removeIf(candidate -> candidate.workId() == entry.workId()
                    && candidate.fileName().equals(entry.fileName())
                    && candidate.workDir().equals(entry.workDir()));
            try {
                writeIndex(base, entries);
                return true;
            } catch (IOException failure) {
                return false;
            }
        }
    }

    /**
     * 重命名一条字幕文件（保留 .lrc 扩展名，重名自动加序号），并更新索引。
     *
     * @param newName 用户输入的新文件名（可带/不带 .lrc）
     * @return 更新后的索引条目
     */
    public static LocalSubtitle rename(Path base, LocalSubtitle entry, String newName)
            throws IOException {
        if (base == null || entry == null) {
            throw new IOException("字幕条目为空。");
        }
        String requested = newName == null ? "" : newName.trim();
        if (requested.isEmpty()) {
            throw new IOException("文件名不能为空。");
        }
        String safe = AsmrDownloads.sanitizeFileName(requested);
        if (safe.isBlank()) {
            throw new IOException("文件名无效。");
        }
        if (!safe.toLowerCase(Locale.ROOT).endsWith(".lrc")) {
            // 去掉用户可能输入的其它扩展名后统一补 .lrc。
            int dot = safe.lastIndexOf('.');
            if (dot > 0) {
                safe = safe.substring(0, dot);
            }
            safe = safe + ".lrc";
        }
        synchronized (LOCK) {
            Path dir = entry.path().getParent();
            if (dir == null) {
                throw new IOException("字幕目录无效。");
            }
            Path target = uniqueTarget(dir, safe, entry.path());
            if (!target.toAbsolutePath().normalize()
                    .equals(entry.path().toAbsolutePath().normalize())) {
                Files.move(entry.path(), target);
            }
            List<LocalSubtitle> entries = readIndex(base);
            LocalSubtitle updated = new LocalSubtitle(entry.workId(), entry.sourceId(),
                    entry.workTitle(), entry.audioKey(), entry.audioTitle(), entry.workDir(),
                    target.getFileName().toString(), target.toAbsolutePath(),
                    entry.uploadedAt(), Files.size(target));
            for (int index = 0; index < entries.size(); index++) {
                LocalSubtitle candidate = entries.get(index);
                if (candidate.workId() == entry.workId()
                        && candidate.workDir().equals(entry.workDir())
                        && candidate.fileName().equals(entry.fileName())) {
                    entries.set(index, updated);
                    writeIndex(base, entries);
                    return updated;
                }
            }
            entries.add(updated);
            writeIndex(base, entries);
            return updated;
        }
    }

    private static Path uniqueTarget(Path dir, String fileName, Path current) {
        Path candidate = dir.resolve(fileName);
        if (candidate.toAbsolutePath().normalize()
                .equals(current.toAbsolutePath().normalize()) || !Files.exists(candidate)) {
            return candidate;
        }
        String base = fileName;
        String extension = "";
        int dot = fileName.lastIndexOf('.');
        if (dot > 0) {
            base = fileName.substring(0, dot);
            extension = fileName.substring(dot);
        }
        for (int index = 1; index < 10_000; index++) {
            Path next = dir.resolve(base + " (" + index + ")" + extension);
            if (!Files.exists(next)) {
                return next;
            }
        }
        return dir.resolve(base + "-" + System.nanoTime() + extension);
    }

    /**
     * 播放作品前自动注册该作品已上传的字幕（本地注册优先级最高，见 AsmrLyrics.load）。
     *
     * @param base                      存储目录
     * @param workId                    作品 id
     * @param playbackKeysByAudioKey    audioKey → 需要注册的播放媒体键列表
     * @param workLevelKeys             作品级字幕要注册到的全部播放媒体键
     * @return 实际注册条目数
     */
    public static int registerForWork(Path base, long workId,
                                      Map<String, List<String>> playbackKeysByAudioKey,
                                      List<String> workLevelKeys) {
        if (base == null || workId <= 0L) {
            return 0;
        }
        int registered = 0;
        for (LocalSubtitle entry : forWork(base, workId)) {
            String lrc;
            try {
                lrc = Files.readString(entry.path(), StandardCharsets.UTF_8);
            } catch (Throwable failure) {
                continue;
            }
            if (lrc == null || lrc.isBlank()) {
                continue;
            }
            List<String> keys = playbackKeysByAudioKey == null
                    ? null
                    : playbackKeysByAudioKey.get(entry.audioKey());
            if (keys == null || keys.isEmpty()) {
                if (WORK_LEVEL_AUDIO.equals(entry.audioKey())) {
                    keys = workLevelKeys;
                }
            }
            if (keys == null) {
                continue;
            }
            for (String key : keys) {
                if (key != null && !key.isBlank()) {
                    AsmrLyrics.registerLocalLyrics(key, lrc);
                    registered++;
                }
            }
        }
        return registered;
    }

    // ------------------------------------------------------------------
    // index.json
    // ------------------------------------------------------------------

    private static List<LocalSubtitle> readIndex(Path base) {
        List<LocalSubtitle> result = new ArrayList<>();
        if (base == null) {
            return result;
        }
        Path index = root(base).resolve(INDEX_FILE);
        if (!Files.isRegularFile(index)) {
            return result;
        }
        try {
            Map<String, Object> object = AsmrJson.parseObject(Files.readAllBytes(index));
            for (Object raw : AsmrJson.array(object.get("entries"))) {
                Map<String, Object> item = AsmrJson.object(raw);
                if (item == null) {
                    continue;
                }
                String workDir = AsmrJson.string(item.get("workDir"));
                String fileName = AsmrJson.string(item.get("fileName"));
                if (workDir == null || workDir.isBlank()
                        || fileName == null || fileName.isBlank()) {
                    continue;
                }
                Path path = root(base).resolve(workDir).resolve(fileName).toAbsolutePath();
                if (!Files.isRegularFile(path)) {
                    continue;
                }
                long size = AsmrJson.longValue(item.get("size"), -1L);
                try {
                    size = Files.size(path);
                } catch (Throwable ignored) {
                    // 保留索引里的大小。
                }
                result.add(new LocalSubtitle(
                        AsmrJson.longValue(item.get("workId"), 0L),
                        AsmrJson.string(item.get("sourceId")),
                        AsmrJson.string(item.get("workTitle")),
                        AsmrJson.string(item.get("audioKey")),
                        AsmrJson.string(item.get("audioTitle")),
                        workDir,
                        fileName,
                        path,
                        AsmrJson.longValue(item.get("uploadedAt"), 0L),
                        size));
            }
        } catch (Throwable failure) {
            return new ArrayList<>();
        }
        result.sort((left, right) -> Long.compare(right.uploadedAt(), left.uploadedAt()));
        return result;
    }

    private static void writeIndex(Path base, List<LocalSubtitle> entries) throws IOException {
        Path root = root(base);
        Files.createDirectories(root);
        StringBuilder json = new StringBuilder(256);
        json.append("{\n  \"schema\": ").append(SCHEMA).append(",\n  \"entries\": [\n");
        Map<String, LocalSubtitle> unique = new LinkedHashMap<>();
        for (LocalSubtitle entry : entries) {
            unique.put(entry.workDir() + "/" + entry.fileName(), entry);
        }
        List<LocalSubtitle> values = new ArrayList<>(unique.values());
        for (int index = 0; index < values.size(); index++) {
            LocalSubtitle entry = values.get(index);
            json.append("    {\"workId\": ").append(entry.workId())
                    .append(", \"sourceId\": ").append(quote(entry.sourceId()))
                    .append(", \"workTitle\": ").append(quote(entry.workTitle()))
                    .append(", \"audioKey\": ").append(quote(entry.audioKey()))
                    .append(", \"audioTitle\": ").append(quote(entry.audioTitle()))
                    .append(", \"workDir\": ").append(quote(entry.workDir()))
                    .append(", \"fileName\": ").append(quote(entry.fileName()))
                    .append(", \"uploadedAt\": ").append(entry.uploadedAt())
                    .append(", \"size\": ").append(entry.size())
                    .append("}");
            json.append(index + 1 < values.size() ? ",\n" : "\n");
        }
        json.append("  ]\n}\n");
        Files.writeString(root.resolve(INDEX_FILE), json.toString(), StandardCharsets.UTF_8);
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
}
