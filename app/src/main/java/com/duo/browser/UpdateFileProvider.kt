package com.duo.browser

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * 把下載好的更新 APK 交給系統安裝程式讀取（Android 7 之後不能直接給 file:// 路徑）。
 * 只開放 cache/update/update.apk 這一個檔案、只能讀；不對外公開，只靠安裝時的單次授權。
 */
class UpdateFileProvider : ContentProvider() {
    /** 只有測試版（可除錯）才開放問題紀錄 */
    private fun isDiag(uri: Uri) = uri.pathSegments == listOf("diag.zip") &&
        (context!!.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private fun file(uri: Uri): File {
        // 測試版的問題紀錄匯出檔（cache/diag/diag.zip）也從這裡分享出去
        val f = if (isDiag(uri)) Diag.zipFile(context!!)
        else if (uri.pathSegments == listOf("update.apk")) File(File(context!!.cacheDir, "update"), "update.apk")
        else throw FileNotFoundException()
        if (!f.exists()) throw FileNotFoundException()
        return f
    }

    override fun onCreate() = true

    override fun getType(uri: Uri) = if (isDiag(uri)) "application/zip" else UpdateChecker.APK_MIME

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("read only")
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val f = file(uri)
        val cols = projection?.filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }?.toTypedArray()
            ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(cols).apply {
            addRow(cols.map { if (it == OpenableColumns.SIZE) f.length() else if (isDiag(uri)) diagName() else "DuoBrowser-update.apk" })
        }
    }

    private fun diagName() = "DuoBrowser-log-" +
        java.text.SimpleDateFormat("MMdd-HHmm", java.util.Locale.US).format(java.util.Date()) + ".zip"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
