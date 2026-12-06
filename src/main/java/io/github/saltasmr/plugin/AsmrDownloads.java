/*
 * Salt ASMR One - native UI integration.
 *
 * v6 download helpers: directory picker (Swing JFileChooser on the EDT), file name sanitising,
 * folder-structure restoration, a single daemon worker that downloads files sequentially and a
 * cancel flag. The actual file transfer is delegated to
 * {@link AsmrService#downloadTo(String, java.nio.file.Path, AsmrService.DownloadListener)}
 * so proxy/domain/auth headers stay consistent with the API client (task-15).
 *
 * This class never creates a window; JFileChooser is a modal native dialog only.
 */
package io.github.saltasmr.plugin;

import io.github.saltasmr.plugin.AsmrService.FileEntry;
import io.github.saltasmr.asmr.AsmrWork;
import io.github.saltasmr.nativeui.NativeUiLog;
import java.util.ArrayDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.awt.Desktop;
import java.awt.GraphicsEnvironment;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.net.URI;
import javax.swing.JFileChooser;
import javax.swing.SwingUtilities;
import javax.swing.filechooser.FileNameExtensionFilter;

/** v6：下载目录选择、文件名清洗、顺序下载任务与系统默认应用打开。 */
public final class AsmrDownloads {

    private static final int MAX_NAME_LENGTH = 160;

    private AsmrDownloads() {
    }

    /**
     * v18：并行下载任务。文件按并发度分给多个 daemon 线程下载，每个线程持有自己的
     * {@link FileProgress}；UI 通过 {@link #activeFiles()} 读取最多 concurrency 条
     * 「当前文件」进度条（全部字段 volatile，轮询安全）。
     */
    public static final class Job {
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicInteger total = new AtomicInteger();
        private final AtomicInteger completed = new AtomicInteger();
        private final AtomicInteger failed = new AtomicInteger();
        private final AtomicInteger nextIndex = new AtomicInteger();
        private final AtomicInteger activeWorkers = new AtomicInteger();
        private final AtomicBoolean finished = new AtomicBoolean();
        private final List<Thread> workers = new CopyOnWriteArrayList<>();
        private final List<FileProgress> activeFiles = new CopyOnWriteArrayList<>();
        private final List<String> failedNames = new ArrayList<>();
        /** v6：成功保存的文件（AsmrLocalStore.fileKey → 本地路径），供 work.json 元数据使用。 */
        private final Map<String, Path> savedPaths = new ConcurrentHashMap<>();

        public int total() {
            return total.get();
        }

        public int completed() {
            return completed.get();
        }

        public int failed() {
            return failed.get();
        }

        public boolean finished() {
            return finished.get();
        }

        public boolean cancelled() {
            return cancelled.get();
        }

        /** v18：当前正在并行下载的文件（最多 = 任务创建时的并发度，按开始顺序）。 */
        public List<FileProgress> activeFiles() {
            return List.copyOf(activeFiles);
        }

        /** v18：尚未开始下载的文件数（排队文件）。 */
        public int queuedFiles() {
            return Math.max(0, total.get() - completed.get() - activeFiles.size());
        }

        /** 兼容旧字段：当前（第一个并行）文件名。 */
        public String currentName() {
            List<FileProgress> files = activeFiles;
            return files.isEmpty() ? "" : files.get(0).name();
        }

        public long currentDownloaded() {
            List<FileProgress> files = activeFiles;
            return files.isEmpty() ? 0L : files.get(0).downloaded();
        }

        public long currentTotal() {
            List<FileProgress> files = activeFiles;
            return files.isEmpty() ? -1L : files.get(0).total();
        }

        public synchronized List<String> failedNames() {
            return List.copyOf(failedNames);
        }

        /** v6：成功落盘的文件（key → 绝对路径），供离线元数据 work.json 写入。 */
        public Map<String, Path> savedPaths() {
            return Map.copyOf(savedPaths);
        }

