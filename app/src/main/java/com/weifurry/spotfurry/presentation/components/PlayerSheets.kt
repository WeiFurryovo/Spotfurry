package com.weifurry.spotfurry.presentation.components

import android.content.Context
import android.media.AudioManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Remove
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Dialog
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import com.weifurry.spotfurry.presentation.theme.SpotfurryColors as Colors
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

@Composable
internal fun PlayerMenu(
    visible: Boolean,
    title: String,
    onDismiss: () -> Unit,
    items: TransformingLazyColumnScope.(TransformationSpec) -> Unit
) {
    Dialog(visible, onDismiss) {
        val list = rememberTransformingLazyColumnState()
        val spec = rememberTransformationSpec()
        ScreenScaffold(scrollState = list, edgeButton = {
            EdgeButton(onClick = onDismiss, buttonSize = EdgeButtonSize.ExtraSmall) { Text("返回播放") }
        }) { padding ->
            TransformingLazyColumn(state = list, contentPadding = padding, modifier = Modifier.fillMaxSize()) {
                item(key = "heading") { ListHeader(Modifier.fillMaxWidth()) { Text(title) } }
                items(spec)
            }
        }
    }
}

@Composable
internal fun VolumePanel(
    visible: Boolean,
    title: String,
    percent: Int?,
    onDismiss: () -> Unit,
    onStep: (Int) -> Unit
) {
    Dialog(visible, onDismiss) {
        BoxWithConstraints(Modifier.fillMaxSize().background(Colors.OledBlack), contentAlignment = Alignment.Center) {
            val diameter = minOf(maxWidth, maxHeight, 260.dp)
            val ring = if (diameter >= 225.dp) 80.dp else 64.dp
            Column(Modifier.size(diameter), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.weight(1f).fillMaxWidth(.68f).padding(top = 12.dp), contentAlignment = Alignment.Center) {
                    Text(title, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Row(Modifier.fillMaxWidth().height(ring), verticalAlignment = Alignment.CenterVertically) {
                    PlayerKey(PlayerAction(Icons.Filled.Remove, "降低音量", percent != null && percent > 0) { onStep(-1) },
                        Modifier.weight(1f).fillMaxHeight(), 42f, 42f, 24f)
                    Box(Modifier.size(ring), contentAlignment = Alignment.Center) {
                        if (percent != null) ProgressRing(percent / 100f, Modifier.fillMaxSize())
                        Text(percent?.let { "$it%" } ?: "—", color = Colors.TextPrimary, maxLines = 1,
                            fontWeight = FontWeight.SemiBold, fontSize = if (ring > 64.dp) 20.sp else 16.sp)
                    }
                    PlayerKey(PlayerAction(Icons.Filled.Add, "提高音量", percent != null && percent < 100) { onStep(1) },
                        Modifier.weight(1f).fillMaxHeight(), 42f, 42f, 24f)
                }
                PlayerKey(PlayerAction(Icons.Filled.Check, "完成", click = onDismiss), Modifier.width(72.dp).weight(1f),
                    50f, 34f, 21f, main = true)
            }
        }
    }
}

/** Only the explicitly opened local control can change STREAM_MUSIC. */
@Composable
internal fun LocalVolumePanel(visible: Boolean, interactive: Boolean, onDismiss: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val manager = remember(context) { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val stream = AudioManager.STREAM_MUSIC
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var value by remember { mutableStateOf<Int?>(null) }
    fun read() {
        val max = manager.getStreamMaxVolume(stream)
        value = if (max <= 0 || manager.isVolumeFixed) null else
            (100f * manager.getStreamVolume(stream) / max).roundToInt().coerceIn(0, 100)
    }
    LaunchedEffect(visible, interactive, lifecycle) {
        if (visible && interactive) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                read()
                delay(750L)
            }
        }
    }
    VolumePanel(visible, if (value == null) "音量不可调" else "本机音量", value, onDismiss) { direction ->
        try {
            manager.adjustStreamVolume(stream, if (direction > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, 0)
            read()
        } catch (_: SecurityException) {
            onDismiss()
            android.widget.Toast.makeText(context, "系统限制了音量调整", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
}
