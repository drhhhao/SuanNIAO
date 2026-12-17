package dev.suanniao

import android.content.Context
import android.net.ConnectivityManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * 本地识别模型的下载（0.9.22 起安装包不带模型）：选了「本地识别」、勾了「同时下载本地模型」、豆包用不了时点「下载」，
 * 都走这里。模型打成一个 zip（见 tools/model-release.py），描述在 assets/voice-model.json：
 * 先从 Gitee 下（国内快；那边拆成了几份，按顺序接起来），不行再从 GitHub 下（用 Range 续传）；
 * 下完核对 SHA-256（Gitee 那份核对不过就从 GitHub 整个重下），解压到下载目录，几个文件加起来正好是 size 字节才搬成 models/<名字>，
 * 之后 LocalAsr.models() 就能看到它。
 *
 * 用户要过（wanted）就记着：下到一半 App 被关了，下次打开接着下（下了的部分留着）。取消了就不再记着、删掉下了的部分。
 * 回调都在主线程。
 */
object ModelStore {
    class Part(val file: String, val size: Long)

    /** voice-model.json：name 是解压出来的目录名，size 是几个文件加起来的大小，zipSize / sha256 是要下的 zip */
    class Spec(
        val name: String,
        val size: Long,
        val file: String,
        val zipSize: Long,
        val sha256: String,
        val github: String,
        val gitee: String,
        val parts: List<Part>,
    )

    /** 下载状态有变化（开始、进度、完成、出错、取消） */
    fun interface Listener {
        fun onModelChanged()
    }

    private const val TAG = "SuanNIAO"
    private const val KEY_WANTED = "model_wanted"
    private const val SPARE_BYTES = 32L * 1024 * 1024
    private val main = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<Listener>()
    private var spec: Spec? = null

    /** 正在下的一次：取消了就作废 */
    private class Job {
        @Volatile var cancelled = false
        @Volatile var conn: HttpURLConnection? = null
        @Volatile var done = 0L
    }
    @Volatile private var job: Job? = null

    /** 下了多少字节（zip 的），给进度条用 */
    val done get() = job?.done ?: 0L
    /** 下完了正在核对、解压 */
    @Volatile var unpacking = false
        private set
    /** 上次没下成的原因（给用户看）；重新开始下就清掉 */
    var error: String? = null
        private set

    /** 调试版：从这个地址下（adb reverse 到电脑上的 http 服务），文件名照旧；不分 Gitee、GitHub */
    @Volatile var debugBase: String? = null

    fun spec(context: Context): Spec = spec ?: run {
        val j = JSONObject(context.applicationContext.assets.open("voice-model.json").bufferedReader().use { it.readText() })
        val arr = j.getJSONArray("parts")
        Spec(
            name = j.getString("name"),
            size = j.getLong("size"),
            file = j.getString("file"),
            zipSize = j.getLong("zipSize"),
            sha256 = j.getString("sha256").lowercase(),
            github = j.getString("github"),
            gitee = j.getString("gitee"),
            parts = (0 until arr.length()).map { arr.getJSONObject(it).let { p -> Part(p.getString("file"), p.getLong("size")) } },
        ).also { spec = it }
    }

    /** 手机上已经有这个模型（下好的，或者安装包里带着的：自己编的 -PbundleModel 调试包、以前的完整安装包） */
    fun installed(context: Context): Boolean = runCatching {
        val s = spec(context)
        LocalAsr.isBundled(context, s.name) || LocalAsr.hasLocal(context, s.name, s.size)
    }.getOrDefault(false)

    /** 能用的本地模型有没有（不一定是 voice-model.json 这个：adb 推进去的也算） */
    fun anyModel(context: Context) = LocalAsr.models(context).isNotEmpty()

    val downloading get() = job != null

    fun percent(context: Context): Int = (done * 100 / spec(context).zipSize).toInt().coerceIn(0, 100)

    /** 「约 123 MB」：要下的大小 */
    fun sizeText(context: Context) = "约 ${(spec(context).zipSize / 1048576.0).roundToInt()} MB"

    /** 「下载中 45% · 56/123 MB」 */
    fun progressText(context: Context): String {
        if (unpacking) return "下好了，正在装…"
        val total = spec(context).zipSize / 1048576.0
        return "下载中 ${percent(context)}% · ${(done / 1048576.0).roundToInt()}/${total.roundToInt()} MB"
    }

    fun addListener(l: Listener) { listeners += l }
    fun removeListener(l: Listener) { listeners -= l }
    private fun changed() = listeners.toList().forEach { it.onModelChanged() }

