package com.makoallc.wordshelper.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The next-launch crash prompt (issue #45): when a saved crash report
 * exists, the main screen says in plain terms that Words Helper
 * crashed last time and offers the report text — view it here, copy
 * it, share it, or dismiss it. Nothing leaves the device unless the
 * user taps Copy or Share; there is no automatic upload.
 */
object CrashReportUi {

    fun addSectionIfCrashed(context: Context, column: LinearLayout) {
        val store = WordsHelperApp.crashStore
        val report = store.load() ?: return

        val section = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        section.addView(TextView(context).apply {
            text = "Words Helper crashed last time"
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

        val viewBtn = Button(context).apply { text = "View report" }
        viewBtn.setOnClickListener {
            val show = fullText.visibility != View.VISIBLE
            fullText.visibility = if (show) View.VISIBLE else View.GONE
            viewBtn.text = if (show) "Hide report" else "View report"
        }
        section.addView(viewBtn)

        section.addView(Button(context).apply {
            text = "Copy report"
            setOnClickListener {
                val clipboard =
                    context.getSystemService(ClipboardManager::class.java)
                clipboard.setPrimaryClip(
                    ClipData.newPlainText("Words Helper crash report", report),
                )
                summary.text = "Report copied — paste it anywhere to send it."
            }
        })
        section.addView(Button(context).apply {
            text = "Share report"
            setOnClickListener {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "Words Helper crash report")
                    putExtra(Intent.EXTRA_TEXT, report)
                }
                context.startActivity(Intent.createChooser(send, "Share crash report"))
            }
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

    /** The When/Exception lines of the report, for the collapsed prompt. */
    private fun summaryOf(report: String): String {
        val lines = report.lines()
        val whenLine = lines.firstOrNull { it.startsWith("When:") }
        val exceptionLine = lines.firstOrNull { it.startsWith("Exception:") }
        val parts = listOfNotNull(whenLine, exceptionLine)
        return if (parts.isEmpty()) {
            "A crash report is saved on this device."
        } else {
            parts.joinToString("\n")
        }
    }
}
