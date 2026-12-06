# Salt ASMR One 原生 UI（Salt 界面集成，0.2.6 / v9）

本文说明 ASMR.ONE 插件如何集成到 Salt 原生界面：在 Salt 侧边栏出现 ASMR.ONE 图标入口，点击后
渲染插件自己的 Compose 页面。插件运行期**不再创建 Swing 窗口**；原生界面不可用时只 toast 提示，
排查信息写入 `native-ui.log`。

- 宿主：Salt Player 1.20.0（Windows / Steam）
- 宿主 class 归档：`app/ffmpeg-x64.dll`（实际是 zip，含宿主类、Compose、Salt UI）
- 参考实现：Salt Extend Online（GPL-3.0）的 `plugin/ui/`，已按 ASMR.ONE 需求精简改写并保留来源说明
- 页面资源：Kotlin / Compose（`src/main/kotlin/io/github/saltasmr/nativeui/`）+ Java 桥接
  （`src/main/java/io/github/saltasmr/nativeui/`），随 `.spmod` 打包
- 独立预览：`src/main/java/io/github/saltasmr/ui/AsmrWindow.java` 仅为离线预览保留，插件运行期不引用

## 0. 真机诊断日志（排查第一步）

插件启用后会在**插件配置目录**写 `native-ui.log`：

```
<插件配置目录>\native-ui.log
```

路径 = `WorkshopApi.manager().createConfigManager().getConfig("config.json").getConfigPath().getParent()`
（推导失败回退 `%TEMP%\salt-asmr-one\native-ui.log`；日志首行与「检查运行状态」toast 会给出具体路径）。
日志首行包含内部版本串 `0.2.6-v10`。

关键行：

| 日志关键字 | 含义 |
| --- | --- |
| `install: begin, hostLoader=...` | 开始安装原生 UI，记录宿主加载器与日志路径 |
| `install: verify OK (21 fingerprints + signatures)` | 宿主 UI 指纹与签名校验通过 |
| `install: verify FAILED` | 宿主版本/混淆名不匹配，拒绝安装（不会错误 Hook） |
| `install: route constructed id=...` | 页面路由构造成功 |
| `sidebar: installed (...)` | 侧栏行 Hook 安装成功 |
| `sidebar: row hook OK (method=...)` | 侧栏行目标方法解析成功 |
| `pageBinding: installed on UI thread (...)` | 页面内容 lambda 包装完成 |
| `render: first composition of '...'` | 某路由/组件首次渲染，`page-content` / `host-config-page` / `our-page` / `sidebar-row` 等 |
| `host-config-page` | 配置页走 `fallback(route)`，未被本插件劫持 |
| `navigator: captured ...` | 已捕获 Salt 导航器 |
| `openPage: navigate(...) OK` | 点击入口成功导航 |
| `native permission revoked` | `class-transform` 权限被撤销，主动卸载 |
| `native: closing (renders={...})` | 插件停用/卸载，记录渲染计数 |
| `sidebar: closing hooks (renders=...)` | 侧栏 Hook 正在移除 |
| `diagnose status` / `diagnose button` | 「检查运行状态」写入的完整诊断（UI、宿主播放接口、缓存、线程快照） |
| `snapshotThreads` 分节 | 线程快照：`alive/nonDaemon/owned/awtLoaded/swingTimerLoaded/asmrWindowLoaded` |

## 1. 注入点总览

| 目标 | 宿主类（混淆名） | 方法/字段 | 我们做什么 |
| --- | --- | --- | --- |
| 页面内容 lambda | `ComposableSingletons$AppNavigation_desktopKt`（单例） | `getLambda$-2079794870$Voxzen_composeApp` → `ComposableLambdaImpl._block` | 路由优先包装：本插件路由渲染页面，其它路由 `fallback(route)`；停用恢复原 lambda |
| 侧边栏行 | `androidx.compose.ui.\u09dd` | `\u037f(ROUTE_ITEM, ...)` | `afterComposable(SIDEBAR, "\u037f", SIDEBAR_CALL, [ROUTE_ITEM], 50)`；失败再试方法名 `\u0528` |
| 页面路由 | `ScreenRoute$ModConfigContent` | `ModConfigContent(String)`、`getPluginId()` | 路由 ID = `io.github.saltasmr.asmrone/native/asmr` |
| 导航器 | `Navigator` / `AppNavigationKt.getLocalNavigator()` | `navigate(ScreenRoute)`、`getNavBackStack()` | 页面包装 / 侧栏行等多渠道捕获 |
| 主题 | `com.moriafly.salt.ui.SaltTheme` | `getColors/getTextStyles/getShapes/getDimens(Composer,int)` | 宿主调色板/字体/圆角/间距；`onHighlight` 作主色按钮文字 |
| 原生组件 | `androidx.compose.ui.\u060b`、`BasicTextKt`、`CanvasKt` | 11 参数行组件、`BasicText-4YKlhWE`、`Canvas` | 侧栏行/文本走宿主实现，图标 Compose 自绘 |
| 封面解码 | `org.jetbrains.skia.*`、`SkiaImageAsset_skikoKt` | `Image.makeFromEncoded`、`asComposeImageBitmap` | 与宿主共用 skiko |

