package auto.phone.sdk

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Process
import net.prototux.aare.aap.pcm.PcmFormat
import kotlin.concurrent.thread

/** Records what the phone's apps play, in the car's media format, and hands it to a [PlaybackFeed]. */
internal class PlaybackCapture(
    private val projection: MediaProjection,
    private val sink: PlaybackSink,
    private val format: PcmFormat,
    private val onError: (Exception) -> Unit,
) {
    @Volatile private var running = true
    private val worker = thread(name = "aa-playback-audio", isDaemon = true) {
        try {
            record()
        } catch (error: Exception) {
            if (running) onError(error)
        }
    }

    fun stop() {
        running = false
        // A read returns within one chunk, since silence is recorded too.
        runCatching { worker.join(STOP_WAIT_MS) }
    }

    private fun record() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val feed = PlaybackFeed(sink, format) { System.nanoTime() / 1_000_000 }
        val recorder = recorder(maxOf(feed.chunkBytes * 4, format.bytesFor(200)))
        try {
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Android refused to record playback" }
            val startUs = System.nanoTime() / 1_000 // The compositor stamps the video on this clock too.
            var frames = 0L
            while (running) {
                val chunk = ByteArray(feed.chunkBytes)
                var filled = 0
                while (filled < chunk.size && running) {
                    val count = recorder.read(chunk, filled, chunk.size - filled)
                    check(count >= 0) { "playback recording failed with $count" }
                    filled += count
                }
                if (filled == chunk.size) feed.offer(chunk, startUs + frames * 1_000_000 / format.rate)
                frames += chunk.size / format.bytesPerFrame
            }
        } finally {
            runCatching { feed.end() }
            runCatching { recorder.stop() }
            recorder.release()
        }
    }

    @SuppressLint("MissingPermission") // The host declares and requests RECORD_AUDIO; Android refuses otherwise.
    private fun recorder(bufferBytes: Int): AudioRecord {
        val sources = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val mask = if (format.channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
        val minimum = AudioRecord.getMinBufferSize(format.rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        return AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(sources)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(format.rate).setChannelMask(mask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(bufferBytes, minimum))
            .build()
    }

    private companion object {
        const val STOP_WAIT_MS = 500L
    }
}
