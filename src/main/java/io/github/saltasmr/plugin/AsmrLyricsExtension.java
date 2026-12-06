package io.github.saltasmr.plugin;

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint;

import io.github.saltasmr.lyrics.AsmrLyrics;
import io.github.saltasmr.nativeui.NativeUiLog;

/**
 * Salt 播放扩展点：在宿主完成默认歌词加载之后（IO 线程）尝试为本插件的 ASMR.ONE 媒体项
 * 提供歌词。
 *
 * <p>返回标准 LRC 文本（宿主隐藏的 {@code SplDecoder} 会按 LRC 解析），无字幕 / 网络失败 /
 * 非本插件媒体项时返回 {@code null}，宿主保持原有歌词与回退逻辑，不会被打断。</p>
 *
 * <p>0.2.7 诊断版：三个歌词回调（{@code updateLyrics} / {@code onBeforeLoadLyrics} /
 * {@code onAfterLoadLyrics}）都写 {@code lyrics-ext:} 日志，用于真机确认「宿主到底有没有调用
 * 扩展 / 传入的 id 与 title 是什么 / 返回值长度」。日志读取 MediaItem 的 getter 全部 try/catch，
 * 兼容不同宿主版本缺少 getter 的情况。</p>
 *
 * <p>注册方式：{@code src/main/resources/META-INF/extensions.idx} 中写入本类全名（PF4J
 * LegacyExtensionFinder 索引），并带 {@link org.pf4j.Extension} 注解。</p>
 */
@org.pf4j.Extension
public final class AsmrLyricsExtension implements PlaybackExtensionPoint {

    /**
     * 歌词回调：宿主在读取内嵌歌词 / 本地歌词失败后调用（IO 线程）。
     *
     * <p>实现约束：不阻塞 UI 线程、不抛异常、不做危险状态变更；下载与解析全部委托给
     * {@link AsmrLyrics}，其内部保证任何失败都返回 {@code null}。</p>
     */
    @Override
    public String onAfterLoadLyrics(MediaItem mediaItem) {
        String id = safeGetter(() -> mediaItem == null ? "<null-item>" : mediaItem.getId(), "getter-id");
        String title = safeGetter(() -> mediaItem == null ? "" : mediaItem.getTitle(), "getter-title");
        String path = safeGetter(() -> mediaItem == null ? "" : mediaItem.getPath(), "getter-path");
        NativeUiLog.log("lyrics-ext: callback onAfterLoadLyrics id=" + id + " title=" + title
                + " path=" + path);
        if (mediaItem == null) {
            NativeUiLog.log("lyrics-ext: onAfterLoadLyrics -> null reason=null-media-item");
            return null;
        }
        try {
            String lrc = AsmrLyrics.load(mediaItem.getId(), mediaItem.getTitle());
            NativeUiLog.log("lyrics-ext: onAfterLoadLyrics -> "
                    + (lrc == null ? "null" : "len=" + lrc.length()));
            return lrc;
        } catch (Throwable failure) {
            // 扩展点不能把异常抛回宿主：失败即回退宿主默认歌词逻辑。
            NativeUiLog.warn("lyrics-ext: onAfterLoadLyrics failed", failure);
            return null;
        }
    }

    /**
     * 歌词回调（宿主在加载歌词前调用）：本插件只记录调用轨迹并返回 {@code null}，
     * 保持“不拦截宿主默认歌词来源”的既有行为，仅用于确认宿主回调顺序。
     */
    @Override
    public String onBeforeLoadLyrics(MediaItem mediaItem) {
        NativeUiLog.log("lyrics-ext: callback onBeforeLoadLyrics " + describe(mediaItem));
        return null;
    }

    /**
     * 歌词回调（宿主刷新歌词时调用）：只记录调用轨迹并返回 {@code null}（默认行为），
     * 不改变歌词来源与显示。
     */
    @Override
    public String updateLyrics(MediaItem mediaItem) {
        NativeUiLog.log("lyrics-ext: callback updateLyrics " + describe(mediaItem));
        return null;
    }

    // ------------------------------------------------------------------
    // 诊断工具（getter 全部兜底，禁止把异常抛给宿主）
    // ------------------------------------------------------------------

    private static String describe(MediaItem mediaItem) {
        String id = safeGetter(() -> mediaItem == null ? "<null-item>" : mediaItem.getId(), "getter-id");
        String title = safeGetter(() -> mediaItem == null ? "" : mediaItem.getTitle(), "getter-title");
        String path = safeGetter(() -> mediaItem == null ? "" : mediaItem.getPath(), "getter-path");
        return "id=" + id + " title=" + title + " path=" + path;
    }

    private interface Getter {
        String get();
    }

    /** 读取宿主 getter，缺失/抛错时返回 {@code <error:类名>} 而不是中断日志。 */
    private static String safeGetter(Getter getter, String label) {
        try {
            String value = getter.get();
            return value == null ? "" : value;
        } catch (Throwable failure) {
            return "<" + label + "-error:" + failure.getClass().getSimpleName() + ">";
        }
    }
}
