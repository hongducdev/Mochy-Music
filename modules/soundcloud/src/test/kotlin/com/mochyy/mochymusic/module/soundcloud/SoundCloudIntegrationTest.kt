package com.mochyy.mochymusic.module.soundcloud

import com.mochyy.mochymusic.module.AccountState
import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.HttpResponse
import com.mochyy.mochymusic.module.ModuleHost
import com.mochyy.mochymusic.module.ModuleStorage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createTempDirectory

class SoundCloudIntegrationTest {

    private fun resource(name: String): String =
        requireNotNull(javaClass.classLoader?.getResource(name)) { "missing fixture $name" }.readText()

    private inner class FakeHost(val routes: (HttpRequest) -> HttpResponse? = { null }) : ModuleHost {
        val requests = Collections.synchronizedList(ArrayList<HttpRequest>())
        val logs = Collections.synchronizedList(ArrayList<String>())
        val stored = ConcurrentHashMap<String, String>()
        override val storage = object : ModuleStorage {
            override fun get(key: String) = stored[key]
            override fun set(key: String, value: String?) {
                if (value == null) stored.remove(key) else stored[key] = value
            }
        }

        override fun http(request: HttpRequest): HttpResponse {
            requests += request
            return routes(request) ?: when {
                request.url == "https://soundcloud.com/" ->
                    HttpResponse(200, """<html><script src="https://a-v2.sndcdn.com/assets/app-int.js"></script></html>""".toByteArray())
                request.url == "https://a-v2.sndcdn.com/assets/app-int.js" ->
                    HttpResponse(200, """window.x={client_id:"$ClientId"}""".toByteArray())
                request.url == "https://api-v2.soundcloud.com/me?client_id=$ClientId" ->
                    HttpResponse(200, resource("integration_me.json").toByteArray())
                request.url.startsWith("https://api-v2.soundcloud.com/tracks?ids=") ->
                    HttpResponse(200, resource("integration_tracks_by_ids.json").toByteArray())
                else -> HttpResponse(404, ByteArray(0))
            }
        }

        override fun log(message: String) {
            logs += message
        }

        override val folder: File = createTempDirectory("soundcloud-int").toFile()
    }

    private fun signedIn(routes: (HttpRequest) -> HttpResponse? = { null }): Pair<SoundCloudModule, FakeHost> {
        val host = FakeHost(routes)
        host.stored["client_id"] = ClientId
        host.stored["oauth_token"] = Token
        host.stored["user_id"] = "1001"
        host.stored["account_label"] = "testuser"
        host.stored["profile_name"] = "Test User"
        host.stored["profile_handle"] = "testuser"
        host.stored["profile_url"] = "https://soundcloud.com/testuser"
        host.stored["profile_avatar"] = "https://i1.sndcdn.com/avatars-1001-t500x500.jpg"
        host.stored["likes_count"] = "2"
        val module = SoundCloudModule().also { it.attach(host) }
        return module to host
    }

    private fun signedOut(routes: (HttpRequest) -> HttpResponse? = { null }): Pair<SoundCloudModule, FakeHost> {
        val host = FakeHost(routes)
        host.stored["client_id"] = ClientId
        val module = SoundCloudModule().also { it.attach(host) }
        return module to host
    }

    private fun queryParam(url: String, name: String): String? =
        url.substringAfter('?', "").split('&')
            .firstOrNull { it.startsWith("$name=") }
            ?.substringAfter('=')
            ?.let { URLDecoder.decode(it, "UTF-8") }

    private fun jwtPart(text: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(StandardCharsets.UTF_8))