21 个宿主 class 的 SHA-256 固定在 `src/main/resources/host-profiles/windows-steam-1.20.0-ui.properties`；
运行期 `NativeUi.verify(host)` 先校验指纹 + 签名，不匹配写日志并拒绝安装。

## 2. 安装、生命周期与降级

### 2.1 路由优先，不劫持其它插件页面

`AsmrNativeContent.provider` 先判断路由，再决定是否渲染本插件页面：

```kotlin
if (!ui.isOurRoute(route)) {
    fallback(route)          // 宿主配置页 / 其它插件页面：无条件原样放行
} else {
    ui.navigator(currentComposer)
    if (ui.renderable()) AsmrPage(ui) else NativePageUnavailable(ui)
}
```

- 非本插件路由永远走 `fallback(route)`，不会出现「所有插件配置页都显示 ASMR.ONE 提示页」。
- 日志：点任意插件「配置」应看到 `render: first composition of 'host-config-page'`，进入本插件
  页面才是 `'our-page'`。

### 2.2 渲染状态与绑定状态拆分

| 方法 | 含义 | 用途 |
| --- | --- | --- |
| `NativeUi.renderable()` | `!closed && permitted` | 页面渲染与 Hook 显示 |
| `NativeUi.installed()` | 当前页面绑定声明是否仍归本插件 | 诊断；**不作为失败依据** |
| `NativeUi.available()` | `renderable() && installed()` | 兼容旧调用 |
| `NativeUi.hasNavigator()` | 已捕获 Salt 导航器 | 导航 |

页面渲染只看 `renderable()`；`openPage` 只用 navigator 判断。Salt Extend Online 等插件再次包装
同一页面 lambda 时 `installed=false` 属正常，只要 wrapper 仍在链上即可渲染本页。

### 2.3 安装成功后的生命周期

- 安装成功判定 = `NativeUi` 构造成功（Hook 已注册），不再看 `available()`；
- 首次成功后只监控权限撤销（`class-transform` 被撤销才 close 一次并记录
  `native permission revoked`）；
- 插件 `stop()` 才正常卸载；页面绑定被其它插件再次包装**不算失败**；
- 安装重试线程 `asmr-one-native-ui` 为 daemon，`stop()` 时 `shutdownNativeInstaller()` 关闭。

### 2.4 无 Swing 降级窗口

- 配置页「打开 ASMR.ONE」、侧边栏图标都只做**导航到原生页面**（仅 class-transform 权限，无全局快捷键）；
- 原生不可用时只 toast（提示看 `native-ui.log`），不创建 Swing 窗口；
- `openFallbackWindow()` 仅为兼容旧配置保留，行为是 toast 说明已移除独立窗口；
- `AsmrWindow` 类仍在源码中用于独立预览，但插件运行期不 import / 不加载。

## 3. 页面结构

### 3.1 Header、状态行、下载面板与 Tabs

自上而下固定在滚动区之外：

```
Header（ASMR.ONE 标题 / 返回当前播放 / 登录状态 / 刷新）
  → 状态行（当前提示 + 域名 + 缓存占用，单行）
  → 下载面板（有下载任务时显示进度；常驻顶部）
  → Tabs：浏览 / 收藏 / 歌单 / 已下载
  → 内容区（滚动）
```

- 顶部状态行任何播放条状态下都可见，不再被底部胶囊迷你播放条遮挡；
- 下载面板显示当前文件序号/总数、文件名、当前文件大小与百分比、整体进度条、成功/失败数、
  取消按钮；结束后切换为完成摘要；进度约 300ms 节流；
