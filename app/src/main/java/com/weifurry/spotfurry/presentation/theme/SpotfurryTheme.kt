package com.weifurry.spotfurry.presentation.theme

import androidx.compose.runtime.Composable
import androidx.wear.compose.material3.MaterialTheme

@Composable
fun SpotfurryTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = spotfurryColorScheme,
        typography = Typography,
        content = content
    )
}
