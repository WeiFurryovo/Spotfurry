package com.weifurry.spotfurry.diagnostics

import android.media.MediaDrm
import android.media.NotProvisionedException
import android.media.ResourceBusyException
import android.media.UnsupportedSchemeException
import android.os.Build
import java.io.Closeable
import java.util.UUID

internal enum class WidevineSessionStatus(val label: String, val detail: String) {
    READY("会话测试通过", "已打开并关闭本机会话，不代表 Spotify 已授权。"),
    UNSUPPORTED("不支持 Widevine", "系统未提供 Widevine 支持。"),
    AUDIO_UNSUPPORTED("Widevine 音频受限", "系统 Widevine 不支持 audio/mp4。"),
    NEEDS_PROVISIONING("设备尚未预配", "系统需要预配 Widevine，本次未联网。"),
    BUSY("资源忙", "系统 DRM 资源正被占用，请稍后重试。"),
    FAILED("测试失败", "无法完成本机会话测试，请稍后重试。")
}

internal data class WatchDrmReport(
    val widevineSupported: Boolean,
    val widevineMp4AudioSupported: Boolean,
    val securityLevel: String?,
    val vendor: String?,
    val version: String?,
    val abis: String,
    val error: String? = null,
    val audioQueryFailed: Boolean = false
) {
    fun summary(): String {
        val lines = mutableListOf<String>()
        if (widevineSupported) {
            val level = securityLevel?.takeIf { it.isNotBlank() } ?: "未知等级"
            val mp4 = when {
                audioQueryFailed -> "audio/mp4 未知"
                widevineMp4AudioSupported -> "支持 audio/mp4"
                else -> "不支持 audio/mp4"
            }
            lines += "Widevine：支持（$level · $mp4）"
            val meta = listOfNotNull(
                vendor?.takeIf { it.isNotBlank() },
                version?.takeIf { it.isNotBlank() }
            ).joinToString(" / ")
            if (meta.isNotBlank()) {
                lines += "CDM：$meta"
            }
        } else {
            lines += if (error == null) "未检测到系统 Widevine 支持" else "Widevine：未知"
        }
        if (!error.isNullOrBlank()) {
            lines += "探针备注：$error"
        }
        lines += "ABI · $abis"
        lines += "仅检测系统能力，不代表音乐服务已授权。"
        return lines.joinToString("\n")
    }
}

internal object WatchDrmProbe {
    private const val AUDIO_MP4 = "audio/mp4"

    fun inspect(): WatchDrmReport = inspect(
        AndroidWidevine,
        Build.SUPPORTED_ABIS?.joinToString(", ").orEmpty().ifBlank { "unknown" }
    )

    fun inspect(backend: WidevineBackend, abis: String): WatchDrmReport {
        val empty = WatchDrmReport(false, false, null, null, null, abis)
        val supported = try {
            backend.supports()
        } catch (_: Exception) {
            return empty.copy(error = "Widevine 查询失败")
        }
        if (!supported) return empty

        val audio = try {
            backend.supports(AUDIO_MP4)
        } catch (_: Exception) {
            null
        }
        val report = empty.copy(
            widevineSupported = true,
            widevineMp4AudioSupported = audio == true,
            audioQueryFailed = audio == null,
            error = if (audio == null) "音频能力查询失败" else null
        )
        return try {
            backend.create().use { drm ->
                report.copy(
                    securityLevel = drm.propertyOrNull("securityLevel"),
                    vendor = drm.propertyOrNull(MediaDrm.PROPERTY_VENDOR),
                    version = drm.propertyOrNull(MediaDrm.PROPERTY_VERSION)
                )
            }
        } catch (_: Exception) {
            report.copy(error = report.error ?: "读取 Widevine 信息失败")
        }
    }

    private fun WidevineDrm.propertyOrNull(name: String): String? = try {
        property(name)
    } catch (_: Exception) {
        null
    }

    // Only run on explicit request, off the UI thread.
    fun testSession(): WidevineSessionStatus = testSession(AndroidWidevine)

    fun testSession(backend: WidevineBackend): WidevineSessionStatus = try {
        when {
            !backend.supports() -> WidevineSessionStatus.UNSUPPORTED
            !backend.supports(AUDIO_MP4) -> WidevineSessionStatus.AUDIO_UNSUPPORTED
            else -> {
                backend.create().use { drm -> drm.closeSession(drm.openSession()) }
                WidevineSessionStatus.READY
            }
        }
    } catch (e: Exception) {
        sessionFailure(e.javaClass)
    }

    fun sessionFailure(type: Class<out Exception>): WidevineSessionStatus = when (type) {
        UnsupportedSchemeException::class.java -> WidevineSessionStatus.UNSUPPORTED
        NotProvisionedException::class.java -> WidevineSessionStatus.NEEDS_PROVISIONING
        ResourceBusyException::class.java -> WidevineSessionStatus.BUSY
        else -> WidevineSessionStatus.FAILED
    }
}

internal interface WidevineBackend {
    fun supports(mimeType: String? = null): Boolean
    fun create(): WidevineDrm
}

internal interface WidevineDrm : Closeable {
    fun property(name: String): String?
    fun openSession(): ByteArray
    fun closeSession(id: ByteArray)
}

/** Only the explicit provisioning action receives the additional certificate methods. */
internal interface ProvisionDevice : Closeable {
    fun checkSession(): WidevineSessionStatus
    fun request(): SystemProvisionRequest
    fun applyResponse(response: ByteArray)
}

internal interface AndroidWidevineDevice : WidevineDrm, ProvisionDevice

internal object AndroidWidevine : WidevineBackend {
    private val uuid = UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")

    override fun supports(mimeType: String?): Boolean = if (mimeType == null) {
        MediaDrm.isCryptoSchemeSupported(uuid)
    } else {
        MediaDrm.isCryptoSchemeSupported(uuid, mimeType)
    }

    override fun create(): AndroidWidevineDevice = object : AndroidWidevineDevice {
        private val drm = MediaDrm(uuid)

        override fun checkSession(): WidevineSessionStatus {
            val session = try {
                openSession()
            } catch (error: Exception) {
                return WatchDrmProbe.sessionFailure(error.javaClass)
            }
            closeSession(session)
            return WidevineSessionStatus.READY
        }

        override fun request(): SystemProvisionRequest {
            val request = drm.provisionRequest
            return SystemProvisionRequest(request.defaultUrl, request.data)
        }

        override fun applyResponse(response: ByteArray) = drm.provideProvisionResponse(response)

        override fun property(name: String): String? = drm.getPropertyString(name)
        override fun openSession(): ByteArray = drm.openSession()
        override fun closeSession(id: ByteArray) = drm.closeSession(id)

        override fun close() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                drm.close()
            } else {
                @Suppress("DEPRECATION")
                drm.release()
            }
        }
    }
}
