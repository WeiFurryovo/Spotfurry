package com.weifurry.spotfurry.playplay

import com.weifurry.spotfurry.data.spotify.AlbumSearchPage
import com.weifurry.spotfurry.data.spotify.LAST_SEARCH_OFFSET
import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.data.spotify.LocalLibrarySource
import com.weifurry.spotfurry.data.spotify.MAX_SEARCH_TEXT
import com.weifurry.spotfurry.data.spotify.SEARCH_LIMIT
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryAlbum
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryEntry
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPage
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPlaylist
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.data.spotify.TrackSearchPage
import com.weifurry.spotfurry.data.spotify.checkedTrackUri
import com.weifurry.spotfurry.data.spotify.isSpotifyCoverUrl
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal data class EditablePlaylistsPage(
    val playlists: List<SpotifyLibraryPlaylist>,
    val alreadyInIds: Set<String>,
    val nextOffset: Int?
)

internal data class SpotifyUserProfile(
    val username: String,
    val displayName: String,
    val avatarUrl: String? = null
)

/** Local metadata only. A caller must bind the request to a specific authorized generation. */
internal class PlayPlayLibraryClient(
    private val desktop: PlayPlayDesktopClient
) : LocalLibrarySource {
    private val json = Json { ignoreUnknownKeys = true }
    override val generation get() = PlayPlayStateBus.flow.value.libraryRevision
    private val usernames = LocalLibraryCache<String> { generation }
    private val profiles = LocalLibraryCache<SpotifyUserProfile> { generation }
    private val profileState = MutableStateFlow<SpotifyUserProfile?>(null)
    val profile: StateFlow<SpotifyUserProfile?> = profileState.asStateFlow()
    private val savedAlbumIds = LocalLibraryCache<List<String>> { generation }
    private val savedTrackIds = LocalLibraryCache<Set<String>> { generation }

    suspend fun discardStale() {
        usernames.discardStale()
        profiles.discardStale()
        if (generation == null) profileState.value = null
        savedAlbumIds.discardStale()
        savedTrackIds.discardStale()
    }

    private suspend fun invalidateCaches(revision: Long) {
        usernames.invalidate(revision)
        profiles.invalidate(revision)
        savedAlbumIds.invalidate(revision)
        savedTrackIds.invalidate(revision)
    }

    private suspend fun <T> withDesktopAuth(
        binding: LibraryBinding?,
        block: suspend (accessToken: String, clientToken: String) -> T
    ): Result<T> = withContext(Dispatchers.IO) {
        fun changed() = Result.failure<T>(SpotifySessionException("CHANGED"))
        if (binding?.origin != LibraryOrigin.LOCAL || binding.generation != generation) return@withContext changed()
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
                val value = block(accessToken, clientToken)
                currentCoroutineContext().ensureActive()
                if (generation != binding.generation) return@withContext changed()
                return@withContext Result.success(value)
            } catch (e: CancellationException) {
                throw e
            } catch (e: DesktopHttpException) {
                if (e.statusCode == 401 && attempt == 0) {
                    invalidateCaches(binding.generation)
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

    override suspend fun load(query: SpotifyLibraryQuery): Result<SpotifyLibraryPage> {
        val binding = query.binding
        return withDesktopAuth(binding) { accessToken, clientToken ->
            val page = when (val source = query.source) {
                SpotifyLibrarySource.Playlists -> fetchPlaylistsPage(query, accessToken, clientToken)
                SpotifyLibrarySource.LikedSongs -> fetchLikedSongsPage(query, accessToken, clientToken)
                is SpotifyLibraryPlaylist -> fetchPlaylistTracksPage(query, source.id, accessToken, clientToken)
                SpotifyLibrarySource.SavedAlbums -> fetchSavedAlbumsPage(query, accessToken, clientToken)
                is SpotifyLibraryAlbum -> fetchAlbumTracksPage(query, source, accessToken, clientToken)
            }
            page.copy(binding = binding)
        }
    }

    override suspend fun searchTracks(
        text: String,
        offset: Int,
        binding: LibraryBinding
    ): Result<TrackSearchPage> = withDesktopAuth(binding) { accessToken, clientToken ->
        val term = validateSearchArgs(text, offset)
        val resp = pathfinderQuery(
            operationName = "searchDesktop",
            sha256Hash = PlayPlayConstants.HASH_SEARCH_DESKTOP,
            variables = searchDesktopVariables(term, offset, SEARCH_LIMIT),
            accessToken = accessToken,
            clientToken = clientToken
        )
        parseSearchTracksResponse(resp, offset).copy(binding = binding)
    }

    override suspend fun searchAlbums(
        text: String,
        offset: Int,
        binding: LibraryBinding
    ): Result<AlbumSearchPage> = withDesktopAuth(binding) { accessToken, clientToken ->
        val term = validateSearchArgs(text, offset)
        val resp = pathfinderQuery(
            operationName = "searchDesktop",
            sha256Hash = PlayPlayConstants.HASH_SEARCH_DESKTOP,
            variables = searchDesktopVariables(term, offset, SEARCH_LIMIT),
            accessToken = accessToken,
            clientToken = clientToken
        )
        parseSearchAlbumsResponse(resp, offset).copy(binding = binding)
    }

    suspend fun isTrackSaved(binding: LibraryBinding, trackUrl: String): Result<Boolean> {
        val trackUri = try {
            checkedTrackUri(trackUrl)
        } catch (_: IllegalArgumentException) {
            return Result.failure(SpotifySessionException("DATA"))
        }
        val trackId = trackUri.removePrefix("spotify:track:")
        return withDesktopAuth(binding) { accessToken, clientToken ->
            trackId in ensureSavedTrackIds(binding.generation, accessToken, clientToken)
        }
    }

    suspend fun saveTrack(binding: LibraryBinding, trackUrl: String): Result<Unit> {
        val trackUri = try {
            checkedTrackUri(trackUrl)
        } catch (_: IllegalArgumentException) {
            return Result.failure(SpotifySessionException("DATA"))
        }
        return withDesktopAuth(binding) { accessToken, clientToken ->
            val added = try {
                pathfinderQuery(
                    operationName = "addToLibrary",
                    sha256Hash = PlayPlayConstants.HASH_ADD_TO_LIBRARY,
                    variables = buildJsonObject {
                        put("libraryItemUris", buildJsonArray { add(JsonPrimitive(trackUri)) })
                        put("interactionId", JsonNull)
                    },
                    accessToken = accessToken,
                    clientToken = clientToken,
                    requireNoErrors = true
                )
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: DesktopHttpException) {
                if (e.statusCode == 401) throw e
                false
            } catch (e: SpotifySessionException) {
                if (e.reason == "CHANGED") throw e
                false
            } catch (_: IllegalArgumentException) {
                false
            }
            if (!added) {
                writeCollectionItem(
                    revision = binding.generation,
                    set = COLLECTION_SET,
                    item = CollectionItem(
                        identifier = trackUri,
                        addedAtSeconds = System.currentTimeMillis() / 1000L,
                        isRemoved = false
                    ),
                    accessToken = accessToken,
                    clientToken = clientToken
                )
            }
            savedTrackIds.invalidate(binding.generation)
        }
    }

    suspend fun loadEditablePlaylists(
        binding: LibraryBinding,
        trackUrl: String,
        offset: Int = 0
    ): Result<EditablePlaylistsPage> {
        val trackUri = try {
            require(offset >= 0)
            checkedTrackUri(trackUrl)
        } catch (_: IllegalArgumentException) {
            return Result.failure(SpotifySessionException("DATA"))
        }
        return withDesktopAuth(binding) { accessToken, clientToken ->
            val resp = pathfinderQuery(
                operationName = "editablePlaylists",
                sha256Hash = PlayPlayConstants.HASH_EDITABLE_PLAYLISTS,
                variables = buildJsonObject {
                    put("offset", offset)
                    put("limit", EDITABLE_PLAYLISTS_LIMIT)
                    put("textFilter", "")
                    put("folderUri", JsonNull)
                    put("uris", buildJsonArray { add(JsonPrimitive(trackUri)) })
                },
                accessToken = accessToken,
                clientToken = clientToken
            )
            parseEditablePlaylistsResponse(resp, offset)
        }
    }

    suspend fun addTrackToPlaylist(
        binding: LibraryBinding,
        trackUrl: String,
        playlistId: String
    ): Result<Unit> {
        val trackUri = try {
            require(CATALOG_ID.matches(playlistId))
            checkedTrackUri(trackUrl)
        } catch (_: IllegalArgumentException) {
            return Result.failure(SpotifySessionException("DATA"))
        }
        return withDesktopAuth(binding) { accessToken, clientToken ->
            pathfinderQuery(
                operationName = "addToPlaylist",
                sha256Hash = PlayPlayConstants.HASH_ADD_TO_PLAYLIST,
                variables = buildJsonObject {
                    put("playlistUri", "spotify:playlist:$playlistId")
                    put("playlistItemUris", buildJsonArray { add(JsonPrimitive(trackUri)) })
                    put(
                        "newPosition",
                        buildJsonObject {
                            put("moveType", "BOTTOM_OF_PLAYLIST")
                            put("fromUid", JsonNull)
                        }
                    )
                    put("interactionId", JsonNull)
                },
                accessToken = accessToken,
                clientToken = clientToken,
                requireNoErrors = true
            )
            Unit
        }
    }

    suspend fun loadProfile(revision: Long): SpotifyUserProfile? =
        withDesktopAuth(LibraryBinding(LibraryOrigin.LOCAL, revision)) { accessToken, clientToken ->
            ensureProfile(revision, accessToken, clientToken)
        }.getOrNull()

    private suspend fun ensureProfile(
        revision: Long,
        accessToken: String,
        clientToken: String
    ): SpotifyUserProfile = profiles.get(revision) {
        val resp = pathfinderQuery(
            operationName = "profileAttributes",
            sha256Hash = PlayPlayConstants.HASH_PROFILE_ATTRIBUTES,
            variables = buildJsonObject {},
            accessToken = accessToken,
            clientToken = clientToken
        )
        val parsed = parseProfileAttributes(resp)
            ?: throw IllegalArgumentException("Missing canonical username in profileAttributes")
        profileState.value = parsed
        parsed
    }

    private suspend fun ensureUsername(revision: Long, accessToken: String, clientToken: String): String =
        usernames.get(revision) {
            ensureProfile(revision, accessToken, clientToken).username
        }

    private suspend fun ensureSavedAlbumIds(
        revision: Long,
        accessToken: String,
        clientToken: String
    ): List<String> = savedAlbumIds.get(revision) {
        fetchCollectionItems(revision, COLLECTION_SET, accessToken, clientToken)
            .asSequence()
            .filter { !it.isRemoved && it.identifier.startsWith("spotify:album:") }
            .mapNotNull { item ->
                val id = item.identifier.removePrefix("spotify:album:")
                if (CATALOG_ID.matches(id)) id to item.addedAtSeconds else null
            }
            .sortedByDescending { it.second }
            .map { it.first }
            .distinct()
            .toList()
    }

    private suspend fun ensureSavedTrackIds(
        revision: Long,
        accessToken: String,
        clientToken: String
    ): Set<String> = savedTrackIds.get(revision) {
        fetchCollectionItems(revision, COLLECTION_SET, accessToken, clientToken)
            .asSequence()
            .filter { !it.isRemoved && it.identifier.startsWith("spotify:track:") }
            .mapNotNull { item ->
                val id = item.identifier.removePrefix("spotify:track:")
                id.takeIf(CATALOG_ID::matches)
            }
            .toSet()
    }

    private suspend fun fetchCollectionItems(
        revision: Long,
        set: String,
        accessToken: String,
        clientToken: String
    ): List<CollectionItem> {
        val username = ensureUsername(revision, accessToken, clientToken)
        val items = ArrayList<CollectionItem>()
        val seenTokens = HashSet<String>()
        var token: String? = null
        for (pageIndex in 0 until MAX_COLLECTION_PAGES) {
            currentCoroutineContext().ensureActive()
            if (revision != generation) throw SpotifySessionException("CHANGED")
            val req = PlayPlayProto.encodeCollectionPageRequest(username, set, token, COLLECTION_PAGE_LIMIT)
            val respBytes = httpPostBytes(
                url = "${PlayPlayConstants.SPCLIENT_BASE_URL}/collection/v2/paging",
                body = req,
                headers = collectionHeaders(accessToken, clientToken)
            )
            currentCoroutineContext().ensureActive()
            if (revision != generation) throw SpotifySessionException("CHANGED")
            val parsed = PlayPlayProto.parseCollectionPageResponse(respBytes)
            items.addAll(parsed.items)
            val next = parsed.nextPageToken
            if (next.isNullOrEmpty() || !seenTokens.add(next)) break
            token = next
        }
        return items
    }

    private suspend fun writeCollectionItem(
        revision: Long,
        set: String,
        item: CollectionItem,
        accessToken: String,
        clientToken: String
    ) {
        val username = ensureUsername(revision, accessToken, clientToken)
        val req = PlayPlayProto.encodeCollectionWriteRequest(
            username = username,
            set = set,
            items = listOf(item),
            clientUpdateId = UUID.randomUUID().toString()
        )
        httpPostBytes(
            url = "${PlayPlayConstants.SPCLIENT_BASE_URL}/collection/v2/write",
            body = req,
            headers = collectionHeaders(accessToken, clientToken)
        )
    }

    private suspend fun fetchSavedAlbumsPage(
        query: SpotifyLibraryQuery,
        accessToken: String,
        clientToken: String
    ): SpotifyLibraryPage {
        val revision = checkNotNull(query.binding).generation
        if (query.offset == 0) savedAlbumIds.invalidate(revision)
        val allIds = ensureSavedAlbumIds(revision, accessToken, clientToken)
        val slice = allIds.drop(query.offset).take(query.pageSize)
        val entries = ArrayList<SpotifyLibraryEntry?>(slice.size)
        for (albumId in slice) {
            currentCoroutineContext().ensureActive()
            if (revision != generation) throw SpotifySessionException("CHANGED")
            val resp = pathfinderQuery(
                operationName = "getAlbum",
                sha256Hash = PlayPlayConstants.HASH_GET_ALBUM,
                variables = buildJsonObject {
                    put("uri", "spotify:album:$albumId")
                    put("locale", "")
                    put("offset", 0)
                    put("limit", 1)
                },
                accessToken = accessToken,
                clientToken = clientToken
            )
            entries += parseAlbumUnion(resp)
        }
        val hasMore = query.offset + query.pageSize < allIds.size
        return SpotifyLibraryPage(
            entries = entries,
            total = allIds.size,
            next = if (hasMore) query.next() else null
        )
    }

    private suspend fun fetchAlbumTracksPage(
        query: SpotifyLibraryQuery,
        album: SpotifyLibraryAlbum,
        accessToken: String,
        clientToken: String
    ): SpotifyLibraryPage {
        val resp = pathfinderQuery(
            operationName = "getAlbum",
            sha256Hash = PlayPlayConstants.HASH_GET_ALBUM,
            variables = buildJsonObject {
                put("uri", "spotify:album:${album.id}")
                put("locale", "")
                put("offset", query.offset)
                put("limit", query.pageSize)
            },
            accessToken = accessToken,
            clientToken = clientToken
        )
        return parseAlbumTracksResponse(query, album, resp)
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

    /** Read one bounded metadata batch under the same local login that supplied the queue. */
    suspend fun queueMetadata(
        revision: Long,
        ids: List<String>
    ): Result<Map<String, SpotifyLibrarySong>> {
        if (ids.size !in 1..QUEUE_BATCH_SIZE || ids.any { !CATALOG_ID.matches(it) }) {
            return Result.failure(SpotifySessionException("DATA"))
        }
        val uris = ids.distinct().map { "spotify:track:$it" }
        return withDesktopAuth(LibraryBinding(LibraryOrigin.LOCAL, revision)) { accessToken, clientToken ->
            decorateContextTracks(uris, accessToken, clientToken)
        }
    }

    private suspend fun decorateContextTracks(
        uris: List<String>,
        accessToken: String,
        clientToken: String
    ): Map<String, SpotifyLibrarySong> {
        if (uris.isEmpty()) return emptyMap()
        val resp = pathfinderQuery(
            operationName = "decorateContextTracks",
            sha256Hash = PlayPlayConstants.HASH_DECORATE_CONTEXT_TRACKS,
            variables = buildJsonObject {
                put("uris", buildJsonArray { uris.forEach { add(JsonPrimitive(it)) } })
            },
            accessToken = accessToken,
            clientToken = clientToken
        )
        return parseDecoratedTracks(resp)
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
        val decoratedById = decorateContextTracks(uris, accessToken, clientToken)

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
        clientToken: String,
        requireNoErrors: Boolean = false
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
        checkPathfinderErrors(root, requireNoErrors)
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

    private fun collectionHeaders(accessToken: String, clientToken: String): Map<String, String> =
        desktopHeaders(accessToken, clientToken) + mapOf(
            "Content-Type" to PlayPlayConstants.COLLECTION_PROTO_CONTENT_TYPE,
            "Accept" to PlayPlayConstants.COLLECTION_PROTO_CONTENT_TYPE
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

    private fun httpPost(url: String, body: ByteArray, headers: Map<String, String>): String =
        httpPostBytes(url, body, headers).decodeToString()

    private fun httpPostBytes(url: String, body: ByteArray, headers: Map<String, String>): ByteArray {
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
            conn.inputStream.use { it.readAllLimited(MAX_RESPONSE_BYTES) }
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
        internal const val QUEUE_BATCH_SIZE = 10
        private const val PAGE_SIZE = 10
        private const val ROOTLIST_CHUNK = 100
        private const val MAX_ROOTLIST_PAGES = 10
        private const val COLLECTION_SET = "collection"
        private const val COLLECTION_PAGE_LIMIT = 300
        private const val MAX_COLLECTION_PAGES = 30
        private const val EDITABLE_PLAYLISTS_LIMIT = 20
        private const val HTTP_TIMEOUT_MS = 12_000
        private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
        private const val FALLBACK_PLAYLIST_NAME = "歌单"
        private val CATALOG_ID = Regex("[a-zA-Z0-9]{22}")

        private val ROOTLIST_PLAYLIST = Regex("""spotify:(?:user:[^:\s]+:)?playlist:(${CATALOG_ID.pattern})""")
        private val ROOTLIST_FOLDER = Regex("""spotify:(?:start|end)-group:[^:\s]+(?::.*)?""")

        internal fun validateSearchArgs(text: String, offset: Int): String {
            require(offset in 0..LAST_SEARCH_OFFSET && offset % SEARCH_LIMIT == 0)
            val query = text.trim()
            require(query.length in 1..MAX_SEARCH_TEXT && text.none(Char::isISOControl) &&
                Charsets.UTF_8.newEncoder().canEncode(query))
            return query
        }

        internal fun searchDesktopVariables(term: String, offset: Int, limit: Int): JsonObject = buildJsonObject {
            put("searchTerm", term)
            put("offset", offset)
            put("limit", limit)
            put("numberOfTopResults", 5)
            put("includeAudiobooks", false)
            put("includeArtistHasConcertsField", false)
            put("includePreReleases", false)
            put("includeLocalConcertsField", false)
            put("includeAuthors", false)
        }

        internal fun checkPathfinderErrors(root: JsonObject, requireNoErrors: Boolean = false) {
            val errors = root.arr("errors") ?: return
            if (errors.isEmpty()) return
            for (entry in errors) {
                val obj = entry as? JsonObject ?: continue
                val msg = obj.str("message").orEmpty()
                val code = obj.obj("extensions")?.str("code").orEmpty()
                if (msg.contains("PersistedQueryNotFound", ignoreCase = true) ||
                    code.equals("PERSISTED_QUERY_NOT_FOUND", ignoreCase = true)
                ) {
                    throw SpotifySessionException("HASH_STALE")
                }
            }
            if (requireNoErrors) {
                throw IllegalArgumentException("Pathfinder returned errors")
            }
        }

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

        internal fun parseAlbumUnion(root: JsonObject): SpotifyLibraryAlbum? {
            val union = root.obj("data")?.obj("albumUnion") ?: return null
            return parsePathfinderAlbum(union)
        }

        internal fun parseAlbumTracksResponse(
            query: SpotifyLibraryQuery,
            album: SpotifyLibraryAlbum,
            root: JsonObject
        ): SpotifyLibraryPage {
            val union = root.obj("data")?.obj("albumUnion")
                ?: throw IllegalArgumentException("Missing data.albumUnion")
            val parsedAlbum = parsePathfinderAlbum(union) ?: album
            val tracksObj = union.obj("tracksV2") ?: union.obj("tracks")
                ?: throw IllegalArgumentException("Missing albumUnion.tracksV2")
            val total = tracksObj.int("totalCount")
            val items = tracksObj.arr("items")
                ?: throw IllegalArgumentException("Missing album tracks items")
            val cover = parsedAlbum.coverUrl ?: album.coverUrl
            val fallbackArtists = parsedAlbum.artists.ifBlank { album.artists }
            val restricted = parsedAlbum.restricted || album.restricted
            val entries: List<SpotifyLibraryEntry?> = items.take(query.pageSize).map { element ->
                val row = element as? JsonObject ?: return@map null
                val inner = row.obj("track") ?: row.obj("item") ?: row
                val fallbackUri = inner.str("_uri") ?: inner.str("uri")
                val data = inner.obj("data") ?: inner
                parsePathfinderTrack(data, fallbackUri)?.let { song ->
                    song.copy(
                        artists = song.artists.ifBlank { fallbackArtists },
                        coverUrl = cover ?: song.coverUrl,
                        playable = song.playable && !restricted
                    )
                }
            }
            val next = query.next()?.takeIf { candidate ->
                if (total != null) candidate.offset < total else items.size >= query.pageSize
            }
            return SpotifyLibraryPage(entries = entries, total = total, next = next)
        }

        internal fun parsePathfinderAlbum(
            album: JsonObject,
            fallbackUri: String? = null
        ): SpotifyLibraryAlbum? {
            val unwrapped = unwrapPathfinder(album)
            val uri = unwrapped.str("uri") ?: fallbackUri
            val id = unwrapped.str("id")?.takeIf(CATALOG_ID::matches)
                ?: uri?.removePrefix("spotify:album:")?.takeIf(CATALOG_ID::matches)
                ?: return null
            if (uri != null && !uri.startsWith("spotify:album:")) return null
            val name = unwrapped.str("name")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val artists = unwrapped.obj("artists")?.arr("items").orEmpty().mapNotNull { entry ->
                val obj = entry as? JsonObject ?: return@mapNotNull null
                val inner = unwrapPathfinder(obj)
                inner.obj("profile")?.str("name")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: inner.str("name")?.trim()?.takeIf { it.isNotEmpty() }
            }.joinToString(" / ")
            val itemCount = unwrapped.obj("tracksV2")?.int("totalCount")
                ?: unwrapped.obj("tracks")?.int("totalCount")
            val coverUrl = extractPathfinderCover(unwrapped.obj("coverArt")?.arr("sources"))
            val playable = unwrapped.obj("playability")?.bool("playable") ?: true
            return SpotifyLibraryAlbum(
                id = id,
                name = name,
                artists = artists,
                itemCount = itemCount,
                coverUrl = coverUrl,
                restricted = !playable
            )
        }

        internal fun parseSearchTracksResponse(root: JsonObject, offset: Int): TrackSearchPage {
            require(offset in 0..LAST_SEARCH_OFFSET && offset % SEARCH_LIMIT == 0)
            val tracksV2 = root.obj("data")?.obj("searchV2")?.obj("tracksV2")
                ?: throw IllegalArgumentException("Missing data.searchV2.tracksV2")
            val items = tracksV2.arr("items")
                ?: throw IllegalArgumentException("Missing tracksV2.items")
            val songs = items.take(SEARCH_LIMIT).mapNotNull { element ->
                val row = element as? JsonObject ?: return@mapNotNull null
                val inner = row.obj("item") ?: row.obj("track") ?: row
                val fallbackUri = inner.str("_uri") ?: inner.str("uri")
                val data = unwrapPathfinder(inner)
                parsePathfinderTrack(data, fallbackUri)
            }.distinctBy { it.id }
            val nextOffset = resolveSearchNextOffset(tracksV2, offset, items.size)
            return TrackSearchPage(songs = songs, nextOffset = nextOffset)
        }

        internal fun parseSearchAlbumsResponse(root: JsonObject, offset: Int): AlbumSearchPage {
            require(offset in 0..LAST_SEARCH_OFFSET && offset % SEARCH_LIMIT == 0)
            val searchV2 = root.obj("data")?.obj("searchV2")
                ?: throw IllegalArgumentException("Missing data.searchV2")
            val albumsObj = searchV2.obj("albumsV2") ?: searchV2.obj("albums")
                ?: throw IllegalArgumentException("Missing data.searchV2.albumsV2")
            val items = albumsObj.arr("items")
                ?: throw IllegalArgumentException("Missing albumsV2.items")
            val albums = items.take(SEARCH_LIMIT).mapNotNull { element ->
                val row = element as? JsonObject ?: return@mapNotNull null
                val fallbackUri = row.str("_uri") ?: row.str("uri")
                parsePathfinderAlbum(row, fallbackUri)
            }.distinctBy { it.id }
            val nextOffset = resolveSearchNextOffset(albumsObj, offset, items.size)
            return AlbumSearchPage(albums = albums, nextOffset = nextOffset)
        }

        internal fun parseEditablePlaylistsResponse(root: JsonObject, offset: Int): EditablePlaylistsPage {
            val editable = root.obj("data")?.obj("me")?.obj("editablePlaylists")
                ?: throw IllegalArgumentException("Missing data.me.editablePlaylists")
            val items = editable.arr("items")
                ?: throw IllegalArgumentException("Missing editablePlaylists.items")
            val total = editable.int("totalCount")
            val playlists = ArrayList<SpotifyLibraryPlaylist>()
            val alreadyIn = LinkedHashSet<String>()
            for (element in items) {
                val row = element as? JsonObject ?: continue
                val curates = row.bool("curates") == true || row.bool("isCurated") == true
                val itemObj = row.obj("item") ?: row
                val data = unwrapPathfinder(itemObj)
                val uri = data.str("uri") ?: itemObj.str("_uri") ?: itemObj.str("uri") ?: continue
                val id = ROOTLIST_PLAYLIST.matchEntire(uri)?.groupValues?.get(1) ?: continue
                val name = data.str("name")?.trim()?.takeIf { it.isNotEmpty() } ?: FALLBACK_PLAYLIST_NAME
                val count = data.obj("content")?.int("totalCount")
                val imageSources = data.obj("images")?.arr("items")?.firstOrNull()
                    ?.let { (it as? JsonObject)?.arr("sources") }
                val coverUrl = extractPathfinderCover(imageSources)
                playlists += SpotifyLibraryPlaylist(id = id, name = name, itemCount = count, coverUrl = coverUrl)
                if (curates) alreadyIn += id
            }
            val paging = editable.obj("pagingInfo") ?: editable.obj("pageInfo")
            val pagingNext = paging?.int("nextOffset")
            val nextOffset = when {
                pagingNext != null && pagingNext > offset -> pagingNext
                total != null && offset + EDITABLE_PLAYLISTS_LIMIT < total -> offset + EDITABLE_PLAYLISTS_LIMIT
                total == null && items.size >= EDITABLE_PLAYLISTS_LIMIT -> offset + EDITABLE_PLAYLISTS_LIMIT
                else -> null
            }
            return EditablePlaylistsPage(
                playlists = playlists.distinctBy { it.id },
                alreadyInIds = alreadyIn,
                nextOffset = nextOffset
            )
        }

        private fun resolveSearchNextOffset(page: JsonObject, offset: Int, rawCount: Int): Int? {
            val candidate = offset + SEARCH_LIMIT
            if (candidate > LAST_SEARCH_OFFSET) return null
            val total = page.int("totalCount")
            val paging = page.obj("pagingInfo") ?: page.obj("pageInfo")
            val hasNextPage = paging?.bool("hasNextPage")
            val nextFromPaging = paging?.int("nextOffset")
            val hasMore = when {
                hasNextPage != null -> hasNextPage
                nextFromPaging != null -> nextFromPaging > offset
                total != null -> candidate < total
                else -> rawCount >= SEARCH_LIMIT
            }
            return candidate.takeIf { hasMore && (total == null || it < total) }
        }

        private fun unwrapPathfinder(obj: JsonObject): JsonObject {
            val data = obj.obj("data")
            if (data != null) {
                val typename = obj.str("__typename")
                if (typename?.endsWith("Wrapper") == true || "uri" !in obj) return data
            }
            return obj
        }

        internal fun parseProfileAttributes(root: JsonObject): SpotifyUserProfile? {
            val profile = root.obj("data")?.obj("me")?.obj("profile") ?: return null
            val username = profile.str("username")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val displayName = profile.str("name")?.trim()?.takeIf { it.isNotEmpty() } ?: username
            val avatarUrl = extractPathfinderCover(profile.obj("avatar")?.arr("sources"))
            return SpotifyUserProfile(username = username, displayName = displayName, avatarUrl = avatarUrl)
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
            val durationMs = track.obj("duration")?.int("totalMilliseconds")
            val explicit = track.obj("contentRating")?.str("label")?.equals("EXPLICIT", ignoreCase = true) == true ||
                track.bool("explicit") == true
            return SpotifyLibrarySong(
                id = id,
                name = name,
                artists = artists,
                playable = playable,
                coverUrl = coverUrl,
                durationMs = durationMs,
                explicit = explicit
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
