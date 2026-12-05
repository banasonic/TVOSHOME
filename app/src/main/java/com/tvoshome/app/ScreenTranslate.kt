package com.tvoshome.app

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.ArrayDeque
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors

/** A translation and the language it was translated from ("" = unknown). */
class TrResult(val ar: String, val src: String)

/**
 * Free translation to Arabic from several public services (no keys). The fastest healthy one is asked first; if it
 * is slow, the next one is asked at the same time; a service that fails is skipped for a while, so a blocked source
 * does not stop the translation.
 */
object Translator {
    private val cache = object : LinkedHashMap<String, TrResult>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TrResult>?): Boolean = size > 150
    }
    @Volatile var lastDetected = ""
    private const val UA = "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
    private val pool: ExecutorService = Executors.newCachedThreadPool { r ->
        val t = Thread(r, "tr-net")
        t.isDaemon = true
        t
    }

    fun arabicRatio(t: String): Float {
        var ar = 0
        var all = 0
        for (ch in t) if (ch.isLetter()) { all++; if (ch.code in 0x0600..0x06FF) ar++ }
        return if (all == 0) 0f else ar.toFloat() / all
    }

    private fun enc(t: String): String = URLEncoder.encode(t, "UTF-8")

    /** HTTP that keeps the connection open for reuse (a new TLS handshake costs hundreds of ms). Throws on any failure. */
    private fun http(url: String, method: String = "GET", body: String? = null, headers: Map<String, String> = emptyMap()): String {
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 4000
        c.readTimeout = 6000
        c.requestMethod = method
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Connection", "keep-alive")
        for ((k, v) in headers) c.setRequestProperty(k, v)
        if (body != null) {
            c.doOutput = true
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = c.responseCode
        if (code !in 200..299) {
            try { c.errorStream?.close() } catch (e: Exception) { }
            throw java.io.IOException("http " + code)
        }
        return c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    // ------------------------------------------------------------------ the services

    private fun google(text: String, sl: String?): TrResult? {
        val arr = JSONArray(http("https://translate.googleapis.com/translate_a/single?client=gtx&sl=" + (sl ?: "auto") + "&tl=ar&dt=t&q=" + enc(text)))
        val segs = arr.getJSONArray(0)
        val sb = StringBuilder()
        for (i in 0 until segs.length()) {
            val sg = segs.optJSONArray(i) ?: continue
            sb.append(sg.optString(0, ""))
        }
        val src = arr.optString(2, sl ?: "")
        return TrResult(if (src == "ar") "" else sb.toString().trim(), src)
    }

    private fun google2(text: String, sl: String?): TrResult? {
        val a = JSONArray(http("https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=" + (sl ?: "auto") + "&tl=ar&q=" + enc(text)))
        val e0 = a.opt(0)
        var t = ""
        var src = sl ?: ""
        if (e0 is JSONArray) { t = e0.optString(0, ""); if (e0.optString(1, "").isNotEmpty()) src = e0.optString(1, "") } else if (e0 is String) t = e0
        if (t.isEmpty()) return null
        return TrResult(if (src == "ar") "" else t.trim(), src)
    }

    private var msToken = ""
    private var msTokenAt = 0L

    private fun microsoft(text: String, sl: String?): TrResult? {
        val now = SystemClock.elapsedRealtime()
        if (msToken.isEmpty() || now - msTokenAt > 8 * 60_000L) {
            val t = http("https://edge.microsoft.com/translate/auth").trim()
            if (t.isEmpty()) throw java.io.IOException("no token")
            msToken = t
            msTokenAt = now
        }
        val from = if (sl != null && sl != "sr") "&from=" + sl else ""
        val body = JSONArray().put(JSONObject().put("Text", text)).toString()
        val resp = try {
            http("https://api-edge.cognitive.microsofttranslator.com/translate?api-version=3.0&to=ar" + from, "POST", body,
                mapOf("Authorization" to "Bearer " + msToken, "Content-Type" to "application/json"))
        } catch (e: java.io.IOException) {
            if (e.message == "http 401") msToken = ""
            throw e
        }
        val o = JSONArray(resp).getJSONObject(0)
        val tr = o.getJSONArray("translations").getJSONObject(0).getString("text")
        val det = o.optJSONObject("detectedLanguage")?.optString("language", "") ?: ""
        val src = if (det.isNotEmpty()) det else (sl ?: "")
        return TrResult(if (src == "ar") "" else tr.trim(), src)
    }

    private fun lingva(host: String, text: String, sl: String?): TrResult? {
        val o = JSONObject(http("https://" + host + "/api/v1/" + (sl ?: "auto") + "/ar/" + enc(text).replace("+", "%20")))
        val tr = o.optString("translation", "")
        if (tr.isEmpty()) return null
        val det = o.optJSONObject("info")?.optString("detectedSource", "") ?: ""
        val src = if (det.isNotEmpty()) det else (sl ?: "")
        return TrResult(if (src == "ar") "" else tr.trim(), src)
    }

    private fun mymemory(text: String, sl: String?): TrResult? {
        if (text.length > 450) throw java.io.IOException("too long")
        val o = JSONObject(http("https://api.mymemory.translated.net/get?q=" + enc(text) + "&langpair=" + (sl ?: "autodetect") + "%7Car"))
        val st = "" + o.opt("responseStatus")
        if (st != "200") throw java.io.IOException("status " + st)
        val tr = o.getJSONObject("responseData").optString("translatedText", "")
        if (tr.isEmpty()) return null
        return TrResult(tr.trim(), sl ?: "")
    }

    // ------------------------------------------------------------------ choosing / racing the services

    private class Provider(val name: String, startMs: Double, val needsSl: Boolean, val run: (String, String?) -> TrResult?) {
        @Volatile var failUntil = 0L
        @Volatile var fails = 0
        @Volatile var ema = startMs
        @Volatile var ok = 0
        @Volatile var bad = 0
        @Volatile var err = ""
    }

    private fun unescape(h: String): String =
        h.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")

    private val RESULT = Regex("class=\"result-container\">(.*?)</div>", RegexOption.DOT_MATCHES_ALL)

    private fun googleMobile(text: String, sl: String?): TrResult? {
        val s = sl ?: throw java.io.IOException("needs source")
        val html = http("https://translate.google.com/m?sl=" + s + "&tl=ar&hl=ar&q=" + enc(text))
        val m = RESULT.find(html) ?: throw java.io.IOException("no result")
        val tr = unescape(m.groupValues[1]).trim()
        if (tr.isEmpty()) return null
        return TrResult(tr, s)
    }

    private val yaUcid = java.util.UUID.randomUUID().toString().replace("-", "")

    private fun yandex(text: String, sl: String?): TrResult? {
        val s = sl ?: throw java.io.IOException("needs source")
        val o = JSONObject(http("https://translate.yandex.net/api/v1/tr.json/translate?id=" + yaUcid + "-0-0&srv=android&lang=" + s + "-ar&text=" + enc(text)))
        val arr = o.optJSONArray("text") ?: return null
        if (arr.length() == 0) return null
        val tr = arr.optString(0, "")
        if (tr.isEmpty()) return null
        return TrResult(tr.trim(), s)
    }

    private fun libre(host: String, text: String, sl: String?): TrResult? {
        val body = JSONObject().put("q", text).put("source", sl ?: "auto").put("target", "ar").put("format", "text").toString()
        val o = JSONObject(http("https://" + host + "/translate", "POST", body, mapOf("Content-Type" to "application/json")))
        val tr = o.optString("translatedText", "")
        if (tr.isEmpty()) return null
        val det = o.optJSONObject("detectedLanguage")?.optString("language", "") ?: ""
        return TrResult(tr.trim(), if (det.isNotEmpty()) det else (sl ?: ""))
    }

    private fun simply(host: String, text: String, sl: String?): TrResult? {
        val o = JSONObject(http("https://" + host + "/api/translate/?engine=google&from=" + (sl ?: "auto") + "&to=ar&text=" + enc(text)))
        var tr = o.optString("translated_text", "")
        if (tr.isEmpty()) tr = o.optString("translated-text", "")
        if (tr.isEmpty()) return null
        val det = o.optString("source_language", "")
        return TrResult(tr.trim(), if (det.isNotEmpty()) det else (sl ?: ""))
    }

    private val providers = listOf(
        Provider("google", 500.0, false) { t, s -> google(t, s) },
        Provider("microsoft", 650.0, false) { t, s -> microsoft(t, s) },
        Provider("google2", 750.0, false) { t, s -> google2(t, s) },
        Provider("yandex", 800.0, true) { t, s -> yandex(t, s) },
        Provider("google-mobile", 900.0, true) { t, s -> googleMobile(t, s) },
        Provider("lingva", 950.0, false) { t, s -> lingva("lingva.ml", t, s) },
        Provider("lingva2", 1000.0, false) { t, s -> lingva("lingva.garudalinux.org", t, s) },
        Provider("lingva3", 1050.0, false) { t, s -> lingva("translate.plausibility.cloud", t, s) },
        Provider("simply", 1100.0, false) { t, s -> simply("simplytranslate.org", t, s) },
        Provider("libre", 1200.0, false) { t, s -> libre("translate.argosopentech.com", t, s) },
        Provider("libre2", 1300.0, false) { t, s -> libre("translate.terraprint.co", t, s) },
        Provider("mymemory", 1400.0, false) { t, s -> mymemory(t, s) }
    )

    private fun runProvider(p: Provider, text: String, sl: String?): TrResult? {
        val t0 = SystemClock.elapsedRealtime()
        return try {
            val r = p.run(text, sl)
            if (r == null || (r.ar.isEmpty() && r.src != "ar")) throw java.io.IOException("empty answer")
            p.ema = p.ema * 0.7 + (SystemClock.elapsedRealtime() - t0) * 0.3
            p.fails = 0
            p.failUntil = 0L
            p.ok++
            p.err = ""
            r
        } catch (e: Exception) {
            p.bad++
            p.fails = minOf(p.fails + 1, 6)
            p.err = e.message ?: e.javaClass.simpleName
            p.failUntil = SystemClock.elapsedRealtime() + minOf(120_000L, 8_000L shl p.fails)
            null
        }
    }

    private fun candidates(sl: String?): List<Provider> {
        val now = SystemClock.elapsedRealtime()
        val usable = providers.filter { sl != null || !it.needsSl }
        val healthy = usable.filter { it.failUntil <= now }.sortedBy { it.ema }
        val cooling = usable.filter { it.failUntil > now }.sortedBy { it.failUntil }
        return (healthy + cooling).take(6)
    }

    /**
     * Arabic text and the detected language; null when every service failed. [sl] = source language when it is
     * known, null = the service detects it.
     */
    fun translate(text: String, sl: String?): TrResult? {
        synchronized(cache) { val c = cache[text]; if (c != null) return c }
        if (arabicRatio(text) > 0.6f) return TrResult("", "ar")
        val cands = candidates(sl)
        if (cands.isEmpty()) return null
        val cs = ExecutorCompletionService<TrResult?>(pool)
        var idx = 0
        var started = 0
        var done = 0
        val deadline = SystemClock.elapsedRealtime() + 9000L
        fun startNext(): Boolean {
            if (idx >= cands.size) return false
            val p = cands[idx++]
            started++
            cs.submit(Callable<TrResult?> { runProvider(p, text, sl) })
            return true
        }
        startNext()
        while (done < started) {
            val remain = deadline - SystemClock.elapsedRealtime()
            if (remain <= 0L) break
            // slow? ask the next service too and use whichever answers first
            val hedge = if (idx < cands.size) minOf(remain, maxOf(500L, minOf(1100L, (cands[0].ema * 1.3).toLong()))) else remain
            val f = cs.poll(hedge, TimeUnit.MILLISECONDS)
            if (f == null) {
                startNext()
                continue
            }
            done++
            val r = try { f.get() } catch (e: Exception) { null }
            if (r != null) {
                lastDetected = r.src
                synchronized(cache) { cache[text] = r }
                return r
            }
            startNext()
        }
        return null
    }

    /** Compatibility: Arabic text, "" if already Arabic, null on failure. */
    fun toArabic(text: String, sl: String? = null): String? = translate(text, sl)?.ar

    /** Keeps the fastest service's connection warm. */
    fun ping() {
        val p = candidates("en").firstOrNull() ?: return
        runProvider(p, "ok", "en")
    }

    fun status(): String = providers.joinToString("; ") {
        val now = SystemClock.elapsedRealtime()
        it.name + " ok=" + it.ok + " bad=" + it.bad + " " + it.ema.toInt() + "ms" +
            (if (it.failUntil > now) " PAUSED " + ((it.failUntil - now) / 1000) + "s (" + it.err + ")" else "")
    }

    /** One live test per service (in parallel). */
    fun selfTest(): String {
        val tasks = providers.map { p -> Callable<String> {
            val t0 = SystemClock.elapsedRealtime()
            try {
                val r = p.run("Hello, how are you today?", "en")
                p.name + " " + (SystemClock.elapsedRealtime() - t0) + "ms " + (if (r != null && r.ar.isNotEmpty()) "OK" else "empty")
            } catch (e: Exception) {
                p.name + " FAIL " + (e.message ?: e.javaClass.simpleName)
            }
        } }
        return try {
            pool.invokeAll(tasks, 9, TimeUnit.SECONDS).joinToString(" , ") { f -> try { f.get() } catch (e: Exception) { "timeout" } }
        } catch (e: Exception) { "error" }
    }
}

/** Reads the text of real text elements that overlap a screen region (cheap: prunes everything else). */
object RegionText {
    fun read(svc: AccessibilityService, region: Rect): String {
        val items = ArrayList<TextHit>()
        var count = 0
        val ra = region.width().toLong() * region.height()
        for (root in FreqScan.roots(svc)) {
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.add(root)
            while (!stack.isEmpty()) {
                val n = stack.removeLast()
                if (count >= 1200) { FreqScan.free(n); continue }
                count++
                val b = Rect()
                n.getBoundsInScreen(b)
                val has = b.width() > 0 && b.height() > 0
                if (has && !Rect.intersects(b, region)) { FreqScan.free(n); continue }
                val t = n.text ?: n.contentDescription
                val shown = try { n.isVisibleToUser } catch (e: Exception) { true }       // hidden / faded-out elements keep their text
                if (t != null && t.length >= 2 && has && shown) {
                    val ir = Rect(b)
                    if (ir.intersect(region)) {
                        val ia = ir.width().toLong() * ir.height()
                        val na = b.width().toLong() * b.height()
                        // the element must be (at least half) inside the box: a big container only partly inside would drag in text from outside
                        if (na > 0 && ia * 2 >= na && ra > 0) items.add(TextHit(t.toString().trim(), b))
                    }
                }
                for (i in 0 until n.childCount) {
                    val c = n.getChild(i)
                    if (c != null) stack.add(c)
                }
                FreqScan.free(n)
            }
        }
        if (items.isEmpty()) return ""
        items.sortWith(compareBy({ it.r.top / 8 }, { it.r.left }))
        val seen = HashSet<String>()
        val sb = StringBuilder()
        for (it in items) {
            if (it.t.isEmpty() || !seen.add(it.t)) continue
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(it.t)
            if (sb.length > 600) break
        }
        return sb.toString()
    }
}

class MovieData(val poster: Bitmap?, val titleAr: String, val meta: String, val synopsisAr: String)

/** Recognises a film title (iTunes Search, free, no key) and builds the Arabic info card data. */
object MovieLookup {
    private val GENRES = arrayOf(
        "sci-fi" to "خيال علمي", "science fiction" to "خيال علمي", "action" to "أكشن", "adventure" to "مغامرة",
        "animation" to "رسوم متحركة", "anime" to "أنمي", "comedy" to "كوميديا", "crime" to "جريمة",
        "documentary" to "وثائقي", "drama" to "دراما", "family" to "عائلي", "kids" to "أطفال", "fantasy" to "فانتازيا",
        "horror" to "رعب", "mystery" to "غموض", "romance" to "رومانسي", "thriller" to "إثارة", "suspense" to "إثارة",
        "war" to "حرب", "western" to "ويسترن", "music" to "موسيقى", "sport" to "رياضة", "biography" to "سيرة ذاتية"
    )

    fun looksLikeTitle(t: String): Boolean {
        if (t.contains('\n') || t.length < 4 || t.length > 45) return false
        val last = t.last()
        if (last in ".,!?…:;") return false
        for (ch in t) if (ch.code > 0x24F && ch != '’' && ch != '–') return false   // Latin script only
        val words = t.split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty() || words.size > 6) return false
        if (words.size == 1) return t.length >= 6 && t[0].isUpperCase()
        var big = 0
        var up = 0
        for (w in words) if (w.length > 3) { big++; if (w[0].isUpperCase()) up++ }
        return big == 0 || up * 10 >= big * 6
    }

    private fun key(s: String): String {
        var k = NationalTeams.key(s)
        if (k.startsWith("the") && k.length > 6) k = k.substring(3)
        return k
    }

    private fun genreAr(g: String): String {
        val l = g.lowercase()
        for (p in GENRES) if (l.contains(p.first)) return p.second
        return ""
    }

    private fun poster(url: String): Bitmap? {
        return try {
            val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 8000
            c.readTimeout = 10000
            val bytes = c.inputStream.use { it.readBytes() }
            c.disconnect()
            val o = BitmapFactory.Options()
            o.inJustDecodeBounds = true
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
            var ss = 1
            while (o.outWidth / (ss * 2) >= 360) ss *= 2
            val o2 = BitmapFactory.Options()
            o2.inSampleSize = ss
            o2.inPreferredConfig = Bitmap.Config.RGB_565
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o2)
        } catch (e: Exception) { null }
    }

    private fun cut(t: String, max: Int): String {
        if (t.length <= max) return t
        val i = t.lastIndexOf('.', max)
        return if (i > max / 2) t.substring(0, i + 1) else t.substring(0, max)
    }

    /** [orig] = text on screen, [ar] = its Arabic translation (used as the Arabic title). */
    fun find(orig: String, ar: String): MovieData? {
        val r = MatchLookup.http("https://itunes.apple.com/search?media=movie&entity=movie&limit=3&country=us&term=" +
            URLEncoder.encode(orig, "UTF-8"), 200000) ?: return null
        try {
            val arr = JSONObject(r).optJSONArray("results") ?: return null
            val ok = key(orig)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val name = o.optString("trackName", "")
                val tk = key(name)
                val match = tk == ok || (tk.startsWith(ok) && ok.length * 10 >= tk.length * 8)
                if (!match) continue
                val art = o.optString("artworkUrl100", "").replace("100x100bb", "600x600bb")
                val year = o.optString("releaseDate", "").take(4)
                val genre = genreAr(o.optString("primaryGenreName", ""))
                val dir = o.optString("artistName", "")
                val desc = cut(o.optString("longDescription", o.optString("shortDescription", "")), 260)
                val synAr = if (desc.isEmpty()) "" else (Translator.toArabic(desc) ?: "")
                val parts = ArrayList<String>()
                if (year.isNotEmpty()) parts.add(year)
                if (genre.isNotEmpty()) parts.add(genre)
                if (dir.isNotEmpty()) parts.add("إخراج: " + dir)
                return MovieData(if (art.isNotEmpty()) poster(art) else null, if (ar.isNotEmpty()) ar else name, parts.joinToString(" · "), synAr)
            }
        } catch (e: Exception) { }
        return null
    }
}

