package com.zerointerrupt.clicker.overlay

import android.content.Context
import android.os.Handler
import android.view.ViewConfiguration
import android.widget.Toast
import com.zerointerrupt.clicker.model.ActionType
import com.zerointerrupt.clicker.model.ClickConfigStore
import com.zerointerrupt.clicker.model.ClickGlobalSettings
import com.zerointerrupt.clicker.model.ClickPreset
import com.zerointerrupt.clicker.model.ClickTarget
import com.zerointerrupt.clicker.model.ExecutionMode
import com.zerointerrupt.clicker.shizuku.ShizukuController
import com.zerointerrupt.clicker.shizuku.TouchMuxUserService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Coordinates preset playback sessions (standard targets, raw macros, quick triggers),
 * native target-zone trigger arming/events, and engine synchronization for OverlayService.
 */
internal class MacroPlaybackController(
    private val context: Context,
    private val serviceScope: CoroutineScope,
    private val mainHandler: Handler,
    private val host: Host
) {
    interface Host {
        val targets: List<ClickTarget>
        val activeExecutionMode: ExecutionMode
        val activePresetLoopCount: Int
        val activePlaybackSpeed: Float
        val activeIsRawMacro: Boolean
        val activeRawMacroJson: String
        val normalOverlayAttached: Boolean
        val isLocked: Boolean
        val isOverlayFrozen: Boolean
        val isBarCollapsed: Boolean
        val isMacroRecordingActive: Boolean
        val isScreenInteractive: Boolean
        val quickTriggerManager: PresetTriggerOverlayManager?

        fun buildExpandedDisplayEntries(): List<ClickConfigStore.DisplayTargetEntry>
        fun getControlBarExcludeRect(): IntArray
        fun applyLockMode(locked: Boolean)
        fun refreshAnchorVisuals()
        fun refreshControlBarState()
        fun syncHybridTouchFeedbackState()
        fun scheduleAutoCollapse(delayMs: Long)
        fun cancelAutoCollapse()
        fun requestStopSelfIfIdle()
    }

    var isClicking: Boolean = false
        private set
    var clickingStartedByTargetHold: Boolean = false
        private set
    var runningQuickTriggerPresetId: String? = null
        private set
    var engineMode: Int = TouchMuxUserService.MODE_IDLE

    private var runSessionSeq: Long = 0L
    private var pendingAutoLockStartRunnable: Runnable? = null
    private var pendingQuickTriggerPresetId: String? = null
    private val clickEngineMutex = Mutex()

    private fun cancelPendingAutoLockStart() {
        pendingAutoLockStartRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingAutoLockStartRunnable = null
        pendingQuickTriggerPresetId = null
    }

    fun hasRunnablePayload(): Boolean {
        return if (host.activeIsRawMacro) {
            host.activeRawMacroJson.isNotBlank()
        } else {
            host.targets.any { it.enabled }
        }
    }

    fun togglePlayStop() {
        if (pendingAutoLockStartRunnable != null) {
            val wasQuickTriggerPending = pendingQuickTriggerPresetId != null
            cancelPendingAutoLockStart()
            if (!isClicking && !wasQuickTriggerPending) {
                host.refreshControlBarState()
                host.scheduleAutoCollapse(OverlayWindowManager.IDLE_COLLAPSE_DELAY_MS)
                return
            }
        }
        if (isClicking) {
            stopClicking()
            return
        }
        if (!host.isScreenInteractive) {
            return
        }
        clickingStartedByTargetHold = false
        if (!hasRunnablePayload()) {
            Toast.makeText(
                context,
                if (host.activeIsRawMacro) "当前录宏数据为空，请重新录宏" else "请至少启用一个手势锚点",
                Toast.LENGTH_SHORT
            ).show()
            host.scheduleAutoCollapse(OverlayWindowManager.IDLE_COLLAPSE_DELAY_MS)
            return
        }
        if (!ShizukuController.isServiceConnected()) {
            ShizukuController.evaluateShizukuState()
            Toast.makeText(context, "底层触控服务尚未连接，请在初始化向导中授权并连接", Toast.LENGTH_SHORT).show()
            host.scheduleAutoCollapse(OverlayWindowManager.IDLE_COLLAPSE_DELAY_MS)
            return
        }

        if (host.normalOverlayAttached && !host.isLocked) {
            val startTask = Runnable {
                pendingAutoLockStartRunnable = null
                pendingQuickTriggerPresetId = null
                if (!isClicking && host.isScreenInteractive) {
                    startClicking()
                }
            }
            pendingAutoLockStartRunnable = startTask
            pendingQuickTriggerPresetId = null
            host.applyLockMode(true)
            mainHandler.postDelayed(startTask, AUTO_LOCK_START_DELAY_MS)
        } else {
            startClicking()
        }
    }

    fun startClicking() {
        host.cancelAutoCollapse()
        val expectedSeq = ++runSessionSeq
        val snapshot = host.targets.map { it.copy() }
        val modeSnapshot = host.activeExecutionMode
        val loopSnapshot = host.activePresetLoopCount
        val speedSnapshot = host.activePlaybackSpeed
        val isRawSnapshot = host.activeIsRawMacro
        val rawJsonSnapshot = host.activeRawMacroJson
        isClicking = true
        OverlayStateHub.setClickingRunning(context, true)
        host.refreshAnchorVisuals()
        host.refreshControlBarState()

        serviceScope.launch(Dispatchers.IO) {
            val mode = clickEngineMutex.withLock {
                if (expectedSeq != runSessionSeq) return@withLock RUN_CANCELLED_SENTINEL
                if (isRawSnapshot) {
                    ShizukuController.startRawMacro(
                        rawMacroJson = rawJsonSnapshot,
                        loopCount = loopSnapshot,
                        speedMultiplier = speedSnapshot
                    )
                } else {
                    ShizukuController.startClicking(
                        targets = snapshot,
                        executionMode = modeSnapshot,
                        presetLoopCount = loopSnapshot,
                        playbackSpeed = speedSnapshot
                    )
                }
            }
            if (mode == RUN_CANCELLED_SENTINEL) return@launch
            withContext(Dispatchers.Main) {
                if (expectedSeq != runSessionSeq || !isClicking) return@withContext
                if (mode < 0) {
                    isClicking = false
                    clickingStartedByTargetHold = false
                    OverlayStateHub.setClickingRunning(context, false)
                    host.refreshAnchorVisuals()
                    host.refreshControlBarState()
                    Toast.makeText(
                        context,
                        if (mode == -4) "当前方案没有可执行的手势节点" else "启动连点失败 (code=$mode)，请检查底层授权状态",
                        Toast.LENGTH_SHORT
                    ).show()
                    host.scheduleAutoCollapse(OverlayWindowManager.IDLE_COLLAPSE_DELAY_MS)
                } else {
                    engineMode = mode
                    host.syncHybridTouchFeedbackState()
                    host.refreshControlBarState()
                    host.scheduleAutoCollapse(OverlayWindowManager.START_COLLAPSE_DELAY_MS)
                }
            }
        }
    }

    fun stopClicking() {
        cancelPendingAutoLockStart()
        clickingStartedByTargetHold = false
        runningQuickTriggerPresetId = null
        host.quickTriggerManager?.setRunningPreset(null)
        val stopSeq = ++runSessionSeq
        if (!isClicking) return
        host.cancelAutoCollapse()
        isClicking = false
        OverlayStateHub.setClickingRunning(context, false)
        host.refreshAnchorVisuals()
        host.refreshControlBarState()
        serviceScope.launch(Dispatchers.IO) {
            ShizukuController.stopClicking()
            clickEngineMutex.withLock {
                if (stopSeq == runSessionSeq && !isClicking) {
                    ShizukuController.stopClicking()
                }
            }
        }
        if (!host.isBarCollapsed) {
            host.scheduleAutoCollapse(OverlayWindowManager.IDLE_COLLAPSE_DELAY_MS)
        }
    }

    /**
     * Stops any active or pending playback immediately when the screen turns off / enters doze.
     * Returns true if a running or pending playback session was stopped.
     */
    fun onScreenOff(): Boolean {
        val hadActiveOrPending = isClicking || pendingAutoLockStartRunnable != null
        if (!hadActiveOrPending) return false
        stopClicking()
        return true
    }

    fun continueClickingAfterPresetSwitch(
        showToast: Boolean,
        switchIdx: Int = 0,
        switchTotal: Int = 1,
        presetName: String = ""
    ) {
        if (!hasRunnablePayload()) {
            stopClicking()
            if (showToast) {
                Toast.makeText(
                    context,
                    "切换方案 ${switchIdx + 1}/$switchTotal：$presetName（无启用节点，已停止）",
                    Toast.LENGTH_SHORT
                ).show()
            }
            return
        }
        if (!ShizukuController.isServiceConnected()) {
            stopClicking()
            Toast.makeText(context, "底层触控服务尚未连接，已停止运行", Toast.LENGTH_SHORT).show()
            return
        }
        if (showToast) {
            Toast.makeText(
                context,
                "切换方案 ${switchIdx + 1}/$switchTotal：$presetName · 无缝运行中",
                Toast.LENGTH_SHORT
            ).show()
        }
        if (host.normalOverlayAttached && !host.isLocked) {
            host.applyLockMode(true)
        }
        startClicking()
    }

    fun pushTargetsToServiceAsync() {
        if (runningQuickTriggerPresetId != null) return
        val snapshot = host.targets.map { it.copy() }
        val modeSnapshot = host.activeExecutionMode
        val loopSnapshot = host.activePresetLoopCount
        val speedSnapshot = host.activePlaybackSpeed
        serviceScope.launch(Dispatchers.IO) {
            ShizukuController.updateTargets(
                targets = snapshot,
                executionMode = modeSnapshot,
                presetLoopCount = loopSnapshot,
                playbackSpeed = speedSnapshot
            )
        }
    }

    fun pushDisplayGeometryAndTargetsAsync() {
        val clickingSnapshot = isClicking
        val quickPresetIdSnapshot = runningQuickTriggerPresetId
        val isRawActiveSnapshot = host.activeIsRawMacro
        val targetsSnapshot = host.targets.map { it.copy() }
        val modeSnapshot = host.activeExecutionMode
        val loopSnapshot = host.activePresetLoopCount
        val speedSnapshot = host.activePlaybackSpeed
        serviceScope.launch(Dispatchers.IO) {
            ShizukuController.updateDisplayMetrics()
            if (!clickingSnapshot) return@launch
            if (quickPresetIdSnapshot != null) {
                val quickPreset = ClickConfigStore.loadPresets(context)
                    .firstOrNull { it.id == quickPresetIdSnapshot }
                if (quickPreset != null && !quickPreset.isRawMacro) {
                    val metrics = ShizukuController.getDisplayScreenMetrics(context)
                    val remapped = quickPreset.targets.map { t ->
                        t.copy().apply { remapToScreen(metrics.widthPx, metrics.heightPx) }
                    }
                    ShizukuController.updateTargets(
                        targets = remapped,
                        executionMode = quickPreset.executionMode,
                        presetLoopCount = quickPreset.presetLoopCount,
                        playbackSpeed = quickPreset.playbackSpeed
                    )
                }
            } else if (!isRawActiveSnapshot) {
                ShizukuController.updateTargets(
                    targets = targetsSnapshot,
                    executionMode = modeSnapshot,
                    presetLoopCount = loopSnapshot,
                    playbackSpeed = speedSnapshot
                )
            }
        }
    }

    fun handleQuickTriggerTap(presetId: String) {
        if (pendingAutoLockStartRunnable != null && pendingQuickTriggerPresetId == presetId) {
            cancelPendingAutoLockStart()
            host.quickTriggerManager?.setRunningPreset(null)
            host.refreshControlBarState()
            return
        }
        if (isClicking && runningQuickTriggerPresetId == presetId) {
            stopClicking()
            return
        }
        if (!host.isScreenInteractive) {
            return
        }
        val preset = ClickConfigStore.loadPresets(context).firstOrNull { it.id == presetId }
        if (preset == null) {
            host.quickTriggerManager?.hide(presetId)
            handleQuickTriggerDestroyed(presetId)
            return
        }
        val hasPayload = if (preset.isRawMacro) {
            preset.rawMacroJson.isNotBlank()
        } else {
            preset.targets.any { it.enabled }
        }
        if (!hasPayload) {
            Toast.makeText(context, "方案「${preset.name}」暂无可执行步骤", Toast.LENGTH_SHORT).show()
            return
        }
        if (!ShizukuController.isServiceConnected()) {
            ShizukuController.evaluateShizukuState()
            Toast.makeText(context, "底层触控服务尚未连接，请先完成初始化", Toast.LENGTH_SHORT).show()
            return
        }
        cancelPendingAutoLockStart()
        if (isClicking) {
            stopClicking()
        }
        if (host.normalOverlayAttached && !host.isLocked) {
            // Must lock normal overlay anchors before injecting touches; otherwise unlocked
            // touchable AnchorPointView windows intercept high-frequency clicks and spam
            // WindowManager with tune-panel add/remove calls until the UI thread freezes.
            val startTask = Runnable {
                pendingAutoLockStartRunnable = null
                pendingQuickTriggerPresetId = null
                if (!isClicking &&
                    host.isScreenInteractive &&
                    host.quickTriggerManager?.activePresetIds()?.contains(preset.id) == true
                ) {
                    val freshMetrics = ShizukuController.getDisplayScreenMetrics(context)
                    val freshPreset = ClickConfigStore.loadPresets(context)
                        .firstOrNull { it.id == preset.id } ?: preset
                    startQuickTriggerPreset(freshPreset, freshMetrics.widthPx, freshMetrics.heightPx)
                }
            }
            pendingAutoLockStartRunnable = startTask
            pendingQuickTriggerPresetId = preset.id
            host.applyLockMode(true)
            mainHandler.postDelayed(startTask, AUTO_LOCK_START_DELAY_MS)
        } else {
            val metrics = ShizukuController.getDisplayScreenMetrics(context)
            startQuickTriggerPreset(preset, metrics.widthPx, metrics.heightPx)
        }
    }

    fun handleQuickTriggerDestroyed(presetId: String) {
        if (pendingQuickTriggerPresetId == presetId) {
            cancelPendingAutoLockStart()
        }
        if (runningQuickTriggerPresetId == presetId) {
            stopClicking()
        }
        OverlayStateHub.setActiveQuickTriggerPresetIds(
            host.quickTriggerManager?.activePresetIds().orEmpty()
        )
        host.requestStopSelfIfIdle()
    }

    fun clearQuickTriggerRunningState() {
        cancelPendingAutoLockStart()
        runningQuickTriggerPresetId = null
    }

    fun onEmergencyUngrab() {
        cancelPendingAutoLockStart()
        isClicking = false
        runningQuickTriggerPresetId = null
        host.quickTriggerManager?.setRunningPreset(null)
        clickingStartedByTargetHold = false
        OverlayStateHub.setClickingRunning(context, false)
        if (host.normalOverlayAttached) {
            host.applyLockMode(false)
        }
        host.refreshAnchorVisuals()
        host.refreshControlBarState()
        Toast.makeText(
            context,
            "检测到长按音量减 3 秒，已紧急释放触控独占",
            Toast.LENGTH_LONG
        ).show()
    }

    fun onClickingCompleted() {
        if (isClicking) {
            isClicking = false
            runningQuickTriggerPresetId = null
            host.quickTriggerManager?.setRunningPreset(null)
            clickingStartedByTargetHold = false
            OverlayStateHub.setClickingRunning(context, false)
            host.refreshAnchorVisuals()
            host.refreshControlBarState()
            host.scheduleAutoCollapse(OverlayWindowManager.IDLE_COLLAPSE_DELAY_MS)
            Toast.makeText(
                context,
                "方案执行已完成",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    fun handleTargetTriggerEvent(eventType: Int) {
        val settings = ClickConfigStore.loadSettings(context)
        when (eventType) {
            TouchMuxUserService.TARGET_EVENT_NATIVE_HOLD_STARTED,
            TouchMuxUserService.TARGET_EVENT_NATIVE_TAP_STARTED -> {
                val isHold = eventType == TouchMuxUserService.TARGET_EVENT_NATIVE_HOLD_STARTED
                val allowed = if (isHold) settings.targetLongPressTriggerEnabled else settings.targetTapTriggerEnabled
                if (!allowed ||
                    !host.isScreenInteractive ||
                    !host.normalOverlayAttached ||
                    !host.isLocked ||
                    host.isOverlayFrozen ||
                    host.activeIsRawMacro ||
                    host.isMacroRecordingActive
                ) {
                    stopClicking()
                    return
                }
                cancelPendingAutoLockStart()
                host.cancelAutoCollapse()
                runSessionSeq++
                clickingStartedByTargetHold = isHold
                if (!isClicking) {
                    isClicking = true
                    OverlayStateHub.setClickingRunning(context, true)
                    host.refreshAnchorVisuals()
                    host.refreshControlBarState()
                    host.scheduleAutoCollapse(OverlayWindowManager.START_COLLAPSE_DELAY_MS)
                }
            }
            TouchMuxUserService.TARGET_EVENT_NATIVE_HOLD_STOPPED,
            TouchMuxUserService.TARGET_EVENT_NATIVE_TAP_STOPPED -> {
                cancelPendingAutoLockStart()
                clickingStartedByTargetHold = false
                runSessionSeq++
                if (isClicking) {
                    host.cancelAutoCollapse()
                    isClicking = false
                    OverlayStateHub.setClickingRunning(context, false)
                    host.refreshAnchorVisuals()
                    host.refreshControlBarState()
                    if (!host.isBarCollapsed) {
                        host.scheduleAutoCollapse(OverlayWindowManager.IDLE_COLLAPSE_DELAY_MS)
                    }
                }
            }
            TouchMuxUserService.TARGET_EVENT_TAP -> {
                if (!settings.targetTapTriggerEnabled ||
                    !host.isScreenInteractive ||
                    !host.normalOverlayAttached ||
                    !host.isLocked ||
                    host.activeIsRawMacro ||
                    host.isMacroRecordingActive
                ) {
                    return
                }
                clickingStartedByTargetHold = false
                togglePlayStop()
            }
            TouchMuxUserService.TARGET_EVENT_HOLD_START -> {
                if (!settings.targetLongPressTriggerEnabled ||
                    !host.isScreenInteractive ||
                    !host.normalOverlayAttached ||
                    !host.isLocked ||
                    host.activeIsRawMacro ||
                    host.isMacroRecordingActive
                ) {
                    return
                }
                if (isClicking || pendingAutoLockStartRunnable != null) return
                if (!hasRunnablePayload()) {
                    Toast.makeText(context, "请至少启用一个手势锚点", Toast.LENGTH_SHORT).show()
                    return
                }
                if (!ShizukuController.isServiceConnected()) {
                    ShizukuController.evaluateShizukuState()
                    Toast.makeText(context, "底层触控服务尚未连接，请在初始化向导中授权并连接", Toast.LENGTH_SHORT).show()
                    return
                }
                clickingStartedByTargetHold = true
                startClicking()
            }
            TouchMuxUserService.TARGET_EVENT_HOLD_END -> {
                if (!clickingStartedByTargetHold) return
                clickingStartedByTargetHold = false
                if (isClicking || pendingAutoLockStartRunnable != null) {
                    stopClicking()
                }
            }
        }
    }

    fun syncTargetTriggerConfig(preArmNative: Boolean = false) {
        val settings = ClickConfigStore.loadSettings(context)
        val mode = if (host.normalOverlayAttached &&
            host.isLocked &&
            !host.isOverlayFrozen &&
            !host.activeIsRawMacro &&
            !host.isMacroRecordingActive
        ) {
            settings.targetTriggerMode
        } else {
            ClickGlobalSettings.TARGET_TRIGGER_OFF
        }
        if (mode == ClickGlobalSettings.TARGET_TRIGGER_OFF) {
            ShizukuController.clearTargetTriggerConfigAsync()
            return
        }

        val zones = host.buildExpandedDisplayEntries()
            .map { it.target }
            .filter {
                it.enabled &&
                    it.triggerTargetZone &&
                    (it.actionType == ActionType.TAP || it.actionType == ActionType.HOLD)
            }
        if (zones.isEmpty()) {
            ShizukuController.clearTargetTriggerConfigAsync()
            return
        }

        val density = context.resources.displayMetrics.density
        val zoneRadiusPx = 32f * density
        val xs = FloatArray(zones.size) { zones[it].x }
        val ys = FloatArray(zones.size) { zones[it].y }
        val rs = FloatArray(zones.size) { zoneRadiusPx }

        val exclude = host.getControlBarExcludeRect()
        val slopPx = maxOf(
            ViewConfiguration.get(context).scaledTouchSlop.toFloat(),
            32f * density
        )

        val targetsSnapshot = host.targets.map { it.copy() }
        val modeSnapshot = host.activeExecutionMode
        val loopSnapshot = host.activePresetLoopCount
        val hasEnabledPayload = targetsSnapshot.any { it.enabled }
        val skipTargetPreload = isClicking ||
            pendingAutoLockStartRunnable != null ||
            runningQuickTriggerPresetId != null

        serviceScope.launch(Dispatchers.IO) {
            if (preArmNative && !skipTargetPreload) {
                val snap = ShizukuController.engineSnapshot.value
                if (settings.selfCheckPassed &&
                    settings.preferredBackend != ClickGlobalSettings.BACKEND_FALLBACK &&
                    snap.touchDeviceReadable &&
                    (snap.uinputWritable || snap.uhidWritable || snap.fallbackReady)
                ) {
                    ShizukuController.ensureNativeIfVerified()
                }
            }
            if (hasEnabledPayload && !skipTargetPreload) {
                clickEngineMutex.withLock {
                    if (!isClicking &&
                        runningQuickTriggerPresetId == null &&
                        pendingAutoLockStartRunnable == null
                    ) {
                        ShizukuController.updateTargets(
                            targets = targetsSnapshot,
                            executionMode = modeSnapshot,
                            presetLoopCount = loopSnapshot
                        )
                    }
                }
            }
            ShizukuController.setTargetTriggerConfig(
                mode = mode,
                zoneXs = xs,
                zoneYs = ys,
                zoneRadii = rs,
                excludeLeft = exclude[0],
                excludeTop = exclude[1],
                excludeRight = exclude[2],
                excludeBottom = exclude[3],
                touchSlopPx = slopPx
            )
        }
    }

    private fun startQuickTriggerPreset(preset: ClickPreset, screenW: Int, screenH: Int) {
        host.cancelAutoCollapse()
        val expectedSeq = ++runSessionSeq
        val snapshot = preset.targets.map { t -> t.copy().apply { remapToScreen(screenW, screenH) } }
        val modeSnapshot = preset.executionMode
        val loopSnapshot = preset.presetLoopCount
        val speedSnapshot = preset.playbackSpeed
        val isRawSnapshot = preset.isRawMacro
        val rawJsonSnapshot = preset.rawMacroJson

        runningQuickTriggerPresetId = preset.id
        isClicking = true
        host.quickTriggerManager?.setRunningPreset(preset.id)
        OverlayStateHub.setClickingRunning(context, true)
        host.refreshAnchorVisuals()
        host.refreshControlBarState()

        serviceScope.launch(Dispatchers.IO) {
            val mode = clickEngineMutex.withLock {
                if (expectedSeq != runSessionSeq) return@withLock RUN_CANCELLED_SENTINEL
                if (isRawSnapshot) {
                    ShizukuController.startRawMacro(
                        rawMacroJson = rawJsonSnapshot,
                        loopCount = loopSnapshot,
                        speedMultiplier = speedSnapshot
                    )
                } else {
                    ShizukuController.startClicking(
                        targets = snapshot,
                        executionMode = modeSnapshot,
                        presetLoopCount = loopSnapshot,
                        playbackSpeed = speedSnapshot
                    )
                }
            }
            if (mode == RUN_CANCELLED_SENTINEL) return@launch
            withContext(Dispatchers.Main) {
                if (expectedSeq != runSessionSeq || !isClicking) return@withContext
                if (mode < 0) {
                    isClicking = false
                    runningQuickTriggerPresetId = null
                    host.quickTriggerManager?.setRunningPreset(null)
                    OverlayStateHub.setClickingRunning(context, false)
                    host.refreshAnchorVisuals()
                    host.refreshControlBarState()
                    Toast.makeText(
                        context,
                        "启动方案失败 (code=$mode)",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    engineMode = mode
                    host.syncHybridTouchFeedbackState()
                    host.refreshControlBarState()
                }
            }
        }
    }

    companion object {
        private const val RUN_CANCELLED_SENTINEL = -9999
        private const val AUTO_LOCK_START_DELAY_MS = 40L
    }
}
