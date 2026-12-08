# Salt ASMR One 交接说明

> 面向接手本项目的下一位 Agent/开发者。本文件是唯一的交接入口，读完即可继续开发。
> 最后更新：2026-12-09，对应版本 **0.2.8（正式版，已发布）**。

## 1. 项目是什么

Salt Player for Windows（SPW）的第三方插件 **Salt ASMR One**（插件 id `io.github.saltasmr.asmrone`），把 ASMR.ONE 集成到 Salt 原生界面：侧边栏入口、浏览/搜索、收藏/歌单、历史浏览、在线与离线播放、字幕歌词、本地字幕、下载等。

- 作者：GuoMr（GitHub `guobaisanxiu`）
- 仓库：<https://github.com/guobaisanxiu/Salt-Asmr-One>
- 许可：GPL-3.0（宿主适配层派生自 Salt Extend Online）
- 用户环境：Windows / Salt Player for Windows **1.20.0**

## 2. 权威路径

| 内容 | 路径 |
| --- | --- |
| **源码仓库（唯一真实来源）** | `D:\dsh-Salt-Asmr-One` |
| 构建产物 | `build\libs\plugin-io.github.saltasmr.asmrone-0.2.8.spmod` |
| JDK（构建用） | `.tools\jdk\jdk-25.0.5.1+2` |
| 宿主安装 | `C:\Program Files (x86)\Steam\steamapps\common\Salt Player for Windows\app\ffmpeg-x64.dll`（宿主 class 归档） |
| 插件数据目录 | `%APPDATA%\Salt Player for Windows\workshop\data\io.github.saltasmr.asmrone\` |
| 插件日志 | 同上 `native-ui.log`（512KB 轮转 `.1`） |
| 宿主日志 | `%APPDATA%\Salt Player for Windows\logs.txt` |
| 参考实现 | `D:\dsh-Salt-Asmr-One\references\Salt-Extend-Online-main`（GPL-3.0，宿主适配/插件 API 用法参考） |
| 参考实现 | `D:\dsh-Salt-Asmr-One\references\Yuro-main`（Flutter ASMR.ONE 客户端，API/字段参考） |

用户机器的存储/下载目录由配置 `download.dir` 决定（测试机示例：`E:\Music\ASMR ONE`）。


## 2.1 目录布局（2026-12-09 迁移后）

```
D:\dsh-Salt-Asmr-One\              ← 仓库根目录（git 根，直接在此构建）
├─ .git\  .tools\（JDK/Kotlin） build\  cache\  docs\  src\  tools\
├─ build.ps1  verify.ps1  README.md  LICENSE  .gitignore
├─ references\
│  ├─ Salt-Extend-Online-main\     ← 宿主适配/插件 API 参考（GPL-3.0）
│  └─ Yuro-main\                   ← ASMR.ONE Flutter 客户端参考
└─ archive\                        ← 旧源码 zip/旧目录备份（可随时删除）
```

> 旧路径 `D:\DSH\新建文件夹\...` 已清空并废弃，所有路径以本文件为准。
## 3. 当前状态（勿重复劳动）

- 版本 **0.2.8 正式版已构建、全量验证、提交推送、GitHub Release 已发布**（含安装包，digest `sha256:21438e8d…`）。
- git：`main` 为 0.2.8 最新提交（含交接文档），tag `v0.2.8` 已推送，远端已同步。
- 构建：`build.ps1` exit 0，**60 Java + 5 Kotlin/Compose + 4 资源**，产物 **999,482 字节（976.1 KB）**，SHA-256 `21438e8d5ec5909c5817554cb7203252b7f55290631ec8c9ba0398d76f2ceb54`。
- 验证：`verify.ps1` **PASS 1642 / FAIL 0**（含真实网络 live 探针）。
- 版本规则（用户明确要求）：
  - **正式版**：`0.2.6 → 0.2.7 → 0.2.8 → 0.2.9 → 0.3 …`
  - **非正式版**：`0.2.8` 之后是 `0.2.9-v1`、`0.2.9-v2`…（末位 9 后进位）
  - 用户没说“正式版”时一律用 `-vN`；用户说“设为正式版”才去掉后缀。
  - 同一版本号未发布前，可直接重构建覆盖（用户常要求“不改版本号重新构建”）。

## 4. 构建 / 验证 / 发布

构建与验证命令（必须由 Lead/主控执行，避免并发构建冲突）：

```powershell
cd "D:\dsh-Salt-Asmr-One"
# 建议先删除 build\classes、build\test-classes，避免旧 class 残留（曾有 AsmrAgeStats 残留误报）
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File .\verify.ps1   # 离线可加 -SkipLive
```

要点：

- `build.ps1` 是 **UTF-8 with BOM**（含中文，PowerShell 5.1 必须），编辑后务必保留 BOM。
- 构建期间不能有其它 java 进程占用 `build/classes`，否则清理失败。
- 产物命名：`plugin-io.github.saltasmr.asmrone-<version>.spmod`（非正式版含 `-vN`）。
- `verify.ps1` 的探针列表在文件顶部；新增测试套件要加进去。
- 发布：commit → push `main` → `git tag vX.Y.Z` → push tag → GitHub Release 上传 **只上传 `.spmod`**。
- 本仓库 **不要提交源码 zip**；用户明确说过“源码就是仓库文件夹”，每次只发安装包。
- 用户机器 GitHub 直连会被重置；本仓库已配置本地代理：
  `git config http.proxy http://127.0.0.1:7897`、`git config https.proxy http://127.0.0.1:7897`（端口变了要改/删）。

