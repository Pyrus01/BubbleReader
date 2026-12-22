package com.bubblereader.detection

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import android.util.Xml
import com.bubblereader.comic.ComicPageSource
import com.bubblereader.data.db.ChapterEntity
import com.bubblereader.data.model.ReadingDirection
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
    const val CURRENT_DETECTOR_VERSION = 3

    private const val TAG = "ChapterDetector"
    private const val MIN_PAGES_FOR_AUTO_CHAPTERS = 12
    private const val MIN_CHAPTER_SPAN = 6
    private const val MIN_OCR_CHAPTER_SPAN = 8
    private const val MAX_CHAPTERS = 120
    private const val OCR_MAX_DIMENSION = 800
    private const val FP_W = 16
    private const val FP_H = 24

    private val EXPLICIT_CHAPTER_REGEX = Regex(
        """\b(chapter|ch\.?|issue|part|act|book)\s*#?\s*(\d{1,3}|[ivxlc]{1,5}|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val SPECIAL_SECTION_REGEX = Regex(
        """^\s*(prologue|epilogue|interlude|prelude|afterword|extras?|cover gallery)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val QUOTED_TITLE_REGEX = Regex("""^[\s"'“”‘’]*["“]([^"”]{2,52})["”][\s"'“”‘’]*$""")
    private val END_OF_ISSUE_REGEX = Regex(
        """\b(to be continued|next issue|next:|continued in|end of part|end of chapter|end of book)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val RECAP_REGEX = Regex(
        """\b(previously|the story so far|story so far|recap)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val COLLECTING_REGEX = Regex(
        """\b(collecting|collects|contains|reprinting)\b(.{5,400})""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val ISSUE_RANGE_REGEX = Regex("""#\s*(\d{1,4})\s*[-–—]\s*(\d{1,4})""")
    private val SINGLE_ISSUE_REGEX = Regex("""#\s*(\d{1,4})\b""")
    private val SERIES_BEFORE_HASH_REGEX = Regex("""([A-Za-z][A-Za-z0-9'&:\- ]{2,36}?)(?:\s*\(\d{4}\))?\s*#\s*\d+""")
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

    private data class OcrLineInfo(
        val text: String,
        val normText: String,
        val topRatio: Float,
        val bottomRatio: Float,
        val heightRatio: Float,
        val centerXRatio: Float,
    )

    private data class VisualMetrics(
        val whiteRatio: Float,
        val darkRatio: Float,
        val solidBgRatio: Float,
        val uniformBorderRatio: Float,
        val isFullBleed: Boolean,
        val isDoubleSpread: Boolean,
        val fingerprint: FloatArray,
    )

    private data class PageAnalysis(
        val pageIndex: Int,
        val bubbleCount: Int,
        val panelCount: Int,
        val visual: VisualMetrics,
        val rawText: String,
        val normFullText: String,
        val lines: List<OcrLineInfo>,
    )

    private data class IndiciaInfo(
        val expectedIssueCount: Int?,
        val extraSeriesKeywords: Set<String>,
    )

    private data class CandidateSignal(
        val pageIndex: Int,
        var score: Float = 0f,
        var isCover: Boolean = false,
        var isRecapOrCredits: Boolean = false,
        var isExplicitMarker: Boolean = false,
        var isTemplateOpener: Boolean = false,
        var title: String? = null,
    )

    private data class OnlinePageMatch(
        val entryIndex: Int,
        val entry: OnlineChapterEntry,
        val pageIndex: Int,
        val score: Float,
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

        // Tier 2 (Primary for collected editions): Online catalog lookup + On-device OCR alignment
        // Tier 3 (Fallback): On-device repeating template + quoted title + indicia detection
        return detectWithOnlineAndOcr(
            pageSource = pageSource,
            comicTitle = comicTitle,
            totalPages = totalPages,
            bubbleCountsByPage = bubbleCountsByPage,
            onProgress = onProgress,
        )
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

    private suspend fun detectWithOnlineAndOcr(
        pageSource: ComicPageSource,
        comicTitle: String,
        totalPages: Int,
        bubbleCountsByPage: Map<Int, Int>,
        onProgress: ((scanned: Int, total: Int) -> Unit)?,
    ): List<DetectedChapter> {
        // Step 1: Query online comic databases first (gracefully returns emptyList if offline or unknown)
        val onlineCatalog = try {
            OnlineChapterCatalog.lookup(comicTitle)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Online chapter catalog lookup failed: ${t.message}")
            emptyList()
        }

        // Step 2: Select candidate pages (broader <= 2 bubbles when online catalog is present so splash openers are caught)
        val maxCandidateBubbles = if (onlineCatalog.isNotEmpty()) 2 else 1
        val candidatePages = selectCandidatePages(totalPages, bubbleCountsByPage, maxCandidateBubbles)
        if (candidatePages.isEmpty()) {
            onProgress?.invoke(totalPages, totalPages)
            return emptyList()
        }

        val analyses = ArrayList<PageAnalysis>(candidatePages.size)
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

        try {
            candidatePages.forEachIndexed { idx, pageIndex ->
                currentCoroutineContext().ensureActive()
                onProgress?.invoke(idx + 1, candidatePages.size)

                val bitmap = pageSource.decodePage(pageIndex, OCR_MAX_DIMENSION)
                if (bitmap == null || bitmap.isRecycled) return@forEachIndexed

                try {
                    val bubbleCount = bubbleCountsByPage[pageIndex] ?: -1
                    val visual = analyzeVisuals(bitmap)
                    val panelCount = if (bubbleCount <= 0 && !visual.isDoubleSpread) {
                        runCatching {
                            ComicPanelDetector.detectPanels(bitmap, ReadingDirection.LTR, emptyList()).size
                        }.getOrDefault(0)
                    } else {
                        -1
                    }
                    val ocrText = runCatching { recognizeText(recognizer, bitmap) }.getOrNull()
                    val lines = extractOcrLines(ocrText, bitmap.width, bitmap.height)
                    val rawText = ocrText?.text?.trim().orEmpty()
                    analyses.add(
                        PageAnalysis(
                            pageIndex = pageIndex,
                            bubbleCount = bubbleCount,
                            panelCount = panelCount,
                            visual = visual,
                            rawText = rawText,
                            normFullText = normalizePhrase(rawText),
                            lines = lines,
                        ),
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

        if (analyses.isEmpty()) return emptyList()

        // Run local signal analysis (used both to support online alignment and as offline fallback)
        val indicia = parseIndiciaFromFrontMatter(analyses.filter { it.pageIndex <= 9 })
        val titleKeywords = extractTitleKeywords(comicTitle) + indicia.extraSeriesKeywords
        val boilerplatePhrases = findRepeatingBoilerplatePhrases(analyses)
        val boilerplateWords = findRepeatingBoilerplateWords(analyses)
        val visualTemplatePages = findVisualTemplatePages(analyses, totalPages)

        val localSignals = LinkedHashMap<Int, CandidateSignal>()
        for (analysis in analyses) {
            evaluatePageAnalysis(
                analysis = analysis,
                totalPages = totalPages,
                titleKeywords = titleKeywords,
                boilerplatePhrases = boilerplatePhrases,
                boilerplateWords = boilerplateWords,
                visualTemplatePages = visualTemplatePages,
                signals = localSignals,
            )
        }

        // Step 3: If online catalog succeeded, align its exact chapter titles onto scanned pages first!
        if (onlineCatalog.size >= 2) {
            val onlineAligned = alignOnlineCatalogToPages(
                catalog = onlineCatalog,
                analyses = analyses,
                localSignals = localSignals,
                totalPages = totalPages,
            )
            if (onlineAligned.size >= 2) {
                Log.i(TAG, "Online-guided alignment produced ${onlineAligned.size} chapters for '$comicTitle'")
                return onlineAligned
            }
        }

        // Step 4: Offline fallback using improved local template + quoted-title heuristics
        return consolidateSignalsToChapters(localSignals, totalPages, indicia.expectedIssueCount)
    }

    private fun alignOnlineCatalogToPages(
        catalog: List<OnlineChapterEntry>,
        analyses: List<PageAnalysis>,
        localSignals: Map<Int, CandidateSignal>,
        totalPages: Int,
    ): List<DetectedChapter> {
        val entriesWithAliases = catalog.withIndex().filter { it.value.searchAliases.isNotEmpty() }
        if (entriesWithAliases.size < 2) return emptyList()

        // Exclude front-matter TOC/indicia pages (0..8) that mention >= 3 catalog titles on a single page
        val tocPages = HashSet<Int>()
        for (page in analyses) {
            if (page.pageIndex > 8) break
            val distinctMatches = entriesWithAliases.count { (_, entry) ->
                entry.searchAliases.any { alias ->
                    val norm = normalizePhrase(alias)
                    norm.length >= 5 && page.normFullText.contains(norm)
                }
            }
            if (distinctMatches >= 3) {
                tocPages.add(page.pageIndex)
            }
        }

        // Score every (catalogEntry, page) pair
        val allMatches = mutableListOf<OnlinePageMatch>()
        for ((entryIdx, entry) in entriesWithAliases) {
            for (page in analyses) {
                if (page.pageIndex in tocPages) continue
                if (page.normFullText.length < 3) continue
                val score = scoreOnlineEntryOnPage(entry, page, totalPages)
                if (score >= 7.5f) {
                    allMatches.add(
                        OnlinePageMatch(
                            entryIndex = entryIdx,
                            entry = entry,
                            pageIndex = page.pageIndex,
                            score = score,
                        ),
                    )
                }
            }
        }

        if (allMatches.isEmpty()) return emptyList()

        // Greedy best-first 1-to-1 assignment (enforcing >= 4 page spacing between distinct chapters)
        val sortedMatches = allMatches.sortedWith(
            compareByDescending<OnlinePageMatch> { it.score }
                .thenBy { it.pageIndex },
        )
        val matchedEntries = HashSet<Int>()
        val selected = mutableListOf<OnlinePageMatch>()

        for (match in sortedMatches) {
            if (match.entryIndex in matchedEntries) continue
            val tooClose = selected.any { abs(it.pageIndex - match.pageIndex) < 4 }
            if (tooClose) continue
            matchedEntries.add(match.entryIndex)
            selected.add(match)
        }

        val minRequired = if (catalog.size <= 4) 2 else 3
        if (selected.size < minRequired) return emptyList()

        // Sort chronologically by pageIndex (respects interleaved TPB/Omnibus reading order!)
        val chronological = selected.sortedBy { it.pageIndex }.toMutableList()

        // Cover-page lookback: if an unclaimed Cover page sits 1-2 pages right before a matched title page,
        // anchor the chapter start at the Cover page so the user starts cleanly at the cover!
        val anchoredStarts = mutableListOf<Pair<Int, String>>()
        for (i in chronological.indices) {
            val match = chronological[i]
            val prevEndBound = if (i > 0) chronological[i - 1].pageIndex + 4 else 0
            var startPage = match.pageIndex

            for (lookback in 1..2) {
                val candPage = match.pageIndex - lookback
                if (candPage < prevEndBound) break
                val sig = localSignals[candPage]
                if (sig != null && sig.isCover && !sig.isRecapOrCredits) {
                    startPage = candPage
                }
            }
            anchoredStarts.add(startPage to match.entry.displayTitle)
        }

        // Fill huge unmatched gaps (>= 38 pages) using strong local template/quoted-title openers
        // (catches any issue whose stylized title font ML Kit didn't read cleanly)
        val gapFilled = anchoredStarts.toMutableList()
        val sortedBeforeFill = anchoredStarts.sortedBy { it.first }
        for (i in sortedBeforeFill.indices) {
            val gapStart = sortedBeforeFill[i].first + MIN_OCR_CHAPTER_SPAN
            val gapEnd = if (i + 1 < sortedBeforeFill.size) {
                sortedBeforeFill[i + 1].first - MIN_OCR_CHAPTER_SPAN
            } else {
                totalPages - 1
            }
            val gapSize = gapEnd - gapStart + 1
            if (gapSize >= 22) {
                val localInGap = localSignals.values
                    .filter { sig ->
                        sig.pageIndex in gapStart..gapEnd &&
                            (sig.isTemplateOpener || sig.isExplicitMarker || sig.score >= 5.5f)
                    }
                    .sortedBy { it.pageIndex }
                val mergedGap = mergeNearbySignals(localInGap, MIN_OCR_CHAPTER_SPAN)
                for (sig in mergedGap) {
                    val isBackGallery = sig.pageIndex >= (totalPages * 0.85f).toInt() &&
                        sig.title?.contains("cover gallery", ignoreCase = true) == true
                    val label = when {
                        isBackGallery -> "Covers & Extras"
                        !sig.title.isNullOrBlank() -> sig.title!!
                        else -> ""
                    }
                    gapFilled.add(sig.pageIndex to label)
                }
            }
        }

        // Also collapse any explicit Cover Gallery / back extras after the last chapter
        val lastMatchedPage = gapFilled.maxOfOrNull { it.first } ?: 0
        val backZoneStart = max(lastMatchedPage + MIN_OCR_CHAPTER_SPAN, (totalPages * 0.85f).toInt())
        val backGalleryHit = localSignals.values
            .filter { it.pageIndex >= backZoneStart && (it.isCover || it.title?.contains("cover gallery", ignoreCase = true) == true) }
            .minByOrNull { it.pageIndex }
        if (backGalleryHit != null && gapFilled.none { abs(it.first - backGalleryHit.pageIndex) < MIN_CHAPTER_SPAN }) {
            val backCount = localSignals.values.count { it.pageIndex >= backGalleryHit.pageIndex && it.isCover }
            if (backCount >= 3 || backGalleryHit.title?.contains("cover gallery", ignoreCase = true) == true) {
                gapFilled.add(backGalleryHit.pageIndex to "Covers & Extras")
            }
        }

        val finalStarts = dedupeStartsBySpan(gapFilled, MIN_CHAPTER_SPAN)
        return buildChaptersFromStarts(
            rawStarts = finalStarts,
            totalPages = totalPages,
            source = ChapterEntity.SOURCE_ONLINE,
            preserveTitlesAsIs = true,
        )
    }

    private fun scoreOnlineEntryOnPage(
        entry: OnlineChapterEntry,
        page: PageAnalysis,
        totalPages: Int,
    ): Float {
        var bestAliasScore = 0f

        for (alias in entry.searchAliases) {
            val normAlias = normalizePhrase(alias)
            if (normAlias.length < 3) continue
            val aliasWords = normAlias.split(' ').filter { it.length >= 2 }
            if (aliasWords.isEmpty()) continue
            val isShortSingleWord = aliasWords.size == 1 && normAlias.length <= 8

            // 1. Check individual OCR lines (exact, quoted, or fuzzy Levenshtein match)
            for (line in page.lines) {
                val lineNorm = line.normText
                if (lineNorm.length < 3) continue
                val isQuoted = QUOTED_TITLE_REGEX.matches(line.text.trim()) ||
                    (line.text.contains('"') || line.text.contains('“') || line.text.contains('”'))

                val sim = if (lineNorm == normAlias) {
                    1.0f
                } else if (normAlias.length >= 5 && abs(lineNorm.length - normAlias.length) <= max(2, normAlias.length / 4)) {
                    normalizedSimilarity(lineNorm, normAlias)
                } else {
                    0f
                }

                if (sim >= 0.84f) {
                    // For short single words like "Infinity", require either quotes, low bubbles, or centered display size
                    if (isShortSingleWord && !isQuoted && page.bubbleCount >= 2 && line.heightRatio < 0.025f) {
                        continue
                    }
                    var s = 9.5f * sim
                    if (isQuoted) s += 2.5f
                    if (line.centerXRatio in 0.22f..0.78f) s += 1.0f
                    if (line.heightRatio >= 0.022f) s += 1.0f
                    if (s > bestAliasScore) bestAliasScore = s
                }
            }

            // 2. Multi-line or full-text substring match (for multi-word titles wrapped across 2-3 lines!)
            if (bestAliasScore < 9.0f && (aliasWords.size >= 2 || normAlias.length >= 9)) {
                if (containsWholePhrase(page.normFullText, normAlias)) {
                    val s = if (aliasWords.size >= 3) 9.5f else 8.5f
                    if (s > bestAliasScore) bestAliasScore = s
                } else if (aliasWords.size >= 3) {
                    // Fuzzy token overlap across the page (handles minor OCR glitches in long titles like
                    // "The Death and Resurrection of Major Titans")
                    val sigWords = aliasWords.filter { it.length >= 3 && it !in TITLE_STOP_WORDS }
                    if (sigWords.size >= 2) {
                        val hits = sigWords.count { w -> containsWholePhrase(page.normFullText, w) }
                        val ratio = hits.toFloat() / sigWords.size.toFloat()
                        if (ratio >= 0.75f) {
                            val s = 7.5f + ratio * 2.0f
                            if (s > bestAliasScore) bestAliasScore = s
                        }
                    }
                }
            }
        }

        if (bestAliasScore <= 0f) return 0f

        // Context adjustments: title/opener pages have few/zero bubbles & low panel count
        var total = bestAliasScore
        when {
            page.bubbleCount == 0 -> total += 2.5f
            page.bubbleCount == 1 -> total += 1.0f
            page.bubbleCount >= 4 -> total -= 2.5f
        }
        if (page.panelCount in 0..2) total += 1.5f
        if (page.visual.solidBgRatio >= 0.35f) total += 1.0f
        if (page.pageIndex >= (totalPages * 0.88f).toInt()) total -= 1.0f

        return total
    }

    private fun containsWholePhrase(haystack: String, needle: String): Boolean {
        if (needle.isBlank() || haystack.length < needle.length) return false
        var idx = haystack.indexOf(needle)
        while (idx >= 0) {
            val leftOk = idx == 0 || haystack[idx - 1] == ' '
            val end = idx + needle.length
            val rightOk = end == haystack.length || haystack[end] == ' '
            if (leftOk && rightOk) return true
            idx = haystack.indexOf(needle, idx + 1)
        }
        return false
    }

    private fun normalizedSimilarity(a: String, b: String): Float {
        if (a == b) return 1f
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1f
        val dist = levenshteinDistance(a, b)
        return (1f - dist.toFloat() / maxLen.toFloat()).coerceIn(0f, 1f)
    }

    private fun levenshteinDistance(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        var prev = IntArray(n + 1) { it }
        var curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = i
            val ca = a[i - 1]
            for (j in 1..n) {
                val cost = if (ca == b[j - 1]) 0 else 1
                curr[j] = min(
                    min(curr[j - 1] + 1, prev[j] + 1),
                    prev[j - 1] + cost,
                )
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[n]
    }

    private fun selectCandidatePages(
        totalPages: Int,
        bubbleCountsByPage: Map<Int, Int>,
        maxBubbleCount: Int,
    ): List<Int> {
        val candidates = LinkedHashSet<Int>()
        for (p in 0 until min(10, totalPages)) {
            candidates.add(p)
        }

        if (bubbleCountsByPage.isNotEmpty()) {
            for (p in 0 until totalPages) {
                val count = bubbleCountsByPage[p] ?: 0
                if (count <= maxBubbleCount) {
                    candidates.add(p)
                }
            }
            var lastIncluded = 0
            for (p in 1 until totalPages) {
                if (p in candidates) {
                    lastIncluded = p
                } else if (p - lastIncluded >= 18) {
                    val windowStart = (lastIncluded + 4).coerceAtMost(p)
                    val bestInWindow = (windowStart..p)
                        .sortedBy { bubbleCountsByPage[it] ?: 0 }
                        .take(3)
                    candidates.addAll(bestInWindow)
                    lastIncluded = p
                }
            }
        } else {
            if (totalPages <= 180) {
                for (p in 0 until totalPages) candidates.add(p)
            } else {
                val step = max(1, totalPages / 180)
                for (p in 0 until totalPages step step) {
                    candidates.add(p)
                }
            }
        }

        return candidates.sorted()
    }

    private fun analyzeVisuals(bitmap: Bitmap): VisualMetrics {
        val w = bitmap.width
        val h = bitmap.height
        val fingerprint = FloatArray(FP_W * FP_H)
        if (w < 16 || h < 16) {
            return VisualMetrics(0f, 0f, 0f, 0f, false, false, fingerprint)
        }

        val isDoubleSpread = w.toFloat() / h.toFloat() > 1.15f
        val stepX = max(1, w / 24)
        val stepY = max(1, h / 32)
        var totalSamples = 0
        var whiteSamples = 0
        var darkSamples = 0

        for (y in 0 until h step stepY) {
            for (x in 0 until w step stepX) {
                val lum = luminance(bitmap.getPixel(x, y))
                if (lum >= 235) whiteSamples++
                else if (lum <= 22) darkSamples++
                totalSamples++
            }
        }
        val whiteRatio = if (totalSamples > 0) whiteSamples.toFloat() / totalSamples else 0f
        val darkRatio = if (totalSamples > 0) darkSamples.toFloat() / totalSamples else 0f
        val solidBgRatio = max(whiteRatio, darkRatio)

        var borderTotal = 0
        var borderSolid = 0
        val bx = max(1, w / 16)
        val by = max(1, h / 16)
        for (x in 0 until w step bx) {
            val topLum = luminance(bitmap.getPixel(x, 2))
            val botLum = luminance(bitmap.getPixel(x, h - 3))
            if (topLum >= 235 || topLum <= 22) borderSolid++
            if (botLum >= 235 || botLum <= 22) borderSolid++
            borderTotal += 2
        }
        for (y in 0 until h step by) {
            val leftLum = luminance(bitmap.getPixel(2, y))
            val rightLum = luminance(bitmap.getPixel(w - 3, y))
            if (leftLum >= 235 || leftLum <= 22) borderSolid++
            if (rightLum >= 235 || rightLum <= 22) borderSolid++
            borderTotal += 2
        }
        val uniformBorderRatio = if (borderTotal > 0) borderSolid.toFloat() / borderTotal else 0f
        val isFullBleed = uniformBorderRatio < 0.45f

        val cellW = w.toFloat() / FP_W
        val cellH = h.toFloat() / FP_H
        for (gy in 0 until FP_H) {
            val py = ((gy + 0.5f) * cellH).toInt().coerceIn(0, h - 1)
            for (gx in 0 until FP_W) {
                val px = ((gx + 0.5f) * cellW).toInt().coerceIn(0, w - 1)
                fingerprint[gy * FP_W + gx] = luminance(bitmap.getPixel(px, py)) / 255f
            }
        }

        return VisualMetrics(
            whiteRatio = whiteRatio,
            darkRatio = darkRatio,
            solidBgRatio = solidBgRatio,
            uniformBorderRatio = uniformBorderRatio,
            isFullBleed = isFullBleed,
            isDoubleSpread = isDoubleSpread,
            fingerprint = fingerprint,
        )
    }

    private fun extractOcrLines(ocrText: Text?, bitmapWidth: Int, bitmapHeight: Int): List<OcrLineInfo> {
        if (ocrText == null || bitmapWidth <= 0 || bitmapHeight <= 0) return emptyList()
        val w = bitmapWidth.toFloat()
        val h = bitmapHeight.toFloat()
        val out = ArrayList<OcrLineInfo>()
        for (block in ocrText.textBlocks) {
            for (line in block.lines) {
                val raw = line.text.trim()
                if (raw.isBlank()) continue
                val box = line.boundingBox ?: block.boundingBox
                val topRatio = if (box != null) (box.top / h).coerceIn(0f, 1f) else 0.5f
                val bottomRatio = if (box != null) (box.bottom / h).coerceIn(0f, 1f) else 0.5f
                val heightRatio = if (box != null) (box.height() / h).coerceIn(0f, 1f) else 0.02f
                val centerXRatio = if (box != null) (box.exactCenterX() / w).coerceIn(0f, 1f) else 0.5f
                out.add(
                    OcrLineInfo(
                        text = raw,
                        normText = normalizePhrase(raw),
                        topRatio = topRatio,
                        bottomRatio = bottomRatio,
                        heightRatio = heightRatio,
                        centerXRatio = centerXRatio,
                    ),
                )
            }
        }
        return out
    }

    private fun parseIndiciaFromFrontMatter(frontPages: List<PageAnalysis>): IndiciaInfo {
        var totalExpected = 0
        val extraKeywords = LinkedHashSet<String>()

        for (page in frontPages) {
            if (page.rawText.isBlank()) continue
            val match = COLLECTING_REGEX.find(page.rawText) ?: continue
            val snippet = match.groupValues[2].substringBefore("\n\n").take(350)

            val rangeSpans = mutableListOf<IntRange>()
            for (rm in ISSUE_RANGE_REGEX.findAll(snippet)) {
                val start = rm.groupValues[1].toIntOrNull()
                val end = rm.groupValues[2].toIntOrNull()
                if (start != null && end != null && end >= start && (end - start + 1) in 1..60) {
                    totalExpected += (end - start + 1)
                    rangeSpans.add(rm.range)
                }
            }
            for (sm in SINGLE_ISSUE_REGEX.findAll(snippet)) {
                val inRange = rangeSpans.any { sm.range.first in it }
                if (!inRange) {
                    totalExpected += 1
                }
            }
            for (seriesMatch in SERIES_BEFORE_HASH_REGEX.findAll(snippet)) {
                val seriesText = seriesMatch.groupValues[1]
                extraKeywords.addAll(extractTitleKeywords(seriesText))
            }
            if (totalExpected >= 2) break
        }

        return IndiciaInfo(
            expectedIssueCount = totalExpected.takeIf { it in 2..MAX_CHAPTERS },
            extraSeriesKeywords = extraKeywords,
        )
    }

    private fun findRepeatingBoilerplatePhrases(analyses: List<PageAnalysis>): Set<String> {
        val pagesByPhrase = HashMap<String, MutableList<Int>>()
        for (page in analyses) {
            if (page.bubbleCount > 0 || page.visual.isDoubleSpread) continue
            val seenOnPage = HashSet<String>()
            for (line in page.lines) {
                val norm = line.normText
                if (norm.length < 6 || norm.all { it.isDigit() || it == ' ' }) continue
                if (seenOnPage.add(norm)) {
                    pagesByPhrase.getOrPut(norm) { mutableListOf() }.add(page.pageIndex)
                }
                val parts = line.text.split('•', '·', '|', '/', '-')
                if (parts.size >= 2) {
                    for (part in parts) {
                        val normPart = normalizePhrase(part)
                        if (normPart.length >= 5 && seenOnPage.add(normPart)) {
                            pagesByPhrase.getOrPut(normPart) { mutableListOf() }.add(page.pageIndex)
                        }
                    }
                }
            }
        }

        val boilerplate = HashSet<String>()
        for ((phrase, pageList) in pagesByPhrase) {
            if (pageList.size !in 3..60) continue
            val sorted = pageList.sorted()
            val gaps = (1 until sorted.size).map { sorted[it] - sorted[it - 1] }
            if (median(gaps) >= 6) {
                boilerplate.add(phrase)
            }
        }
        return boilerplate
    }

    private fun findRepeatingBoilerplateWords(analyses: List<PageAnalysis>): Set<String> {
        val pagesByWord = HashMap<String, MutableList<Int>>()
        for (page in analyses) {
            if (page.bubbleCount > 0 || page.visual.isDoubleSpread) continue
            val seenOnPage = HashSet<String>()
            for (word in page.normFullText.split(' ')) {
                if (word.length < 4 || word.all { it.isDigit() }) continue
                if (seenOnPage.add(word)) {
                    pagesByWord.getOrPut(word) { mutableListOf() }.add(page.pageIndex)
                }
            }
        }
        val out = HashSet<String>()
        for ((word, pageList) in pagesByWord) {
            if (pageList.size !in 3..60) continue
            val sorted = pageList.sorted()
            val gaps = (1 until sorted.size).map { sorted[it] - sorted[it - 1] }
            if (median(gaps) >= 6) {
                out.add(word)
            }
        }
        return out
    }

    private fun findVisualTemplatePages(analyses: List<PageAnalysis>, totalPages: Int): Set<Int> {
        val eligible = analyses.filter { page ->
            page.bubbleCount <= 0 &&
                !page.visual.isDoubleSpread &&
                (page.visual.solidBgRatio >= 0.38f || page.panelCount <= 2)
        }
        if (eligible.size < 3) return emptySet()

        val backZoneStart = (totalPages * 0.86f).toInt()
        val visited = BooleanArray(eligible.size)
        val templatePages = HashSet<Int>()

        for (i in eligible.indices) {
            if (visited[i]) continue
            val cluster = mutableListOf(i)
            visited[i] = true
            val fpI = eligible[i].visual.fingerprint

            for (j in (i + 1) until eligible.size) {
                if (visited[j]) continue
                val sim = fingerprintSimilarity(fpI, eligible[j].visual.fingerprint)
                if (sim >= 0.86f) {
                    cluster.add(j)
                    visited[j] = true
                }
            }

            if (cluster.size in 3..60) {
                val pagesWithText = cluster.count { eligible[it].rawText.length >= 3 }
                val indices = cluster.map { eligible[it].pageIndex }.sorted()
                val mainBodyIndices = indices.filter { it < backZoneStart }
                val gaps = (1 until indices.size).map { indices[it] - indices[it - 1] }
                if (pagesWithText >= max(2, cluster.size / 2) &&
                    mainBodyIndices.size >= 2 &&
                    median(gaps) >= 7
                ) {
                    templatePages.addAll(indices)
                }
            }
        }

        return templatePages
    }

    private fun fingerprintSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var diffSum = 0f
        for (i in a.indices) {
            diffSum += abs(a[i] - b[i])
        }
        return 1f - (diffSum / a.size.toFloat())
    }

    private fun evaluatePageAnalysis(
        analysis: PageAnalysis,
        totalPages: Int,
        titleKeywords: Set<String>,
        boilerplatePhrases: Set<String>,
        boilerplateWords: Set<String>,
        visualTemplatePages: Set<Int>,
        signals: MutableMap<Int, CandidateSignal>,
    ) {
        val pageIndex = analysis.pageIndex
        val rawText = analysis.rawText
        val lowerText = rawText.lowercase(Locale.ROOT)
        val bubbleCount = analysis.bubbleCount
        val visual = analysis.visual
        val lines = analysis.lines

        if (rawText.isNotBlank() && END_OF_ISSUE_REGEX.containsMatchIn(rawText) && pageIndex + 1 < totalPages) {
            val nextSig = signals.getOrPut(pageIndex + 1) { CandidateSignal(pageIndex + 1) }
            nextSig.score += 4.0f
        }

        val sig = signals.getOrPut(pageIndex) { CandidateSignal(pageIndex) }

        // A. Cross-page repeating template signals
        val boilerplateHits = if (bubbleCount <= 0 && !visual.isDoubleSpread) {
            countBoilerplateHits(lines, boilerplatePhrases)
        } else {
            0
        }
        val inVisualTemplate = pageIndex in visualTemplatePages
        if (boilerplateHits >= 1 || inVisualTemplate) {
            var templateScore = 0f
            if (boilerplateHits >= 2) templateScore += 5.5f
            else if (boilerplateHits == 1) templateScore += 4.5f
            if (inVisualTemplate) templateScore += 4.5f
            sig.score += templateScore
            sig.isTemplateOpener = true
            if (sig.title == null) {
                sig.title = extractUniqueTitleFromTemplatePage(lines, boilerplatePhrases, boilerplateWords)
            }
        }

        // B. Quoted centered display title ANYWHERE on a 0-bubble page with solid/dark/light band
        // (catches BOTH white Hickman Avengers "SUPERGUARDIAN" AND half-art/half-black New Avengers "WORLD EATER"!)
        val hasSolidTitleZone = bubbleCount == 0 &&
            !visual.isDoubleSpread &&
            (visual.darkRatio >= 0.35f || visual.whiteRatio >= 0.40f)
        if (hasSolidTitleZone && lines.isNotEmpty()) {
            val quotedTitle = findQuotedDisplayTitle(lines, boilerplatePhrases, boilerplateWords)
            if (quotedTitle != null) {
                sig.score += 4.5f
                sig.isTemplateOpener = true
                if (sig.title == null) sig.title = quotedTitle
            } else if (visual.uniformBorderRatio >= 0.70f && analysis.panelCount in 0..2 && !sig.isTemplateOpener) {
                val largeCenteredTitle = findLargeCenteredTitle(lines, boilerplatePhrases, boilerplateWords)
                if (largeCenteredTitle != null) {
                    sig.score += 3.5f
                    if (sig.title == null) sig.title = largeCenteredTitle
                }
            }
        }

        // C. Explicit Chapter / Issue / Part header
        val chapterMatch = EXPLICIT_CHAPTER_REGEX.find(rawText)
        val specialMatch = SPECIAL_SECTION_REGEX.find(rawText)
        if (chapterMatch != null && (bubbleCount <= 1 || hasSolidTitleZone)) {
            sig.score += 5.0f
            sig.isExplicitMarker = true
            val matchedLine = lines.firstOrNull { it.text.contains(chapterMatch.value, ignoreCase = true) }?.text
            if (sig.title == null || !sig.isTemplateOpener) {
                sig.title = cleanOcrTitle(matchedLine ?: chapterMatch.value)
            }
        } else if (specialMatch != null && (bubbleCount <= 1 || hasSolidTitleZone)) {
            sig.score += 4.5f
            sig.isExplicitMarker = true
            if (sig.title == null) {
                sig.title = cleanOcrTitle(specialMatch.value)
            }
        }

        // D. Recap / Credits page
        val hasRecap = RECAP_REGEX.containsMatchIn(rawText)
        val creditHits = CREDIT_MARKERS.count { marker -> lowerText.contains(marker) }
        if (hasRecap || creditHits >= 2) {
            val isIndiciaPage = pageIndex in 1..4 && COLLECTING_REGEX.containsMatchIn(rawText)
            if (!isIndiciaPage) {
                sig.score += if (hasRecap && creditHits >= 1) 5.5f else 4.5f
                sig.isRecapOrCredits = true
                if (sig.title == null) {
                    sig.title = extractSubtitleFromRecap(lines, titleKeywords, boilerplatePhrases, boilerplateWords)
                }
            }
        }

        // E. Issue Cover page detection
        val hasPublisherTradeDress = COVER_PUBLISHER_REGEX.containsMatchIn(rawText)
        val hasIssueHash = COVER_ISSUE_NUM_REGEX.find(rawText)
        val hasLargeTopHeader = lines.any { line ->
            val isTopArea = line.topRatio < 0.42f
            val isLargeText = line.heightRatio >= 0.040f
            val lineLower = line.text.lowercase(Locale.ROOT)
            val matchesSeries = titleKeywords.isNotEmpty() && titleKeywords.any { kw -> lineLower.contains(kw) }
            isTopArea && isLargeText && (matchesSeries || hasPublisherTradeDress || hasIssueHash != null)
        }

        if (bubbleCount == 0 && !visual.isDoubleSpread && analysis.panelCount <= 2) {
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
    }

    private fun countBoilerplateHits(lines: List<OcrLineInfo>, boilerplate: Set<String>): Int {
        if (boilerplate.isEmpty()) return 0
        var hits = 0
        val matched = HashSet<String>()
        for (line in lines) {
            if (line.normText in boilerplate && matched.add(line.normText)) {
                hits++
            }
            val parts = line.text.split('•', '·', '|', '/', '-')
            if (parts.size >= 2) {
                for (part in parts) {
                    val normPart = normalizePhrase(part)
                    if (normPart in boilerplate && matched.add(normPart)) {
                        hits++
                    }
                }
            }
        }
        return hits
    }

    private fun extractUniqueTitleFromTemplatePage(
        lines: List<OcrLineInfo>,
        boilerplatePhrases: Set<String>,
        boilerplateWords: Set<String>,
    ): String? {
        findQuotedDisplayTitle(lines, boilerplatePhrases, boilerplateWords)?.let { return it }

        for (line in lines) {
            if (isBoilerplateOrRosterLine(line, boilerplatePhrases, boilerplateWords)) continue
            if (EXPLICIT_CHAPTER_REGEX.containsMatchIn(line.text)) {
                cleanOcrTitle(line.text)?.let { return it }
            }
        }

        return findLargeCenteredTitle(lines, boilerplatePhrases, boilerplateWords)
    }

    private fun findQuotedDisplayTitle(
        lines: List<OcrLineInfo>,
        boilerplatePhrases: Set<String>,
        boilerplateWords: Set<String>,
    ): String? {
        val candidates = lines.mapNotNull { line ->
            // Allow quoted display titles anywhere on page (upper half OR lower half like New Avengers "WORLD EATER")
            if (line.topRatio !in 0.04f..0.90f) return@mapNotNull null
            if (line.centerXRatio !in 0.20f..0.80f) return@mapNotNull null
            if (isBoilerplateOrRosterLine(line, boilerplatePhrases, boilerplateWords)) return@mapNotNull null
            val match = QUOTED_TITLE_REGEX.matchEntire(line.text.trim()) ?: return@mapNotNull null
            val title = cleanOcrTitle(match.groupValues[1]) ?: return@mapNotNull null
            line.heightRatio to title
        }
        return candidates.maxByOrNull { it.first }?.second
    }

    private fun findLargeCenteredTitle(
        lines: List<OcrLineInfo>,
        boilerplatePhrases: Set<String>,
        boilerplateWords: Set<String>,
    ): String? {
        val candidates = lines.mapNotNull { line ->
            if (line.topRatio > 0.85f) return@mapNotNull null
            if (line.heightRatio < 0.024f) return@mapNotNull null
            if (line.centerXRatio !in 0.22f..0.78f) return@mapNotNull null
            if (isBoilerplateOrRosterLine(line, boilerplatePhrases, boilerplateWords)) return@mapNotNull null
            if (line.text.length !in 3..46) return@mapNotNull null
            if (COVER_PUBLISHER_REGEX.containsMatchIn(line.text)) return@mapNotNull null
            val title = cleanOcrTitle(line.text) ?: return@mapNotNull null
            line.heightRatio to title
        }
        return candidates.maxByOrNull { it.first }?.second
    }

    private fun isBoilerplateOrRosterLine(
        line: OcrLineInfo,
        boilerplatePhrases: Set<String>,
        boilerplateWords: Set<String>,
    ): Boolean {
        // Reject character-roster lines like "FALCON - SHANG-CHI - SUNSPOT - CANNONBALL - MANIFOLD"
        val sepCount = line.text.count { it == '•' || it == '·' || it == '|' || it == '-' }
        if (sepCount >= 3) return true

        if (line.normText in boilerplatePhrases) return true

        val parts = line.text.split('•', '·', '|', '/', '-')
        if (parts.size >= 2 && boilerplatePhrases.isNotEmpty()) {
            val phraseHits = parts.count { normalizePhrase(it) in boilerplatePhrases }
            if (phraseHits >= 1 && phraseHits * 2 >= parts.size) return true
        }

        if (boilerplateWords.isNotEmpty()) {
            val words = line.normText.split(' ').filter { it.length >= 4 }
            if (words.isNotEmpty()) {
                val wordHits = words.count { it in boilerplateWords }
                if (wordHits.toFloat() / words.size.toFloat() >= 0.45f) return true
            }
        }
        return false
    }

    private fun consolidateSignalsToChapters(
        signals: Map<Int, CandidateSignal>,
        totalPages: Int,
        expectedIssueCount: Int?,
    ): List<DetectedChapter> {
        val strong = signals.values
            .filter { it.score >= 3.5f }
            .sortedBy { it.pageIndex }

        if (strong.isEmpty()) return emptyList()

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

        var merged = mergeNearbySignals(filtered, MIN_OCR_CHAPTER_SPAN)

        if (expectedIssueCount != null && merged.size > (expectedIssueCount * 1.6f).toInt().coerceAtLeast(expectedIssueCount + 3)) {
            val stricter = filtered.filter { it.score >= 4.5f || it.isTemplateOpener || it.isExplicitMarker }
            val stricterMerged = mergeNearbySignals(stricter, MIN_OCR_CHAPTER_SPAN)
            if (stricterMerged.size >= 2) {
                merged = stricterMerged
            }
        }

        if (merged.size !in 2..MAX_CHAPTERS) {
            if (merged.size == 1 && merged.first().pageIndex >= MIN_OCR_CHAPTER_SPAN) {
                // Allowed
            } else {
                return emptyList()
            }
        }

        val starts = merged.map { it.pageIndex to (it.title ?: "") }
        return buildChaptersFromStarts(starts, totalPages, ChapterEntity.SOURCE_OCR_V2)
    }

    private fun mergeNearbySignals(
        sorted: List<CandidateSignal>,
        minSpan: Int,
    ): List<CandidateSignal> {
        val merged = mutableListOf<CandidateSignal>()
        for (sig in sorted) {
            val prev = merged.lastOrNull()
            if (prev != null && sig.pageIndex - prev.pageIndex < minSpan) {
                val isCoverThenOpener = prev.isCover &&
                    (sig.isRecapOrCredits || sig.isTemplateOpener || sig.isExplicitMarker) &&
                    (sig.pageIndex - prev.pageIndex <= 3)
                if (isCoverThenOpener) {
                    prev.score = max(prev.score, sig.score) + 1.5f
                    if (sig.title != null && (prev.title == null || prev.title!!.startsWith("Issue #"))) {
                        prev.title = if (prev.title != null && prev.title!!.startsWith("Issue #") && !sig.title!!.contains("#")) {
                            "${prev.title}: ${sig.title}"
                        } else {
                            sig.title
                        }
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
                merged.add(sig.copy())
            }
        }
        return merged
    }

    private fun buildChaptersFromStarts(
        rawStarts: List<Pair<Int, String>>,
        totalPages: Int,
        source: String,
        preserveTitlesAsIs: Boolean = false,
    ): List<DetectedChapter> {
        if (rawStarts.isEmpty() || totalPages <= 0) return emptyList()
        val sorted = rawStarts
            .filter { it.first in 0 until totalPages }
            .distinctBy { it.first }
            .sortedBy { it.first }
            .toMutableList()
        if (sorted.isEmpty()) return emptyList()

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
            val resolvedTitle = when {
                rawTitle.equals("Front Matter", ignoreCase = true) ||
                    rawTitle.equals("Covers & Extras", ignoreCase = true) -> rawTitle
                rawTitle.isNotBlank() && preserveTitlesAsIs -> {
                    chapterNumber++
                    rawTitle
                }
                rawTitle.isNotBlank() -> {
                    val num = chapterNumber++
                    val alreadyNumbered = EXPLICIT_CHAPTER_REGEX.containsMatchIn(rawTitle) ||
                        rawTitle.startsWith("Issue #", ignoreCase = true) ||
                        rawTitle.startsWith("Ch.", ignoreCase = true)
                    if (alreadyNumbered) rawTitle else "Ch. $num • $rawTitle"
                }
                else -> "Chapter ${chapterNumber++}"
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

    private fun luminance(pixel: Int): Int {
        return (Color.red(pixel) * 299 + Color.green(pixel) * 587 + Color.blue(pixel) * 114) / 1000
    }

    private fun normalizePhrase(raw: String): String {
        return raw
            .uppercase(Locale.ROOT)
            .replace(Regex("""[^A-Z0-9]+"""), " ")
            .trim()
    }

    private fun extractTitleKeywords(comicTitle: String): Set<String> {
        val stopWords = setOf(
            "the", "and", "of", "by", "vol", "volume", "complete", "collection",
            "omnibus", "book", "tpb", "hc", "digital", "empire", "v01", "v02", "v03",
            "v04", "v05", "v1", "v2", "v3", "v4", "v5", "issue", "issues", "annual",
        )
        return comicTitle
            .lowercase(Locale.ROOT)
            .split(Regex("""[^a-z0-9]+"""))
            .filter { it.length >= 4 && it !in stopWords && !it.all { c -> c.isDigit() } }
            .toSet()
    }

    private fun extractSubtitleFromRecap(
        lines: List<OcrLineInfo>,
        titleKeywords: Set<String>,
        boilerplatePhrases: Set<String>,
        boilerplateWords: Set<String>,
    ): String? {
        for (line in lines) {
            if (line.topRatio > 0.55f) continue
            val text = line.text.trim()
            if (text.length !in 4..48) continue
            if (isBoilerplateOrRosterLine(line, boilerplatePhrases, boilerplateWords)) continue
            if (EXPLICIT_CHAPTER_REGEX.containsMatchIn(text)) {
                return cleanOcrTitle(text)
            }
            findQuotedDisplayTitle(listOf(line), boilerplatePhrases, boilerplateWords)?.let { return it }
            if (COVER_ISSUE_NUM_REGEX.containsMatchIn(text) &&
                titleKeywords.any { text.lowercase(Locale.ROOT).contains(it) }
            ) {
                return cleanOcrTitle(text)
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
            .trim(' ', '-', ':', '.', '"')
        if (cleaned.length < 3) return null
        val letterOrDigitRatio = cleaned.count { it.isLetterOrDigit() }.toFloat() / cleaned.length.toFloat()
        if (letterOrDigitRatio < 0.55f) return null
        val truncated = cleaned.take(42).trim()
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

    private val TITLE_STOP_WORDS = setOf(
        "THE", "AND", "OF", "IN", "TO", "A", "AN", "FOR", "ON", "AT", "BY", "FROM", "PART", "CHAPTER",
    )
}
