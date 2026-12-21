package com.weifurry.spotfurry.data.spotify

import android.content.Context
import com.weifurry.spotfurry.R

internal data class SpotifyPairingConfig(val authBaseUrl: String) {
    companion object {
        fun fromResources(context: Context) =
            SpotifyPairingConfig(context.getString(R.string.spotify_auth_base_url).trim())
    }
}
