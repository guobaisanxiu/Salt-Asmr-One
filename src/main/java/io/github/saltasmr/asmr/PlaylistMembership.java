package io.github.saltasmr.asmr;

/**
 * 某个作品在“我的歌单”中的成员状态（{@code GET /playlist/get-work-exist-status-in-my-playlists}
 * 的单项）。
 *
 * <p>系统歌单（{@code name} 为 {@code __SYS_PLAYLIST_LIKED} / {@code __SYS_PLAYLIST_MARKED}）
 * 的显示名映射由 UI 负责，这里原样保留服务端 name。</p>
 *
 * @param playlist 歌单元数据
 * @param contains 该作品是否已在此歌单中（服务端 {@code exist} 字段）
 */
public record PlaylistMembership(AsmrPlaylist playlist, boolean contains) {

    public PlaylistMembership {
        playlist = playlist == null ? new AsmrPlaylist("", "", 0L, "", "", "", "") : playlist;
    }

    /** 语义化别名：该作品是否已属于此歌单。 */
    public boolean exists() {
        return contains;
    }
}
