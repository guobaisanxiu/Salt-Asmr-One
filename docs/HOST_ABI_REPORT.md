# Salt ASMR One 宿主 ABI 与播放底层报告（0.2.7）

本报告记录 Salt 1.20.0（Windows / Steam）宿主编解读取、反射 ABI、`CLASS_TRANSFORM` Hook、
回环 Range 传输与 `HostPlayback` 播放端口的技术契约与实测结论，以及移植参考实现
（Salt Extend Online, GPL-3.0）时保留的差异与风险。

- 适用插件版本：**0.2.7**
- 目标宿主：Salt Player for Windows **1.20.0 / Steam**
- 实现入口：`io.github.saltasmr.host.HostPlayback#open(BooleanSupplier, HookRegistrar[, UpstreamProxy])`
- 公开契约：`playback/AsmrPlayback`、`media/AsmrMedia` 签名保持不变

## 0. 结论摘要

| 项目 | 结果 |
| --- | --- |
| 宿主 class 归档 | `...\Salt Player for Windows\app\ffmpeg-x64.dll`（zip/jar，约 45199 项） |
| 归档 SHA-256 | `b84d89e497ad379bdb4649b789cf384ced44cd3253cc69815239150f388fd9ac`，与 `profile.packageSha256` 一致 |
| profile class 指纹 | `class.*` 恰好 20 项，20/20 类文件 SHA-256 全部匹配 |
| ABI 反射校验 | 20/20 类 + 全部原生入口签名通过 |
| `build.ps1` | 60 Java + 3 Kotlin/Compose + 4 资源；`plugin-io.github.saltasmr.asmrone-0.2.7.spmod`（971,942 字节 / 949.2 KB）；exit 0 |
| `verify.ps1` | PASS 1502 / FAIL 0（`ALL CHECKS PASSED`） |
| `HostAbiProbe` | 157 / 0（profile / ABI / 拦截器 / 回环 / 代理 / 登录鉴权 / 退出清理 / 媒体缓存 / 本地播放与封面） |
| 媒体磁盘缓存 | `MediaDiskCache`：音频区间 + 图片共用单预算；0=关闭 / -1=无上限 / 正数=LRU 限额；跨重启复用 |
| 本地播放 | `playLocal(List<AsmrLocalTrack>, int)`：本地音频直入宿主队列，无 loopback / lease / 在线拦截 |
| 未验证 | 未启动 Salt 本体；原生流创建、Hook 实际生效、真机可听播放、封面显示、代理 CONNECT 隧道需要真机联调 |

## 1. 宿主 profile 匹配

`src/main/resources/host-profiles/windows-steam-1.20.0.properties` 记录 profile 元数据与 20 个宿主类
的 SHA-256 指纹。`HostProbe.inspect(loader)` 做三层校验（不初始化任何宿主类）：

1. `class.*` 键数量必须恰好 20；
2. 每个类以 `Class.forName(name, false, loader)` 载入（`initialize=false`，不触发
   `PlaybackController` 静态初始化与音频服务）；
3. 通过 classloader 读取每个 class 文件字节并计算 SHA-256，与 profile 指纹逐项比较。

实测结果：

```
[PASS] profile.package-sha256 - installed archive SHA-256=b84d89e4...
[PASS] profile.classes - 20/20 fingerprints
[PASS] profile.version - Steam 1.20.0 windows-steam-1.20.0
[PASS] profile.sha256 - 20/20 class files verified
```

本机安装的 1.20.0 宿主与 profile 中记录的混淆名 / 签名是同一份构建。若用户升级 Salt 导致任一
哈希 / 签名变化，`HostProbe` 返回 `matched=false`，`HostPlayback.open` 直接失败，不会带着错误
ABI 去播放。

> 构建要求：`build.ps1` 逐文件复制 `src/main/resources`，并校验 `.spmod` 内包含
> `classes/host-profiles/*.properties`、`classes/preference_config.json` 与
> `META-INF/MANIFEST.MF`；缺失时构建失败。

## 2. 交付文件与 GPL 来源

本报告覆盖以下源码路径：

```
src/main/java/io/github/saltasmr/host/**.java
src/main/java/io/github/saltasmr/transport/**.java
src/main/java/io/github/saltasmr/net/**.java
src/test/java/io/github/saltasmr/test/HostAbiProbe.java
docs/HOST_ABI_REPORT.md
```

`host` / `transport` / `net` 三个包移植、改写自参考实现
**Salt Extend Online**（<https://github.com/YGHFv/Salt-Extend-Online>，GNU GPL v3.0）的
`plugin/src/main/java/io/github/yghfv/saltneri/plugin/{host,transport,net}`。每个源文件头部保留
GPL-3.0 来源说明；宿主类没有随插件分发，本插件只记录其指纹并使用反射 / Hook，宿主类仍由用户
安装的 Salt 提供。

