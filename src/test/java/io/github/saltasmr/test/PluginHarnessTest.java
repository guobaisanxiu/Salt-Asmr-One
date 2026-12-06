package io.github.saltasmr.test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import com.xuncorp.spw.workshop.api.ActionShortcut;
import com.xuncorp.spw.workshop.api.Channel;
import com.xuncorp.spw.workshop.api.KeyBindingManager;
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint;
import com.xuncorp.spw.workshop.api.PluginContext;
import com.xuncorp.spw.workshop.api.PluginPermission;
import com.xuncorp.spw.workshop.api.WorkshopApi;
import com.xuncorp.spw.workshop.api.config.ConfigHelper;
import com.xuncorp.spw.workshop.api.config.ConfigManager;
import com.xuncorp.spw.workshop.api.hook.HookRegistrar;

import io.github.saltasmr.asmr.AsmrAudioFile;
import io.github.saltasmr.asmr.AsmrPage;
import io.github.saltasmr.asmr.AsmrWork;
import io.github.saltasmr.asmr.AsmrWorkDetail;
import io.github.saltasmr.media.AsmrMedia;
import io.github.saltasmr.playback.AsmrPlayback;
import io.github.saltasmr.plugin.AsmrConfig;
import io.github.saltasmr.plugin.AsmrPlugin;
import io.github.saltasmr.plugin.AsmrService;

/**
 * 插件外壳 Harness 测试（纯 main，无 JUnit 依赖）。
 *
 * <p>覆盖：</p>
 * <ul>
 *   <li>插件生命周期：启动/停用/重复启停、仅 class-transform 权限、无权限降级、配置监听注册与移除；</li>
 *   <li>静态配置页回调：{@code openWindow()} 在无图形环境（headless）下转 toast 不抛异常；
 *       {@code diagnoseHost()} 异步探测失败也转 toast；</li>
 *   <li>不再注册全局快捷键（无 key-bindings 权限）；入口为侧边栏与配置页。</li>
 *   <li>服务注入路径：列表/搜索/热门/详情、错误脱敏、播放端口失败重试、关闭幂等；</li>
 *   <li>配置读取：token/代理/每页数量/默认来源与默认值兜底。</li>
 * </ul>
 *
 * <p>运行方式见 docs/PLUGIN_UI.md。测试通过反射设置
 * {@code WorkshopApi.Companion.instance} 为假实现，结束后恢复原值。</p>
 */
public final class PluginHarnessTest {

    private static int checks;

    public static void main(String[] args) throws Exception {
        // 必须在任何 AWT/Swing 类初始化之前设置：openWindow() 应在 headless 下安全降级。
        System.setProperty("java.awt.headless", "true");

        testServiceInjectionAndLifecycle();
        testServiceFailureRedaction();
        testConfigReading();
        testPluginLifecycle();

        System.out.println("ALL TESTS PASSED: " + checks + " checks");
    }

    // ------------------------------------------------------------------
    // 测试 1：AsmrService 注入路径、播放端口失败重试、关闭幂等
    // ------------------------------------------------------------------

