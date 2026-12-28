package auto.phone.sdk

import aap_protobuf.service.media.shared.message.AudioConfigurationOuterClass.AudioConfiguration
import aap_protobuf.service.media.shared.message.UiConfigOuterClass.UiConfig
import aap_protobuf.service.media.sink.message.AudioStreamTypeOuterClass.AudioStreamType
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import net.prototux.aare.aap.pcm.PcmFormat
import java.util.concurrent.atomic.AtomicBoolean

/**
 * AVC capture for apps that already have user consent and a mediaProjection foreground service.
 * Transfers ownership of the MediaProjection to the returned session. One capture can span transport retries.
 */
object ScreenCapture {
    /**
     * [bitRate] is the most the video uses; null picks one for the car's resolution. While the link is
     * congested the encoder goes lower, see [AdaptiveBitrate].
     *
     * [playbackAudio] also sends what the phone's apps play to the car. It needs the RECORD_AUDIO permission and
     * [AudioStreamType.AUDIO_STREAM_MEDIA] in [ProjectionConfig.audioStreams], and the SDK then handles that
     * stream and its audio focus. Android leaves out apps that forbid capture, and the phone's own speaker keeps
     * playing. If audio fails, [onCaptureError] is called and the video goes on; a video failure ends the session.
     */
    fun start(
        projection: MediaProjection,
        densityDpi: Int,
        route: ProjectionRoute,
        config: ProjectionConfig,
        listener: ProjectionListener,
        bitRate: Int? = null,
        playbackAudio: Boolean = false,
        onCaptureError: (Exception) -> Unit = {},
    ): ProjectionSession {
        require(densityDpi > 0 && (bitRate == null || bitRate > 0))
        require(!playbackAudio || AudioStreamType.AUDIO_STREAM_MEDIA in config.audioStreams) { "enable the media audio stream" }
        val capture = CaptureEncoder(projection, densityDpi, bitRate, onCaptureError)
        val session = ProjectionSession.start(route, config, object : ProjectionListener by listener {
            override fun onEvent(event: ProjectionEvent) {
                when (event) {
                    is ProjectionEvent.Retrying -> capture.pause()
                    is ProjectionEvent.Closed -> capture.finish()
                    else -> Unit
                }
                listener.onEvent(event)
            }

            override fun onVideoFormat(session: ProjectionSession, format: VideoFormat) {
                capture.configure(session, format)
                listener.onVideoFormat(session, format)
            }

            override fun onVideoLayout(layout: VideoLayout) {
                capture.place(layout)
                listener.onVideoLayout(layout)
            }

            override fun onUiConfig(config: UiConfig, applied: () -> Unit) {
                // The car's answer waits until the capture uses the new layout.
                listener.onUiConfig(config) { capture.afterPending(applied) }
            }

            override fun onVideoFocus(projected: Boolean) {
                if (projected) capture.requestKeyFrame()
                listener.onVideoFocus(projected)
            }

            override fun onAudioFormat(stream: AudioStreamType, format: AudioConfiguration) {
                if (playbackAudio && stream == AudioStreamType.AUDIO_STREAM_MEDIA) capture.captureAudio(format)
                listener.onAudioFormat(stream, format)
            }

            override fun onKeyFrameNeeded() {
                capture.requestKeyFrame()
                listener.onKeyFrameNeeded()
            }
        })
        capture.attach(session)
        return session
    }
}

