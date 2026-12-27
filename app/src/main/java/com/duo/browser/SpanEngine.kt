package com.duo.browser

import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.hardware.HardwareBuffer
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.FrameLayout
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 跨屏核心：
 *  - 建一個私有 VirtualDisplay，大小 = 上螢幕寬 × (上螢幕高 + 間距 + 下螢幕依比例放大後的高)
 *  - 在上面用 Presentation 放「唯一一個」WebView，所以整個網頁只有一份 DOM、一個捲動位置
 *  - VirtualDisplay 輸出到 ImageReader，每一格包成硬體 Bitmap，兩個實體螢幕各畫自己那一段
 *  - 實體螢幕上的觸控 / 手把游標，換算座標後注入 WebView
 */
class SpanEngine {
    companion object {
        /** 上下螢幕間距最多可調到多少（虛擬像素）。 */
        const val GAP_MAX = 400
    }

    /** DUAL = 網頁跨兩個螢幕；TOP / BOTTOM = 只剩一個螢幕看得見，變成一般單屏瀏覽器。 */
    enum class Mode { DUAL, TOP, BOTTOM }

    /** 目前的網頁畫格。 */
    @Volatile var current: FrameBuf? = null
        private set
    val frame: Bitmap? get() = current?.bmp
    var started = false
        private set

    var vw = 0; private set
    var vh = 0; private set
    private var topH = 0
    private var gap = 0
    /** 雙屏時下屏負責的高度（虛擬顯示器座標）。 */
    private var bottomVirtH = 0
    /** 只剩下屏時（單屏），整個網頁寬度縮進下屏所需的高度。 */
    private var bottomFitH = 0
    /** 雙屏時下屏負責的區域：完整顯示 = 整個寬度；放大裁切 = 和上屏同比例、水平置中的一塊。 */
    private val bottomDual = RectF()
    var dpi = 0; private set
    val topAspect: Float get() = vw.toFloat() / topH
    val bottomAspect: Float get() = bottomDual.width() / bottomDual.height()
    var mode = Mode.DUAL
        private set
    /** 目前網頁實際使用的高度（虛擬顯示器座標）。 */
    private var contentH = 0
    val topRegion = RectF()
    val bottomRegion = RectF()

    var cursorX = 0f; private set
    var cursorY = 0f; private set
    /** 手把游標顯示中。設成顯示時重新計時：閒置 3 秒自動隱藏（位置保留，一動搖桿就在原處出現）。 */
    var cursorVisible = false
        set(v) { field = v; if (v) cursorUsed() }

    @Volatile private var reader: ImageReader? = null
    private var vd: VirtualDisplay? = null
    private var presentation: WebPresentation? = null
    private val held = ArrayDeque<FrameBuf>()
    private val main = Handler(Looper.getMainLooper())

    private var touchOwner: ScreenView? = null
    /** 手指正碰著螢幕（自動轉向等放開再轉）。 */
    val touching: Boolean get() = touchOwner != null || synthActive
    private var synthActive = false
    private var synthDownTime = 0L

    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null

    private val webRoot: FrameLayout? get() = presentation?.root
    private val fakeWm: FakeWindowManager? get() = presentation?.fakeWm

    /**
     * @param cropScale 0 = 完整顯示；> 0 = 放大裁切，數值為「下屏 1 像素等於上屏幾個像素」
     *                  （= 上屏像素密度 / 下屏像素密度，RP Duo 是 401/356）
     */
    fun start(topW: Int, topHeight: Int, bottomW: Int, bottomH: Int, gapPx: Int, dpi: Int, cropScale: Float = 0f,
              sideWidth: Int = 0, portraitW: Int = 0) {
        if (started) return
        dispW = maxOf(topW, portraitW)
        sideW = sideWidth.coerceIn(0, topW / 3)
        vw = topW
        topH = topHeight
        gap = gapPx.coerceAtLeast(0)
        this.dpi = dpi
        bottomPxW = bottomW
        bottomPxH = bottomH
        bottomFitH = (bottomH.toFloat() * topW / bottomW).roundToInt()
        computeBottom(cropScale)
        // 虛擬顯示器一律配置「完整顯示」需要的高度（兩種下屏模式中較高的那個），
        // 之後切換下屏模式只要改 WebView 高度，不必重建，網頁也不會重新載入
        // 另外預留間距可調的最大值，之後調整間距也不必重建
        vh = topH + maxOf(gap, GAP_MAX) + bottomFitH
        // 豎屏模式：網頁只需要「上屏的長邊」那麼高，虛擬顯示器改成又寬又矮，
        // 每一格要合成的像素少很多，捲動比較順（關掉豎屏時重建回一般大小）
        compact = portraitW > 0
        if (compact) vh = maxOf(topW, bottomFitH)
        cursorX = vw / 2f
        cursorY = topH / 2f

        val r = ImageReader.newInstance(
            dispW, vh, PixelFormat.RGBA_8888, 6,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT
        )
        // 畫格直接在繪圖執行緒處理、畫到螢幕，不經過主執行緒
        r.setOnImageAvailableListener({ onImage(it) }, ScreenRenderer.handler)
        reader = r

        val dm = Session.app.getSystemService(DisplayManager::class.java)
        // flags = 0 → 私有顯示器，只有本 App 能放內容，不需要任何權限
        val d = if (android.os.Build.VERSION.SDK_INT >= 34) {
            // 虛擬顯示器預設 60Hz；要求和實體螢幕一樣的 120Hz，網頁才有機會畫到 120 張
            dm.createVirtualDisplay(
                android.hardware.display.VirtualDisplayConfig.Builder("duo-span", dispW, vh, dpi)
                    .setSurface(r.surface)
                    .setRequestedRefreshRate(120f)
                    .build(), null, null)
                ?: dm.createVirtualDisplay("duo-span", dispW, vh, dpi, r.surface, 0)
        } else dm.createVirtualDisplay("duo-span", dispW, vh, dpi, r.surface, 0)
        vd = d

        // 用 Application context：虛擬顯示器和 WebView 不屬於任何一個螢幕的 Activity，
        // 哪個螢幕回到桌面都不影響網頁
        val p = try {
            WebPresentation(Session.app, d.display).also { it.show() }
        } catch (e: Exception) {
            // 萬一系統不允許用 Application context 建 Presentation，退回用目前的螢幕 Activity
            android.util.Log.w("SpanEngine", "Application context 建立 Presentation 失敗，改用 Activity", e)
            val a = Session.dialogActivity() ?: throw e
            WebPresentation(a, d.display).also { it.show() }
        }
        presentation = p
        started = true
        setMode(Mode.DUAL)
    }

    private var bottomPxW = 0
    private var bottomPxH = 0
    private var cropScale = 0f

    /** 目前可即時調整的間距上限（建立時預留的高度）。 */
    val maxGap: Int get() = if (compact) GAP_MAX else vh - topH - bottomFitH

    /** 虛擬顯示器是豎屏專用的大小（不能雙屏上下延伸）。 */
    var compact = false
        private set

    /** 即時調整上下螢幕間距（不重建，網頁不重新載入）。 */
    fun setGap(g: Int) {
        if (!started) return
        gap = g.coerceIn(0, maxGap)
        computeBottom(cropScale)
        setMode(mode)
    }

    /** 依下屏模式算出雙屏時下屏負責的區域。cropScale = 0 → 完整顯示。 */
    private fun computeBottom(cropScale: Float) {
        this.cropScale = cropScale
        val by = (topH + gap).toFloat()
        val cropW = bottomPxW * cropScale
        if (cropScale > 0f && cropW < vw) {
            // 放大裁切：依兩塊面板的實際像素密度換算，讓下屏內容的「實際大小」和上屏一樣，
            // 取網頁正中間對應下屏實際寬度的一塊，內容和上屏對齊，左右超出的部分裁掉。
            // 有側邊工具列時，網頁從工具列右邊開始，下屏改成從網頁最左邊開始取（左邊不裁切）
            val cropH = bottomPxH * cropScale
            bottomVirtH = cropH.roundToInt()
            val left = if (sideW > 0) sideW.toFloat().coerceAtMost(vw - cropW) else (vw - cropW) / 2f
            bottomDual.set(left, by, left + cropW, by + cropH)
        } else {
            // 完整顯示：有工具列時網頁寬度變窄，下屏只放網頁的部分（高度依比例變矮）
            val w = (vw - sideW).toFloat()
            val h = if (sideW > 0) (bottomPxH.toFloat() * w / bottomPxW).roundToInt() else bottomFitH
            bottomVirtH = h
            bottomDual.set(sideW.toFloat(), by, vw.toFloat(), by + h)
        }
    }

    // ---------------- 上屏左側工具列 ----------------

    /** 要求的工具列寬度（虛擬顯示器像素）；0 = 沒有工具列。 */
    private var sideW = 0
    val requestedSideWidth: Int get() = sideW
    /** 目前實際的工具列寬度：只剩下屏時（看不到上屏）、豎屏時沒有工具列。 */
    val sideWidth: Int get() = if (mode != Mode.BOTTOM && !portraitTop) sideW else 0

    // ---------------- 豎屏模式 ----------------
    //
    // 上屏轉成直的、只用上屏：虛擬顯示器大小不變（夠放一個直的畫面），
    // 網頁改用直式的寬高，上屏只畫左上角那一塊。
    // 頂端工具列：barInset = 目前看得到的工具列高度（動畫中會變），網頁畫面往下讓出這麼多；
    // webInset = 網頁本身讓出的高度（只在動畫開始／結束時改，免得網頁一直重新排版）。

    private var portrait = false
    private var pW = 0
    private var pH = 0
    /** 豎屏時下屏負責的寬度（虛擬像素，高度和上屏對齊）；0 = 下屏不顯示網頁。 */
    private var pbW = 0
    /** true = 上屏在右邊（網頁左半在下屏）。 */
    private var pFlip = false
    var barInset = 0f
        private set
    private var webInset = 0

    /** 虛擬顯示器實際的寬度（開了豎屏模式時比上屏寬，網頁才能橫跨兩個直的螢幕）。 */
    var dispW = 0
        private set

    /** 現在是否以豎屏顯示（上屏已經轉成直的；下屏有的話網頁延伸過去）。 */
    val portraitTop: Boolean get() = portrait && mode == Mode.TOP
    /** 豎屏而且網頁延伸到下屏。 */
    val portraitSpan: Boolean get() = portraitTop && pbW > 0
    /**
     * 雙分頁：左右兩個螢幕各顯示一個分頁（兩個 WebView 並排在虛擬顯示器上，各自用自己螢幕的寬度排版）。
     * false = 放大裁切（一個網頁左右橫跨兩屏）。
     */
    private var pPair = false
    val portraitPair: Boolean get() = portraitSpan && pPair
    /** 雙分頁時左螢幕的 WebView（右螢幕的是目前顯示的 shownWeb）。 */
    private var pairLeft: WebView? = null
    private var pairRight: WebView? = null
    /**
     * 豎屏時兩個螢幕之間的間距：暫時不用（一律 0）。直的時候「上下螢幕間距」會把兩屏中間那一條內容藏起來，
     * 那一條在豎屏時剛好是網頁的正中間，什麼都看不到。間距設定值不改，回橫屏照常套用。
     */
    private val pGap: Int get() = 0
    private val pTopX: Int get() = if (pFlip && pbW > 0) pbW + pGap else 0
    private val pBotX: Int get() = if (pFlip) 0 else pW + pGap
    private val portraitTotalW: Int get() = if (pbW > 0) pW + pGap + pbW else pW

