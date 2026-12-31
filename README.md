# Salt ASMR One

在 Salt Player for Windows（SPW）中打开 ASMR.ONE 页面，浏览、搜索并播放 ASMR.ONE 音声作品。

- 当前版本：**0.2.9**
- 平台：Windows；Salt Player for Windows（SPW）1.21.0
- 入口：SPW 侧边栏的 ASMR.ONE 图标，或插件配置页的「打开 ASMR.ONE」
- 更新日志：[CHANGELOG.md](CHANGELOG.md)

## 功能

- **ASMR.ONE 页面**：在 SPW 侧边栏打开 ASMR.ONE 页面，界面跟随 Salt 的深色 / 浅色主题。
- **作品浏览**：查看最新 / 热门列表，搜索框、搜索 / 筛选 / 最新 / 热门 / 上一页 / 下一页 / 跳转 + 页码框同一行；页码 / 总数统一显示在状态行。
- **搜索与筛选**：按作品名、社团、声优或 RJ 号搜索；筛选行默认收起，支持六项排序（最新收录 / 发售日期 / 销量 / 价格 / 评价 / 年龄分级）、顺序 / 倒序和只看带字幕。评价只能倒序、年龄分级只能顺序；浏览 / 收藏 / 歌单的筛选互不影响。
- **作品详情**：查看封面、标题、社团、声优、标签、评分、销量、价格、年龄分级和发布信息；年龄与「含字幕」徽标在 RJ 行内、DLsite 链接右侧，价格与销量同一行，行尾显示音频总时长（`X.Xh`）。
- **标签关联搜索**：详情页（在线与本地）的标签是可点击 chip，点击后按该标签发起关联搜索，可返回原作品详情。
- **作品卡片**：封面右下角显示发售日期，信息按标题 → 社团 → 声优 → 标签排列，并显示年龄分级与字幕标记，右侧显示音频总时长。
- **文件夹层级**：按 ASMR.ONE 原始目录树展示音频、字幕、图片等文件，可展开 / 收起。
- **单曲与整单播放**：点击单个音频立即播放，也可以按作品顺序播放全部。
- **Salt 原生播放队列**：播放使用 Salt 自己的队列、音量、音效、播放页、封面和下一首。
- **账号登录**：在页面内使用 ASMR.ONE 用户名和密码登录，密码不保存到磁盘。
- **收藏与歌单**：查看收藏，浏览和新建歌单，把作品加入或移出歌单；详情操作行的「加入收藏/歌单」打开浮层（收藏置顶 + 歌单列表，不挤动布局），收藏项为勾选切换，已收藏可点击取消；收藏 / 歌单内作品支持翻页、排序与筛选（默认收起），从收藏 / 歌单 / 历史进入详情后「返回列表」回到原 Tab。
- **历史浏览**：记录进入过详情的在线 / 已下载作品，网格回看并一键打开（本地仍存在时优先本地详情）；记录条数可配置，也可选「不记录」关闭。
- **下载作品**：按原文件夹结构下载整部作品或单个文件，保存封面和信息索引。
- **并行下载与进度**：同一作品可并行下载多个文件，进度按作品合并显示并自动刷新。
- **离线播放**：已下载作品可以完全离线播放、查看图片和 PDF，并显示本地封面。
- **本地字幕**：上传 `.vtt` / `.lrc` / `.txt` 字幕，并在「本地字幕」中按作品查看、重命名、删除和定位。
- **字幕歌词**：作品自带字幕会转换成 Salt 歌词页可显示的 LRC；无字幕作品也可以使用本地字幕。
- **图片预览**：全屏查看作品图片，同一文件夹内可左右切换。
- **DLsite 跳转**：在作品详情的 RJ 号旁打开对应的 DLsite 作品页。
- **多域名与代理**：自动选择可用的 ASMR.ONE 域名，并支持系统代理或手动代理。
- **隐私**：媒体只经本机 `127.0.0.1` 中继；登录凭据只发送给 ASMR.ONE 接口，不发送给 CDN；日志不记录 token 与完整媒体地址。

## 安装

1. 打开 Salt Player：**创意工坊 → 模组管理 → 导入模组**。
2. 选择 `build/libs/plugin-io.github.saltasmr.asmrone-0.2.9.spmod`。
3. 在模组操作菜单中启用插件，并授予 **`class-transform`** 权限。
4. 重启 Salt Player。
5. 从侧边栏的 ASMR.ONE 图标进入页面，或在插件配置页点击「打开 ASMR.ONE」。

