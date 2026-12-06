/*
 * Salt ASMR One - native UI integration.
 *
 * Ported and simplified from Salt Extend Online (https://github.com/YGHFv/Salt-Extend-Online),
 * Copyright (C) Salt Extend Online contributors, GNU GPL v3.0.
 * Rewritten for Salt ASMR One: page lambda binding, titlebar icon, native sidebar row,
 * host theme palette and route construction only.
 */
package io.github.saltasmr.nativeui;

import androidx.compose.runtime.Composer;
import androidx.compose.runtime.CompositionLocal;
import androidx.compose.runtime.ProvidableCompositionLocal;
import androidx.compose.ui.Modifier;
import androidx.compose.ui.graphics.ImageBitmap;
import androidx.compose.ui.graphics.Shape;
import androidx.compose.ui.text.TextStyle;
import com.xuncorp.spw.workshop.api.hook.HookRegistrar;
import com.xuncorp.spw.workshop.api.WorkshopApi;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import kotlin.Unit;
import kotlin.jvm.functions.Function0;
import kotlin.jvm.functions.Function1;
import kotlin.jvm.functions.Function3;

/**
 * 原生 UI 门面：把 ASMR.ONE 页面挂到 Salt 导航上，并在标题栏/侧边栏放一个图标入口。
 *
 * <p>全部宿主入口都用反射或编译期宿主 classpath 调用，异常一律转成可读的中文原因；
 * 宿主界面（class 归档）不匹配时 {@link #verify(ClassLoader)} 会直接失败，由插件回退 Swing。</p>
 *
 * <p>本类不启动第二个 Compose 运行时、不注册全局快捷键、不请求网络。</p>
 */
public final class NativeUi implements AutoCloseable {

    /** 插件 ID（与 manifest 的 Plugin-Id 一致）。 */
    public static final String PLUGIN_ID = "io.github.saltasmr.asmrone";
    /** 插件原生页面路由 ID：不会和宿主自己的插件配置页（裸插件 ID）冲突。 */
    public static final String ROUTE_ID = PLUGIN_ID + "/native/asmr";
    /** 宿主用于插件页面的路由类。 */
    public static final String MOD_ROUTE = "com.xuncorp.voxzen.ui.navigation.ScreenRoute$ModConfigContent";
    /** 宿主侧边栏条目包装类。 */
    public static final String ROUTE_ITEM = "androidx.compose.ui.\u02ad$\u052a";
    /** 宿主侧边栏渲染函数所属类。 */
    public static final String SIDEBAR = "androidx.compose.ui.\u09dd";
    /** 宿主侧边栏条目 lambda 类（Hook 调用点）。 */
    public static final String SIDEBAR_CALL = SIDEBAR + "$\u052f";
    /** 原生 UI 指纹文件（1.20.0 Windows/Steam）。 */
    public static final String PROFILE_RESOURCE = "/host-profiles/windows-steam-1.20.0-ui.properties";

    /** 宿主 SaltTheme 的只读调色板/字体/形状快照，供 Kotlin 页面使用。 */
    public record Palette(TextStyle main, TextStyle sub, long text, long secondary, long background,
                          long pageBackground, long accent, long onAccent, Shape shape, float padding) {
    }

    /** 已解码的封面位图；{@code owner} 必须与 Compose ImageBitmap 同生命周期。 */
    public record Thumbnail(ImageBitmap bitmap, org.jetbrains.skia.Bitmap owner) implements AutoCloseable {
        @Override
        public void close() {
            owner.close();
        }
    }

    private final ClassLoader host;
    private final HookRegistrar hooks;
    private final BooleanSupplier permitted;
    private final AsmrUiState state;
    private final SidebarBridge sidebar;
    private final PageContentBinding pageBinding;
    private final Constructor<?> routeConstructor;
    private final Method routeGetter;
    private final Method pluginIdGetter;
    private final Method localNavigator;
    private final Method navigateMethod;
    private final Method backStackMethod;
    private final Method nativeRow;
    private final Method textMethod;
    private final Method canvasMethod;
    private final Method colorsMethod;
    private final Method stylesMethod;
    private final Method shapesMethod;
    private final Method dimensMethod;
    private final Object theme;
    private final Object musicLibrary;
    private final Object route;
    private final ProvidableCompositionLocal<Object> styleLocal;

