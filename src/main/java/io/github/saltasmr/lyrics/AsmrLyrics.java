package io.github.saltasmr.lyrics;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.saltasmr.asmr.AsmrAudioFile;
import io.github.saltasmr.asmr.AsmrTextFile;
import io.github.saltasmr.asmr.AsmrWorkDetail;

/**
 * ASMR.ONE 字幕 → Salt 歌词（LRC）转换器。
 *
 * <p>数据来源：作品 tracks 树里 {@code type=="text"} 且扩展名为 {@code .vtt} / {@code .lrc}
 * 的文件。匹配规则参考 Yuro 的 {@code lib/core/subtitle/utils/subtitle_matcher.dart}：</p>
 * <ul>
 *   <li>只在与当前音频<b>同一目录</b>的兄弟文件中找字幕；</li>
 *   <li>候选名同时支持 {@code aa.vtt} 与 {@code aa.mp3.vtt} 两种命名（LRC 同理）；</li>
 *   <li>{@code .txt} 台本没有时间轴，永远不返回。</li>
 * </ul>
 *
 * <p>网络访问通过 {@link Provider} 注入（由插件主类在 {@code start()} 时调用
 * {@link #install(Provider)} 注入，{@code stop()} 时 {@link #uninstall()}），本类不创建
 * 全局网络客户端。Provider 方法在宿主 IO 线程同步调用，允许抛 {@link IOException}；
 * 本类对外承诺 <b>任何失败都只返回 {@code null}，绝不把异常抛给宿主</b>。</p>
 *
 * <p>歌词来源优先级：<b>本地注册歌词 &gt; 手动选择 &gt; 自动同名匹配 &gt; 无</b>。自动匹配规则见
 * {@link #findSubtitle(AsmrWorkDetail, long, String)}；手动选择 API 见
 * {@link #setManualSelection(long, String, String)} 等，详情页可用
 * {@link #matchSubtitle(AsmrWorkDetail, String)} 展示自动匹配结果、
 * {@link #subtitleCandidates(AsmrWorkDetail)} 列出全部可选字幕；离线播放可先用
 * {@link #toLrc(String)} 把本地 VTT/LRC 转成 LRC，再 {@link #registerLocalLyrics(String, String)}
 * 注册（命中时完全不访问网络）。</p>
 *
 * <p>线程模型：{@link #load} 内部串行化（同一个进程内同一时刻只下载一条字幕），并使用
 * 有界 LRU + 5 分钟 TTL 缓存 tracks 详情与转换后的 LRC；手动选择使用
 * {@link java.util.concurrent.ConcurrentHashMap}，可被 UI 线程与宿主 IO 线程并发读写；
 * 缓存和锁都只在后台 IO 线程使用。</p>
 */
public final class AsmrLyrics {

    /** Salt 媒体项 id 前缀；完整形态 {@code saltasmr:asmr:<workId>:<fileId>:<nonce>}。 */
    public static final String MEDIA_ID_PREFIX = "saltasmr:asmr:";

    /** 单条字幕文件下载上限（字节），超过视为异常内容直接放弃。 */
    private static final int MAX_TEXT_BYTES = 2 * 1024 * 1024;

    /** 单个 VTT 最多解析的 cue 数，防止异常文件把内存撑爆。 */
    private static final int MAX_CUES = 20_000;

    /** tracks 详情缓存：条目上限与 TTL。 */
    private static final int DETAIL_CACHE_SIZE = 12;
    private static final long DETAIL_TTL_NANOS = 5L * 60L * 1_000_000_000L;

    /** 转换结果缓存：条目上限与 TTL。 */
    private static final int LYRIC_CACHE_SIZE = 64;
    private static final long LYRIC_TTL_NANOS = 5L * 60L * 1_000_000_000L;

    /** 字幕里允许出现的标签：{@code <c>}、{@code <v Name>}、{@code <i>} 等，整段剥离。 */
    private static final Pattern VTT_TAG = Pattern.compile("<[^>]*>");

    /** 单行多时间戳 LRC（{@code [00:01.20][00:03.40]text}）判断用。 */
    private static final Pattern LRC_TIMESTAMP_LINE =
            Pattern.compile("\\[\\d{1,4}:\\d{1,2}(?:[.:]\\d{1,6})?\\]");

    private static final Pattern NUMERIC_ENTITY = Pattern.compile("&#(x?)([0-9a-fA-F]+);");

    /** v19 跨目录同名回退：字幕扩展名（从 text 文件基名剥离）。 */
    private static final String[] SUBTITLE_SUFFIXES = {".vtt", ".lrc", ".txt"};

    /** v19 跨目录同名回退：音频扩展名（text 形如 aa.mp3.vtt 时继续剥离末尾音频扩展名）。 */
    private static final String[] AUDIO_SUFFIXES = {
            ".mp3", ".wav", ".flac", ".m4a", ".aac", ".ogg", ".opus", ".wma"
    };

    /** 网络/详情提供者；由插件侧注入，避免在字幕包里 new 全局单例。 */
    public interface Provider {

        /**
         * 拉取作品 tracks 详情（应按 workId 复用缓存，避免每次歌词回调都请求网络）。
         *
         * @param workId 作品 ID（来自媒体项 id）
         * @return 作品详情；未知作品返回 {@code null} 即可
         * @throws IOException 网络失败（由 {@link AsmrLyrics#load} 兜底为 {@code null}）
         */
        AsmrWorkDetail detail(long workId) throws IOException;

        /**
         * 下载字幕文本原始字节（就是 {@code AsmrApi.fetchBytes(url)} 的能力）。
         *
         * @param url 字幕文件的 mediaStreamUrl / mediaDownloadUrl
         * @throws IOException 网络失败（由 {@link AsmrLyrics#load} 兜底为 {@code null}）
         */
        byte[] fetchBytes(String url) throws IOException;
    }

    /**
     * 诊断日志钩子（0.2.7 诊断版）：由插件主类注入，把歌词链路的关键步骤写到宿主日志
     * （native-ui.log）里，用于真机排查“extension 是否被调用 / id 是否匹配 / 详情与下载是否成功”。
     *
     * <p>本接口不依赖 nativeui 包（避免包依赖环），实现方自行加前缀；任何异常都会被
     * {@link #diag(String)} 吞掉，绝不影影响歌词/播放逻辑。</p>
     */
    public interface Diagnostics {
        void log(String message);
    }

    /** 解析出来的媒体身份。 */
    private record Identity(long workId, long fileId) {
        String cacheKey() {
            return workId + ":" + fileId;
        }
    }

    private record CachedDetail(AsmrWorkDetail detail, long loadedAtNanos) {
    }

    private record CachedLyric(String lrc, long loadedAtNanos) {
    }

    private record Cue(long startMillis, String text) {
    }

    /**
     * 一次手动选择查询结果。
     *
     * @param present         该音频是否有手动选择
     * @param matchedAudioKey 命中的内部音频键（用于清理过期选择）
     * @param textHash        手动选择的字幕文件 hash（或容错匹配到的 title）
     * @param textFile        在当前作品详情中解析出的字幕文件；选择已过期时为 {@code null}
     */
    private record ManualSelection(boolean present, String matchedAudioKey, String textHash,
                                   AsmrTextFile textFile) {
        static final ManualSelection NONE = new ManualSelection(false, null, null, null);
    }

    private static volatile Provider provider;

    /** 诊断日志钩子；null 表示关闭（插件未启用 / 已停用）。 */
    private static volatile Diagnostics diagnostics;

    /** 串行化“取详情 → 匹配 → 下载 → 转换”这条链路，避免同一时间重复占用网络。 */
    private static final Object LOAD_LOCK = new Object();
    private static final Object DETAIL_LOCK = new Object();
    private static final Object LYRIC_LOCK = new Object();

