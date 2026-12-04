package dev.southstar21.vectra.core.platform

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import dev.southstar21.vectra.platform.toNSData
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image
import platform.CoreGraphics.CGSizeMake
import platform.PDFKit.PDFDocument
import platform.PDFKit.kPDFDisplayBoxMediaBox
import platform.UIKit.UIImagePNGRepresentation
import platform.posix.memcpy

@OptIn(ExperimentalForeignApi::class)
internal actual suspend fun renderPdfFirstPage(pdf: ByteArray, widthPx: Int): ImageBitmap? = withContext(Dispatchers.IO) {
    runCatching {
        val page = PDFDocument(data = pdf.toNSData()).pageAtIndex(0u) ?: return@runCatching null
        val (w, h) = page.boundsForBox(kPDFDisplayBoxMediaBox).useContents { size.width to size.height }
        if (w <= 0.0 || h <= 0.0) return@runCatching null
        // Points: the image comes back at the screen's scale, so widthPx / 3 points is sharp enough.
        val width = widthPx / 3.0
        val image = page.thumbnailOfSize(CGSizeMake(width, width * h / w), kPDFDisplayBoxMediaBox)
        val png = UIImagePNGRepresentation(image) ?: return@runCatching null
        val bytes = ByteArray(png.length.toInt())
        if (bytes.isNotEmpty()) bytes.usePinned { memcpy(it.addressOf(0), png.bytes, png.length) }
        Image.makeFromEncoded(bytes).toComposeImageBitmap()
    }.getOrNull()
}
