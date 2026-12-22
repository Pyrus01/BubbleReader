package com.bubblereader.detection

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import android.util.Xml
import com.bubblereader.comic.ComicPageSource
import com.bubblereader.data.db.ChapterEntity
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.StringReader
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import org.xmlpull.v1.XmlPullParser

object ChapterDetector {
    private const val TAG = "ChapterDetector"
    private const val MIN_PAGES_FOR_AUTO_CHAPTERS = 12
    private const val MIN_CHAPTER_SPAN = 6
    private const val MIN_OCR_CHAPTER_SPAN = 8
    private const val MAX_CHAPTERS = 120
    private const val OCR_MAX_DIMENSION = 800

    private val EXPLICIT_CHAPTER_REGEX = Regex(
        """\b(chapter|ch\.?|issue|part|act|book)\s*#?\s*(\d{1,3}|[ivxlc]{1,5}|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val SPECIAL_SECTION_REGEX = Regex(
        """^\s*(prologue|epilogue|interlude|prelude|afterword|extras?|cover gallery)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val END_OF_ISSUE_REGEX = Regex(
        """\b(to be continued|next issue|next:|continued in|end of part|end of chapter|end of book)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val RECAP_REGEX = Regex(
        """\b(previously|the story so far|story so far|recap)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CREDIT_MARKERS = listOf(
        "written by",
        "writer",
        "script",
        "pencils",
        "penciller",
        "art by",
        "artist",
        "inks",
        "inker",
        "colors",
        "colorist",
        "letters",
        "letterer",
        "cover art",
        "cover by",
        "assistant editor",
        "senior editor",
        "editor",
        "story by",
        "created by",
        "color art",
    )
    private val COVER_PUBLISHER_REGEX = Regex(
        """\b(marvel|marvel now|dc comics|image comics|dark horse|vertigo|idw|boom!|direct edition|rated\s+t\+?|comics code|\$\d\.\d{2})\b""",
        RegexOption.IGNORE_CASE,
    )
    private val COVER_ISSUE_NUM_REGEX = Regex("""(?<!\w)#\s*(\d{1,4})\b""")
    private val NUMBER_TOKEN_REGEX = Regex("""\d+""")

    private data class CandidateSignal(
        val pageIndex: Int,
        var score: Float = 0f,
        var isCover: Boolean = false,
        var isRecapOrCredits: Boolean = false,
        var isExplicitMarker: Boolean = false,
        var title: String? = null,
    )

    suspend fun detect(
        pageSource: ComicPageSource,
        comicTitle: String,
        bubbleCountsByPage: Map<Int, Int>,
        onProgress: ((scanned: Int, total: Int) -> Unit)? = null,
    ): List<DetectedChapter> {
        val totalPages = pageSource.pageCount
        if (totalPages < MIN_PAGES_FOR_AUTO_CHAPTERS) {
            onProgress?.invoke(totalPages, totalPages)
            return emptyList()
        }

        // Tier 1A: ComicInfo.xml bookmarks / FrontCover markers
        val xml = runCatching { pageSource.readComicInfoXml() }.getOrNull()
        if (!xml.isNullOrBlank()) {
            val fromXml = detectFromComicInfoXml(xml, totalPages)
            if (fromXml.size >= 2) {
                Log.i(TAG, "Detected ${fromXml.size} chapters from ComicInfo.xml for '$comicTitle'")
                onProgress?.invoke(totalPages, totalPages)
                return fromXml
            }
        }

        // Tier 1B: Archive subfolder or filename prefix structure
        val entryNames = runCatching { pageSource.getPageEntryNames() }.getOrDefault(emptyList())
        if (entryNames.size == totalPages) {
            val fromPaths = detectFromEntryNames(entryNames, totalPages)
            if (fromPaths.size >= 2) {
                Log.i(TAG, "Detected ${fromPaths.size} chapters from archive entry names for '$comicTitle'")
                onProgress?.invoke(totalPages, totalPages)
                return fromPaths
            }
        }

        // Tier 2: On-device ML Kit OCR + visual/bubble-density heuristics
        val fromOcr = detectWithOcrAndVisuals(
            pageSource = pageSource,
            comicTitle = comicTitle,
            totalPages = totalPages,
            bubbleCountsByPage = bubbleCountsByPage,
            onProgress = onProgress,
        )
        if (fromOcr.size >= 2) {
            Log.i(TAG, "Detected ${fromOcr.size} chapters via OCR/visual scan for '$comicTitle'")
            return fromOcr
        }

        return emptyList()
    }

    internal fun detectFromComicInfoXml(xml: String, totalPages: Int): List<DetectedChapter> {
        val bookmarkStarts = mutableListOf<Pair<Int, String>>()
        val frontCoverStarts = mutableListOf<Pair<Int, String>>()

        runCatching {
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(StringReader(xml))
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name.equals("Page", ignoreCase = true)) {
                    val imgAttr = parser.getAttributeValue(null, "Image")
                    val pageIdx = imgAttr?.toIntOrNull()
                    if (pageIdx != null && pageIdx in 0 until totalPages) {
                        val bookmark = parser.getAttributeValue(null, "Bookmark")?.trim().orEmpty()
                        val type = parser.getAttributeValue(null, "Type")?.trim().orEmpty()
                        if (bookmark.isNotBlank()) {
                            bookmarkStarts.add(pageIdx to cleanChapterTitle(bookmark))
                        } else if (type.equals("FrontCover", ignoreCase = true)) {
                            frontCoverStarts.add(pageIdx to "")
                        }
                    }
                }
                event = parser.next()
            }
        }

        val chosen = when {
            bookmarkStarts.size >= 2 -> bookmarkStarts
            frontCoverStarts.size >= 2 -> frontCoverStarts
            else -> return emptyList()
        }

        val deduped = dedupeStartsBySpan(chosen, MIN_CHAPTER_SPAN)
        if (deduped.size !in 2..MAX_CHAPTERS) return emptyList()
        return buildChaptersFromStarts(deduped, totalPages, ChapterEntity.SOURCE_METADATA)
    }

