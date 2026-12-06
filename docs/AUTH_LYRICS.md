# 账号登录 与 ASMR.ONE 字幕歌词（0.2.7）

本文说明 Salt ASMR One 的登录与歌词功能的技术契约，包括账号登录、ASMR.ONE 字幕转 Salt 歌词、
跨目录字幕匹配、手动选择字幕、本地字幕歌词，以及弱网下的详情缓存。

当前版本：**0.2.7**。

> 约束：`host/`、`transport/`、`playback/` 与播放链路语义保持不变；密码不落盘、不进日志、
> 不进任何异常文案。

---

## 一、账号密码登录

### 1.1 协议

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

之后所有 API 请求携带 `Authorization: Bearer <token>`。错误响应：401（凭据错误；实测响应体为空）、
403（被拒绝）、5xx（服务端错误）。`GET /auth/me` 带 Bearer 校验登录态；未登录 / token 失效返回 401。

### 1.2 代码位置

| 类型 | 说明 |
| --- | --- |
| `io.github.saltasmr.asmr.AsmrUser` | `record(boolean loggedIn, String name, String group, String email, String recommenderUuid)`，缺省字段归一化为空串 |
| `io.github.saltasmr.asmr.AsmrAuth` | `record(AsmrUser user, String token)`；`hasToken()` / `maskedToken()`（脱敏） |
| `AsmrApi.login(String name, String password)` | `POST /auth/me`；成功后自动 `setToken(token)`，返回 `AsmrAuth` |
| `AsmrApi.fetchMe()` | `GET /auth/me`（带 Bearer），返回 `AsmrUser`；未登录 / 失效给中文异常 |
| `AsmrApi.getToken()` | 脱敏诊断值（`***末4位`），不返回完整 token |
| `AsmrApi.hasToken()` / `AsmrApi.logout()` | 登录态判断 / 清理 token（等价 `setToken(null)`，不访问网络） |

`AsmrAuth.token()` 是唯一返回原始 token 的入口，只用于写入宿主配置。

### 1.3 错误映射与安全约定

`login()` 抛出的 `AsmrException` 继承 `IOException`，调用方可以只按 `IOException` 兜底：

| 场景 | `statusCode()` | 消息（中文，可直接展示） |
| --- | --- | --- |
| 用户名为空 / 密码为空 | `-1` | `用户名和密码不能为空。`（本地拦截，不发请求） |
| 凭据错误 401 / 403 | 401 / 403 | `登录失败：用户名或密码错误（HTTP 401）。` |
| 请求过频 429 | 429 | `登录失败：请求过于频繁，请稍后再试（HTTP 429）。` |
| 服务端错误 5xx | 5xx | `登录失败：ASMR.ONE 服务端错误（HTTP 500），请稍后重试。` |
| 其它 4xx | 原状态码 | `登录失败：请求被拒绝（HTTP xxx），请检查用户名与密码。` |
| 网络 / 超时 | `-1` | `登录失败：<脱敏网络摘要>` |
| 响应非 JSON | `-1` | `登录失败：登录响应不是合法 JSON。` |
| 响应缺 token | `-1` | `登录失败：登录响应缺少 token，请稍后重试。` |

安全约定：

- 异常 `message()`、`detail()`、`toString()`、`cause` 链都不含密码；
- 服务端错误体回显密码时，在抛出前替换为 `***`（双重脱敏）；
- 登录失败不保留旧 / 新 token（不调用 `setToken`）；登录成功才应用 token；
- `AsmrApi` 不打印日志或凭据；`getToken()` 返回脱敏值。

### 1.4 登录态持久化

`AsmrApi` 只读写内存 token，不直接访问配置文件。`AsmrService` / `AsmrPlugin` 的接入约定：

1. `AsmrService.loginAsync(name, password)` 内部调用 `api().login(name, password)`；
2. 把 `auth.token()` 写入宿主配置 `access.token`，随后刷新配置；密码不落盘；
3. `logoutAsync()`：`api().logout()` + 清空配置 `access.token` + 刷新页面登录态；
4. 应用重启后由 `AsmrConfig.accessToken()` 喂给 `AsmrApi` 构造参数，已有 token 直接生效；
   页面内登录只用于首次获取 / 刷新 token。

