# ASMR.ONE API 客户端说明（Salt ASMR One 0.2.6）

本文记录 `io.github.saltasmr.asmr` 包的实现约定，以及对 `https://api.asmr.one/api` 的匿名与
只读实测结果。实现目标：为插件原生 UI（列表 / 搜索 / 详情 / 封面 / 登录 / 收藏 / 歌单 / 下载）
和播放层（取音频媒体地址）提供可靠、可离线测试的 Java 客户端。

**0.2.6 构建：55 Java + 3 Kotlin/Compose + 4 资源 → `plugin-io.github.saltasmr.asmrone-0.2.6.spmod`（759,689 字节 / 741.9 KB），exit 0；验证：PASS 1355 / FAIL 0（HostAbiProbe 142、NativeUiAbiProbe 284、AsmrOffline 394、AsmrApiLive 148、PluginHarnessTest 63 checks 等全部通过）。**

## 1. 代码位置与依赖约束

| 类型 | 说明 |
| --- | --- |
| `AsmrApi` | 公共客户端入口；网络、鉴权、代理、多域名、下载、完整文件树 |
| `AsmrException` | `IOException` 子类；携带 HTTP `statusCode` 与服务端 `detail` |
| `AsmrJson` | 自研最小 JSON 解析器，带资源上限 |
| `AsmrWork` / `AsmrAudioFile` / `AsmrTextFile` / `AsmrWorkDetail` / `AsmrPage` | 作品与分页模型 |
| `AsmrFile` / `AsmrDirNode` | 完整文件树模型（audio/text/image/pdf/other + 目录层级） |
| `AsmrAuth` / `AsmrUser` | 登录结果与用户信息 |
| `AsmrPlaylist` / `PlaylistMembership` / `AsmrVa` | 歌单、歌单成员状态、声优 |
| `SearchFilter` | 搜索 / 浏览筛选（order / sort / subtitleOnly） |

- 主代码**只依赖 `java.base`**：网络用 `HttpURLConnection`，没有 `java.net.http`、
  `jdk.httpserver`、`java.sql` 等模块依赖。
- 不引入任何第三方库（无 gson / jackson / kotlin）。
- 请求统一显式设置 `User-Agent: SaltAsmrOne/1.0 (Windows)`；JSON 请求
  `Accept: application/json`；二进制资源 `Accept: image/*,*/*;q=0.8`；
  `Accept-Encoding: identity`。
- 手动跟随 301/302/303/307/308（最多 5 跳），跨源重定向自动丢弃 `Authorization`。

## 2. 端点与实测结果（匿名可读公开作品）

| 端点 | 方法 | 实测 |
| --- | --- | --- |
| `/works?page=&pageSize=&subtitle=0&order=create_date&sort=desc` | GET | 200，`works` 20 条，`totalCount` 62978 |
| `/search/{urlencode(keyword)}?page=&pageSize=&order=create_date&sort=desc&subtitle=0&includeTranslationWorks=true` | GET | 200，`耳语` 搜索 totalCount 86 |
| `/recommender/popular` | POST | 200，body `{"keyword":" ","page":1,"pageSize":N,"subtitle":0,"localSubtitledWorks":[],"withPlaylistStatus":[]}`，totalCount 100 |
| `/tracks/{workId}?v=1` | GET | 200，顶层为 JSON 数组（目录树） |
| `/cover/{id}.jpg?type=main\|sam\|240x240` | GET | 200，`image/jpeg`，实测 67793 字节 |
| `/media/stream/{workId}/{fileId}` | GET | 200/206，公开作品无需额外鉴权头 |
| `/works/{id}` | GET | **401**（匿名不可用，见 §6） |
| `/review?page=&pageSize=&order=updated_at&sort=desc` | GET | **需登录**：匿名 401 `{"error":"No authorization token was found"}`；返回 `{works:[],pagination:{}}` |
| `/playlist/get-playlists?page=` | GET | **需登录**：匿名 401；返回 `{playlists:[...],pagination:{page,pageSize,totalCount}}` |
| `/playlist/get-playlist-works?id={uuid}&page=&pageSize=` | GET | **需登录**（id 是 UUID 字符串）：`id=1` → 400 `id: Invalid value`；合法 UUID 匿名 401；不存在的 UUID → 404 `playlist.playlistNotFound` |
| `PUT /review`（body `{"work_id":<int>,"progress":"marked\|listening\|listened\|replay\|postponed"}`） | PUT | **需登录**：匿名/错误 token 均 401；非法 progress 本地拒绝 |
| `/works/{id}?v=2` | GET | **需登录**：读取作品当前标记 progress；匿名 401 |
| `POST /playlist/add-works-to-playlist`、`/playlist/remove-works-from-playlist`（body `{"id":"<uuid>","works":[<int>]}`） | POST | **需登录**：匿名/错误 token 均 401 |
| `/playlist/get-work-exist-status-in-my-playlists?workID=&page=&version=2` | GET | **需登录**：返回 `{playlists:[{...,exist:true/false}],pagination:{}}` |
| `/playlist/create-playlist`（body `{"name","privacy","locale","description","works"}`） | POST | **需登录**：匿名/错误 token 均 401（端点存在） |
| `/circles/{id}/works?page=&pageSize=&subtitle=0&order=create_date&sort=desc` | GET | 200，**真过滤**：circle 1005704 totalCount=175 |
| `/vas/{uuid}/works?page=&pageSize=&subtitle=0&order=create_date&sort=desc` | GET | 200，**真过滤**：声优 2072e5eb… totalCount=372 |
| `/circles/{id}` | GET | 200：`{id,name,source_type,source_id,i18n}`（单数 `/circle/{id}` 反而 401） |

