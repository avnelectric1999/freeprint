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

    // Keep the last raw CHECK_XSTATUS response details so a malformed/short reply
    // can be diagnosed on the phone without guessing at the printer protocol.
    private var lastStatusDiagnostic: String = "No status request has been made."

    private fun readStatus(): CaptProtocol.Status? {
        val reply = sendReceive(CaptProtocol.CHECK_XSTATUS)
        val parsed = CaptProtocol.parseStatus(reply)
        lastStatusDiagnostic = when {
            reply == null -> "No CAPT status reply; USB/native error: ${error.ifBlank { "no detail from USB layer" }}"
            reply.size < 4 -> "CAPT status reply is only ${reply.size} bytes; raw=${reply.toHex(48)}"
            CaptProtocol.u16(reply, 0) != CaptProtocol.CHECK_STATUS ->
                "Unexpected reply command 0x${CaptProtocol.u16(reply, 0).toString(16).padStart(4, '0')}; " +
                    "length=${reply.size}; raw=${reply.toHex(48)}"
            reply.size < 44 ->
                "Short CHECK_XSTATUS reply: ${reply.size} bytes, expected at least 44; raw=${reply.toHex(48)}"
            parsed == null -> "CHECK_XSTATUS could not be decoded; length=${reply.size}; raw=${reply.toHex(48)}"
            else -> ""
        }
        return parsed
    }

    private fun statusFailure(context: String): String =
        if (lastStatusDiagnostic.isBlank()) context else "$context: $lastStatusDiagnostic"

    private fun ByteArray.toHex(maxBytes: Int): String =
        take(maxBytes).joinToString(" ") { "%02X".format(it.toInt() and 0xff) } +
            if (size > maxBytes) " ..." else ""

    /**
     * Executes the documented LBP6000 job prologue: IDENT, START_0, JOB_BEGIN, GPIO init,
     * LBP6000_SETUP_0 and initial JOB_SETUP. Must run on a worker thread.
     */
    fun beginJob(): String? {
        if (!isOpen) return error
        if (sendReceive(CaptProtocol.IDENT) == null) return "CAPT_IDENT failed: $error"
        Thread.sleep(1000)
        if (sendReceive(CaptProtocol.CHECK_XSTATUS) == null) return "Could not read printer status: $error"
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
            val status = readStatus()
                ?: return statusFailure("Could not decode Canon CAPT printer status")
            if (status.noPaper) return "The Canon printer reports that paper is missing."
            if (!status.busy) return null
            Thread.sleep(1000)
        }
        return "Timed out waiting for the Canon printer to become ready."
    }

    private var sentCommands = 0
    private var currentPageBaseline = -1

    /** Configures the selected paper using the driver's SET_PARMS/HISCOA command sequence. */
    fun beginPage(paper: crescentric.freeprint.otg.print.Paper): String? {
        val pageParams = CaptProtocol.pageParameters(paper)
            ?: return "This paper size is not yet enabled for the Canon LBP6000 driver."
        var status = readStatus()
            ?: return statusFailure("Could not read printer status before page setup")
        currentPageBaseline = status.pageDecoding
        if (status.uninitialised) {
            if (sendReceive(CaptProtocol.START_1) == null) return "CAPT_START_1 failed: $error"
            if (sendReceive(CaptProtocol.START_2) == null) return "CAPT_START_2 failed: $error"
            if (sendReceive(CaptProtocol.START_3) == null) return "CAPT_START_3 failed: $error"
            waitReady()?.let { return it }
            if (sendReceive(CaptProtocol.UPLOAD_2, CaptProtocol.uploadInitPayload()) == null)
                return "CAPT_UPLOAD_2 failed: $error"
            waitReady()?.let { return it }
        }

        val deadline = System.nanoTime() + 90_000_000_000L
        while (status.bufferFull && System.nanoTime() < deadline) {
            Thread.sleep(1000)
            status = readStatus()
                ?: return statusFailure("Could not read printer buffer status")
        }
        if (status.bufferFull) return "Timed out waiting for the printer's CAPT buffer."

        val payload = CaptProtocol.multiCommand(
            CaptProtocol.SET_PARM_PAGE to pageParams,
            CaptProtocol.SET_PARM_HISCOA to CaptProtocol.hiscoaParameters(),
            CaptProtocol.SET_PARM_1 to byteArrayOf(),
            CaptProtocol.SET_PARM_2 to byteArrayOf(),
        )
        return if (send(CaptProtocol.SET_PARMS, payload)) {
            sentCommands = 0
            null
        } else "Could not send CAPT page parameters: $error"
    }

    /** Sends one compressed HiSCOA band using the LBP6000 driver's 0xFF00-byte command chunks. */
    fun sendBand(compressed: ByteArray): String? {
        var offset = 0
        while (offset < compressed.size) {
            val count = minOf(0xff00, compressed.size - offset)
            val chunk = compressed.copyOfRange(offset, offset + count)
            if (!send(CaptProtocol.PRINT_DATA, chunk)) return "CAPT_PRINT_DATA failed: $error"
            offset += count
            sentCommands++
            if (sentCommands % 16 == 0) waitReady()?.let { return it }
        }
        return null
    }

    /** Sends PRINT_DATA_END, notifies the engine, fires the page, then waits for paper output. */
    fun finishPage(): String? {
        if (!send(CaptProtocol.PRINT_DATA_END)) return "CAPT_PRINT_DATA_END failed: $error"
        var status: CaptProtocol.Status? = null
        var deadline = System.nanoTime() + 180_000_000_000L
        while (System.nanoTime() < deadline) {
            status = readStatus()
                ?: return statusFailure("Could not read CAPT page-received status")
            if (status.pageDecoding > currentPageBaseline && status.pageReceived == status.pageDecoding) break
            Thread.sleep(1000)
        }
        if (status == null || status.pageDecoding <= currentPageBaseline || status.pageReceived != status.pageDecoding)
            return "Timed out waiting for the printer to receive the page."

        val page = status.pageDecoding
        if (sendReceive(CaptProtocol.JOB_SETUP, CaptProtocol.jobSetupPayload(2, jobId, page)) == null)
            return "CAPT page notification failed: $error"
        waitReady()?.let { return it }
        val pageBytes = byteArrayOf(page.toByte(), (page ushr 8).toByte())
        if (sendReceive(CaptProtocol.FIRE, pageBytes) == null) return "CAPT_FIRE failed: $error"
        waitReady()?.let { return it }
        if (sendReceive(CaptProtocol.JOB_SETUP, CaptProtocol.jobSetupPayload(6, jobId, page)) == null)
            return "CAPT print notification failed: $error"

        deadline = System.nanoTime() + 180_000_000_000L
        while (System.nanoTime() < deadline) {
            status = readStatus()
                ?: return statusFailure("Could not read final page status")
            if (status.pageDecoding > currentPageBaseline && status.pageOut == status.pageDecoding) return null
            if (status.noPaper && !status.printing) return "The printer ran out of paper before the page was output."
            Thread.sleep(1000)
        }
        return "Timed out waiting for the printed page to exit the printer."
    }

    /** Ends the CAPT job after all submitted pages have completed. */
    fun endJob(): String? {
        if (jobId < 0) return "No CAPT print job is active."
        val deadline = System.nanoTime() + 180_000_000_000L
        var completed = -1
        while (System.nanoTime() < deadline) {
            val status = readStatus()
                ?: return statusFailure("Could not read final Canon printer status")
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

    /** Best-effort CAPT cancellation sequence, matching the reference driver's cleanup path. */
    fun cancelJob(): String? {
        if (jobId < 0) return null
        val status = readStatus()
            ?: return statusFailure("Could not read printer status while cancelling")
        if (sendReceive(CaptProtocol.GPIO, ByteArray(12)) == null)
            return "Could not reset the printer GPIO during cancellation: $error"
        if (sendReceive(CaptProtocol.JOB_SETUP, CaptProtocol.jobSetupPayload(4, jobId, status.pageCompleted)) == null)
            return "Could not notify the printer that the job was cancelled: $error"
        val jobBytes = byteArrayOf(jobId.toByte(), (jobId ushr 8).toByte())
        if (sendReceive(CaptProtocol.JOB_END, jobBytes) == null)
            return "Could not close the cancelled CAPT job: $error"
        jobId = -1
        return null
    }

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
