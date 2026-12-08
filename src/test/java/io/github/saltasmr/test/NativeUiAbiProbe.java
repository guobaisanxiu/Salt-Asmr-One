package io.github.saltasmr.test;

import io.github.saltasmr.asmr.AsmrWork;
import io.github.saltasmr.nativeui.AsmrFormatKt;
import io.github.saltasmr.nativeui.AsmrStatusKt;
import io.github.saltasmr.nativeui.NativeUi;
import io.github.saltasmr.nativeui.NativeUiLog;
import io.github.saltasmr.nativeui.PageContentBinding;
import io.github.saltasmr.nativeui.SidebarBridge;
import io.github.saltasmr.nativeui.SubtitleBridge;
import io.github.saltasmr.plugin.AsmrPlugin;
import io.github.saltasmr.plugin.AsmrService;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

/**
 * 原生 UI ABI 探针（不启动 Salt、不初始化宿主类、不改宿主状态）。
 *
 * <p>用宿主 class 归档作为只读 classpath，校验：</p>
 * <ul>
 *   <li>1.20.0 Windows/Steam 原生 UI 指纹（21 个宿主 class 的 SHA-256）；</li>
 *   <li>页面内容 lambda 单例 / {@code _block} 替换入口；</li>
 *   <li>标题栏 caption / titlebar 追加 Hook 的目标类、方法、参数列表与度量；</li>
 *   <li>Navigator / LocalNavigator / 插件页面路由构造器；</li>
 *   <li>SaltTheme 颜色、字体、形状、间距；</li>
 *   <li>原生行组件、BasicText、Canvas；</li>
 *   <li>SPW Hook API 与 skiko 封面解码入口；</li>
 *   <li>本插件 Java/Kotlin 原生 UI 类与 {@link NativeUi#verify(ClassLoader)} 集成检查。</li>
 * </ul>
 *
 * <p>运行（在 Salt-Asmr-One 根目录）：</p>
 * <pre>
 * javac --release 25 -encoding UTF-8 -proc:none -cp "build\classes;&lt;hostArchive&gt;" \
 *       -d build\test-classes-ui src\test\java\io\github\saltasmr\test\NativeUiAbiProbe.java
 * java -cp "build\test-classes-ui;build\classes;&lt;hostArchive&gt;" \
 *       io.github.saltasmr.test.NativeUiAbiProbe
 * </pre>
 *
 * <p>参数 {@code --no-kotlin} 可跳过 Kotlin/Compose 产物检查（仅联调 Java 层时使用）。</p>
 */
public final class NativeUiAbiProbe {

    private static final String PROFILE = "/host-profiles/windows-steam-1.20.0-ui.properties";
    private static final String SINGLETON = PageContentBinding.SINGLETON;
    private static final String GETTER = PageContentBinding.GETTER;
    private static final String LAMBDA = PageContentBinding.LAMBDA;
    private static final String MOD_ROUTE = NativeUi.MOD_ROUTE;
    private static final String ROUTE_ITEM = NativeUi.ROUTE_ITEM;
    private static final String SIDEBAR = NativeUi.SIDEBAR;
    private static final String SIDEBAR_CALL = NativeUi.SIDEBAR_CALL;
    private static final String CAPTION = SidebarBridge.CAPTION;
    private static final String TOGGLE = SidebarBridge.TOGGLE;
    private static final String TITLEBAR = SidebarBridge.TITLEBAR;
    private static final String WINDOW = SidebarBridge.WINDOW;

    private static int checks;
    private static int failures;
    private static final List<String> failedNames = new ArrayList<>();

    private NativeUiAbiProbe() {
    }

