package com.duo.browser

import android.app.Presentation
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout

/**
 * 專門畫兩個螢幕的執行緒：網頁畫格一到就直接在這裡畫到各螢幕的 SurfaceView，
 * 不經過 App 主執行緒（主執行緒要跑 WebView，搶來搶去時每秒只剩六七十張）。
 */
object ScreenRenderer {
    /** 畫面相關狀態（畫格、各螢幕的區域、Surface 是否可用）都用這把鎖保護。 */
    val lock = Any()
    private val thread = android.os.HandlerThread("duo-render", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    val handler = android.os.Handler(thread.looper)
    private val views = java.util.concurrent.CopyOnWriteArraySet<ScreenView>()
    @Volatile private var pending = false
    private val drawRunnable = Runnable { pending = false; drawAll() }

    fun add(v: ScreenView) { views.add(v) }
    fun remove(v: ScreenView) { views.remove(v) }

    /** 從任何執行緒要求重畫（合併成一次）。 */
    fun requestDraw() {
        if (pending) return
        pending = true
        handler.post(drawRunnable)
    }

    /** Android 13 以上：畫格直接交給系統合成器顯示（不重畫，幾乎不花時間）。 */
    val direct = Build.VERSION.SDK_INT >= 33

    /** 只能在繪圖執行緒呼叫。 */
    fun drawAll() {
        synchronized(lock) {
            if (direct && Build.VERSION.SDK_INT >= 33) {
                // 每個螢幕各自一筆交易（兩個螢幕的更新時機互不牽制）
                views.forEach { v ->
                    val t = android.view.SurfaceControl.Transaction()
                    v.stage(t)
                    t.apply()
                }
            }
            views.forEach { it.drawNow() }
        }
    }

    /** 游標畫在螢幕上方的一層一般 View（只在游標動的時候重畫）。 */
    fun invalidateCursors() {
        views.forEach { it.cursorView?.postInvalidateOnAnimation() }
    }
}

/** 一張網頁畫格：螢幕還在顯示它的期間不能還給虛擬顯示器（用參照計數）。 */
class FrameBuf(private val image: android.media.Image, val hb: android.hardware.HardwareBuffer, val bmp: android.graphics.Bitmap,
               private val onFree: () -> Unit) {
    private val refs = java.util.concurrent.atomic.AtomicInteger(1)
    fun acquire() { refs.incrementAndGet() }
    fun release() {
        if (refs.decrementAndGet() == 0) {
            try { hb.close() } catch (_: Exception) {}
            try { image.close() } catch (_: Exception) {}
            onFree()
        }
    }
}

/** 游標：疊在網頁畫面上的一層 View。 */
class CursorView(ctx: Context, private val screen: ScreenView) : View(ctx) {
    private val density = resources.displayMetrics.density
    private val cursorFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
    private val cursorStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 1.5f * density; strokeJoin = Paint.Join.ROUND
    }
    private val arrow = Path().apply {
        val s = density * 1.3f
        moveTo(0f, 0f); lineTo(0f, 17f * s); lineTo(4.5f * s, 13f * s); lineTo(7.5f * s, 20f * s)
        lineTo(10.5f * s, 18.8f * s); lineTo(7.5f * s, 12f * s); lineTo(13f * s, 12f * s); close()
    }

    override fun onDraw(canvas: Canvas) {
        val e = screen.engine ?: return
        if (!e.cursorVisible || e.frame == null) return
        val vr = RectF(); synchronized(ScreenRenderer.lock) { vr.set(screen.viewRegion) }
        if (vr.width() <= 0f || !vr.contains(e.cursorX, e.cursorY)) return
        val x = (e.cursorX - vr.left) * width / vr.width()
        val y = (e.cursorY - vr.top) * height / vr.height()
        canvas.save()
        canvas.translate(x, y)
        canvas.drawPath(arrow, cursorFill)
        canvas.drawPath(arrow, cursorStroke)
        canvas.restore()
    }
}

/**
 * 一個實體螢幕上的畫面：從虛擬顯示器的畫格中裁出自己負責的區域來畫，
 * 並把觸控座標換算回虛擬顯示器座標交給 SpanEngine。
 */
