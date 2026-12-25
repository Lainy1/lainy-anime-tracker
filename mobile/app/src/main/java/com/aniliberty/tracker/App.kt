package com.aniliberty.tracker

import android.app.Application
import android.content.Context
import android.os.Looper
import android.util.Log
import com.yandex.mobile.ads.common.MobileAds
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

class App : Application() {
    companion object {
        private const val TAG = "LainyApp"
        private const val CRASH_PREFS = "lainy_crash_log"
        private const val KEY_LAST_CRASH_TRACE = "last_crash_trace"
        private const val KEY_LAST_CRASH_TIME = "last_crash_time"
        private const val CRASH_CACHE_FILE = "last_crash.txt"

        @Volatile
        var adsInitialized: Boolean = false
            private set

        @Volatile
        private var downloadManagerInstance: DownloadManager? = null

        fun getDownloadManager(context: Context): DownloadManager {
            val existing = downloadManagerInstance
            if (existing != null) return existing
            return synchronized(this) {
                downloadManagerInstance ?: DownloadManager(context.applicationContext).also {
                    downloadManagerInstance = it
                }
            }
        }

        fun initMobileAdsSafely(context: Context) {
            if (adsInitialized) return
            try {
                MobileAds.initialize(context.applicationContext) {
                    adsInitialized = true
                    Log.i(TAG, "Yandex Mobile Ads SDK initialized")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Yandex Mobile Ads SDK initialization failed", t)
            }
        }

        fun getLastCrashTrace(context: Context): String? {
            return try {
                context.getSharedPreferences(CRASH_PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_LAST_CRASH_TRACE, null)
            } catch (_: Throwable) {
                null
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        installCrashHandler()
        I18n.init(this)
        getDownloadManager(this)
    }

    private fun isThirdPartyAdSdkBackgroundCrash(thread: Thread, throwable: Throwable): Boolean {
        val mainThread = try {
            Looper.getMainLooper()?.thread
        } catch (_: Throwable) {
            null
        }
        if (mainThread != null && thread === mainThread) {
            return false
        }

        val name = thread.name.orEmpty()
        if (name.startsWith("YandexAds", ignoreCase = true)
            || name.contains("Yandex", ignoreCase = true)
            || name.contains("MobileAds", ignoreCase = true)
            || name.contains("Monetization", ignoreCase = true)
        ) {
            return true
        }

        var cur: Throwable? = throwable
        var depth = 0
        while (cur != null && depth < 12) {
            val msg = cur.message.orEmpty()
            if (msg.contains("protocol TLSv1 is not supported", ignoreCase = true)) {
                return true
            }
            for (frame in cur.stackTrace) {
                val cls = frame.className.orEmpty()
                if (cls.startsWith("com.yandex.mobile.ads.")
                    || cls.startsWith("com.monetization.ads.")
                    || cls.startsWith("com.yandex.div.")
                ) {
                    return true
                }
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    private fun installCrashHandler() {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val suppressAdCrash = try {
                isThirdPartyAdSdkBackgroundCrash(thread, throwable)
            } catch (_: Throwable) {
                false
            }

            try {
                val sw = StringWriter()
                PrintWriter(sw).use { pw ->
                    pw.println("Thread: ${thread.name}")
                    pw.println("Time: ${System.currentTimeMillis()}")
                    pw.println("SuppressedAdSdkCrash: $suppressAdCrash")
                    throwable.printStackTrace(pw)
                }
                val trace = sw.toString().take(16_384)
                if (suppressAdCrash) {
                    Log.w(TAG, "Suppressed non-fatal ad SDK background exception on ${thread.name}", throwable)
                } else {
                    Log.e(TAG, "Uncaught exception on thread ${thread.name}", throwable)
                }

                try {
                    getSharedPreferences(CRASH_PREFS, Context.MODE_PRIVATE).edit()
                        .putString(KEY_LAST_CRASH_TRACE, trace)
                        .putLong(KEY_LAST_CRASH_TIME, System.currentTimeMillis())
                        .commit()
                } catch (_: Throwable) {
                }

                try {
                    File(cacheDir, CRASH_CACHE_FILE).writeText(trace, Charsets.UTF_8)
                } catch (_: Throwable) {
                }
            } catch (_: Throwable) {
            } finally {
                if (!suppressAdCrash) {
                    previousHandler?.uncaughtException(thread, throwable)
                }
            }
        }
    }
}
