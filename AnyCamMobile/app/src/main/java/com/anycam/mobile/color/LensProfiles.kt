package com.anycam.mobile.color

/**
 * AnyCam Studio lens-profile lookup.  Maps DNG metadata (make + focal length)
 * to sensible default values for the Studio ISP stages — lens shadow
 * correction, barrel distortion and local-HDR strength.
 *
 * This is the lightweight alternative to parsing full DNG OpcodeList2 lens
 * profiles (Adobe-private, hundreds of code paths).  For real calibration we
 * still recommend one-shot shot-charting; these values are merely a good
 * starting point so Studio ISP has a visible effect out of the box.
 */
object LensProfiles {

    data class Profile(
        val studioLscAmount: Float,
        val studioK1Distortion: Float,
        val studioLocalHdr: Float,
    )

    /** Guess Studio ISP parameters from available EXIF. */
    fun lookup(
        make: String?,
        lensModel: String?,
        focalLength35mm: Float?,
    ): Profile {
        val f = focalLength35mm ?: 50f
        val m = (lensModel ?: make ?: "").lowercase()

        // ---- 按焦距分档 ----
        val byFocal = when {
            f <= 16f  -> Profile(0.16f,  0.0045f, 0.6f)   // 极广 12-16mm
            f <= 24f  -> Profile(0.14f,  0.0030f, 0.65f)  // 超广 20-24mm
            f <= 35f  -> Profile(0.10f,  0.0015f, 0.7f)   // 广角 28-35mm
            f <= 50f  -> Profile(0.06f,  0.0002f, 0.75f)  // 标准 40-55mm
            f <= 85f  -> Profile(0.03f,  0.0000f, 0.8f)   // 中长 70-100mm
            f <= 200f -> Profile(0.00f,  0.0000f, 0.85f)  // 长焦 135-200mm
            else      -> Profile(0.00f,  0.0000f, 0.9f)   // 超远摄
        }

        // ---- 特定镜头型号覆盖 ----
        if (m.contains("summilux") || m.contains("24mm f/1.4")) {
            return byFocal.copy(studioK1Distortion = 0.0050f)  // Leica 24/1.4 桶形明显
        }
        if (m.contains("panopticon") || m.contains("7artisans")) {
            return byFocal.copy(studioK1Distortion = byFocal.studioK1Distortion * 1.4f)
        }

        return byFocal
    }
}
