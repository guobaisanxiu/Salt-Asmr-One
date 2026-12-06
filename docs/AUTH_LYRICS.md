# 账号登录 与 ASMR.ONE 字幕歌词（0.2.6）

本文档覆盖 Salt ASMR One 的登录与歌词能力：

1. **账号密码登录**：页面内登录，token 写入插件配置，密码不落盘；
2. **ASMR.ONE 字幕 → Salt 歌词**：PF4J `PlaybackExtensionPoint.onAfterLoadLyrics`；
3. **字幕手动选择**：自动匹配 / 手动选择 / 清除，优先级为本地 > 手动 > 自动 > 无；
4. **离线本地歌词**：下载作品后用本地 `.vtt/.lrc` 注册歌词，离线播放零网络也能显示。

> 约束：`host/`、`transport/`、`playback/` 与播放链路语义不变；密码不落盘、不进日志、不进任何
> 异常文案。**0.2.6 构建：55 Java + 3 Kotlin/Compose + 4 资源 → `plugin-io.github.saltasmr.asmrone-0.2.6.spmod`（759,689 字节 / 741.9 KB），exit 0；验证：PASS 1355 / FAIL 0（HostAbiProbe 142、NativeUiAbiProbe 284、AsmrOffline 394、AsmrApiLive 148、PluginHarnessTest 63 checks 等全部通过）。**

---

## 一、账号密码登录

### 1.1 协议（实测）

参考实现：Yuro `lib/data/services/auth_service.dart` 与 `lib/data/models/auth/`。

```
POST https://api.asmr.one/api/auth/me
Content-Type: application/json; charset=utf-8
Accept: application/json
User-Agent: SaltAsmrOne/1.0 (Windows)

{"name":"<用户名>","password":"<密码>"}
```

成功 `200`：

```json
{
  "user": {
    "loggedIn": true,
    "name": "user-name",
    "group": "...",
    "email": "...",
    "recommenderUuid": "..."
  },
  "token": "<JWT>"
}
```

之后所有 API 请求携带 `Authorization: Bearer <token>`。错误响应：`401`（凭据错误；实测响应体为空）、
`403`（被拒绝）、`5xx`（服务端错误）。`GET /auth/me` 带 Bearer 可用于校验登录态；未登录 / token
失效返回 `401`。

### 1.2 代码位置

| 类型 | 说明 |
| --- | --- |
| `io.github.saltasmr.asmr.AsmrUser` | `record(boolean loggedIn, String name, String group, String email, String recommenderUuid)`，缺省字段归一化为空串 |
| `io.github.saltasmr.asmr.AsmrAuth` | `record(AsmrUser user, String token)`；`hasToken()` / `maskedToken()`（脱敏） |
| `AsmrApi.login(String name, String password)` | `POST /auth/me`；成功后**自动** `setToken(token)`，返回 `AsmrAuth` |
| `AsmrApi.fetchMe()` | `GET /auth/me`（带 Bearer），返回 `AsmrUser`；未登录 / 失效给中文异常 |
| `AsmrApi.getToken()` | **脱敏**诊断值（`***末4位`），任何情况下不返回完整 token |
| `AsmrApi.hasToken()` / `AsmrApi.logout()` | 登录态判断 / 清理 token（等价 `setToken(null)`，不访问网络） |

`AsmrAuth.token()` 是唯一返回原始 token 的入口，只允许用于写入宿主配置。

### 1.3 错误映射与安全约定

`login()` 抛出的 `AsmrException` 继承 `IOException`，调用方可以只按 `IOException` 兜底：

