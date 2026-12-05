package com.anycam.mobile.capture

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import com.anycam.mobile.color.LookPreset
import com.anycam.mobile.color.RowSink
import com.anycam.mobile.raw.DngMetadata
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Output format for exporting the rendered image. */
enum class ExportFormat(
    val label: String,
    val mime: String,
    val ext: String,
    val lossless: Boolean,
) {
    JPEG("JPEG", "image/jpeg", "jpg", false),
    UHDR_JPEG("Ultra HDR JPEG", "image/jpeg", "jpg", false),
    PNG16("PNG 16bit", "image/png", "png", true),
    HLG_PNG16("HLG PNG 16bit", "image/png", "png", true),
    TIFF16("TIFF 16bit", "image/tiff", "tif", true),
}

/** User-selectable export settings. */
data class ExportOptions(
    val format: ExportFormat = ExportFormat.JPEG,
    /** Max output dimension in pixels; 0 = native full resolution. */
    val maxDim: Int = 0,
    val jpegQuality: Int = 95,
)

/**
 * Saves rendered images to the gallery (MediaStore).
 * Supports 8-bit JPEG and 16-bit lossless PNG / TIFF.
 */
object CaptureSaver {

    /** Saves an 8-bit JPEG, copying a whitelist of EXIF metadata from the source DNG. */
    fun saveJpeg(
        context: Context,
        styledBitmap: Bitmap,
        quality: Int,
        sourceMetadata: DngMetadata?,
        preset: LookPreset,
        strength: Float,
        suffix: String = "",
    ): Uri {
        val name = fileName(suffix, ExportFormat.JPEG, preset.name)
        val tempJpeg = File(context.cacheDir, "export_${System.currentTimeMillis()}.jpg")
        try {
            tempJpeg.outputStream().use { out ->
                check(styledBitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), out)) {
                    "JPEG encoding failed"
                }
            }