        /** 取消：不再领新文件，并中断所有下载线程（AsmrApi 支持 interrupt 取消）。 */
        public void cancel() {
            cancelled.set(true);
            for (Thread worker : workers) {
                try {
                    worker.interrupt();
                } catch (Throwable ignored) {
                    // 忽略中断异常。
                }
            }
        }

        /** 人类可读进度：已下载/总数、失败数、当前文件与百分比。 */
        public String statusText() {
            StringBuilder text = new StringBuilder();
            text.append("下载 ").append(completed.get()).append('/').append(total.get());
            if (failed.get() > 0) {
                text.append("，失败 ").append(failed.get());
            }
            String name = currentName();
            if (!name.isBlank() && !finished.get()) {
                text.append(" · ").append(name);
                long currentTotalBytes = currentTotal();
                if (currentTotalBytes > 0L) {
                    text.append(" (").append(currentDownloaded() * 100L / currentTotalBytes).append("%)");
                }
            }
            if (finished.get()) {
                text.append(cancelled() ? " · 已取消" : " · 完成");
            }
            return text.toString();
        }

        private void runWorker(AsmrService service, List<FileEntry> files, Path root) {
            try {
                while (!cancelled.get()) {
                    int index = nextIndex.getAndIncrement();
                    if (index >= files.size()) {
                        break;
                    }
                    FileEntry file = files.get(index);
                    String display = file == null ? "" : file.title();
                    FileProgress progress = new FileProgress(index, display);
                    activeFiles.add(progress);
                    try {
                        String url = service.downloadUrlOf(file);
                        if (url == null || url.isBlank()) {
                            recordFailure(display);
                        } else {
                            Path target = resolveTarget(root, file);
                            service.downloadTo(url, target, (downloaded, bytesTotal) -> {
                                if (cancelled.get()) {
                                    throw new CancellationException("下载已取消");
                                }
                                progress.update(downloaded, bytesTotal);
                            });
                            savedPaths.put(AsmrLocalStore.fileKey(file), target.toAbsolutePath());
                        }
                    } catch (CancellationException cancelledDownload) {
                        break;
                    } catch (Throwable failure) {
                        if (cancelled.get()) {
                            break;
                        }
                        recordFailure(display);
                    } finally {
                        activeFiles.remove(progress);
                        completed.incrementAndGet();
                    }
                    if (cancelled.get()) {
                        break;
                    }
                }
            } finally {
                if (activeWorkers.decrementAndGet() == 0) {
                    finished.set(true);
                    activeFiles.clear();
                }
            }
        }

        private void recordFailure(String name) {
            failed.incrementAndGet();
            synchronized (this) {
                if (failedNames.size() < 8) {
                    failedNames.add(name);
                }
            }
        }
    }

    /** v18：单文件并行下载进度（字段 volatile，UI 轮询读取）。 */
    public static final class FileProgress {
        private final int index;
        private final String name;
        private volatile long downloaded;
        private volatile long total = -1L;

        FileProgress(int index, String name) {
            this.index = index;
            this.name = name == null ? "" : name;
        }

        public int index() {
            return index;
        }

        /** 1 基文件序号（显示「第 N 个」用）。 */
        public int number() {
            return index + 1;
        }

        public String name() {
            return name;
        }

        public long downloaded() {
            return downloaded;
        }

        public long total() {
            return total;
        }

        /** 当前文件进度 0..1；大小未知时返回 0。 */
        public float fraction() {
            long bytesTotal = total;
            if (bytesTotal <= 0L) {
                return 0f;
            }
            return (float) Math.max(0f, Math.min(1f, (double) downloaded / (double) bytesTotal));
        }

        void update(long currentDownloaded, long currentTotal) {
            if (currentDownloaded >= 0L) {
                downloaded = currentDownloaded;
            }
            if (currentTotal >= 0L) {
                total = currentTotal;
            }
        }
    }

