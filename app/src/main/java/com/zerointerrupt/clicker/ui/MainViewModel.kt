package com.zerointerrupt.clicker.ui

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zerointerrupt.clicker.BuildConfig
import com.zerointerrupt.clicker.automation.LocalRpcServer
import com.zerointerrupt.clicker.data.PresetRepository
import com.zerointerrupt.clicker.data.SettingsRepository
import com.zerointerrupt.clicker.logging.AppLogEntry
import com.zerointerrupt.clicker.logging.AppLogLevel
import com.zerointerrupt.clicker.logging.AppLogStore
import com.zerointerrupt.clicker.model.ActionType
import com.zerointerrupt.clicker.model.ClickConfigStore
import com.zerointerrupt.clicker.model.ClickGlobalSettings
import com.zerointerrupt.clicker.model.ClickPreset
import com.zerointerrupt.clicker.model.ClickTarget
import com.zerointerrupt.clicker.model.ExecutionMode
import com.zerointerrupt.clicker.model.PresetQuickTriggerConfig
import com.zerointerrupt.clicker.overlay.OverlayService
import com.zerointerrupt.clicker.overlay.OverlayStateHub
import com.zerointerrupt.clicker.shizuku.ShizukuConnectionState
import com.zerointerrupt.clicker.shizuku.ShizukuController
import com.zerointerrupt.clicker.update.GitHubReleaseInfo
import com.zerointerrupt.clicker.update.GitHubUpdateChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface MainUiEffect {
    data class ShowMessage(val message: String) : MainUiEffect
    data class CopyToClipboard(val label: String, val text: String) : MainUiEffect
    data class ShowUndoDeleteTarget(val record: PresetRepository.DeletedTargetRecord) : MainUiEffect
    data class ShowUndoDeletePresets(val snapshot: PresetRepository.DeletedPresetsSnapshot) : MainUiEffect
    data object OpenOverlayPermissionSettings : MainUiEffect
    data object RequestNotificationPermission : MainUiEffect
    data object OpenBatteryOptimizationSettings : MainUiEffect
    data object RequestAddQuickTile : MainUiEffect
    data class SwitchLauncherIcon(val mode: Int) : MainUiEffect
    data class OpenExternalUrl(val url: String) : MainUiEffect
    data object DismissCurrentSnackbar : MainUiEffect
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext: Context = application.applicationContext
    val settingsRepository = SettingsRepository(appContext)
    val presetRepository = PresetRepository(appContext)

    private var selfCheckJob: Job? = null
    private var slotPollingJob: Job? = null

    private val _effects = MutableSharedFlow<MainUiEffect>(extraBufferCapacity = 32)
    val effects: SharedFlow<MainUiEffect> = _effects.asSharedFlow()

    private val _requestedTab = MutableStateFlow<MainTab?>(null)
    val requestedTab: StateFlow<MainTab?> = _requestedTab.asStateFlow()

    private val _currentActiveTab = MutableStateFlow(MainTab.HOME)
    val currentActiveTab: StateFlow<MainTab> = _currentActiveTab.asStateFlow()

    private val _pendingUpdateRelease = MutableStateFlow<GitHubReleaseInfo?>(null)
    val pendingUpdateRelease: StateFlow<GitHubReleaseInfo?> = _pendingUpdateRelease.asStateFlow()

    private val _uiState = MutableStateFlow(
        MainUiState(
            connectionState = ShizukuController.connectionState.value,
            authMode = ShizukuController.activeAuthMode.value,
            rootConnecting = ShizukuController.rootConnecting.value,
            rootErrorMessage = ShizukuController.rootErrorMessage.value,
            engineSnapshot = ShizukuController.engineSnapshot.value,
            slotStates = ShizukuController.slotStates.value,
            overlayVisible = OverlayStateHub.overlayVisible.value,
            clickingRunning = OverlayStateHub.clickingRunning.value,
            overlayPermGranted = false,
            notifPermGranted = true,
            showNotifRow = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
            batteryOptIgnored = true,
            selfCheckPassed = false,
            selfCheckRemainingMs = 0L,
            selfCheckTimeoutMs = SELF_CHECK_TIMEOUT_MS,
            tuningTier = ClickGlobalSettings.TIER_CUSTOM,
            intervalMs = ClickTarget.DEFAULT_INTERVAL_MS,
            pressDurationMs = ClickTarget.DEFAULT_PRESS_DURATION_MS,
            microJitter = true,
            jitterRadiusPx = 4.0f,
            lockedAnchorAlpha = ClickGlobalSettings.DEFAULT_LOCKED_ALPHA,
            autoLockOnStart = true,
            autoCollapseBar = false,
            showMacroTrajectories = true,
            presets = emptyList(),
            activePresetId = "preset_1",
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            themeMode = ClickGlobalSettings.THEME_SYSTEM,
            dynamicColor = true,
            activeQuickTriggerPresetIds = OverlayStateHub.activeQuickTriggerPresetIds.value,
            launcherIconMode = ClickGlobalSettings.LAUNCHER_SYSTEM,
            volumeKeyToggleEnabled = true,
            targetLongPressTriggerEnabled = false,
            targetTapTriggerEnabled = false,
            proModeEnabled = false,
            preferredBackend = ClickGlobalSettings.BACKEND_AUTO,
            rpcBridgeEnabled = false,
            rpcToken = "",
            rpcServerRunning = LocalRpcServer.isRunning(),
            logEntries = AppLogStore.entries.value,
            isCheckingUpdate = false,
            appVersionName = BuildConfig.VERSION_NAME
        )
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    val callbacks: MainScreenCallbacks = buildCallbacks()

    init {
        ShizukuController.initialize(appContext)
        LocalRpcServer.syncWithSettings(appContext)
        observeReactiveStreams()
        syncFromStorageAndSystem()
        checkUpdateSilently()
    }

    private fun observeReactiveStreams() {
        viewModelScope.launch {
            ShizukuController.connectionState.collect { conn ->
                _uiState.update { it.copy(connectionState = conn) }
                refreshLabSlotPolling()
            }
        }
        viewModelScope.launch {
            ShizukuController.activeAuthMode.collect { mode ->
                _uiState.update { it.copy(authMode = mode) }
            }
        }
        viewModelScope.launch {
            ShizukuController.rootConnecting.collect { connecting ->
                _uiState.update { it.copy(rootConnecting = connecting) }
            }
        }
        viewModelScope.launch {
            ShizukuController.rootErrorMessage.collect { err ->
                _uiState.update { it.copy(rootErrorMessage = err) }
            }
        }
        viewModelScope.launch {
            ShizukuController.engineSnapshot.collect { snap ->
                _uiState.update { it.copy(engineSnapshot = snap) }
            }
        }
        viewModelScope.launch {
            ShizukuController.slotStates.collect { slots ->
                _uiState.update { it.copy(slotStates = slots) }
            }
        }
        viewModelScope.launch {
            OverlayStateHub.overlayVisible.collect { visible ->
                _uiState.update { it.copy(overlayVisible = visible) }
            }
        }
        viewModelScope.launch {
            OverlayStateHub.clickingRunning.collect { running ->
                _uiState.update { it.copy(clickingRunning = running) }
            }
        }
        viewModelScope.launch {
            OverlayStateHub.activeQuickTriggerPresetIds.collect { ids ->
                _uiState.update { it.copy(activeQuickTriggerPresetIds = ids) }
            }
        }
        viewModelScope.launch {
            OverlayStateHub.configVersion.collect {
                syncFromStorageAndSystem()
            }
        }
        viewModelScope.launch {
            AppLogStore.entries.collect { entries ->
                _uiState.update { it.copy(logEntries = entries) }
            }
        }
        viewModelScope.launch {
            ShizukuController.emergencyUngrabEvents.collect {
                OverlayStateHub.setClickingRunning(appContext, false)
                emitEffect(MainUiEffect.ShowMessage("已响应长按音量减键：紧急释放物理屏独占"))
            }
        }
        viewModelScope.launch {
            ShizukuController.clickingCompletedEvents.collect {
                OverlayStateHub.setClickingRunning(appContext, false)
            }
        }
    }

    private fun refreshLabSlotPolling() {
        val shouldPoll = _currentActiveTab.value == MainTab.LAB &&
            _uiState.value.connectionState == ShizukuConnectionState.CONNECTED
        if (!shouldPoll) {
            slotPollingJob?.cancel()
            slotPollingJob = null
            return
        }
        if (slotPollingJob?.isActive == true) return
        slotPollingJob = viewModelScope.launch {
            while (_currentActiveTab.value == MainTab.LAB &&
                _uiState.value.connectionState == ShizukuConnectionState.CONNECTED
            ) {
                ShizukuController.refreshSlotStates()
                delay(400L)
            }
        }
    }

    private fun checkUpdateSilently() {
        viewModelScope.launch {
            val result = GitHubUpdateChecker.checkLatestRelease(BuildConfig.VERSION_NAME)
            val release = result.getOrNull()
            if (release != null && release.tagName != GitHubUpdateChecker.getIgnoredTag(appContext)) {
                _pendingUpdateRelease.value = release
            }
        }
    }

    fun requestTab(tab: MainTab) {
        _requestedTab.value = tab
    }

    fun consumeRequestedTab() {
        _requestedTab.value = null
    }

    fun onCurrentTabChanged(tab: MainTab) {
        _currentActiveTab.value = tab
        refreshLabSlotPolling()
    }

    fun dismissUpdateDialog() {
        _pendingUpdateRelease.value = null
    }

    fun ignoreUpdateRelease(tagName: String) {
        GitHubUpdateChecker.setIgnoredTag(appContext, tagName)
        _pendingUpdateRelease.value = null
    }

    fun downloadUpdateRelease(release: GitHubReleaseInfo) {
        val targetUrl = release.apkDownloadUrl ?: release.htmlUrl
        _pendingUpdateRelease.value = null
        emitEffect(MainUiEffect.OpenExternalUrl(targetUrl))
    }

    fun onActivityResume() {
        ShizukuController.evaluateShizukuState()
        LocalRpcServer.syncWithSettings(appContext)
        syncFromStorageAndSystem()
    }

    fun onConfigurationChanged() {
        ShizukuController.updateDisplayMetrics()
        syncFromStorageAndSystem()
    }

    fun syncFromStorageAndSystem() {
        val settings = settingsRepository.loadSettings()
        val metrics = ShizukuController.getDisplayScreenMetrics(appContext)
        val presets = presetRepository.loadPresetsForScreen(metrics.widthPx, metrics.heightPx)
        val activeId = presetRepository.getActivePresetId()
        val rawSwitchGroup = ClickConfigStore.getOverlaySwitchGroup(appContext)
        val validGroupNames = presets.mapNotNull { it.groupName.trim().takeIf { g -> g.isNotEmpty() } }.toSet()
        val resolvedSwitchGroup = if (rawSwitchGroup.isNotEmpty() && rawSwitchGroup in validGroupNames) {
            rawSwitchGroup
        } else {
            if (rawSwitchGroup.isNotEmpty()) {
                ClickConfigStore.setOverlaySwitchGroup(appContext, "")
            }
            ""
        }
        val overlayGranted = Settings.canDrawOverlays(appContext)
        val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batteryOptIgnored = pm?.isIgnoringBatteryOptimizations(appContext.packageName) ?: true

        _uiState.update { cur ->
            cur.copy(
                overlayPermGranted = overlayGranted,
                notifPermGranted = notifGranted,
                batteryOptIgnored = batteryOptIgnored,
                selfCheckPassed = settings.selfCheckPassed,
                tuningTier = settings.tuningTier,
                intervalMs = settings.defaultIntervalMs,
                pressDurationMs = settings.defaultPressDurationMs,
                microJitter = settings.defaultMicroJitter,
                jitterRadiusPx = settings.jitterRadiusPx,
                lockedAnchorAlpha = settings.lockedAnchorAlpha,
                anchorSizeScale = settings.anchorSizeScale,
                autoLockOnStart = settings.autoLockOnStart,
                autoCollapseBar = settings.autoCollapseBar,
                showMacroTrajectories = settings.showMacroTrajectories,
                presets = presets,
                activePresetId = activeId,
                overlaySwitchGroup = resolvedSwitchGroup,
                screenWidthPx = metrics.widthPx,
                screenHeightPx = metrics.heightPx,
                themeMode = settings.themeMode,
                dynamicColor = settings.dynamicColor,
                launcherIconMode = settings.launcherIconMode,
                volumeKeyToggleEnabled = settings.volumeKeyToggleEnabled,
                targetLongPressTriggerEnabled = settings.targetLongPressTriggerEnabled,
                targetTapTriggerEnabled = settings.targetTapTriggerEnabled,
                proModeEnabled = settings.proModeEnabled,
                preferredBackend = settings.preferredBackend,
                rpcBridgeEnabled = settings.rpcBridgeEnabled,
                rpcToken = settings.rpcToken,
                rpcServerRunning = LocalRpcServer.isRunning(),
                logCaptureEnabled = settings.logCaptureEnabled,
                logLevel = settings.logLevel,
                hideOverlayFromCapture = settings.hideOverlayFromCapture
            )
        }
    }

    fun saveLauncherIconMode(mode: Int) {
        saveCurrentSettings(
            mutate = { it.copy(launcherIconMode = mode) },
            notifyOverlay = false
        )
    }

    fun undoDeleteTarget(record: PresetRepository.DeletedTargetRecord) {
        if (presetRepository.restoreTarget(record)) {
            notifyOverlayRefresh()
            syncFromStorageAndSystem()
        }
    }

    fun undoDeletePresets(snapshot: PresetRepository.DeletedPresetsSnapshot) {
        if (presetRepository.restorePresetsSnapshot(snapshot)) {
            notifyOverlayRefresh()
            syncFromStorageAndSystem()
            showMessage("已撤销删除")
        }
    }

    private fun saveCurrentSettings(
        mutate: (ClickGlobalSettings) -> ClickGlobalSettings,
        notifyOverlay: Boolean = true,
        syncRpc: Boolean = false,
        syncTapPresets: Boolean = false
    ) {
        settingsRepository.updateSettings(mutate = mutate, syncTapPresets = syncTapPresets)
        if (syncRpc) {
            LocalRpcServer.syncWithSettings(appContext)
        }
        syncFromStorageAndSystem()
        if (notifyOverlay) {
            notifyOverlayRefresh()
        }
    }

    private fun notifyOverlayRefresh() {
        OverlayStateHub.bumpConfigVersion()
        if (OverlayStateHub.overlayVisible.value || OverlayStateHub.activeQuickTriggerPresetIds.value.isNotEmpty()) {
            OverlayService.startOrCommand(
                appContext,
                Intent(appContext, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_REFRESH_SETTINGS
                },
                allowBackgroundStart = false
            )
        }
    }

    private fun emitEffect(effect: MainUiEffect) {
        _effects.tryEmit(effect)
    }

    private fun showMessage(message: String) {
        emitEffect(MainUiEffect.ShowMessage(message))
    }

    private fun buildCallbacks(): MainScreenCallbacks = MainScreenCallbacks(
        onToggleOverlay = { handleToggleOverlay() },
        onGrantOverlay = { emitEffect(MainUiEffect.OpenOverlayPermissionSettings) },
        onGrantShizuku = { handleGrantShizuku() },
        onGrantRoot = { handleGrantRoot() },
        onGrantNotif = { emitEffect(MainUiEffect.RequestNotificationPermission) },
        onGrantBatteryOpt = { emitEffect(MainUiEffect.OpenBatteryOptimizationSettings) },
        onStartSelfCheck = { handleStartSelfCheck() },
        onConfirmSelfCheck = { handleConfirmSelfCheck() },
        onRollbackSelfCheck = { handleRollbackSelfCheck() },
        onReleaseNative = { handleReleaseNative() },
        onCleanupOrphans = { handleCleanupOrphans() },
        onRefreshCapabilities = { handleRefreshCapabilities() },
        onSelectTuningTier = { tier ->
            settingsRepository.applyTuningTier(tier)
            syncFromStorageAndSystem()
            notifyOverlayRefresh()
        },
        onResetTuningDefaults = {
            settingsRepository.resetTuningDefaults()
            syncFromStorageAndSystem()
            notifyOverlayRefresh()
            showMessage("已恢复默认参数")
        },
        onIntervalChange = { value, commit ->
            val clamped = value.coerceIn(ClickTarget.MIN_INTERVAL_MS, ClickTarget.MAX_INTERVAL_MS)
            _uiState.update {
                it.copy(
                    tuningTier = ClickGlobalSettings.TIER_CUSTOM,
                    intervalMs = clamped
                )
            }
            if (commit) {
                saveCurrentSettings(
                    mutate = {
                        it.copy(
                            tuningTier = ClickGlobalSettings.TIER_CUSTOM,
                            defaultIntervalMs = clamped,
                            customIntervalMs = clamped
                        )
                    },
                    syncTapPresets = true
                )
            }
        },
        onPressChange = { value, commit ->
            val clamped = value.coerceIn(ClickTarget.MIN_PRESS_MS, ClickTarget.MAX_PRESS_MS)
            _uiState.update {
                it.copy(
                    tuningTier = ClickGlobalSettings.TIER_CUSTOM,
                    pressDurationMs = clamped
                )
            }
            if (commit) {
                saveCurrentSettings(
                    mutate = {
                        it.copy(
                            tuningTier = ClickGlobalSettings.TIER_CUSTOM,
                            defaultPressDurationMs = clamped,
                            customPressDurationMs = clamped
                        )
                    },
                    syncTapPresets = true
                )
            }
        },
        onMicroJitterChange = { enabled ->
            saveCurrentSettings({ it.copy(defaultMicroJitter = enabled) })
        },
        onJitterRadiusChange = { radius, commit ->
            val clamped = radius.coerceIn(0f, 16f)
            _uiState.update { it.copy(jitterRadiusPx = clamped) }
            if (commit) {
                saveCurrentSettings({ it.copy(jitterRadiusPx = clamped) })
            }
        },
        onLockedAlphaChange = { alpha, commit ->
            val clamped = if (commit) {
                _uiState.value.lockedAnchorAlpha.coerceIn(
                    ClickGlobalSettings.MIN_LOCKED_ALPHA,
                    ClickGlobalSettings.MAX_LOCKED_ALPHA
                )
            } else {
                alpha.coerceIn(
                    ClickGlobalSettings.MIN_LOCKED_ALPHA,
                    ClickGlobalSettings.MAX_LOCKED_ALPHA
                )
            }
            _uiState.update { it.copy(lockedAnchorAlpha = clamped) }
            if (commit) {
                saveCurrentSettings({ it.copy(lockedAnchorAlpha = clamped) })
            }
        },
        onAnchorSizeScaleChange = { scale, commit ->
            val clamped = if (commit) {
                _uiState.value.anchorSizeScale.coerceIn(
                    ClickGlobalSettings.MIN_ANCHOR_SIZE_SCALE,
                    ClickGlobalSettings.MAX_ANCHOR_SIZE_SCALE
                )
            } else {
                scale.coerceIn(
                    ClickGlobalSettings.MIN_ANCHOR_SIZE_SCALE,
                    ClickGlobalSettings.MAX_ANCHOR_SIZE_SCALE
                )
            }
            _uiState.update { it.copy(anchorSizeScale = clamped) }
            if (commit) {
                saveCurrentSettings({ it.copy(anchorSizeScale = clamped) })
            }
        },
        onAutoLockChange = { enabled ->
            saveCurrentSettings({ it.copy(autoLockOnStart = enabled) })
        },
        onAutoCollapseChange = { enabled ->
            saveCurrentSettings({ it.copy(autoCollapseBar = enabled) })
        },
        onShowMacroTrajectoriesChange = { enabled ->
            saveCurrentSettings({ it.copy(showMacroTrajectories = enabled) }, notifyOverlay = true)
        },
        onSelectPreset = { presetId ->
            presetRepository.setActivePresetId(presetId)
            notifyOverlayRefresh()
            syncFromStorageAndSystem()
        },
        onCyclePreset = { delta ->
            if (presetRepository.cycleActivePreset(delta)) {
                notifyOverlayRefresh()
                syncFromStorageAndSystem()
            }
        },
        onCreatePreset = { name, copyCurrent ->
            presetRepository.createPreset(name, copyCurrent)
            notifyOverlayRefresh()
            syncFromStorageAndSystem()
        },
        onStartMacroRecording = { handleStartRecording(rawMacro = false) },
        onStartRawMacroRecording = { handleStartRecording(rawMacro = true) },
        onRenamePreset = { presetId, newName ->
            presetRepository.renamePreset(presetId, newName)
            notifyOverlayRefresh()
            syncFromStorageAndSystem()
        },
        onDeletePreset = { presetId ->
            val snap = presetRepository.deletePresetWithSnapshot(presetId)
            if (snap != null) {
                notifyOverlayRefresh()
                syncFromStorageAndSystem()
                emitEffect(MainUiEffect.ShowUndoDeletePresets(snap))
            }
        },
        onSetPresetExecutionMode = { presetId, mode ->
            presetRepository.setPresetExecutionMode(presetId, mode)
            notifyOverlayRefresh()
            syncFromStorageAndSystem()
        },
        onSetPresetLoopCount = { presetId, loopCount ->
            presetRepository.setPresetLoopCount(presetId, loopCount)
            notifyOverlayRefresh()
            syncFromStorageAndSystem()
        },
        onSetPresetGroup = { presetId, groupName ->
            if (presetRepository.setPresetGroup(presetId, groupName)) {
                notifyOverlayRefresh()
                syncFromStorageAndSystem()
                val label = groupName.trim().ifEmpty { "未分组" }
                showMessage("已移至分组「$label」")
            }
        },
        onSetOverlaySwitchGroup = { groupName ->
            val trimmed = groupName.trim()
            ClickConfigStore.setOverlaySwitchGroup(appContext, trimmed)
            if (trimmed.isNotEmpty()) {
                val allPresets = ClickConfigStore.loadPresets(appContext)
                val currentActiveId = ClickConfigStore.getActivePresetId(appContext)
                val currentActive = allPresets.firstOrNull { it.id == currentActiveId }
                val inGroupAndActive = currentActive != null &&
                    !currentActive.isFrozen &&
                    currentActive.groupName.trim() == trimmed
                if (!inGroupAndActive) {
                    val firstInGroup = allPresets.firstOrNull {
                        !it.isFrozen && it.groupName.trim() == trimmed
                    }
                    if (firstInGroup != null) {
                        presetRepository.setActivePresetId(firstInGroup.id)
                    }
                }
            }
            notifyOverlayRefresh()
            syncFromStorageAndSystem()
        },
        onRenamePresetGroup = { oldName, newName ->
            val count = presetRepository.renamePresetGroup(oldName, newName)
            if (count > 0) {
                if (ClickConfigStore.getOverlaySwitchGroup(appContext) == oldName.trim()) {
                    ClickConfigStore.setOverlaySwitchGroup(appContext, newName.trim())
                }
                notifyOverlayRefresh()
                syncFromStorageAndSystem()
                showMessage("已将分组重命名为「${newName.trim()}」")
            }
        },
        onDeletePresetGroup = { groupName ->
            val count = presetRepository.deletePresetGroup(groupName)
            if (count > 0) {
                if (ClickConfigStore.getOverlaySwitchGroup(appContext) == groupName.trim()) {
                    ClickConfigStore.setOverlaySwitchGroup(appContext, "")
                }
                notifyOverlayRefresh()
                syncFromStorageAndSystem()
                showMessage("已解散分组「$groupName」（$count 个方案移回未分组）")
            }
        },
        onApplyPresetSpeed = { presetId, speed ->
            val metrics = ShizukuController.getDisplayScreenMetrics(appContext)
            if (presetRepository.applySpeedToPreset(presetId, speed, metrics.widthPx, metrics.heightPx)) {
                notifyOverlayRefresh()
                syncFromStorageAndSystem()
                val rounded = kotlin.math.round(speed * 100f) / 100f
                val speedStr = if (kotlin.math.abs(rounded - rounded.toInt()) < 0.005f) {
                    "${rounded.toInt()}x"
                } else {
                    "${rounded.toString().trimEnd('0').trimEnd('.')}x"
                }
                showMessage(
                    if (kotlin.math.abs(rounded - 1.0f) < 0.01f) "已恢复原速播放 (1x)"
                    else "已将播放倍速设为 $speedStr"
                )
            }
        },
        onExportPresetJson = { preset ->
            val json = presetRepository.exportPresetToJson(preset)
            emitEffect(MainUiEffect.CopyToClipboard("方案「${preset.name}」JSON", json))
        },
        onImportPresetJson = { rawJson ->
            val metrics = ShizukuController.getDisplayScreenMetrics(appContext)
            val imported = presetRepository.importPresetFromJson(rawJson, metrics.widthPx, metrics.heightPx)
            if (imported != null) {
                notifyOverlayRefresh()
                syncFromStorageAndSystem()
                showMessage("成功导入方案「${imported.name}」")
            } else {
                showMessage("JSON 解析失败，请检查内容格式")
            }
        },
        onImportPresetScript = { rawScript ->
            val metrics = ShizukuController.getDisplayScreenMetrics(appContext)
            val imported = presetRepository.importPresetFromScript(rawScript, metrics.widthPx, metrics.heightPx)
            if (imported != null) {
                notifyOverlayRefresh()
                syncFromStorageAndSystem()
                showMessage("已通过脚本创建方案「${imported.name}」")
            } else {
                showMessage("脚本语法或 JSON 格式无效，请检查后重试")
            }
        },
        onExportAllPresetsJson = {
            val (count, json) = presetRepository.exportAllPresetsBundle()
            emitEffect(MainUiEffect.CopyToClipboard("全部 $count 个方案 JSON", json))
        },
        onBatchImportPresetsJson = { rawJson ->
            val metrics = ShizukuController.getDisplayScreenMetrics(appContext)
            val imported = presetRepository.batchImportPresetsFromJson(rawJson, metrics.widthPx, metrics.heightPx)
            if (imported.isNotEmpty()) {
                notifyOverlayRefresh()
                syncFromStorageAndSystem()
                showMessage("成功批量导入 ${imported.size} 个方案")
            } else {
                showMessage("批量 JSON 解析失败，请检查内容格式")
            }
        },
        onBatchDeletePresets = { presetIds ->
            val (deleted, snap) = presetRepository.batchDeletePresetsWithSnapshot(presetIds)
            if (deleted > 0 && snap != null) {
                notifyOverlayRefresh()
                syncFromStorageAndSystem()
                emitEffect(MainUiEffect.ShowUndoDeletePresets(snap))
            } else {
                showMessage("至少需要保留 1 个方案")
            }
        },
        onApplyPresetFreezeStates = { frozenIds ->
            val changed = presetRepository.applyPresetFreezeStates(frozenIds)
            if (changed > 0) {
                notifyOverlayRefresh()
                syncFromStorageAndSystem()
                showMessage("已更新方案冻结状态（共冻结 ${frozenIds.size} 个，悬浮窗切换时跳过）")
            }
        },
        onSavePresetTarget = { targetId, x, y, intervalMs, pressMs, jitter, enabled, actionType, endX, endY, swipeDur, repeatCount, refPresetId, subDurationMs, triggerTargetZone ->
            val metrics = ShizukuController.getDisplayScreenMetrics(appContext)
            presetRepository.savePresetTarget(
                existingId = targetId,
                x = x,
                y = y,
                intervalMs = intervalMs,
                pressMs = pressMs,
                jitter = jitter,
                enabled = enabled,
                actionType = actionType,
                endX = endX,
                endY = endY,
                swipeDurationMs = swipeDur,
                repeatCount = repeatCount,
                refPresetId = refPresetId,
                subDurationMs = subDurationMs,
                triggerTargetZone = triggerTargetZone,
                screenWidthPx = metrics.widthPx,
                screenHeightPx = metrics.heightPx
            )
            notifyOverlayRefresh()
            syncFromStorageAndSystem()
        },
        onTogglePresetTargetEnabled = { targetId, enabled ->
            val metrics = ShizukuController.getDisplayScreenMetrics(appContext)
            if (presetRepository.togglePresetTargetEnabled(targetId, enabled, metrics.widthPx, metrics.heightPx)) {
                notifyOverlayRefresh()
                syncFromStorageAndSystem()
            }
        },
        onDeletePresetTarget = { targetId ->
            val metrics = ShizukuController.getDisplayScreenMetrics(appContext)
            val record = presetRepository.deletePresetTarget(targetId, metrics.widthPx, metrics.heightPx)
            if (record != null) {
                notifyOverlayRefresh()
                syncFromStorageAndSystem()
                emitEffect(MainUiEffect.ShowUndoDeleteTarget(record))
            }
        },
        onThemeModeChange = { mode ->
            saveCurrentSettings({ it.copy(themeMode = mode) }, notifyOverlay = true)
        },
        onDynamicColorChange = { enabled ->
            saveCurrentSettings({ it.copy(dynamicColor = enabled) }, notifyOverlay = true)
        },
        onShowPresetQuickTrigger = { config -> handleShowPresetQuickTrigger(config) },
        onHidePresetQuickTrigger = { presetId ->
            OverlayService.startOrCommand(
                appContext,
                Intent(appContext, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_HIDE_QUICK_TRIGGER
                    putExtra(OverlayService.EXTRA_PRESET_ID, presetId)
                },
                allowBackgroundStart = false
            )
        },
        onLauncherIconModeChange = { mode ->
            emitEffect(MainUiEffect.SwitchLauncherIcon(mode))
        },
        onVolumeKeyToggleChange = { enabled ->
            saveCurrentSettings({ it.copy(volumeKeyToggleEnabled = enabled) }, notifyOverlay = false)
            viewModelScope.launch(Dispatchers.IO) {
                ShizukuController.setVolumeKeyControlEnabled(enabled)
            }
        },
        onTargetLongPressTriggerChange = { enabled ->
            val cur = settingsRepository.loadSettings()
            if (enabled && cur.targetTapTriggerEnabled) {
                showMessage("连点和长按仅可打开一个")
            } else {
                saveCurrentSettings(
                    mutate = { it.copy(targetLongPressTriggerEnabled = enabled) },
                    notifyOverlay = true
                )
            }
        },
        onTargetTapTriggerChange = { enabled ->
            val cur = settingsRepository.loadSettings()
            if (enabled && cur.targetLongPressTriggerEnabled) {
                showMessage("连点和长按仅可打开一个")
            } else {
                saveCurrentSettings(
                    mutate = { it.copy(targetTapTriggerEnabled = enabled) },
                    notifyOverlay = true
                )
            }
        },
        onRequestAddQuickTile = { emitEffect(MainUiEffect.RequestAddQuickTile) },
        onPreferredBackendChange = { backend ->
            saveCurrentSettings({ it.copy(preferredBackend = backend) }, notifyOverlay = false)
            viewModelScope.launch(Dispatchers.IO) {
                ShizukuController.setPreferredBackend(backend, reinitIfActive = false)
            }
            showMessage("下次启停将优先使用选定注入后端")
        },
        onRpcBridgeEnabledChange = { enabled ->
            saveCurrentSettings(
                mutate = { it.copy(rpcBridgeEnabled = enabled) },
                notifyOverlay = false,
                syncRpc = true
            )
            showMessage(
                if (enabled) "自动化 RPC 接口桥已开启 (127.0.0.1:${LocalRpcServer.RPC_PORT})"
                else "自动化 RPC 接口桥已关闭"
            )
        },
        onResetRpcToken = {
            val nextToken = settingsRepository.generateRpcToken()
            saveCurrentSettings(
                mutate = { it.copy(rpcToken = nextToken) },
                notifyOverlay = false,
                syncRpc = true
            )
            showMessage("已重置 Access Token")
        },
        onCopyText = { label, text ->
            emitEffect(MainUiEffect.CopyToClipboard(label, text))
        },
        onLogCaptureEnabledChange = { enabled ->
            saveCurrentSettings(
                mutate = { it.copy(logCaptureEnabled = enabled) },
                notifyOverlay = false
            )
            val settings = settingsRepository.loadSettings()
            AppLogStore.updateConfig(appContext, enabled, settings.logLevel)
            showMessage(if (enabled) "已开启日志捕获" else "已关闭日志捕获")
        },
        onLogLevelChange = { levelCode ->
            val safeCode = levelCode.coerceIn(0, 4)
            saveCurrentSettings(
                mutate = { it.copy(logLevel = safeCode) },
                notifyOverlay = false
            )
            val settings = settingsRepository.loadSettings()
            AppLogStore.updateConfig(appContext, settings.logCaptureEnabled, safeCode)
            showMessage("日志等级已设为 ${AppLogLevel.fromCode(safeCode).label}")
        },
        onHideOverlayFromCaptureChange = { enabled ->
            saveCurrentSettings(
                mutate = { it.copy(hideOverlayFromCapture = enabled) },
                notifyOverlay = true
            )
            val isRoot = _uiState.value.authMode == ClickGlobalSettings.AUTH_MODE_ROOT
            showMessage(
                when {
                    !enabled -> "已关闭录屏隐身"
                    isRoot -> "已开启录屏隐身：录屏与截屏将隐藏悬浮窗与锚点"
                    else -> "已开启录屏隐身（需连接 Root 通道生效）"
                }
            )
        },
        onCaptureDiagnosticSnapshot = { handleCaptureDiagnosticSnapshot() },
        onExportLogs = { entries ->
            val text = AppLogStore.exportText(entries)
            emitEffect(MainUiEffect.CopyToClipboard("诊断日志 (${entries.size}条)", text))
        },
        onCheckUpdate = { handleCheckUpdate() }
    )

    private fun handleToggleOverlay() {
        if (!Settings.canDrawOverlays(appContext)) {
            emitEffect(MainUiEffect.OpenOverlayPermissionSettings)
        } else if (OverlayStateHub.overlayVisible.value) {
            OverlayService.startOrCommand(
                appContext,
                Intent(appContext, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_STOP_OVERLAY
                },
                allowBackgroundStart = false
            )
        } else {
            OverlayService.startOrCommand(
                appContext,
                Intent(appContext, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_START_OVERLAY
                },
                allowBackgroundStart = true
            )
        }
    }

    private fun handleStartRecording(rawMacro: Boolean) {
        if (!Settings.canDrawOverlays(appContext)) {
            emitEffect(MainUiEffect.OpenOverlayPermissionSettings)
            showMessage(if (rawMacro) "请先授予悬浮窗权限以启用录宏控件" else "请先授予悬浮窗权限以启用录制控件")
        } else if (!ShizukuController.isServiceConnected()) {
            ShizukuController.evaluateShizukuState()
            showMessage("请先在主页初始化向导中完成 Root 或 Shizuku 授权")
        } else {
            OverlayService.startOrCommand(
                appContext,
                Intent(appContext, OverlayService::class.java).apply {
                    action = if (rawMacro) {
                        OverlayService.ACTION_START_RAW_RECORDING
                    } else {
                        OverlayService.ACTION_START_RECORDING
                    }
                },
                allowBackgroundStart = true
            )
            showMessage(
                if (rawMacro) "录宏控件已开启，切到目标画面后点「就绪」"
                else "录制控件已开启，切到目标画面后点「就绪」"
            )
        }
    }

    private fun handleShowPresetQuickTrigger(config: PresetQuickTriggerConfig) {
        if (!Settings.canDrawOverlays(appContext)) {
            emitEffect(MainUiEffect.OpenOverlayPermissionSettings)
            showMessage("请先授予悬浮窗权限")
        } else {
            OverlayService.startOrCommand(
                appContext,
                Intent(appContext, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_SHOW_QUICK_TRIGGER
                    putExtra(OverlayService.EXTRA_PRESET_ID, config.presetId)
                    putExtra(OverlayService.EXTRA_TRIGGER_SIZE_DP, config.sizeDp)
                    putExtra(OverlayService.EXTRA_TRIGGER_SHAPE, config.shapeMode)
                    putExtra(OverlayService.EXTRA_TRIGGER_NORM_X, config.normX)
                    putExtra(OverlayService.EXTRA_TRIGGER_NORM_Y, config.normY)
                },
                allowBackgroundStart = true
            )
        }
    }

    private fun handleGrantShizuku() {
        val ok = ShizukuController.activateShizukuModeAndRequestPermission()
        syncFromStorageAndSystem()
        if (!ok) {
            val msg = "未检测到 Shizuku 后台服务，请先打开 Shizuku 并启动"
            _uiState.update { it.copy(wizardNoticeMessage = msg) }
            AppLogStore.w("SHIZUKU", msg)
            showMessage(msg)
        } else {
            _uiState.update { it.copy(wizardNoticeMessage = null) }
        }
    }

    private fun handleGrantRoot() {
        viewModelScope.launch {
            val res = ShizukuController.requestRootAuthorizationAndConnect(grantPermissions = true)
            syncFromStorageAndSystem()
            if (res.success) {
                val settings = settingsRepository.loadSettings()
                val overlayOk = Settings.canDrawOverlays(appContext)
                val msg = when {
                    !overlayOk -> "Root 通道已连接，请开启悬浮窗权限"
                    !settings.selfCheckPassed -> "Root 授权成功，请继续完成 5 秒触控校准"
                    else -> "Root 通道 (UID 0) 已就绪"
                }
                _uiState.update { it.copy(wizardNoticeMessage = null) }
                AppLogStore.i("ROOT", msg)
                showMessage(msg)
            } else {
                _uiState.update { it.copy(wizardNoticeMessage = res.message) }
                AppLogStore.e("ROOT", res.message)
                showMessage(res.message)
            }
        }
    }

    private fun handleStartSelfCheck() {
        selfCheckJob?.cancel()
        _uiState.update {
            it.copy(
                selfCheckPassed = false,
                selfCheckStatusMessage = null,
                selfCheckStatusIsError = false,
                wizardNoticeMessage = null
            )
        }
        viewModelScope.launch {
            val rc = withContext(Dispatchers.IO) {
                ShizukuController.startSelfCheckGrab(SELF_CHECK_TIMEOUT_MS.toInt())
            }
            if (rc < 0) {
                val detail = ShizukuController.engineSnapshot.value.statusDetail
                val errMsg = buildString {
                    append("启动 5 秒校准失败（code=$rc）")
                    if (detail.isNotBlank()) {
                        append("：")
                        append(detail)
                    } else {
                        append("，请检查底层通道与设备节点")
                    }
                }
                _uiState.update {
                    it.copy(
                        selfCheckRemainingMs = 0L,
                        selfCheckStatusMessage = errMsg,
                        selfCheckStatusIsError = true
                    )
                }
                syncFromStorageAndSystem()
                showMessage(errMsg)
            } else {
                _uiState.update {
                    it.copy(
                        selfCheckRemainingMs = SELF_CHECK_TIMEOUT_MS,
                        selfCheckStatusMessage = null,
                        selfCheckStatusIsError = false
                    )
                }
                selfCheckJob = viewModelScope.launch {
                    val startMs = android.os.SystemClock.elapsedRealtime()
                    while (true) {
                        val elapsed = android.os.SystemClock.elapsedRealtime() - startMs
                        val remaining = (SELF_CHECK_TIMEOUT_MS - elapsed).coerceAtLeast(0L)
                        _uiState.update { it.copy(selfCheckRemainingMs = remaining) }
                        if (remaining <= 0L) break
                        delay(500L)
                    }
                    val timeoutMsg = "倒计时结束未点击确认，已自动安全恢复原触控"
                    _uiState.update {
                        it.copy(
                            selfCheckRemainingMs = 0L,
                            selfCheckPassed = false,
                            selfCheckStatusMessage = timeoutMsg,
                            selfCheckStatusIsError = false
                        )
                    }
                    withContext(Dispatchers.IO) {
                        ShizukuController.cancelSelfCheckAndUngrab()
                    }
                    syncFromStorageAndSystem()
                    showMessage(timeoutMsg)
                }
            }
        }
    }

    private fun handleConfirmSelfCheck() {
        selfCheckJob?.cancel()
        selfCheckJob = null
        _uiState.update { it.copy(selfCheckRemainingMs = 0L) }
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                ShizukuController.confirmSelfCheck()
            }
            syncFromStorageAndSystem()
            if (ok) {
                _uiState.update {
                    it.copy(
                        selfCheckStatusMessage = null,
                        selfCheckStatusIsError = false
                    )
                }
                showMessage("触控校准通过，零断触就绪")
            } else {
                val detail = ShizukuController.engineSnapshot.value.statusDetail
                val failMsg = if (detail.isNotBlank()) {
                    "校准确认失败：$detail"
                } else {
                    "校准确认失败（可能已超时恢复），请重新点击开始校准"
                }
                _uiState.update {
                    it.copy(
                        selfCheckStatusMessage = failMsg,
                        selfCheckStatusIsError = true
                    )
                }
                showMessage(failMsg)
            }
        }
    }

    private fun handleRollbackSelfCheck() {
        selfCheckJob?.cancel()
        selfCheckJob = null
        val msg = "已取消本次校准并恢复系统触控"
        _uiState.update {
            it.copy(
                selfCheckRemainingMs = 0L,
                selfCheckPassed = false,
                selfCheckStatusMessage = msg,
                selfCheckStatusIsError = false
            )
        }
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                ShizukuController.cancelSelfCheckAndUngrab()
            }
            syncFromStorageAndSystem()
        }
        showMessage(msg)
    }

    private fun handleReleaseNative() {
        selfCheckJob?.cancel()
        selfCheckJob = null
        _uiState.update { it.copy(selfCheckRemainingMs = 0L) }
        viewModelScope.launch(Dispatchers.IO) {
            ShizukuController.shutdownEngine()
        }
        showMessage("已释放底层硬件独占与槽位")
    }

    private fun handleCleanupOrphans() {
        viewModelScope.launch {
            val count = withContext(Dispatchers.IO) {
                ShizukuController.cleanupOrphanProcesses()
            }
            showMessage("已清理 $count 个异常残留进程")
        }
    }

    private fun handleRefreshCapabilities() {
        ShizukuController.evaluateShizukuState()
        ShizukuController.refreshCapabilitiesAsync()
        showMessage("正在重新探测硬件与权限")
    }

    private fun handleCaptureDiagnosticSnapshot() {
        val snap = ShizukuController.engineSnapshot.value
        val summary = buildString {
            appendLine("authMode=${_uiState.value.authMode}, connection=${ShizukuController.connectionState.value}")
            appendLine("engineMode=${snap.engineMode}, uid=${snap.uid}, pid=${snap.pid}")
            appendLine("touchNode=${snap.touchDeviceInfo}")
            appendLine("absRange=${snap.absRangeText}")
            appendLine("uinput=${snap.uinputWritable}(errno=${snap.uinputErrno}), uhid=${snap.uhidWritable}(errno=${snap.uhidErrno}), touch=${snap.touchDeviceReadable}(errno=${snap.touchErrno})")
            appendLine("status=${snap.statusDetail}")
            if (snap.nativeProbeError.isNotBlank()) {
                appendLine("nativeProbeError=${snap.nativeProbeError}")
            }
        }.trimEnd()
        AppLogStore.captureDiagnosticSnapshot(summary)
        showMessage("已采集当前环境与崩溃诊断快照")
    }

    private fun handleCheckUpdate() {
        if (_uiState.value.isCheckingUpdate) return
        _uiState.update { it.copy(isCheckingUpdate = true) }
        AppLogStore.i("UPDATE", "开始检查 GitHub Releases 更新 (当前 v${BuildConfig.VERSION_NAME})")
        viewModelScope.launch {
            try {
                val result = GitHubUpdateChecker.checkLatestRelease(BuildConfig.VERSION_NAME)
                result.onSuccess { release ->
                    if (release != null) {
                        AppLogStore.i("UPDATE", "发现新版本 ${release.tagName}")
                        emitEffect(MainUiEffect.DismissCurrentSnackbar)
                        _pendingUpdateRelease.value = release
                    } else {
                        AppLogStore.i("UPDATE", "当前已是最新版本 v${BuildConfig.VERSION_NAME}")
                        showMessage("当前已是最新版本 (v${BuildConfig.VERSION_NAME})")
                    }
                }.onFailure { err ->
                    val errMsg = err.message ?: "网络异常"
                    AppLogStore.e("UPDATE", "检查更新失败：$errMsg", throwable = err)
                    showMessage("检查更新失败：$errMsg")
                }
            } finally {
                _uiState.update { it.copy(isCheckingUpdate = false) }
            }
        }
    }

    override fun onCleared() {
        selfCheckJob?.cancel()
        slotPollingJob?.cancel()
        super.onCleared()
    }

    companion object {
        const val SELF_CHECK_TIMEOUT_MS = 5000L
    }
}
