package com.arflix.tv.data.repository

import com.arflix.tv.util.AppLogger
import com.arflix.tv.util.ProfileAvatarFiles

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.arflix.tv.data.model.Profile
import com.arflix.tv.data.model.ProfileColors
import com.arflix.tv.util.profilesDataStore
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** Local profiles (DataStore). */
@Singleton
class ProfileRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val profileAvatarImageManager: ProfileAvatarImageManager
) {
    private val gson = Gson()
    private val profileListType = TypeToken.getParameterized(List::class.java, Profile::class.java).type

    companion object {
        private val PROFILES_KEY = stringPreferencesKey("profiles")
        private val ACTIVE_PROFILE_KEY = stringPreferencesKey("active_profile_id")
        // Set by a per-TV build (BuildConfig.DEFAULT_PROFILE_NAME): this TV then
        // has that one profile instead of the family defaults.
        private val OWN_PROFILE_NAME_KEY = stringPreferencesKey("own_profile_name")
    }

    // Megaflix: fixed profiles — no creation. Stable ids keep per-profile data working.
    private val defaultProfiles = listOf(
        Profile(id = "mom", name = "Mom"),
        Profile(id = "timon", name = "Timon"),
    )

    private val ownAvatarFile get() = ProfileAvatarFiles.localFile(context, "own", 1L)

    private fun profilesFor(ownName: String?): List<Profile> =
        if (ownName.isNullOrBlank()) defaultProfiles
        else listOf(
            Profile(
                id = "own",
                name = ownName,
                avatarImageVersion = if (ownAvatarFile.exists()) 1L else 0L,
            )
        )

    /** Flow of all profiles. */
    val profiles: Flow<List<Profile>> = context.profilesDataStore.data.map { prefs ->
        profilesFor(prefs[OWN_PROFILE_NAME_KEY])
    }

    /**
     * First launch of a per-TV build: save its profile name and make it active.
     * Returns true when it seeded (the caller then skips the profile picker).
     */
    suspend fun seedOwnProfileFromBuild(): Boolean {
        val baked = com.arflix.tv.BuildConfig.DEFAULT_PROFILE_NAME.takeIf { it.isNotBlank() } ?: return false
        var seeded = false
        // The build's photo (asset own_avatar.jpg, if any) becomes the profile's
        // avatar file, which outlives updates to the generic APK.
        if (!ownAvatarFile.exists()) {
            runCatching {
                context.assets.open("own_avatar.jpg").use { input ->
                    ownAvatarFile.outputStream().use { input.copyTo(it) }
                }
            }
        }
        context.profilesDataStore.edit { prefs ->
            if (prefs[OWN_PROFILE_NAME_KEY] == null) {
                prefs[OWN_PROFILE_NAME_KEY] = baked
                prefs[ACTIVE_PROFILE_KEY] = "own"
                seeded = true
            }
        }
        return seeded
    }

    /** Flow of the active profile ID. */
    val activeProfileId: Flow<String?> = context.profilesDataStore.data.map { prefs ->
        prefs[ACTIVE_PROFILE_KEY]
    }

    /** Flow of the active profile. */
    val activeProfile: Flow<Profile?> = context.profilesDataStore.data.map { prefs ->
        val activeId = prefs[ACTIVE_PROFILE_KEY]
        val list = profilesFor(prefs[OWN_PROFILE_NAME_KEY])
        list.find { it.id == activeId } ?: list.first()
    }

    suspend fun getProfiles(): List<Profile> = profiles.first()

    suspend fun getActiveProfileId(): String? = activeProfileId.first()

    suspend fun getActiveProfile(): Profile? = activeProfile.first()

    suspend fun hasProfiles(): Boolean = getProfiles().isNotEmpty()

    suspend fun createProfile(name: String, avatarColor: Long, avatarId: Int = 0, isKidsProfile: Boolean = false): Profile {
        val profile = Profile(
            name = name,
            avatarColor = avatarColor,
            avatarId = avatarId,
            isKidsProfile = isKidsProfile
        )
        context.profilesDataStore.edit { prefs ->
            val currentList = decodeProfiles(prefs[PROFILES_KEY]).toMutableList()
            currentList.add(profile)
            prefs[PROFILES_KEY] = encodeProfiles(currentList)
        }
        return profile
    }

    suspend fun updateProfile(profile: Profile) {
        context.profilesDataStore.edit { prefs ->
            val currentList = decodeProfiles(prefs[PROFILES_KEY]).toMutableList()
            val index = currentList.indexOfFirst { it.id == profile.id }
            if (index >= 0) {
                currentList[index] = profile
                prefs[PROFILES_KEY] = encodeProfiles(currentList)
            }
        }
    }

    suspend fun deleteProfile(profileId: String) {
        context.profilesDataStore.edit { prefs ->
            val currentList = decodeProfiles(prefs[PROFILES_KEY]).toMutableList()
            currentList.removeAll { it.id == profileId }
            prefs[PROFILES_KEY] = encodeProfiles(currentList)
            // If we deleted the active profile, clear it
            if (prefs[ACTIVE_PROFILE_KEY] == profileId) {
                prefs.remove(ACTIVE_PROFILE_KEY)
            }
        }
        profileAvatarImageManager.clearLocalAvatar(profileId)
    }

    suspend fun setActiveProfile(profileId: String) {
        context.profilesDataStore.edit { prefs ->
            prefs[ACTIVE_PROFILE_KEY] = profileId
            val currentList = decodeProfiles(prefs[PROFILES_KEY]).toMutableList()
            val index = currentList.indexOfFirst { it.id == profileId }
            if (index >= 0) {
                currentList[index] = currentList[index].copy(lastUsedAt = System.currentTimeMillis())
                prefs[PROFILES_KEY] = encodeProfiles(currentList)
            }
        }
    }

    /** Clear active profile (for switching). */
    suspend fun clearActiveProfile() {
        context.profilesDataStore.edit { prefs ->
            prefs.remove(ACTIVE_PROFILE_KEY)
        }
    }

    /** Create a default profile if none exist. */
    suspend fun createDefaultProfileIfNeeded(): Profile? {
        if (hasProfiles()) return null
        return createProfile(
            name = "Profile 1",
            avatarColor = ProfileColors.colors[0]
        )
    }

    private fun decodeProfiles(json: String?): List<Profile> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            gson.fromJson<List<Profile>>(json, profileListType) ?: emptyList()
        } catch (e: Exception) {
            AppLogger.e("ProfileRepository", "Error decoding profiles", e)
            emptyList()
        }
    }

    private fun encodeProfiles(profiles: List<Profile>): String {
        return gson.toJson(profiles, profileListType)
    }
}
