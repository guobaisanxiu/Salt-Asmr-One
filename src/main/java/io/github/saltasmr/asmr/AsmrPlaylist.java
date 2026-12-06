package io.github.saltasmr.asmr;

/**
 * ASMR.ONE 歌单（playlist）快照，用于“我的歌单”列表。
 *
 * <p>字段取自 {@code GET /playlist/get-playlists} 的实际 JSON（参考 Yuro 的
 * {@code lib/data/models/my_lists/my_playlists/playlist.dart}）：
 * {@code id}、{@code name}、{@code works_count}、{@code mainCoverUrl}、
 * {@code description}、{@code updated_at}、{@code user_name}。</p>
 *
 * <p><b>id 是服务端 UUID 字符串</b>（例如 {@code 550e8400-e29b-41d4-a716-446655440000}），
 * 不是数字；把它原样传给 {@link AsmrApi#playlistWorks(String, int, int)}。</p>
 *
 * @param id           歌单 UUID；缺失时为空串（调用方应过滤掉）
 * @param name         歌单名称
 * @param workCount    歌单内作品数，未知为 0
 * @param mainCoverUrl 歌单主封面地址，可能为空串
 * @param description  描述，可能为空串
 * @param updatedAt    更新时间文本，可能为空串
 * @param userName     歌单所有者名称，可能为空串
 */
public record AsmrPlaylist(
        String id,
        String name,
        long workCount,
        String mainCoverUrl,
        String description,
        String updatedAt,
        String userName
) {
    public AsmrPlaylist {
        id = id == null ? "" : id;
        name = name == null ? "" : name;
        mainCoverUrl = mainCoverUrl == null ? "" : mainCoverUrl;
        description = description == null ? "" : description;
        updatedAt = updatedAt == null ? "" : updatedAt;
        userName = userName == null ? "" : userName;
    }

    /** 是否带有可用的歌单 ID（空 ID 无法查询歌单作品）。 */
    public boolean isValid() {
        return !id.isBlank();
    }
}
