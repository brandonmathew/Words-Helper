package com.makoallc.wordshelper.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.FileProvider
import java.io.File

/**
 * The live-read diagnostic bundle store (issue #66): the most
 * recent live framed read's report text plus the board and rack
 * crops of the converted frame it read, as lossless PNGs — all in
 * one app-private directory, overwritten by each new live read,
 * exactly the shape of the crash report store (issue #45). Nothing
 * leaves the device unless the user taps Copy or Share.
 */
class LiveDiagnosticStore(private val dir: File) {
    val reportFile = File(dir, "live_read_report.txt")
    val rackPngFile = File(dir, "live_read_rack.png")
    val boardPngFile = File(dir, "live_read_board.png")

    fun save(reportText: String, rackPng: ByteArray?, boardPng: ByteArray?) {
        dir.mkdirs()
        reportFile.writeText(reportText)
        if (rackPng != null) rackPngFile.writeBytes(rackPng) else rackPngFile.delete()
        if (boardPng != null) boardPngFile.writeBytes(boardPng) else boardPngFile.delete()
    }

    /** The saved report text, or null when there is none. */
    fun loadReport(): String? =
        if (reportFile.isFile) runCatching { reportFile.readText() }.getOrNull() else null

    fun hasBundle(): Boolean = reportFile.isFile

    fun clear() {
        reportFile.delete()
        rackPngFile.delete()
        boardPngFile.delete()
    }
}

/**
 * The main-screen section for a saved live-read diagnostic (issue
 * #66), mirroring the crash prompt (issue #45): what it is, the
 * report inline on request, copy, share (report + both PNG crops),
 * dismiss. The share is the point of the diagnostic: it carries
 * the actual pixels and numbers the live path saw.
 */
object LiveDiagnosticUi {

    fun addSectionIfSaved(context: Context, column: LinearLayout) {
        val store = WordsHelperApp.liveDiagnosticStore
        val report = store.loadReport() ?: return

        val section = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        section.addView(TextView(context).apply {
            text = "Live read diagnostic saved"
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(0, 32, 0, 4)
        })
        val summary = TextView(context).apply {
            text = summaryOf(report)
            textSize = 14f
            gravity = Gravity.CENTER
        }
        section.addView(summary)
        val fullText = TextView(context).apply {
            text = report
            textSize = 12f
            typeface = Typeface.MONOSPACE
            visibility = View.GONE
            setPadding(0, 8, 0, 8)
        }
        section.addView(fullText)

        val viewBtn = Button(context).apply { text = "View diagnostic" }
        viewBtn.setOnClickListener {
            val show = fullText.visibility != View.VISIBLE
            fullText.visibility = if (show) View.VISIBLE else View.GONE
            viewBtn.text = if (show) "Hide diagnostic" else "View diagnostic"
        }
        section.addView(viewBtn)

        section.addView(Button(context).apply {
            text = "Copy diagnostic"
            setOnClickListener {
                val clipboard =
                    context.getSystemService(ClipboardManager::class.java)
                clipboard.setPrimaryClip(
                    ClipData.newPlainText("Words Helper live-read diagnostic", report),
                )
                summary.text = "Diagnostic copied — paste it anywhere to send it."
            }
        })
        section.addView(Button(context).apply {
            text = "Share diagnostic"
            setOnClickListener { share(context, store, report) }
        })
        section.addView(Button(context).apply {
            text = "Dismiss"
            setOnClickListener {
                store.clear()
                column.removeView(section)
            }
        })
        column.addView(section)
    }

    /**
     * Shares the whole bundle: the report text plus the report
     * file and both PNG crops as attachments, so the receiver gets
     * the literal pixels the reader used, not a re-typed summary.
     */
    private fun share(context: Context, store: LiveDiagnosticStore, report: String) {
        val authority = "${context.packageName}.fileprovider"
        val uris = ArrayList<Uri>()
        for (f in listOf(store.reportFile, store.rackPngFile, store.boardPngFile)) {
            if (f.isFile) {
                runCatching { FileProvider.getUriForFile(context, authority, f) }
                    .getOrNull()?.let { uris.add(it) }
            }
        }
        val send = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            putExtra(Intent.EXTRA_SUBJECT, "Words Helper live-read diagnostic")
            putExtra(Intent.EXTRA_TEXT, report)
            if (uris.isNotEmpty()) {
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        context.startActivity(Intent.createChooser(send, "Share live-read diagnostic"))
    }

    /** The When / Rack-as-read lines, for the collapsed section. */
    private fun summaryOf(report: String): String {
        val lines = report.lines()
        val whenLine = lines.firstOrNull { it.startsWith("When:") }
        val rackLine = lines.firstOrNull { it.startsWith("Rack as read:") }
        val parts = listOfNotNull(whenLine, rackLine)
        return if (parts.isEmpty()) {
            "A live-read diagnostic is saved on this device."
        } else {
            parts.joinToString("\n")
        }
    }
}
