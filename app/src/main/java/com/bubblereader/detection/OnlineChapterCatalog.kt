package com.bubblereader.detection

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class OnlineChapterEntry(
    val issueLabel: String,
    val storyTitle: String,
    val searchAliases: List<String>,
) {
    val displayTitle: String
        get() = when {
            issueLabel.isNotBlank() && storyTitle.isNotBlank() -> "$issueLabel • $storyTitle"
            storyTitle.isNotBlank() -> storyTitle
            else -> issueLabel
        }
}

object OnlineChapterCatalog {
    private const val TAG = "OnlineChapterCatalog"
    private const val CONNECT_TIMEOUT_MS = 7000
    private const val READ_TIMEOUT_MS = 9000
    private const val USER_AGENT = "BubbleReader/2.4 (Android Comic Reader)"

    private const val MARVEL_API = "https://marvel.fandom.com/api.php"
    private const val DC_API = "https://dc.fandom.com/api.php"
    private const val IMAGE_API = "https://imagecomics.fandom.com/api.php"

    private val BRACKET_TAG_REGEX = Regex("""[\(\[\{][^)\]\}]*[\)\]\}]""")
    private val VOLUME_NUM_REGEX = Regex("""(?i)(?:\b(?:vol\.?|volume|book|tpb|tome)\s*0*(\d{1,3})\b|\bv0*(\d{1,3})\b)""")
    private val REPRINT_OF_REGEX = Regex("""\|\s*ReprintOf(\d+)\s*=\s*([^\n]+)""")
    private val STORY_TITLE_REGEX = Regex("""\|\s*StoryTitle(\d+)\s*=\s*([^\n]+)""")
    private val CL_TEMPLATE_REGEX = Regex("""\{\{\s*(?:cl|r)\s*\|\s*([^|}]+)(?:\|[^}]*)?\}\}""", RegexOption.IGNORE_CASE)
    private val WIKI_LINK_REGEX = Regex("""\[\[(?:[^|\]]+\|)?([^\]]+)\]\]""")
    private val WIKI_TEMPLATE_REGEX = Regex("""\{\{[^}]*\}\}""")
    private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
    private val ISSUE_PAGE_FORMAT_REGEX = Regex("""^(.+?)\s+Vol\s+(\d+)\s+([0-9A-Za-z.\-]+)$""")

    private val DC_HINT_KEYWORDS = setOf(
        "batman", "superman", "justice league", "wonder woman", "flash", "green lantern",
        "aquaman", "nightwing", "detective comics", "action comics", "sandman", "watchmen",
        "swamp thing", "hellblazer", "teen titans", "harley quinn", "gotham", "joker",
    )
    private val MARVEL_HINT_KEYWORDS = setOf(
        "avengers", "x-men", "spider-man", "spiderman", "fantastic four", "daredevil",
        "thor", "iron man", "captain america", "hulk", "wolverine", "deadpool", "venom",
        "guardians", "shield", "secret wars", "infinity", "civil war", "hickman", "bendis",
        "moon knight", "doctor strange", "black panther", "miles morales", "ultimate",
        "punisher", "silver surfer", "eternals", "inhumans", "thanos", "marvel",
    )

    private data class ParsedQuery(
        val cleanBaseTitle: String,
        val volumeNumber: Int?,
        val yearHint: Int?,
    )

    suspend fun lookup(comicTitle: String): List<OnlineChapterEntry> = withContext(Dispatchers.IO) {
        val parsed = parseComicTitle(comicTitle)
        if (parsed.cleanBaseTitle.length < 3) return@withContext emptyList()

        val lower = parsed.cleanBaseTitle.lowercase(Locale.ROOT)
        val wikiOrder = when {
            DC_HINT_KEYWORDS.any { lower.contains(it) } -> listOf(DC_API, MARVEL_API, IMAGE_API)
            MARVEL_HINT_KEYWORDS.any { lower.contains(it) } -> listOf(MARVEL_API, DC_API, IMAGE_API)
            else -> listOf(MARVEL_API, DC_API, IMAGE_API)
        }

        for (apiUrl in wikiOrder) {
            currentCoroutineContext().ensureActive()
            val found = try {
                lookupOnFandomWiki(apiUrl, parsed)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Lookup failed on $apiUrl: ${t.message}")
                emptyList()
            }
            if (found.size >= 2) {
                Log.i(TAG, "Online lookup on $apiUrl returned ${found.size} chapters for '${parsed.cleanBaseTitle}' vol=${parsed.volumeNumber}")
                return@withContext found
            }
        }

        emptyList()
    }

