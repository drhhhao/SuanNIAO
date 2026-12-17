package dev.suanniao

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.AssetManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.log10

/**
 * 手机本地的流式语音识别：蒜鸟自己录音，用 sherpa-onnx 跑 X-ASR 中英模型，边说边出字、自带标点，不用联网。
 *
 * 一个目录一个模型：tokens.txt 加 encoder / decoder / joiner 三个 .onnx，目录名就是模型的名字。
 * 正式版的安装包里带着 x-asr-480ms（assets 的 models/ 下，直接从安装包里读，不用先解压出来）；
 * 用 adb 推到 /sdcard/Android/data/dev.suanniao/files/models/<名字>/ 下的也能用（比如 960ms 那档），
 * 和安装包里的同名时用安装包里的。在 App 里更新时下的是不带模型的更新包：装之前把安装包里的模型拷到这里（copyBundled），
 * 新版从这里读；以后又装回完整安装包，这份就多余了，打开时删掉（dropCopiesOfBundled）。
 *
 * 一次按住（或锁定）从头到尾只用一个识别流、中途不重置：句子之间的「。」要等听到下一句开头才出，
 * 重置会把它丢掉；正好在重置那一刻说的字也会被切坏。实测这样识别出的文字只会往后追加，可以边说边打。
 */
object LocalAsr {
    const val SAMPLE_RATE = 16000
    /** 松手后补的静音：流式模型要看到后面一点才肯出最后几个字 */
    private const val TAIL_PAD_MS = 1000
    /** App 退到后台这么久没回来，就把模型从内存里放掉（约 200 MB） */
    private const val RELEASE_AFTER_MS = 3 * 60_000L
    /** 豆包模式下退回用过本地模型后，空置这么久就释放回内存，避免长期常驻 ~200 MB */
    const val DOUBAO_IDLE_RELEASE_MS = 60_000L
    private const val LOAD_TIMEOUT_MS = 30_000L

    interface Listener {
        /** 模型就绪、开始识别了 */
        fun onReady() {}
        /** 麦克风当前的音量（0～1），每 50 毫秒一次，给语音按钮的音量条用；clipped = 快爆音了（峰值接近满格） */
        fun onLevel(level: Float, clipped: Boolean) {}
        /** 这次按住到现在识别出的全部文字（已整理好空格），有变化就调用 */
        fun onText(text: String)
        /** 收尾完了：最终的全部文字（补好句末标点）；出了错 error 不为空 */
        fun onDone(text: String, error: String?)
        /** 豆包识别用不了、改用本地模型了（见 DoubaoAsr）：reason 给用户看 */
        fun onFallback(reason: String) {}
    }

    /** 一次按住（或锁定）的识别：本地的 Dictation 和豆包的 DoubaoAsr.Dictation 都是 */
    interface Dictating {
        fun start()
        /** 说完了：停止录音，把剩下的识别完，结果从 onDone 回来 */
        fun finish()
        /** 不要了：停止录音，之后不再回调 */
        fun cancel()
    }

    /** 安装包里放模型的目录（assets 下） */
    private const val BUNDLED = "models"

    /**
     * 一个语音模型。name 是目录名，菜单里按它显示（480ms → 快，960ms → 更准）；
     * 安装包里带的，asset 是它在 assets 里的目录；手机存储里的，dir 是它的目录。
     */
    data class Model(val name: String, val dir: File? = null, val asset: String? = null)

    private class Loaded(val model: Model, val recognizer: OnlineRecognizer) {
        var users = 0
        var retired = false
    }

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var current: Loaded? = null
    private var loading: Model? = null
    private var failed: Pair<Model, String>? = null
    /** 读安装包里的模型用（models() 时记下 App 的） */
    @Volatile private var assetManager: AssetManager? = null
    /** 解码串行：上一次松手后的收尾和下一次按住可能同时在算 */
    private val decodeLock = Any()
    private val releaseIdle = Runnable { synchronized(lock) { current?.let(::retire) } }

    fun modelsRoot(context: Context) = File(context.getExternalFilesDir(null), "models")

    /** 能用的模型（文件齐全的），按名字排序：安装包里带的，加上手机存储里另外放的（和安装包里同名的不算） */
    fun models(context: Context): List<Model> {
        val am = context.applicationContext.assets.also { assetManager = it }
        val bundled = am.list(BUNDLED).orEmpty()
            .filter { name -> files(am.list("$BUNDLED/$name").orEmpty().toList(), "$BUNDLED/$name") != null }
            .map { Model(it, asset = "$BUNDLED/$it") }
        val local = modelsRoot(context).listFiles().orEmpty()
            .filter { dir -> dir.isDirectory && !dir.name.startsWith(".") && bundled.none { it.name == dir.name } && files(dir.list().orEmpty().toList(), dir.path) != null }
            .map { Model(it.name, dir = it) }
        return (bundled + local).sortedBy { it.name }
    }

