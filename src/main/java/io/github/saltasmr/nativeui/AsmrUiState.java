/*
 * Salt ASMR One - native UI integration.
 *
 * Written for Salt ASMR One. The page state / hook lifecycle holder sits between the
 * native UI hooks (Java + Kotlin) and AsmrService, so the Compose page only sees
 * plain Java methods and never touches host internals.
 */
package io.github.saltasmr.nativeui;

import io.github.saltasmr.asmr.AsmrPage;
import io.github.saltasmr.asmr.AsmrWork;
import io.github.saltasmr.asmr.AsmrWorkDetail;
import io.github.saltasmr.plugin.AsmrErrors;
import io.github.saltasmr.plugin.AsmrHistoryStore;
import io.github.saltasmr.plugin.AsmrService;
import com.xuncorp.spw.workshop.api.WorkshopApi;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 原生界面状态与 Hook 生命周期持有者。
 *
 * <p>职责：</p>
 * <ul>
 *   <li>给 Compose 页面提供列表/搜索/热门/详情/封面/播放/账号/收藏/歌单门面，全部是普通 Java 方法；
 *       页面在 {@code Dispatchers.IO} 里调用它们，主线程只更新状态；</li>
 *   <li>记录原生 UI 安装/卸载状态与“可渲染 / 绑定仍在”的拆分判断（v4）；</li>
 *   <li>携带“在页面内登录”的待处理请求（配置页按钮打开页面时自动弹登录框）。</li>
 * </ul>
 *
 * <p>本类不持有网络客户端、不写配置、不打印 token：这些都属于 {@link AsmrService}。</p>
 */
public final class AsmrUiState {

    private final AtomicLong revision = new AtomicLong();
    private final AtomicBoolean loginRequested = new AtomicBoolean();
    /** v5：标题栏“回到当前播放作品”请求的 workId（0 = 无请求）。 */
    private final AtomicLong requestedWork = new AtomicLong();
    private volatile AsmrService service;
    private volatile NativeUi nativeUi;
    private volatile boolean installed;
    private volatile String failure = "none";

