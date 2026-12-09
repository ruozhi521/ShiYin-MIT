package com.example.subtitleplayer

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** LibraryTree 文件夹树构建测试（Robolectric：Song 需 Uri）。 */
@RunWith(RobolectricTestRunner::class)
class LibraryTreeTest {

    /**
     * 3.1：装上拼音源。`NameOrder` 依赖汉字→拼音（生产用 ICU），
     * 而纯 JVM 单测没有 ICU —— 不装的话汉字会退回按 Unicode 码位排，
     * 「周」跑到「安」前面，下面那些拼音序断言就会假失败。
     */
    @org.junit.Before
    fun setUpPinyin() = TestPinyin.install()

    /** 测试间共用同一个 JVM 与 NameOrder 单例，必须卸掉，否则污染其他用例。 */
    @org.junit.After
    fun tearDownPinyin() = TestPinyin.restore()


    private fun song(name: String): Song = Song(
        title = name,
        uri = Uri.parse("content://provider/document/" + name),
        folder = name.substringBeforeLast('.'),
        artist = ""
    )

    private fun playlist(name: String, songNames: List<String>): Playlist =
        Playlist(name, songNames.map { song(it) })

    @Test
    fun `多级路径构建树形层级`() {
        val roots = LibraryTree.build(
            listOf(
                playlist("A/B/周杰伦", listOf("a.mp3")),
                playlist("A/B/林俊杰", listOf("b.mp3")),
                playlist("A/纯音乐", listOf("c.mp3")),
                playlist("根目录", listOf("d.mp3"))
            )
        )
        // 纯目录在前：A、根目录（叶子歌单）
        assertEquals(2, roots.size)
        val dirA = roots[0]
        assertEquals("A", dirA.name)
        assertEquals(2, dirA.children.size)
        assertEquals("B", dirA.children[0].name)
        assertEquals(2, dirA.children[0].children.size)
        // 2.13 起树形目录按中文**拼音**排序（Collator(Locale.CHINA)）：林 lin < 周 zhou。
        // 注意：旧实现用 Kotlin 默认 String 比较（Unicode 码位），
        // 「周」U+5468 < 「林」U+6797，顺序恰好相反——本断言随该变更更新（2.13）。
        assertEquals("林俊杰", dirA.children[0].children[0].name)
        assertEquals("周杰伦", dirA.children[0].children[1].name)
        // 子树歌曲数汇总
        assertEquals(3, dirA.totalSongs)
    }

    @Test
    fun `flatten 按展开状态拍平`() {
        val roots = LibraryTree.build(
            listOf(
                playlist("A/B/周杰伦", listOf("a.mp3")),
                playlist("A/纯音乐", listOf("c.mp3")),
                playlist("根目录", listOf("d.mp3"))
            )
        )
        // 全折叠：只显示顶层 A + 根目录
        val collapsed = LibraryTree.flatten(roots, emptySet())
        assertEquals(2, collapsed.size)

        // 展开 A：A、B、纯音乐、根目录
        val expanded = LibraryTree.flatten(roots, setOf("A"))
        assertEquals(4, expanded.size)

        // 展开 A 与 A/B：全展开
        val all = LibraryTree.flatten(roots, setOf("A", "A/B"))
        assertEquals(5, all.size)
    }

    @Test
    fun `同名歌单路径不合并`() {
        val roots = LibraryTree.build(
            listOf(
                playlist("A/周杰伦", listOf("a.mp3")),
                playlist("B/周杰伦", listOf("b.mp3"))
            )
        )
        assertEquals(2, roots.size)
        assertEquals("A", roots[0].name)
        assertEquals("B", roots[1].name)
    }

    @Test
    fun `目录自身有歌时叶子歌单挂载且可展开`() {
        val roots = LibraryTree.build(
            listOf(
                playlist("A", listOf("a.mp3")),          // A 本身有歌
                playlist("A/B", listOf("b.mp3"))         // A 也有子目录
            )
        )
        assertEquals(1, roots.size)
        val dirA = roots[0]
        assertEquals(true, dirA.isDir)      // 有子目录 → 目录行
        assertEquals(2, dirA.totalSongs)    // 自身 1 + 子 1
        assertEquals(true, dirA.playlist != null) // 自身有歌
    }

    // ---------- 3.0.6：树形跟随排序下拉 ----------
    //
    // 弱志反馈「树形歌单的默认排序、最近播放、名称排序是失效的」——
    // 根因是 build() 结尾**无条件**按名称重排（2.13 的旧设计），
    // 无论下拉选什么都被覆盖。以下用例钉住四种模式的差异。

    private fun fourRoots() = listOf(
        playlist("C", listOf("c.mp3")),
        playlist("A", listOf("a.mp3")),
        playlist("D", listOf("d.mp3")),
        playlist("B", listOf("b.mp3"))
    )

    @Test
    fun `默认顺序下同级仍按名称排`() {
        val roots = LibraryTree.build(fourRoots(), sortMode = LibraryTree.SORT_DEFAULT)
        assertEquals(listOf("A", "B", "C", "D"), roots.map { it.name })
    }