    private volatile Object navigator;
    private volatile boolean closed;
    private volatile String failure = "none";
    private final ConcurrentHashMap<String, AtomicInteger> renderCounters = new ConcurrentHashMap<>();
    private volatile int openAttempts;
    /** 导航重试定时器：v5 起改成自建 daemon 线程池（不再用 javax.swing.Timer），回调再切 EDT。 */
    private volatile ScheduledExecutorService retryExecutor;
    /** v6：封面解码位图缓存（按 cache.maxMb 的 60% 预算，LRU 淘汰时关闭 skiko owner）。 */
    private final NativeUiCache imageCache = new NativeUiCache("cover-bitmap", 38L * 1024L * 1024L,
            value -> {
                if (value instanceof Thumbnail thumbnail) {
                    thumbnail.close();
                }
            });

    public NativeUi(ClassLoader host, HookRegistrar hooks, BooleanSupplier permitted, AsmrUiState state)
            throws Exception {
        this.host = host;
        this.hooks = hooks;
        this.permitted = permitted;
        this.state = state;
        NativeUiLog.section("NativeUi install (" + NativeUiLog.VERSION + ")");
        NativeUiLog.log("install: begin, hostLoader=" + host + ", log=" + NativeUiLog.pathText());
        try {
            verify(host);
            NativeUiLog.log("install: verify OK (21 fingerprints + signatures)");
        } catch (Throwable error) {
            NativeUiLog.warn("install: verify FAILED", error);
            throw error;
        }

        Class<?> item = type(host, ROUTE_ITEM);
        Class<?> modRoute = type(host, MOD_ROUTE);
        Class<?> screenRoute = type(host, "com.xuncorp.voxzen.ui.navigation.ScreenRoute");
        Class<?> navigatorClass = type(host, "com.xuncorp.voxzen.ui.navigation.Navigator");
        this.routeGetter = item.getMethod("\u0528");
        this.pluginIdGetter = modRoute.getMethod("getPluginId");
        this.routeConstructor = modRoute.getConstructor(String.class);
        this.musicLibrary = type(host, "com.xuncorp.voxzen.ui.navigation.ScreenRoute$MusicLibrary")
                .getField("INSTANCE").get(null);
        this.localNavigator = type(host, "com.xuncorp.voxzen.ui.navigation.AppNavigationKt")
                .getMethod("getLocalNavigator");
        this.navigateMethod = navigatorClass.getMethod("navigate", screenRoute);
        this.backStackMethod = navigatorClass.getMethod("getNavBackStack");

        Class<?> style = type(host, "androidx.compose.ui.\u060b");
        this.nativeRow = Arrays.stream(style.getMethods())
                .filter(method -> method.getName().equals("\u037f") && method.getParameterCount() == 11)
                .findFirst().orElseThrow(() -> new NoSuchMethodException("缺少 Salt 原生行组件"));
        this.styleLocal = (ProvidableCompositionLocal<Object>) style.getMethod("\u037f").invoke(null);
        this.textMethod = type(host, "androidx.compose.foundation.text.BasicTextKt").getMethod(
                "BasicText-4YKlhWE", String.class, Modifier.class, TextStyle.class, Function1.class,
                int.class, boolean.class, int.class, int.class, Composer.class, int.class, int.class);
        this.canvasMethod = type(host, "androidx.compose.foundation.CanvasKt").getMethod(
                "Canvas", Modifier.class, Function1.class, Composer.class, int.class);

        Class<?> themeType = type(host, "com.moriafly.salt.ui.SaltTheme");
        this.theme = themeType.getField("INSTANCE").get(null);
        this.colorsMethod = themeType.getMethod("getColors", Composer.class, int.class);
        this.stylesMethod = themeType.getMethod("getTextStyles", Composer.class, int.class);
        this.shapesMethod = themeType.getMethod("getShapes", Composer.class, int.class);
        this.dimensMethod = themeType.getMethod("getDimens", Composer.class, int.class);
        validatePalette();

        this.route = routeConstructor.newInstance(ROUTE_ID);
        NativeUiLog.log("install: route constructed id=" + ROUTE_ID);
        Class<?> content = Class.forName("io.github.saltasmr.nativeui.AsmrNativeContent", true,
                getClass().getClassLoader());
        Method provider = content.getMethod("provider", NativeUi.class, Object.class);
        this.pageBinding = new PageContentBinding(host, original -> invokeStatic(provider, this, original),
                this::canBindPage);
        this.sidebar = new SidebarBridge(host);
        try {
            sidebar.install(hooks, this);
            pageBinding.install();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            NativeUiLog.warn("install: sidebar/pageBinding failed", error);
            close();
            throw error;
        }
        if (state != null) {
            state.attach(this);
        }
        NativeUiLog.log("install: prepared sidebar={" + sidebar.diagnostics() + "}, page={"
                + pageBinding.stateText() + "}");
    }