    public static void main(String[] args) {
        boolean requireKotlin = !Arrays.asList(args).contains("--no-kotlin");
        ClassLoader loader = NativeUiAbiProbe.class.getClassLoader();
        System.out.println("NativeUiAbiProbe: passive signature check, Salt is not started.");
        System.out.println("Host archive and compiled plugin classes only; no host class is initialized.");
        System.out.println();

        Properties pins = loadProfile();
        check("profile.loaded", pins != null, pins == null ? "missing " + PROFILE : PROFILE);
        if (pins == null) {
            finish();
            return;
        }
        check("profile.entry-count", pins.size() == 21, pins.size() + "/21 fingerprints");
        Set<String> names = new TreeSet<>(pins.stringPropertyNames());
        for (String name : names) {
            Class<?> type = loadClass(loader, name);
            check("profile.class/" + esc(name), type != null,
                    type == null ? "missing" : "loaded " + (type.isInterface() ? "interface" : "class"));
            String expected = pins.getProperty(name);
            String actual = sha256(loader, name);
            check("profile.sha256/" + esc(name), actual != null && actual.equalsIgnoreCase(expected),
                    actual == null ? "unreadable class resource" : shortHash(actual));
        }

        // ------------------------------------------------------------------
        // 常量与指纹的一致性（防止混淆名抄错）
        // ------------------------------------------------------------------
        check("const.sidebar", names.contains(SIDEBAR), esc(SIDEBAR));
        check("const.sidebar-call", names.contains(SIDEBAR_CALL), esc(SIDEBAR_CALL));
        check("const.route-item", names.contains(ROUTE_ITEM), esc(ROUTE_ITEM));
        check("const.mod-route", names.contains(MOD_ROUTE), esc(MOD_ROUTE));
        check("const.page-singleton", names.contains(SINGLETON), esc(SINGLETON));
        check("const.page-lambda", names.contains(LAMBDA), esc(LAMBDA));
        check("const.native-row", names.contains("androidx.compose.ui.\u060b"), "androidx.compose.ui.\\u060B");
        check("const.nav-host", names.contains("com.xuncorp.voxzen.ui.navigation.AppNavigationKt"),
                "AppNavigationKt");
        check("const.navigator", names.contains("com.xuncorp.voxzen.ui.navigation.Navigator"), "Navigator");

        // ------------------------------------------------------------------
        // 页面内容 lambda 绑定
        // ------------------------------------------------------------------
        Class<?> singleton = loadClass(loader, SINGLETON);
        check("page.singleton", singleton != null, SINGLETON);
        Class<?> function3 = loadClass(loader, "kotlin.jvm.functions.Function3");
        check("page.function3", function3 != null, "kotlin.jvm.functions.Function3");
        if (singleton != null) {
            Field instance = field(singleton, "INSTANCE");
            check("page.INSTANCE", instance != null && Modifier.isStatic(instance.getModifiers())
                    && instance.getType() == singleton, "static final INSTANCE");
            Method getter = method(singleton, GETTER);
            check("page.getter", getter != null && !Modifier.isStatic(getter.getModifiers()),
                    GETTER);
            check("page.getter-arity", getter != null && function3 != null
                    && function3.isAssignableFrom(getter.getReturnType()), "returns Function3");
            check("page.getter-name", GETTER.startsWith("getLambda$") && GETTER.endsWith("$Voxzen_composeApp"),
                    GETTER);
        }
        Class<?> lambda = loadClass(loader, LAMBDA);
        check("page.lambda-class", lambda != null, LAMBDA);
        if (lambda != null) {
            Field block = field(lambda, "_block");
            check("page.block-field", block != null && !Modifier.isStatic(block.getModifiers()),
                    "instance field _block");
            check("page.block-writable", block != null && writable(block), "setAccessible(_block)");
            Method update = method(lambda, "update", Object.class);
            check("page.update", update != null && update.getReturnType() == void.class,
                    "void update(Object)");
            Method invoke3 = method(lambda, "invoke", Object.class,
                    loadClass(loader, "androidx.compose.runtime.Composer"), int.class);
            check("page.invoke", invoke3 != null, "invoke(Object, Composer, int)");
        }

        // ------------------------------------------------------------------
        // 标题栏 caption / titlebar 追加 Hook 目标
        // ------------------------------------------------------------------
        Class<?> caption = loadClass(loader, CAPTION);
        check("sidebar.caption", caption != null, esc(CAPTION));
        if (caption != null) {
            Class<?> function0 = loadClass(loader, "kotlin.jvm.functions.Function0");
            Class<?> painter = loadClass(loader, "androidx.compose.ui.graphics.painter.Painter");
            Class<?> modifier = loadClass(loader, "androidx.compose.ui.Modifier");
            Class<?> padding = loadClass(loader, "androidx.compose.foundation.layout.PaddingValues");
            Class<?> composer = loadClass(loader, "androidx.compose.runtime.Composer");
            Method iconCaption = method(caption, "\u037f", function0, String.class, modifier, boolean.class,
                    String.class, float.class, function3, composer, int.class, int.class);
            check("sidebar.caption-button", iconCaption != null && iconCaption.getReturnType() == void.class,
                    "caption icon button (Function0,String,Modifier,boolean,String,float,Function3,Composer,int,int)");
            Method item = method(caption, "\u037f", function0, String.class, painter, modifier, boolean.class,
                    String.class, float.class, long.class, padding, modifier, composer, int.class, int.class);
            check("sidebar.caption-parameters", item != null,
                    "10-parameter caption item used by the anchor hook");
        }
        Class<?> toggle = loadClass(loader, TOGGLE);
        check("sidebar.toggle", toggle != null, esc(TOGGLE));
        Class<?> titlebar = loadClass(loader, TITLEBAR);
        check("sidebar.titlebar", titlebar != null, esc(TITLEBAR));
        if (titlebar != null) {
            Class<?> composer = loadClass(loader, "androidx.compose.runtime.Composer");
            Class<?> modifier = loadClass(loader, "androidx.compose.ui.Modifier");
            Class<?> p0 = loadClass(loader, SidebarBridge.TITLE_PARAMETERS.get(0));
            Class<?> p1 = loadClass(loader, SidebarBridge.TITLE_PARAMETERS.get(1));
            Class<?> p2 = loadClass(loader, SidebarBridge.TITLE_PARAMETERS.get(2));
            Method title = method(titlebar, "\u037f", p0, p1, p2, modifier, composer, int.class, int.class);
            check("sidebar.titlebar-parameters", title != null && title.getReturnType() == void.class,
                    "titlebar(TITLE_PARAMETERS, Modifier, Composer, int, int)");
        }
        check("sidebar.window", loadClass(loader, WINDOW) != null, esc(WINDOW));
        check("sidebar.parameter-list", SidebarBridge.PARAMETERS.size() == 10,
                SidebarBridge.PARAMETERS.size() + "/10");
        check("sidebar.title-parameter-list", SidebarBridge.TITLE_PARAMETERS.size() == 4,
                SidebarBridge.TITLE_PARAMETERS.size() + "/4");
        Class<?> metrics = loadClass(loader, "androidx.compose.ui.\u021a");
        check("sidebar.metrics-class", metrics != null, "androidx.compose.ui.\\u021A");
        if (metrics != null) {
            Method width = method(metrics, "\u052a");
            Method height = method(metrics, "\u0529");
            Method titleHeight = method(metrics, "\u037f");
            check("sidebar.metrics-width", width != null && width.getReturnType() == float.class,
                    "float \u052A()");
            check("sidebar.metrics-height", height != null && height.getReturnType() == float.class,
                    "float \u0529()");
            check("sidebar.metrics-title", titleHeight != null && titleHeight.getReturnType() == float.class,
                    "float \u037F()");
        }
        Class<?> sidebar = loadClass(loader, SIDEBAR);
        check("sidebar.class", sidebar != null, esc(SIDEBAR));
        if (sidebar != null && ROUTE_ITEM != null) {
            Class<?> routeItem = loadClass(loader, ROUTE_ITEM);
            Class<?> composer = loadClass(loader, "androidx.compose.runtime.Composer");
            Method route = null;
            if (routeItem != null) {
                for (Method candidate : sidebar.getDeclaredMethods()) {
                    if (candidate.getName().equals("\u037f") && candidate.getParameterCount() >= 1
                            && candidate.getParameterTypes()[0] == routeItem) {
                        route = candidate;
                        break;
                    }
                }
            }
            check("sidebar.route-method", route != null,
                    route == null ? "no \\u037F(ROUTE_ITEM, ...)" : methodDetail(route));
            check("sidebar.route-call-site", SIDEBAR_CALL.startsWith(SIDEBAR + "$"),
                    esc(SIDEBAR_CALL));
            check("sidebar.route-item-class", routeItem != null, esc(ROUTE_ITEM));
            check("sidebar.composer", composer != null, "androidx.compose.runtime.Composer");
        }

        // ------------------------------------------------------------------
        // 导航器 / 路由
        // ------------------------------------------------------------------
        Class<?> navigator = loadClass(loader, "com.xuncorp.voxzen.ui.navigation.Navigator");
        Class<?> screenRoute = loadClass(loader, "com.xuncorp.voxzen.ui.navigation.ScreenRoute");
        check("nav.navigator", navigator != null, "Navigator");
        check("nav.screen-route", screenRoute != null, "ScreenRoute");
        if (navigator != null && screenRoute != null) {
            Method navigate = method(navigator, "navigate", screenRoute);
            Method back = method(navigator, "back");
            Method stack = method(navigator, "getNavBackStack");
            check("nav.navigate", navigate != null && navigate.getReturnType() == void.class,
                    "void navigate(ScreenRoute)");
            check("nav.back", back != null && back.getReturnType() == void.class, "void back()");
            check("nav.back-stack", stack != null, "getNavBackStack()");
        }
        Class<?> appNavigation = loadClass(loader, "com.xuncorp.voxzen.ui.navigation.AppNavigationKt");
        check("nav.app-navigation", appNavigation != null, "AppNavigationKt");
        if (appNavigation != null) {
            Method local = method(appNavigation, "getLocalNavigator");
            Class<?> providable = loadClass(loader, "androidx.compose.runtime.ProvidableCompositionLocal");
            check("nav.local-navigator", local != null && (providable == null
                    || providable.isAssignableFrom(local.getReturnType())), "ProvidableCompositionLocal");
        }
        Class<?> modRoute = loadClass(loader, MOD_ROUTE);
        check("route.mod-config", modRoute != null, MOD_ROUTE);
        if (modRoute != null) {
            Constructor<?> ctor = constructor(modRoute, String.class);
            Method pluginId = method(modRoute, "getPluginId");
            check("route.constructor", ctor != null, "ModConfigContent(String)");
            check("route.plugin-id", pluginId != null && pluginId.getReturnType() == String.class,
                    "String getPluginId()");
            check("route.id-distinct", !NativeUi.ROUTE_ID.equals(NativeUi.PLUGIN_ID)
                    && NativeUi.ROUTE_ID.startsWith(NativeUi.PLUGIN_ID), NativeUi.ROUTE_ID);
        }
        check("nav.music-library", loadClass(loader, "com.xuncorp.voxzen.ui.navigation.ScreenRoute$MusicLibrary") != null,
                "ScreenRoute$MusicLibrary");
        check("nav.nav-entry", loadClass(loader, "androidx.navigation3.runtime.NavEntry") != null, "NavEntry");

        // ------------------------------------------------------------------
        // SaltTheme 主题（颜色 / 字体 / 形状 / 间距）
        // ------------------------------------------------------------------
        Class<?> theme = loadClass(loader, "com.moriafly.salt.ui.SaltTheme");
        check("theme.class", theme != null, "SaltTheme");
        if (theme != null) {
            Class<?> composer = loadClass(loader, "androidx.compose.runtime.Composer");
            Method colors = method(theme, "getColors", composer, int.class);
            Method styles = method(theme, "getTextStyles", composer, int.class);
            Method shapes = method(theme, "getShapes", composer, int.class);
            Method dimens = method(theme, "getDimens", composer, int.class);
            check("theme.colors", colors != null, "SaltColors");
            check("theme.text-styles", styles != null, "SaltTextStyles");
            check("theme.shapes", shapes != null, "SaltShapes");
            check("theme.dimens", dimens != null, "SaltDimens");
            Field instance = field(theme, "INSTANCE");
            check("theme.INSTANCE", instance != null && instance.getType() == theme, "static final INSTANCE");
            if (colors != null) {
                for (String getter : List.of("getHighlight-0d7_KjU", "getText-0d7_KjU",
                        "getSubText-0d7_KjU", "getBackground-0d7_KjU", "getSubBackground-0d7_KjU")) {
                    Method color = method(colors.getReturnType(), getter);
                    check("theme.color/" + getter,
                            color != null && color.getReturnType() == long.class, "long");
                }
            }
            if (styles != null) {
                Class<?> textStyle = loadClass(loader, "androidx.compose.ui.text.TextStyle");
                check("theme.main", method(styles.getReturnType(), "getMain") != null
                        && method(styles.getReturnType(), "getMain").getReturnType() == textStyle,
                        "TextStyle getMain()");
                check("theme.sub", method(styles.getReturnType(), "getSub") != null
                        && method(styles.getReturnType(), "getSub").getReturnType() == textStyle,
                        "TextStyle getSub()");
            }
            if (shapes != null) {
                Class<?> shape = loadClass(loader, "androidx.compose.ui.graphics.Shape");
                Method medium = method(shapes.getReturnType(), "getMedium");
                check("theme.shape-medium", medium != null && medium.getReturnType() == shape,
                        "Shape getMedium()");
            }
            if (dimens != null) {
                Method padding = method(dimens.getReturnType(), "getPadding-D9Ej5fM");
                check("theme.padding", padding != null && padding.getReturnType() == float.class,
                        "float getPadding-D9Ej5fM()");
            }
        }

        // ------------------------------------------------------------------
        // 原生行 / 文本 / 画布
        // ------------------------------------------------------------------
        Class<?> rowOwner = loadClass(loader, "androidx.compose.ui.\u060b");
        check("native.row-owner", rowOwner != null, "androidx.compose.ui.\\u060B");
        if (rowOwner != null) {
            Method row = null;
            for (Method candidate : rowOwner.getMethods()) {
                if (candidate.getName().equals("\u037f") && candidate.getParameterCount() == 11) {
                    row = candidate;
                    break;
                }
            }
            check("native.row", row != null, row == null ? "missing 11-parameter row" : methodDetail(row));
        }
        Class<?> styleLocalOwner = rowOwner;
        if (styleLocalOwner != null) {
            Method local = method(styleLocalOwner, "\u037f");
            check("native.style-local", local != null, "ProvidableCompositionLocal");
        }
        Class<?> basicText = loadClass(loader, "androidx.compose.foundation.text.BasicTextKt");
        check("native.basic-text", basicText != null, "BasicTextKt");
        if (basicText != null) {
            Method text = method(basicText, "BasicText-4YKlhWE", String.class,
                    loadClass(loader, "androidx.compose.ui.Modifier"),
                    loadClass(loader, "androidx.compose.ui.text.TextStyle"),
                    loadClass(loader, "kotlin.jvm.functions.Function1"), int.class, boolean.class,
                    int.class, int.class,
                    loadClass(loader, "androidx.compose.runtime.Composer"), int.class, int.class);
            check("native.basic-text-signature", text != null && text.getReturnType() == void.class,
                    "BasicText-4YKlhWE(...)");
        }
        Class<?> canvas = loadClass(loader, "androidx.compose.foundation.CanvasKt");
        check("native.canvas", canvas != null, "CanvasKt");
        if (canvas != null) {
            Method draw = method(canvas, "Canvas", loadClass(loader, "androidx.compose.ui.Modifier"),
                    loadClass(loader, "kotlin.jvm.functions.Function1"),
                    loadClass(loader, "androidx.compose.runtime.Composer"), int.class);
            check("native.canvas-signature", draw != null, "Canvas(Modifier, Function1, Composer, int)");
        }
        check("native.lazy-column", loadClass(loader, "androidx.compose.foundation.lazy.LazyDslKt") != null,
                "LazyDslKt");
        check("native.text-field", loadClass(loader, "androidx.compose.foundation.text.BasicTextFieldKt") != null,
                "BasicTextFieldKt");
        check("native.image", loadClass(loader, "androidx.compose.foundation.ImageKt") != null, "ImageKt");

        // ------------------------------------------------------------------
        // SPW Hook API / skiko 封面解码
        // ------------------------------------------------------------------
        Class<?> hook = loadClass(loader, "com.xuncorp.spw.workshop.api.hook.ComposableHook");
        Class<?> call = loadClass(loader, "com.xuncorp.spw.workshop.api.hook.UiHookCall");
        Class<?> registrar = loadClass(loader, "com.xuncorp.spw.workshop.api.hook.HookRegistrar");
        Class<?> handle = loadClass(loader, "com.xuncorp.spw.workshop.api.hook.HookHandle");
        Class<?> composer = loadClass(loader, "androidx.compose.runtime.Composer");
        check("hook.composable-hook", hook != null, "ComposableHook");
        check("hook.ui-call", call != null, "UiHookCall");
        check("hook.registrar", registrar != null, "HookRegistrar");
        check("hook.handle", handle != null, "HookHandle");
        if (hook != null) {
            Method content = method(hook, "Content", call, composer, int.class);
            check("hook.content-signature", content != null && content.getReturnType() == void.class,
                    "void Content(UiHookCall, Composer, int)");
        }
        if (call != null) {
            check("hook.get-argument", method(call, "getArgument", int.class) != null
                    && method(call, "getArgument", int.class).getReturnType() == Object.class,
                    "Object getArgument(int)");
        }
        if (registrar != null) {
            Method after = method(registrar, "afterComposable", String.class, String.class, String.class,
                    List.class, int.class, hook);
            check("hook.after-composable", after != null && handle != null
                    && handle.isAssignableFrom(after.getReturnType()), "afterComposable(..., ComposableHook)");
            Method replace = method(registrar, "replaceComposable", String.class, String.class, String.class,
                    List.class, int.class, hook);
            check("hook.replace-composable", replace != null, "replaceComposable(..., ComposableHook)");
        }
        check("skia.bitmap", loadClass(loader, "org.jetbrains.skia.Bitmap") != null, "org.jetbrains.skia.Bitmap");
        check("skia.image", loadClass(loader, "org.jetbrains.skia.Image") != null, "org.jetbrains.skia.Image");
        check("skia.compose-bridge",
                loadClass(loader, "androidx.compose.ui.graphics.SkiaImageAsset_skikoKt") != null,
                "asComposeImageBitmap");

        // ------------------------------------------------------------------
        // 本插件类与集成校验
        // ------------------------------------------------------------------
        Class<?> nativeUi = loadClass(loader, "io.github.saltasmr.nativeui.NativeUi");
        Class<?> pageBinding = loadClass(loader, "io.github.saltasmr.nativeui.PageContentBinding");
        Class<?> sidebarBridge = loadClass(loader, "io.github.saltasmr.nativeui.SidebarBridge");
        Class<?> uiState = loadClass(loader, "io.github.saltasmr.nativeui.AsmrUiState");
        check("plugin.NativeUi", nativeUi != null, "io.github.saltasmr.nativeui.NativeUi");
        check("plugin.PageContentBinding", pageBinding != null, "io.github.saltasmr.nativeui.PageContentBinding");
        check("plugin.SidebarBridge", sidebarBridge != null, "io.github.saltasmr.nativeui.SidebarBridge");
        check("plugin.AsmrUiState", uiState != null, "io.github.saltasmr.nativeui.AsmrUiState");
        if (nativeUi != null) {
            check("plugin.install", method(nativeUi, "install", ClassLoader.class, registrar,
                    java.util.function.BooleanSupplier.class, uiState) != null, "NativeUi.install(...)");
            check("plugin.open-page", method(nativeUi, "openPage") != null, "void openPage()");
            check("plugin.palette", method(nativeUi, "palette", composer) != null, "Palette palette(Composer)");
            check("plugin.route", method(nativeUi, "route") != null, "Object route()");
            check("plugin.verify", method(nativeUi, "verify", ClassLoader.class) != null,
                    "void verify(ClassLoader)");
            check("plugin.diagnostics", method(nativeUi, "diagnostics") != null, "String diagnostics()");
            try {
                NativeUi.verify(loader);
                check("plugin.verify-runtime", true, "NativeUi.verify(host) passed");
            } catch (Throwable failure) {
                check("plugin.verify-runtime", false, failure.getClass().getSimpleName()
                        + ": " + failure.getMessage());
            }
        }

        // ------------------------------------------------------------------
        // v3：落盘诊断 / 渲染计数 / 字幕桥 / 插件集成门面
        // ------------------------------------------------------------------
        Class<?> nativeUiLog = loadClass(loader, "io.github.saltasmr.nativeui.NativeUiLog");
        check("v3.log.class", nativeUiLog != null, "NativeUiLog");
        if (nativeUiLog != null) {
            Class<?> configManager = loadClass(loader,
                    "com.xuncorp.spw.workshop.api.config.ConfigManager");
            check("v3.log.init", method(nativeUiLog, "init", configManager) != null,
                    "Path init(ConfigManager)");
            check("v3.log.init-dir", method(nativeUiLog, "initDir", Path.class) != null,
                    "Path initDir(Path)");
            check("v3.log.log", method(nativeUiLog, "log", String.class) != null, "void log(String)");
            check("v3.log.warn", method(nativeUiLog, "warn", String.class, Throwable.class) != null,
                    "void warn(String, Throwable)");
            check("v3.log.path", method(nativeUiLog, "pathText") != null, "String pathText()");
            check("v3.log.snapshot-threads", method(nativeUiLog, "snapshotThreads", String.class) != null,
                    "void snapshotThreads(String)");
            check("v3.log.thread-summary", method(nativeUiLog, "threadSummary") != null,
                    "String threadSummary()");
            check("v3.log.class-loaded", method(nativeUiLog, "classLoaded", String.class) != null,
                    "boolean classLoaded(String)");
            Field version = field(nativeUiLog, "VERSION");
            String versionText = null;
            try {
                versionText = version == null ? null : String.valueOf(version.get(null));
            } catch (Throwable failure) {
                versionText = null;
            }
            // 不绑定具体 "v3"/"v4"/"v5" 后缀：只校验版本号格式（x.y 或 x.y.z，可选后缀）。
            check("v3.log.version",
                    versionText != null && versionText.matches("\\d+\\.\\d+(\\.\\d+)?.*"),
                    "version=" + versionText);
        }
        if (nativeUi != null) {
            check("v3.note-render", method(nativeUi, "noteRender", String.class) != null,
                    "void noteRender(String)");
            check("v3.render-counts", method(nativeUi, "renderCounts") != null, "String renderCounts()");
            check("v3.page-selected", method(nativeUi, "isPageSelected") != null, "boolean isPageSelected()");
            check("v3.has-navigator", method(nativeUi, "hasNavigator") != null, "boolean hasNavigator()");
            check("v3.host-config-route", method(nativeUi, "isHostConfigRoute", Object.class) != null,
                    "boolean isHostConfigRoute(Object)");
            check("v3.open-page-callback", method(nativeUi, "openPage", Runnable.class) != null,
                    "void openPage(Runnable)");
        }
        if (sidebarBridge != null) {
            check("v3.sidebar.has-entry", method(sidebarBridge, "hasEntry") != null, "boolean hasEntry()");
            check("v3.sidebar.hook-flags", method(sidebarBridge, "titlebarHookInstalled") != null
                            && method(sidebarBridge, "sidebarRowHookInstalled") != null
                            && method(sidebarBridge, "anchorHookInstalled") != null,
                    "titlebar/sidebarRow/anchor installed flags");
        }
        Class<?> subtitleBridge = loadClass(loader, "io.github.saltasmr.nativeui.SubtitleBridge");
        Class<?> textFile = loadClass(loader, "io.github.saltasmr.asmr.AsmrTextFile");
        Class<?> audioFile = loadClass(loader, "io.github.saltasmr.asmr.AsmrAudioFile");
        Class<?> workDetail = loadClass(loader, "io.github.saltasmr.asmr.AsmrWorkDetail");
        check("v3.subtitle.class", subtitleBridge != null, "SubtitleBridge");
        if (subtitleBridge != null) {
            check("v3.subtitle.current",
                    method(subtitleBridge, "current", long.class, workDetail, audioFile) != null,
                    "Result current(long, AsmrWorkDetail, AsmrAudioFile)");
            check("v3.subtitle.auto",
                    method(subtitleBridge, "auto", long.class, workDetail, audioFile) != null,
                    "AsmrTextFile auto(...)");
            check("v3.subtitle.candidates",
                    method(subtitleBridge, "candidates", workDetail) != null, "List candidates(...)");
            check("v3.subtitle.select",
                    method(subtitleBridge, "select", long.class, audioFile, textFile) != null,
                    "void select(...)");
            check("v3.subtitle.clear",
                    method(subtitleBridge, "clear", long.class, audioFile) != null, "void clear(...)");
            check("v3.subtitle.diagnostics", method(subtitleBridge, "diagnostics") != null,
                    "String diagnostics()");
            Class<?> result = loadClass(loader, "io.github.saltasmr.nativeui.SubtitleBridge$Result");
            check("v3.subtitle.result", result != null && result.isRecord(), "Result record");
            check("v3.subtitle.reset", method(subtitleBridge, "reset") != null, "void reset()");
        }
        // 字幕后端定稿 API（由登录+歌词任务提供）：反射桥依赖这些入口。
        Class<?> lyrics = loadClass(loader, "io.github.saltasmr.lyrics.AsmrLyrics");
        Class<?> textFileClass = loadClass(loader, "io.github.saltasmr.asmr.AsmrTextFile");
        check("v3.lyrics.class", lyrics != null, "AsmrLyrics");
        if (lyrics != null && workDetail != null && textFileClass != null) {
            check("v3.lyrics.match-subtitle",
                    method(lyrics, "matchSubtitle", workDetail, String.class) != null,
                    "static matchSubtitle(AsmrWorkDetail,String)");
            check("v3.lyrics.candidates",
                    method(lyrics, "subtitleCandidates", workDetail) != null,
                    "static subtitleCandidates(AsmrWorkDetail)");
            check("v3.lyrics.set-manual",
                    method(lyrics, "setManualSelection", long.class, String.class, String.class) != null,
                    "static setManualSelection(long,String,String)");
            check("v3.lyrics.clear-manual",
                    method(lyrics, "clearManualSelection", long.class, String.class) != null,
                    "static clearManualSelection(long,String)");
            check("v3.lyrics.clear-all", method(lyrics, "clearAllManualSelections") != null,
                    "static clearAllManualSelections()");
            check("v3.lyrics.manual-query",
                    method(lyrics, "manualSelection", long.class, String.class) != null,
                    "static manualSelection(long,String)");
        }
        Class<?> plugin = loadClass(loader, "io.github.saltasmr.plugin.AsmrPlugin");
        check("v3.plugin.class", plugin != null, "AsmrPlugin");
        if (plugin != null) {
            check("v3.plugin.open-window", method(plugin, "openWindow") != null, "static openWindow()");
            check("v3.plugin.open-login", method(plugin, "openLogin") != null, "static openLogin()");
            check("v3.plugin.open-fallback", method(plugin, "openFallbackWindow") != null,
                    "static openFallbackWindow()");
            check("v3.plugin.diagnose", method(plugin, "diagnoseNativeUi") != null,
                    "static diagnoseNativeUi()");
            check("v7.plugin.diagnose-status", method(plugin, "diagnoseStatus") != null,
                    "static diagnoseStatus()");
        }
        Class<?> serviceClass = loadClass(loader, "io.github.saltasmr.plugin.AsmrService");
        check("v3.service.class", serviceClass != null, "AsmrService");
        if (serviceClass != null) {
            check("v3.service.fetch-bytes", method(serviceClass, "fetchBytes", String.class) != null,
                    "byte[] fetchBytes(String)");
            check("v3.service.login", method(serviceClass, "loginAsync", String.class, String.class) != null,
                    "CompletableFuture loginAsync(String,String)");
            check("v3.service.logout", method(serviceClass, "logoutAsync") != null,
                    "CompletableFuture logoutAsync()");
        }

        // ------------------------------------------------------------------
        // v4：路由优先/状态拆分/收藏歌单搜索筛选/媒体鉴权头门面
        // ------------------------------------------------------------------
        if (nativeUi != null) {
            check("v4.renderable", method(nativeUi, "renderable") != null, "boolean renderable()");
            check("v4.installed", method(nativeUi, "installed") != null, "boolean installed()");
        }
        if (uiState != null) {
            check("v4.state.renderable", method(uiState, "renderable") != null, "boolean renderable()");
            check("v4.state.binding-installed", method(uiState, "bindingInstalled") != null,
                    "boolean bindingInstalled()");
            check("v4.state.favorites-available", method(uiState, "favoritesAvailable") != null,
                    "boolean favoritesAvailable()");
            check("v4.state.playlists-available", method(uiState, "playlistsAvailable") != null,
                    "boolean playlistsAvailable()");
            check("v4.state.playlist-works-available", method(uiState, "playlistWorksAvailable") != null,
                    "boolean playlistWorksAvailable()");
            check("v4.state.search-filter", method(uiState, "searchFilterAvailable") != null,
                    "boolean searchFilterAvailable()");
            check("v4.state.catalog-state", method(uiState, "catalogState") != null,
                    "String catalogState()");
            check("v4.state.review", method(uiState, "reviewWorks", int.class) != null,
                    "AsmrPage reviewWorks(int)");
            check("v4.state.playlists", method(uiState, "playlists", int.class) != null,
                    "List playlists(int)");
            check("v4.state.playlist-works",
                    method(uiState, "playlistWorks", String.class, int.class) != null,
                    "AsmrPage playlistWorks(String,int)");
            check("v4.state.search-filtered",
                    method(uiState, "searchFiltered", String.class, String.class, String.class,
                            boolean.class, int.class) != null,
                    "AsmrPage searchFiltered(...)");
        }
        if (serviceClass != null) {
            check("v4.service.supports-favorites", method(serviceClass, "supportsFavorites") != null,
                    "boolean supportsFavorites()");
            check("v4.service.supports-playlists", method(serviceClass, "supportsPlaylists") != null,
                    "boolean supportsPlaylists()");
            check("v4.service.supports-playlist-works",
                    method(serviceClass, "supportsPlaylistWorks") != null,
                    "boolean supportsPlaylistWorks()");
            check("v4.service.supports-search-filter",
                    method(serviceClass, "supportsSearchFilter") != null,
                    "boolean supportsSearchFilter()");
            check("v4.service.supports-media-headers",
                    method(serviceClass, "supportsMediaHeaders") != null,
                    "boolean supportsMediaHeaders()");
            check("v4.service.extended-state", method(serviceClass, "extendedCatalogState") != null,
                    "String extendedCatalogState()");
            check("v4.service.review",
                    method(serviceClass, "reviewWorks", int.class) != null, "reviewWorks(int)");
            check("v4.service.playlists",
                    method(serviceClass, "playlistSummaries", int.class) != null, "playlistSummaries(int)");
            check("v4.service.playlist-works",
                    method(serviceClass, "playlistWorks", String.class, int.class) != null,
                    "playlistWorks(String,int)");
            check("v4.service.search-filtered",
                    method(serviceClass, "searchFiltered", String.class, String.class, String.class,
                            boolean.class, int.class) != null,
                    "searchFiltered(...)");
            Class<?> playlistSummary =
                    loadClass(loader, "io.github.saltasmr.plugin.AsmrService$PlaylistSummary");
            check("v4.service.playlist-summary", playlistSummary != null && playlistSummary.isRecord(),
                    "PlaylistSummary record (String playlist id)");
            if (playlistSummary != null) {
                check("v4.service.playlist-summary-id",
                        method(playlistSummary, "id") != null
                                && method(playlistSummary, "id").getReturnType() == String.class,
                        "String id()");
            }
        }
        check("v4.provider.class",
                loadClass(loader, "io.github.saltasmr.nativeui.AsmrNativeContent") != null,
                "AsmrNativeContent (route-first provider)");
        check("v4.page.class",
                loadClass(loader, "io.github.saltasmr.nativeui.AsmrPageKt") != null,
                "AsmrPageKt (page + NativePageUnavailable)");

        // ------------------------------------------------------------------
        // v5：歌单中文名/目录树/全部文件/收藏标记/无关键词筛选/线程清理
        // ------------------------------------------------------------------
        if (serviceClass != null) {
            check("v5.service.file-tree", method(serviceClass, "supportsFileTree") != null,
                    "boolean supportsFileTree()");
            check("v5.service.marks", method(serviceClass, "supportsMarks") != null,
                    "boolean supportsMarks()");
            check("v5.service.playlist-membership",
                    method(serviceClass, "supportsPlaylistMembership") != null,
                    "boolean supportsPlaylistMembership()");
            check("v5.service.browse-filter",
                    method(serviceClass, "supportsBrowseFilter") != null,
                    "boolean supportsBrowseFilter()");
            check("v5.service.v5-state", method(serviceClass, "v5CatalogState") != null,
                    "String v5CatalogState()");
            Class<?> workDetailType = loadClass(loader, "io.github.saltasmr.asmr.AsmrWorkDetail");
            check("v5.service.all-files", method(serviceClass, "allFiles", workDetailType) != null,
                    "List<FileEntry> allFiles(AsmrWorkDetail)");
            check("v5.service.file-tree-of", method(serviceClass, "fileTree", workDetailType) != null,
                    "FileNode fileTree(AsmrWorkDetail)");
            check("v5.service.browse-filtered",
                    method(serviceClass, "browseFiltered", int.class, String.class, String.class,
                            boolean.class, boolean.class) != null,
                    "browseFiltered(page,order,sort,subtitleOnly,popular)");
            check("v5.service.mark-status", method(serviceClass, "markStatus", long.class) != null,
                    "String markStatus(long)");
            check("v5.service.update-mark",
                    method(serviceClass, "updateMarkStatus", long.class, String.class) != null,
                    "void updateMarkStatus(long,String)");
            check("v5.service.add-playlist",
                    method(serviceClass, "addWorkToPlaylist", String.class, long.class) != null,
                    "void addWorkToPlaylist(String,long)");
            check("v5.service.remove-playlist",
                    method(serviceClass, "removeWorkFromPlaylist", String.class, long.class) != null,
                    "void removeWorkFromPlaylist(String,long)");
            check("v5.service.playlist-status",
                    method(serviceClass, "workPlaylistStatus", long.class, int.class) != null,
                    "List<Membership> workPlaylistStatus(long,int)");
            Field markProgress = field(serviceClass, "MARK_PROGRESS");
            check("v5.service.mark-progress", markProgress != null,
                    "MARK_PROGRESS marked/listening/listened/replay/postponed");
            Class<?> fileEntry = loadClass(loader, "io.github.saltasmr.plugin.AsmrService$FileEntry");
            check("v5.service.file-entry", fileEntry != null && fileEntry.isRecord(),
                    "FileEntry record (type/hash/audio/text)");
            if (fileEntry != null) {
                check("v5.service.file-entry-hash",
                        method(fileEntry, "hash") != null
                                && method(fileEntry, "hash").getReturnType() == String.class,
                        "String hash()");
            }
            Class<?> fileNode = loadClass(loader, "io.github.saltasmr.plugin.AsmrService$FileNode");
            check("v5.service.file-node", fileNode != null && fileNode.isRecord()
                            && method(fileNode, "fileCount") != null,
                    "FileNode record (folders/files/fileCount)");
            Class<?> membership = loadClass(loader, "io.github.saltasmr.plugin.AsmrService$Membership");
            check("v5.service.membership", membership != null && membership.isRecord()
                            && method(membership, "contains") != null,
                    "Membership record (playlist/contains)");
        }
        if (uiState != null) {
            check("v5.state.detail-collapsed",
                    method(uiState, "detailFoldersCollapsed") != null,
                    "boolean detailFoldersCollapsed()");
            check("v5.state.show-all-files", method(uiState, "showAllFiles") != null,
                    "boolean showAllFiles()");
            check("v5.state.file-tree", method(uiState, "fileTree",
                    loadClass(loader, "io.github.saltasmr.asmr.AsmrWorkDetail")) != null,
                    "fileTree(AsmrWorkDetail)");
            check("v5.state.all-files", method(uiState, "allFiles",
                    loadClass(loader, "io.github.saltasmr.asmr.AsmrWorkDetail")) != null,
                    "allFiles(AsmrWorkDetail)");
            check("v5.state.browse-filtered",
                    method(uiState, "browseFiltered", int.class, String.class, String.class,
                            boolean.class, boolean.class) != null,
                    "browseFiltered(...)");
            check("v5.state.mark", method(uiState, "markStatus", long.class) != null
                            && method(uiState, "updateMarkStatus", long.class, String.class) != null,
                    "markStatus/updateMarkStatus");
            check("v5.state.playlist-membership",
                    method(uiState, "workPlaylistStatus", long.class, int.class) != null
                            && method(uiState, "addWorkToPlaylist", String.class, long.class) != null,
                    "workPlaylistStatus/addWorkToPlaylist");
            check("v5.state.v5-flags",
                    method(uiState, "marksAvailable") != null
                            && method(uiState, "fileTreeAvailable") != null
                            && method(uiState, "browseFilterAvailable") != null
                            && method(uiState, "playlistMembershipAvailable") != null,
                    "v5 availability flags");
        }
        // 线程/退出清理：NativeUi 不再引用 javax.swing.Timer，插件不再引用 AsmrWindow。
        check("v5.nativeui.no-swing-timer",
                !constantPoolContains(nativeUi, "javax/swing/Timer"),
                "NativeUi class must not reference javax.swing.Timer");
        check("v5.plugin.no-asmr-window",
                !constantPoolContains(loadClass(loader, "io.github.saltasmr.plugin.AsmrPlugin"),
                        "io/github/saltasmr/ui/AsmrWindow"),
                "AsmrPlugin class must not reference AsmrWindow");
        check("v5.config.detail-collapsed",
                method(loadClass(loader, "io.github.saltasmr.plugin.AsmrConfig"),
                        "detailFoldersCollapsed") != null,
                "AsmrConfig.detailFoldersCollapsed()");
        check("v5.config.show-all-files",
                method(loadClass(loader, "io.github.saltasmr.plugin.AsmrConfig"),
                        "showAllFiles") != null,
                "AsmrConfig.showAllFiles()");

        // ------------------------------------------------------------------
        // v5.1：标题栏“回到当前播放作品” + 域名配置
        // ------------------------------------------------------------------
        check("v6.return-current", method(nativeUi, "openWork", long.class, Runnable.class) != null,
                "void openWork(long, Runnable)");
        check("v5.titlebar.toast", method(nativeUi, "toast", String.class, boolean.class) != null,
                "void toast(String, boolean)");
        if (uiState != null) {
            check("v5.state.parse-media-id",
                    method(uiState, "parseAsmrMediaId", String.class) != null
                            && Modifier.isStatic(method(uiState, "parseAsmrMediaId", String.class)
                            .getModifiers()),
                    "static long parseAsmrMediaId(String)");
            check("v5.state.current-playback-work",
                    method(uiState, "currentPlaybackWorkId") != null,
                    "long currentPlaybackWorkId()");
            // v20：返回当前播放——宿主当前媒体 id 反解优先，lastPlayed 只作兜底（本地播放不再返回旧在线作品）。
            Method parseMediaId = method(uiState, "parseAsmrMediaId", String.class);
            check("v20.parse-media-id.local",
                    invokeLong(parseMediaId, "saltasmr:local:200:0") == 200L,
                    "saltasmr:local:200:0 -> 200");
            check("v20.parse-media-id.online",
                    invokeLong(parseMediaId, "saltasmr:asmr:100:5:abc") == 100L,
                    "saltasmr:asmr:100:5:abc -> 100");
            check("v20.parse-media-id.legacy",
                    invokeLong(parseMediaId, "asmr:100:5") == 100L,
                    "asmr:100:5 -> 100");
            Method resolvePlayback = method(uiState, "resolvePlaybackWorkId",
                    String.class, String.class, long.class, boolean.class);
            check("v20.resolve.host-local-first",
                    invokeLong(resolvePlayback, "saltasmr:local:200:0", null, 100L, false) == 200L,
                    "host local:200 + lastPlayed=100 -> 200");
            check("v20.resolve.host-online",
                    invokeLong(resolvePlayback, "saltasmr:asmr:100:5:abc", null, 0L, false) == 100L,
                    "host online id -> 100");
            check("v20.resolve.fallback-last-played",
                    invokeLong(resolvePlayback, null, null, 100L, false) == 100L,
                    "no host item + lastPlayed=100 -> 100");
            check("v20.resolve.fallback-local-record",
                    invokeLong(resolvePlayback, null, null, 200L, true) == 200L,
                    "local record=200 beats old online=100");
            check("v20.resolve.media-path",
                    invokeLong(resolvePlayback, null, "saltasmr://media/x", 100L, false) == 100L,
                    "saltasmr://media path + lastPlayed -> 100");
            check("v5.state.work-request", method(uiState, "requestWork", long.class) != null
                            && method(uiState, "consumeRequestedWork") != null,
                    "requestWork/consumeRequestedWork");
            check("v5.state.domain-state", method(uiState, "domainState") != null,
                    "String domainState()");
        }
        if (serviceClass != null) {
            check("v5.service.domain-state", method(serviceClass, "domainState") != null,
                    "String domainState()");
            check("v5.service.reset-client", method(serviceClass, "resetClient") != null,
                    "void resetClient()");
            check("v5.service.last-played-work", method(serviceClass, "lastPlayedWorkId") != null,
                    "long lastPlayedWorkId()");
            check("v20.service.last-played-local",
                    method(serviceClass, "lastPlayedLocal") != null,
                    "boolean lastPlayedLocal()");
            check("v20.service.record-local-playback",
                    method(serviceClass, "recordLocalPlayback", long.class) != null,
                    "void recordLocalPlayback(long)");
        }
        Class<?> configType = loadClass(loader, "io.github.saltasmr.plugin.AsmrConfig");
        check("v5.config.domain", method(configType, "domain") != null, "AsmrConfig.domain()");
        Class<?> anchorType = loadClass(loader, "io.github.saltasmr.nativeui.SidebarBridge$Anchor");
        check("v5.anchor.size", anchorType != null
                        && method(anchorType, "width") != null
                        && method(anchorType, "height") != null,
                "Anchor(x,y,width,height)");
        String preferenceJson = resourceText(loader, "preference_config.json");
        check("v5.config.domain-entry", preferenceJson != null
                        && preferenceJson.contains("network.domain")
                        && preferenceJson.contains("asmr-100.com"),
                "preference_config contains network.domain list");
        check("v5.config.ui-entries", preferenceJson != null
                        && preferenceJson.contains("ui.detailFoldersCollapsed")
                        && preferenceJson.contains("ui.showAllFiles"),
                "preference_config contains ui.detailFoldersCollapsed/ui.showAllFiles");

        // ------------------------------------------------------------------
        // v6：离线下载 / 本地播放 / 文件视图 / 缓存 / 网格列数
        // ------------------------------------------------------------------
        check("v6.preference.grid", preferenceJson != null
                        && preferenceJson.contains("ui.gridColumns"),
                "preference_config contains ui.gridColumns");
        check("v6.preference.download", preferenceJson != null
                        && preferenceJson.contains("download.dir"),
                "preference_config contains download.dir");
        check("v6.preference.cache", preferenceJson != null
                        && preferenceJson.contains("cache.maxMb")
                        && preferenceJson.contains("-1"),
                "preference_config contains cache.maxMb presets");
        check("v6.preference.clear-cache", preferenceJson != null
                        && preferenceJson.contains("AsmrPlugin.clearCache"),
                "preference_config clear cache button");
        if (configType != null) {
            check("v6.config.cache-limit", method(configType, "cacheLimitBytes") != null,
                    "long cacheLimitBytes()");
            check("v6.config.cache-dir", method(configType, "cacheDir") != null,
                    "Path cacheDir()");
            check("v6.config.download-dir", method(configType, "downloadDir") != null
                            && method(configType, "saveValue", String.class, Object.class) != null,
                    "downloadDir/saveValue");
        }
        if (serviceClass != null) {
            Class<?> fileEntryType = loadClass(loader, "io.github.saltasmr.plugin.AsmrService$FileEntry");
            Class<?> downloadListener =
                    loadClass(loader, "io.github.saltasmr.plugin.AsmrService$DownloadListener");
            check("v6.service.download", method(serviceClass, "downloadTo", String.class,
                    Path.class, downloadListener) != null
                            && method(serviceClass, "downloadUrlOf", fileEntryType) != null,
                    "downloadTo/downloadUrlOf");
            check("v6.service.local-play",
                    method(serviceClass, "playLocal", List.class, int.class) != null
                            && method(serviceClass, "supportsLocalPlayback") != null,
                    "playLocal(List,int)");
            check("v6.service.cache", method(serviceClass, "cacheState") != null
                            && method(serviceClass, "setCacheLimit", long.class) != null
                            && method(serviceClass, "clearCache") != null,
                    "cacheState/setCacheLimit/clearCache");
            check("v6.service.image-cache", method(serviceClass, "cacheImage", String.class) != null
                            && method(serviceClass, "putCacheImage", String.class, byte[].class) != null,
                    "cacheImage/putCacheImage");
        }
        Class<?> localStore = loadClass(loader, "io.github.saltasmr.plugin.AsmrLocalStore");
        check("v6.local-store", localStore != null
                        && method(localStore, "list", Path.class) != null
                        && method(localStore, "save", Path.class,
                        loadClass(loader, "io.github.saltasmr.asmr.AsmrWork"),
                        List.class, Map.class, byte[].class) != null
                        && loadClass(loader, "io.github.saltasmr.plugin.AsmrLocalStore$LocalWork") != null,
                "AsmrLocalStore list/save/LocalWork");
        Class<?> downloads = loadClass(loader, "io.github.saltasmr.plugin.AsmrDownloads");
        check("v6.downloads", downloads != null
                        && method(downloads, "start", serviceClass, List.class, Path.class) != null
                        && method(downloads, "chooseDirectory", String.class) != null
                        && loadClass(loader, "io.github.saltasmr.plugin.AsmrDownloads$Job") != null,
                "AsmrDownloads start/chooseDirectory/Job");
        // v21：历史浏览存储/配置/门面（limit=0 = 不记录）。
        Class<?> historyStore = loadClass(loader, "io.github.saltasmr.plugin.AsmrHistoryStore");
        check("v21.history-store", historyStore != null
                        && method(historyStore, "record",
                        loadClass(loader, "io.github.saltasmr.plugin.AsmrHistoryStore$Entry"),
                        int.class) != null
                        && method(historyStore, "list") != null
                        && method(historyStore, "clear") != null
                        && method(historyStore, "remove", long.class, boolean.class) != null
                        && method(historyStore, "limit", int.class) != null
                        && method(historyStore, "trim") != null,
                "AsmrHistoryStore record/list/clear/remove/limit/trim");
        check("v21.history-entry", loadClass(loader,
                        "io.github.saltasmr.plugin.AsmrHistoryStore$Entry") != null,
                "AsmrHistoryStore.Entry record");
        if (uiState != null) {
            check("v21.state.history", method(uiState, "historyEntries") != null
                            && method(uiState, "recordHistory", long.class, String.class,
                            String.class, String.class, String.class, String.class,
                            boolean.class) != null
                            && method(uiState, "clearHistory") != null
                            && method(uiState, "removeHistory", long.class, boolean.class) != null
                            && method(uiState, "historyLimit") != null,
                    "historyEntries/recordHistory/clearHistory/removeHistory/historyLimit");
        }
        if (serviceClass != null) {
            check("v21.service.history", method(serviceClass, "history") != null
                            && method(serviceClass, "historyLimit") != null,
                    "history()/historyLimit()");
        }
        check("v21.config.history-limit", method(loadClass(loader,
                        "io.github.saltasmr.plugin.AsmrConfig"), "historyLimit") != null,
                "AsmrConfig.historyLimit()");
        check("v21.config.history-file", method(loadClass(loader,
                        "io.github.saltasmr.plugin.AsmrConfig"), "historyFile") != null,
                "AsmrConfig.historyFile()");
        check("v21.preference.history", preferenceJson != null
                        && preferenceJson.contains("ui.historyLimit")
                        && preferenceJson.contains("不记录"),
                "preference_config contains ui.historyLimit/不记录");
        // v22：分页文案 / 筛选折叠 / 返回原 Tab 依赖的收藏·歌单筛选扩展接口。
        check("v22.service.review-filter", serviceClass != null
                        && method(serviceClass, "reviewWorksFiltered",
                        int.class, String.class, String.class, boolean.class) != null
                        && method(serviceClass, "supportsReviewFilter") != null,
                "reviewWorksFiltered/supportsReviewFilter");
        check("v22.service.playlist-works-filter", serviceClass != null
                        && method(serviceClass, "playlistWorksFiltered",
                        String.class, int.class, String.class, String.class, boolean.class) != null
                        && method(serviceClass, "supportsPlaylistWorksFilter") != null,
                "playlistWorksFiltered/supportsPlaylistWorksFilter");
        if (uiState != null) {
            check("v22.state.filter", method(uiState, "reviewWorksFiltered",
                            int.class, String.class, String.class, boolean.class) != null
                            && method(uiState, "playlistWorksFiltered",
                            String.class, int.class, String.class, String.class,
                            boolean.class) != null
                            && method(uiState, "reviewFilterAvailable") != null
                            && method(uiState, "playlistWorksFilterAvailable") != null,
                    "review/playlistWorks filtered facades");
        }
        Class<?> apiTypeV22 = loadClass(loader, "io.github.saltasmr.asmr.AsmrApi");
        check("v22.api.client-filter", apiTypeV22 != null
                        && method(apiTypeV22, "review",
                        int.class, int.class, String.class, String.class, boolean.class) != null
                        && method(apiTypeV22, "playlistWorks",
                        String.class, int.class, int.class,
                        String.class, String.class, boolean.class) != null,
                "AsmrApi review/playlistWorks filtered overloads");
        // v23：年龄映射 / 价格 / 排序方向 / 六项排序文案（纯函数）。
        check("v23.age.adult",
                "R18".equals(AsmrFormatKt.ageCategoryLabel("adult", false)),
                "adult → R18");
        check("v23.age.general",
                "全年龄".equals(AsmrFormatKt.ageCategoryLabel("general", true)),
                "general → 全年龄");
        check("v23.age.all-ages",
                "全年龄".equals(AsmrFormatKt.ageCategoryLabel("all_ages", true)),
                "all_ages → 全年龄");
        check("v23.age.r15",
                "R15".equals(AsmrFormatKt.ageCategoryLabel("r15plus", true)),
                "含 r15 → R15");
        check("v23.age.other",
                "custom".equals(AsmrFormatKt.ageCategoryLabel("custom", false)),
                "其它非空原样显示");
        check("v23.age.fallback.r18",
                "R18".equals(AsmrFormatKt.ageCategoryLabel("", true)),
                "空 + nsfw → R18");
        check("v23.age.fallback.all",
                "全年龄".equals(AsmrFormatKt.ageCategoryLabel("  ", false)),
                "空 + 非 nsfw → 全年龄");
        check("v23.price.unknown",
                "未知".equals(AsmrFormatKt.priceLabel(-1L)), "price<0 → 未知");
        check("v23.price.free",
                "免费".equals(AsmrFormatKt.priceLabel(0L)), "price=0 → 免费");
        check("v23.price.value",
                "¥330".equals(AsmrFormatKt.priceLabel(330L)), "price>0 → ¥N");
        check("v23.count.thousands",
                "1,234,567".equals(AsmrFormatKt.countLabel(1234567L))
                        && "0".equals(AsmrFormatKt.countLabel(0L)),
                "销量千分位");
        check("v23.direction.locked",
                AsmrFormatKt.directionLocked("rate_average_2dp")
                        && AsmrFormatKt.directionLocked("nsfw")
                        && !AsmrFormatKt.directionLocked("price"),
                "评价/年龄分级锁定方向");
        check("v23.direction.forced",
                !AsmrFormatKt.normalizeDirection("rate_average_2dp", true)
                        && AsmrFormatKt.normalizeDirection("nsfw", false)
                        && AsmrFormatKt.normalizeDirection("price", true),
                "评价强制 desc、年龄分级强制 asc、其它保持");
        check("v23.direction.labels",
                "倒序 ↓".equals(AsmrFormatKt.directionLabel(false))
                        && "顺序 ↑".equals(AsmrFormatKt.directionLabel(true)),
                "方向文案");
        java.util.List<?> v23Options = AsmrFormatKt.orderOptions();
        String[] expectedKeys = {
                "create_date", "release", "dl_count", "price", "rate_average_2dp", "nsfw",
        };
        String[] expectedLabels = {
                "最新收录", "发售日期", "销量", "价格", "评价", "年龄分级",
        };
        boolean v23OptionsOk = v23Options.size() == expectedKeys.length;
        if (v23OptionsOk) {
            for (int optionIndex = 0; optionIndex < expectedKeys.length; optionIndex++) {
                Object option = v23Options.get(optionIndex);
                try {
                    String key = String.valueOf(option.getClass().getMethod("getFirst")
                            .invoke(option));
                    String label = String.valueOf(option.getClass().getMethod("getSecond")
                            .invoke(option));
                    if (!expectedKeys[optionIndex].equals(key)
                            || !expectedLabels[optionIndex].equals(label)) {
                        v23OptionsOk = false;
                        break;
                    }
                } catch (ReflectiveOperationException error) {
                    v23OptionsOk = false;
                    break;
                }
            }
        }
        check("v23.order.options", v23OptionsOk, "ORDER_OPTIONS 六项文本");
        // v23b：状态序列 / toast 节流 / Tab 提示文案（纯函数）。
        check("v23.status.seq",
                AsmrStatusKt.statusWriteAllowed(3, 3)
                        && !AsmrStatusKt.statusWriteAllowed(3, 4),
                "seq 相同才允许写状态，旧任务丢弃");
        check("v23.toast.throttle",
                !AsmrStatusKt.toastAllowed("已复制", 1000L, "已复制", false, 1500L, 800L)
                        && AsmrStatusKt.toastAllowed("已复制", 1000L, "已复制", false, 1800L, 800L)
                        && AsmrStatusKt.toastAllowed("已复制", 1000L, "已下载", false, 1100L, 800L)
                        && AsmrStatusKt.toastAllowed("已复制", 1000L, "已复制", true, 1100L, 800L)
                        && !AsmrStatusKt.toastAllowed(null, 0L, "", false, 0L, 800L),
                "相同消息 800ms 内不重复；错误提示不受限；空白不显示");
        check("v23.status.tab",
                "已返回收藏列表".equals(AsmrStatusKt.tabSwitchStatus("收藏", true))
                        && "已切换到：歌单".equals(AsmrStatusKt.tabSwitchStatus("歌单", false)),
                "Tab 切换/返回提示文案");
        Class<?> localWorkType = loadClass(loader,
                "io.github.saltasmr.plugin.AsmrLocalStore$LocalWork");
        check("v23.local-work.age", localWorkType != null
                        && method(localWorkType, "nsfw") != null
                        && method(localWorkType, "ageCategory") != null
                        && method(localWorkType, "dlCount") != null
                        && method(localWorkType, "price") != null,
                "LocalWork nsfw/ageCategory/dlCount/price（本地详情信息）");
        if (serviceClass != null) {
            check("v23.service.ordered", method(serviceClass, "orderedPage",
                            String.class, int.class, String.class, String.class,
                            boolean.class) != null,
                    "AsmrService.orderedPage");
        }
        if (uiState != null) {
            check("v23.state.ordered", method(uiState, "orderedPage",
                            String.class, int.class, String.class, String.class,
                            boolean.class) != null,
                    "AsmrUiState.orderedPage");
        }
        if (serviceClass != null) {
            check("v24.no-all-ages-service", method(serviceClass, "allAgesPage",
                            String.class, int.class, int.class, boolean.class) == null,
                    "AsmrService.allAgesPage 已删除");
        }
        if (uiState != null) {
            check("v24.no-all-ages-state", method(uiState, "allAgesPage",
                            String.class, int.class, int.class, boolean.class) == null,
                    "AsmrUiState.allAgesPage 已删除");
        }
        check("v24.no-age-stats", loadClass(loader,
                        "io.github.saltasmr.plugin.AsmrAgeStats") == null,
                "AsmrAgeStats.java 已删除");
        // v24：跳转页码 clamp / 输入框宽度 / 卡片年龄徽标（纯函数）。
        check("v24.jump.clamp",
                Integer.valueOf(3).equals(AsmrFormatKt.clampJumpPage("3", 5))
                        && Integer.valueOf(5).equals(AsmrFormatKt.clampJumpPage("99", 5))
                        && Integer.valueOf(1).equals(AsmrFormatKt.clampJumpPage("-2", 5))
                        && AsmrFormatKt.clampJumpPage("abc", 5) == null,
                "页码 clamp 到 1..totalPages，非法输入为 null");
        check("v24.jump.width",
                AsmrFormatKt.pageInputWidthDp(0) == 44
                        && AsmrFormatKt.pageInputWidthDp(2) == 56
                        && AsmrFormatKt.pageInputWidthDp(9) == 64,
                "页码输入框 44–64dp 随内容变宽");
        check("v24.card.age",
                "R18".equals(AsmrFormatKt.ageCategoryLabel("adult", false))
                        && "全年龄".equals(AsmrFormatKt.ageCategoryLabel("general", true))
                        && "R15".equals(AsmrFormatKt.ageCategoryLabel("r15", true)),
                "卡片年龄徽标按年龄分级显示（R18/全年龄/R15）");
        // v25：详情标签点击 → 标签关联搜索（scope 标题/关键词）。
        check("v25.tag.scope-title",
                "标签：ASMR".equals(AsmrFormatKt.tagScopeTitle("  ASMR ")),
                "标签 scope 标题（去首尾空白）");
        check("v25.tag.keyword",
                "ASMR".equals(AsmrFormatKt.tagSearchKeyword(" ASMR "))
                        && "".equals(AsmrFormatKt.tagSearchKeyword("   "))
                        && "".equals(AsmrFormatKt.tagSearchKeyword(null)),
                "标签搜索关键词（空白/空标签返回空串）");
        // v25：收藏置顶行文案/可用性（浮层内）。
        check("v25.favorite.row",
                "登录后可加入收藏".equals(
                        AsmrFormatKt.favoriteRowLabel(false, true, null, false))
                        && "收藏接口准备中".equals(
                                AsmrFormatKt.favoriteRowLabel(true, false, null, false))
                        && "正在更新收藏…".equals(
                                AsmrFormatKt.favoriteRowLabel(true, true, null, true))
                        && "已收藏".equals(
                                AsmrFormatKt.favoriteRowLabel(true, true, "marked", false))
                        && "加入收藏".equals(
                                AsmrFormatKt.favoriteRowLabel(true, true, null, false))
                        && AsmrFormatKt.favoriteRowEnabled(false, true, null, false, true)
                        && !AsmrFormatKt.favoriteRowEnabled(true, false, null, false, true)
                        && AsmrFormatKt.favoriteRowEnabled(true, true, "marked", false, true)
                        && !AsmrFormatKt.favoriteRowEnabled(true, true, "marked", false, false)
                        && AsmrFormatKt.favoriteRowEnabled(true, true, null, false, true),
                "收藏行文案与可用性");
        // v25（0.2.8）：音频总时长格式化（秒 → X.Xh；<=0 不显示）。
        check("v25.duration.label",
                "".equals(AsmrFormatKt.durationLabel(0L))
                        && "".equals(AsmrFormatKt.durationLabel(-5L))
                        && "0.8h".equals(AsmrFormatKt.durationLabel(2880L))
                        && "15.5h".equals(AsmrFormatKt.durationLabel(55800L))
                        && "2.0h".equals(AsmrFormatKt.durationLabel(7200L)),
                "总时长格式化（0/负/0.8h/15.5h/整小时）");
        check("v6.plugin.clear-cache", method(loadClass(loader,
                        "io.github.saltasmr.plugin.AsmrPlugin"), "clearCache") != null,
                "AsmrPlugin.clearCache()");
        check("v6.abi.local-track",
                loadClass(loader, "io.github.saltasmr.media.AsmrLocalTrack") != null,
                "AsmrLocalTrack record");
        Class<?> playbackType = loadClass(loader, "io.github.saltasmr.playback.AsmrPlayback");
        check("v6.abi.play-local", playbackType != null
                        && method(playbackType, "playLocal", List.class, int.class) != null,
                "AsmrPlayback.playLocal(List,int)");
        Class<?> lyricsType = loadClass(loader, "io.github.saltasmr.lyrics.AsmrLyrics");
        check("v6.abi.lyrics-local", lyricsType != null
                        && method(lyricsType, "toLrc", String.class) != null
                        && method(lyricsType, "registerLocalLyrics", String.class, String.class) != null,
                "AsmrLyrics.toLrc/registerLocalLyrics");
        Class<?> apiType = loadClass(loader, "io.github.saltasmr.asmr.AsmrApi");
        check("v6.abi.download-to", apiType != null
                        && method(apiType, "downloadTo", String.class, Path.class,
                        loadClass(loader, "io.github.saltasmr.asmr.AsmrApi$DownloadProgress")) != null,
                "AsmrApi.downloadTo");

        // v8 UI 依赖的反射桥（task-20 未合并时也要存在，供 UI 回退）。
        if (serviceClass != null) {
            Class<?> workType = loadClass(loader, "io.github.saltasmr.asmr.AsmrWork");
            check("v8.service.create-playlist",
                    method(serviceClass, "supportsCreatePlaylist") != null
                            && method(serviceClass, "createPlaylist", String.class) != null,
                    "supportsCreatePlaylist/createPlaylist");
            check("v8.service.circle-works",
                    method(serviceClass, "supportsCircleWorks") != null
                            && method(serviceClass, "circleWorks", long.class, int.class) != null,
                    "supportsCircleWorks/circleWorks");
            check("v8.service.va-works",
                    method(serviceClass, "supportsVaWorks") != null
                            && method(serviceClass, "vaWorks", String.class, int.class) != null,
                    "supportsVaWorks/vaWorks");
            check("v8.service.work-source", workType != null
                            && method(serviceClass, "workSourceId", workType) != null
                            && method(serviceClass, "workCircleId", workType) != null,
                    "workSourceId/workCircleId");
        }


        // ------------------------------------------------------------------
        // Kotlin/Compose 产物（由 build.ps1 的 K2JVMCompiler 步骤生成）
        // ------------------------------------------------------------------
        if (requireKotlin) {
            Class<?> content = loadClass(loader, "io.github.saltasmr.nativeui.AsmrNativeContent");
            Class<?> sidebarList = loadClass(loader, "io.github.saltasmr.nativeui.AsmrSidebarListContent");
            check("kotlin.native-content", content != null,
                    "AsmrNativeContent (Kotlin page wrapper)");
            check("kotlin.provider", content != null
                    && method(content, "provider", nativeUi, Object.class) != null
                    && Modifier.isStatic(method(content, "provider", nativeUi, Object.class).getModifiers()),
                    "static Object provider(NativeUi, Object)");
            for (Object[] entry : new Object[][]{
                    {"sidebar-row", sidebarList}}) {
                Class<?> hookType = (Class<?>) entry[1];
                check("kotlin.hook/" + entry[0], hookType != null && hook != null
                        && hook.isAssignableFrom(hookType), "extends ComposableHook");
                check("kotlin.ctor/" + entry[0], hookType != null
                        && constructor(hookType, nativeUi) != null, "constructor(NativeUi)");
            }
            check("kotlin.page", loadClass(loader, "io.github.saltasmr.nativeui.AsmrPageKt") != null,
                    "AsmrPageKt (Compose page)");
        } else {
            System.out.println("[SKIP] Kotlin/Compose artifacts (--no-kotlin)");
        }

        finish();
    }

