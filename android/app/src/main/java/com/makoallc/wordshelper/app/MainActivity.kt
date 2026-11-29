package com.makoallc.wordshelper.app

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.makoallc.wordshelper.core.Analysis
import com.makoallc.wordshelper.core.AnalysisStatus
import com.makoallc.wordshelper.core.Detection
import com.makoallc.wordshelper.core.IntRect
import com.makoallc.wordshelper.core.Move
import com.makoallc.wordshelper.core.RackSlot
import com.makoallc.wordshelper.core.RackSlotState
import com.makoallc.wordshelper.core.RasterImage
import com.makoallc.wordshelper.core.analyzeFramed
import com.makoallc.wordshelper.core.analyzeFramedDetection
import com.makoallc.wordshelper.core.detectFramed
import com.makoallc.wordshelper.core.rackStrings
import com.makoallc.wordshelper.core.readFramedRack
import com.makoallc.wordshelper.core.withRack
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Start screen: app identity, version, update channel and the updater,
 * the screenshot flow (pick a screenshot, frame the board and rack by
 * hand — issue #50 — then the read and best move are shown on the
 * image), and the live capture controls (Start/Stop/Frame/Rescan for
 * CaptureService).
 */
class MainActivity : ComponentActivity() {

    companion object {
        /** Intent extra for the debuggable-builds-only crash trigger. */
        const val TEST_CRASH_EXTRA = "com.makoallc.wordshelper.TEST_CRASH"
    }

    private lateinit var statusText: TextView
    private lateinit var updateText: TextView
    private lateinit var installButton: Button
    private lateinit var frameButton: Button
    private lateinit var analyzeButton: Button
    private lateinit var shotImage: ImageView
    private lateinit var overlay: BoardOverlayView
    private lateinit var resultText: TextView
    private lateinit var shotFrame: FrameLayout
    private var pendingApk: File? = null

    // ---- manual framing (issue #50) ----
    private lateinit var frameView: BoardFrameView
    private lateinit var frameControls: LinearLayout
    private lateinit var frameHint: TextView
    private lateinit var frameSizeGroup: RadioGroup
    private lateinit var frameConfirmButton: Button
    private lateinit var frameNoRackButton: Button
    private var framingBitmap: Bitmap? = null
    private var framingImage: RasterImage? = null
    private var framingBoardStage = true
    private var chosenBoardRect: IntRect? = null
    private var chosenBoardSize = 11