    private fun parseComicTitle(rawTitle: String): ParsedQuery {
        val yearMatch = Regex("""\b(19\d{2}|20\d{2})\b""").find(rawTitle)
        val yearHint = yearMatch?.groupValues?.get(1)?.toIntOrNull()

        val noTags = BRACKET_TAG_REGEX.replace(rawTitle, " ")
            .replace('_', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()

        val volMatch = VOLUME_NUM_REGEX.find(noTags)
        val volumeNum = volMatch?.let { m ->
            (m.groupValues[1].ifBlank { m.groupValues[2] }).toIntOrNull()
        }

        val cleanBase = (if (volMatch != null) noTags.removeRange(volMatch.range) else noTags)
            .replace(Regex("""\s*[-–—:]\s*$"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '-', ':', '.')

        return ParsedQuery(
            cleanBaseTitle = cleanBase,
            volumeNumber = volumeNum,
            yearHint = yearHint,
        )
    }

    private suspend fun lookupOnFandomWiki(
        apiBaseUrl: String,
        query: ParsedQuery,
    ): List<OnlineChapterEntry> {
        val searchTerms = buildList {
            val vol = query.volumeNumber
            if (vol != null) {
                add("${query.cleanBaseTitle} Vol 1 $vol")
                add("${query.cleanBaseTitle} $vol")
            }
            add(query.cleanBaseTitle)
        }.distinct()

        var bestPageTitle: String? = null
        var bestScore = -1f

        for (term in searchTerms) {
            currentCoroutineContext().ensureActive()
            val candidates = searchFandomTitles(apiBaseUrl, term)
            for (cand in candidates) {
                val score = scoreVolumeCandidate(cand, query)
                if (score > bestScore) {
                    bestScore = score
                    bestPageTitle = cand
                }
            }
            if (bestScore >= 10f) break
        }

        val volumePageTitle = bestPageTitle?.takeIf { bestScore >= 4.5f } ?: return emptyList()
        Log.i(TAG, "Selected Fandom page '$volumePageTitle' (score=$bestScore) on $apiBaseUrl")

        // Fetch volume page wikitext + categories
        val volQueryUrl = buildString {
            append(apiBaseUrl)
            append("?action=query&format=json&formatversion=2&redirects=1")
            append("&prop=revisions|categories&rvprop=content&rvslots=main&cllimit=200")
            append("&titles=").append(urlEncode(volumePageTitle))
        }
        val volJson = fetchJson(volQueryUrl) ?: return emptyList()
        val pages = volJson.optJSONObject("query")?.optJSONArray("pages") ?: return emptyList()
        if (pages.length() == 0) return emptyList()
        val volPage = pages.optJSONObject(0) ?: return emptyList()
        if (volPage.optBoolean("missing", false)) return emptyList()

        val wikitext = extractWikitext(volPage)
        val issuePageTitles = extractCollectedIssueTitles(volPage, wikitext)
        if (issuePageTitles.size < 2) return emptyList()

        // Batch-fetch StoryTitle1 for every collected issue (up to 50 per MediaWiki batch request)
        val storyTitlesByPage = HashMap<String, String>()
        for (batch in issuePageTitles.chunked(40)) {
            currentCoroutineContext().ensureActive()
            val batchUrl = buildString {
                append(apiBaseUrl)
                append("?action=query&format=json&formatversion=2&redirects=1")
                append("&prop=revisions&rvprop=content&rvslots=main")
                append("&titles=").append(urlEncode(batch.joinToString("|")))
            }
            val batchJson = fetchJson(batchUrl) ?: continue
            val queryObj = batchJson.optJSONObject("query") ?: continue

            // Map normalized/redirected titles back to original keys
            val aliasToCanonical = HashMap<String, String>()
            val normArr = queryObj.optJSONArray("normalized")
            if (normArr != null) {
                for (i in 0 until normArr.length()) {
                    val obj = normArr.optJSONObject(i) ?: continue
                    aliasToCanonical[obj.optString("to")] = obj.optString("from")
                }
            }
            val redirArr = queryObj.optJSONArray("redirects")
            if (redirArr != null) {
                for (i in 0 until redirArr.length()) {
                    val obj = redirArr.optJSONObject(i) ?: continue
                    val from = obj.optString("from")
                    val orig = aliasToCanonical[from] ?: from
                    aliasToCanonical[obj.optString("to")] = orig
                }
            }

            val issuePages = queryObj.optJSONArray("pages") ?: continue
            for (i in 0 until issuePages.length()) {
                val pObj = issuePages.optJSONObject(i) ?: continue
                val title = pObj.optString("title")
                val content = extractWikitext(pObj)
                val storyTitle = extractFirstStoryTitle(content)
                if (storyTitle.isNotBlank()) {
                    storyTitlesByPage[title] = storyTitle
                    aliasToCanonical[title]?.let { orig -> storyTitlesByPage[orig] = storyTitle }
                }
            }
        }

        return issuePageTitles.map { pageTitle ->
            val issueLabel = formatIssueLabel(pageTitle)
            val rawStory = storyTitlesByPage[pageTitle].orEmpty()
            val cleanStory = cleanWikiText(rawStory)
            val aliases = buildSearchAliases(cleanStory)
            OnlineChapterEntry(
                issueLabel = issueLabel,
                storyTitle = cleanStory,
                searchAliases = aliases,
            )
        }
    }

    private fun searchFandomTitles(apiBaseUrl: String, searchTerm: String): List<String> {
        val url = "$apiBaseUrl?action=query&format=json&formatversion=2&list=search&srlimit=8&srsearch=${urlEncode(searchTerm)}"
        val json = fetchJson(url) ?: return emptyList()
        val results = json.optJSONObject("query")?.optJSONArray("search") ?: return emptyList()
        val out = ArrayList<String>(results.length())
        for (i in 0 until results.length()) {
            val title = results.optJSONObject(i)?.optString("title").orEmpty()
            if (title.isNotBlank() && !title.contains("/")) {
                out.add(title)
            }
        }
        return out
    }

    private fun scoreVolumeCandidate(candidateTitle: String, query: ParsedQuery): Float {
        val candLower = candidateTitle.lowercase(Locale.ROOT)
        val baseTokens = query.cleanBaseTitle
            .lowercase(Locale.ROOT)
            .split(Regex("""[^a-z0-9]+"""))
            .filter { it.length >= 2 }
        if (baseTokens.isEmpty()) return 0f

        val matchedTokens = baseTokens.count { token -> candLower.contains(token) }
        val tokenRatio = matchedTokens.toFloat() / baseTokens.size.toFloat()
        if (tokenRatio < 0.6f) return 0f

        var score = tokenRatio * 8f

        // Strongly prefer matching volume/issue number (e.g., "... Vol 1 1" for Vol. 1, "... Vol 1 4" for Vol. 4)
        val vol = query.volumeNumber
        if (vol != null) {
            val trailingNum = Regex("""\b(\d{1,3})$""").find(candLower)?.groupValues?.get(1)?.toIntOrNull()
            val explicitVolNum = Regex("""\bvol\.?\s*(\d{1,3})\b""").find(candLower)?.groupValues?.get(1)?.toIntOrNull()
            when {
                trailingNum == vol -> score += 4.5f
                explicitVolNum == vol && trailingNum == null -> score += 2.5f
                trailingNum != null && trailingNum != vol -> score -= 4.0f
            }
        }

        // Penalize Omnibus vs Complete Collection mismatch
        val queryIsOmnibus = query.cleanBaseTitle.contains("omnibus", ignoreCase = true)
        val candIsOmnibus = candLower.contains("omnibus")
        if (queryIsOmnibus != candIsOmnibus) {
            score -= 2.5f
        }

        // Slight penalty for bare volume overview page (no trailing issue number) when we want a specific issue/volume entry
        if (query.volumeNumber != null && !Regex("""\b\d+$""").containsMatchIn(candLower)) {
            score -= 1.0f
        }

        return score
    }

    private fun extractCollectedIssueTitles(volPage: JSONObject, wikitext: String): List<String> {
        // 1. Prefer ReprintOf1..N in wikitext (preserves exact collection order!)
        val reprintMatches = REPRINT_OF_REGEX.findAll(wikitext)
            .mapNotNull { m ->
                val idx = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                val target = cleanWikiTarget(m.groupValues[2])
                if (target.isNotBlank()) idx to target else null
            }
            .sortedBy { it.first }
            .map { it.second }
            .distinct()
            .toList()

        if (reprintMatches.size >= 2) {
            return reprintMatches
        }

        // 2. Fallback: Fandom categories "<Issue Page>/Reprints"
        val categories = volPage.optJSONArray("categories")
        val fromCategories = mutableListOf<String>()
        if (categories != null) {
            for (i in 0 until categories.length()) {
                val catTitle = categories.optJSONObject(i)?.optString("title").orEmpty()
                val stripped = catTitle.removePrefix("Category:")
                if (stripped.endsWith("/Reprints", ignoreCase = true)) {
                    val issuePage = stripped.removeSuffix("/Reprints").trim()
                    if (issuePage.isNotBlank()) {
                        fromCategories.add(issuePage)
                    }
                }
            }
        }
        return fromCategories.distinct()
    }

    private fun extractWikitext(pageObj: JSONObject): String {
        val revisions = pageObj.optJSONArray("revisions") ?: return ""
        val firstRev = revisions.optJSONObject(0) ?: return ""
        return firstRev.optJSONObject("slots")?.optJSONObject("main")?.optString("content")
            ?: firstRev.optString("content")
            ?: ""
    }

    private fun extractFirstStoryTitle(wikitext: String): String {
        if (wikitext.isBlank()) return ""
        val matches = STORY_TITLE_REGEX.findAll(wikitext)
            .mapNotNull { m ->
                val idx = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                val value = m.groupValues[2].trim()
                if (value.isNotBlank()) idx to value else null
            }
            .sortedBy { it.first }
            .toList()
        return matches.firstOrNull()?.second.orEmpty()
    }

    private fun cleanWikiTarget(raw: String): String {
        var text = CL_TEMPLATE_REGEX.replace(raw, "$1")
        text = WIKI_LINK_REGEX.replace(text, "$1")
        text = HTML_TAG_REGEX.replace(text, "")
        text = text.substringBefore("#")
            .substringBefore("}}")
            .substringBefore("|")
            .trim()
        return if (text.contains('{') || text.contains('}')) "" else text
    }

    private fun cleanWikiText(raw: String): String {
        var text = CL_TEMPLATE_REGEX.replace(raw, "$1")
        text = WIKI_TEMPLATE_REGEX.replace(text, "")
        text = WIKI_LINK_REGEX.replace(text, "$1")
        text = HTML_TAG_REGEX.replace(text, "")
        text = text.substringBefore("}}")
        text = text.replace("'''", "").replace("''", "")
        text = text.replace(Regex("""\s+"""), " ")
        return text.trim(' ', '"', '\'', '“', '”', '‘', '’')
    }

    private fun formatIssueLabel(pageTitle: String): String {
        val m = ISSUE_PAGE_FORMAT_REGEX.matchEntire(pageTitle.trim())
        return if (m != null) {
            val series = m.groupValues[1].trim()
            val issueNum = m.groupValues[3].trim()
            "$series #$issueNum"
        } else {
            pageTitle.trim()
        }
    }

    private fun buildSearchAliases(storyTitle: String): List<String> {
        if (storyTitle.isBlank()) return emptyList()
        val aliases = LinkedHashSet<String>()
        aliases.add(storyTitle)

        // If title has a colon (e.g. "The Avengers: Avengers World" or "Bobby and Sam in Mojoworld, Part 2: Mojo Makes a Deal"),
        // also index the part after the last colon as an alias!
        val afterColon = storyTitle.substringAfterLast(':', "").trim()
        if (afterColon.length >= 4) {
            aliases.add(afterColon)
        }
        val beforeColon = storyTitle.substringBefore(':', "").trim()
        if (beforeColon.length >= 4 && !beforeColon.equals("The Avengers", ignoreCase = true)) {
            aliases.add(beforeColon)
        }
        // Strip leading "Part N:" / "Chapter N:" prefixes
        val withoutPart = storyTitle
            .replace(Regex("""(?i)^.*?\b(?:part|chapter)\s+(?:\d+|one|two|three|four|five|six|seven|eight|nine|ten)\s*[:\-–—]\s*"""), "")
            .trim()
        if (withoutPart.length >= 4) {
            aliases.add(withoutPart)
        }

        return aliases.filter { it.length >= 3 }
    }

    private fun fetchJson(urlString: String): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode !in 200..299) {
                return null
            }
            val body = BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { it.readText() }
            JSONObject(body)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.d(TAG, "HTTP fetch failed for $urlString: ${t.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun urlEncode(value: String): String = URLEncoder.encode(value, "UTF-8")
}
