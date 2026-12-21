package com.mochyy.mochymusic.module.soundcloud

import com.mochyy.mochymusic.module.DiagnosticStep
import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.HttpResponse
import com.mochyy.mochymusic.module.ModuleHost
import com.mochyy.mochymusic.module.ModuleStorage
import com.mochyy.mochymusic.module.ResolveResult
import com.mochyy.mochymusic.module.StreamDrm
import com.mochyy.mochymusic.module.StreamFormat
import com.mochyy.mochymusic.module.TrackQuery
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory

class SoundCloudModuleTest {

    private fun resource(name: String): String =
        requireNotNull(javaClass.classLoader?.getResource(name)) { "missing fixture $name" }.readText()

    private class FakeHost(val routes: (HttpRequest) -> HttpResponse) : ModuleHost {
        val requests = ArrayList<HttpRequest>()
        val logs = ArrayList<String>()
        val stored = HashMap<String, String>()
        override val storage = object : ModuleStorage {
            override fun get(key: String) = stored[key]
            override fun set(key: String, value: String?) {
                if (value == null) stored.remove(key) else stored[key] = value
            }
        }
        override fun http(request: HttpRequest): HttpResponse {
            requests += request
            return routes(request)
        }
        override fun log(message: String) {
            logs += message
        }
        override val folder: File = createTempDirectory("soundcloud").toFile()
    }

    private fun module(
        seedClientId: String? = ClientId,
        routes: (HttpRequest) -> HttpResponse? = { null },
    ): Pair<SoundCloudModule, FakeHost> {
        val host = FakeHost { request ->
            routes(request) ?: when {
                request.url.startsWith("https://api-v2.soundcloud.com/search/tracks") ->
                    HttpResponse(200, resource("search_tracks.json").toByteArray())
                request.url.startsWith("https://api-v2.soundcloud.com/media/") ->
                    HttpResponse(200, """{"url":"https://playback.media-streaming.soundcloud.cloud/abc/aac_160k/playlist.m3u8"}""".toByteArray())
                request.url == "https://soundcloud.com/" ->
                    HttpResponse(200, """<html><script src="https://a-v2.sndcdn.com/assets/app-1234.js"></script></html>""".toByteArray())
                request.url == "https://a-v2.sndcdn.com/assets/app-1234.js" ->
                    HttpResponse(200, """window.x={client_id:"$ClientId"}""".toByteArray())
                else -> HttpResponse(404, ByteArray(0))
            }
        }
        seedClientId?.let { host.stored["client_id"] = it }
        val module = SoundCloudModule().also { it.attach(host) }
        return module to host
    }

    @Test
    fun `maps tracks and skips snips and unstreamable ones`() {
        val (module, _) = module()
        val tracks = module.tracksIn(resource("search_tracks.json"))!!
        assertEquals(listOf("550305384", "610000001", "620000002"), tracks.map { it.catalog.id })

        val first = tracks.first().catalog
        assertEquals("Eastside (disco lines flip)", first.title)
        assertEquals("MugaTunes", first.artist)
        assertEquals(235_246L, first.durationMs)
        assertEquals("https://i1.sndcdn.com/artworks-OSLCKXUBbd7KofK5-s7z86g-t500x500.jpg", first.thumbnailUrl)

        val eastside = tracks.first { it.catalog.id == "610000001" }
        assertEquals("Eastside", eastside.catalog.title)
        assertEquals("benny blanco", eastside.catalog.artist)
        assertEquals("Eastside", eastside.catalog.album)
        assertEquals("USUM71809132", eastside.catalog.isrc)
        assertEquals(173_000L, eastside.catalog.durationMs)
        assertEquals("auth-token-123", eastside.trackAuthorization)
        assertEquals(3, eastside.transcodings.size)
    }

