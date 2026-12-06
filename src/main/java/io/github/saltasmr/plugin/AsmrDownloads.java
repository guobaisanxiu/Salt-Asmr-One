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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.swing.JFileChooser;
import javax.swing.SwingUtilities;

/** v6：下载目录选择、文件名清洗、顺序下载任务与系统默认应用打开。 */
public final class AsmrDownloads {

    private static final int MAX_NAME_LENGTH = 160;

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "asmr-one-download");
        thread.setDaemon(true);
        return thread;
    });

    private AsmrDownloads() {
    }

    /** 顺序下载任务：状态全部是 volatile，UI 轮询即可（避免跨线程写 Compose 状态）。 */
    public static final class Job {
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private volatile Thread workerThread;
        private volatile int total;
        private volatile int completed;
        private volatile int failed;
        private volatile boolean finished;
        private volatile String currentName = "";
        private volatile long currentDownloaded;
        private volatile long currentTotal = -1L;
        private final List<String> failedNames = new ArrayList<>();
        /** v6：成功保存的文件（AsmrLocalStore.fileKey → 本地路径），供 work.json 元数据使用。 */
        private final Map<String, Path> savedPaths = new ConcurrentHashMap<>();

        public int total() {
            return total;
        }

        public int completed() {
            return completed;
        }

        public int failed() {
            return failed;
        }

        public boolean finished() {
            return finished;
        }

        public boolean cancelled() {
            return cancelled.get();
        }

        public String currentName() {
            return currentName;
        }

        public long currentDownloaded() {
            return currentDownloaded;
        }

        public long currentTotal() {
            return currentTotal;
        }

        public synchronized List<String> failedNames() {
            return List.copyOf(failedNames);
        }

        /** v6：成功落盘的文件（key → 绝对路径），供离线元数据 work.json 写入。 */
        public Map<String, Path> savedPaths() {
            return Map.copyOf(savedPaths);
        }

        /** 取消：停止后续文件并中断当前连接（AsmrApi 支持 interrupt 取消）。 */
        public void cancel() {
            cancelled.set(true);
            Thread running = workerThread;
            if (running != null) {
                running.interrupt();
            }
        }

        /** 人类可读进度：已下载/总数、失败数、当前文件与百分比。 */
        public String statusText() {
            StringBuilder text = new StringBuilder();
            text.append("下载 ").append(completed).append('/').append(total);
            if (failed > 0) {
                text.append("，失败 ").append(failed);
            }
            if (currentName != null && !currentName.isBlank() && !finished) {
                text.append(" · ").append(currentName);
                if (currentTotal > 0L) {
                    text.append(" (").append(currentDownloaded * 100L / currentTotal).append("%)");
                }
            }
            if (finished) {
                text.append(cancelled() ? " · 已取消" : " · 完成");
            }
            return text.toString();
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
     * 后台顺序下载一组文件（daemon 线程，可取消）。
     *
     * @param service 下载能力提供者
     * @param files   待下载文件（含 folder/title/downloadUrl）
     * @param root    目标根目录
     */
    public static Job start(AsmrService service, List<FileEntry> files, Path root) {
        Job job = new Job();
        if (service == null || files == null || root == null) {
            job.finished = true;
            return job;
        }
        job.total = files.size();
        Thread downloadThread = new Thread(() -> {
            try {
                for (int index = 0; index < files.size(); index++) {
                    if (job.cancelled()) {
                        break;
                    }
                    FileEntry file = files.get(index);
                    String url = service.downloadUrlOf(file);
                    String display = file == null ? "" : file.title();
                    job.currentName = display;
                    job.currentDownloaded = 0L;
                    job.currentTotal = -1L;
                    if (url == null || url.isBlank()) {
                        recordFailure(job, display);
                        job.completed = index + 1;
                        continue;
                    }
                    Path target = resolveTarget(root, file);
                    try {
                        service.downloadTo(url, target, (downloaded, total) -> {
                            if (job.cancelled()) {
                                throw new CancellationException("下载已取消");
                            }
                            job.currentDownloaded = downloaded;
                            job.currentTotal = total;
                        });
                        job.completed = index + 1;
                        job.savedPaths.put(AsmrLocalStore.fileKey(file), target.toAbsolutePath());
                    } catch (CancellationException cancelled) {
                        break;
                    } catch (Throwable failure) {
                        recordFailure(job, display);
                        job.completed = index + 1;
                    }
                }
            } finally {
                job.finished = true;
                job.currentName = "";
            }
        }, "asmr-one-download-" + System.nanoTime());
        downloadThread.setDaemon(true);
        job.workerThread = downloadThread;
        downloadThread.start();
        return job;
    }
    private static void recordFailure(Job job, String name) {
        job.failed++;
        synchronized (job) {
            if (job.failedNames.size() < 8) {
                job.failedNames.add(name);
            }
        }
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
        private final List<FileEntry> files;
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

        /** 当前文件百分比（0..1）；未知返回 0。 */
        public float fileFraction() {
            Job current = job;
            if (current == null || current.currentTotal() <= 0L) {
                return 0f;
            }
            return (float) ((double) current.currentDownloaded()
                    / (double) current.currentTotal());
        }

        public String currentName() { return job == null ? "" : job.currentName(); }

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
        private volatile int maxActive = 3;

        private final AsmrService service;
        private final List<Task> tasks = new CopyOnWriteArrayList<>();
        private final ArrayDeque<Task> queue = new ArrayDeque<>();
        private final AtomicInteger sequence = new AtomicInteger();
        private final Thread worker;
        private volatile boolean closed;

        /** v12：并发上限（1..5；已运行任务不中断，只影响排队放行）。 */
        public void setConcurrency(int value) {
            int applied = Math.max(1, Math.min(5, value));
            if (applied != maxActive) {
                maxActive = applied;
                NativeUiLog.log("download: concurrency=" + applied);
            }
        }

        public Manager(AsmrService service) {
            this.service = service;
            this.worker = new Thread(this::loop, "asmr-one-download-mgr");
            this.worker.setDaemon(true);
            this.worker.start();
            // v16：启动日志（真机排查“并发没生效”时确认 maxActive）。
            NativeUiLog.log("download: manager ready (maxActive=" + maxActive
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

        /** v15：当前并发上限（供 UI 限制并行进度条数量）。 */
        public int concurrency() {
            return maxActive;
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
            while (active < maxActive && !queue.isEmpty() && !closed) {
                Task task = queue.poll();
                if (task == null) {
                    break;
                }
                task.running = true;
                task.job = start(service, task.files, task.root);
                active++;
                NativeUiLog.log("download: start #" + task.id + " \"" + task.label
                        + "\" slot=" + active + "/" + maxActive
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
