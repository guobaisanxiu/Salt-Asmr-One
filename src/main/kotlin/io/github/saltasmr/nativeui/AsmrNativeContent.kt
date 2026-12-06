/*
 * Salt ASMR One - native UI integration.
 *
 * Ported and simplified from Salt Extend Online (https://github.com/YGHFv/Salt-Extend-Online),
 * Copyright (C) Salt Extend Online contributors, GNU GPL v3.0.
 * Rewritten for Salt ASMR One: one route, one page, no second Compose runtime.
 */

@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class,
)

package io.github.saltasmr.nativeui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.currentComposer

/**
 * Salt 导航内容 lambda 的包装：本插件路由渲染 [AsmrPage]，其它路由原样交还宿主。
 *
 * <p>宿主在导航内容 lambda 单例里保存了一个 ComposableLambdaImpl；Java 侧
 * [PageContentBinding] 只替换它的 `_block`。这里返回的 lambda 会被 Compose 编译器包成
 * 可组合 lambda，Java 侧负责取出原始函数体。</p>
 *
 * <p>这个包装会在宿主显示任何插件配置页（ModConfigContent）时执行，因此也是捕获 Salt
 * 导航器的最佳时机：用户打开本插件配置页或别的插件配置页后，`openPage` 就能立即原生导航。</p>
 */
object AsmrNativeContent {
    @JvmStatic
    @Suppress("UNCHECKED_CAST")
    fun provider(ui: NativeUi, original: Any): Any {
        val fallback = original as @Composable (Any) -> Unit
        val content: @Composable (Any) -> Unit = { route ->
            // v4：先判路由，绝不因为“自身绑定被覆盖”把宿主/其它插件的页面替换成我们的提示页。
            // 非本插件路由一律无条件 fallback（宿主自己的 ModConfigContent 配置页也走这里）。
            if (!ui.isOurRoute(route)) {
                ui.noteRender("page-content")
                if (ui.isHostConfigRoute(route)) {
                    ui.noteRender("host-config-page")
                }
                fallback(route)
            } else {
                ui.noteRender("our-page")
                // 只有本插件页面才进入我们的渲染分支，并在此处捕获导航器。
                ui.navigator(currentComposer)
                if (ui.renderable()) {
                    AsmrPage(ui)
                } else {
                    NativePageUnavailable(ui)
                }
            }
        }
        return content
    }
}
