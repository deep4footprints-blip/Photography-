package com.deep.photography

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/** Saving into Pictures/Lumen, listing our photos, and small per-photo metadata (tilt at capture, mode). */
object Store {
    const val ALBUM = "Pictures/Lumen"
    const val ORIGINALS = "Pictures/Lumen/Originals"

    fun newName(tag: String): String =
        "LUMEN_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date()) + "_" + tag

    fun contentValues(name: String, folder: String = ALBUM): ContentValues = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, "$name.jpg")
        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        put(MediaStore.Images.Media.RELATIVE_PATH, folder)
        put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
    }

    fun saveJpeg(ctx: Context, bytes: ByteArray, name: String, folder: String = ALBUM): Uri? {
        val r = ctx.contentResolver
        val cv = contentValues(name, folder).apply { put(MediaStore.Images.Media.IS_PENDING, 1) }
        val uri = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: return null
        return try {
            r.openOutputStream(uri)?.use { it.write(bytes) }
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            r.update(uri, done, null, null)
            uri
        } catch (e: Exception) {
            r.delete(uri, null, null)
            null
        }
    }

    fun list(ctx: Context): List<Uri> {
        val out = ArrayList<Uri>()
        val base = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        ctx.contentResolver.query(
            base,
            arrayOf(MediaStore.Images.Media._ID),
            "${MediaStore.Images.Media.RELATIVE_PATH} = ? OR ${MediaStore.Images.Media.RELATIVE_PATH} = ?",
            arrayOf("$ALBUM/", ALBUM),
            "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media._ID} DESC"
        )?.use { c ->
            val idx = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            while (c.moveToNext()) out += ContentUris.withAppendedId(base, c.getLong(idx))
        }
        return out
    }

    fun delete(ctx: Context, uri: Uri): Boolean =
        runCatching { ctx.contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("meta", Context.MODE_PRIVATE)

    /** Remembers which untouched camera original a developed photo came from. */
    fun linkOriginal(ctx: Context, developed: Uri, original: Uri) {
        ctx.getSharedPreferences("orig", Context.MODE_PRIVATE).edit().putString(developed.toString(), original.toString()).apply()
    }

    fun originalOf(ctx: Context, developed: Uri): Uri? =
        ctx.getSharedPreferences("orig", Context.MODE_PRIVATE).getString(developed.toString(), null)?.let { Uri.parse(it) }

    fun putMeta(ctx: Context, uri: Uri, roll: Float, mode: String) {
        prefs(ctx).edit().putString(uri.toString(), "$roll|$mode").apply()
    }

    /** Horizon tilt (degrees, phone rotated clockwise = positive) recorded when the photo was taken. */
    fun roll(ctx: Context, uri: Uri): Float =
        prefs(ctx).getString(uri.toString(), null)?.substringBefore('|')?.toFloatOrNull() ?: 0f

    fun modeOf(ctx: Context, uri: Uri): String =
        prefs(ctx).getString(uri.toString(), null)?.substringAfter('|', "") ?: ""

    /** Decodes upright (EXIF-applied) and no larger than [maxEdge] on the long side. */
    fun loadBitmap(ctx: Context, uri: Uri, maxEdge: Int): Bitmap? = try {
        val r = ctx.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        r.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val edge = max(bounds.outWidth, bounds.outHeight)
        if (edge <= 0) {
            null
        } else {
            var sample = 1
            while (edge / (sample * 2) >= maxEdge) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val raw = r.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            val rotation = r.openInputStream(uri)?.use { ExifInterface(it).rotationDegrees } ?: 0
            raw?.let { b ->
                val e = max(b.width, b.height)
                val s = if (e > maxEdge) maxEdge.toFloat() / e else 1f
                if (s == 1f && rotation == 0) {
                    b
                } else {
                    val m = Matrix().apply {
                        postScale(s, s)
                        postRotate(rotation.toFloat())
                    }
                    val out = Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
                    if (out !== b) b.recycle()
                    out
                }
            }
        }
    } catch (e: Exception) {
        null
    }

    fun megapixels(w: Int, h: Int): String = String.format(Locale.US, "%.1f MP", w * h / 1_000_000.0)

    fun pct(v: Float): String = "${(v * 100).roundToInt()}%"
}
