package com.aniliberty.tracker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.math.abs

object ImageLoader {
    private const val USER_AGENT = "LainyAnimeTracker/1.7.11"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(3)
    // Dedicated download queue (4 workers) for calendar posters
    val calendarPool: java.util.concurrent.ExecutorService = Executors.newFixedThreadPool(4)

    private val memCache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 1024L / 8L).toInt().coerceAtMost(12 * 1024)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    fun isMissingOr404Url(url: String?): Boolean {
        val lower = url?.trim()?.lowercase() ?: return true
        if (lower.isEmpty()) return true
        return lower.contains("missing_original") ||
            lower.contains("missing_preview") ||
            lower.contains("missing_x96") ||
            lower.contains("missing_x48") ||
            lower.contains("missing_main") ||
            lower.contains("/assets/globals/missing") ||
            lower.contains("/404.") ||
            lower.contains("/404?") ||
            lower.contains("not_found") ||
            lower.contains("not-found") ||
            lower.contains("no_image") ||
            lower.contains("no-image")
    }

    fun isInvalidOr404ImageBytes(bytes: ByteArray): Boolean {
        if (bytes.size < 1024 || bytes.size > 8 * 1024 * 1024) return true
        val headLen = bytes.size.coerceAtMost(512)
        val head = String(bytes, 0, headLen, Charsets.UTF_8)
        val trimmed = head.trimStart()
        if (trimmed.startsWith("<") || trimmed.startsWith("{")) return true
        val lowerHead = head.lowercase()
        if (lowerHead.contains("<!doctype") ||
            lowerHead.contains("<html") ||
            lowerHead.contains("404 not found") ||
            lowerHead.contains("<svg")
        ) {
            return true
        }

        val bmp = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Exception) {
            null
        } ?: return true

        val w = bmp.width
        val h = bmp.height
        if (w < 24 || h < 24) {
            bmp.recycle()
            return true
        }

        var isStub = false
        if (bytes.size < 25_000) {
            val stepX = (w / 24).coerceAtLeast(1)
            val stepY = (h / 24).coerceAtLeast(1)
            var total = 0
            var gray = 0
            val bins = HashMap<Int, Int>()
            val samples = ArrayList<Int>(625)

            var y = 0
            while (y < h) {
                var x = 0
                while (x < w) {
                    val c = bmp.getPixel(x, y)
                    val r = Color.red(c)
                    val g = Color.green(c)
                    val b = Color.blue(c)
                    total++
                    val maxC = maxOf(r, g, b)
                    val minC = minOf(r, g, b)
                    if (maxC - minC <= 10) gray++
                    val key = ((r / 16) shl 8) or ((g / 16) shl 4) or (b / 16)
                    bins[key] = (bins[key] ?: 0) + 1
                    samples.add(c)
                    x += stepX
                }
                y += stepY
            }

            if (total > 0) {
                val bestBin = bins.maxByOrNull { it.value }?.key ?: 0
                val tr = (((bestBin ushr 8) and 0xF) * 16 + 8).coerceAtMost(255)
                val tg = (((bestBin ushr 4) and 0xF) * 16 + 8).coerceAtMost(255)
                val tb = ((bestBin and 0xF) * 16 + 8).coerceAtMost(255)
                var nearDom = 0
                for (c in samples) {
                    if (abs(Color.red(c) - tr) <= 16 &&
                        abs(Color.green(c) - tg) <= 16 &&
                        abs(Color.blue(c) - tb) <= 16
                    ) {
                        nearDom++
                    }
                }

                val corner = bmp.getPixel(0, 0)
                val cr = Color.red(corner)
                val cg = Color.green(corner)
                val cb = Color.blue(corner)
                var borderTotal = 0
                var borderSame = 0
                var bx = 0
                while (bx < w) {
                    for (by in intArrayOf(0, h - 1)) {
                        val bp = bmp.getPixel(bx, by)
                        borderTotal++
                        if (abs(Color.red(bp) - cr) <= 12 &&
                            abs(Color.green(bp) - cg) <= 12 &&
                            abs(Color.blue(bp) - cb) <= 12
                        ) {
                            borderSame++
                        }
                    }
                    bx += (w / 16).coerceAtLeast(1)
                }
                var by = 0
                while (by < h) {
                    for (bx2 in intArrayOf(0, w - 1)) {
                        val bp = bmp.getPixel(bx2, by)
                        borderTotal++
                        if (abs(Color.red(bp) - cr) <= 12 &&
                            abs(Color.green(bp) - cg) <= 12 &&
                            abs(Color.blue(bp) - cb) <= 12
                        ) {
                            borderSame++
                        }
                    }
                    by += (h / 16).coerceAtLeast(1)
                }

                val grayRatio = gray.toFloat() / total.toFloat()
                val domRatio = nearDom.toFloat() / total.toFloat()
                val borderRatio = if (borderTotal > 0) borderSame.toFloat() / borderTotal.toFloat() else 0f
                if (grayRatio >= 0.96f && domRatio >= 0.78f && borderRatio >= 0.92f) {
                    isStub = true
                }
            }
        }
        bmp.recycle()
        return isStub
    }

    fun cleanupCache(context: Context) {
        val appCtx = context.applicationContext
        pool.execute {
            try {
                val dir = File(appCtx.cacheDir, "covers_cache")
                val files = dir.listFiles() ?: return@execute
                for (f in files) {
                    if (!f.isFile) continue
                    val invalid = try {
                        isInvalidOr404ImageBytes(f.readBytes())
                    } catch (_: Exception) {
                        true
                    }
                    if (invalid) {
                        try { f.delete() } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun swapShikimoriMirror(url: String): String? = when {
        url.contains("shikimori.one") -> url
            .replace("https://shikimori.one/", "https://shikimori.io/")
            .replace("http://shikimori.one/", "https://shikimori.io/")
        url.contains("shikimori.io") -> url
            .replace("https://shikimori.io/", "https://shikimori.one/")
            .replace("http://shikimori.io/", "https://shikimori.one/")
        else -> null
    }

    private fun buildCoverFallbackUrls(primaryUrl: String?, extraFallbackUrl: String?): List<String> {
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        fun pushUrl(u: String?) {
            val t = u?.trim().orEmpty()
            if (t.isNotEmpty() && !t.startsWith("fallback:") && !isMissingOr404Url(t) && seen.add(t)) {
                out.add(t)
            }
        }
        val seeds = ArrayList<String>(2)
        if (!primaryUrl.isNullOrBlank() && !primaryUrl.startsWith("fallback:") && !isMissingOr404Url(primaryUrl)) {
            seeds.add(primaryUrl.trim())
        }
        if (!extraFallbackUrl.isNullOrBlank() && !extraFallbackUrl.startsWith("fallback:") && !isMissingOr404Url(extraFallbackUrl)) {
            seeds.add(extraFallbackUrl.trim())
        }
        for (s in seeds) {
            pushUrl(s)
            pushUrl(swapShikimoriMirror(s))
        }
        for (s in seeds) {
            val variants = when {
                s.contains("/system/animes/original/") -> listOf(
                    s.replace("/system/animes/original/", "/system/animes/preview/"),
                    s.replace("/system/animes/original/", "/system/animes/x96/")
                )
                s.contains("/system/animes/preview/") -> listOf(
                    s.replace("/system/animes/preview/", "/system/animes/original/"),
                    s.replace("/system/animes/preview/", "/system/animes/x96/")
                )
                else -> emptyList()
            }
            for (v in variants) {
                pushUrl(v)
                pushUrl(swapShikimoriMirror(v))
            }
        }
        return out
    }

    private fun createPlaceholderBitmap(title: String?, isThumb: Boolean): Bitmap {
        val w = if (isThumb) 120 else 280
        val h = if (isThumb) 168 else 420
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val t = title?.trim().orEmpty()
        val hash = t.fold(0) { acc, c -> acc * 31 + c.code }
        val (topColor, botColor, accentColor) = when (((hash % 3) + 3) % 3) {
            0 -> Triple(Color.rgb(16, 36, 54), Color.rgb(12, 18, 30), Color.rgb(0, 229, 255))
            1 -> Triple(Color.rgb(42, 20, 62), Color.rgb(16, 14, 28), Color.rgb(213, 0, 249))
            else -> Triple(Color.rgb(56, 20, 46), Color.rgb(18, 14, 26), Color.rgb(255, 64, 129))
        }
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, 0f, h.toFloat(), topColor, botColor, Shader.TileMode.CLAMP)
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = if (isThumb) 3f else 4f
            color = Color.argb(95, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        }
        canvas.drawRoundRect(RectF(2f, 2f, w - 2f, h - 2f), if (isThumb) 8f else 16f, if (isThumb) 8f else 16f, borderPaint)

        val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(36, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        }
        val cy = if (isThumb) h * 0.5f else h * 0.46f
        canvas.drawCircle(w * 0.5f, cy, w * 0.28f, circlePaint)

        val initial = t.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "★"
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            textSize = if (isThumb) h * 0.36f else h * 0.28f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val fm = textPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) / 2f
        canvas.drawText(initial, w * 0.5f, baseline, textPaint)

        if (!isThumb) {
            val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(155, 165, 185)
                textSize = 22f
                textAlign = Paint.Align.CENTER
            }
            canvas.drawText("Нет обложки", w * 0.5f, h - 36f, subPaint)
        }
        return bmp
    }

    private fun tryDownloadValidImage(candidateUrl: String): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(candidateUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 6000
                readTimeout = 10000
                setRequestProperty("User-Agent", USER_AGENT)
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val finalUrl = conn.url?.toString()
            if (isMissingOr404Url(finalUrl)) return null
            val ct = conn.contentType?.lowercase() ?: return null
            if (!ct.startsWith("image/") || ct.contains("svg")) return null
            val downloaded = conn.inputStream.use { it.readBytes() }
            if (isInvalidOr404ImageBytes(downloaded)) return null
            downloaded
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun cacheFile(context: Context, key: String, shikimoriId: Long? = null, isThumb: Boolean = false): File {
        val dir = File(context.cacheDir, "covers_cache")
        if (!dir.exists()) dir.mkdirs()
        if (shikimoriId != null && shikimoriId > 0L) {
            val suffix = if (isThumb) "_thumb" else ""
            return File(dir, "${shikimoriId}${suffix}.jpg")
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        val name = digest.joinToString("") { "%02x".format(it) }.take(32)
        val suffix = if (isThumb) "_thumb" else ""
        return File(dir, "$name$suffix.jpg")
    }

    fun invalidate(context: Context, url: String?, shikimoriId: Long? = null) {
        if (!url.isNullOrBlank()) {
            memCache.remove(url)
            try { cacheFile(context, url, null, false).delete() } catch (_: Exception) {}
            try { cacheFile(context, url, null, true).delete() } catch (_: Exception) {}
        }
        if (shikimoriId != null && shikimoriId > 0L) {
            try { cacheFile(context, "", shikimoriId, false).delete() } catch (_: Exception) {}
            try { cacheFile(context, "", shikimoriId, true).delete() } catch (_: Exception) {}
        }
    }

    fun loadInto(
        context: Context,
        url: String?,
        imageView: ImageView,
        maxWidthPx: Int = 420,
        shikimoriId: Long? = null,
        isThumb: Boolean = false,
        forceRefresh: Boolean = false,
        fallbackUrl: String? = null,
        title: String? = null,
        englishTitle: String? = null,
        year: Int? = null,
        executor: java.util.concurrent.Executor = pool
    ) {
        val cleanUrl = url?.trim()?.takeIf { it.isNotEmpty() && !isMissingOr404Url(it) }
        val tagKey = cleanUrl ?: if (!title.isNullOrBlank()) "fallback:${title.trim()}" else ""
        imageView.tag = tagKey
        if (tagKey.isEmpty()) {
            imageView.setImageBitmap(createPlaceholderBitmap(title, isThumb))
            return
        }

        if (!forceRefresh) {
            val cached = memCache.get(tagKey)
            if (cached != null) {
                imageView.setImageBitmap(cached)
                return
            }
        } else {
            memCache.remove(tagKey)
        }

        imageView.setImageBitmap(null)
        val appCtx = context.applicationContext

        executor.execute {
            val file = cacheFile(appCtx, tagKey, shikimoriId, isThumb)
            var bytes: ByteArray? = if (!forceRefresh && file.exists()) {
                val diskBytes = try { file.readBytes() } catch (_: Exception) { null }
                if (diskBytes != null && !isInvalidOr404ImageBytes(diskBytes)) {
                    diskBytes
                } else {
                    try { file.delete() } catch (_: Exception) {}
                    null
                }
            } else null

            if (bytes == null) {
                val candidates = buildCoverFallbackUrls(cleanUrl, fallbackUrl)
                for (candidateUrl in candidates) {
                    val downloaded = tryDownloadValidImage(candidateUrl)
                    if (downloaded != null) {
                        bytes = downloaded
                        try { file.writeBytes(downloaded) } catch (_: Exception) {}
                        break
                    }
                }
            }

            if (bytes == null && !title.isNullOrBlank()) {
                val alreadyAl = cleanUrl?.lowercase()?.let {
                    it.contains("aniliberty") || it.contains("anilibria")
                } ?: false
                if (!alreadyAl) {
                    val alUrls = AnimeApi.findAniLibertyPosterFallback(title, englishTitle, year)
                    for (alUrl in alUrls) {
                        val downloaded = tryDownloadValidImage(alUrl)
                        if (downloaded != null) {
                            bytes = downloaded
                            try { file.writeBytes(downloaded) } catch (_: Exception) {}
                            break
                        }
                    }
                }
            }

            val bmp = bytes?.let { decodeSampled(it, maxWidthPx) }
            if (bmp != null) {
                memCache.put(tagKey, bmp)
                mainHandler.post {
                    if (imageView.tag == tagKey) {
                        imageView.setImageBitmap(bmp)
                    }
                }
            } else {
                val placeholder = createPlaceholderBitmap(title, isThumb)
                mainHandler.post {
                    if (imageView.tag == tagKey) {
                        imageView.setImageBitmap(placeholder)
                    }
                }
            }
        }
    }

    private fun decodeSampled(bytes: ByteArray, reqWidth: Int): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            var inSample = 1
            if (opts.outWidth > reqWidth) {
                while (opts.outWidth / inSample > reqWidth * 2) {
                    inSample *= 2
                }
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = inSample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
        } catch (_: Exception) {
            null
        }
    }
}
