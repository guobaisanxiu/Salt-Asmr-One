package io.github.saltasmr.asmr;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import javax.net.ssl.SSLException;

/**
 * ASMR.ONE 公开 API 客户端（{@code https://api.asmr.one/api}）。
 *
 * <p>实现约束：</p>
 * <ul>
 *   <li>只用 JDK 自带网络与自带的最小 JSON 解析器，不引入第三方依赖；</li>
 *   <li>所有请求显式设置 User-Agent，可选携带 {@code Authorization: Bearer <token>}；</li>
 *   <li>不打印 token / Cookie / 密码等凭据；{@link #getToken()} 只返回脱敏值，
 *       原始 token 仅通过显式登录结果 {@link AsmrAuth#token()} 交给插件侧持久化；</li>
 *   <li>可在任意线程调用；实例内部串行化连接池无关，关闭后拒绝新请求；</li>
 *   <li>代理解析是确定性的：显式覆盖 &gt; systemProxy（ProxySelector，再退 Windows
 *       注册表 Internet Settings）&gt; 直连，不依赖 JVM 是否带
 *       {@code -Djava.net.useSystemProxies=true}。</li>
 * </ul>
 *
 * <p>线程模型：实例无共享可变连接，多个线程可以并发调用；token 使用 volatile 发布，
 * 作品元数据缓存使用有界 LRU + 锁保护。一个实例对应一个 API 根，关闭后再调用任何网络
 * 方法都会抛 {@link AsmrException}。</p>
 */
public final class AsmrApi implements AutoCloseable {

    /** 默认 API 根地址。 */
    public static final String DEFAULT_BASE_URL = "https://api.asmr.one/api";

    /** 显式 User-Agent，服务端据此识别客户端，不携带任何隐私信息。 */
    public static final String USER_AGENT = "SaltAsmrOne/1.0 (Windows)";

    private static final int DEFAULT_TIMEOUT_MS = 15_000;
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_REDIRECTS = 5;

    /** 列表 / 详情 JSON 的体积上限（字节）。 */
    private static final int JSON_LIMIT = AsmrJson.DEFAULT_LIMITS.maxBytes();

    /** 封面等二进制资源上限（32 MiB），防止异常响应把内存撑爆。 */
    private static final int BINARY_LIMIT = 32 * 1024 * 1024;

    /** 错误响应体最多读取并解析这么多字节。 */
    private static final int ERROR_BODY_LIMIT = 4 * 1024;

    /** tracks 目录树最大递归深度（服务端实测不超过 4 层，这里留足余量）。 */
    private static final int MAX_TRACK_DEPTH = 12;

    private static final int WORK_CACHE_SIZE = 512;
    private static final int MAX_ERROR_DETAIL = 200;

    /** 服务端 UUID 形态（歌单 id / 声优 id）；用于选择对应浏览端点。 */
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    /** 系统保留歌单名前缀（LIKED / MARKED），不允许创建/删除。 */
    public static final String SYSTEM_PLAYLIST_PREFIX = "__SYS_PLAYLIST_";

    /** detail 请求在当前域的最大尝试次数：首发 + 2 次瞬态重试。 */
    private static final int DETAIL_MAX_ATTEMPTS = 3;

    /** detail 重试间隔（对应第 1、2 次重试）。 */
    private static final long[] DETAIL_RETRY_DELAYS_MS = {300L, 800L};

    /** fetchBytes 瞬态错误重试 1 次前的短 backoff。 */
    private static final long FETCH_BYTES_RETRY_DELAY_MS = 250L;

    /** 公共 JSON 请求层（列表/收藏/歌单等 GET）瞬态失败重试间隔：最多重试 1 次。 */
    private static final long JSON_RETRY_DELAY_MS = 300L;

    /** Windows 系统代理设置的注册表位置（HKCU 下 Internet Settings）。 */
    private static final String WINDOWS_INTERNET_SETTINGS_KEY =
            "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings";

    /** Windows 注册表代理查询的超时（毫秒）：reg.exe 正常远快于此。 */
    private static final int REG_QUERY_TIMEOUT_MS = 1_500;

    /** 系统代理解析结果缓存时长（纳秒）：避免每次请求都启动 reg.exe。 */
    private static final long PROXY_CONFIG_TTL_NANOS = 60_000_000_000L;

    /** reg.exe 输出上限（字节），防止异常输出失控。 */
    private static final int REG_OUTPUT_LIMIT = 64 * 1024;

    /** 默认多域名探测顺序：asmr.one → asmr-100 → asmr-200 → asmr-300。 */
    private static final List<String> DEFAULT_API_BASES = List.of(
            "https://api.asmr.one/api",
            "https://api.asmr-100.com/api",
            "https://api.asmr-200.com/api",
            "https://api.asmr-300.com/api");

    /** 域名探测成功后的缓存时长（10 分钟）。 */
    private static final long DOMAIN_PROBE_TTL_NANOS = 10 * 60_000_000_000L;

    /** 四个域全部不可达时的重试间隔（60 秒）。 */
    private static final long DOMAIN_PROBE_FAILURE_TTL_NANOS = 60_000_000_000L;

    /** 域名探测使用的短超时（上限，实际取 min(timeoutMs, 该值)）。 */
    private static final int DOMAIN_PROBE_TIMEOUT_MS = 4_000;

    /** 域名探测响应体读取上限（只关心是否 HTTP 2xx）。 */
    private static final int DOMAIN_PROBE_BODY_LIMIT = 64 * 1024;

    /** 收藏/标记（review）允许的 progress 值，顺序与官方网页一致。 */
    public static final List<String> MARK_PROGRESSES =
            List.of("marked", "listening", "listened", "replay", "postponed");

    private static final Set<String> AUDIO_EXTENSIONS =
            Set.of("wav", "mp3", "flac", "m4a", "aac", "ogg", "opus", "wma");

    /** 图片扩展名（tracks 里 type=other 的图片也归为 image）。 */
    private static final Set<String> IMAGE_EXTENSIONS =
            Set.of("png", "jpg", "jpeg", "webp", "gif", "bmp");

    /** 文本扩展名（未知 type 时据此归为 text）。 */
    private static final Set<String> TEXT_EXTENSIONS =
            Set.of("vtt", "lrc", "txt", "ass", "srt");

    /** PDF 扩展名（服务端 type 通常是 other）。 */
    private static final Set<String> PDF_EXTENSIONS = Set.of("pdf");

    /**
     * 当前 API 端点（base URL + host + 有效端口）。多域名切换时会整体替换；token 只发给
     * 与当前 endpoint 同源的请求。
     */
    private record ApiEndpoint(String baseUrl, String host, int port) {
    }

    private volatile ApiEndpoint endpoint;
    private volatile boolean autoDomain;
    private volatile List<ApiEndpoint> domainCandidates;
    /** 下一次允许探测域名的时刻（System.nanoTime）；未到则直接使用当前 endpoint。 */
    private volatile long domainProbeExpiresAtNanos;
    private final Object domainLock = new Object();

    private final boolean systemProxy;
    private final int timeoutMs;

