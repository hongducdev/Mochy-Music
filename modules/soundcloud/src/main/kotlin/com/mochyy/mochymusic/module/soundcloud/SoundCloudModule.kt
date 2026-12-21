package com.mochyy.mochymusic.module.soundcloud

import com.mochyy.mochymusic.module.AccountState
import com.mochyy.mochymusic.module.CatalogTrack
import com.mochyy.mochymusic.module.DiagnosticStep
import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.IntegrationArtist
import com.mochyy.mochymusic.module.IntegrationCapability
import com.mochyy.mochymusic.module.IntegrationHistoryEntry
import com.mochyy.mochymusic.module.IntegrationPlaylist
import com.mochyy.mochymusic.module.IntegrationProfile
import com.mochyy.mochymusic.module.IntegrationSearchResult
import com.mochyy.mochymusic.module.IntegrationShelf
import com.mochyy.mochymusic.module.IntegrationTrack
import com.mochyy.mochymusic.module.LicenseServer
import com.mochyy.mochymusic.module.MatchedTrack
import com.mochyy.mochymusic.module.ModuleFeature
import com.mochyy.mochymusic.module.ModuleHost
import com.mochyy.mochymusic.module.ModuleIdentity
import com.mochyy.mochymusic.module.ModuleInfo
import com.mochyy.mochymusic.module.ResolveResult
import com.mochyy.mochymusic.module.ResolvedLinkResult
import com.mochyy.mochymusic.module.ServiceIntegrationModule
import com.mochyy.mochymusic.module.SignInSpec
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
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.exp

/** soundcloud's catalog and account through the same website api and client id its web player uses; streaming, playlists, likes, history and links, no downloads */
class SoundCloudModule : SourceModule, ServiceIntegrationModule, ModuleIdentity {

    override val info = ModuleInfo(
        id = Id,
        name = "SoundCloud",
        version = "1.0",
        description = "SoundCloud tracks in AAC over HLS, with account likes, playlists, history, recommendations and links",
    )

    override val adds: Set<ModuleFeature> = setOf(ModuleFeature.AudioSource, ModuleFeature.Integration)

    // keep soundcloud among the sources where owners already switch it on; its account page is still reachable from the module page
    override val category: String = "sources"
    override val subcategory: String = "stream"
    override val flairs: List<String> = listOf("Stream", "Account")

    override val integrationCapabilities: Set<IntegrationCapability> = setOf(
        IntegrationCapability.Playlists,
        IntegrationCapability.LikedSongs,
        IntegrationCapability.History,
        IntegrationCapability.LinkCopy,
        IntegrationCapability.LinkResolve,
        IntegrationCapability.Search,
        IntegrationCapability.Recommendations,
        IntegrationCapability.MadeForYou,
        IntegrationCapability.Radio,
        IntegrationCapability.WriteLibrary,
        IntegrationCapability.WritePlaylists,
    )

    override val signIn = SignInSpec(
        startUrl = "https://soundcloud.com/signin",
        origins = listOf("https://soundcloud.com", "https://secure.soundcloud.com"),
        sessionOrigins = setOf("https://soundcloud.com"),
        desktopSite = true,
        title = "Sign in to SoundCloud",
        subtitle = "Use your SoundCloud likes, playlists, history and recommendations",
    )

    private lateinit var host: ModuleHost
    private val json = Json { ignoreUnknownKeys = true }
    private val matches = ConcurrentHashMap<String, Track>()
    private val misses = ConcurrentHashMap<String, Long>()
    private val shareUrls = ConcurrentHashMap<String, String>()

    @Volatile
    private var clientIdMemory: String? = null

    @Volatile
    private var applicationIdMemory: String? = null

    @Volatile
    private var oauthTokenMemory: String? = null

    @Volatile
    private var refreshTokenMemory: String? = null

    @Volatile
    private var tokenExpiryFor: String? = null

    @Volatile
    private var tokenExpiryEpochSeconds: Long? = null

    // a token captured from the sign-in webview waits here until verifyAccount() confirms it on an IO thread
    @Volatile
    private var pendingOAuthToken: String? = null

    @Volatile
    private var pendingOAuthRefreshToken: String? = null

    @Volatile
    private var pendingDataDome: String? = null

    @Volatile
    private var dataDomeMemory: String? = null

    private val refreshLock = Any()
    private var activeRefresh: RefreshFlight? = null
    private var sessionGeneration = 0L