    /** 豎屏時下屏負責的高度（虛擬像素）。 */
    private var pbH = 0
    /**
     * 豎屏時下屏頂端對應到上屏的哪個高度（下屏比上屏矮、置中）= 上屏工具列的高度，
     * 工具列完全展開時，網頁最上端剛好切齊兩塊螢幕的頂端。0 = 沒有延伸到下屏。
     */
    var portraitBarH = 0
        private set

    /**
     * @param w,h 上屏轉直後的寬高；bw,bh 下屏轉直後的寬高（0 = 只用上屏）。
     * @param scale 下屏 1 像素 = 上屏幾個像素（和橫屏的放大裁切相同），下屏內容的實際大小和上屏一樣。
     * 放不下時只用上屏。
     */
    fun setPortrait(on: Boolean, w: Int, h: Int, bw: Int = 0, bh: Int = 0, flip: Boolean = false, scale: Float = 1f,
                    pair: Boolean = false) {
        if (!started) return
        val nw = if (on) w.coerceIn(1, dispW) else pW
        val nh = if (on) h.coerceIn(1, vh) else pH
        var nb = 0
        var nbh = 0
        if (on && bw > 0 && bh > 0) {
            nb = (bw * scale).roundToInt()
            nbh = (bh * scale).roundToInt().coerceAtMost(nh)
            if (nw + pGap + nb > dispW || nb <= 0 || nbh <= 0) { nb = 0; nbh = 0 }
        }
        val np = pair && nb > 0 && on
        if (on == portrait && nw == pW && nh == pH && nb == pbW && nbh == pbH && flip == pFlip && np == pPair) return
        // 進出雙分頁、或換方向（分頁列第 1 格對應的螢幕換了）
        val pairChanged = np != pPair || (np && flip != pFlip)
        portrait = on; pW = nw; pH = nh; pbW = nb; pbH = nbh; pFlip = flip; pPair = np
        // 雙分頁時左螢幕的網頁從自己螢幕的頂端開始，不用對齊工具列
        portraitBarH = if (nb > 0 && !np) (nh - nbh) / 2 else 0
        if (!on) { barInset = 0f; webInset = 0 }
        if (!np) { pairLeft = null; pairRight = null }
        setMode(mode)
        // 進出雙分頁：重新決定要顯示哪些分頁
        if (pairChanged) main.post { Session.browser?.refreshShown() }
    }

    /** 雙分頁：左螢幕顯示 [left]、右螢幕顯示 [right]（兩個都會顯示出來，其他分頁藏起來）。 */
    fun showPair(left: WebView, right: WebView) {
        if (!portraitPair) { showWebView(right); return }
        pairLeft = left; pairRight = right
        showWebView(right, keep = left)
        if (left.visibility != View.VISIBLE || left.translationX != 0f) {
            left.translationX = 0f
            left.visibility = View.VISIBLE
            left.onResume()
            left.postInvalidate()
        }
        layoutPair()
        // 換了位置／大小的 WebView 不一定會自己重畫（螢幕停在舊的畫面，要碰一下才更新）：排版後補畫幾次
        for (ms in longArrayOf(60, 300, 900)) for (w in arrayOf(left, right)) w.postDelayed({
            if (w.parent != null) { w.invalidate(); (w as? DuoWebView)?.kickFrame() }
        }, ms)
    }

    /** 這個 WebView 在雙分頁時是不是顯示在左螢幕。 */
    fun isPairLeft(w: WebView?): Boolean = portraitPair && w != null && w === pairLeft

    /** 雙分頁時兩個 WebView 各自的位置和大小；不是雙分頁時其他 WebView 恢復填滿。 */
    private fun layoutPair() {
        val layer = presentation?.webLayer ?: return
        for (i in 0 until layer.childCount) {
            val c = layer.getChildAt(i) as? WebView ?: continue
            val lp = when {
                portraitPair && c === pairLeft -> FrameLayout.LayoutParams(pbW, pbH, Gravity.TOP).apply { leftMargin = pBotX }
                portraitPair && c === pairRight -> FrameLayout.LayoutParams(pW, contentH, Gravity.TOP).apply { leftMargin = pTopX }
                else -> FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            }
            val old = c.layoutParams as? FrameLayout.LayoutParams
            if (old == null || old.width != lp.width || old.height != lp.height || old.leftMargin != lp.leftMargin) c.layoutParams = lp
        }
    }

    /** 下屏可以延伸的最大需求寬度：豎屏模式開著時虛擬顯示器要配置這麼寬。 */
    fun portraitWidthNeeded(topHeight: Int, bottomH: Int, scale: Float): Int =
        topHeight + GAP_MAX + (bottomH * scale).roundToInt() + 1

    private fun setPortraitRegions() {
        val topBottom = (pH - barInset).coerceAtLeast(1f)
        topRegion.set(pTopX.toFloat(), 0f, (pTopX + pW).toFloat(), topBottom)
        if (pbW > 0 && pPair) {
            // 雙分頁：左螢幕顯示自己的網頁（從頂端開始）
            bottomRegion.set(pBotX.toFloat(), 0f, (pBotX + pbW).toFloat(), pbH.toFloat())
        } else if (pbW > 0) {
            // 下屏頂端在實體上對齊上屏的 portraitBarH 高度：工具列收起時網頁往上移，下屏也跟著往下取
            val y = (portraitBarH - barInset).coerceAtLeast(0f)
            bottomRegion.set(pBotX.toFloat(), y, (pBotX + pbW).toFloat(), y + pbH)
        } else bottomRegion.setEmpty()
    }

    /** 工具列動畫的每一格：只改畫面畫的範圍，網頁不重新排版。 */
    fun setBarInset(t: Float) {
        barInset = t.coerceAtLeast(0f)
        if (portraitTop) setPortraitRegions()
    }

    /** 網頁讓出工具列的高度（工具列完全展開 = 工具列高度；收起來 = 0）。 */
    fun setWebInset(px: Int) {
        if (webInset == px) return
        webInset = px
        if (portraitTop) setMode(mode)
    }
    val topHeight: Int get() = topH

    /** 開關／調整工具列寬度（網頁不重新載入，只重新排版寬度）。 */
    fun setSideWidth(w: Int) {
        if (!started) { sideW = w.coerceAtLeast(0); return }
        sideW = w.coerceIn(0, vw / 3)
        computeBottom(cropScale)
        setMode(mode)
    }

    /** 游標是否在工具列上。 */
    fun cursorOnSideBar(): Boolean = sideWidth > 0 && cursorX < sideWidth && cursorY < topH

    /** 不重建畫面直接切換下屏模式（網頁、影片繼續播放）。 */
    fun setCropScale(cropScale: Float) {
        if (!started) return
        computeBottom(cropScale)
        setMode(mode)
    }

    /**
     * 切換模式時虛擬顯示器大小不變（變大小會讓 Presentation 被系統關掉），
     * 只改變 WebView 的高度：寬度一樣，所以網頁不會重新載入，只是重新排版高度。
     */
    fun setMode(m: Mode) {
        mode = m
        val pt = portraitTop
        contentH = when (m) {
            // 網頁開了全螢幕圖片檢視器：網頁高度暫時只到上屏，檢視器就會整個顯示在上屏
            Mode.DUAL -> if (viewerOnTop) topH else topH + gap + bottomVirtH
            Mode.TOP -> if (pt) (pH - webInset).coerceAtLeast(1) else topH
            Mode.BOTTOM -> bottomFitH
        }
        when (m) {
            Mode.DUAL -> {
                topRegion.set(0f, 0f, vw.toFloat(), topH.toFloat())
                bottomRegion.set(bottomDual)
            }
            Mode.TOP -> {
                if (pt) setPortraitRegions()
                else { topRegion.set(0f, 0f, vw.toFloat(), topH.toFloat()); bottomRegion.setEmpty() }
            }
            Mode.BOTTOM -> {
                topRegion.setEmpty()
                bottomRegion.set(0f, 0f, vw.toFloat(), bottomFitH.toFloat())
            }
        }
        // 有工具列時網頁往右讓出工具列的寬度（上屏左邊那一塊由工具列蓋住）
        // （虛擬顯示器可能比上屏寬，所以寬度一律明確指定，不用 MATCH_PARENT）
        val webW = if (pt) portraitTotalW else vw - sideWidth
        // 豎屏網頁畫面縮小時 WebView 加高（縮小後下面才有內容）
        val webH = when {
            pageScale < 1f && pageScaleOn -> (contentH / minPageScale).roundToInt()
            pt && pPair -> maxOf(contentH, pbH) // 雙分頁：左螢幕的網頁可能比右邊高
            else -> contentH
        }
        if (pageScale < 1f && !pageScaleOn) {
            pageScale = 1f
            presentation?.webLayer?.apply { scaleX = 1f; scaleY = 1f; translationX = 0f }
        }
        presentation?.webLayer?.layoutParams =
            FrameLayout.LayoutParams(webW, webH, Gravity.TOP).apply { leftMargin = sideWidth }
        layoutPair()
        resetShift()
        customView?.layoutParams = videoParams()
        cursorX = cursorX.coerceIn(0f, contentW - 1f)
        cursorY = cursorY.coerceIn(0f, contentH - 1f)
        Session.invalidateScreens()
    }

    // ---------------- 頁尾上推（雙屏時） ----------------
    //
    // 剛好一頁高、不能捲動的網頁（例如 Google 登入），重要內容可能正好被轉軸切成兩半。
    // 當網頁已經不能再往下捲時，繼續往下捲就把整個網頁往上推（最多把下屏內容整個推到上屏），
    // 往回捲時先把網頁推回原位。網頁內有可捲動的區塊時不會搶它的捲動。

    var shift = 0f
        private set
    private var lastTouchY = 0f
    /** 觸控點/游標底下是否有「還能往下捲」的內層區塊（由 JS 非同步檢查，未知時當作有）。 */
    private var innerScrollable = true
    /** 觸控點/游標底下是否有「還能往左捲」的內層區塊（例如橫向輪播），未知時當作有。 */
    private var innerScrollableLeft = true
    /** 觸控點/游標底下是否有「還能往右捲」的內層區塊，未知時當作有。 */
    private var innerScrollableRight = true
    private var innerCheckAt = 0L
    /** 內層捲動檢查的序號：網頁忙（JS 卡住）時舊的回答可能晚到，只採用最新一次的。 */
    private var innerSeq = 0
    private var innerPending = false

    /**
     * 往下方向是否有內層區塊會接走捲動。網頁的 JS 忙碌時（例如載入大型腳本）回答會晚好幾秒，
     * 等不到回答超過 150ms 就當作沒有，不然那段時間頁尾上推完全沒反應。
     */
    private fun innerBlocksDown(): Boolean =
        innerScrollable && !(innerPending && SystemClock.uptimeMillis() - innerCheckAt > 150)