    /**
     * 选择下载目录（EDT 上的原生 JFileChooser，DIRECTORIES_ONLY）。
     *
     * @return 选中的目录；取消/无头/失败返回 {@code null}
     */
    public static Path chooseDirectory(String initialDir) {
        if (GraphicsEnvironment.isHeadless()) {
            return null;
        }
        final Path[] chosen = new Path[1];
        try {
            SwingUtilities.invokeAndWait(() -> {
                JFileChooser chooser = new JFileChooser();
                chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
                chooser.setDialogTitle("选择 ASMR.ONE 下载目录");
                if (initialDir != null && !initialDir.isBlank()) {
                    try {
                        File initial = new File(initialDir);
                        if (initial.isDirectory()) {
                            chooser.setCurrentDirectory(initial);
                        }
                    } catch (RuntimeException ignored) {
                        // 初始目录非法时用系统默认。
                    }
                }
                if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                    File selected = chooser.getSelectedFile();
                    if (selected != null) {
                        chosen[0] = selected.toPath();
                    }
                }
            });
        } catch (Throwable failure) {
            return null;
        }
        return chosen[0];
    }

    /**
     * v19：多选本地字幕文件（EDT 上的原生 JFileChooser，.vtt/.lrc/.txt 可一次选多个）。
     *
     * @return 选中的文件列表；取消/无头/失败返回空列表
     */
    public static List<Path> chooseSubtitleFiles(String initialDir) {
        if (GraphicsEnvironment.isHeadless()) {
            return List.of();
        }
        final List<Path> chosen = new ArrayList<>();
        try {
            SwingUtilities.invokeAndWait(() -> {
                JFileChooser chooser = new JFileChooser();
                chooser.setFileSelectionMode(JFileChooser.FILES_ONLY);
                chooser.setMultiSelectionEnabled(true);
                chooser.setDialogTitle("选择字幕文件（可多选：.vtt / .lrc / .txt）");
                chooser.setFileFilter(new FileNameExtensionFilter(
                        "字幕文件 (*.vtt, *.lrc, *.txt)", "vtt", "lrc", "txt"));
                if (initialDir != null && !initialDir.isBlank()) {
                    try {
                        File initial = new File(initialDir);
                        if (initial.isDirectory()) {
                            chooser.setCurrentDirectory(initial);
                        }
                    } catch (RuntimeException ignored) {
                        // 初始目录非法时用系统默认。
                    }
                }
                if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                    File[] selected = chooser.getSelectedFiles();
                    if (selected != null) {
                        for (File file : selected) {
                            if (file != null) {
                                chosen.add(file.toPath());
                            }
                        }
                    }
                }
            });
        } catch (Throwable failure) {
            return List.of();
        }
        return chosen;
    }

    /**
     * v18/v19：选择单个本地字幕文件（兼容旧调用；内部使用多选版本）。
     *
     * @return 选中的文件；取消/无头/失败返回 {@code null}
     */
    public static Path chooseSubtitleFile(String initialDir) {
        List<Path> files = chooseSubtitleFiles(initialDir);
        return files.isEmpty() ? null : files.get(0);
    }

    /**
     * v18：在 Windows 资源管理器中定位文件/目录（{@code explorer /select,<path>}）。
     * 失败时回退为打开所在目录。
     */
    public static boolean revealInExplorer(Path path) {
        if (path == null) {
            return false;
        }
        try {
            Path absolute = path.toAbsolutePath().normalize();
            Path target = Files.exists(absolute)
                    ? absolute
                    : (absolute.getParent() != null ? absolute.getParent() : absolute);
            ProcessBuilder builder = new ProcessBuilder(
                    "explorer.exe", "/select," + target.toAbsolutePath());
            builder.redirectErrorStream(true);
            builder.start();
            return true;
        } catch (Throwable failure) {
            try {
                Path parent = path.toAbsolutePath().normalize().getParent();
                return parent != null && openFile(parent);
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    /** v18：用系统默认浏览器打开 http(s) 链接；没有 Desktop 时返回 false。 */
    public static boolean browseUrl(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        try {
            if (!Desktop.isDesktopSupported()) {
                return false;
            }
            Desktop desktop = Desktop.getDesktop();
            if (desktop == null || !desktop.isSupported(Desktop.Action.BROWSE)) {
                return false;
            }
            desktop.browse(URI.create(url.trim()));
            return true;
        } catch (Throwable failure) {
            return false;
        }
    }

    /** 清洗 Windows/通用非法字符，保留扩展名；空标题回退「未命名」。 */
    public static String sanitizeFileName(String title) {
        String name = title == null ? "" : title.trim();
        name = name.replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]", "_");
        name = name.replaceAll("\\p{Cntrl}", "_");
        name = name.replaceAll("^[.\\s]+", "").replaceAll("[.\\s]+$", "");
        if (name.isEmpty()) {
            name = "未命名";
        }
        if (name.length() > MAX_NAME_LENGTH) {
            int dot = name.lastIndexOf('.');
            if (dot > 0 && name.length() - dot <= 12) {
                String extension = name.substring(dot);
                name = name.substring(0, Math.max(1, MAX_NAME_LENGTH - extension.length())) + extension;
            } else {
                name = name.substring(0, MAX_NAME_LENGTH);
            }
        }
        return name;
    }

    /** 每个目录段也做一次清洗，防止 ../ 或保留名。 */
    public static String sanitizeFolder(String folder) {
        if (folder == null || folder.isBlank()) {
            return "";
        }
        String normalized = folder.replace('\\', '/').replaceAll("^/+", "").replaceAll("/+$", "");
        StringBuilder result = new StringBuilder();
        for (String segment : normalized.split("/")) {
            if (segment.isBlank() || ".".equals(segment) || "..".equals(segment)) {
                continue;
            }
            String safe = sanitizeFileName(segment);
            if (!safe.isEmpty()) {
                if (result.length() > 0) {
                    result.append('/');
                }
                result.append(safe);
            }
        }
        return result.toString();
    }

    /** 目标文件路径：root/folder.../fileName，同名自动加 (n)。 */
    public static Path resolveTarget(Path root, FileEntry file) {
        Path directory = root;
        String folder = sanitizeFolder(file == null ? "" : file.folder());
        if (!folder.isEmpty()) {
            for (String segment : folder.split("/")) {
                directory = directory.resolve(segment);
            }
        }
        return uniqueTarget(directory, sanitizeFileName(file == null ? "" : file.title()));
    }

    /** 同目录重名时加 (1)、(2)…。 */
    public static Path uniqueTarget(Path directory, String fileName) {
        try {
            Files.createDirectories(directory);
        } catch (Exception ignored) {
            // 失败时由实际写入报错。
        }
        Path candidate = directory.resolve(fileName);
        if (!Files.exists(candidate)) {
            return candidate;
        }
        String base = fileName;
        String extension = "";
        int dot = fileName.lastIndexOf('.');
        if (dot > 0) {
            base = fileName.substring(0, dot);
            extension = fileName.substring(dot);
        }
        for (int index = 1; index < 10_000; index++) {
            Path next = directory.resolve(base + " (" + index + ")" + extension);
            if (!Files.exists(next)) {
                return next;
            }
        }
        return directory.resolve(base + "-" + System.nanoTime() + extension);
    }

    /**
     * 为“打开 PDF/其它文件”创建临时文件。
     *
     * <p>v6：临时文件放在媒体缓存目录的 {@code temp/} 子目录（与下载目录无关，不占下载目标），
     * 由缓存清理按钮/LRU 清理；缓存目录不可用时退回系统临时目录。</p>
     */
    public static Path tempFile(Path cacheRoot, String fileName) throws java.io.IOException {
        Path base = cacheRoot;
        if (base == null) {
            base = Paths.get(System.getProperty("java.io.tmpdir", "."), "salt-asmr-one");
        }
        Path directory = base.resolve("temp");
        Files.createDirectories(directory);
        return directory.resolve(sanitizeFileName(fileName));
    }

    /** 兼容旧调用：系统临时目录下的独立子目录。 */
    public static Path tempFile(String fileName) throws java.io.IOException {
        Path directory = Files.createTempDirectory("salt-asmr-one-open");
        return directory.resolve(sanitizeFileName(fileName));
    }

    /** 用系统默认应用打开；返回是否成功（失败时调用方 toast「无法打开该文件类型」）。 */
    public static boolean openFile(Path path) {
        if (path == null) {
            return false;
        }
        try {
            if (!Files.exists(path)) {
                return false;
            }
            if (!Desktop.isDesktopSupported()) {
                return false;
            }
            Desktop desktop = Desktop.getDesktop();
            if (desktop == null || !desktop.isSupported(Desktop.Action.OPEN)) {
                return false;
            }
            desktop.open(path.toFile());
            return true;
        } catch (Throwable failure) {
            return false;
        }
    }

    /** 打开目录（下载完成后可选）。 */
    public static boolean openDirectory(Path path) {
        return openFile(path);
    }

    /**
     * v18：按并发度并行下载一组文件（同一作品的文件级并行；daemon 线程，可取消）。
     *
     * @param service     下载能力提供者
     * @param files       待下载文件（含 folder/title/downloadUrl）
     * @param root        目标根目录
     * @param concurrency 并行文件数（1..5）
     */
    public static Job start(AsmrService service, List<FileEntry> files, Path root, int concurrency) {
        Job job = new Job();
        if (service == null || files == null || root == null || files.isEmpty()) {
            job.finished.set(true);
            return job;
        }
        List<FileEntry> snapshot = new ArrayList<>(files);
        job.total.set(snapshot.size());
        int workers = Math.max(1, Math.min(Math.max(1, concurrency), snapshot.size()));
        job.activeWorkers.set(workers);
        for (int index = 0; index < workers; index++) {
            Thread thread = new Thread(() -> job.runWorker(service, snapshot, root),
                    "asmr-one-download-" + System.nanoTime());
            thread.setDaemon(true);
            job.workers.add(thread);
            thread.start();
        }
        return job;
    }

    /** 兼容旧调用：默认并发 3。 */
    public static Job start(AsmrService service, List<FileEntry> files, Path root) {
        return start(service, files, root, 3);
    }

    private static String humanSize(long bytes) {
        if (bytes < 0L) {
            return "?";
        }
        if (bytes < 1024L) {
            return bytes + "B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024.0) {
            return String.format(Locale.ROOT, "%.1fKB", kb);
        }
        return String.format(Locale.ROOT, "%.1fMB", kb / 1024.0);
    }

    /** 目标根目录 + 作品标题的子目录（下载全部时用；与 AsmrLocalStore.workDir 保持一致）。 */
    public static Path workRoot(Path base, String workTitle) {
        return base.resolve(sanitizeFileName(workTitle == null || workTitle.isBlank()
                ? "ASMR.ONE 作品"
                : workTitle));
    }

    /** v6 离线索引结构：<base>/<workId>-<清洗标题>/（与 AsmrLocalStore.workDir 一致）。 */
    public static Path workRoot(Path base, long workId, String workTitle) {
        String safe = sanitizeFileName(workTitle == null || workTitle.isBlank()
                ? "ASMR.ONE 作品"
                : workTitle);
        return workId > 0L ? base.resolve(workId + "-" + safe) : base.resolve(safe);
    }

    /** 兜底：把用户输入路径解析成绝对路径（空/非法返回 null）。 */
    public static Path parseDirectory(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Paths.get(text.trim()).toAbsolutePath().normalize();
        } catch (RuntimeException invalid) {
            return null;
        }
    }
    // ------------------------------------------------------------------
    // v12：多下载任务管理器（并发上限 3，超出排队；页面切换不影响；停止时取消并清理临时文件）
    // ------------------------------------------------------------------

    /** 单个下载任务（作品/单文件共用；job 在获取到并发槽位时才创建）。 */
    public static final class Task {
        private final int id;
        private final String label;
        private final long workId;
        private final AsmrWork work;
        private volatile List<FileEntry> files;
        private final Path base;
        private final Path root;
        private final byte[] cover;
        private volatile Job job;
        private volatile boolean running;
        private volatile boolean indexed;

        Task(int id, String label, AsmrWork work, List<FileEntry> files, Path base, Path root,
             byte[] cover) {
            this.id = id;
            this.label = label == null ? "" : label;
            this.work = work;
            this.workId = work == null ? 0L : work.id();
            this.files = files == null ? List.of() : List.copyOf(files);
            this.base = base;
            this.root = root;
            this.cover = cover;
        }

        /** v18：把新文件并入尚未开始的排队任务（同一作品多次提交/单文件点选不再拆成多行）。 */
        synchronized void appendFiles(List<FileEntry> more) {
            if (more == null || more.isEmpty()) {
                return;
            }
            List<FileEntry> merged = new ArrayList<>(files);
            merged.addAll(more);
            files = List.copyOf(merged);
        }

        public int id() { return id; }
        public String label() { return label; }
        public long workId() { return workId; }
        public List<FileEntry> files() { return files; }
        public Job job() { return job; }
        public boolean running() { return running; }
        public boolean queued() { return !running; }
        public boolean finished() { return running && job != null && job.finished(); }
        public boolean failed() { return job != null && job.failed() > 0; }
        public int completed() { return job == null ? 0 : job.completed(); }
        public int total() { return job == null ? files.size() : job.total(); }
        public int failedCount() { return job == null ? 0 : job.failed(); }
        public boolean cancelled() { return job != null && job.cancelled(); }

        /** v18：当前正在并行下载的文件（每项一条文件级进度条）。 */
        public List<FileProgress> activeFiles() {
            Job current = job;
            return current == null ? List.of() : current.activeFiles();
        }

        /** v18：尚未开始下载的文件数（排队文件）。 */
        public int queuedFiles() {
            Job current = job;
            return current == null ? files.size() : current.queuedFiles();
        }

        /** 当前（第一个并行）文件百分比（0..1）；未知返回 0。 */
        public float fileFraction() {
            Job current = job;
            if (current == null) {
                return 0f;
            }
            List<FileProgress> active = current.activeFiles();
            return active.isEmpty() ? 0f : active.get(0).fraction();
        }

        public String currentName() {
            Job current = job;
            return current == null ? "" : current.currentName();
        }

        /** v13.1：当前文件已下载字节 / 总字节（未知时为 -1）/ 可读文本。 */
        public long currentDownloaded() {
            Job current = job;
            return current == null ? 0L : current.currentDownloaded();
        }

        public long currentTotal() {
            Job current = job;
            return current == null ? -1L : current.currentTotal();
        }

        public String bytesText() {
            long done = currentDownloaded();
            long total = currentTotal();
            return humanSize(done) + (total > 0L ? " / " + humanSize(total) : "");
        }

        /** v13.1：当前第几个文件（1 基；完成时=已处理数）。 */
        public int currentIndex() {
            Job current = job;
            if (current == null) {
                return 0;
            }
            int index = current.completed() + (current.finished() ? 0 : 1);
            return Math.min(Math.max(index, 0), Math.max(current.total(), 0));
        }
        public String stateText() {
            Job current = job;
            if (!running || current == null) {
                return "排队中";
            }
            if (current.cancelled()) {
                return "已取消";
            }
            if (!current.finished()) {
                return "下载中 " + current.completed() + "/" + current.total()
                        + (current.failed() > 0 ? "，失败 " + current.failed() : "");
            }
            if (current.failed() > 0) {
                return "部分失败：" + current.failed() + " 个";
            }
            return "已完成";
        }
    }

    /** 全局下载任务管理器（每个插件实例一个；daemon 线程调度）。 */
    public static final class Manager implements AutoCloseable {
        /**
         * v18：同一时刻只放行一个作品（同一作品合并成一张卡片）；
         * 并发数改为「同一作品内并行下载的文件数」，见 {@link #setConcurrency(int)}。
         */
        private static final int MAX_ACTIVE_WORKS = 1;
        private volatile int fileConcurrency = 3;

        private final AsmrService service;
        private final List<Task> tasks = new CopyOnWriteArrayList<>();
        private final ArrayDeque<Task> queue = new ArrayDeque<>();
        private final AtomicInteger sequence = new AtomicInteger();
        private final Thread worker;
        private volatile boolean closed;

        /** v18：并行下载的文件数（1..5；运行中的任务不会被打断，只影响之后启动的任务）。 */
        public void setConcurrency(int value) {
            int applied = Math.max(1, Math.min(5, value));
            if (applied != fileConcurrency) {
                fileConcurrency = applied;
                NativeUiLog.log("download: fileConcurrency=" + applied);
            }
        }

        public Manager(AsmrService service) {
            this.service = service;
            this.worker = new Thread(this::loop, "asmr-one-download-mgr");
            this.worker.setDaemon(true);
            this.worker.start();
            // v16/v18：启动日志（真机排查「并发没生效」时确认并行的文件数）。
            NativeUiLog.log("download: manager ready (fileConcurrency=" + fileConcurrency
                    + ", activeWorks=" + MAX_ACTIVE_WORKS
                    + ", workerAlive=" + worker.isAlive() + ")");
        }

        public boolean isClosed() {
            return closed;
        }

        /** 提交任务；同一作品已有进行中的任务或文件为空时返回 null。 */
        public synchronized Task submit(String label, AsmrWork work, List<FileEntry> files,
                                        Path base, byte[] cover) {
            if (closed || service == null || files == null || files.isEmpty() || base == null) {
                return null;
            }
            long workId = work == null ? 0L : work.id();

            // v18：同一作品已有「未开始」的排队任务时，把新文件并入该任务（卡片保持一条）。
            if (workId > 0L) {
                for (Task existing : tasks) {
                    if (!existing.running && !existing.finished() && existing.workId == workId) {
                        existing.appendFiles(files);
                        NativeUiLog.log("download: merge into queued #" + existing.id
                                + " \"" + existing.label + "\" files=" + existing.files.size());
                        return existing;
                    }
                }
            }

            Path root = workRoot(base, workId, work == null ? "" : work.title());
            Task task = new Task(sequence.incrementAndGet(),
                    label == null || label.isBlank() ? ("任务 #" + (sequence.get())) : label,
                    work, files, base, root, cover);
            tasks.add(task);
            queue.add(task);
            NativeUiLog.log("download: submit #" + task.id + " \"" + task.label + "\" files="
                    + task.files.size() + " (queued=" + queue.size()
                    + ", active=" + activeCount() + ")");
            // v16：提交后立刻尝试放行并发槽位（不用等 300ms 调度轮询；调度线程异常时也能启动）。
            startQueued();
            return task;
        }


        /** v13：某作品当前未结束任务里已包含的文件 key（避免同一文件重复排队）。 */
        public java.util.Set<String> activeKeys(long workId) {
            java.util.Set<String> keys = new java.util.HashSet<>();
            for (Task task : tasks) {
                if (task.finished() || (workId > 0L && task.workId != workId)) {
                    continue;
                }
                for (FileEntry file : task.files) {
                    if (file != null) {
                        keys.add(AsmrLocalStore.fileKey(file));
                    }
                }
            }
            return keys;
        }
        /** 当前任务快照（新任务在前）。 */
        public List<Task> tasks() {
            List<Task> snapshot = new ArrayList<>(tasks);
            snapshot.sort((left, right) -> Integer.compare(right.id, left.id));
            return snapshot;
        }

        public void cancel(Task task) {
            if (task == null) {
                return;
            }
            // v15.1：排队任务尚未创建 Job（job == null），取消时直接从队列与任务表移除，
            // 否则「排队中」卡片的取消按钮点了没反应；运行中任务仍走 Job.cancel()。
            synchronized (this) {
                if (task.job != null) {
                    task.job.cancel();
                } else {
                    queue.remove(task);
                    tasks.remove(task);
                    NativeUiLog.log("download: cancel queued #" + task.id + " \"" + task.label + "\"");
                }
            }
        }

        /** 清除已结束（完成/失败/取消）的任务。 */
        public void clearFinished() {
            tasks.removeIf(Task::finished);
        }

        /** v18：同一作品内并行下载的文件数（供 UI 决定每张卡片画几条文件级进度条）。 */
        public int concurrency() {
            return fileConcurrency;
        }

        public int activeCount() {
            int count = 0;
            for (Task task : tasks) {
                if (task.running && !task.finished()) {
                    count++;
                }
            }
            return count;
        }

        public int queuedCount() {
            synchronized (this) {
                return queue.size();
            }
        }

        public String summary() {
            int active = 0;
            int finished = 0;
            int failed = 0;
            for (Task task : tasks) {
                if (task.finished()) {
                    finished++;
                    if (task.failed()) {
                        failed++;
                    }
                } else if (task.running) {
                    active++;
                }
            }
            int queued = queuedCount();
            StringBuilder text = new StringBuilder();
            text.append("下载任务：").append(active).append(" 进行中")
                    .append(" · ").append(queued).append(" 排队")
                    .append(" · ").append(finished).append(" 已结束");
            if (failed > 0) {
                text.append("（失败 ").append(failed).append("）");
            }
            return text.toString();
        }

        private void loop() {
            while (!closed) {
                try {
                    startQueued();
                    indexFinished();
                    Thread.sleep(300L);
                } catch (InterruptedException interrupted) {
                    return;
                } catch (Throwable ignored) {
                    // 调度失败不影响插件。
                }
            }
        }

        private synchronized void startQueued() {
            int active = activeCount();
            while (active < MAX_ACTIVE_WORKS && !queue.isEmpty() && !closed) {
                Task task = queue.poll();
                if (task == null) {
                    break;
                }
                task.running = true;
                task.job = start(service, task.files, task.root, fileConcurrency);
                active++;
                NativeUiLog.log("download: start #" + task.id + " \"" + task.label
                        + "\" activeWorks=" + active + "/" + MAX_ACTIVE_WORKS
                        + " fileConcurrency=" + fileConcurrency
                        + " files=" + task.files.size() + ", queuedLeft=" + queue.size());
            }
        }

        private void indexFinished() {
            for (Task task : tasks) {
                if (!task.running || task.job == null || !task.job.finished() || task.indexed) {
                    continue;
                }
                task.indexed = true;
                if (task.job.cancelled() || task.work == null) {
                    NativeUiLog.log("download: task #" + task.id + " cancelled");
                    continue;
                }
                NativeUiLog.log("download: task #" + task.id + " finished, saved="
                        + task.job.savedPaths().size() + ", failed=" + task.job.failed());
                // v14：索引写入不阻塞调度线程（每个完成任务在独立 daemon 线程落盘）。
                final Task completedTask = task;
                final java.util.Map<String, Path> saved = task.job.savedPaths();
                Thread indexThread = new Thread(() -> {
                    try {
                        AsmrLocalStore.save(completedTask.base, completedTask.work,
                                completedTask.files, saved, completedTask.cover);
                    } catch (Throwable ignoredFailure) {
                        // 索引写入失败不影响已下载文件。
                    }
                }, "asmr-one-download-index");
                indexThread.setDaemon(true);
                indexThread.start();
            }
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            synchronized (this) {
                queue.clear();
            }
            for (Task task : tasks) {
                if (task.job != null) {
                    try {
                        task.job.cancel();
                    } catch (Throwable ignored) {
                        // 忽略取消异常。
                    }
                }
                cleanupTemp(task.root);
            }
            tasks.clear();
            worker.interrupt();
        }

        private static void cleanupTemp(Path root) {
            if (root == null || !Files.isDirectory(root)) {
                return;
            }
            try (var stream = Files.walk(root, 6)) {
                for (Path path : stream.toList()) {
                    String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
                    if (name.endsWith(".part") || name.endsWith(".download")
                            || name.endsWith(".tmp")) {
                        try {
                            Files.deleteIfExists(path);
                        } catch (Exception ignored) {
                            // 临时文件被占用时留给系统清理。
                        }
                    }
                }
            } catch (Throwable ignored) {
                // 清理失败不影响停止。
            }
        }
    }
}
