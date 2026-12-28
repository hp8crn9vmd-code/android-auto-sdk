package auto.phone.sdk

import aap_protobuf.service.media.shared.message.MediaCodecTypeOuterClass.MediaCodecType
import aap_protobuf.service.media.sink.message.VideoCodecResolutionTypeOuterClass.VideoCodecResolutionType
import aap_protobuf.service.media.sink.message.VideoConfigurationOuterClass.VideoConfiguration
import aap_protobuf.service.media.sink.message.VideoFrameRateTypeOuterClass.VideoFrameRateType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MediaConfigurationTest {
    @Test
    fun picksReceiverPreferenceOnlyWhenEncoderSupportsIt() {
        val large = VideoConfiguration.newBuilder()
            .setCodecResolution(VideoCodecResolutionType.VIDEO_1920x1080)
            .setFrameRate(VideoFrameRateType.VIDEO_FPS_60)
            .build()
        val medium = large.toBuilder()
            .setCodecResolution(VideoCodecResolutionType.VIDEO_1280x720)
            .setFrameRate(VideoFrameRateType.VIDEO_FPS_30)
            .build()
        val hevc = medium.toBuilder().setVideoCodecType(MediaCodecType.MEDIA_CODEC_VIDEO_H265).build()
        val options = listOf(large, medium, hevc)
        assertEquals(1, selectVideoConfiguration(options, listOf(2, 0), 1280 * 720, 30))
        assertEquals(1, selectVideoConfiguration(options, listOf(1, 0), 1920 * 1080, 60))
        assertEquals(0, selectVideoConfiguration(options, emptyList(), 1920 * 1080, 60))
    }

    @Test
    fun mapsTouchInsideContentAndClampsExistingDrags() {
        val mapper = TouchMapper(1600, 900, 800, 800)
        assertNull(mapper.map(349f, 450f))
        assertNull(mapper.map(Float.NaN, 450f))
        assertEquals(TouchMapper.Point(400f, 400f), mapper.map(800f, 450f))
        assertEquals(0f, mapper.map(349f, 450f, clamp = true)!!.x, 0f)
        assertNotNull(mapper.map(1249f, 899f))
    }
}
