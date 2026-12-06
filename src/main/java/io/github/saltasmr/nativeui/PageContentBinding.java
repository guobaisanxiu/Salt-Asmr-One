/*
 * Salt ASMR One - native UI integration.
 *
 * Ported and simplified from Salt Extend Online (https://github.com/YGHFv/Salt-Extend-Online),
 * Copyright (C) Salt Extend Online contributors, GNU GPL v3.0.
 * Rewritten for Salt ASMR One: only one page lambda is replaced, no second Compose runtime.
 */
package io.github.saltasmr.nativeui;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * 可逆地替换 Salt 导航内容 lambda 的 {@code _block}，让本插件的路由渲染自己的页面。
 *
 * <p>不是方法 Hook，也不启动第二套 Compose 运行时：宿主在导航内容 lambda 的单例里保存了一个
 * {@code ComposableLambdaImpl}，这里只替换它的 {@code _block} 字段，并在停用时恢复。</p>
 *
 * <p>宿主入口（Salt Player 1.20.0 Windows/Steam，已经过指纹校验）：</p>
 * <ul>
 *   <li>单例类 {@code com.xuncorp.voxzen.ui.navigation.ComposableSingletons$AppNavigation_desktopKt}</li>
 *   <li>页面 lambda getter {@code getLambda$-2079794870$Voxzen_composeApp}（ModConfigContent 路由的入口）</li>
 *   <li>{@code androidx.compose.runtime.internal.ComposableLambdaImpl#_block} 与 {@code update(Object)}</li>
 * </ul>
 *
 * <p>本类只用 {@code java.base}/{@code java.desktop} 与反射，便于宿主裁剪 JRE 时安全降级。</p>
 */
public final class PageContentBinding implements AutoCloseable {

    /** 保存导航内容 lambda 的宿主单例类。 */
    public static final String SINGLETON =
            "com.xuncorp.voxzen.ui.navigation.ComposableSingletons$AppNavigation_desktopKt";
    /** 该单例里 ModConfigContent 页面 lambda 的 getter。 */
    public static final String GETTER = "getLambda$-2079794870$Voxzen_composeApp";
    /** 宿主 Compose lambda 实现类。 */
    public static final String LAMBDA = "androidx.compose.runtime.internal.ComposableLambdaImpl";

    private final Object slot;
    private final Field block;
    private final Method update;
    private final Function<Object, Object> factory;
    private final BooleanSupplier active;
    private volatile Object original;
    private volatile Object installed;
    private volatile boolean closed;
    private volatile String failure = "none";

    /**
     * @param host    宿主 ClassLoader（{@code WorkshopApi.class.getClassLoader()}）
     * @param factory 用原页面 lambda 构造替换 lambda 的工厂（由 Kotlin 侧 provider 提供）
     * @param active  安装/导航前的可用性判断
     */
    public PageContentBinding(ClassLoader host, Function<Object, Object> factory, BooleanSupplier active)
            throws ReflectiveOperationException {
        this.factory = factory;
        this.active = active;
        NativeUiLog.log("pageBinding: begin (host=" + host + ")");
        Class<?> owner = Class.forName(SINGLETON, true, host);
        this.slot = owner.getMethod(GETTER).invoke(owner.getField("INSTANCE").get(null));
        Class<?> lambda = Class.forName(LAMBDA, false, host);
        if (!lambda.isInstance(slot)) {
            throw new IllegalStateException("不支持的 Salt 页面内容对象");
        }
        this.block = lambda.getDeclaredField("_block");
        this.block.setAccessible(true);
        this.update = lambda.getMethod("update", Object.class);
        NativeUiLog.log("pageBinding: singleton/getter/_block resolved, slot="
                + slot.getClass().getName());
    }

    /** 在 Salt UI 线程（Swing EDT）执行任务；Compose Desktop 的宿主界面运行在 EDT 上。 */
    public static void onUiThread(Runnable task) {
        if (javax.swing.SwingUtilities.isEventDispatchThread()) {
            task.run();
        } else {
            javax.swing.SwingUtilities.invokeLater(task);
        }
    }

    /** 异步安装：调度到 UI 线程，失败只记录原因，不向宿主抛出。 */
    public void install() {
        onUiThread(this::installOnUiThread);
    }

    private void installOnUiThread() {
        if (closed || !active.getAsBoolean()) {
            NativeUiLog.log("pageBinding: install skipped (closed=" + closed
                    + ", active=" + active.getAsBoolean() + ")");
            return;
        }
        try {
            Object current = block.get(slot);
            if (installed != null) {
                if (current != installed) {
                    throw new IllegalStateException("Salt 页面内容已被其它插件改写");
                }
                return;
            }
            Object replacement = callableBlock(factory.apply(current));
            if (replacement == null) {
                throw new IllegalStateException("Kotlin 页面包装不可用");
            }
            original = current;
            update.invoke(slot, replacement);
            installed = replacement;
            failure = "none";
            NativeUiLog.log("pageBinding: installed on UI thread (edt="
                    + javax.swing.SwingUtilities.isEventDispatchThread() + ")");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            failure = error.getClass().getSimpleName();
            NativeUiLog.warn("pageBinding: install failed", error);
        }
    }

    /**
     * Compose 会生成多参数容器；{@code _block} 需要原始函数体而不是容器本身。
     * 若传入的是宿主 lambda 实例，取出它的函数体。
     */
    public Object callableBlock(Object content) {
        try {
            Class<?> lambda = block.getDeclaringClass();
            return lambda.isInstance(content) ? block.get(content) : content;
        } catch (IllegalAccessException error) {
            throw new IllegalStateException("无法读取 Salt 页面内容", error);
        }
    }

    /** 必须在 UI 线程调用：确保替换已生效，否则抛异常交给降级路径。 */
    public void requireInstalled() {
        if (!javax.swing.SwingUtilities.isEventDispatchThread()) {
            throw new IllegalStateException("Salt 页面导航必须在 UI 线程执行");
        }
        installOnUiThread();
        if (!isInstalled()) {
            throw new IllegalStateException("原生页面内容尚未接入（" + failure + "）");
        }
    }

    /** 替换是否仍然生效。 */
    public boolean isInstalled() {
        if (closed || installed == null) {
            return false;
        }
        try {
            return block.get(slot) == installed;
        } catch (IllegalAccessException error) {
            failure = error.getClass().getSimpleName();
            return false;
        }
    }

    /** 最近一次失败的原因（类名），正常时为 {@code none}。 */
    public String failure() {
        return failure;
    }

    /** 诊断文本：是否安装、最近失败原因、是否已关闭。 */
    public String stateText() {
        return "bound=" + isInstalled() + ", failure=" + failure
                + ", closed=" + closed + ", installedObject=" + (installed != null);
    }

    private static boolean same(Object left, Object right) {
        return left == right;
    }

    @Override
    public void close() {
        closed = true;
        onUiThread(() -> {
            try {
                // 不覆盖后来的所有者：只恢复自己装的替换。
                if (installed != null && same(block.get(slot), installed)) {
                    update.invoke(slot, original);
                    NativeUiLog.log("pageBinding: restored original page lambda");
                }
            } catch (ReflectiveOperationException | RuntimeException error) {
                failure = error.getClass().getSimpleName();
                NativeUiLog.warn("pageBinding: restore failed", error);
            }
        });
    }

    /** 兼容参考实现中用于异常包装的小工具。 */
    static RuntimeException wrap(String message, Throwable cause) {
        if (cause instanceof InvocationTargetException invoked) {
            if (invoked.getCause() instanceof RuntimeException failure) {
                return failure;
            }
            if (invoked.getCause() instanceof Error error) {
                throw error;
            }
            return new IllegalStateException(message, invoked.getCause());
        }
        return new IllegalStateException(message, cause);
    }
}
