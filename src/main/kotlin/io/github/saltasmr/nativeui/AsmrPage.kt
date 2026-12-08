/*
 * Salt ASMR One - native UI integration.
 *
 * Written for Salt ASMR One (v4): the native ASMR.ONE page rendered inside Salt's own
 * navigation. v4 adds 收藏 / 歌单 tabs, ASMR.ONE-style search filters, and route-first
 * fallback so host/other-plugin pages are never hijacked.
 * Colors/fonts come from the host SaltTheme palette (via NativeUi.palette), covers are decoded
 * with the host skiko runtime, and every network/IO call runs on Dispatchers.IO.
 */

@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class,
)

package io.github.saltasmr.nativeui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.saltasmr.asmr.AsmrAudioFile
import io.github.saltasmr.asmr.AsmrTextFile
import io.github.saltasmr.asmr.AsmrWork
import io.github.saltasmr.asmr.AsmrWorkDetail
import io.github.saltasmr.lyrics.AsmrLyrics
import io.github.saltasmr.media.AsmrLocalTrack
import io.github.saltasmr.plugin.AsmrDownloads
import io.github.saltasmr.plugin.AsmrHistoryStore
import io.github.saltasmr.plugin.AsmrLocalStore
import io.github.saltasmr.plugin.AsmrService
import io.github.saltasmr.plugin.AsmrSubtitleStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 页面主 Tab。 */
private enum class PageTab(val label: String) {
    BROWSE("浏览"),
    FAVORITES("收藏"),
    PLAYLISTS("歌单"),
    HISTORY("历史浏览"),
    DOWNLOADED("已下载"),
    SUBTITLES("本地字幕"),
}

/** v19：上传字幕时可关联的音频（标题用于按文件名匹配，audioKey 用于落盘，playbackKey 用于立即注册）。 */
private data class SubtitleAudioTarget(
    val title: String,
    val audioKey: String,
    val playbackKey: String,
)

/** v18/v19：上传字幕的关联目标（作品 + 可关联音频列表；音频缺失时退化为作品级）。 */
private data class SubtitleTarget(
    val workId: Long,
    val sourceId: String,
    val workTitle: String,
    val audioTargets: List<SubtitleAudioTarget>,
    val preferredIndex: Int,
)

/** v19：去掉扩展名的文件名（用于把字幕文件名匹配到音频标题）。 */
private fun subtitleFileStem(fileName: String): String {
    val name = fileName.trim()
    val dot = name.lastIndexOf('.')
    if (dot > 0) {
        return name.substring(0, dot).trim()
    }
    return name
}

/** v19：按文件名（去扩展名）匹配音频标题；匹配不到返回 null（由调用方回退首选/工作级）。 */
private fun matchSubtitleAudioTarget(
    targets: List<SubtitleAudioTarget>,
    stem: String,
): SubtitleAudioTarget? {
    if (stem.isBlank()) {
        return null
    }
    var i = 0
    while (i < targets.size) {
        val target = targets[i]
        if (target.title.trim().equals(stem, ignoreCase = true)) {
            return target
        }
        if (subtitleFileStem(target.title).equals(stem, ignoreCase = true)) {
            return target
        }
        i++
    }
    return null
}

/** v19：本地播放封面最大读取字节数（8MB）。 */
private const val MAX_LOCAL_COVER_BYTES = 8L * 1024L * 1024L

/** v19：读取本地作品封面字节（≤8MB；失败/缺失返回 null），带进程内缓存避免每次读盘。 */
private fun readLocalCoverBytes(
    coverPath: String?,
    cache: HashMap<String, ByteArray?>,
): ByteArray? {
    if (coverPath == null || coverPath.isBlank()) {
        return null
    }
    if (cache.containsKey(coverPath)) {
        return cache[coverPath]
    }
    var bytes: ByteArray? = null
    try {
        val path = java.nio.file.Path.of(coverPath)
        if (java.nio.file.Files.isRegularFile(path)) {
            val size = java.nio.file.Files.size(path)
            if (size > 0L && size <= MAX_LOCAL_COVER_BYTES) {
                bytes = java.nio.file.Files.readAllBytes(path)
            }
        }
    } catch (_: Throwable) {
        bytes = null
    }
    cache[coverPath] = bytes
    return bytes
}

/** v19：本地字幕一级列表的作品分组（workId + RJ/标题 + 字幕数 + 最近更新时间）。 */
private data class SubtitleWorkGroup(
    val workId: Long,
    val sourceId: String,
    val workTitle: String,
    val count: Int,
    val latestUploadedAt: Long,
)

/** v19：按作品分组本地字幕（显式循环，按最近更新时间倒序）。 */
private fun subtitleWorkGroups(
    entries: List<AsmrSubtitleStore.LocalSubtitle>,
): List<SubtitleWorkGroup> {
    val map = LinkedHashMap<Long, SubtitleWorkGroup>()
    var i = 0
    while (i < entries.size) {
        val entry = entries[i]
        i++
        val workId = entry.workId()
        val existing = map[workId]
        if (existing == null) {
            map[workId] = SubtitleWorkGroup(
                workId,
                entry.sourceId(),
                entry.workTitle(),
                1,
                entry.uploadedAt(),
            )
        } else {
            val latest = if (entry.uploadedAt() > existing.latestUploadedAt) {
                entry.uploadedAt()
            } else {
                existing.latestUploadedAt
            }
            map[workId] = SubtitleWorkGroup(
                workId,
                existing.sourceId,
                existing.workTitle,
                existing.count + 1,
                latest,
            )
        }
    }
    val list = ArrayList<SubtitleWorkGroup>(map.values)
    var sortIndex = 1
    while (sortIndex < list.size) {
        val current = list[sortIndex]
        var j = sortIndex - 1
        while (j >= 0 && list[j].latestUploadedAt < current.latestUploadedAt) {
            list[j + 1] = list[j]
            j--
        }
        list[j + 1] = current
        sortIndex++
    }
    return list
}

/** v19：作品分组显示名（优先 RJ + 标题）。 */
private fun subtitleGroupLabel(group: SubtitleWorkGroup): String {
    if (group.sourceId.isNotBlank() && group.workTitle.isNotBlank()) {
        return group.sourceId + " · " + group.workTitle
    }
    if (group.sourceId.isNotBlank()) {
        return group.sourceId
    }
    if (group.workTitle.isNotBlank()) {
        return group.workTitle
    }
    return "作品 " + group.workId
}

/** v19：按 workId 找作品分组。 */
private fun findSubtitleGroup(
    groups: List<SubtitleWorkGroup>,
    workId: Long,
): SubtitleWorkGroup? {
    var i = 0
    while (i < groups.size) {
        if (groups[i].workId == workId) {
            return groups[i]
        }
        i++
    }
    return null
}

/** v19：按 workId 过滤字幕条目（保持原顺序）。 */
private fun subtitlesOfWork(
    entries: List<AsmrSubtitleStore.LocalSubtitle>,
    workId: Long,
): List<AsmrSubtitleStore.LocalSubtitle> {
    val result = ArrayList<AsmrSubtitleStore.LocalSubtitle>()
    var i = 0
    while (i < entries.size) {
        if (entries[i].workId() == workId) {
            result.add(entries[i])
        }
        i++
    }
    return result
}

/** v19：按 workId 找已下载作品（用于「查看作品」优先本地详情）。 */
private fun findLocalWorkById(
    works: List<AsmrLocalStore.LocalWork>,
    workId: Long,
): AsmrLocalStore.LocalWork? {
    var i = 0
    while (i < works.size) {
        if (works[i].workId() == workId) {
            return works[i]
        }
        i++
    }
    return null
}

/** v18：DLsite 作品页地址（sourceId 原样使用，如 RJ01683351）。 */
private fun dlsiteUrl(sourceId: String): String? {
    val rj = sourceId.trim()
    if (rj.isEmpty()) {
        return null
    }
    return "https://www.dlsite.com/maniax/work/=/product_id/" + rj + ".html"
}

/** v18：已下载作品的本地目录树节点（按 work.json 的 folder 层级构建）。 */
private class LocalTreeNode(val name: String, val folder: String) {
    val files = mutableListOf<AsmrLocalStore.LocalFile>()
    val children = LinkedHashMap<String, LocalTreeNode>()
}

private data class LocalTreeRow(
    val depth: Int,
    val folderNode: LocalTreeNode?,
    val file: AsmrLocalStore.LocalFile?,
)

/**
 * v18：已下载作品的本地目录树。
 *
 * 注意：这里刻意不用 `getOrPut { ... }` / `filter { ... }` 等内联 lambda，
 * 也不用 for 循环捕获可变局部变量——K2 + Compose 编译器插件后端在
 * 处理这类「循环内内联 lambda + 捕获 var」时曾出现代码生成崩溃
 * （Couldn't inline method call / FOR_LOOP_INNER_WHILE）。因此全部用
 * 显式 HashMap 查找 + while 循环实现，保持行为不变。
 */
private fun buildLocalTree(files: List<AsmrLocalStore.LocalFile>): LocalTreeNode {
    val root = LocalTreeNode("", "")
    var fileIndex = 0
    while (fileIndex < files.size) {
        val file = files[fileIndex]
        fileIndex++
        var node = root
        val rawFolder = file.folder()
        val folder = if (rawFolder == null) "" else rawFolder.trim('/')
        var path = ""
        if (folder.isNotEmpty()) {
            val pieces = folder.split('/')
            var pieceIndex = 0
            while (pieceIndex < pieces.size) {
                val rawPart = pieces[pieceIndex]
                pieceIndex++
                if (rawPart.isBlank()) {
                    continue
                }
                path = if (path.isEmpty()) rawPart else path + "/" + rawPart
                val existing = node.children[path]
                val child: LocalTreeNode
                if (existing != null) {
                    child = existing
                } else {
                    child = LocalTreeNode(rawPart, path)
                    node.children[path] = child
                }
                node = child
            }
        }
        node.files.add(file)
    }
    return root
}

/** v18：目录节点的子节点按名称排序（手写插入排序，避免内联 sortedBy）。 */
private fun sortedLocalChildren(node: LocalTreeNode): List<LocalTreeNode> {
    val values = ArrayList<LocalTreeNode>(node.children.size)
    val iterator = node.children.values.iterator()
    while (iterator.hasNext()) {
        values.add(iterator.next())
    }
    var i = 1
    while (i < values.size) {
        val current = values[i]
        var j = i - 1
        while (j >= 0 && values[j].name.compareTo(current.name) > 0) {
            values[j + 1] = values[j]
            j--
        }
        values[j + 1] = current
        i++
    }
    return values
}

/** v18：目录节点下的文件总数（手写递归计数，避免内联 sumOf）。 */
private fun countLocalFiles(node: LocalTreeNode): Int {
    var total = node.files.size
    val children = sortedLocalChildren(node)
    var i = 0
    while (i < children.size) {
        total += countLocalFiles(children[i])
        i++
    }
    return total
}

/** v18：本地图片按 folder 分组（显式循环，避免内联 filter/groupBy）。 */
private fun buildImageGroups(
    files: List<AsmrLocalStore.LocalFile>,
): Map<String, List<AsmrLocalStore.LocalFile>> {
    val groups = LinkedHashMap<String, MutableList<AsmrLocalStore.LocalFile>>()
    var i = 0
    while (i < files.size) {
        val file = files[i]
        i++
        if (file.type() != "image") {
            continue
        }
        val folder = file.folder() ?: ""
        val bucket = groups[folder]
        if (bucket == null) {
            val created = ArrayList<AsmrLocalStore.LocalFile>()
            created.add(file)
            groups[folder] = created
        } else {
            bucket.add(file)
        }
    }
    return groups
}

private fun flattenLocalTree(
    node: LocalTreeNode,
    expanded: Map<String, Boolean>,
    defaultExpanded: Boolean,
    depth: Int,
    out: MutableList<LocalTreeRow>,
) {
    val children = sortedLocalChildren(node)
    var childIndex = 0
    while (childIndex < children.size) {
        val child = children[childIndex]
        childIndex++
        out.add(LocalTreeRow(depth, child, null))
        val open = expanded[child.folder] ?: defaultExpanded
        if (open) {
            flattenLocalTree(child, expanded, defaultExpanded, depth + 1, out)
        }
    }
    var fileIndex = 0
    while (fileIndex < node.files.size) {
        out.add(LocalTreeRow(depth, null, node.files[fileIndex]))
        fileIndex++
    }
}

/** v18：上传字幕 `audioKey`：优先音频 hash，其次标题（与 AsmrSubtitleStore 保持一致）。 */
private fun subtitleAudioKey(hash: String, title: String): String =
    AsmrSubtitleStore.audioKey(hash, title)

/** v18：播放前注册已上传的在线字幕（媒体键 = saltasmr:asmr:<workId>:<fileId>）。 */
private fun registerUploadedOnlineSubtitles(base: java.nio.file.Path?, detail: AsmrWorkDetail?) {
    val work = detail?.work() ?: return
    if (base == null || work.id() <= 0L) {
        return
    }
    try {
        val keysByAudio = LinkedHashMap<String, MutableList<String>>()
        val allKeys = ArrayList<String>()
        val audioFiles = detail.audioFiles()
        var index = 0
        while (index < audioFiles.size) {
            val audio = audioFiles[index]
            index++
            val key = "saltasmr:asmr:${work.id()}:${audio.id()}"
            allKeys.add(key)
            val audioKey = subtitleAudioKey(audio.hash(), audio.title())
            val existingBucket = keysByAudio[audioKey]
            if (existingBucket == null) {
                val created = ArrayList<String>()
                created.add(key)
                keysByAudio[audioKey] = created
            } else {
                existingBucket.add(key)
            }
        }
        AsmrSubtitleStore.registerForWork(base, work.id(), keysByAudio, allKeys)
    } catch (_: Throwable) {
        // 字幕注册失败不影响播放。
    }
}

/** v18：播放前注册已上传的本地字幕（媒体键 = saltasmr:local:<workId>:<index>）。 */
private fun registerUploadedLocalSubtitles(base: java.nio.file.Path?, work: AsmrLocalStore.LocalWork) {
    if (base == null || work.workId() <= 0L) {
        return
    }
    try {
        val keysByAudio = LinkedHashMap<String, MutableList<String>>()
        val allKeys = ArrayList<String>()
        val audioFiles = work.audioFiles()
        var index = 0
        while (index < audioFiles.size) {
            val file = audioFiles[index]
            val key = "saltasmr:local:" + work.workId() + ":" + index
            index++
            allKeys.add(key)
            val audioKey = subtitleAudioKey(file.hash(), file.title())
            val existingBucket = keysByAudio[audioKey]
            if (existingBucket == null) {
                val created = ArrayList<String>()
                created.add(key)
                keysByAudio[audioKey] = created
            } else {
                existingBucket.add(key)
            }
        }
        AsmrSubtitleStore.registerForWork(base, work.workId(), keysByAudio, allKeys)
    } catch (_: Throwable) {
        // 字幕注册失败不影响播放。
    }
}

/** v18：已下载作品 id 集合（显式循环，避免内联 map/toSet）。 */
private fun localWorkIdSet(works: List<AsmrLocalStore.LocalWork>): Set<Long> {
    val ids = HashSet<Long>()
    var i = 0
    while (i < works.size) {
        ids.add(works[i].workId())
        i++
    }
    return ids
}

/** v18：下载任务合并键（同作品按 workId，匿名任务按标题）。 */
private fun downloadMergeKey(task: AsmrDownloads.Task): String =
    if (task.workId() > 0L) "w:${task.workId()}" else "l:${task.label()}"

/** v18：本地字幕列表的时间显示。 */
private fun formatUploadTime(millis: Long): String {
    if (millis <= 0L) {
        return "时间未知"
    }
    return try {
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.ROOT)
            .format(java.util.Date(millis))
    } catch (_: Throwable) {
        "时间未知"
    }
}

/** v21：历史浏览的相对时间（刚刚 / N 分钟前 / N 小时前 / N 天前 / 具体时间）。 */
private fun historyRelativeTime(millis: Long): String {
    if (millis <= 0L) {
        return "时间未知"
    }
    val diff = System.currentTimeMillis() - millis
    if (diff < 60_000L) {
        return "刚刚"
    }
    if (diff < 3_600_000L) {
        return (diff / 60_000L).toString() + " 分钟前"
    }
    if (diff < 86_400_000L) {
        return (diff / 3_600_000L).toString() + " 小时前"
    }
    if (diff < 30L * 86_400_000L) {
        return (diff / 86_400_000L).toString() + " 天前"
    }
    return formatUploadTime(millis)
}

/** v21：历史条目来源标记（在线 / 已下载 / 本地已删除）。 */
private fun historySourceBadge(entry: AsmrHistoryStore.Entry, localExists: Boolean): String {
    if (!entry.local()) {
        return "在线"
    }
    return if (localExists) "已下载" else "本地已删除"
}

/** 搜索排序（v24：六项，服务端支持 price / nsfw；nsfw=按年龄分级）。 */
private val ORDER_OPTIONS = orderOptions()

/**
 * v23：每个 Tab 独立的筛选状态（浏览 / 收藏 / 歌单互不影响）。
 *
 * <p>默认值一致：最新收录、倒序、仅字幕关、筛选收起。
 * 切换 Tab 时保留各自状态与页码；改筛选只影响本 Tab。</p>
 */
private class TabFilterState {
    var order by mutableStateOf("create_date")
    var ascending by mutableStateOf(false)
    var subtitleOnly by mutableStateOf(false)
    var filterOpen by mutableStateOf(false)
}

/**
 * ASMR.ONE 原生页面。
 *
 * <p>Tab：浏览（搜索/来源/筛选/翻页）、收藏（/review，需登录）、歌单（我的歌单 → 歌单作品，需登录）。
 * 详情：元信息 + 目录树 + 单曲点播 + 字幕自动/手动选择；登录以页面内浮层完成。</p>
 */
