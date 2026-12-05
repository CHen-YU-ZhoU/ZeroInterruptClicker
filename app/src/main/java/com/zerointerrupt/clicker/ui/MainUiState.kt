package com.zerointerrupt.clicker.ui

import com.zerointerrupt.clicker.BuildConfig
import com.zerointerrupt.clicker.logging.AppLogEntry
import com.zerointerrupt.clicker.model.ActionType
import com.zerointerrupt.clicker.model.ClickGlobalSettings
import com.zerointerrupt.clicker.model.ClickPreset
import com.zerointerrupt.clicker.model.ClickTarget
import com.zerointerrupt.clicker.model.ExecutionMode
import com.zerointerrupt.clicker.model.PresetQuickTriggerConfig
import com.zerointerrupt.clicker.shizuku.EngineSnapshot
import com.zerointerrupt.clicker.shizuku.ShizukuConnectionState

enum class MainTab(val title: String) {
    HOME("启动"),
    PRESETS("方案"),
    TUNING("调校"),
    LOGS("日志"),
    LAB("实验室")
}

data class MainUiState(
    val connectionState: ShizukuConnectionState,
    val authMode: Int = ClickGlobalSettings.AUTH_MODE_SHIZUKU,
    val rootConnecting: Boolean = false,
    val rootErrorMessage: String? = null,
    val engineSnapshot: EngineSnapshot,
    val slotStates: List<Int> = List(16) { 0 },
    val overlayVisible: Boolean,
    val clickingRunning: Boolean,
    val overlayPermGranted: Boolean,
    val notifPermGranted: Boolean,
    val showNotifRow: Boolean,
    val batteryOptIgnored: Boolean = true,
    val selfCheckPassed: Boolean,
    val selfCheckRemainingMs: Long,
    val selfCheckTimeoutMs: Long,
    val selfCheckStatusMessage: String? = null,
    val selfCheckStatusIsError: Boolean = false,
    val wizardNoticeMessage: String? = null,
    val tuningTier: Int = ClickGlobalSettings.TIER_CUSTOM,
    val intervalMs: Long,
    val pressDurationMs: Long,
    val microJitter: Boolean,
    val jitterRadiusPx: Float,
    val lockedAnchorAlpha: Float,
    val anchorSizeScale: Float = ClickGlobalSettings.DEFAULT_ANCHOR_SIZE_SCALE,
    val autoLockOnStart: Boolean,
    val autoCollapseBar: Boolean,
    val showMacroTrajectories: Boolean = true,
    val presets: List<ClickPreset>,
    val activePresetId: String,
    val screenWidthPx: Int,
    val screenHeightPx: Int,
    val themeMode: Int = ClickGlobalSettings.THEME_SYSTEM,
    val dynamicColor: Boolean = true,
    val colorSaturationBoost: Float = ClickGlobalSettings.DEFAULT_COLOR_SATURATION_BOOST,
    val colorLightnessBoost: Float = ClickGlobalSettings.DEFAULT_COLOR_LIGHTNESS_BOOST,
    val activeQuickTriggerPresetIds: Set<String> = emptySet(),
    val launcherIconMode: Int = ClickGlobalSettings.LAUNCHER_SYSTEM,
    val volumeKeyToggleEnabled: Boolean = true,
    val targetLongPressTriggerEnabled: Boolean = false,
    val targetTapTriggerEnabled: Boolean = false,
    val proModeEnabled: Boolean = false,
    val preferredBackend: Int = ClickGlobalSettings.BACKEND_AUTO,
    val rpcBridgeEnabled: Boolean = false,
    val rpcToken: String = "",
    val rpcServerRunning: Boolean = false,
    val logCaptureEnabled: Boolean = false,
    val logLevel: Int = ClickGlobalSettings.DEFAULT_LOG_LEVEL,
    val logEntries: List<AppLogEntry> = emptyList(),
    val isCheckingUpdate: Boolean = false,
    val appVersionName: String = BuildConfig.VERSION_NAME
) {
    val activePreset: ClickPreset?
        get() = presets.firstOrNull { it.id == activePresetId } ?: presets.firstOrNull()

    val needsSetupWizard: Boolean
        get() {
            if (!overlayPermGranted) return true
            if (connectionState != ShizukuConnectionState.CONNECTED) return true
            val canUseNative = engineSnapshot.touchDeviceReadable &&
                preferredBackend != ClickGlobalSettings.BACKEND_FALLBACK
            return canUseNative && !selfCheckPassed
        }
}

