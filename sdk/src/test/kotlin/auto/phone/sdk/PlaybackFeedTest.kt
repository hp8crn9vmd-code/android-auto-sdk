package auto.phone.sdk

import net.prototux.aare.aap.pcm.PcmFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackFeedTest {
    private class Car : PlaybackSink {
        override var granted: Boolean? = null
        override var started = false
        override var hasRoom = true
        val calls = mutableListOf<String>()
        val sent = mutableListOf<Long>()
        override fun requestFocus(playing: Boolean) {
            calls += if (playing) "ask" else "release"
            if (!playing) granted = null
        }
        override fun start() { calls += "start"; started = true }
        override fun stop() { calls += "stop"; started = false }
        override fun send(pcm: ByteArray, presentationTimeUs: Long) { sent += presentationTimeUs }
    }

    private val car = Car()
    private var now = 10_000L
    private val feed = PlaybackFeed(car, PcmFormat(48_000, 2)) { now }

    /** Offers [ms] of captured audio in real time; each chunk's timestamp is its time. */
    private fun play(ms: Int, sound: Boolean = true) {
        val end = now + ms
        while (now < end) {
            feed.offer(ByteArray(feed.chunkBytes) { if (sound) 100 else 0 }, now)
            now += 43
        }
    }

    @Test
    fun leavesTheCarAloneWhileThePhoneIsSilent() {
        play(10_000, sound = false)
        feed.end()
        assertEquals(emptyList<String>(), car.calls)
        assertEquals(8192, feed.chunkBytes)
    }

    @Test
    fun opensTheStreamOnceTheCarAgreesAndClosesItAfterSilence() {
        play(300)
        assertEquals(listOf("ask"), car.calls)
        assertTrue(car.sent.isEmpty())
        car.granted = true
        val agreed = now
        play(1_000)
        assertEquals(listOf("ask", "start"), car.calls)
        assertTrue("starts close to real time", car.sent.first() >= agreed - 260)
        assertEquals("in order without gaps", car.sent.indices.map { car.sent.first() + it * 43L }, car.sent)
        play(2_900, sound = false)
        assertTrue(car.started)
        play(300, sound = false)
        assertEquals(listOf("ask", "start", "stop", "release"), car.calls)
        play(100)
        assertEquals("ask", car.calls.last())
    }

    @Test
    fun asksAgainOnlyWhileTheCarDoesNotAnswer() {
        play(5_000)
        assertEquals(listOf("ask", "ask", "ask"), car.calls)
        car.granted = false
        play(5_000)
        assertEquals(3, car.calls.size)
        car.granted = true // The car hands the sound over later by itself.
        play(500)
        assertEquals("start", car.calls.last())
        assertTrue(car.sent.isNotEmpty())
    }

    @Test
    fun stopsWhenFocusIsTakenAndResumesWhenItReturns() {
        car.granted = true
        play(500)
        car.granted = false
        play(500)
        assertFalse(car.started)
        assertEquals(listOf("ask", "start", "stop"), car.calls)
        val before = car.sent.size
        car.granted = true
        val returned = now
        play(500)
        assertTrue(car.started)
        assertTrue(car.sent[before] >= returned - 260)
    }

    @Test
    fun staysNearRealTimeWhenTheCarFallsBehind() {
        car.granted = true
        play(500)
        car.hasRoom = false
        play(2_000)
        car.hasRoom = true
        val before = car.sent.size
        val resumed = now
        play(43)
        assertTrue(car.sent[before] >= resumed - 260)
    }
}
