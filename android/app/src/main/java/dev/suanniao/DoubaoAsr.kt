package dev.suanniao

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusEncoder
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.log10

/**
 * 豆包云端语音识别（菜单里的「豆包识别 · 最准」）：蒜鸟自己录音，Opus 编码后经 wss 发到豆包输入法的识别服务，边说边出字。
 *
 * 不是官方开放的接口：协议是从豆包输入法（Android 1.5.3 / PC 0.9.3）抓包、反编译看来的，
 * 笔记在 xiaomi13\reverse\豆包ASR协议笔记.md。要点：
 * - 每台手机第一次用时向字节的设备注册接口要一个 device_id，存在本机（卸载就没了，重装再要一个）；
 * - appKey 用豆包输入法客户端里写死的那个，所有安装都一样；不登录账号，不带 x-tt-token；
 * - 一次按住 = 一个会话：StartTask → StartSession → TaskRequest（20 ms 一包 Opus，带序号）× N → FinishSession。
 *
 * 用不了就退回本地模型（fallback）：没有网、注册不上、3 秒内连不上、中途断了、服务器报错、说完 4 秒还没最终结果。
 * 录到的声音从按下那一刻起全留着，退回时从头交给本地模型识别（LocalAsr.Dictation 的 external 模式），一个字都不丢；
 * 已经打到电脑上的字由 VoiceButton 按差异退格重打。
 */
object DoubaoAsr {
    /** 豆包用不了、手机上也没有本地模型（界面认这句，换成带「下载」按钮的提示） */
    const val NO_LOCAL_MODEL = "豆包连不上，手机上也没有本地模型"

    private const val TAG = LinkService.TAG
    private const val WS_URL = "wss://frontier-audio-ime-ws.doubao.com/ocean/api/v1/ws"
    private const val REGISTER_URL = "https://log.snssdk.com/service/2/device_register/"
    /** 豆包输入法的应用号和识别用的 appKey（客户端里写死的，所有安装都一样） */
    private const val AID = 401734
    private const val APP_KEY = "OrnqKvSSrs"
    /** 自报的豆包输入法版本（Android 1.5.3） */
    private const val VERSION_CODE = 100503008
    private const val VERSION_NAME = "1.5.3"

    private const val SAMPLE_RATE = LocalAsr.SAMPLE_RATE
    private const val FRAME = 320                 // 20 ms 一包
    private const val CONNECT_TIMEOUT_MS = 5000L  // 按下后这么久还没开始会话就退回本地（给校园网/弱网抖动留余量）
    private const val FINAL_TIMEOUT_MS = 4000L    // 说完后这么久还没最终结果就收尾或退回本地
    /** 一次按住里豆包自己结束会话（手还按着、锁定中）最多接着开几次新会话；再多就当它用不了 */
    private const val MAX_CONTINUES = 20
    /** 上一个会话不到这么多包（1 秒）就被结束了：不是时长到了，是出了问题，不再接着开 */
    private const val MIN_SESSION_PACKETS = 50
    /** 退回本地识别的音频缓存上限（60 秒，约 1.9 MB）：超过不再攒整段音频防长录音 OOM */
    private const val MAX_FALLBACK_SAMPLES = SAMPLE_RATE * 60
    /** 中途退回本地时，云端已有这么多字就保留作已定稿前缀，只把后续音频交给本地识别，避免从 t=0 重放导致整段退格擦除 */
    internal const val PRESERVE_CLOUD_MIN_CHARS = 6
    private const val PREFS = "doubao_asr"
    private const val KEY_DEVICE = "device_id"

