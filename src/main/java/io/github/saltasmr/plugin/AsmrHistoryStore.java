/*
 * Salt ASMR One - browse history store.
 */
package io.github.saltasmr.plugin;

import io.github.saltasmr.asmr.AsmrJson;
import io.github.saltasmr.nativeui.NativeUiLog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * v21：「历史浏览」存储。
 *
 * <p>只记录「进入过作品详情」的作品（在线 + 本地），不记录列表滚动/搜索。</p>
 *
 * <ul>
 *   <li>位置：插件配置目录下 {@code history.json}（与 config.json 同目录）；
 *       构造时传入 {@code null} 则回退 {@code %TEMP%/salt-asmr-one/history.json}。</li>
 *   <li>条目：workId / sourceId / title / circleName / coverUrl / coverPath / local / openedAt。</li>
 *   <li>行为：同 {@code workId + local} 去重并置顶；超过上限截断（绝对上限 {@link #MAX_LIMIT}）；
 *       原子写入（临时文件 + rename）；UTF-8；不写 token。</li>
 * </ul>
 *
 * <p>线程安全：所有读写都在 {@link #lock} 下执行，页面/详情/配置线程可并发调用。</p>
 */
public final class AsmrHistoryStore {

    /** 存储文件名。 */
    public static final String FILE_NAME = "history.json";

    /** 默认保存条数。 */
    public static final int DEFAULT_LIMIT = 20;

    /** 绝对上限（写盘/读取都裁剪，防止脏文件把内存撑大）。 */
    public static final int MAX_LIMIT = 500;

    /** 历史浏览条目。 */
    public record Entry(
            long workId,
            String sourceId,
            String title,
            String circleName,
            String coverUrl,
            String coverPath,
            boolean local,
            long openedAt) {

        public Entry {
            sourceId = sourceId == null ? "" : sourceId.trim();
            title = title == null ? "" : title;
            circleName = circleName == null ? "" : circleName;
            coverUrl = coverUrl == null ? "" : coverUrl;
            coverPath = coverPath == null ? "" : coverPath;
        }
    }

    /** 读盘结果：条目 + 写盘时的保存上限（未记录时为 0，表示文件未携带上限）。 */
    private record Loaded(List<Entry> entries, int limit) {
    }

    private final Path file;
    private final Object lock = new Object();
    private final List<Entry> entries = new ArrayList<>();
    private int limit = DEFAULT_LIMIT;
    private boolean loaded;

    /**
     * @param preferredFile 期望的 history.json 路径；为 null 时回退系统临时目录
     */
    public AsmrHistoryStore(Path preferredFile) {
        Path target = preferredFile;
        if (target == null) {
            try {
                target = Path.of(System.getProperty("java.io.tmpdir", "."),
                        "salt-asmr-one", FILE_NAME);
            } catch (Throwable failure) {
                target = Path.of(FILE_NAME);
            }
        }
        this.file = target;
    }

    /** 实际使用的存储文件路径（诊断/测试用）。 */
    public Path file() {
        return file;
    }

    /** 当前保存上限（已按白名单/绝对上限裁剪）。 */
    public int limit() {
        synchronized (lock) {
            ensureLoadedLocked();
            return limit;
        }
    }

    /** 设置保存上限；不会立即裁剪，需调用 {@link #trim()}。 */
    public void limit(int value) {
        synchronized (lock) {
            ensureLoadedLocked();
            limit = clampLimit(value);
        }
    }

    /** 把上限裁剪为合法值（0=不记录；非法回退 {@link #DEFAULT_LIMIT}，最大 {@link #MAX_LIMIT}）。 */
    public static int clampLimit(int value) {
        if (value < 0) {
            return DEFAULT_LIMIT;
        }
        return Math.min(value, MAX_LIMIT);
    }

    /** v21：是否启用历史记录（limit=0 表示「不记录」）。 */
    public boolean enabled() {
        synchronized (lock) {
            ensureLoadedLocked();
            return limit > 0;
        }
    }

    /** 全部条目（按 openedAt 倒序）。 */
    public List<Entry> list() {
        synchronized (lock) {
            ensureLoadedLocked();
            return List.copyOf(entries);
        }
    }

    /**
     * 记录一次「进入详情」：同 workId+local 去重置顶，超上限截断，原子写盘。
     *
     * <p>v21：{@code requestedLimit == 0}（配置为「不记录」）时直接返回，不写盘、不改动已有记录。</p>
     */
    public void record(Entry entry, int requestedLimit) {
        if (entry == null || entry.workId() <= 0L) {
            return;
        }
        int effective = clampLimit(requestedLimit);
        if (effective == 0) {
            synchronized (lock) {
                limit = 0;
            }
            return;
        }
        synchronized (lock) {
            ensureLoadedLocked();
            limit = effective;
            List<Entry> next = new ArrayList<>(entries.size() + 1);
            next.add(entry);
            for (Entry existing : entries) {
                if (existing.workId() == entry.workId() && existing.local() == entry.local()) {
                    continue;
                }
                next.add(existing);
            }
            while (next.size() > limit) {
                next.remove(next.size() - 1);
            }
            entries.clear();
            entries.addAll(next);
            writeLocked();
            NativeUiLog.log("history: record workId=" + entry.workId()
                    + " local=" + (entry.local() ? "yes" : "no")
                    + " count=" + entries.size() + "/" + limit);
        }
    }

    /** 清空全部历史并写盘。 */
    public void clear() {
        synchronized (lock) {
            ensureLoadedLocked();
            entries.clear();
            writeLocked();
            NativeUiLog.log("history: cleared");
        }
    }

    /** 删除单条（同 workId + local）；返回是否有删除。 */
    public boolean remove(long workId, boolean local) {
        if (workId <= 0L) {
            return false;
        }
        synchronized (lock) {
            ensureLoadedLocked();
            boolean removed = false;
            for (int index = entries.size() - 1; index >= 0; index--) {
                Entry existing = entries.get(index);
                if (existing.workId() == workId && existing.local() == local) {
                    entries.remove(index);
                    removed = true;
                }
            }
            if (removed) {
                writeLocked();
                NativeUiLog.log("history: remove workId=" + workId + " local=" + (local ? "yes" : "no")
                        + " count=" + entries.size());
            }
            return removed;
        }
    }

    /** 按当前上限裁剪并落盘（配置变更后调用）；limit=0（不记录）时保留已有历史。 */
    public void trim() {
        synchronized (lock) {
            ensureLoadedLocked();
            if (limit <= 0 || entries.size() <= limit) {
                return;
            }
            while (entries.size() > limit) {
                entries.remove(entries.size() - 1);
            }
            writeLocked();
            NativeUiLog.log("history: trimmed to " + limit);
        }
    }

    // ------------------------------------------------------------------
    // 内部：加载 / 写盘
    // ------------------------------------------------------------------

    private void ensureLoadedLocked() {
        if (loaded) {
            return;
        }
        loaded = true;
        Loaded loadedData = readFile(file);
        entries.clear();
        entries.addAll(loadedData.entries());
        // 保存上限随文件持久化：重载时恢复，避免大文件被默认 20 条裁掉。
        if (loadedData.limit() > 0) {
            limit = clampLimit(loadedData.limit());
        }
        // v21：limit=0（不记录）时保留已有历史的内存列表，不能在这里裁剪掉。
        if (limit > 0) {
            while (entries.size() > limit) {
                entries.remove(entries.size() - 1);
            }
        }
        NativeUiLog.log("history: loaded entries=" + entries.size() + " limit=" + limit
                + " file=" + file);
    }

    private static Loaded readFile(Path file) {
        List<Entry> result = new ArrayList<>();
        if (file == null) {
            return new Loaded(result, 0);
        }
        try {
            if (!Files.isRegularFile(file)) {
                return new Loaded(result, 0);
            }
            byte[] bytes = Files.readAllBytes(file);
            Map<String, Object> object = AsmrJson.parseObject(bytes);
            if (object == null) {
                return new Loaded(result, 0);
            }
            int savedLimit = (int) AsmrJson.longValue(object.get("limit"), 0L);
            List<Object> rawEntries = AsmrJson.array(object.get("entries"));
            if (rawEntries == null) {
                return new Loaded(result, savedLimit);
            }
            for (Object raw : rawEntries) {
                Map<String, Object> item = AsmrJson.object(raw);
                if (item == null) {
                    continue;
                }
                long workId = AsmrJson.longValue(item.get("workId"), 0L);
                if (workId <= 0L) {
                    continue;
                }
                result.add(new Entry(
                        workId,
                        AsmrJson.string(item.get("sourceId")),
                        AsmrJson.string(item.get("title")),
                        AsmrJson.string(item.get("circleName")),
                        AsmrJson.string(item.get("coverUrl")),
                        AsmrJson.string(item.get("coverPath")),
                        AsmrJson.booleanValue(item.get("local"), false),
                        AsmrJson.longValue(item.get("openedAt"), 0L)));
            }
            // 按 openedAt 倒序（手写插入排序，条目量小）。
            int i = 1;
            while (i < result.size()) {
                Entry current = result.get(i);
                int j = i - 1;
                while (j >= 0 && result.get(j).openedAt() < current.openedAt()) {
                    result.set(j + 1, result.get(j));
                    j--;
                }
                result.set(j + 1, current);
                i++;
            }
            if (result.size() > MAX_LIMIT) {
                return new Loaded(new ArrayList<>(result.subList(0, MAX_LIMIT)), savedLimit);
            }
            return new Loaded(result, savedLimit);
        } catch (Throwable failure) {
            NativeUiLog.warn("history: load failed, reset", failure);
            result.clear();
        }
        return new Loaded(result, 0);
    }

    private void writeLocked() {
        String json = toJsonLocked();
        try {
            Path absolute = file.toAbsolutePath();
            Path parent = absolute.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path temporary = absolute.resolveSibling(absolute.getFileName().toString() + ".tmp");
            Files.writeString(temporary, json, StandardCharsets.UTF_8);
            try {
                Files.move(temporary, absolute,
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException | UnsupportedOperationException fallback) {
                Files.move(temporary, absolute, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Throwable failure) {
            NativeUiLog.warn("history: save failed", failure);
        }
    }

    private String toJsonLocked() {
        StringBuilder json = new StringBuilder(entries.size() * 160 + 64);
        json.append("{\n  \"version\": 1,\n  \"limit\": ").append(limit).append(",\n  \"entries\": [");
        for (int index = 0; index < entries.size(); index++) {
            Entry entry = entries.get(index);
            json.append(index == 0 ? "\n" : ",\n");
            json.append("    {\"workId\": ").append(entry.workId())
                    .append(", \"sourceId\": ").append(quote(entry.sourceId()))
                    .append(", \"title\": ").append(quote(entry.title()))
                    .append(", \"circleName\": ").append(quote(entry.circleName()))
                    .append(", \"coverUrl\": ").append(quote(entry.coverUrl()))
                    .append(", \"coverPath\": ").append(quote(entry.coverPath()))
                    .append(", \"local\": ").append(entry.local())
                    .append(", \"openedAt\": ").append(entry.openedAt())
                    .append("}");
        }
        json.append("\n  ]\n}\n");
        return json.toString();
    }

    private static String quote(String value) {
        if (value == null || value.isEmpty()) {
            return "\"\"";
        }
        StringBuilder builder = new StringBuilder(value.length() + 2);
        builder.append('"');
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '"' -> builder.append("\\\"");
                case '\\' -> builder.append("\\\\");
                case '\n' -> builder.append("\\n");
                case '\r' -> builder.append("\\r");
                case '\t' -> builder.append("\\t");
                default -> {
                    if (character < 0x20) {
                        builder.append(String.format("\\u%04x", (int) character));
                    } else {
                        builder.append(character);
                    }
                }
            }
        }
        return builder.append('"').toString();
    }
}