/** The translated strip. The font size follows the setting (not the box): the strip grows taller if the text needs it. */
class TransView(context: Context) : View(context) {
    private var text = ""
    private var scale = 1f
    private var color = Color.WHITE
    private var bg = 0
    private var opaque = false
    private val density = context.resources.displayMetrics.density
    private val screenH = context.resources.displayMetrics.heightPixels
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private var layout: StaticLayout? = null
    private var layoutW = 0

    fun style(sizeIdx: Int, colorIdx: Int, bgIdx: Int, solid: Boolean = false) {
        opaque = solid
        scale = floatArrayOf(0.7f, 0.85f, 1f, 1.25f, 1.6f)[sizeIdx.coerceIn(0, 4)]
        color = intArrayOf(0xFFFFFFFF.toInt(), 0xFFFFD60A.toInt(), 0xFF000000.toInt(), 0xFF64D2FF.toInt())[colorIdx.coerceIn(0, 3)]
        bg = bgIdx
        layout = null
        invalidate()
    }

    fun setText(t: String) {
        if (t == text) return
        text = t
        layout = null
        invalidate()
    }

    private fun padFor(w: Int): Int = maxOf(6, (w * 0.02f).toInt())

    private fun build(w: Int): StaticLayout? {
        if (text.isEmpty() || w < 20) return null
        val pad = padFor(w)
        val avail = (w - pad * 2).coerceAtLeast(10)
        var size = screenH * 0.040f * scale
        val maxH = screenH * 0.45f
        tp.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        tp.color = color
        if (bg == 2) tp.setShadowLayer(4f * density, 0f, 1.5f * density, 0xFF000000.toInt()) else tp.clearShadowLayer()
        var l: StaticLayout
        while (true) {
            tp.textSize = size
            l = StaticLayout.Builder.obtain(text, 0, text.length, tp, avail)
                .setAlignment(Layout.Alignment.ALIGN_CENTER).setIncludePad(false).build()
            if (l.height + pad * 2 <= maxH || size <= 12f * density) break
            size *= 0.92f
        }
        return l
    }

