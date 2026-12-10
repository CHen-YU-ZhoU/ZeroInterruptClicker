package com.zerointerrupt.clicker.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.google.android.material.switchmaterial.SwitchMaterial
import com.zerointerrupt.clicker.model.ActionType
import com.zerointerrupt.clicker.model.ClickConfigStore
import com.zerointerrupt.clicker.model.ClickTarget
import com.zerointerrupt.clicker.model.ExecutionMode
import com.zerointerrupt.clicker.shizuku.ShizukuController
import kotlin.math.roundToInt

/**
 * Manages WindowManager overlay windows for the floating ControlBar (including morph/dock/drag
 * animations and zero-flicker window handoff) and the per-target inline tune panel.
 */
internal class OverlayWindowManager(
    private val context: Context,
    private val windowManager: WindowManager,
    private val mainHandler: Handler,
    private val barListener: ControlBarView.Listener,
    private val host: Host
) {
    interface Host {
        var themeColors: OverlayThemeColors
        val isClicking: Boolean
        val isLocked: Boolean
        val isOverlayFrozen: Boolean
        val engineMode: Int
        val activePresetId: String
        var activeExecutionMode: ExecutionMode
        val targets: MutableList<ClickTarget>
        var selectedTargetId: Int

        fun onControlBarLayoutChanged()
        fun onDragDismissOverlay()
        fun onTargetActionTypeChanged(target: ClickTarget)
        fun onExecutionModeChanged(mode: ExecutionMode)
        fun onTargetParamsChanged(refreshVisuals: Boolean)
    }

    var controlBarView: ControlBarView? = null
        private set
    var controlBarLp: WindowManager.LayoutParams? = null
        private set
    var isBarCollapsed: Boolean = false
        private set
    var dockRight: Boolean = ClickConfigStore.loadControlBarDockRight(context)
        private set

    var tunePanelView: View? = null
        private set
    private var tunePanelLp: WindowManager.LayoutParams? = null

    private val autoCollapseRunnable = Runnable { collapseControlBar() }

    private var barPosAnimator: ValueAnimator? = null
    private var barMorphAnimator: ValueAnimator? = null
    private var barToolsScaleSpringY: SpringAnimation? = null
    private var pendingPreDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private var currentMorphProgress: Float = 1f
    private var morphTargetProgress: Float = 1f
    private var morphEdgeMarginPx: Int = 0
    private var morphExpandedTopY: Int = 0
    private var morphPillTopOffsetPx: Int = 0
    private var morphScreenWidthPx: Int = 0
    private var morphScreenHeightPx: Int = 0
    private val density = context.resources.displayMetrics.density
    private var dragScreenWidthPx: Int = 0
    private var dragScreenHeightPx: Int = 0
    private var bottomDismissView: BottomMagneticDismissView? = null
    private var bottomDismissLp: WindowManager.LayoutParams? = null
    private var dismissCenterX: Float = 0f
    private var dismissCenterY: Float = 0f
    private var handoffStaleBar: ControlBarView? = null
    private var pendingCommitBar: ControlBarView? = null
    private var pendingCommitRunnable: Runnable? = null
    private var handoffGeneration: Long = 0L

    private val morphInterpolator = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
    private val glidePosInterpolator = PathInterpolator(0.05f, 0.84f, 0.14f, 1f)
    private val collapseFoldInterpolator = PathInterpolator(0.16f, 0.62f, 0.14f, 1f)
    private val linearInterpolator = LinearInterpolator()

    fun createBaseOverlayParams(
        width: Int,
        height: Int,
        touchable: Boolean
    ): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_SPLIT_TOUCH or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        if (!touchable) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        return WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            windowAnimations = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    fun removeViewSafely(view: View?) {
        if (view == null) return
        try {
            windowManager.removeViewImmediate(view)
        } catch (_: Throwable) {
        }
    }

    fun getControlBarExcludeRect(): IntArray {
        val bar = controlBarView
        val lp = controlBarLp
        return if (bar != null && lp != null) {
            val w = if (bar.width > 0) bar.width else bar.getCurrentWidthPx()
            val h = if (bar.height > 0) bar.height else bar.getCurrentHeightPx()
            intArrayOf(lp.x, lp.y, lp.x + w, lp.y + h)
        } else {
            intArrayOf(0, 0, 0, 0)
        }
    }

    fun applyThemeColors(colors: OverlayThemeColors) {
        controlBarView?.applyThemeColors(colors)
    }

    fun attachControlBar() {
        val bar = ControlBarView(context, host.themeColors, barListener)
        val metrics = ShizukuController.getDisplayScreenMetrics(context)
        val savedPos = ClickConfigStore.loadControlBarPosition(context)
        bar.setToolsExpanded(false)
        val initialW = bar.getExpandedWidthPx()
        val initialH = bar.getExpandedBarHeightPx()
        val marginPx = bar.getEdgeMarginPx()
        val defaultX = if (dockRight) {
            (metrics.widthPx - initialW - marginPx).coerceAtLeast(0)
        } else {
            marginPx.coerceAtMost((metrics.widthPx - initialW).coerceAtLeast(0))
        }
        val lp = createBaseOverlayParams(
            initialW,
            initialH,
            touchable = true
        ).apply {
            x = (savedPos?.first ?: defaultX).coerceIn(0, (metrics.widthPx - initialW).coerceAtLeast(0))
            y = (savedPos?.second ?: (metrics.heightPx * 0.25f).roundToInt())
                .coerceIn(0, (metrics.heightPx - initialH).coerceAtLeast(0))
        }
        dockRight = (lp.x + initialW / 2) >= (metrics.widthPx / 2)
        bar.setCollapsed(false, dockRight)
        bar.syncWindowPosition(lp.x, lp.y)
        ensureControlBarDismissTargetAttached()
        windowManager.addView(bar, lp)
        controlBarView = bar
        controlBarLp = lp
        isBarCollapsed = false
        refreshControlBarState()
    }

    fun removeControlBar() {
        cancelBarSprings()
        hideControlBarDismissTarget(animated = false, detachAfter = true)
        removeViewSafely(handoffStaleBar)
        handoffStaleBar = null
        removeViewSafely(controlBarView)
        controlBarView = null
        controlBarLp = null
    }

    fun bringControlBarToFrontIfNeeded() {
        val bar = controlBarView ?: return
        val lp = controlBarLp ?: return
        try {
            windowManager.removeViewImmediate(bar)
            windowManager.addView(bar, lp)
        } catch (_: Throwable) {
        }
    }

    fun refreshControlBarState() {
        val (presetIdx, presetCount) = ClickConfigStore.getActivePresetIndexAndTotal(context)
        controlBarView?.updateState(
            isRunning = host.isClicking,
            isLocked = host.isLocked,
            isFrozen = host.isOverlayFrozen,
            engineMode = host.engineMode,
            presetIndex = presetIdx,
            presetCount = presetCount
        )
    }

    fun scheduleAutoCollapse(delayMs: Long) {
        cancelAutoCollapse()
        if (isBarCollapsed) return
        if (tunePanelView != null) return
        if (!ClickConfigStore.loadSettings(context).autoCollapseBar) return
        mainHandler.postDelayed(autoCollapseRunnable, delayMs)
    }

    fun cancelAutoCollapse() {
        mainHandler.removeCallbacks(autoCollapseRunnable)
    }

    fun cancelBarSprings() {
        handoffGeneration += 1L
        clearPendingHandoffCallbacks()
        handoffStaleBar?.let { stale ->
            removeViewSafely(stale)
            handoffStaleBar = null
        }
        barPosAnimator?.cancel()
        barMorphAnimator?.cancel()
        barToolsScaleSpringY?.cancel()
        barPosAnimator = null
        barMorphAnimator = null
        barToolsScaleSpringY = null
    }

    fun toggleToolsExpanded() {
        cancelAutoCollapse()
        val bar = controlBarView ?: return
        val lp = controlBarLp ?: return
        val metrics = ShizukuController.getDisplayScreenMetrics(context)
        val nextExpanded = !bar.isToolsExpanded()
        bar.setToolsExpanded(nextExpanded)
        if (!nextExpanded) {
            dismissTunePanel()
        }
        lp.width = bar.getCurrentWidthPx()
        lp.height = bar.getCurrentHeightPx()
        lp.y = lp.y.coerceIn(0, (metrics.heightPx - lp.height).coerceAtLeast(0))
        bar.syncWindowPosition(lp.x, lp.y)
        windowManager.updateViewLayout(bar, lp)
        animateBarToolsUnfold(bar)
        host.onControlBarLayoutChanged()
        scheduleAutoCollapse(IDLE_COLLAPSE_DELAY_MS)
    }

    private fun setBarRefreshRateBoost(boost: Boolean) {
        val bar = controlBarView ?: return
        val lp = controlBarLp ?: return
        if (!bar.isAttachedToWindow) return
        if (HighRefreshRateHelper.applyOverlayAnimationBoost(context, lp, boost)) {
            try {
                windowManager.updateViewLayout(bar, lp)
            } catch (_: Throwable) {
            }
        }
    }

    private fun setDismissRefreshRateBoost(boost: Boolean) {
        val view = bottomDismissView ?: return
        val lp = bottomDismissLp ?: return
        if (!view.isAttachedToWindow) return
        if (HighRefreshRateHelper.applyOverlayAnimationBoost(context, lp, boost)) {
            try {
                windowManager.updateViewLayout(view, lp)
            } catch (_: Throwable) {
            }
        }
    }

    fun onDragStart() {
        cancelAutoCollapse()
        val metrics = ShizukuController.getDisplayScreenMetrics(context)
        dragScreenWidthPx = metrics.widthPx
        dragScreenHeightPx = metrics.heightPx
        showControlBarDismissTarget(metrics.widthPx, metrics.heightPx)
        val wasMorphHost = barMorphAnimator != null ||
            (controlBarLp?.width == controlBarView?.getMorphHostWidthPx())
        cancelBarSprings()
        if (wasMorphHost) {
            isBarCollapsed = false
            currentMorphProgress = 1f
            val bar = controlBarView
            val lp = controlBarLp
            if (bar != null && lp != null) {
                bar.setCollapsed(false, dockRight)
                val expandedW = bar.getExpandedWidthPx()
                val expandedH = bar.getExpandedBarHeightPx()
                val hostW = lp.width
                val edgeMargin = bar.getEdgeMarginPx()
                    .coerceAtMost(((metrics.widthPx - expandedW) / 2).coerceAtLeast(0))
                val dockHostX = if (dockRight) (metrics.widthPx - hostW).coerceAtLeast(0) else 0
                val dockEdgeX = if (dockRight) {
                    (metrics.widthPx - expandedW - edgeMargin).coerceAtLeast(0)
                } else {
                    edgeMargin
                }
                lp.width = expandedW
                lp.height = expandedH
                lp.x = (lp.x - dockHostX + dockEdgeX)
                    .coerceIn(0, (metrics.widthPx - expandedW).coerceAtLeast(0))
                HighRefreshRateHelper.applyOverlayAnimationBoost(context, lp, boost = true)
                bar.syncWindowPosition(lp.x, lp.y)
                try {
                    windowManager.updateViewLayout(bar, lp)
                } catch (_: Throwable) {
                }
            }
        } else {
            setBarRefreshRateBoost(true)
        }
    }

    fun onDragMove(newLpX: Int, newLpY: Int, prevArmed: Boolean): Boolean {
        val bar = controlBarView ?: return false
        val lp = controlBarLp ?: return false
        val screenW = if (dragScreenWidthPx > 0) dragScreenWidthPx else {
            ShizukuController.getDisplayScreenMetrics(context).also {
                dragScreenWidthPx = it.widthPx
                dragScreenHeightPx = it.heightPx
            }.widthPx
        }
        val screenH = dragScreenHeightPx.coerceAtLeast(1)
        val w = bar.getCurrentWidthPx()
        val h = bar.getCurrentHeightPx()
        val clampedX = newLpX.coerceIn(0, (screenW - w).coerceAtLeast(0))
        val clampedY = newLpY.coerceIn(0, (screenH - h).coerceAtLeast(0))

        val barCenterX = clampedX + w * 0.5f
        val barCenterY = clampedY + h * 0.5f
        val dxToTarget = barCenterX - dismissCenterX
        val dyToTarget = barCenterY - dismissCenterY
        val dist = kotlin.math.hypot(dxToTarget.toDouble(), dyToTarget.toDouble()).toFloat()

        val captureRadius = 92f * density
        val releaseRadius = 120f * density
        val nowArmed = if (prevArmed) dist <= releaseRadius else dist <= captureRadius

        if (nowArmed) {
            val followFactor = 0.16f
            val maxPull = 16f * density
            val pullX = (dxToTarget * followFactor).coerceIn(-maxPull, maxPull)
            val pullY = (dyToTarget * followFactor).coerceIn(-maxPull, maxPull)
            lp.x = (dismissCenterX + pullX - w * 0.5f)
                .roundToInt()
                .coerceIn(0, (screenW - w).coerceAtLeast(0))
            lp.y = (dismissCenterY + pullY - h * 0.5f)
                .roundToInt()
                .coerceIn(0, (screenH - h).coerceAtLeast(0))
            bottomDismissView?.setMagnetState(armed = true, pullOffsetX = pullX, pullOffsetY = pullY)
        } else {
            lp.x = clampedX
            lp.y = clampedY
            bottomDismissView?.setMagnetState(armed = false, pullOffsetX = 0f, pullOffsetY = 0f)
        }

        bar.syncWindowPosition(lp.x, lp.y)
        dockRight = (lp.x + w / 2) >= (screenW / 2)
        bar.setDockRight(dockRight)
        windowManager.updateViewLayout(bar, lp)
        return nowArmed
    }

    fun onDragEnd(shouldDestroy: Boolean) {
        val bar = controlBarView ?: return
        val lp = controlBarLp ?: return
        val screenW = if (dragScreenWidthPx > 0) dragScreenWidthPx else {
            ShizukuController.getDisplayScreenMetrics(context).widthPx
        }
        dragScreenWidthPx = 0
        dragScreenHeightPx = 0

        if (shouldDestroy) {
            hideControlBarDismissTarget(animated = true, dismissed = true, detachAfter = true)
            host.onDragDismissOverlay()
            return
        }

        hideControlBarDismissTarget(animated = true, dismissed = false, detachAfter = false)
        val w = bar.getCurrentWidthPx()
        dockRight = (lp.x + w / 2) >= (screenW / 2)
        bar.setDockRight(dockRight)

        if (isBarCollapsed) {
            val targetX = if (dockRight) (screenW - w).coerceAtLeast(0) else 0
            animateControlBarPosX(targetX) {
                setBarRefreshRateBoost(false)
                ClickConfigStore.saveControlBarCollapseState(context, true, dockRight)
                host.onControlBarLayoutChanged()
            }
        } else {
            setBarRefreshRateBoost(false)
            bar.syncWindowPosition(lp.x, lp.y)
            ClickConfigStore.saveControlBarPosition(context, lp.x, lp.y)
            ClickConfigStore.saveControlBarCollapseState(context, false, dockRight)
            host.onControlBarLayoutChanged()
            scheduleAutoCollapse(IDLE_COLLAPSE_DELAY_MS)
        }
    }

    private fun ensureControlBarDismissTargetAttached(): Boolean {
        if (bottomDismissView != null) return false
        val bottomMarginPx = (56f * density).roundToInt()
        val circleSizePx = (78f * density).roundToInt()
        val overlayHeightPx = (224f * density).roundToInt()
        val view = BottomMagneticDismissView(
            context = context,
            initialColors = host.themeColors,
            circleSizePx = circleSizePx,
            bottomMarginPx = bottomMarginPx
        ).apply {
            visibility = View.GONE
        }
        val lp = createBaseOverlayParams(
            width = WindowManager.LayoutParams.MATCH_PARENT,
            height = overlayHeightPx,
            touchable = false
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            x = 0
            y = 0
        }
        return try {
            windowManager.addView(view, lp)
            bottomDismissView = view
            bottomDismissLp = lp
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun showControlBarDismissTarget(screenW: Int, screenH: Int) {
        val bottomMarginPx = (56f * density).roundToInt()
        val circleSizePx = (78f * density).roundToInt()
        dismissCenterX = screenW * 0.5f
        dismissCenterY = screenH - bottomMarginPx - circleSizePx * 0.5f

        val newlyAttached = ensureControlBarDismissTargetAttached()
        if (newlyAttached) {
            // Never remove/re-add ControlBarView during an active drag gesture,
            // as WindowManager detachment cancels the ongoing touch stream.
            if (controlBarView?.hasActiveTouchGesture() != true) {
                bringControlBarToFrontIfNeeded()
            }
        } else {
            bottomDismissView?.updateColors(host.themeColors)
        }

        setDismissRefreshRateBoost(true)
        bottomDismissView?.let { view ->
            view.visibility = View.VISIBLE
            view.animateIn()
        }
    }

    private fun hideControlBarDismissTarget(
        animated: Boolean,
        dismissed: Boolean = false,
        detachAfter: Boolean = false
    ) {
        val view = bottomDismissView ?: return
        if (!animated) {
            view.cancelAnimations()
            if (detachAfter) {
                removeViewSafely(view)
                bottomDismissView = null
                bottomDismissLp = null
            } else {
                setDismissRefreshRateBoost(false)
                view.visibility = View.GONE
            }
            return
        }
        view.animateOut(dismissed = dismissed) {
            if (detachAfter) {
                removeViewSafely(view)
                if (bottomDismissView === view) {
                    bottomDismissView = null
                    bottomDismissLp = null
                }
            } else {
                setDismissRefreshRateBoost(false)
                view.visibility = View.GONE
            }
        }
    }

    fun onScreenGeometryChanged(screenWidthPx: Int, screenHeightPx: Int) {
        dragScreenWidthPx = 0
        dragScreenHeightPx = 0
        val bar = controlBarView
        val barLp = controlBarLp
        if (bar != null && barLp != null) {
            cancelBarSprings()
            currentMorphProgress = if (isBarCollapsed) 0f else 1f
            bar.setCollapsed(isBarCollapsed, dockRight)
            val w = bar.getCurrentWidthPx()
            val h = bar.getCurrentHeightPx()
            barLp.width = w
            barLp.height = h
            barLp.x = if (isBarCollapsed) {
                if (dockRight) (screenWidthPx - w).coerceAtLeast(0) else 0
            } else {
                barLp.x.coerceIn(0, (screenWidthPx - w).coerceAtLeast(0))
            }
            if (!isBarCollapsed) {
                dockRight = (barLp.x + w / 2) >= (screenWidthPx / 2)
                bar.setDockRight(dockRight)
            }
            barLp.y = barLp.y.coerceIn(0, (screenHeightPx - h).coerceAtLeast(0))
            bar.syncWindowPosition(barLp.x, barLp.y)
            windowManager.updateViewLayout(bar, barLp)
        }
    }

    fun collapseControlBar() {
        var bar = controlBarView ?: return
        var lp = controlBarLp ?: return
        val metrics = ShizukuController.getDisplayScreenMetrics(context)
        cancelAutoCollapse()
        dismissTunePanel()

        if (barMorphAnimator != null) {
            if (morphTargetProgress <= 0f) return
            morphTargetProgress = 0f
            barMorphAnimator?.cancel()
            barMorphAnimator = null
            startBarMorphAnimation(0f, metrics.widthPx, metrics.heightPx)
            return
        }
        if (pendingPreDrawListener != null) {
            if (morphTargetProgress <= 0f) return
            cancelBarSprings()
            bar = controlBarView ?: return
            lp = controlBarLp ?: return
        }
        if (isBarCollapsed) return
        cancelBarSprings()

        val expandedW = bar.getExpandedWidthPx()
        val expandedH = bar.getExpandedBarHeightPx()
        val collapsedH = bar.getCollapsedHeightPx()
        val hostW = bar.getMorphHostWidthPx().coerceAtMost(metrics.widthPx)
        val alreadyMorphHost = lp.width == hostW
        val edgeMargin = bar.getEdgeMarginPx().coerceAtMost(((metrics.widthPx - expandedW) / 2).coerceAtLeast(0))
        if (!alreadyMorphHost) {
            dockRight = (lp.x + expandedW / 2) >= (metrics.widthPx / 2)
        }
        bar.setDockRight(dockRight)
        val dockEdgeX = if (dockRight) {
            (metrics.widthPx - expandedW - edgeMargin).coerceAtLeast(0)
        } else {
            edgeMargin
        }
        val dockHostX = if (dockRight) (metrics.widthPx - hostW).coerceAtLeast(0) else 0
        val startHostX = if (alreadyMorphHost) lp.x else dockHostX + (lp.x - dockEdgeX)

        morphEdgeMarginPx = edgeMargin
        morphExpandedTopY = lp.y.coerceIn(0, (metrics.heightPx - expandedH).coerceAtLeast(0))
        val targetCollapsedY = (morphExpandedTopY + (expandedH - collapsedH) / 2)
            .coerceIn(0, (metrics.heightPx - collapsedH).coerceAtLeast(0))
        morphPillTopOffsetPx = (targetCollapsedY - morphExpandedTopY)
            .coerceIn(0, (expandedH - collapsedH).coerceAtLeast(0))
        morphScreenWidthPx = metrics.widthPx
        morphScreenHeightPx = metrics.heightPx

        val startProgress = if (alreadyMorphHost) currentMorphProgress.coerceIn(0f, 1f) else 1f
        currentMorphProgress = startProgress
        morphTargetProgress = 0f

        val morphBar = createSyncedControlBar(bar.isToolsExpanded())
        morphBar.prepareMorphLayout(dockRight, morphPillTopOffsetPx, initiallyCollapsed = false)
        if (startProgress < 1f) {
            morphBar.applyMorphProgress(startProgress, dockRight, morphPillTopOffsetPx)
        }
        val morphLp = createBaseOverlayParams(hostW, expandedH, touchable = true).apply {
            x = startHostX
            y = morphExpandedTopY
            HighRefreshRateHelper.applyOverlayAnimationBoost(context, this, boost = true)
        }
        swapToNewControlBarWindow(morphBar, morphLp) {
            if (controlBarView === morphBar && morphTargetProgress <= 0f && barMorphAnimator == null) {
                startBarMorphAnimation(
                    targetProgress = 0f,
                    screenWidthPx = metrics.widthPx,
                    screenHeightPx = metrics.heightPx,
                    startHostX = startHostX,
                    endHostX = dockHostX
                )
            }
        }
    }

    fun expandControlBar() {
        var bar = controlBarView ?: return
        var lp = controlBarLp ?: return
        val metrics = ShizukuController.getDisplayScreenMetrics(context)
        cancelAutoCollapse()

        if (barMorphAnimator != null) {
            if (morphTargetProgress >= 1f) return
            val hostW = bar.getMorphHostWidthPx().coerceAtMost(metrics.widthPx)
            val dockHostX = if (dockRight) (metrics.widthPx - hostW).coerceAtLeast(0) else 0
            morphEdgeMarginPx = bar.getEdgeMarginPx()
                .coerceAtMost(((metrics.widthPx - bar.getExpandedWidthPx()) / 2).coerceAtLeast(0))
            isBarCollapsed = false
            morphTargetProgress = 1f
            barMorphAnimator?.cancel()
            barMorphAnimator = null
            startBarMorphAnimation(
                targetProgress = 1f,
                screenWidthPx = metrics.widthPx,
                screenHeightPx = metrics.heightPx,
                startHostX = lp.x,
                endHostX = dockHostX
            )
            return
        }
        if (pendingPreDrawListener != null) {
            if (morphTargetProgress >= 1f) return
            cancelBarSprings()
            bar = controlBarView ?: return
            lp = controlBarLp ?: return
        }
        if (!isBarCollapsed) return
        cancelBarSprings()

        val expandedW = bar.getExpandedWidthPx()
        val expandedH = bar.getExpandedBarHeightPx()
        val collapsedH = bar.getCollapsedHeightPx()
        val hostW = bar.getMorphHostWidthPx().coerceAtMost(metrics.widthPx)
        val currentCollapsedY = lp.y.coerceIn(0, (metrics.heightPx - collapsedH).coerceAtLeast(0))

        morphExpandedTopY = (currentCollapsedY - (expandedH - collapsedH) / 2)
            .coerceIn(0, (metrics.heightPx - expandedH).coerceAtLeast(0))
        morphPillTopOffsetPx = (currentCollapsedY - morphExpandedTopY)
            .coerceIn(0, (expandedH - collapsedH).coerceAtLeast(0))
        morphEdgeMarginPx = bar.getEdgeMarginPx()
            .coerceAtMost(((metrics.widthPx - expandedW) / 2).coerceAtLeast(0))
        morphScreenWidthPx = metrics.widthPx
        morphScreenHeightPx = metrics.heightPx

        isBarCollapsed = false
        currentMorphProgress = 0f
        morphTargetProgress = 1f

        val morphBar = createSyncedControlBar(bar.isToolsExpanded())
        morphBar.prepareMorphLayout(dockRight, morphPillTopOffsetPx, initiallyCollapsed = true)
        val morphLp = createBaseOverlayParams(hostW, expandedH, touchable = true).apply {
            x = if (dockRight) (metrics.widthPx - hostW).coerceAtLeast(0) else 0
            y = morphExpandedTopY
            HighRefreshRateHelper.applyOverlayAnimationBoost(context, this, boost = true)
        }
        swapToNewControlBarWindow(morphBar, morphLp) {
            if (controlBarView === morphBar && morphTargetProgress >= 1f && barMorphAnimator == null) {
                startBarMorphAnimation(1f, metrics.widthPx, metrics.heightPx)
            }
        }
    }

    fun dismissTunePanel() {
        val panel = tunePanelView ?: return
        try {
            windowManager.removeViewImmediate(panel)
        } catch (_: Throwable) {
        }
        tunePanelView = null
        tunePanelLp = null
        refreshControlBarState()
    }

    fun showOrUpdateTunePanel(forceShow: Boolean) {
        if (!forceShow && tunePanelView == null) return
        val target = host.targets.firstOrNull { it.id == host.selectedTargetId && it.actionType != ActionType.SUB_PRESET }
            ?: host.targets.firstOrNull { it.actionType != ActionType.SUB_PRESET }?.also { host.selectedTargetId = it.id }
            ?: return

        cancelAutoCollapse()
        dismissTunePanel()

        val colors = host.themeColors
        val settings = ClickConfigStore.loadSettings(context)
        val d = context.resources.displayMetrics.density
        val pad = (14f * d).roundToInt()
        val panelWidth = (268f * d).roundToInt()
        val themedCtx = colors.themedContext

        val root = LinearLayout(themedCtx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 22f * d
                setColor(colors.surfaceContainerHigh)
                setStroke((1f * d).roundToInt().coerceAtLeast(1), colors.outlineVariant)
            }
        }

        val titleRow = LinearLayout(themedCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(themedCtx).apply {
            text = "手势 #${target.index}  (${target.x.roundToInt()}, ${target.y.roundToInt()})"
            setTextColor(colors.onSurface)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            paint.isFakeBoldText = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeTv = TextView(themedCtx).apply {
            text = "完成"
            isClickable = true
            setTextColor(colors.onPrimaryContainer)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            paint.isFakeBoldText = true
            setPadding((12f * d).roundToInt(), (5f * d).roundToInt(), (12f * d).roundToInt(), (5f * d).roundToInt())
            val pillBg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 14f * d
                setColor(colors.primaryContainer)
            }
            background = colors.createRippleDrawable(pillBg)
            setOnClickListener {
                dismissTunePanel()
                scheduleAutoCollapse(IDLE_COLLAPSE_DELAY_MS)
            }
        }
        titleRow.addView(titleTv)
        titleRow.addView(closeTv)
        root.addView(titleRow)

        val gestureLabel = TextView(themedCtx).apply {
            text = "手势类型"
            setTextColor(colors.onSurfaceVariant)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, (8f * d).roundToInt(), 0, (4f * d).roundToInt())
        }
        root.addView(gestureLabel)

        val gestureRow = LinearLayout(themedCtx).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(ActionType.TAP, ActionType.SWIPE, ActionType.HOLD).forEach { act ->
            gestureRow.addView(createChipButton(themedCtx, act.label, target.actionType == act, colors) {
                if (target.actionType != act) {
                    target.actionType = act
                    if (act == ActionType.TAP) {
                        target.intervalMs = settings.defaultIntervalMs
                        target.pressDurationMs = settings.defaultPressDurationMs
                    }
                    host.onTargetActionTypeChanged(target)
                    showOrUpdateTunePanel(forceShow = true)
                }
            })
        }
        root.addView(gestureRow)

        val execRow = LinearLayout(themedCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (6f * d).roundToInt(), 0, 0)
        }
        ExecutionMode.entries.forEach { mode ->
            execRow.addView(createChipButton(themedCtx, mode.label, host.activeExecutionMode == mode, colors) {
                if (host.activeExecutionMode != mode) {
                    host.onExecutionModeChanged(mode)
                    showOrUpdateTunePanel(forceShow = true)
                }
            })
        }
        root.addView(execRow)

        if (target.actionType == ActionType.TAP) {
            val globalTapInfoTv = TextView(themedCtx).apply {
                text = "连点节拍: 间隔 ${settings.defaultIntervalMs}ms · 按压 ${settings.defaultPressDurationMs}ms\n（在主界面「调校 → 连点设置」统一调整）"
                setTextColor(colors.onSurfaceVariant)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, (10f * d).roundToInt(), 0, (2f * d).roundToInt())
            }
            root.addView(globalTapInfoTv)
        } else {
            val intervalValueTv = TextView(themedCtx).apply {
                text = "循环间隔: ${target.intervalMs} ms"
                setTextColor(colors.onSurfaceVariant)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(0, (9f * d).roundToInt(), 0, (4f * d).roundToInt())
            }
            root.addView(intervalValueTv)

            val intervalPresetChips = mutableListOf<Pair<Long, TextView>>()
            fun refreshIntervalPresetHighlight() {
                intervalPresetChips.forEach { (preset, chip) ->
                    styleChipButton(chip, selected = (target.intervalMs == preset), colors = colors)
                }
            }

            val minIntervalForMode = if (host.activeExecutionMode == ExecutionMode.SEQUENTIAL) {
                ClickTarget.MIN_STAGE_GAP_MS
            } else {
                ClickTarget.MIN_INTERVAL_MS
            }
            val intervalBtnRow = LinearLayout(themedCtx).apply { orientation = LinearLayout.HORIZONTAL }
            listOf(-50L to "-50", -10L to "-10", 10L to "+10", 50L to "+50").forEach { (delta, label) ->
                intervalBtnRow.addView(createChipButton(themedCtx, label, false, colors) {
                    target.intervalMs = (target.intervalMs + delta)
                        .coerceIn(minIntervalForMode, ClickTarget.MAX_INTERVAL_MS)
                    intervalValueTv.text = "循环间隔: ${target.intervalMs} ms"
                    refreshIntervalPresetHighlight()
                    host.onTargetParamsChanged(refreshVisuals = false)
                })
            }
            root.addView(intervalBtnRow)

            val intervalPresetRow = LinearLayout(themedCtx).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, (5f * d).roundToInt(), 0, 0)
            }
            val presetOptions = if (host.activeExecutionMode == ExecutionMode.SEQUENTIAL) {
                listOf(0L, 30L, 80L, 200L)
            } else {
                listOf(10L, 30L, 80L, 200L)
            }
            presetOptions.forEach { preset ->
                val label = if (preset == 0L) "无缝(0)" else "${preset}ms"
                val chip = createChipButton(themedCtx, label, target.intervalMs == preset, colors) {
                    target.intervalMs = preset
                    intervalValueTv.text = "循环间隔: ${target.intervalMs} ms"
                    refreshIntervalPresetHighlight()
                    host.onTargetParamsChanged(refreshVisuals = false)
                }
                intervalPresetChips += preset to chip
                intervalPresetRow.addView(chip)
            }
            root.addView(intervalPresetRow)

            if (target.actionType == ActionType.SWIPE) {
                val swipeValueTv = TextView(themedCtx).apply {
                    text = "滑动耗时: ${target.swipeDurationMs} ms"
                    setTextColor(colors.onSurfaceVariant)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setPadding(0, (9f * d).roundToInt(), 0, (4f * d).roundToInt())
                }
                root.addView(swipeValueTv)
                val swipeChips = mutableListOf<Pair<Long, TextView>>()
                val swipeRow = LinearLayout(themedCtx).apply { orientation = LinearLayout.HORIZONTAL }
                listOf(150L, 320L, 600L, 1000L).forEach { preset ->
                    val chip = createChipButton(themedCtx, "${preset}ms", target.swipeDurationMs == preset, colors) {
                        target.swipeDurationMs = preset
                        swipeValueTv.text = "滑动耗时: ${target.swipeDurationMs} ms"
                        swipeChips.forEach { (p, c) -> styleChipButton(c, target.swipeDurationMs == p, colors) }
                        host.onTargetParamsChanged(refreshVisuals = false)
                    }
                    swipeChips += preset to chip
                    swipeRow.addView(chip)
                }
                root.addView(swipeRow)
            } else {
                val pressValueTv = TextView(themedCtx).apply {
                    text = "长按时长(连招模式): ${target.pressDurationMs} ms"
                    setTextColor(colors.onSurfaceVariant)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setPadding(0, (9f * d).roundToInt(), 0, (4f * d).roundToInt())
                }
                root.addView(pressValueTv)

                val pressPresetChips = mutableListOf<Pair<Long, TextView>>()
                val pressPresetRow = LinearLayout(themedCtx).apply { orientation = LinearLayout.HORIZONTAL }
                listOf(300L, 800L, 1500L, 3000L).forEach { preset ->
                    val chip = createChipButton(themedCtx, "${preset}ms", target.pressDurationMs == preset, colors) {
                        target.pressDurationMs = preset
                        pressValueTv.text = "长按时长(连招模式): ${target.pressDurationMs} ms"
                        pressPresetChips.forEach { (p, c) -> styleChipButton(c, target.pressDurationMs == p, colors) }
                        host.onTargetParamsChanged(refreshVisuals = false)
                    }
                    pressPresetChips += preset to chip
                    pressPresetRow.addView(chip)
                }
                root.addView(pressPresetRow)
            }
        }

        fun formatRepeatLabel(count: Int): String =
            if (count <= 0) "循环次数: 无限 (0)" else "循环次数: $count 次"

        val repeatValueTv = TextView(themedCtx).apply {
            text = formatRepeatLabel(target.repeatCount)
            setTextColor(colors.onSurfaceVariant)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, (9f * d).roundToInt(), 0, (4f * d).roundToInt())
        }
        root.addView(repeatValueTv)

        val repeatPresetChips = mutableListOf<Pair<Int, TextView>>()
        fun refreshRepeatPresetHighlight() {
            repeatPresetChips.forEach { (presetVal, chip) ->
                styleChipButton(chip, selected = (target.repeatCount == presetVal), colors = colors)
            }
        }

        val repeatStepRow = LinearLayout(themedCtx).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(-5 to "-5", -1 to "-1", 1 to "+1", 5 to "+5").forEach { (delta, label) ->
            repeatStepRow.addView(createChipButton(themedCtx, label, false, colors) {
                target.repeatCount = (target.repeatCount + delta)
                    .coerceIn(ClickTarget.MIN_REPEAT_COUNT, ClickTarget.MAX_REPEAT_COUNT)
                repeatValueTv.text = formatRepeatLabel(target.repeatCount)
                refreshRepeatPresetHighlight()
                host.onTargetParamsChanged(refreshVisuals = false)
            })
        }
        root.addView(repeatStepRow)

        val repeatPresetRow = LinearLayout(themedCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (5f * d).roundToInt(), 0, 0)
        }
        listOf(0 to "无限", 1 to "1次", 3 to "3次", 5 to "5次").forEach { (presetVal, chipLabel) ->
            val chip = createChipButton(themedCtx, chipLabel, target.repeatCount == presetVal, colors) {
                target.repeatCount = presetVal
                repeatValueTv.text = formatRepeatLabel(target.repeatCount)
                refreshRepeatPresetHighlight()
                host.onTargetParamsChanged(refreshVisuals = false)
            }
            repeatPresetChips += presetVal to chip
            repeatPresetRow.addView(chip)
        }
        root.addView(repeatPresetRow)

        val thumbTint = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(colors.onPrimary, colors.onSurfaceVariant)
        )
        val trackTint = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(colors.primary, colors.surfaceContainerHighest)
        )

        if (target.actionType == ActionType.TAP) {
            val jitterSwitch = SwitchMaterial(themedCtx).apply {
                text = "拟人高斯抖动 (±${settings.jitterRadiusPx.roundToInt()}px)"
                setTextColor(colors.onSurface)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(0, (6f * d).roundToInt(), 0, 0)
                thumbTintList = thumbTint
                trackTintList = trackTint
                isChecked = target.microJitter
                setOnCheckedChangeListener { _, checked ->
                    target.microJitter = checked
                    host.onTargetParamsChanged(refreshVisuals = true)
                }
            }
            root.addView(jitterSwitch)
        }

        val enabledSwitch = SwitchMaterial(themedCtx).apply {
            text = "启用该锚点"
            setTextColor(colors.onSurface)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            thumbTintList = thumbTint
            trackTintList = trackTint
            isChecked = target.enabled
            setOnCheckedChangeListener { _, checked ->
                target.enabled = checked
                host.onTargetParamsChanged(refreshVisuals = true)
            }
        }
        root.addView(enabledSwitch)

        val metrics = ShizukuController.getDisplayScreenMetrics(context)
        val barLp = controlBarLp
        val barWidth = controlBarView?.getCurrentWidthPx() ?: (52f * d).roundToInt()
        val gap = (10f * d).roundToInt()
        val preferredX = if (barLp != null) {
            if (barLp.x + barWidth + gap + panelWidth <= metrics.widthPx) {
                barLp.x + barWidth + gap
            } else {
                (barLp.x - gap - panelWidth).coerceAtLeast(8)
            }
        } else {
            ((metrics.widthPx - panelWidth) / 2).coerceAtLeast(8)
        }.coerceIn(0, (metrics.widthPx - panelWidth - 8).coerceAtLeast(0))
        val preferredY = (barLp?.y ?: (metrics.heightPx * 0.2f).roundToInt())
            .coerceIn(16, (metrics.heightPx - (320f * d).roundToInt()).coerceAtLeast(16))

        val lp = createBaseOverlayParams(
            panelWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            touchable = true
        ).apply {
            x = preferredX
            y = preferredY
        }

        windowManager.addView(root, lp)
        tunePanelView = root
        tunePanelLp = lp
        refreshControlBarState()
    }

    private fun createSyncedControlBar(toolsExpanded: Boolean): ControlBarView {
        val (presetIdx, presetCount) = ClickConfigStore.getActivePresetIndexAndTotal(context)
        return ControlBarView(context, host.themeColors, barListener).apply {
            setToolsExpanded(toolsExpanded)
            updateState(
                isRunning = host.isClicking,
                isLocked = host.isLocked,
                isFrozen = host.isOverlayFrozen,
                engineMode = host.engineMode,
                presetIndex = presetIdx,
                presetCount = presetCount
            )
        }
    }

    private fun clearPendingHandoffCallbacks() {
        val listener = pendingPreDrawListener
        val bar = pendingCommitBar ?: controlBarView
        if (listener != null && bar != null) {
            val vto = bar.viewTreeObserver
            if (vto.isAlive) {
                vto.removeOnPreDrawListener(listener)
            }
        }
        pendingPreDrawListener = null
        val commit = pendingCommitRunnable
        if (commit != null) {
            pendingCommitBar?.removeCallbacks(commit)
            controlBarView?.removeCallbacks(commit)
        }
        pendingCommitRunnable = null
        pendingCommitBar = null
    }

    private fun swapToNewControlBarWindow(
        newBar: ControlBarView,
        newLp: WindowManager.LayoutParams,
        onCommitted: () -> Unit
    ) {
        clearPendingHandoffCallbacks()
        handoffStaleBar?.let { stale ->
            removeViewSafely(stale)
            handoffStaleBar = null
        }
        handoffGeneration += 1L
        val expectedGen = handoffGeneration
        val oldBar = controlBarView
        handoffStaleBar = oldBar
        controlBarView = newBar
        controlBarLp = newLp
        newBar.syncWindowPosition(newLp.x, newLp.y)
        windowManager.addView(newBar, newLp)

        val cleanupStale = Runnable {
            if (handoffStaleBar === oldBar) {
                handoffStaleBar = null
                removeViewSafely(oldBar)
            }
        }

        var committed = false
        val finalizeCommit = Runnable {
            if (committed) return@Runnable
            committed = true
            if (pendingCommitBar === newBar) {
                pendingCommitRunnable?.let { newBar.removeCallbacks(it) }
                pendingCommitRunnable = null
                pendingCommitBar = null
            }
            if (handoffGeneration != expectedGen || controlBarView !== newBar || !newBar.isAttachedToWindow) {
                cleanupStale.run()
                return@Runnable
            }
            if (handoffStaleBar === oldBar && oldBar != null && oldBar.hasActiveTouchGesture()) {
                oldBar.alpha = 0f
                oldBar.runWhenTouchIdle {
                    oldBar.removeCallbacks(cleanupStale)
                    cleanupStale.run()
                }
                oldBar.postDelayed(cleanupStale, 450L)
            } else {
                cleanupStale.run()
            }
            onCommitted()
        }
        pendingCommitBar = newBar
        pendingCommitRunnable = finalizeCommit

        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val vto = newBar.viewTreeObserver
                if (vto.isAlive) {
                    vto.removeOnPreDrawListener(this)
                }
                if (pendingPreDrawListener === this) {
                    pendingPreDrawListener = null
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && vto.isAlive) {
                    vto.registerFrameCommitCallback {
                        finalizeCommit.run()
                    }
                } else {
                    newBar.postOnAnimation(finalizeCommit)
                }
                return true
            }
        }
        pendingPreDrawListener = listener
        newBar.viewTreeObserver.addOnPreDrawListener(listener)
        newBar.postDelayed(finalizeCommit, 900L)
    }

    private fun animateControlBarPosX(
        targetX: Int,
        onEnd: (() -> Unit)? = null
    ) {
        val bar = controlBarView ?: run { onEnd?.invoke(); return }
        val lp = controlBarLp ?: run { onEnd?.invoke(); return }
        barPosAnimator?.cancel()
        barPosAnimator = null
        if (lp.x == targetX) {
            bar.syncWindowPosition(lp.x, lp.y)
            onEnd?.invoke()
            return
        }
        val snapDist = kotlin.math.abs(targetX - lp.x)
        setBarRefreshRateBoost(true)
        val anim = ValueAnimator.ofInt(lp.x, targetX).apply {
            duration = (140f + snapDist * 0.16f).toLong().coerceIn(150L, 240L)
            interpolator = morphInterpolator
            addUpdateListener { va ->
                if (controlBarView === bar && bar.isAttachedToWindow) {
                    lp.x = va.animatedValue as Int
                    bar.syncWindowPosition(lp.x, lp.y)
                    try {
                        windowManager.updateViewLayout(bar, lp)
                    } catch (_: Throwable) {
                    }
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var canceled = false
                override fun onAnimationCancel(animation: Animator) {
                    canceled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    if (barPosAnimator === animation) {
                        barPosAnimator = null
                    }
                    if (!canceled && controlBarView === bar && bar.isAttachedToWindow) {
                        lp.x = targetX
                        HighRefreshRateHelper.applyOverlayAnimationBoost(context, lp, boost = false)
                        bar.syncWindowPosition(lp.x, lp.y)
                        try {
                            windowManager.updateViewLayout(bar, lp)
                        } catch (_: Throwable) {
                        }
                        onEnd?.invoke()
                    }
                }
            })
        }
        barPosAnimator = anim
        anim.start()
    }

    private fun startBarMorphAnimation(
        targetProgress: Float,
        screenWidthPx: Int,
        screenHeightPx: Int,
        startHostX: Int? = null,
        endHostX: Int? = null
    ) {
        val bar = controlBarView ?: return
        val lp = controlBarLp ?: return
        barMorphAnimator?.cancel()
        barMorphAnimator = null
        val clampedTarget = targetProgress.coerceIn(0f, 1f)
        val startProgress = currentMorphProgress.coerceIn(0f, 1f)
        morphTargetProgress = clampedTarget
        morphScreenWidthPx = screenWidthPx
        morphScreenHeightPx = screenHeightPx

        val fromHostX = startHostX ?: lp.x
        val toHostX = endHostX ?: lp.x
        val glideDist = kotlin.math.abs(toHostX - fromHostX)
        val hasGlide = glideDist > 2

        if (kotlin.math.abs(clampedTarget - startProgress) < 0.001f && !hasGlide) {
            finalizeBarMorphState(bar, lp, clampedTarget, screenWidthPx, screenHeightPx)
            return
        }

        val anim = if (hasGlide) {
            val isCollapsing = clampedTarget < startProgress
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = if (isCollapsing) {
                    (240f + glideDist * 0.14f).toLong().coerceIn(250L, 340L)
                } else {
                    240L
                }
                interpolator = if (isCollapsing) linearInterpolator else morphInterpolator
                addUpdateListener { va ->
                    if (controlBarView !== bar || !bar.isAttachedToWindow) return@addUpdateListener
                    val rawT = (va.animatedValue as Float).coerceIn(0f, 1f)
                    val glideT = if (isCollapsing) glidePosInterpolator.getInterpolation(rawT) else rawT
                    val foldT = if (isCollapsing) collapseFoldInterpolator.getInterpolation(rawT) else rawT
                    val nextX = Math.round(fromHostX + (toHostX - fromHostX) * glideT)
                    if (nextX != lp.x) {
                        lp.x = nextX
                        bar.syncWindowPosition(lp.x, lp.y)
                        try {
                            windowManager.updateViewLayout(bar, lp)
                        } catch (_: Throwable) {
                        }
                    }
                    val progress = (startProgress + (clampedTarget - startProgress) * foldT).coerceIn(0f, 1f)
                    currentMorphProgress = progress
                    bar.applyMorphProgress(progress, dockRight, morphPillTopOffsetPx)
                }
                addListener(object : AnimatorListenerAdapter() {
                    private var canceled = false
                    override fun onAnimationCancel(animation: Animator) {
                        canceled = true
                    }
                    override fun onAnimationEnd(animation: Animator) {
                        if (barMorphAnimator === animation) {
                            barMorphAnimator = null
                        }
                        if (!canceled && controlBarView === bar && bar.isAttachedToWindow) {
                            finalizeBarMorphState(bar, lp, clampedTarget, screenWidthPx, screenHeightPx)
                        }
                    }
                })
            }
        } else {
            ValueAnimator.ofFloat(startProgress, clampedTarget).apply {
                duration = 240L
                interpolator = morphInterpolator
                addUpdateListener { va ->
                    if (controlBarView !== bar || !bar.isAttachedToWindow) return@addUpdateListener
                    val progress = (va.animatedValue as Float).coerceIn(0f, 1f)
                    currentMorphProgress = progress
                    bar.applyMorphProgress(progress, dockRight, morphPillTopOffsetPx)
                }
                addListener(object : AnimatorListenerAdapter() {
                    private var canceled = false
                    override fun onAnimationCancel(animation: Animator) {
                        canceled = true
                    }
                    override fun onAnimationEnd(animation: Animator) {
                        if (barMorphAnimator === animation) {
                            barMorphAnimator = null
                        }
                        if (!canceled && controlBarView === bar && bar.isAttachedToWindow) {
                            finalizeBarMorphState(bar, lp, clampedTarget, screenWidthPx, screenHeightPx)
                        }
                    }
                })
            }
        }
        barMorphAnimator = anim
        anim.start()
    }

    private fun finalizeBarMorphState(
        morphBar: ControlBarView,
        @Suppress("UNUSED_PARAMETER") morphLp: WindowManager.LayoutParams,
        targetProgress: Float,
        screenWidthPx: Int,
        screenHeightPx: Int
    ) {
        val toolsOpen = morphBar.isToolsExpanded()
        if (targetProgress <= 0f) {
            currentMorphProgress = 0f
            isBarCollapsed = true
            val restingBar = createSyncedControlBar(toolsOpen)
            restingBar.setCollapsed(true, dockRight)
            val collapsedW = restingBar.getCollapsedWidthPx()
            val collapsedH = restingBar.getCollapsedHeightPx()
            val restingLp = createBaseOverlayParams(collapsedW, collapsedH, touchable = true).apply {
                x = if (dockRight) (screenWidthPx - collapsedW).coerceAtLeast(0) else 0
                y = (morphExpandedTopY + morphPillTopOffsetPx)
                    .coerceIn(0, (screenHeightPx - collapsedH).coerceAtLeast(0))
            }
            swapToNewControlBarWindow(restingBar, restingLp) {
                ClickConfigStore.saveControlBarCollapseState(context, true, dockRight)
                host.onControlBarLayoutChanged()
            }
        } else {
            currentMorphProgress = 1f
            isBarCollapsed = false
            val restingBar = createSyncedControlBar(toolsOpen)
            restingBar.setCollapsed(false, dockRight)
            val expandedW = restingBar.getExpandedWidthPx()
            val expandedH = restingBar.getExpandedBarHeightPx()
            val restingLp = createBaseOverlayParams(expandedW, expandedH, touchable = true).apply {
                x = if (dockRight) {
                    (screenWidthPx - expandedW - morphEdgeMarginPx).coerceAtLeast(0)
                } else {
                    morphEdgeMarginPx.coerceAtMost((screenWidthPx - expandedW).coerceAtLeast(0))
                }
                y = morphExpandedTopY.coerceIn(0, (screenHeightPx - expandedH).coerceAtLeast(0))
            }
            swapToNewControlBarWindow(restingBar, restingLp) {
                ClickConfigStore.saveControlBarCollapseState(context, false, dockRight)
                ClickConfigStore.saveControlBarPosition(context, restingLp.x, restingLp.y)
                host.onControlBarLayoutChanged()
                scheduleAutoCollapse(IDLE_COLLAPSE_DELAY_MS)
            }
        }
    }

    private fun animateBarToolsUnfold(bar: ControlBarView) {
        barToolsScaleSpringY?.cancel()
        setBarRefreshRateBoost(true)
        bar.pivotY = 0f
        bar.scaleY = 0.94f
        barToolsScaleSpringY = SpringAnimation(bar, DynamicAnimation.SCALE_Y, 1f).apply {
            spring.dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
            spring.stiffness = 380f
            addEndListener { _, _, _, _ ->
                barToolsScaleSpringY = null
                if (barMorphAnimator == null && barPosAnimator == null) {
                    setBarRefreshRateBoost(false)
                }
            }
            start()
        }
    }

    private fun createChipButton(
        ctx: Context,
        label: String,
        selected: Boolean,
        colors: OverlayThemeColors,
        onClick: () -> Unit
    ): TextView {
        val d = context.resources.displayMetrics.density
        return TextView(ctx).apply {
            text = label
            gravity = Gravity.CENTER
            isClickable = true
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, (6f * d).roundToInt(), 0, (6f * d).roundToInt())
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            ).apply {
                marginEnd = (5f * d).roundToInt()
            }
            styleChipButton(this, selected, colors)
            setOnClickListener { onClick() }
        }
    }

    private fun styleChipButton(chip: TextView, selected: Boolean, colors: OverlayThemeColors) {
        val d = context.resources.displayMetrics.density
        chip.setTextColor(if (selected) colors.onPrimaryContainer else colors.onSecondaryContainer)
        chip.paint.isFakeBoldText = selected
        val chipBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 10f * d
            setColor(if (selected) colors.primaryContainer else colors.secondaryContainer)
            if (!selected) {
                setStroke(1, colors.outlineVariant)
            }
        }
        chip.background = colors.createRippleDrawable(chipBg)
    }

    companion object {
        const val IDLE_COLLAPSE_DELAY_MS = 4500L
        const val START_COLLAPSE_DELAY_MS = 1500L
    }
}