    @Test
    fun `prefers aac 160 hls then falls back to 96 and abr sq`() {
        val (module, _) = module()
        fun transcoding(preset: String, protocol: String = "hls", snipped: Boolean = false) =
            SoundCloudModule.Transcoding("https://api-v2.soundcloud.com/media/$preset/$protocol", preset, protocol, snipped)

        assertEquals("aac_160k", module.chooseTranscoding(listOf(transcoding("abr_sq"), transcoding("aac_96k"), transcoding("aac_160k")))?.preset)
        assertEquals("aac_96k", module.chooseTranscoding(listOf(transcoding("abrsq"), transcoding("aac_96k")))?.preset)
        assertEquals("abr_sq", module.chooseTranscoding(listOf(transcoding("abr_sq")))?.preset)
        // a snipped 160 preview never wins over a full 96 stream
        assertEquals("aac_96k", module.chooseTranscoding(listOf(transcoding("aac_160k", snipped = true), transcoding("aac_96k")))?.preset)
        // progressive files are not this module's HLS path
        assertNull(module.chooseTranscoding(listOf(transcoding("aac_160k", protocol = "progressive"), transcoding("abr_sq", protocol = "progressive"))))
        assertNull(module.chooseTranscoding(emptyList()))

        // Widevine CENC HLS fills in when no plain stream exists, still by preset and never FairPlay-only cbc
        val widevine = transcoding("aac_160k", protocol = "ctr-encrypted-hls")
        val fairplay = transcoding("aac_160k", protocol = "cbc-encrypted-hls")
        assertEquals("hls", module.chooseTranscoding(listOf(fairplay, transcoding("aac_160k")))?.protocol)
        assertEquals("ctr-encrypted-hls", module.chooseTranscoding(listOf(fairplay, widevine))?.protocol)
        assertEquals(
            "aac_96k",
            module.chooseTranscoding(listOf(transcoding("aac_96k", protocol = "ctr-encrypted-hls"), transcoding("abr_sq", protocol = "ctr-encrypted-hls")))?.preset,
        )
        assertNull(module.chooseTranscoding(listOf(fairplay)))
        assertNull(module.chooseTranscoding(listOf(transcoding("aac_160k", protocol = "cbc-encrypted-hls", snipped = true))))
    }

    @Test
    fun `reads the client id from inline html and asset scripts`() {
        val (module, _) = module()
        assertEquals(ClientId, module.clientIdIn("""<script>window.x={client_id:"$ClientId"}</script>"""))
        assertEquals(ClientId, module.clientIdIn("""<script>window.x={clientID:'$ClientId'}</script>"""))
        assertNull(module.clientIdIn("""<script>client_id:"too-short"</script>"""))
        assertEquals("46941", module.applicationIdIn("""window.cfg={client_application_id:46941,client_id:"$ClientId"}"""))
        assertNull(module.applicationIdIn("""window.cfg={client_id:"$ClientId"}"""))

        val html = """
            <script src="https://a-v2.sndcdn.com/assets/first-111.js"></script>
            <script src="https://a-v2.sndcdn.com/assets/second-222.js"></script>
            <script src="https://a-v2.sndcdn.com/assets/first-111.js"></script>
        """.trimIndent()
        assertEquals(
            listOf("https://a-v2.sndcdn.com/assets/second-222.js", "https://a-v2.sndcdn.com/assets/first-111.js"),
            module.assetScriptUrls(html),
        )
    }

    @Test
    fun `builds query strings with encoding and the right separator`() {
        val (module, _) = module()
        assertEquals(
            "https://api-v2.soundcloud.com/search/tracks?q=Taylor%20Swift%20%26%20Friends&client_id=$ClientId&limit=20",
            module.queryUrl(
                "https://api-v2.soundcloud.com/search/tracks",
                listOf("q" to "Taylor Swift & Friends", "client_id" to ClientId, "limit" to "20"),
            ),
        )
        assertEquals(
            "https://api-v2.soundcloud.com/media/x/stream/hls?client_id=$ClientId&track_authorization=a.b-c_d",
            module.queryUrl(
                "https://api-v2.soundcloud.com/media/x/stream/hls",
                listOf("client_id" to ClientId, "track_authorization" to "a.b-c_d"),
            ),
        )
        assertEquals(
            "https://api-v2.soundcloud.com/media/x/stream/hls?foo=bar&client_id=$ClientId&track_authorization=a%2Bb%2Fc%3D",
            module.queryUrl(
                "https://api-v2.soundcloud.com/media/x/stream/hls?foo=bar",
                listOf("client_id" to ClientId, "track_authorization" to "a+b/c="),
            ),
        )
    }

