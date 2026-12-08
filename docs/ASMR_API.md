# ASMR.ONE API 客户端说明（Salt ASMR One 0.2.8）

本文记录 `io.github.saltasmr.asmr` 包的技术契约，以及对 `https://api.asmr.one/api` 的匿名只读实测
结论。客户端为插件的作品列表、搜索、详情、封面、登录、收藏、歌单、下载和播放提供数据。

当前版本：**0.2.8**。

## 1. 代码位置与依赖

| 类型 | 说明 |
| --- | --- |
| `AsmrApi` | 公共客户端入口：网络、鉴权、代理、多域名、下载、完整文件树、重试 |
| `AsmrException` | `IOException` 子类；携带 HTTP `statusCode` 与服务端 `detail` |
| `AsmrJson` | 最小 JSON 解析器，带资源上限 |
| `AsmrWork` / `AsmrAudioFile` / `AsmrTextFile` / `AsmrWorkDetail` / `AsmrPage` | 作品与分页模型 |
| `AsmrFile` / `AsmrDirNode` | 完整文件树模型（audio / text / image / pdf / other + 目录层级） |
| `AsmrAuth` / `AsmrUser` | 登录结果与用户信息 |
| `AsmrPlaylist` / `PlaylistMembership` / `AsmrVa` | 歌单、歌单成员状态、声优 |
| `SearchFilter` | 搜索 / 浏览筛选（order / sort / subtitleOnly） |

- 主代码只依赖 `java.base`：网络使用 `HttpURLConnection`，不使用 `java.net.http`、
  `jdk.httpserver`、`java.sql` 等模块。
- 不引入第三方库（无 gson / jackson / kotlin）。
- 请求显式设置 `User-Agent: SaltAsmrOne/1.0 (Windows)`；JSON 请求 `Accept: application/json`；
  二进制资源 `Accept: image/*,*/*;q=0.8`；`Accept-Encoding: identity`。
- 手动跟随 301/302/303/307/308（最多 5 跳），跨源重定向自动丢弃 `Authorization`。

## 2. 端点与实测结果

| 端点 | 方法 | 实测 |
| --- | --- | --- |
| `/works?page=&pageSize=&subtitle=0&order=create_date&sort=desc` | GET | 200，`works` 20 条，`totalCount` 62978 |
| `/search/{urlencode(keyword)}?page=&pageSize=&order=create_date&sort=desc&subtitle=0&includeTranslationWorks=true` | GET | 200，`耳语` 搜索 totalCount 86 |
| `/recommender/popular` | POST | 200，body `{"keyword":" ","page":1,"pageSize":N,"subtitle":0,"localSubtitledWorks":[],"withPlaylistStatus":[]}`，totalCount 100 |
| `/tracks/{workId}?v=1` | GET | 200，顶层为 JSON 数组（目录树） |
| `/cover/{id}.jpg?type=main\|sam\|240x240` | GET | 200，`image/jpeg`，实测 67793 字节 |
| `/media/stream/{workId}/{fileId}` | GET | 200 / 206，公开作品无需额外鉴权头 |
| `/works/{id}` | GET | 401（匿名不可用，见 §6） |
| `/review?page=&pageSize=&order=updated_at&sort=desc` | GET | 需登录：匿名 401 `{"error":"No authorization token was found"}` |
| `/playlist/get-playlists?page=` | GET | 需登录：匿名 401；返回 `{playlists:[...],pagination:{...}}` |
| `/playlist/get-playlist-works?id={uuid}&page=&pageSize=` | GET | 需登录；id 是 UUID 字符串：`id=1` → 400，合法 UUID 匿名 401，不存在 → 404 |
| `PUT /review`（body `{"work_id":<int>,"progress":"marked\|listening\|listened\|replay\|postponed"}`） | PUT | 需登录：匿名 / 错误 token 均 401；非法 progress 本地拒绝 |
| `/works/{id}?v=2` | GET | 需登录：读取作品当前标记 |
| `POST /playlist/add-works-to-playlist`、`/playlist/remove-works-from-playlist`（body `{"id":"<uuid>","works":[<int>]}`） | POST | 需登录 |
| `/playlist/get-work-exist-status-in-my-playlists?workID=&page=&version=2` | GET | 需登录 |
| `/playlist/create-playlist`（body `{"name","privacy","locale","description","works"}`） | POST | 需登录；匿名 / 错误 token 均 401 |
| `/circles/{id}/works?page=&pageSize=&subtitle=0&order=create_date&sort=desc` | GET | 200，真过滤：circle 1005704 totalCount=175 |
| `/vas/{uuid}/works?page=&pageSize=&subtitle=0&order=create_date&sort=desc` | GET | 200，真过滤：声优 2072e5eb… totalCount=372 |
| `/circles/{id}` | GET | 200：`{id,name,source_type,source_id,i18n}`（单数 `/circle/{id}` 为 401） |

