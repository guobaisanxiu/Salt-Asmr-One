package io.github.saltasmr.asmr;

import java.util.ArrayList;
import java.util.List;

/**
 * 作品详情：作品元数据 + 拍平后的音频 / 文本文件 + <b>全部文件</b> + 目录树。
 *
 * <p>兼容性说明（v5）：</p>
 * <ul>
 *   <li>{@link #work()}、{@link #audioFiles()}、{@link #textFiles()} 与旧 3 参构造器
 *       {@code new AsmrWorkDetail(work, audioFiles, textFiles)} 全部保留，行为不变；</li>
 *   <li>新增 {@link #allFiles()}（audio/text/image/pdf/other 全量，深度优先、服务端顺序）
 *       与 {@link #tree()}（完整目录树，含空目录）；</li>
 *   <li>旧 3 参构造器会从 audio/text 自动派生 allFiles/tree，因此旧代码无需修改。</li>
 * </ul>
 *
 * @param work       作品元数据
 * @param audioFiles 可播放音频文件，按服务端顺序（已拍平目录）
 * @param textFiles  字幕 / 台本文件，不参与播放
 * @param allFiles   全部文件节点（含 audio/text/image/pdf/other），按服务端深度优先顺序
 * @param tree       tracks 目录树根节点（根 name/path 为空串，空目录保留）
 */
public record AsmrWorkDetail(
        AsmrWork work,
        List<AsmrAudioFile> audioFiles,
        List<AsmrTextFile> textFiles,
        List<AsmrFile> allFiles,
        AsmrDirNode tree
) {

    public AsmrWorkDetail {
        audioFiles = audioFiles == null ? List.of() : List.copyOf(audioFiles);
        textFiles = textFiles == null ? List.of() : List.copyOf(textFiles);
        allFiles = allFiles == null ? deriveAllFiles(audioFiles, textFiles) : List.copyOf(allFiles);
        tree = tree == null ? buildTree(allFiles) : tree;
    }

    /**
     * 兼容旧构造器：只给作品 + 音频 + 文本，自动派生 allFiles/tree。
     */
    public AsmrWorkDetail(AsmrWork work, List<AsmrAudioFile> audioFiles, List<AsmrTextFile> textFiles) {
        this(work, audioFiles, textFiles, deriveAllFiles(audioFiles, textFiles), null);
    }

    /** 目录树别名（与 {@link #tree()} 等价，便于调用方语义化命名）。 */
    public AsmrDirNode folderTree() {
        return tree;
    }

    private static List<AsmrFile> deriveAllFiles(List<AsmrAudioFile> audioFiles, List<AsmrTextFile> textFiles) {
        List<AsmrFile> files = new ArrayList<>();
        if (audioFiles != null) {
            for (AsmrAudioFile audio : audioFiles) {
                if (audio == null) continue;
                files.add(new AsmrFile(AsmrFile.TYPE_AUDIO, audio.title(), audio.hash(), audio.url(),
                        audio.size(), audio.folder()));
            }
        }
        if (textFiles != null) {
            for (AsmrTextFile text : textFiles) {
                if (text == null) continue;
                files.add(new AsmrFile(AsmrFile.TYPE_TEXT, text.title(), text.hash(), text.url(),
                        text.size(), text.folder()));
            }
        }
        return List.copyOf(files);
    }

    private static AsmrDirNode buildTree(List<AsmrFile> files) {
        return AsmrDirNode.build(files, List.of());
    }
}
