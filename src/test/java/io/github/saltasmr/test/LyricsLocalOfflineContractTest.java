package io.github.saltasmr.test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint;

import io.github.saltasmr.asmr.AsmrAudioFile;
import io.github.saltasmr.asmr.AsmrTextFile;
import io.github.saltasmr.asmr.AsmrWork;
import io.github.saltasmr.asmr.AsmrWorkDetail;
import io.github.saltasmr.lyrics.AsmrLyrics;
import io.github.saltasmr.plugin.AsmrLyricsExtension;

/**
 * v6 离线本地歌词离线契约测试。
 *
 * <p>覆盖：{@link AsmrLyrics#toLrc(String)} 转换向量、register / 覆盖 / 查询 / 注销 / clear、
 * 优先级“本地 &gt; 手动 &gt; 自动”、本地命中时 Provider 零调用、Provider 更换/卸载清空、并发安全。
 * 不访问网络。</p>
 */
public final class LyricsLocalOfflineContractTest {

    private static final long WORK = 9001L;
    private static final String AUTO_URL = "http://test/auto.vtt";
    private static final String MANUAL_URL = "http://test/manual.vtt";
    private static final String AUTO_VTT = "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nAUTO-A\n";
    private static final String MANUAL_VTT = "WEBVTT\n\n00:00:09.000 --> 00:00:10.000\nMANUAL-ZZ\n";
    private static final String AUTO_LRC = "[00:01.000]AUTO-A\n";
    private static final String MANUAL_LRC = "[00:09.000]MANUAL-ZZ\n";
    private static final String LOCAL_LRC = "[00:02.000]LOCAL-OFFLINE\n";

    public static void main(String[] args) throws Exception {
        AsmrLyricsExtension extension = new AsmrLyricsExtension();
        try {
            testToLrc();
            testRegistryBasics(extension);
            testKeyForms(extension);
            testPriority(extension);
            testLocalBeatsCachedAuto(extension);
            testLifecycle(extension);
            testConcurrentRegistry();
        } finally {
            AsmrLyrics.clearLocalLyrics();
            AsmrLyrics.clearAllManualSelections();
            AsmrLyrics.uninstall();
        }
        AsmrTestSupport.finish("LyricsLocalOfflineContractTest");
    }

    // ------------------------------------------------------------------
    // toLrc
    // ------------------------------------------------------------------

    private static void testToLrc() {
        AsmrTestSupport.section("toLrc 转换向量");
        String vtt = "\uFEFFWEBVTT\n\nNOTE 注释\n\n1\n00:00:06.106 --> 00:00:10.859\n第一行\n第二行\n\n"
                + "2\n00:01:04,5 --> 00:01:06,000 align:start\n<c.yellow>标签</c> &amp; 实体\n";
        String converted = AsmrLyrics.toLrc(vtt);
        AsmrTestSupport.checkEquals("[00:06.106]第一行 第二行\n[01:04.500]标签 & 实体\n", converted,
                "VTT：BOM/多行合并/标签剥离/实体/百分秒/cue 设置");
        AsmrTestSupport.checkEquals(AsmrLyrics.convertSubtitle("x.vtt", vtt), converted,
                "toLrc 与 convertSubtitle 复用同一转换逻辑");

        String lrc = "\uFEFF[ti:标题]\r\n[00:01.00]第一行\r\n[00:03.500]第二行\r\n";
        AsmrTestSupport.checkEquals("[ti:标题]\n[00:01.00]第一行\n[00:03.500]第二行\n",
                AsmrLyrics.toLrc(lrc), "LRC：BOM 去除、CRLF 归一化、元数据行保留");

        String srtLike = "1\n00:00:01,000 --> 00:00:02,000\n无头字幕\n";
        AsmrTestSupport.checkEquals("[00:01.000]无头字幕\n", AsmrLyrics.toLrc(srtLike),
                "无 WEBVTT 头的 VTT/SRT 也按 cue 转换");

        AsmrTestSupport.checkEquals(null, AsmrLyrics.toLrc("这是一份台本\n没有任何时间轴\n"),
                "纯台本返回 null");
        AsmrTestSupport.checkEquals(null, AsmrLyrics.toLrc("WEBVTT\n\nNOTE 只有注释\n"), "无 cue 返回 null");
        AsmrTestSupport.checkEquals(null, AsmrLyrics.toLrc(""), "空串返回 null");
        AsmrTestSupport.checkEquals(null, AsmrLyrics.toLrc("   \r\n "), "空白返回 null");
        AsmrTestSupport.checkEquals(null, AsmrLyrics.toLrc(null), "null 返回 null");
    }

