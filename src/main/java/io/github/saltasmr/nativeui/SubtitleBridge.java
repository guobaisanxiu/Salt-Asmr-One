/*
 * Salt ASMR One - native UI integration.
 *
 * Written for Salt ASMR One (v3): subtitle matching / manual selection bridge for the native
 * detail page. AsmrLyrics lives in another package owned by the login+lyrics task, so the new
 * matchSubtitle / subtitleCandidates / setManualSelection / clearManualSelection helpers are
 * located reflectively: the v3 UI compiles and works with the older public API
 * (findSubtitle) and automatically upgrades when the new helpers appear.
 */
package io.github.saltasmr.nativeui;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.github.saltasmr.asmr.AsmrAudioFile;
import io.github.saltasmr.asmr.AsmrTextFile;
import io.github.saltasmr.asmr.AsmrWorkDetail;
import io.github.saltasmr.lyrics.AsmrLyrics;

/**
 * 字幕匹配与手动选择桥（供 Compose 详情页使用）。
 *
 * <p>自动匹配优先调用 {@code AsmrLyrics.matchSubtitle(detail, audioFileName)}（task-7 新增），
 * 未就绪时回退现有 {@code AsmrLyrics.findSubtitle(detail, fileId, mediaTitle)}。</p>
 *
 * <p>手动选择优先调用 {@code AsmrLyrics.setManualSelection(...)} / {@code clearManualSelection(...)}
 * （参数签名在 task-7 中可能微调，这里按参数类型自适应尝试），同时在本类内存表里记录 UI 状态；
 * 新 API 就绪后播放歌词会使用同一选择。</p>
 */
public final class SubtitleBridge {

    /** 手动选择表：workId|audioKey → 文本文件。 */
    private static final Map<String, AsmrTextFile> MANUAL = new ConcurrentHashMap<>();

    private static volatile String apiState;

    private SubtitleBridge() {
    }

    /** 匹配结果：文件 + 是否手动选择 + 来源说明。 */
    public record Result(AsmrTextFile file, boolean manual, String note) {
        public boolean found() {
            return file != null;
        }
    }

    /**
     * 当前音频应使用的字幕：优先手动选择，其次自动匹配。
     */
    public static Result current(long workId, AsmrWorkDetail detail, AsmrAudioFile audio) {
        if (audio == null) {
            return new Result(null, false, "未选择音频");
        }
        String audioKey = canonicalKey(workId, audio);
        // 后端是手动选择的权威来源（同一音频统一用 audio.hash() 作为 key）。
        String manualHash = callManualQuery(workId, audioKey);
        AsmrTextFile manual = findByHash(detail, manualHash);
        if (manual == null) {
            manual = MANUAL.get(key(workId, audio));
        }
        if (manual != null) {
            return new Result(manual, true, "手动选择");
        }
        AsmrTextFile auto = auto(workId, detail, audio);
        if (auto != null) {
            return new Result(auto, false, "自动匹配");
        }
        return new Result(null, false, "未匹配");
    }

    /** 自动匹配（不读取手动选择）：先按音频文件 ID + 文件名精确匹配，再退回通用文件名匹配。 */
    public static AsmrTextFile auto(long workId, AsmrWorkDetail detail, AsmrAudioFile audio) {
        if (detail == null || audio == null) {
            return null;
        }
        try {
            AsmrTextFile precise = AsmrLyrics.findSubtitle(detail, audio.id(), audio.title());
            if (precise != null) {
                return precise;
            }
        } catch (Throwable failure) {
            NativeUiLog.warn("subtitle: findSubtitle failed", failure);
        }
        return callMatchSubtitle(detail, audio.title());
    }

    /** 该作品所有可选字幕（.vtt / .lrc，含目录），服务端顺序。 */
    public static List<AsmrTextFile> candidates(AsmrWorkDetail detail) {
        if (detail == null) {
            return List.of();
        }
        List<AsmrTextFile> reflective = callCandidates(detail);
        if (reflective != null) {
            return reflective;
        }
        List<AsmrTextFile> filtered = new ArrayList<>();
        for (AsmrTextFile file : detail.textFiles()) {
            String name = file.title() == null ? "" : file.title().toLowerCase(Locale.ROOT);
            if (name.endsWith(".vtt") || name.endsWith(".lrc")) {
                filtered.add(file);
            }
        }
        return List.copyOf(filtered);
    }