    // ---- rack slot confirmation (issue #50) ----
    private lateinit var rackConfirmControls: LinearLayout
    private lateinit var rackStrip: LinearLayout
    private var pendingSlots: MutableList<RackSlot>? = null
    private var pendingDetection: Detection? = null
    private var pendingRackRect: IntRect? = null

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
        // Issue #54: with targetSdk 35 the activity draws edge to
        // edge, and nothing in the app applied the system-bar
        // insets, so the column ran under the status bar at the top
        // and the navigation bar at the bottom (buttons and status
        // text sliced at the screen edges on Brandon's S25). Pad
        // the scroll viewport by the system bars so content always
        // starts below the status bar and can scroll clear of the
        // navigation bar.
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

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
        shotFrame = frame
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
        frameView = BoardFrameView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            visibility = View.GONE
        }
        frame.addView(shotImage)
        frame.addView(overlay)
        frame.addView(frameView)
        column.addView(frame)

        // ---- manual framing controls (issue #50) ----
        frameControls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
        }
        frameHint = TextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 4)
        }
        frameControls.addView(frameHint)
        // Issue #54: the two size labels side by side in one
        // horizontal row are wider than the screen — the second
        // label wrapped and was half cut off. Stack them vertically.
        frameSizeGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val size11 = RadioButton(this).apply {
            text = "11 × 11 — Words With Friends"
            id = 11
        }
        val size15 = RadioButton(this).apply {
            text = "15 × 15 — Scrabble"
            id = 15
        }
        frameSizeGroup.addView(size11)
        frameSizeGroup.addView(size15)
        frameSizeGroup.setOnCheckedChangeListener { _, checkedId ->
            if (framingBoardStage && (checkedId == 11 || checkedId == 15)) {
                chosenBoardSize = checkedId
                frameView.gridSize = checkedId
            }
        }
        frameControls.addView(frameSizeGroup)
        val frameButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val frameCancelButton = Button(this).apply {
            text = "Cancel"
            setOnClickListener { cancelFraming() }
        }
        frameNoRackButton = Button(this).apply {
            text = "No rack"
            visibility = View.GONE
            setOnClickListener { finishFraming(null) }
        }
        frameConfirmButton = Button(this).apply {
            text = "Confirm board frame"
            setOnClickListener { onFrameConfirm() }
        }
        frameButtons.addView(frameCancelButton)
        frameButtons.addView(frameNoRackButton)
        frameButtons.addView(frameConfirmButton)
        frameControls.addView(frameButtons)
        column.addView(frameControls)

        // ---- rack slot confirmation controls (issue #50) ----
        rackConfirmControls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
        }
        rackConfirmControls.addView(TextView(this).apply {
            text = "Check the rack slots. A slot with no letter: mark it " +
                "Empty if it holds no tile, or Wild card if it holds a blank tile."
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 4)
        })
        rackStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        rackConfirmControls.addView(rackStrip)
        val rackSolveButton = Button(this).apply {
            text = "Solve with this rack"
            setOnClickListener { onRackConfirmSolve() }
        }
        rackConfirmControls.addView(rackSolveButton)
        column.addView(rackConfirmControls)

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
        // Shown only while framing is needed (issue #57): live
        // capture running with no frame set, or a set frame that
        // stopped reading as a board. The service owns the state
        // (CaptureService.frameNeeded); onResume keeps this in sync.
        frameButton = Button(this).apply { text = "Frame board / Reframe" }
        val frameBtn = frameButton
        val rescanBtn = Button(this).apply { text = "Rescan" }
        startBtn.setOnClickListener { startLiveCapture() }
        stopBtn.setOnClickListener {
            startService(CaptureService.stopIntent(this))
        }
        frameBtn.setOnClickListener {
            if (CaptureService.running) {
                statusText.text = "The framing overlay is open — switch to your " +
                    "game and drag the frames over the board and rack, then " +
                    "tap Confirm in the overlay."
                startService(CaptureService.frameRequestIntent(this, openActivity = false))
            } else {
                statusText.text = "Live capture is off — start it first, then frame the board."
            }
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
        column.addView(frameBtn)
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
        resultText.text = "Loading…"
        overlay.clear()
        worker.execute {
            val outcome = try {
                val bitmap = contentResolver.openInputStream(uri)?.use { input ->
                    BitmapFactory.decodeStream(input)
                } ?: throw IllegalStateException("could not decode the image")
                val px = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(px, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                Pair(bitmap, RasterImage(bitmap.width, bitmap.height, px))
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                analyzeButton.isEnabled = true
                if (outcome == null) {
                    resultText.text = "That file could not be loaded as an image."
                    return@runOnUiThread
                }
                val (bitmap, image) = outcome
                shotImage.setImageBitmap(bitmap)
                resultText.text = ""
                enterFraming(bitmap, image)
            }
        }
    }

    // ---- manual framing flow (issue #50) ----

    private fun savedBoardSize(): Int =
        if (prefs.getInt("board_size", 11) == 15) 15 else 11

    /** A sensible starting frame: centred, most of the image width. */
    private fun defaultBoardRect(w: Int, h: Int): IntRect {
        val side = if (h > w) {
            min(w * 0.93, h * 0.72)
        } else {
            min(w, h) * 0.8
        }
        val left = (w - side) / 2
        val top = if (h > w) min(h * 0.28, h - side) else (h - side) / 2
        return IntRect(
            left.roundToInt(), top.roundToInt(),
            (left + side).roundToInt(), (top + side).roundToInt(),
        )
    }

    /** A sensible starting rack frame: just under the framed board. */
    private fun defaultRackRect(board: IntRect, w: Int, h: Int): IntRect {
        val boardH = (board.bottom - board.top).toDouble()
        val rackH = max(36.0, boardH * 0.16)
        var top = board.bottom + boardH * 0.09
        if (top + rackH > h) top = h - rackH
        if (top < 0) top = 0.0
        return IntRect(board.left, top.roundToInt(), board.right, (top + rackH).roundToInt())
    }

    private fun enterFraming(bitmap: Bitmap, image: RasterImage) {
        framingBitmap = bitmap
        framingImage = image
        framingBoardStage = true
        chosenBoardSize = savedBoardSize()
        // Issue #54: size the framing container to the IMAGE's
        // aspect ratio. BoardFrameView draws FIT_CENTER; with a
        // fixed-height box (previously 62% of screen height) a
        // full-display still was height-limited and drawn small in
        // the middle with large white margins — framing precisely
        // was unusable. With the container's aspect equal to the
        // image's, FIT_CENTER fills it exactly: no letterbox, and
        // the view-to-image transform is a pure scale from (0,0),
        // so the framed rectangle stays in image coordinates.
        // The column's horizontal padding is 48px on each side.
        val availWidth = resources.displayMetrics.widthPixels - 96
        val frameHeight = (availWidth.toDouble() * image.height / image.width).toInt()
        shotFrame.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            frameHeight,
        )
        shotImage.visibility = View.GONE
        overlay.visibility = View.GONE
        frameView.visibility = View.VISIBLE
        frameControls.visibility = View.VISIBLE
        rackConfirmControls.visibility = View.GONE
        frameView.mode = BoardFrameView.Mode.BOARD
        frameView.gridSize = chosenBoardSize
        frameSizeGroup.visibility = View.VISIBLE
        frameSizeGroup.check(chosenBoardSize)
        frameNoRackButton.visibility = View.GONE
        frameConfirmButton.text = "Confirm board frame"
        frameHint.text = "Frame the board: drag inside to move it, drag the " +
            "handles to resize, until the grid lines sit exactly on the cells."
        frameView.setImage(bitmap, defaultBoardRect(image.width, image.height))
    }

    private fun onFrameConfirm() {
        val image = framingImage ?: return
        if (framingBoardStage) {
            chosenBoardRect = frameView.getRect()
            prefs.edit().putInt("board_size", chosenBoardSize).apply()
            framingBoardStage = false
            frameView.mode = BoardFrameView.Mode.RACK
            frameSizeGroup.visibility = View.GONE
            frameNoRackButton.visibility = View.VISIBLE
            frameConfirmButton.text = "Confirm rack frame"
            frameHint.text = "Frame the rack: the frame is split into the rack's " +
                "7 slots. If this screen shows no rack, tap \"No rack\"."
            frameView.setRect(defaultRackRect(chosenBoardRect!!, image.width, image.height))
        } else {
            finishFraming(frameView.getRect())
        }
    }

    private fun cancelFraming() {
        exitFramingUi()
        shotImage.visibility = View.VISIBLE
        overlay.visibility = View.VISIBLE
        resultText.text = "Framing cancelled."
    }

    private fun exitFramingUi() {
        frameView.visibility = View.GONE
        frameControls.visibility = View.GONE
        rackConfirmControls.visibility = View.GONE
        shotFrame.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            (resources.displayMetrics.heightPixels * 0.45).toInt(),
        )
        pendingSlots = null
        pendingDetection = null
        pendingRackRect = null
    }

    /**
     * Both framing steps are done ([rackRect] null = the user chose
     * "No rack"). With a rack, the read slots are confirmed first
     * (letters are taken as read; blank/empty guesses can be flipped)
     * unless every slot read as a letter.
     */
    private fun finishFraming(rackRect: IntRect?) {
        val image = framingImage ?: return
        val boardRect = chosenBoardRect ?: return
        frameControls.visibility = View.GONE
        if (rackRect == null) {
            exitFramingUi()
            solveScreenshot(boardRect, null, null)
            return
        }
        resultText.text = "Reading the rack…"
        worker.execute {
            val det = detectFramed(
                image, boardRect, chosenBoardSize, rackRect,
            )
            val slots = readFramedRack(image, rackRect)
            runOnUiThread {
                if (!det.ok) {
                    exitFramingUi()
                    resultText.text = "The framed board area could not be read — try framing it again."
                    return@runOnUiThread
                }
                if (slots.all { it.state == RackSlotState.LETTER }) {
                    exitFramingUi()
                    solveScreenshot(boardRect, rackRect, det)
                } else {
                    pendingSlots = slots.toMutableList()
                    pendingDetection = det
                    pendingRackRect = rackRect
                    resultText.text = ""
                    renderRackStrip()
                    rackConfirmControls.visibility = View.VISIBLE
                }
            }
        }
    }

    /** Renders the 7-slot confirmation strip from [pendingSlots]. */
    private fun renderRackStrip() {
        val slots = pendingSlots ?: return
        rackStrip.removeAllViews()
        slots.forEachIndexed { i, slot ->
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
            }
            val label = TextView(this).apply {
                textSize = 24f
                gravity = Gravity.CENTER
                typeface = Typeface.MONOSPACE
                text = when (slot.state) {
                    RackSlotState.LETTER -> slot.letter.toString()
                    RackSlotState.BLANK -> "?"
                    RackSlotState.EMPTY -> "·"
                }
            }
            col.addView(label)
            if (slot.state != RackSlotState.LETTER) {
                val emptyBtn = Button(this).apply {
                    text = "Empty"
                    textSize = 11f
                    setOnClickListener {
                        pendingSlots?.set(i, RackSlot(
                            RackSlotState.EMPTY,
                        ))
                        renderRackStrip()
                    }
                }
                val wildBtn = Button(this).apply {
                    text = "Wild card"
                    textSize = 11f
                    setOnClickListener {
                        pendingSlots?.set(i, RackSlot(
                            RackSlotState.BLANK,
                        ))
                        renderRackStrip()
                    }
                }
                val selectedColor = android.graphics.Color.rgb(255, 193, 7)
                if (slot.state == RackSlotState.EMPTY) {
                    emptyBtn.setBackgroundColor(selectedColor)
                } else {
                    wildBtn.setBackgroundColor(selectedColor)
                }
                col.addView(emptyBtn)
                col.addView(wildBtn)
            }
            rackStrip.addView(col)
        }
    }

    /** The user confirmed the slot states: solve with exactly those. */
    private fun onRackConfirmSolve() {
        val slots = pendingSlots ?: return
        val det = pendingDetection ?: return
        val boardRect = chosenBoardRect ?: return
        val rackRect = pendingRackRect
        val (rack, display) = rackStrings(slots)
        val confirmed = det.withRack(rack, display)
        exitFramingUi()
        solveScreenshot(boardRect, rackRect, confirmed)
    }

    /** Runs the framed analysis for the screenshot flow and shows it. */
    private fun solveScreenshot(boardRect: IntRect, rackRect: IntRect?, precomputed: Detection?) {
        val image = framingImage ?: return
        val bitmap = framingBitmap ?: return
        resultText.text = "Analyzing…"
        worker.execute {
            val analysis = if (precomputed != null) {
                analyzeFramedDetection(
                    precomputed, chosenBoardSize, rackRect != null, Dictionaries.load(this),
                )
            } else {
                analyzeFramed(image, boardRect, chosenBoardSize, rackRect, Dictionaries.load(this))
            }
            runOnUiThread {
                shotImage.visibility = View.VISIBLE
                overlay.visibility = View.VISIBLE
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
                    when {
                        profile.assumed -> " (assumed from board size)"
                        det.fingerprintUsed -> " (layout matched)"
                        else -> " (from the board size you picked)"
                    },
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
        CaptureService.frameButtonListener = { show ->
            runOnUiThread { applyFrameButtonVisibility(show) }
        }
        applyFrameButtonVisibility(CaptureService.frameNeeded)
    }

    override fun onPause() {
        CaptureService.statusListener = null
        CaptureService.frameButtonListener = null
        super.onPause()
    }

    /** The Frame board button follows the service's one rule (issue #57). */
    private fun applyFrameButtonVisibility(show: Boolean) {
        frameButton.visibility = if (show) View.VISIBLE else View.GONE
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
