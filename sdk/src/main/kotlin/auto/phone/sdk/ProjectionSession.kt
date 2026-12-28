package auto.phone.sdk

import aap_protobuf.service.control.message.AudioFocusNotificationOuterClass.AudioFocusNotification
import aap_protobuf.service.control.message.AudioFocusRequestTypeOuterClass.AudioFocusRequestType
import aap_protobuf.service.control.message.AudioFocusStateTypeOuterClass.AudioFocusStateType
import aap_protobuf.service.control.message.ServiceDiscoveryResponseOuterClass.ServiceDiscoveryResponse
import aap_protobuf.service.inputsource.message.InputReportOuterClass.InputReport
import aap_protobuf.service.media.shared.message.AudioConfigurationOuterClass.AudioConfiguration
import aap_protobuf.service.media.shared.message.MediaCodecTypeOuterClass.MediaCodecType
import aap_protobuf.service.media.shared.message.UiConfigOuterClass.UiConfig
import aap_protobuf.service.media.sink.message.AudioStreamTypeOuterClass.AudioStreamType
import aap_protobuf.service.media.sink.message.DisplayTypeOuterClass.DisplayType
import aap_protobuf.service.media.sink.message.VideoConfigurationOuterClass.VideoConfiguration
import aap_protobuf.service.navigationstatus.message.NavigationStatusOuterClass.NavigationStatus.NavigationStatusEnum
import aap_protobuf.service.sensorsource.message.SensorBatchOuterClass.SensorBatch
import net.prototux.aare.aap.AapLog
import net.prototux.aare.aap.AapSession
import net.prototux.aare.aap.PhoneDescription
import net.prototux.aare.aap.PhoneIdentity
import net.prototux.aare.aap.PinRefusal
import net.prototux.aare.aap.PinStore
import net.prototux.aare.aap.Priority
import net.prototux.aare.aap.ServiceChannel
import net.prototux.aare.aap.Transport
import net.prototux.aare.aap.channels.AudioChannel
import net.prototux.aare.aap.channels.InputChannel
import net.prototux.aare.aap.channels.MediaPlaybackChannel
import net.prototux.aare.aap.channels.MicrophoneChannel
import net.prototux.aare.aap.channels.NavigationStatusChannel
import net.prototux.aare.aap.channels.SensorChannel
import net.prototux.aare.aap.channels.VideoChannel
import java.io.Closeable
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException
import kotlin.concurrent.thread

class ProjectionConfig(
    val identity: PhoneIdentity,
    val phone: PhoneDescription,
    val pins: PinStore? = null,
    val peerKey: String? = null,
    val audioStreams: Set<AudioStreamType> = emptySet(),
    val carMicrophone: Boolean = false,
    val carSensors: Boolean = false,
    val maxVideoPixels: Int = 1920 * 1080,
    val maxVideoFps: Int = 60,
    val connectTimeoutMs: Long = 75_000,
    val retries: Int = 0,
    val log: AapLog = SilentLog,
    /** Open the car's navigation status channel, for [ProjectionSession.showGuidance]. */
    val carNavigation: Boolean = false,
    /** Open the car's media status channel, for [ProjectionSession.showNowPlaying]. */
    val carNowPlaying: Boolean = false,
) {
    init {
        require(pins == null || !peerKey.isNullOrBlank())
        require(maxVideoPixels > 0 && maxVideoFps in 30..60 && connectTimeoutMs > 0 && retries in 0..8)
    }
}

sealed interface ProjectionEvent {
    data class Connecting(val attempt: Int, val route: ProjectionRoute.Kind) : ProjectionEvent
    data class Connected(val protocolVersion: Pair<Int, Int>?) : ProjectionEvent
    data class Retrying(val reason: CloseReason, val delayMs: Long) : ProjectionEvent
    data class Closed(val reason: CloseReason, val peerPin: PinRefusal? = null) : ProjectionEvent
}

enum class CloseReason { STOPPED, REMOTE_CLOSED, PERMISSION_DENIED, AUTHENTICATION, UNSUPPORTED, TIMED_OUT, CONNECTION_LOST, ERROR }

