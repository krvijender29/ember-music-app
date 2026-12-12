package com.example.ember.engine

/**
 * Cleans noisy YouTube/YouTube Music titles and channel names into structured metadata
 * for high-accuracy stream fallback matching and multi-provider lyrics lookup.
 * Adapted cleanly from Echo Music's MetadataCleaner / CleanerRules.
 */
object MetadataCleaner {

    enum class VersionType {
        REMIX,
        LIVE,
        ACOUSTIC,
        REMASTER,
        INSTRUMENTAL,
        COVER,
        RADIO_EDIT,
        EXTENDED,
        SLOWED,
        SPED_UP
    }

    data class CleanedMetadata(
        val rawTitle: String,
        val rawArtist: String,
        val cleanTitle: String,
        val primaryArtist: String,
        val cleanArtist: String,
        val featuredArtists: List<String>,
        val version: VersionType? = null,
        val versionTag: String? = null
    )

    private val JUNK_BRACKET_PATTERNS = listOf(
        Regex("""\b(official\s+music\s+video|official\s+video|official\s+audio|music\s+video|lyric\s+video|lyrics\s+video|official\s+visualizer|visualizer|lyric|lyrics|audio\s+only|video\s+official|mv|pv|hd|hq|4k|1080p|720p|60fps|uhd|8k)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(full\s+song|full\s+audio|full\s+video|lyrical|status|whatsapp)\b""", RegexOption.IGNORE_CASE)
    )

    private val TRAILING_JUNK_REGEX = Regex(
        """\s*(?:\||//|-)\s*(official.*|music\s+video.*|lyric.*|visualizer.*|4k.*|hd.*|audio.*|full\s+video.*)$""",
        RegexOption.IGNORE_CASE
    )

    private val VERSION_PATTERNS = listOf(
        Regex("""\b(remix|flip|bootleg|vip|re-edit|club\s+mix|dub)\b""", RegexOption.IGNORE_CASE) to VersionType.REMIX,
        Regex("""\b(live|session|unplugged|in\s+concert)\b""", RegexOption.IGNORE_CASE) to VersionType.LIVE,
        Regex("""\b(acoustic|orchestral|symphonic)\b""", RegexOption.IGNORE_CASE) to VersionType.ACOUSTIC,
        Regex("""\b(remaster|remastered|deluxe|anniversary)\b""", RegexOption.IGNORE_CASE) to VersionType.REMASTER,
        Regex("""\b(instrumental|karaoke)\b""", RegexOption.IGNORE_CASE) to VersionType.INSTRUMENTAL,
        Regex("""\b(cover)\b""", RegexOption.IGNORE_CASE) to VersionType.COVER,
        Regex("""\b(radio\s+edit|edit)\b""", RegexOption.IGNORE_CASE) to VersionType.RADIO_EDIT,
        Regex("""\b(extended|extended\s+mix)\b""", RegexOption.IGNORE_CASE) to VersionType.EXTENDED,
        Regex("""\b(slowed|slowed\s*\+\s*reverb|lofi|lo-fi|reverb)\b""", RegexOption.IGNORE_CASE) to VersionType.SLOWED,
        Regex("""\b(sped\s*up|nightcore)\b""", RegexOption.IGNORE_CASE) to VersionType.SPED_UP
    )