    @Test
    fun `search finds the song and resolves an hls aac stream`() = runBlocking {
        val (module, host) = module()
        val westside = TrackQuery("Eastside", listOf("benny blanco"), durationMs = 173_000)
        val found = module.resolve(westside, emptyMap()) as ResolveResult.Found
        val stream = found.stream
        assertEquals("https://playback.media-streaming.soundcloud.cloud/abc/aac_160k/playlist.m3u8", stream.url)
        assertEquals(StreamFormat.Hls, stream.format)
        assertEquals("SoundCloud", stream.sourceLabel)
        assertEquals("AAC 160", stream.qualityLabel)
        assertEquals("AAC", stream.codec)
        assertTrue(stream.headers.isEmpty())
        assertEquals("610000001", stream.matched.id)
        assertEquals("Eastside", stream.matched.title)
        assertEquals("benny blanco", stream.matched.artist)
        assertEquals(173_000L, stream.matched.durationMs)
        assertTrue(stream.matched.confidence > 0.9f)

        val searchReq = host.requests.first()
        assertEquals(
            "https://api-v2.soundcloud.com/search/tracks?q=benny%20blanco%20eastside&client_id=$ClientId&limit=20",
            searchReq.url,
        )
        val resolveReq = host.requests.first { it.url.startsWith("https://api-v2.soundcloud.com/media/") }
        assertEquals(
            "https://api-v2.soundcloud.com/media/soundcloud:tracks:610000001/aac160/hls?client_id=$ClientId&track_authorization=auth-token-123",
            resolveReq.url,
        )
    }

    @Test
    fun `keeps existing transcoding query parameters`() = runBlocking {
        val fixture = resource("search_tracks.json").replace(
            "https://api-v2.soundcloud.com/media/soundcloud:tracks:610000001/aac160/hls",
            "https://api-v2.soundcloud.com/media/soundcloud:tracks:610000001/aac160/hls?foo=bar",
        )
        val (module, host) = module { request ->
            if (request.url.contains("/search/tracks")) HttpResponse(200, fixture.toByteArray()) else null
        }
        module.resolve(TrackQuery("Eastside", listOf("benny blanco"), durationMs = 173_000), emptyMap())
        val resolveReq = host.requests.first { it.url.contains("/media/") }
        assertEquals(
            "https://api-v2.soundcloud.com/media/soundcloud:tracks:610000001/aac160/hls?foo=bar&client_id=$ClientId&track_authorization=auth-token-123",
            resolveReq.url,
        )
    }

    @Test
    fun `catalog search maps rows and streams the chosen one`() = runBlocking {
        val (module, host) = module()
        val rows = module.searchCatalog("Eastside")
        assertEquals(3, rows.size)
        assertEquals("Eastside", rows.first { it.id == "610000001" }.title)
        val stream = module.catalogStream("610000001", TrackQuery("Eastside", listOf("benny blanco")), emptyMap())!!
        assertEquals(StreamFormat.Hls, stream.format)
        assertEquals("AAC 160", stream.qualityLabel)
        assertEquals("610000001", stream.matched.id)
        assertEquals(1, host.requests.count { it.url.startsWith("https://api-v2.soundcloud.com/search/tracks") })
    }

