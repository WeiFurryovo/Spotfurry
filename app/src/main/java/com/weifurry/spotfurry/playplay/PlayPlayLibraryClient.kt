package com.weifurry.spotfurry.playplay

import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.data.spotify.LocalLibrarySource
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryAlbum
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryEntry
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPage
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPlaylist
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.data.spotify.isSpotifyCoverUrl
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** Local metadata only. A caller must bind the request to a specific authorized generation. */
internal class PlayPlayLibraryClient(
    private val desktop: PlayPlayDesktopClient
) : LocalLibrarySource {
    private val json = Json { ignoreUnknownKeys = true }
    override val generation get() = PlayPlayStateBus.flow.value.libraryRevision
    private val usernames = LocalLibraryCache<String> { generation }
    suspend fun discardStale() = usernames.discardStale()

    override suspend fun load(query: SpotifyLibraryQuery): Result<SpotifyLibraryPage> = withContext(Dispatchers.IO) {
        val binding = query.binding
        fun changed() = Result.failure<SpotifyLibraryPage>(SpotifySessionException("CHANGED"))
        if (binding?.origin != LibraryOrigin.LOCAL || binding.generation != generation) return@withContext changed()
        if (query.albumQuery) return@withContext Result.failure(SpotifySessionException("SCOPE"))
        if (!desktop.canUseForLibrary()) return@withContext Result.failure(SpotifySessionException("LOCAL_UNAVAILABLE"))
        for (attempt in 0..1) {
            currentCoroutineContext().ensureActive()
            if (generation != binding.generation) return@withContext changed()
            val forceRefresh = attempt > 0
            val auth = try {
                val accessToken = desktop.ensureAccessToken(forceRefresh = forceRefresh)
                if (generation != binding.generation) return@withContext changed()
                val clientToken = desktop.ensureClientToken(forceRefresh = forceRefresh)
                accessToken to clientToken
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (generation != binding.generation) return@withContext changed()
                desktop.clearCredentialsIfInvalid(e.message)
                return@withContext Result.failure(
                    if (attempt > 0 || e.message?.contains("invalid_grant", ignoreCase = true) == true) {
                        SpotifySessionException("EXPIRED")
                    } else {
                        SpotifySessionException("NETWORK")
                    }
                )
            }
            currentCoroutineContext().ensureActive()
            if (generation != binding.generation) return@withContext changed()
            val (accessToken, clientToken) = auth
            try {
                val page = when (val source = query.source) {
                    SpotifyLibrarySource.Playlists -> fetchPlaylistsPage(query, accessToken, clientToken)
                    SpotifyLibrarySource.LikedSongs -> fetchLikedSongsPage(query, accessToken, clientToken)
                    is SpotifyLibraryPlaylist -> fetchPlaylistTracksPage(query, source.id, accessToken, clientToken)
                    SpotifyLibrarySource.SavedAlbums, is SpotifyLibraryAlbum ->
                        return@withContext Result.failure(SpotifySessionException("SCOPE"))
                }
                currentCoroutineContext().ensureActive()
                if (generation != binding.generation) return@withContext changed()
                return@withContext Result.success(page.copy(binding = binding))
            } catch (e: CancellationException) {
                throw e
            } catch (e: DesktopHttpException) {
                if (e.statusCode == 401 && attempt == 0) {
                    usernames.invalidate(binding.generation)
                    continue
                }
                if (e.statusCode == 401) {
                    return@withContext Result.failure(SpotifySessionException("EXPIRED"))
                }
                return@withContext Result.failure(SpotifyApiException(e.statusCode))
            } catch (e: PlaylistScanException) {
                return@withContext Result.failure(e)
            } catch (e: SpotifySessionException) {
                return@withContext Result.failure(e)
            } catch (e: IllegalArgumentException) {
                return@withContext Result.failure(SpotifySessionException("DATA"))
            } catch (e: Throwable) {
                return@withContext Result.failure(SpotifySessionException("NETWORK"))
            }
        }
        Result.failure(SpotifySessionException("EXPIRED"))
    }

    private suspend fun ensureUsername(revision: Long, accessToken: String, clientToken: String): String =
        usernames.get(revision) {
            val resp = pathfinderQuery(
                operationName = "profileAttributes",
                sha256Hash = PlayPlayConstants.HASH_PROFILE_ATTRIBUTES,
                variables = buildJsonObject {},
                accessToken = accessToken,
                clientToken = clientToken
            )
            resp.obj("data")?.obj("me")?.obj("profile")?.str("username")
                ?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("Missing canonical username in profileAttributes")
        }

    private suspend fun fetchPlaylistsPage(
        query: SpotifyLibraryQuery,
        accessToken: String,
        clientToken: String
    ): SpotifyLibraryPage {
        val revision = checkNotNull(query.binding).generation
        val context = currentCoroutineContext()
        fun checkCurrent() {
            context.ensureActive()
            if (revision != generation) throw SpotifySessionException("CHANGED")
        }
        val username = ensureUsername(revision, accessToken, clientToken)
        val encodedUser = URLEncoder.encode(username, StandardCharsets.UTF_8.name())
        val scan = scanPlaylists(query, MAX_ROOTLIST_PAGES) { rootOffset ->
            checkCurrent()
            val url = "${PlayPlayConstants.SPCLIENT_BASE_URL}/playlist/v2/user/$encodedUser/rootlist" +
                "?decorate=revision,attributes,length,owner&from=$rootOffset&length=$ROOTLIST_CHUNK"
            val body = httpGet(url, desktopHeaders(accessToken, clientToken))
            checkCurrent()
            parseRootlistChunk(body, rootOffset)
        }
        val pageEntries = scan.rows.map { playlist ->
            checkCurrent()
            if (playlist.name != FALLBACK_PLAYLIST_NAME) return@map playlist
            val meta = try {
                fetchPlaylistHeader(playlist.id, accessToken, clientToken)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null // A missing optional title must not discard a valid directory.
            }
            if (meta == null) playlist else playlist.copy(
                name = meta.first ?: playlist.name, itemCount = meta.second ?: playlist.itemCount
            )
        }
        return SpotifyLibraryPage(pageEntries, scan.total, scan.next, query.binding, scan.stats)
    }

    private fun fetchPlaylistHeader(
        playlistId: String,
        accessToken: String,
        clientToken: String
    ): Pair<String?, Int?> {
        val url = "${PlayPlayConstants.SPCLIENT_BASE_URL}/playlist/v2/playlist/$playlistId" +
            "?decorate=attributes,length,owner&from=0&length=0"
        val body = httpGet(url, desktopHeaders(accessToken, clientToken))
        val root = Json.parseToJsonElement(body) as? JsonObject ?: return null to null
        val name = root.obj("attributes")?.str("name")?.trim()?.takeIf { it.isNotEmpty() }
        val count = root.int("length")
        return name to count
    }

    private suspend fun fetchLikedSongsPage(
        query: SpotifyLibraryQuery,
        accessToken: String,
        clientToken: String
    ): SpotifyLibraryPage {
        val resp = pathfinderQuery(
            operationName = "fetchLibraryTracks",
            sha256Hash = PlayPlayConstants.HASH_FETCH_LIBRARY_TRACKS,
            variables = buildJsonObject {
                put("offset", query.offset)
                put("limit", PAGE_SIZE)
            },
            accessToken = accessToken,
            clientToken = clientToken
        )
        return parseLikedSongsResponse(query, resp)
    }

    private suspend fun fetchPlaylistTracksPage(
        query: SpotifyLibraryQuery,
        playlistId: String,
        accessToken: String,
        clientToken: String
    ): SpotifyLibraryPage {
        val url = "${PlayPlayConstants.SPCLIENT_BASE_URL}/playlist/v2/playlist/$playlistId" +
            "?decorate=attributes,length,owner&from=${query.offset}&length=$PAGE_SIZE"
        val body = httpGet(url, desktopHeaders(accessToken, clientToken))
        val parsed = parsePlaylistV2Page(body)
        val uris = parsed.trackUris.filterNotNull()
        currentCoroutineContext().ensureActive()
        if (query.binding?.generation != generation) throw SpotifySessionException("CHANGED")
        val decoratedById = if (uris.isNotEmpty()) {
            val resp = pathfinderQuery(
                operationName = "decorateContextTracks",
                sha256Hash = PlayPlayConstants.HASH_DECORATE_CONTEXT_TRACKS,
                variables = buildJsonObject {
                    put("uris", buildJsonArray { uris.forEach { add(JsonPrimitive(it)) } })
                },
                accessToken = accessToken,
                clientToken = clientToken
            )
            parseDecoratedTracks(resp)
        } else {
            emptyMap()
        }

        val entries: List<SpotifyLibraryEntry?> = parsed.trackUris.map { uri ->
            val id = uri?.removePrefix("spotify:track:") ?: return@map null
            decoratedById[id]
        }
        val total = parsed.totalLength
        val hasMore = when {
            total != null -> query.offset + PAGE_SIZE < total
            else -> parsed.rawItemCount >= PAGE_SIZE
        }
        return SpotifyLibraryPage(
            entries = entries,
            total = total,
            next = if (hasMore) query.next() else null
        )
    }

    private suspend fun pathfinderQuery(
        operationName: String,
        sha256Hash: String,
        variables: JsonObject,
        accessToken: String,
        clientToken: String
    ): JsonObject {
        val payloadObj = buildJsonObject {
            put("variables", variables)
            put("operationName", operationName)
            put(
                "extensions",
                buildJsonObject {
                    put(
                        "persistedQuery",
                        buildJsonObject {
                            put("version", 1)
                            put("sha256Hash", sha256Hash)
                        }
                    )
                }
            )
        }
        val bodyBytes = json.encodeToString(JsonObject.serializer(), payloadObj)
            .toByteArray(StandardCharsets.UTF_8)
        val headers = desktopHeaders(accessToken, clientToken) + mapOf(
            "Content-Type" to "application/json;charset=UTF-8"
        )
        val respBody = httpPost(PlayPlayConstants.PATHFINDER_ENDPOINT, bodyBytes, headers)
        val root = json.parseToJsonElement(respBody) as? JsonObject
            ?: throw IllegalArgumentException("Pathfinder response is not a JSON object")
        if (root["data"] !is JsonObject) {
            throw IllegalArgumentException("Pathfinder response missing data object")
        }
        return root
    }

    private fun desktopHeaders(accessToken: String, clientToken: String): Map<String, String> = mapOf(
        "Authorization" to "Bearer $accessToken",
        "client-token" to clientToken,
        "Accept" to "application/json",
        "User-Agent" to PlayPlayConstants.DESKTOP_USER_AGENT,
        "app-platform" to PlayPlayConstants.DESKTOP_PLATFORM,
        "spotify-app-version" to PlayPlayConstants.DESKTOP_VERSION
    )

    private fun httpGet(url: String, headers: Map<String, String>): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "GET"
            conn.useCaches = false
            conn.instanceFollowRedirects = false
            conn.connectTimeout = HTTP_TIMEOUT_MS
            conn.readTimeout = HTTP_TIMEOUT_MS
            for ((k, v) in headers) conn.setRequestProperty(k, v)
            val code = conn.responseCode
            if (code !in 200..299) {
                throw DesktopHttpException(code)
            }
            conn.inputStream.use { it.readAllLimited(MAX_RESPONSE_BYTES) }.decodeToString()
        } finally {
            conn.disconnect()
        }
    }

    private fun httpPost(url: String, body: ByteArray, headers: Map<String, String>): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "POST"
            conn.useCaches = false
            conn.instanceFollowRedirects = false
            conn.connectTimeout = HTTP_TIMEOUT_MS
            conn.readTimeout = HTTP_TIMEOUT_MS
            conn.doOutput = true
            for ((k, v) in headers) conn.setRequestProperty(k, v)
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            if (code !in 200..299) {
                throw DesktopHttpException(code)
            }
            conn.inputStream.use { it.readAllLimited(MAX_RESPONSE_BYTES) }.decodeToString()
        } finally {
            conn.disconnect()
        }
    }

    private fun InputStream.readAllLimited(maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = read(buf)
            if (n < 0) return out.toByteArray()
            total += n
            if (total > maxBytes) throw IllegalArgumentException("Response too large")
            out.write(buf, 0, n)
        }
    }

    internal data class RootlistChunk(
        val playlists: List<SpotifyLibraryPlaylist>,
        val rawCount: Int,
        val totalRawLength: Int?,
        val truncated: Boolean
    )

    internal data class PlaylistV2Page(
        val trackUris: List<String?>,
        val rawItemCount: Int,
        val totalLength: Int?
    )

    internal companion object {
        private const val PAGE_SIZE = 10
        private const val ROOTLIST_CHUNK = 100
        private const val MAX_ROOTLIST_PAGES = 10
        private const val HTTP_TIMEOUT_MS = 12_000
        private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
        private const val FALLBACK_PLAYLIST_NAME = "歌单"
        private val CATALOG_ID = Regex("[a-zA-Z0-9]{22}")

        private val ROOTLIST_PLAYLIST = Regex("""spotify:(?:user:[^:\s]+:)?playlist:(${CATALOG_ID.pattern})""")
        private val ROOTLIST_FOLDER = Regex("""spotify:(?:start|end)-group:[^:\s]+(?::.*)?""")

        internal fun parseRootlistChunk(body: String, rawOffset: Int = 0): RootlistChunk {
            val root = Json.parseToJsonElement(body) as? JsonObject
                ?: throw IllegalArgumentException("rootlist not object")
            val totalRawLength = root.int("length")
            require("length" !in root || totalRawLength != null) { "Invalid rootlist length" }
            // Only an explicit zero can stand in for omitted contents/items, never malformed fields.
            if (totalRawLength == 0 && "contents" !in root) return RootlistChunk(emptyList(), 0, 0, false)
            val contents = requireNotNull(root.obj("contents")) { "Missing rootlist contents" }
            val items = contents.arr("items")
            val metaItems = contents.arr("metaItems")
            val truncated = contents.bool("truncated")
            require("truncated" !in contents || truncated != null) { "Invalid rootlist truncation" }
            if (items.isNullOrEmpty()) {
                require(items != null || (totalRawLength == 0 && "items" !in contents)) { "Missing rootlist items" }
                require("metaItems" !in contents || metaItems?.isEmpty() == true) { "Unexpected rootlist metadata" }
                require(truncated != true && (totalRawLength == null || rawOffset >= totalRawLength)) {
                    "Incomplete rootlist page"
                }
                return RootlistChunk(emptyList(), 0, totalRawLength, false)
            }
            val playlists = ArrayList<SpotifyLibraryPlaylist>()
            var folders = 0
            for (i in items.indices) {
                val uri = (items[i] as? JsonObject)?.str("uri") ?: continue
                if (ROOTLIST_FOLDER.matches(uri)) {
                    folders++
                    continue
                }
                val id = ROOTLIST_PLAYLIST.matchEntire(uri)?.groupValues?.get(1) ?: continue
                val meta = metaItems?.getOrNull(i) as? JsonObject
                val attrs = meta?.obj("attributes")
                val name = attrs?.str("name")?.trim()?.takeIf { it.isNotEmpty() } ?: FALLBACK_PLAYLIST_NAME
                val count = meta?.int("length")
                playlists += SpotifyLibraryPlaylist(id = id, name = name, itemCount = count)
            }
            // Keep readable rows in mixed pages, but never turn unrecognized data into an empty library.
            require(playlists.isNotEmpty() || folders == items.size) { "Unrecognized rootlist entries" }
            return RootlistChunk(
                playlists = playlists,
                rawCount = items.size,
                totalRawLength = totalRawLength,
                truncated = truncated ?: false
            )
        }

        internal fun parseLikedSongsResponse(
            query: SpotifyLibraryQuery,
            root: JsonObject
        ): SpotifyLibraryPage {
            val tracks = root.obj("data")?.obj("me")?.obj("library")?.obj("tracks")
                ?: throw IllegalArgumentException("Missing data.me.library.tracks")
            val total = tracks.int("totalCount")
            val items = tracks.arr("items").orEmpty()
            val entries: List<SpotifyLibraryEntry?> = items.take(PAGE_SIZE).map { element ->
                val row = element as? JsonObject ?: return@map null
                val trackWrapper = row.obj("track") ?: return@map null
                val fallbackUri = trackWrapper.str("_uri") ?: trackWrapper.str("uri")
                val data = trackWrapper.obj("data") ?: trackWrapper
                parsePathfinderTrack(data, fallbackUri)
            }
            val next = query.next()?.takeIf { candidate ->
                if (total != null) candidate.offset < total else items.size >= PAGE_SIZE
            }
            return SpotifyLibraryPage(entries = entries, total = total, next = next)
        }

        internal fun parsePlaylistV2Page(body: String): PlaylistV2Page {
            val root = Json.parseToJsonElement(body) as? JsonObject
                ?: throw IllegalArgumentException("playlist/v2 not object")
            val totalLength = root.int("length")
            val items = root.obj("contents")?.arr("items").orEmpty()
            val uris = items.take(PAGE_SIZE).map { element ->
                val uri = (element as? JsonObject)?.str("uri")
                if (uri != null && uri.startsWith("spotify:track:")) {
                    val id = uri.removePrefix("spotify:track:")
                    if (CATALOG_ID.matches(id)) uri else null
                } else {
                    null
                }
            }
            return PlaylistV2Page(
                trackUris = uris,
                rawItemCount = items.size,
                totalLength = totalLength
            )
        }

        internal fun parseDecoratedTracks(root: JsonObject): Map<String, SpotifyLibrarySong> {
            val tracks = root.obj("data")?.arr("tracks").orEmpty()
            val map = LinkedHashMap<String, SpotifyLibrarySong>(tracks.size)
            for (element in tracks) {
                val wrapper = element as? JsonObject ?: continue
                val fallbackUri = wrapper.str("_uri") ?: wrapper.str("uri")
                val data = wrapper.obj("data") ?: wrapper
                val song = parsePathfinderTrack(data, fallbackUri) ?: continue
                map[song.id] = song
            }
            return map
        }

        internal fun parsePathfinderTrack(
            track: JsonObject,
            fallbackUri: String? = null
        ): SpotifyLibrarySong? {
            val uri = track.str("uri") ?: fallbackUri
            val id = track.str("id")?.takeIf(CATALOG_ID::matches)
                ?: uri?.removePrefix("spotify:track:")?.takeIf(CATALOG_ID::matches)
                ?: return null
            if (uri != null && !uri.startsWith("spotify:track:")) return null
            val name = track.str("name")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val artists = track.obj("artists")?.arr("items").orEmpty().mapNotNull { entry ->
                val obj = entry as? JsonObject ?: return@mapNotNull null
                val unwrapped = obj.obj("data") ?: obj
                unwrapped.obj("profile")?.str("name")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: unwrapped.str("name")?.trim()?.takeIf { it.isNotEmpty() }
            }.joinToString(" / ")
            val playable = track.obj("playability")?.bool("playable") ?: true
            val coverUrl = extractPathfinderCover(track.obj("albumOfTrack")?.obj("coverArt")?.arr("sources"))
            return SpotifyLibrarySong(
                id = id,
                name = name,
                artists = artists,
                playable = playable,
                coverUrl = coverUrl
            )
        }

        private fun extractPathfinderCover(sources: JsonArray?): String? {
            if (sources == null) return null
            var best: String? = null
            var bestRank = Int.MAX_VALUE
            for (entry in sources) {
                val obj = entry as? JsonObject ?: continue
                val url = obj.str("url") ?: continue
                if (!isSpotifyCoverUrl(url)) continue
                val width = obj.int("width") ?: obj.int("maxWidth")
                val height = obj.int("height") ?: obj.int("maxHeight")
                val edge = width ?: height
                val rank = when {
                    edge == null -> Int.MAX_VALUE - 1
                    edge !in 1..1024 -> continue
                    edge >= 160 -> edge
                    else -> 1024 + (160 - edge)
                }
                if (rank < bestRank) {
                    best = url
                    bestRank = rank
                }
            }
            return best
        }

        private fun JsonObject.obj(key: String): JsonObject? = get(key) as? JsonObject
        private fun JsonObject.arr(key: String): JsonArray? = get(key) as? JsonArray
        private fun JsonObject.str(key: String): String? =
            (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        private fun JsonObject.int(key: String): Int? =
            (get(key) as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 }
        private fun JsonObject.bool(key: String): Boolean? =
            (get(key) as? JsonPrimitive)?.booleanOrNull
    }
}

private class DesktopHttpException(val statusCode: Int) : RuntimeException("Desktop API HTTP $statusCode")