@Composable
internal fun AsmrPage(ui: NativeUi) {
    val palette = ui.palette(currentComposer)
    val state = ui.uiState() ?: return
    val service = state.service()
    val scope = rememberCoroutineScope()

    var tab by remember { mutableStateOf(PageTab.BROWSE) }
    // v23：浏览 / 收藏 / 歌单各自独立的筛选状态（切换 Tab 互不影响）。
    val browseFilter = remember { TabFilterState() }
    val favFilter = remember { TabFilterState() }
    val playlistFilter = remember { TabFilterState() }

    var popular by remember { mutableStateOf(state.popularDefault()) }
    var query by remember { mutableStateOf("") }
    var appliedQuery by remember { mutableStateOf("") }
    var page by remember { mutableStateOf(1) }
    var works by remember { mutableStateOf<List<AsmrWork>>(emptyList()) }
    var total by remember { mutableStateOf(-1L) }
    var pageSize by remember { mutableStateOf(state.pageSize()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var reloadToken by remember { mutableStateOf(0) }
    var hasNextPage by remember { mutableStateOf(true) }
    // v22：进入详情时记录的来源 Tab（返回列表回到原 Tab，而不是浏览页）。
    var detailOriginTab by remember { mutableStateOf(PageTab.BROWSE) }

    var favPage by remember { mutableStateOf(1) }
    var favWorks by remember { mutableStateOf<List<AsmrWork>>(emptyList()) }
    var favTotal by remember { mutableStateOf(-1L) }
    var favPageSize by remember { mutableStateOf(state.pageSize()) }
    var favLoading by remember { mutableStateOf(false) }
    var favError by remember { mutableStateOf<String?>(null) }
    var favReload by remember { mutableStateOf(0) }

    var playlistPage by remember { mutableStateOf(1) }
    var playlists by remember { mutableStateOf<List<AsmrService.PlaylistSummary>>(emptyList()) }
    var playlistLoading by remember { mutableStateOf(false) }
    var playlistError by remember { mutableStateOf<String?>(null) }
    var playlistReload by remember { mutableStateOf(0) }
    var selectedPlaylist by remember { mutableStateOf<AsmrService.PlaylistSummary?>(null) }
    var playlistWorksPage by remember { mutableStateOf(1) }
    var playlistWorks by remember { mutableStateOf<List<AsmrWork>>(emptyList()) }
    var playlistWorksTotal by remember { mutableStateOf(-1L) }
    var playlistWorksSize by remember { mutableStateOf(state.pageSize()) }
    var playlistWorksLoading by remember { mutableStateOf(false) }
    var playlistWorksError by remember { mutableStateOf<String?>(null) }
    var playlistWorksReload by remember { mutableStateOf(0) }

    var selected by remember { mutableStateOf<AsmrWork?>(null) }
    var detail by remember { mutableStateOf<AsmrWorkDetail?>(null) }
    var detailLoading by remember { mutableStateOf(false) }
    var detailError by remember { mutableStateOf<String?>(null) }
    var audioIndex by remember { mutableStateOf(0) }
    var status by remember { mutableStateOf("") }
    // v23：状态序列号 + 即时反馈。异步任务启动时记录 seq，完成时 seq 未变才写结果，避免
    // 旧任务完成覆盖用户之后的新状态（例如返回列表后又被「已打开线上详情」覆盖）。
    var statusSeq by remember { mutableStateOf(0) }
    val reportStatus: (String) -> Unit = { message ->
        statusSeq += 1
        status = message
    }
    val writeStatusIfCurrent: (Int, String) -> Unit = { startSeq, message ->
        if (statusWriteAllowed(startSeq, statusSeq)) {
            status = message
        }
    }
    // v23：toast 统一走节流 helper（相同消息 800ms 内不重复；错误提示不受限制）。
    val showToast: (String, Boolean) -> Unit = { message, error ->
        toastThrottled(ui, message, error)
    }
    var playing by remember { mutableStateOf(false) }
    var account by remember { mutableStateOf(state.accountName()) }
    var domainText by remember { mutableStateOf(state.domainState()) }
    var loginOpen by remember { mutableStateOf(false) }
    var loginUser by remember { mutableStateOf("") }
    var loginPassword by remember { mutableStateOf("") }
    var loginError by remember { mutableStateOf<String?>(null) }
    var loginBusy by remember { mutableStateOf(false) }
    var requestedWork by remember { mutableStateOf(0L) }
    // v6：图片预览 / 下载任务。
    var previewTitle by remember { mutableStateOf("") }
    var previewBytes by remember { mutableStateOf<ByteArray?>(null) }
    var previewLoading by remember { mutableStateOf(false) }
    var previewEntries by remember { mutableStateOf<List<AsmrService.FileEntry>>(emptyList()) }
    var previewLocalFiles by remember {
        mutableStateOf<List<AsmrLocalStore.LocalFile>>(emptyList())
    }
    var previewIndex by remember { mutableStateOf(0) }
    var pendingDeleteFile by remember {
        mutableStateOf<Pair<AsmrLocalStore.LocalWork, AsmrLocalStore.LocalFile>?>(null)
    }
    var pendingDeleteBusy by remember { mutableStateOf(false) }
    // v18：本地字幕（上传/列表/重命名）。
    var subtitles by remember {
        mutableStateOf<List<AsmrSubtitleStore.LocalSubtitle>>(emptyList())
    }
    var subtitlesLoading by remember { mutableStateOf(false) }
    var subtitlesRefresh by remember { mutableStateOf(0) }
    var pendingRenameSubtitle by remember {
        mutableStateOf<AsmrSubtitleStore.LocalSubtitle?>(null)
    }
    var renameSubtitleText by remember { mutableStateOf("") }
    var renameSubtitleError by remember { mutableStateOf<String?>(null) }
    var renameSubtitleBusy by remember { mutableStateOf(false) }
    // v19：本地字幕一级按作品分组 + 二级当前作品；本地播放封面字节缓存。
    var subtitleGroupWorkId by remember { mutableStateOf(0L) }
    val subtitleGroups = subtitleWorkGroups(subtitles)
    val localCoverCache = remember { HashMap<String, ByteArray?>() }
    // v21：历史浏览（limit=0 表示配置为「不记录」）。
    var historyEntries by remember {
        mutableStateOf<List<AsmrHistoryStore.Entry>>(emptyList())
    }
    var historyLoading by remember { mutableStateOf(false) }
    var historyRefresh by remember { mutableStateOf(0) }
    var historyLimit by remember { mutableStateOf(20) }
    var historyClearPending by remember { mutableStateOf(false) }
    var historyClearBusy by remember { mutableStateOf(false) }

    /** v21：记录在线详情浏览（仅「进入详情」时写；limit=0 时 store 忽略）。 */
    fun recordHistoryOnline(loaded: AsmrWorkDetail?) {
        val work = loaded?.work() ?: return
        if (work.id() <= 0L) {
            return
        }
        scope.launch {
            try {
                val limitNow = withContext(Dispatchers.IO) {
                    try {
                        state.historyLimit()
                    } catch (_: Throwable) {
                        20
                    }
                }
                withContext(Dispatchers.IO) {
                    state.recordHistory(
                        work.id(),
                        work.sourceId(),
                        work.title(),
                        work.circleName(),
                        work.coverUrl(),
                        "",
                        false,
                    )
                }
                historyLimit = limitNow
                historyRefresh += 1
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // 历史记录失败不影响详情展示。
            }
        }
    }

    /** v21：记录本地详情浏览（local=true，带本地封面路径）。 */
    fun recordHistoryLocal(work: AsmrLocalStore.LocalWork) {
        if (work.workId() <= 0L) {
            return
        }
        scope.launch {
            try {
                val limitNow = withContext(Dispatchers.IO) {
                    try {
                        state.historyLimit()
                    } catch (_: Throwable) {
                        20
                    }
                }
                withContext(Dispatchers.IO) {
                    state.recordHistory(
                        work.workId(),
                        work.sourceId(),
                        work.title(),
                        work.circleName(),
                        "",
                        work.coverPath(),
                        true,
                    )
                }
                historyLimit = limitNow
                historyRefresh += 1
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // 历史记录失败不影响详情展示。
            }
        }
    }
    // v16：下载进度只挂在 AsmrDownloads.Manager 上（旧的单 Job downloadJob 轮询已移除）。
    var downloadTick by remember { mutableStateOf(0) }
    var downloadWake by remember { mutableStateOf(0) }
    var downloadFinishedSeen by remember { mutableStateOf(0) }
    // v6 离线：已下载作品与本地详情。
    var localWorks by remember { mutableStateOf<List<AsmrLocalStore.LocalWork>>(emptyList()) }
    var localWorksLoading by remember { mutableStateOf(false) }
    var localRefresh by remember { mutableStateOf(0) }
    var localSelected by remember { mutableStateOf<AsmrLocalStore.LocalWork?>(null) }
    var localAudioIndex by remember { mutableStateOf(0) }
    var localPlaying by remember { mutableStateOf(false) }
    var downloadedKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var downloadedWorkIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    // v8：返播必达 / 详情滚动 / 搜索框 / 社团声优结果 / 新建歌单。
    var detailTopSignal by remember { mutableStateOf(0) }
    var pendingWorkId by remember { mutableStateOf(0L) }
    var openWorkSignal by remember { mutableStateOf(0) }
    var searchField by remember { mutableStateOf(TextFieldValue("")) }
    var searchFocused by remember { mutableStateOf(false) }
    var scopeTitle by remember { mutableStateOf<String?>(null) }
    var scopeReturnDetail by remember { mutableStateOf<AsmrWorkDetail?>(null) }
    // v25：标签关联搜索的来源（本地详情）与搜索关键词。
    var scopeReturnLocal by remember { mutableStateOf<AsmrLocalStore.LocalWork?>(null) }
    var scopeTag by remember { mutableStateOf("") }
    var scopeWorks by remember { mutableStateOf<List<AsmrWork>>(emptyList()) }
    var scopeLoading by remember { mutableStateOf(false) }
    var scopeError by remember { mutableStateOf<String?>(null) }
    var scopePage by remember { mutableStateOf(1) }
    var scopeReload by remember { mutableStateOf(0) }
    var scopeCircleId by remember { mutableStateOf(0L) }
    var scopeVaName by remember { mutableStateOf("") }
    var createPlaylistOpen by remember { mutableStateOf(false) }
    var createPlaylistName by remember { mutableStateOf("") }
    var createPlaylistBusy by remember { mutableStateOf(false) }
    var createPlaylistError by remember { mutableStateOf<String?>(null) }
    var playlistAddTargetWorkId by remember { mutableStateOf(0L) }
    var membershipRefresh by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        if (state.consumeLoginRequest()) loginOpen = true
        while (true) {
            account = state.accountName()
            domainText = state.domainState()
            // v21：历史浏览上限变化（配置页修改）时刷新页面（limit=0 显示「已关闭」）。
            val limitNow = state.historyLimit()
            if (limitNow != historyLimit) {
                historyLimit = limitNow
                historyRefresh += 1
            }
            // v5：标题栏“回到当前播放作品”的请求可能在页面已组合后到达，轮询消费。
            val requested = state.consumeRequestedWork()
            if (requested > 0L) {
                requestedWork = requested
            }
            delay(1000)
        }
    }

    // v8：返播必达——页面根部统一消费 pending work（任何 Tab 下都切到浏览并打开详情）。
    LaunchedEffect(openWorkSignal) {
        val workId = pendingWorkId
        if (workId <= 0L) return@LaunchedEffect
        val startSeq = statusSeq
        tab = PageTab.BROWSE
        localSelected = null
        scopeTitle = null
        selected = null
        audioIndex = 0
        detail = null
        detailError = null
        detailLoading = true
        try {
            detail = withContext(Dispatchers.IO) { state.detail(workId) }
            detailTopSignal += 1
            writeStatusIfCurrent(
                startSeq,
                "已打开当前播放作品：" + (detail?.work()?.title() ?: ("#" + workId)),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            detailError = state.describe(failure)
            showToast("打开当前播放作品失败：" + state.describe(failure), true)
        } finally {
            detailLoading = false
        }
    }
    // v8：社团/声优浏览结果加载；v25：标签点击走关键词搜索（API 未就绪回退 service.search）。
    LaunchedEffect(scopeTitle, scopePage, scopeReload, scopeTag) {
        val title = scopeTitle ?: return@LaunchedEffect
        val currentService = service
        if (currentService == null) {
            scopeError = "ASMR.ONE 服务未就绪"
            return@LaunchedEffect
        }
        scopeLoading = true
        scopeError = null
        try {
            scopeWorks = withContext(Dispatchers.IO) {
                when {
                    scopeCircleId > 0L ->
                        currentService.circleWorks(scopeCircleId, scopePage)
                    scopeTag.isNotBlank() -> {
                        val primary = try {
                            state.search(scopeTag, scopePage)
                        } catch (_: Throwable) {
                            null
                        }
                        if (primary != null) {
                            primary.items()
                        } else {
                            currentService.search(scopeTag, scopePage).items()
                        }
                    }
                    else -> currentService.vaWorks(scopeVaName, scopePage)
                }
            }
            if (scopeWorks.isEmpty()) {
                scopeError = "没有找到作品。"
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (scopeTag.isNotBlank()) {
                // v25：标签搜索失败 → 清理 scope，回到原详情（本地详情则回本地详情）。
                val restoredDetail = scopeReturnDetail
                val restoredLocal = scopeReturnLocal
                scopeTag = ""
                scopeTitle = null
                scopeWorks = emptyList()
                scopeError = null
                scopeReturnDetail = null
                scopeReturnLocal = null
                if (restoredDetail != null) {
                    detail = restoredDetail
                } else if (restoredLocal != null) {
                    localSelected = restoredLocal
                }
                val message = "标签搜索失败：" + state.describe(failure)
                reportStatus(message)
                showToast(message, true)
            } else {
                scopeError = state.describe(failure)
                scopeWorks = emptyList()
            }
        } finally {
            scopeLoading = false
        }
    }
    // v16/v19：下载任务刷新只挂在 Manager 上（旧的 downloadJob 轮询已删除）：
    //  - 有任务时每 200ms 递增 downloadTick 触发重组（配合 250ms 线性进度动画）；
    //  - 无任务时降到 1500ms 空闲轮询（保持面板随时能感知新任务）；
    //  - 提交/取消/清除任务时 downloadWake += 1 重新启动循环，新任务立刻出现；
    //  - 已完成任务数变化时顺带刷新「已下载」列表（刚下载完的作品及时出现）。
    LaunchedEffect(downloadWake) {
        while (true) {
            val manager = state.service()?.downloadManager()
            val tasks = manager?.tasks() ?: emptyList()
            val finishedCount = tasks.count { it.finished() }
            if (finishedCount != downloadFinishedSeen) {
                downloadFinishedSeen = finishedCount
                localRefresh += 1
                // 离线索引由 Manager 的独立 daemon 线程写入，稍后再刷一次确保新作品出现在「已下载」。
                scope.launch {
                    delay(1000)
                    localRefresh += 1
                }
            }
            val busy = manager != null && (manager.activeCount() + manager.queuedCount()) > 0
            downloadTick += 1
            delay(if (busy) 200 else 1500)
        }
    }
    // v6：「已下载」Tab 扫描本地 work.json 索引（完全离线，不访问 AsmrApi）。
    // v18：「本地字幕」Tab 也需要本地作品集合，用于标记「作品已删除」。
    // v21：「历史浏览」Tab 需要本地作品集合判断「已下载仍存在」。
    LaunchedEffect(tab, localRefresh, account) {
        if (tab != PageTab.DOWNLOADED
            && tab != PageTab.SUBTITLES
            && tab != PageTab.HISTORY
        ) {
            return@LaunchedEffect
        }
        localWorksLoading = true
        try {
            val base = AsmrDownloads.parseDirectory(state.downloadDir())
            localWorks = if (base == null) {
                emptyList()
            } else {
                withContext(Dispatchers.IO) { AsmrLocalStore.list(base) }
            }
        } finally {
            localWorksLoading = false
        }
    }

    // v18：本地字幕索引（<存储目录>/subtitles/index.json）。
    LaunchedEffect(tab, subtitlesRefresh, account) {
        if (tab != PageTab.SUBTITLES) return@LaunchedEffect
        subtitlesLoading = true
        try {
            val base = AsmrDownloads.parseDirectory(state.downloadDir())
            subtitles = if (base == null) {
                emptyList()
            } else {
                withContext(Dispatchers.IO) { AsmrSubtitleStore.list(base) }
            }
        } finally {
            subtitlesLoading = false
        }
    }

    // v19：本地字幕二级作品失效（删除/刷新后）自动回到一级；离开 Tab 重置。
    LaunchedEffect(tab, subtitleGroups) {
        if (tab != PageTab.SUBTITLES) {
            subtitleGroupWorkId = 0L
        } else if (
            subtitleGroupWorkId > 0L &&
            findSubtitleGroup(subtitleGroups, subtitleGroupWorkId) == null
        ) {
            subtitleGroupWorkId = 0L
        }
    }

    // v19：进入「已下载」时立即触发一次快照刷新，避免首帧显示旧进度。
    LaunchedEffect(tab) {
        if (tab == PageTab.DOWNLOADED) {
            downloadTick += 1
            downloadWake += 1
        }
    }

    // v21：历史浏览列表加载（进入 Tab / 记录变化 / 配置变化时刷新）。
    LaunchedEffect(tab, historyRefresh) {
        historyLimit = withContext(Dispatchers.IO) {
            try {
                state.historyLimit()
            } catch (_: Throwable) {
                20
            }
        }
        if (tab != PageTab.HISTORY) {
            return@LaunchedEffect
        }
        historyLoading = true
        try {
            historyEntries = withContext(Dispatchers.IO) {
                try {
                    state.historyEntries()
                } catch (_: Throwable) {
                    emptyList()
                }
            }
        } finally {
            historyLoading = false
        }
    }

    // v21：进入在线详情/本地详情时记录历史（只有真正进入详情才记录）。
    LaunchedEffect(detail?.work()?.id()) {
        val loaded = detail ?: return@LaunchedEffect
        recordHistoryOnline(loaded)
    }
    LaunchedEffect(localSelected?.workId()) {
        val work = localSelected ?: return@LaunchedEffect
        recordHistoryLocal(work)
    }

    // v9：当前详情已下载文件集合 + 全库已下载作品 id（卡片/文件行/下载全部按钮）。
    LaunchedEffect(detail?.work()?.id(), localRefresh) {
        val workId = detail?.work()?.id() ?: 0L
        val title = detail?.work()?.title() ?: ""
        val base = AsmrDownloads.parseDirectory(state.downloadDir())
        downloadedKeys = if (workId <= 0L || base == null) {
            emptySet()
        } else {
            withContext(Dispatchers.IO) {
                try {
                    AsmrLocalStore.read(AsmrLocalStore.workDir(base, workId, title))
                        ?.byKey()?.keys?.toSet() ?: emptySet()
                } catch (_: Throwable) {
                    emptySet()
                }
            }
        }
    }
    LaunchedEffect(localRefresh, state.downloadDir()) {
        val base = AsmrDownloads.parseDirectory(state.downloadDir())
        downloadedWorkIds = if (base == null) {
            emptySet()
        } else {
            withContext(Dispatchers.IO) {
                try {
                    AsmrLocalStore.list(base).map { it.workId() }.toSet()
                } catch (_: Throwable) {
                    emptySet()
                }
            }
        }
    }
    /** v8：Header 常驻「返回当前播放」——任何 Tab/详情下都必须有可见反馈。 */
    val returnCurrentPlay: () -> Unit = {
        try {
            val workId = state.currentPlaybackWorkId()
            if (workId <= 0L) {
                showToast("还没有播放过 ASMR.ONE 作品", true)
            } else {
                reportStatus("正在定位当前播放作品…")
                val startSeq = statusSeq
                scope.launch {
                    try {
                        if (!statusWriteAllowed(startSeq, statusSeq)) {
                            return@launch
                        }
                        val base = AsmrDownloads.parseDirectory(state.downloadDir())
                        val local = if (base == null) {
                            null
                        } else {
                            withContext(Dispatchers.IO) {
                                AsmrLocalStore.list(base).firstOrNull { it.workId() == workId }
                            }
                        }
                        when {
                            local != null -> {
                                tab = PageTab.DOWNLOADED
                                localSelected = local
                                detail = null
                                detailError = null
                                detailTopSignal += 1
                                writeStatusIfCurrent(startSeq, "已在当前播放作品的本地详情")
                                showToast("已在当前播放作品的本地详情", false)
                            }
                            detail?.work()?.id() == workId -> {
                                detailLoading = true
                                try {
                                    detail = withContext(Dispatchers.IO) { state.detail(workId) }
                                    detailError = null
                                    detailTopSignal += 1
                                    writeStatusIfCurrent(startSeq, "已刷新当前播放作品详情")
                                    showToast("已在当前播放作品，已刷新并滚到顶部", false)
                                } finally {
                                    detailLoading = false
                                }
                            }
                            else -> {
                                tab = PageTab.BROWSE
                                localSelected = null
                                scopeTitle = null
                                pendingWorkId = workId
                                openWorkSignal += 1
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        showToast("打开当前播放作品失败：" + state.describe(failure), true)
                    }
                }
            }
        } catch (failure: Throwable) {
            showToast("解析当前播放作品失败：" + state.describe(failure), true)
        }
    }
    /** v12：提交下载任务到多任务管理器（并发上限 3，超出排队；同作品进行中则跳过）。 */
    val launchDownload: (List<AsmrService.FileEntry>, java.nio.file.Path) -> Unit = { files, target ->
        val currentService = state.service()
        val work = detail?.work()
        if (currentService == null) {
            reportStatus("ASMR.ONE 服务未就绪")
        } else if (work == null) {
            reportStatus("作品详情尚未加载")
        } else {
            val manager = currentService.downloadManager()
            val activeKeys = manager.activeKeys(work.id())
            val missing = files.filter {
                val key = AsmrLocalStore.fileKey(it)
                key !in downloadedKeys && key !in activeKeys
            }
            if (missing.isEmpty()) {
                showToast("已全部下载", false)
                reportStatus("已全部下载")
            } else {
                // v23：先即时提示「正在提交…」，再异步提交；完成时按 seq 判断是否写状态。
                reportStatus("正在提交下载任务…")
                val startSeq = statusSeq
                scope.launch {
                    try {
                        val cover = if (work.coverUrl().isNotBlank()) {
                            withContext(Dispatchers.IO) { state.cover(work.coverUrl()) }
                        } else {
                            null
                        }
                        val task = withContext(Dispatchers.IO) {
                            currentService.downloadManager()
                                .submit(work.title(), work, missing, target, cover)
                        }
                        if (task == null) {
                            showToast("该作品已在下载队列中，或没有可下载文件", true)
                            writeStatusIfCurrent(startSeq, "该作品已在下载队列中")
                        } else {
                            showToast("已提交下载任务：${missing.size} 个文件，进度见「已下载」页", false)
                            writeStatusIfCurrent(
                                startSeq,
                                "已提交下载任务（${missing.size} 个文件），进度见「已下载」页",
                            )
                            downloadWake += 1
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        writeStatusIfCurrent(
                            startSeq, "提交下载任务失败：" + state.describe(failure),
                        )
                        showToast("提交下载任务失败：" + state.describe(failure), true)
                    }
                }
            }
        }
    }
    /** v6/v8：下载一组文件；未配置 download.dir 时先弹目录选择，选完保存并继续。 */
    val startDownload: (List<AsmrService.FileEntry>) -> Unit = { files ->
        val currentService = state.service()
        when {
            currentService == null -> status = "ASMR.ONE 服务未就绪"
            files.isEmpty() -> status = "没有可下载的文件"
            !currentService.supportsDownload() -> status = "下载功能准备中：等待 ASMR.ONE 数据接口更新后再试。"
            else -> {
                val configured = AsmrDownloads.parseDirectory(state.downloadDir())
                if (configured != null) {
                    launchDownload(files, configured)
                } else {
                    reportStatus("请选择存储目录…")
                    val startSeq = statusSeq
                    scope.launch {
                        try {
                            val chosen = withContext(Dispatchers.IO) {
                                AsmrDownloads.chooseDirectory("")
                            }
                            if (chosen == null) {
                                writeStatusIfCurrent(startSeq, "已取消下载（未选择目录）")
                                showToast("已取消下载：未选择目录", true)
                            } else {
                                state.saveDownloadDir(chosen.toAbsolutePath().toString())
                                launchDownload(files, chosen)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Throwable) {
                            writeStatusIfCurrent(
                                startSeq, "选择存储目录失败：" + state.describe(failure),
                            )
                            showToast("选择存储目录失败：" + state.describe(failure), true)
                        }
                    }
                }
            }
        }
    }
    /** v8：复制文本到系统剪贴板并 toast（RJ/标题共用）。 */
    val copyText: (String, String) -> Unit = { text, label ->
        if (text.isBlank()) {
            showToast("${label}为空，无法复制", true)
        } else {
            val ok = try {
                java.awt.Toolkit.getDefaultToolkit().systemClipboard
                    .setContents(java.awt.datatransfer.StringSelection(text), null)
                true
            } catch (_: Throwable) {
                false
            }
            showToast(if (ok) "已复制 $text" else "复制失败：剪贴板不可用", !ok)
        }
    }

    /** v8：详情封面大图预览（复用图片遮罩）。 */
    val previewCover: (AsmrWork) -> Unit = { work ->
        val url = work.coverUrl().ifBlank { work.thumbnailUrl() }
        if (url.isBlank()) {
            reportStatus("封面地址为空")
        } else {
            previewTitle = work.title()
            previewBytes = null
            previewLoading = true
            scope.launch {
                try {
                    previewBytes = withContext(Dispatchers.IO) { state.cover(url) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    reportStatus("加载封面失败：" + state.describe(failure))
                } finally {
                    previewLoading = false
                }
            }
        }
    }

    /** v8：点社团 → 社团作品列表；API 未就绪回退关键词搜索。 */
    val openCircle: (AsmrWork) -> Unit = { work ->
        val currentService = state.service()
        val circleName = work.circleName()
        val circleId = currentService?.workCircleId(work) ?: 0L
        when {
            currentService != null && circleId > 0L && currentService.supportsCircleWorks() -> {
                // v22：scope 保留当前 Tab，返回作品后再「返回列表」能回到原 Tab。
                scopeReturnDetail = detail
                scopeReturnLocal = null
                detail = null
                localSelected = null
                                scopeTitle = "社团：$circleName"
                scopeTag = ""
                scopeCircleId = circleId
                scopeVaName = ""
                scopePage = 1
                scopeReload += 1
                reportStatus("正在加载社团作品：$circleName")
            }
            circleName.isNotBlank() -> {
                tab = PageTab.BROWSE
                detail = null
                localSelected = null
                                scopeTitle = null
                scopeReturnDetail = null
                scopeReturnLocal = null
                scopeTag = ""
                query = circleName
                appliedQuery = circleName
                page = 1
                popular = false
                reloadToken += 1
                reportStatus("社团接口未就绪，已按关键词搜索：$circleName")
            }
            else -> showToast("该作品没有社团信息", true)
        }
    }

    /** v8：点声优 → 声优作品列表；API 未就绪回退关键词搜索。 */
    val openVa: (String) -> Unit = { vaName ->
        val currentService = state.service()
        when {
            currentService != null && currentService.supportsVaWorks() -> {
                // v22：scope 保留当前 Tab（同社团）。
                scopeReturnDetail = detail
                scopeReturnLocal = null
                detail = null
                localSelected = null
                                scopeTitle = "声优：$vaName"
                scopeTag = ""
                scopeCircleId = 0L
                scopeVaName = vaName
                scopePage = 1
                scopeReload += 1
                reportStatus("正在加载声优作品：$vaName")
            }
            vaName.isNotBlank() -> {
                tab = PageTab.BROWSE
                detail = null
                localSelected = null
                                scopeTitle = null
                scopeReturnDetail = null
                scopeReturnLocal = null
                scopeTag = ""
                query = vaName
                appliedQuery = vaName
                page = 1
                popular = false
                reloadToken += 1
                reportStatus("声优接口未就绪，已按关键词搜索：$vaName")
            }
            else -> showToast("声优名称为空", true)
        }
    }

    /** v25：点标签 → 标签关键词关联搜索（保持当前 Tab；返回作品回原详情/本地详情）。 */
    val openTag: (String) -> Unit = { rawTag ->
        val tag = tagSearchKeyword(rawTag)
        if (tag.isEmpty()) {
            showToast("标签为空", true)
        } else {
            scopeReturnDetail = detail
            scopeReturnLocal = if (detail == null) localSelected else null
            detail = null
            localSelected = null
            scopeTitle = tagScopeTitle(tag)
            scopeTag = tag
            scopeCircleId = 0L
            scopeVaName = ""
            scopePage = 1
            scopeReload += 1
            reportStatus("正在加载标签作品：$tag")
        }
    }

    /** v8：新建歌单（任务 20 的 createPlaylist；反射桥未就绪时给出中文提示）。 */
    val submitCreatePlaylist: () -> Unit = {
        val currentService = state.service()
        val name = createPlaylistName.trim()
        when {
            currentService == null -> createPlaylistError = "ASMR.ONE 服务未就绪"
            account.isBlank() -> createPlaylistError = "请先登录 ASMR.ONE 账号"
            name.isEmpty() -> createPlaylistError = "歌单名称不能为空"
            name.length > 50 -> createPlaylistError = "歌单名称过长（最多 50 字）"
            createPlaylistBusy -> createPlaylistError = "正在创建…"
            !currentService.supportsCreatePlaylist() ->
                createPlaylistError = "创建歌单接口准备中：等待 ASMR.ONE 数据接口更新后再试。"
            else -> scope.launch {
                createPlaylistBusy = true
                createPlaylistError = null
                try {
                    val newPlaylistId = withContext(Dispatchers.IO) {
                        currentService.createPlaylist(name)
                    }
                    val targetWorkId = playlistAddTargetWorkId
                    var added = false
                    if (targetWorkId > 0L && newPlaylistId.isNotBlank()) {
                        try {
                            withContext(Dispatchers.IO) {
                                currentService.addWorkToPlaylist(newPlaylistId, targetWorkId)
                            }
                            added = true
                        } catch (_: Throwable) {
                            // 创建成功但加入失败时仍提示创建结果。
                        }
                    }
                    playlistAddTargetWorkId = 0L
                    membershipRefresh += 1
                    createPlaylistOpen = false
                    createPlaylistName = ""
                    playlistReload += 1
                    val message = if (added) "已创建歌单并加入作品：$name" else "已创建歌单：$name"
                    showToast(message, false)
                    reportStatus(message)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    createPlaylistError = state.describe(failure)
                } finally {
                    createPlaylistBusy = false
                }
            }
        }
    }
    /** v10：图片预览（同文件夹内可左右切换）。 */
    fun loadPreview(entries: List<AsmrService.FileEntry>, index: Int) {
        val safeIndex = index.coerceIn(0, (entries.size - 1).coerceAtLeast(0))
        previewEntries = entries
        previewLocalFiles = emptyList()
        previewIndex = safeIndex
        val file = entries.getOrNull(safeIndex)
        if (file == null) {
            previewBytes = null
            previewLoading = false
            return
        }
        val url = if (file.url().isNotBlank()) file.url() else file.effectiveDownloadUrl()
        if (url.isBlank()) {
            reportStatus("图片没有可访问地址")
            previewBytes = null
            previewLoading = false
            return
        }
        previewTitle = file.title()
        previewBytes = null
        previewLoading = true
        scope.launch {
            try {
                previewBytes = withContext(Dispatchers.IO) { state.fetchBytes(url) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                reportStatus("加载图片失败：" + state.describe(failure))
            } finally {
                previewLoading = false
            }
        }
    }

    val previewImageAt: (List<AsmrService.FileEntry>, Int) -> Unit = { entries, index ->
        loadPreview(entries, index)
    }

    /** v6：PDF/其它 → 下载到临时文件后用系统默认应用打开。 */
    val openExternalFile: (AsmrService.FileEntry) -> Unit = { file ->
        val currentService = state.service()
        val url = currentService?.downloadUrlOf(file) ?: ""
        when {
            currentService == null -> status = "ASMR.ONE 服务未就绪"
            url.isBlank() -> status = "文件没有可下载地址"
            !currentService.supportsDownload() -> status = "下载功能准备中：等待 ASMR.ONE 数据接口更新后再试。"
            else -> scope.launch {
                reportStatus("正在准备打开 ${file.title()}…")
                try {
                    val opened = withContext(Dispatchers.IO) {
                        val tempBase = AsmrDownloads.parseDirectory(state.cacheDirectory())
                        val target = AsmrDownloads.tempFile(tempBase, file.title())
                        currentService.downloadTo(url, target, null)
                        AsmrDownloads.openFile(target)
                    }
                    status = if (opened) {
                        "已用系统默认应用打开：${file.title()}"
                    } else {
                        "无法打开该文件类型：${file.title()}"
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    reportStatus("打开文件失败：" + state.describe(failure))
                }
            }
        }
    }

    /**
     * v6/v18：本地图片预览。传入「同一 folder 内的图片列表 + 下标」，
     * 预览遮罩内可用左右方向键 / 滚轮切换（列表为空时退化为单张）。
     */
    fun loadLocalPreview(files: List<AsmrLocalStore.LocalFile>, index: Int) {
        if (files.isEmpty()) {
            return
        }
        val safeIndex = index.coerceIn(0, files.size - 1)
        val file = files[safeIndex]
        previewLocalFiles = files
        previewEntries = emptyList()
        previewIndex = safeIndex
        previewTitle = file.title()
        previewBytes = null
        previewLoading = true
        scope.launch {
            try {
                previewBytes = withContext(Dispatchers.IO) {
                    java.nio.file.Files.readAllBytes(java.nio.file.Path.of(file.localPath()))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                reportStatus("读取本地图片失败：" + state.describe(failure))
            } finally {
                previewLoading = false
            }
        }
    }

    /** v18：本地封面大图预览（复用图片预览遮罩）。 */
    val previewLocalCover: (AsmrLocalStore.LocalWork) -> Unit = { work ->
        previewLocalFiles = emptyList()
        previewEntries = emptyList()
        previewIndex = 0
        previewTitle = work.title() + " · 封面"
        previewBytes = null
        previewLoading = true
        scope.launch {
            try {
                previewBytes = withContext(Dispatchers.IO) { AsmrLocalStore.readCover(work) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                reportStatus("读取本地封面失败：" + state.describe(failure))
            } finally {
                previewLoading = false
            }
        }
    }

    /** v18：图片预览翻页（本地同 folder / 在线同一目录两种来源）。 */
    fun previewNavigate(index: Int) {
        if (previewLocalFiles.isNotEmpty()) {
            loadLocalPreview(previewLocalFiles, index)
        } else {
            loadPreview(previewEntries, index)
        }
    }

    val previewLocalImages: (List<AsmrLocalStore.LocalFile>, Int) -> Unit = { files, index ->
        loadLocalPreview(files, index)
    }

    val previewLocalImage: (AsmrLocalStore.LocalFile) -> Unit = { file ->
        loadLocalPreview(listOf(file), 0)
    }

    /** v18：在资源管理器定位本地文件/目录。 */
    val revealLocalPath: (String) -> Unit = { path ->
        if (path.isBlank()) {
            showToast("没有可定位的本地路径", true)
        } else {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    try {
                        AsmrDownloads.revealInExplorer(java.nio.file.Path.of(path))
                    } catch (_: Throwable) {
                        false
                    }
                }
                status = if (ok) "已在资源管理器定位：$path" else "无法打开资源管理器"
                if (!ok) showToast("无法打开资源管理器", true)
            }
        }
    }

    /** v18：本地作品 → 拉取在线详情并进入线上详情（失败 toast）。 */
    val openLocalWorkOnline: (AsmrLocalStore.LocalWork) -> Unit = { work ->
        // v23：点击瞬间先给即时反馈，再异步加载。
        reportStatus("正在加载作品详情：${work.title()}…")
        val startSeq = statusSeq
        scope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) { state.detail(work.workId()) }
                if (!statusWriteAllowed(startSeq, statusSeq)) {
                    return@launch
                }
                tab = PageTab.BROWSE
                detailOriginTab = PageTab.BROWSE
                localSelected = null
                selected = loaded.work()
                detail = loaded
                detailError = null
                detailLoading = false
                audioIndex = 0
                detailTopSignal += 1
                writeStatusIfCurrent(startSeq, "已打开线上详情：${loaded.work().title()}")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (!statusWriteAllowed(startSeq, statusSeq)) {
                    return@launch
                }
                val message = "查看线上详情失败：" + state.describe(failure)
                writeStatusIfCurrent(startSeq, message)
                showToast(message, true)
            }
        }
    }

    /**
     * v19：批量上传本地字幕（在线/本地详情共用）。
     *
     * 流程：JFileChooser 多选（.vtt/.lrc/.txt）→ 逐个按文件名（去扩展名）匹配音频
     * （匹配不到回退当前音频/首音频，再不行按作品级）→ toLrc（失败用原文）→
     * 存到存储目录 → 用对应稳定 key 立即注册；最后 toast「已上传 N 个字幕，失败 M 个」。
     */
    val uploadSubtitle: (SubtitleTarget) -> Unit = { target ->
        reportStatus("请选择字幕文件（可多选：.vtt / .lrc / .txt）…")
        val startSeq = statusSeq
        scope.launch {
            try {
                val chosen = withContext(Dispatchers.IO) {
                    AsmrDownloads.chooseSubtitleFiles(state.downloadDir())
                }
                if (chosen.isEmpty()) {
                    writeStatusIfCurrent(startSeq, "已取消上传字幕")
                } else {
                    val outcome = withContext(Dispatchers.IO) {
                        val base = AsmrDownloads.parseDirectory(state.downloadDir())
                            ?: throw java.io.IOException("请先在配置页填写存储目录（download.dir）")
                        var uploaded = 0
                        var failed = 0
                        var fileIndex = 0
                        while (fileIndex < chosen.size) {
                            val path = chosen[fileIndex]
                            fileIndex++
                            try {
                                val bytes = java.nio.file.Files.readAllBytes(path)
                                val raw = AsmrLyrics.decodeText(bytes)
                                val lrc = AsmrLyrics.toLrc(raw) ?: raw
                                if (lrc.isBlank()) {
                                    throw java.io.IOException("无法识别的字幕内容")
                                }
                                val fileName = path.fileName
                                val stem = if (fileName == null) {
                                    ""
                                } else {
                                    subtitleFileStem(fileName.toString())
                                }
                                val matched = matchSubtitleAudioTarget(target.audioTargets, stem)
                                val audio = if (matched != null) {
                                    matched
                                } else {
                                    target.audioTargets.getOrNull(target.preferredIndex)
                                }
                                val audioKey = if (audio == null) {
                                    AsmrSubtitleStore.WORK_LEVEL_AUDIO
                                } else {
                                    audio.audioKey
                                }
                                val audioTitle = if (audio == null) "" else audio.title
                                AsmrSubtitleStore.save(
                                    base,
                                    target.workId,
                                    target.sourceId,
                                    target.workTitle,
                                    audioKey,
                                    audioTitle,
                                    lrc,
                                )
                                if (audio != null && audio.playbackKey.isNotBlank()) {
                                    AsmrLyrics.registerLocalLyrics(audio.playbackKey, lrc)
                                }
                                uploaded++
                            } catch (_: Throwable) {
                                failed++
                            }
                        }
                        uploaded to failed
                    }
                    subtitlesRefresh += 1
                    val uploaded = outcome.first
                    val failed = outcome.second
                    val message = "已上传 $uploaded 个字幕，失败 $failed 个"
                    writeStatusIfCurrent(startSeq, message)
                    showToast(message, failed > 0)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                val message = "上传字幕失败：" + state.describe(failure)
                writeStatusIfCurrent(startSeq, message)
                showToast(message, true)
            }
        }
    }

    /** v19：本地字幕 → 查看作品（已下载存在时优先本地详情，否则拉在线详情）。 */
    val openSubtitleWork: (AsmrSubtitleStore.LocalSubtitle) -> Unit = { entry ->
        val workId = entry.workId()
        if (workId <= 0L) {
            showToast("这条字幕没有关联作品", true)
        } else {
            val local = findLocalWorkById(localWorks, workId)
            if (local != null) {
                tab = PageTab.DOWNLOADED
                localSelected = local
                localAudioIndex = 0
                selected = null
                detail = null
                detailError = null
                reportStatus("已打开本地作品：${local.title()}")
            } else {
                reportStatus("正在加载作品详情…")
                val startSeq = statusSeq
                scope.launch {
                    try {
                        val loaded = withContext(Dispatchers.IO) { state.detail(workId) }
                        if (!statusWriteAllowed(startSeq, statusSeq)) {
                            return@launch
                        }
                        tab = PageTab.BROWSE
                        detailOriginTab = PageTab.BROWSE
                        localSelected = null
                        selected = loaded.work()
                        detail = loaded
                        detailError = null
                        detailLoading = false
                        audioIndex = 0
                        detailTopSignal += 1
                        writeStatusIfCurrent(startSeq, "已打开线上详情：${loaded.work().title()}")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        if (!statusWriteAllowed(startSeq, statusSeq)) {
                            return@launch
                        }
                        val message = "查看作品失败：" + state.describe(failure)
                        writeStatusIfCurrent(startSeq, message)
                        showToast(message, true)
                    }
                }
            }
        }
    }

    /** v21：打开历史浏览条目（本地仍存在→本地详情；否则按 workId 拉在线详情）。 */
    val openHistoryEntry: (AsmrHistoryStore.Entry) -> Unit = { entry ->
        val workId = entry.workId()
        if (workId <= 0L) {
            showToast("作品已不可用", true)
        } else {
            val local = if (entry.local()) findLocalWorkById(localWorks, workId) else null
            if (local != null) {
                tab = PageTab.DOWNLOADED
                localSelected = local
                localAudioIndex = 0
                selected = null
                detail = null
                detailError = null
                reportStatus("已打开本地作品：${local.title()}")
            } else {
                reportStatus("正在打开历史作品…")
                val startSeq = statusSeq
                scope.launch {
                    try {
                        val loaded = withContext(Dispatchers.IO) { state.detail(workId) }
                        if (!statusWriteAllowed(startSeq, statusSeq)) {
                            return@launch
                        }
                        // v22：历史进入在线详情后「返回列表」回到历史浏览 Tab。
                        detailOriginTab = PageTab.HISTORY
                        localSelected = null
                        selected = loaded.work()
                        detail = loaded
                        detailError = null
                        detailLoading = false
                        audioIndex = 0
                        detailTopSignal += 1
                        writeStatusIfCurrent(startSeq, "已打开线上详情：${loaded.work().title()}")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        if (!statusWriteAllowed(startSeq, statusSeq)) {
                            return@launch
                        }
                        showToast("作品已不可用", true)
                        writeStatusIfCurrent(
                            startSeq, "打开历史作品失败：" + state.describe(failure),
                        )
                    }
                }
            }
        }
    }

    /** v21：删除单条历史浏览记录。 */
    val removeHistoryEntry: (AsmrHistoryStore.Entry) -> Unit = { entry ->
        reportStatus("正在删除浏览记录…")
        val startSeq = statusSeq
        scope.launch {
            try {
                val removed = withContext(Dispatchers.IO) {
                    state.removeHistory(entry.workId(), entry.local())
                }
                historyRefresh += 1
                writeStatusIfCurrent(
                    startSeq,
                    if (removed) "已删除一条浏览记录" else "记录已不存在",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                writeStatusIfCurrent(startSeq, "删除浏览记录失败：" + state.describe(failure))
            }
        }
    }

    /** v21：清空全部历史浏览记录。 */
    val clearHistory: () -> Unit = {
        if (historyClearBusy) {
            showToast("正在清空浏览历史…", false)
        } else {
            reportStatus("正在清空浏览历史…")
            val startSeq = statusSeq
            scope.launch {
                historyClearBusy = true
                try {
                    withContext(Dispatchers.IO) { state.clearHistory() }
                    historyRefresh += 1
                    historyClearPending = false
                    writeStatusIfCurrent(startSeq, "已清空浏览历史")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    writeStatusIfCurrent(startSeq, "清空浏览历史失败：" + state.describe(failure))
                } finally {
                    historyClearBusy = false
                }
            }
        }
    }

    /** v18：删除一条本地字幕（本地字幕 Tab）。 */
    val deleteSubtitle: (AsmrSubtitleStore.LocalSubtitle) -> Unit = { entry ->
        reportStatus("正在删除字幕：${entry.fileName()}…")
        val startSeq = statusSeq
        scope.launch {
            try {
                val base = AsmrDownloads.parseDirectory(state.downloadDir())
                val deleted = withContext(Dispatchers.IO) {
                    if (base == null) false else AsmrSubtitleStore.delete(base, entry)
                }
                subtitlesRefresh += 1
                writeStatusIfCurrent(
                    startSeq,
                    if (deleted) "已删除字幕：${entry.fileName()}" else "删除字幕失败（目录不可用）",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                writeStatusIfCurrent(startSeq, "删除字幕失败：" + state.describe(failure))
            }
        }
    }

    /** v18：提交字幕重命名。 */
    val submitRenameSubtitle: () -> Unit = {
        val target = pendingRenameSubtitle
        if (target == null) {
            pendingRenameSubtitle = null
        } else if (renameSubtitleBusy) {
            showToast("正在重命名…", false)
        } else {
            scope.launch {
                renameSubtitleBusy = true
                renameSubtitleError = null
                try {
                    val base = AsmrDownloads.parseDirectory(state.downloadDir())
                        ?: throw java.io.IOException("存储目录不可用")
                    val updated = withContext(Dispatchers.IO) {
                        AsmrSubtitleStore.rename(base, target, renameSubtitleText)
                    }
                    subtitlesRefresh += 1
                    reportStatus("已重命名字幕：${updated.fileName()}")
                    pendingRenameSubtitle = null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    renameSubtitleError = state.describe(failure)
                } finally {
                    renameSubtitleBusy = false
                }
            }
        }
    }

    /** v6：离线播放已下载作品（本地文件直接入队 + 本地字幕注册）。 */
    val playLocalWork: (AsmrLocalStore.LocalWork, Int) -> Unit = { work, startIndex ->
        val currentService = state.service()
        val audioFiles = work.audioFiles()
        when {
            audioFiles.isEmpty() -> status = "该作品没有本地音频文件"
            currentService == null -> status = "ASMR.ONE 服务未就绪"
            else -> {
                // v23：点击瞬间即时提示，再异步构建播放队列。
                reportStatus("正在开始离线播放：${work.title()}…")
                val startSeq = statusSeq
                scope.launch {
                    localPlaying = true
                    try {
                    val tracks = withContext(Dispatchers.IO) {
                        // v19：本地播放也要封面——读取 work.coverPath()（cover.jpg）字节，
                        // 作为所有 track 的 coverJpeg 传给宿主（host 用「封面 FLAC」方案显示封面，
                        // 不再回退读 mp3 标签，顺带避免宿主跳过 onAfterLoadLyrics）。
                        val coverJpeg = readLocalCoverBytes(work.coverPath(), localCoverCache)
                        val built = ArrayList<AsmrLocalTrack>()
                        var index = 0
                        while (index < audioFiles.size) {
                            val file = audioFiles[index]
                            val path = java.nio.file.Path.of(file.localPath())
                            // 离线歌词：同目录/同名前缀的本地 .vtt/.lrc → toLrc → registerLocalLyrics
                            try {
                                val raw = findLocalSubtitleText(work, file)
                                if (raw != null) {
                                    val lrc = AsmrLyrics.toLrc(raw)
                                    if (lrc != null) {
                                        AsmrLyrics.registerLocalLyrics(
                                            "saltasmr:local:${work.workId()}:$index",
                                            lrc,
                                        )
                                    }
                                }
                            } catch (_: Throwable) {
                                // 歌词失败不影响播放。
                            }
                            built.add(
                                AsmrLocalTrack(
                                    "saltasmr:local:${work.workId()}:$index",
                                    file.title(),
                                    work.circleName(),
                                    work.title(),
                                    work.circleName(),
                                    path,
                                    -1L,
                                    coverJpeg,
                                )
                            )
                            index++
                        }
                        // v18：已上传字幕最后注册，覆盖目录内自动字幕（本地注册优先）。
                        registerUploadedLocalSubtitles(
                            AsmrDownloads.parseDirectory(state.downloadDir()), work,
                        )
                        built
                    }
                    withContext(Dispatchers.IO) {
                        currentService.playLocal(tracks, startIndex.coerceIn(0, tracks.size - 1))
                    }
                    // v20：记录最近本地播放 workId（宿主接口不可用时「返回当前播放」兜底）。
                    state.recordLocalPlayback(work.workId())
                    writeStatusIfCurrent(
                        startSeq, "已开始离线播放：${work.title()}（${tracks.size} 首）",
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    writeStatusIfCurrent(startSeq, "离线播放失败：" + state.describe(failure))
                } finally {
                    localPlaying = false
                }
            }
            }
        }
    }

    /** v6：删除已下载作品（目录 + 本地歌词注册 + 刷新列表）。 */
    val deleteLocalWork: (AsmrLocalStore.LocalWork) -> Unit = { work ->
        reportStatus("正在删除下载：${work.title()}…")
        val startSeq = statusSeq
        scope.launch {
            try {
                val base = AsmrDownloads.parseDirectory(state.downloadDir())
                val deleted = withContext(Dispatchers.IO) {
                    if (base == null) false else AsmrLocalStore.delete(base, work)
                }
                try {
                    work.audioFiles().forEachIndexed { index, _ ->
                        AsmrLyrics.unregisterLocalLyrics("saltasmr:local:${work.workId()}:$index")
                    }
                } catch (_: Throwable) {
                    // 忽略歌词注销失败。
                }
                writeStatusIfCurrent(
                    startSeq,
                    if (deleted) "已删除下载：${work.title()}" else "删除失败（目录不可用）",
                )
                if (deleted) {
                    localSelected = null
                    localRefresh += 1
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                writeStatusIfCurrent(startSeq, "删除失败：" + state.describe(failure))
            }
        }
    }


    /** v11：删除本地作品中的单个文件（确认后删磁盘 + 从 work.json 移除；全删则移除作品）。 */
    val performDeleteLocalFile: () -> Unit = {
        val pending = pendingDeleteFile
        if (pending == null) {
            // 没有待删除目标时忽略。
        } else if (pendingDeleteBusy) {
            showToast("正在删除文件…", false)
        } else {
            scope.launch {
                pendingDeleteBusy = true
                try {
                    val base = AsmrDownloads.parseDirectory(state.downloadDir())
                    val work = pending.first
                    val file = pending.second
                    if (base == null) {
                        showToast("存储目录不可用，无法删除文件", true)
                    } else {
                        val key = AsmrLocalStore.keyOf(file.hash(), file.title(), file.folder())
                        val updated = withContext(Dispatchers.IO) {
                            AsmrLocalStore.removeFile(base, work, key)
                        }
                        if (updated == null) {
                            localSelected = null
                            reportStatus("作品已全部删除")
                            showToast("作品已全部删除", false)
                        } else {
                            localSelected = updated
                            reportStatus("已删除文件：${file.title()}")
                            showToast("已删除文件：${file.title()}", false)
                        }
                        localRefresh += 1
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    showToast("删除文件失败：" + state.describe(failure), true)
                } finally {
                    pendingDeleteBusy = false
                    pendingDeleteFile = null
                }
            }
        }
    }
    /** v12：重新下载已下载作品（只补缺失文件，交给多任务管理器）。 */
    val redownloadLocalWork: (AsmrLocalStore.LocalWork) -> Unit = { work ->
        val currentService = state.service()
        val base = AsmrDownloads.parseDirectory(state.downloadDir())
        when {
            currentService == null -> status = "ASMR.ONE 服务未就绪"
            base == null -> status = "请先在配置页填写存储目录（download.dir）"
            else -> scope.launch {
                reportStatus("正在准备重新下载：${work.title()}…")
                try {
                    val refreshed = withContext(Dispatchers.IO) { state.detail(work.workId()) }
                    val allFiles = state.allFiles(refreshed)
                    val existingKeys = withContext(Dispatchers.IO) {
                        AsmrLocalStore.read(AsmrLocalStore.workDir(base, work.workId(), work.title()))
                            ?.byKey()?.keys?.toSet() ?: emptySet()
                    }
                    val missing = allFiles.filter {
                        AsmrLocalStore.fileKey(it) !in existingKeys
                    }
                    if (missing.isEmpty()) {
                        showToast("已全部下载", false)
                        reportStatus("已全部下载")
                    } else {
                        val cover = if (refreshed.work().coverUrl().isNotBlank()) {
                            withContext(Dispatchers.IO) { state.cover(refreshed.work().coverUrl()) }
                        } else {
                            null
                        }
                        val task = withContext(Dispatchers.IO) {
                            currentService.downloadManager().submit(
                                refreshed.work().title(), refreshed.work(), missing, base, cover,
                            )
                        }
                        if (task == null) {
                            showToast("该作品已在下载队列中", true)
                            reportStatus("该作品已在下载队列中")
                        } else {
                            showToast("已提交重新下载：${missing.size} 个文件", false)
                            reportStatus("已提交重新下载（${missing.size} 个文件），进度见「已下载」页")
                            downloadWake += 1
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    reportStatus("重新下载失败：" + state.describe(failure))
                }
            }
        }
    }
    // 浏览（列表/搜索/热门）：筛选在无关键词时也生效；始终使用服务端分页与 totalCount。
    LaunchedEffect(
        appliedQuery,
        popular,
        page,
        reloadToken,
        browseFilter.order,
        browseFilter.ascending,
        browseFilter.subtitleOnly,
    ) {
        if (service == null) {
            error = "ASMR.ONE 服务未就绪，请重新启用插件"
            return@LaunchedEffect
        }
        loading = true
        error = null
        try {
            val wanted = state.pageSize()
            val sort = if (browseFilter.ascending) "asc" else "desc"
            val result = withContext(Dispatchers.IO) {
                if (popular) {
                    state.browseFiltered(
                        page,
                        browseFilter.order,
                        sort,
                        browseFilter.subtitleOnly,
                        true,
                    )
                } else {
                    // v23：任意 order（含 price / nsfw）走 orderedPage；失败回退旧筛选接口。
                    state.orderedPage(
                        appliedQuery,
                        page,
                        browseFilter.order,
                        sort,
                        browseFilter.subtitleOnly,
                    )
                }
            }
            works = result.items()
            total = result.totalCount()
            pageSize = if (result.pageSize() > 0) result.pageSize() else wanted
            hasNextPage = total < 0L ||
                page.toLong() * pageSize.toLong() < total
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            error = state.describe(failure)
            works = emptyList()
            hasNextPage = false
        } finally {
            loading = false
        }
    }

    // 收藏（需要登录）。
    // v22：排序 / 仅字幕变化时用 task-44 的带参重载重新请求（旧后端自动回退旧签名）。
    // v23：读取收藏 Tab 自己的筛选状态，不受浏览页影响。
    LaunchedEffect(
        tab,
        favPage,
        favReload,
        account,
        favFilter.order,
        favFilter.ascending,
        favFilter.subtitleOnly,
    ) {
        if (tab != PageTab.FAVORITES) return@LaunchedEffect
        if (account.isBlank()) {
            favWorks = emptyList()
            favError = null
            return@LaunchedEffect
        }
        if (!state.favoritesAvailable()) {
            favError = "收藏接口准备中：等待数据接口更新后再试。"
            return@LaunchedEffect
        }
        favLoading = true
        favError = null
        try {
            val sort = if (favFilter.ascending) "asc" else "desc"
            val result = withContext(Dispatchers.IO) {
                if (state.reviewFilterAvailable()) {
                    state.reviewWorksFiltered(
                        favPage, favFilter.order, sort, favFilter.subtitleOnly,
                    )
                } else {
                    state.reviewWorks(favPage)
                }
            }
            favWorks = result.items()
            favTotal = result.totalCount()
            favPageSize = result.pageSize()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            favError = state.describe(failure)
            favWorks = emptyList()
        } finally {
            favLoading = false
        }
    }

    // 我的歌单（需要登录）。
    LaunchedEffect(tab, playlistPage, playlistReload, account, selectedPlaylist) {
        if (tab != PageTab.PLAYLISTS || selectedPlaylist != null) return@LaunchedEffect
        if (account.isBlank()) {
            playlists = emptyList()
            playlistError = null
            return@LaunchedEffect
        }
        if (!state.playlistsAvailable()) {
            playlistError = "歌单接口准备中：等待数据接口更新后再试。"
            return@LaunchedEffect
        }
        playlistLoading = true
        playlistError = null
        try {
            playlists = withContext(Dispatchers.IO) { state.playlists(playlistPage) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            playlistError = state.describe(failure)
            playlists = emptyList()
        } finally {
            playlistLoading = false
        }
    }

    // 歌单内作品。
    // v22：排序 / 仅字幕变化时用 task-44 的带参重载重新请求（旧后端自动回退旧签名）。
    // v23：读取歌单 Tab 自己的筛选状态。
    LaunchedEffect(
        selectedPlaylist,
        playlistWorksPage,
        playlistWorksReload,
        playlistFilter.order,
        playlistFilter.ascending,
        playlistFilter.subtitleOnly,
    ) {
        val target = selectedPlaylist ?: return@LaunchedEffect
        if (!state.playlistWorksAvailable()) {
            playlistWorksError = "歌单作品接口准备中：等待数据接口更新后再试。"
            return@LaunchedEffect
        }
        playlistWorksLoading = true
        playlistWorksError = null
        try {
            val sort = if (playlistFilter.ascending) "asc" else "desc"
            val result = withContext(Dispatchers.IO) {
                if (state.playlistWorksFilterAvailable()) {
                    state.playlistWorksFiltered(
                        target.id(), playlistWorksPage,
                        playlistFilter.order, sort, playlistFilter.subtitleOnly,
                    )
                } else {
                    state.playlistWorks(target.id(), playlistWorksPage)
                }
            }
            playlistWorks = result.items()
            playlistWorksTotal = result.totalCount()
            playlistWorksSize = result.pageSize()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            playlistWorksError = state.describe(failure)
            playlistWorks = emptyList()
        } finally {
            playlistWorksLoading = false
        }
    }

    LaunchedEffect(selected) {
        val work = selected ?: return@LaunchedEffect
        val startSeq = statusSeq
        detail = null
        detailError = null
        detailLoading = true
        audioIndex = 0
        try {
            detail = withContext(Dispatchers.IO) { state.detail(work.id()) }
            // v23：加载完成（seq 未被新操作覆盖）才写「已打开」；若已被播放等提示取代则不覆盖。
            if (status.startsWith("正在加载作品详情")) {
                writeStatusIfCurrent(startSeq, "已打开线上详情：" + work.title())
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            detailError = state.describe(failure)
            writeStatusIfCurrent(startSeq, "加载作品详情失败：" + state.describe(failure))
        } finally {
            detailLoading = false
        }
    }

    val playDetail: (AsmrWorkDetail?, Int) -> Unit = { target, index ->
        if (target == null) {
            reportStatus("请先打开作品详情")
        } else if (!playing) {
            playing = true
            reportStatus("正在提交到 Salt 播放队列…")
            val startSeq = statusSeq
            scope.launch {
                try {
                    val targetDetail = target
                    val message = withContext(Dispatchers.IO) {
                        // v18：播放前注册该作品已上传的本地字幕（在线播放也能生效）。
                        registerUploadedOnlineSubtitles(
                            AsmrDownloads.parseDirectory(state.downloadDir()), targetDetail,
                        )
                        state.play(targetDetail, index)
                    }
                    writeStatusIfCurrent(startSeq, message)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    writeStatusIfCurrent(startSeq, "播放失败：" + state.describe(failure))
                } finally {
                    playing = false
                }
            }
        }
    }

    val playSingle: (AsmrAudioFile) -> Unit = { file ->
        val target = detail
        val work = target?.work()
        if (target != null && work != null && !playing) {
            playing = true
            reportStatus("正在播放单曲：" + file.title())
            val startSeq = statusSeq
            scope.launch {
                try {
                    // 只把这一首提交给 Salt：点哪个播哪个。
                    val single = AsmrWorkDetail(work, listOf(file), target.textFiles())
                    val message = withContext(Dispatchers.IO) {
                        registerUploadedOnlineSubtitles(
                            AsmrDownloads.parseDirectory(state.downloadDir()), target,
                        )
                        state.play(single, 0)
                    }
                    writeStatusIfCurrent(startSeq, message)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    writeStatusIfCurrent(startSeq, "播放失败：" + state.describe(failure))
                } finally {
                    playing = false
                }
            }
        }
    }

    val submitSearch: () -> Unit = {
        appliedQuery = query.trim()
        page = 1
        reloadToken += 1
    }

    val openDetail: (AsmrWork) -> Unit = { work ->
        // v22：记录进入详情时的 Tab，供详情页「返回列表」回到原 Tab。
        detailOriginTab = tab
        // v23：点击瞬间立即更新底部提示，详情内容由 LaunchedEffect 异步加载。
        reportStatus("正在加载作品详情：${work.title()}…")
        selected = work
    }
    val playWork: (AsmrWork) -> Unit = { work ->
        detailOriginTab = tab
        reportStatus("正在加载作品详情：" + work.title() + "…")
        val startSeq = statusSeq
        selected = work
        scope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) { state.detail(work.id()) }
                if (!statusWriteAllowed(startSeq, statusSeq)) {
                    return@launch
                }
                val message = withContext(Dispatchers.IO) {
                    // v18：播放前注册该作品已上传的本地字幕。
                    registerUploadedOnlineSubtitles(
                        AsmrDownloads.parseDirectory(state.downloadDir()), loaded,
                    )
                    state.play(loaded, 0)
                }
                writeStatusIfCurrent(startSeq, message)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                writeStatusIfCurrent(startSeq, "播放失败：" + state.describe(failure))
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Color(palette.pageBackground().toULong()))) {
        Column(Modifier.fillMaxSize()) {
            HeaderRow(
                ui = ui,
                palette = palette,
                account = account,
                onLogin = { loginOpen = true },
                onReturnCurrent = returnCurrentPlay,
                returnBusy = detailLoading,
                onLogout = {
                    if (!loginBusy) {
                        loginBusy = true
                        scope.launch {
                            try {
                                // v23：IO 只取结果，回主线程再写 Compose 状态。
                                val message = withContext(Dispatchers.IO) { state.logout().get() }
                                reportStatus(message)
                                account = state.accountName()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Throwable) {
                                reportStatus("登出失败：" + state.describe(failure))
                            } finally {
                                loginBusy = false
                            }
                        }
                    }
                },
                onRefresh = {
                    when (tab) {
                        PageTab.BROWSE -> reloadToken += 1
                        PageTab.FAVORITES -> favReload += 1
                        PageTab.PLAYLISTS -> {
                            if (selectedPlaylist == null) playlistReload += 1 else playlistWorksReload += 1
                        }
                        PageTab.HISTORY -> historyRefresh += 1
                        PageTab.DOWNLOADED -> localRefresh += 1
                        PageTab.SUBTITLES -> subtitlesRefresh += 1
                    }
                },
            )
            StatusBar(
                ui,
                palette,
                status.ifBlank { "提示：单击作品查看详情，双击直接播放" },
                domainText + " · " + state.cacheState(),
            )
            TabsRow(
                ui = ui,
                palette = palette,
                tab = tab,
                onTab = { next ->
                    // v16：任意 Tab 点击（含当前 Tab）都先清掉详情/作用域/本地详情等深层状态，
                    // 再回到该 Tab 的根列表；否则「浏览详情里点浏览」只会改 tab，内容区仍优先
                    // 渲染 detail（旧逻辑只在 next != BROWSE 时清 detail）。
                    // 已在根列表时这些赋值都是幂等的（清空/置 null 不改变界面）。
                    // v23：先判断是否从详情/关联搜索返回，再同步更新底部提示并自增 statusSeq，
                    // 旧详情/播放异步回调因 seq 不匹配不会覆盖这条新提示。
                    val leavingDeep = selected != null || detail != null ||
                        detailError != null || detailLoading ||
                        localSelected != null || scopeTitle != null ||
                        scopeReturnDetail != null
                    selected = null
                    detail = null
                    detailError = null
                    detailLoading = false
                    localSelected = null
                    scopeTitle = null
                    scopeTag = ""
                    scopeWorks = emptyList()
                    scopeError = null
                    scopeLoading = false
                    scopeCircleId = 0L
                    scopeVaName = ""
                    scopeReturnDetail = null
                    scopeReturnLocal = null
                    selectedPlaylist = null
                    playlistWorks = emptyList()
                    playlistWorksError = null
                    subtitleGroupWorkId = 0L
                    detailOriginTab = next
                    tab = next
                    reportStatus(tabSwitchStatus(next.label, leavingDeep))
                },
            )
            if (detail == null) {
                when (tab) {
                    PageTab.BROWSE -> {
                        SearchRow(
                            ui = ui,
                            palette = palette,
                            field = searchField,
                            onFieldChange = { value ->
                                searchField = value
                                query = value.text
                            },
                            onClear = {
                                searchField = TextFieldValue("")
                                query = ""
                                appliedQuery = ""
                                scopeTitle = null
                                page = 1
                                reloadToken += 1
                            },
                            searching = loading,
                            focused = searchFocused,
                            onFocusChange = { searchFocused = it },
                            popular = popular,
                            onSourceChange = { sourcePopular ->
                                popular = sourcePopular
                                page = 1
                                reloadToken += 1
                            },
                            hasNext = if (total >= 0) {
                                (page.toLong() * pageSize.toLong()) < total
                            } else {
                                works.isNotEmpty()
                            },
                            onPrevious = if (page > 1) {
                                { page -= 1 }
                            } else {
                                null
                            },
                            onNext = {
                                if (hasNextPage) {
                                    page += 1
                                }
                            },
                            onSearch = submitSearch,
                            filterOpen = browseFilter.filterOpen,
                            onToggleFilter = {
                                browseFilter.filterOpen = !browseFilter.filterOpen
                            },
                            jump = {
                                PageJump(
                                    ui = ui,
                                    palette = palette,
                                    totalPages = if (total >= 0) {
                                        pageCount(total, pageSize)
                                    } else {
                                        page + 1
                                    },
                                    onJump = { target -> page = target.coerceAtLeast(1) },
                                )
                            },
                        )
                        // v24：筛选行默认收起；排序/方向/仅字幕显示在控制行下方。
                        if (browseFilter.filterOpen) {
                            FilterRow(
                                ui = ui,
                                palette = palette,
                                order = browseFilter.order,
                                ascending = browseFilter.ascending,
                                subtitleOnly = browseFilter.subtitleOnly,
                                filterAvailable = if (appliedQuery.isNotBlank()) {
                                    state.searchFilterAvailable()
                                } else {
                                    state.browseFilterAvailable()
                                },
                                effective = true,
                                popular = popular,
                                onOrder = { next ->
                                    browseFilter.order = next
                                    browseFilter.ascending = normalizeDirection(
                                        next, browseFilter.ascending,
                                    )
                                    page = 1
                                    reloadToken += 1
                                },
                                onDirection = {
                                    browseFilter.ascending = !browseFilter.ascending
                                    page = 1
                                    reloadToken += 1
                                },
                                onSubtitleOnly = {
                                    browseFilter.subtitleOnly = !browseFilter.subtitleOnly
                                    page = 1
                                    reloadToken += 1
                                },
                            )
                        }
                        StatusRow(
                            ui = ui,
                            palette = palette,
                            page = page,
                            pageSize = pageSize,
                            total = total,
                            count = works.size,
                            loading = loading,
                            error = error,
                        )
                    }

                    PageTab.FAVORITES -> {
                        // v22：每页作品数 → 页码信息放 subtitle（Pager 只留上一页/下一页）。
                        val favPages = pageCount(favTotal, favPageSize)
                        SectionHeader(
                            ui = ui,
                            palette = palette,
                            title = "我的收藏",
                            subtitle = when {
                                account.isBlank() -> "需要登录后查看收藏"
                                favError != null -> "加载失败"
                                favLoading -> "正在加载…"
                                favTotal >= 0 && favPages > 0 ->
                                    "共 $favTotal 个作品 · 第 $favPage / $favPages 页"
                                else -> "第 $favPage 页"
                            },
                            pager = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Pager(
                                        ui = ui,
                                        palette = palette,
                                        onPrevious = if (favPage > 1) {
                                            { favPage -= 1 }
                                        } else {
                                            null
                                        },
                                        hasNext = favTotal < 0 ||
                                            (favPage.toLong() * favPageSize.toLong()) < favTotal,
                                        onNext = { favPage += 1 },
                                    )
                                    // v24：跳转框在「下一页」右侧（按钮左 + 页码框右）。
                                    PageJump(
                                        ui = ui,
                                        palette = palette,
                                        totalPages = if (favPages > 0) favPages else favPage + 1,
                                        onJump = { target -> favPage = target.coerceAtLeast(1) },
                                    )
                                    TabButton(ui, palette, "筛选", favFilter.filterOpen) {
                                        favFilter.filterOpen = !favFilter.filterOpen
                                    }
                                }
                            },
                        )
                        // v23：收藏筛选行使用收藏 Tab 自己的状态（与浏览页互不影响）。
                        if (favFilter.filterOpen) {
                            FilterRow(
                                ui = ui,
                                palette = palette,
                                order = favFilter.order,
                                ascending = favFilter.ascending,
                                subtitleOnly = favFilter.subtitleOnly,
                                filterAvailable = state.reviewFilterAvailable(),
                                effective = true,
                                popular = false,
                                onOrder = { next ->
                                    favFilter.order = next
                                    favFilter.ascending = normalizeDirection(
                                        next, favFilter.ascending,
                                    )
                                    favPage = 1
                                    favReload += 1
                                },
                                onDirection = {
                                    favFilter.ascending = !favFilter.ascending
                                    favPage = 1
                                    favReload += 1
                                },
                                onSubtitleOnly = {
                                    favFilter.subtitleOnly = !favFilter.subtitleOnly
                                    favPage = 1
                                    favReload += 1
                                },
                            )
                        }
                    }

                    PageTab.DOWNLOADED -> SectionHeader(
                        ui = ui,
                        palette = palette,
                        title = "已下载（离线）",
                        subtitle = when {
                            localWorksLoading -> "正在扫描…"
                            localWorks.isEmpty() -> "还没有下载作品"
                            else -> "共 ${localWorks.size} 个作品 · 完全离线可用"
                        },
                        pager = {
                            ActionButton(ui, palette, "重新扫描", onClick = { localRefresh += 1 })
                        },
                    )

                    PageTab.SUBTITLES -> {
                        val group = findSubtitleGroup(subtitleGroups, subtitleGroupWorkId)
                        SectionHeader(
                            ui = ui,
                            palette = palette,
                            title = if (group == null) {
                                "本地字幕"
                            } else {
                                "本地字幕 · " + subtitleGroupLabel(group)
                            },
                            subtitle = when {
                                subtitlesLoading -> "正在加载…"
                                subtitles.isEmpty() ->
                                    "还没有上传字幕：在作品详情（在线/本地）点「上传字幕」"
                                group == null ->
                                    "共 ${subtitleGroups.size} 个作品 · ${subtitles.size} 条字幕"
                                else ->
                                    "共 ${group.count} 条字幕 · 最近 " +
                                        formatUploadTime(group.latestUploadedAt)
                            },
                            pager = {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (group != null) {
                                        ActionButton(
                                            ui,
                                            palette,
                                            "返回列表",
                                            onClick = { subtitleGroupWorkId = 0L },
                                        )
                                    }
                                    ActionButton(
                                        ui,
                                        palette,
                                        "刷新",
                                        onClick = { subtitlesRefresh += 1 },
                                    )
                                }
                            },
                        )
                    }

                    PageTab.PLAYLISTS -> {
                        // v22：选中歌单时页码信息放 subtitle（Pager 只留上一页/下一页）。
                        val playlistPages = pageCount(playlistWorksTotal, playlistWorksSize)
                        SectionHeader(
                            ui = ui,
                            palette = palette,
                            title = if (selectedPlaylist == null) {
                                "我的歌单"
                            } else {
                                "歌单 · " + displayPlaylistName(selectedPlaylist?.name() ?: "")
                            },
                            subtitle = when {
                                account.isBlank() -> "需要登录后查看歌单"
                                selectedPlaylist == null && playlistError != null -> "加载失败"
                                selectedPlaylist == null && playlistLoading -> "正在加载…"
                                selectedPlaylist != null && playlistWorksError != null -> "加载失败"
                                selectedPlaylist != null && playlistWorksLoading -> "正在加载…"
                                selectedPlaylist == null -> "共 ${playlists.size} 个歌单"
                                playlistWorksTotal >= 0 && playlistPages > 0 ->
                                    "共 $playlistWorksTotal 个作品 · " +
                                        "第 $playlistWorksPage / $playlistPages 页"
                                else -> "第 $playlistWorksPage 页"
                            },
                            onBack = if (selectedPlaylist != null) {
                                {
                                    selectedPlaylist = null
                                    playlistWorks = emptyList()
                                    playlistWorksError = null
                                    playlistWorksPage = 1
                                }
                            } else {
                                null
                            },
                            pager = if (selectedPlaylist != null) {
                                {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Pager(
                                            ui = ui,
                                            palette = palette,
                                            onPrevious = if (playlistWorksPage > 1) {
                                                { playlistWorksPage -= 1 }
                                            } else {
                                                null
                                            },
                                            hasNext = playlistWorksTotal < 0 ||
                                                (playlistWorksPage.toLong() *
                                                    playlistWorksSize.toLong()) < playlistWorksTotal,
                                            onNext = { playlistWorksPage += 1 },
                                        )
                                        // v24：跳转框在「下一页」右侧。
                                        PageJump(
                                            ui = ui,
                                            palette = palette,
                                            totalPages = if (playlistPages > 0) {
                                                playlistPages
                                            } else {
                                                playlistWorksPage + 1
                                            },
                                            onJump = { target ->
                                                playlistWorksPage = target.coerceAtLeast(1)
                                            },
                                        )
                                        TabButton(ui, palette, "筛选", playlistFilter.filterOpen) {
                                            playlistFilter.filterOpen = !playlistFilter.filterOpen
                                        }
                                    }
                                }
                            } else {
                                null
                            },
                        )
                        // v23：歌单筛选行使用歌单 Tab 自己的状态（与浏览/收藏互不影响）。
                        if (selectedPlaylist != null && playlistFilter.filterOpen) {
                            FilterRow(
                                ui = ui,
                                palette = palette,
                                order = playlistFilter.order,
                                ascending = playlistFilter.ascending,
                                subtitleOnly = playlistFilter.subtitleOnly,
                                filterAvailable = state.playlistWorksFilterAvailable(),
                                effective = true,
                                popular = false,
                                onOrder = { next ->
                                    playlistFilter.order = next
                                    playlistFilter.ascending = normalizeDirection(
                                        next, playlistFilter.ascending,
                                    )
                                    playlistWorksPage = 1
                                    playlistWorksReload += 1
                                },
                                onDirection = {
                                    playlistFilter.ascending = !playlistFilter.ascending
                                    playlistWorksPage = 1
                                    playlistWorksReload += 1
                                },
                                onSubtitleOnly = {
                                    playlistFilter.subtitleOnly = !playlistFilter.subtitleOnly
                                    playlistWorksPage = 1
                                    playlistWorksReload += 1
                                },
                            )
                        }
                    }

                    PageTab.HISTORY -> SectionHeader(
                        ui = ui,
                        palette = palette,
                        title = "历史浏览",
                        subtitle = when {
                            historyLimit <= 0 ->
                                "已关闭记录（可在 设置 → 历史浏览记录保存数量 开启）"
                            historyLoading -> "正在加载…"
                            historyEntries.isEmpty() -> "还没有浏览记录"
                            else -> "共 ${historyEntries.size} 条 · 最多保存 $historyLimit 条"
                        },
                        pager = {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                ActionButton(
                                    ui,
                                    palette,
                                    "清空历史",
                                    enabled = historyEntries.isNotEmpty() && !historyClearBusy,
                                    onClick = { historyClearPending = true },
                                )
                                ActionButton(
                                    ui,
                                    palette,
                                    "刷新",
                                    onClick = { historyRefresh += 1 },
                                )
                            }
                        },
                    )
                }
            }
            Box(
                Modifier.fillMaxWidth().height(1.dp)
                    .background(Color(palette.secondary().toULong()).copy(alpha = 0.35f)),
            )
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val configuredColumns = state.gridColumns()
                val autoColumns = ((maxWidth.value / 200f).toInt()).coerceIn(1, 8)
                val columns = if (configuredColumns in 2..6) configuredColumns else autoColumns
                when {
                    detail != null || detailLoading || detailError != null -> DetailPanel(
                        ui = ui,
                        palette = palette,
                        state = state,
                        loggedIn = account.isNotBlank(),
                        onLogin = { loginOpen = true },
                        detail = detail,
                        loading = detailLoading,
                        error = detailError,
                        audioIndex = audioIndex,
                        onSelectAudio = { index, file ->
                            audioIndex = index
                            playSingle(file)
                        },
                        onPlayAll = { playDetail(detail, 0) },
                        onBack = {
                            // v22：返回进入详情时的 Tab（收藏/歌单/历史/浏览），而不是固定回浏览页。
                            val origin = detailOriginTab
                            selected = null
                            detail = null
                            detailError = null
                            detailLoading = false
                            scopeTitle = null
                            scopeTag = ""
                            scopeWorks = emptyList()
                            scopeError = null
                            scopeReturnDetail = null
                            scopeReturnLocal = null
                            detailOriginTab = PageTab.BROWSE
                            tab = when (origin) {
                                PageTab.FAVORITES, PageTab.PLAYLISTS,
                                PageTab.HISTORY, PageTab.DOWNLOADED,
                                PageTab.SUBTITLES -> origin
                                else -> PageTab.BROWSE
                            }
                            reportStatus("已返回列表")
                        },
                        playing = playing,
                        onStatus = { message -> status = message },
                        onDownloadAll = { files -> startDownload(files) },
                        onDownloadFile = { file -> startDownload(listOf(file)) },
                        onPreviewImage = previewImageAt,
                        onOpenFile = openExternalFile,
                        downloadedKeys = downloadedKeys,
                        onCreatePlaylistAndAdd = { targetWorkId ->
                            playlistAddTargetWorkId = targetWorkId
                            createPlaylistOpen = true
                        },
                        membershipRefresh = membershipRefresh,
                        onPreviewCover = { coverWork -> previewCover(coverWork) },
                        onOpenCircle = openCircle,
                        onOpenVa = openVa,
                        onOpenTag = openTag,
                        onUploadSubtitle = uploadSubtitle,
                        detailTopSignal = detailTopSignal,
                    )

                    localSelected != null -> LocalDetailPanel(
                        ui = ui,
                        palette = palette,
                        work = localSelected!!,
                        playing = localPlaying,
                        audioIndex = localAudioIndex,
                        onBack = { localSelected = null },
                        onPlayAll = { work -> playLocalWork(work, 0) },
                        onPlayFile = { work, index ->
                            localAudioIndex = index
                            playLocalWork(work, index)
                        },
                        onDelete = { work -> deleteLocalWork(work) },
                        onRedownload = { work -> redownloadLocalWork(work) },
                        onDeleteFile = { file ->
                            val current = localSelected
                            if (current != null) pendingDeleteFile = current to file
                        },
                        onPreviewCover = previewLocalCover,
                        onPreviewImages = previewLocalImages,
                        onUploadSubtitle = uploadSubtitle,
                        onOpenOnline = openLocalWorkOnline,
                        onOpenTag = openTag,
                        onReveal = { work -> revealLocalPath(work.dir()?.toString().orEmpty()) },
                        onStatus = { message -> status = message },
                    )

                    // v22：scope 不再强制切到浏览 Tab；从收藏/歌单/历史详情进入社团/声优后仍保留原 Tab。
                    scopeTitle != null -> ScopeWorksContent(
                        ui = ui,
                        palette = palette,
                        columns = columns,
                        title = scopeTitle ?: "",
                        downloadedWorkIds = downloadedWorkIds,
                        works = scopeWorks,
                        loading = scopeLoading,
                        error = scopeError,
                        page = scopePage,
                        backLabel = if (scopeReturnDetail != null || scopeReturnLocal != null) {
                            "返回作品"
                        } else {
                            "返回列表"
                        },
                        onBack = {
                            val origin = scopeReturnDetail
                            val originLocal = scopeReturnLocal
                            scopeTitle = null
                            scopeTag = ""
                            scopeWorks = emptyList()
                            scopeError = null
                            scopeReturnDetail = null
                            scopeReturnLocal = null
                            detail = null
                            localSelected = null
                            if (origin != null) {
                                detail = origin
                                detailTopSignal += 1
                                reportStatus("已返回作品详情")
                            } else if (originLocal != null) {
                                // v25：标签搜索来自本地详情；本地作品仍在则回本地详情，否则回已下载列表。
                                val stillThere = originLocal.dir()?.let {
                                    java.nio.file.Files.isDirectory(it)
                                } ?: false
                                if (stillThere) {
                                    localSelected = originLocal
                                    reportStatus("已返回本地详情")
                                } else {
                                    tab = PageTab.DOWNLOADED
                                    showToast("本地作品已不可用，已返回已下载列表", true)
                                    reportStatus("已返回已下载列表")
                                }
                            } else {
                                // 无来源详情：留在当前 Tab 的根列表。
                                reportStatus("已返回列表")
                            }
                        },
                        onOpen = openDetail,
                        onPlay = playWork,
                        totalPages = if (scopeWorks.isEmpty()) 0 else scopePage + 1,
                        onJump = { target -> scopePage = target.coerceAtLeast(1) },
                        onPrevious = if (scopePage > 1) {
                            { scopePage -= 1 }
                        } else {
                            null
                        },
                        onNext = if (scopeWorks.isNotEmpty()) {
                            { scopePage += 1 }
                        } else {
                            null
                        },
                    )
                    tab == PageTab.BROWSE -> {
                        when {
                            loading && works.isEmpty() -> Notice(ui, palette, "正在加载 ASMR.ONE 作品…")
                            error != null -> Notice(
                                ui,
                                palette,
                                (error ?: "加载失败") + "；网络可用后可切换到「已下载」离线收听。",
                                retry = { reloadToken += 1 },
                            )
                            works.isEmpty() ->
                                Notice(ui, palette, "没有找到作品，换个关键词或来源试试。")
                            else -> WorkGrid(
                                ui = ui,
                                palette = palette,
                                works = works,
                                downloadedWorkIds = downloadedWorkIds,
                                columns = columns,
                                selected = selected,
                                onOpen = openDetail,
                                onPlay = playWork,
                            )
                        }
                    }

                    tab == PageTab.FAVORITES -> FavoritesContent(
                        ui = ui,
                        palette = palette,
                        columns = columns,
                        downloadedWorkIds = downloadedWorkIds,
                        account = account,
                        available = state.favoritesAvailable(),
                        works = visibleWorks(favWorks, favFilter.subtitleOnly),
                        loading = favLoading,
                        error = favError,
                        onLogin = { loginOpen = true },
                        onOpen = openDetail,
                        onPlay = playWork,
                        page = favPage,
                        totalPages = if (favTotal >= 0) {
                            (((favTotal + favPageSize - 1) / favPageSize).toInt()).coerceAtLeast(1)
                        } else {
                            favPage + 1
                        },
                        onJump = { target -> favPage = target.coerceAtLeast(1) },
                    )

                    tab == PageTab.DOWNLOADED -> DownloadTabContent(
                        ui = ui,
                        palette = palette,
                        works = localWorks,
                        loading = localWorksLoading,
                        downloadDir = state.downloadDir(),
                        onOpen = { work -> localSelected = work },
                        onRefresh = { localRefresh += 1 },
                        manager = state.service()?.downloadManager(),
                        tick = downloadTick,
                        onCancelTask = { task ->
                            state.service()?.downloadManager()?.cancel(task)
                            downloadWake += 1
                        },
                        onClearFinished = {
                            state.service()?.downloadManager()?.clearFinished()
                            downloadWake += 1
                        },
                    )

                    // v21：历史浏览（关闭记录时只显示提示；已有历史保留，可清空）。
                    tab == PageTab.HISTORY -> HistoryContent(
                        ui = ui,
                        palette = palette,
                        columns = columns,
                        entries = historyEntries,
                        loading = historyLoading,
                        limit = historyLimit,
                        localWorkIds = localWorkIdSet(localWorks),
                        onOpen = { entry -> openHistoryEntry(entry) },
                        onRemove = { entry -> removeHistoryEntry(entry) },
                    )

                    // v18/v19：本地字幕板块（一级按作品分组 → 二级字幕列表；定位/查看作品/删除/右键重命名）。
                    tab == PageTab.SUBTITLES -> LocalSubtitlesContent(
                        ui = ui,
                        palette = palette,
                        subtitles = subtitles,
                        groups = subtitleGroups,
                        openWorkId = subtitleGroupWorkId,
                        loading = subtitlesLoading,
                        localWorkIds = localWorkIdSet(localWorks),
                        onOpenGroup = { workId -> subtitleGroupWorkId = workId },
                        onOpenWork = { entry -> openSubtitleWork(entry) },
                        onLocate = { entry -> revealLocalPath(entry.path().toString()) },
                        onDelete = { entry -> deleteSubtitle(entry) },
                        onRename = { entry ->
                            pendingRenameSubtitle = entry
                            renameSubtitleText = entry.fileName().removeSuffix(".lrc")
                            renameSubtitleError = null
                        },
                    )

                    else -> PlaylistsContent(
                        ui = ui,
                        palette = palette,
                        columns = columns,
                        downloadedWorkIds = downloadedWorkIds,
                        account = account,
                        playlistsAvailable = state.playlistsAvailable(),
                        playlistWorksAvailable = state.playlistWorksAvailable(),
                        playlists = playlists,
                        playlistLoading = playlistLoading,
                        playlistError = playlistError,
                        selectedPlaylist = selectedPlaylist,
                        works = visibleWorks(playlistWorks, playlistFilter.subtitleOnly),
                        worksLoading = playlistWorksLoading,
                        worksError = playlistWorksError,
                        onLogin = { loginOpen = true },
                        onCreatePlaylist = { createPlaylistOpen = true },
                        onOpenPlaylist = { playlist ->
                            selectedPlaylist = playlist
                            playlistWorks = emptyList()
                            playlistWorksError = null
                            playlistWorksPage = 1
                        },
                        onOpenWork = openDetail,
                        onPlayWork = playWork,
                        worksPage = playlistWorksPage,
                        totalPages = if (playlistWorksTotal >= 0) {
                            (((playlistWorksTotal + playlistWorksSize - 1) / playlistWorksSize).toInt()).coerceAtLeast(1)
                        } else {
                            playlistWorksPage + 1
                        },
                        onJump = { target -> playlistWorksPage = target.coerceAtLeast(1) },
                    )
                }
            }
        }
        if (loginOpen) {
            LoginOverlay(
                ui = ui,
                palette = palette,
                state = state,
                user = loginUser,
                password = loginPassword,
                error = loginError,
                busy = loginBusy,
                onUserChange = { loginUser = it },
                onPasswordChange = { loginPassword = it },
                onDismiss = {
                    if (!loginBusy) {
                        loginOpen = false
                        loginPassword = ""
                        loginError = null
                    }
                },
                onSubmit = {
                    if (!loginBusy) {
                        loginBusy = true
                        loginError = null
                        scope.launch {
                            try {
                                val message = withContext(Dispatchers.IO) {
                                    state.login(loginUser.trim(), loginPassword).get()
                                }
                                account = state.accountName()
                                reportStatus(message)
                                loginOpen = false
                                loginPassword = ""
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Throwable) {
                                loginError = state.describe(failure)
                            } finally {
                                loginBusy = false
                            }
                        }
                    }
                },
            )
        }
        if (createPlaylistOpen) {
            CreatePlaylistDialog(
                ui = ui,
                palette = palette,
                name = createPlaylistName,
                error = createPlaylistError,
                busy = createPlaylistBusy,
                available = state.service()?.supportsCreatePlaylist() == true,
                onNameChange = { createPlaylistName = it; createPlaylistError = null },
                onDismiss = {
                    if (!createPlaylistBusy) {
                        createPlaylistOpen = false
                        createPlaylistError = null
                    }
                },
                onSubmit = submitCreatePlaylist,
            )
        }
        val deletePending = pendingDeleteFile
        if (deletePending != null) {
            ConfirmDeleteDialog(
                ui = ui,
                palette = palette,
                message = "删除文件「${deletePending.second.title()}」？\n只会删除本地文件并从索引移除，不可恢复。",
                busy = pendingDeleteBusy,
                onCancel = {
                    if (!pendingDeleteBusy) pendingDeleteFile = null
                },
                onConfirm = performDeleteLocalFile,
            )
        }
        // v21：清空历史浏览确认。
        if (historyClearPending) {
            ConfirmDeleteDialog(
                ui = ui,
                palette = palette,
                message = "清空全部浏览历史？\n只会删除历史记录，不会影响下载与歌单，不可恢复。",
                busy = historyClearBusy,
                onCancel = {
                    if (!historyClearBusy) historyClearPending = false
                },
                onConfirm = clearHistory,
            )
        }
        if (previewLoading || previewBytes != null) {
            val previewCount = if (previewLocalFiles.isNotEmpty()) {
                previewLocalFiles.size
            } else {
                previewEntries.size
            }
            ImagePreviewOverlay(
                ui = ui,
                palette = palette,
                title = previewTitle,
                bytes = previewBytes,
                loading = previewLoading,
                index = previewIndex,
                count = previewCount,
                onPrevious = if (previewIndex > 0) {
                    { previewNavigate(previewIndex - 1) }
                } else {
                    null
                },
                onNext = if (previewIndex < previewCount - 1) {
                    { previewNavigate(previewIndex + 1) }
                } else {
                    null
                },
                onClose = {
                    previewBytes = null
                    previewLoading = false
                    previewLocalFiles = emptyList()
                },
            )
        }

        // v18：字幕重命名对话框（右键本地字幕条目触发）。
        val renameTarget = pendingRenameSubtitle
        if (renameTarget != null) {
            RenameSubtitleDialog(
                ui = ui,
                palette = palette,
                value = renameSubtitleText,
                error = renameSubtitleError,
                busy = renameSubtitleBusy,
                onValueChange = { renameSubtitleText = it; renameSubtitleError = null },
                onDismiss = {
                    if (!renameSubtitleBusy) {
                        pendingRenameSubtitle = null
                        renameSubtitleError = null
                    }
                },
                onSubmit = submitRenameSubtitle,
            )
        }
    }
}

/** v6：图片预览浮层（全屏遮罩 + Fit；关闭后释放解码位图）。 */
/** v8：新建歌单对话框（名称校验 + 未登录/未就绪提示）。 */
/** v11：通用删除确认对话框（删除本地文件等）。 */
@Composable
private fun ConfirmDeleteDialog(
    ui: NativeUi,
    palette: NativeUi.Palette,
    message: String,
    busy: Boolean,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)).clickable { onCancel() },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.width(400.dp).clip(palette.shape())
                .background(Color(palette.pageBackground().toULong()))
                .clickable { }
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ui.text(
                "确认删除",
                Modifier,
                palette.main().copy(
                    color = Color(palette.text().toULong()),
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                ),
                currentComposer,
            )
            ui.text(
                message,
                Modifier.fillMaxWidth(),
                palette.sub().copy(color = Color(palette.text().toULong())),
                3,
                1,
                currentComposer,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton(ui, palette, "取消", enabled = !busy, onClick = onCancel)
                ActionButton(
                    ui,
                    palette,
                    if (busy) "删除中…" else "删除",
                    primary = true,
                    enabled = !busy,
                    onClick = onConfirm,
                )
            }
        }
    }
}
@Composable
private fun CreatePlaylistDialog(
    ui: NativeUi,
    palette: NativeUi.Palette,
    name: String,
    error: String?,
    busy: Boolean,
    available: Boolean,
    onNameChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onSubmit: () -> Unit,
) {
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)).clickable { onDismiss() },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.width(380.dp).clip(palette.shape())
                .background(Color(palette.pageBackground().toULong()))
                .clickable { }
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ui.text(
                "新建歌单",
                Modifier,
                palette.main().copy(
                    color = Color(palette.text().toULong()),
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                ),
                currentComposer,
            )
            ui.text(
                if (available) "输入歌单名称（最多 50 字）。" else "创建歌单接口准备中：等待 ASMR.ONE 数据接口更新后再试。",
                Modifier,
                palette.sub().copy(color = Color(palette.secondary().toULong())),
                currentComposer,
            )
            var nameFocused by remember { mutableStateOf(false) }
            Box(
                Modifier.fillMaxWidth().height(38.dp).clip(palette.shape())
                    .background(Color(palette.background().toULong()))
                    .border(
                        1.dp,
                        if (nameFocused) {
                            Color(palette.accent().toULong())
                        } else {
                            Color(palette.secondary().toULong()).copy(alpha = 0.55f)
                        },
                        palette.shape(),
                    )
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (name.isEmpty()) {
                    ui.text(
                        "歌单名称",
                        Modifier,
                        palette.sub().copy(color = Color(palette.text().toULong()).copy(alpha = 0.55f)),
                        currentComposer,
                    )
                }
                BasicTextField(
                    value = name,
                    onValueChange = onNameChange,
                    modifier = Modifier.fillMaxWidth().onFocusChanged { nameFocused = it.isFocused },
                    singleLine = true,
                    enabled = !busy && available,
                    textStyle = palette.main().copy(color = Color(palette.text().toULong())),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { onSubmit() }),
                )
            }
            if (error != null) {
                ui.text(
                    error,
                    Modifier,
                    palette.sub().copy(color = Color(palette.accent().toULong())),
                    2,
                    1,
                    currentComposer,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton(ui, palette, "取消", enabled = !busy, onClick = onDismiss)
                ActionButton(
                    ui,
                    palette,
                    if (busy) "创建中…" else "创建",
                    primary = true,
                    enabled = !busy && available && name.trim().isNotEmpty(),
                    onClick = onSubmit,
                )
            }
        }
    }
}

/** v18：RJ 右侧的 DLsite 超链接（文本 + 外链箭头图标，点击用系统浏览器打开）。 */
@Composable
private fun DlsiteLink(ui: NativeUi, palette: NativeUi.Palette, sourceId: String) {
    val url = dlsiteUrl(sourceId)
    Row(
        Modifier.clip(palette.shape())
            .background(Color(palette.accent().toULong()).copy(alpha = 0.16f))
            .clickable {
                if (url == null) {
                    toastThrottled(ui, "该作品没有 RJ 编号，无法打开 DLsite", true)
                } else if (!AsmrDownloads.browseUrl(url)) {
                    toastThrottled(ui, "无法打开 DLsite 链接（浏览器不可用）", true)
                }
            }
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ui.text(
            "DLsite",
            Modifier,
            palette.sub().copy(color = Color(palette.accent().toULong()), fontSize = 11.sp),
            currentComposer,
        )
        ui.text(
            "↗",
            Modifier,
            palette.sub().copy(color = Color(palette.accent().toULong()), fontSize = 12.sp),
            currentComposer,
        )
    }
}

/**
 * v25：可点击标签 chip（点击进入标签关联搜索）。
 *
 * <p>小内边距 + 圆角 + accent 文本，最小高度 24dp；详情信息区用 FlowRow 换行。</p>
 */
@Composable
private fun TagChip(
    ui: NativeUi,
    palette: NativeUi.Palette,
    tag: String,
    onClick: () -> Unit,
) {
    Box(
        Modifier.heightIn(min = 24.dp).clip(palette.shape())
            .background(Color(palette.accent().toULong()).copy(alpha = 0.12f))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        ui.text(
            tag,
            Modifier,
            palette.sub().copy(
                color = Color(palette.accent().toULong()),
                fontSize = 11.sp,
            ),
            currentComposer,
        )
    }
}

/**
 * v23：年龄分级徽标（R18 / 全年龄 / R15 等）。
 *
 * <p>放在 RJ 行内、DLsite 链接右侧，不再单独占一行；v24 字号加大。</p>
 */
@Composable
private fun AgeBadge(ui: NativeUi, palette: NativeUi.Palette, label: String) {
    if (label.isBlank()) {
        return
    }
    Box(
        Modifier.clip(palette.shape())
            .background(Color(palette.accent().toULong()).copy(alpha = 0.16f))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        ui.text(
            label,
            Modifier,
            palette.sub().copy(
                color = Color(palette.accent().toULong()),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            ),
            currentComposer,
        )
    }
}

/** v24：「含字幕」小徽标（跟随年龄徽标同一行）。 */
@Composable
private fun SubtitleBadge(ui: NativeUi, palette: NativeUi.Palette) {
    Box(
        Modifier.clip(palette.shape())
            .background(Color(palette.secondary().toULong()).copy(alpha = 0.18f))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        ui.text(
            "含字幕",
            Modifier,
            palette.sub().copy(
                color = Color(palette.secondary().toULong()),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            ),
            currentComposer,
        )
    }
}

/** v18：本地字幕重命名对话框（保留 .lrc 扩展名；重名由存储层自动加序号）。 */
@Composable
private fun RenameSubtitleDialog(
    ui: NativeUi,
    palette: NativeUi.Palette,
    value: String,
    error: String?,
    busy: Boolean,
    onValueChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onSubmit: () -> Unit,
) {
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)).clickable { onDismiss() },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.width(380.dp).clip(palette.shape())
                .background(Color(palette.pageBackground().toULong()))
                .clickable { }
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ui.text(
                "重命名字幕",
                Modifier,
                palette.main().copy(
                    color = Color(palette.text().toULong()),
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                ),
                currentComposer,
            )
            ui.text(
                "输入新的字幕文件名（无需输入 .lrc；重名会自动加序号）。",
                Modifier,
                palette.sub().copy(color = Color(palette.secondary().toULong())),
                currentComposer,
            )
            var focused by remember { mutableStateOf(false) }
            Box(
                Modifier.fillMaxWidth().height(38.dp).clip(palette.shape())
                    .background(Color(palette.background().toULong()))
                    .border(
                        1.dp,
                        if (focused) {
                            Color(palette.accent().toULong())
                        } else {
                            Color(palette.secondary().toULong()).copy(alpha = 0.55f)
                        },
                        palette.shape(),
                    )
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty()) {
                    ui.text(
                        "字幕文件名",
                        Modifier,
                        palette.sub().copy(color = Color(palette.text().toULong()).copy(alpha = 0.55f)),
                        currentComposer,
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = { input ->
                        if (!busy) {
                            onValueChange(input.take(120))
                        }
                    },
                    modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
                    singleLine = true,
                    textStyle = palette.main().copy(color = Color(palette.text().toULong())),
                    cursorBrush = SolidColor(Color(palette.accent().toULong())),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { onSubmit() }),
                )
            }
            if (error != null) {
                ui.text(
                    error,
                    Modifier,
                    palette.sub().copy(color = Color(palette.accent().toULong())),
                    2,
                    1,
                    currentComposer,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton(ui, palette, "取消", enabled = !busy, onClick = onDismiss)
                ActionButton(
                    ui,
                    palette,
                    if (busy) "重命名中…" else "重命名",
                    primary = true,
                    enabled = !busy && value.trim().isNotEmpty(),
                    onClick = onSubmit,
                )
            }
        }
    }
}