## 5. 对外行为/用户偏好（务必遵守）

- 插件只支持 **Windows + SPW 1.20.0**；不要做独立 Swing 窗口（Swing 仅留 `AsmrWindow` 预览开发用）。
- 权限只要 `class-transform`；不要加 key-bindings/曲库权限。
- UI 全部在 Salt 原生界面内（Compose 注入 + 路由），界面中文。
- 文档（README/docs）面向普通用户：只写“能做什么”，不要开发措辞（新增/修复/根因/避免/内部版本号 vN 等），首版对外是 **0.2.6**。
- 用户反馈以“版本 + 现象 + 日志”形式给出；优先看 `native-ui.log` 与复现路径，不要凭猜。
- 用户经常要求“同版本号重新构建覆盖”，做完直接给新包 + SHA-256；不要擅自升版本。
- 用户会点名删除无用功能（如“播放选中”“标记进度”），删除要连参数/调用点/文档一起清干净并 grep 验证 0 残留。

## 6. 代码结构地图（`src/main`）

- `java/io/github/saltasmr/`
  - `plugin/AsmrPlugin.java` 入口/生命周期/配置/歌词 Provider 接线；`AsmrService.java` 运行时服务（页面数据、播放端口、下载、历史、详情缓存、收藏/歌单 API 门面）；`AsmrConfig.java` 配置读取；`AsmrDownloads.java` 下载管理（并行、保存、字幕选择、资源管理器）；`AsmrLocalStore.java` 已下载 `work.json` 读写（`LocalWork` 含 sourceId/nsfw/ageCategory/dlCount/price/duration，旧文件兼容）；`AsmrSubtitleStore.java` 本地字幕存储（`subtitles/<RJ或workId>/<audioKey>.lrc` + `index.json`）；`AsmrHistoryStore.java` 历史浏览（`history.json`，limit=0 不记录）；`AsmrErrors.java` 错误脱敏；`AsmrAgeStats` 已删除（勿恢复）。
  - `asmr/`：`AsmrApi.java`（HTTP/多域名/代理/重试/Range 下载/收藏/歌单）、模型 record（`AsmrWork` 20 组件，含 price/ageCategory/duration，保留 19/17/13 参兼容构造器）。
  - `host/`：`HostProbe`（反射 ABI）、`HostPlayback`（在线播放用封面 FLAC + loopback Range；本地播放 `LocalPlaybackPlan` + `NativeLocalStreamFactory`）、`HostStreamAdapter`、`StreamBinding`、`LocalFileRanges`、`LocalPlaybackPlan` 等。
  - `transport/`：`LoopbackRangeServer`、`MediaLease`、`MediaDiskCache`、`UpstreamProxy`。
  - `media/AsmrLocalTrack`、`playback/AsmrPlayback`（门面）。
  - `lyrics/AsmrLyrics.java`（媒体 id 解析、自动/手动字幕、跨目录同名回退、VTT→LRC、本地注册歌词、详情缓存复用）+ `plugin/AsmrLyricsExtension.java`（PlaybackExtensionPoint，onAfterLoadLyrics）。
  - `nativeui/`：`NativeUi`（宿主 UI 反射 API）、`AsmrUiState`（门面）、`NativeUiLog`（日志，`VERSION` 与版本号同步）、`NativeUiCache`、`SidebarBridge`、`SubtitleBridge`；Kotlin：`AsmrPage.kt`（~7900 行，全部页面/组件）、`AsmrFormat.kt`（纯函数：排序项/年龄/价格/时长/收藏文案/跳转 clamp）、`AsmrStatus.kt`（状态序列号/toast 节流纯函数）、`AsmrNativeContent.kt`、`AsmrSidebarContent.kt`。
