package com.anycam.mobile.color

/**
 * A fully-modeled camera "look" inspired by AnyCam's imaging pipelines.
 *
 * The pipeline is: white-balance gains -> 3x3 color matrix (sensor color science)
 * -> saturation -> contrast/brightness (linear, HW-accelerated via ColorMatrix)
 * -> per-channel tone curves (non-linear character) -> film grain.
 *
 * Parameters are approximations that reproduce the *character* described for each
 * camera (e.g. Leica M9's cool/cyan AWB and rich red/blue, Classic Chrome's
 * lifted shadows + rolled highlights). They are not the proprietary DCP data.
 */
data class LookPreset(
    val id: String,
    val name: String,
    val category: String,
    val description: String = "",
    /** White balance temperature shift in [-1,1]: negative = cool/blue, positive = warm. */
    val temperature: Float = 0f,
    /** Green-magenta tint in [-1,1]: positive = green, negative = magenta. */
    val tint: Float = 0f,
    /** 3x3 color matrix, row-major (9 floats), or null for identity. */
    val matrix: FloatArray? = null,
    /** Saturation multiplier (1 = neutral). */
    val saturation: Float = 1f,
    /** Contrast multiplier around mid-gray (1 = neutral). */
    val contrast: Float = 1f,
    /** Brightness offset in [-1,1]. */
    val brightness: Float = 0f,
    /** Per-channel 256-entry tone curve, or null for identity. */
    val curveR: IntArray? = null,
    val curveG: IntArray? = null,
    val curveB: IntArray? = null,
    /** Film grain amount 0..1. */
    val grain: Float = 0f,
    /** OPPO Master LMT family: x9u / x8u / x7u; null uses the generic look pipeline. */
    val oppoLook: String? = null,
    /** Hasselblad X2D HNCS look id; null leaves the generic/OPPO pipeline in charge. */
    val x2dLook: String? = null,
    /** FotuFilm stock id backed by a real generated LUT; null for non-film looks. */
    val filmId: String? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LookPreset) return false
        return id == other.id
    }

    override fun hashCode(): Int = id.hashCode()
}
