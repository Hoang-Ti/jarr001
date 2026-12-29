package vn.jarvis

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

data class NewsSource(val category: String, val outlet: String, val url: String, val fallbackUrl: String? = null)

data class NewsArticle(
    val category: String,
    val source: String,
    val title: String,
    val summary: String,
    val link: String,
    val pubMs: Long,
    val tokens: Set<String>
)

data class NewsCluster(
    val category: String,
    val articles: MutableList<NewsArticle>
) {
    val sources: Set<String> get() = articles.map { it.source }.toSet()
    val verifiedMulti: Boolean get() = sources.size >= 2
    val latestPubMs: Long get() = articles.maxOfOrNull { it.pubMs } ?: 0L
}

data class NewsCache(
    val updatedAtMs: Long,
    val briefingText: String,
    val totalArticles: Int,
    val verifiedClusterCount: Int,
    val failedSources: List<String>,
    val clustersJson: String
)

class NewsSyncWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        if (!JarvisNews.isAutoEnabled(applicationContext)) return Result.success()
        return if (JarvisNews.syncNow(applicationContext) != null) {
            Result.success()
        } else {
            Result.retry()
        }
    }
}

object JarvisNews {
    private const val WORK_NAME = "jarvis_news_6h_sync"
    private const val CACHE_FILE = "jarvis_news_cache.json"
    private const val SIX_HOURS_MS = 6L * 60L * 60L * 1000L
    private const val MAX_AGE_MS = 36L * 60L * 60L * 1000L
    private const val MAX_ITEMS_PER_SOURCE = 6

    @Volatile
    private var syncing = false

    val sources = listOf(
        // Thời sự Việt Nam
        NewsSource("Thời sự Việt Nam", "VnExpress", "https://vnexpress.net/rss/thoi-su.rss"),
        NewsSource("Thời sự Việt Nam", "VTV", "https://vtv.vn/rss/xa-hoi.rss"),
        NewsSource("Thời sự Việt Nam", "VTV", "https://vtv.vn/rss/chinh-tri.rss"),
        NewsSource("Thời sự Việt Nam", "Tuổi Trẻ", "https://tuoitre.vn/rss/thoi-su.rss"),
        // Thế giới
        NewsSource("Thế giới", "VnExpress", "https://vnexpress.net/rss/the-gioi.rss"),
        NewsSource("Thế giới", "Thanh Niên", "https://thanhnien.vn/rss/the-gioi.rss"),
        // Công nghệ
        NewsSource("Công nghệ", "VnExpress", "https://vnexpress.net/rss/so-hoa.rss"),
        NewsSource("Công nghệ", "Tuổi Trẻ", "https://tuoitre.vn/rss/cong-nghe.rss", "https://vtv.vn/rss/cong-nghe.rss"),
        // Khoa học
        NewsSource("Khoa học", "VnExpress", "https://vnexpress.net/rss/khoa-hoc-cong-nghe.rss", "https://vnexpress.net/rss/khoa-hoc.rss"),
        NewsSource("Khoa học", "VTV", "https://vtv.vn/rss/cong-nghe/khoa-hoc-cong-nghe.rss"),
        // Kinh tế
        NewsSource("Kinh tế", "VnExpress", "https://vnexpress.net/rss/kinh-doanh.rss"),
        NewsSource("Kinh tế", "Thanh Niên", "https://thanhnien.vn/rss/kinh-te.rss"),
        // Giáo dục
        NewsSource("Giáo dục", "Tuổi Trẻ", "https://tuoitre.vn/rss/giao-duc.rss"),
        NewsSource("Giáo dục", "VnExpress", "https://vnexpress.net/rss/giao-duc.rss"),
        // Thể thao
        NewsSource("Thể thao", "VnExpress", "https://vnexpress.net/rss/the-thao.rss"),
        NewsSource("Thể thao", "Tuổi Trẻ", "https://tuoitre.vn/rss/the-thao.rss")
    )

    private val stopWords = setOf(
        "cua", "nhung", "cac", "trong", "ngay", "cho", "voi", "duoc", "tai",
        "khi", "sau", "truoc", "mot", "hai", "nguoi", "viec", "nay", "den",
        "khong", "tren", "duoi", "nhu", "them", "nhieu", "moi", "nam", "thang",
        "hom", "tin", "bao", "anh", "video", "ve", "co", "la", "va", "hoac",
        "cac", "bi", "se", "da", "tu", "chi", "con", "hon", "nhat", "theo"
    )

