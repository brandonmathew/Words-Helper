package com.makoallc.wordshelper.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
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
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.makoallc.wordshelper.core.IntRect
import com.makoallc.wordshelper.core.RasterImage
import com.makoallc.wordshelper.core.SettleTracker
import com.makoallc.wordshelper.core.analyzeFramedDetection
import com.makoallc.wordshelper.core.boardSignature
import com.makoallc.wordshelper.core.detectFramed
import com.makoallc.wordshelper.core.isBlankFrame
import com.makoallc.wordshelper.core.withRack
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Live capture (Stage 3/4): a media-projection foreground service.
 *
 * Flow: the activity obtains the user's screen-capture consent
 * (Android 14+ rules) and starts this service with the result. The
 * service mirrors the display into an ImageReader. Since issue #50
 * the board is NOT found automatically: the user frames it once per
 * session (a "Frame board" request snapshots the current display;
 * the activity shows the framing UI over that still and sends the
 * chosen board/rack rectangles back as a session). Each frame is
 * then read inside the session's rectangles, and the core
 * SettleTracker decides when a board has settled; a settled board is
 * solved at once and the answer is drawn into a touch-through
 * overlay window. Reframe reopens the framing UI (the game view may
 * have moved); Rescan re-reads within the current frame. The app
 * never plays the move itself.
 *
 * If the captured frames come back black — the game may be blocking
 * capture with FLAG_SECURE — the service says so in plain words
 * ("Capture returned blank frames…") instead of failing silently.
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

        /**
         * A captured still waiting for the activity's framing UI
         * (issue #50). Set by a frame request; the activity consumes
         * it (and clears it) when it opens the framing UI.
         */
        @Volatile
        var pendingFramingFrame: RasterImage? = null

        /** Set by the activity while it is in the foreground. */
        @Volatile
        var framingListener: (() -> Unit)? = null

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

        /** Ask the service to snapshot the current display for framing. */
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
                handleFrameRequest(intent.getBooleanExtra(EXTRA_OPEN_ACTIVITY, false))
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
     * Snapshots the latest captured frame for the framing UI. The
     * still must show the GAME, so this is normally triggered from
     * the notification while the game is in the foreground; the
     * activity is then opened over it. If the activity is already in
     * the foreground it consumes the still via [framingListener].
     */
    private fun handleFrameRequest(openActivity: Boolean) {
        val frame = latestFrame
        if (frame == null || isBlankFrame(frame)) {
            setStatus(
                "No usable frame yet — switch to your game first, " +
                    "then tap Frame board again.",
            )
            return
        }
        pendingFramingFrame = frame
        framingListener?.invoke()
        if (openActivity) {
            try {
                startActivity(
                    Intent(this, MainActivity::class.java).apply {
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP,
                        )
                        putExtra(MainActivity.EXTRA_OPEN_FRAMING, true)
                    },
                )
            } catch (e: Exception) {
                // Background activity starts can be refused; the still
                // stays pending and the activity picks it up on resume.
                setStatus("Frame captured — open Words Helper to frame the board.")
            }
        }
    }

    override fun onDestroy() {
        releaseCapture()
        running = false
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
                    val frame = imageToRaster(image)
                    pipeline.execute {
                        try {
                            processFrame(frame)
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
        setStatus(
            "Live capture is on — switch to your game, then tap \"Frame board\" " +
                "in the Words Helper notification to frame the board and rack.",
        )
    }

    private fun stopCapture() {
        releaseCapture()
        running = false
        setStatus("Live capture is off.")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releaseCapture() {
        session = null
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

    private fun processFrame(frame: RasterImage) {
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

        val sess = session
        if (sess == null) {
            // No frame yet: the board is only ever read inside a
            // user-framed rectangle (issue #50).
            val hint = "Live capture is on — switch to your game, then tap " +
                "\"Frame board\" in the Words Helper notification to frame " +
                "the board and rack."
            if (lastStatus != hint) setStatus(hint)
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
     * Converts a captured image to a RasterImage. ImageReader's
     * RGBA_8888 planes store bytes in R, G, B, A order per pixel (with
     * possible row padding) — the channel order matters exactly as it
     * did for the Windows BGRA bug (issue #21): the detector's rack
     * search keys on red minus blue, so swapped channels would make
     * every rack tile invisible.
     */
    private fun imageToRaster(image: Image): RasterImage {
        val width = image.width
        val height = image.height
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val px = IntArray(width * height)
        val row = ByteArray(rowStride)
        for (y in 0 until height) {
            buffer.position(y * rowStride)
            buffer.get(row, 0, minOf(rowStride, buffer.remaining()))
            for (x in 0 until width) {
                val o = x * pixelStride
                val r = row[o].toInt() and 0xFF
                val g = row[o + 1].toInt() and 0xFF
                val b = row[o + 2].toInt() and 0xFF
                val a = if (pixelStride >= 4) row[o + 3].toInt() and 0xFF else 0xFF
                px[y * width + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return RasterImage(width, height, px)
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
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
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

    private fun buildNotification(text: String) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Words Helper live capture")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                android.R.drawable.ic_menu_crop, "Frame board",
                PendingIntent.getService(
                    this, 3, frameRequestIntent(this, openActivity = true),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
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