    // ------------------------------------------------------------------
    // 注册表基础
    // ------------------------------------------------------------------

    private static void testRegistryBasics(AsmrLyricsExtension extension) {
        AsmrTestSupport.section("本地歌词注册 / 覆盖 / 注销 / clear");
        AsmrLyrics.clearLocalLyrics();
        AsmrLyrics.clearAllManualSelections();
        AsmrLyrics.install(provider());
        try {
            String idA = "saltasmr:asmr:9001:456:nonce-a";
            AsmrLyrics.registerLocalLyrics(idA, LOCAL_LRC);
            AsmrTestSupport.checkEquals(LOCAL_LRC, AsmrLyrics.localLyrics(idA), "注册后可查询");
            AsmrTestSupport.checkEquals(LOCAL_LRC, extension.onAfterLoadLyrics(item(idA, "aa.mp3")),
                    "扩展点优先返回本地歌词");

            AsmrLyrics.registerLocalLyrics(idA, AUTO_VTT);
            AsmrTestSupport.checkEquals("[00:01.000]AUTO-A\n", AsmrLyrics.localLyrics(idA),
                    "注册原始 VTT 自动经 toLrc 规范化");
            AsmrTestSupport.checkEquals("[00:01.000]AUTO-A\n",
                    extension.onAfterLoadLyrics(item(idA, "aa.mp3")), "扩展点返回规范化后的本地歌词");

            AsmrLyrics.registerLocalLyrics(idA, "[00:03.000]覆盖后\n");
            AsmrTestSupport.checkEquals("[00:03.000]覆盖后\n", AsmrLyrics.localLyrics(idA),
                    "重复注册覆盖旧歌词");

            String idB = "saltasmr:asmr:9001:456:nonce-b";
            AsmrTestSupport.checkEquals("[00:03.000]覆盖后\n", AsmrLyrics.localLyrics(idB),
                    "稳定前缀键：同一音频换 nonce 后仍命中");
            AsmrTestSupport.checkEquals("[00:03.000]覆盖后\n",
                    extension.onAfterLoadLyrics(item(idB, "aa.mp3")), "换 nonce 的媒体 id 命中本地歌词");

            AsmrLyrics.unregisterLocalLyrics(idA);
            AsmrTestSupport.checkEquals(null, AsmrLyrics.localLyrics(idA), "注销后查询为 null");
            AsmrTestSupport.checkEquals(null, AsmrLyrics.localLyrics(idB), "注销同时移除稳定前缀键");
            AsmrTestSupport.checkEquals(AUTO_LRC, extension.onAfterLoadLyrics(item(idA, "aa.mp3")),
                    "注销后回退自动匹配（网络）");

            AsmrLyrics.registerLocalLyrics(idA, LOCAL_LRC);
            AsmrLyrics.registerLocalLyrics(idB, "[00:04.000]另一个\n");
            AsmrLyrics.clearLocalLyrics();
            AsmrTestSupport.checkEquals(null, AsmrLyrics.localLyrics(idA), "clearLocalLyrics 清空 idA");
            AsmrTestSupport.checkEquals(null, AsmrLyrics.localLyrics(idB), "clearLocalLyrics 清空 idB");

            AsmrLyrics.registerLocalLyrics(idA, "只是一份没有时间轴的台本");
            AsmrTestSupport.checkEquals(null, AsmrLyrics.localLyrics(idA), "无法识别的文本不注册");
            AsmrLyrics.registerLocalLyrics(idA, LOCAL_LRC);
            AsmrLyrics.registerLocalLyrics(idA, "   ");
            AsmrTestSupport.checkEquals(LOCAL_LRC, AsmrLyrics.localLyrics(idA),
                    "空文本注册被忽略且不覆盖已有歌词");
            AsmrLyrics.registerLocalLyrics(null, LOCAL_LRC);
            AsmrLyrics.registerLocalLyrics("   ", LOCAL_LRC);
            AsmrTestSupport.checkEquals(null, AsmrLyrics.localLyrics(null), "null 媒体 id 查询返回 null");
            AsmrLyrics.unregisterLocalLyrics(null);
            AsmrLyrics.unregisterLocalLyrics("not-registered");
            AsmrTestSupport.check(true, "空/未注册参数注销不抛异常");
        } finally {
            AsmrLyrics.clearLocalLyrics();
        }
    }

