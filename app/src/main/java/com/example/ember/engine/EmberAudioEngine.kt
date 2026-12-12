package com.example.ember.engine

import android.text.Html
import android.util.Base64
import android.util.Log
import com.example.ember.model.AlbumItem
import com.example.ember.model.ArtistItem
import com.example.ember.model.PlaylistItem
import com.example.ember.model.TopMatchItem
import com.example.ember.model.Track
import com.example.ember.model.UnifiedSearchResults
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * High-Performance Zero-Quota YouTube Music Audio Engine for EMBER.
 * 
 * Exclusively communicates with YouTube Music Innertube API:
 * - Direct Google CDN audio stream extraction (<300ms latency).
 * - Instant live autocomplete music suggestions.
 * - Unified catalog search across songs, artists, albums, playlists.
 * - Native Automix queue recommendations.
 */
object EmberAudioEngine {

    private const val TAG = "EmberAudioEngine"

    private val searchCache = ConcurrentHashMap<String, Pair<Long, Any>>()
    private const val CACHE_TTL_MS = 60 * 60 * 1000L // 1 hour

    fun isExpiredUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return true
        val match = Regex("""[?&]expire=(\d+)""").find(url) ?: return false
        val expireSec = match.groupValues[1].toLongOrNull() ?: return false
        val nowSec = System.currentTimeMillis() / 1000L
        return nowSec >= (expireSec - 120) // Expired or expiring within 2 minutes
    }

    fun isPreviewUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return true
        if (isExpiredUrl(url)) return true
        val lower = url.lowercase()
        return lower.contains("itunes.apple.com") ||
                lower.contains("audio-ssl.itunes.apple.com") ||
                lower.contains("mzstatic.com") ||
                lower.contains("preview") ||
                lower.contains("spotify.com")
    }

    fun clearCache() {
        searchCache.clear()
        YouTubeMusicInnertubeEngine.clearCache()
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    data class SpotifyImportResult(
        val playlistName: String,
        val tracks: List<Track>,
        val errorMessage: String? = null
    )

    private data class RawSpotifyTrack(
        val spotifyId: String,
        val title: String,
        val artist: String,
        val durationSec: Int,
        val durationStr: String
    )

    private val SPOTIFY_BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    fun sanitizeMetadata(text: String): String {
        if (text.isBlank()) return ""
        return text
            .replace(Regex("""(?i)\s*[\u2022\u00b7\u2219\-|•·]\s*320\s*k(bps)?"""), "")
            .replace(Regex("""(?i)\s*320\s*k(bps)?"""), "")
            .replace(Regex("""(?i)\b320\s*kbps\b"""), "")
            .replace(Regex("""(?i)\b320k\b"""), "")
            .trim()
            .trimEnd(' ', '•', '·', '-', '|', '–', '—')
    }

    fun deduplicateTracks(tracks: List<Track>): List<Track> {
        val seenNormalizedTitles = mutableSetOf<String>()
        val seenIds = mutableSetOf<String>()
        val result = mutableListOf<Track>()

        for (t in tracks) {
            val cleanTitle = t.title
                .replace("""(?i)\s*[•·|]?\s*320\s*k(bps)?""".toRegex(), "")
                .replace("""(?i)\([feat|ft]\..*?\)""".toRegex(), "")
                .replace("""(?i)\[[feat|ft]\..*?\]""".toRegex(), "")
                .replace("""\s+""".toRegex(), " ")
                .trim()
                .lowercase()

            if (!seenNormalizedTitles.contains(cleanTitle) && !seenIds.contains(t.id)) {
                seenNormalizedTitles.add(cleanTitle)
                seenIds.add(t.id)
                result.add(t)
            }
        }
        return result
    }

    suspend fun searchTracks(query: String, count: Int = 30, filter: String = "All"): List<Track> {
        return searchSongs(query, count)
    }

    suspend fun searchUnified(query: String): UnifiedSearchResults = withContext(Dispatchers.IO) {
        val cleanQ = query.trim()
        if (cleanQ.isBlank()) {
            return@withContext UnifiedSearchResults(cleanQ, null, emptyList(), emptyList(), emptyList(), emptyList())
        }
        return@withContext YouTubeMusicInnertubeEngine.searchUnified(cleanQ)
    }

    suspend fun searchSongs(query: String, count: Int = 30): List<Track> = withContext(Dispatchers.IO) {
        val cleanQ = query.trim()
        if (cleanQ.isBlank()) return@withContext emptyList()
        return@withContext YouTubeMusicInnertubeEngine.searchSongs(cleanQ, count)
    }

    suspend fun getArtistTracks(artistId: String, artistName: String, count: Int = 40): List<Track> = withContext(Dispatchers.IO) {
        val cleanName = artistName.trim()
        if (cleanName.isBlank()) return@withContext emptyList()
        return@withContext YouTubeMusicInnertubeEngine.searchSongs("$cleanName top songs", count)
    }

    suspend fun searchArtists(query: String, count: Int = 20): List<ArtistItem> = withContext(Dispatchers.IO) {
        val cleanQ = query.trim()
        if (cleanQ.isBlank()) return@withContext emptyList()
        return@withContext YouTubeMusicInnertubeEngine.searchArtists(cleanQ, count)
    }

    suspend fun searchAlbums(query: String, count: Int = 40): List<AlbumItem> = withContext(Dispatchers.IO) {
        val cleanQ = query.trim()
        if (cleanQ.isBlank()) return@withContext emptyList()
        return@withContext YouTubeMusicInnertubeEngine.searchAlbums(cleanQ, count)
    }

    suspend fun searchPlaylists(query: String, count: Int = 40): List<PlaylistItem> = withContext(Dispatchers.IO) {
        val cleanQ = query.trim()
        if (cleanQ.isBlank()) return@withContext emptyList()
        return@withContext YouTubeMusicInnertubeEngine.searchPlaylists(cleanQ, count)
    }

    suspend fun getSuggestions(query: String): List<String> = withContext(Dispatchers.IO) {
        val cleanQ = query.trim()
        if (cleanQ.isBlank()) return@withContext emptyList()
        return@withContext YouTubeMusicInnertubeEngine.getSearchSuggestions(cleanQ)
    }

    suspend fun getTrendingTracks(category: String = "Trending"): List<Track> = withContext(Dispatchers.IO) {
        val query = when (category.lowercase()) {
            "punjabi" -> "punjabi top hits"
            "bollywood" -> "bollywood top hits 2024"
            "pop", "english" -> "global pop hits"
            "lo-fi", "chill", "lo-fi chill" -> "lofi chill beats"
            "hip-hop", "hip hop" -> "hip hop hits"
            "r&b", "r&b / soul", "soul" -> "r&b soul hits"
            else -> "top hits trending"
        }
        return@withContext YouTubeMusicInnertubeEngine.searchSongs(query, 25)
    }

    /**
     * Ultra-fast (<300ms) direct audio stream resolution.
     * Directly queries YouTube's Android player endpoint for high-bitrate audio stream from Google CDN.
     */
    suspend fun resolveAudioStreamInfo(
        track: Track,
        excludeClients: Set<String> = emptySet(),
        forceRefresh: Boolean = false,
        preferHighBitrate: Boolean = true
    ): ResolvedStream? = withContext(Dispatchers.IO) {
        if (!forceRefresh && excludeClients.isEmpty() && track.audioUrl.isNotBlank() && !isPreviewUrl(track.audioUrl)) {
            val existingVid = track.getResolvedVideoId().orEmpty()
            val cachedMeta = if (existingVid.isNotBlank()) StreamResolutionEngine.getLatestMetadataForVideo(existingVid) else null
            return@withContext cachedMeta?.copy(url = track.audioUrl) ?: ResolvedStream(
                url = track.audioUrl,
                sourceEngine = if (track.audioUrl.contains("saavncdn.com")) "JIOSAAVN" else "CACHED_STREAM",
                clientName = PlayerClientCatalog.extractQueryParam(track.audioUrl, "c").ifBlank { "VISIONOS" },
                bitrateKbps = if (preferHighBitrate) 160 else 128,
                durationMs = track.durationSec * 1000L,
                headers = StreamResolutionEngine.getHeadersForResolvedUrl(track.audioUrl),
                resolvedVideoId = existingVid
            )
        }

        val knownVid = track.getResolvedVideoId()
            ?: YouTubeMusicInnertubeEngine.resolveTrackToVideoId(
                MetadataCleaner.clean(track.title, track.artist).cleanTitle.ifBlank { track.title },
                MetadataCleaner.scrubChannelJunk(track.artist)
            )?.also { track.youtubeVideoId = it }

        val resolved = StreamResolutionEngine.resolveForTrack(
            videoId = knownVid.orEmpty(),
            title = track.title,
            artist = track.artist,
            durationMs = track.durationSec * 1000L,
            preferHighBitrate = preferHighBitrate,
            excludeClients = excludeClients,
            forceRefresh = forceRefresh
        )

        if (resolved != null && resolved.url.isNotBlank()) {
            track.audioUrl = resolved.url
            track.isYoutubeFallback = true
            if (resolved.resolvedVideoId.isNotBlank() && track.youtubeVideoId.isNullOrBlank()) {
                track.youtubeVideoId = resolved.resolvedVideoId
            }
            Log.i(TAG, "Stream resolved via ${resolved.sourceEngine} (${resolved.bitrateKbps} kbps) for ${track.title}")
        } else {
            Log.w(TAG, "Unable to resolve stream for ${track.title} by ${track.artist}")
        }
        return@withContext resolved
    }

    suspend fun resolveAudioUrl(track: Track): String = withContext(Dispatchers.IO) {
        return@withContext resolveAudioStreamInfo(track)?.url.orEmpty()
    }

    suspend fun getAlbumTracks(albumId: String, albumTitle: String): List<Track> = withContext(Dispatchers.IO) {
        val cleanId = albumId.trim()
        if (cleanId.isNotBlank()) {
            val candidates = buildList {
                add(cleanId)
                if ((cleanId.startsWith("OLAK") || cleanId.startsWith("PL")) && !cleanId.startsWith("VL")) {
                    add("VL$cleanId")
                }
            }
            for (browseId in candidates) {
                val tracks = YouTubeMusicInnertubeEngine.browse(browseId)
                if (tracks.isNotEmpty()) return@withContext tracks
            }
        }
        return@withContext YouTubeMusicInnertubeEngine.searchSongs("$albumTitle full album songs", 25)
    }

    suspend fun getPlaylistTracks(playlistId: String, playlistTitle: String): List<Track> = withContext(Dispatchers.IO) {
        val cleanId = playlistId.trim()
        if (cleanId.isNotBlank()) {
            val candidates = buildList {
                if ((cleanId.startsWith("PL") || cleanId.startsWith("OLAK") || cleanId.startsWith("RD")) && !cleanId.startsWith("VL")) {
                    add("VL$cleanId")
                }
                add(cleanId)
            }.distinct()
            for (browseId in candidates) {
                val tracks = YouTubeMusicInnertubeEngine.browse(browseId)
                if (tracks.isNotEmpty()) return@withContext tracks
            }
        }
        return@withContext YouTubeMusicInnertubeEngine.searchSongs("$playlistTitle songs", 25)
    }

    fun isSpotifyUrl(input: String): Boolean {
        val lower = input.trim().lowercase()
        if (lower.isEmpty()) return false
        return lower.contains("spotify.com/") ||
                lower.contains("spotify.link/") ||
                lower.contains("spoti.fi/") ||
                Regex("""spotify:(playlist|album|track):[a-zA-Z0-9]+""").containsMatchIn(lower)
    }

    internal fun extractSpotifyUrlFromText(input: String): String {
        val urlMatch = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE).find(input)
        if (urlMatch != null) {
            return urlMatch.value.trimEnd('.', ',', ';', ')', ']', '"', '\'')
        }
        val uriMatch = Regex("""spotify:(playlist|album|track):[a-zA-Z0-9]+""", RegexOption.IGNORE_CASE).find(input)
        return uriMatch?.value ?: input.trim()
    }

    internal fun parseSpotifyEntityRef(urlOrUri: String): Pair<String, String>? {
        val match = Regex("""\b(playlist|album|track)[/:]+([a-zA-Z0-9]+)""", RegexOption.IGNORE_CASE)
            .find(urlOrUri) ?: return null
        return Pair(match.groupValues[1].lowercase(Locale.US), match.groupValues[2])
    }

    private fun resolveSpotifyShortLink(url: String): String {
        if (!url.startsWith("http", ignoreCase = true)) return url
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", SPOTIFY_BROWSER_UA)
                .build()
            client.newCall(req).execute().use { res ->
                val finalUrl = res.request.url.toString()
                if (parseSpotifyEntityRef(finalUrl) != null) return finalUrl
                val html = res.body?.string().orEmpty()
                val canonicalMatch = Regex(
                    """https?://open\.spotify\.com/(?:intl-[a-z-]+/)?(?:playlist|album|track)/[a-zA-Z0-9]+""",
                    RegexOption.IGNORE_CASE
                ).find(html)
                canonicalMatch?.value ?: finalUrl
            }
        } catch (e: Exception) {
            Log.w(TAG, "Spotify short-link resolution failed: ${e.message}")
            url
        }
    }

    internal fun decodeHtml(raw: String): String {
        if (raw.isBlank()) return ""
        var text = raw.replace('\u00A0', ' ')
        if (text.contains('&')) {
            text = text
                .replace("&amp;", "&")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&#x27;", "'")
                .replace("&apos;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace(Regex("&#(\\d+);")) { m ->
                    val code = m.groupValues[1].toIntOrNull()
                    if (code != null && code in 1..0xFFFF) code.toChar().toString() else m.value
                }
        }
        return text.trim()
    }

    internal fun formatDuration(durationMs: Long): Pair<Int, String> {
        val sec = if (durationMs > 0L) ((durationMs + 500L) / 1000L).toInt() else 0
        val label = if (sec > 0) String.format(Locale.US, "%d:%02d", sec / 60, sec % 60) else "--:--"
        return Pair(sec, label)
    }

    private fun fetchSpotifyOembedMetadata(canonicalUrl: String): Pair<String, String> {
        return try {
            val oembedUrl = "https://open.spotify.com/oembed?url=${URLEncoder.encode(canonicalUrl, "UTF-8")}"
            val req = Request.Builder()
                .url(oembedUrl)
                .header("User-Agent", SPOTIFY_BROWSER_UA)
                .build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return Pair("", "")
                val body = res.body?.string().orEmpty()
                if (body.isBlank()) return Pair("", "")
                val json = JSONObject(body)
                val title = decodeHtml(json.optString("title", ""))
                val thumb = json.optString("thumbnail_url", "").trim()
                Pair(title, thumb)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Spotify oembed lookup failed: ${e.message}")
            Pair("", "")
        }
    }

    private fun parseSpotifyEmbedEntity(embedHtml: String): JSONObject? {
        // Primary: __NEXT_DATA__ script JSON used by Spotify Web Embed
        val nextMatch = Regex(
            """<script[^>]*id=["']__NEXT_DATA__["'][^>]*>(.*?)</script>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        ).find(embedHtml)
        if (nextMatch != null) {
            try {
                val root = JSONObject(nextMatch.groupValues[1])
                val entity = root.optJSONObject("props")
                    ?.optJSONObject("pageProps")
                    ?.optJSONObject("state")
                    ?.optJSONObject("data")
                    ?.optJSONObject("entity")
                if (entity != null) return entity
            } catch (e: Exception) {
                Log.w(TAG, "Failed parsing Spotify __NEXT_DATA__: ${e.message}")
            }
        }

        // Secondary: Base64-encoded initial-state payload
        val initMatch = Regex(
            """<script[^>]*id=["']initial-state["'][^>]*>(.*?)</script>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        ).find(embedHtml)
        if (initMatch != null) {
            try {
                val decoded = String(Base64.decode(initMatch.groupValues[1].trim(), Base64.DEFAULT), Charsets.UTF_8)
                val root = JSONObject(decoded)
                return root.optJSONObject("data")?.optJSONObject("entity")
                    ?: root.optJSONObject("entity")
            } catch (e: Exception) {
                Log.w(TAG, "Failed parsing Spotify initial-state: ${e.message}")
            }
        }
        return null
    }

    private fun extractSpotifyCoverUrl(entity: JSONObject?, oembedThumb: String): String {
        val coverSources = entity?.optJSONObject("coverArt")?.optJSONArray("sources")
        if (coverSources != null && coverSources.length() > 0) {
            val url = coverSources.optJSONObject(coverSources.length() - 1)?.optString("url", "").orEmpty()
            if (url.isNotBlank()) return url
        }
        val visualImages = entity?.optJSONObject("visualIdentity")?.optJSONArray("image")
        if (visualImages != null && visualImages.length() > 0) {
            val url = visualImages.optJSONObject(visualImages.length() - 1)?.optString("url", "").orEmpty()
            if (url.isNotBlank()) return url
        }
        return oembedThumb
    }

    private fun extractRawSpotifyTracks(entity: JSONObject, entityType: String): List<RawSpotifyTrack> {
        val rawTracks = mutableListOf<RawSpotifyTrack>()
        val trackList = entity.optJSONArray("trackList")

        if (trackList != null && trackList.length() > 0) {
            for (i in 0 until trackList.length()) {
                val tObj = trackList.optJSONObject(i) ?: continue
                val title = decodeHtml(tObj.optString("title", ""))
                if (title.isBlank()) continue
                val artist = decodeHtml(tObj.optString("subtitle", "")).ifBlank { "Artist" }
                val uri = tObj.optString("uri", "")
                val spId = uri.substringAfterLast(":").ifBlank { "row_$i" }
                val (sec, durStr) = formatDuration(tObj.optLong("duration", 0L))
                rawTracks.add(RawSpotifyTrack(spId, title, artist, sec, durStr))
            }
            return rawTracks
        }

        if (entityType == "track" || entity.optString("type") == "track") {
            val title = decodeHtml(entity.optString("title", entity.optString("name", "")))
            if (title.isNotBlank()) {
                val artistsArr = entity.optJSONArray("artists")
                val artistNames = mutableListOf<String>()
                if (artistsArr != null) {
                    for (i in 0 until artistsArr.length()) {
                        val name = decodeHtml(artistsArr.optJSONObject(i)?.optString("name", "").orEmpty())
                        if (name.isNotBlank()) artistNames.add(name)
                    }
                }
                val artist = artistNames.joinToString(", ")
                    .ifBlank { decodeHtml(entity.optString("subtitle", "")).ifBlank { "Artist" } }
                val spId = entity.optString("id", "").ifBlank {
                    entity.optString("uri", "").substringAfterLast(":").ifBlank { "single" }
                }
                val (sec, durStr) = formatDuration(entity.optLong("duration", 0L))
                rawTracks.add(RawSpotifyTrack(spId, title, artist, sec, durStr))
            }
        }
        return rawTracks
    }

    private suspend fun resolveSpotifyTracksConcurrently(
        rawTracks: List<RawSpotifyTrack>,
        playlistName: String,
        coverUrl: String,
        onProgress: ((Int, Int, String) -> Unit)?
    ): List<Track> = coroutineScope {
        val total = rawTracks.size
        val completed = AtomicInteger(0)
        val semaphore = Semaphore(8)

        val candidates = rawTracks.map { raw ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    val ytMatch = try {
                        YouTubeMusicInnertubeEngine.resolveExternalTrackMatch(raw.title, raw.artist)
                    } catch (e: Exception) {
                        Log.w(TAG, "Track match failed for '${raw.title}': ${e.message}")
                        null
                    }
                    val done = completed.incrementAndGet()
                    onProgress?.invoke(done, total, "Matching songs ($done/$total)...")

                    val resolvedVid = ytMatch?.getResolvedVideoId()
                    if (ytMatch != null && !resolvedVid.isNullOrBlank()) {
                        Track(
                            id = resolvedVid,
                            title = raw.title,
                            artist = raw.artist,
                            album = ytMatch.album.ifBlank { playlistName },
                            duration = if (raw.durationSec > 0) raw.durationStr else ytMatch.duration,
                            durationSec = if (raw.durationSec > 0) raw.durationSec else ytMatch.durationSec,
                            thumbnail = ytMatch.thumbnail.ifBlank { coverUrl },
                            audioUrl = "",
                            isLiked = false,
                            isYoutubeFallback = true,
                            youtubeVideoId = resolvedVid,
                            source = "spotify_import"
                        )
                    } else {
                        Track(
                            id = "sp_${raw.spotifyId}",
                            title = raw.title,
                            artist = raw.artist,
                            album = playlistName,
                            duration = raw.durationStr,
                            durationSec = raw.durationSec,
                            thumbnail = coverUrl,
                            audioUrl = "",
                            isLiked = false,
                            isYoutubeFallback = true,
                            source = "spotify_import"
                        )
                    }
                }
            }
        }.awaitAll()

        val seenIds = HashSet<String>(candidates.size)
        val uniqueTracks = mutableListOf<Track>()
        for (track in candidates) {
            if (seenIds.add(track.id)) {
                uniqueTracks.add(track)
            }
        }
        uniqueTracks
    }

    suspend fun importSpotifyPlaylistDetailed(
        spotifyUrl: String,
        onProgress: ((resolved: Int, total: Int, stage: String) -> Unit)? = null
    ): SpotifyImportResult = withContext(Dispatchers.IO) {
        val extracted = extractSpotifyUrlFromText(spotifyUrl)
        var ref = parseSpotifyEntityRef(extracted)
        if (ref == null) {
            onProgress?.invoke(0, 0, "Resolving Spotify link...")
            val expanded = resolveSpotifyShortLink(extracted)
            ref = parseSpotifyEntityRef(expanded)
        }

        if (ref == null) {
            return@withContext SpotifyImportResult(
                playlistName = "Imported Spotify Playlist",
                tracks = emptyList(),
                errorMessage = "Please enter a valid public Spotify playlist, album, or track URL."
            )
        }

        val (entityType, entityId) = ref
        val canonicalUrl = "https://open.spotify.com/$entityType/$entityId"
        val embedUrl = "https://open.spotify.com/embed/$entityType/$entityId"

        var playlistName = when (entityType) {
            "album" -> "Imported Spotify Album"
            "track" -> "Imported Spotify Track"
            else -> "Imported Spotify Playlist"
        }

        try {
            onProgress?.invoke(0, 0, "Fetching Spotify tracklist...")

            val embedReq = Request.Builder()
                .url(embedUrl)
                .header("User-Agent", SPOTIFY_BROWSER_UA)
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()

            var embedHttpCode = 0
            val embedHtml = client.newCall(embedReq).execute().use { res ->
                embedHttpCode = res.code
                if (res.isSuccessful) res.body?.string().orEmpty() else ""
            }

            val entity = if (embedHtml.isNotBlank()) parseSpotifyEmbedEntity(embedHtml) else null
            val needsOembed = entity == null ||
                    entity.optString("name", entity.optString("title", "")).isBlank() ||
                    extractSpotifyCoverUrl(entity, "").isBlank()
            val (oembedTitle, oembedThumb) = if (needsOembed) {
                fetchSpotifyOembedMetadata(canonicalUrl)
            } else {
                Pair("", "")
            }

            val entityTitle = decodeHtml(
                entity?.optString("name", entity.optString("title", "")).orEmpty()
            )
            if (entityTitle.isNotBlank()) {
                playlistName = entityTitle
            } else if (oembedTitle.isNotBlank()) {
                playlistName = oembedTitle
            }

            val coverUrl = extractSpotifyCoverUrl(entity, oembedThumb)
            val rawTracks = if (entity != null) extractRawSpotifyTracks(entity, entityType) else emptyList()

            if (rawTracks.isEmpty()) {
                val errMsg = when (embedHttpCode) {
                    404 -> "Spotify link not found or private. Personalized mixes and private playlists cannot be imported."
                    429 -> "Spotify rate-limited requests temporarily. Please wait a moment and try again."
                    else -> "Could not load tracks from this link. Make sure the playlist is set to Public."
                }
                return@withContext SpotifyImportResult(playlistName, emptyList(), errMsg)
            }

            onProgress?.invoke(0, rawTracks.size, "Found \"$playlistName\" (${rawTracks.size} songs). Matching audio...")
            val resolvedTracks = resolveSpotifyTracksConcurrently(rawTracks, playlistName, coverUrl, onProgress)

            return@withContext if (resolvedTracks.isNotEmpty()) {
                SpotifyImportResult(playlistName, resolvedTracks, null)
            } else {
                SpotifyImportResult(
                    playlistName,
                    emptyList(),
                    "Unable to match songs from \"$playlistName\". Check your internet connection."
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Spotify import failed: ${e.message}", e)
            return@withContext SpotifyImportResult(
                playlistName,
                emptyList(),
                "Network error importing from Spotify. Please try again."
            )
        }
    }

    suspend fun importSpotifyPlaylist(spotifyUrl: String): Pair<String, List<Track>> {
        val result = importSpotifyPlaylistDetailed(spotifyUrl)
        return Pair(result.playlistName, result.tracks)
    }
}
