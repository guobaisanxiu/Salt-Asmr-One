package io.github.saltasmr.test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import io.github.saltasmr.asmr.AsmrJson;

/**
 * 离线 JSON 解析契约测试：向量覆盖语法的"必须接受"与"必须拒绝"两部分，以及
 * 深度 / 节点数 / 字符串长度 / 字节数四类资源上限。
 *
 * <p>运行：{@code java -cp "build\test-classes;build\classes" io.github.saltasmr.test.AsmrJsonContractTest}</p>
 */
public final class AsmrJsonContractTest {

    private AsmrJsonContractTest() {
    }

    public static void main(String[] args) {
        testBasics();
        testStringsAndUnicode();
        testNumbers();
        testWhitespaceAndBom();
        testAccessors();
        testDuplicatesAndScalars();
        testStrictRejections();
        testResourceLimits();
        AsmrTestSupport.finish("AsmrJsonContractTest");
    }

    private static void testBasics() {
        AsmrTestSupport.section("基础结构");
        try {
            Object parsed = AsmrJson.parse("{\"a\":1,\"b\":[true,false,null,\"x\"],\"c\":{}}");
            Map<String, Object> object = AsmrJson.object(parsed);
            AsmrTestSupport.check(object != null, "顶层对象解析为 Map");
            AsmrTestSupport.checkEquals(1L, object.get("a"), "整数解析为 Long");
            List<Object> list = AsmrJson.array(object.get("b"));
            AsmrTestSupport.check(list != null && list.size() == 4, "数组长度 4");
            AsmrTestSupport.checkEquals(Boolean.TRUE, list.get(0), "true → Boolean.TRUE");
            AsmrTestSupport.checkEquals(Boolean.FALSE, list.get(1), "false → Boolean.FALSE");
            AsmrTestSupport.check(list.get(2) == null, "null → null");
            AsmrTestSupport.checkEquals("x", list.get(3), "数组内字符串");
            AsmrTestSupport.check(AsmrJson.object(object.get("c")).isEmpty(), "空对象解析为空 Map");
            AsmrTestSupport.check(AsmrJson.parseArray("[]".getBytes(StandardCharsets.UTF_8)).isEmpty(), "空数组");
        } catch (IOException e) {
            AsmrTestSupport.fail("基础结构解析意外失败", e.toString());
        }
    }

    private static void testStringsAndUnicode() {
        AsmrTestSupport.section("字符串与转义");
        String json = "\"a\\\"b\\\\c\\/d\\b\\f\\n\\r\\t\\u4e2d\\ud83d\\ude00\"";
        String expected = "a\"b\\c/d\b\f\n\r\t\u4e2d\uD83D\uDE00";
        try {
            AsmrTestSupport.checkEquals(expected, AsmrJson.parse(json), "全部 JSON 转义正确解码");
        } catch (IOException e) {
            AsmrTestSupport.fail("转义字符串解析失败", e.toString());
        }
        try {
            Map<String, Object> object = AsmrJson.parseObject(
                    "{\"title\":\"简体中文 · 耳语 · テスト\",\"emoji\":\"\uD83C\uDFA7\"}"
                            .getBytes(StandardCharsets.UTF_8));
            AsmrTestSupport.checkEquals("简体中文 · 耳语 · テスト", object.get("title"), "UTF-8 原文（未转义）正确解码");
            AsmrTestSupport.checkEquals("\uD83C\uDFA7", object.get("emoji"), "UTF-8 代理对字符正确解码");
        } catch (IOException e) {
            AsmrTestSupport.fail("UTF-8 原文解析失败", e.toString());
        }
        try {
            String lone = (String) AsmrJson.parse("\"\\ud83d\"");
            AsmrTestSupport.checkEquals(1, lone.length(), "孤立 \\u 代理项可解析为单个 char");
        } catch (IOException e) {
            AsmrTestSupport.fail("孤立代理项解析失败", e.toString());
        }
        try {
            AsmrTestSupport.checkEquals("", AsmrJson.parse("\"\""), "空字符串");
            String longText = "x".repeat(4096);
            AsmrTestSupport.checkEquals(longText, AsmrJson.parse("\"" + longText + "\""), "4096 字符字符串");
        } catch (IOException e) {
            AsmrTestSupport.fail("字符串长度向量失败", e.toString());
        }
    }

