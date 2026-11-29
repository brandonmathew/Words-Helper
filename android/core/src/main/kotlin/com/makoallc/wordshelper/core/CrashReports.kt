package com.makoallc.wordshelper.core

import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.time.Instant

/**
 * Crash reporting (issue #45): when the app dies on an uncaught
 * exception, the handler installed by [CrashHandler] writes one plain
 * text report into app-private storage before the process goes down,
 * and the next launch offers it to the user (view / copy / share /
 * dismiss). Nothing is ever uploaded — there is no server; the report
 * stays on the device until the user shares it.
 *
 * Everything in this file is Android-free so the whole path — format,
 * persistence, capture and handler chaining — is unit-tested on the
 * JVM. The app module only supplies the version/device strings, the
 * context line, and the next-launch UI.
 */

/** The facts recorded about one crash. */
data class CrashInfo(
    val timestampMillis: Long,
    /** e.g. "1.0.0-beta.17 (code 65)". */
    val appVersion: String,
    /** e.g. "Google Pixel 8". */
    val device: String,
    /** e.g. "Android 15 (SDK 35)". */
    val androidVersion: String,
    /** Which screen/feature was active, e.g. "main screen; live capture running". */
    val contextLine: String,
    val threadName: String,
    /** `Throwable.toString()` of the crash, e.g. "java.lang.RuntimeException: boom". */
    val exceptionSummary: String,
    val stackTrace: String,
) {
    /** The plain-text report exactly as saved and later shown to the user. */
    fun format(): String = buildString {
        append("Words Helper crash report\n")
        append("When: ").append(Instant.ofEpochMilli(timestampMillis).toString())
        append(" (").append(timestampMillis).append(")\n")
        append("App: ").append(appVersion).append('\n')
        append("Device: ").append(device).append('\n')
        append("Android: ").append(androidVersion).append('\n')
        append("Context: ").append(contextLine).append('\n')
        append("Thread: ").append(threadName).append('\n')
        append("Exception: ").append(exceptionSummary).append('\n')
        append('\n')
        append(stackTrace)
        if (!stackTrace.endsWith("\n")) append('\n')
    }
}

/** Builds the [CrashInfo] for [throwable], rendering its full stack trace. */
fun crashInfoOf(
    throwable: Throwable,
    threadName: String,
    appVersion: String,
    device: String,
    androidVersion: String,
    contextLine: String,
    timestampMillis: Long = System.currentTimeMillis(),
): CrashInfo {
    val sw = StringWriter()
    throwable.printStackTrace(PrintWriter(sw))
    return CrashInfo(
        timestampMillis = timestampMillis,
        appVersion = appVersion,
        device = device,
        androidVersion = androidVersion,
        contextLine = contextLine,
        threadName = threadName,
        exceptionSummary = throwable.toString(),
        stackTrace = sw.toString(),
    )
}

/**
 * Persists the most recent crash report as a single file inside [dir]
 * (the app's private files area). Writes go to a temp file renamed
 * over the previous report, so a crash mid-write cannot leave a torn
 * report behind.
 */
class CrashReportStore(private val dir: File) {
    private val file = File(dir, FILE_NAME)

    fun save(reportText: String) {
        dir.mkdirs()
        val tmp = File(dir, "$FILE_NAME.tmp")
        tmp.writeText(reportText)
        if (!tmp.renameTo(file)) {
            // Filesystems where rename-over fails: fall back to a
            // direct write rather than losing the report.
            file.writeText(reportText)
            tmp.delete()
        }
    }

    /** The saved report text, or null when there is none. */
    fun load(): String? =
        if (file.isFile) runCatching { file.readText() }.getOrNull() else null

    fun hasReport(): Boolean = file.isFile

    fun clear() {
        file.delete()
    }

    companion object {
        const val FILE_NAME = "last_crash.txt"
    }
}

/**
 * The default uncaught-exception handler: it saves the crash report
 * first, then chains to the previously installed handler so the
 * platform still closes the app exactly as it would have (on Android
 * that is the runtime's own handler). Installing is idempotent per
 * process — the Application class and the capture service both
 * install at startup, and only the first install takes effect.
 */
object CrashHandler {
    @Volatile
    private var installed = false

    /**
     * Installs the handler. [appVersion], [device] and
     * [androidVersion] are fixed for the process lifetime;
     * [contextProvider] is consulted at crash time so the report can
     * say what the user was doing. Returns false when a handler from
     * this object is already installed.
     */
    fun install(
        store: CrashReportStore,
        appVersion: String,
        device: String,
        androidVersion: String,
        contextProvider: () -> String,
    ): Boolean {
        synchronized(this) {
            if (installed) return false
            installed = true
        }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                store.save(
                    crashInfoOf(
                        throwable, thread.name, appVersion, device,
                        androidVersion, contextProvider(),
                    ).format(),
                )
            } catch (_: Throwable) {
                // A crash handler must never throw: fall through to the
                // previous handler regardless.
            }
            previous?.uncaughtException(thread, throwable)
        }
        return true
    }

    /** Test hook: forget that [install] already ran in this process. */
    internal fun resetForTest() {
        synchronized(this) {
            installed = false
        }
    }
}
