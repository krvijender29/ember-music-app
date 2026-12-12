package com.example.ember.engine

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Multi-client YouTube stream resolution + Range probe validation + fallback orchestrator.
 * Fixes EMBER's 403 / 1 MiB preview-cap / missing progressive MP4 bugs cleanly by:
 * 1) Cascading through Echo Music's verified clients (`VISIONOS`, `IOS`, `ANDROID_VR`, `ANDROID_MUSIC`, `ANDROID`, `TVHTML5`, `WEB_REMIX` cipher).
 * 2) Sending matching `X-Goog-Visitor-Id` + `visitorData` and per-client headers (`Origin`, `Referer`, `User-Agent`).
 * 3) Probing BOTH chunk 0 (`bytes=0-131071`) AND tail (`bytes=(len-1)-(len-1)`) so `- Topic` 403s and 1 MiB preview caps are caught BEFORE ExoPlayer loads them.
 * 4) Falling back cleanly to VisitorData rotation, Piped mirrors, JioSaavn 320kbps AAC, and cleaned-metadata alternate YouTube search.
 */
object StreamResolutionEngine {

    private const val TAG = "EmberStreamResolver"
    private const val INNERTUBE_PLAYER_URL = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"
    private const val STREAM_CACHE_TTL_MS = 20 * 60 * 1000L

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(7, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private data class CachedEntry(
        val stream: ResolvedStream,
        val cachedAtMs: Long = System.currentTimeMillis()
    )

    private val resolvedCache = ConcurrentHashMap<String, CachedEntry>()
    private val urlHeadersRegistry = ConcurrentHashMap<String, Map<String, String>>()
    private val metadataRegistry = ConcurrentHashMap<String, ResolvedStream>()

    fun getHeadersForResolvedUrl(url: String): Map<String, String> {
        return urlHeadersRegistry[url] ?: PlayerClientCatalog.headersForStreamUrl(url)
    }

    fun getLatestMetadataForVideo(videoId: String): ResolvedStream? {
        return metadataRegistry[videoId] ?: resolvedCache[videoId]?.stream
    }

    fun invalidateVideoCache(videoId: String) {
        resolvedCache.remove(videoId)
    }

    suspend fun resolveForTrack(
        videoId: String,
        title: String = "",
        artist: String = "",
        durationMs: Long = 0L,
        preferHighBitrate: Boolean = true,
        excludeClients: Set<String> = emptySet(),
        forceRefresh: Boolean = false
    ): ResolvedStream? = withContext(Dispatchers.IO) {
        val cleanVid = videoId.trim()
        val combinedExclusions = HashSet(excludeClients).apply {
            if (cleanVid.isNotBlank()) addAll(VisitorDataManager.getRefusedClientsForTrack(cleanVid))
        }

        // Check in-memory cache first
        if (!forceRefresh && cleanVid.isNotBlank()) {
            resolvedCache[cleanVid]?.let { entry ->
                val notExpired = (System.currentTimeMillis() - entry.cachedAtMs) < STREAM_CACHE_TTL_MS &&
                    !PlayerClientCatalog.isUrlExpired(entry.stream.url)
                if (notExpired && !combinedExclusions.contains(entry.stream.clientName)) {
                    return@withContext entry.stream
                } else if (!notExpired) {
                    resolvedCache.remove(cleanVid)
                }
            }
        }

        var sawBotDetection = false

        // 1. Direct & non-cipher YouTube client cascade (VISIONOS primary -> IOS -> ANDROID_VR -> ANDROID_MUSIC -> ANDROID -> TVHTML5)
        if (cleanVid.isNotBlank()) {
            var visitorData = VisitorDataManager.getVisitorData()
            val directAttempt = tryClientCascade(
                videoId = cleanVid,
                clients = PlayerClientCatalog.DIRECT_CLIENTS.filterNot { combinedExclusions.contains(it.clientName) },
                visitorData = visitorData,
                preferHighBitrate = preferHighBitrate
            )
            if (directAttempt.stream != null) {
                cacheSuccess(cleanVid, directAttempt.stream)
                return@withContext directAttempt.stream
            }
            sawBotDetection = directAttempt.sawBotDetection

            // 2. If bot-detection happened, rotate visitorData once and retry top non-cipher clients
            if (sawBotDetection) {
                Log.w(TAG, "Bot detection reported for $cleanVid; rotating visitorData and retrying")
                visitorData = VisitorDataManager.rotateVisitorData()
                val retryAttempt = tryClientCascade(
                    videoId = cleanVid,
                    clients = listOf(PlayerClientCatalog.VISIONOS, PlayerClientCatalog.IOS, PlayerClientCatalog.ANDROID_MUSIC)
                        .filterNot { combinedExclusions.contains(it.clientName) },
                    visitorData = visitorData,
                    preferHighBitrate = preferHighBitrate
                )
                if (retryAttempt.stream != null) {
                    cacheSuccess(cleanVid, retryAttempt.stream)
                    return@withContext retryAttempt.stream
                }
            }

            // 3. Cipher-based WEB_REMIX fallback (solves signatureCipher + n param via WebView)
            if (!combinedExclusions.contains(PlayerClientCatalog.WEB_REMIX.clientName)) {
                val webCipherStream = tryWebCipherClient(cleanVid, visitorData, preferHighBitrate)
                if (webCipherStream != null) {
                    cacheSuccess(cleanVid, webCipherStream)
                    return@withContext webCipherStream
                }
            }

            // 4. Piped mirror failover for the exact videoId
            if (!combinedExclusions.contains("PIPED")) {
                ExtraAudioSources.resolveFromPiped(cleanVid) { url, headers, clen ->
                    validateStreamStatus(url, headers, clen)
                }?.let { piped ->
                    cacheSuccess(cleanVid, piped)
                    return@withContext piped
                }
            }
        }

        // 5. Extra free audio source fallback (JioSaavn 320kbps AAC) when title/artist are available
        if (title.isNotBlank() && !combinedExclusions.contains("JIOSAAVN")) {
            ExtraAudioSources.resolveFromJioSaavn(
                rawTitle = title,
                rawArtist = artist,
                targetDurationMs = durationMs,
                preferHighBitrate = preferHighBitrate
            ) { url, headers, clen ->
                validateStreamStatus(url, headers, clen)
            }?.let { saavn ->
                if (cleanVid.isNotBlank()) cacheSuccess(cleanVid, saavn)
                else urlHeadersRegistry[saavn.url] = saavn.headers
                return@withContext saavn
            }
        }

        // 6. Smart clean-metadata alternative YouTube Music video search fallback
        if (title.isNotBlank()) {
            val cleaned = MetadataCleaner.clean(title, artist)
            val query = listOf(cleaned.cleanTitle, cleaned.primaryArtist, "audio")
                .filter { it.isNotBlank() }
                .joinToString(" ")
            val altCandidates = YouTubeMusicInnertubeEngine.searchSongs(query, 5)
            for (alt in altCandidates) {
                val altVid = alt.getResolvedVideoId() ?: continue
                if (altVid == cleanVid) continue
                val altStream = tryClientCascade(
                    videoId = altVid,
                    clients = listOf(PlayerClientCatalog.VISIONOS, PlayerClientCatalog.IOS, PlayerClientCatalog.ANDROID_MUSIC),
                    visitorData = VisitorDataManager.getVisitorData(),
                    preferHighBitrate = preferHighBitrate
                ).stream
                if (altStream != null) {
                    val tagged = altStream.copy(sourceEngine = "${altStream.sourceEngine}_ALT")
                    if (cleanVid.isNotBlank()) cacheSuccess(cleanVid, tagged)
                    cacheSuccess(altVid, tagged)
                    return@withContext tagged
                }
            }
        }

        return@withContext null
    }

    private data class CascadeResult(
        val stream: ResolvedStream? = null,
        val sawBotDetection: Boolean = false
    )

    private fun tryClientCascade(
        videoId: String,
        clients: List<PlayerClientSpec>,
        visitorData: String,
        preferHighBitrate: Boolean
    ): CascadeResult {
        var botDetected = false
        for (spec in clients) {
            try {
                val respJson = fetchPlayerJson(videoId, spec, visitorData, sts = null) ?: continue
                captureSidecarMetadata(videoId, spec, respJson)

                val playability = respJson.optJSONObject("playabilityStatus")
                val status = playability?.optString("status", "") ?: ""
                val reason = playability?.optString("reason", "") ?: ""
                if (isBotDetectionReason(status, reason)) {
                    botDetected = true
                    VisitorDataManager.recordBotDetectionStrike(spec.clientName)
                    continue
                }
                if (status != "OK" && !respJson.has("streamingData")) {
                    continue
                }

                val streamingData = respJson.optJSONObject("streamingData") ?: continue
                val candidates = collectSortedAudioFormats(streamingData, preferHighBitrate)
                val headers = spec.mediaHeaders()
                val loudnessDb = extractLoudnessDb(respJson)
                val desc = respJson.optJSONObject("videoDetails")?.optString("shortDescription", "").orEmpty()
                val captions = extractCaptionTracks(respJson)

                for (fmt in candidates) {
                    val rawUrl = fmt.url ?: continue
                    val finalUrl = if (rawUrl.contains("&n=") || rawUrl.contains("?n=")) {
                        YouTubeCipherSolver.solveNParamInUrl(videoId, rawUrl)
                    } else rawUrl

                    if (validateStreamStatus(finalUrl, headers, fmt.contentLengthBytes)) {
                        VisitorDataManager.clearBotStrikes(spec.clientName)
                        return CascadeResult(
                            stream = ResolvedStream(
                                url = finalUrl,
                                sourceEngine = "YOUTUBE_${spec.clientName}",
                                clientName = spec.clientName,
                                itag = fmt.itag,
                                mimeType = fmt.mimeType,
                                bitrateKbps = fmt.bitrateKbps,
                                sampleRateHz = fmt.sampleRateHz,
                                contentLengthBytes = fmt.contentLengthBytes,
                                loudnessDb = loudnessDb,
                                durationMs = fmt.durationMs,
                                headers = headers,
                                resolvedVideoId = videoId,
                                shortDescription = desc,
                                captionTracks = captions
                            ),
                            sawBotDetection = botDetected
                        )
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Client ${spec.clientName} error for $videoId: ${e.message}")
            }
        }
        return CascadeResult(stream = null, sawBotDetection = botDetected)
    }

    private fun tryWebCipherClient(
        videoId: String,
        visitorData: String,
        preferHighBitrate: Boolean
    ): ResolvedStream? {
        return try {
            val spec = PlayerClientCatalog.WEB_REMIX
            val sts = YouTubeCipherSolver.getSignatureTimestamp(videoId)
            val respJson = fetchPlayerJson(videoId, spec, visitorData, sts) ?: return null
            captureSidecarMetadata(videoId, spec, respJson)

            val streamingData = respJson.optJSONObject("streamingData") ?: return null
            val candidates = collectSortedAudioFormats(streamingData, preferHighBitrate, allowCipher = true)
            val headers = spec.mediaHeaders()
            val loudnessDb = extractLoudnessDb(respJson)
            val desc = respJson.optJSONObject("videoDetails")?.optString("shortDescription", "").orEmpty()
            val captions = extractCaptionTracks(respJson)

            for (fmt in candidates) {
                val solvedUrl = when {
                    !fmt.url.isNullOrBlank() -> YouTubeCipherSolver.solveNParamInUrl(videoId, fmt.url)
                    !fmt.signatureCipher.isNullOrBlank() ->
                        YouTubeCipherSolver.deobfuscateSignatureCipher(videoId, fmt.signatureCipher)
                    else -> null
                } ?: continue

                if (validateStreamStatus(solvedUrl, headers, fmt.contentLengthBytes)) {
                    return ResolvedStream(
                        url = solvedUrl,
                        sourceEngine = "YOUTUBE_WEB_CIPHER",
                        clientName = spec.clientName,
                        itag = fmt.itag,
                        mimeType = fmt.mimeType,
                        bitrateKbps = fmt.bitrateKbps,
                        sampleRateHz = fmt.sampleRateHz,
                        contentLengthBytes = fmt.contentLengthBytes,
                        loudnessDb = loudnessDb,
                        durationMs = fmt.durationMs,
                        headers = headers,
                        resolvedVideoId = videoId,
                        shortDescription = desc,
                        captionTracks = captions
                    )
                }
            }
            null
        } catch (e: Exception) {
            Log.w(TAG, "Web cipher resolution error for $videoId: ${e.message}")
            null
        }
    }

    private fun fetchPlayerJson(
        videoId: String,
        spec: PlayerClientSpec,
        visitorData: String,
        sts: Int?
    ): JSONObject? {
        val payload = JSONObject().apply {
            val contextObj = JSONObject().apply {
                put("client", spec.buildClientJson(visitorData))
            }
            put("context", contextObj)
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            if (sts != null) {
                put("playbackContext", JSONObject().apply {
                    put("contentPlaybackContext", JSONObject().apply {
                        put("signatureTimestamp", sts)
                    })
                })
            }
        }

        val reqBuilder = Request.Builder()
            .url(INNERTUBE_PLAYER_URL)
            .header("Content-Type", "application/json")
            .header("User-Agent", spec.userAgent)
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))

        if (visitorData.isNotBlank()) {
            reqBuilder.header("X-Goog-Visitor-Id", visitorData)
        }
        spec.origin?.let { reqBuilder.header("Origin", it) }
        spec.referer?.let { reqBuilder.header("Referer", it) }
        spec.clientIdHeader?.let { reqBuilder.header("X-YouTube-Client-Name", it) }

        return client.newCall(reqBuilder.build()).execute().use { resp ->
            val raw = resp.body?.string() ?: return null
            if (raw.isBlank()) null else JSONObject(raw)
        }
    }

    /**
     * Validates a candidate media URL using Range requests.
     * Probing BOTH chunk 0 AND the final byte (`contentLength - 1`) rejects:
     * - `- Topic` URLs that 403 on CDN read
     * - `IOS` / `ANDROID_VR` 1 MiB preview-capped URLs that succeed at offset 0 but 403 past 1 MiB!
     */
    internal fun validateStreamStatus(
        url: String,
        headers: Map<String, String>,
        contentLengthBytes: Long
    ): Boolean {
        val clen = if (contentLengthBytes > 0L) contentLengthBytes else PlayerClientCatalog.extractContentLengthFromUrl(url)
        val firstRange = "bytes=0-131071"
        if (!executeRangeProbe(url, headers, firstRange)) {
            return false
        }
        if (clen > 1_200_000L) {
            val lastByte = clen - 1L
            if (!executeRangeProbe(url, headers, "bytes=$lastByte-$lastByte")) {
                Log.w(TAG, "Stream rejected: preview cap detected (tail probe failed for clen=$clen)")
                return false
            }
        }
        return true
    }

    private fun executeRangeProbe(url: String, headers: Map<String, String>, rangeHeader: String): Boolean {
        return try {
            val reqBuilder = Request.Builder()
                .url(url)
                .header("Range", rangeHeader)
            headers.forEach { (k, v) -> reqBuilder.header(k, v) }
            probeClient.newCall(reqBuilder.build()).execute().use { resp ->
                resp.code == 206 || resp.code == 200
            }
        } catch (_: Exception) {
            false
        }
    }

    internal data class AudioFormatCandidate(
        val itag: Int,
        val url: String?,
        val signatureCipher: String?,
        val mimeType: String,
        val bitrateKbps: Int,
        val sampleRateHz: Int,
        val contentLengthBytes: Long,
        val durationMs: Long,
        val qualityScore: Int
    )

    internal fun collectSortedAudioFormats(
        streamingData: JSONObject,
        preferHighBitrate: Boolean,
        allowCipher: Boolean = false
    ): List<AudioFormatCandidate> {
        val out = mutableListOf<AudioFormatCandidate>()
        val adaptive = streamingData.optJSONArray("adaptiveFormats") ?: JSONArray()
        for (i in 0 until adaptive.length()) {
            val obj = adaptive.optJSONObject(i) ?: continue
            val mime = obj.optString("mimeType", "")
            if (!mime.startsWith("audio/", ignoreCase = true)) continue
            val url = obj.optString("url", "").takeIf { it.isNotBlank() }
            val cipher = obj.optString("signatureCipher", "")
                .ifBlank { obj.optString("cipher", "") }
                .takeIf { it.isNotBlank() }
            if (url == null && (!allowCipher || cipher == null)) continue

            val bitrateBps = obj.optInt("bitrate", 0)
            val itag = obj.optInt("itag", 0)
            val kbps = (bitrateBps / 1000).coerceAtLeast(if (itag == 251 || itag == 141) 160 else 128)
            val isM4a = mime.contains("mp4", ignoreCase = true) || mime.contains("mp4a", ignoreCase = true)
            val isOpus = mime.contains("opus", ignoreCase = true) || mime.contains("webm", ignoreCase = true)

            // Prefer high-quality Opus 251 / AAC 140 when preferHighBitrate=true, else data-saver lower bitrate
            val score = if (preferHighBitrate) {
                bitrateBps + (if (isOpus) 15_000 else if (isM4a) 10_000 else 0)
            } else {
                -bitrateBps + (if (isM4a) 15_000 else 0)
            }

            out.add(
                AudioFormatCandidate(
                    itag = itag,
                    url = url,
                    signatureCipher = cipher,
                    mimeType = mime.substringBefore(';').ifBlank { "audio/webm" },
                    bitrateKbps = kbps,
                    sampleRateHz = obj.optString("audioSampleRate", "48000").toIntOrNull() ?: 48000,
                    contentLengthBytes = obj.optString("contentLength", "-1").toLongOrNull() ?: -1L,
                    durationMs = obj.optString("approxDurationMs", "0").toLongOrNull() ?: 0L,
                    qualityScore = score
                )
            )
        }

        // Progressive fallback formats (e.g. itag 18 MP4) if no adaptive audio worked
        val progressive = streamingData.optJSONArray("formats") ?: JSONArray()
        for (i in 0 until progressive.length()) {
            val obj = progressive.optJSONObject(i) ?: continue
            val url = obj.optString("url", "").takeIf { it.isNotBlank() } ?: continue
            val mime = obj.optString("mimeType", "video/mp4")
            out.add(
                AudioFormatCandidate(
                    itag = obj.optInt("itag", 18),
                    url = url,
                    signatureCipher = null,
                    mimeType = mime.substringBefore(';'),
                    bitrateKbps = (obj.optInt("bitrate", 96_000) / 1000),
                    sampleRateHz = 44100,
                    contentLengthBytes = obj.optString("contentLength", "-1").toLongOrNull() ?: -1L,
                    durationMs = obj.optString("approxDurationMs", "0").toLongOrNull() ?: 0L,
                    qualityScore = -1_000_000 // last resort after adaptive audio
                )
            )
        }

        return out.sortedByDescending { it.qualityScore }
    }

    internal fun isBotDetectionReason(status: String, reason: String): Boolean {
        if (status.equals("LOGIN_REQUIRED", ignoreCase = true)) return true
        val lower = reason.lowercase()
        return lower.contains("sign in to confirm") ||
            lower.contains("not a bot") ||
            lower.contains("confirm you're not a bot")
    }

    private fun extractLoudnessDb(respJson: JSONObject): Double? {
        val audioCfg = respJson.optJSONObject("playerConfig")?.optJSONObject("audioConfig") ?: return null
        return if (audioCfg.has("loudnessDb")) audioCfg.optDouble("loudnessDb")
        else if (audioCfg.has("perceptualLoudnessDb")) audioCfg.optDouble("perceptualLoudnessDb")
        else null
    }

    private fun extractCaptionTracks(respJson: JSONObject): List<CaptionTrackInfo> {
        val arr = respJson.optJSONObject("captions")
            ?.optJSONObject("playerCaptionsTracklistRenderer")
            ?.optJSONArray("captionTracks") ?: return emptyList()
        val list = mutableListOf<CaptionTrackInfo>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val url = obj.optString("baseUrl", "")
            val lang = obj.optString("languageCode", "en")
            val name = obj.optJSONObject("name")?.optString("simpleText", lang)
                ?: obj.optJSONObject("name")?.optJSONArray("runs")?.optJSONObject(0)?.optString("text", lang)
                ?: lang
            val kind = obj.optString("kind", "")
            if (url.isNotBlank()) {
                list.add(CaptionTrackInfo(url, lang, name, isAutoGenerated = (kind == "asr")))
            }
        }
        return list
    }

