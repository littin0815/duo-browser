package com.duo.browser

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 檢查更新：讀 GitHub 上最新的 Release（版本號、更新內容、APK），和雙屏漫畫同一套做法。
 * 有新版時跳出更新視窗，可以在 App 裡直接下載、驗證、安裝。
 *
 * 發新版的方法：在 GitHub 建一個 Release，tag 寫 v2.3.0，說明寫更新內容（Markdown），附上 APK。
 * 查詢時只向 api.github.com 要公開的 Release 資訊，不送出任何使用者資料。
 */
object UpdateChecker {
    private const val DAY = 24L * 60 * 60 * 1000
    const val APK_MIME = "application/vnd.android.package-archive"

    class Release(
        val version: String,
        val page: String,
        val notes: String,
        val apkUrl: String?,
        val apkSize: Long,
        val sha256: String?,
    )

    /** 這次執行查到的最新 Release（App 重開後要重新查才有） */
    @Volatile var release: Release? = null
        private set

    val enabled: Boolean get() = AppInfo.UPDATE_REPO.isNotBlank()

    fun currentVersion(): String = try {
        Session.app.packageManager.getPackageInfo(Session.app.packageName, 0).versionName ?: ""
    } catch (e: Exception) {
        ""
    }

    val updateAvailable: Boolean
        get() {
            val latest = Session.prefs.latestVersion
            return latest.isNotEmpty() && isNewer(latest, currentVersion())
        }

    /** a 是否比 b 新（逐段比較數字，例如 1.10.0 > 1.9.3） */
    fun isNewer(a: String, b: String): Boolean {
        fun parts(v: String) = v.trim().removePrefix("v").removePrefix("V").split('.', '-').map { it.toIntOrNull() ?: 0 }
        val pa = parts(a); val pb = parts(b)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0 }; val y = pb.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /**
     * @param force true = 不管上次什麼時候檢查都馬上查（「關於」頁的按鈕、選單的新版本卡片）
     * @param onDone 結果：true 有新版、false 已是最新、null 查詢失敗或未啟用。
     *               沒給 onDone 時（App 啟動時的自動檢查），有新版就直接跳出更新視窗。
     */
    fun check(force: Boolean = false, onDone: ((Boolean?) -> Unit)? = null) {
        if (!enabled) { onDone?.invoke(null); return }
        val p = Session.prefs
        val now = System.currentTimeMillis()
        if (!force && now - p.lastUpdateCheck < DAY) { onDone?.invoke(updateAvailable); return }
        Thread {
            val result: Boolean? = try {
                val r = fetchLatest()
                p.lastUpdateCheck = now
                p.latestVersion = r.version
                release = r
                updateAvailable
            } catch (e: Exception) {
                null
            }
            Session.main.post {
                if (onDone != null) onDone(result)
                else if (result == true) Session.main.postDelayed({ Session.ui?.showUpdateDialog() }, 1500)
            }
        }.start()
    }

    private fun fetchLatest(): Release {
        val conn = URL("https://api.github.com/repos/${AppInfo.UPDATE_REPO}/releases/latest").openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("User-Agent", "DuoBrowser")
        val text = try {
            if (conn.responseCode != 200) throw IllegalStateException("HTTP ${conn.responseCode}")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
        val j = JSONObject(text)
        val tag = j.optString("tag_name", "")
        val version = tag.trim().removePrefix("v").removePrefix("V")
        if (version.isEmpty()) throw IllegalStateException("no tag")
        var apkUrl: String? = null; var size = 0L; var sha: String? = null
        val assets = j.optJSONArray("assets")
        if (assets != null) for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            if (!a.optString("name").endsWith(".apk", ignoreCase = true)) continue
            val url = a.optString("browser_download_url")
            if (!url.startsWith("https://github.com/")) continue
            apkUrl = url
            size = a.optLong("size")
            sha = a.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")?.lowercase()
            break
        }
        return Release(
            version = version,
            page = j.optString("html_url").takeIf { it.startsWith("https://github.com/") }
                ?: "https://github.com/${AppInfo.UPDATE_REPO}/releases",
            notes = j.optString("body", ""),
            apkUrl = apkUrl, apkSize = size, sha256 = sha,
        )
    }

    // ---------------- 下載與安裝 ----------------

    class Download {
        @Volatile var cancelled = false
    }

    /** 下載後的 APK 放這裡（UpdateFileProvider 只開放這一個檔案給系統安裝程式讀） */
    fun apkFile(): File = File(File(Session.app.cacheDir, "update"), "update.apk")