    @Test
    fun `never resolves a preview-only snip as the song`() = runBlocking {
        val snipOnly = """
            {"collection":[
              {"id":1,"title":"Eastside","user":{"username":"benny blanco"},"duration":30000,"streamable":true,"policy":"SNIP","media":{"transcodings":[]}},
              {"id":2,"title":"Eastside","user":{"username":"benny blanco"},"duration":173000,"streamable":false,"policy":"ALLOW","media":{"transcodings":[]}}
            ]}
        """.trimIndent()
        val (module, _) = module { request ->
            if (request.url.contains("/search/tracks")) HttpResponse(200, snipOnly.toByteArray()) else null
        }
        val report = ArrayList<DiagnosticStep>()
        val result = module.diagnose(TrackQuery("Eastside", listOf("benny blanco")), emptyMap()) { report += it }
        assertTrue(result is ResolveResult.NotFound)
        assertTrue(report.any { it.ok == false && "No matching recording" in it.detail })
    }

    @Test
    fun `scrapes and caches the client id`() = runBlocking {
        var homeCalls = 0
        var scriptCalls = 0
        val (module, host) = module(seedClientId = null) { request ->
            when (request.url) {
                "https://soundcloud.com/" -> {
                    homeCalls++
                    HttpResponse(200, """<script src="https://a-v2.sndcdn.com/assets/app-1234.js"></script>""".toByteArray())
                }
                "https://a-v2.sndcdn.com/assets/app-1234.js" -> {
                    scriptCalls++
                    HttpResponse(200, """window.x={client_application_id:46941,client_id:"$ClientId"}""".toByteArray())
                }
                else -> null
            }
        }
        module.searchCatalog("Eastside")
        assertEquals(ClientId, host.stored["client_id"])
        assertEquals("46941", host.stored["client_application_id"])
        assertTrue(host.requests.any { it.url.contains("client_id=$ClientId") })
        assertEquals(1, homeCalls)
        assertEquals(1, scriptCalls)
        assertFalse(host.requests.first { it.url == "https://soundcloud.com/" }.headers["User-Agent"].orEmpty().startsWith("Mochy"))

        module.searchCatalog("again")
        assertEquals(1, homeCalls)
        assertEquals(1, scriptCalls)
    }

    @Test
    fun `refreshes the client id once when the api rejects it`() = runBlocking {
        val oldId = "oldclientid0123456789abcdefgh"
        val newId = "newclientid0123456789abcdefgh"
        val (module, host) = module(seedClientId = oldId) { request ->
            when {
                request.url == "https://soundcloud.com/" ->
                    HttpResponse(200, """<script src="https://a-v2.sndcdn.com/assets/app-new.js"></script>""".toByteArray())
                request.url == "https://a-v2.sndcdn.com/assets/app-new.js" ->
                    HttpResponse(200, """window.x={client_id:"$newId"}""".toByteArray())
                request.url.contains("/search/tracks") && "client_id=$oldId" in request.url ->
                    HttpResponse(401, ByteArray(0))
                else -> null
            }
        }
        val rows = module.searchCatalog("Eastside")
        assertEquals(3, rows.size)
        assertEquals(newId, host.stored["client_id"])
        assertEquals(
            listOf(oldId, newId),
            host.requests.filter { it.url.contains("/search/tracks") }
                .map { it.url.substringAfter("client_id=").substringBefore("&") },
        )
    }

    @Test
    fun `reports a clear failure when the client id cannot be read`() = runBlocking {
        val (module, _) = module(seedClientId = null) { request ->
            if (request.url == "https://soundcloud.com/") HttpResponse(200, "<html>no scripts here</html>".toByteArray()) else null
        }
        val error = runCatching { module.searchCatalog("Eastside") }.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue("client id" in error!!.message.orEmpty())

        val report = ArrayList<DiagnosticStep>()
        val result = module.diagnose(TrackQuery("Eastside", listOf("benny blanco")), emptyMap()) { report += it }
        assertEquals(ResolveResult.Unavailable("SoundCloud's client id couldn't be read"), result)
        assertTrue(report.any { it.ok == false && "client id" in it.detail })
    }

