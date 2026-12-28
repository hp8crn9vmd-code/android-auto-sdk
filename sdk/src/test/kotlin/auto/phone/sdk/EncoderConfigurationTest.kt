package auto.phone.sdk

import android.media.MediaCodecInfo.CodecProfileLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class EncoderConfigurationTest {
    @Test
    fun avcLevelFitsTheNegotiatedFormat() {
        fun level(width: Int, height: Int, fps: Int, bitRate: Int = 5_000_000) = avcLevel(VideoFormat(width, height, fps), bitRate)
        assertEquals(CodecProfileLevel.AVCLevel31, level(800, 480, 30))
        assertEquals(CodecProfileLevel.AVCLevel31, level(1280, 720, 30))
        assertEquals(CodecProfileLevel.AVCLevel32, level(1280, 720, 60))
        assertEquals(CodecProfileLevel.AVCLevel4, level(1920, 1080, 30))
        assertEquals(CodecProfileLevel.AVCLevel42, level(1080, 1920, 60))
        assertEquals(CodecProfileLevel.AVCLevel5, level(2560, 1440, 30))
        assertEquals(CodecProfileLevel.AVCLevel52, level(3840, 2160, 60))
        assertEquals(CodecProfileLevel.AVCLevel42, level(1920, 1080, 30, bitRate = 25_000_000))
    }

    @Test
    fun acceptedProfileIsConfiguredOnce() {
        val calls = mutableListOf<String>()
        configureWithFallback({ calls += "configure($it)" }, { calls += "reset" })
        assertEquals(listOf("configure(true)"), calls)
    }

    @Test
    fun refusedProfileFallsBackToEncoderDefaultsAfterReset() {
        for (refusal in listOf(IllegalArgumentException(), IllegalStateException())) {
            val calls = mutableListOf<String>()
            configureWithFallback({ withProfile ->
                calls += "configure($withProfile)"
                if (withProfile) throw refusal
            }, { calls += "reset" })
            assertEquals(listOf("configure(true)", "reset", "configure(false)"), calls)
        }
    }

    @Test
    fun secondRefusalReachesTheCaller() {
        assertThrows(IllegalStateException::class.java) {
            configureWithFallback({ throw IllegalStateException() }, {})
        }
    }

    @Test
    fun defaultBitrateFollowsTheResolution() {
        assertEquals(2_000_000, defaultBitRate(VideoFormat(800, 480, 30)))
        assertEquals(3_317_760, defaultBitRate(VideoFormat(1280, 720, 30)))
        assertEquals(6_000_000, defaultBitRate(VideoFormat(1280, 720, 60)))
        assertEquals(7_464_960, defaultBitRate(VideoFormat(1920, 1080, 30)))
        assertEquals(8_000_000, defaultBitRate(VideoFormat(3840, 2160, 60)))
    }
}
