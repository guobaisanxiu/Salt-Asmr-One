/*
 * Salt ASMR One - v23 UI formatting / sorting rules (pure helpers, unit-testable).
 */
package io.github.saltasmr.nativeui

/**
 * v23：排序选项（order 键 → 显示文本），顺序与 UI 一致。
 *
 * <p>服务端实测支持 create_date / release / dl_count / price / rate_average_2dp / nsfw；
 * nsfw 排序 = 按年龄分级（全年龄优先）。</p>
 */
private val ORDER_ENTRIES: List<Pair<String, String>> = listOf(
    "create_date" to "最新收录",
    "release" to "发售日期",
    "dl_count" to "销量",
    "price" to "价格",
    "rate_average_2dp" to "评价",
    "nsfw" to "年龄分级",
)

/** v23：排序选项（每次返回不可变副本，避免调用方修改内部状态）。 */
fun orderOptions(): List<Pair<String, String>> = ArrayList(ORDER_ENTRIES)

/** v23：是否强制方向（评价只能倒序、年龄分级只能顺序）。 */
fun directionLocked(order: String): Boolean =
    order == "rate_average_2dp" || order == "nsfw"

/**
 * v23：把方向修正为该排序允许的值。
 *
 * <p>评价(rate_average_2dp) 只支持 desc；年龄分级(nsfw) 只支持 asc；其它保持用户选择。</p>
 */
fun normalizeDirection(order: String, ascending: Boolean): Boolean = when (order) {
    "rate_average_2dp" -> false
    "nsfw" -> true
    else -> ascending
}

/** v23：方向按钮文本。 */
fun directionLabel(ascending: Boolean): String =
    if (ascending) "顺序 ↑" else "倒序 ↓"

/**
 * v23：年龄分级徽标文本。
 *
 * <p>ageCategory 映射：adult→R18；general/all/all_ages→全年龄；含 r15→R15；其它非空原样；
 * 为空时回退 nsfw ? R18 : 全年龄。</p>
 */
fun ageCategoryLabel(ageCategory: String?, nsfw: Boolean): String {
    val text = ageCategory ?: ""
    val normalized = text.trim().lowercase()
    if (normalized.isEmpty()) {
        return if (nsfw) "R18" else "全年龄"
    }
    if (normalized.contains("r15")) {
        return "R15"
    }
    return when (normalized) {
        "adult" -> "R18"
        "general", "all", "all_ages" -> "全年龄"
        else -> text.trim()
    }
}

/** v23：价格文案（<0 未知、0 免费、否则 ¥N）。 */
fun priceLabel(price: Long): String = when {
    price < 0L -> "未知"
    price == 0L -> "免费"
    else -> "¥" + price
}

/** v23：千分位数字（销量等），不引入新依赖。 */
fun countLabel(count: Long): String {
    val negative = count < 0L
    var value = if (negative) -count else count
    val builder = StringBuilder()
    var digits = 0
    while (value > 0L) {
        if (digits > 0 && digits % 3 == 0) {
            builder.append(',')
        }
        builder.append(('0' + (value % 10L).toInt()))
        value /= 10L
        digits++
    }
    if (builder.isEmpty()) {
        return "0"
    }
    builder.reverse()
    if (negative) {
        builder.insert(0, '-')
    }
    return builder.toString()
}

/**
 * v24：页码输入框解析 + clamp（超范围 clamp，无有效数字返回 null）。
 *
 * @param text       输入框内容
 * @param totalPages 总页数（≤0 时按 1 处理）
 */
fun clampJumpPage(text: String, totalPages: Int): Int? {
    val value = text.trim().toIntOrNull() ?: return null
    val max = if (totalPages > 0) totalPages else 1
    return value.coerceIn(1, max)
}

/** v24：页码输入框宽度（dp）：44–64dp，随输入位数变宽。 */
fun pageInputWidthDp(textLength: Int): Int {
    val safe = if (textLength < 0) 0 else textLength
    return (44 + safe * 6).coerceIn(44, 64)
}

/** v25：标签关联搜索的 scope 标题（"标签：" + 去空白标签）。 */
fun tagScopeTitle(tag: String?): String {
    val text = tag?.trim() ?: ""
    return "标签：" + text
}

/** v25：标签关联搜索关键词（空/空白标签返回空串，调用方据此忽略点击）。 */
fun tagSearchKeyword(tag: String?): String {
    return if (tag == null) "" else tag.trim()
}

/**
 * v25：收藏置顶行文案。
 *
 * @param loggedIn      是否已登录
 * @param marksAvailable 收藏/标记接口是否可用
 * @param progress      当前 progress（marked=已收藏）
 * @param busy          是否正在更新
 */
fun favoriteRowLabel(
    loggedIn: Boolean,
    marksAvailable: Boolean,
    progress: String?,
    busy: Boolean,
): String = when {
    !loggedIn -> "登录后可加入收藏"
    !marksAvailable -> "收藏接口准备中"
    busy -> "正在更新收藏…"
    progress == "marked" -> "已收藏"
    else -> "加入收藏"
}

/** v25：收藏置顶行是否可点击（接口不可用/更新中禁用；未登录可点去登录；已收藏需取消接口可用）。 */
fun favoriteRowEnabled(
    loggedIn: Boolean,
    marksAvailable: Boolean,
    progress: String?,
    busy: Boolean,
    removalAvailable: Boolean,
): Boolean = when {
    !loggedIn -> true
    !marksAvailable -> false
    busy -> false
    progress == "marked" -> removalAvailable
    else -> true
}

/** v25（0.2.8）：音频总时长文本（秒 → `X.Xh`，<=0 或未知返回空串不显示）。 */
fun durationLabel(seconds: Long): String {
    if (seconds <= 0L) {
        return ""
    }
    val hours = seconds.toDouble() / 3600.0
    return String.format(java.util.Locale.US, "%.1fh", hours)
}
