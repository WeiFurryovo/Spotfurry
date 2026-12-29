@file:OptIn(com.google.android.horologist.annotations.ExperimentalHorologistApi::class)

package com.weifurry.spotfurry.presentation.components

import android.graphics.Bitmap
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Album
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import com.google.android.horologist.images.base.paintable.BitmapPaintable.Companion.asPaintable
import com.google.android.horologist.media.ui.material3.components.MediaArtwork
import com.weifurry.spotfurry.data.spotify.SpotifyCoverCache
import com.weifurry.spotfurry.data.spotify.downloadSpotifyCover
import com.weifurry.spotfurry.data.spotify.isSpotifyCoverUrl
import com.weifurry.spotfurry.data.spotify.isSpotifyTrackPage

private val covers = SpotifyCoverCache<Bitmap>({ it.allocationByteCount }, ::downloadSpotifyCover)

internal fun clearSpotifyCovers() = covers.clear()

/** The same bounded, anonymous cache serves the background and list artwork. */
@Composable
internal fun rememberSpotifyArtwork(coverUrl: String?): Bitmap? {
    val url = coverUrl?.takeIf(::isSpotifyCoverUrl) ?: return null
    val current by covers.generation.collectAsStateWithLifecycle()
    val generation = remember(url) { covers.generation.value }
    if (current != generation) return null
    var bitmap by remember(url) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(url, generation) { bitmap = covers.load(url, generation) }
    return bitmap
}

// A bounded sample of the decoded thumbnail; no network fetch or full-size copy.
internal fun artworkAccent(bitmap: Bitmap): Color {
    var best = 0
    var accent = Color(0xFFBBBBBB)
    for (y in 1..7) for (x in 1..7) {
        val pixel = bitmap.getPixel(bitmap.width * x / 8, bitmap.height * y / 8)
        val r = pixel shr 16 and 255
        val g = pixel shr 8 and 255
        val b = pixel and 255
        val score = (maxOf(r, g, b) - minOf(r, g, b)) * (r + g + b)
        if (pixel ushr 24 > 220 && score > best) {
            best = score
            accent = androidx.compose.ui.graphics.lerp(Color(pixel), Color.White, .51f)
        }
    }
    return accent
}

@Composable
internal fun SpotifyCover(coverUrl: String?, webUrl: String?, modifier: Modifier = Modifier) {
    val page = webUrl?.takeIf(::isSpotifyTrackPage)
    val url = coverUrl?.takeIf { page != null && isSpotifyCoverUrl(it) }
    val current by covers.generation.collectAsStateWithLifecycle()
    val generation = remember(url, page) { covers.generation.value }
    // Discard both remembered art and the click target when this account is cleared.
    if (current != generation) return
    val bitmap = rememberSpotifyArtwork(url)
    val context = LocalContext.current
    val handler = LocalUriHandler.current
    val link = if (page == null) Modifier else Modifier.clickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = null,
        role = Role.Button,
        onClickLabel = "在 Spotify 中打开"
    ) {
        if (generation == covers.generation.value) {
            try {
                handler.openUri(page)
            } catch (_: RuntimeException) {
                Toast.makeText(context, "无法在手表上打开 Spotify 链接", Toast.LENGTH_SHORT).show()
            }
        }
    }
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val compact = maxWidth < 156.dp
        Row(
            Modifier.then(link).heightIn(min = 48.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (url != null) {
                val image = bitmap
                val area = Modifier.size(if (compact) 56.dp else 76.dp)
                if (image != null) {
                    androidx.compose.runtime.key(image) { MediaArtwork(image.asPaintable(), "Spotify 专辑封面", area) }
                } else {
                    Icon(Icons.Filled.Album, "暂无封面", area.padding(12.dp), tint = Color.LightGray)
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (!compact) SpotifyAttribution(Modifier.padding(bottom = 12.dp))
                Text(
                    if (page != null && !compact) "打开 Spotify" else "Spotify",
                    color = Color.White,
                    fontSize = 12.sp,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
internal fun SpotifyAttribution(modifier: Modifier = Modifier) {
    val path = remember { PathParser().parsePathString(SPOTIFY_ICON).toPath() }
    Canvas(modifier.size(26.dp, 25.dp)) {
        scale(size.width / 236.05f, pivot = Offset.Zero) { drawPath(path, Color.White) }
    }
}


// Spotify's white attribution icon (Primary_Logo_White_RGB.svg), unchanged geometry.
// https://developer.spotify.com/images/guidelines/design/2024-spotify-logo-icon.zip
private const val SPOTIFY_ICON =
    "M 122.37 3.31 C 61.99 0.91 11.1 47.91 8.71 108.29 c -2.4 60.38 44.61 111.26 104.98 113.66 60.38 " +
    "2.4 111.26 -44.6 113.66 -104.98 C 229.74 56.59 182.74 5.7 122.37 3.31 Z m 46.18 160.28 c -1.36 " +
    "2.4 -4.01 3.6 -6.59 3.24 -0.79 -0.11 -1.58 -0.37 -2.32 -0.79 -14.46 -8.23 -30.22 -13.59 -46.84 " +
    "-15.93 -16.62 -2.34 -33.25 -1.53 -49.42 2.4 -3.51 0.85 -7.04 -1.3 -7.89 -4.81 -0.85 -3.51 1.3 " +
    "-7.04 4.81 -7.89 17.78 -4.32 36.06 -5.21 54.32 -2.64 18.26 2.57 35.58 8.46 51.49 17.51 3.13 " +
    "1.79 4.23 5.77 2.45 8.91 Z m 14.38 -28.72 c -2.23 4.12 -7.39 5.66 -11.51 3.43 -16.92 -9.15 " +
    "-35.24 -15.16 -54.45 -17.86 -19.21 -2.7 -38.47 -1.97 -57.26 2.16 -1.02 0.22 -2.03 0.26 -3.01 0.12 " +
    "-3.41 -0.48 -6.33 -3.02 -7.11 -6.59 -1.01 -4.58 1.89 -9.11 6.47 -10.12 20.77 -4.57 42.06 -5.38 " +
    "63.28 -2.4 21.21 2.98 41.46 9.62 60.16 19.74 4.13 2.23 5.66 7.38 3.43 11.51 Z m 15.94 -32.38 c " +
    "-2.1 4.04 -6.47 6.13 -10.73 5.53 -1.15 -0.16 -2.28 -0.52 -3.37 -1.08 -19.7 -10.25 -40.92 -17.02 " +
    "-63.07 -20.13 -22.15 -3.11 -44.42 -2.45 -66.18 1.97 -5.66 1.15 -11.17 -2.51 -12.32 -8.16 -1.15 " +
    "-5.66 2.51 -11.17 8.16 -12.32 24.1 -4.89 48.74 -5.62 73.25 -2.18 24.51 3.44 47.99 10.94 69.81 " +
    "22.29 5.12 2.66 7.11 8.97 4.45 14.09 Z"
