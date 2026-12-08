package io.github.saltasmr.plugin;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.saltasmr.asmr.AsmrApi;
import io.github.saltasmr.asmr.AsmrAudioFile;
import io.github.saltasmr.asmr.AsmrTextFile;
import io.github.saltasmr.asmr.AsmrAuth;
import io.github.saltasmr.asmr.AsmrPage;
import io.github.saltasmr.asmr.AsmrUser;
import io.github.saltasmr.asmr.AsmrWork;
import io.github.saltasmr.asmr.AsmrWorkDetail;
import io.github.saltasmr.media.AsmrMedia;
import io.github.saltasmr.nativeui.NativeUiLog;
import io.github.saltasmr.playback.AsmrPlayback;

/**
 * 插件运行时服务：把网络（{@link AsmrApi}）、界面（{@code ui.AsmrWindow}）与宿主播放端口
 * （{@link AsmrPlayback}）编排在一起。
 *
 * <p>线程模型：所有网络请求都在本类持有的 daemon 线程池执行；同步方法供后台线程/测试调用，
 * {@code *Async} 方法返回 {@link CompletableFuture} 供 Swing 界面在 EDT 外等待。任何方法都不会
 * 在调用线程阻塞网络（封面/列表/详情/播放提交全部如此）。</p>
 *
 * <p>播放端口按需懒加载：首次播放或诊断时才通过 {@link PlaybackLauncher} 连接宿主；失败原因
 * 会被记录并在下次调用时重试，不会永久失败。</p>
 *
 * <p>日志与界面文案不包含 token 或媒体直链，异常统一由 {@link AsmrErrors} 脱敏。</p>
 */
public final class AsmrService implements AutoCloseable {

    /** 网络后端抽象：生产环境是 {@link AsmrApi}，单测或独立预览可注入假实现。 */
    public interface Api extends AutoCloseable {
        AsmrPage<AsmrWork> works(int page, int pageSize, String order, String sort) throws IOException;

        AsmrPage<AsmrWork> search(String keyword, int page, int pageSize) throws IOException;

        AsmrPage<AsmrWork> popular(int page, int pageSize) throws IOException;

        AsmrWorkDetail detail(long workId) throws IOException;

        byte[] fetchBytes(String url) throws IOException;

        void setToken(String token);

        /**
         * 账号密码登录（原生页面使用）。默认实现表示该后端不支持登录；生产后端转发
         * {@link AsmrApi#login(String, String)}。返回的 {@link AsmrAuth#token()} 仅供持久化。
         */
        default AsmrAuth login(String name, String password) throws IOException {
            throw new IOException("当前网络后端不支持账号登录。");
        }

        /** 清除当前网络客户端里的 token（不访问网络、不写配置）。 */
        default void logoutToken() {
            // 默认无状态可清。
        }

        /** 用当前 token 校验登录态；不支持登录的后端返回失败。 */
        default AsmrUser fetchMe() throws IOException {
            throw new IOException("当前网络后端不支持账号登录。");
        }

        /**
         * 针对具体媒体地址返回请求头（v4 登录态播放）；默认返回 {@code null} 表示后端未提供，
         * 调用方回退到通用媒体头。
         */
        default Map<String, String> mediaHeadersFor(String mediaUrl) {
            return null;
        }

        @Override
        void close();
    }

    /**
     * 歌单摘要（来自 {@code AsmrApi.playlists()}，反射映射，避免跨包依赖具体 record）。
     *
     * <p>歌单 ID 是 UUID 字符串（真实 API 的 playlist id 不是数字）。</p>
     */
    public record PlaylistSummary(String id, String name, long workCount, String coverUrl) {
        public PlaylistSummary {
            id = id == null ? "" : id;
            name = name == null ? "" : name;
            coverUrl = coverUrl == null ? "" : coverUrl;
        }

        public boolean valid() {
            return !id.isBlank();
        }
    }

    /** 登录 token 持久化入口（由插件主类用宿主 ConfigHelper 实现）；失败抛异常由调用方降级。 */
    @FunctionalInterface
    public interface TokenWriter {
        /** 写入 {@code access.token}；空串表示清除。 */
        void writeToken(String token) throws Exception;
    }

    /** 宿主播放端口懒加载入口，由插件主类提供（内部调用 HostPlayback.open）。 */
    @FunctionalInterface
    public interface PlaybackLauncher {
        AsmrPlayback launch() throws Exception;
    }

    /** 配置读取抽象，便于独立预览与单测。 */
    public interface Settings {
        String accessToken();

        boolean systemProxy();

        int pageSize();

        String defaultOrder();

        /**
         * 可选的手动代理覆盖，格式 {@code host:port}；空串或 null 表示自动。
         * 旧实现可不覆盖此默认方法。
         */
        default String proxyOverride() {
            return null;
        }

        /** v5：作品详情目录树是否默认收起（默认 true）。 */
        default boolean detailFoldersCollapsed() {
            return true;
        }

        /** v5：目录树是否显示全部文件类型（图片/PDF 等，默认 true）。 */
        default boolean showAllFiles() {
            return true;
        }

        /** v5：ASMR.ONE 域名策略（auto / asmr.one / asmr-100.com / asmr-200.com / asmr-300.com）。 */
        default String domain() {
            return "auto";
        }

        /** v6：下载目录（空=首次下载时用目录选择框；记住到配置）。 */
        default String downloadDir() {
            return "";
        }

        /** v16：同时下载任务数（1..5，默认 3；配置变化后热应用）。 */
        default int downloadConcurrency() {
            return 3;
        }

        /** v6：网格列数；0 = 按窗口宽度自动（2-6 = 固定列数）。 */
        default int gridColumns() {
            return 0;
        }

        /** v6：在线音频/图片的本地磁盘缓存上限（MB，0=关闭，默认 1024，最大 102400）。 */
        default int cacheMaxMb() {
            return 1024;
        }

        /** v21：历史浏览保存条数（0=不记录；白名单 0/10/20/50/100/200，默认 20）。 */
        default int historyLimit() {
            return AsmrConfig.DEFAULT_HISTORY_LIMIT;
        }
    }

    /** 连接超时（毫秒）。 */
    public static final int DEFAULT_TIMEOUT_MS = 15_000;
    /** 封面内存缓存条目数上限（字节预算为主，见 coverCacheLimitBytes）。 */
    private static final int COVER_CACHE_SIZE = 256;

    /** v17：作品详情短期缓存条目数上限（LRU，歌词 Provider / 播放路径复用）。 */
    private static final int DETAIL_CACHE_SIZE = 8;
    /** v17：作品详情短期缓存默认 TTL（10 分钟）；实例字段可被测试调整。 */
    private static final long DETAIL_CACHE_TTL_NANOS = 10L * 60L * 1_000_000_000L;

    private final Settings settings;
    private final Api injectedApi;
    private final PlaybackLauncher launcher;
    private final boolean preview;
    private final ExecutorService network;
    private final AtomicBoolean closed = new AtomicBoolean();

    private final Object apiLock = new Object();
    private Api api;

    /** 登录 token 持久化入口；由插件主类用宿主 ConfigHelper 注入。 */
    private volatile TokenWriter tokenWriter;
    /** 当前页内登录的账号名（重启后未知，退回“已登录”判断）。 */
    private volatile String accountName = "";

    private final Object playbackLock = new Object();
    private AsmrPlayback playback;
    private volatile String lastPlaybackFailure = "";
    private volatile String lastPlaybackSuccess = "";
    /** v5：最近一次成功提交到 Salt 队列的 ASMR.ONE 作品 ID（0 = 还没播过）。 */
    private volatile long lastPlayedWorkId;
    /** v20：最近一次成功播放是否来自本地（已下载）音频（供「返回当前播放」兜底/日志）。 */
    private volatile boolean lastPlayedLocal;
    /** v12：多下载任务管理器（懒创建；插件停止时取消并清理临时文件）。 */
    private volatile AsmrDownloads.Manager downloadManager;
    /** v21：历史浏览存储（懒创建；文件位置由配置目录决定，不可用时回退临时目录）。 */
    private volatile AsmrHistoryStore history;