### 1.5 登录检查

- `src/test/java/io/github/saltasmr/test/AsmrAuthContractTest.java`（离线，`com.sun.net.httpserver`）：
  请求方法 / 路径 / `Content-Type` / `Accept` / `User-Agent` / JSON 请求体（引号、反斜杠、换行、
  中文转义）；响应 200 成功（token 应用、masking）、401/403/500、非 JSON、缺 token；
  密码不出现在异常 message / detail / toString / cause；空凭据不发网络请求；`fetchMe()` 与登出。
- `src/test/java/io/github/saltasmr/test/AsmrLoginLiveProbe.java`（真实网络）：
  随机不存在用户名 + 故意错误密码请求真实 `POST /auth/me`，断言 401/403、中文提示、
  异常不含密码、客户端无 token。

---

## 二、ASMR.ONE 字幕 → Salt 歌词

### 2.1 数据来源与匹配规则

ASMR.ONE tracks 目录树里 `type == "text"` 的文件是字幕或台本；字幕扩展名只有 `.vtt` / `.lrc`
（`.txt` / `.pdf` 是台本，没有时间轴）。

匹配规则参考 Yuro `subtitle_matcher.dart` + `FilePaths.getSiblings`：

- 优先在与当前音频同一目录（同一条 tracks 树路径）的兄弟文件中找字幕；
- 同目录候选文件名（大小写不敏感），按以下顺序命中：
  1. `aa.vtt`（音频 `aa.mp3` 去掉扩展名 + `.vtt`）
  2. `aa.mp3.vtt`（音频完整文件名 + `.vtt`）
  3. `aa.lrc`
  4. `aa.mp3.lrc`
- **跨目录同名回退**：同目录未命中时，用归一化基名在全部 `.vtt` / `.lrc` 中查找：
  1. 音频基名去掉扩展名（如 `01_パパ大好き♡（プロローグ）.mp3` → `01_パパ大好き♡（プロローグ）`）；
  2. 字幕标题去掉 `.vtt` / `.lrc` / `.txt` 以及末尾的 `.mp3` / `.wav` 等扩展名；
  3. 多个候选时按同目录 > 父目录 / 最近祖先 > 其它目录优先，再按服务端顺序取第一个；
  4. 命中日志 `match-fallback folder=... file=... hash=...`；无命中时 `match-fallback-none ...`。
- 音频身份：优先用媒体项 id 里的 `fileId` 匹配 `AsmrAudioFile.id()`，找不到时按宿主回调的
  `MediaItem.getTitle()` 回退；
- 目录信息缺失（旧数据 / 预览合成详情）时允许“全作品唯一同名匹配”；候选在多个目录出现时返回
  `null`（宁缺毋滥）；
- `.txt` 台本永远不返回；
- 手动选择可跨目录覆盖自动匹配（见 §2.5）。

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

- 时间统一为 `[mm:ss.xxx]`（3 位毫秒；分钟允许超过 99，宿主最多接受 3 位分钟）；
- VTT 的 `HH:MM:SS.mmm`、`MM:SS.mmm`、逗号小数、1~6 位小数秒都兼容（1 位 = ×100ms，
  2 位 = ×10ms，>3 位截断到毫秒）；
- VTT cue 的结束时间只做合法性校验，不进入 LRC；
- 多行 cue 合并为一行（空格连接）；`<c>` / `<v Name>` / `<i>` 等标签整段剥离；
  HTML 实体（`&amp;` / `&#39;` / `&#x4E2D;` 等）解码；
- `NOTE` / `STYLE` / `REGION` 块与 cue 标识行忽略；非法 cue 跳过，不影响后续 cue；
- cue 按开始时间排序，完全重复的 cue 去重；
- 标准 LRC 直传（去 BOM、换行归一化、保留 `[ti:]` 等元数据行与翻译行）。

### 2.3 Salt 扩展点

```java
@org.pf4j.Extension
public final class AsmrLyricsExtension implements PlaybackExtensionPoint {
    @Override
    public String onAfterLoadLyrics(MediaItem mediaItem) { ... } // 返回 LRC 或 null
}
```

