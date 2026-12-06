package io.github.saltasmr.asmr;

/**
 * ASMR.ONE 音频文件。
 *
 * @param id       服务端 hash 中的文件 ID（{@code workId/fileId} 的后半段）
 * @param hash     原始 hash，形如 {@code 1683351/1965827}
 * @param title    文件名 / 标题，含扩展名
 * @param url      可播放的媒体地址（mediaStreamUrl，Range 可用）
 * @param size     文件字节数，未知为 -1
 * @param folder   在作品 tracks 树中的所在目录（相对路径，根目录为空串），用于同目录字幕匹配
 */
public record AsmrAudioFile(
        long id,
        String hash,
        String title,
        String url,
        long size,
        String folder
) {
    public AsmrAudioFile {
        hash = hash == null ? "" : hash;
        title = title == null ? "" : title;
        url = url == null ? "" : url;
        folder = folder == null ? "" : folder;
    }

    /** 兼容旧构造：没有目录信息（视为作品根目录）。 */
    public AsmrAudioFile(long id, String hash, String title, String url, long size) {
        this(id, hash, title, url, size, "");
    }

    /** 稳定身份，用于 Salt 队列内区分曲目。 */
    public String key(long workId) {
        return "asmr:" + workId + ":" + id;
    }
}
