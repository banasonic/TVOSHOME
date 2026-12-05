package com.tvoshome.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * On-device OCR (Tesseract, small "fast" models downloaded once). Used only when the text is not
 * available as real text elements (e.g. subtitles burned into a TV channel or video).
 */
object OcrEngine {
    private var api: Any? = null
    private var loaded = ""
    @Volatile var status = ""
    @Volatile var lastUse = 0L
    private val dlLock = Any()

    private val cls: Class<*>? by lazy {
        try { Class.forName("com.googlecode.tesseract.android.TessBaseAPI") } catch (e: Throwable) { null }
    }

    /** True when the OCR library was included in this build. */
    val available: Boolean get() = cls != null

    /** tess-two (Tesseract 3) needs the old traineddata files; Tesseract4Android uses the small "fast" ones. */
    private val legacy: Boolean by lazy { cls?.methods?.none { it.name == "recycle" } ?: false }

    private fun m(name: String, vararg p: Class<*>) = cls!!.getMethod(name, *p)

    /** Script models: one model reads every language written in that script (Serbian, Croatian, Hungarian, Albanian ... all Latin). */
    val PROFILES = listOf("Latin", "Hebrew", "Arabic", "Cyrillic", "Greek")

    /** Data files behind a script profile (old engine: the closest language packs). */
    fun files(profile: String): List<String> {
        if (!legacy) return listOf(profile)
        return when (profile) {
            "Latin" -> listOf("eng", "hrv", "hun", "sqi", "fra", "deu", "spa", "ita", "tur")
            "Hebrew" -> listOf("heb")
            "Arabic" -> listOf("ara")
            "Cyrillic" -> listOf("rus", "srp")
            else -> listOf("ell")
        }
    }

    private fun root(ctx: Context) = File(ctx.filesDir, "ocr")

    private fun dataUrl(name: String): String =
        if (legacy) "https://github.com/tesseract-ocr/tessdata/raw/3.04.00/" + name + ".traineddata"
        else if (name[0].isUpperCase()) "https://github.com/tesseract-ocr/tessdata_fast/raw/main/script/" + name + ".traineddata"
        else "https://github.com/tesseract-ocr/tessdata_fast/raw/main/" + name + ".traineddata"