- 滚动内容底部统一留出 96dp padding，最后一行不被迷你播放条遮挡。

### 3.2 浏览与搜索

- 来源：最新（`GET /works`） / 热门（`POST /recommender/popular`）；
- 搜索框占位「搜索作品名 / 社团 / 声优 / RJ 号」，使用 `TextFieldValue` 保留 IME composition，
  回车搜索、清空按钮、聚焦高亮；RJ 号需 8 位补零；
- 筛选行：排序（最新 `create_date` / 发售 `release` / 下载 `dl_count` / 评分 `rate_average_2dp`）、
  方向（升序 / 降序）、仅字幕、R18 显示开关；
- 最新列表服务端应用排序与字幕筛选；热门列表服务端不支持排序时在客户端对当前页排序并提示；
- R18 关闭时客户端过滤 + 自动补页（最多连续 5 空页），翻页游标按原始页推进；
- 网格列数默认按窗口宽度自适应（约 200dp/卡），也可配置 `ui.gridColumns`（自动 / 2–6 列）；
- 封面按解码后真实宽高比完整显示（Fit、不裁切、无上下留白）；未解码前用 3:4 占位；
- 卡片显示标题、社团、标签、R18 / 含字幕标记；封面左上角显示 RJ 徽标（有 `sourceId` 时），
  点击复制 RJ 号且不触发选中/播放。

### 3.3 收藏与歌单

- 收藏（`GET /review`）：未登录显示「登录 ASMR.ONE」引导；
- 歌单（`GET /playlist/get-playlists`）：id 是 **UUID 字符串**；点击进入
  `GET /playlist/get-playlist-works?id=<uuid>&page=`；
- 系统歌单在展示层映射：`__SYS_PLAYLIST_LIKED` → 「我喜欢的」、
  `__SYS_PLAYLIST_MARKED` → 「我标记的」（传给 API 的仍是原始值）；
- 歌单 Tab 支持「新建歌单」：对话框输入名称（非空、≤50 字），
  `POST /playlist/create-playlist`（privacy=0，works=[]；系统保留名本地拒绝）。

### 3.4 作品详情

- 元信息：标题、社团、声优、标签、评分、发布日期；缺失字段整行隐藏；
- **原站文件夹层级树**：可展开/收起、显示子文件数、保持服务端顺序与空目录；
  `ui.detailFoldersCollapsed` 控制默认收起，`ui.showAllFiles` 控制是否显示图片/PDF/其它文件；
- 点击音频文件立即播放该单曲（只提交这一首）；「播放全部」按拍平顺序整单入队；
- 文件树中已下载文件显示「已下载」标签；「下载全部」按钮按已下载情况显示
  「下载全部（N）」/「下载剩余（N）」/「已全部下载」；
- 详情操作条支持收藏标记（想听 / 在听 / 听过 / 重听 / 搁置）和加入歌单；
- 点封面进入全屏图片预览；点标题复制；点社团 / 声优浏览同社团 / 同声优作品，
  结果页返回按钮显示「返回作品」或「返回浏览」；
- 「加入歌单」浮层内可直接新建歌单，创建成功后把当前作品加入新歌单。

### 3.5 图片 / PDF 查看

- 图片：页面内全屏遮罩 + `ContentScale.Fit` 预览；字节优先播放端口图片缓存，未命中走
  `fetchBytes`（代理与同源鉴权一致）后写缓存；关闭预览释放解码位图；
- PDF / 其它：下载到 `<cache>/temp/` 后 `Desktop.open` 打开；失败 toast「无法打开该文件类型」。

### 3.6 下载与「已下载」

- 详情「下载全部」或目录树每文件「下载」；首次选择目录后记住到 `download.dir`，配置页也可直接填写；
- 保存结构：`<download.dir>/<workId>-<清洗标题>/` 按原 folder 还原；写 `work.json`
  （workId/title/circle/tags/cover/文件与本地路径映射）与 `cover.jpg`；
  单文件下载合并进已有 `work.json`，不丢其它文件；
- 后台 daemon 顺序下载（`asmr-one-download`），可取消；失败列出文件名；
- 「已下载」Tab 完全离线：只读 `work.json`，本地封面、本地详情、目录树、本地音频播放
  （`AsmrPlayback.playLocal`，不经 loopback）、图片预览、PDF 打开、本地字幕歌词注册；
  支持删除下载 / 重新下载与重新扫描；
