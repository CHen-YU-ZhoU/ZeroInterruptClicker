package com.zerointerrupt.clicker.overlay

import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.database.ContentObserver
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.service.quicksettings.TileService
import android.view.Display
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.zerointerrupt.clicker.QuickTileService
import com.zerointerrupt.clicker.R
import com.zerointerrupt.clicker.model.ActionType
import com.zerointerrupt.clicker.model.ClickConfigStore
import com.zerointerrupt.clicker.model.ClickGlobalSettings
import com.zerointerrupt.clicker.model.ClickTarget
import com.zerointerrupt.clicker.model.ExecutionMode
import com.zerointerrupt.clicker.model.PresetQuickTriggerConfig
import com.zerointerrupt.clicker.shizuku.ShizukuConnectionState
import com.zerointerrupt.clicker.shizuku.ShizukuController
import com.zerointerrupt.clicker.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object OverlayStateHub {
    private val _overlayVisible = MutableStateFlow(false)
    val overlayVisible: StateFlow<Boolean> = _overlayVisible.asStateFlow()

    private val _clickingRunning = MutableStateFlow(false)
    val clickingRunning: StateFlow<Boolean> = _clickingRunning.asStateFlow()

    private val _configVersion = MutableStateFlow(0L)
    val configVersion: StateFlow<Long> = _configVersion.asStateFlow()

    private val _activeQuickTriggerPresetIds = MutableStateFlow<Set<String>>(emptySet())
    val activeQuickTriggerPresetIds: StateFlow<Set<String>> = _activeQuickTriggerPresetIds.asStateFlow()

    internal fun setOverlayVisible(context: Context, visible: Boolean) {
        _overlayVisible.value = visible
        requestQuickTileUpdate(context)
    }

    internal fun setClickingRunning(context: Context, running: Boolean) {
        _clickingRunning.value = running
        requestQuickTileUpdate(context)
    }

    internal fun setActiveQuickTriggerPresetIds(ids: Set<String>) {
        _activeQuickTriggerPresetIds.value = ids
    }

    internal fun bumpConfigVersion() {
        _configVersion.value = _configVersion.value + 1L
    }

    fun requestQuickTileUpdate(context: Context) {
        try {
            TileService.requestListeningState(
                context.applicationContext,
                ComponentName(context.applicationContext, QuickTileService::class.java)
            )
        } catch (_: Throwable) {
        }
    }
}

/**
 * Foreground overlay service orchestrating OverlayWindowManager, AnchorManager,
 * MacroPlaybackController, MacroRecordOverlay, and PresetTriggerOverlayManager.
 */
class OverlayService : Service(), ControlBarView.Listener {

    private lateinit var windowManager: WindowManager
    private lateinit var displayManager: DisplayManager
    private lateinit var themeColors: OverlayThemeColors
    private lateinit var overlayWindowManager: OverlayWindowManager
    private lateinit var anchorManager: AnchorManager
    private lateinit var playbackController: MacroPlaybackController

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var removeForegroundRunnable: Runnable? = null

    private var macroRecordOverlay: MacroRecordOverlay? = null
    private var quickTriggerManager: PresetTriggerOverlayManager? = null
    private var normalOverlayAttached: Boolean = false
    private var isOverlayFrozen: Boolean = false
    private var resumeOverlayAfterRecord: Boolean = false

    private var activePresetId: String = ""
    private var activeExecutionMode: ExecutionMode = ExecutionMode.CONCURRENT
    private var activePresetLoopCount: Int = 0
    private var activePlaybackSpeed: Float = 1.0f
    private var activeIsRawMacro: Boolean = false
    private var activeRawMacroJson: String = ""
    private var lastAutoLockOnStart: Boolean = true

    private var engineCollectJob: Job? = null
    private var connectionCollectJob: Job? = null
    private var volumeToggleJob: Job? = null
    private var targetTriggerJob: Job? = null
    private var emergencyUngrabJob: Job? = null
    private var clickingCompletedJob: Job? = null
    private var hybridTouchPointsJob: Job? = null

    private val showTouchesObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            anchorManager.refreshSystemShowTouchesSetting()
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                onScreenGeometryChanged()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        themeColors = OverlayThemeColors.resolve(this)

        val initialSettings = ClickConfigStore.loadSettings(this)
        lastAutoLockOnStart = initialSettings.autoLockOnStart

