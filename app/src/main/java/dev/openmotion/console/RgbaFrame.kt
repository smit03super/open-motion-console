package dev.openmotion.console

import java.nio.ByteBuffer

/** Upright RGBA pixels of one camera frame. [buffer] is only valid during the frame callback. */
class RgbaFrame(val buffer: ByteBuffer, val width: Int, val height: Int, val rowStride: Int)