    /** 已下載並驗證過的版本（視窗被關掉或介面重建後，再打開就直接是「安裝」，不用重新下載） */
    @Volatile private var readyVersion: String? = null

    fun isReady(r: Release): Boolean = readyVersion == r.version && apkFile().exists()

    /** 按了「安裝」但被帶去允許「安裝不明應用程式」：回來後如果已經允許，就自動接著安裝 */
    private var pendingInstall = false

    fun resumePendingInstall() {
        if (!pendingInstall) return
        if (!Session.app.packageManager.canRequestPackageInstalls()) return
        pendingInstall = false
        install()
    }

    /**
     * 背景下載 APK，驗證 SHA-256（GitHub 有提供時）、套件名稱和版本。
     * onProgress、onDone 都在主執行緒呼叫；onDone(null) 表示成功，否則是給使用者看的錯誤訊息。
     */
    fun download(r: Release, onProgress: (Long, Long) -> Unit, onDone: (String?) -> Unit): Download {
        val job = Download()
        val url = r.apkUrl
        if (url == null) { onDone(L.t("這個版本沒有附 APK", "这个版本没有附 APK", "This release has no APK")); return job }
        Thread {
            val f = apkFile()
            readyVersion = null
            val err: String? = try {
                f.parentFile?.mkdirs()
                f.parentFile?.listFiles()?.forEach { it.delete() }
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 10000
                conn.readTimeout = 20000
                conn.setRequestProperty("User-Agent", "DuoBrowser")
                val md = MessageDigest.getInstance("SHA-256")
                try {
                    if (conn.responseCode != 200) throw IllegalStateException("HTTP ${conn.responseCode}")
                    val total = conn.contentLengthLong.takeIf { it > 0 } ?: r.apkSize
                    var got = 0L
                    var lastPost = 0L
                    conn.inputStream.use { input ->
                        f.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                if (job.cancelled) throw InterruptedException()
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                md.update(buf, 0, n)
                                got += n
                                val now = System.currentTimeMillis()
                                if (now - lastPost > 100) {
                                    lastPost = now
                                    val g = got
                                    Session.main.post { if (!job.cancelled) onProgress(g, total) }
                                }
                            }
                        }
                    }
                } finally {
                    conn.disconnect()
                }
                verify(f, md.digest(), r).also { if (it == null && !job.cancelled) readyVersion = r.version }
            } catch (e: InterruptedException) {
                null
            } catch (e: Exception) {
                L.t("下載失敗，請確認網路連線後再試一次", "下载失败，请确认网络连接后再试一次", "Download failed — check your connection and try again")
            }
            if (err != null || job.cancelled) f.delete()
            Session.main.post { if (!job.cancelled) onDone(err) }
        }.start()
        return job
    }

    private fun verify(f: File, digest: ByteArray, r: Release): String? {
        val bad = L.t("下載的檔案驗證失敗，請再試一次", "下载的文件验证失败，请再试一次", "The downloaded file failed verification — please try again")
        if (r.sha256 != null) {
            val hex = digest.joinToString("") { "%02x".format(it) }
            if (hex != r.sha256) return bad
        }
        val pm = Session.app.packageManager
        @Suppress("DEPRECATION")
        val info = pm.getPackageArchiveInfo(f.path, 0) ?: return bad
        if (info.packageName != Session.app.packageName) return bad
        if (!isNewer(info.versionName ?: "", currentVersion())) return bad
        return null
    }

    /**
     * 交給系統的安裝程式。第一次需要使用者允許「安裝不明應用程式」：先帶到設定頁，回來再按一次。
     * 回傳 true = 已開啟安裝畫面。
     */
    fun install(): Boolean {
        val app = Session.app
        if (!apkFile().exists()) return false
        if (!app.packageManager.canRequestPackageInstalls()) {
            pendingInstall = true
            try {
                Session.startExternal(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + app.packageName)))
            } catch (_: Exception) {}
            Session.ui?.flash(L.t("請允許「安裝不明應用程式」，回來後再按一次「安裝」",
                "请允许“安装未知应用”，回来后再按一次“安装”", "Allow installing apps, then come back and tap Install again"))
            return false
        }
        val uri = Uri.parse("content://${app.packageName}.update/update.apk")
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, APK_MIME)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            Session.startExternal(i); true
        } catch (e: Exception) {
            false
        }
    }
}
