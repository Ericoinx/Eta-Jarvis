package io.github.mangi.eta.agent.screen

import android.app.Activity
import android.app.Notification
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
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.view.WindowManager
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.AppStrings
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Continuous capture of the main display through MediaProjection, model- and provider-agnostic.
 *
 * Frames are scaled so the long edge is at most [MAX_LONG_EDGE] px, throttled to about
 * [ScreenFrameHub.TARGET_FPS] fps and published to [ScreenFrameHub]. The display only produces a
 * frame when its content changes, so a perfectly still screen yields fewer frames; the last frame
 * then stays current.
 */
class ScreenStreamService : Service() {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var lastAcceptedNanos = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                if (code != Activity.RESULT_OK || data == null) {
                    ScreenFrameHub.onStopped("permission_denied")
                    stopSelf()
                } else {
                    start(code, data)
                }
            }
            ACTION_STOP -> {
                release(null)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun start(code: Int, data: Intent) {
        if (projection != null) return
        try {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } catch (error: RuntimeException) {
            AndroidAgentLogger.warn("EtaScreenStream foreground failed: type=${error.javaClass.simpleName}")
            ScreenFrameHub.onStopped("foreground_failed")
            stopSelf()
            return
        }
        val manager = getSystemService(MediaProjectionManager::class.java)
        val mp = runCatching { manager.getMediaProjection(code, data) }.getOrNull()
        if (mp == null) {
            ScreenFrameHub.onStopped("projection_unavailable")
            stopSelf()
            return
        }
        projection = mp
        val handlerThread = HandlerThread("EtaScreenStream").also { it.start() }
        thread = handlerThread
        val handler = Handler(handlerThread.looper)
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                handler.post { release("projection_stopped"); stopSelf() }
            }
        }, handler)

        val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        // Joyride's fixed pixel budget: 540 px short edge, even dimensions, never shrunk under load
        // (frames are dropped instead), so coordinates always map back to the screen linearly.
        val (width, height) = ScreenFrameMath.captureSize(bounds.width(), bounds.height())
        val scale = width.toFloat() / bounds.width()
        val dpi = max(120, (resources.displayMetrics.densityDpi * scale).roundToInt())
        val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        reader = imageReader
        imageReader.setOnImageAvailableListener({ source -> onImage(source, width, height) }, handler)
        display = runCatching {
            mp.createVirtualDisplay(
                "EtaScreenStream", width, height, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.surface, null, handler,
            )
        }.onFailure {
            AndroidAgentLogger.warn("EtaScreenStream virtual display failed: type=${it.javaClass.simpleName}")
        }.getOrNull()
        if (display == null) {
            release("virtual_display_failed")
            stopSelf()
            return
        }
        ScreenFrameHub.onStarted(width, height, SOURCE)
        handler.postDelayed(statusTick, STATUS_INTERVAL_MS)
        sampleOrigin = SystemClock.uptimeMillis()
        sampleIndex = 0L
        handler.post(sampleTick)
    }

    private var sampleOrigin = 0L
    private var sampleIndex = 0L

    /** Drift-free 20 Hz sampler (every 50 ms) on the capture thread. */
    private val sampleTick = object : Runnable {
        override fun run() {
            if (projection == null) return
            ScreenFrameHub.sample(System.nanoTime())
            val looper = thread?.looper ?: return
            sampleIndex++
            var next = sampleOrigin + sampleIndex * SAMPLE_INTERVAL_MS
            val now = SystemClock.uptimeMillis()
            if (next < now) {
                // Thread was busy: skip missed ticks instead of bursting.
                sampleIndex = (now - sampleOrigin) / SAMPLE_INTERVAL_MS + 1
                next = sampleOrigin + sampleIndex * SAMPLE_INTERVAL_MS
            }
            Handler(looper).postAtTime(this, next)
        }
    }

    /** Keeps the ongoing notification showing the real frame rate. */
    private val statusTick = object : Runnable {
        override fun run() {
            if (projection == null) return
            val fps = ScreenFrameHub.stats.value.fps.roundToInt()
            runCatching {
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(fps))
            }
            thread?.looper?.let { Handler(it).postDelayed(this, STATUS_INTERVAL_MS) }
        }
    }

    private fun onImage(source: ImageReader, width: Int, height: Int) {
        val image = runCatching { source.acquireLatestImage() }.getOrNull() ?: return
        try {
            val now = System.nanoTime()
            if (now - lastAcceptedNanos < MIN_INTERVAL_NANOS) {
                ScreenFrameHub.noteDropped()
                return
            }
            lastAcceptedNanos = now
            val plane = image.planes[0]
            val buffer = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val rowBytes = width * 4
            val pixels = ScreenFrameHub.obtainBuffer(rowBytes * height)
            if (pixelStride == 4 && rowStride == rowBytes) {
                buffer.position(0)
                buffer.get(pixels, 0, minOf(pixels.size, buffer.remaining()))
            } else {
                for (row in 0 until height) {
                    buffer.position(row * rowStride)
                    buffer.get(pixels, row * rowBytes, minOf(rowBytes, buffer.remaining()))
                }
            }
            ScreenFrameHub.publish(pixels, width, height, now)
        } catch (error: RuntimeException) {
            AndroidAgentLogger.warnThrottled("eta_screen_stream_frame_failed") {
                "EtaScreenStream frame copy failed: type=${error.javaClass.simpleName}"
            }
        } finally {
            image.close()
        }
    }

    private fun release(error: String?) {
        runCatching { display?.release() }
        display = null
        runCatching { reader?.close() }
        reader = null
        val mp = projection
        projection = null
        runCatching { mp?.stop() }
        thread?.quitSafely()
        thread = null
        if (ScreenFrameHub.running || error != null) ScreenFrameHub.onStopped(error)
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    override fun onDestroy() {
        release(null)
        super.onDestroy()
    }

    private fun notification(fps: Int? = null): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                AppStrings.get(R.string.screen_stream_channel, "Live screen stream"),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        val stop = PendingIntent.getService(
            this, 0, Intent(this, ScreenStreamService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(AppStrings.get(R.string.screen_stream_title, "Eta is viewing the screen"))
            .setContentText(
                if (fps != null) {
                    getString(R.string.screen_stream_text_fps, fps, ScreenFrameHub.stats.value.contentFps.roundToInt())
                } else {
                    AppStrings.get(
                        R.string.screen_stream_text,
                        "Live frames for the voice assistant. They stay on this device until a request needs one.",
                    )
                },
            )
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(
                Notification.Action.Builder(
                    null, AppStrings.get(R.string.screen_stream_stop, "Stop viewing"), stop,
                ).build(),
            )
            .build()
    }

    companion object {
        internal const val ACTION_START = "io.github.mangi.eta.screen.START"
        internal const val ACTION_STOP = "io.github.mangi.eta.screen.STOP"
        internal const val EXTRA_RESULT_CODE = "result_code"
        internal const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL = "eta_screen_stream"
        private const val NOTIFICATION_ID = 4207
        private const val SOURCE = "media_projection"
        private const val STATUS_INTERVAL_MS = 2_000L
        /** Content frames are copied at most 30 times a second (Joyride MAX_FPS); extra ones are dropped. */
        const val MAX_CONTENT_FPS = 30
        /** 32 ms: a 60 Hz display delivers every second frame (30 fps); never shrink resolution instead. */
        private const val MIN_INTERVAL_NANOS = 32_000_000L
        /** Fixed sampling clock of the newest frame. */
        private const val SAMPLE_INTERVAL_MS = 1_000L / ScreenFrameHub.TARGET_FPS

        @Volatile
        private var requestPendingUptime = 0L

        /**
         * Starts the stream if it is not running: asks the system for screen-capture consent through
         * a transparent activity (Android shows its dialog unless capture is already authorised).
         */
        fun ensureRunning(context: Context): Boolean {
            if (ScreenFrameHub.running) return true
            val now = SystemClock.uptimeMillis()
            if (now - requestPendingUptime < REQUEST_DEBOUNCE_MS) return false
            requestPendingUptime = now
            val app = context.applicationContext
            if (RootAccess.isGranted && !rootGrantTried) {
                // Rooted phone: allow PROJECT_MEDIA once, so Android hands out capture without a dialog
                // (the system consent activity auto-approves an app that holds this app-op).
                rootGrantTried = true
                Thread({
                    val ok = runCatching {
                        val process = ProcessBuilder("su", "-c", "appops set ${app.packageName} PROJECT_MEDIA allow")
                            .redirectErrorStream(true).start()
                        process.waitFor(4, java.util.concurrent.TimeUnit.SECONDS) && process.exitValue() == 0
                    }.getOrDefault(false)
                    AndroidAgentLogger.info("EtaScreenStream root PROJECT_MEDIA pre-grant ok=$ok")
                    launchConsent(app)
                }, "EtaScreenStreamGrant").start()
                return false
            }
            launchConsent(app)
            return false
        }

        private fun launchConsent(context: Context) {
            runCatching {
                context.startActivity(
                    Intent(context, ScreenCaptureConsentActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
                )
            }.onFailure {
                AndroidAgentLogger.warn("EtaScreenStream consent launch failed: type=${it.javaClass.simpleName}")
                ScreenFrameHub.onStopped("consent_launch_failed")
            }
        }

        @Volatile
        private var rootGrantTried = false

        /** Starts (if needed) and waits up to [timeoutMs] for the first frame. */
        suspend fun awaitRunning(context: Context, timeoutMs: Long): Boolean {
            if (ScreenFrameHub.running && ScreenFrameHub.latestFrame != null) return true
            ensureRunning(context)
            return withTimeoutOrNull(timeoutMs) {
                while (!(ScreenFrameHub.running && ScreenFrameHub.latestFrame != null)) delay(50)
                true
            } == true
        }

        fun stop(context: Context) {
            if (!ScreenFrameHub.running) return
            runCatching {
                context.startService(Intent(context, ScreenStreamService::class.java).setAction(ACTION_STOP))
            }
        }

        internal fun deliverConsent(context: Context, resultCode: Int, data: Intent?) {
            requestPendingUptime = 0L
            context.startForegroundService(
                Intent(context, ScreenStreamService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_RESULT_CODE, resultCode)
                    .putExtra(EXTRA_RESULT_DATA, data),
            )
        }

        private const val REQUEST_DEBOUNCE_MS = 4_000L
    }
}