    /** 網頁正在假全螢幕（影片固定在上屏）：不能上推／左右移網頁，不然影片會跟著被推出上屏，看起來像離開了全螢幕。 */
    private val pseudoFs: Boolean get() = Session.browser?.let { b -> b.tabs.isNotEmpty() && b.tab.pseudoFs } == true

    /** 可以頁尾上推：雙屏，或豎屏放大裁切（左屏比右屏矮，推到網頁底部切齊左屏底部）。 */
    private val pushUpOn: Boolean get() = (mode == Mode.DUAL || (portraitSpan && !pPair && pageScale >= 1f)) && !pseudoFs

    private val maxShift: Float get() = when {
        !pushUpOn -> 0f
        mode == Mode.DUAL -> (bottomVirtH + gap).toFloat()
        else -> (contentH - bottomRegion.bottom).coerceAtLeast(0f)
    }

    fun resetShift() {
        resetPagePushUp()
        setHShift(0f)
        resetBottomZoom()
    }

    fun resetPagePushUp() = setShift(0f)

    private fun setShift(s: Float) {
        val v = s.coerceIn(0f, maxShift)
        if (v == shift) return
        shift = v
        presentation?.webLayer?.translationY = -v
    }

    // ---------------- 左右拖看下屏被裁掉的兩邊（放大裁切、沒有工具列時） ----------------
    //
    // 預設下屏置中裁切（上下內容對齊）。
    // 網頁已經在最左邊時再往右拖，整個網頁往右移，最多移到下屏從網頁最左邊開始（上屏左邊露出黑邊）；
    // 網頁已經在最右邊時再往左拖，整個網頁往左移，最多移到下屏顯示到網頁最右邊（上屏右邊露出黑邊）。
    // 往反方向拖時先移回原位。

    /** 網頁左右移動量：正值 = 往右移（看左邊）、負值 = 往左移（看右邊）。 */
    var hShift = 0f
        private set
    private var lastTouchX = 0f
    private var touchStartX = 0f
    private var touchStartY = 0f
    /** 這次拖動的方向：0 = 還沒決定、1 = 橫向、2 = 直向。 */
    private var dragAxis = 0

    private val hShiftEnabled: Boolean get() = mode == Mode.DUAL && !viewerOnTop && sideW == 0 && cropScale > 0f && !pseudoFs
    /** 最多往右移多少（= 下屏左邊被裁掉的寬度）。 */
    private val maxHShift: Float get() = if (hShiftEnabled) bottomDual.left.coerceAtLeast(0f) else 0f
    /** 最多往左移多少（= 下屏右邊被裁掉的寬度）。 */
    private val maxHShiftLeft: Float get() = if (hShiftEnabled) (vw - bottomDual.right).coerceAtLeast(0f) else 0f

    private fun setHShift(s: Float) {
        val v = s.coerceIn(-maxHShiftLeft, maxHShift)
        if (v == hShift) return
        hShift = v
        presentation?.webLayer?.translationX = v
    }

    /** 手指橫向移動 d（正值 = 往右拖 = 想看左邊；負值 = 往左拖 = 想看右邊）。 */
    private fun hShiftByDrag(d: Float) {
        if (d == 0f || !hShiftEnabled) return
        val w = currentWeb() ?: return
        if (d > 0f) {
            when {
                hShift < 0f -> setHShift((hShift + d).coerceAtMost(0f)) // 先移回原位
                !w.canScrollHorizontally(-1) && !innerScrollableLeft -> setHShift(hShift + d)
            }
        } else {
            when {
                hShift > 0f -> setHShift((hShift + d).coerceAtLeast(0f))
                !w.canScrollHorizontally(1) && !innerScrollableRight -> setHShift(hShift + d)
            }
        }
    }

    // ---------------- 圖片檢視器放上屏 ----------------

    /** 網頁開著全螢幕圖片檢視器（例如 B 站留言的大圖）：雙屏時網頁暫時只用上屏的高度。 */
    private var viewerOnTop = false

    fun setViewerOnTop(on: Boolean) {
        if (viewerOnTop == on || !started) return
        viewerOnTop = on
        setMode(mode)
    }

    /** 上屏佔網頁高度的比例（給網頁的假全螢幕用）；不是雙屏時 0。 */
    fun topRatio(w: WebView? = null): Float = when {
        !started || contentH <= 0 -> 0f
        mode == Mode.DUAL && !viewerOnTop -> topH.toFloat() / contentH
        // 雙分頁的左螢幕：影片佔滿左螢幕寬度、固定在最上面
        portraitPair && w != null && w === pairLeft && pbH > 0 -> (pbW * 9f / 16f / pbH).coerceAtMost(0.9f)
        // 豎屏：影片佔滿右屏寬度、固定在右屏最上面（16:9），下面照常顯示網頁
        portraitSpan -> (pW * 9f / 16f / contentH).coerceAtMost(0.9f)
        else -> 0f
    }

    /**
     * 假全螢幕影片的位置（佔網頁寬度的比例）："左緣,寬度,放最下面(1/0)"；空字串 = 整個寬度、放最上面。
     * 豎屏時所有模式的影片都放在螢幕最上面（放大裁切：只佔右屏那一塊）。
     */
    fun fsBox(w: WebView? = null): String = when {
        !started || !portraitSpan || contentW <= 0 -> ""
        portraitPair -> "0,1,0"
        else -> "${pTopX.toFloat() / contentW},${pW.toFloat() / contentW},0"
    }

    /**
     * 影片假全螢幕時圖片檢視器的範圍（佔網頁寬高的比例）："左,上,寬,高"；空字串 = 不用調整。
     * 放大裁切：放滿左螢幕；雙分頁：放在影片以外的地方。
     */
    fun viewerBox(w: WebView? = null): String {
        if (!started || !portraitSpan || contentW <= 0 || contentH <= 0) return ""
        if (portraitPair) {
            val r = topRatio(w)
            return "0,$r,1,${1f - r}" // 影片在最上面：檢視器放在影片下面
        }
        if (pbW <= 0) return ""
        val top = bottomRegion.top.coerceIn(0f, contentH - 1f)
        val h = minOf(pbH.toFloat(), contentH - top)
        return "${pBotX.toFloat() / contentW},${top / contentH},${pbW.toFloat() / contentW},${h / contentH}"
    }

    /**
     * 給網頁排版用的雙屏位置（佔網頁高度的比例）："上屏底, 下屏頂, 下屏底"；不是雙屏時空字串。
     * 例如 YouTube Shorts 一則放上屏、下一則剛好從下屏頂端開始。
     */
    fun screenGeom(): String =
        if (started && mode == Mode.DUAL && !viewerOnTop && contentH > 0)
            "${topH.toFloat() / contentH},${(topH + gap).toFloat() / contentH},${(topH + gap + bottomVirtH).toFloat() / contentH}"
        else ""

    private fun currentWeb(): WebView? = Session.browser?.web

    /** 非同步檢查 (x,y)（虛擬顯示器座標）底下有沒有還能往下 / 往左捲的內層區塊。 */
    private fun checkInnerScrollable(x: Float, y: Float) {
        val w = currentWeb() ?: return
        val now = SystemClock.uptimeMillis()
        if (now - innerCheckAt < 200) return
        // 上一次還沒回答（網頁忙）就先不再問：不然計時一直重來、晚到的回答也都被當成舊的丟掉
        // （按下手指時 innerCheckAt 歸零，一定重問；卡超過 2 秒也重問）
        if (innerPending && innerCheckAt != 0L && now - innerCheckAt < 2000) return
        innerCheckAt = now
        val seq = ++innerSeq
        innerPending = true
        @Suppress("DEPRECATION")
        val scale = w.scale.takeIf { it > 0f } ?: 1f
        // 雙分頁：右螢幕的 WebView 不在最左邊，扣掉它的位置
        val ox = if (portraitPair) w.left.toFloat() else 0f
        val cx = (x - sideWidth - hShift - ox) / scale
        val cy = (y + shift) / scale
        // 回傳位元：1 = 有還能往下捲的區塊、2 = 還能往左捲、4 = 還能往右捲
        w.evaluateJavascript(
            "(function(x,y){var e=document.elementFromPoint(x,y),r=0;" +
                "while(e&&e!==document.body&&e!==document.documentElement){" +
                "var cs=getComputedStyle(e),s=cs.overflowY,t=cs.overflowX;" +
                "if((s==='auto'||s==='scroll')&&e.scrollHeight>e.clientHeight+1&&e.scrollTop+e.clientHeight<e.scrollHeight-1)r|=1;" +
                "if((t==='auto'||t==='scroll')&&e.scrollWidth>e.clientWidth+1){" +
                "if(e.scrollLeft>0)r|=2;if(e.scrollLeft+e.clientWidth<e.scrollWidth-1)r|=4;}" +
                "e=e.parentElement;}return r;})($cx,$cy)"
        ) { r ->
            if (seq != innerSeq) return@evaluateJavascript
            innerPending = false
            val bits = r?.trim('"')?.toIntOrNull()
            innerScrollable = bits == null || bits and 1 != 0
            innerScrollableLeft = bits != null && bits and 2 != 0
            innerScrollableRight = bits != null && bits and 4 != 0
        }
    }

    private fun canPushPageUp(screenY: Float): Boolean {
        val w = currentWeb() ?: return false
        if (w.canScrollVertically(1)) return false
        if (!Session.isThor || Session.prefs.pageEndPushUp) return true
        // Thor 預設只允許從上屏移開無法捲動的固定頁面。
        return !viewerOnTop && screenY < topH && !w.canScrollVertically(-1)
    }

    /** 手指移動 d（虛擬顯示器座標，負值=往上滑=往下捲）。 */
    private fun shiftByDrag(d: Float) {
        if (!pushUpOn || d == 0f) return
        if (d < 0f) {
            if (!innerBlocksDown() && canPushPageUp(touchStartY)) setShift(shift - d)
        } else if (shift > 0f) {
            setShift(shift - d)
        }
    }

    /** 全螢幕影片：雙屏時只放在上屏，單屏時填滿那個螢幕。 */
    private fun videoHeight() = if (mode == Mode.DUAL) topH else contentH

    /** 全螢幕影片的位置：豎屏時只放在上屏那一塊。 */
    private fun videoParams() =
        if (portraitPair && Session.browser?.web?.let { isPairLeft(it) } == true)
            FrameLayout.LayoutParams(pbW, pbH, Gravity.TOP).apply { leftMargin = pBotX }
        else if (portraitTop) FrameLayout.LayoutParams(pW, videoHeight(), Gravity.TOP).apply { leftMargin = pTopX }
        else FrameLayout.LayoutParams(vw - sideWidth, videoHeight(), Gravity.TOP).apply { leftMargin = sideWidth }

    /** 網頁目前的寬度（虛擬顯示器座標）：豎屏時是直式寬度（延伸到下屏時包含下屏）。 */
    private val contentW: Int get() = if (portraitTop) portraitTotalW else vw

    // ---------------- 分頁：每個分頁一個 WebView，同時只顯示一個 ----------------