class ScreenView(ctx: Context) : android.view.SurfaceView(ctx), android.view.SurfaceHolder.Callback {
    @Volatile var engine: SpanEngine? = null
    private var surfaceOk = false
    private var surfW = 0
    private var surfH = 0

    init {
        holder.setFormat(android.graphics.PixelFormat.RGBX_8888)
        holder.addCallback(this)
    }

    override fun surfaceCreated(h: android.view.SurfaceHolder) {}

    var cursorView: CursorView? = null

    /** 直接顯示模式：疊在 SurfaceView 上、直接顯示網頁畫格的圖層。 */
    private var layer: android.view.SurfaceControl? = null
    /** SurfaceView 本身的底圖要重畫（剛建立、或在 logo／黑底之間切換）。 */
    private var baseDirty = true
    private var baseLogo = false

    override fun surfaceChanged(h: android.view.SurfaceHolder, format: Int, w: Int, hh: Int) {
        synchronized(ScreenRenderer.lock) {
            surfaceOk = true; surfW = w; surfH = hh; baseDirty = true
            if (ScreenRenderer.direct && Build.VERSION.SDK_INT >= 33 && layer == null) {
                layer = try {
                    android.view.SurfaceControl.Builder().setName("duo-web").setParent(surfaceControl)
                        .setOpaque(true).setHidden(true).build().also {
                            android.view.SurfaceControl.Transaction().setLayer(it, 1)
                                .setDataSpace(it, android.hardware.DataSpace.DATASPACE_SRGB).apply()
                        }
                } catch (e: Exception) { null }
            }
        }
        ScreenRenderer.add(this)
        ScreenRenderer.requestDraw()
    }

    override fun surfaceDestroyed(h: android.view.SurfaceHolder) {
        ScreenRenderer.remove(this)
        synchronized(ScreenRenderer.lock) {
            surfaceOk = false
            layer?.let {
                try { android.view.SurfaceControl.Transaction().reparent(it, null).apply() } catch (_: Exception) {}
                it.release()
            }
            layer = null; shown = null
            leases.forEach { it.done() }; leases.clear()
        }
    }

    override fun invalidate() {
        super.invalidate()
        ScreenRenderer.requestDraw()
        cursorView?.postInvalidateOnAnimation()
    }

    private val crop = Rect()
    private var shown: FrameBuf? = null
    @Volatile private var onScreen = false

    /** 送給系統的一張畫格；系統還回來或後面已經送了夠多張時歸還（只歸還一次）。 */
    private class Lease(val fb: FrameBuf) {
        private val once = java.util.concurrent.atomic.AtomicBoolean(false)
        fun done() { if (once.compareAndSet(false, true)) fb.release() }
    }
    private val leases = ArrayDeque<Lease>()

    override fun onWindowVisibilityChanged(v: Int) {
        super.onWindowVisibilityChanged(v)
        onScreen = v == View.VISIBLE
        ScreenRenderer.requestDraw()
    }

    /** 直接顯示模式：把目前畫格放進交易（在繪圖執行緒、持有鎖時呼叫）。 */
    fun stage(t: android.view.SurfaceControl.Transaction) {
        if (Build.VERSION.SDK_INT < 33) return
        val l = layer ?: return
        val fb = engine?.current
        val vr = viewRegion
        if (fb == null || !surfaceOk || !onScreen || vr.width() <= 0f || surfW <= 0) {
            t.setVisibility(l, false); return
        }
        // 同一張不重複送；系統換上新的一張（或丟掉沒顯示的）時會把舊的還回來。
        // 有些螢幕（RP Duo 上屏）系統不會通知歸還，所以後面已經送了 3 張的舊畫格也一併歸還，
        // 不然虛擬顯示器的緩衝區會被佔光、畫面就停住
        if (fb !== shown) {
            fb.acquire(); shown = fb
            val lease = Lease(fb)
            leases.addLast(lease)
            while (leases.size > 3) leases.removeFirst().done()
            t.setBuffer(l, fb.hb, null) { fence ->
                try { fence.await(java.time.Duration.ofMillis(500)) } catch (_: Exception) {}
                try { fence.close() } catch (_: Exception) {}
                lease.done()
            }
        }
        // 畫格放在圖層座標 (0,0)；裁出 viewRegion，再縮放、平移到螢幕上
        vr.roundOut(crop)
        val sx = surfW / vr.width()
        val sy = surfH / vr.height()
        t.setCrop(l, crop)
        t.setScale(l, sx, sy)
        t.setPosition(l, -vr.left * sx, -vr.top * sy)
        t.setVisibility(l, true)
    }

