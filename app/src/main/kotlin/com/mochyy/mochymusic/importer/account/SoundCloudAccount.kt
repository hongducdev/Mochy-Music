// SoundCloudAccount.kt

package com.mochyy.mochymusic.importer.account

import android.content.Context
import com.mochyy.mochymusic.R
import com.mochyy.mochymusic.importer.ImportedTrack
import com.mochyy.mochymusic.importer.SoundCloudLink
import com.mochyy.mochymusic.importer.array
import com.mochyy.mochymusic.importer.idString
import com.mochyy.mochymusic.importer.long
import com.mochyy.mochymusic.importer.obj
import com.mochyy.mochymusic.importer.string
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.net.URLDecoder

private const val SERVICE = "SoundCloud"
private const val TRACK_BATCH = 50
private const val MAX_PAGES = 200
private const val MAX_ATTEMPTS = 4

internal const val SOUNDCLOUD_LIKED_ID = "soundcloud:likes"

/** localized wording for SoundCloud's account surface; the active import session supplies the app context */
internal object SoundCloudStrings {
    @Volatile private var context: Context? = null

    fun set(context: Context) {
        this.context = context.applicationContext
    }

    fun get(@androidx.annotation.StringRes id: Int, fallback: String, vararg args: Any): String =
        context?.let { context ->
            runCatching { context.getString(id, *args) }.getOrNull()?.takeIf { it.isNotBlank() }
        } ?: fallback
}

internal data class SoundCloudUser(
    val id: String,
    val username: String,
    val displayName: String?,
    val avatarUrl: String?,
    val permalinkUrl: String?,
)

/** the web session's cookie, URL-decoded; oauth_token is the current name and auth_token the legacy one */
internal fun soundCloudCookieTokens(cookieHeader: String?): List<String> {
    if (cookieHeader.isNullOrBlank()) return emptyList()
    val found = LinkedHashMap<String, String>()
    cookieHeader.split(';').forEach { pair ->
        val at = pair.indexOf('=')
        if (at <= 0) return@forEach
        val name = pair.substring(0, at).trim().lowercase()
        if (name != "oauth_token" && name != "auth_token") return@forEach
        val raw = pair.substring(at + 1).trim().removeSurrounding("\"")
        val decoded = if ('%' in raw) runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw) else raw
        if (decoded.isNotBlank() && found[name].isNullOrBlank()) found[name] = decoded
    }
    return listOfNotNull(found["oauth_token"], found["auth_token"]).distinct()
}

internal fun parseSoundCloudMe(body: String): SoundCloudUser? {
    val obj = AccountHttp.parse(body) ?: return null
    val id = obj.idString("id") ?: return null
    val username = obj.string("username") ?: obj.string("full_name") ?: return null
    val displayName = obj.string("full_name") ?: username
    val avatar = obj.string("avatar_url")?.replace("-large.", "-t500x500.")?.takeIf { it.isNotBlank() }
    val permalink = obj.string("permalink")
    val profile = obj.string("permalink_url")?.takeIf { it.startsWith("http") }
        ?: permalink?.let { "https://soundcloud.com/$it" }
    return SoundCloudUser(id = id, username = username, displayName = displayName, avatarUrl = avatar, permalinkUrl = profile)
}

/** one playlist from the user's library page */
internal fun parseSoundCloudPlaylist(obj: JsonObject): RemotePlaylist? {
    val id = obj.idString("id") ?: return null
    val name = obj.string("title") ?: SoundCloudStrings.get(R.string.sc_account_untitled_playlist, "Untitled playlist")
    val count = obj.long("track_count")?.toInt()
        ?: obj["tracks"].array().size.takeIf { obj["tracks"] is JsonArray }
    val owner = obj["user"].obj()?.string("username")
    val cover = obj.string("artwork_url")?.replace("-large.", "-t500x500.")?.takeIf { it.isNotBlank() }
    return RemotePlaylist(
        id = id,
        name = name,
        trackCount = count,
        subtitle = owner?.takeIf { it.isNotBlank() }?.let { SoundCloudStrings.get(R.string.sc_account_by_owner, "by $it", it) },
        coverUrl = cover,
    )
}

