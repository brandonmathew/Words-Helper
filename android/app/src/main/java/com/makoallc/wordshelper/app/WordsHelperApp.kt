package com.makoallc.wordshelper.app

import android.app.Application
import android.os.Build
import com.makoallc.wordshelper.core.CrashHandler
import com.makoallc.wordshelper.core.CrashReportStore
import java.io.File

/**
 * App entry point: installs the crash handler (issue #45) before any
 * component can run, so a crash anywhere in the process — the main
 * screen or the live-capture service — leaves a report behind for the
 * next launch to offer the user.
 */
class WordsHelperApp : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        installCrashHandler()
    }

    companion object {
        private lateinit var instance: WordsHelperApp

        /** The store the crash handler writes and the main screen reads. */
        val crashStore: CrashReportStore by lazy {
            CrashReportStore(File(instance.filesDir, "crashes"))
        }

        /**
         * Installs the crash handler with this app's identity strings.
         * Called from [WordsHelperApp.onCreate] and again from
         * CaptureService.onCreate, so the capture path is covered even
         * if component startup order ever changes; installing is
         * idempotent, so later calls are no-ops.
         */
        @Suppress("DEPRECATION") // versionCode: fine on minSdk 26; longVersionCode needs 28
        fun installCrashHandler() {
            val app = instance
            val info = app.packageManager.getPackageInfo(app.packageName, 0)
            val version = "${info.versionName} (code ${info.versionCode})"
            val device = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
            val android = "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})"
            CrashHandler.install(crashStore, version, device, android) {
                AppState.contextLine()
            }
        }
    }
}

/** What the user was doing, for the crash report's context line. */
object AppState {
    @Volatile
    var screen: String = "main screen"

    fun contextLine(): String {
        val live =
            if (CaptureService.running) "live capture running" else "live capture not running"
        return "$screen; $live"
    }
}
