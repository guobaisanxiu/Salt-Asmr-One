# 验证记录

本文件记录 Salt ASMR One **0.2.8** 的验证环境、验证项目和真机联调步骤。构建方法见
`../README.md`，宿主适配见 `HOST_ABI_REPORT.md`，页面使用说明见 `NATIVE_UI.md`。

## 环境

| 项目 | 值 |
| --- | --- |
| Salt Player | 1.20.0，Steam 渠道 |
| 安装路径 | `C:\Program Files (x86)\Steam\steamapps\common\Salt Player for Windows` |
| 宿主 class 归档 | `app/ffmpeg-x64.dll`（zip） |
| 宿主归档 SHA-256 | `b84d89e497ad379bdb4649b789cf384ced44cd3253cc69815239150f388fd9ac` |
| host profile | 与 `host-profiles/windows-steam-1.20.0.properties` / `...-ui.properties` 的指纹一致 |
| 宿主 JVM | 裁剪镜像：`java.base`、`java.desktop`、`java.logging`、`java.xml` 等 |
| 构建 JDK | Temurin 25.0.5.1（`.tools/jdk`） |
| 网络 | 访问 ASMR.ONE 与 CDN 需要代理；本机 WinINET 代理为 `127.0.0.1:7897` |

## 构建

```
cd D:\DSH\新建文件夹\Salt-Asmr-One
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1
```

- 产物：`build/libs/plugin-io.github.saltasmr.asmrone-0.2.8.spmod`。
- 打包内容：`classes/preference_config.json`、`classes/host-profiles/windows-steam-1.20.0.properties`、
  `classes/host-profiles/windows-steam-1.20.0-ui.properties`、`classes/META-INF/extensions.idx`、
  `classes/META-INF/MANIFEST.MF`。
- Manifest：`Plugin-Class`、`Plugin-Version: 0.2.8`、`Plugin-Provider: GuoMr`、
  `Plugin-Permissions: class-transform`、`Plugin-Has-Config: true`、中文描述与开源地址。
- 产物只包含插件自己的类与资源，不包含宿主或 SPW API 类；class 文件 major=69（Java 25）。
- **0.2.8 构建：60 Java + 5 Kotlin/Compose + 4 资源 → `plugin-io.github.saltasmr.asmrone-0.2.8.spmod`（999,482 字节 / 976.1 KB），exit 0。**

## 验证项目

`./verify.ps1` 编译并运行以下检查；含联网检查，离线可用 `-SkipLive`。
**0.2.8 验证：PASS 1642 / FAIL 0（HostAbiProbe 157、AsmrOfflineContractTest 540、DetailCacheContractTest 47、PluginHarnessTest 63 checks 等全部通过）。**

| 检查 | 结果 | 覆盖 |
| --- | --- | --- |
| `HostAbiProbe` | 157 / 0 | 宿主 profile / ABI；媒体项、队列、拦截器、启动回调签名；回环 Range；代理；登录鉴权；退出清理；媒体缓存；本地播放与本地播放封面 |
| `AsmrJsonContractTest` | 88 / 0 | JSON 转义、Unicode、BOM、Long 边界、非法输入、资源上限 |
| `AsmrOfflineContractTest` | 540 / 0 | 分页、搜索编码、热门请求、tracks 拍平与完整文件树、错误与超时、token 同源、收藏 / 歌单 / 标记、筛选、多域名、下载器、RJ / 社团 / 声优 / 创建歌单、详情重试与域名回退 |
| `AsmrProxyContractTest` | 37 / 0 | Windows 注册表代理解析、手动代理优先级、显式代理生效、系统代理探测 |
| `AsmrAuthContractTest` | 65 / 0 | 登录请求与响应、401/403/500、非 JSON、密码不泄漏、登录态校验、登出 |
| `LyricsConverterContractTest` | 63 / 0 | VTT / LRC 转换、标签、多行、时间格式、BOM、同目录匹配、扩展点与缓存 |
| `LyricsManualSelectionContractTest` | 49 / 0 | 手动选择字幕、跨目录优先、键形态归一化、清除与回退、并发 |
| `LyricsLocalOfflineContractTest` | 53 / 0 | 本地歌词注册 / 注销、稳定键、`toLrc`、优先级、生命周期、并发 |
| `DetailCacheContractTest` | 47 / 0 | 作品详情短期缓存：命中、过期、LRU、并发、播放预热、网络失败时复用缓存 |
| `NativeUiAbiProbe` | 336 / 0 | 宿主 UI 类指纹、页面与侧栏注入目标、导航、主题、封面桥、插件 Kotlin/Java 类与配置 |
| `AsmrApiLiveProbe` | 165 / 0 | 真实 API：列表、搜索、热门、详情、封面、媒体 Range、多域名、文件树、收藏 / 歌单、下载字段、RJ、社团、声优、创建歌单 |
| `AsmrLoginLiveProbe` | 15 / 0 | 真实网络错误密码返回 401，异常不含密码 |
| `AsmrLyricsLiveProbe` | 14 / 0 | 真实作品字幕转 LRC、歌词扩展点链路与缓存 |
| `PluginHarnessTest` | 63 checks passed | 假宿主下的启停、权限降级、配置监听、错误脱敏、播放端口失败重试、关闭幂等 |

## 真机联调

1. Salt Player → 创意工坊 → 模组管理 → 导入模组 → 选择
   `plugin-io.github.saltasmr.asmrone-0.2.8.spmod`。
2. 启用插件，授予 `class-transform`。
3. 配置页点击「检查运行状态」，确认页面、播放接口和缓存信息；详细内容见
   `%APPDATA%\Salt Player for Windows\workshop\data\io.github.saltasmr.asmrone\native-ui.log`。
4. 回到 Salt 主界面，从侧边栏 ASMR.ONE 图标进入页面。
5. 先播放一首本地歌曲确认 Salt 播放器正常，再在 ASMR.ONE 页面播放作品：
   队列应出现曲目并开始播放，可暂停 / 继续、下一首、拖动进度、显示封面。
6. 检查详情目录树、单曲播放、播放全部、返回当前播放、收藏 / 歌单、下载与已下载离线播放。
7. 断开代理后播放应显示可读中文错误；恢复代理后刷新详情再播放。
- **0.2.8 真机结果：待真机确认。**

## 尚未验证

以下项目需要在 Salt Player 进程内确认：

1. 真实插件加载器下宿主类资源可读、Hook 实际生效、BASS 引擎实际解码。
2. Salt 队列与播放页显示、封面、切歌、拖动进度的实际体验。
3. 代理 CONNECT 隧道（是否 MITM、是否需要证书信任）。
4. 长队列后段媒体地址过期后的重新点播。
5. 真实账号登录、收藏 / 歌单数据、下载与离线歌词的完整体验。
6. 与 Salt Extend Online 等其他插件同时启用时的页面共存。

## 已知取舍

- 仅针对 Windows / Steam 1.20.0 的宿主实现；宿主升级后校验失败会拒绝播放而不是猜测调用。
- 插件不包含宿主二进制，宿主类来自用户本机安装。
- 宿主适配层派生自 GPL-3.0 的 Salt Extend Online，本项目同以 GPL-3.0 发布。
- 登录 token 保存在宿主配置中（明文文件，由宿主负责文件权限）；密码不落盘。
