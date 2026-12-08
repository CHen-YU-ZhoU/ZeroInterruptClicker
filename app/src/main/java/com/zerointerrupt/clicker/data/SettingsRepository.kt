package com.zerointerrupt.clicker.data

import android.content.Context
import com.zerointerrupt.clicker.model.ClickConfigStore
import com.zerointerrupt.clicker.model.ClickGlobalSettings
import com.zerointerrupt.clicker.model.ClickTarget

/**
 * Single source of truth for global application & tuning settings persistence.
 */
class SettingsRepository(context: Context) {
    private val appContext: Context = context.applicationContext

    fun loadSettings(): ClickGlobalSettings = ClickConfigStore.loadSettings(appContext)

    fun saveSettings(settings: ClickGlobalSettings) {
        ClickConfigStore.saveSettings(appContext, settings)
    }

    fun updateSettings(
        mutate: (ClickGlobalSettings) -> ClickGlobalSettings,
        syncTapPresets: Boolean = false
    ): ClickGlobalSettings {
        val next = mutate(loadSettings())
        saveSettings(next)
        if (syncTapPresets) {
            ClickConfigStore.applyGlobalTapSettingsToAllPresets(appContext, next)
        }
        return next
    }

    fun applyTuningTier(tier: Int): ClickGlobalSettings {
        return updateSettings(
            mutate = { cur ->
                when (tier) {
                    ClickGlobalSettings.TIER_CASUAL -> cur.copy(
                        tuningTier = ClickGlobalSettings.TIER_CASUAL,
                        defaultIntervalMs = ClickGlobalSettings.CASUAL_INTERVAL_MS,
                        defaultPressDurationMs = ClickGlobalSettings.CASUAL_PRESS_MS
                    )
                    ClickGlobalSettings.TIER_STANDARD -> cur.copy(
                        tuningTier = ClickGlobalSettings.TIER_STANDARD,
                        defaultIntervalMs = ClickGlobalSettings.STANDARD_INTERVAL_MS,
                        defaultPressDurationMs = ClickGlobalSettings.STANDARD_PRESS_MS
                    )
                    ClickGlobalSettings.TIER_FAST -> cur.copy(
                        tuningTier = ClickGlobalSettings.TIER_FAST,
                        defaultIntervalMs = ClickGlobalSettings.FAST_INTERVAL_MS,
                        defaultPressDurationMs = ClickGlobalSettings.FAST_PRESS_MS
                    )
                    else -> cur.copy(
                        tuningTier = ClickGlobalSettings.TIER_CUSTOM,
                        defaultIntervalMs = cur.customIntervalMs,
                        defaultPressDurationMs = cur.customPressDurationMs
                    )
                }
            },
            syncTapPresets = true
        )
    }

    fun resetTuningDefaults(): ClickGlobalSettings {
        return updateSettings(
            mutate = {
                it.copy(
                    tuningTier = ClickGlobalSettings.TIER_STANDARD,
                    defaultIntervalMs = ClickGlobalSettings.STANDARD_INTERVAL_MS,
                    defaultPressDurationMs = ClickGlobalSettings.STANDARD_PRESS_MS,
                    customIntervalMs = ClickTarget.DEFAULT_INTERVAL_MS,
                    customPressDurationMs = ClickTarget.DEFAULT_PRESS_DURATION_MS,
                    defaultMicroJitter = true,
                    jitterRadiusPx = 4.0f,
                    lockedAnchorAlpha = ClickGlobalSettings.DEFAULT_LOCKED_ALPHA,
                    anchorSizeScale = ClickGlobalSettings.DEFAULT_ANCHOR_SIZE_SCALE,
                    autoLockOnStart = true,
                    autoCollapseBar = false,
                    showMacroTrajectories = true
                )
            },
            syncTapPresets = true
        )
    }

    fun generateRpcToken(): String = ClickConfigStore.generateRpcToken()

    fun hasLauncherIconModePref(): Boolean = ClickConfigStore.hasLauncherIconModePref(appContext)
}