    /** Height the strip needs for the current text at width [w]. */
    fun needHeight(w: Int): Int {
        val l = build(w) ?: return 0
        layout = l
        layoutW = w
        return l.height + padFor(w) * 2
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        layout = null
        super.onSizeChanged(w, h, ow, oh)
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 4f || h < 4f || text.isEmpty()) return
        val r = minOf(h * 0.18f, 14f * density)
        when (bg) {
            0 -> { paint.color = if (opaque) 0xFF000000.toInt() else 0xD0000000.toInt(); c.drawRoundRect(RectF(0f, 0f, w, h), r, r, paint) }
            1 -> { paint.color = if (opaque) 0xFFFFFFFF.toInt() else 0xEBFFFFFF.toInt(); c.drawRoundRect(RectF(0f, 0f, w, h), r, r, paint) }
        }
        var l = layout
        if (l == null || layoutW != width) {
            l = build(width)
            layout = l
            layoutW = width
        }
        val ly = l ?: return
        c.save()
        c.translate(padFor(width).toFloat(), (h - ly.height) / 2f)
        ly.draw(c)
        c.restore()
    }
}

/** Movable / resizable box shown while the user chooses where the original text is. */
class BoxView(context: Context) : View(context) {
    var host: ScreenTranslator? = null
    var sizeMode = false
    private val density = context.resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private var lx = 0f
    private var ly = 0f
    private var sx = 0f
    private var sy = 0f
    private var moved = false
    private var mode = 0     // 0 move, 1 resize, 2 ok button

    private fun okRect(): RectF {
        val s = minOf(width * 0.18f, height * 0.6f).coerceAtLeast(36f * density)
        return RectF(width - s * 1.6f - 6f * density, 6f * density, width - 6f * density, 6f * density + s * 0.8f)
    }

    private fun handle(): Float = maxOf(28f * density, minOf(width, height) * 0.25f)

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lx = ev.rawX; ly = ev.rawY; sx = lx; sy = ly; moved = false
                val hs = handle()
                mode = if (okRect().contains(ev.x, ev.y)) 2 else if (ev.x > width - hs && ev.y > height - hs) 1 else 0
            }
            MotionEvent.ACTION_MOVE -> {
                if (Math.abs(ev.rawX - sx) > 14f * density || Math.abs(ev.rawY - sy) > 14f * density) moved = true
                if (moved && mode != 2) {
                    val dx = (ev.rawX - lx).toInt()
                    val dy = (ev.rawY - ly).toInt()
                    if (dx != 0 || dy != 0) { host?.dragBy(dx, dy, mode == 1); lx = ev.rawX; ly = ev.rawY }
                }
            }
            MotionEvent.ACTION_UP -> {
                if (mode == 2 && !moved) host?.confirm() else if (moved) host?.saveRect()
            }
        }
        return true
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 4f || h < 4f) return
        p.style = Paint.Style.FILL
        p.color = 0x3330D5C8
        c.drawRect(0f, 0f, w, h, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 3f * density
        p.color = if (sizeMode) 0xFFFF9F0A.toInt() else 0xFF30D5C8.toInt()
        p.pathEffect = DashPathEffect(floatArrayOf(12f * density, 7f * density), 0f)
        c.drawRect(2f * density, 2f * density, w - 2f * density, h - 2f * density, p)
        p.pathEffect = null
        p.style = Paint.Style.FILL
        val hs = handle()
        val tri = Path()
        tri.moveTo(w, h - hs); tri.lineTo(w, h); tri.lineTo(w - hs, h); tri.close()
        c.drawPath(tri, p)
        // OK button
        val ok = okRect()
        p.color = 0xFF30D5C8.toInt()
        c.drawRoundRect(ok, ok.height() / 2f, ok.height() / 2f, p)
        p.color = 0xFF04201E.toInt()
        p.textAlign = Paint.Align.CENTER
        p.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        p.textSize = ok.height() * 0.55f
        c.drawText("OK", ok.centerX(), ok.centerY() - (p.descent() + p.ascent()) / 2f, p)
        // hint (mode aware)
        val hint = if (sizeMode) "وضع الحجم · الأسهم تغيّر الأبعاد · OK مطوّل = تحريك · OK = تأكيد"
        else "وضع التحريك · OK مطوّل = تغيير الحجم · OK = تأكيد"
        p.textSize = minOf(h * 0.22f, 15f * density)
        var tw = p.measureText(hint)
        if (tw > w * 0.9f) { p.textSize = p.textSize * (w * 0.9f) / tw; tw = p.measureText(hint) }
        if (p.textSize >= 9f * density) {
            p.color = 0x99000000.toInt()
            c.drawRoundRect(RectF(w / 2f - tw / 2f - 8f * density, h / 2f - p.textSize, w / 2f + tw / 2f + 8f * density, h / 2f + p.textSize * 0.7f), 8f * density, 8f * density, p)
            p.color = 0xFFFFFFFF.toInt()
            c.drawText(hint, w / 2f, h / 2f, p)
        }
    }
}

