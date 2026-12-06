# 验证记录（0.2.6）

本文件记录 Salt ASMR One 0.2.6 的验证环境、自动验证项目、真机联调步骤与已知取舍。
构建方法见 `../README.md`，宿主适配细节见 `HOST_ABI_REPORT.md`，原生界面见 `NATIVE_UI.md`。

## 环境事实

| 项目 | 实测值 |
| --- | --- |
| Salt Player | 1.20.0，Steam 渠道 |
| 安装路径 | `C:\Program Files (x86)\Steam\steamapps\common\Salt Player for Windows` |
| 宿主 class 归档 | `app/ffmpeg-x64.dll`（zip） |
| 宿主归档 SHA-256 | `b84d89e497ad379bdb4649b789cf384ced44cd3253cc69815239150f388fd9ac` |
| host profile 匹配 | 与 `host-profiles/windows-steam-1.20.0.properties` / `...-ui.properties` 的指纹一致 |
| 宿主 JVM | 裁剪镜像（仅 `java.base`、`java.desktop`、`java.logging`、`java.xml` 等；无 `java.net.http` / `jdk.httpserver`） |
| 构建 JDK | Temurin 25.0.5.1（`.tools/jdk`，本地） |
| 网络 | 本机访问 ASMR.ONE 与 CDN 需要系统代理；WinINET 代理为 `127.0.0.1:7897` |

## 0.2.6 构建

```
cd D:\DSH\新建文件夹\Salt-Asmr-One
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1
```

- **0.2.6 构建：55 Java + 3 Kotlin/Compose + 4 资源 → `plugin-io.github.saltasmr.asmrone-0.2.6.spmod`（759,689 字节 / 741.9 KB），exit 0。**
- 产物名：`build/libs/plugin-io.github.saltasmr.asmrone-0.2.6.spmod`。
- 打包内容检查项（已核对）：`classes/preference_config.json`、
  `classes/host-profiles/windows-steam-1.20.0.properties`、
  `classes/host-profiles/windows-steam-1.20.0-ui.properties`、`classes/META-INF/extensions.idx`、
  `classes/META-INF/MANIFEST.MF`（`Plugin-Class` / `Plugin-Version: 0.2.6` /
  `Plugin-Provider: GuoMr` / 中文 `Plugin-Description`（含 SPW 表述，UTF-8 折叠已确认宿主可读）/ `Plugin-Open-Source-Url: https://github.com/guobaisanxiu/Salt-Asmr-One` /
  `Plugin-Permissions: class-transform` / `Plugin-Has-Config: true`）。
- 已核对产物不包含宿主或 SPW API 类；class 文件 major=69（Java 25）。

## 0.2.6 自动验证

`./verify.ps1`（含联网探针；离线可用 `-SkipLive`）编译全部测试并依次运行以下探针：
**0.2.6 验证：PASS 1355 / FAIL 0（HostAbiProbe 142、NativeUiAbiProbe 284、AsmrOffline 394、AsmrApiLive 148、PluginHarnessTest 63 checks 等全部通过）。**

