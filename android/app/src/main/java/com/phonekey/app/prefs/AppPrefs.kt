package com.phonekey.app.prefs

import android.content.Context
import com.phonekey.app.protocol.Protocol
import com.phonekey.app.ui.ThemePalettes
import org.json.JSONArray

enum class AppMode(val key: String) {
    CHAT("chat"),
    KEYBOARD("keyboard");

    companion object {
        fun fromKey(key: String?): AppMode = entries.firstOrNull { it.key == key } ?: CHAT
    }
}

enum class ChatSubMode(val key: String) {
    COMPOSE("compose"),
    LIVE("live");

    companion object {
        fun fromKey(key: String?): ChatSubMode = entries.firstOrNull { it.key == key } ?: COMPOSE
    }
}

enum class KeyHeightOption(
    val key: String,
    val standardRowDp: Float,
    val bottomRowDp: Float
) {
    COMPACT("compact", 44f, 54f),
    BALANCED("balanced", 51f, 62f),
    TALL("tall", 58f, 68f);

    companion object {
        fun fromKey(key: String?): KeyHeightOption = entries.firstOrNull { it.key == key } ?: BALANCED
    }
}

enum class HapticStrength(val key: String) {
    OFF("off"),
    SUBTLE("subtle"),
    CRISP("crisp");

    companion object {
        fun fromKey(key: String?): HapticStrength = entries.firstOrNull { it.key == key } ?: CRISP
    }
}

class AppPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var pin: String
        get() = prefs.getString(KEY_PIN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_PIN, value.trim()).apply()

    var manualHostIp: String
        get() = prefs.getString(KEY_MANUAL_IP, "") ?: ""
        set(value) = prefs.edit().putString(KEY_MANUAL_IP, value.trim()).apply()

    var lastKnownPcIp: String
        get() = prefs.getString(KEY_LAST_PC_IP, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_PC_IP, value.trim()).apply()

    var lastKnownPcPort: Int
        get() = prefs.getInt(KEY_LAST_PC_PORT, Protocol.DEFAULT_TCP_PORT)
        set(value) = prefs.edit().putInt(KEY_LAST_PC_PORT, value).apply()

    var autoConnect: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CONNECT, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CONNECT, value).apply()

    var keepScreenAwake: Boolean
        get() = prefs.getBoolean(KEY_KEEP_SCREEN_AWAKE, true)
        set(value) = prefs.edit().putBoolean(KEY_KEEP_SCREEN_AWAKE, value).apply()

    var themeId: String
        get() = prefs.getString(KEY_THEME_ID, ThemePalettes.AURORA.id) ?: ThemePalettes.AURORA.id
        set(value) = prefs.edit().putString(KEY_THEME_ID, value).apply()

    var keyHeight: KeyHeightOption
        get() = KeyHeightOption.fromKey(prefs.getString(KEY_KEY_HEIGHT, null))
        set(value) = prefs.edit().putString(KEY_KEY_HEIGHT, value.key).apply()

    var hapticStrength: HapticStrength
        get() = HapticStrength.fromKey(prefs.getString(KEY_HAPTIC_STRENGTH, null))
        set(value) = prefs.edit().putString(KEY_HAPTIC_STRENGTH, value.key).apply()

    var defaultSendWithEnter: Boolean
        get() = prefs.getBoolean(KEY_DEFAULT_SEND_ENTER, false)
        set(value) = prefs.edit().putBoolean(KEY_DEFAULT_SEND_ENTER, value).apply()

    var longPressDelayMs: Int
        get() = prefs.getInt(KEY_LONG_PRESS_DELAY_MS, DEFAULT_LONG_PRESS_MS)
            .coerceIn(MIN_LONG_PRESS_MS, MAX_LONG_PRESS_MS)
        set(value) = prefs.edit()
            .putInt(KEY_LONG_PRESS_DELAY_MS, value.coerceIn(MIN_LONG_PRESS_MS, MAX_LONG_PRESS_MS))
            .apply()

    var defaultStartupMode: AppMode
        get() = AppMode.fromKey(prefs.getString(KEY_STARTUP_MODE, null))
        set(value) = prefs.edit().putString(KEY_STARTUP_MODE, value.key).apply()

    var hardwareHoldMode: Boolean
        get() = prefs.getBoolean(KEY_HARDWARE_HOLD_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_HARDWARE_HOLD_MODE, value).apply()

    fun getRecentMessages(): List<String> {
        val raw = prefs.getString(KEY_RECENT_MESSAGES, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.optString(i)
                    if (item.isNotEmpty()) add(item)
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun addRecentMessage(message: String): List<String> {
        val trimmed = message
        if (trimmed.isEmpty()) return getRecentMessages()
        val updated = mutableListOf(trimmed)
        for (existing in getRecentMessages()) {
            if (existing != trimmed && updated.size < MAX_RECENT_MESSAGES) {
                updated.add(existing)
            }
        }
        saveRecentMessages(updated)
        return updated
    }

    fun clearRecentMessages() {
        prefs.edit().remove(KEY_RECENT_MESSAGES).apply()
    }

    private fun saveRecentMessages(items: List<String>) {
        val arr = JSONArray()
        items.take(MAX_RECENT_MESSAGES).forEach { arr.put(it) }
        prefs.edit().putString(KEY_RECENT_MESSAGES, arr.toString()).apply()
    }

    companion object {
        const val MAX_RECENT_MESSAGES = 8
        const val MIN_LONG_PRESS_MS = 200
        const val DEFAULT_LONG_PRESS_MS = 320
        const val MAX_LONG_PRESS_MS = 500

        private const val PREFS_NAME = "phone_key_prefs"
        private const val KEY_PIN = "pin"
        private const val KEY_MANUAL_IP = "manual_ip"
        private const val KEY_LAST_PC_IP = "last_pc_ip"
        private const val KEY_LAST_PC_PORT = "last_pc_port"
        private const val KEY_AUTO_CONNECT = "auto_connect"
        private const val KEY_KEEP_SCREEN_AWAKE = "keep_screen_awake"
        private const val KEY_THEME_ID = "theme_id"
        private const val KEY_KEY_HEIGHT = "key_height"
        private const val KEY_HAPTIC_STRENGTH = "haptic_strength"
        private const val KEY_DEFAULT_SEND_ENTER = "default_send_enter"
        private const val KEY_LONG_PRESS_DELAY_MS = "long_press_delay_ms"
        private const val KEY_STARTUP_MODE = "startup_mode"
        private const val KEY_HARDWARE_HOLD_MODE = "hardware_hold_mode"
        private const val KEY_RECENT_MESSAGES = "recent_messages"
    }
}
