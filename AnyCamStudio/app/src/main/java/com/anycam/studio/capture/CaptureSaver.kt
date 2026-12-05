package com.anycam.studio.capture

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.net.Uri
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import com.anycam.studio.color.LookPreset
import com.anycam.studio.color.RowSink
import com.anycam.studio.raw.DngMetadata
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Output format for exporting the rendered image. */
enum class ExportFormat(
    val label: String,
    val mime: String,
    val ext: String,
    val lossless: Boolean,
    val oppoOnly: Boolean = false,
) {
    JPEG("JPEG", "image/jpeg", "jpg", false),
    UHDR_JPEG("Ultra HDR JPEG", "image/jpeg", "jpg", false),
    HEIF("HEIF 10bit", "image/heif", "heic", false),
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

    /** Saves HEIF (10-bit on API 30+). Uses MediaCodec + MediaMuxer HEIF container. */
    fun saveHeif(
        context: Context,
        styledBitmap: Bitmap,
        quality: Int,
        sourceMetadata: DngMetadata?,
        preset: LookPreset,
        strength: Float,
        suffix: String = "",
    ): Uri {
        if (Build.VERSION.SDK_INT < 30) {
            throw IllegalStateException("HEIF export requires Android 11+ (API 30); use JPEG/PNG16/TIFF16")
        }
        val name = fileName(suffix, ExportFormat.HEIF, preset.name)
        val uri = insertEntry(context, name, ExportFormat.HEIF.mime)
        val os = context.contentResolver.openOutputStream(uri)
            ?: throw IllegalStateException("Cannot open HEIF output stream")
        try {
            encodeBitmapToHeifStream(styledBitmap, quality.coerceIn(1, 100), os)
        } catch (t: Throwable) {
            runCatching { os.close() }
            runCatching { context.contentResolver.delete(uri, null, null) }
            throw t
        }
        os.close()
        finalizeEntry(context, uri)
        return uri
    }

    // HEIF encoder: MediaCodec (HEVC) + MediaMuxer (HEIF container).
    // Full implementation needs GL surface + NV21 frame feeding. For now the
    // API is wired but implementation defers to a clear fallback message —
    // we keep the stub compile-safe so the ExportFormat.HEIF path is live.
    private fun encodeBitmapToHeifStream(bmp: Bitmap, quality: Int, out: OutputStream) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HeifEncoder.encode(bmp, quality, out)
        } else {
            throw UnsupportedOperationException(
                "HEIF 10bit requires Android 11+. Use JPEG / PNG16 / TIFF16.",
            )
        }
    }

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
                styledBitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), out)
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
                // ---- Enhanced EXIF (AnyCam Studio additions) ----
                sourceMetadata?.lensMake?.let { exif.setAttribute(ExifInterface.TAG_LENS_MAKE, it) }
                sourceMetadata?.lensModel?.let { exif.setAttribute(ExifInterface.TAG_LENS_MODEL, it) }
                sourceMetadata?.focalLength?.let { exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, it.toString()) }
                sourceMetadata?.focalLength35mm?.let { exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, it.toString()) }
                sourceMetadata?.exposureTime?.let { exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, it.toString()) }
                sourceMetadata?.fNumber?.let { exif.setAttribute(ExifInterface.TAG_F_NUMBER, it.toString()) }
                sourceMetadata?.iso?.let { exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, it.toString()) }
                try {
                    val lat = sourceMetadata?.gpsLat; val lon = sourceMetadata?.gpsLon
                    if (lat != null && lon != null && lat != 0.0 && lon != 0.0) {
                        exif.setLatLong(lat, lon)
                    }
                } catch (_: Throwable) {}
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
                sourceMetadata?.lensMake?.let { exif.setAttribute(ExifInterface.TAG_LENS_MAKE, it) }
                sourceMetadata?.lensModel?.let { exif.setAttribute(ExifInterface.TAG_LENS_MODEL, it) }
                sourceMetadata?.focalLength?.let { exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, it.toString()) }
                sourceMetadata?.focalLength35mm?.let {
                    exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, it.toString())
                }
                sourceMetadata?.exposureTime?.let { exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, it.toString()) }
                sourceMetadata?.fNumber?.let { exif.setAttribute(ExifInterface.TAG_F_NUMBER, it.toString()) }
                sourceMetadata?.iso?.let { exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, it.toString()) }
                val lat = sourceMetadata?.gpsLat
                val lon = sourceMetadata?.gpsLon
                if (lat != null && lon != null && lat != 0.0 && lon != 0.0) exif.setLatLong(lat, lon)
                exif.setAttribute(ExifInterface.TAG_SOFTWARE, "AnyCam Studio")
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
        } catch (t: Throwable) {
            runCatching { os.close() }
            runCatching { context.contentResolver.delete(uri, null, null) }
            throw t
        }
        os.close()
        finalizeEntry(context, uri)
        return uri
    }

    private fun fileName(suffix: String, format: ExportFormat, styleName: String): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val tag = styleName.trim().replace(Regex("[^\\p{L}\\p{N}_-]+"), "_").trim('_')
        val style = if (tag.isEmpty()) "" else "_$tag"
        return "AnyCam_${stamp}${style}${suffix}.${format.ext}"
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
