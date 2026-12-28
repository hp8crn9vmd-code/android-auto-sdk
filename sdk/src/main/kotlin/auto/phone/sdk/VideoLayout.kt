package auto.phone.sdk

import aap_protobuf.service.media.shared.message.InsetsOuterClass.Insets
import aap_protobuf.service.media.shared.message.UiConfigOuterClass.UiConfig
import aap_protobuf.service.media.sink.message.VideoConfigurationOuterClass.VideoConfiguration

/** A rectangle in video frame pixels. */
data class VideoArea(val left: Int, val top: Int, val width: Int, val height: Int)

/**
 * Where a picture belongs in the video frame. The car shows only [visible], the frame less its margins:
 * a 1920x720 screen can ask for a 1920x1080 frame with 360 rows of margin. [content] also leaves out what
 * the car draws over the picture, such as its own bar or a rounded corner.
 */
data class VideoLayout(val frameWidth: Int, val frameHeight: Int, val visible: VideoArea, val content: VideoArea) {
    internal companion object {
        /*
         * The margin rules follow AARE's ProjectionLayout (GPL-3.0, see README.md): explicit sides replace the
         * even width/height split, since cars send both for older phones. Values are uint32 on the wire, so an
         * "unset" -1 reads as negative; every side is clamped and at least one pixel stays visible.
         */
        fun of(config: VideoConfiguration, frameWidth: Int, frameHeight: Int): VideoLayout {
            val ui = if (config.hasUiConfig()) config.uiConfig else UiConfig.getDefaultInstance()
            val visible = if (ui.hasMargins()) {
                VideoArea(0, 0, frameWidth, frameHeight).less(ui.margins)
            } else {
                val x = config.widthMargin.coerceIn(0, frameWidth - 1)
                val y = config.heightMargin.coerceIn(0, frameHeight - 1)
                VideoArea(x / 2, y / 2, frameWidth - x, frameHeight - y)
            }
            val content = when {
                ui.hasContentInsets() -> visible.less(ui.contentInsets)
                ui.hasStableContentInsets() -> visible.less(ui.stableContentInsets)
                else -> visible
            }
            return VideoLayout(frameWidth, frameHeight, visible, content)
        }

        private fun VideoArea.less(insets: Insets): VideoArea {
            val l = insets.left.coerceIn(0, width - 1)
            val t = insets.top.coerceIn(0, height - 1)
            val r = insets.right.coerceIn(0, width - 1 - l)
            val b = insets.bottom.coerceIn(0, height - 1 - t)
            return VideoArea(left + l, top + t, width - l - r, height - t - b)
        }
    }
}