补充实测：

- `pageSize` 在 `/works`、`/search/{kw}`、`/recommender/popular` 上生效，`pagination.pageSize`
  回显实际值。
- `order` 支持 `create_date`、`release`、`dl_count`、`rate_average_2dp`；`sort` 取 `desc` / `asc`。
- `page=0` 返回 400；客户端把 `page<1` 归一到 1，`pageSize<=0` 归一到 20，`pageSize>100` 截断到 100。
- `GET /tracks/{id}` 不带 `v=1` 也返回 200，客户端固定携带 `v=1`。
- `GET /works/{id}` 匿名返回 401，因此详情元数据复用列表快照或由 tracks 的 `workTitle` 合成（见 §5）。
- 媒体 URL host 有两种：`api.asmr.one` 代理形式（`/api/media/stream/{workId}/{fileId}`）或
  `raw.kiko-play-niptan.one` / `fast.kiko-play-niptan.one` CDN；两者均 https，公开作品可直接
  GET / HEAD，支持 Range。
- 多域名：`https://api.<domain>/api` 对 asmr.one / asmr-100.com / asmr-200.com / asmr-300.com
  均可访问；封面 URL 跟随当前域，媒体 URL 可能走 api 域或 CDN。
- 搜索 order 白名单为 `create_date` / `release` / `dl_count` / `rate_average_2dp`
  （`updated_at` 返回 400）；`sort` 仅 `asc` / `desc`；`subtitle=1` 过滤无字幕作品
  （`耳语` 搜索 totalCount 86 → 71）。
- 社团 / 声优浏览：`/works?circle_id=`、`/works?va_id=` / `?va=` 被静默忽略（totalCount 仍 62978）；
  过滤走 `/circles/{id}/works` 与 `/vas/{uuid}/works`。
- RJ 搜索：`/search/RJ01683351` 命中 3 条（语言版本），`RJ1683351`（未补零）0 条，
  小写 `rj01683351` 同样命中；RJ 号需要 8 位补零。

## 3. 列表响应结构

`works` / `search` / `popular` / `review` / `playlistWorks` 使用相同结构：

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
      "price": 330,
      "age_category_string": "adult",
      "duration": 2717,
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

`pagination` 字段名是 `currentPage`、`pageSize`、`totalCount`；客户端同时容忍
`current_page` / `page` / `page_size` / `total_count` / `total` 等变体。缺 `pagination` 时回落到
请求参数，`totalCount` 记 -1。

字段映射到 `AsmrWork`：

| JSON | 模型 |
| --- | --- |
| `id` / `title` | `id` / `title` |
| `name`（缺省退 `circle.name`） | `circleName` |
| `tags[].name`（空串退 `i18n.zh-cn/en-us/ja-jp.name`） | `tags` |
| `vas[].name` / `vas[].id` | `vas` / `voiceActors` |
| `mainCoverUrl` / `thumbnailCoverUrl`（缺省退 `samCoverUrl`） | `coverUrl` / `thumbnailUrl` |
| `release` / `create_date` / `dl_count` / `rate_average_2dp` / `nsfw` / `has_subtitle` | 同名字段 |
| `source_id` / `source_type` / `circle_id` | `sourceId` / `sourceType` / `circleId` |
| `price`（数字或数字字符串；缺失/未知） | `price`（long；缺失 **-1**） |
| `age_category_string`（`adult` / `general` / `r15` 等；缺失） | `ageCategory`（缺失 **""**） |
| `duration`（数字或数字字符串，单位秒；缺失） | `duration`（long；缺失 **-1**） |

`AsmrWork` 是 **20 组件** record（v26 在末尾追加 `duration`），保留 **19 / 17 / 13 参**
兼容构造器（`duration=-1`、`price=-1`、`ageCategory=""`、更早字段默认空串 / 0 / 空列表）；
`hasSourceId()` 判断 RJ 号是否存在。`price` / `duration` 解析兼容 JSON 数字与数字字符串
（`longValue`）；`age_category_string` 只在字符串时读取，缺失回退空串。

## 4. 封面 URL 规则

1. 优先使用响应里的 `mainCoverUrl` / `thumbnailCoverUrl` / `samCoverUrl`；
2. 缺字段时按客户端 API 根拼接：

