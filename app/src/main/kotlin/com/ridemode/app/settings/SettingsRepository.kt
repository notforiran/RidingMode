package com.ridemode.app.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.rideSettingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "ride_settings")

class SettingsRepository(private val context: Context) {

    private object Keys {
        val INPUT_SOURCE = stringPreferencesKey("input_source")
        val INPUT_SOURCE_SCHEMA = intPreferencesKey("input_source_schema")
        val INTERCOM_AUDIO_OUTPUT = stringPreferencesKey("intercom_audio_output")
        val DEFAULT_SIM = stringPreferencesKey("default_sim")
        val DEFAULT_PLAYER = stringPreferencesKey("default_player_pkg")
        val NOTIF_APPS = stringSetPreferencesKey("notif_apps")
        val ALIASES = stringSetPreferencesKey("contact_aliases") // encoded as "alias|lookupKey"
        val ONBOARDING_DONE = booleanPreferencesKey("onboarding_done")
        val CALL_VOICE_CAP = stringPreferencesKey("call_voice_cap")
        val CALL_VOICE_CAP_AT = longPreferencesKey("call_voice_cap_at")
    }

    val settings: Flow<RideSettings> = context.rideSettingsDataStore.data.map { prefs ->
        val rawSource = prefs[Keys.INPUT_SOURCE]?.let { runCatching { InputSource.valueOf(it) }.getOrNull() }
        val schema = prefs[Keys.INPUT_SOURCE_SCHEMA] ?: 1
        val resolvedSource = when {
            rawSource == null -> InputSource.AUTO
            schema < 3 -> InputSource.AUTO
            else -> rawSource
        }
        RideSettings(
            inputSource = resolvedSource,
            intercomAudioOutput = prefs[Keys.INTERCOM_AUDIO_OUTPUT]?.let {
                runCatching { IntercomAudioOutput.valueOf(it) }.getOrNull()
            } ?: IntercomAudioOutput.AUTO,
            defaultSimMode = prefs[Keys.DEFAULT_SIM]?.let { runCatching { DefaultSimMode.valueOf(it) }.getOrNull() }
                ?: DefaultSimMode.ASK,
            defaultPlayerPackage = prefs[Keys.DEFAULT_PLAYER]?.takeIf { it.isNotBlank() },
            selectedNotificationApps = prefs[Keys.NOTIF_APPS] ?: emptySet(),
            contactAliases = decodeAliases(prefs[Keys.ALIASES] ?: emptySet()),
            onboardingCompleted = prefs[Keys.ONBOARDING_DONE] ?: false,
            callVoiceCapability = prefs[Keys.CALL_VOICE_CAP]?.let { runCatching { CallVoiceCapability.valueOf(it) }.getOrNull() }
                ?: CallVoiceCapability.UNKNOWN,
            callVoiceCapabilityTestedAtMs = prefs[Keys.CALL_VOICE_CAP_AT],
        )
    }

    suspend fun setInputSource(source: InputSource) {
        context.rideSettingsDataStore.edit {
            it[Keys.INPUT_SOURCE] = source.name
            it[Keys.INPUT_SOURCE_SCHEMA] = 3
        }
    }

    suspend fun setIntercomAudioOutput(output: IntercomAudioOutput) {
        context.rideSettingsDataStore.edit {
            it[Keys.INTERCOM_AUDIO_OUTPUT] = output.name
        }
    }

    suspend fun setDefaultSimMode(mode: DefaultSimMode) {
        context.rideSettingsDataStore.edit { it[Keys.DEFAULT_SIM] = mode.name }
    }

    suspend fun setDefaultPlayerPackage(pkg: String?) {
        context.rideSettingsDataStore.edit {
            if (pkg.isNullOrBlank()) it.remove(Keys.DEFAULT_PLAYER)
            else it[Keys.DEFAULT_PLAYER] = pkg
        }
    }

    suspend fun setNotificationAppSelected(packageName: String, selected: Boolean) {
        context.rideSettingsDataStore.edit { prefs ->
            val current = prefs[Keys.NOTIF_APPS]?.toMutableSet() ?: mutableSetOf()
            if (selected) current.add(packageName) else current.remove(packageName)
            prefs[Keys.NOTIF_APPS] = current
        }
    }

    suspend fun setAlias(alias: String, lookupKey: String) {
        val cleanAlias = alias.trim().lowercase()
        if (cleanAlias.isEmpty() || lookupKey.isBlank()) return
        context.rideSettingsDataStore.edit { prefs ->
            val map = decodeAliases(prefs[Keys.ALIASES] ?: emptySet()).toMutableMap()
            map[cleanAlias] = lookupKey
            prefs[Keys.ALIASES] = encodeAliases(map)
        }
    }

    suspend fun removeAlias(alias: String) {
        val cleanAlias = alias.trim().lowercase()
        context.rideSettingsDataStore.edit { prefs ->
            val map = decodeAliases(prefs[Keys.ALIASES] ?: emptySet()).toMutableMap()
            map.remove(cleanAlias)
            prefs[Keys.ALIASES] = encodeAliases(map)
        }
    }

    suspend fun setOnboardingCompleted(done: Boolean) {
        context.rideSettingsDataStore.edit { it[Keys.ONBOARDING_DONE] = done }
    }

    suspend fun setCallVoiceCapability(cap: CallVoiceCapability, testedAtMs: Long) {
        context.rideSettingsDataStore.edit {
            it[Keys.CALL_VOICE_CAP] = cap.name
            it[Keys.CALL_VOICE_CAP_AT] = testedAtMs
        }
    }

    companion object {
        internal fun decodeAliases(raw: Set<String>): Map<String, String> =
            raw.mapNotNull { entry ->
                val idx = entry.indexOf('|')
                if (idx <= 0 || idx >= entry.length - 1) null
                else entry.substring(0, idx) to entry.substring(idx + 1)
            }.toMap()

        internal fun encodeAliases(map: Map<String, String>): Set<String> =
            map.entries.map { (k, v) -> "${k.replace("|", "")}|$v" }.toSet()
    }
}
