package com.example.data.local

import android.content.Context
import android.os.Build
import androidx.compose.runtime.Immutable
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID

private val Context.profileDataStore by preferencesDataStore(name = "suii_profile_prefs")

@Immutable
data class UserProfile(
    val deviceId: String,
    val displayName: String,
    val avatarId: String,
    val keepAliveInBackground: Boolean = true,
)

class ProfileStore(private val context: Context) {

    private val keyDeviceId = stringPreferencesKey("device_id")
    private val keyDisplayName = stringPreferencesKey("display_name")
    private val keyAvatarId = stringPreferencesKey("avatar_id")
    private val keyKeepAlive = booleanPreferencesKey("keep_alive_in_bg")

    // Stable in-memory fallback avoids fluctuating random IDs before DataStore initializes
    private val fallbackDeviceId: String by lazy {
        UUID.randomUUID().toString().replace("-", "").take(16)
    }
    private val fallbackDisplayName: String by lazy {
        val model = Build.MODEL?.trim().orEmpty()
        if (model.isNotBlank()) model.take(24) else "SUii Device"
    }

    val profileFlow: Flow<UserProfile> = context.profileDataStore.data.map { prefs ->
        UserProfile(
            deviceId = prefs[keyDeviceId] ?: fallbackDeviceId,
            displayName = prefs[keyDisplayName] ?: fallbackDisplayName,
            avatarId = prefs[keyAvatarId] ?: "pilot",
            keepAliveInBackground = prefs[keyKeepAlive] ?: true,
        )
    }

    suspend fun getCurrentProfile(): UserProfile {
        ensureInitialized()
        return profileFlow.first()
    }

    suspend fun ensureInitialized() {
        context.profileDataStore.edit { prefs ->
            if (prefs[keyDeviceId] == null) {
                prefs[keyDeviceId] = fallbackDeviceId
            }
            if (prefs[keyDisplayName].isNullOrBlank()) {
                prefs[keyDisplayName] = fallbackDisplayName
            }
            if (prefs[keyAvatarId].isNullOrBlank()) {
                prefs[keyAvatarId] = "pilot"
            }
            if (prefs[keyKeepAlive] == null) {
                prefs[keyKeepAlive] = true
            }
        }
    }

    suspend fun updateDisplayName(newName: String) {
        val cleaned = newName.replace(Regex("[\\u0000-\\u001F\\u007F]"), " ").trim().take(32)
        if (cleaned.isBlank()) return
        context.profileDataStore.edit { prefs ->
            prefs[keyDisplayName] = cleaned
        }
    }

    suspend fun updateAvatar(avatarId: String) {
        if (avatarId !in setOf("pilot", "spark", "wave")) return
        context.profileDataStore.edit { prefs ->
            prefs[keyAvatarId] = avatarId
        }
    }

    suspend fun updateKeepAlive(enabled: Boolean) {
        context.profileDataStore.edit { prefs ->
            prefs[keyKeepAlive] = enabled
        }
    }
}