    /** incognito = 無痕分頁：用獨立的 WebView 設定檔（Cookie、快取、登入都和一般分頁分開）。 */
    fun createWebView(incognito: Boolean = false): WebView = presentation!!.newWebView(incognito)

    /** 目前顯示的分頁。 */
    private var shownWeb: WebView? = null

    /** [keep] = 雙分頁時左螢幕的 WebView，不要藏起來。 */
    fun showWebView(w: WebView, keep: WebView? = null) {
        val layer = presentation?.webLayer ?: return
        shownWeb = w
        if (keep == null) { pairLeft = null; pairRight = null; layoutPair() }
        w.translationX = 0f
        w.visibility = View.VISIBLE
        w.bringToFront() // 舊的分頁晚一點才藏，這段時間新的蓋在上面
        w.onResume()
        w.requestFocus()
        w.postInvalidate()
        for (i in 0 until layer.childCount) {
            val c = layer.getChildAt(i) as? WebView ?: continue
            if (c === w || c === keep || c.visibility == View.GONE || c.translationX != 0f) continue
            // 有影片的網頁：不藏起來（WebView 藏起來再顯示時影片畫面會卡住，只有聲音），
            // 網頁自己先暫停影片，WebView 移到畫面外（不畫，但 WebView 仍當作顯示中）。
            // 沒有影片的網頁：先讓網頁拿掉影片畫面層、畫完一格，再藏起來暫停
            c.evaluateJavascript("window.__duoHide&&window.__duoHide()") { r ->
                c.postDelayed({
                    if (shownWeb === c || c === pairLeft || c.parent == null) return@postDelayed
                    if (r == "\"keep\"") c.translationX = (layer.width.coerceAtLeast(vw) * 2).toFloat()
                    else { c.visibility = View.GONE; c.onPause() }
                }, 150)
            }
        }
    }

    fun destroyWebView(w: WebView) {
        (w.parent as? ViewGroup)?.removeView(w)
        w.destroy()
    }

    @Volatile private var starved = false
    private fun onImage(r: ImageReader) {
        if (!synchronized(ScreenRenderer.lock) { takeImage(r) }) return
        ScreenRenderer.drawAll()
    }

    /** 取出最新畫格（持有鎖時呼叫）；沒有新畫格時回傳 false。 */
    private fun takeImage(r: ImageReader): Boolean {
        if (reader !== r) return false
        val img = try {
            r.acquireLatestImage()
        } catch (e: IllegalStateException) {
            starved = true
            null
        } ?: return false
        // 畫面暫停中（全螢幕切換的過程）：丟掉新畫面，螢幕停在切換前的那一張
        if (SystemClock.uptimeMillis() < frozenUntil) {
            img.close(); return false
        }
        val hb = img.hardwareBuffer
        if (hb == null) {
            img.close(); return false
        }
        val bmp = Bitmap.wrapHardwareBuffer(hb, ColorSpace.get(ColorSpace.Named.SRGB))
        if (bmp == null) {
            hb.close(); img.close(); return false
        }
        // 保留最近兩張，避免正在顯示的緩衝區被生產者覆寫；
        // 直接顯示模式下螢幕自己也會持有參照，等系統放掉才還回去
        val fb = FrameBuf(img, hb, bmp) {
            // 之前因為緩衝區被佔滿而拿不到新畫格：現在空出一個了，補拿一次
            if (starved) { starved = false; ScreenRenderer.handler.post { reader?.let { onImage(it) } } }
        }
        held.addLast(fb)
        current = fb
        while (held.size > (if (ScreenRenderer.direct) 1 else 2)) held.removeFirst().release()
        return true
    }

    // ---------------- 切換時暫停畫面 ----------------
    //
    // 網頁全螢幕改成「影片放上屏」的過程中，WebView 會先進真的全螢幕、再退回一般網頁、再排成假全螢幕，
    // 中間幾個畫面一閃一閃的。切換期間螢幕停在原本的畫面，排好之後才一次換過去。

    @Volatile private var frozenUntil = 0L

    /** 暫停更新畫面最多 ms 毫秒（時間到自動恢復，避免卡住）。 */
    fun freeze(ms: Long) {
        frozenUntil = SystemClock.uptimeMillis() + ms
        main.postDelayed({ if (SystemClock.uptimeMillis() >= frozenUntil) Session.invalidateScreens() }, ms + 50)
    }

    /** 恢復更新畫面；delayMs 之後才恢復（讓網頁先畫好新的版面）。 */
    fun unfreeze(delayMs: Long = 0) {
        if (frozenUntil == 0L) return
        if (delayMs <= 0) { frozenUntil = 0L; Session.invalidateScreens(); return }
        frozenUntil = minOf(frozenUntil, SystemClock.uptimeMillis() + delayMs)
    }

    fun release() {
        presentation?.webLayer?.let { layer ->
            val all = (0 until layer.childCount).mapNotNull { layer.getChildAt(it) as? WebView }
            all.forEach { destroyWebView(it) }
        }
        try { presentation?.dismiss() } catch (_: Exception) {}
        presentation = null
        vd?.release(); vd = null
        synchronized(ScreenRenderer.lock) {
            held.forEach { it.release() }; held.clear()
            current = null
            reader?.close(); reader = null
        }
        started = false
    }

    // ---------------- 長按連結 ----------------
    //
    // WebView 在虛擬顯示器上，長按連結時不會呼叫長按處理、也不會跳出系統選單。
    // 這裡自己計時：按住不動 0.55 秒，問網頁那裡是不是連結／圖片；是的話取消這次觸控、開 App 自己的選單。

    private val lpHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var lpRunnable: Runnable? = null
    private var lpStartX = 0f
    private var lpStartY = 0f
    private var lpDown = false
    private var lpSwallow = false

    private fun cancelLongPress() {
        lpRunnable?.let { lpHandler.removeCallbacks(it) }
        lpRunnable = null
    }

