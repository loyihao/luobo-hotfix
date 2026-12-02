package com.luobo.fanqie.patch

import com.luobo.fanqie.bridge.FanqieBridgeBook
import com.luobo.fanqie.bridge.FanqieBridgeBookDetail
import com.luobo.fanqie.bridge.FanqieBridgeChapter
import com.luobo.fanqie.bridge.FanqieBridgeHomeSection
import com.luobo.fanqie.bridge.FanqieHotfixConfig
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal object FanqiePatchProtocol {

    private val NON_DIGIT_REGEX = Regex("""^\d+$""")

    fun signGetOrPost(
        url: String,
        queryParams: Map<String, String>,
        body: ByteArray? = null,
        cfg: FanqieHotfixConfig,
        did: String,
        nowMs: Long,
        aidOverride: String? = null,
        userAgentOverride: String? = null
    ): FanqiePatchSigner.SignedRequest {
        val signed = FanqiePatchSigner.signPlayback(
            baseUrl = url,
            queryParams = queryParams,
            body = body,
            cfg = cfg,
            did = did,
            nowMs = nowMs,
            aidOverride = aidOverride
        )
        val ua = userAgentOverride ?: "${cfg.packageName}/${cfg.versionCode} " +
            "(Linux; U; Android ${queryParams["os_version"] ?: "14"}; zh_CN; ${queryParams["device_type"] ?: "2311DRK48C"})"
        val headers = LinkedHashMap(signed.headers).apply {
            put("User-Agent", ua)
            if (body != null) put("Content-Type", "application/json; charset=utf-8")
        }
        return signed.copy(headers = headers)
    }

    fun buildBaseQueryParams(
        cfg: FanqieHotfixConfig,
        did: String,
        iid: String,
        session: FanqiePatchDeviceRegistry.DeviceSession?,
        extra: Map<String, String> = emptyMap()
    ): LinkedHashMap<String, String> = linkedMapOf<String, String>().apply {
        put("iid", iid)
        put("device_id", did)
        put("ac", "wifi")
        put("channel", cfg.channel)
        put("aid", cfg.aid)
        put("app_name", cfg.appName)
        put("version_code", cfg.versionCode)
        put("version_name", cfg.versionName)
        put("device_platform", "android")
        put("os", "android")
        put("ssmix", "a")
        put("os_version", session?.osVersion ?: "14")
        put("device_type", session?.deviceType ?: "2311DRK48C")
        put("device_brand", session?.deviceBrand ?: "Redmi")
        put("update_version_code", cfg.versionCode)
        put("manifest_version_code", cfg.versionCode)
        put("pv_player", cfg.versionCode)
        if (session != null && session.cdid.isNotBlank()) put("cdid", session.cdid)
        if (session != null && session.openudid.isNotBlank()) put("openudid", session.openudid)
        putAll(extra)
    }

    fun parseSearchTabResponse(rawJson: String): List<FanqieBridgeBook> {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return emptyList()
        if (root.optInt("code", -1) != 0) return emptyList()
        val tabs = root.optJSONArray("search_tabs") ?: return emptyList()
        val tabOrder = ArrayList<JSONObject>(tabs.length())
        for (i in 0 until tabs.length()) {
            val t = tabs.optJSONObject(i) ?: continue
            if (t.optInt("tab_type", -1) == 3) tabOrder.add(0, t) else tabOrder.add(t)
        }
        val results = ArrayList<FanqieBridgeBook>()
        val seen = HashSet<String>()
        for (tab in tabOrder) {
            val rows = tab.optJSONArray("data") ?: continue
            if (rows.length() == 0) continue
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val showType = row.optInt("show_type", -1)
                if (showType != -1 && showType != 110 && !row.has("book_data")) continue
                val bookArr = row.optJSONArray("book_data") ?: continue
                for (j in 0 until bookArr.length()) {
                    val parsed = parseBookObject(bookArr.optJSONObject(j) ?: continue) ?: continue
                    if (seen.add(parsed.bookId)) results.add(parsed)
                }
            }
            if (results.isNotEmpty()) break
        }
        return results
    }

    fun parseBookMallTabResponse(rawJson: String): List<FanqieBridgeHomeSection> {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return emptyList()
        if (root.optInt("code", -1) != 0) return emptyList()
        val dataObj = root.optJSONObject("data") ?: return emptyList()
        val tabItems = dataObj.optJSONArray("tab_item") ?: return emptyList()
        val sections = ArrayList<FanqieBridgeHomeSection>()
        val usedTitles = HashSet<String>()

        fun collectCell(cell: JSONObject, parentTitle: String, parentShowType: Int) {
            val selfTitle = cell.optString("cell_name", "").trim()
            val showType = cell.optInt("show_type", parentShowType)
            val effectiveTitle = selfTitle.ifBlank { parentTitle }.ifBlank { "热门推荐" }
            val directBooks = parseBookArray(cell.optJSONArray("book_data"))
            val nestedCells = cell.optJSONArray("cell_data")
            val nestedBooks = ArrayList<FanqieBridgeBook>()
            if (nestedCells != null) {
                for (k in 0 until nestedCells.length()) {
                    val child = nestedCells.optJSONObject(k) ?: continue
                    val childName = child.optString("cell_name", "").trim()
                    val childHasOwnShelf = child.optJSONArray("cell_data")?.let { it.length() > 0 } == true &&
                        childName.isNotEmpty() && childName != effectiveTitle
                    if (childHasOwnShelf) {
                        collectCell(child, childName, child.optInt("show_type", showType))
                    } else {
                        nestedBooks.addAll(parseBookArray(child.optJSONArray("book_data")))
                        val gc = child.optJSONArray("cell_data")
                        if (gc != null) {
                            for (g in 0 until gc.length()) {
                                nestedBooks.addAll(parseBookArray(gc.optJSONObject(g)?.optJSONArray("book_data")))
                            }
                        }
                    }
                }
            }
            val combined = (directBooks + nestedBooks).distinctBy { it.bookId }
            if (combined.size >= 2) {
                if (effectiveTitle in usedTitles) {
                    val idx = sections.indexOfFirst { it.title == effectiveTitle }
                    if (idx >= 0) {
                        sections[idx] = sections[idx].copy(books = (sections[idx].books + combined).distinctBy { it.bookId })
                        return
                    }
                } else {
                    usedTitles.add(effectiveTitle)
                }
                val kindHint = when {
                    showType == 511 || effectiveTitle.contains("榜") || effectiveTitle.contains("排行") -> "RANK_LIST"
                    effectiveTitle.contains("猜你喜欢") || effectiveTitle.contains("精选") -> "FEATURED_COMBO"
                    else -> "COVER_GRID"
                }
                sections.add(FanqieBridgeHomeSection(title = effectiveTitle, kindHint = kindHint, books = combined))
            }
        }

        for (i in 0 until tabItems.length()) {
            val cells = tabItems.optJSONObject(i)?.optJSONArray("cell_data") ?: continue
            for (c in 0 until cells.length()) {
                val cell = cells.optJSONObject(c) ?: continue
                collectCell(cell, cell.optString("cell_name", ""), cell.optInt("show_type", 0))
            }
        }
        return sections
    }

    fun parseDetailResponse(rawJson: String, fallbackBookId: String): FanqieBridgeBook? {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        if (root.optInt("code", -1) != 0) return null
        val data = root.optJSONObject("data") ?: return null
        return parseBookObject(data.optJSONObject("book_info") ?: data, fallbackBookId)
    }

    fun parseDirectoryResponse(rawJson: String, bookId: String, detailBook: FanqieBridgeBook?): FanqieBridgeBookDetail? {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        if (root.optInt("code", -1) != 0) return null
        val data = root.optJSONObject("data") ?: return null
        val dirBookInfo = data.optJSONObject("book_info")?.let { parseBookObject(it, bookId) }
        val resolvedBook = mergeBookMeta(detailBook, dirBookInfo, bookId) ?: return null
        val chapters = ArrayList<FanqieBridgeChapter>()
        val itemDataList = data.optJSONArray("item_data_list")
        if (itemDataList != null && itemDataList.length() > 0) {
            for (i in 0 until itemDataList.length()) {
                val item = itemDataList.optJSONObject(i) ?: continue
                val itemId = extractId(item, "item_id")
                if (itemId.isEmpty()) continue
                chapters.add(
                    FanqieBridgeChapter(
                        itemId = itemId,
                        title = item.optString("title", "").trim().ifBlank { "第${i + 1}章" },
                        index = chapters.size,
                        volumeName = item.optString("volume_name", "").trim().takeIf { it.isNotEmpty() },
                        wordCount = item.optInt("chapter_word_number", 0),
                        firstPassTimeSec = item.optLong("first_pass_time", 0L)
                    )
                )
            }
        } else {
            val catalogData = data.optJSONArray("catalog_data")
            if (catalogData != null) {
                for (i in 0 until catalogData.length()) {
                    val item = catalogData.optJSONObject(i) ?: continue
                    val itemId = extractId(item, "item_id").ifEmpty { extractId(item, "catalog_id") }
                    if (itemId.isEmpty()) continue
                    val title = item.optString("catalog_title", "").trim()
                        .ifBlank { item.optString("title", "").trim() }
                        .ifBlank { "第${i + 1}章" }
                    chapters.add(FanqieBridgeChapter(itemId = itemId, title = title, index = chapters.size))
                }
            }
        }
        if (chapters.isEmpty()) return null
        return FanqieBridgeBookDetail(
            book = resolvedBook.copy(
                serialCount = resolvedBook.serialCount.takeIf { it > 0 } ?: chapters.size,
                latestChapter = resolvedBook.latestChapter.ifBlank { chapters.last().title }
            ),
            chapters = chapters
        )
    }

    private fun parseBookArray(arr: JSONArray?): List<FanqieBridgeBook> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<FanqieBridgeBook>(arr.length())
        for (i in 0 until arr.length()) parseBookObject(arr.optJSONObject(i) ?: continue)?.let(out::add)
        return out
    }

    private fun parseBookObject(obj: JSONObject, fallbackBookId: String = ""): FanqieBridgeBook? {
        val bookId = extractId(obj, "book_id").ifEmpty { fallbackBookId.trim() }
        val title = obj.optString("book_name", "").trim()
            .ifBlank { obj.optString("original_book_name", "").trim() }
            .ifBlank { obj.optString("title", "").trim() }
        if (bookId.isEmpty() || !NON_DIGIT_REGEX.matches(bookId) || title.isEmpty()) return null
        val primaryThumb = obj.optString("detail_page_thumb_url", "").trim()
        val thumb = obj.optString("thumb_url", "").trim()
        val horizThumb = obj.optString("horiz_thumb_url", "").trim()
        val coverUrl = thumb.ifBlank { primaryThumb }
        val fallbacks = listOf(primaryThumb, thumb, horizThumb).filter { it.startsWith("http") && it != coverUrl }.distinct()
        val status = when (obj.optString("creation_status", "").trim()) {
            "0" -> "已完结"; "1" -> "连载中"; "4" -> "断更"; else -> ""
        }
        val words = obj.optString("word_number", "").trim().toLongOrNull() ?: obj.optLong("word_number", 0L)
        val wordText = if (words <= 0L) "" else if (words >= 10_000L) {
            val w = words / 10_000.0
            if (w >= 100.0) "${w.toInt()}万字" else String.format(Locale.US, "%.1f万字", w).replace(".0万字", "万字")
        } else "${words}字"
        val rating = obj.optString("score", "").trim().toFloatOrNull()?.takeIf { it > 0f && it <= 10f } ?: 0f
        val category = obj.optString("category", "").trim().ifBlank { obj.optString("tags", "").substringBefore(',').trim() }
        val updateTimeSec = obj.optString("last_chapter_first_pass_time", "").toLongOrNull() ?: obj.optLong("last_chapter_update_time", 0L)
        return FanqieBridgeBook(
            bookId = bookId, title = title, author = obj.optString("author", "").trim(),
            coverUrl = coverUrl, fallbackCoverUrls = fallbacks, intro = obj.optString("abstract", "").trim(),
            category = category, status = status, wordCountText = wordText, rating = rating,
            latestChapter = obj.optString("last_chapter_title", "").trim(), updateTimeSec = updateTimeSec,
            serialCount = obj.optString("serial_count", "").trim().toIntOrNull() ?: obj.optInt("serial_count", 0)
        )
    }

    private fun mergeBookMeta(primary: FanqieBridgeBook?, secondary: FanqieBridgeBook?, bookId: String): FanqieBridgeBook? {
        val base = primary ?: secondary ?: return null
        val other = if (primary != null) secondary else null
        return if (other == null) base else FanqieBridgeBook(
            bookId = bookId.ifBlank { base.bookId },
            title = base.title.ifBlank { other.title },
            author = base.author.ifBlank { other.author },
            coverUrl = base.coverUrl.ifBlank { other.coverUrl },
            fallbackCoverUrls = (base.fallbackCoverUrls + other.fallbackCoverUrls).distinct(),
            intro = base.intro.ifBlank { other.intro },
            category = base.category.ifBlank { other.category },
            status = base.status.ifBlank { other.status },
            wordCountText = base.wordCountText.ifBlank { other.wordCountText },
            rating = if (base.rating > 0f) base.rating else other.rating,
            latestChapter = base.latestChapter.ifBlank { other.latestChapter },
            updateTimeSec = maxOf(base.updateTimeSec, other.updateTimeSec),
            serialCount = maxOf(base.serialCount, other.serialCount)
        )
    }

    private fun extractId(obj: JSONObject, key: String): String {
        val s = obj.optString(key, "").trim()
        if (s.isNotEmpty() && s != "0" && NON_DIGIT_REGEX.matches(s)) return s
        val l = obj.optLong(key, 0L)
        return if (l > 0L) l.toString() else ""
    }
}
