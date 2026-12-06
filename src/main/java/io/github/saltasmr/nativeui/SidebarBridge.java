/*
 * Salt ASMR One - native UI integration.
 *
 * Ported and simplified from Salt Extend Online (https://github.com/YGHFv/Salt-Extend-Online),
 * Copyright (C) Salt Extend Online contributors, GNU GPL v3.0.
 * Rewritten for Salt ASMR One: one titlebar icon button plus one native sidebar row,
 * no cloud-playlist / multi-platform sidebar entries.
 */
package io.github.saltasmr.nativeui;

import androidx.compose.runtime.Composer;
import androidx.compose.runtime.CompositionLocal;
import androidx.compose.runtime.MutableState;
import androidx.compose.runtime.SnapshotStateKt;
import androidx.compose.ui.Modifier;
import androidx.compose.ui.layout.LayoutCoordinates;
import androidx.compose.ui.node.LayoutNode;
import androidx.compose.ui.node.NodeCoordinator;
import com.xuncorp.spw.workshop.api.hook.ComposableHook;
import com.xuncorp.spw.workshop.api.hook.HookHandle;
import com.xuncorp.spw.workshop.api.hook.HookRegistrar;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import kotlin.Unit;
import kotlin.jvm.functions.Function0;
import kotlin.jvm.functions.Function3;

/**
 * Salt 原生标题栏/侧边栏注入点（Salt Player 1.20.0 Windows/Steam）。
 *
 * <p>三个 Hook，全部是“调用点之后追加内容”，不替换宿主原有界面：</p>
 * <ol>
 *   <li>{@link #CAPTION} 的标题栏按钮渲染之后，量取侧边栏折叠按钮的真实位置（anchor）；</li>
 *   <li>{@link #TITLEBAR} 渲染之后，在 anchor 右侧追加一个 ASMR.ONE 图标按钮（折叠侧边栏模式下可见）；</li>
 *   <li>{@link #SIDEBAR} 的“音乐库”条目之后追加一个 ASMR.ONE 原生行（侧边栏展开模式下可见）。</li>
 * </ol>
 *
 * <p>混淆名、方法名、参数列表全部与参考实现 1.20.0 profile 一致；宿主 class 归档 SHA-256 已经
 * 校验（{@link NativeUi#verify(ClassLoader)}）。</p>
 */
public final class SidebarBridge implements AutoCloseable {

    /** 标题栏内的 caption 条目（侧边栏折叠按钮由它渲染）。 */
    public static final String CAPTION = "com.xuncorp.voxzen.ui.component.\u0529";
    /** 侧边栏折叠/展开按钮 composable。 */
    public static final String TOGGLE = "androidx.compose.ui.\u0162";
    /** 窗口标题栏。 */
    public static final String TITLEBAR = "androidx.compose.ui.\u04b9";
    /** 窗口内容 composable（TITLEBAR 的调用方）。 */
    public static final String WINDOW = "androidx.compose.ui.\u090e";
    /** TITLEBAR 方法的参数类型（不含 Composer 与 mask）。 */
    public static final List<String> TITLE_PARAMETERS = List.of(
            "androidx.compose.ui.\u10fa", "androidx.compose.ui.\u0177",
            "androidx.compose.ui.\u05d4", "androidx.compose.ui.Modifier");
    /** CAPTION 方法的参数类型（不含 Composer 与 mask）。 */
    public static final List<String> PARAMETERS = List.of(
            "kotlin.jvm.functions.Function0", "java.lang.String",
            "androidx.compose.ui.graphics.painter.Painter", "androidx.compose.ui.Modifier", "boolean",
            "java.lang.String", "float", "long",
            "androidx.compose.foundation.layout.PaddingValues", "androidx.compose.ui.Modifier");

    /** 锚点：caption 条目在 root 坐标系中的位置与尺寸（v5 增加尺寸，用于对齐 20dp 图标）。 */
    public record Anchor(float x, float y, float width, float height) {
        /** 兼容旧调用：只有位置时尺寸记 0。 */
        public Anchor(float x, float y) {
            this(x, y, 0f, 0f);
        }
    }

    private final ClassLoader host;
    private final Method iconCaption;
    private final float captionWidth;
    private final float captionHeight;
    private final float titleHeight;
    private final MutableState<Object> anchor =
            SnapshotStateKt.mutableStateOf(null, SnapshotStateKt.structuralEqualityPolicy());
    private final AtomicInteger renders = new AtomicInteger();
    private final MutableState<Object> enabled =
            SnapshotStateKt.mutableStateOf(Boolean.FALSE, SnapshotStateKt.structuralEqualityPolicy());
    private volatile HookHandle anchorHandle;
    private volatile HookHandle titleHandle;
    private volatile HookHandle sidebarHandle;
    private volatile String anchorFailure = "none";
    private volatile String titleFailure = "none";
    private volatile String sidebarFailure = "none";
    private volatile boolean closed;

