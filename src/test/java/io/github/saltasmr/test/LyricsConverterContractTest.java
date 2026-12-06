package io.github.saltasmr.test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint;

import io.github.saltasmr.asmr.AsmrAudioFile;
import io.github.saltasmr.asmr.AsmrTextFile;
import io.github.saltasmr.asmr.AsmrWork;
import io.github.saltasmr.asmr.AsmrWorkDetail;
import io.github.saltasmr.lyrics.AsmrLyrics;
import io.github.saltasmr.plugin.AsmrLyricsExtension;

/**
 * 字幕 → LRC 转换离线契约测试：VTT/LRC 向量、目录匹配、Provider 注入、扩展点注册。
 *
 * <p>不访问网络。宿主 API（{@link PlaybackExtensionPoint}）与 PF4J 类来自编译期/运行期
 * classpath 的 Salt 宿主归档。</p>
 */
public final class LyricsConverterContractTest {

    private static final String VTT_BASIC = "\uFEFFWEBVTT\n"
            + "\n"
            + "NOTE 这是一段注释，不应出现\n"
            + "\n"
            + "1\n"
            + "00:00:06.106 --> 00:00:10.859\n"
            + "第一行\n"
            + "第二行\n"
            + "\n"
            + "2\n"
            + "00:01:04,5 --> 00:01:06,000 align:start position:10%\n"
            + "<c.yellow>标签</c> &amp; 实体\n";

    public static void main(String[] args) throws Exception {
        testVttBasic();
        testVttTimestamps();
        testVttSortingAndDedupe();
        testVttRobustness();
        testLrcPassthrough();
        testDecodeText();
        testSubtitleMatching();
        testExtensionAndProvider();
        testExtensionRegistration();
        AsmrTestSupport.finish("LyricsConverterContractTest");
    }

    // ------------------------------------------------------------------
    // VTT 向量
    // ------------------------------------------------------------------

    private static void testVttBasic() {
        AsmrTestSupport.section("VTT 基础转换");
        String lrc = AsmrLyrics.convertSubtitle("Track01.wav.vtt", VTT_BASIC);
        AsmrTestSupport.check(lrc != null, "BOM + WEBVTT 转换成功");
        if (lrc == null) {
            return;
        }
        AsmrTestSupport.checkEquals("[00:06.106]第一行 第二行\n[01:04.500]标签 & 实体\n", lrc,
                "cue 标识/多行合并/标签剥离/实体解码/百分秒/cue 设置均正确");
        AsmrTestSupport.check(!lrc.contains("NOTE"), "NOTE 块不进入歌词");
        AsmrTestSupport.check(!lrc.contains("<"), "尖括号标签已剥离");
        AsmrTestSupport.checkEquals(2, countLines(lrc), "只有 2 行歌词");
    }

    private static void testVttTimestamps() {
        AsmrTestSupport.section("VTT 时间格式");
        String mmss = AsmrLyrics.vttToLrc("WEBVTT\n\n00:05,50 --> 00:07,00\nAB\n");
        AsmrTestSupport.checkEquals("[00:05.500]AB\n", mmss, "MM:SS 逗号百分秒");

        String hours = AsmrLyrics.vttToLrc("WEBVTT\n\n01:02:03.4 --> 01:02:04.0\nH\n");
        AsmrTestSupport.checkEquals("[62:03.400]H\n", hours, "HH:MM:SS 1 位小数");

        String millis = AsmrLyrics.vttToLrc("WEBVTT\n\n00:00:01.250 --> 00:00:02.000\nM\n");
        AsmrTestSupport.checkEquals("[00:01.250]M\n", millis, "3 位毫秒");

        String fraction6 = AsmrLyrics.vttToLrc("WEBVTT\n\n00:00:01.123456 --> 00:00:02.000\nF\n");
        AsmrTestSupport.checkEquals("[00:01.123]F\n", fraction6, "超长小数截断到毫秒");

        String noHeader = AsmrLyrics.convertSubtitle("a.vtt", "00:00:01,000 --> 00:00:02,000\nHi\n");
        AsmrTestSupport.checkEquals("[00:01.000]Hi\n", noHeader, "无 WEBVTT 头但扩展名 .vtt");
    }