| 场景 | `statusCode()` | 消息（中文，可直接展示） |
| --- | --- | --- |
| 用户名为空 / 密码为空 | `-1` | `用户名和密码不能为空。`（本地拦截，不发请求） |
| 凭据错误 `401` / `403` | `401` / `403` | `登录失败：用户名或密码错误（HTTP 401）。` |
| 请求过频 `429` | `429` | `登录失败：请求过于频繁，请稍后再试（HTTP 429）。` |
| 服务端错误 `5xx` | `5xx` | `登录失败：ASMR.ONE 服务端错误（HTTP 500），请稍后重试。` |
| 其它 `4xx` | 原状态码 | `登录失败：请求被拒绝（HTTP xxx），请检查用户名与密码。` |
| 网络 / 超时 | `-1` | `登录失败：<脱敏网络摘要>` |
| 响应非 JSON | `-1` | `登录失败：登录响应不是合法 JSON。` |
| 响应缺 token | `-1` | `登录失败：登录响应缺少 token，请稍后重试。` |

安全保证（有离线测试覆盖）：

* 异常 `message()`、`detail()`、`toString()`、`cause` 链**都不含密码**；
* 即使服务端错误体意外回显密码，也会在抛出前替换为 `***`（双重脱敏）；
* 登录失败**不会**保留旧的/新的 token（不会调用 `setToken`）；登录成功才应用 token；
* `AsmrApi` 不打印任何日志或凭据；`getToken()` 返回脱敏值，避免诊断代码误用完整 token。

### 1.4 登录态持久化（plugin 侧职责）

本组件**只读写内存 token**，不直接访问配置文件。`AsmrService` / `AsmrPlugin` 的接入约定：

1. `AsmrService.loginAsync(name, password)` 内部调用 `api().login(name, password)`；
2. 把 `auth.token()` 写入宿主配置 `access.token`，随后刷新配置；密码绝不落盘；
3. `logoutAsync()`：`api().logout()` + 清空配置 `access.token` + 刷新界面登录态；
4. 应用重启后由既有配置读取逻辑（`AsmrConfig.accessToken()`）喂给 `AsmrApi` 构造参数，
   已有 token 直接生效，页内登录只用于首次获取 / 刷新 token。

### 1.5 登录测试

* `src/test/java/io/github/saltasmr/test/AsmrAuthContractTest.java`（离线，`com.sun.net.httpserver`）
  * 请求：方法 / 路径 / `Content-Type` / `Accept` / `User-Agent` / JSON 请求体（含引号、反斜杠、
    换行、中文转义）；
  * 响应：200 成功（token 应用、masking）、401/403/500、非 JSON、缺 token；
  * 安全：密码不出现在异常 message/detail/toString/cause，服务端回显密码也会被脱敏；
  * 本地拦截：空用户名/空密码/null 凭据不发网络请求；
  * `fetchMe()`：带 Bearer 校验成功；未登录本地 401；失效 token 转“登录状态已失效”。
* `src/test/java/io/github/saltasmr/test/AsmrLoginLiveProbe.java`（真实网络）
  * 用**随机不存在的用户名 + 故意错误的密码**请求真实 `POST /auth/me`，断言 `401/403`、
    中文提示、异常不含密码、客户端无 token。**不需要真实账号**。

---

## 二、ASMR.ONE 字幕 → Salt 歌词

### 2.1 数据来源与匹配规则

ASMR.ONE 的 tracks 目录树里 `type == "text"` 的文件是字幕或台本；字幕扩展名只有 `.vtt` / `.lrc`
（`.txt` / `.pdf` 是台本，没有时间轴）。

匹配规则参考 Yuro `subtitle_matcher.dart` + `FilePaths.getSiblings`：

* 只在**与当前音频同一目录**（同一条 tracks 树路径）的兄弟文件中找字幕；
* 候选文件名（大小写不敏感），按以下顺序命中：
  1. `aa.vtt`（音频 `aa.mp3` 去掉扩展名 + `.vtt`）
  2. `aa.mp3.vtt`（音频完整文件名 + `.vtt`）
  3. `aa.lrc`
  4. `aa.mp3.lrc`
* 音频身份：优先用媒体项 id 里的 `fileId` 匹配 `AsmrAudioFile.id()`，找不到时按宿主回调的
  `MediaItem.getTitle()` 回退；
