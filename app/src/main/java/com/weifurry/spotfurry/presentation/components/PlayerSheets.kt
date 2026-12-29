@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.components

import android.content.Context
import android.media.AudioManager
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
import com.google.android.horologist.audio.ui.VolumeUiState
import com.google.android.horologist.audio.ui.material3.VolumeWithAudioOutputAsLabel
import com.google.android.horologist.audio.ui.material3.components.AudioOutputUi
import com.google.android.horologist.media.ui.material3.components.display.MessageMediaDisplay
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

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
        if (percent == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                MessageMediaDisplay(message = title)
            }
        } else {
            VolumeWithAudioOutputAsLabel(
                volume = { VolumeUiState(current = percent.coerceIn(0, 100), max = 100) },
                audioOutputUi = AudioOutputUi("$percent%", Icons.AutoMirrored.Filled.VolumeUp, true, title),
                increaseVolume = { if (percent < 100) onStep(1) },
                decreaseVolume = { if (percent > 0) onStep(-1) }
            )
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
