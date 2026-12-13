package com.example.subtitleplayer

internal object LibrarySearch {
    class Results(
        val playlists: List<Playlist>,
        val songs: List<Song>,
        val exactPlaylists: Int,
        val exactSongs: Int
    )

    /** 分两档收集，档内保持原顺序。同一首歌的多个字段命中也只收一次。 */
    fun find(library: MusicLibrary, query: String): Results {
        val key = query.trim()
        if (key.isEmpty()) return Results(emptyList(), emptyList(), 0, 0)

        val playlists = ArrayList<Playlist>()
        val otherPlaylists = ArrayList<Playlist>()
        for (playlist in library.playlists) {
            when {
                playlist.name.equals(key, ignoreCase = true) -> playlists.add(playlist)
                playlist.name.contains(key, ignoreCase = true) -> otherPlaylists.add(playlist)
            }
        }

        val songs = ArrayList<Song>()
        val otherSongs = ArrayList<Song>()
        val withExtension = '.' in key
        for (song in library.allSongs) {
            // 常用查询直接读扫描结果。仅旧缓存或含扩展名的查询需要解析 URI。
            val file = if (withExtension || song.fileStem.isBlank()) fileName(song) else ""
            val stem = song.fileStem.ifBlank { file.substringBeforeLast('.') }
            when {
                song.title.equals(key, true) || stem.equals(key, true) ||
                    song.artist.equals(key, true) || file.equals(key, true) -> songs.add(song)
                song.title.contains(key, true) || stem.contains(key, true) ||
                    song.artist.contains(key, true) || file.contains(key, true) -> otherSongs.add(song)
            }
        }
        val exactPlaylists = playlists.size
        val exactSongs = songs.size
        playlists.addAll(otherPlaylists)
        songs.addAll(otherSongs)
        return Results(playlists, songs, exactPlaylists, exactSongs)
    }

    // lastPathSegment 已解码，不能再次解码文件名里的加号和百分号。
    fun fileName(song: Song): String {
        val leaf = song.uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':').orEmpty()
        return if (song.fileStem.isBlank() || leaf.substringBeforeLast('.').equals(song.fileStem, true)) {
            leaf
        } else {
            // 部分文档提供方只给不透明的文档编号。
            song.fileStem
        }
    }
}