@Composable
private fun ImagePreviewOverlay(
    ui: NativeUi,
    palette: NativeUi.Palette,
    title: String,
    bytes: ByteArray?,
    loading: Boolean,
    index: Int,
    count: Int,
    onPrevious: (() -> Unit)?,
    onNext: (() -> Unit)?,
    onClose: () -> Unit,
) {
    val bitmap = rememberThumbnail(ui, bytes)
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }
    Box(
        Modifier.fillMaxSize()
            .focusRequester(focusRequester)
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) {
                    false
                } else {
                    when (event.key) {
                        Key.DirectionLeft -> {
                            onPrevious?.invoke()
                            true
                        }
                        Key.DirectionRight -> {
                            onNext?.invoke()
                            true
                        }
                        Key.Escape -> {
                            onClose()
                            true
                        }
                        else -> false
                    }
                }
            }
            .onPointerEvent(PointerEventType.Scroll) { event ->
                val delta = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                if (delta > 0f) {
                    onNext?.invoke()
                } else if (delta < 0f) {
                    onPrevious?.invoke()
                }
            }
            .focusable()
            .background(Color.Black.copy(alpha = 0.72f))
            .clickable { onClose() },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.fillMaxSize().padding(start = 24.dp, top = 24.dp, end = 24.dp, bottom = 96.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                ui.text(
                    title.ifBlank { "图片预览" },
                    Modifier.weight(1f),
                    palette.main().copy(color = Color.White),
                    1,
                    1,
                    currentComposer,
                )
                if (count > 1) {
                    ui.text(
                        "${index.coerceIn(0, count - 1) + 1} / $count",
                        Modifier,
                        palette.sub().copy(color = Color.White.copy(alpha = 0.85f)),
                        1,
                        1,
                        currentComposer,
                    )
                    Spacer(Modifier.width(8.dp))
                }
                PreviewControlButton(ui, palette, "关闭", true, onClose)
            }
            Row(
                Modifier.weight(1f).fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                    when {
                        bitmap != null -> Image(
                            bitmap = bitmap,
                            contentDescription = title,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit,
                        )
                        loading -> ui.text(
                            "正在加载图片…",
                            Modifier,
                            palette.sub().copy(color = Color.White),
                            currentComposer,
                        )
                        else -> ui.text(
                            "图片加载失败",
                            Modifier,
                            palette.sub().copy(color = Color.White),
                            currentComposer,
                        )
                    }
                }
                Column(
                    Modifier.width(132.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    PreviewControlButton(ui, palette, "上一张", onPrevious != null) { onPrevious?.invoke() }
                    PreviewControlButton(ui, palette, "下一张", onNext != null) { onNext?.invoke() }
                }
            }
        }
    }
}

