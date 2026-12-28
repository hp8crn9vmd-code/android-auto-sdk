package auto.phone.sdk

/** How the car kept up with the video at one moment. */
data class VideoLink(
    /** Whether the values below say anything: the car shows the video and its link can be measured. */
    val measurable: Boolean,
    val pendingFrames: Int,
    /** Times the waiting frames overflowed and were dropped. */
    val overflows: Long,
    /** From sending a frame to the car's answer, which includes its decoder. */
    val ackLatencyMs: Long,
    /** From the SDK's queue to the socket. It grows when the link is full. */
    val sendLatencyMs: Long,
)

/**
 * Finds a video bitrate the link to the car can carry. It goes down by a quarter after about 1.5 s of
 * congestion and up by a tenth after 10 s without any, between [minimum] and [maximum]. [ScreenCapture] uses
 * one by itself; an app with its own encoder calls [onFrame] after each `sendVideo`, on one thread, and gives
 * the encoder every bitrate that [apply] receives. Use a new one for each `onVideoFormat`.
 *
 * It asks for no key frame when it goes down: that is the largest frame there is, and the link is full.
 *
 * The thresholds and steps are those of AARE's BitrateController (GPL-3.0, see README.md).
 */
class AdaptiveBitrate(
    val maximum: Int,
    val minimum: Int = minOf(maximum, maxOf(1_000_000, maximum / 4)),
    private val apply: (Int) -> Unit,
) {
    init {
        require(minimum in 1..maximum)
    }

    var bitrate = maximum
        private set
    private var congestedMs = 0L
    private var calmMs = 0L
    private var windowStartMs = -1L
    private var lastFrameMs = -1L
    private var frames = 0
    private var pending = 0L
    private var ack = 0L
    private var send = 0L
    private var overflows = 0L

    fun onFrame(session: ProjectionSession) = onFrame(System.nanoTime() / 1_000_000, session.videoLink())

    internal fun onFrame(nowMs: Long, link: VideoLink) {
        if (!link.measurable || (lastFrameMs >= 0 && nowMs - lastFrameMs > PAUSE_MS)) {
            // Time without video says nothing about the link.
            windowStartMs = -1
            lastFrameMs = -1
            congestedMs = 0
            calmMs = 0
            if (!link.measurable) return
        }
        if (windowStartMs < 0) {
            windowStartMs = nowMs
            frames = 0
            pending = 0
            ack = 0
            send = 0
            overflows = link.overflows
        }
        lastFrameMs = nowMs
        frames++
        pending += link.pendingFrames
        ack += link.ackLatencyMs
        send += link.sendLatencyMs
        val elapsed = nowMs - windowStartMs
        if (elapsed < WINDOW_MS) return
        windowStartMs = -1
        val overflowed = link.overflows > overflows
        val congested = overflowed || pending >= PENDING_HIGH * frames || ack >= ACK_HIGH_MS * frames || send >= SEND_HIGH_MS * frames
        judge(elapsed, congested, overflowed)
    }

    private fun judge(elapsedMs: Long, congested: Boolean, overflowed: Boolean) {
        if (congested) {
            calmMs = 0
            congestedMs = minOf(DOWN_AFTER_MS, congestedMs + elapsedMs + if (overflowed) OVERFLOW_PENALTY_MS else 0)
            if (congestedMs >= DOWN_AFTER_MS && bitrate > minimum) change(maxOf(minimum.toLong(), bitrate * 3L / 4))
        } else {
            // On-and-off congestion still adds up.
            congestedMs = maxOf(0, congestedMs - elapsedMs / 2)
            calmMs = minOf(UP_AFTER_MS, calmMs + elapsedMs)
            if (calmMs >= UP_AFTER_MS && bitrate < maximum) change(minOf(maximum.toLong(), bitrate * 11L / 10))
        }
    }

    private fun change(next: Long) {
        if (next < bitrate) congestedMs = 0
        calmMs = 0
        bitrate = next.toInt()
        apply(bitrate)
    }

    private companion object {
        const val WINDOW_MS = 250L
        const val PAUSE_MS = 2_000L
        const val DOWN_AFTER_MS = 1_500L
        const val UP_AFTER_MS = 10_000L
        const val OVERFLOW_PENALTY_MS = 750L
        /** Averages over a window that no healthy link reaches. */
        const val PENDING_HIGH = 2
        const val ACK_HIGH_MS = 300
        const val SEND_HIGH_MS = 100
    }
}