    /** 手动选择：写后端（同一音频统一 audio.hash()）并同步 UI 状态。 */
    public static void select(long workId, AsmrAudioFile audio, AsmrTextFile file) {
        if (audio == null || file == null) {
            return;
        }
        MANUAL.put(key(workId, audio), file);
        String audioKey = canonicalKey(workId, audio);
        boolean forwarded = callManualMethod("setManualSelection", workId, audioKey, file.hash());
        NativeUiLog.log("subtitle: manual selection set work=" + workId + ", audioKey="
                + audioKey + ", textHash=" + file.hash() + ", forwarded=" + forwarded);
    }

    /** 取消手动选择（回到自动匹配）。 */
    public static void clear(long workId, AsmrAudioFile audio) {
        if (audio == null) {
            return;
        }
        MANUAL.remove(key(workId, audio));
        String audioKey = canonicalKey(workId, audio);
        boolean forwarded = callManualMethod("clearManualSelection", workId, audioKey);
        NativeUiLog.log("subtitle: manual selection cleared work=" + workId
                + ", audioKey=" + audioKey + ", forwarded=" + forwarded);
    }

    /** 这个音频是否已有手动选择（后端优先，UI 内存表兜底）。 */
    public static boolean hasManual(long workId, AsmrAudioFile audio) {
        if (audio == null) {
            return false;
        }
        return callManualQuery(workId, canonicalKey(workId, audio)) != null
                || MANUAL.containsKey(key(workId, audio));
    }

    /**
     * 插件停用/重新安装时清空 UI 侧手动状态（后端 {@code AsmrLyrics.uninstall()} 已清空全局状态，
     * 这里只同步本桥的内存表，避免下次启用时显示过期选择）。
     */
    public static void reset() {
        MANUAL.clear();
        boolean forwarded = invokeStaticNoArgs("clearAllManualSelections");
        apiState = "reset(forwarded=" + forwarded + ")";
        NativeUiLog.log("subtitle: manual selection state reset (forwarded=" + forwarded + ")");
    }

    /** 诊断文本：后端 API 可用性 + UI 内存表条数。 */
    public static String diagnostics() {
        return "queryApi=" + (findMethod("manualSelection") != null)
                + ", setApi=" + (findMethod("setManualSelection") != null)
                + ", manualEntries=" + MANUAL.size() + ", state=" + apiState;
    }

    public static boolean manualApiAvailable() {
        return findMethod("setManualSelection") != null;
    }

    /** 同一音频的规范 key：统一使用 {@code audio.hash()}（缺失时才退回队列 key）。 */
    static String canonicalKey(long workId, AsmrAudioFile audio) {
        String hash = audio.hash();
        if (hash != null && !hash.isBlank()) {
            return hash.trim();
        }
        return audio.key(workId);
    }

