package com.anycam.mobile.raw

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream

private const val TAG = "AnyCam/RawDecoder"

/**
 * Wraps the native dcraw-based RAW/DNG decoder.
 *
 * Usage:
 *   RawDecoder(context).use { decoder ->
 *       val cachedFile = decoder.importSaf(uri)
 *       val rawImage = decoder.decode(cachedFile, halfSize = true, maxDim = 2048, quality = 1)
 *       // ... process rawImage ...
 *   }
 */
class RawDecoder(private val context: Context) : Closeable {

    companion object {
        init {
            System.loadLibrary("anycam_raw")
        }
    }

    private val workDir: File = File(context.cacheDir, "raw_work").apply { mkdirs() }

    /**
     * Copies a SAF URI to a local cache file. dcraw requires a real seekable path.
     * Returns the cached file. Caller should delete it when done.
     */
    fun importSaf(uri: Uri): File {
        val rawExts = setOf("dng","cr2","cr3","nef","arw","raf","orf","rw2","pef","srw","x3f","raw","rwl","iiq")
        val mime = context.contentResolver.getType(uri).orEmpty()
        val guessed = when {
            rawExts.any { mime.contains(it) } -> "dng"
            mime.contains("jpeg") || mime.contains("jpg") -> "jpg"
            mime.contains("png") -> "png"
            mime.contains("webp") -> "webp"
            mime.contains("heic") || mime.contains("heif") -> "heic"
            mime.contains("bmp") -> "bmp"
            else -> "dng"
        }
        val outFile = File(workDir, "input_${System.currentTimeMillis()}.$guessed")
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(outFile).use { output ->
                input.copyTo(output, bufferSize = 256 * 1024)
            }
        } ?: throw IllegalStateException("Cannot open URI: $uri")
        Log.i(TAG, "Imported SAF URI ($mime) to ${outFile.absolutePath} (${outFile.length()} bytes)")
        return outFile
    }

    /**
     * Decodes a DNG/RAW file via dcraw.
     *
     * @param file      local file path (must be seekable, e.g. from importSaf)
     * @param halfSize  if true, demosaic at half resolution (4x faster, 4x less memory)
     * @param maxDim    downsample output so max(width, height) <= maxDim; 0 = no downsample
     * @param quality   0=Bilinear(fastest),1=AHD(default DCRAWBEST),4=DCB(best,slow)
     * @return RawImage with linear RGB16 data, or throws on failure
     */
    fun decode(
        file: File,
        halfSize: Boolean = true,
        maxDim: Int = 2048,
        quality: Int = 4,
        lscAmount: Float = 0f,
        rawDenoise: Float = 0f,
        k1Distortion: Float = 0f,
    ): RawImage {
        if (!file.exists()) throw IllegalArgumentException("File not found: ${file.absolutePath}")
        val result = nativeDecode(
            file.absolutePath, workDir.absolutePath,
            halfSize, maxDim, quality, lscAmount, rawDenoise, k1Distortion,
        )
        if (result == null) {
            throw RuntimeException("dcraw failed to decode ${file.name}")
        }
        Log.i(TAG, "Decoded ${file.name}: ${result.width}x${result.height}, " +
                "rgb16 size=${result.linearRgb.size}")
        return result
    }

    override fun close() {
        // Native side currently has no persistent handle; nothing to release.
        // Future: if we cache decoded state, release it here.
    }

    private external fun nativeDecode(
        inputPath: String,
        workDir: String,
        halfSize: Boolean,
        maxDim: Int,
        quality: Int,
        lscAmount: Float,
        rawDenoise: Float,
        k1Distortion: Float,
    ): RawImage?
}
