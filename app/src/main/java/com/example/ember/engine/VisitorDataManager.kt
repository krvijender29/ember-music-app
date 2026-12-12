package com.example.ember.engine

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Fetches, caches, and rotates YouTube `visitorData` tokens and tracks per-track client refusals
 * so bot-gated or 403-refused clients are skipped and visitor sessions are refreshed automatically.
 */
object VisitorDataManager {

    private const val TAG = "EmberVisitorData"
    private const val SW_JS_DATA_URL = "https://music.youtube.com/sw.js_data"
    private const val VISITOR_DATA_TTL_MS = 20 * 60 * 1000L
    private val VISITOR_REGEX = Regex("""\"(Cg[ts][a-zA-Z0-9_%-]{10,})\"""")

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var cachedVisitorData: String? = null

    @Volatile
    private var fetchedAtMs: Long = 0L

    private val trackRefusedClients = ConcurrentHashMap<String, MutableSet<String>>()
    private val botStrikeClients = ConcurrentHashMap<String, Int>()

    @Synchronized
    fun getVisitorData(forceRefresh: Boolean = false): String {
        val now = System.currentTimeMillis()
        val existing = cachedVisitorData
        if (!forceRefresh && !existing.isNullOrBlank() && (now - fetchedAtMs) < VISITOR_DATA_TTL_MS) {
            return existing
        }

        val fresh = fetchFromSwJsData()
        if (!fresh.isNullOrBlank()) {
            cachedVisitorData = fresh
            fetchedAtMs = now
            return fresh
        }
        return existing ?: ""
    }

    @Synchronized
    fun rotateVisitorData(): String {
        cachedVisitorData = null
        fetchedAtMs = 0L
        return getVisitorData(forceRefresh = true)
    }

    fun markClientRefusedForTrack(videoId: String, clientName: String) {
        if (videoId.isBlank() || clientName.isBlank()) return
        val set = trackRefusedClients.getOrPut(videoId) { java.util.Collections.synchronizedSet(mutableSetOf()) }
        set.add(clientName)
    }

    fun getRefusedClientsForTrack(videoId: String): Set<String> {
        return trackRefusedClients[videoId]?.toSet() ?: emptySet()
    }

    fun clearRefusedClientsForTrack(videoId: String) {
        trackRefusedClients.remove(videoId)
    }

    fun recordBotDetectionStrike(clientName: String): Boolean {
        val strikes = botStrikeClients.compute(clientName) { _, cur -> (cur ?: 0) + 1 } ?: 1
        return strikes >= 2
    }

    fun clearBotStrikes(clientName: String) {
        botStrikeClients.remove(clientName)
    }

    private fun fetchFromSwJsData(): String? {
        return try {
            val req = Request.Builder()
                .url(SW_JS_DATA_URL)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
                )
                .header("Accept", "*/*")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                parseVisitorDataFromResponse(body)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed fetching visitorData: ${e.message}")
            null
        }
    }

    internal fun parseVisitorDataFromResponse(rawBody: String): String? {
        val cleaned = rawBody.removePrefix(")]}'").trim()
        return VISITOR_REGEX.find(cleaned)?.groupValues?.getOrNull(1)
    }
}
