package auto.phone.sdk

/** Maps head-unit coordinates to content scaled to fit inside a framed viewport. */
class TouchMapper(
    private val surfaceWidth: Int,
    private val surfaceHeight: Int,
    private val contentWidth: Int,
    private val contentHeight: Int,
) {
    init {
        require(surfaceWidth > 0 && surfaceHeight > 0 && contentWidth > 0 && contentHeight > 0)
    }

    private val scale = minOf(surfaceWidth.toDouble() / contentWidth, surfaceHeight.toDouble() / contentHeight)
    private val left = (surfaceWidth - contentWidth * scale) / 2
    private val top = (surfaceHeight - contentHeight * scale) / 2

    data class Point(val x: Float, val y: Float)

    /** Returns null for touches in the letterbox. With clamp, keeps an active drag at the nearest edge. */
    fun map(x: Float, y: Float, clamp: Boolean = false): Point? {
        if (!x.isFinite() || !y.isFinite()) return null
        val contentX = (x - left) / scale
        val contentY = (y - top) / scale
        if (!clamp && (contentX < 0 || contentY < 0 || contentX >= contentWidth || contentY >= contentHeight)) return null
        return Point(
            contentX.toFloat().coerceIn(0f, Math.nextDown(contentWidth.toFloat())),
            contentY.toFloat().coerceIn(0f, Math.nextDown(contentHeight.toFloat())),
        )
    }
}