    /** 安装包里带着这个名字的模型（文件齐全） */
    fun isBundled(context: Context, name: String): Boolean {
        val am = context.applicationContext.assets
        return files(am.list("$BUNDLED/$name").orEmpty().toList(), "$BUNDLED/$name") != null
    }

    /** 手机存储里有这个模型的完整一份：文件齐全，加起来正好 size 字节 */
    fun hasLocal(context: Context, name: String, size: Long): Boolean {
        val dir = File(modelsRoot(context), name)
        val list = dir.listFiles()?.filter { it.isFile } ?: return false
        return files(list.map { it.name }, dir.path) != null && list.sumOf { it.length() } == size
    }

    /**
     * 更新成不带模型的「更新包」之前：把安装包里带的模型拷到手机存储，新版从那里读（见 build.gradle.kts 的 noModel）。
     * 先拷到 models/.<名字>.tmp，加起来正好 size 字节才改名，拷一半断了不会被当成模型。已经有完整的一份就不再拷。
     * 要一两秒，在后台线程调。成了返回 true
     */
    fun copyBundled(context: Context, name: String, size: Long): Boolean {
        if (hasLocal(context, name, size)) return true
        val am = context.applicationContext.assets
        val names = am.list("$BUNDLED/$name").orEmpty()
        if (names.isEmpty() || context.getExternalFilesDir(null) == null) return false
        val root = modelsRoot(context)
        val tmp = File(root, ".$name.tmp")
        return try {
            tmp.deleteRecursively()
            if (!tmp.mkdirs()) return false
            var total = 0L
            for (n in names) {
                am.open("$BUNDLED/$name/$n").use { input -> File(tmp, n).outputStream().use { total += input.copyTo(it, 256 * 1024) } }
            }
            val dir = File(root, name)
            if (total != size || !dir.deleteRecursively() || !tmp.renameTo(dir)) {
                tmp.deleteRecursively()
                return false
            }
            true
        } catch (e: Exception) {
            Log.w(LinkService.TAG, "拷不出安装包里的模型 $name", e)
            tmp.deleteRecursively()
            false
        }
    }

    /**
     * 装的是带模型的完整安装包，手机存储里还有一份同名的（以前为更新拷出来的，现在用不上）：删掉，省一百五十多 MB。
     * 在后台线程调；keep 里的名字不删（有个更新包正等着装、要用它）
     */
    fun dropCopiesOfBundled(context: Context, keep: Set<String>) {
        val am = context.applicationContext.assets
        for (name in am.list(BUNDLED).orEmpty()) {
            if (name in keep || !isBundled(context, name)) continue
            val dir = File(modelsRoot(context), name)
            if (dir.isDirectory && dir.deleteRecursively()) Log.i(LinkService.TAG, "删掉了手机存储里多出来的 $name（安装包里有）")
        }
        modelsRoot(context).listFiles()?.filter { it.name.startsWith(".") && it.name.endsWith(".tmp") }?.forEach { it.deleteRecursively() }
    }

    fun isLoaded(model: Model) = synchronized(lock) { current?.model == model }

    /** 模型每攒多长的声音识别一次（毫秒），也就是出字的间隔：看名字（x-asr-960ms → 960），看不出来 = 0 */
    fun chunkMs(model: Model): Long = Regex("""(\d+)ms""").find(model.name)?.groupValues?.get(1)?.toLongOrNull() ?: 0

    /** 后台加载模型，第一次要两三秒；已经加载或正在加载就什么都不做。 */
    fun preload(model: Model) {
        main.removeCallbacks(releaseIdle)
        synchronized(lock) {
            if (current?.model == model || loading == model) return
            loading = model
            failed = null
        }
        thread(name = "asr-load", isDaemon = true) { load(model) }
    }

    /** App 退到后台或豆包健康运行时调用：过一阵还没用就释放模型，再次 preload 会取消释放。 */
    fun releaseLater(delayMs: Long = RELEASE_AFTER_MS) {
        main.removeCallbacks(releaseIdle)
        main.postDelayed(releaseIdle, delayMs)
    }

    /** 不用本地识别了（改用系统语音引擎）：马上释放模型，正在加载的加载完也不要。 */
    fun unload() {
        main.removeCallbacks(releaseIdle)
        synchronized(lock) {
            loading = null
            current?.let(::retire)
        }
    }

