package auto.phone.sdk

import aap_protobuf.service.control.message.UpdateUiConfigRequestOuterClass.UpdateUiConfigRequest
import aap_protobuf.service.inputsource.message.InputReportOuterClass.InputReport
import aap_protobuf.service.media.shared.message.AudioConfigurationOuterClass.AudioConfiguration
import aap_protobuf.service.media.shared.message.InsetsOuterClass.Insets
import aap_protobuf.service.media.shared.message.UiConfigOuterClass.UiConfig
import aap_protobuf.service.media.sink.message.AudioStreamTypeOuterClass.AudioStreamType
import net.prototux.aare.aap.PhoneDescription
import net.prototux.aare.aap.PhoneIdentity
import net.prototux.aare.aap.SocketTransport
import net.prototux.aare.aap.loopbackPhone
import net.prototux.aare.aap.pcm.PcmFormat
import net.prototux.aare.aap.pinPeer
import net.prototux.aare.aap.sim.HeadUnitSimulator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.OutputStream
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ProjectionSessionTest {
    @Test
    fun streamsAvcAndReceivesTouchFromPinnedHeadUnit() {
        ServerSocket(0).use { server ->
            server.soTimeout = 5_000
            val frames = LinkedBlockingQueue<ByteArray>()
            // Open the client first so we can give both sides each other's test identities.
            val socket = java.net.Socket("127.0.0.1", server.localPort)
            server.accept().use { receiverSocket ->
                val hu = HeadUnitSimulator(SocketTransport(receiverSocket), videoOut = object : OutputStream() {
                    override fun write(value: Int) = Unit
                    override fun write(bytes: ByteArray, offset: Int, length: Int) {
                        frames.add(bytes.copyOfRange(offset, offset + length))
                    }
                })
                val connected = CountDownLatch(1)
                val videoFocus = CountDownLatch(1)
                val closed = LinkedBlockingQueue<CloseReason>()
                val inputs = LinkedBlockingQueue<InputReport>()
                val config = ProjectionConfig(
                    identity, PhoneDescription("Test phone", "SDK"),
                    pins = pinPeer(hu.huCert.certificate), peerKey = "loopback",
                )
                val session = ProjectionSession.start(Routes.custom { SocketTransport(socket) }, config, object : ProjectionListener {
                    override fun onEvent(event: ProjectionEvent) {
                        if (event is ProjectionEvent.Connected) connected.countDown()
                        if (event is ProjectionEvent.Closed) closed.add(event.reason)
                    }

                    override fun onVideoFocus(projected: Boolean) {
                        if (projected) videoFocus.countDown()
                    }

                    override fun onInput(report: InputReport) {
                        inputs.add(report)
                    }
                })
                try {
                    hu.start()
                    assertTrue("AAP negotiation", connected.await(8, TimeUnit.SECONDS))
                    assertTrue("head unit gave video focus", videoFocus.await(8, TimeUnit.SECONDS))
                    val avcConfig = byteArrayOf(0, 0, 0, 1, 0x67)
                    val keyUnit = byteArrayOf(0, 0, 0, 1, 0x65, 0x12)
                    session.sendVideoConfig(avcConfig)
                    assertTrue(session.sendVideo(keyUnit, 1000, keyFrame = true))
                    assertArrayEquals(avcConfig, frames.poll(5, TimeUnit.SECONDS))
                    assertArrayEquals(keyUnit, frames.poll(5, TimeUnit.SECONDS))
                    hu.tap(40, 50)
                    val pointer = checkNotNull(inputs.poll(5, TimeUnit.SECONDS)).touchEvent.pointerDataList.single()
                    assertEquals(40, pointer.x)
                    assertEquals(50, pointer.y)
                    session.close()
                    assertEquals(CloseReason.STOPPED, closed.poll(5, TimeUnit.SECONDS))
                } finally {
                    session.close()
                    hu.stop()
                    socket.close()
                }
            }
        }
    }

    @Test
    fun reportsMarginsAndTheirChangesWithMatchingTouch() {
        fun ui(top: Int, bottom: Int) = UiConfig.newBuilder().setMargins(Insets.newBuilder().setTop(top).setBottom(bottom)).build()
        val formats = LinkedBlockingQueue<VideoFormat>()
        val layouts = LinkedBlockingQueue<VideoLayout>()
        val touches = LinkedBlockingQueue<CarTouch>()
        val focused = CountDownLatch(1)
        SimulatedCar(object : ProjectionListener {
            override fun onEvent(event: ProjectionEvent) = Unit
            override fun onVideoFormat(session: ProjectionSession, format: VideoFormat) { formats.add(format) }
            override fun onVideoLayout(layout: VideoLayout) { layouts.add(layout) }
            override fun onCarTouch(touch: CarTouch) { touches.add(touch) }
            override fun onVideoFocus(projected: Boolean) { if (projected) focused.countDown() }
        }, unit = { HeadUnitSimulator(it, videoUiConfig = ui(60, 60)) }).use { car ->
            assertEquals(VideoArea(0, 60, 1280, 600), formats.poll(8, TimeUnit.SECONDS)?.layout?.visible)
            // The simulator's 1280x720 panel covers the 600 visible rows.
            assertEquals(TouchMapper.Point(640f, 360f), touches.poll(5, TimeUnit.SECONDS)?.toFrame(640, 360))
            assertTrue(focused.await(8, TimeUnit.SECONDS))
            car.hu.updateUiConfig(UpdateUiConfigRequest.newBuilder().setUiConfig(ui(0, 120)).build())
            assertEquals(VideoArea(0, 0, 1280, 600), layouts.poll(5, TimeUnit.SECONDS)?.visible)
            assertEquals(TouchMapper.Point(640f, 300f), touches.poll(5, TimeUnit.SECONDS)?.toFrame(640, 360))
            assertEquals(120, car.hu.uiConfigReplies.poll(5, TimeUnit.SECONDS)?.margins?.bottom)
        }
    }

    @Test
    fun playsCapturedSoundAfterTheCarGrantsFocus() {
        val ready = CountDownLatch(1)
        SimulatedCar(object : ProjectionListener {
            override fun onEvent(event: ProjectionEvent) = Unit
            override fun onAudioFormat(stream: AudioStreamType, format: AudioConfiguration) { ready.countDown() }
        }, config = { hu ->
            ProjectionConfig(identity, PhoneDescription("Phone", "SDK"), pins = pinPeer(hu.huCert.certificate), peerKey = "loopback",
                audioStreams = setOf(AudioStreamType.AUDIO_STREAM_MEDIA))
        }).use { car ->
            assertTrue(ready.await(8, TimeUnit.SECONDS))
            val sink = checkNotNull(car.session.playbackSink())
            val feed = PlaybackFeed(sink, PcmFormat(48_000, 2)) { System.nanoTime() / 1_000_000 }
            var time = 0L
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (car.hu.audioChunks.get() < 10 && System.nanoTime() < end) {
                feed.offer(ByteArray(feed.chunkBytes) { 100 }, time)
                time += 42_667
                Thread.sleep(10)
            }
            assertTrue("sound reached the car", car.hu.audioChunks.get() >= 10)
            assertEquals(true, sink.granted)
            feed.end()
            assertEquals(false, sink.started)
        }
    }

    @Test
    fun retriesIoFailureWithFreshRouteAndStopsOnPermissionDenial() {
        val attempts = AtomicInteger()
        val events = LinkedBlockingQueue<ProjectionEvent>()
        val route = Routes.custom {
            if (attempts.incrementAndGet() == 1) throw IOException("receiver unavailable")
            throw SecurityException("USB permission denied")
        }
        ProjectionSession.start(route, ProjectionConfig(identity, PhoneDescription("Phone", "SDK"), retries = 3)) {
            events.add(it)
        }.use {
            assertEquals(ProjectionEvent.Connecting(1, ProjectionRoute.Kind.CUSTOM), events.poll(3, TimeUnit.SECONDS))
            assertEquals(ProjectionEvent.Retrying(CloseReason.CONNECTION_LOST, 250), events.poll(3, TimeUnit.SECONDS))
            assertEquals(ProjectionEvent.Connecting(2, ProjectionRoute.Kind.CUSTOM), events.poll(3, TimeUnit.SECONDS))
            assertEquals(ProjectionEvent.Closed(CloseReason.PERMISSION_DENIED), events.poll(3, TimeUnit.SECONDS))
            assertEquals(2, attempts.get())
        }
    }

    @Test
    fun closeCancelsConnectionAndReleasesRoute() {
        val started = CountDownLatch(1)
        val resourceReleased = CountDownLatch(1)
        val events = LinkedBlockingQueue<ProjectionEvent>()
        val route = ProjectionRoute(ProjectionRoute.Kind.CUSTOM, false) { resources ->
            resources.add { resourceReleased.countDown() }
            started.countDown()
            check(CountDownLatch(1).await(5, TimeUnit.SECONDS))
            error("route unexpectedly finished")
        }
        val session = ProjectionSession.start(route, ProjectionConfig(identity, PhoneDescription("Phone", "SDK"))) {
            events.add(it)
        }
        try {
            assertTrue(started.await(3, TimeUnit.SECONDS))
            session.close()
            assertTrue(resourceReleased.await(3, TimeUnit.SECONDS))
            assertEquals(ProjectionEvent.Connecting(1, ProjectionRoute.Kind.CUSTOM), events.poll(3, TimeUnit.SECONDS))
            assertEquals(ProjectionEvent.Closed(CloseReason.STOPPED), events.poll(3, TimeUnit.SECONDS))
        } finally {
            session.close()
        }
    }

    private val identity = PhoneIdentity(loopbackPhone.certificate, loopbackPhone.keyPair.private)
}
