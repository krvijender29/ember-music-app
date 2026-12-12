package com.example.ember.engine

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Song DNA engine ported from Echo Music's `SongDnaBottomSheet.kt` + `Wikipedia.kt`:
 * Extracts YouTube description credits (Written by / Produced by / Performed by / Label / Release Date),
 * fetches Artist Biography & Behind-the-Music Song Story from Wikipedia REST API,
 * and combines with real StreamResolutionEngine telemetry.
 */
object SongDnaManager {

    private const val TAG = "EmberSongDna"

    data class ParsedCredits(
        val songwriters: List<String> = emptyList(),
        val producers: List<String> = emptyList(),
        val performers: List<String> = emptyList(),
        val recordLabel: String? = null,
        val releaseDate: String? = null
    )

    data class SongDnaProfile(
        val credits: ParsedCredits,
        val artistBio: String?,
        val songStoryTitle: String?,
        val songStory: String?,
        val streamInfo: ResolvedStream?
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun loadSongDna(
        title: String,
        artist: String,
        videoId: String?
    ): SongDnaProfile = withContext(Dispatchers.IO) {
        val cleaned = MetadataCleaner.clean(title, artist)
        val cleanTitle = cleaned.cleanTitle.ifBlank { title }
        val primaryArtist = cleaned.primaryArtist.ifBlank { artist }

        val streamMeta = if (!videoId.isNullOrBlank()) {
            StreamResolutionEngine.getLatestMetadataForVideo(videoId)
        } else null

        val credits = parseCreditsFromDescription(streamMeta?.shortDescription)

        val artistBioDeferred = async { fetchArtistBio(primaryArtist) }
        val songStoryDeferred = async { fetchSongStory(cleanTitle, primaryArtist) }

        SongDnaProfile(
            credits = credits,
            artistBio = artistBioDeferred.await(),
            songStoryTitle = "$cleanTitle — Behind the Track",
            songStory = songStoryDeferred.await(),
            streamInfo = streamMeta
        )
    }

    internal fun parseCreditsFromDescription(description: String?): ParsedCredits {
        if (description.isNullOrBlank()) return ParsedCredits()
        val songwriters = mutableListOf<String>()
        val producers = mutableListOf<String>()
        val performers = mutableListOf<String>()
        var label: String? = null
        var releaseDate: String? = null

        for (rawLine in description.lines()) {
            val trimmed = rawLine.trim()
            when {
                trimmed.startsWith("Provided to YouTube by", ignoreCase = true) -> {
                    label = trimmed.substringAfter("Provided to YouTube by", "").trim()
                        .takeIf { it.isNotBlank() } ?: label
                }
                trimmed.startsWith("Released on:", ignoreCase = true) -> {
                    releaseDate = trimmed.substringAfter(":", "").trim().takeIf { it.isNotBlank() }
                }
                trimmed.startsWith("Composer:", ignoreCase = true) ||
                    trimmed.startsWith("Composer, Producer:", ignoreCase = true) ||
                    trimmed.startsWith("Composer, Lyricist:", ignoreCase = true) ||
                    trimmed.startsWith("Lyricist:", ignoreCase = true) ||
                    trimmed.startsWith("Author:", ignoreCase = true) ||
                    trimmed.startsWith("Songwriter:", ignoreCase = true) ||
                    trimmed.startsWith("Writer:", ignoreCase = true) ||
                    trimmed.startsWith("Music Director:", ignoreCase = true) -> {
                    val names = splitCreditNames(trimmed.substringAfter(":"))
                    songwriters.addAll(names)
                    if (trimmed.contains("Producer", ignoreCase = true)) {
                        producers.addAll(names)
                    }
                }
                trimmed.startsWith("Producer:", ignoreCase = true) ||
                    trimmed.startsWith("Produced by:", ignoreCase = true) ||
                    trimmed.startsWith("Arranger:", ignoreCase = true) -> {
                    producers.addAll(splitCreditNames(trimmed.substringAfter(":")))
                }
                trimmed.startsWith("Associated Performer:", ignoreCase = true) ||
                    trimmed.startsWith("Vocals:", ignoreCase = true) -> {
                    performers.addAll(splitCreditNames(trimmed.substringAfter(":")))
                }
                trimmed.startsWith("℗") || trimmed.startsWith("©") -> {
                    if (label == null) label = trimmed
                }
            }
        }
        return ParsedCredits(
            songwriters = songwriters.distinct(),
            producers = producers.distinct(),
            performers = performers.distinct(),
            recordLabel = label,
            releaseDate = releaseDate
        )
    }

    private fun splitCreditNames(raw: String): List<String> {
        return raw.trim()
            .split("·", ",", "/", ";", "•")
            .map { it.trim() }
            .filter { it.isNotBlank() }
    }

    private fun fetchArtistBio(artistName: String): String? {
        if (artistName.isBlank()) return null
        val slug = URLEncoder.encode(artistName.replace(" ", "_"), "UTF-8")
        fetchWikipediaSummary("https://en.wikipedia.org/api/rest_v1/page/summary/$slug")?.let { (_, extract) ->
            val low = extract.lowercase()
            if (low.contains("singer") || low.contains("musician") || low.contains("band") ||
                low.contains("rapper") || low.contains("artist") || low.contains("composer") ||
                low.contains("songwriter") || low.contains("producer") || low.contains("dj")
            ) {
                return extract
            }
        }
        val searchTitle = searchWikipediaTitle("$artistName musician singer") ?: return null
        return fetchWikipediaSummary("https://en.wikipedia.org/api/rest_v1/page/summary/${URLEncoder.encode(searchTitle.replace(" ", "_"), "UTF-8")}")?.second
    }

    private fun fetchSongStory(title: String, artist: String): String? {
        if (title.isBlank()) return null
        val artistWord = artist.split(" ").firstOrNull().orEmpty()
        val candidateQueries = listOf(
            "$title ($artist song)",
            "$title (song)",
            if (artist.isNotBlank()) "$title $artist song" else "$title song"
        )
        for (q in candidateQueries) {
            val slug = URLEncoder.encode(q.replace(" ", "_"), "UTF-8")
            val summary = fetchWikipediaSummary("https://en.wikipedia.org/api/rest_v1/page/summary/$slug")
            if (summary != null) {
                val extract = summary.second
                val low = extract.lowercase()
                val isMusicArticle = low.contains("song") || low.contains("single") || low.contains("track") || low.contains("album")
                val matchesArtist = artistWord.length < 3 || extract.contains(artistWord, ignoreCase = true)
                if (isMusicArticle && matchesArtist) return extract
            }
            val found = searchWikipediaTitle(q)
            if (found != null) {
                val s2 = fetchWikipediaSummary("https://en.wikipedia.org/api/rest_v1/page/summary/${URLEncoder.encode(found.replace(" ", "_"), "UTF-8")}")
                if (s2 != null) {
                    val low = s2.second.lowercase()
                    val isMusic = low.contains("song") || low.contains("single") || low.contains("track")
                    val matchesArtist = artistWord.length < 3 || s2.second.contains(artistWord, ignoreCase = true)
                    if (isMusic && matchesArtist) return s2.second
                }
            }
        }
        return null
    }

    private fun searchWikipediaTitle(query: String): String? {
        return try {
            val enc = URLEncoder.encode(query, "UTF-8")
            val url = "https://en.wikipedia.org/w/api.php?action=query&list=search&srsearch=$enc&format=json&srlimit=3"
            val req = Request.Builder().url(url).header("User-Agent", "EmberMusic/2.5.5").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val arr = JSONObject(body).optJSONObject("query")?.optJSONArray("search") ?: return null
                if (arr.length() > 0) arr.optJSONObject(0)?.optString("title", "")?.takeIf { it.isNotBlank() } else null
            }
        } catch (e: Exception) {
            Log.d(TAG, "Wiki search error: ${e.message}")
            null
        }
    }

    private fun fetchWikipediaSummary(url: String): Pair<String, String>? {
        return try {
            val req = Request.Builder().url(url).header("User-Agent", "EmberMusic/2.5.5").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val json = JSONObject(body)
                if (json.optString("type") == "disambiguation") return null
                val pageTitle = json.optString("title", "")
                val extract = json.optString("extract", "").trim()
                if (extract.length > 40) pageTitle to extract else null
            }
        } catch (_: Exception) {
            null
        }
    }
}