    @Test
    fun `resolves widevine ctr hls and trades the cdm challenge for a license`() = runBlocking {
        val playlist = "https://playback.media-streaming.soundcloud.cloud/cenc/test/playlist.m3u8?sig=1"
        val (module, host) = module { request ->
            when {
                request.url.startsWith("https://api-v2.soundcloud.com/search/tracks") ->
                    HttpResponse(200, resource("search_drm_tracks.json").toByteArray())
                request.url.contains("/media/soundcloud:tracks:2447852226/aac160/ctr") ->
                    HttpResponse(200, """{"url":"$playlist","licenseAuthToken":"license-token-abc"}""".toByteArray())
                request.url == playlist ->
                    HttpResponse(200, resource("cenc_playlist.m3u8").toByteArray())
                request.url.startsWith("https://license.media-streaming.soundcloud.cloud/playback/widevine") ->
                    HttpResponse(200, byteArrayOf(0x41, 0x42, 0x43))
                else -> null
            }
        }
        host.stored["client_application_id"] = "46941"
        val report = ArrayList<DiagnosticStep>()
        val result = module.diagnose(
            TrackQuery("Eastside", listOf("Nine Vicious Vault"), durationMs = 137_346),
            emptyMap(),
        ) { report += it }
        val found = result as ResolveResult.Found
        val stream = found.stream
        assertEquals(playlist, stream.url)
        assertEquals(StreamFormat.Hls, stream.format)
        assertEquals("SoundCloud", stream.sourceLabel)
        assertEquals("AAC 160", stream.qualityLabel)
        assertEquals("AAC", stream.codec)
        assertTrue(stream.headers.isEmpty())

        val drm = stream.drm as StreamDrm.Widevine
        assertEquals(1, drm.initData.size)
        assertEquals("pssh", String(drm.initData.single(), 4, 4, Charsets.US_ASCII))
        assertArrayEquals(byteArrayOf(0x41, 0x42, 0x43), drm.license.acquire(byteArrayOf(1, 2, 3)))

        val resolveReq = host.requests.first { it.url.contains("/aac160/ctr") }
        assertEquals(
            "https://api-v2.soundcloud.com/media/soundcloud:tracks:2447852226/aac160/ctr?client_id=$ClientId&track_authorization=drm-token-2447852226",
            resolveReq.url,
        )
        val licenseReq = host.requests.last()
        assertEquals("POST", licenseReq.method)
        assertEquals(
            "https://license.media-streaming.soundcloud.cloud/playback/widevine?license_token=license-token-abc",
            licenseReq.url,
        )
        assertEquals("application/octet-stream", licenseReq.contentType)
        assertEquals("46941", licenseReq.headers["X-SC-Application-Id"])
        assertArrayEquals(byteArrayOf(1, 2, 3), licenseReq.body)
        assertTrue(report.any { it.name == "Stream" && it.ok == true && "Widevine" in it.detail })
    }

    @Test
    fun `reports a protected stream without a license token`() = runBlocking {
        val playlist = "https://playback.media-streaming.soundcloud.cloud/cenc/test/playlist.m3u8"
        val (module, host) = module { request ->
            when {
                request.url.startsWith("https://api-v2.soundcloud.com/search/tracks") ->
                    HttpResponse(200, resource("search_drm_tracks.json").toByteArray())
                request.url.contains("/media/soundcloud:tracks:2447852226/aac160/ctr") ->
                    HttpResponse(200, """{"url":"$playlist"}""".toByteArray())
                else -> null
            }
        }
        val result = module.resolve(TrackQuery("Eastside", listOf("Nine Vicious Vault"), durationMs = 137_346), emptyMap())
        assertEquals(ResolveResult.Unavailable("SoundCloud's protected stream came without a license token"), result)
        assertTrue(host.logs.any { "license token" in it })
        assertFalse(host.requests.any { it.url == playlist })
    }

