package io.github.saltasmr.test;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.github.saltasmr.asmr.AsmrApi;
import io.github.saltasmr.asmr.AsmrAudioFile;
import io.github.saltasmr.asmr.AsmrDirNode;
import io.github.saltasmr.asmr.AsmrException;
import io.github.saltasmr.asmr.AsmrFile;
import io.github.saltasmr.asmr.AsmrPage;
import io.github.saltasmr.asmr.AsmrTextFile;
import io.github.saltasmr.asmr.AsmrVa;
import io.github.saltasmr.asmr.AsmrWork;
import io.github.saltasmr.asmr.AsmrWorkDetail;
import io.github.saltasmr.asmr.SearchFilter;

/**
 * 真实网络探针：对 {@code https://api.asmr.one/api} 做匿名只读验证。
 *
 * <p>步骤：最新列表 → 搜索 → 热门 → 取一个作品的 tracks 详情 → 用封面 URL 下载字节并校验
 * JPEG/PNG magic → 对第一条音频发 Range 请求（只读 2 字节），确认媒体地址可直接播放。
 * 不会下载整段音频，也不打印完整媒体 URL（只打印 host / 状态码 / Content-Type）。</p>
 *
 * <p>运行：{@code java -cp "build\test-classes;build\classes" io.github.saltasmr.test.AsmrApiLiveProbe}
 * （加 {@code --direct} 可强制直连，绕过系统代理）。</p>
 */
public final class AsmrApiLiveProbe {

    private static final int TIMEOUT_MS = 20_000;

    private AsmrApiLiveProbe() {
    }