    /** 在繪圖執行緒、持有鎖時呼叫。 */
    fun drawNow() {
        if (!surfaceOk || surfW <= 0 || surfH <= 0) return
        if (layer != null) {
            // 直接顯示模式：SurfaceView 本身只當底（黑底，或還沒有畫面時的 logo）
            val logo = engine?.current == null
            if (!baseDirty && baseLogo == logo) return
            baseDirty = false; baseLogo = logo
        }
        val s = holder.surface ?: return
        if (!s.isValid) return
        val c = try { s.lockHardwareCanvas() } catch (e: Exception) { return }
        try {
            if (layer != null && !baseLogo) c.drawColor(Color.BLACK) else render(c, surfW, surfH)
        } finally {
            try { s.unlockCanvasAndPost(c) } catch (_: Exception) {}
        }
    }
    /** 這個螢幕在虛擬顯示器上對應的區域。 */
    val region = RectF()

    private val src = Rect()
    private val dst = Rect()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    /**
     * 放大鏡（影片全螢幕時下屏自己放大，網頁本身不縮放，上屏的影片就完全不受影響）：
     * zoom = 放大倍率（1 = 沒放大）；viewRegion = 實際畫在這個螢幕上的那一塊（region 裡的一部分）。
     * 畫面和觸控都用 viewRegion 換算，點擊的位置自然對得上。
     */
    var zoom = 1f
        private set
    private var panX = 0f
    private var panY = 0f
    val viewRegion = RectF()

    private fun updateView() {
        val w = region.width() / zoom
        val h = region.height() / zoom
        panX = panX.coerceIn(0f, (region.width() - w).coerceAtLeast(0f))
        panY = panY.coerceIn(0f, (region.height() - h).coerceAtLeast(0f))
        viewRegion.set(region.left + panX, region.top + panY, region.left + panX + w, region.top + panY + h)
    }

    /** 放大到 z 倍，放大視窗的左上角放在 (left, top)（虛擬顯示器座標）。 */
    fun setZoom(z: Float, left: Float, top: Float) = synchronized(ScreenRenderer.lock) {
        zoom = z.coerceIn(1f, MAX_ZOOM)
        panX = left - region.left
        panY = top - region.top
        updateView()
        invalidate()
    }

    /** 放大時平移（虛擬顯示器座標）。 */
    fun panBy(dx: Float, dy: Float): Unit = synchronized(ScreenRenderer.lock) {
        if (zoom <= 1f) return
        panX += dx; panY += dy
        updateView()
        invalidate()
    }

    fun resetZoom(): Unit = synchronized(ScreenRenderer.lock) {
        if (zoom == 1f && panX == 0f && panY == 0f) return
        zoom = 1f; panX = 0f; panY = 0f
        updateView()
        invalidate()
    }

    fun attach(e: SpanEngine, r: RectF) = synchronized(ScreenRenderer.lock) {
        engine = e
        region.set(r)
        updateView()
        invalidate()
    }

    fun detach() = synchronized(ScreenRenderer.lock) {
        engine = null
        region.setEmpty()
        zoom = 1f; panX = 0f; panY = 0f
        viewRegion.setEmpty()
        invalidate()
    }