            runCatching {
                val exif = ExifInterface(tempJpeg.absolutePath)
                sourceMetadata?.let { meta ->
                    meta.make?.let { exif.setAttribute(ExifInterface.TAG_MAKE, it) }
                    meta.model?.let { exif.setAttribute(ExifInterface.TAG_MODEL, it) }
                }
                exif.setAttribute(ExifInterface.TAG_SOFTWARE, "AnyCam Mobile")
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                exif.setAttribute(
                    ExifInterface.TAG_USER_COMMENT,
                    "AnyCam look=${preset.name}; strength=${(strength * 100).toInt()}%",
                )
                exif.setAttribute(
                    ExifInterface.TAG_DATETIME,
                    SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date()),
                )
                exif.saveAttributes()
            }

            val uri = insertEntry(context, name, ExportFormat.JPEG.mime)
            try {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    tempJpeg.inputStream().use { it.copyTo(out) }
                } ?: throw IllegalStateException("Cannot open output stream for $uri")
            } catch (t: Throwable) {
                runCatching { context.contentResolver.delete(uri, null, null) }
                throw t
            }
            finalizeEntry(context, uri)
            return uri
        } finally {
            runCatching { tempJpeg.delete() }
        }
    }

    /** Saves an SDR base JPEG and its gain map as one ISO 21496-1 Ultra HDR file. */
    fun saveUltraHdr(
        context: Context,
        sdrBitmap: Bitmap,
        gainMapBitmap: Bitmap,
        quality: Int,
        sourceMetadata: DngMetadata?,
        preset: LookPreset,
        strength: Float,
        suffix: String = "",
    ): Uri {
        val stamp = System.currentTimeMillis()
        val tempPrimary = File(context.cacheDir, "export_uhdr_${stamp}_primary.jpg")
        val tempGainMap = File(context.cacheDir, "export_uhdr_${stamp}_gain.jpg")
        try {
            tempPrimary.outputStream().use { out ->
                sdrBitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), out)
            }
            tempGainMap.outputStream().use { out ->
                gainMapBitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
            }
            runCatching {
                val exif = ExifInterface(tempPrimary.absolutePath)
                sourceMetadata?.make?.let { exif.setAttribute(ExifInterface.TAG_MAKE, it) }
                sourceMetadata?.model?.let { exif.setAttribute(ExifInterface.TAG_MODEL, it) }
                exif.setAttribute(ExifInterface.TAG_SOFTWARE, "AnyCam Mobile")
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                exif.setAttribute(
                    ExifInterface.TAG_USER_COMMENT,
                    "AnyCam look=${preset.name}; strength=${(strength * 100).toInt()}%; Ultra HDR",
                )
                exif.saveAttributes()
            }
            val encoded = UltraHdrJpeg.encodeJpegs(tempPrimary.readBytes(), tempGainMap.readBytes())
            val uri = insertEntry(context, fileName(suffix, ExportFormat.UHDR_JPEG, preset.name), ExportFormat.UHDR_JPEG.mime)
            try {
                context.contentResolver.openOutputStream(uri)?.use { it.write(encoded) }
                    ?: throw IllegalStateException("Cannot open output stream for $uri")
            } catch (t: Throwable) {
                runCatching { context.contentResolver.delete(uri, null, null) }
                throw t
            }
            finalizeEntry(context, uri)
            return uri
        } finally {
            runCatching { tempPrimary.delete() }
            runCatching { tempGainMap.delete() }
        }
    }

    /**
     * Saves 16-bit-per-channel lossless output. [render] streams display-space RGB16
     * rows straight into the encoder, so no extra full-size buffer is allocated.
     */
    fun saveLossless16(
        context: Context,
        width: Int,
        height: Int,
        format: ExportFormat,
        sourceMetadata: DngMetadata?,
        preset: LookPreset,
        strength: Float,
        suffix: String = "",
        render: (RowSink) -> Unit,
    ): Uri {
        require(format.lossless) { "Not a lossless 16-bit format: $format" }
        val name = fileName(suffix, format, preset.name)
        val uri = insertEntry(context, name, format.mime)
        val os = context.contentResolver.openOutputStream(uri)
            ?: throw IllegalStateException("Cannot open output stream for $uri")
        try {
            val writer: Lossless16.Writer = when (format) {
                ExportFormat.PNG16 -> Lossless16.Png16Writer(os, width, height)
                ExportFormat.HLG_PNG16 -> Lossless16.Png16Writer(os, width, height, 12, 18)
                ExportFormat.TIFF16 -> Lossless16.Tiff16Writer(os, width, height)
                else -> throw IllegalArgumentException("Unsupported format: $format")
            }
            render(RowSink { _, row -> writer.writeRow(row) })
            writer.finish()
            os.close()
            finalizeEntry(context, uri)
        } catch (t: Throwable) {
            runCatching { os.close() }
            runCatching { context.contentResolver.delete(uri, null, null) }
            throw t
        }
        return uri
    }

    private fun fileName(suffix: String, format: ExportFormat, lookName: String): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        // Include the applied style in the visible filename, e.g.
        // AnyCam_20261205_163000_OPPO_X9U.jpg. Whitespace and filesystem-reserved
        // characters are collapsed to "_" so the name stays portable.
        val safeLook = lookName
            .replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_")
            .trim('_')
            .take(40)
        val lookPart = if (safeLook.isNotEmpty()) "_$safeLook" else ""
        return "AnyCam_${stamp}${lookPart}${suffix}.${format.ext}"
    }

    private fun insertEntry(context: Context, name: String, mime: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/AnyCam")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val resolver = context.contentResolver
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        return resolver.insert(collection, values)
            ?: throw IllegalStateException("Cannot create MediaStore entry")
    }

    private fun finalizeEntry(context: Context, uri: Uri) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            context.contentResolver.update(uri, values, null, null)
        }
    }
}