    internal fun detectFromEntryNames(entryNames: List<String>, totalPages: Int): List<DetectedChapter> {
        if (entryNames.size != totalPages || totalPages < MIN_PAGES_FOR_AUTO_CHAPTERS) return emptyList()

        // 1. Check subfolder structure (strip common root folder first)
        val normalized = entryNames.map { it.replace('\\', '/').trimStart('/') }
        val splitParts = normalized.map { it.split('/').filter { seg -> seg.isNotBlank() } }
        var commonDepth = 0
        while (true) {
            val firstSeg = splitParts.firstOrNull()?.getOrNull(commonDepth) ?: break
            if (splitParts.all { it.size > commonDepth + 1 && it[commonDepth] == firstSeg }) {
                commonDepth++
            } else {
                break
            }
        }

        val subFolders = splitParts.map { parts ->
            if (parts.size > commonDepth + 1) parts[commonDepth] else ""
        }
        val nonBlankFolders = subFolders.filter { it.isNotBlank() }
        if (nonBlankFolders.size >= totalPages * 0.7f) {
            val starts = mutableListOf<Pair<Int, String>>()
            var currentFolder: String? = null
            subFolders.forEachIndexed { idx, folder ->
                if (folder.isNotBlank() && folder != currentFolder) {
                    starts.add(idx to cleanChapterTitle(folder))
                    currentFolder = folder
                }
            }
            if (starts.size in 2..MAX_CHAPTERS) {
                val spans = computeSpans(starts.map { it.first }, totalPages)
                if (median(spans) >= 4) {
                    return buildChaptersFromStarts(starts, totalPages, ChapterEntity.SOURCE_FILENAME)
                }
            }
        }

        // 2. Check repeating (chapterGroup, pageNumber) filename pattern
        // e.g. "Avengers 001 - 001.jpg", "Avengers_v5_002_p01.jpg", "c001_001.jpg"
        data class ParsedName(val groupKey: String, val chapterNum: Int, val pageNum: Int)

        val parsed = normalized.map { path ->
            val stem = path.substringAfterLast('/').substringBeforeLast('.')
            val matches = NUMBER_TOKEN_REGEX.findAll(stem).toList()
            if (matches.size >= 2) {
                val pageMatch = matches.last()
                val chapterMatch = matches[matches.size - 2]
                val pageNum = pageMatch.value.toIntOrNull()
                val chapNum = chapterMatch.value.toIntOrNull()
                if (pageNum != null && chapNum != null) {
                    val prefix = stem.substring(0, chapterMatch.range.last + 1).trim(' ', '_', '-', '.')
                    ParsedName(prefix, chapNum, pageNum)
                } else {
                    null
                }
            } else {
                null
            }
        }

        val validParsedCount = parsed.count { it != null }
        if (validParsedCount >= totalPages * 0.7f) {
            val starts = mutableListOf<Pair<Int, String>>()
            var lastGroup: String? = null
            var lastChapNum: Int? = null
            var lastPageNum = -1
            var resetsObserved = 0

            parsed.forEachIndexed { idx, item ->
                if (item != null) {
                    val groupChanged = lastGroup != null &&
                        (item.groupKey != lastGroup || item.chapterNum != lastChapNum)
                    if (lastGroup == null) {
                        starts.add(idx to formatPrefixTitle(item.groupKey, item.chapterNum))
                    } else if (groupChanged) {
                        if (item.pageNum <= 2 && lastPageNum > item.pageNum) {
                            resetsObserved++
                        }
                        starts.add(idx to formatPrefixTitle(item.groupKey, item.chapterNum))
                    }
                    lastGroup = item.groupKey
                    lastChapNum = item.chapterNum
                    lastPageNum = item.pageNum
                }
            }

            if (starts.size in 2..MAX_CHAPTERS && resetsObserved >= max(1, (starts.size - 1) / 2)) {
                val spans = computeSpans(starts.map { it.first }, totalPages)
                if (median(spans) >= 4) {
                    return buildChaptersFromStarts(starts, totalPages, ChapterEntity.SOURCE_FILENAME)
                }
            }
        }

        return emptyList()
    }

