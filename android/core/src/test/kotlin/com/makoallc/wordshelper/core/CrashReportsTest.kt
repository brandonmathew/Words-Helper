package com.makoallc.wordshelper.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Crash reporting (issue #45): the report format carries every field
 * the diagnosis needs; the store round-trips save / load / clear; and
 * the installed handler really captures a crashing thread's exception
 * to disk and still chains to the previous handler.
 */
class CrashReportsTest {

    private fun tempStore(): Pair<File, CrashReportStore> {
        val dir = Files.createTempDirectory("crash-reports-test").toFile()
        return dir to CrashReportStore(File(dir, "crashes"))
    }

    @Test
    fun reportFormatCarriesEveryField() {
        val boom = RuntimeException("boom-format")
        val info = crashInfoOf(
            boom, "main", "1.0.0-beta.17 (code 65)", "Google Pixel 8",
            "Android 15 (SDK 35)", "main screen; live capture running",
            timestampMillis = 1764370000000L,
        )
        val text = info.format()
        assertTrue(text.startsWith("Words Helper crash report\n"))
        assertTrue(text.contains("App: 1.0.0-beta.17 (code 65)"))
        assertTrue(text.contains("Device: Google Pixel 8"))
        assertTrue(text.contains("Android: Android 15 (SDK 35)"))
        assertTrue(text.contains("Context: main screen; live capture running"))
        assertTrue(text.contains("Thread: main"))
        assertTrue(text.contains("Exception: java.lang.RuntimeException: boom-format"))
        // The full stack trace, with frames from this very call.
        assertTrue(text.contains("java.lang.RuntimeException: boom-format"))
        assertTrue(text.contains("at com.makoallc.wordshelper.core.CrashReportsTest"))
    }

    @Test
    fun storeSaveLoadClear() {
        val (_, store) = tempStore()
        assertFalse(store.hasReport())
        assertEquals(null, store.load())

        store.save("first report")
        assertTrue(store.hasReport())
        assertEquals("first report", store.load())

        // A newer crash replaces the older report.
        store.save("second report")
        assertEquals("second report", store.load())

        store.clear()
        assertFalse(store.hasReport())
        assertEquals(null, store.load())
    }

    @Test
    fun handlerCapturesCrashAndChainsToPrevious() {
        val original = Thread.getDefaultUncaughtExceptionHandler()
        val chained = CopyOnWriteArrayList<Pair<Thread, Throwable>>()
        val recorder = Thread.UncaughtExceptionHandler { t, e -> chained.add(t to e) }
        Thread.setDefaultUncaughtExceptionHandler(recorder)
        try {
            val (_, store) = tempStore()
            CrashHandler.resetForTest()
            assertTrue(
                CrashHandler.install(
                    store, "1.0.0-test (code 1)", "Test Device",
                    "Android 15 (SDK 35)",
                ) { "main screen; live capture running" },
            )
            // Installing again (the capture service also installs at
            // startup) is a no-op.
            assertFalse(
                CrashHandler.install(
                    store, "1.0.0-test (code 1)", "Test Device",
                    "Android 15 (SDK 35)",
                ) { "other context" },
            )

            val boom = RuntimeException("boom-handler")
            val thread = Thread({ throw boom }, "crasher-thread")
            thread.start()
            thread.join(10_000)

            // The report was persisted before the process would die…
            assertTrue(store.hasReport())
            val text = store.load()!!
            assertTrue(text.contains("java.lang.RuntimeException: boom-handler"))
            assertTrue(text.contains("Thread: crasher-thread"))
            assertTrue(text.contains("Context: main screen; live capture running"))
            assertTrue(text.contains("App: 1.0.0-test (code 1)"))
            assertTrue(text.contains("Device: Test Device"))

            // …and the previous handler still received the crash, so
            // the platform closes the app as it normally would.
            assertEquals(1, chained.size)
            assertSame(boom, chained[0].second)
            assertEquals("crasher-thread", chained[0].first.name)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original)
            CrashHandler.resetForTest()
        }
    }
}
