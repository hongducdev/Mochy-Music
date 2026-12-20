package com.mochyy.mochymusic.module.soundcloud

import com.mochyy.mochymusic.module.DiagnosticStep
import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.HttpResponse
import com.mochyy.mochymusic.module.ModuleHost
import com.mochyy.mochymusic.module.ModuleStorage
import com.mochyy.mochymusic.module.ResolveResult
import com.mochyy.mochymusic.module.StreamFormat
import com.mochyy.mochymusic.module.TrackQuery
import kotlinx.coroutines.runBlocking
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
        override fun log(message: String) = Unit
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
    }

    @Test
    fun `reads the client id from inline html and asset scripts`() {
        val (module, _) = module()
        assertEquals(ClientId, module.clientIdIn("""<script>window.x={client_id:"$ClientId"}</script>"""))
        assertEquals(ClientId, module.clientIdIn("""<script>window.x={clientID:'$ClientId'}</script>"""))
        assertNull(module.clientIdIn("""<script>client_id:"too-short"</script>"""))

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
                    HttpResponse(200, """window.x={client_id:"$ClientId"}""".toByteArray())
                }
                else -> null
            }
        }
        module.searchCatalog("Eastside")
        assertEquals(ClientId, host.stored["client_id"])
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
