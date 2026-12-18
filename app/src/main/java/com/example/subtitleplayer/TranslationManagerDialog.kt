package com.example.subtitleplayer

import android.app.Activity
import android.app.AlertDialog
import android.widget.Toast
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** 对当前翻译服务找回历史译文。退出时只停止后续歌曲，不打断正在进行的原子写入。 */
internal class TranslationManagerDialog(
    private val host: Activity,
    private val builder: () -> AlertDialog.Builder,
    private val refresh: () -> Unit
) {
    private var active: AlertDialog? = null
    private var selection: AlertDialog? = null
    private var stop: AtomicBoolean? = null
    private val alive get() = !host.isFinishing && !host.isDestroyed

    fun close() {
        stop?.set(true)
        active?.dismiss()
        selection?.dismiss()
        selection = null
        active = null
    }

    fun show(library: MusicLibrary, provider: String) {
        val app = host.applicationContext
        val recovery = TranslationRecovery(app, library, TranslationVault.mode(app))
        work("查找旧版译文 · $provider", recovery::scan) { scan ->
            if (scan.items.isEmpty()) {
                active = builder().setTitle("译文管理 · $provider")
                    .setMessage(listOf("没有可补入的旧版译文。", scan.summary(),
                        "只检查当前服务和可见曲目。若曾更换翻译服务，请在翻译设置中切回原服务，并确认原音频和字幕仍在曲库中。")
                        .filter { it.isNotEmpty() }.joinToString("\n\n"))
                    .setPositiveButton("知道了", null).show()
            } else select(provider, recovery, scan)
        }
    }

    private fun select(provider: String, recovery: TranslationRecovery, scan: TranslationRecovery.Scan) {
        val items = scan.items
        val checked = BooleanArray(items.size)
        val labels = items.map {
            listOf(it.song.title + " · " + it.count + " 行", it.song.folder, it.example)
                .filter { text -> text.isNotBlank() }.joinToString("\n")
        }.toTypedArray()
        val picker = builder().setTitle("旧版译文 · ${items.size} 首\n长按曲目核对原文和译文")
            .setMultiChoiceItems(labels, checked, null)
            .setPositiveButton("补入", null).setNeutralButton("全选", null)
            .setNegativeButton("取消", null).show()
        active = picker
        selection = picker
        picker.setOnDismissListener { selection = null }
        val all = picker.getButton(AlertDialog.BUTTON_NEUTRAL)
        val submit = picker.getButton(AlertDialog.BUTTON_POSITIVE)
        fun update() {
            val n = checked.count { it }
            all.text = if (n == items.size) "取消全选" else "全选"
            submit.text = if (n == 0) "补入" else "补入（$n）"
            submit.isEnabled = n > 0
        }
        val list = picker.listView
        list.setOnItemClickListener { _, _, i, _ ->
            checked[i] = list.isItemChecked(i)
            update()
        }
        list.setOnItemLongClickListener { _, _, i, _ ->
            val item = items[i]
            work("读取译文", { _ -> recovery.details(item) }, parent = picker) { rows ->
                if (rows == null) Toast.makeText(host, "歌词或译文已变化，请重新检查", Toast.LENGTH_LONG).show()
                else {
                    active = builder().setTitle(item.song.title)
                        .setItems(rows.toTypedArray(), null)
                        .setPositiveButton("返回", null).show().also { d ->
                            d.setOnDismissListener { active = picker }
                        }
                }
            }
            true
        }
        all.setOnClickListener {
            val select = !checked.all { it }
            checked.fill(select)
            for (i in checked.indices) list.setItemChecked(i, select)
            update()
        }
        submit.setOnClickListener {
            val selected = items.filterIndexed { i, _ -> checked[i] }
            val count = selected.sumOf { it.count }
            active = builder().setTitle("按旧行号补入空行？")
                .setMessage(listOf("$provider · ${selected.size} 首，共 $count 行",
                    "旧版没有保存原文。如果后来换过字幕或增删过行，译文可能错位。可返回长按曲目核对。",
                    "保留已有译文和手动校对，不修改原字幕或旧版缓存。", scan.summary())
                    .filter { it.isNotEmpty() }.joinToString("\n\n"))
                .setNegativeButton("返回核对", null)
                .setPositiveButton("确认补入") { _, _ ->
                    picker.dismiss()
                    work("正在补入译文", { progress -> recovery.restore(selected, progress) }, writing = true) { r ->
                        refresh()
                        val detail = listOfNotNull(
                            if (r.changed > 0) "已变化或无法匹配，跳过 ${r.changed} 首" else null,
                            if (r.errors > 0) "读写失败 ${r.errors} 首，可稍后重试" else null,
                            if (r.remaining > 0) "已停止，剩余 ${r.remaining} 首未处理" else null
                        ).joinToString("\n")
                        active = builder().setTitle("已补入 ${r.songs} 首 · ${r.lines} 行")
                            .setMessage(detail.ifEmpty { "再次检查时会跳过已补入的行。" })
                            .setPositiveButton("完成", null).show()
                    }
                }.show().also { d -> d.setOnDismissListener { if (active === d) active = picker } }
        }
        update()
    }

    private fun <T> work(
        title: String, task: ((Int, Int) -> Boolean) -> T, parent: AlertDialog? = null,
        writing: Boolean = false, done: (T) -> Unit
    ) {
        if (stop != null) return
        val cancel = AtomicBoolean(false)
        stop = cancel
        val dialog = builder().setTitle(title).setMessage("正在读取…")
            .setCancelable(false).setNegativeButton(if (writing) "停止" else "取消", null).show()
        active = dialog
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            cancel.set(true)
            dialog.setMessage(if (writing) "正在保存当前曲目…" else "正在取消…")
            it.isEnabled = false
        }
        thread(name = "translation-recovery") {
            val result = runCatching {
                task { i, total ->
                    if (!cancel.get() && (i % 10 == 0 || i == total - 1)) host.runOnUiThread {
                        if (alive && dialog.isShowing && !cancel.get()) dialog.setMessage("${i + 1} / $total 首")
                    }
                    !cancel.get()
                }
            }
            host.runOnUiThread {
                stop = null
                if (!alive) return@runOnUiThread
                dialog.dismiss()
                active = parent
                if (cancel.get() && !writing) return@runOnUiThread
                result.fold(done) {
                    if (writing) refresh()
                    Toast.makeText(host, "暂时无法处理，请检查存储空间后重试", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