    private fun trackLongPress(root: View, e: MotionEvent, action: Int) {
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                cancelLongPress()
                lpDown = true
                lpStartX = e.x; lpStartY = e.y
                val x = e.x; val y = e.y
                val r = Runnable {
                    lpRunnable = null
                    if (!lpDown) return@Runnable
                    Session.browser?.linkAt(x, y) { isLink ->
                        if (!isLink || !lpDown) return@linkAt
                        // 是連結：送「取消」給網頁，這次觸控不會變成點擊或選取文字
                        lpSwallow = true
                        val now = android.os.SystemClock.uptimeMillis()
                        val c = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, x, y, 0)
                        root.dispatchTouchEvent(c)
                        c.recycle()
                    }
                }
                lpRunnable = r
                lpHandler.postDelayed(r, 550)
            }
            MotionEvent.ACTION_MOVE -> {
                val slop = 24f
                if (abs(e.x - lpStartX) > slop || abs(e.y - lpStartY) > slop) cancelLongPress()
            }
            MotionEvent.ACTION_POINTER_DOWN -> cancelLongPress()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { lpDown = false; cancelLongPress() }
        }
    }

    // ---------------- 觸控 ----------------

    private val backGesture = PortraitBack()
    /** 返回手勢剛接手：正在把取消事件送給網頁（這一下不再經過返回手勢）。 */
    private var backCancelling = false

    /** 豎屏左螢幕：擋掉系統在左邊緣的返回手勢，只用 App 自己的（見 PortraitBack）。 */
    fun excludeSystemBack(v: ScreenView, on: Boolean) = backGesture.excludeSystemBack(v, on)

    fun onScreenTouch(v: ScreenView, ev: MotionEvent) {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) Diag.log("TOUCH") {
            "按下 畫面區域=${v.region.toShortString()} 大小=${v.width}x${v.height} 模式=$mode" +
                (if (webRoot == null) "　沒有網頁（不處理）" else "") +
                (if (synthActive || v.width == 0 || v.region.isEmpty) "　略過（合成中/大小 0/區域空）" else "") +
                (if (touchOwner != null && touchOwner !== v) "　另一個螢幕正在觸控" else "")
        }
        val root = webRoot ?: return
        if (synthActive || v.width == 0 || v.region.isEmpty) return
        val action = ev.actionMasked
        if (ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) mouseUsed(v)
        // 豎屏：左螢幕從左邊緣往右滑、右螢幕從右邊緣往左滑 = 返回。
        // 邊緣上一開始照常交給網頁（點邊緣的按鈕要按得到），確定是往內滑才接手，網頁那邊送取消
        if (!backCancelling) {
            val edges = if (action == MotionEvent.ACTION_DOWN && portraitTop && touchOwner == null) Session.appBackEdges(v) else 0
            when (backGesture.onTouch(v, ev, edges)) {
                PortraitBack.CONSUME -> return
                PortraitBack.TAKE_OVER -> {
                    val c = MotionEvent.obtain(ev)
                    c.setAction(MotionEvent.ACTION_CANCEL)
                    backCancelling = true
                    try { onScreenTouch(v, c) } finally { backCancelling = false; c.recycle() }
                    return
                }
            }
        }
        // 兩根手指分別在兩個螢幕：合成一個雙指事件交給網頁（跨螢幕縮放）
        if (crossActive && (v === touchOwner || v === crossView)) { onCrossTouch(v, ev, root); return }
        if (action == MotionEvent.ACTION_DOWN && touchOwner != null && touchOwner !== v && canCrossPinch(v)) {
            startCross(v, ev, root); return
        }
        if (action == MotionEvent.ACTION_DOWN) {
            if (touchOwner != null && touchOwner !== v) return
            touchOwner = v
            // 雙分頁：碰到哪個螢幕，那個螢幕的分頁就是目前的分頁（工具列網址、返回等都對它）
            if (portraitPair) Session.browser?.focusPairSide(left = Session.isPortraitBottom(v))
            if (cursorVisible) {
                cursorVisible = false
                Session.invalidateScreens()
            }
        }
        if (touchOwner !== v) return
        // 影片全螢幕時在下屏兩指縮放：App 自己放大下屏（放大鏡），不交給網頁縮放。
        // 網頁一縮放，固定在上屏的影片就會跟著放大／移動，修正又總是慢一兩格而閃爍
        if (pinchView === v || (action == MotionEvent.ACTION_POINTER_DOWN && canMagnify(v))) {
            onPinch(v, ev, root)
            return
        }
        val vr = v.viewRegion
        val m = Matrix()
        // 放大時最上面不放大的那一條（影片）：這次觸控從那裡開始的話照原比例換算
        if (action == MotionEvent.ACTION_DOWN) touchInBand = v.bandPx > 0f && ev.y < v.viewInset
        if (touchInBand && v.bandPx > 0f) {
            m.setTranslate(0f, -v.insetTop)
            m.postScale(v.region.width() / v.width, v.region.height() / v.contentHeight)
            m.postTranslate(v.region.left, v.region.top)
        } else {
            // viewInset：豎屏時上面讓給工具列的高度（網頁畫面從那裡開始），放大時再加上不放大的那一條
            m.setTranslate(0f, -v.viewInset)
            m.postScale(vr.width() / v.width, vr.height() / v.viewContentH)
            m.postTranslate(vr.left, vr.top)
        }
        // 豎屏工具列：用手指在螢幕上的移動方向決定要收起還是叫出工具列（網頁內層捲動區塊也適用）
        // 雙分頁時只有上屏（有工具列的那個）會收起／叫出工具列
        if (portraitTop && !(portraitPair && Session.isPortraitBottom(v))) {
            when (action) {
                MotionEvent.ACTION_DOWN -> { lastBarY = ev.y; Session.ui?.onPortraitFinger(true) }
                MotionEvent.ACTION_MOVE -> if (ev.pointerCount == 1) {
                    Session.ui?.onPortraitScroll(lastBarY - ev.y, touching = true)
                    lastBarY = ev.y
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> Session.ui?.onPortraitFinger(false)
            }
        }
        // 滑鼠：WebView 不把滑鼠的 DOWN/UP 當點擊（它等的是另外送的 BUTTON_PRESS），
        // 這裡改成手指觸控再送，點擊、拖動捲動、長按選單就都和手指一樣
        val e2 = if (ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) asFinger(ev) else MotionEvent.obtain(ev)
        e2.transform(m)
        // 長按連結時已經開了選單：這次觸控剩下的部分不送給網頁（不然放開時會變成點擊）
        if (lpSwallow) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) { lpSwallow = false; touchOwner = null }
            e2.recycle()
            return
        }
        // 滑鼠右鍵：直接開連結／圖片選單（和長按一樣），這次按鍵不送給網頁
        if (action == MotionEvent.ACTION_DOWN && ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE &&
            ev.buttonState and MotionEvent.BUTTON_PRIMARY == 0 && ev.buttonState and MotionEvent.BUTTON_SECONDARY != 0
        ) {
            cancelLongPress()
            lpSwallow = true
            Session.browser?.linkAt(e2.x, e2.y) { }
            e2.recycle()
            return
        }
        if (pageZoomTouch(root, e2, action)) {
            e2.recycle()
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) touchOwner = null
            return
        }
        trackLongPress(root, e2, action)
        // 記下第一根手指的位置和按下時間（另一個螢幕再放一根手指時，合成雙指事件要用）
        if (e2.pointerCount >= 1) { ownerVX = e2.getX(0); ownerVY = e2.getY(0) }
        if (action == MotionEvent.ACTION_DOWN) { ownerDownTime = ev.downTime; ownerPointers = 1 }
        else if (action == MotionEvent.ACTION_POINTER_DOWN) ownerPointers = ev.pointerCount
        else if (action == MotionEvent.ACTION_POINTER_UP) ownerPointers = ev.pointerCount - 1
        if (action == MotionEvent.ACTION_DOWN) {
            markUserInput()
            fakeWm?.dismissIfOutside(e2.x, e2.y)
            lastTouchY = e2.y
            lastTouchX = e2.x
            touchStartX = e2.x
            touchStartY = e2.y
            dragAxis = 0
            innerScrollable = true
            // 橫向先當作「沒有」內層捲動區塊：網頁還在載入時 JS 常常來不及回答，
            // 當作有的話左右拖就要等網頁載入完才有反應。查到有（例如橫向輪播）再讓給它
            innerScrollableLeft = false
            innerScrollableRight = false
            innerCheckAt = 0L
            checkInnerScrollable(e2.x, e2.y)
        } else if (action == MotionEvent.ACTION_MOVE && e2.pointerCount == 1) {
            // 先調整上推量再送出事件：網頁跟著手指移動，WebView 本身看到的座標不變
            shiftByDrag(e2.y - lastTouchY)
            // 橫向移動：先判斷這次拖動主要是橫的還是直的，直向拖動時不左右移網頁
            if (dragAxis == 0) {
                val ax = abs(e2.x - touchStartX)
                val ay = abs(e2.y - touchStartY)
                if (ax + ay > 24f) {
                    dragAxis = if (ax > ay * 1.5f) 1 else 2
                    // 剛判定為橫向：把判定前累積的移動量一起算進去，網頁才會完全跟著手指
                    if (dragAxis == 1) { hShiftByDrag(e2.x - touchStartX); panScaledPage(e2.x - touchStartX) }
                }
            } else if (dragAxis == 1) { hShiftByDrag(e2.x - lastTouchX); panScaledPage(e2.x - lastTouchX) }
            // 放大鏡放大中：左右拖動 = 移動放大鏡看左右兩邊（上下拖動照常捲網頁）
            if (dragAxis == 1 && v.zoom > 1f) {
                v.panBy(-(ev.x - lastScreenX) * vr.width() / v.width, 0f)
            }
            lastTouchY = e2.y
            lastTouchX = e2.x
        }
        lastScreenX = ev.x
        root.dispatchTouchEvent(e2)
        // 影片全螢幕時點一下：電腦版播放器（例如 B 站）只在滑鼠移動時叫出播放工具列，手指點沒反應。
        // 點完補兩下滑鼠移動，工具列就會出來
        if (action == MotionEvent.ACTION_UP && dragAxis == 0 && pseudoFs) {
            val tx = e2.x; val ty = e2.y
            main.postDelayed({ hoverAt(tx, ty); hoverAt(tx + 2f, ty + 1f) }, 60)
        }
        e2.recycle()
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) touchOwner = null
    }

    // ---------------- 豎屏放大裁切：網頁再縮小 ----------------
    //
    // 網頁本身縮到最小時（剛好橫跨兩個螢幕）再兩指縮小：整個網頁畫面再縮小，最小到網頁寬度 = 一個螢幕寬。
    // 只縮畫面（WebView 不重新排版），縮小時 WebView 先加高，下面才有內容補上來。

    /** 網頁畫面縮放倍率（1 = 不縮）。 */
    private var pageScale = 1f
    private val pageScaleOn: Boolean get() = portraitSpan && !pPair && customView == null && !pseudoFs
    private val minPageScale: Float get() = if (portraitTotalW > 0) pW.toFloat() / portraitTotalW else 1f
    private var pzOn = false
    private var pzDist = 0f

    private fun pinchDist(e: MotionEvent): Float =
        if (e.pointerCount < 2) 0f else kotlin.math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))

    /** 回傳 true = 這個事件由網頁畫面縮放處理，不交給網頁。 */
    private fun pageZoomTouch(root: View, e: MotionEvent, action: Int): Boolean {
        if (!pageScaleOn) { if (pageScale != 1f) setPageScale(1f, 0f); pzOn = false; return false }
        when (action) {
            MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount == 2) {
                pzDist = pinchDist(e)
                // 已經縮小過：這次雙指直接控制畫面縮放
                if (pageScale < 1f && !pzOn) { pzOn = true; cancelWeb(root, e) }
                return pzOn
            }
            MotionEvent.ACTION_MOVE -> if (e.pointerCount >= 2 && pzDist > 0f) {
                val d = pinchDist(e)
                val ratio = d / pzDist
                if (!pzOn) {
                    // 網頁已經不能再縮小、手指還在往內捏：接手
                    if (ratio < 0.97f && currentWeb()?.let { @Suppress("DEPRECATION") !it.canZoomOut() } == true) {
                        pzOn = true; cancelWeb(root, e); pzDist = d
                    }
                    return pzOn
                }
                val fx = (e.getX(0) + e.getX(1)) / 2f
                setPageScale(pageScale * ratio, fx)
                pzDist = d
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val was = pzOn
                pzOn = false; pzDist = 0f
                return was
            }
        }
        return pzOn
    }

    /** 恢復原大小（例如影片進入假全螢幕時：影片的位置和大小不能跟著縮放）。 */
    fun resetPageScale() { if (pageScale != 1f) setPageScale(1f, 0f) }

    /** 網頁畫面縮小時，手指左右拖動整個畫面（不超出兩個螢幕的範圍）。回傳 true = 有移動。 */
    private fun panScaledPage(dx: Float): Boolean {
        if (pageScale >= 1f || dx == 0f) return false
        val layer = presentation?.webLayer ?: return false
        val max = (portraitTotalW * (1f - pageScale)).coerceAtLeast(0f)
        val nx = (layer.translationX + dx).coerceIn(0f, max)
        if (nx == layer.translationX) return false
        layer.translationX = nx
        Session.invalidateScreens()
        return true
    }

    private fun cancelWeb(root: View, e: MotionEvent) {
        cancelLongPress()
        val c = MotionEvent.obtain(e)
        c.action = MotionEvent.ACTION_CANCEL
        root.dispatchTouchEvent(c)
        c.recycle()
    }

    private fun setPageScale(s: Float, focusX: Float) {
        val layer = presentation?.webLayer ?: return
        val ns = s.coerceIn(minPageScale, 1f)
        val old = pageScale
        val wasScaled = old < 1f
        pageScale = ns
        if (ns >= 1f) {
            layer.scaleX = 1f; layer.scaleY = 1f; layer.translationX = hShift
        } else {
            // 手指中間那一點的內容不動；網頁不超出兩個螢幕的範圍
            val cx = (focusX - layer.translationX) / old
            val tx = (focusX - cx * ns).coerceIn(0f, (portraitTotalW * (1f - ns)).coerceAtLeast(0f))
            layer.pivotX = 0f; layer.pivotY = 0f
            layer.scaleX = ns; layer.scaleY = ns
            layer.translationX = tx
        }
        // 開始縮小／回到原大小：改 WebView 高度（只在這兩個時候排版）
        if (wasScaled != (ns < 1f)) setMode(mode)
        Session.invalidateScreens()
    }

    // ---------------- 跨螢幕雙指縮放 ----------------
    //
    // 一根手指在上屏、一根在下屏：兩個螢幕各自收到單指事件，這裡把它們合成一個雙指事件
    // （pointer 0 = 先按的螢幕、pointer 1 = 後按的螢幕），網頁就會當成兩指縮放。
    // 任一根手指放開就結束這次手勢，剩下的手指要放開重按才會再捲動。

    private var crossActive = false
    private var crossView: ScreenView? = null
    private var ownerVX = 0f
    private var ownerVY = 0f
    private var ownerDownTime = 0L
    private var ownerPointers = 0
    private var crossVX = 0f
    private var crossVY = 0f
    /** 合成的雙指手勢已經結束，等兩邊的手指都放開。 */
    private var crossEnded = false
    private var ownerUp = false
    private var crossUp = false

    /** 兩個螢幕都在顯示網頁、第一個螢幕只有一根手指時才合成。 */
    private fun canCrossPinch(v: ScreenView): Boolean {
        val o = touchOwner ?: return false
        if (synthActive || lpSwallow || pinchView != null || ownerPointers != 1) return false
        if (o.region.isEmpty || v.region.isEmpty || o.width == 0 || v.width == 0) return false
        return (mode == Mode.DUAL || (portraitSpan && !pPair)) && customView == null
    }

    private fun toVirtual(v: ScreenView, x: Float, y: Float): Pair<Float, Float> {
        val vr = v.viewRegion
        return (vr.left + x * vr.width() / v.width) to (vr.top + (y - v.insetTop) * vr.height() / v.contentHeight)
    }

    private fun dispatchPair(root: View, action: Int, eventTime: Long) {
        val props = Array(2) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply { x = ownerVX; y = ownerVY; pressure = 1f; size = 0.1f },
            MotionEvent.PointerCoords().apply { x = crossVX; y = crossVY; pressure = 1f; size = 0.1f },
        )
        val e = MotionEvent.obtain(ownerDownTime, eventTime, action, 2, props, coords, 0, 0, 1f, 1f, 0, 0,
            InputDevice.SOURCE_TOUCHSCREEN, 0)
        // 豎屏放大裁切：跨螢幕雙指一樣可以把網頁畫面再縮小／放大回原大小（和同一個螢幕上的雙指相同）
        if (!pageZoomTouch(root, e, e.actionMasked)) root.dispatchTouchEvent(e)
        e.recycle()
    }

    private fun startCross(v: ScreenView, ev: MotionEvent, root: View) {
        cancelLongPress()
        crossActive = true; crossEnded = false; ownerUp = false; crossUp = false
        crossView = v
        val (x, y) = toVirtual(v, ev.getX(0), ev.getY(0))
        crossVX = x; crossVY = y
        dispatchPair(root, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), ev.eventTime)
    }

    private fun onCrossTouch(v: ScreenView, ev: MotionEvent, root: View) {
        val isOwner = v === touchOwner
        val action = ev.actionMasked
        val (x, y) = toVirtual(v, ev.getX(0), ev.getY(0))
        when (action) {
            MotionEvent.ACTION_MOVE -> if (!crossEnded) {
                if (isOwner) { ownerVX = x; ownerVY = y } else { crossVX = x; crossVY = y }
                dispatchPair(root, MotionEvent.ACTION_MOVE, ev.eventTime)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!crossEnded) {
                    // 先放開的那根手指 POINTER_UP，接著整個手勢 UP（剩下的手指不再接著捲動）
                    crossEnded = true
                    val idx = if (isOwner) 0 else 1
                    dispatchPair(root, MotionEvent.ACTION_POINTER_UP or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), ev.eventTime)
                    val rx = if (isOwner) crossVX else ownerVX
                    val ry = if (isOwner) crossVY else ownerVY
                    val up = MotionEvent.obtain(ownerDownTime, ev.eventTime, MotionEvent.ACTION_UP, rx, ry, 0)
                    up.source = InputDevice.SOURCE_TOUCHSCREEN
                    // 剛才是網頁畫面縮放（網頁已經收到取消）：不再送放開給網頁
                    if (!pageZoomTouch(root, up, MotionEvent.ACTION_UP)) root.dispatchTouchEvent(up)
                    up.recycle()
                }
                if (isOwner) ownerUp = true else crossUp = true
                if (ownerUp && crossUp) {
                    crossActive = false; crossView = null; touchOwner = null; ownerPointers = 0
                    if (portraitTop) Session.ui?.onPortraitFinger(false)
                }
            }
        }
    }

    // ---------------- 下屏放大鏡 ----------------

    private var lastBarY = 0f
    private var lastScreenX = 0f
    /** 正在兩指縮放的螢幕；縮放開始時的手指距離、中心點、放大鏡位置。 */
    private var pinchView: ScreenView? = null
    private var pinchSpan = 0f
    private var pinchFx = 0f
    private var pinchFy = 0f
    private var pinchZoom = 1f
    private val pinchPt = android.graphics.PointF()
    private var touchInBand = false
    /** 放大過的螢幕（豎屏時兩個螢幕可以各自放大）。 */
    private val zoomViews = mutableSetOf<ScreenView>()

    /**
     * 只有影片全螢幕時用放大鏡（App 自己放大畫面，網頁本身不縮放，影片就完全不受影響）；其他時候照常交給網頁縮放。
     * 雙屏：只有下屏。豎屏：兩個螢幕都可以，放在螢幕最上面的影片那一條不放大。
     */
    private fun canMagnify(v: ScreenView): Boolean = when {
        !pseudoFs -> false
        mode == Mode.DUAL -> !viewerOnTop && v.region == bottomRegion
        portraitSpan -> true
        else -> false
    }

    /** 豎屏影片全螢幕時，這個螢幕最上面的影片高度（虛擬顯示器座標）；放大時那一條不放大。 */
    private fun magnifyBand(v: ScreenView): Float {
        if (!portraitSpan || !pseudoFs || contentH <= 0) return 0f
        val left = Session.isPortraitBottom(v) // 下屏那一邊（pairLeft）
        val web = currentWeb() ?: return 0f
        val bottom = when {
            portraitPair -> if (isPairLeft(web) != left) return 0f else topRatio(web) * (if (left) pbH else contentH)
            left -> return 0f
            else -> topRatio() * contentH
        }
        return (bottom - v.region.top).coerceAtLeast(0f)
    }

    private fun span(ev: MotionEvent): Float {
        if (ev.pointerCount < 2) return 0f
        return kotlin.math.hypot(ev.getX(0) - ev.getX(1), ev.getY(0) - ev.getY(1))
    }

    private fun startPinch(v: ScreenView, ev: MotionEvent) {
        pinchSpan = span(ev).coerceAtLeast(1f)
        pinchFx = (ev.getX(0) + ev.getX(1)) / 2f
        pinchFy = (ev.getY(0) + ev.getY(1)) / 2f
        pinchZoom = v.zoom
        // 兩指中心底下那一點（虛擬顯示器座標）：縮放時一直留在兩指中心底下
        v.toVirtual(pinchFx, pinchFy, pinchPt)
    }

    private fun onPinch(v: ScreenView, ev: MotionEvent, root: View) {
        when (ev.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (pinchView == null) {
                    // 第一根手指已經送給網頁了：送「取消」，網頁不會把它當成點擊或捲動
                    cancelLongPress()
                    val now = SystemClock.uptimeMillis()
                    val c = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, lastTouchX, lastTouchY, 0)
                    root.dispatchTouchEvent(c)
                    c.recycle()
                    pinchView = v
                    zoomViews.add(v)
                    v.setBand(magnifyBand(v))
                }
                if (ev.pointerCount >= 2) startPinch(v, ev)
            }
            MotionEvent.ACTION_MOVE -> {
                if (ev.pointerCount < 2) return
                val z = (pinchZoom * span(ev) / pinchSpan).coerceIn(1f, ScreenView.MAX_ZOOM)
                val fx = (ev.getX(0) + ev.getX(1)) / 2f
                val fy = (ev.getY(0) + ev.getY(1)) / 2f
                // 一開始兩指中心底下的那一點，縮放／移動後還是在兩指中心底下
                v.zoomAround(z, pinchPt.x, pinchPt.y, fx, fy)
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // 放開一根手指：剩下的手指（如果還有兩根以上）重新當作起點
                if (ev.pointerCount > 2) {
                    val idx = ev.actionIndex
                    val ids = (0 until ev.pointerCount).filter { it != idx }
                    pinchSpan = kotlin.math.hypot(ev.getX(ids[0]) - ev.getX(ids[1]), ev.getY(ids[0]) - ev.getY(ids[1])).coerceAtLeast(1f)
                    pinchFx = (ev.getX(ids[0]) + ev.getX(ids[1])) / 2f
                    pinchFy = (ev.getY(ids[0]) + ev.getY(ids[1])) / 2f
                    pinchZoom = v.zoom
                    v.toVirtual(pinchFx, pinchFy, pinchPt)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pinchView = null
                touchOwner = null
                if (v.zoom < 1.05f) v.resetZoom()
            }
        }
    }

    /** 放大鏡恢復成 1 倍（離開全螢幕、開圖片檢視器、換頁時）。 */
    fun resetBottomZoom() {
        zoomViews.forEach { it.resetZoom() }
        zoomViews.clear()
    }

    private fun asFinger(ev: MotionEvent): MotionEvent {
        val n = ev.pointerCount
        val props = Array(n) { i ->
            MotionEvent.PointerProperties().also { ev.getPointerProperties(i, it); it.toolType = MotionEvent.TOOL_TYPE_FINGER }
        }
        val coords = Array(n) { i -> MotionEvent.PointerCoords().also { ev.getPointerCoords(i, it) } }
        return MotionEvent.obtain(
            ev.downTime, ev.eventTime, ev.action, n, props, coords, ev.metaState, 0,
            ev.xPrecision, ev.yPrecision, ev.deviceId, ev.edgeFlags, InputDevice.SOURCE_TOUCHSCREEN, ev.flags
        )
    }

    /** 外接滑鼠的滾輪和移動（不會走 onTouchEvent）：換算成網頁座標後當成游標位置捲動／hover。 */
    fun onScreenGeneric(v: ScreenView, ev: MotionEvent): Boolean {
        if (!ev.isFromSource(InputDevice.SOURCE_CLASS_POINTER) || webRoot == null) return false
        if (v.width == 0 || v.region.isEmpty) return false
        val action = ev.actionMasked
        // 滑鼠按鈕事件已經在 onScreenTouch 處理：吃掉，免得右鍵被系統當成「返回」
        if (action == MotionEvent.ACTION_BUTTON_PRESS || action == MotionEvent.ACTION_BUTTON_RELEASE) return true
        if (action != MotionEvent.ACTION_SCROLL && action != MotionEvent.ACTION_HOVER_MOVE &&
            action != MotionEvent.ACTION_HOVER_ENTER) return false
        if (action != MotionEvent.ACTION_SCROLL) mouseUsed(v)
        val pt = android.graphics.PointF()
        v.toVirtual(ev.x, ev.y, pt)
        cursorX = pt.x
        cursorY = pt.y
        if (cursorVisible) {
            // 系統已經畫了滑鼠游標，不用再畫手把游標
            cursorVisible = false
            Session.invalidateScreens()
        }
        if (action == MotionEvent.ACTION_SCROLL) {
            // 雙分頁：滑鼠滾輪捲游標所在那一邊的分頁
            if (portraitPair) Session.browser?.focusPairSide(left = Session.isPortraitBottom(v))
            wheel(ev.getAxisValue(MotionEvent.AXIS_HSCROLL), ev.getAxisValue(MotionEvent.AXIS_VSCROLL))
            Session.invalidateScreens()
        } else hover()
        return true
    }

    // ---------------- 游標閒置自動隱藏 ----------------

    private val cursorIdleMs = 3000L
    private var cursorUsedAt = 0L
    private val cursorIdleCheck = object : Runnable {
        override fun run() {
            // 按住 A 拖動中不藏
            if (synthActive) { main.postDelayed(this, cursorIdleMs); return }
            val left = cursorIdleMs - (SystemClock.uptimeMillis() - cursorUsedAt)
            if (left > 0) { main.postDelayed(this, left); return }
            if (cursorVisible) { cursorVisible = false; Session.invalidateScreens(); leaveVideo() }
        }
    }

    /**
     * 游標閒置藏起來時，如果它停在正在播放的影片上，讓網頁以為滑鼠離開了（見 INJECT_JS 的 __duoLeaveVideo）：
     * 滑鼠停在控制列上時 B 站、動畫瘋的播放器不會收起控制列（電腦上滑鼠停著也一樣），
     * 但手把的游標藏起來後使用者看不到它在哪，控制列應該跟著收起。游標再動時網頁照常收到滑鼠移動。
     * （送 Android 的 HOVER_EXIT 沒用：WebView 不會把它轉成網頁的 mouseleave）
     */
    private fun leaveVideo() {
        if (synthActive) return
        currentWeb()?.evaluateJavascript("window.__duoLeaveVideo&&window.__duoLeaveVideo()", null)
    }

    private fun cursorUsed() {
        cursorUsedAt = SystemClock.uptimeMillis()
        main.removeCallbacks(cursorIdleCheck)
        main.postDelayed(cursorIdleCheck, cursorIdleMs)
    }

    // 滑鼠（系統畫的指標）：3 秒沒動就把指標圖示換成「無」，一動就換回來
    // 弱參考：螢幕的 Activity 被關掉後不要被這裡留住
    private var mouseViewRef: java.lang.ref.WeakReference<ScreenView>? = null
    private val mouseIdleHide = Runnable {
        mouseViewRef?.get()?.takeIf { it.isAttachedToWindow }?.let {
            it.pointerIcon = PointerIcon.getSystemIcon(it.context, PointerIcon.TYPE_NULL)
        }
    }

    private fun mouseUsed(v: ScreenView) {
        val old = mouseViewRef?.get()
        if (old != null && old !== v) old.pointerIcon = null
        if (old !== v) mouseViewRef = java.lang.ref.WeakReference(v)
        if (v.pointerIcon != null) v.pointerIcon = null
        main.removeCallbacks(mouseIdleHide)
        main.postDelayed(mouseIdleHide, cursorIdleMs)
    }

    // ---------------- 手把游標 ----------------

    fun moveCursor(dx: Float, dy: Float) {
        var ny = cursorY + dy
        val gTop = topH.toFloat()
        val gBot = (topH + gap).toFloat()
        // 游標穿過兩螢幕之間的隱藏帶時直接跳過去
        if (mode == Mode.DUAL && gap > 0 && ny >= gTop && ny < gBot) ny = if (dy > 0) gBot else gTop - 1f
        var nx = cursorX + dx
        // 豎屏延伸到下屏：游標橫向穿過兩螢幕之間的隱藏帶時直接跳過去
        if (portraitSpan && pGap > 0) {
            val g0 = (if (pFlip) pbW else pW).toFloat()
            val g1 = g0 + pGap
            if (nx >= g0 && nx < g1) nx = if (dx > 0) g1 else g0 - 1f
        }
        cursorX = nx.coerceIn(0f, contentW - 1f)
        cursorY = ny.coerceIn(0f, contentH - 1f)
        // 放大裁切時，下屏左右被裁掉的部分看不到，游標不要跑進去
        if (mode == Mode.DUAL && cursorY >= gBot && bottomDual.width() < vw) {
            cursorX = cursorX.coerceIn(bottomDual.left, bottomDual.right - 1f)
        }
        // 雙分頁：搖桿只控制正在操作的那一邊，游標不跑到另一邊
        pairCursorRect()?.let { r ->
            cursorX = cursorX.coerceIn(r.left, r.right - 1f)
            cursorY = cursorY.coerceIn(r.top, r.bottom - 1f)
        }
        cursorVisible = true
        // 工具列蓋在游標上面：改成讓游標底下的按鈕變亮
        Session.ui?.sideBarHover(if (cursorOnSideBar()) cursorY else -1f)
    }

    /** 雙分頁時正在操作那一邊的網頁範圍（虛擬顯示器座標）；不是雙分頁時 null。 */
    private fun pairCursorRect(): RectF? {
        if (!portraitPair) return null
        return pairRect(Session.browser?.web?.let { isPairLeft(it) } == true)
    }

    /** 雙分頁時下屏（[bottom]）或上屏那個分頁的範圍。 */
    private fun pairRect(bottom: Boolean): RectF =
        if (bottom) RectF(pBotX.toFloat(), 0f, (pBotX + pbW).toFloat(), pbH.toFloat())
        else RectF(pTopX.toFloat(), 0f, (pTopX + pW).toFloat(), contentH.toFloat())

    /** 雙分頁換了操作的那一邊：游標移到那一邊的正中間。 */
    fun onPairFocusChanged() {
        val r = pairCursorRect() ?: return
        if (r.contains(cursorX, cursorY)) return
        cursorX = r.centerX(); cursorY = r.centerY()
        Session.invalidateScreens()
    }

    fun centerCursor() {
        val r = pairCursorRect()
        cursorX = r?.centerX() ?: if (portraitTop) pTopX + pW / 2f else contentW / 2f
        cursorY = r?.centerY() ?: ((if (mode == Mode.DUAL) topH else contentH) / 2f)
        cursorVisible = true
        Session.invalidateScreens()
    }

    /** 使用者最後一次真的按下（手指、手把）的時間；網頁自己要求全螢幕時用來判斷是不是使用者觸發的。 */
    @Volatile private var lastUserInputAt = 0L

    fun markUserInput() { lastUserInputAt = SystemClock.uptimeMillis() }

    /** 最近 ms 毫秒內使用者有按過（可在任何執行緒呼叫）。 */
    fun userInputWithin(ms: Long): Boolean = SystemClock.uptimeMillis() - lastUserInputAt < ms

    fun padDown() {
        if (touchOwner != null || webRoot == null) return
        if (cursorOnSideBar()) {
            Session.ui?.sideBarClick(cursorY)
            return
        }
        cursorVisible = true
        Session.invalidateScreens()
        synthActive = true
        synthDownTime = SystemClock.uptimeMillis()
        fakeWm?.dismissIfOutside(cursorX, cursorY)
        injectTouch(MotionEvent.ACTION_DOWN)
    }

    fun padMove() {
        if (synthActive) injectTouch(MotionEvent.ACTION_MOVE)
    }

    fun padUp() {
        if (!synthActive) return
        injectTouch(MotionEvent.ACTION_UP)
        synthActive = false
        if (cursorVisible) cursorUsed()
    }

    private fun injectTouch(action: Int) {
        val root = webRoot ?: return
        val now = SystemClock.uptimeMillis()
        val e = MotionEvent.obtain(synthDownTime, now, action, cursorX, cursorY, 0)
        e.source = InputDevice.SOURCE_TOUCHSCREEN
        root.dispatchTouchEvent(e)
        e.recycle()
    }

    /** 用滑鼠滾輪事件捲動，這樣游標底下的內層捲動區塊也能捲。 */
    /** [pad] = 手把的捲動（雙分頁時固定捲右邊螢幕的分頁）；false = 滑鼠滾輪（捲游標所在那一邊）。 */
    fun wheel(h: Float, v: Float, pad: Boolean = false) {
        // 雙分頁：手把捲動固定給有工具列的上屏（正常方向在右邊、用右搖桿；逆轉方向在左邊、用左搖桿），
        // 單手就能捲；另一邊用手指捲
        val pairWeb = when {
            !portraitPair -> null
            pad -> pairRight
            else -> currentWeb()
        }
        val pairBox = when {
            pairWeb == null -> null
            pad -> pairRect(false)
            else -> pairCursorRect()
        }
        val root = webRoot ?: return
        // 橫向：網頁已在最左邊時繼續往左捲 = 網頁往右移，看下屏被裁掉的左邊；
        // 已在最右邊時繼續往右捲 = 網頁往左移，看右邊。往反方向捲先移回原位
        if (hShiftEnabled && h != 0f && abs(h) >= abs(v)) {
            val step = abs(h) * 64f * dpi / 160f
            if (h > 0f && hShift > 0f) {
                setHShift((hShift - step).coerceAtLeast(0f))
                return
            }
            if (h < 0f && hShift < 0f) {
                setHShift((hShift + step).coerceAtMost(0f))
                return
            }
            val w = currentWeb()
            if (w != null && !w.canScrollHorizontally(if (h < 0f) -1 else 1)) {
                checkInnerScrollable(cursorX, cursorY)
                val inner = if (h < 0f) innerScrollableLeft else innerScrollableRight
                if (!inner) {
                    setHShift(if (h < 0f) hShift + step else hShift - step)
                    return
                }
            }
        }
        if (pushUpOn && v != 0f) {
            val step = abs(v) * 64f * dpi / 160f
            if (v > 0f && shift > 0f) {
                // 往上捲：先把上推的網頁推回原位
                setShift(shift - step)
                return
            }
            if (v < 0f && canPushPageUp(cursorY)) {
                checkInnerScrollable(cursorX, cursorY)
                if (!innerBlocksDown()) {
                    setShift(shift + step)
                    return
                }
            }
        }
        // 豎屏工具列：滾輪／手把往下捲就收起、往上捲就叫出來（v < 0 = 往下捲）
        if (portraitTop && v != 0f && !(portraitPair && (pairWeb == null || isPairLeft(pairWeb)))) Session.ui?.onPortraitScroll(-v * 64f * dpi / 160f, touching = true)
        val now = SystemClock.uptimeMillis()
        // 雙分頁：直接送給要捲的那個 WebView（游標不在那一邊時，就捲那一邊的正中間）
        var sx = cursorX
        var sy = cursorY
        if (pairWeb != null) pairBox?.let { r ->
            if (!r.contains(sx, sy)) { sx = r.centerX(); sy = r.centerY() }
            sx -= pairWeb.left + pairWeb.translationX
            sy -= pairWeb.top + pairWeb.translationY
        }
        val pp = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
        val pc = MotionEvent.PointerCoords().apply {
            x = sx; y = sy
            setAxisValue(MotionEvent.AXIS_VSCROLL, v)
            // 網頁收到的橫向捲動方向和 Android 的定義相反（正值往左捲）：h > 0 = 往右捲，所以取負
            setAxisValue(MotionEvent.AXIS_HSCROLL, -h)
        }
        val ev = MotionEvent.obtain(
            now, now, MotionEvent.ACTION_SCROLL, 1, arrayOf(pp), arrayOf(pc),
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0
        )
        if (pairWeb != null) pairWeb.dispatchGenericMotionEvent(ev) else root.dispatchGenericMotionEvent(ev)
        ev.recycle()
    }

    /** 讓網頁的 :hover 效果跟著游標。 */
    fun hover() = hoverAt(cursorX, cursorY)

    /** 在 (px, py)（虛擬顯示器座標）送一次滑鼠移動。 */
    private fun hoverAt(px: Float, py: Float) {
        val root = webRoot ?: return
        val now = SystemClock.uptimeMillis()
        val pp = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
        val pc = MotionEvent.PointerCoords().apply { x = px; y = py }
        val ev = MotionEvent.obtain(
            now, now, MotionEvent.ACTION_HOVER_MOVE, 1, arrayOf(pp), arrayOf(pc),
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0
        )
        root.dispatchGenericMotionEvent(ev)
        ev.recycle()
    }

    /** 關閉網頁開出來的下拉選單等彈出視窗。 */
    fun dismissPopup(): Boolean = fakeWm?.sendBack() == true

    // ---------------- 全螢幕影片：只放在上螢幕 ----------------

    fun showCustomView(view: View, cb: WebChromeClient.CustomViewCallback) {
        val root = webRoot ?: run { Diag.log("FS", "沒有網頁畫面可以放全螢幕，取消"); cb.onCustomViewHidden(); return }
        Diag.log("FS") { "顯示全螢幕畫面：模式=$mode 寬=$vw contentH=$contentH sideWidth=$sideWidth portraitTop=$portraitTop" }
        hideCustomView()
        val box = FrameLayout(root.context).apply { setBackgroundColor(Color.BLACK) }
        box.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(box, videoParams())
        customView = box
        customCallback = cb
        Session.ui?.onPortraitFullscreen(true)
    }

    fun hideCustomView() {
        if (customView != null) Session.ui?.onPortraitFullscreen(false)
        customView?.let { (it.parent as? ViewGroup)?.removeView(it) }
        customView = null
        customCallback = null
    }

    fun exitCustomView(): Boolean {
        val cb = customCallback ?: return false
        cb.onCustomViewHidden()
        hideCustomView()
        return true
    }
}