/** v11：预览遮罩内高对比按钮（填充 + 1dp 边框 + 白字）。 */
@Composable
private fun PreviewControlButton(
    ui: NativeUi,
    palette: NativeUi.Palette,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier.width(112.dp).height(38.dp).clip(palette.shape())
            .background(Color.Black.copy(alpha = 0.55f))
            .border(1.dp, Color.White.copy(alpha = if (enabled) 0.45f else 0.18f), palette.shape())
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        ui.text(
            label,
            Modifier,
            palette.main().copy(color = Color.White.copy(alpha = if (enabled) 1f else 0.45f)),
            currentComposer,
        )
    }
}
/** v22：总页数（total<0 表示未知，返回 0）。 */
private fun pageCount(total: Long, pageSize: Int): Int {
    if (total < 0L) {
        return 0
    }
    if (pageSize <= 0) {
        return 1
    }
    return ((total + pageSize - 1) / pageSize).toInt().coerceAtLeast(1)
}

/** v24：仅字幕客户端过滤（收藏、歌单等服务端可能忽略筛选参数时兜底）。 */
private fun visibleWorks(
    works: List<AsmrWork>,
    subtitleOnly: Boolean,
): List<AsmrWork> {
    if (!subtitleOnly) {
        return works
    }
    val result = ArrayList<AsmrWork>(works.size)
    var i = 0
    while (i < works.size) {
        val work = works[i]
        i++
        if (!work.hasSubtitle()) {
            continue
        }
        result.add(work)
    }
    return result
}