    private suspend fun detectWithOcrAndVisuals(
        pageSource: ComicPageSource,
        comicTitle: String,
        totalPages: Int,
        bubbleCountsByPage: Map<Int, Int>,
        onProgress: ((scanned: Int, total: Int) -> Unit)?,
    ): List<DetectedChapter> {
        val candidatePages = selectCandidatePages(totalPages, bubbleCountsByPage)
        if (candidatePages.isEmpty()) {
            onProgress?.invoke(totalPages, totalPages)
            return emptyList()
        }

        val titleKeywords = extractTitleKeywords(comicTitle)
        val signals = LinkedHashMap<Int, CandidateSignal>()
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

        try {
            candidatePages.forEachIndexed { idx, pageIndex ->
                currentCoroutineContext().ensureActive()
                onProgress?.invoke(idx + 1, candidatePages.size)

                val bitmap = pageSource.decodePage(pageIndex, OCR_MAX_DIMENSION)
                if (bitmap == null || bitmap.isRecycled) return@forEachIndexed

                try {
                    val visual = analyzeVisuals(bitmap)
                    val ocrText = runCatching { recognizeText(recognizer, bitmap) }.getOrNull()
                    val bubbleCount = bubbleCountsByPage[pageIndex] ?: -1

                    evaluatePageSignal(
                        pageIndex = pageIndex,
                        totalPages = totalPages,
                        bitmapHeight = bitmap.height,
                        bubbleCount = bubbleCount,
                        visual = visual,
                        ocrText = ocrText,
                        titleKeywords = titleKeywords,
                        signals = signals,
                    )
                } finally {
                    if (!bitmap.isRecycled) {
                        bitmap.recycle()
                    }
                }
            }
        } finally {
            runCatching { recognizer.close() }
        }

        return consolidateSignalsToChapters(signals, totalPages)
    }

