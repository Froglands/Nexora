package com.ryuzee.nexora

import android.content.Context

/** Status kesehatan lensa dan pengaturan failover, disimpan antar sesi. */
class CameraHealthStore(context: Context) {
    private val prefs = context.getSharedPreferences("nexora_camera_health", Context.MODE_PRIVATE)

    var autoFailover: Boolean
        get() = prefs.getBoolean("auto_failover", true)
        set(value) = prefs.edit().putBoolean("auto_failover", value).apply()

    var preferredBackup: String?
        get() = prefs.getString("preferred_backup", null)
        set(value) = prefs.edit().putString("preferred_backup", value).apply()

    var lastVideoReport: String?
        get() = prefs.getString("last_video", null)
        set(value) = prefs.edit().putString("last_video", value).apply()

    fun get(key: String): LensHealth {
        val state = prefs.getString("state:$key", null) ?: return LensHealth()
        return LensHealth(
            state = HealthState.values().firstOrNull { it.name == state } ?: HealthState.UNTESTED,
            reason = prefs.getString("reason:$key", "") ?: "",
            timeMs = prefs.getLong("time:$key", 0)
        )
    }

    fun set(key: String, state: HealthState, reason: String = "") {
        prefs.edit()
            .putString("state:$key", state.name)
            .putString("reason:$key", reason)
            .putLong("time:$key", System.currentTimeMillis())
            .apply()
    }

    fun clear(key: String) {
        prefs.edit().remove("state:$key").remove("reason:$key").remove("time:$key").apply()
    }

    /*
     * Penanda crash. Ditulis sinkron sebelum lensa dibuka dan dihapus setelah
     * ada hasil. Kalau masih ada saat aplikasi mulai, berarti aplikasi mati
     * atau ditutup paksa ketika membuka lensa itu.
     */
    fun beginAttempt(key: String) {
        prefs.edit().putString("attempting", key).commit()
    }

    fun endAttempt() {
        prefs.edit().remove("attempting").apply()
    }

    fun recoverFromCrash(): String? {
        val key = prefs.getString("attempting", null) ?: return null
        set(key, HealthState.INIT_FAILED, "Aplikasi berhenti saat membuka lensa ini")
        endAttempt()
        return key
    }
}
