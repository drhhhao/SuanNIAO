package dev.suanniao

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.NetworkInterface
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * 保持和电脑的连接：蓝牙串口，和扫码绑定过的电脑的局域网连接（两条可以同时连着，发消息走局域网，断了走蓝牙）。
 * 前台服务：息屏、切到后台都不断开，断了自动重连。
 * - 连上时发 hello（手机的蓝牙名、型号、App 版本）；电量、充电状态变化时发电量
 * - 记着电脑推来的最新配置和电脑的名字、版本：界面重新打开、重新绑定时直接套用，不会露出过时的界面
 * - 发送直接写进 socket：send() 返回 true 才算真的发出去了，调用方据此给反馈（触控板的移动、滚动除外，见 move）
 * - 界面没开着时，配置回执由这里直接回；界面开着时由界面套用完再回
 * - 通知只写中文结论，带「暂停按键 / 恢复按键」「断开」两个按钮
 */
class LinkService : Service() {

    enum class Phase {
        /** 没在连：刚创建还没开始，或者点了「断开」 */
        OFF,
        /** 还没选要连的电脑 */
        NO_DEVICE,
        /** 没有「附近的设备」权限 */
        NO_PERMISSION,
        /** 手机蓝牙关着 */
        BT_OFF,
        CONNECTING,
        /** 没连上，过一会儿自动再试（这期间的自动重试不再来回报「正在连接」，免得界面一直闪） */
        WAITING,
        CONNECTED,
    }

    /** lan、bt：现在哪条连接连着（两条可以同时连着） */
    class Status(val phase: Phase, val pcName: String?, val lan: Boolean = false, val bt: Boolean = false) {
        val connected get() = phase == Phase.CONNECTED
        /** 连着时走的是哪种：「局域网」「蓝牙」「局域网 + 蓝牙」 */
        val via: String? get() = when {
            lan && bt -> "局域网 + 蓝牙"
            lan -> "局域网"
            bt -> "蓝牙"
            else -> null
        }
    }

    /** 局域网那条连接的情况。REVOKED：电脑上解除了这部手机的绑定，等重新扫码 */
    enum class LanPhase { NONE, CONNECTING, WAITING, CONNECTED, REVOKED }

    interface Listener {
        fun onLinkStatus(status: Status)
        fun onLinkMessage(msg: JSONObject)
        /** 在手机上暂停 / 恢复按键的结果：ok = false 表示等了一阵电脑也没改（多半是旧版电脑端） */
        fun onEnableResult(ok: Boolean, enabled: Boolean)
        /** 扫码绑定的结果；也用来提示电脑上解除了绑定 */
        fun onPairResult(ok: Boolean, message: String) {}
        /** 断线窗口期没来得及送到电脑的语音文字，退回界面暂存 */
        fun onUnsentText(text: String) {}
    }

    inner class LocalBinder : Binder() {
        val service: LinkService get() = this@LinkService
    }

    var listener: Listener? = null

    @Volatile var connected = false
        private set
    @Volatile var status = Status(Phase.OFF, null)
        private set
    /** 点了「断开」（通知上或菜单里）：界面显示「已断开」，下次打开 App 再连 */
    @Volatile var stoppedByUser = false
        private set
    /** 电脑推来的最新配置（也存在 prefs 里，App 重启后先用它） */
    var lastConfig: JSONObject? = null
        private set
    /** 电脑 hello 里说的电脑名、电脑端版本 */
    var pcHost: String? = null
        private set
    var pcApp: String? = null
        private set
    /** 电脑上是不是暂停了按键（来自最新配置） */
    var paused = false
        private set
    /** 刚请求了暂停（false）/ 恢复（true），还在等电脑推来的配置 */
    var pendingEnabled: Boolean? = null
        private set