// ----------------------------------------------------------------------
// 顶部：标题 + 账号（登录按钮常驻且高亮）
// ----------------------------------------------------------------------

@Composable
private fun HeaderRow(
    ui: NativeUi,
    palette: NativeUi.Palette,
    account: String,
    onLogin: () -> Unit,
    onReturnCurrent: () -> Unit,
    returnBusy: Boolean,
    onLogout: () -> Unit,
    onRefresh: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ui.text(
            "ASMR.ONE",
            Modifier,
            palette.main().copy(
                color = Color(palette.text().toULong()),
                fontSize = 22.sp,
                fontWeight = FontWeight.Medium,
            ),
            currentComposer,
        )
        Spacer(Modifier.width(12.dp))
        ui.text(
            if (account.isBlank()) "未登录" else account,
            Modifier,
            palette.sub().copy(color = Color(palette.secondary().toULong())),
            currentComposer,
        )
        Spacer(Modifier.weight(1f))
        ActionButton(
            ui,
            palette,
            if (returnBusy) "加载中…" else "返回当前播放",
            primary = true,
            enabled = !returnBusy,
            onClick = onReturnCurrent,
        )
        Spacer(Modifier.width(8.dp))
        if (account.isBlank()) {
            ActionButton(ui, palette, "登录", primary = true, onClick = onLogin)
        } else {
            ActionButton(ui, palette, "登出", onClick = onLogout)
        }
        Spacer(Modifier.width(8.dp))
        ActionButton(ui, palette, "刷新", onClick = onRefresh)
    }
}

@Composable
private fun TabsRow(
    ui: NativeUi,
    palette: NativeUi.Palette,
    tab: PageTab,
    onTab: (PageTab) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (option in PageTab.values()) {
            TabButton(ui, palette, option.label, tab == option) { onTab(option) }
        }
        Spacer(Modifier.weight(1f))
    }
}

@Composable
private fun TabButton(
    ui: NativeUi,
    palette: NativeUi.Palette,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier.heightIn(min = 32.dp).clip(palette.shape())
            .background(
                if (selected) {
                    Color(palette.accent().toULong()).copy(alpha = 0.30f)
                } else {
                    Color(palette.accent().toULong()).copy(alpha = 0.08f)
                }
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        ui.text(
            label,
            Modifier,
            palette.main().copy(
                color = Color(
                    (if (selected) palette.text() else palette.secondary()).toULong()
                ),
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            ),
            currentComposer,
        )
    }
}

// ----------------------------------------------------------------------
// 搜索 + 筛选 + 翻页
// ----------------------------------------------------------------------

@Composable
private fun SearchRow(
    ui: NativeUi,
    palette: NativeUi.Palette,
    field: TextFieldValue,
    onFieldChange: (TextFieldValue) -> Unit,
    onClear: () -> Unit,
    searching: Boolean,
    focused: Boolean,
    onFocusChange: (Boolean) -> Unit,
    popular: Boolean,
    onSourceChange: (Boolean) -> Unit,
    hasNext: Boolean,
    onPrevious: (() -> Unit)?,
    onNext: () -> Unit,
    onSearch: () -> Unit,
    filterOpen: Boolean,
    onToggleFilter: () -> Unit,
    jump: (@Composable () -> Unit)? = null,
) {
    val empty = field.text.isEmpty()
    // v24：搜索框有最大宽度（聚焦时临时变宽），不再占满整行剩余宽度。
    val searchMax = if (focused) 420.dp else 340.dp
    val searchMin = if (focused) 240.dp else 180.dp
    val searchBox: @Composable (Modifier) -> Unit = { boxModifier ->
        Box(
            boxModifier.height(36.dp).clip(palette.shape())
                .background(Color(palette.background().toULong()))
                .border(
                    1.dp,
                    if (focused) {
                        Color(palette.accent().toULong())
                    } else {
                        Color(palette.secondary().toULong()).copy(alpha = 0.55f)
                    },
                    palette.shape(),
                )
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (empty) {
                ui.text(
                    "搜索作品名 / 社团 / 声优 / RJ 号",
                    Modifier,
                    palette.sub().copy(
                        color = Color(palette.text().toULong()).copy(alpha = 0.55f),
                    ),
                    currentComposer,
                )
            }
            BasicTextField(
                value = field,
                onValueChange = onFieldChange,
                modifier = Modifier.fillMaxWidth().onFocusChanged { onFocusChange(it.isFocused) },
                singleLine = true,
                textStyle = palette.main().copy(color = Color(palette.text().toULong())),
                cursorBrush = SolidColor(Color(palette.accent().toULong())),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSearch() }),
            )
        }
    }
    val searchButton: @Composable () -> Unit = {
        ActionButton(
            ui,
            palette,
            if (searching) "搜索中…" else "搜索",
            enabled = !searching,
            onClick = onSearch,
        )
    }
    // v24：正常宽度下单行显示 [搜索框][搜索][筛选][最新][热门][上一页][下一页][跳转+页码框]；
    // 仅窄窗（<760dp）回退两行，并优先压缩搜索框。
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp)) {
        val narrow = maxWidth < 760.dp
        if (narrow) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    searchBox(
                        Modifier.weight(1f, fill = false)
                            .widthIn(min = 180.dp, max = 320.dp),
                    )
                    if (!empty) {
                        ActionButton(ui, palette, "清空", onClick = onClear)
                    }
                    searchButton()
                    TabButton(ui, palette, "筛选", filterOpen) { onToggleFilter() }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SourceButton(ui, palette, "最新", selected = !popular) {
                        onSourceChange(false)
                    }
                    SourceButton(ui, palette, "热门", selected = popular) {
                        onSourceChange(true)
                    }
                    Spacer(Modifier.weight(1f))
                    ActionButton(ui, palette, "上一页", enabled = onPrevious != null) {
                        onPrevious?.invoke()
                    }
                    ActionButton(ui, palette, "下一页", enabled = hasNext, onClick = onNext)
                    if (jump != null) {
                        jump.invoke()
                    }
                }
            }
        } else {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                searchBox(
                    Modifier.weight(1f, fill = false)
                        .widthIn(min = searchMin, max = searchMax),
                )
                if (!empty) {
                    ActionButton(ui, palette, "清空", onClick = onClear)
                }
                searchButton()
                TabButton(ui, palette, "筛选", filterOpen) { onToggleFilter() }
                SourceButton(ui, palette, "最新", selected = !popular) { onSourceChange(false) }
                SourceButton(ui, palette, "热门", selected = popular) { onSourceChange(true) }
                ActionButton(ui, palette, "上一页", enabled = onPrevious != null) {
                    onPrevious?.invoke()
                }
                ActionButton(ui, palette, "下一页", enabled = hasNext, onClick = onNext)
                if (jump != null) {
                    jump.invoke()
                }
            }
        }
    }
}
@Composable
private fun FilterRow(
    ui: NativeUi,
    palette: NativeUi.Palette,
    order: String,
    ascending: Boolean,
    subtitleOnly: Boolean,
    filterAvailable: Boolean,
    effective: Boolean,
    popular: Boolean,
    onOrder: (String) -> Unit,
    onDirection: () -> Unit,
    onSubtitleOnly: () -> Unit,
) {
    val hint = when {
        !filterAvailable && !popular -> "筛选接口准备中（order/sort 服务端排序，字幕客户端过滤）"
        !filterAvailable && popular -> "热门列表：排序/字幕在客户端应用"
        popular -> "热门列表：筛选在客户端应用"
        !effective -> ""
        else -> ""
    }
    // v24：评价只支持倒序、年龄分级只支持顺序 → 方向按钮隐藏（方向由调用方自动修正）。
    val locked = directionLocked(order)
    val directionButton: @Composable () -> Unit = {
        if (!locked) {
            TabButton(ui, palette, directionLabel(ascending), ascending, onDirection)
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 2.dp)) {
        val narrow = maxWidth < 760.dp
        if (narrow) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    ui.text(
                        "排序",
                        Modifier,
                        palette.sub().copy(color = Color(palette.secondary().toULong())),
                        currentComposer,
                    )
                    for (option in ORDER_OPTIONS) {
                        TabButton(ui, palette, option.second, order == option.first) {
                            onOrder(option.first)
                        }
                    }
                    directionButton()
                    TabButton(ui, palette, "仅字幕", subtitleOnly, onSubtitleOnly)
                }
                if (hint.isNotEmpty()) {
                    ui.text(
                        hint,
                        Modifier,
                        palette.sub().copy(color = Color(palette.secondary().toULong())),
                        1,
                        1,
                        currentComposer,
                    )
                }
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ui.text(
                    "排序",
                    Modifier,
                    palette.sub().copy(color = Color(palette.secondary().toULong())),
                    currentComposer,
                )
                for (option in ORDER_OPTIONS) {
                    TabButton(ui, palette, option.second, order == option.first) {
                        onOrder(option.first)
                    }
                }
                directionButton()
                TabButton(ui, palette, "仅字幕", subtitleOnly, onSubtitleOnly)
                Spacer(Modifier.weight(1f))
                if (hint.isNotEmpty()) {
                    ui.text(
                        hint,
                        Modifier,
                        palette.sub().copy(color = Color(palette.secondary().toULong())),
                        1,
                        1,
                        currentComposer,
                    )
                }
            }
        }
    }
}

@Composable
private fun PageJump(
    ui: NativeUi,
    palette: NativeUi.Palette,
    totalPages: Int,
    onJump: (Int) -> Unit,
) {
    var text by remember { mutableStateOf("") }
    var focused by remember { mutableStateOf(false) }
    val doJump: () -> Unit = {
        val page = clampJumpPage(text, totalPages)
        if (page == null) {
            toastThrottled(ui, "请输入页码", true)
        } else {
            val raw = text.trim().toIntOrNull()
            if (raw != null && raw != page) {
                toastThrottled(ui, "页码超出范围，已跳至第 $page 页", true)
            } else {
                toastThrottled(ui, "已跳至第 $page 页", false)
            }
            onJump(page)
            text = ""
        }
    }
    // v24：按钮在左 + 页码输入框在右（无「跳至」前缀）；输入框 44–64dp，聚焦/输入时变宽。
    Row(
        Modifier.padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ActionButton(ui, palette, "跳转", enabled = totalPages > 0, onClick = doJump)
        val widthDp = if (focused) 64 else pageInputWidthDp(text.length)
        Box(
            Modifier.width(widthDp.dp).height(30.dp).clip(palette.shape())
                .background(Color(palette.background().toULong()))
                .border(
                    1.dp,
                    if (focused) {
                        Color(palette.accent().toULong())
                    } else {
                        Color(palette.secondary().toULong()).copy(alpha = 0.55f)
                    },
                    palette.shape(),
                )
                .padding(horizontal = 6.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (text.isEmpty()) {
                ui.text(
                    "页码",
                    Modifier,
                    palette.sub().copy(color = Color(palette.text().toULong()).copy(alpha = 0.55f)),
                    currentComposer,
                )
            }
            BasicTextField(
                value = text,
                onValueChange = { input -> text = input.filter { it.isDigit() }.take(5) },
                modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
                singleLine = true,
                textStyle = palette.main().copy(color = Color(palette.text().toULong())),
                cursorBrush = SolidColor(Color(palette.accent().toULong())),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { doJump() }),
            )
        }
    }
}
@Composable
private fun StatusRow(
    ui: NativeUi,
    palette: NativeUi.Palette,
    page: Int,
    pageSize: Int,
    total: Long,
    count: Int,
    loading: Boolean,
    error: String?,
) {
    // v24：分页信息合并为一行，使用服务端 totalCount。
    val summary = when {
        error != null -> "加载失败：" + error
        loading -> "正在加载…"
        total >= 0 -> {
            val pages = pageCount(total, pageSize)
            "第 $page 页 · 共 $pages 页 · 共 $total 个作品 · 本页 $count 个"
        }
        else -> "第 $page 页 · 本页 $count 个"
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ui.text(
            summary,
            Modifier,
            palette.sub().copy(
                color = Color(
                    (if (error != null) palette.accent() else palette.secondary()).toULong()
                )
            ),
            currentComposer,
        )
    }
}

@Composable
private fun SectionHeader(
    ui: NativeUi,
    palette: NativeUi.Palette,
    title: String,
    subtitle: String,
    onBack: (() -> Unit)? = null,
    pager: (@Composable () -> Unit)? = null,
    jump: (@Composable () -> Unit)? = null,
) {
    // v15.1：恢复「标题 + 副标题 + 跳转 + Pager」单行布局，不再做宽/中/窄三档重排。
    // 用实测宽度判断：只有跳转 + Pager 真的放不下时才把右侧组换到第二行，
    // 保证任何宽度下「上一页 / 下一页」都可见且不与跳转框重叠。
    Layout(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
        content = {
            if (onBack != null) {
                Box(Modifier) { ActionButton(ui, palette, "返回歌单", onClick = onBack) }
            }
            Box(Modifier) {
                ui.text(
                    title,
                    Modifier,
                    palette.main().copy(
                        color = Color(palette.text().toULong()),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    1,
                    1,
                    currentComposer,
                )
            }
            Box(Modifier) {
                ui.text(
                    subtitle,
                    Modifier,
                    palette.sub().copy(color = Color(palette.secondary().toULong())),
                    1,
                    1,
                    currentComposer,
                )
            }
            if (jump != null) {
                Box(Modifier) { jump() }
            }
            if (pager != null) {
                Box(Modifier) { pager() }
            }
        },
    ) { measurables, constraints ->
        val spacing = 8.dp.roundToPx()
        val rowGap = 4.dp.roundToPx()
        val maxWidth = constraints.maxWidth
        val maxHeight = constraints.maxHeight
        var next = 0
        val backMeasurable = if (onBack != null) measurables[next++] else null
        val titleMeasurable = measurables[next++]
        val subtitleMeasurable = measurables[next++]
        val jumpMeasurable = if (jump != null) measurables[next++] else null
        val pagerMeasurable = if (pager != null) measurables[next++] else null

        val loose = Constraints(
            minWidth = 0,
            maxWidth = maxWidth,
            minHeight = 0,
            maxHeight = maxHeight,
        )
        val backPlaceable = backMeasurable?.measure(loose)
        val titlePlaceable = titleMeasurable.measure(loose)
        val jumpPlaceable = jumpMeasurable?.measure(loose)
        val pagerPlaceable = pagerMeasurable?.measure(loose)

        val backWidth = backPlaceable?.width ?: 0
        val rightWidth = (jumpPlaceable?.width ?: 0) + (pagerPlaceable?.width ?: 0) +
            (if (jumpPlaceable != null && pagerPlaceable != null) spacing else 0)
        val leftWidth = backWidth + titlePlaceable.width +
            (if (backPlaceable != null) spacing else 0)
        val hasSubtitle = subtitle.isNotBlank()
        // 副标题可压缩（与原 weight(1f) 行为一致）；只有「返回 + 标题 + 跳转 + Pager」
        // 本身都放不下时，才把跳转/Pager 换到第二行。
        val requiredWidth = leftWidth +
            (if (hasSubtitle) spacing else 0) +
            (if (rightWidth > 0) spacing else 0) + rightWidth
        val rightStart = maxWidth - rightWidth
        val singleLine = requiredWidth <= maxWidth && rightStart >= leftWidth

        if (singleLine) {
            // 与旧宽屏布局一致：标题/副标题靠左，跳转 + Pager 靠右。
            val subtitleWidth = (rightStart - leftWidth -
                (if (hasSubtitle) spacing else 0) -
                (if (rightWidth > 0) spacing else 0)).coerceAtLeast(0)
            val subtitlePlaceable = if (hasSubtitle && subtitleWidth > 0) {
                subtitleMeasurable.measure(
                    Constraints(
                        minWidth = 0,
                        maxWidth = subtitleWidth,
                        minHeight = 0,
                        maxHeight = maxHeight,
                    )
                )
            } else {
                null
            }
            val rowHeight = listOf(
                backPlaceable?.height ?: 0,
                titlePlaceable.height,
                subtitlePlaceable?.height ?: 0,
                jumpPlaceable?.height ?: 0,
                pagerPlaceable?.height ?: 0,
            ).maxOrNull() ?: 0
            layout(maxWidth, rowHeight) {
                var x = 0
                backPlaceable?.let {
                    it.placeRelative(x, (rowHeight - it.height) / 2)
                    x += it.width + spacing
                }
                titlePlaceable.placeRelative(x, (rowHeight - titlePlaceable.height) / 2)
                x += titlePlaceable.width
                subtitlePlaceable?.let {
                    x += spacing
                    it.placeRelative(x, (rowHeight - it.height) / 2)
                }
                var rightX = maxWidth - rightWidth
                jumpPlaceable?.let {
                    it.placeRelative(rightX, (rowHeight - it.height) / 2)
                    rightX += it.width + spacing
                }
                pagerPlaceable?.let {
                    it.placeRelative(rightX, (rowHeight - it.height) / 2)
                }
            }
        } else {
            // 真放不下：第一行 标题（+副标题），第二行 跳转 + Pager；再放不下则 Pager 单独一行。
            val titleWidth = (maxWidth - backWidth -
                (if (backPlaceable != null) spacing else 0)).coerceAtLeast(0)
            val titlePlaceable2 = if (titlePlaceable.width > titleWidth) {
                titleMeasurable.measure(
                    Constraints(
                        minWidth = 0,
                        maxWidth = titleWidth,
                        minHeight = 0,
                        maxHeight = maxHeight,
                    )
                )
            } else {
                titlePlaceable
            }
            val row1Used = backWidth + (if (backPlaceable != null) spacing else 0) +
                titlePlaceable2.width
            val subtitleWidth = (maxWidth - row1Used - spacing).coerceAtLeast(0)
            val subtitlePlaceable = if (hasSubtitle && subtitleWidth > 0) {
                subtitleMeasurable.measure(
                    Constraints(
                        minWidth = 0,
                        maxWidth = subtitleWidth,
                        minHeight = 0,
                        maxHeight = maxHeight,
                    )
                )
            } else {
                null
            }
            val row1Height = listOf(
                backPlaceable?.height ?: 0,
                titlePlaceable2.height,
                subtitlePlaceable?.height ?: 0,
            ).maxOrNull() ?: 0
            val rightFits = rightWidth <= maxWidth
            val row2Height = if (rightFits) {
                maxOf(jumpPlaceable?.height ?: 0, pagerPlaceable?.height ?: 0)
            } else {
                jumpPlaceable?.height ?: 0
            }
            val row3Height = if (rightFits) 0 else (pagerPlaceable?.height ?: 0)
            val totalHeight = row1Height +
                (if (row2Height > 0) rowGap + row2Height else 0) +
                (if (row3Height > 0) rowGap + row3Height else 0)
            layout(maxWidth, totalHeight) {
                var x = 0
                backPlaceable?.let {
                    it.placeRelative(x, (row1Height - it.height) / 2)
                    x += it.width + spacing
                }
                titlePlaceable2.placeRelative(x, (row1Height - titlePlaceable2.height) / 2)
                x += titlePlaceable2.width
                subtitlePlaceable?.let {
                    x += spacing
                    it.placeRelative(x, (row1Height - it.height) / 2)
                }
                var y = row1Height
                if (row2Height > 0) {
                    y += rowGap
                    var rightX = 0
                    jumpPlaceable?.let {
                        it.placeRelative(rightX, y + (row2Height - it.height) / 2)
                        rightX += it.width + spacing
                    }
                    if (rightFits) {
                        pagerPlaceable?.let {
                            it.placeRelative(rightX, y + (row2Height - it.height) / 2)
                        }
                    }
                    y += row2Height
                }
                if (row3Height > 0) {
                    y += rowGap
                    pagerPlaceable?.let { it.placeRelative(0, y) }
                }
            }
        }
    }
}

@Composable
private fun Pager(
    ui: NativeUi,
    palette: NativeUi.Palette,
    onPrevious: (() -> Unit)?,
    hasNext: Boolean,
    onNext: () -> Unit,
) {
    // v22：Pager 只保留「上一页 / 下一页」；页码 / 总数统一放在 SectionHeader subtitle。
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ActionButton(ui, palette, "上一页", enabled = onPrevious != null) { onPrevious?.invoke() }
        ActionButton(ui, palette, "下一页", enabled = hasNext, onClick = onNext)
    }
}

@Composable
private fun FavoritesContent(
    ui: NativeUi,
    palette: NativeUi.Palette,
    columns: Int,
    downloadedWorkIds: Set<Long>,
    account: String,
    available: Boolean,
    works: List<AsmrWork>,
    loading: Boolean,
    error: String?,
    onLogin: () -> Unit,
    onOpen: (AsmrWork) -> Unit,
    onPlay: (AsmrWork) -> Unit,
    page: Int,
    totalPages: Int,
    onJump: (Int) -> Unit,
) {
    when {
        account.isBlank() -> LoginRequired(
            ui, palette, "收藏需要登录 ASMR.ONE 账号。", onLogin,
        )
        !available -> Notice(ui, palette, "收藏接口准备中：等待数据接口更新后再试。")
        loading && works.isEmpty() -> Notice(ui, palette, "正在加载收藏…")
        error != null -> Notice(ui, palette, error)
        works.isEmpty() -> Notice(ui, palette, "收藏为空，或当前账号没有收藏。")
        else -> Column(Modifier.fillMaxSize()) {
            WorkGrid(ui, palette, works, downloadedWorkIds, columns, null, onOpen, onPlay)
        }
    }
}

/** v8：社团/声优浏览结果（title + 返回 + 网格 + 简单翻页）。 */
@Composable
private fun ScopeWorksContent(
    ui: NativeUi,
    palette: NativeUi.Palette,
    columns: Int,
    downloadedWorkIds: Set<Long>,
    title: String,
    works: List<AsmrWork>,
    loading: Boolean,
    error: String?,
    page: Int,
    backLabel: String,
    onBack: () -> Unit,
    onOpen: (AsmrWork) -> Unit,
    onPlay: (AsmrWork) -> Unit,
    onPrevious: (() -> Unit)?,

    onNext: (() -> Unit)?,
    totalPages: Int = 0,
    onJump: (Int) -> Unit = {},
) {
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ActionButton(ui, palette, backLabel, onClick = onBack)
            ui.text(
                title,
                Modifier.weight(1f),
                palette.main().copy(
                    color = Color(palette.text().toULong()),
                    fontWeight = FontWeight.Medium,
                ),
                1,
                1,
                currentComposer,
            )
            ui.text(
                if (loading) "加载中…" else "第 $page 页",
                Modifier,
                palette.sub().copy(color = Color(palette.secondary().toULong())),
                currentComposer,
            )
            ActionButton(ui, palette, "上一页", enabled = onPrevious != null) { onPrevious?.invoke() }
            ActionButton(ui, palette, "下一页", enabled = onNext != null) { onNext?.invoke() }
            // v24：跳转框在「下一页」右侧（按钮左 + 页码框右）。
            PageJump(ui, palette, totalPages, onJump)
        }
        when {
            loading && works.isEmpty() -> Notice(ui, palette, "正在加载作品…")
            error != null -> Notice(ui, palette, error)
            works.isEmpty() -> Notice(ui, palette, "没有找到作品。")
            else -> WorkGrid(
                ui = ui,
                palette = palette,
                works = works,
                columns = columns,
                downloadedWorkIds = downloadedWorkIds,
                selected = null,
                onOpen = onOpen,
                onPlay = onPlay,
            )
        }
    }
}
@Composable
private fun PlaylistsContent(
    ui: NativeUi,
    palette: NativeUi.Palette,
    columns: Int,
    downloadedWorkIds: Set<Long>,
    account: String,
    playlistsAvailable: Boolean,
    playlistWorksAvailable: Boolean,
    playlists: List<AsmrService.PlaylistSummary>,
    playlistLoading: Boolean,
    playlistError: String?,
    selectedPlaylist: AsmrService.PlaylistSummary?,
    works: List<AsmrWork>,
    worksLoading: Boolean,
    worksError: String?,
    onLogin: () -> Unit,
    onCreatePlaylist: () -> Unit,
    onOpenPlaylist: (AsmrService.PlaylistSummary) -> Unit,
    onOpenWork: (AsmrWork) -> Unit,
    onPlayWork: (AsmrWork) -> Unit,
    worksPage: Int = 1,
    totalPages: Int = 0,
    onJump: (Int) -> Unit = {},
) {
    when {
        account.isBlank() -> LoginRequired(ui, palette, "歌单需要登录 ASMR.ONE 账号。", onLogin)
        selectedPlaylist != null -> {
            when {
                !playlistWorksAvailable -> Notice(ui, palette, "歌单作品接口准备中：等待数据接口更新后再试。")
                worksLoading && works.isEmpty() -> Notice(ui, palette, "正在加载歌单作品…")
                worksError != null -> Notice(ui, palette, worksError)
                works.isEmpty() -> Notice(ui, palette, "这个歌单还没有作品。")
                else -> WorkGrid(ui, palette, works, downloadedWorkIds, columns, null, onOpenWork, onPlayWork)
            }
        }
        else -> when {
            !playlistsAvailable -> Notice(ui, palette, "歌单接口准备中：等待数据接口更新后再试。")
            playlistLoading && playlists.isEmpty() -> Notice(ui, palette, "正在加载歌单…")
            playlistError != null -> Notice(ui, palette, playlistError)
            playlists.isEmpty() -> Column(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ui.text(
                        "账号下暂无歌单。",
                        Modifier.weight(1f),
                        palette.main().copy(color = Color(palette.secondary().toULong())),
                        currentComposer,
                    )
                    ActionButton(ui, palette, "新建歌单", primary = true, onClick = onCreatePlaylist)
                }
            }
            else -> LazyColumn(
                Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 8.dp),
                contentPadding = PaddingValues(bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ui.text(
                            "我的歌单",
                            Modifier.weight(1f),
                            palette.main().copy(
                                color = Color(palette.text().toULong()),
                                fontWeight = FontWeight.Medium,
                            ),
                            currentComposer,
                        )
                        ActionButton(ui, palette, "新建歌单", primary = true, onClick = onCreatePlaylist)
                    }
                }
                items(playlists) { playlist ->
                    PlaylistRow(ui, palette, playlist) { onOpenPlaylist(playlist) }
                }
            }
        }
    }
}

@Composable
private fun PlaylistRow(
    ui: NativeUi,
    palette: NativeUi.Palette,
    playlist: AsmrService.PlaylistSummary,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clip(palette.shape())
            .background(Color(palette.background().toULong()))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ui.text(
            "♫",
            Modifier.width(24.dp),
            palette.sub().copy(color = Color(palette.accent().toULong())),
            currentComposer,
        )
        ui.text(
            displayPlaylistName(playlist.name()),
            Modifier.weight(1f),
            palette.main().copy(color = Color(palette.text().toULong())),
            1,
            1,
            currentComposer,
        )
        ui.text(
            if (playlist.workCount() > 0L) "${playlist.workCount()} 个作品" else "",
            Modifier,
            palette.sub().copy(color = Color(palette.secondary().toULong())),
            currentComposer,
        )
    }
}

@Composable
private fun LoginRequired(
    ui: NativeUi,
    palette: NativeUi.Palette,
    message: String,
    onLogin: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ui.text(
            message,
            Modifier,
            palette.main().copy(color = Color(palette.secondary().toULong())),
            3,
            1,
            currentComposer,
        )
        ActionButton(ui, palette, "登录 ASMR.ONE", primary = true, onClick = onLogin)
    }
}

// ----------------------------------------------------------------------
// 作品网格
// ----------------------------------------------------------------------

