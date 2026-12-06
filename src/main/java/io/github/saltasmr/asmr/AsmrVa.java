package io.github.saltasmr.asmr;

/**
 * 声优（voice actor / VA）标识（v8）。
 *
 * <p>ASMR.ONE 的 {@code vas} 数组元素形如
 * {@code {"id":"2072e5eb-e1e1-5fbc-8af5-d118ef8c1d20","name":"雲八はち"}}——
 * <b>id 是 UUID 字符串</b>，不是数字；缺失 id 时为空串。按声优浏览作品可用
 * {@link AsmrApi#vaWorks(String, int, int)}（UUID 走 {@code /vas/{uuid}/works}）。</p>
 *
 * @param id   UUID 字符串（可为空串）
 * @param name 显示名（翻译名可能随响应变化）
 */
public record AsmrVa(String id, String name) {

    public AsmrVa {
        id = id == null ? "" : id.trim();
        name = name == null ? "" : name;
    }

    /** 是否可用于按 id 浏览（UUID 形态）。 */
    public boolean hasId() {
        return !id.isEmpty();
    }

    public boolean isValid() {
        return !name.isBlank();
    }
}