    private fun selectCandidatePages(
        totalPages: Int,
        bubbleCountsByPage: Map<Int, Int>,
    ): List<Int> {
        val candidates = LinkedHashSet<Int>()
        candidates.add(0)

        if (bubbleCountsByPage.isNotEmpty()) {
            // Indexed comic: covers, recap/credits, title cards, and splash dividers almost always have 0–1 bubbles.
            for (p in 0 until totalPages) {
                val count = bubbleCountsByPage[p] ?: 0
                if (count <= 1) {
                    candidates.add(p)
                }
            }
            // Ensure no long stretch (> 22 pages) goes unchecked (catches splash openers with 2-3 bubbles or "To Be Continued").
            var lastIncluded = 0
            for (p in 1 until totalPages) {
                if (p in candidates) {
                    lastIncluded = p
                } else if (p - lastIncluded >= 22) {
                    val windowStart = (lastIncluded + 6).coerceAtMost(p)
                    val bestInWindow = (windowStart..p)
                        .sortedBy { bubbleCountsByPage[it] ?: 0 }
                        .take(3)
                    candidates.addAll(bestInWindow)
                    lastIncluded = p
                }
            }
        } else {
            // Unindexed comic: scan every page up to 160, or sample densely if larger
            if (totalPages <= 160) {
                for (p in 0 until totalPages) candidates.add(p)
            } else {
                val step = max(1, totalPages / 160)
                for (p in 0 until totalPages step step) {
                    candidates.add(p)
                }
            }
        }

        return candidates.sorted()
    }

    private data class VisualMetrics(
        val isMostlyBlank: Boolean,
        val isFullBleed: Boolean,
        val isDoubleSpread: Boolean,
    )

    private fun analyzeVisuals(bitmap: Bitmap): VisualMetrics {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 16 || h < 16) return VisualMetrics(false, false, false)

        val isDoubleSpread = w.toFloat() / h.toFloat() > 1.15f
        val stepX = max(1, w / 24)
        val stepY = max(1, h / 32)
        var totalSamples = 0
        var extremeSamples = 0

        for (y in 0 until h step stepY) {
            for (x in 0 until w step stepX) {
                val px = bitmap.getPixel(x, y)
                val lum = (Color.red(px) * 299 + Color.green(px) * 587 + Color.blue(px) * 114) / 1000
                if (lum >= 242 || lum <= 18) {
                    extremeSamples++
                }
                totalSamples++
            }
        }
        val isMostlyBlank = totalSamples > 0 && (extremeSamples.toFloat() / totalSamples.toFloat()) > 0.88f

        // Check if borders are mostly uniform white/black gutters (story pages) vs colorful/varied (full-bleed covers)
        val borderLums = ArrayList<Int>(64)
        val bx = max(1, w / 16)
        val by = max(1, h / 16)
        for (x in 0 until w step bx) {
            borderLums.add(luminance(bitmap.getPixel(x, 2)))
            borderLums.add(luminance(bitmap.getPixel(x, h - 3)))
        }
        for (y in 0 until h step by) {
            borderLums.add(luminance(bitmap.getPixel(2, y)))
            borderLums.add(luminance(bitmap.getPixel(w - 3, y)))
        }
        val whiteOrBlackBorders = borderLums.count { it >= 238 || it <= 18 }
        val isFullBleed = borderLums.isNotEmpty() &&
            (whiteOrBlackBorders.toFloat() / borderLums.size.toFloat()) < 0.45f

