package auto.phone.sdk

import aap_protobuf.service.media.shared.message.MediaCodecTypeOuterClass.MediaCodecType
import aap_protobuf.service.media.sink.message.VideoCodecResolutionTypeOuterClass.VideoCodecResolutionType
import aap_protobuf.service.media.sink.message.VideoConfigurationOuterClass.VideoConfiguration
import aap_protobuf.service.media.sink.message.VideoFrameRateTypeOuterClass.VideoFrameRateType

/** The chosen stream: the encoded frame's size and rate, and where the car shows a picture in it. */
data class VideoFormat(
    val width: Int,
    val height: Int,
    val fps: Int,
    val layout: VideoLayout = VideoArea(0, 0, width, height).let { VideoLayout(width, height, it, it) },
) {
    internal companion object {
        fun from(config: VideoConfiguration): VideoFormat? {
            if (config.hasVideoCodecType() && config.videoCodecType != MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP) return null
            val (width, height) = frameSize(config) ?: return null
            val fps = if (config.hasFrameRate() && config.frameRate == VideoFrameRateType.VIDEO_FPS_60) 60 else 30
            return VideoFormat(width, height, fps, VideoLayout.of(config, width, height))
        }

        private fun frameSize(config: VideoConfiguration): Pair<Int, Int>? {
            if (!config.hasCodecResolution()) return null
            return when (config.codecResolution) {
                VideoCodecResolutionType.VIDEO_800x480 -> 800 to 480
                VideoCodecResolutionType.VIDEO_1280x720 -> 1280 to 720
                VideoCodecResolutionType.VIDEO_1920x1080 -> 1920 to 1080
                VideoCodecResolutionType.VIDEO_2560x1440 -> 2560 to 1440
                VideoCodecResolutionType.VIDEO_3840x2160 -> 3840 to 2160
                VideoCodecResolutionType.VIDEO_720x1280 -> 720 to 1280
                VideoCodecResolutionType.VIDEO_1080x1920 -> 1080 to 1920
                VideoCodecResolutionType.VIDEO_1440x2560 -> 1440 to 2560
                VideoCodecResolutionType.VIDEO_2160x3840 -> 2160 to 3840
                else -> null
            }
        }

        /** The visible area of the largest resolution the car offers, in any codec: its own screen. */
        fun largestVisible(configs: List<VideoConfiguration>): VideoArea? =
            configs.mapNotNull { config -> frameSize(config)?.let { (width, height) -> VideoLayout.of(config, width, height).visible } }
                .maxByOrNull { it.width * it.height }
    }
}

internal fun compatibleVideoIndices(configs: List<VideoConfiguration>, maxPixels: Int, maxFps: Int): List<Int> =
    configs.indices.filter { index ->
        val format = VideoFormat.from(configs[index])
        format != null && format.width * format.height <= maxPixels && format.fps <= maxFps
    }

internal fun selectVideoConfiguration(
    configs: List<VideoConfiguration>,
    preferred: List<Int>,
    maxPixels: Int,
    maxFps: Int,
): Int {
    val compatible = compatibleVideoIndices(configs, maxPixels, maxFps)
    // The most visible pixels, then the higher rate, then the frame that spends less on margins.
    return preferred.firstOrNull { it in compatible } ?: compatible.associateWith { VideoFormat.from(configs[it])!! }.entries.maxWithOrNull(
        compareBy({ (_, format) -> format.layout.visible.let { it.width * it.height } },
            { (_, format) -> format.fps }, { (_, format) -> -format.width * format.height }),
    )?.key ?: error("no compatible video configuration")
}