    public AsmrUiState(AsmrService service) {
        this.service = service;
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    void attach(NativeUi ui) {
        nativeUi = ui;
        installed = true;
        failure = "none";
        revision.incrementAndGet();
    }

    void detach(NativeUi ui) {
        if (nativeUi == ui) {
            nativeUi = null;
            installed = false;
            revision.incrementAndGet();
        }
    }

    /** 服务关闭时由插件调用：之后所有查询都返回“服务已关闭”。 */
    public void service(AsmrService value) {
        service = value;
        revision.incrementAndGet();
    }

    public AsmrService service() {
        return service;
    }

    public boolean installed() {
        return installed && nativeUi != null && nativeUi.renderable();
    }

    /** 原生页面是否可以渲染（v4 与页面绑定解耦）。 */
    public boolean renderable() {
        NativeUi ui = nativeUi;
        return ui != null && ui.renderable();
    }

    /** 页面 lambda 当前是否仍由本插件持有（被其它插件再次包装时为 false，但不是错误）。 */
    public boolean bindingInstalled() {
        NativeUi ui = nativeUi;
        return ui != null && ui.installed();
    }

    public AsmrUiState failure(String reason) {
        failure = reason == null ? "none" : reason;
        return this;
    }

    public String failure() {
        return failure;
    }

    /** 状态版本号，Compose 页面可轮询它感知登录/安装状态变化。 */
    public long revision() {
        return revision.get();
    }

    public void bumped() {
        revision.incrementAndGet();
    }

    /** 页面内登录请求（配置页“在页面内登录”按钮使用）。 */
    public void requestLogin() {
        loginRequested.set(true);
        revision.incrementAndGet();
    }

    /** 取出并清除一次“打开登录框”的请求。 */
    public boolean consumeLoginRequest() {
        return loginRequested.compareAndSet(true, false);
    }

    /**
     * v5：请求原生页面打开某个作品详情（标题栏图标“回到当前播放作品”使用）。
     * 页面在轮询里消费该请求。
     */
    public void requestWork(long workId) {
        if (workId > 0L) {
            requestedWork.set(workId);
            revision.incrementAndGet();
        }
    }

    /** 取出并清除一次“打开指定作品详情”的请求；无请求返回 0。 */
    public long consumeRequestedWork() {
        return requestedWork.getAndSet(0L);
    }

    /**
     * 当前 Salt 正在播放的媒体如果是本插件曲目，返回反解出的 workId；否则返回 0。
     *
     * <p>v20 优先级（修复本地播放时「返回当前播放」打开上一个在线作品）：</p>
     * <ol>
     *   <li>优先读宿主 {@code WorkshopApi.playback().getCurrentMediaItem()} 的 id 反解
     *       （{@code saltasmr:asmr:&lt;work&gt;:&lt;file&gt;:&lt;nonce&gt;}、{@code saltasmr:local:&lt;work&gt;:&lt;index&gt;}、
     *       旧 {@code asmr:&lt;work&gt;:&lt;file&gt;}），解析到 &gt;0 直接返回；</li>
     *   <li>宿主无当前项/id 解析失败时，若 path 是 {@code saltasmr://media/...} 或本插件最近一次播放
     *       （含本地播放记录 {@link AsmrService#recordLocalPlayback(long)}）有值，则用该值；</li>
     *   <li>最后回退 {@link AsmrService#lastPlayedWorkId()}（宿主接口不可用时的兜底）。</li>
     * </ol>
     */
    public long currentPlaybackWorkId() {
        AsmrService current = service;
        String hostId = null;
        String hostPath = null;
        try {
            Object item = WorkshopApi.playback().getCurrentMediaItem();
            if (item != null) {
                hostId = readPlaybackMember(item, "getId");
                hostPath = readPlaybackMember(item, "getPath");
            }
        } catch (Throwable failure) {
            NativeUiLog.log("return-play: host playback unavailable: " + failure);
        }
        long lastPlayed = current == null ? 0L : current.lastPlayedWorkId();
        boolean lastPlayedLocal = current != null && current.lastPlayedLocal();
        long resolved = resolvePlaybackWorkId(hostId, hostPath, lastPlayed, lastPlayedLocal);
        NativeUiLog.log("return-play: current id=" + hostId
                + " parsed=" + parseAsmrMediaId(hostId)
                + " local=" + (isLocalMediaId(hostId) ? "yes" : "no")
                + " resolved=" + resolved
                + " lastPlayed=" + lastPlayed
                + " lastLocal=" + (lastPlayedLocal ? "yes" : "no"));
        return resolved;
    }

    /**
     * v20：纯解析（无宿主依赖，便于离线单测）：由宿主当前项 + 最近播放记录推出 workId。
     *
     * @param hostMediaId     宿主当前媒体项 id（可空）
     * @param hostMediaPath   宿主当前媒体项 path（可空）
     * @param lastPlayed      本插件最近一次成功播放的 workId（0 = 没有）
     * @param lastPlayedLocal 最近一次播放是否本地（仅语义/日志；优先级不变）
     * @return 解析出的 workId；无则 0
     */
    public static long resolvePlaybackWorkId(
            String hostMediaId,
            String hostMediaPath,
            long lastPlayed,
            boolean lastPlayedLocal) {
        long parsed = parseAsmrMediaId(hostMediaId);
        if (parsed > 0L) {
            return parsed;
        }
        if (hostMediaPath != null
                && hostMediaPath.startsWith("saltasmr://media/")
                && lastPlayed > 0L) {
            return lastPlayed;
        }
        return lastPlayed > 0L ? lastPlayed : 0L;
    }

    /** v20：媒体 id 是否本地（已下载）播放曲目。 */
    public static boolean isLocalMediaId(String id) {
        return id != null && id.startsWith("saltasmr:local:");
    }

    /** v20：记录一次本地（已下载）播放，供宿主接口不可用时「返回当前播放」兜底。 */
    public void recordLocalPlayback(long workId) {
        AsmrService current = service;
        if (current != null) {
            current.recordLocalPlayback(workId);
        }
    }

    // ------------------------------------------------------------------
    // v21：历史浏览门面（页面在 Dispatchers.IO 调用）
    // ------------------------------------------------------------------

    /** v21：历史浏览条目（按 openedAt 倒序；服务未就绪返回空列表）。 */
    public List<AsmrHistoryStore.Entry> historyEntries() {
        AsmrService current = service;
        if (current == null) {
            return List.of();
        }
        try {
            return current.history().list();
        } catch (Throwable failure) {
            NativeUiLog.warn("history: list failed", failure);
            return List.of();
        }
    }

    /** v21：历史浏览保存条数（0=不记录；白名单裁剪，非法回退 20）。 */
    public int historyLimit() {
        AsmrService current = service;
        if (current == null) {
            return AsmrHistoryStore.DEFAULT_LIMIT;
        }
        try {
            return current.historyLimit();
        } catch (Throwable failure) {
            return AsmrHistoryStore.DEFAULT_LIMIT;
        }
    }

    /** v21：记录一次「进入详情」（limit=0 时 store 不写盘、不改已有记录）。 */
    public void recordHistory(long workId, String sourceId, String title, String circleName,
            String coverUrl, String coverPath, boolean local) {
        AsmrService current = service;
        if (current == null || workId <= 0L) {
            return;
        }
        try {
            current.history().record(
                    new AsmrHistoryStore.Entry(workId, sourceId, title, circleName,
                            coverUrl, coverPath, local, System.currentTimeMillis()),
                    current.historyLimit());
        } catch (Throwable failure) {
            NativeUiLog.warn("history: record failed", failure);
        }
    }

    /** v21：清空历史浏览；服务未就绪返回 false。 */
    public boolean clearHistory() {
        AsmrService current = service;
        if (current == null) {
            return false;
        }
        try {
            current.history().clear();
            return true;
        } catch (Throwable failure) {
            NativeUiLog.warn("history: clear failed", failure);
            return false;
        }
    }

    /** v21：删除单条历史（workId + local）；返回是否有删除。 */
    public boolean removeHistory(long workId, boolean local) {
        AsmrService current = service;
        if (current == null || workId <= 0L) {
            return false;
        }
        try {
            return current.history().remove(workId, local);
        } catch (Throwable failure) {
            NativeUiLog.warn("history: remove failed", failure);
            return false;
        }
    }

    /** 从插件媒体 id 反解 workId；支持 {@code saltasmr:asmr:<work>:<file>:<nonce>} 与旧 {@code asmr:<work>:<file>}。 */
    public static long parseAsmrMediaId(String id) {
        if (id == null || id.isBlank()) {
            return 0L;
        }
        String[] parts = id.split(":");
        // v7: 离线本地播放的媒体 id 形如 saltasmr:local:<workId>:<fileId>
        if (parts.length >= 3 && "saltasmr".equals(parts[0]) && "local".equals(parts[1])) {
            return parsePositiveLong(parts[2]);
        }
        if (parts.length >= 4 && "saltasmr".equals(parts[0]) && "asmr".equals(parts[1])) {
            return parsePositiveLong(parts[2]);
        }
        if (parts.length >= 2 && "asmr".equals(parts[0])) {
            return parsePositiveLong(parts[1]);
        }
        return 0L;
    }

    private static long parsePositiveLong(String text) {
        try {
            long value = Long.parseLong(text.trim());
            return value > 0L ? value : 0L;
        } catch (NumberFormatException | NullPointerException invalid) {
            return 0L;
        }
    }

    private static String readPlaybackMember(Object item, String getter) {
        try {
            Object value = item.getClass().getMethod(getter).invoke(item);
            return value == null ? null : String.valueOf(value);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
    }

    /** v5：当前网络后端的域名描述（供状态栏显示）。 */
    public String domainState() {
        AsmrService current = service;
        return current == null ? "域名：未初始化" : current.domainState();
    }

    public boolean available() {
        AsmrService current = service;
        return current != null && !current.isClosed();
    }

    // ------------------------------------------------------------------
    // 页面数据门面（同步方法；Compose 侧必须在 Dispatchers.IO 调用）
    // ------------------------------------------------------------------

    /** v6：列表页缓存（cache.maxMb 的 20%，30s TTL）。 */
    private final NativeUiCache listCache = new NativeUiCache("list", 13L * 1024L * 1024L);
    /** v6：详情缓存（cache.maxMb 的 20%，120s TTL）。 */
    private final NativeUiCache detailCache = new NativeUiCache("detail", 13L * 1024L * 1024L);

    /** v6：按 cache.maxMb 配置调整列表/详情缓存预算（各占 20%，位图在 NativeUi 占 60%）。 */
    public void configureCache(int maxMb) {
        long total = Math.max(8, Math.min(1024, maxMb)) * 1024L * 1024L;
        listCache.maxBytes((long) (total * 0.20));
        detailCache.maxBytes((long) (total * 0.20));
    }

    /** v6：清空列表/详情缓存。 */
    public void clearCaches() {
        listCache.clear();
        detailCache.clear();
    }

    /** v6：缓存占用描述（诊断日志）。 */
    public String cacheStats() {
        return listCache.describe() + ", " + detailCache.describe();
    }

    /** 缓存命名空间：域名/登录态变化时自然失效。 */
    private String cacheNamespace() {
        return domainState();
    }

    private static long estimatePageBytes(AsmrPage<AsmrWork> page) {
        return page == null ? 0L : Math.max(256L, page.items().size() * 1024L);
    }

    public AsmrPage<AsmrWork> listWorks(int page) throws IOException {
        String key = "list:" + cacheNamespace() + ":" + page + ":" + pageSize();
        Object cached = listCache.get(key);
        if (cached instanceof AsmrPage<?> pageResult) {
            @SuppressWarnings("unchecked")
            AsmrPage<AsmrWork> typed = (AsmrPage<AsmrWork>) pageResult;
            return typed;
        }
        AsmrPage<AsmrWork> result = required().listWorks(page);
        listCache.put(key, result, estimatePageBytes(result), 30_000L);
        return result;
    }

    public AsmrPage<AsmrWork> search(String keyword, int page) throws IOException {
        String key = "search:" + cacheNamespace() + ":" + keyword + ":" + page + ":" + pageSize();
        Object cached = listCache.get(key);
        if (cached instanceof AsmrPage<?> pageResult) {
            @SuppressWarnings("unchecked")
            AsmrPage<AsmrWork> typed = (AsmrPage<AsmrWork>) pageResult;
            return typed;
        }
        AsmrPage<AsmrWork> result = required().search(keyword, page);
        listCache.put(key, result, estimatePageBytes(result), 30_000L);
        return result;
    }

    public AsmrPage<AsmrWork> popular(int page) throws IOException {
        String key = "popular:" + cacheNamespace() + ":" + page + ":" + pageSize();
        Object cached = listCache.get(key);
        if (cached instanceof AsmrPage<?> pageResult) {
            @SuppressWarnings("unchecked")
            AsmrPage<AsmrWork> typed = (AsmrPage<AsmrWork>) pageResult;
            return typed;
        }
        AsmrPage<AsmrWork> result = required().popular(page);
        listCache.put(key, result, estimatePageBytes(result), 30_000L);
        return result;
    }

    public AsmrWorkDetail detail(long workId) throws IOException {
        String key = "detail:" + cacheNamespace() + ":" + workId;
        Object cached = detailCache.get(key);
        if (cached instanceof AsmrWorkDetail typed) {
            return typed;
        }
        AsmrWorkDetail result = required().detail(workId);
        long bytes = result.audioFiles().size() * 512L + result.allFiles().size() * 256L + 1024L;
        detailCache.put(key, result, bytes, 120_000L);
        return result;
    }

    public int pageSize() {
        AsmrService current = service;
        return current == null ? 24 : current.pageSize();
    }

    /** 是否为“热门”默认来源。 */
    public boolean popularDefault() {
        AsmrService current = service;
        return current != null && "popular".equals(current.defaultOrder());
    }

    /** v5：作品详情目录树是否默认收起（配置项 ui.detailFoldersCollapsed）。 */
    public boolean detailFoldersCollapsed() {
        AsmrService current = service;
        return current == null || current.detailFoldersCollapsed();
    }

    /** v5：目录树是否显示全部文件（配置项 ui.showAllFiles）。 */
    public boolean showAllFiles() {
        AsmrService current = service;
        return current == null || current.showAllFiles();
    }

    /**
     * 取封面字节（带服务端缓存与并发去重）；失败返回 {@code null}，页面显示占位。
     *
     * <p>内部会等待 {@link AsmrService#coverAsync(String)} 完成，因此只能在 IO 线程调用。</p>
     */
    public byte[] cover(String url) {
        AsmrService current = service;
        if (current == null || url == null || url.isBlank()) {
            return null;
        }
        try {
            return current.coverAsync(url).get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException | RuntimeException error) {
            return null;
        }
    }

    /**
     * 播放作品：复用 {@link AsmrService#playWorkAsync(AsmrWorkDetail, int)} 的“媒体地址过期自动刷新重试”
     * 语义，不改变播放链路。只能在 IO 线程调用。
     *
     * @return 可展示的中文结果说明
     */
    public String play(AsmrWorkDetail detail, int startIndex) throws IOException {
        AsmrService current = required();
        try {
            return current.playWorkAsync(detail, startIndex).get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("播放被中断，请重试。", interrupted);
        } catch (ExecutionException error) {
            throw new IOException(describe(error), AsmrErrors.unwrap(error));
        }
    }

    // ------------------------------------------------------------------
    // v6 门面：图片/PDF 字节、网格列数、缓存与下载目录
    // ------------------------------------------------------------------

    /** v6：按 URL 取原始字节（图片预览等）；fetchBytes 内部按域名同源策略带鉴权头。 */
    public byte[] fetchBytes(String url) throws IOException {
        if (url == null || url.isBlank()) {
            throw new IOException("文件地址为空。");
        }
        return required().fetchBytes(url);
    }

    /** v6：网格列数；0=自动（按窗口宽度）。 */
    public int gridColumns() {
        AsmrService current = service;
        return current == null ? 0 : current.gridColumns();
    }

    /** v6：缓存上限（MB，0=关闭；磁盘媒体缓存）。 */
    public int cacheMaxMb() {
        AsmrService current = service;
        return current == null ? 1024 : current.cacheMaxMb();
    }

    /** v6：磁盘缓存占用描述（状态栏/诊断）。 */
    public String cacheState() {
        AsmrService current = service;
        return current == null ? "缓存未启动" : current.cacheState(false);
    }

    /** v6：媒体缓存根目录（空串=不可用，调用方回退临时目录）。 */
    public String cacheDirectory() {
        AsmrService current = service;
        return current == null ? "" : current.cacheDirectory();
    }

    /** v6：已记住的下载目录（空=首次下载时弹目录选择框）。 */
    public String downloadDir() {
        AsmrService current = service;
        return current == null ? "" : current.downloadDir();
    }

    /** v6：记住下载目录到配置。 */
    public boolean saveDownloadDir(String dir) {
        AsmrService current = service;
        return current != null && current.saveDownloadDir(dir);
    }

    // ------------------------------------------------------------------
    // v4 收藏 / 歌单 / 搜索筛选门面（接口由 asmr-client task-9 提供，AsmrService 反射接入）
    // ------------------------------------------------------------------

    public boolean favoritesAvailable() {
        AsmrService current = service;
        return current != null && current.supportsFavorites();
    }

    public boolean playlistsAvailable() {
        AsmrService current = service;
        return current != null && current.supportsPlaylists();
    }

    public boolean playlistWorksAvailable() {
        AsmrService current = service;
        return current != null && current.supportsPlaylistWorks();
    }

    public boolean searchFilterAvailable() {
        AsmrService current = service;
        return current != null && current.supportsSearchFilter();
    }

    public String catalogState() {
        AsmrService current = service;
        return current == null ? "service=null" : current.extendedCatalogState();
    }

    public AsmrPage<AsmrWork> reviewWorks(int page) throws IOException {
        return required().reviewWorks(page);
    }

    // ------------------------------------------------------------------
    // v22：收藏 / 歌单作品的排序与仅字幕扩展（task-44）
    // ------------------------------------------------------------------

    /** v23：任意 order/sort 的列表/搜索请求（支持 price / nsfw 排序）。 */
    public AsmrPage<AsmrWork> orderedPage(String keyword, int page, String order, String sort,
                                          boolean subtitleOnly) throws IOException {
        return required().orderedPage(keyword, page, order, sort, subtitleOnly);
    }

    /** v22：收藏接口是否支持排序 / 仅字幕。 */
    public boolean reviewFilterAvailable() {
        AsmrService current = service;
        return current != null && current.supportsReviewFilter();
    }

    /** v22：歌单作品接口是否支持排序 / 仅字幕。 */
    public boolean playlistWorksFilterAvailable() {
        AsmrService current = service;
        return current != null && current.supportsPlaylistWorksFilter();
    }

    /** v22：收藏列表 + 排序 / 仅字幕（旧后端自动回退旧签名）。 */
    public AsmrPage<AsmrWork> reviewWorksFiltered(int page, String order, String sort,
                                                 boolean subtitleOnly) throws IOException {
        return required().reviewWorksFiltered(page, order, sort, subtitleOnly);
    }

    /** v22：歌单内作品 + 排序 / 仅字幕（旧后端自动回退旧签名）。 */
    public AsmrPage<AsmrWork> playlistWorksFiltered(String playlistId, int page,
                                                    String order, String sort,
                                                    boolean subtitleOnly) throws IOException {
        return required().playlistWorksFiltered(playlistId, page, order, sort, subtitleOnly);
    }

    public List<AsmrService.PlaylistSummary> playlists(int page) throws IOException {
        return required().playlistSummaries(page);
    }

    public AsmrPage<AsmrWork> playlistWorks(String playlistId, int page) throws IOException {
        return required().playlistWorks(playlistId, page);
    }

    public AsmrPage<AsmrWork> searchFiltered(String keyword, String order, String sort,
                                            boolean subtitleOnly, int page) throws IOException {
        return required().searchFiltered(keyword, order, sort, subtitleOnly, page);
    }

    // ------------------------------------------------------------------
    // v5 门面：全部文件树 / 收藏标记 / 歌单成员 / 无关键词筛选
    // ------------------------------------------------------------------

    public boolean fileTreeAvailable() {
        AsmrService current = service;
        return current != null && current.supportsFileTree();
    }

    public boolean marksAvailable() {
        AsmrService current = service;
        return current != null && current.supportsMarks();
    }

    /** v25（0.2.8）：取消收藏接口是否就绪。 */
    public boolean favoriteRemovalAvailable() {
        AsmrService current = service;
        return current != null && current.supportsFavoriteRemoval();
    }

    /** v25（0.2.8）：作品音频总时长（秒，未知 0）。 */
    public long workDuration(AsmrWork work) {
        AsmrService current = service;
        if (current == null || work == null) {
            return 0L;
        }
        return current.workDuration(work);
    }

    public boolean playlistMembershipAvailable() {
        AsmrService current = service;
        return current != null && current.supportsPlaylistMembership();
    }

    public boolean browseFilterAvailable() {
        AsmrService current = service;
        return current != null && current.supportsBrowseFilter();
    }

    public String v5CatalogState() {
        AsmrService current = service;
        return current == null ? "service=null" : current.v5CatalogState();
    }

    /** 详情目录树（Java DTO，Kotlin 直接渲染；旧 audio/text 兜底由 AsmrService 处理）。 */
    public AsmrService.FileNode fileTree(AsmrWorkDetail detail) {
        AsmrService current = service;
        return current == null
                ? new AsmrService.FileNode("", "", List.of(), List.of())
                : current.fileTree(detail);
    }

    public List<AsmrService.FileEntry> allFiles(AsmrWorkDetail detail) {
        AsmrService current = service;
        return current == null ? List.of() : current.allFiles(detail);
    }

    /** 无关键词筛选的浏览列表（最新走服务端筛选，热门走客户端排序/过滤）。 */
    public AsmrPage<AsmrWork> browseFiltered(int page, String order, String sort,
                                             boolean subtitleOnly, boolean popular) throws IOException {
        return required().browseFiltered(page, order, sort, subtitleOnly, popular);
    }

    public String markStatus(long workId) throws IOException {
        return required().markStatus(workId);
    }

    public void updateMarkStatus(long workId, String progress) throws IOException {
        required().updateMarkStatus(workId, progress);
    }

    /** v25（0.2.8）：取消收藏。 */
    public void deleteReview(long workId) throws IOException {
        required().deleteReview(workId);
    }

    public void addWorkToPlaylist(String playlistId, long workId) throws IOException {
        required().addWorkToPlaylist(playlistId, workId);
    }

    public void removeWorkFromPlaylist(String playlistId, long workId) throws IOException {
        required().removeWorkFromPlaylist(playlistId, workId);
    }

    public List<AsmrService.Membership> workPlaylistStatus(long workId, int page) throws IOException {
        return required().workPlaylistStatus(workId, page);
    }

    // ------------------------------------------------------------------
    // 账号门面（登录实现见 AsmrService + AsmrApi.login）
    // ------------------------------------------------------------------

    public boolean loggedIn() {
        AsmrService current = service;
        return current != null && current.accountLoggedIn();
    }

    public String accountName() {
        AsmrService current = service;
        return current == null ? "" : current.accountDisplayName();
    }

    public boolean loginAvailable() {
        AsmrService current = service;
        return current != null && current.loginSupported();
    }

    /**
     * 账号密码登录。密码只在本次调用内传到 {@link AsmrService}，不写日志、不回显、
     * 不进入 {@link #toString()}。
     */
    public CompletableFuture<String> login(String name, String password) {
        AsmrService current = service;
        if (current == null) {
            return CompletableFuture.failedFuture(new IOException("ASMR.ONE 服务未就绪，请重新启用插件。"));
        }
        return current.loginAsync(name, password);
    }

    public CompletableFuture<String> logout() {
        AsmrService current = service;
        if (current == null) {
            return CompletableFuture.failedFuture(new IOException("ASMR.ONE 服务未就绪，请重新启用插件。"));
        }
        return current.logoutAsync();
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    public String describe(Throwable failure) {
        return AsmrErrors.describe(failure);
    }

    public String describePlaybackStatus() {
        AsmrService current = service;
        return current == null ? "" : current.playbackStatus();
    }

    private AsmrService required() throws IOException {
        AsmrService current = service;
        if (current == null || current.isClosed()) {
            throw new IOException("ASMR.ONE 服务已关闭，请重新启用插件。");
        }
        return current;
    }

    @Override
    public String toString() {
        // 不输出 token / 密码：这里只有生命周期与可用性。
        return "AsmrUiState{installed=" + installed + ", available=" + available()
                + ", revision=" + revision.get() + ", failure=" + failure + "}";
    }
}
