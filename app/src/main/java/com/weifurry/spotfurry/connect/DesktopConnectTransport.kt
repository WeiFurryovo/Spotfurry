package com.weifurry.spotfurry.connect

import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.data.spotify.PlaybackCooldown
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.playplay.PlayPlayConstants
import com.weifurry.spotfurry.playplay.PlayPlayDesktopClient
import com.weifurry.spotfurry.playplay.PlayPlayStateBus
import com.weifurry.spotfurry.playplay.libraryRevision
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink

/** Only the active local session can open a Dealer connection. Neither Web OAuth nor the
 * pairing service is a fallback. No interceptors, redirects, disk cache, or wire diagnostics. */
internal class DesktopConnectTransport(private val desktop: PlayPlayDesktopClient) : ConnectTransport {
    override suspend fun open(owner: LibraryBinding, refresh: Boolean, current: () -> Boolean): ConnectLink {
        fun sameAccount() = owner.origin == LibraryOrigin.LOCAL &&
            PlayPlayStateBus.flow.value.libraryRevision == owner.generation
        fun checkCurrent() {
            if (!current() || !sameAccount()) throw SpotifySessionException("CHANGED")
            cooldown.checkAllowed()
        }
        checkCurrent()
        val auth = withContext(Dispatchers.IO) {
            if (!desktop.canUseForLibrary()) throw SpotifySessionException("LOCAL_UNAVAILABLE")
            try {
                if (!sameAccount()) throw SpotifySessionException("CHANGED")
                val access = desktop.ensureAccessToken(refresh)
                currentCoroutineContext().ensureActive()
                if (!sameAccount()) throw SpotifySessionException("CHANGED")
                val client = desktop.ensureClientToken(refresh)
                if (access.isBlank() || client.isBlank()) throw SpotifySessionException("LOCAL_UNAVAILABLE")
                http // Initialize the TLS client off the UI thread on the first explicit connection.
                SessionHeaders(access, client)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SpotifySessionException) {
                throw e
            } catch (_: Exception) {
                // Never propagate transport exceptions containing a request URL or token details.
                throw if (refresh) SpotifySessionException("LOCAL_UNAVAILABLE") else IOException()
            }
        }
        checkCurrent()
        return DealerSocket(auth, ::sameAccount)
    }
}

private val cooldown = PlaybackCooldown()
private val http by lazy {
    OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS).callTimeout(12, TimeUnit.SECONDS).build()
}

private class SessionHeaders(val access: String, val client: String)

// Also block automatic follow-ups for a 503 with Retry-After: 0. A skip must never run twice.
private class OneShotBody(private val bytes: ByteArray, private val mime: String) : RequestBody() {
    override fun isOneShot() = true
    override fun contentType() = mime.toMediaType()
    override fun contentLength() = bytes.size.toLong()
    override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
}

private const val PROTO_MIME = "application/x-protobuf"
internal val ConnectRequest.accept: String get() = if (playerBytes == null) "application/json" else PROTO_MIME

internal fun ConnectRequest.wireBody(): RequestBody? = when {
    playerBytes != null -> OneShotBody(playerBytes, accept)
    body != null -> OneShotBody(body.encodeToByteArray(), accept)
    else -> null
}

private fun Response.rejected(): SpotifyApiException {
    if (code == 429) cooldown.onRateLimited(header("Retry-After"))
    return SpotifyApiException(code)
}

// null acknowledges the PUT, never an empty list of devices. Only a receiver can wait
// for a push instead of a 200 body. Nonempty malformed data must still fail closed.
internal fun readRegistration(
    response: Response, allowEmpty: Boolean = false, activeUpdate: Boolean = false
): ConnectCluster? {
    if (!response.isSuccessful) throw response.rejected()
    if (response.code == 204) return null
    val body = response.body ?: throw IOException()
    val source = body.source()
    val mime = (response.header("Content-Type") ?: body.contentType()?.toString())
        ?.substringBefore(';')?.trim()?.lowercase()
    val binary = mime == PROTO_MIME || mime == "application/protobuf" || mime == "application/octet-stream"
    if (source.request(if (binary) 262_145L else 1_048_577L)) throw SpotifySessionException("DATA")
    val bytes = source.readByteArray()
    if (allowEmpty && bytes.isEmpty()) return null
    if (activeUpdate && allowEmpty && binary) return receiverCluster(bytes)
    return try {
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        if (allowEmpty && text.all { it == ' ' || it == '\t' || it == '\n' || it == '\r' }) return null
        ConnectCluster.parse(requireNotNull(DealerFrame.parseObject(text)))
    } catch (_: java.nio.charset.CharacterCodingException) {
        throw SpotifySessionException("DATA")
    } catch (_: IllegalArgumentException) {
        throw SpotifySessionException("DATA")
    }
}

private class DealerSocket(private val auth: SessionHeaders, private val sameAccount: () -> Boolean) : ConnectLink {
    override val events = Channel<ConnectEvent>(8)
    private val alive = AtomicBoolean(true)
    private val pending = AtomicReference<Call?>(null)
    @Volatile private var commandSession: Long? = null
    @Volatile override var deviceHttpStatus: Int? = null
        private set