    @Test
    fun `按名称排序与默认顺序在纯歌单场景下顺序相同`() {
        // 四个根节点都是「有歌的歌单」，没有纯目录 ——
        // 此时两种模式的差异（纯目录是否前置）不体现，顺序自然一致。
        val roots = LibraryTree.build(fourRoots(), sortMode = LibraryTree.SORT_NAME)
        assertEquals(listOf("A", "B", "C", "D"), roots.map { it.name })
    }

    @Test
    fun `按名称排序与默认顺序在混有目录时必须不同`() {
        // 3.1.6 修的 bug（B站「月宫ルna」：「文件夹排序方式没变化」）：
        //
        // 原来 SORT_NAME 和 SORT_DEFAULT 都落到同一个 else 分支，
        // 产出**完全相同**的顺序 —— 她从「默认顺序」切到「按名称」，
        // 列表一个像素都没动。
        //
        // 用例按她的实际数据构造：RJ 开头的都是「有歌的歌单」，
        // VJ01005847 是「纯目录」（只有子文件夹、自己没有歌）。
        // - 按名称：V > R，VJ 必须排在所有 RJ 之后
        // - 默认顺序：纯目录在前，VJ 必须排最前
        val playlists = listOf(
            playlist("RJ01005847", listOf("1.mp3")),
            playlist("RJ303488", listOf("2.mp3")),
            playlist("VJ01005847/sub", listOf("3.mp3"))
        )
        val byName = LibraryTree.build(playlists, sortMode = LibraryTree.SORT_NAME)
        val byDefault = LibraryTree.build(playlists, sortMode = LibraryTree.SORT_DEFAULT)

        // 按名称：纯目录也是一视同仁按名字排 → V 在最后
        //
        // RJ 之间的顺序由 NameOrder 的**自然排序**决定，不是字典序：
        // RJ303488 的数字段是 6 位，RJ01005847 去掉前导零是 7 位 → 位数少的在前。
        // （第一版断言我按字典序写成了 RJ01005847 在前，被这个用例当场纠正。）
        assertEquals(listOf("RJ303488", "RJ01005847", "VJ01005847"), byName.map { it.name })
        // 默认顺序：纯目录前置
        assertEquals(listOf("VJ01005847", "RJ303488", "RJ01005847"), byDefault.map { it.name })
        // 两者必须真的不同，否则这个开关就是假的
        assertTrue(
            "「按名称」与「默认顺序」产生相同顺序 = 切换下拉看起来没生效",
            byName.map { it.path } != byDefault.map { it.path }
        )
        // 她的核心诉求：VJ 应该排最后
        assertEquals("VJ01005847", byName.last().name)
    }

    @Test
    fun `按最近播放时最近听过的排最前`() {
        val recent = mapOf("C" to 300L, "A" to 100L)
        val roots = LibraryTree.build(
            fourRoots(),
            sortMode = LibraryTree.SORT_RECENT,
            recent = recent
        )
        // C(300) > A(100) > 无记录的 B、D（时间戳 0，稳定保序 → B 在 D 前）
        assertEquals(listOf("C", "A", "B", "D"), roots.map { it.name })
    }

    @Test
    fun `按最近播放时目录取子树里最新的那条`() {
        // A 自己没听过，但 A/B 里的歌听过 → A 不该被压到无记录组里
        val roots = LibraryTree.build(
            listOf(
                playlist("A/B", listOf("b.mp3")),
                playlist("Z", listOf("z.mp3"))
            ),
            sortMode = LibraryTree.SORT_RECENT,
            recent = mapOf("A/B" to 500L)
        )
        assertEquals(listOf("A", "Z"), roots.map { it.name })
        assertEquals(500L, roots[0].bestRecent(mapOf("A/B" to 500L)))
    }

    @Test
    fun `随机排序同一 seed 结果稳定`() {
        val a = LibraryTree.build(fourRoots(), sortMode = LibraryTree.SORT_RANDOM, seed = 42L)
        val b = LibraryTree.build(fourRoots(), sortMode = LibraryTree.SORT_RANDOM, seed = 42L)
        assertEquals(a.map { it.path }, b.map { it.path })
        // 且确实不是名称顺序（否则等于没生效）；128 次里至少有一次不同才是真随机
        val nameOrder = listOf("A", "B", "C", "D")
        val differs = (1L..128L).any { s ->
            LibraryTree.build(fourRoots(), sortMode = LibraryTree.SORT_RANDOM, seed = s)
                .map { it.name } != nameOrder
        }
        assertEquals(true, differs)
    }

    @Test
    fun `排序只作用于同级不影响层级结构`() {
        val roots = LibraryTree.build(
            listOf(
                playlist("X/c", listOf("1.mp3")),
                playlist("X/a", listOf("2.mp3")),
                playlist("Y", listOf("3.mp3"))
            ),
            sortMode = LibraryTree.SORT_NAME
        )
        // 顶层是纯目录 X 在前；X 的子节点按名称排
        assertEquals(listOf("X", "Y"), roots.map { it.name })
        assertEquals(listOf("a", "c"), roots[0].children.map { it.name })
    }
}
