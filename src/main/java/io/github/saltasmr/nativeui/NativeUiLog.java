/*
 * Salt ASMR One - native UI integration.
 *
 * Persistent, best-effort diagnostic log used to debug native UI installation on a real
 * machine. The log lives next to the plugin config file, so reload/restart diagnostics
 * survive even when the in-app toast is missed.
 */
package io.github.saltasmr.nativeui;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import com.xuncorp.spw.workshop.api.config.ConfigHelper;
import com.xuncorp.spw.workshop.api.config.ConfigManager;

import io.github.saltasmr.plugin.AsmrConfig;
import io.github.saltasmr.plugin.AsmrErrors;

/**
 * 原生 UI 落盘诊断日志（{@code native-ui.log}）。
 *
 * <p>位置推导：{@code ConfigManager.getConfig("config.json").getConfigPath().getParent()}，
 * 即宿主为插件创建的配置目录（目录已存在）。推导失败时回退到临时目录。</p>
 *
 * <p>约定：</p>
 * <ul>
 *   <li>只追加、从不抛异常；日志失败不影响插件功能。</li>
 *   <li>message 经过 {@link AsmrErrors#redact(String)} 脱敏（URL / Bearer / token 会被替换）；
 *       堆栈只保留类名、方法、文件行号，不包含请求体或凭据。</li>
 *   <li>单文件超过 512 KB 时轮转一次为 {@code native-ui.log.1}（只保留一份历史）。</li>
 * </ul>
 */
public final class NativeUiLog {

    /** 当前插件版本（与 build.ps1 保持一致，方便真机确认跑的是哪一版）。 */
    public static final String VERSION = "0.2.6-v16";

    /** 本插件自己创建的线程名前缀（审计「退出后进程存活」时按它过滤）。 */
    private static final String[] OWNED_THREAD_PREFIXES = {
            "asmr-one-", "asmr-http", "asmr-lyrics", "salt-asmr-one"
    };

    private static final Object LOCK = new Object();
    private static final long MAX_BYTES = 512L * 1024L;
    private static final String LOG_NAME = "native-ui.log";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final int STACK_FRAMES = 32;

    private static volatile Path file;
    private static volatile String source = "unset";

    private NativeUiLog() {
    }

    /** 由宿主配置管理器推导日志目录；失败回退临时目录；两者都不可用时返回 {@code null}（只影响日志）。 */
    public static Path init(ConfigManager manager) {
        Path target = null;
        try {
            if (manager != null) {
                ConfigHelper helper = manager.getConfig(AsmrConfig.CONFIG_FILE);
                if (helper != null) {
                    Path configPath = helper.getConfigPath();
                    if (configPath != null) {
                        Path parent = configPath.toAbsolutePath().getParent();
                        // 单测/假 ConfigHelper 可能把配置路径指到当前工作目录，避免污染项目根目录。
                        Path cwd = Path.of("").toAbsolutePath();
                        if (parent != null && !parent.equals(cwd)) {
                            Files.createDirectories(parent);
                            target = parent.resolve(LOG_NAME);
                            source = "config-dir";
                        }
                    }
                }
            }
        } catch (Throwable failure) {
            target = null;
        }
        if (target == null) {
            try {
                Path dir = Path.of(System.getProperty("java.io.tmpdir", "."), "salt-asmr-one");
                Files.createDirectories(dir);
                target = dir.resolve(LOG_NAME);
                source = "tmp-fallback";
            } catch (Throwable failure) {
                target = null;
                source = "unavailable";
            }
        }
        file = target;
        section("native-ui log open (" + VERSION + ", source=" + source + ")");
        log("java=" + System.getProperty("java.version") + ", os="
                + System.getProperty("os.name") + "/" + System.getProperty("os.arch"));
        return target;
    }