```
{baseUrl}/cover/{id}.jpg?type=main        -> coverUrl 缺省
{baseUrl}/cover/{id}.jpg?type=240x240     -> thumbnailUrl 缺省
```

`fetchBytes(coverUrl)` 返回原始字节；调用方按 magic 判断（JPEG `FF D8 FF`、PNG `89 50 4E 47 ...`）。
实测 `type=main` 为 JPEG、67793 字节。

## 5. 详情、文件树与元数据

`GET /tracks/{workId}?v=1` 顶层是数组，节点字段：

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

音频 / 文本拍平（`AsmrWorkDetail`）：

- 带非空 `children` 的节点递归下钻（目录本身不产出音频 / 文本条目）；
- `type=="text"` → `textFiles`；文本判定优先于扩展名（`.wav.vtt` 归文本）；
- `type=="audio"` → `audioFiles`；类型缺失 / 未知时按扩展名白名单
  `wav, mp3, flac, m4a, aac, ogg, opus, wma`；
- 音频 / 文本 URL 优先 `mediaStreamUrl`，缺失回退 `mediaDownloadUrl`；两者都没有的节点跳过；
- `id` = `hash` 最后一个 `/` 之后的数字（`1683351/1965827` → `1965827`），无法解析为 -1；
- `size` 缺失为 -1；递归深度上限 12 层（服务端实测目录不超过 4 层）。

完整文件树：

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

// AsmrWorkDetail 为 5 组件 record；3 参构造器与 audioFiles()/textFiles() 保留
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
- `allFiles` 是深度优先、服务端顺序的全部叶子；`tree` 还原目录层级（含空目录）；根节点
  name / path 为空串。
- `AsmrFile.url` 是 stream 优先（`mediaStreamUrl`，缺失回退 `mediaDownloadUrl`），播放 / 预览用；
  `downloadUrl` 是 tracks 原始 `mediaDownloadUrl`（可空），保存原文件用。

### 详情里的作品元数据

`AsmrWorkDetail.work` 需要完整的 `AsmrWork`，但 `GET /works/{id}` 匿名返回 401，因此：

1. 本实例此前通过列表 / 搜索 / 收藏 / 歌单见过该作品时，复用那份完整快照（有界 LRU，最多 512 条；
   含 v23 的 `price` / `ageCategory`）；
2. 否则用 tracks 节点上的 `workTitle` 合成最小元数据（id + title + 按 §4 规则拼的封面），
   其它字段为空 / 0，`price=-1`、`ageCategory=""`，不伪造数据。

## 6. 错误格式与异常

实测错误体均为 JSON：

| 状态 | 示例 body |
| --- | --- |
| 400 | `{"errors":[{"value":"0","msg":"Invalid value","param":"page","location":"query"}],"error":"page: Invalid value"}` |
| 401 | `{"error":"No authorization token was found"}` |
| 404 | `{"error":"未找到该音声"}` |

客户端统一抛 `AsmrException`（`IOException` 子类）：

- HTTP 非 2xx：`statusCode()` 为真实状态码，`detail()` 为解析出的 `error`（或 `errors[].msg`）摘要
  （截断 200 字符、清洗控制字符、不含 token / 媒体完整地址）；
- 网络失败 / 超时 / JSON 解析失败 / 客户端已关闭：`statusCode()==-1`，消息可读；
- 错误响应体超过 4 KiB 或不是 JSON 时退回纯文本摘要；
- 消息中只出现目标 host，不打印 token、Cookie 或完整媒体 URL；
- 需要登录的接口在 401/403 时抛中文「需要登录」的 `AsmrException`。

## 7. 媒体地址与播放

- 音频 URL 来自 tracks：`mediaStreamUrl`（优先）或 `mediaDownloadUrl`，均为 https；
- host 可能是 `api.asmr.one` 代理地址或 `raw.kiko-play-niptan.one` / `fast.kiko-play-niptan.one`
  CDN；
- 公开作品无需额外鉴权头；`Range: bytes=0-1` 返回 206、`Content-Type: audio/wav`、
  `Content-Range: bytes 0-1/99018946`；
- `fetchBytes` 只用于封面 / 字幕等小资源；整段音频请使用 `downloadTo`（上限 32 MiB）。
- token 只发给与 API 根同源（host + port）的请求；CDN / 跨源重定向不携带。

### 7.1 登录态媒体鉴权头 `mediaHeadersFor(String mediaUrl)`

```java
public Map<String, String> mediaHeadersFor(String mediaUrl);
```

- 仅当媒体地址与 API 根同源（默认 `https://api.asmr.one:443`）且实例已有 token 时返回
  `{"Authorization": "Bearer <原始 token>"}`；
