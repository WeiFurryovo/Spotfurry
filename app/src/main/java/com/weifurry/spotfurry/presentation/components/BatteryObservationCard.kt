package com.weifurry.spotfurry.presentation.components

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.material3.lazy.TransformationSpec
import com.weifurry.spotfurry.playback.BatteryReading
import com.weifurry.spotfurry.playback.describeBatteryChange

// Process only. Scrolling away or visiting the player must not erase an observation.
private object BatteryObservation {
    var start by mutableStateOf<BatteryReading?>(null)
    var result by mutableStateOf<String?>(null)
}

private fun Context.readBattery(): BatteryReading {
    val manager = getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
    val battery = runCatching { registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
    val plugged = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)?.takeIf { it >= 0 }?.let { it != 0 }
    fun read(property: Int) = runCatching { manager?.getIntProperty(property) }.getOrNull()
    return BatteryReading(SystemClock.elapsedRealtime(),
        read(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 },
        read(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)?.takeIf { it > 0 }, plugged)
}

@Composable
internal fun TransformingLazyColumnItemScope.BatteryObservationCard(spec: TransformationSpec) {
    val context = LocalContext.current.applicationContext
    val start = BatteryObservation.start
    Column {
        this@BatteryObservationCard.MenuTile(
            title = if (start == null) "开始耗电观察" else "结束耗电观察",
            subtitle = if (start == null) "整机电量 · 仅首尾采样" else "回到此处结束并查看结果",
            icon = Icons.Filled.BatteryFull,
            tone = if (start == null) TileTone.DEFAULT else TileTone.PRIMARY,
            onClick = {
                val reading = context.readBattery()
                val first = BatteryObservation.start
                if (first != null) {
                    BatteryObservation.result = describeBatteryChange(first, reading)
                    BatteryObservation.start = null
                } else if (reading.pluggedIn != false) {
                    BatteryObservation.result = "请离开充电座，确认电源状态后再试。"
                } else {
                    BatteryObservation.start = reading
                    BatteryObservation.result = "观察中。保持相同的亮度和连接条件，期间请勿充电。"
                }
            }, transformationSpec = spec
        )
        BatteryObservation.result?.let { InfoBanner(title = "整机耗电观察", body = it) }
    }
}