fun interface ProjectionListener {
    /** Callbacks are serialized on an SDK thread. Dispatch to the main thread for Android UI. */
    fun onEvent(event: ProjectionEvent)
    fun onVideoFormat(session: ProjectionSession, format: VideoFormat) {}
    fun onVideoFocus(projected: Boolean) {}
    fun onKeyFrameNeeded() {}
    /**
     * The picture's place in the frame changed while streaming; [onUiConfig] follows with the car's message.
     * The first layout comes in the [VideoFormat].
     */
    fun onVideoLayout(layout: VideoLayout) {}
    fun onUiConfig(config: UiConfig, applied: () -> Unit) = applied()
    /** Maps touches of the current layout. Called after each [onVideoFormat] and [onVideoLayout] if the car has a touch panel. */
    fun onCarTouch(touch: CarTouch) {}
    /** The touch panel's size as the car declares it. Prefer [onCarTouch], which knows how to read it. */
    fun onTouchSurface(width: Int, height: Int) {}
    fun onInput(report: InputReport) {}
    fun onAudioFormat(stream: AudioStreamType, format: AudioConfiguration) {}
    fun onAudioFocus(focus: AudioFocusNotification) {}
    /** The car can show guidance. Called once per connection, before [ProjectionEvent.Connected]. */
    fun onNavigationDisplay(display: NavigationDisplay) {}
    fun onMicrophoneFormat(format: AudioConfiguration?) {}
    fun onMicrophoneOpened(open: Boolean) {}
    fun onMicrophonePcm(bytes: ByteArray, timestampUs: Long) {}
    fun onSensors(batch: SensorBatch) {}
}

data class ProjectionDiagnostics(
    val event: ProjectionEvent,
    val videoFocused: Boolean,
    val pendingVideoFrames: Int,
    val droppedVideoFrames: Long,
    val videoAckLatencyMs: Long,
)