private class CaptureEncoder(
    private val projection: MediaProjection,
    private val densityDpi: Int,
    private val maximumBitRate: Int?,
    private val onError: (Exception) -> Unit,
) {
    private val thread = HandlerThread("aa-screen-encoder").apply { start() }
    private val handler = Handler(thread.looper)
    private val finished = AtomicBoolean()
    @Volatile private var session: ProjectionSession? = null
    private var registered = false
    private var display: VirtualDisplay? = null
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var compositor: FrameCompositor? = null
    private var keyFrameDue = false
    private var audio: PlaybackCapture? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            session?.close()
            finish()
        }
    }

    fun attach(session: ProjectionSession) {
        this.session = session
        if (finished.get()) session.close()
        handler.post {
            if (!finished.get() && !registered) {
                guarded { registerCallback() }
            }
        }
    }

    fun configure(session: ProjectionSession, format: VideoFormat) {
        handler.post {
            if (!finished.get()) guarded {
                registerCallback()
                stopEncoder()
                val bitRate = maximumBitRate ?: defaultBitRate(format)
                val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                codec = encoder
                val adaptive = AdaptiveBitrate(bitRate) { next ->
                    runCatching { encoder.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, next) }) }
                }
                val callback = encoderCallback(session, adaptive)
                encoder.setCallback(callback, handler)
                configureWithFallback(
                    configure = { withProfile ->
                        encoder.configure(encoderFormat(format, bitRate, withProfile), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    },
                    reset = {
                        encoder.reset()
                        encoder.setCallback(callback, handler) // reset() returns the codec to its uninitialized state.
                    },
                )
                val target = encoder.createInputSurface()
                surface = target
                encoder.start()
                val area = format.layout.content
                val screen = FrameCompositor(target, format.width, format.height).also { compositor = it }.start(area)
                val existing = display
                if (existing == null) {
                    display = projection.createVirtualDisplay(
                        "Android Auto projection", area.width, area.height, densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, screen, null, handler,
                    ) ?: error("Android did not create a projection display")
                } else {
                    // Android 14+ permits only one virtual display per MediaProjection consent.
                    existing.resize(area.width, area.height, densityDpi)
                    existing.surface = screen
                }
            }
        }
    }

    /** Moves the captured screen to a layout the car changed while streaming. */
    fun place(layout: VideoLayout) {
        handler.post {
            compositor?.place(layout.content) {
                // The display is resized on the thread that also releases it.
                handler.post { guarded { display?.resize(layout.content.width, layout.content.height, densityDpi) } }
            }
        }
    }

    /** Runs [action] once the capture uses every layout it got so far. */
    fun afterPending(action: () -> Unit) {
        val posted = handler.post {
            compositor?.afterPending { if (!handler.post(action)) action() } ?: action()
        }
        if (!posted) action()
    }

    /** Starts once per connection: a car can announce its audio format more than once. */
    fun captureAudio(format: AudioConfiguration) {
        handler.post {
            if (finished.get() || audio != null) return@post
            val sink = session?.playbackSink() ?: return@post
            try {
                require(format.numberOfBits == 16) { "the car wants ${format.numberOfBits}-bit audio" }
                val pcm = PcmFormat(format.samplingRate, format.numberOfChannels)
                audio = PlaybackCapture(projection, sink, pcm) { error -> runCatching { onError(error) } }
            } catch (error: IllegalArgumentException) {
                runCatching { onError(error) }
            }
        }
    }

    private fun stopAudio() {
        audio?.stop()
        audio = null
    }

    fun pause() {
        handler.post {
            stopAudio()
            if (!finished.get()) guarded { stopEncoder() }
        }
    }

    fun requestKeyFrame() {
        handler.post {
            val encoder = codec ?: return@post
            keyFrameDue = true
            askForKeyFrame(encoder, KEY_FRAME_TRIES)
        }
    }

    /** The next key frame would come with the next new picture, which a still screen never delivers. */
    private fun askForKeyFrame(encoder: MediaCodec, tries: Int) {
        if (finished.get() || codec !== encoder || !keyFrameDue || tries == 0) return
        // Some devices reject a sync request right as their encoder enters a new state.
        runCatching { encoder.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
        compositor?.redraw()
        handler.postDelayed({ askForKeyFrame(encoder, tries - 1) }, KEY_FRAME_RETRY_MS)
    }

    fun finish() {
        if (!finished.compareAndSet(false, true)) return
        handler.post {
            stopAudio()
            runCatching { stopEncoder() }
            runCatching { display?.release() }
            display = null
            if (registered) runCatching { projection.unregisterCallback(projectionCallback) }
            runCatching { projection.stop() }
            thread.quitSafely()
        }
    }

    private fun registerCallback() {
        if (!registered) {
            projection.registerCallback(projectionCallback, handler)
            registered = true
        }
    }

    private fun stopEncoder() {
        val previousCodec = codec
        val previousSurface = surface
        val previousCompositor = compositor
        codec = null
        surface = null
        compositor = null
        runCatching { display?.surface = null }
        runCatching { previousCompositor?.release() }
        runCatching { previousCodec?.stop() }
        runCatching { previousCodec?.release() }
        runCatching { previousSurface?.release() }
    }

    private fun guarded(action: () -> Unit) {
        try {
            action()
        } catch (error: Exception) {
            fail(error)
        }
    }

    private fun fail(error: Exception) {
        if (finished.get()) return
        runCatching { onError(error) }
        session?.close()
        finish()
    }

    private fun encoderCallback(session: ProjectionSession, adaptive: AdaptiveBitrate) = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

        override fun onOutputBufferAvailable(encoder: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (codec !== encoder || finished.get()) return
            guarded {
                try {
                    val buffer = encoder.getOutputBuffer(index) ?: return@guarded
                    if (info.size <= 0) return@guarded
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    val bytes = ByteArray(info.size).also { buffer.get(it) }
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        session.sendVideoConfig(bytes)
                    } else {
                        val keyFrame = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        if (session.sendVideo(bytes, info.presentationTimeUs.coerceAtLeast(0), keyFrame) && keyFrame) keyFrameDue = false
                        adaptive.onFrame(session)
                    }
                } finally {
                    encoder.releaseOutputBuffer(index, false)
                }
            }
        }

        override fun onOutputFormatChanged(encoder: MediaCodec, format: MediaFormat) {
            if (codec !== encoder || finished.get()) return
            guarded {
                val sps = format.getByteBuffer("csd-0")?.duplicate() ?: return@guarded
                val pps = format.getByteBuffer("csd-1")?.duplicate()
                val config = ByteArray(sps.remaining() + (pps?.remaining() ?: 0))
                val spsSize = sps.remaining()
                sps.get(config, 0, spsSize)
                pps?.get(config, spsSize, pps.remaining())
                if (config.isNotEmpty()) session.sendVideoConfig(config)
            }
        }

        override fun onError(encoder: MediaCodec, error: MediaCodec.CodecException) {
            if (codec === encoder) fail(error)
        }
    }
}