    private fun render(canvas: Canvas, width: Int, height: Int) {
        canvas.drawColor(Color.BLACK)
        val e = engine
        val frame = e?.frame
        if (e == null || frame == null) {
            // 啟動中（網頁畫面還沒出來）：顯示品牌 logo
            drawLogo(canvas, width, height)
            return
        }
        val vr = viewRegion
        if (vr.width() > 0f && width > 0) {
            if (zoom == 1f) {
                vr.roundOut(src)
                dst.set(0, 0, width, height)
                canvas.drawBitmap(frame, src, dst, paint)
            } else {
                // 放大時用小數座標換算，平移才會平順（不會一格一格跳）
                canvas.save()
                canvas.scale(width / vr.width(), height / vr.height())
                canvas.translate(-vr.left, -vr.top)
                canvas.clipRect(vr)
                canvas.drawBitmap(frame, 0f, 0f, paint)
                canvas.restore()
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        engine?.onScreenTouch(this, event)
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean =
        engine?.onScreenGeneric(this, event) == true || super.onGenericMotionEvent(event)

    private val logoDst = RectF()

    private fun drawLogo(canvas: Canvas, width: Int, height: Int) {
        val logo = logo(context) ?: return
        val s = minOf(width, height) * 0.42f
        logoDst.set((width - s) / 2f, (height - s) / 2f, (width + s) / 2f, (height + s) / 2f)
        canvas.drawBitmap(logo, null, logoDst, paint)
    }

    companion object {
        const val MAX_ZOOM = 4f
        private var logoBmp: android.graphics.Bitmap? = null
        fun logo(ctx: Context): android.graphics.Bitmap? {
            if (logoBmp == null) logoBmp = runCatching {
                android.graphics.BitmapFactory.decodeResource(ctx.applicationContext.resources, R.drawable.cyt_logo)
            }.getOrNull()
            return logoBmp
        }
    }
}

/** 螢幕容器：底下是 ScreenView，上面是給瀏覽器 UI 用的覆蓋層。 */
class ScreenHost(ctx: Context) : FrameLayout(ctx) {
    val screen = ScreenView(ctx)
    private val cursor = CursorView(ctx, screen).also { screen.cursorView = it }
    val overlay = FrameLayout(ctx)
    /** 量到實際大小時通知（用來決定虛擬顯示器的比例）。 */
    var onSize: ((Int, Int) -> Unit)? = null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) onSize?.invoke(w, h)
    }

    init {
        setBackgroundColor(Color.BLACK)
        addView(screen, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(cursor, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(overlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }
}

/**
 * 雙屏模式時下屏用的 Presentation（用 Application context 建立，不屬於任何 Activity）。
 *
 * 為什麼雙屏時不用 Activity：RP Duo 系統只要看到 App 在下屏有 Activity，
 * 就把它的聲音當成「下屏聲音」，乘上另一組下屏音量（secondary_screen_volume_level），
 * 造成音量條和實際音量對不起來。用 Presentation 就不會被當成下屏 App。
 * 上屏回到桌面時，Session 會改用下屏的 ScreenActivity（單屏模式）。
 */
class ScreenPresentation(ctx: Context, display: Display) :
    Presentation(ctx, display, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen) {

    lateinit var host: ScreenHost
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        host = ScreenHost(context)
        val id = display.displayId
        val dpi = context.resources.displayMetrics.densityDpi
        host.onSize = { w, h -> Session.reportSize(id, w, h, dpi) }
        setContentView(host)
        setCancelable(false)
        window?.let {
            it.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            it.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    override fun onStart() {
        super.onStart()
        window?.let { hideSystemBars(it) }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        Session.inputFromPresentation = true
        if (Session.handleVolumeKey(event)) return true
        return Session.gamepad.onKey(event) || super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        Session.inputFromPresentation = true
        return Session.gamepad.onMotion(ev) || super.dispatchGenericMotionEvent(ev)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        Session.inputFromPresentation = true
        return super.dispatchTouchEvent(ev)
    }
}

fun hideSystemBars(w: Window) {
    if (Build.VERSION.SDK_INT >= 30) {
        w.setDecorFitsSystemWindows(false)
        w.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    } else {
        @Suppress("DEPRECATION")
        w.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }
    w.attributes = w.attributes.apply {
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }
}