* 目录信息缺失（旧数据 / 预览合成详情）时才允许“全作品唯一同名匹配”；候选在多个目录出现时
  返回 `null`（宁缺毋滥）；
* `.txt` 台本永远不返回。

实现要点：`AsmrAudioFile` / `AsmrTextFile` 含 `folder` 字段（相对目录，根目录为空串），由
`AsmrApi` 递归 tracks 树时填充；旧构造器保留（默认空目录）。

### 2.2 LRC 输出格式

Salt 播放器的歌词解析器是隐藏类 `com.xuncorp.spc.lyrics.spl.SplDecoder`（见
`PlaybackService.loadLyrics` 字节码），其单时间戳正则实测为：

```
\[(\d{1,3}):(\d{1,2})\.(\d{1,6})](.*)
```

因此输出标准 LRC：

```
[00:06.106]啊啊…活过来了…
[01:04.500]标签 & 实体
```

* 时间统一为 `[mm:ss.xxx]`（3 位毫秒；分钟允许超过 99，宿主最多接受 3 位分钟）；
* VTT 的 `HH:MM:SS.mmm`、`MM:SS.mmm`、逗号小数、1~6 位小数秒都兼容（1 位 = ×100ms，
  2 位 = ×10ms，>3 位截断到毫秒）；
* VTT cue 的结束时间只做合法性校验，不进入 LRC；
* 多行 cue 合并为一行（空格连接）；`<c>` / `<v Name>` / `<i>` 等标签整段剥离；
  HTML 实体（`&amp;` / `&#39;` / `&#x4E2D;` 等）解码；
* `NOTE` / `STYLE` / `REGION` 块与 cue 标识行忽略；非法 cue 跳过，不影响后续 cue；
* cue 按开始时间排序，完全重复的 cue 去重；
* 标准 LRC 直传（去 BOM、换行归一化、保留 `[ti:]` 等元数据行与翻译行）。

### 2.3 Salt 扩展点

```java
@org.pf4j.Extension
public final class AsmrLyricsExtension implements PlaybackExtensionPoint {
    @Override
    public String onAfterLoadLyrics(MediaItem mediaItem) { ... } // 返回 LRC 或 null
}
```

* 注册：`src/main/resources/META-INF/extensions.idx` 一行写入类全名
  `io.github.saltasmr.plugin.AsmrLyricsExtension`（PF4J `LegacyExtensionFinder` 索引）；
  `build.ps1` 会把资源打进 `.spmod` 的 `classes/META-INF/extensions.idx`；
* 回调线程：宿主 IO 线程。实现不阻塞 UI、不抛异常；任何失败返回 `null`，宿主继续使用自身歌词 /
  回退逻辑；
* 歌词来源优先级：**本地注册歌词 > 手动选择 > 自动同名匹配 > null**；本地歌词命中时完全不访问网络，
  手动选择可跨目录。

### 2.4 Provider 注入

`io.github.saltasmr.lyrics.AsmrLyrics` 不创建全局网络客户端，通过静态 Provider 注入：

```java
public interface Provider {
    AsmrWorkDetail detail(long workId) throws IOException;   // 建议复用 AsmrService.detail（内部有缓存）
    byte[] fetchBytes(String url) throws IOException;        // 字幕文本下载
}
```

在 `AsmrPlugin.start()` 中（`service` 创建成功后）注入：

```java
AsmrLyrics.install(new AsmrLyrics.Provider() {
    @Override
    public AsmrWorkDetail detail(long workId) throws IOException {
        return service.detail(workId);
    }

    @Override
    public byte[] fetchBytes(String url) throws IOException {
        return service.fetchBytes(url);
    }
});
```

在 `AsmrPlugin.stop()` / 停用、卸载时：

```java
AsmrLyrics.uninstall();   // 移除 provider 并清空 tracks / LRC 缓存
```