        overlayWindowManager = OverlayWindowManager(
            context = this,
            windowManager = windowManager,
            mainHandler = mainHandler,
            barListener = this,
            host = object : OverlayWindowManager.Host {
                override var themeColors: OverlayThemeColors
                    get() = this@OverlayService.themeColors
                    set(value) { this@OverlayService.themeColors = value }
                override val isClicking: Boolean get() = playbackController.isClicking
                override val isLocked: Boolean get() = anchorManager.isLocked
                override val isOverlayFrozen: Boolean get() = this@OverlayService.isOverlayFrozen
                override val engineMode: Int get() = playbackController.engineMode
                override val activePresetId: String get() = this@OverlayService.activePresetId
                override var activeExecutionMode: ExecutionMode
                    get() = this@OverlayService.activeExecutionMode
                    set(value) { this@OverlayService.activeExecutionMode = value }
                override val targets: MutableList<ClickTarget> get() = anchorManager.targets
                override var selectedTargetId: Int
                    get() = anchorManager.selectedTargetId
                    set(value) { anchorManager.selectedTargetId = value }

                override fun onControlBarLayoutChanged() {
                    playbackController.syncTargetTriggerConfig()
                }

                override fun onDragDismissOverlay() {
                    dismissNormalOverlay()
                }

                override fun onTargetActionTypeChanged(target: ClickTarget) {
                    anchorManager.attachSingleAnchor(target)
                    persistCurrentTargets()
                    anchorManager.refreshAnchorVisuals()
                    overlayWindowManager.bringControlBarToFrontIfNeeded()
                    if (playbackController.isClicking) {
                        playbackController.pushTargetsToServiceAsync()
                    }
                }

                override fun onExecutionModeChanged(mode: ExecutionMode) {
                    activeExecutionMode = mode
                    ClickConfigStore.setPresetExecutionMode(this@OverlayService, activePresetId, mode)
                    if (mode == ExecutionMode.SEQUENTIAL) {
                        for (t in anchorManager.targets) if (t.repeatCount == 0) t.repeatCount = 1
                    } else {
                        for (t in anchorManager.targets) if (t.actionType != ActionType.SUB_PRESET && t.repeatCount == 1) t.repeatCount = 0
                    }
                    OverlayStateHub.bumpConfigVersion()
                    if (playbackController.isClicking) {
                        playbackController.pushTargetsToServiceAsync()
                    }
                }

                override fun onTargetParamsChanged(refreshVisuals: Boolean) {
                    persistCurrentTargets()
                    if (refreshVisuals) {
                        anchorManager.refreshAnchorVisuals()
                    }
                    if (playbackController.isClicking) {
                        playbackController.pushTargetsToServiceAsync()
                    }
                }
            }
        )

        anchorManager = AnchorManager(
            context = this,
            windowManager = windowManager,
            windowHelper = overlayWindowManager,
            host = object : AnchorManager.Host {
                override val isClicking: Boolean get() = playbackController.isClicking
                override val engineMode: Int get() = playbackController.engineMode
                override val normalOverlayAttached: Boolean get() = this@OverlayService.normalOverlayAttached
                override val activeExecutionMode: ExecutionMode get() = this@OverlayService.activeExecutionMode

                override fun onAnchorDragFinished(targetId: Int) {
                    playbackController.syncTargetTriggerConfig()
                    if (playbackController.isClicking) {
                        playbackController.pushTargetsToServiceAsync()
                    }
                }

                override fun onAnchorTapped(targetId: Int) {
                    overlayWindowManager.showOrUpdateTunePanel(forceShow = true)
                }

                override fun onLockModeChanged(locked: Boolean) {
                    overlayWindowManager.refreshControlBarState()
                    playbackController.syncTargetTriggerConfig(preArmNative = locked)
                }

                override fun persistCurrentTargets() {
                    this@OverlayService.persistCurrentTargets()
                }
            }
        ).apply {
            lockedAlpha = initialSettings.lockedAnchorAlpha
                .coerceIn(ClickGlobalSettings.MIN_LOCKED_ALPHA, ClickGlobalSettings.MAX_LOCKED_ALPHA)
            anchorSizeScale = initialSettings.anchorSizeScale
                .coerceIn(ClickGlobalSettings.MIN_ANCHOR_SIZE_SCALE, ClickGlobalSettings.MAX_ANCHOR_SIZE_SCALE)
            showMacroTrajectoriesPref = initialSettings.showMacroTrajectories
        }

        playbackController = MacroPlaybackController(
            context = this,
            serviceScope = serviceScope,
            mainHandler = mainHandler,
            host = object : MacroPlaybackController.Host {
                override val targets: List<ClickTarget> get() = anchorManager.targets
                override val activeExecutionMode: ExecutionMode get() = this@OverlayService.activeExecutionMode
                override val activePresetLoopCount: Int get() = this@OverlayService.activePresetLoopCount
                override val activePlaybackSpeed: Float get() = this@OverlayService.activePlaybackSpeed
                override val activeIsRawMacro: Boolean get() = this@OverlayService.activeIsRawMacro
                override val activeRawMacroJson: String get() = this@OverlayService.activeRawMacroJson
                override val normalOverlayAttached: Boolean get() = this@OverlayService.normalOverlayAttached
                override val isLocked: Boolean get() = anchorManager.isLocked
                override val isOverlayFrozen: Boolean get() = this@OverlayService.isOverlayFrozen
                override val isBarCollapsed: Boolean get() = overlayWindowManager.isBarCollapsed
                override val isMacroRecordingActive: Boolean get() = macroRecordOverlay?.isActive() == true
                override val quickTriggerManager: PresetTriggerOverlayManager? get() = this@OverlayService.quickTriggerManager

                override fun buildExpandedDisplayEntries(): List<ClickConfigStore.DisplayTargetEntry> =
                    anchorManager.buildExpandedDisplayEntries()

                override fun getControlBarExcludeRect(): IntArray =
                    overlayWindowManager.getControlBarExcludeRect()

                override fun applyLockMode(locked: Boolean) {
                    anchorManager.applyLockMode(locked)
                }

                override fun refreshAnchorVisuals() {
                    anchorManager.refreshAnchorVisuals()
                }

                override fun refreshControlBarState() {
                    overlayWindowManager.refreshControlBarState()
                }

                override fun syncHybridTouchFeedbackState() {
                    anchorManager.syncHybridTouchFeedbackState()
                }

                override fun scheduleAutoCollapse(delayMs: Long) {
                    overlayWindowManager.scheduleAutoCollapse(delayMs)
                }

                override fun cancelAutoCollapse() {
                    overlayWindowManager.cancelAutoCollapse()
                }

                override fun requestStopSelfIfIdle() {
                    if (!normalOverlayAttached && macroRecordOverlay == null && quickTriggerManager?.hasAny() != true) {
                        stopSelf()
                    }
                }
            }
        )

