package io.github.saltasmr.asmr;

import java.util.List;

/**
 * 一页列表结果。
 *
 * @param items      当前页条目
 * @param page       当前页码，从 1 开始
 * @param pageSize   服务端分页大小
 * @param totalCount 总条目数，未知为 -1
 */
public record AsmrPage<T>(List<T> items, int page, int pageSize, long totalCount) {
    public AsmrPage {
        items = items == null ? List.of() : List.copyOf(items);
    }

    public boolean hasNext() {
        if (totalCount < 0) return !items.isEmpty();
        return (long) page * Math.max(1, pageSize) < totalCount;
    }
}