| 文件 | 来源 | 主要差异 |
| --- | --- | --- |
| `host/HostProbe.java` | `Salt1193Probe` | profile 归档 SHA-256 与逐类 SHA-256 校验、聚合检查项、`Abi` 句柄 |
| `host/ReversibleInterceptorLists.java` | 同名 | 保留其它 mod 条目与回滚语义 |
| `host/StreamBinding.java` | 同名 | 去掉平台耦合，保留接口形状 |
| `host/HostStreamAdapter.java` | `Salt1193StreamAdapter` | 去掉自动恢复 / 平台失败码；路径前缀改为 `saltasmr://`；按 path 判断拦截归属；支持本地文件绑定 |
| `host/NativeStreamFactory.java` | `ScopedNativeStreams` | 直接调用宿主 `HttpRangeBassStream.create-BWLJW6A$Voxzen_composeApp`；不引入 JNA / 暂存 / abort 池 |
| `host/HostPlayback.java` | 同名 | `AsmrPlayback` 实现；媒体缓存、`playLocal`、代理注入 |
| `host/LocalMediaItems.java` | 独立实现 | 本地曲目 → `PiscesMediaItem` 的构造与校验 |
| `media/AsmrLocalTrack.java` | 独立实现 | 本地曲目 record |
| `host/HostEngineLink.java` | `Salt1193EngineLink` | `PlaybackService.onPlayerSet` Hook 与身份校验；允许延迟 attach |
| `host/PlaybackCoverFile.java` | 同名 | JPEG / PNG 封面；`saltasmr.tmpdir` 覆盖；精确删除自有临时文件 |
| `host/PlaybackStartGate.java` / `PlaybackStartBindings.java` | 同名 | 启动意图在 onLoaded 重放；失败时降级为直接调用 |
| `host/PlaybackCoverRefresh.java` | 同名 | UI 线程复核当前播放身份后 `refreshCurrentCover()` |
| `transport/ByteRange.java` | 同名 | 4 MiB 单区间上限 |
| `transport/MediaLease.java` | 同名 | 身份 `AsmrMedia.key`；固定 HTTPS upstream + 安全头白名单 + contentLength + expiresAt |
| `transport/LoopbackRangeServer.java` | 同名 | 127.0.0.1 随机端口 + token、GET/HEAD、206/416、超时/撤销/过期、头隔离、同 host 重定向、惰性长度、代理、媒体缓存 |
| `transport/MediaDiskCache.java` | `RangeDiskCache` | 音频区间 + 图片共用预算、持久化、0/-1/正数语义、全局 LRU、daemon 维护 |
| `transport/UpstreamProxy.java` | 独立实现 | 可注入代理策略（DIRECT / system / 显式 HTTP） |
| `net/RequestScope.java` | 同名 | `java.base` 超时 / 权限 / 断连 |
| 测试 `HostAbiProbe.java` | 新写 | profile / ABI / MediaItem / 拦截器 / 回环 / 代理 / 登录鉴权 / 生命周期 / 退出清理 / 缓存 / 本地播放 / 封面 |

## 3. 宿主 ABI

以下均以本机归档反射实测，混淆名用 `U+XXXX` 表示（源码中直接使用 unicode 转义常量）。
`HostProbe.inspect` 在启动时逐项验证，任何一项不符即 `matched=false`。

### 3.1 媒体项

| 目标 | 实测签名 | 用途 |
| --- | --- | --- |
| `com.xuncorp.pisces.PiscesMediaItem` | `public PiscesMediaItem(String id, String title, String artist, String album, String albumArtist, String path)` | 入队媒体项 |
| 同左 | getter `U+037F`=id、`U+0528`=title、`U+0529`=artist、`U+052A`=album、`U+052B`=albumArtist、`U+052C`=path（均 `String`，public final） | 读回 / 封面刷新时取当前身份与 path |
| 同左 | `implements java.io.Serializable` | 序列化标识 |

### 3.2 播放服务与控制器

| 目标 | 实测签名 | 用途 |
| --- | --- | --- |
| `com.xuncorp.voxzen.service.PlaybackController` | `public static final PlaybackController INSTANCE` | 控制入口单例（显式动作时才初始化） |
| 同左 | `private static final PlaybackService service` | 取宿主当前播放服务 |
| 同左 | `void setPlaybackQueue(List<PiscesMediaItem>, int)` | `replaceQueue` |
| 同左 | `void setPlaybackQueue(PiscesMediaItem)` | ABI 记录 |
| 同左 | `void addToPlay(PiscesMediaItem)` | `playNow` |
| 同左 | `void play()` / `pause()` / `stop()` / `previous()` / `next()` / `releaseAudioEngine()` / `clearPlaybackQueue()` | 队列启动 + 启动重放取消 Hook |
| 同左 | `void playMusicAt(int, boolean)` / `void seekTo(long)` / `void seekToQueued(long)` | 启动重放取消 Hook |
| 同左 | `void updateMediaItems(PiscesMediaItem[])` | 覆盖更新媒体项（ABI 已校验） |
| 同左 | `void refreshCurrentCover()` | 封面刷新 |
| `com.xuncorp.voxzen.service.PlaybackService` | `extends androidx.compose.ui.U+0CBD`；`protected final void onPlayerSet(PiscesPlayer)` | Hook 点：player 创建 / 替换时 attach 拦截器 |
| 父类 `androidx.compose.ui.U+0CBD` | `private final PiscesPlayer player`；`public final PiscesPlayer getPlayer()` | 解析当前 player |
| `com.xuncorp.pisces.PiscesPlayer` | `U+0796()` → `PiscesMediaItem`；`U+0798()` → enum（状态）；`U+07FE()` → Object；`protected final void U+07A3()`（onLoaded 回调） | 启动重放与封面身份复核 |
| 同左 | `U+07FF()` / `U+0860()` / `U+0861()` / `U+0862()` / `U+0863()` → Object；`U+0529(long)`、`U+052A(long)`、`U+0529(item)` → Object；`U+0588(Continuation)` → Object | 启动重放取消 Hook（pause / stop / seek 等） |

### 3.3 原生流拦截器与音频引擎

