package com.duo.browser

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * 豎屏時的返回手勢：左螢幕從左邊緣往右滑、右螢幕從右邊緣往左滑 → 返回上一頁。
 * 系統的返回手勢在轉過的畫面上用不到：轉直後畫面的左右邊緣是實體螢幕的上下邊緣，
 * 其中一邊是系統「回桌面」的上滑區（擋不掉），所以只用兩個螢幕外側的邊緣。
 * 只看 ScreenView 自己的座標（已經是轉直後的方向），拖動時顯示一個跟著手指出來的返回箭頭。
 */
class PortraitBack {
    private var view: ScreenView? = null
    private var arrow: Arrow? = null
    private var startX = 0f
    private var startY = 0f
    private var armed = false
    private var fromRight = false
    /** 從邊緣按下、還沒確定是不是返回手勢（這段時間觸控照常交給網頁）。 */
    private var candidate: ScreenView? = null

    /**
     * edges：按下時這個螢幕可以用的邊緣（[LEFT]／[RIGHT]，只在 ACTION_DOWN 看）。
     * 回傳 [PASS] = 交給網頁；[CONSUME] = 返回手勢用掉了；[TAKE_OVER] = 剛確定是返回手勢，網頁那邊要送取消。
     * 從邊緣按下時先照常交給網頁（點邊緣上的按鈕要按得到），往內滑超過一小段才接手。
     */
    fun onTouch(v: ScreenView, ev: MotionEvent, edges: Int): Int {
        val d = v.resources.displayMetrics.density
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancel()
                val left = edges and LEFT != 0 && ev.x <= EDGE_DP * d
                val right = edges and RIGHT != 0 && ev.x >= v.width - EDGE_DP * d
                if (!left && !right) return PASS
                candidate = v; startX = ev.x; startY = ev.y; armed = false; fromRight = !left
                return PASS
            }
            MotionEvent.ACTION_MOVE -> {
                if (candidate === v && view == null) {
                    val dx = if (fromRight) startX - ev.x else ev.x - startX
                    val dy = abs(ev.y - startY)
                    val slop = SLOP_DP * d
                    if (dx > slop && dx > dy * 1.2f) {
                        candidate = null
                        view = v
                        (v.parent as? ScreenHost)?.let { host ->
                            val a = Arrow(v.context) // 兩邊都是朝左的返回箭頭
                            val size = (ARROW_DP * d).toInt()
                            host.overlay.addView(a, FrameLayout.LayoutParams(size, size))
                            a.translationX = if (fromRight) v.width.toFloat() else -size.toFloat()
                            a.translationY = ev.y - size / 2f
                            arrow = a
                        }
                        return TAKE_OVER
                    }
                    if (dy > slop || dx < -slop) candidate = null // 往上下或往外：不是返回手勢
                    return PASS
                }
                if (view !== v) return PASS
                val a = arrow ?: return CONSUME
                val dx = (if (fromRight) startX - ev.x else ev.x - startX).coerceAtLeast(0f)
                val p = (dx / (TRIGGER_DP * d)).coerceIn(0f, 1f)
                // 往內拉越多箭頭越出來，超過觸發距離後變成實心
                val out = (a.width + 8 * d) * p
                a.translationX = if (fromRight) v.width - out else -a.width + out
                a.translationY = ev.y - a.height / 2f
                val now = p >= 1f && abs(ev.y - startY) < dx * 1.5f
                if (now != armed) {
                    armed = now
                    if (now) a.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                }
                a.progress = p; a.armed = armed
                a.invalidate()
                return CONSUME
            }
            MotionEvent.ACTION_UP -> {
                if (view !== v) { if (candidate === v) candidate = null; return PASS }
                val go = armed
                cancel()
                // 雙分頁：返回手勢給那個螢幕的分頁（逆轉方向時左螢幕是上屏）
                if (go && Session.engine.portraitPair) Session.browser?.focusPairSide(left = Session.isPortraitBottom(v))
                if (go) Session.onBackAction()
                return CONSUME
            }
            MotionEvent.ACTION_CANCEL -> {
                if (view !== v) { if (candidate === v) candidate = null; return PASS }
                cancel(); return CONSUME
            }
            else -> {
                if (view === v) return CONSUME
                if (candidate === v) candidate = null // 第二根手指：縮放，不是返回手勢
                return PASS
            }
        }
    }

    /**
     * 擋掉 Android 系統在左螢幕左邊緣的返回手勢（兩個同時觸發會返回兩次），只用 App 自己的。
     * 系統規定每個邊緣最多只能擋 200dp 高：擋住螢幕中間那一段（最常用的位置）。
     * [on] = false 時恢復系統手勢（不是豎屏左螢幕時）。
     */
    fun excludeSystemBack(v: ScreenView, on: Boolean) {
        if (android.os.Build.VERSION.SDK_INT < 29) return
        if (!on || v.width == 0 || v.height == 0) { v.systemGestureExclusionRects = emptyList(); return }
        val d = v.resources.displayMetrics.density
        val w = (EDGE_DP * 2 * d).toInt()
        val h = minOf(v.height, (200 * d).toInt())
        val top = (v.height - h) / 2
        v.systemGestureExclusionRects = listOf(android.graphics.Rect(0, top, w, top + h))
    }

    fun cancel() {
        arrow?.let { (it.parent as? FrameLayout)?.removeView(it) }
        arrow = null; view = null; armed = false; candidate = null
    }

    private class Arrow(ctx: Context) : View(ctx) {
        var progress = 0f
        var armed = false
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()

        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            bg.color = if (armed) T.ACCENT else T.withAlpha(T.BG, 0xEE)
            c.drawCircle(w / 2, h / 2, w / 2, bg)
            fg.color = if (armed) T.ON_ACCENT else T.TEXT
            fg.strokeWidth = w * 0.09f
            path.reset()
            path.moveTo(w * 0.56f, h * 0.32f)
            path.lineTo(w * 0.40f, h * 0.5f)
            path.lineTo(w * 0.56f, h * 0.68f)
            fg.alpha = (255 * (0.4f + 0.6f * progress)).toInt()
            c.drawPath(path, fg)
        }
    }

    companion object {
        /** 從左邊緣多寬的範圍開始滑才算。 */
        const val EDGE_DP = 24
        const val TRIGGER_DP = 72
        const val ARROW_DP = 44
        const val LEFT = 1
        const val RIGHT = 2
        /** 往內滑多遠才確定是返回手勢（之前照常交給網頁）。 */
        const val SLOP_DP = 12
        const val PASS = 0
        const val CONSUME = 1
        const val TAKE_OVER = 2
    }
}