    /** provider 代次：安装/卸载/更换 Provider 时递增，阻止旧的在途加载把结果写回新会话缓存。 */
    private static final java.util.concurrent.atomic.AtomicLong GENERATION =
            new java.util.concurrent.atomic.AtomicLong();

    /** 有界 LRU：作品 id → 详情（5 分钟内复用）。 */
    private static final Map<Long, CachedDetail> DETAIL_CACHE =
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, CachedDetail> eldest) {
                    return size() > DETAIL_CACHE_SIZE;
                }
            };

    /** 有界 LRU：{@code workId:fileId} → 转换后的 LRC（5 分钟内复用）。 */
    private static final Map<String, CachedLyric> LYRIC_CACHE =
            new LinkedHashMap<>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedLyric> eldest) {
                    return size() > LYRIC_CACHE_SIZE;
                }
            };

    /**
     * 手动选择表：{@code workId → (音频键 → 字幕文件 hash)}。
     *
     * <p>音频键由 {@link #canonicalAudioKey(String)} 归一化，兼容音频 hash
     * （{@code workId/fileId}）、{@code AsmrAudioFile.key(workId)}（{@code asmr:work:file}）、
     * 媒体项 id 与纯 fileId。外层/内层都是 {@link ConcurrentHashMap}，可被 UI 线程与宿主 IO
     * 线程并发读写；Provider 更换或卸载时整体清空。</p>
     */
    private static final ConcurrentHashMap<Long, ConcurrentHashMap<String, String>> MANUAL_SELECTIONS =
            new ConcurrentHashMap<>();

    /** 本地离线歌词表上限（媒体项 id → 规范化 LRC），防止离线作品很多时无限增长。 */
    private static final int MAX_LOCAL_LYRICS = 512;

    /**
     * 本地离线歌词注册表：{@code mediaItemId → 规范化 LRC}。
     *
     * <p>下载作品离线播放时由 native-ui / 下载流程调用 {@link #registerLocalLyrics} 写入；
     * 扩展点优先返回这里的歌词，<b>完全不访问网络</b>。键支持完整媒体项 id（含 nonce）与稳定
     * 前缀（{@code saltasmr:asmr:<workId>:<fileId>}、{@code saltasmr:local:<workId>:<fileId>}），
     * 因此同一音频重建队列后仍能命中。{@link ConcurrentHashMap}，UI 线程与宿主 IO 线程可并发
     * 读写；Provider 更换 / 卸载 / 插件停用时清空。</p>
     */
    private static final ConcurrentHashMap<String, String> LOCAL_LYRICS = new ConcurrentHashMap<>();

    private AsmrLyrics() {
    }

    // ------------------------------------------------------------------
    // Provider 注入
    // ------------------------------------------------------------------

    /**
     * 注入网络/详情提供者（由插件主类在 {@code start()} 时调用）。
     *
     * <p>建议实现（Lead 侧）：</p>
     * <pre>{@code
     * AsmrLyrics.install(new AsmrLyrics.Provider() {
     *     public AsmrWorkDetail detail(long workId) throws IOException { return service.detail(workId); }
     *     public byte[] fetchBytes(String url) throws IOException { return service.fetchCover(url); }
     * });
     * }</pre>
     *
     * <p>本方法只做状态切换与缓存清理，<b>不会等待</b>正在进行的字幕下载，因此可以在 UI
     * 线程安全调用；更换 Provider 时旧加载的结果不会写回新会话缓存。</p>
     *
     * @param newProvider 提供者；传 {@code null} 等价于 {@link #uninstall()}
     */
    public static void install(Provider newProvider) {
        Provider previous = provider;
        provider = newProvider;
        boolean changed = previous != newProvider || newProvider == null;
        diag("provider " + (newProvider == null ? "clear" : "install")
                + " changed=" + changed);
        if (changed) {
            GENERATION.incrementAndGet();
            clearCaches();
            // 登录态 / 插件实例变化后，旧的手动选择不再可靠（字幕 hash 与账号可见性都可能变化）。
            clearAllManualSelections();
            // 本地离线歌词属于上一次播放会话的下载状态，换 Provider / 停用时一并清理。
            clearLocalLyrics();
        }
    }

    /** 移除提供者并清空缓存（插件停用时调用）。 */
    public static void uninstall() {
        install(null);
    }

    /** 当前是否已注入提供者（诊断用）。 */
    public static boolean isInstalled() {
        return provider != null;
    }

    /**
     * 注入/清除诊断日志钩子（0.2.7 诊断版）。
     *
     * <p>插件主类在 {@code start()} 注入 Provider 后调用本方法，把日志接到 {@code NativeUiLog}
     * （消息统一带 {@code lyrics:} 前缀）；{@code stop()} 时传 {@code null} 关闭。</p>
     *
     * @param sink 日志接收器；{@code null} 表示关闭
     */
    public static void setDiagnostics(Diagnostics sink) {
        diagnostics = sink;
    }

    /** 写一条诊断日志；未启用 / sink 抛异常时静默忽略，绝不影响歌词行为。 */
    private static void diag(String message) {
        Diagnostics sink = diagnostics;
        if (sink == null) {
            return;
        }
        try {
            sink.log(message);
        } catch (Throwable ignored) {
            // 诊断日志失败不能影响歌词/播放。
        }
    }

    // ------------------------------------------------------------------
    // 对外入口（宿主 IO 线程调用；永不抛异常）
    // ------------------------------------------------------------------

    /**
     * 为当前 Salt 媒体项解析歌词。
     *
     * <p>只处理本插件创建的媒体项（id 形如 {@code saltasmr:asmr:<workId>:<fileId>:<nonce>}）；
     * 其它来源、无字幕、网络失败、解析失败一律返回 {@code null}，由宿主保持原有歌词逻辑。</p>
     *
     * <p>优先级：<b>本地注册歌词 &gt; 手动选择 &gt; 自动同名匹配 &gt; 无</b>。本地歌词命中时
     * 立即返回，<b>完全不访问 Provider（零网络）</b>，因此离线播放也能显示歌词；手动选择命中但
     * 字幕下载/解析失败时返回 {@code null}（不偷偷退回自动匹配，避免用户看到与选择不符的内容）；
     * 手动选择指向的字幕已不在当前作品详情里（过期选择）时会自动清掉该选择并回退自动匹配。</p>
     *
     * @param mediaItemId 宿主回调里的 {@code MediaItem.getId()}
     * @param mediaTitle  宿主回调里的 {@code MediaItem.getTitle()}（我们的音频文件名）
     * @return 标准 LRC 文本；无可用歌词时 {@code null}
     */
    public static String load(String mediaItemId, String mediaTitle) {
        String safeId = safeText(mediaItemId, 160);
        String safeTitle = safeText(mediaTitle, 120);
        diag("enter id=" + safeId + " title=" + safeTitle);
        try {
            // 1) 本地离线歌词：命中即刻返回，不读详情、不下载、不依赖 Provider。
            String local = localLyrics(mediaItemId);
            if (local != null && !local.isBlank()) {
                diag("local-hit len=" + local.length());
                return local;
            }
            diag("local-miss");
            // 2) 在线路径（手动选择 > 自动匹配）。
            Provider current = provider;
            if (current == null) {
                diag("return null reason=no-provider");
                return null;
            }
            Identity identity = parseIdentity(mediaItemId);
            if (identity == null) {
                diag("return null reason=bad-id");
                return null;
            }
            long generation = GENERATION.get();
            synchronized (LOAD_LOCK) {
                AsmrWorkDetail detail = cachedDetail(current, identity.workId());
                if (detail == null) {
                    diag("return null reason=detail-null work=" + identity.workId());
                    return null;
                }
                AsmrAudioFile audio = locateAudio(detail, identity.fileId(), mediaTitle);
                diag(audio == null
                        ? "audio unmatched file=" + identity.fileId() + " title=" + safeTitle
                        : "audio file=" + audio.id() + " folder=" + safeText(audio.folder(), 80)
                                + " hash=" + safeText(audio.hash(), 80));
                ManualSelection manual = lookupManualSelection(
                        identity.workId(), identity.fileId(), mediaTitle, audio, detail);
                if (manual.present()) {
                    diag(manual.textFile() == null
                            ? "manual stale key=" + safeText(manual.matchedAudioKey(), 80)
                                    + " hash=" + safeText(manual.textHash(), 80)
                            : "manual hit hash=" + safeText(manual.textHash(), 80)
                                    + " file=" + safeText(manual.textFile().title(), 120));
                } else {
                    diag("manual miss");
                }
                if (manual.present() && manual.textFile() == null) {
                    // 过期选择（字幕已被服务端移除 / 换了作品）：清掉并回退自动匹配。
                    removeManualSelection(identity.workId(), manual.matchedAudioKey());
                    manual = ManualSelection.NONE;
                }
                String cacheKey = manual.present()
                        ? identity.cacheKey() + "@" + manual.textHash()
                        : identity.cacheKey();
                CachedLyric cached = lyricCacheLookup(cacheKey);
                if (cached != null) {
                    diag("cache-hit key=" + safeText(cacheKey, 120) + " len=" + cached.lrc().length());
                    return cached.lrc();
                }
                diag("cache-miss key=" + safeText(cacheKey, 120));
                AsmrTextFile subtitle = manual.present()
                        ? manual.textFile()
                        : findSubtitle(detail, identity.fileId(), mediaTitle);
                if (subtitle == null) {
                    diag("return null reason=no-match audioFolder="
                            + (audio == null ? "?" : safeText(audio.folder(), 80))
                            + " textFiles=" + detail.textFiles().size());
                    return null;
                }
                diag("match folder=" + safeText(subtitle.folder(), 80)
                        + " file=" + safeText(subtitle.title(), 120)
                        + " hash=" + safeText(subtitle.hash(), 80));
                if (subtitle.url().isBlank()) {
                    diag("return null reason=subtitle-no-url file=" + safeText(subtitle.title(), 120));
                    return null;
                }
                String lrc;
                try {
                    lrc = fetchAndConvert(current, subtitle);
                } catch (Throwable failure) {
                    // 宿主 IO 线程上不允许抛出：网络/解析/宿主异常都按“没有歌词”处理。
                    diag("return null reason=fetch-convert-ex " + describe(failure));
                    return null;
                }
                if (lrc == null || lrc.isBlank()) {
                    diag("return null reason=convert-empty file=" + safeText(subtitle.title(), 120));
                    return null;
                }
                if (generation == GENERATION.get() && provider == current) {
                    lyricCachePut(cacheKey, lrc);
                    diag("cache-put key=" + safeText(cacheKey, 120) + " len=" + lrc.length());
                } else {
                    diag("cache-skip reason=provider-changed");
                }
                diag("return lrc len=" + lrc.length());
                return lrc;
            }
        } catch (Throwable failure) {
            diag("return null reason=exception " + describe(failure));
            return null;
        }
    }

    /** 下载字幕文件并转换为 LRC；失败返回 {@code null}（由调用方决定是否兜底）。 */
    private static String fetchAndConvert(Provider current, AsmrTextFile subtitle) throws IOException {
        if (subtitle == null || subtitle.url().isBlank()) {
            diag("fetch skip reason=no-url");
            return null;
        }
        String safeUrl = safeUrlText(subtitle.url());
        diag("fetch begin " + safeUrl);
        byte[] bytes;
        try {
            bytes = current.fetchBytes(subtitle.url());
        } catch (IOException failure) {
            diag("fetch fail " + safeUrl + " -> " + describe(failure));
            throw failure;
        }
        int length = bytes == null ? 0 : bytes.length;
        diag("fetch bytes=" + length + " " + safeUrl);
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_TEXT_BYTES) {
            diag("fetch reject reason=bytes=" + length + " limit=" + MAX_TEXT_BYTES);
            return null;
        }
        String lrc = convertSubtitle(subtitle.title(), decodeText(bytes));
        if (lrc == null) {
            diag("vtt->lrc fail file=" + safeText(subtitle.title(), 120) + " bytes=" + length);
        } else {
            diag("vtt->lrc ok file=" + safeText(subtitle.title(), 120) + " len=" + lrc.length());
        }
        return lrc;
    }

    private static AsmrWorkDetail cachedDetail(Provider current, long workId) throws IOException {
        long now = System.nanoTime();
        synchronized (DETAIL_LOCK) {
            CachedDetail cached = DETAIL_CACHE.get(workId);
            if (cached != null && now - cached.loadedAtNanos() < DETAIL_TTL_NANOS) {
                AsmrWorkDetail cachedDetail = cached.detail();
                diag("detail-cache work=" + workId
                        + " audio=" + cachedDetail.audioFiles().size()
                        + " text=" + cachedDetail.textFiles().size());
                return cachedDetail;
            }
        }
        AsmrWorkDetail detail = current.detail(workId);
        if (detail != null) {
            synchronized (DETAIL_LOCK) {
                DETAIL_CACHE.put(workId, new CachedDetail(detail, System.nanoTime()));
            }
            diag("detail-fetch work=" + workId
                    + " audio=" + detail.audioFiles().size()
                    + " text=" + detail.textFiles().size());
        } else {
            diag("detail-null work=" + workId);
        }
        return detail;
    }

    private static CachedLyric lyricCacheLookup(String key) {
        synchronized (LYRIC_LOCK) {
            CachedLyric cached = LYRIC_CACHE.get(key);
            if (cached == null) {
                return null;
            }
            if (System.nanoTime() - cached.loadedAtNanos() >= LYRIC_TTL_NANOS) {
                LYRIC_CACHE.remove(key);
                diag("cache-expired key=" + safeText(key, 120));
                return null;
            }
            return cached;
        }
    }

    private static void lyricCachePut(String key, String lrc) {
        synchronized (LYRIC_LOCK) {
            LYRIC_CACHE.put(key, new CachedLyric(lrc, System.nanoTime()));
        }
    }

    private static void clearCaches() {
        synchronized (DETAIL_LOCK) {
            DETAIL_CACHE.clear();
        }
        synchronized (LYRIC_LOCK) {
            LYRIC_CACHE.clear();
        }
    }

    // ------------------------------------------------------------------
    // 媒体 id / 字幕匹配（纯逻辑，离线可测）
    // ------------------------------------------------------------------

    /** 解析 {@code saltasmr:asmr:<workId>:<fileId>:<nonce>}；格式不符返回 {@code null}。 */
    private static Identity parseIdentity(String mediaItemId) {
        if (mediaItemId == null) {
            diag("id-parse fail reason=null");
            return null;
        }
        String id = mediaItemId.trim();
        if (!id.regionMatches(true, 0, MEDIA_ID_PREFIX, 0, MEDIA_ID_PREFIX.length())) {
            diag("id-parse fail reason=prefix id=" + safeText(id, 160));
            return null;
        }
        String[] parts = id.split(":", 6);
        if (parts.length < 4) {
            diag("id-parse fail reason=segments=" + parts.length + " id=" + safeText(id, 160));
            return null;
        }
        try {
            long workId = Long.parseLong(parts[2].trim());
            long fileId = Long.parseLong(parts[3].trim());
            if (workId <= 0) {
                diag("id-parse fail reason=work-id work=" + workId + " id=" + safeText(id, 160));
                return null;
            }
            diag("id-parse ok work=" + workId + " file=" + fileId);
            return new Identity(workId, fileId);
        } catch (NumberFormatException invalid) {
            diag("id-parse fail reason=number id=" + safeText(id, 160));
            return null;
        }
    }

    /**
     * 在作品详情里为当前音频找字幕文件。
     *
     * <p>匹配顺序：</p>
     * <ol>
     *   <li>先按 Yuro 规则在<b>同目录</b>找：{@code aa.vtt} → {@code aa.mp3.vtt} →
     *       {@code aa.lrc} → {@code aa.mp3.lrc}（大小写不敏感）；</li>
     *   <li>v19：同目录未命中时做<b>跨目录同名回退</b>——音频基名（去扩展名）与 text 文件基名
     *       （去 {@code .vtt/.lrc/.txt} 及末尾 {@code .mp3/.wav} 等）相同即可；多候选取
     *       同目录 &gt; 父目录/最近祖先 &gt; 其它目录，再按服务端 tracks 顺序取第一个。
     *       用于字幕放在父目录（例：音频 {@code 音声/SEなし/xx.mp3}、字幕
     *       {@code 音声/01_...lrc}）的作品；</li>
     *   <li>目录信息缺失（旧数据 / 预览合成详情）时保留原有的“全作品唯一同名”兜底。</li>
     * </ol>
     *
     * @param detail     作品详情
     * @param fileId     音频文件 id（来自媒体项 id；未知传 -1）
     * @param mediaTitle 宿主回调里的音频标题，可为 {@code null}
     * @return 匹配到的字幕文件；没有时 {@code null}
     */
    public static AsmrTextFile findSubtitle(AsmrWorkDetail detail, long fileId, String mediaTitle) {
        if (detail == null) {
            return null;
        }
        AsmrAudioFile audio = locateAudio(detail, fileId, mediaTitle);
        String audioTitle = audio != null && !audio.title().isBlank()
                ? audio.title()
                : (mediaTitle == null ? "" : mediaTitle.trim());
        if (audioTitle.isEmpty()) {
            return null;
        }
        String folder = audio == null ? "" : audio.folder();
        List<String> candidates = subtitleNameCandidates(audioTitle);
        for (String candidate : candidates) {
            AsmrTextFile sameFolder = findInFolder(detail.textFiles(), folder, candidate);
            if (sameFolder != null) {
                return sameFolder;
            }
        }
        // v19：同目录未命中 → 跨目录同名回退（字幕可能在父目录 / 其它目录）。
        AsmrTextFile fallback = findCrossFolderFallback(detail.textFiles(), audioTitle, folder);
        if (fallback != null) {
            diag("match-fallback folder=" + safeText(fallback.folder(), 80)
                    + " file=" + safeText(fallback.title(), 120)
                    + " hash=" + safeText(fallback.hash(), 80));
            return fallback;
        }
        boolean folderKnown = audio != null && !folder.isBlank();
        if (folderKnown) {
            diag("match-fallback-none audioFolder=" + safeText(folder, 80)
                    + " textFiles=" + detail.textFiles().size());
            return null;
        }
        // 目录信息不可用（旧数据 / 预览数据）时才退化到全局唯一匹配，避免误取其它目录字幕。
        for (String candidate : candidates) {
            AsmrTextFile unique = findUniqueGlobally(detail.textFiles(), candidate);
            if (unique != null) {
                return unique;
            }
        }
        return null;
    }

    /**
     * 自动匹配 helper（供 native-ui 详情页显示“当前音频自动匹配到的字幕”）。
     *
     * <p>行为与扩展点内部完全一致：同目录优先 {@code aa.vtt} → {@code aa.mp3.vtt} →
     * {@code aa.lrc} → {@code aa.mp3.lrc}；同目录未命中后做 v19 跨目录同名回退（同目录 &gt;
     * 父目录/最近祖先 &gt; 其它目录，再按服务端顺序）；目录信息缺失时才做“全作品唯一同名”兜底。
     * 本方法不访问网络、不修改任何状态。</p>
     *
     * @param detail        作品详情（tracks 树拍平结果）
     * @param audioFileName 音频文件名（{@code AsmrAudioFile.title()} 或宿主回调标题）
     * @return 自动匹配到的字幕文件；没有时 {@code null}
     */
    public static AsmrTextFile matchSubtitle(AsmrWorkDetail detail, String audioFileName) {
        return findSubtitle(detail, -1L, audioFileName);
    }

    /**
     * 列出作品内所有可作为歌词的字幕文件（{@code .vtt} / {@code .lrc}，大小写不敏感），
     * 保持服务端 tracks 返回顺序；{@link AsmrTextFile#folder()} 保留相对目录，便于 UI 分组。
     *
     * <p>只返回带可用 URL 的节点；{@code .txt} / {@code .pdf} 台本不会出现在结果里。</p>
     *
     * @param detail 作品详情，可为 {@code null}
     * @return 不可变列表；无字幕时为空列表
     */
    public static List<AsmrTextFile> subtitleCandidates(AsmrWorkDetail detail) {
        if (detail == null) {
            return List.of();
        }
        List<AsmrTextFile> candidates = new ArrayList<>();
        for (AsmrTextFile file : detail.textFiles()) {
            String title = file.title().trim().toLowerCase(Locale.ROOT);
            if (!title.endsWith(".vtt") && !title.endsWith(".lrc")) {
                continue;
            }
            if (file.url().isBlank()) {
                continue;
            }
            candidates.add(file);
        }
        return List.copyOf(candidates);
    }

    // ------------------------------------------------------------------
    // 手动选择（详情页“手动指定字幕”）
    // ------------------------------------------------------------------

    /**
     * 为某作品的某条音频设置手动字幕（可跨目录，优先级高于自动匹配）。
     *
     * <p>参数归一化：{@code audioFileHashOrKey} 支持以下任意形态，效果相同：</p>
     * <ul>
     *   <li>音频 hash：{@code "1683351/1965843"}</li>
     *   <li>{@code AsmrAudioFile.key(workId)}：{@code "asmr:1683351:1965843"}</li>
     *   <li>媒体项 id：{@code "saltasmr:asmr:1683351:1965843:nonce"}</li>
     *   <li>纯 fileId：{@code "1965843"}（或音频标题，作为兜底 raw 键）</li>
     * </ul>
     *
     * <p>线程安全；会失效该作品已缓存的 LRC，使下一次歌词回调立即使用新选择。参数无效
     * （workId ≤ 0、音频键为空、字幕 hash 为空）时静默忽略，不抛异常。</p>
     *
     * @param workId             作品 ID
     * @param audioFileHashOrKey 音频 hash / key / 媒体项 id / 纯 fileId
     * @param textFileHash       目标字幕文件 hash（{@link AsmrTextFile#hash()}）
     */
    public static void setManualSelection(long workId, String audioFileHashOrKey, String textFileHash) {
        if (workId <= 0) {
            return;
        }
        String audioKey = canonicalAudioKey(audioFileHashOrKey);
        String textHash = textFileHash == null ? "" : textFileHash.trim();
        if (audioKey == null || textHash.isEmpty()) {
            return;
        }
        MANUAL_SELECTIONS
                .computeIfAbsent(workId, ignored -> new ConcurrentHashMap<>())
                .put(audioKey, textHash);
        invalidateLyricsForWork(workId);
    }

    /**
     * 清除某作品某条音频的手动字幕选择，恢复自动匹配。参数无效时静默忽略。
     *
     * @param workId             作品 ID
     * @param audioFileHashOrKey 与 {@link #setManualSelection} 相同的音频键形态
     */
    public static void clearManualSelection(long workId, String audioFileHashOrKey) {
        if (workId <= 0) {
            return;
        }
        String audioKey = canonicalAudioKey(audioFileHashOrKey);
        if (audioKey == null) {
            return;
        }
        ConcurrentHashMap<String, String> selections = MANUAL_SELECTIONS.get(workId);
        if (selections != null) {
            selections.remove(audioKey);
            if (selections.isEmpty()) {
                MANUAL_SELECTIONS.remove(workId, selections);
            }
        }
        invalidateLyricsForWork(workId);
    }

    /** 清空全部作品的手动字幕选择（插件停用 / 切换账号时调用）。线程安全。 */
    public static void clearAllManualSelections() {
        MANUAL_SELECTIONS.clear();
    }

    /**
     * 查询某作品某条音频当前的手动选择（供 UI 高亮“已手动选择”）。
     *
     * @param workId             作品 ID
     * @param audioFileHashOrKey 与 {@link #setManualSelection} 相同的音频键形态
     * @return 手动选择的字幕 hash；未选择 / 参数无效时 {@code null}
     */
    public static String manualSelection(long workId, String audioFileHashOrKey) {
        if (workId <= 0) {
            return null;
        }
        String audioKey = canonicalAudioKey(audioFileHashOrKey);
        if (audioKey == null) {
            return null;
        }
        ConcurrentHashMap<String, String> selections = MANUAL_SELECTIONS.get(workId);
        return selections == null ? null : selections.get(audioKey);
    }

    /**
     * 归一化音频键：媒体项 id / {@code asmr:work:file} → {@code id:fileId}；
     * 含 {@code /} 的 hash → {@code hash:原文}；纯数字 → {@code id:数字}；其它 → {@code raw:原文}。
     */
    private static String canonicalAudioKey(String audioFileHashOrKey) {
        if (audioFileHashOrKey == null) {
            return null;
        }
        String value = audioFileHashOrKey.trim();
        if (value.isEmpty()) {
            return null;
        }
        if (value.regionMatches(true, 0, MEDIA_ID_PREFIX, 0, MEDIA_ID_PREFIX.length())) {
            String[] parts = value.split(":", 6);
            if (parts.length >= 4) {
                String fileId = parts[3].trim();
                if (isDigits(fileId)) {
                    return "id:" + fileId;
                }
            }
        }
        if (value.regionMatches(true, 0, "asmr:", 0, "asmr:".length())) {
            String[] parts = value.split(":", 4);
            if (parts.length >= 3) {
                String fileId = parts[2].trim();
                if (isDigits(fileId)) {
                    return "id:" + fileId;
                }
            }
        }
        if (value.indexOf('/') >= 0 && !value.contains("://")) {
            return "hash:" + value;
        }
        if (isDigits(value)) {
            return "id:" + value;
        }
        return "raw:" + value;
    }

    private static boolean isDigits(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isDigit(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /** 手动选择查找：依次尝试 id / hash / 标题等内部键，返回第一个命中的选择。 */
    private static ManualSelection lookupManualSelection(long workId, long fileId, String mediaTitle,
                                                        AsmrAudioFile audio, AsmrWorkDetail detail) {
        ConcurrentHashMap<String, String> selections = MANUAL_SELECTIONS.get(workId);
        if (selections == null || selections.isEmpty()) {
            return ManualSelection.NONE;
        }
        for (String key : manualLookupKeys(fileId, audio, mediaTitle)) {
            String target = selections.get(key);
            if (target == null || target.isBlank()) {
                continue;
            }
            return new ManualSelection(true, key, target, findTextFileBySelection(detail, target));
        }
        return ManualSelection.NONE;
    }

    /** 当前音频可能对应的内部键列表（顺序即手动选择查找优先级）。 */
    private static List<String> manualLookupKeys(long fileId, AsmrAudioFile audio, String mediaTitle) {
        List<String> keys = new ArrayList<>(5);
        if (fileId > 0) {
            keys.add("id:" + fileId);
        }
        if (audio != null) {
            if (audio.id() > 0) {
                String idKey = "id:" + audio.id();
                if (!keys.contains(idKey)) {
                    keys.add(idKey);
                }
            }
            if (!audio.hash().isBlank()) {
                keys.add("hash:" + audio.hash().trim());
            }
            if (!audio.title().isBlank()) {
                keys.add("raw:" + audio.title().trim());
            }
        }
        if (mediaTitle != null && !mediaTitle.isBlank()) {
            String titleKey = "raw:" + mediaTitle.trim();
            if (!keys.contains(titleKey)) {
                keys.add(titleKey);
            }
        }
        return keys;
    }

    /** 按字幕 hash 找文件；容错再按字幕 title 找一次（调用方误传 title 时仍可用）。 */
    private static AsmrTextFile findTextFileBySelection(AsmrWorkDetail detail, String target) {
        if (target == null || target.isBlank()) {
            return null;
        }
        String value = target.trim();
        for (AsmrTextFile file : detail.textFiles()) {
            if (value.equalsIgnoreCase(file.hash().trim())) {
                return file;
            }
        }
        for (AsmrTextFile file : detail.textFiles()) {
            if (value.equalsIgnoreCase(file.title().trim())) {
                return file;
            }
        }
        return null;
    }

    private static void removeManualSelection(long workId, String audioKey) {
        if (audioKey == null) {
            return;
        }
        ConcurrentHashMap<String, String> selections = MANUAL_SELECTIONS.get(workId);
        if (selections != null) {
            selections.remove(audioKey);
            if (selections.isEmpty()) {
                MANUAL_SELECTIONS.remove(workId, selections);
            }
        }
    }

    /** 使某作品相关 LRC 缓存立即失效（选择变化后下一次回调重新下载）。 */
    private static void invalidateLyricsForWork(long workId) {
        String prefix = workId + ":";
        synchronized (LYRIC_LOCK) {
            LYRIC_CACHE.keySet().removeIf(key -> key.startsWith(prefix));
        }
    }

    private static AsmrAudioFile locateAudio(AsmrWorkDetail detail, long fileId, String mediaTitle) {
        List<AsmrAudioFile> audioFiles = detail.audioFiles();
        if (fileId > 0) {
            for (AsmrAudioFile file : audioFiles) {
                if (file.id() == fileId) {
                    return file;
                }
            }
        }
        String wanted = mediaTitle == null ? "" : mediaTitle.trim();
        if (wanted.isEmpty()) {
            return null;
        }
        for (AsmrAudioFile file : audioFiles) {
            if (file.title().equalsIgnoreCase(wanted)) {
                return file;
            }
        }
        String wantedBase = stripExtension(wanted);
        if (!wantedBase.isEmpty()) {
            for (AsmrAudioFile file : audioFiles) {
                if (stripExtension(file.title()).equalsIgnoreCase(wantedBase)) {
                    return file;
                }
            }
        }
        return null;
    }

    /** 生成字幕候选文件名，例如 {@code aa.mp3} → aa.vtt, aa.mp3.vtt, aa.lrc, aa.mp3.lrc。 */
    private static List<String> subtitleNameCandidates(String audioTitle) {
        String fileName = audioTitle == null ? "" : audioTitle.trim();
        if (fileName.isEmpty()) {
            return List.of();
        }
        String base = stripExtension(fileName);
        List<String> candidates = new ArrayList<>(4);
        addCandidate(candidates, base + ".vtt");
        addCandidate(candidates, fileName + ".vtt");
        addCandidate(candidates, base + ".lrc");
        addCandidate(candidates, fileName + ".lrc");
        return candidates;
    }

    private static void addCandidate(List<String> candidates, String candidate) {
        if (candidate.isBlank()) {
            return;
        }
        for (String existing : candidates) {
            if (existing.equalsIgnoreCase(candidate)) {
                return;
            }
        }
        candidates.add(candidate);
    }

    private static AsmrTextFile findInFolder(List<AsmrTextFile> files, String folder, String candidate) {
        for (AsmrTextFile file : files) {
            if (!sameFolder(file.folder(), folder)) {
                continue;
            }
            if (file.title().trim().equalsIgnoreCase(candidate)) {
                return file;
            }
        }
        return null;
    }

    private static boolean sameFolder(String left, String right) {
        String a = left == null ? "" : left.trim().replace('\\', '/');
        String b = right == null ? "" : right.trim().replace('\\', '/');
        while (a.endsWith("/")) a = a.substring(0, a.length() - 1);
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        return a.equalsIgnoreCase(b);
    }

    private static AsmrTextFile findUniqueGlobally(List<AsmrTextFile> files, String candidate) {
        AsmrTextFile unique = null;
        for (AsmrTextFile file : files) {
            if (!file.title().trim().equalsIgnoreCase(candidate)) {
                continue;
            }
            if (unique != null) {
                return null; // 多个目录同名候选：无法可靠判断，放弃。
            }
            unique = file;
        }
        return unique;
    }

    // ------------------------------------------------------------------
    // v19：跨目录同名回退（同目录未命中时，字幕可能放在父目录 / 其它目录）
    // ------------------------------------------------------------------

    /** 同名回退候选（rank 越小越优先；index 为服务端 tracks 顺序，用于稳定 tie-break）。 */
    private record ScoredTextFile(int rank, int index, AsmrTextFile file) {
    }

    /**
     * 在全部 text 文件里按“归一化基名相同”找字幕：音频基名去掉扩展名；text 基名去掉
     * {@code .vtt/.lrc/.txt} 后再去掉末尾 {@code .mp3/.wav} 等音频扩展名。
     *
     * <p>多候选排序：同目录（rank 0）&gt; 父目录 / 最近祖先（rank=深度差，越小越近）&gt;
     * 其它目录（rank 1000）；同 rank 再按服务端 tracks 顺序。只考虑 {@code .vtt/.lrc}，
     * {@code .txt} 台本不会参与。</p>
     */
    private static AsmrTextFile findCrossFolderFallback(List<AsmrTextFile> files, String audioTitle,
                                                        String audioFolder) {
        String audioBase = normalizeAudioBase(audioTitle);
        if (audioBase.isEmpty()) {
            return null;
        }
        String normalizedAudioFolder = normalizeFolder(audioFolder);
        List<ScoredTextFile> matches = new ArrayList<>();
        for (int index = 0; index < files.size(); index++) {
            AsmrTextFile file = files.get(index);
            if (!isSubtitleFile(file.title())) {
                continue;
            }
            if (!audioBase.equals(normalizeTextBase(file.title()))) {
                continue;
            }
            int rank = fallbackRank(normalizeFolder(file.folder()), normalizedAudioFolder);
            matches.add(new ScoredTextFile(rank, index, file));
        }
        if (matches.isEmpty()) {
            return null;
        }
        matches.sort(Comparator.comparingInt(ScoredTextFile::rank)
                .thenComparingInt(ScoredTextFile::index));
        return matches.get(0).file();
    }

    private static boolean isSubtitleFile(String title) {
        if (title == null) {
            return false;
        }
        String lower = title.trim().toLowerCase(Locale.ROOT);
        return lower.endsWith(".vtt") || lower.endsWith(".lrc");
    }

    /** 音频基名：去掉最后一个扩展名（{@code 01_abc.mp3} → {@code 01_abc}）。 */
    private static String normalizeAudioBase(String title) {
        String value = title == null ? "" : title.trim();
        int dot = value.lastIndexOf('.');
        if (dot > 0) {
            value = value.substring(0, dot);
        }
        return value.trim().toLowerCase(Locale.ROOT);
    }

    /** text 基名：先去掉字幕扩展名，再去掉末尾音频扩展名（{@code 01_abc.wav.vtt} → {@code 01_abc}）。 */
    private static String normalizeTextBase(String title) {
        String value = title == null ? "" : title.trim();
        String lower = value.toLowerCase(Locale.ROOT);
        for (String suffix : SUBTITLE_SUFFIXES) {
            if (lower.endsWith(suffix)) {
                value = value.substring(0, value.length() - suffix.length());
                lower = value.toLowerCase(Locale.ROOT);
                break;
            }
        }
        for (String suffix : AUDIO_SUFFIXES) {
            if (lower.endsWith(suffix)) {
                value = value.substring(0, value.length() - suffix.length());
                break;
            }
        }
        return value.trim().toLowerCase(Locale.ROOT);
    }

    private static String normalizeFolder(String folder) {
        if (folder == null) {
            return "";
        }
        String value = folder.trim().replace('\\', '/');
        while (value.contains("//")) {
            value = value.replace("//", "/");
        }
        while (value.startsWith("/")) {
            value = value.substring(1);
        }
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    /**
     * 同名回退优先级：同目录 0；text 目录是音频目录的祖先时取深度差（父目录 1、祖父目录 2…）；
     * 其它目录 1000。
     */
    private static int fallbackRank(String textFolder, String audioFolder) {
        if (textFolder.equalsIgnoreCase(audioFolder)) {
            return 0;
        }
        String prefix = textFolder.isEmpty() ? "" : textFolder + "/";
        if (audioFolder.startsWith(prefix)) {
            int depth = segmentCount(audioFolder) - segmentCount(textFolder);
            if (depth > 0) {
                return depth;
            }
        }
        return 1000;
    }

    private static int segmentCount(String folder) {
        if (folder == null || folder.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (String segment : folder.split("/")) {
            if (!segment.isEmpty()) {
                count++;
            }
        }
        return count;
    }

    // ------------------------------------------------------------------
    // 本地离线歌词（下载作品离线播放）
    // ------------------------------------------------------------------

    /**
     * 为 Salt 媒体项 id 注册本地 LRC（下载作品离线播放时使用）。
     *
     * <p>输入可以是标准 LRC，也可以是原始 VTT / SRT 文本：内部统一调用 {@link #toLrc(String)}
     * 规范化后再保存（不会复制第二套转换逻辑）。无法识别为歌词（纯台本、空文本等）时
     * <b>静默忽略</b>，不注册、不抛异常。</p>
     *
     * <p>键支持完整媒体项 id（含 nonce）以及稳定前缀（{@code saltasmr:asmr:<workId>:<fileId>}、
     * {@code saltasmr:local:<workId>:<fileId>}）：注册时同时写入两者，因此同一音频重建队列后
     * 仍能命中。线程安全；注册表有界（约 256 条音频），避免离线作品过多时无限增长。</p>
     *
     * @param mediaItemId Salt 媒体项 id（宿主回调里的 {@code MediaItem.getId()}，或本地播放的 track key）
     * @param lrcText     标准 LRC 或原始 VTT/SRT 字幕文本
     */
    public static void registerLocalLyrics(String mediaItemId, String lrcText) {
        String key = normalizeMediaKey(mediaItemId);
        if (key == null) {
            return;
        }
        String normalized = toLrc(lrcText);
        if (normalized == null || normalized.isBlank()) {
            return;
        }
        putLocalLyrics(key, normalized);
        String stable = stableLocalKey(key);
        if (stable != null && !stable.equals(key)) {
            putLocalLyrics(stable, normalized);
        }
    }

    /**
     * 注销某媒体项的本地歌词（换曲 / 删除下载后调用，避免注册表堆积）。
     *
     * <p>同时移除完整 id 与稳定前缀两个键；参数无效时静默忽略。</p>
     *
     * @param mediaItemId Salt 媒体项 id 或稳定 track key
     */
    public static void unregisterLocalLyrics(String mediaItemId) {
        String key = normalizeMediaKey(mediaItemId);
        if (key == null) {
            return;
        }
        LOCAL_LYRICS.remove(key);
        String stable = stableLocalKey(key);
        if (stable != null) {
            LOCAL_LYRICS.remove(stable);
        }
    }

    /** 清空全部本地离线歌词（插件停用 / 切换账号 / Provider 更换时调用）。线程安全。 */
    public static void clearLocalLyrics() {
        LOCAL_LYRICS.clear();
    }

    /**
     * 查询已注册的本地歌词（供 UI 判断“该音频已有离线歌词”及测试使用）。
     *
     * @param mediaItemId Salt 媒体项 id 或稳定 track key
     * @return 规范化 LRC；未注册时 {@code null}
     */
    public static String localLyrics(String mediaItemId) {
        String key = normalizeMediaKey(mediaItemId);
        if (key == null) {
            return null;
        }
        String value = LOCAL_LYRICS.get(key);
        if (value != null) {
            return value;
        }
        String stable = stableLocalKey(key);
        return stable == null ? null : LOCAL_LYRICS.get(stable);
    }

    private static void putLocalLyrics(String key, String lrc) {
        LOCAL_LYRICS.put(key, lrc);
        // 近似 FIFO 的有界淘汰：并发下只需保证最终 size 有界，不追踪精确访问顺序。
        while (LOCAL_LYRICS.size() > MAX_LOCAL_LYRICS) {
            Iterator<String> iterator = LOCAL_LYRICS.keySet().iterator();
            if (!iterator.hasNext()) {
                break;
            }
            LOCAL_LYRICS.remove(iterator.next());
        }
    }

    private static String normalizeMediaKey(String mediaItemId) {
        if (mediaItemId == null) {
            return null;
        }
        String key = mediaItemId.trim();
        return key.isEmpty() ? null : key;
    }

    /**
     * 从媒体项 id 推导“与 nonce 无关”的稳定前缀键：
     * {@code saltasmr:asmr:<workId>:<fileId>}、{@code saltasmr:local:<workId>:<fileId>}；
     * 其它形态返回 {@code null}（只按完整 id 精确匹配）。
     */
    private static String stableLocalKey(String mediaItemId) {
        String[] prefixes = {MEDIA_ID_PREFIX, "saltasmr:local:"};
        for (String prefix : prefixes) {
            if (mediaItemId.regionMatches(true, 0, prefix, 0, prefix.length())) {
                String[] parts = mediaItemId.split(":", 6);
                if (parts.length >= 4 && isDigits(parts[2].trim()) && isDigits(parts[3].trim())) {
                    return prefix + parts[2].trim() + ":" + parts[3].trim();
                }
            }
        }
        return null;
    }

    /**
     * 把原始 VTT / LRC 字幕文本转换为 Salt 可显示的规范 LRC（{@code [mm:ss.xxx]text}）。
     *
     * <p>复用本类现有转换：{@code WEBVTT} 头或无头 VTT/SRT cue → VTT 转换；标准 LRC →
     * BOM/换行归一化后直传；纯台本 / 无法识别 / 空文本 → {@code null}。不访问网络、无状态。</p>
     *
     * @param subtitleText 原始字幕文本（可带 BOM）
     * @return 规范化 LRC；无法识别时 {@code null}
     */
    public static String toLrc(String subtitleText) {
        if (subtitleText == null || subtitleText.isBlank()) {
            return null;
        }
        String text = stripBom(subtitleText);
        if (text.isBlank()) {
            return null;
        }
        if (looksLikeVtt(text)) {
            return vttToLrc(text);
        }
        if (looksLikeLrc(text)) {
            return normalizeLrc(text);
        }
        // 没有 WEBVTT 头的 VTT/SRT（部分导出工具会省略头）也尝试按 cue 转换。
        String converted = vttToLrc(text);
        if (converted != null) {
            return converted;
        }
        // 最后再按 LRC 校验一次；没有时间轴（台本）时返回 null。
        return normalizeLrc(text);
    }

    // ------------------------------------------------------------------
    // 文本解码 / 格式识别
    // ------------------------------------------------------------------

    /** 按 BOM 自动解码字幕字节：UTF-8 / UTF-16LE / UTF-16BE，缺省 UTF-8。 */
    public static String decodeText(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF
                && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            return new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /**
     * 把字幕文本转成标准 LRC。
     *
     * <p>格式判断：{@code WEBVTT} 头 → 按 VTT 转换；否则含 LRC 时间标签 → 原样直传；
     * {@code .txt} / {@code .pdf}（台本）或无法识别的内容返回 {@code null}。</p>
     *
     * @param fileName 字幕文件名（用于识别扩展名，可为 {@code null}）
     * @param content  字幕文本（可带 BOM）
     * @return 标准 LRC；无时间轴 / 无法解析时 {@code null}
     */
    public static String convertSubtitle(String fileName, String content) {
        if (content == null || content.isBlank()) {
            return null;
        }
        String name = fileName == null ? "" : fileName.trim().toLowerCase(Locale.ROOT);
        String text = stripBom(content);
        if (text.isBlank()) {
            return null;
        }
        // 台本：即使里面有数字也不当歌词（没有可靠时间轴）。
        if (name.endsWith(".txt") || name.endsWith(".pdf") || name.endsWith(".doc")
                || name.endsWith(".docx")) {
            return null;
        }
        if (looksLikeVtt(text)) {
            return vttToLrc(text);
        }
        if (name.endsWith(".vtt")) {
            // 扩展名是 .vtt 但没有 WEBVTT 头：仍按 VTT 尝试，失败则返回 null。
            return vttToLrc(text);
        }
        if (looksLikeLrc(text) || name.endsWith(".lrc")) {
            return normalizeLrc(text);
        }
        return null;
    }

    private static boolean looksLikeVtt(String text) {
        return text.stripLeading().toUpperCase(Locale.ROOT).startsWith("WEBVTT");
    }

    private static boolean looksLikeLrc(String text) {
        int lineCount = 0;
        for (String line : text.split("\\R")) {
            if (LRC_TIMESTAMP_LINE.matcher(line).find()) {
                return true;
            }
            if (++lineCount > 500) {
                break;
            }
        }
        return false;
    }

    private static String stripBom(String text) {
        if (text.isEmpty()) {
            return text;
        }
        return text.charAt(0) == '\uFEFF' ? text.substring(1) : text;
    }

    // ------------------------------------------------------------------
    // VTT → LRC
    // ------------------------------------------------------------------

    /**
     * WEBVTT → LRC。支持：{@code WEBVTT} 头、cue 标识行、{@code -->}（毫秒 / 百分秒）、
     * 时间行后附带的 cue 设置、{@code <c>} / {@code <v Name>} / {@code <i>} 等标签剥离、
     * 多行 cue 合并为一行、HTML 实体解码、NOTE / STYLE 块忽略。
     *
     * @return 标准 LRC；没有可用 cue 时 {@code null}
     */
    public static String vttToLrc(String vtt) {
        if (vtt == null) {
            return null;
        }
        String text = stripBom(vtt).replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = text.split("\n", -1);
        List<Cue> cues = new ArrayList<>();
        int index = 0;
        while (index < lines.length && cues.size() < MAX_CUES) {
            String line = lines[index];
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                index++;
                continue;
            }
            int arrow = trimmed.indexOf("-->");
            if (arrow < 0) {
                // cue 标识行、NOTE / STYLE / REGION 块标题等，跳过。
                index++;
                continue;
            }
            String startToken = trimmed.substring(0, arrow).trim();
            String rest = trimmed.substring(arrow + 3).trim();
            String endToken = firstToken(rest);
            Long startMillis = parseVttTimestamp(startToken);
            // 结束时间只做合法性校验，LRC 不需要。
            boolean endOk = parseVttTimestamp(endToken) != null;
            index++;
            StringBuilder cueText = new StringBuilder();
            while (index < lines.length && !lines[index].trim().isEmpty()) {
                String cleaned = cleanCueLine(lines[index]);
                if (!cleaned.isEmpty()) {
                    if (cueText.length() > 0) {
                        cueText.append(' ');
                    }
                    cueText.append(cleaned);
                }
                index++;
            }
            if (startMillis != null && endOk && cueText.length() > 0) {
                cues.add(new Cue(Math.max(0L, startMillis), cueText.toString()));
            }
        }
        if (cues.isEmpty()) {
            return null;
        }
        cues.sort(Comparator.comparingLong(Cue::startMillis));
        StringBuilder lrc = new StringBuilder(cues.size() * 32);
        long lastStart = Long.MIN_VALUE;
        String lastText = null;
        for (Cue cue : cues) {
            if (cue.startMillis() == lastStart && cue.text().equals(lastText)) {
                continue; // 完全重复的 cue（部分工具会导出两遍）只保留一条。
            }
            lrc.append(formatTimestamp(cue.startMillis())).append(cue.text()).append('\n');
            lastStart = cue.startMillis();
            lastText = cue.text();
        }
        return lrc.length() == 0 ? null : lrc.toString();
    }

    private static String firstToken(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        int space = 0;
        while (space < text.length() && !Character.isWhitespace(text.charAt(space))) {
            space++;
        }
        return text.substring(0, space);
    }

    /** 解析 VTT/SRT 时间戳：{@code HH:MM:SS.mmm}、{@code MM:SS.mmm}、逗号小数、1~6 位小数。 */
    private static Long parseVttTimestamp(String token) {
        if (token == null) {
            return null;
        }
        String value = firstToken(token.trim());
        if (value.isEmpty()) {
            return null;
        }
        value = value.replace(',', '.');
        String[] parts = value.split(":");
        if (parts.length < 2 || parts.length > 3) {
            return null;
        }
        try {
            long hours = 0L;
            if (parts.length == 3) {
                hours = Long.parseLong(parts[0].trim());
            }
            long minutes = Long.parseLong(parts[parts.length - 2].trim());
            String secondPart = parts[parts.length - 1].trim();
            int dot = secondPart.indexOf('.');
            long seconds;
            int millis = 0;
            if (dot >= 0) {
                seconds = Long.parseLong(secondPart.substring(0, dot));
                String fraction = secondPart.substring(dot + 1);
                millis = fractionToMillis(fraction);
                if (millis < 0) {
                    return null;
                }
            } else {
                seconds = Long.parseLong(secondPart);
            }
            if (hours < 0 || minutes < 0 || minutes > 59 || seconds < 0 || seconds > 59) {
                return null;
            }
            return ((hours * 60L + minutes) * 60L + seconds) * 1000L + millis;
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    /** 小数秒 → 毫秒；1 位 = 100ms，2 位 = 10ms，3 位以上取前 3 位（截断）。非法返回 -1。 */
    private static int fractionToMillis(String fraction) {
        if (fraction == null || fraction.isEmpty()) {
            return -1;
        }
        StringBuilder digits = new StringBuilder(3);
        for (int i = 0; i < fraction.length() && digits.length() < 3; i++) {
            char c = fraction.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            digits.append(c);
        }
        while (digits.length() < 3) {
            digits.append('0');
        }
        return Integer.parseInt(digits.toString());
    }

    /** 去掉 VTT 行内标签 / 实体并 trim；空文本返回空串。 */
    private static String cleanCueLine(String line) {
        if (line == null) {
            return "";
        }
        String value = line.replace('\u00A0', ' ');
        value = VTT_TAG.matcher(value).replaceAll("");
        value = decodeEntities(value);
        return value.trim();
    }

    private static String decodeEntities(String text) {
        if (text.indexOf('&') < 0) {
            return text;
        }
        String value = text
                .replace("&nbsp;", " ")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&amp;", "&");
        Matcher matcher = NUMERIC_ENTITY.matcher(value);
        StringBuilder builder = new StringBuilder(value.length());
        while (matcher.find()) {
            String replacement;
            try {
                int codePoint = Integer.parseInt(matcher.group(2), matcher.group(1).isEmpty() ? 10 : 16);
                replacement = new String(Character.toChars(codePoint));
            } catch (RuntimeException invalid) {
                replacement = matcher.group();
            }
            matcher.appendReplacement(builder, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(builder);
        return builder.toString();
    }

    private static String formatTimestamp(long millis) {
        long safe = Math.max(0L, millis);
        long totalSeconds = safe / 1000L;
        int milliseconds = (int) (safe % 1000L);
        long minutes = totalSeconds / 60L;
        int seconds = (int) (totalSeconds % 60L);
        return String.format(Locale.ROOT, "[%02d:%02d.%03d]", minutes, seconds, milliseconds);
    }

    // ------------------------------------------------------------------
    // LRC 直传
    // ------------------------------------------------------------------

    /**
     * 标准 LRC 直传：去掉 BOM、统一换行、去掉首尾空白，但保留所有行（含翻译行）。
     *
     * @return 合法 LRC；没有任何可识别时间标签时 {@code null}
     */
    public static String normalizeLrc(String lrc) {
        if (lrc == null || lrc.isBlank()) {
            return null;
        }
        String text = stripBom(lrc).replace("\r\n", "\n").replace('\r', '\n');
        if (!looksLikeLrc(text)) {
            return null;
        }
        String normalized = text.strip();
        return normalized.isEmpty() ? null : normalized + "\n";
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private static String stripExtension(String fileName) {
        if (fileName == null) {
            return "";
        }
        String value = fileName.trim();
        int dot = value.lastIndexOf('.');
        return dot > 0 ? value.substring(0, dot) : value;
    }

    /** 诊断日志用：把任意文本压成单行并截断（避免大段 dump / 换行破坏日志）。 */
    private static String safeText(String text, int max) {
        if (text == null) {
            return "<null>";
        }
        String value = text.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim();
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }

    /**
     * 诊断日志用 URL 摘要：只保留 {@code scheme://host} + 路径最后一段，<b>去掉 query/fragment</b>
     * （token 通常在 query 或 Authorization 里，不打印）。
     */
    private static String safeUrlText(String url) {
        if (url == null) {
            return "<null-url>";
        }
        String value = url.trim();
        if (value.isEmpty()) {
            return "<empty-url>";
        }
        int query = value.indexOf('?');
        if (query >= 0) {
            value = value.substring(0, query);
        }
        int fragment = value.indexOf('#');
        if (fragment >= 0) {
            value = value.substring(0, fragment);
        }
        int schemeEnd = value.indexOf("://");
        String scheme = schemeEnd > 0 ? value.substring(0, schemeEnd) : "?";
        String rest = schemeEnd > 0 ? value.substring(schemeEnd + 3) : value;
        int slash = rest.indexOf('/');
        String host = slash >= 0 ? rest.substring(0, slash) : rest;
        String path = slash >= 0 ? rest.substring(slash) : "";
        String tail = path;
        int lastSlash = path.lastIndexOf('/');
        if (lastSlash >= 0 && lastSlash < path.length() - 1) {
            tail = path.substring(lastSlash + 1);
        }
        return scheme + "://" + safeText(host, 80) + "/..." + safeText(tail, 60);
    }

    /** 诊断日志用异常摘要：只写类名 + 脱敏/截断后的 message，不 dump 堆栈。 */
    private static String describe(Throwable failure) {
        if (failure == null) {
            return "<no-exception>";
        }
        String message = failure.getMessage();
        return failure.getClass().getSimpleName()
                + (message == null ? "" : ": " + sanitizeLogText(message));
    }

    /** 日志文本二次脱敏：截断 + 去掉 query 里可能出现的 token / Authorization 片段。 */
    private static String sanitizeLogText(String message) {
        String text = safeText(message, 160);
        int token = text.indexOf("token=");
        if (token >= 0) {
            text = text.substring(0, token) + "token=***";
        }
        int bearer = text.indexOf("Bearer ");
        if (bearer >= 0) {
            text = text.substring(0, bearer) + "Bearer ***";
        }
        return text;
    }
}