    /** 用户要过、还没下完：打开 App 时接着下 */
    fun resumeIfWanted(context: Context) {
        val prefs = context.getSharedPreferences(LinkService.PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_WANTED, false)) return
        if (installed(context)) {
            prefs.edit().remove(KEY_WANTED).apply()
            return
        }
        start(context)
    }

    /** 开始下（已经在下、已经有了就什么都不做） */
    fun start(context: Context) {
        val app = context.applicationContext
        if (job != null || installed(app)) return
        app.getSharedPreferences(LinkService.PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_WANTED, true).apply()
        error = null
        unpacking = false
        val j = Job()
        job = j
        changed()
        thread(name = "model-download", isDaemon = true) {
            // 一次只有一个线程动下载目录：取消后马上又点下载，新的一次等旧的收拾完（删掉下了的部分）再开始
            val why = synchronized(fetchLock) {
                try {
                    fetch(app, j)
                    null
                } catch (e: Cancelled) {
                    null
                } catch (e: Failure) {
                    e.message
                } catch (e: Exception) {
                    if (!j.cancelled) Log.w(TAG, "本地模型没下成", e)
                    if (offline(app)) "没有网络，联网后再下" else "没下成，过一会儿再试"
                } finally {
                    if (j.cancelled) runCatching { workDir(app).deleteRecursively() }
                }
            }
            main.post {
                // 取消了：界面早就不显示下载了；只是取消前刚好装完的话，刷新一下让菜单看到装好的模型
                if (job !== j) {
                    if (job == null) changed()
                    return@post
                }
                job = null
                unpacking = false
                if (!j.cancelled) {
                    error = why
                    if (why == null) app.getSharedPreferences(LinkService.PREFS, Context.MODE_PRIVATE).edit().remove(KEY_WANTED).apply()
                }
                changed()
            }
        }
    }

    /** 不下了：删掉下了的部分，下次打开也不再接着下 */
    fun cancel(context: Context) {
        val app = context.applicationContext
        app.getSharedPreferences(LinkService.PREFS, Context.MODE_PRIVATE).edit().remove(KEY_WANTED).apply()
        val j = job ?: return
        j.cancelled = true
        // 断开连接放后台线程，不阻塞主线程
        thread(name = "model-cancel", isDaemon = true) { runCatching { j.conn?.disconnect() } }
        job = null
        error = null
        unpacking = false
        // 下了的部分由下载线程自己删（它停下来以后，见 start）
        changed()
    }

    private val fetchLock = Any()

    private class Failure(message: String) : Exception(message)
    private class Cancelled : Exception()

    private fun workDir(context: Context) = File(LocalAsr.modelsRoot(context), ".download")

    private fun fetch(app: Context, j: Job) {
        val s = spec(app)
        if (app.getExternalFilesDir(null) == null) throw Failure("手机存储用不了，没法下")
        val dir = workDir(app).apply { mkdirs() }
        val part = File(dir, "${s.sha256}.part")
        dir.listFiles()?.forEach { if (it != part) it.deleteRecursively() }
        if (part.length() > s.zipSize) part.delete()
        val need = (s.zipSize - part.length()) + s.size + SPARE_BYTES
        if (dir.usableSpace < need) throw Failure("手机存储空间不够：还要大约 ${(need / 1048576.0).roundToInt()} MB")
        j.done = part.length()
        val base = debugBase
        var fromGitee = false
        if (part.length() < s.zipSize) {
            if (base != null) pull(j, part, base + s.file, s.zipSize)
            else if (pullParts(j, part, s)) fromGitee = true
            else pull(j, part, s.github + s.file, s.zipSize)
        }
        if (j.cancelled) throw Cancelled()
        unpacking = true
        main.post { if (job === j) changed() }
        if (sha256(j, part) != s.sha256) {
            part.delete()
            // Gitee 上那份坏了（或者半路被改了）：别每次重试都从它下，这次直接从 GitHub 整个重下
            if (!fromGitee) throw Failure("下的模型核对没过，已删掉，再试一次")
            Log.w(TAG, "从 Gitee 下的模型核对没过，改从 GitHub 重下")
            unpacking = false
            j.done = 0
            main.post { if (job === j) changed() }
            pull(j, part, s.github + s.file, s.zipSize)
            if (j.cancelled) throw Cancelled()
            unpacking = true
            main.post { if (job === j) changed() }
            if (sha256(j, part) != s.sha256) {
                part.delete()
                throw Failure("下的模型核对没过，已删掉，再试一次")
            }
        }
        unzip(app, j, part, s)
        part.delete()
        Log.i(TAG, "本地模型下好了：${s.name}")
    }

    /** Gitee：按顺序下几份接在 part 后面；单片抖动最多重试 2 次，仍不行再改走 GitHub */
    private fun pullParts(j: Job, part: File, s: Spec): Boolean {
        var start = 0L
        var next = 0
        while (next < s.parts.size && start + s.parts[next].size <= part.length()) start += s.parts[next++].size
        return try {
            for (i in next until s.parts.size) {
                val p = s.parts[i]
                var lastErr: Exception? = null
                var ok = false
                for (attempt in 0..2) {
                    if (j.cancelled) throw Cancelled()
                    try {
                        RandomAccessFile(part, "rw").use { it.setLength(start) }
                        j.done = start
                        val c = open(j, s.gitee + p.file, 0)
                        try {
                            if (c.responseCode != HttpURLConnection.HTTP_OK) throw IOException("Gitee 返回 ${c.responseCode}")
                            if (c.contentLengthLong >= 0 && c.contentLengthLong != p.size) throw IOException("Gitee 上 ${p.file} 的大小对不上")
                            save(j, c, part, append = true, from = start, end = start + p.size)
                        } finally {
                            j.conn = null
                            c.disconnect()
                        }
                        ok = true
                        break
                    } catch (e: Cancelled) {
                        throw e
                    } catch (e: Exception) {
                        if (j.cancelled) throw Cancelled()
                        lastErr = e
                        if (attempt < 2) Thread.sleep(500)
                    }
                }
                if (!ok) throw lastErr ?: IOException("Gitee 下载失败")
                start += p.size
            }
            true
        } catch (e: Cancelled) {
            throw e
        } catch (e: Exception) {
            if (j.cancelled) throw Cancelled()
            Log.w(TAG, "从 Gitee 下模型没成，改从 GitHub 下", e)
            runCatching { RandomAccessFile(part, "rw").use { it.setLength(start) } }
            false
        }
    }

    /** 从 part 现有的长度接着下；服务器不认续传就从头下，206 续传必须核对 Content-Range */
    private fun pull(j: Job, part: File, url: String, size: Long) {
        var have = part.length()
        var c = open(j, url, have)
        try {
            if (c.responseCode == 416 && have > 0) {
                c.disconnect()
                part.delete()
                have = 0
                c = open(j, url, 0)
            }
            val append = when (val code = c.responseCode) {
                HttpURLConnection.HTTP_PARTIAL -> {
                    if (have <= 0 || rangeStart(c.getHeaderField("Content-Range")) != have) {
                        part.delete()
                        throw IOException("续传位置对不上")
                    }
                    true
                }
                HttpURLConnection.HTTP_OK -> false
                HttpURLConnection.HTTP_NOT_FOUND -> throw Failure("下载地址找不到模型（404），过一会儿再试")
                else -> throw Failure("下载失败：服务器返回 $code，过一会儿再试")
            }
            if (!append) have = 0
            j.done = have
            if (c.contentLengthLong >= 0 && have + c.contentLengthLong != size) throw Failure("模型的大小对不上，过一会儿再试")
            save(j, c, part, append, from = have, end = size)
        } finally {
            j.conn = null
            c.disconnect()
        }
    }

    private fun open(j: Job, url: String, from: Long): HttpURLConnection {
        val allowDebug = BuildConfig.DEBUG && debugBase != null
        var u = URL(url)
        repeat(MAX_HOPS) {
            if (j.cancelled) throw Cancelled()
            if (!allowedUrl(u, allowDebug)) throw Failure("下载地址不在允许的域名上（${u.host}）")
            val c = u.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            c.useCaches = false
            c.setRequestProperty("User-Agent", "SuanNIAO-Android/${BuildConfig.VERSION_NAME}")
            c.setRequestProperty("Accept-Encoding", "identity")
            if (from > 0) c.setRequestProperty("Range", "bytes=$from-")
            j.conn = c
            val code = c.responseCode
            if (code !in REDIRECTS) return c
            val next = c.getHeaderField("Location")
            j.conn = null
            c.disconnect()
            if (next.isNullOrBlank()) throw IOException("服务器返回 $code")
            u = URL(u, next)
        }
        throw IOException("跳转太多次")
    }

    private fun save(j: Job, c: HttpURLConnection, part: File, append: Boolean, from: Long, end: Long) {
        var have = from
        var shownAt = 0L
        FileOutputStream(part, append).use { out ->
            c.inputStream.use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (j.cancelled) throw Cancelled()
                    if (n < 0) break
                    if (have + n > end) throw Failure("模型比说好的大，没要")
                    out.write(buf, 0, n)
                    have += n
                    j.done = have
                    val now = SystemClock.uptimeMillis()
                    if (now - shownAt >= 250) {
                        shownAt = now
                        main.post { if (job === j) changed() }
                    }
                }
            }
        }
        if (have != end) throw IOException("没下完")
    }

    /**
     * 解压到下载目录里的 <名字>，只认平铺的文件名；加起来正好 size 才搬成 models/<名字>。
     * 不用 models/.<名字>.tmp：Updater 每次打开 App 会清掉 models 下的 .tmp（LocalAsr.dropCopiesOfBundled），解压到一半会被删
     */
    private fun unzip(app: Context, j: Job, zip: File, s: Spec) {
        val root = LocalAsr.modelsRoot(app)
        val tmp = File(workDir(app), s.name)
        tmp.deleteRecursively()
        if (!tmp.mkdirs()) throw Failure("手机存储写不进去")
        var total = 0L
        try {
            ZipInputStream(zip.inputStream().buffered()).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    if (j.cancelled) throw Cancelled()
                    if (e.isDirectory || !SAFE_NAME.matches(e.name)) throw Failure("模型包里有不认识的东西")
                    File(tmp, e.name).outputStream().use { out ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            val n = z.read(buf)
                            if (n < 0) break
                            if (j.cancelled) throw Cancelled() // 编码器那个文件一百五十多 MB，解压要几秒
                            total += n
                            if (total > s.size) throw Failure("模型包解开比说好的大")
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
            val dir = File(root, s.name)
            if (total != s.size) throw Failure("模型包解开的大小对不上")
            if (j.cancelled) throw Cancelled()
            dir.deleteRecursively()
            if (!tmp.renameTo(dir)) throw Failure("手机存储写不进去")
        } catch (e: Exception) {
            tmp.deleteRecursively()
            throw e
        }
    }

    internal val SAFE_NAME = Regex("[A-Za-z0-9_][A-Za-z0-9._-]{0,80}")
    private const val MAX_HOPS = 6
    private val REDIRECTS = setOf(301, 302, 303, 307, 308)
    private val RANGE = Regex("""bytes\s+(\d+)-""")

    internal fun rangeStart(header: String?): Long =
        header?.let { RANGE.find(it)?.groupValues?.get(1)?.toLongOrNull() } ?: -1L

    internal fun allowedUrl(u: URL, allowDebug: Boolean): Boolean {
        val host = u.host.lowercase()
        if (allowDebug && (u.protocol == "http" || u.protocol == "https") && (host == "127.0.0.1" || host == "localhost")) {
            return true
        }
        return u.protocol == "https" &&
            (host == "github.com" || host.endsWith(".githubusercontent.com") || host == "gitee.com" || host.endsWith(".gitee.com"))
    }

    private fun sha256(j: Job, f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (j.cancelled) throw Cancelled()
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }

    fun offline(context: Context) =
        runCatching { context.getSystemService(ConnectivityManager::class.java)?.activeNetwork == null }.getOrDefault(false)

    /** 用的是流量（不是 Wi-Fi） */
    fun metered(context: Context) =
        runCatching { context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == true }.getOrDefault(false)
}

/**
 * 语音识别用哪个（存在 prefs 的 asr_engine）：DOUBAO、SYSTEM，或者本地模型的目录名。
 * 0.9.22 起新装的默认豆包（引导里会说清楚录音要发到豆包）；以前装过的维持原样（见 MainActivity.migrateVoiceEngine）
 */
object VoiceEngine {
    const val KEY = "asr_engine"
    const val DOUBAO = "doubao"
    const val SYSTEM = "system"
    /** 说过「录音会发到豆包」了（引导那页、菜单里选豆包、第一次用豆包时的提示） */
    const val KEY_TOLD = "doubao_told"

    private fun prefs(context: Context) = context.getSharedPreferences(LinkService.PREFS, Context.MODE_PRIVATE)
    fun get(context: Context): String = prefs(context).getString(KEY, null) ?: DOUBAO
    fun set(context: Context, value: String) = prefs(context).edit().putString(KEY, value).apply()
    /** 选的是本地识别（某个模型，不管下没下好） */
    fun isLocal(value: String) = value != DOUBAO && value != SYSTEM
}
