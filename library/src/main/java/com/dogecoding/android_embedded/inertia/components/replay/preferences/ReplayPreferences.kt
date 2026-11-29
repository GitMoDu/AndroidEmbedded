package com.dogecoding.android_embedded.inertia.components.replay.preferences

import android.content.Context
import com.dogecoding.android_core.shared_preferences.TinkSharedPreferences

class ReplayPreferences(context: Context) : TinkSharedPreferences(context, PREFS_NAME) {

    companion object {
        private const val PREFS_NAME = "replay_preferences"
        private const val KEY_AUTO_RECORD = "auto_record"
        private const val DEFAULT_AUTO_RECORD = true
    }

    fun isAutoRecordEnabled(): Boolean {
        return getBoolean(KEY_AUTO_RECORD, DEFAULT_AUTO_RECORD)
    }

    fun setAutoRecordEnabled(enabled: Boolean) {
        edit().putBoolean(KEY_AUTO_RECORD, enabled).apply()
    }
}