补充实测：

- `pageSize` 参数在 `/works`、`/search/{kw}`、`/recommender/popular` 上都生效（实测 5 / 50 均可），
  `pagination.pageSize` 会回显实际值。
- `order` 支持 `create_date`、`release`、`dl_count`、`rate_average_2dp` 等；`sort` 取 `desc`/`asc`。
- `page=0` 返回 400；客户端把 `page<1` 归一到 1，`pageSize<=0` 归一到 20，`pageSize>100` 截断到 100。
- `GET /tracks/{id}` 不带 `v=1` 也能返回 200，但客户端固定携带 `v=1`。
- **`GET /works/{id}` 匿名返回 401**，因此详情页作品元数据只能复用列表快照或用 tracks 的
  `workTitle` 合成（见 §5）。
- **媒体 URL host 有两种**：`api.asmr.one` 代理形式（`/api/media/stream/{workId}/{fileId}`）或
  `raw.kiko-play-niptan.one` / `fast.kiko-play-niptan.one` 直连 CDN；两者均 https，公开作品可直接
  GET/HEAD，支持 Range。
- **多域名**：`https://api.<domain>/api` 对 asmr.one / asmr-100.com / asmr-200.com / asmr-300.com
  均可访问；封面 URL 会跟随当前域，媒体 URL 可能走 api 域或 CDN。客户端默认 auto 探测并故障切换。
- **搜索 order 白名单**为 `create_date` / `release` / `dl_count` / `rate_average_2dp`
  （`updated_at` 返回 400）；`sort` 仅 `asc` / `desc`；`subtitle=1` 会过滤掉无字幕作品
  （`耳语` 搜索 totalCount 86 → 71）。
- **社团/声优浏览**：`/works?circle_id=`、`/works?va_id=` / `?va=` 都是**静默忽略**
  （totalCount 仍 62978）；真过滤必须走 `/circles/{id}/works` 与 `/vas/{uuid}/works`。
- **RJ 搜索**：`/search/RJ01683351` 命中 3 条（语言版本），`RJ1683351`（未补零）0 条，
  小写 `rj01683351` 同样命中；RJ 号需 8 位补零。

## 3. 列表响应结构（`works` / `search` / `popular` 相同）

```json
{
  "works": [
    {
      "id": 1683351,
      "title": "【简体中文版】……",
      "circle_id": 1005704,
      "name": "原初の白【特典全部更新】",
      "nsfw": true,
      "release": "2026-10-02",
      "create_date": "2026-11-01",
      "dl_count": 53,
      "rate_average_2dp": 0,
      "has_subtitle": true,
      "vas": [{"id": "2072e5eb-...", "name": "雲八はち"}],
      "tags": [{"name": "纯爱/甜蜜", "i18n": {"zh-cn": {"name": "亲热/甜蜜"}}}],
      "source_id": "RJ01683351",
      "source_type": "DLSITE",
      "mainCoverUrl": "https://api.asmr.one/api/cover/1683351.jpg?type=main",
      "samCoverUrl": "https://api.asmr.one/api/cover/1683351.jpg?type=sam",
      "thumbnailCoverUrl": "https://api.asmr.one/api/cover/1683351.jpg?type=240x240"
    }
  ],
  "pagination": {"currentPage": 1, "pageSize": 20, "totalCount": 62978}
}
```

**pagination 实际字段名：`currentPage`、`pageSize`、`totalCount`。** 客户端同时容忍
`current_page` / `page` / `page_size` / `total_count` / `total` 等变体；缺 `pagination` 时回落到
请求参数，`totalCount` 记 -1。

列表字段映射到 `AsmrWork`：

