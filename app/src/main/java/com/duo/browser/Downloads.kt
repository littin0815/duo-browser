package com.duo.browser

import android.app.DownloadManager
import android.content.ContentValues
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
            "http", "https" -> { fetch(url, ua, contentDisposition, mime, referer, cookies.getCookie(url)); true }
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

    private fun fetch(url: String, ua: String?, cd: String?, mime: String?, referer: String?, cookie: String?) {
        var name = fileName(url, cd, mime)
        val label = L.t("下載 ", "下载 ", "Downloading ") + name
        Session.ui?.showFileProgress(label, 0, -1)
        Thread {
            var item: Uri? = null
            val cr = Session.app.contentResolver
            val err: String? = try {
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 15000
                conn.readTimeout = 30000
                if (!ua.isNullOrBlank()) conn.setRequestProperty("User-Agent", ua)
                if (!cookie.isNullOrBlank()) conn.setRequestProperty("Cookie", cookie)
                if (!referer.isNullOrBlank() && referer.startsWith("http")) conn.setRequestProperty("Referer", referer)
                try {
                    if (conn.responseCode !in 200..299) throw IllegalStateException("HTTP ${conn.responseCode}")
                    // 轉址後的回應可能才帶檔名
                    if (cd.isNullOrBlank()) conn.getHeaderField("Content-Disposition")?.let { name = fileName(conn.url.toString(), it, mime) }
                    val type = (conn.contentType?.substringBefore(';')?.trim() ?: mime)
                        ?.takeIf { it.isNotBlank() && it != "application/octet-stream" } ?: guessMime(name) ?: "application/octet-stream"
                    val total = conn.contentLengthLong
                    item = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, name)
                        put(MediaStore.Downloads.MIME_TYPE, type)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }) ?: throw IllegalStateException("insert")
                    val shown = L.t("下載 ", "下载 ", "Downloading ") + name
                    cr.openOutputStream(item!!)?.use { out -> copy(conn, out, total, shown) } ?: throw IllegalStateException("open")
                    cr.update(item!!, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                    null
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                item?.let { try { cr.delete(it, null, null) } catch (_: Exception) {} }
                L.t("下載失敗：", "下载失败：", "Download failed: ") + name
            }
            Session.main.post {
                Session.ui?.endFileProgress(err ?: (L.t("已下載到「下載」資料夾：", "已下载到“下载”文件夹：", "Saved to Downloads: ") + name))
            }
        }.start()
    }

    private fun copy(conn: HttpURLConnection, out: OutputStream, total: Long, label: String) {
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
                if (now - last > 200) {
                    last = now
                    val g = got
                    Session.main.post { Session.ui?.showFileProgress(label, g, total) }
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
            val name = fileName("download", cd, mime)
            val cr = Session.app.contentResolver
            val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }) ?: throw IllegalStateException()
            cr.openOutputStream(uri)?.use { it.write(bytes) } ?: throw IllegalStateException()
            cr.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            Session.ui?.flash(L.t("已下載到「下載」資料夾：", "已下载到“下载”文件夹：", "Saved to Downloads: ") + name)
        } catch (e: Exception) {
            Session.ui?.flash(L.t("無法下載這個檔案", "无法下载这个文件", "Couldn't download this file"))
        }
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
            .replace(Regex("""[:*?"<>|\u0000-\u001f]"""), "_").trim().trimStart('.')
        if (n.isBlank()) n = "download"
        if (!n.contains('.') && mime != null) {
            MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.let { n += ".$it" }
        }
        return n.take(150)
    }
}