## 权限

插件只需要 **`class-transform`** 权限：用于在 Salt 内打开 ASMR.ONE 页面并把音频交给 Salt 原生队列播放。
插件不申请快捷键或曲库读写权限。

## 依赖

- Windows 10 / 11。
- Salt Player for Windows（SPW）**1.21.0**。
- 无需额外安装运行时；插件随 Salt 的 Java 环境运行。
- 从源码构建时需要 JDK 25（见文末「构建与验证」）。

## 配置项

配置页分组为「ASMR.ONE」，设置保存在插件数据目录的 `config.json`。

| 配置 | 键 | 默认 | 说明 |
| --- | --- | --- | --- |
| 打开 ASMR.ONE | — | — | 打开 ASMR.ONE 页面 |
| 检查运行状态 | — | — | 检查页面、播放接口和缓存，并写入日志 |
| 使用系统代理 | `network.systemProxy` | 开启 | 通过系统代理访问 ASMR.ONE；没有系统代理时直连 |
| ASMR.ONE 域名 | `network.domain` | 自动 | 自动选择可用域名，或指定 asmr.one / asmr-100.com / asmr-200.com / asmr-300.com |
| 手动代理地址 | `network.proxyOverride` | 空 | 格式 `127.0.0.1:7897`；留空时自动选择 |
| 每页作品数 | `catalog.pageSize` | `24` | 每页显示的作品数量 |
| 每行作品数 | `ui.gridColumns` | 自动 | 每行显示的作品数量，可选 2–6 列 |
| 默认来源 | `catalog.source` | 最新 | 打开页面时显示最新或热门列表 |
| 作品详情目录默认收起 | `ui.detailFoldersCollapsed` | 开启 | 进入作品时目录树默认收起 |
| 显示全部文件 | `ui.showAllFiles` | 开启 | 目录中显示图片、PDF 等全部文件 |
| 缓存上限 | `cache.maxMb` | 1 GB | 本地缓存上限；「不缓存」关闭缓存，「无上限」不自动清理 |
| 清理缓存 | — | — | 删除已缓存的音频区间和图片 |
| 存储目录 | `download.dir` | 空 | 作品下载和本地字幕的保存位置；留空时每次选择 |
| 同时下载文件数 | `download.concurrency` | 3 | 同一作品内同时下载的文件数量（1–5） |
| 历史浏览记录保存数量 | `ui.historyLimit` | `20` | 历史浏览保存条数（10/20/50/100/200）；选「不记录」关闭记录（已有历史保留） |

登录后 token 保存在 `access.token`；密码不会保存。

## 日志与问题反馈

插件日志位于插件数据目录：

```
%APPDATA%\Salt Player for Windows\workshop\data\io.github.saltasmr.asmrone\native-ui.log
```

在配置页点击「检查运行状态」可写入一次运行状态（页面、播放接口、缓存和线程信息），日志首行会显示实际路径。
遇到问题时请附上日志尾部内容和 Salt Player 版本，在项目仓库提交 issue：

- 开源地址：<https://github.com/guobaisanxiu/Salt-Asmr-One>

## 构建与验证

需要 JDK 25 和本机安装的 Salt Player for Windows 1.20.0：

```powershell
./build.ps1
# 产物：build/libs/plugin-io.github.saltasmr.asmrone-0.2.9.spmod
./verify.ps1            # 含联网检查；离线可用 -SkipLive
```

- 0.2.9 构建：60 Java + 5 Kotlin/Compose + 4 资源 → `plugin-io.github.saltasmr.asmrone-0.2.9.spmod`（999,257 字节 / 975.8 KB），exit 0。
- 0.2.9 验证：PASS 1686 / FAIL 0（HostAbiProbe 157、NativeUiAbiProbe 330、AsmrOfflineContractTest 540、DetailCacheContractTest 47、PluginHarnessTest 63 checks 等全部通过）。

## 开源与许可

本项目以 **GPL-3.0** 发布。

- 宿主适配层派生自 [Salt Extend Online](https://github.com/YGHFv/Salt-Extend-Online)（GPL-3.0），按 GPL-3.0 保留同许可。
- ASMR.ONE 协议参考 [Yuro](https://github.com/asmroneapp/Yuro)（CC BY-NC-SA 4.0，仅作接口行为参考）。
- Salt Player 与 SPW Workshop API 版权归 Moriafly；本仓库不包含宿主或官方 API 的二进制。
