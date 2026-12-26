package com.weifurry.spotfurry.data.spotify

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

internal class SpotifySessionException(
    val reason: String,
    val tokenIssue: SpotifyTokenIssue? = null
) : IllegalStateException(reason)

@Serializable
internal class SpotifyTokens(
    val accessToken: String,
    val expiresAtMillis: Long,
    val refreshToken: String? = null,
    val clientId: String? = null,
    val scopes: Set<String>? = null
) {
    fun renewable() = !refreshToken.isNullOrBlank() && !clientId.isNullOrBlank()

    fun checkScope(required: String) {
        if (required.isNotBlank() && scopes != null && required !in scopes) {
            throw SpotifySessionException("SCOPE")
        }
    }
}

internal interface SpotifySessionStore {
    // Stores backed by the same preferences share this object across Activity recreation.
    val state: SpotifySessionState
    fun load(): SpotifyTokens?
    fun save(tokens: SpotifyTokens)
    fun clear()
}

/** All fields are guarded by this object's monitor. Never hold it across a network call. */
internal class SpotifySessionState {
    var loaded = false
    var tokens: SpotifyTokens? = null
    var pendingSave = false
    var account = 0L
    val accountChanges = MutableStateFlow(0L)
    var loginAttempt = 0L
    var refreshing: CompletableDeferred<Unit>? = null
}

