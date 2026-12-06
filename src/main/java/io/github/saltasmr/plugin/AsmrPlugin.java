package io.github.saltasmr.plugin;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import com.xuncorp.spw.workshop.api.PluginContext;
import com.xuncorp.spw.workshop.api.PluginPermission;
import com.xuncorp.spw.workshop.api.SpwPlugin;
import com.xuncorp.spw.workshop.api.WorkshopApi;
import com.xuncorp.spw.workshop.api.config.ConfigHelper;
import com.xuncorp.spw.workshop.api.config.ConfigManager;
import com.xuncorp.spw.workshop.api.hook.HookRegistrar;

import io.github.saltasmr.asmr.AsmrApi;
import io.github.saltasmr.asmr.AsmrWorkDetail;
import io.github.saltasmr.host.HostPlayback;
import io.github.saltasmr.lyrics.AsmrLyrics;
import io.github.saltasmr.nativeui.AsmrUiState;
import io.github.saltasmr.nativeui.NativeUi;
import io.github.saltasmr.nativeui.NativeUiLog;
import io.github.saltasmr.nativeui.SubtitleBridge;
import io.github.saltasmr.playback.AsmrPlayback;
import io.github.saltasmr.transport.UpstreamProxy;

/**
 * ASMR.ONE 插件主类（Manifest 的 {@code Plugin-Class}）。
 *
 * <p>职责：</p>
 * <ul>
 *   <li>启停生命周期：构造配置与服务、关闭后台资源；</li>
 *   <li>原生 UI 安装/卸载（v4 起只提供 Salt 内嵌原生页面，不再创建独立 Swing 窗口）；</li>
 *   <li>向宿主配置页暴露静态无参回调（打开页面/登录/诊断）；</li>
 *   <li>所有宿主 API 调用都做 try/catch 降级，绝不把异常抛回宿主。</li>
 * </ul>
 *
 * <p>Hook 由宿主在停用/卸载时兜底清理；本类仍主动卸载，保证反复启停不重复注册。
 * 不给 {@code WorkshopApi.instance} 赋值。</p>
 */
public final class AsmrPlugin extends SpwPlugin {

    private static volatile AsmrPlugin active;

    private volatile boolean stopped = true;
    private volatile AsmrConfig config;
    private volatile AsmrService service;
    private volatile AsmrUiState uiState;
    private volatile NativeUi nativeUi;
    private volatile String nativeUiStatus = "未安装";
    private volatile ConfigManager configManager;
    private volatile Consumer<ConfigHelper> configListener;
    private volatile String lastProxySignature = "";
    /** v6：缓存配置签名（cache.audioMaxMb / cache.memMb），变化时只调限额不重建端口。 */
    private volatile String lastCacheSignature = "";
    /** v6：字幕歌词 Provider（“清理内存缓存”时重新 install 以触发 AsmrLyrics.clearCaches）。 */
    private volatile AsmrLyrics.Provider lyricsProvider;
    /** 原生 UI 延迟安装：宿主启动/权限可能晚于插件 start，按 300ms 重试直到可用。 */
    private static final int MAX_NATIVE_ATTEMPTS = 160;
    private static final long NATIVE_RETRY_MILLIS = 300L;
    private final Object nativeInstallLock = new Object();
    private volatile ScheduledExecutorService nativeScheduler;
    private volatile ScheduledFuture<?> nativeTask;
    private final AtomicInteger nativeAttempts = new AtomicInteger();
    private final AtomicBoolean nativeReadyToast = new AtomicBoolean();
    private final AtomicBoolean nativeFailToast = new AtomicBoolean();
    private volatile boolean startFinished;

    public AsmrPlugin(PluginContext pluginContext) {
        super(pluginContext);
    }