| JSON | 模型 |
| --- | --- |
| `id` / `title` | `id` / `title` |
| `name`（缺省退回 `circle.name`） | `circleName` |
| `tags[].name`（空串时退回 `i18n.zh-cn/en-us/ja-jp.name`） | `tags` |
| `vas[].name` / `vas[].id` | `vas` / `voiceActors` |
| `mainCoverUrl` / `thumbnailCoverUrl`（缺省退 `samCoverUrl`） | `coverUrl` / `thumbnailUrl` |
| `release` / `create_date` / `dl_count` / `rate_average_2dp` / `nsfw` / `has_subtitle` | 同名字段 |
| `source_id` / `source_type` / `circle_id` | `sourceId` / `sourceType` / `circleId` |

`AsmrWork` 当前为 17 组件 record，保留旧 13 参构造器（新字段默认空串 / 0 / 空列表），
`hasSourceId()` 判断 RJ 号是否存在。

## 4. 封面 URL 规则

1. 优先使用响应里的 `mainCoverUrl` / `thumbnailCoverUrl` / `samCoverUrl`；
2. 缺字段时按客户端自身 API 根拼接（对外部 API 根即 `https://api.asmr.one/api`）：

```
{baseUrl}/cover/{id}.jpg?type=main        -> coverUrl 缺省
{baseUrl}/cover/{id}.jpg?type=240x240     -> thumbnailUrl 缺省
```

`fetchBytes(coverUrl)` 直接下载原始字节；调用方按 magic 判断（JPEG `FF D8 FF`、
PNG `89 50 4E 47 ...`）。实测 `type=main` 为 JPEG、67793 字节。

## 5. 详情（tracks 目录树）与拍平规则

`GET /tracks/{workId}?v=1` 顶层是数组，节点实测字段：

```json
{
  "type": "folder|audio|text|other|image|pdf",
  "title": "文件名或目录名",
  "hash": "1683351/1965843",
  "work": {"id": 1683351, "source_id": "RJ01683351", "source_type": "DLSITE"},
  "workTitle": "作品标题",
  "mediaStreamUrl": "https://raw.kiko-play-niptan.one/media/stream/...",
  "mediaDownloadUrl": "https://raw.kiko-play-niptan.one/media/download/...",
  "streamLowQualityUrl": "https://fast.kiko-play-niptan.one/media/stream/...",
  "duration": 342,
  "size": 99018946,
  "children": [ ... ]
}
```

拍平规则（`AsmrWorkDetail`）：

- 带非空 `children` 的节点递归下钻（目录本身不产出音频/文本条目）；
- `type=="text"` → `textFiles`；文本判定优先于扩展名（`.wav.vtt` 归文本）；
- `type=="audio"` → `audioFiles`；类型缺失/未知时退回扩展名白名单
  `wav, mp3, flac, m4a, aac, ogg, opus, wma`；
- 音频 / 文本 URL 优先 `mediaStreamUrl`，缺失时退回 `mediaDownloadUrl`；两者都没有的节点跳过；
- `id` = `hash` 最后一个 `/` 之后的数字（`1683351/1965827` → `1965827`），无法解析为 -1；
- `size` 缺失为 -1；递归深度上限 12 层（服务端实测目录不超过 4 层）。

完整文件树（`allFiles` / `tree`）：

```java
// 叶子文件（audio/text/image/pdf/other）；url 可空；folder 为相对目录（根 ""）
public record AsmrFile(String type, String title, String hash, String url,
                       long size, String folder, String downloadUrl) {
    public AsmrFile(String type, String title, String hash, String url, long size, String folder);
    boolean isAudio(); boolean isText(); boolean isImage(); boolean isPdf(); boolean isOther();
    boolean hasUrl(); boolean hasDownloadUrl(); String preferredDownloadUrl();
}

// 目录树节点；顺序 = 服务端顺序，空目录保留
public record AsmrDirNode(String name, String path, List<AsmrDirNode> folders, List<AsmrFile> files) {
    boolean isEmpty(); List<AsmrFile> flattenFiles();
}

// AsmrWorkDetail 当前 5 组件；旧 3 参构造器与 audioFiles()/textFiles() 保留
public record AsmrWorkDetail(AsmrWork work,
                             List<AsmrAudioFile> audioFiles,
                             List<AsmrTextFile> textFiles,
                             List<AsmrFile> allFiles,
                             AsmrDirNode tree) {
    public AsmrWorkDetail(AsmrWork, List<AsmrAudioFile>, List<AsmrTextFile>);
    public AsmrDirNode folderTree();
}
```

