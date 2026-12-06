# 插件外壳、配置与独立预览（0.2.7）

本文说明 Salt ASMR One 的插件入口（`AsmrPlugin`）、配置读取（`AsmrConfig`）、运行时服务
（`AsmrService`）与独立预览窗口（`AsmrWindow`）。页面使用说明见 [NATIVE_UI.md](NATIVE_UI.md)；
宿主播放底层见 [HOST_ABI_REPORT.md](HOST_ABI_REPORT.md)。

- 插件 ID：`io.github.saltasmr.asmrone`
- 主类：`io.github.saltasmr.plugin.AsmrPlugin`（`Plugin-Class`）
- 版本：**0.2.7**
- 权限：`class-transform`（页面与播放）；不申请快捷键或曲库权限

## 1. 文件

| 文件 | 作用 |
| --- | --- |
| `plugin/AsmrPlugin.java` | 插件主类：生命周期、页面安装重试、配置监听、配置页静态回调 |
| `plugin/AsmrConfig.java` | 读取 `config.json`：token、代理、域名、分页、缓存、存储目录、下载并发等 |
| `plugin/AsmrService.java` | 网络与播放编排：后台线程、播放端口、封面缓存、下载、本地播放、详情缓存 |
| `plugin/AsmrErrors.java` | 中文错误文案与 URL / token 脱敏 |
| `plugin/AsmrDownloads.java` / `AsmrLocalStore.java` | 下载任务与本地作品索引 |
| `plugin/AsmrLyricsExtension.java` | PF4J 歌词扩展点入口 |
| `nativeui/**`（Java + Kotlin） | ASMR.ONE 页面、侧栏入口、导航、日志与字幕桥 |
| `ui/AsmrWindow.java` | 独立预览窗口（仅预览使用） |
| `resources/preference_config.json` | 配置页 schema（见 §3） |
| `resources/META-INF/extensions.idx` | 声明 `AsmrLyricsExtension` |

## 2. 生命周期

### 2.1 start()

1. 标记启用，记录 `native-ui.log` 起始分节；
2. 创建 `ConfigManager` / `AsmrConfig`，注册 `config.json` 变更监听；
3. 创建 `AsmrService`（网络线程池、播放端口、下载器、详情缓存）；
4. 注入 `AsmrLyrics.Provider`（复用 `AsmrService.detail` / `fetchBytes` / 详情缓存）；
5. 启动页面安装重试（daemon `asmr-one-native-ui`，宿主 UI 就绪前按间隔重试）；
6. toast 启用提示（入口为侧边栏与配置页）。

### 2.2 stop()

顺序：停安装重试定时器 → 移除配置监听 → `NativeUi.close()`（恢复页面、卸载侧栏 Hook、
停止导航重试线程池）→ `AsmrLyrics.uninstall()` → `SubtitleBridge.reset()` →
`AsmrService.close()`（网络线程池 / 播放端口 / `AsmrApi`）→ 写线程快照。`stop()` 可重复调用。

### 2.3 delete() / update()

- `delete()`：toast 提示插件已删除、配置文件由宿主清理；
- `update()`：toast 提示更新后重新启用生效。

### 2.4 配置页静态回调

宿主通过反射调用，方法为公开、静态、无参：

| 回调 | 行为 |
| --- | --- |
| `AsmrPlugin.openWindow()` | 打开 ASMR.ONE 页面；页面未就绪时 toast，原因写 `native-ui.log` |
| `AsmrPlugin.openFallbackWindow()` | 保留的页面入口回调；提示页面入口位置 |
| `AsmrPlugin.openLogin()` | 打开 ASMR.ONE 页面并请求显示登录框 |
| `AsmrPlugin.diagnoseStatus()` | 写 `native-ui.log`（页面、播放接口、缓存、线程信息）并 toast 摘要 |
| `AsmrPlugin.diagnoseHost()` | 检查宿主播放接口并 toast |
| `AsmrPlugin.clearCache()` | 清理媒体缓存并 toast 释放量 |

所有回调内部捕获异常并转为 toast，不向宿主抛出。插件不给 `WorkshopApi.instance` 赋值。

## 3. 配置项

配置页由 `resources/preference_config.json` 声明，用户设置保存在插件数据目录的 `config.json`。

| 配置项 | 键 | 默认 | 说明 |
| --- | --- | --- | --- |
| 打开 ASMR.ONE | — | — | 打开 ASMR.ONE 页面 |
| 检查运行状态 | — | — | 写日志并 toast 摘要 |
| 使用系统代理 | `network.systemProxy` | `true` | 通过系统代理访问 ASMR.ONE |
| ASMR.ONE 域名 | `network.domain` | `auto` | 自动探测或指定域名 |
| 手动代理地址 | `network.proxyOverride` | 空 | `host:port`，留空自动 |
| 每页作品数 | `catalog.pageSize` | `"24"` | 1–100，越界夹取 |
| 每行作品数 | `ui.gridColumns` | `auto` | 自动或 2–6 列 |
| 默认来源 | `catalog.source` | `create_date` | 最新 / 热门 |
| 作品详情目录默认收起 | `ui.detailFoldersCollapsed` | `true` | 目录默认收起 |
| 显示全部文件 | `ui.showAllFiles` | `true` | 显示图片 / PDF 等全部文件 |
| 缓存上限 | `cache.maxMb` | `"1024"` | 0 关闭 / -1 无上限 / 其它 MB 预算 |
| 清理缓存 | — | — | 删除已缓存的音频区间和图片 |
| 存储目录 | `download.dir` | 空 | 作品下载与本地字幕位置，留空每次选择 |
| 同时下载文件数 | `download.concurrency` | `"3"` | 同一作品并行下载文件数（1–5） |