internal fun soundCloudAuthHeaders(token: String?): Map<String, String> =
    if (token.isNullOrBlank()) {
        mapOf("Accept" to "application/json")
    } else {
        mapOf("Accept" to "application/json", "Authorization" to "OAuth $token")
    }

object SoundCloudConnector : AccountConnector {
    override suspend fun connect(credentials: CapturedCredentials, context: Context): AccountLibrary? {
        SoundCloudStrings.set(context)
        for (token in credentials.untriedSoundCloudTokens()) {
            val result = SoundCloudLink.apiResult("${SoundCloudLink.API}/me", soundCloudAuthHeaders(token))
            when (result) {
                is SoundCloudLink.ApiResult.Ok -> {
                    val me = parseSoundCloudMe(result.text)
                    if (me == null) {
                        credentials.markTried(token)
                        continue
                    }
                    return SoundCloudLibrary(
                        token = token,
                        userId = me.id,
                        accountName = me.displayName ?: me.username,
                        accountPhotoUrl = me.avatarUrl,
                    )
                }
                is SoundCloudLink.ApiResult.Failure -> {
                    if (result.status == 429 || result.status in 500..599) {
                        throw AccountRetryLater(5)
                    }
                    credentials.markTried(token)
                }
            }
        }
        return null
    }
}

