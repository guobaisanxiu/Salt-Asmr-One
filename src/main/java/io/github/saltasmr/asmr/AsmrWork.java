package io.github.saltasmr.asmr;

import java.util.List;

/**
 * ASMR.ONE 作品（work）的展示快照，不包含凭据。
 *
 * <p>v8 新增 DLsite 侧标识：{@link #sourceId()}（RJ 编号，如 {@code RJ01683351}）、
 * {@link #sourceType()}（如 {@code DLSITE}）、{@link #circleId()}（社团数字 id）与
 * {@link #voiceActors()}（带 UUID 的声优列表）。旧构造器保持兼容（新字段默认空/0）。</p>
 *
 * <p>v23 新增 {@link #price()}（JSON {@code price}，缺失 -1）与 {@link #ageCategory()}
 * （JSON {@code age_category_string}，缺失空串），同样追加在末尾并保留旧 17 参构造器。</p>
 *
 * <p>v26 新增 {@link #duration()}（JSON {@code duration}，单位秒，缺失 -1），继续追加在末尾，
 * 保留 19 / 17 / 13 参兼容构造器。</p>
 *
 * @param id            作品数字 ID（ASMR.ONE 内部 id，详情/媒体接口用）
 * @param title         作品标题
 * @param circleName    社团 / circle 名
 * @param tags          标签显示名
 * @param coverUrl      主封面地址（api.asmr.one 封面接口）
 * @param thumbnailUrl  缩略封面地址
 * @param releaseDate   发售日期文本
 * @param createDate    入库日期文本
 * @param dlCount       下载 / 收藏计数，原样展示
 * @param rateAverage   平均评分，未知为 0
 * @param nsfw          是否 R18
 * @param hasSubtitle   是否带字幕 / 台本
 * @param vas           声优名（旧字段，保持兼容；与 {@link #voiceActors()} 一一对应）
 * @param sourceId      DLsite 作品编号（RJ/VJ/BJ 等），缺失为空串
 * @param sourceType    来源类型（如 DLSITE），缺失为空串
 * @param circleId      社团数字 id，未知为 0
 * @param voiceActors   带 id 的声优列表（缺失 id 时为空串）
 * @param price         价格（整数，DLsite 点数）；缺失 / 未知为 -1
 * @param ageCategory   年龄分级字符串（{@code adult} / {@code general} / {@code r15} 等），缺失为空串
 * @param duration      音频总时长（秒）；缺失 / 未知为 -1
 */
public record AsmrWork(
        long id,
        String title,
        String circleName,
        List<String> tags,
        String coverUrl,
        String thumbnailUrl,
        String releaseDate,
        String createDate,
        long dlCount,
        double rateAverage,
        boolean nsfw,
        boolean hasSubtitle,
        List<String> vas,
        String sourceId,
        String sourceType,
        long circleId,
        List<AsmrVa> voiceActors,
        long price,
        String ageCategory,
        long duration
) {
    public AsmrWork {
        title = title == null ? "" : title;
        circleName = circleName == null ? "" : circleName;
        tags = tags == null ? List.of() : List.copyOf(tags);
        coverUrl = coverUrl == null ? "" : coverUrl;
        thumbnailUrl = thumbnailUrl == null ? "" : thumbnailUrl;
        releaseDate = releaseDate == null ? "" : releaseDate;
        createDate = createDate == null ? "" : createDate;
        vas = vas == null ? List.of() : List.copyOf(vas);
        sourceId = sourceId == null ? "" : sourceId.trim();
        sourceType = sourceType == null ? "" : sourceType.trim();
        circleId = Math.max(0L, circleId);
        voiceActors = voiceActors == null ? List.of() : List.copyOf(voiceActors);
        price = price < 0L ? -1L : price;
        ageCategory = ageCategory == null ? "" : ageCategory.trim();
        duration = duration < 0L ? -1L : duration;
    }

    /**
     * 兼容旧构造器（v23 的 19 参数）：duration=-1（未知）。
     */
    public AsmrWork(long id, String title, String circleName, List<String> tags, String coverUrl,
                    String thumbnailUrl, String releaseDate, String createDate, long dlCount,
                    double rateAverage, boolean nsfw, boolean hasSubtitle, List<String> vas,
                    String sourceId, String sourceType, long circleId, List<AsmrVa> voiceActors,
                    long price, String ageCategory) {
        this(id, title, circleName, tags, coverUrl, thumbnailUrl, releaseDate, createDate, dlCount,
                rateAverage, nsfw, hasSubtitle, vas, sourceId, sourceType, circleId, voiceActors,
                price, ageCategory, -1L);
    }

    /**
     * 兼容旧构造器（v8/v22 的 17 参数）：price=-1（未知）、ageCategory=""、duration=-1。
     */
    public AsmrWork(long id, String title, String circleName, List<String> tags, String coverUrl,
                    String thumbnailUrl, String releaseDate, String createDate, long dlCount,
                    double rateAverage, boolean nsfw, boolean hasSubtitle, List<String> vas,
                    String sourceId, String sourceType, long circleId, List<AsmrVa> voiceActors) {
        this(id, title, circleName, tags, coverUrl, thumbnailUrl, releaseDate, createDate, dlCount,
                rateAverage, nsfw, hasSubtitle, vas, sourceId, sourceType, circleId, voiceActors,
                -1L, "", -1L);
    }

    /**
     * 兼容旧构造器（v5 及以前 13 参数）：sourceId/sourceType 为空、circleId=0、
     * voiceActors 为空列表、price=-1、ageCategory=""、duration=-1。
     */
    public AsmrWork(long id, String title, String circleName, List<String> tags, String coverUrl,
                    String thumbnailUrl, String releaseDate, String createDate, long dlCount,
                    double rateAverage, boolean nsfw, boolean hasSubtitle, List<String> vas) {
        this(id, title, circleName, tags, coverUrl, thumbnailUrl, releaseDate, createDate, dlCount,
                rateAverage, nsfw, hasSubtitle, vas, "", "", 0L, List.of(), -1L, "", -1L);
    }

    /** 是否带 DLsite 编号（RJ/VJ/BJ）。 */
    public boolean hasSourceId() {
        return !sourceId.isEmpty();
    }
}