        return VisualMetrics(
            isMostlyBlank = isMostlyBlank,
            isFullBleed = isFullBleed,
            isDoubleSpread = isDoubleSpread,
        )
    }

    private fun luminance(pixel: Int): Int {
        return (Color.red(pixel) * 299 + Color.green(pixel) * 587 + Color.blue(pixel) * 114) / 1000
    }

    private fun evaluatePageSignal(
        pageIndex: Int,
        totalPages: Int,
        bitmapHeight: Int,
        bubbleCount: Int,
        visual: VisualMetrics,
        ocrText: Text?,
        titleKeywords: Set<String>,
        signals: MutableMap<Int, CandidateSignal>,
    ) {
        val rawText = ocrText?.text?.trim().orEmpty()
        val lowerText = rawText.lowercase(Locale.ROOT)
        val blocks = ocrText?.textBlocks.orEmpty()

        // Check for "To Be Continued" / "Next Issue" — boosts the NEXT page as chapter start!
        if (rawText.isNotBlank() && END_OF_ISSUE_REGEX.containsMatchIn(rawText) && pageIndex + 1 < totalPages) {
            val nextSig = signals.getOrPut(pageIndex + 1) { CandidateSignal(pageIndex + 1) }
            nextSig.score += 4.0f
        }

        val sig = signals.getOrPut(pageIndex) { CandidateSignal(pageIndex) }

        // 1. Explicit Chapter / Issue / Part header
        val chapterMatch = EXPLICIT_CHAPTER_REGEX.find(rawText)
        val specialMatch = SPECIAL_SECTION_REGEX.find(rawText)
        if (chapterMatch != null && (bubbleCount <= 1 || visual.isMostlyBlank)) {
            sig.score += 5.0f
            sig.isExplicitMarker = true
            val matchedLine = findLineContaining(blocks, chapterMatch.value)
            sig.title = cleanOcrTitle(matchedLine ?: chapterMatch.value)
        } else if (specialMatch != null && (bubbleCount <= 1 || visual.isMostlyBlank)) {
            sig.score += 4.5f
            sig.isExplicitMarker = true
            sig.title = cleanOcrTitle(specialMatch.value)
        }

        // 2. Marvel/DC Recap & Credits page (huge signal in omnibuses like Hickman's Avengers!)
        val hasRecap = RECAP_REGEX.containsMatchIn(rawText)
        val creditHits = CREDIT_MARKERS.count { marker -> lowerText.contains(marker) }
        if (hasRecap || creditHits >= 2) {
            sig.score += if (hasRecap && creditHits >= 1) 5.5f else 4.5f
            sig.isRecapOrCredits = true
            if (sig.title == null) {
                sig.title = extractSubtitleFromRecap(blocks, bitmapHeight, titleKeywords)
            }
        }

        // 3. Issue Cover page detection
        val hasPublisherTradeDress = COVER_PUBLISHER_REGEX.containsMatchIn(rawText)
        val hasIssueHash = COVER_ISSUE_NUM_REGEX.find(rawText)
        val hasLargeTopHeader = blocks.any { block ->
            val box = block.boundingBox ?: return@any false
            val isTopArea = box.top < bitmapHeight * 0.42f
            val isLargeText = box.height() >= bitmapHeight * 0.042f
            val blockLower = block.text.lowercase(Locale.ROOT)
            val matchesSeries = titleKeywords.isNotEmpty() && titleKeywords.any { kw -> blockLower.contains(kw) }
            isTopArea && isLargeText && (matchesSeries || hasPublisherTradeDress || hasIssueHash != null)
        }

        if (bubbleCount == 0 && !visual.isDoubleSpread) {
            var coverPoints = 0f
            if (hasPublisherTradeDress) coverPoints += 3.0f
            if (hasIssueHash != null) coverPoints += 2.0f
            if (hasLargeTopHeader) coverPoints += 2.5f
            if (visual.isFullBleed && coverPoints > 0f) coverPoints += 1.0f

            if (coverPoints >= 3.5f) {
                sig.score += coverPoints
                sig.isCover = true
                if (sig.title == null && hasIssueHash != null) {
                    val issueNum = hasIssueHash.groupValues[1]
                    sig.title = "Issue #$issueNum"
                }
            }
        }

        // 4. Clean title-card divider page (mostly blank + short display text + 0 bubbles)
        if (bubbleCount == 0 && visual.isMostlyBlank && rawText.isNotBlank() && rawText.length in 3..90) {
            val lineCount = rawText.lines().count { it.isNotBlank() }
            if (lineCount in 1..5 && sig.score < 3.5f) {
                sig.score += 3.5f
                if (sig.title == null) {
                    sig.title = cleanOcrTitle(rawText.lines().firstOrNull { it.isNotBlank() }.orEmpty())
                }
            }
        }
    }

    private fun consolidateSignalsToChapters(
        signals: Map<Int, CandidateSignal>,
        totalPages: Int,
    ): List<DetectedChapter> {
        val strong = signals.values
            .filter { it.score >= 3.5f }
            .sortedBy { it.pageIndex }

        if (strong.isEmpty()) return emptyList()

        // Detect back-of-book cover gallery (3+ cover-only triggers bunched within last 12% of book)
        val backZoneStart = (totalPages * 0.85f).toInt()
        val backCovers = strong.filter { it.pageIndex >= backZoneStart && it.isCover && !it.isRecapOrCredits }
        val backGalleryStart = if (backCovers.size >= 3) {
            val firstBack = backCovers.first().pageIndex
            val lastBack = backCovers.last().pageIndex
            if (lastBack - firstBack <= backCovers.size * 3) firstBack else null
        } else {
            null
        }

        val filtered = if (backGalleryStart != null) {
            strong.filter { it.pageIndex < backGalleryStart } +
                CandidateSignal(
                    pageIndex = backGalleryStart,
                    score = 5.0f,
                    isCover = true,
                    title = "Covers & Extras",
                )
        } else {
            strong
        }

        // Merge nearby signals (e.g. Cover at P + Recap/Credits at P+1..P+2 belong to ONE chapter!)
        val merged = mutableListOf<CandidateSignal>()
        for (sig in filtered) {
            val prev = merged.lastOrNull()
            if (prev != null && sig.pageIndex - prev.pageIndex < MIN_OCR_CHAPTER_SPAN) {
                // Keep the earlier page if it's a cover followed by recap/credits; otherwise keep higher score
                val isCoverThenRecap = prev.isCover && sig.isRecapOrCredits && (sig.pageIndex - prev.pageIndex <= 3)
                if (isCoverThenRecap) {
                    prev.score = max(prev.score, sig.score) + 1.5f
                    if (prev.title == null && sig.title != null) {
                        prev.title = sig.title
                    }
                } else if (sig.score > prev.score + 0.5f) {
                    if (sig.title == null && prev.title != null) {
                        sig.title = prev.title
                    }
                    merged[merged.lastIndex] = sig
                } else if (prev.title == null && sig.title != null) {
                    prev.title = sig.title
                }
            } else {
                merged.add(sig)
            }
        }

        if (merged.size !in 2..MAX_CHAPTERS) {
            // If only 1 strong signal exists well inside the book (not at page 0..3), that still gives 2 chapters
            if (merged.size == 1 && merged.first().pageIndex >= MIN_OCR_CHAPTER_SPAN) {
                // Allowed: falls through to buildChaptersFromStarts
            } else {
                return emptyList()
            }
        }

        val starts = merged.map { it.pageIndex to (it.title ?: "") }
        return buildChaptersFromStarts(starts, totalPages, ChapterEntity.SOURCE_OCR)
    }

    private fun buildChaptersFromStarts(
        rawStarts: List<Pair<Int, String>>,
        totalPages: Int,
        source: String,
    ): List<DetectedChapter> {
        if (rawStarts.isEmpty() || totalPages <= 0) return emptyList()
        val sorted = rawStarts
            .filter { it.first in 0 until totalPages }
            .distinctBy { it.first }
            .sortedBy { it.first }
            .toMutableList()
        if (sorted.isEmpty()) return emptyList()

        // Ensure page 0 is always covered with zero gaps
        val firstStart = sorted.first().first
        if (firstStart in 1..3) {
            sorted[0] = 0 to sorted[0].second
        } else if (firstStart >= 4) {
            val leadTitle = if (firstStart >= 10) "" else "Front Matter"
            sorted.add(0, 0 to leadTitle)
        }

        if (sorted.size < 2) return emptyList()

        var chapterNumber = 1
        return sorted.mapIndexed { idx, (startPage, rawTitle) ->
            val endPage = if (idx + 1 < sorted.size) {
                (sorted[idx + 1].first - 1).coerceAtLeast(startPage)
            } else {
                totalPages - 1
            }
            val resolvedTitle = if (rawTitle.isNotBlank()) {
                if (rawTitle.equals("Front Matter", ignoreCase = true) ||
                    rawTitle.equals("Covers & Extras", ignoreCase = true)
                ) {
                    rawTitle
                } else {
                    chapterNumber++
                    rawTitle
                }
            } else {
                "Chapter ${chapterNumber++}"
            }
            DetectedChapter(
                chapterIndex = idx,
                title = resolvedTitle,
                startPage = startPage,
                endPage = endPage,
                source = source,
            )
        }
    }

    private fun dedupeStartsBySpan(
        starts: List<Pair<Int, String>>,
        minSpan: Int,
    ): List<Pair<Int, String>> {
        val sorted = starts.sortedBy { it.first }
        val result = mutableListOf<Pair<Int, String>>()
        for (item in sorted) {
            val prev = result.lastOrNull()
            if (prev == null || item.first - prev.first >= minSpan) {
                result.add(item)
            } else if (prev.second.isBlank() && item.second.isNotBlank()) {
                result[result.lastIndex] = prev.first to item.second
            }
        }
        return result
    }

    private fun computeSpans(startPages: List<Int>, totalPages: Int): List<Int> {
        if (startPages.isEmpty()) return emptyList()
        return startPages.mapIndexed { idx, start ->
            val end = if (idx + 1 < startPages.size) startPages[idx + 1] - 1 else totalPages - 1
            (end - start + 1).coerceAtLeast(1)
        }
    }

    private fun median(values: List<Int>): Int {
        if (values.isEmpty()) return 0
        val s = values.sorted()
        return s[s.size / 2]
    }

    private fun extractTitleKeywords(comicTitle: String): Set<String> {
        val stopWords = setOf(
            "the", "and", "of", "by", "vol", "volume", "complete", "collection",
            "omnibus", "book", "tpb", "hc", "v1", "v2", "v3", "v4", "v5",
        )
        return comicTitle
            .lowercase(Locale.ROOT)
            .split(Regex("""[^a-z0-9]+"""))
            .filter { it.length >= 4 && it !in stopWords && !it.all { c -> c.isDigit() } }
            .toSet()
    }

    private fun findLineContaining(blocks: List<Text.TextBlock>, needle: String): String? {
        for (block in blocks) {
            for (line in block.lines) {
                if (line.text.contains(needle, ignoreCase = true)) {
                    return line.text
                }
            }
        }
        return null
    }

    private fun extractSubtitleFromRecap(
        blocks: List<Text.TextBlock>,
        bitmapHeight: Int,
        titleKeywords: Set<String>,
    ): String? {
        // Look for an explicit chapter/part/issue line near the top half of a recap/credits page
        for (block in blocks) {
            val box = block.boundingBox ?: continue
            if (box.top > bitmapHeight * 0.55f) continue
            for (line in block.lines) {
                val text = line.text.trim()
                if (text.length !in 4..48) continue
                val chapMatch = EXPLICIT_CHAPTER_REGEX.find(text)
                if (chapMatch != null) {
                    return cleanOcrTitle(text)
                }
                val hashMatch = COVER_ISSUE_NUM_REGEX.find(text)
                if (hashMatch != null && titleKeywords.any { text.lowercase(Locale.ROOT).contains(it) }) {
                    return cleanOcrTitle(text)
                }
            }
        }
        return null
    }

    private fun formatPrefixTitle(prefix: String, chapterNum: Int): String {
        val cleaned = cleanChapterTitle(prefix)
        return if (cleaned.isNotBlank()) cleaned else "Chapter $chapterNum"
    }

    private fun cleanChapterTitle(raw: String): String {
        val collapsed = raw
            .replace('_', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '-', ':', '.', '/', '\\')
        if (collapsed.isBlank()) return ""
        return collapsed.take(44).trim()
    }

    private fun cleanOcrTitle(raw: String): String? {
        val cleaned = raw
            .replace(Regex("""[^\p{L}\p{N}#&':\-.,!? ]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '-', ':', '.')
        if (cleaned.length < 3) return null
        val letterOrDigitRatio = cleaned.count { it.isLetterOrDigit() }.toFloat() / cleaned.length.toFloat()
        if (letterOrDigitRatio < 0.55f) return null
        val truncated = cleaned.take(42).trim()
        // Avoid screaming ALL CAPS when longer than 6 chars
        return if (truncated.length > 6 && truncated == truncated.uppercase(Locale.ROOT)) {
            truncated.lowercase(Locale.ROOT)
                .split(' ')
                .joinToString(" ") { word ->
                    word.replaceFirstChar { ch -> ch.titlecase(Locale.ROOT) }
                }
        } else {
            truncated
        }
    }

    private suspend fun recognizeText(recognizer: TextRecognizer, bitmap: Bitmap): Text {
        val image = InputImage.fromBitmap(bitmap, 0)
        return suspendCancellableCoroutine { cont ->
            recognizer.process(image)
                .addOnSuccessListener { result ->
                    if (cont.isActive) cont.resume(result)
                }
                .addOnFailureListener { error ->
                    if (cont.isActive) cont.resumeWithException(error)
                }
        }
    }
}
