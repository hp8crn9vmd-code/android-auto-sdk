package auto.phone.sdk

import aap_protobuf.service.mediaplayback.message.MediaPlaybackStatusOuterClass.MediaPlaybackStatus
import aap_protobuf.service.navigationstatus.message.NavigationDistanceOuterClass.NavigationDistance.DistanceUnits
import aap_protobuf.service.navigationstatus.message.NavigationManeuverOuterClass.NavigationManeuver.NavigationType
import aap_protobuf.service.navigationstatus.message.NavigationNextTurnEventOuterClass.NavigationNextTurnEvent.NextTurnEnum
import aap_protobuf.service.navigationstatus.message.NavigationNextTurnEventOuterClass.NavigationNextTurnEvent.TurnSide
import aap_protobuf.service.navigationstatus.message.NavigationStatusOuterClass.NavigationStatus.NavigationStatusEnum
import net.prototux.aare.aap.PhoneDescription
import net.prototux.aare.aap.pinPeer
import net.prototux.aare.aap.sim.HeadUnitSimulator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class CarDisplaysTest {
    private val turn = Guidance(
        NavigationType.TURN_NORMAL_LEFT, road = "Main Street", instruction = "Turn left",
        distance = TravelDistance(1.2, DistanceUnits.KILOMETERS_P1), secondsToTurn = 90,
        arrival = Arrival("Home", TravelDistance(12.0, DistanceUnits.KILOMETERS), 900, "14:35"),
    )

    private fun config(hu: HeadUnitSimulator) = ProjectionConfig(
        SimulatedCar.identity, PhoneDescription("Phone", "SDK"), pins = pinPeer(hu.huCert.certificate), peerKey = "loopback",
        carNavigation = true, carNowPlaying = true,
    )

    private fun <T> LinkedBlockingQueue<T>.next(): T = checkNotNull(poll(8, TimeUnit.SECONDS)) { "nothing reached the car" }

    @Test
    fun showsGuidanceReroutingAndItsEnd() {
        val displays = LinkedBlockingQueue<NavigationDisplay>()
        SimulatedCar(object : ProjectionListener {
            override fun onEvent(event: ProjectionEvent) = Unit
            override fun onNavigationDisplay(display: NavigationDisplay) { displays.add(display) }
        }, ::config).use { car ->
            car.session.showGuidance(turn) // Before the car is connected: sent once it is.
            assertEquals(NavigationDisplay(null, null), displays.next())
            assertEquals(NavigationStatusEnum.ACTIVE, car.hu.navStatuses.next())
            val step = car.hu.navStates.next()
            assertEquals(NavigationType.TURN_NORMAL_LEFT, step.getSteps(0).maneuver.type)
            assertEquals("Turn left", step.getSteps(0).cue.getAlternateText(0))
            val position = car.hu.navPositions.next()
            assertEquals("1.2", position.stepDistance.distance.displayValue)
            assertEquals(1200, position.stepDistance.distance.meters)
            assertEquals("14:35", position.getDestinationDistances(0).estimatedTimeAtArrival)
            car.session.showRerouting()
            assertEquals(NavigationStatusEnum.REROUTING, car.hu.navStatuses.next())
            car.session.showGuidance(turn)
            assertEquals(NavigationStatusEnum.ACTIVE, car.hu.navStatuses.next())
            car.session.endGuidance()
            assertEquals(NavigationStatusEnum.INACTIVE, car.hu.navStatuses.next())
        }
    }

    @Test
    fun olderCarsGetTheTurnEvent() {
        SimulatedCar({ }, ::config, { HeadUnitSimulator(it, protocolMinor = 5) }).use { car ->
            car.session.showGuidance(turn)
            val event = car.hu.navTurns.next()
            assertEquals("Main Street", event.road)
            assertEquals(NextTurnEnum.TURN to TurnSide.LEFT, event.event to event.turnSide)
            assertTrue(car.hu.navStates.isEmpty())
        }
    }

    @Test
    fun showsTheTrackAndItsState() {
        SimulatedCar({ }, ::config).use { car ->
            car.session.showNowPlaying(NowPlaying("Song", "Artist", "Album", 200))
            car.session.showPlayback(PlaybackState(MediaPlaybackStatus.State.PLAYING, 42, "Player"))
            val track = car.hu.tracks.next()
            assertEquals(listOf("Song", "Artist", "Album", 200), listOf(track.song, track.artist, track.album, track.durationSeconds))
            val state = car.hu.playbackStates.next()
            assertEquals(MediaPlaybackStatus.State.PLAYING, state.state)
            assertTrue(state.playbackSeconds in 42..50)
        }
    }

    @Test
    fun channelsStayClosedUnlessEnabled() {
        val connected = CountDownLatch(1)
        SimulatedCar({ if (it is ProjectionEvent.Connected) connected.countDown() }).use { car ->
            assertTrue(connected.await(8, TimeUnit.SECONDS))
            car.session.showGuidance(turn)
            car.session.showNowPlaying(NowPlaying("Song"))
            assertNull(car.hu.navStatuses.poll(300, TimeUnit.MILLISECONDS))
            assertTrue(car.hu.navStatus !in car.hu.openedChannels && car.hu.playback !in car.hu.openedChannels)
        }
    }

    @Test
    fun everyManeuverHasATurnForOlderCars() {
        for (type in NavigationType.entries - NavigationType.UNKNOWN) assertTrue("$type", turnKind(type) != NextTurnEnum.UNKNOWN)
        assertEquals(TurnSide.LEFT, turnSide(NavigationType.ROUNDABOUT_ENTER_AND_EXIT_CW_WITH_ANGLE))
        assertEquals(TurnSide.RIGHT, turnSide(NavigationType.ROUNDABOUT_ENTER_AND_EXIT_CCW_WITH_ANGLE))
        assertEquals(TurnSide.RIGHT, turnSide(NavigationType.DESTINATION_RIGHT))
        assertEquals(TurnSide.UNSPECIFIED, turnSide(NavigationType.STRAIGHT))
    }

    @Test
    fun takesOnlyPngImagesAndKeepsProgressAcrossAReconnect() {
        assertThrows(IllegalArgumentException::class.java) { NowPlaying("Song", albumArt = byteArrayOf(-1, -40, -1)) }
        assertThrows(IllegalArgumentException::class.java) { Guidance(NavigationType.STRAIGHT, turnImage = ByteArray(100)) }
        val playing = PlaybackState(MediaPlaybackStatus.State.PLAYING, 10)
        assertEquals(15, playing.after(5).positionSeconds)
        assertEquals(10, playing.copy(state = MediaPlaybackStatus.State.PAUSED).after(5).positionSeconds)
    }
}
