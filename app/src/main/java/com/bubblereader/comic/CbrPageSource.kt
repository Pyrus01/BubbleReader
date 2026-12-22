package com.bubblereader.comic

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import kotlin.math.max
import kotlin.math.roundToInt
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry

class CbrPageSource(
    private val archiveFile: File,
    cacheRootDir: File? = null,
) : ComicPageSource {
    private val comicCacheDir: File
    private val pageFiles: List<File>
    private val dimensionsCache = ConcurrentHashMap<Int, PageDimensions>()

    init {
        val baseCacheDir = cacheRootDir ?: archiveFile.parentFile ?: File(
            System.getProperty("java.io.tmpdir") ?: "/tmp",
        )
        comicCacheDir = cacheDirFor(baseCacheDir, archiveFile)
        pageFiles = ensureExtractedPages(archiveFile, comicCacheDir)
    }

    override val pageCount: Int
        get() = pageFiles.size

    override fun getPageEntryNames(): List<String> {
        val namesFile = File(comicCacheDir, ENTRY_NAMES_FILE)
        if (namesFile.exists()) {
            val cached = runCatching { namesFile.readLines(StandardCharsets.UTF_8) }.getOrNull()
            if (!cached.isNullOrEmpty() && cached.size == pageFiles.size) {
                return cached
            }
        }
        val scanned = scanArchiveMetadata(archiveFile, comicCacheDir)
        return scanned.entryNames
    }

    override fun readComicInfoXml(): String? {
        val infoFile = File(comicCacheDir, COMIC_INFO_FILE)
        if (infoFile.exists()) {
            return runCatching {
                if (infoFile.length() <= CbzPageSource.MAX_COMIC_INFO_BYTES) {
                    infoFile.readText(StandardCharsets.UTF_8)
                } else {
                    null
                }
            }.getOrNull()
        }
        val namesFile = File(comicCacheDir, ENTRY_NAMES_FILE)
        if (!namesFile.exists()) {
            val scanned = scanArchiveMetadata(archiveFile, comicCacheDir)
            return scanned.comicInfoXml
        }
        return null
    }

    override fun getPageDimensions(pageIndex: Int): PageDimensions? {
        if (pageIndex !in pageFiles.indices) return null
        dimensionsCache[pageIndex]?.let { return it }

        val pageFile = pageFiles[pageIndex]
        if (!pageFile.exists()) return null

        val opts = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeFile(pageFile.absolutePath, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        return PageDimensions(opts.outWidth, opts.outHeight).also {
            dimensionsCache[pageIndex] = it
        }
    }

    override fun decodePage(pageIndex: Int, maxDimension: Int): Bitmap? {
        if (pageIndex !in pageFiles.indices) return null
        val pageFile = pageFiles[pageIndex]
        if (!pageFile.exists()) return null
        val dims = getPageDimensions(pageIndex) ?: return null

        val sampleSize = CbzPageSource.computeInSampleSize(dims.width, dims.height, maxDimension)
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(pageFile.absolutePath, decodeOpts) ?: return null

        val maxSide = max(decoded.width, decoded.height)
        if (maxDimension <= 0 || maxSide <= maxDimension) {
            return decoded
        }
        val scale = maxDimension.toFloat() / maxSide.toFloat()
        val targetW = (decoded.width * scale).roundToInt().coerceAtLeast(1)
        val targetH = (decoded.height * scale).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
        if (scaled !== decoded) {
            decoded.recycle()
        }
        return scaled
    }

    override fun decodePageRegion(
        pageIndex: Int,
        srcTop: Int,
        srcBottom: Int,
        maxWidth: Int,
    ): Bitmap? {
        if (pageIndex !in pageFiles.indices) return null
        val pageFile = pageFiles[pageIndex]
        if (!pageFile.exists()) return null
        val dims = getPageDimensions(pageIndex) ?: return null

        val clampedTop = srcTop.coerceIn(0, (dims.height - 1).coerceAtLeast(0))
        val clampedBottom = srcBottom.coerceIn(clampedTop + 1, dims.height)
        val regionRect = Rect(0, clampedTop, dims.width, clampedBottom)
        val regionSample = CbzPageSource.computeWidthSampleSize(dims.width, maxWidth)

        val regionBitmap = runCatching {
            val decoder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                BitmapRegionDecoder.newInstance(pageFile.absolutePath)
            } else {
                @Suppress("DEPRECATION")
                BitmapRegionDecoder.newInstance(pageFile.absolutePath, false)
            }
            try {
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = regionSample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                decoder.decodeRegion(regionRect, opts)
            } finally {
                decoder.recycle()
            }
        }.getOrNull() ?: return super.decodePageRegion(pageIndex, srcTop, srcBottom, maxWidth)

        if (maxWidth <= 0 || regionBitmap.width <= maxWidth) {
            return regionBitmap
        }
        val scale = maxWidth.toFloat() / regionBitmap.width.toFloat()
        val targetH = (regionBitmap.height * scale).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(regionBitmap, maxWidth, targetH, true)
        if (scaled !== regionBitmap) {
            regionBitmap.recycle()
        }
        return scaled
    }

    override fun close() {
        dimensionsCache.clear()
    }

    companion object {
        const val CACHE_SUBDIR = "cbr_pages"
        private const val COMPLETE_MARKER = ".complete"
        private const val ENTRY_NAMES_FILE = ".entry_names"
        private const val COMIC_INFO_FILE = "comic_info.xml"
        private const val BLOCK_SIZE = 65536L
        private val extractionLocks = ConcurrentHashMap<String, Any>()

        private data class ArchiveMetadata(
            val entryNames: List<String>,
            val comicInfoXml: String?,
        )

        private fun lockFor(dir: File): Any {
            val canonicalKey = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
            return extractionLocks.computeIfAbsent(canonicalKey) { Any() }
        }

        fun cacheDirFor(cacheRootDir: File, archiveFile: File): File {
            val safeName = archiveFile.nameWithoutExtension
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .take(48)
                .ifBlank { "comic" }
            val key = "${safeName}_${archiveFile.length()}_${archiveFile.lastModified()}"
            return File(File(cacheRootDir, CACHE_SUBDIR), key)
        }

        fun clearCacheForFile(cacheRootDir: File, archiveFile: File) {
            val dir = cacheDirFor(cacheRootDir, archiveFile)
            synchronized(lockFor(dir)) {
                if (dir.exists()) {
                    dir.deleteRecursively()
                }
            }
        }

        internal fun ensureExtractedPages(archiveFile: File, targetDir: File): List<File> {
            return synchronized(lockFor(targetDir)) {
                val marker = File(targetDir, COMPLETE_MARKER)
                if (marker.exists() && targetDir.isDirectory) {
                    val existing = listExtractedPageFiles(targetDir)
                    if (existing.isNotEmpty()) {
                        return@synchronized existing
                    }
                }

                val parentDir = targetDir.parentFile ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp")
                parentDir.mkdirs()
                val stagingDir = File(parentDir, "${targetDir.name}.tmp_${UUID.randomUUID()}")
                if (!stagingDir.mkdirs() && !stagingDir.isDirectory) {
                    throw IOException("Unable to create CBR staging directory: ${stagingDir.absolutePath}")
                }

                try {
                    val extracted = try {
                        extractWithLibArchive(archiveFile, stagingDir)
                    } catch (libArchiveError: Throwable) {
                        stagingDir.listFiles()?.forEach { it.deleteRecursively() }
                        try {
                            extractWithFallback(archiveFile, stagingDir)
                        } catch (fallbackError: Throwable) {
                            val message = libArchiveError.message ?: fallbackError.message
                            throw IOException("Unable to open CBR archive ($message)", fallbackError)
                        }
                    }

                    if (extracted.isEmpty()) {
                        stagingDir.deleteRecursively()
                        return@synchronized emptyList()
                    }

                    val sortedEntries = extracted.sortedWith(compareBy(NaturalSortComparator) { it.first })
                    sortedEntries.forEachIndexed { index, (entryName, tempFile) ->
                        val ext = entryName.substringAfterLast('.', "img").lowercase(Locale.US)
                        val finalFile = File(stagingDir, String.format(Locale.US, "page_%05d.%s", index, ext))
                        if (!tempFile.renameTo(finalFile)) {
                            tempFile.copyTo(finalFile, overwrite = true)
                            tempFile.delete()
                        }
                    }

                    runCatching {
                        File(stagingDir, ENTRY_NAMES_FILE).writeText(
                            sortedEntries.joinToString("\n") { it.first.replace('\\', '/') },
                            StandardCharsets.UTF_8,
                        )
                    }

                    val stagingMarker = File(stagingDir, COMPLETE_MARKER)
                    stagingMarker.createNewFile()

                    if (targetDir.exists()) {
                        targetDir.deleteRecursively()
                    }
                    if (!stagingDir.renameTo(targetDir)) {
                        stagingMarker.delete()
                        stagingDir.copyRecursively(targetDir, overwrite = true)
                        File(targetDir, COMPLETE_MARKER).createNewFile()
                        stagingDir.deleteRecursively()
                    }

                    listExtractedPageFiles(targetDir)
                } catch (t: Throwable) {
                    stagingDir.deleteRecursively()
                    throw t
                }
            }
        }

        private fun scanArchiveMetadata(archiveFile: File, targetDir: File): ArchiveMetadata {
            return synchronized(lockFor(targetDir)) {
                val namesFile = File(targetDir, ENTRY_NAMES_FILE)
                val infoFile = File(targetDir, COMIC_INFO_FILE)
                if (namesFile.exists()) {
                    val names = runCatching { namesFile.readLines(StandardCharsets.UTF_8) }.getOrDefault(emptyList())
                    val xml = if (infoFile.exists() && infoFile.length() <= CbzPageSource.MAX_COMIC_INFO_BYTES) {
                        runCatching { infoFile.readText(StandardCharsets.UTF_8) }.getOrNull()
                    } else {
                        null
                    }
                    return@synchronized ArchiveMetadata(names, xml)
                }

                val metadata = runCatching { scanMetadataWithLibArchive(archiveFile) }
                    .recoverCatching { scanMetadataWithFallback(archiveFile) }
                    .getOrDefault(ArchiveMetadata(emptyList(), null))

                if (targetDir.isDirectory && metadata.entryNames.isNotEmpty()) {
                    runCatching {
                        namesFile.writeText(metadata.entryNames.joinToString("\n"), StandardCharsets.UTF_8)
                    }
                }
                if (targetDir.isDirectory && metadata.comicInfoXml != null) {
                    runCatching {
                        infoFile.writeText(metadata.comicInfoXml, StandardCharsets.UTF_8)
                    }
                }
                metadata
            }
        }

        private fun scanMetadataWithLibArchive(archiveFile: File): ArchiveMetadata {
            val archive = Archive.readNew()
            var opened = false
            val imageNames = mutableListOf<String>()
            var comicInfoXml: String? = null
            try {
                Archive.readSupportFilterAll(archive)
                Archive.readSupportFormatAll(archive)
                val pathBytes = archiveFile.absolutePath.toByteArray(StandardCharsets.UTF_8)
                Archive.readOpenFileName(archive, pathBytes, BLOCK_SIZE)
                opened = true
                while (true) {
                    val entry = Archive.readNextHeader(archive)
                    if (entry == 0L) break

                    val fileType = ArchiveEntry.filetype(entry)
                    val isDir = (fileType and 0xF000) == 0x4000
                    val entryName = (ArchiveEntry.pathnameUtf8(entry)
                        ?: ArchiveEntry.pathname(entry)?.toString(StandardCharsets.UTF_8)
                        ?: "").replace('\\', '/')

                    if (!isDir && CbzPageSource.isSupportedImageEntry(entryName)) {
                        imageNames.add(entryName)
                        Archive.readDataSkip(archive)
                    } else if (!isDir && comicInfoXml == null && CbzPageSource.isComicInfoEntry(entryName)) {
                        val tmpInfo = File.createTempFile("comic_info_", ".xml")
                        try {
                            ParcelFileDescriptor.open(
                                tmpInfo,
                                ParcelFileDescriptor.MODE_WRITE_ONLY or
                                    ParcelFileDescriptor.MODE_CREATE or
                                    ParcelFileDescriptor.MODE_TRUNCATE,
                            ).use { pfd ->
                                Archive.readDataIntoFd(archive, pfd.fd)
                            }
                            if (tmpInfo.length() in 1..CbzPageSource.MAX_COMIC_INFO_BYTES) {
                                comicInfoXml = tmpInfo.readText(StandardCharsets.UTF_8)
                            }
                        } finally {
                            tmpInfo.delete()
                        }
                    } else {
                        Archive.readDataSkip(archive)
                    }
                }
                return ArchiveMetadata(
                    entryNames = imageNames.sortedWith(NaturalSortComparator),
                    comicInfoXml = comicInfoXml,
                )
            } finally {
                if (opened) {
                    runCatching { Archive.readClose(archive) }
                }
                runCatching { Archive.readFree(archive) }
            }
        }

        private fun scanMetadataWithFallback(archiveFile: File): ArchiveMetadata {
            if (ComicFormatDetector.detectFromFile(archiveFile) == ComicFormatDetector.FORMAT_CBZ) {
                ZipFile(archiveFile).use { zip ->
                    val allEntries = zip.entries().asSequence().filter { !it.isDirectory }.toList()
                    val imageNames = allEntries
                        .map { it.name.replace('\\', '/') }
                        .filter { CbzPageSource.isSupportedImageEntry(it) }
                        .sortedWith(NaturalSortComparator)
                    val xml = allEntries
                        .firstOrNull { CbzPageSource.isComicInfoEntry(it.name) }
                        ?.let { entry ->
                            runCatching {
                                zip.getInputStream(entry).use { it.readBytes() }
                                    .takeIf { it.size <= CbzPageSource.MAX_COMIC_INFO_BYTES }
                                    ?.toString(StandardCharsets.UTF_8)
                            }.getOrNull()
                        }
                    return ArchiveMetadata(imageNames, xml)
                }
            }
            val imageNames = mutableListOf<String>()
            var comicInfoXml: String? = null
            com.github.junrar.Archive(archiveFile).use { rar ->
                while (true) {
                    val header = rar.nextFileHeader() ?: break
                    if (!header.isDirectory) {
                        val entryName = (header.fileName ?: "").replace('\\', '/')
                        if (CbzPageSource.isSupportedImageEntry(entryName)) {
                            imageNames.add(entryName)
                        } else if (comicInfoXml == null && CbzPageSource.isComicInfoEntry(entryName)) {
                            val tmpInfo = File.createTempFile("comic_info_", ".xml")
                            try {
                                FileOutputStream(tmpInfo).use { out -> rar.extractFile(header, out) }
                                if (tmpInfo.length() in 1..CbzPageSource.MAX_COMIC_INFO_BYTES) {
                                    comicInfoXml = tmpInfo.readText(StandardCharsets.UTF_8)
                                }
                            } finally {
                                tmpInfo.delete()
                            }
                        }
                    }
                }
            }
            return ArchiveMetadata(imageNames.sortedWith(NaturalSortComparator), comicInfoXml)
        }

        private fun listExtractedPageFiles(dir: File): List<File> {
            return dir.listFiles()
                ?.filter { it.isFile && it.name.startsWith("page_") }
                ?.sortedWith(compareBy(NaturalSortComparator) { it.name })
                ?: emptyList()
        }

        private fun extractWithLibArchive(archiveFile: File, targetDir: File): List<Pair<String, File>> {
            val archive = Archive.readNew()
            var opened = false
            val extracted = mutableListOf<Pair<String, File>>()
            var savedComicInfo = false
            try {
                Archive.readSupportFilterAll(archive)
                Archive.readSupportFormatAll(archive)
                val pathBytes = archiveFile.absolutePath.toByteArray(StandardCharsets.UTF_8)
                Archive.readOpenFileName(archive, pathBytes, BLOCK_SIZE)
                opened = true
                var tempIndex = 0
                while (true) {
                    val entry = Archive.readNextHeader(archive)
                    if (entry == 0L) break

                    val fileType = ArchiveEntry.filetype(entry)
                    val isDir = (fileType and 0xF000) == 0x4000
                    val entryName = ArchiveEntry.pathnameUtf8(entry)
                        ?: ArchiveEntry.pathname(entry)?.toString(StandardCharsets.UTF_8)
                        ?: ""

                    if (!isDir && CbzPageSource.isSupportedImageEntry(entryName)) {
                        val tmpOut = File(targetDir, "tmp_${tempIndex++}.bin")
                        ParcelFileDescriptor.open(
                            tmpOut,
                            ParcelFileDescriptor.MODE_WRITE_ONLY or
                                ParcelFileDescriptor.MODE_CREATE or
                                ParcelFileDescriptor.MODE_TRUNCATE,
                        ).use { pfd ->
                            Archive.readDataIntoFd(archive, pfd.fd)
                        }
                        if (tmpOut.length() > 0) {
                            extracted.add(entryName to tmpOut)
                        } else {
                            tmpOut.delete()
                        }
                    } else if (!isDir && !savedComicInfo && CbzPageSource.isComicInfoEntry(entryName)) {
                        val infoOut = File(targetDir, COMIC_INFO_FILE)
                        ParcelFileDescriptor.open(
                            infoOut,
                            ParcelFileDescriptor.MODE_WRITE_ONLY or
                                ParcelFileDescriptor.MODE_CREATE or
                                ParcelFileDescriptor.MODE_TRUNCATE,
                        ).use { pfd ->
                            Archive.readDataIntoFd(archive, pfd.fd)
                        }
                        if (infoOut.length() in 1..CbzPageSource.MAX_COMIC_INFO_BYTES) {
                            savedComicInfo = true
                        } else {
                            infoOut.delete()
                        }
                    } else {
                        Archive.readDataSkip(archive)
                    }
                }
                return extracted
            } finally {
                if (opened) {
                    runCatching { Archive.readClose(archive) }
                }
                runCatching { Archive.readFree(archive) }
            }
        }

        private fun extractWithFallback(archiveFile: File, targetDir: File): List<Pair<String, File>> {
            if (ComicFormatDetector.detectFromFile(archiveFile) == ComicFormatDetector.FORMAT_CBZ) {
                return extractWithZip(archiveFile, targetDir)
            }
            val extracted = mutableListOf<Pair<String, File>>()
            var savedComicInfo = false
            com.github.junrar.Archive(archiveFile).use { rar ->
                var tempIndex = 0
                while (true) {
                    val header = rar.nextFileHeader() ?: break
                    if (!header.isDirectory) {
                        val entryName = (header.fileName ?: "").replace('\\', '/')
                        if (CbzPageSource.isSupportedImageEntry(entryName)) {
                            val tmpOut = File(targetDir, "tmp_${tempIndex++}.bin")
                            FileOutputStream(tmpOut).use { out ->
                                rar.extractFile(header, out)
                            }
                            if (tmpOut.length() > 0) {
                                extracted.add(entryName to tmpOut)
                            } else {
                                tmpOut.delete()
                            }
                        } else if (!savedComicInfo && CbzPageSource.isComicInfoEntry(entryName)) {
                            val infoOut = File(targetDir, COMIC_INFO_FILE)
                            FileOutputStream(infoOut).use { out ->
                                rar.extractFile(header, out)
                            }
                            if (infoOut.length() in 1..CbzPageSource.MAX_COMIC_INFO_BYTES) {
                                savedComicInfo = true
                            } else {
                                infoOut.delete()
                            }
                        }
                    }
                }
            }
            return extracted
        }

        private fun extractWithZip(archiveFile: File, targetDir: File): List<Pair<String, File>> {
            val extracted = mutableListOf<Pair<String, File>>()
            var savedComicInfo = false
            ZipFile(archiveFile).use { zip ->
                var tempIndex = 0
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (!entry.isDirectory && CbzPageSource.isSupportedImageEntry(entry.name)) {
                        val tmpOut = File(targetDir, "tmp_${tempIndex++}.bin")
                        zip.getInputStream(entry).use { input ->
                            FileOutputStream(tmpOut).use { output ->
                                input.copyTo(output, bufferSize = 32768)
                            }
                        }
                        if (tmpOut.length() > 0) {
                            extracted.add(entry.name to tmpOut)
                        } else {
                            tmpOut.delete()
                        }
                    } else if (!entry.isDirectory && !savedComicInfo && CbzPageSource.isComicInfoEntry(entry.name)) {
                        val infoOut = File(targetDir, COMIC_INFO_FILE)
                        zip.getInputStream(entry).use { input ->
                            FileOutputStream(infoOut).use { output ->
                                input.copyTo(output, bufferSize = 32768)
                            }
                        }
                        if (infoOut.length() in 1..CbzPageSource.MAX_COMIC_INFO_BYTES) {
                            savedComicInfo = true
                        } else {
                            infoOut.delete()
                        }
                    }
                }
            }
            return extracted
        }
    }
}
