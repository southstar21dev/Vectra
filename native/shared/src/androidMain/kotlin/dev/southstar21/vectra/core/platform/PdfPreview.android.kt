package dev.southstar21.vectra.core.platform

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** PdfRenderer reads from a file, so the bytes go to the app's cache for a moment. */
internal actual suspend fun renderPdfFirstPage(pdf: ByteArray, widthPx: Int): ImageBitmap? = withContext(Dispatchers.IO) {
    val file = runCatching { File.createTempFile("syllabus", ".pdf").apply { writeBytes(pdf) } }.getOrNull() ?: return@withContext null
    try {
        runCatching {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                PdfRenderer(fd).use { renderer ->
                    renderer.openPage(0).use { page ->
                        val height = (widthPx.toLong() * page.height / page.width.coerceAtLeast(1)).toInt().coerceIn(1, widthPx * 3)
                        val bitmap = Bitmap.createBitmap(widthPx, height, Bitmap.Config.ARGB_8888)
                        bitmap.eraseColor(Color.WHITE)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bitmap.asImageBitmap()
                    }
                }
            }
        }.getOrNull()
    } finally {
        file.delete()
    }
}
