package com.weifurry.spotfurry.spotifynative

internal interface LibrespotCallbacks {
    fun onSinkStart(sampleRate: Int, channels: Int): Boolean
    fun onSinkWrite(samples: ShortArray, length: Int): Int
    fun onSinkStop()
    fun onPlayerEvent(
        kind: String,
        trackUri: String,
        title: String,
        artist: String,
        positionMs: Long,
        durationMs: Long,
        detail: String
    )
}

internal object LibrespotBridge {
    private val loadResult: Result<Unit> =
        runCatching { System.loadLibrary("spotfurry_librespot") }

    val isAvailable: Boolean get() = loadResult.isSuccess
    val unavailableReason: String?
        get() = loadResult.exceptionOrNull()?.let { "未能加载本机音频内核（${it.javaClass.simpleName}）" }

    @JvmStatic
    external fun nativeInit(callbacks: LibrespotCallbacks, cacheDir: String)

    @JvmStatic
    external fun nativeConnectWithAccessToken(accessToken: String, deviceId: String): String

    @JvmStatic
    external fun nativeConnectWithCredentials(credentialsJson: String, deviceId: String): String

    @JvmStatic
    external fun nativeIsConnected(): Boolean

    @JvmStatic
    external fun nativeLoadTrack(trackUri: String, startPlaying: Boolean, positionMs: Int)

    @JvmStatic
    external fun nativePlay()

    @JvmStatic
    external fun nativePause()

    @JvmStatic
    external fun nativeStop()

    @JvmStatic
    external fun nativeSeek(positionMs: Int)

    @JvmStatic
    external fun nativeDisconnect()
}