/** 住在虛擬顯示器上的 Presentation，裡面只有 WebView（和網頁彈出的小視窗）。 */
class WebPresentation(outer: Context, display: Display) :
    Presentation(outer, display, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen) {

    lateinit var root: FrameLayout
        private set
    /** 所有分頁的 WebView 都放這裡；彈出選單、全螢幕影片則加在 root 上，蓋在它上面。 */
    lateinit var webLayer: FrameLayout
        private set
    lateinit var fakeWm: FakeWindowManager
        private set
    private lateinit var webCtx: WebContext

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.let {
            it.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            // 網頁往右移／往上推、或檢視器只用上屏時，露出來的地方是黑邊
            it.setBackgroundDrawable(ColorDrawable(Color.BLACK))
            // 要求 120Hz（不然系統預設把一般 App 的畫面節奏壓在 60）
            it.attributes = it.attributes.apply { preferredRefreshRate = 120f }
        }
        root = FrameLayout(context)
        if (android.os.Build.VERSION.SDK_INT >= 35) root.setRequestedFrameRate(View.REQUESTED_FRAME_RATE_CATEGORY_HIGH)
        webLayer = FrameLayout(context)
        root.addView(webLayer, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val realWm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        fakeWm = FakeWindowManager(realWm, root)
        webCtx = WebContext(context, fakeWm.proxy)
        setContentView(root)
        setCancelable(false)
        root.post { root.dispatchWindowFocusChanged(true) }
    }

    fun newWebView(incognito: Boolean = false): WebView {
        val w = DuoWebView(webCtx)
        // 設定檔要在 WebView 做任何其他事之前指定
        if (incognito) Incognito.attach(w)
        w.isFocusable = true
        w.isFocusableInTouchMode = true
        w.visibility = View.GONE
        webLayer.addView(w, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        return w
    }

    // 虛擬顯示器上的視窗永遠拿不到系統焦點；騙 WebView 說有焦點，游標/焦點樣式才會正常
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) root.post { root.dispatchWindowFocusChanged(true) }
    }
}