    private val selected = java.util.Collections.synchronizedMap(object : LinkedHashMap<String, Track>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Track>?) = size > 128
    })

    override fun attach(host: ModuleHost) {
        this.host = host
        sessionGeneration += 1
        oauthTokenMemory = null
        refreshTokenMemory = null
        tokenExpiryFor = null
        tokenExpiryEpochSeconds = null
        pendingOAuthToken = null
        pendingOAuthRefreshToken = null
        pendingDataDome = null
        dataDomeMemory = null
        activeRefresh = null
        shareUrls.clear()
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
            val queries = searchQueries(track)
            var previous: String? = null
            var matched: Track? = null
            for (query in queries) {
                if (previous != null) {
                    report(DiagnosticStep("Find the song", null, "No match for “$previous”; trying “$query”"))
                }
                previous = query
                val items = when (val result = search(query)) {
                    is SearchOutcome.Ok -> result.tracks
                    is SearchOutcome.Failure -> {
                        report(DiagnosticStep("Find the song", false, result.reason))
                        return ResolveResult.Unavailable(result.reason)
                    }
                }
                val ranked = rankedMatches(track, items)
                // an encrypted FairPlay-only or progressive result can still sit ahead of a playable one; walk the ranked matches
                val best = ranked.firstOrNull { it.track.transcodings.isEmpty() || chooseTranscoding(it.track.transcodings) != null }
                    ?: ranked.firstOrNull()
                if (best != null) {
                    if (best.track.transcodings.isNotEmpty() && chooseTranscoding(best.track.transcodings) == null) {
                        val reason = unplayableReason(best.track)
                        report(DiagnosticStep("Find the song", true, "${best.track.catalog.title} · ${best.track.catalog.artist}"))
                        report(DiagnosticStep("Stream", false, reason))
                        host.log("SoundCloud ${best.track.catalog.id}: $reason")
                        return ResolveResult.NotFound(reason)
                    }
                    matched = best.track
                    break
                }
            }
            if (matched == null) {
                misses[key] = System.currentTimeMillis()
                report(DiagnosticStep("Find the song", false, "No matching recording of “${track.title}”"))
                return ResolveResult.NotFound("No matching recording on SoundCloud")
            }
            matches[key] = matched
            matched
        }
        return openTrack(found, track, report)
    }

    internal fun searchQueries(track: TrackQuery): List<String> {
        val titleCore = TrackMatcher.core(track.title)
        val cleanedTitle = cleanTitleText(track.title)
        val artist = track.artists.firstOrNull().orEmpty().trim()
        val queries = ArrayList<String>()
        if (artist.isNotEmpty()) queries += "$artist $titleCore"
        if (cleanedTitle.isNotEmpty() && cleanedTitle != titleCore) queries += "$artist $cleanedTitle"
        if (cleanedTitle.isNotEmpty()) queries += cleanedTitle
        return queries
            .map { it.replace(Regex("""\s+"""), " ").trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
    }

    internal fun rankedMatches(query: TrackQuery, tracks: List<Track>): List<RankedMatch> {
        val isrc = query.isrc?.trim()?.takeIf { it.isNotEmpty() }
        return tracks.mapNotNull { track ->
            val score = if (isrc != null && track.catalog.isrc?.trim().equals(isrc, ignoreCase = true)) {
                1f
            } else {
                val exact = TrackMatcher.score(query, track.catalog)
                if (exact >= MatchThreshold) exact else reuploadScore(query, track)
            }
            if (score >= MatchThreshold) RankedMatch(track, score) else null
        }.sortedByDescending { it.score }
    }

    private fun reuploadScore(query: TrackQuery, track: Track): Float {
        val queryRaw = TrackMatcher.foldText(query.title)
        val candidateRaw = TrackMatcher.foldText(track.catalog.title)
        if (versionMarkers(queryRaw) != versionMarkers(candidateRaw)) return 0f
        if (!artistMatches(query, track)) return 0f
        val queryTitle = cleanTitleText(query.title)
        if (queryTitle.isEmpty()) return 0f
        val title = candidateTitleVariants(track.catalog.title)
            .maxOfOrNull { TrackMatcher.titleSimilarity(queryTitle, it) }
            ?: 0f
        if (title < MinReuploadTitle) return 0f
        val duration = reuploadDurationScore(query.durationMs, track.catalog.durationMs)
        if (duration <= 0f) return 0f
        // the uploader or title already names the queried artist; title + duration decide between remixes and reuploads
        return (0.50f * title + 0.35f * duration + 0.15f).coerceIn(0f, 1f)
    }

    private fun artistMatches(query: TrackQuery, track: Track): Boolean {
        val queryArtists = query.artists
            .flatMap { it.split(Regex("""\s*[,&/+]\s*|\s+(?:feat\.?|ft\.?|featuring|and)\s+""", RegexOption.IGNORE_CASE)) }
            .map { normalizeWords(TrackMatcher.foldText(it)) }
            .filter { it.isNotEmpty() }
        if (queryArtists.isEmpty()) return false
        val uploader = normalizeWords(TrackMatcher.foldText(track.catalog.artist))
        val metadata = normalizeWords(TrackMatcher.foldText(track.metadataArtist.orEmpty()))
        val title = normalizeWords(TrackMatcher.foldText(track.catalog.title))
        return queryArtists.any { artist ->
            containsPhrase(uploader, artist) || containsPhrase(metadata, artist) || containsPhrase(title, artist)
        }
    }

    private fun containsPhrase(text: String, phrase: String): Boolean =
        text == phrase || text.startsWith("$phrase ") || text.endsWith(" $phrase") || text.contains(" $phrase ")

    private fun candidateTitleVariants(rawTitle: String): List<String> {
        val folded = TrackMatcher.foldText(rawTitle)
        val pieces = LinkedHashSet<String>()
        for (part in folded.split(Regex("""\s*[|｜]\s*"""))) {
            pieces += part
            pieces += part.split(Regex("""\s+[-–—]\s+|(?<=[)\]])\s*[-–—]\s*"""))
        }
        return pieces.map { cleanTitleText(it) }.filter { it.isNotEmpty() }.distinct()
    }

    private fun cleanTitleText(raw: String): String {
        var cleaned = TrackMatcher.foldText(raw)
        cleaned = cleaned.replace(Regex("""[\(\[（【][^)\]）】]*[)\]）】]"""), " ")
        cleaned = cleaned.replace(Regex("""\s*[|｜].*$"""), " ")
        cleaned = cleaned.replace(Regex("""\s+[-–—]\s+.*$"""), " ")
        return normalizeWords(TrackMatcher.core(cleaned))
    }

    private fun normalizeWords(text: String): String =
        text.split(Regex("""[^\p{L}\p{N}]+"""))
            .filter { it.isNotEmpty() && it !in StopWords }
            .joinToString(" ")

    private fun versionMarkers(text: String): Set<Int> =
        VersionPatterns.mapIndexedNotNull { index, pattern -> index.takeIf { pattern.containsMatchIn(text) } }.toSet()

    // reuploads often differ from the official audio by an intro/outro; still reject lengths over 90s apart
    private fun reuploadDurationScore(wantMs: Long?, haveMs: Long?): Float {
        if (wantMs == null || haveMs == null || wantMs <= 0L || haveMs <= 0L) return 0.65f
        val diffSec = abs(wantMs - haveMs) / 1000.0
        if (diffSec <= 2.5) return 1f
        if (diffSec >= 90.0) return 0f
        val shifted = diffSec - 2.5
        return exp(-(shifted * shifted) / (2.0 * 25.0 * 25.0)).toFloat()
    }

    private fun confidenceFor(query: TrackQuery, track: Track): Float {
        val exact = TrackMatcher.score(query, track.catalog)
        if (exact >= MatchThreshold) return exact
        return reuploadScore(query, track).takeIf { it > 0f } ?: exact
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

    // ---- service integration: library, search, home, links and two-way writes ----------------

    override suspend fun playlists(limit: Int): List<IntegrationPlaylist> {
        if (accountState() !is AccountState.SignedIn) return emptyList()
        val maxItems = limit.coerceIn(1, 500)
        val userId = currentUserId() ?: return emptyList()
        val result = ArrayList<IntegrationPlaylist>()
        result += IntegrationPlaylist(
            id = LikedId,
            name = "Liked Tracks",
            description = "Tracks you liked on SoundCloud",
            trackCount = host.storage.get(KeyLikesCount)?.toIntOrNull(),
            ownerName = host.storage.get(KeyProfileName) ?: host.storage.get(KeyAccountLabel),
            ownerUrl = host.storage.get(KeyProfileUrl),
            shareUrl = "https://soundcloud.com/you/likes",
            isLiked = true,
            isEditable = true,
        )
        if (maxItems <= 1) return result
        val pageSize = (maxItems - 1).coerceAtMost(200)
        val res = apiGet { client ->
            queryUrl(
                "$UsersUrl/${enc(userId)}/playlists_without_albums",
                listOf("client_id" to client, "limit" to pageSize.toString()),
            )
        }
        when (res) {
            is ApiResult.Ok -> {
                val arr = parseJsonObject(res.text)?.get("collection") as? JsonArray ?: return result
                arr.forEach { element ->
                    val obj = element as? JsonObject ?: return@forEach
                    val playlist = obj.toIntegrationPlaylist(editable = true) ?: return@forEach
                    if (result.size < maxItems && result.none { it.id == playlist.id }) result += playlist
                }
            }
            is ApiResult.Failure -> host.log("SoundCloud playlists failed: ${res.reason}")
        }
        return result
    }

    override suspend fun playlistTracks(playlist: IntegrationPlaylist): List<IntegrationTrack> {
        if (playlist.id == LikedId || playlist.isLiked) return likedTracks(1000)
        val root = fetchJsonObject("playlist ${playlist.id}") { client ->
            queryUrl("$PlaylistsUrl/${enc(playlist.id)}", listOf("client_id" to client, "representation" to "full"))
        } ?: return emptyList()
        return integrationTracksFromItems(root["tracks"] as? JsonArray)
    }

    private fun likedTracks(limit: Int): List<IntegrationTrack> {
        if (accountState() !is AccountState.SignedIn) return emptyList()
        val userId = currentUserId() ?: return emptyList()
        val wanted = limit.coerceIn(1, 1000)
        val out = ArrayList<IntegrationTrack>()
        var nextHref: String? = null
        var pages = 0
        while (out.size < wanted && pages++ < 10) {
            val currentNext = nextHref
            val res = apiGet { client ->
                if (currentNext != null) {
                    queryUrl(currentNext, listOf("client_id" to client))
                } else {
                    val pageSize = wanted.coerceAtMost(200)
                    queryUrl(
                        "$UsersUrl/${enc(userId)}/track_likes",
                        listOf("client_id" to client, "limit" to pageSize.toString()),
                    )
                }
            }
            when (res) {
                is ApiResult.Ok -> {
                    val root = parseJsonObject(res.text) ?: break
                    val items = root["collection"] as? JsonArray ?: break
                    out += integrationTracksFromItems(items)
                    if (items.isEmpty()) break
                    // SoundCloud's likes collection pages by an opaque cursor in next_href, not a numeric offset
                    val next = root.string("next_href")?.takeIf { it.startsWith(ApiRoot) && it != currentNext }
                    if (next == null) break
                    nextHref = next
                }
                is ApiResult.Failure -> {
                    host.log("SoundCloud liked tracks failed: ${res.reason}")
                    break
                }
            }
        }
        return out.distinctBy { it.id ?: "${it.title}|${it.artist}" }.take(wanted)
    }

    override suspend fun listeningHistory(limit: Int): List<IntegrationHistoryEntry> {
        if (accountState() !is AccountState.SignedIn) return emptyList()
        val wanted = limit.coerceIn(1, 60)
        val res = apiGet { client ->
            queryUrl(HistoryUrl, listOf("client_id" to client, "limit" to wanted.toString()))
        }
        val root = (res as? ApiResult.Ok)?.let { parseJsonObject(it.text) }
        if (res is ApiResult.Failure) host.log("SoundCloud history failed: ${res.reason}")
        val items = root?.get("collection") as? JsonArray ?: return emptyList()
        val rows = ArrayList<HistoryRow>()
        items.forEach { element ->
            val wrapper = element as? JsonObject
            val trackObj = (wrapper?.get("track") as? JsonObject)
                ?: wrapper?.takeIf { it.string("title") != null }
            val id = trackObj?.string("id") ?: wrapper?.string("id") ?: wrapper?.string("track_id") ?: (element as? JsonPrimitive)?.contentOrNull
            val playedAt = wrapper?.let { timeOf(it, "played_at", "playedAt", "playback_started_at", "timestamp", "created_at") }
            val contextObj = wrapper?.get("context") as? JsonObject
            val contextName = contextObj?.string("title") ?: contextObj?.string("name") ?: wrapper?.string("context_name")
            val contextUrl = contextObj?.string("permalink_url") ?: contextObj?.string("url") ?: wrapper?.string("context_url")
            val track = trackObj?.toIntegrationTrack(requirePlayable = true, fallbackId = id)
            if (track != null || id != null) rows += HistoryRow(id, track, playedAt, contextName, contextUrl)
        }
        val hydrated = hydrateTracksByIds(rows.filter { it.track == null }.mapNotNull { it.id }.distinct())
        return rows.mapNotNull { row ->
            val track = row.track ?: row.id?.let(hydrated::get) ?: return@mapNotNull null
            val playedAt = row.playedAt ?: track.playedAtMs
            IntegrationHistoryEntry(
                track = track.copy(playedAtMs = playedAt),
                playedAtMs = playedAt,
                contextName = row.contextName,
                contextUrl = row.contextUrl,
            )
        }.take(wanted)
    }

    override suspend fun personalizedShelves(): List<IntegrationShelf> {
        val shelves = ArrayList<IntegrationShelf>()
        if (accountState() is AccountState.SignedIn) {
            val history = listeningHistory(limit = 16)
            if (history.isNotEmpty()) {
                shelves += IntegrationShelf(
                    id = "soundcloud:recent",
                    title = "Recently Played",
                    subtitle = "From your SoundCloud history",
                    kind = "tracks",
                    tracks = history.map { it.track }.distinctBy { it.id ?: "${it.title}|${it.artist}" }.take(16),
                )
            }
            val streamTracks = fetchTrackCollection(StreamUrl, listOf("limit" to "24")).take(24)
            if (streamTracks.isNotEmpty()) {
                shelves += IntegrationShelf(
                    id = "soundcloud:stream",
                    title = "Your Stream",
                    subtitle = "From artists you follow on SoundCloud",
                    kind = "tracks",
                    tracks = streamTracks,
                )
            }
        }
        val trending = fetchTrackCollection(
            ChartsUrl,
            listOf("kind" to "trending", "genre" to "soundcloud:genres:all-music", "limit" to "24"),
        ).take(24)
        if (trending.isNotEmpty()) {
            shelves += IntegrationShelf(
                id = "soundcloud:trending",
                title = "Trending on SoundCloud",
                subtitle = "What's hot right now",
                kind = "tracks",
                tracks = trending,
            )
        }
        return shelves
    }

    override suspend fun recommendations(
        seedTracks: List<String>,
        seedArtists: List<String>,
        limit: Int,
    ): List<IntegrationTrack> {
        val wanted = limit.coerceIn(1, 50)
        val out = LinkedHashMap<String, IntegrationTrack>()
        val excluded = seedTracks.toSet()
        val seedIds = seedTracks.map { it.trim() }.filter { it.isNotEmpty() }.mapNotNull { raw ->
            when {
                raw.all(Char::isDigit) -> raw
                raw.startsWith("http", ignoreCase = true) -> resolveLink(raw)?.takeIf { it.kind == "track" }?.id
                else -> cleanNumericId(raw)
            }
        }.distinct().take(3)
        for (seed in seedIds) {
            if (out.size >= wanted) break
            val related = fetchTrackCollection(
                "$TracksUrl/${enc(seed)}/related",
                listOf("limit" to (wanted - out.size).coerceAtMost(20).toString()),
            )
            related.forEach { track ->
                val id = track.id
                if (id != null && id !in excluded) out.putIfAbsent(id, track)
            }
        }
        if (out.size < wanted) {
            for (artist in seedArtists.map { it.trim() }.filter { it.isNotEmpty() && it.all(Char::isDigit) }.distinct().take(3)) {
                if (out.size >= wanted) break
                val tracks = fetchTrackCollection(
                    "$UsersUrl/${enc(artist)}/tracks",
                    listOf("limit" to (wanted - out.size).coerceAtMost(20).toString()),
                )
                tracks.forEach { track ->
                    val id = track.id
                    if (id != null && id !in excluded) out.putIfAbsent(id, track)
                }
            }
        }
        return out.values.take(wanted)
    }

    override suspend fun search(query: String, limit: Int): IntegrationSearchResult {
        val clean = query.trim()
        if (clean.isEmpty()) return IntegrationSearchResult()
        val count = limit.coerceIn(1, 50)
        val trackCount = count.coerceAtMost(20)
        val sideCount = count.coerceAtMost(10)
        val tracks = fetchTrackCollection(
            SearchUrl,
            listOf("q" to clean, "limit" to trackCount.toString()),
        ).take(trackCount)
        val playlists = searchGroup("$ApiRoot/search/playlists", clean, sideCount) { obj ->
            obj.toIntegrationPlaylist(editable = false)
        }
        val artists = searchGroup("$ApiRoot/search/users", clean, sideCount) { obj ->
            obj.toIntegrationArtist()
        }
        return IntegrationSearchResult(tracks = tracks, albums = emptyList(), artists = artists, playlists = playlists)
    }

    private fun <T> searchGroup(
        url: String,
        query: String,
        limit: Int,
        parse: (JsonObject) -> T?,
    ): List<T> {
        val res = apiGet { client ->
            queryUrl(url, listOf("q" to query, "client_id" to client, "limit" to limit.toString()))
        }
        if (res is ApiResult.Failure) {
            host.log("SoundCloud search failed: ${res.reason}")
            return emptyList()
        }
        val arr = parseJsonObject((res as ApiResult.Ok).text)?.get("collection") as? JsonArray ?: return emptyList()
        return arr.mapNotNull { element -> (element as? JsonObject)?.let(parse) }.take(limit)
    }

    override suspend fun matchTrackLink(
        title: String,
        artists: List<String>,
        album: String?,
        durationMs: Long?,
        isrc: String?,
    ): String? {
        if (title.isBlank()) return null
        val query = TrackQuery(title = title, artists = artists, album = album, durationMs = durationMs, isrc = isrc)
        for (q in searchQueries(query)) {
            val items = when (val result = search(q)) {
                is SearchOutcome.Ok -> result.tracks
                is SearchOutcome.Failure -> continue
            }
            val ranked = rankedMatches(query, items)
            val best = ranked.firstOrNull { it.track.transcodings.isEmpty() || chooseTranscoding(it.track.transcodings) != null }
                ?: ranked.firstOrNull()
            if (best != null) {
                val url = best.track.permalinkUrl ?: shareUrlFor("track", best.track.catalog.id)
                if (!url.isNullOrBlank()) return url
            }
        }
        return null
    }

    override suspend fun setTrackLiked(trackId: String, liked: Boolean): Boolean {
        if (accountState() !is AccountState.SignedIn) return false
        val clean = cleanNumericId(trackId) ?: return false
        val userId = currentUserId() ?: return false
        val result = apiCall(
            method = if (liked) "PUT" else "DELETE",
            buildUrl = { client -> queryUrl("$UsersUrl/${enc(userId)}/track_likes/${enc(clean)}", listOf("client_id" to client)) },
        )
        return when (result) {
            is ApiResult.Ok -> true
            is ApiResult.Failure -> {
                host.log("SoundCloud like $clean failed: ${result.reason}")
                false
            }
        }
    }

    override suspend fun createServicePlaylist(name: String, description: String?): IntegrationPlaylist? {
        if (accountState() !is AccountState.SignedIn || name.isBlank()) return null
        val title = name.trim()
        val body = buildJsonObject {
            putJsonObject("playlist") {
                put("title", title)
                put("sharing", "public")
                put("tracks", buildJsonArray { })
                description?.trim()?.takeIf { it.isNotEmpty() }?.let { put("description", it) }
            }
        }.toString()
        val result = apiCall(
            method = "POST",
            buildUrl = { client -> queryUrl(PlaylistsUrl, listOf("client_id" to client)) },
            body = body,
            contentType = "application/json",
        )
        return when (result) {
            is ApiResult.Ok -> {
                val obj = parseJsonObject(result.text) ?: return null
                val playlist = obj.toIntegrationPlaylist(editable = true)?.copy(
                    name = obj.string("title")?.takeIf { it.isNotBlank() } ?: title,
                    description = obj.string("description")?.takeIf { it.isNotBlank() } ?: description,
                )
                if (playlist == null) host.log("SoundCloud playlist create returned no playlist id")
                playlist
            }
            is ApiResult.Failure -> {
                host.log("SoundCloud playlist create failed: ${result.reason}")
                null
            }
        }
    }

    override suspend fun renameServicePlaylist(playlistId: String, newName: String): Boolean {
        if (accountState() !is AccountState.SignedIn || playlistId == LikedId || playlistId.isBlank() || newName.isBlank()) return false
        val body = buildJsonObject {
            putJsonObject("playlist") { put("title", newName.trim()) }
        }.toString()
        return updatePlaylist(playlistId, body, "rename")
    }

    override suspend fun addTracksToPlaylist(playlistId: String, trackIds: List<String>): Boolean {
        if (accountState() !is AccountState.SignedIn || playlistId == LikedId || playlistId.isBlank()) return false
        val add = trackIds.mapNotNull(::cleanNumericId).distinct()
        if (add.isEmpty()) return false
        val existing = currentPlaylistTrackIds(playlistId) ?: return false
        val merged = (existing + add).distinct()
        return updatePlaylistTracks(playlistId, merged, "add tracks")
    }

    override suspend fun removeTracksFromPlaylist(playlistId: String, trackIds: List<String>): Boolean {
        if (accountState() !is AccountState.SignedIn || playlistId == LikedId || playlistId.isBlank()) return false
        val remove = trackIds.mapNotNull(::cleanNumericId).toSet()
        if (remove.isEmpty()) return false
        val existing = currentPlaylistTrackIds(playlistId) ?: return false
        val remaining = existing.filter { it !in remove }
        if (remaining.size == existing.size) {
            host.log("SoundCloud playlist $playlistId has none of the tracks to remove")
            return false
        }
        return updatePlaylistTracks(playlistId, remaining, "remove tracks")
    }

    private fun currentPlaylistTrackIds(playlistId: String): List<String>? {
        val root = fetchJsonObject("playlist ${playlistId}") { client ->
            queryUrl("$PlaylistsUrl/${enc(playlistId)}", listOf("client_id" to client, "representation" to "full"))
        } ?: return null
        return playlistTrackIds(root)
    }

    private fun updatePlaylistTracks(playlistId: String, ids: List<String>, action: String): Boolean {
        val body = buildJsonObject {
            putJsonObject("playlist") {
                putJsonArray("tracks") {
                    ids.forEach { id ->
                        add(buildJsonObject { put("id", id) })
                    }
                }
            }
        }.toString()
        return updatePlaylist(playlistId, body, action)
    }

    private fun updatePlaylist(playlistId: String, body: String, action: String): Boolean {
        val result = apiCall(
            method = "PUT",
            buildUrl = { client -> queryUrl("$PlaylistsUrl/${enc(playlistId)}", listOf("client_id" to client)) },
            body = body,
            contentType = "application/json",
        )
        return when (result) {
            is ApiResult.Ok -> true
            is ApiResult.Failure -> {
                host.log("SoundCloud playlist $action failed: ${result.reason}")
                false
            }
        }
    }

    override fun shareUrlFor(kind: String, id: String): String? {
        val cleanId = id.trim().takeIf { it.isNotEmpty() } ?: return null
        val key = kind.trim().lowercase()
        val cachedKeys = when (key) {
            "track", "song" -> listOf("track")
            "playlist", "set" -> listOf("playlist")
            "user", "artist", "profile" -> listOf("user", "artist")
            "liked" -> emptyList()
            else -> listOf(key)
        }
        cachedKeys.firstNotNullOfOrNull { shareUrls["$it:$cleanId"] }?.takeIf { it.startsWith("http") }?.let { return it }
        return when (key) {
            "playlist", "set" -> "https://soundcloud.com/playlists/$cleanId"
            "user", "artist", "profile" -> "https://soundcloud.com/users/$cleanId"
            "liked" -> "https://soundcloud.com/you/likes"
            else -> "https://soundcloud.com/tracks/$cleanId"
        }
    }

    override suspend fun resolveLink(url: String): ResolvedLinkResult? {
        val ref = parseSoundCloudLink(url) ?: return null
        val resolved = if (ref.id != null) {
            when (ref.kind) {
                "track" -> fetchJsonObject("track ${ref.id}") { client ->
                    queryUrl("$TracksUrl/${enc(ref.id)}", listOf("client_id" to client))
                }
                "playlist" -> fetchJsonObject("playlist ${ref.id}") { client ->
                    queryUrl("$PlaylistsUrl/${enc(ref.id)}", listOf("client_id" to client, "representation" to "full"))
                }
                "user" -> fetchJsonObject("user ${ref.id}") { client ->
                    queryUrl("$UsersUrl/${enc(ref.id)}", listOf("client_id" to client))
                }
                else -> null
            }
        } else {
            fetchJsonObject("link") { client ->
                queryUrl("$ApiRoot/resolve", listOf("url" to ref.resolveUrl.orEmpty(), "client_id" to client))
            }
        } ?: return null
        val kind = resolved.string("kind")?.lowercase() ?: when {
            resolved["tracks"] is JsonArray -> "playlist"
            resolved.string("username") != null && resolved.string("title") == null -> "user"
            else -> ref.kind
        }
        return when (kind) {
            "track" -> resolveTrackObject(resolved, ref.id)
            "playlist" -> {
                val playlist = if (resolved["tracks"] is JsonArray) resolved else {
                    val fullId = resolved.string("id") ?: ref.id
                    if (fullId == null) resolved else fetchJsonObject("playlist $fullId") { client ->
                        queryUrl("$PlaylistsUrl/${enc(fullId)}", listOf("client_id" to client, "representation" to "full"))
                    } ?: resolved
                }
                resolvePlaylistObject(playlist, ref.id)
            }
            "user", "artist" -> resolveUserObject(resolved, ref.id)
            else -> null
        }
    }

    private fun resolveTrackObject(obj: JsonObject, fallbackId: String?): ResolvedLinkResult? {
        val id = obj.string("id") ?: fallbackId
        val rawTitle = obj.string("title") ?: "SoundCloud track"
        val user = obj["user"] as? JsonObject
        val track = obj.toIntegrationTrack(requirePlayable = true, fallbackId = id)
        val warning = if (track == null) unplayableIntegrationReason(obj) else null
        return ResolvedLinkResult(
            kind = "track",
            id = id,
            name = rawTitle,
            ownerName = user?.string("username"),
            ownerAvatarUrl = user?.string("avatar_url")?.replace("-large.", "-t500x500."),
            ownerUrl = user?.string("permalink_url"),
            artworkUrl = obj.string("artwork_url")?.replace("-large.", "-t500x500."),
            shareUrl = track?.shareUrl ?: obj.string("permalink_url") ?: shareUrlFor("track", id.orEmpty()),
            tracks = listOfNotNull(track),
            warnings = listOfNotNull(warning),
        )
    }

    private fun resolvePlaylistObject(obj: JsonObject, fallbackId: String?): ResolvedLinkResult? {
        val playlist = obj.toIntegrationPlaylist(editable = false)
        val id = playlist?.id ?: obj.string("id") ?: fallbackId
        val user = obj["user"] as? JsonObject
        val rawTracks = obj["tracks"] as? JsonArray
        val tracks = integrationTracksFromItems(rawTracks)
        val skippedFull = rawTracks.orEmpty().count { element ->
            val track = element as? JsonObject
            track != null && track.string("title") != null && !track.isPlayableIntegrationTrack()
        }
        val warnings = if (skippedFull > 0) {
            listOf("Some SoundCloud tracks are preview-only or unavailable and were skipped")
        } else emptyList()
        return ResolvedLinkResult(
            kind = "playlist",
            id = id,
            name = playlist?.name ?: obj.string("title") ?: "SoundCloud playlist",
            ownerName = playlist?.ownerName ?: user?.string("username"),
            ownerAvatarUrl = user?.string("avatar_url")?.replace("-large.", "-t500x500."),
            ownerUrl = playlist?.ownerUrl ?: user?.string("permalink_url"),
            artworkUrl = playlist?.artworkUrl ?: obj.string("artwork_url")?.replace("-large.", "-t500x500."),
            shareUrl = playlist?.shareUrl ?: obj.string("permalink_url") ?: shareUrlFor("playlist", id.orEmpty()),
            tracks = tracks,
            warnings = warnings,
        )
    }

    private fun resolveUserObject(obj: JsonObject, fallbackId: String?): ResolvedLinkResult? {
        val artist = obj.toIntegrationArtist() ?: return null
        val tracks = fetchTrackCollection("$UsersUrl/${enc(artist.id)}/tracks", listOf("limit" to "50"))
        return ResolvedLinkResult(
            kind = "user",
            id = artist.id,
            name = artist.name,
            ownerName = artist.name,
            ownerAvatarUrl = artist.artworkUrl,
            ownerUrl = artist.shareUrl,
            artworkUrl = artist.artworkUrl,
            shareUrl = artist.shareUrl ?: shareUrlFor("user", artist.id),
            tracks = tracks,
        )
    }

    override fun trimMemory() {
        shareUrls.clear()
        misses.clear()
    }

    // ---- integration response parsing -------------------------------------------------------

    private fun fetchJsonObject(label: String, buildUrl: (String) -> String): JsonObject? =
        when (val result = apiGet(buildUrl)) {
            is ApiResult.Ok -> parseJsonObject(result.text)
            is ApiResult.Failure -> {
                host.log("SoundCloud $label failed: ${result.reason}")
                null
            }
        }

    private fun fetchTrackCollection(url: String, params: List<Pair<String, String>> = emptyList()): List<IntegrationTrack> {
        val result = apiGet { client -> queryUrl(url, listOf("client_id" to client) + params) }
        if (result is ApiResult.Failure) {
            host.log("SoundCloud collection failed: ${result.reason}")
            return emptyList()
        }
        val text = (result as ApiResult.Ok).text
        val root = runCatching { json.parseToJsonElement(text) }.getOrNull()
        val items = when (root) {
            is JsonArray -> root
            is JsonObject -> root["collection"] as? JsonArray
            else -> null
        } ?: return emptyList()
        return integrationTracksFromItems(items)
    }

    private fun integrationTracksFromItems(items: JsonArray?): List<IntegrationTrack> {
        if (items == null) return emptyList()
        val slots = ArrayList<Pair<String, IntegrationTrack?>>()
        items.forEach { element ->
            val wrapper = element as? JsonObject
            val source = (wrapper?.get("track") as? JsonObject) ?: wrapper?.takeIf { it.string("title") != null }
            val id = source?.string("id") ?: wrapper?.string("id") ?: wrapper?.string("track_id") ?: (element as? JsonPrimitive)?.contentOrNull
            var track = source?.toIntegrationTrack(requirePlayable = true, fallbackId = id)
            if (track != null && wrapper != null && source !== wrapper) {
                timeOf(wrapper, "added_at", "created_at", "played_at", "timestamp")?.let { track = track.copy(addedAtMs = it) }
            }
            val slotId = id ?: track?.id
            when {
                track != null -> slots += (slotId ?: return@forEach) to track
                // an object with a title that was filtered out is unplayable, not one waiting to be fetched by id
                source?.string("title") == null && slotId != null -> slots += slotId to null
            }
        }
        val hydrated = hydrateTracksByIds(slots.filter { it.second == null }.map { it.first }.distinct())
        return slots.mapNotNull { (id, track) -> track ?: hydrated[id] }
    }

    private fun hydrateTracksByIds(ids: List<String>): Map<String, IntegrationTrack> {
        if (ids.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, IntegrationTrack>()
        for (chunk in ids.distinct().chunked(TrackBatch)) {
            val result = apiGet { client ->
                tracksByIdsUrl(chunk, client)
            }
            when (result) {
                is ApiResult.Ok -> {
                    val root = runCatching { json.parseToJsonElement(result.text) }.getOrNull()
                    val arr = when (root) {
                        is JsonArray -> root
                        is JsonObject -> root["collection"] as? JsonArray
                        else -> null
                    } ?: continue
                    arr.forEach { element ->
                        val track = (element as? JsonObject)?.toIntegrationTrack(requirePlayable = true)
                        val id = track?.id
                        if (id != null) out[id] = track
                    }
                }
                is ApiResult.Failure -> host.log("SoundCloud track lookup failed: ${result.reason}")
            }
        }
        return out
    }

    internal fun JsonObject.toIntegrationTrack(requirePlayable: Boolean = true, fallbackId: String? = null): IntegrationTrack? {
        val id = string("id")?.takeIf { it.isNotBlank() } ?: fallbackId ?: return null
        val title = string("title")?.takeIf { it.isNotBlank() } ?: return null
        if (requirePlayable && !isPlayableIntegrationTrack()) return null
        val user = this["user"] as? JsonObject
        val metadata = this["publisher_metadata"] as? JsonObject
        val artist = metadata?.string("artist")?.takeIf { it.isNotBlank() } ?: user?.string("username").orEmpty()
        val artwork = string("artwork_url")?.replace("-large.", "-t500x500.")
            ?: user?.string("avatar_url")?.replace("-large.", "-t500x500.")
        val permalink = string("permalink_url")?.takeIf { it.startsWith("http") }
            ?: user?.let { u ->
                val base = u.string("permalink_url") ?: u.string("permalink")?.let { "https://soundcloud.com/$it" }
                val slug = string("permalink")
                if (base != null && slug != null) "$base/$slug" else null
            }
        if (permalink != null) shareUrls["track:$id"] = permalink
        return IntegrationTrack(
            id = id,
            title = title,
            artist = artist,
            album = metadata?.string("album_title")?.takeIf { it.isNotBlank() },
            durationMs = string("duration")?.toLongOrNull() ?: string("full_duration")?.toLongOrNull(),
            artworkUrl = artwork,
            shareUrl = permalink,
            isrc = (string("isrc") ?: metadata?.string("isrc"))?.takeIf { it.isNotBlank() },
            addedAtMs = timeOf(this, "added_at", "created_at"),
            playedAtMs = timeOf(this, "played_at", "timestamp"),
        )
    }

    private fun JsonObject.isPlayableIntegrationTrack(): Boolean {
        if (bool("streamable") == false) return false
        if (string("policy").equals("SNIP", ignoreCase = true)) return false
        val media = this["media"] as? JsonObject
        val arr = media?.get("transcodings") as? JsonArray
        if (arr != null && arr.isNotEmpty()) {
            val transcodings = arr.mapNotNull { (it as? JsonObject)?.toTranscoding() }
            if (chooseTranscoding(transcodings) == null) return false
        }
        return true
    }

    private fun unplayableIntegrationReason(obj: JsonObject): String {
        if (obj.string("policy").equals("SNIP", ignoreCase = true)) return "SoundCloud only offers a 30-second preview for this track"
        if (obj.bool("streamable") == false) return "This SoundCloud track isn't streamable"
        val media = obj["media"] as? JsonObject
        val transcodings = (media?.get("transcodings") as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.toTranscoding() }
        return when {
            transcodings.isEmpty() -> "SoundCloud offered no streams for this track"
            transcodings.none { it.plainHls || it.requiresWidevine } && transcodings.any { it.fairPlayOnly } ->
                "SoundCloud only offers a FairPlay-protected stream, which can't be played on Android"
            else -> "No playable HLS AAC stream on SoundCloud"
        }
    }

    internal fun JsonObject.toIntegrationPlaylist(editable: Boolean = false): IntegrationPlaylist? {
        val id = string("id")?.takeIf { it.isNotBlank() } ?: return null
        val name = string("title")?.takeIf { it.isNotBlank() } ?: string("name")?.takeIf { it.isNotBlank() } ?: return null
        val user = this["user"] as? JsonObject
        val share = string("permalink_url")?.takeIf { it.startsWith("http") } ?: shareUrlFor("playlist", id)
        if (share != null) shareUrls["playlist:$id"] = share
        val ownerId = user?.string("id")
        return IntegrationPlaylist(
            id = id,
            name = name,
            description = string("description")?.takeIf { it.isNotBlank() },
            trackCount = string("track_count")?.toIntOrNull() ?: (this["tracks"] as? JsonArray)?.size,
            ownerName = user?.string("username")?.takeIf { it.isNotBlank() } ?: host.storage.get(KeyProfileName),
            ownerUrl = user?.string("permalink_url"),
            artworkUrl = string("artwork_url")?.replace("-large.", "-t500x500."),
            shareUrl = share,
            isLiked = false,
            isLibrary = false,
            isEditable = editable || (ownerId != null && ownerId == host.storage.get(KeyUserId)),
        )
    }

    internal fun JsonObject.toIntegrationArtist(): IntegrationArtist? {
        val id = string("id")?.takeIf { it.isNotBlank() } ?: return null
        val username = string("username")?.takeIf { it.isNotBlank() }
        val fullName = string("full_name")?.takeIf { it.isNotBlank() }
        val name = username ?: fullName ?: return null
        val permalink = string("permalink")?.takeIf { it.isNotBlank() }
        val share = string("permalink_url")?.takeIf { it.startsWith("http") }
            ?: permalink?.let { "https://soundcloud.com/$it" }
            ?: shareUrlFor("user", id)
        if (share != null) {
            shareUrls["user:$id"] = share
            shareUrls["artist:$id"] = share
        }
        return IntegrationArtist(
            id = id,
            name = name,
            genres = emptyList(),
            followers = string("followers_count")?.toLongOrNull(),
            artworkUrl = string("avatar_url")?.replace("-large.", "-t500x500."),
            shareUrl = share,
        )
    }

    private fun playlistTrackIds(root: JsonObject): List<String> =
        (root["tracks"] as? JsonArray).orEmpty().mapNotNull { element ->
            when (element) {
                is JsonObject -> element.string("id")
                is JsonPrimitive -> element.contentOrNull?.takeIf { it.isNotBlank() }
                else -> null
            }
        }

    private fun currentUserId(): String? {
        host.storage.get(KeyUserId)?.takeIf { it.isNotBlank() }?.let { return it }
        val token = oauthToken ?: return null
        val result = apiGetWithToken(
            { client -> queryUrl(MeUrl, listOf("client_id" to client)) },
            token = token,
            markExpiredOn401 = true,
        )
        if (result is ApiResult.Ok) parseJsonObject(result.text)?.let(::saveProfile)
        return host.storage.get(KeyUserId)?.takeIf { it.isNotBlank() }
    }

    internal data class SoundCloudLinkRef(
        val kind: String,
        val id: String? = null,
        val resolveUrl: String? = null,
    )

    internal fun parseSoundCloudLink(raw: String): SoundCloudLinkRef? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "https" && scheme != "http") return null
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return null
        if (host != "soundcloud.com" && !host.endsWith(".soundcloud.com")) return null
        val normalizedHost = when {
            host == "on.soundcloud.com" -> "on.soundcloud.com"
            host == "soundcloud.com" || host == "www.soundcloud.com" || host == "m.soundcloud.com" -> "soundcloud.com"
            else -> host
        }
        val path = uri.path.orEmpty().trimEnd('/').ifBlank { "" }
        val normalized = "https://$normalizedHost$path"
        val segments = path.split('/').filter { it.isNotBlank() }
        if (segments.isEmpty()) return null
        if (normalizedHost == "on.soundcloud.com") return SoundCloudLinkRef("resolve", resolveUrl = trimmed)
        if (segments[0].lowercase() in ReservedSoundCloudPaths) return null
        if (segments[0].equals("tracks", ignoreCase = true) && segments.getOrNull(1)?.all(Char::isDigit) == true) {
            return SoundCloudLinkRef("track", id = segments[1], resolveUrl = normalized)
        }
        if (segments[0].equals("playlists", ignoreCase = true) && segments.getOrNull(1)?.all(Char::isDigit) == true) {
            return SoundCloudLinkRef("playlist", id = segments[1], resolveUrl = normalized)
        }
        if (segments[0].equals("users", ignoreCase = true) && segments.getOrNull(1)?.all(Char::isDigit) == true) {
            return SoundCloudLinkRef("user", id = segments[1], resolveUrl = normalized)
        }
        if (segments.size >= 3 && segments[1].equals("sets", ignoreCase = true)) {
            return SoundCloudLinkRef("playlist", resolveUrl = normalized)
        }
        if (segments.size == 1) return SoundCloudLinkRef("user", resolveUrl = normalized)
        if (segments.size >= 2) return SoundCloudLinkRef("track", resolveUrl = normalized)
        return null
    }

    internal fun extractSessionToken(name: String, value: String): String? {
        val key = name.trim().lowercase()
        val pairs = when (key) {
            "oauth_token", "auth_token" -> listOf(key to value)
            "cookie", "cookies", "set-cookie", "set-cookie2", "x-set-cookie" -> parseCookiePairs(value)
            else -> emptyList()
        }
        val raw = pairs.firstOrNull { it.first.equals("oauth_token", ignoreCase = true) }?.second
            ?: pairs.firstOrNull { it.first.equals("auth_token", ignoreCase = true) }?.second
            ?: return null
        val decoded = decodeCookieValue(raw).trim().removeSurrounding("\"")
        return decoded.takeIf { it.isNotEmpty() }
    }

    internal fun validSessionToken(raw: String?): String? {
        val token = raw?.removeSurrounding("\"") ?: return null
        if (token.length !in 20..4096) return null
        if (!token.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' || it == '.' }) return null
        return token
    }

    private fun extractCookieValue(name: String, value: String, cookieName: String): String? {
        val key = name.trim().lowercase()
        val raw = when (key) {
            cookieName -> value
            "cookie", "cookies", "set-cookie", "set-cookie2", "x-set-cookie" ->
                parseCookiePairs(value).firstOrNull { it.first.equals(cookieName, ignoreCase = true) }?.second
            else -> null
        } ?: return null
        return decodeCookieValue(raw).trim().removeSurrounding("\"")
    }

    internal fun extractRefreshToken(name: String, value: String): String? =
        extractCookieValue(name, value, "oauth_refresh_token")?.takeIf(::validRefreshToken)

    private fun extractDataDome(name: String, value: String): String? =
        extractCookieValue(name, value, "datadome")?.takeIf(::validDataDome)

    private fun validDataDome(value: String): Boolean =
        value.length in 8..4096 && value.all { it.code in 0x21..0x7e }

    private fun validRefreshToken(value: String): Boolean =
        value.length in 8..4096 && value.all { it.code in 0x21..0x7e }

    // absorbs every known cookie set by Set-Cookie / x-set-cookie responses without ever logging values
    private fun responseCookies(headers: Map<String, String>): Map<String, String> {
        val found = LinkedHashMap<String, String>()
        for ((key, value) in headers) {
            if (!key.equals("x-set-cookie", ignoreCase = true) && !key.equals("set-cookie", ignoreCase = true)) continue
            SetCookieValueRegex.findAll(value).forEach { match ->
                val cookieName = match.groupValues[1].lowercase()
                val raw = match.groupValues[2].trim()
                if (raw.isEmpty()) return@forEach
                val decoded = decodeCookieValue(raw).trim().removeSurrounding("\"")
                if (decoded.isNotEmpty()) found[cookieName] = decoded
            }
        }
        return found
    }

    private fun parseCookiePairs(header: String): List<Pair<String, String>> =
        header.split(';').mapNotNull { part ->
            val piece = part.trim()
            val eq = piece.indexOf('=')
            if (eq <= 0) return@mapNotNull null
            val key = piece.substring(0, eq).trim()
            val value = piece.substring(eq + 1).trim()
            if (key.isEmpty()) null else key to value
        }

    private fun decodeCookieValue(raw: String): String =
        runCatching { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrElse { raw }

    private fun isSoundCloudUrl(raw: String): Boolean {
        if (raw.isBlank()) return true
        val host = runCatching { URI(raw).host?.lowercase()?.trimEnd('.') }.getOrNull() ?: return false
        return host == "soundcloud.com" || host.endsWith(".soundcloud.com")
    }

    private fun cleanNumericId(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.all(Char::isDigit)) return trimmed
        Regex("""(?:soundcloud:tracks:|/tracks/)(\d+)""").find(trimmed)?.groupValues?.get(1)?.let { return it }
        return null
    }

    private fun timeOf(obj: JsonObject, vararg keys: String): Long? {
        for (key in keys) {
            val raw = obj.string(key) ?: continue
            parseTimeMs(raw)?.let { return it }
        }
        return null
    }

    private fun parseTimeMs(raw: String): Long? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        value.toLongOrNull()?.let { number -> return if (number > 10_000_000_000L) number else number * 1000L }
        runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }.getOrNull()?.let { return it }
        runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()?.let { return it }
        return null
    }

    private fun parseJsonObject(text: String): JsonObject? =
        runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()

    private data class HistoryRow(
        val id: String?,
        val track: IntegrationTrack?,
        val playedAt: Long?,
        val contextName: String?,
        val contextUrl: String?,
    )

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
            confidence = confidenceFor(query, details),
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

    private fun apiGet(buildUrl: (String) -> String): ApiResult =
        apiCall("GET", buildUrl, token = oauthToken, markExpiredOn401 = true)

    internal fun apiGetWithToken(buildUrl: (String) -> String, token: String?, markExpiredOn401: Boolean): ApiResult =
        apiCall("GET", buildUrl, token = token, markExpiredOn401 = markExpiredOn401)

    internal fun apiCall(
        method: String,
        buildUrl: (String) -> String,
        body: String? = null,
        contentType: String? = null,
        token: String? = oauthToken,
        markExpiredOn401: Boolean = true,
    ): ApiResult {
        var activeToken = token
        var clientIdRetried = false
        var sessionRefreshTried = false

        if (activeToken != null && activeToken == oauthToken && pendingOAuthToken == null) {
            if (refreshSession(force = false) is RefreshOutcome.Renewed) {
                activeToken = oauthToken ?: activeToken
            }
        }

        while (true) {
            val id = clientId() ?: return ApiResult.Failure(ClientIdFailure)
            val response = try {
                host.http(
                    HttpRequest(
                        buildUrl(id),
                        method = method,
                        headers = apiHeadersFor(activeToken),
                        body = body?.toByteArray(Charsets.UTF_8),
                        contentType = contentType,
                    ),
                )
            } catch (e: Exception) {
                return ApiResult.Failure("SoundCloud didn't answer: ${exceptionSummary(e)}")
            }
            absorbResponseCookies(responseCookies(response.headers))
            when (response.code) {
                in 200..299 -> return ApiResult.Ok(response.text)
                401, 403 -> {
                    if (response.code == 401 && activeToken != null && activeToken == oauthToken &&
                        pendingOAuthToken == null && !sessionRefreshTried
                    ) {
                        sessionRefreshTried = true
                        when (refreshSession(force = true, failedToken = activeToken)) {
                            RefreshOutcome.Renewed -> {
                                activeToken = oauthToken ?: activeToken
                                continue
                            }
                            else -> {
                                if (markExpiredOn401) {
                                    expireAccount()
                                    return ApiResult.Failure(ExpiredMessage, response.code)
                                }
                                return ApiResult.Failure("SoundCloud didn't let us in", response.code)
                            }
                        }
                    }
                    if (response.code == 401 && activeToken != null && activeToken == oauthToken && markExpiredOn401) {
                        expireAccount()
                        return ApiResult.Failure(ExpiredMessage, response.code)
                    }
                    if (!clientIdRetried) {
                        clientIdRetried = true
                        forgetClientId()
                        continue
                    }
                    val reason = if (response.code == 401 || response.code == 403) "SoundCloud didn't let us in" else "SoundCloud answered ${response.code}"
                    return ApiResult.Failure(reason, response.code)
                }
                429 -> return ApiResult.Failure(RateLimitFailure, 429)
                else -> return ApiResult.Failure("SoundCloud answered ${response.code}", response.code)
            }
        }
    }

    private fun apiHeadersFor(token: String?): Map<String, String> {
        val headers = LinkedHashMap(apiHeadersBase)
        if (!token.isNullOrBlank()) headers["Authorization"] = "OAuth $token"
        currentDataDome()?.let { dataDome ->
            headers["X-DataDome-ClientId"] = dataDome
            headers["Cookie"] = "datadome=$dataDome"
        }
        return headers
    }

    private fun exceptionSummary(error: Exception): String {
        val name = error.javaClass.simpleName.ifBlank { error.javaClass.name }
        val message = error.message.orEmpty().replace(Regex("\\s+"), " ").trim().take(160)
        if (message.isEmpty()) return name
        val safe = redactSecrets(message)
        return "$name: $safe"
    }

    private fun redactSecrets(text: String): String {
        val secrets = listOfNotNull(oauthToken, pendingOAuthToken, pendingOAuthRefreshToken, currentDataDome())
            .filter { it.length >= 8 }
            .flatMap { secret ->
                listOf(secret, runCatching { URLEncoder.encode(secret, "UTF-8") }.getOrDefault(secret))
            }
            .distinct()
        return secrets.fold(text) { out, secret -> out.replace(secret, "[redacted]") }
    }

    private fun currentDataDome(): String? =
        pendingDataDome?.takeIf { it.isNotBlank() }
            ?: dataDomeMemory?.takeIf { it.isNotBlank() }
            ?: host.storage.get(KeyDataDome)?.takeIf { it.isNotBlank() }?.also { dataDomeMemory = it }

    private fun rememberDataDomeValue(dataDome: String) {
        if (pendingOAuthToken != null) {
            pendingDataDome = dataDome
        } else {
            dataDomeMemory = dataDome
            host.storage.set(KeyDataDome, dataDome)
        }
    }

    private fun absorbResponseCookies(cookies: Map<String, String>) {
        cookies["datadome"]?.takeIf(::validDataDome)?.let(::rememberDataDomeValue)
        cookies["oauth_refresh_token"]?.takeIf(::validRefreshToken)?.let { refresh ->
            if (pendingOAuthToken != null) {
                pendingOAuthRefreshToken = refresh
            } else if (oauthToken != null) {
                refreshTokenMemory = refresh
                host.storage.set(KeyOAuthRefreshToken, refresh)
            }
        }
    }

    private fun clearProvisional() {
        pendingOAuthToken = null
        pendingOAuthRefreshToken = null
        pendingDataDome = null
        dataDomeMemory = host.storage.get(KeyDataDome)?.takeIf { it.isNotBlank() }
    }

    internal val oauthToken: String?
        get() = oauthTokenMemory ?: host.storage.get(KeyOAuthToken)?.takeIf { it.isNotBlank() }?.also { oauthTokenMemory = it }

    internal val oauthRefreshToken: String?
        get() = refreshTokenMemory ?: host.storage.get(KeyOAuthRefreshToken)?.takeIf { it.isNotBlank() }?.also { refreshTokenMemory = it }

    internal fun parseJwtExpiry(token: String): Long? {
        val parts = token.split('.')
        if (parts.size != 3) return null
        val payload = parts[1]
        if (payload.isEmpty() || payload.length % 4 == 1) return null
        val padding = "=".repeat((4 - payload.length % 4) % 4)
        return runCatching {
            val decoded = Base64.getUrlDecoder().decode(payload + padding)
            val obj = json.parseToJsonElement(String(decoded, Charsets.UTF_8)) as? JsonObject ?: return@runCatching null
            val exp = (obj["exp"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: return@runCatching null
            exp.takeIf { it > 0L }
        }.getOrNull()
    }

    private fun expiryOf(token: String): Long? {
        if (tokenExpiryFor == token) return tokenExpiryEpochSeconds
        val parsed = parseJwtExpiry(token)
        tokenExpiryFor = token
        tokenExpiryEpochSeconds = parsed
        return parsed
    }

    private fun rememberExpiry(token: String) {
        tokenExpiryFor = token
        tokenExpiryEpochSeconds = parseJwtExpiry(token)
    }

    private fun tokenNeedsRefresh(token: String): Boolean {
        val exp = expiryOf(token) ?: return false
        val now = System.currentTimeMillis() / 1000L
        return exp - now < RefreshWindowSeconds
    }

    private fun expirySummary(token: String): String {
        val exp = expiryOf(token) ?: return "expiry unknown"
        val remaining = exp - System.currentTimeMillis() / 1000L
        return if (remaining > 0) "expiry recognized, ${remaining}s remaining" else "expiry recognized, expired"
    }

    private fun refreshSession(force: Boolean, failedToken: String? = null): RefreshOutcome {
        val initialToken = oauthToken ?: return RefreshOutcome.NoToken
        if (force && failedToken != null && initialToken != failedToken) return RefreshOutcome.Renewed
        if (!force && !tokenNeedsRefresh(initialToken)) return RefreshOutcome.NotNeeded

        var start = false
        var flight: RefreshFlight? = null
        synchronized(refreshLock) {
            val current = oauthToken ?: return RefreshOutcome.NoToken
            if (failedToken != null && current != failedToken) return RefreshOutcome.Renewed
            if (!force && !tokenNeedsRefresh(current)) return RefreshOutcome.NotNeeded
            val existing = activeRefresh
            if (existing != null && existing.token == current) {
                flight = existing
            } else {
                if (oauthRefreshToken.isNullOrBlank()) return RefreshOutcome.NoRefreshToken
                val created = RefreshFlight(current)
                activeRefresh = created
                flight = created
                start = true
            }
        }

        val active = flight ?: return RefreshOutcome.NoToken
        if (!start) {
            runCatching { active.latch.await() }
            return active.outcome ?: RefreshOutcome.Failure("no answer")
        }

        val generation = sessionGeneration
        val oldToken = active.token
        val oldRefresh = oauthRefreshToken
        val oldDataDome = currentDataDome()
        val outcome = try {
            if (oldRefresh.isNullOrBlank()) {
                RefreshOutcome.NoRefreshToken
            } else {
                when (val attempt = performRefresh(oldToken, oldRefresh, oldDataDome)) {
                    is RefreshAttempt.Ok -> {
                        if (persistRefreshedSession(generation, oldToken, attempt)) {
                            host.log("SoundCloud session renewed")
                            RefreshOutcome.Renewed
                        } else if (oauthToken == null) {
                            RefreshOutcome.NoToken
                        } else {
                            RefreshOutcome.Failure("session changed before refresh could be saved")
                        }
                    }
                    is RefreshAttempt.Failed -> {
                        host.log("SoundCloud session refresh failed: ${attempt.reason}")
                        RefreshOutcome.Failure(attempt.reason)
                    }
                }
            }
        } catch (e: Exception) {
            val reason = exceptionSummary(e)
            host.log("SoundCloud session refresh failed: $reason")
            RefreshOutcome.Failure(reason)
        }

        synchronized(refreshLock) {
            active.outcome = outcome
            if (activeRefresh === active) activeRefresh = null
        }
        active.latch.countDown()
        return outcome
    }

    private fun performRefresh(token: String, refreshToken: String, dataDome: String?): RefreshAttempt {
        var lastReason = "no answer"
        val cookieHeader = buildString {
            append("oauth_token=").append(token)
            append("; oauth_refresh_token=").append(refreshToken)
            if (!dataDome.isNullOrBlank()) append("; datadome=").append(dataDome)
        }
        for (url in RefreshUrls) {
            val headers = LinkedHashMap(apiHeadersBase)
            headers["Cookie"] = cookieHeader
            if (!dataDome.isNullOrBlank()) headers["X-DataDome-ClientId"] = dataDome
            val response = try {
                host.http(HttpRequest(url, method = "POST", headers = headers))
            } catch (e: Exception) {
                lastReason = exceptionSummary(e)
                continue
            }
            val cookies = responseCookies(response.headers)
            val newToken = validSessionToken(cookies["oauth_token"])
            if (response.ok && newToken != null) {
                val newRefresh = cookies["oauth_refresh_token"]?.takeIf(::validRefreshToken) ?: refreshToken
                val newDataDome = cookies["datadome"]?.takeIf(::validDataDome) ?: dataDome
                return RefreshAttempt.Ok(newToken, newRefresh, newDataDome)
            }
            lastReason = if (!response.ok) "HTTP ${response.code}" else "missing renewed oauth_token"
        }
        return RefreshAttempt.Failed(lastReason)
    }

    private fun persistRefreshedSession(generation: Long, expectedToken: String, attempt: RefreshAttempt.Ok): Boolean {
        synchronized(refreshLock) {
            if (generation != sessionGeneration || oauthToken != expectedToken) return false
            oauthTokenMemory = attempt.token
            host.storage.set(KeyOAuthToken, attempt.token)
            refreshTokenMemory = attempt.refreshToken
            host.storage.set(KeyOAuthRefreshToken, attempt.refreshToken)
            attempt.dataDome?.takeIf(::validDataDome)?.let {
                dataDomeMemory = it
                host.storage.set(KeyDataDome, it)
            }
            rememberExpiry(attempt.token)
            host.storage.set(KeyExpired, null)
            return true
        }
    }

    private fun expireAccount() {
        host.storage.set(KeyExpired, ExpiredMessage)
        host.log("SoundCloud: $ExpiredMessage")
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

    // ---- account sign-in, verification and session storage ----------------------------------

    override fun accountState(): AccountState {
        oauthToken ?: return AccountState.SignedOut
        host.storage.get(KeyExpired)?.takeIf { it.isNotBlank() }?.let { return AccountState.Expired(it) }
        return AccountState.SignedIn(host.storage.get(KeyAccountLabel)?.takeIf { it.isNotBlank() } ?: "SoundCloud")
    }

    override fun profile(): IntegrationProfile? {
        if (accountState() !is AccountState.SignedIn) return null
        return IntegrationProfile(
            displayName = host.storage.get(KeyProfileName)?.takeIf { it.isNotBlank() },
            handle = host.storage.get(KeyProfileHandle)?.takeIf { it.isNotBlank() },
            avatarUrl = host.storage.get(KeyProfileAvatar)?.takeIf { it.isNotBlank() },
            profileUrl = host.storage.get(KeyProfileUrl)?.takeIf { it.isNotBlank() },
        )
    }

    // called from the webview's UI thread: only validate and stash the cookie; verifyAccount does the network check on IO
    override fun onSignInHeader(name: String, value: String, url: String): Boolean {
        if (!isSoundCloudUrl(url)) return false
        val token = validSessionToken(extractSessionToken(name, value)) ?: return false
        val refreshToken = extractRefreshToken(name, value)
        val dataDome = extractDataDome(name, value)
        if (token == oauthToken && accountState() is AccountState.SignedIn) {
            if (refreshToken != null && refreshToken != oauthRefreshToken) {
                refreshTokenMemory = refreshToken
                host.storage.set(KeyOAuthRefreshToken, refreshToken)
            }
            if (dataDome != null && dataDome != currentDataDome()) {
                dataDomeMemory = dataDome
                host.storage.set(KeyDataDome, dataDome)
            }
            return true
        }
        if (token != pendingOAuthToken) {
            pendingOAuthToken = token
            pendingOAuthRefreshToken = refreshToken
            pendingDataDome = dataDome
        } else {
            if (refreshToken != null) pendingOAuthRefreshToken = refreshToken
            if (dataDome != null) pendingDataDome = dataDome
        }
        return true
    }

    override suspend fun verifyAccount(): AccountState {
        val pending = pendingOAuthToken
        val provisional = pending != null
        val token = pending ?: oauthToken ?: return AccountState.SignedOut
        if (provisional && validSessionToken(token) == null) {
            clearProvisional()
            return AccountState.SignedOut
        }
        val previousStoredToken = oauthToken
        val result = apiGetWithToken(
            { id -> queryUrl(MeUrl, listOf("client_id" to id)) },
            token = token,
            markExpiredOn401 = false,
        )
        when (result) {
            is ApiResult.Ok -> {
                val me = parseJsonObject(result.text)
                if (me == null || (me.string("id") == null && me.string("username") == null)) {
                    if (provisional) {
                        clearProvisional()
                        return AccountState.SignedOut
                    }
                    val reason = "SoundCloud's account answer was unreadable"
                    host.storage.set(KeyExpired, reason)
                    return AccountState.Expired(reason)
                }
                saveProfile(me)
                if (provisional) {
                    oauthTokenMemory = token
                    host.storage.set(KeyOAuthToken, token)
                    val refresh = pendingOAuthRefreshToken
                    if (refresh != null) {
                        refreshTokenMemory = refresh
                        host.storage.set(KeyOAuthRefreshToken, refresh)
                    } else if (token != previousStoredToken) {
                        refreshTokenMemory = null
                        host.storage.set(KeyOAuthRefreshToken, null)
                    }
                    val dataDome = pendingDataDome ?: dataDomeMemory
                    if (!dataDome.isNullOrBlank()) {
                        dataDomeMemory = dataDome
                        host.storage.set(KeyDataDome, dataDome)
                    }
                    pendingOAuthToken = null
                    pendingOAuthRefreshToken = null
                    pendingDataDome = null
                    rememberExpiry(token)
                }
                val activeToken = oauthToken
                if (activeToken == null) return AccountState.SignedOut
                rememberExpiry(activeToken)
                host.storage.set(KeyExpired, null)
                val refreshNote = if (!oauthRefreshToken.isNullOrBlank()) "refresh token captured" else "no refresh token"
                host.log("SoundCloud account verified; ${expirySummary(activeToken)}; $refreshNote")
                return AccountState.SignedIn(host.storage.get(KeyAccountLabel)?.takeIf { it.isNotBlank() } ?: "SoundCloud")
            }
            is ApiResult.Failure -> {
                if (result.code == 401 || result.code == 403) {
                    if (provisional) {
                        clearProvisional()
                        host.log("SoundCloud sign-in token rejected: HTTP ${result.code}")
                        return AccountState.SignedOut
                    }
                    expireAccount()
                    return AccountState.Expired(ExpiredMessage)
                }
                if (provisional) clearProvisional()
                host.log("SoundCloud account check failed: ${result.reason}")
                return if (provisional) AccountState.SignedOut else accountState()
            }
        }
    }

    override fun signOut() {
        synchronized(refreshLock) {
            sessionGeneration += 1
            oauthTokenMemory = null
            refreshTokenMemory = null
            tokenExpiryFor = null
            tokenExpiryEpochSeconds = null
            pendingOAuthToken = null
            pendingOAuthRefreshToken = null
            pendingDataDome = null
            dataDomeMemory = null
            activeRefresh = null
            AccountStorageKeys.forEach { host.storage.set(it, null) }
            shareUrls.clear()
        }
    }

    private fun saveProfile(me: JsonObject) {
        val id = me.string("id")?.takeIf { it.isNotBlank() }
        val username = me.string("username")?.takeIf { it.isNotBlank() }
            ?: me.string("full_name")?.takeIf { it.isNotBlank() }
            ?: "SoundCloud"
        val displayName = me.string("full_name")?.takeIf { it.isNotBlank() } ?: username
        val permalink = me.string("permalink")?.takeIf { it.isNotBlank() }
        val profileUrl = me.string("permalink_url")?.takeIf { it.startsWith("http") }
            ?: permalink?.let { "https://soundcloud.com/$it" }
            ?: "https://soundcloud.com"
        val avatar = me.string("avatar_url")?.replace("-large.", "-t500x500.")?.takeIf { it.isNotBlank() }
        host.storage.set(KeyUserId, id)
        host.storage.set(KeyAccountLabel, username)
        host.storage.set(KeyProfileName, displayName)
        host.storage.set(KeyProfileHandle, permalink ?: username)
        host.storage.set(KeyProfileAvatar, avatar)
        host.storage.set(KeyProfileUrl, profileUrl)
        me.string("likes_count")?.toIntOrNull()?.let { host.storage.set(KeyLikesCount, it.toString()) }
        shareUrls["user:$id"] = profileUrl
        shareUrls["artist:$id"] = profileUrl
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

    private fun tracksByIdsUrl(ids: List<String>, clientId: String): String =
        "$TracksUrl?ids=${ids.joinToString(",") { enc(it) }}&client_id=${enc(clientId)}"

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
        val metadata = this["publisher_metadata"] as? JsonObject
        val permalinkUrl = string("permalink_url")?.takeIf { it.startsWith("http") }
            ?: (this["user"] as? JsonObject)?.let { user ->
                val userUrl = user.string("permalink_url") ?: user.string("permalink")?.let { "https://soundcloud.com/$it" }
                val slug = string("permalink")
                if (userUrl != null && slug != null) "$userUrl/$slug" else null
            }
        if (permalinkUrl != null) shareUrls["track:$id"] = permalinkUrl
        return Track(
            catalog = CatalogTrack(
                id = id,
                title = title,
                artist = (this["user"] as? JsonObject)?.string("username").orEmpty(),
                album = metadata?.string("album_title")?.takeIf { it.isNotBlank() },
                durationMs = string("duration")?.toLongOrNull(),
                isrc = (string("isrc") ?: metadata?.string("isrc"))?.takeIf { it.isNotBlank() },
                thumbnailUrl = string("artwork_url")?.replace("-large.", "-t500x500."),
            ),
            transcodings = transcodings,
            trackAuthorization = string("track_authorization")?.takeIf { it.isNotBlank() },
            metadataArtist = metadata?.string("artist")?.takeIf { it.isNotBlank() },
            permalinkUrl = permalinkUrl,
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
        val metadataArtist: String? = null,
        val permalinkUrl: String? = null,
    )

    internal class RankedMatch(val track: Track, val score: Float)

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

    private sealed interface RefreshOutcome {
        data object NotNeeded : RefreshOutcome
        data object Renewed : RefreshOutcome
        data object NoToken : RefreshOutcome
        data object NoRefreshToken : RefreshOutcome
        data class Failure(val reason: String) : RefreshOutcome
    }

    private sealed interface RefreshAttempt {
        class Ok(val token: String, val refreshToken: String, val dataDome: String?) : RefreshAttempt
        class Failed(val reason: String) : RefreshAttempt
    }

    private class RefreshFlight(val token: String) {
        val latch = java.util.concurrent.CountDownLatch(1)
        @Volatile
        var outcome: RefreshOutcome? = null
    }

    internal sealed interface ApiResult {
        class Ok(val text: String) : ApiResult
        class Failure(val reason: String, val code: Int? = null) : ApiResult
    }

    private sealed interface SearchOutcome {
        class Ok(val tracks: List<Track>) : SearchOutcome
        class Failure(val reason: String) : SearchOutcome
    }

    companion object {
        const val Id = "soundcloud"
        const val LikedId = "soundcloud:liked"
        private const val ApiRoot = "https://api-v2.soundcloud.com"
        private const val HomeUrl = "https://soundcloud.com/"
        private const val MeUrl = "$ApiRoot/me"
        private const val SearchUrl = "$ApiRoot/search/tracks"
        private const val TracksUrl = "$ApiRoot/tracks"
        private const val UsersUrl = "$ApiRoot/users"
        private const val PlaylistsUrl = "$ApiRoot/playlists"
        private const val HistoryUrl = "$ApiRoot/me/play-history/tracks"
        private const val StreamUrl = "$ApiRoot/stream"
        private const val ChartsUrl = "$ApiRoot/charts"
        private const val LicenseUrl = "https://license.media-streaming.soundcloud.cloud/playback/widevine"
        private const val ClientIdKey = "client_id"
        private const val ApplicationIdKey = "client_application_id"
        private const val KeyOAuthToken = "oauth_token"
        private const val KeyOAuthRefreshToken = "oauth_refresh_token"
        private const val KeyDataDome = "datadome"
        private const val KeyExpired = "account_expired"
        private const val KeyUserId = "user_id"
        private const val KeyAccountLabel = "account_label"
        private const val KeyProfileName = "profile_name"
        private const val KeyProfileHandle = "profile_handle"
        private const val KeyProfileAvatar = "profile_avatar"
        private const val KeyProfileUrl = "profile_url"
        private const val KeyLikesCount = "likes_count"
        private val AccountStorageKeys = listOf(
            KeyOAuthToken, KeyOAuthRefreshToken, KeyDataDome, KeyExpired, KeyUserId, KeyAccountLabel, KeyProfileName,
            KeyProfileHandle, KeyProfileAvatar, KeyProfileUrl, KeyLikesCount,
        )
        private const val ExpiredMessage = "SoundCloud signed this session out. Sign in again."
        private const val RefreshWindowSeconds = 5L * 60
        private val RefreshUrls = listOf(
            "https://soundcloud.com/n/api/refresh-token",
            "$ApiRoot/-/refresh-token",
        )
        private const val DefaultApplicationId = "46941"
        private const val WidevineKeyFormat = "urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"
        private const val SearchLimit = 20
        private const val TrackBatch = 50
        private const val MaxAssetScripts = 6
        private const val MissMemoryMs = 30L * 60 * 1000
        private const val MatchThreshold = 0.68f
        private const val MinReuploadTitle = 0.72f
        private val ReservedSoundCloudPaths = setOf("charts", "discover", "stream", "search", "you", "upload", "notifications", "messages", "settings")
        private val StopWords = setOf("the", "and", "a", "an")
        private val VersionWords = listOf(
            "remix", "rmx", "live", "acoustic", "instrumental", "karaoke", "sped up", "speed up", "slowed",
            "nightcore", "demo", "cover", "edit", "mix", "version", "unplugged", "orchestral", "piano",
            "acapella", "a cappella", "mashup", "reverb", "8d", "lofi", "lo-fi", "stripped", "commentary",
            "interview", "intro", "outro", "skit", "extended", "radio edit", "remake", "beat", "new jazz",
        )
        private val VersionPatterns = VersionWords.map { word ->
            Regex("""(?<![\p{L}\p{N}])${Regex.escape(word)}(?![\p{L}\p{N}])""")
        }
        private const val ClientIdFailure = "SoundCloud's client id couldn't be read"
        private const val RateLimitFailure = "SoundCloud is rate-limiting us. Try again in a minute."
        private val PreferredPresets = listOf("aac_160k", "aac_96k", "abr_sq")

        // soundcloud serves its desktop page with the asset bundles to a desktop browser and redirects a mobile one to m.soundcloud.com
        private const val BrowserUserAgent =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"
        private val pageHeaders = mapOf("User-Agent" to BrowserUserAgent)
        private val apiHeadersBase = mapOf(
            "User-Agent" to BrowserUserAgent,
            "Accept" to "application/json",
            "Origin" to "https://soundcloud.com",
            "Referer" to "https://soundcloud.com/",
            "Accept-Language" to "en-US,en;q=0.9",
        )
        private val SetCookieValueRegex = Regex(
            """(?:^|[;,\s])(oauth_token|oauth_refresh_token|datadome)\s*=\s*([^;,\s]+)""",
            RegexOption.IGNORE_CASE,
        )
        private val ClientIdRegex = Regex("""(?:client_?id["']?\s*[:=]\s*["']?)([A-Za-z0-9]{20,40})""", RegexOption.IGNORE_CASE)
        private val ApplicationIdRegex = Regex("""client_application_id\s*[:=]\s*["']?(\d+)""", RegexOption.IGNORE_CASE)
        private val ScriptUrlRegex = Regex("""(?:https:)?//a-v2\.sndcdn\.com/assets/[^"'\s]+\.js""")
    }
}