    @Override
    public synchronized void start() {
        if (!stopped) {
            return;
        }
        stopped = false;
        active = this;
        NativeUiLog.section("plugin start (" + NativeUiLog.VERSION + ")");
        startFinished = false;
        nativeAttempts.set(0);
        nativeReadyToast.set(false);
        nativeFailToast.set(false);

        String warning = "";
        try {
            configManager = WorkshopApi.manager().createConfigManager();
            config = AsmrConfig.attach(configManager);
            configListener = helper -> {
                AsmrService current = service;
                if (current != null) {
                    current.reloadSettings();
                }
                String signature = proxySignature();
                if (!signature.equals(lastProxySignature)) {
                    lastProxySignature = signature;
                    if (current != null) {
                        // 代理/域名设置变化后重建 network 客户端与 loopback 传输，
                        // 下一次播放/诊断使用新策略（token 保留，不落盘）。
                        NativeUiLog.log("network: settings changed -> reset playback + client");
                        current.resetPlayback();
                        current.resetClient();
                    }
                }
                String cacheSignature = cacheSignature();
                if (!cacheSignature.equals(lastCacheSignature)) {
                    lastCacheSignature = cacheSignature;
                    // 缓存大小变化：音频缓存调限额（不重建端口），内存缓存裁剪。
                    applyCacheSettings();
                    AsmrService downloadService = service;
                    if (downloadService != null) {
                        try {
                            downloadService.downloadManager().setConcurrency(
                                    config == null ? 3 : config.downloadConcurrency());
                        } catch (Throwable ignored) {
                            // 并发配置应用失败不影响其它设置。
                        }
                    }                }
            };
            configManager.addConfigChangeListener(AsmrConfig.CONFIG_FILE, configListener);
            lastProxySignature = proxySignature();
            lastCacheSignature = cacheSignature();
        } catch (Throwable failure) {
            configManager = null;
            configListener = null;
            config = AsmrConfig.defaults();
            warning = "读取插件配置失败（" + AsmrErrors.describe(failure) + "），已使用默认设置。";
        }

        AsmrConfig effectiveConfig = config == null ? AsmrConfig.defaults() : config;
        try {
            service = new AsmrService(effectiveConfig, this::launchPlayback);
        } catch (Throwable failure) {
            service = null;
            warning = "初始化 ASMR.ONE 服务失败：" + AsmrErrors.describe(failure);
        }
        if (service != null) {
            try {
                service.downloadManager().setConcurrency(effectiveConfig.downloadConcurrency());
            } catch (Throwable failure) {
                NativeUiLog.warn("download: apply concurrency failed", failure);
            }
            // v21：启动时按配置目录初始化历史浏览存储（懒加载数据；limit=0 时不记录）。
            try {
                service.history();
            } catch (Throwable failure) {
                NativeUiLog.warn("history: init failed", failure);
            }
        }
        installServiceHooks(service);        try {
            NativeUiLog.init(configManager);
        } catch (Throwable failure) {
            // 日志初始化失败不影响功能（NativeUiLog 自身也不会抛）。
        }
        NativeUiLog.log("permissions: classTransform=" + classTransformGranted()
                + ", config=" + (configManager == null ? "unavailable" : "ok")
                + ", log=" + NativeUiLog.pathText());
        AsmrService currentService = service;
        NativeUiLog.log("api: " + (currentService == null
                ? "service=null"
                : currentService.extendedCatalogState() + ", " + currentService.v5CatalogState())
                + ", domain=" + (config == null ? "auto" : config.domain()));
        NativeUiLog.log("cache: maxMb=" + (config == null ? AsmrConfig.DEFAULT_CACHE_MB : config.cacheMaxMb())
                + ", dir=" + cacheDirectory()
                + (currentService == null ? "" : ", " + currentService.cacheState()));
        NativeUiLog.log("download: concurrency=" + effectiveConfig.downloadConcurrency()
                + ", dir=" + (config == null ? "" : config.downloadDir()));
        try {
            // 每次启用都清掉上一代留下的手动字幕 UI 状态（后端状态已由 AsmrLyrics.uninstall 清空）。
            SubtitleBridge.reset();
        } catch (Throwable failure) {
            NativeUiLog.warn("subtitle: reset on start failed", failure);
        }
        NativeUiLog.log("subtitle: " + SubtitleBridge.diagnostics());
        if (service == null) {
            NativeUiLog.log("service: initialization failed (" + warning + ")");
        }

        // 原生 UI 优先：Salt 侧边栏图标 + 原生 Compose 页面（v4 起不再提供独立 Swing 窗口）。
        String nativeNote = startNativeUi();
        if (!nativeNote.isEmpty() && warning.isEmpty()) {
            warning = nativeNote;
        }

        String message;
        if (nativeUi != null) {
            message = "ASMR.ONE 已启用：从侧边栏 ASMR.ONE 入口或配置页「打开 ASMR.ONE」进入原生页面。";
        } else {
            message = "ASMR.ONE 已启用（原生界面正在接入）：从侧边栏 ASMR.ONE 入口或配置页「打开 ASMR.ONE」进入。";
        }
        if (!warning.isEmpty()) {
            message = warning + " " + message;
        }
        toast(message, warning.isEmpty()
                ? WorkshopApi.Ui.ToastType.Success
                : WorkshopApi.Ui.ToastType.Warning);
        startFinished = true;
        NativeUiLog.log("plugin start done: nativeStatus=" + nativeUiStatus
                + ", nativeUi=" + (nativeUi != null) + ", log=" + NativeUiLog.pathText());
    }

