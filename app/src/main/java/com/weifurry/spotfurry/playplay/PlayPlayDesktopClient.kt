package com.weifurry.spotfurry.playplay

import com.weifurry.spotfurry.data.auth.PairingHttpClient
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

@Serializable
internal data class DesktopPairingStartReply(
    val sessionId: String,
    val watchSecret: String,
    val code: String,
    val pairUrl: String,
    val expiresAt: Long,
    val pollAfterMs: Long = 2_000L,
    val pkce: Boolean = true
)

@Serializable
internal data class DesktopPairingStatusReply(
    val status: String,
    val expiresAt: Long? = null,
    val mode: String? = null,
    val clientId: String? = null,
    val redirectUri: String? = null,
    val authorizationCode: String? = null,
    val refreshToken: String? = null,
    val dpopPrivateKeyPem: String? = null,
    val error: String? = null
)

internal data class PlayPlayResolvedTrack(
    val trackId: String,
    val fileId: String,
    val audioKey: ByteArray,
    val cdnUrls: List<String>
) {
    init {
        require(cdnUrls.isNotEmpty()) { "cdnUrls must not be empty" }
    }

    val cdnUrl: String get() = cdnUrls.first()
}

internal open class PlayPlayException(message: String, cause: Throwable? = null) : IOException(message, cause)

internal class PlayPlayHttpException(
    val statusCode: Int,
    message: String
) : PlayPlayException(message)