private const val KEY_FRAME_TRIES = 5
private const val KEY_FRAME_RETRY_MS = 500L

/**
 * Configures an encoder with the baseline profile and a matching level. An encoder that refuses both
 * is reset and configured once more with its own defaults.
 */
internal fun configureWithFallback(configure: (withProfile: Boolean) -> Unit, reset: () -> Unit) {
    try {
        configure(true)
    } catch (error: RuntimeException) {
        // IllegalArgumentException for a refused key, MediaCodec.CodecException for a refused configuration.
        if (error !is IllegalArgumentException && error !is IllegalStateException) throw error
        reset()
        configure(false)
    }
}

private fun encoderFormat(format: VideoFormat, bitRate: Int, withProfile: Boolean): MediaFormat =
    MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, format.width, format.height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
        setInteger(MediaFormat.KEY_FRAME_RATE, format.fps)
        // A 60 Hz phone would otherwise send a car 60 frames where it asked for 30.
        setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, format.fps.toFloat())
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        if (withProfile) {
            // The OMX encoders of Android 10 refuse a profile without a level.
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            setInteger(MediaFormat.KEY_LEVEL, avcLevel(format, bitRate))
        }
    }

/**
 * About 0.12 bits per pixel: sharp text within what cars are specified for; more makes some decoders stall.
 * The figures are those of AARE's VideoEncoder (GPL-3.0, see README.md).
 */
internal fun defaultBitRate(format: VideoFormat): Int {
    val maximum = when {
        minOf(format.width, format.height) <= 480 -> 4_000_000
        minOf(format.width, format.height) <= 720 -> 6_000_000
        else -> 8_000_000
    }
    return (format.width.toLong() * format.height * format.fps * 12 / 100).coerceIn(2_000_000, maximum.toLong()).toInt()
}

private class AvcLimits(val level: Int, val frameMacroblocks: Int, val macroblocksPerSecond: Int, val kbps: Int)

private val AVC_LIMITS = listOf(
    AvcLimits(MediaCodecInfo.CodecProfileLevel.AVCLevel3, 1620, 40_500, 10_000),
    AvcLimits(MediaCodecInfo.CodecProfileLevel.AVCLevel31, 3600, 108_000, 14_000),
    AvcLimits(MediaCodecInfo.CodecProfileLevel.AVCLevel32, 5120, 216_000, 20_000),
    AvcLimits(MediaCodecInfo.CodecProfileLevel.AVCLevel4, 8192, 245_760, 20_000),
    AvcLimits(MediaCodecInfo.CodecProfileLevel.AVCLevel42, 8704, 522_240, 50_000),
    AvcLimits(MediaCodecInfo.CodecProfileLevel.AVCLevel5, 22_080, 589_824, 135_000),
    AvcLimits(MediaCodecInfo.CodecProfileLevel.AVCLevel51, 36_864, 983_040, 240_000),
    AvcLimits(MediaCodecInfo.CodecProfileLevel.AVCLevel52, 36_864, 2_073_600, 240_000),
)

/** The lowest listed H.264 level (ITU-T H.264 table A-1) that fits the frame size, rate and bitrate. */
internal fun avcLevel(format: VideoFormat, bitRate: Int): Int {
    val frame = ((format.width + 15) / 16) * ((format.height + 15) / 16)
    val kbps = (bitRate.toLong() + 999) / 1000
    return AVC_LIMITS.firstOrNull {
        frame <= it.frameMacroblocks && frame * format.fps <= it.macroblocksPerSecond && kbps <= it.kbps
    }?.level ?: MediaCodecInfo.CodecProfileLevel.AVCLevel52
}
