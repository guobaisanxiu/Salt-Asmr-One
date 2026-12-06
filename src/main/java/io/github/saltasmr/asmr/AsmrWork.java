package io.github.saltasmr.asmr;

import java.util.List;

/**
 * ASMR.ONE 作品（work）的展示快照，不包含凭据。
 *
 * <p>v8 新增 DLsite 侧标识：{@link #sourceId()}（RJ 编号，如 {@code RJ01683351}）、
 * {@link #sourceType()}（如 {@code DLSITE}）、{@link #circleId()}（社团数字 id）与
 * {@link #voiceActors()}（带 UUID 的声优列表）。旧构造器保持兼容（新字段默认空/0）。</p>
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
        List<AsmrVa> voiceActors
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
    }

    /**
     * 兼容旧构造器（v5 及以前 13 参数）：sourceId/sourceType 为空、circleId=0、
     * voiceActors 为空列表。
     */
    public AsmrWork(long id, String title, String circleName, List<String> tags, String coverUrl,
                    String thumbnailUrl, String releaseDate, String createDate, long dlCount,
                    double rateAverage, boolean nsfw, boolean hasSubtitle, List<String> vas) {
        this(id, title, circleName, tags, coverUrl, thumbnailUrl, releaseDate, createDate, dlCount,
                rateAverage, nsfw, hasSubtitle, vas, "", "", 0L, List.of());
    }

    /** 是否带 DLsite 编号（RJ/VJ/BJ）。 */
    public boolean hasSourceId() {
        return !sourceId.isEmpty();
    }
}