    private static void testVttSortingAndDedupe() {
        AsmrTestSupport.section("VTT 排序与去重");
        String lrc = AsmrLyrics.vttToLrc("WEBVTT\n\n"
                + "00:00:10.000 --> 00:00:11.000\n晚\n\n"
                + "00:00:01.000 --> 00:00:02.000\n早\n\n"
                + "00:00:01.000 --> 00:00:02.000\n早\n");
        AsmrTestSupport.checkEquals("[00:01.000]早\n[00:10.000]晚\n", lrc,
                "cue 按时间排序且完全重复的 cue 去重");
    }

    private static void testVttRobustness() {
        AsmrTestSupport.section("VTT 容错");
        AsmrTestSupport.checkEquals(null, AsmrLyrics.vttToLrc("WEBVTT\n\nNOTE 只有注释\n"), "无 cue 返回 null");
        AsmrTestSupport.checkEquals(null, AsmrLyrics.vttToLrc("WEBVTT\n\nbad --> worse\n忽略\n"),
                "非法时间戳 cue 被忽略");
        AsmrTestSupport.checkEquals("[00:03.000]有效\n", AsmrLyrics.vttToLrc("WEBVTT\n\n"
                + "bad --> worse\n忽略\n\n"
                + "00:00:03.000 --> 00:00:04.000\n有效\n"), "非法 cue 不影响后续有效 cue");
        AsmrTestSupport.checkEquals(null, AsmrLyrics.vttToLrc("WEBVTT\n\n"
                + "00:00:01.000 --> 00:00:02.000\n<i></i>\n"), "标签剥离后为空的 cue 被丢弃");
        AsmrTestSupport.checkEquals(null, AsmrLyrics.convertSubtitle("script.txt",
                "[00:01.00]台本行\n"), "台本 .txt 一律不当歌词");
        AsmrTestSupport.checkEquals(null, AsmrLyrics.convertSubtitle("a.vtt", "纯文本没有时间轴"), "无时间轴返回 null");
        AsmrTestSupport.checkEquals(null, AsmrLyrics.convertSubtitle(null, null), "null 输入返回 null");
        AsmrTestSupport.checkEquals(null, AsmrLyrics.convertSubtitle("a.vtt", "   \n  "), "空白输入返回 null");
    }

    private static void testLrcPassthrough() {
        AsmrTestSupport.section("标准 LRC 直传");
        String source = "\uFEFF[ti:测试]\n[00:01.00]第一行\n[00:01.00]翻译行\n[00:03.500]第二行\n";
        String lrc = AsmrLyrics.convertSubtitle("Track01.lrc", source);
        AsmrTestSupport.checkEquals("[ti:测试]\n[00:01.00]第一行\n[00:01.00]翻译行\n[00:03.500]第二行\n",
                lrc, "BOM 去除、换行统一、翻译行保留");
        String multi = AsmrLyrics.convertSubtitle("a.lrc",
                "[00:01.20][00:03.40]重复行\r\n[00:05.00]末行\r\n");
        AsmrTestSupport.checkEquals("[00:01.20][00:03.40]重复行\n[00:05.00]末行\n", multi,
                "多时间戳行直传且 CRLF 归一化");
        AsmrTestSupport.checkEquals(null, AsmrLyrics.convertSubtitle("a.lrc", "没有任何时间标签"), "伪 LRC 返回 null");
    }