    private fun download(url: String, dest: File): Boolean {
        val tmp = File(dest.parentFile, dest.name + ".part")
        return try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 10000
            c.readTimeout = 30000
            c.instanceFollowRedirects = true
            if (c.responseCode !in 200..299) { c.disconnect(); return false }
            c.inputStream.use { ins -> tmp.outputStream().use { out -> ins.copyTo(out) } }
            c.disconnect()
            if (tmp.length() < 50000L) { tmp.delete(); return false }
            tmp.renameTo(dest)
        } catch (e: Exception) {
            tmp.delete()
            false
        }
    }

    /** Downloads any missing language file. True when everything is on the device. */
    fun ensure(ctx: Context, list: List<String>): Boolean {
        if (!available) { status = "OCR library not included in this build"; return false }
        val dir = File(root(ctx), "tessdata")
        dir.mkdirs()
        var ok = true
        for (l in list) {
            val f = File(dir, l + ".traineddata")
            if (f.exists() && f.length() > 50000L) continue
            synchronized(dlLock) {
                if (!(f.exists() && f.length() > 50000L)) {
                    status = "downloading " + l
                    if (!download(dataUrl(l), f)) {
                        ok = false
                        status = "download failed: " + l
                    }
                }
            }
        }
        if (ok) status = "ready" + (if (legacy) " (legacy engine)" else "")
        return ok
    }

    private val lock = Any()

    /** The caller holds [lock]. */
    private fun get(ctx: Context, list: List<String>): Any? {
        val key = list.joinToString("+")
        val a = api
        if (a != null && loaded == key) return a
        releaseLocked()
        return try {
            val t = cls!!.getDeclaredConstructor().newInstance()
            val ok = m("init", String::class.java, String::class.java).invoke(t, root(ctx).absolutePath, key) as? Boolean ?: false
            if (!ok) {
                try { m(if (legacy) "end" else "recycle").invoke(t) } catch (e: Throwable) { }
                status = "init failed"
                null
            } else {
                try { m("setPageSegMode", Integer.TYPE).invoke(t, 6) } catch (e: Throwable) { }
                // the picture is already black text on white: skipping the extra "inverted" pass saves time
                try { m("setVariable", String::class.java, String::class.java).invoke(t, "tessedit_do_invert", "0") } catch (e: Throwable) { }
                api = t
                loaded = key
                t
            }
        } catch (e: Throwable) {
            status = "engine error: " + e.javaClass.simpleName
            null
        }
    }

    private fun releaseLocked() {
        val a = api
        if (a != null) try { m(if (legacy) "end" else "recycle").invoke(a) } catch (e: Throwable) { }
        api = null
        loaded = ""
    }

    /** May wait for a running read: never call it from the UI thread. */
    fun release() {
        synchronized(lock) { releaseLocked() }
    }

    /** A read that runs longer than this is cancelled: a slow read of a noisy picture must never block the next sentences. */
    private const val MAX_READ_MS = 8000L
    private val watchdog = Executors.newSingleThreadScheduledExecutor { r ->
        val t = Thread(r, "ocr-watchdog")
        t.isDaemon = true
        t
    }

    /** (text, mean confidence 0..100) or null when the engine is unavailable. */
    fun recognize(ctx: Context, list: List<String>, bmp: Bitmap): Pair<String, Int>? {
        if (!ensure(ctx, list)) return null            // a download is never done while holding the lock
        synchronized(lock) {
            val t = get(ctx, list) ?: return null
            lastUse = System.currentTimeMillis()
            val cancelled = AtomicBoolean(false)
            val stopper = try {
                watchdog.schedule(Runnable {
                    cancelled.set(true)
                    try { m("stop").invoke(t) } catch (e: Throwable) { }
                }, MAX_READ_MS, TimeUnit.MILLISECONDS)
            } catch (e: Throwable) { null }
            try {
                m("setImage", Bitmap::class.java).invoke(t, bmp)
                val txt = m("getUTF8Text").invoke(t) as? String ?: ""
                val conf = m("meanConfidence").invoke(t) as? Int ?: 0
                m("clear").invoke(t)
                if (cancelled.get()) { status = "ocr timeout (>8s)"; releaseLocked(); return null }      // cancelled read: start again from a fresh engine
                return Pair(txt.trim(), conf)
            } catch (e: Throwable) {
                status = "ocr error: " + e.javaClass.simpleName
                if (cancelled.get()) releaseLocked()
                return null
            } finally {
                stopper?.cancel(false)
            }
        }
    }
}

/**
 * Fast reader for Latin text (Google ML Kit, bundled model, works offline). Tesseract needs 20-40 s per subtitle on a weak TV
 * box; this needs a fraction of a second. Used through reflection, so a build without the library simply keeps Tesseract.
 */
object MlKitOcr {
    @Volatile var status = ""
    @Volatile private var broken = false
    private var fails = 0
    private var client: Any? = null
    private val lock = Any()

    private val present: Boolean by lazy {
        try {
            Class.forName("com.google.mlkit.vision.text.TextRecognition")
            Class.forName("com.google.mlkit.vision.text.latin.TextRecognizerOptions")
            Class.forName("com.google.android.gms.tasks.Tasks")
            true
        } catch (e: Throwable) { false }
    }

    val available: Boolean get() = present && !broken

