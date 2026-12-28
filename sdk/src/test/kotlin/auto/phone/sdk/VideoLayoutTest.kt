package auto.phone.sdk

import aap_protobuf.service.media.shared.message.InsetsOuterClass.Insets
import aap_protobuf.service.media.shared.message.UiConfigOuterClass.UiConfig
import aap_protobuf.service.media.sink.message.VideoCodecResolutionTypeOuterClass.VideoCodecResolutionType
import aap_protobuf.service.media.sink.message.VideoConfigurationOuterClass.VideoConfiguration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoLayoutTest {
    private fun config(resolution: VideoCodecResolutionType, widthMargin: Int = 0, heightMargin: Int = 0, ui: UiConfig? = null) =
        VideoConfiguration.newBuilder().setCodecResolution(resolution).setWidthMargin(widthMargin).setHeightMargin(heightMargin)
            .apply { ui?.let { setUiConfig(it) } }.build()

    private fun insets(left: Int, top: Int, right: Int, bottom: Int) =
        Insets.newBuilder().setLeft(left).setTop(top).setRight(right).setBottom(bottom).build()

    private fun layout(config: VideoConfiguration) = VideoFormat.from(config)!!.layout

    @Test
    fun centresTheVisibleAreaBetweenTheMargins() {
        val area = VideoArea(0, 180, 1920, 720)
        assertEquals(VideoLayout(1920, 1080, area, area), layout(config(VideoCodecResolutionType.VIDEO_1920x1080, heightMargin = 360)))
        assertEquals(VideoFormat(1280, 720, 30), VideoFormat.from(config(VideoCodecResolutionType.VIDEO_1280x720)))
    }

    @Test
    fun explicitSidesReplaceTheEvenSplitAndInsetsShrinkOnlyTheContent() {
        val ui = UiConfig.newBuilder().setMargins(insets(0, 100, 0, 260)).setContentInsets(insets(80, 0, 0, 40)).build()
        val result = layout(config(VideoCodecResolutionType.VIDEO_1920x1080, heightMargin = 360, ui = ui))
        assertEquals(VideoArea(0, 100, 1920, 720), result.visible)
        assertEquals(VideoArea(80, 100, 1840, 680), result.content)
    }

    @Test
    fun unsetAndOversizedMarginsLeaveAUsableArea() {
        assertEquals(VideoArea(0, 0, 800, 480), layout(config(VideoCodecResolutionType.VIDEO_800x480, -1, -1)).visible)
        val swallowed = layout(config(VideoCodecResolutionType.VIDEO_800x480, 5000, 480,
            UiConfig.newBuilder().setContentInsets(insets(9, 9, 9, 9)).build()))
        assertEquals(1 to 1, swallowed.visible.width to swallowed.visible.height)
        assertEquals(1 to 1, swallowed.content.width to swallowed.content.height)
    }

    @Test
    fun choosesByWhatTheCarShowsRatherThanByTheFrame() {
        val mostlyMargin = config(VideoCodecResolutionType.VIDEO_1920x1080, widthMargin = 1200, heightMargin = 600)
        val full = config(VideoCodecResolutionType.VIDEO_1280x720)
        assertEquals(1, selectVideoConfiguration(listOf(mostlyMargin, full), emptyList(), 1920 * 1080, 60))
        val sameArea = config(VideoCodecResolutionType.VIDEO_1920x1080, widthMargin = 640, heightMargin = 360)
        assertEquals(1, selectVideoConfiguration(listOf(sameArea, full), emptyList(), 1920 * 1080, 60))
    }

    // The panel sizes below come from AARE's tests, which record real cars.

    private fun touch(panelWidth: Int, panelHeight: Int, config: VideoConfiguration) = CarTouch(layout(config), panelWidth, panelHeight)

    @Test
    fun aPanelWithoutASizeReportsVisiblePixels() {
        val touch = touch(0, 0, config(VideoCodecResolutionType.VIDEO_1920x1080, heightMargin = 360))
        assertEquals(TouchMapper.Point(721f, 543f), touch.toFrame(721, 363))
    }

    @Test
    fun aSmallerPanelIsScaledAndMovedPastTheMargins() {
        val touch = touch(1280, 480, config(VideoCodecResolutionType.VIDEO_1920x1080, heightMargin = 360))
        assertEquals(TouchMapper.Point(960f, 540f), touch.toFrame(640, 240))
        assertEquals(180f, touch.toFrame(0, 0).y, 0f)
        assertEquals(900f, touch.toFrame(1280, 480).y, 0.01f)
    }

    @Test
    fun aLargerPanelOfTheSameShapeReportsVisiblePixels() {
        val touch = touch(1200, 1244, config(VideoCodecResolutionType.VIDEO_1920x1080, widthMargin = 878))
        assertEquals(TouchMapper.Point(1462f, 1062f), touch.toFrame(1023, 1062))
        val otherShape = touch(2000, 2000, config(VideoCodecResolutionType.VIDEO_1920x1080, widthMargin = 878))
        assertEquals(TouchMapper.Point(960f, 540f), otherShape.toFrame(1000, 1000))
    }

    @Test
    fun aLowerStreamStillScalesTheCarsOwnPanel() {
        val touch = CarTouch(layout(config(VideoCodecResolutionType.VIDEO_1280x720)), 1920, 1080, 1920, 1080)
        assertEquals(TouchMapper.Point(640f, 360f), touch.toFrame(960, 540))
    }

    @Test
    fun aTouchPastTheDeclaredPanelProvesItWrong() {
        val touch = touch(100, 100, config(VideoCodecResolutionType.VIDEO_1280x720))
        assertEquals(500f, touch.toFrame(500, 50).x, 0.001f)
        assertEquals(360f, touch.toFrame(500, 50).y, 0.001f)
    }

    @Test
    fun mapsToAPhoneScreenInsideTheContent() {
        // A 1080x2160 phone in a 1920x720 visible area is 360 pixels wide, from x = 780.
        val touch = touch(1920, 720, config(VideoCodecResolutionType.VIDEO_1920x1080, heightMargin = 360))
        assertEquals(TouchMapper.Point(540f, 1080f), touch.toScreen(960, 360, 1080, 2160))
        assertNull(touch.toScreen(700, 360, 1080, 2160))
        assertEquals(0f, touch.toScreen(700, 360, 1080, 2160, clamp = true)!!.x, 0f)
        assertEquals(TouchMapper.Point(0f, 0f), touch.toScreen(780, 0, 1080, 2160))
    }
}