- 网络失败时提示可切换到「已下载」离线收听。

### 3.7 登录浮层

- 用户名 + 密码（`PasswordVisualTransformation`，不回显、不写日志）+ 错误文案；
- 登录成功 token 写入插件配置 `access.token`（密码不落盘）；已登录显示用户名与登出入口。

### 3.8 返回当前播放

- Header 常驻「返回当前播放」，所有 Tab 可用；
- 解析顺序：`AsmrService.lastPlayedWorkId()` → 宿主当前媒体 id
  （`saltasmr:asmr:<workId>:...` / 旧 `asmr:<workId>:...`）→ 本地下载曲目 id
  （`saltasmr:local:<workId>:<fileId>`）；本地命中优先打开「已下载」本地详情，否则加载在线详情；
- 已在同一详情时重新拉取详情 + 滚动顶部 + toast；加载中按钮显示「加载中…」并禁用；
- 无记录 / 网络失败 / 本地库缺失均 toast 提示，不静默。

### 3.9 媒体身份与封面

- 播放入队时 `HostPlayback` 生成媒体 id `saltasmr:asmr:<workId>:<fileId>:<nonce>`；
  本地播放使用 `saltasmr:local:<workId>:<fileId>`；
- 在线播放封面由插件生成临时 FLAC 封面文件并作为媒体项 path；本地播放依赖音频内嵌标签；
- 所有网络 / IO 在 `Dispatchers.IO` 或后台线程，主线程只做状态更新。

## 4. 登录态播放

- `AsmrService.playWork` 逐首构造 `AsmrMedia` 时调用 `mediaHeadersForUrl(file.url())`：
  - UA / Referer 始终保留；
  - `AsmrApi.mediaHeadersFor(url)` 按「仅 api.asmr.one 同源」策略附加 `Authorization`，
    绝不发给 CDN / raw 域名；
- `AsmrService` 通过 `AsmrService.Api` 的默认 `mediaHeadersFor` + `DefaultApi` 委托调用
  `AsmrApi.mediaHeadersFor`；
- 传输层（`transport/MediaLease`）对非 `api.asmr.one` host 的 `Authorization` 严格拒绝，
  `HostPlayback` 构造租约前还会 `sanitizeHeaders` 兜底丢弃 CDN 的该头；
- native-ui 只负责把正确的头交给媒体层，不直接处理 token。

## 5. 线程与停用清理

| 线程/定时器 | 来源 | daemon | 退出行为 |
| --- | --- | --- | --- |
| `asmr-one-native-ui` | `AsmrPlugin` 原生安装重试 ScheduledExecutor | 是 | `stop()` → `shutdownNativeInstaller()` |
| `asmr-one-ui-retry` | `NativeUi` 导航重试线程池 | 是 | `NativeUi.close()` → `shutdownNow()` |
| `asmr-one-net-N` | `AsmrService` 网络线程池 | 是 | `AsmrService.close()` → `shutdownNow()` |
| `saltasmr-range-*` / `saltasmr-media-cache` | playback / transport | 是 | `AsmrPlayback.close()` 关闭监听、worker、定时器与缓存维护线程 |
| `saltasmr-network-*`（静态） | `net/RequestScope` | 是 | 进程级共享，核心线程空闲回收；不阻止 JVM 退出 |
| `AWT-EventQueue` | 宿主 Compose Desktop / Swing EDT | 宿主共享 | 不属于插件 |
| `AsmrWindow` | 独立预览窗口 | — | 插件运行期不加载 |

`stop()` 顺序：停安装重试定时器 → 移除配置监听 → `NativeUi.close()`（恢复页面 lambda、
关闭 sidebar Hook、停止导航重试）→ `AsmrLyrics.uninstall()` → `SubtitleBridge.reset()` →
`AsmrService.close()`（网络线程池 / 播放端口 / AsmrApi）→ 写线程快照。

`native-ui.log` 的 stop 分节包含：

- `stop: cleanup done, owned=[...], nonDaemon=N`
- `== threads snapshot (plugin stop): alive=..., nonDaemon=..., owned=..., awtLoaded=..., swingTimerLoaded=..., asmrWindowLoaded=...`
- `ownedThreads: ...`、逐个 `thread: <name> daemon=<bool> state=...`、`nonDaemonThreads: ...`

结论：插件创建的线程全部 daemon，停用后线程池均 shutdown；若退出 Salt 后进程仍存活，可根据
`nonDaemonThreads` 判断是宿主托盘 / SMTC / EDT 等而非本插件。

