package com.example.ember.engine

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Fetches and caches SponsorBlock non-music / intro / outro / sponsor segments
 * modeled directly after Echo Music's `SponsorBlockRepository.kt`.
 */
object SponsorBlockManager {

    private const val TAG = "EmberSponsorBlock"
    private const val CACHE_TTL_MS = 15 * 60 * 1000L
    private const val CATEGORIES_JSON =
        """["sponsor","selfpromo","interaction","intro","outro","music_offtopic","preview"]"""

    data class SkipSegment(
        val uuid: String,
        val category: String,
        val startMs: Long,
        val endMs: Long
    ) {
        fun readableLabel(): String = when (category) {
            "music_offtopic" -> "Non-music section"
            "intro" -> "Intro"
            "outro" -> "Outro"
            "sponsor" -> "Sponsor"
            "selfpromo" -> "Self-promotion"
            "interaction" -> "Interaction reminder"
            "preview" -> "Preview / recap"
            else -> "Skipped segment"
        }
    }

    private data class CacheEntry(
        val segments: List<SkipSegment>,
        val fetchedAtMs: Long = System.currentTimeMillis()
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    private val segmentsCache = ConcurrentHashMap<String, CacheEntry>()
    private val skippedUuids = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private var lastSkippedTrackKey: String = ""

    fun onTrackChanged(videoId: String) {
        if (lastSkippedTrackKey != videoId) {
            lastSkippedTrackKey = videoId
            skippedUuids.clear()
        }
    }

    suspend fun getSegments(videoId: String): List<SkipSegment> = withContext(Dispatchers.IO) {
        val cleanVid = videoId.trim()
        if (cleanVid.length != 11) return@withContext emptyList()

        segmentsCache[cleanVid]?.let { entry ->
            if (System.currentTimeMillis() - entry.fetchedAtMs < CACHE_TTL_MS) {
                return@withContext entry.segments
            }
        }

        return@withContext try {
            val encodedCats = URLEncoder.encode(CATEGORIES_JSON, "UTF-8")
            val url = "https://sponsor.ajay.app/api/skipSegments?videoID=$cleanVid&categories=$encodedCats"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "EmberMusic/2.5.5")
                .build()
            val segments = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    emptyList()
                } else {
                    val body = resp.body?.string().orEmpty()
                    parseSegmentsJson(body)
                }
            }
            segmentsCache[cleanVid] = CacheEntry(segments)
            segments
        } catch (e: Exception) {
            Log.d(TAG, "SponsorBlock lookup failed for $cleanVid: ${e.message}")
            emptyList()
        }
    }

    internal fun parseSegmentsJson(jsonStr: String): List<SkipSegment> {
        val trimmed = jsonStr.trim()
        if (!trimmed.startsWith("[")) return emptyList()
        val arr = JSONArray(trimmed)
        val result = mutableListOf<SkipSegment>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val seg = item.optJSONArray("segment") ?: continue
            if (seg.length() < 2) continue
            val startMs = (seg.optDouble(0, 0.0) * 1000.0).toLong()
            val endMs = (seg.optDouble(1, 0.0) * 1000.0).toLong()
            if (endMs - startMs < 1500L) continue
            val uuid = item.optString("UUID", "").ifBlank { "${startMs}_${endMs}" }
            val category = item.optString("category", "sponsor")
            result.add(SkipSegment(uuid, category, startMs, endMs))
        }
        return result.sortedBy { it.startMs }
    }

    fun checkActiveSegment(videoId: String, positionMs: Long): SkipSegment? {
        val cached = segmentsCache[videoId]?.segments ?: return null
        for (seg in cached) {
            if (skippedUuids.contains(seg.uuid)) continue
            if (positionMs in seg.startMs until (seg.endMs - 800L)) {
                skippedUuids.add(seg.uuid)
                return seg
            }
        }
        return null
    }
}
