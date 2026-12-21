package com.mochyy.mochymusic.importer.account

import com.mochyy.mochymusic.importer.SoundCloudLink
import com.mochyy.mochymusic.ui.screens.settings.importsync.isAllowedRequestUrl
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundCloudImportTest {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Test
    fun cookiesDecodeOauthAndLegacyTokenAndIgnoreEmptyValues() {
        val tokens = soundCloudCookieTokens(
            "visitor=abc; oauth_token=abc%2Fdef%3D; auth_token=legacy-token; oauth_token=; other=x",
        )
        assertEquals(listOf("abc/def=", "legacy-token"), tokens)
        assertEquals(listOf("legacy-token"), soundCloudCookieTokens("oauth_token=; auth_token=legacy-token"))
        assertTrue(soundCloudCookieTokens(null).isEmpty())
        assertTrue(soundCloudCookieTokens("oauth_token=; auth_token=").isEmpty())
    }

    @Test
    fun capturedCredentialsKeepsNewestUntriedSoundCloudTokensAndClearsThem() {
        val credentials = CapturedCredentials()
        credentials.addSoundCloudToken("short")
        credentials.addSoundCloudToken("token-one-123456")
        credentials.addSoundCloudToken("token-two-abcdef")
        assertEquals(listOf("token-two-abcdef", "token-one-123456"), credentials.untriedSoundCloudTokens())

        credentials.markTried("token-two-abcdef")
        assertEquals(listOf("token-one-123456"), credentials.untriedSoundCloudTokens())

        credentials.clear()
        assertTrue(credentials.untriedSoundCloudTokens().isEmpty())
    }

    @Test
    fun meProfileAndPlaylistPagesMapToAccountModels() {
        val me = parseSoundCloudMe(
            """
            {
              "id": 12345,
              "username": "alice",
              "full_name": "Alice Example",
              "avatar_url": "https://i1.sndcdn.com/avatars-123-large.jpg",
              "permalink": "alice",
              "permalink_url": "https://soundcloud.com/alice"
            }
            """.trimIndent(),
        )
        assertNotNull(me)
        assertEquals("12345", me!!.id)
        assertEquals("alice", me.username)
        assertEquals("Alice Example", me.displayName)
        assertEquals("https://i1.sndcdn.com/avatars-123-t500x500.jpg", me.avatarUrl)
        assertEquals("https://soundcloud.com/alice", me.permalinkUrl)

        val playlist = parseSoundCloudPlaylist(
            json.parseToJsonElement(
                """
                {
                  "id": 999,
                  "title": "Roadtrip",
                  "track_count": 12,
                  "user": {"username": "alice"},
                  "artwork_url": "https://i1.sndcdn.com/artworks-999-large.jpg"
                }
                """.trimIndent(),
            ).jsonObject,
        )
        assertNotNull(playlist)
        assertEquals("999", playlist!!.id)
        assertEquals("Roadtrip", playlist.name)
        assertEquals(12, playlist.trackCount)
        assertEquals("by alice", playlist.subtitle)
        assertEquals("https://i1.sndcdn.com/artworks-999-t500x500.jpg", playlist.coverUrl)

        val empty = parseSoundCloudPlaylist(
            json.parseToJsonElement(
                """
                {"id": 1000, "title": "Saved", "tracks": [1, 2, 3, 4], "user": {"username": "alice"}}
                """.trimIndent(),
            ).jsonObject,
        )
        assertEquals(4, empty?.trackCount)
        assertNull(parseSoundCloudPlaylist(json.parseToJsonElement("""{"title": "No id"}""").jsonObject))
    }

    @Test
    fun trackMappingSkipsPreviewOnlyUnstreamableAndFairPlayOnlyTracks() {
        val playable = json.parseToJsonElement(
            """
            {
              "id": 42,
              "title": "Hello",
              "duration": 180000,
              "streamable": true,
              "policy": "ALLOW",
              "isrc": "USRC17607839",
              "publisher_metadata": {"artist": "The Artist", "album_title": "The Album"},
              "user": {"username": "uploader"},
              "media": {"transcodings": [{"format": {"protocol": "hls"}}]}
            }
            """.trimIndent(),
        ).jsonObject
        val track = SoundCloudLink.parseTrack(playable, requirePlayable = true)!!
        assertEquals("Hello", track.title)
        assertEquals("The Artist", track.artist)
        assertEquals("The Album", track.album)
        assertEquals(180_000L, track.durationMs)
        assertEquals("soundcloud:track:42", track.sourceId)
        assertEquals("USRC17607839", track.isrc)

        fun variant(changes: String): JsonObject =
            json.parseToJsonElement(
                """
                {
                  "id": 43,
                  "title": "Preview",
                  "duration": 30000,
                  $changes
                }
                """.trimIndent(),
            ).jsonObject

        assertNull(SoundCloudLink.parseTrack(variant(""""streamable": true, "policy": "SNIP""""), requirePlayable = true))
        assertNull(SoundCloudLink.parseTrack(variant(""""streamable": false, "policy": "ALLOW""""), requirePlayable = true))
        assertNull(
            SoundCloudLink.parseTrack(
                variant(""""streamable": true, "policy": "ALLOW", "media": {"transcodings": [{"format": {"protocol": "cbc-encrypted-hls"}}]}"""),
                requirePlayable = true,
            ),
        )
        assertNotNull(
            SoundCloudLink.parseTrack(
                variant(""""streamable": true, "policy": "ALLOW", "media": {"transcodings": [{"format": {"protocol": "ctr-encrypted-hls"}}]}"""),
                requirePlayable = true,
            ),
        )
    }

    @Test
    fun clientIdQueryBuildingHandlesSeparatorsEncodingAndReplacement() {
        assertEquals(
            "https://api-v2.soundcloud.com/me?client_id=abc123",
            SoundCloudLink.withClientId("https://api-v2.soundcloud.com/me", "abc123"),
        )
        assertEquals(
            "https://api-v2.soundcloud.com/search?q=x&client_id=abc123",
            SoundCloudLink.withClientId("https://api-v2.soundcloud.com/search?q=x", "abc123"),
        )
        assertEquals(
            "https://api-v2.soundcloud.com/me?client_id=new&limit=1",
            SoundCloudLink.withClientId("https://api-v2.soundcloud.com/me?client_id=old&limit=1", "new"),
        )
        assertEquals(
            "https://api-v2.soundcloud.com/me?client_id=a%2Fb",
            SoundCloudLink.withClientId("https://api-v2.soundcloud.com/me?client_id=old", "a/b"),
        )
    }

    @Test
    fun soundCloudSignInOriginsAllowApiAndCdnHostsOnly() {
        val service = AccountService.SOUNDCLOUD
        assertEquals("soundcloud", service.route)
        assertEquals("https://soundcloud.com/signin", service.loginUrl)
        assertTrue(service.desktopSite)
        assertTrue(service.playerOrigins.contains("https://soundcloud.com"))
        val origins = service.playerOrigins
        val apiHosts = service.apiHosts
        assertTrue(isAllowedRequestUrl("https://api-v2.soundcloud.com/me", origins, apiHosts))
        assertTrue(isAllowedRequestUrl("https://soundcloud.com/signin", origins, apiHosts))
        assertTrue(isAllowedRequestUrl("https://a-v2.sndcdn.com/assets/app.js", origins, apiHosts))
        assertFalse(isAllowedRequestUrl("https://api-v2.soundcloud.com.evil.com/me", origins, apiHosts))
        assertFalse(isAllowedRequestUrl("http://api-v2.soundcloud.com/me", origins, apiHosts))
    }
}
