package com.example.ember.util

import coil.intercept.Interceptor
import coil.request.ErrorResult
import coil.request.ImageResult

/**
 * Coil Interceptor ported from Echo Music's `YouTubeThumbnailFallbackInterceptor`:
 * Automatically falls back through YouTube's thumbnail resolution ladder
 * (`maxresdefault` -> `sddefault` -> `hq720` -> `hqdefault` -> `mqdefault`) whenever a
 * high-resolution thumbnail URL returns HTTP 404.
 */
class YouTubeThumbnailInterceptor : Interceptor {

    companion object {
        private val YT_THUMB_REGEX = Regex("""https://i\.ytimg\.com/vi/([A-Za-z0-9_-]{11})/([^/?]+)(\?.*)?""")
        private val FALLBACK_ORDER = listOf(
            "maxresdefault.jpg",
            "sddefault.jpg",
            "hq720.jpg",
            "hqdefault.jpg",
            "mqdefault.jpg"
        )

        fun nextFallbackUrl(currentUrl: String): String? {
            val match = YT_THUMB_REGEX.find(currentUrl) ?: return null
            val videoId = match.groupValues[1]
            val currentFile = match.groupValues[2]
            val idx = FALLBACK_ORDER.indexOfFirst { it.equals(currentFile, ignoreCase = true) }
            val nextIdx = if (idx == -1) FALLBACK_ORDER.indexOf("hqdefault.jpg") else idx + 1
            if (nextIdx !in FALLBACK_ORDER.indices) return null
            return "https://i.ytimg.com/vi/$videoId/${FALLBACK_ORDER[nextIdx]}"
        }
    }

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val result = chain.proceed(chain.request)
        if (result !is ErrorResult) return result

        val origUrl = chain.request.data?.toString() ?: return result
        var candidate = nextFallbackUrl(origUrl)
        while (candidate != null) {
            val retryReq = chain.request.newBuilder()
                .data(candidate)
                .build()
            val retryResult = chain.proceed(retryReq)
            if (retryResult !is ErrorResult) return retryResult
            candidate = nextFallbackUrl(candidate)
        }
        return result
    }
}