/** One logical projection session. A reconnect uses a fresh transport and new channel instances. */
class ProjectionSession private constructor(
    private val route: ProjectionRoute,
    private val config: ProjectionConfig,
    private val listener: ProjectionListener,
) : Closeable {
    private val control = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "aa-sdk-session").apply { isDaemon = true } }
        .apply {
            removeOnCancelPolicy = true
            setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
        }
    private val stopRequested = AtomicBoolean()
    private var current: Attempt? = null // control thread only
    @Volatile private var active: Attempt? = null
    @Volatile private var state: ProjectionEvent = ProjectionEvent.Connecting(1, route.kind)
    // What the car should show, kept for a reconnect; control thread only.
    private var guidance: Guidance? = null
    private var track: NowPlaying? = null
    private var playback: PlaybackState? = null
    private var playbackSetNs = 0L
    private val enabledAudio = config.audioStreams.toSet()

    private class Attempt(val number: Int) {
        val resources = AttemptResources()
        var worker: Thread? = null
        var timeout: ScheduledFuture<*>? = null
        var session: AapSession? = null
        @Volatile var video: VideoChannel? = null
        @Volatile var touchPanel: Pair<Int, Int>? = null
        @Volatile var audio: Map<AudioStreamType, AudioChannel> = emptyMap()
        @Volatile var mic: MicrophoneChannel? = null
        @Volatile var navigation: NavigationStatusChannel? = null
        @Volatile var nowPlaying: MediaPlaybackChannel? = null
        var navigationStatus: NavigationStatusEnum? = null // control thread only
        /** Whether the car lets media play; null until it answers a request. */
        @Volatile var mediaFocus: Boolean? = null
    }

    fun diagnostics(): ProjectionDiagnostics {
        val video = active?.video
        return ProjectionDiagnostics(state, video?.focused == true, video?.pendingFrames ?: 0, video?.droppedFrames ?: 0, video?.ackLatencyMs ?: 0)
    }

    /** How the car keeps up with the video, for [AdaptiveBitrate] or a policy of your own. */
    fun videoLink(): VideoLink {
        val video = active?.video ?: return VideoLink(false, 0, 0, 0, 0)
        // A car that stopped answering leaves nothing to measure, except one that drops late frames by
        // design: there a full socket still shows.
        val measurable = video.started && video.focused && (!video.ackless || video.dropsOverflow)
        return VideoLink(measurable, video.pendingFrames, video.congestionDrops, video.ackLatencyMs, video.sendLatencyMs)
    }

    /** Supplies AVC parameter sets. The SDK owns a copy. */
    fun sendVideoConfig(data: ByteArray) {
        val video = active?.video ?: return
        require(data.isNotEmpty() && data.size <= MAX_CODEC_CONFIG)
        video.sendCodecConfig(data, 0, data.size)
    }

    /**
     * Supplies one Annex B H.264 access unit. A true result means it reached the bounded video
     * queue, where congestion may still drop it. The caller keeps ownership of its input bytes.
     */
    fun sendVideo(data: ByteArray, presentationTimeUs: Long, keyFrame: Boolean): Boolean {
        val video = active?.video ?: return false
        if (!video.started || !video.focused) return false
        require(data.isNotEmpty() && data.size <= MAX_VIDEO_FRAME && presentationTimeUs >= 0)
        val payload = mediaPayload(data)
        video.sendFrame(payload, MEDIA_PREFIX, data.size, presentationTimeUs, keyFrame) {}
        return true
    }

    /** Call after the corresponding audio format/focus callback and before sending PCM. */
    fun startAudio(stream: AudioStreamType) = post {
        active?.audio?.get(stream)?.let { synchronized(it) { it.startPlayback() } }
    }
    fun stopAudio(stream: AudioStreamType) = post {
        active?.audio?.get(stream)?.let { synchronized(it) { it.stopPlayback() } }
    }

    fun sendAudio(stream: AudioStreamType, pcm: ByteArray, presentationTimeUs: Long): Boolean {
        val audio = active?.audio?.get(stream) ?: return false
        if (!audio.hasRoom) return false
        require(pcm.isNotEmpty() && pcm.size <= MAX_AUDIO_CHUNK && presentationTimeUs >= 0)
        synchronized(audio) {
            if (!audio.hasRoom) return false
            return audio.sendPcm(mediaPayload(pcm), MEDIA_PREFIX, pcm.size, presentationTimeUs)
        }
    }

    /** The current attempt's media stream with the focus around it, for playback capture. */
    internal fun playbackSink(): PlaybackSink? {
        val attempt = active ?: return null
        val session = attempt.session ?: return null
        val audio = attempt.audio[AudioStreamType.AUDIO_STREAM_MEDIA] ?: return null
        return object : PlaybackSink {
            override val granted get() = attempt.mediaFocus
            override val started get() = audio.started
            override val hasRoom get() = audio.hasRoom
            override fun requestFocus(playing: Boolean) {
                if (!playing || attempt.mediaFocus != true) attempt.mediaFocus = null
                // A release follows the stream's STOP and the sound still queued before it.
                if (playing) session.requestAudioFocus(AudioFocusRequestType.AUDIO_FOCUS_GAIN)
                else session.requestAudioFocus(AudioFocusRequestType.AUDIO_FOCUS_RELEASE, Priority.AUDIO)
            }
            override fun start() = synchronized(audio) { audio.startPlayback() }
            override fun stop() = synchronized(audio) { audio.stopPlayback() }
            override fun send(pcm: ByteArray, presentationTimeUs: Long) {
                synchronized(audio) { audio.sendPcm(mediaPayload(pcm), MEDIA_PREFIX, pcm.size, presentationTimeUs) }
            }
        }
    }

    fun requestAudioFocus(type: AudioFocusRequestType) = post { active?.session?.requestAudioFocus(type) }
    fun requestMicrophone(open: Boolean) = post {
        active?.mic?.takeIf { it.opened }?.let { if (open) it.openMic() else it.closeMic() }
    }
    fun requestProjectedFocus(projected: Boolean) = post {
        active?.video?.takeIf { it.opened }?.let {
            if (projected) it.requestProjectedFocus() else it.requestNativeFocus()
        }
    }

    /**
     * Shows the next turn on the car's own displays, if the car has them and [ProjectionConfig.carNavigation] is set.
     * Send every change; the SDK keeps to the car's rate limit. The last state is sent again after a reconnect,
     * as it is for [showNowPlaying] and [showPlayback].
     */
    fun showGuidance(guidance: Guidance) = post {
        this.guidance = guidance
        active?.let(::sendGuidance)
    }

    /** The route is being worked out again: the car stops showing the old turn. The next guidance ends this. */
    fun showRerouting() = post {
        guidance ?: return@post
        active?.let { navigationStatus(it, NavigationStatusEnum.REROUTING) }
    }

    fun endGuidance() = post {
        guidance ?: return@post
        guidance = null
        active?.let { navigationStatus(it, NavigationStatusEnum.INACTIVE) }
    }

    /** Shows the track on the car's own displays, if the car has them and [ProjectionConfig.carNowPlaying] is set. */
    fun showNowPlaying(track: NowPlaying) = post {
        this.track = track
        active?.let(::sendTrack)
    }

    /** Send it when playback starts, stops or jumps, and about once a second while playing if the car should show progress. */
    fun showPlayback(playback: PlaybackState) = post {
        this.playback = playback
        playbackSetNs = System.nanoTime()
        active?.let(::sendPlayback)
    }

    private fun sendGuidance(attempt: Attempt) {
        val channel = attempt.navigation?.takeIf { it.opened } ?: return
        val step = guidance ?: return
        if (attempt.navigationStatus != NavigationStatusEnum.ACTIVE) navigationStatus(attempt, NavigationStatusEnum.ACTIVE)
        channel.update(step.state(), step.position(), step.turnEvent(channel.wantsImages), step.distanceEvent())
    }

    private fun navigationStatus(attempt: Attempt, status: NavigationStatusEnum) {
        val channel = attempt.navigation?.takeIf { it.opened } ?: return
        if (attempt.navigationStatus == status) return
        attempt.navigationStatus = status
        channel.status(status)
    }

    private fun sendTrack(attempt: Attempt) {
        track?.let { track -> attempt.nowPlaying?.takeIf { it.opened }?.metadata(track.message()) }
    }

    private fun sendPlayback(attempt: Attempt) {
        val seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - playbackSetNs).toInt()
        playback?.let { playback -> attempt.nowPlaying?.takeIf { it.opened }?.status(playback.after(seconds).message()) }
    }

    override fun close() {
        if (!stopRequested.compareAndSet(false, true)) return
        post {
            val attempt = current
            active = null
            if (attempt?.session != null) attempt.session?.stop() else finish(CloseReason.STOPPED)
        }
    }

    private fun connect(number: Int) {
        if (stopRequested.get()) return finish(CloseReason.STOPPED)
        val attempt = Attempt(number)
        current = attempt
        emit(ProjectionEvent.Connecting(number, route.kind))
        attempt.timeout = control.schedule({
            if (current === attempt && attempt.session == null) endAttempt(attempt, CloseReason.TIMED_OUT)
        }, config.connectTimeoutMs, TimeUnit.MILLISECONDS)
        attempt.worker = thread(name = "aa-sdk-connect", isDaemon = true) {
            try {
                val transport = attempt.resources.own(route.open(attempt.resources))
                if (!post { openSession(attempt, transport) }) transport.close()
            } catch (e: Exception) {
                if (!post { endAttempt(attempt, classify(e)) }) attempt.resources.close()
            }
        }
    }

    private fun openSession(attempt: Attempt, transport: Transport) {
        if (current !== attempt || stopRequested.get()) {
            transport.close()
            return
        }
        attempt.timeout?.cancel(false)
        try {
            val session = AapSession(
                transport, config.identity, config.phone,
                callbacks = object : AapSession.Callbacks {
                    override fun onServiceDiscovery(session: AapSession, response: ServiceDiscoveryResponse) = channels(attempt, response)
                    override fun onRunning(session: AapSession) = deliver(attempt) {
                        sendGuidance(attempt)
                        sendTrack(attempt)
                        sendPlayback(attempt)
                        emit(ProjectionEvent.Connected(session.headUnitVersion))
                    }
                    override fun onAudioFocus(session: AapSession, notification: AudioFocusNotification) {
                        attempt.mediaFocus = letsMediaPlay(notification.focusState)
                        deliver(attempt) { listener.onAudioFocus(notification) }
                    }
                    override fun onClosed(session: AapSession, reason: String, error: Throwable?) {
                        post {
                            val pin = session.pinRefusal
                            val outcome = when {
                                pin != null || session.certificateRefusal?.explicit == true -> CloseReason.AUTHENTICATION
                                error == null -> CloseReason.REMOTE_CLOSED
                                else -> classify(error)
                            }
                            endAttempt(attempt, outcome, pin)
                        }
                    }
                },
                log = config.log,
                options = net.prototux.aare.aap.SessionOptions(sendPings = route.sendPings, pins = config.pins, peerKey = config.peerKey),
            )
            attempt.session = session
            active = attempt
            session.start()
        } catch (e: Exception) {
            endAttempt(attempt, classify(e))
        }
    }

    private fun channels(attempt: Attempt, response: ServiceDiscoveryResponse): List<ServiceChannel> {
        val services = response.channelsList
        val videoService = services.firstOrNull { service ->
            val sink = service.mediaSinkService
            service.hasMediaSinkService() && sink.displayType == DisplayType.DISPLAY_TYPE_MAIN &&
                (!sink.hasAvailableType() || sink.availableType == MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP) &&
                compatibleVideoIndices(sink.videoConfigsList, config.maxVideoPixels, config.maxVideoFps).isNotEmpty()
        } ?: throw UnsupportedVideoException()
        val video = VideoChannel(videoService, object : VideoChannel.Listener {
            override fun chooseConfiguration(configs: List<VideoConfiguration>, preferred: List<Int>): Int =
                selectVideoConfiguration(configs, preferred, config.maxVideoPixels, config.maxVideoFps)

            override fun onVideoStart(index: Int, config: VideoConfiguration) = deliver(attempt) {
                val format = checkNotNull(VideoFormat.from(config))
                listener.onVideoFormat(this@ProjectionSession, format)
                carTouch(attempt, format.layout)?.let(listener::onCarTouch)
            }
            override fun onVideoFocus(projected: Boolean) = deliver(attempt) { listener.onVideoFocus(projected) }
            override fun onKeyFrameNeeded() = deliver(attempt) { listener.onKeyFrameNeeded() }
            override fun onUiConfig(config: UiConfig, applied: () -> Unit) {
                val layout = attempt.video?.chosen?.let { VideoFormat.from(it) }?.layout
                deliver(attempt) {
                    if (layout != null) {
                        listener.onVideoLayout(layout)
                        carTouch(attempt, layout)?.let(listener::onCarTouch)
                    }
                    listener.onUiConfig(config, applied)
                }
            }
        })
        attempt.video = video
        val audioListener = object : AudioChannel.Listener {
            override fun onAudioReady(channel: AudioChannel, config: AudioConfiguration) = deliver(attempt) {
                listener.onAudioFormat(channel.streamType, config)
            }
        }
        attempt.audio = services.asSequence().filter { service ->
            val sink = service.mediaSinkService
            service.hasMediaSinkService() && sink.audioConfigsCount > 0 && sink.audioType in enabledAudio &&
                sink.availableType == MediaCodecType.MEDIA_CODEC_AUDIO_PCM
        }.distinctBy { it.mediaSinkService.audioType }.associate { it.mediaSinkService.audioType to AudioChannel(it, audioListener) }
        return buildList {
            add(video)
            services.filter { service ->
                service.hasInputSourceService() && (!service.inputSourceService.hasDisplayId() ||
                    service.inputSourceService.displayId == videoService.mediaSinkService.displayId)
            }.forEach { service ->
                val input = InputChannel(service, object : InputChannel.Listener {
                    override fun onInput(report: InputReport) = deliver(attempt) { listener.onInput(report) }
                })
                input.touchScreen?.let { if (attempt.touchPanel == null) attempt.touchPanel = it.width to it.height }
                input.touchScreen?.takeIf { it.width > 0 && it.height > 0 }?.let { screen ->
                    deliver(attempt) { listener.onTouchSurface(screen.width, screen.height) }
                }
                add(input)
            }
            addAll(attempt.audio.values)
            if (config.carNavigation) {
                services.firstOrNull { it.hasNavigationStatusService() }?.let { service ->
                    val navigation = NavigationStatusChannel(service)
                    attempt.navigation = navigation
                    add(navigation)
                    val image = navigation.imageOptions.takeIf { navigation.wantsImages }
                    val display = NavigationDisplay(image?.width?.usableImageSize(), image?.height?.usableImageSize())
                    deliver(attempt) { listener.onNavigationDisplay(display) }
                }
            }
            if (config.carNowPlaying) {
                services.firstOrNull { it.hasMediaPlaybackService() }?.let { service ->
                    add(MediaPlaybackChannel(service).also { attempt.nowPlaying = it })
                }
            }
            if (config.carSensors) {
                services.firstOrNull { it.hasSensorSourceService() }?.let { service ->
                    add(SensorChannel(service, object : SensorChannel.Listener {
                        override fun onSensors(batch: SensorBatch) = deliver(attempt) { listener.onSensors(batch) }
                    }))
                }
            }
            if (config.carMicrophone) {
                services.firstOrNull {
                    it.hasMediaSourceService() && it.mediaSourceService.availableType == MediaCodecType.MEDIA_CODEC_AUDIO_PCM
                }?.let { service ->
                    val mic = MicrophoneChannel(service, object : MicrophoneChannel.Listener {
                        override fun onMicReady(config: AudioConfiguration?) = deliver(attempt) { listener.onMicrophoneFormat(config) }
                        override fun onMicOpened(ok: Boolean) = deliver(attempt) { listener.onMicrophoneOpened(ok) }
                        override fun onMicData(data: ByteArray, offset: Int, length: Int, timestampUs: Long) {
                            val pcm = data.copyOfRange(offset, offset + length)
                            deliver(attempt) { listener.onMicrophonePcm(pcm, timestampUs) }
                        }
                    })
                    attempt.mic = mic
                    add(mic)
                }
            }
        }
    }

    private fun carTouch(attempt: Attempt, layout: VideoLayout): CarTouch? {
        val (width, height) = attempt.touchPanel ?: return null
        val native = attempt.video?.configs?.let(VideoFormat::largestVisible) ?: layout.visible
        return CarTouch(layout, width, height, native.width, native.height)
    }

    private fun deliver(attempt: Attempt, callback: () -> Unit) {
        post {
            if (current === attempt && !stopRequested.get()) {
                runCatching(callback).onFailure { config.log.w("projection listener failed", it) }
            }
        }
    }

    private fun emit(event: ProjectionEvent) {
        state = event
        runCatching { listener.onEvent(event) }.onFailure { config.log.w("projection listener failed", it) }
    }

    private fun endAttempt(attempt: Attempt, reason: CloseReason, pin: PinRefusal? = null) {
        if (current !== attempt) return
        releaseAttempt()
        if (!stopRequested.get() && attempt.number <= config.retries && reason in RETRIABLE) {
            val delay = retryDelay(attempt.number)
            emit(ProjectionEvent.Retrying(reason, delay))
            control.schedule({ connect(attempt.number + 1) }, delay, TimeUnit.MILLISECONDS)
        } else {
            finish(if (stopRequested.get()) CloseReason.STOPPED else reason, pin)
        }
    }

    private fun releaseAttempt() {
        val attempt = current ?: return
        current = null
        active = null
        attempt.timeout?.cancel(false)
        attempt.worker?.interrupt()
        attempt.resources.close()
    }

    private fun finish(reason: CloseReason, pin: PinRefusal? = null) {
        if (state is ProjectionEvent.Closed) return
        releaseAttempt()
        emit(ProjectionEvent.Closed(reason, pin))
        control.shutdown()
    }

    private fun post(action: () -> Unit): Boolean = try {
        control.execute(action)
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    companion object {
        private val RETRIABLE = setOf(CloseReason.TIMED_OUT, CloseReason.CONNECTION_LOST)

        fun start(route: ProjectionRoute, config: ProjectionConfig, listener: ProjectionListener): ProjectionSession =
            ProjectionSession(route, config, listener).also { it.post { it.connect(1) } }
    }
}

