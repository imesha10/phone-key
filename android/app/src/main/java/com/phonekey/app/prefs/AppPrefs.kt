package com.phonekey.app.prefs

import android.content.Context
import com.phonekey.app.net.PairedPc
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

    /** PCs this phone may control, most recently used first. Contains secrets; never log it. */
    val pairedPcs: List<PairedPc>
        get() = PairedPc.listFromJson(prefs.getString(KEY_PAIRED_PCS, null))

    /** Adds a newly paired PC, or replaces the entry of one that was paired again. */
    fun savePairedPc(pc: PairedPc) = synchronized(pairedLock) {
        storePairedPcs(listOf(pc) + pairedPcs.filter { it.fingerprint != pc.fingerprint })
    }

    /** Remembers where a PC was last seen, unless it has been forgotten in the meantime. */
    fun updatePairedPc(pc: PairedPc) = synchronized(pairedLock) {
        val current = pairedPcs
        if (current.any { it.deviceId == pc.deviceId } && current.first() != pc) {
            storePairedPcs(listOf(pc) + current.filter { it.fingerprint != pc.fingerprint })
        }
    }

    fun forgetPairedPcs() = synchronized(pairedLock) {
        prefs.edit().remove(KEY_PAIRED_PCS).apply()
    }

    private fun storePairedPcs(pcs: List<PairedPc>) {
        prefs.edit().putString(KEY_PAIRED_PCS, PairedPc.listToJson(pcs)).apply()
    }

    var manualHostIp: String
        get() = prefs.getString(KEY_MANUAL_IP, "") ?: ""
        set(value) = prefs.edit().putString(KEY_MANUAL_IP, value.trim()).apply()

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

    /**
     * Whether sent messages survive closing the app. Off by default: they may contain passwords or
     * private text, so they are normally kept in memory only.
     */
    var saveRecentMessages: Boolean
        get() = prefs.getBoolean(KEY_SAVE_RECENT, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SAVE_RECENT, value).apply()
            if (value) storeRecentMessages(recentInMemory) else prefs.edit().remove(KEY_RECENT_MESSAGES).apply()
        }

    fun getRecentMessages(): List<String> {
        if (recentInMemory.isEmpty() && saveRecentMessages) recentInMemory = loadRecentMessages()
        return recentInMemory
    }

    fun addRecentMessage(message: String) {
        if (message.isEmpty()) return
        val updated = (listOf(message) + getRecentMessages().filter { it != message }).take(MAX_RECENT_MESSAGES)
        recentInMemory = updated
        if (saveRecentMessages) storeRecentMessages(updated)
    }

    fun clearRecentMessages() {
        recentInMemory = emptyList()
        prefs.edit().remove(KEY_RECENT_MESSAGES).apply()
    }

    private fun loadRecentMessages(): List<String> {
        val raw = prefs.getString(KEY_RECENT_MESSAGES, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            List(arr.length()) { arr.optString(it) }.filter { it.isNotEmpty() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun storeRecentMessages(items: List<String>) {
        prefs.edit().putString(KEY_RECENT_MESSAGES, JSONArray(items).toString()).apply()
    }

    /** Deletes what version 1 stored in the clear: the PIN, PC addresses and sent messages. */
    fun removeLegacyData() {
        val edit = prefs.edit()
        LEGACY_KEYS.filter(prefs::contains).forEach(edit::remove)
        if (!saveRecentMessages) edit.remove(KEY_RECENT_MESSAGES)
        edit.apply()
    }

    companion object {
        const val MAX_RECENT_MESSAGES = 8
        const val MIN_LONG_PRESS_MS = 200
        const val DEFAULT_LONG_PRESS_MS = 320
        const val MAX_LONG_PRESS_MS = 500

        private const val PREFS_NAME = "phone_key_prefs"
        private const val KEY_PAIRED_PCS = "paired_pcs"
        private const val KEY_MANUAL_IP = "manual_ip"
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
        private const val KEY_SAVE_RECENT = "save_recent_messages"
        private val LEGACY_KEYS = listOf("pin", "last_pc_ip", "last_pc_port")

        private val pairedLock = Any()

        @Volatile
        private var recentInMemory: List<String> = emptyList()
    }
}
