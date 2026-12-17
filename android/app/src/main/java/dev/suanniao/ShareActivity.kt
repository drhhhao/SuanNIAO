package dev.suanniao

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.widget.Toast

/**
 * 系统「分享」菜单里的「蒜鸟」：在相册、微信、文件管理里选好文件分享过来，就发到电脑（见 FileSender）。
 * 只分享了一段文字（没有文件）就放进电脑剪贴板。
 * 为了防止第三方 App 静默拉起造成未确认外发，先弹一次确认框再打开文件流并发送。
 */
class ShareActivity : Activity() {

    private var items: List<FileSender.Item> = emptyList()
    private var uris: List<Uri> = emptyList()
    private var text: String? = null
    private var bound = false
    private var dialog: AlertDialog? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val service = (binder as? LinkService.LocalBinder)?.service
            if (service != null) {
                val t = text
                if (t != null) service.files.sendText(t) else service.files.enqueue(items)
                items = emptyList()
            }
            done()
        }

        override fun onServiceDisconnected(name: ComponentName?) {}
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        uris = sharedUris(intent)
        if (uris.isEmpty()) {
            text = intent.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() }
            if (text == null) {
                say("没有要发的文件")
                return finish()
            }
        }
        val targetName = Computers.current(this)?.name ?: "电脑"
        val preview = if (uris.isNotEmpty()) {
            if (uris.size == 1) "将把 1 个文件发送到「$targetName」" else "将把 ${uris.size} 个文件发送到「$targetName」"
        } else {
            val snippet = text!!.trim().replace('\n', ' ').let { if (it.length > 60) it.take(60) + "…" else it }
            "将把这段文字放进「$targetName」剪贴板：\n$snippet"
        }
        dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Light_Dialog_Alert)
            .setTitle("发到电脑")
            .setMessage(preview)
            .setPositiveButton("发送") { _, _ -> sendConfirmed() }
            .setNegativeButton("取消") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun sendConfirmed() {
        if (uris.isEmpty()) {
            say("正在把这段文字发到电脑剪贴板…")
        } else {
            items = FileSender.open(this, uris)
            if (items.isEmpty()) {
                say("这些文件打不开，没法发")
                return finish()
            }
            val skipped = uris.size - items.size
            say(
                (if (items.size == 1) "正在发到电脑：${items[0].name}" else "正在发到电脑：${items.size} 个文件") +
                    (if (skipped > 0) "（$skipped 个打不开，跳过了）" else "")
            )
        }
        // 连接服务没在运行（刚开机、点过「断开」）也拉起来：要发文件就得连上
        runCatching { startForegroundService(Intent(this, LinkService::class.java)) }
        bound = bindService(Intent(this, LinkService::class.java), connection, BIND_AUTO_CREATE)
        if (!bound) {
            say("蒜鸟的连接服务开不起来，没发出去")
            done()
        }
    }

    override fun onDestroy() {
        dialog?.dismiss()
        dialog = null
        if (bound) {
            runCatching { unbindService(connection) }
            bound = false
        }
        items.forEach { runCatching { it.input.close() } }
        items = emptyList()
        super.onDestroy()
    }

    private fun done() {
        if (bound) {
            runCatching { unbindService(connection) }
            bound = false
        }
        items.forEach { runCatching { it.input.close() } }
        items = emptyList()
        finish()
    }

    private fun say(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        /** 分享来的文件：一个（EXTRA_STREAM）、好几个（EXTRA_STREAM 列表），有的 App 只放在 ClipData 里 */
        @Suppress("DEPRECATION") // 带类型的新接口要安卓 13
        fun sharedUris(intent: Intent): List<Uri> {
            val list = LinkedHashSet<Uri>()
            when (intent.action) {
                Intent.ACTION_SEND -> (intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let { list += it }
                Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { list += it }
            }
            intent.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { list += it } }
            return list.toList()
        }
    }
}