- 文件类别：显式 `type=audio/text/image/pdf` 优先；否则按扩展名（pdf → pdf；
  wav/mp3/flac/m4a/aac/ogg/opus/wma → audio；vtt/lrc/txt/ass/srt → text；
  png/jpg/jpeg/webp/gif/bmp → image）→ 其它为 other。
- `allFiles` 是深度优先、服务端顺序的全部叶子；`tree` 还原目录层级（含空目录）；根节点 name/path 为空串。
- `AsmrFile.url`：stream 优先（`mediaStreamUrl`，缺失回退 `mediaDownloadUrl`），播放/预览用；
  `downloadUrl`：tracks 原始 `mediaDownloadUrl`（可空），保存原文件用。

### 详情里的作品元数据

`AsmrWorkDetail.work` 需要完整的 `AsmrWork`，但 `GET /works/{id}` 匿名实测返回 **401**，因此：

1. 若本实例此前通过 `works()` / `search()` / `popular()` / `review()` / `playlistWorks()` 见过该作品，
   则复用那份完整快照（有界 LRU，最多 512 条）；
2. 否则用 tracks 节点上的 `workTitle` 合成最小元数据（id + title + 按 §4 规则拼的封面），
   其它字段为空/0，**不会**伪造假数据。

## 6. 错误格式与异常映射

实测错误体均为 JSON：

| 状态 | 示例 body |
| --- | --- |
| 400 | `{"errors":[{"value":"0","msg":"Invalid value","param":"page","location":"query"}],"error":"page: Invalid value"}` |
| 401 | `{"error":"No authorization token was found"}` |
| 404 | `{"error":"未找到该音声"}` |

客户端统一抛 `AsmrException`（`IOException` 子类）：

- HTTP 非 2xx：`statusCode()` 为真实状态码，`detail()` 为解析出的 `error`（或 `errors[].msg`）
  摘要（截断 200 字符、清洗控制字符、不包含 token/媒体完整地址）；
- 网络失败 / 超时 / JSON 解析失败 / 客户端已关闭：`statusCode()==-1`，消息可读；
- 错误响应体超过 4 KiB 或不是 JSON 时退回纯文本摘要；
- 消息中只出现目标 **host**，不打印 token、Cookie 或完整媒体 URL。
- 需要登录的接口在 401/403 时统一抛中文「需要登录」的 `AsmrException`。

## 7. 媒体地址与播放

- 音频 URL 均来自 tracks：`mediaStreamUrl`（优先）或 `mediaDownloadUrl`，实测均为 https；
- host 可能是 `api.asmr.one`（`/api/media/stream/{work}/{file}` 代理）或
  `raw.kiko-play-niptan.one` / `fast.kiko-play-niptan.one` CDN；
- 公开作品无需额外鉴权头；实测 `Range: bytes=0-1` 返回 **206**、`Content-Type: audio/wav`、
  `Content-Range: bytes 0-1/99018946`；
- `fetchBytes` 只用于封面 / 字幕等小资源，**不要**用它下载整段音频（上限 32 MiB 会直接拒绝）；
- token 只发给与 API 根**同源（host+port）**的请求；CDN / 跨源重定向不携带。

### 7.1 登录态媒体鉴权头 `mediaHeadersFor(String mediaUrl)`

```java
public Map<String, String> mediaHeadersFor(String mediaUrl);
```

- 仅当媒体地址与 API 根**同源**（默认 `https://api.asmr.one:443`，host 精确为 `api.asmr.one`）
  且实例已有 token 时返回 `{"Authorization": "Bearer <原始 token>"}`；
- CDN 域名与其它 host 一律返回空 Map；null/空白/非法 URL 也返回空 Map，不抛异常、不打印 token；
- 与 `fetchBytes` 的 token 同源策略一致；
- 传输层只允许把该头发给 https + host=api.asmr.one 的上游（见 `HOST_ABI_REPORT.md` 的
  `MediaLease` 白名单与 sanitize）。

匿名 detail 实测：音频媒体 host 全部为 `raw.kiko-play-niptan.one`，文本媒体 host 全部为
`api.asmr.one`；公开作品的 api 媒体流对匿名与错误 token 均返回 200，登录限定作品才会 401。

## 8. Token / 代理 / 超时 / 关闭

### 8.1 确定性代理解析（不依赖 JVM 启动参数）

插件运行在 Salt 的 JVM 内，启动参数通常没有 `-Djava.net.useSystemProxies=true`；而 JDK 的默认
`ProxySelector` 只在类初始化时读一次该属性。`AsmrApi` 因此实现了确定性回退，每次请求按以下优先级
解析代理：

