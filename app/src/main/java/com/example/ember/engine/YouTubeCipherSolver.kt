package com.example.ember.engine

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.WebView
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight player.js fetcher and WebView JS evaluator for YouTube `signatureCipher`
 * and `n` query-parameter deobfuscation when direct mobile clients are unavailable.
 */
object YouTubeCipherSolver {

    private const val TAG = "EmberCipherSolver"
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cachedPlayerUrl: String? = null

    @Volatile
    private var cachedPlayerScript: String? = null

    @Volatile
    private var cachedSts: Int? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun getSignatureTimestamp(videoId: String): Int? {
        cachedSts?.let { return it }
        ensurePlayerScriptLoaded(videoId)
        return cachedSts
    }

    fun deobfuscateSignatureCipher(videoId: String, signatureCipher: String): String? {
        val ctx = appContext ?: return null
        val params = parseFormParams(signatureCipher)
        val rawUrl = params["url"] ?: return null
        val sParam = params["s"] ?: return null
        val spParam = params["sp"] ?: "sig"

        val js = ensurePlayerScriptLoaded(videoId) ?: return null
        val sigFn = extractSigFunctionName(js) ?: return null
        val nFn = extractNFunctionName(js)

        val nValue = PlayerClientCatalog.extractQueryParam(rawUrl, "n").takeIf { it.isNotBlank() }

        val snippet = buildString {
            append("(function(){try{")
            append(js)
            append(";var s=")
            append(JSONObject.quote(sParam))
            append(";var decSig=typeof ").append(sigFn).append("==='function'?").append(sigFn).append("(s):s;")
            if (nValue != null && nFn != null) {
                append("var nIn=").append(JSONObject.quote(nValue)).append(";")
                append("var decN=typeof ").append(nFn).append("==='function'?").append(nFn).append("(nIn):nIn;")
                append("return JSON.stringify({sig:decSig,n:decN});")
            } else {
                append("return JSON.stringify({sig:decSig,n:null});")
            }
            append("}catch(e){return JSON.stringify({err:String(e)});}})();")
        }

        val evalResult = evaluateJsOnWebView(ctx, snippet) ?: return null
        val json = runCatching { JSONObject(evalResult) }.getOrNull() ?: return null
        if (json.has("err")) {
            Log.w(TAG, "Cipher JS error: ${json.optString("err")}")
            return null
        }
        val solvedSig = json.optString("sig", "").takeIf { it.isNotBlank() } ?: return null
        val solvedN = json.optString("n", "").takeIf { it.isNotBlank() && it != "null" }

        var builder = Uri.parse(rawUrl).buildUpon()
            .appendQueryParameter(spParam, solvedSig)
        if (solvedN != null && nValue != null && solvedN != nValue) {
            builder = replaceQueryParam(builder.build(), "n", solvedN).buildUpon()
        }
        return builder.build().toString()
    }

    fun solveNParamInUrl(videoId: String, url: String): String {
        val ctx = appContext ?: return url
        val nValue = PlayerClientCatalog.extractQueryParam(url, "n")
        if (nValue.isBlank()) return url
        val js = ensurePlayerScriptLoaded(videoId) ?: return url
        val nFn = extractNFunctionName(js) ?: return url

        val snippet = buildString {
            append("(function(){try{")
            append(js)
            append(";var fn=").append(nFn).append(";")
            append("return typeof fn==='function'?String(fn(").append(JSONObject.quote(nValue)).append(")):null;")
            append("}catch(e){return null;}})();")
        }
        val solved = evaluateJsOnWebView(ctx, snippet)?.takeIf { it.isNotBlank() && it != "null" && it != nValue }
            ?: return url
        return replaceQueryParam(Uri.parse(url), "n", solved).toString()
    }

    private fun replaceQueryParam(uri: Uri, key: String, newVal: String): Uri {
        val builder = uri.buildUpon().clearQuery()
        for (param in uri.queryParameterNames) {
            if (param == key) {
                builder.appendQueryParameter(param, newVal)
            } else {
                uri.getQueryParameters(param).forEach { v -> builder.appendQueryParameter(param, v) }
            }
        }
        return builder.build()
    }

