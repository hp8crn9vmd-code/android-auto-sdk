package auto.phone.sdk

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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * AVC capture for apps that already have user consent and a mediaProjection foreground service.
 * Transfers ownership of the MediaProjection to the returned session. One capture can span transport retries.
 */
object ScreenCapture {
    fun start(
        projection: MediaProjection,
        densityDpi: Int,
        route: ProjectionRoute,
        config: ProjectionConfig,
        listener: ProjectionListener,
        bitRate: Int = 5_000_000,
        onCaptureError: (Exception) -> Unit = {},
    ): ProjectionSession {
        require(densityDpi > 0 && bitRate > 0)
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

            override fun onVideoFocus(projected: Boolean) {
                if (projected) capture.requestKeyFrame()
                listener.onVideoFocus(projected)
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
    private val bitRate: Int,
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
                val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                codec = encoder
                encoder.setCallback(encoderCallback(session), handler)
                val codecFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, format.width, format.height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, format.fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }
                encoder.configure(codecFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val target = encoder.createInputSurface()
                surface = target
                encoder.start()
                val existing = display
                if (existing == null) {
                    display = projection.createVirtualDisplay(
                        "Android Auto projection", format.width, format.height, densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, target, null, handler,
                    ) ?: error("Android did not create a projection display")
                } else {
                    // Android 14+ permits only one virtual display per MediaProjection consent.
                    existing.resize(format.width, format.height, densityDpi)
                    existing.surface = target
                }
            }
        }
    }

    fun pause() {
        handler.post {
            if (!finished.get()) guarded { stopEncoder() }
        }
    }

    fun requestKeyFrame() {
        handler.post {
            if (!finished.get()) guarded {
                // Some devices reject a sync request right as their encoder enters a new state.
                // Periodic key frames will still provide a recovery point.
                runCatching {
                    codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                }
            }
        }
    }

    fun finish() {
        if (!finished.compareAndSet(false, true)) return
        handler.post {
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
        codec = null
        surface = null
        runCatching { display?.surface = null }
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

    private fun encoderCallback(session: ProjectionSession) = object : MediaCodec.Callback() {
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
                        session.sendVideo(bytes, info.presentationTimeUs.coerceAtLeast(0), info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0)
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