1. **显式覆盖** `setProxyOverride("127.0.0.1:7897")`（最高优先级，`null`/空白取消）；
2. `systemProxy=false` → `Proxy.NO_PROXY` 直连；
3. `systemProxy=true` → `ProxySelector.getDefault().select(uri)`，返回非 DIRECT 就直接用；
4. 否则用 `java.base` 的 `ProcessBuilder` 执行
   `reg query "HKCU\Software\Microsoft\Windows\CurrentVersion\Internet Settings"`，
   解析 `ProxyEnable`（`0x1` 才启用）、`ProxyServer`
   （支持 `127.0.0.1:7897` 与 `http=...;https=...`，按目标 scheme 取对应项并回退）；
5. 都没有 → 直连。

- 注册表查询结果（含“无代理”结果）**缓存 60 秒**，不会每个请求都启动 `reg.exe`；
  进程带 1.5 秒超时，`reg` 不存在 / 非 Windows / 解析失败一律按直连处理；
- 解析函数 `AsmrApi.parseWindowsProxyRegOutput(regOutput, scheme)` 是公开纯函数，便于离线单测；
- **公开工具 `AsmrApi.detectSystemProxyHostPort()`**：按同一注册表规则返回 `"host:port"`
  （本机实测 `127.0.0.1:7897`），无可用代理返回 `null`；只读注册表、不访问网络、60 秒缓存、
  **不抛未检查异常**、不打印任何凭据。供插件 UI / loopback 传输层在宿主 JVM 未开启
  `useSystemProxies` 时构造上游代理；
- 策略对 API 与 CDN **一视同仁**；token 是否附带只由「与 API 根同源」决定，与代理无关。

### 8.2 其余约定

- `new AsmrApi(baseUrl, token, systemProxy, timeoutMs)`：
  - `token` 空/空白视为匿名；`timeoutMs<=0` 使用默认 15 秒，同时作为 connect / read 超时。
- 支持 `http.proxyHost` / `https.proxyHost` 等标准属性（由 `ProxySelector` 步骤消费）；
- `setToken(null)` 恢复匿名；`close()` 后清空 token、代理覆盖与缓存，任何网络方法立即抛
  `AsmrException("AsmrApi 已关闭，拒绝新请求")`；`close()` 可重复调用；
- 实例可跨线程使用：token / closed / 代理覆盖用 volatile 发布，作品缓存与代理缓存加锁，
  连接均为请求内私有。

## 9. JSON 解析器上限（`AsmrJson`）

默认 `DEFAULT_LIMITS`：

| 上限 | 默认值 |
| --- | --- |
| 输入字节数 | 8 MiB |
| 容器嵌套层数 | 32 |
| 值节点总数（含容器） | 200 000 |
| 单字符串长度 | 1 000 000 字符 |

- 严格 RFC 8259 核心语法：拒绝尾随内容、未转义控制字符、前导零、`+1`、`.5`、`1.`、非法转义、
  非法 UTF-8；兼容 UTF-8 BOM；重复键后者覆盖；
- 整数（无小数/指数）解析为 `Long`（超出 long 范围降级 `Double`），其它数字为 `Double`；
- `AsmrJson.Limits` 可用于测试/特殊场景自定义上限，任一超限抛 `IOException`；
- 超大 / 超深响应在解析层就被拒绝，不会把异常留给 UI 或堆。

## 10. 登录、收藏与歌单

### 10.1 登录与用户

```java
public AsmrAuth login(String name, String password) throws IOException;
public AsmrUser fetchMe() throws IOException;
public String getToken();     // 脱敏诊断值（***末4位）
public boolean hasToken();
public void logout();         // 等价 setToken(null)，不访问网络
```

- 协议：`POST /auth/me`，body `{"name":"<用户名>","password":"<密码>"}`；
  成功返回 `{"user":{...},"token":"<JWT>"}`，之后请求带 `Authorization: Bearer <token>`；
- `AsmrAuth.token()` 是唯一返回原始 token 的入口，只允许用于写入宿主配置；`getToken()` 永远返回脱敏值；
- 登录失败（401/403/429/5xx/网络/非 JSON/缺 token）统一中文 `AsmrException`，异常
  message/detail/toString/cause 链**都不含密码**（服务端回显也会被替换为 `***`）；
- 登录成功才应用 token；失败不保留旧 token。密码不落盘、不进日志。

### 10.2.6 收藏 / 歌单 / 标记

