package com.duo.browser

import android.app.Activity
import android.os.Bundle

/**
 * 看不見的過場畫面：在下屏開啟後馬上關掉。
 *
 * 開著的那一下，下屏會變成系統的焦點螢幕；關掉後焦點落到最上層的下屏 Presentation，
 * 它就成為下屏的「輸入法目標」，上屏點輸入框時鍵盤才叫得出來（見 Session.claimBottomIme）。
 */
class ImeFocusActivity : Activity() {
    override fun onResume() {
        super.onResume()
        window.decorView.postDelayed({ if (!isFinishing) finishAndRemoveTask() }, 120)
    }

    override fun onDestroy() {
        super.onDestroy()
        Session.afterImeFocus()
    }
}
