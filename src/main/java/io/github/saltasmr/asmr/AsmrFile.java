package io.github.saltasmr.asmr;

import java.util.Locale;

/**
 * ASMR.ONE 作品内的一个<b>通用文件节点</b>（叶子），不区分展示用途。
 *
 * <p>tracks 目录树里的文件节点全部会保留在这里：{@code audio}（音频）、{@code text}
 * （字幕/台本）、{@code image}（图片）、{@code pdf}（PDF 台本）、{@code other}（其它），
 * 目录节点本身由 {@link AsmrDirNode} 表达。</p>
 *
 * <p>两个地址字段的语义（v6）：</p>
 * <ul>
 *   <li>{@link #url()}：**stream 优先**——{@code mediaStreamUrl}，缺失时回退
 *       {@code mediaDownloadUrl}；用于播放/预览（可能是 api 域受限地址或 CDN）。</li>
 *   <li>{@link #downloadUrl()}：tracks 节点原始 {@code mediaDownloadUrl}，可为
 *       {@code null}；用于“下载原文件”（通常是 CDN 直链，更稳定）。</li>
 * </ul>
 *
 * <p>兼容性：{@link AsmrWorkDetail#audioFiles()} / {@link AsmrWorkDetail#textFiles()}
 * 仍然只包含音频/文本，且行为不变；本类型只做“全部文件”的超集视图。旧 6 参构造器保留
 * （downloadUrl 为 null）。</p>
 *
 * @param type        文件类别：{@code audio} / {@code text} / {@code image} / {@code pdf} / {@code other}
 * @param title       文件名（含扩展名，保持服务端原始文本）
 * @param hash        服务端 hash（形如 {@code 1683351/1965827}），缺失为空串
 * @param url         可访问地址（mediaStreamUrl 优先，退回 mediaDownloadUrl）；都没有时为 {@code null}
 * @param size        字节数，缺失为 -1
 * @param folder      所在目录（相对路径，根目录为空串）
 * @param downloadUrl tracks 的 mediaDownloadUrl（原文件下载地址，可为 null）
 */
public record AsmrFile(
        String type,
        String title,
        String hash,
        String url,
        long size,
        String folder,
        String downloadUrl
) {

    /** 类别常量：音频。 */
    public static final String TYPE_AUDIO = "audio";
    /** 类别常量：文本（字幕/台本）。 */
    public static final String TYPE_TEXT = "text";
    /** 类别常量：图片。 */
    public static final String TYPE_IMAGE = "image";
    /** 类别常量：PDF。 */
    public static final String TYPE_PDF = "pdf";
    /** 类别常量：其它。 */
    public static final String TYPE_OTHER = "other";

    public AsmrFile {
        type = type == null || type.isBlank() ? TYPE_OTHER : type.trim().toLowerCase(Locale.ROOT);
        title = title == null ? "" : title;
        hash = hash == null ? "" : hash;
        folder = folder == null ? "" : folder;
        // url / downloadUrl 允许为 null：表示服务端没有提供对应地址。
    }

    /**
     * 兼容旧构造器（v5 及以前）：没有单独的 downloadUrl（视为 null）。
     */
    public AsmrFile(String type, String title, String hash, String url, long size, String folder) {
        this(type, title, hash, url, size, folder, null);
    }

    public boolean isAudio() {
        return TYPE_AUDIO.equals(type);
    }

    public boolean isText() {
        return TYPE_TEXT.equals(type);
    }

    public boolean isImage() {
        return TYPE_IMAGE.equals(type);
    }

    public boolean isPdf() {
        return TYPE_PDF.equals(type);
    }

    public boolean isOther() {
        return TYPE_OTHER.equals(type);
    }

    /** 是否有可访问地址（stream 优先结果）。 */
    public boolean hasUrl() {
        return url != null && !url.isBlank();
    }

    /** 是否提供原文件下载地址（tracks 的 mediaDownloadUrl）。 */
    public boolean hasDownloadUrl() {
        return downloadUrl != null && !downloadUrl.isBlank();
    }

    /** 下载优先地址：有 downloadUrl 用 downloadUrl，否则退回 url；都没有返回 null。 */
    public String preferredDownloadUrl() {
        return hasDownloadUrl() ? downloadUrl : (hasUrl() ? url : null);
    }
}
