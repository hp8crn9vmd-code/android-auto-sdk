package auto.phone.sdk

import net.prototux.aare.aap.pcm.PcmFormat
import kotlin.math.abs

/** The car's media audio stream as [PlaybackFeed] uses it. */
internal interface PlaybackSink {
    /** The car lets media play; null until it answers the last request. */
    val granted: Boolean?
    val started: Boolean
    val hasRoom: Boolean
    fun requestFocus(playing: Boolean)
    fun start()
    fun stop()
    fun send(pcm: ByteArray, presentationTimeUs: Long)
}

/**
 * Decides when the phone's sound goes to the car. It asks for audio focus and opens the stream when sound
 * starts, and gives both back after a few seconds of silence, so the car can return to its own source.
 * [offer] takes every captured chunk in real time, on one thread.
 *
 * The timing follows AARE's CarAudioOut (GPL-3.0, see README.md), which was tuned on real cars.
 */
internal class PlaybackFeed(private val sink: PlaybackSink, format: PcmFormat, private val clockMs: () -> Long) {
    /** Bytes in one message, as Android Auto sizes them. */
    val chunkBytes = (if (format.rate == 44_100 || format.rate == 48_000) 2048 else 1024) * format.bytesPerFrame

    private class Chunk(val pcm: ByteArray, val timeUs: Long)

    private val chunkMs = format.nanosFor(chunkBytes) / 1e6
    private val waitLimit = chunksIn(MAX_WAIT_MS)
    private val liveLimit = chunksIn(LIVE_BACKLOG_MS)
    private val lead = chunksIn(LEAD_MS)
    private val queue = ArrayDeque<Chunk>()
    private var playing = false
    private var priming = false
    private var lastSoundMs = 0L
    private var asks = 0
    private var askedMs = 0L

    /** Takes ownership of [pcm], which holds [chunkBytes] bytes. */
    fun offer(pcm: ByteArray, presentationTimeUs: Long) {
        val now = clockMs()
        val sound = !isSilent(pcm)
        if (sound) lastSoundMs = now
        if (!playing) {
            if (!sound) return
            playing = true
            asks = 0
            ask(now)
        } else if (now - lastSoundMs > SILENCE_MS) {
            end()
            return
        }
        if (sink.started && sink.granted != true) {
            // Focus was taken away: close the stream rather than leave it open and empty.
            sink.stop()
            queue.clear()
            return
        }
        queue.addLast(Chunk(pcm, presentationTimeUs))
        if (!sink.started) {
            trim(waitLimit)
            // Some cars miss a request made before they are ready.
            if (sink.granted == null && asks < MAX_ASKS && now - askedMs >= ASK_AGAIN_MS) ask(now)
            if (sink.granted != true) return
            sink.start()
            if (!sink.started) return
            trim(liveLimit) // Older sound would keep the whole stream behind the picture.
            priming = true
        }
        // A lead sent at once covers the uneven delivery of captured sound.
        if (priming && queue.size < lead) return
        priming = false
        while (queue.isNotEmpty() && sink.hasRoom) queue.removeFirst().let { sink.send(it.pcm, it.timeUs) }
        trim(liveLimit)
    }

    /** Closes the stream and gives focus back. */
    fun end() {
        if (!playing) return
        playing = false
        queue.clear()
        if (sink.started) sink.stop()
        sink.requestFocus(false)
    }

    private fun ask(now: Long) {
        asks++
        askedMs = now
        sink.requestFocus(true)
    }

    private fun trim(limit: Int) {
        while (queue.size > limit) queue.removeFirst()
    }

    private fun chunksIn(ms: Int) = Math.ceil(ms / chunkMs).toInt().coerceAtLeast(1)

    companion object {
        const val SILENCE_MS = 3_000L
        const val ASK_AGAIN_MS = 500L
        const val MAX_ASKS = 3
        /** Sound kept while the car decides about focus. */
        private const val MAX_WAIT_MS = 1_000
        private const val LIVE_BACKLOG_MS = 240
        private const val LEAD_MS = 200

        /** Digital silence or a noise floor, judged from every fourth sample. */
        fun isSilent(pcm: ByteArray): Boolean {
            for (i in 0 until pcm.size - 1 step 8) {
                val sample = (pcm[i].toInt() and 0xff) or (pcm[i + 1].toInt() shl 8)
                if (abs(sample) > 8) return false
            }
            return true
        }
    }
}
