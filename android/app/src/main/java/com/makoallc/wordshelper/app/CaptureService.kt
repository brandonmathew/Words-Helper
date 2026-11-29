package com.makoallc.wordshelper.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.makoallc.wordshelper.core.CapturePlaneFacts
import com.makoallc.wordshelper.core.Detection
import com.makoallc.wordshelper.core.IntRect
import com.makoallc.wordshelper.core.LiveReadDiagnostic
import com.makoallc.wordshelper.core.RackSlot
import com.makoallc.wordshelper.core.RackSlotState
import com.makoallc.wordshelper.core.RasterImage
import com.makoallc.wordshelper.core.ReframeWatchdog
import com.makoallc.wordshelper.core.SettleTracker
import com.makoallc.wordshelper.core.analyzeFramedDetection
import com.makoallc.wordshelper.core.boardReadsAsBoard
import com.makoallc.wordshelper.core.boardSignature
import com.makoallc.wordshelper.core.defaultRackRect
import com.makoallc.wordshelper.core.detectFramed
import com.makoallc.wordshelper.core.isBlankFrame
import com.makoallc.wordshelper.core.rackSlotDiagnostics
import com.makoallc.wordshelper.core.rackStrings
import com.makoallc.wordshelper.core.readFramedRack
import com.makoallc.wordshelper.core.screenSignature
import com.makoallc.wordshelper.core.withRack
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Live capture (Stage 3/4): a media-projection foreground service.
 *
 * Flow: the activity obtains the user's screen-capture consent
 * (Android 14+ rules) and starts this service with the result. The
 * service mirrors the display into an ImageReader. Since issue #50
 * the board is NOT found automatically: the user frames it once per
 * session. Since issue #54 framing happens in a touchable overlay
 * over the running game (FramingOverlayView): the user drags the
 * board/rack frames over the real board and rack, confirms, checks
 * any glyph-less rack slots in the overlay, and the overlay then
 * returns to touch-through suggestion mode. Since issue #57 the
 * overlay opens ONLY when the user taps "Frame board" (the
 * notification action or the in-app button): beta.21 opened it by
 * itself on any settled screen, and the modal overlay then trapped
 * app switching. If the framed region stops reading as a board
 * across several settled screens, solving goes quiet instead —
 * the overlay never pops up, and the Frame board button reappears
 * as the prompt to reframe. The button is shown only while
 * framing is needed: no frame set, or a set frame gone stale. Each
 * frame is then read inside the session's rectangles, and the core
 * SettleTracker decides when a board has settled; a settled board is
 * solved at once and the answer is drawn into a touch-through
 * overlay window. Rescan re-reads within the current frame. The app
 * never plays the move itself.
 *
 * If the captured frames come back black — the game may be blocking
 * capture with FLAG_SECURE — the service says so in plain words
 * ("Capture returned blank frames…") instead of failing silently.
 *
 * Every framed read at framing time also saves a live-read
 * diagnostic bundle (issue #66): the converted frame's board and
 * rack crops as PNGs plus a text report of the numbers the reader
 * decided from (per-slot channel means and warm fractions under
 * both channel interpretations, the capture plane's strides and
 * raw bytes at the rack). Beta.24 and beta.25 failed identically
 * on-device under opposite channel interpretations, so the next
 * fix waits on measuring the actual device plane; the bundle is
 * offered on the main screen like the crash report (issue #45).
 * The diagnostic changes no detection behaviour.
 */
class CaptureService : Service() {

    companion object {
        const val ACTION_START = "com.makoallc.wordshelper.action.CAPTURE_START"
        const val ACTION_STOP = "com.makoallc.wordshelper.action.CAPTURE_STOP"
        const val ACTION_RESCAN = "com.makoallc.wordshelper.action.CAPTURE_RESCAN"
        const val ACTION_FRAME_REQUEST = "com.makoallc.wordshelper.action.CAPTURE_FRAME_REQUEST"
        const val ACTION_SET_FRAME = "com.makoallc.wordshelper.action.CAPTURE_SET_FRAME"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_OPEN_ACTIVITY = "open_activity"
        const val EXTRA_BOARD = "board_rect" // IntArray [l, t, r, b]
        const val EXTRA_RACK = "rack_rect" // IntArray [l, t, r, b], absent = no rack
        const val EXTRA_SIZE = "board_size"
        const val EXTRA_FRAME_W = "frame_width"
        const val EXTRA_FRAME_H = "frame_height"
        const val EXTRA_CONFIRMED_RACK = "confirmed_rack"
        const val EXTRA_CONFIRMED_RACK_DISPLAY = "confirmed_rack_display"

        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "live_capture"
        private const val BLANK_FRAMES_TO_REPORT = 3

        /** Latest human-readable status, for the activity to show. */
        @Volatile
        var lastStatus: String = "Live capture is off."
            private set

        /** Set by the activity while it is in the foreground. */
        @Volatile
        var statusListener: ((String) -> Unit)? = null

        /** Set by the activity while it is in the foreground. */
        @Volatile
        var frameButtonListener: ((Boolean) -> Unit)? = null

        /**
         * Whether the Frame board button should currently be shown
         * (issue #57): live capture is running AND framing is
         * needed — no frame set for the session, or the set frame
         * has stopped reading as a board. The notification action
         * and the in-app button both follow this one state.
         */
        @Volatile
        var frameNeeded: Boolean = false
            private set

        @Volatile
        var running: Boolean = false
            private set

        fun startIntent(context: Context, resultCode: Int, data: Intent): Intent =
            Intent(context, CaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }

        fun stopIntent(context: Context): Intent =
            Intent(context, CaptureService::class.java).apply { action = ACTION_STOP }

        fun rescanIntent(context: Context): Intent =
            Intent(context, CaptureService::class.java).apply { action = ACTION_RESCAN }

        /** Ask the service to open the framing overlay (button taps only, issue #57). */
        fun frameRequestIntent(context: Context, openActivity: Boolean): Intent =
            Intent(context, CaptureService::class.java).apply {
                action = ACTION_FRAME_REQUEST
                putExtra(EXTRA_OPEN_ACTIVITY, openActivity)
            }

        /** Hand the user's framed board/rack rectangles to the service. */
        fun setFrameIntent(
            context: Context,
            board: IntRect,
            size: Int,
            rack: IntRect?,
            frameWidth: Int,
            frameHeight: Int,
            confirmedRack: String?,
            confirmedRackDisplay: String?,
        ): Intent = Intent(context, CaptureService::class.java).apply {
            action = ACTION_SET_FRAME
            putExtra(EXTRA_BOARD, intArrayOf(board.left, board.top, board.right, board.bottom))
            if (rack != null) {
                putExtra(EXTRA_RACK, intArrayOf(rack.left, rack.top, rack.right, rack.bottom))
            }
            putExtra(EXTRA_SIZE, size)
            putExtra(EXTRA_FRAME_W, frameWidth)
            putExtra(EXTRA_FRAME_H, frameHeight)
            if (confirmedRack != null) {
                putExtra(EXTRA_CONFIRMED_RACK, confirmedRack)
                putExtra(EXTRA_CONFIRMED_RACK_DISPLAY, confirmedRackDisplay)
            }
        }
    }

    /** The user's framed board for this session (issue #50). */
    private data class SessionFrame(
        val board: IntRect,
        val size: Int,
        val rack: IntRect?,
        /** Size of the still the rectangles were framed on. */
        val frameWidth: Int,
        val frameHeight: Int,
    )

    @Volatile
    private var session: SessionFrame? = null

    @Volatile
    private var latestFrame: RasterImage? = null

    /**
     * The rack the user confirmed at framing time (issue #50). Applied
     * to detections until the first solve attempt; live re-reads after
     * that use the per-frame slot guesses, so play stays hands-free.
     */
    @Volatile
    private var pendingConfirmedRack: String? = null

    @Volatile
    private var pendingConfirmedRackDisplay: String? = null

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var readerThread: HandlerThread? = null
    private var overlayView: LiveOverlayView? = null
    private var displayWidth = 0
    private var displayHeight = 0

    private val pipeline = Executors.newSingleThreadExecutor()
    private val pipelineBusy = AtomicBoolean(false)

    // ---- live framing overlay state (issue #54) ----

    private var framingView: FramingOverlayView? = null

    @Volatile
    private var framingShowing = false

    /** Window operations are posted here: framing can be triggered from the pipeline thread. */
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Settle tracker over whole-screen signatures (frame watchdog). */
    private val screenTracker = SettleTracker()

    /** Consecutive settled reads that no longer read as a board. */
    private val watchdog = ReframeWatchdog()

    /**
     * The framed region has stopped reading as a board (watchdog
     * fired): solving stays quiet and the Frame board button is
     * shown again, but the framing overlay never opens by itself
     * (issue #57). Cleared by a readable read or a new frame.
     */
    @Volatile
    private var frameStale = false

    /** Last published Frame-board-button visibility (issue #57). */
    private var frameButtonShown = false

    /** Rectangles confirmed in the overlay, waiting for a clean frame to read the rack from. */
    private data class PendingFraming(
        val board: IntRect,
        val size: Int,
        val rack: IntRect,
    )

    @Volatile
    private var pendingFraming: PendingFraming? = null

    /** The rectangles of the framing currently in progress (slots stage included). */
    @Volatile
    private var framingBoard: IntRect? = null

    @Volatile
    private var framingSize: Int = 11

    @Volatile
    private var framingRack: IntRect? = null

    /** Framing overlay origin/view size at the last Confirm (issue #68), for the diagnostic. */
    @Volatile
    private var lastFramingOriginX: Int? = null

    @Volatile
    private var lastFramingOriginY: Int? = null

    @Volatile
    private var lastFramingViewW: Int? = null

    @Volatile
    private var lastFramingViewH: Int? = null

    private val tracker = SettleTracker()
    private var consecutiveBlankFrames = 0
    private var blankReported = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // The crash handler normally installs in WordsHelperApp.onCreate;
        // installing here too (idempotent) keeps the capture path covered
        // whatever order components start in (issue #45).
        WordsHelperApp.installCrashHandler()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Live capture", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (running) return START_STICKY
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA)
                if (data == null) {
                    setStatus("Capture could not start: the consent result was missing.")
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundWith("Live capture is on.")
                startCapture(resultCode, data)
            }
            ACTION_RESCAN -> {
                if (session == null) {
                    setStatus("Nothing to rescan yet — frame the board first.")
                } else {
                    tracker.reset()
                    overlayView?.clearSolution()
                    setStatus("Rescanning…")
                }
            }
            ACTION_FRAME_REQUEST -> {
                handleFrameRequest()
            }
            ACTION_SET_FRAME -> {
                val b = intent.getIntArrayExtra(EXTRA_BOARD)
                if (b != null && b.size == 4) {
                    val r = intent.getIntArrayExtra(EXTRA_RACK)
                    session = SessionFrame(
                        board = IntRect(b[0], b[1], b[2], b[3]),
                        size = intent.getIntExtra(EXTRA_SIZE, 11),
                        rack = if (r != null && r.size == 4) IntRect(r[0], r[1], r[2], r[3]) else null,
                        frameWidth = intent.getIntExtra(EXTRA_FRAME_W, displayWidth),
                        frameHeight = intent.getIntExtra(EXTRA_FRAME_H, displayHeight),
                    )
                    pendingConfirmedRack = intent.getStringExtra(EXTRA_CONFIRMED_RACK)
                    pendingConfirmedRackDisplay =
                        intent.getStringExtra(EXTRA_CONFIRMED_RACK_DISPLAY)
                    frameStale = false
                    watchdog.onReadable()
                    refreshFrameButton()
                    tracker.reset()
                    overlayView?.clearSolution()
                    setStatus("Board framed — watching the framed board for your move…")
                }
            }
            ACTION_STOP -> stopCapture()
        }
        return START_STICKY
    }

    /**
     * The ONLY way framing opens (issue #57): the user tapped the
     * "Frame board" notification action or the in-app button.
     * Nothing in the frame pipeline opens the overlay by itself.
     */
    private fun handleFrameRequest() {
        if (!running) {
            setStatus("Live capture is off — start it first, then frame the board.")
            return
        }
        rackEmptyReframes = 0
        showFramingOverlay()
    }

    // ---- framing overlay (issue #54) ----

    private fun savedBoardSize(): Int {
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        return if (prefs.getInt("board_size", 11) == 15) 15 else 11
    }

    /** A sensible starting board frame: centred, most of the display width. */
    private fun defaultBoardRect(w: Int, h: Int): IntRect {
        val side = minOf(w * 0.93, h * 0.72)
        val left = ((w - side) / 2).toInt()
        val top = minOf(h * 0.28, h - side).toInt()
        return IntRect(left, top, (left + side).toInt(), (top + side).toInt())
    }

    // The starting rack frame is the core's defaultRackRect,
    // measured against the real WWF layout (issue #59).

    /**
     * Shows the touchable framing overlay over whatever is on the
     * screen (the game). The suggestion overlay is swapped out
     * while framing is up. Initial rectangles come from the
     * current/previous session when there is one.
     */
    private fun showFramingOverlay() {
        if (framingShowing || !running) return
        val initial = session
        val board = framingBoard ?: initial?.board
            ?: defaultBoardRect(displayWidth, displayHeight)
        val rack = framingRack ?: initial?.rack
            ?: defaultRackRect(board, displayHeight)
        val view = FramingOverlayView(this)
        view.setup(
            board = board,
            size = framingBoard?.let { framingSize } ?: (initial?.size ?: savedBoardSize()),
            rack = rack,
            rackEnabled = if (initial != null && framingBoard == null) {
                initial.rack != null
            } else {
                framingRack != null || initial == null
            },
            // A rack from a confirmed session or an in-progress
            // framing was placed deliberately; a fresh default is a
            // guess that follows the board frame (issue #59).
            rackPlaced = framingRack != null || initial?.rack != null,
        )
        view.onConfirm = { b, size, r -> onFramingConfirmed(b, size, r) }
        view.onCancel = { onFramingCancelled() }
        view.onSlotsDone = { slots -> onSlotsConfirmed(slots) }
        view.onSlotsBack = { framingView?.showFrameStage() }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                // Same caveat as the suggestion overlay (issue
                // #68): the window's origin is NOT the display's
                // origin on the S25; FramingOverlayView measures
                // its on-screen origin and converts rects between
                // view and display coordinates itself.
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        framingView = view
        framingShowing = true
        mainHandler.post {
            removeOverlay()
            try {
                getSystemService(WindowManager::class.java).addView(view, params)
            } catch (e: Exception) {
                // Window refused (permission revoked mid-flight); the
                // state flags are reset so capture continues unframed.
                framingView = null
                framingShowing = false
                addOverlay()
            }
        }
        setStatus("Drag the frames over the board and rack, then tap Confirm.")
    }

    private fun removeFramingView() {
        val view = framingView
        framingView = null
        framingShowing = false
        if (view != null) {
            mainHandler.post {
                try {
                    getSystemService(WindowManager::class.java).removeView(view)
                } catch (e: Exception) {
                    // Already detached.
                }
            }
        }
    }

    /** Hides the framing overlay and restores the suggestion overlay. */
    private fun hideFramingOverlay() {
        if (!framingShowing) return
        removeFramingView()
        addOverlay()
    }

    /**
     * Frames confirmed in the overlay. With no rack, the session
     * starts at once. With a rack, the overlay hides and the next
     * clean captured frame (no overlay in it) is read: if every
     * slot read as a letter the session starts; otherwise the
     * overlay comes back in its slots stage for the Empty /
     * Wild card check.
     */
    private fun onFramingConfirmed(board: IntRect, size: Int, rack: IntRect?) {
        framingBoard = board
        framingSize = size
        framingRack = rack
        // The framing overlay's measured coordinate offset at
        // Confirm (issue #68), for the diagnostic bundle: [board]
        // and [rack] arrive already converted to display
        // coordinates by the view.
        framingView?.let { v ->
            val o = v.measuredOrigin()
            lastFramingOriginX = o[0]
            lastFramingOriginY = o[1]
            lastFramingViewW = v.width
            lastFramingViewH = v.height
        }
        getSharedPreferences("settings", MODE_PRIVATE).edit()
            .putInt("board_size", size).apply()
        hideFramingOverlay()
        if (rack == null) {
            completeSession(board, size, null, null, null)
        } else {
            pendingFraming = PendingFraming(board, size, rack)
            setStatus("Reading the rack…")
        }
    }

    /**
     * How many times this framing has already bounced back because
     * the framed rack read zero tiles (issue #59): the bounce
     * happens once per framing, so a deliberately reframed rack
     * that still reads empty reaches the slots stage instead of
     * looping.
     */
    private var rackEmptyReframes = 0

    /** Runs on the first clean frame after the frames were confirmed. */
    private fun finishFramingWithFrame(
        frame: RasterImage,
        pending: PendingFraming,
        planeFacts: CapturePlaneFacts?,
    ) {
        val det = detectFramed(frame, pending.board, pending.size, pending.rack)
        val slots = readFramedRack(frame, pending.rack)
        // Diagnostic bundle (issue #66): whatever this read
        // decided, save the pixels and numbers it decided from, so
        // the next diagnosis works from the device's actual frame
        // instead of a simulation. This changes nothing the read
        // does.
        saveLiveDiagnostic(frame, pending, det, planeFacts)
        if (!det.ok) {
            setStatus("The framed board area could not be read — try framing it again.")
            showFramingOverlay()
            return
        }
        if (slots.all { it.state == RackSlotState.EMPTY } && rackEmptyReframes == 0) {
            // A framed rack with no tile in ANY slot is a mis-frame,
            // not a rack: in issue #59 the rack frame sat on the bar
            // above the tiles and the slots stage presented seven
            // empty guesses on a full rack. Reopen framing on the
            // rack frame once instead.
            rackEmptyReframes = 1
            showFramingOverlay()
            framingView?.activateRack()
            setStatus(
                "No tiles found in the rack frame — drag the rack " +
                    "frame over your tiles, then tap Confirm.",
            )
            return
        }
        if (slots.all { it.state == RackSlotState.LETTER }) {
            completeSession(pending.board, pending.size, pending.rack, null, null)
        } else {
            showFramingOverlay()
            framingView?.showSlotsStage(slots)
            setStatus(
                "Check the rack slots in the overlay, then tap Solve. " +
                    "(A live-read diagnostic was saved — open Words Helper " +
                    "to view or share it.)",
            )
        }
    }

    /** Slots confirmed in the overlay: start the session with exactly those. */
    private fun onSlotsConfirmed(slots: List<RackSlot>) {
        val board = framingBoard ?: return
        val (rack, display) = rackStrings(slots)
        hideFramingOverlay()
        completeSession(board, framingSize, framingRack, rack, display)
    }

    private fun onFramingCancelled() {
        hideFramingOverlay()
        framingBoard = null
        framingRack = null
        pendingFraming = null
        rackEmptyReframes = 0
        // The session (if any) was never set aside, so cancelling a
        // reframe simply keeps the previous frame. Nothing reopens
        // by itself afterwards (issue #57).
        if (session != null) {
            setStatus("Reframe cancelled — keeping the previous frame.")
        } else {
            setStatus("Framing cancelled.")
        }
    }

    /** Starts (or replaces) the framed session and resumes watching. */
    private fun completeSession(
        board: IntRect,
        size: Int,
        rack: IntRect?,
        confirmedRack: String?,
        confirmedRackDisplay: String?,
    ) {
        session = SessionFrame(board, size, rack, displayWidth, displayHeight)
        framingBoard = null
        framingRack = null
        rackEmptyReframes = 0
        pendingConfirmedRack = confirmedRack
        pendingConfirmedRackDisplay = confirmedRackDisplay
        frameStale = false
        watchdog.onReadable()
        refreshFrameButton()
        tracker.reset()
        overlayView?.clearSolution()
        setStatus("Board framed — watching the framed board for your move…")
    }

    override fun onDestroy() {
        releaseCapture()
        running = false
        refreshFrameButton()
        pipeline.shutdownNow()
        super.onDestroy()
    }

    // ---- capture setup ----

    private fun startCapture(resultCode: Int, data: Intent) {
        if (!Settings.canDrawOverlays(this)) {
            setStatus("Capture stopped: Words Helper needs the 'draw over other apps' permission for the overlay.")
            stopCapture()
            return
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        getSystemService(WindowManager::class.java).defaultDisplay.getRealMetrics(metrics)
        displayWidth = metrics.widthPixels
        displayHeight = metrics.heightPixels

        val manager = getSystemService(MediaProjectionManager::class.java)
        val proj = manager.getMediaProjection(resultCode, data)
        projection = proj
        // Android 14 requires a registered callback before the virtual
        // display is created; it also tells us when capture ends.
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopCapture()
            }
        }, null)

        readerThread = HandlerThread("capture-frames").apply { start() }
        val handler = Handler(readerThread!!.looper)
        val imageReader = ImageReader.newInstance(
            displayWidth, displayHeight, PixelFormat.RGBA_8888, 3,
        )
        reader = imageReader
        imageReader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                if (pipelineBusy.compareAndSet(false, true)) {
                    // The plane facts must be captured from THIS
                    // image, before it closes (issue #66): they are
                    // the only record of what the device actually
                    // delivered for the frame that gets read.
                    val planeFacts = capturePlaneFacts(image)
                    val frame = imageToRaster(image)
                    pipeline.execute {
                        try {
                            processFrame(frame, planeFacts)
                        } finally {
                            pipelineBusy.set(false)
                        }
                    }
                }
            } finally {
                image.close()
            }
        }, handler)

        virtualDisplay = proj.createVirtualDisplay(
            "words-helper-capture",
            displayWidth, displayHeight, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader.surface, null, handler,
        )

        addOverlay()
        running = true
        refreshFrameButton()
        setStatus(
            "Live capture is on — switch to your game, then tap \"Frame " +
                "board\" in the Words Helper notification to frame the " +
                "board. Drag the frames over the board and rack, then " +
                "tap Confirm.",
        )
    }

    private fun stopCapture() {
        releaseCapture()
        running = false
        refreshFrameButton()
        setStatus("Live capture is off.")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releaseCapture() {
        session = null
        frameStale = false
        watchdog.onReadable()
        pendingFraming = null
        framingBoard = null
        framingRack = null
        removeFramingView()
        latestFrame = null
        pendingConfirmedRack = null
        pendingConfirmedRackDisplay = null
        virtualDisplay?.release()
        virtualDisplay = null
        reader?.close()
        reader = null
        projection?.stop()
        projection = null
        readerThread?.quitSafely()
        readerThread = null
        removeOverlay()
    }

    // ---- frame pipeline ----

    private fun processFrame(frame: RasterImage, planeFacts: CapturePlaneFacts?) {
        // While the framing overlay is up, the mirror shows the
        // overlay itself; frames feed nothing (issue #54).
        if (framingShowing) return
        // The first clean frame after the frames were confirmed is
        // spent reading the rack for the slots check.
        val pending = pendingFraming
        if (pending != null) {
            pendingFraming = null
            latestFrame = frame
            finishFramingWithFrame(frame, pending, planeFacts)
            return
        }
        if (isBlankFrame(frame)) {
            consecutiveBlankFrames++
            if (consecutiveBlankFrames >= BLANK_FRAMES_TO_REPORT && !blankReported) {
                blankReported = true
                setStatus(
                    "Capture returned blank frames — this game appears to block screen " +
                        "capture, so Words Helper cannot read the board. The screenshot " +
                        "flow still works.",
                )
            }
            tracker.observe("")
            return
        }
        consecutiveBlankFrames = 0
        blankReported = false
        latestFrame = frame

        // Screen-settle bookkeeping (issues #54/#57): when a NEW
        // screen settles — two consecutive frames with the same
        // whole-screen signature — check the framed region still
        // reads as a board. If it stops reading as one, the
        // watchdog marks the frame stale: solving goes quiet and
        // the Frame board button reappears as the prompt, but the
        // framing overlay NEVER opens by itself — beta.21 opened
        // it here (and on settle with no frame set), and the modal
        // overlay trapped app switching until it was dismissed.
        if (screenTracker.observe(screenSignature(frame))) {
            screenTracker.markHandled()
            val current = session
            if (current != null) {
                val det = detectFramed(
                    frame,
                    scaleRectToFrame(current.board, current, frame),
                    current.size,
                    current.rack?.let { scaleRectToFrame(it, current, frame) },
                )
                if (boardReadsAsBoard(det)) {
                    watchdog.onReadable()
                    if (frameStale) {
                        frameStale = false
                        refreshFrameButton()
                    }
                } else if (watchdog.onUnreadable()) {
                    frameStale = true
                    overlayView?.clearSolution()
                    refreshFrameButton()
                    setStatus(
                        "The framed area no longer reads as a board — " +
                            "tap \"Frame board\" in the Words Helper " +
                            "notification to frame it again.",
                    )
                }
            }
        }

        val sess = session
        if (sess == null) {
            // No frame yet: the board is only ever read inside a
            // user-framed rectangle (issue #50), and framing starts
            // only when the user taps Frame board (issue #57).
            val hint = "Live capture is on — tap \"Frame board\" in " +
                "the Words Helper notification to frame the board."
            if (lastStatus != hint) setStatus(hint)
            return
        }
        if (frameStale) {
            // The framed region no longer reads as a board: stay
            // quiet rather than solving garbage, until the user
            // reframes or the region reads as a board again.
            return
        }

        var detection = detectFramed(
            frame,
            scaleRectToFrame(sess.board, sess, frame),
            sess.size,
            sess.rack?.let { scaleRectToFrame(it, sess, frame) },
        )
        val confirmed = pendingConfirmedRack
        if (confirmed != null) {
            detection = detection.withRack(
                confirmed, pendingConfirmedRackDisplay ?: confirmed,
            )
        }
        val signature = boardSignature(detection)
        if (!tracker.observe(signature)) {
            if (signature.isEmpty()) {
                setStatus("Watching the framed board…")
            }
            return
        }
        // Settled: solve immediately, no correction screen.
        val analysis = analyzeFramedDetection(
            detection, sess.size, sess.rack != null, Dictionaries.load(this),
        )
        tracker.markHandled()
        // The framing-time rack confirmation has served its solve;
        // later re-reads use the per-frame slot guesses.
        pendingConfirmedRack = null
        pendingConfirmedRackDisplay = null
        val mv = analysis.move
        if (mv != null) {
            overlayView?.showSolution(
                frame.width, frame.height, displayWidth, displayHeight, detection, mv,
            )
            setStatus("Best move: ${mv.word} for ${mv.score} points.")
        } else {
            overlayView?.clearSolution()
            setStatus(analysis.message)
        }
    }

    /**
     * Maps a session rectangle (framed on a still of
     * [SessionFrame.frameWidth] x [SessionFrame.frameHeight]) into
     * the current frame's coordinate space. Identical sizes — the
     * normal case — return the rectangle unchanged.
     */
    private fun scaleRectToFrame(r: IntRect, sess: SessionFrame, frame: RasterImage): IntRect {
        if (sess.frameWidth <= 0 || sess.frameHeight <= 0 ||
            (sess.frameWidth == frame.width && sess.frameHeight == frame.height)
        ) {
            return r
        }
        val sx = frame.width.toDouble() / sess.frameWidth
        val sy = frame.height.toDouble() / sess.frameHeight
        return IntRect(
            (r.left * sx).toInt(), (r.top * sy).toInt(),
            (r.right * sx).toInt(), (r.bottom * sy).toInt(),
        )
    }

    /**
     * Converts a captured image to a RasterImage. The conversion
     * itself lives in the core ([RasterImage.fromCapturePlane]) so
     * it is unit-tested. Its byte order is the measured one
     * (issue #66's bundle: the plane bytes at a yellow tile are
     * `ff c1 07 ff` = R, G, B, A); the B, G, R, A reading shipped
     * in beta.25/26 on issue #64's inference was refuted by that
     * measurement and reverted in issue #68 — see the core's doc.
     */
    private fun imageToRaster(image: Image): RasterImage {
        val plane = image.planes[0]
        return RasterImage.fromCapturePlane(
            image.width, image.height, plane.buffer, plane.pixelStride, plane.rowStride,
        )
    }

    // ---- live-read diagnostic (issue #66) ----

    /**
     * Records the capture plane's own facts for [image] — strides,
     * buffer size, and the raw bytes at the framed rack (its rows'
     * first bytes and each slot centre's pixel bytes) — while the
     * image is still open. Until now the plane's byte order and
     * stride behaviour were only ever simulated; these are the
     * measured values from the frame that is about to be read.
     * When no framing is pending there is no rack to sample, and
     * the facts carry strides and sizes only.
     */
    private fun capturePlaneFacts(image: Image): CapturePlaneFacts {
        val plane = image.planes[0]
        val buf = plane.buffer.duplicate()
        val rowSamples = ArrayList<Pair<Int, String>>()
        val centers = ArrayList<String>()
        val rack = pendingFraming?.rack
        if (rack != null && plane.pixelStride > 0 && plane.rowStride > 0) {
            val leftX = rack.left.coerceIn(0, maxOf(0, image.width - 1))
            val rows = listOf(
                rack.top, (rack.top + rack.bottom) / 2, rack.bottom - 1,
            )
            for (y in rows) {
                if (y in 0 until image.height) {
                    planeHex(buf, y * plane.rowStride + leftX * plane.pixelStride,
                        CapturePlaneFacts.SAMPLE_BYTES)?.let { rowSamples.add(y to it) }
                }
            }
            val slotW = (rack.right - rack.left) / 7.0
            val cy = (rack.top + rack.bottom) / 2
            val byteCount = minOf(4, plane.pixelStride)
            for (i in 0 until 7) {
                val cx = (rack.left + slotW * (i + 0.5)).toInt()
                if (cx in 0 until image.width && cy in 0 until image.height) {
                    planeHex(buf, cy * plane.rowStride + cx * plane.pixelStride,
                        byteCount)?.let { centers.add(it) }
                }
            }
        }
        return CapturePlaneFacts(
            imageWidth = image.width,
            imageHeight = image.height,
            pixelStride = plane.pixelStride,
            rowStride = plane.rowStride,
            bufferCapacity = plane.buffer.capacity(),
            rackRowSamples = rowSamples,
            slotCenterBytes = centers,
        )
    }

    /** [count] bytes of [buf] at [offset] as lowercase hex, or null out of range. */
    private fun planeHex(buf: ByteBuffer, offset: Int, count: Int): String? {
        if (offset < 0 || count <= 0 || offset + count > buf.capacity()) return null
        val sb = StringBuilder()
        for (k in 0 until count) {
            if (k > 0) sb.append(' ')
            sb.append(String.format("%02x", buf.get(offset + k).toInt() and 0xFF))
        }
        return sb.toString()
    }

    /**
     * Saves the diagnostic bundle for one framed read (issue #66):
     * the report computed from the very raster the reader used,
     * plus the board and rack crops of that raster as lossless
     * PNGs. Runs on the pipeline thread; a failure here must never
     * break the read it measures, so it is fully guarded.
     */
    private fun saveLiveDiagnostic(
        frame: RasterImage,
        pending: PendingFraming,
        det: Detection,
        planeFacts: CapturePlaneFacts?,
    ) {
        try {
            val report = LiveReadDiagnostic(
                timestampMillis = System.currentTimeMillis(),
                appVersion = WordsHelperApp.versionLabel(),
                device = WordsHelperApp.deviceLabel(),
                androidVersion = WordsHelperApp.androidLabel(),
                frameWidth = frame.width,
                frameHeight = frame.height,
                boardRect = pending.board,
                boardSize = pending.size,
                rackRect = pending.rack,
                detection = det,
                slots = rackSlotDiagnostics(frame, pending.rack),
                plane = planeFacts,
                framingOriginX = lastFramingOriginX,
                framingOriginY = lastFramingOriginY,
                framingViewWidth = lastFramingViewW,
                framingViewHeight = lastFramingViewH,
                // The suggestion overlay's freshest measured origin
                // (issue #70): the value its drawing compensates by,
                // recorded so a bundle shows which window placement
                // the drawing believed in.
                suggestionOriginX = overlayView?.measuredOrigin()?.get(0),
                suggestionOriginY = overlayView?.measuredOrigin()?.get(1),
                suggestionViewWidth = overlayView?.width,
                suggestionViewHeight = overlayView?.height,
            ).format()
            val full = Bitmap.createBitmap(
                frame.pixels, frame.width, frame.height, Bitmap.Config.ARGB_8888,
            )
            WordsHelperApp.liveDiagnosticStore.save(
                report,
                rackPng = cropPngBytes(full, pending.rack),
                boardPng = cropPngBytes(full, pending.board),
            )
        } catch (e: Exception) {
            // Diagnostics are best-effort: the read itself already
            // happened and its outcome stands either way.
        }
    }

    /** The [r] region of [full] as lossless PNG bytes, clamped to the bitmap. */
    private fun cropPngBytes(full: Bitmap, r: IntRect): ByteArray? {
        val left = r.left.coerceIn(0, full.width - 1)
        val top = r.top.coerceIn(0, full.height - 1)
        val w = (r.right - r.left).coerceIn(1, full.width - left)
        val h = (r.bottom - r.top).coerceIn(1, full.height - top)
        val crop = Bitmap.createBitmap(full, left, top, w, h)
        val out = ByteArrayOutputStream()
        return if (crop.compress(Bitmap.CompressFormat.PNG, 100, out)) {
            out.toByteArray()
        } else {
            null
        }
    }

    // ---- overlay ----

    private fun addOverlay() {
        removeOverlay()
        val view = LiveOverlayView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                // Issue #54: lay the overlay out in screen
                // coordinates. NOTE (issue #68): this flag does NOT
                // put the window's own origin at the display's
                // origin on Brandon's S25 — the view's on-screen
                // origin is inset ~102px from the display top — so
                // views measure it with getLocationOnScreen and
                // convert; nothing may assume the two coincide.
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        getSystemService(WindowManager::class.java).addView(view, params)
        overlayView = view
    }

    private fun removeOverlay() {
        overlayView?.let {
            try {
                getSystemService(WindowManager::class.java).removeView(it)
            } catch (e: Exception) {
                // Already detached.
            }
        }
        overlayView = null
    }

    // ---- status + notification ----

    private fun setStatus(text: String) {
        lastStatus = text
        statusListener?.invoke(text)
        if (running || text != "Live capture is off.") {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, buildNotification(text))
        }
    }

    private fun startForegroundWith(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        lastStatus = text
    }

    /**
     * Recomputes whether the Frame board button should be shown
     * (issue #57) — live capture running AND framing needed (no
     * frame set, or the set frame has gone stale) — and, when that
     * changed, republishes it: the notification is rebuilt so its
     * Frame board action appears or disappears, and the activity
     * is told so its in-app button follows the same rule. Called
     * on every frame-state change: capture start/stop, frame
     * confirmed, watchdog stale/readable transitions.
     */
    private fun refreshFrameButton() {
        val show = running && (session == null || frameStale)
        if (show == frameButtonShown) return
        frameButtonShown = show
        frameNeeded = show
        frameButtonListener?.invoke(show)
        if (running) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, buildNotification(lastStatus))
        }
    }

    private fun buildNotification(text: String): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Words Helper live capture")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        // The Frame board action exists only while framing is
        // needed (issue #57); Rescan and Stop are always there.
        if (frameButtonShown) {
            builder.addAction(
                android.R.drawable.ic_menu_crop, "Frame board",
                PendingIntent.getService(
                    this, 3, frameRequestIntent(this, openActivity = true),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
        }
        return builder
            .addAction(
                android.R.drawable.ic_menu_search, "Rescan",
                PendingIntent.getService(
                    this, 1, rescanIntent(this),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel, "Stop",
                PendingIntent.getService(
                    this, 2, stopIntent(this),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .build()
    }
}