    private static void testNumbers() {
        AsmrTestSupport.section("数字");
        try {
            List<Object> numbers = AsmrJson.parseArray(
                    "[0,-0,42,-17,9223372036854775807,-9223372036854775808,3.14,1e3,-2.5E-2,1.0]"
                            .getBytes(StandardCharsets.UTF_8));
            AsmrTestSupport.checkEquals(0L, numbers.get(0), "0");
            AsmrTestSupport.checkEquals(0L, numbers.get(1), "-0");
            AsmrTestSupport.checkEquals(42L, numbers.get(2), "42");
            AsmrTestSupport.checkEquals(-17L, numbers.get(3), "-17");
            AsmrTestSupport.checkEquals(Long.MAX_VALUE, numbers.get(4), "Long.MAX_VALUE");
            AsmrTestSupport.checkEquals(Long.MIN_VALUE, numbers.get(5), "Long.MIN_VALUE");
            AsmrTestSupport.checkEquals(3.14d, numbers.get(6), "3.14 为 Double");
            AsmrTestSupport.checkEquals(1000.0d, numbers.get(7), "1e3 → Double 1000.0");
            AsmrTestSupport.checkEquals(-0.025d, numbers.get(8), "-2.5E-2");
            AsmrTestSupport.check(numbers.get(6) instanceof Double, "含小数的数字类型为 Double");
            AsmrTestSupport.checkEquals(1.0d, numbers.get(9), "1.0 保留为 Double");
        } catch (IOException e) {
            AsmrTestSupport.fail("数字向量解析失败", e.toString());
        }
        try {
            Object overflow = AsmrJson.parse("9223372036854775808");
            AsmrTestSupport.check(overflow instanceof Double, "超出 long 的整数降级为 Double");
        } catch (IOException e) {
            AsmrTestSupport.fail("long 溢出向量失败", e.toString());
        }
    }