    @Override
    public synchronized void stop() {
        if (stopped) {
            return;
        }
        stopped = true;
        NativeUiLog.section("plugin stop");
        shutdownNativeInstaller();

        ConfigManager manager = configManager;
        Consumer<ConfigHelper> listener = configListener;
        configManager = null;
        configListener = null;
        if (manager != null && listener != null) {
            try {
                manager.removeConfigChangeListener(listener);
            } catch (Throwable ignored) {
                // 宿主要么已清理监听器，忽略即可。
            }
        }

        // 先卸载原生 UI Hook（恢复宿主页面 lambda、关闭侧边栏 Hook），再关服务。
        NativeUi ui = nativeUi;
        nativeUi = null;
        if (ui != null) {
            try {
                ui.close();
                NativeUiLog.log("native: closed by plugin stop");
            } catch (Throwable ignored) {
                // 停用阶段 Hook 清理失败不阻断停用，宿主也会兜底回收。
            }
        }
        uiState = null;
        nativeUiStatus = "未安装";
        try {
            AsmrLyrics.setDiagnostics(null);
            AsmrLyrics.uninstall();
        } catch (Throwable ignored) {
            // 歌词扩展未注入或已停用时忽略。
        }
        try {
            // 后端 uninstall 已清空手动选择；这里同步清掉原生页面的 UI 内存状态。
            SubtitleBridge.reset();
        } catch (Throwable ignored) {
            // 停用阶段忽略。
        }

        AsmrService current = service;
        service = null;
        if (current != null) {
            try {
                current.close();
            } catch (Throwable ignored) {
                // 关闭失败不阻断停用。
            }
        }

        config = null;
        lastProxySignature = "";
        if (active == this) {
            active = null;
        }
        // v5：停用后写线程快照，用于区分插件线程与宿主自身 SMTC/托盘/AWT 线程。
        NativeUiLog.log("stop: cleanup done, " + NativeUiLog.threadSummary());
        NativeUiLog.snapshotThreads("plugin stop");
        toast("ASMR.ONE 已停用。", WorkshopApi.Ui.ToastType.Warning);
    }

    @Override
    public void delete() {
        toast("ASMR.ONE 插件已删除，相关配置文件由宿主清理。", WorkshopApi.Ui.ToastType.Warning);
    }

    @Override
    public void update() {
        toast("ASMR.ONE 插件已更新，重新启用后生效。", WorkshopApi.Ui.ToastType.Success);
    }

    /** 当前插件实例持有的服务，可能为 null（未启用或初始化失败）。 */
    public AsmrService service() {
        return service;
    }

    // ------------------------------------------------------------------
    // 配置页 on_click 回调（宿主通过反射调用，必须公开、静态、无参）
    // ------------------------------------------------------------------

    /**
     * 打开 ASMR.ONE 原生页面。v4 起没有 Swing 降级窗口：原生不可用时只 toast 说明。
     */
    public static void openWindow() {
        AsmrPlugin plugin = active;
        if (plugin == null || plugin.service == null) {
            toast("ASMR.ONE 插件尚未启用，无法打开页面。", WorkshopApi.Ui.ToastType.Warning);
            return;
        }
        if (!openNativePage(plugin)) {
            toast("原生界面尚未就绪（只提供 Salt 内置页面，已移除独立窗口）。原因见 native-ui.log，"
                    + "稍后点侧边栏图标重试。", WorkshopApi.Ui.ToastType.Warning);
        }
    }

    /** v4 起已移除独立窗口：保留该配置页回调名只为兼容旧配置，行为改为 toast 说明。 */
    public static void openFallbackWindow() {
        toast("已移除独立窗口：ASMR.ONE 只提供 Salt 原生界面，请用侧边栏图标或「打开 ASMR.ONE」按钮。",
                WorkshopApi.Ui.ToastType.Warning);
    }

    /**
     * 打开原生页面并请求弹出“页内登录”浮层；原生不可用时只 toast（没有 Swing 窗口）。
     */
    public static void openLogin() {
        AsmrPlugin plugin = active;
        if (plugin == null || plugin.service == null) {
            toast("ASMR.ONE 插件尚未启用，无法登录。", WorkshopApi.Ui.ToastType.Warning);
            return;
        }
        AsmrUiState state = plugin.uiState;
        if (state != null) {
            state.requestLogin();
        }
        if (!openNativePage(plugin)) {
            toast("原生界面尚未就绪，登录框会在原生页面内弹出；请稍后重试。", WorkshopApi.Ui.ToastType.Warning);
        }
    }

    /**
     * 原生页面导航：导航器未就绪时后台重试约 3 秒；最终失败只 toast（原因写入 native-ui.log）。
     * 不再因为 pageBinding 被其它插件覆盖而拒绝导航。
     */
    private static boolean openNativePage(AsmrPlugin plugin) {
        NativeUi ui = plugin == null ? null : plugin.nativeUi;
        if (ui == null) {
            NativeUiLog.log("openPage: NativeUi not installed yet, cannot navigate");
            return false;
        }
        ui.openPage(() -> {
            plugin.nativeUiStatus = "导航失败";
            NativeUiLog.log("openPage: failed (navigator=" + ui.hasNavigator()
                    + ", renderable=" + ui.renderable() + ", installed=" + ui.installed() + ")");
            toast("Salt 导航器尚未就绪（原因已写入 native-ui.log）。请回 Salt 主界面切换一次页面后，"
                    + "再点侧边栏的 ASMR.ONE 图标。", WorkshopApi.Ui.ToastType.Warning);
        });
        return true;
    }

