package io.github.saltasmr.test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint;

import io.github.saltasmr.asmr.AsmrAudioFile;
import io.github.saltasmr.asmr.AsmrPage;
import io.github.saltasmr.asmr.AsmrTextFile;
import io.github.saltasmr.asmr.AsmrWork;
import io.github.saltasmr.asmr.AsmrWorkDetail;
import io.github.saltasmr.lyrics.AsmrLyrics;
import io.github.saltasmr.plugin.AsmrLyricsExtension;
import io.github.saltasmr.plugin.AsmrService;

/**
 * v17 弱网可靠性：{@link AsmrService} 作品详情短期缓存离线契约测试。
 *
 * <p>覆盖：detail 成功后写入缓存、cachedDetail 零网络、TTL 过期、LRU 8 条淘汰、并发安全、
 * 播放路径预热、网络失败但缓存命中仍能出歌词、缓存与网络都失败时返回 null 不抛。不访问网络。</p>
 */
public final class DetailCacheContractTest {

    public static void main(String[] args) throws Exception {
        testDetailCacheBasics();
        testCacheDetailPreventsDowngrade();
        testExpiry();
        testLruEviction();
        testConcurrentAccess();
        testPlaybackPreheatsCache();
        testLyricsUsesCacheWhenNetworkFails();
        testLyricsReturnsNullWhenAllFails();
        AsmrTestSupport.finish("DetailCacheContractTest");
    }

    // ------------------------------------------------------------------
    // 基础：detail 成功入缓存 / cachedDetail 不触发网络
    // ------------------------------------------------------------------

    private static void testDetailCacheBasics() throws Exception {
        AsmrTestSupport.section("详情缓存基础");
        FakeApi api = new FakeApi();
        AsmrService service = new AsmrService(settings(), api, null);
        try {
            AsmrTestSupport.checkEquals(null, service.cachedDetail(101L), "首次 cachedDetail 未命中");
            AsmrTestSupport.checkEquals(0, api.detailCalls.get(), "cachedDetail 不触发网络");

            AsmrWorkDetail detail = service.detail(101L);
            AsmrTestSupport.check(detail != null, "detail 成功返回");
            AsmrTestSupport.checkEquals(1, api.detailCalls.get(), "detail 走了一次网络");
            AsmrWorkDetail cached = service.cachedDetail(101L);
            AsmrTestSupport.check(cached != null, "detail 成功后 cachedDetail 命中");
            AsmrTestSupport.checkEquals(101L, cached.work().id(), "缓存命中作品 ID 正确");
            AsmrTestSupport.checkEquals(1, api.detailCalls.get(), "缓存命中不触发网络");

            AsmrWorkDetail refreshed = service.detail(101L);
            AsmrTestSupport.check(refreshed != null, "显式 detail 仍可刷新（不改变对外行为）");
            AsmrTestSupport.checkEquals(2, api.detailCalls.get(), "显式 detail 仍走网络（用于刷新地址）");
            AsmrTestSupport.check(service.cachedDetail(101L) != null, "刷新后缓存仍可用");

            AsmrTestSupport.checkEquals(null, service.cachedDetail(0L), "非法 workId=0 返回 null");
            AsmrTestSupport.checkEquals(null, service.cachedDetail(-5L), "非法 workId=-5 返回 null");
            AsmrTestSupport.checkEquals(null, service.cachedDetail(999L), "未缓存作品返回 null");
        } finally {
            service.close();
        }
    }

    // ------------------------------------------------------------------
    // v19：cacheDetail 防降级（partial 单曲详情不能覆盖完整详情）
    // ------------------------------------------------------------------