| 目标 | 实测签名 | 用途 |
| --- | --- | --- |
| `com.xuncorp.pisces.bass.BassStreamInterceptor` | `public interface`；`Object createStream-_2kQ-ls(PlatformContext, PiscesMediaItem, long, long, int, Continuation)`（abstract）；默认方法 `playbackBuffering(item)`、`canReopenIndependently(item)` | 用 `java.lang.reflect.Proxy` 实现；非本插件路径返回 `null`；默认方法通过 `InvocationHandler.invokeDefault` 转发 |
| `com.xuncorp.pisces.PlatformContext` | final class，无公开构造；仅作参数类型 | ABI |
| `com.xuncorp.pisces.U+0529`（具体引擎） | `extends PiscesPlayer`；字段 `U+0528` `PiscesPlayer$Properties`、`U+0786` coordinator、`U+0789` hash | 拦截器安装位置 |
| 同左 | `properties.U+052F`、coordinator.`U+0528`(`androidx.compose.ui.U+0931`).`U+0529`、hash.`U+052A` 均为 `java.util.List` | 三个拦截器列表，用可逆 Overlay 前插 |
| `com.xuncorp.voxzen.cast.HttpRangeBassStream` | `public static final INSTANCE`；`Object create-BWLJW6A$Voxzen_composeApp(String url, int flags, BassFileStreamRuntime runtime, HttpRangeStreamOwner owner)`；`private BassFileStreamRuntime defaultRuntime()` | 用宿主自身实现把回环 HTTP URL 变成 BASS 原生流 |
| `com.xuncorp.voxzen.cast.HttpRangeStreamOwner` | enum：`MusicVideo` / `RemotePlayback` / `Unspecified` | 本插件使用 `Unspecified` |
| `com.xuncorp.voxzen.cast.BassFileStreamRuntime` | `(Function2, Function1, Function0)`，getter `getCreateStream/getFreeChannel/getGetErrorCode` | 由宿主 `defaultRuntime()` 提供 |
| `kotlin.Result` | `public static Result box-impl(Object)`；`Object unbox-impl()`；`isSuccess-impl/isFailure-impl(Object)` | 拦截器返回值装箱为 `Result<Int>` |
| `kotlin.Result$Failure` / `kotlin.ResultKt` | `Failure.exception`；`ResultKt.createFailure(Throwable)` | 失败装箱 |
| `kotlin.coroutines.Continuation` / `kotlinx.coroutines.JobKt` | `getContext()`；`ensureActive(CoroutineContext)` | 协程取消检查 |

`HttpRangeBassStream.create-BWLJW6A$Voxzen_composeApp` 内部先调用
`HttpRangeSource.Companion.open(url, connect, read)`，对 URL 发起 **`Range: bytes=0-0`** 请求并要求
`206 + Content-Range: bytes 0-0/<total>` 才继续。回环服务完整支持 `bytes=0-0`，并允许 lease 的
contentLength 为 -1（首次请求时探测总长度）。

## 4. 播放链路

### 4.1 `replaceQueue(tracks, startIndex)`

1. `requireActive()`：closed / 权限撤销立即失败（撤销时 fail-closed 并 `close()`）。
2. `engineLink.ensureAttached()`：解析 `PlaybackController.service` → `service.getPlayer()`，
   并在三个拦截器列表安装本插件 proxy；service / player 未初始化则抛
   `IllegalStateException("Host playback engine not initialized")`，不伪成功。
3. 逐条 `prepare(media)`：
   - `MediaLease(https(media.url()), media.headers(), media.contentLength(), now+6h)`；`url` 非
     https、带 userinfo / fragment、非白名单头 → `IllegalArgumentException`；
   - `LoopbackRangeServer.register(lease)` 得到 `http://127.0.0.1:<port>/media/<64hex>`；
   - 有封面：`PlaybackCoverFile.create(coverJpeg)` 生成仅含 FLAC 元数据 / 图片的临时 `.flac`，
     以该文件路径作为媒体项 path；无封面：path 用 `saltasmr://media/<nonce>`；
   - 构造 `PiscesMediaItem(id="saltasmr:<key>:<nonce>", title, artist, album, albumArtist, path)`；
   - `adapter.register(path, loopbackUri)`（path 必须是插件私有 scheme 或本插件创建的 cover 路径）。
4. `setPlaybackQueue(List.copyOf(items), startIndex)` → 再次权限检查 → `play()`。启动 Hook 可用时
   先在 `onLoaded` 挂一次性重放，防止宿主命令 FIFO 吞掉首次 play。
5. 提交成功后替换 retained 资源并释放旧队列租约 / 封面；任一步失败则反向清理已注册 path、
   已注册 lease、已创建封面后原样抛出。

### 4.2 `playNow(tracks)`

逐条 `addToPlay(item)`（每条后复查权限）→ `play()`；资源追加到 retained（超过
`maxTracks()=10000` 时释放最旧条目）。同样支持启动 Hook 一次性重放。

### 4.3 拦截器接管范围（隔离性）

proxy 的 `createStream-_2kQ-ls` 流程：

```
path = item.U+052C();  id = item.U+037F();
若 path 不以 "saltasmr://" 开头且 id 不以 "saltasmr:" 开头 → return null（交还宿主原链）
否则: JobKt.ensureActive(continuation.context)
      closed/权限撤销 → SecurityException（装箱为 Result.failure）
      path 未注册 → IllegalStateException（failure）
      args[2]!=0 || args[3]!=0（子文件流）→ IllegalArgumentException（failure）
      factory.create(loopbackUri, flags) → 原生 Result<Int>
      校验 Integer 非 0 / Result.Failure；CancellationException 原样抛
      return Result.box-impl(raw)
```

宿主其它加载链（普通本地文件等）不会被拦截。

### 4.4 封面与刷新

- Salt 从媒体项 `path` 读封面，因此封面嵌入一个最小合法 FLAC（`fLaC` + STREAMINFO +
  PICTURE block，type 3 front cover）；JPEG 通过 SOF 解析宽高，PNG 读 IHDR；上限 5 MiB。
- 临时文件根默认 `java.io.tmpdir`，可用系统属性 `saltasmr.tmpdir` 覆盖。`close()` 只删除自己
  创建的精确“目录 + 文件”（先校验 `toRealPath` 未变），Windows 句柄占用时由 daemon 线程重试。
- 播放提交后在 UI 线程（`SwingUtilities.invokeLater`）复核当前播放项的 id / path 与预期一致，
  再调用 `PlaybackController.refreshCurrentCover()`；700ms 后再重试一次。

### 4.5 线程与生命周期

- Hook / 拦截器注册在调用 `HostPlayback.open` 的线程同步完成；
- `replaceQueue` / `playNow` 会做磁盘（封面）与网络（回环 / 上游探测）准备，调用方必须使用工作线程；
- 权限看门狗每 500ms 复查 `CLASS_TRANSFORM`，撤销即 `close()`；
- `close()` 幂等：停看门狗 / 封面定时器 → 释放 retained（unregister path、revoke lease、删封面）
  → 关闭启动 Hook → 关闭 engine link（退 Hook + detach 拦截器）→ 关闭 loopback 监听与传输。
  连续两次 `close()` 无异常，之后 `replaceQueue` 抛 `IllegalStateException`。

### 4.6 本地文件播放（离线）

