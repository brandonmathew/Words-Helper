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
import com.makoallc.wordshelper.core.RasterImage
import com.makoallc.wordshelper.core.SettleTracker
import com.makoallc.wordshelper.core.analyzeDetection
import com.makoallc.wordshelper.core.boardSignature
import com.makoallc.wordshelper.core.detectBoard
import com.makoallc.wordshelper.core.isBlankFrame
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Live capture (Stage 3/4): a media-projection foreground service.
 *
 * Flow: the activity obtains the user's screen-capture consent
 * (Android 14+ rules) and starts this service with the result. The
 * service mirrors the display into an ImageReader, runs each latest
 * frame through the detector, and lets the core SettleTracker decide
 * when a board has settled; a settled board is solved at once (no
 * correction screen) and the answer is drawn into a touch-through
 * overlay window. A Rescan action resets the tracker so the current
 * board is read again. The app never plays the move itself.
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
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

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
    }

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
                startForegroundWith("Watching for a board…")
                startCapture(resultCode, data)
            }
            ACTION_RESCAN -> {
                tracker.reset()
                overlayView?.clearSolution()
                setStatus("Rescanning…")
            }
            ACTION_STOP -> stopCapture()
        }
        return START_STICKY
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
        setStatus("Watching for a board…")
    }

    private fun stopCapture() {
        releaseCapture()
        running = false
        setStatus("Live capture is off.")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releaseCapture() {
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

        val detection = detectBoard(frame)
        val signature = boardSignature(detection)
        if (!tracker.observe(signature)) {
            if (signature.isEmpty()) {
                setStatus("Watching for a board…")
            }
            return
        }
        // Settled: solve immediately, no correction screen.
        val analysis = analyzeDetection(detection, Dictionaries.load(this))
        tracker.markHandled()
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
