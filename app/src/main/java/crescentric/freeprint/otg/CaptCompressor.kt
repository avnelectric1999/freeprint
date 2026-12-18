package crescentric.freeprint.otg

/** Native HiSCOA band compressor, using the GPL-3.0 implementation from captdriver-lbp6000. */
internal object CaptCompressor {
    init { System.loadLibrary("freeprint_native") }

    /**
     * @param pixels one-bit source rows, 1=black, MSB is the leftmost pixel
     * @param lineSize bytes per row expected by the LBP6000 CAPT engine
     * @param rows number of complete rows in this band
     * @param last true only for the final band of the page
     */
    external fun nativeCompress(pixels: ByteArray, lineSize: Int, rows: Int, last: Boolean): ByteArray?
}
