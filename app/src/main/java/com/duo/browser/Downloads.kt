package com.duo.browser

import android.Manifest
import android.app.DownloadManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder

/**
 * 網頁上的檔案下載（PDF 以外）：App 自己下載，存到「下載」資料夾，下屏顯示進度。
 * 帶上這個分頁的 Cookie、User-Agent、來源網頁，需要登入的網站也能下載；不用再跳到其他瀏覽器。
 *
 * 不用系統的「下載管理員」：RP Duo／AYN 這類掌機上它常被系統限制，排進去的下載永遠不會開始。
 * data: 網址（網頁自己產生的小檔案）直接解碼存檔。
 */
object Downloads {
    private var cleaned = false

    /** 開始下載。回傳 false = 不支援（例如 blob: 網址），呼叫端自己處理。 */
    fun start(url: String, ua: String?, contentDisposition: String?, mime: String?,
              referer: String?, cookies: CookieManager): Boolean {
        cleanupStuck()
        return when (Uri.parse(url).scheme?.lowercase()) {
            "http", "https" -> { fetch(url, ua, contentDisposition, mime, referer, cookies); true }
            "data" -> { saveDataUrl(url, contentDisposition); true }
            else -> false
        }
    }

    /**
     * 2.2.0 測試版曾交給系統下載管理員、卻一直沒開始的下載：清掉（只會查到本 App 自己排的），
     * 免得哪天系統放行時突然冒出一堆檔案。
     */
    private fun cleanupStuck() {
        if (cleaned) return
        cleaned = true
        Thread {
            try {
                val dm = Session.app.getSystemService(DownloadManager::class.java)
                val q = DownloadManager.Query().setFilterByStatus(
                    DownloadManager.STATUS_PENDING or DownloadManager.STATUS_PAUSED or DownloadManager.STATUS_RUNNING)
                val ids = mutableListOf<Long>()
                dm.query(q)?.use { c -> while (c.moveToNext()) ids += c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)) }
                if (ids.isNotEmpty()) dm.remove(*ids.toLongArray())
            } catch (_: Exception) {}
        }.start()
    }

    // ---------------- 下拉通知 ----------------

    private const val CHANNEL = "download_progress"
    private var nextNotifyId = 2000
    private var askedNotify = false

    private fun nm() = Session.app.getSystemService(NotificationManager::class.java)

    /** 通知可以顯示嗎（沒允許時進度改顯示在畫面上） */
    private fun notifyOk(): Boolean = nm().areNotificationsEnabled()

    /**
     * 一般重要性（不是「靜音」）：掌機橫向的通知欄很矮，靜音區要往下捲才看得到。
     * 不發聲、不震動，所以不會吵。
     */
    private fun ensureChannel() {
        val m = nm()
        m.getNotificationChannel("downloads")?.let { m.deleteNotificationChannel("downloads") } // 測試版用過的靜音頻道
        if (m.getNotificationChannel(CHANNEL) == null) {
            m.createNotificationChannel(NotificationChannel(CHANNEL, L.t("下載", "下载", "Downloads"),
                NotificationManager.IMPORTANCE_DEFAULT).apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            })
        }
    }

    /** Android 13 起要使用者允許才能發通知：第一次下載時問一次（拒絕了就用畫面上的進度） */
    private fun askNotifyPermission() {
        if (Build.VERSION.SDK_INT < 33) return
        if (Session.app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        if (askedNotify) return   // 每次開 App 最多問一次（拒絕兩次後系統也不會再跳出）
        askedNotify = true
        try { Session.dialogActivity()?.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7301) } catch (_: Exception) {}
    }

    private fun mb(b: Long) = String.format(java.util.Locale.US, "%.1f", b / 1048576.0)

    private fun progressNotice(id: Int, name: String, got: Long, total: Long) {
        val pct = if (total > 0) (got * 100 / total).toInt().coerceIn(0, 100) else -1
        val detail = if (total > 0) "$pct%  ·  ${mb(got)} / ${mb(total)} MB" else if (got > 0) "${mb(got)} MB" else L.t("準備下載…", "准备下载…", "Starting…")
        val n = Notification.Builder(Session.app, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(name)
            .setContentText(detail)
            .setSubText(if (pct >= 0) "$pct%" else if (got > 0) "${mb(got)} MB" else null) // 收合時也看得到
            .setProgress(100, pct.coerceAtLeast(0), pct < 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .build()
        try { nm().notify(id, n) } catch (_: Exception) {}
    }

    private fun doneNotice(id: Int, name: String, item: Uri?, type: String?, ok: Boolean) {
        val b = Notification.Builder(Session.app, CHANNEL)
            .setSmallIcon(if (ok) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
            .setContentTitle(name)
            .setContentText(if (ok) L.t("下載完成，點一下開啟", "下载完成，点一下打开", "Download complete — tap to open")
                else L.t("下載失敗", "下载失败", "Download failed"))
            .setAutoCancel(true)
        if (ok && item != null) {
            // 點通知用其他 App 開啟檔案（只給讀取權限）
            val open = Intent(Intent.ACTION_VIEW).setDataAndType(item, type ?: "*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            b.setContentIntent(PendingIntent.getActivity(Session.app, id, Intent.createChooser(open, null)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        try { nm().notify(id, b.build()) } catch (_: Exception) {}
    }

    private fun fetch(url: String, ua: String?, cd: String?, mime: String?, referer: String?, cookies: CookieManager) {
        var name = fileName(url, cd, mime)
        val id = nextNotifyId++
        ensureChannel()
        askNotifyPermission()
        if (notifyOk()) {
            progressNotice(id, name, 0, -1)
            Session.ui?.flash(L.t("開始下載：", "开始下载：", "Downloading: ") + name +
                L.t("（進度在通知欄）", "（进度在通知栏）", " (progress in notifications)"))
        } else Session.ui?.showFileProgress(L.t("下載 ", "下载 ", "Downloading ") + name, 0, -1)
        Thread {
            var type: String? = null
            var item: Uri? = null
            val cr = Session.app.contentResolver
            val err: String? = try {
                // 自己跟隨轉址（和 PdfViewer 一樣）：每一跳只帶「那個網址自己的」Cookie。
                // 系統自動轉址會把手動加的 Cookie 標頭原封不動送到別的網站（例如下載連結轉到 CDN 或外部網站）。
                val origHost = URL(url).host
                var target = URL(url)
                var cn: HttpURLConnection? = null
                var hops = 0
                while (cn == null) {
                    val c1 = target.openConnection() as HttpURLConnection
                    c1.instanceFollowRedirects = false
                    c1.connectTimeout = 15000
                    c1.readTimeout = 30000
                    if (!ua.isNullOrBlank()) c1.setRequestProperty("User-Agent", ua)
                    cookies.getCookie(target.toString())?.takeIf { it.isNotBlank() }?.let { c1.setRequestProperty("Cookie", it) }
                    // 來源網頁只告訴原本的網站，轉到別的網站就不帶
                    if (target.host == origHost && !referer.isNullOrBlank() && referer.startsWith("http")) c1.setRequestProperty("Referer", referer)
                    val loc = if (c1.responseCode in 300..399 && hops++ < 8) c1.getHeaderField("Location") else null
                    if (loc == null) { cn = c1; continue }
                    c1.disconnect()
                    val next = URL(target, loc)
                    // 不允許從 https 降級成 http（檔案可能在傳輸中被掉包）
                    if (next.protocol != "https" && !(next.protocol == "http" && target.protocol == "http"))
                        throw IllegalStateException("insecure redirect")
                    target = next
                }
                val conn = cn!!
                try {
                    if (conn.responseCode !in 200..299) throw IllegalStateException("HTTP ${conn.responseCode}")
                    // 轉址後的回應可能才帶檔名
                    if (cd.isNullOrBlank()) conn.getHeaderField("Content-Disposition")?.let { name = fileName(conn.url.toString(), it, mime) }
                    val t = (conn.contentType?.substringBefore(';')?.trim() ?: mime)
                        ?.takeIf { it.isNotBlank() && it != "application/octet-stream" } ?: guessMime(name) ?: "application/octet-stream"
                    type = t
                    // 網址沒有副檔名（常見於圖片 CDN）時系統猜成 .bin：改用伺服器回報的類型
                    if (name.endsWith(".bin", true) && t != "application/octet-stream")
                        MimeTypeMap.getSingleton().getExtensionFromMimeType(t)?.let { name = name.dropLast(4) + "." + it }
                    // 圖片 CDN 常在檔名後面加縮放參數（例如 xxx.jpg@336w_190h.avif）：拿掉參數，副檔名用實際的格式
                    if (cd.isNullOrBlank() && t.startsWith("image/") && name.indexOf('@') > 0)
                        MimeTypeMap.getSingleton().getExtensionFromMimeType(t)?.let {
                            name = name.substringBefore('@').substringBeforeLast('.') + "." + it
                        }
                    val total = conn.contentLengthLong
                    item = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, name)
                        put(MediaStore.Downloads.MIME_TYPE, t)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }) ?: throw IllegalStateException("insert")
                    // 系統遇到同名檔案會自動改名（例如加上 (1)），通知和提示用實際的檔名
                    try {
                        cr.query(item!!, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use { c ->
                            if (c.moveToFirst()) c.getString(0)?.let { name = it }
                        }
                    } catch (_: Exception) {}
                    val n = name
                    cr.openOutputStream(item!!)?.use { out -> copy(conn, out, total, id, n) } ?: throw IllegalStateException("open")
                    cr.update(item!!, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                    null
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                item?.let { try { cr.delete(it, null, null) } catch (_: Exception) {} }
                item = null
                L.t("下載失敗：", "下载失败：", "Download failed: ") + name
            }
            val ok = err == null
            Session.main.post {
                val msg = err ?: (L.t("已下載到「下載」資料夾：", "已下载到“下载”文件夹：", "Saved to Downloads: ") + name)
                if (notifyOk()) {
                    doneNotice(id, name, item, type, ok)
                    Session.ui?.flash(msg)
                } else Session.ui?.endFileProgress(msg)
            }
        }.start()
    }

    private fun copy(conn: HttpURLConnection, out: OutputStream, total: Long, id: Int, name: String) {
        val label = L.t("下載 ", "下载 ", "Downloading ") + name
        val buf = ByteArray(64 * 1024)
        var got = 0L
        var last = 0L
        conn.inputStream.use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                got += n
                val now = System.currentTimeMillis()
                // 通知不要更新太頻繁（系統會擋），畫面上的進度可以快一點
                val notify = notifyOk()
                if (now - last > (if (notify) 700 else 200)) {
                    last = now
                    val g = got
                    if (notify) progressNotice(id, name, g, total)
                    else Session.main.post { Session.ui?.showFileProgress(label, g, total) }
                }
            }
        }
    }

    /** data:[mime][;base64],內容 → 存到「下載」資料夾 */
    private fun saveDataUrl(url: String, cd: String?) {
        try {
            val comma = url.indexOf(',')
            if (comma < 0) throw IllegalArgumentException()
            val meta = url.substring(5, comma)
            val mime = meta.substringBefore(';').ifBlank { "text/plain" }
            val payload = url.substring(comma + 1)
            val bytes = if (meta.endsWith(";base64", true)) Base64.decode(payload, Base64.DEFAULT)
                else URLDecoder.decode(payload, "UTF-8").toByteArray()
            if (bytes.size > 50 * 1024 * 1024) throw IllegalArgumentException()
            val name = saveBytes(fileName("download", cd, mime), mime, bytes)
            Session.ui?.flash(L.t("已下載到「下載」資料夾：", "已下载到“下载”文件夹：", "Saved to Downloads: ") + name)
        } catch (e: Exception) {
            Session.ui?.flash(L.t("無法下載這個檔案", "无法下载这个文件", "Couldn't download this file"))
        }
    }

    /** 把內容存成「下載」資料夾裡的一個檔案，回傳實際的檔名（同名時系統會自動改名）；失敗會丟出例外，不留半個檔案。 */
    fun saveBytes(name: String, mime: String, bytes: ByteArray): String {
        val cr = Session.app.contentResolver
        val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }) ?: throw IllegalStateException("insert")
        try {
            cr.openOutputStream(uri)?.use { it.write(bytes) } ?: throw IllegalStateException("open")
            cr.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            try { cr.delete(uri, null, null) } catch (_: Exception) {}
            throw e
        }
        return try {
            cr.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (_: Exception) { null } ?: name
    }

    private fun guessMime(name: String): String? =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())

    /**
     * 檔名：Content-Disposition 的 filename*（UTF-8，中文檔名靠這個）→ filename → 系統的猜法。
     * 拿掉路徑和不能用的字元。
     */
    fun fileName(url: String, cd: String?, mime: String?): String {
        var name: String? = null
        if (!cd.isNullOrBlank()) {
            Regex("""filename\*\s*=\s*([^']*)'[^']*'([^;]+)""", RegexOption.IGNORE_CASE).find(cd)?.let { m ->
                val cs = m.groupValues[1].ifBlank { "UTF-8" }
                name = try { URLDecoder.decode(m.groupValues[2].trim().trim('"').replace("+", "%2B"), cs) } catch (_: Exception) { null }
            }
            if (name.isNullOrBlank()) Regex("""filename\s*=\s*"([^"]+)"|filename\s*=\s*([^;]+)""", RegexOption.IGNORE_CASE).find(cd)?.let { m ->
                name = (m.groups[1]?.value ?: m.groupValues[2]).trim()
                // 有些網站把 UTF-8 檔名用 %xx 寫在 filename 裡
                if (name!!.contains('%')) name = try { URLDecoder.decode(name!!.replace("+", "%2B"), "UTF-8") } catch (_: Exception) { name }
            }
        }
        if (name.isNullOrBlank()) name = URLUtil.guessFileName(url, cd, mime)
        var n = name!!.substringAfterLast('/').substringAfterLast('\\')
            // 控制字元和 Unicode 雙向控制字元（U+202E 之類可以把「xxx‮fdp.apk」顯示成「xxxkpa.pdf」偽裝副檔名）
            .replace(Regex("""[:*?"<>|\u0000-\u001f\u007f‎‏‪-‮⁦-⁩]"""), "_").trim().trimStart('.')
        if (n.isBlank()) n = "download"
        if (!n.contains('.') && mime != null) {
            MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.let { n += ".$it" }
        }
        return n.take(150)
    }
}