    private static void testServiceInjectionAndLifecycle() throws Exception {
        FakeSettings settings = new FakeSettings("secret-token-x", false, 2, "create_date");
        FakeApi api = new FakeApi();
        FakeLauncher launcher = new FakeLauncher();
        launcher.failures = 1;
        AsmrService service = new AsmrService(settings, api, launcher);
        try {
            AsmrPage<AsmrWork> works = service.listWorks(1);
            check(works.items().size() == 2, "作品列表应返回 2 条");
            check(api.worksCalls == 1, "应调用一次 works");
            check(api.lastPageSize == 2, "应使用配置的每页数量 2");
            check(AsmrConfig.SOURCE_LATEST.equals(api.lastOrder), "最新来源应使用 create_date 排序");

            FakeApi popularApi = new FakeApi();
            AsmrService popularService = new AsmrService(
                    new FakeSettings(null, false, 24, "popular"), popularApi, null);
            try {
                popularService.listWorks(1);
                check(popularApi.popularCalls == 1, "热门来源应调用 popular 接口");
                check(popularApi.worksCalls == 0, "热门来源不应调用 works 接口");
            } finally {
                popularService.close();
            }

            check(service.search("雨", 1).items().size() == 1, "搜索应返回 1 条");
            check(service.popular(1).items().size() == 2, "热门应返回 2 条");
            check(service.detail(42).work().id() == 42, "详情应返回指定作品");
            check(service.pageSize() == 2, "pageSize() 应为 2");

            try {
                service.playWork(service.detail(42), 1);
                check(false, "宿主播放端口首次失败时 playWork 应抛 IOException");
            } catch (IOException expected) {
                check(expected.getMessage().contains("宿主播放接口不可用"),
                        "首次播放失败应给出中文原因");
                check(!expected.getMessage().contains("media.example"),
                        "错误信息不得包含媒体直链");
                check(!expected.getMessage().contains("secret-token-x"),
                        "错误信息不得包含 token");
            }
            check(launcher.attempts == 1, "播放端口应只尝试一次");

            String message = service.playWork(service.detail(42), 1);
            check(message.contains("2 首"), "播放结果应说明曲目数");
            check(message.contains("第 2 首"), "播放结果应说明起始曲目");
            check(launcher.attempts == 2, "播放端口失败后下次调用应重试");

            FakePlayback playback = launcher.playback;
            check(playback.lastTracks != null && playback.lastTracks.size() == 2,
                    "replaceQueue 应收到 2 个媒体项");
            check(playback.lastIndex == 1, "应把 startIndex 传给宿主");
            AsmrMedia first = playback.lastTracks.get(0);
            check("asmr:42:1".equals(first.key()), "媒体 key 应为 asmr:42:1");
            check("测试社团".equals(first.artist()), "artist 应为社团名");
            check("测试作品".equals(first.album()), "album 应为作品标题");
            check(first.hasCover() && first.coverJpeg().length == 3, "应把封面字节填入媒体项");
            check(api.fetchBytesCalls == 2, "每次播放应只抓取一次主封面");
            check("Bearer secret-token-x".equals(first.headers().get("Authorization")),
                    "带 token 时媒体请求应携带 Authorization");
            check(service.diagnosePlayback().startsWith("宿主播放接口可用"),
                    "播放端口可用时诊断应给出成功说明");
        } finally {
            service.close();
            service.close();
            check(api.closed, "close() 应关闭网络后端");
            check(launcher.playback.closed, "close() 应关闭宿主播放端口");
            try {
                service.listWorks(1);
                check(false, "关闭后调用应抛 IOException");
            } catch (IOException expected) {
                check(expected.getMessage().contains("已关闭"), "关闭后错误信息应说明服务已关闭");
            }
        }

        AsmrService clamped = new AsmrService(new FakeSettings(null, false, 999, "create_date"),
                new FakeApi(), null);
        try {
            check(clamped.pageSize() == AsmrConfig.MAX_PAGE_SIZE, "每页数量应夹取到上限");
        } finally {
            clamped.close();
        }

        AsmrService preview = AsmrService.preview();
        try {
            check(preview.isPreview(), "preview() 应标记为预览模式");
            check(preview.listWorks(1).items().size() > 0, "预览模式应返回内置示例作品");
            try {
                preview.playWork(preview.detail(9000), 0);
                check(false, "预览模式播放应失败");
            } catch (IOException expected) {
                check(expected.getMessage().contains("预览模式"), "预览模式失败应提示未连接宿主");
            }
        } finally {
            preview.close();
        }
        checks++;
        System.out.println("[OK] AsmrService 注入路径、播放重试与关闭幂等");
    }

    // ------------------------------------------------------------------
    // 测试 2：错误脱敏
    // ------------------------------------------------------------------

    private static void testServiceFailureRedaction() throws Exception {
        FakeApi api = new FakeApi();
        api.failWorks = new IOException("连接失败 https://api.asmr.one/api/works?token=abc123");
        AsmrService service = new AsmrService(new FakeSettings(null, false, 24, "create_date"), api, null);
        try {
            service.listWorks(1);
            check(false, "后端失败时 listWorks 应抛 IOException");
        } catch (IOException expected) {
            String message = expected.getMessage();
            check(message.contains("加载作品列表失败"), "错误应包含中文动作说明");
            check(!message.contains("https://"), "错误不得输出原始 URL");
            check(!message.contains("abc123"), "错误不得输出 token 值");
        } finally {
            service.close();
        }

        FakeApi failingDetail = new FakeApi();
        failingDetail.failDetail = new IOException("详情失败");
        AsmrService detailService = new AsmrService(
                new FakeSettings(null, false, 24, "create_date"), failingDetail, null);
        try {
            detailService.detail(7);
            check(false, "详情失败时应抛 IOException");
        } catch (IOException expected) {
            check(expected.getMessage().contains("加载作品详情失败"),
                    "详情失败应包含中文动作说明");
        } finally {
            detailService.close();
        }
        checks++;
        System.out.println("[OK] 错误脱敏与中文错误文案");
    }

