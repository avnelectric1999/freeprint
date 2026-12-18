package crescentric.freeprint.otg

/**
 * Low-level Canon CAPT USB session.
 *
 * CAPT commands are framed as command(LE16), totalLength(LE16), payload. Commands that expect
 * a response must use [sendReceive]; streaming data commands use [send] and do not read a reply.
 * All methods block on USB I/O. Use only from a worker thread and always close the session.
 */
class CaptSession(fd: Int) : AutoCloseable {
    private var handle: Long = nativeOpen(fd)

    val isOpen: Boolean get() = handle != 0L && nativeIsOpen(handle)
    val error: String get() = nativeError(handle)

    /** CAPT_IDENT (0xA1A1), returning the raw framed response or null on transport/protocol error. */
    fun identify(): ByteArray? = sendReceive(CMD_IDENT)

    /** Sends a command which has no immediate reply, e.g. CAPT_PRINT_DATA. */
    fun send(command: Int, payload: ByteArray = byteArrayOf()): Boolean =
        isOpen && nativeSend(handle, command, payload)

    /** Sends a command and reads its matching CAPT response. */
    fun sendReceive(command: Int, payload: ByteArray = byteArrayOf()): ByteArray? =
        if (isOpen) nativeSendReceive(handle, command, payload) else null

    override fun close() {
        if (handle != 0L) nativeClose(handle)
        handle = 0L
    }

    private external fun nativeOpen(fd: Int): Long
    private external fun nativeIsOpen(handle: Long): Boolean
    private external fun nativeError(handle: Long): String
    private external fun nativeSend(handle: Long, command: Int, payload: ByteArray): Boolean
    private external fun nativeSendReceive(handle: Long, command: Int, payload: ByteArray): ByteArray?
    private external fun nativeIdentify(handle: Long): ByteArray?
    private external fun nativeClose(handle: Long)

    companion object {
        const val CMD_IDENT = 0xA1A1
        const val CMD_CHECK_STATUS = 0xE0A0
        const val CMD_CHECK_XSTATUS = 0xA0A8
        const val CMD_PRINT_DATA = 0xC0A0
        const val CMD_PRINT_DATA_END = 0xC0A4

        init { System.loadLibrary("freeprint_native") }
    }
}
