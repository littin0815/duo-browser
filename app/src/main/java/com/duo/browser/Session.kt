package com.duo.browser

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Surface
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.widget.EditText

/**
 * 整個 App 的共用狀態（跟任何一個畫面都無關）：
 * 虛擬顯示器、WebView／分頁、介面、手把。
 *
 * 每個實體螢幕各有一個 ScreenActivity，它們只負責回報「我看得見／看不見」，
 * Session 依照目前看得見的螢幕切換成雙屏、只剩上屏、只剩下屏三種模式。
 * 所以上屏手勢回到桌面時，下屏會自動變成一般的單屏瀏覽器，
 * 之後在上屏再打開 App，就會重新擴展成雙屏。
 */
@SuppressLint("StaticFieldLeak")
object Session {
    private const val TAG = "DuoSession"
    private const val THOR_SCREEN_MODE = "dual_screen_display_mode"
    private const val THOR_TOP_ONLY = 1
    private const val THOR_BOTTOM_ONLY = 2
    val isThor = Build.MODEL.startsWith("AYN Thor", ignoreCase = true)

    lateinit var app: Context
        private set
    lateinit var prefs: Prefs
        private set
    val isReady: Boolean get() = ::prefs.isInitialized
    lateinit var engine: SpanEngine
        private set
    lateinit var gamepad: GamepadController
        private set
    var browser: Browser? = null
        private set
    var ui: BrowserUi? = null
        private set
    val main = Handler(Looper.getMainLooper())

    /** displayId → 該螢幕上的 ScreenActivity */
    private val screens = LinkedHashMap<Int, ScreenActivity>()
    private val visible = HashSet<Int>()

    var topDisplay = Display.DEFAULT_DISPLAY
        private set
    var bottomDisplay = Display.DEFAULT_DISPLAY
        private set
    /** 只有一個實體螢幕（一般手機）時，在同一個畫面上下分割模擬。 */
    var splitMode = true
        private set
    private var detected = false
    private var restoreThorTop = false

    private var pendingUrl: String? = null
    private var savedTabs: Bundle? = null
    private var paused = false
    private var uiInfo: ScreenHost? = null
    private var uiControl: ScreenHost? = null
    private var uiEditor: ScreenHost? = null
    var lastInput: Activity? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        Diag.init(app) // 測試版才會記錄
        // 測試版（debug）才開放 chrome://inspect 除錯網頁；正式版不開
        if ((app.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            android.webkit.WebView.setWebContentsDebuggingEnabled(true)
        }
        prefs = Prefs(app)
        T.cur = Palette.byId(prefs.theme) // 介面主題要在建任何畫面之前決定
        Incognito.cleanupOnStart() // 上次留下的無痕設定檔（含 App 被關掉時還開著的無痕分頁）：資料一律不留
        engine = SpanEngine()
        gamepad = GamepadController()
        if (isThor) observeThorDisplays()
        watchHomeKey()
    }

