package com.bubblereader.comic

import java.io.File
import java.util.Locale

object ComicPageSourceFactory {
    fun open(file: File, format: String, cacheDir: File? = null): ComicPageSource {
        val detectedByBytes = ComicFormatDetector.detectFromFile(file)
        val resolvedFormat = detectedByBytes ?: format.uppercase(Locale.ROOT)
        return when (resolvedFormat) {
            ComicFormatDetector.FORMAT_PDF -> PdfPageSource(file)
            ComicFormatDetector.FORMAT_CBR -> CbrPageSource(file, cacheDir)
            ComicFormatDetector.FORMAT_CBZ -> CbzPageSource(file)
            else -> when (file.extension.lowercase(Locale.ROOT)) {
                "pdf" -> PdfPageSource(file)
                "cbr", "rar" -> CbrPageSource(file, cacheDir)
                else -> CbzPageSource(file)
            }
        }
    }
}