- CDN 域名与其它 host 返回空 Map；null / 空白 / 非法 URL 返回空 Map，不抛异常、不打印 token；
- 与 `fetchBytes` 的 token 同源策略一致；
- 传输层只允许把该头发给 https + host=api.asmr.one 的上游（见 `HOST_ABI_REPORT.md` 的
  `MediaLease` 白名单与 sanitize）。

匿名 detail 实测：音频媒体 host 全部为 `raw.kiko-play-niptan.one`，文本媒体 host 全部为
`api.asmr.one`；公开作品的 api 媒体流对匿名与错误 token 均返回 200，登录限定作品才会 401。

## 8. Token / 代理 / 超时 / 关闭

### 8.1 代理解析

插件运行在 Salt 的 JVM 内，启动参数通常没有 `-Djava.net.useSystemProxies=true`；JDK 默认
`ProxySelector` 只在类初始化时读一次该属性。`AsmrApi` 按以下优先级解析代理：

1. 显式覆盖 `setProxyOverride("127.0.0.1:7897")`（最高优先级，`null` / 空白取消）；
2. `systemProxy=false` → `Proxy.NO_PROXY` 直连；
3. `systemProxy=true` → `ProxySelector.getDefault().select(uri)`，返回非 DIRECT 就直接用；
4. 否则用 `java.base` 的 `ProcessBuilder` 执行
   `reg query "HKCU\Software\Microsoft\Windows\CurrentVersion\Internet Settings"`，
   解析 `ProxyEnable`（`0x1` 才启用）、`ProxyServer`
   （支持 `127.0.0.1:7897` 与 `http=...;https=...`，按目标 scheme 取对应项并回退）；
5. 都没有 → 直连。

- 注册表查询结果（含“无代理”结果）缓存 60 秒；进程带 1.5 秒超时，`reg` 不存在 / 非 Windows /
  解析失败按直连处理；
- `AsmrApi.parseWindowsProxyRegOutput(regOutput, scheme)` 是公开纯函数，便于离线测试；
- 公开工具 `AsmrApi.detectSystemProxyHostPort()` 按同一注册表规则返回 `"host:port"`
  （本机实测 `127.0.0.1:7897`），无可用代理返回 `null`；只读注册表、不访问网络、60 秒缓存、
  不抛未检查异常、不打印凭据。插件 UI 与 loopback 传输层复用它；
- 策略对 API 与 CDN 一视同仁；token 是否附带只由「与 API 根同源」决定，与代理无关。

### 8.2 其余约定

- `new AsmrApi(baseUrl, token, systemProxy, timeoutMs)`：token 空 / 空白视为匿名；`timeoutMs<=0`
  使用默认 15 秒，同时作为 connect / read 超时。
- 支持 `http.proxyHost` / `https.proxyHost` 等标准属性（由 `ProxySelector` 步骤消费）。
- `setToken(null)` 恢复匿名；`close()` 后清空 token、代理覆盖与缓存，网络方法立即抛
  `AsmrException("AsmrApi 已关闭，拒绝新请求")`；`close()` 可重复调用。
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
- 整数（无小数 / 指数）解析为 `Long`（超出 long 范围降级 `Double`），其它数字为 `Double`；
- `AsmrJson.Limits` 可用于测试 / 特殊场景自定义上限，任一超限抛 `IOException`；
- 超大 / 超深响应在解析层拒绝，不把异常留给页面或堆。

## 10. 登录、收藏与歌单

### 10.1 登录与用户

```java
public AsmrAuth login(String name, String password) throws IOException;
public AsmrUser fetchMe() throws IOException;
public String getToken();     // 脱敏诊断值（***末4位）
public boolean hasToken();
public void logout();         // 等价 setToken(null)，不访问网络
```

- 协议：`POST /auth/me`，body `{"name":"<用户名>","password":"<密码>"}`；成功返回
  `{"user":{...},"token":"<JWT>"}`，之后请求带 `Authorization: Bearer <token>`；
- `AsmrAuth.token()` 是唯一返回原始 token 的入口，只用于写入宿主配置；`getToken()` 永远返回脱敏值；
- 登录失败（401/403/429/5xx/网络 / 非 JSON / 缺 token）统一中文 `AsmrException`，异常
  message / detail / toString / cause 链不含密码（服务端回显也会替换为 `***`）；
- 登录成功才应用 token；失败不保留旧 token。密码不落盘、不进日志。

### 10.2 收藏 / 歌单 / 标记

