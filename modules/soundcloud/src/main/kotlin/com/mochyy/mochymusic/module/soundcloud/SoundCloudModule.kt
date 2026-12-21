package com.mochyy.mochymusic.module.soundcloud

import com.mochyy.mochymusic.module.CatalogTrack
import com.mochyy.mochymusic.module.DiagnosticStep
import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.LicenseServer
import com.mochyy.mochymusic.module.MatchedTrack
import com.mochyy.mochymusic.module.ModuleHost
import com.mochyy.mochymusic.module.ModuleInfo
import com.mochyy.mochymusic.module.ResolveResult
import com.mochyy.mochymusic.module.SourceModule
import com.mochyy.mochymusic.module.SourceStream
import com.mochyy.mochymusic.module.StreamDrm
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
import java.util.Base64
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

    @Volatile
    private var applicationIdMemory: String? = null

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
            val ranked = TrackMatcher.ranked(track, items.map { it.catalog })
                .mapNotNull { scored -> items.firstOrNull { it.catalog === scored.track } }
            // an encrypted FairPlay-only or progressive result can still sit ahead of a playable one; walk the ranked matches
            val best = ranked.firstOrNull { it.transcodings.isEmpty() || chooseTranscoding(it.transcodings) != null }
                ?: ranked.firstOrNull()
            if (best == null) {
                misses[key] = System.currentTimeMillis()
                report(DiagnosticStep("Find the song", false, "No matching recording of “${track.title}”"))
                return ResolveResult.NotFound("No matching recording on SoundCloud")
            }
            if (best.transcodings.isNotEmpty() && chooseTranscoding(best.transcodings) == null) {
                val reason = unplayableReason(best)
                report(DiagnosticStep("Find the song", true, "${best.catalog.title} · ${best.catalog.artist}"))
                report(DiagnosticStep("Stream", false, reason))
                host.log("SoundCloud ${best.catalog.id}: $reason")
                return ResolveResult.NotFound(reason)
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
        return items.take(SearchLimit).distinctBy { it.catalog.id }
            .filter { it.transcodings.isEmpty() || chooseTranscoding(it.transcodings) != null }
            .map { item ->
                selected[item.catalog.id] = item
                item.catalog
            }
    }

    fun catalogStream(id: String, track: TrackQuery, picks: Map<String, String>): SourceStream? =
        when (val result = catalogResolve(id, track)) {
            is ResolveResult.Found -> result.stream
            is ResolveResult.NotFound -> {
                host.log("SoundCloud $id: ${result.reason}")
                null
            }
            is ResolveResult.Unavailable -> {
                host.log("SoundCloud $id: ${result.reason}")
                null
            }
        }

    internal fun catalogResolve(id: String, track: TrackQuery): ResolveResult {
        val song = selected[id] ?: run {
            runCatching { searchCatalog("${track.artists.firstOrNull().orEmpty()} ${TrackMatcher.core(track.title)}".trim()) }
            selected[id]
        } ?: return ResolveResult.NotFound("SoundCloud track $id isn't in this search")
        return openTrack(song, track) {}
    }

    private fun openTrack(song: Track, query: TrackQuery, report: (DiagnosticStep) -> Unit): ResolveResult {
        report(DiagnosticStep("Find the song", true, "${song.catalog.title} · ${song.catalog.artist}"))

        var details = song
        var transcoding = chooseTranscoding(details.transcodings)
        if (details.transcodings.isEmpty() || (transcoding?.requiresWidevine == true && details.trackAuthorization.isNullOrBlank())) {
            report(DiagnosticStep("Stream", null, "Reading the track…"))
            when (val fetched = fetchTrack(details.catalog.id)) {
                is TrackFetch.Ok -> {
                    details = fetched.track
                    transcoding = chooseTranscoding(details.transcodings)
                }
                is TrackFetch.Failure -> if (transcoding == null) {
                    report(DiagnosticStep("Stream", false, fetched.reason))
                    host.log("SoundCloud ${details.catalog.id}: ${fetched.reason}")
                    return ResolveResult.Unavailable(fetched.reason)
                }
            }
        }
        if (transcoding == null) {
            val reason = unplayableReason(details)
            report(DiagnosticStep("Stream", false, reason))
            host.log("SoundCloud ${details.catalog.id}: $reason")
            return ResolveResult.NotFound(reason)
        }

        report(DiagnosticStep("Stream", null, "Opening the stream…"))
        val authorization = details.trackAuthorization.orEmpty()
        val signed = when (val result = apiGet { id ->
            queryUrl(transcoding.url, listOf("client_id" to id, "track_authorization" to authorization))
        }) {
            is ApiResult.Failure -> {
                report(DiagnosticStep("Stream", false, result.reason))
                host.log("SoundCloud ${details.catalog.id}: ${result.reason}")
                return ResolveResult.Unavailable(result.reason)
            }
            is ApiResult.Ok -> runCatching { json.parseToJsonElement(result.text) as? JsonObject }.getOrNull()
        }
        val streamUrl = signed?.string("url")?.takeIf { it.startsWith("http") }
        if (streamUrl == null) {
            val reason = "SoundCloud gave no stream link"
            report(DiagnosticStep("Stream", false, reason))
            host.log("SoundCloud ${details.catalog.id}: $reason")
            return ResolveResult.Unavailable(reason)
        }
        val quality = qualityLabel(transcoding.preset)
        val matched = MatchedTrack(
            id = details.catalog.id,
            title = details.catalog.title,
            artist = details.catalog.artist,
            album = details.catalog.album,
            durationMs = details.catalog.durationMs,
            confidence = TrackMatcher.score(query, details.catalog),
        )

        if (transcoding.requiresWidevine) {
            val licenseToken = signed.string("licenseAuthToken")?.takeIf { it.isNotBlank() }
            if (licenseToken == null) {
                val reason = "SoundCloud's protected stream came without a license token"
                report(DiagnosticStep("Stream", false, reason))
                host.log("SoundCloud ${details.catalog.id}: $reason")
                return ResolveResult.Unavailable(reason)
            }
            val playlist = when (val fetched = fetchPlaylist(streamUrl)) {
                is PlaylistFetch.Ok -> fetched.text
                is PlaylistFetch.Failure -> {
                    report(DiagnosticStep("Stream", false, fetched.reason))
                    host.log("SoundCloud ${details.catalog.id}: ${fetched.reason}")
                    return ResolveResult.Unavailable(fetched.reason)
                }
            }
            val pssh = widevinePssh(playlist)
            if (pssh == null) {
                val reason = "SoundCloud's protected stream has no Widevine key"
                report(DiagnosticStep("Stream", false, reason))
                host.log("SoundCloud ${details.catalog.id}: $reason")
                return ResolveResult.NotFound(reason)
            }
            val token = licenseToken
            report(DiagnosticStep("Stream", true, "$quality · Widevine"))
            return ResolveResult.Found(
                SourceStream(
                    url = streamUrl,
                    format = StreamFormat.Hls,
                    drm = StreamDrm.Widevine(LicenseServer { challenge -> acquireLicense(challenge, token) }, listOf(pssh)),
                    sourceLabel = "SoundCloud",
                    qualityLabel = quality,
                    codec = "AAC",
                    matched = matched,
                )
            )
        }

        report(DiagnosticStep("Stream", true, quality))
        return ResolveResult.Found(
            SourceStream(
                url = streamUrl,
                format = StreamFormat.Hls,
                sourceLabel = "SoundCloud",
                qualityLabel = quality,
                codec = "AAC",
                matched = matched,
            )
        )
    }

    private fun fetchTrack(id: String): TrackFetch = when (val result = apiGet { client ->
        queryUrl("$TracksUrl/${enc(id)}", listOf("client_id" to client))
    }) {
        is ApiResult.Failure -> TrackFetch.Failure(result.reason)
        is ApiResult.Ok -> {
            val track = runCatching { json.parseToJsonElement(result.text) as? JsonObject }
                .getOrNull()?.toTrack()
            if (track == null) TrackFetch.Failure("SoundCloud has no playable track for $id") else TrackFetch.Ok(track)
        }
    }

    private fun fetchPlaylist(url: String): PlaylistFetch {
        val response = try {
            host.http(HttpRequest(url, headers = pageHeaders))
        } catch (e: Exception) {
            return PlaylistFetch.Failure("SoundCloud's stream playlist didn't answer")
        }
        return if (response.ok) PlaylistFetch.Ok(response.text)
        else PlaylistFetch.Failure("SoundCloud's stream playlist answered ${response.code}")
    }

    private fun acquireLicense(challenge: ByteArray, licenseToken: String): ByteArray {
        val url = queryUrl(LicenseUrl, listOf("license_token" to licenseToken))
        val headers = pageHeaders + mapOf(
            "Accept" to "*/*",
            "Origin" to "https://soundcloud.com",
            "Referer" to "https://soundcloud.com/",
            "X-SC-Application-Id" to applicationId(),
        )
        val response = try {
            host.http(HttpRequest(url, method = "POST", headers = headers, body = challenge, contentType = "application/octet-stream"))
        } catch (e: Exception) {
            host.log("SoundCloud license request didn't answer")
            throw IOException("SoundCloud's license server didn't answer")
        }
        if (!response.ok) {
            host.log("SoundCloud license server answered ${response.code}")
            throw IOException("SoundCloud's license server answered ${response.code}")
        }
        if (response.body.isEmpty()) {
            host.log("SoundCloud license server returned an empty license")
            throw IOException("SoundCloud's license server returned an empty license")
        }
        return response.body
    }

    private fun unplayableReason(track: Track): String {
        val live = track.transcodings.filter { it.url.isNotBlank() && !it.snipped }
        return when {
            track.transcodings.isEmpty() -> "SoundCloud offered no streams for this track"
            live.isEmpty() -> "SoundCloud only offers a preview for this track"
            live.none { it.plainHls || it.requiresWidevine } && live.any { it.fairPlayOnly } ->
                "SoundCloud only offers a FairPlay-protected stream, which can't be played on Android"
            else -> "No playable HLS AAC stream on SoundCloud"
        }
    }

    private fun applicationId(): String =
        applicationIdMemory ?: host.storage.get(ApplicationIdKey)?.takeIf { it.isNotBlank() }?.also { applicationIdMemory = it }
            ?: DefaultApplicationId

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
        applicationIdIn(home.text)?.let { rememberApplicationId(it) }
        clientIdIn(home.text)?.let { return rememberClientId(it) }
        // soundcloud regularly moves the client id out of the page and into one of its asset bundles
        for (scriptUrl in assetScriptUrls(home.text)) {
            val script = runCatching { host.http(HttpRequest(scriptUrl, headers = pageHeaders)) }.getOrNull()?.takeIf { it.ok } ?: continue
            applicationIdIn(script.text)?.let { rememberApplicationId(it) }
            clientIdIn(script.text)?.let { return rememberClientId(it) }
        }
        return null
    }

    private fun rememberClientId(id: String): String {
        clientIdMemory = id
        host.storage.set(ClientIdKey, id)
        return id
    }

    private fun rememberApplicationId(id: String) {
        applicationIdMemory = id
        host.storage.set(ApplicationIdKey, id)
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
        val playable = transcodings.filter { it.url.isNotBlank() && !it.snipped && (it.plainHls || it.requiresWidevine) }
        // a plain HLS stream always beats a Widevine one at the same preset; FairPlay-only cbc streams never qualify on Android
        return PreferredPresets.firstNotNullOfOrNull { preset ->
            val samePreset = playable.filter { it.preset.equals(preset, ignoreCase = true) }
            samePreset.firstOrNull { it.plainHls } ?: samePreset.firstOrNull { it.requiresWidevine }
        }
    }

    internal fun widevinePssh(playlist: String): ByteArray? {
        for (line in playlist.lineSequence()) {
            if (!line.startsWith("#EXT-X-KEY", ignoreCase = true) || !line.contains(WidevineKeyFormat, ignoreCase = true)) continue
            val uri = attribute(line, "URI") ?: continue
            if (!uri.startsWith("data:", ignoreCase = true) || ',' !in uri) continue
            val decoded = runCatching { Base64.getDecoder().decode(uri.substringAfter(',')) }.getOrNull() ?: continue
            if (decoded.size > 8 && String(decoded, 4, 4, Charsets.US_ASCII) == "pssh") return decoded
        }
        return null
    }

    private fun attribute(line: String, name: String): String? {
        val match = Regex("""(?:^|[:,])\s*${Regex.escape(name)}=("([^"]*)"|[^,]*)""").find(line) ?: return null
        return match.groupValues[2].ifEmpty { match.groupValues[1] }
    }

    internal fun qualityLabel(preset: String): String = when (preset.lowercase()) {
        "aac_160k" -> "AAC 160"
        "aac_96k" -> "AAC 96"
        "abr_sq" -> "AAC SQ"
        else -> "AAC"
    }

    internal fun clientIdIn(text: String): String? = ClientIdRegex.find(text)?.groupValues?.get(1)

    internal fun applicationIdIn(text: String): String? = ApplicationIdRegex.find(text)?.groupValues?.get(1)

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
                isrc = (string("isrc") ?: (this["publisher_metadata"] as? JsonObject)?.string("isrc"))?.takeIf { it.isNotBlank() },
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
    ) {
        val plainHls: Boolean get() = protocol.equals("hls", ignoreCase = true)
        val requiresWidevine: Boolean get() = protocol.equals("ctr-encrypted-hls", ignoreCase = true)
        val fairPlayOnly: Boolean get() = protocol.equals("cbc-encrypted-hls", ignoreCase = true) || protocol.equals("fairplay", ignoreCase = true)
    }

    private sealed interface TrackFetch {
        class Ok(val track: Track) : TrackFetch
        class Failure(val reason: String) : TrackFetch
    }

    private sealed interface PlaylistFetch {
        class Ok(val text: String) : PlaylistFetch
        class Failure(val reason: String) : PlaylistFetch
    }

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
        private const val TracksUrl = "https://api-v2.soundcloud.com/tracks"
        private const val LicenseUrl = "https://license.media-streaming.soundcloud.cloud/playback/widevine"
        private const val ClientIdKey = "client_id"
        private const val ApplicationIdKey = "client_application_id"
        private const val DefaultApplicationId = "46941"
        private const val WidevineKeyFormat = "urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"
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
        private val ApplicationIdRegex = Regex("""client_application_id\s*[:=]\s*["']?(\d+)""", RegexOption.IGNORE_CASE)
        private val ScriptUrlRegex = Regex("""(?:https:)?//a-v2\.sndcdn\.com/assets/[^"'\s]+\.js""")
    }
}
