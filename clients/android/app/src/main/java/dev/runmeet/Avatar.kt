package dev.runmeet

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.util.Base64
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.ByteArrayOutputStream

private const val MAX_EDGE = 128
private const val MAX_BASE64 = 12_000
private val jpeg = Regex("/9j/[A-Za-z0-9+/]*={0,2}")

// Validate dimensions before allocating pixels, including for saved / remote images.
internal fun decodeAvatar(raw: String): ImageBitmap? {
    if (raw.length > MAX_BASE64 || !jpeg.matches(raw)) return null
    val bytes = try { Base64.decode(raw, Base64.NO_WRAP) } catch (_: IllegalArgumentException) { return null }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outMimeType != "image/jpeg" || bounds.outWidth !in 1..MAX_EDGE || bounds.outHeight !in 1..MAX_EDGE) return null
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
}

internal fun readAvatar(resolver: ContentResolver, uri: Uri): String {
    // ImageDecoder honors EXIF rotation. Bound even panoramic inputs before center cropping.
    val photo = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val width = info.size.width
        val height = info.size.height
        val scale = minOf(1.0, MAX_EDGE.toDouble() / minOf(width, height), 1024.0 / maxOf(width, height))
        decoder.setTargetSize((width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1))
    }
    val side = minOf(photo.width, photo.height)
    val left = (photo.width - side) / 2
    val top = (photo.height - side) / 2
    val crop = Rect(left, top, left + side, top + side)
    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    for (edge in listOf(MAX_EDGE, 96, 64)) {
        val thumbnail = Bitmap.createBitmap(edge, edge, Bitmap.Config.ARGB_8888)
        Canvas(thumbnail).apply {
            drawColor(Color.WHITE)
            drawBitmap(photo, crop, Rect(0, 0, edge, edge), paint)
        }
        val out = ByteArrayOutputStream()
        if (thumbnail.compress(Bitmap.CompressFormat.JPEG, 82, out)) {
            val encoded = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            if (encoded.length <= MAX_BASE64) return encoded
        }
    }
    error("头像压缩失败")
}
