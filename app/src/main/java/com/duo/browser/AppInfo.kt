package com.duo.browser

/**
 * 發行相關的設定，集中在這裡。在 itch.io 建好頁面、申請好客服信箱後填進來再重新建置。
 * 留空的項目在「關於」頁不會顯示；UPDATE_REPO 留空時不會檢查更新。
 */
object AppInfo {
    /** itch.io 商品頁網址，例如 "https://cyt.itch.io/duo-browser" */
    const val ITCH_URL = "https://cytworkshop.itch.io/duo-browser"

    /** 原始碼（GitHub，GPL-3.0） */
    const val SOURCE_URL = "https://github.com/littin0815/duo-browser"

    /** 客服信箱 */
    const val SUPPORT_EMAIL = "heaps.writers_9@icloud.com"

    /**
     * 檢查更新用的 GitHub 倉庫（讀最新的 Release）。留空就不檢查更新。
     * 2.1.0 以前的版本是向 itch.io 查（butler push … --userversion），所以 itch.io 也要繼續用 butler 上傳。
     */
    const val UPDATE_REPO = "littin0815/duo-browser"
}