未注入 Provider 时扩展点静默返回 `null`，不会影响宿主原有歌词；`uninstall()` 后同样安全。
`install()` / `uninstall()` 只做状态切换与缓存清理，不等待正在进行的字幕下载，可以在 UI 线程
（插件启停）安全调用；每次更换 Provider 都会使旧的在途加载结果失效，并清空手动选择
（`clearAllManualSelections()`）与本地离线歌词（`clearLocalLyrics()`）。

### 2.5 手动选择 API 与优先级

```java
// 自动匹配：与扩展点内部逻辑完全一致（同目录 → aa.vtt → aa.mp3.vtt → aa.lrc → aa.mp3.lrc）
public static AsmrTextFile matchSubtitle(AsmrWorkDetail detail, String audioFileName);

// 作品内全部可用字幕（.vtt/.lrc，含 folder，保持服务端 tracks 顺序）
public static List<AsmrTextFile> subtitleCandidates(AsmrWorkDetail detail);

// 手动选择 / 清除 / 清空（可跨目录，覆盖自动匹配）
public static void setManualSelection(long workId, String audioFileHashOrKey, String textFileHash);
public static void clearManualSelection(long workId, String audioFileHashOrKey);
public static void clearAllManualSelections();

// 查询：UI 用来高亮“已手动选择”；未选择返回 null
public static String manualSelection(long workId, String audioFileHashOrKey);
```

**优先级（播放时）**：`本地注册歌词 > 手动选择 > 自动匹配 > null`。

* 手动选择命中：下载所选字幕并转换；**即使它和音频不同目录也使用**；
* 手动选择指向的字幕在详情里已不存在（过期选择）：自动清除该选择并回退自动匹配；
* 手动字幕存在但下载/解析失败：返回 `null`（不偷偷回退自动匹配，避免页面内容与用户选择不符）；
* `setManualSelection` / `clearManualSelection` 会立即失效该作品已缓存的 LRC，下一次歌词回调
  重新加载；手动选择结果也走现有 5 分钟 LRC 缓存（缓存键含 `textFileHash`）。

**音频键归一化**：`audioFileHashOrKey` 支持同一种音频的多种写法（效果一致）：

| 形态 | 示例 |
| --- | --- |
| 音频 hash（推荐，来自 `AsmrAudioFile.hash()`） | `1683351/1965843` |
| `AsmrAudioFile.key(workId)` | `asmr:1683351:1965843` |
| 媒体项 id | `saltasmr:asmr:1683351:1965843:nonce` |
| 纯 fileId | `1965843` |

> 实现会把这些形态归一化为内部键（hash → `hash:`，id/key → `id:`）。**建议 UI 对同一音频的
> set / clear / manualSelection 使用同一种形态（推荐 `audio.hash()`）**；不同形态在查找时可能
> 无法互相推断（例如只给 hash 时无法反推 fileId），混用可能导致清除不到原来的选择。

`textFileHash` 传 `AsmrTextFile.hash()`；实现也容错接受字幕文件名（title）。线程安全：
内部使用 `ConcurrentHashMap`，UI 线程与宿主 IO 线程可并发 set/clear/读取；参数无效
（workId ≤ 0、音频键为空、字幕 hash 为空）时静默忽略，不抛异常。

典型 UI 用法：

```java
AsmrTextFile auto = AsmrLyrics.matchSubtitle(detail, audio.title());
List<AsmrTextFile> all = AsmrLyrics.subtitleCandidates(detail);
// 用户选择某条字幕
AsmrLyrics.setManualSelection(work.id(), audio.hash(), chosen.hash());
// 用户在播放页/详情页
String selected = AsmrLyrics.manualSelection(work.id(), audio.hash());
// 恢复自动
AsmrLyrics.clearManualSelection(work.id(), audio.hash());
```

### 2.6 离线本地歌词

下载作品离线可播时，歌词也必须离线可用。下载流程在本地文件就绪后把字幕转成 LRC 并注册到
`AsmrLyrics`，播放时扩展点直接返回，**不访问网络**。

