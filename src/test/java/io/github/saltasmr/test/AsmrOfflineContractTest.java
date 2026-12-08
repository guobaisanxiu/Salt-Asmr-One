package io.github.saltasmr.test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import javax.net.ssl.SSLException;

import io.github.saltasmr.asmr.AsmrApi;
import io.github.saltasmr.asmr.AsmrAudioFile;
import io.github.saltasmr.asmr.AsmrDirNode;
import io.github.saltasmr.asmr.AsmrException;
import io.github.saltasmr.asmr.AsmrFile;
import io.github.saltasmr.asmr.AsmrPage;
import io.github.saltasmr.asmr.AsmrPlaylist;
import io.github.saltasmr.asmr.AsmrTextFile;
import io.github.saltasmr.asmr.AsmrVa;
import io.github.saltasmr.asmr.AsmrWork;
import io.github.saltasmr.asmr.AsmrWorkDetail;
import io.github.saltasmr.asmr.PlaylistMembership;
import io.github.saltasmr.asmr.SearchFilter;
import io.github.saltasmr.plugin.AsmrConfig;
import io.github.saltasmr.plugin.AsmrHistoryStore;

/**
 * 离线 HTTP 契约测试：用测试专用 {@code com.sun.net.httpserver} 起本地 HTTP 服务喂固定
 * JSON，验证列表/分页/搜索、tracks 树与完整文件树、收藏/歌单/标记、媒体鉴权头、
 * 下载器、多域名切换、社团/声优浏览、创建歌单、错误状态、超时、token 作用域与关闭语义。
 *
 * <p>本类只在测试期使用 {@code jdk.httpserver}，主代码仍然只用 {@code java.base}。</p>
 */
public final class AsmrOfflineContractTest {

