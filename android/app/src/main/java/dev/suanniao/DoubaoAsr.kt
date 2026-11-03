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
    private const val CONNECT_TIMEOUT_MS = 3000L  // 按下后这么久还没开始会话就退回本地
    private const val FINAL_TIMEOUT_MS = 4000L    // 说完后这么久还没最终结果就退回本地
    private const val PREFS = "doubao_asr"
    private const val KEY_DEVICE = "device_id"

    private val main = Handler(Looper.getMainLooper())
    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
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

    /** 手机现在有能上网的网络 */
    fun networkUp(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    // ───────── protobuf（只有两种消息，手写） ─────────

    /** AsrRequest：2 token · 3 "ASR" · 5 方法 · 6 JSON · 7 音频 · 8 request_id · 9 帧序号 */
    private fun request(method: String, rid: String, token: String? = null, payload: String? = null, audio: ByteArray? = null, seq: Int = 0): ByteString {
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
    private class Reply(val type: String, val code: Long, val message: String, val json: String)

    private fun parse(b: ByteArray): Reply {
        var i = 0
        var type = ""; var code = 0L; var message = ""; var json = ""
        fun varint(): Long {
            var r = 0L; var s = 0
            while (true) {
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
                1 -> i += 8
                5 -> i += 4
                2 -> {
                    val n = varint().toInt()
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

        /** 从按下起录到的全部声音（退回本地时从头交给本地模型） */
        private val recorded = ArrayList<ShortArray>()
        private var local: LocalAsr.Dictation? = null

        // 云端这一路
        private val rid = "ime_android_" + UUID.randomUUID()
        private val io = Executors.newSingleThreadExecutor()   // 编码、发送保持顺序
        private var ws: WebSocket? = null
        private var sessionUp = false
        private val pending = ArrayList<ByteArray>()            // 会话开始前编好的包
        private var seq = 0
        private var finishSent = false
        private var cloudText = ""
        private var finalText: String? = null
        private val pcm = ShortArray(FRAME)
        private var pcmFill = 0
        private val encoder = OpusEncoder(SAMPLE_RATE, 1, OpusApplication.OPUS_APPLICATION_AUDIO).apply {
            setBitrate(32000)
            setComplexity(5)
        }
        private val opusOut = ByteArray(1500)
        private var startedAt = 0L

        private val connectTimeout = Runnable { fallBack("连不上豆包，改用本地识别") }
        private val finalTimeout = Runnable { fallBack("豆包太久没回，改用本地识别") }

        override fun start() {
            startedAt = SystemClock.uptimeMillis()
            main.post { if (!cancelled) listener.onReady() } // 马上能说：连上之前录到的声音先攒着
            thread(name = "doubao-mic", isDaemon = true) { if (wav != null) replay(wav) else record() }
            fallback?.let(LocalAsr::preload) // 退回时少等一会儿
            if (!networkUp(app)) return fallBack("没有网络，改用本地识别")
            main.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
            post {
                val did = deviceId(app) ?: runCatching { register(app) }.getOrElse {
                    Log.w(TAG, "豆包识别：注册设备号失败", it)
                    return@post fallBack("豆包识别还没准备好，改用本地识别")
                }
                if (cancelled || local != null) return@post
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
            reportLevel(chunk)
            val toLocal = synchronized(lock) {
                recorded += chunk
                local
            }
            if (toLocal != null) toLocal.push(toFloat(chunk)) else post { encode(chunk) }
        }

        private fun audioEnded() {
            val toLocal = synchronized(lock) {
                micEnded = true
                local
            }
            if (toLocal != null) toLocal.endInput(micError)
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
            val req = Request.Builder().url("$WS_URL?aid=$AID&device_id=$did")
                .header("User-Agent", userAgent)
                .header("proto-version", "v2")
                .header("x-custom-keepalive", "true")
                .build()
            ws = http.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(request("StartTask", rid, token = APP_KEY))
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val r = runCatching { parse(bytes.toByteArray()) }.getOrNull() ?: return
                    when (r.type) {
                        "TaskStarted" -> webSocket.send(request("StartSession", rid, token = APP_KEY, payload = sessionConfig(did)))
                        "SessionStarted" -> {
                            main.removeCallbacks(connectTimeout)
                            Log.i(TAG, "豆包识别：会话开始，用时 ${SystemClock.uptimeMillis() - startedAt} ms")
                            post {
                                sessionUp = true
                                pending.forEach(::sendAudio)
                                pending.clear()
                                if (finishSent) sendFinish()
                            }
                        }
                        "SessionFinished" -> post { done(finalText ?: cloudText) }
                        "TaskFailed", "SessionFailed" -> {
                            Log.w(TAG, "豆包识别：${r.type} ${r.code} ${r.message}")
                            fallBack("豆包识别出错，改用本地识别")
                        }
                        else -> if (r.json.isNotEmpty()) result(r.json)
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    Log.w(TAG, "豆包识别：连接失败 ${t.javaClass.simpleName}: ${t.message} ${response?.code ?: ""}")
                    fallBack("豆包连接断了，改用本地识别")
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    post { if (finalText == null && !finished) fallBack("豆包连接断了，改用本地识别") }
                }
            })
        }

        /** 识别结果：results[0].text 是到现在为止的全部文字；is_interim = false 是最终结果 */
        private fun result(json: String) {
            val first = runCatching { JSONObject(json).optJSONArray("results")?.optJSONObject(0) }.getOrNull() ?: return
            val text = LocalAsr.normalize(first.optString("text"))
            val isFinal = first.has("is_interim") && !first.optBoolean("is_interim", true)
            post {
                if (local != null || finished) return@post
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
        private fun done(text: String) {
            synchronized(lock) {
                if (finished || local != null) return
                finished = true
            }
            main.removeCallbacks(finalTimeout)
            main.removeCallbacks(connectTimeout)
            val final = LocalAsr.withEnding(text)
            Log.i(TAG, "豆包识别：${(SystemClock.uptimeMillis() - startedAt) / 1000f} 秒，「$final」")
            main.post { if (!cancelled) listener.onDone(final, micError) }
            closeCloud()
        }

        private fun closeCloud() {
            ws?.close(1000, null)
            ws = null
            io.shutdown()
        }

        /** 豆包用不了：从头交给本地模型（录到的声音都还在），之后录到的也给它 */
        private fun fallBack(reason: String) {
            main.removeCallbacks(connectTimeout)
            main.removeCallbacks(finalTimeout)
            val model = fallback
            val dictation: LocalAsr.Dictation
            synchronized(lock) {
                if (cancelled || finished || local != null) return
                if (model == null) {
                    finished = true
                    main.post { if (!cancelled) listener.onDone(LocalAsr.withEnding(cloudText), NO_LOCAL_MODEL) }
                    closeCloud()
                    return
                }
                Log.i(TAG, "豆包识别：$reason")
                dictation = LocalAsr.Dictation(model, Relay(), external = true)
                // 在锁里把已经录到的先送进去，之后录到的（audio() 也要拿锁）才排在后面，顺序不乱
                recorded.forEach { dictation.push(toFloat(it)) }
                if (micEnded) dictation.endInput(micError)
                local = dictation
            }
            closeCloud()
            main.post { if (!cancelled) listener.onFallback(reason) }
            dictation.start()
        }

        /** 退回本地后：本地识别的文字、结果照常转给 VoiceButton（音量还是这里报） */
        private inner class Relay : LocalAsr.Listener {
            override fun onText(text: String) = listener.onText(text)
            override fun onDone(text: String, error: String?) = listener.onDone(text, error)
        }

        private fun toFloat(s: ShortArray) = FloatArray(s.size) { s[it] / 32768f }
    }
}
