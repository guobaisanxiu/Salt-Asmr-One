package io.github.saltasmr.plugin;

import java.io.IOException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.lang.reflect.InvocationTargetException;

/**
 * 统一的错误文案与脱敏工具。
 *
 * <p>插件只向界面/日志输出可读的中文说明，绝不输出 token 或媒体直链。
 * 所有异常在跨越线程或界面边界前都应经过本类处理。</p>
 */
public final class AsmrErrors {

    private AsmrErrors() {
    }

    /** 取出最内层的异常，去掉 CompletableFuture / 反射包装。 */
    public static Throwable unwrap(Throwable failure) {
        Throwable current = failure;
        for (int guard = 0; guard < 8 && current != null; guard++) {
            if (current instanceof CompletionException
                    || current instanceof ExecutionException
                    || current instanceof InvocationTargetException) {
                if (current.getCause() == null) {
                    break;
                }
                current = current.getCause();
            } else {
                break;
            }
        }
        return current == null ? failure : current;
    }

    /** 生成一句可展示的中文错误说明（已脱敏、已截断）。 */
    public static String describe(Throwable failure) {
        Throwable current = unwrap(failure);
        if (current == null) {
            return "未知错误";
        }
        String message = current.getMessage();
        if (message == null || message.isBlank()) {
            message = current.getClass().getSimpleName();
        }
        return redact(message.trim());
    }

    /** 包装为 IOException，动作前缀为中文，例如“加载作品列表失败：连接超时”。 */
    public static IOException asIOException(String action, Throwable failure) {
        return new IOException(action + "失败：" + describe(failure), unwrap(failure));
    }

    /** 去掉 URL、Bearer token 等敏感内容，并限制长度，避免界面被刷屏。 */
    public static String redact(String text) {
        if (text == null) {
            return "";
        }
        String result = text;
        result = result.replaceAll("(?i)https?://\\S+", "<地址已隐藏>");
        result = result.replaceAll("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]+", "$1<已隐藏>");
        result = result.replaceAll("(?i)((?:token|authorization)[=:]\\s*)[A-Za-z0-9._~+/=-]+", "$1<已隐藏>");
        result = result.replaceAll("\\s+", " ");
        if (result.length() > 240) {
            result = result.substring(0, 240) + "…";
        }
        return result;
    }
}