```java
/** 注册本地歌词；输入可以是标准 LRC，也可以是原始 VTT/SRT 文本（内部经 toLrc 规范化）。 */
public static void registerLocalLyrics(String mediaItemId, String lrcText);

/** 注销某个媒体项的本地歌词（换曲 / 删除下载后调用，避免内存堆积）。 */
public static void unregisterLocalLyrics(String mediaItemId);

/** 清空全部本地歌词（插件停用 / 换账号 / Provider 更换时调用）。 */
public static void clearLocalLyrics();

/** 查询某个媒体项是否已有本地歌词（UI 状态与测试用）。 */
public static String localLyrics(String mediaItemId);

/** 原始 VTT/SRT/LRC 文本 → 规范 LRC；无法识别（台本/空文本）返回 null，不访问网络。 */
public static String toLrc(String subtitleText);
```

**注册键与命中规则**：

* `mediaItemId` 用播放时宿主回调里的 `MediaItem.getId()`（或本地播放的 track key），例如
  `saltasmr:asmr:<workId>:<fileId>:<nonce>` / `saltasmr:local:<workId>:<fileId>` / 任意自定义 id；
* 注册时自动同时写入「完整 id」与「稳定前缀」两个键（`saltasmr:asmr:<workId>:<fileId>`、
  `saltasmr:local:<workId>:<fileId>`），**同一音频重建播放队列（nonce 变化）后仍能命中**；
* 无稳定前缀的自定义 id 只做精确匹配。

**优先级（播放时）**：本地注册歌词 > 手动选择 > 自动匹配 > null。本地命中时直接返回，**不读作品
详情、不下载字幕、Provider 零调用**；Provider 未安装（例如完全离线）时本地歌词依然可用。

**与下载流程的集成约定**：

```java
// 1) 下载作品时：找到与音频同目录的本地 .vtt/.lrc
String raw = Files.readString(localSubtitleFile, StandardCharsets.UTF_8); // 可带 BOM
String lrc = AsmrLyrics.toLrc(raw);      // VTT/SRT/LRC → 标准 LRC；无法识别返回 null
if (lrc != null) {
    // 2) 播放前按该音频的媒体项 id 注册
    AsmrLyrics.registerLocalLyrics(mediaItemId, lrc);
}
// 3) 换曲 / 删除下载 / 插件停用时清理
AsmrLyrics.unregisterLocalLyrics(mediaItemId); // 单条
AsmrLyrics.clearLocalLyrics();                 // 全部（AsmrPlugin.stop 也会调 uninstall 间接清理）
```

**生命周期**：`registerLocalLyrics` 写入进程内有界表（约 512 个键，≈256 条音频，近似 FIFO 淘汰），
不会无限增长；`AsmrLyrics.install()`（更换 Provider）/ `uninstall()` 会调用 `clearLocalLyrics()`。
若希望“重启后仍保留离线歌词”，由页面在启动后重新扫描已下载作品并再次 `registerLocalLyrics`
（本组件不落盘）。

### 2.7 媒体身份反解

本插件生成的 Salt 媒体项 id（`HostPlayback.prepare()`）形如：

```
saltasmr:asmr:<workId>:<fileId>:<nonce>
```

`AsmrLyrics.load(mediaItem.getId(), mediaItem.getTitle())`：

0. **先查本地离线歌词**（完整 id / 稳定前缀）：命中直接返回，零网络、不依赖 Provider；
1. 校验前缀 `saltasmr:asmr:`，解析 `workId` / `fileId`；非本插件媒体项直接返回 `null`；
2. 用 `workId` 取作品详情（5 分钟 LRU 缓存，最多 12 个作品）；
3. **再查手动选择**（`workId + fileId/hash`）；未命中再用 `fileId` 定位音频做同目录字幕匹配
   （回退标题）；
4. 下载字幕文本（≤2 MiB，BOM 自动识别 UTF-8 / UTF-16LE / UTF-16BE）；
5. 转换 LRC；成功的 LRC 按 `workId:fileId`（手动选择额外带 `@textFileHash`）缓存 5 分钟
   （最多 64 条），同一曲目重复回调不重复下载。