    private fun jwtWithExp(expSeconds: Long?): String {
        val payload = if (expSeconds == null) """{"sub":"1001"}""" else """{"exp":$expSeconds}"""
        return "${jwtPart("""{"alg":"HS256"}""")}.${jwtPart(payload)}.signature-1234567890"
    }

    private fun bodyIds(request: HttpRequest): List<String> {
        val root = Json.parseToJsonElement(request.body!!.decodeToString()) as JsonObject
        val arr = (root["playlist"] as JsonObject)["tracks"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { element ->
            when (element) {
                is JsonObject -> (element["id"] as? JsonPrimitive)?.contentOrNull
                is JsonPrimitive -> element.contentOrNull
                else -> null
            }
        }
    }

    @Test
    fun `captures a url decoded oauth cookie without http, verifies me, persists and signs out`() = runBlocking {
        val host = FakeHost { request ->
            if (request.url.startsWith("https://api-v2.soundcloud.com/me")) {
                if (request.headers["Authorization"] == "OAuth $UrlDecodedToken") {
                    HttpResponse(200, resource("integration_me.json").toByteArray())
                } else {
                    HttpResponse(401, ByteArray(0))
                }
            } else null
        }
        host.stored["client_id"] = ClientId
        val module = SoundCloudModule().also { it.attach(host) }
        assertEquals(AccountState.SignedOut, module.accountState())

        assertFalse(module.onSignInHeader("cookie", "oauth_token=${UrlDecodedToken.replace(".", "%2E")}", "https://evil.example/"))
        assertNull(host.stored["oauth_token"])

        assertTrue(
            module.onSignInHeader(
                "cookie",
                "foo=bar; oauth_token=${UrlDecodedToken.replace(".", "%2E")}; oauth_refresh_token=refresh%2Dtoken%2D123456; auth_token=legacy",
                "https://soundcloud.com/signin",
            ),
        )
        assertTrue(host.requests.isEmpty())
        assertNull(host.stored["oauth_token"])
        assertNull(host.stored["oauth_refresh_token"])
        assertNull(module.profile())
        assertEquals(AccountState.SignedOut, module.accountState())

        assertEquals(AccountState.SignedIn("testuser"), module.verifyAccount())
        assertEquals(UrlDecodedToken, host.stored["oauth_token"])
        assertEquals("refresh-token-123456", host.stored["oauth_refresh_token"])
        assertEquals("1001", host.stored["user_id"])
        assertEquals("Test User", host.stored["profile_name"])
        assertEquals(AccountState.SignedIn("testuser"), module.accountState())
        val profile = module.profile()
        assertNotNull(profile)
        assertEquals("Test User", profile?.displayName)
        assertEquals("testuser", profile?.handle)
        assertEquals("https://i1.sndcdn.com/avatars-1001-t500x500.jpg", profile?.avatarUrl)
        assertEquals("https://soundcloud.com/testuser", profile?.profileUrl)
        val meRequest = host.requests.first { it.url.startsWith("https://api-v2.soundcloud.com/me") }
        assertEquals("OAuth $UrlDecodedToken", meRequest.headers["Authorization"])
        assertTrue(host.logs.any { "account verified" in it })
        assertTrue(host.logs.any { "refresh token captured" in it })

        // legacy auth_token cookie also works; still zero http until verifyAccount
        val (legacy, legacyHost) = signedOut { request ->
            if (request.url.startsWith("https://api-v2.soundcloud.com/me")) {
                if (request.headers["Authorization"] == "OAuth $LegacyToken") {
                    HttpResponse(200, resource("integration_me.json").toByteArray())
                } else HttpResponse(401, ByteArray(0))
            } else null
        }
        assertTrue(legacy.onSignInHeader("Cookie", "auth_token=$LegacyToken", "https://secure.soundcloud.com/"))
        assertTrue(legacyHost.requests.isEmpty())
        assertEquals(AccountState.SignedOut, legacy.accountState())
        assertEquals(AccountState.SignedIn("testuser"), legacy.verifyAccount())
        assertEquals(LegacyToken, legacyHost.stored["oauth_token"])

        // a new module instance sees the persisted account
        val restarted = SoundCloudModule().also { it.attach(host) }
        assertEquals(AccountState.SignedIn("testuser"), restarted.accountState())
        assertEquals(AccountState.SignedIn("testuser"), restarted.verifyAccount())

        restarted.signOut()
        assertEquals(AccountState.SignedOut, restarted.accountState())
        assertNull(restarted.profile())
        assertNull(host.stored["oauth_token"])
        assertNull(host.stored["oauth_refresh_token"])
        assertNull(host.stored["user_id"])
        assertNull(host.stored["profile_name"])
        assertNull(host.stored["account_expired"])
    }

    @Test
    fun `rejects malformed sign-in tokens without touching http or storage`() {
        val host = FakeHost()
        host.stored["client_id"] = ClientId
        val module = SoundCloudModule().also { it.attach(host) }
        val malformed = listOf(
            "",
            "   ",
            "short-token",
            "a".repeat(19),
            "valid-token-with space-123456",
            "<script>alert(document.cookie)</script>",
            "valid-token-control-\u0001-1234567890",
            "valid-token-nonascii-\u00e9-1234567890",
            "valid-token-bad-char-1234567890=",
        )
        for (raw in malformed) {
            assertFalse("accepted $raw", module.onSignInHeader("cookie", "oauth_token=$raw", "https://soundcloud.com/"))
        }
        assertTrue(host.requests.isEmpty())
        assertNull(host.stored["oauth_token"])
        assertEquals(AccountState.SignedOut, module.accountState())

        assertNotNull(module.validSessionToken("$JwtToken"))
        assertNotNull(module.validSessionToken(LegacyToken))
        assertNull(module.validSessionToken("a".repeat(19)))
        assertNull(module.validSessionToken("${JwtToken} "))
        assertNull(module.validSessionToken("${JwtToken}\n"))
        assertNull(module.validSessionToken("${JwtToken}=="))
        assertNull(module.validSessionToken("${JwtToken}\u00e9"))
    }

    @Test
    fun `rejects a provisional token when me returns 401 and clears it`() = runBlocking {
        val host = FakeHost { request ->
            if (request.url.startsWith("https://api-v2.soundcloud.com/me")) HttpResponse(401, ByteArray(0)) else null
        }
        host.stored["client_id"] = ClientId
        val module = SoundCloudModule().also { it.attach(host) }
        assertTrue(
            module.onSignInHeader(
                "cookie",
                "oauth_token=$JwtToken; oauth_refresh_token=provisional-refresh-12345; datadome=$InitialDataDome",
                "https://soundcloud.com/",
            ),
        )
        assertTrue(host.requests.isEmpty())
        val state = module.verifyAccount()
        assertEquals(AccountState.SignedOut, state)
        assertNull(host.stored["oauth_token"])
        assertNull(host.stored["oauth_refresh_token"])
        assertNull(host.stored["datadome"])
        assertNull(module.profile())
        assertEquals(AccountState.SignedOut, module.accountState())
        assertTrue(host.logs.any { "sign-in token rejected: HTTP 401" in it })
        assertFalse(host.logs.any { "sign-in check failed" in it })
    }

    @Test
    fun `attaches datadome and browser headers and persists renewed datadome from responses`() = runBlocking {
        val renewed = "renewed-datadome~value-9876543210"
        val latest = "latest-datadome~value-1122334455"
        val searchDataDomes = ArrayList<String?>()
        val host = FakeHost { request ->
            when {
                request.url.startsWith("https://api-v2.soundcloud.com/me") -> {
                    assertEquals("OAuth $DataDomeToken", request.headers["Authorization"])
                    assertEquals(InitialDataDome, request.headers["X-DataDome-ClientId"])
                    assertEquals("datadome=$InitialDataDome", request.headers["Cookie"])
                    assertEquals("https://soundcloud.com", request.headers["Origin"])
                    assertEquals("https://soundcloud.com/", request.headers["Referer"])
                    assertNotNull(request.headers["Accept-Language"])
                    HttpResponse(
                        200,
                        resource("integration_me.json").toByteArray(),
                        mapOf("x-set-cookie" to "foo=bar; datadome=$renewed; Path=/; Domain=.soundcloud.com"),
                    )
                }
                request.url.startsWith("https://api-v2.soundcloud.com/search/tracks") -> {
                    assertEquals("OAuth $DataDomeToken", request.headers["Authorization"])
                    val sent = request.headers["X-DataDome-ClientId"]
                    assertTrue(sent == renewed || sent == latest)
                    assertEquals("datadome=$sent", request.headers["Cookie"])
                    searchDataDomes += sent
                    HttpResponse(
                        200,
                        resource("integration_search_tracks.json").toByteArray(),
                        mapOf("x-set-cookie" to "datadome=$latest; Max-Age=31536000; Path=/"),
                    )
                }
                else -> null
            }
        }
        host.stored["client_id"] = ClientId
        val module = SoundCloudModule().also { it.attach(host) }
        assertTrue(
            module.onSignInHeader(
                "cookie",
                "foo=bar; oauth_token=$DataDomeToken; datadome=$InitialDataDome",
                "https://soundcloud.com/",
            ),
        )
        assertTrue(host.requests.isEmpty())
        assertEquals(AccountState.SignedIn("testuser"), module.verifyAccount())
        assertEquals(renewed, host.stored["datadome"])

        module.searchCatalog("Eastside")
        assertEquals(latest, host.stored["datadome"])
        val searchRequest = host.requests.first { it.url.contains("/search/tracks") }
        assertEquals(renewed, searchRequest.headers["X-DataDome-ClientId"])
        assertEquals("datadome=$renewed", searchRequest.headers["Cookie"])
        assertTrue(host.requests.all { request ->
            request.headers["Origin"] == "https://soundcloud.com" &&
                request.headers["Referer"] == "https://soundcloud.com/" &&
                request.headers["Accept-Language"] != null
        })

        val nextSearch = module.searchCatalog("Eastside")
        assertTrue(nextSearch.isNotEmpty())
        assertEquals(listOf(renewed, latest), searchDataDomes)

        module.signOut()
        assertNull(host.stored["datadome"])
    }

    @Test
    fun `apiCall reports exception class and redacts secrets from the reason`() {
        val (module, host) = signedIn { request ->
            if (request.url.startsWith("https://api-v2.soundcloud.com/me")) {
                throw IllegalStateException("socket failed for $Token and $StoredDataDome")
            }
            null
        }
        host.stored["datadome"] = StoredDataDome
        val result = module.apiGetWithToken(
            { id -> module.queryUrl("https://api-v2.soundcloud.com/me", listOf("client_id" to id)) },
            token = Token,
            markExpiredOn401 = false,
        )
        val failure = result as SoundCloudModule.ApiResult.Failure
        assertTrue(failure.reason.startsWith("SoundCloud didn't answer: IllegalStateException: socket failed for "))
        assertTrue(failure.reason.contains("[redacted]"))
        assertFalse(failure.reason.contains(Token))
        assertFalse(failure.reason.contains(StoredDataDome))
    }

    @Test
    fun `verify reports expired on 401 and signed-in api calls mark the account expired`() = runBlocking {
        val (module, host) = signedIn { request ->
            if (request.url.startsWith("https://api-v2.soundcloud.com/me")) HttpResponse(401, ByteArray(0)) else null
        }
        val state = module.verifyAccount()
        assertTrue(state is AccountState.Expired)
        assertEquals("SoundCloud signed this session out. Sign in again.", (state as AccountState.Expired).reason)
        assertTrue(module.accountState() is AccountState.Expired)

        val (searching, searchHost) = signedIn { request ->
            if (request.url.startsWith("https://api-v2.soundcloud.com/search/tracks")) HttpResponse(401, ByteArray(0)) else null
        }
        val error = runCatching { searching.searchCatalog("Eastside") }.exceptionOrNull()
        assertTrue(error != null)
        assertTrue(error!!.message.orEmpty().contains("signed this session out"))
        assertTrue(searching.accountState() is AccountState.Expired)
        val searchRequest = searchHost.requests.first { it.url.contains("/search/tracks") }
        assertEquals("OAuth $Token", searchRequest.headers["Authorization"])
    }

    @Test
    fun `search maps tracks, playlists and users while filtering previews and FairPlay only tracks`() = runBlocking {
        val (module, host) = signedIn { request ->
            when {
                request.url.startsWith("https://api-v2.soundcloud.com/search/tracks") ->
                    HttpResponse(200, resource("integration_search_tracks.json").toByteArray())
                request.url.startsWith("https://api-v2.soundcloud.com/search/playlists") ->
                    HttpResponse(200, resource("integration_search_playlists.json").toByteArray())
                request.url.startsWith("https://api-v2.soundcloud.com/search/users") ->
                    HttpResponse(200, resource("integration_search_users.json").toByteArray())
                else -> null
            }
        }
        val result = module.search("east side & chill", limit = 20)
        assertEquals(listOf("550305384", "610000001"), result.tracks.map { it.id })
        assertEquals("MugaTunes", result.tracks[0].artist)
        assertTrue(result.tracks[0].artworkUrl!!.endsWith("-t500x500.jpg"))
        assertEquals("benny blanco, Halsey, Khalid", result.tracks[1].artist)
        assertEquals("Eastside", result.tracks[1].album)
        assertEquals("USUM71809132", result.tracks[1].isrc)
        assertEquals("https://soundcloud.com/benny-blanco/eastside", result.tracks[1].shareUrl)

        assertEquals(1, result.playlists.size)
        val playlist = result.playlists.single()
        assertEquals("9001", playlist.id)
        assertEquals("Chill Mix", playlist.name)
        assertEquals("A calm mix", playlist.description)
        assertEquals(2, playlist.trackCount)
        assertEquals("curator", playlist.ownerName)
        assertEquals("https://soundcloud.com/curator", playlist.ownerUrl)
        assertEquals("https://i1.sndcdn.com/artworks-9001-t500x500.jpg", playlist.artworkUrl)
        assertEquals("https://soundcloud.com/curator/sets/chill", playlist.shareUrl)
        assertFalse(playlist.isEditable)

        assertEquals(1, result.artists.size)
        val artist = result.artists.single()
        assertEquals("221734701", artist.id)
        assertEquals("Nine Vicious", artist.name)
        assertEquals(93721L, artist.followers)
        assertEquals("https://i1.sndcdn.com/avatars-221-t500x500.jpg", artist.artworkUrl)
        assertEquals("https://soundcloud.com/ninesomnia", artist.shareUrl)

        val searchRequests = host.requests.filter { it.url.contains("/search/") }
        assertEquals(3, searchRequests.size)
        assertTrue(searchRequests.all { it.headers["Authorization"] == "OAuth $Token" })
        assertEquals("east side & chill", queryParam(searchRequests.first { it.url.contains("/search/tracks") }.url, "q"))
        assertEquals(
            "east%20side%20%26%20chill",
            searchRequests.first { it.url.contains("/search/tracks") }.url.substringAfter("q=").substringBefore("&"),
        )
    }

    @Test
    fun `liked tracks pagination follows cursor next_href instead of numeric offset`() = runBlocking {
        val (module, host) = signedIn { request ->
            when {
                request.url.startsWith("https://api-v2.soundcloud.com/users/1001/playlists_without_albums") ->
                    HttpResponse(200, """{"collection":[]}""".toByteArray())
                request.url.startsWith("https://api-v2.soundcloud.com/users/1001/track_likes?") -> {
                    if (request.url.contains("offset=2026-12-05T10%3A00%3A00.000Z%2Cuser-track-likes%2C000-1")) {
                        HttpResponse(200, resource("integration_track_likes_page2.json").toByteArray())
                    } else {
                        HttpResponse(200, resource("integration_track_likes_page1.json").toByteArray())
                    }
                }
                else -> null
            }
        }
        val likedPlaylist = module.playlists().first { it.id == SoundCloudModule.LikedId }
        val tracks = module.playlistTracks(likedPlaylist)
        assertEquals(listOf("610000001", "550305384"), tracks.map { it.id })
        val requests = host.requests.filter { it.url.contains("/users/1001/track_likes?") }
        assertEquals(2, requests.size)
        assertFalse(requests[0].url.contains("offset="))
        assertTrue(requests[0].url.contains("limit=200"))
        assertTrue(requests[1].url.contains("offset=2026-12-05T10%3A00%3A00.000Z%2Cuser-track-likes%2C000-1"))
        assertTrue(requests[1].url.endsWith("&client_id=$ClientId"))
        assertFalse(host.logs.any { "liked tracks failed" in it })
    }

    @Test
    fun `lists liked songs with hydration and writes track likes`() = runBlocking {
        val (module, host) = signedIn { request ->
            when {
                request.url.startsWith("https://api-v2.soundcloud.com/users/1001/track_likes?") && request.method == "GET" ->
                    HttpResponse(200, resource("integration_track_likes.json").toByteArray())
                request.url.startsWith("https://api-v2.soundcloud.com/users/1001/playlists_without_albums") ->
                    HttpResponse(200, resource("integration_playlists.json").toByteArray())
                request.url.startsWith("https://api-v2.soundcloud.com/users/1001/track_likes/610000001") && request.method == "PUT" ->
                    HttpResponse(200, "{}".toByteArray())
                request.url.startsWith("https://api-v2.soundcloud.com/users/1001/track_likes/610000001") && request.method == "DELETE" ->
                    HttpResponse(204, ByteArray(0))
                request.url.startsWith("https://api-v2.soundcloud.com/users/1001/track_likes/999") && request.method == "PUT" ->
                    HttpResponse(403, ByteArray(0))
                else -> null
            }
        }
        val playlists = module.playlists()
        assertEquals(2, playlists.size)
        val likedPlaylist = playlists.first()
        assertEquals(SoundCloudModule.LikedId, likedPlaylist.id)
        assertTrue(likedPlaylist.isLiked)
        assertTrue(likedPlaylist.isEditable)
        assertEquals("Liked Tracks", likedPlaylist.name)
        assertEquals(2, likedPlaylist.trackCount)
        assertEquals("Test User", likedPlaylist.ownerName)
        assertEquals("9001", playlists[1].id)
        assertTrue(playlists[1].isEditable)

        val liked = module.playlistTracks(likedPlaylist)
        assertEquals(listOf("610000001", "550305384"), liked.map { it.id })
        assertEquals(Instant.parse("2026-12-01T10:00:00Z").toEpochMilli(), liked[0].addedAtMs)
        assertEquals("Eastside (disco lines flip)", liked[1].title)
        assertEquals("MugaTunes", liked[1].artist)
        assertTrue(host.requests.any { it.url.startsWith("https://api-v2.soundcloud.com/tracks?ids=550305384") })
        val likesRequest = host.requests.first { it.url.contains("/track_likes?") }
        assertEquals("OAuth $Token", likesRequest.headers["Authorization"])

        assertTrue(module.setTrackLiked("610000001", true))
        val likeReq = host.requests.last { it.url.contains("/track_likes/610000001") && it.method == "PUT" }
        assertEquals(
            "https://api-v2.soundcloud.com/users/1001/track_likes/610000001?client_id=$ClientId",
            likeReq.url,
        )
        assertEquals("OAuth $Token", likeReq.headers["Authorization"])

        assertTrue(module.setTrackLiked("610000001", false))
        assertEquals("DELETE", host.requests.last { it.url.contains("/track_likes/610000001") }.method)

        assertFalse(module.setTrackLiked("999", true))
        assertTrue(host.logs.any { "like 999 failed" in it })
        assertFalse(module.setTrackLiked("not-an-id", true))
    }

    @Test
    fun `lists playlists and tracks and writes playlists with id payloads`() = runBlocking {
        var currentTracks = listOf("610000001", "550305384")
        val (module, host) = signedIn { request ->
            val path = request.url.substringAfter("https://api-v2.soundcloud.com")
            when {
                path.startsWith("/users/1001/playlists_without_albums") ->
                    HttpResponse(200, resource("integration_playlists.json").toByteArray())
                path.startsWith("/playlists/9001?") && request.method == "GET" ->
                    HttpResponse(200, resource("integration_playlist_full.json").toByteArray())
                path.startsWith("/playlists/9001?") && request.method == "PUT" ->
                    HttpResponse(200, resource("integration_playlist_full.json").toByteArray())
                path.startsWith("/playlists/12345?") && request.method == "GET" -> {
                    val list = currentTracks.joinToString(",") { "\"$it\"" }
                    HttpResponse(
                        200,
                        """{"id":12345,"title":"New Mix","user":{"id":1001,"username":"testuser","permalink_url":"https://soundcloud.com/testuser"},"permalink_url":"https://soundcloud.com/testuser/sets/new-mix","tracks":[$list]}""".toByteArray(),
                    )
                }
                path.startsWith("/playlists/12345?") && request.method == "PUT" -> {
                    currentTracks = bodyIds(request)
                    HttpResponse(200, """{"id":12345}""".toByteArray())
                }
                path.startsWith("/playlists?") && request.method == "POST" -> {
                    val body = Json.parseToJsonElement(request.body!!.decodeToString()) as JsonObject
                    val title = ((body["playlist"] as JsonObject)["title"] as? JsonPrimitive)?.contentOrNull
                    if (title == "Refused") HttpResponse(422, ByteArray(0))
                    else HttpResponse(
                        201,
                        """{"id":12345,"title":"$title","description":"Fresh list","user":{"id":1001,"username":"testuser","permalink_url":"https://soundcloud.com/testuser"},"permalink_url":"https://soundcloud.com/testuser/sets/new-mix"}""".toByteArray(),
                    )
                }
                path.startsWith("/playlists/bad?") && request.method == "PUT" ->
                    HttpResponse(404, ByteArray(0))
                else -> null
            }
        }

        val playlists = module.playlists()
        assertEquals(listOf(SoundCloudModule.LikedId, "9001"), playlists.map { it.id })
        assertTrue(playlists[1].isEditable)
        assertEquals("https://soundcloud.com/testuser/sets/chill", playlists[1].shareUrl)

        val tracks = module.playlistTracks(playlists[1])
        assertEquals(listOf("610000001", "550305384"), tracks.map { it.id })
        assertTrue(host.requests.any { it.url.contains("/playlists/9001?") && "representation=full" in it.url })
        assertTrue(host.requests.any { it.url.startsWith("https://api-v2.soundcloud.com/tracks?ids=550305384") })

        val created = module.createServicePlaylist("New Mix", "Fresh list")
        assertNotNull(created)
        assertEquals("12345", created?.id)
        assertEquals("New Mix", created?.name)
        assertEquals("Fresh list", created?.description)
        assertEquals("https://soundcloud.com/testuser/sets/new-mix", created?.shareUrl)
        assertTrue(created?.isEditable == true)
        val createReq = host.requests.first { it.method == "POST" && it.url.contains("/playlists?") }
        assertEquals("application/json", createReq.contentType)
        val createBody = Json.parseToJsonElement(createReq.body!!.decodeToString()) as JsonObject
        val playlistPayload = createBody["playlist"] as JsonObject
        assertEquals("New Mix", (playlistPayload["title"] as JsonPrimitive).contentOrNull)
        assertEquals("public", (playlistPayload["sharing"] as JsonPrimitive).contentOrNull)
        assertEquals(0, (playlistPayload["tracks"] as JsonArray).size)

        assertTrue(module.renameServicePlaylist("9001", "Renamed Mix"))
        val renameReq = host.requests.last { it.method == "PUT" && it.url.contains("/playlists/9001?") }
        val renameBody = Json.parseToJsonElement(renameReq.body!!.decodeToString()) as JsonObject
        assertEquals("Renamed Mix", ((renameBody["playlist"] as JsonObject)["title"] as JsonPrimitive).contentOrNull)

        assertTrue(module.addTracksToPlaylist("12345", listOf("700001")))
        assertEquals(listOf("610000001", "550305384", "700001"), currentTracks)

        assertTrue(module.removeTracksFromPlaylist("12345", listOf("550305384")))
        assertEquals(listOf("610000001", "700001"), currentTracks)
        val updateReqs = host.requests.filter { it.method == "PUT" && it.url.contains("/playlists/12345?") }
        assertEquals(2, updateReqs.size)
        assertEquals(listOf("610000001", "550305384", "700001"), bodyIds(updateReqs[0]))
        assertEquals(listOf("610000001", "700001"), bodyIds(updateReqs[1]))

        assertNull(module.createServicePlaylist("Refused", null))
        assertTrue(host.logs.any { "create failed" in it && "422" in it })
        assertFalse(module.renameServicePlaylist("bad", "Nope"))
        assertTrue(host.logs.any { "rename failed" in it && "404" in it })
    }

    @Test
    fun `recommendations skip non numeric seed ids instead of requesting a bad related url`() = runBlocking {
        val (module, host) = signedIn()
        assertTrue(module.recommendations(seedTracks = listOf("eastside"), seedArtists = emptyList(), limit = 5).isEmpty())
        assertTrue(host.requests.isEmpty())
        assertFalse(host.logs.any { "collection failed" in it })
    }

    @Test
    fun `maps history, shelves and recommendations`() = runBlocking {
        val (module, host) = signedIn { request ->
            val path = request.url.substringAfter("https://api-v2.soundcloud.com")
            when {
                path.startsWith("/me/play-history/tracks") ->
                    HttpResponse(200, resource("integration_history.json").toByteArray())
                path.startsWith("/users/1001/track_likes") ->
                    HttpResponse(200, resource("integration_track_likes.json").toByteArray())
                path.startsWith("/stream?") ->
                    HttpResponse(200, resource("integration_stream.json").toByteArray())
                path.startsWith("/charts?") ->
                    HttpResponse(200, resource("integration_charts.json").toByteArray())
                path.startsWith("/tracks/610000001/related") ->
                    HttpResponse(200, resource("integration_related.json").toByteArray())
                path.startsWith("/users/221734701/tracks") ->
                    HttpResponse(200, resource("integration_user_tracks.json").toByteArray())
                else -> null
            }
        }
        val history = module.listeningHistory(limit = 10)
        assertEquals(listOf("610000001", "550305384"), history.map { it.track.id })
        assertEquals(Instant.parse("2026-12-10T08:30:00Z").toEpochMilli(), history[0].playedAtMs)
        assertEquals("Chill Mix", history[0].contextName)
        assertEquals("https://soundcloud.com/testuser/sets/chill", history[0].contextUrl)
        assertEquals("Eastside (disco lines flip)", history[1].track.title)
        assertEquals(Instant.parse("2026-12-09T07:00:00Z").toEpochMilli(), history[1].playedAtMs)
        val historyReq = host.requests.first { it.url.contains("/me/play-history/tracks") }
        assertEquals("OAuth $Token", historyReq.headers["Authorization"])

        val shelves = module.personalizedShelves()
        assertEquals(listOf("soundcloud:recent", "soundcloud:stream", "soundcloud:trending"), shelves.map { it.id })
        assertEquals(listOf("610000001", "550305384"), shelves[0].tracks.map { it.id })
        assertEquals("tracks", shelves[1].kind)
        assertEquals(listOf("610000001", "550305384"), shelves[1].tracks.map { it.id })
        assertEquals(listOf("700001", "700002"), shelves[2].tracks.map { it.id })
        assertTrue(host.requests.any { it.url.contains("/charts?") && "kind=trending" in it.url && "genre=soundcloud%3Agenres%3Aall-music" in it.url })

        val recs = module.recommendations(listOf("610000001"), listOf("221734701"), limit = 10)
        assertEquals(listOf("800001", "800002", "810001"), recs.map { it.id })
        assertEquals("Related One", recs[0].title)
        assertEquals("Artist Track One", recs[2].title)
        assertTrue(host.requests.any { it.url.contains("/tracks/610000001/related") })
        assertTrue(host.requests.any { it.url.contains("/users/221734701/tracks") })
    }

    @Test
    fun `history and shelves stay empty or public-safe while signed out`() = runBlocking {
        val (module, _) = signedOut { request ->
            when {
                request.url.startsWith("https://api-v2.soundcloud.com/charts") ->
                    HttpResponse(200, resource("integration_charts.json").toByteArray())
                else -> null
            }
        }
        assertTrue(module.listeningHistory(limit = 5).isEmpty())
        val shelves = module.personalizedShelves()
        assertEquals(listOf("soundcloud:trending"), shelves.map { it.id })
    }

    @Test
    fun `parses links, resolves tracks, playlists and users, and builds share urls`() = runBlocking {
        val (module, host) = signedIn { request ->
            val path = request.url.substringAfter("https://api-v2.soundcloud.com")
            when {
                path.startsWith("/resolve?") -> {
                    val target = queryParam(request.url, "url").orEmpty()
                    when {
                        "sets/" in target -> HttpResponse(200, resource("integration_playlist_full.json").toByteArray())
                        else -> HttpResponse(200, resource("integration_track_610.json").toByteArray())
                    }
                }
                path.startsWith("/tracks/610000001?") -> HttpResponse(200, resource("integration_track_610.json").toByteArray())
                path.startsWith("/users/221734701?") -> HttpResponse(200, resource("integration_user.json").toByteArray())
                path.startsWith("/users/221734701/tracks") -> HttpResponse(200, resource("integration_user_tracks.json").toByteArray())
                path.startsWith("/search/tracks") -> HttpResponse(200, resource("integration_search_tracks.json").toByteArray())
                path.startsWith("/search/playlists") -> HttpResponse(200, resource("integration_search_playlists.json").toByteArray())
                path.startsWith("/search/users") -> HttpResponse(200, resource("integration_search_users.json").toByteArray())
                else -> null
            }
        }

        val trackRef = module.parseSoundCloudLink("https://soundcloud.com/benny-blanco/eastside?si=abc")
        assertEquals(SoundCloudModule.SoundCloudLinkRef("track", resolveUrl = "https://soundcloud.com/benny-blanco/eastside"), trackRef)
        val setRef = module.parseSoundCloudLink("https://soundcloud.com/curator/sets/chill/s-secret")
        assertEquals("playlist", setRef?.kind)
        assertEquals("https://soundcloud.com/curator/sets/chill/s-secret", setRef?.resolveUrl)
        assertEquals("track", module.parseSoundCloudLink("https://soundcloud.com/tracks/610000001")?.kind)
        assertEquals("610000001", module.parseSoundCloudLink("https://soundcloud.com/tracks/610000001")?.id)
        assertEquals("playlist", module.parseSoundCloudLink("https://soundcloud.com/playlists/9001")?.kind)
        assertEquals("user", module.parseSoundCloudLink("https://soundcloud.com/users/221734701")?.kind)
        assertEquals("user", module.parseSoundCloudLink("https://soundcloud.com/ninesomnia/")?.kind)
        assertNull(module.parseSoundCloudLink("https://soundcloud.com.evil.com/ninesomnia"))
        assertNull(module.parseSoundCloudLink("ftp://soundcloud.com/ninesomnia"))

        val track = module.resolveLink("https://soundcloud.com/benny-blanco/eastside")
        assertNotNull(track)
        assertEquals("track", track?.kind)
        assertEquals("610000001", track?.id)
        assertEquals("Eastside", track?.name)
        assertEquals("benny blanco", track?.ownerName)
        assertEquals("https://soundcloud.com/benny-blanco/eastside", track?.shareUrl)
        assertEquals(listOf("610000001"), track?.tracks?.map { it.id })
        assertTrue(track?.warnings.isNullOrEmpty())

        val playlist = module.resolveLink("https://soundcloud.com/curator/sets/chill")
        assertEquals("playlist", playlist?.kind)
        assertEquals("9001", playlist?.id)
        assertEquals("Chill Mix", playlist?.name)
        assertEquals("testuser", playlist?.ownerName)
        assertEquals("https://soundcloud.com/testuser/sets/chill", playlist?.shareUrl)
        assertEquals(listOf("610000001", "550305384"), playlist?.tracks?.map { it.id })

        val numericTrack = module.resolveLink("https://soundcloud.com/tracks/610000001")
        assertEquals("610000001", numericTrack?.id)
        assertTrue(host.requests.any { it.url.startsWith("https://api-v2.soundcloud.com/tracks/610000001?") })

        val user = module.resolveLink("https://soundcloud.com/users/221734701")
        assertEquals("user", user?.kind)
        assertEquals("221734701", user?.id)
        assertEquals("Nine Vicious", user?.name)
        assertEquals("https://soundcloud.com/ninesomnia", user?.shareUrl)
        assertEquals(listOf("810001"), user?.tracks?.map { it.id })

        assertNull(module.resolveLink("https://example.com/not-soundcloud"))
        assertNull(module.resolveLink("not a link"))

        // search fills the permalink cache for shareUrlFor
        module.search("Eastside")
        assertEquals("https://soundcloud.com/benny-blanco/eastside", module.shareUrlFor("track", "610000001"))
        assertEquals("https://soundcloud.com/curator/sets/chill", module.shareUrlFor("playlist", "9001"))
        assertEquals("https://soundcloud.com/ninesomnia", module.shareUrlFor("artist", "221734701"))
        assertEquals("https://soundcloud.com/playlists/42", module.shareUrlFor("playlist", "42"))
        assertEquals("https://soundcloud.com/users/42", module.shareUrlFor("user", "42"))
        assertEquals("https://soundcloud.com/tracks/42", module.shareUrlFor("track", "42"))
        assertEquals("https://soundcloud.com/you/likes", module.shareUrlFor("liked", "anything"))
    }

    @Test
    fun `extracts session tokens from cookie headers and direct names`() {
        val (module, _) = signedOut()
        assertEquals(
            "abc=123; x",
            module.extractSessionToken("cookie", "foo=1; oauth_token=abc%3D123%3B%20x; auth_token=legacy"),
        )
        assertEquals("legacy-token", module.extractSessionToken("Cookie", "auth_token=legacy%2Dtoken"))
        assertEquals("direct-token", module.extractSessionToken("oauth_token", "direct-token"))
        assertEquals("direct-legacy", module.extractSessionToken("auth_token", "direct-legacy"))
        assertEquals("set-cookie-token", module.extractSessionToken("Set-Cookie", "oauth_token=set%2Dcookie%2Dtoken; Path=/; HttpOnly"))
        assertNull(module.extractSessionToken("cookie", "foo=bar; session=123"))
        assertNull(module.extractSessionToken("authorization", "Bearer abc"))
    }

    @Test
    fun `matches a song link through search and ranking`() = runBlocking {
        val (module, host) = signedOut { request ->
            if (request.url.startsWith("https://api-v2.soundcloud.com/search/tracks")) {
                HttpResponse(200, resource("integration_search_tracks.json").toByteArray())
            } else null
        }
        val link = module.matchTrackLink(
            title = "Eastside",
            artists = listOf("benny blanco"),
            album = "Eastside",
            durationMs = 173_000,
            isrc = "USUM71809132",
        )
        assertEquals("https://soundcloud.com/benny-blanco/eastside", link)
        assertTrue(host.requests.isNotEmpty())
    }

    @Test
    fun `parses jwt expiry safely and treats opaque tokens as unknown`() {
        val (module, _) = signedOut()
        val exp = 1_900_000_000L
        assertEquals(exp, module.parseJwtExpiry(jwtWithExp(exp)))
        assertNull(module.parseJwtExpiry(Token))
        assertNull(module.parseJwtExpiry("not-a-jwt"))
        assertNull(module.parseJwtExpiry("a.!!!.c"))
        assertNull(module.parseJwtExpiry("a.${jwtPart("not json")}.c"))
        assertNull(module.parseJwtExpiry("a.${jwtPart("""{"sub":"1001"}""")}.c"))
        assertNull(module.parseJwtExpiry("a.${jwtPart("""{"exp":"soon"}""")}.c"))
        assertNull(module.parseJwtExpiry("a.${jwtPart("""{"exp":-5}""")}.c"))
    }

    @Test
    fun `updates stored refresh token and datadome from a signed-in cookie tick without http`() {
        val (module, host) = signedIn()
        assertTrue(
            module.onSignInHeader(
                "cookie",
                "oauth_token=$Token; oauth_refresh_token=rotated-refresh-token-123456; datadome=rotated-datadome~1234567890",
                "https://soundcloud.com/",
            ),
        )
        assertTrue(host.requests.isEmpty())
        assertEquals("rotated-refresh-token-123456", host.stored["oauth_refresh_token"])
        assertEquals("rotated-datadome~1234567890", host.stored["datadome"])
    }

    @Test
    fun `proactively refreshes an expiring token and rotates the stored cookies`() = runBlocking {
        val now = System.currentTimeMillis() / 1000L
        val nearExpiry = jwtWithExp(now + 120)
        val newToken = jwtWithExp(now + 86_400)
        val oldRefresh = "old-refresh-token-1234567890"
        val newRefresh = "new-refresh-token-1234567890"
        val oldDataDome = "old-datadome~value-1234567890"
        val newDataDome = "new-datadome~value-1234567890"
        val (module, host) = signedIn { request ->
            when {
                request.url == "https://soundcloud.com/n/api/refresh-token" -> {
                    assertEquals("POST", request.method)
                    val cookie = request.headers["Cookie"].orEmpty()
                    assertTrue(cookie.contains("oauth_token=$nearExpiry"))
                    assertTrue(cookie.contains("oauth_refresh_token=$oldRefresh"))
                    assertTrue(cookie.contains("datadome=$oldDataDome"))
                    assertEquals("https://soundcloud.com", request.headers["Origin"])
                    assertEquals("https://soundcloud.com/", request.headers["Referer"])
                    assertEquals(oldDataDome, request.headers["X-DataDome-ClientId"])
                    assertNull(request.headers["Authorization"])
                    HttpResponse(
                        200,
                        ByteArray(0),
                        mapOf(
                            "set-cookie" to "oauth_token=$newToken; Path=/; HttpOnly",
                            "x-set-cookie" to "oauth_refresh_token=$newRefresh; Path=/; Max-Age=31536000; datadome=$newDataDome; Domain=.soundcloud.com",
                        ),
                    )
                }
                request.url.startsWith("https://api-v2.soundcloud.com/search/tracks") -> {
                    assertEquals("OAuth $newToken", request.headers["Authorization"])
                    assertEquals(newDataDome, request.headers["X-DataDome-ClientId"])
                    assertEquals("datadome=$newDataDome", request.headers["Cookie"])
                    HttpResponse(200, resource("integration_search_tracks.json").toByteArray())
                }
                else -> null
            }
        }
        host.stored["oauth_token"] = nearExpiry
        host.stored["oauth_refresh_token"] = oldRefresh
        host.stored["datadome"] = oldDataDome

        assertTrue(module.searchCatalog("Eastside").isNotEmpty())
        assertEquals(newToken, host.stored["oauth_token"])
        assertEquals(newRefresh, host.stored["oauth_refresh_token"])
        assertEquals(newDataDome, host.stored["datadome"])
        assertEquals(1, host.requests.count { it.url == "https://soundcloud.com/n/api/refresh-token" })
        assertTrue(host.logs.any { "SoundCloud session renewed" in it })
        assertTrue(host.logs.none { it.contains(nearExpiry) || it.contains(newToken) || it.contains(oldRefresh) || it.contains(newRefresh) || it.contains(oldDataDome) || it.contains(newDataDome) })
    }

    @Test
    fun `falls back to api-v2 refresh endpoint when the first refresh url fails`() = runBlocking {
        val now = System.currentTimeMillis() / 1000L
        val nearExpiry = jwtWithExp(now + 60)
        val newToken = jwtWithExp(now + 86_400)
        val refresh = "fallback-refresh-token-123456"
        val (module, host) = signedIn { request ->
            when {
                request.url == "https://soundcloud.com/n/api/refresh-token" -> HttpResponse(502, ByteArray(0))
                request.url == "https://api-v2.soundcloud.com/-/refresh-token" -> {
                    assertTrue(request.headers["Cookie"].orEmpty().contains("oauth_refresh_token=$refresh"))
                    HttpResponse(200, ByteArray(0), mapOf("x-set-cookie" to "oauth_token=$newToken; Path=/"))
                }
                request.url.startsWith("https://api-v2.soundcloud.com/search/tracks") -> {
                    assertEquals("OAuth $newToken", request.headers["Authorization"])
                    HttpResponse(200, resource("integration_search_tracks.json").toByteArray())
                }
                else -> null
            }
        }
        host.stored["oauth_token"] = nearExpiry
        host.stored["oauth_refresh_token"] = refresh

        assertTrue(module.searchCatalog("Eastside").isNotEmpty())
        assertTrue(host.requests.any { it.url == "https://soundcloud.com/n/api/refresh-token" })
        assertTrue(host.requests.any { it.url == "https://api-v2.soundcloud.com/-/refresh-token" })
        assertEquals(newToken, host.stored["oauth_token"])
        assertEquals(refresh, host.stored["oauth_refresh_token"])
    }

    @Test
    fun `refreshes on 401 and replays the request with the renewed token`() = runBlocking {
        val now = System.currentTimeMillis() / 1000L
        val newToken = jwtWithExp(now + 86_400)
        val oldRefresh = "401-refresh-token-123456"
        val rotatedRefresh = "401-rotated-token-123456"
        var searchCalls = 0
        val (module, host) = signedIn { request ->
            when {
                request.url.startsWith("https://api-v2.soundcloud.com/search/tracks") -> {
                    searchCalls++
                    when (request.headers["Authorization"]) {
                        "OAuth $Token" -> HttpResponse(401, ByteArray(0))
                        "OAuth $newToken" -> HttpResponse(200, resource("integration_search_tracks.json").toByteArray())
                        else -> HttpResponse(401, ByteArray(0))
                    }
                }
                request.url == "https://soundcloud.com/n/api/refresh-token" -> HttpResponse(
                    200,
                    ByteArray(0),
                    mapOf("x-set-cookie" to "oauth_token=$newToken; Path=/; oauth_refresh_token=$rotatedRefresh; Path=/"),
                )
                else -> null
            }
        }
        host.stored["oauth_refresh_token"] = oldRefresh

        assertTrue(module.searchCatalog("Eastside").isNotEmpty())
        assertEquals(2, searchCalls)
        assertEquals(1, host.requests.count { it.url == "https://soundcloud.com/n/api/refresh-token" })
        assertEquals(newToken, host.stored["oauth_token"])
        assertEquals(rotatedRefresh, host.stored["oauth_refresh_token"])
        assertEquals(AccountState.SignedIn("testuser"), module.accountState())
        assertNull(host.stored["account_expired"])
    }

    @Test
    fun `keeps the old token when refresh fails but the api call is not unauthorized`() = runBlocking {
        val now = System.currentTimeMillis() / 1000L
        val nearExpiry = jwtWithExp(now + 100)
        val refresh = "keep-refresh-token-123456"
        val (module, host) = signedIn { request ->
            when {
                request.url.contains("refresh-token") -> HttpResponse(500, ByteArray(0))
                request.url.startsWith("https://api-v2.soundcloud.com/search/tracks") -> {
                    assertEquals("OAuth $nearExpiry", request.headers["Authorization"])
                    HttpResponse(200, resource("integration_search_tracks.json").toByteArray())
                }
                else -> null
            }
        }
        host.stored["oauth_token"] = nearExpiry
        host.stored["oauth_refresh_token"] = refresh

        assertTrue(module.searchCatalog("Eastside").isNotEmpty())
        assertEquals(nearExpiry, host.stored["oauth_token"])
        assertEquals(refresh, host.stored["oauth_refresh_token"])
        assertEquals(AccountState.SignedIn("testuser"), module.accountState())
        assertNull(host.stored["account_expired"])
        assertTrue(host.logs.any { "SoundCloud session refresh failed: HTTP 500" in it })
        assertTrue(host.logs.none { it.contains(nearExpiry) || it.contains(refresh) })
    }

    @Test
    fun `expires the account when 401 persists after refresh fails`() = runBlocking {
        val (module, host) = signedIn { request ->
            when {
                request.url.contains("refresh-token") -> HttpResponse(401, ByteArray(0))
                request.url.startsWith("https://api-v2.soundcloud.com/search/tracks") -> HttpResponse(401, ByteArray(0))
                else -> null
            }
        }
        host.stored["oauth_refresh_token"] = "bad-refresh-token-123456"

        val error = runCatching { module.searchCatalog("Eastside") }.exceptionOrNull()
        assertNotNull(error)
        assertTrue(error!!.message.orEmpty().contains("signed this session out"))
        assertTrue(module.accountState() is AccountState.Expired)
        assertTrue(host.logs.any { "SoundCloud session refresh failed: HTTP 401" in it })
    }

    @Test
    fun `concurrent proactive refreshes share a single flight`() {
        val now = System.currentTimeMillis() / 1000L
        val nearExpiry = jwtWithExp(now + 120)
        val newToken = jwtWithExp(now + 86_400)
        val refresh = "single-flight-refresh-123456"
        val newRefresh = "single-flight-rotated-123456"
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val refreshCalls = AtomicInteger()
        val (module, host) = signedIn { request ->
            when {
                request.url == "https://soundcloud.com/n/api/refresh-token" -> {
                    refreshCalls.incrementAndGet()
                    entered.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    HttpResponse(
                        200,
                        ByteArray(0),
                        mapOf("x-set-cookie" to "oauth_token=$newToken; Path=/; oauth_refresh_token=$newRefresh; Path=/"),
                    )
                }
                request.url.startsWith("https://api-v2.soundcloud.com/search/tracks") -> {
                    assertEquals("OAuth $newToken", request.headers["Authorization"])
                    HttpResponse(200, resource("integration_search_tracks.json").toByteArray())
                }
                else -> null
            }
        }
        host.stored["oauth_token"] = nearExpiry
        host.stored["oauth_refresh_token"] = refresh

        val start = CountDownLatch(1)
        val failures = Array<Throwable?>(2) { null }
        val threads = List(2) { index ->
            Thread {
                try {
                    start.await()
                    module.searchCatalog("Eastside")
                } catch (t: Throwable) {
                    failures[index] = t
                }
            }.also { it.start() }
        }
        start.countDown()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        Thread.sleep(300)
        release.countDown()
        threads.forEach { it.join(5_000) }

        assertNull(failures[0])
        assertNull(failures[1])
        assertEquals(1, refreshCalls.get())
        assertEquals(newToken, host.stored["oauth_token"])
        assertEquals(newRefresh, host.stored["oauth_refresh_token"])
        assertEquals(1, host.requests.count { it.url == "https://soundcloud.com/n/api/refresh-token" })
        assertEquals(2, host.requests.count { it.url.startsWith("https://api-v2.soundcloud.com/search/tracks") })
    }

    @Test
    fun `signOut during an in-flight refresh does not resurrect the session`() {
        val now = System.currentTimeMillis() / 1000L
        val nearExpiry = jwtWithExp(now + 120)
        val newToken = jwtWithExp(now + 86_400)
        val refresh = "signout-refresh-token-123456"
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val (module, host) = signedIn { request ->
            when {
                request.url == "https://soundcloud.com/n/api/refresh-token" -> {
                    entered.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    HttpResponse(
                        200,
                        ByteArray(0),
                        mapOf("x-set-cookie" to "oauth_token=$newToken; Path=/; oauth_refresh_token=$refresh; datadome=refreshed-datadome~1234567890; Path=/"),
                    )
                }
                request.url.startsWith("https://api-v2.soundcloud.com/search/tracks") ->
                    HttpResponse(200, resource("integration_search_tracks.json").toByteArray())
                else -> null
            }
        }
        host.stored["oauth_token"] = nearExpiry
        host.stored["oauth_refresh_token"] = refresh
        host.stored["datadome"] = "old-datadome~value-1234567890"
        val failure = AtomicReference<Throwable?>(null)
        val thread = Thread {
            try {
                module.searchCatalog("Eastside")
            } catch (t: Throwable) {
                failure.set(t)
            }
        }.also { it.start() }

        assertTrue(entered.await(5, TimeUnit.SECONDS))
        module.signOut()
        release.countDown()
        thread.join(5_000)

        assertNull(failure.get())
        assertNull(host.stored["oauth_token"])
        assertNull(host.stored["oauth_refresh_token"])
        assertNull(host.stored["datadome"])
        assertEquals(AccountState.SignedOut, module.accountState())
        assertFalse(host.logs.any { "SoundCloud session renewed" in it })
    }

    companion object {
        private const val ClientId = "testclientid0123456789abcdefgh"
        private const val Token = "2-1234567890abcdefghijklmnop"
        private const val JwtToken = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMDAxIn0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"
        private const val UrlDecodedToken = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMDAxIn0.decoded-signature-123456"
        private const val LegacyToken = "2-legacy1234567890abcdefghijk"
        private const val DataDomeToken = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMDAxIn0.datadome-signature-123456"
        private const val InitialDataDome = "initial-datadome+value~1234567890"
        private const val StoredDataDome = "stored-datadome~value-5566778899"
    }
}