    /** 门面工厂：与构造等价，便于插件主类用一行 try/catch 处理降级。 */
    public static NativeUi install(ClassLoader host, HookRegistrar hooks, BooleanSupplier permitted,
                                   AsmrUiState state) throws Exception {
        return new NativeUi(host, hooks, permitted, state);
    }

    private static Class<?> type(ClassLoader loader, String name) throws ClassNotFoundException {
        return Class.forName(name, false, loader);
    }

    /**
     * 校验宿主原生 UI ABI（只读、不初始化宿主类、不启动宿主界面）。
     *
     * @throws IOException 任一指纹或签名不匹配时抛出可读原因
     */
    public static void verify(ClassLoader host) throws IOException {
        if (host == null) {
            throw new IOException("缺少宿主 ClassLoader");
        }
        NativeUiLog.log("verify: begin");
        Properties pins = new Properties();
        try (InputStream input = NativeUi.class.getResourceAsStream(PROFILE_RESOURCE)) {
            if (input == null) {
                throw new IOException("缺少原生 UI 指纹文件 " + PROFILE_RESOURCE);
            }
            pins.load(input);
        }
        if (pins.size() != 21) {
            throw new IOException("原生 UI 指纹不完整：" + pins.size() + "/21");
        }
        for (String name : pins.stringPropertyNames()) {
            try {
                type(host, name);
            } catch (ClassNotFoundException | LinkageError error) {
                throw new IOException("宿主缺少原生 UI 类 " + esc(name), error);
            }
        }
        try {
            Class<?> singleton = type(host,
                    "com.xuncorp.voxzen.ui.navigation.ComposableSingletons$AppNavigation_desktopKt");
            Method getter = singleton.getMethod(PageContentBinding.GETTER);
            if (!Function3.class.isAssignableFrom(getter.getReturnType())) {
                throw new IOException("宿主页面 lambda 不是 Function3");
            }
            Class<?> lambda = type(host, PageContentBinding.LAMBDA);
            lambda.getDeclaredField("_block");
            lambda.getMethod("update", Object.class);

            Class<?> item = type(host, ROUTE_ITEM);
            item.getMethod("\u0528");
            Class<?> modRoute = type(host, MOD_ROUTE);
            modRoute.getConstructor(String.class);
            modRoute.getMethod("getPluginId");

            Class<?> navigator = type(host, "com.xuncorp.voxzen.ui.navigation.Navigator");
            Class<?> screenRoute = type(host, "com.xuncorp.voxzen.ui.navigation.ScreenRoute");
            navigator.getMethod("navigate", screenRoute);
            navigator.getMethod("back");
            navigator.getMethod("getNavBackStack");
            type(host, "com.xuncorp.voxzen.ui.navigation.AppNavigationKt").getMethod("getLocalNavigator");

            Class<?> caption = type(host, SidebarBridge.CAPTION);
            caption.getMethod("\u037f", Function0.class, String.class, Modifier.class, boolean.class,
                    String.class, float.class, Function3.class, Composer.class, int.class, int.class);
            type(host, SidebarBridge.TOGGLE);
            type(host, SidebarBridge.WINDOW);
            type(host, SidebarBridge.TITLEBAR).getMethod("\u037f", type(host, SidebarBridge.TITLE_PARAMETERS.get(0)),
                    type(host, SidebarBridge.TITLE_PARAMETERS.get(1)),
                    type(host, SidebarBridge.TITLE_PARAMETERS.get(2)), Modifier.class, Composer.class,
                    int.class, int.class);
            Class<?> metrics = type(host, "androidx.compose.ui.\u021a");
            metrics.getMethod("\u052a");
            metrics.getMethod("\u0529");
            metrics.getMethod("\u037f");
            type(host, SIDEBAR).getMethod("\u037f", item, Composer.class, int.class);

            Class<?> theme = type(host, "com.moriafly.salt.ui.SaltTheme");
            Class<?> colors = theme.getMethod("getColors", Composer.class, int.class).getReturnType();
            Class<?> styles = theme.getMethod("getTextStyles", Composer.class, int.class).getReturnType();
            Class<?> shapes = theme.getMethod("getShapes", Composer.class, int.class).getReturnType();
            Class<?> dimens = theme.getMethod("getDimens", Composer.class, int.class).getReturnType();
            for (String name : List.of("getHighlight-0d7_KjU", "getText-0d7_KjU", "getSubText-0d7_KjU",
                    "getBackground-0d7_KjU", "getSubBackground-0d7_KjU")) {
                if (colors.getMethod(name).getReturnType() != long.class) {
                    throw new IOException("宿主主题颜色签名变化：" + name);
                }
            }
            if (styles.getMethod("getMain").getReturnType() != TextStyle.class
                    || styles.getMethod("getSub").getReturnType() != TextStyle.class
                    || shapes.getMethod("getMedium").getReturnType() != Shape.class
                    || dimens.getMethod("getPadding-D9Ej5fM").getReturnType() != float.class) {
                throw new IOException("宿主主题字体/形状/间距签名变化");
            }
            Class<?> rowOwner = type(host, "androidx.compose.ui.\u060b");
            Arrays.stream(rowOwner.getMethods())
                    .filter(method -> method.getName().equals("\u037f") && method.getParameterCount() == 11)
                    .findFirst().orElseThrow(() -> new IOException("缺少 Salt 原生行组件"));
            type(host, "androidx.compose.foundation.CanvasKt")
                    .getMethod("Canvas", Modifier.class, Function1.class, Composer.class, int.class);
            type(host, "androidx.compose.foundation.text.BasicTextKt").getMethod("BasicText-4YKlhWE",
                    String.class, Modifier.class, TextStyle.class, Function1.class, int.class, boolean.class,
                    int.class, int.class, Composer.class, int.class, int.class);
            NativeUiLog.log("verify: OK");
        } catch (ReflectiveOperationException | LinkageError | RuntimeException error) {
            NativeUiLog.warn("verify: FAILED", error);
            throw new IOException("宿主原生 UI 签名不匹配：" + describe(error), error);
        }
    }

