package io.github.saltasmr.asmr;

/**
 * ASMR.ONE 文本文件（字幕 / 台本），不直接参与播放。
 *
 * @param hash   原始 hash
 * @param title  文件名（含扩展名，例如 {@code Track01.wav.vtt}）
 * @param url    文本地址
 * @param size   字节数
 * @param folder 在作品 tracks 树中的所在目录（相对路径，根目录为空串），用于同目录字幕匹配
 */
public record AsmrTextFile(String hash, String title, String url, long size, String folder) {
    public AsmrTextFile {
        hash = hash == null ? "" : hash;
        title = title == null ? "" : title;
        url = url == null ? "" : url;
        folder = folder == null ? "" : folder;
    }

    /** 兼容旧构造：没有目录信息（视为作品根目录）。 */
    public AsmrTextFile(String hash, String title, String url, long size) {
        this(hash, title, url, size, "");
    }
}