    private fun captureSidecarMetadata(videoId: String, spec: PlayerClientSpec, respJson: JSONObject) {
        val desc = respJson.optJSONObject("videoDetails")?.optString("shortDescription", "").orEmpty()
        val loudness = extractLoudnessDb(respJson)
        val captions = extractCaptionTracks(respJson)
        if (desc.isNotBlank() || loudness != null || captions.isNotEmpty()) {
            val prev = metadataRegistry[videoId]
            if (prev == null) {
                metadataRegistry[videoId] = ResolvedStream(
                    url = "",
                    sourceEngine = spec.clientName,
                    clientName = spec.clientName,
                    loudnessDb = loudness,
                    resolvedVideoId = videoId,
                    shortDescription = desc,
                    captionTracks = captions
                )
            } else {
                metadataRegistry[videoId] = prev.copy(
                    loudnessDb = prev.loudnessDb ?: loudness,
                    shortDescription = prev.shortDescription.ifBlank { desc },
                    captionTracks = prev.captionTracks.ifEmpty { captions }
                )
            }
        }
    }

    private fun cacheSuccess(videoId: String, stream: ResolvedStream) {
        urlHeadersRegistry[stream.url] = stream.headers
        if (videoId.isNotBlank()) {
            resolvedCache[videoId] = CachedEntry(stream)
            val prevMeta = metadataRegistry[videoId]
            if (prevMeta != null) {
                metadataRegistry[videoId] = stream.copy(
                    loudnessDb = stream.loudnessDb ?: prevMeta.loudnessDb,
                    shortDescription = stream.shortDescription.ifBlank { prevMeta.shortDescription },
                    captionTracks = stream.captionTracks.ifEmpty { prevMeta.captionTracks }
                )
            } else {
                metadataRegistry[videoId] = stream
            }
        }
    }
}
