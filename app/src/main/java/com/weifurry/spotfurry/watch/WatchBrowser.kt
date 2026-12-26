package com.weifurry.spotfurry.watch

import android.content.Context
import android.net.Uri
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.NavigationDelegate.LoadRequest
import org.mozilla.geckoview.GeckoSession.PermissionDelegate
import org.mozilla.geckoview.GeckoSession.PermissionDelegate.ContentPermission
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.MediaSession
import org.mozilla.geckoview.WebExtension

internal class WatchBrowser(
    context: Context,
    private val scope: CoroutineScope,
    private val opening: () -> Unit,
    private val mediaActive: (Boolean) -> Unit,
    private val event: (JSONObject) -> Unit,
    private val failed: (String) -> Unit
) : WebExtension.MessageDelegate, WebExtension.PortDelegate, GeckoSession.NavigationDelegate,
    GeckoSession.ContentDelegate, PermissionDelegate {
    private val app = context.applicationContext
    private val runtime = engine(app)
    private val partition = UUID.randomUUID().toString()
    val tab = GeckoSession(GeckoSessionSettings.Builder().contextId(partition)
        .suspendMediaWhenInactive(false).build())
    private val page = WatchPage()
    private var url: String? = null
    private var addon: WebExtension? = null
    private var bridge: WebExtension.Port? = null
    private var pageReady = false
    private var closed = false
    private var activated = false

    fun open() {
        tab.navigationDelegate = this
        tab.contentDelegate = this
        tab.permissionDelegate = this
        tab.mediaSessionDelegate = object : MediaSession.Delegate {
            override fun onPlay(session: GeckoSession, mediaSession: MediaSession) = mediaActive(true)
            override fun onPause(session: GeckoSession, mediaSession: MediaSession) = mediaActive(false)
            override fun onStop(session: GeckoSession, mediaSession: MediaSession) = mediaActive(false)
            override fun onDeactivated(session: GeckoSession, mediaSession: MediaSession) = mediaActive(false)
        }
        runtime.webExtensionController.ensureBuiltIn("resource://android/assets/watch-bridge/", EXTENSION)
            .accept({ extension ->
                if (closed) return@accept
                if (extension == null || extension.id != EXTENSION) return@accept failed("extension")
                addon = extension
                scope.launch {
                    try {
                        tab.open(runtime)
                        tab.webExtensionController.setMessageDelegate(extension, this@WatchBrowser, NATIVE_APP)
                        page.serve(app) { address ->
                            if (!closed) {
                                url = address
                                opening()
                                if (closed) return@serve
                                tab.loadUri(address)
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        if (!closed) failed("page")
                    }
                }
            }, { if (!closed) failed("extension") })
    }

    override fun onLoadRequest(session: GeckoSession, request: LoadRequest): GeckoResult<AllowOrDeny> =
        if (!closed && bridge == null && request.isDirectNavigation && request.uri == url) GeckoResult.allow()
        else GeckoResult.deny()

    override fun onSubframeLoadRequest(session: GeckoSession, request: LoadRequest): GeckoResult<AllowOrDeny> =
        if (!closed && (request.uri == "about:blank" || isSdk(Uri.parse(request.uri)))) GeckoResult.allow()
        else GeckoResult.deny()

    override fun onContentPermissionRequest(session: GeckoSession, perm: ContentPermission): GeckoResult<Int> {
        val origin = Uri.parse(perm.uri)
        val trusted = isSdk(origin) || (origin.scheme == "http" && origin.host == "127.0.0.1" &&
            origin.encodedAuthority == url?.let { Uri.parse(it).encodedAuthority })
        val media = when (perm.permission) {
            PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS -> true
            PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE, PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE -> activated
            else -> false
        }
        val grant = !closed && session === tab && trusted && media
        return GeckoResult.fromValue(if (grant) ContentPermission.VALUE_ALLOW else ContentPermission.VALUE_DENY)
    }

    override fun onConnect(port: WebExtension.Port) {
        val sender = port.sender
        if (closed || bridge != null || sender.session !== tab || sender.webExtension.id != EXTENSION ||
            sender.environmentType != WebExtension.MessageSender.ENV_TYPE_CONTENT_SCRIPT ||
            !sender.isTopLevel || sender.url != url
        ) return port.disconnect()
        bridge = port
        port.setDelegate(this)
    }

    override fun onPortMessage(message: Any, port: WebExtension.Port) {
        if (closed || bridge !== port || message !is JSONObject) return
        when (message.optString("type")) {
            "hello" -> {
                if (!pageReady) send("hello")
                return
            }
            "linked" -> { pageReady = true; return }
            "cancel" -> return event(message)
        }
        if (!pageReady) return
        if (message.optString("type") == "activate") activated = true
        event(message)
    }

    fun loadingIssue() = if (!pageReady) WatchIssue("W-BRIDGE", "内置播放页未能连接手表控件，请重启应用后再试。")
        else WatchIssue("W-LOAD", "加载播放组件超时，请检查手表网络。")

    override fun onDisconnect(port: WebExtension.Port) {
        if (!closed && bridge === port) failed("disconnected")
    }

    override fun onCrash(session: GeckoSession) { if (!closed) failed("crash") }
    override fun onKill(session: GeckoSession) { if (!closed) failed("memory") }

    fun send(type: String, value: String? = null, position: Long? = null) {
        if (closed) return
        val port = bridge ?: return failed("disconnected")
        try {
            val payload = JSONObject().put("type", type)
            if (value != null) payload.put("value", value)
            if (position != null) payload.put("position", position)
            port.postMessage(payload)
        } catch (_: Exception) {
            failed("disconnected")
        }
    }

    fun close() {
        if (closed) return
        closed = true
        page.close()
        bridge?.let { port ->
            port.setDelegate(null)
            runCatching { port.postMessage(JSONObject().put("type", "close")) }
            runCatching { port.disconnect() }
        }
        bridge = null
        addon?.let { tab.webExtensionController.setMessageDelegate(it, null, NATIVE_APP) }
        tab.navigationDelegate = null
        tab.contentDelegate = null
        tab.permissionDelegate = null
        tab.mediaSessionDelegate = null
        if (tab.isOpen) tab.close()
        runtime.storageController.clearDataForSessionContext(partition)
    }

    private fun isSdk(uri: Uri) = uri.scheme == "https" && uri.host == "sdk.scdn.co" &&
        uri.port in setOf(-1, 443) && uri.userInfo == null

    private companion object {
        const val EXTENSION = "watch-player@spotfurry.local"
        const val NATIVE_APP = "spotfurry"
        private var instance: GeckoRuntime? = null

        fun engine(context: Context): GeckoRuntime = instance ?: GeckoRuntime.create(
            context,
            GeckoRuntimeSettings.Builder()
                .configFilePath("")
                .remoteDebuggingEnabled(false)
                .consoleOutput(false)
                .debugLogging(false)
                .loginAutofillEnabled(false)
                .webFontsEnabled(false)
                .lowMemoryDetection(true)
                .build()
        ).also { instance = it }
    }
}