```java
// io.github.saltasmr.media
record AsmrLocalTrack(String key, String title, String artist, String album, String albumArtist,
                      Path path, long durationMs, byte[] coverJpeg)

// io.github.saltasmr.playback.AsmrPlayback
default void playLocal(List<AsmrLocalTrack> tracks, int startIndex) throws Exception
// HostPlayback 实现：void playLocal(...)
```

- **在线 vs 本地**：在线 `replaceQueue / playNow` 注册 `saltasmr://` 私有 path、创建 loopback lease；
  本地播放不经过网络 / 回环：每首构造
  `PiscesMediaItem(id=track.key(), title, artist, album, albumArtist, path=…)`，再
  `setPlaybackQueue(items, startIndex)` + `play()`。path 规则见 §4.6.1。
- **拦截器隔离**：拦截器归属按 path 判断（本地绑定 / 私有 scheme / 已注册 cover path），不按
  media id 前缀；`saltasmr:local:<workId>:<fileId>` 这类本地音轨不会被在线路径误捕获。
- **校验 / 失败**：path 必须 absolute 且为已存在 regular file（错误信息不回显路径）；空列表 /
  超队列上限 → `IllegalArgumentException`；startIndex 越界 → `IndexOutOfBoundsException`；
  权限撤销 → `SecurityException`；端口已 close / 宿主引擎未初始化 → `IllegalStateException`。

#### 4.6.1 本地播放封面（离线封面 FLAC + 本地文件直读）

下载的音频大多没有内嵌封面，而 Salt 只从队列 item 的 `path` 读取封面。本地播放复用在线播放的
“封面 FLAC”方式，但不经过任何回环 / 网络：

1. `AsmrLocalTrack.coverJpeg()` 非空时，`LocalPlaybackPlan` 用 `PlaybackCoverFile.create(bytes)`
   在临时根（`saltasmr.tmpdir`，默认 `java.io.tmpdir`）生成最小合法 FLAC，内含 FLAC PICTURE
   块（mime / 宽高 / 图片字节）；item `path` = 该 FLAC，`id` 仍是 `track.key()`。
2. `HostStreamAdapter.registerLocalFile(coverPath, audioFile)` 建立本地绑定；宿主随后为同一
   path 请求音频时，拦截器改为交给 `NativeLocalStreamFactory`，不查询 loopback lease：
   为每个 stream 打开独立 `RandomAccessFile`，通过宿主自己的 `BassFileProcs`（length / seek /
   read / close 回调，absolute seek）调用宿主 `defaultRuntime` 创建 BASS no-buffer 文件流，
   字节全部来自本地磁盘；创建失败时回退 `BASS_StreamCreateFile`（BASS 自己持有文件句柄）。
   全程无 socket、无 loopback、无 HTTP 请求。
3. Range / seek 语义与宿主 HTTP 流一致：`LocalFileRanges` 提供可单测的同规则读取（200 全长、
   206 + `Content-Range`、absolute seek、后缀 Range、越界 416 `bytes */<total>`）；native 回调
   使用相同边界检查，宿主播放器的 seek 直接落到 `RandomAccessFile.seek`。
4. 生命周期：`replaceQueue` / 新的 `playLocal` / `close` 时释放上一个 `LocalPlaybackPlan`——撤销
   本地绑定、删除临时封面 FLAC（Windows 句柄占用时 daemon 线程有界重试）；
   `HostStreamAdapter.close()` 关闭所有本地文件句柄。native handle 归宿主所有，宿主 free 时
   BASS close 回调释放文件。
5. 降级：`coverJpeg()` 为空、格式不支持或生成失败 → 直接以本地音频 path 入队（无封面，不报错）。
6. 隐私：错误信息 / 日志不含本地完整路径（最多文件名）；probe 不打印媒体 URL / 凭据。

实测（`HostAbiProbe` `local-cover.*`）：临时 WAV + 33B PNG 封面 → item id=key、
path=封面 FLAC（非音频路径）、绑定指向 WAV；FLAC magic + `image/png` + 图片字节齐全；拦截器对
封面 path 返回成功且只调用本地 factory（网络 factory 调用数=0）；`bytes=0-1023` / `bytes=1000-` /
`bytes=-256` 的 206 body 与文件一致、`Content-Range` 正确；越界 416；全长 200；plan.close 两次
均安全且绑定撤销、临时封面删除；非法封面字节回退直连本地音频。

## 5. 回环 Range 传输（transport/LoopbackRangeServer）

- 绑定 `127.0.0.1:0`（随机端口）；每条 lease 生成 32 字节随机 token（64 hex）路径；只接受
  回环地址、固定 Host 头、GET / HEAD；拒绝 `Origin/Expect/Transfer-Encoding`、非 0
  `Content-Length`、超长 / 非法头。
- 支持 `HEAD`（200 + Content-Length + Accept-Ranges）、无 Range 的整段 200、任意 `Range` 的 206、
  非法 / 越界 Range 的 416（`Content-Range: bytes */<total>`）。
- 只转发 Range 与 lease 白名单头（`User-Agent / Accept / Accept-Language / Referer / Cookie`）
  到 upstream；客户端 HTTP 头不转发。
- upstream 必须 https（MediaLease 强制）；只跟随同 host 的 30x（最多 3 次），跨 host 或 scheme
  降级 → 502；临时 5xx / IO 失败对同一区间重试一次。
- 每个连接 8s socket 超时、12s 请求硬截止；撤销 / 过期立即关闭匹配连接；lease 生命周期上限 12h
  （插件实际发放 6h）。
- 内容长度可为 -1：首个客户端请求时先 HEAD，失败再 `GET Range: bytes=0-0` 解析 Content-Range；
  解析失败 502。异步探测，不在入队时进行网络 I/O。

### 5.1 登录态媒体鉴权头的域范围（Authorization）

登录后 ASMR.ONE 可能把 `mediaStreamUrl` 指向 `https://api.asmr.one/api/media/stream/...` 代理地址，
该地址需要 `Authorization: Bearer <JWT>`；而 CDN（`raw.kiko-play-niptan.one` /
`fast.kiko-play-niptan.one`）不需要也不应收到凭据。

