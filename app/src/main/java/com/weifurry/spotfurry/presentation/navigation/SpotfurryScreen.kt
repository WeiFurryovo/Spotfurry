package com.weifurry.spotfurry.presentation.navigation

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable
internal sealed interface SpotfurryScreen : NavKey

@Serializable
internal data object NowPlayingScreen : SpotfurryScreen

@Serializable
internal data object LibraryScreen : SpotfurryScreen

@Serializable
internal data object SettingsScreen : SpotfurryScreen

@Serializable
internal data object QueueScreen : SpotfurryScreen

@Serializable
internal data object AppleMusicScreen : SpotfurryScreen

@Serializable
internal data object AppleMusicPairingScreen : SpotfurryScreen

@Serializable
internal data object SpotifyAccountScreen : SpotfurryScreen

@Serializable
internal data object SpotifyLibraryScreen : SpotfurryScreen

@Serializable
internal data object LocalAudioScreen : SpotfurryScreen

@Serializable
internal data object LocalDocumentScreen : SpotfurryScreen

// Restore the picker only. URLs and playback consent belong to the current composition.
@Serializable
internal data object OnlineAudioScreen : SpotfurryScreen

// Restoring this key opens diagnostics only. Never serialize a file or a license address.
@Serializable
internal data object SpotifyWidevineScreen : SpotfurryScreen

// Deserialize #74 back stacks to an inert migration screen. No route can start these engines.
@Serializable
internal data object SpotifyNativeScreen : SpotfurryScreen

@Serializable
internal data object SpotifySoloistScreen : SpotfurryScreen

@Serializable
internal data object LabToolsScreen : SpotfurryScreen

@Serializable
internal data object PlayPlaySettingsScreen : SpotfurryScreen

@Serializable
internal data object AudioQualityScreen : SpotfurryScreen