    public SidebarBridge(ClassLoader host) throws ReflectiveOperationException {
        this.host = host;
        Class<?> caption = type(host, CAPTION);
        this.iconCaption = caption.getMethod("\u037f", Function0.class, String.class, Modifier.class,
                boolean.class, String.class, float.class, Function3.class, Composer.class, int.class, int.class);
        Class<?> metrics = type(host, "androidx.compose.ui.\u021a");
        this.captionWidth = (float) metrics.getMethod("\u052a").invoke(null);
        this.captionHeight = (float) metrics.getMethod("\u0529").invoke(null);
        this.titleHeight = (float) metrics.getMethod("\u037f").invoke(null);
        if (!Float.isFinite(captionWidth) || captionWidth <= 0f
                || !Float.isFinite(captionHeight) || captionHeight <= 0f
                || !Float.isFinite(titleHeight) || titleHeight <= 0f) {
            throw new NoSuchMethodException("不支持的 Salt 标题栏度量");
        }
        NativeUiLog.log("sidebar: metrics captionWidth=" + captionWidth
                + ", captionHeight=" + captionHeight + ", titleHeight=" + titleHeight);
        if (captionWidth < 16f || captionWidth > 100f) {
            NativeUiLog.log("sidebar: captionWidth outside the known 16..100 range; "
                    + "icon offset may look unusual but installation continues");
        }
    }

    private static Class<?> type(ClassLoader loader, String name) throws ClassNotFoundException {
        return Class.forName(name, false, loader);
    }

    /**
     * 注册原生入口（v6：只保留侧边栏行）。
     *
     * <p>v6 起**不再安装标题栏图标 / caption anchor Hook**：用户反馈标题栏图标行为不可靠，
     * 入口统一由侧栏行 + ASMR 页面内按钮提供。标题栏相关的宿主类/常量仍保留用于 ABI 校验，
     * 但运行期不再注入。</p>
     */
    public synchronized void install(HookRegistrar hooks, NativeUi owner) throws ReflectiveOperationException {
        if (closed || sidebarHandle != null) {
            return;
        }
        NativeUiLog.section("sidebar hooks");
        ComposableHook sidebarContent = hook("AsmrSidebarListContent", owner);
        NativeUiLog.log("sidebar: Kotlin hook instantiated (v6: titlebar/caption hooks disabled)");
        // 侧栏行 Hook：参考实现在本机实测可用；额外尝试一个方法名变体作为兜底。
        sidebarHandle = installSidebarRow(hooks, sidebarContent, "\u037f");
        if (sidebarHandle == null) {
            sidebarHandle = installSidebarRow(hooks, sidebarContent, "\u0528");
        }
        if (sidebarHandle == null) {
            close();
            throw new NoSuchMethodException("不支持的 Salt 侧边栏行 Hook（详见 native-ui.log）");
        }
        enabled.setValue(Boolean.TRUE);
        NativeUiLog.log("sidebar: installed (v6: titlebar=false, sidebarRow=" + (sidebarHandle != null) + ")");
    }

    private HookHandle installSidebarRow(HookRegistrar hooks, ComposableHook content, String method) {
        try {
            List<String> parameters = List.of(NativeUi.ROUTE_ITEM);
            HookHandle handle = hooks.afterComposable(NativeUi.SIDEBAR, method, NativeUi.SIDEBAR_CALL,
                    parameters, 50, content);
            sidebarFailure = "none";
            NativeUiLog.log("sidebar: row hook OK (method=" + NativeUi.esc(method)
                    + ", caller=" + NativeUi.esc(NativeUi.SIDEBAR_CALL)
                    + ", params=" + NativeUi.ROUTE_ITEM + ")");
            return handle;
        } catch (RuntimeException | LinkageError failure) {
            sidebarFailure = failure.getClass().getSimpleName();
            NativeUiLog.warn("sidebar: row hook FAILED (method=" + NativeUi.esc(method) + ")", failure);
            return null;
        }
    }

    private ComposableHook hook(String simpleName, NativeUi owner) throws ReflectiveOperationException {
        Class<?> type = Class.forName("io.github.saltasmr.nativeui." + simpleName, true, getClass().getClassLoader());
        return (ComposableHook) type.getConstructor(NativeUi.class).newInstance(owner);
    }

