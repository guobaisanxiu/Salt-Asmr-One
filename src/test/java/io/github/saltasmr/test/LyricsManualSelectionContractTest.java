package io.github.saltasmr.test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * 手动选择字幕 API 离线契约测试（v3）。
 *
 * <p>覆盖：自动匹配 helper（{@link AsmrLyrics#matchSubtitle}、{@link AsmrLyrics#subtitleCandidates}）、
 * 手动选择优先级（跨目录覆盖自动）、clear 恢复自动、过期选择回退、手动下载失败返回 null、
 * Provider 更换清空选择、并发/重复 set。不访问网络。</p>
 */
public final class LyricsManualSelectionContractTest {

    private static final long WORK = 9001L;
    private static final String T1_URL = "http://test/t1.vtt";
    private static final String T2_URL = "http://test/t2.vtt";
    private static final String T3_URL = "http://test/t3.vtt";
    private static final String T4_URL = "http://test/t4.vtt";

    private static final String T1_VTT = "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nAUTO-A\n";
    private static final String T2_VTT = "WEBVTT\n\n00:00:09.000 --> 00:00:10.000\nMANUAL-ZZ\n";
    private static final String T3_VTT = "WEBVTT\n\n00:00:02.000 --> 00:00:03.000\nAUTO-B\n";
    private static final String T4_VTT = "WEBVTT\n\n00:00:03.000 --> 00:00:04.000\nAUTO-C\n";

    private static final String AUTO_A = "[00:01.000]AUTO-A\n";
    private static final String MANUAL_ZZ = "[00:09.000]MANUAL-ZZ\n";
    private static final String AUTO_B = "[00:02.000]AUTO-B\n";
    private static final String AUTO_C = "[00:03.000]AUTO-C\n";

    public static void main(String[] args) throws Exception {
        AsmrWorkDetail detail = mainDetail();
        AsmrLyricsExtension extension = new AsmrLyricsExtension();
        FakeProvider provider = mainProvider(detail);
        AsmrLyrics.clearAllManualSelections();

        try {
            testAutoHelper(detail);
            testCandidatesList(detail);
            AsmrLyrics.install(provider);
            testExtensionAuto(extension, provider);
            testManualOverrideAcrossFolder(extension, provider);
            testSetByIdForms(extension);
            testClearRestoresAuto(extension, provider);
            testStaleSelectionFallsBack(extension, provider);
            testProviderSwitchClears(extension, provider, detail);
            testManualFailureReturnsNull(extension);
            testConcurrentSet();
        } finally {
            AsmrLyrics.uninstall();
        }
        AsmrTestSupport.finish("LyricsManualSelectionContractTest");
    }

    // ------------------------------------------------------------------
    // 自动匹配 helper
    // ------------------------------------------------------------------

    private static void testAutoHelper(AsmrWorkDetail detail) {
        AsmrTestSupport.section("自动匹配 helper");
        AsmrTextFile a = AsmrLyrics.matchSubtitle(detail, "aa.mp3");
        AsmrTestSupport.check(a != null && "9001/t1".equals(a.hash()), "同目录 aa.vtt 命中");
        AsmrTextFile b = AsmrLyrics.matchSubtitle(detail, "bb.mp3");
        AsmrTestSupport.check(b != null && "9001/t3".equals(b.hash()), "同目录 aa.mp3.vtt 命名命中");
        AsmrTextFile c = AsmrLyrics.matchSubtitle(detail, "cc.mp3");
        AsmrTestSupport.check(c != null && "9001/t4".equals(c.hash()), "另一目录音频命中自己目录字幕");
        AsmrTestSupport.checkEquals(null, AsmrLyrics.matchSubtitle(detail, "not-exist.mp3"),
                "不存在的音频返回 null");
        AsmrTestSupport.checkEquals(null, AsmrLyrics.matchSubtitle(detail, null), "null 标题返回 null");
        AsmrTestSupport.checkEquals(null, AsmrLyrics.matchSubtitle(null, "aa.mp3"), "null 详情返回 null");

        AsmrWorkDetail crossOnly = detail(9002L,
                List.of(new AsmrAudioFile(1L, "9002/1", "x.mp3", "http://test/x", 1L, "d1")),
                List.of(new AsmrTextFile("9002/t1", "x.vtt", T1_URL, 1L, "d2")));
        AsmrTextFile crossFallback = AsmrLyrics.matchSubtitle(crossOnly, "x.mp3");
        AsmrTestSupport.check(crossFallback != null && "9002/t1".equals(crossFallback.hash()),
                "v19 跨目录同名回退：其它目录同基名字幕可命中");

        AsmrWorkDetail differentBase = detail(9002L,
                List.of(new AsmrAudioFile(1L, "9002/1", "y.mp3", "http://test/y", 1L, "d1")),
                List.of(new AsmrTextFile("9002/t2", "zzz.vtt", T1_URL, 1L, "d2")));
        AsmrTestSupport.checkEquals(null, AsmrLyrics.matchSubtitle(differentBase, "y.mp3"),
                "跨目录回退不误配不同基名");

        AsmrWorkDetail scriptsOnly = detail(9003L,
                List.of(new AsmrAudioFile(1L, "9003/1", "s.wav", "http://test/s", 1L, "d")),
                List.of(new AsmrTextFile("9003/t1", "s.wav.txt", T1_URL, 1L, "d")));
        AsmrTestSupport.checkEquals(null, AsmrLyrics.matchSubtitle(scriptsOnly, "s.wav"),
                ".txt 台本不会被自动匹配");

        AsmrWorkDetail legacy = detail(9004L,
                List.of(new AsmrAudioFile(1L, "9004/1", "l.mp3", "http://test/l", 1L)),
                List.of(new AsmrTextFile("9004/t1", "l.mp3.vtt", T1_URL, 1L)));
        AsmrTestSupport.checkEquals("9004/t1",
                asHash(AsmrLyrics.matchSubtitle(legacy, "l.mp3")),
                "目录信息缺失时保留全局唯一匹配（既有行为不变）");
    }

    private static void testCandidatesList(AsmrWorkDetail detail) {
        AsmrTestSupport.section("字幕候选列表");
        List<AsmrTextFile> candidates = AsmrLyrics.subtitleCandidates(detail);
        AsmrTestSupport.checkEquals(4, candidates.size(), "只包含 .vtt/.lrc（排除 .txt）");
        AsmrTestSupport.checkEquals(List.of("9001/t1", "9001/t2", "9001/t3", "9001/t4"),
                candidates.stream().map(AsmrTextFile::hash).toList(), "保持服务端顺序");
        AsmrTestSupport.checkEquals("d1", candidates.get(0).folder(), "保留 folder 目录信息");
        AsmrTestSupport.checkEquals("d2", candidates.get(1).folder(), "跨目录候选也包含 folder");
        AsmrTestSupport.checkEquals(0, AsmrLyrics.subtitleCandidates(null).size(), "null 详情返回空列表");
        AsmrTestSupport.checkEquals(0, AsmrLyrics.subtitleCandidates(detail(9005L,
                List.of(), List.of())).size(), "无文本文件返回空列表");
        boolean immutable;
        try {
            candidates.add(null);
            immutable = false;
        } catch (UnsupportedOperationException expected) {
            immutable = true;
        }
        AsmrTestSupport.check(immutable, "返回不可变列表");
    }

    // ------------------------------------------------------------------
    // 扩展点：自动 / 手动优先级
    // ------------------------------------------------------------------

    private static void testExtensionAuto(AsmrLyricsExtension extension, FakeProvider provider) {
        AsmrTestSupport.section("无手动选择时行为不变");
        provider.resetCounts();
        String lrc = extension.onAfterLoadLyrics(item("saltasmr:asmr:9001:456:nonce", "aa.mp3"));
        AsmrTestSupport.checkEquals(AUTO_A, lrc, "默认返回自动匹配字幕");
        AsmrTestSupport.checkEquals(1, provider.fetchCalls.get(), "首次下载一次字幕");
        extension.onAfterLoadLyrics(item("saltasmr:asmr:9001:456:nonce", "aa.mp3"));
        AsmrTestSupport.checkEquals(1, provider.fetchCalls.get(), "自动匹配结果走 LRC 缓存");
        AsmrTestSupport.checkEquals(null, AsmrLyrics.manualSelection(WORK, "9001/456"),
                "初始没有手动选择");
    }

    private static void testManualOverrideAcrossFolder(AsmrLyricsExtension extension, FakeProvider provider) {
        AsmrTestSupport.section("手动选择覆盖自动（跨目录）");
        AsmrLyrics.setManualSelection(WORK, "9001/456", "9001/t2");
        AsmrTestSupport.checkEquals("9001/t2", AsmrLyrics.manualSelection(WORK, "9001/456"),
                "manualSelection 可查询已选字幕");
        provider.resetCounts();
        String lrc = extension.onAfterLoadLyrics(item("saltasmr:asmr:9001:456:nonce", "aa.mp3"));
        AsmrTestSupport.checkEquals(MANUAL_ZZ, lrc, "手动字幕（d2 目录）覆盖自动字幕（d1 目录）");
        AsmrTestSupport.checkEquals(1, provider.fetchCalls.get(), "手动字幕下载一次");
        extension.onAfterLoadLyrics(item("saltasmr:asmr:9001:456:nonce", "aa.mp3"));
        AsmrTestSupport.checkEquals(1, provider.fetchCalls.get(), "手动字幕结果走 LRC 缓存");

        AsmrLyrics.setManualSelection(WORK, "9001/456", "9001/t2");
        AsmrTestSupport.checkEquals(MANUAL_ZZ,
                extension.onAfterLoadLyrics(item("saltasmr:asmr:9001:456:nonce", "aa.mp3")),
                "重复 set 同一字幕幂等");

        AsmrTestSupport.checkEquals(AUTO_B,
                extension.onAfterLoadLyrics(item("saltasmr:asmr:9001:457:nonce", "bb.mp3")),
                "其他音频不受该选择影响（bb 自动匹配正常）");

        // 清理本段以 hash 形态写入的选择，避免影响后续使用其它 key 形态的用例。
        AsmrLyrics.clearManualSelection(WORK, "9001/456");
    }

    private static void testSetByIdForms(AsmrLyricsExtension extension) {
        AsmrTestSupport.section("音频键多种形态");
        AsmrLyrics.setManualSelection(WORK, "asmr:" + WORK + ":456", "9001/t4");
        AsmrTestSupport.checkEquals("9001/t4", AsmrLyrics.manualSelection(WORK, "asmr:" + WORK + ":456"),
                "AsmrAudioFile.key 形态可设置/查询");
        AsmrTestSupport.checkEquals(AUTO_C,
                extension.onAfterLoadLyrics(item("saltasmr:asmr:9001:456:nonce", "aa.mp3")),
                "以 key 设置的选择在播放时命中（同目录/跨目录均可）");

        AsmrLyrics.setManualSelection(WORK, "saltasmr:asmr:9001:456:nonce", "9001/t2");
        AsmrTestSupport.checkEquals("9001/t2",
                AsmrLyrics.manualSelection(WORK, "saltasmr:asmr:9001:456:nonce"),
                "媒体项 id 形态可设置/查询");
        AsmrTestSupport.checkEquals(MANUAL_ZZ,
                extension.onAfterLoadLyrics(item("saltasmr:asmr:9001:456:nonce", "aa.mp3")),
                "以媒体项 id 设置的选择在播放时命中");
        AsmrTestSupport.checkEquals(null, AsmrLyrics.manualSelection(WORK, "not-a-key"),
                "无效音频键查询返回 null");

        AsmrLyrics.setManualSelection(0, "1/1", "9001/t2");
        AsmrLyrics.setManualSelection(WORK, "  ", "9001/t2");
        AsmrLyrics.setManualSelection(WORK, "9001/456", "  ");
        AsmrTestSupport.checkEquals("9001/t2",
                AsmrLyrics.manualSelection(WORK, "saltasmr:asmr:9001:456:nonce"),
                "非法参数不改变已有选择（当前为 media-id 形态设置）");
    }

    private static void testClearRestoresAuto(AsmrLyricsExtension extension, FakeProvider provider) {
        AsmrTestSupport.section("clear 恢复自动匹配");
        // 当前 media-id 形态设置的是 9001/t2；用同一形态清除。
        AsmrLyrics.clearManualSelection(WORK, "saltasmr:asmr:9001:456:nonce");
        AsmrTestSupport.checkEquals(null, AsmrLyrics.manualSelection(WORK, "saltasmr:asmr:9001:456:nonce"),
                "clear 后查询为 null");
        provider.resetCounts();
        String lrc = extension.onAfterLoadLyrics(item("saltasmr:asmr:9001:456:nonce", "aa.mp3"));
        AsmrTestSupport.checkEquals(AUTO_A, lrc, "clear 后恢复自动匹配字幕");
        AsmrTestSupport.checkEquals(1, provider.fetchCalls.get(), "clear 会使该作品 LRC 缓存失效并重新下载");

        AsmrLyrics.clearManualSelection(WORK, "9001/457");
        AsmrLyrics.clearManualSelection(WORK, "asmr:" + WORK + ":456");
        AsmrTestSupport.check(AsmrLyrics.manualSelection(WORK, "9001/456") == null, "重复 clear 安全");
    }

    private static void testStaleSelectionFallsBack(AsmrLyricsExtension extension, FakeProvider provider) {
        AsmrTestSupport.section("过期手动选择回退自动");
        AsmrLyrics.setManualSelection(WORK, "9001/456", "9001/does-not-exist");
        provider.resetCounts();
        String lrc = extension.onAfterLoadLyrics(item("saltasmr:asmr:9001:456:nonce", "aa.mp3"));
        AsmrTestSupport.checkEquals(AUTO_A, lrc, "字幕 hash 已不存在时回退自动匹配");
        AsmrTestSupport.checkEquals(null, AsmrLyrics.manualSelection(WORK, "9001/456"),
                "过期选择被自动清除");
    }

    private static void testProviderSwitchClears(AsmrLyricsExtension extension, FakeProvider provider,
                                                 AsmrWorkDetail detail) {
        AsmrTestSupport.section("Provider 更换清空手动选择");
        AsmrLyrics.setManualSelection(WORK, "9001/456", "9001/t2");
        AsmrLyrics.install(new FakeProvider(detail, texts())); // 不同实例 = 插件重启/换账号
        AsmrTestSupport.checkEquals(null, AsmrLyrics.manualSelection(WORK, "9001/456"),
                "更换 Provider 后手动选择被清空");
        AsmrTestSupport.checkEquals(AUTO_A,
                extension.onAfterLoadLyrics(item("saltasmr:asmr:9001:456:nonce", "aa.mp3")),
                "更换 Provider 后回到自动匹配");
        // 恢复主 Provider 供后续用例使用。
        AsmrLyrics.install(provider);
    }

    private static void testManualFailureReturnsNull(AsmrLyricsExtension extension) {
        AsmrTestSupport.section("手动字幕不可用时返回 null（不偷偷回退）");
        long work = 9101L;
        String autoUrl = "http://test/x-auto.vtt";
        String brokenUrl = "http://test/broken.vtt";
        AsmrWorkDetail detail = detail(work,
                List.of(new AsmrAudioFile(1L, work + "/1", "x.mp3", "http://test/x", 1L, "d1")),
                List.of(new AsmrTextFile(work + "/auto", "x.vtt", autoUrl, 1L, "d1"),
                        new AsmrTextFile(work + "/broken", "other.vtt", brokenUrl, 1L, "d2")));
        Map<String, byte[]> texts = new ConcurrentHashMap<>();
        texts.put(autoUrl, vtt("AUTO-X").getBytes(StandardCharsets.UTF_8));
        FakeProvider provider = new FakeProvider(detail, texts);
        provider.failUrls.add(brokenUrl);
        AsmrLyrics.install(provider);
        try {
            AsmrTestSupport.checkEquals("[00:04.000]AUTO-X\n",
                    extension.onAfterLoadLyrics(item("saltasmr:asmr:" + work + ":1:nonce", "x.mp3")),
                    "无手动选择时自动字幕正常");
            AsmrLyrics.setManualSelection(work, work + "/1", work + "/broken");
            AsmrTestSupport.checkEquals(null,
                    extension.onAfterLoadLyrics(item("saltasmr:asmr:" + work + ":1:nonce", "x.mp3")),
                    "手动字幕下载失败时返回 null（不退回自动）");
            AsmrLyrics.clearManualSelection(work, work + "/1");
            AsmrTestSupport.checkEquals("[00:04.000]AUTO-X\n",
                    extension.onAfterLoadLyrics(item("saltasmr:asmr:" + work + ":1:nonce", "x.mp3")),
                    "clear 后恢复自动字幕");
        } finally {
            AsmrLyrics.clearAllManualSelections();
        }
    }

    // ------------------------------------------------------------------
    // 并发
    // ------------------------------------------------------------------

    private static void testConcurrentSet() throws InterruptedException {
        AsmrTestSupport.section("并发 / 重复 set");
        AsmrLyrics.clearAllManualSelections();
        int threads = 8;
        int iterations = 100;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicInteger sets = new AtomicInteger();
        for (int i = 0; i < threads; i++) {
            final int index = i;
            pool.execute(() -> {
                try {
                    start.await();
                    for (int n = 0; n < iterations; n++) {
                        String hash = (index + n) % 2 == 0 ? "9001/t1" : "9001/t2";
                        AsmrLyrics.setManualSelection(WORK, "9001/456", hash);
                        sets.incrementAndGet();
                        if (n % 7 == 0) {
                            AsmrLyrics.manualSelection(WORK, "9001/456");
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
        AsmrTestSupport.check(done.await(20, TimeUnit.SECONDS), "并发 set 在 20 秒内完成");
        pool.shutdownNow();
        AsmrTestSupport.check(failure.get() == null, "并发 set 无异常: " + failure.get());
        AsmrTestSupport.checkEquals(threads * iterations, sets.get(), "所有并发 set 都执行");

        AsmrLyrics.setManualSelection(WORK, "9001/456", "9001/t2");
        AsmrTestSupport.checkEquals("9001/t2", AsmrLyrics.manualSelection(WORK, "9001/456"),
                "并发结束后最后一次 set 生效");
        AsmrLyrics.clearAllManualSelections();
        AsmrTestSupport.checkEquals(null, AsmrLyrics.manualSelection(WORK, "9001/456"),
                "clearAllManualSelections 生效");
    }

    // ------------------------------------------------------------------
    // fixtures
    // ------------------------------------------------------------------

    private static AsmrWorkDetail mainDetail() {
        return detail(WORK,
                List.of(
                        new AsmrAudioFile(456L, WORK + "/456", "aa.mp3", "http://test/a", 1L, "d1"),
                        new AsmrAudioFile(457L, WORK + "/457", "bb.mp3", "http://test/b", 1L, "d1"),
                        new AsmrAudioFile(458L, WORK + "/458", "cc.mp3", "http://test/c", 1L, "d2")),
                List.of(
                        new AsmrTextFile("9001/t1", "aa.vtt", T1_URL, 1L, "d1"),
                        new AsmrTextFile("9001/t2", "zz.vtt", T2_URL, 1L, "d2"),
                        new AsmrTextFile("9001/t3", "bb.mp3.vtt", T3_URL, 1L, "d1"),
                        new AsmrTextFile("9001/t4", "cc.vtt", T4_URL, 1L, "d2"),
                        new AsmrTextFile("9001/t5", "script.txt", "http://test/t5.txt", 1L, "d1")));
    }

    private static Map<String, byte[]> texts() {
        Map<String, byte[]> texts = new ConcurrentHashMap<>();
        texts.put(T1_URL, T1_VTT.getBytes(StandardCharsets.UTF_8));
        texts.put(T2_URL, T2_VTT.getBytes(StandardCharsets.UTF_8));
        texts.put(T3_URL, T3_VTT.getBytes(StandardCharsets.UTF_8));
        texts.put(T4_URL, T4_VTT.getBytes(StandardCharsets.UTF_8));
        return texts;
    }

    private static FakeProvider mainProvider(AsmrWorkDetail detail) {
        return new FakeProvider(detail, texts());
    }

    private static String vtt(String text) {
        return "WEBVTT\n\n00:00:04.000 --> 00:00:05.000\n" + text + "\n";
    }

    private static AsmrWorkDetail detail(long workId, List<AsmrAudioFile> audio, List<AsmrTextFile> text) {
        AsmrWork work = new AsmrWork(workId, "手动选择测试作品", "测试社团", List.of(), "", "",
                "", "", 0L, 0d, false, true, List.of());
        return new AsmrWorkDetail(work, new ArrayList<>(audio), new ArrayList<>(text));
    }

    private static String asHash(AsmrTextFile file) {
        return file == null ? null : file.hash();
    }

    private static PlaybackExtensionPoint.MediaItem item(String id, String title) {
        return new PlaybackExtensionPoint.MediaItem(title, "artist", "album", "albumArtist",
                "saltasmr://media/nonce", id, 0, "", 0, 0L, false, false);
    }

    /** 单作品详情 + 固定文本内容 + 可注入失败的假 Provider。 */
    private static final class FakeProvider implements AsmrLyrics.Provider {
        private final AsmrWorkDetail detail;
        private final Map<String, byte[]> texts;
        private final Set<String> failUrls = ConcurrentHashMap.newKeySet();
        private final AtomicInteger detailCalls = new AtomicInteger();
        private final AtomicInteger fetchCalls = new AtomicInteger();
        private final AtomicReference<String> lastUrl = new AtomicReference<>();

        private FakeProvider(AsmrWorkDetail detail, Map<String, byte[]> texts) {
            this.detail = detail;
            this.texts = texts;
        }

        private void resetCounts() {
            detailCalls.set(0);
            fetchCalls.set(0);
            lastUrl.set(null);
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
            lastUrl.set(url);
            if (failUrls.contains(url)) {
                throw new IOException("fixture download failure");
            }
            return texts.get(url);
        }
    }
}