    /**
     * v7：合并的「检查运行状态」：原生 UI 注入 + 宿主播放接口 + 缓存占用。
     * 结果写 native-ui.log，并只 toast 一次摘要。
     */
    public static void diagnoseStatus() {
        try {
            AsmrPlugin plugin = active;
            if (plugin == null) {
                toast("ASMR.ONE 插件尚未启用。", WorkshopApi.Ui.ToastType.Warning);
                return;
            }
            NativeUi ui = plugin.nativeUi;
            String uiText = ui == null
                    ? "原生UI=未安装（状态=" + plugin.nativeUiStatus + "，已尝试 "
                    + plugin.nativeAttempts.get() + " 次）"
                    : "原生UI=" + ui.diagnostics();
            AsmrService current = plugin.service;
            if (current == null) {
                NativeUiLog.section("diagnose status");
                NativeUiLog.log(uiText);
                NativeUiLog.log("service=null");
                NativeUiLog.snapshotThreads("diagnose-status");
                toast("检查完成：" + uiText + "；service=null",
                        WorkshopApi.Ui.ToastType.Warning);
                return;
            }
            String cacheText = current.cacheStateSummary();
            NativeUiLog.section("diagnose status");
            NativeUiLog.log(uiText);
            NativeUiLog.log("cache: " + cacheText);
            current.diagnosePlaybackAsync().whenComplete((result, failure) -> {
                String hostText;
                WorkshopApi.Ui.ToastType type;
                if (failure != null) {
                    hostText = "宿主播放接口检查失败：" + AsmrErrors.describe(failure);
                    type = WorkshopApi.Ui.ToastType.Error;
                } else {
                    hostText = result == null ? "宿主播放接口状态未知" : result;
                    type = hostText.startsWith("宿主播放接口可用")
                            ? WorkshopApi.Ui.ToastType.Success
                            : WorkshopApi.Ui.ToastType.Error;
                }
                try {
                    NativeUiLog.log("host: " + hostText);
                    NativeUiLog.log("cache: " + cacheText);
                    NativeUiLog.snapshotThreads("diagnose-status");
                } catch (Throwable ignored) {
                    // 日志失败不影响 toast。
                }
                toast("检查完成：" + hostText + " · " + cacheText, type);
            });
        } catch (Throwable failure) {
            toast("检查运行状态失败：" + AsmrErrors.describe(failure),
                    WorkshopApi.Ui.ToastType.Error);
        }
    }
    /** 检查宿主播放接口并 toast 结果。任何异常都转成 toast。 */
    public static void diagnoseHost() {
        try {
            AsmrPlugin plugin = active;
            AsmrService current = plugin == null ? null : plugin.service;
            if (current == null) {
                toast("ASMR.ONE 插件尚未启用，无法检查宿主播放接口。", WorkshopApi.Ui.ToastType.Warning);
                return;
            }
            current.diagnosePlaybackAsync().whenComplete((result, failure) -> {
                if (failure != null) {
                    toast("检查宿主播放接口失败：" + AsmrErrors.describe(failure),
                            WorkshopApi.Ui.ToastType.Error);
                    return;
                }
                String text = result == null ? "宿主播放接口状态未知。" : result;
                toast(text, text.startsWith("宿主播放接口可用")
                        ? WorkshopApi.Ui.ToastType.Success
                        : WorkshopApi.Ui.ToastType.Error);
            });
        } catch (Throwable failure) {
            toast("检查宿主播放接口失败：" + AsmrErrors.describe(failure), WorkshopApi.Ui.ToastType.Error);
        }
    }

    /** v6：清理本地媒体磁盘缓存（配置页「清理缓存」按钮）。 */
    public static void clearCache() {
        try {
            AsmrPlugin plugin = active;
            AsmrService current = plugin == null ? null : plugin.service;
            if (current == null) {
                toast("ASMR.ONE 插件尚未启用，无法清理缓存。", WorkshopApi.Ui.ToastType.Warning);
                return;
            }
            long freed = current.clearCache();
            String message = "已清理缓存"
                    + (freed > 0L ? "（释放 " + formatBytes(freed) + "）" : "（当前没有可清理的数据）");
            NativeUiLog.log("cache: clear -> freed=" + freed + ", " + current.cacheState(true));
            toast(message, WorkshopApi.Ui.ToastType.Success);
        } catch (Throwable failure) {
            toast("清理缓存失败：" + AsmrErrors.describe(failure), WorkshopApi.Ui.ToastType.Error);
        }
    }