    override fun connected() = alive.get() && sameAccount()
    override fun acceptCommandsFor(session: Long?) { commandSession = session }
    override fun reply(request: ReceiverRequest, success: Boolean) =
        alive.get() && sameAccount() && socket.send(request.reply(success))

    private fun fail(error: Exception = IOException()) {
        if (alive.getAndSet(false)) events.close(error)
    }

    private val listener = object : WebSocketListener() {
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            fail(response?.takeUnless { it.code == 101 }?.rejected() ?: IOException())
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = fail()
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = fail()
        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!alive.get()) return
            val session = commandSession
            val receivedAt = connectClockMs()
            val event = when (val frame = DealerFrame.decode(text)) {
                is DealerFrame.Request -> ConnectEvent.Command(frame.request, session, receivedAt)
                null -> return // Other account notifications are not player state.
                DealerFrame.Ping -> ConnectEvent.Ping
                DealerFrame.Pong -> ConnectEvent.Pong
                is DealerFrame.Hello -> ConnectEvent.Hello(frame.connectionId)
                is DealerFrame.Cluster -> try {
                    ConnectEvent.Update(ConnectCluster.parse(frame.payload))
                } catch (_: IllegalArgumentException) {
                    return fail(SpotifySessionException("DATA"))
                }
            }
            // Never drop a target change while keeping controls enabled on a stale device.
            if (events.trySend(event).isFailure) fail()
        }
    }

    // OkHttp represents a secure WebSocket upgrade as an HTTPS URL. Only the fixed Dealer
    // origin receives this short-lived session parameter. Never stringify the request.
    private val socket = http.newWebSocket(Request.Builder()
        .url("https://dealer.spotify.com/".toHttpUrl().newBuilder().addQueryParameter("access_token", auth.access).build())
        .header("User-Agent", PlayPlayConstants.DESKTOP_USER_AGENT).build(), listener)

    override fun pulse(reply: Boolean) = alive.get() && sameAccount() &&
        socket.send(if (reply) """{"type":"pong"}""" else """{"type":"ping"}""")

    private fun call(id: String, request: ConnectRequest): Call {
        cooldown.checkAllowed()
        val url = "https://spclient.wg.spotify.com/".toHttpUrl().newBuilder().encodedPath(request.path).build()
        return http.newCall(Request.Builder().url(url)
            .header("Authorization", "Bearer ${auth.access}").header("client-token", auth.client)
            .header("User-Agent", PlayPlayConstants.DESKTOP_USER_AGENT)
            .header("app-platform", PlayPlayConstants.DESKTOP_PLATFORM)
            .header("spotify-app-version", PlayPlayConstants.DESKTOP_VERSION)
            .header("X-Spotify-Connection-Id", id).header("Accept", request.accept)
            .method(request.method, request.wireBody()).build())
    }

    override suspend fun exchange(id: String, request: ConnectRequest, current: () -> Boolean): ConnectCluster? {
        val register = request.method == "PUT" && request.path.startsWith("/connect-state/v1/devices/")
        val receiver = register && !request.path.substringAfterLast('/').startsWith("hobs_")
        if (register) deviceHttpStatus = null
        val call = call(id, request)
        if (!pending.compareAndSet(null, call)) throw SpotifySessionException("CHANGED")
        try {
            return suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                if (!alive.get() || !sameAccount() || !current()) {
                    continuation.resumeWithException(SpotifySessionException("CHANGED"))
                    return@suspendCancellableCoroutine
                }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(IOException())
                    override fun onResponse(call: Call, response: Response) {
                        val result = try {
                            response.use {
                                if (register) deviceHttpStatus = it.code
                                if (it.code == 400 && request.playerBytes != null) throw it.uploadRejection()
                                if (!it.isSuccessful) throw it.rejected()
                                Result.success(if (register) readRegistration(
                                    it, allowEmpty = receiver, activeUpdate = request.playerBytes != null
                                ) else null)
                            }
                        } catch (e: UploadRejected) {
                            Result.failure(e)
                        } catch (e: SpotifyApiException) {
                            if (!register && (e.statusCode == 401 || e.statusCode == 429)) fail(e)
                            Result.failure(e)
                        } catch (e: SpotifySessionException) {
                            Result.failure(e)
                        } catch (_: Exception) {
                            Result.failure(IOException())
                        }
                        continuation.resumeWith(result)
                    }
                })
            }
        } finally {
            pending.compareAndSet(call, null)
        }
    }

    override fun close(id: String?, observer: String) {
        alive.set(false)
        events.cancel()
        pending.getAndSet(null)?.cancel()
        // Never fetch new credentials for cleanup. Each registration has a unique ID, so
        // delayed cleanup cannot remove a replacement session. No heartbeat survives this call.
        if (id != null && sameAccount()) {
            runCatching {
                val cleanup = if (observer.startsWith("hobs_")) ConnectRequests.unregister(observer)
                    else ReceiverDevice.unregister(observer)
                call(id, cleanup).enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) = Unit
                    override fun onResponse(call: Call, response: Response) {
                        response.use { if (it.code == 429) it.rejected() }
                    }
                })
            }
        }
        socket.cancel()
    }
}