    public static void main(String[] args) {
        boolean systemProxy = !Arrays.asList(args).contains("--direct");
        System.out.println("ASMR.ONE live probe: base=" + AsmrApi.DEFAULT_BASE_URL
                + ", systemProxy=" + systemProxy + ", timeout=" + TIMEOUT_MS + "ms");
        AsmrApi api = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, null, systemProxy, TIMEOUT_MS);
        try {
            AsmrWork firstWork = probeWorks(api);
            probeWorkSourceFields(firstWork);
            probeSearch(api);
            probePopular(api);
            AsmrWorkDetail detail = probeDetail(api, firstWork);
            probeCover(api, detail.work());
            probeMediaRange(detail.audioFiles().get(0));
            String apiMediaUrl = probeMediaHosts(detail);
            probeSearchFilter(api);
            probeAuthBehavior(systemProxy, apiMediaUrl);
            probeAllFiles(detail);
            probeDomains(systemProxy);
            probeMarkAndPlaylistOps(systemProxy);
            probeSystemPlaylistSentinels(systemProxy);
            probeDownloadReal(detail);
            probeRjAndBrowse(systemProxy);
            probeCreatePlaylistAuth(systemProxy);
            probeDeleteReviewAuth(systemProxy);
        } catch (Throwable thrown) {
            AsmrTestSupport.fail("live probe 意外中断", thrown.getClass().getSimpleName() + ": " + thrown.getMessage());
        } finally {
            api.close();
        }
        AsmrTestSupport.finish("AsmrApiLiveProbe");
    }

    private static AsmrWork probeWorks(AsmrApi api) throws IOException {
        AsmrTestSupport.section("1) 最新作品列表 GET /works");
        AsmrPage<AsmrWork> page = api.works(1, 5, "create_date", "desc");
        AsmrTestSupport.checkEquals(5, page.items().size(), "pageSize=5 实际返回 5 条");
        AsmrTestSupport.checkEquals(1, page.page(), "pagination.currentPage=1");
        AsmrTestSupport.checkEquals(5, page.pageSize(), "pagination.pageSize=5");
        AsmrTestSupport.check(page.totalCount() > 0, "pagination.totalCount > 0");
        AsmrTestSupport.check(page.hasNext(), "hasNext=true");
        AsmrWork first = page.items().get(0);
        checkWorkFields(first);
        AsmrTestSupport.info("totalCount=" + page.totalCount()
                + ", 首条 id=" + first.id()
                + ", 社团=" + first.circleName()
                + ", 标签=" + first.tags().size()
                + ", 声优=" + first.vas().size()
                + ", 封面 host=" + hostOf(first.coverUrl()));
        return first;
    }

    private static void probeSearch(AsmrApi api) throws IOException {
        AsmrTestSupport.section("2) 搜索 GET /search/{keyword}");
        AsmrPage<AsmrWork> page = api.search("耳语", 1, 3);
        AsmrTestSupport.check(page.items().size() > 0, "搜索返回非空");
        AsmrTestSupport.check(page.totalCount() > 0, "搜索 totalCount > 0");
        AsmrTestSupport.checkEquals(3, page.pageSize(), "搜索 pageSize=3");
        AsmrWork first = page.items().get(0);
        checkWorkFields(first);
        AsmrTestSupport.info("keyword=耳语, 返回 " + page.items().size() + " 条, totalCount=" + page.totalCount()
                + ", 首条 id=" + first.id());
    }

    private static void probePopular(AsmrApi api) throws IOException {
        AsmrTestSupport.section("3) 热门 POST /recommender/popular");
        AsmrPage<AsmrWork> page = api.popular(1, 3);
        AsmrTestSupport.check(page.items().size() > 0, "热门返回非空");
        AsmrTestSupport.checkEquals(3, page.items().size(), "热门 pageSize=3 实际返回 3 条");
        AsmrTestSupport.check(page.totalCount() > 0, "热门 totalCount > 0");
        checkWorkFields(page.items().get(0));
        AsmrTestSupport.info("热门返回 " + page.items().size() + " 条, totalCount=" + page.totalCount()
                + ", 首条 id=" + page.items().get(0).id());
    }

    private static AsmrWorkDetail probeDetail(AsmrApi api, AsmrWork work) throws IOException {
        AsmrTestSupport.section("4) 作品详情 GET /tracks/{id}?v=1");
        AsmrWorkDetail detail = api.detail(work.id());
        AsmrTestSupport.checkEquals(work.id(), detail.work().id(), "详情 work.id 与请求一致");
        AsmrTestSupport.checkEquals(work.title(), detail.work().title(), "详情复用列表中的作品标题");
        AsmrTestSupport.check(!detail.audioFiles().isEmpty(), "audioFiles 非空");
        boolean allHttps = true;
        for (AsmrAudioFile file : detail.audioFiles()) {
            if (file.url() == null || !file.url().startsWith("https://")) allHttps = false;
        }
        AsmrTestSupport.check(allHttps, "所有音频 URL 均为 https");
        AsmrTestSupport.check(detail.textFiles().size() >= 0, "textFiles 解析（允许 0）");
        AsmrAudioFile firstAudio = detail.audioFiles().get(0);
        AsmrTestSupport.check(!firstAudio.title().isEmpty(), "首条音频 title 非空");
        AsmrTestSupport.check(firstAudio.hash().contains("/"), "音频 hash 形如 workId/fileId");
        AsmrTestSupport.info("workId=" + work.id()
                + ", audioFiles=" + detail.audioFiles().size()
                + ", textFiles=" + detail.textFiles().size()
                + ", 首条音频 id=" + firstAudio.id()
                + ", size=" + firstAudio.size()
                + ", media host=" + hostOf(firstAudio.url()));
        return detail;
    }

    private static void probeCover(AsmrApi api, AsmrWork work) throws IOException {
        AsmrTestSupport.section("5) 封面下载校验 magic");
        String coverUrl = work.coverUrl();
        AsmrTestSupport.check(coverUrl.startsWith("https://"), "封面 URL 为 https");
        byte[] cover = api.fetchBytes(coverUrl);
        AsmrTestSupport.check(cover.length > 1000, "封面字节数 > 1000（实际 " + cover.length + "）");
        boolean jpeg = cover.length > 3 && (cover[0] & 0xFF) == 0xFF && (cover[1] & 0xFF) == 0xD8
                && (cover[2] & 0xFF) == 0xFF;
        boolean png = cover.length > 8 && (cover[0] & 0xFF) == 0x89 && (cover[1] & 0xFF) == 0x50
                && (cover[2] & 0xFF) == 0x4E && (cover[3] & 0xFF) == 0x47;
        AsmrTestSupport.check(jpeg || png, "封面 magic 为 JPEG 或 PNG");
        AsmrTestSupport.info("封面 host=" + hostOf(coverUrl) + ", bytes=" + cover.length
                + ", 格式=" + (jpeg ? "JPEG" : png ? "PNG" : "unknown"));
    }

    private static void probeMediaRange(AsmrAudioFile audio) {
        AsmrTestSupport.section("6) 音频媒体地址 Range 探测（只读 2 字节）");
        String url = audio.url();
        HttpURLConnection connection = null;
        try {
            URI uri = URI.create(url);
            connection = (HttpURLConnection) uri.toURL().openConnection(Proxy.NO_PROXY);
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            connection.setRequestProperty("User-Agent", AsmrApi.USER_AGENT);
            connection.setRequestProperty("Range", "bytes=0-1");
            connection.setInstanceFollowRedirects(true);
            int status = connection.getResponseCode();
            String contentType = connection.getContentType();
            String contentRange = connection.getHeaderField("Content-Range");
            int read = 0;
            try (InputStream input = connection.getInputStream()) {
                byte[] head = new byte[2];
                int current;
                while (read < head.length && (current = input.read(head, read, head.length - read)) != -1) {
                    read += current;
                }
            }
            AsmrTestSupport.check(status == 200 || status == 206, "媒体地址返回 2xx（实际 " + status + "）");
            AsmrTestSupport.check(read >= 1, "读取到至少 1 字节媒体数据（实际 " + read + "）");
            boolean audioType = contentType != null && contentType.toLowerCase().startsWith("audio/");
            AsmrTestSupport.check(audioType, "Content-Type 为 audio/*（实际 " + contentType + "）");
            AsmrTestSupport.info("media host=" + hostOf(url) + ", status=" + status
                    + ", Content-Type=" + contentType
                    + ", Content-Range=" + contentRange
                    + ", 读取字节=" + read);
        } catch (IOException e) {
            AsmrTestSupport.fail("媒体 Range 探测失败", e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static String probeMediaHosts(AsmrWorkDetail detail) {
        AsmrTestSupport.section("7) 匿名 detail 的媒体 host 分布");
        Map<String, Integer> audioHosts = new LinkedHashMap<>();
        Map<String, Integer> textHosts = new LinkedHashMap<>();
        for (AsmrAudioFile file : detail.audioFiles()) audioHosts.merge(hostOf(file.url()), 1, Integer::sum);
        for (AsmrTextFile file : detail.textFiles()) textHosts.merge(hostOf(file.url()), 1, Integer::sum);
        AsmrTestSupport.info("audio hosts=" + audioHosts);
        AsmrTestSupport.info("text  hosts=" + textHosts);
        boolean audioHttps = detail.audioFiles().stream().allMatch(file -> file.url().startsWith("https://"));
        boolean textHttps = detail.textFiles().stream().allMatch(file -> file.url().startsWith("https://"));
        AsmrTestSupport.check(audioHttps, "音频 URL 全为 https");
        AsmrTestSupport.check(textHttps, "文本 URL 全为 https");

        String apiMediaUrl = null;
        for (AsmrTextFile file : detail.textFiles()) {
            if ("api.asmr.one".equals(hostOf(file.url()))) {
                apiMediaUrl = file.url();
                break;
            }
        }
        if (apiMediaUrl == null) {
            for (AsmrAudioFile file : detail.audioFiles()) {
                if ("api.asmr.one".equals(hostOf(file.url()))) {
                    apiMediaUrl = file.url();
                    break;
                }
            }
        }
        if (apiMediaUrl == null && !detail.textFiles().isEmpty()) apiMediaUrl = detail.textFiles().get(0).url();
        if (apiMediaUrl == null && !detail.audioFiles().isEmpty()) apiMediaUrl = detail.audioFiles().get(0).url();
        AsmrTestSupport.check(apiMediaUrl != null, "找到可用于鉴权探测的媒体地址");
        if (apiMediaUrl != null) AsmrTestSupport.info("鉴权探测用媒体 host=" + hostOf(apiMediaUrl));
        return apiMediaUrl;
    }

    private static void probeSearchFilter(AsmrApi api) throws IOException {
        AsmrTestSupport.section("8) 搜索筛选实测（order/sort/subtitle）");
        AsmrPage<AsmrWork> subtitleOnly = api.search("耳语", new SearchFilter("release", "asc", true), 1, 3);
        AsmrTestSupport.check(subtitleOnly.items().size() > 0, "筛选搜索返回非空");
        AsmrTestSupport.check(subtitleOnly.items().stream().allMatch(AsmrWork::hasSubtitle),
                "subtitle=1 的结果全部带字幕");
        AsmrPage<AsmrWork> baseline = api.search("耳语", SearchFilter.DEFAULT, 1, 3);
        AsmrTestSupport.check(baseline.totalCount() >= subtitleOnly.totalCount(), "subtitle=1 结果集不大于默认");
        AsmrTestSupport.check(api.search("耳语", new SearchFilter("dl_count", "desc", false), 1, 3)
                .items().size() > 0, "order=dl_count 可用");
        AsmrTestSupport.check(api.search("耳语", new SearchFilter("rate_average_2dp", "desc", false), 1, 3)
                .items().size() > 0, "order=rate_average_2dp 可用");
        AsmrWork first = subtitleOnly.items().get(0);
        AsmrTestSupport.info("默认 totalCount=" + baseline.totalCount()
                + "; 仅字幕 totalCount=" + subtitleOnly.totalCount()
                + "; 首条 release=" + first.releaseDate() + ", dl=" + first.dlCount());
    }

    private static void probeAuthBehavior(boolean systemProxy, String apiMediaUrl) {
        AsmrTestSupport.section("9) 登录态鉴权行为（匿名 / 错误 token）");
        AsmrApi anonymous = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, null, systemProxy, TIMEOUT_MS);
        try {
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> anonymous.review(1, 5), "匿名 review 抛 AsmrException");
            if (thrown instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(401, exception.statusCode(), "匿名 review 状态码 401");
                AsmrTestSupport.checkContains(String.valueOf(exception.getMessage()), "需要登录",
                        "review 401 中文提示包含「需要登录」");
                AsmrTestSupport.checkContains(String.valueOf(exception.detail()), "No authorization token",
                        "保留服务端 401 摘要");
                AsmrTestSupport.info("匿名 review 状态=401, detail=" + exception.detail());
            }
            AsmrTestSupport.check(anonymous.mediaHeadersFor(apiMediaUrl).isEmpty(), "匿名 mediaHeadersFor 返回空");
        } catch (Exception e) {
            AsmrTestSupport.fail("匿名鉴权探测失败", e.toString());
        } finally {
            anonymous.close();
        }

        AsmrApi wrong = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, "invalid-token-abc", systemProxy, TIMEOUT_MS);
        try {
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> wrong.review(1, 5), "错误 token review 抛 AsmrException");
            if (thrown instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(401, exception.statusCode(), "错误 token review 状态码 401");
                AsmrTestSupport.checkContains(String.valueOf(exception.getMessage()), "需要登录", "错误 token 中文提示");
                AsmrTestSupport.info("错误 token review 状态=401, detail=" + exception.detail());
            }
            Map<String, String> apiHeaders = wrong.mediaHeadersFor("https://api.asmr.one/api/media/stream/1/2");
            AsmrTestSupport.checkEquals("Bearer invalid-token-abc", apiHeaders.get("Authorization"),
                    "api.asmr.one 媒体附带 Authorization（原始 token 形态）");
            AsmrTestSupport.check(wrong.mediaHeadersFor("https://raw.kiko-play-niptan.one/media/stream/x").isEmpty(),
                    "CDN 媒体不附带 Authorization");
            AsmrTestSupport.info("mediaHeadersFor: api.asmr.one -> Authorization；CDN -> 空（token 不打印）");

            if (apiMediaUrl != null && "api.asmr.one".equals(hostOf(apiMediaUrl))) {
                Proxy proxy = probeProxy();
                int anonymousStatus = headStatus(apiMediaUrl, null, proxy);
                int wrongTokenStatus = headStatus(apiMediaUrl, "Bearer invalid-token-abc", proxy);
                AsmrTestSupport.check(anonymousStatus < 500, "匿名 HEAD api.asmr.one 媒体不是 5xx（实际 " + anonymousStatus + "）");
                AsmrTestSupport.check(wrongTokenStatus < 500, "错误 token HEAD api.asmr.one 媒体不是 5xx（实际 " + wrongTokenStatus + "）");
                AsmrTestSupport.info("HEAD api.asmr.one 媒体: 匿名=" + anonymousStatus + ", 错误 token="
                        + wrongTokenStatus + "（公开作品均为 200；登录限定作品预期 401）");
            } else {
                AsmrTestSupport.info("本作品媒体 URL 不在 api.asmr.one，跳过媒体 HEAD 鉴权观测");
            }
        } catch (Exception e) {
            AsmrTestSupport.fail("错误 token 鉴权探测失败", e.toString());
        } finally {
            wrong.close();
        }
    }

    private static int headStatus(String url, String authorization, Proxy proxy) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) URI.create(url).toURL().openConnection(proxy);
        try {
            connection.setRequestMethod("HEAD");
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            connection.setRequestProperty("User-Agent", AsmrApi.USER_AGENT);
            if (authorization != null) connection.setRequestProperty("Authorization", authorization);
            connection.setInstanceFollowRedirects(true);
            return connection.getResponseCode();
        } finally {
            connection.disconnect();
        }
    }

    private static Proxy probeProxy() {
        String hostPort = AsmrApi.detectSystemProxyHostPort();
        if (hostPort == null) return Proxy.NO_PROXY;
        int colon = hostPort.lastIndexOf(':');
        if (colon <= 0) return Proxy.NO_PROXY;
        String host = hostPort.substring(0, colon);
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        try {
            int port = Integer.parseInt(hostPort.substring(colon + 1));
            return new Proxy(Proxy.Type.HTTP, new InetSocketAddress(host, port));
        } catch (RuntimeException e) {
            return Proxy.NO_PROXY;
        }
    }

    private static void probeAllFiles(AsmrWorkDetail detail) {
        AsmrTestSupport.section("10) 完整文件树 allFiles/tree");
        List<AsmrFile> allFiles = detail.allFiles();
        AsmrTestSupport.check(!allFiles.isEmpty(), "allFiles 非空");
        AsmrTestSupport.check(allFiles.size() >= detail.audioFiles().size() + detail.textFiles().size(),
                "allFiles 覆盖 audio + text（" + allFiles.size() + "）");
        Map<String, Integer> typeCounts = new LinkedHashMap<>();
        for (AsmrFile file : allFiles) {
            typeCounts.merge(file.type(), 1, Integer::sum);
        }
        AsmrTestSupport.info("allFiles=" + allFiles.size() + ", 类型分布=" + typeCounts);
        AsmrDirNode root = detail.tree();
        AsmrTestSupport.check(root != null, "tree 非空");
        AsmrTestSupport.checkEquals(allFiles.size(), root.flattenFiles().size(), "树拍平数量等于 allFiles");
        AsmrTestSupport.info("树根: folders=" + root.folders().size() + ", files=" + root.files().size());
        boolean hasFolder = allFiles.stream().anyMatch(file -> !file.folder().isEmpty());
        AsmrTestSupport.check(hasFolder, "至少一个文件带 folder 层级");

        // 每类型 sample 的 url / downloadUrl 实测（v6）
        for (String type : List.of(AsmrFile.TYPE_AUDIO, AsmrFile.TYPE_TEXT,
                AsmrFile.TYPE_IMAGE, AsmrFile.TYPE_PDF, AsmrFile.TYPE_OTHER)) {
            AsmrFile sample = firstOfType(allFiles, type);
            if (sample == null) {
                AsmrTestSupport.info("类型 " + type + " 在本作品不存在（跳过）");
                continue;
            }
            AsmrTestSupport.info("类型 " + type + ": title=" + sample.title()
                    + ", folder=" + sample.folder()
                    + ", urlHost=" + hostOf(sample.url())
                    + ", downloadHost=" + hostOf(sample.downloadUrl())
                    + ", size=" + sample.size());
            AsmrTestSupport.check(sample.hasUrl(), type + " sample 有 url");
            AsmrTestSupport.check(sample.hasDownloadUrl(), type + " sample 有 downloadUrl");
            AsmrTestSupport.checkEquals(sample.downloadUrl(), sample.preferredDownloadUrl(),
                    type + " preferredDownloadUrl 使用 downloadUrl");
            AsmrTestSupport.check(!sample.hash().isEmpty(), type + " sample hash 非空");
        }
    }

    private static AsmrFile firstOfType(List<AsmrFile> files, String type) {
        for (AsmrFile file : files) {
            if (type.equals(file.type())) return file;
        }
        return null;
    }

    private static void probeDownloadReal(AsmrWorkDetail detail) {
        AsmrTestSupport.section("14) 真实小文件下载（图片 / PDF）");
        AsmrFile image = firstOfType(detail.allFiles(), AsmrFile.TYPE_IMAGE);
        AsmrFile pdf = firstOfType(detail.allFiles(), AsmrFile.TYPE_PDF);
        AsmrTestSupport.check(image != null, "找到 image 文件 sample");
        AsmrTestSupport.check(pdf != null, "找到 pdf 文件 sample");
        Path root = Path.of("build", "asmr-live-download");
        Path dir;
        try {
            Files.createDirectories(root);
            dir = Files.createTempDirectory(root, "run-");
        } catch (IOException e) {
            AsmrTestSupport.fail("无法创建下载测试目录", e.toString());
            return;
        }
        AsmrApi downloader = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, null, true, TIMEOUT_MS);
        try {
            if (image != null) downloadAndVerify(downloader, image, dir.resolve("image.bin"), "IMAGE_MAGIC");
            if (pdf != null) downloadAndVerify(downloader, pdf, dir.resolve("script.pdf"), "PDF_MAGIC");
        } finally {
            downloader.close();
            deleteRecursively(dir);
        }
    }

    private static void downloadAndVerify(AsmrApi api, AsmrFile file, Path target, String magicKind) {
        String url = file.preferredDownloadUrl();
        AsmrTestSupport.check(url != null, file.type() + " preferredDownloadUrl 非空");
        if (url == null) return;
        AtomicInteger callbacks = new AtomicInteger();
        AtomicReference<Long> lastDownloaded = new AtomicReference<>(-1L);
        try {
            api.downloadTo(url, target, (downloaded, total) -> {
                callbacks.incrementAndGet();
                lastDownloaded.set(downloaded);
            });
            long size = Files.size(target);
            AsmrTestSupport.check(size > 0, file.type() + " 下载字节数 > 0（实际 " + size + "）");
            AsmrTestSupport.checkEquals(size, lastDownloaded.get(), file.type() + " 进度最终值=文件大小");
            AsmrTestSupport.check(callbacks.get() > 0, file.type() + " 有进度回调");
            byte[] head = new byte[8];
            int read;
            try (InputStream input = Files.newInputStream(target)) {
                read = input.read(head);
            }
            boolean ok = switch (magicKind) {
                case "IMAGE_MAGIC" -> read >= 8 && (((head[0] & 0xFF) == 0x89 && (head[1] & 0xFF) == 0x50
                        && (head[2] & 0xFF) == 0x4E && (head[3] & 0xFF) == 0x47)
                        || ((head[0] & 0xFF) == 0xFF && (head[1] & 0xFF) == 0xD8 && (head[2] & 0xFF) == 0xFF));
                case "PDF_MAGIC" -> read >= 4 && head[0] == '%' && head[1] == 'P' && head[2] == 'D' && head[3] == 'F';
                default -> read > 0;
            };
            AsmrTestSupport.check(ok, file.type() + " magic 校验（" + magicKind + "）");
            AsmrTestSupport.info(file.type() + " 下载完成: title=" + file.title()
                    + ", host=" + hostOf(url) + ", bytes=" + size
                    + ", 进度回调=" + callbacks.get());
        } catch (IOException e) {
            AsmrTestSupport.fail(file.type() + " 真实下载失败",
                    e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private static void deleteRecursively(Path dir) {
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 清理失败不影响结果。
                }
            });
        } catch (IOException ignored) {
            // 清理失败不影响结果。
        }
    }

    private static void probeDomains(boolean systemProxy) {
        AsmrTestSupport.section("11) 多域名探测（四个域 + auto）");
        String[] domains = {"asmr.one", "asmr-100.com", "asmr-200.com", "asmr-300.com"};
        for (String domain : domains) {
            AsmrApi client = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, null, systemProxy, TIMEOUT_MS);
            try {
                client.setDomain(domain);
                AsmrPage<AsmrWork> page = client.works(1, 1, "create_date", "desc");
                AsmrTestSupport.checkEquals(1, page.items().size(), domain + " /works 返回 1 条");
                AsmrWork first = page.items().get(0);
                AsmrTestSupport.checkContains(hostOf(first.coverUrl()), domain, domain + " 封面使用对应域");
                AsmrTestSupport.info(domain + ": currentDomain=" + client.currentDomain()
                        + ", works=1, totalCount=" + page.totalCount()
                        + ", cover host=" + hostOf(first.coverUrl()));
            } catch (Throwable thrown) {
                AsmrTestSupport.fail("域名 " + domain + " 探测失败", thrown.getMessage());
            } finally {
                client.close();
            }
        }
        AsmrApi auto = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, null, systemProxy, TIMEOUT_MS);
        try {
            AsmrPage<AsmrWork> page = auto.works(1, 1, "create_date", "desc");
            AsmrTestSupport.check(!page.items().isEmpty(), "auto 模式 works 非空");
            AsmrTestSupport.check(auto.isAutoDomain(), "默认实例为 auto 模式");
            AsmrTestSupport.info("auto 当前选用域=" + auto.currentDomain()
                    + ", base=" + auto.currentBaseUrl());
        } catch (Throwable thrown) {
            AsmrTestSupport.fail("auto 域名模式失败", thrown.getMessage());
        } finally {
            auto.close();
        }
    }

    private static void probeMarkAndPlaylistOps(boolean systemProxy) {
        AsmrTestSupport.section("12) 标记/歌单操作（匿名/错误 token 401）");
        String playlistId = "550e8400-e29b-41d4-a716-446655440000";
        AsmrApi anonymous = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, null, systemProxy, TIMEOUT_MS);
        try {
            assertLoginRequired(() -> anonymous.updateMarkStatus(1683351, "marked"), "匿名 updateMarkStatus");
            assertLoginRequired(() -> anonymous.markStatus(1683351), "匿名 markStatus");
            assertLoginRequired(() -> anonymous.addWorkToPlaylist(playlistId, 1683351), "匿名 addWorkToPlaylist");
            assertLoginRequired(() -> anonymous.removeWorkFromPlaylist(playlistId, 1683351),
                    "匿名 removeWorkFromPlaylist");
            assertLoginRequired(() -> anonymous.workPlaylistStatus(1683351, 1), "匿名 workPlaylistStatus");
        } finally {
            anonymous.close();
        }
        AsmrApi wrong = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, "invalid-token-abc", systemProxy, TIMEOUT_MS);
        try {
            assertLoginRequired(() -> wrong.updateMarkStatus(1683351, "marked"), "错误 token updateMarkStatus");
        } finally {
            wrong.close();
        }
        AsmrApi local = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, null, systemProxy, TIMEOUT_MS);
        try {
            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> local.updateMarkStatus(1683351, "bad"), "非法 progress 本地拒绝");
        } finally {
            local.close();
        }
    }

    private static void probeSystemPlaylistSentinels(boolean systemProxy) {
        AsmrTestSupport.section("13) 系统歌单哨兵形态");
        AsmrApi anonymous = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, null, systemProxy, TIMEOUT_MS);
        try {
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> anonymous.playlistWorks("__SYS_PLAYLIST_LIKED", 1, 1),
                    "哨兵 name 不能当 playlist id（服务端校验拒绝）");
            if (thrown instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(400, exception.statusCode(), "哨兵 id 返回 400（非 UUID）");
                AsmrTestSupport.info("playlistWorks(__SYS_PLAYLIST_LIKED) => HTTP " + exception.statusCode()
                        + ", detail=" + exception.detail());
            }
            AsmrTestSupport.info("系统歌单：服务端 playlist.name 为 __SYS_PLAYLIST_LIKED / "
                    + "__SYS_PLAYLIST_MARKED，UI 映射中文名；匿名 get-playlists 401，无法取得实际 id");
        } finally {
            anonymous.close();
        }
    }

    private static void assertLoginRequired(AsmrTestSupport.ThrowingRunnable action, String what) {
        Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class, action, what);
        if (thrown instanceof AsmrException exception) {
            AsmrTestSupport.checkEquals(401, exception.statusCode(), what + " 状态码 401");
            AsmrTestSupport.checkContains(String.valueOf(exception.getMessage()), "需要登录", what + " 中文提示");
        }
    }

    private static void probeWorkSourceFields(AsmrWork work) {
        AsmrTestSupport.section("1b) RJ/source_id、circleId、声优 id（v8）");
        AsmrTestSupport.check(work.hasSourceId(), "source_id 存在");
        AsmrTestSupport.check(work.sourceId().matches("(?:RJ|VJ|BJ)\\d{6,8}"),
                "sourceId 为 DLSITE 编号形态（实际 " + work.sourceId() + "）");
        AsmrTestSupport.check(!work.sourceType().isEmpty(), "source_type 存在");
        AsmrTestSupport.check(work.circleId() > 0, "circle_id > 0");
        AsmrTestSupport.check(!work.voiceActors().isEmpty(), "vas 带 id 列表非空");
        for (AsmrVa va : work.voiceActors()) {
            AsmrTestSupport.check(va.hasId(), "声优 id 非空（" + va.name() + "）");
            AsmrTestSupport.check(va.isValid(), "声优名非空");
        }
        AsmrTestSupport.info("id=" + work.id() + ", sourceId=" + work.sourceId()
                + ", sourceType=" + work.sourceType() + ", circleId=" + work.circleId()
                + ", vas=" + work.voiceActors());
        // v23：真实作品价格/年龄分级（记录并校验；缺失时解析会回退 -1 / ""）
        AsmrTestSupport.check(work.price() >= 0, "真实作品 price >= 0（实际 " + work.price() + "）");
        AsmrTestSupport.check(!work.ageCategory().isEmpty(),
                "真实作品 ageCategory 非空（实际 " + work.ageCategory() + "）");
        AsmrTestSupport.info("price=" + work.price() + ", ageCategory=" + work.ageCategory());
        // v26：真实作品时长（秒）
        AsmrTestSupport.check(work.duration() > 0, "真实作品 duration > 0（实际 " + work.duration() + " 秒）");
        AsmrTestSupport.info("duration=" + work.duration() + "s");
    }

    private static void probeDeleteReviewAuth(boolean systemProxy) {
        AsmrTestSupport.section("17) 取消收藏 DELETE /review?work_id=<id>（仅鉴权验证，不实际删除）");
        AsmrApi anonymous = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, null, systemProxy, TIMEOUT_MS);
        try {
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> anonymous.deleteReview(1683351), "匿名 deleteReview 抛 AsmrException");
            if (thrown instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(401, exception.statusCode(),
                        "匿名 DELETE /review?work_id=<id> 401（路由存在，需要登录）");
                AsmrTestSupport.checkContains(String.valueOf(exception.getMessage()), "需要登录",
                        "匿名 deleteReview 中文提示");
            }
        } finally {
            anonymous.close();
        }
        AsmrApi wrongToken = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, "invalid-token", systemProxy, TIMEOUT_MS);
        try {
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> wrongToken.deleteReview(1683351), "错误 token deleteReview 抛 AsmrException");
            if (thrown instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(401, exception.statusCode(), "错误 token deleteReview 401");
            }
        } finally {
            wrongToken.close();
        }
        AsmrTestSupport.info("未使用真实账号删除收藏数据（仅匿名/错误 token 401 验证）");
    }

    private static void probeRjAndBrowse(boolean systemProxy) {
        AsmrTestSupport.section("15) RJ 搜索 + 社团/声优浏览（v8）");
        AsmrApi api = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, null, systemProxy, TIMEOUT_MS);
        try {
            AsmrPage<AsmrWork> rj = api.search("RJ01683351", 1, 5);
            AsmrTestSupport.check(rj.totalCount() >= 1, "RJ01683351 搜索有结果（totalCount="
                    + rj.totalCount() + "）");
            AsmrTestSupport.check(!rj.items().isEmpty(), "RJ 搜索结果非空");
            AsmrTestSupport.info("RJ01683351 totalCount=" + rj.totalCount()
                    + ", ids=" + rj.items().stream().map(work -> String.valueOf(work.id())).toList());
            AsmrPage<AsmrWork> unpadded = api.search("RJ1683351", 1, 5);
            AsmrTestSupport.checkEquals(0L, unpadded.totalCount(),
                    "RJ 搜索需要 8 位补零（RJ1683351 无结果）");
            AsmrPage<AsmrWork> lower = api.search("rj01683351", 1, 5);
            AsmrTestSupport.check(lower.totalCount() >= 1, "小写 rj 也可命中");

            AsmrPage<AsmrWork> circle = api.circleWorks(1005704L, 1, 5);
            AsmrTestSupport.check(!circle.items().isEmpty(), "社团作品非空");
            AsmrTestSupport.checkEquals(175L, circle.totalCount(), "社团 1005704 totalCount=175");
            boolean allCircle = circle.items().stream().allMatch(work -> work.circleId() == 1005704L);
            AsmrTestSupport.check(allCircle, "社团作品每页 circle_id 一致（真过滤）");
            AsmrTestSupport.info("circleWorks(1005704) totalCount=" + circle.totalCount()
                    + ", 首页 ids=" + circle.items().stream().map(work -> String.valueOf(work.id())).toList());

            String vaId = "2072e5eb-e1e1-5fbc-8af5-d118ef8c1d20";
            AsmrPage<AsmrWork> va = api.vaWorks(vaId, 1, 5);
            AsmrTestSupport.check(!va.items().isEmpty(), "声优 UUID 作品非空");
            AsmrTestSupport.checkEquals(372L, va.totalCount(), "声优 UUID totalCount=372");
            boolean allVa = va.items().stream().allMatch(work -> work.voiceActors().stream()
                    .anyMatch(item -> vaId.equals(item.id())));
            AsmrTestSupport.check(allVa, "声优作品每页 vas 均含该 UUID（真过滤）");
            AsmrTestSupport.info("vaWorks(uuid) totalCount=" + va.totalCount());

            AsmrPage<AsmrWork> byName = api.vaWorks("雲八はち", 1, 5);
            AsmrTestSupport.check(!byName.items().isEmpty(), "声优名搜索非空");
            AsmrTestSupport.info("vaWorks(名字) totalCount=" + byName.totalCount()
                    + "（/search 模糊匹配，已注明）");
        } catch (IOException e) {
            AsmrTestSupport.fail("RJ 搜索 / 社团声优浏览失败", e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            api.close();
        }
    }

    private static void probeCreatePlaylistAuth(boolean systemProxy) {
        AsmrTestSupport.section("16) 创建歌单端点（仅鉴权验证，不创建真实数据）");
        AsmrApi anonymous = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, null, systemProxy, TIMEOUT_MS);
        try {
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> anonymous.createPlaylist("probe"), "匿名 createPlaylist 抛 AsmrException");
            if (thrown instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(401, exception.statusCode(), "匿名创建歌单 401（端点存在）");
                AsmrTestSupport.checkContains(String.valueOf(exception.getMessage()), "需要登录",
                        "匿名创建歌单中文提示");
            }
        } finally {
            anonymous.close();
        }
        AsmrApi wrongToken = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, "invalid-token", systemProxy, TIMEOUT_MS);
        try {
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> wrongToken.createPlaylist("probe"), "错误 token createPlaylist 抛 AsmrException");
            if (thrown instanceof AsmrException exception) {
                AsmrTestSupport.checkEquals(401, exception.statusCode(), "错误 token 创建歌单 401");
            }
        } finally {
            wrongToken.close();
        }
        AsmrTestSupport.info("端点依据：官方 Web JS bundle 为 POST /api/playlist/create-playlist，"
                + "body {name,privacy(0/1/2),locale,description,works}；匿名/错误 token 均 401，"
                + "未使用真实账号创建数据");
    }

    private static void checkWorkFields(AsmrWork work) {
        AsmrTestSupport.check(work.id() > 0, "作品 id > 0");
        AsmrTestSupport.check(!work.title().isEmpty(), "作品 title 非空");
        AsmrTestSupport.check(work.coverUrl().startsWith("https://"), "作品 coverUrl 为 https");
        AsmrTestSupport.check(work.thumbnailUrl().startsWith("https://"), "作品 thumbnailUrl 为 https");
        AsmrTestSupport.check(work.rateAverage() >= 0d, "作品 rateAverage >= 0");
        AsmrTestSupport.check(work.price() >= -1, "作品 price >= -1（缺失回退）");
        AsmrTestSupport.check(work.ageCategory() != null, "作品 ageCategory 非 null（缺失回退空串）");
        AsmrTestSupport.check(work.duration() >= -1, "作品 duration >= -1（缺失回退）");
    }

    private static String hostOf(String url) {
        try {
            String host = URI.create(url).getHost();
            return host == null ? "unknown" : host;
        } catch (RuntimeException e) {
            return "unknown";
        }
    }
}