#### 5.1.1 媒体租约策略（`transport/MediaLease`）

| upstream host | `Authorization` | 规则 |
| --- | --- | --- |
| `api.asmr.one`（必须 https） | 允许 | 值必须精确匹配 `Bearer [A-Za-z0-9._~+/-]+=*`；长度 ≤ 8192；禁止 CRLF / 控制字符；header 名大小写不敏感 |
| 其他任何 host（含 CDN、跳转目标） | 拒绝 | 构造 `MediaLease` 时抛 `IllegalArgumentException("Authorization header not permitted for media target")` |

- 只做精确 host 匹配，不做子域后缀通配；`https` / 端口 443 约束由 `MediaLease.requireTarget` 保证。
- 错误信息固定文案、`toString()` 固定 `MediaLease[https, credentials redacted]`，错误 / 日志不会
  输出 token 或 header 值。
- `MediaLease.allowsAuthorization(URI)` 与 `MediaLease.sanitizeHeaders(URI, Map)` 供调用方与测试复用。

#### 5.1.2 重定向与转发

- 同 host 重定向：保留 `Authorization`；每一跳都重新校验“目标 host == lease upstream host
  且 `MediaLease.allowsAuthorization(uri)`”才转发该头。
- 跨 host 重定向：`MediaLease.requireRedirect` 拒绝，`LoopbackRangeServer` 返回 502；第三方 host
  不会被连接，凭据不会跨 host 泄漏。
- 客户端 HTTP 头不转发；只有 lease 里经过上述策略校验的头会发往上游。

#### 5.1.3 `HostPlayback` 的防御性处理

`AsmrService.mediaHeaders()` 会给整部作品的所有文件统一附加 `Authorization`（不区分 URL host）。
为兼容 CDN 曲目，`HostPlayback.lease(media)` 在构造租约前调用
`MediaLease.sanitizeHeaders(upstream, media.headers())`：只有 `api.asmr.one` 保留该头，CDN 自动丢弃，
然后进入严格的 `MediaLease` 构造。

- 登录态 + `api.asmr.one` 代理流：携带 Bearer → 可播放；
- 登录态 + CDN 流：不带 Bearer → 可播放且不泄露凭据；
- 直接构造 `MediaLease` 的调用方仍受严格 host 策略约束。

### 5.2 退出清理与线程模型

host / transport / net 三个包创建的每一条线程都是 daemon，并且有确定的关闭路径；残留的非 daemon
线程不来自本插件。

#### 5.2.1 线程清单

| 线程名 | daemon | 创建者 | 关闭责任 |
| --- | --- | --- | --- |
| `saltasmr-range-listener` | 是 | `LoopbackRangeServer` 构造 | `close()`：`listener.close()` → join 最多 1s → 仍在则 `interrupt()` |
| `saltasmr-range-worker`（最多 4 个） | 是 | `LoopbackRangeServer` 的 `ThreadPoolExecutor` | `close()`：`shutdownNow()` + `awaitTermination(1s)` |
| `saltasmr-range-deadline` | 是 | `LoopbackRangeServer` 的 `ScheduledThreadPoolExecutor` | `close()`：`shutdownNow()` + `awaitTermination(1s)` |
| `saltasmr-permission-watch` | 是 | `HostPlayback` 构造（500ms 轮询权限） | `HostPlayback.close()`：`shutdownNow()`；权限撤销时 watchdog 自行 `close()` |
| `saltasmr-cover-refresh` | 是 | `HostPlayback` 构造 | `HostPlayback.close()`：`shutdownNow()` |
| `saltasmr-cover-retire` | 是 | `PlaybackCoverFile.close()` 遇到 Windows 句柄占用时 | 有界重试（5×300ms）后自行退出 |
| `saltasmr-media-cache` | 是 | `transport/MediaDiskCache` 的维护线程 | `MediaDiskCache.close()` / `LoopbackRangeServer.close()` / `HostPlayback.close()`：`shutdownNow()` + `awaitTermination(1s)`；保留缓存文件 |
| `saltasmr-network-deadlines`（静态 2 个） | 是 | `net/RequestScope` 静态 `ScheduledThreadPoolExecutor` | 进程级共享；核心线程 5s 空闲回收，插件 stop 不主动 shutdown |
| `saltasmr-network-disconnect`（缓存池） | 是 | `net/RequestScope` 静态缓存线程池 | 60s 空闲回收；daemon |
| `saltasmr-probe-upstream` | 是 | 测试 fixture（`HostAbiProbe`） | 测试结束 `server.stop(0)`；daemon |

本插件不创建非 daemon 线程；`HostPlayback.close()` / `LoopbackRangeServer.close()` 停止各自拥有的
worker、定时器、监听端口、Hook、临时文件与 lease。`RequestScope` 的静态 helper 池是进程级 daemon
工具，不随单个播放会话关闭，也不阻止 JVM 退出。

#### 5.2.2 close 语义与幂等性

- `LoopbackRangeServer.close()`：CAS 幂等；先撤销全部 lease 并关闭匹配连接 → `listener.close()`
  → 关闭所有在途 `Request` → `shutdownNow` 两个池并 `awaitTermination(1s)` → join accept 线程
  （仅 1s）→ 关闭 `MediaDiskCache` 维护线程但保留缓存文件；之后再 `register()` 抛
  `IllegalStateException`。
- `HostPlayback.close()`：CAS 幂等；停 `permissionWatcher` / `coverTimers` → 释放 retained
  （`adapter.unregister` + `transport.revoke` + 关闭封面临时文件）→ 关闭启动 Hook →
  `engineLink.close()`（`HookHandle.close()` + 从宿主三个拦截器列表 detach）→ `transport.close()`。
- `RequestScope.close()`：取消自身 deadline / permission 定时任务并异步断开其 socket；静态线程池
  为 daemon，不做进程级 shutdown。
- 封面刷新只通过 `SwingUtilities.invokeLater` 投递到宿主已有的 EDT；插件不创建 AWT 窗口或自己的 EDT。

