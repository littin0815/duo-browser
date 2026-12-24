package com.duo.browser

/**
 * 書籤檔（HTML）：Chrome、Edge、Firefox 都用同一種格式（NETSCAPE-Bookmark-file-1），匯出的檔案能互相匯入。
 *
 * 我們的文件夾只有一層：檔案裡多層的文件夾攤平成「工作 / 專案」。
 * 瀏覽器自己的「書籤列」這類固定文件夾不算一層，裡面的書籤放在最外層。
 */
object BookmarkFile {
    /** 匯入時的檔案上限；正常的書籤檔（含網站圖示）只有幾 MB */
    const val MAX_BYTES = 20 * 1024 * 1024

    /** 一個標籤最長多少字（網站圖示直接寫在標籤裡，通常幾 KB） */
    private const val MAX_TAG = 512 * 1024

    /** 要加入的書籤（已去掉重複）和略過的數量。 */
    class Plan(val add: List<Bookmark>, val duplicates: Int)

    fun toHtml(folders: List<BookmarkFolder>, bookmarks: List<Bookmark>): String = buildString {
        append("<!DOCTYPE NETSCAPE-Bookmark-file-1>\n")
        append("<META HTTP-EQUIV=\"Content-Type\" CONTENT=\"text/html; charset=UTF-8\">\n")
        append("<TITLE>Bookmarks</TITLE>\n<H1>Bookmarks</H1>\n<DL><p>\n")
        fun items(folder: String, indent: String) = bookmarks.filter { it.folder == folder }.forEach {
            append(indent).append("<DT><A HREF=\"").append(escape(it.url)).append("\">").append(escape(it.title)).append("</A>\n")
        }
        folders.forEach { f ->
            append("    <DT><H3>").append(escape(f.name)).append("</H3>\n    <DL><p>\n")
            items(f.name, "        ")
            append("    </DL><p>\n")
        }
        items("", "    ")
        append("</DL><p>\n")
    }

    /** 任何檔案內容都可以丟進來；讀不到任何 http/https 連結就回傳空清單。 */
    fun parse(html: String): List<Bookmark> {
        // 選到壓縮檔、影片這類不是文字的檔案：不用解析
        if (html.take(2048).contains('\u0000')) return emptyList()
        val out = ArrayList<Bookmark>()
        val path = ArrayList<String>() // 目前在哪一層；空字串 = 不算一層（最外層、書籤列）
        var pending = ""               // 剛讀到的文件夾名稱，等它的 <DL> 開始
        var i = 0
        while (true) {
            i = html.indexOf('<', i)
            if (i < 0) break
            if (html.startsWith("<!--", i)) {
                i = html.indexOf("-->", i + 4).let { if (it < 0) html.length else it + 3 }
                continue
            }
            val end = tagEnd(html, i)
            if (end < 0) break
            val tag = html.substring(i + 1, end)
            i = end + 1
            when (tag.takeWhile { it.isLetterOrDigit() || it == '/' }.lowercase()) {
                "h3" -> {
                    val close = closing(html, i, "h3")
                    val name = clean(html.substring(i, close))
                    val fixed = attr(tag, "personal_toolbar_folder") ?: attr(tag, "unfiled_bookmarks_folder")
                    pending = if (fixed.equals("true", ignoreCase = true)) "" else name
                    i = close
                }
                "dl" -> { path.add(pending); pending = "" }
                "/dl" -> path.removeLastOrNull()
                "a" -> {
                    val close = closing(html, i, "a")
                    // 只收網頁：javascript:、place:、chrome: 這些在這裡打不開，也不該從檔案帶進來
                    val url = attr(tag, "href")?.let { unescape(it).trim() }
                    if (url != null && (url.startsWith("http://", true) || url.startsWith("https://", true)))
                        out.add(Bookmark(clean(html.substring(i, close)).ifEmpty { url }, url, path.filter { it.isNotEmpty() }.joinToString(" / ")))
                    i = close
                }
            }
        }
        return out
    }

    /** 已經有的網址不加（檔案裡自己重複的也只留第一個）；網址最後差一個「/」算同一個。 */
    fun plan(existing: List<Bookmark>, incoming: List<Bookmark>): Plan {
        val seen = existing.mapTo(HashSet()) { it.url.removeSuffix("/") }
        val add = incoming.filter { seen.add(it.url.removeSuffix("/")) }
        return Plan(add, incoming.size - add.size)
    }

    /** 標籤的 > 在哪裡（引號裡的 > 不算）；引號沒有在同一行成對時退回第一個 >，不要一路找到檔案結尾。 */
    private fun tagEnd(s: String, start: Int): Int {
        var quote = ' '
        for (k in start + 1 until s.length) {
            val c = s[k]
            when {
                quote != ' ' -> if (c == quote) quote = ' ' else if (c == '\n' || k - start > MAX_TAG) break
                // 只有等號後面的引號才是屬性值的開頭
                (c == '"' || c == '\'') && s[k - 1].let { it == '=' || it == ' ' } -> quote = c
                c == '>' -> return k
            }
        }
        return s.indexOf('>', start)
    }

    /** </name 的位置；沒有關閉標籤就到下一行或檔案結尾，不要把後面的書籤吃掉。 */
    private fun closing(s: String, from: Int, name: String): Int {
        val line = s.indexOf('\n', from).let { if (it < 0) s.length else it }
        val k = s.indexOf("</$name", from, ignoreCase = true)
        if (k < 0) return line
        // 名稱裡有換行是正常的；但中間又出現 <DT 就代表這個標籤沒有關
        return if (s.substring(from, k).contains("<dt", ignoreCase = true)) line else k
    }

    private fun attr(tag: String, name: String): String? {
        var from = 0
        while (true) {
            val k = tag.indexOf(name, from, ignoreCase = true)
            if (k < 0) return null
            from = k + name.length
            if (k == 0 || !tag[k - 1].isWhitespace()) continue
            var p = from
            while (p < tag.length && tag[p].isWhitespace()) p++
            if (p >= tag.length || tag[p] != '=') continue
            p++
            while (p < tag.length && tag[p].isWhitespace()) p++
            if (p >= tag.length) return ""
            val q = tag[p]
            if (q != '"' && q != '\'') return tag.substring(p).takeWhile { !it.isWhitespace() }
            val e = tag.indexOf(q, p + 1)
            return tag.substring(p + 1, if (e < 0) tag.length else e)
        }
    }

    private val TAGS = Regex("<[^>]*>")
    private val SPACES = Regex("""[\s\u0000-\u001f]+""")
    private val ENTITY = Regex("&(#[xX][0-9a-fA-F]{1,6}|#[0-9]{1,7}|amp|lt|gt|quot|apos|nbsp);")

    private fun clean(s: String) = unescape(s.replace(TAGS, "")).replace(SPACES, " ").trim().take(300)

    private fun unescape(s: String): String = if ('&' !in s) s else ENTITY.replace(s) { m ->
        when (val e = m.groupValues[1]) {
            "amp" -> "&"; "lt" -> "<"; "gt" -> ">"; "quot" -> "\""; "apos" -> "'"; "nbsp" -> " "
            else -> {
                val code = if (e[1] == 'x' || e[1] == 'X') e.substring(2).toInt(16) else e.substring(1).toInt()
                if (Character.isValidCodePoint(code)) String(Character.toChars(code)) else m.value
            }
        }
    }

    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")
}