```java
// 收藏（需登录；401 → 中文「需要登录」）
public AsmrPage<AsmrWork> review(int page, int pageSize) throws IOException;
// v22：排序 / 仅字幕（order 空 → updated_at，sort 空 → desc；subtitleOnly=true 才附加 subtitle=1）
public AsmrPage<AsmrWork> review(int page, int pageSize, String order, String sort,
                                 boolean subtitleOnly) throws IOException;

// 我的歌单（需登录；返回当前页列表）
public List<AsmrPlaylist> playlists(int page) throws IOException;

// 歌单内作品（需登录；playlistId 是 UUID 字符串）
public AsmrPage<AsmrWork> playlistWorks(String playlistId, int page, int pageSize) throws IOException;
// v22：可选排序 / 仅字幕；order/sort 空白则不发送（走服务端默认），subtitleOnly=true 才附加 subtitle=1
public AsmrPage<AsmrWork> playlistWorks(String playlistId, int page, int pageSize,
                                        String order, String sort, boolean subtitleOnly) throws IOException;

// 标记（PUT /review；progress 白名单 marked/listening/listened/replay/postponed）
public void updateMarkStatus(long workId, String progress) throws IOException;
public String markStatus(long workId) throws IOException;   // 未标记返回 null

// v26：取消收藏（DELETE /review?work_id=<id>，需登录；成功 2xx 无返回）
public void deleteReview(long workId) throws IOException;

// 加入 / 移出歌单
public void addWorkToPlaylist(String playlistId, long workId) throws IOException;
public void removeWorkFromPlaylist(String playlistId, long workId) throws IOException;
public List<PlaylistMembership> workPlaylistStatus(long workId, int page) throws IOException;
```

`deleteReview`：**`DELETE /review?work_id=<id>`**（query 参数，不是路径段）带
`Authorization: Bearer <token>`。官方 Web 前端依据（asmr.one `app.c5f7e7ac.js`）：
`delete("/api/review", {params:{work_id:e}})`；添加/更新标记才是 `PUT /api/review` body
`{work_id, rating, review_text, progress}`。实测匿名 `DELETE /review?work_id=1509597` →
**401 `No authorization token was found`**（路由存在、需要登录）；旧写法
`DELETE /review/1509597` → **404 `Cannot DELETE /api/review/1509597`**，不要再使用路径参数。
2xx 视为成功（不解析响应体）；401/403 映射为
既有中文「需要登录」`AsmrException`（保留状态码）；404/5xx 按既有错误映射；DELETE 不在 GET
自动重试层内（避免重复删除）。

记录类型：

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
- **v22 参数通道**：`review(...,order,sort,subtitleOnly)` 固定发送
  `&order=&sort=`（空值分别回退 `updated_at`/`desc`，URL 编码），`subtitleOnly=true` 才附加
  `&subtitle=1`（false 不发送，保持旧请求形状）；`playlistWorks(...,order,sort,subtitleOnly)`
  路径不变，仅在显式提供时附加 `&order=&sort=`，`subtitle=1` 同理。歌单端点匿名只返回 401，
  服务端是否接受/生效这些参数无法实测；若被忽略，UI 需客户端排序/字幕过滤兜底。
- **分页字段解析（v22 修正/验证）**：两接口与列表共用同一解析器，读取服务端
  `pagination.currentPage` / `pageSize` / `totalCount`（JSON 数字按 Object 读取，不再因按字符串读
  而回退成请求值）；`totalCount` 缺失 → **-1**，绝不用当页条数冒充。UI 页数用
  `ceil(totalCount/pageSize)`；`totalCount<0` 时显示为未知/用 `hasNext()`。
- 歌单 id 必须是 UUID 字符串；`playlistWorks("__SYS_PLAYLIST_LIKED", ...)` 会 400，哨兵只用于
  展示层名称映射（「我喜欢的」「我标记的」）；
- `markStatus` 读取 `GET /works/{id}?v=2`，容错读取 `progress` / `markStatus` / `mark_status` /
  `userProgress` 及嵌套 `review.progress`；无标记返回 `null`；
- 需要登录的接口匿名 / 错误 token 一律 401，异常中文含「需要登录」。

### 10.3 新建歌单

```java
public AsmrPlaylist createPlaylist(String name) throws IOException;
```

- `POST /playlist/create-playlist`，body
  `{"name":...,"privacy":0,"locale":"","description":"","works":[]}`；privacy 0=私享 1=不公开
  2=公开，本方法固定 0；
- 返回解析优先响应里的歌单对象 / id，否则 `playlists(1)` 按名回查；都失败抛 `AsmrException`，
  不返回假 id；