    /** The text of the picture ("" = nothing found) or null when the reader is not usable (then Tesseract is used). */
    fun read(bmp: Bitmap): String? {
        if (!available) return null
        synchronized(lock) {
            try {
                var c = client
                if (c == null) {
                    val opts = Class.forName("com.google.mlkit.vision.text.latin.TextRecognizerOptions").getField("DEFAULT_OPTIONS").get(null)
                    val ifc = Class.forName("com.google.mlkit.vision.text.TextRecognizerOptionsInterface")
                    c = Class.forName("com.google.mlkit.vision.text.TextRecognition").getMethod("getClient", ifc).invoke(null, opts)
                    client = c
                }
                val inCls = Class.forName("com.google.mlkit.vision.common.InputImage")
                val img = inCls.getMethod("fromBitmap", Bitmap::class.java, Integer.TYPE).invoke(null, bmp, 0)
                val task = Class.forName("com.google.mlkit.vision.text.TextRecognizer").getMethod("process", inCls).invoke(c, img)
                val res = Class.forName("com.google.android.gms.tasks.Tasks")
                    .getMethod("await", Class.forName("com.google.android.gms.tasks.Task"), java.lang.Long.TYPE, TimeUnit::class.java)
                    .invoke(null, task, 10L, TimeUnit.SECONDS)
                val txt = Class.forName("com.google.mlkit.vision.text.Text").getMethod("getText").invoke(res) as? String ?: ""
                fails = 0
                status = "ML Kit ok"
                return txt.trim()
            } catch (e: Throwable) {
                val cause = if (e is java.lang.reflect.InvocationTargetException) (e.targetException ?: e) else e
                status = "ML Kit error: " + cause.javaClass.simpleName + " " + (cause.message ?: "").take(60)
                fails++
                if (fails >= 3) broken = true          // unusable on this device: Tesseract is used from now on
                return null
            }
        }
    }
}

