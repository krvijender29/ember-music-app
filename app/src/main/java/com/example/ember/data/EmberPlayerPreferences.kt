package com.example.ember.data

import android.content.Context
import android.content.SharedPreferences

/**
 * Centralized typed preferences for Echo Music playback & UX features in EMBER,
 * stored in EMBER's existing `ember_audio_prefs` SharedPreferences file.
 */
object EmberPlayerPreferences {

    private const val PREFS_NAME = "ember_audio_prefs"

    private const val KEY_SKIP_SILENCE = "echo_skip_silence"
    private const val KEY_AUDIO_NORMALIZATION = "echo_audio_normalization"
    private const val KEY_PLAYBACK_SPEED = "echo_playback_speed"
    private const val KEY_SPONSOR_BLOCK = "echo_sponsor_block"
    private const val KEY_RESUME_ON_BT = "echo_resume_on_bluetooth"
    private const val KEY_PAUSE_ON_MUTE = "echo_pause_on_mute"
    private const val KEY_PREFER_HIGH_QUALITY = "echo_prefer_high_quality"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isSkipSilenceEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SKIP_SILENCE, false)

    fun setSkipSilenceEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SKIP_SILENCE, enabled).apply()
    }

    fun isAudioNormalizationEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUDIO_NORMALIZATION, true)

    fun setAudioNormalizationEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUDIO_NORMALIZATION, enabled).apply()
    }

    fun getPlaybackSpeed(context: Context): Float =
        prefs(context).getFloat(KEY_PLAYBACK_SPEED, 1.0f).coerceIn(0.5f, 2.0f)

    fun setPlaybackSpeed(context: Context, speed: Float) {
        prefs(context).edit().putFloat(KEY_PLAYBACK_SPEED, speed.coerceIn(0.5f, 2.0f)).apply()
    }

    fun isSponsorBlockEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SPONSOR_BLOCK, true)

    fun setSponsorBlockEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SPONSOR_BLOCK, enabled).apply()
    }

    fun isResumeOnBluetoothEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_RESUME_ON_BT, false)

    fun setResumeOnBluetoothEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_RESUME_ON_BT, enabled).apply()
    }

    fun isPauseOnMuteEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PAUSE_ON_MUTE, false)

    fun setPauseOnMuteEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_PAUSE_ON_MUTE, enabled).apply()
    }

    fun isPreferHighQuality(context: Context): Boolean {
        val sp = prefs(context)
        if (sp.contains(KEY_PREFER_HIGH_QUALITY)) {
            return sp.getBoolean(KEY_PREFER_HIGH_QUALITY, true)
        }
        val streamBitrate = sp.getString("streaming_bitrate", "320") ?: "320"
        return streamBitrate != "96" && streamBitrate != "128" && streamBitrate != "160"
    }

    fun setPreferHighQuality(context: Context, high: Boolean) {
        prefs(context).edit().putBoolean(KEY_PREFER_HIGH_QUALITY, high).apply()
    }
}
