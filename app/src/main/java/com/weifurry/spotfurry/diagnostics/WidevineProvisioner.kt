package com.weifurry.spotfurry.diagnostics

import android.media.DeniedByServerException
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException

/** Short-lived platform data. Never put it in application state, logs, an Intent or a URL. */
internal class SystemProvisionRequest(val address: String, val data: ByteArray) {
    override fun toString() = "SystemProvisionRequest"
}

internal enum class ProvisionIssue(val message: String) {
    BUSY("已有预配任务在运行，请稍后重新测试会话。"),
    REQUEST("系统未能生成有效的预配请求。"),
    ADDRESS("系统没有提供可用的 HTTPS 预配地址。"),
    COOKIES("当前网络配置可能附带 Cookie，已取消请求。"),
    DNS("无法解析预配服务器地址，请检查网络。"),
    TIMEOUT("预配超时，请检查网络后重试。"),
    TLS("安全连接失败，请检查设备时间和网络。"),
    NETWORK("无法完成连接，请检查手表网络。"),
    REDIRECT("服务器要求跳转，未向新地址发送请求。"),
    HTTP("预配服务器未接受请求。"),
    RESPONSE("服务器响应为空、过大或不完整。"),
    DENIED("系统报告预配被服务器拒绝。"),
    APPLY("系统未能接受预配响应，请重新测试会话。"),
    VERIFY("已交回预配响应，但未能确认会话。请重新测试。"),
    SYSTEM("系统 DRM 操作失败，请稍后重新测试。")
}

internal class ProvisionFailure(val issue: ProvisionIssue, val code: Int? = null) : IOException()

/** No error text or provisioning material leaves the worker. Only READY unlocks the file test. */
internal sealed interface ProvisionOutcome {
    class Checked(val status: WidevineSessionStatus, val applied: Boolean) : ProvisionOutcome
    class Failed(val issue: ProvisionIssue, val code: Int? = null) : ProvisionOutcome
}

internal fun canProvision(status: WidevineSessionStatus?, busy: Boolean) =
    status == WidevineSessionStatus.NEEDS_PROVISIONING && !busy

/** Invoked on IO from a user gesture, never by the file player's license callback. */
internal class WidevineProvisioner(
    private val create: () -> ProvisionDevice = AndroidWidevine::create,
    private val recheck: () -> WidevineSessionStatus = WatchDrmProbe::testSession,
    private val transfer: ProvisionTransport = ProvisionTransport()
) {
    private val running = AtomicBoolean()

    fun run(checkActive: () -> Unit): ProvisionOutcome {
        if (!running.compareAndSet(false, true)) return ProvisionOutcome.Failed(ProvisionIssue.BUSY)
        var stage = ProvisionIssue.SYSTEM
        try {
            checkActive()
            create().use { drm ->
                val before = drm.checkSession()
                if (before != WidevineSessionStatus.NEEDS_PROVISIONING) {
                    return ProvisionOutcome.Checked(before, applied = false)
                }
                checkActive()
                stage = ProvisionIssue.REQUEST
                val request = drm.request()
                val response = try {
                    stage = ProvisionIssue.NETWORK
                    transfer.post(request, checkActive)
                } finally {
                    request.data.fill(0)
                }
                try {
                    checkActive()
                    stage = ProvisionIssue.APPLY
                    drm.applyResponse(response)
                    stage = ProvisionIssue.VERIFY
                } finally {
                    response.fill(0)
                }
            }
            // Release the original plugin instance before opening a fresh one. No retry loop.
            checkActive()
            return ProvisionOutcome.Checked(recheck(), applied = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ProvisionFailure) {
            return ProvisionOutcome.Failed(failure.issue, failure.code)
        } catch (failure: Exception) {
            val issue = when (failure) {
                is DeniedByServerException -> ProvisionIssue.DENIED
                is SocketTimeoutException -> ProvisionIssue.TIMEOUT
                is UnknownHostException -> ProvisionIssue.DNS
                is SSLException -> ProvisionIssue.TLS
                else -> stage
            }
            return ProvisionOutcome.Failed(issue)
        } finally {
            running.set(false)
        }
    }
}

// Shared across recreated activities. A second tap is never queued behind a network request.
internal val deviceProvisioner = WidevineProvisioner()