- 系统保留名（`__SYS_PLAYLIST_LIKED` / `__SYS_PLAYLIST_MARKED`）本地拒绝；
- 暂不支持删除歌单：官方 Web 主 bundle 没有 delete 调用，端点无法确认，页面不展示删除入口。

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

- `SearchFilter` 构造时白名单校验：order / sort 空白使用默认值，非法值抛
  `IllegalArgumentException`（不发请求）；`filter=null` 等价 `SearchFilter.DEFAULT`。
- 搜索端点：`GET /search/{keyword}?page=&pageSize=&order=&sort=&subtitle=&includeTranslationWorks=true`；
  实测 `order=create_date/release/dl_count/rate_average_2dp` 均 200，`updated_at` → 400；
  `sort=asc/desc`；`subtitle=1` 使 `耳语` totalCount 86 → 71。
- `/works` 的 `order` / `sort` 服务端生效；`subtitle=1` 实测 totalCount 62978 → 8059。
- `search(String,int,int)` 与 `works(page,pageSize,order,sort)` 保持相同行为。
- 「最新」= `works(...)`（默认 create_date desc）；「热门」= `popular(page,pageSize)`
  （不是 works 的排序；`order=dl_count` 只是按下载量排序）。

## 12. 多域名与故障切换

```java
public void setDomain(String domain);              // "auto" | "asmr.one" | "asmr-100.com" | ...
public void setBaseUrl(String baseUrl);            // 直接指定 API 根（空值 = auto）
public void setDomainCandidates(List<String> baseUrls); // 自定义 auto 候选
public String currentDomain();                     // 当前域名，如 asmr.one
public String currentBaseUrl();                    // 当前 API 根
public boolean isAutoDomain();
```

- 默认 auto（仅当构造 baseUrl 为默认 `https://api.asmr.one/api` 时；显式 base 保持固定）；
  优先级 `asmr.one → asmr-100.com → asmr-200.com → asmr-300.com`。
- 探测 `GET {base}/works?page=1&pageSize=1`，短超时（min(timeout, 4s)）、匿名（不发送 token）；
  成功缓存 10 分钟，四域全失败 60 秒后重试。探测 / 请求失败时按候选顺序切换。
- 请求过程中遇到网络 / 超时（`statusCode()==-1`）或 5xx 自动切下一个域重试（最多候选数 - 1 次）；
  4xx 语义错误不切换。
- token 只发给与当前域同源的请求；切域后 token 保留。封面 / 媒体 URL 按服务端返回原样使用。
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
- 支持 HTTP 200 / 206；短读 / 超时 / 断线最多重试 3 次，已写入部分用 `Range: bytes=N-` 续传
  （服务端忽略 Range 时从头重下）；
- 先写 target 同目录临时 `.part` 文件，成功后 `ATOMIC_MOVE` 覆盖 target（不支持时
  `REPLACE_EXISTING`）；失败 / 取消删除临时文件、旧目标文件不变；自动创建父目录；
- 非 2xx → 带状态码 `AsmrException`（401/403 中文「需要登录后才能下载该文件」）；不打印 URL / token；
- 取消：在 `onProgress` 抛 RuntimeException（如 `CancellationException`）立即中止清理；
  `Thread.interrupt()` → `AsmrException("下载已取消", -1)`；`Future.cancel(true)` 可用。

### 13.2 R18 / NSFW 服务端筛选

匿名实测（对比 totalCount 与返回项 `nsfw` 分布，base `/works?...&subtitle=0`）：

| 参数 | 结果 |
| --- | --- |
| `nsfw=true` / `false` / `1` / `0` / `exclude` / `only` | 200，totalCount 仍 62978，`nsfw` 分布不变 |
| `includeNSFW=true/false`、`includeNsfw`、`include_nsfw` | 同上（静默忽略） |
| `r18=true/false`、`work_attributes=`、`age_category_string=` | 同上（静默忽略） |
| `/search` 同参数组合 | 200，totalCount 仍 86，分布不变 |

服务端没有 R18 / NSFW 过滤参数。页面侧：

1. 按 `AsmrWork.nsfw()` 过滤当前页；
2. 过滤后不足一页时继续请求下一页（最多连续 5 空页后放弃）；`pagination.totalCount` 是原始总数；
3. 需要稳定结果时可结合 `subtitle=1` 等生效的服务端参数缩小范围。

## 14. RJ / 社团 / 声优

```java
public AsmrPage<AsmrWork> circleWorks(long circleId, int page, int pageSize) throws IOException;
public AsmrPage<AsmrWork> vaWorks(String vaIdOrName, int page, int pageSize) throws IOException;
public static final String SYSTEM_PLAYLIST_PREFIX = "__SYS_PLAYLIST_";

public record AsmrVa(String id, String name) { boolean hasId(); boolean isValid(); }
```

