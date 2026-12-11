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
import kotlin.math.roundToInt

/**
 * 網頁畫格送到兩個螢幕：畫格一到就在專門的繪圖執行緒處理，不經過 App 主執行緒
 * （主執行緒要跑 WebView，搶來搶去時每秒只剩六七十張）。
 *
 * Android 13 以上：畫格直接交給系統合成器顯示（[FrameSurface]，不重畫，幾乎不花時間）。
 * 更舊的系統：照舊由 [ScreenView] 在主執行緒畫出來。
 */
object ScreenRenderer {
    /** 畫面相關狀態（畫格、各螢幕的區域、圖層）都用這把鎖保護。 */
    val lock = Any()
    private val thread = android.os.HandlerThread("duo-render", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    val handler = android.os.Handler(thread.looper)
    private val surfaces = java.util.concurrent.CopyOnWriteArraySet<FrameSurface>()
    private val views = java.util.concurrent.CopyOnWriteArraySet<ScreenView>()
    @Volatile private var pending = false
    private val drawRunnable = Runnable { pending = false; drawAll() }

    /** Android 13 以上：畫格直接交給系統合成器顯示。 */
    val direct = Build.VERSION.SDK_INT >= 33

    fun addSurface(s: FrameSurface) { surfaces.add(s) }
    fun removeSurface(s: FrameSurface) { surfaces.remove(s) }
    fun addView(v: ScreenView) { views.add(v) }
    fun removeView(v: ScreenView) { views.remove(v) }

    /** 從任何執行緒要求重畫（合併成一次）。 */
    fun requestDraw() {
        if (pending) return
        pending = true
        handler.post(drawRunnable)
    }

    /** 只能在繪圖執行緒呼叫。 */
    fun drawAll() {
        if (direct && Build.VERSION.SDK_INT >= 33) {
            synchronized(lock) {
                // 每個螢幕各自一筆交易（兩個螢幕的更新時機互不牽制）
                surfaces.forEach { s ->
                    val t = android.view.SurfaceControl.Transaction()
                    s.stage(t)
                    t.apply()
                }
            }
        }
        views.forEach { it.frameArrived() }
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

/** 游標：疊在網頁畫面上的一層 View（豎屏時跟著一起轉）。 */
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
    private val vr = RectF()

    override fun onDraw(canvas: Canvas) {
        val e = screen.engine ?: return
        if (!e.cursorVisible || e.frame == null) return
        synchronized(ScreenRenderer.lock) { vr.set(screen.viewRegion) }
        val rg = screen.region
        val b = screen.splitBand
        val x: Float
        val y: Float
        if (b > 0f && e.cursorX >= rg.left && e.cursorX < rg.right && e.cursorY >= rg.top && e.cursorY < rg.top + b) {
            // 放大時最上面不放大的那一條
            x = (e.cursorX - rg.left) * width / rg.width()
            y = screen.insetTop + (e.cursorY - rg.top) * screen.contentHeight / rg.height()
        } else {
            if (vr.width() <= 0f || !vr.contains(e.cursorX, e.cursorY)) return
            x = (e.cursorX - vr.left) * width / vr.width()
            y = screen.viewInset + (e.cursorY - vr.top) * screen.viewContentH / vr.height()
        }
        canvas.save()
        canvas.translate(x, y)
        canvas.drawPath(arrow, cursorFill)
        canvas.drawPath(arrow, cursorStroke)
        canvas.restore()
    }
}

/**
 * 直接顯示模式（Android 13 以上）：一個不跟著豎屏旋轉的 SurfaceView，底下是黑底，
 * 上面掛一個圖層，直接顯示網頁畫格；裁切、縮放、旋轉都交給系統合成器。
 * 位置與大小依照 [screen]（豎屏時它是轉過的）換算。
 */
class FrameSurface(ctx: Context, private val screen: ScreenView) : android.view.SurfaceView(ctx),
    android.view.SurfaceHolder.Callback {
    private var surfaceOk = false
    private var surfW = 0
    private var surfH = 0
    private var layer: android.view.SurfaceControl? = null
    @Volatile private var onScreen = false

    init {
        holder.setFormat(android.graphics.PixelFormat.RGBX_8888)
        holder.addCallback(this)
    }

    override fun surfaceCreated(h: android.view.SurfaceHolder) {}

    override fun surfaceChanged(h: android.view.SurfaceHolder, format: Int, w: Int, hh: Int) {
        // 底：黑色（還沒有畫面時，logo 由上面的 ScreenView 畫）
        try {
            val c = h.surface.lockHardwareCanvas()
            c.drawColor(Color.BLACK)
            h.surface.unlockCanvasAndPost(c)
        } catch (_: Exception) {}

        synchronized(ScreenRenderer.lock) {
            surfaceOk = true; surfW = w; surfH = hh
            if (Build.VERSION.SDK_INT >= 33 && layer == null) layer = newLayer("duo-web", 1)
            if (Build.VERSION.SDK_INT >= 33 && band.layer == null) band.layer = newLayer("duo-band", 2)
        }
        ScreenRenderer.addSurface(this)
        ScreenRenderer.requestDraw()
    }

    override fun surfaceDestroyed(h: android.view.SurfaceHolder) {
        ScreenRenderer.removeSurface(this)
        synchronized(ScreenRenderer.lock) {
            surfaceOk = false
            layer?.let {
                try { android.view.SurfaceControl.Transaction().reparent(it, null).apply() } catch (_: Exception) {}
                it.release()
            }
            layer = null; shown = null
            leases.forEach { it.done() }; leases.clear()
            band.layer?.let {
                try { android.view.SurfaceControl.Transaction().reparent(it, null).apply() } catch (_: Exception) {}
                it.release()
            }
            band.layer = null; band.clear()
        }
    }

    private fun newLayer(name: String, z: Int): android.view.SurfaceControl? {
        if (Build.VERSION.SDK_INT < 33) return null
        return try {
            android.view.SurfaceControl.Builder().setName(name).setParent(surfaceControl)
                .setOpaque(true).setHidden(true).build().also {
                    android.view.SurfaceControl.Transaction().setLayer(it, z)
                        .setDataSpace(it, android.hardware.DataSpace.DATASPACE_SRGB).apply()
                }
        } catch (e: Exception) { null }
    }

    /** 放大時最上面不放大的那一條（例如影片）：另一個圖層，顯示同一張畫格的那一塊。 */
    private class BandLayer {
        var layer: android.view.SurfaceControl? = null
        var shown: FrameBuf? = null
        val leases = ArrayDeque<Lease>()
        fun clear() { shown = null; leases.forEach { it.done() }; leases.clear() }
    }
    private val band = BandLayer()
    private val bandRect = RectF()

    override fun onWindowVisibilityChanged(v: Int) {
        super.onWindowVisibilityChanged(v)
        onScreen = v == View.VISIBLE
        ScreenRenderer.requestDraw()
    }

    private val crop = Rect()
    private val cropF = RectF()
    private var shown: FrameBuf? = null

    /** 送給系統的一張畫格；系統還回來或後面已經送了夠多張時歸還（只歸還一次）。 */
    private class Lease(val fb: FrameBuf) {
        private val once = java.util.concurrent.atomic.AtomicBoolean(false)
        fun done() { if (once.compareAndSet(false, true)) fb.release() }
    }
    private val leases = ArrayDeque<Lease>()

    /** 把目前畫格放進交易（在繪圖執行緒、持有鎖時呼叫）。 */
    fun stage(t: android.view.SurfaceControl.Transaction) {
        if (Build.VERSION.SDK_INT < 33) return
        val l = layer ?: return
        val fb = screen.engine?.current
        val vr = screen.viewRegion
        val cw = screen.sizeW.toFloat()
        val ch = screen.viewContentH
        val bl = band.layer
        if (fb == null || !surfaceOk || !onScreen || vr.width() <= 0f || vr.height() <= 0f || cw <= 0f || surfW <= 0) {
            t.setVisibility(l, false)
            if (bl != null) { t.setVisibility(bl, false); band.clear() }
            return
        }
        // 同一張不重複送；系統換上新的一張（或丟掉沒顯示的）時會把舊的還回來。
        // 有些螢幕（RP Duo 上屏）系統不會通知歸還，所以後面已經送了 3 張的舊畫格也一併歸還，
        // 不然虛擬顯示器的緩衝區會被佔光、畫面就停住
        if (fb !== shown) {
            shown = fb
            send(t, l, fb, leases)
        }
        place(t, l, fb, vr, screen.viewInset, cw / vr.width(), ch / vr.height())
        // 放大時最上面不放大的那一條（例如影片）：照原比例放在原本的位置
        if (bl != null) {
            val b = screen.splitBand
            val rg = screen.region
            if (b > 0f && rg.width() > 0f && rg.height() > 0f) {
                if (fb !== band.shown) { band.shown = fb; send(t, bl, fb, band.leases) }
                bandRect.set(rg.left, rg.top, rg.right, rg.top + b)
                place(t, bl, fb, bandRect, screen.insetTop, cw / rg.width(), screen.contentHeight / rg.height())
            } else {
                t.setVisibility(bl, false)
                if (band.shown != null) band.clear()
            }
        }
    }

    private fun send(t: android.view.SurfaceControl.Transaction, l: android.view.SurfaceControl, fb: FrameBuf, leases: ArrayDeque<Lease>) {
        if (Build.VERSION.SDK_INT < 33) return
        fb.acquire()
        val lease = Lease(fb)
        leases.addLast(lease)
        while (leases.size > 3) leases.removeFirst().done()
        t.setBuffer(l, fb.hb, null) { fence ->
            try { fence.await(java.time.Duration.ofMillis(500)) } catch (_: Exception) {}
            try { fence.close() } catch (_: Exception) {}
            lease.done()
        }
    }

    /** 把畫格裡 vr 那一塊放到螢幕上（從 inset 往下，x 縮放 sx、y 縮放 sy）。 */
    private fun place(t: android.view.SurfaceControl.Transaction, l: android.view.SurfaceControl, fb: FrameBuf,
                      vr: RectF, inset: Float, sx: Float, sy: Float) {
        if (Build.VERSION.SDK_INT < 33) return
        // 網頁畫面在 ScreenView 裡的位置：x 縮放 sx、y 從 inset 往下縮放 sy；
        // 豎屏時 ScreenView 轉了 ±90 度，這裡讓系統把畫格轉同樣的角度，再算出在螢幕上的位置
        val bw = fb.hb.width.toFloat()
        val bh = fb.hb.height.toFloat()
        val rot90 = android.view.SurfaceControl.BUFFER_TRANSFORM_ROTATE_90
        val rot270 = android.view.SurfaceControl.BUFFER_TRANSFORM_ROTATE_270
        when (screen.contentRot) {
            90 -> {
                t.setBufferTransform(l, rot90)
                cropF.set(bh - vr.bottom, vr.left, bh - vr.top, vr.right)
                t.setScale(l, sy, sx)
                t.setPosition(l, surfW - inset + (vr.top - bh) * sy, -vr.left * sx)
            }
            -90, 270 -> {
                t.setBufferTransform(l, rot270)
                cropF.set(vr.top, bw - vr.right, vr.bottom, bw - vr.left)
                t.setScale(l, sy, sx)
                t.setPosition(l, inset - vr.top * sy, surfH - (bw - vr.left) * sx)
            }
            else -> {
                t.setBufferTransform(l, android.view.SurfaceControl.BUFFER_TRANSFORM_IDENTITY)
                cropF.set(vr)
                t.setScale(l, sx, sy)
                t.setPosition(l, -vr.left * sx, inset - vr.top * sy)
            }
        }
        cropF.roundOut(crop)
        t.setCrop(l, crop)
        t.setVisibility(l, true)
    }
}

/**
 * 一個實體螢幕上的畫面：負責這個螢幕對應虛擬顯示器的哪一塊（region），
 * 並把觸控座標換算回虛擬顯示器座標交給 SpanEngine。
 * 直接顯示模式下網頁畫面由底下的 [FrameSurface] 顯示，這裡只畫啟動 logo；
 * 舊系統則由這裡把畫格畫出來。
 */
class ScreenView(ctx: Context) : View(ctx) {
    @Volatile var engine: SpanEngine? = null
    var cursorView: CursorView? = null
    /** 這個螢幕在虛擬顯示器上對應的區域。 */
    val region = RectF()

    /** 自己的寬高（給繪圖執行緒讀）。 */
    @Volatile var sizeW = 0
        private set
    @Volatile var sizeH = 0
        private set
    /** 豎屏時這個畫面轉了幾度（0、90、-90），由 ScreenHost 設定。 */
    @Volatile var contentRot = 0

    private val src = Rect()
    private val dst = Rect()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        sizeW = w; sizeH = h
        refresh()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ScreenRenderer.addView(this)
    }

    override fun onDetachedFromWindow() {
        ScreenRenderer.removeView(this)
        super.onDetachedFromWindow()
    }

    /** 位置／放大等改變時：重新顯示畫格，游標也跟著更新。 */
    private fun refresh() {
        invalidate()
        ScreenRenderer.requestDraw()
        cursorView?.invalidate()
    }

    @Volatile private var showingLogo = true

    /** 新畫格到了（繪圖執行緒呼叫）：舊系統要重畫；直接顯示模式只在 logo 要出現／消失時重畫。 */
    fun frameArrived() {
        if (!ScreenRenderer.direct) { postInvalidateOnAnimation(); return }
        val logo = engine?.current == null
        if (logo != showingLogo) { showingLogo = logo; postInvalidateOnAnimation() }
    }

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

    /**
     * 放大時最上面不放大的那一條（虛擬顯示器座標的高度）：豎屏影片固定在螢幕最上面時，
     * 只放大影片下面的網頁，影片維持原本的大小和位置。
     */
    @Volatile var band = 0f
        private set

    fun setBand(b: Float) = synchronized(ScreenRenderer.lock) {
        if (band == b) return@synchronized
        band = b
        updateView()
        refresh()
    }

    /** 目前分開畫的那一條（虛擬顯示器座標）；沒放大時 0，整個畫面照原比例畫。 */
    val splitBand: Float get() = if (zoom > 1f) band.coerceIn(0f, region.height() * 0.9f) else 0f
    /** 那一條在螢幕上的高度（像素）。 */
    val bandPx: Float get() = if (region.height() > 0f) splitBand * contentHeight / region.height() else 0f
    /** 放大的那一塊在螢幕上從哪裡開始、多高（沒有不放大的那一條時 = insetTop / contentHeight）。 */
    val viewInset: Float get() = insetTop + bandPx
    val viewContentH: Float get() = (sizeH - viewInset).coerceAtLeast(1f)

    private fun updateView() {
        val b = splitBand
        val rh = region.height() - b
        val w = region.width() / zoom
        val h = rh / zoom
        panX = panX.coerceIn(0f, (region.width() - w).coerceAtLeast(0f))
        panY = panY.coerceIn(0f, (rh - h).coerceAtLeast(0f))
        val top = region.top + b
        viewRegion.set(region.left + panX, top + panY, region.left + panX + w, top + panY + h)
    }

    /** 放大到 z 倍，放大視窗的左上角放在 (left, top)（虛擬顯示器座標）。 */
    fun setZoom(z: Float, left: Float, top: Float) = synchronized(ScreenRenderer.lock) {
        zoom = z.coerceIn(1f, MAX_ZOOM)
        panX = left - region.left
        panY = top - region.top - splitBand
        updateView()
        refresh()
    }

    /** 螢幕上的一點 (x, y) 對應到虛擬顯示器的哪裡（不放大的那一條照原比例換算）。 */
    fun toVirtual(x: Float, y: Float, out: android.graphics.PointF) {
        if (bandPx > 0f && y < viewInset) {
            out.set(region.left + x * region.width() / width.coerceAtLeast(1),
                region.top + (y - insetTop) * region.height() / contentHeight)
        } else {
            val vr = viewRegion
            out.set(vr.left + x * vr.width() / width.coerceAtLeast(1), vr.top + (y - viewInset) * vr.height() / viewContentH)
        }
    }

    /** 放大到 z 倍，讓虛擬顯示器上的 (px, py) 落在螢幕上的 (fx, fy)。 */
    fun zoomAround(z: Float, px: Float, py: Float, fx: Float, fy: Float) = synchronized(ScreenRenderer.lock) {
        zoom = z.coerceIn(1f, MAX_ZOOM)
        val b = splitBand
        val w = region.width() / zoom
        val h = (region.height() - b) / zoom
        val left = px - fx * w / width.coerceAtLeast(1)
        val top = py - (fy - viewInset) * h / viewContentH
        panX = left - region.left
        panY = top - region.top - b
        updateView()
        refresh()
    }

    /** 放大時平移（虛擬顯示器座標）。 */
    fun panBy(dx: Float, dy: Float): Unit = synchronized(ScreenRenderer.lock) {
        if (zoom <= 1f) return
        panX += dx; panY += dy
        updateView()
        refresh()
    }

    fun resetZoom(): Unit = synchronized(ScreenRenderer.lock) {
        if (zoom == 1f && panX == 0f && panY == 0f) return
        zoom = 1f; panX = 0f; panY = 0f
        updateView()
        refresh()
    }

    /** 豎屏時頂端讓給工具列的高度（螢幕像素）：網頁畫面畫在這條線下面。 */
    @Volatile var insetTop = 0f
        private set
    val contentHeight: Float get() = (sizeH - insetTop).coerceAtLeast(1f)

    fun attach(e: SpanEngine, r: RectF, inset: Float = 0f) = synchronized(ScreenRenderer.lock) {
        engine = e
        region.set(r)
        insetTop = inset
        updateView()
        refresh()
    }

    fun detach() = synchronized(ScreenRenderer.lock) {
        engine = null
        insetTop = 0f
        region.setEmpty()
        zoom = 1f; panX = 0f; panY = 0f
        viewRegion.setEmpty()
        refresh()
    }

    override fun onDraw(canvas: Canvas) {
        val e = engine
        val frame = e?.frame
        if (e == null || frame == null) {
            // 啟動中（網頁畫面還沒出來）：顯示品牌 logo
            canvas.drawColor(Color.BLACK)
            drawLogo(canvas)
            return
        }
        // 直接顯示模式：網頁畫面在底下的 FrameSurface，這裡保持透明
        if (ScreenRenderer.direct) return
        canvas.drawColor(Color.BLACK)
        val vr = viewRegion
        if (vr.width() > 0f && width > 0) {
            if (zoom == 1f) {
                vr.roundOut(src)
                dst.set(0, insetTop.roundToInt(), width, height)
                canvas.drawBitmap(frame, src, dst, paint)
            } else {
                // 最上面不放大的那一條（例如影片）照原比例畫
                val b = splitBand
                if (b > 0f) {
                    canvas.save()
                    canvas.translate(0f, insetTop)
                    canvas.scale(width / region.width(), contentHeight / region.height())
                    canvas.translate(-region.left, -region.top)
                    canvas.clipRect(region.left, region.top, region.right, region.top + b)
                    canvas.drawBitmap(frame, 0f, 0f, paint)
                    canvas.restore()
                }
                // 放大時用小數座標換算，平移才會平順（不會一格一格跳）
                canvas.save()
                canvas.translate(0f, viewInset)
                canvas.scale(width / vr.width(), viewContentH / vr.height())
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

    private fun drawLogo(canvas: Canvas) {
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

/** 螢幕容器：底下是網頁畫面（FrameSurface／ScreenView）和游標，上面是給瀏覽器 UI 用的覆蓋層。 */
class ScreenHost(ctx: Context) : FrameLayout(ctx) {
    val screen = ScreenView(ctx)
    /** 直接顯示模式才有：顯示網頁畫格的 SurfaceView（不跟著豎屏旋轉，旋轉交給系統合成器）。 */
    private val frameSurface: FrameSurface? = if (ScreenRenderer.direct) FrameSurface(ctx, screen) else null
    private val cursor = CursorView(ctx, screen).also { screen.cursorView = it }
    val overlay = FrameLayout(ctx)
    /** 量到實際大小時通知（用來決定虛擬顯示器的比例）。 */
    var onSize: ((Int, Int) -> Unit)? = null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) onSize?.invoke(w, h)
    }

    /**
     * 豎屏模式：0 = 不轉；90 / -90 = 網頁和介面整個轉成直的（寬高對調），畫在橫的螢幕上。
     * 觸控由 ViewGroup 依子畫面的旋轉自動換算，所以裡面的東西不用知道自己被轉過。
     */
    var contentRotation = 0
        set(v) {
            if (field == v) return
            field = v
            requestLayout()
            invalidate()
        }

    /**
     * 豎屏時：系統計算「SurfaceView 上面哪裡透明」只轉換每個畫面的左上角，轉 90 度的介面位置會算錯，
     * 工具列有幾塊被當成透明而變黑（按得到但看不到）。整塊當成不透明，交給合成器依每個像素的透明度疊上去。
     */
    override fun gatherTransparentRegion(region: android.graphics.Region?): Boolean {
        if (contentRotation == 0 || region == null) return super.gatherTransparentRegion(region)
        val loc = IntArray(2)
        getLocationInWindow(loc)
        region.op(loc[0], loc[1], loc[0] + width, loc[1] + height, android.graphics.Region.Op.DIFFERENCE)
        return true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (contentRotation == 0) { super.onMeasure(widthMeasureSpec, heightMeasureSpec); return }
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        val cw = MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
        val ch = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY)
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c === frameSurface) c.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
            else c.measure(cw, ch)
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        screen.contentRot = contentRotation
        if (contentRotation == 0) {
            for (i in 0 until childCount) getChildAt(i).rotation = 0f
            super.onLayout(changed, left, top, right, bottom)
            return
        }
        val w = right - left
        val h = bottom - top
        // 子畫面是直的（寬 = 螢幕高、高 = 螢幕寬），放在正中間再轉 90 度剛好填滿
        val l = (w - h) / 2
        val t = (h - w) / 2
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c === frameSurface) { c.rotation = 0f; c.layout(0, 0, w, h); continue }
            c.layout(l, t, l + h, t + w)
            c.pivotX = h / 2f
            c.pivotY = w / 2f
            c.rotation = contentRotation.toFloat()
        }
    }

    init {
        setBackgroundColor(Color.BLACK)
        frameSurface?.let { addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)) }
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