    private static void testKeyForms(AsmrLyricsExtension extension) {
        AsmrTestSupport.section("本地 key 形态");
        AsmrLyrics.clearLocalLyrics();
        String localKey = "saltasmr:local:9001:456";
        AsmrLyrics.registerLocalLyrics(localKey, LOCAL_LRC);
        AsmrTestSupport.checkEquals(LOCAL_LRC, AsmrLyrics.localLyrics(localKey), "local 稳定 key 可查询");
        AsmrTestSupport.checkEquals(LOCAL_LRC,
                extension.onAfterLoadLyrics(item("saltasmr:local:9001:456:nonce", "aa.mp3")),
                "local key + nonce 的播放 id 命中本地歌词");
        AsmrLyrics.unregisterLocalLyrics(localKey);
        AsmrTestSupport.checkEquals(null,
                AsmrLyrics.localLyrics("saltasmr:local:9001:456:nonce"), "注销 local key 后不再命中");

        String customKey = "mytrack:fixture:1";
        AsmrLyrics.registerLocalLyrics(customKey, LOCAL_LRC);
        AsmrTestSupport.checkEquals(LOCAL_LRC, AsmrLyrics.localLyrics(customKey), "自定义 id 精确匹配");
        AsmrLyrics.unregisterLocalLyrics(customKey);
        AsmrTestSupport.checkEquals(null, AsmrLyrics.localLyrics(customKey), "自定义 id 注销");
        AsmrLyrics.clearLocalLyrics();
    }

    // ------------------------------------------------------------------
    // 优先级
    // ------------------------------------------------------------------

    private static void testPriority(AsmrLyricsExtension extension) {
        AsmrTestSupport.section("优先级：本地 > 手动 > 自动");
        AsmrLyrics.clearLocalLyrics();
        AsmrLyrics.clearAllManualSelections();
        FakeProvider provider = provider();
        AsmrLyrics.install(provider);
        try {
            String id = "saltasmr:asmr:9001:456:nonce-priority";
            provider.resetCounts();
            AsmrTestSupport.checkEquals(AUTO_LRC, extension.onAfterLoadLyrics(item(id, "aa.mp3")),
                    "无本地/手动时自动匹配");
            AsmrTestSupport.check(provider.detailCalls.get() >= 1 && provider.fetchCalls.get() >= 1,
                    "自动匹配访问了 Provider（对照基线）");

            AsmrLyrics.setManualSelection(WORK, "9001/456", "9001/t2");
            AsmrTestSupport.checkEquals(MANUAL_LRC, extension.onAfterLoadLyrics(item(id, "aa.mp3")),
                    "手动选择覆盖自动");

            AsmrLyrics.registerLocalLyrics(id, LOCAL_LRC);
            provider.resetCounts();
            AsmrTestSupport.checkEquals(LOCAL_LRC, extension.onAfterLoadLyrics(item(id, "aa.mp3")),
                    "本地歌词覆盖手动选择与自动匹配");
            AsmrTestSupport.checkEquals(0, provider.detailCalls.get(), "本地命中时 Provider.detail 零调用");
            AsmrTestSupport.checkEquals(0, provider.fetchCalls.get(), "本地命中时 Provider.fetchBytes 零调用");

            AsmrLyrics.unregisterLocalLyrics(id);
            AsmrTestSupport.checkEquals(MANUAL_LRC, extension.onAfterLoadLyrics(item(id, "aa.mp3")),
                    "注销本地后回落到手动选择");
            AsmrLyrics.clearManualSelection(WORK, "9001/456");
            AsmrTestSupport.checkEquals(AUTO_LRC, extension.onAfterLoadLyrics(item(id, "aa.mp3")),
                    "清除手动后回落到自动匹配");
        } finally {
            AsmrLyrics.uninstall();
            AsmrLyrics.clearLocalLyrics();
        }

        AsmrTestSupport.section("无 Provider 时本地歌词仍可用（离线）");
        AsmrLyrics.uninstall();
        String offlineId = "saltasmr:local:9001:456";
        AsmrLyrics.registerLocalLyrics(offlineId, LOCAL_LRC);
        AsmrTestSupport.checkEquals(LOCAL_LRC, extension.onAfterLoadLyrics(item(offlineId, "aa.mp3")),
                "Provider 未安装时扩展点仍返回本地歌词（零网络）");
        AsmrLyrics.unregisterLocalLyrics(offlineId);
        AsmrTestSupport.checkEquals(null, extension.onAfterLoadLyrics(item(offlineId, "aa.mp3")),
                "注销后无 Provider 时返回 null");
    }