```java
// 收藏（需登录；401 → 中文「需要登录」）
public AsmrPage<AsmrWork> review(int page, int pageSize) throws IOException;

// 我的歌单（需登录；返回当前页列表）
public List<AsmrPlaylist> playlists(int page) throws IOException;

// 歌单内作品（需登录；playlistId 是 UUID 字符串）
public AsmrPage<AsmrWork> playlistWorks(String playlistId, int page, int pageSize) throws IOException;

// 标记（PUT /review；progress 白名单 marked/listening/listened/replay/postponed）
public void updateMarkStatus(long workId, String progress) throws IOException;
public String markStatus(long workId) throws IOException;   // 未标记返回 null

// 加入 / 移出歌单
public void addWorkToPlaylist(String playlistId, long workId) throws IOException;
public void removeWorkFromPlaylist(String playlistId, long workId) throws IOException;
public List<PlaylistMembership> workPlaylistStatus(long workId, int page) throws IOException;
```

新增记录类型：

```java
public record AsmrPlaylist(String id, String name, long workCount, String mainCoverUrl,
                           String description, String updatedAt, String userName) {
    boolean isValid();
}

public record PlaylistMembership(AsmrPlaylist playlist, boolean contains) {
    boolean exists();
}
```

- 收藏返回与列表同构 `{works:[...],pagination:{...}}`；
- 歌单 id 必须是 UUID 字符串；`playlistWorks("__SYS_PLAYLIST_LIKED", ...)` 会 400，哨兵只用于
  展示层名称映射（「我喜欢的」「我标记的」）；
- `markStatus` 读取 `GET /works/{id}?v=2`，容错读取 `progress` / `markStatus` / `mark_status` /
  `userProgress` 及嵌套 `review.progress`；无标记返回 `null`；
- 需要登录的接口匿名/错误 token 一律 401，异常中文含「需要登录」。

### 10.3 新建歌单

```java
public AsmrPlaylist createPlaylist(String name) throws IOException;
```

- `POST /playlist/create-playlist`，body `{"name":...,"privacy":0,"locale":"","description":"","works":[]}`；
  privacy 0=私享 1=不公开 2=公开，本方法固定 0；
- 返回解析优先响应里的歌单对象/id，否则 `playlists(1)` 按名回查；都失败抛 `AsmrException`，不返回假 id；
- 系统保留名（`__SYS_PLAYLIST_LIKED` / `__SYS_PLAYLIST_MARKED`）本地拒绝；
- 删除歌单未实现：官方 Web 主 bundle 没有 delete 调用，端点无法确认，UI 不展示删除入口。

## 11. 搜索筛选与浏览筛选

```java
public AsmrPage<AsmrWork> search(String keyword, SearchFilter filter, int page, int pageSize)
        throws IOException;
public AsmrPage<AsmrWork> works(int page, int pageSize, SearchFilter filter) throws IOException;

public record SearchFilter(String order, String sort, boolean subtitleOnly) {
    static final List<String> ORDERS = List.of("create_date", "release", "dl_count", "rate_average_2dp");
    static final List<String> SORTS  = List.of("asc", "desc");
    static final SearchFilter DEFAULT = new SearchFilter(null, null, false);
}
```

- `SearchFilter` 构造时白名单校验：order/sort 空白使用默认值，非法值抛 `IllegalArgumentException`
  （不会发请求）；`filter=null` 等价 `SearchFilter.DEFAULT`。
- 搜索端点：`GET /search/{keyword}?page=&pageSize=&order=&sort=&subtitle=&includeTranslationWorks=true`；
  实测 `order=create_date/release/dl_count/rate_average_2dp` 均 200，`updated_at` → 400；
  `sort=asc/desc`；`subtitle=1` 使 `耳语` totalCount 86 → 71。
- `/works` 的 `order`/`sort` 服务端真实生效；`subtitle=1` 实测 totalCount 62978 → 8059。
- 旧 `search(String,int,int)` 与 `works(page,pageSize,order,sort)` 保留原行为。
- 「最新」= `works(...)`（默认 create_date desc）；「热门」= `popular(page,pageSize)`
  （不是 works 的排序；`order=dl_count` 只是按下载量排序，不等于官方热门推荐）。

## 12. 多域名与故障切换

```java
public void setDomain(String domain);              // "auto" | "asmr.one" | "asmr-100.com" | ...
public void setBaseUrl(String baseUrl);            // 直接指定 API 根（空值 = auto）
public void setDomainCandidates(List<String> baseUrls); // 自定义 auto 候选
public String currentDomain();                     // 当前域名，如 asmr.one
public String currentBaseUrl();                    // 当前 API 根
public boolean isAutoDomain();
```

- **默认 auto**（仅当构造 baseUrl 为默认 `https://api.asmr.one/api` 时；显式 base 保持固定）；
  优先级 `asmr.one → asmr-100.com → asmr-200.com → asmr-300.com`。
- 探测 `GET {base}/works?page=1&pageSize=1`，短超时（min(timeout, 4s)）、匿名（不发送 token）；
  **成功缓存 10 分钟**，四域全失败 60 秒后重试。探测/请求都失败时按候选顺序切换。