    private static AsmrTextFile findByHash(AsmrWorkDetail detail, String hash) {
        if (detail == null || hash == null || hash.isBlank()) {
            return null;
        }
        for (AsmrTextFile file : detail.textFiles()) {
            if (hash.equals(file.hash())) {
                return file;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 反射适配（新 API 未就绪时全部安全降级）
    // ------------------------------------------------------------------

    private static AsmrTextFile callMatchSubtitle(AsmrWorkDetail detail, String audioName) {
        Method method = findMethod("matchSubtitle");
        if (method == null) {
            note("matchSubtitle=missing");
            return null;
        }
        try {
            Object value = method.invoke(null, detail, audioName == null ? "" : audioName);
            note("matchSubtitle=ok");
            return value instanceof AsmrTextFile file ? file : null;
        } catch (ReflectiveOperationException | RuntimeException failure) {
            note("matchSubtitle=error:" + failure.getClass().getSimpleName());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<AsmrTextFile> callCandidates(AsmrWorkDetail detail) {
        Method method = findMethod("subtitleCandidates");
        if (method == null) {
            note("subtitleCandidates=missing");
            return null;
        }
        try {
            Object value = method.invoke(null, detail);
            note("subtitleCandidates=ok");
            if (!(value instanceof List<?> list)) {
                return null;
            }
            List<AsmrTextFile> result = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof AsmrTextFile file) {
                    result.add(file);
                }
            }
            return List.copyOf(result);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            note("subtitleCandidates=error:" + failure.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 调用手动选择/清除 API（最终签名 {@code (long workId, String audioKey, [String textHash])}）。
     * 参数类型按目标方法自适应，签名不符时只写日志并降级。
     */
    private static boolean callManualMethod(String name, long workId, String audioKey, String... extra) {
        Method method = findMethod(name);
        if (method == null) {
            note(name + "=missing");
            return false;
        }
        Class<?>[] parameters = method.getParameterTypes();
        if (parameters.length < 2) {
            note(name + "=signature-unsupported:" + parameters.length);
            return false;
        }
        Object[] args = new Object[parameters.length];
        args[0] = adapt(parameters[0], Long.valueOf(workId), workId);
        args[1] = adapt(parameters[1], audioKey, audioKey);
        if (args[0] == null || args[1] == null) {
            note(name + "=signature-unsupported:types");
            return false;
        }
        for (int index = 2; index < parameters.length; index++) {
            int extraIndex = index - 2;
            Object value = extraIndex < extra.length ? extra[extraIndex] : null;
            Object adapted = adapt(parameters[index], value, value);
            if (adapted == null) {
                note(name + "=signature-unsupported:arity");
                return false;
            }
            args[index] = adapted;
        }
        try {
            method.invoke(null, args);
            note(name + "=ok");
            return true;
        } catch (InvocationTargetException error) {
            NativeUiLog.warn("subtitle: " + name + " failed", error.getCause());
            return false;
        } catch (ReflectiveOperationException | RuntimeException error) {
            note(name + "=error:" + error.getClass().getSimpleName());
            return false;
        }
    }

    private static Object adapt(Class<?> type, Object preferred, Object fallback) {
        Class<?> target = wrap(type);
        if (preferred != null && target.isInstance(preferred)) {
            return preferred;
        }
        if (fallback != null && target.isInstance(fallback)) {
            return fallback;
        }
        if (target == String.class) {
            Object value = preferred == null ? fallback : preferred;
            return value == null ? null : String.valueOf(value);
        }
        return null;
    }

    /** 查询当前手动词幕 hash（后端 {@code manualSelection(workId, audioKey)}）；不可用时返回 null。 */
    private static String callManualQuery(long workId, String audioKey) {
        Method method = findMethod("manualSelection");
        if (method == null) {
            return null;
        }
        try {
            Object value = method.invoke(null, workId, audioKey);
            note("manualSelection=ok");
            return value instanceof String text && !text.isBlank() ? text : null;
        } catch (ReflectiveOperationException | RuntimeException failure) {
            note("manualSelection=error:" + failure.getClass().getSimpleName());
            return null;
        }
    }

    private static boolean invokeStaticNoArgs(String name) {
        Method method = findMethod(name);
        if (method == null || method.getParameterCount() != 0) {
            return false;
        }
        try {
            method.invoke(null);
            return true;
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return false;
        }
    }

    private static Class<?> wrap(Class<?> type) {
        if (!type.isPrimitive()) {
            return type;
        }
        if (type == long.class) {
            return Long.class;
        }
        if (type == int.class) {
            return Integer.class;
        }
        if (type == boolean.class) {
            return Boolean.class;
        }
        if (type == double.class) {
            return Double.class;
        }
        if (type == float.class) {
            return Float.class;
        }
        return type;
    }

    private static Method findMethod(String name) {
        try {
            for (Method method : AsmrLyrics.class.getMethods()) {
                if (method.getName().equals(name) && java.lang.reflect.Modifier.isStatic(method.getModifiers())) {
                    return method;
                }
            }
        } catch (Throwable failure) {
            NativeUiLog.warn("subtitle: reflection failed for " + name, failure);
        }
        return null;
    }

    private static void note(String value) {
        String previous = apiState;
        if (previous == null || !previous.contains(value)) {
            apiState = previous == null ? value : previous + ";" + value;
            NativeUiLog.log("subtitle: " + value);
        }
    }

    private static String key(long workId, AsmrAudioFile audio) {
        return workId + "|" + audio.key(workId);
    }
}