    private final Object coverLock = new Object();
    private final Map<String, byte[]> coverCache = new LinkedHashMap<>(64, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
            return size() > COVER_CACHE_SIZE;
        }
    };
    private final Map<String, CompletableFuture<byte[]>> coversInFlight = new ConcurrentHashMap<>();

    /** v17：作品详情短期缓存锁（LRU + 10 分钟 TTL，供歌词回调/播放路径复用，避免重复网络）。 */
    private final Object detailCacheLock = new Object();
    /** v17：workId → 已成功拉取过的详情（有界 LRU，最多 {@link #DETAIL_CACHE_SIZE} 个作品）。 */
    private final Map<Long, CachedDetail> detailCache = new LinkedHashMap<>(16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, CachedDetail> eldest) {
            return size() > DETAIL_CACHE_SIZE;
        }
    };
    /** v17：详情缓存 TTL（纳秒；默认 10 分钟，测试可通过反射调小）。 */
    private volatile long detailCacheTtlNanos = DETAIL_CACHE_TTL_NANOS;

    /** v17：详情缓存条目。 */
    private record CachedDetail(AsmrWorkDetail detail, long loadedAtNanos) {
    }

    /** 生产路径：配置 + 宿主播放端口。 */
    public AsmrService(Settings settings, PlaybackLauncher launcher) {
        this(settings, null, launcher, false);
    }

    /** 测试/预览路径：允许注入网络后端；{@code api} 为 null 时按配置懒创建 {@link AsmrApi}。 */
    public AsmrService(Settings settings, Api api, PlaybackLauncher launcher) {
        this(settings, api, launcher, false);
    }

    private AsmrService(Settings settings, Api api, PlaybackLauncher launcher, boolean preview) {
        if (settings == null) {
            throw new IllegalArgumentException("settings 不能为空");
        }
        this.settings = settings;
        this.injectedApi = api;
        this.launcher = launcher;
        this.preview = preview;
        this.network = Executors.newCachedThreadPool(new ThreadFactory() {
            private final AtomicInteger counter = new AtomicInteger();

            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "asmr-one-net-" + counter.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            }
        });
    }

    /**
     * 独立预览服务：内置示例数据、不访问网络、不连接 Salt 宿主。
     * 用于 {@code AsmrWindow.main} 冷启动检查与界面开发。
     */
    public static AsmrService preview() {
        return new AsmrService(AsmrConfig.defaults(), new PreviewApi(), null, true);
    }

    /** 是否为独立预览实例（界面会显示“预览模式”提示）。 */
    public boolean isPreview() {
        return preview;
    }

    /** 每页数量（已夹取到合法范围）。 */
    public int pageSize() {
        int size = settings.pageSize();
        return Math.max(AsmrConfig.MIN_PAGE_SIZE, Math.min(AsmrConfig.MAX_PAGE_SIZE, size));
    }

    /** 默认来源排序：{@code create_date} 或 {@code popular}。 */
    public String defaultOrder() {
        return AsmrConfig.SOURCE_POPULAR.equals(settings.defaultOrder())
                ? AsmrConfig.SOURCE_POPULAR
                : AsmrConfig.SOURCE_LATEST;
    }

    /** v5：作品详情目录树是否默认收起。 */
    public boolean detailFoldersCollapsed() {
        return settings.detailFoldersCollapsed();
    }

    /** v5：目录树是否显示全部文件类型（图片/PDF 等）。 */
    public boolean showAllFiles() {
        return settings.showAllFiles();
    }

    /** v6：网格列数；0=自动。 */
    public int gridColumns() {
        return settings.gridColumns();
    }

    /** v6：本地媒体磁盘缓存上限（MB，0=关闭）。 */
    public int cacheMaxMb() {
        return settings.cacheMaxMb();
    }

    /** v6：本地媒体缓存上限（字节），clamp 到播放端口支持的 8GiB。 */
    public long cacheLimitBytes() {
        int mb = Math.max(0, Math.min(AsmrConfig.MAX_PORT_CACHE_MB, settings.cacheMaxMb()));
        return mb * 1024L * 1024L;
    }

    /** v6：本地媒体缓存根目录（插件配置目录/cache）；不可用时返回空串（调用方回退临时目录）。 */
    public String cacheDirectory() {
        if (settings instanceof AsmrConfig config) {
            java.nio.file.Path dir = config.cacheDir();
            return dir == null ? "" : dir.toAbsolutePath().toString();
        }
        return "";
    }

    /** v6：下载目录（空=未设置）。 */
    public String downloadDir() {
        return settings.downloadDir();
    }

    /** v6：保存下载目录到插件配置（生产实现是 {@link AsmrConfig}）。 */
    public boolean saveDownloadDir(String dir) {
        if (settings instanceof AsmrConfig config) {
            return config.saveValue("download.dir", dir == null ? "" : dir.trim());
        }
        return false;
    }

    /**
     * 注入登录 token 持久化入口（写宿主配置 {@code access.token}）。
     *
     * <p>传 {@code null} 表示不持久化（单测/预览）。登录成功后会调用一次写入；失败只影响
     * 下次启动的登录态，不影响本次会话已应用到 {@link AsmrApi} 的 token。</p>
     */
    public void tokenWriter(TokenWriter writer) {
        this.tokenWriter = writer;
    }

    /** 宿主播放端口最近一次失败原因；从未失败时为空串。界面可用于状态提示。 */
    public String playbackStatus() {
        String failure = lastPlaybackFailure;
        if (failure != null && !failure.isBlank()) {
            return failure;
        }
        return lastPlaybackSuccess;
    }

    // ------------------------------------------------------------------
    // 网络查询（同步实现，全部由后台线程调用）
    // ------------------------------------------------------------------

    public AsmrPage<AsmrWork> listWorks(int page) throws IOException {
        requirePage(page);
        boolean popularSource = AsmrConfig.SOURCE_POPULAR.equals(defaultOrder());
        try {
            if (popularSource) {
                return api().popular(page, pageSize());
            }
            return api().works(page, pageSize(), AsmrConfig.SOURCE_LATEST, "desc");
        } catch (IOException failure) {
            throw AsmrErrors.asIOException("加载作品列表", failure);
        } catch (Throwable failure) {
            throw AsmrErrors.asIOException("加载作品列表", failure);
        }
    }

    public AsmrPage<AsmrWork> search(String keyword, int page) throws IOException {
        requirePage(page);
        if (keyword == null || keyword.isBlank()) {
            throw new IOException("请输入要搜索的关键词。");
        }
        try {
            return api().search(keyword.trim(), page, pageSize());
        } catch (IOException failure) {
            throw AsmrErrors.asIOException("搜索作品", failure);
        } catch (Throwable failure) {
            throw AsmrErrors.asIOException("搜索作品", failure);
        }
    }

    public AsmrPage<AsmrWork> popular(int page) throws IOException {
        requirePage(page);
        try {
            return api().popular(page, pageSize());
        } catch (IOException failure) {
            throw AsmrErrors.asIOException("加载热门作品", failure);
        } catch (Throwable failure) {
            throw AsmrErrors.asIOException("加载热门作品", failure);
        }
    }

    public AsmrWorkDetail detail(long workId) throws IOException {
        if (workId <= 0) {
            throw new IOException("作品 ID 无效。");
        }
        try {
            AsmrWorkDetail fresh = api().detail(workId);
            // v17：成功拉取后写入短期缓存，歌词回调优先复用，弱网/瞬断时也能出歌词。
            if (fresh != null) {
                cacheDetail(fresh);
            }
            return fresh;
        } catch (IOException failure) {
            throw AsmrErrors.asIOException("加载作品详情", failure);
        } catch (Throwable failure) {
            throw AsmrErrors.asIOException("加载作品详情", failure);
        }
    }

    /**
     * v17：读取作品详情短期缓存（<b>不触发网络</b>）。
     *
     * <p>缓存由 {@link #detail(long)} 成功返回、以及播放路径 {@link #cacheDetail(AsmrWorkDetail)}
     * 预热写入；LRU 8 个作品 / 10 分钟过期。过期或未命中返回 {@code null}，调用方可回退到
     * {@link #detail(long)}。线程安全。</p>
     *
     * @param workId 作品 ID
     * @return 缓存的详情；未命中 / 过期 / 非法 ID 返回 {@code null}
     */
    public AsmrWorkDetail cachedDetail(long workId) {
        if (workId <= 0) {
            return null;
        }
        long now = System.nanoTime();
        synchronized (detailCacheLock) {
            CachedDetail cached = detailCache.get(workId);
            if (cached == null) {
                return null;
            }
            if (now - cached.loadedAtNanos() >= detailCacheTtlNanos) {
                detailCache.remove(workId);
                return null;
            }
            return cached.detail();
        }
    }

    /**
     * v17：把已经拿到的详情放入短期缓存（播放路径 / 详情页已有数据时预热，避免歌词回调重复请求）。
     *
     * <p>v19 防降级：同一作品已有缓存时，如果现有缓存音频数<b>更多</b>（例如完整详情 112 首），
     * 则保留 existing 并只刷新 TTL，避免 UI 播放单曲时构造的「1 首音频」partial 详情把完整详情
     * 覆盖掉（会导致歌词回调 `audio unmatched` → 无歌词）。反向（incoming 更多）正常替换。
     * null / 缺作品 ID 的详情会被忽略；线程安全。</p>
     *
     * @param detail 已成功获取的作品详情（可能只是单曲 partial 详情）
     */
    public void cacheDetail(AsmrWorkDetail detail) {
        if (detail == null || detail.work() == null || detail.work().id() <= 0) {
            return;
        }
        long workId = detail.work().id();
        int incomingAudio = detail.audioFiles().size();
        long now = System.nanoTime();
        synchronized (detailCacheLock) {
            CachedDetail existing = detailCache.get(workId);
            if (existing != null) {
                int existingAudio = existing.detail().audioFiles().size();
                if (existingAudio > incomingAudio) {
                    // 防降级：保留更完整的旧详情（同时刷新 TTL），避免 partial 详情污染歌词匹配。
                    detailCache.put(workId, new CachedDetail(existing.detail(), now));
                    NativeUiLog.log("detail cache keep-larger work=" + workId
                            + " existing=" + existingAudio + " incoming=" + incomingAudio);
                    return;
                }
            }
            detailCache.put(workId, new CachedDetail(detail, now));
        }
    }

    /** 同步取封面字节（测试/内部使用，失败抛可读 IOException）。 */
    public byte[] fetchCover(String url) throws IOException {
        if (url == null || url.isBlank()) {
            throw new IOException("封面地址为空。");
        }
        try {
            return api().fetchBytes(url);
        } catch (IOException failure) {
            throw AsmrErrors.asIOException("加载封面", failure);
        } catch (Throwable failure) {
            throw AsmrErrors.asIOException("加载封面", failure);
        }
    }

    /**
     * 下载任意 HTTP 资源字节（字幕/台本等歌词模块使用）；失败抛可读 IOException。
     * 与 {@link #fetchCover(String)} 一样不缓存、不打印地址。
     */
    public byte[] fetchBytes(String url) throws IOException {
        if (url == null || url.isBlank()) {
            throw new IOException("资源地址为空。");
        }
        try {
            return api().fetchBytes(url);
        } catch (IOException failure) {
            throw AsmrErrors.asIOException("下载资源", failure);
        } catch (Throwable failure) {
            throw AsmrErrors.asIOException("下载资源", failure);
        }
    }

    // ------------------------------------------------------------------
    // 异步查询（供 Swing 界面使用，不阻塞 EDT）
    // ------------------------------------------------------------------

    public CompletableFuture<AsmrPage<AsmrWork>> listWorksAsync(int page) {
        return supply("加载作品列表", () -> listWorks(page));
    }

    public CompletableFuture<AsmrPage<AsmrWork>> searchAsync(String keyword, int page) {
        return supply("搜索作品", () -> search(keyword, page));
    }

    public CompletableFuture<AsmrPage<AsmrWork>> popularAsync(int page) {
        return supply("加载热门作品", () -> popular(page));
    }

    public CompletableFuture<AsmrWorkDetail> detailAsync(long workId) {
        return supply("加载作品详情", () -> detail(workId));
    }

    /**
     * 封面异步加载，带内存 LRU 缓存与并发去重；结果字节不做界面处理。
     */
    public CompletableFuture<byte[]> coverAsync(String url) {
        if (url == null || url.isBlank()) {
            return CompletableFuture.failedFuture(new IOException("封面地址为空。"));
        }
        byte[] cached;
        synchronized (coverLock) {
            cached = coverCache.get(url);
        }
        if (cached != null) {
            return CompletableFuture.completedFuture(cached.clone());
        }
        CompletableFuture<byte[]> existing = coversInFlight.get(url);
        if (existing != null) {
            return existing;
        }
        CompletableFuture<byte[]> future = supply("加载封面", () -> {
            // v6：优先播放端口的磁盘图片缓存（task-16 cacheImage），命中直接返回。
            byte[] cachedOnDisk = cacheImage(url);
            if (cachedOnDisk != null && cachedOnDisk.length > 0) {
                synchronized (coverLock) {
                    coverCache.put(url, cachedOnDisk.clone());
                    trimCoverCacheLocked();
                }
                return cachedOnDisk;
            }
            byte[] bytes = api().fetchBytes(url);
            if (bytes == null || bytes.length == 0) {
                throw new IOException("封面内容为空。");
            }
            putCacheImage(url, bytes);
            synchronized (coverLock) {
                coverCache.put(url, bytes.clone());
                trimCoverCacheLocked();
            }
            return bytes;
        });
        CompletableFuture<byte[]> raced = coversInFlight.putIfAbsent(url, future);
        if (raced != null) {
            return raced;
        }
        future.whenComplete((ignored, failure) -> coversInFlight.remove(url, future));
        return future;
    }

    // ------------------------------------------------------------------
    // v6：封面字节缓存（cache.maxMb 的 20%，LRU 按字节淘汰）
    // ------------------------------------------------------------------

    /** 内存封面缓存预算（字节）：内部固定 32MB（v6 只暴露磁盘缓存配置）。 */
    private long coverCacheLimitBytes() {
        return 32L * 1024L * 1024L;
    }

    private void trimCoverCacheLocked() {
        long limit = coverCacheLimitBytes();
        long used = 0L;
        for (byte[] value : coverCache.values()) {
            used += value.length;
        }
        java.util.Iterator<Map.Entry<String, byte[]>> iterator = coverCache.entrySet().iterator();
        while (used > limit && iterator.hasNext()) {
            used -= iterator.next().getValue().length;
            iterator.remove();
        }
    }

    /** v6：按当前 cache.maxMb 裁剪封面缓存（配置变更/诊断时调用）。 */
    public void trimCaches() {
        synchronized (coverLock) {
            trimCoverCacheLocked();
        }
    }

    /** v6：清空封面缓存（“清空缓存”按钮）。 */
    public void clearCaches() {
        synchronized (coverLock) {
            coverCache.clear();
        }
    }

    /** v6：封面缓存占用描述（诊断日志）。 */
    public String cacheStats() {
        synchronized (coverLock) {
            long used = 0L;
            for (byte[] value : coverCache.values()) {
                used += value.length;
            }
            return "cover-bytes{items=" + coverCache.size() + ", used=" + used
                    + ", max=" + coverCacheLimitBytes() + "}";
        }
    }

    // ------------------------------------------------------------------
    // v6：本地媒体磁盘缓存
    // （task-16：AsmrPlayback.cacheBytes/cacheLimitBytes/setCacheLimit/clearCache，
    //  以及封面/预览图磁盘缓存 cacheImage/putCacheImage）
    // ------------------------------------------------------------------

    /** 已有播放端口（不创建）；没有返回 null。 */
    private AsmrPlayback existingPlayback() {
        synchronized (playbackLock) {
            return playback;
        }
    }

    /** v6：磁盘缓存占用描述（未启动播放端口时显示“未启动”）。 */
    public String cacheState() {
        return cacheState(false);
    }

    /**
     * v6：磁盘缓存占用描述（used/limit）。
     *
     * @param ensure true 时允许懒创建播放端口（诊断/清理按钮用）；false 只读现有端口
     */
    public String cacheState(boolean ensure) {
        AsmrPlayback port = existingPlayback();
        if (port == null && ensure) {
            try {
                port = playback();
            } catch (Throwable failure) {
                return "缓存不可用（" + AsmrErrors.describe(failure) + "）";
            }
        }
        if (port == null) {
            return "缓存未启动";
        }
        long used = port.cacheBytes();
        long limit = port.cacheLimitBytes();
        return "缓存 " + humanBytes(used) + " / " + (limit < 0L ? "无上限" : humanBytes(limit));
    }

    /** v6：运行期调整缓存限额（0=关闭写入；-1=无上限；正数=字节上限；不重建端口）。 */
    public void setCacheLimit(long bytes) {
        long safe = bytes < -1L ? -1L : Math.min(8L * 1024L * 1024L * 1024L, bytes);
        AsmrPlayback port = existingPlayback();
        if (port == null) {
            return;
        }
        try {
            port.setCacheLimit(safe);
        } catch (RuntimeException ignored) {
            // 端口未带缓存目录等：下次启动端口时按配置生效。
        }
    }

    /** v6：清理磁盘缓存，返回清理前的占用字节数（用于“释放 X MB”提示）。 */
    public long clearCache() throws IOException {
        AsmrPlayback port;
        try {
            port = playback();
        } catch (IOException failure) {
            throw failure;
        } catch (Throwable failure) {
            throw AsmrErrors.asIOException("清理缓存", failure);
        }
        long before = port.cacheBytes();
        try {
            port.clearCache();
        } catch (RuntimeException failure) {
            throw AsmrErrors.asIOException("清理缓存", failure);
        }
        return Math.max(0L, before);
    }

    /** v6：读磁盘图片缓存（播放端口已启动时才可用）；未命中返回 null。 */
    public byte[] cacheImage(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        AsmrPlayback port = existingPlayback();
        if (port == null) {
            return null;
        }
        try {
            byte[] bytes = port.cacheImage(key);
            return bytes == null || bytes.length == 0 ? null : bytes;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /** v6：写磁盘图片缓存（网络取回后调用；端口未启动时尝试懒创建，失败静默）。 */
    public void putCacheImage(String key, byte[] bytes) {
        if (key == null || key.isBlank() || bytes == null || bytes.length == 0) {
            return;
        }
        AsmrPlayback port = existingPlayback();
        if (port == null) {
            try {
                port = playback();
            } catch (Throwable failure) {
                return;
            }
        }
        try {
            port.putCacheImage(key, bytes);
        } catch (RuntimeException ignored) {
            // 只保留内存缓存。
        }
    }

    /** 诊断用：磁盘缓存 + 内存封面缓存一行描述。 */
    public String cacheStateSummary() {
        return cacheState(false) + ", mem{" + cacheStats() + "}";
    }

    private static String humanBytes(long bytes) {
        if (bytes <= 0L) {
            return "0";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024.0) {
            return String.format(java.util.Locale.ROOT, "%.0fKB", kb);
        }
        double mb = kb / 1024.0;
        if (mb < 1024.0) {
            return String.format(java.util.Locale.ROOT, "%.1fMB", mb);
        }
        return String.format(java.util.Locale.ROOT, "%.2fGB", mb / 1024.0);
    }

    // ------------------------------------------------------------------
    // 播放
    // ------------------------------------------------------------------

    /**
     * 把作品的全部音频文件转成 {@link AsmrMedia} 并替换 Salt 原生队列。
     *
     * @param detail     已加载的作品详情
     * @param startIndex 从第几首开始播放（0 起，越界自动夹取）
     * @return 可展示的中文结果说明
     */
    public String playWork(AsmrWorkDetail detail, int startIndex) throws IOException {
        if (detail == null) {
            throw new IOException("请先选择要播放的作品。");
        }
        AsmrWork work = detail.work();
        if (work == null) {
            throw new IOException("作品信息不完整，无法播放。");
        }
        List<AsmrAudioFile> files = detail.audioFiles();
        if (files == null || files.isEmpty()) {
            throw new IOException("该作品没有可播放的音频文件。");
        }

        // v17：播放路径已拿到详情，预热歌词 Provider 使用的短期详情缓存。
        cacheDetail(detail);

        boolean coverLoaded = true;
        byte[] cover = null;
        if (work.coverUrl() != null && !work.coverUrl().isBlank()) {
            try {
                cover = api().fetchBytes(work.coverUrl());
            } catch (Throwable failure) {
                coverLoaded = false;
                cover = null;
            }
        }

        List<AsmrMedia> tracks = new ArrayList<>(files.size());
        for (AsmrAudioFile file : files) {
            if (file == null || file.url() == null || file.url().isBlank()) {
                continue;
            }
            String title = file.title() == null || file.title().isBlank()
                    ? "未命名音轨"
                    : file.title();
            // v4：优先使用按媒体地址计算的请求头（登录态下 api.asmr.one 需要 Authorization），
            // 接口未就绪时回退通用媒体头（UA/Referer/全局 token）。
            Map<String, String> headers = mediaHeadersForUrl(file.url());
            tracks.add(new AsmrMedia(
                    file.key(work.id()),
                    title,
                    work.circleName(),
                    work.title(),
                    work.circleName(),
                    -1L,
                    file.url(),
                    headers,
                    cover,
                    file.size()));
        }
        if (tracks.isEmpty()) {
            throw new IOException("该作品没有可用的音频地址，可能需要在插件配置中填写登录 Token。");
        }

        // 0.2.7 诊断版：记录提交给宿主的队列身份，便于和 extension 回调里的 MediaItem id 对照。
        NativeUiLog.log("play: work=" + work.id() + " tracks=" + tracks.size()
                + " firstId=" + tracks.get(0).key()
                + " cover=" + (cover == null ? "no" : "yes"));

        int index = Math.max(0, Math.min(startIndex, tracks.size() - 1));
        AsmrPlayback port = playback();
        try {
            port.replaceQueue(tracks, index);
        } catch (Throwable failure) {
            throw new IOException("提交到 Salt 播放队列失败：" + AsmrErrors.describe(failure)
                    + "。媒体直链可能已过期或被拒绝，可重新打开详情或重试播放以刷新地址。",
                    AsmrErrors.unwrap(failure));
        }
        lastPlayedWorkId = work.id();
        lastPlayedLocal = false;

        StringBuilder message = new StringBuilder();
        message.append("已提交到 Salt 队列：").append(tracks.size()).append(" 首，从第 ")
                .append(index + 1).append(" 首开始播放。");
        if (!coverLoaded) {
            message.append("封面加载失败，已忽略。");
        }
        lastPlaybackSuccess = message.toString();
        return message.toString();
    }

    /**
     * 异步播放。媒体直链过期/403 时自动重新拉取一次详情（刷新 mediaStreamUrl）再重试一次，
     * 仍失败则返回带中文建议的错误。
     */
    public CompletableFuture<String> playWorkAsync(AsmrWorkDetail detail, int startIndex) {
        return supply("播放作品", () -> {
            try {
                return playWork(detail, startIndex);
            } catch (IOException firstFailure) {
                if (!isMediaAddressFailure(firstFailure) || detail == null || detail.work() == null) {
                    throw firstFailure;
                }
                AsmrWorkDetail refreshed;
                try {
                    refreshed = detail(detail.work().id());
                } catch (Throwable refreshFailure) {
                    throw firstFailure;
                }
                if (refreshed == null || refreshed.audioFiles().isEmpty()) {
                    throw firstFailure;
                }
                try {
                    return playWork(refreshed, startIndex) + "（已刷新媒体地址后重试）";
                } catch (IOException secondFailure) {
                    throw new IOException(AsmrErrors.describe(firstFailure)
                            + "；已重新拉取作品详情并重试一次仍失败，请稍后再试或刷新详情后手动重试。",
                            secondFailure);
                }
            }
        });
    }

    private static boolean isMediaAddressFailure(IOException failure) {
        String message = failure.getMessage();
        if (message == null) {
            return false;
        }
        return message.contains("队列") || message.contains("403") || message.contains("401")
                || message.contains("过期") || message.contains("媒体地址") || message.contains("音频地址");
    }

    /**
     * 诊断宿主播放接口：可用时返回中文能力说明，失败时返回已脱敏的中文原因。
     * 本方法不抛异常，结果总是可展示文本。
     */
    public String diagnosePlayback() {
        try {
            AsmrPlayback port = playback();
            StringBuilder message = new StringBuilder("宿主播放接口可用");
            try {
                int maxTracks = port.maxTracks();
                if (maxTracks > 0) {
                    message.append("，队列上限 ").append(maxTracks).append(" 首");
                }
            } catch (Throwable ignored) {
                // 队列上限查询失败不影响“可用”结论。
            }
            message.append("。");
            return message.toString();
        } catch (IOException failure) {
            return failure.getMessage() == null ? "宿主播放接口不可用。" : failure.getMessage();
        } catch (Throwable failure) {
            return "宿主播放接口不可用：" + AsmrErrors.describe(failure);
        }
    }

    public CompletableFuture<String> diagnosePlaybackAsync() {
        return supply("检查宿主播放接口", this::diagnosePlayback);
    }

    /**
     * 懒连接宿主播放端口；失败只记录原因，不缓存失败状态，下次调用会重试。
     */
    private AsmrPlayback playback() throws IOException {
        synchronized (playbackLock) {
            requireOpen();
            if (playback != null) {
                try {
                    if (playback.isAvailable()) {
                        return playback;
                    }
                } catch (Throwable ignored) {
                    // 端口失效，走下面的重建流程。
                }
                closeQuietly(playback);
                playback = null;
                lastPlaybackFailure = "宿主播放接口已失效，正在重新连接。";
            }
            if (launcher == null) {
                lastPlaybackFailure = preview
                        ? "当前为独立预览模式，未连接 Salt 宿主，无法播放。"
                        : "尚未连接 Salt 宿主播放接口。";
                throw new IOException(lastPlaybackFailure);
            }
            try {
                AsmrPlayback opened = launcher.launch();
                if (opened == null) {
                    throw new IllegalStateException("播放端口为空");
                }
                playback = opened;
                lastPlaybackFailure = "";
                return opened;
            } catch (Throwable failure) {
                lastPlaybackFailure = "宿主播放接口不可用：" + AsmrErrors.describe(failure)
                        + "。请确认已安装匹配的 Salt Player（1.20.0）并授予 class-transform 权限后重试。";
                throw new IOException(lastPlaybackFailure, AsmrErrors.unwrap(failure));
            }
        }
    }

    /** 重新读取配置（例如 token/代理变化后）；下一次请求会重建网络客户端。 */
    public void reloadSettings() {
        if (closed.get()) {
            return;
        }
        // v16：配置变化时同步「同时下载数」，否则改并发要重启插件才生效。
        AsmrDownloads.Manager manager = downloadManager;
        if (manager != null) {
            try {
                manager.setConcurrency(settings.downloadConcurrency());
            } catch (Throwable ignored) {
                // 并发配置应用失败不影响其它设置。
            }
        }
        // v21：历史浏览上限变化时应用新上限并裁剪（limit=0 时保留已有历史、停止记录）。
        AsmrHistoryStore historyStore = history;
        if (historyStore != null) {
            try {
                historyStore.limit(historyLimit());
                historyStore.trim();
            } catch (Throwable ignored) {
                // 历史裁剪失败不影响其它设置。
            }
        }
        if (injectedApi != null) {
            return;
        }
        Api stale;
        synchronized (apiLock) {
            stale = api;
            api = null;
        }
        closeQuietly(stale);
        synchronized (coverLock) {
            coverCache.clear();
        }
        // v17：token/代理/域名变化后旧详情里的媒体地址可能失效，清空详情短期缓存。
        synchronized (detailCacheLock) {
            detailCache.clear();
        }
    }

    /**
     * 释放当前宿主播放端口；下一次播放/诊断会按新配置重新打开（例如代理设置变化后）。
     * 不改变 Salt 里已经开始的队列，只是重建传输与 Hook。
     */
    public void resetPlayback() {
        if (closed.get()) {
            return;
        }
        AsmrPlayback stale;
        synchronized (playbackLock) {
            stale = playback;
            playback = null;
            lastPlaybackFailure = "";
        }
        closeQuietly(stale);
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        AsmrDownloads.Manager currentDownloads = downloadManager;
        downloadManager = null;
        if (currentDownloads != null) {
            try {
                currentDownloads.close();
            } catch (Throwable ignored) {
                // 停止下载失败不影响服务关闭。
            }
        }
        network.shutdownNow();
        Api currentApi;
        synchronized (apiLock) {
            currentApi = api;
            api = null;
        }
        closeQuietly(currentApi);
        closeQuietly(injectedApi);
        AsmrPlayback currentPlayback;
        synchronized (playbackLock) {
            currentPlayback = playback;
            playback = null;
        }
        closeQuietly(currentPlayback);
        coversInFlight.clear();
        synchronized (coverLock) {
            coverCache.clear();
        }
        synchronized (detailCacheLock) {
            detailCache.clear();
        }
        accountName = "";
    }

    /** 服务是否已关闭；界面在异步结果回调里可用它丢弃停用后的过期结果。 */
    public boolean isClosed() {
        return closed.get();
    }

    /**
     * v5：当前网络后端实际使用的域名描述，供页面状态栏/诊断展示。
     * 例如 {@code 域名：asmr.one（自动）} 或 {@code 域名：asmr-100.com（指定）}。
     */
    public String domainState() {
        AsmrApi client = rawClient();
        if (client == null) {
            return "域名：未初始化";
        }
        try {
            String domain = client.currentDomain();
            String text = domain == null || domain.isBlank() ? "未知" : domain;
            return "域名：" + text + (client.isAutoDomain() ? "（自动）" : "（指定）");
        } catch (Throwable failure) {
            return "域名：未知";
        }
    }

    /**
     * v5：丢弃当前网络客户端（配置里的域名/代理变更后调用）；下一次请求按新配置重建。
     * 不改变已入队的播放队列。
     */
    public void resetClient() {
        if (closed.get()) {
            return;
        }
        Api stale;
        synchronized (apiLock) {
            stale = api;
            api = null;
        }
        closeQuietly(stale);
    }

    /** v5：最近一次成功提交的 ASMR.ONE 作品 ID（标题栏“回到当前播放作品”兜底）。 */

    /** v12：多下载任务管理器（懒创建；关闭后重建新实例）。 */
    public AsmrDownloads.Manager downloadManager() {
        AsmrDownloads.Manager current = downloadManager;
        if (current == null || current.isClosed()) {
            synchronized (this) {
                current = downloadManager;
                if (current == null || current.isClosed()) {
                    current = new AsmrDownloads.Manager(this);
                    downloadManager = current;
                }
            }
        }
        return current;
    }
    public long lastPlayedWorkId() {
        return lastPlayedWorkId;
    }

    /** v21：历史浏览存储（懒创建；首次使用时按配置目录初始化，宿主不可用回退临时目录）。 */
    public AsmrHistoryStore history() {
        AsmrHistoryStore current = history;
        if (current == null) {
            synchronized (this) {
                current = history;
                if (current == null) {
                    java.nio.file.Path file = null;
                    try {
                        if (settings instanceof AsmrConfig config) {
                            file = config.historyFile();
                        }
                    } catch (Throwable ignored) {
                        file = null;
                    }
                    current = new AsmrHistoryStore(file);
                    try {
                        current.limit(historyLimit());
                        // 首次使用时按当前上限裁剪（limit=0 时保留已有历史）。
                        current.trim();
                    } catch (Throwable ignored) {
                        // 上限应用失败时使用 store 默认值。
                    }
                    history = current;
                }
            }
        }
        return current;
    }

    /** v21：配置的历史浏览保存条数（0=不记录；白名单裁剪，非法回退 20）。 */
    public int historyLimit() {
        return AsmrConfig.normalizeHistoryLimit(settings.historyLimit());
    }

    /** v20：最近一次成功播放是否来自本地（已下载）音频。 */
    public boolean lastPlayedLocal() {
        return lastPlayedLocal;
    }

    /**
     * v20：记录最近一次本地（已下载）播放的 workId。
     *
     * <p>宿主 {@code getCurrentMediaItem()} 不可用/无当前项时，「返回当前播放」用它兜底；
     * 同时把 {@link #lastPlayedWorkId()} 更新为最新值，避免旧在线作品抢占。</p>
     */
    public void recordLocalPlayback(long workId) {
        if (workId <= 0L) {
            return;
        }
        lastPlayedWorkId = workId;
        lastPlayedLocal = true;
        NativeUiLog.log("return-play: record local workId=" + workId);
    }

    // ------------------------------------------------------------------
    // 内部工具
    // ------------------------------------------------------------------

    /**
     * 把配置里的域名策略应用到新建的 AsmrApi（task-11：auto 会探测并缓存 10 分钟，
     * 其它值为强制指定；非法值回退 auto，避免拖垮启动）。
     */
    private void applyDomain(AsmrApi target) {
        String domain = settings.domain();
        try {
            target.setDomain(domain == null || domain.isBlank() ? "auto" : domain);
        } catch (RuntimeException invalid) {
            try {
                target.setDomain("auto");
            } catch (RuntimeException ignored) {
                // 域名接口异常时保留 AsmrApi 默认（auto）。
            }
        }
    }

    private Api api() throws IOException {
        synchronized (apiLock) {
            requireOpen();
            if (injectedApi != null) {
                return injectedApi;
            }
            if (api != null) {
                return api;
            }
            AsmrApi created = null;
            try {
                created = new AsmrApi(
                        AsmrApi.DEFAULT_BASE_URL,
                        settings.accessToken(),
                        settings.systemProxy(),
                        DEFAULT_TIMEOUT_MS);
                applyProxyOverride(created);
                applyDomain(created);
                api = new DefaultApi(created);
                return api;
            } catch (Throwable failure) {
                closeQuietly(created);
                throw AsmrErrors.asIOException("初始化 ASMR.ONE 接口", failure);
            }
        }
    }

    /**
     * 应用手动代理覆盖（{@code host:port}）；空值表示回到构造参数的直连/系统代理策略。
     * 地址非法时给出可读中文错误，提示检查配置页。
     */
    private void applyProxyOverride(AsmrApi target) throws IOException {
        String override = settings.proxyOverride();
        String value = override == null || override.isBlank() ? null : override.trim();
        try {
            target.setProxyOverride(value);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("代理地址无效（应为 host:port，例如 127.0.0.1:7897），"
                    + "请检查插件配置中的 network.proxyOverride。", invalid);
        }
    }

    private Map<String, String> mediaHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", AsmrApi.USER_AGENT);
        headers.put("Referer", "https://asmr.one/");
        String token = settings.accessToken();
        if (token != null && !token.isBlank()) {
            headers.put("Authorization", "Bearer " + token.trim());
        }
        return Map.copyOf(headers);
    }

    /**
     * 按媒体地址构造 AsmrMedia 请求头。
     *
     * <p>v4（task-9 就绪后）：UA/Referer 总是保留，Authorization 只由
     * {@code AsmrApi.mediaHeadersFor(url)} 按“仅 api.asmr.one 同源”策略附加，绝不发给 CDN；
     * 扩展未就绪时才回退旧的全局 token 头。</p>
     */
    private Map<String, String> mediaHeadersForUrl(String url) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", AsmrApi.USER_AGENT);
        headers.put("Referer", "https://asmr.one/");
        try {
            Map<String, String> specific = api().mediaHeadersFor(url);
            if (specific != null && !specific.isEmpty()) {
                headers.putAll(specific);
                return Map.copyOf(headers);
            }
            // 仅生产后端（DefaultApi 持有真实 AsmrApi）才启用“同源才带 token”的新策略；
            // 单测/预览注入的 FakeApi 保持旧的全局 token 行为（兼容既有契约测试）。
            if (injectedApi == null && supportsMediaHeaders()) {
                // 新接口已就绪：该 host 不需要凭据（或未登录），不要附加全局 token。
                return Map.copyOf(headers);
            }
        } catch (Throwable ignored) {
            // 回退旧的通用媒体头。
        }
        String token = settings.accessToken();
        if (token != null && !token.isBlank()) {
            headers.put("Authorization", "Bearer " + token.trim());
        }
        return Map.copyOf(headers);
    }

    // ------------------------------------------------------------------
    // v6：下载原文件（task-15：AsmrFile.downloadUrl + AsmrApi.downloadTo）
    // ------------------------------------------------------------------

    /** 下载进度回调（total 未知为 -1；完成时会再回调一次 total,total）。 */
    @FunctionalInterface
    public interface DownloadListener {
        void onProgress(long downloaded, long total);
    }

    /** 下载接口是否已就绪（task-15 已稳定）。 */
    public boolean supportsDownload() {
        return true;
    }

    /** 某个文件应使用的下载地址：优先 downloadUrl，缺失回退 stream url。 */
    public String downloadUrlOf(FileEntry entry) {
        if (entry == null) {
            return "";
        }
        String url = entry.effectiveDownloadUrl();
        return url == null ? "" : url;
    }

    /**
     * 下载单个文件到目标路径（task-15 的 {@code AsmrApi.downloadTo}）：
     * 带正确代理/域名与同源鉴权头，临时文件 + 原子落盘，网络失败重试由 AsmrApi 负责。
     */
    public void downloadTo(String url, Path target, DownloadListener listener) throws IOException {
        if (url == null || url.isBlank()) {
            throw new IOException("下载地址为空。");
        }
        if (target == null) {
            throw new IOException("下载路径为空。");
        }
        AsmrApi client = requireRawClient();
        AsmrApi.DownloadProgress progress = listener == null
                ? null
                : (downloaded, total) -> listener.onProgress(downloaded, total);
        try {
            client.downloadTo(url, target, progress);
        } catch (IOException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw AsmrErrors.asIOException("下载文件", failure);
        }
    }

    /** 下载能力是否可用（task-15 已稳定；保留方法供 UI/诊断）。 */
    public boolean supportsLocalPlayback() {
        return true;
    }

    /**
     * 离线播放本地音频（task-17）：本地文件直接进入 Salt 队列，不经过网络/loopback。
     *
     * @param tracks     本地曲目（绝对路径必须存在）
     * @param startIndex 起始索引
     */
    public void playLocal(List<io.github.saltasmr.media.AsmrLocalTrack> tracks, int startIndex)
            throws IOException {
        AsmrPlayback port;
        try {
            port = playback();
        } catch (IOException failure) {
            throw failure;
        } catch (Throwable failure) {
            throw AsmrErrors.asIOException("本地播放", failure);
        }
        try {
            port.playLocal(tracks, startIndex);
            lastPlaybackSuccess = "已开始离线播放本地音频（" + tracks.size() + " 首）。";
        } catch (IOException failure) {
            throw failure;
        } catch (Throwable failure) {
            throw AsmrErrors.asIOException("本地播放", failure);
        }
    }

    // ------------------------------------------------------------------
    // v4 收藏 / 歌单 / 搜索筛选 / 登录态媒体头
    //
    // 这些方法对接 asmr-client 的 task-9 扩展（review/playlists/playlistWorks/
    // search(keyword, SearchFilter, page, pageSize)/mediaHeadersFor）。
    // 为兼容"扩展尚未合入"的构建，这里用反射探测 AsmrApi 是否已有对应方法；
    // 未就绪时抛出可展示的“准备中”提示，UI 据此显示空状态，不影响其它功能。
    // ------------------------------------------------------------------

    /** 收藏（/review）接口是否已就绪。 */
    public boolean supportsFavorites() {
        return findApiMethod("review", int.class, int.class) != null;
    }

    /** 歌单列表接口是否已就绪。 */
    public boolean supportsPlaylists() {
        return findApiMethod("playlists", int.class) != null;
    }

    /** 歌单作品接口是否已就绪（歌单 id 是 UUID 字符串）。 */
    public boolean supportsPlaylistWorks() {
        return findApiMethod("playlistWorks", String.class, int.class, int.class) != null;
    }

    /** 带筛选搜索接口是否已就绪。 */
    public boolean supportsSearchFilter() {
        return findFilteredSearchMethod() != null;
    }

    /** 登录态媒体头接口是否已就绪。 */
    public boolean supportsMediaHeaders() {
        return findApiMethod("mediaHeadersFor", String.class) != null;
    }

    /** 诊断用：v4 扩展接口可用性。 */
    public String extendedCatalogState() {
        return "review=" + supportsFavorites()
                + ", playlists=" + supportsPlaylists()
                + ", playlistWorks=" + supportsPlaylistWorks()
                + ", searchFilter=" + supportsSearchFilter()
                + ", mediaHeadersFor=" + supportsMediaHeaders();
    }

    /** 收藏分页（需要登录；401/403 由 AsmrApi 抛出中文错误）。 */
    public AsmrPage<AsmrWork> reviewWorks(int page) throws IOException {
        requirePage(page);
        Method method = findApiMethod("review", int.class, int.class);
        if (method == null) {
            throw new IOException("收藏功能准备中：等待 ASMR.ONE 数据接口更新后再试。");
        }
        AsmrApi client = requireRawClient();
        try {
            return castPage(method.invoke(client, page, settings.pageSize()));
        } catch (InvocationTargetException error) {
            throw AsmrErrors.asIOException("加载收藏", error.getCause());
        } catch (ReflectiveOperationException | RuntimeException error) {
            throw AsmrErrors.asIOException("加载收藏", error);
        }
    }

    /** 我的歌单列表（需要登录）。 */
    public List<PlaylistSummary> playlistSummaries(int page) throws IOException {
        requirePage(page);
        Method method = findApiMethod("playlists", int.class);
        if (method == null) {
            throw new IOException("歌单功能准备中：等待 ASMR.ONE 数据接口更新后再试。");
        }
        AsmrApi client = requireRawClient();
        Object value;
        try {
            value = method.invoke(client, page);
        } catch (InvocationTargetException error) {
            throw AsmrErrors.asIOException("加载歌单", error.getCause());
        } catch (ReflectiveOperationException | RuntimeException error) {
            throw AsmrErrors.asIOException("加载歌单", error);
        }
        if (!(value instanceof List<?> list)) {
            throw new IOException("歌单接口返回格式异常。");
        }
        List<PlaylistSummary> result = new ArrayList<>();
        for (Object item : list) {
            PlaylistSummary summary = summarizePlaylist(item);
            if (summary != null && summary.valid()) {
                result.add(summary);
            }
        }
        return List.copyOf(result);
    }

    /** 歌单内作品（需要登录；playlistId 为 UUID 字符串）。 */
    public AsmrPage<AsmrWork> playlistWorks(String playlistId, int page) throws IOException {
        requirePage(page);
        String id = playlistId == null ? "" : playlistId.trim();
        if (id.isEmpty()) {
            throw new IOException("歌单 ID 无效。");
        }
        Method method = findApiMethod("playlistWorks", String.class, int.class, int.class);
        if (method == null) {
            throw new IOException("歌单作品功能准备中：等待 ASMR.ONE 数据接口更新后再试。");
        }
        AsmrApi client = requireRawClient();
        try {
            return castPage(method.invoke(client, id, page, settings.pageSize()));
        } catch (InvocationTargetException error) {
            throw AsmrErrors.asIOException("加载歌单作品", error.getCause());
        } catch (ReflectiveOperationException | RuntimeException error) {
            throw AsmrErrors.asIOException("加载歌单作品", error);
        }
    }

    /**
     * v22：收藏列表 + 排序/仅字幕（task-44 扩展；旧网络后端不支持时回退旧签名）。
     *
     * @param order        create_date / release / dl_count / rate_average_2dp / updated_at
     * @param sort         asc / desc
     * @param subtitleOnly 仅显示有字幕的作品（服务端忽略时由 UI 客户端兜底过滤）
     */
    public AsmrPage<AsmrWork> reviewWorksFiltered(int page, String order, String sort,
                                                 boolean subtitleOnly) throws IOException {
        requirePage(page);
        api();
        AsmrApi client = rawClient();
        if (client == null) {
            return reviewWorks(page);
        }
        try {
            return client.review(page, settings.pageSize(), order, sort, subtitleOnly);
        } catch (IOException failure) {
            throw failure;
        } catch (RuntimeException error) {
            throw AsmrErrors.asIOException("加载收藏", error);
        }
    }

    /** v22：收藏接口是否支持排序/仅字幕扩展。 */
    public boolean supportsReviewFilter() {
        return findApiMethod("review", int.class, int.class,
                String.class, String.class, boolean.class) != null;
    }

    /**
     * v22：歌单内作品 + 排序/仅字幕（task-44 扩展；旧网络后端不支持时回退旧签名）。
     */
    public AsmrPage<AsmrWork> playlistWorksFiltered(String playlistId, int page,
                                                    String order, String sort,
                                                    boolean subtitleOnly) throws IOException {
        requirePage(page);
        api();
        AsmrApi client = rawClient();
        if (client == null) {
            return playlistWorks(playlistId, page);
        }
        try {
            return client.playlistWorks(playlistId, page, settings.pageSize(),
                    order, sort, subtitleOnly);
        } catch (IOException failure) {
            throw failure;
        } catch (RuntimeException error) {
            throw AsmrErrors.asIOException("加载歌单作品", error);
        }
    }

    /** v22：歌单作品接口是否支持排序/仅字幕扩展。 */
    public boolean supportsPlaylistWorksFilter() {
        return findApiMethod("playlistWorks", String.class, int.class, int.class,
                String.class, String.class, boolean.class) != null;
    }

    /** v23：任意 order 请求的页大小上限（服务端上限 100）。 */
    public static final int ORDERED_PAGE_SIZE = 100;

    /**
     * v23：任意 order/sort 的列表/搜索请求。
     *
     * <p>服务端支持 {@code price} / {@code nsfw} 等排序，但它们不在 {@code SearchFilter}
     * 的 order 白名单内；这里用 AsmrApi 私有 executeJson/parseWorksResponse 发任意 order 请求，
     * 失败时回退旧筛选接口（未知 order 会被归一为 create_date）。</p>
     */
    public AsmrPage<AsmrWork> orderedPage(String keyword, int page, String order, String sort,
                                          boolean subtitleOnly) throws IOException {
        requirePage(page);
        String trimmed = keyword == null ? "" : keyword.trim();
        int size = Math.max(1, Math.min(ORDERED_PAGE_SIZE, settings.pageSize()));
        String safeOrder = (order == null || order.isBlank()) ? "create_date" : order.trim();
        String safeSort = "asc".equalsIgnoreCase(sort) ? "asc" : "desc";
        String subtitleFlag = subtitleOnly ? "1" : "0";
        api();
        AsmrApi client = rawClient();
        if (client != null) {
            StringBuilder path = new StringBuilder(96);
            if (trimmed.isEmpty()) {
                path.append("/works?page=").append(page)
                        .append("&pageSize=").append(size)
                        .append("&subtitle=").append(subtitleFlag)
                        .append("&order=").append(percentEncodeQuery(safeOrder))
                        .append("&sort=").append(percentEncodeQuery(safeSort));
            } else {
                path.append("/search/").append(percentEncodeQuery(trimmed))
                        .append("?page=").append(page)
                        .append("&pageSize=").append(size)
                        .append("&order=").append(percentEncodeQuery(safeOrder))
                        .append("&sort=").append(percentEncodeQuery(safeSort))
                        .append("&subtitle=").append(subtitleFlag)
                        .append("&includeTranslationWorks=true");
            }
            AsmrPage<AsmrWork> ordered = requestOrderedPage(
                    client, path.toString(), page, size, "作品列表");
            if (ordered != null) {
                return ordered;
            }
        }
        if (trimmed.isEmpty()) {
            return browseFiltered(page, safeOrder, safeSort, subtitleOnly, false);
        }
        return searchFiltered(trimmed, safeOrder, safeSort, subtitleOnly, page);
    }

    /**
     * 用 AsmrApi 私有 executeJson / parseWorksResponse 发任意 order 请求（同 jar 内反射）。
     *
     * @return 解析后的页；反射不可用/请求失败返回 null（由调用方回退）
     */
    private AsmrPage<AsmrWork> requestOrderedPage(AsmrApi client, String path, int page,
                                                  int size, String label) {
        try {
            Method executeJson = AsmrApi.class.getDeclaredMethod("executeJson", String.class);
            executeJson.setAccessible(true);
            Method parseWorks = AsmrApi.class.getDeclaredMethod("parseWorksResponse",
                    byte[].class, int.class, int.class, String.class);
            parseWorks.setAccessible(true);
            byte[] raw = (byte[]) executeJson.invoke(client, path);
            @SuppressWarnings("unchecked")
            AsmrPage<AsmrWork> parsed = (AsmrPage<AsmrWork>) parseWorks.invoke(
                    client, raw, page, size, label);
            return parsed;
        } catch (InvocationTargetException error) {
            NativeUiLog.warn("ordered request failed, fallback", error.getCause());
        } catch (ReflectiveOperationException | RuntimeException error) {
            NativeUiLog.warn("ordered request unavailable, fallback", error);
        }
        return null;
    }

    /** URL 查询/路径片段编码（保持与 AsmrApi 的 percentEncode 一致的 UTF-8 行为）。 */
    private static String percentEncodeQuery(String text) {
        try {
            return java.net.URLEncoder.encode(text,
                            java.nio.charset.StandardCharsets.UTF_8)
                    .replace("+", "%20");
        } catch (RuntimeException error) {
            return "";
        }
    }

    /**
     * 带筛选搜索；扩展未就绪时回退旧搜索（忽略筛选，保证仍可用）。
     *
     * @param order        create_date / release / dl_count / rate_average_2dp
     * @param sort         asc / desc
     * @param subtitleOnly 仅显示有字幕的作品
     */
    public AsmrPage<AsmrWork> searchFiltered(String keyword, String order, String sort,
                                             boolean subtitleOnly, int page) throws IOException {
        requirePage(page);
        if (keyword == null || keyword.isBlank()) {
            throw new IOException("请输入要搜索的关键词。");
        }
        Method method = findFilteredSearchMethod();
        if (method == null) {
            return search(keyword, page);
        }
        String safeOrder = normalizeOrder(order);
        String safeSort = "asc".equalsIgnoreCase(sort) ? "asc" : "desc";
        AsmrApi client;
        try {
            client = requireRawClient();
        } catch (IOException missing) {
            return search(keyword, page);
        }
        try {
            Class<?> filterType = method.getParameterTypes()[1];
            Object filter = filterType.getConstructor(String.class, String.class, boolean.class)
                    .newInstance(safeOrder, safeSort, subtitleOnly);
            return castPage(method.invoke(client, keyword.trim(), filter, page, settings.pageSize()));
        } catch (InvocationTargetException error) {
            throw AsmrErrors.asIOException("搜索作品", error.getCause());
        } catch (ReflectiveOperationException | RuntimeException error) {
            throw AsmrErrors.asIOException("搜索作品", error);
        }
    }

    // ------------------------------------------------------------------
    // v5：全部文件树 / 收藏标记 / 歌单成员 / 无关键词筛选
    //
    // task-11 在 asmr 包新增 AsmrFile/AsmrDirNode/AsmrWorkDetail.allFiles()/tree()、
    // updateMarkStatus/markStatus/addWorkToPlaylist/removeWorkFromPlaylist/workPlaylistStatus、
    // works(page,pageSize,SearchFilter)。为兼容"task-11 尚未合入"的构建，这里继续用反射探测；
    // 未就绪时 supports* 返回 false，UI 显示“准备中”，旧浏览/详情/播放不受影响。
    // ------------------------------------------------------------------

    /** 标记进度白名单（task-11 最终值）。 */
    public static final List<String> MARK_PROGRESS =
            List.of("marked", "listening", "listened", "replay", "postponed");
    /** 系统歌单 ID（显示名由 UI 映射为「我喜欢的」）。 */
    public static final String SYS_PLAYLIST_LIKED = "__SYS_PLAYLIST_LIKED";
    /** 系统歌单 ID（显示名由 UI 映射为「我标记的」）。 */
    public static final String SYS_PLAYLIST_MARKED = "__SYS_PLAYLIST_MARKED";

    /** 目录树中的一个文件（audio/text/image/pdf/other）。 */
    public record FileEntry(String title, String type, String hash, String url, String downloadUrl,
                            long size, String folder, boolean audio, boolean text) {
        public FileEntry {
            title = title == null ? "" : title;
            type = type == null ? "other" : type;
            hash = hash == null ? "" : hash;
            url = url == null ? "" : url;
            downloadUrl = downloadUrl == null ? "" : downloadUrl;
            folder = folder == null ? "" : folder;
        }

        public boolean image() {
            return "image".equals(type);
        }

        public boolean pdf() {
            return "pdf".equals(type);
        }

        public boolean other() {
            return !audio && !text && !image() && !pdf();
        }

        /** v6：优先用“下载原文件”地址，缺失时回退 stream 地址。 */
        public String effectiveDownloadUrl() {
            return downloadUrl.isBlank() ? url : downloadUrl;
        }
    }

    /** 目录树节点（保留空目录；files 按服务端顺序）。 */
    public record FileNode(String name, String path, List<FileNode> folders, List<FileEntry> files) {
        public FileNode {
            name = name == null ? "" : name;
            path = path == null ? "" : path;
            folders = folders == null ? List.of() : List.copyOf(folders);
            files = files == null ? List.of() : List.copyOf(files);
        }

        public boolean isEmpty() {
            return folders.isEmpty() && files.isEmpty();
        }

        public int fileCount() {
            int count = files.size();
            for (FileNode folder : folders) {
                count += folder.fileCount();
            }
            return count;
        }
    }

    /** 歌单成员状态（task-11 workPlaylistStatus 的映射）。 */
    public record Membership(PlaylistSummary playlist, boolean contains) {
        public boolean exists() {
            return contains;
        }
    }

    public boolean supportsFileTree() {
        return findDetailMethod("tree") != null || findDetailMethod("allFiles") != null;
    }

    public boolean supportsMarks() {
        return findApiMethod("updateMarkStatus", long.class, String.class) != null
                && findApiMethod("markStatus", long.class) != null;
    }

    /** v25（0.2.8）：取消收藏（DELETE /review/{workId}）是否就绪。 */
    public boolean supportsFavoriteRemoval() {
        return findApiMethod("deleteReview", long.class) != null;
    }

    /** v25（0.2.8）：作品音频总时长（秒，未知 0）。asmr 模型新增 duration 时自动生效。 */
    public long workDuration(AsmrWork work) {
        if (work == null) {
            return 0L;
        }
        try {
            Method method = work.getClass().getMethod("duration");
            Object value = method.invoke(work);
            if (value instanceof Number number) {
                long seconds = number.longValue();
                return seconds < 0L ? 0L : seconds;
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // duration 字段尚未出现在 asmr 模型中：按未知处理。
        }
        return 0L;
    }

    public boolean supportsPlaylistMembership() {
        return findApiMethod("workPlaylistStatus", long.class, int.class) != null
                && findApiMethod("addWorkToPlaylist", String.class, long.class) != null
                && findApiMethod("removeWorkFromPlaylist", String.class, long.class) != null;
    }

    /** 无关键词筛选（works 的 SearchFilter 重载）是否就绪。 */
    public boolean supportsBrowseFilter() {
        return findWorksFilterMethod() != null;
    }

    /** 诊断用：v5 扩展接口可用性。 */
    public String v5CatalogState() {
        return "fileTree=" + supportsFileTree()
                + ", marks=" + supportsMarks()
                + ", playlistMembership=" + supportsPlaylistMembership()
                + ", browseFilter=" + supportsBrowseFilter();
    }

    /**
     * 详情全部文件（优先 {@code AsmrWorkDetail.allFiles()}，未就绪时回退 audioFiles/textFiles）。
     * 返回的是与 asmr 包解耦的 {@link FileEntry}，Kotlin 侧可直接使用。
     */
    public List<FileEntry> allFiles(AsmrWorkDetail detail) {
        if (detail == null) {
            return List.of();
        }
        List<FileEntry> mapped = mapFileList(invokeDetail(detail, "allFiles"));
        if (!mapped.isEmpty()) {
            return mapped;
        }
        List<FileEntry> fallback = new ArrayList<>();
        for (AsmrAudioFile file : detail.audioFiles()) {
            if (file == null) {
                continue;
            }
            fallback.add(new FileEntry(file.title(), "audio", file.hash(), null, null, file.size(),
                    file.folder(), true, false));
        }
        for (AsmrTextFile file : detail.textFiles()) {
            if (file == null) {
                continue;
            }
            fallback.add(new FileEntry(file.title(), "text", file.hash(), null, null, file.size(),
                    file.folder(), false, true));
        }
        return List.copyOf(fallback);
    }

    /**
     * 详情目录树（优先 {@code AsmrWorkDetail.tree()}，未就绪时用全部文件按 folder 重建）。
     */
    public FileNode fileTree(AsmrWorkDetail detail) {
        if (detail == null) {
            return new FileNode("", "", List.of(), List.of());
        }
        Object raw = invokeDetail(detail, "tree");
        if (raw != null) {
            FileNode node = mapDirNode(raw);
            if (node != null) {
                return node;
            }
        }
        return buildNodeFromEntries(allFiles(detail));
    }

    /**
     * 浏览列表 + 筛选（无关键词也生效）。
     *
     * <ul>
     *   <li>最新：优先 {@code works(page,pageSize,SearchFilter)}（order/sort/subtitleOnly 服务端生效），
     *       未就绪则回退 {@code works(page,pageSize,order,sort)} + 客户端字幕过滤；</li>
     *   <li>热门：{@code popular(page)} 服务端不支持 order，按任务要求客户端排序/过滤当前页。</li>
     * </ul>
     */
    public AsmrPage<AsmrWork> browseFiltered(int page, String order, String sort,
                                             boolean subtitleOnly, boolean popular) throws IOException {
        requirePage(page);
        String safeOrder = normalizeOrder(order);
        String safeSort = "asc".equalsIgnoreCase(sort) ? "asc" : "desc";
        if (popular) {
            return applyClientFilter(popular(page), safeOrder, safeSort, subtitleOnly);
        }
        Method worksFilter = findWorksFilterMethod();
        if (worksFilter != null) {
            AsmrApi client;
            try {
                client = requireRawClient();
            } catch (IOException missing) {
                return listWorks(page);
            }
            try {
                Class<?> filterType = worksFilter.getParameterTypes()[2];
                Object filter = filterType.getConstructor(String.class, String.class, boolean.class)
                        .newInstance(safeOrder, safeSort, subtitleOnly);
                return castPage(worksFilter.invoke(client, page, settings.pageSize(), filter));
            } catch (InvocationTargetException error) {
                throw AsmrErrors.asIOException("加载最新作品", error.getCause());
            } catch (ReflectiveOperationException | RuntimeException error) {
                throw AsmrErrors.asIOException("加载最新作品", error);
            }
        }
        AsmrPage<AsmrWork> result = api().works(page, settings.pageSize(), safeOrder, safeSort);
        return subtitleOnly ? applyClientFilter(result, safeOrder, safeSort, true) : result;
    }

    /** 读取作品当前标记（marked/listening/listened/replay/postponed）；无标记返回 null。 */
    public String markStatus(long workId) throws IOException {
        if (workId <= 0L) {
            throw new IOException("作品 ID 无效。");
        }
        Method method = findApiMethod("markStatus", long.class);
        if (method == null) {
            return null;
        }
        AsmrApi client = requireRawClient();
        try {
            Object value = method.invoke(client, workId);
            return value == null ? null : String.valueOf(value);
        } catch (InvocationTargetException error) {
            throw AsmrErrors.asIOException("读取收藏标记", error.getCause());
        } catch (ReflectiveOperationException | RuntimeException error) {
            throw AsmrErrors.asIOException("读取收藏标记", error);
        }
    }

    /** 设置作品标记进度；非法值抛 IllegalArgumentException（与 task-11 一致）。 */
    public void updateMarkStatus(long workId, String progress) throws IOException {        if (workId <= 0L) {
            throw new IOException("作品 ID 无效。");
        }
        String value = progress == null ? "" : progress.trim();
        if (!MARK_PROGRESS.contains(value)) {
            throw new IllegalArgumentException("标记进度必须是 " + MARK_PROGRESS + " 之一");
        }
        Method method = findApiMethod("updateMarkStatus", long.class, String.class);
        if (method == null) {
            throw new IOException("收藏标记功能准备中：等待 ASMR.ONE 数据接口更新后再试。");
        }
        AsmrApi client = requireRawClient();
        try {
            method.invoke(client, workId, value);
        } catch (InvocationTargetException error) {
            throw AsmrErrors.asIOException("更新收藏标记", error.getCause());
        } catch (ReflectiveOperationException | RuntimeException error) {
            throw AsmrErrors.asIOException("更新收藏标记", error);
        }
    }

    /** v25（0.2.8）：取消收藏（DELETE /review/{workId}，即标记中的「我标记的」）。 */
    public void deleteReview(long workId) throws IOException {
        if (workId <= 0L) {
            throw new IOException("作品 ID 无效。");
        }
        Method method = findApiMethod("deleteReview", long.class);
        if (method == null) {
            throw new IOException("取消收藏功能准备中：等待 ASMR.ONE 数据接口更新后再试。");
        }
        AsmrApi client = requireRawClient();
        try {
            method.invoke(client, workId);
        } catch (InvocationTargetException error) {
            throw AsmrErrors.asIOException("取消收藏", error.getCause());
        } catch (ReflectiveOperationException | RuntimeException error) {
            throw AsmrErrors.asIOException("取消收藏", error);
        }
    }

    /** 把作品加入歌单（playlistId 为 UUID 字符串）。 */
    public void addWorkToPlaylist(String playlistId, long workId) throws IOException {
        invokePlaylistWrite("addWorkToPlaylist", "加入歌单", playlistId, workId);
    }

    /** 把作品移出歌单。 */
    public void removeWorkFromPlaylist(String playlistId, long workId) throws IOException {
        invokePlaylistWrite("removeWorkFromPlaylist", "移出歌单", playlistId, workId);
    }

    /** 作品在哪些歌单里（分页，含「我喜欢的」「我标记的」系统歌单显示名由 UI 映射）。 */
    public List<Membership> workPlaylistStatus(long workId, int page) throws IOException {
        requirePage(page);
        if (workId <= 0L) {
            throw new IOException("作品 ID 无效。");
        }
        Method method = findApiMethod("workPlaylistStatus", long.class, int.class);
        if (method == null) {
            throw new IOException("歌单成员功能准备中：等待 ASMR.ONE 数据接口更新后再试。");
        }
        AsmrApi client = requireRawClient();
        Object value;
        try {
            value = method.invoke(client, workId, page);
        } catch (InvocationTargetException error) {
            throw AsmrErrors.asIOException("读取歌单成员", error.getCause());
        } catch (ReflectiveOperationException | RuntimeException error) {
            throw AsmrErrors.asIOException("读取歌单成员", error);
        }
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<Membership> result = new ArrayList<>();
        for (Object item : list) {
            if (item == null) {
                continue;
            }
            Object playlist = readMember(item, "playlist");
            boolean contains = Boolean.TRUE.equals(readMember(item, "contains"))
                    || Boolean.TRUE.equals(readMember(item, "exists"));
            PlaylistSummary summary = summarizePlaylist(playlist);
            if (summary != null && summary.valid()) {
                result.add(new Membership(summary, contains));
            }
        }
        return List.copyOf(result);
    }

    private void invokePlaylistWrite(String methodName, String action, String playlistId, long workId)
            throws IOException {
        if (workId <= 0L) {
            throw new IOException("作品 ID 无效。");
        }
        String id = playlistId == null ? "" : playlistId.trim();
        if (id.isEmpty()) {
            throw new IOException("歌单 ID 无效。");
        }
        Method method = findApiMethod(methodName, String.class, long.class);
        if (method == null) {
            throw new IOException(action + "功能准备中：等待 ASMR.ONE 数据接口更新后再试。");
        }
        AsmrApi client = requireRawClient();
        try {
            method.invoke(client, id, workId);
        } catch (InvocationTargetException error) {
            throw AsmrErrors.asIOException(action, error.getCause());
        } catch (ReflectiveOperationException | RuntimeException error) {
            throw AsmrErrors.asIOException(action, error);
        }
    }

    private static Method findDetailMethod(String name) {
        try {
            return AsmrWorkDetail.class.getMethod(name);
        } catch (NoSuchMethodException | RuntimeException missing) {
            return null;
        }
    }

    private static Object invokeDetail(AsmrWorkDetail detail, String name) {
        try {
            Method method = detail.getClass().getMethod(name);
            return method.invoke(detail);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
    }

    private static Method findWorksFilterMethod() {
        try {
            for (Method method : AsmrApi.class.getMethods()) {
                Class<?>[] parameters = method.getParameterTypes();
                if (method.getName().equals("works") && parameters.length == 3
                        && parameters[0] == int.class && parameters[1] == int.class
                        && "SearchFilter".equals(parameters[2].getSimpleName())) {
                    return method;
                }
            }
        } catch (RuntimeException ignored) {
            // 视为扩展未就绪。
        }
        return null;
    }

    private static List<FileEntry> mapFileList(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<FileEntry> result = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item == null) {
                continue;
            }
            String type = asString(readMember(item, "type"));
            Object sizeValue = readMember(item, "size");
            long size = asLong(sizeValue);
            String title = asString(readMember(item, "title", "name"));
            String hash = asString(readMember(item, "hash"));
            String url = asString(readMember(item, "url", "mediaUrl", "streamUrl"));
            String downloadUrl = asString(readMember(item, "downloadUrl"));
            String folder = asString(readMember(item, "folder", "dir"));
            boolean audio = "audio".equals(type);
            boolean text = "text".equals(type);
            if (type.isBlank()) {
                type = audio ? "audio" : (text ? "text" : "other");
            }
            result.add(new FileEntry(title, type, hash, url, downloadUrl, size, folder, audio, text));
        }
        return List.copyOf(result);
    }

    private static FileNode mapDirNode(Object raw) {
        if (raw == null) {
            return null;
        }
        String name = asString(readMember(raw, "name"));
        String path = asString(readMember(raw, "path"));
        List<FileNode> folders = new ArrayList<>();
        Object rawFolders = readMember(raw, "folders", "dirs");
        if (rawFolders instanceof List<?> list) {
            for (Object child : list) {
                FileNode node = mapDirNode(child);
                if (node != null) {
                    folders.add(node);
                }
            }
        }
        List<FileEntry> files = mapFileList(readMember(raw, "files"));
        return new FileNode(name, path, folders, files);
    }

    private static final class DirBuilder {
        private final String name;
        private final String path;
        private final Map<String, DirBuilder> folders = new LinkedHashMap<>();
        private final List<FileEntry> files = new ArrayList<>();

        DirBuilder(String name, String path) {
            this.name = name;
            this.path = path;
        }

        DirBuilder child(String part, String childPath) {
            DirBuilder existing = folders.get(part);
            if (existing != null) {
                return existing;
            }
            DirBuilder created = new DirBuilder(part, childPath);
            folders.put(part, created);
            return created;
        }

        FileNode toNode() {
            List<FileNode> children = new ArrayList<>(folders.size());
            for (DirBuilder folder : folders.values()) {
                children.add(folder.toNode());
            }
            return new FileNode(name, path, children, files);
        }
    }

    private static FileNode buildNodeFromEntries(List<FileEntry> entries) {
        DirBuilder root = new DirBuilder("", "");
        for (FileEntry entry : entries) {
            String folder = entry.folder() == null
                    ? ""
                    : entry.folder().replaceAll("^/+", "").replaceAll("/+$", "");
            DirBuilder current = root;
            if (!folder.isEmpty()) {
                String path = "";
                for (String part : folder.split("/")) {
                    if (part.isEmpty()) {
                        continue;
                    }
                    path = path.isEmpty() ? part : path + "/" + part;
                    current = current.child(part, path);
                }
            }
            current.files.add(entry);
        }
        return root.toNode();
    }

    private AsmrPage<AsmrWork> applyClientFilter(AsmrPage<AsmrWork> source, String order,
                                                 String sort, boolean subtitleOnly) {
        if (source == null) {
            return null;
        }
        List<AsmrWork> filtered = new ArrayList<>();
        for (AsmrWork work : source.items()) {
            if (work == null || (subtitleOnly && !work.hasSubtitle())) {
                continue;
            }
            filtered.add(work);
        }
        boolean ascending = "asc".equalsIgnoreCase(sort);
        filtered.sort((left, right) -> {
            int result = compareWorks(left, right, order);
            return ascending ? result : -result;
        });
        return new AsmrPage<>(filtered, source.page(), source.pageSize(), source.totalCount());
    }

    private static int compareWorks(AsmrWork left, AsmrWork right, String order) {
        return switch (order) {
            case "release" -> compareText(left.releaseDate(), right.releaseDate());
            case "dl_count" -> Long.compare(left.dlCount(), right.dlCount());
            case "rate_average_2dp" -> Double.compare(left.rateAverage(), right.rateAverage());
            default -> compareText(left.createDate(), right.createDate());
        };
    }

    private static int compareText(String left, String right) {
        String a = left == null ? "" : left;
        String b = right == null ? "" : right;
        return a.compareTo(b);
    }

    private static String normalizeOrder(String order) {
        if (order == null) {
            return "create_date";
        }
        return switch (order.trim()) {
            case "release", "dl_count", "rate_average_2dp", "create_date" -> order.trim();
            default -> "create_date";
        };
    }

    private AsmrApi rawClient() {
        Api current;
        synchronized (apiLock) {
            current = injectedApi != null ? injectedApi : api;
        }
        // AsmrApi 是 final class 且不实现 AsmrService.Api；只有生产适配 DefaultApi 持有它。
        if (current instanceof DefaultApi defaults) {
            return defaults.delegate;
        }
        return null;
    }

    private AsmrApi requireRawClient() throws IOException {
        api();
        AsmrApi client = rawClient();
        if (client == null) {
            throw new IOException("当前网络后端不支持该功能（预览/测试模式）。");
        }
        return client;
    }

    private static Method findApiMethod(String name, Class<?>... parameters) {
        try {
            return AsmrApi.class.getMethod(name, parameters);
        } catch (NoSuchMethodException | RuntimeException missing) {
            return null;
        }
    }

    /** 查找 {@code search(String, SearchFilter, int, int)}（签名固定，第 3/4 参数为页码/页大小）。 */
    private static Method findFilteredSearchMethod() {
        try {
            for (Method method : AsmrApi.class.getMethods()) {
                Class<?>[] parameters = method.getParameterTypes();
                if (method.getName().equals("search") && parameters.length == 4
                        && parameters[0] == String.class
                        && parameters[2] == int.class && parameters[3] == int.class) {
                    return method;
                }
            }
        } catch (RuntimeException ignored) {
            // 反射失败视为扩展未就绪。
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static AsmrPage<AsmrWork> castPage(Object value) throws IOException {
        if (value instanceof AsmrPage<?>) {
            return (AsmrPage<AsmrWork>) value;
        }
        throw new IOException("数据接口返回格式异常（不是分页结果）。");
    }

    private static PlaylistSummary summarizePlaylist(Object item) {
        if (item == null) {
            return null;
        }
        String id = asString(readMember(item, "id", "playlistId", "playlist_id"));
        if (id.isBlank()) {
            return null;
        }
        String name = asString(readMember(item, "name", "title", "playlistName"));
        long workCount = asLong(readMember(item, "workCount", "worksCount", "count", "total"));
        String cover = asString(readMember(item, "mainCoverUrl", "coverUrl", "cover", "cover_url"));
        return new PlaylistSummary(id, name, workCount, cover);
    }

    private static Object readMember(Object item, String... names) {
        for (String name : names) {
            try {
                Method getter = item.getClass().getMethod(name);
                Object value = getter.invoke(item);
                if (value != null) {
                    return value;
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // 尝试下一个字段名。
            }
        }
        return null;
    }

    private static long asLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        return 0L;
    }

    private static String asString(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private void requirePage(int page) throws IOException {
        if (page < 1) {
            throw new IOException("页码必须从 1 开始。");
        }
    }

    private void requireOpen() throws IOException {
        if (closed.get()) {
            throw new IOException("ASMR.ONE 服务已关闭，请重新启用插件后重试。");
        }
    }

    private <T> CompletableFuture<T> supply(String action, Callable<T> callable) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(new IOException("ASMR.ONE 服务已关闭，请重新启用插件后重试。"));
        }
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return callable.call();
                } catch (IOException failure) {
                    throw new CompletionException(failure);
                } catch (Throwable failure) {
                    throw new CompletionException(AsmrErrors.asIOException(action, failure));
                }
            }, network);
        } catch (RejectedExecutionException rejected) {
            return CompletableFuture.failedFuture(new IOException("ASMR.ONE 后台线程已停止，请重新启用插件。"));
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Throwable ignored) {
            // 关闭失败不改变已停用状态。
        }
    }

    // ------------------------------------------------------------------
    // 生产网络后端：薄适配 AsmrApi
    // ------------------------------------------------------------------

    private static final class DefaultApi implements Api {
        private final AsmrApi delegate;

        DefaultApi(AsmrApi delegate) {
            this.delegate = delegate;
        }

        @Override
        public AsmrPage<AsmrWork> works(int page, int pageSize, String order, String sort)
                throws IOException {
            return delegate.works(page, pageSize, order, sort);
        }

        @Override
        public AsmrPage<AsmrWork> search(String keyword, int page, int pageSize) throws IOException {
            return delegate.search(keyword, page, pageSize);
        }

        @Override
        public AsmrPage<AsmrWork> popular(int page, int pageSize) throws IOException {
            return delegate.popular(page, pageSize);
        }

        @Override
        public AsmrWorkDetail detail(long workId) throws IOException {
            return delegate.detail(workId);
        }

        @Override
        public byte[] fetchBytes(String url) throws IOException {
            return delegate.fetchBytes(url);
        }

        @Override
        public void setToken(String token) {
            delegate.setToken(token);
        }

        @Override
        public AsmrAuth login(String name, String password) throws IOException {
            return delegate.login(name, password);
        }

        @Override
        public void logoutToken() {
            delegate.logout();
        }

        @Override
        public AsmrUser fetchMe() throws IOException {
            return delegate.fetchMe();
        }

        /**
         * v4 登录态媒体头：委托 {@code AsmrApi.mediaHeadersFor(url)}（task-9 新增）。
         * 扩展未就绪时返回 {@code null}，由 {@link AsmrService} 回退通用媒体头。
         */
        @Override
        public Map<String, String> mediaHeadersFor(String mediaUrl) {
            Method method = findApiMethod("mediaHeadersFor", String.class);
            if (method == null) {
                return null;
            }
            try {
                Object value = method.invoke(delegate, mediaUrl);
                if (value instanceof Map<?, ?> raw) {
                    Map<String, String> headers = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> entry : raw.entrySet()) {
                        if (entry.getKey() != null && entry.getValue() != null) {
                            headers.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
                        }
                    }
                    return headers.isEmpty() ? null : headers;
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // 交给通用媒体头兜底。
            }
            return null;
        }

        @Override
        public void close() {
            delegate.close();
        }
    }

    // ------------------------------------------------------------------
    // 独立预览用内置数据
    // ------------------------------------------------------------------

    private static final class PreviewApi implements Api {

        private static final String[] TITLES = {
                "【耳语】深夜图书馆的轻声细语",
                "【双声道】雨夜窗边的安眠陪伴",
                "【角色扮演】温柔学姐的复习时间",
                "【自然音】海边篝火与潮汐",
                "【低语】咖啡店打烊之后",
                "【耳搔】夏日祭的烟花下"
        };
        private static final String[] CIRCLES = {
                "月见屋", "雨音工房", "星屑工作室", "潮风录音室", "夜灯社", "花火音声"
        };
        private static final String[][] TAGS = {
                {"耳语", "安眠", "治愈"},
                {"双声道", "雨声", "助眠"},
                {"角色扮演", "低语", "日常"},
                {"自然音", "大海", "白噪音"},
                {"低语", "咖啡馆", "氛围"},
                {"耳搔", "夏日", "烟花"}
        };

        private final List<AsmrWork> works;

        PreviewApi() {
            List<AsmrWork> list = new ArrayList<>();
            for (int i = 0; i < TITLES.length; i++) {
                long id = 9000L + i;
                list.add(new AsmrWork(
                        id,
                        TITLES[i],
                        CIRCLES[i],
                        List.of(TAGS[i]),
                        "",
                        "",
                        "2025-0" + ((i % 8) + 1) + "-1" + (i % 9),
                        "2025-0" + ((i % 8) + 1) + "-2" + (i % 9),
                        1200L * (i + 1),
                        4.5,
                        false,
                        i % 2 == 0,
                        List.of("水瀬" + (i + 1) + "号")));
            }
            this.works = List.copyOf(list);
        }

        @Override
        public AsmrPage<AsmrWork> works(int page, int pageSize, String order, String sort) {
            return page(works, page, pageSize);
        }

        @Override
        public AsmrPage<AsmrWork> search(String keyword, int page, int pageSize) {
            String needle = keyword == null ? "" : keyword.trim();
            List<AsmrWork> matched = new ArrayList<>();
            for (AsmrWork work : works) {
                if (work.title().contains(needle) || work.circleName().contains(needle)) {
                    matched.add(work);
                }
            }
            return page(matched, page, pageSize);
        }

        @Override
        public AsmrPage<AsmrWork> popular(int page, int pageSize) {
            List<AsmrWork> sorted = new ArrayList<>(works);
            sorted.sort((left, right) -> Long.compare(right.dlCount(), left.dlCount()));
            return page(sorted, page, pageSize);
        }

        @Override
        public AsmrWorkDetail detail(long workId) {
            AsmrWork work = works.stream()
                    .filter(item -> item.id() == workId)
                    .findFirst()
                    .orElse(works.get(0));
            List<AsmrAudioFile> files = new ArrayList<>();
            for (int i = 1; i <= 3; i++) {
                long fileId = work.id() * 10 + i;
                files.add(new AsmrAudioFile(
                        fileId,
                        work.id() + "/" + fileId,
                        "示例音轨 " + i + ".mp3",
                        "preview://asmr-one/" + work.id() + "/" + i,
                        -1L));
            }
            return new AsmrWorkDetail(work, files, List.of());
        }

        @Override
        public byte[] fetchBytes(String url) {
            return new byte[0];
        }

        @Override
        public void setToken(String token) {
            // 预览数据不需要 token。
        }

        @Override
        public void close() {
            // 无资源可释放。
        }

        private static AsmrPage<AsmrWork> page(List<AsmrWork> all, int page, int pageSize) {
            int size = Math.max(1, pageSize);
            int from = Math.max(0, (Math.max(1, page) - 1) * size);
            if (from >= all.size()) {
                return new AsmrPage<>(List.of(), Math.max(1, page), size, all.size());
            }
            int to = Math.min(all.size(), from + size);
            return new AsmrPage<>(all.subList(from, to), Math.max(1, page), size, all.size());
        }
    }

    // ------------------------------------------------------------------
    // 原生 UI（Compose 页面）账号门面
    //
    // 页面登录对话框调用这里：AsmrApi.login → 原始 token 只写入宿主配置 access.token
    // （由 AsmrPlugin 注入 TokenWriter），密码绝不落盘/打印；失败不覆盖旧 token。
    // 列表/详情/播放链路不受影响。
    // ------------------------------------------------------------------

    /** 页面显示的账号名；未知时退回“已登录”（例如重启后只从配置读到 token）。 */
    public String accountDisplayName() {
        String current = accountName;
        if (current != null && !current.isBlank()) {
            return current;
        }
        String token = settings.accessToken();
        return token == null || token.isBlank() ? "" : "已登录";
    }

    /** 是否已有可用凭据（页内登录成功，或配置中存在 token）。 */
    public boolean accountLoggedIn() {
        String current = accountName;
        if (current != null && !current.isBlank()) {
            return true;
        }
        String token = settings.accessToken();
        return token != null && !token.isBlank();
    }

    /** 页内账号密码登录是否可用（AsmrApi.login 已接入后恒为 true）。 */
    public boolean loginSupported() {
        return true;
    }

    /**
     * 页内账号密码登录。
     *
     * <p>密码只作为 {@link AsmrApi#login(String, String)} 的参数，不写日志、不落盘、不进入
     * 返回文案；成功后把 {@link AsmrAuth#token()} 写入宿主配置 {@code access.token}。
     * 401/403 等失败会透传 AsmrException 的中文信息，且不覆盖旧 token。</p>
     *
     * @return 可直接展示的中文结果说明
     */
    public CompletableFuture<String> loginAsync(String name, String password) {
        String user = name == null ? "" : name.trim();
        String secret = password == null ? "" : password;
        if (user.isEmpty() || secret.isEmpty()) {
            return CompletableFuture.failedFuture(new IOException("请输入用户名和密码。"));
        }
        return supply("登录 ASMR.ONE", () -> {
            requireOpen();
            AsmrAuth auth = api().login(user, secret);
            if (auth == null || !auth.hasToken()) {
                throw new IOException("登录成功但未返回 Token，请重试。");
            }
            String display = auth.user() != null && !auth.user().name().isBlank()
                    ? auth.user().name()
                    : user;
            accountName = display;
            String note = "";
            TokenWriter writer = tokenWriter;
            if (writer != null) {
                try {
                    writer.writeToken(auth.token());
                } catch (Throwable failure) {
                    // 登录本身成功，只是下次启动需要重新登录；不把旧 token 覆盖成空。
                    note = "（本机 Token 保存失败：" + AsmrErrors.describe(failure) + "，本次会话仍可用）";
                }
            }
            return "登录成功：" + display + note;
        });
    }

    /** 页内登出：清网络客户端 token、清配置中的 access.token；不访问网络。 */
    public CompletableFuture<String> logoutAsync() {
        return supply("登出 ASMR.ONE", () -> {
            requireOpen();
            try {
                api().logoutToken();
            } catch (Throwable ignored) {
                // 网络后端已关闭时仍然清配置。
            }
            accountName = "";
            TokenWriter writer = tokenWriter;
            if (writer != null) {
                try {
                    writer.writeToken("");
                } catch (Throwable failure) {
                    throw new IOException("已退出登录，但清除本机 Token 失败："
                            + AsmrErrors.describe(failure), failure);
                }
            }
            return "已退出 ASMR.ONE。";
        });
    }
    // ------------------------------------------------------------------
    // v8：task-20 能力反射桥（RJ/sourceId、社团/声优作品、创建歌单）
    // 未就绪时 supports* 返回 false / 方法抛中文 IOException，UI 回退关键词搜索。
    // ------------------------------------------------------------------

    /** 创建歌单接口是否可用（task-20：AsmrApi.createPlaylist(String)）。 */
    public boolean supportsCreatePlaylist() {
        return findRawApiMethod("createPlaylist", 1) != null;
    }

    /** 创建歌单（名称去首尾空白）；接口未就绪或失败抛中文 IOException。 */
    public String createPlaylist(String name) throws IOException {
        if (name == null || name.trim().isEmpty()) {
            throw new IOException("歌单名称不能为空。");
        }
        Method method = findRawApiMethod("createPlaylist", 1);
        if (method == null) {
            throw new IOException("创建歌单接口准备中：等待 ASMR.ONE 数据接口更新后再试。");
        }
        AsmrApi client = requireRawClient();
        try {
            String playlistId = reflectPlaylistId(method.invoke(client, name.trim()));
            if (!playlistId.isEmpty()) {
                return playlistId;
            }
        } catch (InvocationTargetException error) {
            throw AsmrErrors.asIOException("创建歌单", error.getCause());
        } catch (ReflectiveOperationException | RuntimeException error) {
            throw AsmrErrors.asIOException("创建歌单", error);
        }
        // 服务端只回成功标志时，回查 playlists() 里同名的最新歌单。
        try {
            for (Object playlist : client.playlists(1)) {
                if (playlist == null) {
                    continue;
                }
                String playlistName = reflectString(playlist, "name");
                if (name.trim().equals(playlistName)) {
                    return reflectPlaylistId(playlist);
                }
            }
        } catch (RuntimeException ignored) {
            // 回查失败不影响“创建成功”的结论。
        }
        return "";
    }

    /** 从 AsmrPlaylist record 提取 id/playlistId（task-20 未就绪时返回空串）。 */
    private static String reflectPlaylistId(Object playlist) {
        if (playlist == null) {
            return "";
        }
        String id = reflectString(playlist, "id");
        if (!id.isEmpty()) {
            return id;
        }
        id = reflectString(playlist, "playlistId");
        if (!id.isEmpty()) {
            return id;
        }
        try {
            Method getId = playlist.getClass().getMethod("getId");
            Object value = getId.invoke(playlist);
            return value instanceof String text ? text : "";
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return "";
        }
    }

    /** 按社团 id 浏览作品接口是否可用（task-20：circleWorks）。 */
    public boolean supportsCircleWorks() {
        return findRawApiMethod("circleWorks", 2) != null || findRawApiMethod("circleWorks", 3) != null;
    }

    /** 按社团 id 浏览作品；接口未就绪时抛中文 IOException。 */
    public List<AsmrWork> circleWorks(long circleId, int page) throws IOException {
        return invokeWorksMethod("circleWorks", new Object[]{circleId, page}, circleId, page);
    }

    /** 按声优 id/名字浏览作品接口是否可用（task-20：vaWorks）。 */
    public boolean supportsVaWorks() {
        return findRawApiMethod("vaWorks", 2) != null || findRawApiMethod("vaWorks", 3) != null;
    }

    /** 按声优 id/名字浏览作品；接口未就绪时抛中文 IOException。 */
    public List<AsmrWork> vaWorks(String vaIdOrName, int page) throws IOException {
        if (vaIdOrName == null || vaIdOrName.trim().isEmpty()) {
            throw new IOException("声优名称为空。");
        }
        return invokeWorksMethod("vaWorks", new Object[]{vaIdOrName.trim(), page}, vaIdOrName, page);
    }

    /** 作品 RJ/sourceId（task-20 字段；未安装新 asmr 包时返回空串）。 */
    public String workSourceId(AsmrWork work) {
        return reflectString(work, "sourceId");
    }

    /** 作品 sourceType（DLSITE 等；未安装返回空串）。 */
    public String workSourceType(AsmrWork work) {
        return reflectString(work, "sourceType");
    }

    /** 作品 circleId（未安装/未知返回 0）。 */
    public long workCircleId(AsmrWork work) {
        if (work == null) {
            return 0L;
        }
        try {
            Method method = work.getClass().getMethod("circleId");
            Object value = method.invoke(work);
            if (value instanceof Number number) {
                return number.longValue();
            }
            if (value instanceof String text) {
                return asLong(text);
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // 旧 asmr 包没有 circleId。
        }
        return 0L;
    }

    private static String reflectString(Object target, String methodName) {
        if (target == null) {
            return "";
        }
        try {
            Method method = target.getClass().getMethod(methodName);
            Object value = method.invoke(target);
            return value instanceof String text ? text : "";
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return "";
        }
    }

    private List<AsmrWork> invokeWorksMethod(String methodName, Object[] twoArgs,
                                             Object first, int page) throws IOException {
        Method method = findRawApiMethod(methodName, 3);
        Object[] args;
        if (method != null) {
            args = new Object[]{first, page, DEFAULT_PAGE_SIZE};
        } else {
            method = findRawApiMethod(methodName, 2);
            if (method == null) {
                throw new IOException("社团/声优作品接口准备中：等待 ASMR.ONE 数据接口更新后再试。");
            }
            args = twoArgs;
        }
        AsmrApi client = requireRawClient();
        try {
            Object result = method.invoke(client, args);
            if (result instanceof AsmrPage<?> pageResult) {
                List<AsmrWork> works = new ArrayList<>();
                for (Object item : pageResult.items()) {
                    if (item instanceof AsmrWork work) {
                        works.add(work);
                    }
                }
                return works;
            }
            if (result instanceof List<?> list) {
                List<AsmrWork> works = new ArrayList<>();
                for (Object item : list) {
                    if (item instanceof AsmrWork work) {
                        works.add(work);
                    }
                }
                return works;
            }
            return List.of();
        } catch (InvocationTargetException error) {
            throw AsmrErrors.asIOException("加载社团/声优作品", error.getCause());
        } catch (ReflectiveOperationException | RuntimeException error) {
            throw AsmrErrors.asIOException("加载社团/声优作品", error);
        }
    }

    /** 在 AsmrApi 上按名字+参数个数找方法（优先精确签名的 public 方法）。 */
    private static Method findRawApiMethod(String name, int parameterCount) {
        try {
            for (Method method : AsmrApi.class.getMethods()) {
                if (method.getName().equals(name)
                        && method.getParameterCount() == parameterCount) {
                    return method;
                }
            }
        } catch (RuntimeException ignored) {
            // 视为扩展未就绪。
        }
        return null;
    }

    /** 列表 API 默认页大小（与 UI 默认 24 一致）。 */
    private static final int DEFAULT_PAGE_SIZE = 24;

}
