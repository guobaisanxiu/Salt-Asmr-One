package io.github.saltasmr.plugin;

import com.xuncorp.spw.workshop.api.WorkshopApi;
import com.xuncorp.spw.workshop.api.config.ConfigHelper;
import com.xuncorp.spw.workshop.api.config.ConfigManager;

/**
 * ASMR.ONE 插件配置读取器。
 *
 * <p>配置项声明位于 {@code src/main/resources/preference_config.json}，宿主把用户设置写入
 * {@code config.json}。本类只做“读取 + 类型兜底”，不主动保存用户修改，避免与宿主配置页
 * 互相覆盖。</p>
 *
 * <p>默认值必须与 {@code preference_config.json} 保持一致；配置缺失、类型不符或宿主 API
 * 不可用时全部回退到默认值，不向调用方抛异常。</p>
 */
public final class AsmrConfig implements AsmrService.Settings {

    /** 配置组对应的文件名（必须与 preference_config.json 的 config 字段一致）。 */
    public static final String CONFIG_FILE = "config.json";

    /** 每页作品数默认值。 */
    public static final int DEFAULT_PAGE_SIZE = 24;
    /** 每页作品数下限。 */
    public static final int MIN_PAGE_SIZE = 1;
    /** 每页作品数上限，避免一次拉取过多。 */
    public static final int MAX_PAGE_SIZE = 100;

    /** 来源“最新”的排序值，与 ASMR.ONE API 的 order 参数一致。 */
    public static final String SOURCE_LATEST = "create_date";
    /** 来源“热门”的取值。 */
    public static final String SOURCE_POPULAR = "popular";

    private final ConfigHelper helper;

    private AsmrConfig(ConfigHelper helper) {
        this.helper = helper;
    }

    /**
     * 使用宿主配置管理器打开 {@code config.json}。
     *
     * @throws RuntimeException 宿主 API 不可用时由调用方决定降级策略
     */
    public static AsmrConfig attach(ConfigManager manager) {
        if (manager == null) {
            throw new IllegalArgumentException("ConfigManager 为空");
        }
        ConfigHelper helper = manager.getConfig(CONFIG_FILE);
        try {
            helper.reload();
        } catch (Throwable ignored) {
            // reload 失败不阻断启用：后续 get() 会回退到默认值。
        }
        return new AsmrConfig(helper);
    }

    /** 直接使用当前已安装宿主创建配置读取器。 */
    public static AsmrConfig open() {
        return attach(WorkshopApi.manager().createConfigManager());
    }

    /** 不依赖宿主的默认配置（用于独立预览与异常降级）。 */
    public static AsmrConfig defaults() {
        return new AsmrConfig(null);
    }

    /** 重新从磁盘读取；宿主不可用时返回 false。 */
    public boolean reload() {
        if (helper == null) {
            return false;
        }
        try {
            return helper.reload();
        } catch (Throwable failure) {
            return false;
        }
    }

