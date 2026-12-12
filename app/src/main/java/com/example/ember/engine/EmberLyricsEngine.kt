package com.example.ember.engine

import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs

/**
 * Echo Music-inspired multi-provider synced lyrics waterfall for EMBER:
 * 1) LRCLIB exact + relaxed search (with MetadataCleaner)
 * 2) YouLyPlus / LyricsPlus mirrors (line/word synced)
 * 3) KuGou LRC search + download
 * 4) YouTube embedded closed-caption transcript fallback
 */
object EmberLyricsEngine {

    private const val TAG = "EmberLyricsEngine"

    data class LyricsLookupResult(
        val syncedLrc: String?,
        val plainLyrics: String?,
        val provider: String,
        val songWriters: List<String> = emptyList()
    )

    data class ParsedLrcLine(
        val timeMs: Long,
        val text: String
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val cache = ConcurrentHashMap<String, LyricsLookupResult>()
    private val TIMESTAMP_REGEX = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\]""")

    fun fetchLyricsWaterfall(
        rawTitle: String,
        rawArtist: String,
        durationSec: Int = 0,
        videoId: String? = null
    ): LyricsLookupResult? {
        if (rawTitle.isBlank()) return null
        val cleaned = MetadataCleaner.clean(rawTitle, rawArtist)
        val cacheKey = "${cleaned.cleanTitle.lowercase()}|${cleaned.primaryArtist.lowercase()}|${videoId.orEmpty()}"
        cache[cacheKey]?.let { return it }

        val targetTitle = cleaned.cleanTitle.ifBlank { rawTitle.trim() }
        val targetArtist = cleaned.primaryArtist.ifBlank { rawArtist.trim() }

        // Provider 1: LRCLIB multi-strategy (/api/get + /api/search with cleaned title/artist)
        fetchFromLrcLib(targetTitle, targetArtist, durationSec)?.let {
            cache[cacheKey] = it
            return it
        }

        // Provider 2: YouLyPlus / LyricsPlus
        fetchFromYouLyPlus(targetTitle, targetArtist)?.let {
            cache[cacheKey] = it
            return it
        }

        // Provider 3: KuGou Music LRC
        fetchFromKuGou(targetTitle, targetArtist, durationSec)?.let {
            cache[cacheKey] = it
            return it
        }

        // Provider 4: YouTube Caption Tracks (from resolved player response)
        if (!videoId.isNullOrBlank()) {
            fetchFromYouTubeCaptions(videoId)?.let {
                cache[cacheKey] = it
                return it
            }
        }

        return null
    }

    private fun fetchFromLrcLib(title: String, artist: String, durationSec: Int): LyricsLookupResult? {
        try {
            val encTitle = URLEncoder.encode(title, "UTF-8")
            val encArtist = URLEncoder.encode(artist, "UTF-8")

            // Exact get first when artist is present
            if (artist.isNotBlank()) {
                val durQuery = if (durationSec > 0) "&duration=$durationSec" else ""
                val getUrl = "https://lrclib.net/api/get?track_name=$encTitle&artist_name=$encArtist$durQuery"
                executeGet(getUrl)?.let { body ->
                    if (body.trimStart().startsWith("{")) {
                        val obj = JSONObject(body)
                        val synced = obj.optString("syncedLyrics", "").takeIf { it.isNotBlank() && it != "null" }
                        val plain = obj.optString("plainLyrics", "").takeIf { it.isNotBlank() && it != "null" }
                        if (synced != null || plain != null) {
                            return LyricsLookupResult(synced, plain, "LRCLIB")
                        }
                    }
                }
            }

            // Relaxed search fallback (fixes slight punctuation, remaster, featuring mismatches)
            val searchUrl = if (artist.isNotBlank()) {
                "https://lrclib.net/api/search?track_name=$encTitle&artist_name=$encArtist"
            } else {
                "https://lrclib.net/api/search?q=$encTitle"
            }
            val arrStr = executeGet(searchUrl) ?: return null
            if (!arrStr.trimStart().startsWith("[")) return null
            val arr = JSONArray(arrStr)
            if (arr.length() == 0 && artist.isNotBlank()) {
                // Retry title-only query
                val broadStr = executeGet("https://lrclib.net/api/search?q=$encTitle%20$encArtist")
                if (broadStr != null && broadStr.trimStart().startsWith("[")) {
                    return pickBestLrcLibCandidate(JSONArray(broadStr), title, artist, durationSec)
                }
                return null
            }
            return pickBestLrcLibCandidate(arr, title, artist, durationSec)
        } catch (e: Exception) {
            Log.w(TAG, "LRCLIB error: ${e.message}")
            return null
        }
    }

    internal fun pickBestLrcLibCandidate(
        arr: JSONArray,
        expectedTitle: String,
        expectedArtist: String,
        durationSec: Int
    ): LyricsLookupResult? {
        var bestSynced: String? = null
        var bestPlain: String? = null
        var bestScore = Int.MIN_VALUE

        val limit = minOf(arr.length(), 10)
        for (i in 0 until limit) {
            val obj = arr.optJSONObject(i) ?: continue
            if (obj.optBoolean("instrumental", false)) continue
            val synced = obj.optString("syncedLyrics", "").takeIf { it.isNotBlank() && it != "null" }
            val plain = obj.optString("plainLyrics", "").takeIf { it.isNotBlank() && it != "null" }
            if (synced == null && plain == null) continue

            val trackName = obj.optString("trackName", "")
            val artistName = obj.optString("artistName", "")
            val candDur = obj.optDouble("duration", 0.0).toInt()

            val titleSim = MetadataCleaner.similarityScore(expectedTitle, trackName)
            val artistSim = if (expectedArtist.isBlank()) 0.5 else MetadataCleaner.similarityScore(expectedArtist, artistName)
            var score = (titleSim * 50 + artistSim * 40).toInt()
            if (synced != null) score += 30
            if (durationSec > 0 && candDur > 0) {
                val diff = abs(durationSec - candDur)
                score += if (diff <= 5) 25 else if (diff <= 15) 10 else -40
            }
            if (score > bestScore) {
                bestScore = score
                bestSynced = synced
                bestPlain = plain
            }
        }
        return if (bestSynced != null || bestPlain != null) {
            LyricsLookupResult(bestSynced, bestPlain, "LRCLIB")
        } else null
    }

    private fun fetchFromYouLyPlus(title: String, artist: String): LyricsLookupResult? {
        val mirrors = listOf(
            "https://lyricsplus.binimum.org/v2/lyrics/get",
            "https://lyricsplus-seven.vercel.app/v2/lyrics/get"
        )
        val encTitle = URLEncoder.encode(title, "UTF-8")
        val encArtist = URLEncoder.encode(artist, "UTF-8")
        for (base in mirrors) {
            try {
                val url = "$base?title=$encTitle&artist=$encArtist"
                val raw = executeGet(url) ?: continue
                if (!raw.trimStart().startsWith("{")) continue
                val parsed = parseYouLyPlusJson(raw)
                if (parsed != null) return parsed
            } catch (e: Exception) {
                Log.w(TAG, "YouLyPlus mirror $base failed: ${e.message}")
            }
        }
        return null
    }

    internal fun parseYouLyPlusJson(rawJson: String): LyricsLookupResult? {
        val root = JSONObject(rawJson)
        val linesArr = root.optJSONArray("lyrics") ?: return null
        if (linesArr.length() == 0) return null

        val writers = mutableListOf<String>()
        root.optJSONObject("metadata")?.optJSONArray("songWriters")?.let { sw ->
            for (i in 0 until sw.length()) {
                val w = sw.optString(i, "").trim()
                if (w.isNotBlank()) writers.add(w)
            }
        }

        val lrcBuilder = StringBuilder()
        val plainBuilder = StringBuilder()
        var hasTime = false
        for (i in 0 until linesArr.length()) {
            val item = linesArr.optJSONObject(i) ?: continue
            val text = item.optString("text", "").trim()
            if (text.isBlank()) continue
            val timeMs = item.optLong("time", -1L)
            if (timeMs >= 0L) {
                hasTime = true
                lrcBuilder.append(formatLrcTimestamp(timeMs)).append(text).append('\n')
            }
            plainBuilder.append(text).append('\n')
        }
        val plain = plainBuilder.toString().trim().takeIf { it.isNotBlank() } ?: return null
        val synced = if (hasTime) lrcBuilder.toString().trim() else null
        return LyricsLookupResult(synced, plain, "YOULYPLUS", writers)
    }

    private fun fetchFromKuGou(title: String, artist: String, durationSec: Int): LyricsLookupResult? {
        try {
            val keyword = URLEncoder.encode(
                listOf(artist, title).filter { it.isNotBlank() }.joinToString(" - "),
                "UTF-8"
            )
            val durMs = (durationSec.coerceAtLeast(180)) * 1000
            val searchUrl = "https://lyrics.kugou.com/search?ver=1&man=yes&client=pc&keyword=$keyword&duration=$durMs&hash="
            val searchBody = executeGet(searchUrl) ?: return null
            if (!searchBody.trimStart().startsWith("{")) return null
            val candidates = JSONObject(searchBody).optJSONArray("candidates") ?: return null
            if (candidates.length() == 0) return null

            val first = candidates.optJSONObject(0) ?: return null
            val cid = first.optString("id", "")
            val ak = first.optString("accesskey", "")
            if (cid.isBlank() || ak.isBlank()) return null

            val dlUrl = "https://lyrics.kugou.com/download?ver=1&client=pc&id=$cid&accesskey=$ak&fmt=lrc&charset=utf8"
            val dlBody = executeGet(dlUrl) ?: return null
            val contentB64 = JSONObject(dlBody).optString("content", "")
            if (contentB64.isBlank()) return null

            val lrcText = String(decodeBase64Compat(contentB64), Charsets.UTF_8).trim()
            if (lrcText.isBlank()) return null
            val parsed = parseLrcContent(lrcText)
            return if (parsed.isNotEmpty()) {
                LyricsLookupResult(lrcText, parsed.joinToString("\n") { it.text }, "KUGOU")
            } else null
        } catch (e: Exception) {
            Log.w(TAG, "KuGou lyrics error: ${e.message}")
            return null
        }
    }

    private fun fetchFromYouTubeCaptions(videoId: String): LyricsLookupResult? {
        val meta = StreamResolutionEngine.getLatestMetadataForVideo(videoId) ?: return null
        val tracks = meta.captionTracks
        if (tracks.isEmpty()) return null
        val preferred = tracks.firstOrNull { !it.isAutoGenerated && it.languageCode.startsWith("en", true) }
            ?: tracks.firstOrNull { it.languageCode.startsWith("en", true) }
            ?: tracks.first()

        return try {
            val xml = executeGet(preferred.baseUrl) ?: return null
            val lines = parseYouTubeTimedTextXml(xml)
            if (lines.isEmpty()) return null
            val lrc = lines.joinToString("\n") { "${formatLrcTimestamp(it.timeMs)}${it.text}" }
            val plain = lines.joinToString("\n") { it.text }
            LyricsLookupResult(lrc, plain, "YT_CAPTIONS")
        } catch (e: Exception) {
            Log.w(TAG, "YouTube caption parse error: ${e.message}")
            null
        }
    }

    fun parseYouTubeTimedTextXml(xml: String): List<ParsedLrcLine> {
        val result = mutableListOf<ParsedLrcLine>()
        val factory = DocumentBuilderFactory.newInstance()
        val builder = factory.newDocumentBuilder()
        val doc = builder.parse(InputSource(StringReader(xml)))
        for (tagName in listOf("text", "p")) {
            val nodes = doc.getElementsByTagName(tagName)
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as? Element ?: continue
                val startSec = el.getAttribute("start").toDoubleOrNull()
                val startMsAttr = el.getAttribute("t").toLongOrNull()
                val timeMs = startMsAttr ?: ((startSec ?: 0.0) * 1000.0).toLong()
                val rawText = el.textContent.orEmpty()
                val text = rawText
                    .replace("&amp;", "&")
                    .replace("&quot;", "\"")
                    .replace("&#39;", "'")
                    .replace("&lt;", "<")
                    .replace("&gt;", ">")
                    .replace("\n", " ")
                    .trim()
                if (text.isNotBlank()) {
                    result.add(ParsedLrcLine(timeMs, text))
                }
            }
        }
        return result.sortedBy { it.timeMs }
    }

    fun parseLrcContent(rawLrc: String): List<ParsedLrcLine> {
        val parsed = mutableListOf<ParsedLrcLine>()
        for (rawLine in rawLrc.lines()) {
            val line = rawLine.trim()
            if (line.isBlank()) continue
            val matches = TIMESTAMP_REGEX.findAll(line).toList()
            if (matches.isEmpty()) continue
            val text = TIMESTAMP_REGEX.replace(line, "").trim()
            if (text.isBlank()) continue
            for (m in matches) {
                val mins = m.groupValues[1].toLongOrNull() ?: 0L
                val secs = m.groupValues[2].toLongOrNull() ?: 0L
                val fracStr = m.groupValues[3]
                val millis = when (fracStr.length) {
                    0 -> 0L
                    1 -> (fracStr.toLongOrNull() ?: 0L) * 100L
                    2 -> (fracStr.toLongOrNull() ?: 0L) * 10L
                    else -> fracStr.take(3).toLongOrNull() ?: 0L
                }
                val timeMs = (mins * 60_000L) + (secs * 1_000L) + millis
                parsed.add(ParsedLrcLine(timeMs, text))
            }
        }
        return parsed.sortedBy { it.timeMs }
    }

    fun formatLrcTimestamp(timeMs: Long): String {
        val clamped = timeMs.coerceAtLeast(0L)
        val totalSec = clamped / 1000L
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        val centis = (clamped % 1000L) / 10L
        return String.format("[%02d:%02d.%02d]", mins, secs, centis)
    }

    private fun executeGet(url: String): String? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "EmberMusic/2.5.5 (Android)")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeBase64Compat(input: String): ByteArray {
        return try {
            Base64.decode(input, Base64.DEFAULT)
        } catch (_: Throwable) {
            java.util.Base64.getDecoder().decode(input)
        }
    }
}