    private val datePatterns = listOf(
        "EEE, dd MMM yyyy HH:mm:ss Z",
        "EEE, dd MMM yyyy HH:mm:ss z",
        "dd MMM yyyy HH:mm:ss Z",
        "yyyy-MM-dd'T'HH:mm:ssZ",
        "yyyy-MM-dd'T'HH:mm:ss'Z'"
    )

    fun isAutoEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE).getBoolean("news_auto_6h", true)

    fun setAutoEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE).edit().putBoolean("news_auto_6h", enabled).apply()
        if (enabled) schedulePeriodic(ctx) else WorkManager.getInstance(ctx).cancelUniqueWork(WORK_NAME)
    }

    fun schedulePeriodic(ctx: Context) {
        if (!isAutoEnabled(ctx)) return
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val req = PeriodicWorkRequest.Builder(NewsSyncWorker::class.java, 6, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, req)
    }

    fun isStale(ctx: Context): Boolean {
        val c = loadCache(ctx) ?: return true
        return System.currentTimeMillis() - c.updatedAtMs >= SIX_HOURS_MS
    }

    fun loadCache(ctx: Context): NewsCache? {
        return try {
            val f = File(ctx.filesDir, CACHE_FILE)
            if (!f.exists()) return null
            val o = JSONObject(f.readText(Charsets.UTF_8))
            val failed = mutableListOf<String>()
            val fa = o.optJSONArray("failedSources") ?: JSONArray()
            for (i in 0 until fa.length()) failed.add(fa.optString(i))
            NewsCache(
                updatedAtMs = o.optLong("updatedAtMs", 0L),
                briefingText = o.optString("briefingText", ""),
                totalArticles = o.optInt("totalArticles", 0),
                verifiedClusterCount = o.optInt("verifiedClusterCount", 0),
                failedSources = failed,
                clustersJson = o.optString("clustersJson", "[]")
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun saveCache(ctx: Context, cache: NewsCache) {
        val o = JSONObject()
            .put("updatedAtMs", cache.updatedAtMs)
            .put("briefingText", cache.briefingText)
            .put("totalArticles", cache.totalArticles)
            .put("verifiedClusterCount", cache.verifiedClusterCount)
            .put("failedSources", JSONArray(cache.failedSources))
            .put("clustersJson", cache.clustersJson)
        File(ctx.filesDir, CACHE_FILE).writeText(o.toString(), Charsets.UTF_8)
    }

    fun syncNow(ctx: Context): NewsCache? {
        if (syncing) return loadCache(ctx)
        syncing = true
        return try {
            val cutoff = System.currentTimeMillis() - MAX_AGE_MS
            val articles = mutableListOf<NewsArticle>()
            val failed = mutableListOf<String>()

            for (src in sources) {
                var fetched = fetchFeed(src, src.url, cutoff)
                var usedFallback = false
                if (fetched == null && src.fallbackUrl != null) {
                    fetched = fetchFeed(src, src.fallbackUrl, cutoff)
                    usedFallback = fetched != null
                }
                if (fetched == null) {
                    failed.add("${src.outlet} (${src.category})")
                } else {
                    if (usedFallback) {
                        failed.add("${src.outlet} (${src.category}, dùng kênh dự phòng)")
                    }
                    articles.addAll(fetched)
                }
            }

            if (articles.isEmpty()) return null

            val uniqueArticles = deduplicate(articles)
            val clusters = clusterAndVerify(uniqueArticles)
            val selected = selectTopClusters(clusters)
            val clustersJson = clustersToJson(selected).toString()

            val briefing = synthesizeBriefing(ctx, selected, null)
                ?: buildFallbackBriefing(selected)

            val cache = NewsCache(
                updatedAtMs = System.currentTimeMillis(),
                briefingText = briefing,
                totalArticles = uniqueArticles.size,
                verifiedClusterCount = clusters.count { it.verifiedMulti },
                failedSources = failed.distinct(),
                clustersJson = clustersJson
            )
            saveCache(ctx, cache)
            cache
        } catch (_: Exception) {
            null
        } finally {
            syncing = false
        }
    }

    fun getCategoryBriefing(ctx: Context, category: String): String {
        val cache = loadCache(ctx) ?: return "Chưa có bản tin nào trong bộ nhớ. Ngài nói cập nhật tin tức để tôi tải ngay nhé."
        val arr = try { JSONArray(cache.clustersJson) } catch (_: Exception) { JSONArray() }
        val filtered = mutableListOf<JSONObject>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            if (obj.optString("category").equals(category, true)) filtered.add(obj)
        }
        if (filtered.isEmpty()) return "Hiện chưa có tin mới cho chuyên mục $category."

        val llm = callGroqForClusters(ctx, JSONArray(filtered).toString(), category)
        if (!llm.isNullOrBlank()) return llm

        return buildString {
            append("Điểm nhanh chuyên mục $category. ")
            filtered.take(4).forEachIndexed { idx, obj ->
                val multi = obj.optBoolean("verifiedMulti", false)
                val srcNames = obj.optString("sources")
                val title = obj.optString("headline")
                if (multi) {
                    append("Tin ${idx + 1}, đã đối chiếu từ $srcNames: $title. ")
                } else {
                    append("Tin ${idx + 1}, theo $srcNames, hiện mới ghi nhận một nguồn: $title. ")
                }
            }
        }
    }

    fun formatStatus(ctx: Context): String {
        val cache = loadCache(ctx) ?: return "Chưa đồng bộ lần nào."
        val fmt = SimpleDateFormat("HH:mm dd/MM", Locale("vi", "VN"))
        val t = fmt.format(Date(cache.updatedAtMs))
        val failStr = if (cache.failedSources.isEmpty()) "Không lỗi nguồn" else "Nguồn lỗi: ${cache.failedSources.joinToString(", ")}"
        return "Cập nhật: $t | ${cache.totalArticles} bài | ${cache.verifiedClusterCount} sự kiện ≥2 nguồn | $failStr"
    }

    fun splitForTts(text: String, maxLen: Int = 1200): List<String> {
        val clean = text.replace(Regex("\\s+"), " ").trim()
        if (clean.length <= maxLen) return if (clean.isEmpty()) emptyList() else listOf(clean)
        val sentences = clean.split(Regex("(?<=[.!?])\\s+"))
        val out = mutableListOf<String>()
        val buf = StringBuilder()
        for (s in sentences) {
            if (buf.length + s.length + 1 > maxLen && buf.isNotEmpty()) {
                out.add(buf.toString().trim())
                buf.clear()
            }
            if (s.length > maxLen) {
                var i = 0
                while (i < s.length) {
                    out.add(s.substring(i, minOf(i + maxLen, s.length)))
                    i += maxLen
                }
            } else {
                if (buf.isNotEmpty()) buf.append(' ')
                buf.append(s)
            }
        }
        if (buf.isNotEmpty()) out.add(buf.toString().trim())
        return out
    }

    private fun fetchFeed(src: NewsSource, feedUrl: String, cutoffMs: Long): List<NewsArticle>? {
        return try {
            val c = URL(feedUrl).openConnection() as HttpURLConnection
            c.requestMethod = "GET"
            c.connectTimeout = 10000
            c.readTimeout = 12000
            c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (compatible; JarvisNews/1.0)")
            if (c.responseCode !in 200..299) return null
            val xml = c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            parseRss(src, xml, cutoffMs)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseRss(src: NewsSource, xml: String, cutoffMs: Long): List<NewsArticle> {
        val list = mutableListOf<NewsArticle>()
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }
        val parser = factory.newPullParser()
        parser.setInput(StringReader(xml))

        var inItem = false
        var title = ""
        var desc = ""
        var link = ""
        var pub = ""

        var ev = parser.eventType
        while (ev != XmlPullParser.END_DOCUMENT && list.size < MAX_ITEMS_PER_SOURCE) {
            when (ev) {
                XmlPullParser.START_TAG -> {
                    val tag = parser.name.lowercase(Locale.ROOT)
                    if (tag == "item") {
                        inItem = true; title = ""; desc = ""; link = ""; pub = ""
                    } else if (inItem) {
                        when (tag) {
                            "title" -> title = cleanHtml(safeNextText(parser))
                            "description" -> desc = cleanHtml(safeNextText(parser)).take(240)
                            "link" -> link = safeNextText(parser).trim()
                            "pubdate" -> pub = safeNextText(parser).trim()
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (inItem && parser.name.equals("item", true)) {
                        inItem = false
                        val pubMs = parseDateMs(pub)
                        if (title.isNotBlank() && pubMs >= cutoffMs) {
                            list.add(
                                NewsArticle(
                                    category = src.category,
                                    source = src.outlet,
                                    title = title,
                                    summary = desc,
                                    link = link,
                                    pubMs = pubMs,
                                    tokens = tokenize(title)
                                )
                            )
                        }
                    }
                }
            }
            ev = parser.next()
        }
        return list
    }

    private fun safeNextText(p: XmlPullParser): String {
        return try { p.nextText() } catch (_: Exception) { "" }
    }

    private fun cleanHtml(raw: String): String {
        return raw
            .replace(Regex("<!\\[CDATA\\[|\\]\\]>"), "")
            .replace(Regex("<[^>]+>"), " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun parseDateMs(raw: String): Long {
        if (raw.isBlank()) return System.currentTimeMillis()
        for (pat in datePatterns) {
            try {
                val sdf = SimpleDateFormat(pat, Locale.ENGLISH).apply {
                    timeZone = TimeZone.getTimeZone("Asia/Ho_Chi_Minh")
                }
                val d = sdf.parse(raw)
                if (d != null) return d.time
            } catch (_: Exception) {}
        }
        return System.currentTimeMillis()
    }

    private fun tokenize(title: String): Set<String> {
        val noAccent = Normalizer.normalize(title.lowercase(Locale("vi", "VN")), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .replace('đ', 'd')
        return noAccent.split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 3 && it !in stopWords }
            .toSet()
    }

    private fun deduplicate(list: List<NewsArticle>): List<NewsArticle> {
        val seen = mutableSetOf<String>()
        return list.filter { a ->
            val key = if (a.link.isNotBlank()) a.link else "${a.source}:${a.title.lowercase()}"
            seen.add(key)
        }
    }

    private fun clusterAndVerify(articles: List<NewsArticle>): List<NewsCluster> {
        val clusters = mutableListOf<NewsCluster>()
        val sorted = articles.sortedByDescending { it.pubMs }

        for (a in sorted) {
            var matched: NewsCluster? = null
            for (c in clusters) {
                val hit = c.articles.any { b ->
                    if (a.tokens.isEmpty() || b.tokens.isEmpty()) return@any false
                    val shared = a.tokens.intersect(b.tokens).size
                    val minSize = minOf(a.tokens.size, b.tokens.size)
                    shared >= 4 || (shared >= 3 && shared.toDouble() / minSize >= 0.45)
                }
                if (hit) {
                    matched = c
                    break
                }
            }
            if (matched != null) {
                matched.articles.add(a)
            } else {
                clusters.add(NewsCluster(a.category, mutableListOf(a)))
            }
        }
        return clusters.sortedWith(compareByDescending<NewsCluster> { it.verifiedMulti }.thenByDescending { it.latestPubMs })
    }

    private fun selectTopClusters(clusters: List<NewsCluster>): List<NewsCluster> {
        val order = listOf(
            "Thời sự Việt Nam", "Thế giới", "Công nghệ",
            "Khoa học", "Kinh tế", "Giáo dục", "Thể thao"
        )
        val out = mutableListOf<NewsCluster>()
        for (cat in order) {
            val top = clusters.filter { it.category == cat }.take(4)
            out.addAll(top)
        }
        return out
    }

    private fun clustersToJson(clusters: List<NewsCluster>): JSONArray {
        val arr = JSONArray()
        for (c in clusters) {
            val sourcesStr = c.sources.joinToString(", ")
            val snippets = JSONArray()
            c.articles.take(3).forEach { a ->
                snippets.put(
                    JSONObject()
                        .put("source", a.source)
                        .put("title", a.title)
                        .put("summary", a.summary)
                )
            }
            arr.put(
                JSONObject()
                    .put("category", c.category)
                    .put("verifiedMulti", c.verifiedMulti)
                    .put("sourceCount", c.sources.size)
                    .put("sources", sourcesStr)
                    .put("headline", c.articles.first().title)
                    .put("items", snippets)
            )
        }
        return arr
    }

    private fun synthesizeBriefing(ctx: Context, clusters: List<NewsCluster>, onlyCategory: String?): String? {
        return callGroqForClusters(ctx, clustersToJson(clusters).toString(), onlyCategory)
    }

    private fun callGroqForClusters(ctx: Context, dataJson: String, onlyCategory: String?): String? {
        val prefs = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
        val key = prefs.getString("groq", null)?.trim().orEmpty()
        if (key.isEmpty()) return null
        val model = prefs.getString("model", null)?.takeIf { it.isNotBlank() } ?: "openai/gpt-oss-120b"

        val timeStr = SimpleDateFormat("HH:mm 'ngày' dd/MM/yyyy", Locale("vi", "VN")).format(Date())
        val lengthRule = if (onlyCategory == null) {
            "Độ dài bản tin tổng hợp: từ 500 đến 750 tiếng (đọc khoảng 3 đến 5 phút), đi qua lần lượt các chuyên mục có dữ liệu."
        } else {
            "Chỉ điểm tin chuyên mục $onlyCategory, độ dài 120 đến 200 tiếng."
        }

        val sys = """
            Bạn là JARVIS, biên tập viên bản tin giọng nói cho anh Hoàng (gọi là "Ngài" hoặc "anh Hoàng").
            Thời điểm hiện tại: $timeStr.
            QUY TẮC KIỂM CHỨNG BẮT BUỘC:
            1. Chỉ dùng thông tin có trong dữ liệu JSON được cung cấp, tuyệt đối không bịa thêm.
            2. Với mục verifiedMulti = true (đã đối chiếu từ 2 nguồn độc lập trở lên): ưu tiên đưa trước và nêu rõ tên các báo xác nhận. Nếu các báo có số liệu hoặc chi tiết mâu thuẫn, phải nói rõ sự khác biệt đó.
            3. Với mục verifiedMulti = false (mới có 1 nguồn): KHÔNG khẳng định như sự thật đã xác minh. Bắt buộc dẫn nguồn thận trọng, ví dụ "Theo VnExpress, thông tin này hiện mới ghi nhận từ một nguồn...".
            4. $lengthRule
            5. Văn phong đọc thành tiếng tự nhiên, mạch lạc, không dùng markdown, không dấu sao, không gạch đầu dòng, không emoji, không đọc URL.
            6. Mở đầu ngắn gọn đúng chất JARVIS (nêu số sự kiện đã đối chiếu đa nguồn) và kết thúc ngắn gọn gợi ý hỏi sâu thêm.
        """.trimIndent()

        return try {
            val msgs = JSONArray()
                .put(JSONObject().put("role", "system").put("content", sys))
                .put(JSONObject().put("role", "user").put("content", "Dữ liệu tin tức:\n$dataJson"))
            val body = JSONObject()
                .put("model", model)
                .put("messages", msgs)
                .put("temperature", 0.3)

            val c = URL("https://api.groq.com/openai/v1/chat/completions").openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.doOutput = true
            c.connectTimeout = 15000
            c.readTimeout = 60000
            c.setRequestProperty("Authorization", "Bearer $key")
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (c.responseCode !in 200..299) return null
            val res = c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            JSONObject(res).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim()
        } catch (_: Exception) {
            null
        }
    }

    private fun buildFallbackBriefing(clusters: List<NewsCluster>): String {
        val multi = clusters.count { it.verifiedMulti }
        return buildString {
            append("Bản tin nhanh JARVIS. Tôi chưa kết nối được mô hình tóm tắt Groq nên xin đọc tiêu đề gốc. ")
            append("Hiện ghi nhận $multi sự kiện có từ hai nguồn độc lập trở lên. ")
            clusters.groupBy { it.category }.forEach { (cat, list) ->
                append("Chuyên mục $cat. ")
                list.take(3).forEach { cl ->
                    val src = cl.sources.joinToString(" và ")
                    if (cl.verifiedMulti) {
                        append("Đã đối chiếu từ $src: ${cl.articles.first().title}. ")
                    } else {
                        append("Theo $src, mới ghi nhận một nguồn: ${cl.articles.first().title}. ")
                    }
                }
            }
        }
    }
}
