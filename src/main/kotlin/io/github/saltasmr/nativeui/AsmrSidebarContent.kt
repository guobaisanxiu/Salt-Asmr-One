/*
 * Salt ASMR One - native UI integration.
 *
 * Ported and simplified from Salt Extend Online (https://github.com/YGHFv/Salt-Extend-Online),
 * Copyright (C) Salt Extend Online contributors, GNU GPL v3.0.
 * Rewritten for Salt ASMR One: one native sidebar row under "音乐库".
 *
 * v6: the titlebar icon (and the caption anchor measuring it) was removed because the user
 * reported its behaviour as unreliable. The sidebar row and the in-page "返回当前播放" button
 * are the only entry points now.
 */

@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class,
)

package io.github.saltasmr.nativeui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.currentComposer
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.xuncorp.spw.workshop.api.hook.ComposableHook
import com.xuncorp.spw.workshop.api.hook.UiHookCall

/**
 * 在 Salt 侧边栏“音乐库”条目之后追加一个 ASMR.ONE 原生行。
 *
 * <p>复用宿主原生行组件（图标插槽 + 字体），因此深浅色、间距与宿主一致。
 * 这是 v6 之后唯一常驻的原生入口；页面内另有「返回当前播放」等按钮。</p>
 */
class AsmrSidebarListContent(private val ui: NativeUi) : ComposableHook() {
    @Composable
    override fun Content(call: UiHookCall) {
        if (!ui.renderable()) return
        val item = call.getArgument(0) ?: return
        if (!ui.isMusicLibrary(item)) return
        ui.navigator(currentComposer)
        ui.noteRender("sidebar-row")
        val icon: @Composable BoxScope.() -> Unit = { AsmrGlyph(ui, 18.dp) }
        ui.row(
            "ASMR.ONE",
            ui.isPageSelected(),
            Modifier.fillMaxWidth().clickable { ui.openPage() },
            icon,
            currentComposer,
        )
    }
}

/** 简单 ASMR 图形：耳机头梁 + 左右耳罩 + 中间声波点，不依赖宿主资源。 */
@Composable
internal fun AsmrGlyph(ui: NativeUi, sizeDp: androidx.compose.ui.unit.Dp) {
    val palette = ui.palette(currentComposer)
    val accent = Color(palette.accent().toULong())
    val text = Color(palette.text().toULong())
    Canvas(Modifier.size(sizeDp)) {
        val width = this.size.width
        val height = this.size.height
        val stroke = width * 0.10f
        drawArc(
            color = accent,
            startAngle = 180f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(width * 0.14f, height * 0.22f),
            size = Size(width * 0.72f, height * 0.60f),
            style = Stroke(width = stroke, cap = StrokeCap.Round),
        )
        drawLine(
            color = accent,
            start = Offset(width * 0.16f, height * 0.50f),
            end = Offset(width * 0.16f, height * 0.72f),
            strokeWidth = stroke * 1.5f,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = accent,
            start = Offset(width * 0.84f, height * 0.50f),
            end = Offset(width * 0.84f, height * 0.72f),
            strokeWidth = stroke * 1.5f,
            cap = StrokeCap.Round,
        )
        drawCircle(color = text, radius = stroke * 0.9f, center = Offset(width * 0.50f, height * 0.64f))
    }
}