    // ------------------------------------------------------------------
    // 供 Kotlin Hook 使用的窄接口
    // ------------------------------------------------------------------

    public boolean enabled() {
        return !closed && Boolean.TRUE.equals(enabled.getValue());
    }

    public void enabled(boolean value) {
        if (!closed) {
            enabled.setValue(Boolean.valueOf(value));
        }
    }

    /** 当前锚点；titlebar 内容在 anchor 未测量前不渲染。 */
    public Anchor anchor() {
        Object value = anchor.getValue();
        return value instanceof Anchor current ? current : null;
    }

    public void anchor(Anchor value) {
        if (!closed) {
            anchor.setValue(value);
        }
    }

    public float captionWidth() {
        return captionWidth;
    }

    public float captionHeight() {
        return captionHeight;
    }

    public float titleHeight() {
        return titleHeight;
    }

    public void rendered() {
        renders.incrementAndGet();
    }

    /** 调用宿主原生 caption 图标按钮（带 hover/press 效果），不重画 Salt 的按钮。 */
    public void button(String label, Modifier modifier, Function0<Unit> action, Object icon, Composer composer) {
        // v5：改用宿主 measured captionHeight 作为按钮尺寸（原先硬编码 40f 会与相邻按钮不齐）。
        float size = captionHeight > 0f ? captionHeight : 40f;
        invoke(iconCaption, null, action, label, modifier, true, null, size, icon, composer, 0, 16);
    }

    /**
     * 找到 anchor 标记之前的原生 caption 条目坐标。
     *
     * <p>after 内容与 caption 条目是兄弟节点；零尺寸标记自身的 y 会被原生 caption 行居中
     * 方式影响，因此沿父 LayoutNode 向前找第一个有子节点的兄弟（真实 caption 条目）。</p>
     */
    public LayoutCoordinates captionCoordinates(Object marker) {
        if (!(marker instanceof NodeCoordinator coordinates)) {
            return null;
        }
        LayoutNode layoutNode = coordinates.getLayoutNode();
        LayoutNode parent = layoutNode.getParent$org_jetbrains_compose_ui_ui();
        if (parent == null) {
            return null;
        }
        List<LayoutNode> children = parent.getChildren$org_jetbrains_compose_ui_ui();
        int index = children.indexOf(layoutNode);
        for (int i = index - 1; i >= 0; i--) {
            LayoutNode candidate = children.get(i);
            if (!candidate.getChildren$org_jetbrains_compose_ui_ui().isEmpty()) {
                return candidate.getOuterCoordinator$org_jetbrains_compose_ui_ui();
            }
        }
        return null;
    }

    public String diagnostics() {
        return "enabled=" + enabled() + "/titlebarHook=" + (titleHandle != null) + "/sidebarRowHook="
                + (sidebarHandle != null) + "/anchorHook=" + (anchorHandle != null)
                + "/renders=" + renders.get()
                + "/v6.titlebarDisabled=true"
                + "/sidebarFailure=" + sidebarFailure + "/metrics="
                + captionWidth + "," + captionHeight + "," + titleHeight;
    }

    /** 诊断用：是否至少有一个可见入口 Hook（v6 只剩侧栏行）。 */
    public boolean hasEntry() {
        return !closed && sidebarHandle != null;
    }

    public boolean titlebarHookInstalled() {
        return titleHandle != null;
    }

    public boolean sidebarRowHookInstalled() {
        return sidebarHandle != null;
    }

    public boolean anchorHookInstalled() {
        return anchorHandle != null;
    }

    private static Object invoke(Method method, Object receiver, Object... args) {
        try {
            return method.invoke(receiver, args);
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException error) {
                throw error;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("Salt 原生侧边栏调用失败", cause);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Salt 原生侧边栏绑定失败", failure);
        }
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        enabled.setValue(Boolean.FALSE);
        anchor.setValue(null);
        NativeUiLog.log("sidebar: closing hooks (renders=" + renders.get() + ")");
        HookHandle handle = titleHandle;
        titleHandle = null;
        if (handle != null) {
            try {
                handle.close();
            } catch (RuntimeException ignored) {
                // 宿主停用时也会回收插件 Hook，这里只做尽力清理。
            }
        }
        HookHandle anchorHook = anchorHandle;
        anchorHandle = null;
        if (anchorHook != null) {
            try {
                anchorHook.close();
            } catch (RuntimeException ignored) {
                // 同上。
            }
        }
        HookHandle sidebarHook = sidebarHandle;
        sidebarHandle = null;
        if (sidebarHook != null) {
            try {
                sidebarHook.close();
            } catch (RuntimeException ignored) {
                // 同上。
            }
        }
    }
}