    @Test
    fun `fails clearly when the license server rejects the request`() = runBlocking {
        val playlist = "https://playback.media-streaming.soundcloud.cloud/cenc/test/playlist.m3u8"
        val (module, host) = module { request ->
            when {
                request.url.startsWith("https://api-v2.soundcloud.com/search/tracks") ->
                    HttpResponse(200, resource("search_drm_tracks.json").toByteArray())
                request.url.contains("/media/soundcloud:tracks:2447852226/aac160/ctr") ->
                    HttpResponse(200, """{"url":"$playlist","licenseAuthToken":"license-token-abc"}""".toByteArray())
                request.url == playlist ->
                    HttpResponse(200, resource("cenc_playlist.m3u8").toByteArray())
                request.url.startsWith("https://license.media-streaming.soundcloud.cloud/") ->
                    HttpResponse(403, ByteArray(0))
                else -> null
            }
        }
        val found = module.resolve(TrackQuery("Eastside", listOf("Nine Vicious Vault"), durationMs = 137_346), emptyMap()) as ResolveResult.Found
        val drm = found.stream.drm as StreamDrm.Widevine
        val error = runCatching { drm.license.acquire(byteArrayOf(1)) }.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue("answered 403" in error!!.message.orEmpty())
        assertTrue(host.logs.any { "answered 403" in it })
    }

    @Test
    fun `fairplay only tracks are filtered from search and resolve explains why`() = runBlocking {
        val (module, host) = module { request ->
            if (request.url.startsWith("https://api-v2.soundcloud.com/search/tracks")) {
                HttpResponse(200, resource("search_drm_tracks.json").toByteArray())
            } else null
        }
        assertEquals(listOf("2447852226"), module.searchCatalog("Eastside").map { it.id })

        val report = ArrayList<DiagnosticStep>()
        val result = module.diagnose(TrackQuery("FairPlay Only", listOf("Protected Label"), durationMs = 120_000), emptyMap()) { report += it }
        assertTrue(result is ResolveResult.NotFound)
        assertTrue("FairPlay" in (result as ResolveResult.NotFound).reason)
        assertTrue(report.any { it.name == "Stream" && it.ok == false && "FairPlay" in it.detail })
        assertTrue(host.logs.any { "FairPlay" in it })
    }

    @Test
    fun `fetches track details when a search result has no transcodings`() = runBlocking {
        val search = """{"collection":[{"id":777,"title":"No Media","user":{"username":"Artist"},"duration":100000,"streamable":true,"policy":"ALLOW"}]}"""
        val detailed = """{"id":777,"title":"No Media","user":{"username":"Artist"},"duration":100000,"streamable":true,"policy":"ALLOW","track_authorization":"detail-auth","media":{"transcodings":[{"url":"https://api-v2.soundcloud.com/media/soundcloud:tracks:777/aac160/hls","preset":"aac_160k","snipped":false,"format":{"protocol":"hls","mime_type":"audio/mp4"}}]}}"""
        val (module, host) = module { request ->
            when {
                request.url.startsWith("https://api-v2.soundcloud.com/search/tracks") -> HttpResponse(200, search.toByteArray())
                request.url.startsWith("https://api-v2.soundcloud.com/tracks/777") -> HttpResponse(200, detailed.toByteArray())
                else -> null
            }
        }
        val found = module.resolve(TrackQuery("No Media", listOf("Artist"), durationMs = 100_000), emptyMap()) as ResolveResult.Found
        assertEquals("https://playback.media-streaming.soundcloud.cloud/abc/aac_160k/playlist.m3u8", found.stream.url)
        assertEquals("AAC 160", found.stream.qualityLabel)
        assertTrue(host.requests.any { it.url == "https://api-v2.soundcloud.com/tracks/777?client_id=$ClientId" })
        val resolveReq = host.requests.first { it.url.contains("/media/") }
        assertEquals(
            "https://api-v2.soundcloud.com/media/soundcloud:tracks:777/aac160/hls?client_id=$ClientId&track_authorization=detail-auth",
            resolveReq.url,
        )
    }

