package com.weifurry.spotfurry.spotifynative

import android.media.MediaDrm
import android.os.Build
import java.util.UUID

internal data class WatchDrmReport(
    val widevineSupported: Boolean,
    val widevineMp4AudioSupported: Boolean,
    val securityLevel: String?,
    val vendor: String?,
    val version: String?,
    val abis: String,
    val nativeCoreLoaded: Boolean,
    val error: String? = null
) {
    fun summary(): String {
        val lines = mutableListOf<String>()
        if (widevineSupported) {
            val level = securityLevel?.takeIf { it.isNotBlank() } ?: "未知等级"
            val mp4 = if (widevineMp4AudioSupported) "支持 audio/mp4" else "不支持 audio/mp4"
            lines += "Widevine：支持（$level · $mp4）"
            val meta = listOfNotNull(
                vendor?.takeIf { it.isNotBlank() },
                version?.takeIf { it.isNotBlank() }
            ).joinToString(" / ")
            if (meta.isNotBlank()) {
                lines += "CDM：$meta"
            }
        } else {
            lines += "Widevine：不支持（无系统 Widevine CDM）"
        }
        if (!error.isNullOrBlank()) {
            lines += "探针备注：$error"
        }
        lines += "ABI：$abis · 原生库：${if (nativeCoreLoaded) "已加载" else "未加载"}"
        return lines.joinToString("\n")
    }
}

internal object WatchDrmProbe {
    // Standard Widevine DRM scheme UUID: edef8ba9-79d6-4ace-a3c8-27dcd51d21ed
    private val WIDEVINE_UUID = UUID(-0x121074568629b532L, -0x5c37d8232ae2de13L)

    fun inspect(): WatchDrmReport {
        val abis = Build.SUPPORTED_ABIS?.joinToString(", ").orEmpty().ifBlank { "unknown" }
        val nativeLoaded = LibrespotBridge.isAvailable

        val supported =
            runCatching { MediaDrm.isCryptoSchemeSupported(WIDEVINE_UUID) }.getOrDefault(false)
        if (!supported) {
            return WatchDrmReport(
                widevineSupported = false,
                widevineMp4AudioSupported = false,
                securityLevel = null,
                vendor = null,
                version = null,
                abis = abis,
                nativeCoreLoaded = nativeLoaded
            )
        }

        val mp4Audio =
            runCatching { MediaDrm.isCryptoSchemeSupported(WIDEVINE_UUID, "audio/mp4") }
                .getOrDefault(false)

        var drm: MediaDrm? = null
        return try {
            drm = MediaDrm(WIDEVINE_UUID)
            val level = runCatching { drm.getPropertyString("securityLevel") }.getOrNull()
            val vendor = runCatching { drm.getPropertyString(MediaDrm.PROPERTY_VENDOR) }.getOrNull()
            val version = runCatching { drm.getPropertyString(MediaDrm.PROPERTY_VERSION) }.getOrNull()
            WatchDrmReport(
                widevineSupported = true,
                widevineMp4AudioSupported = mp4Audio,
                securityLevel = level,
                vendor = vendor,
                version = version,
                abis = abis,
                nativeCoreLoaded = nativeLoaded
            )
        } catch (e: Exception) {
            WatchDrmReport(
                widevineSupported = true,
                widevineMp4AudioSupported = mp4Audio,
                securityLevel = null,
                vendor = null,
                version = null,
                abis = abis,
                nativeCoreLoaded = nativeLoaded,
                error = "打开 Widevine 失败：${e.javaClass.simpleName}"
            )
        } finally {
            drm?.closeSafely()
        }
    }

    private fun MediaDrm.closeSafely() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                close()
            } else {
                @Suppress("DEPRECATION")
                release()
            }
        }
    }
}
