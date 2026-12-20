package com.mochyy.mochymusic.module.soundcloud

import com.mochyy.mochymusic.module.CatalogTrack
import com.mochyy.mochymusic.module.DiagnosticStep
import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.MatchedTrack
import com.mochyy.mochymusic.module.ModuleHost
import com.mochyy.mochymusic.module.ModuleInfo
import com.mochyy.mochymusic.module.ResolveResult
import com.mochyy.mochymusic.module.SourceModule
import com.mochyy.mochymusic.module.SourceStream
import com.mochyy.mochymusic.module.StreamFormat
import com.mochyy.mochymusic.module.TrackMatcher
import com.mochyy.mochymusic.module.TrackQuery
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/** soundcloud's public catalog as hls aac through the same website api and client id its web player uses; no account, no downloads */
class SoundCloudModule : SourceModule {

    override val info = ModuleInfo(
        id = Id,
        name = "SoundCloud",
        version = "1.0",
        description = "SoundCloud's public tracks in AAC over HLS, no account needed",
    )

    private lateinit var host: ModuleHost
    private val json = Json { ignoreUnknownKeys = true }
    private val matches = ConcurrentHashMap<String, Track>()
    private val misses = ConcurrentHashMap<String, Long>()

    @Volatile
    private var clientIdMemory: String? = null

