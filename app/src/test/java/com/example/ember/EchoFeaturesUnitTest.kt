package com.example.ember

import com.example.ember.engine.ChunkedDataSource
import com.example.ember.engine.EmberLyricsEngine
import com.example.ember.engine.ExtraAudioSources
import com.example.ember.engine.MetadataCleaner
import com.example.ember.engine.PlaybackCutoffGuard
import com.example.ember.engine.PlayerClientCatalog
import com.example.ember.engine.VisitorDataManager
import com.example.ember.engine.YouTubeCipherSolver
import com.example.ember.util.YouTubeThumbnailInterceptor
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

class EchoFeaturesUnitTest {

    @Test
    fun metadataCleanerStripsNoiseAndExtractsFeaturing() {
        val cleaned = MetadataCleaner.clean(
            rawTitle = "The Weeknd - Starboy (Official Music Video) ft. Daft Punk | 4K #shorts",
            rawArtist = "TheWeekndVEVO"
        )
        assertEquals("Starboy", cleaned.cleanTitle)
        assertEquals("The Weeknd", cleaned.primaryArtist)
        assertTrue(cleaned.featuredArtists.any { it.contains("Daft Punk", ignoreCase = true) })

        val topicClean = MetadataCleaner.clean("Like That", "Future - Topic")
        assertEquals("Like That", topicClean.cleanTitle)
        assertEquals("Future", topicClean.primaryArtist)

        val remixClean = MetadataCleaner.clean("Kesariya (Acoustic Version)", "Arijit Singh, Pritam")
        assertEquals("Kesariya", remixClean.cleanTitle)
        assertEquals(MetadataCleaner.VersionType.ACOUSTIC, remixClean.version)
        assertEquals("Arijit Singh", remixClean.primaryArtist)
        assertTrue(remixClean.featuredArtists.contains("Pritam"))
    }

    @Test
    fun playerClientHeadersMatchUrlClientParam() {
        val visionUrl = "https://rr3---sn-gwpa-qxal.googlevideo.com/videoplayback?itag=251&c=VISIONOS&clen=4546668&expire=1999999999"
        val visionHeaders = PlayerClientCatalog.headersForStreamUrl(visionUrl)
        assertTrue(visionHeaders["User-Agent"]!!.contains("Safari"))
        assertEquals("https://www.youtube.com", visionHeaders["Origin"])
        assertEquals(4546668L, PlayerClientCatalog.extractContentLengthFromUrl(visionUrl))
        assertFalse(PlayerClientCatalog.isUrlExpired(visionUrl, nowSec = 1000L))

        val iosUrl = "https://rr1.googlevideo.com/videoplayback?c=IOS&expire=100"
        val iosHeaders = PlayerClientCatalog.headersForStreamUrl(iosUrl)
        assertTrue(iosHeaders["User-Agent"]!!.contains("com.google.ios.youtube"))
        assertNull(iosHeaders["Origin"])
        assertTrue(PlayerClientCatalog.isUrlExpired(iosUrl, nowSec = 500L))

        val saavnHeaders = PlayerClientCatalog.headersForStreamUrl("https://aac.saavncdn.com/871/track_320.mp4")
        assertEquals("https://www.jiosaavn.com", saavnHeaders["Origin"])
    }

    @Test
    fun visitorDataParserHandlesXssiPrefix() {
        val raw = ")]}'\n{\"cfg\":[\"Cgs3TG5lM2djc253ayiMjfXYBjIKCgJJThIEGgAgFw%3D%3D\"]}"
        val vd = VisitorDataManager.parseVisitorDataFromResponse(raw)
        assertEquals("Cgs3TG5lM2djc253ayiMjfXYBjIKCgJJThIEGgAgFw%3D%3D", vd)
        assertNull(VisitorDataManager.parseVisitorDataFromResponse("{}"))
    }

    @Test
    fun chunkedDataSourceComputesBoundedRanges() {
        val chunkSize = 768 * 1024L
        val first = ChunkedDataSource.computeNextChunkSpec(0L, -1L, 2_000_000L, chunkSize)
        assertNotNull(first)
        assertEquals(0L, first!!.start)
        assertEquals(chunkSize - 1L, first.endInclusive)
        assertEquals(chunkSize, first.length)

        val tail = ChunkedDataSource.computeNextChunkSpec(1_600_000L, -1L, 2_000_000L, chunkSize)
        assertNotNull(tail)
        assertEquals(1_600_000L, tail!!.start)
        assertEquals(1_999_999L, tail.endInclusive)
        assertEquals(400_000L, tail.length)

        val pastEof = ChunkedDataSource.computeNextChunkSpec(2_000_000L, -1L, 2_000_000L, chunkSize)
        assertNull(pastEof)
    }

