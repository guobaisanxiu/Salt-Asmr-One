package io.github.saltasmr.test;

import java.io.IOException;
import java.util.UUID;

import io.github.saltasmr.asmr.AsmrApi;
import io.github.saltasmr.asmr.AsmrException;

/**
 * 真实网络探针：用<b>故意错误的用户名/密码</b>请求 ASMR.ONE 登录接口。
 *
 * <p>验证点：</p>
 * <ul>
 *   <li>错误凭据返回 HTTP 401/403，异常状态码与中文提示正确；</li>
 *   <li>异常消息 / detail / toString / cause 都不包含密码；</li>
 *   <li>登录失败不会在客户端留下 token；</li>
 *   <li>空凭据在本地被拦截，不产生网络请求。</li>
 * </ul>
 *
 * <p>不保存任何真实账号，也不需要登录成功。网络需要可访问 {@code api.asmr.one}：
 * 默认按插件配置策略启用系统代理；可用 {@code -Dasmr.proxy=host:port} 显式指定。</p>
 */
public final class AsmrLoginLiveProbe {

    public static void main(String[] args) throws Exception {
        FileLogger.ensureUtf8();
        AsmrApi api = new AsmrApi(AsmrApi.DEFAULT_BASE_URL, null, true, 20_000);
        String proxy = System.getProperty("asmr.proxy", "").trim();
        if (!proxy.isEmpty()) {
            api.setProxyOverride(proxy);
            AsmrTestSupport.info("显式代理覆盖: " + proxy);
        }
        String name = "saltasmr-probe-" + UUID.randomUUID().toString().substring(0, 8);
        String password = "Wrong-Pass-" + UUID.randomUUID();

        System.out.println("== 真实网络：错误凭据登录 ==");
        AsmrTestSupport.info("API: " + AsmrApi.DEFAULT_BASE_URL);
        AsmrTestSupport.info("用户名: " + name + "（随机，不存在）");
        AsmrTestSupport.info("密码: 随机故意错误值（不打印）");

        try {
            Throwable thrown = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.login(name, password), "错误凭据抛出 AsmrException");
            if (thrown instanceof AsmrException failure) {
                int status = failure.statusCode();
                AsmrTestSupport.check(status == 401 || status == 403,
                        "错误凭据返回 401/403（实际 " + status + "）");
                AsmrTestSupport.checkEquals(true, isLoginFailureMessage(failure.getMessage()),
                        "异常给出中文可读提示: " + safeText(failure.getMessage()));
                AsmrTestSupport.check(!contains(failure.getMessage(), password), "异常消息不含密码");
                AsmrTestSupport.check(!contains(failure.detail(), password), "异常 detail 不含密码");
                AsmrTestSupport.check(!contains(String.valueOf(failure), password), "异常 toString 不含密码");
                AsmrTestSupport.check(!contains(causeText(failure), password), "异常 cause 文本不含密码");
            }
            AsmrTestSupport.check(!api.hasToken(), "登录失败后客户端没有 token");
            AsmrTestSupport.check(api.getToken() == null, "登录失败后 getToken 为 null");
        } catch (Exception unexpected) {
            AsmrTestSupport.fail("真实网络登录探针失败（请检查网络/代理）", unexpected.toString());
        }

        System.out.println();
        System.out.println("== 空凭据本地拦截 ==");
        try {
            Throwable blank = AsmrTestSupport.checkThrows(AsmrException.class,
                    () -> api.login("  ", "should-not-be-logged"), "空用户名直接抛异常");
            if (blank != null) {
                AsmrTestSupport.checkContains(blank.getMessage(), "不能为空", "空凭据提示可读");
                AsmrTestSupport.check(!contains(String.valueOf(blank), "should-not-be-logged"),
                        "空凭据异常不含密码");
            }
        } catch (Exception impossible) {
            AsmrTestSupport.fail("空凭据本地拦截失败", impossible.toString());
        }

        System.out.println();
        System.out.println("== 未登录 fetchMe 本地拦截 ==");
        try {
            Throwable notLoggedIn = AsmrTestSupport.checkThrows(AsmrException.class,
                    api::fetchMe, "未登录 fetchMe 直接抛异常");
            if (notLoggedIn instanceof AsmrException failure) {
                AsmrTestSupport.checkEquals(401, failure.statusCode(), "未登录状态码 401");
                AsmrTestSupport.checkContains(failure.getMessage(), "尚未登录", "未登录提示可读");
            }
        } catch (Exception impossible) {
            AsmrTestSupport.fail("未登录 fetchMe 本地拦截失败", impossible.toString());
        } finally {
            api.close();
        }
        AsmrTestSupport.finish("AsmrLoginLiveProbe");
    }

    private static boolean isLoginFailureMessage(String message) {
        return message != null && message.contains("登录失败");
    }

    private static boolean contains(String text, String secret) {
        return text != null && secret != null && !secret.isEmpty() && text.contains(secret);
    }

    private static String causeText(Throwable failure) {
        Throwable cause = failure.getCause();
        StringBuilder builder = new StringBuilder();
        while (cause != null) {
            builder.append(cause.getMessage()).append('\n');
            cause = cause.getCause();
        }
        return builder.toString();
    }

    private static String safeText(String text) {
        return text == null ? "null" : text;
    }

    /** 确保控制台输出为 UTF-8（Windows 控制台代码页可能不是 UTF-8）。 */
    static final class FileLogger {
        private FileLogger() {
        }

        static void ensureUtf8() {
            try {
                System.setOut(new java.io.PrintStream(System.out, true, "UTF-8"));
            } catch (java.io.UnsupportedEncodingException ignored) {
                // 保持默认输出。
            }
        }
    }
}
