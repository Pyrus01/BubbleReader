package com.bubblereader.comic

import java.io.File
import java.io.FileInputStream
import java.util.Locale

object ComicFormatDetector {
    const val FORMAT_CBZ = "CBZ"
    const val FORMAT_CBR = "CBR"
    const val FORMAT_PDF = "PDF"

    fun detectFromMetadata(fileName: String, mimeType: String): String? {
        val lowerName = fileName.lowercase(Locale.ROOT)
        val lowerMime = mimeType.lowercase(Locale.ROOT)
        return when {
            lowerName.endsWith(".pdf") || lowerMime == "application/pdf" -> FORMAT_PDF
            lowerName.endsWith(".cbr") ||
                lowerName.endsWith(".rar") ||
                lowerMime == "application/vnd.comicbook-rar" ||
                lowerMime == "application/x-cbr" ||
                lowerMime == "application/x-rar-compressed" ||
                lowerMime == "application/vnd.rar" ||
                lowerMime == "application/rar" -> FORMAT_CBR
            lowerName.endsWith(".cbz") ||
                lowerName.endsWith(".zip") ||
                lowerMime == "application/vnd.comicbook+zip" ||
                lowerMime == "application/x-cbz" ||
                lowerMime == "application/zip" -> FORMAT_CBZ
            else -> null
        }
    }

    fun detectFromMagicBytes(header: ByteArray): String? {
        if (header.size >= 4 &&
            header[0] == 0x25.toByte() &&
            header[1] == 0x50.toByte() &&
            header[2] == 0x44.toByte() &&
            header[3] == 0x46.toByte()
        ) {
            return FORMAT_PDF
        }
        if (header.size >= 7 &&
            header[0] == 0x52.toByte() &&
            header[1] == 0x61.toByte() &&
            header[2] == 0x72.toByte() &&
            header[3] == 0x21.toByte() &&
            header[4] == 0x1A.toByte() &&
            header[5] == 0x07.toByte() &&
            (header[6] == 0x00.toByte() || header[6] == 0x01.toByte())
        ) {
            return FORMAT_CBR
        }
        if (header.size >= 4 &&
            header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            ((header[2] == 0x03.toByte() && header[3] == 0x04.toByte()) ||
                (header[2] == 0x05.toByte() && header[3] == 0x06.toByte()) ||
                (header[2] == 0x07.toByte() && header[3] == 0x08.toByte()))
        ) {
            return FORMAT_CBZ
        }
        return null
    }

    fun detectFromFile(file: File): String? {
        if (!file.exists() || !file.isFile || file.length() < 4) {
            return null
        }
        return runCatching {
            FileInputStream(file).use { fis ->
                val header = ByteArray(8)
                val read = fis.read(header)
                if (read >= 4) {
                    detectFromMagicBytes(header.copyOf(read))
                } else {
                    null
                }
            }
        }.getOrNull()
    }
}