#### 5.2.3 退出 Salt 后进程驻留的判定

本机观察：Salt 主窗口不可见后进程仍存在，并且存在隐藏的 `MediaPlayer SMTC window`（系统媒体集成）。
这属于宿主系统媒体集成或“关闭到托盘”行为，不是插件线程。判定步骤：

1. 禁用插件后重启 Salt：进程仍驻留 → 与插件无关。
2. 启用插件但不打开页面、不播放：退出后仍驻留 → 插件代码未产生驻留。
3. 启用插件并播放 / 关闭页面后退出：用 `jcmd <pid> Thread.print` 搜索 `saltasmr-`；本插件线程应为
   0 或仅 `saltasmr-network-*` 静态 daemon；若驻留线程是 `AWT-EventQueue-*`、
   `MediaPlayer SMTC window`、Steam overlay 或 `Thread-*`（COM / 托盘消息循环），属于宿主 / SMTC / 托盘。
4. 检查宿主设置中的“关闭时最小化到托盘 / 后台运行”选项。
5. 插件在 `stop()/close()` 中只释放自己创建的 Hook / 线程 / socket / 临时文件；不调用
   `System.exit`、不销毁宿主 SMTC / 托盘窗口。

### 5.3 媒体磁盘缓存（`transport/MediaDiskCache`）

音频区间与封面 / 预览图共用一个总大小限制，可一键清理。

#### 5.3.1 路径与文件命名

- 根目录：由调用方传入（插件数据目录下 `cache/`，即 `HostPlayback.open(..., cacheDir, limit)`
  的 `cacheDir`）；目录不存在时首次读写 lazy create。
- 音频区间：`a-<sha256(cacheKey)[:32]>-<first>-<last>.rng`；只缓存已完整校验的 Range 字节，
  `cacheKey` = `AsmrMedia.key`（签名 URL 变化不会使缓存失效）。
- 图片：`i-<sha256(imageKey)[:32]>.img`；`imageKey` 由调用方约定（URL 的 sha256 或
  `workId+type`）。文件里不放 URL / token，只放媒体字节。
- 目录内只识别上述两种文件名；其它文件不读、不改、不删。跨重启按文件 mtime 近似重建全局 LRU。

#### 5.3.2 API

```java
// AsmrPlayback（default 方法，HostPlayback 全部实现）
long cacheBytes();                 // 已用字节
long cacheLimitBytes();            // 0=关闭；-1=无上限；正数=字节上限
void setCacheLimit(long bytes);    // 运行期即时生效，不重建端口；< -1 抛 IllegalArgumentException
void clearCache();                 // 清空索引（cacheBytes() 立即为 0），文件异步删除
byte[] cacheImage(String key);     // 未命中/未启用返回 null
void putCacheImage(String key, byte[] data);   // best effort，失败忽略

// HostPlayback.open
open(permission, hooks, Path cacheDir, long cacheLimitBytes)
open(permission, hooks, UpstreamProxy proxy, Path cacheDir, long cacheLimitBytes)
```

限额语义：0 关闭新写入（已有条目仍可读，直到 `clearCache`）；-1 无上限（不淘汰，仍统计
`usedBytes`）；正数为总预算（档位 250MB / 500MB / 1GB / 2GB / 4GB / 8GB 由 UI 换算）。
`clearCache()` 只删当前实例拥有的 `a-*/i-*` 文件，索引同步清空；`close()` 只停维护线程、保留文件
供下次复用。

#### 5.3.3 集成与 fail-safe

- 音频：`LoopbackRangeServer.fetchRange` 先查缓存（命中直接 206，不访问上游）；未命中读上游后
  写入缓存。缓存操作全部包在 try/catch 中，缓存 IO / 目录不可用 / 写入失败时回退直连上游，
  不影响播放。
- 图片：`LoopbackRangeServer.putCacheImage/cacheImage` 直接转发给共享预算的 `MediaDiskCache`。
- 撤销 / 过期 lease 不会清空整块缓存（缓存 key 是内容身份，与 URL / lease 生命周期无关）。
- 维护线程 `saltasmr-media-cache`（daemon）负责 `clear` / 淘汰后的异步删除与 Windows 句柄重试；
  `close()` 停止该线程，不阻止 Salt 退出。

## 6. 上游代理策略

参考实现 `PinnedHttpsConnection` 使用 `Proxy.NO_PROXY`；本机直连 ASMR.ONE / CDN 会被 reset，
需要走本机 HTTP 代理。Salt 的播放路径是：

```
SaltPlayer -> 本机 LoopbackRangeServer(127.0.0.1) -> 上游 CDN
```

外发请求由本插件传输层发起，代理策略在插件侧独立配置，不依赖 Salt 播放器。

实现（`transport/UpstreamProxy.java`）：

| 工厂 | 行为 |
| --- | --- |
| `UpstreamProxy.DIRECT` | `Proxy.NO_PROXY` 直连 |
| `UpstreamProxy.system()` | JDK `ProxySelector.getDefault()`（受 `java.net.useSystemProxies` / 系统属性影响；宿主 JVM 未开启时可能仍返回 DIRECT） |
| `UpstreamProxy.http(host, port)` / `http("host:port")` | 显式 HTTP 代理；对 HTTPS upstream 由 JDK 通过 `HTTP CONNECT` 隧道 |
| `UpstreamProxy.fromSystemProperties()` | 依次读 `saltasmr.proxy.mode=direct\|system\|http`（+`saltasmr.proxy.host/port`）→ `https.proxyHost/http.proxyHost` → `system()` |

注入方式：

- `HostPlayback.open(BooleanSupplier, HookRegistrar)` 保留，内部使用 `fromSystemProperties()` 兜底；
- `HostPlayback.open(BooleanSupplier, HookRegistrar, UpstreamProxy)` 由插件显式传入：
  `systemProxy=false` → `DIRECT`；有手动代理 → `http("host:port")`；否则优先使用
  `AsmrApi.detectSystemProxyHostPort()` 的注册表解析结果，失败再 `system()` 兜底；
- `LoopbackRangeServer` 提供 `(BooleanSupplier, UpstreamProxy)` 构造与测试用 opener 注入；
  生产路径始终走代理策略。