- `resources/`：`preference_config.json`（15 项配置）、`host-profiles/*.properties`、`META-INF/extensions.idx`。
- `test/java/io/github/saltasmr/test/`：HostAbiProbe、AsmrJson/Offline/Proxy/Auth ContractTest、LyricsConverter/ManualSelection/LocalOffline/DetailCache ContractTest、NativeUiAbiProbe、AsmrApiLiveProbe、AsmrLoginLiveProbe、AsmrLyricsLiveProbe、PluginHarnessTest、AsmrTestSupport。

## 7. 关键实现与坑（血泪经验）

### Compose/Kotlin
- K2 + Compose 编译器插件有后端崩溃：`CompilationException: Couldn't inline method call`。已踩过的触发写法：`synchronized { ... }` lambda 内调用、`getOrPut {}`、循环里 `filter{}`/`sumOf{}`/`groupBy{}` 内联链、循环捕获 `var`。**一律用显式 `for/while` + 显式 HashMap**；崩溃时把函数名报出来、按此改写。
- 给 Tab 枚举加新值时，检查所有 `when (tab)` 是否穷尽。
- `ui.text(...)` 的宿主签名需要 4 参（文本/Modifier/style/`currentComposer`），漏了会编译错。
- 用 PowerShell 对 `.kt`/`.java` 做 Get/Set-Content 往返会破坏中文/引号/BOM；一律用编辑工具或 `[IO.File]::ReadAllText/WriteAllText`（UTF-8 no BOM，`.ps1` 用 BOM）。
- 任何列表页分页/详情状态新增后，检查 `detailOriginTab`/scope 返回路径。

### 宿主
- 宿主 1.20.0 的 class 都在 `ffmpeg-x64.dll`（zip）；反编译/Javap 可直接 `-classpath` 该文件。
- 歌词扩展点调用顺序：`updateLyrics → onBeforeLoadLyrics → (Cast/TagParser) → onAfterLoadLyrics`；`onAfterLoadLyrics` 返回 LRC 字符串。
- 在线播放靠“封面 FLAC 技巧”：`PiscesMediaItem.path` 指向封面 FLAC，宿主读封面；音频由 `BassStreamInterceptor` + 本机 loopback Range 服务提供。本地播放用 `LocalPlaybackPlan`（cover.flac + 本地文件绑定/BASS 文件流），完全离线。
- 媒体 id 约定：在线 `saltasmr:asmr:<workId>:<fileId>:<nonce>`；本地 `saltasmr:local:<workId>:<index>`。歌词扩展与“返回当前播放”都依赖它。
- 本地播放如果 `path` 直接给 mp3，宿主可能从标签读到空歌词而跳过扩展回调 → 必须走封面 FLAC 方案。

### ASMR.ONE API（实测结论）
- 列表端点 `pagination.{currentPage,pageSize,totalCount}`，其中 page/pageSize 是 JSON 数字（曾用 firstString 解析导致回退请求值，已修）。
- **服务端不支持 R18 过滤**：`nsfw/r18/adult…` 参数全部被忽略（totalCount 不变）。`order=nsfw&sort=asc` 只是“全年龄优先排序”（并非过滤）；v22 的“全年龄模式”已按用户要求整体删除。
- `order` 支持：`create_date/release/dl_count/price/rate_average_2dp/nsfw/random` 等；搜索接口对非法 order 会 400（`AsmrService.orderedPage` 做了兼容）。
- 收藏 = `PUT /review` body `{work_id,rating,review_text,progress}`，progress 白名单 `marked/listening/listened/replay/postponed`；读取收藏状态 `GET /works/{id}?v=2`（需登录）；**取消收藏 = `DELETE /review?work_id=<id>`**（query 参数，不是路径段；错误写法会 404 `Cannot DELETE /api/review/{id}`）。依据：asmr.one 前端 `app.js` 的 `delete("/api/review",{params:{work_id}})`。
- `detail` 直接 `GET /works/{id}` 需登录；一般靠列表缓存 meta；没有缓存时合成最小元数据（price/ageCategory/duration 可能缺失）。
- 网络偶发 `Remote host terminated the handshake`（TLS 瞬断）：`detail()` 3 次重试 + auto 域名回退；列表 GET 在 `executeApi` 层 1 次重试；`fetchBytes` 1 次；`downloadTo` 3 次；POST/PUT/DELETE 不自动重试。
- 真实网络探针需要本机代理 `127.0.0.1:7897`（系统代理/手动代理配置见插件设置）。

