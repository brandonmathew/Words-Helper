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

        /** The store the live-read diagnostic writes (issue #66). */
        val liveDiagnosticStore: LiveDiagnosticStore by lazy {
            LiveDiagnosticStore(File(instance.filesDir, "diagnostics"))
        }

        /** e.g. "1.0.0-beta.26 (code 85)". */
        @Suppress("DEPRECATION") // versionCode: fine on minSdk 26; longVersionCode needs 28
        fun versionLabel(): String {
            val info = instance.packageManager.getPackageInfo(instance.packageName, 0)
            return "${info.versionName} (code ${info.versionCode})"
        }

        /** e.g. "samsung SM-S938B". */
        fun deviceLabel(): String = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

        /** e.g. "Android 15 (SDK 35)". */
        fun androidLabel(): String =
            "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})"

        /**
         * Installs the crash handler with this app's identity strings.
         * Called from [WordsHelperApp.onCreate] and again from
         * CaptureService.onCreate, so the capture path is covered even
         * if component startup order ever changes; installing is
         * idempotent, so later calls are no-ops.
         */
        fun installCrashHandler() {
            CrashHandler.install(
                crashStore, versionLabel(), deviceLabel(), androidLabel(),
            ) {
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