- 注册：`src/main/resources/META-INF/extensions.idx` 一行写入类全名
  `io.github.saltasmr.plugin.AsmrLyricsExtension`（PF4J `LegacyExtensionFinder` 索引）；
  `build.ps1` 把资源打进 `.spmod` 的 `classes/META-INF/extensions.idx`；
- 回调线程：宿主 IO 线程。实现不阻塞 UI、不抛异常；任何失败返回 `null`，宿主继续使用自身歌词 /
  回退逻辑；
- 歌词来源优先级：本地注册歌词 > 手动选择 > 自动同名匹配（含跨目录回退）> null；本地歌词命中时
  不访问网络，手动选择可跨目录。

### 2.4 Provider 注入

`io.github.saltasmr.lyrics.AsmrLyrics` 不创建全局网络客户端，通过静态 Provider 注入：

```java
public interface Provider {
    AsmrWorkDetail detail(long workId) throws IOException;   // 复用 AsmrService.detail 或详情缓存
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

未注入 Provider 时扩展点静默返回 `null`，不影响宿主自身歌词；`uninstall()` 后同样安全。
`install()` / `uninstall()` 只做状态切换与缓存清理，不等待正在进行的字幕下载，可以在 UI 线程
（插件启停）调用；每次更换 Provider 会使旧的在途加载结果失效，并清空手动选择
（`clearAllManualSelections()`）与本地离线歌词（`clearLocalLyrics()`）。

### 2.5 手动选择 API 与优先级

```java
// 自动匹配：同目录 → aa.vtt → aa.mp3.vtt → aa.lrc → aa.mp3.lrc；未命中走跨目录同名回退
public static AsmrTextFile matchSubtitle(AsmrWorkDetail detail, String audioFileName);

// 作品内全部可用字幕（.vtt/.lrc，含 folder，保持服务端 tracks 顺序）
public static List<AsmrTextFile> subtitleCandidates(AsmrWorkDetail detail);

// 手动选择 / 清除 / 清空（可跨目录，覆盖自动匹配）
public static void setManualSelection(long workId, String audioFileHashOrKey, String textFileHash);
public static void clearManualSelection(long workId, String audioFileHashOrKey);
public static void clearAllManualSelections();

// 查询：页面用来高亮“已手动选择”；未选择返回 null
public static String manualSelection(long workId, String audioFileHashOrKey);
```

播放时优先级：本地注册歌词 > 手动选择 > 自动匹配 > null。

- 手动选择命中：下载所选字幕并转换；即使它和音频不同目录也使用；
- 手动选择指向的字幕在详情里已不存在（过期选择）：自动清除该选择并回退自动匹配；
- 手动字幕存在但下载 / 解析失败：返回 `null`（不回退自动匹配，页面内容与用户选择保持一致）；
- `setManualSelection` / `clearManualSelection` 立即失效该作品已缓存的 LRC，下一次歌词回调重新加载；
  手动选择结果同样走 5 分钟 LRC 缓存（缓存键含 `textFileHash`）。

音频键归一化：`audioFileHashOrKey` 支持同一种音频的多种写法（效果一致）：

| 形态 | 示例 |
| --- | --- |
| 音频 hash（推荐，来自 `AsmrAudioFile.hash()`） | `1683351/1965843` |
| `AsmrAudioFile.key(workId)` | `asmr:1683351:1965843` |
| 媒体项 id | `saltasmr:asmr:1683351:1965843:nonce` |
| 纯 fileId | `1965843` |

实现把形态归一化为内部键（hash → `hash:`，id / key → `id:`）。页面建议对同一音频的
set / clear / manualSelection 使用同一种形态（推荐 `audio.hash()`）；不同形态在查找时可能无法
互相推断（例如只给 hash 时无法反推 fileId）。

`textFileHash` 传 `AsmrTextFile.hash()`；实现也接受字幕文件名（title）。线程安全：内部使用
`ConcurrentHashMap`，UI 线程与宿主 IO 线程可并发 set / clear / 读取；参数无效
（workId ≤ 0、音频键为空、字幕 hash 为空）时静默忽略，不抛异常。

典型页面用法：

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

下载作品离线可播时，歌词也离线可用。下载流程在本地文件就绪后把字幕转成 LRC 并注册到
`AsmrLyrics`，播放时扩展点直接返回，不访问网络。

```java
/** 注册本地歌词；输入可以是标准 LRC，也可以是原始 VTT/SRT 文本（内部经 toLrc 规范化）。 */
public static void registerLocalLyrics(String mediaItemId, String lrcText);