- 请求过程中遇到网络/超时（`statusCode()==-1`）或 5xx 会自动切下一个域重试（最多候选数 - 1 次）；
  4xx 语义错误不切换。
- token 只发给与**当前域**同源的请求；切域后 token 保留。封面/媒体 URL 始终按服务端返回原样使用。
- `setDomain("auto")` 重置为默认四域并清空探测缓存；`setDomain("asmr-200.com")` 固定为
  `https://api.asmr-200.com/api`。

实测四域名 `/works` 均 200；封面 host 随当前域变化；auto 默认选用 asmr.one。

## 13. 下载器与 R18 限制

### 13.1 下载

```java
public interface AsmrApi.DownloadProgress {   // 单方法接口，可直接 lambda；可传 null
    void onProgress(long downloaded, long total); // total 未知 = -1；完成时再回调一次
}
public void downloadTo(String url, java.nio.file.Path target,
                       AsmrApi.DownloadProgress progress) throws IOException;
```

- 代理与普通请求一致；`Authorization` 与 `mediaHeadersFor` 同域策略（仅 API 根同源带 Bearer，
  CDN 不带）；手动跟随 301/302/303/307/308（≤5 跳），跨源重定向丢弃 token；
- 支持 HTTP 200/206；短读/超时/断线最多重试 3 次，已写入部分用 `Range: bytes=N-` 续传
  （服务端忽略 Range 时自动从头重下）；
- 先写 target 同目录临时 `.part` 文件，成功后 `ATOMIC_MOVE` 覆盖 target（不支持时
  `REPLACE_EXISTING`）；失败/取消删除临时文件、旧目标文件不变；自动创建父目录；
- 非 2xx → 带状态码 `AsmrException`（401/403 中文「需要登录后才能下载该文件」）；
  不打印 URL/token；
- 取消：在 `onProgress` 抛 RuntimeException（如 `CancellationException`）立即中止清理；
  `Thread.interrupt()` → `AsmrException("下载已取消", -1)`；`Future.cancel(true)` 可行。

### 13.2 R18 / NSFW 服务端筛选：不支持，只能客户端过滤 + 补页

匿名实测（对比 totalCount 与返回项 `nsfw` 分布，base `/works?...&subtitle=0`）：

| 参数 | 结果 |
| --- | --- |
| `nsfw=true` / `false` / `1` / `0` / `exclude` / `only` | 200，totalCount 仍 62978，`nsfw` 分布不变 |
| `includeNSFW=true/false`、`includeNsfw`、`include_nsfw` | 同上（被静默忽略） |
| `r18=true/false`、`work_attributes=`、`age_category_string=` | 同上（被静默忽略） |
| `/search` 同参数组合 | 200，totalCount 仍 86，分布不变 |

结论：服务端没有 R18/NSFW 过滤参数。UI 侧只能：

1. 客户端按 `AsmrWork.nsfw()` 过滤当前页；
2. 过滤后不足一页时继续请求下一页（最多连续 5 空页后放弃）；`pagination.totalCount` 是原始总数；
3. 需要稳定结果时可结合 `subtitle=1` 等真正生效的服务端参数缩小范围。

## 14. RJ / 社团 / 声优 / 声优浏览

```java
public AsmrPage<AsmrWork> circleWorks(long circleId, int page, int pageSize) throws IOException;
public AsmrPage<AsmrWork> vaWorks(String vaIdOrName, int page, int pageSize) throws IOException;
public static final String SYSTEM_PLAYLIST_PREFIX = "__SYS_PLAYLIST_";

public record AsmrVa(String id, String name) { boolean hasId(); boolean isValid(); }
```

- 列表接口（works / search / popular / review / playlistWorks）全部解析 `sourceId` / `sourceType` /
  `circleId` / `voiceActors`；
- `sourceId`：DLsite 作品编号（`RJ01683351` 等，缺失空串）；`sourceType`：如 `DLSITE`；
  `circleId`：社团数字 id（`circle_id` 或 `circle.id`，未知 0）；`voiceActors` 的 id 是 UUID 字符串；
  旧 `vas()` 名字列表保持原样（与 voiceActors 顺序一致）；
- detail 在没有列表快照时只能合成最小元数据，有快照时通过内部 512 条 LRU 复用 sourceId / circleId /
  voiceActors；
- `vaWorks`：UUID → `GET /vas/{uuid}/works`（真过滤）；其它值 → 名字模糊搜索 `search(name)`
  （可能命中标题，精确浏览请用 `AsmrVa.id()`）；
- `circleWorks`：`GET /circles/{id}/works`（真过滤）；`/works?circle_id=` / `?va_id=` 被服务端静默忽略。