    @Test
    fun `reports the http code when track details cannot be read`() = runBlocking {
        val search = """{"collection":[{"id":888,"title":"Missing Details","user":{"username":"Artist"},"duration":100000,"streamable":true,"policy":"ALLOW"}]}"""
        val (module, _) = module { request ->
            if (request.url.startsWith("https://api-v2.soundcloud.com/search/tracks")) HttpResponse(200, search.toByteArray()) else null
        }
        val report = ArrayList<DiagnosticStep>()
        val result = module.diagnose(TrackQuery("Missing Details", listOf("Artist"), durationMs = 100_000), emptyMap()) { report += it }
        assertEquals(ResolveResult.Unavailable("SoundCloud answered 404"), result)
        assertTrue(report.any { it.name == "Stream" && it.ok == false && "404" in it.detail })
    }

    @Test
    fun `catalogStream logs when a row cannot be resolved`() = runBlocking {
        val (module, host) = module { request ->
            if (request.url.startsWith("https://api-v2.soundcloud.com/search/tracks")) {
                HttpResponse(200, resource("search_drm_tracks.json").toByteArray())
            } else null
        }
        module.searchCatalog("Eastside")
        assertNull(module.catalogStream("999000111", TrackQuery("FairPlay Only", listOf("Protected Label")), emptyMap()))
        assertTrue(host.logs.any { "999000111" in it })
    }

    @Test
    fun `matches a reupload whose title names the queried artist`() = runBlocking {
        val (module, host) = module { request ->
            when {
                request.url.startsWith("https://api-v2.soundcloud.com/search/tracks") ->
                    HttpResponse(200, resource("search_vstra.json").toByteArray())
                request.url.startsWith("https://api-v2.soundcloud.com/media/") ->
                    HttpResponse(200, """{"url":"https://playback.media-streaming.soundcloud.cloud/abc/vstra/aac_160k/playlist.m3u8"}""".toByteArray())
                else -> null
            }
        }
        // the official audio on YouTube runs 3:32 while this full SoundCloud reupload is 2:56
        val query = TrackQuery("Hôn Vào Đây Đi (feat. Hairan & antransax)", listOf("VSTRA", "Tyronee"), durationMs = 212_000)
        val tracks = module.tracksIn(resource("search_vstra.json"))!!

        val ranked = module.rankedMatches(query, tracks)
        assertEquals(listOf("2236761665"), ranked.map { it.track.catalog.id })
        assertTrue(ranked.single().score > 0.75f)

        val found = module.resolve(query, emptyMap()) as ResolveResult.Found
        assertEquals("2236761665", found.stream.matched.id)
        assertEquals("hôn vào đây đi - vstra", found.stream.matched.title)
        assertEquals("Bycelane", found.stream.matched.artist)
        assertEquals("AAC 160", found.stream.qualityLabel)
        assertTrue(found.stream.matched.confidence > 0.75f)
        val searches = host.requests.filter { it.url.startsWith("https://api-v2.soundcloud.com/search/tracks") }
        assertEquals(1, searches.size)
        assertEquals("VSTRA hon vao đay đi", queryParam(searches.single().url, "q"))
    }

