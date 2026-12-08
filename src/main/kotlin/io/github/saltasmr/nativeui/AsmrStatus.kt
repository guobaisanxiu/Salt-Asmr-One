/*
 * Salt ASMR One - v23 status/toast pure helpers (unit-testable without Compose).
 */
package io.github.saltasmr.nativeui

/** v23：相同 toast 文本的节流窗口（毫秒）。 */
const val TOAST_THROTTLE_MS: Long = 800L

/**
 * v23：异步任务完成时是否允许写状态。
 *
 * <p>任务启动时记录当时的 statusSeq；完成时只有序列号未变（用户没有触发新的状态更新）
 * 才允许写结果，防止旧任务覆盖新状态。</p>
 */
fun statusWriteAllowed(startSeq: Int, currentSeq: Int): Boolean = startSeq == currentSeq

/**
 * v23：切换 Tab 的底部提示文案。
 *
 * @param tabLabel 目标 Tab 显示名（浏览 / 收藏 / 歌单 / 历史浏览 / 已下载 / 本地字幕）
 * @param fromDeep 是否从详情 / 关联搜索（scope）返回
 */
fun tabSwitchStatus(tabLabel: String, fromDeep: Boolean): String =
    if (fromDeep) {
        "已返回" + tabLabel + "列表"
    } else {
        "已切换到：" + tabLabel
    }

/**
 * v23：toast 节流判定。
 *
 * @param lastMessage   上一条已显示的消息（null=还没显示过）
 * @param lastAtMillis  上一条显示时间
 * @param message       本次消息（null/空白不显示）
 * @param error         错误提示：不受节流限制，始终显示
 * @param nowMillis     当前时间
 * @param windowMillis  节流窗口（相同消息在该窗口内不重复）
 * @return 是否应显示本次 toast
 */
fun toastAllowed(
    lastMessage: String?,
    lastAtMillis: Long,
    message: String?,
    error: Boolean,
    nowMillis: Long,
    windowMillis: Long,
): Boolean {
    if (message == null || message.isBlank()) {
        return false
    }
    if (error) {
        return true
    }
    if (lastMessage == null || lastMessage != message) {
        return true
    }
    if (windowMillis <= 0L) {
        return true
    }
    return nowMillis - lastAtMillis >= windowMillis
}

private object ToastThrottleState {
    private var lastMessage: String? = null
    private var lastAt: Long = 0L

    @Synchronized
    fun allow(message: String, error: Boolean): Boolean {
        val now = System.currentTimeMillis()
        val allowed = toastAllowed(lastMessage, lastAt, message, error, now, TOAST_THROTTLE_MS)
        if (allowed) {
            lastMessage = message
            lastAt = now
        }
        return allowed
    }
}

/**
 * v23：统一 toast 入口（相同消息 800ms 内不重复；错误提示始终显示）。
 *
 * <p>页面内高频操作和子组件（RJ 复制、页码跳转等）都走这里，避免 toast 排队刷屏。</p>
 */
fun toastThrottled(ui: NativeUi, message: String, error: Boolean) {
    if (ToastThrottleState.allow(message, error)) {
        ui.toast(message, error)
    }
}