    private val binder = LocalBinder()
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }
    private val outbox = LinkedBlockingQueue<Any>()
    @Volatile private var destroyed = false
    private class InFlightText(val conn: Conn, val ts: Long, val del: Int, val text: String)
    private val inFlightTexts = ConcurrentHashMap<Long, InFlightText>()
    private val nextTextId = AtomicLong(1)

    internal class Queued(val line: String, val textId: Long? = null, val text: String? = null, val del: Int = 0, var seq: Long = 0L)

    /** 一条连接（蓝牙或局域网）：读写都用它的流，各有一条异步写线程防止在主线程阻塞 */
    internal class Conn(val lan: Boolean, val socket: Closeable, val input: InputStream, val output: OutputStream) {
        @Volatile var closed = false
        /** 主动断开（用户点了「断开」、切换电脑、解绑）：退出写线程时不把文本退回暂存 */
        @Volatile var intentionalClose = false
        /** 发了心跳还没收到任何回音的起点（0 = 收到过了）：局域网太久没回音就当断了 */
        @Volatile var awaitSince = 0L
        /** 电脑 hello 里的编号（旧版电脑端没有）；局域网连上时先填绑定的编号 */
        @Volatile var pcId: String? = null
        /** 蓝牙连的电脑地址 */
        @Volatile var btAddr: String? = null
        /** 电脑说它正连着别的手机，马上会断开 */
        @Volatile var busy = false
        /** 电脑 hello 里说能收文件（旧版电脑端没有） */
        @Volatile var files = false
        /** 电脑 hello 里说支持 textAck（旧版电脑端没有） */
        @Volatile var textAck = false
        /** 电脑 hello 里说支持 text 消息原子退格 del（旧版电脑端没有） */
        @Volatile var textDel = false
        /** 异步发送队列（有界 512 条，蓝牙与局域网均走写线程，不阻塞主线程） */
        val queue = LinkedBlockingQueue<Any>(512)
        /** 队列满时 close() 为塞入 STOP 腾出的待发送项，由写线程退出时在 queueLock 下原子抢救 */
        private val overflow = ArrayDeque<Queued>()
        private val queueLock = Any()
        private var nextSeq = 0L
        private var stopEnqueued = false

        fun enqueue(q: Queued): Boolean = synchronized(queueLock) {
            if (closed) return false
            q.seq = nextSeq++
            queue.offer(q)
        }

        fun close(intentional: Boolean = false) {
            if (intentional) intentionalClose = true
            closed = true
            synchronized(queueLock) {
                if (!stopEnqueued) {
                    stopEnqueued = true
                    while (!queue.offer(STOP)) {
                        val dropped = queue.poll()
                        if (dropped is Queued) overflow.addLast(dropped)
                    }
                }
            }
            runCatching { socket.close() }
        }

        fun drainUnsent(): List<Queued> = synchronized(queueLock) {
            val out = ArrayList<Queued>(overflow.size + queue.size)
            while (overflow.isNotEmpty()) out.add(overflow.removeFirst())
            val remaining = ArrayList<Any>()
            queue.drainTo(remaining)
            for (item in remaining) {
                if (item is Queued) out.add(item)
            }
            out
        }

        companion object {
            val STOP = Any()
        }
    }
    @Volatile private var btConn: Conn? = null
    @Volatile private var lanConn: Conn? = null
    /** 发消息走的连接：局域网优先。蓝牙连的要是另一台电脑（和扫码绑定的不是同一台），只用局域网那台 */
    private fun active(): Conn? = lanConn ?: btConn?.takeUnless { foreign(it) }

    /** 蓝牙连着的电脑和局域网连着的不是同一台：这条蓝牙只收心跳，不收配置、不发输入 */
    private fun foreign(c: Conn): Boolean {
        if (c.lan) return false
        val lanPc = lanConn?.pcId ?: return false
        return c.pcId != null && c.pcId != lanPc
    }

    // 还按着的键（直通）、鼠标键：按着期间消息都走按下时那条连接，全松开了才换。
    // 不然按下走蓝牙、松开走刚连上的局域网，松开可能比按下先到，或者到了不认识它的会话，电脑上就一直按着
    private val holdLock = Any()
    private val heldKeys = HashSet<String>()
    private val heldButtons = HashSet<String>()
    private var pinned: Conn? = null

    /** 这条消息走哪条连接（顺便记下按住、松开）；msg 为空 = 移动、滚动 */
    private fun route(msg: JSONObject?): Conn? = synchronized(holdLock) {
        val pin = pinned?.takeIf { !it.closed && !foreign(it) }
        val c = pin ?: active()
        if (msg != null) when (msg.optString("t")) {
            "hold" -> msg.optString("id").let { if (msg.optBoolean("down")) heldKeys += it else heldKeys -= it }
            "mouse" -> when (msg.optString("a")) {
                "down" -> heldButtons += msg.optString("b")
                "up" -> heldButtons -= msg.optString("b")
            }
        }
        pinned = if (heldKeys.isEmpty() && heldButtons.isEmpty()) null else (pin ?: c)
        c
    }

    /** 全松开了（息屏）：下一条消息可以换连接 */
    private fun clearHolds() = synchronized(holdLock) {
        heldKeys.clear()
        heldButtons.clear()
        pinned = null
    }
    @Volatile private var btPhase = Phase.OFF
    /** 蓝牙正连着（教程里扫码配对那页打勾用） */
    val btConnected get() = btPhase == Phase.CONNECTED
    @Volatile var lanPhase = LanPhase.NONE
        private set
    /** 局域网绑定的电脑名 */
    @Volatile private var lanPcName: String? = null
    private val lanKicks = LinkedBlockingQueue<Unit>()
    @Volatile private var lanBackoff = 1000L
    @Volatile private var lanQuiet = false
    private var wifiLock: WifiManager.WifiLock? = null
    /** 连上 Wi-Fi 时马上试局域网，不用等重试 */
    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            lanLog("Wi-Fi 可用")
            lanBackoff = 1000L
            lanQuiet = false
            lanKicks.offer(Unit)
        }
    }
    @Volatile private var running = false
    /** 每次开始连接循环加一：旧的循环看到不一样就自己退出 */
    @Volatile private var loopGen = 0
    @Volatile private var backoff = 1000L
    /** 「重试」：叫醒正在等的连接循环 */
    private val kicks = LinkedBlockingQueue<Unit>()
    /** 上一次自动重连失败了：之后的自动重试不再报「正在连接」 */
    @Volatile private var quiet = false
    @Volatile private var screenOn = true
    @Volatile private var address: String? = null
    /** 正在用的那台电脑（Computers 的编号、名字） */
    @Volatile private var targetPc: String? = null
    @Volatile private var targetName: String? = null
    private val computersChanged: () -> Unit = { main.post { applyTarget() } }
    /** 正在连的电脑的蓝牙名 */
    @Volatile private var deviceName: String? = null
    private var foreground = false
    /** 通知上临时显示的一句话（界面没开着时的提示） */
    private var noteOverride: String? = null
    /** 正在发文件：通知上显示进度 */
    private var sendingNote: String? = null

    // ───────── 发文件到电脑（见 FileSender） ─────────

    val files by lazy { FileSender(this) }
    /** 最近一次发触控板、按键这类输入的时刻：蓝牙上发文件时让着它们 */
    @Volatile var lastInputAt = 0L
        private set

    fun post(block: () -> Unit) {
        main.post(block)
    }

    /** 发文件用的连接：选好以后这个文件一直走它 */
    interface FileLink {
        val lan: Boolean
        /** 电脑端能收文件 */
        val files: Boolean
        /** 还连着 */
        val alive: Boolean
        fun write(msg: JSONObject): Boolean
    }

    fun fileLink(): FileLink? {
        if (!connected) return null
        val c = active() ?: return null
        return object : FileLink {
            override val lan = c.lan
            override val files get() = c.files
            override val alive get() = !c.closed && (c === lanConn || c === btConn)
            override fun write(msg: JSONObject) = !c.closed && write(c, msg.toString())
        }
    }

    /** 发文件的进度、结果：通知上显示，界面开着就交给界面（变成 fileProgress / filesDone 消息），没开着就弹一句 */
    val fileListener = object : FileSender.Listener {
        override fun onFileProgress(index: Int, count: Int, name: String, sent: Long, size: Long) {
            val pct = if (size > 0) " · ${(sent * 100 / size).toInt()}%" else " · ${FileSender.human(sent)}"
            sendingNote = "正在发到电脑" + (if (count > 1) " · ${index + 1}/$count" else "") + pct
            updateNotification()
            listener?.onLinkMessage(
                JSONObject().put("t", "fileProgress").put("index", index).put("count", count).put("name", name).put("sent", sent).put("size", size)
            )
        }

        override fun onFilesDone(sent: List<String>, failures: List<String>, slow: FileSender.Slow?) {
            sendingNote = null
            var text = when {
                failures.isEmpty() -> if (sent.size == 1) "已发到电脑：${sent[0]}" else "已发到电脑：${sent.size} 个文件"
                sent.isEmpty() -> if (failures.size == 1) "没发成 ${failures[0]}" else "${failures.size} 个文件都没发成：${failures[0]}"
                else -> "发了 ${sent.size} 个，${failures.size} 个没发成：${failures[0]}"
            }
            val l = listener
            if (l != null) {
                val msg = JSONObject().put("t", "filesDone").put("text", text).put("ok", failures.isEmpty())
                if (slow != null) msg.put("slowKBps", slow.kbps).put("slowFg", slow.foreground)
                l.onLinkMessage(msg)
                updateNotification()
            } else {
                if (slow != null && !BackgroundGuide.free(this@LinkService)) text += "（发得慢：手机可能在后台限制了蒜鸟）"
                android.widget.Toast.makeText(this@LinkService, text, android.widget.Toast.LENGTH_LONG).show()
                showNote(text)
            }
        }
    }

    // 移动和滚动先累加：写线程忙不过来时自动合并，不会越积越多造成延迟
    private val accLock = Any()
    /** 排进了发送队列、还能接着累加的那批移动 */
    private var openMove: MoveBatch? = null
    private var scrollX = 0
    private var scrollY = 0
    private var scrollQueued = false
    /** 一批移动：位移累加起来，t 是最后一个触摸点的时间 */
    private class MoveBatch {
        var x = 0.0
        var y = 0.0
        var t = 0.0
    }
    private object ScrollToken

    /** 上次发给电脑的电量（-1 = 还不知道），只有变了才再发 */
    @Volatile private var batteryLevel = -1
    @Volatile private var batteryCharging = false
    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = onBattery(intent)
    }

    private val rtts = ArrayDeque<Long>()
    private val pingId = AtomicInteger(0)

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> onScreen(false)
                Intent.ACTION_SCREEN_ON -> onScreen(true)
            }
        }
    }

    /** 亮屏、息屏（广播或者心跳发现的：被冻结时可能收不到广播） */
    private fun onScreen(on: Boolean) {
        if (on == screenOn) return
        screenOn = on
        lanLog(if (on) "亮屏" else "息屏")
        if (on) {
            sendAll(JSONObject().put("t", "state").put("screen", "on"))
            wake() // 息屏时局域网可能被系统掐断了：亮屏马上查一遍、重连
        } else {
            sendAll(JSONObject().put("t", "release"))
            clearHolds()
            sendAll(JSONObject().put("t", "state").put("screen", "off"))
        }
    }

    /**
     * 回到前台、亮屏、刚被系统解冻：局域网连着的话 2 秒内没回音就当断了（不用等 4.5 秒），
     * 没连着就马上重连（不等退避）。澎湃 OS 息屏、切到别的 App 一会儿后会冻结蒜鸟，同时掐断它的网络连接
     */
    fun wake() {
        lanConn?.let { c ->
            val due = SystemClock.elapsedRealtime() - (LAN_DEAD_MS - LAN_WAKE_CHECK_MS)
            if (sendPing(c)) {
                c.awaitSince = if (c.awaitSince == 0L) due else minOf(c.awaitSince, due)
            }
        }
        backoff = 1000L
        quiet = false
        kicks.offer(Unit)
        lanBackoff = 1000L
        lanQuiet = false
        lanKicks.offer(Unit)
    }

    /** 蓝牙刚打开：马上去连，不用等重试 */
    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) == BluetoothAdapter.STATE_ON) retryNow()
        }
    }

    /**
     * 亮屏时每秒一次心跳，顺便测往返延迟（两条连接都发：电脑那边每条连接各有看门狗）。息屏时不发，电脑也不会因此断开。
     * 局域网发了心跳 4.5 秒都没收到任何回音就当它断了、关掉，消息改走蓝牙：电脑换了网络、拔了网线时，
     * 手机这边的 socket 不会报错，要等系统重传十几分钟才放弃
     */
    private val heartbeat = object : Runnable {
        private var last = 0L

        override fun run() {
            val now = SystemClock.elapsedRealtime()
            val gap = if (last == 0L) 0L else now - last
            last = now
            getSystemService(PowerManager::class.java)?.let { onScreen(it.isInteractive) }
            if (gap > THAW_GAP_MS) {
                lanLog("心跳隔了 ${gap / 1000.0} 秒（被系统冻结过），重新检查局域网")
                wake()
            }
            if (screenOn) {
                lanConn?.let { c ->
                    val since = c.awaitSince
                    if (since != 0L && SystemClock.elapsedRealtime() - since > LAN_DEAD_MS) {
                        Log.w(TAG, "lan: ${LAN_DEAD_MS / 1000.0} 秒没回音，断开")
                        lanLog("${(SystemClock.elapsedRealtime() - since) / 1000.0} 秒没回音，断开")
                        c.close()
                    } else {
                        sendPing(c)
                    }
                }
                btConn?.let { sendPing(it) }
            }
            // 清理超过 8 秒未收到 textAck 的记录：按 id 升序合并，如果彻底断线且非主动断开则退回暂存
            val cutoff = now - 8000L
            val stale = inFlightTexts.entries.filter { it.value.ts < cutoff }.sortedBy { it.key }
            val staleEdits = ArrayList<Pair<Int, String>>()
            for (e in stale) {
                if (inFlightTexts.remove(e.key, e.value) && !e.value.conn.intentionalClose && !connected && !stoppedByUser && !destroyed) {
                    staleEdits += e.value.del to e.value.text
                }
            }
            if (staleEdits.isNotEmpty()) {
                val combined = mergeRescuedText(staleEdits)
                if (combined.isNotEmpty()) deliverUnsentText(combined)
            }
            main.postDelayed(this, 1000)
        }
    }

    /** 请求暂停 / 恢复后电脑一直没改：多半是旧版电脑端 */
    private val enableTimeout = Runnable {
        val want = pendingEnabled ?: return@Runnable
        pendingEnabled = null
        val l = listener
        if (l != null) {
            l.onEnableResult(false, want)
        } else {
            showNote(if (want) "电脑端版本较旧，不支持在手机上恢复按键" else "电脑端版本较旧，不支持在手机上暂停")
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "连接状态", NotificationManager.IMPORTANCE_LOW))
        registerReceiver(screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        })
        registerReceiver(bluetoothReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        // 电量变化是粘性广播：注册时就拿到现在的电量
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { onBattery(it) }
        prefs.getString(KEY_CONFIG, null)?.let { cached ->
            runCatching { JSONObject(cached) }.getOrNull()?.let {
                lastConfig = it
                paused = it.optBoolean("paused", false)
            }
        }
        runCatching {
            getSystemService(ConnectivityManager::class.java)?.registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), wifiCallback,
            )
        }
        thread(name = "link-writer", isDaemon = true) { writeLoop() }
        main.post(heartbeat)
        Computers.listen(computersChanged)
        applyTarget()
    }

    /**
     * 正在用的电脑换了（切换、扫码加了一台、移除、解除局域网）：蓝牙、局域网连的不是它就断开，马上连它。
     * 断开前先让旧电脑松开按着的键
     */
    private fun applyTarget() {
        val cur = Computers.current(this)
        val pcChanged = cur?.id != targetPc
        val nameChanged = cur?.name != targetName
        targetPc = cur?.id
        targetName = cur?.name
        address = cur?.bt
        if (pcChanged) {
            pcHost = null
            pcApp = null
            deviceName = null
            lanPcName = cur?.lan?.name
            quiet = false
            lanQuiet = false
        }
        // 蓝牙：地址不是正在用那台的，或者 hello 说了是另一台电脑（��号对不上）
        val bt = btConn?.takeIf { c ->
            !c.btAddr.equals(cur?.bt, ignoreCase = true) ||
                (cur != null && !cur.id.startsWith("bt:") && c.pcId != null && c.pcId != cur.id)
        }
        val lan = lanConn?.takeIf { c -> cur?.lan?.let { it.revoked || it.pc != c.pcId } ?: true }
        if (bt != null || lan != null) {
            // 先清掉按住的记录、马上不算连着（之后的消息不会再走旧连接，界面也不会先显示「已连接 · 新电脑」），
            // 再让旧电脑松开按着的键，稍等写出去再真的关
            synchronized(holdLock) {
                heldKeys.clear()
                heldButtons.clear()
                pinned = null
                if (bt != null && btConn === bt) btConn = null
                if (lan != null && lanConn === lan) lanConn = null
            }
            if (lan != null) holdWifi(false)
            val release = JSONObject().put("t", "release").toString()
            listOfNotNull(bt, lan).forEach {
                it.intentionalClose = true
                inFlightTexts.entries.removeIf { e -> e.value.conn === it }
                write(it, release)
            }
            linkLost()
            main.postDelayed({ bt?.close(intentional = true); lan?.close(intentional = true) }, 120)
        }
        if (pcChanged || bt != null || lan != null) {
            if (running) retryNow()
        }
        if (pcChanged || nameChanged || bt != null || lan != null) {
            // 名字变了也要刷新：状态里的名字是 targetName
            status = Status(status.phase, null, status.lan, status.bt)
            recompute()
            updateNotification()
        }
    }

    /** 电量广播很频繁（电压、温度变了也发）：只在百分比或充电状态变了时发给电脑 */
    private fun onBattery(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (level < 0 || scale <= 0) return
        val percent = (level * 100f / scale).roundToInt()
        val state = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = state == BatteryManager.BATTERY_STATUS_CHARGING || state == BatteryManager.BATTERY_STATUS_FULL
        if (percent == batteryLevel && charging == batteryCharging) return
        batteryLevel = percent
        batteryCharging = charging
        sendBattery()
    }

    private fun sendBattery() {
        if (batteryLevel >= 0) send(JSONObject().put("t", "battery").put("level", batteryLevel).put("charging", batteryCharging))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        if (intent?.action == ACTION_CANCEL_FILES) {
            files.cancel()
            return START_STICKY
        }
        if (intent?.action == ACTION_DISCONNECT) {
            stopLink()
            return START_NOT_STICKY
        }
        stoppedByUser = false
        // 连哪台看 Computers（换了电脑由 applyTarget 断开旧的、连新的）
        applyTarget()
        if (!running) startLoop()
        when (intent?.action) {
            ACTION_PAUSE -> if (!requestEnabled(false)) showNote("未连接电脑，没法暂停按键")
            ACTION_RESUME -> if (!requestEnabled(true)) showNote("未连接电脑，没法恢复按键")
        }
        return START_STICKY
    }

    private fun goForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFY_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFY_ID, notification)
        }
        foreground = true
    }

    /** 「断开」：断掉连接、不再重连、去掉通知。界面开着的话服务还绑着，显示「已断开」 */
    fun stopLink() {
        stoppedByUser = true
        running = false
        loopGen++
        kicks.offer(Unit)
        lanKicks.offer(Unit)
        inFlightTexts.clear()
        btConn?.close(intentional = true)
        lanConn?.close(intentional = true)
        holdWifi(false)
        setPhase(Phase.OFF, null)
        foreground = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** 马上再连一次（「重试」按钮、蓝牙刚打开） */
    fun retryNow() {
        backoff = 1000L
        quiet = false
        kicks.offer(Unit)
        lanBackoff = 1000L
        lanQuiet = false
        lanKicks.offer(Unit)
    }

    override fun onDestroy() {
        destroyed = true
        running = false
        loopGen++
        kicks.offer(Unit)
        outbox.clear()
        outbox.offer(WRITER_STOP)
        files.shutdown()
        ClipSync.shutdown()
        main.removeCallbacks(heartbeat)
        main.removeCallbacks(enableTimeout)
        runCatching { unregisterReceiver(screenReceiver) }
        runCatching { unregisterReceiver(batteryReceiver) }
        runCatching { unregisterReceiver(bluetoothReceiver) }
        runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(wifiCallback) }
        Computers.unlisten(computersChanged)
        lanKicks.offer(Unit)
        inFlightTexts.clear()
        btConn?.close(intentional = true)
        lanConn?.close(intentional = true)
        holdWifi(false)
        super.onDestroy()
    }

    // ───────── 发送 ─────────

    /** 当前活跃连接是否支持 text 消息自带原子退格 del（旧版电脑端不支持） */
    val supportsTextDel: Boolean
        get() = active()?.textDel == true

    /** 发一条消息：排进写线程异步发送，蓝牙也不再阻塞主线程；语音 text 支持 textAck 兜底防丢 */
    fun send(msg: JSONObject): Boolean {
        lastInputAt = System.currentTimeMillis()
        val c = route(msg) ?: return false
        if (c.lan && c.awaitSince != 0L && btConn == null && SystemClock.elapsedRealtime() - c.awaitSince > 2500L) {
            wake()
        }
        val type = msg.optString("t")
        if (type == "text") {
            val s = msg.optString("s")
            val del = msg.optInt("del", 0).coerceAtLeast(0)
            if (s.isNotEmpty() || del > 0) {
                val textId = if (c.textAck) nextTextId.getAndIncrement().also { msg.put("id", it) } else null
                return write(c, msg.toString(), textId, s, del)
            }
        }
        return write(c, msg.toString())
    }

    /** 两条连接都发（亮屏、息屏这种每个会话都要知道的） */
    private fun sendAll(msg: JSONObject) {
        val line = msg.toString()
        lanConn?.let { write(it, line) }
        btConn?.let { write(it, line) }
    }

    /** 所有连接（蓝牙和局域网）都进写线程异步写，不阻塞主线程 */
    private fun write(c: Conn, line: String, textId: Long? = null, text: String? = null, del: Int = 0): Boolean =
        c.enqueue(Queued(line, textId, text, del))

    /** 连接写线程：一条一条写出去，写失败或退出时把还没发出去的语音文字退回暂存 */
    private fun connWriter(c: Conn) {
        while (!c.closed) {
            val item = c.queue.take()
            if (item === Conn.STOP) {
                rescueUnsent(c, null)
                return
            }
            val q = item as Queued
            if (c.closed) {
                rescueUnsent(c, q)
                return
            }
            if (q.textId != null) {
                inFlightTexts[q.textId] = InFlightText(c, SystemClock.elapsedRealtime(), q.del, q.text.orEmpty())
            }
            if (!writeNow(c, q.line)) {
                rescueUnsent(c, q)
                return
            }
        }
        rescueUnsent(c, null)
    }

    private fun rescueUnsent(c: Conn, failed: Queued?) {
        val unsentQueued = ArrayList<Queued>()
        failed?.let(unsentQueued::add)
        unsentQueued.addAll(c.drainUnsent())
        unsentQueued.sortBy { it.seq }
        val queuedEdits = ArrayList<Pair<Int, String>>()
        for (q in unsentQueued) {
            q.textId?.let { inFlightTexts.remove(it) }
            if (!q.text.isNullOrEmpty() || q.del > 0) {
                queuedEdits += q.del to q.text.orEmpty()
            }
        }
        // 只回收归属当前断开连接 c 的未确认 inFlightTexts（按 id 升序），避免双连接下断掉局域网时丢字或误动存活连接
        val inFlightEdits = ArrayList<Pair<Int, String>>()
        if (inFlightTexts.isNotEmpty()) {
            val mine = inFlightTexts.entries.filter { it.value.conn === c }.sortedBy { it.key }
            for (e in mine) {
                if (inFlightTexts.remove(e.key, e.value) && (e.value.text.isNotEmpty() || e.value.del > 0)) {
                    inFlightEdits += e.value.del to e.value.text
                }
            }
        }
        if (c.intentionalClose || stoppedByUser || destroyed) return
        val combined = mergeRescuedText(inFlightEdits + queuedEdits)
        if (combined.isNotEmpty()) {
            deliverUnsentText(combined)
        }
    }

    private fun deliverUnsentText(text: String) {
        main.post {
            val l = listener
            if (l != null) {
                l.onUnsentText(text)
            } else {
                val old = prefs.getString(MainActivity.KEY_PENDING_TEXT, "").orEmpty()
                val joined = when {
                    old.isEmpty() -> text
                    old.last().code < 128 && old.last().isLetterOrDigit() && text.first().code < 128 && text.first().isLetterOrDigit() -> "$old $text"
                    else -> old + text
                }
                prefs.edit().putString(MainActivity.KEY_PENDING_TEXT, joined).apply()
            }
        }
    }

    private fun writeNow(c: Conn, line: String): Boolean = synchronized(c) {
        try {
            c.output.write((line + "\n").toByteArray(Charsets.UTF_8))
            c.output.flush()
            true
        } catch (e: Exception) {
            Log.w(TAG, "write failed: ${e.message}")
            c.close() // 读循环会发现断开并重连
            false
        }
    }

    /**
     * 触控板移动：先累加，写线程空了再合成一条发，发不出去就丢（没连上时触控板本来就不动）。
     * t 是最后一个触摸点的时间，跟着发过去，电脑按它匀速回放
     */
    fun move(dx: Double, dy: Double, t: Double) {
        if (!connected) return
        lastInputAt = System.currentTimeMillis()
        synchronized(accLock) {
            val batch = openMove ?: MoveBatch().also {
                openMove = it
                outbox.add(it)
            }
            batch.x += dx
            batch.y += dy
            batch.t = t
        }
    }

    /** 鼠标按键：和移动走同一个发送队列，排在之前的移动后面、之后的移动前面（拖拽按下、松开的位置才对） */
    fun sendInOrder(msg: JSONObject) {
        if (!connected) return
        lastInputAt = System.currentTimeMillis()
        synchronized(accLock) {
            openMove = null // 之后的移动另起一批，排在这条后面
            outbox.add(msg)
        }
    }

    fun scroll(dx: Int, dy: Int) {
        if (!connected) return
        lastInputAt = System.currentTimeMillis()
        synchronized(accLock) {
            scrollX += dx
            scrollY += dy
            if (!scrollQueued) {
                scrollQueued = true
                outbox.add(ScrollToken)
            }
        }
    }

    /** 套用完电脑推来的配置后回执（配置里有 rev 才回；旧版电脑端没有） */
    fun ackConfig(msg: JSONObject) {
        if (!msg.has("rev")) return
        send(JSONObject().put("t", "configAck").put("rev", msg.opt("rev")))
    }

    /**
     * 在手机上暂停（false）/ 恢复（true）按键：发给电脑，等它推来的配置里 paused 变了才算成，
     * 一直没变就通过 onEnableResult(false) 告诉界面。返回 false = 没连上，没发出去。
     */
    fun requestEnabled(enabled: Boolean): Boolean {
        if (!send(JSONObject().put("t", "setEnabled").put("enabled", enabled))) return false
        pendingEnabled = enabled
        main.removeCallbacks(enableTimeout)
        main.postDelayed(enableTimeout, ENABLE_TIMEOUT_MS)
        updateNotification()
        return true
    }

    /** 连发 count 次心跳测延迟，结果用 rttSummary(count) 看。 */
    fun latencyBurst(count: Int) {
        thread(isDaemon = true) {
            repeat(count) {
                active()?.let { sendPing(it) }
                SystemClock.sleep(20)
            }
        }
    }

    @Synchronized
    fun rttSummary(last: Int): String? {
        if (rtts.isEmpty()) return null
        val values = rtts.toList().takeLast(last).sorted()
        fun at(q: Double) = values[((values.size - 1) * q).roundToInt()]
        return "一般 ${at(0.5)} ms，慢的时候 ${at(0.95)} ms，最慢 ${values.last()} ms（测了 ${values.size} 次）"
    }

    /** 最近 10 次心跳往返延迟的中位数（毫秒）；还没有数据是 null */
    @Synchronized
    fun latestRtt(): Long? {
        if (rtts.isEmpty()) return null
        val values = rtts.toList().takeLast(10).sorted()
        return values[values.size / 2]
    }

    private fun sendPing(c: Conn): Boolean {
        val ok = write(c, JSONObject().put("t", "ping").put("id", pingId.incrementAndGet()).put("ts", SystemClock.elapsedRealtime()).toString())
        if (ok && c.awaitSince == 0L) c.awaitSince = SystemClock.elapsedRealtime()
        return ok
    }

    @Synchronized
    private fun recordRtt(ms: Long) {
        rtts.addLast(ms)
        while (rtts.size > 300) rtts.removeFirst()
    }

    // ───────── 连接 ─────────

    private fun hasBluetoothPermission() =
        Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun startLoop() {
        val gen = ++loopGen
        running = true
        quiet = false
        lanQuiet = false
        backoff = 1000L
        lanBackoff = 1000L
        kicks.clear()
        lanKicks.clear()
        thread(name = "link-connect", isDaemon = true) { connectLoop(gen) }
        thread(name = "lan-connect", isDaemon = true) { lanLoop(gen) }
    }

    /** 等 ms 毫秒，「重试」能提前叫醒 */
    private fun nap(ms: Long, queue: LinkedBlockingQueue<Unit> = kicks) {
        queue.poll(ms, TimeUnit.MILLISECONDS)
        queue.clear()
    }

    /** 新连上一条：先报 hello、亮屏状态、电量（每条连接都报，电脑那边每条连接是一个会话） */
    private fun greet(c: Conn) {
        val pairCode = if (c.lan) null else btPairCode()
        write(c, hello().apply { if (pairCode != null) put("btc", pairCode) }.toString())
        if (pairCode != null) clearBtPairCode()
        write(c, JSONObject().put("t", "state").put("screen", if (screenOn) "on" else "off").toString())
        if (batteryLevel >= 0) write(c, JSONObject().put("t", "battery").put("level", batteryLevel).put("charging", batteryCharging).toString())
    }

    @SuppressLint("MissingPermission")
    private fun connectLoop(gen: Int) {
        fun alive() = running && gen == loopGen
        while (alive()) {
            val target = address
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            if (target == null) {
                setBt(Phase.NO_DEVICE)
                nap(1500)
                continue
            }
            if (!hasBluetoothPermission()) {
                setBt(Phase.NO_PERMISSION)
                nap(2000)
                continue
            }
            if (adapter == null || !adapter.isEnabled) {
                setBt(Phase.BT_OFF)
                nap(if (screenOn) 3000 else SCREEN_OFF_BACKOFF_MIN_MS)
                continue
            }
            var s: BluetoothSocket? = null
            var c: Conn? = null
            // 没配对（扫码配对正在等确认、在系统设置里取消了配对）就先不连：对没配对的电脑连 RFCOMM 会让系统自己发起一次配对，
            // 和扫码配对抢着来，两边都失败。配好了 BtPair 那边会叫醒这里
            val bonded = runCatching { adapter.getRemoteDevice(target).bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(true)
            if (!bonded) {
                setBt(Phase.WAITING)
                nap(if (screenOn) 3000 else SCREEN_OFF_BACKOFF_MIN_MS)
                continue
            }
            try {
                val device = adapter.getRemoteDevice(target)
                val name = device.name ?: target
                deviceName = name
                if (!quiet) setBt(Phase.CONNECTING)
                s = device.createRfcommSocketToServiceRecord(SERVICE_UUID)
                s.connect()
                if (!alive()) break
                c = Conn(false, s, s.inputStream, s.outputStream)
                c.btAddr = target
                val btWriterConn = c
                thread(name = "bt-writer", isDaemon = true) { connWriter(btWriterConn) }
                // 先登记再核对：连的时候切到了别的电脑，这条不要了。applyTarget 是先改 address 再看 btConn，
                // 两边总有一边看得到对方，不会漏掉一条连着旧电脑的连接
                btConn = c
                if (!target.equals(address, ignoreCase = true)) {
                    if (btConn === c) btConn = null
                    c.close(intentional = true)
                    throw java.io.IOException("target changed")
                }
                backoff = 1000L
                quiet = false
                greet(c)
                setBt(Phase.CONNECTED)
                readLoop(c)
                if (c.busy) backoff = BUSY_BACKOFF_MS
            } catch (e: Exception) {
                Log.w(TAG, "connect: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                val conn = c
                if (conn != null) {
                    if (btConn === conn) {
                        btConn = null
                        linkLost()
                    }
                    conn.close()
                } else {
                    s?.let { runCatching { it.close() } }
                }
            }
            if (!alive()) break
            quiet = true
            setBt(Phase.WAITING)
            val (waitMs, nextMs) = computeBackoff(backoff, screenOn)
            nap(waitMs)
            backoff = nextMs
        }
    }

    /**
     * 局域网：扫码绑定过电脑就一直试着连（只在连着 Wi-Fi / 有线网时试），先试上次连上的地址。
     * 电脑说不认识这部手机了（电脑上解除了绑定）就停下，等重新扫码。
     */
    private fun lanLoop(gen: Int) {
        fun alive() = running && gen == loopGen
        while (alive()) {
            val binding = LanBinding.load(this)
            if (binding == null || binding.revoked) {
                setLan(if (binding?.revoked == true) LanPhase.REVOKED else LanPhase.NONE, binding?.name)
                nap(5000, lanKicks)
                continue
            }
            if (!onLocalNetwork()) {
                if (lanPhase != LanPhase.WAITING) lanLog("没连 Wi-Fi，等着")
                setLan(LanPhase.WAITING, binding.name)
                nap(if (screenOn) 5000 else SCREEN_OFF_BACKOFF_MIN_MS, lanKicks)
                continue
            }
            val token = LanSecure.open(this, binding.sealedToken)
            if (token == null) {
                // 令牌解不开（比如系统清掉了密钥）：只能重新扫码
                LanBinding.updateIfSame(this, binding) { it.copy(revoked = true) }
                continue
            }
            if (!lanQuiet) setLan(LanPhase.CONNECTING, binding.name)
            var c: Conn? = null
            var socket: javax.net.ssl.SSLSocket? = null
            try {
                var lastError: Exception? = null
                for (addr in binding.tryOrder()) {
                    if (!alive()) return
                    try {
                        val s = LanSecure.connect(addr, binding.port, binding.fp, LAN_CONNECT_TIMEOUT_MS, localNetwork())
                        try {
                            val authedPc = LanSecure.auth(s, binding.phoneId, token)
                            if (authedPc != binding.pc) throw LanAuthException("protocol")
                        } catch (e: Exception) {
                            runCatching { s.close() }
                            throw e
                        }
                        socket = s
                        lanLog("连上 $addr")
                        if (addr != binding.lastAddr) LanBinding.updateIfSame(this, binding) { it.copy(lastAddr = addr) }
                        break
                    } catch (e: LanAuthException) {
                        // 这次连接期间刚重新扫码绑定过（同一台电脑换了新编号、旧编号被电脑换掉）：拿旧凭证连当然不认，
                        // 不算解除绑定，马上用新的再连
                        val rebound = LanBinding.load(this)?.let { it.pc == binding.pc && it.phoneId != binding.phoneId && !it.revoked } == true
                        if (rebound) {
                            lanLog("用的是重新扫码前的旧凭证（${e.reason}），换新的再连")
                            lanKicks.offer(Unit)
                        } else if (e.reason == "unknown" || e.reason == "badToken") {
                            Log.w(TAG, "lan: 电脑不认这部手机了（${e.reason}）")
                            lanLog("电脑不认这部手机了（${e.reason}）")
                            LanBinding.updateIfSame(this, binding) { it.copy(revoked = true) }
                            main.post { listener?.onPairResult(false, "「${binding.name}」上解除了这部手机的绑定，要用局域网的话重新扫码") }
                        }
                        lastError = e
                        break
                    } catch (e: Exception) {
                        lanLog("连 $addr 失败：${e.message ?: e.javaClass.simpleName}")
                        lastError = e
                    }
                }
                val s = socket ?: throw lastError ?: java.io.IOException("no address")
                if (!alive()) return
                // 连的时候重新扫了别的电脑、或者解除了绑定：这条不要了
                val now = LanBinding.load(this)
                if (now == null || now.pc != binding.pc || now.phoneId != binding.phoneId) throw java.io.IOException("binding changed")
                c = Conn(true, s, s.inputStream, s.outputStream)
                c.pcId = binding.pc
                val conn = c
                thread(name = "lan-writer", isDaemon = true) { connWriter(conn) }
                // 先登记再核对一次（同蓝牙那边）：这期间切到了别的电脑就不要了
                lanConn = c
                val again = LanBinding.load(this)
                if (again == null || again.pc != binding.pc || again.phoneId != binding.phoneId) {
                    if (lanConn === c) lanConn = null
                    c.close(intentional = true)
                    throw java.io.IOException("binding changed")
                }
                lanPcName = binding.name
                lanBackoff = 1000L
                lanQuiet = false
                greet(c)
                setLan(LanPhase.CONNECTED, binding.name)
                holdWifi(true)
                readLoop(c)
                if (c.busy) {
                    Log.w(TAG, "lan: 电脑正连着另一部手机")
                    lanBackoff = BUSY_BACKOFF_MS
                }
            } catch (e: Exception) {
                Log.w(TAG, "lan: ${e.message ?: e.javaClass.simpleName}")
                lanLog("断开：${e.message ?: e.javaClass.simpleName}")
            } finally {
                val conn = c
                if (conn != null) {
                    if (lanConn === conn) {
                        lanConn = null
                        holdWifi(false)
                        linkLost()
                    }
                    conn.close()
                } else {
                    socket?.let { runCatching { it.close() } }
                }
            }
            if (!alive()) break
            lanQuiet = true
            setLan(LanPhase.WAITING, binding.name)
            val (waitMs, nextMs) = computeBackoff(lanBackoff, screenOn)
            nap(waitMs, lanKicks)
            lanBackoff = nextMs
        }
    }

    /** 连着 Wi-Fi、有线网，或开了手机热点 / USB 共享网络 */
    private fun onLocalNetwork(): Boolean {
        if (getSystemService(ConnectivityManager::class.java) == null) return true
        return localNetwork() != null || hasLocalInterface()
    }

    /** 手机开热点或 USB 共享网络时没有 Wi-Fi/以太网 Network 对象，但有活跃的局域网网卡 */
    private fun hasLocalInterface(): Boolean = runCatching {
        val en = NetworkInterface.getNetworkInterfaces() ?: return false
        while (en.hasMoreElements()) {
            val nif = en.nextElement()
            if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
            val name = nif.name.lowercase()
            if (name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("rmnet") ||
                name.startsWith("ccmni") || name.startsWith("dummy")) continue
            val addrs = nif.inetAddresses
            while (addrs.hasMoreElements()) {
                val a = addrs.nextElement()
                if (a is java.net.Inet4Address && a.isSiteLocalAddress) return true
            }
        }
        false
    }.getOrDefault(false)

    /** Wi-Fi 或有线网（不是 VPN 那层）：局域网的 socket 绑在它上面 */
    private fun localNetwork(): Network? {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return null
        return cm.allNetworks.firstOrNull { n ->
            val caps = cm.getNetworkCapabilities(n) ?: return@firstOrNull false
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        }
    }

    /** 局域网连着时让 Wi-Fi 别省电（省电时延迟会忽然跳到上百毫秒）；断了就放开 */
    private fun holdWifi(on: Boolean) {
        if (Build.VERSION.SDK_INT < 29) return
        synchronized(this) {
            if (on) {
                val lock = wifiLock ?: runCatching {
                    getSystemService(WifiManager::class.java)?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "SuanNIAO:lan")
                        ?.apply { setReferenceCounted(false) }
                }.getOrNull()
                wifiLock = lock
                runCatching { lock?.acquire() }
            } else {
                runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
            }
        }
    }

    /**
     * 扫到了电脑上的二维码：去配对，成了就记下这台电脑，局域网马上用它连。结果通过 onPairResult 告诉界面。
     * quietFail：同时在扫码蓝牙配对，局域网连不上（多半不在同一个网络）就不报错
     */
    fun pairWith(qr: LanQr, quietFail: Boolean = false) {
        if (!running) startLoop()
        thread(name = "lan-pair", isDaemon = true) {
            var lastError: Exception? = null
            // 同一台电脑重新扫码：带上原来的编号和令牌，电脑把旧记录换掉，不在手机列表里多出一条
            val prev = Computers.load(this).byId(qr.pc)?.lan?.let { old ->
                LanSecure.open(this, old.sealedToken)?.let { old.phoneId to it }
            }
            for (addr in qr.addrs) {
                try {
                    val s = LanSecure.connect(addr, qr.port, qr.fp, PAIR_CONNECT_TIMEOUT_MS, localNetwork())
                    val paired = try {
                        LanSecure.pair(s, qr.code, phoneName(), modelName(), prev)
                    } finally {
                        runCatching { s.close() }
                    }
                    if (paired.pcId != qr.pc) throw LanAuthException("protocol")
                    val sealed = LanSecure.seal(this, paired.token)
                    // 记在这台电脑上并切过去（原来连着别的电脑就断开，见 applyTarget）。手机已经和它蓝牙配对过的话，蓝牙也连它
                    Computers.attachLan(this, LanBinding(qr.pc, qr.name, qr.addrs, qr.port, qr.fp, paired.phoneId, sealed, lastAddr = addr), bondedBt(qr.bt))
                    lanConn?.takeIf { it.pcId == qr.pc }?.close(intentional = true) // 同一台重新扫码：用新凭证重连
                    retryNow()
                    lanLog("扫码绑定成功：${qr.name}（$addr）")
                    main.post { listener?.onPairResult(true, "已绑定「${qr.name}」，以后在同一个网络里会自动连上") }
                    return@thread
                } catch (e: LanAuthException) {
                    lanLog("扫码绑定被拒绝：${e.reason}")
                    lastError = e
                    if (e.reason == "badCode") break
                } catch (e: Exception) {
                    Log.w(TAG, "pair $addr: ${e.message ?: e.javaClass.simpleName}")
                    lanLog("扫码绑定连 $addr 失败：${e.message ?: e.javaClass.simpleName}")
                    lastError = e
                }
            }
            val message = when {
                (lastError as? LanAuthException)?.reason == "badCode" -> "二维码过期了或者已经用过：在电脑上重新点「显示二维码」再扫"
                !onLocalNetwork() -> "手机没连 Wi-Fi：连上和电脑同一个网络再扫"
                else -> "连不上这台电脑：手机和电脑要连着同一个网络；也看看电脑的防火墙有没有拦住蒜鸟"
            }
            if (quietFail) lanLog("扫码绑定没成（同时在蓝牙配对，不报错）：$message")
            else main.post { listener?.onPairResult(false, message) }
        }
    }

    // ───────── 扫码蓝牙配对的口令 ─────────

    /**
     * 扫码配对好了 address 这台电脑：下次蓝牙连上它时，hello 里带上二维码里的配对码（btc），电脑核对过才算配对成功。
     * 现在就用蓝牙连着它（同一台电脑重新扫码）就马上发
     */
    fun setBtPairCode(address: String, code: String) {
        saveBtPairCode(this, address, code)
        val c = btConn
        if (c != null && address.equals(this.address, ignoreCase = true)) {
            write(c, JSONObject().put("t", "btpair").put("c", code).toString())
            clearBtPairCode()
        }
    }

    /** 要带给现在这台电脑的口令：扫码 10 分钟内、扫的就是这台才有 */
    private fun btPairCode(): String? {
        val o = runCatching { JSONObject(getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_BT_PAIR, null) ?: return null) }.getOrNull() ?: return null
        if (System.currentTimeMillis() - o.optLong("at") > 10 * 60_000L) return null
        return o.optString("code").takeIf { it.isNotEmpty() && o.optString("addr").equals(address, ignoreCase = true) }
    }

    private fun clearBtPairCode() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().remove(KEY_BT_PAIR).apply()
    }

    /** 二维码里的蓝牙地址，手机已经和它配对过才算 */
    @SuppressLint("MissingPermission")
    private fun bondedBt(address: String?): String? {
        if (address == null || !hasBluetoothPermission()) return null
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return null
        return address.takeIf { runCatching { adapter.getRemoteDevice(it).bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false) }
    }

    /**
     * 局域网的事记在 Android/data/dev.suanniao/files/lan.log（带时间，满 256 KB 换一个文件）：
     * 用户说「断了连不上」时能看到当时发生了什么
     */
    private fun lanLog(msg: String) {
        val line = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date()) + "  " + msg + "\n"
        runCatching {
            synchronized(lanLogLock) {
                val dir = getExternalFilesDir(null) ?: return@runCatching
                val f = java.io.File(dir, "lan.log")
                if (f.length() > 256 * 1024) f.renameTo(java.io.File(dir, "lan.log.1"))
                f.appendText(line)
            }
        }
    }

    private val lanLogLock = Any()

    private fun linkLost() {
        files.onLinkLost()
        main.post { onDisconnected() }
    }

    private fun onDisconnected() {
        // 暂停 / 恢复的请求随连接一起没了（另一条还连着就不算）
        if (pendingEnabled != null && !connected) {
            pendingEnabled = null
            main.removeCallbacks(enableTimeout)
        }
    }

    /** 手机的名字：蓝牙名（比如「少爷的mi13」），拿不到用设备名，再不行用型号 */
    @SuppressLint("MissingPermission")
    private fun phoneName(): String {
        if (hasBluetoothPermission()) {
            runCatching { getSystemService(BluetoothManager::class.java)?.adapter?.name }.getOrNull()
                ?.takeIf { it.isNotBlank() }?.let { return it }
        }
        runCatching { Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()
            ?.takeIf { it.isNotBlank() }?.let { return it }
        return Build.MODEL
    }

    /** 机型名：小米的 Build.MODEL 是「2211133C」这种代号，系统属性里有「Xiaomi 13」这样的正式名字 */
    private fun modelName(): String =
        runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
                .invoke(null, "ro.product.marketname") as String
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: Build.MODEL

    /** lan：扫码绑定时电脑给的手机编号，电脑靠它认出蓝牙、局域网连上来的是不是同一部手机 */
    private fun hello() = JSONObject()
        .put("t", "hello")
        .put("device", phoneName())
        .put("model", modelName())
        .put("app", BuildConfig.VERSION_NAME)
        .put("lan", LanBinding.load(this)?.takeUnless { it.revoked }?.phoneId)

    private fun readLoop(c: Conn) {
        val reader = BufferedReader(InputStreamReader(c.input, Charsets.UTF_8))
        while (true) {
            val line = reader.readLine() ?: return
            c.awaitSince = 0L
            val msg = runCatching { JSONObject(line) }.getOrNull() ?: continue
            when (msg.optString("t")) {
                "pong" -> {
                    // 两条连接都发心跳（电脑从收到的那条回）；延迟只记现在发消息走的那条
                    if (c === active()) recordRtt(SystemClock.elapsedRealtime() - msg.optLong("ts"))
                    continue
                }
                "busy" -> {
                    c.busy = true
                    continue
                }
                "hello" -> {
                    val id = msg.optString("pc").ifBlank { null }
                    val host = msg.optString("host").ifBlank { null }
                    c.files = msg.optBoolean("files", false)
                    c.textAck = msg.optBoolean("textAck", false)
                    c.textDel = msg.optBoolean("textDel", false)
                    // 记下这台电脑的编号、名字。蓝牙这台原来和局域网那台记成了同一台、其实不是：拆开，这条蓝牙断开（见 applyTarget）
                    val addr = c.btAddr
                    if (id != null) c.pcId = id
                    if (id != null && !c.lan && addr != null) {
                        Computers.learnBt(this, addr, id, host)
                        if (!addr.equals(Computers.current(this)?.bt, ignoreCase = true)) {
                            // 是另一台电脑（拆出去了）：它的 hello、配置都不要，马上断开
                            if (btConn === c) {
                                btConn = null
                                linkLost()
                                recompute()
                            }
                            c.close(intentional = true)
                            return
                        }
                    }
                    if (id != null && c.lan && host != null) Computers.learnName(this, id, host)
                }
                // 发文件的确认：发送线程在等，不用经过主线程
                "fileAck", "fileDone" -> {
                    files.onReply(msg)
                    continue
                }
                "textAck" -> {
                    inFlightTexts.remove(msg.optLong("id"))
                    continue
                }
            }
            // 蓝牙连的是另一台电脑：它的配置、提示不要（布局会来回跳）；刚切走的那台（还没关掉）也不要
            if (foreign(c) || (c !== btConn && c !== lanConn)) continue
            when (msg.optString("t")) {
                "clipImg" -> ClipSync.postTask {
                    if (ClipSync.enabled(lastConfig)) {
                        ClipSync.imageStart(this, msg)
                        main.post { listener?.onLinkMessage(msg) }
                    }
                }
                "clipImgPart" -> ClipSync.postTask { ClipSync.imagePart(msg) }
                "clipImgCancel" -> ClipSync.postTask {
                    ClipSync.imageCancel(msg)
                    main.post { listener?.onLinkMessage(msg) }
                }
                "clipImgEnd" -> ClipSync.postTask {
                    ClipSync.imageEnd(this, msg)?.let { msg.put("ok", it) }
                    main.post { listener?.onLinkMessage(msg) }
                }
                else -> main.post { onMessage(msg) }
            }
        }
    }

    /** 主线程：先记下服务自己要的（配置、电脑名），再交给界面；界面没开着时配置回执由这里回 */
    private fun onMessage(msg: JSONObject) {
        when (msg.optString("t")) {
            "hello" -> {
                pcHost = msg.optString("host").ifBlank { null }
                pcApp = msg.optString("app").ifBlank { null }
                updateNotification()
            }
            "config" -> {
                lastConfig = msg
                prefs.edit().putString(KEY_CONFIG, msg.toString()).apply()
                val nowPaused = msg.optBoolean("paused", false)
                val changed = nowPaused != paused
                paused = nowPaused
                pendingEnabled?.let { want ->
                    if (nowPaused == !want) {
                        pendingEnabled = null
                        main.removeCallbacks(enableTimeout)
                        listener?.onEnableResult(true, want)
                    }
                }
                if (changed) updateNotification()
                if (listener == null) ackConfig(msg)
            }
            "lan" -> updateLanAddress(msg)
            "clip" -> if (ClipSync.enabled(lastConfig)) ClipSync.receive(this, msg.optString("s"))
        }
        listener?.onLinkMessage(msg)
    }

    /** 电脑说它现在的局域网地址（地址变了、刚连上时发）：是绑定的那台、证书也一样，就记下新地址 */
    private fun updateLanAddress(msg: JSONObject) {
        val list = msg.optJSONArray("addrs") ?: return
        val addrs = (0 until list.length()).map { list.optString(it) }.filter { it.isNotBlank() }
        val port = msg.optInt("port", 0)
        if (addrs.isEmpty() || port !in 1..65535) return
        var changed = false
        Computers.updateLan(this, msg.optString("pc")) { cur ->
            if (cur == null || msg.optString("pc") != cur.pc || msg.optString("fp") != cur.fp) return@updateLan cur
            if (addrs == cur.addrs && port == cur.port) return@updateLan cur
            changed = true
            cur.copy(addrs = addrs, port = port)
        }
        if (changed && lanConn == null) lanKicks.offer(Unit)
    }

    private fun writeLoop() {
        while (!destroyed) {
            val item = outbox.take()
            if (item === WRITER_STOP || destroyed) return
            val line = when (item) {
                is MoveBatch -> synchronized(accLock) {
                    if (openMove === item) openMove = null
                    JSONObject().put("t", "move").put("x", round2(item.x)).put("y", round2(item.y))
                        .put("ts", Math.round(item.t * 100) / 100.0).toString()
                }
                ScrollToken -> synchronized(accLock) {
                    scrollQueued = false
                    val msg = JSONObject().put("t", "scroll").put("x", scrollX).put("y", scrollY)
                    scrollX = 0
                    scrollY = 0
                    msg.toString()
                }
                else -> item.toString()
            }
            val c = route(item as? JSONObject) ?: continue
            write(c, line)
        }
    }

    // ───────── 状态和通知 ─────────

    private fun setBt(phase: Phase) {
        btPhase = phase
        recompute()
    }

    private fun setLan(phase: LanPhase, name: String?) {
        lanPhase = phase
        if (name != null) lanPcName = name
        recompute()
    }

    /**
     * 两条连接合成一个状态给界面和通知：有一条连着就是已连接（名字用局域网那台）；
     * 都没连着时，蓝牙用不了（没选电脑、没权限、蓝牙关着）而局域网绑定过，就报局域网的情况
     */
    @Synchronized
    private fun recompute() {
        val lanOn = lanConn != null
        val btOn = btConn != null
        connected = lanOn || btOn
        if (!running) return
        val lanUsable = lanPhase == LanPhase.CONNECTING || lanPhase == LanPhase.WAITING || lanPhase == LanPhase.CONNECTED
        val btUnusable = btPhase == Phase.NO_DEVICE || btPhase == Phase.NO_PERMISSION || btPhase == Phase.BT_OFF || btPhase == Phase.OFF
        val (phase, pc) = when {
            lanOn -> Phase.CONNECTED to (targetName ?: lanPcName)
            btOn -> Phase.CONNECTED to (targetName ?: deviceName)
            !lanUsable -> btPhase to (targetName ?: deviceName)
            btUnusable -> (if (lanPhase == LanPhase.CONNECTING) Phase.CONNECTING else Phase.WAITING) to (targetName ?: lanPcName)
            else -> (if (btPhase == Phase.CONNECTING || lanPhase == LanPhase.CONNECTING) Phase.CONNECTING else Phase.WAITING) to (targetName ?: deviceName ?: lanPcName)
        }
        setPhase(phase, pc, lanOn, btOn)
    }

    private fun setPhase(phase: Phase, pc: String?, lan: Boolean = false, bt: Boolean = false) {
        val old = status
        if (old.phase == phase && old.pcName == pc && old.lan == lan && old.bt == bt) return
        val s = Status(phase, pc, lan, bt)
        status = s
        updateNotification()
        main.post { listener?.onLinkStatus(s) }
    }

    /** 电脑的名字：「我的电脑」里记的（用户改过名就是改的），没有就用电脑 hello 里说的、局域网绑定时的名字、蓝牙名 */
    fun pcLabel(): String? = targetName ?: pcHost ?: (if (lanConn != null) lanPcName else null) ?: deviceName ?: lanPcName

    private fun notificationText(): String = when (status.phase) {
        Phase.CONNECTED -> "已连接 · ${pcLabel() ?: "电脑"}" + (status.via?.let { " · $it" } ?: "") + if (paused) " · 按键已暂停" else ""
        Phase.CONNECTING -> "正在连接…"
        Phase.WAITING -> "未连接电脑 · 正在重试"
        Phase.NO_DEVICE -> "还没选电脑"
        Phase.NO_PERMISSION -> "需要「附近的设备」权限"
        Phase.BT_OFF -> "手机蓝牙没开"
        Phase.OFF -> "已断开"
    }

    private fun updateNotification() {
        if (!foreground) return
        getSystemService(NotificationManager::class.java).notify(NOTIFY_ID, buildNotification())
    }

    /** 通知上临时显示一句话（界面没开着时用），4 秒后恢复 */
    private fun showNote(text: String) {
        noteOverride = text
        updateNotification()
        main.postDelayed({
            if (noteOverride == text) {
                noteOverride = null
                updateNotification()
            }
        }, 4000)
    }

    private fun actionIntent(action: String): PendingIntent {
        val intent = Intent(this, LinkService::class.java).setAction(action)
        return PendingIntent.getForegroundService(this, action.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(this, 0, launchIntent(this), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_pad)
            .setContentTitle("蒜鸟")
            .setContentText(noteOverride ?: sendingNote ?: notificationText())
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
        if (status.connected) {
            val resume = paused
            b.addAction(Notification.Action.Builder(null as Icon?, if (resume) "恢复按键" else "暂停按键", actionIntent(if (resume) ACTION_RESUME else ACTION_PAUSE)).build())
        }
        if (sendingNote != null) {
            b.addAction(Notification.Action.Builder(null as Icon?, "取消发送", actionIntent(ACTION_CANCEL_FILES)).build())
        }
        b.addAction(Notification.Action.Builder(null as Icon?, "断开", actionIntent(ACTION_DISCONNECT)).build())
        return b.build()
    }

    private fun round2(v: Double) = (v * 100).roundToInt() / 100.0

    companion object {
        // 日志标签、偏好文件名是改名前起的，不改（改了偏好文件名，选过的电脑、菜单里的设置都会丢）
        const val TAG = "SuanNIAO"
        const val PREFS = "suanniao"
        /** 扫码蓝牙配对后要带给电脑的口令：{addr, code, at} */
        private const val KEY_BT_PAIR = "bt_pair_code"

        /** 服务还没连上界面时用：先存着，下次蓝牙连上这台电脑时带上 */
        fun saveBtPairCode(context: Context, address: String, code: String) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_BT_PAIR, JSONObject().put("addr", address).put("code", code).put("at", System.currentTimeMillis()).toString())
                .apply()
        }
        /** 电脑推来的最新配置（服务和界面共用） */
        const val KEY_CONFIG = "layout_config"
        const val EXTRA_ADDRESS = "address"
        const val ACTION_PAUSE = "dev.suanniao.PAUSE"
        const val ACTION_RESUME = "dev.suanniao.RESUME"
        const val ACTION_DISCONNECT = "dev.suanniao.DISCONNECT"
        const val ACTION_CANCEL_FILES = "dev.suanniao.CANCEL_FILES"
        private const val CHANNEL = "link"
        private const val NOTIFY_ID = 1
        /** 请求暂停 / 恢复后最多等这么久电脑推来新配置 */
        private const val ENABLE_TIMEOUT_MS = 4000L
        private val WRITER_STOP = Any()
        /** 局域网每个地址连接 + 握手最多等多久；扫码配对时多给一点 */
        private const val LAN_CONNECT_TIMEOUT_MS = 2500
        private const val PAIR_CONNECT_TIMEOUT_MS = 4000
        /** 局域网发了心跳这么久没收到任何回音就当断了（亮屏时每秒一次心跳，正常几毫秒就回） */
        private const val LAN_DEAD_MS = 4500L
        /** 回到前台、亮屏、解冻以后：局域网 2 秒没回音就当断了 */
        private const val LAN_WAKE_CHECK_MS = 2000L
        /** 两次心跳（每秒一次）隔了这么久：进程被冻结过 */
        private const val THAW_GAP_MS = 3000L
        /** 电脑说正连着另一部手机：隔久一点再试，别和那部来回抢 */
        private const val BUSY_BACKOFF_MS = 30_000L
        /** 亮屏重连退避上限（10 秒）；息屏时大幅拉长到 60 秒～5 分钟省电（亮屏/Wi-Fi 恢复会立刻唤醒） */
        internal const val MAX_BACKOFF_SCREEN_ON_MS = 10_000L
        internal const val SCREEN_OFF_BACKOFF_MIN_MS = 60_000L
        internal const val MAX_BACKOFF_SCREEN_OFF_MS = 5 * 60_000L

        internal fun computeBackoff(current: Long, screenOn: Boolean): Pair<Long, Long> {
            return if (screenOn) {
                val wait = current.coerceAtLeast(1000L)
                val next = if (current >= BUSY_BACKOFF_MS) MAX_BACKOFF_SCREEN_ON_MS else minOf(wait * 2, MAX_BACKOFF_SCREEN_ON_MS)
                wait to next
            } else {
                val wait = maxOf(current, SCREEN_OFF_BACKOFF_MIN_MS).coerceAtMost(MAX_BACKOFF_SCREEN_OFF_MS)
                val next = minOf(wait * 2, MAX_BACKOFF_SCREEN_OFF_MS)
                wait to next
            }
        }

        /** 按发送顺序把多条未送达的 (del, text) 合成一段干净文字，避免退格改写后的前后两版重复暂存 */
        internal fun mergeRescuedText(edits: List<Pair<Int, String>>): String {
            val sb = StringBuilder()
            for ((del, text) in edits) {
                var toRemove = del
                while (toRemove > 0 && sb.isNotEmpty()) {
                    val lastIdx = sb.length - 1
                    val removeChars = if (lastIdx > 0 && Character.isLowSurrogate(sb[lastIdx]) && Character.isHighSurrogate(sb[lastIdx - 1])) 2 else 1
                    sb.setLength(sb.length - removeChars)
                    toRemove--
                }
                if (text.isNotEmpty()) sb.append(text)
            }
            return sb.toString()
        }
        /** 和电脑端 link.rs 里的 SERVICE_UUID 一致。 */
        val SERVICE_UUID: UUID = UUID.fromString("5f6a1c2e-8b3d-4e7f-9a10-2b3c4d5e6f70")

        /** 和桌面图标一样的 Intent：主界面是 singleTask，从通知点回来不会叠出第二个界面 */
        fun launchIntent(context: Context): Intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setClass(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
    }
}