/** Side card with the film poster and Arabic info. */
class PosterView(context: Context) : View(context) {
    var data: MovieData? = null
    private val density = context.resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val d = data ?: return
        if (w < 4f || h < 4f) return
        val r = w * 0.07f
        path.reset()
        path.addRoundRect(RectF(0f, 0f, w, h), r, r, Path.Direction.CW)
        p.style = Paint.Style.FILL
        p.shader = LinearGradient(0f, 0f, 0f, h, 0xF2101018.toInt(), 0xF2222236.toInt(), Shader.TileMode.CLAMP)
        c.drawPath(path, p)
        p.shader = null
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1.6f * density
        p.color = 0x99FFC83D.toInt()
        c.drawPath(path, p)
        p.style = Paint.Style.FILL
        val pad = w * 0.07f
        var y = pad
        val pb = d.poster
        if (pb != null) {
            val maxW = w - pad * 2
            val maxH = h * 0.58f
            val sc = minOf(maxW / pb.width, maxH / pb.height)
            val dw = pb.width * sc
            val dh = pb.height * sc
            val l = (w - dw) / 2f
            val rr = Path()
            rr.addRoundRect(RectF(l, y, l + dw, y + dh), r * 0.5f, r * 0.5f, Path.Direction.CW)
            c.save()
            c.clipPath(rr)
            c.drawBitmap(pb, null, RectF(l, y, l + dw, y + dh), p)
            c.restore()
            y += dh + pad * 0.8f
        }
        val tw = (w - pad * 2).toInt()
        tp.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        tp.color = 0xFFFFFFFF.toInt()
        tp.textSize = w * 0.085f
        val tl = StaticLayout.Builder.obtain(d.titleAr, 0, d.titleAr.length, tp, tw)
            .setAlignment(Layout.Alignment.ALIGN_CENTER).setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END).setIncludePad(false).build()
        c.save(); c.translate(pad, y); tl.draw(c); c.restore()
        y += tl.height + pad * 0.4f
        if (d.meta.isNotEmpty()) {
            tp.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            tp.color = 0xFFFFC83D.toInt()
            tp.textSize = w * 0.058f
            val ml = StaticLayout.Builder.obtain(d.meta, 0, d.meta.length, tp, tw)
                .setAlignment(Layout.Alignment.ALIGN_CENTER).setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END).setIncludePad(false).build()
            c.save(); c.translate(pad, y); ml.draw(c); c.restore()
            y += ml.height + pad * 0.5f
        }
        if (d.synopsisAr.isNotEmpty()) {
            tp.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            tp.color = 0xDDFFFFFF.toInt()
            tp.textSize = w * 0.052f
            val left = h - y - pad
            val lines = (left / (tp.textSize * 1.25f)).toInt()
            if (lines >= 1) {
                val sl = StaticLayout.Builder.obtain(d.synopsisAr, 0, d.synopsisAr.length, tp, tw)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER).setMaxLines(lines).setEllipsize(TextUtils.TruncateAt.END).setIncludePad(false).build()
                c.save(); c.translate(pad, y); sl.draw(c); c.restore()
            }
        }
    }
}

/** One picture of the box waiting to be read. [g] lets the OCR side retry with another way of separating text from background. */
class OcrJob(val bmp: Bitmap, val g: OcrPrep.Gray, val mode: Int)

/**
 * Screen translation to Arabic for any app.
 * 1) Text elements inside the user's box are read through accessibility (cheap, most apps).
 * 2) If the box has no text elements (subtitles burned into a channel / video), a screenshot of the
 *    box is read with on-device OCR (Android 11+), only when the picture in the box changed.
 * The Arabic text is drawn over (or just above) the original. Nothing runs when nothing changes.
 */
class ScreenTranslator(private val svc: KeyService) {
    private val ctx: Context = svc
    private val ui = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var worker: Handler? = null
    private var exec: ExecutorService? = null
    private var ocrExec: ExecutorService? = null

    @Volatile var enabled = false
    @Volatile var placing = false
    @Volatile private var running = false
    private var sizeIdx = 2
    private var colorIdx = 0
    private var bgIdx = 0
    private var posterOn = true
    private var ocrOn = true
    @Volatile private var langMask = LangDetect.ALL
    @Volatile private var curLang: String? = null
    private var langIdx = 0

    private var rect = IntArray(4)
    private var sw = 1920
    private var sh = 1080
    private var sizeMode = false
    private var toggled = false
    private var placeSince = 0L
    private var okDown = false
    private var backDown = false

    private var boxView: BoxView? = null
    private var boxAttached = false
    private var transView: TransView? = null
    private var transAttached = false
    @Volatile private var shownText = ""
    private var posterView: PosterView? = null
    private var posterAttached = false

    @Volatile private var scanPending = false
    private var lastScan = 0L
    private var lastDur = 0L
    @Volatile private var lastText = ""
    @Volatile private var lastAr = ""
    @Volatile private var stable = 0
    @Volatile private var emptyCount = 0
    @Volatile private var busy = false
    @Volatile private var pending: String? = null
    private var movieTried = ""
    private val hidePosterRun = Runnable { detachPoster() }
    private var movieExec: ExecutorService? = null
    @Volatile private var lastShotAt = 0L
    private var lastPing = 0L
    private var screenRx: BroadcastReceiver? = null
    private var previewView: TransView? = null
    private val previewHide = Runnable { remove(previewView) }
    private var lastStyleKey = ""
    @Volatile private var emptyStreak = 0
    @Volatile private var capBusy = false
    private val ocrQueue = java.util.concurrent.LinkedBlockingDeque<OcrJob>()
    private val ocrRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private var lastQueuedSig: ByteArray? = null
    private var lastQueuedW = 0
    private var lastQueuedH = 0
    private var retryCount = 0
    private var lastRetryAt = 0L
    private var capExec: ExecutorService? = null
    @Volatile private var stCaptures = 0
    @Volatile private var stOcr = 0
    @Volatile private var stSame = 0
    @Volatile private var stDropped = 0
    @Volatile private var stRejected = 0
    @Volatile private var stOcrMs = 0L
    private var lastNodeCheck = 0L
    private var stickyMode = 0
    /** The sentence is hidden when it has not been seen for a moment; seeing it again refreshes the timer. */
    private val hideRun = Runnable {
        lastText = ""
        lastAr = ""
        stable = 0
        hideTrans()
    }

    // OCR state
    @Volatile private var ocrBusy = false
    @Volatile private var ocrMode = false
    @Volatile private var lastOcrMs = 0L
    private var lastSig: IntArray? = null
    @Volatile private var lastOcrText = ""

    private val pollRun = object : Runnable {
        override fun run() {
            if (!running) return
            requestScan()
            if (OcrEngine.lastUse > 0 && System.currentTimeMillis() - OcrEngine.lastUse > 1200000L) OcrEngine.release()
            val nowP = SystemClock.elapsedRealtime()
            if (nowP - lastPing > 120000L) {
                lastPing = nowP
                exec?.execute { try { Translator.ping() } catch (e: Exception) { } }
            }
            worker?.postDelayed(this, if (ocrMode) 700L else 1500L)
        }
    }