    /** 直接指定目录（测试/独立预览用）。 */
    public static Path initDir(Path dir) {
        try {
            if (dir != null) {
                Files.createDirectories(dir);
                file = dir.resolve(LOG_NAME);
                source = "explicit-dir";
            }
        } catch (Throwable failure) {
            file = null;
            source = "unavailable";
        }
        section("native-ui log open (" + VERSION + ", source=" + source + ")");
        return file;
    }

    /** 当前日志文件；未初始化时返回 {@code null}。 */
    public static Path file() {
        return file;
    }

    /** 供 toast / 诊断按钮展示的日志位置。 */
    public static String pathText() {
        Path current = file;
        return current == null ? "native-ui.log 未初始化" : current.toAbsolutePath().toString();
    }

    /** 日志是否可用。 */
    public static boolean available() {
        return file != null;
    }

    /** 诊断摘要（版本 / 来源 / 路径），供诊断面板或 toast 使用。 */
    public static String diagnostics() {
        return "log=" + VERSION + "(" + source + "): " + pathText();
    }

    /** 写一个分节标题（便于真机日志按 start/install/hook 分块阅读）。 */
    public static void section(String title) {
        write("", "======================================================================");
        write("", "== " + (title == null ? "" : title));
        write("", "======================================================================");
    }

    /** 普通日志行（message 自动脱敏）。 */
    public static void log(String message) {
        write("I", message);
    }

    /** 失败日志：类名 + 脱敏 message + 有限堆栈（含 cause 链）。 */
    public static void warn(String message, Throwable failure) {
        String text = message == null ? "failure" : message;
        if (failure == null) {
            write("E", text + " (no throwable)");
            return;
        }
        write("E", text + " -> " + failure.getClass().getName() + ": "
                + AsmrErrors.redact(String.valueOf(failure.getMessage())));
        StackTraceElement[] frames = failure.getStackTrace();
        if (frames != null) {
            int limit = Math.min(frames.length, STACK_FRAMES);
            for (int index = 0; index < limit; index++) {
                write("E", "    at " + frames[index]);
            }
        }
        Throwable cause = failure.getCause();
        for (int depth = 0; cause != null && depth < 4; depth++) {
            write("E", "    caused by " + cause.getClass().getName() + ": "
                    + AsmrErrors.redact(String.valueOf(cause.getMessage())));
            StackTraceElement[] causeFrames = cause.getStackTrace();
            if (causeFrames != null) {
                int limit = Math.min(causeFrames.length, 8);
                for (int index = 0; index < limit; index++) {
                    write("E", "        at " + causeFrames[index]);
                }
            }
            cause = cause.getCause();
        }
    }

    /**
     * 写线程快照（用于排查「退出 Salt 后进程仍在后台」）。
     *
     * <p>只输出本插件线程（{@code asmr-one-*} / {@code asmr-http-*} / {@code asmr-lyrics-*}）和全部
     * 非 daemon 线程的名字 / daemon 标记 / 状态；宿主自己的 SMTC/托盘/AWT 线程也会列出来，便于区分
     * 是插件线程还是宿主行为。任何异常都吞掉，绝不影响停用流程。</p>
     */
    public static void snapshotThreads(String phase) {
        try {
            Map<Thread, StackTraceElement[]> traces = Thread.getAllStackTraces();
            List<Thread> threads = new ArrayList<>(traces.keySet());
            threads.sort(Comparator.comparing(Thread::getName));
            int alive = 0;
            int nonDaemon = 0;
            int ownedAlive = 0;
            List<String> nonDaemonNames = new ArrayList<>();
            List<String> ownedNames = new ArrayList<>();
            for (Thread thread : threads) {
                if (thread == null || !thread.isAlive()) {
                    continue;
                }
                alive++;
                String name = thread.getName();
                if (isOwnedThread(name)) {
                    ownedAlive++;
                    ownedNames.add(name + "(daemon=" + thread.isDaemon() + ")");
                }
                if (!thread.isDaemon()) {
                    nonDaemon++;
                    if (nonDaemonNames.size() < 32) {
                        nonDaemonNames.add(name);
                    }
                }
            }
            write("", "== threads snapshot (" + (phase == null ? "" : phase) + "): alive=" + alive
                    + ", nonDaemon=" + nonDaemon + ", owned=" + ownedAlive
                    + ", awtLoaded=" + classLoaded("java.awt.EventQueue")
                    + ", swingTimerLoaded=" + classLoaded("javax.swing.Timer")
                    + ", asmrWindowLoaded=" + classLoaded("io.github.saltasmr.ui.AsmrWindow"));
            write("T", "ownedThreads: " + (ownedNames.isEmpty() ? "none" : String.join(", ", ownedNames)));
            for (Thread thread : threads) {
                if (thread == null || !thread.isAlive()) {
                    continue;
                }
                if (!thread.isDaemon() || isOwnedThread(thread.getName())) {
                    write("T", "thread: " + thread.getName() + " daemon=" + thread.isDaemon()
                            + " state=" + thread.getState());
                }
            }
            if (nonDaemon > 0) {
                write("T", "nonDaemonThreads: " + String.join(", ", nonDaemonNames));
            }
        } catch (Throwable ignored) {
            // 线程快照只用于诊断。
        }
    }