    // ------------------------------------------------------------------
    // 生命周期 / 状态
    // ------------------------------------------------------------------

    /**
     * 页面绑定安装前的生命周期判断。
     *
     * <p>不能用 {@link #available()}：它依赖 {@code pageBinding.isInstalled()}，会在安装时形成
     * "未安装 → active=false → 跳过安装" 的循环（v2 真机即因此从未绑定页面）。这里只判断插件是否
     * 仍启用且权限仍在。</p>
     */
    private boolean canBindPage() {
        if (closed) {
            return false;
        }
        try {
            return permitted.getAsBoolean();
        } catch (RuntimeException failure) {
            return false;
        }
    }

    /**
     * 页面渲染判断（v4）：插件未关闭且 class-transform 权限仍在。
     *
     * <p>不依赖 {@code pageBinding}：Salt Extend Online 等其它插件可能在我们之后包装同一个页面 lambda，
     * 这时 {@code isInstalled()} 会变 false，但我们的 wrapper 仍可能留在链上；只要本路由真的进来，
     * 就应该渲染页面而不是提示页。</p>
     */
    public boolean renderable() {
        return canBindPage();
    }

    /** 页面 lambda 当前是否仍指向本插件的替换（仅诊断/兼容用，不作为渲染或导航门槛）。 */
    public boolean installed() {
        return !closed && pageBinding.isInstalled();
    }

