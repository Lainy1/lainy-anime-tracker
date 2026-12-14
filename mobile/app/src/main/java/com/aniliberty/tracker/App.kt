package com.aniliberty.tracker

import android.app.Application
import android.content.Context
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
        initMobileAdsSafely(this)
    }

    private fun installCrashHandler() {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                PrintWriter(sw).use { pw ->
                    pw.println("Thread: ${thread.name}")
                    pw.println("Time: ${System.currentTimeMillis()}")
                    throwable.printStackTrace(pw)
                }
                val trace = sw.toString().take(16_384)
                Log.e(TAG, "Uncaught exception on thread ${thread.name}", throwable)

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
                previousHandler?.uncaughtException(thread, throwable)
            }
        }
    }
}