| 探针 | 结果 | 覆盖 |
| --- | --- | --- |
| `HostAbiProbe` | 142 / 0 | 宿主 profile/ABI；`PiscesMediaItem` 构造/读回；`BassStreamInterceptor`、`PlaybackController`、`PlaybackService.onPlayerSet`、`PiscesPlayer` 签名；回环 206/416/撤销/过期；头隔离；同 host 重定向、跨 host 502；代理解析与 fail-closed；退出清理线程/端口；媒体磁盘缓存；本地播放 |
| `AsmrJsonContractTest` | 88 / 0 | JSON 转义 / Unicode / BOM / Long 边界 / 非法输入 / 四类资源上限 |
| `AsmrOfflineContractTest` | 394 / 0 | 本地 fixture HTTP：分页、搜索编码、热门 POST、tracks 拍平与完整文件树、错误码 / 超时 / 超大响应、302 跟随、token 同源、收藏 / 歌单 / 标记、搜索筛选、多域名、下载器、RJ / 社团 / 声优 / 创建歌单 |
| `AsmrProxyContractTest` | 37 / 0 | Windows 注册表代理输出解析、`setProxyOverride` 优先级、显式代理真实生效、`detectSystemProxyHostPort()` 只读探测 |
| `AsmrAuthContractTest` | 65 / 0 | 登录请求体 / 头、200/401/403/500、非 JSON、密码不泄漏、`fetchMe`、`logout` |
| `LyricsConverterContractTest` | 55 / 0 | VTT / LRC 向量、标签 / 多行 / 百分秒 / BOM / 非法输入、同目录匹配、Provider / 缓存、PF4J 扩展索引发现 |
| `LyricsManualSelectionContractTest` | 48 / 0 | 手动选择 API、跨目录优先、键形态归一化、清除 / 过期回退、并发 |
| `LyricsLocalOfflineContractTest` | 53 / 0 | 本地歌词注册 / 注销 / 稳定前缀、`toLrc`、优先级、生命周期与并发 |
| `NativeUiAbiProbe` | 284 / 0 | 21 个宿主 UI 类 SHA-256、页面 lambda `_block`、侧栏行 / caption / titlebar Hook 目标与参数、Navigator、路由、SaltTheme、skiko 封面桥、Kotlin 注入类、配置 JSON |
| `AsmrApiLiveProbe` | 148 / 0 | 真实 API：最新 / 搜索 / 热门 / 详情 / 封面 / 媒体 Range / 多域名 / 完整文件树 / 收藏歌单 401 / 下载字段 / RJ 搜索 / 社团声优浏览 / 创建歌单 401 |
| `AsmrLoginLiveProbe` | 15 / 0 | 真实网络错误密码 → 401，异常不含密码 |
| `AsmrLyricsLiveProbe` | 14 / 0 | 真实作品字幕 → 规范 LRC，扩展点链路返回歌词并命中缓存 |
| `PluginHarnessTest` | 63 checks passed | 假 `WorkshopApi` 注入下 start/stop/重复启停、仅 class-transform 权限、无权限降级、配置监听、错误脱敏 |

## 真机装载与联调

1. Salt Player → 创意工坊 → 模组管理 → **导入模组** → 选择
   `plugin-io.github.saltasmr.asmrone-0.2.6.spmod`。
2. 启用，授予 `class-transform`（仅此一项；无 key-bindings / 全局快捷键）。
3. 配置 → **检查运行状态**：应提示原生 UI / 宿主播放接口 / 缓存摘要；详细内容见
   `%APPDATA%\Salt Player for Windows\workshop\data\io.github.saltasmr.asmrone\native-ui.log`。
4. 回到 Salt 主界面，确认侧边栏 ASMR.ONE 图标出现；点击进入原生页面。
5. 先播放一首**本地歌曲**确认播放器正常，再在原生页面选择 ASMR.ONE 作品 → 播放全部：
   Salt 队列应出现该作品的音频并开始播放；验证暂停 / 继续、下一首、拖动进度、封面显示。
6. 验证详情目录树、单曲点播、返回当前播放、收藏 / 歌单、下载与「已下载」离线播放。
7. 断开网络代理再点播放，应给出可读中文错误而不是卡死；恢复代理后点「刷新详情」再播。

**0.2.6 真机结果：待真机联调确认。**

## 尚未验证（必须真机确认）

以下项目只能在 Salt Player 进程内确认，静态探针无法替代：

1. PF4J 真实插件加载器下 `HostProbe` 能否读到宿主 class 资源（隐藏资源会 fail-closed，界面提示「宿主播放接口不可用」）。
2. `BassStreamInterceptor` 动态代理被真实 BASS 引擎调用；`HttpRangeBassStream.create` 返回的 handle 能被 Salt 解码。
3. `setPlaybackQueue` / `addToPlay` 后 Salt 队列与播放页显示、封面、切歌、拖动进度。
4. `onPlayerSet` Hook 与启动重放（`PlaybackStartBindings`）在真实宿主事件序列中的行为。
5. 代理 CONNECT 隧道（`127.0.0.1:7897` 是否为 MITM、是否需要证书信任）；失败时可改用直连或换端口。
6. 长队列后段媒体直链过期（lease 6 小时、无自动续签），需要「重新打开详情后重试播放」。
7. 原生页面登录成功路径、收藏 / 歌单真实数据、下载 / 离线歌词在真机上的完整体验。
8. 与 Salt Extend Online 同时启用时，两者对页面 lambda / 侧栏行的包装能否共存。

## 已知取舍

- 仅针对 Windows / Steam 1.20.0 的混淆名；升级宿主后探针会 fail-closed 而不是猜测调用。
- 插件不包含宿主二进制；所有宿主类来自用户本机安装。
- 宿主适配层派生自 GPL-3.0 的 Salt Extend Online，本项目同以 GPL-3.0 发布。
- 账号 token 由宿主配置保存（明文文件，由宿主负责权限）；密码不落盘。