/**
 * 選取文字時，WebView 會在自己的視窗（虛擬顯示器上）開系統的「複製 / 分享 / 全部選取」浮動選單。
 * 那是另一個系統視窗，轉送過去的觸控碰不到它（看得到、按不到）。
 * 所以改成自己接手：選單項目交給 [SelectionActionMode]，在實體螢幕上用 App 自己的按鈕列顯示。
 */
class DuoWebView(ctx: Context) : WebView(ctx) {
    override fun startActionMode(callback: android.view.ActionMode.Callback?, type: Int): android.view.ActionMode? =
        callback?.let { SelectionActionMode.start(this, it) }

    override fun startActionMode(callback: android.view.ActionMode.Callback?): android.view.ActionMode? =
        callback?.let { SelectionActionMode.start(this, it) }

    // 豎屏工具列：手指放開後網頁繼續滑（慣性捲動）也要跟著收起／叫出工具列
    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        if (Session.engine.portraitTop && Session.browser?.web === this && !Session.engine.isPairLeft(this))
            Session.ui?.onPortraitScroll((t - oldt).toFloat(), touching = false)
    }

    /** 讓網頁畫一格新畫面（放一個看不見的小方塊再拿掉）：換位置後螢幕停在舊畫面時用。 */
    fun kickFrame() {
        evaluateJavascript(
            "(function(){var d=document.createElement('div');d.style.cssText='position:fixed;left:0;top:0;width:1px;height:1px;" +
                "background:rgba(0,0,0,0.01);pointer-events:none;z-index:2147483647';(document.body||document.documentElement).appendChild(d);" +
                "requestAnimationFrame(function(){requestAnimationFrame(function(){d.remove();});});})()", null
        )
    }
}

