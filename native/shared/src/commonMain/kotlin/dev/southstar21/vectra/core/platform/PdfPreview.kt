package dev.southstar21.vectra.core.platform

import androidx.compose.ui.graphics.ImageBitmap

/** The first page of [pdf], drawn [widthPx] wide on white, or null when it can't be drawn. Runs off the main thread. */
internal expect suspend fun renderPdfFirstPage(pdf: ByteArray, widthPx: Int): ImageBitmap?
