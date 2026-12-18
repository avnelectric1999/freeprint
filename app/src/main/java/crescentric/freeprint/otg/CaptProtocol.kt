package crescentric.freeprint.otg

import java.util.Calendar

/**
 * CAPT command IDs and the response layout used by Canon LBP6000/LBP6018.
 *
 * The wire framing and state fields are adapted from muxoc/captdriver-lbp6000 (GPL-3.0).
 */
internal object CaptProtocol {
    const val NOP = 0xA0A0
    const val CHECK_JOB_STATUS = 0xA0A1
    const val CHECK_XSTATUS = 0xA0A8
    const val IDENT = 0xA1A1
    const val JOB_BEGIN = 0xA2A0
    const val START_0 = 0xA3A2
    const val PRINT_DATA = 0xC0A0
    const val PRINT_DATA_END = 0xC0A4
    const val SET_PARM_PAGE = 0xD0A0
    const val SET_PARM_1 = 0xD0A1
    const val SET_PARM_2 = 0xD0A2
    const val SET_PARM_HISCOA = 0xD0A4
    const val SET_PARMS = 0xD0A9
    const val CHECK_STATUS = 0xE0A0
    const val START_2 = 0xE0A2
    const val START_1 = 0xE0A3
    const val START_3 = 0xE0A4
    const val UPLOAD_2 = 0xE0A5
    const val FIRE = 0xE0A7
    const val JOB_END = 0xE0A9
    const val LBP6000_SETUP_0 = 0xE0BA
    const val JOB_SETUP = 0xE1A1
    const val GPIO = 0xE1A2

    private const val REPLY_HEADER_SIZE = 6

    data class Status(
        val flags0: Int,
        val flags1: Int,
        val flags2: Int,
        val flags3: Int,
        val flags4: Int,
        val pageDecoding: Int,
        val pagePrinting: Int,
        val pageOut: Int,
        val pageCompleted: Int,
        val pageReceived: Int,
    ) {
        val busy get() = flags0 and (1 shl 7) != 0
        val bufferFull get() = flags0 and (1 shl 2) != 0
        val noPaper get() = (flags0 and (1 shl 1) != 0) || (flags1 and (1 shl 14) != 0)
        val uninitialised get() = (flags0 and (1 shl 5) != 0) || (flags0 and (1 shl 4) != 0)
        val printing get() = (flags1 and (1 shl 2) != 0) || (flags1 and (1 shl 7) != 0)
    }

    /** CAPT response contains a 4-byte command/length header followed by command-specific data. */
    fun parseStatus(reply: ByteArray?): Status? {
        if (reply == null || reply.size < 44 || u16(reply, 0) != CHECK_STATUS) return null
        fun word(payloadOffset: Int) = u16(reply, REPLY_HEADER_SIZE + payloadOffset)
        return Status(
            flags0 = word(0),
            flags1 = word(8),
            flags2 = word(10),
            flags3 = word(12),
            flags4 = word(24),
            pageDecoding = word(14),
            pagePrinting = word(16),
            pageOut = word(18),
            pageCompleted = word(20),
            pageReceived = word(34),
        )
    }

    fun jobBeginPayload() = byteArrayOf(
        0x00, 0x00, 0x1e, 0x00, 0x00, 0x00, 0x00, 0x00
    )

    fun lbp6000SetupPayload() = byteArrayOf(0x01, 0x00)

    fun gpioInitPayload() = byteArrayOf(
        0x13, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
    )

    /** Builds the 72-byte JOB_SETUP payload used for job-start/page-state notifications. */
    fun jobSetupPayload(flag: Int, jobId: Int, page: Int): ByteArray {
        val c = Calendar.getInstance()
        val out = ByteArray(72)
        put16(out, 4, page)
        out[16] = flag.toByte()
        out[17] = 1
        put16(out, 18, jobId)
        out[20] = 0xc4.toByte()
        out[21] = 0xff.toByte()
        out[22] = 0x88.toByte()
        out[23] = 0xff.toByte()
        val year = c.get(Calendar.YEAR) - 1900
        put16(out, 24, year)
        out[26] = c.get(Calendar.MONTH).toByte()
        out[27] = c.get(Calendar.DAY_OF_MONTH).toByte()
        out[28] = c.get(Calendar.HOUR_OF_DAY).toByte()
        out[29] = c.get(Calendar.MINUTE).toByte()
        out[30] = c.get(Calendar.SECOND).toByte()
        out[31] = 1
        return out
    }

    /** Wraps nested CAPT subcommands inside the SET_PARMS command body. */
    fun multiCommand(vararg commands: Pair<Int, ByteArray>): ByteArray {
        val body = java.io.ByteArrayOutputStream()
        for ((id, payload) in commands) {
            val length = payload.size + 4
            body.write(id and 0xff)
            body.write((id ushr 8) and 0xff)
            body.write(length and 0xff)
            body.write((length ushr 8) and 0xff)
            body.write(payload)
        }
        return body.toByteArray()
    }

    fun hiscoaParameters(): ByteArray = byteArrayOf(
        1, 4, 1, 1, 0, 0xf9.toByte(), 0, 0
    )

    fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

    fun put16(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = value.toByte()
        bytes[offset + 1] = (value ushr 8).toByte()
    }
}
