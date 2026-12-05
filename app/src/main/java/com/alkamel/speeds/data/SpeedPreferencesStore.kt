package com.alkamel.speeds.data

import android.content.Context
import android.os.UserManager
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.alkamel.speeds.model.DefaultSpeedPresets
import com.alkamel.speeds.model.SpeedConfig
import com.alkamel.speeds.model.SpeedPreset
import com.alkamel.speeds.model.ThemeMode
import com.alkamel.speeds.model.formatLimitKbps
import com.alkamel.speeds.model.kbpsToBytesPerSec
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

private val Context.speedLimiterDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "alkamel_speeds_prefs"
)

class SpeedPreferencesStore(private val context: Context) {

    private object Keys {
        val DOWNLOAD_LIMIT_KBPS = longPreferencesKey("download_limit_kbps")
        val UPLOAD_LIMIT_KBPS = longPreferencesKey("upload_limit_kbps")
        val SELECTED_SPEED_BPS = longPreferencesKey("selected_speed_bps")
        val IS_SPLIT_MODE = booleanPreferencesKey("is_split_mode")
        val AUTO_START_ON_BOOT = booleanPreferencesKey("auto_start_on_boot")
        val IS_LIMITER_ENABLED = booleanPreferencesKey("is_limiter_enabled")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val PRESETS_JSON = stringPreferencesKey("presets_json")
    }

    private val deviceProtectedPrefs by lazy {
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences(DIRECT_BOOT_PREFS_NAME, Context.MODE_PRIVATE)
    }

    val configFlow: Flow<SpeedConfig> = context.speedLimiterDataStore.data.map { prefs ->
        val dlKbps = prefs[Keys.DOWNLOAD_LIMIT_KBPS] ?: 1024L
        val ulKbps = prefs[Keys.UPLOAD_LIMIT_KBPS] ?: dlKbps
        SpeedConfig(
            downloadLimitKbps = dlKbps,
            uploadLimitKbps = ulKbps,
            isSplitMode = prefs[Keys.IS_SPLIT_MODE] ?: false,
            autoStartOnBoot = prefs[Keys.AUTO_START_ON_BOOT] ?: true,
            wasServiceEnabled = prefs[Keys.IS_LIMITER_ENABLED] ?: false,
            themeMode = prefs[Keys.THEME_MODE]?.let { raw ->
                runCatching { ThemeMode.valueOf(raw) }.getOrDefault(ThemeMode.SYSTEM)
            } ?: ThemeMode.SYSTEM
        )
    }

    val presetsFlow: Flow<List<SpeedPreset>> = context.speedLimiterDataStore.data.map { prefs ->
        val rawJson = prefs[Keys.PRESETS_JSON]
        if (rawJson.isNullOrBlank()) {
            DefaultSpeedPresets.items
        } else {
            decodePresets(rawJson)
        }
    }

    suspend fun getCurrentConfig(): SpeedConfig {
        return if (isUserUnlocked(context)) {
            configFlow.first()
        } else {
            readDirectBootConfig()
        }
    }

    fun readDirectBootConfig(): SpeedConfig {
        val dlKbps = deviceProtectedPrefs.getLong(DP_DOWNLOAD_KBPS, 1024L)
        val ulKbps = deviceProtectedPrefs.getLong(DP_UPLOAD_KBPS, dlKbps)
        val isSplit = deviceProtectedPrefs.getBoolean(DP_IS_SPLIT, false)
        val autoBoot = deviceProtectedPrefs.getBoolean(DP_AUTO_BOOT, true)
        val enabled = deviceProtectedPrefs.getBoolean(DP_IS_LIMITER_ENABLED, false)
        return SpeedConfig(
            downloadLimitKbps = dlKbps,
            uploadLimitKbps = ulKbps,
            isSplitMode = isSplit,
            autoStartOnBoot = autoBoot,
            wasServiceEnabled = enabled
        )
    }

    fun isLimiterEnabledFast(): Boolean {
        return deviceProtectedPrefs.getBoolean(DP_IS_LIMITER_ENABLED, false)
    }

