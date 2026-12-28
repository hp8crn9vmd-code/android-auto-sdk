package auto.phone.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveBitrateTest {
    private val applied = mutableListOf<Int>()
    private val rate = AdaptiveBitrate(6_000_000) { applied += it }
    private var now = 0L

    private fun link(pending: Int = 0, overflows: Long = 0, ack: Long = 30, send: Long = 2, measurable: Boolean = true) =
        VideoLink(measurable, pending, overflows, ack, send)

    /** Frames at 30 per second for [ms]. */
    private fun run(ms: Long, link: VideoLink) {
        val end = now + ms
        while (now < end) {
            rate.onFrame(now, link)
            now += 33
        }
    }

    @Test
    fun goesDownOnlyAfterSustainedCongestion() {
        run(1_200, link(pending = 4))
        assertEquals(emptyList<Int>(), applied)
        run(600, link(pending = 4))
        assertEquals(listOf(4_500_000), applied)
    }

    @Test
    fun everySignOfCongestionCounts() {
        for (sign in listOf(link(pending = 2), link(ack = 300), link(send = 100))) {
            val seen = mutableListOf<Int>()
            val each = AdaptiveBitrate(6_000_000) { seen += it }
            for (t in 0L..2_000L step 33) each.onFrame(t, sign)
            assertEquals("$sign", listOf(4_500_000), seen)
        }
    }

    @Test
    fun staysBetweenItsLimits() {
        run(60_000, link(pending = 8))
        assertEquals(1_500_000, rate.bitrate)
        run(300_000, link())
        assertEquals(6_000_000, rate.bitrate)
        assertTrue(applied.all { it in 1_500_000..6_000_000 })
        val quiet = applied.size
        run(30_000, link())
        assertEquals(quiet, applied.size)
        assertEquals(1_000_000, AdaptiveBitrate(2_000_000) { }.minimum)
        assertEquals(800_000, AdaptiveBitrate(800_000) { }.minimum)
    }

    @Test
    fun goesUpSlowly() {
        run(1_800, link(pending = 4))
        assertEquals(4_500_000, rate.bitrate)
        run(9_000, link())
        assertEquals(4_500_000, rate.bitrate)
        run(2_500, link())
        assertEquals(4_950_000, rate.bitrate)
    }

    @Test
    fun droppedFramesCountMoreAndBriefCongestionIsForgotten() {
        repeat(20) {
            run(400, link(pending = 4))
            run(1_600, link())
        }
        assertEquals(emptyList<Int>(), applied)
        for (overflow in 1L..3L) run(300, link(pending = 4, overflows = overflow).also { rate.onFrame(now, link(overflows = overflow - 1)) })
        assertEquals(listOf(4_500_000), applied)
    }

    @Test
    fun ignoresTimeWithoutAMeasurableLink() {
        run(1_200, link(pending = 4))
        run(300, link(measurable = false))
        run(1_200, link(pending = 4))
        now += 5_000 // The screen was still.
        run(1_200, link(pending = 4))
        run(20_000, link(pending = 9, ack = 999, send = 999, measurable = false))
        assertEquals(emptyList<Int>(), applied)
    }
}