    private static String formatBytes(long bytes) {
        if (bytes <= 0L) {
            return "0";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024.0) {
            return String.format(java.util.Locale.ROOT, "%.0fKB", kb);
        }
        double mb = kb / 1024.0;
        if (mb < 1024.0) {
            return String.format(java.util.Locale.ROOT, "%.1fMB", mb);
        }
        return String.format(java.util.Locale.ROOT, "%.2fGB", mb / 1024.0);
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    /**
     * 服务级接线：登录 token 持久化（写宿主 {@code access.token}）与字幕歌词 Provider 注入。
     *
     * <p>两者失败都只 toast 提示，不影响原生 UI 与播放链路；密码/原始 token 不打印。</p>
     */
    private void installServiceHooks(AsmrService target) {
        if (target == null) {
            return;
        }
        target.tokenWriter(token -> {
            ConfigManager manager = configManager;
            if (manager == null) {
                throw new IllegalStateException("插件配置管理器未就绪");
            }
            ConfigHelper helper = manager.getConfig(AsmrConfig.CONFIG_FILE);
            helper.set("access.token", token == null ? "" : token);
            if (!helper.save()) {
                throw new IllegalStateException("保存 access.token 失败");
            }
        });
        try {
            AsmrLyrics.Provider provider = new AsmrLyrics.Provider() {
                @Override
                public AsmrWorkDetail detail(long workId) throws IOException {
                    // v17：优先复用服务端详情短期缓存（弱网/瞬断时歌词仍可用），未命中再走网络。
                    AsmrWorkDetail cached = target.cachedDetail(workId);
                    if (cached != null) {
                        NativeUiLog.log("lyrics: detail cache-hit work=" + workId
                                + " audio=" + cached.audioFiles().size()
                                + " text=" + cached.textFiles().size());
                        return cached;
                    }
                    try {
                        AsmrWorkDetail fresh = target.detail(workId);
                        if (fresh != null) {
                            NativeUiLog.log("lyrics: detail ok work=" + workId
                                    + " audio=" + fresh.audioFiles().size()
                                    + " text=" + fresh.textFiles().size());
                        }
                        return fresh;
                    } catch (IOException failure) {
                        NativeUiLog.log("lyrics: detail unavailable work=" + workId
                                + " cause=" + AsmrErrors.describe(failure));
                        throw failure;
                    } catch (Throwable failure) {
                        NativeUiLog.log("lyrics: detail unavailable work=" + workId
                                + " cause=" + AsmrErrors.describe(failure));
                        throw AsmrErrors.asIOException("加载作品详情", failure);
                    }
                }

                @Override
                public byte[] fetchBytes(String url) throws IOException {
                    try {
                        return target.fetchBytes(url);
                    } catch (IOException failure) {
                        NativeUiLog.log("lyrics: fetch failed cause="
                                + AsmrErrors.describe(failure));
                        throw failure;
                    } catch (Throwable failure) {
                        NativeUiLog.log("lyrics: fetch failed cause="
                                + AsmrErrors.describe(failure));
                        throw AsmrErrors.asIOException("下载资源", failure);
                    }
                }
            };
            lyricsProvider = provider;
            AsmrLyrics.install(provider);
            // 0.2.7 诊断版：歌词链路日志统一走 native-ui.log（前缀 lyrics:），stop 时清除。
            AsmrLyrics.setDiagnostics(message -> NativeUiLog.log("lyrics: " + message));
            NativeUiLog.log("lyrics: diagnostics enabled (provider installed)");
        } catch (Throwable failure) {
            toast("字幕歌词初始化失败：" + AsmrErrors.describe(failure),
                    WorkshopApi.Ui.ToastType.Warning);
        }
    }

    // ------------------------------------------------------------------
    // 原生 UI 安装（带重试 + 落盘诊断）
    // ------------------------------------------------------------------

    /**
     * 原生 UI 启动入口：先同步尝试一次（快路径），失败/权限未就绪时启动后台重试。
     *
     * <p>v4：安装成功的判定是 {@link NativeUi} 构造成功（Hook 已注册），不依赖 pageBinding 是否仍
     * 归本插件所有；首次成功后不再自动关闭/重装（只在插件 stop 或权限撤销时卸载）。</p>
     *
     * @return 需要并入启动 toast 的警告；正常/重试中返回空串（不打扰用户）
     */
    private String startNativeUi() {
        NativeUiLog.section("native install begin");
        AsmrService current = service;
        if (current == null) {
            nativeUiStatus = "服务未就绪";
            NativeUiLog.log("native: skipped, service unavailable");
            return "";
        }
        if (uiState == null) {
            uiState = new AsmrUiState(current);
        }
        boolean installed = attemptNativeInstall(false);
        if (installed) {
            nativeUiStatus = "已安装";
            return "";
        }
        nativeUiStatus = "重试中";
        startNativeRetryLoop();
        return "";
    }

    private boolean classTransformGranted() {
        try {
            return WorkshopApi.manager().isPermissionGranted(PluginPermission.CLASS_TRANSFORM);
        } catch (Throwable failure) {
            return false;
        }
    }

    /**
     * 单次安装尝试。v4 判定成功 = {@link NativeUi} 构造成功（Hook 已注册）；
     * 不再用 {@code available()}（= pageBinding 仍归本插件）作为成功条件——它会被其它插件的
     * 再次包装影响，进而导致“装好了又卸载”的循环。
     */
    private boolean attemptNativeInstall(boolean allowToast) {
        synchronized (nativeInstallLock) {
            if (stopped || service == null) {
                return false;
            }
            if (nativeUi != null) {
                return true;
            }
            if (!classTransformGranted()) {
                nativeUiStatus = "缺少 class-transform 权限";
                if (nativeAttempts.getAndIncrement() % 20 == 0) {
                    NativeUiLog.log("native: waiting for class-transform permission (attempt "
                            + nativeAttempts.get() + ")");
                }
                return false;
            }
            int attempt = nativeAttempts.incrementAndGet();
            NativeUiLog.log("native: install attempt #" + attempt);
            try {
                AsmrUiState state = uiState;
                if (state == null) {
                    state = new AsmrUiState(service);
                    uiState = state;
                }
                NativeUi candidate = NativeUi.install(
                        WorkshopApi.class.getClassLoader(),
                        WorkshopApi.hookRegistrar(),
                        () -> !stopped,
                        state);
                nativeUi = candidate;
                nativeUiStatus = "已安装";
                onNativeInstalled(allowToast);
                return true;
            } catch (Throwable failure) {
                nativeUi = null;
                nativeUiStatus = failure.getClass().getSimpleName();
                if (uiState != null) {
                    uiState.failure(AsmrErrors.describe(failure));
                }
                NativeUiLog.warn("native: attempt #" + attempt + " failed", failure);
                return false;
            }
        }
    }

    /** 首次安装成功：只记录一次 READY 与 toast，之后不再因绑定状态变化做任何卸载/重装。 */
    private void onNativeInstalled(boolean allowToast) {
        if (!nativeReadyToast.compareAndSet(false, true)) {
            return;
        }
        NativeUi ui = nativeUi;
        NativeUiLog.section("native READY");
        NativeUiLog.log("native: installed after " + nativeAttempts.get() + " attempt(s)"
                + (ui == null ? "" : ", renderable=" + ui.renderable() + ", installed=" + ui.installed()
                + ", " + ui.diagnostics()));
        NativeUiLog.log("native: binds stay installed until plugin stop / permission revoke; "
                + "page binding overridden by another plugin is NOT treated as failure");
        AsmrService svc = service;
        if (svc != null) {
            NativeUiLog.log("native: " + svc.cacheStateSummary());
        }
        if (allowToast) {
            toast("ASMR.ONE 原生界面已就绪：点击 Salt 侧边栏的 ASMR.ONE 图标进入。",
                    WorkshopApi.Ui.ToastType.Success);
        }
    }

    private void startNativeRetryLoop() {
        synchronized (nativeInstallLock) {
            if (nativeScheduler != null || stopped) {
                return;
            }
            ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "asmr-one-native-ui");
                thread.setDaemon(true);
                return thread;
            });
            nativeScheduler = scheduler;
            nativeTask = scheduler.scheduleWithFixedDelay(this::nativeInstallTick,
                    NATIVE_RETRY_MILLIS, NATIVE_RETRY_MILLIS, TimeUnit.MILLISECONDS);
            NativeUiLog.log("native: retry loop started (every " + NATIVE_RETRY_MILLIS + "ms, max "
                    + MAX_NATIVE_ATTEMPTS + " attempts)");
        }
    }

    private void nativeInstallTick() {
        try {
            if (stopped) {
                shutdownNativeInstaller();
                return;
            }
            synchronized (nativeInstallLock) {
                NativeUi current = nativeUi;
                if (current != null) {
                    // v4：安装成功后只监控“权限撤销”；绝不因 available()/pageBinding 状态卸载重装。
                    if (!classTransformGranted()) {
                        NativeUiLog.section("native permission revoked");
                        NativeUiLog.log("native: class-transform permission revoked, unloading native UI");
                        nativeUi = null;
                        nativeUiStatus = "权限撤销";
                        try {
                            current.close();
                        } catch (Throwable failure) {
                            NativeUiLog.warn("native: close after permission revoke failed", failure);
                        }
                        shutdownNativeInstaller();
                        toast("class-transform 权限已被撤销，ASMR.ONE 原生界面已卸载。",
                                WorkshopApi.Ui.ToastType.Warning);
                    }
                    return;
                }
                if (nativeAttempts.get() >= MAX_NATIVE_ATTEMPTS) {
                    failNativeInstall();
                    return;
                }
                if (attemptNativeInstall(true)) {
                    shutdownNativeInstaller();
                }
            }
        } catch (Throwable failure) {
            NativeUiLog.warn("native: retry tick failed", failure);
        }
    }

    private void failNativeInstall() {
        shutdownNativeInstaller();
        NativeUiLog.section("native install FAILED");
        NativeUiLog.log("native: giving up after " + nativeAttempts.get() + " attempt(s), status="
                + nativeUiStatus + ", log=" + NativeUiLog.pathText());
        if (nativeFailToast.compareAndSet(false, true)) {
            toast("原生界面未能接入（原因见 native-ui.log）。ASMR.ONE 只提供 Salt 原生界面，"
                    + "请授予 class-transform 权限或重启 Salt 后重试。", WorkshopApi.Ui.ToastType.Warning);
        }
    }

    private void shutdownNativeInstaller() {
        ScheduledFuture<?> task = nativeTask;
        nativeTask = null;
        if (task != null) {
            try {
                task.cancel(false);
            } catch (Throwable ignored) {
                // 调度器可能已关闭。
            }
        }
        ScheduledExecutorService scheduler = nativeScheduler;
        nativeScheduler = null;
        if (scheduler != null) {
            try {
                scheduler.shutdownNow();
            } catch (Throwable ignored) {
                // 已关闭时忽略。
            }
        }
    }

    /** 检查原生 UI 注入状态：toast 结果，并把完整诊断追加写入 native-ui.log。 */
    public static void diagnoseNativeUi() {
        try {
            AsmrPlugin plugin = active;
            if (plugin == null) {
                toast("ASMR.ONE 插件尚未启用。", WorkshopApi.Ui.ToastType.Warning);
                return;
            }
            NativeUi ui = plugin.nativeUi;
            String text;
            if (ui == null) {
                text = "原生 UI 未安装（状态=" + plugin.nativeUiStatus + "，已尝试 "
                        + plugin.nativeAttempts.get() + " 次）";
            } else {
                text = ui.diagnostics();
            }
            String subtitle = SubtitleBridge.diagnostics();
            AsmrService currentService = plugin.service;
            String catalog = currentService == null
                    ? "service=null"
                    : currentService.extendedCatalogState() + ", " + currentService.v5CatalogState()
                            + ", " + currentService.domainState();
            NativeUiLog.section("diagnose button");
            NativeUiLog.log(text);
            NativeUiLog.log("subtitle: " + subtitle);
            NativeUiLog.log("api: " + catalog);
            NativeUiLog.log("cache: " + (currentService == null
                    ? "service=null"
                    : currentService.cacheState(true) + ", mem{" + currentService.cacheStats() + "}"));
            NativeUiLog.log("threads: " + NativeUiLog.threadSummary()
                    + ", asmrWindowLoaded=" + NativeUiLog.classLoaded("io.github.saltasmr.ui.AsmrWindow")
                    + ", swingTimerLoaded=" + NativeUiLog.classLoaded("javax.swing.Timer"));
            NativeUiLog.log("permissions: classTransform=" + plugin.classTransformGranted());
            NativeUiLog.log("log: " + NativeUiLog.pathText());
            NativeUiLog.snapshotThreads("diagnose button");
            toast(text + " | 字幕: " + subtitle + " | API: " + catalog + " | 日志: " + NativeUiLog.pathText(),
                    ui != null && ui.renderable()
                            ? WorkshopApi.Ui.ToastType.Success
                            : WorkshopApi.Ui.ToastType.Warning);
        } catch (Throwable failure) {
            NativeUiLog.warn("diagnoseNativeUi failed", failure);
            toast("检查原生 UI 失败：" + AsmrErrors.describe(failure), WorkshopApi.Ui.ToastType.Error);
        }
    }

    /**
     * 懒连接宿主播放端口：只在真正播放/诊断时调用，且每次失败后下次会重试。
     *
     * <p>回环传输抓上游媒体也需要代理：这里把插件配置解析成 {@link UpstreamProxy} 注入，
     * 与 {@link AsmrService} 给 AsmrApi 的代理策略保持一致。</p>
     *
     * <p>v6（task-16）：优先调用带磁盘音频缓存参数的 5 参 {@code HostPlayback.open(...,
     * cacheDir, cacheLimitBytes)}；旧宿主/未合入时回退 3 参重载（缓存显示“准备中”）。</p>
     */
    private AsmrPlayback launchPlayback() throws Exception {
        BooleanSupplier permission =
                () -> WorkshopApi.manager().isPermissionGranted(PluginPermission.CLASS_TRANSFORM);
        HookRegistrar hooks = WorkshopApi.hookRegistrar();
        UpstreamProxy upstream = resolveUpstreamProxy();
        Path cacheDir = cacheDirectory();
        long cacheLimitBytes = cacheLimitBytes();
        NativeUiLog.log("playback: open with cache dir=" + cacheDir
                + ", limit=" + cacheLimitBytes + " bytes");
        return HostPlayback.open(permission, hooks, upstream, cacheDir, cacheLimitBytes);
    }

    /** 查找 task-16 的带缓存 open 重载（BooleanSupplier, HookRegistrar, UpstreamProxy, Path, long）。 */
    private static Method findCachedPlaybackOpen() {
        try {
            for (Method method : HostPlayback.class.getMethods()) {
                Class<?>[] parameters = method.getParameterTypes();
                if (!method.getName().equals("open") || parameters.length != 5) {
                    continue;
                }
                if (parameters[0] == BooleanSupplier.class
                        && parameters[1] == HookRegistrar.class
                        && parameters[2] == UpstreamProxy.class
                        && parameters[3] == Path.class
                        && parameters[4] == long.class) {
                    return method;
                }
            }
        } catch (RuntimeException ignored) {
            // 反射失败按旧重载处理。
        }
        return null;
    }

    /** 缓存目录：插件配置目录/cache；宿主不可用时回退 %TEMP%/salt-asmr-one/cache。 */
    private Path cacheDirectory() {
        Path dir = null;
        try {
            AsmrConfig current = config;
            if (current != null) {
                dir = current.cacheDir();
            }
        } catch (Throwable ignored) {
            dir = null;
        }
        if (dir == null) {
            try {
                dir = Path.of(System.getProperty("java.io.tmpdir", "."), "salt-asmr-one", "cache");
            } catch (Throwable failure) {
                return null;
            }
        }
        try {
            Files.createDirectories(dir);
        } catch (Throwable ignored) {
            // transport 侧会 lazy create；创建失败自动禁用缓存，不影响播放。
        }
        return dir;
    }

    /** 磁盘缓存上限（字节）；配置 0 = 关闭。clamp 到 task-16 的 8GiB 上限。 */
    private long cacheLimitBytes() {
        AsmrConfig current = config;
        if (current == null) {
            return AsmrConfig.DEFAULT_CACHE_MB * 1024L * 1024L;
        }
        return current.cacheLimitBytes();
    }

    /** 缓存配置签名：cache.maxMb。 */
    private String cacheSignature() {
        AsmrConfig current = config;
        return current == null ? "" : String.valueOf(current.cacheMaxMb());
    }

    /**
     * 缓存配置变化：调用播放端口 setCacheLimit（不重建端口）并裁剪内存封面缓存。
     */
    private void applyCacheSettings() {
        AsmrConfig current = config;
        if (current == null) {
            return;
        }
        long limitBytes = current.cacheLimitBytes();
        AsmrService svc = service;
        if (svc != null) {
            svc.setCacheLimit(limitBytes);
            svc.trimCaches();
        }
        NativeUiLog.log("cache: settings changed -> maxMb=" + current.cacheMaxMb()
                + ", limit=" + limitBytes + " bytes"
                + (svc == null ? "" : ", " + svc.cacheStateSummary()));
    }

    /**
     * 解析 loopback 抓上游媒体使用的代理策略：
     * <ul>
     *   <li>systemProxy=false → 直连；</li>
     *   <li>systemProxy=true 且填了手动代理 → 显式 HTTP 代理；</li>
     *   <li>systemProxy=true 未填手动代理 → 优先使用 AsmrApi 的 Windows 注册表解析结果
     *       （{@code detectSystemProxyHostPort}，经反射兼容尚未提供该方法的版本），
     *       否则回退 {@link UpstreamProxy#system()}。</li>
     * </ul>
     */
    private UpstreamProxy resolveUpstreamProxy() {
        AsmrConfig current = config;
        boolean systemProxy = current != null && current.systemProxy();
        if (!systemProxy) {
            return UpstreamProxy.DIRECT;
        }
        String override = current.proxyOverride();
        if (override != null && !override.isBlank()) {
            try {
                return UpstreamProxy.http(override);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException(
                        "手动代理地址无效（应为 host:port，例如 127.0.0.1:7897）：" + override, invalid);
            }
        }
        String detected = detectSystemProxyHostPort();
        if (detected != null && !detected.isBlank()) {
            try {
                return UpstreamProxy.http(detected);
            } catch (IllegalArgumentException ignored) {
                // 解析结果不可用时回退 JDK 系统代理选择器。
            }
        }
        return UpstreamProxy.system();
    }

    /**
     * 读取 AsmrApi 的 Windows 系统代理解析结果（注册表 {@code ProxyServer}，可能为 null），
     * 失败时回退 {@link UpstreamProxy#system()}。
     */
    private static String detectSystemProxyHostPort() {
        try {
            return AsmrApi.detectSystemProxyHostPort();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 当前网络代理配置的签名，用于在配置变化时判断是否需要重建播放传输。 */
    private String proxySignature() {
        AsmrConfig current = config;
        if (current == null) {
            return "";
        }
        String override = current.proxyOverride();
        // v5：域名策略与代理同属“网络设置”，任一变化都重建 network 客户端。
        return current.systemProxy() + "|" + (override == null ? "" : override)
                + "|domain=" + current.domain();
    }

    private static void toast(String text, WorkshopApi.Ui.ToastType type) {
        try {
            WorkshopApi.ui().toast(text, type);
        } catch (Throwable ignored) {
            // 宿主界面尚未就绪或正在退出时不打扰宿主。
        }
    }
}
