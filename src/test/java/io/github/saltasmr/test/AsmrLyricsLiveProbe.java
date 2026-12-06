package io.github.saltasmr.test;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import io.github.saltasmr.asmr.AsmrApi;
import io.github.saltasmr.asmr.AsmrAudioFile;
import io.github.saltasmr.asmr.AsmrPage;
import io.github.saltasmr.asmr.AsmrTextFile;
import io.github.saltasmr.asmr.AsmrWork;
import io.github.saltasmr.asmr.AsmrWorkDetail;
import io.github.saltasmr.lyrics.AsmrLyrics;
import io.github.saltasmr.plugin.AsmrLyricsExtension;

/**
 * 真实网络探针：搜索 {@code has_subtitle} 作品 → 拉取 tracks 详情 → 找与音频同目录的
 * {@code .vtt}/{@code .lrc} → 下载字幕文本 → 转换 LRC → 打印行数与首尾时间戳。
 *
 * <p>不下载音频；只请求列表、详情和字幕文本。同时走一遍
 * {@link AsmrLyricsExtension#onAfterLoadLyrics} 的完整链路（注入 Provider → 媒体 id 反解 →
 * 匹配 → 下载 → 转换），验证宿主回调可用。</p>
 */
public final class AsmrLyricsLiveProbe {

    private static final int MAX_LIST_PAGES = 6;
    private static final int PAGE_SIZE = 24;