登录 token 保存在 `access.token`（页面内登录成功后写入），密码不落盘。

配置变更监听会重建网络客户端（token / 代理 / 域名变化）、按需重建播放传输，并通知页面刷新。

## 4. AsmrService

- 后台 daemon 线程池 `asmr-one-net-*`；同步方法供后台线程调用，`*Async` 返回 `CompletableFuture`。
- 播放端口懒加载：首次播放 / 诊断时调用 `HostPlayback.open(permission, hooks, upstream)`；
  失败记录原因并下次重试；`close()` 幂等，关闭线程池、`AsmrApi`、播放端口。
- 封面：内存 LRU + 并发去重，解码在后台完成；页面只消费图标。
- 详情缓存：LRU 8 个作品 / 10 分钟，供歌词 Provider 与播放预热复用；防降级保留文件更多的详情。
- 下载：`downloadTo` + `AsmrDownloads` 后台任务，支持并发、进度、取消与临时文件原子替换。
- 本地播放：`AsmrPlayback.playLocal(...)`，不经过 loopback / lease / 在线拦截。
- 能力门面：`supportsFileTree` / `supportsMarks` / `supportsFavorites` / `supportsPlaylists` /
  `supportsDownload` / `supportsLocalPlayback` 等，供页面按接口可用性降级。
- 错误统一经 `AsmrErrors` 脱敏；页面 / 日志不输出 token 或完整媒体地址。

## 5. 独立预览窗口（AsmrWindow）

`AsmrWindow` 用于离线预览与界面开发，不参与插件装配。

```powershell
$root = 'D:\DSH\新建文件夹\Salt-Asmr-One'
& "$root\.tools\jdk\jdk-25.0.5.1+2\bin\java.exe" `
  -Djava.awt.headless=false -Dasmr.preview.autoCloseMs=20000 `
  -classpath "$root\build\classes" io.github.saltasmr.ui.AsmrWindow
```

- 使用内置示例数据（标注“预览模式”），不访问网络、不连接 Salt 宿主；
- `-Dasmr.preview.autoCloseMs=<ms>` 可选：到时自动关闭，便于快速检查；
- 窗口标题「ASMR.ONE · Salt」，1200×760 逻辑像素居中；关闭只隐藏；
- 正式功能与交互以 Salt 内的 ASMR.ONE 页面为准。

![独立预览窗口示意](preview-window.png)

## 6. 构建与验证

- `build.ps1`：产物 `build/libs/plugin-io.github.saltasmr.asmrone-0.2.7.spmod`。
- 0.2.7 构建：60 Java + 3 Kotlin/Compose + 4 资源 → `plugin-io.github.saltasmr.asmrone-0.2.7.spmod`（971,942 字节 / 949.2 KB），exit 0。
- 0.2.7 验证：PASS 1502 / FAIL 0（HostAbiProbe 157、AsmrOfflineContractTest 452、DetailCacheContractTest 47、PluginHarnessTest 63 checks 等全部通过）。
- Manifest：`Plugin-Version: 0.2.7`、`Plugin-Provider: GuoMr`、中文 `Plugin-Description`、
  `Plugin-Open-Source-Url: https://github.com/guobaisanxiu/Salt-Asmr-One`、
  `Plugin-Permissions: class-transform`、`Plugin-Has-Config: true`。

详细项目见 [VERIFICATION.md](VERIFICATION.md)。

## 7. 已知限制与风险

1. 页面依赖宿主内部签名：Salt 1.20.0 的页面与侧栏接口变化时会拒绝安装并写 `native-ui.log`，
   不会错误 Hook。
2. 播放底层依赖真机联调：静态检查不启动 Salt；Hook 实际调用、BASS 解码、封面显示需要真机确认。
3. 网络代理：API 与 loopback 上游两段都需要代理；默认开启系统代理，失败时可填手动代理。
4. 媒体地址时效：过期 / 403 时重新拉取详情；长队列后段可能需要重新点播。
5. 登录 token 明文存宿主配置：由宿主负责文件权限；密码不落盘。
6. 下载 / 缓存占用磁盘：缓存档位可配置，存储目录由用户选择；删除作品时同步注销本地歌词。
7. 多插件共存：页面与侧栏绑定被其它插件再次包装时，本插件页面可能不可见，日志可辅助定位。