    private val FEAT_BRACKET_REGEX = Regex("""^(?:feat\.?|ft\.?|featuring|with)\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val INLINE_FEAT_REGEX = Regex("""(?:\s+|^)(?:feat\.?|ft\.?|featuring)\s+([^()\[\]\-|]+)""", RegexOption.IGNORE_CASE)
    private val BRACKET_REGEX = Regex("""(\(([^()]*)\)|\[([^\[\]]*)\]|【([^【】]*)】|「([^「」]*)」)""")
    private val ARTIST_SPLIT_REGEX = Regex("""\s*(?:&|,|\bfeat\.?\b|\bft\.?\b|\bfeaturing\b|\band\b|\bx\b|·|/)\s*""", RegexOption.IGNORE_CASE)

    fun clean(rawTitle: String, rawArtist: String = ""): CleanedMetadata {
        val sanitizedTitle = sanitizeUnicode(rawTitle)
        val sanitizedArtist = sanitizeUnicode(rawArtist)

        var currentTitle = sanitizedTitle
        var currentArtist = scrubChannelJunk(sanitizedArtist)

        // Split "Artist - Title" prefix if present and right side isn't just noise/version
        val dashParts = currentTitle.split(Regex("""\s+[-–—]\s+"""))
        if (dashParts.size >= 2) {
            val left = dashParts[0].trim()
            val right = dashParts.drop(1).joinToString(" - ").trim()
            val rightIsNoise = right.isBlank() ||
                right.startsWith("(") ||
                right.startsWith("[") ||
                JUNK_BRACKET_PATTERNS.any { it.containsMatchIn(right) && it.replace(right, "").trim().isBlank() }
            if (!rightIsNoise && left.isNotBlank()) {
                val matchesKnownArtist = currentArtist.isBlank() ||
                    left.contains(currentArtist, ignoreCase = true) ||
                    currentArtist.contains(left, ignoreCase = true)
                if (matchesKnownArtist) {
                    currentTitle = right
                    if (currentArtist.isBlank()) currentArtist = scrubChannelJunk(left)
                }
            }
        }

        // Remove trailing "| ..." / "// ..." / "- Official Video" and hashtags
        currentTitle = currentTitle.replace(Regex("""\s*#\S+"""), "").trim()
        currentTitle = TRAILING_JUNK_REGEX.replace(currentTitle, "").trim()

        val featured = mutableListOf<String>()
        var versionType: VersionType? = null
        var versionTag: String? = null

        val bracketMatches = BRACKET_REGEX.findAll(currentTitle).toList()
        for (m in bracketMatches) {
            val full = m.value
            val inner = (m.groups[2]?.value ?: m.groups[3]?.value ?: m.groups[4]?.value ?: m.groups[5]?.value ?: "").trim()
            if (inner.isBlank()) {
                currentTitle = currentTitle.replaceFirst(full, " ")
                continue
            }

            val featMatch = FEAT_BRACKET_REGEX.find(inner)
            if (featMatch != null) {
                featured.addAll(splitArtistsList(featMatch.groupValues[1]))
                currentTitle = currentTitle.replaceFirst(full, " ")
                continue
            }

            val verMatch = VERSION_PATTERNS.firstOrNull { (regex, _) -> regex.containsMatchIn(inner) }
            if (verMatch != null) {
                if (versionType == null) {
                    versionType = verMatch.second
                    versionTag = inner
                }
                currentTitle = currentTitle.replaceFirst(full, " ")
                continue
            }

            if (JUNK_BRACKET_PATTERNS.any { it.containsMatchIn(inner) }) {
                currentTitle = currentTitle.replaceFirst(full, " ")
            }
        }

        val inlineFeat = INLINE_FEAT_REGEX.find(currentTitle)
        if (inlineFeat != null) {
            featured.addAll(splitArtistsList(inlineFeat.groupValues[1]))
            currentTitle = currentTitle.removeRange(inlineFeat.range).trim()
        }

        // Also check inline trailing version words when unbracketed like "Starboy - Remix"
        val cleanedArtistParts = splitArtistsList(currentArtist)
        val primaryArtist = cleanedArtistParts.firstOrNull().orEmpty().ifBlank { currentArtist }
        if (cleanedArtistParts.size > 1) {
            featured.addAll(cleanedArtistParts.drop(1))
        }

        val finalTitle = currentTitle
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trimEnd('-', '–', '—', '|', '/', ',')
            .trim()
            .ifBlank { sanitizedTitle }

        return CleanedMetadata(
            rawTitle = rawTitle,
            rawArtist = rawArtist,
            cleanTitle = finalTitle,
            primaryArtist = primaryArtist,
            cleanArtist = currentArtist.ifBlank { primaryArtist },
            featuredArtists = featured.distinct().filter {
                it.isNotBlank() && !it.equals(primaryArtist, ignoreCase = true)
            },
            version = versionType,
            versionTag = versionTag
        )
    }

    fun scrubChannelJunk(rawArtist: String): String {
        var cleaned = rawArtist.trim()
        cleaned = cleaned.replace(Regex("""\s*-\s*Topic$""", RegexOption.IGNORE_CASE), "")
        if (cleaned.endsWith("VEVO", ignoreCase = true) && cleaned.length > 4) {
            val base = cleaned.dropLast(4).trim()
            cleaned = if (!base.contains(" ") && !base.all { it.isUpperCase() } && !base.all { it.isLowerCase() }) {
                base.replace(Regex("""(?<=[a-z])(?=[A-Z])"""), " ")
            } else {
                base
            }
        }
        cleaned = cleaned.replace(Regex("""\s+(Official|Records|Music)$""", RegexOption.IGNORE_CASE), "")
        return cleaned.trim()
    }

    fun splitArtistsList(rawArtists: String): List<String> {
        if (rawArtists.isBlank()) return emptyList()
        return ARTIST_SPLIT_REGEX.split(rawArtists)
            .map { scrubChannelJunk(it).trim() }
            .filter { it.isNotBlank() }
    }

    /**
     * Normalized string comparison helper for verifying third-party stream/lyrics matches.
     */
    fun similarityScore(a: String, b: String): Double {
        val tokensA = tokenize(a)
        val tokensB = tokenize(b)
        if (tokensA.isEmpty() || tokensB.isEmpty()) return 0.0
        val overlap = tokensA.intersect(tokensB).size.toDouble()
        return overlap / maxOf(tokensA.size, tokensB.size).toDouble()
    }

    private fun tokenize(text: String): Set<String> {
        return text.lowercase()
            .replace(Regex("""[^\p{L}\p{N}\s]"""), " ")
            .split(Regex("""\s+"""))
            .filter { it.length > 1 }
            .toSet()
    }

    private fun sanitizeUnicode(input: String): String {
        return input
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("""[‘’´`]"""), "'")
            .replace(Regex("""[“”]"""), "\"")
            .trim()
    }
}
