package com.weifurry.spotfurry.connect

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class ReceiverStatus {
    IDLE, CONNECTING, ONLINE, OTHER_ACTIVE, UNCONFIRMED, FAILED, DENIED, RATE_LIMITED
}

internal enum class ReceiverStage(val tag: String) {
    SESSION("S"), HELLO("H"), REGISTER("R"), PUBLISH("P"), LIVE("L")
}

internal enum class ReceiverIssue(val number: String, val label: String) {
    NO_SNAPSHOT("01", "未收到设备列表"),
    DATA("02", "设备数据格式异常"),
    OWNERSHIP("03", "活跃设备不明确"),
    PERMISSION("04", "未确认控制权限"),
    NOT_LISTED("05", "未找到本机设备"),
    INACTIVE("06", "本机未激活"),
    NO_ECHO("07", "未收到播放回显"),
    TRACK("08", "播放曲目未匹配"),
    INSTANCE("09", "播放实例未匹配"),
    CHANGED("10", "会话已变更"),
    ACCOUNT("11", "本机账号不可用"),
    REQUEST("12", "请求失败"),
    LINK("13", "连接中断"),
    INVALID_TARGET("14", "活跃设备标识异常"),
    CONFLICT("15", "设备状态冲突"),
    MISSING_TARGET("16", "活跃设备未列出"),
    FILTERED_TARGET("17", "活跃设备不可用"),
    UNKNOWN_TRACK("18", "曲目播放状态不明"),
    UNASSIGNED_PLAYING("19", "在播设备不明"),
    EARLY_ACTIVE("20", "本机已被标为活跃"),
    INVALID_PLAYER("21", "播放标记异常"),
    UNASSIGNED_BUFFERING("22", "缓冲设备不明"),
    ACTIVATION_BLOCKED("23", "播放切换受限"),
    FIRST_PUT("24", "首次播放上报被拒"),
    STATE_PUT("25", "播放更新被拒"),
    RECEIPT_PUT("26", "指令回执被拒"),
    TRACK_PUT("27", "切歌上报被拒"),
    CHANNEL("28", "推送连接异常")
}

/** Only fixed labels and bounded HTTP codes reach the settings screen; nothing is persisted. */
internal data class ReceiverReport(
    val status: ReceiverStatus, val issue: ReceiverIssue? = null,
    val stage: ReceiverStage = ReceiverStage.SESSION, val http: Int? = null,
    val ackOnly: Boolean = false, val pushed: Boolean = false, val hint: UploadHint? = null
) {
    val code: String? get() = issue?.let {
        buildString {
            append(stage.tag).append(it.number)
            if (http != null && http in 100..599) append('-').append(http)
            if (ackOnly) append('A')
            if (pushed) append('+')
            if (hint != null) append('-').append(hint.tag)
        }
    }
}

internal object ReceiverSettings {
    private const val KEY_ENABLED = "enabled"
    private const val KEY_DEVICE_ID = "device_id"
    private val optIn = MutableStateFlow(false)
    private val enabledFlow = optIn.asStateFlow()
    private var initialized = false

    // Only the opt-in and stable device ID persist. The service reports the live connection state.
    val status = MutableStateFlow(ReceiverReport(ReceiverStatus.IDLE))

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences("connect_receiver", Context.MODE_PRIVATE)

    @Synchronized
    fun enabled(context: Context): StateFlow<Boolean> {
        if (!initialized) {
            optIn.value = preferences(context).getBoolean(KEY_ENABLED, false)
            initialized = true
        }
        return enabledFlow
    }

    @Synchronized
    fun setEnabled(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        initialized = true
        optIn.value = enabled
    }

    @Synchronized
    fun deviceId(context: Context): String {
        val prefs = preferences(context)
        val existing = prefs.getString(KEY_DEVICE_ID, null)?.takeIf { ReceiverDevice.isValidId(it) }
        val id = existing ?: LocalReceiverIds.create().also {
            prefs.edit().putString(KEY_DEVICE_ID, it).apply()
        }
        LocalReceiverIds.register(id)
        return id
    }
}
