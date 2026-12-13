package com.aniliberty.tracker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

object ImageLoader {
    private const val USER_AGENT = "LainyAnimeTracker/1.6.0"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(3)

    private val memCache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 1024L / 8L).toInt().coerceAtMost(12 * 1024)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    private fun cacheFile(context: Context, url: String, shikimoriId: Long? = null, isThumb: Boolean = false): File {
        val dir = File(context.cacheDir, "covers_cache")
        if (!dir.exists()) dir.mkdirs()
        if (shikimoriId != null && shikimoriId > 0L) {
            val suffix = if (isThumb) "_thumb" else ""
            return File(dir, "${shikimoriId}${suffix}.jpg")
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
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
        forceRefresh: Boolean = false
    ) {
        imageView.tag = url
        if (url.isNullOrBlank()) {
            imageView.setImageBitmap(null)
            return
        }

        if (!forceRefresh) {
            val cached = memCache.get(url)
            if (cached != null) {
                imageView.setImageBitmap(cached)
                return
            }
        } else {
            memCache.remove(url)
        }

        imageView.setImageBitmap(null)
        val appCtx = context.applicationContext

        pool.execute {
            val file = cacheFile(appCtx, url, shikimoriId, isThumb)
            var bytes: ByteArray? = if (!forceRefresh && file.exists()) {
                try { file.readBytes() } catch (_: Exception) { null }
            } else null

            if (bytes == null) {
                val candidates = ArrayList<String>(2).apply {
                    add(url)
                    if (url.contains("shikimori.one")) {
                        add(url.replace("https://shikimori.one/", "https://shikimori.io/").replace("http://shikimori.one/", "https://shikimori.io/"))
                    } else if (url.contains("shikimori.io")) {
                        add(url.replace("https://shikimori.io/", "https://shikimori.one/").replace("http://shikimori.io/", "https://shikimori.one/"))
                    }
                }
                for (candidateUrl in candidates) {
                    var conn: HttpURLConnection? = null
                    try {
                        conn = (URL(candidateUrl).openConnection() as HttpURLConnection).apply {
                            instanceFollowRedirects = true
                            connectTimeout = 6000
                            readTimeout = 10000
                            setRequestProperty("User-Agent", USER_AGENT)
                        }
                        if (conn.responseCode in 200..299) {
                            val downloaded = conn.inputStream.use { it.readBytes() }
                            if (downloaded.isNotEmpty()) {
                                bytes = downloaded
                                if (downloaded.size <= 8 * 1024 * 1024) {
                                    try { file.writeBytes(downloaded) } catch (_: Exception) {}
                                }
                                break
                            }
                        }
                    } catch (_: Exception) {
                    } finally {
                        conn?.disconnect()
                    }
                }
            }

            if (bytes != null) {
                val bmp = decodeSampled(bytes, maxWidthPx)
                if (bmp != null) {
                    memCache.put(url, bmp)
                    mainHandler.post {
                        if (imageView.tag == url) {
                            imageView.setImageBitmap(bmp)
                        }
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
