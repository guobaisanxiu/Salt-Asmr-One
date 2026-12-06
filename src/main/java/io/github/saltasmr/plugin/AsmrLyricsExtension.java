package io.github.saltasmr.plugin;

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint;

import io.github.saltasmr.lyrics.AsmrLyrics;

/**
 * Salt 播放扩展点：在宿主完成默认歌词加载之后（IO 线程）尝试为本插件的 ASMR.ONE 媒体项
 * 提供歌词。
 *
 * <p>返回标准 LRC 文本（宿主隐藏的 {@code SplDecoder} 会按 LRC 解析），无字幕 / 网络失败 /
 * 非本插件媒体项时返回 {@code null}，宿主保持原有歌词与回退逻辑，不会被打断。</p>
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
        if (mediaItem == null) {
            return null;
        }
        try {
            return AsmrLyrics.load(mediaItem.getId(), mediaItem.getTitle());
        } catch (Throwable failure) {
            // 扩展点不能把异常抛回宿主：失败即回退宿主默认歌词逻辑。
            return null;
        }
    }
}
