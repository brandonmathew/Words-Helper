package com.makoallc.wordshelper.app

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.makoallc.wordshelper.core.Analysis
import com.makoallc.wordshelper.core.AnalysisStatus
import com.makoallc.wordshelper.core.Move
import com.makoallc.wordshelper.core.RasterImage
import com.makoallc.wordshelper.core.analyzeImage
import java.io.File
import java.util.concurrent.Executors

/**
 * Start screen: app identity, version, update channel and the updater,
 * the Stage 2 screenshot flow (pick a screenshot; the board, rack and
 * best move are shown on the image), and the Stage 3/4 live capture
 * controls (Start/Stop/Rescan for CaptureService).
 */
class MainActivity : ComponentActivity() {

    private companion object {
        /** Intent extra for the debuggable-builds-only crash trigger. */
        const val TEST_CRASH_EXTRA = "com.makoallc.wordshelper.TEST_CRASH"
    }

    private lateinit var statusText: TextView
    private lateinit var updateText: TextView
    private lateinit var installButton: Button
    private lateinit var analyzeButton: Button
    private lateinit var shotImage: ImageView
    private lateinit var overlay: BoardOverlayView
    private lateinit var resultText: TextView
    private var pendingApk: File? = null

    private val worker = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }

    private val pickImage =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) analyzeScreenshot(uri)
        }

    private val captureConsent =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == RESULT_OK && data != null) {
                ContextCompat.startForegroundService(
                    this, CaptureService.startIntent(this, result.resultCode, data),
                )
            } else {
                statusText.text = "Screen capture was not granted, so live capture is off."
            }
        }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private fun channel(): UpdateChannel {
        val saved = prefs.getString("channel", null)
        return when (saved) {
            "STABLE" -> UpdateChannel.STABLE
            "BETA" -> UpdateChannel.BETA
            else -> if (AppUpdater.installedVersion(this).contains("beta")) {
                UpdateChannel.BETA
            } else {
                UpdateChannel.STABLE
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(48, 64, 48, 48)
        }
        val root = ScrollView(this).apply { addView(column) }

        column.addView(TextView(this).apply {
            text = "Words Helper"
            textSize = 28f
            gravity = Gravity.CENTER
        })
        val versionName = AppUpdater.installedVersion(this)
        @Suppress("DEPRECATION")
        val versionCode = packageManager.getPackageInfo(packageName, 0).versionCode
        column.addView(TextView(this).apply {
            text = "Version $versionName (code $versionCode)"
            textSize = 16f
            gravity = Gravity.CENTER
        })

        // If the previous run crashed, offer its saved report (issue #45).
        CrashReportUi.addSectionIfCrashed(this, column)
        column.addView(TextView(this).apply {
            text = "Update channel"
            textSize = 16f
            setPadding(0, 32, 0, 8)
        })
        val group = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val stableBtn = RadioButton(this).apply {
            text = "Stable"
            id = 1
        }
        val betaBtn = RadioButton(this).apply {
            text = "Beta"
            id = 2
        }
        group.addView(stableBtn)
        group.addView(betaBtn)
        group.check(if (channel() == UpdateChannel.BETA) 2 else 1)
        group.setOnCheckedChangeListener { _, checkedId ->
            prefs.edit()
                .putString("channel", if (checkedId == 2) "BETA" else "STABLE")
                .apply()
        }
        column.addView(group)

        // ---- Stage 2: screenshot analysis ----
        analyzeButton = Button(this).apply {
            text = "Analyze a screenshot"
            setOnClickListener { pickImage.launch("image/*") }
        }
        column.addView(analyzeButton)

        val shotHeight = (resources.displayMetrics.heightPixels * 0.45).toInt()
        val frame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, shotHeight,
            )
        }
        shotImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        overlay = BoardOverlayView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        frame.addView(shotImage)
        frame.addView(overlay)
        column.addView(frame)

        resultText = TextView(this).apply {
            text = ""
            textSize = 15f
            typeface = Typeface.MONOSPACE
            setPadding(0, 16, 0, 8)
        }
        column.addView(resultText)

        statusText = TextView(this).apply {
            text = CaptureService.lastStatus
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, 32, 0, 8)
        }
        column.addView(statusText)
        val startBtn = Button(this).apply { text = "Start live capture" }
        val stopBtn = Button(this).apply { text = "Stop" }
        val rescanBtn = Button(this).apply { text = "Rescan" }
        startBtn.setOnClickListener { startLiveCapture() }
        stopBtn.setOnClickListener {
            startService(CaptureService.stopIntent(this))
        }
        rescanBtn.setOnClickListener {
            if (CaptureService.running) {
                startService(CaptureService.rescanIntent(this))
            } else {
                statusText.text = "Live capture is off — start it first, then Rescan re-reads the board."
            }
        }
        column.addView(startBtn)
        column.addView(stopBtn)
        column.addView(rescanBtn)

        updateText = TextView(this).apply {
            text = ""
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, 32, 0, 8)
        }
        column.addView(updateText)
        val checkBtn = Button(this).apply { text = "Check for updates" }
        checkBtn.setOnClickListener { checkForUpdates() }
        column.addView(checkBtn)
        installButton = Button(this).apply {
            text = "Install update"
            visibility = View.GONE
        }
        installButton.setOnClickListener {
            pendingApk?.let { startActivity(AppUpdater.installIntent(this, it)) }
        }
        column.addView(installButton)

        setContentView(root)
        checkForUpdates()

        // Debug-only crash trigger for testing the crash handler
        // (issue #45): fires only in debuggable builds launched with
        // the test extra (e.g. via adb) — never in release builds and
        // never from anything on screen.
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 &&
            intent?.getBooleanExtra(TEST_CRASH_EXTRA, false) == true
        ) {
            throw RuntimeException("Test crash (debug trigger)")
        }
    }

    private fun analyzeScreenshot(uri: Uri) {
        analyzeButton.isEnabled = false
        resultText.text = "Analyzing…"
        overlay.clear()
        worker.execute {
            val outcome = try {
                val bitmap = contentResolver.openInputStream(uri)?.use { input ->
                    BitmapFactory.decodeStream(input)
                } ?: throw IllegalStateException("could not decode the image")
                val px = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(px, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                val image = RasterImage(bitmap.width, bitmap.height, px)
                val analysis = analyzeImage(image, Dictionaries.load(this))
                Triple(bitmap, image, analysis)
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                analyzeButton.isEnabled = true
                if (outcome == null) {
                    resultText.text = "That file could not be loaded as an image."
                    return@runOnUiThread
                }
                val (bitmap, image, analysis) = outcome
                shotImage.setImageBitmap(bitmap)
                val det = analysis.detection
                overlay.show(image.width, image.height, if (det.ok) det else null, analysis.move)
                resultText.text = describe(analysis)
            }
        }
    }

    private fun describe(a: Analysis): String {
        val sb = StringBuilder()
        sb.append(a.message)
        val det = a.detection
        if (det.ok) {
            val profile = a.profile
            sb.append("\n\nGame: ").append(profile?.name ?: "?")
            if (profile != null) {
                sb.append(
                    if (profile.assumed) " (assumed from board size)" else " (layout matched)",
                )
            }
            sb.append("\nDictionary: ").append(a.dictionaryName)
                .append(" — ").append(a.dictionaryWords).append(" words")
            if (a.dictionaryFallback) {
                sb.append(" (the list for this game was missing, so the other game's list was used)")
            }
            sb.append("\nBoard: ").append(det.size).append(" x ").append(det.size)
            sb.append("\nRack: ").append(det.rackDisplay.ifEmpty { "(none read)" })
            if (a.rackUnreadable > 0) {
                sb.append(" (").append(a.rackUnreadable).append(" slot(s) unreadable)")
            }
            val mv = a.move
            if (a.status == AnalysisStatus.Ok && mv != null) {
                sb.append("\n\n").append(placementText(mv))
            }
            sb.append("\n\n")
            for (row in det.board) {
                sb.append(row.map { ch -> if (ch == '.') "·" else ch.toString() }
                    .joinToString(" "))
                    .append("\n")
            }
        }
        return sb.toString()
    }

    override fun onResume() {
        super.onResume()
        CaptureService.statusListener = { text ->
            runOnUiThread { statusText.text = text }
        }
        statusText.text = CaptureService.lastStatus
    }

    override fun onPause() {
        CaptureService.statusListener = null
        super.onPause()
    }

    /**
     * Start flow for live capture: the overlay permission first (the
     * system settings screen grants it), then the notification
     * permission (Android 13+), then Android's screen-capture consent
     * prompt — the service only starts with a granted consent result.
     */
    private fun startLiveCapture() {
        if (CaptureService.running) {
            statusText.text = CaptureService.lastStatus
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            statusText.text =
                "First, allow Words Helper to draw over other apps — the suggestion " +
                    "overlay needs it. Then come back and tap Start again."
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName"),
                ),
            )
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        val manager = getSystemService(MediaProjectionManager::class.java)
        statusText.text = "Grant screen capture to start watching the game…"
        captureConsent.launch(manager.createScreenCaptureIntent())
    }

    private fun placementText(mv: Move): String {
        fun col(c: Int): Char = 'A' + c
        return if (mv.direction == "across") {
            "Play ${mv.word} across on row ${mv.startRow + 1}, " +
                "columns ${col(mv.startCol)}–${col(mv.endCol)} — ${mv.score} points."
        } else {
            "Play ${mv.word} down in column ${col(mv.startCol)}, " +
                "rows ${mv.startRow + 1}–${mv.endRow + 1} — ${mv.score} points."
        }
    }

    private fun checkForUpdates() {
        installButton.visibility = View.GONE
        AppUpdater.check(this, channel()) { status ->
            runOnUiThread {
                when (status) {
                    is UpdateStatus.Checking -> updateText.text = status.message
                    is UpdateStatus.UpToDate -> updateText.text = status.message
                    is UpdateStatus.Downloading ->
                        updateText.text = "Downloading ${status.version}: ${status.percent}%"
                    is UpdateStatus.ReadyToInstall -> {
                        pendingApk = status.apk
                        updateText.text = "Update ${status.version} ready to install"
                        installButton.visibility = View.VISIBLE
                    }
                    is UpdateStatus.Failed -> updateText.text = status.message
                }
            }
        }
    }
}