    private static void testCacheDetailPreventsDowngrade() throws Exception {
        AsmrTestSupport.section("详情缓存防降级（partial 不覆盖完整）");
        AsmrService service = new AsmrService(settings(), new FakeApi(), null);
        try {
            AsmrWorkDetail full = multiAudioDetail(500L, 112);
            AsmrWorkDetail partial = multiAudioDetail(500L, 1);
            service.cacheDetail(full);
            AsmrTestSupport.checkEquals(112, service.cachedDetail(500L).audioFiles().size(),
                    "完整详情（112 音频）写入缓存");
            service.cacheDetail(partial);
            AsmrWorkDetail kept = service.cachedDetail(500L);
            AsmrTestSupport.checkEquals(112, kept.audioFiles().size(),
                    "v19 单曲 partial 详情不覆盖 112 音频的完整详情");
            AsmrTestSupport.checkEquals(112, kept.textFiles().size(),
                    "保留的完整详情 textFiles 也不被 partial 覆盖");

            AsmrWorkDetail partialOnly = multiAudioDetail(501L, 1);
            AsmrWorkDetail laterFull = multiAudioDetail(501L, 3);
            service.cacheDetail(partialOnly);
            service.cacheDetail(laterFull);
            AsmrTestSupport.checkEquals(3, service.cachedDetail(501L).audioFiles().size(),
                    "反向：incoming 音频更多时正常替换");

            // keep-larger 时刷新 TTL：TTL 120ms，先等 80ms 再写 partial，再等 80ms 仍应命中。
            setTtl(service, 120_000_000L);
            service.cacheDetail(full);
            Thread.sleep(80L);
            service.cacheDetail(partial);
            Thread.sleep(80L);
            AsmrWorkDetail refreshed = service.cachedDetail(500L);
            AsmrTestSupport.check(refreshed != null && refreshed.audioFiles().size() == 112,
                    "keep-larger 刷新 TTL（缓存不会因 partial 写入时间而提前过期）");

            service.cacheDetail(null);
            service.cacheDetail(new AsmrWorkDetail(null, null, null));
            AsmrTestSupport.check(service.cachedDetail(500L) != null,
                    "null / 缺作品 ID 的详情被忽略且不清空已有缓存");
        } finally {
            service.close();
        }
    }

    /** 构造指定音频数量的详情（用于 partial vs full）。 */
    private static AsmrWorkDetail multiAudioDetail(long workId, int audioCount) {
        AsmrWork work = new AsmrWork(workId, "多音轨作品", "测试社团", List.of(), "", "",
                "", "", 0L, 0d, false, true, List.of());
        List<AsmrAudioFile> audioFiles = new ArrayList<>();
        for (int i = 1; i <= audioCount; i++) {
            long fileId = workId * 1000 + i;
            audioFiles.add(new AsmrAudioFile(fileId, workId + "/" + fileId,
                    "Track" + i + ".wav", "https://api.asmr.one/api/media/stream/" + workId + "/" + fileId,
                    1L, "d"));
        }
        List<AsmrTextFile> textFiles = new ArrayList<>();
        for (int i = 1; i <= audioCount; i++) {
            long fileId = workId * 1000 + i;
            textFiles.add(new AsmrTextFile(workId + "/" + (fileId + 500),
                    "Track" + i + ".wav.vtt",
                    "https://api.asmr.one/api/media/stream/" + workId + "/" + (fileId + 500),
                    1L, "d"));
        }
        return new AsmrWorkDetail(work, audioFiles, textFiles);
    }

    // ------------------------------------------------------------------
    // 过期 / LRU
    // ------------------------------------------------------------------

    private static void testExpiry() throws Exception {
        AsmrTestSupport.section("详情缓存过期");
        FakeApi api = new FakeApi();
        AsmrService service = new AsmrService(settings(), api, null);
        try {
            setTtl(service, 60_000_000L); // 60ms
            service.detail(201L);
            AsmrTestSupport.check(service.cachedDetail(201L) != null, "TTL 内命中");
            Thread.sleep(120L);
            AsmrTestSupport.checkEquals(null, service.cachedDetail(201L), "TTL 过期后未命中");
            AsmrTestSupport.checkEquals(1, api.detailCalls.get(), "过期读取不触发网络");

            AsmrWorkDetail fresh = service.detail(201L);
            AsmrTestSupport.check(fresh != null, "过期后重新 detail 成功");
            AsmrTestSupport.checkEquals(2, api.detailCalls.get(), "重新 detail 走网络");
            AsmrTestSupport.check(service.cachedDetail(201L) != null, "重新 detail 后再次缓存");
        } finally {
            service.close();
        }
    }

    private static void testLruEviction() throws Exception {
        AsmrTestSupport.section("详情缓存 LRU 淘汰");
        FakeApi api = new FakeApi();
        AsmrService service = new AsmrService(settings(), api, null);
        try {
            for (long workId = 1; workId <= 9; workId++) {
                service.detail(workId);
            }
            AsmrTestSupport.checkEquals(9, api.detailCalls.get(), "9 个作品各拉取一次");
            AsmrTestSupport.checkEquals(null, service.cachedDetail(1L),
                    "超过 8 条后最早条目被 LRU 淘汰");
            boolean middleAlive = true;
            for (long workId = 2; workId <= 9; workId++) {
                if (service.cachedDetail(workId) == null) {
                    middleAlive = false;
                    break;
                }
            }
            AsmrTestSupport.check(middleAlive, "最近 8 条仍在缓存中");
            AsmrTestSupport.checkEquals(9, api.detailCalls.get(), "LRU 读取不触发网络");
        } finally {
            service.close();
        }
    }

    // ------------------------------------------------------------------
    // 并发
    // ------------------------------------------------------------------