/** 注销某个媒体项的本地歌词（换曲 / 删除下载后调用）。 */
public static void unregisterLocalLyrics(String mediaItemId);

/** 清空全部本地歌词（插件停用 / 换账号 / Provider 更换时调用）。 */
public static void clearLocalLyrics();

/** 查询某个媒体项是否已有本地歌词。 */
public static String localLyrics(String mediaItemId);

/** 原始 VTT/SRT/LRC 文本 → 规范 LRC；无法识别（台本/空文本）返回 null，不访问网络。 */
public static String toLrc(String subtitleText);
```

注册键与命中规则：

- `mediaItemId` 用播放时宿主回调里的 `MediaItem.getId()`（或本地播放的 track key），例如
  `saltasmr:asmr:<workId>:<fileId>:<nonce>` / `saltasmr:local:<workId>:<fileId>` / 任意自定义 id；
- 注册时同时写入「完整 id」与「稳定前缀」两个键（`saltasmr:asmr:<workId>:<fileId>`、
  `saltasmr:local:<workId>:<fileId>`），同一音频重建播放队列（nonce 变化）后仍能命中；
- 无稳定前缀的自定义 id 只做精确匹配。

播放时优先级：本地注册歌词 > 手动选择 > 自动匹配 > null。本地命中时直接返回，不读作品详情、
不下载字幕、Provider 零调用；Provider 未安装（例如完全离线）时本地歌词依然可用。

与下载流程的集成约定：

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

生命周期：`registerLocalLyrics` 写入进程内有界表（约 512 个键，≈256 条音频，近似 FIFO 淘汰），
不会无限增长；`AsmrLyrics.install()`（更换 Provider）/ `uninstall()` 会调用 `clearLocalLyrics()`。
若需要“重启后仍保留离线歌词”，由页面在启动后重新扫描已下载作品并再次 `registerLocalLyrics`
（组件不落盘）。

### 2.7 媒体身份反解

插件生成的 Salt 媒体项 id（`HostPlayback.prepare()`）形如：

```
saltasmr:asmr:<workId>:<fileId>:<nonce>
```

`AsmrLyrics.load(mediaItem.getId(), mediaItem.getTitle())`：

0. 先查本地离线歌词（完整 id / 稳定前缀）：命中直接返回，零网络、不依赖 Provider；
1. 校验前缀 `saltasmr:asmr:`，解析 `workId` / `fileId`；非本插件媒体项直接返回 `null`；
2. 用 `workId` 取作品详情（详情缓存或 5 分钟 LRU，最多 12 个作品）；
3. 再查手动选择（`workId + fileId/hash`）；未命中再用 `fileId` 定位音频做同目录匹配与跨目录
   同名回退；
4. 下载字幕文本（≤2 MiB，BOM 自动识别 UTF-8 / UTF-16LE / UTF-16BE）；
5. 转换 LRC；成功的 LRC 按 `workId:fileId`（手动选择额外带 `@textFileHash`）缓存 5 分钟
   （最多 64 条），同一曲目重复回调不重复下载。

### 2.8 弱网与详情缓存

弱网或瞬断时 `detail` 拉取可能失败（例：`IOException: ... Remote host terminated the handshake`），
手动选择同样依赖 detail。`AsmrService` 提供作品详情短期缓存，让歌词回调优先复用已经拿到的详情：

| 项 | 值 |
| --- | --- |
| 缓存键 | `workId`（`AsmrWorkDetail.work().id()`） |
| 容量 | LRU 8 个作品 |
| 过期 | 10 分钟（测试可反射调小） |
| 线程安全 | `synchronized(detailCacheLock)` + 有界 `LinkedHashMap` |

```java
/** 读取详情短期缓存；未命中 / 过期 / 非法 ID 返回 null（零网络）。 */
public AsmrWorkDetail cachedDetail(long workId);