        ShizukuController.initialize(this)
        quickTriggerManager = PresetTriggerOverlayManager(
            context = this,
            windowManager = windowManager,
            colors = themeColors,
            onTapPreset = { presetId -> playbackController.handleQuickTriggerTap(presetId) },
            onDestroyedPreset = { presetId -> playbackController.handleQuickTriggerDestroyed(presetId) }
        )
        startForegroundWithNotification()
        displayManager.registerDisplayListener(displayListener, null)
        anchorManager.refreshSystemShowTouchesSetting()
        try {
            contentResolver.registerContentObserver(
                Settings.System.getUriFor("show_touches"),
                false,
                showTouchesObserver
            )
        } catch (_: Throwable) {
        }

        observeShizukuStreams()
    }

    private fun observeShizukuStreams() {
        engineCollectJob = serviceScope.launch {
            ShizukuController.engineSnapshot.collect { snap ->
                playbackController.engineMode = snap.engineMode
                anchorManager.syncHybridTouchFeedbackState()
                overlayWindowManager.refreshControlBarState()
            }
        }

        connectionCollectJob = serviceScope.launch {
            ShizukuController.connectionState.collect { state ->
                if (state == ShizukuConnectionState.CONNECTED) {
                    anchorManager.syncHybridTouchFeedbackState(forcePush = true)
                    if (normalOverlayAttached) {
                        playbackController.syncTargetTriggerConfig(preArmNative = true)
                    }
                }
            }
        }

        hybridTouchPointsJob = serviceScope.launch {
            ShizukuController.hybridTouchPoints.collect { frame ->
                anchorManager.updateHybridTouchPoints(frame.pointerIds, frame.xs, frame.ys)
            }
        }

        volumeToggleJob = serviceScope.launch {
            ShizukuController.volumeKeyToggleEvents.collect {
                if (ClickConfigStore.loadSettings(this@OverlayService).volumeKeyToggleEnabled) {
                    onTogglePlayStop()
                }
            }
        }

        targetTriggerJob = serviceScope.launch {
            ShizukuController.targetTriggerEvents.collect { eventType ->
                playbackController.handleTargetTriggerEvent(eventType)
            }
        }

        emergencyUngrabJob = serviceScope.launch {
            ShizukuController.emergencyUngrabEvents.collect {
                playbackController.onEmergencyUngrab()
            }
        }

        clickingCompletedJob = serviceScope.launch {
            ShizukuController.clickingCompletedEvents.collect {
                playbackController.onClickingCompleted()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Re-satisfy the Android startForegroundService() contract on every non-stopping command:
        // in Root mode the service removes its persistent foreground notification after creation
        // while staying alive, so subsequent startForegroundService() calls skip onCreate().
        val act = intent?.action
        if (act != ACTION_STOP_OVERLAY && act != ACTION_HIDE_QUICK_TRIGGER) {
            startForegroundWithNotification()
        }
        when (act) {
            ACTION_STOP_OVERLAY -> {
                macroRecordOverlay?.dismissAll()
                macroRecordOverlay = null
                if (quickTriggerManager?.hasAny() == true) {
                    if (playbackController.runningQuickTriggerPresetId == null) {
                        playbackController.stopClicking()
                    }
                    detachNormalOverlayOnly()
                } else {
                    playbackController.stopClicking()
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_SHOW_QUICK_TRIGGER -> {
                val presetId = intent.getStringExtra(EXTRA_PRESET_ID).orEmpty()
                val preset = ClickConfigStore.loadPresets(this).firstOrNull { it.id == presetId }
                if (preset != null) {
                    val fallback = ClickConfigStore.loadQuickTriggerConfig(this, presetId)
                    val cfg = PresetQuickTriggerConfig(
                        presetId = presetId,
                        sizeDp = intent.getIntExtra(EXTRA_TRIGGER_SIZE_DP, fallback.sizeDp),
                        shapeMode = intent.getIntExtra(EXTRA_TRIGGER_SHAPE, fallback.shapeMode),
                        normX = intent.getFloatExtra(EXTRA_TRIGGER_NORM_X, fallback.normX),
                        normY = intent.getFloatExtra(EXTRA_TRIGGER_NORM_Y, fallback.normY)
                    )
                    ClickConfigStore.saveQuickTriggerConfig(this, cfg)
                    quickTriggerManager?.showOrUpdate(preset, cfg)
                    OverlayStateHub.setActiveQuickTriggerPresetIds(
                        quickTriggerManager?.activePresetIds().orEmpty()
                    )
                } else if (!normalOverlayAttached && macroRecordOverlay == null && quickTriggerManager?.hasAny() != true) {
                    stopSelf()
                }
            }
            ACTION_HIDE_QUICK_TRIGGER -> {
                val presetId = intent.getStringExtra(EXTRA_PRESET_ID).orEmpty()
                if (presetId.isNotBlank()) {
                    quickTriggerManager?.hide(presetId)
                    playbackController.handleQuickTriggerDestroyed(presetId)
                }
            }
            ACTION_START_RECORDING -> {
                enterRecordingMode(rawMacroMode = false)
            }
            ACTION_START_RAW_RECORDING -> {
                enterRecordingMode(rawMacroMode = true)
            }
            ACTION_STOP_CLICKING, ACTION_RPC_STOP -> {
                ensureNormalOverlayAttached()
                playbackController.stopClicking()
            }
            ACTION_RPC_START -> {
                ensureNormalOverlayAttached()
                if (!playbackController.isClicking) {
                    onTogglePlayStop()
                }
            }
            ACTION_RPC_SWITCH_PRESET -> {
                ensureNormalOverlayAttached()
                val targetId = intent.getStringExtra(EXTRA_PRESET_ID).orEmpty()
                val targetName = intent.getStringExtra(EXTRA_PRESET_NAME).orEmpty()
                val presets = ClickConfigStore.loadPresets(this)
                val match = when {
                    targetId.isNotBlank() -> presets.firstOrNull { it.id == targetId }
                    targetName.isNotBlank() -> presets.firstOrNull { it.name == targetName }
                    else -> null
                }
                if (match != null) {
                    val wasClicking = playbackController.isClicking
                    ClickConfigStore.setActivePresetId(this, match.id)
                    replaceTargetsWithActivePreset()
                    OverlayStateHub.bumpConfigVersion()
                    if (wasClicking) {
                        playbackController.continueClickingAfterPresetSwitch(showToast = false)
                    }
                }
            }
            ACTION_REFRESH_SETTINGS -> handleRefreshSettings()
            else -> {
                if (macroRecordOverlay?.isActive() == true) {
                    macroRecordOverlay?.dismissAll()
                    macroRecordOverlay = null
                }
                ensureNormalOverlayAttached()
            }
        }
        return START_STICKY
    }

    private fun handleRefreshSettings() {
        val settings = ClickConfigStore.loadSettings(this)
        themeColors = OverlayThemeColors.resolve(this)
        overlayWindowManager.applyThemeColors(themeColors)
        macroRecordOverlay?.updateTheme(themeColors)
        quickTriggerManager?.updateTheme(themeColors)
        quickTriggerManager?.syncPresetsAndGeometry(ClickConfigStore.loadPresets(this))
        OverlayStateHub.setActiveQuickTriggerPresetIds(
            quickTriggerManager?.activePresetIds().orEmpty()
        )
        anchorManager.lockedAlpha = settings.lockedAnchorAlpha.coerceIn(
            ClickGlobalSettings.MIN_LOCKED_ALPHA,
            ClickGlobalSettings.MAX_LOCKED_ALPHA
        )
        val nextAnchorScale = settings.anchorSizeScale.coerceIn(
            ClickGlobalSettings.MIN_ANCHOR_SIZE_SCALE,
            ClickGlobalSettings.MAX_ANCHOR_SIZE_SCALE
        )
        val anchorScaleChanged = kotlin.math.abs(nextAnchorScale - anchorManager.anchorSizeScale) >= 0.005f
        anchorManager.anchorSizeScale = nextAnchorScale
        anchorManager.showMacroTrajectoriesPref = settings.showMacroTrajectories
        if (normalOverlayAttached) {
            if (settings.autoLockOnStart && !lastAutoLockOnStart && !anchorManager.isLocked) {
                anchorManager.applyLockMode(true)
            }
            lastAutoLockOnStart = settings.autoLockOnStart
            reloadTargetSettingsFromStore()
            if (anchorManager.shouldHideCurrentMacroOverlay()) {
                anchorManager.removeAllAnchorWindows()
            } else if (!anchorManager.isLocked) {
                anchorManager.attachAllAnchors()
                if (anchorScaleChanged) {
                    anchorManager.refreshAnchorSizes()
                }
            }
            anchorManager.syncSwipeConnectorLayer()
            if (overlayWindowManager.tunePanelView != null) {
                overlayWindowManager.showOrUpdateTunePanel(forceShow = true)
            }
            anchorManager.refreshLockedAlphasIfNeeded()
            overlayWindowManager.refreshControlBarState()
            if (settings.autoCollapseBar) {
                overlayWindowManager.scheduleAutoCollapse(OverlayWindowManager.IDLE_COLLAPSE_DELAY_MS)
            } else {
                overlayWindowManager.cancelAutoCollapse()
            }
            playbackController.syncTargetTriggerConfig(preArmNative = true)
        } else {
            lastAutoLockOnStart = settings.autoLockOnStart
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        themeColors = OverlayThemeColors.resolve(this)
        overlayWindowManager.applyThemeColors(themeColors)
        macroRecordOverlay?.updateTheme(themeColors)
        quickTriggerManager?.updateTheme(themeColors)
        quickTriggerManager?.syncPresetsAndGeometry(ClickConfigStore.loadPresets(this))
        onScreenGeometryChanged()
        if (overlayWindowManager.tunePanelView != null) {
            overlayWindowManager.showOrUpdateTunePanel(forceShow = true)
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        macroRecordOverlay?.dismissAll()
        macroRecordOverlay = null
        quickTriggerManager?.dismissAll()
        quickTriggerManager = null
        playbackController.clearQuickTriggerRunningState()
        OverlayStateHub.setActiveQuickTriggerPresetIds(emptySet())
        overlayWindowManager.cancelBarSprings()
        displayManager.unregisterDisplayListener(displayListener)
        try {
            contentResolver.unregisterContentObserver(showTouchesObserver)
        } catch (_: Throwable) {
        }
        ShizukuController.setHybridTouchFeedbackEnabled(false)
        engineCollectJob?.cancel()
        connectionCollectJob?.cancel()
        volumeToggleJob?.cancel()
        targetTriggerJob?.cancel()
        emergencyUngrabJob?.cancel()
        clickingCompletedJob?.cancel()
        hybridTouchPointsJob?.cancel()
        playbackController.stopClicking()
        overlayWindowManager.dismissTunePanel()
        anchorManager.removeAllAnchorWindows()
        anchorManager.removeSwipeConnectorLayer()
        overlayWindowManager.removeControlBar()
        normalOverlayAttached = false
        OverlayStateHub.setClickingRunning(this, false)
        OverlayStateHub.setOverlayVisible(this, false)
        ShizukuController.releaseOverlayEngineAsync(
            shouldReleaseHardware = {
                !OverlayStateHub.overlayVisible.value &&
                    OverlayStateHub.activeQuickTriggerPresetIds.value.isEmpty()
            }
        )
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundWithNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(channel)
        }

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopClickIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, OverlayService::class.java).apply { action = ACTION_STOP_CLICKING },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val exitOverlayIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, OverlayService::class.java).apply { action = ACTION_STOP_OVERLAY },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_touch_app)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .addAction(R.drawable.ic_stop, getString(R.string.action_stop_clicking), stopClickIntent)
            .addAction(R.drawable.ic_close, getString(R.string.action_exit_overlay), exitOverlayIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        // Root 通道下不需要前台通知常驻：先满足 startForegroundService() 的 5s 契约后立即移除常驻通知
        removeForegroundRunnable?.let { mainHandler.removeCallbacks(it) }
        removeForegroundRunnable = null
        if (ClickConfigStore.loadSettings(this).authMode == ClickGlobalSettings.AUTH_MODE_ROOT) {
            val task = Runnable {
                removeForegroundRunnable = null
                try {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    nm.cancel(NOTIFICATION_ID)
                } catch (_: Throwable) {
                }
            }
            removeForegroundRunnable = task
            mainHandler.post(task)
        }
    }

    private fun loadInitialTargets() {
        val preset = ClickConfigStore.getActivePreset(this)
        activePresetId = preset.id
        activeExecutionMode = preset.executionMode
        activePresetLoopCount = preset.presetLoopCount
        activePlaybackSpeed = preset.playbackSpeed
        activeIsRawMacro = preset.isRawMacro
        activeRawMacroJson = preset.rawMacroJson
        val createdDefault = anchorManager.loadTargetsFromPreset(preset, ensureDefaultWhenEmpty = true)
        if (createdDefault) {
            persistCurrentTargets()
        }
    }

    private fun reloadTargetSettingsFromStore() {
        val preset = ClickConfigStore.getActivePreset(this)
        val metrics = ShizukuController.getDisplayScreenMetrics(this)
        val stored = preset.targets.map { t -> t.copy().also { it.remapToScreen(metrics.widthPx, metrics.heightPx) } }
        val currentSig = anchorManager.targets.map {
            listOf(it.id, it.x, it.y, it.intervalMs, it.pressDurationMs, it.microJitter, it.enabled, it.actionType, it.endX, it.endY, it.swipeDurationMs, it.repeatCount, it.refPresetId, it.subDurationMs, it.triggerTargetZone)
        }
        val storedSig = stored.map {
            listOf(it.id, it.x, it.y, it.intervalMs, it.pressDurationMs, it.microJitter, it.enabled, it.actionType, it.endX, it.endY, it.swipeDurationMs, it.repeatCount, it.refPresetId, it.subDurationMs, it.triggerTargetZone)
        }
        val presetSwitched = activePresetId != preset.id
        val rawChanged = activeIsRawMacro != preset.isRawMacro || activeRawMacroJson != preset.rawMacroJson
        val speedChanged = kotlin.math.abs(activePlaybackSpeed - preset.playbackSpeed) > 0.001f
        if (presetSwitched ||
            rawChanged ||
            speedChanged ||
            activeExecutionMode != preset.executionMode ||
            activePresetLoopCount != preset.presetLoopCount ||
            currentSig != storedSig
        ) {
            val wasClicking = playbackController.isClicking
            replaceTargetsWithActivePreset()
            if (wasClicking) {
                if (presetSwitched || activeIsRawMacro || rawChanged || speedChanged) {
                    playbackController.continueClickingAfterPresetSwitch(showToast = false)
                } else if (anchorManager.targets.any { it.enabled }) {
                    playbackController.pushTargetsToServiceAsync()
                } else {
                    playbackController.stopClicking()
                }
            }
        }
    }

    private fun replaceTargetsWithActivePreset() {
        val preset = ClickConfigStore.getActivePreset(this)
        activePresetId = preset.id
        activeExecutionMode = preset.executionMode
        activePresetLoopCount = preset.presetLoopCount
        activePlaybackSpeed = preset.playbackSpeed
        activeIsRawMacro = preset.isRawMacro
        activeRawMacroJson = preset.rawMacroJson
        overlayWindowManager.dismissTunePanel()
        anchorManager.removeAllAnchorWindows()
        anchorManager.loadTargetsFromPreset(preset, ensureDefaultWhenEmpty = false)
        anchorManager.syncSwipeConnectorLayer()
        anchorManager.attachAllAnchors()
        overlayWindowManager.refreshControlBarState()
        playbackController.syncTargetTriggerConfig()
    }

    private fun persistCurrentTargets() {
        ClickConfigStore.saveTargets(this, anchorManager.targets)
        OverlayStateHub.bumpConfigVersion()
    }

    private fun detachNormalOverlayOnly() {
        overlayWindowManager.cancelAutoCollapse()
        overlayWindowManager.dismissTunePanel()
        anchorManager.removeAllAnchorWindows()
        anchorManager.removeSwipeConnectorLayer()
        overlayWindowManager.removeControlBar()
        normalOverlayAttached = false
        OverlayStateHub.setOverlayVisible(this, false)
    }

    private fun ensureNormalOverlayAttached() {
        if (normalOverlayAttached) return
        normalOverlayAttached = true
        val settings = ClickConfigStore.loadSettings(this)
        anchorManager.isLocked = settings.autoLockOnStart
        lastAutoLockOnStart = settings.autoLockOnStart
        anchorManager.showMacroTrajectoriesPref = settings.showMacroTrajectories
        loadInitialTargets()
        anchorManager.syncSwipeConnectorLayer()
        anchorManager.attachAllAnchors()
        overlayWindowManager.attachControlBar()
        OverlayStateHub.setOverlayVisible(this, true)
        playbackController.syncTargetTriggerConfig(preArmNative = true)
        overlayWindowManager.scheduleAutoCollapse(OverlayWindowManager.IDLE_COLLAPSE_DELAY_MS)
    }

    private fun enterRecordingMode(rawMacroMode: Boolean = false) {
        if (macroRecordOverlay?.isActive() == true) return
        if (!ShizukuController.isServiceConnected()) {
            ShizukuController.evaluateShizukuState()
            Toast.makeText(this, "请先在初始化向导中连接 Root 或 Shizuku 服务", Toast.LENGTH_SHORT).show()
            if (!normalOverlayAttached) {
                stopSelf()
            }
            return
        }
        if (playbackController.isClicking) {
            playbackController.stopClicking()
        }
        ShizukuController.clearTargetTriggerConfigAsync()
        overlayWindowManager.cancelAutoCollapse()
        resumeOverlayAfterRecord = normalOverlayAttached
        if (normalOverlayAttached) {
            overlayWindowManager.dismissTunePanel()
            anchorManager.removeAllAnchorWindows()
            anchorManager.removeSwipeConnectorLayer()
            overlayWindowManager.removeControlBar()
            normalOverlayAttached = false
        }

        val controller = MacroRecordOverlay(
            context = this,
            windowManager = windowManager,
            scope = serviceScope,
            colors = themeColors,
            rawMacroMode = rawMacroMode,
            onFinished = { saved, openPresetsTab ->
                macroRecordOverlay = null
                if (saved) {
                    OverlayStateHub.bumpConfigVersion()
                }
                if (resumeOverlayAfterRecord) {
                    resumeOverlayAfterRecord = false
                    ensureNormalOverlayAttached()
                    replaceTargetsWithActivePreset()
                }
                if (openPresetsTab) {
                    openAppPresetsTab(stopAfterLaunch = !normalOverlayAttached)
                } else if (!normalOverlayAttached) {
                    stopSelf()
                }
            }
        )
        macroRecordOverlay = controller
        controller.start()
    }

    private fun openAppPresetsTab(stopAfterLaunch: Boolean) {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            putExtra(MainActivity.EXTRA_OPEN_TAB, "PRESETS")
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val options = ActivityOptions.makeBasic().apply {
                    setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    )
                }
                val pi = PendingIntent.getActivity(
                    this,
                    REQUEST_CODE_OPEN_PRESETS,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                pi.send(this, 0, null, null, null, null, options.toBundle())
            } else {
                startActivity(intent)
            }
        } catch (_: Throwable) {
            try {
                startActivity(intent)
            } catch (_: Throwable) {
            }
        }

        serviceScope.launch {
            delay(180L)
            if (!MainActivity.isResumedInForeground) {
                withContext(Dispatchers.IO) {
                    ShizukuController.launchActivityViaShell(
                        packageName = packageName,
                        className = MainActivity::class.java.name,
                        openTab = "PRESETS"
                    )
                }
            }
            if (stopAfterLaunch && !normalOverlayAttached && macroRecordOverlay == null) {
                stopSelf()
            }
        }
    }

    private fun onScreenGeometryChanged() {
        val metrics = ShizukuController.getDisplayScreenMetrics(this)
        overlayWindowManager.onScreenGeometryChanged(metrics.widthPx, metrics.heightPx)
        anchorManager.remapAndUpdateAnchors(metrics.widthPx, metrics.heightPx)
        playbackController.syncTargetTriggerConfig()
        playbackController.pushDisplayGeometryAndTargetsAsync()
    }

    // ---- ControlBarView.Listener ----

    override fun onSwitchPreset() {
        val presets = ClickConfigStore.loadPresets(this)
        val groupFilter = ClickConfigStore.getOverlaySwitchGroup(this)
        val switchable = ClickConfigStore.getSwitchablePresets(this, presets)
        val active = ClickConfigStore.getActivePreset(this)
        if (switchable.isEmpty()) {
            val emptyMsg = if (groupFilter.isNotEmpty()) {
                "分组「$groupFilter」内暂无可切换的未冻结方案"
            } else {
                "全部方案均已冻结，请在方案页右上角 ⋮ 菜单中解冻"
            }
            Toast.makeText(this, emptyMsg, Toast.LENGTH_SHORT).show()
            overlayWindowManager.scheduleAutoCollapse(OverlayWindowManager.IDLE_COLLAPSE_DELAY_MS)
            return
        }
        if (switchable.size == 1 && switchable[0].id == active.id) {
            val msg = if (groupFilter.isNotEmpty()) {
                "分组「$groupFilter」内仅 1 个未冻结方案「${active.name}」"
            } else {
                val frozenCount = (presets.size - 1).coerceAtLeast(0)
                if (frozenCount > 0) {
                    "当前仅 1 个未冻结方案「${active.name}」（其余 $frozenCount 个已冻结跳过）"
                } else {
                    "当前仅 1 个方案「${active.name}」，可在主界面新增方案"
                }
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            overlayWindowManager.scheduleAutoCollapse(OverlayWindowManager.IDLE_COLLAPSE_DELAY_MS)
            return
        }
        val wasClicking = playbackController.isClicking
        val (newIdx, total, nextPreset) = ClickConfigStore.switchToNextPreset(this)
        replaceTargetsWithActivePreset()
        OverlayStateHub.bumpConfigVersion()
        if (wasClicking) {
            playbackController.continueClickingAfterPresetSwitch(
                showToast = true,
                switchIdx = newIdx,
                switchTotal = total,
                presetName = nextPreset.name
            )
        } else {
            val countLabel = if (nextPreset.isRawMacro) "录宏" else "${anchorManager.targets.size} 点"
            Toast.makeText(
                this,
                "切换方案 ${newIdx + 1}/$total：${nextPreset.name} ($countLabel)",
                Toast.LENGTH_SHORT
            ).show()
            overlayWindowManager.scheduleAutoCollapse(OverlayWindowManager.IDLE_COLLAPSE_DELAY_MS)
        }
    }

    override fun onToggleToolsExpanded() {
        overlayWindowManager.toggleToolsExpanded()
    }

    override fun onCollapseRequested() {
        overlayWindowManager.collapseControlBar()
    }

    override fun onExpandRequested() {
        overlayWindowManager.expandControlBar()
    }

    override fun onDragStart() {
        overlayWindowManager.onDragStart()
    }

    override fun onDragMove(newLpX: Int, newLpY: Int, prevArmed: Boolean): Boolean =
        overlayWindowManager.onDragMove(newLpX, newLpY, prevArmed)

    override fun onDragEnd(shouldDestroy: Boolean) {
        overlayWindowManager.onDragEnd(shouldDestroy)
    }

    override fun onTogglePlayStop() {
        if (isOverlayFrozen) {
            Toast.makeText(this, "悬浮窗已冻结，请先点击雪花键解冻", Toast.LENGTH_SHORT).show()
            overlayWindowManager.scheduleAutoCollapse(OverlayWindowManager.IDLE_COLLAPSE_DELAY_MS)
            return
        }
        playbackController.togglePlayStop()
    }

    override fun onAddTarget() {
        if (activeIsRawMacro) {
            Toast.makeText(this, "原始录宏方案不支持手动增删锚点", Toast.LENGTH_SHORT).show()
            overlayWindowManager.scheduleAutoCollapse(OverlayWindowManager.IDLE_COLLAPSE_DELAY_MS)
            return
        }
        if (playbackController.isClicking) {
            playbackController.stopClicking()
        }
        if (anchorManager.isLocked) {
            anchorManager.applyLockMode(false)
        }
        anchorManager.addDefaultTarget()
        if (overlayWindowManager.tunePanelView != null) {
            overlayWindowManager.showOrUpdateTunePanel(forceShow = true)
        } else {
            overlayWindowManager.scheduleAutoCollapse(OverlayWindowManager.IDLE_COLLAPSE_DELAY_MS)
        }
    }

    override fun onRemoveTarget() {
        if (activeIsRawMacro) {
            Toast.makeText(this, "原始录宏方案不支持手动增删锚点", Toast.LENGTH_SHORT).show()
            overlayWindowManager.scheduleAutoCollapse(OverlayWindowManager.IDLE_COLLAPSE_DELAY_MS)
            return
        }
        if (anchorManager.targets.isEmpty()) return
        if (playbackController.isClicking) {
            playbackController.stopClicking()
        }
        anchorManager.removeSelectedOrLastTarget()
        playbackController.syncTargetTriggerConfig()
        if (anchorManager.targets.isEmpty()) {
            overlayWindowManager.dismissTunePanel()
            overlayWindowManager.scheduleAutoCollapse(OverlayWindowManager.IDLE_COLLAPSE_DELAY_MS)
        } else if (overlayWindowManager.tunePanelView != null) {
            overlayWindowManager.showOrUpdateTunePanel(forceShow = true)
        } else {
            overlayWindowManager.scheduleAutoCollapse(OverlayWindowManager.IDLE_COLLAPSE_DELAY_MS)
        }
    }

    override fun onToggleLockEdit() {
        if (playbackController.isClicking && anchorManager.isLocked) {
            playbackController.stopClicking()
        }
        anchorManager.applyLockMode(!anchorManager.isLocked)
        overlayWindowManager.scheduleAutoCollapse(OverlayWindowManager.IDLE_COLLAPSE_DELAY_MS)
    }

    override fun onToggleFreeze() {
        isOverlayFrozen = !isOverlayFrozen
        if (isOverlayFrozen && playbackController.isClicking) {
            playbackController.stopClicking()
        }
        playbackController.syncTargetTriggerConfig()
        overlayWindowManager.refreshControlBarState()
        Toast.makeText(
            this,
            if (isOverlayFrozen) "悬浮窗已冻结：触发已屏蔽" else "悬浮窗已解冻",
            Toast.LENGTH_SHORT
        ).show()
        overlayWindowManager.scheduleAutoCollapse(OverlayWindowManager.IDLE_COLLAPSE_DELAY_MS)
    }

    private fun dismissNormalOverlay() {
        overlayWindowManager.cancelAutoCollapse()
        macroRecordOverlay?.dismissAll()
        macroRecordOverlay = null
        if (quickTriggerManager?.hasAny() == true) {
            if (playbackController.runningQuickTriggerPresetId == null) {
                playbackController.stopClicking()
            }
            detachNormalOverlayOnly()
        } else {
            playbackController.stopClicking()
            stopSelf()
        }
    }

    companion object {
        const val ACTION_START_OVERLAY = "com.zerointerrupt.clicker.ACTION_START_OVERLAY"
        const val ACTION_START_RECORDING = "com.zerointerrupt.clicker.ACTION_START_RECORDING"
        const val ACTION_START_RAW_RECORDING = "com.zerointerrupt.clicker.ACTION_START_RAW_RECORDING"
        const val ACTION_STOP_OVERLAY = "com.zerointerrupt.clicker.ACTION_STOP_OVERLAY"
        const val ACTION_STOP_CLICKING = "com.zerointerrupt.clicker.ACTION_STOP_CLICKING"
        const val ACTION_REFRESH_SETTINGS = "com.zerointerrupt.clicker.ACTION_REFRESH_SETTINGS"
        const val ACTION_RPC_START = "com.zerointerrupt.clicker.ACTION_RPC_START"
        const val ACTION_RPC_STOP = "com.zerointerrupt.clicker.ACTION_RPC_STOP"
        const val ACTION_RPC_SWITCH_PRESET = "com.zerointerrupt.clicker.ACTION_RPC_SWITCH_PRESET"
        const val ACTION_SHOW_QUICK_TRIGGER = "com.zerointerrupt.clicker.ACTION_SHOW_QUICK_TRIGGER"
        const val ACTION_HIDE_QUICK_TRIGGER = "com.zerointerrupt.clicker.ACTION_HIDE_QUICK_TRIGGER"

        const val EXTRA_PRESET_ID = "preset_id"
        const val EXTRA_PRESET_NAME = "preset_name"
        const val EXTRA_TRIGGER_SIZE_DP = "trigger_size_dp"
        const val EXTRA_TRIGGER_SHAPE = "trigger_shape"
        const val EXTRA_TRIGGER_NORM_X = "trigger_norm_x"
        const val EXTRA_TRIGGER_NORM_Y = "trigger_norm_y"

        private const val CHANNEL_ID = "zero_interrupt_overlay_channel"
        private const val NOTIFICATION_ID = 2001
        private const val REQUEST_CODE_OPEN_PRESETS = 2002
    }
}
