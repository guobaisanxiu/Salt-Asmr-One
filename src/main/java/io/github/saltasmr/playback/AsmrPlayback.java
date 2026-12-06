package io.github.saltasmr.playback;

import java.util.List;

import io.github.saltasmr.media.AsmrLocalTrack;
import io.github.saltasmr.media.AsmrMedia;

/**
 * 把 {@link AsmrMedia} 交给 Salt 原生播放层的端口。
 *
 * <p>实现位于 {@code io.github.saltasmr.host.HostPlayback}，通过宿主内部反射与 Hook 完成：
 * 构造 {@code com.xuncorp.pisces.PiscesMediaItem}、注册本插件的私有流地址、把媒体项写入
 * 原生播放队列。任何失败都必须以异常向上报告，不允许静默失败或伪造成功。</p>
 *
 * <p>线程约束：{@link #replaceQueue} / {@link #playNow} 只应在用户明确动作时调用，
 * 可以在工作线程调用；UI 线程不得阻塞在网络上。</p>
 */
public interface AsmrPlayback extends AutoCloseable {

    /** 宿主探测与 Hook 是否就绪。 */
    boolean isAvailable();

    /** 队列一次性可容纳的最大曲目数（宿主限制，目前 10000）。 */
    int maxTracks();

    /** 插件媒体磁盘缓存当前占用字节数；未启用缓存时为 0。 */
    default long cacheBytes() {
        return 0L;
    }

    /** 媒体磁盘缓存的总字节限额；0 表示未启用/关闭写入。 */
    default long cacheLimitBytes() {
        return 0L;
    }

    /**
     * 立即调整媒体磁盘缓存总限额（音频区间与图片共用）。
     *
     * @param bytes {@code 0} 关闭新写入（已有条目可读，直到清理）；{@code -1} 无上限（不自动
     *              淘汰，仍统计占用）；正数为字节上限；小于 -1 时抛
     *              {@link IllegalArgumentException}
     */
    default void setCacheLimit(long bytes) {
        // 其他实现默认无操作。
    }

    /** 清空插件拥有的媒体磁盘缓存（调用返回后 {@link #cacheBytes()} 为 0）。 */
    default void clearCache() {
        // 其他实现默认无操作。
    }

    /** 读取缓存的封面/预览图；未命中或缓存未启用时返回 null。 */
    default byte[] cacheImage(String key) {
        return null;
    }

    /** 写入封面/预览图到共享媒体缓存；失败静默忽略（缓存为 best effort）。 */
    default void putCacheImage(String key, byte[] data) {
        // 其他实现默认无操作。
    }

    /**
     * 用给定曲目替换 Salt 原生播放队列并从 {@code startIndex} 开始播放。
     *
     * @throws Exception 权限撤销、宿主接口变化或队列操作失败
     */
    void replaceQueue(List<AsmrMedia> tracks, int startIndex) throws Exception;

    /**
     * 立即播放给定曲目（当前实现：追加到队首并播放第一首）。
     *
     * @throws Exception 同 {@link #replaceQueue}
     */
    void playNow(List<AsmrMedia> tracks) throws Exception;

    /**
     * 播放已下载的本地音频文件队列（离线）。
     *
     * <p>本地文件直接作为 {@code PiscesMediaItem.path} 交给宿主原有加载链，不注册 loopback
     * 地址、不创建媒体租约、不经过流拦截器。默认实现抛 {@link UnsupportedOperationException}，
     * 不支持本地播放的实现无需改动。</p>
     *
     * @param tracks     本地曲目（顺序即队列顺序）
     * @param startIndex 起始索引
     * @throws Exception 权限撤销、宿主不可用、文件不存在或队列操作失败
     */
    default void playLocal(List<AsmrLocalTrack> tracks, int startIndex) throws Exception {
        throw new UnsupportedOperationException("Local playback unavailable");
    }

    /** 释放 Hook、监听、临时文件与传输。可重复调用。 */
    @Override
    void close();
}