    suspend fun setUnifiedSpeed(speedKbps: Long) {
        val safe = speedKbps.coerceAtLeast(0L)
        val bps = kbpsToBytesPerSec(safe)
        context.speedLimiterDataStore.edit { prefs ->
            prefs[Keys.DOWNLOAD_LIMIT_KBPS] = safe
            prefs[Keys.UPLOAD_LIMIT_KBPS] = safe
            prefs[Keys.SELECTED_SPEED_BPS] = bps
        }
        deviceProtectedPrefs.edit()
            .putLong(DP_DOWNLOAD_KBPS, safe)
            .putLong(DP_UPLOAD_KBPS, safe)
            .putLong(DP_SELECTED_SPEED_BPS, bps)
            .apply()
    }

    suspend fun setDownloadSpeed(speedKbps: Long) {
        val safe = speedKbps.coerceAtLeast(0L)
        val bps = kbpsToBytesPerSec(safe)
        var syncedUpload = safe
        context.speedLimiterDataStore.edit { prefs ->
            prefs[Keys.DOWNLOAD_LIMIT_KBPS] = safe
            prefs[Keys.SELECTED_SPEED_BPS] = bps
            if (prefs[Keys.IS_SPLIT_MODE] != true) {
                prefs[Keys.UPLOAD_LIMIT_KBPS] = safe
            } else {
                syncedUpload = prefs[Keys.UPLOAD_LIMIT_KBPS] ?: safe
            }
        }
        deviceProtectedPrefs.edit()
            .putLong(DP_DOWNLOAD_KBPS, safe)
            .putLong(DP_UPLOAD_KBPS, syncedUpload)
            .putLong(DP_SELECTED_SPEED_BPS, bps)
            .apply()
    }

    suspend fun setUploadSpeed(speedKbps: Long) {
        val safe = speedKbps.coerceAtLeast(0L)
        context.speedLimiterDataStore.edit { prefs ->
            prefs[Keys.UPLOAD_LIMIT_KBPS] = safe
        }
        deviceProtectedPrefs.edit()
            .putLong(DP_UPLOAD_KBPS, safe)
            .apply()
    }

    suspend fun setSplitMode(enabled: Boolean) {
        var dlKbps = 1024L
        context.speedLimiterDataStore.edit { prefs ->
            prefs[Keys.IS_SPLIT_MODE] = enabled
            dlKbps = prefs[Keys.DOWNLOAD_LIMIT_KBPS] ?: 1024L
            if (!enabled) {
                prefs[Keys.UPLOAD_LIMIT_KBPS] = dlKbps
            }
        }
        deviceProtectedPrefs.edit()
            .putBoolean(DP_IS_SPLIT, enabled)
            .apply {
                if (!enabled) putLong(DP_UPLOAD_KBPS, dlKbps)
            }
            .apply()
    }

    suspend fun setAutoStartOnBoot(enabled: Boolean) {
        context.speedLimiterDataStore.edit { prefs ->
            prefs[Keys.AUTO_START_ON_BOOT] = enabled
        }
        deviceProtectedPrefs.edit()
            .putBoolean(DP_AUTO_BOOT, enabled)
            .apply()
    }

    suspend fun setWasServiceEnabled(enabled: Boolean) {
        context.speedLimiterDataStore.edit { prefs ->
            prefs[Keys.IS_LIMITER_ENABLED] = enabled
            val dlKbps = prefs[Keys.DOWNLOAD_LIMIT_KBPS] ?: 1024L
            prefs[Keys.SELECTED_SPEED_BPS] = kbpsToBytesPerSec(dlKbps)
        }
        deviceProtectedPrefs.edit()
            .putBoolean(DP_IS_LIMITER_ENABLED, enabled)
            .apply()
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.speedLimiterDataStore.edit { prefs ->
            prefs[Keys.THEME_MODE] = mode.name
        }
    }

