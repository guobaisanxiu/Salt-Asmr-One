package io.github.saltasmr.asmr;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ASMR.ONE 作品 tracks 目录树的一个目录节点。
 *
 * <p>由 {@link AsmrWorkDetail#tree()} 返回的根节点开始递归：根节点的 {@code name} /
 * {@code path} 均为空串；子目录按服务端出现顺序排列，空目录也会保留（服务端返回的空
 * folder）。文件节点是 {@link AsmrFile}，同样保持服务端顺序。</p>
 *
 * @param name    目录名（根节点为空串）
 * @param path    相对路径（根节点为空串；子目录形如 {@code WAV/无SE}）
 * @param folders 子目录，保持顺序
 * @param files   本目录下的文件，保持顺序
 */
public record AsmrDirNode(String name, String path, List<AsmrDirNode> folders, List<AsmrFile> files) {

    public AsmrDirNode {
        name = name == null ? "" : name;
        path = path == null ? "" : path;
        folders = folders == null ? List.of() : List.copyOf(folders);
        files = files == null ? List.of() : List.copyOf(files);
    }

    /** 空目录（没有子目录也没有文件）。 */
    public boolean isEmpty() {
        return folders.isEmpty() && files.isEmpty();
    }

    /** 是否有任何子内容。 */
    public boolean hasChildren() {
        return !folders.isEmpty() || !files.isEmpty();
    }

    /** 深度优先拍平本目录下的全部文件（不含目录节点）。 */
    public List<AsmrFile> flattenFiles() {
        List<AsmrFile> result = new ArrayList<>();
        collect(result);
        return List.copyOf(result);
    }

    private void collect(List<AsmrFile> target) {
        target.addAll(files);
        for (AsmrDirNode folder : folders) {
            folder.collect(target);
        }
    }

    /**
     * 从文件列表 + 目录路径列表构建目录树。
     *
     * <p>目录按 {@code folderPaths} 中首次出现的顺序创建（以便保留服务端空目录与顺序），
     * 文件按其在 {@code files} 中的顺序追加到对应目录。根节点 name/path 均为空串。</p>
     *
     * @param files       全部文件（folder 为相对路径，根为空串）
     * @param folderPaths 需要保留的目录路径（可含空目录；可为空列表）
     */
    public static AsmrDirNode build(List<AsmrFile> files, List<String> folderPaths) {
        DirBuilder root = new DirBuilder("", "");
        if (folderPaths != null) {
            for (String path : folderPaths) {
                if (path != null && !path.isBlank()) root.ensure(path);
            }
        }
        if (files != null) {
            for (AsmrFile file : files) {
                if (file == null) continue;
                DirBuilder target = root.ensure(file.folder());
                target.files.add(file);
            }
        }
        return root.toNode();
    }

    /** 目录树构建器：按路径创建有序子目录。 */
    private static final class DirBuilder {
        private final String name;
        private final String path;
        private final Map<String, DirBuilder> folders = new LinkedHashMap<>();
        private final List<AsmrFile> files = new ArrayList<>();

        DirBuilder(String name, String path) {
            this.name = name;
            this.path = path;
        }

        DirBuilder ensure(String folderPath) {
            if (folderPath == null || folderPath.isBlank()) return this;
            DirBuilder target = this;
            String currentPath = path;
            for (String segment : folderPath.split("/")) {
                if (segment.isBlank()) continue;
                String childPath = currentPath.isEmpty() ? segment : currentPath + "/" + segment;
                target = target.folders.computeIfAbsent(childPath,
                        key -> new DirBuilder(segment, childPath));
                currentPath = childPath;
            }
            return target;
        }

        AsmrDirNode toNode() {
            List<AsmrDirNode> childNodes = new ArrayList<>(folders.size());
            for (DirBuilder child : folders.values()) {
                childNodes.add(child.toNode());
            }
            return new AsmrDirNode(name, path, childNodes, files);
        }
    }
}
