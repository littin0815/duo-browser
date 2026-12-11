package com.duo.browser

import android.database.ContentObserver
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.provider.Settings
import android.view.OrientationEventListener
import android.view.Surface

/**
 * 自動轉向：依機身方向自動切換 橫屏／豎屏（上屏在右）／逆轉豎屏（上屏在左）。
 *
 * App 在系統層面一直固定橫屏（豎屏是 App 自己把畫面轉過來畫），所以不能靠系統旋轉，
 * 這裡自己讀重力感應器。設定裡「豎屏模式」開著、選「自動」，而且系統的「自動旋轉」也開著才會轉；
 * 系統設定只讀不改。
 *
 * - 新方向要穩定 [STABLE_MS] 才切換；角度在兩個方向中間（離中心超過 [WINDOW_DEG]）時不切，免得來回跳。
 * - 平放（判斷不出方向）、手指碰著螢幕、橫屏倒過來拿時都不切。
 * - 長按 Select 手動切換會把設定改成「手動」，之後就不再聽感應器。
 */
object AutoRotate {
    enum class Orient { LANDSCAPE, PORTRAIT, PORTRAIT_REV }

    private const val STABLE_MS = 500L
    private const val WINDOW_DEG = 35

    private var listener: OrientationEventListener? = null
    private var observer: ContentObserver? = null
    /** 感應器目前判斷的方向（null = 判斷不出來）、從什麼時候開始。 */
    private var seen: Orient? = null
    private var seenSince = 0L

    /** 系統的「自動旋轉」開著。 */
    fun systemOn(): Boolean = try {
        Settings.System.getInt(Session.app.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
    } catch (_: Exception) { false }

    /** 自動轉向實際在作用（豎屏模式開著、選自動，系統的自動旋轉也開著）。 */
    val active: Boolean get() = Session.isReady && Session.prefs.portraitMode && Session.prefs.autoRotate && systemOn()

    /** 開關或 App 前景／背景改變時呼叫：該聽感應器就聽，不該就停。 */
    fun update(foreground: Boolean) {
        if (!Session.isReady) return
        ensureObserver()
        val want = foreground && active
        if (want && listener == null) start() else if (!want && listener != null) stop()
    }

    private fun start() {
        val l = object : OrientationEventListener(Session.app) {
            override fun onOrientationChanged(deg: Int) = onAngle(deg)
        }
        if (!l.canDetectOrientation()) return
        seen = null
        l.enable()
        listener = l
    }

    private fun stop() {
        listener?.disable()
        listener = null
        Session.main.removeCallbacks(check)
    }

    /** 系統自動旋轉被開／關：跟著開始或停止，設定頁的提示也要更新。 */
    private fun ensureObserver() {
        if (observer != null) return
        val o = object : ContentObserver(Session.main) {
            override fun onChange(selfChange: Boolean) = Session.onAutoRotateChanged()
        }
        try {
            Session.app.contentResolver.registerContentObserver(
                Settings.System.getUriFor(Settings.System.ACCELEROMETER_ROTATION), false, o)
            observer = o
        } catch (_: Exception) {}
    }

    /** App 在上屏顯示時上屏的畫面旋轉（App 固定橫屏）。 */
    private var topRot = Surface.ROTATION_90

    /**
     * 機身平常拿（上屏在上、橫的）時感應器的角度：依上屏的畫面旋轉換算。
     * 只在 App 還顯示在上屏、上屏是橫的時候讀：雙分頁時上屏回桌面，系統會照桌面的需求把上屏轉成直的，
     * 拿那個旋轉換算會把機身方向判斷錯（豎屏變橫屏、橫屏變逆轉豎屏），所以沿用上次記下的值。
     */
    private fun landscapeDeg(): Int {
        try {
            val d = Session.app.getSystemService(DisplayManager::class.java).getDisplay(Session.topDisplay)
            if (d != null && Session.isShownOn(Session.topDisplay)) {
                val p = android.graphics.Point()
                @Suppress("DEPRECATION") d.getRealSize(p)
                if (p.x > p.y) topRot = d.rotation
            }
        } catch (_: Exception) {}
        val r = when (topRot) { Surface.ROTATION_90 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_270 -> 270; else -> 0 }
        return (360 - r) % 360
    }

    private fun near(deg: Int, center: Int): Boolean {
        val d = Math.abs(((deg - center) % 360 + 540) % 360 - 180)
        return d <= WINDOW_DEG
    }

    private fun classify(deg: Int): Orient? {
        if (deg == OrientationEventListener.ORIENTATION_UNKNOWN) return null
        val l = landscapeDeg()
        return when {
            near(deg, l) -> Orient.LANDSCAPE
            // 機身順時針轉 90 度：上屏跑到右邊
            near(deg, (l + 90) % 360) -> Orient.PORTRAIT
            near(deg, (l + 270) % 360) -> Orient.PORTRAIT_REV
            else -> null
        }
    }

    private fun onAngle(deg: Int) {
        val o = classify(deg)
        if (o != seen) {
            seen = o
            seenSince = SystemClock.uptimeMillis()
            Session.main.removeCallbacks(check)
            if (o != null) Session.main.postDelayed(check, STABLE_MS)
        }
    }

    private val check = Runnable { apply() }

    private fun apply() {
        val o = seen ?: return
        if (!active || listener == null) return
        if (SystemClock.uptimeMillis() - seenSince < STABLE_MS) { Session.main.postDelayed(check, STABLE_MS); return }
        // 手指正碰著螢幕：等放開再說
        if (Session.engine.touching) { Session.main.postDelayed(check, 300); return }
        if (o != Session.currentOrient()) Session.setOrient(o, manual = false)
    }
}