代理不削弱其它策略：upstream 仍必须 https、头仍是白名单、重定向仍只允许同 host、Range 仍单独
转发。代理不可达时 502 fail-closed。

未验证：真实 `127.0.0.1:7897` 的 CONNECT 隧道（代理是否做 HTTPS MITM、是否需要认证 / 自定义 CA）。
若代理使用自签 CA，宿主 JVM 的 trustStore 需要包含该 CA；本插件不关闭证书校验。

## 7. 验证命令

### 7.1 构建

```powershell
cd D:\DSH\新建文件夹\Salt-Asmr-One
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1
```

- 0.2.7 构建：60 Java + 3 Kotlin/Compose + 4 资源 → `plugin-io.github.saltasmr.asmrone-0.2.7.spmod`（971,942 字节 / 949.2 KB），exit 0。
- 最终 `.spmod` 包含：`classes/host-profiles/windows-steam-1.20.0.properties`、
  `classes/host-profiles/windows-steam-1.20.0-ui.properties`、`classes/preference_config.json`、
  `classes/META-INF/extensions.idx`、`classes/META-INF/MANIFEST.MF`。

### 7.2 HostAbiProbe

```powershell
cd D:\DSH\新建文件夹\Salt-Asmr-One
& "D:\DSH\新建文件夹\Salt-Asmr-One\.tools\jdk\jdk-25.0.5.1+2\bin\javac.exe" --release 25 -encoding UTF-8 -proc:none -cp "build\classes;C:\Program Files (x86)\Steam\steamapps\common\Salt Player for Windows\app\ffmpeg-x64.dll" -d build\test-classes src\test\java\io\github\saltasmr\test\HostAbiProbe.java
& "D:\DSH\新建文件夹\Salt-Asmr-One\.tools\jdk\jdk-25.0.5.1+2\bin\java.exe" -cp "build\test-classes;build\classes;C:\Program Files (x86)\Steam\steamapps\common\Salt Player for Windows\app\ffmpeg-x64.dll" io.github.saltasmr.test.HostAbiProbe
```

0.2.7 结果：build exit 0；HostAbiProbe 157 / 0；verify PASS 1502 / FAIL 0。探针分组：

| 分组 | 检查项 |
| --- | --- |
| profile | class 数 20、归档 SHA-256、20 类 SHA-256、版本 |
| ABI | MediaItem 构造 / 读回、Controller INSTANCE / service / queue / start-hooks、Service、Player、Interceptor、interceptor slots、HttpRangeBassStream、kotlin 桥 |
| 拦截器 | 外部路径返回 null、私有路径成功、缺失 lease failure、子文件 failure、默认方法、注册策略 |
| 回环 | register / isAvailable / HEAD / 0-0 / 随机 / 尾部 / 开放 / 416 / 头隔离 / 同 host 重定向 / 跨 host 拒绝 / 惰性长度 / 过期 / 超长 lease / 撤销 |
| 登录鉴权 | api 允许 / 转发、CDN 拒绝、非法值、同 host 重定向保留、跨 host 拒绝、CDN 无凭据、sanitize |
| 媒体磁盘缓存 | 音频区间 / 图片共享预算、LRU 混合淘汰、-1 无上限、0 关闭、clear、持久化重开、并发、集成 miss / hit / 淘汰 / 清理 / fail-safe / close |
| 本地播放 | AsmrLocalTrack→MediaItem id / path、空 / 缺失 / 相对路径拒绝、错误不回显路径、interceptor 返回 null、未授权 / 关闭 / 越界 |
| 本地播放封面 | 封面 FLAC path / id、本地绑定、无封面 / 非法封面回退、FLAC magic + PICTURE、拦截器本地流且零网络、Range 206/416/后缀/全长、close 幂等 |
| 传输策略 | ByteRange、MediaLease |
| 代理 | direct / explicit / host:port / system-properties / direct-property / unreachable |
| 生命周期 / 退出清理 | open 权限拒绝、未连接 isAvailable、close 幂等 + 线程 / 端口 / 幂等审计 |
| 封面 | create / flac 容器 / close 清理 |

## 8. 未验证风险与限制

1. **真机端到端播放（最高风险）**：静态探针不启动 Salt。`BassStreamInterceptor` 实际被宿主调用、
   `HttpRangeBassStream.defaultRuntime` 实际创建 BASS 句柄、`onLoaded` Hook 生效、音频可听、
   seek / 暂停 / 切歌、封面显示需要真机联调。
2. **启动 Hook 安装**：`PlaybackStartBindings` 注册 12 个 Hook；任一项失败会整体跳过并退回
   “直接 setPlaybackQueue / addToPlay + play”。入队不受影响，但没有 onLoaded 重放保障，个别
   宿主版本可能首曲不自动开始。
3. **class 资源哈希在真实 plugin classloader 中是否可读**：`HostProbe` 通过
   `getResourceAsStream` 校验 20 个 class 字节。若宿主插件加载器不把父加载器资源暴露给插件，
   `open` 会 fail-closed。
4. **封面 FLAC 兼容性**：JPEG / PNG 嵌入标准 FLAC PICTURE block，但 Salt 标签读取器对宽高的
   容错未真机验证；在线封面创建失败会退化为私有 scheme path（不影响音频），本地封面创建失败或
   `coverJpeg()` 为空会直接以音频 path 入队。本地封面 FLAC 的 PICTURE 块已由探针校验 magic +
   mime + 图片字节，真机封面显示仍需联调。
5. **URL / lease 过期**：ASMR.ONE 媒体 URL 可能带时效签名；入队时固定 lease 6h 且不做 URL
   续签。队列长时间停放后再播后面的曲目可能失败（fail-closed，需要重新点播）。
6. **上游长度探测依赖 CDN 行为**：`contentLength=-1` 时首个请求用 HEAD 或 `bytes=0-0` 探测；
   若 CDN 既不支持 HEAD 也不返回 206 / Content-Range，会 502。
