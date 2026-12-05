package com.anycam.mobile.dcp

import java.io.File

/**
 * Shared test fixtures: path to the bundled X9U Adobe Standard DCP and ground-truth values
 * computed from the upstream Python reference (`anycam/core`) on the same file. The tests compare
 * the Kotlin port against these values, so a regression in the matrix / HSM / CCT math fails loud.
 */
internal object Ref {
    /** Gradle unit tests run with the module root (`app/`) as the working directory. */
    val ASSET = File("src/main/assets/oppo/x9u_wide_adobe_standard.dcp")

    val D65 = floatArrayOf(0.95047f, 1.0f, 1.08883f)

    /** forwardMatrix1 (tag 50964), SRATIONAL 9, as stored in the DCP. */
    val FM1 = floatArrayOf(
        0.3719f, 0.4895f, 0.1029f,
        0.147f, 0.8262f, 0.0268f,
        0.0574f, 0.001f, 0.7668f,
    )

    /** colorMatrix1 (tag 50721), SRATIONAL 9, as stored in the DCP. */
    val CM1 = floatArrayOf(
        1.184f, -0.7038f, 0.0517f,
        -0.2398f, 1.0588f, 0.2089f,
        0.005f, 0.0983f, 0.6139f,
    )

    /** `to_scene_params(XYZ_D65)` first matrix (cam -> ProPhoto D50), from the Python reference. */
    val M_TO_PP = doubleArrayOf(
        1.128848264063708, 0.3838323773045387, 0.24432531359005172,
        0.17717504907871628, 0.9270463769400952, 0.0012655964710014001,
        0.23008156341084024, 0.006301426303607567, 1.397090716985135,
    )

    /** `from_scene_params(XYZ_D65)` first matrix (ProPhoto D50 -> cam), from the Python reference. */
    val M_FROM_PP = doubleArrayOf(
        0.9846878343716301, -0.40653010847207477, -0.17183541335710822,
        -0.18797112841499267, 1.1563055394084614, 0.031825197995548164,
        -0.16131667575409428, 0.06173450853350389, 0.7439285107109069,
    )

    fun loadProfileOrNull(): DcpProfile? =
        if (ASSET.exists()) DcpProfile.readDcp(ASSET.readBytes()) else null

    fun maxAbsDiff(a: FloatArray, b: FloatArray): Float {
        var m = 0f
        for (i in a.indices) m = maxOf(m, kotlin.math.abs(a[i] - b[i]))
        return m
    }

    fun maxAbsDiff(a: DoubleArray, b: FloatArray): Double {
        var m = 0.0
        for (i in a.indices) m = maxOf(m, kotlin.math.abs(a[i] - b[i].toDouble()))
        return m
    }

    fun maxAbsDiff(a: DoubleArray, b: DoubleArray): Double {
        var m = 0.0
        for (i in a.indices) m = maxOf(m, kotlin.math.abs(a[i] - b[i]))
        return m
    }
}