    @Override
    public String accessToken() {
        String value = readString("access.token", "");
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    @Override
    public boolean systemProxy() {
        Boolean value = readBoolean("network.systemProxy", Boolean.TRUE);
        return Boolean.TRUE.equals(value);
    }

    @Override
    public int pageSize() {
        Integer value = readInteger("catalog.pageSize", DEFAULT_PAGE_SIZE);
        int size = value == null ? DEFAULT_PAGE_SIZE : value;
        return Math.max(MIN_PAGE_SIZE, Math.min(MAX_PAGE_SIZE, size));
    }

    @Override
    public String defaultOrder() {
        String value = readString("catalog.source", SOURCE_LATEST);
        return SOURCE_POPULAR.equals(value) ? SOURCE_POPULAR : SOURCE_LATEST;
    }

    /**
     * 手动代理覆盖（{@code host:port}）。为空表示自动：systemProxy 开启时按系统代理，
     * 关闭时直连。本机实测直连会被重置，通常需要填写本机代理端口。
     */
    @Override
    public String proxyOverride() {
        String value = readString("network.proxyOverride", "");
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    /** v5：作品详情目录树默认收起（默认 true）。 */
    @Override
    public boolean detailFoldersCollapsed() {
        return Boolean.TRUE.equals(readBoolean("ui.detailFoldersCollapsed", Boolean.TRUE));
    }

    /** v5：目录树显示全部文件类型（图片/PDF 等，默认 true）。 */
    @Override
    public boolean showAllFiles() {
        return Boolean.TRUE.equals(readBoolean("ui.showAllFiles", Boolean.TRUE));
    }

    /** 支持的域名策略（与 preference_config.json 的 network.domain 一致）。 */
    public static final String DOMAIN_AUTO = "auto";
    private static final java.util.List<String> DOMAINS = java.util.List.of(
            DOMAIN_AUTO, "asmr.one", "asmr-100.com", "asmr-200.com", "asmr-300.com");

    /**
     * v5：域名策略。默认 auto（自动探测并缓存 10 分钟）；非法值回退 auto，保证不会因脏配置启动失败。
     */
    @Override
    public String domain() {
        String value = readString("network.domain", DOMAIN_AUTO);
        String normalized = value == null ? DOMAIN_AUTO : value.trim().toLowerCase(java.util.Locale.ROOT);
        return DOMAINS.contains(normalized) ? normalized : DOMAIN_AUTO;
    }

    /** 磁盘媒体缓存档位（MB）：0=关闭，-1=无上限；其余为 250/500/1024/2048/4096/8192。 */
    public static final int DEFAULT_CACHE_MB = 1024;
    public static final int UNLIMITED_CACHE_MB = -1;
    public static final int MAX_PORT_CACHE_MB = 8192;
    private static final java.util.Set<Integer> CACHE_PRESETS =
            java.util.Set.of(0, 250, 500, 1024, 2048, 4096, 8192, UNLIMITED_CACHE_MB);

    /** v6/v18：存储目录（作品下载与本地字幕；空串表示未设置，首次下载时弹目录选择框）。 */
    @Override
    public String downloadDir() {
        String value = readString("download.dir", "");
        return value == null ? "" : value.trim();
    }

    /** v6：网格列数；0=自动，2-6=固定；非法值回退自动。 */
    @Override
    public int gridColumns() {
        String value = readString("ui.gridColumns", "auto");
        if (value == null || value.isBlank() || "auto".equalsIgnoreCase(value.trim())) {
            return 0;
        }
        try {
            int parsed = Integer.parseInt(value.trim());
            return parsed >= 2 && parsed <= 6 ? parsed : 0;
        } catch (NumberFormatException invalid) {
            return 0;
        }
    }

    /** v12：同时下载任务数（白名单 1..5；非法/缺失回退 3）。 */
    public int downloadConcurrency() {
        Integer value = readInteger("download.concurrency", 3);
        int count = value == null ? 3 : value;
        return count >= 1 && count <= 5 ? count : 3;
    }

    /** v21：历史浏览默认保存条数。 */
    public static final int DEFAULT_HISTORY_LIMIT = 20;

    /** v21：历史浏览保存条数白名单（0 = 不记录）。 */
    private static final java.util.List<Integer> HISTORY_LIMITS =
            java.util.List.of(0, 10, 20, 50, 100, 200);

    /** v21：历史浏览保存条数白名单裁剪；非法/缺失回退 20。 */
    public static int normalizeHistoryLimit(Integer value) {
        return value != null && HISTORY_LIMITS.contains(value)
                ? value
                : DEFAULT_HISTORY_LIMIT;
    }

    /** v21：历史浏览保存条数（0=不记录；白名单 0/10/20/50/100/200，默认 20）。 */
    @Override
    public int historyLimit() {
        return normalizeHistoryLimit(readInteger("ui.historyLimit", DEFAULT_HISTORY_LIMIT));
    }

    /**
     * v21：历史浏览存储文件（配置目录/history.json，与 config.json 同目录）。
     * 宿主不可用时返回 null，由 {@link AsmrHistoryStore} 回退临时目录。
     */
    public java.nio.file.Path historyFile() {
        if (helper == null) {
            return null;
        }
        try {
            java.nio.file.Path configPath = helper.getConfigPath();
            if (configPath == null) {
                return null;
            }
            java.nio.file.Path parent = configPath.toAbsolutePath().getParent();
            return parent == null ? null : parent.resolve(AsmrHistoryStore.FILE_NAME);
        } catch (Throwable failure) {
            return null;
        }
    }

    /**
     * v6：本地媒体磁盘缓存档位（MB，`cache.maxMb`，固定档位）。
     * 0=不缓存；-1=无上限（按磁盘空间，不自动淘汰）；其余为 250/500/1024/2048/4096/8192。
     */
    @Override
    public int cacheMaxMb() {
        Integer value = readInteger("cache.maxMb", DEFAULT_CACHE_MB);
        int mb = value == null ? DEFAULT_CACHE_MB : value;
        return CACHE_PRESETS.contains(mb) ? mb : DEFAULT_CACHE_MB;
    }

    /**
     * 传给播放端口的缓存限额（字节）：0=关闭，-1=无上限（task-16 约定），
     * 其它为 MB*1024*1024（最大 8192MB=8GiB）。
     */
    public long cacheLimitBytes() {
        int mb = cacheMaxMb();
        if (mb <= UNLIMITED_CACHE_MB) {
            return -1L;
        }
        if (mb == 0) {
            return 0L;
        }
        return Math.min(MAX_PORT_CACHE_MB, mb) * 1024L * 1024L;
    }

    /** v6：媒体缓存根目录（插件配置目录/cache）；宿主不可用时返回 null，由插件回退临时目录。 */
    public java.nio.file.Path cacheDir() {
        if (helper == null) {
            return null;
        }
        try {
            java.nio.file.Path configPath = helper.getConfigPath();
            if (configPath == null) {
                return null;
            }
            java.nio.file.Path parent = configPath.toAbsolutePath().getParent();
            return parent == null ? null : parent.resolve("cache");
        } catch (Throwable failure) {
            return null;
        }
    }

    /** v6：写单个配置值（下载目录等运行期需要持久化的项）；宿主不可用时返回 false。 */
    public boolean saveValue(String key, Object value) {
        if (helper == null || key == null || key.isBlank()) {
            return false;
        }
        try {
            helper.set(key, value);
            return helper.save();
        } catch (Throwable failure) {
            return false;
        }
    }

    /** 当前实际配置文件路径，供诊断提示使用；宿主不可用时返回空串。 */
    public String configPath() {
        if (helper == null) {
            return "";
        }
        try {
            return String.valueOf(helper.getConfigPath());
        } catch (Throwable failure) {
            return "";
        }
    }

    private String readString(String key, String fallback) {
        if (helper == null) {
            return fallback;
        }
        try {
            Object value = helper.get(key, fallback);
            return value == null ? fallback : String.valueOf(value);
        } catch (Throwable failure) {
            return fallback;
        }
    }

    private Boolean readBoolean(String key, Boolean fallback) {
        if (helper == null) {
            return fallback;
        }
        try {
            Object value = helper.get(key, fallback);
            if (value instanceof Boolean bool) {
                return bool;
            }
            if (value instanceof String text) {
                if ("true".equalsIgnoreCase(text.trim())) {
                    return Boolean.TRUE;
                }
                if ("false".equalsIgnoreCase(text.trim())) {
                    return Boolean.FALSE;
                }
            }
        } catch (Throwable ignored) {
            // 类型不符时使用默认值。
        }
        return fallback;
    }

    private Integer readInteger(String key, int fallback) {
        if (helper == null) {
            return fallback;
        }
        try {
            Object value = helper.get(key, String.valueOf(fallback));
            Integer parsed = parseInt(value);
            if (parsed != null) {
                return parsed;
            }
        } catch (Throwable ignored) {
            // 下面再用数值类型尝试一次。
        }
        try {
            Object value = helper.get(key, Integer.valueOf(fallback));
            Integer parsed = parseInt(value);
            if (parsed != null) {
                return parsed;
            }
        } catch (Throwable ignored) {
            // 使用默认值。
        }
        return fallback;
    }

    private static Integer parseInt(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text) {
            String trimmed = text.trim();
            if (trimmed.isEmpty()) {
                return null;
            }
            try {
                return Integer.parseInt(trimmed);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
}
