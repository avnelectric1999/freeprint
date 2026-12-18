package crescentric.freeprint.otg

/**
 * Low-level Canon CAPT USB session. This first layer verifies the CAPT interface and command
 * framing; page/job commands are added by the CAPT print runner.
 *
 * All methods block on USB I/O. Use only from a worker thread and always close the session.
 */
class CaptSession(fd: Int) : AutoCloseable {
    private var handle: Long = nativeOpen(fd)

    val isOpen: Boolean get() = handle != 0L && nativeIsOpen(handle)
    val error: String get() = nativeError(handle)

    /** Sends CAPT_IDENT (0xA1A1); returns the raw six-byte-or-longer CAPT response, or null on error. */
    fun identify(): ByteArray? = if (isOpen) nativeIdentify(handle) else null

    override fun close() {
        if (handle != 0L) nativeClose(handle)
        handle = 0L
    }

    private external fun nativeOpen(fd: Int): Long
    private external fun nativeIsOpen(handle: Long): Boolean
    private external fun nativeError(handle: Long): String
    private external fun nativeIdentify(handle: Long): ByteArray?
    private external fun nativeClose(handle: Long)

    companion object {
        init { System.loadLibrary("freeprint_native") }
    }
}
