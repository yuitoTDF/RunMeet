package dev.runmeet

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import javax.imageio.ImageIO

internal fun decodeAvatar(encoded: String): ImageBitmap? = runCatching {
    if (encoded.length !in 1..12000) return null
    ImageIO.createImageInputStream(Base64.getDecoder().decode(encoded).inputStream()).use { stream ->
        val reader = ImageIO.getImageReaders(stream).next()
        try {
            reader.input = stream
            require(reader.formatName.equals("jpeg", true))
            require(reader.getWidth(0) in 1..128 && reader.getHeight(0) in 1..128)
            reader.read(0).toComposeImageBitmap()
        } finally { reader.dispose() }
    }
}.getOrNull()

internal fun avatarThumbnail(file: File): String {
    val source = ImageIO.createImageInputStream(file).use { stream ->
        val reader = ImageIO.getImageReaders(stream).next()
        try {
            reader.input = stream
            val width = reader.getWidth(0); val height = reader.getHeight(0)
            val side = minOf(width, height)
            val sample = (side / 256).coerceAtLeast(1)
            val param = reader.defaultReadParam.apply {
                sourceRegion = java.awt.Rectangle((width - side) / 2, (height - side) / 2, side, side)
                setSourceSubsampling(sample, sample, 0, 0)
            }
            reader.read(0, param)
        } finally { reader.dispose() }
    }
    // The Windows Preferences store accepts at most 8192 characters per value.
    for (size in listOf(96, 80, 64)) {
        val thumb = BufferedImage(size, size, BufferedImage.TYPE_INT_RGB)
        val g = thumb.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.drawImage(source, 0, 0, size, size, null)
        } finally { g.dispose() }
        val buffer = ByteArrayOutputStream()
        ImageIO.write(thumb, "jpg", buffer)
        val encoded = Base64.getEncoder().encodeToString(buffer.toByteArray())
        if (encoded.length <= 8192) return encoded
    }
    error("无法压缩头像，请选择其他图片")
}