    fun configure() {
        val on = Prefs.transOn(ctx)
        sizeIdx = Prefs.transSize(ctx)
        colorIdx = Prefs.transColor(ctx)
        bgIdx = Prefs.transBg(ctx)
        posterOn = Prefs.transPoster(ctx)
        ocrOn = Prefs.transOcr(ctx)
        langIdx = Prefs.transLang(ctx)
        langMask = Prefs.transLangMask(ctx)
        val want = LangDetect.scripts(langMask)
        if (mru.toSet() != want.toSet()) {
            val keep = mru.filter { it in want }
            mru.clear()
            mru.addAll(keep)
            for (p in want) if (p !in mru) mru.add(p)
        }
        val styleKey = "" + sizeIdx + "/" + colorIdx + "/" + bgIdx
        val styleChanged = lastStyleKey.isNotEmpty() && styleKey != lastStyleKey
        lastStyleKey = styleKey
        if (!on) {
            if (enabled) shutdown()
            return
        }
        enabled = true
        val dm = DisplayMetrics()
        (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        sw = dm.widthPixels
        sh = dm.heightPixels
        transView?.style(sizeIdx, colorIdx, bgIdx, false)
        if (transAttached) relayoutTrans()
        if (thread == null) {
            val t = HandlerThread("trans-scan", Process.THREAD_PRIORITY_DEFAULT)
            t.start()
            thread = t
            worker = Handler(t.looper)
            exec = Executors.newFixedThreadPool(3)
            movieExec = Executors.newSingleThreadExecutor()
            capExec = Executors.newSingleThreadExecutor()
            ocrExec = Executors.newSingleThreadExecutor { r ->
                val th = Thread(r, "trans-ocr")
                th.priority = Thread.NORM_PRIORITY - 1
                th
            }
        }
        if (screenRx == null) {
            val rx = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) {
                    // back from sleep: warm everything up again right away
                    if (running) { emptyStreak = 0; warmUp(); requestScan() }
                }
            }
            try {
                val f = IntentFilter(Intent.ACTION_SCREEN_ON)
                f.addAction(Intent.ACTION_USER_PRESENT)
                ctx.registerReceiver(rx, f)
                screenRx = rx
            } catch (e: Exception) { }
        }
        if (Prefs.transRect(ctx) == null) {
            if (!placing) startPlace()
        } else if (!placing && !running) {
            loadRect()
            startRunning()
        }
        if (styleChanged) showPreview()
    }

    /** Shows a sample sentence for a moment so size / colour / background changes are visible at once (even over the settings). */
    private fun showPreview() {
        if (!enabled || placing || Prefs.transRect(ctx) == null) return
        if (!running) loadRect()
        val v = previewView ?: TransView(ctx).also { previewView = it }
        v.style(sizeIdx, colorIdx, bgIdx, false)
        v.setText("هذا نص تجريبي لمعاينة حجم الخط واللون والخلفية")
        attach(v, false, stripRect(v)) { }
        ui.removeCallbacks(previewHide)
        ui.postDelayed(previewHide, 3500L)
    }

    fun shutdown() {
        enabled = false
        running = false
        placing = false
        ui.removeCallbacks(hidePosterRun)
        ui.removeCallbacks(previewHide)
        remove(previewView)
        val rx = screenRx
        if (rx != null) try { ctx.unregisterReceiver(rx) } catch (e: Exception) { }
        screenRx = null
        detachBox()
        detachTrans()
        detachPoster()
        thread?.quitSafely()
        thread = null
        worker = null
        exec?.shutdownNow()
        exec = null
        movieExec?.shutdownNow()
        movieExec = null
        ui.removeCallbacks(hideRun)
        ocrExec?.shutdownNow()
        ocrExec = null
        capExec?.shutdownNow()
        capExec = null
        while (true) { val j = ocrQueue.pollFirst() ?: break; j.bmp.recycle() }
        scanPending = false
        lastText = ""
        shownText = ""
        Thread { OcrEngine.release() }.start()      // never wait for a running read on the UI thread
    }

    // ---------------------------------------------------------------- placing the box

    private fun loadRect() {
        val f = Prefs.transRect(ctx) ?: floatArrayOf(0.15f, 0.78f, 0.7f, 0.12f)
        rect = intArrayOf((f[0] * sw).toInt(), (f[1] * sh).toInt(), ((f[0] + f[2]) * sw).toInt(), ((f[1] + f[3]) * sh).toInt())
        clamp()
    }

    private fun clamp() {
        val minW = (sw * 0.10f).toInt()
        val minH = (sh * 0.05f).toInt()
        if (rect[2] - rect[0] < minW) rect[2] = rect[0] + minW
        if (rect[3] - rect[1] < minH) rect[3] = rect[1] + minH
        if (rect[0] < 0) rect[0] = 0
        if (rect[1] < 0) rect[1] = 0
        if (rect[2] > sw) rect[2] = sw
        if (rect[3] > sh) rect[3] = sh
    }

    fun saveRect() {
        Prefs.setTransRect(ctx, floatArrayOf(rect[0] / sw.toFloat(), rect[1] / sh.toFloat(),
            (rect[2] - rect[0]) / sw.toFloat(), (rect[3] - rect[1]) / sh.toFloat()))
    }

    /** Where the Arabic strip is drawn: over the box, or just above it (below if there is no room). */
    private fun transRect(): IntArray {
        val h = rect[3] - rect[1]
        return if (rect[1] - h >= 0) intArrayOf(rect[0], rect[1] - h, rect[2], rect[1]) else intArrayOf(rect[0], minOf(sh - h, rect[3]), rect[2], minOf(sh, rect[3] + h))
    }

    /** The strip's window: [transRect] but taller if the text needs it (grows upward, or downward when it sits below the box). */
    private fun stripRect(v: TransView): IntArray {
        val base = transRect()
        val w = base[2] - base[0]
        val h = base[3] - base[1]
        val need = v.needHeight(w)
        if (need <= h) return base
        return if (base[1] >= rect[3]) intArrayOf(base[0], base[1], base[2], minOf(sh, base[1] + need))
        else intArrayOf(base[0], maxOf(0, base[3] - need), base[2], base[3])
    }

    /** The box in the screenshot's own pixels (the screenshot can have a different resolution from the UI). */
    private fun boxFor(f: Bitmap): Rect {
        val kx = f.width.toFloat() / sw
        val ky = f.height.toFloat() / sh
        return OcrPrep.clampRect(f, Rect((rect[0] * kx).toInt(), (rect[1] * ky).toInt(), (rect[2] * kx).toInt(), (rect[3] * ky).toInt()))
    }

    fun startPlace() {
        if (!enabled) return
        running = false
        loadRect()
        svc.showMode("hidden")
        detachTrans()
        placing = true
        sizeMode = false
        okDown = false
        backDown = false
        placeSince = SystemClock.elapsedRealtime()
        val v = boxView ?: BoxView(ctx).also { it.host = this; boxView = it }
        v.sizeMode = false
        attach(v, true, rect) { boxAttached = it }
    }

    fun confirm() {
        if (!placing) return
        placing = false
        saveRect()
        detachBox()
        startRunning()
    }

    fun dragBy(dx: Int, dy: Int, resize: Boolean) {
        if (resize) { rect[2] += dx; rect[3] += dy } else {
            val w = rect[2] - rect[0]
            val h = rect[3] - rect[1]
            val nx = (rect[0] + dx).coerceIn(0, maxOf(0, sw - w))
            val ny = (rect[1] + dy).coerceIn(0, maxOf(0, sh - h))
            rect[0] = nx; rect[1] = ny; rect[2] = nx + w; rect[3] = ny + h
        }
        clamp()
        relayoutBox()
    }

    private var okDownAt = 0L

    private fun flipMode() {
        sizeMode = !sizeMode
        boxView?.sizeMode = sizeMode
        boxView?.invalidate()
    }

    /**
     * Remote while placing: arrows move / resize, OK = start, long OK = switch move<->size.
     * Long press is measured by time (not only by key repeats, which some remotes never send).
     * Number keys 4/6 = narrower/wider, 2/8 = shorter/taller, CH+/CH- = taller/shorter.
     * Key presses that began before the box appeared (the click that switched the option on) are ignored.
     */
    fun onPlaceKey(e: KeyEvent): Boolean {
        val code = e.keyCode
        val now = SystemClock.elapsedRealtime()
        val grace = now - placeSince < 800L
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
            if (e.action == KeyEvent.ACTION_DOWN) {
                if (e.repeatCount == 0) { toggled = false; okDown = !grace; okDownAt = now }
                if (okDown && !toggled && (e.repeatCount >= 3 || now - okDownAt >= 650L)) {
                    toggled = true
                    flipMode()
                }
            } else if (e.action == KeyEvent.ACTION_UP) {
                if (okDown && !toggled) {
                    if (now - okDownAt >= 650L) flipMode() else confirm()
                }
                okDown = false
                toggled = false
            }
            return true
        }
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) {
            if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) backDown = !grace
            if (e.action == KeyEvent.ACTION_UP) {
                if (backDown) confirm()
                backDown = false
            }
            return true
        }
        if (e.action != KeyEvent.ACTION_DOWN) return true
        val step = maxOf(6, (sw * 0.008f * (1 + minOf(e.repeatCount, 18) / 2)).toInt())
        when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT -> dragBy(-step, 0, sizeMode)
            KeyEvent.KEYCODE_DPAD_RIGHT -> dragBy(step, 0, sizeMode)
            KeyEvent.KEYCODE_DPAD_UP -> dragBy(0, -step, sizeMode)
            KeyEvent.KEYCODE_DPAD_DOWN -> dragBy(0, step, sizeMode)
            KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_NUMPAD_4, KeyEvent.KEYCODE_MEDIA_REWIND -> dragBy(-step, 0, true)
            KeyEvent.KEYCODE_6, KeyEvent.KEYCODE_NUMPAD_6, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> dragBy(step, 0, true)
            KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_NUMPAD_2, KeyEvent.KEYCODE_CHANNEL_UP -> dragBy(0, -step, true)
            KeyEvent.KEYCODE_8, KeyEvent.KEYCODE_NUMPAD_8, KeyEvent.KEYCODE_CHANNEL_DOWN -> dragBy(0, step, true)
        }
        return true
    }

    // ---------------------------------------------------------------- scanning + translating

    private fun startRunning() {
        running = true
        lastText = ""
        lastAr = ""
        lastOcrText = ""
        lastSig = null
        stable = 0
        emptyStreak = 0
        worker?.removeCallbacks(pollRun)
        worker?.postDelayed(pollRun, 800L)
        worker?.postDelayed({ warmUp() }, 15000L)    // not while the app is still starting
        requestScan()
    }

    /** Loads the OCR engine, opens the translation connection and fetches the other script models in the background. */
    private fun warmUp() {
        exec?.execute { try { Translator.toArabic("Hello") } catch (e: Exception) { } }
        if (!ocrOn || !OcrEngine.available || Build.VERSION.SDK_INT < 30) return
        ocrExec?.execute {
            try {
                val b = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
                b.eraseColor(0xFFFFFFFF.toInt())
                OcrEngine.recognize(ctx, OcrEngine.files(sticky), b)
                b.recycle()
            } catch (e: Throwable) { }
        }
        val dl = Thread {
            try {
                for (p in mru.toList()) if (p != mru[0]) OcrEngine.ensure(ctx, OcrEngine.files(p))
            } catch (e: Throwable) { }
        }
        dl.priority = Thread.MIN_PRIORITY
        dl.start()
    }

    /** Window events from anywhere on screen: they matter only when the box is read as real text (never for the picture). */
    fun onChange() {
        if (running && !ocrMode) requestScan()
    }

    fun onMode(m: String) {
        if (m == "full" || m == "standby" || m == "prompt") {
            detachBox()
            detachTrans()
            detachPoster()
        } else {
            if (placing) boxView?.let { attach(it, true, rect) { a -> boxAttached = a } }
            else if (running && shownText.isNotEmpty()) showTrans(shownText)
        }
    }

    private fun requestScan() {
        val w = worker ?: return
        if (scanPending || !running) return
        scanPending = true
        // Screenshots may not come closer than ~333 ms (Android refuses them), so ~380 ms is the fastest loop.
        val now0 = SystemClock.elapsedRealtime()
        val since = now0 - lastScan
        val wait: Long = if (ocrMode) maxOf(0L, (if (ocrRunning.get()) 700L else if (emptyStreak < 12) 380L else 600L) - since)
        else maxOf(0L, maxOf(500L, lastDur * 3L) - since)
        w.postDelayed({
            scanPending = false
            val t0 = SystemClock.elapsedRealtime()
            lastScan = t0
            doScan()
            lastDur = SystemClock.elapsedRealtime() - t0
            val mm = svc.mode
            if (ocrMode && mm != "full" && mm != "standby" && mm != "prompt") requestScan()
        }, wait)
    }

    private fun doScan() {
        if (!running || placing) return
        val m = svc.mode
        if (m == "full" || m == "standby" || m == "prompt") return
        if (ocrMode && capBusy) return
        val now = SystemClock.elapsedRealtime()
        var text = ""
        if (!ocrMode || now - lastNodeCheck > 3000L) {
            lastNodeCheck = now
            text = try { RegionText.read(svc, Rect(rect[0], rect[1], rect[2], rect[3])) } catch (e: Exception) { "" }
        }
        // text of the screen's own elements that was refused (a language that is not selected) must not block reading the picture
        val refused = text.isNotEmpty() && lastRejected.isNotEmpty() &&
            text.replace('\n', ' ').replace(Regex("\\s+"), " ").trim() == lastRejected
        if (!refused && text.length >= 2 && text.count { it.isLetter() } >= 2) {
            ocrMode = false
            onText(text)
            return
        }
        if (ocrOn && OcrEngine.available && Build.VERSION.SDK_INT >= 30) {
            ocrMode = true
            ocrOnce()
        } else {
            ocrMode = false
            onText("")
        }
    }

    private val WSPLIT = Regex("[^\\p{L}\\p{N}]+")

    private fun words(t: String): Set<String> {
        val out = HashSet<String>()
        for (w in WSPLIT.split(t.lowercase())) if (w.length > 1) out.add(w)
        return out
    }

    /** Same sentence read with small OCR differences. A second line appearing or disappearing counts as a different text. */
    private fun sameText(a: String, b: String): Boolean {
        if (a == b) return true
        val wa = words(a)
        val wb = words(b)
        if (wa.isEmpty() || wb.isEmpty()) return false
        var inter = 0
        for (w in wa) if (w in wb) inter++
        val uni = wa.size + wb.size - inter
        return uni > 0 && inter.toFloat() / uni >= 0.7f
    }

    /** Keeps the shown sentence alive while it is still being read; hides it shortly after it disappears. */
    private fun refreshHide() {
        var hold = if (ocrMode) minOf(4000L, maxOf(1500L, lastOcrMs * 2L + 700L)) else 1600L
        ui.post {
            ui.removeCallbacks(hideRun)
            ui.postDelayed(hideRun, hold)
        }
    }

    /** Common handling of a freshly read text ("" = nothing in the box). */
    private fun onText(text: String) {
        if (text.length < 2 || text.count { it.isLetter() } < 2) {
            emptyStreak++
            stable = 0
            return
        }
        emptyStreak = 0
        refreshHide()
        if (lastText.isNotEmpty() && sameText(text, lastText)) {
            stable++
            if (stable == 1 && posterOn && lastAr.isNotEmpty() && MovieLookup.looksLikeTitle(lastText)) movie(lastText, lastAr)
            return
        }
        lastText = text
        stable = 0
        translate(text)
    }

    // ---- OCR path

    private fun shotCallback(early: (() -> Unit)?, cb: (Bitmap?) -> Unit): AccessibilityService.TakeScreenshotCallback {
        return object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                early?.invoke()          // the picture is already taken: bring the strip back before the slow copy
                var bmp: Bitmap? = null
                try {
                    val hb = result.hardwareBuffer
                    val hw = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                    if (hw != null) {
                        bmp = hw.copy(Bitmap.Config.ARGB_8888, false)
                        hw.recycle()
                    }
                    hb.close()
                } catch (e: Exception) { }
                cb(bmp)
            }

            override fun onFailure(errorCode: Int) {
                early?.invoke()
                cb(null)
            }
        }
    }

    /** Android refuses screenshots less than ~333 ms apart (that silently dropped half of the reads before). */
    private fun waitShotSlot() {
        val w = 380L - (SystemClock.elapsedRealtime() - lastShotAt)
        if (w > 0) try { Thread.sleep(w) } catch (e: Exception) { }
    }

    /** Screenshot of the whole display (Android 11+). The callback gets a software copy or null. */
    private fun capture(early: (() -> Unit)? = null, cb: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < 30) { early?.invoke(); cb(null); return }
        waitShotSlot()
        lastShotAt = SystemClock.elapsedRealtime()
        try {
            svc.takeScreenshot(android.view.Display.DEFAULT_DISPLAY, { r -> Thread(r).start() }, shotCallback(early, cb))
        } catch (e: Exception) {
            early?.invoke()
            cb(null)
        }
    }

    /**
     * Capture side: takes the picture of the box, finds out whether the TEXT in it changed (not the video behind it) and,
     * if so, puts it in a small queue. Capturing never waits for the OCR, so every different sentence gets read.
     */
    private fun ocrOnce() {
        if (capBusy) return
        val cx = capExec ?: return
        capBusy = true
        cx.execute {
            capture(null) { frame ->
                if (frame == null) {
                    capBusy = false          // a refused screenshot is not "no text"
                } else {
                    try { queueFrame(frame) } catch (e: Throwable) { } finally { frame.recycle(); capBusy = false }
                }
            }
        }
    }

    private fun queueFrame(frame: Bitmap) {
        stCaptures++
        val g = OcrPrep.gray(frame, boxFor(frame))
        if (g == null) { onText(""); return }
        // Subtitles are bright letters with a dark edge (mode 3) or, rarely, the opposite (mode 4). Only the letters are
        // cut out, so the video behind them is never read; a box without a subtitle gives nothing and costs no OCR.
        var cand: Bitmap? = null
        var used = 0
        val order = if (stickyMode == 4) intArrayOf(4, 3) else intArrayOf(3, 4)
        for (m in order) {
            val b = OcrPrep.outline(g, m == 4)
            if (b != null) { cand = b; used = m; break }
        }
        if (cand == null) {
            lastQueuedSig = null
            onText("")                      // nothing that looks like text in the box
            return
        }
        val sig = OcrPrep.maskSig(cand)
        val prev = lastQueuedSig
        val sameShape = lastQueuedW > 0 && Math.abs(cand.width - lastQueuedW) * 4 <= maxOf(cand.width, lastQueuedW) && Math.abs(cand.height - lastQueuedH) * 4 <= maxOf(cand.height, lastQueuedH)
        val same = prev != null && sameShape && OcrPrep.maskDiff(sig, prev) <= 22
        if (same) {
            // the same letters are still there. If their first read FAILED (nothing came out of it) they are read again,
            // otherwise that sentence would stay untranslated for as long as it is on the screen.
            val nowQ = SystemClock.elapsedRealtime()
            val retry = lastOcrText.isEmpty() && !ocrRunning.get() && ocrQueue.isEmpty() && retryCount < 3 && nowQ - lastRetryAt >= 1000L
            if (!retry) {
                cand.recycle()
                stSame++
                onText(lastOcrText)             // the same words are still there: no OCR work
                return
            }
            retryCount++
            lastRetryAt = nowQ
        } else {
            retryCount = 0
            lastQueuedSig = sig
            lastQueuedW = cand.width
            lastQueuedH = cand.height
        }
        // only the newest letters matter: a sentence read after it was replaced would only delay the current one
        while (ocrQueue.size >= 2) {
            val old = ocrQueue.pollFirst() ?: break
            old.bmp.recycle()
            stDropped++
        }
        ocrQueue.addLast(OcrJob(cand, g, used))
        if (ocrRunning.compareAndSet(false, true)) {
            try { ocrExec?.execute { drainOcr() } } catch (e: Exception) { ocrRunning.set(false) }
        }
    }

    /** OCR side: reads the queued pictures one by one, in order. */
    private fun drainOcr() {
        try {
            while (true) {
                val job = ocrQueue.pollLast() ?: break          // the newest sentence first; older ones are already gone from the screen
                while (true) { val old = ocrQueue.pollFirst() ?: break; old.bmp.recycle(); stDropped++ }
                val t0 = SystemClock.elapsedRealtime()
                var best = readWith(job.bmp, true)
                var usedMode = job.mode
                if (best.isEmpty() && SystemClock.elapsedRealtime() - t0 < 1200L) {
                    // one more try with the opposite kind of text (never more: a slow retry would delay the next sentence)
                    val m = if (job.mode == 4) 3 else 4
                    val b = OcrPrep.outline(job.g, m == 4)
                    if (b != null) {
                        best = readWith(b, false)
                        b.recycle()
                        if (best.isNotEmpty()) usedMode = m
                    }
                }
                job.bmp.recycle()
                val dt = SystemClock.elapsedRealtime() - t0
                lastOcrMs = dt
                stOcr++
                stOcrMs += dt
                if (best.isNotEmpty()) stickyMode = usedMode
                lastOcrText = best
                onText(best)
            }
        } catch (e: Throwable) {
        } finally {
            ocrRunning.set(false)
            if (!ocrQueue.isEmpty() && ocrRunning.compareAndSet(false, true)) {
                try { ocrExec?.execute { drainOcr() } } catch (e: Exception) { ocrRunning.set(false) }
            }
        }
    }

    /** Scripts, most recently successful first. A language change is found by trying the others right away. */
    private val mru = arrayListOf("Latin", "Cyrillic")
    private val sticky: String get() = mru[0]
    private var lastAltAt = 0L

    private var altFails = 0

    /** Other scripts with Tesseract (slow, so only when really needed). */
    private fun readAlt(bmp: Bitmap): String {
        lastAltAt = SystemClock.elapsedRealtime()
        for (i in 1 until mru.size) {
            val p = mru[i]
            val a = OcrEngine.recognize(ctx, OcrEngine.files(p), bmp) ?: continue
            val ac = OcrPrep.clean(a.first)
            // another script is accepted only when its words are really plausible (rubbish also gets a "confidence" of ~60)
            if (a.second >= 65 && ac.length >= 3 && OcrPrep.plausible(ac, p)) {
                mru.removeAt(i)
                mru.add(0, p)
                return ac
            }
        }
        return ""
    }

    private fun readWith(bmp: Bitmap, allowAlt: Boolean): String {
        val script = mru[0]
        if (script == "Latin" && MlKitOcr.available) {
            // fast reader: a fraction of a second instead of 20-40 s
            val t = MlKitOcr.read(bmp)
            if (t != null) {
                val c = OcrPrep.clean(t)
                if (c.length >= 3 && OcrPrep.plausible(c, "Latin", false)) { altFails = 0; return c }
                altFails++
                // text that is not Latin (Cyrillic ...) reads as nothing: only then, and rarely, the slow reader tries the other scripts
                if (allowAlt && altFails >= 2 && mru.size > 1 && SystemClock.elapsedRealtime() - lastAltAt >= 15000L) return readAlt(bmp)
                return ""
            }
        }
        val r = OcrEngine.recognize(ctx, OcrEngine.files(script), bmp) ?: return ""
        val c = OcrPrep.clean(r.first)
        if (r.second >= 50 && c.length >= 3 && OcrPrep.plausible(c, script, false) && (r.second >= 65 || OcrPrep.plausible(c, script))) return c
        if (!allowAlt) return ""
        // something that looks like text but was read badly = probably another script: try the others soon
        var letters = 0
        for (ch in r.first) if (ch.isLetter()) letters++
        val now = SystemClock.elapsedRealtime()
        if (now - lastAltAt < (if (letters >= 4) 1500L else 6000L)) return ""
        return readAlt(bmp)
    }

    // ---- translate

    private val tLock = Any()
    private var seqCounter = 0
    @Volatile private var shownSeq = 0
    private val inFlight = AtomicInteger(0)
    @Volatile private var lastRejected = ""

    /**
     * Lines of one subtitle are translated together as one sentence. Several sentences can be in flight at once;
     * results are shown in order and never discarded. Only the selected languages are translated: if the service
     * says the text is in another language, nothing is shown.
     */
    private fun translate(text0: String) {
        val text = text0.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
        if (text.length < 2) return
        val ex = exec ?: return
        if (lastRejected.isNotEmpty() && text == lastRejected) return            // that language is not selected
        if (inFlight.get() >= 4) { lastText = ""; return }                      // overloaded: the next read tries again
        val my = synchronized(tLock) { seqCounter++; seqCounter }
        inFlight.incrementAndGet()
        ex.execute {
            try {
                val det = LangDetect.detectScored(text, langMask, curLang)
                val dis = LangDetect.disabledScore(text, langMask)
                val explicit: String? = if (det.code != null && det.score >= 4 && det.score > dis) det.code else null
                // clearly a language that is not selected (English with English switched off ...): refused at once, no service is asked
                val offLang = dis >= 3 && dis > det.score
                val res = if (offLang) null else try { Translator.translate(text, explicit) } catch (e: Exception) { null }
                if (offLang) {
                    if (my > shownSeq) shownSeq = my
                    lastRejected = text
                    stRejected++
                } else if (res == null) {
                    lastText = ""                         // every service failed: try again on the next read
                } else if (my > shownSeq) {
                    val fromService = LangDetect.canonical(res.src, langMask)
                    val shortLine = text.split(' ').size <= 3
                    val src = res.src.lowercase()
                    val srcOff = LangDetect.isListedOff(src, langMask)      // the service names a language of the list that is switched off
                    val allowed = explicit != null || fromService != null || (det.code != null && det.score >= 2 && det.score > dis) || (curLang != null && !srcOff && dis < 2 && (shortLine || det.score >= 1))
                    shownSeq = my
                    if (!allowed) {
                        lastRejected = text                // a language that was not selected: nothing is translated
                        stRejected++
                    } else {
                        lastRejected = ""
                        val lang = explicit ?: fromService ?: det.code
                        if (lang != null) curLang = lang
                        if (res.ar.isEmpty()) {
                            lastAr = ""
                            ui.post { hideTrans() }
                        } else {
                            lastAr = res.ar
                            val a: String = res.ar
                            ui.post { showTrans(a) }
                        }
                    }
                }
            } finally {
                inFlight.decrementAndGet()
            }
        }
    }

    private fun movie(orig: String, ar: String) {
        if (movieTried == orig) return
        movieTried = orig
        val ex = movieExec ?: return
        ex.execute {
            val d = try { MovieLookup.find(orig, ar) } catch (e: Exception) { null }
            if (d != null) ui.post { showPoster(d) }
        }
    }

    // ---------------------------------------------------------------- diagnostics

    /** Settings "Test OCR": what each reading method sees right now. */
    fun testReport(): String {
        val sb = StringBuilder()
        sb.append("android=").append(Build.VERSION.SDK_INT)
        if (!enabled) return sb.append(" | option is off").toString()
        if (Prefs.transRect(ctx) == null) return sb.append(" | place the box first").toString()
        if (!placing && !running) loadRect()
        val r = Rect(rect[0], rect[1], rect[2], rect[3])
        val nodes = try { RegionText.read(svc, r) } catch (e: Exception) { "" }
        sb.append(" | languages: ").append(LangDetect.CODES.filterIndexed { i, _ -> ((langMask shr i) and 1) == 1 }.joinToString(",")).append(" current=").append(curLang ?: "-")
        sb.append(" | stats: captures=").append(stCaptures).append(" ocr=").append(stOcr).append(" avgOcrMs=").append(if (stOcr > 0) stOcrMs / stOcr else 0L).append(" sameText=").append(stSame).append(" dropped=").append(stDropped).append(" rejected(lang)=").append(stRejected)
        sb.append(" | translation sources: ").append(Translator.status()).append(" | live test: ").append(Translator.selfTest())
        sb.append(" | text elements: ").append(if (nodes.isEmpty()) "none" else nodes.take(100).replace('\n', ' '))
        if (Build.VERSION.SDK_INT < 30) return sb.append(" | screenshot: needs Android 11+").toString()
        val latch = CountDownLatch(1)
        var frame: Bitmap? = null
        capture { b -> frame = b; latch.countDown() }
        try { latch.await(6, TimeUnit.SECONDS) } catch (e: Exception) { }
        val f = frame
        if (f == null) return sb.append(" | screenshot: FAILED (re-enable the accessibility service once)").toString()
        sb.append(" | screenshot ").append(f.width).append("x").append(f.height).append(" boxLuma=").append(OcrPrep.avgLuma(f, boxFor(f)))
        sb.append(" | engine=").append(if (OcrEngine.available) "included" else "MISSING")
        if (OcrEngine.available) {
            val box = boxFor(f)
            sb.append(" | box=").append(rect[0]).append(",").append(rect[1]).append(",").append(rect[2]).append(",").append(rect[3]).append(" (only this area is read)")
            val bmps = ArrayList<Bitmap>()
            val gg = OcrPrep.gray(f, box)
            if (gg != null) {
                val tc = SystemClock.elapsedRealtime()
                val o1 = OcrPrep.outline(gg, false)
                val o2 = if (o1 == null) OcrPrep.outline(gg, true) else null
                sb.append(" | letter-cutter ").append(SystemClock.elapsedRealtime() - tc).append("ms: ")
                    .append(if (o1 != null) "light letters " + o1.width + "x" + o1.height else if (o2 != null) "dark letters " + o2.width + "x" + o2.height else "no subtitle letters")
                if (o1 != null) bmps.add(o1)
                if (o2 != null) bmps.add(o2)
            }
            if (bmps.isEmpty()) for (mode in 0..2) { val b = OcrPrep.prepare(f, box, mode); if (b != null) bmps.add(b) }
            if (bmps.isEmpty()) sb.append(" | no text-like pixels in the box")
            var mlDone = false
            if (MlKitOcr.available && bmps.isNotEmpty()) {
                var msK = 0L
                var txtK = ""
                var failK = false
                for (b in bmps) {
                    val t0 = SystemClock.elapsedRealtime()
                    val t = MlKitOcr.read(b)
                    msK += SystemClock.elapsedRealtime() - t0
                    if (t == null) { failK = true; break }
                    val c = OcrPrep.clean(t)
                    if (c.length > txtK.length) txtK = c
                }
                sb.append(" | ML Kit (fast reader): ")
                if (failK) sb.append(MlKitOcr.status) else { sb.append(msK).append("ms ").append(txtK.take(80).replace('\n', ' ')); mlDone = true }
            } else sb.append(" | ML Kit: ").append(if (MlKitOcr.available) "no letters to read" else "NOT in this build (Tesseract only: slow)")
            if (!mlDone) for (pf in mru.toList()) {
                var bestConf = -1
                var bestTxt = ""
                var ms = 0L
                var failed = false
                for (b in bmps) {
                    val t0 = SystemClock.elapsedRealtime()
                    val res = OcrEngine.recognize(ctx, OcrEngine.files(pf), b)
                    ms += SystemClock.elapsedRealtime() - t0
                    if (res == null) { failed = true; break }
                    val c = OcrPrep.clean(res.first)
                    if (res.second > bestConf && c.isNotEmpty()) { bestConf = res.second; bestTxt = c + (if (OcrPrep.plausible(c, pf)) "" else " [rejected: not plausible]") }
                }
                sb.append(" | ").append(pf).append(": ")
                if (failed) sb.append(OcrEngine.status) else sb.append(ms).append("ms conf=").append(bestConf).append(" ").append(bestTxt.take(80).replace('\n', ' '))
                if (bestConf >= 70) break
            }
            for (b in bmps) b.recycle()
        } else sb.append(" | ").append(OcrEngine.status)
        f.recycle()
        return sb.toString()
    }

    // ---------------------------------------------------------------- windows

    private fun lp(r: IntArray, touchable: Boolean): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        flags = flags or (if (touchable) WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        val p = WindowManager.LayoutParams(r[2] - r[0], r[3] - r[1], WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, flags, PixelFormat.TRANSLUCENT)
        p.gravity = Gravity.TOP or Gravity.START
        p.x = r[0]
        p.y = r[1]
        return p
    }

    private fun attach(v: View, touchable: Boolean, rr: IntArray, done: (Boolean) -> Unit) {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        try {
            if (v.parent != null) wm.updateViewLayout(v, lp(rr, touchable)) else wm.addView(v, lp(rr, touchable))
            done(true)
        } catch (e: Exception) {
            done(false)
        }
    }

    private fun relayoutBox() {
        val v = boxView ?: return
        if (!boxAttached) return
        try { (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).updateViewLayout(v, lp(rect, true)) } catch (e: Exception) { }
    }

    private fun relayoutTrans() {
        val v = transView ?: return
        if (v.parent == null) return
        try { (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).updateViewLayout(v, lp(stripRect(v), false)) } catch (e: Exception) { }
    }

    private fun remove(v: View?) {
        if (v == null || v.parent == null) return
        try { (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v) } catch (e: Exception) { }
    }

    private fun detachBox() { remove(boxView); boxAttached = false }
    private fun detachTrans() { remove(transView); transAttached = false }
    private fun detachPoster() { ui.removeCallbacks(hidePosterRun); remove(posterView); posterAttached = false }

    private fun showTrans(ar: String) {
        val m = svc.mode
        shownText = ar
        if (m == "full" || m == "standby" || m == "prompt" || placing) return
        val v = transView ?: TransView(ctx).also { transView = it }
        v.style(sizeIdx, colorIdx, bgIdx, false)
        v.setText(ar)
        v.alpha = 1f
        attach(v, false, stripRect(v)) { transAttached = it }
    }

    private fun hideTrans() {
        shownText = ""
        detachTrans()
        transView?.setText("")
    }

    private fun showPoster(d: MovieData) {
        val m = svc.mode
        if (m == "full" || m == "standby" || m == "prompt" || placing) return
        val v = posterView ?: PosterView(ctx).also { posterView = it }
        v.data = d
        val r = intArrayOf((sw * 0.02f).toInt(), (sh * 0.14f).toInt(), (sw * 0.22f).toInt(), (sh * 0.80f).toInt())
        attach(v, false, r) { posterAttached = it }
        v.invalidate()
        ui.removeCallbacks(hidePosterRun)
        ui.postDelayed(hidePosterRun, 12000L)
    }
}