RJ 搜索实测：`RJ01683351` totalCount 3（简中/繁中/日文原版），`RJ1683351` 0 条（需 8 位补零），
小写可命中；社团名搜索 totalCount 与 circleWorks 一致；声优名搜索为模糊匹配。

## 15. 测试与验证

```powershell
# 离线契约（build/test-classes，无需宿主归档）
& "<JDK>\bin\javac.exe" --release 25 -encoding UTF-8 -proc:none -cp "build\classes" -d build\test-classes `
  src\test\java\io\github\saltasmr\test\AsmrTestSupport.java `
  src\test\java\io\github\saltasmr\test\AsmrJsonContractTest.java `
  src\test\java\io\github\saltasmr\test\AsmrOfflineContractTest.java `
  src\test\java\io\github\saltasmr\test\AsmrProxyContractTest.java `
  src\test\java\io\github\saltasmr\test\AsmrAuthContractTest.java
```

覆盖范围：

- `AsmrJsonContractTest`：转义 / Unicode / 代理对 / BOM、整数与浮点（含 Long 边界）、顶层标量、
  重复键、非法输入拒绝、四类资源上限；
- `AsmrOfflineContractTest`：本地 `HttpServer` fixture 验证列表与分页、搜索关键词编码、热门 POST
  body、tracks 拍平与完整文件树、错误码/超时/超大响应、302 跟随、token 同源、收藏/歌单/标记、
  搜索筛选、多域名探测、下载器、RJ/社团/声优/创建歌单；
- `AsmrProxyContractTest`：假 `reg query` 输出解析、`detectSystemProxyHostPort()` 只读探测、
  `setProxyOverride` 优先级与真实生效；
- `AsmrAuthContractTest`：登录请求体/头、200/401/403/500、非 JSON、密码不泄漏、`fetchMe`、`logout`。

真实网络探针：`AsmrApiLiveProbe`（列表 / 搜索 / 热门 / 详情 / 封面 / 媒体 Range / 多域名 /
完整文件树 / 收藏歌单 401 / 下载字段 / RJ 搜索 / 社团声优浏览 / 创建歌单 401）与
`AsmrLoginLiveProbe`（错误密码 → 401，不含密码）。

**0.2.6 测试结果：`AsmrJsonContractTest` 88/0、`AsmrOfflineContractTest` 394/0、`AsmrProxyContractTest` 37/0、`AsmrAuthContractTest` 65/0、`AsmrApiLiveProbe` 148/0（真实网络）；整包 verify PASS 1355 / FAIL 0。**

## 16. 已知风险与后续建议

1. **API 无版本承诺**：本文所有字段名为实测；若服务端改名，解析器会走容错分支或返回空列表，
   建议对 `AsmrException` 与空列表分别提示。
2. **`/works/{id}` 需要登录**：详情页完整元数据依赖列表缓存；直接按 id 打开只能得到合成最小元数据。
3. **匿名限流未知**：未观察到 429；UI 建议做请求去抖与结果缓存。
4. **tracks 可能很大**：单作品实测 21 KB；8 MiB 上限对正常作品足够，超大作品会抛「响应体过大」。
5. **代理解析**：已实现显式覆盖 → ProxySelector → Windows 注册表 → 直连的确定性回退；
   `detectSystemProxyHostPort()` 可直接给 loopback 传输层复用同一代理结论。
6. **媒体地址可能过期**：签名/时效策略未验证；播放前若 403/404，应重新 `detail()` 取地址
   （宿主播放层负责重试）。
7. **多域名探测**：auto 模式首个请求多一次探测（短超时）；四域全失败 60 秒后重试；UI 展示
   `currentDomain()` 供诊断。
8. **`markStatus` 登录态字段未真机验证**：无真实账号，按官方网页协议容错读取；若服务端字段不同
   会返回 null，需要真机确认后再扩展字段名。
9. **系统歌单哨兵**：`__SYS_PLAYLIST_LIKED` / `__SYS_PLAYLIST_MARKED` 是 `playlist.name` 哨兵值，
   不能当 playlist id 使用。
10. **`AsmrWorkDetail` 当前为 5 组件 record**（allFiles/tree），旧 3 参构造器与 `audioFiles()` /
    `textFiles()` 保留；自定义序列化/反射代码需要适配。
11. **删除歌单未实现**；`createPlaylist` 真实响应格式未用真实账号验证（匿名只验证 401）。
12. **NSFW 内容**：列表含大量 R18 作品，UI 侧需要开关/提示与自动补页。
13. **版权**：只做公开 API 的浏览/流式播放与用户主动下载，不缓存/转存后分发。