    public static void main(String[] args) throws Exception {
        ensureUtf8Output();
        AsmrApi api = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, null, true, 20_000);
        String proxy = System.getProperty("asmr.proxy", "").trim();
        if (!proxy.isEmpty()) {
            api.setProxyOverride(proxy);
            AsmrTestSupport.info("显式代理覆盖: " + proxy);
        }
        try {
            AsmrWork work = findSubtitleWork(api);
            if (work == null) {
                AsmrTestSupport.fail("查找 has_subtitle 作品", "最近 " + MAX_LIST_PAGES + " 页列表里没有字幕作品");
                return;
            }
            AsmrTestSupport.info("作品: " + work.id() + " - " + work.title());

            AsmrWorkDetail detail = api.detail(work.id());
            AsmrTestSupport.check(detail != null && !detail.audioFiles().isEmpty(),
                    "作品详情包含音频文件（" + size(detail == null ? null : detail.audioFiles()) + " 个）");
            if (detail == null) {
                return;
            }

            Match match = findMatchedSubtitle(detail);
            if (match == null) {
                AsmrTestSupport.fail("查找同目录字幕", "该作品的文本文件没有可匹配的 .vtt/.lrc");
                return;
            }
            AsmrTestSupport.info("音频: " + match.audio.title() + "（目录: "
                    + displayFolder(match.audio.folder()) + "）");
            AsmrTestSupport.info("字幕: " + match.text.title() + "（目录: "
                    + displayFolder(match.text.folder()) + "）");

            byte[] bytes = api.fetchBytes(match.text.url());
            AsmrTestSupport.check(bytes != null && bytes.length > 0,
                    "字幕下载成功（" + (bytes == null ? 0 : bytes.length) + " 字节）");
            if (bytes == null || bytes.length == 0) {
                return;
            }
            String raw = AsmrLyrics.decodeText(bytes);
            AsmrTestSupport.info("字幕格式: "
                    + (raw.stripLeading().toUpperCase().startsWith("WEBVTT") ? "WEBVTT" : "LRC/其它"));

            String lrc = AsmrLyrics.convertSubtitle(match.text.title(), raw);
            AsmrTestSupport.check(lrc != null && !lrc.isBlank(), "字幕转换为 LRC 成功");
            if (lrc == null) {
                return;
            }
            List<String> lines = nonEmptyLines(lrc);
            AsmrTestSupport.check(!lines.isEmpty(), "LRC 至少一行（实际 " + lines.size() + " 行）");
            if (lines.isEmpty()) {
                return;
            }
            String first = lines.get(0);
            String last = lines.get(lines.size() - 1);
            AsmrTestSupport.check(isTimestampLine(first), "首行是标准 LRC 时间戳: " + first);
            AsmrTestSupport.check(isTimestampLine(last), "尾行是标准 LRC 时间戳: " + last);
            long firstMs = timestampOf(first);
            long lastMs = timestampOf(last);
            AsmrTestSupport.check(lastMs >= firstMs,
                    "时间戳单调（首 " + formatMillis(firstMs) + " → 尾 " + formatMillis(lastMs) + "）");
            System.out.println("  行数: " + lines.size());
            System.out.println("  首行: " + first);
            System.out.println("  尾行: " + last);

            AsmrTextFile txt = anyText(detail, ".txt");
            if (txt != null) {
                AsmrTestSupport.checkEquals(null, AsmrLyrics.convertSubtitle(txt.title(),
                                "这是一份没有时间轴的台本\n第二行\n"),
                        "同类 .txt 台本不会被当成歌词");
            } else {
                AsmrTestSupport.info("该作品没有 .txt 台本，跳过台本负例");
            }

            testFullExtensionPath(api, work, detail, match.audio);
        } catch (IOException failure) {
            AsmrTestSupport.fail("真实网络歌词探针失败（请检查网络/代理）", failure.toString());
        } finally {
            api.close();
        }
        AsmrTestSupport.finish("AsmrLyricsLiveProbe");
    }

    // ------------------------------------------------------------------
    // 查找
    // ------------------------------------------------------------------

    private static AsmrWork findSubtitleWork(AsmrApi api) throws IOException {
        String override = System.getProperty("asmr.workId", "").trim();
        if (!override.isEmpty()) {
            long id = Long.parseLong(override);
            AsmrTestSupport.info("使用 -Dasmr.workId 指定作品: " + id);
            AsmrWorkDetail detail = api.detail(id);
            AsmrWork synthesized = detail == null ? null : detail.work();
            if (synthesized != null) {
                return synthesized;
            }
            return new AsmrWork(id, "指定作品", "", List.of(), "", "", "", "", 0L, 0d, false, true, List.of());
        }
        for (int page = 1; page <= MAX_LIST_PAGES; page++) {
            AsmrPage<AsmrWork> works = api.works(page, PAGE_SIZE, "create_date", "desc");
            for (AsmrWork work : works.items()) {
                if (work.hasSubtitle()) {
                    return work;
                }
            }
        }
        return null;
    }

    private static Match findMatchedSubtitle(AsmrWorkDetail detail) {
        for (AsmrAudioFile audio : detail.audioFiles()) {
            AsmrTextFile text = AsmrLyrics.findSubtitle(detail, audio.id(), audio.title());
            if (text != null) {
                return new Match(audio, text);
            }
        }
        // 匹配不到同目录字幕时，退而求其次只用任意 .vtt/.lrc 验证转换（打印告警）。
        for (AsmrTextFile text : detail.textFiles()) {
            String lower = text.title().toLowerCase(java.util.Locale.ROOT);
            if (lower.endsWith(".vtt") || lower.endsWith(".lrc")) {
                AsmrTestSupport.info("警告: 未找到同目录字幕，退化为验证首个字幕文件 " + text.title());
                return new Match(null, text);
            }
        }
        return null;
    }

    private static AsmrTextFile anyText(AsmrWorkDetail detail, String suffix) {
        for (AsmrTextFile text : detail.textFiles()) {
            if (text.title().toLowerCase(java.util.Locale.ROOT).endsWith(suffix)) {
                return text;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 完整扩展点链路：注入 Provider → 模拟宿主回调
    // ------------------------------------------------------------------

    private static void testFullExtensionPath(AsmrApi api, AsmrWork work, AsmrWorkDetail detail,
                                              AsmrAudioFile audio) {
        if (audio == null) {
            AsmrTestSupport.info("没有匹配音频，跳过扩展点完整链路");
            return;
        }
        AsmrTestSupport.section("扩展点完整链路（注入 Provider）");
        AsmrLyrics.install(new AsmrLyrics.Provider() {
            @Override
            public AsmrWorkDetail detail(long workId) throws IOException {
                return api.detail(workId);
            }

            @Override
            public byte[] fetchBytes(String url) throws IOException {
                return api.fetchBytes(url);
            }
        });
        try {
            com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem item =
                    mediaItem(work, audio, "live-probe");
            String lrc = new AsmrLyricsExtension().onAfterLoadLyrics(item);
            AsmrTestSupport.check(lrc != null && !lrc.isBlank(), "宿主回调 onAfterLoadLyrics 返回歌词");
            if (lrc != null) {
                AsmrTestSupport.check(isTimestampLine(nonEmptyLines(lrc).get(0)),
                        "宿主回调返回的 LRC 首行带时间戳");
                String again = new AsmrLyricsExtension().onAfterLoadLyrics(item);
                AsmrTestSupport.checkEquals(lrc, again, "第二次回调命中缓存且结果一致");
                testManualSelectionLive(api, work, detail, audio, lrc);
            }
        } finally {
            AsmrLyrics.uninstall();
        }
    }

    /** 真实网络下手动选择另一条字幕（优先跨目录），验证优先级与 clear 恢复。 */
    private static void testManualSelectionLive(AsmrApi api, AsmrWork work, AsmrWorkDetail detail,
                                                AsmrAudioFile audio, String autoLrc) {
        AsmrTestSupport.section("手动选择字幕（真实网络）");
        AsmrTextFile autoText = AsmrLyrics.findSubtitle(detail, audio.id(), audio.title());
        List<AsmrTextFile> candidates = AsmrLyrics.subtitleCandidates(detail);
        AsmrTextFile manualText = null;
        // 优先选另一个目录的字幕，以验证“手动选择可跨目录”。
        for (AsmrTextFile candidate : candidates) {
            if (autoText != null && candidate.hash().equalsIgnoreCase(autoText.hash())) {
                continue;
            }
            if (!candidate.folder().equalsIgnoreCase(audio.folder())) {
                manualText = candidate;
                break;
            }
        }
        if (manualText == null) {
            for (AsmrTextFile candidate : candidates) {
                if (autoText == null || !candidate.hash().equalsIgnoreCase(autoText.hash())) {
                    manualText = candidate;
                    break;
                }
            }
        }
        if (manualText == null) {
            AsmrTestSupport.info("作品没有第二个字幕文件，跳过手动选择探针");
            return;
        }
        try {
            byte[] bytes = api.fetchBytes(manualText.url());
            String expected = AsmrLyrics.convertSubtitle(manualText.title(), AsmrLyrics.decodeText(bytes));
            if (expected == null) {
                AsmrTestSupport.info("手动候选字幕无法转换，跳过手动选择探针");
                return;
            }
            AsmrTestSupport.info("自动字幕: " + (autoText == null ? "<无>" : autoText.title())
                    + "；手动字幕: " + manualText.title()
                    + "（目录 " + displayFolder(manualText.folder()) + "）");
            AsmrLyrics.setManualSelection(work.id(), audio.hash(), manualText.hash());
            AsmrTestSupport.checkEquals(manualText.hash(),
                    AsmrLyrics.manualSelection(work.id(), audio.hash()), "手动选择已记录（按音频 hash）");
            String manualLrc = new AsmrLyricsExtension().onAfterLoadLyrics(
                    mediaItem(work, audio, "live-probe-manual"));
            AsmrTestSupport.checkEquals(expected, manualLrc, "播放时使用手动选择字幕（跨目录覆盖自动）");
            AsmrLyrics.clearManualSelection(work.id(), audio.hash());
            String restored = new AsmrLyricsExtension().onAfterLoadLyrics(
                    mediaItem(work, audio, "live-probe-restored"));
            AsmrTestSupport.checkEquals(autoLrc, restored, "clear 后恢复自动匹配结果");
        } catch (IOException failure) {
            AsmrTestSupport.fail("手动选择真实网络探针失败", failure.toString());
        } finally {
            AsmrLyrics.clearManualSelection(work.id(), audio.hash());
        }
    }

    private static com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem mediaItem(
            AsmrWork work, AsmrAudioFile audio, String nonce) {
        String id = "saltasmr:asmr:" + work.id() + ":" + audio.id() + ":" + nonce;
        return new com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem(
                audio.title(), "artist", "album", "albumArtist",
                "saltasmr://media/" + nonce, id, 0, "", 0, 0L, false, false);
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private static int size(List<?> list) {
        return list == null ? 0 : list.size();
    }

    private static String displayFolder(String folder) {
        return folder == null || folder.isBlank() ? "<根目录>" : folder;
    }

    private static List<String> nonEmptyLines(String lrc) {
        List<String> lines = new ArrayList<>();
        for (String line : lrc.split("\n")) {
            if (!line.isBlank()) {
                lines.add(line);
            }
        }
        return lines;
    }

    private static boolean isTimestampLine(String line) {
        return line != null && line.matches("^\\[\\d{1,4}:\\d{2}\\.\\d{3}].+$");
    }

    private static long timestampOf(String line) {
        if (line == null) {
            return -1L;
        }
        int close = line.indexOf(']');
        if (close < 0) {
            return -1L;
        }
        String stamp = line.substring(1, close);
        String[] parts = stamp.split(":");
        try {
            long minutes = Long.parseLong(parts[0]);
            String secondsPart = parts[1];
            int dot = secondsPart.indexOf('.');
            long seconds = Long.parseLong(secondsPart.substring(0, dot));
            int millis = Integer.parseInt(secondsPart.substring(dot + 1));
            return ((minutes * 60L) + seconds) * 1000L + millis;
        } catch (RuntimeException invalid) {
            return -1L;
        }
    }

    private static String formatMillis(long millis) {
        long safe = Math.max(0L, millis);
        return String.format(java.util.Locale.ROOT, "%d:%02d.%03d",
                safe / 60000L, (safe / 1000L) % 60L, safe % 1000L);
    }

    private record Match(AsmrAudioFile audio, AsmrTextFile text) {
    }

    private static void ensureUtf8Output() {
        try {
            System.setOut(new PrintStream(System.out, true, StandardCharsets.UTF_8.name()));
        } catch (java.io.UnsupportedEncodingException ignored) {
            // 保持默认输出。
        }
    }
}
