package com.duo.browser

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 問題紀錄（只在測試版開啟，正式版完全不執行）：
 * 把畫面切換、下屏接手、全螢幕、卡住、閃退等經過寫進 files/diag/，讓網友匯出傳給我們。
 * 不記網址、網頁內容、輸入的文字（網站最多只記名稱，用 host()）。
 */
object Diag {
    @Volatile var on = false
        private set

    private const val MAX_FILE = 2L * 1024 * 1024
    private const val KEEP_FILES = 3

    private lateinit var app: Context
    private lateinit var dir: File
    private val queue = LinkedBlockingQueue<String>()
    private val lock = Any()
    private var out: FileOutputStream? = null
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(ctx: Context) {
        if (on) return
        app = ctx.applicationContext
        if ((app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) return
        dir = File(app.filesDir, "diag").apply { mkdirs() }
        on = true
        Thread(::writerLoop, "DiagWriter").apply { isDaemon = true; start() }
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            urgent("CRASH", "執行緒 ${t.name} 閃退\n${android.util.Log.getStackTraceString(e)}")
            prev?.uncaughtException(t, e)
        }
        log("START", "App 啟動　${Build.MANUFACTURER} ${Build.MODEL}　Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})　App ${UpdateChecker.currentVersion()}")
        Thread({ recordExitReasons() }, "DiagExit").apply { isDaemon = true; start() }
        startWatchdog()
        // 螢幕亮暗、解鎖
        runCatching {
            val f = android.content.IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_USER_PRESENT)
            }
            val r = object : android.content.BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) = log("POWER", i.action?.substringAfterLast('.') ?: "-")
            }
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED) else app.registerReceiver(r, f)
        }
    }

    /** 一般紀錄：丟給背景執行緒寫，不會讓主程式變慢。 */
    fun log(cat: String, msg: String) {
        if (!on) return
        queue.offer(line(cat, msg))
    }

    /** 要組字串的紀錄用這個：正式版連字串都不組。 */
    inline fun log(cat: String, msg: () -> String) {
        if (on) log(cat, msg())
    }

    /** 重要紀錄（卡住、閃退、使用者標記）：立刻寫進儲存空間，當機也不會遺失。 */
    fun urgent(cat: String, msg: String) {
        if (!on) return
        synchronized(lock) {
            val batch = ArrayList<String>()
            queue.drainTo(batch)
            batch.add(line(cat, msg))
            write(batch, sync = true)
        }
    }

    /** 網址只留網站名稱。 */
    fun host(url: String?): String =
        url?.let { runCatching { Uri.parse(it).host }.getOrNull() ?: it.substringBefore(':') } ?: "-"

    fun mark() = urgent("MARK", "★★★ 使用者標記：剛剛出問題了 ★★★")

    fun clear() {
        if (!on) return
        synchronized(lock) {
            queue.clear()
            runCatching { out?.close() }
            out = null
            dir.listFiles()?.forEach { it.delete() }
        }
        log("START", "紀錄已清除")
    }

    private fun line(cat: String, msg: String): String {
        val t = synchronized(fmt) { fmt.format(Date()) }
        val th = if (Looper.myLooper() == Looper.getMainLooper()) "" else " [${Thread.currentThread().name}]"
        return "$t ${cat.padEnd(6)}$th $msg\n"
    }

    private fun writerLoop() {
        while (true) {
            val first = try { queue.take() } catch (_: InterruptedException) { return }
            val batch = arrayListOf(first)
            queue.drainTo(batch)
            synchronized(lock) { write(batch, sync = false) }
        }
    }

    private fun file(i: Int) = File(dir, "diag-$i.log")

    /** 呼叫端要持有 lock。 */
    private fun write(lines: List<String>, sync: Boolean) {
        try {
            if (out == null) out = FileOutputStream(file(0), true)
            if (file(0).length() > MAX_FILE) {
                out?.close()
                file(KEEP_FILES - 1).delete()
                for (i in KEEP_FILES - 2 downTo 0) file(i).renameTo(file(i + 1))
                out = FileOutputStream(file(0), true)
            }
            val o = out ?: return
            for (l in lines) o.write(l.toByteArray())
            o.flush()
            if (sync) o.fd.sync()
        } catch (_: Exception) {
            runCatching { out?.close() }
            out = null
        }
    }

    // ---------------- 卡住偵測 ----------------

    @Volatile private var lastPong = 0L

    /** 背景每秒確認主執行緒有沒有回應；超過 2 秒沒回應就記下它卡在哪裡（之後每 2 秒再記一次）。 */
    private fun startWatchdog() {
        val main = Handler(Looper.getMainLooper())
        val pong = Runnable { lastPong = SystemClock.uptimeMillis() }
        lastPong = SystemClock.uptimeMillis()
        Thread({
            var stuckSince = 0L
            var lastDump = 0L
            while (true) {
                main.post(pong)
                try { Thread.sleep(1000) } catch (_: InterruptedException) { return@Thread }
                val now = SystemClock.uptimeMillis()
                val late = now - lastPong
                if (late > 2000) {
                    if (stuckSince == 0L) stuckSince = lastPong
                    if (now - lastDump >= 2000) {
                        lastDump = now
                        val st = Looper.getMainLooper().thread.stackTrace.joinToString("\n") { "    at $it" }
                        urgent("HANG", "主執行緒已經 ${now - stuckSince} ms 沒回應，目前卡在：\n$st")
                    }
                } else if (stuckSince != 0L) {
                    urgent("HANG", "主執行緒恢復，總共卡了約 ${lastPong - stuckSince} ms")
                    stuckSince = 0L
                    lastDump = 0L
                }
            }
        }, "DiagWatchdog").apply { isDaemon = true; start() }
    }

    // ---------------- 上次為什麼被關掉 ----------------

    private fun recordExitReasons() {
        if (Build.VERSION.SDK_INT < 30) return
        val sp = app.getSharedPreferences("diag", Context.MODE_PRIVATE)
        val seen = sp.getLong("lastExit", 0L)
        val list = try {
            app.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(app.packageName, 0, 8)
        } catch (e: Exception) { return }
        val fresh = list.filter { it.timestamp > seen }.sortedBy { it.timestamp }
        for (x in fresh) {
            val sb = StringBuilder()
            sb.append("上次結束：").append(SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(x.timestamp)))
                .append("　原因 ").append(reasonName(x.reason)).append("（").append(x.reason).append("）")
                .append("　狀態碼 ").append(x.status)
                .append("　重要度 ").append(x.importance)
                .append("　說明 ").append(x.description ?: "-")
            if (x.reason == ApplicationExitInfo.REASON_ANR || x.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                runCatching {
                    x.traceInputStream?.use { s ->
                        val buf = ByteArray(96 * 1024)
                        val n = s.read(buf).coerceAtLeast(0)
                        sb.append("\n--- 系統記的 trace（前 ").append(n / 1024).append(" KB）---\n").append(String(buf, 0, n))
                    }
                }
            }
            urgent("EXIT", sb.toString())
        }
        fresh.lastOrNull()?.let { sp.edit().putLong("lastExit", it.timestamp).apply() }
    }

    private fun reasonName(r: Int): String = when (r) {
        ApplicationExitInfo.REASON_ANR -> "卡住沒回應 ANR"
        ApplicationExitInfo.REASON_CRASH -> "閃退"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生程式閃退"
        ApplicationExitInfo.REASON_EXIT_SELF -> "App 自己結束"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "記憶體不足"
        ApplicationExitInfo.REASON_SIGNALED -> "被系統訊號結束"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "使用者強制停止"
        ApplicationExitInfo.REASON_USER_STOPPED -> "使用者停止"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "資源用量過高"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "初始化失敗"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "權限變更"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "相依程式結束"
        ApplicationExitInfo.REASON_OTHER -> "其他（可能是重開機或更新）"
        else -> "未知"
    }

    // ---------------- 匯出 ----------------

    /** 匯出用的 zip 位置（UpdateFileProvider 會開放這個檔案給分享對象讀）。 */
    fun zipFile(ctx: Context): File = File(File(ctx.cacheDir, "diag"), "diag.zip")

    /**
     * 打包 info.txt（裝置和設定）、diag-*.log、這個 App 自己的 logcat，再用系統分享傳出去。
     * info 在主執行緒先收好，打包在背景做；done(true/false) 回到主執行緒。
     */
    fun export(info: String, done: (Boolean) -> Unit) {
        if (!on) { done(false); return }
        val main = Handler(Looper.getMainLooper())
        Thread({
            val ok = try {
                synchronized(lock) {
                    val batch = ArrayList<String>()
                    queue.drainTo(batch)
                    write(batch, sync = true)
                }
                val logcat = runCatching {
                    val p = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "threadtime", "-t", "30000"))
                    val text = p.inputStream.bufferedReader().readText()
                    p.waitFor()
                    text
                }.getOrElse { "無法讀取 logcat：$it" }
                val zip = zipFile(app)
                zip.parentFile?.mkdirs()
                ZipOutputStream(FileOutputStream(zip)).use { z ->
                    fun put(name: String, bytes: ByteArray) {
                        z.putNextEntry(ZipEntry(name)); z.write(bytes); z.closeEntry()
                    }
                    put("info.txt", info.toByteArray())
                    synchronized(lock) {
                        for (i in KEEP_FILES - 1 downTo 0) file(i).takeIf { it.exists() }?.let { put(it.name, it.readBytes()) }
                    }
                    put("logcat.txt", logcat.toByteArray())
                }
                true
            } catch (e: Exception) {
                log("DIAG", "匯出失敗：$e")
                false
            }
            main.post {
                if (ok) {
                    val uri = Uri.parse("content://${app.packageName}.update/diag.zip")
                    val send = Intent(Intent.ACTION_SEND).setType("application/zip")
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    send.clipData = ClipData.newRawUri("diag.zip", uri)
                    val chooser = Intent.createChooser(send, null)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    val sent = runCatching { Session.startExternal(chooser) }.isSuccess
                    done(sent)
                } else done(false)
            }
        }, "DiagExport").start()
    }
}