- 列表接口（works / search / popular / review / playlistWorks）解析 `sourceId` / `sourceType` /
  `circleId` / `voiceActors`；
- `sourceId`：DLsite 作品编号（`RJ01683351` 等，缺失空串）；`sourceType`：如 `DLSITE`；
  `circleId`：社团数字 id（`circle_id` 或 `circle.id`，未知 0）；`voiceActors` 的 id 是 UUID 字符串；
  旧 `vas()` 名字列表保持原样（与 voiceActors 顺序一致）；
- detail 在没有列表快照时只能合成最小元数据，有快照时通过内部 512 条 LRU 复用 sourceId /
  circleId / voiceActors；
- `vaWorks`：UUID → `GET /vas/{uuid}/works`（真过滤）；其它值 → 名字模糊搜索 `search(name)`
  （可能命中标题，精确浏览请用 `AsmrVa.id()`）；
- `circleWorks`：`GET /circles/{id}/works`（真过滤）；`/works?circle_id=` / `?va_id=` 被服务端
  静默忽略。

RJ 搜索实测：`RJ01683351` totalCount 3（简中 / 繁中 / 日文原版），`RJ1683351` 0 条（需 8 位补零），
小写可命中；社团名搜索 totalCount 与 circleWorks 一致；声优名搜索为模糊匹配。

## 15. 重试与域名回退

`detail`、`fetchBytes` 与公共 JSON 请求层对瞬态网络错误做轻量重试，提高弱网下浏览 / 详情 /
歌词 / 字幕获取成功率。

### 15.1 detail

| 项 | 行为 |
| --- | --- |
| 适用端点 | `GET /tracks/{id}?v=1`（详情 / 歌词 / 字幕入口） |
| 当前域尝试次数 | 最多 3 次（首发 + 2 次重试），间隔 300ms、800ms |
| 瞬态（可重试） | `SSLException` / 握手失败、`SocketTimeoutException`、`ConnectException` / 连接 reset / 连接中断、`EOFException`、HTTP 5xx |
| 非瞬态（立即抛） | HTTP 4xx（含 401/404）、JSON 解析错误、响应体过大、非法 URL |
| auto 域名回退 | 当前域 3 次仍失败后，按候选列表顺序（从当前域之后开始）每域各尝试 1 次；顺序回绕，不重复当前域 |
| 域名选择恢复 | 回退只临时对候选域发请求，不修改当前 endpoint / 用户选择；请求结束后仍是原域名 |
| token 策略 | 回退到候选域时，token 仅在目标 URL 与该候选域同源时附带 |
| 解析位置 | JSON 解析在重试循环之外：解析失败不触发网络重试 |

### 15.2 fetchBytes

- 网络瞬态错误（同 15.1 分类）重试 1 次，间隔 250ms；
- HTTP 4xx、非法 URL、响应过大不重试；
- 用于歌词 / 封面 / 图片等小文件；大文件使用 `downloadTo`（自带 Range 续传）。

### 15.3 公共 JSON 请求层（列表 / 收藏 / 歌单等）

所有经统一入口 `executeApi` 的 JSON 请求（`works` / `search` / `popular` / `review` /
`playlistWorks` / `playlists` / `markStatus` 等）在**首次失败且属于瞬态错误**时：

- 仅对 **GET** 方法重试（POST/PUT 如登录、标记、创建歌单不重试，避免副作用重复执行）；
- 最多重试 **1 次**（总 2 次），间隔 300ms；
- 重试只对**当前 endpoint** 再发一次（不会在 auto 模式下再跑一整轮候选域）；
- 4xx、响应体过大、JSON 解析错误不重试（解析发生在请求成功之后，不在本层）。

实际最大网络尝试数：

| 场景 | 最大尝试次数 |
| --- | --- |
| 固定域名（自定义 base / 显式 setDomain）GET | 2（首发 + 1 次重试） |
| auto 模式 GET | 候选域数（首次整轮故障切换，默认 4）+ 1 次重试 |
| `detail()` | 3（当前域）+ 其它候选域各 1（默认 3+3=6）；不走本层，**不叠加** |
| `fetchBytes()` | 2；不走本层，**不叠加** |
| `downloadTo()` | 3 次（带 Range 续传，独立策略） |

### 15.4 诊断

