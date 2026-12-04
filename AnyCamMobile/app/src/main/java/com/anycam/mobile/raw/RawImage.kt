package com.anycam.mobile.raw

/**
 * Result of decoding a RAW/DNG file via dcraw.
 *
 * @property width      image width in pixels
 * @property height     image height in pixels
 * @property linearRgb  interleaved RGB16 data (RGB RGB RGB ...).
 *                      Each short should be treated as **unsigned 16-bit** via `and 0xFFFF`.
 *                      Values are in linear camera RGB (no gamma, no color-space mapping).
 */
data class RawImage(
    val width: Int,
    val height: Int,
    val linearRgb: ShortArray,
    /** Camera maker reported by the decoder (available for non-DNG formats too). */
    val make: String? = null,
    /** Camera model reported by the decoder. */
    val model: String? = null,
    /**
     * LibRaw's own camera -> linear sRGB matrix (row-major, rows = sRGB channels,
     * columns = camera channels), or null when the decoder could not derive one.
     * This already encodes the file's DNG ColorMatrix/ForwardMatrix choice and
     * white-balance handling, so it is the most reliable source-space mapping.
     */
    val rgbCam: FloatArray? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RawImage) return false
        return width == other.width && height == other.height && linearRgb.contentEquals(other.linearRgb)
    }

    override fun hashCode(): Int = (width * 31 + height) * 31 + linearRgb.contentHashCode()
}