    /** 兼容旧调用：绑定仍在且可渲染。页面渲染请用 {@link #renderable()}，导航请用 navigator 判断。 */
    public boolean available() {
        return renderable() && installed();
    }

    public AsmrUiState uiState() {
        return state;
    }

    public SidebarBridge sidebar() {
        return sidebar;
    }

    /** 本插件页面的导航路由对象。 */
    public Object route() {
        return route;
    }

    /** 是否为本插件原生页面路由（不会命中宿主自己的插件配置页路由）。 */
    public boolean isOurRoute(Object candidate) {
        if (candidate == null || !routeConstructor.getDeclaringClass().isInstance(candidate)) {
            return false;
        }
        try {
            return ROUTE_ID.equals(pluginIdGetter.invoke(candidate));
        } catch (ReflectiveOperationException | RuntimeException error) {
            failure = error.getClass().getSimpleName();
            return false;
        }
    }

    /** 是否是本插件的宿主配置页路由（裸插件 ID）；用于日志区分与导航器捕获时机。 */
    public boolean isHostConfigRoute(Object candidate) {
        if (candidate == null || !routeConstructor.getDeclaringClass().isInstance(candidate)) {
            return false;
        }
        try {
            return PLUGIN_ID.equals(pluginIdGetter.invoke(candidate));
        } catch (ReflectiveOperationException | RuntimeException error) {
            return false;
        }
    }

    /** 侧边栏条目对应的是否为“音乐库”（ASMR.ONE 行追加在它后面）。 */
    public boolean isMusicLibrary(Object item) {
        if (item == null) {
            return false;
        }
        try {
            return musicLibrary.equals(routeGetter.invoke(item));
        } catch (ReflectiveOperationException | RuntimeException error) {
            return false;
        }
    }

    /** 捕获 Salt 导航器（在标题栏/页面 Compose 上下文中调用）。 */
    public Object navigator(Composer composer) {
        Object current = composer.consume((CompositionLocal<Object>) invoke(localNavigator, null));
        if (current != null && navigator != current) {
            navigator = current;
            NativeUiLog.log("navigator: captured from composition (" + current.getClass().getName() + ")");
        }
        return current;
    }

    /** 已经捕获到导航器（需要宿主界面至少组合过一次）。 */
    public boolean hasNavigator() {
        return navigator != null;
    }

    /** 当前导航栈顶是否就是本插件页面（侧边栏行选中态使用）。 */
    public boolean isPageSelected() {
        Object current = navigator;
        if (current == null) {
            return false;
        }
        try {
            List<?> stack = (List<?>) backStackMethod.invoke(current);
            return !stack.isEmpty() && route.equals(stack.get(stack.size() - 1));
        } catch (ReflectiveOperationException | RuntimeException error) {
            return false;
        }
    }

    /** 渲染计数（由 Kotlin Hook 调用；首次渲染会写日志，方便真机确认入口是否真的被组合）。 */
    public void noteRender(String kind) {
        String key = kind == null || kind.isBlank() ? "unknown" : kind;
        AtomicInteger counter = renderCounters.computeIfAbsent(key, ignored -> new AtomicInteger());
        if (counter.getAndIncrement() == 0) {
            NativeUiLog.log("render: first composition of '" + key + "'");
        }
    }

    /** 渲染计数快照。 */
    public String renderCounts() {
        StringBuilder result = new StringBuilder();
        renderCounters.forEach((kind, count) -> {
            if (result.length() > 0) {
                result.append(", ");
            }
            result.append(kind).append('=').append(count.get());
        });
        return result.length() == 0 ? "none" : result.toString();
    }

    /** 导航到 ASMR.ONE 原生页面（失败时由调用方降级 Swing）。 */
    public void openPage() {
        openPage(null);
    }

    /**
     * 导航到 ASMR.ONE 原生页面：导航器尚未捕获（宿主界面还没组合过）时在 EDT 上重试约 3 秒，
     * 仍失败则记录日志并回调 {@code onFailed}（v4 起只 toast，不再打开 Swing 窗口）。
     */
    public void openPage(Runnable onFailed) {
        PageContentBinding.onUiThread(() -> attemptOpen(0, onFailed));
    }