/** 把已经拿到的详情写入缓存（播放路径预热；null / 缺作品 ID 忽略）。 */
public void cacheDetail(AsmrWorkDetail detail);
```

写入时机：

- `AsmrService.detail(long)` 网络成功后自动写入（显式 detail 仍每次走网络，用于刷新媒体地址）；
- `AsmrService.playWork(detail, index)` 开头把页面已拿到的 detail 预热进缓存，歌词回调可复用；
- `reloadSettings()`（token / 代理 / 域名变化）与 `close()` 清空缓存，确保不使用过期媒体地址。

**防降级**：页面播放单曲时会构造只含 1 个音频的 partial detail 并走 `playWork`。若缓存中已有同一
作品且音频文件更多的详情，`cacheDetail` 保留文件更多的旧详情并刷新其过期时间
（日志 `detail cache keep-larger work=... existing=N incoming=M`）；新详情文件更多时正常替换。
这样歌词回调仍能拿到完整文件列表。

歌词 Provider 行为（AsmrPlugin）：`detail(workId)` 先 `service.cachedDetail(workId)`，未命中再
`service.detail(workId)`（成功自动入缓存）；失败时抛给 `AsmrLyrics` 兜底返回 null。日志关键字：

- 命中：`lyrics: detail cache-hit work=... audio=N text=N`
- 网络成功：`lyrics: detail ok work=... audio=N text=N`
- 失败：`lyrics: detail unavailable work=... cause=...`
- 字幕下载失败：`lyrics: fetch failed cause=...`
- 缓存防降级：`detail cache keep-larger work=... existing=N incoming=M`

弱网表现：

- 网络失败但详情已缓存 → 歌词正常返回（零 detail 网络请求）；
- 网络失败且缓存未命中 → 歌词返回 null（不抛异常、不阻塞播放）；
- 缓存是进程内状态（不落盘），重启插件后首次播放仍需网络；失败结果不进缓存，下次回调会重试。

### 2.9 歌词检查

- `LyricsConverterContractTest`（离线）：VTT 向量（BOM、WEBVTT 头、cue 标识、`-->`、毫秒 /
  百分秒 / 1~6 位小数、`MM:SS`、`HH:MM:SS`、cue 设置、`<c>` / `<v>` 标签、实体、多行合并、
  排序去重、NOTE 块）；LRC 向量；容错；同目录匹配与跨目录同名回退（子目录音频 → 父目录字幕、
  最近祖先优先、多候选服务端顺序、`.txt` 不参与）；Provider 注入 / 卸载；缓存；
  PF4J `extensions.idx` 发现；
- `LyricsManualSelectionContractTest`（离线）：`matchSubtitle` / `subtitleCandidates`；
  手动选择优先级、三种键形态、清除与过期回退、并发；
- `LyricsLocalOfflineContractTest`（离线）：`toLrc`、本地歌词注册 / 注销 / 稳定前缀 / 优先级 /
  生命周期 / 并发；
- `DetailCacheContractTest`（离线）：详情缓存命中、过期、LRU、并发、播放预热、网络失败时复用缓存、
  防降级（完整详情后写入单音频 partial 仍保留完整详情，新详情文件更多时正常替换并刷新过期时间）；
- `AsmrLyricsLiveProbe`（真实网络）：列表找 `has_subtitle` 作品 → detail → 下载字幕（不下载音频）
  → 转 LRC → 走 `onAfterLoadLyrics` 完整链路；跨目录手动选择字幕并验证。

运行方式（独立目录，与并行构建的 `build/classes` 隔离）：

```powershell
$jdk = 'D:\DSH\新建文件夹\Salt-Asmr-One\.tools\jdk\jdk-25.0.5.1+2'
$hostPkg = 'C:\Program Files (x86)\Steam\steamapps\common\Salt Player for Windows\app\ffmpeg-x64.dll'
$root = 'D:\DSH\新建文件夹\Salt-Asmr-One'
# 1) 主代码 -> build\test-classes-auth\main-classes（并把 src/main/resources 复制进去）
# 2) 测试 -> build\test-classes-auth\test-classes，classpath 含 main-classes + 宿主归档
& "$jdk\bin\java.exe" -Dfile.encoding=UTF-8 -cp "build\test-classes-auth\test-classes;build\test-classes-auth\main-classes;$hostPkg" io.github.saltasmr.test.LyricsManualSelectionContractTest
```

0.2.7 登录 / 歌词检查结果：`AsmrAuthContractTest` 65 / 0、`LyricsConverterContractTest` 63 / 0、`LyricsManualSelectionContractTest` 49 / 0、`LyricsLocalOfflineContractTest` 53 / 0、`DetailCacheContractTest` 47 / 0、`AsmrLoginLiveProbe` 15 / 0、`AsmrLyricsLiveProbe` 14 / 0；整包验证 PASS 1502 / FAIL 0。

---

## 三、限制与风险

1. `.txt` 台本不是歌词：没有时间轴，永远不返回；只有台本时宿主保持无歌词 / 默认回退。
2. 无字幕 / 下载失败 / 解析失败 → `null`：不抛异常、不阻止播放；宿主继续自身歌词逻辑，
   下次播放重新尝试（失败结果不进缓存）。
3. 首次播放可能延迟歌词显示：歌词回调在宿主 IO 线程同步下载字幕（单次网络请求，超时由
   `AsmrApi` 控制）；之后 5 分钟内命中缓存，不阻塞 UI 线程。
4. 同目录优先，跨目录同名回退：同一作品里不同目录可能有同名音频（例如 `WAV/` 与 `WAV/无SE/`）；
   同目录未命中时按归一化基名跨目录匹配，多个候选按同目录 > 父目录 / 最近祖先 > 其它目录优先，
   再按服务端顺序取第一个。手动选择可跨目录。
5. 字幕命名需要命中四个同目录候选（`aa.vtt` / `aa.mp3.vtt` / `aa.lrc` / `aa.mp3.lrc`）或跨目录
   同名回退规则。
6. VTT 多行 cue 合并为一行（空格连接）：宿主 LRC 显示模型按行展示，换行信息会丢失。
7. cue 结束时间被丢弃：LRC 只有开始时间；结束时间由宿主按下一行 / 默认策略处理。
8. LRC 直传不做字号 / 翻译格式化：只去 BOM、统一换行；翻译行按原文件保留。
9. 缓存是进程内静态状态：插件停用时应调用 `AsmrLyrics.uninstall()`，否则热重载后可能持有旧
   Provider 引用；未注入时扩展点返回 `null`。
10. 登录 token 持久化不在本组件：`AsmrApi` 只维护内存 token；`AsmrService` 负责写
    `access.token`（密码不落盘），并确保登录失败不覆盖旧 token。
11. 登录 / 歌词真实检查需要网络；本机经系统代理（注册表 `127.0.0.1:7897`）验证。
12. 宿主版本差异：`onAfterLoadLyrics` 与 `PlaybackExtensionPoint.MediaItem` 来自 Salt 1.20.0
    宿主归档；升级宿主后重跑 `HostAbiProbe` 与离线检查。
13. 手动选择是进程内内存状态（不落盘）：插件停用 / 换账号 / 更换 Provider 时自动清空。
14. 手动选择的键形态建议统一：对同一音频使用同一种形态（推荐 `AsmrAudioFile.hash()`）。
15. 本地离线歌词是进程内内存状态（不落盘、有界约 256 条音频）：插件停用 / 换 Provider 时清空；
    重启后由下载 / 页面流程重新扫描并注册。删除下载时调用 `unregisterLocalLyrics`。
16. 本地歌词注册键：完整媒体项 id（含 nonce）与稳定前缀都会写入；自定义 id 只做精确匹配。
    注册前先用 `toLrc` 校验，无法识别的文本（台本等）会被静默忽略。
17. 详情缓存防降级：新的详情音频数比已缓存少（单曲 partial）时保留旧详情；若旧缓存明显过期或
    用户显式刷新详情，仍以显式 `detail()` 的网络结果为准。
