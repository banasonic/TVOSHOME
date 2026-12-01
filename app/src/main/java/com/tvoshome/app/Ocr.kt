package com.tvoshome.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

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

    /** (text, mean confidence 0..100) or null when the engine is unavailable. */
    fun recognize(ctx: Context, list: List<String>, bmp: Bitmap): Pair<String, Int>? {
        if (!ensure(ctx, list)) return null            // a download is never done while holding the lock
        synchronized(lock) {
            val t = get(ctx, list) ?: return null
            lastUse = System.currentTimeMillis()
            return try {
                m("setImage", Bitmap::class.java).invoke(t, bmp)
                val txt = m("getUTF8Text").invoke(t) as? String ?: ""
                val conf = m("meanConfidence").invoke(t) as? Int ?: 0
                m("clear").invoke(t)
                Pair(txt.trim(), conf)
            } catch (e: Throwable) {
                status = "ocr error: " + e.javaClass.simpleName
                null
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
