package com.mediakraft.roomlights.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

val Context.dataStore by preferencesDataStore(name = "room_lights_prefs")

class PrefsRepository(private val context: Context) {
    private object Keys {
        val DEVICE_MAC = stringPreferencesKey("device_mac")
        val DEVICE_NAME = stringPreferencesKey("device_name")
        val LIGHT_IP = stringPreferencesKey("light_ip")
        val DESK_LAYOUT = stringPreferencesKey("desk_layout")
        val RECENT_COLORS = stringPreferencesKey("recent_colors")
        val TRANSPORT_MODE = stringPreferencesKey("transport_mode")
        val STRIP_ON_LENGTHS = stringPreferencesKey("strip_on_lengths")
        val DESK_PRESETS = stringPreferencesKey("desk_presets")
        val MOOD_PRESETS = stringPreferencesKey("mood_presets")
        val MOOD_SEED = stringPreferencesKey("mood_seed")
    }

    /** The mood presets saved on the phone, see [MoodPreset.listToJson]. Null = never saved (new install). */
    val moodPresetsJson: Flow<String?> = context.dataStore.data.map { it[Keys.MOOD_PRESETS] }

    suspend fun saveMoodPresets(json: String) {
        context.dataStore.edit { prefs -> prefs[Keys.MOOD_PRESETS] = json }
    }

    /** Which set of example moods this install has already been given, see [MoodPreset.SEED_VERSION]. */
    val moodSeed: Flow<String?> = context.dataStore.data.map { it[Keys.MOOD_SEED] }

    suspend fun saveMoodSeed(version: Int) {
        context.dataStore.edit { prefs -> prefs[Keys.MOOD_SEED] = version.toString() }
    }

    val transportMode: Flow<String?> = context.dataStore.data.map { it[Keys.TRANSPORT_MODE] }

    /** Last non-zero LED count of each strip ("40,40,60,55"), used to turn a strip back on. */
    val stripOnLengths: Flow<String?> = context.dataStore.data.map { it[Keys.STRIP_ON_LENGTHS] }

    suspend fun saveStripOnLengths(csv: String) {
        context.dataStore.edit { prefs -> prefs[Keys.STRIP_ON_LENGTHS] = csv }
    }

    suspend fun saveTransportMode(mode: String) {
        context.dataStore.edit { prefs -> prefs[Keys.TRANSPORT_MODE] = mode }
    }

    val deviceMac: Flow<String?> = context.dataStore.data.map { it[Keys.DEVICE_MAC] }
    val deviceName: Flow<String?> = context.dataStore.data.map { it[Keys.DEVICE_NAME] }
    val deskLayoutJson: Flow<String?> = context.dataStore.data.map { it[Keys.DESK_LAYOUT] }
    val recentColors: Flow<String?> = context.dataStore.data.map { it[Keys.RECENT_COLORS] }

    /** Where the light was on the home Wi-Fi last time. */
    val lightIp: Flow<String?> = context.dataStore.data.map { it[Keys.LIGHT_IP] }

    suspend fun saveLightIp(ip: String) {
        context.dataStore.edit { it[Keys.LIGHT_IP] = ip }
    }

    suspend fun saveDevice(mac: String, name: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.DEVICE_MAC] = mac
            prefs[Keys.DEVICE_NAME] = name
        }
    }

    suspend fun saveDeskLayout(json: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.DESK_LAYOUT] = json
        }
    }

    /** The desk presets saved on the phone, see [DeskPreset.listToJson]. */
    val deskPresetsJson: Flow<String?> = context.dataStore.data.map { it[Keys.DESK_PRESETS] }

    suspend fun saveDeskPresets(json: String) {
        context.dataStore.edit { prefs -> prefs[Keys.DESK_PRESETS] = json }
    }

    suspend fun saveRecentColors(json: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.RECENT_COLORS] = json
        }
    }
}