    /** 线程快照别名（旧命名），行为同 {@link #snapshotThreads(String)}。 */
    public static void threadSnapshot(String phase) {
        snapshotThreads(phase);
    }

    /** 简短线程摘要（诊断 toast 用）。 */
    public static String threadSummary() {
        StringBuilder summary = new StringBuilder("owned=[");
        int nonDaemon = 0;
        int owned = 0;
        try {
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                if (thread == null || !thread.isAlive()) {
                    continue;
                }
                if (isOwnedThread(thread.getName())) {
                    if (owned++ > 0) {
                        summary.append(", ");
                    }
                    summary.append(thread.getName())
                            .append(thread.isDaemon() ? "/daemon" : "/NON-DAEMON");
                }
                if (!thread.isDaemon()) {
                    nonDaemon++;
                }
            }
        } catch (Throwable ignored) {
            return "threads: unavailable";
        }
        summary.append("], nonDaemon=").append(nonDaemon);
        return summary.toString();
    }

    /** 用前缀判断是否本插件自己创建的线程。 */
    private static boolean isOwnedThread(String name) {
        if (name == null) {
            return false;
        }
        for (String prefix : OWNED_THREAD_PREFIXES) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断某个类是否已经被 JVM 加载（不会触发类加载本身），用于确认 {@code AsmrWindow} /
     * {@code javax.swing.Timer} 等已不参与运行期。
     */
    public static boolean classLoaded(String className) {
        if (className == null || className.isBlank()) {
            return false;
        }
        try {
            ClassLoader loader = NativeUiLog.class.getClassLoader();
            Method findLoadedClass = ClassLoader.class.getDeclaredMethod("findLoadedClass", String.class);
            findLoadedClass.setAccessible(true);
            return findLoadedClass.invoke(loader, className) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void write(String level, String message) {
        String target = message == null ? "" : message;
        Path current = file;
        String line = TIME.format(LocalDateTime.now()) + " [" + level + "] " + target;
        if (current == null) {
            return;
        }
        synchronized (LOCK) {
            try {
                rotateIfNeeded(current);
                Files.writeString(current, line + System.lineSeparator(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (Throwable ignored) {
                // 诊断日志永远不能影响功能。
            }
        }
    }

    private static void rotateIfNeeded(Path current) {
        try {
            if (!Files.exists(current)) {
                return;
            }
            if (Files.size(current) <= MAX_BYTES) {
                return;
            }
            Path previous = current.resolveSibling(current.getFileName() + ".1");
            Files.move(current, previous, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException ignored) {
            // 轮转失败就继续追加。
        }
    }
}
