# Salt ASMR One

> 当前版本：**0.2.6**（v11）
> 在 [Salt Player](https://saltplayer.com/) 里浏览、搜索并播放 [ASMR.ONE](https://asmr.one/) 的音声作品。

插件把 ASMR.ONE 集成到 **Salt 原生界面**：侧边栏出现 ASMR.ONE 图标入口，点击进入插件自己的
原生 Compose 页面（不再弹出独立窗口）；支持账号登录、收藏 / 歌单、下载与离线、ASMR.ONE 字幕歌词。
选中音频后交给 **Salt 自己的原生播放队列**播放——音量、音效、播放页、封面、歌词与队列行为都沿用 Salt。

> 平台：Salt Player for Windows **1.20.0**（Steam 渠道）。插件依赖宿主内部播放与 UI 接口，其他版本
> 可能不可用；原生界面不可用时只 toast 提示（原因写入 `native-ui.log`）。

## 功能

| 功能 | 说明 |
| --- | --- |
| 原生界面入口 | Salt 侧边栏新增 ASMR.ONE 图标，进入原生 Compose 页面；跟随宿主深浅色主题，配置页「打开 ASMR.ONE」也可导航（仅 class-transform 权限，无全局快捷键） |
| 作品浏览 | 最新 / 热门列表，分页（上一页 / 下一页 + 输入页码跳转）、网格自适应列数、封面异步解码与真实宽高比展示、R18 客户端过滤与自动补页 |
| 关键词搜索 | 支持作品名 / 社团 / 声优 / RJ 号；排序（最新 / 发售 / 下载 / 评分）、方向、仅字幕筛选；中文输入法组词不被打断 |
| 作品详情 | 标题、社团、声优、标签、评分、发布信息、原站文件夹层级树；点击音频单曲播放，「播放全部」按拍平顺序整单；点社团 / 声优浏览同社团 / 同声优作品 |
| 账号登录 | 页面内用户名 + 密码登录（`POST /auth/me`），token 保存在插件配置中，密码不落盘、不进日志；支持登出 |
| 收藏与歌单 | 收藏 / 标记（想听 / 在听 / 听过 / 重听 / 搁置）、加入 / 移出歌单、新建歌单；系统歌单显示为「我喜欢的」「我标记的」 |
| 下载与离线 | 详情「下载全部」或单文件下载，按原文件夹结构保存并写 `work.json`；支持多任务同时下载（并发数可配置 1–5，超出排队）与批量勾选下载；「已下载」Tab 完全离线浏览、播放本地音频、查看图片 / PDF、显示本地字幕歌词；支持按文件删除或删除整个作品 |
| 媒体缓存 | 音频区间与图片共用预算，档位 0 / 250MB / 500MB / 1GB / 2GB / 4GB / 8GB / 无上限，LRU 淘汰；显示占用并支持一键清理 |
| 图片预览 | 详情图片全屏预览：同一文件夹内左右切换（右侧竖排按钮 / 键盘 ← → / 鼠标滚轮，显示 i/n 计数），底部避让胶囊播放条 |
| 界面细节 | 深色 / 浅色主题自适应；输入框高对比、固定区与滚动区分隔线；下载进度只在「已下载」页显示 |
| 字幕歌词 | 作品带 `.vtt` / `.lrc` 字幕时自动转换为 LRC，经 `onAfterLoadLyrics` 显示在 Salt 原生歌词页；支持手动选择字幕与离线本地歌词 |
| 原生播放 | 「播放全部」「播放选中」把音频写入 Salt 原生队列，使用 Salt 的音量 / 音效 / 播放页 / 下一首；下载作品可直接本地文件入队 |
| 多域名与代理 | 支持 asmr.one / asmr-100.com / asmr-200.com / asmr-300.com 自动探测与故障切换；系统代理 / 手动代理，API 与回环上游链路分别注入 |
| 隐私 | 只在本机 `127.0.0.1` 随机端口做 Range 中继；`Authorization` 只发给 `api.asmr.one` 同源请求，CDN 永不携带；日志不打印 token 与媒体 URL |
| 共存 | 独立 Plugin ID，可与 Salt Extend Online 等其他插件同时启用 |

## 工作原理

```
Salt 原生界面 (Compose)
  └─ 侧边栏/页面 lambda Hook（CLASS_TRANSFORM）─► 插件原生页面（浏览 / 详情 / 下载 / 登录）
        │
        └─搜索/详情─► ASMR.ONE API (https://api.<domain>/api)
              │
              └─播放─► HostPlayback ─► 构造 PiscesMediaItem + 注册私有路径
                                      ─► PlaybackController.setPlaybackQueue / addToPlay
                                      ─► Salt 打开媒体 → BassStreamInterceptor Hook
                                      ─► LoopbackRangeServer(127.0.0.1) ──Range──► ASMR.ONE CDN
```

官方 SPW Workshop API 只提供播放控制，不提供在线媒体装载，因此播放链路使用宿主内部的
`PlaybackController`、`PlaybackService.onPlayerSet` 与 `BassStreamInterceptor`，通过
`CLASS_TRANSFORM` 权限注册 Hook 并反射调用。宿主类不随插件分发，编译期仅从本机安装取 classpath。

## 构建

需要 **JDK 25** 与本机已安装的 Salt Player for Windows 1.20.0：

```powershell
./build.ps1
# 产物：build/libs/plugin-io.github.saltasmr.asmrone-0.2.6.spmod
```

脚本从 `app/*.cfg` 的 `app.classpath` 找到宿主 class 归档（`app/ffmpeg-x64.dll`，实为 class 压缩包）
作为编译期 classpath，产物只包含本插件自己的类与资源。编译 Java 后由 `verify.ps1` 中的同一
JDK 编译并运行全部探针；Kotlin / Compose 页面由 build 脚本调用 K2JVMCompiler 编译。

验证（宿主 ABI 静态校验、原生 UI ABI、ASMR.ONE 真实 API、离线契约、回环 Range、插件外壳）：

```powershell
./build.ps1
./verify.ps1            # 含联网探针；离线可用 -SkipLive
```

> **0.2.6 构建：55 Java + 3 Kotlin/Compose + 4 资源 → `plugin-io.github.saltasmr.asmrone-0.2.6.spmod`（759,689 字节 / 741.9 KB），exit 0。**
> **0.2.6 验证：PASS 1355 / FAIL 0（HostAbiProbe 142、NativeUiAbiProbe 284、AsmrOffline 394、AsmrApiLive 148、PluginHarnessTest 63 checks 等全部通过）。**

## 安装

1. 打开 Salt Player：**创意工坊 → 模组管理 → 导入模组**
2. 选择 `build/libs/plugin-io.github.saltasmr.asmrone-0.2.6.spmod`
3. 打开该 Mod 的操作菜单 → **启用**，授予权限：
   - `class-transform`（播放与 Hook，必需；无 key-bindings / 全局快捷键）
4. 重启 Salt Player；侧边栏出现 ASMR.ONE 图标，点击进入原生页面
   （配置页「打开 ASMR.ONE」按钮同样可用；无全局快捷键）

## 配置项

配置页分组标题为「ASMR.ONE」，所有配置保存在插件数据目录的 `config.json`：

| 配置 | 键 | 默认 | 说明 |
| --- | --- | --- | --- |
| 打开 ASMR.ONE | — | — | 导航到原生页面 |
| 检查运行状态 | — | — | 写 `native-ui.log`（原生 UI / 宿主播放接口 / 缓存 / 线程快照）并 toast 摘要 |
| 使用系统代理 | `network.systemProxy` | `true` | 通过系统代理访问 ASMR.ONE；无系统代理时自动直连 |
| ASMR.ONE 域名 | `network.domain` | `auto` | 自动探测或指定 asmr.one / asmr-100.com / asmr-200.com / asmr-300.com |
| 手动代理地址 | `network.proxyOverride` | 空 | 格式 `127.0.0.1:7897`，留空自动 |
| 每页作品数 | `catalog.pageSize` | `"24"` | 每页显示的作品数量（1–100） |
| 每行作品数 | `ui.gridColumns` | `auto` | 自动或固定 2–6 列 |
| 默认来源 | `catalog.source` | `create_date` | 最新 / 热门 |
| 作品详情目录默认收起 | `ui.detailFoldersCollapsed` | `true` | 进入作品时目录默认收起 |
| 显示全部文件 | `ui.showAllFiles` | `true` | 目录中显示图片、PDF 等全部文件 |
| 缓存上限 | `cache.maxMb` | `"1024"` | 本地缓存上限；「不缓存」表示关闭，无上限不自动清理 |
| 清理缓存 | — | — | 删除已缓存的音频和图片 |
| 下载目录 | `download.dir` | 空 | 作品下载保存位置，留空每次选择 |
| 同时下载数 | `download.concurrency` | `"3"` | 同时下载的任务数量（1–5） |

登录 token 保存在 `access.token`（页面内登录成功后写入），密码不落盘。

## 验证状态

**0.2.6 构建：55 Java + 3 Kotlin/Compose + 4 资源 → `plugin-io.github.saltasmr.asmrone-0.2.6.spmod`（759,689 字节 / 741.9 KB），exit 0。**
**0.2.6 验证：PASS 1355 / FAIL 0（HostAbiProbe 142、NativeUiAbiProbe 284、AsmrOffline 394、AsmrApiLive 148、PluginHarnessTest 63 checks 等全部通过）。**

本版本包含的验证探针（具体数字以最终 `verify.ps1` 输出为准）：

- 宿主播放 ABI：`HostAbiProbe`（宿主 profile 指纹、媒体项 / 队列 / 拦截器 / 启动回调签名、回环 Range、代理、登录鉴权、退出清理、媒体缓存、本地播放）
- 宿主 UI ABI：`NativeUiAbiProbe`（21 个宿主 UI 类指纹、页面 lambda / caption / 侧栏行 Hook 目标与参数、Navigator、路由、SaltTheme、skiko 封面桥、Kotlin 注入类）
- ASMR.ONE：`AsmrApiLiveProbe`、`AsmrLoginLiveProbe`、`AsmrLyricsLiveProbe`（真实 API / 登录 401 / 字幕转 LRC）
- 离线契约：`AsmrJsonContractTest`、`AsmrOfflineContractTest`、`AsmrProxyContractTest`、`AsmrAuthContractTest`、`LyricsConverterContractTest`、`LyricsManualSelectionContractTest`、`LyricsLocalOfflineContractTest`
- 插件外壳：`PluginHarnessTest`（生命周期、仅 class-transform 权限、无权限降级、配置监听、错误脱敏）
- 真机：按 `docs/VERIFICATION.md` 的联调步骤在 Salt 1.20.0 内导入、启用并验证播放与页面交互；0.2.6 真机结果以真机联调为准

详细矩阵与联调步骤见 [验证记录](docs/VERIFICATION.md)；宿主适配见 [HOST_ABI_REPORT](docs/HOST_ABI_REPORT.md) 与 [NATIVE_UI](docs/NATIVE_UI.md)。

## 已知限制

- 仅针对 **Windows / Steam 1.20.0** 的宿主 ABI / UI 编写；宿主升级后内部混淆名可能变化，插件会拒绝装配并提示，而不是产生未定义行为。
- 原生 UI 注入依赖宿主页面 lambda 与侧栏组件；若与其他同样注入 UI 的插件冲突，可能只显示部分入口，此时可查看 `native-ui.log` 定位。
- ASMR.ONE 返回的媒体地址是带日期路径的 CDN 直链，可能随站点策略变化；播放失败时重新拉取作品详情即可获得新地址。
- 服务端没有 R18/NSFW 过滤参数（参数被静默忽略），R18 关闭时由客户端过滤并自动补页。
- 音质 / 格式取决于作品本身与 Salt 的解码器（WAV / MP3 / FLAC 等由宿主内核处理）。
- 歌词来自作品自带 `.vtt` / `.lrc` 字幕；`.txt` 台本没有时间轴，不会显示为歌词。
- 仅供个人以 ASMR.ONE 允许的方式收听内容；请遵守站点条款与当地法律。

## 许可与致谢

本项目以 **GPL-3.0** 发布。

- 宿主适配层（队列注入、流拦截、回环 Range 传输）派生自 [Salt Extend Online](https://github.com/YGHFv/Salt-Extend-Online)（GPL-3.0），已按 GPL-3.0 保留同许可。
- ASMR.ONE 协议参考 [Yuro](https://github.com/asmroneapp/Yuro)（CC BY-NC-SA 4.0，仅作为接口行为参考，未复制其代码）。
- Salt Player 与 SPW Workshop API 版权归 Moriafly；本仓库不包含宿主或官方 API 的二进制。
