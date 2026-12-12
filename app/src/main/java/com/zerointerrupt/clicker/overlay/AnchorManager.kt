package com.zerointerrupt.clicker.overlay

import android.content.Context
import android.provider.Settings
import android.view.WindowManager
import com.zerointerrupt.clicker.model.ActionType
import com.zerointerrupt.clicker.model.ClickConfigStore
import com.zerointerrupt.clicker.model.ClickGlobalSettings
import com.zerointerrupt.clicker.model.ClickPreset
import com.zerointerrupt.clicker.model.ClickTarget
import com.zerointerrupt.clicker.model.ExecutionMode
import com.zerointerrupt.clicker.shizuku.ShizukuController
import com.zerointerrupt.clicker.shizuku.TouchMuxUserService
import kotlin.math.roundToInt

/**
 * Manages interactive per-target AnchorPointView windows, swipe/trajectory connector overlay,
 * hybrid touch-feedback dots, locked-mode pass-through transitions, and rotation coordinate remapping.
 */
internal class AnchorManager(
    private val context: Context,
    private val windowManager: WindowManager,
    private val windowHelper: OverlayWindowManager,
    private val host: Host
) {
    interface Host {
        val isClicking: Boolean
        val engineMode: Int
        val normalOverlayAttached: Boolean
        val activeExecutionMode: ExecutionMode

        fun onAnchorDragFinished(targetId: Int)
        fun onAnchorTapped(targetId: Int)
        fun onLockModeChanged(locked: Boolean)
        fun persistCurrentTargets()
        fun onSwipeConnectorLayerAttached()
        fun onAnchorTouchEnded()
    }

    val targets = mutableListOf<ClickTarget>()
    var selectedTargetId: Int = -1
    var nextTargetId: Int = 1

    var lockedAlpha: Float = ClickGlobalSettings.DEFAULT_LOCKED_ALPHA
    var anchorSizeScale: Float = ClickGlobalSettings.DEFAULT_ANCHOR_SIZE_SCALE
    var showMacroTrajectoriesPref: Boolean = true
    var isLocked: Boolean = false

    private val anchorViews = LinkedHashMap<Int, AnchorPointView>()
    private val anchorLps = LinkedHashMap<Int, WindowManager.LayoutParams>()
    private val endAnchorViews = LinkedHashMap<Int, AnchorPointView>()
    private val endAnchorLps = LinkedHashMap<Int, WindowManager.LayoutParams>()

    private var swipeConnectorView: SwipeConnectorOverlayView? = null
    private var swipeConnectorLp: WindowManager.LayoutParams? = null

    private var systemShowTouchesEnabled: Boolean = false
    private var hybridTouchFeedbackActive: Boolean = false

    fun shouldHideCurrentMacroOverlay(): Boolean = !showMacroTrajectoriesPref

    fun refreshSystemShowTouchesSetting() {
        systemShowTouchesEnabled = try {
            Settings.System.getInt(context.contentResolver, "show_touches", 0) != 0
        } catch (_: Throwable) {
            false
        }
        syncHybridTouchFeedbackState()
    }

    fun syncHybridTouchFeedbackState(forcePush: Boolean = false) {
        val nextActive = systemShowTouchesEnabled &&
            (host.engineMode == TouchMuxUserService.MODE_HYBRID_EVDEV_INJECT)
        val changed = (nextActive != hybridTouchFeedbackActive)
        hybridTouchFeedbackActive = nextActive
        if (changed || forcePush) {
            ShizukuController.setHybridTouchFeedbackEnabled(nextActive)
        }
        if (!nextActive) {
            swipeConnectorView?.clearHybridTouchSpots()
        }
        if (changed && host.normalOverlayAttached) {
            syncSwipeConnectorLayer()
        }
    }

    fun updateHybridTouchPoints(pointerIds: IntArray, xs: FloatArray, ys: FloatArray) {
        if (!hybridTouchFeedbackActive) return
        if (swipeConnectorView == null && host.normalOverlayAttached) {
            syncSwipeConnectorLayer()
        }
        swipeConnectorView?.updateHybridTouchPoints(pointerIds, xs, ys)
    }

    fun loadTargetsFromPreset(preset: ClickPreset, ensureDefaultWhenEmpty: Boolean): Boolean {
        val metrics = ShizukuController.getDisplayScreenMetrics(context)
        targets.clear()
        preset.targets.forEach { t ->
            val copy = t.copy()
            copy.remapToScreen(metrics.widthPx, metrics.heightPx)
            targets.add(copy)
        }
        var createdDefault = false
        if (ensureDefaultWhenEmpty && targets.isEmpty() && !preset.isRawMacro) {
            val settings = ClickConfigStore.loadSettings(context)
            val created = ClickTarget(
                id = 1,
                index = 1,
                x = metrics.widthPx * 0.5f,
                y = metrics.heightPx * 0.5f,
                intervalMs = settings.defaultIntervalMs,
                pressDurationMs = settings.defaultPressDurationMs,
                microJitter = settings.defaultMicroJitter,
                enabled = true,
                repeatCount = ClickTarget.defaultRepeatFor(preset.executionMode)
            )
            created.setStartPixel(metrics.widthPx * 0.5f, metrics.heightPx * 0.5f, metrics.widthPx, metrics.heightPx)
            targets += created
            createdDefault = true
        }
        nextTargetId = (targets.maxOfOrNull { it.id } ?: 0) + 1
        selectedTargetId = targets.firstOrNull { it.actionType != ActionType.SUB_PRESET }?.id
            ?: targets.firstOrNull()?.id
            ?: -1
        return createdDefault
    }

    fun buildExpandedDisplayEntries(): List<ClickConfigStore.DisplayTargetEntry> {
        val metrics = ShizukuController.getDisplayScreenMetrics(context)
        val presets = ClickConfigStore.loadPresets(context)
        val out = mutableListOf<ClickConfigStore.DisplayTargetEntry>()
        for (t in targets) {
            if (t.actionType == ActionType.SUB_PRESET) {
                if (!t.enabled || t.refPresetId.isBlank()) continue
                val child = presets.firstOrNull { it.id == t.refPresetId } ?: continue
                out += ClickConfigStore.collectExpandedDisplayTargets(
                    presets = presets,
                    preset = child,
                    screenW = metrics.widthPx,
                    screenH = metrics.heightPx,
                    fromChild = true
                )
            } else {
                out += ClickConfigStore.DisplayTargetEntry(t, isExpandedChild = false)
            }
        }
        return out
    }

    fun syncSwipeConnectorLayer() {
        val hideMacros = !host.normalOverlayAttached || shouldHideCurrentMacroOverlay()
        val displayEntries = if (hideMacros) emptyList() else buildExpandedDisplayEntries()
        val hasSwipes = displayEntries.any { it.target.actionType == ActionType.SWIPE }
        val hasExpandedChildren = displayEntries.any { it.isExpandedChild }
        val hasVisibleTargets = displayEntries.isNotEmpty()
        val needMacroLayer = !hideMacros && (hasSwipes || hasExpandedChildren || (isLocked && hasVisibleTargets))
        val needTouchDotsLayer = hybridTouchFeedbackActive
        if (!needMacroLayer && !needTouchDotsLayer) {
            removeSwipeConnectorLayer()
            return
        }
        val windowAlpha = computeSwipeLayerWindowAlpha()
        var view = swipeConnectorView
        if (view == null) {
            view = SwipeConnectorOverlayView(context).also {
                HighRefreshRateHelper.applyHighFrameRateCategory(it)
            }
            val lp = windowHelper.createBaseOverlayParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                touchable = false
            ).apply {
                alpha = windowAlpha
            }
            windowManager.addView(view, lp)
            OverlayCapturePrivacyHelper.trackView(view, "SwipeConnectorOverlay")
            swipeConnectorView = view
            swipeConnectorLp = lp
            host.onSwipeConnectorLayerAttached()
        } else {
            swipeConnectorLp?.let { lp ->
                if (lp.alpha != windowAlpha) {
                    lp.alpha = windowAlpha
                    windowManager.updateViewLayout(view, lp)
                }
            }
        }
        view.updateExpandedSwipes(
            entries = displayEntries,
            isRunning = host.isClicking,
            isLocked = isLocked,
            showMacros = needMacroLayer,
            macroAlphaScale = computeMacroAlphaScale(),
            anchorSizeScale = anchorSizeScale
        )
    }

    fun detachAllForNormalOverlayDismiss() {
        removeAllAnchorWindows()
        targets.clear()
        selectedTargetId = -1
        syncSwipeConnectorLayer()
    }

    fun removeSwipeConnectorLayer() {
        val v = swipeConnectorView ?: return
        OverlayCapturePrivacyHelper.untrackView(v)
        try {
            windowManager.removeViewImmediate(v)
        } catch (_: Throwable) {
        }
        swipeConnectorView = null
        swipeConnectorLp = null
    }

    fun hasActiveAnchorTouch(): Boolean =
        anchorViews.values.any { it.hasActiveTouchGesture() } ||
            endAnchorViews.values.any { it.hasActiveTouchGesture() }

    fun bringSwipeConnectorToFront() {
        val view = swipeConnectorView ?: return
        val lp = swipeConnectorLp ?: return
        if (!view.isAttachedToWindow) return
        try {
            windowManager.removeViewImmediate(view)
            windowManager.addView(view, lp)
            OverlayCapturePrivacyHelper.trackView(view, "SwipeConnectorOverlay")
        } catch (_: Throwable) {
        }
    }

    fun bringAllAnchorsToFront() {
        for ((id, view) in anchorViews) {
            val lp = anchorLps[id] ?: continue
            if (!view.isAttachedToWindow || view.hasActiveTouchGesture()) continue
            try {
                windowManager.removeViewImmediate(view)
                windowManager.addView(view, lp)
                OverlayCapturePrivacyHelper.trackView(view, "AnchorPoint#$id")
            } catch (_: Throwable) {
            }
        }
        for ((id, view) in endAnchorViews) {
            val lp = endAnchorLps[id] ?: continue
            if (!view.isAttachedToWindow || view.hasActiveTouchGesture()) continue
            try {
                windowManager.removeViewImmediate(view)
                windowManager.addView(view, lp)
                OverlayCapturePrivacyHelper.trackView(view, "EndAnchorPoint#$id")
            } catch (_: Throwable) {
            }
        }
    }

    fun attachAllAnchors() {
        if (!host.normalOverlayAttached || isLocked || shouldHideCurrentMacroOverlay()) return
        for (t in targets) {
            attachSingleAnchor(t)
        }
        refreshAnchorVisuals()
    }

    fun attachSingleAnchor(target: ClickTarget) {
        if (!host.normalOverlayAttached || isLocked || shouldHideCurrentMacroOverlay() || target.actionType == ActionType.SUB_PRESET) {
            anchorViews.remove(target.id)?.let { windowHelper.removeViewSafely(it) }
            anchorLps.remove(target.id)
            endAnchorViews.remove(target.id)?.let { windowHelper.removeViewSafely(it) }
            endAnchorLps.remove(target.id)
            return
        }
        val metrics = ShizukuController.getDisplayScreenMetrics(context)
        target.remapToScreen(metrics.widthPx, metrics.heightPx)

        if (!anchorViews.containsKey(target.id)) {
            val view = AnchorPointView(
                context = context,
                targetId = target.id,
                isEndHandle = false,
                initialSizeScale = anchorSizeScale,
                onDragMove = { id, isEnd, nx, ny -> handleAnchorDragMove(id, isEnd, nx, ny) },
                onDragFinish = { id, _ -> handleAnchorDragFinish(id) },
                onTap = { id, _ -> handleAnchorTap(id) },
                onTouchEnded = { host.onAnchorTouchEnded() }
            )
            val lp = windowHelper.createBaseOverlayParams(
                view.viewSizePx,
                view.viewSizePx,
                touchable = !isLocked
            ).apply {
                x = (target.x - view.halfSizePx).roundToInt()
                y = (target.y - view.halfSizePx).roundToInt()
                alpha = if (isLocked) lockedAlpha else 1.0f
            }
            view.syncWindowPosition(lp.x, lp.y)
            windowManager.addView(view, lp)
            OverlayCapturePrivacyHelper.trackView(view, "AnchorPoint#${target.id}")
            anchorViews[target.id] = view
            anchorLps[target.id] = lp
        }

        if (target.actionType == ActionType.SWIPE) {
            target.ensureDefaultSwipeEndpoint(metrics.widthPx, metrics.heightPx)
            if (!endAnchorViews.containsKey(target.id)) {
                val endView = AnchorPointView(
                    context = context,
                    targetId = target.id,
                    isEndHandle = true,
                    initialSizeScale = anchorSizeScale,
                    onDragMove = { id, isEnd, nx, ny -> handleAnchorDragMove(id, isEnd, nx, ny) },
                    onDragFinish = { id, _ -> handleAnchorDragFinish(id) },
                    onTap = { id, _ -> handleAnchorTap(id) },
                    onTouchEnded = { host.onAnchorTouchEnded() }
                )
                val endLp = windowHelper.createBaseOverlayParams(
                    endView.viewSizePx,
                    endView.viewSizePx,
                    touchable = !isLocked
                ).apply {
                    x = (target.endX - endView.halfSizePx).roundToInt()
                    y = (target.endY - endView.halfSizePx).roundToInt()
                    alpha = if (isLocked) lockedAlpha else 1.0f
                }
                endView.syncWindowPosition(endLp.x, endLp.y)
                windowManager.addView(endView, endLp)
                OverlayCapturePrivacyHelper.trackView(endView, "EndAnchorPoint#${target.id}")
                endAnchorViews[target.id] = endView
                endAnchorLps[target.id] = endLp
            }
        } else {
            endAnchorViews.remove(target.id)?.let { v ->
                windowHelper.removeViewSafely(v)
            }
            endAnchorLps.remove(target.id)
        }
    }

    fun refreshAnchorSizes() {
        for (target in targets) {
            anchorViews[target.id]?.let { view ->
                if (view.updateSizeScale(anchorSizeScale)) {
                    anchorLps[target.id]?.let { lp ->
                        lp.width = view.viewSizePx
                        lp.height = view.viewSizePx
                        lp.x = (target.x - view.halfSizePx).roundToInt()
                        lp.y = (target.y - view.halfSizePx).roundToInt()
                        view.syncWindowPosition(lp.x, lp.y)
                        try {
                            windowManager.updateViewLayout(view, lp)
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
            endAnchorViews[target.id]?.let { endView ->
                if (endView.updateSizeScale(anchorSizeScale)) {
                    endAnchorLps[target.id]?.let { lp ->
                        lp.width = endView.viewSizePx
                        lp.height = endView.viewSizePx
                        lp.x = (target.endX - endView.halfSizePx).roundToInt()
                        lp.y = (target.endY - endView.halfSizePx).roundToInt()
                        endView.syncWindowPosition(lp.x, lp.y)
                        try {
                            windowManager.updateViewLayout(endView, lp)
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        }
    }

    fun removeAllAnchorWindows() {
        for (v in anchorViews.values) {
            windowHelper.removeViewSafely(v)
        }
        anchorViews.clear()
        anchorLps.clear()

        for (v in endAnchorViews.values) {
            windowHelper.removeViewSafely(v)
        }
        endAnchorViews.clear()
        endAnchorLps.clear()
    }

    fun removeAnchorWindowsFor(targetId: Int) {
        anchorViews.remove(targetId)?.let { windowHelper.removeViewSafely(it) }
        anchorLps.remove(targetId)
        endAnchorViews.remove(targetId)?.let { windowHelper.removeViewSafely(it) }
        endAnchorLps.remove(targetId)
    }

    fun refreshAnchorVisuals() {
        targets.forEachIndexed { idx, t ->
            t.index = idx + 1
            anchorViews[t.id]?.setVisualState(
                index = t.index,
                enabled = t.enabled,
                jitter = t.microJitter,
                action = t.actionType,
                isLocked = isLocked,
                isRunning = host.isClicking,
                isSelected = (t.id == selectedTargetId)
            )
            endAnchorViews[t.id]?.setVisualState(
                index = t.index,
                enabled = t.enabled,
                jitter = t.microJitter,
                action = t.actionType,
                isLocked = isLocked,
                isRunning = host.isClicking,
                isSelected = (t.id == selectedTargetId)
            )
        }
        syncSwipeConnectorLayer()
    }

    fun refreshLockedAlphasIfNeeded() {
        val targetAlpha = if (isLocked) lockedAlpha else 1.0f
        for ((id, view) in anchorViews) {
            val lp = anchorLps[id] ?: continue
            if (lp.alpha != targetAlpha) {
                lp.alpha = targetAlpha
                windowManager.updateViewLayout(view, lp)
            }
        }
        for ((id, view) in endAnchorViews) {
            val lp = endAnchorLps[id] ?: continue
            if (lp.alpha != targetAlpha) {
                lp.alpha = targetAlpha
                windowManager.updateViewLayout(view, lp)
            }
        }
        val windowAlpha = computeSwipeLayerWindowAlpha()
        swipeConnectorView?.let { v ->
            swipeConnectorLp?.let { lp ->
                if (lp.alpha != windowAlpha) {
                    lp.alpha = windowAlpha
                    windowManager.updateViewLayout(v, lp)
                }
            }
            if (hybridTouchFeedbackActive) {
                syncSwipeConnectorLayer()
            }
        }
    }

    /**
     * Switches between draggable per-anchor windows (unlocked) and a single unified
     * FLAG_NOT_TOUCHABLE overlay layer (locked) so Android 12+ BLOCK_UNTRUSTED touch-occlusion
     * opacity never compounds across stacked overlay windows or drops cross-app / desktop touches.
     */
    fun applyLockMode(locked: Boolean) {
        if (isLocked == locked) return
        isLocked = locked
        if (!host.normalOverlayAttached) {
            windowHelper.dismissTunePanel()
            removeAllAnchorWindows()
            syncSwipeConnectorLayer()
            host.onLockModeChanged(locked)
            return
        }
        if (locked) {
            windowHelper.dismissTunePanel()
            removeAllAnchorWindows()
        } else {
            syncSwipeConnectorLayer()
            attachAllAnchors()
        }
        refreshLockedAlphasIfNeeded()
        refreshAnchorVisuals()
        host.onLockModeChanged(locked)
    }

    fun addDefaultTarget(): ClickTarget {
        val metrics = ShizukuController.getDisplayScreenMetrics(context)
        val settings = ClickConfigStore.loadSettings(context)
        val offsetIndex = targets.size % 6
        val offsetPx = (offsetIndex - 2) * 34f * context.resources.displayMetrics.density
        val sx = (metrics.widthPx * 0.5f + offsetPx).coerceIn(40f, (metrics.widthPx - 40).coerceAtLeast(40).toFloat())
        val sy = (metrics.heightPx * 0.5f + offsetPx * 0.6f).coerceIn(40f, (metrics.heightPx - 40).coerceAtLeast(40).toFloat())
        val newTarget = ClickTarget(
            id = nextTargetId++,
            index = targets.size + 1,
            x = sx,
            y = sy,
            intervalMs = settings.defaultIntervalMs,
            pressDurationMs = settings.defaultPressDurationMs,
            microJitter = settings.defaultMicroJitter,
            enabled = true,
            actionType = ActionType.TAP,
            repeatCount = ClickTarget.defaultRepeatFor(host.activeExecutionMode)
        )
        newTarget.setStartPixel(sx, sy, metrics.widthPx, metrics.heightPx)
        targets += newTarget
        selectedTargetId = newTarget.id
        attachSingleAnchor(newTarget)
        host.persistCurrentTargets()
        refreshAnchorVisuals()
        return newTarget
    }

    fun removeSelectedOrLastTarget(): Boolean {
        if (targets.isEmpty()) return false
        val removeId = if (targets.any { it.id == selectedTargetId }) {
            selectedTargetId
        } else {
            targets.last().id
        }
        targets.removeAll { it.id == removeId }
        removeAnchorWindowsFor(removeId)
        selectedTargetId = targets.lastOrNull()?.id ?: -1
        host.persistCurrentTargets()
        refreshAnchorVisuals()
        return true
    }

    fun remapAndUpdateAnchors(screenWidthPx: Int, screenHeightPx: Int) {
        if (!host.normalOverlayAttached) {
            syncSwipeConnectorLayer()
            return
        }
        for (t in targets) {
            t.remapToScreen(screenWidthPx, screenHeightPx)
            val view = anchorViews[t.id]
            val lp = anchorLps[t.id]
            if (view != null && lp != null) {
                lp.x = (t.x - view.halfSizePx).roundToInt()
                lp.y = (t.y - view.halfSizePx).roundToInt()
                view.syncWindowPosition(lp.x, lp.y)
                windowManager.updateViewLayout(view, lp)
            }
            val endView = endAnchorViews[t.id]
            val endLp = endAnchorLps[t.id]
            if (endView != null && endLp != null) {
                endLp.x = (t.endX - endView.halfSizePx).roundToInt()
                endLp.y = (t.endY - endView.halfSizePx).roundToInt()
                endView.syncWindowPosition(endLp.x, endLp.y)
                windowManager.updateViewLayout(endView, endLp)
            }
        }
        swipeConnectorView?.updateExpandedSwipes(
            entries = buildExpandedDisplayEntries(),
            isRunning = host.isClicking,
            isLocked = isLocked,
            showMacros = host.normalOverlayAttached && !shouldHideCurrentMacroOverlay(),
            macroAlphaScale = computeMacroAlphaScale(),
            anchorSizeScale = anchorSizeScale
        )
    }

    private fun computeSwipeLayerWindowAlpha(): Float {
        if (hybridTouchFeedbackActive) {
            return ClickGlobalSettings.MAX_LOCKED_ALPHA
        }
        return lockedAlpha.coerceIn(
            ClickGlobalSettings.MIN_LOCKED_ALPHA,
            ClickGlobalSettings.MAX_LOCKED_ALPHA
        )
    }

    private fun computeMacroAlphaScale(): Float {
        if (!hybridTouchFeedbackActive) return 1f
        val safeLocked = lockedAlpha.coerceIn(
            ClickGlobalSettings.MIN_LOCKED_ALPHA,
            ClickGlobalSettings.MAX_LOCKED_ALPHA
        )
        return (safeLocked / ClickGlobalSettings.MAX_LOCKED_ALPHA).coerceIn(0f, 1f)
    }

    private fun handleAnchorDragMove(targetId: Int, isEnd: Boolean, newLpX: Int, newLpY: Int) {
        val view = (if (isEnd) endAnchorViews[targetId] else anchorViews[targetId]) ?: return
        val lp = (if (isEnd) endAnchorLps[targetId] else anchorLps[targetId]) ?: return
        val metrics = ShizukuController.getDisplayScreenMetrics(context)
        val minX = -view.halfSizePx
        val maxX = metrics.widthPx - 1 - view.halfSizePx
        val minY = -view.halfSizePx
        val maxY = metrics.heightPx - 1 - view.halfSizePx

        lp.x = newLpX.coerceIn(minX, maxX.coerceAtLeast(minX))
        lp.y = newLpY.coerceIn(minY, maxY.coerceAtLeast(minY))
        windowManager.updateViewLayout(view, lp)

        val cx = (lp.x + view.halfSizePx).toFloat()
        val cy = (lp.y + view.halfSizePx).toFloat()
        targets.firstOrNull { it.id == targetId }?.let { t ->
            if (isEnd) {
                t.setEndPixel(cx, cy, metrics.widthPx, metrics.heightPx)
            } else {
                t.setStartPixel(cx, cy, metrics.widthPx, metrics.heightPx)
            }
        }
        swipeConnectorView?.updateExpandedSwipes(
            entries = buildExpandedDisplayEntries(),
            isRunning = host.isClicking,
            isLocked = isLocked,
            showMacros = !shouldHideCurrentMacroOverlay(),
            macroAlphaScale = computeMacroAlphaScale(),
            anchorSizeScale = anchorSizeScale
        )
    }

    private fun handleAnchorDragFinish(targetId: Int) {
        selectedTargetId = targetId
        host.persistCurrentTargets()
        refreshAnchorVisuals()
        host.onAnchorDragFinished(targetId)
    }

    private fun handleAnchorTap(targetId: Int) {
        selectedTargetId = targetId
        refreshAnchorVisuals()
        host.onAnchorTapped(targetId)
    }
}