```java
// 可选：把诊断串接到插件 logger（默认不输出）
public void setDiagnosticSink(java.util.function.Consumer<String> sink);
// 最近一次 detail 的诊断串（失败时也会更新）
public String lastDetailDiagnostics();
```

格式：`detail attempts=N domain=<host[:port]> fallback=<域名列表或 none>`。

只包含尝试次数、域名 host[:port] 与回退域名；不包含 token、完整 URL、路径、查询串、请求体、
响应体。sink 抛异常会被吞掉，不影响请求结果。

### 15.5 边界

1. 重试分三层且互不嵌套：公共 JSON 层（GET 1 次重试）、`detail`（当前域 3 次 + 候选域回退）、
   `fetchBytes`（1 次重试）；`downloadTo` 自带 Range 续传。
2. 持续失败时 detail 最多增加约 1.1s 延迟（300+800ms）再加回退请求；公共 JSON 层最多增加
   300ms；页面应在后台线程调用。
3. 回退成功不会切换用户当前域名选择；若该域名持续故障，后续 detail 仍先重试当前域再回退。
4. 瞬态判定基于状态码 / 异常类型 / 短消息关键词；未知异常按非瞬态快速失败，可通过
   `lastDetailDiagnostics()` 观察 attempts。

## 16. 测试与验证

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
- `AsmrOfflineContractTest`：本地 `HttpServer` fixture 验证列表与分页、搜索关键词编码、热门
  POST body、tracks 拍平与完整文件树、错误码 / 超时 / 超大响应、302 跟随、token 同源、
  收藏 / 歌单 / 标记、搜索筛选、多域名探测、下载器、RJ / 社团 / 声优 / 创建歌单、detail /
  fetchBytes 重试与域名回退；
- `AsmrProxyContractTest`：假 `reg query` 输出解析、`detectSystemProxyHostPort()` 只读探测、
  `setProxyOverride` 优先级与真实生效；
- `AsmrAuthContractTest`：登录请求体 / 头、200/401/403/500、非 JSON、密码不泄漏、`fetchMe`、`logout`。

真实网络检查：`AsmrApiLiveProbe`（列表 / 搜索 / 热门 / 详情 / 封面 / 媒体 Range / 多域名 /
完整文件树 / 收藏歌单 401 / 下载字段 / RJ 搜索 / 社团声优浏览 / 创建歌单 401）与
`AsmrLoginLiveProbe`（错误密码 → 401，不含密码）。

0.2.8 测试结果：`AsmrJsonContractTest` 88 / 0、`AsmrOfflineContractTest` 540 / 0、`AsmrProxyContractTest` 37 / 0、`AsmrAuthContractTest` 65 / 0、`AsmrApiLiveProbe` 165 / 0；整包验证 PASS 1642 / FAIL 0。


## 17. 已知风险

1. API 无版本承诺：字段名为当前实测；服务端改名时解析器走容错分支或返回空列表，页面分别提示
   `AsmrException` 与空列表。
2. `GET /works/{id}` 需要登录：详情完整元数据依赖列表缓存；直接按 id 打开只能得到合成最小元数据。
3. 匿名限流未知：未观察到 429；页面做请求去抖与结果缓存。
4. tracks 可能很大：单作品实测 21 KB；8 MiB 上限对正常作品足够，超大作品会抛「响应体过大」。
5. 代理解析：显式覆盖 → ProxySelector → Windows 注册表 → 直连；`detectSystemProxyHostPort()`
   供 loopback 传输层复用同一代理结论。
6. 媒体地址可能过期：签名 / 时效策略未验证；播放前若 403/404，重新 `detail()` 取地址。
7. 多域名探测：auto 模式首个请求多一次探测（短超时）；四域全失败 60 秒后重试；页面展示
   `currentDomain()` 供诊断。
8. `markStatus` 登录态字段未真机验证：无真实账号，按官方网页协议容错读取；服务端字段不同会
   返回 null，需要真机确认后再扩展字段名。
9. 系统歌单哨兵：`__SYS_PLAYLIST_LIKED` / `__SYS_PLAYLIST_MARKED` 是 `playlist.name` 哨兵值，
   不能当 playlist id 使用。
10. `AsmrWorkDetail` 为 5 组件 record（allFiles / tree），3 参构造器与 `audioFiles()` /
    `textFiles()` 保留；自定义序列化 / 反射代码需要适配。
11. 删除歌单暂不支持；`createPlaylist` 真实响应格式未用真实账号验证（匿名只验证 401）。
12. NSFW 内容：列表含大量 R18 作品，页面提供开关与自动补页。
13. 版权：只做公开 API 的浏览 / 流式播放与用户主动下载，不缓存 / 转存后分发。