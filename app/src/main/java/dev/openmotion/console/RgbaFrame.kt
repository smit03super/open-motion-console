package dev.openmotion.console

import java.nio.ByteBuffer

/** Upright RGBA pixels of one camera frame. [buffer] is only valid during the frame callback. */
class RgbaFrame(val buffer: ByteBuffer, val width: Int, val height: Int, val rowStride: Int) {
    /** Average brightness (0..255) from a sparse grid of green values. */
    fun meanGreen(): Float {
        var sum = 0
        for (row in 0 until GRID) {
            val line = (height * (2 * row + 1) / (2 * GRID)) * rowStride
            for (col in 0 until GRID) sum += buffer.get(line + (width * (2 * col + 1) / (2 * GRID)) * 4 + 1).toInt() and 255
        }
        return sum.toFloat() / (GRID * GRID)
    }

    private companion object {
        const val GRID = 24
    }
}
