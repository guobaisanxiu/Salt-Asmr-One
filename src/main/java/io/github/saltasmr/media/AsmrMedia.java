package io.github.saltasmr.media;

import java.util.Map;
import java.util.Objects;

/**
 * 一条可交给 Salt 原生播放器的在线音频描述。
 *
 * <p>插件内部只用这一个对象把 ASMR.ONE 的音频文件与宿主播放层解耦：UI 产生它，
 * 播放层把它变成原生媒体项并入队，传输层只认识 {@link #url()} 与 {@link #headers()}。</p>
 *
 * @param key             稳定身份，例如 {@code asmr:1683351:1965827}；同一作品同一文件保持不变
 * @param title           标题，显示在 Salt 播放页与队列
 * @param artist          艺术家（ASMR.ONE 中通常为社团 / circle 名）
 * @param album           专辑（这里使用作品标题）
 * @param albumArtist     专辑艺术家（这里使用社团名）
 * @param durationMs      时长，单位毫秒；未知时为 -1
 * @param url             上游媒体地址，通常来自 tracks 接口的 mediaStreamUrl
 * @param headers         访问上游媒体需要的额外请求头，可为空
 * @param coverJpeg       封面原始字节（JPEG/PNG），可为 null
 * @param contentLength   上游文件长度（字节），未知时为 -1
 */
public record AsmrMedia(
        String key,
        String title,
        String artist,
        String album,
        String albumArtist,
        long durationMs,
        String url,
        Map<String, String> headers,
        byte[] coverJpeg,
        long contentLength
) {
    public AsmrMedia {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(url, "url");
        artist = artist == null ? "" : artist;
        album = album == null ? "" : album;
        albumArtist = albumArtist == null ? "" : albumArtist;
        headers = headers == null ? Map.of() : Map.copyOf(headers);
        coverJpeg = coverJpeg == null ? null : coverJpeg.clone();
    }

    /** 返回封面副本，避免调用方修改内部状态。 */
    @Override
    public byte[] coverJpeg() {
        return coverJpeg == null ? null : coverJpeg.clone();
    }

    public boolean hasCover() {
        return coverJpeg != null && coverJpeg.length > 0;
    }
}