### 2.8 歌词测试

* `src/test/java/io/github/saltasmr/test/LyricsConverterContractTest.java`（离线）
  * VTT 向量：BOM、WEBVTT 头、cue 标识、`-->`、毫秒/百分秒/1~6 位小数、`MM:SS`、`HH:MM:SS`、
    cue 设置、`<c>`/`<v>` 标签、实体、多行合并、排序去重、NOTE 块；
  * LRC 向量：BOM、CRLF、元数据行、翻译行、多时间戳行、伪 LRC；
  * 容错：非法 cue、无 cue、空输入、`.txt` 台本、null；
  * 匹配：同目录、`aa.vtt` vs `aa.mp3.vtt`、跨目录拒绝、fileId/标题回退、目录缺失唯一匹配、
    多目录歧义返回 null、`.vtt` 优先级；
  * 扩展点：Provider 注入/卸载、缓存命中、Provider 抛异常返回 null、非本插件 id 不触发网络；
  * PF4J：`extensions.idx` 内容 + `LegacyExtensionFinder` 能发现扩展。
* `src/test/java/io/github/saltasmr/test/LyricsManualSelectionContractTest.java`（离线）
  * helper：`matchSubtitle` 同目录命中 / 跨目录拒绝 / `.txt` 排除 / 目录缺失唯一匹配；
    `subtitleCandidates` 顺序、folder、排除台本、不可变列表、null 详情；
  * 手动优先级：跨目录手动选择覆盖自动；重复 set 幂等；其他音频不受影响；
    `audio.hash()` / `AsmrAudioFile.key()` / 媒体项 id 三种键形态；非法参数静默忽略；
  * clear 恢复自动且失效缓存；过期选择回退自动；手动字幕下载失败返回 null（不退回自动）；
    Provider 更换清空手动选择；8 线程并发 set 100 次无异常且最终值正确。
* `src/test/java/io/github/saltasmr/test/LyricsLocalOfflineContractTest.java`（离线）
  * `toLrc`：VTT（BOM/多行/标签/实体/百分秒）、LRC（BOM/CRLF/元数据行）、无头 VTT/SRT、
    纯台本/空文本/null → null，且与 `convertSubtitle` 结果一致；
  * 注册表：注册/查询/覆盖/注销/clearLocalLyrics、稳定前缀（换 nonce 仍命中）、
    `saltasmr:local:` key、自定义 id、无效/空文本注册被忽略；
  * 优先级：本地 > 手动 > 自动；本地命中时 Provider `detail`/`fetchBytes` 零调用；
    Provider 未安装时本地歌词仍可用；本地优先于已缓存的自动歌词；
  * 生命周期：更换 Provider / `uninstall()` 清空本地歌词；8 线程并发注册/注销/查询无异常。
* `src/test/java/io/github/saltasmr/test/AsmrLyricsLiveProbe.java`（真实网络）
  * 列表找 `has_subtitle` 作品 → `detail` → 同目录 `.vtt/.lrc` → 下载字幕（不下载音频）→
    转 LRC → 打印行数与首尾时间戳 → 再走一遍 `onAfterLoadLyrics` 完整链路；
  * 真实作品**跨目录**手动选择另一条字幕 → 验证歌词页使用手动结果 → clear 后恢复自动匹配。

运行方式（独立目录，避免与并行构建争用 `build/classes`）：

```powershell
$jdk = 'D:\DSH\新建文件夹\Salt-Asmr-One\.tools\jdk\jdk-25.0.5.1+2'
$hostPkg = 'C:\Program Files (x86)\Steam\steamapps\common\Salt Player for Windows\app\ffmpeg-x64.dll'
$root = 'D:\DSH\新建文件夹\Salt-Asmr-One'
# 1) 主代码 -> build\test-classes-auth\main-classes（并把 src/main/resources 复制进去）
# 2) 测试 -> build\test-classes-auth\test-classes，classpath 含 main-classes + 宿主归档
& "$jdk\bin\java.exe" -Dfile.encoding=UTF-8 -cp "build\test-classes-auth\test-classes;build\test-classes-auth\main-classes;$hostPkg" io.github.saltasmr.test.LyricsManualSelectionContractTest
```

