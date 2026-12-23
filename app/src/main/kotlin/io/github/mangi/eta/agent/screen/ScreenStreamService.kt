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
        val scale = minOf(1f, MAX_LONG_EDGE.toFloat() / max(bounds.width(), bounds.height()))
        val width = ((bounds.width() * scale).roundToInt() / 2) * 2
        val height = ((bounds.height() * scale).roundToInt() / 2) * 2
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

    private fun notification(): Notification {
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
                AppStrings.get(
                    R.string.screen_stream_text,
                    "Live frames for the voice assistant. They stay on this device until a request needs one.",
                ),
            )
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
        /** Long edge cap keeps a 20 fps copy cheap on 1080p+ phones (e.g. 1080x2400 -> 576x1280). */
        const val MAX_LONG_EDGE = 1280
        /** 45 ms lets a 60 Hz display deliver every third frame, i.e. 20 fps. */
        private const val MIN_INTERVAL_NANOS = 45_000_000L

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
            return runCatching {
                context.startActivity(
                    Intent(context, ScreenCaptureConsentActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
                )
                false
            }.getOrElse {
                AndroidAgentLogger.warn("EtaScreenStream consent launch failed: type=${it.javaClass.simpleName}")
                false
            }
        }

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