    @Synchronized
    private fun ensurePlayerScriptLoaded(videoId: String): String? {
        cachedPlayerScript?.let { return it }
        return try {
            val watchReq = Request.Builder()
                .url("https://www.youtube.com/embed/$videoId")
                .header("User-Agent", DESKTOP_UA)
                .build()
            val html = client.newCall(watchReq).execute().use { resp ->
                if (!resp.isSuccessful) "" else resp.body?.string().orEmpty()
            }
            val stsMatch = Regex(""""STS"\s*:\s*(\d+)""").find(html)
            stsMatch?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { cachedSts = it }

            val jsUrlMatch = Regex(""""jsUrl"\s*:\s*"([^"]+)"""").find(html)
                ?: Regex("""src="(/s/player/[^"]+/base\.js)"""").find(html)
            var jsUrl = jsUrlMatch?.groupValues?.getOrNull(1)?.replace("\\/", "/") ?: return null
            if (jsUrl.startsWith("/")) jsUrl = "https://www.youtube.com$jsUrl"

            if (jsUrl == cachedPlayerUrl && cachedPlayerScript != null) {
                return cachedPlayerScript
            }

            val jsReq = Request.Builder().url(jsUrl).header("User-Agent", DESKTOP_UA).build()
            val script = client.newCall(jsReq).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()
            } ?: return null

            if (cachedSts == null) {
                Regex("""sts:(\d{5})""").find(script)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
                    cachedSts = it
                }
            }
            cachedPlayerUrl = jsUrl
            cachedPlayerScript = script
            script
        } catch (e: Exception) {
            Log.w(TAG, "Player JS fetch failed: ${e.message}")
            null
        }
    }

    internal fun extractSigFunctionName(playerJs: String): String? {
        val patterns = listOf(
            Regex("""[a-zA-Z0-9_$.]+\s*&&\s*\([a-zA-Z0-9_$]+\s*=\s*([a-zA-Z0-9_$]+)\(decodeURIComponent\([a-zA-Z0-9_$.]+\)\)"""),
            Regex("""([a-zA-Z0-9_$]+)\s*=\s*function\(\w\)\{\w=\w\.split\(""\);[^}]+\.join\(""\)\}"""),
            Regex("""\.set\([^,]+,encodeURIComponent\(([a-zA-Z0-9_$]+)\(""")
        )
        for (p in patterns) {
            val match = p.find(playerJs)?.groupValues?.getOrNull(1)
            if (!match.isNullOrBlank()) return match
        }
        return null
    }

    internal fun extractNFunctionName(playerJs: String): String? {
        val patterns = listOf(
            Regex("""\b[a-zA-Z0-9_$]+\.get\("n"\)\)\s*&&\s*\([a-zA-Z0-9_$]+\s*=\s*([a-zA-Z0-9_$]+)(?:\[\d+\])?\("""),
            Regex("""var\s+\w=([a-zA-Z0-9_$]+)\[\d+\]\(\w\)\s*;.*?\.set\("n","""),
            Regex("""([a-zA-Z0-9_$]+)\s*=\s*function\(\w\)\{var\s+\w=\w\.split\(""\)[^}]{0,300}"enhanced_except_""")
        )
        for (p in patterns) {
            val match = p.find(playerJs)?.groupValues?.getOrNull(1)
            if (!match.isNullOrBlank()) return match
        }
        return null
    }

    private fun parseFormParams(raw: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (part in raw.split('&')) {
            val idx = part.indexOf('=')
            if (idx <= 0) continue
            map[Uri.decode(part.substring(0, idx))] = Uri.decode(part.substring(idx + 1))
        }
        return map
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun evaluateJsOnWebView(context: Context, js: String): String? {
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<String?>(null)
        Handler(Looper.getMainLooper()).post {
            var webView: WebView? = null
            try {
                webView = WebView(context).apply {
                    settings.javaScriptEnabled = true
                }
                webView.evaluateJavascript(js) { raw ->
                    resultRef.set(decodeEvaluateJavascriptResult(raw))
                    latch.countDown()
                    webView.destroy()
                }
            } catch (e: Exception) {
                Log.w(TAG, "WebView cipher eval failed: ${e.message}")
                runCatching { webView?.destroy() }
                latch.countDown()
            }
        }
        latch.await(3500, TimeUnit.MILLISECONDS)
        return resultRef.get()
    }

    private fun decodeEvaluateJavascriptResult(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return runCatching {
            JSONArray("[$raw]").getString(0)
        }.getOrElse {
            raw.trim('"')
        }
    }
}