    // ------------------------------------------------------------------
    // 断言
    // ------------------------------------------------------------------

    private static synchronized void check(String name, boolean ok, String detail) {
        checks++;
        if (ok) {
            System.out.println("[PASS] " + name + (detail == null || detail.isEmpty() ? "" : " (" + detail + ")"));
        } else {
            failures++;
            failedNames.add(name);
            System.out.println("[FAIL] " + name + (detail == null || detail.isEmpty() ? "" : " (" + detail + ")"));
        }
    }

    private static void finish() {
        System.out.println();
        System.out.println("NativeUiAbiProbe: " + (checks - failures) + "/" + checks + " checks passed.");
        if (failures > 0) {
            System.out.println("FAILED: " + String.join(", ", failedNames));
            System.exit(1);
        }
        System.out.println("ALL NATIVE UI ABI CHECKS PASSED");
    }

    // ------------------------------------------------------------------
    // 反射/资源工具（全部只读，不初始化宿主类）
    // ------------------------------------------------------------------

    private static Properties loadProfile() {
        Properties pins = new Properties();
        try (InputStream input = NativeUiAbiProbe.class.getResourceAsStream(PROFILE)) {
            if (input == null) {
                return null;
            }
            pins.load(input);
            return pins;
        } catch (IOException failure) {
            return null;
        }
    }