    private val selected = java.util.Collections.synchronizedMap(object : LinkedHashMap<String, Track>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Track>?) = size > 128
    })

    override fun attach(host: ModuleHost) {
        this.host = host
    }

    override suspend fun resolve(track: TrackQuery, picks: Map<String, String>): ResolveResult =
        diagnose(track, picks) {}

    override suspend fun diagnose(track: TrackQuery, picks: Map<String, String>, report: (DiagnosticStep) -> Unit): ResolveResult {
        val key = "${track.title}|${track.artists.joinToString(",")}"
        val missedAt = misses[key]
        if (missedAt != null && System.currentTimeMillis() - missedAt < MissMemoryMs) {
            report(DiagnosticStep("Find the song", false, "Not on SoundCloud"))
            return ResolveResult.NotFound("Not on SoundCloud")
        }

        report(DiagnosticStep("Find the song", null, "Searching SoundCloud…"))
        val found = matches[key] ?: run {
            val query = "${track.artists.firstOrNull().orEmpty()} ${TrackMatcher.core(track.title)}".trim()
            val items = when (val result = search(query)) {
                is SearchOutcome.Ok -> result.tracks
                is SearchOutcome.Failure -> {
                    report(DiagnosticStep("Find the song", false, result.reason))
                    return ResolveResult.Unavailable(result.reason)
                }
            }
            val best = TrackMatcher.ranked(track, items.map { it.catalog }).firstOrNull()
                ?.let { scored -> items.first { it.catalog === scored.track } }
            if (best == null) {
                misses[key] = System.currentTimeMillis()
                report(DiagnosticStep("Find the song", false, "No matching recording of “${track.title}”"))
                return ResolveResult.NotFound("No matching recording on SoundCloud")
            }
            matches[key] = best
            best
        }
        return openTrack(found, track, report)
    }

    fun searchCatalog(query: String): List<CatalogTrack> {
        val items = when (val result = search(query)) {
            is SearchOutcome.Ok -> result.tracks
            is SearchOutcome.Failure -> throw IOException(result.reason)
        }
        return items.take(SearchLimit).distinctBy { it.catalog.id }.map { item ->
            selected[item.catalog.id] = item
            item.catalog
        }
    }

    fun catalogStream(id: String, track: TrackQuery, picks: Map<String, String>): SourceStream? {
        val song = selected[id] ?: run {
            runCatching { searchCatalog("${track.artists.firstOrNull().orEmpty()} ${TrackMatcher.core(track.title)}".trim()) }
            selected[id]
        } ?: return null
        return (openTrack(song, track) {} as? ResolveResult.Found)?.stream
    }

    private fun openTrack(song: Track, query: TrackQuery, report: (DiagnosticStep) -> Unit): ResolveResult {
        report(DiagnosticStep("Find the song", true, "${song.catalog.title} · ${song.catalog.artist}"))

        report(DiagnosticStep("Stream", null, "Opening the stream…"))
        val transcoding = chooseTranscoding(song.transcodings)
        if (transcoding == null) {
            report(DiagnosticStep("Stream", false, "No HLS AAC stream on SoundCloud"))
            return ResolveResult.NotFound("No playable stream on SoundCloud")
        }
        val authorization = song.trackAuthorization.orEmpty()
        val signed = when (val result = apiGet { id ->
            queryUrl(transcoding.url, listOf("client_id" to id, "track_authorization" to authorization))
        }) {
            is ApiResult.Failure -> {
                report(DiagnosticStep("Stream", false, result.reason))
                return ResolveResult.Unavailable(result.reason)
            }
            is ApiResult.Ok -> runCatching { json.parseToJsonElement(result.text) as? JsonObject }.getOrNull()
                ?.string("url")?.takeIf { it.startsWith("http") }
        }
        if (signed == null) {
            report(DiagnosticStep("Stream", false, "SoundCloud gave no stream link"))
            return ResolveResult.Unavailable("SoundCloud gave no stream link")
        }
        val quality = qualityLabel(transcoding.preset)
        report(DiagnosticStep("Stream", true, quality))
        return ResolveResult.Found(
            SourceStream(
                url = signed,
                format = StreamFormat.Hls,
                sourceLabel = "SoundCloud",
                qualityLabel = quality,
                codec = "AAC",
                matched = MatchedTrack(
                    id = song.catalog.id,
                    title = song.catalog.title,
                    artist = song.catalog.artist,
                    album = song.catalog.album,
                    durationMs = song.catalog.durationMs,
                    confidence = TrackMatcher.score(query, song.catalog),
                ),
            )
        )
    }

    private fun search(query: String): SearchOutcome {
        val result = apiGet { id ->
            queryUrl(SearchUrl, listOf("q" to query, "client_id" to id, "limit" to SearchLimit.toString()))
        }
        return when (result) {
            is ApiResult.Failure -> SearchOutcome.Failure(result.reason)
            is ApiResult.Ok -> {
                val items = tracksIn(result.text)
                if (items == null) SearchOutcome.Failure("SoundCloud sent something we couldn't read")
                else SearchOutcome.Ok(items)
            }
        }
    }

    private fun apiGet(buildUrl: (String) -> String): ApiResult {
        var refreshed = false
        while (true) {
            val id = clientId() ?: return ApiResult.Failure(ClientIdFailure)
            val response = try {
                host.http(HttpRequest(buildUrl(id), headers = apiHeaders))
            } catch (e: Exception) {
                return ApiResult.Failure("SoundCloud didn't answer")
            }
            when (response.code) {
                in 200..299 -> return ApiResult.Ok(response.text)
                401, 403 -> {
                    if (refreshed) return ApiResult.Failure("SoundCloud didn't let us in")
                    refreshed = true
                    forgetClientId()
                }
                429 -> return ApiResult.Failure(RateLimitFailure)
                else -> return ApiResult.Failure("SoundCloud answered ${response.code}")
            }
        }
    }

    private fun clientId(): String? {
        clientIdMemory?.let { return it }
        host.storage.get(ClientIdKey)?.takeIf { it.isNotBlank() }?.let {
            clientIdMemory = it
            return it
        }
        return readClientId()
    }

    private fun readClientId(): String? {
        val home = runCatching { host.http(HttpRequest(HomeUrl, headers = pageHeaders)) }.getOrNull()?.takeIf { it.ok } ?: return null
        clientIdIn(home.text)?.let { return rememberClientId(it) }
        // soundcloud regularly moves the client id out of the page and into one of its asset bundles
        for (scriptUrl in assetScriptUrls(home.text)) {
            val script = runCatching { host.http(HttpRequest(scriptUrl, headers = pageHeaders)) }.getOrNull()?.takeIf { it.ok } ?: continue
            clientIdIn(script.text)?.let { return rememberClientId(it) }
        }
        return null
    }

    private fun rememberClientId(id: String): String {
        clientIdMemory = id
        host.storage.set(ClientIdKey, id)
        return id
    }

    private fun forgetClientId() {
        clientIdMemory = null
        host.storage.set(ClientIdKey, null)
    }

    internal fun tracksIn(text: String): List<Track>? {
        val root = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
        val collection = root["collection"] as? JsonArray ?: return emptyList()
        return collection.mapNotNull { (it as? JsonObject)?.toTrack() }
    }

    internal fun chooseTranscoding(transcodings: List<Transcoding>): Transcoding? {
        val hls = transcodings.filter { it.url.isNotBlank() && !it.snipped && it.protocol.equals("hls", ignoreCase = true) }
        return PreferredPresets.firstNotNullOfOrNull { preset -> hls.firstOrNull { it.preset.equals(preset, ignoreCase = true) } }
    }

    internal fun qualityLabel(preset: String): String = when (preset.lowercase()) {
        "aac_160k" -> "AAC 160"
        "aac_96k" -> "AAC 96"
        "abr_sq" -> "AAC SQ"
        else -> "AAC"
    }

    internal fun clientIdIn(text: String): String? = ClientIdRegex.find(text)?.groupValues?.get(1)

    internal fun assetScriptUrls(html: String): List<String> =
        ScriptUrlRegex.findAll(html)
            .map { match -> match.value.let { raw -> if (raw.startsWith("//")) "https:$raw" else raw } }
            .distinct()
            .toList()
            .takeLast(MaxAssetScripts)
            .asReversed()

    internal fun queryUrl(base: String, params: List<Pair<String, String>>): String {
        if (params.isEmpty()) return base
        val separator = when {
            '?' !in base -> "?"
            base.endsWith("?") || base.endsWith("&") -> ""
            else -> "&"
        }
        return base + separator + params.joinToString("&") { (key, value) -> "$key=${enc(value)}" }
    }

    private fun JsonObject.toTrack(): Track? {
        val id = string("id")?.takeIf { it.isNotBlank() } ?: return null
        val title = string("title")?.takeIf { it.isNotBlank() } ?: return null
        if (bool("streamable") != true) return null
        // preview-only Go+ tracks stream 30 second snips; never let one stand in for the real song
        if (string("policy").equals("SNIP", ignoreCase = true)) return null
        val transcodings = ((this["media"] as? JsonObject)?.get("transcodings") as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.toTranscoding() }
        return Track(
            catalog = CatalogTrack(
                id = id,
                title = title,
                artist = (this["user"] as? JsonObject)?.string("username").orEmpty(),
                album = (this["publisher_metadata"] as? JsonObject)?.string("album_title")?.takeIf { it.isNotBlank() },
                durationMs = string("duration")?.toLongOrNull(),
                isrc = string("isrc")?.takeIf { it.isNotBlank() },
                thumbnailUrl = string("artwork_url")?.replace("-large.", "-t500x500."),
            ),
            transcodings = transcodings,
            trackAuthorization = string("track_authorization")?.takeIf { it.isNotBlank() },
        )
    }

    private fun JsonObject.toTranscoding(): Transcoding? {
        val url = string("url")?.takeIf { it.isNotBlank() } ?: return null
        val format = this["format"] as? JsonObject
        return Transcoding(
            url = url,
            preset = string("preset").orEmpty(),
            protocol = format?.string("protocol").orEmpty(),
            snipped = bool("snipped") == true,
        )
    }

    private fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.bool(name: String): Boolean? = (this[name] as? JsonPrimitive)?.booleanOrNull

    private fun enc(text: String) = URLEncoder.encode(text, "UTF-8").replace("+", "%20")

    internal class Track(
        val catalog: CatalogTrack,
        val transcodings: List<Transcoding>,
        val trackAuthorization: String?,
    )

    internal class Transcoding(
        val url: String,
        val preset: String,
        val protocol: String,
        val snipped: Boolean = false,
    )

    private sealed interface ApiResult {
        class Ok(val text: String) : ApiResult
        class Failure(val reason: String) : ApiResult
    }

    private sealed interface SearchOutcome {
        class Ok(val tracks: List<Track>) : SearchOutcome
        class Failure(val reason: String) : SearchOutcome
    }

    companion object {
        const val Id = "soundcloud"
        private const val HomeUrl = "https://soundcloud.com/"
        private const val SearchUrl = "https://api-v2.soundcloud.com/search/tracks"
        private const val ClientIdKey = "client_id"
        private const val SearchLimit = 20
        private const val MaxAssetScripts = 6
        private const val MissMemoryMs = 30L * 60 * 1000
        private const val ClientIdFailure = "SoundCloud's client id couldn't be read"
        private const val RateLimitFailure = "SoundCloud is rate-limiting us. Try again in a minute."
        private val PreferredPresets = listOf("aac_160k", "aac_96k", "abr_sq")

        // soundcloud serves its desktop page with the asset bundles to a desktop browser and redirects a mobile one to m.soundcloud.com
        private const val BrowserUserAgent =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"
        private val pageHeaders = mapOf("User-Agent" to BrowserUserAgent)
        private val apiHeaders = mapOf("User-Agent" to BrowserUserAgent, "Accept" to "application/json")
        private val ClientIdRegex = Regex("""(?:client_?id["']?\s*[:=]\s*["']?)([A-Za-z0-9]{20,40})""", RegexOption.IGNORE_CASE)
        private val ScriptUrlRegex = Regex("""(?:https:)?//a-v2\.sndcdn\.com/assets/[^"'\s]+\.js""")
    }
}