internal class PlayPlayDesktopClient(
    private val store: PlayPlayDesktopStore,
    private val crypto: PlayPlayCryptoBridge = PlayPlayNative,
    private val pairingHttp: PairingHttpClient = PairingHttpClient(),
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val httpClient: OkHttpClient = sharedApiHttp
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val tokenMutex = Mutex()
    private val clientTokenMutex = Mutex()
    private val keyCache = ConcurrentHashMap<String, ByteArray>()

    @Volatile
    private var cachedClientToken: String? = null

    @Volatile
    private var clientTokenExpiresAtMs: Long = 0L

    private val deviceId: String by lazy {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        PlayPlayProto.toLowerHex(bytes)
    }

    internal fun cdnHttpClient(): OkHttpClient = sharedCdnHttp

    suspend fun startDesktopPairing(
        authBaseUrl: String,
        pkceChallenge: String
    ): Result<DesktopPairingStartReply> = runCatching {
        pairingHttp.requestJson(
            url = pairingHttp.endpoint(authBaseUrl, "/api/spotify/desktop/pairing/start"),
            method = "POST",
            pkceChallenge = pkceChallenge
        ) { decodeFromString<DesktopPairingStartReply>(it) }
    }

    suspend fun checkDesktopPairingStatus(
        authBaseUrl: String,
        sessionId: String,
        watchSecret: String
    ): Result<DesktopPairingStatusReply> = runCatching {
        val encoded = pairingHttp.urlEncode(sessionId)
        pairingHttp.requestJson(
            url = pairingHttp.endpoint(authBaseUrl, "/api/spotify/desktop/pairing/status?sessionId=$encoded"),
            method = "GET",
            bearerToken = watchSecret
        ) { decodeFromString<DesktopPairingStatusReply>(it) }
    }

    suspend fun completeDesktopPairing(
        reply: DesktopPairingStatusReply,
        codeVerifier: String,
        accountGeneration: Long
    ): Result<Unit> = runCatching {
        when (reply.mode) {
            "code" -> {
                val code = reply.authorizationCode?.takeIf { it.isNotBlank() }
                    ?: throw PlayPlayException("Desktop 配对缺少授权码")
                val clientId = reply.clientId?.takeIf { it.isNotBlank() }
                    ?: PlayPlayConstants.SPOTIFY_CLIENT_ID
                val redirectUri = reply.redirectUri?.takeIf { it.isNotBlank() }
                    ?: PlayPlayConstants.DESKTOP_REDIRECT_URI
                val pem = crypto.generateEs256Pem()
                val creds = exchangeCodeWithDpop(
                    code = code,
                    codeVerifier = codeVerifier,
                    clientId = clientId,
                    redirectUri = redirectUri,
                    dpopPem = pem,
                    accountGeneration = accountGeneration
                )
                store.saveCredentials(creds)
            }
            "credentials" -> {
                val refreshToken = reply.refreshToken?.takeIf { it.isNotBlank() }
                    ?: throw PlayPlayException("缺少 refresh_token")
                val pem = reply.dpopPrivateKeyPem?.takeIf { it.isNotBlank() }
                    ?: throw PlayPlayException("缺少 DPoP 私钥")
                val clientId = reply.clientId?.takeIf { it.isNotBlank() }
                    ?: PlayPlayConstants.SPOTIFY_CLIENT_ID
                val refreshed = refreshTokenWithDpop(
                    existing = PlayPlayDesktopCredentials(
                        clientId = clientId,
                        refreshToken = refreshToken,
                        dpopPrivateKeyPem = pem,
                        accountGeneration = accountGeneration
                    )
                )
                store.saveCredentials(refreshed)
            }
            else -> throw PlayPlayException("未知的 Desktop 配对结果类型")
        }
    }

    /**
     * Resolves a track for PlayPlay v5 playback:
     * 1. Ensures access token & client-token in parallel.
     * 2. Fetches `extended-metadata` (with 1-time 401 refresh retry) and selects `fileId` by [quality].
     * 3. Runs PlayPlay key exchange (+ pure-Rust key extraction) and `storage-resolve/v2`
     *    (keeping all HTTPS CDN mirrors for failover) in parallel, cutting an entire RTT.
     */
    suspend fun resolveTrack(
        trackId: String,
        quality: PlayPlayQuality = PlayPlayPreferences.currentQuality()
    ): PlayPlayResolvedTrack = withContext(Dispatchers.IO) {
        if (!store.isEnabled()) throw PlayPlayException("PlayPlay v5 开关未开启")
        if (!crypto.isAvailable) throw PlayPlayException("PlayPlay 原生库未加载")

        val (initialAccess, clientToken) = coroutineScope {
            val accessDeferred = async { ensureAccessToken() }
            val clientDeferred = async { ensureClientToken() }
            accessDeferred.await() to clientDeferred.await()
        }

        val (fileId, activeAccess) = withAuthRetry(initialAccess) { token ->
            val metaReq = PlayPlayProto.encodeExtendedMetadataRequest(trackId)
            val metaResp = httpPostBytes(
                url = "${PlayPlayConstants.SPCLIENT_BASE_URL}/extended-metadata/v0/extended-metadata",
                body = metaReq,
                contentType = PROTO_MIME,
                headers = mapOf(
                    "Authorization" to "Bearer $token",
                    "client-token" to clientToken,
                    "Accept" to PROTO_MIME,
                    "User-Agent" to PlayPlayConstants.DESKTOP_USER_AGENT
                )
            )
            PlayPlayProto.extractOggFileIdFromMetadata(metaResp, quality.formatOrder)
        }

        val (audioKey, cdnUrls) = coroutineScope {
            val keyDeferred = async {
                keyCache[fileId] ?: withAuthRetry(activeAccess) { token ->
                    val timestamp = nowMs() / 1000L
                    val ppReq = PlayPlayProto.encodePlayPlayRequest(
                        version = PlayPlayConstants.PLAYPLAY_VERSION,
                        token = PlayPlayConstants.PLAYPLAY_TOKEN,
                        timestampSeconds = timestamp
                    )
                    val ppResp = httpPostBytes(
                        url = "${PlayPlayConstants.SPCLIENT_BASE_URL}/playplay/v1/key/$fileId",
                        body = ppReq,
                        contentType = PROTO_MIME,
                        headers = mapOf(
                            "Authorization" to "Bearer $token",
                            "client-token" to clientToken,
                            "Accept" to PROTO_MIME,
                            "User-Agent" to PlayPlayConstants.PLAYPLAY_KEY_USER_AGENT
                        )
                    )
                    val obfKey = PlayPlayProto.parsePlayPlayResponse(ppResp)
                    crypto.extractAudioKey(obfKey).also { extracted ->
                        if (keyCache.size > 128) keyCache.clear()
                        keyCache[fileId] = extracted
                    }
                }.first
            }
            val cdnDeferred = async {
                withAuthRetry(activeAccess) { token ->
                    resolveStorageCdnUrls(fileId, token, clientToken)
                }.first
            }
            keyDeferred.await() to cdnDeferred.await()
        }

        PlayPlayResolvedTrack(
            trackId = trackId,
            fileId = fileId,
            audioKey = audioKey,
            cdnUrls = cdnUrls
        )
    }

    private suspend fun <T> withAuthRetry(
        initialAccessToken: String,
        block: suspend (accessToken: String) -> T
    ): Pair<T, String> {
        return try {
            block(initialAccessToken) to initialAccessToken
        } catch (e: PlayPlayHttpException) {
            if (e.statusCode != 401) throw e
            val refreshed = ensureAccessToken(forceRefresh = true)
            block(refreshed) to refreshed
        }
    }

    internal suspend fun ensureAccessToken(forceRefresh: Boolean = false): String = tokenMutex.withLock {
        val snapshot = store.loadSnapshot()
            ?: throw PlayPlayException("尚未完成 Desktop PlayPlay 授权")
        val current = snapshot.credentials
        if (!forceRefresh && current.hasValidAccessToken(nowMs())) {
            return@withLock current.accessToken
        }
        val refreshed = refreshTokenWithDpop(current)
        if (!store.rotateCredentials(snapshot, refreshed)) {
            throw PlayPlayException("Desktop PlayPlay 授权状态已变更，已丢弃本次续期结果")
        }
        refreshed.accessToken
    }

    internal suspend fun ensureClientToken(forceRefresh: Boolean = false): String = clientTokenMutex.withLock {
        val existing = cachedClientToken
        if (!forceRefresh && existing != null && clientTokenExpiresAtMs - 60_000L > nowMs()) {
            return@withLock existing
        }
        val payload = PlayPlayProto.encodeClientTokenRequest(
            clientVersion = PlayPlayConstants.DESKTOP_VERSION,
            clientId = PlayPlayConstants.SPOTIFY_CLIENT_ID,
            deviceId = deviceId
        )
        val responseBytes = httpPostBytes(
            url = PlayPlayConstants.CLIENT_TOKEN_ENDPOINT,
            body = payload,
            contentType = PROTO_MIME,
            headers = mapOf(
                "Accept" to "application/json",
                "User-Agent" to PlayPlayConstants.DESKTOP_USER_AGENT
            )
        )
        val obj = json.parseToJsonElement(responseBytes.decodeToString()) as? JsonObject
            ?: throw PlayPlayException("client-token 响应格式错误")
        val granted = obj["granted_token"] as? JsonObject
            ?: throw PlayPlayException("client-token 缺少 granted_token")
        val token = (granted["token"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: throw PlayPlayException("client-token 缺少 token")
        val expiresSec = (granted["expires_after_seconds"] as? JsonPrimitive)?.longOrNull ?: 3600L
        cachedClientToken = token
        clientTokenExpiresAtMs = nowMs() + expiresSec.coerceAtLeast(60L) * 1000L
        token
    }

    internal fun canUseForLibrary(): Boolean {
        if (!store.isEnabled()) return false
        val creds = runCatching { store.loadCredentials() }.getOrNull() ?: return false
        return creds.refreshToken.isNotBlank() && creds.dpopPrivateKeyPem.isNotBlank()
    }

    internal fun clearCredentialsIfInvalid(message: String? = null) {
        if (message != null && (message.contains("invalid_grant", ignoreCase = true) || message.contains("HTTP 400"))) {
            runCatching { store.clearCredentials() }
        }
    }

    private suspend fun resolveStorageCdnUrls(
        fileId: String,
        accessToken: String,
        clientToken: String
    ): List<String> {
        val url = "${PlayPlayConstants.SPCLIENT_BASE_URL}/storage-resolve/v2/files/audio/interactive/11/$fileId" +
            "?version=10000000&product=9&platform=39&alt=json"
        val body = httpGetBytes(
            url = url,
            headers = mapOf(
                "Authorization" to "Bearer $accessToken",
                "client-token" to clientToken,
                "Accept" to "application/json",
                "User-Agent" to PlayPlayConstants.DESKTOP_USER_AGENT
            )
        )
        return parseStorageCdnUrls(body.decodeToString())
    }

    private suspend fun exchangeCodeWithDpop(
        code: String,
        codeVerifier: String,
        clientId: String,
        redirectUri: String,
        dpopPem: String,
        accountGeneration: Long
    ): PlayPlayDesktopCredentials {
        val form = mapOf(
            "grant_type" to "authorization_code",
            "code" to code,
            "redirect_uri" to redirectUri,
            "client_id" to clientId,
            "code_verifier" to codeVerifier
        )
        val tokenJson = postTokenWithDpopNonce(form, dpopPem)
        val accessToken = (tokenJson["access_token"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: throw PlayPlayException("Desktop 换码缺少 access_token")
        val refreshToken = (tokenJson["refresh_token"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: throw PlayPlayException("Desktop 换码缺少 refresh_token")
        val expiresIn = (tokenJson["expires_in"] as? JsonPrimitive)?.longOrNull ?: 3600L
        return PlayPlayDesktopCredentials(
            clientId = clientId,
            refreshToken = refreshToken,
            dpopPrivateKeyPem = dpopPem,
            accessToken = accessToken,
            expiresAtMillis = nowMs() + expiresIn.coerceAtLeast(60L) * 1000L,
            accountGeneration = accountGeneration
        )
    }

    private suspend fun refreshTokenWithDpop(
        existing: PlayPlayDesktopCredentials
    ): PlayPlayDesktopCredentials {
        val form = mapOf(
            "grant_type" to "refresh_token",
            "refresh_token" to existing.refreshToken,
            "client_id" to existing.clientId
        )
        val tokenJson = postTokenWithDpopNonce(form, existing.dpopPrivateKeyPem)
        val accessToken = (tokenJson["access_token"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: throw PlayPlayException("Desktop 刷新缺少 access_token")
        val newRefresh = (tokenJson["refresh_token"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotBlank() } ?: existing.refreshToken
        val expiresIn = (tokenJson["expires_in"] as? JsonPrimitive)?.longOrNull ?: 3600L
        return existing.copy(
            refreshToken = newRefresh,
            accessToken = accessToken,
            expiresAtMillis = nowMs() + expiresIn.coerceAtLeast(60L) * 1000L
        )
    }

    private suspend fun postTokenWithDpopNonce(
        form: Map<String, String>,
        dpopPem: String
    ): JsonObject = withContext(Dispatchers.IO) {
        val encodedBody = form.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, StandardCharsets.UTF_8.name())}=${URLEncoder.encode(v, StandardCharsets.UTF_8.name())}"
        }.toByteArray(StandardCharsets.UTF_8)

        var nonce: String? = null
        for (attempt in 0..1) {
            val dpopJwt = crypto.makeDpopJwt(dpopPem, "POST", PlayPlayConstants.TOKEN_ENDPOINT, nonce)
            val req = Request.Builder()
                .url(PlayPlayConstants.TOKEN_ENDPOINT)
                .post(encodedBody.toRequestBody(FORM_MEDIA_TYPE))
                .header("Accept", "application/json")
                .header("DPoP", dpopJwt)
                .header("User-Agent", PlayPlayConstants.DESKTOP_USER_AGENT)
                .build()
            try {
                httpClient.newCall(req).execute().use { resp ->
                    val code = resp.code
                    val nextNonce = resp.header("dpop-nonce") ?: resp.header("DPoP-Nonce")
                    val bytes = readLimited(resp, if (code in 200..299) MAX_API_BYTES else 8 * 1024)
                    if (code in 200..299) {
                        val body = bytes.decodeToString()
                        return@withContext (json.parseToJsonElement(body) as? JsonObject)
                            ?: throw PlayPlayException("Token 响应不是 JSON 对象")
                    }
                    if (attempt == 0 && !nextNonce.isNullOrBlank()) {
                        nonce = nextNonce.trim()
                        continue
                    }
                    throw PlayPlayHttpException(code, "Desktop 令牌请求失败 (HTTP $code): ${bytes.decodeToString().take(180)}")
                }
            } catch (e: CancellationException) {
                throw e
            }
        }
        throw PlayPlayException("Desktop 令牌请求重试失败")
    }

    private suspend fun httpPostBytes(
        url: String,
        body: ByteArray,
        contentType: String,
        headers: Map<String, String>
    ): ByteArray = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url(url)
            .post(body.toRequestBody(contentType.toMediaType()))
        for ((k, v) in headers) builder.header(k, v)
        httpClient.newCall(builder.build()).execute().use { resp ->
            val code = resp.code
            if (code !in 200..299) {
                throw PlayPlayHttpException(code, "HTTP $code from ${runCatching { URI(url).path }.getOrDefault("")}")
            }
            readLimited(resp, MAX_API_BYTES)
        }
    }

    private suspend fun httpGetBytes(
        url: String,
        headers: Map<String, String>
    ): ByteArray = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(url).get()
        for ((k, v) in headers) builder.header(k, v)
        httpClient.newCall(builder.build()).execute().use { resp ->
            val code = resp.code
            if (code !in 200..299) {
                throw PlayPlayHttpException(code, "HTTP $code from ${runCatching { URI(url).path }.getOrDefault("")}")
            }
            readLimited(resp, MAX_API_BYTES)
        }
    }

    private fun readLimited(resp: okhttp3.Response, maxBytes: Int): ByteArray {
        val body = resp.body ?: return ByteArray(0)
        val source = body.source()
        if (source.request(maxBytes.toLong() + 1L)) {
            throw PlayPlayException("响应体积超限")
        }
        return source.readByteArray()
    }

    internal companion object {
        private const val PROTO_MIME = "application/x-protobuf"
        private val FORM_MEDIA_TYPE = "application/x-www-form-urlencoded".toMediaType()
        private const val HTTP_TIMEOUT_SEC = 15L
        private const val CDN_READ_TIMEOUT_SEC = 20L
        private const val MAX_API_BYTES = 1024 * 1024 // 1 MiB
        private val parserJson = Json { ignoreUnknownKeys = true }

        private val sharedApiHttp: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(HTTP_TIMEOUT_SEC, TimeUnit.SECONDS)
                .readTimeout(HTTP_TIMEOUT_SEC, TimeUnit.SECONDS)
                .writeTimeout(HTTP_TIMEOUT_SEC, TimeUnit.SECONDS)
                .build()
        }

        private val sharedCdnHttp: OkHttpClient by lazy {
            sharedApiHttp.newBuilder()
                .followRedirects(true)
                .followSslRedirects(true)
                .readTimeout(CDN_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
                .build()
        }

        internal fun parseStorageCdnUrls(bodyText: String): List<String> {
            val obj = parserJson.parseToJsonElement(bodyText) as? JsonObject
                ?: throw PlayPlayException("storage-resolve 响应格式错误")
            val urls = obj["cdnurl"] as? JsonArray
                ?: throw PlayPlayException("storage-resolve 缺少 cdnurl")
            val out = LinkedHashSet<String>()
            for (item in urls) {
                val candidate = (item as? JsonPrimitive)?.contentOrNull?.trim()
                if (!candidate.isNullOrBlank() && candidate.startsWith("https://")) {
                    out += candidate
                }
            }
            if (out.isEmpty()) throw PlayPlayException("storage-resolve 未返回可用 HTTPS 地址")
            return out.toList()
        }
    }
}