    /** 有界 LRU：详情接口只返回 tracks，作品元数据复用列表里见过的快照。 */
    private final Map<Long, AsmrWork> workCache = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, AsmrWork> eldest) {
            return size() > WORK_CACHE_SIZE;
        }
    };

    private volatile String token;
    private volatile boolean closed;

    /** 可选诊断输出（如插件 logger）；消息只含 attempts/域名，不含 token、URL、请求体。 */
    private volatile Consumer<String> diagnosticSink;
    /** 最近一次 detail 的诊断串：{@code detail attempts=N domain=... fallback=...}。 */
    private volatile String lastDetailDiagnostics = "";

    /** 显式代理覆盖（host:port）；非 null 时优先级最高，覆盖 systemProxy 设置。 */
    private volatile Proxy proxyOverride;

    /** Windows 注册表输出的静态缓存（跨实例共享，避免每次请求都启动 reg.exe）。 */
    private static final Object SYSTEM_PROXY_CACHE_LOCK = new Object();
    private static volatile SystemProxyRegCache systemProxyRegCache;

    /** 注册表输出缓存条目：加载时刻 + 原始输出（{@code null} 表示读取失败/非 Windows）。 */
    private record SystemProxyRegCache(long loadedAtNanos, String regOutput) {
    }

    /**
     * @param baseUrl      API 根地址，末尾不带斜杠；为 null/空白/默认地址时启用多域名自动探测
     * @param token        可选登录 token（Bearer），可为 null
     * @param systemProxy  为 true 时按「ProxySelector → Windows 注册表系统代理」解析；
     *                     为 false 且未调用 {@link #setProxyOverride(String)} 时直连
     * @param timeoutMs    单次请求超时（毫秒）
     */
    public AsmrApi(String baseUrl, String token, boolean systemProxy, int timeoutMs) {
        String raw = normalizeBaseUrl(baseUrl == null || baseUrl.isBlank() ? DEFAULT_BASE_URL : baseUrl);
        this.endpoint = toEndpoint(raw);
        this.token = normalizeToken(token);
        this.systemProxy = systemProxy;
        this.timeoutMs = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
        if (DEFAULT_BASE_URL.equals(raw)) {
            this.autoDomain = true;
            this.domainCandidates = defaultEndpoints();
            this.domainProbeExpiresAtNanos = 0L;
        } else {
            this.autoDomain = false;
            this.domainCandidates = List.of(this.endpoint);
        }
    }

    /**
     * 设置 API 域名（v5 多域名支持）。
     *
     * <p>支持三种形式：</p>
     * <ul>
     *   <li>{@code "auto"}、null、空白：启用自动探测（asmr.one → asmr-100 → asmr-200 →
     *       asmr-300，缓存 10 分钟，请求失败自动切下一个）；</li>
     *   <li>域名，如 {@code "asmr-200.com"}：固定为 {@code https://api.asmr-200.com/api}；</li>
     *   <li>完整 base URL，如 {@code "https://api.asmr-200.com/api"}：固定使用该地址。</li>
     * </ul>
     * 切换域名不会清空 token；之后请求的 token 只发给新的当前域。封面/媒体 URL 始终按服务端
     * 返回值原样使用，不做 host 改写。
     */
    public void setDomain(String domain) {
        if (isBlank(domain) || "auto".equalsIgnoreCase(domain.trim())) {
            List<ApiEndpoint> defaults = defaultEndpoints();
            synchronized (domainLock) {
                endpoint = defaults.get(0);
                autoDomain = true;
                domainCandidates = defaults;
                domainProbeExpiresAtNanos = 0L;
            }
            return;
        }
        ApiEndpoint fixed = endpointFromDomain(domain.trim());
        synchronized (domainLock) {
            endpoint = fixed;
            autoDomain = false;
            domainCandidates = List.of(fixed);
            domainProbeExpiresAtNanos = 0L;
        }
    }

    /**
     * 直接设置 API 根地址（末尾可带/不带斜杠）。空值等于 {@code setDomain("auto")}；
     * 除默认地址外均视为固定地址（不做自动探测）。
     */
    public void setBaseUrl(String baseUrl) {
        if (isBlank(baseUrl)) {
            setDomain("auto");
            return;
        }
        String raw = normalizeBaseUrl(baseUrl);
        ApiEndpoint fixed = toEndpoint(raw);
        synchronized (domainLock) {
            endpoint = fixed;
            autoDomain = false;
            domainCandidates = List.of(fixed);
            domainProbeExpiresAtNanos = 0L;
        }
    }

    /**
     * 自定义自动探测候选列表（每个元素是 API 根地址，如 {@code https://api.asmr.one/api}），
     * 并启用自动探测。主要用于私有镜像 / 离线测试。
     */
    public void setDomainCandidates(List<String> baseUrls) {
        if (baseUrls == null || baseUrls.isEmpty()) {
            setDomain("auto");
            return;
        }
        List<ApiEndpoint> candidates = new ArrayList<>(baseUrls.size());
        for (String baseUrl : baseUrls) {
            if (isBlank(baseUrl)) continue;
            candidates.add(toEndpoint(normalizeBaseUrl(baseUrl)));
        }
        if (candidates.isEmpty()) {
            setDomain("auto");
            return;
        }
        synchronized (domainLock) {
            domainCandidates = List.copyOf(candidates);
            autoDomain = true;
            endpoint = candidates.get(0);
            domainProbeExpiresAtNanos = 0L;
        }
    }

    /** 当前使用的域名（默认多域时为 {@code asmr.one} 等；自定义地址时为 host[:port]）。 */
    public String currentDomain() {
        String host = endpoint.host();
        if (host.startsWith("api.")) host = host.substring("api.".length());
        int port = endpoint.port();
        boolean defaultPort = ("https".equalsIgnoreCase(schemeOf(endpoint.baseUrl())) && port == 443)
                || ("http".equalsIgnoreCase(schemeOf(endpoint.baseUrl())) && port == 80);
        return defaultPort ? host : host + ":" + port;
    }

    /** 当前实际使用的 API 根地址（诊断/日志用，不含 token）。 */
    public String currentBaseUrl() {
        return endpoint.baseUrl();
    }

    /** 是否处于自动域名探测模式。 */
    public boolean isAutoDomain() {
        return autoDomain;
    }

    private List<ApiEndpoint> defaultEndpoints() {
        List<ApiEndpoint> endpoints = new ArrayList<>(DEFAULT_API_BASES.size());
        for (String base : DEFAULT_API_BASES) {
            endpoints.add(toEndpoint(base));
        }
        return List.copyOf(endpoints);
    }

    private static ApiEndpoint endpointFromDomain(String value) {
        if (value.contains("://")) {
            return toEndpoint(normalizeBaseUrl(value));
        }
        String host = value.trim();
        while (host.endsWith("/")) host = host.substring(0, host.length() - 1);
        if (host.startsWith("api.")) {
            return toEndpoint(normalizeBaseUrl("https://" + host + "/api"));
        }
        return toEndpoint(normalizeBaseUrl("https://api." + host + "/api"));
    }

    private static ApiEndpoint toEndpoint(String baseUrl) {
        String raw = normalizeBaseUrl(baseUrl);
        URI uri;
        try {
            uri = URI.create(raw);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("API 根地址无效: " + raw, e);
        }
        if (uri.getHost() == null) {
            throw new IllegalArgumentException("API 根地址必须是 http(s) 绝对地址: " + raw);
        }
        return new ApiEndpoint(raw, uri.getHost().toLowerCase(Locale.ROOT), effectivePort(uri));
    }

    private static String normalizeBaseUrl(String baseUrl) {
        String raw = baseUrl == null ? DEFAULT_BASE_URL : baseUrl.trim();
        if (raw.isEmpty()) raw = DEFAULT_BASE_URL;
        while (raw.endsWith("/")) raw = raw.substring(0, raw.length() - 1);
        String scheme = schemeOf(raw);
        if (scheme == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("API 根地址必须是 http(s) 绝对地址: " + raw);
        }
        return raw;
    }

    private static String schemeOf(String url) {
        try {
            return URI.create(url).getScheme();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * 作品列表（最新 / 按发布或入库排序）。
     *
     * @param page     从 1 开始
     * @param pageSize 期望每页数量
     * @param order    例如 {@code create_date}
     * @param sort     例如 {@code desc}
     */
    public AsmrPage<AsmrWork> works(int page, int pageSize, String order, String sort) throws IOException {
        ensureOpen();
        int safePage = Math.max(1, page);
        int safeSize = clampPageSize(pageSize);
        String safeOrder = isBlank(order) ? "create_date" : order.trim();
        String safeSort = isBlank(sort) ? "desc" : sort.trim();
        String path = "/works?page=" + safePage
                + "&pageSize=" + safeSize
                + "&subtitle=0&order=" + percentEncode(safeOrder)
                + "&sort=" + percentEncode(safeSort);
        return parseWorksResponse(executeJson(path), safePage, safeSize, "作品列表");
    }

    /**
     * 无关键词的作品列表 + 筛选（服务端生效：order/sort/subtitle 均实测有效）。
     *
     * <p>与 {@code search} 不同，本方法不需要关键词，用于「最新」等目录页的服务端排序 /
     * 仅字幕过滤。实测 {@code /works?subtitle=1} 可把 totalCount 从 62978 缩小到 8059。</p>
     *
     * @param filter 筛选条件；{@code null} 等价于 {@link SearchFilter#DEFAULT}
     */
    public AsmrPage<AsmrWork> works(int page, int pageSize, SearchFilter filter) throws IOException {
        ensureOpen();
        int safePage = Math.max(1, page);
        int safeSize = clampPageSize(pageSize);
        SearchFilter safeFilter = filter == null ? SearchFilter.DEFAULT : filter;
        String path = "/works?page=" + safePage
                + "&pageSize=" + safeSize
                + "&subtitle=" + (safeFilter.subtitleOnly() ? 1 : 0)
                + "&order=" + percentEncode(safeFilter.order())
                + "&sort=" + percentEncode(safeFilter.sort());
        return parseWorksResponse(executeJson(path), safePage, safeSize, "作品列表");
    }

    /**
     * 按社团浏览作品（v8）：{@code GET /circles/{circleId}/works?page=&pageSize=&subtitle=0&order=create_date&sort=desc}。
     *
     * <p>实测（2026-12-06，匿名）：该端点 200 且<b>真过滤</b>——社团 1005704 的
     * totalCount=175、每页所有作品 graph circle_id 一致；而 {@code /works?circle_id=}
     * 是静默忽略（totalCount 仍 62978）。响应结构与 {@code /works} 相同。</p>
     *
     * @param circleId 社团数字 id（来自 {@link AsmrWork#circleId()}）
     */
    public AsmrPage<AsmrWork> circleWorks(long circleId, int page, int pageSize) throws IOException {
        ensureOpen();
        if (circleId <= 0) throw new IllegalArgumentException("无效的社团 ID: " + circleId);
        int safePage = Math.max(1, page);
        int safeSize = clampPageSize(pageSize);
        String path = "/circles/" + circleId + "/works?page=" + safePage
                + "&pageSize=" + safeSize + "&subtitle=0&order=create_date&sort=desc";
        return parseWorksResponse(executeJson(path), safePage, safeSize, "社团作品");
    }

    /**
     * 按声优浏览作品（v8）。
     *
     * <p>参数是 UUID（{@link AsmrVa#id()}，来自作品 {@code vas[].id}）时走
     * {@code GET /vas/{uuid}/works}：实测匿名 200、真过滤（声优 2072e5eb… 的 totalCount=372，
     * 每页作品 vas 均含该 UUID），响应结构与 {@code /works} 相同。</p>
     *
     * <p>其它值按<b>名字模糊搜索</b>退回 {@link #search(String, int, int)}（{@code /search/{name}}）：
     * 服务端会把声优名当关键词匹配，可能同时命中标题/社团名，无法保证只返回该声优作品；
     * 需要精确时请先用 {@link AsmrWork#voiceActors()} 拿 UUID。</p>
     */
    public AsmrPage<AsmrWork> vaWorks(String vaIdOrName, int page, int pageSize) throws IOException {
        ensureOpen();
        String key = vaIdOrName == null ? "" : vaIdOrName.trim();
        if (key.isEmpty()) throw new IllegalArgumentException("声优 id/名字不能为空");
        int safePage = Math.max(1, page);
        int safeSize = clampPageSize(pageSize);
        if (UUID_PATTERN.matcher(key).matches()) {
            String path = "/vas/" + key + "/works?page=" + safePage
                    + "&pageSize=" + safeSize + "&subtitle=0&order=create_date&sort=desc";
            return parseWorksResponse(executeJson(path), safePage, safeSize, "声优作品");
        }
        return search(key, SearchFilter.DEFAULT, safePage, safeSize);
    }

    /**
     * 关键词搜索（默认筛选：入库时间倒序、不含字幕过滤）。
     *
     * <p>等价于 {@code search(keyword, SearchFilter.DEFAULT, page, pageSize)}。</p>
     */
    public AsmrPage<AsmrWork> search(String keyword, int page, int pageSize) throws IOException {
        return search(keyword, SearchFilter.DEFAULT, page, pageSize);
    }

    /**
     * 带筛选的关键词搜索。
     *
     * <p>端点：{@code GET /search/{urlencode(keyword)}?page=&pageSize=&order=&sort=&subtitle=&includeTranslationWorks=true}。
     * 实测（2026-12-06，匿名）服务端接受 {@code order=create_date|release|dl_count|rate_average_2dp}、
     * {@code sort=asc|desc}、{@code subtitle=0|1}；非法 order/sort 返回 400。</p>
     *
     * @param filter 筛选条件；{@code null} 等价于 {@link SearchFilter#DEFAULT}
     */
    public AsmrPage<AsmrWork> search(String keyword, SearchFilter filter, int page, int pageSize) throws IOException {
        ensureOpen();
        int safePage = Math.max(1, page);
        int safeSize = clampPageSize(pageSize);
        SearchFilter safeFilter = filter == null ? SearchFilter.DEFAULT : filter;
        String trimmed = keyword == null ? "" : keyword.trim();
        if (trimmed.isEmpty()) {
            // 搜索框为空的常见情况：不发请求，直接返回空页（totalCount 未知）。
            return new AsmrPage<>(List.of(), safePage, safeSize, -1);
        }
        String path = "/search/" + percentEncode(trimmed)
                + "?page=" + safePage
                + "&pageSize=" + safeSize
                + "&order=" + percentEncode(safeFilter.order())
                + "&sort=" + percentEncode(safeFilter.sort())
                + "&subtitle=" + (safeFilter.subtitleOnly() ? 1 : 0)
                + "&includeTranslationWorks=true";
        return parseWorksResponse(executeJson(path), safePage, safeSize, "搜索结果");
    }

    /** 热门作品。 */
    public AsmrPage<AsmrWork> popular(int page, int pageSize) throws IOException {
        ensureOpen();
        int safePage = Math.max(1, page);
        int safeSize = clampPageSize(pageSize);
        // keyword 固定为一个空格：与官方客户端一致，匿名也可用。
        String body = "{\"keyword\":\" \",\"page\":" + safePage
                + ",\"pageSize\":" + safeSize
                + ",\"subtitle\":0,\"localSubtitledWorks\":[],\"withPlaylistStatus\":[]}";
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        byte[] response = executeApi("/recommender/popular", "POST", payload, true, JSON_LIMIT);
        return parseWorksResponse(response, safePage, safeSize, "热门列表");
    }

    /**
     * 收藏（review）列表：{@code GET /review?page=&pageSize=&order=updated_at&sort=desc}。
     *
     * <p>需要登录 token（匿名实测 401）。401/403 会转换成中文“需要登录”的
     * {@link AsmrException}，并保留状态码。</p>
     *
     * <p>等价于 {@code review(page, pageSize, null, null, false)}（默认 updated_at desc、不筛选字幕）。</p>
     */
    public AsmrPage<AsmrWork> review(int page, int pageSize) throws IOException {
        return review(page, pageSize, null, null, false);
    }

    /**
     * 收藏（review）列表 + 排序 / 仅字幕筛选（v22）。
     *
     * <p>端点不变：{@code GET /review?page=&pageSize=&order=&sort=[&subtitle=1]}。</p>
     * <ul>
     *   <li>{@code order} 空白 → {@code updated_at}；{@code sort} 空白 → {@code desc}；</li>
     *   <li>{@code subtitleOnly=true} → 附加 {@code subtitle=1}；{@code false} 不发送
     *       {@code subtitle}（保持旧请求形状，服务端默认返回全部）；</li>
     *   <li>参数均做 URL 编码；分页字段由 {@link #parseWorksResponse} 统一解析
     *       （{@code pagination.currentPage/pageSize/totalCount}，totalCount 缺失为 -1）。</li>
     * </ul>
     * 需要登录 token（匿名实测 401）。
     */
    public AsmrPage<AsmrWork> review(int page, int pageSize, String order, String sort, boolean subtitleOnly)
            throws IOException {
        ensureOpen();
        int safePage = Math.max(1, page);
        int safeSize = clampPageSize(pageSize);
        String safeOrder = isBlank(order) ? "updated_at" : order.trim();
        String safeSort = isBlank(sort) ? "desc" : sort.trim();
        StringBuilder path = new StringBuilder("/review?page=").append(safePage)
                .append("&pageSize=").append(safeSize)
                .append("&order=").append(percentEncode(safeOrder))
                .append("&sort=").append(percentEncode(safeSort));
        if (subtitleOnly) path.append("&subtitle=1");
        return parseWorksResponse(executeLoginRequired(path.toString(), "GET", null, "收藏列表"),
                safePage, safeSize, "收藏列表");
    }

    /**
     * 我的歌单：{@code GET /playlist/get-playlists?page=}。
     *
     * <p>返回当前页的歌单快照列表（服务端响应还带 pagination，本方法按约定只返回列表；
     * 首页通常只有一页）。需要登录 token（匿名实测 401）。</p>
     */
    public List<AsmrPlaylist> playlists(int page) throws IOException {
        ensureOpen();
        int safePage = Math.max(1, page);
        String path = "/playlist/get-playlists?page=" + safePage;
        byte[] response = executeLoginRequired(path, "GET", null, "歌单列表");
        Object parsed = parseJson(response, "歌单列表");
        List<Object> rawPlaylists = null;
        Map<String, Object> root = AsmrJson.object(parsed);
        if (root != null) {
            rawPlaylists = AsmrJson.array(root.get("playlists"));
        } else {
            // 容错：个别部署可能直接返回数组。
            rawPlaylists = AsmrJson.array(parsed);
        }
        if (rawPlaylists == null) return List.of();
        List<AsmrPlaylist> items = new ArrayList<>(rawPlaylists.size());
        for (Object raw : rawPlaylists) {
            Map<String, Object> map = AsmrJson.object(raw);
            if (map == null) continue;
            AsmrPlaylist playlist = parsePlaylist(map);
            if (!playlist.id().isEmpty()) items.add(playlist);
        }
        return List.copyOf(items);
    }

    /**
     * 歌单内作品：{@code GET /playlist/get-playlist-works?id=<uuid>&page=&pageSize=}。
     *
     * <p><b>歌单 ID 是服务端 UUID 字符串</b>（实测：{@code id=1} 等非 UUID 返回 400
     * {@code id: Invalid value}；合法 UUID 匿名返回 401，错误 token 返回 401
     * {@code jwt malformed}）。因此这里用 {@code String} 而不是数字。</p>
     *
     * <p>等价于 {@code playlistWorks(playlistId, page, pageSize, null, null, false)}（不附加额外参数）。</p>
     *
     * <p>需要登录 token；401/403 会转换成中文“需要登录”的 {@link AsmrException}。</p>
     */
    public AsmrPage<AsmrWork> playlistWorks(String playlistId, int page, int pageSize) throws IOException {
        return playlistWorks(playlistId, page, pageSize, null, null, false);
    }

    /**
     * 歌单内作品 + 可选排序 / 仅字幕（v22）：路径不变，按需附加 query：
     * {@code &order=&sort=&subtitle=1}。
     *
     * <p>由于匿名访问该端点只得到 401，无法实测服务端是否接受/生效 order/sort/subtitle，
     * 因此这里<b>不注入默认值</b>：{@code order}/{@code sort} 空白就不发送（走服务端默认），
     * {@code subtitleOnly=false} 也不发送 subtitle；需要时由调用方显式传入所需参数。
     * 若服务端忽略这些参数，UI 需在客户端做排序/字幕过滤兜底。</p>
     *
     * <p>分页字段由 {@link #parseWorksResponse} 统一解析（totalCount 缺失为 -1，不会用当页条数冒充）。</p>
     */
    public AsmrPage<AsmrWork> playlistWorks(String playlistId, int page, int pageSize,
                                            String order, String sort, boolean subtitleOnly) throws IOException {
        ensureOpen();
        String id = playlistId == null ? "" : playlistId.trim();
        if (id.isEmpty()) {
            throw new AsmrException("歌单 ID 为空（歌单 ID 是服务端 UUID 字符串）", -1);
        }
        int safePage = Math.max(1, page);
        int safeSize = clampPageSize(pageSize);
        StringBuilder path = new StringBuilder("/playlist/get-playlist-works?id=").append(percentEncode(id))
                .append("&page=").append(safePage)
                .append("&pageSize=").append(safeSize);
        if (!isBlank(order)) path.append("&order=").append(percentEncode(order.trim()));
        if (!isBlank(sort)) path.append("&sort=").append(percentEncode(sort.trim()));
        if (subtitleOnly) path.append("&subtitle=1");
        return parseWorksResponse(executeLoginRequired(path.toString(), "GET", null, "歌单作品"),
                safePage, safeSize, "歌单作品");
    }

    /**
     * 创建歌单（v8）：{@code POST /playlist/create-playlist}。
     *
     * <p>请求体对齐官方 Web 前端（2026-12-06 从其 JS bundle 实测得到字段）：
     * {@code {"name":..,"privacy":0,"locale":"","description":"","works":[]}}；
     * privacy 常量：0=私享、1=不公开（知道链接可见）、2=公开。本方法固定 0（默认最安全）。
     * 需要登录 token：匿名/错误 token 实测均 401（说明端点存在，但匿名无法验证真实创建）。</p>
     *
     * <p>服务端创建成功的响应体未能在匿名态确认（官方 Web 忽略响应体、只重拉歌单列表）。
     * 因此实现先尝试解析响应里的歌单对象或 {@code id}，解析不到再 {@code playlists(1)}
     * 按名称回查；仍找不到则抛 {@link AsmrException}。返回值至少保证 {@code name()} 正确、
     * 解析不到 id 时直接报错而不是返回假 id。</p>
     *
     * @param name 歌单名（1..100 字符；不能以系统保留前缀 {@value #SYSTEM_PLAYLIST_PREFIX} 开头）
     * @throws IllegalArgumentException 名称为空/过长/系统保留
     * @throws AsmrException 未登录（401/403 中文「需要登录」）或创建后无法解析歌单 ID
     */
    public AsmrPlaylist createPlaylist(String name) throws IOException {
        ensureOpen();
        String safeName = name == null ? "" : name.trim();
        if (safeName.isEmpty()) throw new IllegalArgumentException("歌单名称不能为空");
        if (safeName.length() > 100) throw new IllegalArgumentException("歌单名称过长（最多 100 字符）");
        if (safeName.startsWith(SYSTEM_PLAYLIST_PREFIX)) {
            throw new IllegalArgumentException("不能创建系统保留歌单（" + SYSTEM_PLAYLIST_PREFIX + "）");
        }
        String body = "{\"name\":" + jsonString(safeName)
                + ",\"privacy\":0,\"locale\":\"\",\"description\":\"\",\"works\":[]}";
        byte[] response = executeLoginRequired("/playlist/create-playlist", "POST",
                body.getBytes(StandardCharsets.UTF_8), "创建歌单");
        AsmrPlaylist created = parseCreatedPlaylist(response, safeName);
        if (created != null) return created;
        // 服务端可能只返回 {"result":true}：按名称回查（官方 Web 同样重拉列表）。
        for (AsmrPlaylist playlist : playlists(1)) {
            if (playlist.name().equals(safeName)) return playlist;
        }
        throw new AsmrException("创建歌单成功，但服务端未返回歌单 ID 且列表回查不到「" + safeName + "」", -1);
    }

    /** 解析创建歌单响应：兼容 {@code {playlist:{...}}} / 平铺歌单对象 / 仅 {@code id}。 */
    private AsmrPlaylist parseCreatedPlaylist(byte[] response, String fallbackName) throws IOException {
        Object parsed;
        try {
            parsed = AsmrJson.parse(response);
        } catch (IOException e) {
            return null;
        }
        Map<String, Object> root = AsmrJson.object(parsed);
        if (root == null) return null;
        Map<String, Object> candidate = root;
        Map<String, Object> nested = AsmrJson.object(root.get("playlist"));
        if (nested != null) candidate = nested;
        AsmrPlaylist playlist = parsePlaylist(candidate);
        if (!playlist.id().isEmpty()) {
            return playlist.name().isEmpty()
                    ? new AsmrPlaylist(playlist.id(), fallbackName, playlist.workCount(),
                            playlist.mainCoverUrl(), playlist.description(), playlist.updatedAt(),
                            playlist.userName())
                    : playlist;
        }
        String id = AsmrJson.firstString(root, "id");
        if (isBlank(id) && nested != null) id = AsmrJson.firstString(nested, "id");
        if (isBlank(id)) return null;
        return new AsmrPlaylist(id.trim(), fallbackName, 0L, "", "", "", "");
    }

    // ------------------------------------------------------------------
    // 收藏 / 标记 / 歌单操作（均需登录；401 → 中文「需要登录」）
    // ------------------------------------------------------------------

    /**
     * 设置/更新作品标记：{@code PUT /review}，body
     * {@code {"work_id":<int>,"progress":"marked|listening|listened|replay|postponed"}}。
     *
     * @param progress 标记状态，必须属于 {@link #MARK_PROGRESSES}（大小写不敏感，存储前归一为小写）
     * @throws IllegalArgumentException progress 不在白名单 / workId 非法
     * @throws AsmrException 未登录（401/403，中文「需要登录」）或服务端错误
     */
    public void updateMarkStatus(long workId, String progress) throws IOException {
        ensureOpen();
        if (workId <= 0) throw new IllegalArgumentException("无效的作品 ID: " + workId);
        String safeProgress = normalizeMarkProgress(progress);
        String body = "{\"work_id\":" + workId + ",\"progress\":\"" + safeProgress + "\"}";
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        executeLoginRequired("/review", "PUT", payload, "标记状态");
    }

    /**
     * 取消收藏（v26，0.2.9 修正端点）：{@code DELETE /review?work_id=<id>}，带 Authorization。
     *
     * <p><b>官方 Web 前端依据</b>（asmr.one {@code app.c5f7e7ac.js}）：
     * 删除标记/取消收藏调用 {@code delete("/api/review", {params:{work_id: e}})}，即
     * <b>query 参数</b> {@code /api/review?work_id=<id>}；添加/更新标记才是
     * {@code PUT /api/review} body {@code {work_id, rating, review_text, progress}}。</p>
     *
     * <p>实测：匿名 {@code DELETE /api/review?work_id=1509597} → 401
     * {@code No authorization token was found}（路由存在、需要登录）；
     * 旧写法 {@code DELETE /api/review/1509597} → 404 {@code Cannot DELETE ...}，
     * 故客户端固定使用 query 形式。</p>
     *
     * <ul>
     *   <li>HTTP 200/2xx 视为成功（不解析响应体）；</li>
     *   <li>401/403 → 既有中文「需要登录」的 {@link AsmrException}（保留状态码）；</li>
     *   <li>404/5xx 等按现有错误映射抛 {@link AsmrException}；</li>
     *   <li>DELETE 不属于 GET，公共 JSON 层不会自动重试（避免重复删除）。</li>
     * </ul>
     *
     * @param workId 作品数字 ID
     * @throws IllegalArgumentException workId 非法
     * @throws AsmrException 未登录或服务端错误
     */
    public void deleteReview(long workId) throws IOException {
        ensureOpen();
        if (workId <= 0) throw new IllegalArgumentException("无效的作品 ID: " + workId);
        // 官方 Web 前端：DELETE /api/review?work_id=<id>（query，不是路径段）。
        executeLoginRequired("/review?work_id=" + workId, "DELETE", null, "收藏");
    }

    /**
     * 读取作品当前标记状态（需登录）。
     *
     * <p>读取方式：{@code GET /works/{id}?v=2}（匿名实测 401，登录后返回的作品对象包含用户
     * 侧字段）。这里容错读取 {@code progress} / {@code markStatus} / {@code mark_status} /
     * {@code userProgress}，以及嵌套的 {@code review.progress} / {@code userReview.progress}；
     * 没有标记或响应无该字段时返回 {@code null}。</p>
     *
     * @return 归一化后的 progress（{@code marked/listening/listened/replay/postponed}）或 null
     */
    public String markStatus(long workId) throws IOException {
        ensureOpen();
        if (workId <= 0) throw new IllegalArgumentException("无效的作品 ID: " + workId);
        byte[] response = executeLoginRequired("/works/" + workId + "?v=2", "GET", null, "标记状态");
        Object parsed = parseJson(response, "标记状态");
        Map<String, Object> root = AsmrJson.object(parsed);
        if (root == null) throw new AsmrException("标记状态响应格式错误（顶层不是 JSON 对象）", -1);
        String progress = AsmrJson.firstString(root, "progress", "markStatus", "mark_status", "userProgress");
        if (isBlank(progress)) {
            progress = nestedProgress(root, "review", "userReview", "user_review");
        }
        return normalizeMarkProgressOrNull(progress);
    }

    /**
     * 把作品加入指定歌单：{@code POST /playlist/add-works-to-playlist}，
     * body {@code {"id":"<playlist uuid>","works":[<int>]}}。
     */
    public void addWorkToPlaylist(String playlistId, long workId) throws IOException {
        updatePlaylistMembers("/playlist/add-works-to-playlist", playlistId, workId, "添加到歌单");
    }

    /**
     * 把作品从指定歌单移除：{@code POST /playlist/remove-works-from-playlist}，body 同
     * {@link #addWorkToPlaylist(String, long)}。
     */
    public void removeWorkFromPlaylist(String playlistId, long workId) throws IOException {
        updatePlaylistMembers("/playlist/remove-works-from-playlist", playlistId, workId, "从歌单移除");
    }

    /**
     * 读取某作品在“我的歌单”中的存在状态：
     * {@code GET /playlist/get-work-exist-status-in-my-playlists?workID=&page=&version=2}。
     *
     * <p>返回的 {@link PlaylistMembership#contains()} 对应服务端 {@code exist} 字段；
     * 系统歌单（name 为 {@code __SYS_PLAYLIST_LIKED} / {@code __SYS_PLAYLIST_MARKED}）
     * 的显示名映射由 UI 负责。</p>
     */
    public List<PlaylistMembership> workPlaylistStatus(long workId, int page) throws IOException {
        ensureOpen();
        if (workId <= 0) throw new IllegalArgumentException("无效的作品 ID: " + workId);
        int safePage = Math.max(1, page);
        String path = "/playlist/get-work-exist-status-in-my-playlists?workID=" + workId
                + "&page=" + safePage
                + "&version=2";
        byte[] response = executeLoginRequired(path, "GET", null, "歌单状态");
        Object parsed = parseJson(response, "歌单状态");
        Map<String, Object> root = AsmrJson.object(parsed);
        List<Object> rawPlaylists = root != null
                ? AsmrJson.array(root.get("playlists"))
                : AsmrJson.array(parsed);
        return rawPlaylists == null ? List.of() : parseMemberships(rawPlaylists);
    }

    private void updatePlaylistMembers(String path, String playlistId, long workId, String what)
            throws IOException {
        ensureOpen();
        String id = requirePlaylistId(playlistId);
        if (workId <= 0) throw new IllegalArgumentException("无效的作品 ID: " + workId);
        String body = "{\"id\":" + jsonString(id) + ",\"works\":[" + workId + "]}";
        executeLoginRequired(path, "POST", body.getBytes(StandardCharsets.UTF_8), what);
    }

    private static String requirePlaylistId(String playlistId) {
        String id = playlistId == null ? "" : playlistId.trim();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("歌单 ID 不能为空（歌单 ID 是 UUID 字符串）");
        }
        return id;
    }

    private static List<PlaylistMembership> parseMemberships(List<Object> rawPlaylists) {
        List<PlaylistMembership> items = new ArrayList<>(rawPlaylists.size());
        for (Object raw : rawPlaylists) {
            Map<String, Object> map = AsmrJson.object(raw);
            if (map == null) continue;
            AsmrPlaylist playlist = parsePlaylist(map);
            if (playlist.id().isEmpty()) continue;
            items.add(new PlaylistMembership(playlist, AsmrJson.booleanValue(map.get("exist"), false)));
        }
        return List.copyOf(items);
    }

    private static String nestedProgress(Map<String, Object> root, String... keys) {
        for (String key : keys) {
            Map<String, Object> nested = AsmrJson.object(root.get(key));
            if (nested == null) continue;
            String progress = AsmrJson.firstString(nested, "progress", "status", "markStatus");
            if (!isBlank(progress)) return progress;
        }
        return null;
    }

    private static String normalizeMarkProgress(String progress) {
        String normalized = normalizeMarkProgressOrNull(progress);
        if (normalized == null) {
            throw new IllegalArgumentException("不支持的标记状态: " + progress
                    + "（允许: " + String.join(", ", MARK_PROGRESSES) + "）");
        }
        return normalized;
    }

    private static String normalizeMarkProgressOrNull(String progress) {
        if (isBlank(progress)) return null;
        String normalized = progress.trim().toLowerCase(Locale.ROOT);
        return MARK_PROGRESSES.contains(normalized) ? normalized : null;
    }

    /**
     * 作品详情：拉取 {@code /tracks/{id}?v=1} 并把目录树拍平成音频 / 文本文件。
     *
     * <p>可靠性（v0.2.7）：网络瞬态错误（SSL/握手中断、超时、连接 reset、连接中断、5xx）
     * 在当前域最多重试 2 次（间隔 300ms / 800ms，共 3 次尝试）；auto 域名模式下若仍失败，
     * 会依次尝试其它候选域（每域 1 次），结束后<b>不改变用户当前的域名选择</b>。
     * 4xx 与 JSON 解析错误不重试（解析在请求成功之后进行）。诊断见
     * {@link #lastDetailDiagnostics()} / {@link #setDiagnosticSink(Consumer)}。</p>
     */
    public AsmrWorkDetail detail(long workId) throws IOException {
        ensureOpen();
        if (workId <= 0) throw new AsmrException("无效的作品 ID: " + workId, -1);
        String path = "/tracks/" + workId + "?v=1";
        DetailFetch fetch = fetchDetailWithRetry(path);
        Object parsed;
        try {
            parsed = AsmrJson.parse(fetch.response());
        } catch (IOException e) {
            throw new AsmrException("详情响应解析失败: " + e.getMessage(), -1, null, e);
        }
        List<Object> roots = AsmrJson.array(parsed);
        if (roots == null) throw new AsmrException("详情响应格式错误（顶层不是 JSON 数组）", -1);
        Collector collector = new Collector();
        walkNodes(roots, collector, 0, "");
        AsmrWork work = lookupWork(workId);
        if (work == null) work = synthesizedWork(workId, collector.workTitle);
        return new AsmrWorkDetail(work, collector.audioFiles, collector.textFiles,
                collector.allFiles,
                AsmrDirNode.build(collector.allFiles, new ArrayList<>(collector.folderPaths)));
    }

    /** detail 一次抓取的结果（用于诊断，不包含 URL/token）。 */
    private record DetailFetch(byte[] response, int attempts, ApiEndpoint usedDomain,
                               List<String> fallbackDomains) {
    }

    /**
     * detail 的瞬态重试 + auto 域名回退。
     *
     * <p>当前域最多 {@link #DETAIL_MAX_ATTEMPTS} 次；仅瞬态错误重试。auto 模式下若重试耗尽，
     * 对其它候选域各尝试 1 次（顺序从当前域之后开始）；无论成功失败都不改 endpoint 选择。</p>
     */
    private DetailFetch fetchDetailWithRetry(String path) throws IOException {
        ensureDomainReady();
        ApiEndpoint original = endpoint;
        List<ApiEndpoint> candidates = autoDomain ? domainCandidates : List.of(original);
        int attempts = 0;
        List<String> fallback = new ArrayList<>();
        AsmrException failure = null;
        for (int i = 0; i < DETAIL_MAX_ATTEMPTS; i++) {
            attempts++;
            try {
                byte[] response = executeOnEndpoint(original, path);
                emitDetailDiagnostics(attempts, original, fallback);
                return new DetailFetch(response, attempts, original, List.copyOf(fallback));
            } catch (AsmrException error) {
                failure = error;
                if (!isTransientFailure(error) || i >= DETAIL_MAX_ATTEMPTS - 1) break;
                sleepQuietly(DETAIL_RETRY_DELAYS_MS[i]);
            }
        }
        if (autoDomain && failure != null && isTransientFailure(failure)) {
            int originalIndex = candidates.indexOf(original);
            for (int offset = 1; offset < candidates.size(); offset++) {
                int index = originalIndex < 0 ? offset : (originalIndex + offset) % candidates.size();
                ApiEndpoint candidate = candidates.get(index);
                if (candidate.equals(original)) continue;
                attempts++;
                fallback.add(domainLabel(candidate));
                try {
                    byte[] response = executeOnEndpoint(candidate, path);
                    emitDetailDiagnostics(attempts, candidate, fallback);
                    return new DetailFetch(response, attempts, candidate, List.copyOf(fallback));
                } catch (AsmrException error) {
                    failure = error;
                    if (!isTransientFailure(error)) break;
                }
            }
        }
        emitDetailDiagnostics(attempts, original, fallback);
        throw failure != null ? failure : new AsmrException("详情请求失败", -1);
    }

    private byte[] executeOnEndpoint(ApiEndpoint target, String pathAndQuery) throws IOException {
        return executeWithOrigin(URI.create(target.baseUrl() + pathAndQuery), "GET", null, true,
                JSON_LIMIT, target);
    }

    /** 诊断串只包含 attempts、域名 host[:port] 与回退域名，绝不含 token / 完整 URL / 路径。 */
    private void emitDetailDiagnostics(int attempts, ApiEndpoint usedDomain, List<String> fallbackDomains) {
        String message = "detail attempts=" + attempts
                + " domain=" + domainLabel(usedDomain)
                + " fallback=" + (fallbackDomains.isEmpty() ? "none" : String.join(">", fallbackDomains));
        lastDetailDiagnostics = message;
        Consumer<String> sink = diagnosticSink;
        if (sink != null) {
            try {
                sink.accept(message);
            } catch (RuntimeException ignored) {
                // 诊断输出失败不影响请求结果。
            }
        }
    }

    /** 域名诊断标签：host[:port]（不含 scheme / 路径 / 查询串）。 */
    private static String domainLabel(ApiEndpoint target) {
        int port = target.port();
        boolean defaultPort = (port == 443 && target.baseUrl().startsWith("https://"))
                || (port == 80 && target.baseUrl().startsWith("http://"));
        return defaultPort ? target.host() : target.host() + ":" + port;
    }

    /** 最近一次 detail 的诊断串；失败时也会更新。 */
    public String lastDetailDiagnostics() {
        return lastDetailDiagnostics;
    }

    /** 设置可选诊断输出（如插件 logger）；消息不含 token/URL/请求体。 */
    public void setDiagnosticSink(Consumer<String> sink) {
        this.diagnosticSink = sink;
    }

    /**
     * 是否瞬态错误（可重试）：4xx / 解析错误 / 响应过大一律 false；5xx 与网络层中断 true。
     * 只依据状态码、异常类型与短消息关键词，不做域名/URL 输出。
     */
    private static boolean isTransientFailure(AsmrException failure) {
        int status = failure.statusCode();
        if (status >= 400 && status < 500) return false;
        if (status >= 500) return true;
        if (status != -1) return false;
        Throwable current = failure;
        while (current != null) {
            if (current instanceof SSLException || current instanceof SocketTimeoutException
                    || current instanceof EOFException || current instanceof SocketException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null) {
                String lower = message.toLowerCase(Locale.ROOT);
                if (lower.contains("handshake") || lower.contains("connection reset")
                        || lower.contains("connection aborted") || lower.contains("remote host terminated")
                        || lower.contains("unexpected end of file") || lower.contains("timed out")
                        || lower.contains("broken pipe") || lower.contains("connection shutdown")
                        || lower.contains("connection closed") || lower.contains("connection refused")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private static void sleepQuietly(long millis) throws AsmrException {
        try {
            Thread.sleep(Math.max(0L, millis));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AsmrException("请求已取消", -1, null, e);
        }
    }

    /** 下载进度回调；由 {@link #downloadTo(String, Path, DownloadProgress)} 在调用线程同步回调。 */
    public interface DownloadProgress {
        /**
         * @param downloaded 已写入字节数
         * @param total      总字节数；服务端未提供 Content-Length / Content-Range 时以 -1 表示未知
         */
        void onProgress(long downloaded, long total);
    }

    /** 下载失败重试次数上限（短读/超时/断线时用 Range 续传，最多重试这么多次）。 */
    private static final int DOWNLOAD_MAX_ATTEMPTS = 3;
    private static final int DOWNLOAD_BUFFER_SIZE = 64 * 1024;
    private static final long DOWNLOAD_PROGRESS_STEP = 256 * 1024;

    /** 下载结果：已写字节数 + 已知总大小（-1 未知）。 */
    private record DownloadResult(long written, long total) {
    }

    /**
     * 把媒体/文件下载到本地文件（v6）。
     *
     * <p>行为约定：</p>
     * <ul>
     *   <li>与普通请求相同的代理设置（systemProxy / setProxyOverride / Windows 注册表回退）；</li>
     *   <li>Authorization 与 {@link #mediaHeadersFor(String)} 同一域策略：仅当前 API 根同源时
     *       附带 {@code Bearer}，CDN 不带；手动跟随重定向（≤5 跳），跨源自动丢弃 token；</li>
     *   <li>支持 HTTP 200 与 206；短读/超时/断线最多重试 3 次，已写入部分会用
     *       {@code Range: bytes=N-} 续传（服务端忽略 Range 时自动从头重下）；</li>
     *   <li>先写 target 同目录的临时文件，成功后原子移动覆盖 target；失败/取消删除临时文件，
     *       旧目标文件保持不变；父目录不存在会自动创建；</li>
     *   <li>HTTP 非 2xx 抛带状态码的 {@link AsmrException}（401/403 中文“需要登录”）；
     *       网络/超时/不完整 statusCode 为 -1；</li>
     *   <li>取消：在 {@link DownloadProgress#onProgress} 中抛 RuntimeException（例如
     *       {@link java.util.concurrent.CancellationException}）立即中止并清理；
     *       {@code Thread.interrupt()} 会以 {@code AsmrException("下载已取消", -1)} 中止；</li>
     *   <li>不打印 URL、token 或 Cookie；进度回调抛出的异常原样向上传播（临时文件已清理）。</li>
     * </ul>
     *
     * @param url      下载地址（http/https；通常是 {@link AsmrFile#downloadUrl()} 或 {@link AsmrFile#url()}）
     * @param target   目标文件路径（可已存在，会被覆盖）
     * @param progress 进度回调，可为 {@code null}
     * @throws AsmrException 未登录、HTTP 错误、网络失败、下载不完整或被取消
     */
    public void downloadTo(String url, Path target, DownloadProgress progress) throws IOException {
        ensureOpen();
        ensureDomainReady();
        if (isBlank(url)) throw new AsmrException("下载地址为空", -1);
        if (target == null) throw new IllegalArgumentException("target 不能为空");
        URI source = requireHttpUri(url.trim());
        Path destination = target.toAbsolutePath().normalize();
        Path parent = destination.getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (IOException e) {
                throw new AsmrException("无法创建下载目录: " + e.getMessage(), -1, null, e);
            }
        }
        Path temp;
        try {
            temp = Files.createTempFile(parent != null ? parent : destination.getFileSystem().getPath("."),
                    tempPrefix(destination.getFileName().toString()), ".part");
        } catch (IOException e) {
            throw new AsmrException("无法创建临时下载文件: " + e.getMessage(), -1, null, e);
        }
        boolean moved = false;
        try {
            DownloadResult result;
            try (RandomAccessFile output = new RandomAccessFile(temp.toFile(), "rw")) {
                result = downloadWithRetries(source, output, progress);
                output.getChannel().force(true);
                if (progress != null) {
                    progress.onProgress(result.written(), result.total() >= 0 ? result.total() : result.written());
                }
            }
            try {
                Files.move(temp, destination, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, destination, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (!moved) deleteQuietly(temp);
        }
    }

    private DownloadResult downloadWithRetries(URI source, RandomAccessFile output, DownloadProgress progress)
            throws IOException {
        int attempts = 0;
        while (true) {
            try {
                return downloadAttempt(source, output, progress);
            } catch (AsmrException failure) {
                if (!isRetryableDownloadFailure(failure, attempts)) throw failure;
                attempts++;
                sleepDownloadBackoff(attempts);
            } catch (IOException failure) {
                if (attempts >= DOWNLOAD_MAX_ATTEMPTS) {
                    throw new AsmrException("下载失败：网络中断（" + safeHost(source) + "）", -1, null, failure);
                }
                attempts++;
                sleepDownloadBackoff(attempts);
            }
        }
    }

    private DownloadResult downloadAttempt(URI source, RandomAccessFile output, DownloadProgress progress)
            throws IOException {
        long resumeFrom = output.length();
        long total = -1;
        URI current = source;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            checkDownloadCancelled();
            HttpURLConnection connection = openConnection(current, false, timeoutMs, true);
            try {
                connection.setRequestMethod("GET");
                if (resumeFrom > 0) {
                    connection.setRequestProperty("Range", "bytes=" + resumeFrom + "-");
                }
                int status = connection.getResponseCode();
                if (isRedirect(status)) {
                    String location = connection.getHeaderField("Location");
                    if (isBlank(location)) {
                        throw new AsmrException("HTTP " + status + " 重定向缺少 Location", status);
                    }
                    URI next = current.resolve(location.trim());
                    requireHttp(next, status);
                    current = next;
                    continue;
                }
                if (status != 200 && status != 206) {
                    byte[] errorBody = readLimited(connection.getErrorStream(), ERROR_BODY_LIMIT);
                    throw downloadLoginRequired(httpFailure(status, errorBody));
                }
                long contentLength = connection.getContentLengthLong();
                if (status == 206) {
                    long rangeTotal = parseContentRangeTotal(connection.getHeaderField("Content-Range"));
                    total = rangeTotal >= 0
                            ? rangeTotal
                            : (contentLength >= 0 ? resumeFrom + contentLength : -1);
                } else {
                    if (resumeFrom > 0) {
                        // 服务端忽略了 Range（回 200 全量）：从头重新写。
                        output.setLength(0);
                        resumeFrom = 0;
                    }
                    total = contentLength >= 0 ? contentLength : -1;
                }
                output.seek(resumeFrom);
                long written = resumeFrom;
                long lastReport = written;
                byte[] buffer = new byte[DOWNLOAD_BUFFER_SIZE];
                try (InputStream input = connection.getInputStream()) {
                    int read;
                    while ((read = input.read(buffer)) != -1) {
                        checkDownloadCancelled();
                        output.write(buffer, 0, read);
                        written += read;
                        if (progress != null
                                && (written - lastReport >= DOWNLOAD_PROGRESS_STEP
                                || (total >= 0 && written >= total))) {
                            progress.onProgress(written, total);
                            lastReport = written;
                        }
                    }
                }
                if (total >= 0 && written != total) {
                    throw new AsmrException("下载不完整: " + written + "/" + total + " 字节", -1);
                }
                return new DownloadResult(written, total);
            } catch (SocketTimeoutException e) {
                throw new AsmrException("下载超时（" + timeoutMs + " ms）: " + safeHost(current), -1, null, e);
            } catch (AsmrException e) {
                throw e;
            } catch (IOException e) {
                throw new AsmrException("下载网络错误: " + safeHost(current) + " - " + shorten(e.getMessage(), 160),
                        -1, null, e);
            } finally {
                connection.disconnect();
            }
        }
        throw new AsmrException("重定向次数超过 " + MAX_REDIRECTS, -1);
    }

    private static boolean isRetryableDownloadFailure(AsmrException failure, int attempts) {
        if (attempts >= DOWNLOAD_MAX_ATTEMPTS) return false;
        int status = failure.statusCode();
        return status == -1 || status >= 500;
    }

    private static void sleepDownloadBackoff(int attempts) {
        try {
            Thread.sleep(200L * Math.max(1, attempts));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void checkDownloadCancelled() throws AsmrException {
        if (Thread.currentThread().isInterrupted()) {
            throw new AsmrException("下载已取消", -1);
        }
    }

    private static AsmrException downloadLoginRequired(AsmrException failure) {
        int status = failure.statusCode();
        if (status != 401 && status != 403) return failure;
        return new AsmrException("需要登录后才能下载该文件（HTTP " + status + "）",
                status, failure.detail(), failure);
    }

    private static long parseContentRangeTotal(String contentRange) {
        if (contentRange == null) return -1L;
        int slash = contentRange.indexOf('/');
        if (slash < 0 || slash == contentRange.length() - 1) return -1L;
        String total = contentRange.substring(slash + 1).trim();
        if ("*".equals(total)) return -1L;
        try {
            return Long.parseLong(total);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private static String tempPrefix(String fileName) {
        StringBuilder builder = new StringBuilder();
        if (fileName != null) {
            for (int i = 0; i < fileName.length() && builder.length() < 40; i++) {
                char c = fileName.charAt(i);
                if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                        || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-') {
                    builder.append(c);
                }
            }
        }
        while (builder.length() < 3) builder.append('_');
        return builder.toString();
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // 清理失败不掩盖原始错误。
        }
    }

    /**
     * 通用 GET，用于封面/歌词等二进制资源；失败抛 IOException。
     *
     * <p>网络瞬态错误（SSL/握手中断、超时、连接 reset、连接中断、5xx）会重试 1 次
     * （250ms backoff）；4xx、非法 URL、响应过大等非瞬态错误不重试。</p>
     */
    public byte[] fetchBytes(String url) throws IOException {
        ensureOpen();
        ensureDomainReady();
        if (isBlank(url)) throw new AsmrException("资源 URL 为空", -1);
        URI uri = requireHttpUri(url.trim());
        try {
            return execute(uri, "GET", null, false, BINARY_LIMIT);
        } catch (AsmrException failure) {
            if (!isTransientFailure(failure)) throw failure;
            sleepQuietly(FETCH_BYTES_RETRY_DELAY_MS);
            return execute(uri, "GET", null, false, BINARY_LIMIT);
        }
    }

    /**
     * 针对媒体地址返回必要的请求头；供 native-ui 构造 {@code AsmrMedia} / loopback 中继使用。
     *
     * <p>规则（与 {@link #fetchBytes(String)} 的 token 同源策略完全一致）：</p>
     * <ul>
     *   <li>仅当媒体地址与 API 根<b>同源</b>（默认 {@code https://api.asmr.one:443}，
     *       即 host 精确为 {@code api.asmr.one}）且实例已有 token 时，返回
     *       {@code {"Authorization": "Bearer <原始 token>"}}；</li>
     *   <li>CDN 域名（{@code raw.kiko-play-niptan.one}、{@code fast.kiko-play-niptan.one}
     *       等）或其他 host 一律返回空 Map，绝不把 token 发给第三方；</li>
     *   <li>{@code mediaUrl} 为 null/空白/非法、客户端无 token 时返回空 Map；
     *       本方法不抛异常、不打印 token 或完整 URL。</li>
     * </ul>
     *
     * <p>返回的 {@code Authorization} 值使用<b>原始 token</b>（不是 {@link #getToken()}
     * 的脱敏值），调用方通过 {@code AsmrMedia.headers()} 交给 loopback 传输层；
     * 传输层对 api.asmr.one 的受限白名单由 host/transport 侧负责。</p>
     */
    public Map<String, String> mediaHeadersFor(String mediaUrl) {
        try {
            ensureDomainReady();
            String currentToken = token;
            if (isBlank(currentToken) || isBlank(mediaUrl)) return Map.of();
            URI uri = URI.create(mediaUrl.trim());
            String scheme = uri.getScheme();
            if (uri.getHost() == null || scheme == null) return Map.of();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return Map.of();
            if (!isApiOrigin(uri)) return Map.of();
            return Map.of("Authorization", "Bearer " + currentToken);
        } catch (RuntimeException e) {
            // 约定：媒体头解析失败按“无需额外头”处理，不影响播放主流程。
            return Map.of();
        }
    }

    /** 更新 token；传 null 表示匿名。 */
    public void setToken(String token) {
        this.token = normalizeToken(token);
    }

    /** 清除当前 token（等价于 {@code setToken(null)}），不访问网络。 */
    public void logout() {
        this.token = null;
    }

    /**
     * 当前 token 的<b>脱敏</b>诊断表示：非空时形如 {@code ***abcd}（只保留末 4 位），
     * 任何情况下都不会返回完整 token。
     *
     * <p>需要原始 token 时请使用登录结果 {@link AsmrAuth#token()} 并立即写入宿主配置；
     * 本方法只用于状态展示 / 诊断，禁止落盘。</p>
     *
     * @return 脱敏 token；未设置 token 时返回 {@code null}
     */
    public String getToken() {
        String current = token;
        if (isBlank(current)) return null;
        if (current.length() <= 8) return "***";
        return "***" + current.substring(current.length() - 4);
    }

    /** 当前是否已设置 token（登录态判断，不暴露 token 内容）。 */
    public boolean hasToken() {
        return !isBlank(token);
    }

    /**
     * 账号密码登录：{@code POST /auth/me}，请求体 {@code {"name":...,"password":...}}。
     *
     * <p>成功（HTTP 2xx 且响应含 token）后自动把 token 应用到本实例
     * （等价于 {@link #setToken(String)}），并返回 {@link AsmrAuth}。</p>
     *
     * <p>安全约定：</p>
     * <ul>
     *   <li>异常消息、{@link AsmrException#detail()} 与异常 cause 都不包含密码；</li>
     *   <li>即使服务端错误体意外回显密码，也会在抛出前被替换为 {@code ***}；</li>
     *   <li>本方法不写任何日志、不读写配置文件（持久化由插件侧负责）。</li>
     * </ul>
     *
     * @param name     用户名（首尾空白会被去掉）
     * @param password 密码（原样提交，不做 trim / 记录）
     * @return 登录结果（用户信息 + 原始 token）
     * @throws IOException 网络失败、凭据错误（401/403）、服务端错误或响应格式错误
     */
    public AsmrAuth login(String name, String password) throws IOException {
        ensureOpen();
        String userName = name == null ? "" : name.trim();
        String secret = password == null ? "" : password;
        if (userName.isEmpty() || secret.isEmpty()) {
            throw new AsmrException("用户名和密码不能为空。", -1);
        }
        byte[] payload = ("{\"name\":" + jsonString(userName)
                + ",\"password\":" + jsonString(secret) + "}").getBytes(StandardCharsets.UTF_8);
        byte[] response;
        try {
            response = executeApi("/auth/me", "POST", payload, true, JSON_LIMIT);
        } catch (AsmrException failure) {
            throw loginFailure(failure, secret);
        } catch (IOException failure) {
            // 兜底：任何非 AsmrException 的 IO 失败也只给出脱敏摘要，不保留 cause。
            throw new AsmrException("登录请求失败：" + redact(shorten(failure.getMessage(), 160), secret),
                    -1, null, null);
        }
        AsmrAuth auth = parseAuthResponse(response);
        setToken(auth.token());
        return auth;
    }

    /**
     * 用当前 token 校验登录态：{@code GET /auth/me}（带 {@code Authorization: Bearer}）。
     *
     * <p>401/403 会转换成中文“登录状态已失效”提示；其它错误保持原有状态码与脱敏摘要。
     * 未设置 token 时直接抛 401 语义的 {@link AsmrException}，不访问网络。</p>
     *
     * @return 当前登录用户
     * @throws IOException 未登录、登录失效、网络失败或响应格式错误
     */
    public AsmrUser fetchMe() throws IOException {
        ensureOpen();
        if (!hasToken()) {
            throw new AsmrException("尚未登录：请先使用账号密码登录。", 401);
        }
        byte[] response;
        try {
            response = executeApi("/auth/me", "GET", null, true, JSON_LIMIT);
        } catch (AsmrException failure) {
            int status = failure.statusCode();
            if (status == 401 || status == 403) {
                throw new AsmrException("登录状态已失效，请重新登录（HTTP " + status + "）。", status, null, null);
            }
            throw failure;
        }
        AsmrUser user = parseUserResponse(response);
        if (user == null) {
            throw new AsmrException("用户信息响应格式错误（缺少 user 字段）。", -1);
        }
        return user;
    }

    private AsmrAuth parseAuthResponse(byte[] response) throws AsmrException {
        Object parsed;
        try {
            parsed = AsmrJson.parse(response);
        } catch (IOException e) {
            throw new AsmrException("登录响应不是合法 JSON。", -1, null, null);
        }
        Map<String, Object> root = AsmrJson.object(parsed);
        if (root == null) {
            throw new AsmrException("登录响应格式错误（顶层不是 JSON 对象）。", -1);
        }
        String newToken = AsmrJson.firstString(root, "token", "access_token", "accessToken");
        AsmrUser user = parseUser(AsmrJson.object(root.get("user")));
        if (user == null) {
            // 兼容直接返回用户字段（没有 user 包装）的实现。
            user = parseUser(root);
        }
        if (isBlank(newToken)) {
            throw new AsmrException("登录响应缺少 token，请稍后重试。", -1);
        }
        return new AsmrAuth(user, newToken);
    }

    private AsmrUser parseUserResponse(byte[] response) throws AsmrException {
        Object parsed;
        try {
            parsed = AsmrJson.parse(response);
        } catch (IOException e) {
            throw new AsmrException("用户信息响应不是合法 JSON。", -1);
        }
        Map<String, Object> root = AsmrJson.object(parsed);
        if (root == null) {
            throw new AsmrException("用户信息响应格式错误（顶层不是 JSON 对象）。", -1);
        }
        AsmrUser user = parseUser(AsmrJson.object(root.get("user")));
        return user == null ? parseUser(root) : user;
    }

    /**
     * 解析用户对象；没有任何可识别字段时返回 {@code null}（用于区分“没有 user”与“空用户”）。
     */
    private static AsmrUser parseUser(Map<String, Object> map) {
        if (map == null) return null;
        boolean hasAny = map.containsKey("loggedIn") || map.containsKey("logged_in")
                || map.containsKey("name") || map.containsKey("username")
                || map.containsKey("group") || map.containsKey("email")
                || map.containsKey("recommenderUuid") || map.containsKey("recommender_uuid");
        if (!hasAny) return null;
        boolean loggedIn = AsmrJson.booleanValue(map.get("loggedIn"),
                AsmrJson.booleanValue(map.get("logged_in"), true));
        String name = AsmrJson.firstString(map, "name", "username");
        String group = AsmrJson.firstString(map, "group");
        String email = textValue(map.get("email"));
        String recommender = AsmrJson.firstString(map, "recommenderUuid", "recommender_uuid");
        return new AsmrUser(loggedIn, name, group, email, recommender);
    }

    /** 把 JSON 里的任意标量安全转成字符串；{@code null} / JSON null 转成空串。 */
    private static String textValue(Object value) {
        if (value == null) return "";
        String text = String.valueOf(value);
        return "null".equals(text) ? "" : text;
    }

    /** 把登录失败映射成中文可读异常；异常文本与 detail 都经过密码脱敏，且不保留原 cause。 */
    private static AsmrException loginFailure(AsmrException failure, String password) {
        int status = failure.statusCode();
        String message;
        if (status == 401 || status == 403) {
            message = "登录失败：用户名或密码错误（HTTP " + status + "）。";
        } else if (status == 429) {
            message = "登录失败：请求过于频繁，请稍后再试（HTTP 429）。";
        } else if (status >= 500) {
            message = "登录失败：ASMR.ONE 服务端错误（HTTP " + status + "），请稍后重试。";
        } else if (status >= 400) {
            message = "登录失败：请求被拒绝（HTTP " + status + "），请检查用户名与密码。";
        } else {
            message = "登录失败：" + shorten(failure.getMessage(), 160);
        }
        String detail = redact(failure.detail(), password);
        return new AsmrException(redact(message, password), status, detail, null);
    }

    /** 把文本中出现的敏感串替换成 {@code ***}；用于任何可能被记录给用户的登录错误文本。 */
    private static String redact(String text, String secret) {
        if (text == null || text.isEmpty()) return text;
        if (secret == null || secret.isEmpty()) return text;
        return text.replace(secret, "***");
    }

    /** 极简 JSON 字符串转义（登录请求体用；只依赖 java.base）。 */
    private static String jsonString(String text) {
        if (text == null) return "null";
        StringBuilder builder = new StringBuilder(text.length() + 16);
        builder.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> builder.append("\\\"");
                case '\\' -> builder.append("\\\\");
                case '\b' -> builder.append("\\b");
                case '\f' -> builder.append("\\f");
                case '\n' -> builder.append("\\n");
                case '\r' -> builder.append("\\r");
                case '\t' -> builder.append("\\t");
                default -> {
                    if (c < 0x20) {
                        builder.append("\\u");
                        String hex = Integer.toHexString(c);
                        for (int pad = hex.length(); pad < 4; pad++) builder.append('0');
                        builder.append(hex);
                    } else {
                        builder.append(c);
                    }
                }
            }
        }
        builder.append('"');
        return builder.toString();
    }

    /**
     * 设置显式代理覆盖，优先级最高（端口与协议固定为 HTTP 代理）。
     *
     * <p>插件进程运行在 Salt 的 JVM 内，启动参数未必带
     * {@code -Djava.net.useSystemProxies=true}，而 JDK 的默认 {@code ProxySelector}
     * 只读取一次该属性，因此 {@code systemProxy=true} 在本机可能仍拿到 DIRECT。
     * 通过本方法（或构造时传入覆盖）可以给出一条确定可用的代理，例如
     * {@code setProxyOverride("127.0.0.1:7897")}。</p>
     *
     * @param hostPort 形如 {@code 127.0.0.1:7897}（可选 {@code http://} 前缀）；
     *                 {@code null} / 空白表示取消覆盖，回到 systemProxy 策略
     * @throws IllegalArgumentException 地址不是合法的 {@code host:port}
     */
    public void setProxyOverride(String hostPort) {
        if (isBlank(hostPort)) {
            proxyOverride = null;
            return;
        }
        Proxy parsed = parseHostPort(stripScheme(hostPort));
        if (parsed == null) {
            throw new IllegalArgumentException("代理地址无效（应为 host:port）: " + hostPort.trim());
        }
        proxyOverride = parsed;
    }

    /** 当前是否设置了显式代理覆盖（诊断用，不暴露凭据）。 */
    public boolean hasProxyOverride() {
        return proxyOverride != null;
    }

    /** 客户端是否已关闭。 */
    public boolean isClosed() {
        return closed;
    }

    @Override
    public void close() {
        closed = true;
        token = null;
        proxyOverride = null;
        synchronized (workCache) {
            workCache.clear();
        }
    }

    // ------------------------------------------------------------------
    // 代理解析
    // ------------------------------------------------------------------

    /**
     * 解析 Windows {@code reg query "HKCU\...\Internet Settings"} 的输出，返回指定 scheme
     * 应使用的 HTTP 代理。
     *
     * <p>纯函数（不访问注册表、不联网），便于离线单测。识别：
     * {@code ProxyEnable    REG_DWORD    0x1} 与
     * {@code ProxyServer    REG_SZ    127.0.0.1:7897} 或
     * {@code ProxyServer    REG_SZ    http=127.0.0.1:7897;https=127.0.0.1:7898}。
     * {@code ProxyEnable} 缺失/为 0、{@code ProxyServer} 缺失/为空、地址非法、只有
     * {@code socks=} 等无法作为 HTTP 代理的情况，一律返回 {@code null}（表示直连）。</p>
     *
     * @param regOutput reg 命令完整输出，可为 {@code null}
     * @param scheme    {@code http} 或 {@code https}；其它值按 https 处理
     * @return HTTP 代理；无可用代理时 {@code null}
     */
    public static Proxy parseWindowsProxyRegOutput(String regOutput, String scheme) {
        if (regOutput == null || regOutput.isEmpty()) return null;
        Boolean enabled = null;
        String proxyServer = null;
        for (String rawLine : regOutput.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;
            String lower = line.toLowerCase(Locale.ROOT);
            if (lower.startsWith("proxyenable")) {
                String[] parts = line.split("\\s+");
                enabled = parseRegEnable(parts.length >= 2 ? parts[parts.length - 1] : "");
            } else if (lower.startsWith("proxyserver")) {
                String[] parts = line.split("\\s+", 3);
                proxyServer = parts.length >= 3 ? parts[2] : "";
            }
        }
        if (!Boolean.TRUE.equals(enabled) || proxyServer == null || proxyServer.isBlank()) return null;
        String targetScheme = isBlank(scheme) ? "https" : scheme.trim().toLowerCase(Locale.ROOT);
        return parseProxyServerValue(proxyServer.trim(), targetScheme);
    }

    /**
     * 解析 Windows 系统代理并返回 {@code "host:port"}；无可用代理返回 {@code null}。
     *
     * <p>供插件 UI / loopback 传输层在宿主 JVM 未开启
     * {@code java.net.useSystemProxies}（{@code ProxySelector} 会返回 DIRECT）时使用，例如
     * 用返回值构造 {@code UpstreamProxy.http(hostPort)}。行为约定：</p>
     * <ul>
     *   <li>优先读 {@code HKCU\Software\Microsoft\Windows\CurrentVersion\Internet Settings}，
     *       要求 {@code ProxyEnable=0x1} 且有 {@code ProxyServer}；</li>
     *   <li>{@code ProxyServer} 支持 {@code 127.0.0.1:7897} 与
     *       {@code http=...;https=...}（优先 https，缺省回退 http）；</li>
     *   <li>只读注册表、不访问网络；结果缓存约 60 秒；</li>
     *   <li>非 Windows / 注册表不可读 / 无代理 / 地址非法一律返回 {@code null}，
     *       <b>不抛未检查异常</b>，也不打印任何凭据或敏感信息；</li>
     *   <li>IPv6 代理返回方括号形式 {@code [::1]:7897}，常规地址为 {@code host:port}。</li>
     * </ul>
     */
    public static String detectSystemProxyHostPort() {
        try {
            String output = cachedWindowsInternetSettings();
            Proxy proxy = parseWindowsProxyRegOutput(output, "https");
            if (proxy == null) proxy = parseWindowsProxyRegOutput(output, "http");
            if (proxy == null || !(proxy.address() instanceof InetSocketAddress address)) return null;
            String host = address.getHostString();
            int port = address.getPort();
            if (host == null || host.isEmpty() || port < 1 || port > 65535) return null;
            if (host.indexOf(':') >= 0 && !host.startsWith("[")) return "[" + host + "]:" + port;
            return host + ":" + port;
        } catch (RuntimeException e) {
            // 约定：探测失败一律按“无系统代理”处理，绝不把异常抛给调用方。
            return null;
        }
    }

    private static Boolean parseRegEnable(String token) {
        if (token == null || token.isEmpty()) return null;
        String value = token.trim();
        try {
            if (value.startsWith("0x") || value.startsWith("0X")) {
                return Long.parseLong(value.substring(2), 16) != 0L;
            }
            return Long.parseLong(value) != 0L;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Proxy parseProxyServerValue(String value, String scheme) {
        if (value.indexOf('=') < 0) {
            return parseHostPort(stripScheme(value));
        }
        Map<String, String> perScheme = new HashMap<>();
        for (String part : value.split(";")) {
            int equals = part.indexOf('=');
            if (equals <= 0) continue;
            String key = part.substring(0, equals).trim().toLowerCase(Locale.ROOT);
            String address = part.substring(equals + 1).trim();
            if (!key.isEmpty() && !address.isEmpty()) perScheme.put(key, address);
        }
        String chosen = perScheme.get(scheme);
        if (chosen == null) chosen = perScheme.get("https".equals(scheme) ? "http" : "https");
        return chosen == null ? null : parseHostPort(stripScheme(chosen));
    }

    private static String stripScheme(String value) {
        if (value == null) return null;
        String text = value.trim();
        int marker = text.indexOf("://");
        if (marker > 0) text = text.substring(marker + 3);
        int slash = text.indexOf('/');
        if (slash >= 0) text = text.substring(0, slash);
        return text.trim();
    }

    private static Proxy parseHostPort(String hostPort) {
        if (hostPort == null) return null;
        String value = hostPort.trim();
        if (value.isEmpty()) return null;
        if (value.startsWith("[")) {
            int close = value.indexOf(']');
            if (close < 0) return null;
            String host = value.substring(1, close);
            String rest = value.substring(close + 1);
            if (!rest.startsWith(":")) return null;
            Integer port = parsePort(rest.substring(1));
            return host.isEmpty() || port == null
                    ? null
                    : new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, port));
        }
        int colon = value.lastIndexOf(':');
        if (colon <= 0 || colon == value.length() - 1) return null;
        String host = value.substring(0, colon).trim();
        Integer port = parsePort(value.substring(colon + 1));
        if (host.isEmpty() || port == null) return null;
        return new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, port));
    }

    private static Integer parsePort(String text) {
        try {
            int port = Integer.parseInt(text.trim());
            return port >= 1 && port <= 65535 ? port : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 按确定性优先级解析本次请求使用的代理：
     * <ol>
     *   <li>显式覆盖 {@link #setProxyOverride(String)}；</li>
     *   <li>{@code systemProxy=false} → 直连；</li>
     *   <li>{@link ProxySelector#getDefault()} 返回非 DIRECT 代理；</li>
     *   <li>否则读 Windows 注册表 Internet Settings（缓存 60 秒）；</li>
     *   <li>都没有 → 直连。</li>
     * </ol>
     * API 与 CDN 请求使用同一策略；token 仍然只发给与 API 根同源的请求。
     */
    private Proxy resolveProxy(URI target) {
        Proxy override = proxyOverride;
        if (override != null) return override;
        if (!systemProxy) return Proxy.NO_PROXY;
        Proxy selected = selectFromDefaultProxySelector(target);
        if (selected != null && selected.type() != Proxy.Type.DIRECT) return selected;
        Proxy windowsProxy = parseWindowsProxyRegOutput(cachedWindowsInternetSettings(), target.getScheme());
        return windowsProxy == null ? Proxy.NO_PROXY : windowsProxy;
    }

    private static Proxy selectFromDefaultProxySelector(URI target) {
        try {
            ProxySelector selector = ProxySelector.getDefault();
            if (selector == null) return null;
            List<Proxy> proxies = selector.select(target);
            if (proxies == null) return null;
            for (Proxy proxy : proxies) {
                if (proxy != null) return proxy;
            }
        } catch (RuntimeException ignored) {
            // 自定义 ProxySelector 可能对非常规 URI 抛异常，退回注册表探测。
        }
        return null;
    }

    /**
     * 返回缓存的 Windows Internet Settings 注册表输出（60 秒内复用；失败同样缓存 null，
     * 避免每个请求都反复启动 reg.exe）。
     */
    private static String cachedWindowsInternetSettings() {
        long now = System.nanoTime();
        SystemProxyRegCache cached = systemProxyRegCache;
        if (cached != null && now - cached.loadedAtNanos() < PROXY_CONFIG_TTL_NANOS) {
            return cached.regOutput();
        }
        synchronized (SYSTEM_PROXY_CACHE_LOCK) {
            cached = systemProxyRegCache;
            if (cached != null && System.nanoTime() - cached.loadedAtNanos() < PROXY_CONFIG_TTL_NANOS) {
                return cached.regOutput();
            }
            String output = queryWindowsInternetSettings();
            systemProxyRegCache = new SystemProxyRegCache(System.nanoTime(), output);
            return output;
        }
    }

    private static String queryWindowsInternetSettings() {
        String os = System.getProperty("os.name");
        if (os == null || !os.toLowerCase(Locale.ROOT).contains("win")) return null;
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder("reg", "query", WINDOWS_INTERNET_SETTINGS_KEY);
            builder.redirectErrorStream(true);
            process = builder.start();
            if (!process.waitFor(REG_QUERY_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return null;
            }
            return readLimitedText(process.getInputStream(), REG_OUTPUT_LIMIT);
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (process != null) process.destroy();
        }
    }

    private static String readLimitedText(InputStream input, int limit) {
        if (input == null) return null;
        try (InputStream in = input) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(limit, 8192));
            byte[] buffer = new byte[4096];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > limit) break;
                out.write(buffer, 0, read);
            }
            return out.toString(StandardCharsets.ISO_8859_1);
        } catch (IOException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 列表解析
    // ------------------------------------------------------------------

    private byte[] executeJson(String pathAndQuery) throws IOException {
        return executeApi(pathAndQuery, "GET", null, true, JSON_LIMIT);
    }

    /**
     * 需要登录的请求：401/403 统一转换成中文“需要登录”的 {@link AsmrException}，其余错误原样抛出。
     */
    private byte[] executeLoginRequired(String pathAndQuery, String method, byte[] payload, String what)
            throws IOException {
        try {
            return executeApi(pathAndQuery, method, payload, true, JSON_LIMIT);
        } catch (AsmrException failure) {
            throw loginRequired(what, failure);
        }
    }

    /**
     * 域名感知的 API 请求（v5，v25 增加公共层瞬态重试）。
     *
     * <p>v25：对 <b>GET</b> 类 JSON 请求（works/search/popular/review/playlistWorks 等）在
     * {@link #executeApiRound} 失败后，若属于瞬态错误（SSL/握手中断、超时、连接 reset/EOF、5xx）
     * 则间隔 {@link #JSON_RETRY_DELAY_MS} 再请求 <b>1 次</b>（仅当前 endpoint，不再整轮切域）。
     * 4xx / 响应过大 / JSON 解析错误不重试；非 GET（POST/PUT，如登录、标记、创建歌单）不重试，
     * 避免副作用请求被重复执行。</p>
     *
     * <p>实际最大尝试次数：固定域名 GET = 2 次；auto 模式 = 候选数（首次整轮，最多 4）+ 1 次；
     * detail 有自己的 3 次 + 候选域回退（不走本方法），fetchBytes 有自身 1 次重试，均不叠加。</p>
     */
    private byte[] executeApi(String pathAndQuery, String method, byte[] payload, boolean expectJson, int limit)
            throws IOException {
        ensureOpen();
        try {
            return executeApiRound(pathAndQuery, method, payload, expectJson, limit);
        } catch (AsmrException failure) {
            if (!"GET".equalsIgnoreCase(method) || !isTransientFailure(failure)) throw failure;
            sleepQuietly(JSON_RETRY_DELAY_MS);
            // 只重试 1 次，且只请求当前 endpoint（避免 auto 模式再跑一整轮候选域）。
            ensureDomainReady();
            ApiEndpoint target = endpoint;
            return execute(URI.create(target.baseUrl() + pathAndQuery), method, payload, expectJson, limit);
        }
    }

    /** 一次完整的域名感知请求（auto 模式按候选域故障切换），不含公共层重试。 */
    private byte[] executeApiRound(String pathAndQuery, String method, byte[] payload, boolean expectJson, int limit)
            throws IOException {
        int maxAttempts = autoDomain ? Math.max(1, domainCandidates.size()) : 1;
        AsmrException failure = null;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            ensureDomainReady();
            ApiEndpoint target = endpoint;
            try {
                return execute(URI.create(target.baseUrl() + pathAndQuery), method, payload, expectJson, limit);
            } catch (AsmrException error) {
                failure = error;
                if (!autoDomain || !isFailoverEligible(error) || attempt >= maxAttempts - 1) throw error;
                switchToNextDomain();
            }
        }
        if (failure != null) throw failure;
        throw new AsmrException("请求失败（没有可用的 API 域名）", -1);
    }

    /** 只有网络/超时类错误（status=-1）与 5xx 才触发切域；4xx 语义错误保持原样。 */
    private static boolean isFailoverEligible(AsmrException failure) {
        int status = failure.statusCode();
        return status == -1 || status >= 500;
    }

    /** auto 模式：按优先级探测域名；成功缓存 10 分钟，四个都失败则 60 秒后再试。 */
    private void ensureDomainReady() {
        if (!autoDomain) return;
        if (System.nanoTime() < domainProbeExpiresAtNanos) return;
        synchronized (domainLock) {
            long now = System.nanoTime();
            if (now < domainProbeExpiresAtNanos) return;
            boolean success = false;
            for (ApiEndpoint candidate : domainCandidates) {
                if (probeDomain(candidate)) {
                    endpoint = candidate;
                    success = true;
                    break;
                }
            }
            if (!success && !domainCandidates.isEmpty()) endpoint = domainCandidates.get(0);
            domainProbeExpiresAtNanos = now + (success ? DOMAIN_PROBE_TTL_NANOS : DOMAIN_PROBE_FAILURE_TTL_NANOS);
        }
    }

    /** 短超时、匿名探测某个域名是否可用（只关心 HTTP 2xx，不发送 token）。 */
    private boolean probeDomain(ApiEndpoint candidate) {
        HttpURLConnection connection = null;
        try {
            URI uri = URI.create(candidate.baseUrl() + "/works?page=1&pageSize=1");
            int probeTimeout = Math.min(timeoutMs, DOMAIN_PROBE_TIMEOUT_MS);
            connection = openConnection(uri, true, probeTimeout, false);
            connection.setRequestMethod("GET");
            int status = connection.getResponseCode();
            if (status < 200 || status > 299) return false;
            readLimited(connection.getInputStream(), DOMAIN_PROBE_BODY_LIMIT);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    /** 请求失败后切到候选列表中的下一个域；token 保留，只影响后续请求发送目标。 */
    private void switchToNextDomain() {
        synchronized (domainLock) {
            List<ApiEndpoint> candidates = domainCandidates;
            if (candidates.isEmpty()) return;
            int index = candidates.indexOf(endpoint);
            endpoint = candidates.get((index + 1) % candidates.size());
            domainProbeExpiresAtNanos = System.nanoTime() + DOMAIN_PROBE_TTL_NANOS;
        }
    }

    private static AsmrException loginRequired(String what, AsmrException failure) {
        int status = failure.statusCode();
        if (status != 401 && status != 403) return failure;
        String message = "需要登录后才能查看" + what + "（HTTP " + status + "）";
        return new AsmrException(message, status, failure.detail(), failure);
    }

    private static Object parseJson(byte[] response, String label) throws AsmrException {
        try {
            return AsmrJson.parse(response);
        } catch (IOException e) {
            throw new AsmrException(label + "响应解析失败: " + e.getMessage(), -1, null, e);
        }
    }

    private static AsmrPlaylist parsePlaylist(Map<String, Object> map) {
        String id = AsmrJson.firstString(map, "id", "_id", "playlistId", "playlist_id");
        String name = AsmrJson.firstString(map, "name", "title");
        long workCount = AsmrJson.longValue(firstNonNull(map, "works_count", "worksCount", "work_count"), 0L);
        String cover = AsmrJson.firstString(map, "mainCoverUrl", "main_cover_url", "coverUrl", "cover_url");
        String description = AsmrJson.firstString(map, "description", "desc");
        String updatedAt = AsmrJson.firstString(map, "updated_at", "updatedAt");
        String userName = AsmrJson.firstString(map, "user_name", "userName");
        return new AsmrPlaylist(
                nullToEmpty(id),
                nullToEmpty(name),
                Math.max(0L, workCount),
                nullToEmpty(cover),
                nullToEmpty(description),
                nullToEmpty(updatedAt),
                nullToEmpty(userName));
    }

    private AsmrPage<AsmrWork> parseWorksResponse(byte[] response, int requestedPage, int requestedSize, String label)
            throws IOException {
        Object parsed;
        try {
            parsed = AsmrJson.parse(response);
        } catch (IOException e) {
            throw new AsmrException(label + "响应解析失败: " + e.getMessage(), -1, null, e);
        }
        Map<String, Object> root = AsmrJson.object(parsed);
        if (root == null) throw new AsmrException(label + "响应格式错误（顶层不是 JSON 对象）", -1);

        List<AsmrWork> items = new ArrayList<>();
        List<Object> works = AsmrJson.array(root.get("works"));
        if (works != null) {
            for (Object raw : works) {
                Map<String, Object> map = AsmrJson.object(raw);
                if (map == null) continue;
                AsmrWork work = parseWork(map);
                if (work.id() <= 0) continue;
                items.add(work);
                cacheWork(work);
            }
        }

        Map<String, Object> pagination = AsmrJson.object(root.get("pagination"));
        int page = requestedPage;
        int pageSize = requestedSize;
        long totalCount = -1L;
        if (pagination != null) {
            // 服务端 pagination 字段是 JSON 数字，必须按 Object 读（旧实现按字符串读会把数字
            // 当成缺失而回退请求值，导致以请求的 pageSize 覆盖服务端返回的实际 pageSize）。
            page = AsmrJson.intValue(firstNonNull(pagination, "currentPage", "current_page", "page"), requestedPage);
            pageSize = AsmrJson.intValue(firstNonNull(pagination, "pageSize", "page_size"), requestedSize);
            totalCount = AsmrJson.longValue(firstNonNull(pagination, "totalCount", "total_count", "total"), -1L);
            if (page <= 0) page = requestedPage;
            if (pageSize <= 0) pageSize = requestedSize;
        }
        return new AsmrPage<>(items, page, pageSize, totalCount);
    }

    private AsmrWork parseWork(Map<String, Object> map) {
        long id = AsmrJson.longValue(map.get("id"), -1L);
        String title = nullToEmpty(AsmrJson.string(map.get("title")));
        String circle = AsmrJson.string(map.get("name"));
        Map<String, Object> circleObject = AsmrJson.object(map.get("circle"));
        long circleId = AsmrJson.longValue(map.get("circle_id"), 0L);
        if (circleId <= 0 && circleObject != null) {
            circleId = AsmrJson.longValue(circleObject.get("id"), 0L);
        }
        if (isBlank(circle) && circleObject != null) {
            circle = AsmrJson.string(circleObject.get("name"));
        }
        List<String> tags = parseTags(map.get("tags"));
        List<AsmrVa> voiceActors = parseVoiceActors(map.get("vas"));
        List<String> vas = new ArrayList<>(voiceActors.size());
        for (AsmrVa va : voiceActors) {
            if (va.isValid()) vas.add(va.name());
        }
        String cover = AsmrJson.firstString(map, "mainCoverUrl", "main_cover_url");
        if (isBlank(cover)) cover = coverUrl(id, "main");
        String thumbnail = AsmrJson.firstString(map, "thumbnailCoverUrl", "thumbnail_cover_url", "samCoverUrl", "sam_cover_url");
        if (isBlank(thumbnail)) thumbnail = coverUrl(id, "240x240");
        return new AsmrWork(
                id,
                title,
                nullToEmpty(circle),
                tags,
                cover,
                thumbnail,
                nullToEmpty(AsmrJson.firstString(map, "release")),
                nullToEmpty(AsmrJson.firstString(map, "create_date", "createDate")),
                Math.max(0L, AsmrJson.longValue(map.get("dl_count"), 0L)),
                AsmrJson.doubleValue(map.get("rate_average_2dp"), 0d),
                AsmrJson.booleanValue(map.get("nsfw"), false),
                AsmrJson.booleanValue(map.get("has_subtitle"), false),
                vas,
                nullToEmpty(AsmrJson.firstString(map, "source_id", "sourceId")),
                nullToEmpty(AsmrJson.firstString(map, "source_type", "sourceType")),
                circleId,
                voiceActors,
                // v23：price 兼容数字 / 数字字符串（longValue 均支持），缺失 -1；
                // age_category_string 缺失为空串（detail 合成元数据也走旧构造器默认值）。
                AsmrJson.longValue(map.get("price"), -1L),
                nullToEmpty(AsmrJson.firstString(map, "age_category_string", "ageCategory")),
                // v26：duration 为音频总时长（秒），兼容数字 / 数字字符串，缺失 -1。
                AsmrJson.longValue(map.get("duration"), -1L));
    }

    private static List<String> parseTags(Object rawTags) {
        List<Object> array = AsmrJson.array(rawTags);
        if (array == null) return List.of();
        List<String> tags = new ArrayList<>(array.size());
        for (Object raw : array) {
            if (raw instanceof String text) {
                if (!text.isBlank()) tags.add(text);
                continue;
            }
            Map<String, Object> tag = AsmrJson.object(raw);
            if (tag == null) continue;
            String name = AsmrJson.string(tag.get("name"));
            if (isBlank(name)) name = tagI18nName(AsmrJson.object(tag.get("i18n")));
            if (!isBlank(name)) tags.add(name);
        }
        return tags;
    }

    private static String tagI18nName(Map<String, Object> i18n) {
        if (i18n == null) return null;
        for (String key : new String[]{"zh-cn", "en-us", "ja-jp"}) {
            Map<String, Object> locale = AsmrJson.object(i18n.get(key));
            String name = locale == null ? null : AsmrJson.string(locale.get("name"));
            if (!isBlank(name)) return name;
        }
        for (Object value : i18n.values()) {
            Map<String, Object> locale = AsmrJson.object(value);
            String name = locale == null ? null : AsmrJson.string(locale.get("name"));
            if (!isBlank(name)) return name;
        }
        return null;
    }

    /**
     * 解析 {@code vas} 数组：元素可为字符串（只有名字）或对象
     * {@code {"id":"<uuid>","name":"..."}}。id 是 UUID 字符串，缺失为空串。
     */
    private static List<AsmrVa> parseVoiceActors(Object rawVas) {
        List<Object> array = AsmrJson.array(rawVas);
        if (array == null) return List.of();
        List<AsmrVa> voiceActors = new ArrayList<>(array.size());
        for (Object raw : array) {
            if (raw instanceof String text) {
                if (!text.isBlank()) voiceActors.add(new AsmrVa("", text));
                continue;
            }
            Map<String, Object> va = AsmrJson.object(raw);
            if (va == null) continue;
            String name = AsmrJson.string(va.get("name"));
            String id = AsmrJson.string(va.get("id"));
            if (isBlank(name) && isBlank(id)) continue;
            voiceActors.add(new AsmrVa(id, name));
        }
        return voiceActors;
    }

    // ------------------------------------------------------------------
    // 详情（tracks 树）解析
    // ------------------------------------------------------------------

    private static final class Collector {
        private final List<AsmrAudioFile> audioFiles = new ArrayList<>();
        private final List<AsmrTextFile> textFiles = new ArrayList<>();
        private final List<AsmrFile> allFiles = new ArrayList<>();
        private final Set<String> folderPaths = new LinkedHashSet<>();
        private String workTitle = "";
    }

    private static void walkNodes(List<Object> nodes, Collector collector, int depth, String folder)
            throws AsmrException {
        if (depth > MAX_TRACK_DEPTH) {
            throw new AsmrException("目录树层级超过上限 " + MAX_TRACK_DEPTH, -1);
        }
        for (Object raw : nodes) {
            Map<String, Object> node = AsmrJson.object(raw);
            if (node == null) continue;
            String type = lower(AsmrJson.string(node.get("type")));
            String title = AsmrJson.string(node.get("title"));
            String nodeWorkTitle = AsmrJson.string(node.get("workTitle"));
            if (collector.workTitle.isEmpty() && !isBlank(nodeWorkTitle)) {
                collector.workTitle = nodeWorkTitle;
            }
            List<Object> children = AsmrJson.array(node.get("children"));
            boolean folderNode = "folder".equals(type) || (children != null && !children.isEmpty());
            if (folderNode) {
                String childPath = childFolder(folder, title);
                if (!childPath.isEmpty()) collector.folderPaths.add(childPath);
                if (children != null && !children.isEmpty()) {
                    walkNodes(children, collector, depth + 1, childPath);
                }
                // 空目录也保留在 folderPaths 中（尽力完整还原服务端目录结构）。
                continue;
            }

            String hash = AsmrJson.string(node.get("hash"));
            long size = AsmrJson.longValue(node.get("size"), -1L);
            String streamUrl = AsmrJson.string(node.get("mediaStreamUrl"));
            String downloadUrl = AsmrJson.string(node.get("mediaDownloadUrl"));
            String url = isBlank(streamUrl) ? downloadUrl : streamUrl;
            String kind = classifyFileType(type, title);
            collector.allFiles.add(new AsmrFile(kind, title, hash,
                    isBlank(url) ? null : url, size, folder,
                    isBlank(downloadUrl) ? null : downloadUrl));
            if (AsmrFile.TYPE_AUDIO.equals(kind)) {
                if (isBlank(url)) continue; // 没有可用地址的节点无法播放，但仍保留在 allFiles 中
                collector.audioFiles.add(new AsmrAudioFile(idFromHash(hash), hash, title, url, size, folder));
            } else if (AsmrFile.TYPE_TEXT.equals(kind)) {
                if (isBlank(url)) continue;
                collector.textFiles.add(new AsmrTextFile(hash, title, url, size, folder));
            }
            // image / pdf / other 只进入 allFiles（不参与播放，但 UI 可完整展示）。
        }
    }

    /** 按服务端 type + 扩展名归类通用文件类别。 */
    private static String classifyFileType(String type, String title) {
        if ("audio".equals(type)) return AsmrFile.TYPE_AUDIO;
        if ("text".equals(type)) return AsmrFile.TYPE_TEXT;
        if ("image".equals(type)) return AsmrFile.TYPE_IMAGE;
        String extension = extensionOf(title);
        if (extension != null) {
            if (PDF_EXTENSIONS.contains(extension)) return AsmrFile.TYPE_PDF;
            if (AUDIO_EXTENSIONS.contains(extension)) return AsmrFile.TYPE_AUDIO;
            if (TEXT_EXTENSIONS.contains(extension)) return AsmrFile.TYPE_TEXT;
            if (IMAGE_EXTENSIONS.contains(extension)) return AsmrFile.TYPE_IMAGE;
        }
        return AsmrFile.TYPE_OTHER;
    }

    /** 计算子节点所在的相对目录；标题为空时沿用父目录。 */
    private static String childFolder(String parent, String title) {
        if (isBlank(title)) return parent;
        return isBlank(parent) ? title.trim() : parent + "/" + title.trim();
    }

    private static long idFromHash(String hash) {
        if (isBlank(hash)) return -1L;
        int slash = hash.lastIndexOf('/');
        String tail = (slash >= 0 ? hash.substring(slash + 1) : hash).trim();
        try {
            return Long.parseLong(tail);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private static String extensionOf(String title) {
        if (title == null || title.isEmpty()) return null;
        int dot = title.lastIndexOf('.');
        if (dot < 0 || dot == title.length() - 1) return null;
        return title.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static boolean isAudioExtension(String title) {
        String extension = extensionOf(title);
        return extension != null && AUDIO_EXTENSIONS.contains(extension);
    }

    private AsmrWork synthesizedWork(long workId, String title) {
        // 匿名 GET /works/{id} 实测返回 401，详情接口只给 tracks；因此没有列表快照时只能
        // 用 tracks 里的 workTitle 拼一个最小元数据对象，封面走固定规则。
        return new AsmrWork(
                workId,
                nullToEmpty(title),
                "",
                List.of(),
                coverUrl(workId, "main"),
                coverUrl(workId, "240x240"),
                "",
                "",
                0L,
                0d,
                false,
                false,
                List.of(),
                "",
                "",
                0L,
                List.of());
    }

    private String coverUrl(long workId, String type) {
        return currentBaseUrl() + "/cover/" + workId + ".jpg?type=" + type;
    }

    private void cacheWork(AsmrWork work) {
        if (work.id() <= 0) return;
        synchronized (workCache) {
            workCache.put(work.id(), work);
        }
    }

    private AsmrWork lookupWork(long workId) {
        synchronized (workCache) {
            return workCache.get(workId);
        }
    }

    // ------------------------------------------------------------------
    // HTTP 执行
    // ------------------------------------------------------------------

    private byte[] execute(URI target, String method, byte[] payload, boolean expectJson, int limit) throws IOException {
        return executeWithOrigin(target, method, payload, expectJson, limit, endpoint);
    }

    /**
     * 同 {@link #execute(URI, String, byte[], boolean, int)}，但 token 同源判断使用显式
     * {@code authOrigin}（detail 的 auto 域名回退用：临时请求其它候选域时仍只向该候选域发 token）。
     */
    private byte[] executeWithOrigin(URI target, String method, byte[] payload, boolean expectJson, int limit,
                                     ApiEndpoint authOrigin) throws IOException {
        ensureOpen();
        String currentMethod = method;
        byte[] currentPayload = payload;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpURLConnection connection = openConnection(target, expectJson, timeoutMs, true, authOrigin);
            try {
                connection.setRequestMethod(currentMethod);
                if (currentPayload != null) {
                    connection.setDoOutput(true);
                    connection.setFixedLengthStreamingMode(currentPayload.length);
                    connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    try (OutputStream out = connection.getOutputStream()) {
                        out.write(currentPayload);
                    }
                }
                int status = connection.getResponseCode();
                if (isRedirect(status)) {
                    String location = connection.getHeaderField("Location");
                    if (isBlank(location)) {
                        throw new AsmrException("HTTP " + status + " 重定向缺少 Location", status);
                    }
                    URI next;
                    try {
                        next = target.resolve(location.trim());
                    } catch (IllegalArgumentException e) {
                        throw new AsmrException("重定向地址无效", status, null, e);
                    }
                    requireHttp(next, status);
                    if (status == 301 || status == 302 || status == 303) {
                        if (!"GET".equals(currentMethod)) {
                            currentMethod = "GET";
                            currentPayload = null;
                        }
                    }
                    target = next;
                    continue;
                }
                if (status < 200 || status > 299) {
                    byte[] errorBody = readLimited(connection.getErrorStream(), ERROR_BODY_LIMIT);
                    throw httpFailure(status, errorBody);
                }
                long contentLength = connection.getContentLengthLong();
                if (contentLength > limit) {
                    throw new AsmrException("响应体过大: " + contentLength + " 字节，上限 " + limit, -1);
                }
                return readLimited(connection.getInputStream(), limit);
            } catch (SocketTimeoutException e) {
                throw new AsmrException("请求超时（" + timeoutMs + " ms）: " + safeHost(target), -1, null, e);
            } catch (AsmrException e) {
                throw e;
            } catch (IOException e) {
                throw new AsmrException("网络请求失败: " + safeHost(target) + " - " + shorten(e.getMessage(), 160), -1, null, e);
            } finally {
                connection.disconnect();
            }
        }
        throw new AsmrException("重定向次数超过 " + MAX_REDIRECTS, -1);
    }

    private HttpURLConnection openConnection(URI target, boolean expectJson) throws IOException {
        return openConnection(target, expectJson, timeoutMs, true);
    }

    private HttpURLConnection openConnection(URI target, boolean expectJson, int effectiveTimeoutMs, boolean allowToken)
            throws IOException {
        return openConnection(target, expectJson, effectiveTimeoutMs, allowToken, endpoint);
    }

    private HttpURLConnection openConnection(URI target, boolean expectJson, int effectiveTimeoutMs, boolean allowToken,
                                             ApiEndpoint authOrigin) throws IOException {
        URL url = target.toURL();
        // 确定性代理：显式覆盖 > systemProxy（ProxySelector，再退 Windows 注册表）> 直连。
        // API 与 CDN 请求使用同一策略；token 是否附带仍只由 isApiOrigin 决定（探测请求不受影响）。
        URLConnection raw = url.openConnection(resolveProxy(target));
        if (!(raw instanceof HttpURLConnection connection)) {
            throw new AsmrException("不支持的协议: " + target.getScheme(), -1);
        }
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setConnectTimeout(effectiveTimeoutMs);
        connection.setReadTimeout(effectiveTimeoutMs);
        connection.setRequestProperty("User-Agent", USER_AGENT);
        connection.setRequestProperty("Accept", expectJson ? "application/json" : "image/*,*/*;q=0.8");
        connection.setRequestProperty("Accept-Encoding", "identity");
        String currentToken = token;
        if (allowToken && !isBlank(currentToken) && isApiOrigin(target, authOrigin)) {
            connection.setRequestProperty("Authorization", "Bearer " + currentToken);
        }
        return connection;
    }

    private URI requireHttpUri(String text) throws AsmrException {
        URI uri;
        try {
            uri = URI.create(text);
        } catch (IllegalArgumentException e) {
            throw new AsmrException("URL 无效", -1, null, e);
        }
        requireHttp(uri, -1);
        return uri;
    }

    private static void requireHttp(URI uri, int status) throws AsmrException {
        String scheme = uri.getScheme();
        boolean http = scheme != null
                && ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme));
        if (!http || uri.getHost() == null) {
            throw new AsmrException("只支持 http(s) 地址: " + String.valueOf(scheme), status);
        }
    }

    private boolean isApiOrigin(URI uri) {
        return isApiOrigin(uri, endpoint);
    }

    private static boolean isApiOrigin(URI uri, ApiEndpoint origin) {
        String host = uri.getHost();
        if (host == null || !host.equalsIgnoreCase(origin.host())) return false;
        return effectivePort(uri) == origin.port();
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) return uri.getPort();
        String scheme = uri.getScheme();
        if ("https".equalsIgnoreCase(scheme)) return 443;
        if ("http".equalsIgnoreCase(scheme)) return 80;
        return -1;
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static byte[] readLimited(InputStream input, int limit) throws IOException {
        if (input == null) return new byte[0];
        try (InputStream in = input) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(limit, 64 * 1024));
            byte[] buffer = new byte[16 * 1024];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > limit) {
                    throw new AsmrException("响应体超过上限 " + limit + " 字节", -1);
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static AsmrException httpFailure(int status, byte[] body) {
        String detail = extractErrorDetail(body);
        StringBuilder message = new StringBuilder("ASMR.ONE HTTP ").append(status);
        if (detail != null) {
            message.append(": ").append(detail);
        } else if (status == 401 || status == 403) {
            message.append(": 需要有效登录 token 才能访问");
        } else if (status == 404) {
            message.append(": 资源不存在");
        } else if (status >= 500) {
            message.append(": 服务端错误");
        }
        return new AsmrException(message.toString(), status, detail);
    }

    private static String extractErrorDetail(byte[] body) {
        if (body == null || body.length == 0) return null;
        try {
            Object parsed = AsmrJson.parse(body, new AsmrJson.Limits(ERROR_BODY_LIMIT, 8, 256, 4096));
            Map<String, Object> object = AsmrJson.object(parsed);
            if (object != null) {
                String error = AsmrJson.string(object.get("error"));
                if (!isBlank(error)) return sanitize(error);
                List<Object> errors = AsmrJson.array(object.get("errors"));
                if (errors != null) {
                    for (Object raw : errors) {
                        Map<String, Object> entry = AsmrJson.object(raw);
                        String message = entry == null ? null : AsmrJson.string(entry.get("msg"));
                        if (!isBlank(message)) return sanitize(message);
                    }
                }
                return null;
            }
        } catch (IOException ignored) {
            // 错误体不是 JSON：退回纯文本摘要。
        }
        return sanitize(new String(body, StandardCharsets.UTF_8));
    }

    private static String sanitize(String text) {
        if (text == null) return null;
        StringBuilder builder = new StringBuilder(Math.min(text.length(), MAX_ERROR_DETAIL));
        boolean lastSpace = false;
        for (int i = 0; i < text.length() && builder.length() < MAX_ERROR_DETAIL; i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                if (!lastSpace) {
                    builder.append(' ');
                    lastSpace = true;
                }
            } else {
                builder.append(c);
                lastSpace = c == ' ';
            }
        }
        String result = builder.toString().trim();
        return result.isEmpty() ? null : result;
    }

    private static String shorten(String text, int max) {
        if (text == null) return "未知错误";
        String oneLine = text.replace('\r', ' ').replace('\n', ' ').trim();
        return oneLine.length() <= max ? oneLine : oneLine.substring(0, max) + "...";
    }

    private static String safeHost(URI uri) {
        try {
            String host = uri.getHost();
            return host == null ? "未知主机" : host;
        } catch (RuntimeException e) {
            return "未知主机";
        }
    }

    private static String percentEncode(String text) {
        if (text == null) return "";
        StringBuilder builder = new StringBuilder(text.length() + 16);
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
            int value = b & 0xff;
            if ((value >= 'a' && value <= 'z') || (value >= 'A' && value <= 'Z')
                    || (value >= '0' && value <= '9')
                    || value == '-' || value == '_' || value == '.' || value == '~') {
                builder.append((char) value);
            } else {
                builder.append('%');
                builder.append(Character.toUpperCase(Character.forDigit((value >> 4) & 0xf, 16)));
                builder.append(Character.toUpperCase(Character.forDigit(value & 0xf, 16)));
            }
        }
        return builder.toString();
    }

    private void ensureOpen() throws AsmrException {
        if (closed) throw new AsmrException("AsmrApi 已关闭，拒绝新请求", -1);
    }

    private static int clampPageSize(int pageSize) {
        if (pageSize <= 0) return DEFAULT_PAGE_SIZE;
        return Math.min(pageSize, MAX_PAGE_SIZE);
    }

    private static Object firstNonNull(Map<String, Object> object, String... keys) {
        if (object == null) return null;
        for (String key : keys) {
            Object value = object.get(key);
            if (value != null) return value;
        }
        return null;
    }

    private static String normalizeToken(String token) {
        if (token == null) return null;
        String trimmed = token.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static boolean isBlank(String text) {
        return text == null || text.isBlank();
    }

    private static String nullToEmpty(String text) {
        return text == null ? "" : text;
    }

    private static String lower(String text) {
        return text == null ? "" : text.toLowerCase(Locale.ROOT);
    }
}
