package dev.openmotion.console

import org.tensorflow.lite.Delegate
import org.tensorflow.lite.TensorFlowLite
import java.io.Closeable

/**
 * TensorFlow Lite's fast CPU path with a real thread count. The interpreter sets this path up by itself, but
 * ignores its thread setting and stays on one core (see `cpu_delegate.c`). Close it after its interpreter.
 */
class CpuDelegate private constructor(private var handle: Long) : Delegate, Closeable {
    override fun getNativeHandle(): Long = handle

    override fun close() {
        if (handle != 0L) destroyNative(handle)
        handle = 0L
    }

    companion object {
        private val available: Boolean by lazy {
            runCatching {
                TensorFlowLite.init()
                System.loadLibrary("openmotion")
            }.onFailure { AppLog.w("CPU tracking is limited to one thread", it) }.isSuccess
        }

        /** Null where the native library cannot provide it; the interpreter's own setup still works then. */
        fun create(threads: Int): CpuDelegate? {
            if (!available) return null
            val handle = createNative(threads)
            if (handle == 0L) AppLog.w("CPU delegate missing from this TensorFlow Lite; tracking on one thread")
            return if (handle == 0L) null else CpuDelegate(handle)
        }

        @JvmStatic private external fun createNative(threads: Int): Long
        @JvmStatic private external fun destroyNative(handle: Long)
    }
}