/** Cheap image helpers for the OCR path. */
object OcrPrep {
    private fun luma(p: Int): Int = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 151 + (p and 0xFF) * 28) shr 8

    fun clampRect(f: Bitmap, r: Rect): Rect {
        val x0 = r.left.coerceIn(0, f.width - 1)
        val y0 = r.top.coerceIn(0, f.height - 1)
        val x1 = r.right.coerceIn(x0 + 1, f.width)
        val y1 = r.bottom.coerceIn(y0 + 1, f.height)
        return Rect(x0, y0, x1, y1)
    }

    /** 24x6 grid of brightness samples: used to skip OCR when the picture in the box did not change. */
    fun sig(f: Bitmap, r0: Rect): IntArray {
        val r = clampRect(f, r0)
        val out = IntArray(24 * 6)
        for (gy in 0 until 6) for (gx in 0 until 24) {
            val x = r.left + (r.width() * (gx * 2 + 1)) / 48
            val y = r.top + (r.height() * (gy * 2 + 1)) / 12
            out[gy * 24 + gx] = luma(f.getPixel(x.coerceIn(0, f.width - 1), y.coerceIn(0, f.height - 1)))
        }
        return out
    }

    fun diff(a: IntArray, b: IntArray): Int {
        var s = 0
        for (i in a.indices) s += Math.abs(a[i] - b[i])
        return s / a.size
    }

    fun avgLuma(f: Bitmap, r: Rect): Int {
        val g = sig(f, r)
        var s = 0
        for (v in g) s += v
        return s / g.size
    }

    class Gray(val px: IntArray, val w: Int, val h: Int)

    /** The box as a brightness image (at most 1100 px wide). */
    fun gray(frame: Bitmap, r0: Rect): Gray? {
        val r = clampRect(frame, r0)
        val w = r.width()
        val h = r.height()
        if (w < 20 || h < 12) return null
        val crop = Bitmap.createBitmap(frame, r.left, r.top, w, h)
        val scale = if (w > 1100) 1100f / w else 1f
        val sw = maxOf(8, (w * scale).toInt())
        val sh = maxOf(8, (h * scale).toInt())
        val sc = if (scale != 1f) Bitmap.createScaledBitmap(crop, sw, sh, true) else crop
        val px = IntArray(sw * sh)
        sc.getPixels(px, 0, sw, 0, 0, sw, sh)
        if (sc !== crop) sc.recycle()
        crop.recycle()
        for (i in px.indices) px[i] = luma(px[i])
        return Gray(px, sw, sh)
    }

    /**
     * Text pixels as black on white. mode 0: automatic (the smaller of the two brightness groups is the text, so light
     * text on dark video and dark text on a light background both work); 1: darker than its surroundings; 2: brighter
     * than its surroundings (these two cope with gradients and mid-tone text). Null when the box has no plausible text.
     */
    fun binarize(g: Gray, mode: Int): Bitmap? {
        val w = g.w
        val h = g.h
        val n = w * h
        val src = g.px
        val text = BooleanArray(n)
        var cnt = 0
        if (mode == 0) {
            val hist = IntArray(256)
            for (v in src) hist[v]++
            var sum = 0L
            for (i in 0..255) sum += i.toLong() * hist[i]
            var wB = 0L
            var sumB = 0L
            var best = 0.0
            var thr = 128
            for (t in 0..255) {
                wB += hist[t]
                if (wB == 0L) continue
                val wF = n - wB
                if (wF == 0L) break
                sumB += t.toLong() * hist[t]
                val mB = sumB.toDouble() / wB
                val mF = (sum - sumB).toDouble() / wF
                val between = wB.toDouble() * wF * (mB - mF) * (mB - mF)
                if (between > best) { best = between; thr = t }
            }
            var below = 0
            for (v in src) if (v <= thr) below++
            val darkIsText = below * 2 <= n
            for (i in 0 until n) {
                val t = if (darkIsText) src[i] <= thr else src[i] > thr
                text[i] = t
                if (t) cnt++
            }
        } else {
            val iw = w + 1
            val integ = IntArray(iw * (h + 1))
            for (y in 0 until h) {
                var row = 0
                for (x in 0 until w) {
                    row += src[y * w + x]
                    integ[(y + 1) * iw + x + 1] = integ[y * iw + x + 1] + row
                }
            }
            val r = maxOf(8, minOf(h / 3, 30))
            for (y in 0 until h) {
                val y0 = maxOf(0, y - r)
                val y1 = minOf(h, y + r + 1)
                for (x in 0 until w) {
                    val x0 = maxOf(0, x - r)
                    val x1 = minOf(w, x + r + 1)
                    val s = integ[y1 * iw + x1] - integ[y0 * iw + x1] - integ[y1 * iw + x0] + integ[y0 * iw + x0]
                    val mean = s / ((x1 - x0) * (y1 - y0))
                    val v = src[y * w + x]
                    val t = if (mode == 1) v < mean - 14 else v > mean + 22
                    text[y * w + x] = t
                    if (t) cnt++
                }
            }
        }
        val frac = cnt.toFloat() / n
        if (frac < 0.004f || frac > 0.32f) return null
        // keep only the rows / columns that really hold text: a smaller image is read much faster
        val rowC = IntArray(h)
        val colC = IntArray(w)
        for (y in 0 until h) for (x in 0 until w) if (text[y * w + x]) { rowC[y]++; colC[x]++ }
        val minRow = maxOf(2, w / 250)
        val minCol = maxOf(1, h / 60)
        var y0 = 0
        while (y0 < h && rowC[y0] < minRow) y0++
        var y1 = h - 1
        while (y1 > y0 && rowC[y1] < minRow) y1--
        var x0 = 0
        while (x0 < w && colC[x0] < minCol) x0++
        var x1 = w - 1
        while (x1 > x0 && colC[x1] < minCol) x1--
        val cw = x1 - x0 + 1
        val ch = y1 - y0 + 1
        if (cw < 16 || ch < 8) return null
        val pad = 8
        val sub = IntArray(cw * ch)
        for (y in 0 until ch) for (x in 0 until cw) sub[y * cw + x] = if (text[(y0 + y) * w + x0 + x]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        var out = Bitmap.createBitmap(cw + pad * 2, ch + pad * 2, Bitmap.Config.ARGB_8888)
        out.eraseColor(0xFFFFFFFF.toInt())
        out.setPixels(sub, 0, cw, pad, pad, cw, ch)
        if (ch < 28) {                       // very small text reads badly: enlarge it
            val big = Bitmap.createScaledBitmap(out, out.width * 2, out.height * 2, true)
            out.recycle()
            out = big
        }
        return out
    }

    // ---------------------------------------------------------------- subtitles with an outline (the usual TV subtitle)

    /** Smallest value in a (2r+1) x (2r+1) window around every pixel. */
    private fun minFilter(src: IntArray, w: Int, h: Int, r: Int): IntArray {
        val tmp = IntArray(w * h)
        val out = IntArray(w * h)
        for (y in 0 until h) {
            val o = y * w
            for (x in 0 until w) {
                val a = maxOf(0, x - r)
                val b = minOf(w - 1, x + r)
                var mn = 255
                for (i in a..b) { val v = src[o + i]; if (v < mn) mn = v }
                tmp[o + x] = mn
            }
        }
        for (y in 0 until h) {
            val a = maxOf(0, y - r)
            val b = minOf(h - 1, y + r)
            for (x in 0 until w) {
                var mn = 255
                for (j in a..b) { val v = tmp[j * w + x]; if (v < mn) mn = v }
                out[y * w + x] = mn
            }
        }
        return out
    }

    /**
     * Keeps only the pieces of [text] that look like letters of one or two lines: a plausible size, sitting on the same
     * lines. Video noise, bright patches and edges of the picture are dropped. Null when nothing like text remains.
     */
    private fun keepTextShapes(text: BooleanArray, w: Int, h: Int): BooleanArray? {
        val n = w * h
        val maxC = 1500
        val lab = IntArray(n)
        val stack = IntArray(n)
        val minX = IntArray(maxC + 1)
        val maxX = IntArray(maxC + 1)
        val minY = IntArray(maxC + 1)
        val maxY = IntArray(maxC + 1)
        val area = IntArray(maxC + 1)
        var cnt = 0
        for (i in 0 until n) {
            if (!text[i] || lab[i] != 0) continue
            cnt++
            if (cnt > maxC) return null                 // thousands of specks: noise, not text
            var sp = 0
            stack[sp++] = i
            lab[i] = cnt
            var x0 = w
            var x1 = 0
            var y0 = h
            var y1 = 0
            var a = 0
            while (sp > 0) {
                val p = stack[--sp]
                val py = p / w
                val px = p - py * w
                a++
                if (px < x0) x0 = px
                if (px > x1) x1 = px
                if (py < y0) y0 = py
                if (py > y1) y1 = py
                for (dy in -1..1) {
                    val ny = py + dy
                    if (ny < 0 || ny >= h) continue
                    for (dx in -1..1) {
                        val nx = px + dx
                        if (nx < 0 || nx >= w) continue
                        val q = ny * w + nx
                        if (text[q] && lab[q] == 0) { lab[q] = cnt; stack[sp++] = q }
                    }
                }
            }
            minX[cnt] = x0; maxX[cnt] = x1; minY[cnt] = y0; maxY[cnt] = y1; area[cnt] = a
        }
        if (cnt == 0) return null
        val ok = BooleanArray(cnt + 1)
        val hs = IntArray(cnt)
        var nc = 0
        var total = 0
        for (c in 1..cnt) {
            total += area[c]
            val bh = maxY[c] - minY[c] + 1
            val bw = maxX[c] - minX[c] + 1
            if (area[c] < 10 || bh < 8 || bh >= h - 1 || bw * 2 > w) continue
            if (area[c] * 10 > bw * bh * 9 && bw > 3 * bh) continue        // a solid bar, not a letter
            ok[c] = true
            hs[nc++] = bh
        }
        if (nc < 3) return null
        java.util.Arrays.sort(hs, 0, nc)
        val ref = hs[(nc * 3) / 4]                                          // typical letter height
        val tall = (1..cnt).filter { ok[it] && (maxY[it] - minY[it] + 1) * 10 >= ref * 6 }.sortedBy { minY[it] }
        if (tall.size < 3) return null
        val ly0 = ArrayList<Int>()
        val ly1 = ArrayList<Int>()
        for (c in tall) {
            if (ly0.isNotEmpty() && minY[c] <= ly1[ly1.size - 1] + ref * 3 / 10) {
                if (maxY[c] > ly1[ly1.size - 1]) ly1[ly1.size - 1] = maxY[c]
            } else { ly0.add(minY[c]); ly1.add(maxY[c]) }
        }
        val ext = ref * 35 / 100
        val keep = BooleanArray(cnt + 1)
        var kept = 0
        var kc = 0
        for (c in 1..cnt) {
            if (!ok[c]) continue
            if ((maxY[c] - minY[c] + 1) * 10 > ref * 18) continue
            val cy2 = minY[c] + maxY[c]
            var inLine = false
            for (k in ly0.indices) if (cy2 >= 2 * (ly0[k] - ext) && cy2 <= 2 * (ly1[k] + ext)) { inLine = true; break }
            if (inLine) { keep[c] = true; kept += area[c]; kc++ }
        }
        if (kc < 3 || kept * 100 < total * 35) return null
        // small marks that sit on a text line: dots of i / j, carons and accents (š ž č ć ë ç), commas, full stops
        for (c in 1..cnt) {
            if (keep[c]) continue
            val bh = maxY[c] - minY[c] + 1
            if (area[c] < 3 || bh * 10 >= ref * 6 || bh >= h - 1) continue
            val cy2 = minY[c] + maxY[c]
            for (k in ly0.indices) if (cy2 >= 2 * (ly0[k] - ext) && cy2 <= 2 * (ly1[k] + ext)) { keep[c] = true; break }
        }
        val out = BooleanArray(n)
        for (i in 0 until n) { val l = lab[i]; if (l > 0 && keep[l]) out[i] = true }
        return out
    }

    /**
     * Subtitle text the way TV channels draw it: bright letters with a dark edge (or, with [darkText], dark letters with a
     * light edge). Only bright pixels that touch a clearly darker neighbour count, so the video behind the subtitle
     * (faces, lights, walls) is ignored and the picture sent to the OCR contains just the letters, black on white. A box
     * with no subtitle gives null, and then no OCR work is done at all.
     */
    fun outline(g: Gray, darkText: Boolean): Bitmap? {
        val w = g.w
        val h = g.h
        val n = w * h
        if (w < 40 || h < 16) return null
        val x = IntArray(n)
        val src = g.px
        if (darkText) { for (i in 0 until n) x[i] = 255 - src[i] } else System.arraycopy(src, 0, x, 0, n)
        val r = minOf(6, maxOf(3, Math.round(h / 45f)))
        val mn = minFilter(x, w, h, r)
        val fill = BooleanArray(n)
        var cnt = 0
        for (i in 0 until n) if (x[i] >= 165 && x[i] - mn[i] >= 90) { fill[i] = true; cnt++ }
        val frac = cnt.toFloat() / n
        if (frac < 0.003f || frac > 0.30f) return null
        val m = keepTextShapes(fill, w, h) ?: return null
        var x0 = w
        var x1 = -1
        var y0 = h
        var y1 = -1
        for (y in 0 until h) for (xx in 0 until w) if (m[y * w + xx]) {
            if (xx < x0) x0 = xx
            if (xx > x1) x1 = xx
            if (y < y0) y0 = y
            if (y > y1) y1 = y
        }
        if (x1 < 0) return null
        val cw = x1 - x0 + 1
        val ch = y1 - y0 + 1
        if (cw < 16 || ch < 8) return null
        val pad = 8
        val ow = cw + pad * 2
        val oh = ch + pad * 2
        val px = IntArray(ow * oh)
        java.util.Arrays.fill(px, -1)                       // white
        for (y in y0..y1) for (xx in x0..x1) {
            var near = false
            for (dy in -1..1) {
                val ny = y + dy
                if (ny < 0 || ny >= h) continue
                for (dx in -1..1) {
                    val nx = xx + dx
                    if (nx < 0 || nx >= w) continue
                    if (m[ny * w + nx]) { near = true; break }
                }
                if (near) break
            }
            if (near) {
                val v = 255 - x[y * w + xx].coerceIn(0, 255)        // letters dark, their edge light: smooth like a scan
                px[(y - y0 + pad) * ow + (xx - x0 + pad)] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        var out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, ow, 0, 0, ow, oh)
        if (ch < 28) {                                      // very small text reads badly: enlarge it
            val big = Bitmap.createScaledBitmap(out, out.width * 2, out.height * 2, true)
            out.recycle()
            out = big
        }
        return out
    }

    private val EDGE_PUNCT = ".,!?'’\"-–—:;()…¿¡“”«»"
    private val LATIN_VOWELS = "aeiouyàáâãäåæèéêëìíîïòóôõöøùúûüýœăąęėįőűāēīōū"
    private val CYR_VOWELS = "аеиоуяюэыіјєёїѝ"

    /**
     * Is this really text of the given script (Latin, Cyrillic ...) and not a noise read? Tesseract reports a "confidence"
     * of about 60 even for rubbish, so the words themselves are checked: mostly letters of the right script, words that
     * have vowels, no letter/digit mixes, no capitals inside a word, no stray punctuation.
     */
    fun plausible(text: String, script: String, strict: Boolean = true): Boolean {
        var flat = 0
        var letters = 0
        var right = 0
        var odd = 0
        for (ch in text) {
            if (ch.isWhitespace()) continue
            flat++
            if (ch.isLetter()) {
                letters++
                if (Character.UnicodeScript.of(ch.code).name.equals(script, ignoreCase = true)) right++
            } else if (!ch.isDigit() && EDGE_PUNCT.indexOf(ch) < 0) odd++
        }
        if (letters < 2 || letters * 10 < flat * 7 || right * 10 < letters * 9 || odd * 100 > flat * 8) return false
        val check = script == "Latin" || script == "Cyrillic"
        val vowels = if (script == "Cyrillic") CYR_VOWELS else LATIN_VOWELS
        var total = 0
        var bad = 0
        var hasWord = !check
        for (tok in text.split(Regex("\\s+"))) {
            if (tok.isEmpty()) continue
            val core = tok.trim { EDGE_PUNCT.indexOf(it) >= 0 }
            if (core.isEmpty()) {
                if (tok == "-" || tok == "–" || tok == "—") continue
                total++; bad++
                continue
            }
            var nl = 0
            for (ch in core) if (ch.isLetter()) nl++
            if (nl < 2) continue
            total++
            val low = core.lowercase()
            var hasV = false
            for (ch in low) if (vowels.indexOf(ch) >= 0) { hasV = true; break }
            if (hasV) hasWord = true
            var isBad = check && !hasV && low.length >= 3
            var apos = 0
            for (i in 0 until core.length) {
                val ch = core[i]
                if (ch.isDigit()) isBad = true
                if (i > 0 && i < core.length - 1 && core[i - 1].isLetter() && core[i + 1].isLetter()) {
                    if (ch == '-' || ch == '–' || ch == '—' || ch == '.' || ch == ',') isBad = true
                    if (ch == '\'' || ch == '’') apos++
                }
                if (i > 0 && ch.isUpperCase() && core[i - 1].isLetter() && core[i - 1].isLowerCase()) isBad = true
            }
            if (apos >= 2) isBad = true
            if (isBad) bad++
        }
        if (!hasWord || total == 0) return false
        if (!strict) return true                    // lenient: real words, whatever the small reading mistakes
        return bad * 3 <= total
    }

    /** Compatibility: gray + binarize in one step. */
    fun prepare(frame: Bitmap, r0: Rect, mode: Int): Bitmap? {
        val g = gray(frame, r0) ?: return null
        return binarize(g, mode)
    }

    /** 48x12 grid of how much of each cell is text: tells whether the TEXT in the box changed (not the video behind it). */
    fun maskSig(b: Bitmap): ByteArray {
        val w = b.width
        val h = b.height
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        val out = ByteArray(48 * 12)
        for (gy in 0 until 12) {
            val y0 = gy * h / 12
            val y1 = maxOf(y0 + 1, (gy + 1) * h / 12)
            for (gx in 0 until 48) {
                val x0 = gx * w / 48
                val x1 = maxOf(x0 + 1, (gx + 1) * w / 48)
                var black = 0
                var all = 0
                for (y in y0 until minOf(y1, h)) for (x in x0 until minOf(x1, w)) {
                    all++
                    if ((px[y * w + x] and 0xFF) < 128) black++
                }
                out[gy * 48 + gx] = (if (all == 0) 0 else black * 255 / all).toByte()
            }
        }
        return out
    }

    fun maskDiff(a: ByteArray, b: ByteArray): Int {
        var s = 0
        for (i in a.indices) s += Math.abs((a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF))
        return s / a.size
    }

    /** Drops lines that are mostly noise. */
    fun clean(raw: String): String {
        val sb = StringBuilder()
        for (line in raw.split('\n')) {
            val t = line.trim()
            if (t.length < 2) continue
            var letters = 0
            for (ch in t) if (ch.isLetter()) letters++
            if (letters < 2 || letters * 10 < t.length * 5) continue
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(t)
        }
        return sb.toString()
    }
}
