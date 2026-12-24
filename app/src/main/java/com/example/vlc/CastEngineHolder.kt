package com.example.vlc

import android.content.Context

/**
 * Process-scoped holder for [VlcCastEngine] so active Chromecast sessions,
 * transcoding pipelines, and Wake/Wi-Fi locks survive Activity minimization,
 * rotation, or recreation instead of being torn down by ViewModel.onCleared().
 */
object CastEngineHolder {

    @Volatile
    private var instance: VlcCastEngine? = null

    fun get(context: Context): VlcCastEngine {
        return instance ?: synchronized(this) {
            instance ?: VlcCastEngine(context.applicationContext).also {
                instance = it
            }
        }
    }

    fun getIfInitialized(): VlcCastEngine? = instance
}