private class SoundCloudLibrary(
    token: String,
    private val userId: String,
    override val accountName: String?,
    override val accountPhotoUrl: String? = null,
) : AccountLibrary {
    private val authHeaders = soundCloudAuthHeaders(token)

    override suspend fun playlists(): List<RemotePlaylist> {
        val result = ArrayList<RemotePlaylist>()
        result += RemotePlaylist(
            id = SOUNDCLOUD_LIKED_ID,
            name = SoundCloudStrings.get(R.string.sc_account_liked_songs, "Liked Songs"),
            trackCount = null,
            subtitle = SoundCloudStrings.get(R.string.sc_account_liked_subtitle, "Imports as Liked songs"),
            isLiked = true,
        )
        var next: String? = "${SoundCloudLink.API}/users/$userId/playlists_without_albums?limit=50&linked_partitioning=1"
        var pages = 0
        while (next != null && pages++ < MAX_PAGES) {
            val page = json(next)
            val collection = page["collection"].array()
            if (collection.isEmpty()) break
            collection.forEach { element ->
                val playlist = element.obj()?.let(::parseSoundCloudPlaylist) ?: return@forEach
                if (result.none { it.id == playlist.id }) result += playlist
            }
            next = nextHref(page)
        }
        return result
    }

    override suspend fun tracks(playlist: RemotePlaylist): List<ImportedTrack> {
        if (playlist.isLiked) return likedTracks()
        if (playlist.isLibrary) return emptyList()
        val root = json("${SoundCloudLink.API}/playlists/${playlist.id}?representation=full")
        val album = if ((root["is_album"] as? JsonPrimitive)?.booleanOrNull == true) root.string("title") else null
        return tracksFromEntries(root["tracks"].array(), album)
    }

    private suspend fun likedTracks(): List<ImportedTrack> {
        val entries = ArrayList<JsonElement>()
        var next: String? = "${SoundCloudLink.API}/users/$userId/track_likes?limit=50&linked_partitioning=1"
        var pages = 0
        while (next != null && pages++ < MAX_PAGES) {
            val page = json(next)
            val collection = page["collection"].array()
            if (collection.isEmpty()) break
            entries += collection
            next = nextHref(page)
        }
        return tracksFromEntries(entries, album = null)
    }

    private suspend fun tracksFromEntries(entries: List<JsonElement>, album: String?): List<ImportedTrack> {
        val slots = ArrayList<Pair<String?, JsonObject?>>()
        val missing = LinkedHashSet<String>()
        entries.forEach { element ->
            val primitive = (element as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            if (primitive != null && primitive.all(Char::isDigit)) {
                slots += primitive to null
                missing += primitive
                return@forEach
            }
            val wrapper = element as? JsonObject ?: return@forEach
            val source = (wrapper["track"] as? JsonObject) ?: wrapper.takeIf { it.string("title") != null }
            if (source != null && source.string("title") != null) {
                val id = source.idString("id") ?: wrapper.idString("id")
                slots += id to source
            } else {
                val id = wrapper.idString("id") ?: wrapper.string("track_id") ?: wrapper.string("id")
                if (id != null) {
                    slots += id to null
                    missing += id
                }
            }
        }
        val hydrated = if (missing.isNotEmpty()) hydrateTracks(missing.toList()) else emptyMap()
        return slots.mapNotNull { (id, obj) ->
            val full = obj ?: id?.let(hydrated::get) ?: return@mapNotNull null
            SoundCloudLink.parseTrack(full, album, requirePlayable = true)
        }
    }

    private suspend fun hydrateTracks(ids: List<String>): Map<String, JsonObject> {
        val out = LinkedHashMap<String, JsonObject>()
        for (chunk in ids.distinct().chunked(TRACK_BATCH)) {
            val text = apiText("${SoundCloudLink.API}/tracks?ids=${chunk.joinToString(",")}")
            val root = runCatching { AccountHttp.json.parseToJsonElement(text) }.getOrNull()
            val array = when (root) {
                is JsonArray -> root
                is JsonObject -> root["collection"] as? JsonArray
                else -> null
            } ?: continue
            array.forEach { element ->
                val obj = element.obj() ?: return@forEach
                obj.idString("id")?.let { out[it] = obj }
            }
        }
        return out
    }

    private suspend fun json(url: String): JsonObject =
        AccountHttp.parse(apiText(url)) ?: throw AccountImportException(
            SoundCloudStrings.get(R.string.sc_account_unreadable, "SoundCloud sent something we couldn't read."),
        )

    private suspend fun apiText(url: String): String {
        repeat(MAX_ATTEMPTS) { attempt ->
            val result = try {
                SoundCloudLink.apiResult(url, authHeaders)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                throw AccountImportException(
                    e.message ?: SoundCloudStrings.get(R.string.sc_account_cant_reach, "Couldn't reach SoundCloud. Check your connection."),
                )
            }
            when (result) {
                is SoundCloudLink.ApiResult.Ok -> return result.text
                is SoundCloudLink.ApiResult.Failure -> when (result.status) {
                    401 -> throw AccountImportException(
                        SoundCloudStrings.get(R.string.sc_account_signed_out, "SoundCloud signed you out. Sign in again."),
                        signedOut = true,
                    )
                    403 -> throw AccountImportException(
                        SoundCloudStrings.get(R.string.sc_account_forbidden, "SoundCloud won't share this one (403)."),
                    )
                    429, 502, 503 -> delay((2L shl attempt).coerceIn(1, 30) * 1000)
                    404 -> throw AccountImportException(
                        SoundCloudStrings.get(R.string.sc_account_error, "SoundCloud answered with an error (404).", 404),
                    )
                    else -> throw AccountImportException(
                        SoundCloudStrings.get(
                            R.string.sc_account_error,
                            "SoundCloud answered with an error (${result.status}).",
                            result.status,
                        ),
                    )
                }
            }
        }
        throw AccountImportException(
            SoundCloudStrings.get(R.string.sc_account_busy, "SoundCloud is busy right now. Try again in a minute."),
        )
    }

    private fun nextHref(page: JsonObject): String? {
        val raw = page.string("next_href")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            raw.startsWith("https://") -> raw
            raw.startsWith("/") -> SoundCloudLink.API + raw
            else -> null
        }
    }
}