    /**
     * 导航到指定作品详情（v6：页面内「返回当前播放」/外部入口使用）。
     * workId 由 {@link AsmrUiState#currentPlaybackWorkId()} 得到；命中才请求页面打开详情。
     */
    public void openWork(long workId, Runnable onFailed) {
        if (workId <= 0L) {
            toast("还没有播放过 ASMR.ONE 作品", true);
            return;
        }
        NativeUiLog.log("openWork: request work #" + workId + " detail");
        if (state != null) {
            state.requestWork(workId);
        }
        openPage(onFailed);
    }

    /** 轻量 toast（不依赖插件主类）；宿主界面不可用时静默忽略。 */
    public void toast(String text, boolean warning) {
        try {
            WorkshopApi.ui().toast(text, warning
                    ? WorkshopApi.Ui.ToastType.Warning
                    : WorkshopApi.Ui.ToastType.Success);
        } catch (Throwable ignored) {
            // 停用/退出阶段 toast 失败不影响流程。
        }
    }

    private void attemptOpen(int attempt, Runnable onFailed) {
        Throwable failure = tryNavigate();
        if (failure == null) {
            return;
        }
        if (attempt < 12 && retryable(failure)) {
            try {
                retryExecutor().schedule(
                        () -> PageContentBinding.onUiThread(() -> attemptOpen(attempt + 1, onFailed)),
                        250L, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException closing) {
                // 插件已停用：放弃重试（此时不再有任何回调）。
                NativeUiLog.log("openPage: retry cancelled (NativeUi closed)");
            }
            return;
        }
        openAttempts = attempt + 1;
        this.failure = failure.getClass().getSimpleName();
        NativeUiLog.warn("openPage: giving up after " + (attempt + 1) + " attempt(s)", failure);
        if (onFailed != null) {
            try {
                onFailed.run();
            } catch (Throwable ignored) {
                // 降级回调自身失败时只保留日志。
            }
        }
    }

    private Throwable tryNavigate() {
        if (closed) {
            return new IllegalStateException("ASMR.ONE 原生界面已关闭");
        }
        if (!permitted.getAsBoolean()) {
            return new SecurityException("缺少 class-transform 权限");
        }
        // v4：不要求 pageBinding 仍归本插件所有（可能被 Salt Extend 等再次包装）；
        // 只要导航器可用就尝试 navigate，页面 lambda 链路里是否还有我们的 wrapper 由宿主决定。
        Object current = navigator;
        if (current == null) {
            return new IllegalStateException("Salt 导航器尚未就绪（需要宿主界面组合过一次）");
        }
        try {
            List<?> stack = (List<?>) backStackMethod.invoke(current);
            if (!stack.isEmpty() && route.equals(stack.get(stack.size() - 1))) {
                NativeUiLog.log("openPage: already on native page, skip navigate");
                return null;
            }
            navigateMethod.invoke(current, route);
            NativeUiLog.log("openPage: navigate(" + ROUTE_ID + ") OK, stack before=" + stack.size()
                    + ", bindingOwned=" + pageBinding.isInstalled());
            return null;
        } catch (ReflectiveOperationException error) {
            return new IllegalStateException("Salt 原生页面导航失败", error);
        }
    }

    private static boolean retryable(Throwable failure) {
        return failure instanceof SecurityException
                || String.valueOf(failure.getMessage()).contains("导航器尚未就绪");
    }

    // ------------------------------------------------------------------
    // 宿主主题与原生组件（Kotlin 页面/图标使用）
    // ------------------------------------------------------------------

    public Palette palette(Composer composer) {
        Object colors = invoke(colorsMethod, theme, composer, 0);
        Object styles = invoke(stylesMethod, theme, composer, 0);
        return new Palette(
                (TextStyle) value(styles, "getMain"), (TextStyle) value(styles, "getSub"),
                (long) value(colors, "getText-0d7_KjU"), (long) value(colors, "getSubText-0d7_KjU"),
                (long) value(colors, "getSubBackground-0d7_KjU"), (long) value(colors, "getBackground-0d7_KjU"),
                (long) value(colors, "getHighlight-0d7_KjU"),
                (long) value(colors, "getOnHighlight-0d7_KjU"),
                (Shape) value(invoke(shapesMethod, theme, composer, 0), "getMedium"),
                (float) value(invoke(dimensMethod, theme, composer, 0), "getPadding-D9Ej5fM"));
    }

    /** 宿主侧边栏的样式 CompositionLocal（供页面组件对齐 Salt 视觉）。 */
    public ProvidableCompositionLocal<Object> styleLocal() {
        return styleLocal;
    }

    /** 调用宿主原生侧边栏行（含图标插槽）。 */
    public void row(String label, boolean selected, Modifier modifier, Object icon, Composer composer) {
        invoke(nativeRow, null, label, selected, null, false, modifier, null, null, icon, composer, 0, 108);
    }

    /** 调用宿主的 BasicText（保证字体与 Salt 一致）。 */
    public void text(String label, Modifier modifier, TextStyle style, Composer composer) {
        text(label, modifier, style, Integer.MAX_VALUE, 1, composer);
    }

    public void text(String label, Modifier modifier, TextStyle style, int maxLines, int minLines,
                     Composer composer) {
        invoke(textMethod, null, label, modifier, style, null, 2, true, maxLines, minLines, composer, 0, 0);
    }

    /** 调用宿主的 Canvas。 */
    public void canvas(Modifier modifier, Object draw, Composer composer) {
        invoke(canvasMethod, null, modifier, draw, composer, 0);
    }

    /** 把 PNG/JPEG 字节解码成 Compose ImageBitmap（skiko，与宿主共用）。 */
    public Thumbnail thumbnail(byte[] encoded) {
        if (encoded == null || encoded.length == 0) {
            throw new IllegalArgumentException("封面内容为空");
        }
        org.jetbrains.skia.Bitmap bitmap = new org.jetbrains.skia.Bitmap();
        try (org.jetbrains.skia.Image image = org.jetbrains.skia.Image.Companion.makeFromEncoded(encoded)) {
            int width = image.getWidth();
            int height = image.getHeight();
            if (width < 1 || height < 1 || !bitmap.allocN32Pixels(width, height, false)
                    || !image.readPixels(bitmap)) {
                throw new IllegalArgumentException("封面解码失败");
            }
            return new Thumbnail(
                    androidx.compose.ui.graphics.SkiaImageAsset_skikoKt.asComposeImageBitmap(bitmap), bitmap);
        } catch (RuntimeException | LinkageError error) {
            bitmap.close();
            throw error;
        }
    }

    /**
     * v6：带 LRU 缓存的封面缩略图（key 一般为封面 URL）。
     *
     * <p>缓存持有解码后的 {@link Thumbnail}（含 skiko owner），被淘汰/清空/停用时由
     * {@link NativeUiCache} 回调统一 {@code close()}；页面不要自行关闭返回的缩略图。</p>
     */
    public Thumbnail thumbnailCached(String key, byte[] encoded) {
        if (encoded == null || encoded.length == 0) {
            return null;
        }
        String cacheKey = key == null || key.isBlank() ? "sha:" + encoded.length : key;
        Object cached = imageCache.get(cacheKey);
        if (cached instanceof Thumbnail thumbnail) {
            return thumbnail;
        }
        Thumbnail decoded = thumbnail(encoded);
        // 估算解码后的位图内存：ARGB 4B/像素，另加编码字节作为下限。
        long pixels = (long) decoded.bitmap().getWidth() * decoded.bitmap().getHeight() * 4L;
        imageCache.put(cacheKey, decoded, Math.max(pixels, encoded.length), 30L * 60L * 1000L);
        return decoded;
    }

    /** v6：按 cache.maxMb 配置调整位图缓存预算（位图占 60%，其余留给列表/详情缓存）。 */
    public void configureCache(int maxMb) {
        long total = Math.max(8, Math.min(1024, maxMb)) * 1024L * 1024L;
        imageCache.maxBytes((long) (total * 0.60));
    }

    /** v6：清空位图缓存（关闭所有 skiko owner）。 */
    public void clearCaches() {
        imageCache.clear();
    }

    /** v6：缓存占用描述（诊断日志用）。 */
    public String cacheStats() {
        return imageCache.describe();
    }

    // ------------------------------------------------------------------
    // 诊断与关闭
    // ------------------------------------------------------------------

    public String failure() {
        return failure;
    }

    public String diagnostics() {
        return "原生 UI(" + NativeUiLog.VERSION + "): renderable=" + renderable()
                + ", installed=" + installed()
                + ", page{" + pageBinding.stateText() + "}"
                + ", navigator=" + (navigator != null)
                + ", openAttempts=" + openAttempts
                + ", renders{" + renderCounts() + "}"
                + ", sidebar{" + sidebar.diagnostics() + "}"
                + ", cache{" + imageCache.describe() + "}"
                + ", route=" + ROUTE_ID
                + ", log=" + NativeUiLog.pathText();
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        navigator = null;
        NativeUiLog.log("NativeUi: closing (renders={" + renderCounts() + "})");
        ScheduledExecutorService retries = retryExecutor;
        retryExecutor = null;
        if (retries != null) {
            retries.shutdownNow();
            NativeUiLog.log("NativeUi: open-retry daemon executor stopped");
        }
        if (state != null) {
            state.detach(this);
        }
        imageCache.clear();
        NativeUiLog.log("NativeUi: image cache cleared (" + imageCache.describe() + ")");
        sidebar.close();
        pageBinding.close();
    }

    /** 懒创建导航重试线程池；单线程 + daemon，停用后 shutdownNow，不阻塞宿主退出。 */
    private ScheduledExecutorService retryExecutor() {
        ScheduledExecutorService current = retryExecutor;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (retryExecutor == null) {
                retryExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "asmr-one-ui-retry");
                    thread.setDaemon(true);
                    return thread;
                });
                NativeUiLog.log("NativeUi: open-retry daemon executor started");
            }
            return retryExecutor;
        }
    }

    // ------------------------------------------------------------------
    // 内部工具
    // ------------------------------------------------------------------

    private static Object invoke(Method method, Object receiver, Object... args) {
        try {
            return method.invoke(receiver, args);
        } catch (InvocationTargetException error) {
            Throwable cause = error.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error fatal) {
                throw fatal;
            }
            throw new IllegalStateException("Salt 原生 UI 调用失败", cause);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Salt 原生 UI 绑定失败", error);
        }
    }

    private static Object invokeStatic(Method method, Object... args) {
        return invoke(method, null, args);
    }

    private static Object value(Object owner, String name) {
        try {
            return invoke(owner.getClass().getMethod(name), owner);
        } catch (NoSuchMethodException error) {
            throw new IllegalStateException("缺少 Salt 主题读取方法：" + esc(name));
        }
    }

    private void validatePalette() throws IOException {
        try {
            for (String name : List.of("getHighlight-0d7_KjU", "getOnHighlight-0d7_KjU", "getText-0d7_KjU",
                    "getSubText-0d7_KjU", "getBackground-0d7_KjU", "getSubBackground-0d7_KjU")) {
                if (colorsMethod.getReturnType().getMethod(name).getReturnType() != long.class) {
                    throw new IOException("不支持的 Salt 调色板：" + name);
                }
            }
            if (stylesMethod.getReturnType().getMethod("getMain").getReturnType() != TextStyle.class
                    || stylesMethod.getReturnType().getMethod("getSub").getReturnType() != TextStyle.class
                    || shapesMethod.getReturnType().getMethod("getMedium").getReturnType() != Shape.class
                    || dimensMethod.getReturnType().getMethod("getPadding-D9Ej5fM").getReturnType() != float.class) {
                throw new IOException("不支持的 Salt 主题");
            }
        } catch (NoSuchMethodException error) {
            throw new IOException("不支持的 Salt 主题", error);
        }
    }

    private static String describe(Throwable failure) {
        String message = failure.getMessage();
        return failure.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
    }

    /** 混淆名转成 ASCII 安全文本（日志/提示条不输出怪异字符）。 */
    public static String esc(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder result = new StringBuilder(value.length());
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character >= 32 && character < 127) {
                result.append(character);
            } else {
                result.append(String.format("U+%04X", (int) character));
            }
        }
        return result.toString();
    }
}
