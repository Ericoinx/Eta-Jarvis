package io.github.mangi.eta.agent.screen

import android.graphics.Bitmap
import android.os.SystemClock
import io.github.mangi.eta.core.AndroidAgentLogger
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

/**
 * In-process transport for the live screen stream.
 *
 * The capture side publishes up to ~20 frames per second; consumers never block it. The agent
 * loop does not analyse every frame: it asks for the latest (or a cursor-free) frame when it needs
 * to look, or waits for the picture to change / settle after an action.
 */
internal object ScreenFrameHub {
    data class Stats(
        val running: Boolean = false,
        val width: Int = 0,
        val height: Int = 0,
        /** Fixed-rate sampling of the newest frame (what the agent can read), about [TARGET_FPS]. */
        val fps: Float = 0f,
        /** New pictures Android actually delivered per second (it only sends one when the screen changes). */
        val contentFps: Float = 0f,
        val samples: Long = 0L,
        val frames: Long = 0L,
        val dropped: Long = 0L,
        val lastFrameUptimeMs: Long = 0L,
        val source: String = "none",
        val error: String? = null,
    )

    class Frame internal constructor(
        val sequence: Long,
        val width: Int,
        val height: Int,
        val arrivalNanos: Long,
        val uptimeMs: Long,
        val signature: IntArray,
        internal val pixels: ByteArray,
    ) {
        internal var readers = 0
        internal var released = false

        /**
         * Copies the frame into a new software bitmap owned by the caller, or null when the capture
         * side already recycled this frame's buffer (ask the hub for the latest frame again).
         */
        fun toBitmap(): Bitmap? {
            synchronized(lock) {
                if (released) return null
                readers++
            }
            return try {
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
                    it.copyPixelsFromBuffer(ByteBuffer.wrap(pixels))
                }
            } finally {
                synchronized(lock) { readers-- }
            }
        }
    }

    /** Implemented by visible Eta overlays (the floating cursor) that must stay out of processed frames. */
    interface CaptureShield {
        val visibleOnScreen: Boolean
        /** Hide visually (main thread); the next frames will not contain the overlay. */
        fun hideForCapture()
        fun restoreAfterCapture()
    }

    private val mutableStats = MutableStateFlow(Stats())
    val stats: StateFlow<Stats> = mutableStats.asStateFlow()
    private val listeners = CopyOnWriteArraySet<(Frame) -> Unit>()
    private val shields = CopyOnWriteArraySet<CaptureShield>()
    private val meter = FrameRateMeter()
    private val sampleMeter = FrameRateMeter()
    private var samples = 0L
    private val lock = Object()

    @Volatile private var latest: Frame? = null
    @Volatile private var actionSignature: IntArray? = null
    @Volatile private var actionUptimeMs = 0L
    private var sequence = 0L
    private var dropped = 0L
    private var lastLogUptime = 0L
    private var framesSinceLog = 0
    private var spare: ByteArray? = null

    val latestFrame: Frame? get() = latest
    val running: Boolean get() = mutableStats.value.running

    fun addListener(listener: (Frame) -> Unit) { listeners += listener }
    fun removeListener(listener: (Frame) -> Unit) { listeners -= listener }
    fun addShield(shield: CaptureShield) { shields += shield }
    fun removeShield(shield: CaptureShield) { shields -= shield }

    internal fun onStarted(width: Int, height: Int, source: String) {
        synchronized(lock) { latest = null; sequence = 0; dropped = 0; samples = 0 }
        mutableStats.value = Stats(running = true, width = width, height = height, source = source)
        AndroidAgentLogger.info("EtaScreenStream started source=$source size=${width}x$height targetFps=$TARGET_FPS")
    }

    internal fun onStopped(error: String? = null) {
        synchronized(lock) { latest = null }
        mutableStats.value = Stats(running = false, error = error)
        AndroidAgentLogger.info("EtaScreenStream stopped error=${error ?: "none"}")
    }

    internal fun noteDropped() { synchronized(lock) { dropped++ } }

    /** Buffer the capture thread may fill for the next frame (recycled from the frame it replaces). */
    internal fun obtainBuffer(size: Int): ByteArray = synchronized(lock) {
        spare?.takeIf { it.size == size }?.also { spare = null } ?: ByteArray(size)
    }

    internal fun publish(pixels: ByteArray, width: Int, height: Int, arrivalNanos: Long) {
        val signature = ScreenFrameMath.signature(pixels, width, height)
        val frame: Frame
        val stats: Stats
        synchronized(lock) {
            sequence++
            frame = Frame(sequence, width, height, arrivalNanos, SystemClock.uptimeMillis(), signature, pixels)
            latest?.let { previous ->
                if (previous.pixels.size == pixels.size && previous.readers == 0) {
                    previous.released = true
                    spare = previous.pixels
                }
            }
            latest = frame
            meter.mark(arrivalNanos)
            stats = mutableStats.value.copy(
                running = true,
                width = width,
                height = height,
                contentFps = meter.fps(arrivalNanos),
                frames = sequence,
                dropped = dropped,
                lastFrameUptimeMs = frame.uptimeMs,
            )
        }
        mutableStats.value = stats
        listeners.forEach { listener -> runCatching { listener(frame) } }
    }

    /**
     * Fixed [TARGET_FPS] Hz sampling tick from the capture thread: the newest frame is read at a steady
     * rate whether or not Android delivered a new picture (a still screen keeps its last frame current).
     */
    internal fun sample(nowNanos: Long) {
        val stats: Stats
        synchronized(lock) {
            if (latest == null) return
            samples++
            sampleMeter.mark(nowNanos)
            stats = mutableStats.value.copy(
                fps = sampleMeter.fps(nowNanos),
                contentFps = meter.fps(nowNanos),
                samples = samples,
            )
        }
        mutableStats.value = stats
        val now = SystemClock.uptimeMillis()
        framesSinceLog++
        if (now - lastLogUptime >= 1_000L) {
            AndroidAgentLogger.info(
                "EtaScreenStream fps=${"%.1f".format(java.util.Locale.US, stats.fps)} " +
                    "content_fps=${"%.1f".format(java.util.Locale.US, stats.contentFps)} " +
                    "samples=${stats.samples} frames=${stats.frames} dropped=${stats.dropped} " +
                    "sampled_1s=$framesSinceLog size=${stats.width}x${stats.height}",
            )
            lastLogUptime = now
            framesSinceLog = 0
        }
    }

    /** Frame that arrived after [afterNanos], waiting up to [timeoutMs]. */
    suspend fun awaitFrameAfter(afterNanos: Long, timeoutMs: Long): Frame? = withTimeoutOrNull(timeoutMs) {
        var frame = latest
        while ((frame == null || frame.arrivalNanos <= afterNanos) && running) {
            delay(POLL_MS)
            frame = latest
        }
        frame?.takeIf { it.arrivalNanos > afterNanos }
    }

    /**
     * Latest frame with Eta's own cursor hidden. When the cursor is on screen it is faded for one or
     * two display frames so the stream captures the app underneath, then restored.
     */
    suspend fun cleanFrame(timeoutMs: Long = 700L): Frame? {
        val visible = shields.filter { it.visibleOnScreen }
        if (visible.isEmpty()) return latest
        val hiddenAt = withContext(Dispatchers.Main.immediate) {
            visible.forEach { it.hideForCapture() }
            System.nanoTime()
        }
        return try {
            // One composition after the overlay hid; frames arriving before that may still show it.
            awaitFrameAfter(hiddenAt + SHIELD_SETTLE_NANOS, timeoutMs)
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                visible.forEach { it.restoreAfterCapture() }
            }
        }
    }

    /** Latest clean frame as a bitmap, retrying once if the buffer was recycled mid-copy. */
    suspend fun cleanBitmap(timeoutMs: Long = 700L): Pair<Frame, Bitmap>? {
        repeat(2) {
            val frame = cleanFrame(timeoutMs) ?: return null
            frame.toBitmap()?.let { return frame to it }
        }
        return null
    }

    /** Called when an agent gesture starts, so the result can be compared with the picture before it. */
    fun markAction() {
        actionSignature = latest?.signature
        actionUptimeMs = SystemClock.uptimeMillis()
    }

    data class VisualCheck(val changed: Boolean, val settled: Boolean, val waitedMs: Long, val frames: Int)

    /**
     * After an action: adaptive settle. Returns as soon as the picture differs from the one before the
     * action (and has held for [stableMs], 0 = the first changed frame), or after [maxWaitMs] (~300 ms).
     * Returns null when no live stream is running.
     */
    suspend fun awaitVisualResult(maxWaitMs: Long = 300L, stableMs: Long = 0L): VisualCheck? {
        if (!running || latest == null) return null
        val before = actionSignature
        val started = SystemClock.uptimeMillis()
        var frames = 0
        var lastSeq = latest?.sequence ?: 0L
        var lastChangeAt = started
        var reference = latest?.signature
        var changed = before != null && ScreenFrameMath.changed(before, reference)
        while (SystemClock.uptimeMillis() - started < maxWaitMs) {
            delay(POLL_MS)
            val frame = latest ?: break
            if (frame.sequence != lastSeq) {
                frames++
                lastSeq = frame.sequence
                if (ScreenFrameMath.changed(reference, frame.signature)) lastChangeAt = SystemClock.uptimeMillis()
                reference = frame.signature
                if (before != null && ScreenFrameMath.changed(before, frame.signature)) changed = true
            }
            if (changed && SystemClock.uptimeMillis() - lastChangeAt >= stableMs) {
                return VisualCheck(changed = true, settled = true, waitedMs = SystemClock.uptimeMillis() - started, frames = frames)
            }
        }
        return VisualCheck(
            changed = changed,
            settled = SystemClock.uptimeMillis() - lastChangeAt >= stableMs,
            waitedMs = SystemClock.uptimeMillis() - started,
            frames = frames,
        )
    }

    const val TARGET_FPS = 20
    private const val POLL_MS = 15L
    private const val SHIELD_SETTLE_NANOS = 34_000_000L
}