    private static void testWhitespaceAndBom() {
        AsmrTestSupport.section("空白与 BOM");
        try {
            Object parsed = AsmrJson.parse(" \t\r\n { \n \"a\" \t : \r 1 } \n ");
            AsmrTestSupport.checkEquals(1L, AsmrJson.object(parsed).get("a"), "四种 JSON 空白可接受");
        } catch (IOException e) {
            AsmrTestSupport.fail("空白向量失败", e.toString());
        }
        byte[] withBom = new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF,
                '{', '"', 'k', '"', ':', '1', '}'};
        try {
            Object parsed = AsmrJson.parse(withBom);
            AsmrTestSupport.checkEquals(1L, AsmrJson.object(parsed).get("k"), "UTF-8 BOM 被忽略");
        } catch (IOException e) {
            AsmrTestSupport.fail("UTF-8 BOM 向量失败", e.toString());
        }
    }

    private static void testAccessors() {
        AsmrTestSupport.section("类型访问器");
        try {
            Map<String, Object> object = AsmrJson.parseObject(
                    "{\"n\":5,\"d\":2.5,\"s\":\"x\",\"b\":true,\"arr\":[1],\"o\":{\"z\":1},\"nil\":null}"
                            .getBytes(StandardCharsets.UTF_8));
            AsmrTestSupport.checkEquals(5L, AsmrJson.longValue(object.get("n"), -1), "longValue(Number)");
            AsmrTestSupport.checkEquals(2, AsmrJson.intValue(object.get("d"), -1), "intValue(Double) 截断");
            AsmrTestSupport.checkEquals(2.5d, AsmrJson.doubleValue(object.get("d"), 0d), "doubleValue");
            AsmrTestSupport.checkEquals("x", AsmrJson.string(object.get("s")), "string");
            AsmrTestSupport.check(AsmrJson.booleanValue(object.get("b"), false), "booleanValue(Boolean)");
            AsmrTestSupport.check(AsmrJson.booleanValue(1L, false), "booleanValue(1) → true");
            AsmrTestSupport.check(!AsmrJson.booleanValue("0", true), "booleanValue(\"0\") → false");
            AsmrTestSupport.checkEquals(1, AsmrJson.array(object.get("arr")).size(), "array");
            AsmrTestSupport.checkEquals(1L, AsmrJson.object(object.get("o")).get("z"), "object");
            AsmrTestSupport.check(AsmrJson.object(object.get("nil")) == null, "object(null) 返回 null");
            AsmrTestSupport.check(AsmrJson.array("x") == null, "array(非数组) 返回 null");
            AsmrTestSupport.checkEquals("x", AsmrJson.firstString(object, "missing", "s"), "firstString 取第一个非空");
            AsmrTestSupport.checkEquals(5L, AsmrJson.longValue("5", -1), "longValue(字符串数字)");
            AsmrTestSupport.checkEquals(-9L, AsmrJson.longValue("not-a-number", -9L), "longValue 非法字符串回退");
        } catch (IOException e) {
            AsmrTestSupport.fail("访问器向量失败", e.toString());
        }
    }

    private static void testDuplicatesAndScalars() {
        AsmrTestSupport.section("重复键与顶层标量");
        try {
            Map<String, Object> object = AsmrJson.parseObject("{\"a\":1,\"a\":2}".getBytes(StandardCharsets.UTF_8));
            AsmrTestSupport.checkEquals(2L, object.get("a"), "重复键后者覆盖");
            AsmrTestSupport.checkEquals(42L, AsmrJson.parse("42"), "顶层标量 42");
            AsmrTestSupport.checkEquals("x", AsmrJson.parse("\"x\""), "顶层字符串");
            AsmrTestSupport.check(AsmrJson.parse("null") == null, "顶层 null");
        } catch (IOException e) {
            AsmrTestSupport.fail("重复键 / 顶层标量向量失败", e.toString());
        }
    }

    private static void testStrictRejections() {
        AsmrTestSupport.section("必须拒绝的输入");
        String[] invalid = {
                "",
                "   ",
                "{",
                "}",
                "{\"a\":}",
                "{\"a\" 1}",
                "{\"a\":1,}",
                "{\"a\":1} trailing",
                "[1,2",
                "[1,2,]",
                "[1 2]",
                "\"abc",
                "\"a\nb\"",
                "\"a\tb\"",
                "{\"a\":01}",
                "{\"a\":+1}",
                "{\"a\":1.}",
                "{\"a\":.5}",
                "{\"a\":-}",
                "{\"a\":tru}",
                "{\"a\":NaN}",
                "{\"a\":Infinity}",
                "\"\\q\"",
                "\"\\u12g4\"",
                "\"\\u12\"",
                "'single'",
                "{\"a\"  :  }",
                "["
        };
        for (String text : invalid) {
            String label = text.length() > 40 ? text.substring(0, 40) + "..." : text;
            AsmrTestSupport.checkThrows(IOException.class, () -> AsmrJson.parse(text), "拒绝输入: " + label);
        }
        // 非法 UTF-8 字节
        byte[] invalidUtf8 = {'"', (byte) 0xC3, '(', '"'};
        AsmrTestSupport.checkThrows(IOException.class, () -> AsmrJson.parse(invalidUtf8), "拒绝非法 UTF-8 字节");
        AsmrTestSupport.checkThrows(IOException.class, () -> AsmrJson.parse((String) null), "拒绝 null 文本");
        AsmrTestSupport.checkThrows(IOException.class, () -> AsmrJson.parse((byte[]) null), "拒绝 null 字节");
    }

    private static void testResourceLimits() {
        AsmrTestSupport.section("资源上限");
        try {
            AsmrJson.Limits tinyBytes = new AsmrJson.Limits(16, 8, 32, 64);
            AsmrTestSupport.checkThrows(IOException.class,
                    () -> AsmrJson.parse("[1,2,3,4,5,6,7,8,9,10]", tinyBytes), "超出 maxBytes 的文本被拒绝");
            AsmrTestSupport.checkThrows(IOException.class,
                    () -> AsmrJson.parse(("[" + "1".repeat(20) + "]").getBytes(StandardCharsets.UTF_8), tinyBytes),
                    "超出 maxBytes 的字节被拒绝");

            AsmrJson.Limits depth2 = new AsmrJson.Limits(4096, 2, 100, 100);
            AsmrTestSupport.checkEquals(1L, access(AsmrJson.parse("[[1]]", depth2)), "2 层嵌套在 maxDepth=2 内可解析");
            AsmrTestSupport.checkThrows(IOException.class,
                    () -> AsmrJson.parse("[[[1]]]", depth2), "超过 maxDepth 的嵌套被拒绝");

            AsmrJson.Limits nodes3 = new AsmrJson.Limits(4096, 8, 3, 100);
            AsmrTestSupport.checkEquals(2, AsmrJson.array(AsmrJson.parse("[1,2]", nodes3)).size(),
                    "3 个节点（数组 + 2 元素）在 maxNodes=3 内可解析");
            AsmrTestSupport.checkThrows(IOException.class,
                    () -> AsmrJson.parse("[1,2,3]", nodes3), "超过 maxNodes 的数组被拒绝");

            AsmrJson.Limits string3 = new AsmrJson.Limits(4096, 8, 100, 3);
            AsmrTestSupport.checkEquals("abc", AsmrJson.parse("\"abc\"", string3), "3 字符串在 maxStringLength=3 内");
            AsmrTestSupport.checkThrows(IOException.class,
                    () -> AsmrJson.parse("\"abcd\"", string3), "超过 maxStringLength 的字符串被拒绝");

            String deep = "[".repeat(100) + "1" + "]".repeat(100);
            AsmrTestSupport.checkThrows(IOException.class,
                    () -> AsmrJson.parse(deep), "默认上限下 100 层嵌套被拒绝（不栈溢出）");

            AsmrTestSupport.checkThrows(IllegalArgumentException.class,
                    () -> new AsmrJson.Limits(0, 1, 1, 1), "非法 Limits 被拒绝");
        } catch (IOException e) {
            AsmrTestSupport.fail("资源上限向量失败", e.toString());
        }
    }

    private static Object access(Object value) {
        List<Object> outer = AsmrJson.array(value);
        List<Object> inner = AsmrJson.array(outer.get(0));
        return inner.get(0);
    }
}