## 6. 配置项（与 `preference_config.json` 一致）

| 键 | 类型 | 默认 | 用途 |
| --- | --- | --- | --- |
| — | button | — | 打开 ASMR.ONE（导航原生页面） |
| — | button | — | 检查运行状态（写 `native-ui.log` + toast） |
| `network.systemProxy` | switch | `true` | 系统代理 |
| `network.domain` | list | `auto` | 自动 / 指定 ASMR.ONE 域名 |
| `network.proxyOverride` | edittext | 空 | 手动代理 `host:port`，留空自动 |
| `catalog.pageSize` | edittext | `"24"` | 每页作品数（1–100） |
| `ui.gridColumns` | list | `auto` | 每行作品数自动 / 2–6 |
| `catalog.source` | list | `create_date` | 默认来源最新 / 热门 |
| `ui.detailFoldersCollapsed` | switch | `true` | 详情目录默认收起 |
| `ui.showAllFiles` | switch | `true` | 目录显示全部文件 |
| `cache.maxMb` | list | `"1024"` | 缓存档位（0 关闭 / -1 无上限 / 其它 MB） |
| — | button | — | 清理缓存 |
| `download.dir` | edittext | 空 | 下载保存目录，留空每次选择 |

配置变化后 `AsmrPlugin` 重建网络客户端 / 播放传输（域名或代理变化时），并通知页面刷新。

## 7. 验证方式

`NativeUiAbiProbe`（不启动 Salt，宿主归档只读 classpath，已加入 `verify.ps1`）：

```powershell
javac --release 25 -encoding UTF-8 -proc:none `
      -cp "build\classes;<hostArchive>" -d build\test-classes-ui `
      src\test\java\io\github\saltasmr\test\NativeUiAbiProbe.java
java -cp "build\test-classes-ui;build\classes;<hostArchive>" `
     io.github.saltasmr.test.NativeUiAbiProbe
```

覆盖：21 个宿主指纹（class 存在 + SHA-256）、页面 lambda 单例 / `_block` / `update`、
侧栏行 / caption / titlebar Hook 目标与参数、度量、Navigator / LocalNavigator、路由构造器、
SaltTheme、原生行 / BasicText / Canvas、Hook API、skiko、诊断日志 / 渲染计数 / 字幕桥 /
AsmrLyrics 定稿 API、路由优先 provider / 状态拆分 / 收藏歌单搜索筛选 / 媒体头门面、
本插件 Java / Kotlin 类与 `NativeUi.verify`。

- **0.2.6 构建：55 Java + 3 Kotlin/Compose + 4 资源 → `plugin-io.github.saltasmr.asmrone-0.2.6.spmod`（759,689 字节 / 741.9 KB），exit 0。**
- **0.2.6 结果：NativeUiAbiProbe 284 / 0；整包 verify PASS 1355 / FAIL 0（HostAbiProbe 142、NativeUiAbiProbe 284、AsmrOffline 394、AsmrApiLive 148、PluginHarnessTest 63 checks 等全部通过）。**

## 8. 未验证 / 风险

1. **真机仍需复查**：日志应确认 `host-config-page` 出现（配置页不被劫持）、
   `render: first composition of 'sidebar-row'` 在重启后仍出现且之后没有意外 `native: closing`。
2. **收藏 / 歌单 / 筛选依赖登录**：未登录显示引导；接口异常时页面提示，不显示假按钮。
3. **歌单 id 是 UUID 字符串**（不是数字）；数字 id 会 400。
4. **页面绑定被 Salt Extend 再次包装**时 `installed=false` 属正常；若 wrapper 被完全替换，
   导航到本路由会显示宿主页面；日志 `openPage: navigate(...) bindingOwned=false` 可辅助判断。
5. **标题栏图标**：当前仅保留侧栏行入口与「返回当前播放」按钮；标题栏 / caption 相关 Hook 未启用。
6. **手动字幕是进程内状态**、不落盘；`AsmrTextFile` / audio 的 hash key 已统一。
7. **音频无时长字段**（ASMR 接口只给大小），详情行显示大小。
8. **Host 版本漂移**：指纹 / 签名不匹配会拒绝安装并写日志，不会错误 Hook。
9. **下载 / 缓存会占用磁盘**：缓存上限可配置，下载目录由用户选择；删除下载会注销本地歌词。
