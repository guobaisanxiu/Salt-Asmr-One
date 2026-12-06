package io.github.saltasmr.asmr;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 最小 JSON 解析器（无第三方依赖，只用 {@code java.base}）。
 *
 * <p>对外只暴露"解析成 Java 基础类型"的能力：对象 → {@code Map<String,Object>}，
 * 数组 → {@code List<Object>}，字符串 → {@code String}，整数（无小数 / 指数）→
 * {@code Long}，其它数字 → {@code Double}，布尔 → {@code Boolean}，{@code null} → {@code null}。
 * 解析严格遵循 RFC 8259 的核心语法：拒绝尾随内容、未转义控制字符、前导零、非法数字与
 * 非法转义。</p>
 *
 * <p>为防御异常 / 恶意响应，解析前必须显式给出一组 {@link Limits}：最大字节数、最大嵌套
 * 层数、最大节点数与单字符串最大长度。默认上限见 {@link #DEFAULT_LIMITS}，任何一项超限
 * 都会抛 {@link IOException}，而不是把问题留到上层（例如超大 tracks 树把堆撑爆）。</p>
 */
public final class AsmrJson {

    /**
     * 解析上限。
     *
     * @param maxBytes        输入字节数上限（对 {@code String} 输入按字符数近似）
     * @param maxDepth        容器最大嵌套层数（顶层值算第 0 层）
     * @param maxNodes        值节点总数上限（不含对象键）
     * @param maxStringLength 单个字符串解码后的最大长度（字符数）
     */
    public record Limits(int maxBytes, int maxDepth, int maxNodes, int maxStringLength) {
        public Limits {
            if (maxBytes <= 0) throw new IllegalArgumentException("maxBytes 必须为正");
            if (maxDepth <= 0) throw new IllegalArgumentException("maxDepth 必须为正");
            if (maxNodes <= 0) throw new IllegalArgumentException("maxNodes 必须为正");
            if (maxStringLength <= 0) throw new IllegalArgumentException("maxStringLength 必须为正");
        }
    }

    /** 默认上限：8 MiB、32 层、20 万节点、单个字符串 100 万字符。 */
    public static final Limits DEFAULT_LIMITS = new Limits(8 * 1024 * 1024, 32, 200_000, 1_000_000);

    private AsmrJson() {
    }

    /** 用默认上限解析文本。 */
    public static Object parse(String text) throws IOException {
        return parse(text, DEFAULT_LIMITS);
    }

    /** 解析文本。 */
    public static Object parse(String text, Limits limits) throws IOException {
        if (text == null) throw new IOException("JSON 文本为 null");
        if (text.length() > limits.maxBytes()) {
            throw new IOException("JSON 文本过大: " + text.length() + " 字符，上限 " + limits.maxBytes());
        }
        String source = text.startsWith("\uFEFF") ? text.substring(1) : text;
        return new Parser(source, limits).parseDocument();
    }

    /** 用默认上限解析 UTF-8 字节。 */
    public static Object parse(byte[] bytes) throws IOException {
        return parse(bytes, DEFAULT_LIMITS);
    }

    /** 解析 UTF-8 字节（拒绝非法 UTF-8，兼容 UTF-8 BOM）。 */
    public static Object parse(byte[] bytes, Limits limits) throws IOException {
        if (bytes == null) throw new IOException("JSON 字节为 null");
        if (bytes.length > limits.maxBytes()) {
            throw new IOException("JSON 响应过大: " + bytes.length + " 字节，上限 " + limits.maxBytes());
        }
        return parse(decodeUtf8(bytes), limits);
    }

    /** 解析并要求顶层是 JSON 对象。 */
    public static Map<String, Object> parseObject(byte[] bytes) throws IOException {
        Map<String, Object> object = object(parse(bytes));
        if (object == null) throw new IOException("JSON 顶层不是对象");
        return object;
    }

    /** 解析并要求顶层是 JSON 数组。 */
    public static List<Object> parseArray(byte[] bytes) throws IOException {
        List<Object> array = array(parse(bytes));
        if (array == null) throw new IOException("JSON 顶层不是数组");
        return array;
    }

    /**
     * 把 {@link #parse} 结果当对象读取；不是对象时返回 {@code null}。
     *
     * <p>解析器保证对象键都是 {@code String}，因此这里的强转是安全的。</p>
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> object(Object value) {
        return value instanceof Map<?, ?> ? (Map<String, Object>) value : null;
    }

    /** 把解析结果当数组读取；不是数组时返回 {@code null}。 */
    @SuppressWarnings("unchecked")
    public static List<Object> array(Object value) {
        return value instanceof List<?> ? (List<Object>) value : null;
    }

    /** 把解析结果当字符串读取；不是字符串时返回 {@code null}。 */
    public static String string(Object value) {
        return value instanceof String s ? s : null;
    }

    /** 读 long：Number 直接取；字符串容忍十进制；其它返回默认值。 */
    public static long longValue(Object value, long fallback) {
        if (value instanceof Number number) return number.longValue();
        if (value instanceof String s) {
            String t = s.trim();
            if (!t.isEmpty()) {
                try {
                    return Long.parseLong(t);
                } catch (NumberFormatException ignored) {
                    try {
                        return (long) Double.parseDouble(t);
                    } catch (NumberFormatException alsoIgnored) {
                        return fallback;
                    }
                }
            }
        }
        return fallback;
    }

    /** 读 int，语义同 {@link #longValue(Object, long)}。 */
    public static int intValue(Object value, int fallback) {
        long parsed = longValue(value, fallback);
        if (parsed > Integer.MAX_VALUE) return Integer.MAX_VALUE;
        if (parsed < Integer.MIN_VALUE) return Integer.MIN_VALUE;
        return (int) parsed;
    }

    /** 读 double，语义同 {@link #longValue(Object, long)}。 */
    public static double doubleValue(Object value, double fallback) {
        if (value instanceof Number number) return number.doubleValue();
        if (value instanceof String s) {
            String t = s.trim();
            if (!t.isEmpty()) {
                try {
                    return Double.parseDouble(t);
                } catch (NumberFormatException ignored) {
                    return fallback;
                }
            }
        }
        return fallback;
    }

    /** 读 boolean；容忍 0/1 与 "true"/"1" 文本。 */
    public static boolean booleanValue(Object value, boolean fallback) {
        if (value instanceof Boolean b) return b;
        if (value instanceof Number number) return number.doubleValue() != 0d;
        if (value instanceof String s) {
            String t = s.trim();
            if ("true".equalsIgnoreCase(t) || "1".equals(t)) return true;
            if ("false".equalsIgnoreCase(t) || "0".equals(t)) return false;
        }
        return fallback;
    }

    /** 依次尝试多个键，返回第一个非空字符串值；都没有时返回 {@code null}。 */
    public static String firstString(Map<String, Object> object, String... keys) {
        if (object == null) return null;
        for (String key : keys) {
            Object value = object.get(key);
            if (value instanceof String s && !s.isEmpty()) return s;
            if (value != null && !(value instanceof String)) {
                String text = String.valueOf(value);
                if (!text.isEmpty() && !"null".equals(text)) return text;
            }
        }
        return null;
    }

    private static String decodeUtf8(byte[] bytes) throws IOException {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new IOException("JSON 不是合法 UTF-8", e);
        }
    }

    private static final class Parser {
        private final String source;
        private final int length;
        private final Limits limits;
        private int position;
        private int nodes;

        Parser(String source, Limits limits) {
            this.source = source;
            this.length = source.length();
            this.limits = limits;
        }

        Object parseDocument() throws IOException {
            skipWhitespace();
            if (position >= length) throw error("输入为空");
            Object value = parseValue(0);
            skipWhitespace();
            if (position != length) throw error("值之后存在多余内容");
            return value;
        }

        private Object parseValue(int depth) throws IOException {
            if (++nodes > limits.maxNodes()) {
                throw error("节点数超过上限 " + limits.maxNodes());
            }
            if (depth > limits.maxDepth()) {
                throw error("嵌套层数超过上限 " + limits.maxDepth());
            }
            skipWhitespace();
            if (position >= length) throw error("值意外结束");
            char c = source.charAt(position);
            return switch (c) {
                case '{' -> parseObject(depth);
                case '[' -> parseArray(depth);
                case '"' -> parseString();
                case 't' -> {
                    expectLiteral("true");
                    yield Boolean.TRUE;
                }
                case 'f' -> {
                    expectLiteral("false");
                    yield Boolean.FALSE;
                }
                case 'n' -> {
                    expectLiteral("null");
                    yield null;
                }
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) yield parseNumber();
                    throw error("非法字符 '" + printable(c) + "'");
                }
            };
        }

        private Map<String, Object> parseObject(int depth) throws IOException {
            position++; // '{'
            Map<String, Object> object = new LinkedHashMap<>();
            skipWhitespace();
            if (position < length && source.charAt(position) == '}') {
                position++;
                return object;
            }
            while (true) {
                skipWhitespace();
                if (position >= length || source.charAt(position) != '"') throw error("对象键必须是字符串");
                String key = parseString();
                skipWhitespace();
                if (position >= length || source.charAt(position) != ':') throw error("对象键后缺少冒号");
                position++;
                Object value = parseValue(depth + 1);
                object.put(key, value); // 重复键按标准语义"后者覆盖前者"
                skipWhitespace();
                if (position >= length) throw error("对象未闭合");
                char c = source.charAt(position++);
                if (c == '}') return object;
                if (c != ',') throw error("对象成员之间缺少逗号");
            }
        }

        private List<Object> parseArray(int depth) throws IOException {
            position++; // '['
            List<Object> array = new ArrayList<>();
            skipWhitespace();
            if (position < length && source.charAt(position) == ']') {
                position++;
                return array;
            }
            while (true) {
                array.add(parseValue(depth + 1));
                skipWhitespace();
                if (position >= length) throw error("数组未闭合");
                char c = source.charAt(position++);
                if (c == ']') return array;
                if (c != ',') throw error("数组元素之间缺少逗号");
            }
        }

        private String parseString() throws IOException {
            position++; // 开引号
            StringBuilder builder = new StringBuilder();
            while (true) {
                if (position >= length) throw error("字符串未闭合");
                char c = source.charAt(position++);
                if (c == '"') return builder.toString();
                if (c < 0x20) throw error("字符串包含未转义控制字符 U+" + hexTag(c));
                if (c == '\\') {
                    if (position >= length) throw error("转义序列不完整");
                    char escape = source.charAt(position++);
                    switch (escape) {
                        case '"' -> builder.append('"');
                        case '\\' -> builder.append('\\');
                        case '/' -> builder.append('/');
                        case 'b' -> builder.append('\b');
                        case 'f' -> builder.append('\f');
                        case 'n' -> builder.append('\n');
                        case 'r' -> builder.append('\r');
                        case 't' -> builder.append('\t');
                        case 'u' -> builder.append((char) parseHex4());
                        default -> throw error("非法转义 '\\" + printable(escape) + "'");
                    }
                } else {
                    builder.append(c);
                }
                if (builder.length() > limits.maxStringLength()) {
                    throw error("字符串长度超过上限 " + limits.maxStringLength());
                }
            }
        }

        private int parseHex4() throws IOException {
            if (position + 4 > length) throw error("\\u 转义不完整");
            int value = 0;
            for (int i = 0; i < 4; i++) {
                char c = source.charAt(position++);
                int digit;
                if (c >= '0' && c <= '9') {
                    digit = c - '0';
                } else if (c >= 'a' && c <= 'f') {
                    digit = c - 'a' + 10;
                } else if (c >= 'A' && c <= 'F') {
                    digit = c - 'A' + 10;
                } else {
                    throw error("\\u 转义包含非十六进制字符");
                }
                value = (value << 4) | digit;
            }
            return value;
        }

        private Object parseNumber() throws IOException {
            int start = position;
            boolean floating = false;
            if (source.charAt(position) == '-') position++;
            if (position >= length) throw error("数字不完整");
            char first = source.charAt(position);
            if (first == '0') {
                position++;
                if (position < length && isDigit(source.charAt(position))) throw error("数字存在前导零");
            } else if (first >= '1' && first <= '9') {
                while (position < length && isDigit(source.charAt(position))) position++;
            } else {
                throw error("非法数字起始字符");
            }
            if (position < length && source.charAt(position) == '.') {
                floating = true;
                position++;
                if (position >= length || !isDigit(source.charAt(position))) throw error("小数部分缺失");
                while (position < length && isDigit(source.charAt(position))) position++;
            }
            if (position < length && (source.charAt(position) == 'e' || source.charAt(position) == 'E')) {
                floating = true;
                position++;
                if (position < length && (source.charAt(position) == '+' || source.charAt(position) == '-')) position++;
                if (position >= length || !isDigit(source.charAt(position))) throw error("指数部分缺失");
                while (position < length && isDigit(source.charAt(position))) position++;
            }
            String token = source.substring(start, position);
            if (!floating) {
                try {
                    return Long.parseLong(token);
                } catch (NumberFormatException overflow) {
                    return Double.parseDouble(token);
                }
            }
            double value = Double.parseDouble(token);
            if (!Double.isFinite(value)) throw error("数字超出可表示范围");
            return value;
        }

        private void expectLiteral(String literal) throws IOException {
            if (!source.startsWith(literal, position)) throw error("非法字面量");
            position += literal.length();
        }

        private void skipWhitespace() {
            while (position < length) {
                char c = source.charAt(position);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    position++;
                } else {
                    break;
                }
            }
        }

        private IOException error(String message) {
            return new IOException("JSON 解析失败（偏移 " + position + "）: " + message);
        }

        private static boolean isDigit(char c) {
            return c >= '0' && c <= '9';
        }

        private static String printable(char c) {
            return c < 0x20 || c > 0x7e ? "U+" + hexTag(c) : String.valueOf(c);
        }

        private static String hexTag(char c) {
            String hex = Integer.toHexString(c).toUpperCase(java.util.Locale.ROOT);
            return "0000".substring(Math.min(4, hex.length())) + hex;
        }
    }
}