    @Test
    fun playbackCutoffGuardDetectsPrematureEndsOnly() {
        val premature = PlaybackCutoffGuard.evaluatePrematureEnd(
            positionMs = 45_000L,
            reportedDurationMs = 210_000L,
            canonicalDurationMs = 210_000L
        )
        assertTrue(premature.isPremature)
        assertEquals(45_000L, premature.resumePositionMs)

        val normalEnd = PlaybackCutoffGuard.evaluatePrematureEnd(
            positionMs = 207_500L,
            reportedDurationMs = 210_000L,
            canonicalDurationMs = 210_000L
        )
        assertFalse(normalEnd.isPremature)
    }

    @Test
    fun jioSaavnDesDecryptionAnd320UpgradeWork() {
        val plainUrl = "https://aac.saavncdn.com/871/c2febd353f3a076a406fa37510f31f9f_96.mp4"
        val cipher = Cipher.getInstance("DES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec("38346591".toByteArray(Charsets.US_ASCII), "DES"))
        val encryptedB64 = Base64.getEncoder().encodeToString(cipher.doFinal(plainUrl.toByteArray(Charsets.UTF_8)))

        val decrypted = ExtraAudioSources.decryptJioSaavnUrl(encryptedB64)
        assertEquals(plainUrl, decrypted)
        assertEquals(
            "https://aac.saavncdn.com/871/c2febd353f3a076a406fa37510f31f9f_320.mp4",
            ExtraAudioSources.upgradeJioSaavnBitrate(decrypted, prefer320 = true)
        )
    }

    @Test
    fun lyricsParserSupportsLrcAndYouTubeTimedText() {
        val lrc = "[00:16.47] I'm tryna put you\n[00:18.86][01:02.50] Multi-timestamp line"
        val parsed = EmberLyricsEngine.parseLrcContent(lrc)
        assertEquals(3, parsed.size)
        assertEquals(16_470L, parsed[0].timeMs)
        assertEquals("I'm tryna put you", parsed[0].text)
        assertEquals(62_500L, parsed[2].timeMs)
        assertEquals("[01:02.50]", EmberLyricsEngine.formatLrcTimestamp(62_500L))

        val xml = "<transcript><text start=\"12.5\" dur=\"2.0\">First &amp; second</text></transcript>"
        val xmlLines = EmberLyricsEngine.parseYouTubeTimedTextXml(xml)
        assertEquals(1, xmlLines.size)
        assertEquals(12_500L, xmlLines[0].timeMs)
        assertEquals("First & second", xmlLines[0].text)
    }

    @Test
    fun thumbnailInterceptorFallsBackAcrossResolutionLadder() {
        val base = "https://i.ytimg.com/vi/Rr1Cdli5nE8"
        assertEquals("$base/sddefault.jpg", YouTubeThumbnailInterceptor.nextFallbackUrl("$base/maxresdefault.jpg"))
        assertEquals("$base/hq720.jpg", YouTubeThumbnailInterceptor.nextFallbackUrl("$base/sddefault.jpg"))
        assertEquals("$base/hqdefault.jpg", YouTubeThumbnailInterceptor.nextFallbackUrl("$base/hq720.jpg"))
        assertEquals("$base/mqdefault.jpg", YouTubeThumbnailInterceptor.nextFallbackUrl("$base/hqdefault.jpg"))
        assertNull(YouTubeThumbnailInterceptor.nextFallbackUrl("$base/mqdefault.jpg"))
    }

    @Test
    fun cipherSolverExtractsSigAndNFunctionNames() {
        val sampleJs = """
            var foo=function(a){return a};
            a.D && (b=xZa(decodeURIComponent(a.s)));
            b.get("n")) && (b=nTransformFn(c)
        """.trimIndent()
        assertEquals("xZa", YouTubeCipherSolver.extractSigFunctionName(sampleJs))
        assertEquals("nTransformFn", YouTubeCipherSolver.extractNFunctionName(sampleJs))
    }
}