    private static void testDecodeText() {
        AsmrTestSupport.section("文本解码");
        byte[] utf8Bom = new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'A', 'B'};
        AsmrTestSupport.checkEquals("AB", AsmrLyrics.decodeText(utf8Bom), "UTF-8 BOM 去除");
        byte[] utf16le = new byte[]{(byte) 0xFF, (byte) 0xFE, 'A', 0, 'B', 0};
        AsmrTestSupport.checkEquals("AB", AsmrLyrics.decodeText(utf16le), "UTF-16LE BOM 解码");
        byte[] utf16be = new byte[]{(byte) 0xFE, (byte) 0xFF, 0, 'A', 0, 'B'};
        AsmrTestSupport.checkEquals("AB", AsmrLyrics.decodeText(utf16be), "UTF-16BE BOM 解码");
        AsmrTestSupport.checkEquals("", AsmrLyrics.decodeText(null), "null 字节解码为空串");
        AsmrTestSupport.checkEquals("中文", AsmrLyrics.decodeText("中文".getBytes(StandardCharsets.UTF_8)),
                "无 BOM 按 UTF-8");
    }

    // ------------------------------------------------------------------
    // 字幕匹配
    // ------------------------------------------------------------------

    private static void testSubtitleMatching() {
        AsmrTestSupport.section("同目录字幕匹配");
        AsmrWorkDetail detail = detail(100L,
                List.of(
                        audio(456L, "aa.mp3", "disc1"),
                        audio(457L, "bb.mp3", "disc1"),
                        audio(458L, "aa.mp3", "disc2")),
                List.of(
                        text("aa.vtt", "disc1"),
                        text("bb.mp3.vtt", "disc1"),
                        text("aa.mp3.vtt", "disc2"),
                        text("script.txt", "disc1")));

        AsmrTextFile direct = AsmrLyrics.findSubtitle(detail, 456L, null);
        AsmrTestSupport.check(direct != null && "aa.vtt".equals(direct.title()),
                "同目录 aa.vtt 命中（优先于另一目录的 aa.mp3.vtt）");
        AsmrTextFile keptExt = AsmrLyrics.findSubtitle(detail, 457L, null);
        AsmrTestSupport.check(keptExt != null && "bb.mp3.vtt".equals(keptExt.title()),
                "同目录保留原扩展名 aa.mp3.vtt 命中");
        AsmrTextFile otherFolder = AsmrLyrics.findSubtitle(detail, 458L, null);
        AsmrTestSupport.check(otherFolder != null && "aa.mp3.vtt".equals(otherFolder.title()),
                "另一目录同名音频命中自己目录的字幕");
        AsmrTestSupport.check(AsmrLyrics.findSubtitle(detail, -1L, "aa.mp3") != null,
                "fileId 未知时按标题回退匹配");
        AsmrTestSupport.check(AsmrLyrics.findSubtitle(detail, 999L, "bb.mp3") != null,
                "fileId 不匹配时按标题回退匹配");

        AsmrWorkDetail onlyScripts = detail(101L,
                List.of(audio(1L, "x.wav", "d")),
                List.of(text("x.wav.txt", "d"), text("台本.pdf", "d")));
        AsmrTestSupport.checkEquals(null, AsmrLyrics.findSubtitle(onlyScripts, 1L, null),
                ".txt / .pdf 台本不匹配");
        AsmrTestSupport.checkEquals(null, AsmrLyrics.findSubtitle(onlyScripts, 1L, "x.wav"),
                "标题回退也不会拿台本当字幕");

        AsmrWorkDetail crossFolder = detail(102L,
                List.of(audio(1L, "a.mp3", "d1")),
                List.of(text("a.vtt", "d2")));
        AsmrTestSupport.checkEquals(null, AsmrLyrics.findSubtitle(crossFolder, 1L, null),
                "目录已知但字幕在别的目录时返回 null");

        AsmrWorkDetail legacy = detail(103L,
                List.of(new AsmrAudioFile(1L, "1/1", "a.mp3", "http://x/a", 1L)),
                List.of(new AsmrTextFile("", "a.mp3.vtt", "http://x/a.vtt", 1L)));
        AsmrTextFile unique = AsmrLyrics.findSubtitle(legacy, 1L, null);
        AsmrTestSupport.check(unique != null && "a.mp3.vtt".equals(unique.title()),
                "目录信息缺失时允许全局唯一匹配");

        AsmrWorkDetail ambiguous = detail(104L,
                List.of(new AsmrAudioFile(1L, "1/1", "a.mp3", "http://x/a", 1L)),
                List.of(new AsmrTextFile("", "a.vtt", "http://x/1.vtt", 1L, "d1"),
                        new AsmrTextFile("", "a.vtt", "http://x/2.vtt", 1L, "d2")));
        AsmrTestSupport.checkEquals(null, AsmrLyrics.findSubtitle(ambiguous, 1L, null),
                "目录信息缺失且候选不唯一时返回 null（不猜）");

        AsmrWorkDetail lrcDetail = detail(105L,
                List.of(audio(1L, "t.mp3", "d")),
                List.of(text("t.lrc", "d"), text("t.vtt", "d")));
        AsmrTextFile vttFirst = AsmrLyrics.findSubtitle(lrcDetail, 1L, null);
        AsmrTestSupport.check(vttFirst != null && "t.vtt".equals(vttFirst.title()),
                "同时存在 .vtt/.lrc 时按 Yuro 顺序优先 .vtt");
    }

    // ------------------------------------------------------------------
    // 扩展点 + Provider
    // ------------------------------------------------------------------

    private static void testExtensionAndProvider() {
        AsmrTestSupport.section("扩展点与 Provider 注入");
        AsmrLyrics.uninstall();
        AsmrLyricsExtension extension = new AsmrLyricsExtension();
        PlaybackExtensionPoint.MediaItem ourItem = item("saltasmr:asmr:7001:456:nonce-1", "Track01.wav");
        AsmrTestSupport.checkEquals(null, extension.onAfterLoadLyrics(ourItem),
                "未注入 Provider 时返回 null");
        AsmrTestSupport.checkEquals(null, extension.onAfterLoadLyrics(null), "null MediaItem 返回 null");

        FakeProvider provider = new FakeProvider(detail(7001L,
                List.of(audio(456L, "Track01.wav", "WAV")),
                List.of(text("Track01.wav.vtt", "WAV"))),
                VTT_BASIC.getBytes(StandardCharsets.UTF_8));
        AsmrLyrics.install(provider);
        AsmrTestSupport.check(AsmrLyrics.isInstalled(), "install 后 isInstalled");
        String lrc = extension.onAfterLoadLyrics(ourItem);
        AsmrTestSupport.check(lrc != null && lrc.startsWith("[00:06.106]"), "扩展点返回 LRC");
        AsmrTestSupport.checkEquals(1, provider.detailCalls.get(), "Provider.detail 只调用一次");
        AsmrTestSupport.checkEquals(1, provider.fetchCalls.get(), "Provider.fetchBytes 只调用一次");
        extension.onAfterLoadLyrics(ourItem);
        AsmrTestSupport.checkEquals(1, provider.fetchCalls.get(), "第二次调用命中歌词缓存");

        AsmrTestSupport.checkEquals(null,
                extension.onAfterLoadLyrics(item("saltasmr:probe:1", "x")),
                "非本插件媒体项返回 null");
        AsmrTestSupport.checkEquals(1, provider.detailCalls.get(), "非本插件媒体项不触发详情请求");

        FakeProvider scriptOnly = new FakeProvider(detail(7002L,
                List.of(audio(1L, "a.wav", "d")),
                List.of(text("a.wav.txt", "d"))), new byte[0]);
        AsmrLyrics.install(scriptOnly);
        AsmrTestSupport.checkEquals(null,
                extension.onAfterLoadLyrics(item("saltasmr:asmr:7002:1:nonce", "a.wav")),
                "只有台本时返回 null");
        AsmrTestSupport.checkEquals(0, scriptOnly.fetchCalls.get(), "没有字幕文件时不下载文本");

        AsmrLyrics.install(new FakeProvider(null, new byte[0]));
        AsmrTestSupport.checkEquals(null,
                extension.onAfterLoadLyrics(item("saltasmr:asmr:7003:1:nonce", "a.wav")),
                "Provider 返回 null 详情时安全返回 null");

        AsmrLyrics.install(new AsmrLyrics.Provider() {
            @Override
            public AsmrWorkDetail detail(long workId) throws IOException {
                throw new IOException("fixture network failure");
            }

            @Override
            public byte[] fetchBytes(String url) throws IOException {
                throw new IOException("fixture network failure");
            }
        });
        AsmrTestSupport.checkEquals(null,
                extension.onAfterLoadLyrics(item("saltasmr:asmr:7004:1:nonce", "a.wav")),
                "Provider 抛 IOException 时返回 null 而不抛出");

        AsmrLyrics.uninstall();
        AsmrTestSupport.checkEquals(null,
                extension.onAfterLoadLyrics(item("saltasmr:asmr:7001:456:nonce-2", "Track01.wav")),
                "uninstall 后返回 null");
    }

    private static void testExtensionRegistration() throws Exception {
        AsmrTestSupport.section("PF4J 注册索引");
        String expected = AsmrLyricsExtension.class.getName();
        String idx;
        try (InputStream in = AsmrLyricsExtension.class.getClassLoader()
                .getResourceAsStream("META-INF/extensions.idx")) {
            AsmrTestSupport.check(in != null, "classpath 中存在 META-INF/extensions.idx");
            idx = in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
        }
        AsmrTestSupport.checkEquals(expected, idx, "extensions.idx 内容为扩展类全名");

        org.pf4j.PluginManager manager = (org.pf4j.PluginManager) Proxy.newProxyInstance(
                LyricsConverterContractTest.class.getClassLoader(),
                new Class<?>[]{org.pf4j.PluginManager.class},
                (proxy, method, values) -> switch (method.getName()) {
                    case "getPlugins" -> List.of();
                    case "getRuntimeMode" -> org.pf4j.RuntimeMode.DEPLOYMENT;
                    case "getExtensionFactory" -> new org.pf4j.DefaultExtensionFactory();
                    default -> throw new AssertionError("Unexpected PF4J operation: " + method.getName());
                });
        org.pf4j.LegacyExtensionFinder finder = new org.pf4j.LegacyExtensionFinder(manager);
        finder.setCheckForExtensionDependencies(true);
        var found = finder.find(com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.class);
        AsmrTestSupport.check(found.stream()
                        .anyMatch(descriptor -> descriptor.getExtension() instanceof AsmrLyricsExtension),
                "PF4J LegacyExtensionFinder 能按 extensions.idx 找到扩展");
    }

    // ------------------------------------------------------------------
    // fixtures
    // ------------------------------------------------------------------

    private static final class FakeProvider implements AsmrLyrics.Provider {
        private final AsmrWorkDetail detail;
        private final byte[] bytes;
        private final AtomicInteger detailCalls = new AtomicInteger();
        private final AtomicInteger fetchCalls = new AtomicInteger();

        private FakeProvider(AsmrWorkDetail detail, byte[] bytes) {
            this.detail = detail;
            this.bytes = bytes;
        }

        @Override
        public AsmrWorkDetail detail(long workId) {
            detailCalls.incrementAndGet();
            return detail;
        }

        @Override
        public byte[] fetchBytes(String url) {
            fetchCalls.incrementAndGet();
            return bytes;
        }
    }

    private static PlaybackExtensionPoint.MediaItem item(String id, String title) {
        return new PlaybackExtensionPoint.MediaItem(title, "artist", "album", "albumArtist",
                "saltasmr://media/nonce", id, 0, "", 0, 0L, false, false);
    }

    private static AsmrWorkDetail detail(long workId, List<AsmrAudioFile> audio, List<AsmrTextFile> text) {
        AsmrWork work = new AsmrWork(workId, "测试作品", "测试社团", List.of(), "", "",
                "", "", 0L, 0d, false, true, List.of());
        return new AsmrWorkDetail(work, new ArrayList<>(audio), new ArrayList<>(text));
    }

    private static AsmrAudioFile audio(long id, String title, String folder) {
        return new AsmrAudioFile(id, id + "/" + folder, title, "http://example/audio/" + id, 1L, folder);
    }

    private static AsmrTextFile text(String title, String folder) {
        return new AsmrTextFile("", title, "http://example/text/" + title, 1L, folder);
    }

    private static int countLines(String text) {
        int lines = 0;
        for (String line : text.split("\n", -1)) {
            if (!line.isEmpty()) {
                lines++;
            }
        }
        return lines;
    }
}
