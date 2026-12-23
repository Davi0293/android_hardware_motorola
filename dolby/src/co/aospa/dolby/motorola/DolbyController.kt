/*
 * Copyright (C) 2023-25 Paranoid Android
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package co.aospa.dolby.motorola

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioManager.AudioPlaybackCallback
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.UserManager
import android.util.Log
import androidx.preference.PreferenceManager
import co.aospa.dolby.motorola.DolbyConstants.Companion.dlog
import co.aospa.dolby.motorola.DolbyConstants.DsParam

internal class DolbyController private constructor(
    private val context: Context
) {
    private var dolbyEffect: DolbyAudioEffect? = createEffect()
    private var restored = false
    private val audioManager = context.getSystemService(AudioManager::class.java)!!
    private val handler = Handler(context.mainLooper)
    private val stereoWideningSupported =
        context.resources.getBoolean(R.bool.dolby_stereo_widening_supported)
    private val volumeLevelerSupported =
        context.resources.getBoolean(R.bool.dolby_volume_leveler_supported)

    // Restore current profile on every media session
    private val playbackCallback = object : AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
            val isPlaying = configs.any {
                it.playerState == AudioPlaybackConfiguration.PLAYER_STATE_STARTED
            }
            dlog(TAG, "onPlaybackConfigChanged: isPlaying=$isPlaying")
            if (isPlaying)
                setCurrentProfile()
        }
    }

    // Restore current profile on audio device change
    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
            dlog(TAG, "onAudioDevicesAdded")
            setCurrentProfile()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
            dlog(TAG, "onAudioDevicesRemoved")
            setCurrentProfile()
        }
    }

    private var registerCallbacks = false
        set(value) {
            if (field == value) return
            field = value
            dlog(TAG, "setRegisterCallbacks($value)")
            if (value) {
                audioManager.registerAudioPlaybackCallback(playbackCallback, handler)
                audioManager.registerAudioDeviceCallback(audioDeviceCallback, handler)
            } else {
                audioManager.unregisterAudioPlaybackCallback(playbackCallback)
                audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
            }
        }

    var dsOn: Boolean
        get() =
            withEffect(false) { it.dsOn }.also {
                dlog(TAG, "getDsOn: $it")
            }
        set(value) {
            dlog(TAG, "setDsOn: $value")
            val effect = ensureEffect() ?: return
            runCatching {
                effect.dsOn = value
                registerCallbacks = value
                if (value)
                    setCurrentProfile()
            }.onFailure { Log.e(TAG, "setDsOn($value) failed", it) }
        }

    var profile: Int
        get() =
            withEffect(0) { it.profile }.also {
                dlog(TAG, "getProfile: $it")
            }
        set(value) {
            dlog(TAG, "setProfile: $value")
            val effect = ensureEffect() ?: return
            runCatching { effect.profile = value }
                .onFailure { Log.e(TAG, "setProfile($value) failed", it) }
        }

    init {
        restoreAllIfReady()
    }

    private fun createEffect(): DolbyAudioEffect? =
        runCatching { DolbyAudioEffect(EFFECT_PRIORITY, audioSession = 0) }
            .onFailure { Log.e(TAG, "failed to create DolbyAudioEffect", it) }
            .getOrNull()

    private fun ensureEffect(): DolbyAudioEffect? {
        val current = dolbyEffect
        if (current != null) {
            val ok = runCatching { current.hasControl() }.getOrDefault(false)
            if (ok) return current
            Log.w(TAG, "lost control, recreating effect")
            runCatching { current.release() }
        }
        return createEffect().also { dolbyEffect = it }
    }

    private inline fun <T> withEffect(fallback: T, block: (DolbyAudioEffect) -> T): T {
        val effect = ensureEffect() ?: return fallback
        return runCatching { block(effect) }
            .onFailure { Log.w(TAG, "DolbyAudioEffect call failed", it) }
            .getOrDefault(fallback)
    }

    private fun restoreAllIfReady() {
        if (restored) return
        val effect = ensureEffect() ?: return
        runCatching {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            dsOn = prefs.getBoolean(DolbyConstants.PREF_ENABLE, true)

            context.resources.getStringArray(R.array.dolby_profile_values)
                .map { it.toInt() }
                .forEach { profile ->
                    // Reset dolby first to prevent it from loading bad settings
                    effect.resetProfileSpecificSettings(profile)
                    // Now restore our profile-specific settings
                    restoreSettings(profile)
                }

            // Finally restore the current profile.
            setCurrentProfile()
            restored = true
            dlog(TAG, "initialized")
        }.onFailure {
            Log.e(TAG, "failed to initialize Dolby settings", it)
        }
    }

    fun onBootCompleted() {
        dlog(TAG, "onBootCompleted()")
        restoreAllIfReady()

        // Migrate presets from credential protected storage if needed
        maybeMigratePresets()
    }

    private fun restoreSettings(profile: Int) {
        dlog(TAG, "restoreSettings(profile=$profile)")
        val prefs = context.getSharedPreferences("profile_$profile", Context.MODE_PRIVATE)
        setPreset(
            prefs.getString(DolbyConstants.PREF_PRESET, getPreset(profile))!!,
            profile
        )
        setBassEnhancerEnabled(
            prefs.getBoolean(DolbyConstants.PREF_BASS, getBassEnhancerEnabled(profile)),
            profile
        )
        setVolumeLevelerEnabled(
            // force disable if unsupported, else force enable on dynamic profile
            volumeLevelerSupported && (profile == 0 ||
                prefs.getBoolean(DolbyConstants.PREF_VOLUME, getVolumeLevelerEnabled(profile))),
            profile
        )
        if (profile == 0) {
            // below settings are not applicable for dynamic
            return
        }
        val savedIeq = prefs.getString(DolbyConstants.PREF_IEQ, null)?.toIntOrNull()
        if (savedIeq != null) {
            setIeqPreset(savedIeq, profile)
        }
        setHeadphoneVirtEnabled(
            prefs.getBoolean(DolbyConstants.PREF_HP_VIRTUALIZER, getHeadphoneVirtEnabled(profile)),
            profile
        )
        setSpeakerVirtEnabled(
            prefs.getBoolean(DolbyConstants.PREF_SPK_VIRTUALIZER, getSpeakerVirtEnabled(profile)),
            profile
        )
        setStereoWideningAmount(
            prefs.getInt(
                DolbyConstants.PREF_STEREO_WIDENING,
                getStereoWideningAmount(profile)
            ),
            profile
        )
        setDialogueEnhancerEnabled(
            prefs.getBoolean(
                DolbyConstants.PREF_DIALOGUE,
                getDialogueEnhancerEnabled(profile)
            ),
            profile
        )
        setDialogueEnhancerAmount(
            prefs.getInt(
                DolbyConstants.PREF_DIALOGUE_AMOUNT,
                getDialogueEnhancerAmount(profile)
            ),
            profile
        )
    }

    private fun maybeMigratePresets() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (prefs.getBoolean(PREF_KEY_PRESETS_MIGRATED, false)) {
            return
        }
        val userManager = context.getSystemService(UserManager::class.java)
        if (userManager?.isUserUnlocked != true) {
            dlog(TAG, "user still locked, deferring preset migration")
            return
        }
        runCatching {
            val ceContext = context.createCredentialProtectedStorageContext()
            val cePrefs = ceContext.getSharedPreferences(PREF_PRESETS, Context.MODE_PRIVATE)
            if (cePrefs.all.isEmpty()) {
                dlog(TAG, "no presets to migrate")
                return
            }
            if (context.moveSharedPreferencesFrom(ceContext, PREF_PRESETS)) {
                prefs.edit().putBoolean(PREF_KEY_PRESETS_MIGRATED, true).apply()
                dlog(TAG, "presets migrated successfully")
            } else {
                Log.w(TAG, "failed to migrate presets")
            }
        }.onFailure {
            Log.w(TAG, "failed to migrate presets", it)
        }
    }

    private fun setCurrentProfile() {
        dlog(TAG, "setCurrentProfile")
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        profile = prefs.getString(DolbyConstants.PREF_PROFILE, "0" /*dynamic*/)!!.toInt()
    }

    fun setDsOnAndPersist(dsOn: Boolean) {
        this.dsOn = dsOn
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putBoolean(DolbyConstants.PREF_ENABLE, dsOn)
            .apply()
    }

    fun getProfileName(): String? {
        val profile = this.profile.toString()
        val profiles = context.resources.getStringArray(R.array.dolby_profile_values)
        val profileIndex = profiles.indexOf(profile)
        dlog(TAG, "getProfileName: profile=$profile index=$profileIndex")
        return if (profileIndex == -1) null else context.resources.getStringArray(
            R.array.dolby_profile_entries
        )[profileIndex]
    }

    fun resetProfileSpecificSettings(profile: Int = this.profile) {
        dlog(TAG, "resetProfileSpecificSettings($profile)")
        withEffect(Unit) { it.resetProfileSpecificSettings(profile) }
        context.deleteSharedPreferences("profile_$profile")
    }

    fun resetAllProfiles() {
        dlog(TAG, "resetAllProfiles")
        // Reset profile-specific settings
        context.resources.getStringArray(R.array.dolby_profile_values)
            .map { it.toInt() }
            .forEach { resetProfileSpecificSettings(it) }
        // Set default dynamic profile
        profile = 0
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putString(DolbyConstants.PREF_PROFILE, "0")
            .apply()
    }

    fun getPreset(profile: Int = this.profile): String {
        val gains = withEffect(IntArray(20)) { it.getDapParameter(DsParam.GEQ_BAND_GAINS, profile) }
        return gains.joinToString(separator = ",").also {
            dlog(TAG, "getPreset: $it")
        }
    }

    fun setPreset(value: String, profile: Int = this.profile) {
        dlog(TAG, "setPreset: $value")
        val gains = value.split(",")
            .map { it.toInt() }
            .toIntArray()
        withEffect(Unit) { it.setDapParameter(DsParam.GEQ_BAND_GAINS, gains, profile) }
    }

    fun getPresetName(): String {
        val preset = getPreset()
        val presets = context.resources.getStringArray(R.array.dolby_preset_values)
        val userPresets = context.getSharedPreferences(PREF_PRESETS, Context.MODE_PRIVATE)
        return if (presets.contains(preset)) {
            context.resources.getStringArray(R.array.dolby_preset_entries)[presets.indexOf(preset)]
        } else {
            userPresets.all.entries.firstOrNull { it.value == preset }?.key
                ?: context.getString(R.string.dolby_preset_custom)
        }
    }

    fun getHeadphoneVirtEnabled(profile: Int = this.profile) =
        withEffect(false) { it.getDapParameterBool(DsParam.HEADPHONE_VIRTUALIZER, profile) }.also {
            dlog(TAG, "getHeadphoneVirtEnabled: $it")
        }

    fun setHeadphoneVirtEnabled(value: Boolean, profile: Int = this.profile) {
        dlog(TAG, "setHeadphoneVirtEnabled: $value")
        withEffect(Unit) { it.setDapParameter(DsParam.HEADPHONE_VIRTUALIZER, value, profile) }
    }

    fun getSpeakerVirtEnabled(profile: Int = this.profile) =
        withEffect(false) { it.getDapParameterBool(DsParam.SPEAKER_VIRTUALIZER, profile) }.also {
            dlog(TAG, "getSpeakerVirtEnabled: $it")
        }

    fun setSpeakerVirtEnabled(value: Boolean, profile: Int = this.profile) {
        dlog(TAG, "setSpeakerVirtEnabled: $value")
        withEffect(Unit) { it.setDapParameter(DsParam.SPEAKER_VIRTUALIZER, value, profile) }
    }

    fun getBassEnhancerEnabled(profile: Int = this.profile) =
        withEffect(false) { it.getDapParameterBool(DsParam.BASS_ENHANCER_ENABLE, profile) }.also {
            dlog(TAG, "getBassEnhancerEnabled: $it")
        }

    fun setBassEnhancerEnabled(value: Boolean, profile: Int = this.profile) {
        dlog(TAG, "setBassEnhancerEnabled: $value")
        withEffect(Unit) { it.setDapParameter(DsParam.BASS_ENHANCER_ENABLE, value, profile) }
    }

    fun getVolumeLevelerEnabled(profile: Int = this.profile) =
        withEffect(false) { it.getDapParameterBool(DsParam.VOLUME_LEVELER_ENABLE, profile) }.also {
            dlog(TAG, "getVolumeLevelerEnabled: $it")
        }

    fun setVolumeLevelerEnabled(value: Boolean, profile: Int = this.profile) {
        dlog(TAG, "setVolumeLevelerEnabled: $value")
        withEffect(Unit) { it.setDapParameter(DsParam.VOLUME_LEVELER_ENABLE, value, profile) }
    }

    fun getStereoWideningAmount(profile: Int = this.profile) =
        if (!stereoWideningSupported) {
            0
        } else {
            withEffect(0) { it.getDapParameterInt(DsParam.STEREO_WIDENING_AMOUNT, profile) }.also {
                dlog(TAG, "getStereoWideningAmount: $it")
            }
        }

    fun setStereoWideningAmount(value: Int, profile: Int = this.profile) {
        if (!stereoWideningSupported) return
        dlog(TAG, "setStereoWideningAmount: $value")
        withEffect(Unit) {
            it.setDapParameter(DsParam.STEREO_WIDENING_AMOUNT, value, profile)
            // Motorola libdlbdsservice.so workaround: also update headphone port directly
            // when headphone_virtualizer_mode == 2.
            it.setDapPortParameter(
                DsParam.STEREO_WIDENING_AMOUNT,
                intArrayOf(value),
                DolbyAudioEffect.PORT_HEADPHONE,
                profile
            )
        }
    }

    fun getDialogueEnhancerEnabled(profile: Int = this.profile) =
        withEffect(false) { it.getDapParameterBool(DsParam.DIALOGUE_ENHANCER_ENABLE, profile) }.also {
            dlog(TAG, "getDialogueEnhancerEnabled: $it")
        }

    fun setDialogueEnhancerEnabled(value: Boolean, profile: Int = this.profile) {
        dlog(TAG, "setDialogueEnhancerEnabled: $value")
        withEffect(Unit) { it.setDapParameter(DsParam.DIALOGUE_ENHANCER_ENABLE, value, profile) }
    }

    fun getDialogueEnhancerAmount(profile: Int = this.profile) =
        withEffect(0) { it.getDapParameterInt(DsParam.DIALOGUE_ENHANCER_AMOUNT, profile) }.also {
            dlog(TAG, "getDialogueEnhancerAmount: $it")
        }

    fun setDialogueEnhancerAmount(value: Int, profile: Int = this.profile) {
        dlog(TAG, "setDialogueEnhancerAmount: $value")
        withEffect(Unit) { it.setDapParameter(DsParam.DIALOGUE_ENHANCER_AMOUNT, value, profile) }
    }

    fun getIeqPreset(profile: Int = this.profile) =
        withEffect(0) { it.getDapParameterInt(DsParam.IEQ_PRESET, profile) }.also {
            dlog(TAG, "getIeqPreset: $it")
        }

    fun setIeqPreset(value: Int, profile: Int = this.profile) {
        dlog(TAG, "setIeqPreset: $value")
        withEffect(Unit) {
            // Motorola dax-default.xml sets ieq_preset=2 with ieq-enable=false on Movie/Dynamic;
            // toggle through 0 when selecting an already-matching preset ID so DsContext sets ieq_enable=1.
            if (value != 0 && it.getDapParameterInt(DsParam.IEQ_PRESET, profile) == value) {
                it.setDapParameter(DsParam.IEQ_PRESET, 0, profile)
            }
            it.setDapParameter(DsParam.IEQ_PRESET, value, profile)
            // Motorola dax-default.xml sets ieq-amount to 2..4; raise to >=10 when IEQ is enabled.
            if (value != 0 && it.getDapParameterInt(DsParam.IEQ_AMOUNT, profile) < MIN_IEQ_AMOUNT) {
                it.setDapParameter(DsParam.IEQ_AMOUNT, MIN_IEQ_AMOUNT, profile)
            }
        }
    }

    companion object {
        private const val TAG = "DolbyController"
        private const val EFFECT_PRIORITY = 100
        private const val MIN_IEQ_AMOUNT = 10
        private const val PREF_PRESETS = "presets"
        private const val PREF_KEY_PRESETS_MIGRATED = "presets_migrated"

        @Volatile
        private var instance: DolbyController? = null

        fun getInstance(context: Context) =
            instance ?: synchronized(this) {
                instance ?: DolbyController(context).also { instance = it }
            }
    }
}