7. **代理 CONNECT**：代理认证（407）不支持，MITM 代理需要宿主 JVM trustStore 信任其 CA。
8. **运行时模块约束**：主代码只用 `java.base` 与 `java.desktop`；未使用
   `java.net.http` / `jdk.httpserver` / `java.sql`。测试代码使用 `com.sun.net.httpserver`（仅
   `build/test-classes`，不进 `.spmod`）。`javac --release 25` 通过。
9. **线程契约**：`replaceQueue / playNow` 含磁盘 / 网络准备，插件必须从工作线程调用；
   UI 线程直接调用会阻塞界面。
10. **多 mod 共存**：拦截器用可逆 Overlay 前插并保留其它 mod 条目；若其它 mod 在之后包装 / 替换
    同一列表，`isAttached()` 会检测 overlay 已不存在，入队时失败而不是带病播放。
11. **队列规模**：`maxTracks()=10000`；每条 prepared 项持有 1 个 loopback lease（+ 可选临时封面）。
    极端大队列会占用较多内存 / 临时文件，`close()` 会全部清理。
12. **宿主播放服务尚未初始化时**：`HostPlayback.open` 的 Hook 已注册、attach 延迟；`isAvailable()`
    为 true（Hook 就绪），首次 `replaceQueue / playNow` 会严格检查并抛出
    “Host playback engine not initialized”，由插件提示用户先触发一次播放 / 稍后重试。
13. **登录态鉴权头的调用方约定**：`MediaLease` 对非 `api.asmr.one` host 携带 Authorization 会严格
    抛错；`HostPlayback` 已用 `sanitizeHeaders` 对 CDN 自动丢弃以兼容当前
    `AsmrService.mediaHeaders()` 的统一附加做法。
14. **登录态 CDN 直连 URL 的 token 语义**：当前假设 CDN 不需要 Authorization；若线上实测发现
    某些 CDN host 也需要凭据，需要把该 host 加入显式白名单并单独评审。
15. **退出 Salt 后进程驻留的归属**：host / transport / net 创建的线程全部为 daemon，且 `close()`
    会停止它们；本机观察到的隐藏 `MediaPlayer SMTC window` 属于宿主系统媒体集成 / 托盘行为。

## 9. 真机联调

1. 用 `.spmod` 在 Workshop → Mod management 导入并启用，授予 `CLASS_TRANSFORM`。
2. 在 Salt 中先播放任意本地歌曲（确保 `PlaybackService` / `PiscesPlayer` 已创建），再在 ASMR.ONE
   页面点播放一首曲目。
3. 观察：Salt 播放页出现曲目标题 / 艺术家、开始出声、可 seek / 暂停 / 下一首；页面无异常提示。
4. 排障顺序：
   - `HostProbe` / `open` 异常信息（profile 不匹配、engine 未初始化、Hook 注册失败）；
   - 宿主日志中 `HttpRangeBassStream` / `Bass` 相关错误是否存在 404 / 416；
   - 若首曲不自动播放，检查启动 Hook 是否降级；
   - 若封面不显示，确认封面临时文件存在且 Salt 能解析该 FLAC；必要时退回无封面 path。
5. 关闭插件 / 禁用 mod 后确认：无残留监听端口、临时 `saltasmr-cover-*` 目录被删除、Hook 已解除。
6. 代理真机验证：确认插件传入 `UpstreamProxy.http("host:port")` 后播放可用，再看代理日志是否有
   CONNECT 到 ASMR CDN；若代理带 MITM 证书，需要宿主 JVM trustStore。

## 10. 与参考实现的主要差异

| 参考实现 | 本插件 | 原因 |
| --- | --- | --- |
| `Salt1193PlaybackSession`（含续签 / 歌词 / 缓存 / Lazy 队列 / 播放顺序） | `HostPlayback`（队列 / 播放 / 封面 / 生命周期，无平台耦合） | 去掉 library / auth / lyrics / `TrackKey` 依赖；身份改用 `String key` |
| `NativePlaylistOrder` / `getPlaybackQueueState` 随机序、插入 | 直接 `setPlaybackQueue(items, startIndex)` | `startIndex` 由调用方决定 |
| `ScopedNativeStreams` + JNA `BassFileProcs` 包装、`SealedMediaFile`、abort 池 | `NativeStreamFactory` 直接 `HttpRangeBassStream.create-...` + `defaultRuntime()` | 原生句柄生命周期由宿主持有；减少 JNA / 引擎内部依赖面 |
| `RangeDiskCache`、read-ahead、视频 / MPV 模式、Apple PCM、诊断音、Pinned Kugou | 全部删除 | ASMR.ONE 单一 HTTP 音频场景；保持 `java.base` 可运行、代码可审计 |
| `PinnedHttpsConnection`（`Proxy.NO_PROXY`） | `UpstreamProxy`（DIRECT / system / HTTP host:port） | 本机需要经系统 HTTP 代理访问 ASMR.ONE / CDN |
| `MediaLease(Platform, accountScope, decoded)` | `MediaLease(https URI + 安全头 + length + expiry)` | 身份 `AsmrMedia.key`，无多账号 / 平台概念 |
| 封面仅 PNG、`PlaybackCoverFile` 持久化 / evict | 支持 JPEG + PNG、只保留临时封面 + 精确清理 | ASMR.ONE 封面通常是 JPEG；无持久封面需求 |
| 启动重放含完整队列命令 / 插入 Hook | 精简为 onLoaded + 取消 Hook，失败整体降级 | 降低 Hook 面；无真实 Host 时更稳健 |

## 附录：验证环境

- OS：Windows（本机 Steam 安装）
- JDK 25：`D:\DSH\新建文件夹\Salt-Asmr-One\.tools\jdk\jdk-25.0.5.1+2`（Eclipse Adoptium 25.0.5.1）
- 宿主运行时：`...\Salt Player for Windows\runtime`，release 声明
  `java.base java.desktop java.logging java.xml ...`（主代码未依赖额外模块）
- 测试临时目录：`build/probe-tmp`（通过 `saltasmr.tmpdir` 注入，测试结束删除）；
  不写用户目录、不改 Steam / 宿主安装目录、不启动 Salt 播放器。
