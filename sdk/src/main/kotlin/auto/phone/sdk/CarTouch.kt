package auto.phone.sdk

import kotlin.math.abs

/**
 * Maps the coordinates of an `InputReport` touch to the video frame or to a phone screen shown in it.
 * The car's touch panel covers the visible part of the frame ([VideoLayout.visible]), in units that the
 * car declares. Use one instance from one thread, and the newest one the SDK supplied.
 *
 * The rules follow AARE's TouchMapper (GPL-3.0, see README.md), which were found on real cars:
 * - a panel without a size reports visible pixels;
 * - a panel larger than the car's visible area but of the same shape also reports visible pixels;
 * - any other panel is scaled to the visible area;
 * - a coordinate beyond the declared panel proves the panel wrong, so that axis reports visible pixels.
 *
 * [nativeWidth] x [nativeHeight] is the largest visible area the car offers. It differs from the layout's
 * when the stream uses a lower resolution than the car's screen.
 */
class CarTouch internal constructor(
    val layout: VideoLayout,
    private val panelWidth: Int,
    private val panelHeight: Int,
    nativeWidth: Int = layout.visible.width,
    nativeHeight: Int = layout.visible.height,
) {
    private val visible = layout.visible
    private var sourceWidth: Int
    private var sourceHeight: Int

    init {
        val width = maxOf(nativeWidth, visible.width)
        val height = maxOf(nativeHeight, visible.height)
        val reportsPixels = panelWidth > width && panelHeight > height &&
            sameShape(panelWidth, panelHeight, width, height)
        sourceWidth = if (reportsPixels) width else if (panelWidth > 0) panelWidth else visible.width
        sourceHeight = if (reportsPixels) height else if (panelHeight > 0) panelHeight else visible.height
    }

    /** The point in the whole video frame. A touch past the edge stays on the visible area's edge. */
    fun toFrame(x: Int, y: Int): TouchMapper.Point {
        if (sourceWidth == panelWidth && x > panelWidth) sourceWidth = visible.width
        if (sourceHeight == panelHeight && y > panelHeight) sourceHeight = visible.height
        return TouchMapper.Point(
            along(x, sourceWidth, visible.left, visible.width),
            along(y, sourceHeight, visible.top, visible.height),
        )
    }

    /**
     * The point on a screen of [screenWidth] x [screenHeight] that is shown as large as fits, centred in
     * [VideoLayout.content], which is how [ScreenCapture] shows the phone. Returns null for a touch beside
     * the screen; with [clamp] it stays at the nearest edge, for a drag that began on the screen.
     */
    fun toScreen(x: Int, y: Int, screenWidth: Int, screenHeight: Int, clamp: Boolean = false): TouchMapper.Point? {
        val point = toFrame(x, y)
        val content = layout.content
        return TouchMapper(content.width, content.height, screenWidth, screenHeight)
            .map(point.x - content.left, point.y - content.top, clamp)
    }

    private fun along(value: Int, source: Int, start: Int, length: Int): Float =
        (start + value.toDouble() * length / source).toFloat()
            .coerceIn(start.toFloat(), Math.nextDown((start + length).toFloat()))

    private fun sameShape(width: Int, height: Int, otherWidth: Int, otherHeight: Int): Boolean {
        val shape = otherWidth.toDouble() / otherHeight
        return abs(width.toDouble() / height - shape) <= 0.01 * shape
    }
}