    private static void testConcurrentAccess() throws InterruptedException {
        AsmrTestSupport.section("详情缓存并发安全");
        FakeApi api = new FakeApi();
        AsmrService service = new AsmrService(settings(), api, null);
        int threads = 8;
        int iterations = 30;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicInteger ok = new AtomicInteger();
        try {
            for (int i = 0; i < threads; i++) {
                pool.execute(() -> {
                    try {
                        start.await();
                        for (int n = 0; n < iterations; n++) {
                            long workId = 300L + (n % 6);
                            AsmrWorkDetail detail = service.detail(workId);
                            if (detail == null) {
                                throw new AssertionError("detail returned null");
                            }
                            service.cacheDetail(detail);
                            if (service.cachedDetail(workId) != null) {
                                ok.incrementAndGet();
                            }
                        }
                    } catch (Throwable thrown) {
                        failure.compareAndSet(null, thrown);
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            AsmrTestSupport.check(done.await(20, TimeUnit.SECONDS), "并发 detail 在 20 秒内完成");
        } finally {
            pool.shutdownNow();
            service.close();
        }
        AsmrTestSupport.check(failure.get() == null, "并发 detail/cachedDetail 无异常: " + failure.get());
        AsmrTestSupport.checkEquals(threads * iterations, ok.get(), "并发缓存命中计数正确");
        AsmrTestSupport.check(api.detailCalls.get() >= threads * iterations, "并发 detail 均完成网络调用");
    }

    // ------------------------------------------------------------------
    // 播放路径预热
    // ------------------------------------------------------------------

    private static void testPlaybackPreheatsCache() {
        AsmrTestSupport.section("播放路径预热详情缓存");
        FakeApi api = new FakeApi();
        AsmrService service = new AsmrService(settings(), api, null);
        try {
            AsmrWorkDetail detail = api.fixtureDetail(401L);
            AsmrTestSupport.checkEquals(null, service.cachedDetail(401L), "预热前缓存未命中");
            // 没有播放端口，playWork 会在提交阶段失败；但详情应在失败前写入缓存。
            AsmrTestSupport.checkThrows(IOException.class,
                    () -> service.playWork(detail, 0), "无宿主播放端口时 playWork 抛 IOException");
            AsmrTestSupport.check(service.cachedDetail(401L) != null,
                    "playWork 已把拿到的 detail 写入缓存（歌词回调可复用）");
            AsmrTestSupport.checkEquals(0, api.detailCalls.get(), "播放预热没有额外 detail 网络请求");
        } finally {
            service.close();
        }
    }

    // ------------------------------------------------------------------
    // 歌词 + 弱网
    // ------------------------------------------------------------------

    private static void testLyricsUsesCacheWhenNetworkFails() throws Exception {
        AsmrTestSupport.section("网络失败但详情缓存命中 → 歌词仍可用");
        FakeApi api = new FakeApi();
        AsmrService service = new AsmrService(settings(), api, null);
        AsmrLyricsExtension extension = new AsmrLyricsExtension();
        try {
            long workId = 1688885L;
            AsmrWorkDetail detail = service.detail(workId);
            AsmrTestSupport.checkEquals(1, api.detailCalls.get(), "首次 detail 建立缓存");
            AsmrLyrics.install(provider(service));
            api.failDetail = true;
            api.failFetch = false;

            String lrc = extension.onAfterLoadLyrics(item(workId, detail.audioFiles().get(0).id()));
            AsmrTestSupport.check(lrc != null && !lrc.isBlank(), "网络失败时仍从详情缓存产出歌词");
            AsmrTestSupport.checkContains(lrc, "AUTO-A", "歌词内容来自缓存详情匹配到的字幕");
            AsmrTestSupport.checkEquals(1, api.detailCalls.get(),
                    "歌词链路命中缓存，没有再发起 detail 网络请求");
            AsmrTestSupport.checkEquals(1, api.fetchCalls.get(), "字幕只下载一次");
        } finally {
            AsmrLyrics.uninstall();
            service.close();
        }
    }

    private static void testLyricsReturnsNullWhenAllFails() throws Exception {
        AsmrTestSupport.section("网络失败且缓存未命中 → 返回 null 不抛");
        FakeApi api = new FakeApi();
        api.failDetail = true;
        AsmrService service = new AsmrService(settings(), api, null);
        AsmrLyricsExtension extension = new AsmrLyricsExtension();
        try {
            AsmrLyrics.install(provider(service));
            String lrc = extension.onAfterLoadLyrics(item(1688885L, 101L));
            AsmrTestSupport.checkEquals(null, lrc, "无缓存且网络失败时返回 null");
            AsmrTestSupport.checkEquals(1, api.detailCalls.get(), "歌词链路尝试过一次 detail");
            AsmrTestSupport.checkEquals(0, api.fetchCalls.get(), "detail 失败后不再下载字幕");

            api.failDetail = false;
            api.failFetch = true;
            AsmrWorkDetail detail = service.detail(1688885L);
            AsmrTestSupport.check(detail != null, "恢复网络后 detail 成功");
            String lrc2 = extension.onAfterLoadLyrics(item(1688885L, detail.audioFiles().get(0).id()));
            AsmrTestSupport.checkEquals(null, lrc2, "字幕下载失败时返回 null 不抛");
        } finally {
            AsmrLyrics.uninstall();
            service.close();
        }
    }

    // ------------------------------------------------------------------
    // fixtures
    // ------------------------------------------------------------------

    private static AsmrLyrics.Provider provider(AsmrService service) {
        return new AsmrLyrics.Provider() {
            @Override
            public AsmrWorkDetail detail(long workId) throws IOException {
                AsmrWorkDetail cached = service.cachedDetail(workId);
                if (cached != null) {
                    return cached;
                }
                return service.detail(workId);
            }

            @Override
            public byte[] fetchBytes(String url) throws IOException {
                return service.fetchBytes(url);
            }
        };
    }

    private static PlaybackExtensionPoint.MediaItem item(long workId, long fileId) {
        String id = "saltasmr:asmr:" + workId + ":" + fileId + ":test";
        return new PlaybackExtensionPoint.MediaItem("Track01.wav", "artist", "album", "albumArtist",
                "saltasmr://media/test", id, 0, "", 0, 0L, false, false);
    }

    private static AsmrService.Settings settings() {
        return new FakeSettings();
    }

    private static void setTtl(AsmrService service, long nanos) throws Exception {
        Field field = AsmrService.class.getDeclaredField("detailCacheTtlNanos");
        field.setAccessible(true);
        field.setLong(service, nanos);
    }

    /** 极简配置。 */
    private static final class FakeSettings implements AsmrService.Settings {
        @Override
        public String accessToken() {
            return null;
        }

        @Override
        public boolean systemProxy() {
            return false;
        }

        @Override
        public int pageSize() {
            return 24;
        }

        @Override
        public String defaultOrder() {
            return "create_date";
        }
    }

    /** 假网络后端：detail/fetchBytes 可注入失败，统计调用次数。 */
    private static final class FakeApi implements AsmrService.Api {
        private final AtomicInteger detailCalls = new AtomicInteger();
        private final AtomicInteger fetchCalls = new AtomicInteger();
        private volatile boolean failDetail;
        private volatile boolean failFetch;

        @Override
        public AsmrPage<AsmrWork> works(int page, int pageSize, String order, String sort) {
            return new AsmrPage<>(List.of(), page, pageSize, 0);
        }

        @Override
        public AsmrPage<AsmrWork> search(String keyword, int page, int pageSize) {
            return new AsmrPage<>(List.of(), page, pageSize, 0);
        }

        @Override
        public AsmrPage<AsmrWork> popular(int page, int pageSize) {
            return new AsmrPage<>(List.of(), page, pageSize, 0);
        }

        @Override
        public AsmrWorkDetail detail(long workId) throws IOException {
            detailCalls.incrementAndGet();
            if (failDetail) {
                throw new IOException("fixture: Remote host terminated the handshake");
            }
            return fixtureDetail(workId);
        }

        private AsmrWorkDetail fixtureDetail(long workId) {
            AsmrWork work = new AsmrWork(workId, "弱网测试作品", "测试社团", List.of(), "", "",
                    "", "", 0L, 0d, false, true, List.of());
            long fileId = workId * 10 + 1;
            AsmrAudioFile audio = new AsmrAudioFile(fileId, workId + "/" + fileId,
                    "Track01.wav", "https://api.asmr.one/api/media/stream/" + workId + "/" + fileId,
                    1L, "d1");
            AsmrTextFile text = new AsmrTextFile(workId + "/" + (fileId + 1),
                    "Track01.wav.vtt", "https://api.asmr.one/api/media/stream/" + workId + "/" + (fileId + 1),
                    1L, "d1");
            List<AsmrAudioFile> audioFiles = new ArrayList<>();
            audioFiles.add(audio);
            List<AsmrTextFile> textFiles = new ArrayList<>();
            textFiles.add(text);
            return new AsmrWorkDetail(work, audioFiles, textFiles);
        }

        @Override
        public byte[] fetchBytes(String url) throws IOException {
            fetchCalls.incrementAndGet();
            if (failFetch) {
                throw new IOException("fixture: fetch failed");
            }
            return ("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nAUTO-A\n")
                    .getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public void setToken(String token) {
            // 测试不需要 token。
        }

        @Override
        public void close() {
            // 无资源。
        }
    }
}