data class MainScreenCallbacks(
    val onToggleOverlay: () -> Unit,
    val onGrantOverlay: () -> Unit,
    val onGrantShizuku: () -> Unit,
    val onGrantRoot: () -> Unit,
    val onGrantNotif: () -> Unit,
    val onGrantBatteryOpt: () -> Unit,
    val onStartSelfCheck: () -> Unit,
    val onConfirmSelfCheck: () -> Unit,
    val onRollbackSelfCheck: () -> Unit,
    val onReleaseNative: () -> Unit,
    val onCleanupOrphans: () -> Unit,
    val onRefreshCapabilities: () -> Unit,
    val onSelectTuningTier: (Int) -> Unit,
    val onResetTuningDefaults: () -> Unit,
    val onIntervalChange: (Long, Boolean) -> Unit,
    val onPressChange: (Long, Boolean) -> Unit,
    val onMicroJitterChange: (Boolean) -> Unit,
    val onJitterRadiusChange: (Float, Boolean) -> Unit,
    val onLockedAlphaChange: (Float, Boolean) -> Unit,
    val onAnchorSizeScaleChange: (Float, Boolean) -> Unit = { _, _ -> },
    val onAutoLockChange: (Boolean) -> Unit,
    val onAutoCollapseChange: (Boolean) -> Unit,
    val onShowMacroTrajectoriesChange: (Boolean) -> Unit,
    val onSelectPreset: (String) -> Unit,
    val onCyclePreset: (Int) -> Unit,
    val onCreatePreset: (String, Boolean) -> Unit,
    val onStartMacroRecording: () -> Unit,
    val onStartRawMacroRecording: () -> Unit,
    val onRenamePreset: (String, String) -> Unit,
    val onDeletePreset: (String) -> Unit,
    val onSetPresetExecutionMode: (String, ExecutionMode) -> Unit,
    val onSetPresetLoopCount: (String, Int) -> Unit,
    val onExportPresetJson: (ClickPreset) -> Unit,
    val onImportPresetJson: (String) -> Unit,
    val onImportPresetScript: (String) -> Unit,
    val onExportAllPresetsJson: () -> Unit,
    val onBatchImportPresetsJson: (String) -> Unit,
    val onApplyPresetFreezeStates: (Set<String>) -> Unit,
    val onBatchDeletePresets: (Set<String>) -> Unit,
    val onBatchCreateEmptyPresets: (Int, ExecutionMode) -> Unit,
    val onSavePresetTarget: (
        existingId: Int?,
        x: Float,
        y: Float,
        intervalMs: Long,
        pressMs: Long,
        jitter: Boolean,
        enabled: Boolean,
        actionType: ActionType,
        endX: Float,
        endY: Float,
        swipeDurationMs: Long,
        repeatCount: Int,
        refPresetId: String,
        subDurationMs: Long,
        triggerTargetZone: Boolean
    ) -> Unit,
    val onTogglePresetTargetEnabled: (Int, Boolean) -> Unit,
    val onDeletePresetTarget: (Int) -> Unit,
    val onThemeModeChange: (Int) -> Unit,
    val onDynamicColorChange: (Boolean) -> Unit,
    val onColorSaturationBoostChange: (Float, Boolean) -> Unit,
    val onColorLightnessBoostChange: (Float, Boolean) -> Unit,
    val onApplyColorTuning: (Float, Float) -> Unit,
    val onResetColorTuning: () -> Unit,
    val onShowPresetQuickTrigger: (PresetQuickTriggerConfig) -> Unit,
    val onHidePresetQuickTrigger: (String) -> Unit,
    val onLauncherIconModeChange: (Int) -> Unit,
    val onVolumeKeyToggleChange: (Boolean) -> Unit,
    val onTargetLongPressTriggerChange: (Boolean) -> Unit,
    val onTargetTapTriggerChange: (Boolean) -> Unit,
    val onRequestAddQuickTile: () -> Unit,
    val onProModeChange: (Boolean) -> Unit,
    val onPreferredBackendChange: (Int) -> Unit,
    val onRpcBridgeEnabledChange: (Boolean) -> Unit,
    val onResetRpcToken: () -> Unit,
    val onCopyText: (label: String, text: String) -> Unit,
    val onLogCaptureEnabledChange: (Boolean) -> Unit = {},
    val onLogLevelChange: (Int) -> Unit = {},
    val onCaptureDiagnosticSnapshot: () -> Unit = {},
    val onDeleteLogEntry: (Long) -> Unit = {},
    val onClearAllLogs: () -> Unit = {},
    val onExportLogs: (List<AppLogEntry>) -> Unit = {},
    val onCheckUpdate: () -> Unit = {}
)