@Composable
private fun WorkGrid(
    ui: NativeUi,
    palette: NativeUi.Palette,
    works: List<AsmrWork>,
    downloadedWorkIds: Set<Long> = emptySet(),
    columns: Int,
    selected: AsmrWork?,
    onOpen: (AsmrWork) -> Unit,
    onPlay: (AsmrWork) -> Unit,
) {
    val safeColumns = columns.coerceIn(1, 8)
    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 8.dp),
        contentPadding = PaddingValues(bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(works.chunked(safeColumns)) { rowWorks ->
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top,
            ) {
                rowWorks.forEach { work ->
                    WorkCard(
                        ui = ui,
                        palette = palette,
                        work = work,
                        downloaded = work.id() in downloadedWorkIds,
                        selected = selected?.id() == work.id(),
                        onOpen = { onOpen(work) },
                        onPlay = { onPlay(work) },
                        modifier = Modifier.weight(1f),
                    )
                }
                repeat(safeColumns - rowWorks.size) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

/** v21：历史浏览内容（limit=0 时只显示「已关闭」提示；已有历史保留）。 */
@Composable
private fun HistoryContent(
    ui: NativeUi,
    palette: NativeUi.Palette,
    columns: Int,
    entries: List<AsmrHistoryStore.Entry>,
    loading: Boolean,
    limit: Int,
    localWorkIds: Set<Long>,
    onOpen: (AsmrHistoryStore.Entry) -> Unit,
    onRemove: (AsmrHistoryStore.Entry) -> Unit,
) {
    when {
        limit <= 0 -> Notice(
            ui,
            palette,
            "历史浏览已关闭。可在 设置 → 历史浏览记录保存数量 → 改为 10/20/50/100/200 条 开启。",
        )
        loading && entries.isEmpty() -> Notice(ui, palette, "正在读取浏览历史…")
        entries.isEmpty() -> Notice(ui, palette, "还没有浏览记录")
        else -> HistoryGrid(ui, palette, entries, columns, localWorkIds, onOpen, onRemove)
    }
}

/** v21：历史浏览网格（自适应列数；本地条目读本地封面）。 */
@Composable
private fun HistoryGrid(
    ui: NativeUi,
    palette: NativeUi.Palette,
    entries: List<AsmrHistoryStore.Entry>,
    columns: Int,
    localWorkIds: Set<Long>,
    onOpen: (AsmrHistoryStore.Entry) -> Unit,
    onRemove: (AsmrHistoryStore.Entry) -> Unit,
) {
    val safeColumns = columns.coerceIn(1, 8)
    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 8.dp),
        contentPadding = PaddingValues(bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(entries.chunked(safeColumns)) { rowEntries ->
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top,
            ) {
                for (entry in rowEntries) {
                    HistoryCard(
                        ui = ui,
                        palette = palette,
                        entry = entry,
                        localExists = !entry.local() || entry.workId() in localWorkIds,
                        onOpen = { onOpen(entry) },
                        onRemove = { onRemove(entry) },
                        modifier = Modifier.weight(1f),
                    )
                }
                repeat(safeColumns - rowEntries.size) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

/** v21：单条历史卡片（封面、标题、RJ、在线/已下载标记、相对时间、右上 × 删除）。 */
@Composable
private fun HistoryCard(
    ui: NativeUi,
    palette: NativeUi.Palette,
    entry: AsmrHistoryStore.Entry,
    localExists: Boolean,
    onOpen: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier,
) {
    Column(
        modifier.fillMaxWidth().clip(palette.shape())
            .background(Color(palette.background().toULong()))
            .clickable { onOpen() }
            .padding(10.dp),
    ) {
        Box(Modifier.fillMaxWidth()) {
            HistoryCover(ui, palette, entry, Modifier.fillMaxWidth())
            Box(
                Modifier.align(Alignment.TopStart).padding(6.dp).clip(palette.shape())
                    .background(Color.Black.copy(alpha = 0.62f))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                ui.text(
                    historySourceBadge(entry, localExists),
                    Modifier,
                    palette.sub().copy(color = Color.White, fontSize = 10.sp),
                    currentComposer,
                )
            }
            Box(
                Modifier.align(Alignment.TopEnd).padding(6.dp).size(22.dp)
                    .clip(palette.shape())
                    .background(Color.Black.copy(alpha = 0.55f))
                    .clickable { onRemove() },
                contentAlignment = Alignment.Center,
            ) {
                ui.text(
                    "×",
                    Modifier,
                    palette.sub().copy(color = Color.White, fontSize = 14.sp),
                    currentComposer,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        ui.text(
            entry.title(),
            Modifier.fillMaxWidth(),
            palette.main().copy(
                color = Color(palette.text().toULong()),
                fontWeight = FontWeight.Medium,
            ),
            2,
            1,
            currentComposer,
        )
        if (entry.circleName().isNotBlank()) {
            ui.text(
                entry.circleName(),
                Modifier.fillMaxWidth(),
                palette.sub().copy(color = Color(palette.secondary().toULong())),
                1,
                1,
                currentComposer,
            )
        }
        Spacer(Modifier.height(4.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (entry.sourceId().isNotBlank()) {
                ui.text(
                    entry.sourceId(),
                    Modifier.clip(palette.shape())
                        .background(Color.Black.copy(alpha = 0.45f))
                        .clickable {
                            val rj = entry.sourceId()
                            val copied = copyToClipboard(rj)
                            toastThrottled(
                                ui,
                                if (copied) "已复制 $rj" else "复制失败：剪贴板不可用",
                                !copied,
                            )
                        }
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    palette.sub().copy(color = Color.White, fontSize = 10.sp),
                    currentComposer,
                )
            }
            Spacer(Modifier.weight(1f))
            ui.text(
                historyRelativeTime(entry.openedAt()),
                Modifier,
                palette.sub().copy(
                    color = Color(palette.secondary().toULong()),
                    fontSize = 10.sp,
                ),
                1,
                1,
                currentComposer,
            )
        }
    }
}

/** v21：历史卡片封面（本地条目读 coverPath，在线条目走封面缓存）。 */
@Composable
private fun HistoryCover(
    ui: NativeUi,
    palette: NativeUi.Palette,
    entry: AsmrHistoryStore.Entry,
    modifier: Modifier,
) {
    var bytes by remember(entry.workId(), entry.local(), entry.coverPath(), entry.coverUrl()) {
        mutableStateOf<ByteArray?>(null)
    }
    LaunchedEffect(entry.workId(), entry.local(), entry.coverPath(), entry.coverUrl()) {
        bytes = withContext(Dispatchers.IO) {
            try {
                if (entry.local() && entry.coverPath().isNotBlank()) {
                    java.nio.file.Files.readAllBytes(
                        java.nio.file.Path.of(entry.coverPath())
                    )
                } else if (entry.coverUrl().isNotBlank()) {
                    ui.uiState()?.cover(entry.coverUrl())
                } else {
                    null
                }
            } catch (_: Throwable) {
                null
            }
        }
    }
    val bitmap = rememberThumbnail(ui, bytes)
    val ratio = if (bitmap != null) {
        bitmap.width.toFloat() / bitmap.height.toFloat().coerceAtLeast(1f)
    } else {
        3f / 4f
    }
    Box(
        modifier.clip(palette.shape())
            .background(Color(palette.secondary().toULong()).copy(alpha = 0.10f)),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = entry.title(),
                modifier = Modifier.fillMaxWidth().aspectRatio(ratio),
                contentScale = ContentScale.Fit,
            )
        } else {
            ui.text(
                "封面",
                Modifier,
                palette.sub().copy(color = Color(palette.secondary().toULong())),
                currentComposer,
            )
        }
    }
}

@Composable
private fun WorkCard(
    ui: NativeUi,
    palette: NativeUi.Palette,
    work: AsmrWork,
    downloaded: Boolean,
    selected: Boolean,
    onOpen: () -> Unit,
    onPlay: () -> Unit,
    modifier: Modifier,
) {
    val cardColor = if (selected) {
        Color(palette.accent().toULong()).copy(alpha = 0.18f)
    } else {
        Color(palette.background().toULong())
    }
    Column(
        modifier.fillMaxWidth().clip(palette.shape()).background(cardColor)
            .combinedClickable(onClick = onOpen, onDoubleClick = onPlay)
            .padding(10.dp),
    ) {
        val rj = remember(work.id()) {
            ui.uiState()?.service()?.workSourceId(work) ?: ""
        }
        Box(Modifier.fillMaxWidth()) {
            CoverBox(ui, palette, work, Modifier.fillMaxWidth())
            if (rj.isNotBlank()) {
                Box(
                    Modifier.align(Alignment.TopStart).padding(6.dp).clip(palette.shape())
                        .background(Color.Black.copy(alpha = 0.62f))
                        .clickable {
                            val copied = copyToClipboard(rj)
                            toastThrottled(
                                ui,
                                if (copied) "已复制 $rj" else "复制失败：剪贴板不可用",
                                !copied,
                            )
                        }
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    ui.text(
                        rj,
                        Modifier,
                        palette.sub().copy(color = Color.White, fontSize = 10.sp),
                        currentComposer,
                    )
                }
            }
            // v23：封面右下角紧贴边缘显示发售日期（releaseDate 空则 createDate）。
            val rawDate = work.releaseDate().ifBlank { work.createDate() }
            val dateText = if (rawDate.length > 10) rawDate.take(10) else rawDate
            if (dateText.isNotBlank()) {
                Box(
                    Modifier.align(Alignment.BottomEnd)
                        .background(Color.Black.copy(alpha = 0.62f))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                ) {
                    ui.text(
                        dateText,
                        Modifier,
                        palette.sub().copy(color = Color.White, fontSize = 9.sp),
                        currentComposer,
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        ui.text(
            work.title(),
            Modifier.fillMaxWidth(),
            palette.main().copy(
                color = Color(palette.text().toULong()),
                fontWeight = FontWeight.Medium,
            ),
            2,
            1,
            currentComposer,
        )
        ui.text(
            work.circleName(),
            Modifier.fillMaxWidth(),
            palette.sub().copy(color = Color(palette.secondary().toULong())),
            1,
            1,
            currentComposer,
        )
        // v24：声优行（社团与标签之间，多个用「 / 」连接，过长省略）。
        val voiceNames = work.vas()
        if (voiceNames.isNotEmpty()) {
            ui.text(
                voiceNames.joinToString(" / "),
                Modifier.fillMaxWidth(),
                palette.sub().copy(color = Color(palette.secondary().toULong())),
                1,
                1,
                currentComposer,
            )
        }
        val tags = work.tags()
        if (tags.isNotEmpty()) {
            ui.text(
                tags.take(3).joinToString(" · "),
                Modifier.fillMaxWidth(),
                palette.sub().copy(color = Color(palette.secondary().toULong())),
                1,
                1,
                currentComposer,
            )
        }
        val badges = badgeText(work)
        // v25（0.2.8）：分级/字幕标记行右侧显示音频总时长。
        val durationText = durationLabel(ui.uiState()?.workDuration(work) ?: 0L)
        if (badges.isNotEmpty() || durationText.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ui.text(
                    badges,
                    Modifier.weight(1f),
                    palette.sub().copy(color = Color(palette.accent().toULong())),
                    1,
                    1,
                    currentComposer,
                )
                if (durationText.isNotEmpty()) {
                    ui.text(
                        durationText,
                        Modifier,
                        palette.sub().copy(
                            color = Color(palette.secondary().toULong()),
                            fontSize = 11.sp,
                        ),
                        currentComposer,
                    )
                }
            }
        }
        if (downloaded) {
            ui.text(
                "已下载",
                Modifier,
                palette.sub().copy(color = Color(palette.accent().toULong())),
                currentComposer,
            )
        }
    }
}

@Composable
private fun CoverBox(
    ui: NativeUi,
    palette: NativeUi.Palette,
    work: AsmrWork,
    modifier: Modifier,
) {
    val url = work.coverUrl().ifBlank { work.thumbnailUrl() }
    var bytes by remember(url) { mutableStateOf<ByteArray?>(null) }
    var failed by remember(url) { mutableStateOf(false) }
    LaunchedEffect(url) {
        if (url.isBlank()) {
            failed = true
            return@LaunchedEffect
        }
        bytes = withContext(Dispatchers.IO) { ui.uiState()?.cover(url) }
        failed = bytes == null
    }
    val bitmap = rememberThumbnail(ui, bytes)
    // v7：按封面真实宽高比显示（不裁切、不上下留白）；未解码前用 3:4 占位。
    val ratio = if (bitmap != null) {
        bitmap.width.toFloat() / bitmap.height.toFloat().coerceAtLeast(1f)
    } else {
        3f / 4f
    }
    Box(
        modifier.clip(palette.shape())
            .background(Color(palette.secondary().toULong()).copy(alpha = 0.10f)),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = work.title(),
                modifier = Modifier.fillMaxWidth().aspectRatio(ratio),
                contentScale = ContentScale.Fit,
            )
        } else {
            Box(Modifier.fillMaxWidth().aspectRatio(ratio), contentAlignment = Alignment.Center) {
                ui.text(
                    if (failed) "封面不可用" else "加载中…",
                    Modifier,
                    palette.sub().copy(color = Color(palette.secondary().toULong())),
                    currentComposer,
                )
            }
        }
    }
}
// 详情（元信息 + task-11 目录树/全部文件 + 收藏标记 + 歌单 + 字幕）
// ----------------------------------------------------------------------

/** 系统歌单显示名映射（其它歌单保持原名）。 */
private fun displayPlaylistName(name: String): String = when (name) {
    "__SYS_PLAYLIST_LIKED" -> "我喜欢的"
    "__SYS_PLAYLIST_MARKED" -> "我标记的"
    else -> name.ifBlank { "未命名歌单" }
}

private fun fileIcon(file: AsmrService.FileEntry): String = when {
    file.audio() -> "♪"
    file.text() -> "字"
    file.image() -> "图"
    file.pdf() -> "PDF"
    else -> "·"
}

private fun fileTypeLabel(file: AsmrService.FileEntry): String = when {
    file.audio() -> "音频 · 点击播放"
    file.text() -> "字幕 · 点击设为当前音频字幕"
    file.image() -> "图片"
    file.pdf() -> "PDF"
    else -> "文件"
}

private fun findAudio(audios: List<AsmrAudioFile>, file: AsmrService.FileEntry): AsmrAudioFile? {
    if (file.hash().isNotBlank()) {
        audios.firstOrNull { it.hash() == file.hash() }?.let { return it }
    }
    return audios.firstOrNull { it.title() == file.title() && it.folder() == file.folder() }
        ?: audios.firstOrNull { it.title() == file.title() }
}

private fun findText(texts: List<AsmrTextFile>, file: AsmrService.FileEntry): AsmrTextFile? {
    if (file.hash().isNotBlank()) {
        texts.firstOrNull { it.hash() == file.hash() }?.let { return it }
    }
    return texts.firstOrNull { it.title() == file.title() && it.folder() == file.folder() }
        ?: texts.firstOrNull { it.title() == file.title() }
}

@Composable
private fun DetailPanel(
    ui: NativeUi,
    palette: NativeUi.Palette,
    state: AsmrUiState,
    loggedIn: Boolean,
    onLogin: () -> Unit,
    detail: AsmrWorkDetail?,
    loading: Boolean,
    error: String?,
    audioIndex: Int,
    onSelectAudio: (Int, AsmrAudioFile) -> Unit,
    onPlayAll: () -> Unit,
    onBack: () -> Unit,
    playing: Boolean,
    onStatus: (String) -> Unit,
    onDownloadAll: (List<AsmrService.FileEntry>) -> Unit,
    onDownloadFile: (AsmrService.FileEntry) -> Unit,
    onPreviewImage: (List<AsmrService.FileEntry>, Int) -> Unit,
    onOpenFile: (AsmrService.FileEntry) -> Unit,
    downloadedKeys: Set<String>,
    onCreatePlaylistAndAdd: (Long) -> Unit,
    membershipRefresh: Int,
    onPreviewCover: (work: AsmrWork) -> Unit,
    onOpenCircle: (AsmrWork) -> Unit,
    onOpenVa: (String) -> Unit,
    onOpenTag: (String) -> Unit,
    onUploadSubtitle: (SubtitleTarget) -> Unit,
    detailTopSignal: Int,
) {
    val work = detail?.work()
    val scope = rememberCoroutineScope()
    val tree = remember(detail) { state.fileTree(detail) }
    val expanded = remember(detail) { mutableStateMapOf<String, Boolean>() }
    val audios = detail?.audioFiles() ?: emptyList()
    val texts = detail?.textFiles() ?: emptyList()
    val currentAudio = audios.getOrNull(audioIndex)
    var subtitlePickerOpen by remember(detail, audioIndex) { mutableStateOf(false) }
    var subtitleRevision by remember(detail, audioIndex) { mutableStateOf(0) }
    val workId = work?.id() ?: 0L
    var playlistOpen by remember(workId) { mutableStateOf(false) }
    var memberships by remember(workId) { mutableStateOf<List<AsmrService.Membership>>(emptyList()) }
    var memberLoading by remember(workId) { mutableStateOf(false) }
    var memberBusy by remember(workId) { mutableStateOf(false) }
    var memberError by remember(workId) { mutableStateOf<String?>(null) }
    var actionRevision by remember(workId) { mutableStateOf(0) }
    var selectMode by remember(workId) { mutableStateOf(false) }
    var selectedKeys by remember(workId) { mutableStateOf<Set<String>>(emptySet()) }
    // v25：收藏状态（浮层置顶项使用；取消收藏接口不可用，仅支持加入）。
    var favoriteProgress by remember(workId) { mutableStateOf<String?>(null) }
    var favoriteBusy by remember(workId) { mutableStateOf(false) }
    val marksAvailable = state.marksAvailable()
    val favoriteRemovalAvailable = state.favoriteRemovalAvailable()

    // 歌单成员：打开选择面板时加载（task-11 workPlaylistStatus）。
    LaunchedEffect(playlistOpen, actionRevision, membershipRefresh, loggedIn) {
        if (!playlistOpen || workId <= 0L) return@LaunchedEffect
        if (!loggedIn) return@LaunchedEffect
        if (!state.playlistMembershipAvailable()) {
            memberError = "歌单成员功能准备中：等待数据接口更新后再试。"
            return@LaunchedEffect
        }
        memberLoading = true
        memberError = null
        try {
            memberships = withContext(Dispatchers.IO) { state.workPlaylistStatus(workId, 1) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            memberError = state.describe(failure)
            memberships = emptyList()
        } finally {
            memberLoading = false
        }
    }

    // 收藏状态读取：登录且接口就绪时读取当前 progress。
    LaunchedEffect(workId, loggedIn, marksAvailable) {
        if (workId <= 0L || !loggedIn || !marksAvailable) {
            favoriteProgress = null
            return@LaunchedEffect
        }
        try {
            favoriteProgress = withContext(Dispatchers.IO) { state.markStatus(workId) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            favoriteProgress = null
        }
    }

    val subtitle: SubtitleBridge.Result? = remember(detail, currentAudio, subtitleRevision) {
        if (detail == null || currentAudio == null) {
            null
        } else {
            SubtitleBridge.current(workId, detail, currentAudio)
        }
    }
    val candidates: List<AsmrTextFile> = remember(detail) {
        if (detail == null) emptyList() else SubtitleBridge.candidates(detail)
    }

    val scrollState = rememberScrollState()
    LaunchedEffect(detailTopSignal) {
        scrollState.animateScrollTo(0)
    }

    Box(Modifier.fillMaxSize()) {
    Column(
        Modifier.fillMaxSize().verticalScroll(scrollState)
            .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ActionButton(ui, palette, "返回列表", onClick = onBack)
            ui.text(
                "作品详情",
                Modifier,
                palette.main().copy(
                    color = Color(palette.text().toULong()),
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                ),
                currentComposer,
            )
            Spacer(Modifier.weight(1f))
            ui.text(
                "目录 ${tree.folders.size} 个 · 文件 ${tree.fileCount()} 个 · 音频 ${audios.size} 首 · 字幕 ${candidates.size} 个",
                Modifier,
                palette.sub().copy(color = Color(palette.secondary().toULong())),
                currentComposer,
            )
        }
        if (work == null) {
            Notice(ui, palette, if (loading) "正在加载作品详情…" else (error ?: "作品信息不完整"))
            return@Column
        }
        // v16：信息区只放标题/社团/声优/标签/评分等基础信息，始终与封面并排。
        val infoBlock: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ui.text(
                    work.title(),
                    Modifier.fillMaxWidth().clickable {
                        val copied = copyToClipboard(work.title())
                        onStatus(if (copied) "已复制作品标题" else "复制失败：剪贴板不可用")
                    },
                    palette.main().copy(
                        color = Color(palette.text().toULong()),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    3,
                    1,
                    currentComposer,
                )
                val rj = (state.service()?.workSourceId(work) ?: "").ifBlank { work.sourceId() }
                val ageLabel = ageCategoryLabel(work.ageCategory(), work.nsfw())
                // v25（0.2.8）：音频总时长显示在年龄/含字幕行右侧（FlowRow 窄窗自动换行）。
                val detailDuration = durationLabel(state.workDuration(work))
                if (rj.isNotBlank() || ageLabel.isNotBlank() || detailDuration.isNotEmpty()) {
                    // v18：RJ 右侧增加 DLsite 超链接；v23：年龄分级徽标同排在 DLsite 右侧。
                    // v24：窄窗自动换行 fallback，避免 RJ/DLsite/年龄/含字幕挤爆一行。
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (rj.isNotBlank()) {
                            ui.text(
                                rj,
                                Modifier.clip(palette.shape())
                                    .background(Color.Black.copy(alpha = 0.55f))
                                    .clickable {
                                        val copied = copyToClipboard(rj)
                                        onStatus(
                                            if (copied) "已复制 $rj" else "复制失败：剪贴板不可用",
                                        )
                                    }
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                                palette.sub().copy(color = Color.White, fontSize = 11.sp),
                                currentComposer,
                            )
                            DlsiteLink(ui, palette, rj)
                        }
                        AgeBadge(ui, palette, ageLabel)
                        // v24：含字幕徽标放在年龄徽标右边同一行。
                        if (work.hasSubtitle()) {
                            SubtitleBadge(ui, palette)
                        }
                        if (detailDuration.isNotEmpty()) {
                            ui.text(
                                detailDuration,
                                Modifier,
                                palette.sub().copy(
                                    color = Color(palette.secondary().toULong()),
                                    fontSize = 11.sp,
                                ),
                                currentComposer,
                            )
                        }
                    }
                }
                ui.text(
                    "社团：" + work.circleName() + " ›",
                    Modifier.fillMaxWidth().clickable { onOpenCircle(work) },
                    palette.sub().copy(color = Color(palette.accent().toULong())),
                    currentComposer,
                )
                val vas = work.vas()
                if (vas.isNotEmpty()) {
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        ui.text(
                            "声优：",
                            Modifier,
                            palette.sub().copy(color = Color(palette.secondary().toULong())),
                            currentComposer,
                        )
                        for (va in vas) {
                            ui.text(
                                va,
                                Modifier.clickable { onOpenVa(va) },
                                palette.sub().copy(color = Color(palette.accent().toULong())),
                                currentComposer,
                            )
                        }
                    }
                }
                val tags = work.tags()
                if (tags.isNotEmpty()) {
                    // v25：标签改为可点击 chip（FlowRow 换行），点击进入标签关联搜索。
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        ui.text(
                            "标签：",
                            Modifier,
                            palette.sub().copy(color = Color(palette.secondary().toULong())),
                            currentComposer,
                        )
                        var tagIndex = 0
                        while (tagIndex < tags.size) {
                            val tag = tags[tagIndex]
                            tagIndex++
                            TagChip(ui, palette, tag) { onOpenTag(tag) }
                        }
                    }
                }
                val rating = if (work.rateAverage() > 0f) {
                    String.format("%.1f", work.rateAverage())
                } else {
                    "暂无"
                }
                ui.text(
                    "评分：$rating · 销量：${countLabel(work.dlCount())}" +
                        " · 价格：${priceLabel(work.price())}" +
                        " · 发售：${work.releaseDate()}",
                    Modifier.fillMaxWidth(),
                    palette.sub().copy(color = Color(palette.secondary().toULong())),
                    2,
                    1,
                    currentComposer,
                )
            }
        }
        // v16：操作区（播放/下载/批量下载）单独成块：
        // v25：顺序 播放全部 → 加入收藏/歌单 → 下载全部 → 批量下载 → 上传字幕。
        // 宽窗口放在右信息列下方；窄窗口整行移到「封面 + 信息」下方，填充封面下方区域。
        val actionBlock: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    ActionButton(
                        ui,
                        palette,
                        if (playing) "播放中…" else "播放全部",
                        enabled = detail != null && !playing,
                        onClick = onPlayAll,
                    )
                    ActionButton(
                        ui,
                        palette,
                        "加入收藏/歌单",
                        enabled = workId > 0L,
                        onClick = { playlistOpen = !playlistOpen },
                    )
                    val allEntries = remember(detail) {
                        if (detail == null) emptyList() else state.allFiles(detail)
                    }
                    val missingEntries = remember(allEntries, downloadedKeys) {
                        allEntries.filter { AsmrLocalStore.fileKey(it) !in downloadedKeys }
                    }
                    ActionButton(
                        ui,
                        palette,
                        when {
                            allEntries.isEmpty() -> "下载全部"
                            missingEntries.isEmpty() -> "已全部下载"
                            missingEntries.size < allEntries.size -> "下载剩余"
                            else -> "下载全部"
                        },
                        enabled = missingEntries.isNotEmpty(),
                        onClick = { onDownloadAll(missingEntries) },
                    )
                    ActionButton(
                        ui,
                        palette,
                        if (selectMode) "退出批量" else "批量下载",
                        primary = selectMode,
                        onClick = {
                            selectMode = !selectMode
                            if (!selectMode) {
                                selectedKeys = emptySet()
                            }
                        },
                    )
                    // v18/v19：上传本地字幕（多选；可按文件名匹配音频，未匹配时关联当前/首音频/作品级）。
                    ActionButton(
                        ui,
                        palette,
                        "上传字幕",
                        enabled = workId > 0L,
                        onClick = {
                            val audioTargets = ArrayList<SubtitleAudioTarget>()
                            var audioIdx = 0
                            while (audioIdx < audios.size) {
                                val audio = audios[audioIdx]
                                audioTargets.add(
                                    SubtitleAudioTarget(
                                        audio.title(),
                                        subtitleAudioKey(audio.hash(), audio.title()),
                                        "saltasmr:asmr:$workId:${audio.id()}",
                                    )
                                )
                                audioIdx++
                            }
                            onUploadSubtitle(
                                SubtitleTarget(
                                    workId = workId,
                                    sourceId = work.sourceId(),
                                    workTitle = work?.title() ?: "",
                                    audioTargets = audioTargets,
                                    preferredIndex = audioIndex,
                                )
                            )
                        },
                    )
                }

            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // v16：左封面/右信息始终并排（信息区只放基础信息）；
            // 操作区（播放/加入收藏歌单/下载/批量下载/上传字幕）按实测宽度摆两套位置：
            //  · 右列够最小可读宽度（440dp）：放在右信息列下方（内部 FlowRow 可自行换行）；
            //  · 更窄：整行移到「封面 + 信息」下方，填充封面下方区域。
            val coverWidth = (maxWidth * 0.34f).coerceIn(220.dp, 360.dp)
            // 按 actionBlock 的实际最小可容纳宽度判断（内部按钮行是 FlowRow，可换行）：
            // 单个不可拆分最宽项是「加入收藏/歌单」按钮（约 120–140dp），
            // 440dp 可让按钮 3+1 两行且信息列仍可读；
            // 右列够 440dp 就留在右列（更晚落到底部），不够才整行移到「封面 + 信息」下方。
            val rightColumnWidth = maxWidth - coverWidth - 16.dp
            val wide = rightColumnWidth >= 440.dp
            if (wide) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Box(
                        Modifier.width(coverWidth).clip(palette.shape())
                            .clickable { onPreviewCover(work) },
                    ) {
                        CoverBox(ui, palette, work, Modifier.fillMaxWidth())
                    }
                    Column(
                        Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        infoBlock(Modifier.fillMaxWidth())
                        actionBlock(Modifier.fillMaxWidth())
                    }
                }
            } else {
                Column(
                    Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Box(
                            Modifier.width(coverWidth).clip(palette.shape())
                                .clickable { onPreviewCover(work) },
                        ) {
                            CoverBox(ui, palette, work, Modifier.fillMaxWidth())
                        }
                        infoBlock(Modifier.weight(1f))
                    }
                    actionBlock(Modifier.fillMaxWidth())
                }
            }
        }
                if (selectMode) {
                    val selectable = remember(detail, downloadedKeys) {
                        if (detail == null) {
                            emptyList()
                        } else {
                            state.allFiles(detail).filter {
                                AsmrLocalStore.fileKey(it) !in downloadedKeys
                            }
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ui.text(
                            "已选 ${selectedKeys.size} 个 · 点击文件或复选框勾选",
                            Modifier.weight(1f),
                            palette.sub().copy(color = Color(palette.accent().toULong())),
                            1,
                            1,
                            currentComposer,
                        )
                        ActionButton(ui, palette, "全选") {
                            selectedKeys = selectable.map { AsmrLocalStore.fileKey(it) }.toSet()
                        }
                        ActionButton(ui, palette, "全不选") { selectedKeys = emptySet() }
                        ActionButton(
                            ui,
                            palette,
                            "下载选中（${selectedKeys.size}）",
                            enabled = selectedKeys.isNotEmpty(),
                            onClick = {
                                val chosen = selectable.filter {
                                    AsmrLocalStore.fileKey(it) in selectedKeys
                                }
                                if (chosen.isNotEmpty()) {
                                    onDownloadAll(chosen)
                                    selectedKeys = emptySet()
                                    selectMode = false
                                }
                            },
                        )
                    }
                }
                val defaultExpanded = !state.detailFoldersCollapsed()
                val showAllFiles = state.showAllFiles()
                ui.text(
                    "文件目录（" + if (defaultExpanded) "默认展开" else "默认收起，点击文件夹展开"
                    + "；点击音频立即播放单曲；点击字幕文件设为当前音频字幕"
                    + if (showAllFiles) "；图片/PDF 等仅显示不可播放）" else "；已隐藏图片/PDF 等非音频文件）",
                    Modifier,
                    palette.sub().copy(color = Color(palette.secondary().toULong())),
                    currentComposer,
                )
                TreeContent(
                    ui = ui,
                    palette = palette,
                    node = tree,
                    depth = 0,
                    expanded = expanded,
                    defaultExpanded = defaultExpanded,
                    showAllFiles = showAllFiles,
                    currentAudioIndex = audioIndex,
                    manualSubtitleHash = subtitle?.file()?.hash(),
                    audios = audios,
                    texts = texts,
                    onPlayAudio = { index, file -> onSelectAudio(index, file) },
                    onSelectText = { textFile ->
                        if (workId > 0L && currentAudio != null) {
                            SubtitleBridge.select(workId, currentAudio, textFile)
                            subtitleRevision++
                            onStatus("已为「${currentAudio.title()}」选择字幕：${textFile.title()}")
                        } else {
                            onStatus("请先在目录里点一首音频，再设置它的字幕")
                        }
                    },
                    onPreviewImage = { file ->
                        val loaded = detail
                        if (loaded == null) {
                            onStatus("作品详情尚未加载")
                        } else {
                            val all = state.allFiles(loaded)
                            val siblings = all.filter { it.image() && it.folder() == file.folder() }
                                .ifEmpty { listOf(file) }
                            val at = siblings.indexOfFirst {
                                it.title() == file.title() && it.folder() == file.folder()
                            }.coerceAtLeast(0)
                            onPreviewImage(siblings, at)
                        }
                    },
                    onOpenFile = onOpenFile,
                    downloadedKeys = downloadedKeys,
                    selectMode = selectMode,
                    selectedKeys = selectedKeys,
                    onToggleSelect = { file ->
                        val key = AsmrLocalStore.fileKey(file)
                        if (key in downloadedKeys) {
                            onStatus("该文件已下载，无需选择")
                        } else {
                            selectedKeys = if (key in selectedKeys) {
                                selectedKeys - key
                            } else {
                                selectedKeys + key
                            }
                        }
                    },
                    onDownload = onDownloadFile,
                    onUnsupported = { file ->
                        onStatus("「${file.title()}」是${fileTypeLabel(file)}，Salt 内暂不支持直接打开")
                    },
                )
                if (tree.isEmpty()) {
                    Notice(ui, palette, "该作品没有可显示的文件。")
                }
    }
        // v25：「加入收藏/歌单」浮层（叠在详情上，打开/关闭不挤动下方布局）。
        if (playlistOpen) {
            PlaylistOverlay(
                ui = ui,
                palette = palette,
                workTitle = work?.title() ?: "",
                memberships = memberships,
                loading = memberLoading,
                error = memberError,
                busy = memberBusy,
                available = state.playlistsAvailable(),
                loggedIn = loggedIn,
                marksAvailable = marksAvailable,
                favoriteRemovalAvailable = favoriteRemovalAvailable,
                favoriteProgress = favoriteProgress,
                favoriteBusy = favoriteBusy,
                onLogin = onLogin,
                onFavorite = {
                    if (!loggedIn) {
                        onLogin()
                    } else if (marksAvailable && !favoriteBusy && workId > 0L) {
                        val removing = favoriteProgress == "marked"
                        if (!removing || favoriteRemovalAvailable) {
                            favoriteBusy = true
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        if (removing) {
                                            state.deleteReview(workId)
                                        } else {
                                            state.updateMarkStatus(workId, "marked")
                                        }
                                    }
                                    favoriteProgress = if (removing) null else "marked"
                                    actionRevision += 1
                                    val message = if (removing) "已取消收藏" else "已加入收藏"
                                    onStatus(message)
                                    toastThrottled(ui, message, false)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Throwable) {
                                    val prefix = if (removing) "取消收藏失败：" else "加入收藏失败："
                                    val message = prefix + state.describe(failure)
                                    onStatus(message)
                                    toastThrottled(ui, message, true)
                                } finally {
                                    favoriteBusy = false
                                }
                            }
                        }
                    }
                },
                onClose = { playlistOpen = false },
                onCreatePlaylist = { onCreatePlaylistAndAdd(workId) },
                onToggle = { membership ->
                    if (!memberBusy && workId > 0L) {
                        memberBusy = true
                        scope.launch {
                            try {
                                val playlistId = membership.playlist().id()
                                withContext(Dispatchers.IO) {
                                    if (membership.contains()) {
                                        state.removeWorkFromPlaylist(playlistId, workId)
                                    } else {
                                        state.addWorkToPlaylist(playlistId, workId)
                                    }
                                }
                                actionRevision += 1
                                onStatus(
                                    if (membership.contains()) "已从歌单移出" else "已加入歌单",
                                )
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Throwable) {
                                onStatus("更新歌单失败：" + state.describe(failure))
                            } finally {
                                memberBusy = false
                            }
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun PlaylistOverlay(
    ui: NativeUi,
    palette: NativeUi.Palette,
    workTitle: String,
    memberships: List<AsmrService.Membership>,
    loading: Boolean,
    error: String?,
    busy: Boolean,
    available: Boolean,
    loggedIn: Boolean,
    marksAvailable: Boolean,
    favoriteRemovalAvailable: Boolean,
    favoriteProgress: String?,
    favoriteBusy: Boolean,
    onLogin: () -> Unit,
    onFavorite: () -> Unit,
    onClose: () -> Unit,
    onCreatePlaylist: () -> Unit,
    onToggle: (AsmrService.Membership) -> Unit,
) {
    val favoriteText = favoriteRowLabel(
        loggedIn, marksAvailable, favoriteProgress, favoriteBusy,
    )
    val favoriteHint = when {
        !loggedIn -> "点击登录"
        !marksAvailable -> "暂不可用"
        favoriteBusy -> ""
        favoriteProgress == "marked" ->
            if (favoriteRemovalAvailable) "点击取消收藏" else "当前接口不支持取消收藏"
        else -> "点击加入收藏"
    }
    val favoriteEnabled = favoriteRowEnabled(
        loggedIn, marksAvailable, favoriteProgress, favoriteBusy,
        favoriteRemovalAvailable,
    )
    // v25：浮层叠在详情内容上，不参与下方布局；遮罩点击关闭，卡片内点击不穿透。
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val cardWidth = if (maxWidth < 560.dp) maxWidth * 0.92f else 520.dp
        val cardMaxHeight = maxHeight * 0.68f
        Box(
            Modifier.fillMaxSize()
                .background(Color.Black.copy(alpha = 0.45f))
                .clickable { onClose() },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.width(cardWidth).heightIn(max = cardMaxHeight)
                    .clip(palette.shape())
                    .background(Color(palette.pageBackground().toULong()))
                    .clickable { }
                    .padding(14.dp),
            ) {
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ui.text(
                            "收藏与歌单 · " + workTitle,
                            Modifier.weight(1f),
                            palette.main().copy(
                                color = Color(palette.text().toULong()),
                                fontWeight = FontWeight.Medium,
                            ),
                            1,
                            1,
                            currentComposer,
                        )
                        ActionButton(
                            ui,
                            palette,
                            "新建歌单",
                            primary = true,
                            onClick = onCreatePlaylist,
                        )
                        ActionButton(ui, palette, "关闭", onClick = onClose)
                    }
                    // 收藏置顶项
                    Row(
                        Modifier.fillMaxWidth().clip(palette.shape())
                            .background(
                                Color(palette.accent().toULong()).copy(alpha = 0.10f)
                            )
                            .clickable(enabled = favoriteEnabled) { onFavorite() }
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // 勾选框与下方歌单条目一致：✔ = 已收藏（点击取消），○ = 未收藏（点击加入）。
                        ui.text(
                            if (favoriteProgress == "marked") "✓" else "○",
                            Modifier.width(24.dp),
                            palette.sub().copy(color = Color(palette.accent().toULong())),
                            currentComposer,
                        )
                        ui.text(
                            favoriteText,
                            Modifier.weight(1f),
                            palette.main().copy(
                                color = if (favoriteProgress == "marked") {
                                    Color(palette.accent().toULong())
                                } else {
                                    Color(palette.text().toULong())
                                },
                                fontWeight = FontWeight.Medium,
                            ),
                            currentComposer,
                        )
                        ui.text(
                            favoriteHint,
                            Modifier,
                            palette.sub().copy(color = Color(palette.secondary().toULong())),
                            currentComposer,
                        )
                    }
                    // 分隔线：收藏行 → 歌单列表
                    Box(
                        Modifier.fillMaxWidth().height(1.dp)
                            .background(
                                Color(palette.secondary().toULong()).copy(alpha = 0.35f)
                            ),
                    )
                    when {
                        !loggedIn -> {
                            ui.text(
                                "请先登录 ASMR.ONE。",
                                Modifier,
                                palette.sub().copy(color = Color(palette.secondary().toULong())),
                                currentComposer,
                            )
                            ActionButton(ui, palette, "登录", primary = true, onClick = onLogin)
                        }
                        !available ->
                            Notice(ui, palette, "歌单成员功能准备中：等待数据接口更新后再试。")
                        loading -> Notice(ui, palette, "正在加载歌单…")
                        error != null -> Notice(ui, palette, error)
                        memberships.isEmpty() ->
                            Notice(ui, palette, "没有可管理的歌单（可先到「歌单」Tab 查看）。")
                        else -> {
                            for (membership in memberships) {
                                val name = displayPlaylistName(membership.playlist().name())
                                Row(
                                    Modifier.fillMaxWidth().clip(palette.shape())
                                        .background(
                                            if (membership.contains()) {
                                                Color(palette.accent().toULong()).copy(alpha = 0.14f)
                                            } else {
                                                Color.Transparent
                                            }
                                        )
                                        .clickable(enabled = !busy) { onToggle(membership) }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    ui.text(
                                        if (membership.contains()) "✓" else "○",
                                        Modifier.width(24.dp),
                                        palette.sub().copy(
                                            color = Color(palette.accent().toULong()),
                                        ),
                                        currentComposer,
                                    )
                                    ui.text(
                                        name,
                                        Modifier.weight(1f),
                                        palette.main().copy(
                                            color = Color(palette.text().toULong()),
                                        ),
                                        1,
                                        1,
                                        currentComposer,
                                    )
                                    ui.text(
                                        if (membership.contains()) "已在歌单 · 点击移出" else "点击加入",
                                        Modifier,
                                        palette.sub().copy(
                                            color = Color(palette.secondary().toULong()),
                                        ),
                                        currentComposer,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CurrentAudioRow(
    ui: NativeUi,
    palette: NativeUi.Palette,
    audio: AsmrAudioFile?,
    subtitle: SubtitleBridge.Result?,
    pickerOpen: Boolean,
    onTogglePicker: () -> Unit,
    onAuto: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clip(palette.shape())
            .background(Color(palette.background().toULong()))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ui.text(
            if (audio == null) "当前音频：未选择" else "当前音频：" + audio.title(),
            Modifier.weight(1f),
            palette.sub().copy(color = Color(palette.text().toULong())),
            1,
            1,
            currentComposer,
        )
        val file = subtitle?.file()
        val text = when {
            subtitle == null -> "字幕：未匹配"
            file == null -> "字幕：" + subtitle.note()
            subtitle.manual() -> "字幕（手动）：" + file.title()
            else -> "字幕（自动）：" + file.title()
        }
        ui.text(
            text,
            Modifier.weight(1.2f),
            palette.sub().copy(
                color = Color(
                    (if (subtitle?.manual() == true) palette.accent() else palette.secondary()).toULong()
                )
            ),
            1,
            1,
            currentComposer,
        )
        ActionButton(ui, palette, if (pickerOpen) "收起字幕" else "选择字幕", onClick = onTogglePicker)
        ActionButton(ui, palette, "自动匹配", onClick = onAuto)
    }
}

@Composable
private fun SubtitlePicker(
    ui: NativeUi,
    palette: NativeUi.Palette,
    candidates: List<AsmrTextFile>,
    manual: AsmrTextFile?,
    onSelect: (AsmrTextFile) -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().clip(palette.shape())
            .background(Color(palette.background().toULong()))
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (candidates.isEmpty()) {
            ui.text(
                "该作品没有 .vtt/.lrc 字幕文件。",
                Modifier,
                palette.sub().copy(color = Color(palette.secondary().toULong())),
                currentComposer,
            )
            return@Column
        }
        for (file in candidates) {
            val selected = manual != null && file.hash() == manual.hash()
            Row(
                Modifier.fillMaxWidth()
                    .background(
                        if (selected) {
                            Color(palette.accent().toULong()).copy(alpha = 0.18f)
                        } else {
                            Color.Transparent
                        }
                    )
                    .clickable { onSelect(file) }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ui.text(
                    if (selected) "✓ 字幕" else "字幕",
                    Modifier.width(56.dp),
                    palette.sub().copy(color = Color(palette.secondary().toULong())),
                    currentComposer,
                )
                ui.text(
                    if (file.folder().isBlank()) file.title() else file.folder() + "/" + file.title(),
                    Modifier.weight(1f),
                    palette.main().copy(color = Color(palette.text().toULong())),
                    1,
                    1,
                    currentComposer,
                )
                ui.text(
                    formatSize(file.size()),
                    Modifier,
                    palette.sub().copy(color = Color(palette.secondary().toULong())),
                    currentComposer,
                )
            }
        }
    }
}

@Composable
private fun TreeContent(
    ui: NativeUi,
    palette: NativeUi.Palette,
    node: AsmrService.FileNode,
    depth: Int,
    expanded: MutableMap<String, Boolean>,
    defaultExpanded: Boolean,
    showAllFiles: Boolean,
    currentAudioIndex: Int,
    manualSubtitleHash: String?,
    audios: List<AsmrAudioFile>,
    texts: List<AsmrTextFile>,
    onPlayAudio: (Int, AsmrAudioFile) -> Unit,
    onSelectText: (AsmrTextFile) -> Unit,
    onPreviewImage: (AsmrService.FileEntry) -> Unit,
    onOpenFile: (AsmrService.FileEntry) -> Unit,
    downloadedKeys: Set<String>,
    selectMode: Boolean,
    selectedKeys: Set<String>,
    onToggleSelect: (AsmrService.FileEntry) -> Unit,
    onDownload: (AsmrService.FileEntry) -> Unit,
    onUnsupported: (AsmrService.FileEntry) -> Unit,
) {
    val indent = (depth * 18).dp
    for (dir in node.folders()) {
        val open = expanded[dir.path()] ?: defaultExpanded
        Row(
            Modifier.fillMaxWidth().clip(palette.shape())
                .clickable { expanded[dir.path()] = !open }
                .padding(start = indent, end = 8.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ui.text(
                if (open) "▾" else "▸",
                Modifier.width(18.dp),
                palette.sub().copy(color = Color(palette.accent().toULong())),
                currentComposer,
            )
            ui.text(
                dir.name(),
                Modifier.weight(1f),
                palette.main().copy(color = Color(palette.text().toULong())),
                1,
                1,
                currentComposer,
            )
            ui.text(
                dir.fileCount().toString() + " 个文件",
                Modifier,
                palette.sub().copy(color = Color(palette.secondary().toULong())),
                currentComposer,
            )
        }
        if (open) {
            TreeContent(
                ui = ui,
                palette = palette,
                node = dir,
                depth = depth + 1,
                expanded = expanded,
                defaultExpanded = defaultExpanded,
                showAllFiles = showAllFiles,
                currentAudioIndex = currentAudioIndex,
                manualSubtitleHash = manualSubtitleHash,
                audios = audios,
                texts = texts,
                onPlayAudio = onPlayAudio,
                onSelectText = onSelectText,
                onPreviewImage = onPreviewImage,
                onOpenFile = onOpenFile,
                downloadedKeys = downloadedKeys,
                selectMode = selectMode,
                selectedKeys = selectedKeys,
                onToggleSelect = onToggleSelect,
                onDownload = onDownload,
                onUnsupported = onUnsupported,
            )
        }
    }
    for (file in node.files()) {
        if (!showAllFiles && !file.audio() && !file.text()) {
            continue
        }
        when {
            file.audio() -> {
                val audio = findAudio(audios, file)
                val index = if (audio == null) -1 else audios.indexOf(audio)
                val selected = index >= 0 && index == currentAudioIndex
                Row(
                    Modifier.fillMaxWidth().clip(palette.shape())
                        .background(
                            if (selected) {
                                Color(palette.accent().toULong()).copy(alpha = 0.18f)
                            } else {
                                Color.Transparent
                            }
                        )
                        .clickable {
                            if (selectMode) {
                                onToggleSelect(file)
                            } else if (audio != null) {
                                onPlayAudio(index, audio)
                            } else {
                                onUnsupported(file)
                            }
                        }
                        .padding(start = indent + 18.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ui.text(
                        if (selectMode) {
                            if (AsmrLocalStore.fileKey(file) in selectedKeys) "☑" else if (AsmrLocalStore.fileKey(file) in downloadedKeys) "－" else "☐"
                        } else if (selected) {
                            "▶"
                        } else {
                            fileIcon(file)
                        },
                        Modifier.width(20.dp).clickable { onToggleSelect(file) },
                        palette.sub().copy(color = Color(palette.accent().toULong())),
                        currentComposer,
                    )
                    ui.text(
                        file.title(),
                        Modifier.weight(1f),
                        palette.main().copy(color = Color(palette.text().toULong())),
                        1,
                        1,
                        currentComposer,
                    )
                    ui.text(
                        formatSize(file.size()),
                        Modifier,
                        palette.sub().copy(color = Color(palette.secondary().toULong())),
                        currentComposer,
                    )
                    Spacer(Modifier.width(6.dp))
                    if (AsmrLocalStore.fileKey(file) in downloadedKeys) {
                        ui.text(
                            "已下载",
                            Modifier,
                            palette.sub().copy(color = Color(palette.accent().toULong())),
                            currentComposer,
                        )
                    } else {
                        ActionButton(ui, palette, "下载", onClick = { onDownload(file) })
                    }
                }
            }

            file.text() -> {
                val text = findText(texts, file)
                val manual = text != null && manualSubtitleHash != null && text.hash() == manualSubtitleHash
                Row(
                    Modifier.fillMaxWidth().clip(palette.shape())
                        .clickable {
                            if (selectMode) {
                                onToggleSelect(file)
                            } else if (text != null) {
                                onSelectText(text)
                            } else {
                                onUnsupported(file)
                            }
                        }
                        .padding(start = indent + 18.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ui.text(
                        if (selectMode) {
                            if (AsmrLocalStore.fileKey(file) in selectedKeys) "☑" else if (AsmrLocalStore.fileKey(file) in downloadedKeys) "－" else "☐"
                        } else if (manual) {
                            "✓"
                        } else {
                            fileIcon(file)
                        },
                        Modifier.width(20.dp).clickable { onToggleSelect(file) },
                        palette.sub().copy(color = Color(palette.secondary().toULong())),
                        currentComposer,
                    )
                    ui.text(
                        file.title(),
                        Modifier.weight(1f),
                        palette.sub().copy(color = Color(palette.secondary().toULong())),
                        1,
                        1,
                        currentComposer,
                    )
                    ui.text(
                        if (manual) "已选字幕" else "字幕",
                        Modifier,
                        palette.sub().copy(
                            color = Color(
                                (if (manual) palette.accent() else palette.secondary()).toULong()
                            )
                        ),
                        currentComposer,
                    )
                    Spacer(Modifier.width(6.dp))
                    if (AsmrLocalStore.fileKey(file) in downloadedKeys) {
                        ui.text(
                            "已下载",
                            Modifier,
                            palette.sub().copy(color = Color(palette.accent().toULong())),
                            currentComposer,
                        )
                    } else {
                        ActionButton(ui, palette, "下载", onClick = { onDownload(file) })
                    }
                }
            }

            else -> {
                Row(
                    Modifier.fillMaxWidth().clip(palette.shape())
                        .clickable {
                            if (selectMode) {
                                onToggleSelect(file)
                            } else if (file.image()) {
                                onPreviewImage(file)
                            } else {
                                onOpenFile(file)
                            }
                        }
                        .padding(start = indent + 18.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ui.text(
                        if (selectMode) {
                            if (AsmrLocalStore.fileKey(file) in selectedKeys) "☑" else if (AsmrLocalStore.fileKey(file) in downloadedKeys) "－" else "☐"
                        } else {
                            fileIcon(file)
                        },
                        Modifier.width(32.dp).clickable { onToggleSelect(file) },
                        palette.sub().copy(color = Color(palette.secondary().toULong())),
                        currentComposer,
                    )
                    ui.text(
                        file.title(),
                        Modifier.weight(1f),
                        palette.sub().copy(color = Color(palette.text().toULong())),
                        1,
                        1,
                        currentComposer,
                    )
                    ui.text(
                        fileTypeLabel(file) + " · " + formatSize(file.size()),
                        Modifier,
                        palette.sub().copy(color = Color(palette.secondary().toULong())),
                        currentComposer,
                    )
                    Spacer(Modifier.width(6.dp))
                    if (AsmrLocalStore.fileKey(file) in downloadedKeys) {
                        ui.text(
                            "已下载",
                            Modifier,
                            palette.sub().copy(color = Color(palette.accent().toULong())),
                            currentComposer,
                        )
                    } else {
                        ActionButton(ui, palette, "下载", onClick = { onDownload(file) })
                    }
                }
            }
        }
    }
}

// ----------------------------------------------------------------------
// 登录浮层
// ----------------------------------------------------------------------

@Composable
private fun LoginOverlay(
    ui: NativeUi,
    palette: NativeUi.Palette,
    state: AsmrUiState,
    user: String,
    password: String,
    error: String?,
    busy: Boolean,
    onUserChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onSubmit: () -> Unit,
) {
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)).clickable { onDismiss() },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.width(380.dp).clip(palette.shape())
                .background(Color(palette.pageBackground().toULong()))
                .clickable { }
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ui.text(
                "登录 ASMR.ONE",
                Modifier,
                palette.main().copy(
                    color = Color(palette.text().toULong()),
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                ),
                currentComposer,
            )
            ui.text(
                if (state.loginAvailable()) {
                    "使用 ASMR.ONE 账号登录；密码只用于本次登录，不写入日志与本地配置。"
                } else {
                    "登录功能暂不可用：当前版本未连接登录接口，请更新插件后重试。"
                },
                Modifier.fillMaxWidth(),
                palette.sub().copy(color = Color(palette.secondary().toULong())),
                3,
                1,
                currentComposer,
            )
            LoginField(ui, palette, "用户名", user, false, onUserChange)
            LoginField(ui, palette, "密码", password, true, onPasswordChange)
            if (error != null) {
                ui.text(
                    error,
                    Modifier.fillMaxWidth(),
                    palette.sub().copy(color = Color(palette.accent().toULong())),
                    3,
                    1,
                    currentComposer,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton(
                    ui,
                    palette,
                    if (busy) "登录中…" else "登录",
                    enabled = !busy && user.isNotBlank() && password.isNotEmpty(),
                    primary = true,
                    onClick = onSubmit,
                )
                ActionButton(ui, palette, "取消", enabled = !busy, onClick = onDismiss)
            }
        }
    }
}

@Composable
private fun LoginField(
    ui: NativeUi,
    palette: NativeUi.Palette,
    label: String,
    value: String,
    password: Boolean,
    onValueChange: (String) -> Unit,
) {
    ui.text(
        label,
        Modifier,
        palette.sub().copy(color = Color(palette.secondary().toULong())),
        currentComposer,
    )
    var fieldFocused by remember { mutableStateOf(false) }
    Box(
        Modifier.fillMaxWidth().height(36.dp).clip(palette.shape())
            .background(Color(palette.background().toULong()))
            .border(
                1.dp,
                if (fieldFocused) {
                    Color(palette.accent().toULong())
                } else {
                    Color(palette.secondary().toULong()).copy(alpha = 0.55f)
                },
                palette.shape(),
            )
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth().onFocusChanged { fieldFocused = it.isFocused },
            singleLine = true,
            textStyle = palette.main().copy(color = Color(palette.text().toULong())),
            visualTransformation = if (password) {
                PasswordVisualTransformation()
            } else {
                androidx.compose.ui.text.input.VisualTransformation.None
            },
            keyboardOptions = KeyboardOptions(
                keyboardType = if (password) KeyboardType.Password else KeyboardType.Text
            ),
        )
    }
}

// ----------------------------------------------------------------------
// 共用小部件
// ----------------------------------------------------------------------

@Composable
private fun ActionButton(
    ui: NativeUi,
    palette: NativeUi.Palette,
    label: String,
    enabled: Boolean = true,
    primary: Boolean = false,
    onClick: () -> Unit,
) {
    val background = when {
        primary && enabled -> Color(palette.accent().toULong())
        primary -> Color(palette.accent().toULong()).copy(alpha = 0.35f)
        enabled -> Color(palette.accent().toULong()).copy(alpha = 0.16f)
        else -> Color(palette.accent().toULong()).copy(alpha = 0.06f)
    }
    val foreground = when {
        !enabled -> Color(palette.secondary().toULong())
        primary -> Color(palette.onAccent().toULong())
        else -> Color(palette.text().toULong())
    }
    Box(
        Modifier.heightIn(min = 34.dp).clip(palette.shape())
            .background(background)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        ui.text(
            label,
            Modifier,
            palette.main().copy(
                color = foreground,
                fontWeight = if (primary) FontWeight.Medium else FontWeight.Normal,
            ),
            currentComposer,
        )
    }
}

@Composable
private fun SourceButton(
    ui: NativeUi,
    palette: NativeUi.Palette,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier.heightIn(min = 34.dp).clip(palette.shape())
            .background(
                if (selected) {
                    Color(palette.accent().toULong()).copy(alpha = 0.30f)
                } else {
                    Color(palette.accent().toULong()).copy(alpha = 0.10f)
                }
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        ui.text(
            label,
            Modifier,
            palette.main().copy(color = Color(palette.text().toULong())),
            currentComposer,
        )
    }
}

@Composable
private fun Notice(
    ui: NativeUi,
    palette: NativeUi.Palette,
    message: String,
    retry: (() -> Unit)? = null,
) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ui.text(
            message,
            Modifier,
            palette.main().copy(color = Color(palette.secondary().toULong())),
            4,
            1,
            currentComposer,
        )
        if (retry != null) {
            ActionButton(ui, palette, "重试", onClick = retry)
        }
    }
}

/** v7：常驻下载面板（详情/页面底部上方）：当前文件、整体进度条、取消、完成摘要。 */
@Composable
private fun DownloadPanel(
    ui: NativeUi,
    palette: NativeUi.Palette,
    job: AsmrDownloads.Job,
    statusText: String,
    @Suppress("UNUSED_PARAMETER") tick: Int,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val total = job.total().coerceAtLeast(0)
    val completed = job.completed().coerceAtMost(total)
    val failed = job.failed()
    val finished = job.finished()
    val cancelled = job.cancelled()
    val currentDownloaded = job.currentDownloaded().coerceAtLeast(0L)
    val currentTotal = job.currentTotal()
    val fileFraction = if (currentTotal > 0L) {
        (currentDownloaded.toFloat() / currentTotal.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val finishedCount = if (finished) completed else (completed - 1).coerceAtLeast(0)
    val overall = if (total <= 0) {
        0f
    } else {
        ((finishedCount.toFloat() + fileFraction) / total.toFloat()).coerceIn(0f, 1f)
    }
    val okCount = (completed - failed).coerceAtLeast(0)
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp)
            .clip(palette.shape())
            .background(Color(palette.background().toULong()))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            ui.text(
                when {
                    cancelled -> "下载已取消"
                    finished -> "下载完成摘要"
                    else -> "正在下载"
                },
                Modifier.weight(1f),
                palette.main().copy(
                    color = Color(
                        (when {
                            finished && failed == 0 -> palette.accent()
                            cancelled || failed > 0 -> palette.secondary()
                            else -> palette.text()
                        }).toULong()
                    ),
                    fontWeight = FontWeight.Medium,
                ),
                currentComposer,
            )
            ui.text(
                "$completed / $total · 失败 $failed",
                Modifier,
                palette.sub().copy(color = Color(palette.secondary().toULong())),
                currentComposer,
            )
            Spacer(Modifier.width(8.dp))
            if (!finished) {
                ActionButton(ui, palette, "取消", onClick = onCancel)
            } else {
                ActionButton(ui, palette, "关闭", onClick = onDismiss)
            }
        }
        val name = job.currentName()
        if (!finished && name.isNotBlank()) {
            ui.text(
                "当前：${if (name.length > 48) name.take(48) + "…" else name}",
                Modifier.fillMaxWidth(),
                palette.sub().copy(color = Color(palette.text().toULong())),
                1,
                1,
                currentComposer,
            )
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            ui.text(
                if (!finished && currentTotal > 0L) {
                    "${formatSize(currentDownloaded)} / ${formatSize(currentTotal)}（${(fileFraction * 100).toInt()}%）"
                } else {
                    "整体进度 ${(overall * 100).toInt()}%"
                },
                Modifier.weight(1f),
                palette.sub().copy(color = Color(palette.secondary().toULong())),
                currentComposer,
            )
            ui.text(
                "成功 $okCount",
                Modifier,
                palette.sub().copy(color = Color(palette.accent().toULong())),
                currentComposer,
            )
        }
        Box(
            Modifier.fillMaxWidth().height(6.dp).clip(palette.shape())
                .background(Color(palette.secondary().toULong()).copy(alpha = 0.25f)),
        ) {
            Box(
                Modifier.fillMaxWidth(overall).height(6.dp).clip(palette.shape())
                    .background(Color(palette.accent().toULong())),
            )
        }
        ui.text(
            statusText.ifBlank { if (finished) "任务已结束" else "准备中…" },
            Modifier.fillMaxWidth(),
            palette.sub().copy(color = Color(palette.secondary().toULong())),
            2,
            1,
            currentComposer,
        )
    }
}
@Composable
private fun StatusBar(ui: NativeUi, palette: NativeUi.Palette, status: String, domainText: String = "") {
    val hint = if (status.isBlank()) {
        "提示：单击作品查看详情，双击直接播放；详情里点音频立即播单曲。"
    } else {
        status
    }
    val text = if (domainText.isBlank()) hint else "$hint · $domainText"
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ui.text(
            text,
            Modifier.weight(1f),
            palette.sub().copy(color = Color(palette.secondary().toULong())),
            2,
            1,
            currentComposer,
        )
    }
}

/** 本插件页面在插件停用/权限撤销时的提示（只用于本插件路由，绝不影响宿主/其它插件页面）。 */
@Composable
internal fun NativePageUnavailable(ui: NativeUi) {
    val palette = ui.palette(currentComposer)
    Box(
        Modifier.fillMaxSize().background(Color(palette.pageBackground().toULong())),
        contentAlignment = Alignment.Center,
    ) {
        ui.text(
            "ASMR.ONE 原生界面暂不可用（插件已停用或权限被撤销），可在插件配置页重新启用。",
            Modifier,
            palette.main().copy(color = Color(palette.secondary().toULong())),
            currentComposer,
        )
    }
}

// ----------------------------------------------------------------------
// 工具
// ----------------------------------------------------------------------

@Composable
private fun rememberThumbnail(ui: NativeUi, bytes: ByteArray?): ImageBitmap? {
    var thumbnail by remember(bytes) { mutableStateOf<NativeUi.Thumbnail?>(null) }
    LaunchedEffect(bytes) {
        if (bytes == null) return@LaunchedEffect
        var owned: NativeUi.Thumbnail? = null
        try {
            owned = withContext(Dispatchers.Default) {
                try {
                    ui.thumbnail(bytes)
                } catch (failure: Throwable) {
                    null
                }
            }
            thumbnail = owned
            // 保持 skiko Bitmap 存活到组合离开，避免 Compose 继续绘制已释放的像素。
            awaitCancellation()
        } finally {
            thumbnail = null
            owned?.close()
        }
    }
    return thumbnail?.bitmap()
}

/** v8：复制文本到系统剪贴板（失败返回 false，绝不抛异常）。 */
private fun copyToClipboard(text: String): Boolean {
    return try {
        java.awt.Toolkit.getDefaultToolkit().systemClipboard
            .setContents(java.awt.datatransfer.StringSelection(text), null)
        true
    } catch (_: Throwable) {
        false
    }
}
private fun badgeText(work: AsmrWork): String {
    val parts = ArrayList<String>(2)
    // v24：卡片年龄徽标按年龄分级显示（R18 / 全年龄 / R15 等，见 ageCategoryLabel）。
    val age = ageCategoryLabel(work.ageCategory(), work.nsfw())
    if (age.isNotBlank()) parts.add(age)
    if (work.hasSubtitle()) parts.add("含字幕")
    return parts.joinToString(" · ")
}

private fun formatSize(bytes: Long): String {
    if (bytes <= 0L) return "大小未知"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format("%.0f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format("%.1f MB", mb)
    return String.format("%.2f GB", mb / 1024.0)
}

// ----------------------------------------------------------------------
// v6 离线：「已下载」Tab / 本地详情 / 本地封面
// ----------------------------------------------------------------------

private fun localFileIcon(file: AsmrLocalStore.LocalFile): String = when {
    file.audio() -> "♪"
    file.text() -> "字"
    file.type() == "image" -> "图"
    file.type() == "pdf" -> "PDF"
    else -> "·"
}

private fun localFileType(file: AsmrLocalStore.LocalFile): String = when {
    file.audio() -> "音频 · 点击离线播放"
    file.text() -> "字幕 · 播放时自动加载"
    file.type() == "image" -> "图片 · 点击预览"
    file.type() == "pdf" -> "PDF · 点击用系统应用打开"
    else -> "文件 · 点击用系统应用打开"
}

/** 找同一目录/同名前缀的本地字幕文本（离线歌词）。 */
private fun findLocalSubtitleText(work: AsmrLocalStore.LocalWork,
                                  audio: AsmrLocalStore.LocalFile): String? {
    if (!audio.audio()) return null
    val texts = work.files().filter { it.text() }
    if (texts.isEmpty()) return null
    val audioBase = audio.title().substringBeforeLast('.', audio.title()).lowercase()
    val candidate = texts.firstOrNull {
        it.folder() == audio.folder() && it.title().lowercase().startsWith(audioBase)
    } ?: texts.firstOrNull { it.folder() == audio.folder() }
        ?: texts.firstOrNull { it.title().lowercase().startsWith(audioBase) }
    if (candidate == null) return null
    return try {
        java.nio.file.Files.readString(
            java.nio.file.Path.of(candidate.localPath()),
            java.nio.charset.StandardCharsets.UTF_8,
        )
    } catch (_: Throwable) {
        null
    }
}

/** v18：下载任务列表（同一作品合并一张卡片；卡片内最多 concurrency 条文件级进度条）。 */
@Composable
private fun DownloadTaskList(
    ui: NativeUi,
    palette: NativeUi.Palette,
    manager: AsmrDownloads.Manager,
    tick: Int,
    onCancel: (AsmrDownloads.Task) -> Unit,
    onClearFinished: () -> Unit,
) {
    val tasks = remember(tick) { manager.tasks() }
    if (tasks.isEmpty()) {
        return
    }
    // v18：显式循环归类，避免 K2+Compose 后端对内联 lambda 的敏感点。
    val downloading = ArrayList<AsmrDownloads.Task>()
    val queued = ArrayList<AsmrDownloads.Task>()
    var done = 0
    var taskIndex = 0
    while (taskIndex < tasks.size) {
        val task = tasks[taskIndex]
        taskIndex++
        if (task.finished()) {
            done++
        } else if (task.running()) {
            downloading.add(task)
        } else if (task.queued()) {
            queued.add(task)
        }
    }
    val concurrency = manager.concurrency().coerceIn(1, 5)
    // v18：同一作品（workId 相同；匿名任务按标题）合并成一张卡片；批量下载/多次提交也只出一张。
    val groups = LinkedHashMap<String, MutableList<AsmrDownloads.Task>>()
    var downloadIndex = 0
    while (downloadIndex < downloading.size) {
        val task = downloading[downloadIndex]
        downloadIndex++
        val key = downloadMergeKey(task)
        val existingGroup = groups[key]
        if (existingGroup == null) {
            val created = ArrayList<AsmrDownloads.Task>()
            created.add(task)
            groups[key] = created
        } else {
            existingGroup.add(task)
        }
    }
    // 同一作品尚未开始的任务也并进当前卡片（计入「待下载 N 个」），不单独排队刷屏。
    val queuedOther = ArrayList<AsmrDownloads.Task>()
    var queuedIndex = 0
    while (queuedIndex < queued.size) {
        val task = queued[queuedIndex]
        queuedIndex++
        val group = groups[downloadMergeKey(task)]
        if (group != null) {
            group.add(task)
        } else {
            queuedOther.add(task)
        }
    }
    var queuedFiles = 0
    var queuedFileIndex = 0
    while (queuedFileIndex < queuedOther.size) {
        queuedFiles += queuedOther[queuedFileIndex].files().size
        queuedFileIndex++
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp)
            .clip(palette.shape())
            .background(Color(palette.background().toULong()))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            ui.text(
                "下载中 ${groups.size} · 排队 ${queued.size} · 完成 $done",
                Modifier.weight(1f),
                palette.main().copy(color = Color(palette.text().toULong())),
                1,
                1,
                currentComposer,
            )
            ActionButton(ui, palette, "清除已完成", enabled = done > 0, onClick = onClearFinished)
        }
        for (group in groups.values) {
            DownloadWorkCard(ui, palette, group, concurrency, onCancel)
        }
        // v18：排队只显示待下载数量，不逐作品/逐文件刷屏。
        if (queuedOther.isNotEmpty()) {
            ui.text(
                "排队中 · ${queuedOther.size} 个作品 · 待下载 $queuedFiles 个文件",
                Modifier.fillMaxWidth(),
                palette.sub().copy(color = Color(palette.secondary().toULong())),
                1,
                1,
                currentComposer,
            )
        }
        if (done > 0) {
            ui.text(
                "已完成 $done 个（点击清除）",
                Modifier.fillMaxWidth().clickable { onClearFinished() },
                palette.sub().copy(color = Color(0xFF2E7D32)),
                1,
                1,
                currentComposer,
            )
        }
    }
}

/** v18：同一作品（可能包含多次提交/批量下载的任务）合并卡片。 */
@Composable
private fun DownloadWorkCard(
    ui: NativeUi,
    palette: NativeUi.Palette,
    tasks: List<AsmrDownloads.Task>,
    concurrency: Int,
    onCancel: (AsmrDownloads.Task) -> Unit,
) {
    val firstTask = tasks.firstOrNull()
    val rawLabel = if (firstTask == null) "" else firstTask.label()
    val label = if (rawLabel.isBlank()) "下载任务" else rawLabel
    // v18：显式循环累计/收集，避免内联 sumOf / flatMap / sortedBy 的代码生成敏感点。
    var totalFiles = 0
    var completedFiles = 0
    val activeFiles = ArrayList<AsmrDownloads.FileProgress>()
    var taskIndex = 0
    while (taskIndex < tasks.size) {
        val task = tasks[taskIndex]
        taskIndex++
        totalFiles += task.total()
        completedFiles += task.completed()
        val files = task.activeFiles()
        var fileIndex = 0
        while (fileIndex < files.size) {
            activeFiles.add(files[fileIndex])
            fileIndex++
        }
    }
    var sortIndex = 1
    while (sortIndex < activeFiles.size) {
        val current = activeFiles[sortIndex]
        var j = sortIndex - 1
        while (j >= 0 && activeFiles[j].number() > current.number()) {
            activeFiles[j + 1] = activeFiles[j]
            j--
        }
        activeFiles[j + 1] = current
        sortIndex++
    }
    val pendingFiles = (totalFiles - completedFiles - activeFiles.size).coerceAtLeast(0)
    val progressFiles = ArrayList<AsmrDownloads.FileProgress>()
    var takeIndex = 0
    while (takeIndex < activeFiles.size && takeIndex < concurrency) {
        progressFiles.add(activeFiles[takeIndex])
        takeIndex++
    }
    Column(
        Modifier.fillMaxWidth().clip(palette.shape())
            .background(Color(palette.pageBackground().toULong()))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            ui.text(
                label,
                Modifier.weight(1f),
                palette.main().copy(color = Color(palette.text().toULong())),
                1,
                1,
                currentComposer,
            )
            ui.text(
                "下载中",
                Modifier,
                palette.sub().copy(color = Color(palette.accent().toULong())),
                1,
                1,
                currentComposer,
            )
            Spacer(Modifier.width(6.dp))
            ActionButton(ui, palette, "取消") {
                var cancelIndex = 0
                while (cancelIndex < tasks.size) {
                    onCancel(tasks[cancelIndex])
                    cancelIndex++
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            ui.text(
                "文件 $completedFiles/$totalFiles · 并行 ${progressFiles.size}",
                Modifier,
                palette.sub().copy(color = Color(palette.secondary().toULong())),
                1,
                1,
                currentComposer,
            )
            Spacer(Modifier.weight(1f))
            if (pendingFiles > 0) {
                ui.text(
                    "待下载 $pendingFiles 个",
                    Modifier,
                    palette.sub().copy(color = Color(palette.accent().toULong())),
                    1,
                    1,
                    currentComposer,
                )
            }
        }
        if (progressFiles.isEmpty()) {
            ui.text(
                "准备中…",
                Modifier.fillMaxWidth(),
                palette.sub().copy(color = Color(palette.secondary().toULong())),
                1,
                1,
                currentComposer,
            )
        } else {
            for ((slot, progress) in progressFiles.withIndex()) {
                // v19：并发槽位用「槽序号」作稳定 key（不用文件名），文件切换时不重建动画节点，
                // 进度从 100% 自然过渡到新文件的 0%，避免突跳。
                key(slot) {
                    DownloadFileProgressRow(ui, palette, progress, slot)
                }
            }
        }
    }
}

/** v19：单文件级进度条（animateFloatAsState + tween(250ms, LinearEasing) 平滑插值）。 */
@Composable
private fun DownloadFileProgressRow(
    ui: NativeUi,
    palette: NativeUi.Palette,
    progress: AsmrDownloads.FileProgress,
    slot: Int,
) {
    val target = progress.fraction().coerceIn(0f, 1f)
    val animated by animateFloatAsState(
        targetValue = target,
        animationSpec = tween(durationMillis = 250, easing = LinearEasing),
        label = "download-file-$slot",
    )
    Column(
        Modifier.fillMaxWidth().heightIn(min = 44.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            ui.text(
                progress.name().ifBlank { "文件 ${progress.number()}" },
                Modifier.weight(1f),
                palette.sub().copy(
                    color = Color(palette.text().toULong()),
                    fontSize = 12.sp,
                ),
                1,
                1,
                currentComposer,
            )
            ui.text(
                "${(animated * 100f).toInt()}%",
                Modifier,
                palette.sub().copy(
                    color = Color(palette.accent().toULong()),
                    fontSize = 11.sp,
                ),
                1,
                1,
                currentComposer,
            )
        }
        Box(
            Modifier.fillMaxWidth().height(4.dp).clip(palette.shape())
                .background(Color(palette.secondary().toULong()).copy(alpha = 0.25f)),
        ) {
            Box(
                Modifier.fillMaxWidth(animated).height(4.dp).clip(palette.shape())
                    .background(Color(palette.accent().toULong())),
            )
        }
        ui.text(
            "已下载 " + formatSize(progress.downloaded()) +
                if (progress.total() > 0L) " / " + formatSize(progress.total()) else "",
            Modifier.fillMaxWidth(),
            palette.sub().copy(
                color = Color(palette.secondary().toULong()),
                fontSize = 10.sp,
            ),
            1,
            1,
            currentComposer,
        )
    }
}
@Composable
private fun DownloadTabContent(
    ui: NativeUi,
    palette: NativeUi.Palette,
    works: List<AsmrLocalStore.LocalWork>,
    loading: Boolean,
    downloadDir: String,
    onOpen: (AsmrLocalStore.LocalWork) -> Unit,
    onRefresh: () -> Unit,
    manager: AsmrDownloads.Manager? = null,
    tick: Int = 0,
    onCancelTask: (AsmrDownloads.Task) -> Unit = {},
    onClearFinished: () -> Unit = {},
) {

    Column(Modifier.fillMaxSize()) {
        val taskManager = manager
        if (taskManager != null) {
            DownloadTaskList(
                ui = ui,
                palette = palette,
                manager = taskManager,
                tick = tick,
                onCancel = onCancelTask,
                onClearFinished = onClearFinished,
            )
        }
    when {
        loading && works.isEmpty() -> Notice(ui, palette, "正在扫描已下载作品…")
        works.isEmpty() -> Column(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ui.text(
                if (downloadDir.isBlank()) {
                    "还没有下载作品：先在作品详情点「下载全部」，选择保存目录后即可离线使用。"
                } else {
                    "还没有下载作品：详情页点「下载全部」后，作品会保存到 $downloadDir 并出现在这里。"
                },
                Modifier,
                palette.main().copy(color = Color(palette.secondary().toULong())),
                4,
                1,
                currentComposer,
            )
        }
        else -> LazyColumn(
            Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 8.dp),
            contentPadding = PaddingValues(bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(works) { work ->
                Row(
                    Modifier.fillMaxWidth().clip(palette.shape())
                        .background(Color(palette.background().toULong()))
                        .clickable { onOpen(work) }
                        .padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    LocalCoverBox(ui, palette, work.coverPath(), Modifier.width(72.dp), dynamicRatio = true)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        ui.text(
                            work.title(),
                            Modifier.fillMaxWidth(),
                            palette.main().copy(color = Color(palette.text().toULong())),
                            1,
                            1,
                            currentComposer,
                        )
                        ui.text(
                            "${work.circleName()} · ${work.files().size} 个文件 · ${work.audioFiles().size} 首音频",
                            Modifier.fillMaxWidth(),
                            palette.sub().copy(color = Color(palette.secondary().toULong())),
                            1,
                            1,
                            currentComposer,
                        )
                        ui.text(
                            "已下载 · 离线可播放",
                            Modifier,
                            palette.sub().copy(color = Color(palette.accent().toULong())),
                            currentComposer,
                        )
                    }
                    ui.text(
                        "›",
                        Modifier,
                        palette.sub().copy(color = Color(palette.secondary().toULong())),
                        currentComposer,
                    )
                }
            }
        }
    }
    }
}

@Composable
private fun LocalDetailPanel(
    ui: NativeUi,
    palette: NativeUi.Palette,
    work: AsmrLocalStore.LocalWork,
    playing: Boolean,
    audioIndex: Int,
    onBack: () -> Unit,
    onPlayAll: (AsmrLocalStore.LocalWork) -> Unit,
    onPlayFile: (AsmrLocalStore.LocalWork, Int) -> Unit,
    onDelete: (AsmrLocalStore.LocalWork) -> Unit,
    onRedownload: (AsmrLocalStore.LocalWork) -> Unit,
    onDeleteFile: (AsmrLocalStore.LocalFile) -> Unit,
    onPreviewCover: (AsmrLocalStore.LocalWork) -> Unit,
    onPreviewImages: (List<AsmrLocalStore.LocalFile>, Int) -> Unit,
    onUploadSubtitle: (SubtitleTarget) -> Unit,
    onOpenOnline: (AsmrLocalStore.LocalWork) -> Unit,
    onOpenTag: (String) -> Unit,
    onReveal: (AsmrLocalStore.LocalWork) -> Unit,
    onStatus: (String) -> Unit,
) {
    val localAudios = work.audioFiles()
    val selectedAudioIndex = audioIndex.coerceIn(0, (localAudios.size - 1).coerceAtLeast(0))
    val selectedAudio = localAudios.getOrNull(selectedAudioIndex)
    val expanded = remember(work.dir()) { mutableStateMapOf<String, Boolean>() }
    val defaultExpanded = ui.uiState()?.let { !it.detailFoldersCollapsed() } ?: false
    val tree = remember(work.dir(), work.files()) { buildLocalTree(work.files()) }
    val imageGroups = remember(work.files()) { buildImageGroups(work.files()) }
    val rj = work.sourceId().ifBlank { work.rj() }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ActionButton(ui, palette, "返回已下载", onClick = onBack)
            ui.text(
                "本地详情（离线）",
                Modifier.weight(1f),
                palette.main().copy(color = Color(palette.text().toULong()), fontSize = 18.sp),
                currentComposer,
            )
        }
        // v18：操作行（含新增的上传字幕 / 线上详情 / 资源管理器）。
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ActionButton(
                ui,
                palette,
                if (playing) "播放中…" else "离线播放全部",
                primary = true,
                enabled = !playing && localAudios.isNotEmpty(),
                onClick = { onPlayAll(work) },
            )
            ActionButton(
                ui,
                palette,
                "上传字幕",
                enabled = work.workId() > 0L,
                onClick = {
                    val audioTargets = ArrayList<SubtitleAudioTarget>()
                    var audioIdx = 0
                    while (audioIdx < localAudios.size) {
                        val audio = localAudios[audioIdx]
                        audioTargets.add(
                            SubtitleAudioTarget(
                                audio.title(),
                                subtitleAudioKey(audio.hash(), audio.title()),
                                "saltasmr:local:${work.workId()}:$audioIdx",
                            )
                        )
                        audioIdx++
                    }
                    onUploadSubtitle(
                        SubtitleTarget(
                            workId = work.workId(),
                            sourceId = rj,
                            workTitle = work?.title() ?: "",
                            audioTargets = audioTargets,
                            preferredIndex = selectedAudioIndex,
                        )
                    )
                },
            )
            ActionButton(ui, palette, "查看线上详情", onClick = { onOpenOnline(work) })
            ActionButton(ui, palette, "在资源管理器查看", onClick = { onReveal(work) })
            ActionButton(ui, palette, "重新下载", onClick = { onRedownload(work) })
            ActionButton(ui, palette, "删除下载", onClick = { onDelete(work) })
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            // v18：封面可点击查看大图（复用预览遮罩）。
            Box(
                Modifier.width(180.dp).clip(palette.shape())
                    .clickable { onPreviewCover(work) },
            ) {
                LocalCoverBox(ui, palette, work.coverPath(), Modifier.fillMaxWidth(), dynamicRatio = true)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ui.text(
                    work.title(),
                    Modifier.fillMaxWidth(),
                    palette.main().copy(color = Color(palette.text().toULong())),
                    3,
                    1,
                    currentComposer,
                )
                ui.text(
                    "社团：${work.circleName()}",
                    Modifier.fillMaxWidth(),
                    palette.sub().copy(color = Color(palette.secondary().toULong())),
                    currentComposer,
                )
                // v18：RJ + DLsite 超链接；v23：年龄分级徽标同排在最右；v24 窄窗自动换行。
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    ui.text(
                        "RJ：" + (if (rj.isBlank()) "未知" else rj),
                        Modifier,
                        palette.sub().copy(color = Color(palette.secondary().toULong())),
                        currentComposer,
                    )
                    if (rj.isNotBlank()) {
                        DlsiteLink(ui, palette, rj)
                    }
                    AgeBadge(
                        ui,
                        palette,
                        ageCategoryLabel(work.ageCategory(), work.nsfw()),
                    )
                    // v25（0.2.8）：本地详情同样在年龄/字幕行右侧显示总时长（旧数据无 duration 不显示）。
                    val localDuration = durationLabel(work.duration())
                    if (localDuration.isNotEmpty()) {
                        ui.text(
                            localDuration,
                            Modifier,
                            palette.sub().copy(
                                color = Color(palette.secondary().toULong()),
                                fontSize = 11.sp,
                            ),
                            currentComposer,
                        )
                    }
                }
                if (work.tags().isNotEmpty()) {
                    val localTags = work.tags()
                    // v25：本地详情标签同样可点击，进入在线标签关联搜索。
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        ui.text(
                            "标签：",
                            Modifier,
                            palette.sub().copy(color = Color(palette.secondary().toULong())),
                            currentComposer,
                        )
                        var tagIndex = 0
                        while (tagIndex < localTags.size) {
                            val tag = localTags[tagIndex]
                            tagIndex++
                            TagChip(ui, palette, tag) { onOpenTag(tag) }
                        }
                    }
                }
                // v23：下载元数据里保存的销量 / 价格（旧下载缺失时显示 0 / 未知）。
                ui.text(
                    "销量：${countLabel(work.dlCount())} · 价格：${priceLabel(work.price())}",
                    Modifier.fillMaxWidth(),
                    palette.sub().copy(color = Color(palette.secondary().toULong())),
                    1,
                    1,
                    currentComposer,
                )
                ui.text(
                    "目录：" + (work.dir()?.toString() ?: ""),
                    Modifier.fillMaxWidth(),
                    palette.sub().copy(color = Color(palette.secondary().toULong())),
                    2,
                    1,
                    currentComposer,
                )
                ui.text(
                    "共 ${work.files().size} 个文件（音频 ${localAudios.size} 首）；离线播放不访问网络。",
                    Modifier.fillMaxWidth(),
                    palette.sub().copy(color = Color(palette.accent().toULong())),
                    2,
                    1,
                    currentComposer,
                )
                if (selectedAudio != null) {
                    ui.text(
                        "上传字幕关联音频：${selectedAudio.title()}（播放该音频时自动加载）",
                        Modifier.fillMaxWidth(),
                        palette.sub().copy(color = Color(palette.secondary().toULong())),
                        2,
                        1,
                        currentComposer,
                    )
                }
            }
        }
        ui.text(
            "文件目录（按下载时的 folder 层级显示；点击文件夹展开/收起；点击音频离线播放；图片同目录可左右/滚轮切换；PDF/其它用系统应用打开）",
            Modifier,
            palette.sub().copy(color = Color(palette.secondary().toULong())),
            currentComposer,
        )
        val expandedSnapshot = expanded.toMap()
        val rows = mutableListOf<LocalTreeRow>()
        flattenLocalTree(tree, expandedSnapshot, defaultExpanded, 0, rows)
        for (row in rows) {
            val depthStart = (8 + row.depth * 16).dp
            val folderNode = row.folderNode
            val file = row.file
            if (folderNode != null) {
                val open = expandedSnapshot[folderNode.folder] ?: defaultExpanded
                val total = countLocalFiles(folderNode)
                Row(
                    Modifier.fillMaxWidth().clip(palette.shape())
                        .clickable { expanded[folderNode.folder] = !open }
                        .padding(start = depthStart, top = 6.dp, bottom = 6.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    ui.text(
                        if (open) "▾" else "▸",
                        Modifier.width(20.dp),
                        palette.sub().copy(color = Color(palette.accent().toULong())),
                        currentComposer,
                    )
                    ui.text(
                        folderNode.name,
                        Modifier.weight(1f),
                        palette.main().copy(color = Color(palette.text().toULong())),
                        1,
                        1,
                        currentComposer,
                    )
                    ui.text(
                        "$total 个文件",
                        Modifier,
                        palette.sub().copy(color = Color(palette.secondary().toULong())),
                        currentComposer,
                    )
                }
            } else if (file != null) {
                Row(
                    Modifier.fillMaxWidth().clip(palette.shape())
                        .clickable {
                            when {
                                file.audio() -> {
                                    val audioList = localAudios
                                    val index = audioList.indexOf(file).coerceAtLeast(0)
                                    onPlayFile(work, index)
                                }
                                file.text() -> onStatus("离线播放时会自动加载该字幕：${file.title()}")
                                file.type() == "image" -> {
                                    val group = imageGroups[file.folder()] ?: listOf(file)
                                    val index = group.indexOf(file).coerceAtLeast(0)
                                    onPreviewImages(group, index)
                                }
                                else -> {
                                    val ok = AsmrDownloads.openFile(
                                        java.nio.file.Path.of(file.localPath())
                                    )
                                    onStatus(
                                        if (ok) {
                                            "已用系统默认应用打开：${file.title()}"
                                        } else {
                                            "无法打开该文件类型：${file.title()}"
                                        }
                                    )
                                }
                            }
                        }
                        .padding(start = depthStart, top = 6.dp, bottom = 6.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ui.text(
                        localFileIcon(file),
                        Modifier.width(26.dp),
                        palette.sub().copy(color = Color(palette.accent().toULong())),
                        currentComposer,
                    )
                    ui.text(
                        file.title(),
                        Modifier.weight(1f),
                        palette.main().copy(color = Color(palette.text().toULong())),
                        1,
                        1,
                        currentComposer,
                    )
                    ui.text(
                        localFileType(file) + " · " + formatSize(file.size()),
                        Modifier,
                        palette.sub().copy(color = Color(palette.secondary().toULong())),
                        currentComposer,
                    )
                    ActionButton(ui, palette, "删除", onClick = { onDeleteFile(file) })
                }
            }
        }
    }
}

