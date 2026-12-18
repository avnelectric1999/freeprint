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

    private var jobId: Int = -1

    /**
     * Executes the documented LBP6000 job prologue: IDENT, START_0, JOB_BEGIN, GPIO init,
     * LBP6000_SETUP_0 and initial JOB_SETUP. Must run on a worker thread.
     */
    fun beginJob(): String? {
        if (!isOpen) return error
        if (sendReceive(CaptProtocol.IDENT) == null) return "CAPT_IDENT failed: $error"
        Thread.sleep(1000)
        if (sendReceive(CaptProtocol.CHECK_STATUS) == null) return "Could not read printer status: $error"
        if (sendReceive(CaptProtocol.START_0) == null) return "CAPT_START_0 failed: $error"
        val begin = sendReceive(CaptProtocol.JOB_BEGIN, CaptProtocol.jobBeginPayload())
            ?: return "CAPT_JOB_BEGIN failed: $error"
        if (begin.size < 8) return "CAPT_JOB_BEGIN returned a short response."
        jobId = CaptProtocol.u16(begin, 6)

        if (sendReceive(CaptProtocol.GPIO, CaptProtocol.gpioInitPayload()) == null)
            return "CAPT GPIO initialization failed: $error"
        waitReady()?.let { return it }

        if (sendReceive(CaptProtocol.LBP6000_SETUP_0, CaptProtocol.lbp6000SetupPayload()) == null)
            return "Canon LBP6000 setup command failed: $error"
        waitReady()?.let { return it }

        if (sendReceive(CaptProtocol.JOB_SETUP, CaptProtocol.jobSetupPayload(1, jobId, 0)) == null)
            return "Initial CAPT job setup failed: $error"
        return waitReady()
    }

    /** Polls the CAPT status response until the printer is no longer busy, with a bounded wait. */
    fun waitReady(timeoutSeconds: Int = 90): String? {
        val deadline = System.nanoTime() + timeoutSeconds * 1_000_000_000L
        while (System.nanoTime() < deadline) {
            val status = CaptProtocol.parseStatus(sendReceive(CaptProtocol.CHECK_STATUS))
                ?: return "Could not decode Canon CAPT printer status: $error"
            if (status.noPaper) return "The Canon printer reports that paper is missing."
            if (!status.busy) return null
            Thread.sleep(1000)
        }
        return "Timed out waiting for the Canon printer to become ready."
    }

    /** Ends the CAPT job after all submitted pages have completed. */
    fun endJob(): String? {
        if (jobId < 0) return "No CAPT print job is active."
        val deadline = System.nanoTime() + 180_000_000_000L
        var completed = -1
        while (System.nanoTime() < deadline) {
            val status = CaptProtocol.parseStatus(sendReceive(CaptProtocol.CHECK_STATUS))
                ?: return "Could not read final Canon printer status: $error"
            if (status.pageCompleted == status.pageDecoding) {
                completed = status.pageCompleted
                break
            }
            Thread.sleep(1000)
        }
        if (completed < 0) return "Timed out waiting for the printer to finish the job."
        if (sendReceive(CaptProtocol.JOB_SETUP, CaptProtocol.jobSetupPayload(4, jobId, completed)) == null)
            return "Could not send final CAPT job notification: $error"
        val jobBytes = byteArrayOf(jobId.toByte(), (jobId ushr 8).toByte())
        if (sendReceive(CaptProtocol.JOB_END, jobBytes) == null) return "CAPT_JOB_END failed: $error"
        jobId = -1
        return null
    }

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
