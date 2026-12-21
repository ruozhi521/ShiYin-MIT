package com.example.subtitleplayer

import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

/**
 * 完整命中在前，同档内先歌单后歌曲。只合并连续的同目录歌曲，确保显示顺序与播放队列一致。
 */
class SearchAdapter(
    private val hasLyric: (Song) -> Boolean,
    private val onPlaylistClick: (Int) -> Unit,
    private val onSongClick: (Int) -> Unit,
    /** 2.14：搜索结果里长按弹菜单（删除/收藏/加歌单/封面），与其它歌曲列表一致。 */
    private val onSongLongClick: ((Song) -> Unit)? = null
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private sealed class Item {
        class PlaylistItem(val index: Int) : Item()
        class GroupHeader(val first: Int, val count: Int) : Item()
        class SongItem(val globalIndex: Int) : Item()
    }

    companion object {
        private const val TYPE_PLAYLIST = 0
        private const val TYPE_GROUP_HEADER = 1
        private const val TYPE_SONG = 2
    }

    private var playlists: List<Playlist> = emptyList()
    private var allSongs: List<Song> = emptyList()
    private var exactPlaylistCount = 0
    private var exactSongCount = 0
    private val collapsed = HashSet<Int>()
    private var items: List<Item> = emptyList()
    private var uiSizeSp = 15f

    /**
     * 封面是否「完整显示」（3.0.5）。
     *
     * false（默认）= centerCrop 裁满，保持历史观感；true = fitCenter，整张图缩进容器不裁切，
     * 空出的部分露出 ImageView 的渐变/纯色底。派生自设置里的「封面显示方式」，见 [applyCoverScale]。
     */
    private var coverFullImage = false

    /** 设置变更后下发（3.0.5）。 */
    fun applyCoverFit(fullImage: Boolean) {
        if (coverFullImage == fullImage) return
        coverFullImage = fullImage
        notifyDataSetChanged()
    }


    fun submit(
        pl: List<Playlist>,
        sg: List<Song>,
        exactPlaylists: Int = pl.size,
        exactSongs: Int = sg.size
    ) {
        playlists = pl
        allSongs = sg
        exactPlaylistCount = exactPlaylists
        exactSongCount = exactSongs
        collapsed.clear()
        rebuildItems()
    }

    fun applyUiSize(sizeSp: Int) {
        uiSizeSp = sizeSp.toFloat()
        notifyDataSetChanged()
    }

    private fun rebuildItems() {
        val list = ArrayList<Item>()
        fun addSongs(from: Int, until: Int) {
            var first = from
            while (first < until) {
                val folder = allSongs[first].folder
                var end = first + 1
                while (end < until && allSongs[end].folder == folder) end++
                list.add(Item.GroupHeader(first, end - first))
                if (first !in collapsed) {
                    for (index in first until end) list.add(Item.SongItem(index))
                }
                first = end
            }
        }
        for (i in 0 until exactPlaylistCount) list.add(Item.PlaylistItem(i))
        if (exactPlaylistCount < playlists.size) {
            addSongs(0, exactSongCount)
            for (i in exactPlaylistCount until playlists.size) list.add(Item.PlaylistItem(i))
            addSongs(exactSongCount, allSongs.size)
        } else {
            addSongs(0, allSongs.size)
        }
        items = list
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun getItemViewType(position: Int): Int = when (items[position]) {
        is Item.PlaylistItem -> TYPE_PLAYLIST
        is Item.GroupHeader -> TYPE_GROUP_HEADER
        is Item.SongItem -> TYPE_SONG
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_PLAYLIST -> PlaylistHolder(inflater.inflate(R.layout.item_playlist, parent, false))
            TYPE_GROUP_HEADER -> GroupHeaderHolder(
                inflater.inflate(R.layout.item_search_group, parent, false)
            )
            else -> SongHolder(inflater.inflate(R.layout.item_song, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = items[position]) {
            is Item.PlaylistItem -> {
                val pl = playlists[item.index]
                val h = holder as PlaylistHolder
                applyCoverScale(h.cover, coverFullImage)
                h.cover.setImageResource(R.drawable.ic_folder_tinted)
                h.cover.bindPlaylistCover(pl, CoverLoader.folderCoverOf(pl.name), 120)
                h.name.text = pl.name
                h.name.setTextSize(uiSizeSp)
                h.count.text = holder.itemView.context.getString(R.string.songs_count, pl.songs.size)
                h.itemView.setOnClickListener { onPlaylistClick(item.index) }
            }
            is Item.GroupHeader -> {
                val h = holder as GroupHeaderHolder
                h.name.text = allSongs[item.first].folder
                h.count.text = holder.itemView.context.getString(R.string.songs_count, item.count)
                h.arrow.text = if (item.first in collapsed) "\u25B8" else "\u25BE"
                h.itemView.setOnClickListener {
                    if (!collapsed.add(item.first)) collapsed.remove(item.first)
                    rebuildItems()
                }
            }
            is Item.SongItem -> {
                val song = allSongs[item.globalIndex]
                val h = holder as SongHolder
                applyCoverScale(h.cover, coverFullImage)
                h.index.text = (item.globalIndex + 1).toString()
                h.title.text = songLabel(song, h.itemView.context.getColor(R.color.text_hint))
                h.title.setTextSize(uiSizeSp)
                h.lyricMark.visibility = if (hasLyric(song)) View.VISIBLE else View.GONE
                h.cover.setImageResource(R.drawable.ic_music_tinted)
                h.boundSong = song
                CoverLoader.load(h.itemView.context, song.uri, 64, folder = song.folder, songSize = song.size) { bmp ->
                    if (bmp != null && h.boundSong === song && h.bindingAdapterPosition == position) {
                        h.cover.setImageBitmap(bmp)
                    }
                }
                h.itemView.setOnClickListener { onSongClick(item.globalIndex) }
                // 2.14：长按弹菜单。用全限定名传 song，避免闭包里再取下标
                h.itemView.setOnLongClickListener {
                    onSongLongClick?.invoke(song)
                    onSongLongClick != null
                }
            }
        }
    }

    private fun songLabel(song: Song, detailColor: Int): CharSequence {
        val file = LibrarySearch.fileName(song)
        val detail = listOf(song.artist, file).filter { it.isNotBlank() && it != song.title }
            .joinToString(" · ")
        if (detail.isEmpty()) return song.title
        return SpannableStringBuilder(song.title).apply {
            append('\n')
            val start = length
            append(detail)
            setSpan(RelativeSizeSpan(0.85f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(detailColor), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    class PlaylistHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val cover: ImageView = itemView.findViewById(R.id.imgCover)
        val name: TextView = itemView.findViewById(R.id.txtPlaylistName)
        val count: TextView = itemView.findViewById(R.id.txtPlaylistCount)
    }

    class GroupHeaderHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val name: TextView = itemView.findViewById(R.id.txtGroupName)
        val count: TextView = itemView.findViewById(R.id.txtGroupCount)
        val arrow: TextView = itemView.findViewById(R.id.txtGroupArrow)
    }

    class SongHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        var boundSong: Song? = null
        val index: TextView = itemView.findViewById(R.id.txtSongIndex)
        val title: TextView = itemView.findViewById<TextView>(R.id.txtSongTitle).apply { maxLines = 3 }
        val lyricMark: TextView = itemView.findViewById(R.id.txtHasLyric)
        val cover: ImageView = itemView.findViewById(R.id.imgCover)
    }
}