/** v18/v19：本地字幕板块（一级按作品分组 → 二级该作品字幕；定位/查看作品/删除/右键重命名）。 */
@Composable
private fun LocalSubtitlesContent(
    ui: NativeUi,
    palette: NativeUi.Palette,
    subtitles: List<AsmrSubtitleStore.LocalSubtitle>,
    groups: List<SubtitleWorkGroup>,
    openWorkId: Long,
    loading: Boolean,
    localWorkIds: Set<Long>,
    onOpenGroup: (Long) -> Unit,
    onOpenWork: (AsmrSubtitleStore.LocalSubtitle) -> Unit,
    onLocate: (AsmrSubtitleStore.LocalSubtitle) -> Unit,
    onDelete: (AsmrSubtitleStore.LocalSubtitle) -> Unit,
    onRename: (AsmrSubtitleStore.LocalSubtitle) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        when {
            loading && subtitles.isEmpty() -> Notice(ui, palette, "正在读取本地字幕…")
            subtitles.isEmpty() -> Notice(
                ui,
                palette,
                "还没有上传字幕：在作品详情（在线/本地）点「上传字幕」即可保存到存储目录。",
            )
            openWorkId <= 0L -> LazyColumn(
                Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 8.dp),
                contentPadding = PaddingValues(bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(groups) { group ->
                    SubtitleWorkGroupRow(
                        ui = ui,
                        palette = palette,
                        group = group,
                        onOpen = { onOpenGroup(group.workId) },
                    )
                }
            }
            else -> {
                val entries = subtitlesOfWork(subtitles, openWorkId)
                if (entries.isEmpty()) {
                    Notice(ui, palette, "该作品还没有已上传的字幕。")
                } else {
                    LazyColumn(
                        Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 8.dp),
                        contentPadding = PaddingValues(bottom = 96.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(entries) { entry ->
                            LocalSubtitleRow(
                                ui = ui,
                                palette = palette,
                                entry = entry,
                                workExists = entry.workId() in localWorkIds,
                                onOpenWork = onOpenWork,
                                onLocate = onLocate,
                                onDelete = onDelete,
                                onRename = onRename,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** v19：本地字幕一级列表的作品分组行（RJ + 标题、字幕数量、最近更新时间）。 */
@Composable
private fun SubtitleWorkGroupRow(
    ui: NativeUi,
    palette: NativeUi.Palette,
    group: SubtitleWorkGroup,
    onOpen: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clip(palette.shape())
            .background(Color(palette.background().toULong()))
            .clickable { onOpen() }
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ui.text(
            "字",
            Modifier.width(28.dp),
            palette.sub().copy(color = Color(palette.accent().toULong())),
            currentComposer,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            ui.text(
                subtitleGroupLabel(group),
                Modifier.fillMaxWidth(),
                palette.main().copy(color = Color(palette.text().toULong())),
                1,
                1,
                currentComposer,
            )
            ui.text(
                "${group.count} 条字幕 · 最近 " + formatUploadTime(group.latestUploadedAt),
                Modifier.fillMaxWidth(),
                palette.sub().copy(color = Color(palette.secondary().toULong())),
                1,
                1,
                currentComposer,
            )
        }
        ui.text(
            "查看 ›",
            Modifier,
            palette.sub().copy(color = Color(palette.accent().toULong())),
            currentComposer,
        )
    }
}

@Composable
private fun LocalSubtitleRow(
    ui: NativeUi,
    palette: NativeUi.Palette,
    entry: AsmrSubtitleStore.LocalSubtitle,
    workExists: Boolean,
    onOpenWork: (AsmrSubtitleStore.LocalSubtitle) -> Unit,
    onLocate: (AsmrSubtitleStore.LocalSubtitle) -> Unit,
    onDelete: (AsmrSubtitleStore.LocalSubtitle) -> Unit,
    onRename: (AsmrSubtitleStore.LocalSubtitle) -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().clip(palette.shape())
            .background(Color(palette.background().toULong()))
            .onPointerEvent(PointerEventType.Press) { event ->
                if (event.button == PointerButton.Secondary) {
                    onRename(entry)
                }
            }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ui.text(
                "字",
                Modifier.width(28.dp),
                palette.sub().copy(color = Color(palette.accent().toULong())),
                currentComposer,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                ui.text(
                    entry.fileName(),
                    Modifier.fillMaxWidth(),
                    palette.main().copy(color = Color(palette.text().toULong())),
                    1,
                    1,
                    currentComposer,
                )
                ui.text(
                    entry.workLabel() + if (workExists) "" else "（作品已删除）",
                    Modifier.fillMaxWidth(),
                    palette.sub().copy(
                        color = Color(
                            (if (workExists) {
                                palette.secondary()
                            } else {
                                palette.accent()
                            }).toULong()
                        )
                    ),
                    1,
                    1,
                    currentComposer,
                )
                ui.text(
                    "关联音频："
                        + entry.audioTitle().ifBlank {
                            if (entry.audioKey() == AsmrSubtitleStore.WORK_LEVEL_AUDIO) {
                                "整部作品"
                            } else {
                                entry.audioKey()
                            }
                        }
                        + " · " + formatSize(entry.size())
                        + " · " + formatUploadTime(entry.uploadedAt()),
                    Modifier.fillMaxWidth(),
                    palette.sub().copy(color = Color(palette.secondary().toULong())),
                    1,
                    1,
                    currentComposer,
                )
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ActionButton(ui, palette, "查看作品", onClick = { onOpenWork(entry) })
            ActionButton(ui, palette, "在文件夹中显示", onClick = { onLocate(entry) })
            ActionButton(ui, palette, "重命名", onClick = { onRename(entry) })
            ActionButton(ui, palette, "删除", onClick = { onDelete(entry) })
        }
    }
}

@Composable
private fun LocalCoverBox(
    ui: NativeUi,
    palette: NativeUi.Palette,
    coverPath: String,
    modifier: Modifier,
    dynamicRatio: Boolean = false,
) {
    var bytes by remember(coverPath) { mutableStateOf<ByteArray?>(null) }
    LaunchedEffect(coverPath) {
        if (coverPath.isBlank()) return@LaunchedEffect
        bytes = withContext(Dispatchers.IO) {
            try {
                java.nio.file.Files.readAllBytes(java.nio.file.Path.of(coverPath))
            } catch (_: Throwable) {
                null
            }
        }
    }
    val bitmap = rememberThumbnail(ui, bytes)
    val ratio = if (bitmap != null) {
        bitmap.width.toFloat() / bitmap.height.toFloat().coerceAtLeast(1f)
    } else {
        3f / 4f
    }
    Box(
        modifier.clip(palette.shape())
            .background(Color(palette.secondary().toULong()).copy(alpha = 0.10f)),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = "封面",
                modifier = if (dynamicRatio) {
                    Modifier.fillMaxWidth().aspectRatio(ratio)
                } else {
                    Modifier.fillMaxSize()
                },
                contentScale = ContentScale.Fit,
            )
        } else if (dynamicRatio) {
            Box(Modifier.fillMaxWidth().aspectRatio(ratio), contentAlignment = Alignment.Center) {
                ui.text(
                    "本地封面",
                    Modifier,
                    palette.sub().copy(color = Color(palette.secondary().toULong())),
                    currentComposer,
                )
            }
        } else {
            ui.text(
                "本地封面",
                Modifier,
                palette.sub().copy(color = Color(palette.secondary().toULong())),
                currentComposer,
            )
        }
    }
}