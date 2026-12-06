package io.github.saltasmr.test;

import java.util.ArrayList;
import java.util.List;

/**
 * 极简测试断言工具：项目不允许第三方依赖，测试用 main + 计数 + 退出码表达结果。
 *
 * <p>用法：每个测试类写 {@code public static void main(String[] args)}，结束时调用
 * {@link #finish(String)}；任何断言失败都会让进程以退出码 1 结束，便于脚本逐项核对。</p>
 */
public final class AsmrTestSupport {

    private static int passed;
    private static final List<String> failures = new ArrayList<>();

    private AsmrTestSupport() {
    }

    /** 允许抛异常的测试动作。 */
    public interface ThrowingRunnable {
        void run() throws Exception;
    }

    public static void section(String title) {
        System.out.println();
        System.out.println("== " + title + " ==");
    }

    public static void info(String message) {
        System.out.println("  [INFO] " + message);
    }

    public static boolean check(boolean condition, String what) {
        if (condition) {
            pass(what);
        } else {
            fail(what, "条件为 false");
        }
        return condition;
    }

    public static boolean checkEquals(Object expected, Object actual, String what) {
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        if (ok) {
            pass(what);
        } else {
            fail(what, "期望 " + display(expected) + "，实际 " + display(actual));
        }
        return ok;
    }

    public static boolean checkContains(String actual, String expectedPart, String what) {
        boolean ok = actual != null && expectedPart != null && actual.contains(expectedPart);
        if (ok) {
            pass(what);
        } else {
            fail(what, "期望包含 \"" + expectedPart + "\"，实际 " + display(actual));
        }
        return ok;
    }

    public static boolean checkStartsWith(String actual, String prefix, String what) {
        boolean ok = actual != null && prefix != null && actual.startsWith(prefix);
        if (ok) {
            pass(what);
        } else {
            fail(what, "期望以 \"" + prefix + "\" 开头，实际 " + display(actual));
        }
        return ok;
    }

    /**
     * 断言动作抛出指定类型异常。
     *
     * @return 捕获到的异常，便于继续断言消息；未抛出或类型不符时返回 {@code null}
     */
    public static Throwable checkThrows(Class<? extends Throwable> expected, ThrowingRunnable action, String what) {
        try {
            action.run();
        } catch (Throwable thrown) {
            if (expected.isInstance(thrown)) {
                pass(what + "（" + thrown.getClass().getSimpleName() + ")");
                return thrown;
            }
            fail(what, "期望 " + expected.getSimpleName() + "，实际 " + thrown.getClass().getSimpleName()
                    + ": " + thrown.getMessage());
            return null;
        }
        fail(what, "期望抛出 " + expected.getSimpleName() + "，但没有异常");
        return null;
    }

    public static void fail(String what, String why) {
        String text = what + (why == null ? "" : " -- " + why);
        failures.add(text);
        System.out.println("  [FAIL] " + text);
    }

    public static void pass(String what) {
        passed++;
        System.out.println("  [PASS] " + what);
    }

    public static int passed() {
        return passed;
    }

    public static int failed() {
        return failures.size();
    }

    /** 打印汇总；有失败时以退出码 1 结束进程。 */
    public static void finish(String suite) {
        System.out.println();
        System.out.println("---- " + suite + " 汇总: PASS " + passed + ", FAIL " + failures.size() + " ----");
        if (!failures.isEmpty()) {
            for (String failure : failures) {
                System.out.println(" 失败: " + failure);
            }
            System.out.println("RESULT: FAIL");
            System.exit(1);
        }
        System.out.println("RESULT: ALL PASS");
    }

    private static String display(Object value) {
        if (value == null) return "null";
        String text = String.valueOf(value);
        return text.length() <= 120 ? text : text.substring(0, 120) + "...";
    }
}