    // ------------------------------------------------------------------
    // 测试 3：配置读取与默认值
    // ------------------------------------------------------------------

    private static void testConfigReading() {
        FakeConfigHelper helper = new FakeConfigHelper();
        helper.values.put("access.token", "tok-1");
        helper.values.put("network.systemProxy", Boolean.TRUE);
        helper.values.put("catalog.pageSize", "12");
        helper.values.put("catalog.source", "popular");
        helper.values.put("network.proxyOverride", "127.0.0.1:7897");
        AsmrConfig config = AsmrConfig.attach(new FakeConfigManager(helper));
        check("tok-1".equals(config.accessToken()), "应读取 access.token");
        check(config.systemProxy(), "应读取 network.systemProxy");
        check(config.pageSize() == 12, "应读取 catalog.pageSize");
        check("popular".equals(config.defaultOrder()), "应读取 catalog.source");
        check("127.0.0.1:7897".equals(config.proxyOverride()), "应读取 network.proxyOverride");

        helper.values.put("access.token", "   ");
        check(config.accessToken() == null, "空白 token 应视为匿名");
        helper.values.put("catalog.pageSize", "999");
        check(config.pageSize() == AsmrConfig.MAX_PAGE_SIZE, "越界每页数量应夹取");
        helper.values.put("catalog.pageSize", "not-a-number");
        check(config.pageSize() == AsmrConfig.DEFAULT_PAGE_SIZE, "非法每页数量应回退默认值");

        AsmrConfig defaults = AsmrConfig.defaults();
        check(defaults.accessToken() == null, "默认配置应为匿名");
        check(defaults.systemProxy(), "默认配置应开启系统代理（无系统代理时自动直连）");
        check(defaults.pageSize() == AsmrConfig.DEFAULT_PAGE_SIZE, "默认每页数量应为 24");
        check(AsmrConfig.SOURCE_LATEST.equals(defaults.defaultOrder()), "默认来源应为最新");
        checks++;
        System.out.println("[OK] 配置读取与默认值兜底");
    }

    // ------------------------------------------------------------------
    // 测试 4：插件生命周期 + 假 WorkshopApi
    // ------------------------------------------------------------------

    private static void testPluginLifecycle() throws Exception {
        WorkshopApi original = readWorkshopInstance();
        FakeWorkshopApi fake = new FakeWorkshopApi();
        installWorkshopInstance(fake);
        Path contextPath = Path.of(System.getProperty("user.dir"), "build", "plugin-harness");
        Files.createDirectories(contextPath);
        try {
            PluginContext context = new PluginContext(
                    "io.github.saltasmr.asmrone",
                    "1.0.0",
                    contextPath.toString(),
                    "1.20.0",
                    Channel.Steam);
            AsmrPlugin plugin = new AsmrPlugin(context);

            // 无任何权限：启用成功（原生界面不可用，其余功能不受影响），不依赖 key-bindings。
            plugin.start();
            check(plugin.service() != null, "start() 应创建服务");
            check(fake.ui.anyContains("已启用"), "start() 应 toast 启用提示");
            check(fake.manager.configManager.listeners.size() == 1,
                    "start() 应注册配置监听");

            // v4：没有 Swing 降级窗口；原生不可用时 openWindow 只 toast，不能抛给配置页。
            AsmrPlugin.openWindow();
            check(fake.ui.anyContains("原生界面尚未就绪"),
                    "headless 下 openWindow 应转换为提示 toast（v4 无独立窗口）");

            // 重复 start 不应重复安装/注册。
            plugin.start();

            plugin.stop();
            check(plugin.service() == null, "stop() 应释放服务");
            check(fake.manager.configManager.listeners.isEmpty(), "stop() 应移除配置监听");
            plugin.stop();
            check(fake.ui.anyContains("已停用"), "stop() 应 toast 停用提示");

            // 停用后配置页回调应给出提示而不是异常。
            int before = fake.ui.toasts.size();
            AsmrPlugin.openWindow();
            check(fake.ui.toasts.size() > before, "停用后 openWindow 应给出提示");
            check(fake.ui.lastContains("尚未启用"), "停用后 openWindow 应提示插件未启用");


            // 授予 class-transform 权限后诊断播放接口（HostPlayback 当前可能为 stub）。
            fake.manager.permissions.add(PluginPermission.CLASS_TRANSFORM);
            AsmrPlugin.diagnoseHost();
            check(waitForToast(fake.ui, "宿主播放接口", 5_000),
                    "diagnoseHost 应输出播放接口诊断提示");

            plugin.stop();
        } finally {
            restoreWorkshopInstance(original);
        }
        checks++;
        System.out.println("[OK] AsmrPlugin 生命周期、仅 class-transform 权限、无权限降级与配置监听");
    }