    private static void testLocalBeatsCachedAuto(AsmrLyricsExtension extension) {
        AsmrTestSupport.section("本地歌词优先于已缓存的自动歌词");
        AsmrLyrics.clearLocalLyrics();
        AsmrLyrics.clearAllManualSelections();
        AsmrLyrics.install(provider());
        try {
            String id = "saltasmr:asmr:9001:456:nonce-cache";
            AsmrTestSupport.checkEquals(AUTO_LRC, extension.onAfterLoadLyrics(item(id, "aa.mp3")),
                    "先产生自动歌词缓存");
            AsmrLyrics.registerLocalLyrics(id, LOCAL_LRC);
            AsmrTestSupport.checkEquals(LOCAL_LRC, extension.onAfterLoadLyrics(item(id, "aa.mp3")),
                    "本地注册后即使自动结果已缓存也优先本地");
            AsmrLyrics.unregisterLocalLyrics(id);
            AsmrTestSupport.checkEquals(AUTO_LRC, extension.onAfterLoadLyrics(item(id, "aa.mp3")),
                    "注销本地后回到（缓存的）自动歌词");
        } finally {
            AsmrLyrics.uninstall();
            AsmrLyrics.clearLocalLyrics();
        }
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    private static void testLifecycle(AsmrLyricsExtension extension) {
        AsmrTestSupport.section("Provider 更换 / 卸载清空本地歌词");
        AsmrLyrics.clearLocalLyrics();
        AsmrLyrics.install(provider());
        String id = "saltasmr:asmr:9001:456:nonce-life";
        AsmrLyrics.registerLocalLyrics(id, LOCAL_LRC);
        AsmrTestSupport.checkEquals(LOCAL_LRC, AsmrLyrics.localLyrics(id), "注册成功");
        AsmrLyrics.install(provider()); // 不同实例 = 插件重启 / 换账号
        AsmrTestSupport.checkEquals(null, AsmrLyrics.localLyrics(id), "更换 Provider 清空本地歌词");
        AsmrTestSupport.checkEquals(AUTO_LRC, extension.onAfterLoadLyrics(item(id, "aa.mp3")),
                "更换 Provider 后回退自动匹配");

        AsmrLyrics.registerLocalLyrics(id, LOCAL_LRC);
        AsmrLyrics.uninstall();
        AsmrTestSupport.checkEquals(null, AsmrLyrics.localLyrics(id), "uninstall 清空本地歌词");
        AsmrTestSupport.checkEquals(null, extension.onAfterLoadLyrics(item(id, "aa.mp3")),
                "uninstall 后无 Provider 且无本地歌词返回 null");
    }

    // ------------------------------------------------------------------
    // 并发
    // ------------------------------------------------------------------

    private static void testConcurrentRegistry() throws InterruptedException {
        AsmrTestSupport.section("并发注册 / 注销 / 查询");
        AsmrLyrics.clearLocalLyrics();
        int threads = 8;
        int iterations = 100;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicInteger operations = new AtomicInteger();
        for (int i = 0; i < threads; i++) {
            final int index = i;
            pool.execute(() -> {
                try {
                    start.await();
                    String id = "saltasmr:local:9001:" + (index % 4);
                    for (int n = 0; n < iterations; n++) {
                        AsmrLyrics.registerLocalLyrics(id, LOCAL_LRC);
                        operations.incrementAndGet();
                        AsmrLyrics.localLyrics(id);
                        if (n % 5 == 0) {
                            AsmrLyrics.unregisterLocalLyrics(id);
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
        AsmrTestSupport.check(done.await(20, TimeUnit.SECONDS), "并发注册在 20 秒内完成");
        pool.shutdownNow();
        AsmrTestSupport.check(failure.get() == null, "并发注册无异常: " + failure.get());
        AsmrTestSupport.checkEquals(threads * iterations, operations.get(), "所有并发操作都执行");

        AsmrLyrics.registerLocalLyrics("saltasmr:local:9001:99", LOCAL_LRC);
        AsmrTestSupport.checkEquals(LOCAL_LRC, AsmrLyrics.localLyrics("saltasmr:local:9001:99"),
                "并发结束后最终注册生效");
        AsmrLyrics.clearLocalLyrics();
        AsmrTestSupport.checkEquals(null, AsmrLyrics.localLyrics("saltasmr:local:9001:99"),
                "clearLocalLyrics 在并发后仍清空");
    }

    // ------------------------------------------------------------------
    // fixtures
    // ------------------------------------------------------------------

    private static AsmrWorkDetail detail() {
        AsmrWork work = new AsmrWork(WORK, "离线歌词测试作品", "测试社团", List.of(), "", "",
                "", "", 0L, 0d, false, true, List.of());
        List<AsmrAudioFile> audio = new ArrayList<>();
        audio.add(new AsmrAudioFile(456L, WORK + "/456", "aa.mp3", "http://test/a", 1L, "d1"));
        List<AsmrTextFile> text = new ArrayList<>();
        text.add(new AsmrTextFile("9001/t1", "aa.vtt", AUTO_URL, 1L, "d1"));
        text.add(new AsmrTextFile("9001/t2", "zz.vtt", MANUAL_URL, 1L, "d2"));
        return new AsmrWorkDetail(work, audio, text);
    }

    private static FakeProvider provider() {
        Map<String, byte[]> texts = new ConcurrentHashMap<>();
        texts.put(AUTO_URL, AUTO_VTT.getBytes(StandardCharsets.UTF_8));
        texts.put(MANUAL_URL, MANUAL_VTT.getBytes(StandardCharsets.UTF_8));
        return new FakeProvider(detail(), texts);
    }

    private static PlaybackExtensionPoint.MediaItem item(String id, String title) {
        return new PlaybackExtensionPoint.MediaItem(title, "artist", "album", "albumArtist",
                "saltasmr://media/nonce", id, 0, "", 0, 0L, false, false);
    }

    private static final class FakeProvider implements AsmrLyrics.Provider {
        private final AsmrWorkDetail detail;
        private final Map<String, byte[]> texts;
        private final AtomicInteger detailCalls = new AtomicInteger();
        private final AtomicInteger fetchCalls = new AtomicInteger();

        private FakeProvider(AsmrWorkDetail detail, Map<String, byte[]> texts) {
            this.detail = detail;
            this.texts = texts;
        }

        private void resetCounts() {
            detailCalls.set(0);
            fetchCalls.set(0);
        }

        @Override
        public AsmrWorkDetail detail(long workId) throws IOException {
            detailCalls.incrementAndGet();
            if (detail != null && detail.work().id() == workId) {
                return detail;
            }
            return null;
        }

        @Override
        public byte[] fetchBytes(String url) throws IOException {
            fetchCalls.incrementAndGet();
            return texts.get(url);
        }
    }
}