### 数据/存储
- 下载目录结构：`<存储目录>/<workId>-<标题>/<原文件夹层级>/...` + `work.json` + `cover.jpg`；部分下载保持原层级。
- 本地字幕：`<存储目录>/subtitles/<RJ或workId>/<audioKey>.lrc` + `index.json`。
- 历史：插件配置目录 `history.json`；条数配置 `ui.historyLimit`（0=不记录）。
- 旧下载 `work.json` 缺 duration/price/等字段时按默认值回退（duration=-1 不显示时长）。

## 8. 已完成功能（0.2.6 → 0.2.8 概览）

- 原生侧边栏/页面/详情/目录树/在线播放/Loopback 中继；登录、收藏、歌单、标记（标记 UI 已删，API 保留）
- 下载（并行、合并进度卡片、断点续传、离线播放）、本地字幕（上传/批量/管理/播放注册）、历史浏览、缓存/代理/多域名
- 字幕歌词：自动匹配（同目录 + 跨目录同名回退）、手动选择、本地注册
- 0.2.7：历史浏览、本地字幕、本地播放封面、下载进度合并/动画、本地详情增强、存储目录改名、文件层级
- 0.2.8：收藏浮层与勾选取消、标签关联搜索、详情信息（销量/价格/年龄/含字幕/时长）、六项排序与方向规则、浏览单行控制行 + 跳转按钮前置、分页总数修复、筛选折叠且按 Tab 隔离、卡片发售日期/声优行/年龄分级/时长、列表请求瞬态重试、删除播放选中/标记进度、取消收藏 404 修复

## 9. 待验证 / 未完成（接手后优先确认）

1. **取消收藏真实账号验证**：接口已按官方前端修正为 `DELETE /review?work_id=`，匿名 401 正常；尚未用真实账号确认删除成功、收藏 Tab 消失。
2. **歌词偶发不显示**：用户环境曾出现 TLS 瞬断 + 详情缓存污染；已加详情缓存防降级、跨目录同名匹配、网络重试，但用户未最终确认；0.2.7 Release 备注提到“与某些插件冲突导致歌词不显示”的环境因素。
3. **本地播放封面/BASS 本地文件流**：探针通过，真机只在部分机器确认；若用户反馈本地播放没封面/没歌词，优先查 `playLocalWork` 是否传入 `coverJpeg`、`LocalPlaybackPlan` 是否走封面 FLAC 分支。
4. **旧下载数据**：0.2.7 之前下载的作品缺 duration 等新字段，旧 `work.json` 回退默认值；如用户要求，可考虑迁移/重扫。
5. 本地字幕/历史/下载的边界场景（作品被删、重名、部分下载）继续按用户反馈补。
6. 文档里的构建/验证数字要随每次发布回填；Release notes 用中文、面向用户。

## 10. 接手后的第一步建议

1. `cd D:\dsh-Salt-Asmr-One && git status` 确认干净、`git log --oneline -3` 确认在最新 0.2.8 提交。
2. 读 `README.md` + `docs/VERIFICATION.md` + 本文件；需要细节时看 `docs/ASMR_API.md`、`docs/AUTH_LYRICS.md`、`docs/HOST_ABI_REPORT.md`、`docs/NATIVE_UI.md`。
3. 跑一次 `verify.ps1` 确认环境（JDK/宿主/代理正常，PASS 1642 左右）。
4. 等用户新反馈；改动前先定位到具体文件/函数，改完 `build.ps1` + `verify.ps1`，交付 `.spmod` + SHA-256，用户确认后再 commit/tag/release。