**0.2.6 登录 / 歌词探针结果：`AsmrAuthContractTest` 65/0、`LyricsConverterContractTest` 55/0、`LyricsManualSelectionContractTest` 48/0、`LyricsLocalOfflineContractTest` 53/0、`AsmrLoginLiveProbe` 15/0、`AsmrLyricsLiveProbe` 14/0**（`AsmrAuthContractTest`、`LyricsConverterContractTest`、
`LyricsManualSelectionContractTest`、`LyricsLocalOfflineContractTest`、`AsmrLoginLiveProbe`、
`AsmrLyricsLiveProbe`）。

---

## 三、限制与风险

1. **`.txt` 台本不是歌词**：没有时间轴，永远不返回；如果作品只有台本，宿主保持无歌词 / 默认回退。
2. **无字幕 / 下载失败 / 解析失败 → `null`**：不抛异常、不阻止播放；宿主继续自身歌词逻辑，
   下次播放会重新尝试（失败结果不进缓存）。
3. **首次播放可能延迟歌词显示**：歌词回调在宿主 IO 线程同步下载字幕（单次网络请求，超时由
   `AsmrApi` 控制）；之后 5 分钟内命中缓存，不会阻塞 UI 线程。
4. **同目录是硬条件**：同一作品里不同目录可能有同名音频（例如 `WAV/` 与 `WAV/无SE/`），已知目录时
   只会取当前音频所在目录的字幕；目录信息缺失时才做全作品唯一匹配，多个候选则放弃。
5. **字幕命名必须命中四个候选**（`aa.vtt` / `aa.mp3.vtt` / `aa.lrc` / `aa.mp3.lrc`）。
6. **VTT 多行 cue 合并为一行**（空格连接）：宿主 LRC 显示模型按行展示，换行信息会丢失。
7. **cue 结束时间被丢弃**：LRC 只有开始时间；结束时间由宿主按下一行/默认策略处理。
8. **LRC 直传不做字号/翻译格式化**：只去 BOM、统一换行；翻译行按原文件保留。
9. **缓存是进程内静态状态**：插件停用时务必 `AsmrLyrics.uninstall()`，否则热重载后可能持有旧
   Provider 引用；未注入时扩展点本身安全返回 `null`。
10. **登录 token 持久化不在本组件**：`AsmrApi` 只维护内存 token；`AsmrService` 负责写
    `access.token`（密码绝不落盘），并确保登录失败不覆盖旧 token。
11. **登录/歌词真实探针需要网络**：本机经系统代理（注册表 `127.0.0.1:7897`）实测通过；CI 无网络
    时跳过 live 探针。
12. **宿主版本差异**：`onAfterLoadLyrics` 与 `PlaybackExtensionPoint.MediaItem` 来自 Salt 1.20.0
    宿主归档；升级宿主后需重跑 `HostAbiProbe` 与离线测试。
13. **手动选择是进程内内存状态**（不落盘）：插件停用 / 换账号 / 更换 Provider 时自动清空。
14. **手动选择的键形态建议统一**：对同一音频使用同一种形态（推荐 `AsmrAudioFile.hash()`）。
15. **本地离线歌词是进程内内存状态**（不落盘、有界约 256 条音频）：插件停用 / 换 Provider 时清空；
    重启后需由下载/页面流程重新扫描并注册。删除下载时记得 `unregisterLocalLyrics`。
16. **本地歌词注册键**：完整媒体项 id（含 nonce）与稳定前缀都会写入；自定义 id 只做精确匹配。
    注册前先用 `toLrc` 校验，无法识别的文本（台本等）会被静默忽略。