/** 不顯示系統浮動選單的 ActionMode：選單項目改由 BrowserUi 的選取工具列顯示。 */
class SelectionActionMode private constructor(
    private val view: View,
    private val cb: android.view.ActionMode.Callback,
) : android.view.ActionMode() {
    private val menu: android.view.Menu = android.widget.PopupMenu(view.context, view).menu
    private var finished = false

    companion object {
        /** 目前顯示中的選取選單（同時只有一個）。 */
        var current: SelectionActionMode? = null
            private set

        fun start(view: View, cb: android.view.ActionMode.Callback): android.view.ActionMode? {
            current?.finish()
            val m = SelectionActionMode(view, cb)
            m.type = TYPE_FLOATING
            if (!cb.onCreateActionMode(m, m.menu)) return null
            cb.onPrepareActionMode(m, m.menu)
            current = m
            Session.ui?.showSelectionBar(m)
            return m
        }
    }

    /** 要顯示的項目（有標題、看得見、可用）。 */
    fun items(): List<android.view.MenuItem> =
        (0 until menu.size()).map { menu.getItem(it) }.filter { it.isVisible && it.isEnabled && !it.title.isNullOrBlank() }

    fun click(item: android.view.MenuItem) {
        if (!finished) cb.onActionItemClicked(this, item)
    }

    override fun finish() {
        if (finished) return
        finished = true
        if (current === this) current = null
        cb.onDestroyActionMode(this)
        Session.ui?.hideSelectionBar(this)
    }

    override fun invalidate() {
        if (finished) return
        cb.onPrepareActionMode(this, menu)
        if (current === this) Session.ui?.showSelectionBar(this)
    }

    /** 選取範圍移動了（拖曳選取的把手）：工具列跟著移過去。 */
    override fun invalidateContentRect() {
        if (!finished && current === this) Session.ui?.positionSelectionBar()
    }

    /** 選取的文字在虛擬顯示器上的範圍（工具列放在它旁邊）；拿不到時回傳 null。 */
    fun contentRect(): android.graphics.Rect? {
        val c2 = cb as? android.view.ActionMode.Callback2 ?: return null
        val r = android.graphics.Rect()
        return try {
            c2.onGetContentRect(this, view, r)
            if (r.isEmpty) return null
            // WebView 在虛擬顯示器視窗裡的位置（包含上推、左右移、側邊工具列的位移）
            val loc = IntArray(2)
            view.getLocationInWindow(loc)
            r.offset(loc[0], loc[1])
            r
        } catch (e: Exception) { null }
    }

    override fun setTitle(title: CharSequence?) {}
    override fun setTitle(resId: Int) {}
    override fun setSubtitle(subtitle: CharSequence?) {}
    override fun setSubtitle(resId: Int) {}
    override fun setCustomView(view: View?) {}
    override fun getMenu(): android.view.Menu = menu
    override fun getTitle(): CharSequence? = null
    override fun getSubtitle(): CharSequence? = null
    override fun getCustomView(): View? = null
    override fun getMenuInflater(): android.view.MenuInflater = android.view.MenuInflater(view.context)
}

/**
 * WebView 用的 Context：
 *  - PopupWindow（下拉選單、自動完成）拿到假的 WindowManager → 變成 root 裡的子 View，才點得到
 *  - Dialog 會把 WindowManager 強制轉型成 WindowManagerImpl，所以給它真的（目前操作螢幕 Activity 的）
 *    → 對話框出現在實體螢幕
 *  - 刻意不讓 Chromium 找到任何 Activity：否則 WebView 會跟著那個 Activity 的生命週期暫停，
 *    其中一個螢幕回到桌面時網頁就會凍結。JS alert/confirm/prompt 改由 Session.jsDialog 顯示。
 */
class WebContext(base: Context, private val wm: WindowManager) : ContextWrapper(base) {
    override fun getSystemService(name: String): Any? {
        if (name == Context.WINDOW_SERVICE) {
            if (calledFromDialog()) {
                Session.dialogActivity()?.let { return it.getSystemService(name) }
                return super.getSystemService(name)
            }
            return wm
        }
        return super.getSystemService(name)
    }

    private fun calledFromDialog(): Boolean =
        Throwable().stackTrace.any { it.className == "android.app.Dialog" && it.methodName == "<init>" }
}

/** 把「新增視窗」改成「加到 root 裡當子 View」的 WindowManager 代理。 */
class FakeWindowManager(private val real: WindowManager, private val root: FrameLayout) : InvocationHandler {
    val proxy: WindowManager = Proxy.newProxyInstance(
        WindowManager::class.java.classLoader, arrayOf(WindowManager::class.java), this
    ) as WindowManager

    private val views = ArrayList<View>()

    override fun invoke(p: Any, m: Method, args: Array<out Any?>?): Any? {
        when (m.name) {
            "addView" -> {
                val v = args!![0] as View
                val lp = args[1] as ViewGroup.LayoutParams
                (v.parent as? ViewGroup)?.removeView(v)
                root.addView(v, toFrame(lp))
                views.add(v)
                return null
            }
            "updateViewLayout" -> {
                val v = args!![0] as View
                if (v.parent === root) v.layoutParams = toFrame(args[1] as ViewGroup.LayoutParams)
                return null
            }
            "removeView", "removeViewImmediate" -> {
                val v = args!![0] as View
                views.remove(v)
                if (v.parent === root) root.removeView(v)
                return null
            }
            "equals" -> return p === args?.getOrNull(0)
            "hashCode" -> return System.identityHashCode(p)
            "toString" -> return "FakeWindowManager"
        }
        return try {
            if (args == null) m.invoke(real) else m.invoke(real, *args)
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
    }

    private fun toFrame(lp: ViewGroup.LayoutParams): FrameLayout.LayoutParams {
        val f = FrameLayout.LayoutParams(lp.width, lp.height)
        if (lp is WindowManager.LayoutParams) {
            f.gravity = if (lp.gravity == 0) Gravity.TOP or Gravity.START else lp.gravity
            f.leftMargin = lp.x
            f.topMargin = lp.y
        }
        return f
    }

    /**
     * 點到彈出視窗外面就關掉它（真正的視窗系統會送 ACTION_OUTSIDE，這裡要自己做）。
     * 選取文字時同時有好幾個彈出視窗（「複製」選單和兩端的拉桿），
     * 點到其中任何一個都不算外面，否則按「複製」時選取會先被取消。
     */
    fun dismissIfOutside(x: Float, y: Float) {
        if (views.isEmpty()) return
        val inside = views.any { v -> v.isShown && x >= v.left && x < v.right && y >= v.top && y < v.bottom }
        if (!inside) sendBack()
    }

    fun sendBack(): Boolean {
        val v = views.lastOrNull() ?: return false
        v.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        v.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        return true
    }
}