internal object SilentLog : AapLog {
    override fun i(msg: String) = Unit
    override fun w(msg: String, t: Throwable?) = Unit
    override fun e(msg: String, t: Throwable?) = Unit
}

private class UnsupportedVideoException : IOException("no compatible H.264 display configuration")

internal fun classify(error: Throwable): CloseReason {
    val chain = generateSequence(error) { it.cause }.take(16).toList()
    return when {
        chain.any { it is SecurityException } -> CloseReason.PERMISSION_DENIED
        chain.any { it is SSLException } -> CloseReason.AUTHENTICATION
        chain.any { it is UnsupportedVideoException } -> CloseReason.UNSUPPORTED
        chain.any { it is SocketTimeoutException } -> CloseReason.TIMED_OUT
        chain.any { it is IOException } -> CloseReason.CONNECTION_LOST
        else -> CloseReason.ERROR
    }
}

internal fun letsMediaPlay(focus: AudioFocusStateType): Boolean = when (focus) {
    AudioFocusStateType.AUDIO_FOCUS_STATE_GAIN, AudioFocusStateType.AUDIO_FOCUS_STATE_GAIN_TRANSIENT,
    AudioFocusStateType.AUDIO_FOCUS_STATE_GAIN_MEDIA_ONLY, AudioFocusStateType.AUDIO_FOCUS_STATE_LOSS_TRANSIENT_CAN_DUCK -> true
    else -> false
}

internal fun retryDelay(attempt: Int): Long = (250L shl (attempt - 1).coerceIn(0, 5))

/** A car can ask for images without a usable size. */
private fun Int.usableImageSize() = if (this in 1..1024) this else 64

private const val MAX_CODEC_CONFIG = 64 * 1024
private const val MAX_VIDEO_FRAME = 4 * 1024 * 1024
private const val MAX_AUDIO_CHUNK = 64 * 1024
private const val MEDIA_PREFIX = 10

private fun mediaPayload(data: ByteArray) = ByteArray(MEDIA_PREFIX + data.size).apply {
    data.copyInto(this, destinationOffset = MEDIA_PREFIX)
}
