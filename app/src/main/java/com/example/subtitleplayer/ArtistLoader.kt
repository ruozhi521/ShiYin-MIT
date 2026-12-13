package com.example.subtitleplayer

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

/** 以传入的曲库快照分组。扫描阶段已经读过标签，歌手页无需再次打开文件。 */
object ArtistLoader {
    private val pool = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    // 主线程按界面隔离。旧快照的排序即使更晚完成，也不能重新显示已隐藏的歌。
    private val revisions = java.util.WeakHashMap<Context, Any>()

    internal fun invalidate(context: Context) {
        revisions[context] = Any()
    }

    fun loadArtists(
        context: Context,
        songs: List<Song>,
        callback: (List<Pair<String, List<Song>>>) -> Unit
    ) {
        val revision = revisions.getOrPut(context) { Any() }
        pool.execute {
            val groups = try {
                groupArtists(songs)
            } catch (_: Exception) {
                emptyList()
            }
            mainHandler.post { if (revisions[context] === revision) callback(groups) }
        }
    }

    internal fun groupArtists(songs: List<Song>): List<Pair<String, List<Song>>> {
        val groups = songs.groupBy {
            if (it.artistFromFolder) "未知歌手" else it.artist.trim().ifEmpty { "未知歌手" }
        }
        return groups.map { (name, list) -> name to NameOrder.sortedByNames(list) { it.title } }
            .let { NameOrder.sortedByNames(it) { p -> p.first } }
    }
}