    // ------------------------------------------------------------------
    // 断言与工具
    // ------------------------------------------------------------------

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) {
            throw new AssertionError("断言失败：" + message);
        }
    }

    private static boolean waitForToast(FakeUi ui, String needle, long timeoutMillis)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (ui.anyContains(needle)) {
                return true;
            }
            Thread.sleep(50L);
        }
        return ui.anyContains(needle);
    }

    private static WorkshopApi readWorkshopInstance() throws Exception {
        Field field = companionClass().getDeclaredField("instance");
        field.setAccessible(true);
        Object value = field.get(null);
        return value instanceof WorkshopApi api ? api : null;
    }

    private static void installWorkshopInstance(WorkshopApi api) throws Exception {
        Field field = companionClass().getDeclaredField("instance");
        field.setAccessible(true);
        field.set(null, api);
    }

    private static void restoreWorkshopInstance(WorkshopApi original) throws Exception {
        Field field = companionClass().getDeclaredField("instance");
        field.setAccessible(true);
        field.set(null, original);
    }

    private static Class<?> companionClass() throws ClassNotFoundException {
        return Class.forName("com.xuncorp.spw.workshop.api.WorkshopApi$Companion");
    }

    // ------------------------------------------------------------------
    // 假实现：WorkshopApi 及配置/快捷键/UI
    // ------------------------------------------------------------------

    private static final class FakeWorkshopApi implements WorkshopApi {
        final FakeUi ui = new FakeUi();
        final FakeManager manager = new FakeManager();
        final FakeHostPlayback playback = new FakeHostPlayback();
        final FakeLibrary library = new FakeLibrary();

        @Override
        public WorkshopApi.Playback getPlayback() {
            return playback;
        }

        @Override
        public WorkshopApi.Ui getUi() {
            return ui;
        }

        @Override
        public HookRegistrar getHookRegistrar() {
            return null;
        }

        @Override
        public WorkshopApi.Manager getManager() {
            return manager;
        }

        @Override
        public WorkshopApi.Library getLibrary() {
            return library;
        }
    }

    private static final class ToastRecord {
        final String text;
        final WorkshopApi.Ui.ToastType type;

        ToastRecord(String text, WorkshopApi.Ui.ToastType type) {
            this.text = text;
            this.type = type;
        }
    }

    private static final class FakeUi implements WorkshopApi.Ui {
        final List<ToastRecord> toasts = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void toast(String text, WorkshopApi.Ui.ToastType type) {
            toasts.add(new ToastRecord(text, type));
        }

        boolean anyContains(String needle) {
            synchronized (toasts) {
                return toasts.stream().anyMatch(toast -> toast.text.contains(needle));
            }
        }

        boolean lastContains(String needle) {
            synchronized (toasts) {
                if (toasts.isEmpty()) {
                    return false;
                }
                return toasts.get(toasts.size() - 1).text.contains(needle);
            }
        }
    }

    private static final class FakeManager implements WorkshopApi.Manager {
        final Set<PluginPermission> permissions = EnumSet.noneOf(PluginPermission.class);
        final FakeKeyBindingManager keys = new FakeKeyBindingManager();
        final FakeConfigManager configManager = new FakeConfigManager(new FakeConfigHelper());

        @Override
        public ConfigManager createConfigManager(String name) {
            return configManager;
        }

        @Override
        public ConfigManager createConfigManager() {
            return configManager;
        }

        @Override
        public KeyBindingManager getKeyBindingManager() {
            return keys;
        }

        @Override
        public boolean isPermissionGranted(PluginPermission permission) {
            return permissions.contains(permission);
        }
    }

    private static final class FakeConfigManager implements ConfigManager {
        final FakeConfigHelper helper;
        final List<Consumer<ConfigHelper>> listeners = new CopyOnWriteArrayList<>();

        FakeConfigManager(FakeConfigHelper helper) {
            this.helper = helper;
        }

        @Override
        public ConfigHelper getConfig() {
            return helper;
        }

        @Override
        public ConfigHelper getConfig(String name) {
            return helper;
        }

        @Override
        public void addConfigChangeListener(Consumer<ConfigHelper> listener) {
            listeners.add(listener);
        }

        @Override
        public void addConfigChangeListener(String name, Consumer<ConfigHelper> listener) {
            listeners.add(listener);
        }

        @Override
        public void removeConfigChangeListener(Consumer<ConfigHelper> listener) {
            listeners.remove(listener);
        }
    }

    private static final class FakeConfigHelper implements ConfigHelper {
        final Map<String, Object> values = new ConcurrentHashMap<>();

        @Override
        @SuppressWarnings("unchecked")
        public <T> T get(String key, T defaultValue) {
            Object value = values.get(key);
            if (value == null) {
                return defaultValue;
            }
            if (defaultValue instanceof String) {
                return (T) String.valueOf(value);
            }
            if (defaultValue instanceof Boolean) {
                return value instanceof Boolean ? (T) value : defaultValue;
            }
            if (defaultValue instanceof Integer) {
                if (value instanceof Number number) {
                    return (T) Integer.valueOf(number.intValue());
                }
                if (value instanceof String text) {
                    try {
                        return (T) Integer.valueOf(text.trim());
                    } catch (NumberFormatException ignored) {
                        return defaultValue;
                    }
                }
                return defaultValue;
            }
            try {
                return (T) value;
            } catch (ClassCastException ignored) {
                return defaultValue;
            }
        }

        @Override
        public void set(String key, Object value) {
            values.put(key, value);
        }

        @Override
        public boolean save() {
            return true;
        }

        @Override
        public boolean reload() {
            return true;
        }

        @Override
        public Path getConfigPath() {
            return Path.of("config.json");
        }
    }

    private static final class FakeKeyBindingManager implements KeyBindingManager {
        final List<Registration> registerCalls = new CopyOnWriteArrayList<>();
        final List<String> unregisterCalls = new CopyOnWriteArrayList<>();

        @Override
        public AutoCloseable register(
                String actionId,
                String title,
                ActionShortcut shortcut,
                boolean hasGlobal,
                Runnable handler) {
            Registration registration = new Registration(actionId, title, shortcut, hasGlobal, handler);
            registerCalls.add(registration);
            return registration;
        }

        @Override
        public void unregister(String actionId) {
            unregisterCalls.add(actionId);
        }

        static final class Registration implements AutoCloseable {
            final String actionId;
            final String title;
            final ActionShortcut shortcut;
            final boolean hasGlobal;
            final Runnable handler;
            volatile boolean handleClosed;

            Registration(String actionId, String title, ActionShortcut shortcut,
                         boolean hasGlobal, Runnable handler) {
                this.actionId = actionId;
                this.title = title;
                this.shortcut = shortcut;
                this.hasGlobal = hasGlobal;
                this.handler = handler;
            }

            @Override
            public void close() {
                handleClosed = true;
            }
        }
    }

    private static final class FakeHostPlayback implements WorkshopApi.Playback {
        @Override
        public boolean isPlaying() {
            return false;
        }

        @Override
        public PlaybackExtensionPoint.MediaItem getCurrentMediaItem() {
            return null;
        }

        @Override
        public void changeExclusive(boolean exclusive) {
            // no-op
        }

        @Override
        public void pause() {
            // no-op
        }

        @Override
        public void play() {
            // no-op
        }

        @Override
        public void previous() {
            // no-op
        }

        @Override
        public void next() {
            // no-op
        }

        @Override
        public void seekTo(long position) {
            // no-op
        }
    }

    private static final class FakeLibrary implements WorkshopApi.Library {
        @Override
        public CompletionStage<PlaybackExtensionPoint.MediaItem> getTrackById(String id) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<byte[]> getCoverById(String id) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<List<PlaybackExtensionPoint.MediaItem>> getAllTracks() {
            return CompletableFuture.completedFuture(List.of());
        }

        @Override
        public CompletionStage<List<PlaybackExtensionPoint.MediaItem>> getTracks(String afterId, int limit) {
            return CompletableFuture.completedFuture(List.of());
        }
    }

    // ------------------------------------------------------------------
    // 假实现：服务依赖
    // ------------------------------------------------------------------

    private static final class FakeSettings implements AsmrService.Settings {
        final String token;
        final boolean proxy;
        final int pageSize;
        final String order;

        FakeSettings(String token, boolean proxy, int pageSize, String order) {
            this.token = token;
            this.proxy = proxy;
            this.pageSize = pageSize;
            this.order = order;
        }

        @Override
        public String accessToken() {
            return token;
        }

        @Override
        public boolean systemProxy() {
            return proxy;
        }

        @Override
        public int pageSize() {
            return pageSize;
        }

        @Override
        public String defaultOrder() {
            return order;
        }
    }

    private static final AsmrWork WORK_ONE = new AsmrWork(
            42L,
            "测试作品",
            "测试社团",
            List.of("耳语", "助眠"),
            "https://api.example/cover.jpg",
            "https://api.example/thumb.jpg",
            "2025-01-01",
            "2025-01-02",
            120L,
            4.5,
            false,
            true,
            List.of("测试声优"));

    private static final AsmrWork WORK_TWO = new AsmrWork(
            43L,
            "第二个作品",
            "第二社团",
            List.of("自然音"),
            "https://api.example/cover2.jpg",
            "https://api.example/thumb2.jpg",
            "2025-02-01",
            "2025-02-02",
            80L,
            4.0,
            true,
            false,
            List.of());

    private static final class FakeApi implements AsmrService.Api {
        int worksCalls;
        int searchCalls;
        int popularCalls;
        int detailCalls;
        int fetchBytesCalls;
        int lastPageSize;
        String lastOrder;
        boolean closed;
        IOException failWorks;
        IOException failDetail;

        @Override
        public AsmrPage<AsmrWork> works(int page, int pageSize, String order, String sort)
                throws IOException {
            worksCalls++;
            lastPageSize = pageSize;
            lastOrder = order;
            if (failWorks != null) {
                throw failWorks;
            }
            return new AsmrPage<>(List.of(WORK_ONE, WORK_TWO), page, pageSize, 20L);
        }

        @Override
        public AsmrPage<AsmrWork> search(String keyword, int page, int pageSize) {
            searchCalls++;
            return new AsmrPage<>(List.of(WORK_ONE), page, pageSize, 1L);
        }

        @Override
        public AsmrPage<AsmrWork> popular(int page, int pageSize) {
            popularCalls++;
            return new AsmrPage<>(List.of(WORK_TWO, WORK_ONE), page, pageSize, 2L);
        }

        @Override
        public AsmrWorkDetail detail(long workId) throws IOException {
            detailCalls++;
            if (failDetail != null) {
                throw failDetail;
            }
            return new AsmrWorkDetail(
                    workId == WORK_TWO.id() ? WORK_TWO : WORK_ONE,
                    List.of(
                            new AsmrAudioFile(1L, workId + "/1", "01 第一轨.mp3",
                                    "https://media.example/1.mp3", 100L),
                            new AsmrAudioFile(2L, workId + "/2", "02 第二轨.mp3",
                                    "https://media.example/2.mp3", 200L)),
                    List.of());
        }

        @Override
        public byte[] fetchBytes(String url) {
            fetchBytesCalls++;
            return new byte[]{1, 2, 3};
        }

        @Override
        public void setToken(String token) {
            // no-op
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static final class FakeLauncher implements AsmrService.PlaybackLauncher {
        int failures;
        int attempts;
        final FakePlayback playback = new FakePlayback();

        @Override
        public AsmrPlayback launch() throws Exception {
            attempts++;
            if (failures > 0) {
                failures--;
                throw new IllegalStateException("无法连接宿主 https://media.example/secret.mp3");
            }
            return playback;
        }
    }

    private static final class FakePlayback implements AsmrPlayback {
        boolean available = true;
        boolean closed;
        int maxTracks = 10_000;
        List<AsmrMedia> lastTracks;
        int lastIndex = -1;

        @Override
        public boolean isAvailable() {
            return available && !closed;
        }

        @Override
        public int maxTracks() {
            return maxTracks;
        }

        @Override
        public void replaceQueue(List<AsmrMedia> tracks, int startIndex) {
            lastTracks = List.copyOf(tracks);
            lastIndex = startIndex;
        }

        @Override
        public void playNow(List<AsmrMedia> tracks) {
            lastTracks = List.copyOf(tracks);
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
