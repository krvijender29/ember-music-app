package com.example.ember.engine

import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Alternative audio source resolvers modeled after Echo Music's ExtraAudioSources:
 * 1) JioSaavn 320kbps AAC (DES-ECB key `38346591`) — verified 206 playback with zero API keys.
 * 2) Public Piped/Invidious mirror fallback when YouTube player endpoints are blocked on an IP.
 */
object ExtraAudioSources {

    private const val TAG = "EmberExtraAudio"
    private const val JIOSAAVN_DES_KEY = "38346591"

    private val client = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(9, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val PIPED_INSTANCES = listOf(
        "https://pipedapi.kavin.rocks",
        "https://api.piped.private.coffee",
        "https://pipedapi.adminforge.de"
    )

    fun decryptJioSaavnUrl(encryptedMediaUrl: String): String {
        val raw = encryptedMediaUrl.trim()
        if (raw.isBlank()) return ""
        return try {
            val keySpec = SecretKeySpec(JIOSAAVN_DES_KEY.toByteArray(Charsets.US_ASCII), "DES")
            val cipher = Cipher.getInstance("DES/ECB/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, keySpec)
            val decoded = decodeBase64Compat(raw)
            String(cipher.doFinal(decoded), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.w(TAG, "JioSaavn decrypt error: ${e.message}")
            ""
        }
    }

    fun upgradeJioSaavnBitrate(decryptedUrl: String, prefer320: Boolean = true): String {
        if (!prefer320) return decryptedUrl
        return decryptedUrl
            .replace("_96.mp4", "_320.mp4")
            .replace("_160.mp4", "_320.mp4")
    }

    fun resolveFromJioSaavn(
        rawTitle: String,
        rawArtist: String,
        targetDurationMs: Long = 0L,
        preferHighBitrate: Boolean = true,
        probeValidator: (String, Map<String, String>, Long) -> Boolean
    ): ResolvedStream? {
        if (rawTitle.isBlank()) return null
        val cleaned = MetadataCleaner.clean(rawTitle, rawArtist)
        val queryText = listOf(cleaned.cleanTitle, cleaned.primaryArtist)
            .filter { it.isNotBlank() }
            .joinToString(" ")
        if (queryText.isBlank()) return null

        return try {
            val encoded = URLEncoder.encode(queryText, "UTF-8")
            val apiUrl = "https://www.jiosaavn.com/api.php?__call=search.getResults&_format=json&_marker=0&cc=in&includeMetaTags=1&q=$encoded"
            val req = Request.Builder()
                .url(apiUrl)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/134.0.0.0 Safari/537.36")
                .header("Accept", "application/json")
                .build()

            val body = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.string() ?: return null
            }

            val results = JSONObject(body).optJSONArray("results") ?: return null
            val limit = minOf(results.length(), 6)
            for (i in 0 until limit) {
                val item = results.optJSONObject(i) ?: continue
                val songTitle = item.optString("song", "").ifBlank { item.optString("title", "") }
                val singers = item.optString("singers", "")
                    .ifBlank { item.optJSONObject("more_info")?.optJSONObject("artistMap")?.optJSONArray("primary_artists")?.optJSONObject(0)?.optString("name", "").orEmpty() }
                val encUrl = item.optString("encrypted_media_url", "")
                    .ifBlank { item.optJSONObject("more_info")?.optString("encrypted_media_url", "").orEmpty() }
                if (encUrl.isBlank()) continue

                val titleSim = MetadataCleaner.similarityScore(cleaned.cleanTitle, songTitle)
                val artistSim = if (cleaned.primaryArtist.isBlank() || singers.isBlank()) 0.5 else {
                    if (singers.contains(cleaned.primaryArtist, ignoreCase = true)) 1.0
                    else MetadataCleaner.similarityScore(cleaned.primaryArtist, singers)
                }
                if (titleSim < 0.45 && !songTitle.contains(cleaned.cleanTitle, ignoreCase = true)) continue
                if (cleaned.primaryArtist.isNotBlank() && artistSim < 0.25) continue

                val durationSec = item.optString("duration", "0").toLongOrNull()
                    ?: item.optJSONObject("more_info")?.optString("duration", "0")?.toLongOrNull()
                    ?: 0L
                if (targetDurationMs > 20_000L && durationSec > 0L) {
                    val diffMs = kotlin.math.abs(durationSec * 1000L - targetDurationMs)
                    if (diffMs > 25_000L) continue
                }

                val baseDecrypted = decryptJioSaavnUrl(encUrl)
                if (baseDecrypted.isBlank()) continue
                val candidateUrls = listOf(
                    upgradeJioSaavnBitrate(baseDecrypted, preferHighBitrate),
                    baseDecrypted
                ).distinct()

                val headers = PlayerClientCatalog.headersForStreamUrl(candidateUrls.first())
                for (candidate in candidateUrls) {
                    if (probeValidator(candidate, headers, -1L)) {
                        val kbps = if (candidate.contains("_320.")) 320 else if (candidate.contains("_160.")) 160 else 96
                        return ResolvedStream(
                            url = candidate,
                            sourceEngine = "JIOSAAVN_${kbps}",
                            clientName = "JIOSAAVN",
                            mimeType = "audio/mp4",
                            bitrateKbps = kbps,
                            sampleRateHz = 44100,
                            durationMs = durationSec * 1000L,
                            headers = headers
                        )
                    }
                }
            }
            null
        } catch (e: Exception) {
            Log.w(TAG, "JioSaavn fallback failed: ${e.message}")
            null
        }
    }

    fun resolveFromPiped(
        videoId: String,
        probeValidator: (String, Map<String, String>, Long) -> Boolean
    ): ResolvedStream? {
        if (videoId.isBlank()) return null
        for (base in PIPED_INSTANCES) {
            try {
                val req = Request.Builder()
                    .url("$base/streams/$videoId")
                    .header("User-Agent", "EmberMusic/2.5.5")
                    .build()
                val body = client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) "" else resp.body?.string().orEmpty()
                }
                if (body.isBlank() || !body.trimStart().startsWith("{")) continue
                val json = JSONObject(body)
                val streams = json.optJSONArray("audioStreams") ?: continue

                var bestUrl = ""
                var bestBitrate = 0
                var bestMime = "audio/mp4"
                var bestClen = -1L
                for (i in 0 until streams.length()) {
                    val s = streams.optJSONObject(i) ?: continue
                    val u = s.optString("url", "")
                    val br = s.optInt("bitrate", 0)
                    val mime = s.optString("mimeType", "audio/mp4")
                    val clen = s.optLong("contentLength", -1L)
                    if (u.startsWith("http") && br > bestBitrate) {
                        bestUrl = u
                        bestBitrate = br
                        bestMime = mime
                        bestClen = clen
                    }
                }
                if (bestUrl.isNotBlank()) {
                    val headers = PlayerClientCatalog.headersForStreamUrl(bestUrl)
                    if (probeValidator(bestUrl, headers, bestClen)) {
                        return ResolvedStream(
                            url = bestUrl,
                            sourceEngine = "PIPED_MIRROR",
                            clientName = "PIPED",
                            mimeType = bestMime,
                            bitrateKbps = (bestBitrate / 1000).coerceAtLeast(128),
                            contentLengthBytes = bestClen,
                            durationMs = json.optLong("duration", 0L) * 1000L,
                            headers = headers,
                            resolvedVideoId = videoId
                        )
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Piped mirror $base failed: ${e.message}")
            }
        }
        return null
    }

    private fun decodeBase64Compat(input: String): ByteArray {
        return try {
            Base64.decode(input, Base64.DEFAULT)
        } catch (_: Throwable) {
            java.util.Base64.getDecoder().decode(input)
        }
    }
}