    private static final byte[] JPEG_BYTES = {
            (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01};

    /** downloadTo fixture：300000 字节确定性内容，便于校验 Range 续传。 */
    private static final byte[] DOWNLOAD_BYTES = new byte[300_000];

    static {
        for (int i = 0; i < DOWNLOAD_BYTES.length; i++) {
            DOWNLOAD_BYTES[i] = (byte) ((i * 31 + 7) & 0xFF);
        }
    }

    private static final String AUTH_TOKEN = "secret-token-123";
    private static final String PLAYLIST_UUID = "550e8400-e29b-41d4-a716-446655440000";
    private static final String PLAYLIST_UUID_2 = "6ba7b810-9dad-11d1-80b4-00c04fd430c8";
    private static final String PLAYLIST_UUID_3 = "7c9e6679-7425-40de-944b-e07fc1f90ae7";
    private static final String VA_UUID = "2072e5eb-e1e1-5fbc-8af5-d118ef8c1d20";
    private static final long CIRCLE_ID = 1005704L;

    /** create-playlist 回查路径用：非 null 时 get-playlists 返回这条“刚创建”的歌单。 */
    private static final AtomicReference<String> replayCreatedPlaylist = new AtomicReference<>();

    private static final AtomicReference<String> apiQuery = new AtomicReference<>();
    private static final AtomicReference<String> apiRawPath = new AtomicReference<>();
    private static final AtomicReference<String> apiMethod = new AtomicReference<>();
    private static final AtomicReference<String> apiBody = new AtomicReference<>();
    private static final AtomicReference<String> apiUserAgent = new AtomicReference<>();
    private static final AtomicReference<String> apiAccept = new AtomicReference<>();
    private static final AtomicReference<String> apiAuthorization = new AtomicReference<>();
    private static final AtomicReference<String> apiContentType = new AtomicReference<>();
    private static final AtomicInteger apiRequestCount = new AtomicInteger();

    private static final AtomicReference<String> cdnAuthorization = new AtomicReference<>();
    private static final AtomicReference<String> cdnUserAgent = new AtomicReference<>();
    private static final AtomicReference<String> cdnAccept = new AtomicReference<>();

    private static final AtomicInteger rangeDownloadRequests = new AtomicInteger();

    /** v0.2.7 重试测试用的按路径计数器。 */
    private static final AtomicInteger tracksRetryOnceHits = new AtomicInteger();
    private static final AtomicInteger tracks500FirstHits = new AtomicInteger();
    private static final AtomicInteger tracks500AlwaysHits = new AtomicInteger();
    private static final AtomicInteger tracksBadJsonHits = new AtomicInteger();
    private static final AtomicInteger flakyPngHits = new AtomicInteger();

    /** v25 列表 GET 公共层重试测试计数器。 */
    private static final AtomicInteger worksRetryOnceHits = new AtomicInteger();
    private static final AtomicInteger works500FirstHits = new AtomicInteger();

    private static int apiPort;
    private static int cdnPort;
    private static String apiOrigin;
    private static String cdnOrigin;
    private static String apiBase;

    private AsmrOfflineContractTest() {
    }

    public static void main(String[] args) throws Exception {
        ExecutorService executor = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "asmr-offline-http");
            thread.setDaemon(true);
            return thread;
        });
        HttpServer apiServer = startServer(AsmrOfflineContractTest::handleApi, executor);
        HttpServer cdnServer = startServer(AsmrOfflineContractTest::handleCdn, executor);
        try {
            apiPort = apiServer.getAddress().getPort();
            cdnPort = cdnServer.getAddress().getPort();
            apiOrigin = "http://127.0.0.1:" + apiPort;
            cdnOrigin = "http://127.0.0.1:" + cdnPort;
            apiBase = apiOrigin + "/api";
            System.out.println("fixture API  : " + apiBase);
            System.out.println("fixture CDN  : " + cdnOrigin);

            testWorks();
            testWorksDefaults();
            testWorksWithoutPagination();
            testSearch();
            testPopular();
            testDetail();
            testDetailReusesListMetadata();
            testDetailErrors();
            testHttpErrors();
            testBadJsonAndHugeBody();
            testTimeout();
            testRedirectsAndTokenScope();
            testBinaryFetchAndInvalidUrls();
            testReview();
            testPlaylists();
            testPlaylistWorks();
            testSearchFilter();
            testMediaHeadersFor();
            testWorksFilter();
            testCircleAndVaWorks();
            testCreatePlaylist();
            testMarkStatus();
            testDeleteReview();
            testPlaylistMembershipOps();
            testDetailAllFiles();
            testDomainConfiguration();
            testDomainFailover();
            testDomainRequestFailover();
            testRetryReliability();
            testDownloadTo();
            testClosedClient();
        } finally {
            try {
                apiServer.stop(0);
                cdnServer.stop(0);
            } finally {
                executor.shutdownNow();
            }
        }
        AsmrTestSupport.finish("AsmrOfflineContractTest");
    }

    private static HttpServer startServer(com.sun.net.httpserver.HttpHandler handler, ExecutorService executor)
            throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.createContext("/", handler);
        server.setExecutor(executor);
        server.start();
        return server;
    }

    // ------------------------------------------------------------------
    // fixtures
    // ------------------------------------------------------------------

    private static void handleApi(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String rawPath = exchange.getRequestURI().getRawPath();
        String query = exchange.getRequestURI().getRawQuery();
        String method = exchange.getRequestMethod();
        apiRequestCount.incrementAndGet();
        apiRawPath.set(rawPath);
        apiQuery.set(query);
        apiMethod.set(method);
        apiUserAgent.set(exchange.getRequestHeaders().getFirst("User-Agent"));
        apiAccept.set(exchange.getRequestHeaders().getFirst("Accept"));
        apiAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
        apiContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
        String body = readAll(exchange.getRequestBody());
        apiBody.set(body);
        try {
            if (path.equals("/api/works")) {
                Map<String, String> params = parseQuery(query);
                int page = asInt(params.get("page"), 1);
                int pageSize = asInt(params.get("pageSize"), 20);
                if (page == 400) {
                    sendJson(exchange, 400,
                            "{\"errors\":[{\"value\":\"0\",\"msg\":\"Invalid value\",\"param\":\"page\","
                                    + "\"location\":\"query\"}],\"error\":\"page: Invalid value\"}");
                } else if (page == 333) {
                    sleep(1500);
                    sendJson(exchange, 200, worksJson(1, 5, 42));
                } else if (page == 404) {
                    sendJson(exchange, 404, "{\"error\":\"work not found\"}");
                } else if (page == 500) {
                    sendJson(exchange, 500, "{\"error\":\"boom: backend exploded\"}");
                } else if (page == 777) {
                    sendRaw(exchange, 200, "application/json; charset=utf-8",
                            "<html>not json at all</html>".getBytes(StandardCharsets.UTF_8));
                } else if (page == 888) {
                    sendJson(exchange, 200, "{\"works\":[" + workJson1() + "," + workJson2() + "]}");
                } else if (page == 446) {
                    // 服务端返回与请求不同的 currentPage/pageSize/totalCount，用于校验映射。
                    sendJson(exchange, 200, worksJson(9, 25, 1000));
                } else if (page == 449) {
                    // v23：price 为数字字符串时也要解析。
                    sendJson(exchange, 200, "{\"works\":[{\"id\":103,\"title\":\"作品C\","
                            + "\"price\":\"550\",\"age_category_string\":\"general\"}],"
                            + "\"pagination\":{\"currentPage\":1,\"pageSize\":5,\"totalCount\":1}}");
                } else if (page == 450) {
                    // v26：duration 为数字字符串时也要解析。
                    sendJson(exchange, 200, "{\"works\":[{\"id\":104,\"title\":\"作品D\","
                            + "\"duration\":\"1234\"}],"
                            + "\"pagination\":{\"currentPage\":1,\"pageSize\":5,\"totalCount\":1}}");
                } else if (page == 555) {
                    // v25：首次响应先回 200 头再提前断体（模拟握手瞬断/连接中断），第二次成功。
                    if (worksRetryOnceHits.incrementAndGet() == 1) {
                        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                        exchange.sendResponseHeaders(200, 100);
                        OutputStream output = exchange.getResponseBody();
                        try {
                            output.write('{');
                            output.flush();
                        } catch (IOException ignored) {
                            // 故意提前断开。
                        } finally {
                            try {
                                output.close();
                            } catch (IOException ignored) {
                                // 故意提前断开。
                            }
                        }
                        return;
                    }
                    sendJson(exchange, 200, worksJson(page, pageSize, 42));
                } else if (page == 556) {
                    // v25：首次 5xx，第二次成功。
                    if (works500FirstHits.incrementAndGet() == 1) {
                        sendJson(exchange, 500, "{\"error\":\"transient 500\"}");
                        return;
                    }
                    sendJson(exchange, 200, worksJson(page, pageSize, 42));
                } else if (page == 999) {
                    String huge = "{\"works\":[],\"pagination\":{},\"pad\":\"" + "x".repeat(9 * 1024 * 1024) + "\"}";
                    sendRaw(exchange, 200, "application/json; charset=utf-8",
                            huge.getBytes(StandardCharsets.UTF_8));
                } else {
                    sendJson(exchange, 200, worksJson(page, pageSize, 42));
                }
                return;
            }
            if (path.startsWith("/api/search/")) {
                sendJson(exchange, 200, worksJson(1, 5, 1));
                return;
            }
            if (path.equals("/api/recommender/popular")) {
                if (!"POST".equals(method)) {
                    sendJson(exchange, 405, "{\"error\":\"POST required\"}");
                } else {
                    sendJson(exchange, 200, worksJson(3, 5, 100));
                }
                return;
            }
            if (path.equals("/api/review")) {
                if (apiAuthorization.get() == null) {
                    sendJson(exchange, 401, "{\"error\":\"No authorization token was found\"}");
                    return;
                }
                if ("PUT".equals(method)) {
                    sendJson(exchange, 200, "{\"result\":true}");
                    return;
                }
                Map<String, String> params = parseQuery(query);
                if ("DELETE".equals(method)) {
                    // 0.2.9 修正：DELETE /review?work_id=<id>（query 参数，不是路径段）。
                    int workId = asInt(params.getOrDefault("work_id", ""), -1);
                    if (workId == 404) {
                        sendJson(exchange, 404, "{\"error\":\"未找到该音声\"}");
                    } else if (workId == 500) {
                        sendJson(exchange, 500, "{\"error\":\"delete failed\"}");
                    } else if (workId <= 0) {
                        sendJson(exchange, 500, "{\"error\":\"missing work_id\"}");
                    } else {
                        sendJson(exchange, 200, "{\"result\":true}");
                    }
                    return;
                }
                int page = asInt(params.get("page"), 1);
                if (page == 444) {
                    sendJson(exchange, 200, worksJsonNoTotal(444, 5));
                } else if (page == 447) {
                    sendJson(exchange, 200, worksJson(9, 25, 1000));
                } else {
                    sendJson(exchange, 200, worksJson(page, asInt(params.get("pageSize"), 20), 42));
                }
                return;
            }
            if (path.equals("/api/works/1683351") || path.equals("/api/works/1683352")) {
                if (apiAuthorization.get() == null) {
                    sendJson(exchange, 401, "{\"error\":\"No authorization token was found\"}");
                    return;
                }
                if (path.endsWith("1683351")) {
                    sendJson(exchange, 200,
                            "{\"id\":1683351,\"progress\":\"listening\",\"review\":{\"progress\":\"listening\"}}");
                } else {
                    sendJson(exchange, 200, "{\"id\":1683352}");
                }
                return;
            }
            if (path.equals("/api/playlist/get-playlists")) {
                if (apiAuthorization.get() == null) {
                    sendJson(exchange, 401, "{\"error\":\"No authorization token was found\"}");
                    return;
                }
                String replay = replayCreatedPlaylist.get();
                if (replay != null) {
                    sendJson(exchange, 200, "{\"playlists\":["
                            + "{\"id\":\"" + PLAYLIST_UUID_3 + "\",\"name\":\"" + replay + "\",\"works_count\":0}"
                            + "],\"pagination\":{\"page\":1,\"pageSize\":20,\"totalCount\":1}}");
                    return;
                }
                sendJson(exchange, 200, "{\"playlists\":["
                        + "{\"id\":\"" + PLAYLIST_UUID + "\",\"name\":\"我的收藏\",\"works_count\":12,"
                        + "\"mainCoverUrl\":\"https://api.asmr.one/api/cover/playlist.jpg\","
                        + "\"description\":\"收藏的作品\",\"updated_at\":\"2026-12-01T10:00:00Z\","
                        + "\"user_name\":\"tester\"},"
                        + "{\"id\":\"" + PLAYLIST_UUID_2 + "\",\"name\":\"助眠\"}"
                        + "],\"pagination\":{\"page\":1,\"pageSize\":20,\"totalCount\":2}}");
                return;
            }
            if (path.equals("/api/playlist/get-playlist-works")) {
                if (apiAuthorization.get() == null) {
                    sendJson(exchange, 401, "{\"error\":\"No authorization token was found\"}");
                    return;
                }
                Map<String, String> params = parseQuery(query);
                String id = params.getOrDefault("id", "");
                if (!id.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) {
                    sendJson(exchange, 400, "{\"errors\":[{\"value\":\"" + id
                            + "\",\"msg\":\"Invalid value\",\"param\":\"id\",\"location\":\"query\"}],"
                            + "\"error\":\"id: Invalid value\"}");
                    return;
                }
                int page = asInt(params.get("page"), 1);
                if (page == 444) {
                    sendJson(exchange, 200, worksJsonNoTotal(444, 5));
                } else if (page == 447) {
                    sendJson(exchange, 200, worksJson(9, 25, 1000));
                } else {
                    sendJson(exchange, 200, worksJson(page, asInt(params.get("pageSize"), 20), 7));
                }
                return;
            }
            if (path.equals("/api/playlist/add-works-to-playlist")
                    || path.equals("/api/playlist/remove-works-from-playlist")) {
                if (apiAuthorization.get() == null) {
                    sendJson(exchange, 401, "{\"error\":\"No authorization token was found\"}");
                    return;
                }
                if (!"POST".equals(method)) {
                    sendJson(exchange, 405, "{\"error\":\"POST required\"}");
                    return;
                }
                sendJson(exchange, 200, "{\"result\":true}");
                return;
            }
            if (path.equals("/api/playlist/get-work-exist-status-in-my-playlists")) {
                if (apiAuthorization.get() == null) {
                    sendJson(exchange, 401, "{\"error\":\"No authorization token was found\"}");
                    return;
                }
                sendJson(exchange, 200, "{\"playlists\":["
                        + "{\"id\":\"" + PLAYLIST_UUID + "\",\"name\":\"我的收藏\",\"works_count\":3,\"exist\":true},"
                        + "{\"id\":\"" + PLAYLIST_UUID_2 + "\",\"name\":\"__SYS_PLAYLIST_LIKED\","
                        + "\"works_count\":0,\"exist\":false}"
                        + "],\"pagination\":{\"page\":2,\"pageSize\":20,\"totalCount\":2}}");
                return;
            }
            if (path.equals("/api/playlist/create-playlist")) {
                if (apiAuthorization.get() == null) {
                    sendJson(exchange, 401, "{\"error\":\"No authorization token was found\"}");
                    return;
                }
                if (!"POST".equals(method)) {
                    sendJson(exchange, 405, "{\"error\":\"POST required\"}");
                    return;
                }
                String name = "";
                String payload = apiBody.get();
                int nameStart = payload == null ? -1 : payload.indexOf("\"name\":\"");
                if (nameStart >= 0) {
                    int from = nameStart + "\"name\":\"".length();
                    int to = payload.indexOf('"', from);
                    if (to > from) name = payload.substring(from, to);
                }
                if (name.equals("回查歌单")) {
                    replayCreatedPlaylist.set(name);
                    sendJson(exchange, 200, "{\"result\":true}");
                    return;
                }
                sendJson(exchange, 200, "{\"id\":\"" + PLAYLIST_UUID_3 + "\",\"name\":\"" + name
                        + "\",\"works_count\":0}");
                return;
            }
            if (path.equals("/api/circles/" + CIRCLE_ID + "/works")) {
                Map<String, String> params = parseQuery(query);
                sendJson(exchange, 200, worksJson(asInt(params.get("page"), 1), asInt(params.get("pageSize"), 20), 175));
                return;
            }
            if (path.equals("/api/vas/" + VA_UUID + "/works")) {
                Map<String, String> params = parseQuery(query);
                sendJson(exchange, 200, worksJson(asInt(params.get("page"), 1), asInt(params.get("pageSize"), 20), 372));
                return;
            }
            if (path.equals("/api/tracks/321")) {
                sendJson(exchange, 200, richTracksJson());
                return;
            }
            if (path.equals("/api/tracks/123") || path.equals("/api/tracks/101")) {
                sendJson(exchange, 200, path.endsWith("/123") ? tracksJson() : tracksJson101());
                return;
            }
            if (path.equals("/api/tracks/404")) {
                sendJson(exchange, 404, "{\"error\":\"未找到该音声\"}");
                return;
            }
            if (path.equals("/api/tracks/999")) {
                sendJson(exchange, 200, deepTracksJson());
                return;
            }
            if (path.equals("/api/tracks/5001")) {
                if (tracksRetryOnceHits.incrementAndGet() == 1) {
                    // 先返回 200 头再提前断开响应体：客户端读到 EOF（应用层可重试），
                    // 避免 JDK 对“未收到响应”的 GET 做内部透明重试而掩盖重试计数。
                    exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                    exchange.sendResponseHeaders(200, 100);
                    OutputStream output = exchange.getResponseBody();
                    try {
                        output.write('[');
                        output.flush();
                    } catch (IOException ignored) {
                        // 故意提前断开。
                    } finally {
                        try {
                            output.close();
                        } catch (IOException ignored) {
                            // 故意提前断开。
                        }
                    }
                    return;
                }
                sendJson(exchange, 200, tracksJson101());
                return;
            }
            if (path.equals("/api/tracks/5002")) {
                if (tracks500FirstHits.incrementAndGet() == 1) {
                    sendJson(exchange, 500, "{\"error\":\"transient 500\"}");
                    return;
                }
                sendJson(exchange, 200, tracksJson101());
                return;
            }
            if (path.equals("/api/tracks/5003")) {
                tracks500AlwaysHits.incrementAndGet();
                sendJson(exchange, 500, "{\"error\":\"always 500\"}");
                return;
            }
            if (path.equals("/api/tracks/7771")) {
                tracksBadJsonHits.incrementAndGet();
                sendRaw(exchange, 200, "application/json; charset=utf-8",
                        "not-json".getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (path.equals("/api/flaky.png")) {
                if (flakyPngHits.incrementAndGet() == 1) {
                    exchange.getResponseHeaders().set("Content-Type", "image/jpeg");
                    exchange.sendResponseHeaders(200, 100);
                    OutputStream output = exchange.getResponseBody();
                    try {
                        output.write(JPEG_BYTES, 0, 2);
                        output.flush();
                    } catch (IOException ignored) {
                        // 故意提前断开。
                    } finally {
                        try {
                            output.close();
                        } catch (IOException ignored) {
                            // 故意提前断开。
                        }
                    }
                    return;
                }
                sendRaw(exchange, 200, "image/jpeg", JPEG_BYTES);
                return;
            }
            if (path.equals("/api/redirect")) {
                exchange.getResponseHeaders().set("Location", "/api/works?page=7&pageSize=5");
                exchange.sendResponseHeaders(302, -1);
                return;
            }
            if (path.equals("/api/redirect-cdn")) {
                exchange.getResponseHeaders().set("Location", cdnOrigin + "/cover.jpg");
                exchange.sendResponseHeaders(302, -1);
                return;
            }
            if (path.startsWith("/api/cover/")) {
                sendRaw(exchange, 200, "image/jpeg", JPEG_BYTES);
                return;
            }
            if (path.equals("/api/download/ok")) {
                sendRaw(exchange, 200, "application/octet-stream", DOWNLOAD_BYTES);
                return;
            }
            if (path.equals("/api/download/auth")) {
                if (apiAuthorization.get() == null) {
                    sendJson(exchange, 401, "{\"error\":\"No authorization token was found\"}");
                    return;
                }
                sendRaw(exchange, 200, "application/octet-stream", DOWNLOAD_BYTES);
                return;
            }
            if (path.equals("/api/download/notfound")) {
                sendJson(exchange, 404, "{\"error\":\"file not found\"}");
                return;
            }
            if (path.equals("/api/download/redirect-cdn")) {
                exchange.getResponseHeaders().set("Location", cdnOrigin + "/download.jpg");
                exchange.sendResponseHeaders(302, -1);
                return;
            }
            if (path.equals("/api/download/range")) {
                handleRangeDownload(exchange);
                return;
            }
            if (path.equals("/api/download/slow")) {
                sleep(900);
                sendRaw(exchange, 200, "application/octet-stream", DOWNLOAD_BYTES);
                return;
            }
            sendJson(exchange, 404, "{\"error\":\"unknown endpoint\"}");
        } catch (IOException ignored) {
            // 超大响应 / 超时 / 短读测试中客户端可能提前断开，fixture 静默收尾即可。
        } catch (RuntimeException e) {
            try {
                sendJson(exchange, 500, "{\"error\":\"fixture failure: " + e.getClass().getSimpleName() + "\"}");
            } catch (IOException ignored) {
                // 响应已提交或客户端已断开。
            }
        } finally {
            try {
                exchange.close();
            } catch (RuntimeException ignored) {
                // 短读/提前断开场景下关闭可能报错，忽略。
            }
        }
    }

    /** 第一次请求（无 Range）只写一半就断开，模拟短读；带 Range 的续传请求返回 206 剩余字节。 */
    private static void handleRangeDownload(HttpExchange exchange) throws IOException {
        rangeDownloadRequests.incrementAndGet();
        String range = exchange.getRequestHeaders().getFirst("Range");
        int total = DOWNLOAD_BYTES.length;
        int half = total / 2;
        if (range == null || !range.startsWith("bytes=")) {
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            exchange.sendResponseHeaders(200, total);
            OutputStream output = exchange.getResponseBody();
            try {
                output.write(DOWNLOAD_BYTES, 0, half);
                output.flush();
            } finally {
                try {
                    output.close();
                } catch (IOException ignored) {
                    // 故意提前关闭，客户端会看到短读。
                }
            }
            return;
        }
        String spec = range.substring("bytes=".length()).trim();
        int dash = spec.indexOf('-');
        long start = dash > 0 ? Long.parseLong(spec.substring(0, dash)) : 0L;
        int length = (int) (total - start);
        exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
        exchange.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + (total - 1) + "/" + total);
        exchange.sendResponseHeaders(206, length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(DOWNLOAD_BYTES, (int) start, length);
        }
    }

    private static void handleCdn(HttpExchange exchange) throws IOException {
        cdnAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
        cdnUserAgent.set(exchange.getRequestHeaders().getFirst("User-Agent"));
        cdnAccept.set(exchange.getRequestHeaders().getFirst("Accept"));
        try {
            sendRaw(exchange, 200, "image/jpeg", JPEG_BYTES);
        } finally {
            exchange.close();
        }
    }

    private static String worksJson(int currentPage, int pageSize, long totalCount) {
        return "{\"works\":[" + workJson1() + "," + workJson2() + "]"
                + ",\"pagination\":{\"currentPage\":" + currentPage
                + ",\"pageSize\":" + pageSize
                + ",\"totalCount\":" + totalCount + "}}";
    }

    /** v22 分页缺失测试：只有 currentPage/pageSize，没有 totalCount（totalCount 应为 -1）。 */
    private static String worksJsonNoTotal(int currentPage, int pageSize) {
        return "{\"works\":[" + workJson1() + "," + workJson2() + "]"
                + ",\"pagination\":{\"currentPage\":" + currentPage
                + ",\"pageSize\":" + pageSize + "}}";
    }

    private static String workJson1() {
        return "{\"id\":101,\"title\":\"作品A\",\"name\":\"社团A\",\"circle_id\":" + CIRCLE_ID + ","
                + "\"source_id\":\"RJ01683351\",\"source_type\":\"DLSITE\","
                + "\"nsfw\":true,"
                + "\"release\":\"2025-01-02\",\"create_date\":\"2025-02-03\",\"dl_count\":7,"
                + "\"rate_average_2dp\":4.5,\"has_subtitle\":true,"
                + "\"price\":330,\"age_category_string\":\"adult\",\"duration\":2717,"
                + "\"circle\":{\"id\":" + CIRCLE_ID + ",\"name\":\"社团A\",\"source_type\":\"DLSITE\"},"
                + "\"vas\":[{\"id\":\"" + VA_UUID + "\",\"name\":\"声优A\"}],"
                + "\"tags\":[{\"name\":\"标签A\",\"i18n\":{\"zh-cn\":{\"name\":\"中文标签\"}}},"
                + "{\"name\":\"标签B\"}],"
                + "\"mainCoverUrl\":\"" + apiOrigin + "/cover/101.jpg?type=main\"}";
    }

    private static String workJson2() {
        return "{\"id\":102,\"title\":\"作品B\"}";
    }

    private static String tracksJson() {
        return "["
                + "{\"type\":\"folder\",\"title\":\"音频\",\"workTitle\":\"树测试作品\",\"children\":["
                + "{\"type\":\"folder\",\"title\":\"子目录\",\"children\":["
                + "{\"type\":\"audio\",\"hash\":\"123/456\",\"title\":\"Track01.wav\","
                + "\"mediaStreamUrl\":\"" + apiOrigin + "/media/123/456\","
                + "\"mediaDownloadUrl\":\"http://cdn.example/x\",\"size\":12345},"
                + "{\"type\":\"audio\",\"hash\":\"123/457\",\"title\":\"Track02.mp3\","
                + "\"mediaDownloadUrl\":\"https://cdn.example/y.mp3\",\"size\":999},"
                + "{\"type\":\"audio\",\"title\":\"Track03.ogg\","
                + "\"mediaStreamUrl\":\"https://cdn.example/3.ogg\"},"
                + "{\"type\":\"text\",\"hash\":\"123/458\",\"title\":\"Track01.wav.vtt\","
                + "\"mediaStreamUrl\":\"" + apiOrigin + "/media/123/458\",\"size\":10},"
                + "{\"type\":\"other\",\"hash\":\"123/459\",\"title\":\"台本.pdf\","
                + "\"mediaStreamUrl\":\"https://example/pdf\",\"size\":330006},"
                + "{\"type\":\"image\",\"hash\":\"123/460\",\"title\":\"封面.png\"}"
                + "]}]},"
                + "{\"type\":\"audio\",\"hash\":\"123/500\",\"title\":\"EXT-MP3-no-type\","
                + "\"mediaStreamUrl\":\"https://cdn.example/z.flac\",\"size\":-1},"
                + "{\"type\":\"audio\",\"hash\":\"bad-hash\",\"title\":\"NoURL.wav\"},"
                + "{\"type\":\"text\",\"hash\":\"123/501\",\"title\":\"README\","
                + "\"mediaStreamUrl\":\"https://example/readme\"}"
                + "]";
    }

    private static String tracksJson101() {
        return "[{\"type\":\"audio\",\"hash\":\"101/1\",\"title\":\"列表作品曲目.wav\","
                + "\"mediaStreamUrl\":\"https://cdn.example/101-1.wav\",\"size\":1}]";
    }

    /** 完整文件树 fixture：folder（含空目录）/audio/text/image/pdf/other，含无地址节点与下载地址。 */
    private static String richTracksJson() {
        return "["
                + "{\"type\":\"folder\",\"title\":\"音频\",\"workTitle\":\"文件树作品\",\"children\":["
                + "{\"type\":\"folder\",\"title\":\"WAV\",\"children\":["
                + "{\"type\":\"audio\",\"hash\":\"321/1\",\"title\":\"Track01.wav\","
                + "\"mediaStreamUrl\":\"https://cdn.example/1.wav\","
                + "\"mediaDownloadUrl\":\"https://cdn.example/1-download.wav\",\"size\":11},"
                + "{\"type\":\"image\",\"hash\":\"321/2\",\"title\":\"cover.png\","
                + "\"mediaStreamUrl\":\"https://cdn.example/cover.png\","
                + "\"mediaDownloadUrl\":\"https://cdn.example/cover-download.png\",\"size\":22},"
                + "{\"type\":\"other\",\"hash\":\"321/3\",\"title\":\"台本.pdf\","
                + "\"mediaStreamUrl\":\"https://api.asmr.one/api/media/stream/321/3\","
                + "\"mediaDownloadUrl\":\"https://cdn.example/script-download.pdf\",\"size\":33},"
                + "{\"type\":\"other\",\"hash\":\"321/4\",\"title\":\"说明.txt\","
                + "\"mediaStreamUrl\":\"https://cdn.example/readme.txt\",\"size\":44}"
                + "]},"
                + "{\"type\":\"folder\",\"title\":\"空目录\",\"children\":[]},"
                + "{\"type\":\"text\",\"hash\":\"321/5\",\"title\":\"Track01.wav.vtt\","
                + "\"mediaStreamUrl\":\"https://cdn.example/1.vtt\","
                + "\"mediaDownloadUrl\":\"https://cdn.example/1-download.vtt\",\"size\":55},"
                + "{\"type\":\"other\",\"hash\":\"321/6\",\"title\":\"无地址.bin\",\"size\":66}"
                + "]},"
                + "{\"type\":\"text\",\"hash\":\"321/7\",\"title\":\"README\","
                + "\"mediaStreamUrl\":\"https://cdn.example/readme\"}"
                + "]";
    }

    private static String deepTracksJson() {
        StringBuilder builder = new StringBuilder();
        int levels = 13;
        builder.append('[');
        for (int i = 0; i < levels; i++) {
            builder.append("{\"type\":\"folder\",\"children\":[");
        }
        builder.append("{\"type\":\"audio\",\"hash\":\"999/1\",\"title\":\"a.wav\","
                + "\"mediaStreamUrl\":\"https://cdn.example/a.wav\"}");
        for (int i = 0; i < levels; i++) {
            builder.append("]}");
        }
        builder.append(']');
        return builder.toString();
    }

    // ------------------------------------------------------------------
    // tests
    // ------------------------------------------------------------------

    private static void testWorks() {
        AsmrTestSupport.section("列表解析与分页");
        try (AsmrApi api = new AsmrApi(apiBase, null, false, 5000)) {
            AsmrPage<AsmrWork> page = api.works(2, 5, "create_date", "desc");
            AsmrTestSupport.checkEquals(2, page.items().size(), "works 解析出 2 条");
            AsmrTestSupport.checkEquals(2, page.page(), "page 使用 pagination.currentPage");
            AsmrTestSupport.checkEquals(5, page.pageSize(), "pageSize 使用 pagination.pageSize");
            AsmrTestSupport.checkEquals(42L, page.totalCount(), "totalCount 解析");
            AsmrTestSupport.check(page.hasNext(), "hasNext 为 true");
            AsmrWork first = page.items().get(0);
            AsmrTestSupport.checkEquals(101L, first.id(), "作品 id");
            AsmrTestSupport.checkEquals("作品A", first.title(), "作品 title");
            AsmrTestSupport.checkEquals("社团A", first.circleName(), "作品 name → circleName");
            AsmrTestSupport.checkEquals(List.of("标签A", "标签B"), first.tags(), "tags 取 name");
            AsmrTestSupport.checkEquals(List.of("声优A"), first.vas(), "vas 取 name");
            AsmrTestSupport.checkEquals("RJ01683351", first.sourceId(), "source_id → sourceId");
            AsmrTestSupport.checkEquals("DLSITE", first.sourceType(), "source_type → sourceType");
            AsmrTestSupport.checkEquals(CIRCLE_ID, first.circleId(), "circle_id → circleId");
            AsmrTestSupport.check(first.hasSourceId(), "hasSourceId");
            AsmrTestSupport.checkEquals(1, first.voiceActors().size(), "voiceActors 数量");
            AsmrVa firstVa = first.voiceActors().get(0);
            AsmrTestSupport.checkEquals(VA_UUID, firstVa.id(), "声优 id（UUID 字符串）");
            AsmrTestSupport.checkEquals("声优A", firstVa.name(), "声优 name");
            AsmrTestSupport.check(firstVa.hasId(), "声优 hasId");
            AsmrTestSupport.check(firstVa.isValid(), "声优 isValid");
            AsmrTestSupport.checkEquals("2025-01-02", first.releaseDate(), "release");
            AsmrTestSupport.checkEquals("2025-02-03", first.createDate(), "create_date");
            AsmrTestSupport.checkEquals(7L, first.dlCount(), "dl_count");
            AsmrTestSupport.checkEquals(4.5d, first.rateAverage(), "rate_average_2dp");
            AsmrTestSupport.check(first.nsfw(), "nsfw");
            AsmrTestSupport.check(first.hasSubtitle(), "has_subtitle");
            AsmrTestSupport.checkEquals(apiOrigin + "/cover/101.jpg?type=main", first.coverUrl(), "mainCoverUrl");
            AsmrTestSupport.checkEquals(apiBase + "/cover/101.jpg?type=240x240", first.thumbnailUrl(),
                    "缺 thumbnailCoverUrl 时按规则拼 240x240");
            AsmrWork second = page.items().get(1);
            AsmrTestSupport.checkEquals("", second.circleName(), "缺 name 时社团为空串");
            AsmrTestSupport.checkEquals(List.of(), second.tags(), "缺 tags 时为空列表");
            AsmrTestSupport.checkEquals(apiBase + "/cover/102.jpg?type=main", second.coverUrl(),
                    "缺 mainCoverUrl 时按规则拼");
            AsmrTestSupport.checkEquals(0d, second.rateAverage(), "缺 rate 时为 0");
            AsmrTestSupport.check(!second.nsfw(), "缺 nsfw 时为 false");
            AsmrTestSupport.checkEquals("", second.sourceId(), "缺 source_id 时为空串");
            AsmrTestSupport.checkEquals("", second.sourceType(), "缺 source_type 时为空串");
            AsmrTestSupport.checkEquals(0L, second.circleId(), "缺 circle_id 时为 0");
            AsmrTestSupport.check(second.voiceActors().isEmpty(), "缺 vas 时 voiceActors 为空列表");
            // v23：price / ageCategory
            AsmrTestSupport.checkEquals(330L, first.price(), "price 数字解析");
            AsmrTestSupport.checkEquals("adult", first.ageCategory(), "age_category_string 解析");
            AsmrTestSupport.checkEquals(-1L, second.price(), "缺 price 回退 -1");
            AsmrTestSupport.checkEquals("", second.ageCategory(), "缺 age_category_string 回退空串");
            // v26：duration
            AsmrTestSupport.checkEquals(2717L, first.duration(), "duration 数字解析（秒）");
            AsmrTestSupport.checkEquals(-1L, second.duration(), "缺 duration 回退 -1");
            AsmrWork legacy19 = new AsmrWork(1L, "t", "c", List.of(), "u", "u", "", "", 0L, 0d,
                    false, false, List.of("v"), "", "", 0L, List.of(), 330L, "adult");
            AsmrTestSupport.checkEquals(-1L, legacy19.duration(), "旧 19 参构造器 duration 默认 -1");
            AsmrWork legacy17 = new AsmrWork(1L, "t", "c", List.of(), "u", "u", "", "", 0L, 0d,
                    false, false, List.of("v"), "", "", 0L, List.of());
            AsmrTestSupport.checkEquals(-1L, legacy17.price(), "旧 17 参构造器 price 默认 -1");
            AsmrTestSupport.checkEquals("", legacy17.ageCategory(), "旧 17 参构造器 ageCategory 默认空串");
            AsmrTestSupport.checkEquals(-1L, legacy17.duration(), "旧 17 参构造器 duration 默认 -1");
            AsmrWork legacyWork = new AsmrWork(1L, "t", "c", List.of(), "u", "u", "", "", 0L, 0d,
                    false, false, List.of("v"));
            AsmrTestSupport.checkEquals("", legacyWork.sourceId(), "旧 13 参构造器 sourceId 默认空");
            AsmrTestSupport.checkEquals(0L, legacyWork.circleId(), "旧 13 参构造器 circleId 默认 0");
            AsmrTestSupport.check(legacyWork.voiceActors().isEmpty(), "旧 13 参构造器 voiceActors 默认空");
            AsmrTestSupport.checkEquals(-1L, legacyWork.price(), "旧 13 参构造器 price 默认 -1");
            AsmrTestSupport.checkEquals("", legacyWork.ageCategory(), "旧 13 参构造器 ageCategory 默认空串");
            AsmrTestSupport.checkEquals(-1L, legacyWork.duration(), "旧 13 参构造器 duration 默认 -1");
            AsmrTestSupport.checkContains(apiQuery.get(), "page=2", "请求携带 page=2");
            AsmrTestSupport.checkContains(apiQuery.get(), "pageSize=5", "请求携带 pageSize=5");
            AsmrTestSupport.checkContains(apiQuery.get(), "subtitle=0", "请求携带 subtitle=0");
            AsmrTestSupport.checkContains(apiQuery.get(), "order=create_date", "请求携带 order");
            AsmrTestSupport.checkContains(apiQuery.get(), "sort=desc", "请求携带 sort");
            AsmrTestSupport.checkEquals(AsmrApi.USER_AGENT, apiUserAgent.get(), "显式 User-Agent");
            AsmrTestSupport.checkEquals("application/json", apiAccept.get(), "JSON 请求 Accept");
            AsmrTestSupport.check(apiAuthorization.get() == null, "匿名请求不带 Authorization");

            // v23：price 为数字字符串时同样解析
            AsmrPage<AsmrWork> priceString = api.works(449, 5, "create_date", "desc");
            AsmrWork stringPriced = priceString.items().get(0);
            AsmrTestSupport.checkEquals(550L, stringPriced.price(), "price 数字字符串解析");
            AsmrTestSupport.checkEquals("general", stringPriced.ageCategory(), "age_category_string general");

            // v26：duration 为数字字符串时同样解析
            AsmrPage<AsmrWork> durationString = api.works(450, 5, "create_date", "desc");
            AsmrTestSupport.checkEquals(1234L, durationString.items().get(0).duration(),
                    "duration 数字字符串解析（秒）");

            // v22 分页映射：currentPage/pageSize 用服务端返回值（不是请求值）
            AsmrPage<AsmrWork> mapped = api.works(446, 5, "create_date", "desc");
            AsmrTestSupport.checkEquals(9, mapped.page(), "pagination.currentPage 映射服务端值");
            AsmrTestSupport.checkEquals(25, mapped.pageSize(), "pagination.pageSize 映射服务端值");
            AsmrTestSupport.checkEquals(1000L, mapped.totalCount(), "pagination.totalCount 映射服务端值");
        } catch (IOException e) {
            AsmrTestSupport.fail("works 解析失败", e.toString());
        }
    }

    private static void testWorksDefaults() {
        AsmrTestSupport.section("参数归一化");
        try (AsmrApi api = new AsmrApi(apiBase, null, false, 5000)) {
            AsmrPage<AsmrWork> page = api.works(0, 0, null, null);
            AsmrTestSupport.checkEquals(1, page.page(), "page<1 归一到 1");
            AsmrTestSupport.checkEquals(20, page.pageSize(), "pageSize<=0 归一到 20");
            AsmrTestSupport.checkContains(apiQuery.get(), "page=1", "归一后的 page=1");
            AsmrTestSupport.checkContains(apiQuery.get(), "pageSize=20", "归一后的 pageSize=20");
            AsmrTestSupport.checkContains(apiQuery.get(), "order=create_date", "order 缺省 create_date");
            AsmrTestSupport.checkContains(apiQuery.get(), "sort=desc", "sort 缺省 desc");
        } catch (IOException e) {
            AsmrTestSupport.fail("参数归一化失败", e.toString());
        }
    }

    private static void testWorksWithoutPagination() {
        AsmrTestSupport.section("缺少 pagination 的容错");
        try (AsmrApi api = new AsmrApi(apiBase, null, false, 5000)) {
            AsmrPage<AsmrWork> page = api.works(888, 7, "create_date", "desc");
            AsmrTestSupport.checkEquals(2, page.items().size(), "无 pagination 时仍解析 works");
            AsmrTestSupport.checkEquals(888, page.page(), "无 pagination 时 page 回落到请求页");
            AsmrTestSupport.checkEquals(7, page.pageSize(), "无 pagination 时 pageSize 回落到请求值");
            AsmrTestSupport.checkEquals(-1L, page.totalCount(), "无 pagination 时 totalCount=-1");
            AsmrTestSupport.check(page.hasNext(), "未知总数但非空时 hasNext=true");
        } catch (IOException e) {
            AsmrTestSupport.fail("缺少 pagination 容错失败", e.toString());
        }
    }

    private static void testSearch() {
        AsmrTestSupport.section("搜索与 URL 编码");
        try (AsmrApi api = new AsmrApi(apiBase, null, false, 5000)) {
            AsmrPage<AsmrWork> page = api.search("耳语 a&b?c/测试", 1, 5);
            AsmrTestSupport.checkEquals(2, page.items().size(), "搜索结果解析");
            AsmrTestSupport.checkEquals(1L, page.totalCount(), "搜索分页 totalCount");
            String expectedPath = "/api/search/%E8%80%B3%E8%AF%AD%20a%26b%3Fc%2F%E6%B5%8B%E8%AF%95";
            AsmrTestSupport.checkEquals(expectedPath, apiRawPath.get(), "关键词按 UTF-8 百分号编码进路径");
            AsmrTestSupport.checkContains(apiQuery.get(), "includeTranslationWorks=true", "搜索带 includeTranslationWorks");
            AsmrTestSupport.checkContains(apiQuery.get(), "subtitle=0", "搜索带 subtitle=0");
            AsmrTestSupport.checkContains(apiQuery.get(), "pageSize=5", "搜索带 pageSize");
            int before = apiRequestCount.get();
            AsmrPage<AsmrWork> blank = api.search("   ", 2, 5);
            AsmrTestSupport.check(blank.items().isEmpty(), "空白关键词返回空页");
            AsmrTestSupport.checkEquals(-1L, blank.totalCount(), "空白关键词 totalCount=-1");
            AsmrTestSupport.checkEquals(2, blank.page(), "空白关键词保留请求页");
            AsmrTestSupport.checkEquals(before, apiRequestCount.get(), "空白关键词不发网络请求");
            AsmrPage<AsmrWork> nullKeyword = api.search(null, 1, 5);
            AsmrTestSupport.check(nullKeyword.items().isEmpty(), "null 关键词返回空页而不抛异常");
        } catch (IOException e) {
            AsmrTestSupport.fail("搜索失败", e.toString());
        }
    }

    private static void testPopular() {
        AsmrTestSupport.section("热门（POST）");
        try (AsmrApi api = new AsmrApi(apiBase, null, false, 5000)) {
            AsmrPage<AsmrWork> page = api.popular(3, 5);
            AsmrTestSupport.checkEquals(2, page.items().size(), "热门列表解析");
            AsmrTestSupport.checkEquals(3, page.page(), "热门页码");
            AsmrTestSupport.checkEquals(100L, page.totalCount(), "热门 totalCount");
            AsmrTestSupport.checkEquals("POST", apiMethod.get(), "热门使用 POST");
            AsmrTestSupport.checkContains(apiContentType.get(), "application/json", "POST Content-Type 为 JSON");
            AsmrTestSupport.checkContains(apiBody.get(), "\"keyword\":\" \"", "POST body 带 keyword 空格");
            AsmrTestSupport.checkContains(apiBody.get(), "\"page\":3", "POST body 带 page");
            AsmrTestSupport.checkContains(apiBody.get(), "\"pageSize\":5", "POST body 带 pageSize");
            AsmrTestSupport.checkContains(apiBody.get(), "\"localSubtitledWorks\":[]", "POST body 带 localSubtitledWorks");
            AsmrTestSupport.checkContains(apiBody.get(), "\"withPlaylistStatus\":[]", "POST body 带 withPlaylistStatus");
        } catch (IOException e) {
            AsmrTestSupport.fail("热门失败", e.toString());
        }
    }

    private static void testDetail() {
        AsmrTestSupport.section("tracks 树拍平");
        try (AsmrApi api = new AsmrApi(apiBase, null, false, 5000)) {
            AsmrWorkDetail detail = api.detail(123);
            AsmrTestSupport.checkEquals(4, detail.audioFiles().size(), "音频节点 4 个（无 URL 的跳过）");
            AsmrTestSupport.checkEquals(2, detail.textFiles().size(), "文本节点 2 个（other/image 忽略）");
            List<AsmrAudioFile> audio = detail.audioFiles();
            AsmrTestSupport.checkEquals(456L, audio.get(0).id(), "hash 后半段作为音频 id");
            AsmrTestSupport.checkEquals("123/456", audio.get(0).hash(), "hash 原样保留");
            AsmrTestSupport.checkEquals("Track01.wav", audio.get(0).title(), "音频 title");
            AsmrTestSupport.checkEquals(apiOrigin + "/media/123/456", audio.get(0).url(), "url 优先 mediaStreamUrl");
            AsmrTestSupport.checkEquals(12345L, audio.get(0).size(), "音频 size");
            AsmrTestSupport.checkEquals("https://cdn.example/y.mp3", audio.get(1).url(), "缺 stream 时退回 mediaDownloadUrl");
            AsmrTestSupport.checkEquals(999L, audio.get(1).size(), "音频 size 2");
            AsmrTestSupport.checkEquals(-1L, audio.get(2).id(), "hash 缺失时 id=-1");
            AsmrTestSupport.checkEquals("https://cdn.example/3.ogg", audio.get(2).url(), "type=audio 的 ogg 音频");
            AsmrTestSupport.checkEquals(-1L, audio.get(2).size(), "size 缺失时 -1");
            AsmrTestSupport.checkEquals(500L, audio.get(3).id(), "目录树后方的音频按返回顺序追加");
            List<AsmrTextFile> text = detail.textFiles();
            AsmrTestSupport.checkEquals("Track01.wav.vtt", text.get(0).title(), "文本 title");
            AsmrTestSupport.checkEquals(10L, text.get(0).size(), "文本 size");
            AsmrTestSupport.checkEquals("123/458", text.get(0).hash(), "文本 hash");
            AsmrTestSupport.checkEquals(123L, detail.work().id(), "详情作品 id");
            AsmrTestSupport.checkEquals("树测试作品", detail.work().title(), "无列表快照时用 workTitle 合成作品元数据");
            AsmrTestSupport.checkEquals(apiBase + "/cover/123.jpg?type=main", detail.work().coverUrl(),
                    "合成作品封面按规则拼接");
            AsmrTestSupport.checkEquals("v=1", apiQuery.get(), "tracks 请求携带 v=1");
        } catch (IOException e) {
            AsmrTestSupport.fail("详情解析失败", e.toString());
        }
    }

    private static void testDetailReusesListMetadata() {
        AsmrTestSupport.section("详情复用列表元数据缓存");
        try (AsmrApi api = new AsmrApi(apiBase, null, false, 5000)) {
            api.works(1, 5, "create_date", "desc");
            AsmrWorkDetail detail = api.detail(101);
            AsmrTestSupport.checkEquals("作品A", detail.work().title(), "详情复用列表中的 title");
            AsmrTestSupport.checkEquals("社团A", detail.work().circleName(), "详情复用列表中的社团");
            AsmrTestSupport.checkEquals(2, detail.work().tags().size(), "详情复用标签");
            AsmrTestSupport.checkEquals("RJ01683351", detail.work().sourceId(), "详情复用 sourceId");
            AsmrTestSupport.checkEquals(CIRCLE_ID, detail.work().circleId(), "详情复用 circleId");
            AsmrTestSupport.checkEquals(1, detail.work().voiceActors().size(), "详情复用声优 id 列表");
            AsmrTestSupport.checkEquals(330L, detail.work().price(), "详情复用 price");
            AsmrTestSupport.checkEquals(2717L, detail.work().duration(), "详情复用 duration");
            AsmrTestSupport.checkEquals("adult", detail.work().ageCategory(), "详情复用 ageCategory");
            AsmrTestSupport.checkEquals(1, detail.audioFiles().size(), "详情音频来自 tracks");
        } catch (IOException e) {
            AsmrTestSupport.fail("详情缓存复用失败", e.toString());
        }
    }

    private static void testDetailErrors() {
        AsmrTestSupport.section("详情错误与非法 ID");
        try (AsmrApi api = new AsmrApi(apiBase, null, false, 5000)) {
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.detail(404), "404 详情抛 AsmrException");
            if (thrown instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(404, exception.statusCode(), "异常携带状态码 404");
                AsmrTestSupport.checkContains(exception.getMessage(), "未找到该音声", "异常包含服务端错误摘要");
            }
            AsmrTestSupport.checkThrows(AsmrException.class, () -> api.detail(0), "作品 ID<=0 直接拒绝");
            Throwable deep = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.detail(999), "超深目录树被拒绝");
            if (deep != null) {
                AsmrTestSupport.checkContains(String.valueOf(deep.getMessage()), "目录树层级超过上限",
                        "超深目录树错误可读");
            }
        } catch (Exception e) {
            AsmrTestSupport.fail("详情错误路径失败", e.toString());
        }
    }

    private static void testHttpErrors() {
        AsmrTestSupport.section("HTTP 非 2xx");
        try (AsmrApi api = new AsmrApi(apiBase, null, false, 5000)) {
            Throwable notFound = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.works(404, 5, "create_date", "desc"), "404 列表抛 AsmrException");
            if (notFound instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(404, exception.statusCode(), "异常携带状态码 404");
            }
            Throwable invalid = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.works(400, 5, "create_date", "desc"), "400 列表抛 AsmrException");
            if (invalid instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(400, exception.statusCode(), "异常携带状态码 400");
                AsmrTestSupport.checkContains(exception.getMessage(), "Invalid value", "异常包含服务端 error");
                AsmrTestSupport.checkEquals("page: Invalid value", exception.detail(), "detail 取 error 字段");
            }
            Throwable server = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.works(500, 5, "create_date", "desc"), "500 列表抛 AsmrException");
            if (server instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(500, exception.statusCode(), "异常携带状态码 500");
                AsmrTestSupport.checkContains(exception.getMessage(), "boom: backend exploded", "异常包含 5xx 摘要");
            }
        } catch (Exception e) {
            AsmrTestSupport.fail("HTTP 错误路径失败", e.toString());
        }
    }

    private static void testBadJsonAndHugeBody() {
        AsmrTestSupport.section("非法 JSON 与超大响应");
        try (AsmrApi api = new AsmrApi(apiBase, null, false, 5000)) {
            Throwable badJson = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.works(777, 5, "create_date", "desc"), "非 JSON 响应抛 AsmrException");
            if (badJson != null) {
                AsmrTestSupport.checkContains(String.valueOf(badJson.getMessage()), "响应解析失败",
                        "非 JSON 响应错误可读");
            }
            Throwable huge = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.works(999, 5, "create_date", "desc"), "超过 8MiB 的 JSON 被拒绝");
            if (huge != null) {
                AsmrTestSupport.checkContains(String.valueOf(huge.getMessage()), "响应体过大", "超大响应错误可读");
            }
        } catch (Exception e) {
            AsmrTestSupport.fail("非法 JSON 路径失败", e.toString());
        }
    }

    private static void testTimeout() {
        AsmrTestSupport.section("超时");
        AsmrApi slow = new AsmrApi(apiOrigin + "/api", null, false, 300);
        try {
            long start = System.nanoTime();
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> slow.works(333, 5, "create_date", "desc"), "慢响应在超时后抛 AsmrException");
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            AsmrTestSupport.check(elapsedMs < 1400, "超时在配置时间内生效（实际 " + elapsedMs + " ms)");
            if (thrown != null) {
                AsmrTestSupport.checkContains(String.valueOf(thrown.getMessage()), "超时", "超时错误可读");
            }
        } finally {
            slow.close();
        }
    }

    private static void testRedirectsAndTokenScope() {
        AsmrTestSupport.section("重定向与 token 作用域");
        String token = AUTH_TOKEN;
        try (AsmrApi api = new AsmrApi(apiBase, token, false, 5000)) {
            api.works(1, 5, "create_date", "desc");
            AsmrTestSupport.checkEquals("Bearer " + token, apiAuthorization.get(), "API 同源请求携带 Bearer token");
            byte[] apiCover = api.fetchBytes(apiBase + "/cover/101.jpg");
            AsmrTestSupport.checkEquals(JPEG_BYTES.length, apiCover.length, "API 同源封面字节数");
            AsmrTestSupport.checkEquals("Bearer " + token, apiAuthorization.get(), "同源封面也允许携带 token");

            cdnAuthorization.set(null);
            byte[] cdnCover = api.fetchBytes(cdnOrigin + "/cover.jpg");
            AsmrTestSupport.checkEquals(JPEG_BYTES.length, cdnCover.length, "CDN 封面字节数");
            AsmrTestSupport.check(cdnAuthorization.get() == null, "CDN 请求绝不携带 token");
            AsmrTestSupport.checkEquals(AsmrApi.USER_AGENT, cdnUserAgent.get(), "CDN 请求有 User-Agent");

            byte[] redirected = api.fetchBytes(apiBase + "/redirect");
            AsmrTestSupport.checkStartsWith(new String(redirected, StandardCharsets.UTF_8), "{\"works\"",
                    "302 后自动跟随到 JSON 响应");

            cdnAuthorization.set(null);
            byte[] redirectedCdn = api.fetchBytes(apiBase + "/redirect-cdn");
            AsmrTestSupport.checkEquals(JPEG_BYTES.length, redirectedCdn.length, "跨源 302 后仍拿到 CDN 内容");
            AsmrTestSupport.check(cdnAuthorization.get() == null, "跨源重定向后 token 不泄漏到 CDN");
        } catch (IOException e) {
            AsmrTestSupport.fail("重定向 / token 作用域失败", e.toString());
        }
    }

    private static void testBinaryFetchAndInvalidUrls() {
        AsmrTestSupport.section("二进制下载与非法 URL");
        try (AsmrApi api = new AsmrApi(apiBase, null, false, 5000)) {
            Throwable fileUrl = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.fetchBytes("file:///C:/Windows/win.ini"), "拒绝 file:// URL");
            if (fileUrl != null) {
                AsmrTestSupport.checkContains(String.valueOf(fileUrl.getMessage()), "只支持 http(s)", "非法协议错误可读");
            }
            AsmrTestSupport.checkThrows(AsmrException.class, () -> api.fetchBytes(""), "拒绝空 URL");
            AsmrTestSupport.checkThrows(AsmrException.class, () -> api.fetchBytes("not-a-url"), "拒绝非法 URL");
            AsmrTestSupport.checkEquals(AsmrApi.DEFAULT_BASE_URL, "https://api.asmr.one/api", "默认 API 根");
            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> new AsmrApi("ftp://x", null, false, 1000), "拒绝非 http(s) 根地址");
        } catch (Exception e) {
            AsmrTestSupport.fail("二进制 / 非法 URL 路径失败", e.toString());
        }
    }

    private static void testReview() {
        AsmrTestSupport.section("收藏 review 列表（需登录）");
        AsmrApi anonymous = new AsmrApi(apiBase, null, false, 5000);
        try {
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> anonymous.review(1, 5), "匿名 review 抛 AsmrException");
            if (thrown instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(401, exception.statusCode(), "匿名 review 状态码 401");
                AsmrTestSupport.checkContains(String.valueOf(exception.getMessage()), "需要登录", "中文提示包含「需要登录」");
                AsmrTestSupport.checkContains(String.valueOf(exception.detail()), "No authorization token",
                        "保留服务端 401 摘要");
            }
            try (AsmrApi api = new AsmrApi(apiBase, AUTH_TOKEN, false, 5000)) {
                AsmrPage<AsmrWork> page = api.review(2, 5);
                AsmrTestSupport.checkEquals(2, page.items().size(), "review 解析出 2 条");
                AsmrTestSupport.checkEquals(42L, page.totalCount(), "review totalCount");
                AsmrTestSupport.checkContains(apiQuery.get(), "page=2", "review 请求 page");
                AsmrTestSupport.checkContains(apiQuery.get(), "pageSize=5", "review 请求 pageSize");
                AsmrTestSupport.checkContains(apiQuery.get(), "order=updated_at", "review 请求 order=updated_at");
                AsmrTestSupport.checkContains(apiQuery.get(), "sort=desc", "review 请求 sort=desc");
                AsmrTestSupport.checkEquals("Bearer " + AUTH_TOKEN, apiAuthorization.get(), "review 携带 Bearer token");

                // v22: review(..., order, sort, subtitleOnly) 参数下推
                AsmrPage<AsmrWork> filtered = api.review(2, 5, "release", "asc", true);
                AsmrTestSupport.checkEquals(42L, filtered.totalCount(), "筛选 review totalCount");
                AsmrTestSupport.checkContains(apiQuery.get(), "order=release", "筛选 review order=release");
                AsmrTestSupport.checkContains(apiQuery.get(), "sort=asc", "筛选 review sort=asc");
                AsmrTestSupport.checkContains(apiQuery.get(), "subtitle=1", "筛选 review subtitle=1");
                AsmrTestSupport.checkContains(apiQuery.get(), "page=2", "筛选 review page=2");
                AsmrTestSupport.checkContains(apiQuery.get(), "pageSize=5", "筛选 review pageSize=5");

                api.review(2, 5, null, null, false);
                AsmrTestSupport.checkContains(apiQuery.get(), "order=updated_at", "空 order 回退 updated_at");
                AsmrTestSupport.checkContains(apiQuery.get(), "sort=desc", "空 sort 回退 desc");
                AsmrTestSupport.check(!apiQuery.get().contains("subtitle="),
                        "subtitleOnly=false 不发送 subtitle（保持旧请求形状）");

                api.review(1, 5, "release date", "desc", false);
                AsmrTestSupport.checkContains(apiQuery.get(), "order=release%20date",
                        "order 参数 URL 编码");

                // 分页：服务端返回的 page/pageSize 优先，缺失 totalCount 回退 -1
                AsmrPage<AsmrWork> mapped = api.review(447, 5);
                AsmrTestSupport.checkEquals(9, mapped.page(), "review 分页 currentPage 映射");
                AsmrTestSupport.checkEquals(25, mapped.pageSize(), "review 分页 pageSize 映射");
                AsmrTestSupport.checkEquals(1000L, mapped.totalCount(), "review 分页 totalCount 映射");
                AsmrPage<AsmrWork> noTotal = api.review(444, 5);
                AsmrTestSupport.checkEquals(2, noTotal.items().size(), "缺 totalCount 时仍解析当前页 2 条");
                AsmrTestSupport.checkEquals(-1L, noTotal.totalCount(),
                        "缺 totalCount 回退 -1（不用当页条数冒充）");
                AsmrTestSupport.checkEquals(444, noTotal.page(), "缺 totalCount 时 page 仍为服务端值");
                AsmrTestSupport.checkEquals(5, noTotal.pageSize(), "缺 totalCount 时 pageSize 仍为服务端值");
            }
        } catch (Exception e) {
            AsmrTestSupport.fail("review 路径失败", e.toString());
        } finally {
            anonymous.close();
        }
    }

    private static void testPlaylists() {
        AsmrTestSupport.section("我的歌单（需登录）");
        AsmrApi anonymous = new AsmrApi(apiBase, null, false, 5000);
        try {
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> anonymous.playlists(1), "匿名 playlists 抛 AsmrException");
            if (thrown instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(401, exception.statusCode(), "匿名 playlists 状态码 401");
                AsmrTestSupport.checkContains(String.valueOf(exception.getMessage()), "需要登录", "歌单 401 中文提示");
            }
            try (AsmrApi api = new AsmrApi(apiBase, AUTH_TOKEN, false, 5000)) {
                List<AsmrPlaylist> playlists = api.playlists(1);
                AsmrTestSupport.checkEquals(2, playlists.size(), "歌单解析出 2 个");
                AsmrPlaylist first = playlists.get(0);
                AsmrTestSupport.checkEquals(PLAYLIST_UUID, first.id(), "歌单 id 为 UUID 字符串");
                AsmrTestSupport.checkEquals("我的收藏", first.name(), "歌单 name");
                AsmrTestSupport.checkEquals(12L, first.workCount(), "歌单 works_count");
                AsmrTestSupport.checkEquals("https://api.asmr.one/api/cover/playlist.jpg", first.mainCoverUrl(),
                        "歌单 mainCoverUrl");
                AsmrTestSupport.checkEquals("收藏的作品", first.description(), "歌单 description");
                AsmrTestSupport.checkEquals("2026-12-01T10:00:00Z", first.updatedAt(), "歌单 updated_at");
                AsmrTestSupport.checkEquals("tester", first.userName(), "歌单 user_name");
                AsmrTestSupport.check(first.isValid(), "有 id 的歌单有效");
                AsmrPlaylist second = playlists.get(1);
                AsmrTestSupport.checkEquals(PLAYLIST_UUID_2, second.id(), "第二个歌单 id");
                AsmrTestSupport.checkEquals(0L, second.workCount(), "缺 works_count 时为 0");
                AsmrTestSupport.checkEquals("", second.mainCoverUrl(), "缺封面时为空串");
                AsmrTestSupport.checkEquals("", second.description(), "缺描述时为空串");
                AsmrTestSupport.checkContains(apiQuery.get(), "page=1", "playlists 请求 page=1");
                AsmrTestSupport.checkEquals("Bearer " + AUTH_TOKEN, apiAuthorization.get(), "playlists 携带 Bearer token");
            }
        } catch (Exception e) {
            AsmrTestSupport.fail("playlists 路径失败", e.toString());
        } finally {
            anonymous.close();
        }
    }

    private static void testPlaylistWorks() {
        AsmrTestSupport.section("歌单作品（需登录，UUID id）");
        AsmrApi anonymous = new AsmrApi(apiBase, null, false, 5000);
        try {
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> anonymous.playlistWorks(PLAYLIST_UUID, 1, 5), "匿名 playlistWorks 抛 AsmrException");
            if (thrown instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(401, exception.statusCode(), "匿名 playlistWorks 状态码 401");
                AsmrTestSupport.checkContains(String.valueOf(exception.getMessage()), "需要登录", "歌单作品 401 中文提示");
            }
            try (AsmrApi api = new AsmrApi(apiBase, AUTH_TOKEN, false, 5000)) {
                AsmrPage<AsmrWork> page = api.playlistWorks(PLAYLIST_UUID, 2, 5);
                AsmrTestSupport.checkEquals(2, page.items().size(), "歌单作品解析出 2 条");
                AsmrTestSupport.checkEquals(7L, page.totalCount(), "歌单作品 totalCount");
                AsmrTestSupport.checkContains(apiQuery.get(), "id=" + PLAYLIST_UUID, "请求携带 UUID id");
                AsmrTestSupport.checkContains(apiQuery.get(), "page=2", "歌单作品请求 page");
                AsmrTestSupport.checkContains(apiQuery.get(), "pageSize=5", "歌单作品请求 pageSize");
                AsmrTestSupport.checkEquals("Bearer " + AUTH_TOKEN, apiAuthorization.get(), "playlistWorks 携带 token");

                // v22: 可选 order/sort/subtitle 参数
                AsmrPage<AsmrWork> filtered = api.playlistWorks(PLAYLIST_UUID, 2, 5, "updated_at", "desc", true);
                AsmrTestSupport.checkEquals("/api/playlist/get-playlist-works", apiRawPath.get(),
                        "筛选后路径不变");
                AsmrTestSupport.checkContains(apiQuery.get(), "id=" + PLAYLIST_UUID, "筛选后仍带 UUID id");
                AsmrTestSupport.checkContains(apiQuery.get(), "order=updated_at", "playlistWorks order 下推");
                AsmrTestSupport.checkContains(apiQuery.get(), "sort=desc", "playlistWorks sort 下推");
                AsmrTestSupport.checkContains(apiQuery.get(), "subtitle=1", "playlistWorks subtitle=1");
                AsmrTestSupport.checkEquals(2, filtered.items().size(), "筛选 playlistWorks 解析");

                api.playlistWorks(PLAYLIST_UUID, 2, 5);
                AsmrTestSupport.check(!apiQuery.get().contains("order="), "旧重载不发送 order");
                AsmrTestSupport.check(!apiQuery.get().contains("sort="), "旧重载不发送 sort");
                AsmrTestSupport.check(!apiQuery.get().contains("subtitle="), "旧重载不发送 subtitle");

                api.playlistWorks(PLAYLIST_UUID, 3, 5, " dl_count ", "asc", false);
                AsmrTestSupport.checkContains(apiQuery.get(), "order=dl_count", "order trim 后下推");
                AsmrTestSupport.checkContains(apiQuery.get(), "sort=asc", "sort 下推");
                AsmrTestSupport.check(!apiQuery.get().contains("subtitle="), "subtitleOnly=false 不发送");

                // 分页：服务端返回的 page/pageSize 优先，缺失 totalCount 回退 -1
                AsmrPage<AsmrWork> mapped = api.playlistWorks(PLAYLIST_UUID, 447, 5);
                AsmrTestSupport.checkEquals(9, mapped.page(), "playlistWorks 分页 currentPage 映射");
                AsmrTestSupport.checkEquals(25, mapped.pageSize(), "playlistWorks 分页 pageSize 映射");
                AsmrTestSupport.checkEquals(1000L, mapped.totalCount(), "playlistWorks 分页 totalCount 映射");
                AsmrPage<AsmrWork> noTotal = api.playlistWorks(PLAYLIST_UUID, 444, 5);
                AsmrTestSupport.checkEquals(2, noTotal.items().size(), "playlistWorks 缺 totalCount 仍解析当前页");
                AsmrTestSupport.checkEquals(-1L, noTotal.totalCount(),
                        "playlistWorks 缺 totalCount 回退 -1");

                Throwable invalid = AsmrTestSupport.checkThrows(AsmrException.class,
                        () -> api.playlistWorks("1", 1, 5), "非 UUID id 返回 400");
                if (invalid instanceof AsmrException exception) {
                    AsmrTestSupport.checkEquals(400, exception.statusCode(), "非法歌单 id 状态码 400");
                    AsmrTestSupport.checkContains(String.valueOf(exception.getMessage()), "Invalid value",
                            "非法歌单 id 错误可读");
                }
                AsmrTestSupport.checkThrows(AsmrException.class,
                        () -> api.playlistWorks("  ", 1, 5), "空白歌单 id 直接拒绝");
            }
        } catch (Exception e) {
            AsmrTestSupport.fail("playlistWorks 路径失败", e.toString());
        } finally {
            anonymous.close();
        }
    }

    private static void testSearchFilter() {
        AsmrTestSupport.section("搜索筛选（order/sort/subtitle）");
        try (AsmrApi api = new AsmrApi(apiBase, null, false, 5000)) {
            AsmrPage<AsmrWork> page = api.search("耳语 测试",
                    new SearchFilter("release", "asc", true), 2, 5);
            AsmrTestSupport.checkEquals(2, page.items().size(), "筛选搜索解析出 2 条");
            AsmrTestSupport.checkEquals("/api/search/%E8%80%B3%E8%AF%AD%20%E6%B5%8B%E8%AF%95", apiRawPath.get(),
                    "关键词 UTF-8 百分号编码");
            AsmrTestSupport.checkContains(apiQuery.get(), "order=release", "请求 order=release");
            AsmrTestSupport.checkContains(apiQuery.get(), "sort=asc", "请求 sort=asc");
            AsmrTestSupport.checkContains(apiQuery.get(), "subtitle=1", "请求 subtitle=1");
            AsmrTestSupport.checkContains(apiQuery.get(), "page=2", "请求 page=2");
            AsmrTestSupport.checkContains(apiQuery.get(), "includeTranslationWorks=true", "请求带翻译作品");

            api.search("耳语", 1, 5);
            AsmrTestSupport.checkContains(apiQuery.get(), "order=create_date", "旧 search 重载 order=create_date");
            AsmrTestSupport.checkContains(apiQuery.get(), "sort=desc", "旧 search 重载 sort=desc");
            AsmrTestSupport.checkContains(apiQuery.get(), "subtitle=0", "旧 search 重载 subtitle=0");

            api.search("耳语", null, 1, 5);
            AsmrTestSupport.checkContains(apiQuery.get(), "order=create_date", "null filter 使用默认 order");
            AsmrTestSupport.checkContains(apiQuery.get(), "sort=desc", "null filter 使用默认 sort");

            SearchFilter normalized = new SearchFilter("  RELEASE  ", "  ASC ", true);
            AsmrTestSupport.checkEquals("release", normalized.order(), "order 空白/大小写归一");
            AsmrTestSupport.checkEquals("asc", normalized.sort(), "sort 空白/大小写归一");
            AsmrTestSupport.checkEquals("create_date", new SearchFilter(null, null, false).order(), "缺省 order");
            AsmrTestSupport.checkEquals("desc", new SearchFilter("", "", false).sort(), "缺省 sort");
            AsmrTestSupport.check(!SearchFilter.DEFAULT.subtitleOnly(), "默认不过滤字幕");
            AsmrTestSupport.check(SearchFilter.ORDERS.containsAll(
                    List.of("create_date", "release", "dl_count", "rate_average_2dp")), "order 白名单完整");

            int before = apiRequestCount.get();
            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> new SearchFilter("updated_at", "desc", false), "非法 order 被拒绝");
            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> new SearchFilter("release", "up", false), "非法 sort 被拒绝");
            AsmrTestSupport.checkEquals(before, apiRequestCount.get(), "白名单拒绝不发起网络请求");
        } catch (Exception e) {
            AsmrTestSupport.fail("搜索筛选路径失败", e.toString());
        }
    }

    private static void testMediaHeadersFor() {
        AsmrTestSupport.section("登录态媒体鉴权头 mediaHeadersFor");
        String apiMediaUrl = "https://api.asmr.one/api/media/stream/1683351/1965843";
        AsmrApi defaultApi = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, AUTH_TOKEN, false, 2000);
        try {
            Map<String, String> headers = defaultApi.mediaHeadersFor(apiMediaUrl);
            AsmrTestSupport.checkEquals(Map.of("Authorization", "Bearer " + AUTH_TOKEN), headers,
                    "api.asmr.one 媒体附带 Bearer 原始 token");
            AsmrTestSupport.check(headers.get("Authorization").endsWith(AUTH_TOKEN), "token 未被脱敏");
            AsmrTestSupport.check(!headers.get("Authorization").contains("***"), "不含脱敏掩码");
            AsmrTestSupport.check(defaultApi.mediaHeadersFor(
                    "https://raw.kiko-play-niptan.one/media/stream/x.wav").isEmpty(), "CDN host 不带 token");
            AsmrTestSupport.check(defaultApi.mediaHeadersFor(
                    "https://fast.kiko-play-niptan.one/media/stream/x.m4a").isEmpty(), "fast CDN 不带 token");
            AsmrTestSupport.check(defaultApi.mediaHeadersFor(
                    "https://api.asmr.one.evil.example/api/media/stream/1/2").isEmpty(), "相似域名不带 token");
            AsmrTestSupport.check(defaultApi.mediaHeadersFor("http://api.asmr.one/api/media/stream/1/2").isEmpty(),
                    "http 非同源不带 token");
            AsmrTestSupport.check(defaultApi.mediaHeadersFor(null).isEmpty(), "null URL 返回空 Map");
            AsmrTestSupport.check(defaultApi.mediaHeadersFor("  ").isEmpty(), "空白 URL 返回空 Map");
            AsmrTestSupport.check(defaultApi.mediaHeadersFor("not a url").isEmpty(), "非法 URL 返回空 Map 且不抛异常");
            AsmrTestSupport.check(defaultApi.mediaHeadersFor("ftp://api.asmr.one/x").isEmpty(), "非 http(s) 协议返回空 Map");
        } finally {
            defaultApi.close();
        }
        AsmrTestSupport.check(defaultApi.mediaHeadersFor(apiMediaUrl).isEmpty(), "关闭后不再附带 token");

        AsmrApi anonymous = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, null, false, 2000);
        try {
            AsmrTestSupport.check(anonymous.mediaHeadersFor(apiMediaUrl).isEmpty(), "未登录不附带 token");
        } finally {
            anonymous.close();
        }

        try (AsmrApi local = new AsmrApi(apiBase, AUTH_TOKEN, false, 2000)) {
            Map<String, String> localHeaders = local.mediaHeadersFor(apiOrigin + "/media/123/456");
            AsmrTestSupport.checkEquals("Bearer " + AUTH_TOKEN, localHeaders.get("Authorization"),
                    "与 fetchBytes 一致的「API 根同源」策略");
            AsmrTestSupport.check(local.mediaHeadersFor(apiMediaUrl).isEmpty(),
                    "非当前 API 根 host 不带 token");
        }
    }

    private static void testWorksFilter() {
        AsmrTestSupport.section("works 服务端筛选重载");
        try (AsmrApi api = new AsmrApi(apiBase, null, false, 5000)) {
            AsmrPage<AsmrWork> page = api.works(2, 5, new SearchFilter("release", "asc", true));
            AsmrTestSupport.checkEquals(2, page.items().size(), "works(SearchFilter) 解析出 2 条");
            AsmrTestSupport.checkContains(apiQuery.get(), "order=release", "请求 order=release");
            AsmrTestSupport.checkContains(apiQuery.get(), "sort=asc", "请求 sort=asc");
            AsmrTestSupport.checkContains(apiQuery.get(), "subtitle=1", "请求 subtitle=1");
            AsmrTestSupport.checkContains(apiQuery.get(), "page=2", "请求 page=2");
            AsmrTestSupport.checkContains(apiQuery.get(), "pageSize=5", "请求 pageSize=5");

            api.works(1, 5, "dl_count", "desc");
            AsmrTestSupport.checkContains(apiQuery.get(), "order=dl_count", "旧 works 重载 order 原样发送");
            AsmrTestSupport.checkContains(apiQuery.get(), "subtitle=0", "旧 works 重载 subtitle=0");
        } catch (Exception e) {
            AsmrTestSupport.fail("works 筛选重载失败", e.toString());
        }
    }

    private static void testCircleAndVaWorks() {
        AsmrTestSupport.section("社团/声优作品浏览（v8）");
        try (AsmrApi api = new AsmrApi(apiBase, null, false, 5000)) {
            AsmrPage<AsmrWork> circle = api.circleWorks(CIRCLE_ID, 2, 5);
            AsmrTestSupport.checkEquals(2, circle.items().size(), "社团作品解析 2 条");
            AsmrTestSupport.checkEquals(175L, circle.totalCount(), "社团作品 totalCount");
            AsmrTestSupport.checkContains(apiRawPath.get(), "/circles/" + CIRCLE_ID + "/works", "社团端点路径");
            AsmrTestSupport.checkContains(apiQuery.get(), "page=2", "社团请求 page");
            AsmrTestSupport.checkContains(apiQuery.get(), "pageSize=5", "社团请求 pageSize");
            AsmrTestSupport.checkContains(apiQuery.get(), "subtitle=0", "社团请求 subtitle=0");
            AsmrTestSupport.checkContains(apiQuery.get(), "order=create_date", "社团请求 order");
            AsmrTestSupport.checkContains(apiQuery.get(), "sort=desc", "社团请求 sort");
            AsmrTestSupport.check(apiAuthorization.get() == null, "社团浏览匿名可用");
            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> api.circleWorks(0, 1, 5), "非法社团 ID 被拒绝");

            int before = apiRequestCount.get();
            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> api.vaWorks("  ", 1, 5), "空白声优参数被拒绝");
            AsmrTestSupport.checkEquals(before, apiRequestCount.get(), "参数非法不发请求");

            AsmrPage<AsmrWork> byId = api.vaWorks(VA_UUID, 1, 5);
            AsmrTestSupport.checkEquals(2, byId.items().size(), "按声优 UUID 解析 2 条");
            AsmrTestSupport.checkEquals(372L, byId.totalCount(), "声优作品 totalCount");
            AsmrTestSupport.checkContains(apiRawPath.get(), "/vas/" + VA_UUID + "/works", "声优端点路径");
            AsmrTestSupport.checkContains(apiQuery.get(), "page=1", "声优请求 page");
            AsmrTestSupport.checkContains(apiQuery.get(), "pageSize=5", "声优请求 pageSize");

            AsmrPage<AsmrWork> byName = api.vaWorks("声优A", 1, 5);
            AsmrTestSupport.check(!byName.items().isEmpty(), "按声优名走 search 有结果");
            AsmrTestSupport.checkContains(apiRawPath.get(), "/search/", "按名字走 /search 路径");
            AsmrTestSupport.checkEquals(1L, byName.totalCount(), "按名字 search totalCount");
        } catch (Exception e) {
            AsmrTestSupport.fail("社团/声优浏览失败", e.toString());
        }
    }

    private static void testCreatePlaylist() {
        AsmrTestSupport.section("创建歌单（v8）");
        AsmrApi anonymous = new AsmrApi(apiBase, null, false, 5000);
        try {
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> anonymous.createPlaylist("测试"), "匿名创建歌单 401");
            if (thrown instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(401, exception.statusCode(), "匿名创建歌单状态码 401");
                AsmrTestSupport.checkContains(String.valueOf(exception.getMessage()), "需要登录", "创建歌单 401 中文提示");
            }
        } finally {
            anonymous.close();
        }
        try (AsmrApi api = new AsmrApi(apiBase, null, false, 5000)) {
            int before = apiRequestCount.get();
            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> api.createPlaylist("   "), "空名称被拒绝");
            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> api.createPlaylist("x".repeat(101)), "超长名称被拒绝");
            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> api.createPlaylist("__SYS_PLAYLIST_LIKED"), "系统保留名被拒绝");
            AsmrTestSupport.checkEquals(before, apiRequestCount.get(), "参数校验失败不发请求");

            api.setToken(AUTH_TOKEN);
            AsmrPlaylist created = api.createPlaylist(" 测试歌单 ");
            AsmrTestSupport.checkEquals(PLAYLIST_UUID_3, created.id(), "创建返回歌单 id");
            AsmrTestSupport.checkEquals("测试歌单", created.name(), "创建返回歌单名（trim）");
            AsmrTestSupport.checkEquals("POST", apiMethod.get(), "创建使用 POST");
            AsmrTestSupport.checkEquals("/api/playlist/create-playlist", apiRawPath.get(), "创建端点路径");
            AsmrTestSupport.checkEquals("Bearer " + AUTH_TOKEN, apiAuthorization.get(), "创建携带 token");
            AsmrTestSupport.checkContains(apiBody.get(), "\"name\":\"测试歌单\"", "body name 已 trim");
            AsmrTestSupport.checkContains(apiBody.get(), "\"privacy\":0", "body privacy=0（私享）");
            AsmrTestSupport.checkContains(apiBody.get(), "\"locale\":\"\"", "body locale");
            AsmrTestSupport.checkContains(apiBody.get(), "\"description\":\"\"", "body description");
            AsmrTestSupport.checkContains(apiBody.get(), "\"works\":[]", "body works 空数组");
            AsmrTestSupport.checkContains(apiContentType.get(), "application/json", "创建请求 Content-Type");

            AsmrPlaylist replayed = api.createPlaylist("回查歌单");
            AsmrTestSupport.checkEquals(PLAYLIST_UUID_3, replayed.id(), "result:true 时回查歌单 id");
            AsmrTestSupport.checkEquals("回查歌单", replayed.name(), "回查歌单名");
        } catch (Exception e) {
            AsmrTestSupport.fail("创建歌单失败", e.toString());
        }
    }

    private static void testDeleteReview() {
        AsmrTestSupport.section("取消收藏 DELETE /review?work_id=<id>（0.2.9）");
        AsmrApi anonymous = new AsmrApi(apiBase, null, false, 5000);
        try {
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> anonymous.deleteReview(321), "匿名 deleteReview 抛 AsmrException");
            if (thrown instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(401, exception.statusCode(), "匿名 deleteReview 状态码 401");
                AsmrTestSupport.checkContains(String.valueOf(exception.getMessage()), "需要登录",
                        "匿名 deleteReview 中文提示");
            }
            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> anonymous.deleteReview(0), "非法作品 ID 本地拒绝");
        } finally {
            anonymous.close();
        }
        try (AsmrApi api = new AsmrApi(apiBase, AUTH_TOKEN, false, 5000)) {
            int before = apiRequestCount.get();
            api.deleteReview(321);
            AsmrTestSupport.checkEquals("DELETE", apiMethod.get(), "deleteReview 方法 DELETE");
            AsmrTestSupport.checkEquals("/api/review", apiRawPath.get(),
                    "deleteReview 路径 /review（query 参数，不是路径段）");
            AsmrTestSupport.checkContains(apiQuery.get(), "work_id=321", "deleteReview query work_id=321");
            AsmrTestSupport.check(!apiRawPath.get().endsWith("/321"), "deleteReview 不再使用路径参数");
            AsmrTestSupport.checkEquals("Bearer " + AUTH_TOKEN, apiAuthorization.get(),
                    "deleteReview 携带 Bearer token");
            AsmrTestSupport.checkEquals(before + 1, apiRequestCount.get(), "成功仅 1 次请求");

            int notFoundBefore = apiRequestCount.get();
            Throwable notFound = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.deleteReview(404), "404 deleteReview 抛 AsmrException");
            if (notFound instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(404, exception.statusCode(), "deleteReview 404 状态码");
            }
            AsmrTestSupport.checkContains(apiQuery.get(), "work_id=404", "404 请求仍带 work_id=404");
            AsmrTestSupport.checkEquals(notFoundBefore + 1, apiRequestCount.get(),
                    "deleteReview 404 不重试（仅 1 次请求）");

            int serverErrorBefore = apiRequestCount.get();
            Throwable serverError = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.deleteReview(500), "5xx deleteReview 抛 AsmrException");
            if (serverError instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(500, exception.statusCode(), "deleteReview 5xx 状态码");
            }
            AsmrTestSupport.checkEquals(serverErrorBefore + 1, apiRequestCount.get(),
                    "deleteReview 5xx 不重试（DELETE 不走 GET 重试层）");

            int invalidBefore = apiRequestCount.get();
            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> api.deleteReview(0), "token 态非法 ID 本地拒绝");
            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> api.deleteReview(-1), "负作品 ID 本地拒绝");
            AsmrTestSupport.checkEquals(invalidBefore, apiRequestCount.get(), "非法 ID 不发请求");
        } catch (Exception e) {
            AsmrTestSupport.fail("deleteReview 路径失败", e.toString());
        }
    }

    private static void testMarkStatus() {
        AsmrTestSupport.section("标记状态 PUT /review 与读取");
        AsmrApi anonymous = new AsmrApi(apiBase, null, false, 5000);
        try {
            Throwable put = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> anonymous.updateMarkStatus(1683351, "marked"), "匿名 PUT /review 401");
            if (put instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(401, exception.statusCode(), "匿名标记状态码 401");
                AsmrTestSupport.checkContains(String.valueOf(exception.getMessage()), "需要登录", "标记 401 中文提示");
            }
            AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> anonymous.markStatus(1683351), "匿名读取标记 401");
        } finally {
            anonymous.close();
        }
        AsmrTestSupport.checkEquals(
                List.of("marked", "listening", "listened", "replay", "postponed"),
                AsmrApi.MARK_PROGRESSES, "progress 白名单");
        try (AsmrApi api = new AsmrApi(apiBase, AUTH_TOKEN, false, 5000)) {
            api.updateMarkStatus(1683351, "marked");
            AsmrTestSupport.checkEquals("PUT", apiMethod.get(), "PUT /review 方法");
            AsmrTestSupport.checkEquals("{\"work_id\":1683351,\"progress\":\"marked\"}", apiBody.get(), "PUT body");
            AsmrTestSupport.checkEquals("Bearer " + AUTH_TOKEN, apiAuthorization.get(), "标记请求携带 token");
            AsmrTestSupport.checkEquals("listening", api.markStatus(1683351), "读取 progress");
            AsmrTestSupport.checkContains(apiQuery.get(), "v=2", "读取使用 /works/{id}?v=2");
            AsmrTestSupport.checkEquals(null, api.markStatus(1683352), "无标记返回 null");
            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> api.updateMarkStatus(1683351, "bad"), "非法 progress 被拒绝");
            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> api.updateMarkStatus(0, "marked"), "非法 workId 被拒绝");
        } catch (Exception e) {
            AsmrTestSupport.fail("标记状态路径失败", e.toString());
        }
    }

    private static void testPlaylistMembershipOps() {
        AsmrTestSupport.section("歌单添加/移除/存在状态");
        AsmrApi anonymous = new AsmrApi(apiBase, null, false, 5000);
        try {
            AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> anonymous.addWorkToPlaylist(PLAYLIST_UUID, 321), "匿名 add 401");
            AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> anonymous.removeWorkFromPlaylist(PLAYLIST_UUID, 321), "匿名 remove 401");
            Throwable status = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> anonymous.workPlaylistStatus(321, 1), "匿名存在状态 401");
            if (status instanceof AsmrException exception) {
                AsmrTestSupport.checkContains(String.valueOf(exception.getMessage()), "需要登录", "存在状态 401 中文提示");
            }
        } finally {
            anonymous.close();
        }
        try (AsmrApi api = new AsmrApi(apiBase, AUTH_TOKEN, false, 5000)) {
            api.addWorkToPlaylist(PLAYLIST_UUID, 321);
            AsmrTestSupport.checkEquals("/api/playlist/add-works-to-playlist", apiRawPath.get(), "add 端点路径");
            AsmrTestSupport.checkEquals("POST", apiMethod.get(), "add 方法 POST");
            AsmrTestSupport.checkEquals("{\"id\":\"" + PLAYLIST_UUID + "\",\"works\":[321]}", apiBody.get(),
                    "add body 含歌单 UUID 与作品 id");
            api.removeWorkFromPlaylist(PLAYLIST_UUID, 321);
            AsmrTestSupport.checkEquals("/api/playlist/remove-works-from-playlist", apiRawPath.get(), "remove 端点路径");
            AsmrTestSupport.checkEquals("POST", apiMethod.get(), "remove 方法 POST");

            List<PlaylistMembership> memberships = api.workPlaylistStatus(321, 2);
            AsmrTestSupport.checkEquals(2, memberships.size(), "存在状态解析 2 个歌单");
            PlaylistMembership first = memberships.get(0);
            AsmrTestSupport.checkEquals(PLAYLIST_UUID, first.playlist().id(), "成员歌单 id");
            AsmrTestSupport.checkEquals("我的收藏", first.playlist().name(), "成员歌单 name");
            AsmrTestSupport.checkEquals(3L, first.playlist().workCount(), "成员歌单 workCount");
            AsmrTestSupport.check(first.contains(), "contains=true");
            AsmrTestSupport.check(first.exists(), "exists() 别名一致");
            PlaylistMembership second = memberships.get(1);
            AsmrTestSupport.checkEquals("__SYS_PLAYLIST_LIKED", second.playlist().name(), "系统歌单 name 原样透传");
            AsmrTestSupport.check(!second.contains(), "contains=false");
            AsmrTestSupport.checkContains(apiQuery.get(), "workID=321", "请求携带 workID");
            AsmrTestSupport.checkContains(apiQuery.get(), "page=2", "请求 page=2");
            AsmrTestSupport.checkContains(apiQuery.get(), "version=2", "请求 version=2");

            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> api.addWorkToPlaylist("  ", 321), "空白歌单 ID 被拒绝");
            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> api.removeWorkFromPlaylist(PLAYLIST_UUID, 0), "非法作品 ID 被拒绝");
        } catch (Exception e) {
            AsmrTestSupport.fail("歌单操作路径失败", e.toString());
        }
    }

    private static void testDetailAllFiles() {
        AsmrTestSupport.section("完整文件树 allFiles/tree");
        try (AsmrApi api = new AsmrApi(apiBase, null, false, 5000)) {
            AsmrWorkDetail detail = api.detail(321);
            AsmrTestSupport.checkEquals(1, detail.audioFiles().size(), "audioFiles 兼容不变");
            AsmrTestSupport.checkEquals(3, detail.textFiles().size(), "textFiles 兼容（vtt + 说明.txt + README）");
            AsmrTestSupport.checkEquals(7, detail.allFiles().size(), "allFiles 全量 7 个文件节点");
            List<String> types = detail.allFiles().stream().map(AsmrFile::type).toList();
            AsmrTestSupport.checkEquals(List.of("audio", "image", "pdf", "text", "text", "other", "text"), types,
                    "全部文件类型与深度优先顺序");
            AsmrFile noUrl = detail.allFiles().get(5);
            AsmrTestSupport.checkEquals("无地址.bin", noUrl.title(), "无地址文件仍保留");
            AsmrTestSupport.checkEquals(null, noUrl.url(), "url 允许为 null");
            AsmrTestSupport.check(!noUrl.hasUrl(), "hasUrl=false");
            AsmrTestSupport.checkEquals("音频/WAV", detail.allFiles().get(0).folder(), "folder 保留相对路径");
            AsmrTestSupport.checkEquals("https://cdn.example/1-download.wav", detail.allFiles().get(0).downloadUrl(),
                    "audio downloadUrl 解析自 mediaDownloadUrl");
            AsmrTestSupport.check(detail.allFiles().get(0).hasDownloadUrl(), "audio hasDownloadUrl");
            AsmrTestSupport.checkEquals("https://cdn.example/1.wav", detail.allFiles().get(0).url(),
                    "audio url 仍为 stream 优先");
            AsmrTestSupport.checkEquals("https://cdn.example/cover-download.png",
                    detail.allFiles().get(1).downloadUrl(), "image downloadUrl");
            AsmrTestSupport.checkEquals("https://cdn.example/script-download.pdf",
                    detail.allFiles().get(2).downloadUrl(), "pdf downloadUrl");
            AsmrTestSupport.checkEquals("https://api.asmr.one/api/media/stream/321/3",
                    detail.allFiles().get(2).url(), "pdf url 仍为 stream 优先");
            AsmrTestSupport.checkEquals(null, detail.allFiles().get(3).downloadUrl(),
                    "无 mediaDownloadUrl 时 downloadUrl 为 null");
            AsmrTestSupport.check(!detail.allFiles().get(3).hasDownloadUrl(), "hasDownloadUrl=false");
            AsmrTestSupport.checkEquals("https://cdn.example/readme.txt",
                    detail.allFiles().get(3).preferredDownloadUrl(), "无 downloadUrl 时下载回退 url");
            AsmrFile legacyFile = new AsmrFile("audio", "legacy.wav", "1/2", "https://cdn.example/legacy.wav", 9, "");
            AsmrTestSupport.checkEquals(null, legacyFile.downloadUrl(), "旧 6 参构造器 downloadUrl=null");
            AsmrTestSupport.check(!legacyFile.hasDownloadUrl(), "旧构造器 hasDownloadUrl=false");

            AsmrDirNode root = detail.tree();
            AsmrTestSupport.checkEquals("", root.path(), "根目录 path 为空");
            AsmrTestSupport.checkEquals(1, root.folders().size(), "根目录 1 个子目录");
            AsmrDirNode audioDir = root.folders().get(0);
            AsmrTestSupport.checkEquals("音频", audioDir.name(), "子目录名");
            AsmrTestSupport.checkEquals(2, audioDir.folders().size(), "音频下 WAV + 空目录");
            AsmrTestSupport.checkEquals("WAV", audioDir.folders().get(0).name(), "WAV 子目录顺序");
            AsmrDirNode emptyDir = audioDir.folders().get(1);
            AsmrTestSupport.checkEquals("空目录", emptyDir.name(), "空目录保留");
            AsmrTestSupport.check(emptyDir.isEmpty(), "空目录 isEmpty");
            AsmrTestSupport.checkEquals(4, audioDir.folders().get(0).files().size(), "WAV 下 4 个文件");
            AsmrTestSupport.checkEquals(2, audioDir.files().size(), "音频目录下 vtt + 无地址 bin");
            AsmrTestSupport.checkEquals("Track01.wav.vtt", audioDir.files().get(0).title(), "音频目录文件顺序");
            AsmrTestSupport.checkEquals("无地址.bin", audioDir.files().get(1).title(), "无地址文件仍在树中");
            AsmrTestSupport.checkEquals(1, root.files().size(), "根目录 1 个 README");
            AsmrTestSupport.checkEquals(7, root.flattenFiles().size(), "树拍平数量与 allFiles 一致");

            AsmrWorkDetail legacy = new AsmrWorkDetail(detail.work(), detail.audioFiles(), detail.textFiles());
            AsmrTestSupport.checkEquals(4, legacy.allFiles().size(), "旧 3 参构造器派生 allFiles");
            AsmrTestSupport.check(legacy.tree() != null, "旧 3 参构造器派生 tree");
            AsmrTestSupport.checkEquals(detail.audioFiles(), legacy.audioFiles(), "旧构造器 audioFiles 不变");
        } catch (Exception e) {
            AsmrTestSupport.fail("完整文件树路径失败", e.toString());
        }
    }

    private static void testDomainConfiguration() {
        AsmrTestSupport.section("多域名配置 API");
        AsmrApi api = new AsmrApi(apiBase, null, false, 1000);
        try {
            AsmrTestSupport.check(!api.isAutoDomain(), "自定义 base 默认固定域");
            api.setDomain("asmr-200.com");
            AsmrTestSupport.checkEquals("asmr-200.com", api.currentDomain(), "setDomain 域名归一");
            AsmrTestSupport.checkEquals("https://api.asmr-200.com/api", api.currentBaseUrl(), "域名转 API 根");
            AsmrTestSupport.check(!api.isAutoDomain(), "显式域名不是 auto");
            api.setDomain("https://api.asmr-100.com/api");
            AsmrTestSupport.checkEquals("asmr-100.com", api.currentDomain(), "完整 base URL 归一");
            api.setDomain("auto");
            AsmrTestSupport.check(api.isAutoDomain(), "auto 恢复自动探测");
            AsmrTestSupport.checkEquals("asmr.one", api.currentDomain(), "auto 初始域 asmr.one");
            api.setBaseUrl("http://127.0.0.1:1234/api");
            AsmrTestSupport.checkEquals("127.0.0.1:1234", api.currentDomain(), "setBaseUrl 保留 host:port");
            AsmrTestSupport.check(!api.isAutoDomain(), "setBaseUrl 固定域");
        } finally {
            api.close();
        }
    }

    private static void testDomainFailover() throws Exception {
        AsmrTestSupport.section("多域名自动探测与缓存");
        int deadPort = unusedPort();
        AtomicInteger goodHits = new AtomicInteger();
        HttpServer good = startEphemeral(exchange -> {
            goodHits.incrementAndGet();
            try {
                sendJson(exchange, 200, singleWorkJson(999, "domain-b", 1, 1));
            } finally {
                exchange.close();
            }
        });
        String goodBase = "http://127.0.0.1:" + good.getAddress().getPort() + "/api";
        AsmrApi api = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, AUTH_TOKEN, false, 1500);
        try {
            api.setDomainCandidates(List.of("http://127.0.0.1:" + deadPort + "/api", goodBase));
            AsmrPage<AsmrWork> page = api.works(1, 5, "create_date", "desc");
            AsmrTestSupport.checkEquals(1, page.items().size(), "候选域探测后请求成功");
            AsmrTestSupport.checkEquals(999L, page.items().get(0).id(), "数据来自可用域");
            AsmrTestSupport.checkEquals("127.0.0.1:" + good.getAddress().getPort(), api.currentDomain(),
                    "当前域切换为可用域");
            AsmrTestSupport.check(goodHits.get() >= 2, "探测 + 业务请求都命中可用域（实际 " + goodHits.get() + "）");
            int before = goodHits.get();
            api.works(1, 5, "create_date", "desc");
            AsmrTestSupport.checkEquals(before + 1, goodHits.get(), "10 分钟内复用探测结果（不再探测）");
        } finally {
            api.close();
            good.stop(0);
        }
    }

    private static void testDomainRequestFailover() throws Exception {
        AsmrTestSupport.section("请求中途失败切换下一域");
        AtomicInteger primaryHits = new AtomicInteger();
        HttpServer primary = startEphemeral(exchange -> {
            primaryHits.incrementAndGet();
            try {
                Map<String, String> params = parseQuery(exchange.getRequestURI().getRawQuery());
                int pageSize = asInt(params.get("pageSize"), 20);
                if (pageSize == 1) {
                    sendJson(exchange, 200, singleWorkJson(111, "probe", 1, 1));
                } else {
                    sendJson(exchange, 500, "{\"error\":\"primary down\"}");
                }
            } finally {
                exchange.close();
            }
        });
        AtomicInteger secondaryHits = new AtomicInteger();
        HttpServer secondary = startEphemeral(exchange -> {
            secondaryHits.incrementAndGet();
            try {
                sendJson(exchange, 200, singleWorkJson(777, "secondary", 1, 5));
            } finally {
                exchange.close();
            }
        });
        String primaryBase = "http://127.0.0.1:" + primary.getAddress().getPort() + "/api";
        String secondaryBase = "http://127.0.0.1:" + secondary.getAddress().getPort() + "/api";
        AsmrApi api = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, null, false, 1500);
        try {
            api.setDomainCandidates(List.of(primaryBase, secondaryBase));
            AsmrPage<AsmrWork> page = api.works(1, 5, "create_date", "desc");
            AsmrTestSupport.checkEquals(1, page.items().size(), "主域 5xx 后切换成功");
            AsmrTestSupport.checkEquals(777L, page.items().get(0).id(), "数据来自第二域");
            AsmrTestSupport.checkEquals("127.0.0.1:" + secondary.getAddress().getPort(), api.currentDomain(),
                    "当前域=第二域");
            AsmrTestSupport.check(primaryHits.get() >= 2, "主域先探测再收到失败请求（实际 " + primaryHits.get() + "）");
            AsmrTestSupport.check(secondaryHits.get() >= 1, "第二域收到业务请求（实际 " + secondaryHits.get() + "）");
        } finally {
            api.close();
            primary.stop(0);
            secondary.stop(0);
        }
    }

    private static void testRetryReliability() {
        AsmrTestSupport.section("瞬态错误重试与 auto 域名回退（v0.2.7）");

        // 1) 连接中断 → 重试 1 次成功 + 诊断
        try (AsmrApi api = new AsmrApi(apiBase, AUTH_TOKEN, false, 5000)) {
            int before = tracksRetryOnceHits.get();
            AsmrWorkDetail detail = api.detail(5001);
            AsmrTestSupport.checkEquals(before + 2, tracksRetryOnceHits.get(),
                    "连接中断后重试成功（共 2 次请求）");
            AsmrTestSupport.checkEquals(1, detail.audioFiles().size(), "重试成功后详情解析正常");
            String diagnostics = api.lastDetailDiagnostics();
            AsmrTestSupport.checkContains(diagnostics, "attempts=2", "诊断 attempts=2");
            AsmrTestSupport.checkContains(diagnostics, "domain=", "诊断含 domain");
            AsmrTestSupport.checkContains(diagnostics, "fallback=none", "无域名回退时 fallback=none");
            AsmrTestSupport.check(!diagnostics.contains("http"), "诊断不含完整 URL");
            AsmrTestSupport.check(!diagnostics.contains(AUTH_TOKEN), "诊断不含 token");
            AtomicReference<String> sink = new AtomicReference<>();
            api.setDiagnosticSink(sink::set);
            tracksRetryOnceHits.set(0);
            api.detail(5001);
            AsmrTestSupport.check(sink.get() != null && sink.get().contains("attempts=2"),
                    "诊断 sink 收到 messages");
        } catch (Exception e) {
            AsmrTestSupport.fail("连接中断重试失败", e.toString());
        }

        // 2) 5xx → 重试 1 次成功
        try (AsmrApi api = new AsmrApi(apiBase, null, false, 5000)) {
            int before = tracks500FirstHits.get();
            api.detail(5002);
            AsmrTestSupport.checkEquals(before + 2, tracks500FirstHits.get(),
                    "5xx 后重试成功（共 2 次请求）");
            AsmrTestSupport.checkContains(api.lastDetailDiagnostics(), "attempts=2", "5xx 诊断 attempts=2");
        } catch (Exception e) {
            AsmrTestSupport.fail("5xx 重试失败", e.toString());
        }

        // 3) 4xx 不重试（快速失败）
        try (AsmrApi api = new AsmrApi(apiBase, null, false, 5000)) {
            int before = apiRequestCount.get();
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.detail(404), "4xx 详情抛 AsmrException");
            AsmrTestSupport.checkEquals(before + 1, apiRequestCount.get(), "4xx 只请求 1 次（不重试）");
            if (thrown instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(404, exception.statusCode(), "4xx 状态码保留");
            }
            AsmrTestSupport.checkContains(api.lastDetailDiagnostics(), "attempts=1", "4xx 诊断 attempts=1");
        } catch (Exception e) {
            AsmrTestSupport.fail("4xx 快速失败路径失败", e.toString());
        }

        // 4) JSON 解析错误不重试（请求只有 1 次，解析在重试循环之外）
        try (AsmrApi api = new AsmrApi(apiBase, null, false, 5000)) {
            int before = tracksBadJsonHits.get();
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.detail(7771), "非 JSON 详情抛 AsmrException");
            AsmrTestSupport.checkEquals(before + 1, tracksBadJsonHits.get(), "JSON 解析错误不重试");
            if (thrown != null) {
                AsmrTestSupport.checkContains(String.valueOf(thrown.getMessage()), "响应解析失败",
                        "解析错误可读");
            }
        } catch (Exception e) {
            AsmrTestSupport.fail("JSON 解析错误路径失败", e.toString());
        }

        // 5) TLS 握手失败（https 指向明文 HTTP fixture）→ 重试 2 次后放弃
        try (AsmrApi tls = new AsmrApi("https://127.0.0.1:" + apiPort + "/api", null, false, 3000)) {
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> tls.detail(1683351), "握手失败抛 AsmrException");
            AsmrTestSupport.checkContains(tls.lastDetailDiagnostics(), "attempts=3",
                    "握手中断重试 2 次（总 3 次）");
            AsmrTestSupport.check(causeChainContains(thrown, SSLException.class),
                    "异常 cause 链包含 SSLException");
        } catch (Exception e) {
            AsmrTestSupport.fail("握手失败重试路径失败", e.toString());
        }

        // 6) auto 域名：当前域 3 次 5xx 后切下一候选域成功，结束保留原选择
        AtomicInteger secondaryTracks = new AtomicInteger();
        HttpServer secondary = null;
        try {
            secondary = startEphemeral(exchange -> {
                try {
                    if (exchange.getRequestURI().getPath().startsWith("/api/tracks/")) {
                        secondaryTracks.incrementAndGet();
                        sendJson(exchange, 200, tracksJson101());
                    } else {
                        sendJson(exchange, 200, worksJson(1, 1, 1));
                    }
                } catch (IOException ignored) {
                    // 测试 fixture 静默收尾。
                } finally {
                    exchange.close();
                }
            });
            String secondaryBase = "http://127.0.0.1:" + secondary.getAddress().getPort() + "/api";
            String primaryDomain = apiOrigin.substring("http://".length());
            try (AsmrApi api = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, null, false, 1500)) {
                api.setDomainCandidates(List.of(apiBase, secondaryBase));
                int before = tracks500AlwaysHits.get();
                AsmrWorkDetail detail = api.detail(5003);
                AsmrTestSupport.checkEquals(1, detail.audioFiles().size(), "回退域名详情成功");
                AsmrTestSupport.checkEquals(3, tracks500AlwaysHits.get() - before,
                        "当前域最多 3 次尝试后回退");
                AsmrTestSupport.checkEquals(1, secondaryTracks.get(), "下一候选域尝试 1 次");
                AsmrTestSupport.checkContains(api.lastDetailDiagnostics(), "fallback=",
                        "诊断含 fallback 域名");
                AsmrTestSupport.checkContains(api.lastDetailDiagnostics(), "attempts=4",
                        "诊断 attempts=4（3 次当前域 + 1 次回退）");
                AsmrTestSupport.checkEquals(primaryDomain, api.currentDomain(),
                        "请求结束恢复原域名选择");
                AsmrTestSupport.check(api.isAutoDomain(), "仍为 auto 模式");
            }
        } catch (Exception e) {
            AsmrTestSupport.fail("auto 域名回退失败", e.toString());
        } finally {
            if (secondary != null) secondary.stop(0);
        }

        // 7) fetchBytes：瞬态重试 1 次成功；4xx 不重试
        try (AsmrApi api = new AsmrApi(apiBase, null, false, 5000)) {
            int before = flakyPngHits.get();
            byte[] bytes = api.fetchBytes(apiOrigin + "/api/flaky.png");
            AsmrTestSupport.checkEquals(JPEG_BYTES.length, bytes.length, "fetchBytes 重试成功");
            AsmrTestSupport.checkEquals(before + 2, flakyPngHits.get(), "fetchBytes 瞬态重试 1 次");
            int requestsBefore = apiRequestCount.get();
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.fetchBytes(apiBase + "/download/notfound"), "fetchBytes 404 抛异常");
            AsmrTestSupport.checkEquals(requestsBefore + 1, apiRequestCount.get(), "fetchBytes 4xx 不重试");
            if (thrown instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(404, exception.statusCode(), "fetchBytes 4xx 状态码保留");
            }
        } catch (Exception e) {
            AsmrTestSupport.fail("fetchBytes 重试路径失败", e.toString());
        }

        // 8) v25：列表 GET 公共层瞬态重试 1 次（/works 首次断连/5xx → 第二次成功）
        try (AsmrApi api = new AsmrApi(apiBase, null, false, 5000)) {
            int before = worksRetryOnceHits.get();
            AsmrPage<AsmrWork> retried = api.works(555, 5, "create_date", "desc");
            AsmrTestSupport.checkEquals(before + 2, worksRetryOnceHits.get(),
                    "works 首次连接中断后重试 1 次成功（共 2 次请求）");
            AsmrTestSupport.checkEquals(2, retried.items().size(), "列表重试成功后解析 2 条");
            AsmrTestSupport.checkEquals(42L, retried.totalCount(), "列表重试成功 totalCount");

            int before500 = works500FirstHits.get();
            AsmrPage<AsmrWork> retried500 = api.works(556, 5, "create_date", "desc");
            AsmrTestSupport.checkEquals(before500 + 2, works500FirstHits.get(),
                    "works 首次 5xx 后重试 1 次成功（共 2 次请求）");
            AsmrTestSupport.checkEquals(42L, retried500.totalCount(), "5xx 重试成功 totalCount");

            int before404 = apiRequestCount.get();
            AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.works(404, 5, "create_date", "desc"), "works 404 抛异常");
            AsmrTestSupport.checkEquals(before404 + 1, apiRequestCount.get(),
                    "列表 4xx 不重试（仅 1 次请求）");

            int beforeParse = apiRequestCount.get();
            AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.works(777, 5, "create_date", "desc"), "works 非 JSON 抛异常");
            AsmrTestSupport.checkEquals(beforeParse + 1, apiRequestCount.get(),
                    "列表 JSON 解析错误不重试（仅 1 次请求）");

            int beforeExhaust = apiRequestCount.get();
            Throwable exhausted = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.works(500, 5, "create_date", "desc"), "works 持续 5xx 抛异常");
            AsmrTestSupport.checkEquals(beforeExhaust + 2, apiRequestCount.get(),
                    "列表 5xx 耗尽后共 2 次请求（1 次重试）");
            if (exhausted instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(500, exception.statusCode(), "5xx 状态码保留");
            }
        } catch (Exception e) {
            AsmrTestSupport.fail("列表 GET 公共层重试路径失败", e.toString());
        }
    }

    private static boolean causeChainContains(Throwable throwable, Class<?> type) {
        Throwable current = throwable;
        while (current != null) {
            if (type.isInstance(current)) return true;
            current = current.getCause();
        }
        return false;
    }

    private static void testDownloadTo() throws Exception {
        AsmrTestSupport.section("文件下载 downloadTo");
        // 不写系统临时目录（宿主/沙箱可能 ACL 限制）：统一放项目 build 下。
        Path workRoot = Path.of("build", "asmr-download-test");
        Files.createDirectories(workRoot);
        Path dir = Files.createTempDirectory(workRoot, "run-");
        AsmrApi api = new AsmrApi(apiBase, null, false, 5000);
        try {
            // 1) 200 + 进度 + 覆盖已有文件 + 原子落盘
            Path target = dir.resolve("ok.bin");
            Files.writeString(target, "junk");
            AtomicInteger callbacks = new AtomicInteger();
            AtomicReference<Long> lastDownloaded = new AtomicReference<>(-1L);
            AtomicReference<Long> lastTotal = new AtomicReference<>(-2L);
            api.downloadTo(apiOrigin + "/api/download/ok", target, (downloaded, total) -> {
                callbacks.incrementAndGet();
                lastDownloaded.set(downloaded);
                lastTotal.set(total);
            });
            AsmrTestSupport.checkEquals((long) DOWNLOAD_BYTES.length, Files.size(target), "200 下载大小正确");
            AsmrTestSupport.check(Arrays.equals(DOWNLOAD_BYTES, Files.readAllBytes(target)), "200 下载内容一致");
            AsmrTestSupport.check(callbacks.get() > 0, "收到进度回调");
            AsmrTestSupport.checkEquals((long) DOWNLOAD_BYTES.length, lastDownloaded.get(), "最终 downloaded=文件大小");
            AsmrTestSupport.checkEquals((long) DOWNLOAD_BYTES.length, lastTotal.get(), "total=Content-Length");
            AsmrTestSupport.checkEquals(0L, countPartFiles(dir), "成功后无 .part 残留");

            // 2) 短读 → Range 续传
            Path resumed = dir.resolve("resume.bin");
            int before = rangeDownloadRequests.get();
            api.downloadTo(apiOrigin + "/api/download/range", resumed, null);
            AsmrTestSupport.check(Arrays.equals(DOWNLOAD_BYTES, Files.readAllBytes(resumed)),
                    "短读后 Range 续传内容一致");
            AsmrTestSupport.check(rangeDownloadRequests.get() - before >= 2,
                    "发生短读重试（请求数 " + (rangeDownloadRequests.get() - before) + "）");
            AsmrTestSupport.checkEquals(0L, countPartFiles(dir), "续传成功后无 .part 残留");

            // 3) 401 → 中文异常；带 token 后成功
            Throwable auth = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.downloadTo(apiOrigin + "/api/download/auth", dir.resolve("auth.bin"), null),
                    "匿名下载受限文件 401");
            if (auth instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(401, exception.statusCode(), "下载 401 状态码");
                AsmrTestSupport.checkContains(String.valueOf(exception.getMessage()), "需要登录", "下载 401 中文提示");
            }
            api.setToken(AUTH_TOKEN);
            api.downloadTo(apiOrigin + "/api/download/auth", dir.resolve("auth.bin"), null);
            AsmrTestSupport.checkEquals((long) DOWNLOAD_BYTES.length, Files.size(dir.resolve("auth.bin")),
                    "带 token 下载受限文件成功");
            api.setToken(null);

            // 4) 404 → 状态码 + 失败清理
            Throwable notFound = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.downloadTo(apiOrigin + "/api/download/notfound", dir.resolve("missing.bin"), null),
                    "404 抛 AsmrException");
            if (notFound instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(404, exception.statusCode(), "下载 404 状态码");
            }
            AsmrTestSupport.check(!Files.exists(dir.resolve("missing.bin")), "失败不创建目标文件");
            AsmrTestSupport.checkEquals(0L, countPartFiles(dir), "失败后无 .part 残留");

            // 5) 302 到 CDN：不携带 token
            cdnAuthorization.set(null);
            api.setToken(AUTH_TOKEN);
            Path redirected = dir.resolve("cdn.bin");
            api.downloadTo(apiOrigin + "/api/download/redirect-cdn", redirected, null);
            api.setToken(null);
            AsmrTestSupport.checkEquals((long) JPEG_BYTES.length, Files.size(redirected), "重定向后内容正确");
            AsmrTestSupport.check(cdnAuthorization.get() == null, "重定向到 CDN 不带 Authorization");

            // 6) 进度回调抛异常 = 取消
            Path cancelled = dir.resolve("cancel.bin");
            AsmrTestSupport.checkThrows(RuntimeException.class,
                    () -> api.downloadTo(apiOrigin + "/api/download/ok", cancelled,
                            (downloaded, total) -> {
                                throw new CancellationException("user cancelled");
                            }),
                    "回调抛异常取消下载");
            AsmrTestSupport.check(!Files.exists(cancelled), "取消后目标文件不存在");
            AsmrTestSupport.checkEquals(0L, countPartFiles(dir), "取消后无 .part 残留");

            // 7) Thread.interrupt() 取消
            Thread.currentThread().interrupt();
            try {
                Throwable interrupted = AsmrTestSupport.checkThrows(AsmrException.class,
                        () -> api.downloadTo(apiOrigin + "/api/download/ok", dir.resolve("int.bin"), null),
                        "线程中断取消下载");
                if (interrupted instanceof AsmrException exception) {
                    AsmrTestSupport.checkContains(String.valueOf(exception.getMessage()), "取消", "中断错误可读");
                }
            } finally {
                Thread.interrupted();
            }
            AsmrTestSupport.check(!Files.exists(dir.resolve("int.bin")), "中断后目标文件不存在");
            AsmrTestSupport.checkEquals(0L, countPartFiles(dir), "中断后无 .part 残留");

            // 8) 超时：短 timeout 客户端遇到慢响应，重试后仍失败并清理
            AsmrApi slowApi = new AsmrApi(apiBase, null, false, 300);
            try {
                long startedAt = System.nanoTime();
                Throwable timedOut = AsmrTestSupport.checkThrows(AsmrException.class,
                        () -> slowApi.downloadTo(apiOrigin + "/api/download/slow", dir.resolve("slow.bin"), null),
                        "慢响应超时抛 AsmrException");
                long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;
                AsmrTestSupport.check(elapsedMs < 5000, "下载超时在有限时间内失败（实际 " + elapsedMs + " ms）");
                if (timedOut instanceof AsmrException exception) {
                    AsmrTestSupport.checkContains(String.valueOf(exception.getMessage()), "超时", "下载超时错误可读");
                }
            } finally {
                slowApi.close();
            }
            AsmrTestSupport.check(!Files.exists(dir.resolve("slow.bin")), "超时后目标文件不存在");
            AsmrTestSupport.checkEquals(0L, countPartFiles(dir), "超时后无 .part 残留");
        } finally {
            api.close();
            deleteRecursively(dir);
        }
    }

    private static void testClosedClient() throws IOException, InterruptedException {
        AsmrTestSupport.section("关闭语义");
        AsmrApi api = new AsmrApi(apiBase, null, false, 5000);
        api.close();
        AsmrTestSupport.check(api.isClosed(), "close 后可查询关闭状态");
        Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                () -> api.works(1, 5, "create_date", "desc"), "关闭后 works 抛异常");
        if (thrown != null) {
            AsmrTestSupport.checkContains(String.valueOf(thrown.getMessage()), "已关闭", "关闭错误可读");
        }
        AsmrTestSupport.checkThrows(AsmrException.class,
                () -> api.fetchBytes(apiBase + "/cover/101.jpg"), "关闭后 fetchBytes 抛异常");
        api.close();
        AsmrTestSupport.check(api.isClosed(), "重复 close 安全");

        // ------------------------------------------------------------------
        // v21：历史浏览存储
        // ------------------------------------------------------------------
        AsmrTestSupport.section("v21 历史浏览存储");
        Path historyDir = Files.createTempDirectory(Path.of("build"), "asmr-history-");
        try {
            Path historyFile = historyDir.resolve("history.json");
            AsmrHistoryStore store = new AsmrHistoryStore(historyFile);
            long now = System.currentTimeMillis();
            store.record(new AsmrHistoryStore.Entry(101L, "RJ000001", "作品A", "社团A",
                    "http://cover/a.jpg", "", false, now - 3000), 20);
            store.record(new AsmrHistoryStore.Entry(102L, "RJ000002", "作品B", "社团B",
                    "", "", true, now - 2000), 20);
            AsmrTestSupport.checkEquals(2, store.list().size(), "记录两条");
            AsmrTestSupport.checkEquals(102L, store.list().get(0).workId(), "最新记录在最前");
            store.record(new AsmrHistoryStore.Entry(101L, "RJ000001", "作品A", "社团A",
                    "http://cover/a.jpg", "", false, now), 20);
            AsmrTestSupport.checkEquals(2, store.list().size(), "同 workId+local 去重");
            AsmrTestSupport.checkEquals(101L, store.list().get(0).workId(), "去重后置顶");
            for (int i = 0; i < 30; i++) {
                store.record(new AsmrHistoryStore.Entry(200L + i, "RJ9" + i, "批量" + i, "",
                        "", "", false, now + i), 10);
            }
            AsmrTestSupport.checkEquals(10, store.list().size(), "超限截断到 limit");
            AsmrTestSupport.checkEquals(229L, store.list().get(0).workId(), "截断保留最新");
            AsmrHistoryStore reloaded = new AsmrHistoryStore(historyFile);
            AsmrTestSupport.checkEquals(10, reloaded.list().size(), "持久化重载");
            AsmrTestSupport.checkEquals(229L, reloaded.list().get(0).workId(), "重载顺序保持");
            AsmrTestSupport.check(Files.isRegularFile(historyFile), "history.json 已写盘");
            AsmrTestSupport.check(reloaded.remove(229L, false), "remove 存在的条目返回 true");
            AsmrTestSupport.checkEquals(9, reloaded.list().size(), "remove 后条目减少");
            AsmrTestSupport.check(!reloaded.remove(229L, false), "remove 不存在返回 false");

            Path disabledDir = Files.createTempDirectory(Path.of("build"), "asmr-history-off-");
            try {
                Path disabledFile = disabledDir.resolve("history.json");
                AsmrHistoryStore disabled = new AsmrHistoryStore(disabledFile);
                disabled.record(new AsmrHistoryStore.Entry(301L, "RJ000301", "关闭前", "",
                        "", "", false, now), 20);
                int beforeSize = disabled.list().size();
                byte[] beforeBytes = Files.readAllBytes(disabledFile);
                disabled.record(new AsmrHistoryStore.Entry(302L, "RJ000302", "关闭后", "",
                        "", "", false, now + 1), 0);
                AsmrTestSupport.checkEquals(beforeSize, disabled.list().size(),
                        "limit=0 不新增记录");
                AsmrTestSupport.check(!disabled.enabled(), "limit=0 enabled() 为 false");
                AsmrTestSupport.check(Arrays.equals(beforeBytes,
                                Files.readAllBytes(disabledFile)),
                        "limit=0 record 不写盘");
                disabled.record(new AsmrHistoryStore.Entry(303L, "RJ000303", "恢复", "",
                        "", "", false, now + 2), 20);
                AsmrTestSupport.checkEquals(2, disabled.list().size(), "limit 恢复后继续记录");
                disabled.clear();
                AsmrTestSupport.check(disabled.list().isEmpty(), "clear 后为空");
            } finally {
                deleteRecursively(disabledDir);
            }

            Path concurrentDir = Files.createTempDirectory(Path.of("build"), "asmr-history-concurrent-");
            try {
                AsmrHistoryStore concurrent = new AsmrHistoryStore(
                        concurrentDir.resolve("history.json"));
                ExecutorService pool = Executors.newFixedThreadPool(4);
                try {
                    AtomicInteger done = new AtomicInteger();
                    for (int t = 0; t < 4; t++) {
                        final int thread = t;
                        pool.execute(() -> {
                            for (int i = 0; i < 25; i++) {
                                long id = 5000L + thread * 100L + i;
                                concurrent.record(new AsmrHistoryStore.Entry(id,
                                        "RJ" + id, "并发" + i, "", "", "",
                                        i % 2 == 0, now + i), 100);
                            }
                            done.incrementAndGet();
                        });
                    }
                    pool.shutdown();
                    AsmrTestSupport.check(pool.awaitTermination(30,
                                    java.util.concurrent.TimeUnit.SECONDS),
                            "并发写入在超时内完成");
                    AsmrTestSupport.checkEquals(4, done.get(), "四个线程全部完成");
                    AsmrTestSupport.checkEquals(100, concurrent.list().size(),
                            "并发后条目数受上限约束");
                    AsmrHistoryStore concurrentReloaded = new AsmrHistoryStore(
                            concurrentDir.resolve("history.json"));
                    AsmrTestSupport.checkEquals(100, concurrentReloaded.list().size(),
                            "并发写盘可重载");
                } finally {
                    pool.shutdownNow();
                }
            } finally {
                deleteRecursively(concurrentDir);
            }

            AsmrTestSupport.checkEquals(20, AsmrConfig.normalizeHistoryLimit(null),
                    "白名单 null→20");
            AsmrTestSupport.checkEquals(20, AsmrConfig.normalizeHistoryLimit(37),
                    "白名单非法→20");
            AsmrTestSupport.checkEquals(0, AsmrConfig.normalizeHistoryLimit(0),
                    "白名单 0=不记录");
            AsmrTestSupport.checkEquals(200, AsmrConfig.normalizeHistoryLimit(200),
                    "白名单 200 保留");
            AsmrTestSupport.checkEquals(20, AsmrConfig.defaults().historyLimit(),
                    "默认上限 20");
        } finally {
            deleteRecursively(historyDir);
        }
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static HttpServer startEphemeral(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.createContext("/", handler);
        server.start();
        return server;
    }

    private static int unusedPort() {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        } catch (IOException e) {
            return 9;
        }
    }

    private static String singleWorkJson(long id, String title, int currentPage, int pageSize) {
        return "{\"works\":[{\"id\":" + id + ",\"title\":\"" + title + "\"}],"
                + "\"pagination\":{\"currentPage\":" + currentPage
                + ",\"pageSize\":" + pageSize + ",\"totalCount\":1}}";
    }

    private static long countPartFiles(Path dir) throws IOException {
        try (var stream = Files.list(dir)) {
            return stream.filter(path -> path.getFileName().toString().endsWith(".part")).count();
        }
    }

    private static void deleteRecursively(Path dir) {
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 测试清理失败不影响结果。
                }
            });
        } catch (IOException ignored) {
            // 清理失败不影响结果。
        }
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        sendRaw(exchange, status, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendRaw(HttpExchange exchange, int status, String contentType, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(body);
        }
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> params = new HashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) return params;
        for (String pair : rawQuery.split("&")) {
            int index = pair.indexOf('=');
            if (index < 0) {
                params.put(decode(pair), "");
            } else {
                params.put(decode(pair.substring(0, index)), decode(pair.substring(index + 1)));
            }
        }
        return params;
    }

    private static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static int asInt(String value, int fallback) {
        try {
            return value == null ? fallback : Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String readAll(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = input.read(buffer)) != -1) {
            output.write(buffer, 0, read);
        }
        return output.toString(StandardCharsets.UTF_8);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