    /**
     * 下屏按 Home：上屏是 Activity，系統會自己把它收到背景；下屏是 Presentation，
     * 系統回到桌面時它還蓋在桌面上，看起來像沒反應。
     * 收到「回桌面」通知、而且最後操作的是下屏時，自己把下屏收起來（App 留在上屏繼續用），
     * 和最後操作上屏時按 Home 的效果對稱。從桌面圖示再開一次就恢復雙屏。
     */
    private fun watchHomeKey() {
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                Diag.log("KEY") { "系統關閉對話框訊號 reason=${i.getStringExtra("reason")}　最後輸入=${if (inputFromPresentation) "下屏Presentation" else "畫面${lastInput?.let { (it as? ScreenActivity)?.displayKey }}"}　上屏可見=${topDisplay in visible}　下屏Pres=${bottomPres != null}" }
                if (i.getStringExtra("reason") != "homekey") return
                if (!inputFromPresentation) { thorHandoffNow(); return }
                if (bottomPres == null) return
                if (screens[topDisplay]?.let { topDisplay in visible && !it.isFinishing } != true) return
                bottomHidden = true
                inputFromPresentation = false
                scheduleLayout()
            }
        }
        val f = android.content.IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33) app.registerReceiver(r, f, Context.RECEIVER_EXPORTED)
            else app.registerReceiver(r, f)
        } catch (e: Exception) {
            Log.w(TAG, "無法監聽 Home 鍵", e)
        }
    }

    // ---------------- 螢幕偵測 ----------------

    fun ensureDetected() {
        if (!detected) detectDisplays()
    }

    fun detectDisplays() {
        detected = true
        val dm = app.getSystemService(DisplayManager::class.java)
        val def = dm.getDisplay(Display.DEFAULT_DISPLAY)
        fun ok(d: Display) = d.displayId != Display.DEFAULT_DISPLAY &&
            (d.flags and Display.FLAG_PRIVATE) == 0 && d.isValid
        if (isThor) {
            // The built-in lower panel can have a different logical ID after a reboot.
            val lower = dm.displays.firstOrNull { ok(it) && isThorLower(it) }
            splitMode = false
            topDisplay = Display.DEFAULT_DISPLAY
            bottomDisplay = lower?.displayId ?: Display.INVALID_DISPLAY
            return
        }
        val other = dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).firstOrNull(::ok)
            ?: dm.displays.firstOrNull(::ok)
        if (def == null || other == null) {
            splitMode = true
            topDisplay = Display.DEFAULT_DISPLAY
            bottomDisplay = Display.DEFAULT_DISPLAY
            return
        }
        splitMode = false
        // 預設：解析度較大的是上螢幕（RP Duo 上 1920×1080、下 1280×960）
        val defIsTop = area(def) >= area(other)
        topDisplay = if (defIsTop) def.displayId else other.displayId
        bottomDisplay = if (defIsTop) other.displayId else def.displayId
    }

    private fun isThorLower(display: Display): Boolean = display.mode.let {
        maxOf(it.physicalWidth, it.physicalHeight) == 1240 && minOf(it.physicalWidth, it.physicalHeight) == 1080
    }

    private fun displayDesc(d: Display): String =
        "#${d.displayId} ${d.mode.physicalWidth}x${d.mode.physicalHeight} 狀態=${d.state} 旗標=${d.flags} ${d.name}"

    /** 問題紀錄匯出時附的裝置與設定資訊（測試版用）。 */
    fun diagInfo(): String = buildString {
        appendLine("Duo Browser ${UpdateChecker.currentVersion()}（${app.packageName}）")
        appendLine("裝置：${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}（${android.os.Build.DEVICE}）")
        appendLine("Android ${android.os.Build.VERSION.RELEASE}（SDK ${android.os.Build.VERSION.SDK_INT}）　${android.os.Build.DISPLAY}")
        val wv = runCatching { android.webkit.WebView.getCurrentWebViewPackage() }.getOrNull()
        appendLine("WebView：${wv?.packageName} ${wv?.versionName}")
        appendLine("isThor=$isThor　Thor 螢幕模式=${thorMode()}　splitMode=$splitMode　上屏=$topDisplay　下屏=$bottomDisplay")
        appendLine("螢幕：")
        app.getSystemService(DisplayManager::class.java).displays.forEach { appendLine("  ${displayDesc(it)}") }
        appendLine("量到的大小：$measured")
        appendLine("畫面：${screens.map { (k, a) -> "$k(task ${a.taskId}${if (k in visible) " 可見" else ""})" }}　下屏Pres=${bottomPres != null}　bottomHidden=$bottomHidden")
        appendLine("設定：豎屏模式=${prefs.portraitMode}　自動轉向=${prefs.autoRotate}　側邊工具列=${prefs.sideBar}　下屏放大裁切=${prefs.bottomCrop}　隱藏選單按鈕=${prefs.hideMenuBtn}")
        if (isThor) appendLine("頁尾繼續上推=${prefs.pageEndPushUp}")
    }

    private fun thorMode(): Int {
        if (!isThor) return 0
        return runCatching { Settings.System.getInt(app.contentResolver, THOR_SCREEN_MODE, 0) }.getOrDefault(0)
    }

    private fun thorBottomAvailable(mode: Int): Boolean {
        if (!isThor) return true
        val display = app.getSystemService(DisplayManager::class.java).getDisplay(bottomDisplay)
        return mode != THOR_TOP_ONLY && display != null && display.isValid && display.state != Display.STATE_OFF
    }

    private fun observeThorDisplays() {
        // Thor's assistant can blank a panel without changing Display.state.
        runCatching {
            app.contentResolver.registerContentObserver(Settings.System.getUriFor(THOR_SCREEN_MODE), false,
                object : ContentObserver(main) {
                    override fun onChange(selfChange: Boolean) {
                        Diag.log("DISP") { "Thor 螢幕模式改變：${thorMode()}" }
                        scheduleLayout()
                    }
                })
        }.onFailure { Log.w(TAG, "Thor screen mode unavailable", it) }
        val dm = app.getSystemService(DisplayManager::class.java)
        dm.registerDisplayListener(object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {
                Diag.log("DISP") { "螢幕新增 $displayId ${dm.getDisplay(displayId)?.let(::displayDesc)}" }
                val display = dm.getDisplay(displayId) ?: return
                if ((display.flags and Display.FLAG_PRIVATE) != 0 || !isThorLower(display)) return
                detectDisplays()
                scheduleLayout()
            }

            override fun onDisplayRemoved(displayId: Int) {
                Diag.log("DISP") { "螢幕移除 $displayId（下屏=$bottomDisplay）" }
                if (displayId != bottomDisplay) return
                dismissBottomPresentation()
                measured.remove(displayId)
                detectDisplays()
                scheduleLayout()
            }

            override fun onDisplayChanged(displayId: Int) {
                if (displayId == bottomDisplay) Diag.log("DISP") { "下屏變更 ${dm.getDisplay(displayId)?.let(::displayDesc)}" }
                if (displayId == bottomDisplay) scheduleLayout()
            }
        }, main)
    }

    /**
     * 注意：Android 12 之後，用 App 的 context 問「某個螢幕的大小」（getRealMetrics），
     * 回答的常常是 App 目前所在那個螢幕的大小（從下屏啟動時，上屏會被當成 1280×960 → 畫面被拉伸）。
     * 所以這裡用不受影響的實體解析度（Display.Mode）＋旋轉方向來估算，
     * 真正的大小則以各螢幕畫面實際量到的為準（reportSize）。
     */
    private fun estimateSize(id: Int): Pair<Int, Int> {
        val d = app.getSystemService(DisplayManager::class.java).getDisplay(id) ?: return 1920 to 1080
        val mode = d.mode
        var w = mode.physicalWidth
        var h = mode.physicalHeight
        if (d.rotation == Surface.ROTATION_90 || d.rotation == Surface.ROTATION_270) {
            val t = w; w = h; h = t
        }
        return w to h
    }

    private fun estimateDpi(id: Int): Int {
        val d = app.getSystemService(DisplayManager::class.java).getDisplay(id)
            ?: return app.resources.displayMetrics.densityDpi
        return app.createDisplayContext(d).resources.displayMetrics.densityDpi
    }

    private fun area(d: Display): Long = d.mode.physicalWidth.toLong() * d.mode.physicalHeight

    // ---------------- 實際量到的螢幕大小 ----------------

    const val SPLIT_TOP = -100
    const val SPLIT_BOTTOM = -101

    private data class Measured(val w: Int, val h: Int, val dpi: Int)

    /** key = displayId（單螢幕分割模式則是 SPLIT_TOP / SPLIT_BOTTOM） */
    private val measured = HashMap<Int, Measured>()
    private var waitSince = 0L
    private var autoRebuilds = 0

    private fun keyFor(top: Boolean) =
        if (splitMode) (if (top) SPLIT_TOP else SPLIT_BOTTOM) else (if (top) topDisplay else bottomDisplay)

    /** 設定裡開了豎屏模式（只在真的有兩個螢幕時有效）。 */
    val portraitWanted: Boolean get() = isReady && prefs.portraitMode && prefs.portrait && !splitMode

    fun reportSize(key: Int, w: Int, h: Int, dpi: Int) {
        if (measured[key] != Measured(w, h, dpi)) Diag.log("SIZE") { "螢幕$key 量到 ${w}x$h dpi $dpi" }
        measured[key] = Measured(w, h, dpi)
        if (!engine.started) scheduleLayout() else scheduleGeometryCheck()
    }

    private val geometryCheck = Runnable {
        if (!engine.started || autoRebuilds >= 3) return@Runnable
        fun off(top: Boolean): Boolean {
            val m = measured[keyFor(top)] ?: return false
            val want = m.w.toFloat() / m.h
            val have = if (top) engine.topAspect else engine.bottomAspect
            return abs(want - have) / have > 0.06f
        }
        val dpiOff = measured[keyFor(true)]?.let { it.dpi != engine.dpi } ?: false
        if (off(true) || off(false) || dpiOff) {
            Log.i(TAG, "螢幕比例與虛擬顯示器不符，重建（$measured）")
            Diag.log("REBUILD") { "螢幕比例不符自動重建 #${autoRebuilds + 1}：$measured　上屏比例=${engine.topAspect} 下屏比例=${engine.bottomAspect} dpi=${engine.dpi}" }
            autoRebuilds++
            rebuild()
        }
    }

    private fun scheduleGeometryCheck() {
        main.removeCallbacks(geometryCheck)
        main.postDelayed(geometryCheck, 600)
    }

    // ---------------- 啟動 ----------------

    /**
     * 由桌面圖示（MainActivity 跳板）呼叫。
     * - 在上屏點、或第一次啟動：開上屏畫面 → 雙屏（下屏用 Presentation）
     * - App 已在下屏單屏執行時，在下屏點：把下屏帶到前面
     */
    fun launch(from: Activity, url: String?) {
        init(from)
        detectDisplays()
        if (url != null) openUrl(url)
        bottomHidden = false
        val d = from.displayCompat().displayId
        val fresh = screens.isEmpty()
        val bottomAct = screens[bottomDisplay]
        val mode = thorMode()
        if (mode == THOR_BOTTOM_ONLY && thorBottomAvailable(mode)) {
            restoreThorTop = topDisplay !in visible
            openScreen(from, bottomDisplay)
        } else if (!splitMode && !fresh && d == bottomDisplay && bottomAct != null && !bottomAct.isFinishing) {
            moveToFront(bottomAct.taskId)
        } else {
            openScreen(from, topDisplay)
        }
        scheduleLayout()
    }

    private fun openScreen(from: Activity, d: Int) {
        val existing = screens[d]
        if (existing != null && !existing.isFinishing) {
            moveToFront(existing.taskId)
            return
        }
        val i = Intent(from, ScreenActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        val o = ActivityOptions.makeBasic().setLaunchDisplayId(d)
        try {
            from.startActivity(i, o.toBundle())
        } catch (e: Exception) {
            Log.w(TAG, "無法在螢幕 $d 開啟畫面", e)
        }
    }

    private fun moveToFront(taskId: Int) {
        try {
            app.getSystemService(ActivityManager::class.java).appTasks
                .firstOrNull { it.taskInfo.taskId == taskId }?.moveToFront()
        } catch (e: Exception) {
            Log.w(TAG, "moveToFront 失敗", e)
        }
    }

    /** 讓上屏成為系統的焦點螢幕（鍵盤只會出現在焦點螢幕上有焦點的視窗）。 */
    fun focusTopScreen() {
        // 注意：不能用 hasWindowFocus() 判斷，上屏畫面在「自己的螢幕」上一直都有焦點，
        // 但系統的焦點螢幕可能還停在下屏；moveToFront 會把焦點螢幕切到上屏。
        val a = screens[topDisplay]?.takeIf { !it.isFinishing } ?: return
        moveToFront(a.taskId)
    }

    fun openUrl(url: String) {
        val b = browser
        if (b != null) b.newTab(url, switch = true) else pendingUrl = url
    }

    // ---------------- 畫面生命週期 ----------------

    fun register(a: ScreenActivity) {
        main.removeCallbacks(shutdownIfEmpty)
        Diag.log("SCREEN") { "畫面建立 螢幕${a.displayKey} task ${a.taskId}${screens[a.displayKey]?.let { "（取代 task ${it.taskId}）" } ?: ""}" }
        screens[a.displayKey] = a
        main.post { cleanupStaleTasks(); updateRecents() }
    }

    /**
     * App 被系統回收或強制關閉後，舊的畫面 task 會殘留在多工畫面（點了也只是重開）。
     * 把「已經沒有在執行、也不是目前畫面」的 ScreenActivity task 清掉，多工畫面才會只剩一個。
     */
    private fun cleanupStaleTasks() {
        if (android.os.Build.VERSION.SDK_INT < 31) return
        val live = screens.values.map { it.taskId }.toSet()
        try {
            app.getSystemService(ActivityManager::class.java).appTasks.forEach { t ->
                val info = t.taskInfo
                val base = info.baseActivity?.className ?: info.baseIntent?.component?.className
                if (base == ScreenActivity::class.java.name && info.taskId !in live && !info.isRunning) {
                    t.finishAndRemoveTask()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "清理舊 task 失敗", e)
        }
    }

    private var closingAll = false

    /** removedByUser = 使用者在多工畫面把 App 滑掉（Activity 被結束，不是被系統回收）。 */
    fun unregister(a: ScreenActivity, removedByUser: Boolean) {
        Diag.log("SCREEN") { "畫面關閉 螢幕${a.displayKey} task ${a.taskId}　使用者滑掉=$removedByUser　App自己收=${a.finishedBySession}" }
        if (screens[a.displayKey] === a) {
            screens.remove(a.displayKey)
            visible.remove(a.displayKey)
            AutoRotate.update(visible.isNotEmpty())
        }
        if (lastInput === a) lastInput = null
        if (removedByUser && !closingAll) {
            // 對使用者來說是同一個 App：滑掉一個就兩個螢幕一起關
            closingAll = true
            screens.values.toList().forEach { it.finishedBySession = true; it.finishAndRemoveTask() }
            dismissBottomPresentation()
            bottomHidden = true
            closingAll = false
        }
        scheduleLayout()
        updateRecents()
        if (screens.isEmpty()) main.postDelayed(shutdownIfEmpty, 1500)
    }

    /**
     * 設定頁的「退出應用」：兩個螢幕一起關掉並結束整個程序（分頁平常就隨時存好；
     * 無痕分頁的資料下次啟動時由 Incognito.cleanupOnStart 清除）。
     */
    fun exitApp() {
        try { android.webkit.CookieManager.getInstance().flush() } catch (_: Exception) {}
        closingAll = true
        screens.values.toList().forEach { it.finishedBySession = true; it.finishAndRemoveTask() }
        dismissBottomPresentation()
        closingAll = false
        main.postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 400)
    }

    // ---------------- 下屏 Presentation（雙屏模式用） ----------------

    private var bottomPres: ScreenPresentation? = null
    /** 使用者在下屏按返回離開（或整個 App 被關掉）：雙屏時不再顯示下屏，直到下次從圖示開啟。 */
    private var bottomHidden = false
    /** 最後一次輸入來自下屏 Presentation（用來決定「返回到底」時要收哪個螢幕）。 */
    var inputFromPresentation = false
    private var topGoneSince = 0L
    private var bottomStartRequestedAt = 0L

    private fun canPresentOnBottom() = !splitMode && bottomDisplay != Display.DEFAULT_DISPLAY

    private fun ensureBottomPresentation(): ScreenPresentation? {
        bottomPres?.let { return it }
        val d = app.getSystemService(DisplayManager::class.java).getDisplay(bottomDisplay) ?: return null
        return try {
            ScreenPresentation(app, d).also { it.show(); bottomPres = it; Diag.log("PRES", "下屏 Presentation 建立") }
        } catch (e: Exception) {
            Diag.log("PRES", "下屏 Presentation 建立失敗：$e")
            Log.w(TAG, "下屏 Presentation 建立失敗，改用 Activity", e)
            null
        }
    }

    private fun dismissBottomPresentation() {
        val p = bottomPres ?: return
        bottomPres = null
        Diag.log("PRES", "下屏 Presentation 收起")
        p.host.screen.detach()
        try { p.dismiss() } catch (_: Exception) {}
    }

    /** 上屏按了 Home、正在把下屏交給獨立 Activity 的時間（這段時間上屏還看得到，不要把剛開的下屏 Activity 收掉）。 */
    private var thorHandoffAt = 0L

    /** Thor：上屏回到桌面後下屏一直接不上，已經先收起下屏（上屏再出現時清掉，下屏自動恢復）。 */
    private var thorGaveUp = false

    /**
     * Thor：上屏按 Home 的當下（App 還在前景）就在下屏開獨立的畫面。
     * 等上屏真的回到桌面才開的話，App 已經算在背景，系統有時會擋掉「從背景開畫面」（不會報錯），
     * 下屏就接不上（第一次按 Home 常常接不上、再試一次又可以）。
     */
    private fun thorHandoffNow() {
        if (!isThor) return
        Diag.log("HAND") { "按 Home 接手檢查：bottomHidden=$bottomHidden 下屏Pres=${bottomPres != null} 下屏畫面=${screens[bottomDisplay]?.taskId} 模式=${thorMode()} 下屏可用=${thorBottomAvailable(thorMode())} 上屏可見=${topDisplay in visible}" }
        if (bottomHidden || bottomPres == null || screens[bottomDisplay] != null) return
        if (!thorBottomAvailable(thorMode())) return
        val top = screens[topDisplay]?.takeIf { topDisplay in visible && !it.isFinishing } ?: return
        val now = SystemClock.uptimeMillis()
        if (now - thorHandoffAt < 3000) { Diag.log("HAND", "3 秒內連按 Home，略過"); return } // 連按 Home：剛開的下屏畫面還沒註冊好，不要再開一個
        thorHandoffAt = now
        Diag.log("HAND", "按 Home 當下開下屏畫面")
        bottomStartRequestedAt = 0L
        startBottomActivity(top)
        // 這次如果被系統擋掉，上屏離開後 1 秒就再試（不要等滿 3 秒：那時下屏已經在看了，換畫面很明顯）
        bottomStartRequestedAt = now - 2000
    }

    /** 上屏回到桌面後，下屏要變成獨立的 Activity（單屏瀏覽器），不然系統會把 App 當成背景。 */
    private fun startBottomActivity(from: Context = app) {
        val now = SystemClock.uptimeMillis()
        if (now - bottomStartRequestedAt < 3000) {
            Diag.log("START") { "開下屏畫面：距上次 ${now - bottomStartRequestedAt} ms，先不開" }
            return
        }
        // 已經開好（只是還沒顯示）就不要再開一個（MULTIPLE_TASK 會變成兩個畫面）
        screens[bottomDisplay]?.takeIf { !it.isFinishing }?.let { a ->
            bottomStartRequestedAt = now
            Diag.log("START") { "開下屏畫面：已經有 task ${a.taskId}，改成帶到前面" }
            try {
                app.getSystemService(ActivityManager::class.java).appTasks
                    .firstOrNull { it.taskInfo.taskId == a.taskId }?.moveToFront()
            } catch (e: Exception) {
                Log.w(TAG, "無法把下屏畫面帶到前面", e)
            }
            return
        }
        bottomStartRequestedAt = now
        val i = Intent(from, ScreenActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        val o = ActivityOptions.makeBasic().setLaunchDisplayId(bottomDisplay)
        // 接手時下屏原本就有畫面：不要閃一下啟動畫面（App 圖示）
        if (android.os.Build.VERSION.SDK_INT >= 33) o.setSplashScreenStyle(android.window.SplashScreen.SPLASH_SCREEN_STYLE_SOLID_COLOR)
        Diag.log("START") { "開下屏畫面：從${if (from is ScreenActivity) "畫面${from.displayKey}" else "App"}啟動（上屏可見=${topDisplay in visible}）" }
        try {
            from.startActivity(i, o.toBundle())
        } catch (e: Exception) {
            Diag.log("START", "開下屏畫面失敗：$e")
            Log.w(TAG, "無法在下屏開啟畫面", e)
        }
        // 系統擋掉「從背景開畫面」時不會報錯：過一下看畫面有沒有真的出來
        if (Diag.on) main.postDelayed({
            Diag.log("START") { "開下屏畫面 1.5 秒後：下屏畫面=${screens[bottomDisplay]?.taskId ?: "沒有出現（可能被系統擋掉）"}" }
        }, 1500)
    }

    private var afterBottomIme: (() -> Unit)? = null

    /**
     * 雙屏時上屏要叫出鍵盤前呼叫：讓下屏的 Presentation 成為「下屏的輸入法目標」。
     *
     * 鍵盤顯示在下屏，系統要下屏的輸入法目標是本 App 的視窗才肯叫出鍵盤。
     * 但每次鍵盤收起，系統就把目標交回下屏最前面的 Activity——雙屏時那是 Presentation 底下的系統桌面
     * （例如上屏按 Home 再回來之後），上屏怎麼點都叫不出鍵盤。
     * 做法：在下屏短暫開一個看不見的畫面（ImeFocusActivity）再關掉，下屏變成焦點螢幕的那一下，
     * 最上層的 Presentation 會拿到焦點並成為目標；接著把焦點還給上屏，再執行 then（叫出鍵盤）。
     * 回傳 false = 不是雙屏 Presentation，不需要（呼叫端照常處理）。
     */
    fun claimBottomIme(then: () -> Unit): Boolean {
        if (bottomPres == null) return false
        val from = screens[topDisplay]?.takeIf { !it.isFinishing } ?: return false
        val pending = afterBottomIme != null
        afterBottomIme = then
        if (pending) return true
        val i = Intent(from, ImeFocusActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        return try {
            from.startActivity(i, ActivityOptions.makeBasic().setLaunchDisplayId(bottomDisplay).toBundle())
            true
        } catch (e: Exception) {
            Log.w(TAG, "無法在下屏取得鍵盤焦點", e)
            afterBottomIme = null
            false
        }
    }

    /** ImeFocusActivity 關掉後：焦點還給上屏，再叫出鍵盤。 */
    fun afterImeFocus() {
        focusTopScreen()
        main.postDelayed({
            val f = afterBottomIme
            afterBottomIme = null
            f?.invoke()
        }, 120)
    }

    private fun isKeyguardLocked(): Boolean =
        app.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked ?: false

    private fun isInteractive(): Boolean =
        app.getSystemService(android.os.PowerManager::class.java)?.isInteractive ?: true

    /**
     * 多工畫面只顯示一個 App：保留上屏的 task，把其他螢幕的 task 從最近使用中隱藏。
     * 上屏不存在時（只剩下屏），下屏就會出現在多工畫面裡。
     */
    private fun updateRecents() {
        val am = app.getSystemService(ActivityManager::class.java)
        val tasks = try { am.appTasks } catch (e: Exception) { return }
        val topAlive = screens[topDisplay]?.takeIf { !it.isFinishing } != null
        for ((d, a) in screens) {
            val exclude = !splitMode && topAlive && d != topDisplay
            try {
                tasks.firstOrNull { it.taskInfo.taskId == a.taskId }?.setExcludeFromRecents(exclude)
            } catch (_: Exception) {
            }
        }
    }

    /** 這個螢幕上 App 的畫面正顯示著（沒被其他 App 或桌面蓋住）。 */
    fun isShownOn(display: Int): Boolean = display in visible

    fun setVisible(a: ScreenActivity, v: Boolean) {
        Diag.log("SCREEN") { "畫面${if (v) "顯示" else "隱藏"} 螢幕${a.displayKey} task ${a.taskId}${if (screens[a.displayKey] !== a) "（不是目前的畫面，略過）" else ""}" }
        if (screens[a.displayKey] !== a) return
        if (v) visible.add(a.displayKey) else visible.remove(a.displayKey)
        AutoRotate.update(visible.isNotEmpty())
        scheduleLayout()
    }

    private val layoutRunnable = Runnable { applyLayout() }
    private var lastLayoutLog = ""

    private fun scheduleLayout() {
        main.removeCallbacks(layoutRunnable)
        main.postDelayed(layoutRunnable, 60)
    }

    private fun applyLayout() {
        val mode = thorMode()
        val bottomAvailable = thorBottomAvailable(mode)
        val visibleTop = screens[topDisplay]?.takeIf { topDisplay in visible && !it.isFinishing }
        val topAct = visibleTop?.takeUnless { mode == THOR_BOTTOM_ONLY && bottomAvailable }
        val botAct = screens[bottomDisplay]?.takeIf { bottomDisplay in visible && !it.isFinishing }
        if (visibleTop != null) thorGaveUp = false // 回到 App 了：下屏照常恢復
        if (mode != THOR_BOTTOM_ONLY && restoreThorTop && botAct != null) {
            restoreThorTop = false
            openScreen(botAct, topDisplay)
        }
        val th: ScreenHost?
        var bh: ScreenHost? = null
        if (splitMode) {
            th = topAct?.topHost; bh = topAct?.bottomHost
        } else {
            th = topAct?.host
            val now = SystemClock.uptimeMillis()
            if (!bottomAvailable) {
                dismissBottomPresentation()
                topGoneSince = 0L
            } else if (topAct != null) {
                // 雙屏：下屏用 Presentation；若下屏還留著單屏用的 Activity，就收掉它
                topGoneSince = 0L
                if (bottomHidden) {
                    dismissBottomPresentation()
                } else if (canPresentOnBottom()) {
                    val p = ensureBottomPresentation()
                    if (p != null) {
                        bh = p.host
                        // Thor 按 Home 時先開的下屏畫面：上屏還沒真的離開，先別收掉（見 thorHandoffNow）
                        val handingOff = isThor && now - thorHandoffAt < 3000
                        screens[bottomDisplay]?.let { a ->
                            if (!a.isFinishing && !handingOff) {
                                Diag.log("SCREEN") { "雙屏恢復：收掉下屏畫面 task ${a.taskId}" }
                                a.finishedBySession = true; a.finishAndRemoveTask()
                                // 按了 Home 卻沒真的離開：下屏畫面搶走的焦點還給上屏（不然上屏叫不出鍵盤、手把沒反應）
                                if (isThor && thorHandoffAt != 0L) { thorHandoffAt = 0L; main.post { focusTopScreen() } }
                            }
                        }
                        if (handingOff) {
                            main.removeCallbacks(layoutRunnable)
                            main.postDelayed(layoutRunnable, 3100 - (now - thorHandoffAt))
                        }
                    }
                }
                if (bh == null && !bottomHidden) {
                    bh = botAct?.host
                    if (isThor && canPresentOnBottom() && screens[bottomDisplay] == null && bh == null) {
                        startBottomActivity(topAct)
                    }
                }
            } else if (isInteractive() && !thorGaveUp && (bottomPres != null || (mode == THOR_BOTTOM_ONLY && visibleTop != null))) {
                // 上屏不見了（回到桌面）：把下屏交給獨立的 Activity，接手後再關 Presentation
                if (botAct != null) {
                    bh = botAct.host
                    dismissBottomPresentation()
                } else if (isThor && visibleTop == null && topGoneSince != 0L && now - topGoneSince > 7000 && !isKeyguardLocked()) {
                    // Thor：上屏回到桌面後一直接不上（系統擋掉）就別一直重試、讓 Presentation 蓋著下屏，
                    // 先收起下屏；回到 App（上屏再出現）時就恢復雙屏
                    Diag.log("HAND", "上屏離開超過 7 秒下屏還是接不上：先收起下屏")
                    dismissBottomPresentation()
                    thorGaveUp = true
                    topGoneSince = 0L
                } else {
                    bh = (bottomPres ?: ensureBottomPresentation())?.host
                    if (topGoneSince == 0L) topGoneSince = now
                    if (now - topGoneSince >= 400) startBottomActivity(visibleTop ?: app)
                    main.postDelayed(layoutRunnable, 450)
                }
            } else {
                bh = botAct?.host
                topGoneSince = 0L // 螢幕關著、鎖屏時不算「一直接不上」的時間
            }
        }
        if (Diag.on) {
            val s = "上屏=${if (th != null) "顯示" else "無"} 下屏=${when { bh == null -> "無"; bh === bottomPres?.host -> "Presentation"; else -> "畫面" }}" +
                "　上屏畫面=${screens[topDisplay]?.taskId}${if (topDisplay in visible) "可見" else ""} 下屏畫面=${screens[bottomDisplay]?.taskId}${if (bottomDisplay in visible) "可見" else ""}" +
                "　模式=$mode 下屏可用=$bottomAvailable 亮屏=${isInteractive()} 鎖屏=${isKeyguardLocked()} hidden=$bottomHidden 放棄=$thorGaveUp" +
                "　等接手=${if (topGoneSince != 0L) "${SystemClock.uptimeMillis() - topGoneSince}ms" else "-"}"
            // 等接手的毫秒數每次都不同，比較時去掉
            val key = s.substringBefore("　等接手") + (topGoneSince != 0L)
            if (key != lastLayoutLog) { lastLayoutLog = key; Diag.log("LAYOUT", s) }
        }

        screens.values.forEach { a -> a.allHosts().forEach { it.screen.detach(); it.contentRotation = 0 } }
        bottomPres?.host?.contentRotation = 0 // 下屏的 Presentation 不在 screens 裡，也要轉回來
        if (bottomPres?.host !== bh) bottomPres?.host?.screen?.detach()

        if (th == null && bh == null) {
            // 兩個螢幕都看不見：暫停網頁，但保留所有分頁
            if (!paused) browser?.web?.onPause()
            paused = true
            ui?.detach(); ui = null; uiInfo = null; uiControl = null
            return
        }

        if (!engine.started) {
            // 第一次建立前，先等上屏量到真正的大小（最多等 1.5 秒，等不到就用估算值）
            val now = SystemClock.uptimeMillis()
            if (waitSince == 0L) waitSince = now
            if (measured[keyFor(true)] == null && now - waitSince < 1500) {
                main.postDelayed(layoutRunnable, 150)
                return
            }
            startEngine()
        }
        if (paused) {
            browser?.web?.onResume(); paused = false
        }

        // 豎屏：網頁和介面整個轉 90 度畫在橫的上屏上，下屏也轉直，網頁從上屏橫向延伸過去。
        // 不請系統轉螢幕：RP Duo 的「強制橫屏」開著時系統不會轉，自己轉才每台都有效
        // 只剩一個螢幕時（另一個回到桌面／關掉）那個螢幕維持豎屏單屏，不轉回橫屏
        val pMain = th ?: bh
        val portraitNow = portraitWanted && pMain != null
        if (portraitNow) {
            val rot = if (prefs.portraitFlip) -90 else 90
            val (tw0, th0) = screenSize(top = true)
            val (bw0, bh0) = screenSize(top = false)
            val sc = cropScale(tw0, th0, bw0, bh0)
            if (th != null) {
                val (hw, hh) = if (th.width > 0) th.width to th.height else screenSize(top = true)
                th.contentRotation = rot
                var bw = 0; var bhh = 0
                if (bh != null) {
                    val (w, h) = if (bh.width > 0) bh.width to bh.height else screenSize(top = false)
                    bh.contentRotation = rot
                    bw = h; bhh = w
                }
                engine.setPortrait(true, hh, hw, bw, bhh, prefs.portraitFlip, sc, prefs.portraitPair)
            } else {
                // 只有下屏：下屏轉直當主畫面（內容大小和上屏一樣，所以乘上裁切比例）
                val (w, h) = if (bh!!.width > 0) bh.width to bh.height else screenSize(top = false)
                bh.contentRotation = rot
                engine.setPortrait(true, (h * sc).roundToInt(), (w * sc).roundToInt(), 0, 0, prefs.portraitFlip, sc, prefs.portraitPair)
            }
        } else engine.setPortrait(false, 0, 0)
        engine.setMode(
            when {
                portraitNow -> SpanEngine.Mode.TOP
                th != null && bh != null -> SpanEngine.Mode.DUAL
                th != null -> SpanEngine.Mode.TOP
                else -> SpanEngine.Mode.BOTTOM
            }
        )
        portraitBottom = if (engine.portraitSpan) bh else null
        // 左螢幕（下屏）：返回手勢只在這裡
        // 正常方向（上屏在右）左螢幕是下屏；逆轉方向（上屏在左）左螢幕是上屏
        portraitLeft = when {
            !portraitNow -> null
            th == null -> bh?.screen
            prefs.portraitFlip -> portraitBottom?.screen
            engine.portraitSpan -> th.screen
            else -> null
        }
        // 右螢幕（只有一個螢幕時就是它自己）：右邊緣也能返回
        portraitRight = when {
            !portraitNow -> null
            th == null -> bh?.screen
            prefs.portraitFlip -> th.screen
            else -> portraitBottom?.screen ?: th.screen
        }
        if (portraitNow && portraitLeft == null) portraitLeft = portraitRight
        // 返回手勢一律用 App 自己的（手動、自動都一樣）；系統的在左螢幕左邊緣擋掉，免得返回兩次
        val exclude = portraitLeft
        if (backExcluded !== exclude) { backExcluded?.let { engine.excludeSystemBack(it, false) }; backExcluded = exclude }
        exclude?.let { v -> v.post { if (v === backExcluded) engine.excludeSystemBack(v, true) } }
        if (portraitNow && th == null) attachPortrait(bh, null) else attachPortrait(th, bh)

        // 介面：選單/輸入面板放在下屏（沒有下屏就放上屏），進度條/提示放在上屏（沒有就放下屏）
        // 豎屏時介面全部在主畫面（上屏；只剩下屏時就是下屏），下屏只顯示網頁
        val info = th ?: bh!!
        // 豎屏時設定頁（選單）放在左螢幕（下屏），沒有延伸到下屏時放在主畫面；
        // 雙分頁時放在正在操作的分頁的另一邊（操作左邊的分頁 → 放右螢幕）
        val control = if (portraitNow) wantedPortraitControl(th, pMain!!) else bh ?: th!!
        // 打字用的輸入面板：下屏是 Presentation 時改放上屏。
        // 原因：下屏沒有 App 畫面時，RP Duo 的雙屏助手會在下屏搶走輸入焦點，鍵盤一出現就被收掉。
        val editor = if (th != null && control === bottomPres?.host) th else control
        if (ui == null || uiInfo !== info || uiControl !== control || uiEditor !== editor || uiPortrait != engine.portraitTop || uiBarH != engine.portraitBarH) {
            ui?.detach()
            uiPortrait = engine.portraitTop
            uiBarH = engine.portraitBarH
            val u = BrowserUi(info, control, editor, sideHost = th)
            ui = u; uiInfo = info; uiControl = control; uiEditor = editor
            browser?.let { u.onUrl(it.tab.url.ifBlank { it.web.url }) }
            // 從「安裝不明應用程式」設定頁回來（上屏被蓋住過，介面重建了）：已經允許就直接接著安裝
            main.postDelayed({ UpdateChecker.resumePendingInstall() }, 600)
            // 第一次使用：顯示教學（等畫面穩定一下再開）
            if (!prefs.tutorialDone && !tutorialShown) {
                tutorialShown = true
                main.postDelayed({ ui?.showTutorial(0) }, 900)
            }
        }
        invalidateScreens()
    }

    private fun startEngine() {
        val (tw, tHeight) = screenSize(top = true)
        val (bw, bHeight) = screenSize(top = false)
        val dpi = measured[keyFor(true)]?.dpi ?: estimateDpi(topDisplay)
        Log.i(TAG, "建立虛擬顯示器：上 ${tw}x$tHeight、下 ${bw}x$bHeight、dpi $dpi")
        engine.start(tw, tHeight, bw, bHeight, prefs.gapPx, dpi,
            cropScale = if (prefs.bottomCrop) cropScale(tw, tHeight, bw, bHeight) else 0f,
            sideWidth = sideBarWidth(tw, tHeight, bw, bHeight),
            portraitW = portraitDispWidth(tw, tHeight, bw, bHeight))
        val b = Browser()
        browser = b
        b.start(savedTabs, pendingUrl)
        savedTabs = null
        pendingUrl = null
        UpdateChecker.check() // 一天最多查一次
        AdBlock.init()        // 背景載入廣告過濾清單（第一次會下載，之後每 7 天更新）
    }

    private var tutorialShown = false
    private var uiPortrait = false
    private var uiBarH = 0

    /** 豎屏時網頁延伸過去的下屏（沒有延伸 = null）。 */
    private var portraitBottom: ScreenHost? = null
    /** 雙分頁時左螢幕的畫面（不是雙分頁時 null）。 */
    val pairLeftHost: ScreenHost? get() = if (engine.portraitPair) portraitBottom else null
    private var portraitLeft: ScreenView? = null
    private var portraitRight: ScreenView? = null
    private var backExcluded: ScreenView? = null

    /** 這個螢幕可以用 App 返回手勢的邊緣（豎屏：左螢幕的左邊緣、右螢幕的右邊緣；0 = 不用）。 */
    fun appBackEdges(v: ScreenView): Int =
        (if (v === portraitLeft) PortraitBack.LEFT else 0) or (if (v === portraitRight) PortraitBack.RIGHT else 0)

    /** 豎屏延伸到的下屏（雙分頁時顯示 pairLeft 那個分頁的螢幕；逆轉方向時它在右邊）。 */
    fun isPortraitBottom(v: ScreenView): Boolean = portraitBottom?.screen?.let { it === v } == true

    private var lastTopHost: ScreenHost? = null

    /** 豎屏時設定頁要放的螢幕。 */
    private fun wantedPortraitControl(th: ScreenHost?, pMain: ScreenHost): ScreenHost {
        lastTopHost = th
        val pairLeftFocused = engine.portraitPair && browser?.let { b -> b.tabs.isNotEmpty() && b.pairSideOf(b.tab) == true } == true
        return if (pairLeftFocused && th != null && portraitBottom != null) th else portraitBottom ?: pMain
    }

    /** 雙分頁換了操作的那一邊，設定頁所在的螢幕已經不對（打開設定頁前要先重建介面）。 */
    fun panelHostStale(): Boolean {
        if (!engine.portraitPair || uiControl == null) return false
        val pMain = lastTopHost ?: portraitBottom ?: return false
        return wantedPortraitControl(lastTopHost, pMain) !== uiControl
    }

    private fun attachPortrait(th: ScreenHost?, bh: ScreenHost?) {
        th?.screen?.attach(engine, engine.topRegion, if (engine.portraitTop) engine.barInset else 0f)
        if (engine.portraitTop) {
            if (engine.portraitSpan && bh != null) bh.screen.attach(engine, engine.bottomRegion)
            else bh?.screen?.detach()
        } else bh?.screen?.attach(engine, engine.bottomRegion)
    }

    /** 豎屏需要的虛擬顯示器寬度（豎屏模式關著時 0）。 */
    private fun portraitDispWidth(tw: Int, th: Int, bw: Int, bh: Int): Int =
        if (portraitWanted) engine.portraitWidthNeeded(th, bh, cropScale(tw, th, bw, bh)) else 0

    /**
     * 開關豎屏模式／換方向：重排版面、重建介面（網頁不重新載入）。
     * 虛擬顯示器不夠寬（App 啟動時豎屏模式還沒開）就重建一次。
     */
    fun applyPortrait(afterUi: ((BrowserUi) -> Unit)? = null) {
        if (engine.started) {
            // 豎屏和一般模式用的虛擬顯示器大小不同：不合就重建一次（網頁會重新載入，分頁保留）
            val (tw, th) = screenSize(top = true)
            val (bw, bh) = screenSize(top = false)
            val need = portraitDispWidth(tw, th, bw, bh)
            if (engine.compact != (need > 0) || engine.dispW < need) { rebuild(afterUi); return }
        }
        refreshUi(afterUi)
        browser?.reapplyAutoLayout() // 橫豎屏的版面分開記：方向換了就換成那一份（一樣的不會重新載入）
    }

    /** 長按 Select：橫屏 → 豎屏 → 逆轉豎屏（轉另一個方向）→ 橫屏。 */
    fun togglePortrait() {
        // 設定裡豎屏模式關著：不動作（一律橫屏）
        if (!isReady || splitMode || !prefs.portraitMode) return
        // 手動切換：設定改成「手動」，之後不再跟著機身方向轉
        val wasAuto = prefs.autoRotate
        if (wasAuto) { prefs.autoRotate = false; onAutoRotateChanged() }
        val next = when (currentOrient()) {
            AutoRotate.Orient.LANDSCAPE -> AutoRotate.Orient.PORTRAIT
            AutoRotate.Orient.PORTRAIT -> AutoRotate.Orient.PORTRAIT_REV
            AutoRotate.Orient.PORTRAIT_REV -> AutoRotate.Orient.LANDSCAPE
        }
        setOrient(next, manual = true, note = if (wasAuto) L.t("（改成手動）", "（改成手动）", " (manual)") else "")
    }

    /** 目前的方向（橫屏／豎屏／逆轉豎屏）。 */
    fun currentOrient(): AutoRotate.Orient = when {
        !portraitWanted -> AutoRotate.Orient.LANDSCAPE
        prefs.portraitFlip -> AutoRotate.Orient.PORTRAIT
        else -> AutoRotate.Orient.PORTRAIT_REV
    }

    /** 換方向（manual = 長按 Select 手動換的；false = 自動轉向）。 */
    fun setOrient(o: AutoRotate.Orient, manual: Boolean, note: String = "") {
        if (!isReady || splitMode) return
        if (o == currentOrient()) return
        val msg: String
        when (o) {
            AutoRotate.Orient.PORTRAIT -> { prefs.portrait = true; prefs.portraitFlip = true; msg = L.t("豎屏", "竖屏", "Portrait") }
            AutoRotate.Orient.PORTRAIT_REV -> { prefs.portrait = true; prefs.portraitFlip = false; msg = L.t("豎屏（逆轉）", "竖屏（反向）", "Portrait (reversed)") }
            AutoRotate.Orient.LANDSCAPE -> { prefs.portrait = false; prefs.portraitFlip = true; msg = L.t("橫屏", "横屏", "Landscape") }
        }
        // 設定頁開著時轉向（例如剛在設定裡選了自動）：介面重建後設定頁也打開回來
        val reopen = ui?.settingsShowing == true
        applyPortrait { if (reopen) it.reopenSideBarSettings(); it.flash(msg + note) }
    }

    /**
     * 設定裡的「豎屏模式」開關：只改設定，不立刻轉向（手動時長按 Select 才轉，自動時依機身方向）。
     * 關掉時如果目前是豎屏才轉回橫屏（介面重建）。afterUi：介面重建後要做的事（重新打開設定頁）。
     */
    fun setPortraitMode(on: Boolean, afterUi: ((BrowserUi) -> Unit)?) {
        if (!isReady) return
        // 版面在 applyPortrait 前後的 compact 判斷都要看 portraitWanted，先把開關和方向一起改好
        val wasPortrait = portraitWanted
        prefs.portraitMode = on
        prefs.portrait = false // 先維持橫屏；自動時之後由感應器決定
        AutoRotate.update(anyVisible)
        if (wasPortrait != portraitWanted) {
            applyPortrait(afterUi)
        } else {
            scheduleLayout()
            ui?.let { afterUi?.invoke(it) }
        }
    }

    /** 豎屏模式的切換方式：自動（跟著機身方向）／手動（長按 Select）。 */
    fun setAutoRotate(auto: Boolean) {
        if (!isReady) return
        prefs.autoRotate = auto
        onAutoRotateChanged()
    }

    /** 有任何一個螢幕的 App 畫面在前景。 */
    val anyVisible: Boolean get() = visible.isNotEmpty()

    /** 自動轉向開關（App 或系統的）改變：感應器跟著開關、返回手勢重新決定。 */
    fun onAutoRotateChanged() {
        if (!isReady) return
        AutoRotate.update(anyVisible)
        scheduleLayout()
    }

    /** 豎屏時短按 Select：放大裁切 ↔ 雙分頁（網頁不重新載入）。 */
    fun togglePortraitPair() {
        prefs.portraitPair = !prefs.portraitPair
        applyLayout()
        ui?.flash(if (prefs.portraitPair) L.t("雙分頁", "双标签页", "Two tabs")
            else L.t("放大裁切", "放大裁切", "Zoom & crop"))
    }

    /** 豎屏工具列動畫的每一格：畫面往下讓出工具列的高度。 */
    fun setPortraitInset(host: ScreenHost, t: Float) {
        engine.setBarInset(t)
        if (engine.portraitTop) attachPortrait(host, portraitBottom)
    }

    /** 介面語言改變：重建整組介面（網頁、分頁不受影響），再執行 afterUi。 */
    fun refreshUi(afterUi: ((BrowserUi) -> Unit)? = null) {
        ui?.detach(); ui = null; uiInfo = null; uiControl = null; uiEditor = null
        applyLayout()
        if (afterUi != null) ui?.let(afterUi)
    }

    /**
     * 放大裁切的比例（下屏 1 像素 = 上屏幾個像素）。
     * 系統回報的像素密度不準（兩塊都說約 320 DPI），所以 RP Duo 直接用實際規格：
     * 上屏 401 DPI（121.8 mm 寬）、下屏 356 DPI（91.4 mm 寬）。使用者可在設定裡微調。
     */
    fun cropScale(tw: Int, th: Int, bw: Int, bh: Int): Float {
        if (prefs.cropScale > 0f) return prefs.cropScale
        return defaultCropScale(tw, th, bw, bh)
    }

    fun defaultCropScale(tw: Int, th: Int, bw: Int, bh: Int): Float {
        if (isThor) {
            // AYN specifies 6.0-inch and 3.92-inch panels. Android reports the same logical DPI for both.
            return (hypot(1920.0, 1080.0) / 6.0 / (hypot(1240.0, 1080.0) / 3.92)).toFloat()
        }
        val isRpDuo = maxOf(tw, th) == 1920 && minOf(tw, th) == 1080 && maxOf(bw, bh) == 1280 && minOf(bw, bh) == 960
        return if (isRpDuo) 401f / 356f else 1f
    }

    /** 套用目前的下屏模式/裁切比例設定，不重建畫面（網頁、影片不中斷）。 */
    fun applyBottomMode() {
        if (!engine.started) return
        val (tw, th) = screenSize(top = true)
        val (bw, bh) = screenSize(top = false)
        // 裁切比例改變時工具列寬度也跟著變，要重建介面
        val sw = sideBarWidth(tw, th, bw, bh)
        val sideChanged = sw != engine.requestedSideWidth
        engine.setSideWidth(sw)
        engine.setCropScale(if (prefs.bottomCrop) cropScale(tw, th, bw, bh) else 0f)
        if (sideChanged) refreshUi() else applyLayout() // 重新把新的下屏區域交給畫面
    }

    /**
     * 上屏左側工具列的寬度（虛擬顯示器像素）= 上下螢幕左緣的實際距離差
     * （放大裁切時下屏左邊裁掉的寬度），所以打開工具列後網頁最左邊在下屏不會被裁掉。
     * 兩塊螢幕一樣寬（例如單螢幕手機的模擬模式）時給一個最小寬度。
     */
    fun sideBarWidth(tw: Int, th: Int, bw: Int, bh: Int): Int {
        if (!prefs.sideBar) return 0
        val diff = ((tw - bw * cropScale(tw, th, bw, bh)) / 2f).roundToInt()
        val min = (56 * app.resources.displayMetrics.density).roundToInt()
        return maxOf(diff, min)
    }

    /** 開關上屏工具列（網頁不重新載入），afterUi 同 refreshUi。 */
    fun applySideBar(afterUi: ((BrowserUi) -> Unit)? = null) {
        if (engine.started) {
            val (tw, th) = screenSize(top = true)
            val (bw, bh) = screenSize(top = false)
            engine.setSideWidth(sideBarWidth(tw, th, bw, bh))
        }
        refreshUi(afterUi)
    }

    /** 即時套用上下螢幕間距（不重建，網頁不重新載入）。 */
    fun applyGap(g: Int) {
        if (!engine.started) return
        engine.setGap(g)
        applyLayout()
    }

    /** 目前螢幕的預設裁切比例（設定頁顯示用）。 */
    fun currentDefaultCropScale(): Float {
        val (tw, th) = screenSize(top = true)
        val (bw, bh) = screenSize(top = false)
        return defaultCropScale(tw, th, bw, bh)
    }

    private fun screenSize(top: Boolean): Pair<Int, Int> {
        measured[keyFor(top)]?.let { return it.w to it.h }
        if (isThor) return if (top) 1920 to 1080 else 1240 to 1080
        if (!splitMode) return estimateSize(if (top) topDisplay else bottomDisplay)
        // 單螢幕手機：上 16:9、下 4:3 疊在一起（和 ScreenActivity 的分割比例一致）
        val (w, h) = estimateSize(topDisplay)
        val total = 9f / 16f + 3f / 4f
        val topH = (h * (9f / 16f) / total).toInt()
        return if (top) w to topH else w to (h - topH)
    }

    /**
     * 版面設定（間距、上下對調、下屏模式）改變後重建虛擬顯示器，分頁狀態保留。
     * @param afterUi 重建完、新的介面建立後要做的事（例如回到設定頁）
     */
    fun rebuild(afterUi: ((BrowserUi) -> Unit)? = null) {
        Diag.log("REBUILD") { "重建畫面（網頁重新排版）" + Throwable().stackTrace.drop(1).take(3).joinToString(" ← ") { "${it.fileName}:${it.lineNumber}" } }
        val b = Bundle()
        browser?.saveState(b)
        savedTabs = b
        ui?.detach(); ui = null; uiInfo = null; uiControl = null
        browser = null
        engine.release()
        detectDisplays()
        applyLayout()
        updateRecents()
        if (afterUi != null) ui?.let(afterUi)
    }

    // ---------------- 音量 ----------------

    /**
     * 音量鍵只調「媒體音量」，可以一路調到靜音和最大聲。
     *
     * （1.0.1 以前把媒體音量限制在 1～14，避免 RP Duo 雙屏助手在「已到頂/到底還繼續按」時改動下屏音量，
     * 但這樣就無法靜音、也無法調到最大。雙屏時 App 的聲音屬於上屏，下屏音量不會影響它，所以改回完整範圍。）
     */
    fun handleVolumeKey(e: android.view.KeyEvent): Boolean {
        val dir = when (e.keyCode) {
            android.view.KeyEvent.KEYCODE_VOLUME_UP -> 1
            android.view.KeyEvent.KEYCODE_VOLUME_DOWN -> -1
            else -> return false
        }
        if (e.action == android.view.KeyEvent.ACTION_DOWN) {
            val am = app.getSystemService(android.media.AudioManager::class.java)
            val s = android.media.AudioManager.STREAM_MUSIC
            val min = if (android.os.Build.VERSION.SDK_INT >= 28) am.getStreamMinVolume(s) else 0
            val cur = am.getStreamVolume(s)
            val target = (cur + dir).coerceIn(min, am.getStreamMaxVolume(s))
            if (target != cur) am.setStreamVolume(s, target, android.media.AudioManager.FLAG_SHOW_UI)
            else am.adjustStreamVolume(s, android.media.AudioManager.ADJUST_SAME, android.media.AudioManager.FLAG_SHOW_UI)
        }
        return true
    }

    private val shutdownIfEmpty = Runnable {
        if (screens.isNotEmpty()) return@Runnable
        dismissBottomPresentation()
        gamepad.stop()
        ui?.detach(); ui = null; uiInfo = null; uiControl = null
        browser = null
        engine.release()
        paused = false
        restoreThorTop = false
        waitSince = 0L
        autoRebuilds = 0
    }

    // ---------------- 給其他元件用的工具 ----------------

    fun invalidateScreens() {
        ScreenRenderer.requestDraw()
        ScreenRenderer.invalidateCursors()
    }

    /** 要顯示對話框、開其他 App 時用的 Activity：優先用下屏（操作螢幕）。 */
    fun dialogActivity(): Activity? {
        fun usable(a: ScreenActivity?) = a?.takeIf { !it.isFinishing && !it.isDestroyed }
        return usable(screens[bottomDisplay]?.takeIf { bottomDisplay in visible })
            ?: usable(screens[topDisplay]?.takeIf { topDisplay in visible })
            ?: screens.values.firstOrNull { !it.isFinishing && !it.isDestroyed }
    }

    fun startExternal(i: Intent) {
        val a = dialogActivity()
        if (a != null) a.startActivity(i) else app.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun onBackAction() {
        val u = ui
        // 浮動小選單開著（例如書籤的長按選單）：只關選單，底下的選單頁留著
        if (u != null && u.dismissSheet()) return
        if (u != null && u.leaveBookmarkFolder()) return // 在書籤文件夾裡：先回到外層
        if (u != null && u.panelOpen) { u.closeAll(); return }
        if (engine.exitCustomView()) return
        if (engine.dismissPopup()) return
        if (browser?.exitPseudoFs() == true) return
        val b = browser
        if (b != null && b.back()) return
        // 沒有上一頁：留在 App 裡，只提示一下（要離開請用系統的回桌面手勢）
        ui?.flash(L.t("已經是第一頁了", "已经是第一页了", "No previous page"))
    }

    fun pickFiles(cb: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams): Boolean {
        val a = dialogActivity() ?: return false
        fileCallback?.onReceiveValue(null)
        fileCallback = cb
        return try {
            @Suppress("DEPRECATION")
            a.startActivityForResult(params.createIntent(), REQ_FILE)
            true
        } catch (e: Exception) {
            fileCallback = null
            false
        }
    }

    /** 本機檔案是不是 PDF（不是就當文字檔）：看類型，類型不明時看副檔名。 */
    fun isPdfFile(uri: Uri, type: String?): Boolean {
        val t = (type ?: runCatching { app.contentResolver.getType(uri) }.getOrNull())?.lowercase()
        if (t != null && t.contains("pdf")) return true
        if (t != null && (t.startsWith("text/") || t.contains("json") || t.contains("xml"))) return false
        return uri.toString().lowercase().endsWith(".pdf") || uri.toString().lowercase().endsWith("%2epdf")
    }

    /** 開啟本機檔案（content://）：PDF 用 PDF 閱讀器，其他用文字閱讀器。 */
    fun openFileUri(uri: Uri, type: String? = null) {
        if (isPdfFile(uri, type)) openPdfUri(uri) else openText { TextViewer.openUri(uri) }
    }

    /** 選單的「檔案」：用系統的檔案選擇器挑一個 PDF 或文字檔。 */
    fun pickFile() {
        val a = dialogActivity() ?: return
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            // octet-stream：有些系統把 .md 這類檔案標成「未知類型」，不列進來就選不到（開啟時會再檢查是不是文字檔）
            .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf", "text/*", "application/json", "application/xml", "application/octet-stream"))
        try {
            @Suppress("DEPRECATION")
            a.startActivityForResult(i, REQ_PDF)
        } catch (e: Exception) {
            ui?.flash(L.t("找不到檔案管理員", "找不到文件管理器", "No file picker available"))
        }
    }

    /** 本機的 PDF（content://）：複製到暫存後開在新分頁。 */
    fun openPdfUri(uri: Uri) = openPdf { PdfViewer.openUri(uri) }

    /** 在背景複製文字檔到暫存，完成後開在新分頁。 */
    fun openText(open: () -> PdfViewer.Source?) {
        val what = L.t("讀取文字檔", "读取文本文件", "Loading text file")
        ui?.showFileProgress(what, 0, -1)
        TextViewer.importAsync(open, { done, total -> ui?.showFileProgress(what, done, total) }) { viewer ->
            if (viewer != null) { ui?.endFileProgress(null); openUrl(viewer); return@importAsync }
            val msg = L.t("無法開啟這個檔案（不是文字檔，或超過 30 MB）", "无法打开这个文件（不是文本文件，或超过 30 MB）",
                "Couldn't open this file (not a text file, or larger than 30 MB)")
            val u = ui
            if (u != null) u.endFileProgress(msg) else android.widget.Toast.makeText(app, msg, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    /** 在背景複製 PDF 到暫存（大檔案不會卡住畫面），完成後開在新分頁。 */
    fun openPdf(open: () -> PdfViewer.Source?) {
        val what = L.t("讀取 PDF", "读取 PDF", "Loading PDF")
        ui?.showFileProgress(what, 0, -1)
        PdfViewer.importAsync(open, { done, total -> ui?.showFileProgress(what, done, total) }) { viewer ->
            if (viewer != null) { ui?.endFileProgress(null); openUrl(viewer); return@importAsync }
            val msg = L.t("無法開啟這個 PDF", "无法打开这个 PDF", "Couldn't open this PDF")
            val u = ui
            if (u != null) u.endFileProgress(msg) else android.widget.Toast.makeText(app, msg, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    /** 腳本管理的「從檔案安裝」：選一個 .user.js 檔。 */
    fun pickScriptFile() {
        val a = dialogActivity() ?: return
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        try {
            @Suppress("DEPRECATION")
            a.startActivityForResult(i, REQ_SCRIPT)
        } catch (e: Exception) {
            ui?.flash(L.t("找不到檔案管理員", "找不到文件管理器", "No file picker available"))
        }
    }

    /** 書籤頁的「匯入」：選一個瀏覽器匯出的書籤檔（HTML）。 */
    fun pickBookmarkFile() {
        val a = dialogActivity() ?: return
        // 不限制類型：有些檔案管理員把 .html 標成未知類型，限制了就選不到（讀進來後會檢查內容）
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        try {
            @Suppress("DEPRECATION")
            a.startActivityForResult(i, REQ_BOOKMARKS)
        } catch (e: Exception) {
            ui?.flash(L.t("找不到檔案管理員", "找不到文件管理器", "No file picker available"))
        }
    }

    /**
     * 從檔案選擇器回來後要打開選單頁的事：等下屏交接完再做。
     * 選檔案時上屏被蓋住，下屏換成獨立的畫面；回來時再換回去，介面會重建一次，太早打開的頁面會跟著不見。
     */
    private fun whenSettled(tries: Int = 0, f: (BrowserUi) -> Unit) {
        main.postDelayed({
            val u = ui
            val busy = u == null || main.hasCallbacks(layoutRunnable) || screens.values.any { it.isFinishing }
            if (busy && tries < 30) whenSettled(tries + 1, f) else u?.let(f)
        }, if (tries == 0) 250L else 100L)
    }

    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode == REQ_BOOKMARKS) {
            val uri = data?.data?.takeIf { resultCode == Activity.RESULT_OK } ?: return true
            Thread {
                val found = try {
                    app.contentResolver.openInputStream(uri)?.use { input ->
                        // 選錯成很大的檔案（影片之類）時不要整個讀進記憶體
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(64 * 1024)
                        while (out.size() <= BookmarkFile.MAX_BYTES) { val n = input.read(buf); if (n < 0) break; out.write(buf, 0, n) }
                        if (out.size() > BookmarkFile.MAX_BYTES) null else BookmarkFile.parse(out.toString("UTF-8"))
                    }
                } catch (_: Exception) { null }
                whenSettled { it.offerBookmarkImport(found.orEmpty()) }
            }.start()
            return true
        }
        if (requestCode == REQ_SCRIPT) {
            val uri = data?.data?.takeIf { resultCode == Activity.RESULT_OK } ?: return true
            Thread {
                val code = try { app.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } } catch (_: Exception) { null }
                whenSettled { it.offerScriptInstall(code, null) }
            }.start()
            return true
        }
        if (requestCode == REQ_PDF) {
            data?.data?.takeIf { resultCode == Activity.RESULT_OK }?.let { openFileUri(it) }
            return true
        }
        if (requestCode != REQ_FILE) return false
        fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
        fileCallback = null
        return true
    }

    /** 網頁的 alert / confirm / prompt：顯示在實體螢幕上（WebView 本身在看不到的虛擬顯示器上）。 */
    fun jsDialog(message: String?, cancelable: Boolean, defaultValue: String?, result: JsResult): Boolean {
        val a = dialogActivity() ?: return false
        val input = defaultValue?.let { EditText(a).apply { setText(it) } }
        val b = AlertDialog.Builder(a)
            .setMessage(message ?: "")
            .setPositiveButton(android.R.string.ok) { _, _ ->
                if (result is JsPromptResult && input != null) result.confirm(input.text.toString()) else result.confirm()
            }
            .setOnCancelListener { result.cancel() }
        if (input != null) b.setView(input)
        if (cancelable) b.setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
        try {
            b.show()
        } catch (e: Exception) {
            return false
        }
        return true
    }

    private const val REQ_FILE = 42
    private const val REQ_PDF = 43
    private const val REQ_SCRIPT = 44
    private const val REQ_BOOKMARKS = 45
}

@Suppress("DEPRECATION")
fun Activity.displayCompat(): Display =
    if (android.os.Build.VERSION.SDK_INT >= 30) display!! else windowManager.defaultDisplay