    private static Class<?> loadClass(ClassLoader loader, String name) {
        try {
            return Class.forName(name, false, loader);
        } catch (ClassNotFoundException | LinkageError | RuntimeException failure) {
            return null;
        }
    }

    /** 读取 classpath 资源文本（用于校验 preference_config.json 的 v5 配置项）。 */
    private static String resourceText(ClassLoader loader, String name) {
        if (loader == null || name == null) {
            return null;
        }
        try (InputStream input = loader.getResourceAsStream(name)) {
            if (input == null) {
                return null;
            }
            return new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException failure) {
            return null;
        }
    }

    /** 判断 class 文件常量池是否包含某个内部类名（不初始化/不加载额外类）。 */
    private static boolean constantPoolContains(Class<?> type, String needle) {
        if (type == null || needle == null) {
            return false;
        }
        String resource = type.getName().replace('.', '/') + ".class";
        ClassLoader owner = type.getClassLoader();
        try (InputStream input = owner == null
                ? ClassLoader.getSystemResourceAsStream(resource)
                : owner.getResourceAsStream(resource)) {
            if (input == null) {
                return false;
            }
            byte[] bytes = input.readAllBytes();
            return new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1).contains(needle);
        } catch (IOException | RuntimeException failure) {
            return false;
        }
    }

    private static String sha256(ClassLoader loader, String className) {
        try (InputStream input = loader.getResourceAsStream(className.replace('.', '/') + ".class")) {
            if (input == null) {
                return null;
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read > 0) {
                    digest.update(buffer, 0, read);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException | NoSuchAlgorithmException failure) {
            return null;
        }
    }

    private static Field field(Class<?> owner, String name) {
        try {
            return owner.getField(name);
        } catch (NoSuchFieldException missing) {
            try {
                return owner.getDeclaredField(name);
            } catch (NoSuchFieldException absent) {
                return null;
            }
        }
    }

    private static boolean writable(Field field) {
        try {
            return field.trySetAccessible();
        } catch (RuntimeException failure) {
            return false;
        }
    }

    private static Method method(Class<?> owner, String name, Class<?>... parameters) {
        if (owner == null) {
            return null;
        }
        for (Class<?> parameter : parameters) {
            if (parameter == null) {
                return null;
            }
        }
        try {
            return owner.getMethod(name, parameters);
        } catch (NoSuchMethodException missing) {
            try {
                return owner.getDeclaredMethod(name, parameters);
            } catch (NoSuchMethodException absent) {
                return null;
            }
        }
    }

    private static Constructor<?> constructor(Class<?> owner, Class<?>... parameters) {
        if (owner == null) {
            return null;
        }
        try {
            return owner.getConstructor(parameters);
        } catch (NoSuchMethodException missing) {
            return null;
        }
    }

    /** v20：反射调用 static long 方法（失败返回 Long.MIN_VALUE，便于断言失败而非崩溃）。 */
    private static long invokeLong(Method method, Object... args) {
        if (method == null) {
            return Long.MIN_VALUE;
        }
        try {
            Object value = method.invoke(null, args);
            return value instanceof Number number ? number.longValue() : Long.MIN_VALUE;
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return Long.MIN_VALUE;
        }
    }

    private static String methodDetail(Method method) {
        StringBuilder result = new StringBuilder(method.getName()).append('(');
        Class<?>[] parameters = method.getParameterTypes();
        for (int index = 0; index < parameters.length; index++) {
            if (index > 0) {
                result.append(", ");
            }
            result.append(esc(parameters[index].getSimpleName()));
        }
        return result.append(')').toString();
    }

    private static String shortHash(String hash) {
        return hash.substring(0, 12) + "…";
    }

    private static String esc(String value) {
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