    /** 模型的四个文件：文件路径，或者在安装包里的路径 */
    private class Files(val tokens: String, val encoder: String, val decoder: String, val joiner: String)

    /** names 是模型目录里的文件名，base 是目录 */
    private fun files(names: List<String>, base: String): Files? {
        val onnx = names.filter { it.endsWith(".onnx") }
        // 有量化版（int8）就用量化版：小一半多、更快，准确率几乎一样
        fun pick(part: String) = onnx.filter { part in it }.minByOrNull { if ("int8" in it) 0 else 1 }?.let { "$base/$it" }
        if ("tokens.txt" !in names) return null
        return Files("$base/tokens.txt", pick("encoder") ?: return null, pick("decoder") ?: return null, pick("joiner") ?: return null)
    }

    private fun files(model: Model): Files? = when {
        model.asset != null -> assetManager?.list(model.asset)?.let { files(it.toList(), model.asset) }
        model.dir != null -> model.dir.list()?.let { files(it.toList(), model.dir.path) }
        else -> null
    }

    private fun load(model: Model) {
        val t0 = SystemClock.uptimeMillis()
        val result = runCatching {
            val f = files(model) ?: error("模型文件不全")
            OnlineRecognizer(
                // 安装包里的模型让 sherpa-onnx 直接从安装包里读（路径是 assets 里的）
                assetManager = if (model.asset != null) assetManager else null,
                config = OnlineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                    modelConfig = OnlineModelConfig(
                        transducer = OnlineTransducerModelConfig(
                            encoder = f.encoder,
                            decoder = f.decoder,
                            joiner = f.joiner,
                        ),
                        tokens = f.tokens,
                        numThreads = 2,
                    ),
                    enableEndpoint = false, // 不断句、不重置，见类注释
                    decodingMethod = "greedy_search",
                ),
            )
        }
        synchronized(lock) {
            if (loading != model) { // 加载期间换了模型，这个不要了
                result.getOrNull()?.release()
                return
            }
            loading = null
            result.onSuccess { recognizer ->
                current?.let(::retire)
                current = Loaded(model, recognizer)
            }.onFailure { failed = model to (it.message ?: it.javaClass.simpleName) }
        }
        val name = model.name + if (model.asset != null) "（安装包里的）" else ""
        result.onSuccess { Log.i(LinkService.TAG, "语音模型 $name 加载完成，用时 ${SystemClock.uptimeMillis() - t0} ms") }
            .onFailure { Log.e(LinkService.TAG, "语音模型 $name 加载失败", it) }
    }

    private fun acquire(model: Model): Loaded? = synchronized(lock) { current?.takeIf { it.model == model }?.also { it.users++ } }

    private fun release(loaded: Loaded) = synchronized(lock) {
        loaded.users--
        if (loaded.retired && loaded.users == 0) loaded.recognizer.release()
    }

    /** 不再给新的识别用；正在用它的识别结束后才真正释放。调用时要持有 lock。 */
    private fun retire(loaded: Loaded) {
        loaded.retired = true
        if (current === loaded) current = null
        if (loaded.users == 0) loaded.recognizer.release()
    }

    private fun loadState(model: Model): Pair<Boolean, String?> = synchronized(lock) {
        (loading == model) to failed?.takeIf { it.first == model }?.second
    }

    // ───────── 文字整理 ─────────

    private const val CJK = "\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff"
    private const val CJK_PUNCT = "，。！？；：、（）《》〈〉【】「」『』“”‘’…—"
    private val SPACE_IN_CJK = Regex("(?<=[$CJK$CJK_PUNCT])\\s+(?=[$CJK$CJK_PUNCT])")
    private val SPACE_BEFORE_PUNCT = Regex("\\s+(?=[,.!?;:%)\\]}，。！？；：、）》〉】」』”’…])")
    private val HAS_CJK = Regex("[$CJK]")
    private const val ENDINGS = "，。！？；：、…,.!?;:"

    /**
     * X-ASR 的分词会在汉字、中文标点之间和标点前面留空格，去掉；中英文之间的空格保留。
     * 末尾的空格也去掉：它该不该留要看下一个字，这样整理后的文字才只往后追加。
     */
    fun normalize(raw: String): String =
        raw.replace(SPACE_IN_CJK, "").replace(SPACE_BEFORE_PUNCT, "").trim().trimStart { it in ENDINGS }

    /** 补句末标点：句子之间的「。」要听到下一句才出，最后一句常常没有 */
    fun withEnding(text: String): String {
        if (text.isEmpty() || text.last() in ENDINGS) return text
        return text + if (HAS_CJK.containsMatchIn(text)) "。" else "."
    }

    // ───────── 一次按住（或锁定）的识别 ─────────

    /**
     * 录音和识别各一个线程：识别偶尔慢一点也不会丢音。模型还没加载好时录到的音先攒着，好了再一起识别。
     * 回调都在主线程。wav 不为空时（调试用）不录音，按实际速度把这个文件当麦克风输入，放完自己收尾。
     * external = true 时也不录音：声音由别人用 push() 送进来、endInput() 收尾（豆包连不上时退回本地用，见 DoubaoAsr）。
     */
    class Dictation(
        private val model: Model,
        private val listener: Listener,
        private val wav: File? = null,
        private val external: Boolean = false,
    ) : Dictating {
        @Volatile private var stopping = false
        @Volatile private var cancelled = false
        @Volatile private var micError: String? = null
        private val queue = LinkedBlockingQueue<FloatArray>()
        private val end = FloatArray(0)

        override fun start() {
            preload(model)
            if (!external) thread(name = "asr-mic", isDaemon = true) { if (wav != null) replay(wav) else record() }
            thread(name = "asr-decode", isDaemon = true) { decode() }
        }

        /** external 时：送进一段声音（16 kHz，-1～1） */
        fun push(chunk: FloatArray) {
            if (external && !stopping) queue.put(chunk)
        }

        /** external 时：声音送完了（error = 录音出的错，没有就是 null） */
        fun endInput(error: String?) {
            if (!external || stopping) return
            micError = error
            stopping = true
            queue.put(end)
        }

        /** 说完了：停止录音，把剩下的识别完，结果从 onDone 回来。external 时等 endInput()。 */
        override fun finish() {
            if (!external) stopping = true
        }

        /** 不要了：停止录音，之后不再回调。 */
        override fun cancel() {
            cancelled = true
            stopping = true
            if (external) queue.put(end)
        }

        @SuppressLint("MissingPermission") // 按下时 VoiceButton 已经确认有麦克风权限
        private fun record() {
            var rec: AudioRecord? = null
            try {
                val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                rec = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuffer, SAMPLE_RATE * 2 * 2), // 2 秒的缓冲
                )
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    micError = "麦克风打不开"
                    return
                }
                rec.startRecording()
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    micError = "麦克风被别的应用占用"
                    return
                }
                val buf = ShortArray(SAMPLE_RATE / 20) // 每次读 50 毫秒，音量条更跟手
                while (!stopping) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n < 0) {
                        micError = "录音出错（$n）"
                        break
                    }
                    if (n > 0) {
                        queue.put(FloatArray(n) { buf[it] / 32768f })
                        reportLevel(buf, n)
                    }
                }
                // 松手那一刻录音缓冲里还有一点没读出来，读完再停
                while (!cancelled) {
                    val n = rec.read(buf, 0, buf.size, AudioRecord.READ_NON_BLOCKING)
                    if (n <= 0) break
                    queue.put(FloatArray(n) { buf[it] / 32768f })
                }
            } catch (e: Exception) {
                micError = "麦克风打不开（${e.message ?: e.javaClass.simpleName}）"
            } finally {
                rec?.let {
                    runCatching { it.stop() }
                    it.release()
                }
                queue.put(end)
            }
        }

        /** 算这一小段的音量：-58 dB（安静）～ -12 dB（很响）映射到 0～1；峰值到满格的 97% 算快爆音 */
        private fun reportLevel(buf: ShortArray, n: Int) {
            var sum = 0.0
            var peak = 0
            for (i in 0 until n) {
                val v = buf[i].toInt()
                val s = v / 32768.0
                sum += s * s
                peak = maxOf(peak, if (v < 0) -v else v)
            }
            val db = 10 * log10(sum / n + 1e-12)
            val level = ((db + 58) / 46).toFloat().coerceIn(0f, 1f)
            val clipped = peak >= 31785
            main.post { if (!cancelled) listener.onLevel(level, clipped) }
        }

        /** 调试用：16 kHz、16 位、单声道的 wav，每 0.1 秒喂 0.1 秒，和真录音一个节奏 */
        private fun replay(file: File) {
            try {
                val bytes = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
                var at = 12 // 跳过 RIFF 头，找 data 块
                while (at + 8 <= bytes.limit() && String(bytes.array(), at, 4, Charsets.US_ASCII) != "data") {
                    at += 8 + bytes.getInt(at + 4)
                }
                bytes.position(at + 8)
                val pcm = bytes.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                val chunk = ShortArray(SAMPLE_RATE / 10)
                while (!stopping && pcm.hasRemaining()) {
                    val n = minOf(chunk.size, pcm.remaining())
                    pcm.get(chunk, 0, n)
                    queue.put(FloatArray(n) { chunk[it] / 32768f })
                    reportLevel(chunk, n)
                    SystemClock.sleep(100)
                }
            } catch (e: Exception) {
                micError = "读不了 ${file.name}：${e.message}"
            } finally {
                queue.put(end)
            }
        }

        private fun decode() {
            var loaded: Loaded? = null
            var stream: OnlineStream? = null
            var text = ""
            var audioSamples = 0L
            var decodeMs = 0L
            try {
                // 1. 等模型：刚打开 App 时要加载两三秒，这期间录到的音先攒着
                val early = ArrayList<FloatArray>()
                var ended = false
                val waitFrom = SystemClock.uptimeMillis()
                while (loaded == null) {
                    if (cancelled) return
                    loaded = acquire(model)
                    if (loaded != null) break
                    val (loading, error) = loadState(model)
                    val failure = when {
                        error != null -> "语音模型加载失败：$error"
                        ended && early.isEmpty() -> micError ?: "" // 什么都没录到，不用等模型了
                        SystemClock.uptimeMillis() - waitFrom > LOAD_TIMEOUT_MS -> "语音模型加载太久，先停下了"
                        else -> null
                    }
                    if (failure != null) {
                        stopping = true
                        done("", failure.ifEmpty { null })
                        return
                    }
                    if (!loading) preload(model) // 刚好被释放了
                    val chunk = queue.poll(50, TimeUnit.MILLISECONDS) ?: continue
                    if (chunk === end) ended = true else early += chunk
                }
                val recognizer = (loaded ?: return).recognizer
                val s = recognizer.createStream().also { stream = it }
                main.post { if (!cancelled) listener.onReady() }

                fun feed(chunk: FloatArray) {
                    s.acceptWaveform(chunk, SAMPLE_RATE)
                    audioSamples += chunk.size
                }

                fun decodeReady(): String {
                    val t = SystemClock.uptimeMillis()
                    val raw = synchronized(decodeLock) {
                        while (recognizer.isReady(s)) recognizer.decode(s)
                        recognizer.getResult(s).text
                    }
                    decodeMs += SystemClock.uptimeMillis() - t
                    return normalize(raw)
                }

                fun report(latest: String) {
                    if (latest == text) return
                    text = latest
                    main.post { if (!cancelled) listener.onText(latest) }
                }

                early.forEach(::feed)
                if (early.isNotEmpty()) report(decodeReady())

                // 2. 边录边识别
                while (!ended) {
                    val chunk = queue.take()
                    if (cancelled) return
                    if (chunk === end) break
                    feed(chunk)
                    report(decodeReady())
                }

                // 3. 收尾：补一段静音、告诉它说完了，把最后几个字（和问句的「？」）挤出来
                val t = SystemClock.uptimeMillis()
                feed(FloatArray(SAMPLE_RATE * TAIL_PAD_MS / 1000))
                s.inputFinished()
                val final = withEnding(decodeReady())
                val seconds = (audioSamples - SAMPLE_RATE * TAIL_PAD_MS / 1000) / SAMPLE_RATE.toFloat()
                val tailMs = SystemClock.uptimeMillis() - t
                val rtf = decodeMs / 1000f / maxOf(seconds, 0.1f)
                if (BuildConfig.DEBUG) {
                    Log.i(
                        LinkService.TAG,
                        "本地识别：录音 %.1f 秒，解码共 %d ms（RTF %.3f），收尾 %d ms：「%s」".format(
                            seconds, decodeMs, rtf, tailMs, final,
                        ),
                    )
                } else {
                    Log.i(
                        LinkService.TAG,
                        "本地识别：录音 %.1f 秒，解码共 %d ms（RTF %.3f），收尾 %d ms，%d 字".format(
                            seconds, decodeMs, rtf, tailMs, final.length,
                        ),
                    )
                }
                done(final, micError)
            } catch (e: Exception) {
                Log.e(LinkService.TAG, "本地识别出错", e)
                stopping = true
                done(withEnding(text), "语音识别出错：${e.message ?: e.javaClass.simpleName}")
            } finally {
                stream?.release()
                loaded?.let(::release)
            }
        }

        private fun done(text: String, error: String?) {
            main.post { if (!cancelled) listener.onDone(text, error) }
        }
    }
}