internal class SpotifySession(
    private val store: SpotifySessionStore,
    private val oauth: SpotifyOAuthClient = SpotifyOAuthClient(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val state = store.state
    val accountChanges = state.accountChanges.asStateFlow()

    fun hasSession(): Boolean = snapshot()?.let { it.renewable() || it.expiresAtMillis > nowMillis() } == true

    /** Changes on sign-in, sign-out or expiry. Never identifies a Spotify user. */
    fun accountGeneration(): Long = synchronized(state) { state.account }

    fun canRefresh(): Boolean = snapshot()?.renewable() == true

    // Treat unreadable storage as unknown, not as permission to overwrite it.
    fun canStartShortLogin(): Boolean = try {
        synchronized(state) { loadLocked()?.renewable() != true }
    } catch (_: SpotifySessionException) {
        false
    }

    fun grantedScopes(): Set<String>? = snapshot()?.scopes?.toSet()

    fun clear() = synchronized(state) {
        state.loginAttempt++
        replaceAccountLocked(null)
    }

    suspend fun acceptLegacy(
        accessToken: String,
        expiresIn: Int,
        scope: String?,
        protectRenewable: Boolean = false
    ): Result<Unit> = login(protectRenewable) {
        if (!accessToken.isToken() || expiresIn <= 0) throw SpotifySessionException("OAUTH")
        // The old pairing service used an empty string when Spotify omitted scope.
        SpotifyTokens(accessToken, nowMillis() + expiresIn * 1000L, scopes = scope?.takeIf { it.isNotBlank() }?.scopes())
    }

    suspend fun acceptCode(
        authorizationCode: String,
        clientId: String,
        redirectUri: String,
        verifier: String
    ): Result<Unit> = login {
        oauth.exchange(authorizationCode, clientId, redirectUri, verifier).tokens(clientId)
    }

    private suspend fun login(
        protectRenewable: Boolean = false,
        obtain: suspend () -> SpotifyTokens
    ): Result<Unit> = sessionResult {
        val attempt = synchronized(state) { ++state.loginAttempt }
        withContext(dispatcher) {
            val tokens = obtain()
            currentCoroutineContext().ensureActive()
            synchronized(state) {
                if (state.loginAttempt != attempt || (protectRenewable && loadLocked()?.renewable() == true)) {
                    throw SpotifySessionException("CHANGED")
                }
                replaceAccountLocked(tokens)
            }
        }
    }

    suspend fun <T> authorized(requiredScope: String, request: suspend (String) -> Result<T>): Result<T> =
        sessionResult {
            // Capture before any suspension, including the initial dispatch to IO.
            val account = synchronized(state) { state.account }
            val first = access(account, requiredScope, rejected = null)
            try {
                send(account, first, request)
            } catch (error: SpotifyApiException) {
                if (error.statusCode != 401) throw error
                val retry = access(account, requiredScope, rejected = first)
                try {
                    send(account, retry, request)
                } catch (again: SpotifyApiException) {
                    if (again.statusCode != 401) throw again
                    withContext(dispatcher) { expire(account, retry) }
                }
            }
        }

    private suspend fun <T> send(
        account: Long,
        tokens: SpotifyTokens,
        request: suspend (String) -> Result<T>
    ): T {
        currentCoroutineContext().ensureActive()
        synchronized(state) { checkAccountLocked(account) }
        val result = try {
            request(tokens.accessToken)
        } catch (e: Exception) {
            Result.failure<T>(e)
        }
        currentCoroutineContext().ensureActive()
        val causes = generateSequence(result.exceptionOrNull()) { it.cause }.take(32)
        causes.filterIsInstance<CancellationException>().firstOrNull()?.let { throw it }
        synchronized(state) { checkAccountLocked(account) }
        // Playback clients may wrap the typed HTTP error for presentation.
        causes.filterIsInstance<SpotifyApiException>().firstOrNull()?.let { throw it }
        return result.getOrThrow()
    }

    private suspend fun access(account: Long, scope: String, rejected: SpotifyTokens?): SpotifyTokens =
        withContext(dispatcher) {
            var leader = false
            val (old, pending) = synchronized(state) {
                checkAccountLocked(account)
                val current = loadLocked() ?: throw SpotifySessionException("LOGIN")
                if (state.pendingSave) persistRotationLocked(current)
                val remaining = current.expiresAtMillis - nowMillis()
                if (!current.renewable() && (remaining <= 0 || current === rejected)) expire(account, current)
                current.checkScope(scope)
                // Another request may have refreshed while this one's 401 was in flight.
                val needsRefresh = if (rejected != null) current === rejected || remaining <= 0
                    else current.renewable() && remaining <= 60_000L
                if (!needsRefresh && state.refreshing == null) return@withContext current
                val flight = state.refreshing ?: CompletableDeferred<Unit>().also {
                    state.refreshing = it
                    leader = true
                }
                current to flight
            }
            if (leader) {
                try {
                    refresh(account, old)
                    pending.complete(Unit)
                } catch (failure: Throwable) {
                    pending.completeExceptionally(failure)
                    throw failure
                } finally {
                    synchronized(state) {
                        if (state.refreshing === pending) state.refreshing = null
                    }
                }
            } else {
                try {
                    pending.await()
                } catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    throw SpotifySessionException("NETWORK")
                }
            }
            synchronized(state) {
                checkAccountLocked(account)
                val updated = state.tokens ?: throw SpotifySessionException("EXPIRED")
                updated.checkScope(scope)
                updated
            }
        }

    private suspend fun refresh(account: Long, old: SpotifyTokens) {
        val clientId = checkNotNull(old.clientId)
        val grant = try {
            oauth.refresh(clientId, checkNotNull(old.refreshToken))
        } catch (e: SpotifySessionException) {
            synchronized(state) { checkAccountLocked(account) }
            if (e.reason == "EXPIRED") expire(account, old)
            throw e
        }
        val updated = grant.tokens(clientId, old)
        // Persist a returned rotation before dispatching back to a possibly cancelled
        // caller. Logout and replacement always take precedence over the response.
        synchronized(state) {
            checkAccountLocked(account)
            state.tokens = updated
            state.pendingSave = true
            persistRotationLocked(updated)
        }
    }

    private fun persistRotationLocked(current: SpotifyTokens) {
        storage { store.save(current) }
        state.pendingSave = false
    }

    private fun SpotifyGrant.tokens(clientId: String, old: SpotifyTokens? = null) = SpotifyTokens(
        accessToken, nowMillis() + expiresIn * 1000L, refreshToken ?: old?.refreshToken,
        clientId, scope?.takeIf { it.isNotBlank() }?.scopes() ?: old?.scopes
    )

    private fun String.scopes() = split(Regex("\\s+")).filter(String::isNotEmpty).toSet()

    private fun expire(account: Long, rejected: SpotifyTokens): Nothing = synchronized(state) {
        checkAccountLocked(account)
        if (state.tokens !== rejected) throw SpotifySessionException("CHANGED")
        replaceAccountLocked(null)
        throw SpotifySessionException("EXPIRED")
    }

    private fun checkAccountLocked(account: Long) {
        if (state.account != account) throw SpotifySessionException("CHANGED")
    }

    private fun replaceAccountLocked(tokens: SpotifyTokens?) {
        storage { if (tokens == null) store.clear() else store.save(tokens) }
        state.loaded = true
        state.tokens = tokens
        state.pendingSave = false
        state.account++
        state.refreshing = null
        state.accountChanges.value = state.account
    }

    private fun loadLocked(): SpotifyTokens? {
        if (!state.loaded) {
            state.tokens = storage { store.load() }
            state.loaded = true
        }
        return state.tokens
    }

    // A failed Keystore read isn't a logout. Don't cache it as a missing session.
    private fun snapshot(): SpotifyTokens? = try {
        synchronized(state) { loadLocked() }
    } catch (_: SpotifySessionException) {
        null
    }

    private inline fun <T> storage(block: () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        throw SpotifySessionException("STORAGE")
    }

    private suspend fun <T> sessionResult(block: suspend () -> T): Result<T> = try {
        currentCoroutineContext().ensureActive()
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: SpotifySessionException) {
        Result.failure(e)
    } catch (e: SpotifyApiException) {
        Result.failure(e)
    } catch (_: Exception) {
        Result.failure(SpotifySessionException("NETWORK"))
    }
}