    @Test
    fun `matches a reupload with a soundtrack qualifier and rejects remixes`() = runBlocking {
        val (module, host) = module { request ->
            when {
                request.url.startsWith("https://api-v2.soundcloud.com/search/tracks") ->
                    HttpResponse(200, resource("search_nguyen_hung.json").toByteArray())
                request.url.startsWith("https://api-v2.soundcloud.com/media/") ->
                    HttpResponse(200, """{"url":"https://playback.media-streaming.soundcloud.cloud/abc/muado/aac_160k/playlist.m3u8"}""".toByteArray())
                else -> null
            }
        }
        val query = TrackQuery("Còn Gì Đẹp Hơn (Mưa Đỏ Original Soundtrack)", listOf("Nguyễn Hùng"), durationMs = 282_000)
        val tracks = module.tracksIn(resource("search_nguyen_hung.json"))!!

        val ranked = module.rankedMatches(query, tracks)
        assertTrue(ranked.first().track.catalog.id in setOf("2137289388", "2137937790"))
        val rejected = setOf("2311804454", "2193608091", "900000002", "900000003")
        assertFalse(ranked.any { it.track.catalog.id in rejected })

        val found = module.resolve(query, emptyMap()) as ResolveResult.Found
        assertTrue(found.stream.matched.id in setOf("2137289388", "2137937790"))
        assertTrue(found.stream.matched.title.startsWith("Còn gì đẹp hơn", ignoreCase = true) || found.stream.matched.title.startsWith("'CÒN GÌ ĐẸP HƠN'", ignoreCase = true))
        assertTrue(found.stream.matched.confidence > 0.9f)
    }

    @Test
    fun `falls back to cleaned queries when the primary query has no match`() = runBlocking {
        val query = TrackQuery("Còn Gì Đẹp Hơn (Mưa Đỏ Original Soundtrack)", listOf("Nguyễn Hùng"), durationMs = 282_000)
        val (probe, _) = module()
        val queries = probe.searchQueries(query)
        assertEquals(3, queries.size)
        assertTrue("soundtrack" in queries[0])
        assertFalse("soundtrack" in queries[1])
        assertTrue(queries[1].startsWith("Nguyễn Hùng "))
        assertEquals(queries[1].removePrefix("Nguyễn Hùng "), queries[2])

        val (module, host) = module { request ->
            when {
                request.url.startsWith("https://api-v2.soundcloud.com/search/tracks") -> {
                    val q = queryParam(request.url, "q").orEmpty()
                    if (q == queries[1]) HttpResponse(200, resource("search_nguyen_hung.json").toByteArray())
                    else HttpResponse(200, """{"collection":[]}""".toByteArray())
                }
                request.url.startsWith("https://api-v2.soundcloud.com/media/") ->
                    HttpResponse(200, """{"url":"https://playback.media-streaming.soundcloud.cloud/abc/muado/aac_160k/playlist.m3u8"}""".toByteArray())
                else -> null
            }
        }
        val report = ArrayList<DiagnosticStep>()
        val found = module.diagnose(query, emptyMap()) { report += it } as ResolveResult.Found
        assertTrue(found.stream.matched.id in setOf("2137289388", "2137937790"))
        val searches = host.requests.filter { it.url.contains("/search/tracks") }
        assertEquals(2, searches.size)
        assertEquals(queries[0], queryParam(searches[0].url, "q"))
        assertEquals(queries[1], queryParam(searches[1].url, "q"))
        assertTrue(report.any { it.name == "Find the song" && it.ok == null && "No match for" in it.detail && "trying" in it.detail })
    }

    private fun queryParam(url: String, name: String): String? =
        url.substringAfter('?', "").split('&')
            .firstOrNull { it.startsWith("$name=") }
            ?.substringAfter('=')
            ?.let { java.net.URLDecoder.decode(it, "UTF-8") }

    @Test
    fun `handles rate limiting with a clear error`() = runBlocking {
        val (module, _) = module { request ->
            if (request.url.contains("/search/tracks")) HttpResponse(429, "{}".toByteArray()) else null
        }
        val error = runCatching { module.searchCatalog("Eastside") }.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue("rate-limiting" in error!!.message.orEmpty())
        val result = module.resolve(TrackQuery("Eastside", listOf("benny blanco")), emptyMap())
        assertEquals(ResolveResult.Unavailable("SoundCloud is rate-limiting us. Try again in a minute."), result)
    }

    companion object {
        private const val ClientId = "testclientid0123456789abcdefgh"
    }
}
