package io.github.saltasmr.asmr;

import java.util.List;
import java.util.Locale;

/**
 * 搜索筛选条件（对应 ASMR.ONE 网页搜索的排序 / 方向 / 仅字幕）。
 *
 * <p>实测（2026-12-06，匿名）：{@code GET /search/{keyword}} 接受</p>
 * <ul>
 *   <li>{@code order} = {@code create_date}（入库时间）、{@code release}（发售日）、
 *       {@code dl_count}（下载量）、{@code rate_average_2dp}（评分）；</li>
 *   <li>{@code sort} = {@code asc} / {@code desc}；</li>
 *   <li>{@code subtitle} = {@code 0} / {@code 1}（1 表示只看带字幕作品，实测可缩小结果集）。</li>
 * </ul>
 * <p>其它 order/sort 值服务端返回 400，因此这里做白名单校验：空白字段使用默认值
 * （{@code create_date} / {@code desc}），非法值抛 {@link IllegalArgumentException}。</p>
 *
 * @param order        排序字段，白名单见 {@link #ORDERS}
 * @param sort         排序方向，白名单见 {@link #SORTS}
 * @param subtitleOnly 是否只看带字幕作品（映射为服务端 {@code subtitle=1}）
 */
public record SearchFilter(String order, String sort, boolean subtitleOnly) {

    /** 服务端接受的 order 白名单。 */
    public static final List<String> ORDERS =
            List.of("create_date", "release", "dl_count", "rate_average_2dp");

    /** 服务端接受的 sort 白名单。 */
    public static final List<String> SORTS = List.of("asc", "desc");

    /** 默认筛选：入库时间倒序、不过滤字幕。 */
    public static final SearchFilter DEFAULT = new SearchFilter(null, null, false);

    public SearchFilter {
        order = normalizeOrder(order);
        sort = normalizeSort(sort);
    }

    /** 仅按“发售日升序”等常见组合创建筛选。 */
    public static SearchFilter of(String order, String sort) {
        return new SearchFilter(order, sort, false);
    }

    private static String normalizeOrder(String value) {
        if (value == null || value.isBlank()) return "create_date";
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (!ORDERS.contains(normalized)) {
            throw new IllegalArgumentException(
                    "不支持的搜索排序字段: " + value + "（允许: " + String.join(", ", ORDERS) + "）");
        }
        return normalized;
    }

    private static String normalizeSort(String value) {
        if (value == null || value.isBlank()) return "desc";
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (!SORTS.contains(normalized)) {
            throw new IllegalArgumentException(
                    "不支持的搜索排序方向: " + value + "（允许: " + String.join(", ", SORTS) + "）");
        }
        return normalized;
    }
}
