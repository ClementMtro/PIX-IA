package com.pixia.litertserver

import android.content.Context

class SettingsManager(context: Context) {
    private val prefs = context.getSharedPreferences("litert_settings", Context.MODE_PRIVATE)

    // --- Hardware ---
    var isGpuEnabled: Boolean
        get() = prefs.getBoolean("is_gpu_enabled", true)
        set(value) = prefs.edit().putBoolean("is_gpu_enabled", value).apply()

    var isNpuEnabled: Boolean
        get() = prefs.getBoolean("is_npu_enabled", false)
        set(value) = prefs.edit().putBoolean("is_npu_enabled", value).apply()

    var isVisionEnabled: Boolean
        get() = prefs.getBoolean("is_vision_enabled", false)
        set(value) = prefs.edit().putBoolean("is_vision_enabled", value).apply()

    var maxKvTokens: Int
        get() = prefs.getInt("max_kv_tokens", 4096)
        set(value) = prefs.edit().putInt("max_kv_tokens", value).apply()

    // --- Boot & Auto-load ---
    var autoStartOnBoot: Boolean
        get() = prefs.getBoolean("auto_start_on_boot", true)
        set(value) = prefs.edit().putBoolean("auto_start_on_boot", value).apply()

    var lastLoadedModel: String
        get() = prefs.getString("last_loaded_model", "") ?: ""
        set(value) = prefs.edit().putString("last_loaded_model", value).apply()

    // --- Securite ---
    /** Empty: the admin panel only opens from the app itself. */
    var adminPassword: String
        get() = prefs.getString("admin_password", "") ?: ""
        set(value) = prefs.edit().putString("admin_password", value).apply()

    var serverApiKey: String
        get() = prefs.getString("server_api_key", "") ?: ""
        set(value) = prefs.edit().putString("server_api_key", value).apply()
}