    private val main = Handler(Looper.getMainLooper())
    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // 豆包是国内服务：绕过系统 HTTP 代理（如 Clash 127.0.0.1:7890），避免代理抖动拖慢或掐断 WebSocket
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
    }
    private val registerLock = Any()
    @Volatile private var registering = false

    private val userAgent: String
        get() = "com.bytedance.android.doubaoime/$VERSION_CODE (Linux; U; Android ${Build.VERSION.RELEASE}; zh_CN; ${Build.MODEL}; " +
            "Build/${Build.ID}; Cronet/TTNetVersion:94cf429a 2025-11-17 QuicVersion:1f89f732 2025-05-08)"

    // ───────── 设备号 ─────────

    fun deviceId(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_DEVICE, null)

    /** 选了豆包识别时调：还没有设备号就在后台注册一个（只注册一次，存在本机） */
    fun ensureRegistered(context: Context) {
        if (deviceId(context) != null || registering || !networkUp(context)) return
        val app = context.applicationContext
        thread(name = "doubao-register", isDaemon = true) { runCatching { register(app) } }
    }

    /** 拿设备号：没有就当场注册（阻塞，别在主线程） */
    private fun register(context: Context): String = synchronized(registerLock) {
        deviceId(context)?.let { return it }
        registering = true
        try {
            val cdid = UUID.randomUUID().toString()
            val openudid = ByteArray(8).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
            val dm = context.resources.displayMetrics
            val resolution = "${dm.widthPixels}*${dm.heightPixels}"
            val dpi = dm.densityDpi.toString()
            val header = JSONObject()
                .put("device_id", 0).put("install_id", 0)
                .put("aid", AID).put("app_name", "oime")
                .put("version_code", VERSION_CODE).put("version_name", VERSION_NAME)
                .put("manifest_version_code", VERSION_CODE).put("update_version_code", VERSION_CODE)
                .put("channel", "official").put("package", "com.bytedance.android.doubaoime")
                .put("device_platform", "android").put("os", "android")
                .put("os_api", Build.VERSION.SDK_INT.toString()).put("os_version", Build.VERSION.RELEASE)
                .put("device_type", Build.MODEL).put("device_brand", Build.BRAND).put("device_model", Build.MODEL)
                .put("resolution", resolution).put("dpi", dpi)
                .put("language", "zh").put("timezone", 8).put("access", "wifi")
                .put("rom", Build.DISPLAY).put("rom_version", Build.DISPLAY)
                .put("openudid", openudid).put("clientudid", UUID.randomUUID().toString()).put("cdid", cdid)
                .put("region", "CN").put("tz_name", "Asia/Shanghai").put("tz_offset", 28800)
                .put("sim_region", "cn").put("carrier_region", "cn")
                .put("cpu_abi", Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a")
                .put("build_serial", "unknown").put("not_request_sender", 0)
                .put("sig_hash", "").put("google_aid", "").put("mc", "").put("serial_number", "")
            val body = JSONObject().put("magic_tag", "ss_app_log").put("header", header)
                .put("_gen_time", System.currentTimeMillis())
            val url = REGISTER_URL.toHttpUrl().newBuilder().apply {
                listOf(
                    "device_platform" to "android", "os" to "android", "ssmix" to "a",
                    "_rticket" to System.currentTimeMillis().toString(), "cdid" to cdid, "channel" to "official",
                    "aid" to AID.toString(), "app_name" to "oime", "version_code" to VERSION_CODE.toString(),
                    "version_name" to VERSION_NAME, "manifest_version_code" to VERSION_CODE.toString(),
                    "update_version_code" to VERSION_CODE.toString(), "resolution" to resolution, "dpi" to dpi,
                    "device_type" to Build.MODEL, "device_brand" to Build.BRAND, "language" to "zh",
                    "os_api" to Build.VERSION.SDK_INT.toString(), "os_version" to Build.VERSION.RELEASE, "ac" to "wifi",
                ).forEach { (k, v) -> addQueryParameter(k, v) }
            }.build()
            val req = Request.Builder().url(url).header("User-Agent", userAgent)
                .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val j = JSONObject(text)
                val did = j.optString("device_id_str").ifEmpty { j.optLong("device_id").toString() }
                if (did.isEmpty() || did == "0") error("没拿到设备号")
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_DEVICE, did).apply()
                Log.i(TAG, "豆包识别：注册了设备号 $did")
                did
            }
        } finally {
            registering = false
        }
    }

    /** 手机现在有能上网的网络（不强求 VALIDATED：校园网/VPN 环境下系统探测常丢该标记，实际通不通交给建连本身） */
    fun networkUp(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /** 前一个会话的字接上新会话的：前面没以标点结尾就补个逗号（两边都是英文、数字时补空格） */
    internal fun join(a: String, b: String): String {
        if (a.isEmpty() || b.isEmpty()) return a + b
        val x = a.last()
        if (!x.isLetterOrDigit()) return a + b
        return if (x.code < 128 && b.first().code < 128) "$a $b" else "$a，$b"
    }

    /** 中途退回本地识别时，是否保留云端已识别文字作为定稿前缀，只对后续录音跑本地识别 */
    internal fun shouldPreserveCloudPrefix(cloudText: String, fallbackOverflow: Boolean): Boolean =
        cloudText.isNotEmpty() && (fallbackOverflow || cloudText.codePointCount(0, cloudText.length) >= PRESERVE_CLOUD_MIN_CHARS)

    /** 将保留的云端前缀与本地识别续写结果拼接起来 */
    internal fun joinLocalFallback(prefix: String, localText: String, finished: Boolean): String {
        if (prefix.isEmpty()) return localText
        if (localText.isEmpty()) return if (finished) LocalAsr.withEnding(prefix) else prefix
        return join(prefix, localText)
    }

    // ───────── protobuf（只有两种消息，手写） ─────────

    /** AsrRequest：2 token · 3 "ASR" · 5 方法 · 6 JSON · 7 音频 · 8 request_id · 9 帧序号 */
    internal fun request(method: String, rid: String, token: String? = null, payload: String? = null, audio: ByteArray? = null, seq: Int = 0): ByteString {
        val o = ByteArrayOutputStream()
        fun varint(v0: Long) {
            var v = v0
            while (v and 0x7FL.inv() != 0L) { o.write(((v and 0x7F) or 0x80).toInt()); v = v ushr 7 }
            o.write(v.toInt())
        }
        fun bytes(field: Int, b: ByteArray) { varint(((field shl 3) or 2).toLong()); varint(b.size.toLong()); o.write(b) }
        token?.let { bytes(2, it.toByteArray()) }
        bytes(3, "ASR".toByteArray())
        bytes(5, method.toByteArray())
        payload?.let { bytes(6, it.toByteArray()) }
        audio?.let { bytes(7, it) }
        bytes(8, rid.toByteArray())
        if (seq != 0) { varint((9 shl 3).toLong()); varint(seq.toLong()) }
        return o.toByteArray().toByteString()
    }

    /** AsrResponse：4 消息类型 · 5 状态码 · 6 状态说明 · 7 结果 JSON */
    internal class Reply(val type: String, val code: Long, val message: String, val json: String)

    internal fun parse(b: ByteArray): Reply {
        var i = 0
        var type = ""; var code = 0L; var message = ""; var json = ""
        fun varint(): Long {
            var r = 0L; var s = 0
            while (true) {
                if (i >= b.size || s >= 64) error("坏的回复")
                val c = b[i++].toInt() and 0xFF
                r = r or ((c and 0x7F).toLong() shl s)
                if (c < 0x80) return r
                s += 7
            }
        }
        while (i < b.size) {
            val key = varint()
            val field = (key ushr 3).toInt()
            when ((key and 7).toInt()) {
                0 -> varint().let { if (field == 5) code = it }
                1 -> {
                    if (i + 8 > b.size) error("坏的回复")
                    i += 8
                }
                5 -> {
                    if (i + 4 > b.size) error("坏的回复")
                    i += 4
                }
                2 -> {
                    val len = varint()
                    if (len < 0 || len > b.size - i) error("坏的回复")
                    val n = len.toInt()
                    val s = String(b, i, n, Charsets.UTF_8)
                    i += n
                    when (field) { 4 -> type = s; 6 -> message = s; 7 -> json = s }
                }
                else -> error("坏的回复")
            }
        }
        return Reply(type, code, message, json)
    }

    /** StartSession 的参数：照豆包输入法官方客户端抓到的，去掉上传输入历史（context）等不需要的 */
    private fun sessionConfig(did: String): String {
        val extra = JSONObject()
            .put("app_name", "dev.suanniao").put("app_version", VERSION_NAME)
            .put("cell_compress_rate", 8)
            .put("deep_text_format", false) // 不把一段话整理成「1. 2. 3.」列表：打到编辑器里会整段重打
            .put("device_platform", "android").put("did", did)
            .put("disable_user_words", false).put("enable_asr_format", false)
            .put("enable_asr_threepass", true).put("enable_asr_twopass", true)
            .put("enable_print_chinese", false).put("enable_text_filter", true)
            .put("format_space_at_newline", true).put("input_mode", "tool")
            .put("remove_space_between_han_eng", false).put("remove_space_between_han_num", false)
            .put("s2a_send_enable", false).put("show_punc_type", 3)
            .put("strong_ddc", false).put("use_twopass_retry", true)
        return JSONObject()
            .put("audio_info", JSONObject().put("channel", 1).put("format", "speech_opus").put("sample_rate", SAMPLE_RATE))
            .put("enable_punctuation", true)
            .put("enable_speech_rejection", false)
            .put("lang", "zh")
            .put("extra", extra)
            .toString()
    }

    // ───────── 一次按住（或锁定）的识别 ─────────

    /**
     * 回调都在主线程（和 LocalAsr.Dictation 一样）。fallback = 用不了豆包时改用的本地模型（null = 没有，只能报错）。
     * wav 不为空时（调试用）不录音，按实际速度把这个文件当麦克风输入。
     */
    class Dictation(
        context: Context,
        private val fallback: LocalAsr.Model?,
        private val listener: LocalAsr.Listener,
        private val wav: File? = null,
    ) : LocalAsr.Dictating {
        private val app = context.applicationContext
        private val lock = Any()
        @Volatile private var stopping = false
        @Volatile private var cancelled = false
        private var finished = false          // onDone 已经报了
        private var micError: String? = null
        private var micEnded = false
        @Volatile private var hadAudio = false

        /** 从按下起录到的全部声音（上限 60 秒；退回本地后和超过上限时立刻释放） */
        private val recorded = ArrayList<ShortArray>()
        private var recordedSamples = 0
        private var fallbackOverflow = false
        private var local: LocalAsr.Dictation? = null

        // 云端这一路
        private var rid = newRid()
        private val io = Executors.newSingleThreadExecutor()   // 编码、发送保持顺序
        @Volatile private var ws: WebSocket? = null
        /** 第几个连接：豆包自己结束会话后会接着开新的，旧连接晚到的消息、断开都不算数 */
        @Volatile private var generation = 0
        private var did = ""
        /** 前面几个会话（豆包自己结束了的）认出的文字：新会话的字接在它后面 */
        private var base = ""
        private var continues = 0
        private var sessionPackets = 0
        private var sessionUp = false
        private val pending = ArrayList<ByteArray>()            // 会话开始前编好的包
        private var seq = 0
        private var finishSent = false
        @Volatile private var cloudText = ""
        @Volatile private var finalText: String? = null
        private val pcm = ShortArray(FRAME)
        private var pcmFill = 0
        private var encoder = newEncoder()
        private val opusOut = ByteArray(1500)
        private var startedAt = 0L

        private val connectTimeout = Runnable { fallBack("连不上豆包，改用本地识别") }
        private val finalTimeout = Runnable {
            post {
                if (local != null || finished) return@post
                val keep = finalText ?: cloudText
                if (keep.isNotEmpty()) {
                    Log.w(TAG, "豆包识别：等最终结果超时，保留已有云端结果（${keep.length} 字）")
                    done(keep)
                } else {
                    fallBack("豆包太久没回，改用本地识别")
                }
            }
        }

        override fun start() {
            startedAt = SystemClock.uptimeMillis()
            main.post { if (!cancelled) listener.onReady() } // 马上能说：连上之前录到的声音先攒着
            thread(name = "doubao-mic", isDaemon = true) { if (wav != null) replay(wav) else record() }
            if (!networkUp(app)) return fallBack("没有网络，改用本地识别")
            main.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
            post {
                val did = deviceId(app) ?: runCatching { register(app) }.getOrElse {
                    Log.w(TAG, "豆包识别：注册设备号失败", it)
                    return@post fallBack("豆包识别还没准备好，改用本地识别")
                }
                // 注册慢、这期间已经退回本地或者报了结果：不再连（连了也没人关）
                if (synchronized(lock) { cancelled || finished || local != null }) return@post
                connect(did)
            }
        }

        override fun finish() {
            stopping = true
        }

        override fun cancel() {
            synchronized(lock) {
                cancelled = true
                stopping = true
                recorded.clear()
                recordedSamples = 0
                local?.cancel()
            }
            main.removeCallbacks(connectTimeout)
            main.removeCallbacks(finalTimeout)
            closeCloud()
        }

        // ── 录音 ──

        @SuppressLint("MissingPermission") // 按下时 VoiceButton 已经确认有麦克风权限
        private fun record() {
            var rec: AudioRecord? = null
            try {
                val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                rec = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuffer, SAMPLE_RATE * 2 * 2),
                )
                if (rec.state != AudioRecord.STATE_INITIALIZED) { micError = "麦克风打不开"; return }
                rec.startRecording()
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) { micError = "麦克风被别的应用占用"; return }
                val buf = ShortArray(SAMPLE_RATE / 20) // 50 毫秒
                while (!stopping) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n < 0) { micError = "录音出错（$n）"; break }
                    if (n > 0) audio(buf.copyOf(n))
                }
                while (!cancelled) { // 松手那一刻缓冲里剩下的
                    val n = rec.read(buf, 0, buf.size, AudioRecord.READ_NON_BLOCKING)
                    if (n <= 0) break
                    audio(buf.copyOf(n))
                }
            } catch (e: Exception) {
                micError = "麦克风打不开（${e.message ?: e.javaClass.simpleName}）"
            } finally {
                rec?.let { runCatching { it.stop() }; it.release() }
                audioEnded()
            }
        }

        /** 调试用：16 kHz 16 位单声道 wav，每 0.1 秒喂 0.1 秒 */
        private fun replay(file: File) {
            try {
                val bytes = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
                var at = 12
                while (at + 8 <= bytes.limit() && String(bytes.array(), at, 4, Charsets.US_ASCII) != "data") at += 8 + bytes.getInt(at + 4)
                bytes.position(at + 8)
                val sb = bytes.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                val chunk = ShortArray(SAMPLE_RATE / 10)
                while (!stopping && sb.hasRemaining()) {
                    val n = minOf(chunk.size, sb.remaining())
                    sb.get(chunk, 0, n)
                    audio(chunk.copyOf(n))
                    SystemClock.sleep(100)
                }
            } catch (e: Exception) {
                micError = "读不了 ${file.name}：${e.message}"
            } finally {
                audioEnded()
            }
        }

        /** 录到一段：留底、报音量，交给云端（或已经退回的本地） */
        private fun audio(chunk: ShortArray) {
            hadAudio = true
            reportLevel(chunk)
            val toLocal = synchronized(lock) {
                if (fallback != null && local == null && !fallbackOverflow) {
                    if (recordedSamples + chunk.size <= MAX_FALLBACK_SAMPLES) {
                        recorded += chunk
                        recordedSamples += chunk.size
                    } else {
                        recorded.clear()
                        recordedSamples = 0
                        fallbackOverflow = true
                    }
                }
                local
            }
            if (toLocal != null) toLocal.push(toFloat(chunk)) else post { encode(chunk) }
        }

        private fun audioEnded() {
            val (toLocal, failFast) = synchronized(lock) {
                micEnded = true
                local to (micError != null && !hadAudio && local == null)
            }
            if (toLocal != null) toLocal.endInput(micError)
            else if (failFast) post { done("", micError) }
            else post { flushAndFinish() }
        }

        private fun reportLevel(buf: ShortArray) {
            var sum = 0.0
            var peak = 0
            for (v in buf) {
                val s = v / 32768.0
                sum += s * s
                peak = maxOf(peak, if (v < 0) -v.toInt() else v.toInt())
            }
            val db = 10 * log10(sum / buf.size + 1e-12)
            val level = ((db + 58) / 46).toFloat().coerceIn(0f, 1f)
            main.post { if (!cancelled) listener.onLevel(level, peak >= 31785) }
        }

        // ── 云端 ──

        private fun post(block: () -> Unit) {
            try { io.execute(block) } catch (_: RejectedExecutionException) {}
        }

        private fun connect(did: String) {
            this.did = did
            val gen = ++generation
            val req = Request.Builder().url("$WS_URL?aid=$AID&device_id=$did")
                .header("User-Agent", userAgent)
                .header("proto-version", "v2")
                .header("x-custom-keepalive", "true")
                .build()
            val sessionRid = rid
            val socket = http.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (gen != generation) return
                    webSocket.send(request("StartTask", sessionRid, token = APP_KEY))
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (gen != generation) return
                    val r = runCatching { parse(bytes.toByteArray()) }.getOrNull() ?: return
                    when (r.type) {
                        "TaskStarted" -> webSocket.send(request("StartSession", sessionRid, token = APP_KEY, payload = sessionConfig(did)))
                        "SessionStarted" -> {
                            main.removeCallbacks(connectTimeout)
                            Log.i(TAG, "豆包识别：会话开始，用时 ${SystemClock.uptimeMillis() - startedAt} ms")
                            post {
                                if (gen != generation) return@post
                                sessionUp = true
                                pending.forEach(::sendAudio)
                                pending.clear()
                                if (finishSent) sendFinish()
                            }
                        }
                        "SessionFinished" -> post {
                            if (gen != generation) return@post
                            // 还在录音（手按着、锁定中）豆包就结束了会话：多半是一次会话有时长上限，接着开一个，字接在后面
                            if (finishSent) done(finalText ?: cloudText) else continueSession()
                        }
                        "TaskFailed", "SessionFailed" -> {
                            Log.w(TAG, "豆包识别：${r.type} ${r.code} ${r.message}")
                            post {
                                if (gen != generation || local != null || finished) return@post
                                val keep = finalText ?: cloudText
                                if (finishSent && keep.isNotEmpty()) done(keep)
                                else fallBack("豆包识别出错，改用本地识别")
                            }
                        }
                        else -> if (r.json.isNotEmpty()) result(gen, r.json)
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (gen != generation) return
                    Log.w(TAG, "豆包识别：连接失败 ${t.javaClass.simpleName}: ${t.message} ${response?.code ?: ""}")
                    post {
                        if (gen != generation || local != null || finished) return@post
                        val keep = finalText ?: cloudText
                        if (finishSent && keep.isNotEmpty()) {
                            Log.w(TAG, "豆包识别：收尾阶段断开，保留已有云端结果（${keep.length} 字）")
                            done(keep)
                        } else {
                            fallBack("豆包连接断了，改用本地识别")
                        }
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    post {
                        if (gen != generation || local != null || finished) return@post
                        val keep = finalText ?: cloudText
                        if (finishSent) {
                            if (keep.isNotEmpty()) done(keep)
                            else fallBack("豆包连接断了，改用本地识别")
                        } else if (code == 1000 && sessionPackets >= MIN_SESSION_PACKETS && continues < MAX_CONTINUES) {
                            continueSession()
                        } else {
                            fallBack("豆包连接断了，改用本地识别")
                        }
                    }
                }
            })
            val stale = synchronized(lock) {
                if (cancelled || finished || local != null || gen != generation) {
                    true
                } else {
                    ws = socket
                    false
                }
            }
            if (stale) socket.close(1000, null)
        }

        /**
         * 豆包在录音还没结束时结束了会话（在 io 线程）：把到现在的字记成 base，换个新连接、新会话接着识别，
         * 新会话开始前录到的声音照样先攒着。上一个会话太短、接着开了太多次，就当豆包用不了（退回本地，从头识别）
         */
        private fun continueSession() {
            if (local != null || finished) return
            if (sessionPackets < MIN_SESSION_PACKETS || continues >= MAX_CONTINUES) {
                Log.w(TAG, "豆包识别：会话提前结束（这一段 $sessionPackets 包，已经接了 $continues 次）")
                return fallBack("豆包识别中断了，改用本地识别")
            }
            continues += 1
            base = finalText ?: cloudText
            finalText = null
            Log.i(TAG, "豆包识别：会话被豆包结束了，接着开第 ${continues + 1} 个（前面 ${base.length} 字）")
            ws?.close(1000, null)
            sessionUp = false
            seq = 0
            sessionPackets = 0
            rid = newRid()
            encoder = newEncoder() // 新会话从头解码
            main.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
            connect(did)
        }

        /** 识别结果：results[0].text 是到现在为止的全部文字；is_interim = false 是最终结果 */
        private fun result(gen: Int, json: String) {
            val first = runCatching { JSONObject(json).optJSONArray("results")?.optJSONObject(0) }.getOrNull() ?: return
            val part = LocalAsr.normalize(first.optString("text"))
            val isFinal = first.has("is_interim") && !first.optBoolean("is_interim", true)
            post {
                if (gen != generation || local != null || finished) return@post
                val text = join(base, part)
                finalText = if (isFinal) text else null // 说话中途也可能有一段「最终」，后面又接着出字
                if (text != cloudText) {
                    cloudText = text
                    main.post { if (!cancelled && !isLocal()) listener.onText(text) }
                }
                if (isFinal && finishSent) done(text)
            }
        }

        private fun encode(chunk: ShortArray) {
            if (local != null) return
            var i = 0
            while (i < chunk.size) {
                val n = minOf(FRAME - pcmFill, chunk.size - i)
                System.arraycopy(chunk, i, pcm, pcmFill, n)
                pcmFill += n; i += n
                if (pcmFill == FRAME) { packet(); pcmFill = 0 }
            }
        }

        private fun packet() {
            val n = encoder.encode(pcm, 0, FRAME, opusOut, 0, opusOut.size)
            val p = opusOut.copyOf(n)
            if (sessionUp) sendAudio(p) else pending += p
        }

        private fun sendAudio(p: ByteArray) {
            seq += 1
            sessionPackets += 1
            ws?.send(request("TaskRequest", rid, payload = "{\"extra\":{},\"timestamp_ms\":${System.currentTimeMillis()}}", audio = p, seq = seq))
        }

        /** 录音结束：补齐最后一包，发 FinishSession，等最终结果 */
        private fun flushAndFinish() {
            if (local != null || finished) return
            if (pcmFill > 0) { java.util.Arrays.fill(pcm, pcmFill, FRAME, 0); packet(); pcmFill = 0 }
            finishSent = true
            if (sessionUp) sendFinish()
            main.postDelayed(finalTimeout, FINAL_TIMEOUT_MS)
        }

        private fun sendFinish() {
            ws?.send(request("FinishSession", rid, token = APP_KEY))
        }

        private fun isLocal() = synchronized(lock) { local != null }

        /** 云端出了最终结果（在 io 线程） */
        private fun done(text: String, micErr: String? = micError) {
            synchronized(lock) {
                if (finished || local != null) return
                finished = true
                recorded.clear()
                recordedSamples = 0
            }
            // 结果报出去以后 VoiceButton 就不再管这一次（不会再调 finish()）：麦克风得自己停，
            // 不然服务器先结束会话（手还按着、锁定中）时会一直录下去
            stopping = true
            main.removeCallbacks(finalTimeout)
            main.removeCallbacks(connectTimeout)
            val final = LocalAsr.withEnding(text)
            val secs = (SystemClock.uptimeMillis() - startedAt) / 1000f
            if (BuildConfig.DEBUG) Log.i(TAG, "豆包识别：$secs 秒，「$final」")
            else Log.i(TAG, "豆包识别：$secs 秒，${final.length} 字")
            // 豆包健康完成：若之前退回过本地模型，60 秒无使用自动释放 ~200 MB
            fallback?.takeIf(LocalAsr::isLoaded)?.let { LocalAsr.releaseLater(LocalAsr.DOUBAO_IDLE_RELEASE_MS) }
            main.post { if (!cancelled) listener.onDone(final, micErr) }
            closeCloud()
        }

        private fun closeCloud() {
            val old = synchronized(lock) { ws.also { ws = null } }
            old?.close(1000, null)
            io.shutdown()
        }

        /**
         * 豆包用不了：退回本地模型。
         * - 刚开始说话、云端字很少时：从 t=0 重放已录音频（60 秒内），不丢字；
         * - 中途已有较多云端文字（或录音超过 60 秒）时：保留云端文字作定稿前缀，只把后续音频送给本地续写，
         *   避免从头重放发出上百次退格抹掉已经打到电脑上的字。
         */
        private fun fallBack(reason: String) {
            main.removeCallbacks(connectTimeout)
            main.removeCallbacks(finalTimeout)
            val model = fallback
            val dictation: LocalAsr.Dictation
            synchronized(lock) {
                if (cancelled || finished || local != null) return
                val keep = finalText?.takeIf { it.isNotEmpty() } ?: cloudText
                val preservePrefix = shouldPreserveCloudPrefix(keep, fallbackOverflow)
                if (model == null || (fallbackOverflow && keep.isEmpty())) {
                    finished = true
                    stopping = true // 同 done()：报了结果就停麦克风
                    recorded.clear()
                    recordedSamples = 0
                    val msg = if (model == null) NO_LOCAL_MODEL else "豆包中途断开，已保留刚才打出的字"
                    main.post { if (!cancelled) listener.onDone(LocalAsr.withEnding(keep), msg) }
                    closeCloud()
                    return
                }
                if (preservePrefix && micEnded) {
                    finished = true
                    stopping = true
                    recorded.clear()
                    recordedSamples = 0
                    val final = LocalAsr.withEnding(keep)
                    Log.i(TAG, "豆包识别：$reason（录音已结束，直接保留已有 ${final.length} 字）")
                    main.post { if (!cancelled) listener.onDone(final, micError) }
                    closeCloud()
                    return
                }
                val prefix = if (preservePrefix) keep else ""
                Log.i(TAG, "豆包识别：$reason${if (prefix.isNotEmpty()) "（保留已识别 ${prefix.length} 字，后续音频交本地续写）" else ""}")
                dictation = LocalAsr.Dictation(model, Relay(prefix), external = true)
                // 只有在没保留云端前缀时才从 t=0 重放已录音频；后续录到的（audio() 也要拿锁）排在后面
                if (!preservePrefix) {
                    recorded.forEach { dictation.push(toFloat(it)) }
                }
                recorded.clear()
                recordedSamples = 0
                if (micEnded) dictation.endInput(micError)
                local = dictation
            }
            closeCloud()
            main.post { if (!cancelled) listener.onFallback(reason) }
            dictation.start()
        }

        /** 退回本地后：本地识别的文字、结果接在保留的云端前缀后面转给 VoiceButton（音量还是这里报） */
        private inner class Relay(private val prefix: String = "") : LocalAsr.Listener {
            override fun onText(text: String) = listener.onText(joinLocalFallback(prefix, text, finished = false))
            override fun onDone(text: String, error: String?) {
                LocalAsr.releaseLater(LocalAsr.DOUBAO_IDLE_RELEASE_MS)
                listener.onDone(joinLocalFallback(prefix, text, finished = true), error)
            }
        }

        private fun toFloat(s: ShortArray) = FloatArray(s.size) { s[it] / 32768f }

        private fun newRid() = "ime_android_" + UUID.randomUUID()

        private fun newEncoder() = OpusEncoder(SAMPLE_RATE, 1, OpusApplication.OPUS_APPLICATION_AUDIO).apply {
            setBitrate(32000)
            setComplexity(5)
        }
    }
}
