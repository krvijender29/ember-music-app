package com.example.ember

import com.example.ember.engine.EmberAudioEngine
import org.junit.Assert.*
import org.junit.Test

class SpotifyImportParserTest {

    @Test
    fun recognizesAllSpotifyLinkFormats() {
        assertTrue(EmberAudioEngine.isSpotifyUrl("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M?si=abc"))
        assertTrue(EmberAudioEngine.isSpotifyUrl("https://open.spotify.com/intl-en/album/4yP0hdKOZPNshxUOjY0cZj"))
        assertTrue(EmberAudioEngine.isSpotifyUrl("https://open.spotify.com/track/0VjIjW4GlUZAMYd2vXMi3b"))
        assertTrue(EmberAudioEngine.isSpotifyUrl("https://spotify.link/abcDEF123"))
        assertTrue(EmberAudioEngine.isSpotifyUrl("spotify:playlist:37i9dQZF1DXcBWIGoYBM5M"))
        assertFalse(EmberAudioEngine.isSpotifyUrl("https://music.youtube.com/watch?v=abc"))
        assertFalse(EmberAudioEngine.isSpotifyUrl("Arijit Singh"))
    }

    @Test
    fun extractsUrlFromMobileShareText() {
        val shared = "Check out this playlist! https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M?si=12345."
        val extracted = EmberAudioEngine.extractSpotifyUrlFromText(shared)
        assertEquals("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M?si=12345", extracted)

        val ref = EmberAudioEngine.parseSpotifyEntityRef(extracted)
        assertEquals(Pair("playlist", "37i9dQZF1DXcBWIGoYBM5M"), ref)
    }

    @Test
    fun parsesIntlAlbumAndUriRefs() {
        assertEquals(
            Pair("album", "4yP0hdKOZPNshxUOjY0cZj"),
            EmberAudioEngine.parseSpotifyEntityRef("https://open.spotify.com/intl-fr/album/4yP0hdKOZPNshxUOjY0cZj?si=x")
        )
        assertEquals(
            Pair("track", "0VjIjW4GlUZAMYd2vXMi3b"),
            EmberAudioEngine.parseSpotifyEntityRef("spotify:track:0VjIjW4GlUZAMYd2vXMi3b")
        )
        assertNull(EmberAudioEngine.parseSpotifyEntityRef("https://spotify.link/short123"))
    }

    @Test
    fun formatsDurationsAndDecodesEntities() {
        assertEquals(Pair(179, "2:59"), EmberAudioEngine.formatDuration(178822L))
        assertEquals(Pair(0, "--:--"), EmberAudioEngine.formatDuration(0L))
        assertEquals("Rock & Roll '24", EmberAudioEngine.decodeHtml("Rock &amp; Roll&#x27;s".replace("&#x27;s", " &#39;24")))
        assertEquals("She ain't easy", EmberAudioEngine.decodeHtml("She ain&#39;t\u00A0easy"))
    }
}
