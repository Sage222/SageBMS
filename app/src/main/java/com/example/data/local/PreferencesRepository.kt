package com.example.data.local

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.AppPreferences
import com.example.model.BankTopology
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.bmsPrefsDataStore by preferencesDataStore(name = "cellpulse_prefs")

class PreferencesRepository(private val context: Context) {

    private object Keys {
        val USE_FAHRENHEIT = booleanPreferencesKey("use_fahrenheit")
        val POLL_INTERVAL_SEC = intPreferencesKey("poll_interval_sec")
        val BANK_TOPOLOGY = stringPreferencesKey("bank_topology")
        val AUTO_RECORD = booleanPreferencesKey("auto_record_telemetry")
    }

    val preferencesFlow: Flow<AppPreferences> = context.bmsPrefsDataStore.data.map { prefs ->
        AppPreferences(
            useFahrenheit = prefs[Keys.USE_FAHRENHEIT] ?: false,
            pollIntervalSeconds = (prefs[Keys.POLL_INTERVAL_SEC] ?: 5).coerceIn(2, 60),
            bankTopology = BankTopology.fromStored(prefs[Keys.BANK_TOPOLOGY]),
            autoRecordTelemetry = prefs[Keys.AUTO_RECORD] ?: true
        )
    }

    suspend fun setUseFahrenheit(enabled: Boolean) {
        context.bmsPrefsDataStore.edit { it[Keys.USE_FAHRENHEIT] = enabled }
    }

    suspend fun setPollIntervalSeconds(seconds: Int) {
        context.bmsPrefsDataStore.edit { it[Keys.POLL_INTERVAL_SEC] = seconds.coerceIn(2, 60) }
    }

    suspend fun setBankTopology(topology: BankTopology) {
        context.bmsPrefsDataStore.edit { it[Keys.BANK_TOPOLOGY] = topology.name }
    }

    suspend fun setAutoRecordTelemetry(enabled: Boolean) {
        context.bmsPrefsDataStore.edit { it[Keys.AUTO_RECORD] = enabled }
    }
}