    suspend fun addPreset(speedKbps: Long, customLabel: String?) {
        val safeSpeed = speedKbps.coerceAtLeast(0L)
        val finalLabel = customLabel?.trim().takeUnless { it.isNullOrEmpty() }
            ?: formatLimitKbps(safeSpeed)
        val newPreset = SpeedPreset(
            id = "preset_${UUID.randomUUID()}",
            label = finalLabel,
            speedKbps = safeSpeed
        )
        context.speedLimiterDataStore.edit { prefs ->
            val current = prefs[Keys.PRESETS_JSON]?.takeIf { it.isNotBlank() }
                ?.let(::decodePresets)
                ?: DefaultSpeedPresets.items
            val updated = (current + newPreset).sortPresets()
            prefs[Keys.PRESETS_JSON] = encodePresets(updated)
        }
    }

    suspend fun updatePreset(presetId: String, speedKbps: Long, customLabel: String?) {
        val safeSpeed = speedKbps.coerceAtLeast(0L)
        val finalLabel = customLabel?.trim().takeUnless { it.isNullOrEmpty() }
            ?: formatLimitKbps(safeSpeed)
        context.speedLimiterDataStore.edit { prefs ->
            val current = prefs[Keys.PRESETS_JSON]?.takeIf { it.isNotBlank() }
                ?.let(::decodePresets)
                ?: DefaultSpeedPresets.items
            val updated = current.map { item ->
                if (item.id == presetId) {
                    item.copy(label = finalLabel, speedKbps = safeSpeed)
                } else {
                    item
                }
            }.sortPresets()
            prefs[Keys.PRESETS_JSON] = encodePresets(updated)
        }
    }

    suspend fun deletePreset(presetId: String) {
        context.speedLimiterDataStore.edit { prefs ->
            val current = prefs[Keys.PRESETS_JSON]?.takeIf { it.isNotBlank() }
                ?.let(::decodePresets)
                ?: DefaultSpeedPresets.items
            val updated = current.filterNot { it.id == presetId }
            prefs[Keys.PRESETS_JSON] = encodePresets(updated)
        }
    }

    suspend fun restoreDefaultPresets() {
        context.speedLimiterDataStore.edit { prefs ->
            prefs[Keys.PRESETS_JSON] = encodePresets(DefaultSpeedPresets.items)
        }
    }

    private fun List<SpeedPreset>.sortPresets(): List<SpeedPreset> {
        val limited = filter { !it.isUnlimited }.sortedBy { it.speedKbps }
        val unlimited = filter { it.isUnlimited }
        return limited + unlimited
    }

    private fun encodePresets(presets: List<SpeedPreset>): String {
        val array = JSONArray()
        presets.forEach { preset ->
            val obj = JSONObject().apply {
                put("id", preset.id)
                put("label", preset.label)
                put("speedKbps", preset.speedKbps)
            }
            array.put(obj)
        }
        return array.toString()
    }

    private fun decodePresets(json: String): List<SpeedPreset> {
        return runCatching {
            val array = JSONArray(json)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    add(
                        SpeedPreset(
                            id = obj.optString("id", "preset_$i"),
                            label = obj.optString("label", "1 Mbps"),
                            speedKbps = obj.optLong("speedKbps", 1024L).coerceAtLeast(0L)
                        )
                    )
                }
            }
        }.getOrElse { DefaultSpeedPresets.items }
    }

    companion object {
        private const val DIRECT_BOOT_PREFS_NAME = "alkamel_direct_boot_state"
        private const val DP_IS_LIMITER_ENABLED = "is_limiter_enabled"
        private const val DP_SELECTED_SPEED_BPS = "selected_speed_bps"
        private const val DP_DOWNLOAD_KBPS = "download_limit_kbps"
        private const val DP_UPLOAD_KBPS = "upload_limit_kbps"
        private const val DP_IS_SPLIT = "is_split_mode"
        private const val DP_AUTO_BOOT = "auto_start_on_boot"

        fun isUserUnlocked(context: Context): Boolean {
            val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager
            return userManager?.isUserUnlocked ?: true
        }
    }
}
