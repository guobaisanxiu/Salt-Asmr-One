package io.github.saltasmr.ui;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import javax.imageio.ImageIO;
import javax.swing.ImageIcon;
import javax.swing.SwingUtilities;

import io.github.saltasmr.plugin.AsmrService;

/**
 * 界面封面缓存：把远程封面解码为指定尺寸的 {@link ImageIcon}。
 *
 * <p>线程约束：{@link #request} 可从 EDT 调用（立即返回）；网络与解码在
 * {@link AsmrService} 的后台线程完成，回调再切回 EDT。重复请求同一地址会去重。</p>
 */
final class CoverCache {

    private static final int MAX_ENTRIES = 192;
    private static final Color PLACEHOLDER_BACKGROUND = new Color(0xE8, 0xE8, 0xE8);
    private static final Color PLACEHOLDER_FOREGROUND = new Color(0x9A, 0x9A, 0x9A);

    private final AsmrService service;
    private final Map<String, ImageIcon> icons = new LinkedHashMap<>(64, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, ImageIcon> eldest) {
            return size() > MAX_ENTRIES;
        }
    };
    private final Set<String> pending = ConcurrentHashMap.newKeySet();
    private final Map<Integer, ImageIcon> placeholders = new ConcurrentHashMap<>();

    CoverCache(AsmrService service) {
        this.service = service;
    }

    /** 已缓存则返回图标，否则返回 null（并可用 {@link #request} 触发加载）。 */
    ImageIcon cached(String url, int size) {
        if (url == null || url.isBlank()) {
            return null;
        }
        synchronized (icons) {
            return icons.get(key(url, size));
        }
    }

    /** 请求加载；完成后在 EDT 调用 {@code onLoaded}（失败也会调用，让界面重绘占位图）。 */
    void request(String url, int size, Runnable onLoaded) {
        if (url == null || url.isBlank()) {
            return;
        }
        String cacheKey = key(url, size);
        synchronized (icons) {
            if (icons.containsKey(cacheKey)) {
                return;
            }
        }
        if (!pending.add(cacheKey)) {
            return;
        }
        service.coverAsync(url).whenComplete((bytes, failure) -> {
            ImageIcon icon = null;
            if (failure == null && bytes != null && bytes.length > 0) {
                icon = decode(bytes, size);
            }
            if (icon != null) {
                synchronized (icons) {
                    icons.put(cacheKey, icon);
                }
            }
            pending.remove(cacheKey);
            if (onLoaded != null) {
                SwingUtilities.invokeLater(onLoaded);
            }
        });
    }

    /** 灰底“封面”占位图。 */
    ImageIcon placeholder(int size) {
        return placeholders.computeIfAbsent(size, CoverCache::createPlaceholder);
    }

    private static String key(String url, int size) {
        return size + "|" + url;
    }

    private static ImageIcon decode(byte[] bytes, int size) {
        try {
            BufferedImage source = ImageIO.read(new ByteArrayInputStream(bytes));
            if (source == null || source.getWidth() <= 0 || source.getHeight() <= 0) {
                return null;
            }
            return new ImageIcon(scale(source, size));
        } catch (Throwable failure) {
            return null;
        }
    }

    private static BufferedImage scale(BufferedImage source, int size) {
        int width = source.getWidth();
        int height = source.getHeight();
        double ratio = Math.min((double) size / width, (double) size / height);
        int targetWidth = Math.max(1, (int) Math.round(width * ratio));
        int targetHeight = Math.max(1, (int) Math.round(height * ratio));
        BufferedImage result = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = result.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING,
                    RenderingHints.VALUE_RENDER_QUALITY);
            graphics.drawImage(source, (size - targetWidth) / 2, (size - targetHeight) / 2,
                    targetWidth, targetHeight, null);
        } finally {
            graphics.dispose();
        }
        return result;
    }

    private static ImageIcon createPlaceholder(int size) {
        BufferedImage image = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setColor(PLACEHOLDER_BACKGROUND);
            graphics.fillRect(0, 0, size, size);
            graphics.setColor(PLACEHOLDER_FOREGROUND);
            graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                    RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            String text = "封面";
            java.awt.Font font = new java.awt.Font(java.awt.Font.DIALOG,
                    java.awt.Font.PLAIN, Math.max(10, size / 5));
            java.awt.FontMetrics metrics = graphics.getFontMetrics(font);
            graphics.setFont(font);
            graphics.drawString(text, (size - metrics.stringWidth(text)) / 2,
                    (size - metrics.getHeight()) / 2 + metrics.getAscent());
        } finally {
            graphics.dispose();
        }
        return new ImageIcon(image);
    }

    /** 允许界面模块按需释放（窗口销毁时调用）。 */
    void clear() {
        synchronized (icons) {
            icons.clear();
        }
        pending.clear();
    }
}
