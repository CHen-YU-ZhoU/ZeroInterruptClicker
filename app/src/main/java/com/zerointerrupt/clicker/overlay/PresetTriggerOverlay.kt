package com.zerointerrupt.clicker.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.zerointerrupt.clicker.model.ClickConfigStore
import com.zerointerrupt.clicker.model.ClickPreset
import com.zerointerrupt.clicker.model.PresetQuickTriggerConfig
import com.zerointerrupt.clicker.shizuku.ShizukuController
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Manages standalone per-preset floating quick-trigger capsules.
 * - Single tap toggles execution of that specific preset (start / stop).
 * - Drag repositions freely and persists normalized coordinates.
 * - While dragging, an Android 15/16 SystemUI-style lower-center circular "×" dismiss target rises
 *   beneath the capsule with magnetic capture, elastic rubber-band follow, shrink-behind-bubble
 *   feedback, and elastic pop-back on pull-out.
 */
class PresetTriggerOverlayManager(
    private val context: Context,
    private val windowManager: WindowManager,
    private var colors: OverlayThemeColors,
    private val onTapPreset: (presetId: String) -> Unit,
    private val onDestroyedPreset: (presetId: String) -> Unit,
    private val onDismissLayerAttached: () -> Unit = {},
    private val onQuickTriggerAttached: () -> Unit = {},
    private val onTouchEnded: () -> Unit = {}
) {
    private data class Entry(
        val presetId: String,
        var presetName: String,
        var config: PresetQuickTriggerConfig,
        val view: PresetTriggerBubbleView,
        val lp: WindowManager.LayoutParams,
        var springX: SpringAnimation? = null,
        var springY: SpringAnimation? = null,
        var pendingX: Int = 0,
        var pendingY: Int = 0,
        var layoutCommitScheduled: Boolean = false
    ) {
        var commitLayoutRunnable: Runnable? = null

        fun cancelPositionSprings(handler: Handler) {
            springX?.cancel()
            springY?.cancel()
            springX = null
            springY = null
            commitLayoutRunnable?.let { handler.removeCallbacks(it) }
            layoutCommitScheduled = false
        }
    }

    private val density = context.resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())
    private val entries = LinkedHashMap<String, Entry>()
    private var runningPresetId: String? = null

    private var dismissOverlayView: BottomMagneticDismissView? = null
    private var dismissOverlayLp: WindowManager.LayoutParams? = null
    private var dismissCenterX: Float = 0f
    private var dismissCenterY: Float = 0f

    fun hasAny(): Boolean = entries.isNotEmpty()

    fun activePresetIds(): Set<String> = entries.keys.toSet()

    fun hasActiveTouchGesture(): Boolean = entries.values.any { it.view.hasActiveTouchGesture() }

    fun bringAllToFront() {
        for (entry in entries.values) {
            if (!entry.view.isAttachedToWindow || entry.view.hasActiveTouchGesture()) continue
            try {
                windowManager.removeViewImmediate(entry.view)
                windowManager.addView(entry.view, entry.lp)
                OverlayCapturePrivacyHelper.trackView(entry.view, "QuickTriggerBubble:${entry.presetId}")
            } catch (_: Throwable) {
            }
        }
    }

    fun showOrUpdate(preset: ClickPreset, config: PresetQuickTriggerConfig) {
        val existing = entries[preset.id]
        if (existing != null) {
            existing.presetName = preset.name
            existing.config = config
            existing.view.updateModel(
                name = preset.name,
                config = config,
                colors = colors,
                isRunning = (runningPresetId == preset.id)
            )
            repositionEntry(existing)
            return
        }

        // Pre-attach the dismiss layer BEFORE the first bubble so WindowManager Z-order
        // guarantees every floating capsule renders ABOVE the dismiss circle (matching SystemUI).
        ensureDismissLayerAttachedBeneath()

        val metrics = ShizukuController.getDisplayScreenMetrics(context)
        val view = PresetTriggerBubbleView(
            context = context,
            initialName = preset.name,
            initialConfig = config,
            initialColors = colors,
            isRunningInitial = (runningPresetId == preset.id),
            onTap = { onTapPreset(preset.id) },
            onDragStarted = {
                entries[preset.id]?.let { setEntryRefreshRateBoost(it, true) }
                showDismissTarget()
            },
            onDragMove = { rawX, rawY, prevArmed ->
                handleDragMove(preset.id, rawX, rawY, prevArmed)
            },
            onDragEnded = { finalX, finalY, shouldDestroy ->
                if (shouldDestroy) {
                    destroyWithAnimation(preset.id)
                } else {
                    entries[preset.id]?.let { setEntryRefreshRateBoost(it, false) }
                    hideDismissTarget(animated = true, dismissed = false)
                    persistEntryPosition(preset.id, finalX, finalY)
                }
            },
            onTouchEnded = { onTouchEnded() }
        )

        val estW = view.estimatedWidthPx()
        val estH = view.estimatedHeightPx()
        val lp = createWindowParams(
            width = WindowManager.LayoutParams.WRAP_CONTENT,
            height = WindowManager.LayoutParams.WRAP_CONTENT,
            touchable = true
        ).apply {
            x = (metrics.widthPx * config.normX - estW * 0.5f)
                .roundToInt()
                .coerceIn(0, (metrics.widthPx - estW).coerceAtLeast(0))
            y = (metrics.heightPx * config.normY - estH * 0.5f)
                .roundToInt()
                .coerceIn(0, (metrics.heightPx - estH).coerceAtLeast(0))
            HighRefreshRateHelper.applyOverlayAnimationBoost(context, this, boost = true)
        }
        view.syncWindowPosition(lp.x, lp.y)

        try {
            windowManager.addView(view, lp)
            OverlayCapturePrivacyHelper.trackView(view, "QuickTriggerBubble:${preset.id}")
            val entry = Entry(
                presetId = preset.id,
                presetName = preset.name,
                config = config,
                view = view,
                lp = lp,
                pendingX = lp.x,
                pendingY = lp.y
            )
            entries[preset.id] = entry
            onQuickTriggerAttached()
            view.scaleX = 0.72f
            view.scaleY = 0.72f
            view.alpha = 0f
            view.animate()
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(200L)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction { setEntryRefreshRateBoost(entry, false) }
                .start()
        } catch (_: Throwable) {
        }
    }

    fun hide(presetId: String) {
        val entry = entries.remove(presetId) ?: return
        entry.cancelPositionSprings(mainHandler)
        removeViewSafely(entry.view)
        if (entries.isEmpty()) {
            detachDismissLayerCompletely()
        }
    }

    fun setRunningPreset(presetId: String?) {
        runningPresetId = presetId
        for ((id, entry) in entries) {
            entry.view.setRunning(id == presetId)
        }
    }

    fun updateTheme(newColors: OverlayThemeColors) {
        colors = newColors
        for ((id, entry) in entries) {
            entry.view.updateModel(
                name = entry.presetName,
                config = entry.config,
                colors = newColors,
                isRunning = (id == runningPresetId)
            )
        }
        dismissOverlayView?.updateColors(newColors)
    }

    fun syncPresetsAndGeometry(allPresets: List<ClickPreset>) {
        val byId = allPresets.associateBy { it.id }
        val toRemove = mutableListOf<String>()
        for ((id, entry) in entries) {
            val preset = byId[id]
            if (preset == null) {
                toRemove += id
            } else {
                if (entry.presetName != preset.name) {
                    entry.presetName = preset.name
                    entry.view.updateModel(
                        name = preset.name,
                        config = entry.config,
                        colors = colors,
                        isRunning = (id == runningPresetId)
                    )
                }
                repositionEntry(entry)
            }
        }
        toRemove.forEach { id ->
            hide(id)
            onDestroyedPreset(id)
        }
    }

    fun dismissAll() {
        detachDismissLayerCompletely()
        val copy = entries.values.toList()
        entries.clear()
        copy.forEach {
            it.cancelPositionSprings(mainHandler)
            removeViewSafely(it.view)
        }
        runningPresetId = null
    }

    private fun setEntryRefreshRateBoost(entry: Entry, boost: Boolean) {
        if (!entry.view.isAttachedToWindow) return
        if (HighRefreshRateHelper.applyOverlayAnimationBoost(context, entry.lp, boost)) {
            try {
                windowManager.updateViewLayout(entry.view, entry.lp)
            } catch (_: Throwable) {
            }
        }
    }

    private fun setDismissRefreshRateBoost(boost: Boolean) {
        val view = dismissOverlayView ?: return
        val lp = dismissOverlayLp ?: return
        if (!view.isAttachedToWindow) return
        if (HighRefreshRateHelper.applyOverlayAnimationBoost(context, lp, boost)) {
            try {
                windowManager.updateViewLayout(view, lp)
            } catch (_: Throwable) {
            }
        }
    }

    private fun scheduleCoalescedLayoutCommit(entry: Entry) {
        if (entry.layoutCommitScheduled) return
        entry.layoutCommitScheduled = true
        val runnable = entry.commitLayoutRunnable ?: Runnable {
            entry.layoutCommitScheduled = false
            if (!entry.view.isAttachedToWindow) return@Runnable
            if (entry.lp.x != entry.pendingX || entry.lp.y != entry.pendingY) {
                entry.lp.x = entry.pendingX
                entry.lp.y = entry.pendingY
                entry.view.syncWindowPosition(entry.lp.x, entry.lp.y)
                try {
                    windowManager.updateViewLayout(entry.view, entry.lp)
                } catch (_: Throwable) {
                }
            }
        }.also { entry.commitLayoutRunnable = it }
        mainHandler.post(runnable)
    }

    private fun repositionEntry(entry: Entry) {
        entry.cancelPositionSprings(mainHandler)
        val metrics = ShizukuController.getDisplayScreenMetrics(context)
        val w = if (entry.view.width > 0) entry.view.width else entry.view.estimatedWidthPx()
        val h = if (entry.view.height > 0) entry.view.height else entry.view.estimatedHeightPx()
        entry.lp.x = (metrics.widthPx * entry.config.normX - w * 0.5f)
            .roundToInt()
            .coerceIn(0, (metrics.widthPx - w).coerceAtLeast(0))
        entry.lp.y = (metrics.heightPx * entry.config.normY - h * 0.5f)
            .roundToInt()
            .coerceIn(0, (metrics.heightPx - h).coerceAtLeast(0))
        entry.pendingX = entry.lp.x
        entry.pendingY = entry.lp.y
        entry.view.syncWindowPosition(entry.lp.x, entry.lp.y)
        try {
            windowManager.updateViewLayout(entry.view, entry.lp)
        } catch (_: Throwable) {
        }
    }

    private fun animateEntryPositionTo(
        entry: Entry,
        targetX: Int,
        targetY: Int,
        stiffness: Float = 720f,
        damping: Float = 0.80f
    ) {
        if (entry.springX == null) {
            entry.pendingX = entry.lp.x
            val holderX = FloatValueHolder(entry.lp.x.toFloat())
            entry.springX = SpringAnimation(holderX).apply {
                spring = SpringForce(targetX.toFloat()).apply {
                    this.stiffness = stiffness
                    this.dampingRatio = damping
                }
                addUpdateListener { _, value, _ ->
                    val nx = value.roundToInt()
                    if (entry.pendingX != nx) {
                        entry.pendingX = nx
                        scheduleCoalescedLayoutCommit(entry)
                    }
                }
            }
        }
        if (entry.springY == null) {
            entry.pendingY = entry.lp.y
            val holderY = FloatValueHolder(entry.lp.y.toFloat())
            entry.springY = SpringAnimation(holderY).apply {
                spring = SpringForce(targetY.toFloat()).apply {
                    this.stiffness = stiffness
                    this.dampingRatio = damping
                }
                addUpdateListener { _, value, _ ->
                    val ny = value.roundToInt()
                    if (entry.pendingY != ny) {
                        entry.pendingY = ny
                        scheduleCoalescedLayoutCommit(entry)
                    }
                }
            }
        }
        entry.springX?.spring?.stiffness = stiffness
        entry.springX?.spring?.dampingRatio = damping
        entry.springY?.spring?.stiffness = stiffness
        entry.springY?.spring?.dampingRatio = damping
        entry.springX?.animateToFinalPosition(targetX.toFloat())
        entry.springY?.animateToFinalPosition(targetY.toFloat())
    }

    /**
     * Updates capsule position with Android SystemUI MagnetizedObject-style magnetic capture:
     * - Entering captureRadius springs the capsule smoothly onto the "×" circle center while the
     *   circle shrinks cleanly behind the capsule and follows finger micro-movements together.
     * - Pulling past releaseRadius springs the capsule back to the finger and pops the "×" circle
     *   back up to full size with elastic bounce.
     */
    private fun handleDragMove(
        presetId: String,
        rawLpX: Int,
        rawLpY: Int,
        currentlyArmed: Boolean
    ): Boolean {
        val entry = entries[presetId] ?: return false
        val metrics = ShizukuController.getDisplayScreenMetrics(context)
        val w = if (entry.view.width > 0) entry.view.width else entry.view.estimatedWidthPx()
        val h = if (entry.view.height > 0) entry.view.height else entry.view.estimatedHeightPx()

        val clampedX = rawLpX.coerceIn(0, (metrics.widthPx - w).coerceAtLeast(0))
        val clampedY = rawLpY.coerceIn(0, (metrics.heightPx - h).coerceAtLeast(0))
        val bubbleCenterX = clampedX + w * 0.5f
        val bubbleCenterY = clampedY + h * 0.5f

        val dxToTarget = bubbleCenterX - dismissCenterX
        val dyToTarget = bubbleCenterY - dismissCenterY
        val dist = hypot(dxToTarget.toDouble(), dyToTarget.toDouble()).toFloat()

        // Hysteresis matches SystemUI MagnetizedObject so boundary never jitters
        val captureRadius = 86f * density
        val releaseRadius = 114f * density
        val nowArmed = if (currentlyArmed) dist <= releaseRadius else dist <= captureRadius

        if (nowArmed) {
            val followFactor = 0.16f
            val maxPull = 16f * density
            val pullX = (dxToTarget * followFactor).coerceIn(-maxPull, maxPull)
            val pullY = (dyToTarget * followFactor).coerceIn(-maxPull, maxPull)
            val targetLpX = (dismissCenterX + pullX - w * 0.5f)
                .roundToInt()
                .coerceIn(0, (metrics.widthPx - w).coerceAtLeast(0))
            val targetLpY = (dismissCenterY + pullY - h * 0.5f)
                .roundToInt()
                .coerceIn(0, (metrics.heightPx - h).coerceAtLeast(0))

            animateEntryPositionTo(
                entry = entry,
                targetX = targetLpX,
                targetY = targetLpY,
                stiffness = if (!currentlyArmed) 620f else 1100f,
                damping = if (!currentlyArmed) 0.74f else 0.90f
            )
            dismissOverlayView?.setMagnetState(
                armed = true,
                pullOffsetX = pullX,
                pullOffsetY = pullY
            )
        } else {
            if (currentlyArmed) {
                // Just escaped the magnetic field: smoothly spring back to the finger
                animateEntryPositionTo(
                    entry = entry,
                    targetX = clampedX,
                    targetY = clampedY,
                    stiffness = 1200f,
                    damping = 0.88f
                )
            } else {
                val springRunning = (entry.springX?.isRunning == true) || (entry.springY?.isRunning == true)
                if (springRunning) {
                    val gap = hypot(
                        (clampedX - entry.lp.x).toDouble(),
                        (clampedY - entry.lp.y).toDouble()
                    ).toFloat()
                    if (gap < 8f * density) {
                        entry.cancelPositionSprings(mainHandler)
                        entry.lp.x = clampedX
                        entry.lp.y = clampedY
                        entry.pendingX = clampedX
                        entry.pendingY = clampedY
                        entry.view.syncWindowPosition(entry.lp.x, entry.lp.y)
                        try {
                            windowManager.updateViewLayout(entry.view, entry.lp)
                        } catch (_: Throwable) {
                        }
                    } else {
                        animateEntryPositionTo(
                            entry = entry,
                            targetX = clampedX,
                            targetY = clampedY,
                            stiffness = 1500f,
                            damping = 0.94f
                        )
                    }
                } else {
                    entry.lp.x = clampedX
                    entry.lp.y = clampedY
                    entry.pendingX = clampedX
                    entry.pendingY = clampedY
                    entry.view.syncWindowPosition(entry.lp.x, entry.lp.y)
                    try {
                        windowManager.updateViewLayout(entry.view, entry.lp)
                    } catch (_: Throwable) {
                    }
                }
            }
            dismissOverlayView?.setMagnetState(armed = false, pullOffsetX = 0f, pullOffsetY = 0f)
        }
        return nowArmed
    }

    private fun persistEntryPosition(presetId: String, lpX: Int, lpY: Int) {
        val entry = entries[presetId] ?: return
        entry.cancelPositionSprings(mainHandler)
        val metrics = ShizukuController.getDisplayScreenMetrics(context)
        val w = if (entry.view.width > 0) entry.view.width else entry.view.estimatedWidthPx()
        val h = if (entry.view.height > 0) entry.view.height else entry.view.estimatedHeightPx()
        val cx = (lpX + w * 0.5f) / metrics.widthPx.coerceAtLeast(1).toFloat()
        val cy = (lpY + h * 0.5f) / metrics.heightPx.coerceAtLeast(1).toFloat()
        val updated = entry.config.copy(
            normX = cx.coerceIn(0.04f, 0.96f),
            normY = cy.coerceIn(0.06f, 0.94f)
        )
        entry.config = updated
        ClickConfigStore.saveQuickTriggerConfig(context, updated)
    }

    private fun destroyWithAnimation(presetId: String) {
        val entry = entries.remove(presetId) ?: return
        entry.cancelPositionSprings(mainHandler)
        val noEntriesLeft = entries.isEmpty()
        // Matches Video 1 f279-f281: bubble collapses quickly downward into the shrunk circle,
        // briefly revealing the small "×" circle as it slides down off-screen.
        entry.view.animate()
            .scaleX(0.14f)
            .scaleY(0.14f)
            .translationY(24f * density)
            .alpha(0f)
            .setDuration(125L)
            .setInterpolator(DecelerateInterpolator())
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    removeViewSafely(entry.view)
                }
            })
            .start()
        hideDismissTarget(animated = true, dismissed = true, detachAfter = noEntriesLeft)
        onDestroyedPreset(presetId)
    }

    private fun ensureDismissLayerAttachedBeneath() {
        val metrics = ShizukuController.getDisplayScreenMetrics(context)
        val bottomMarginPx = (56f * density).roundToInt()
        val circleSizePx = (78f * density).roundToInt()
        dismissCenterX = metrics.widthPx * 0.5f
        dismissCenterY = metrics.heightPx - bottomMarginPx - circleSizePx * 0.5f

        if (dismissOverlayView != null) return

        val overlayHeightPx = (224f * density).roundToInt()
        val view = BottomMagneticDismissView(
            context = colors.themedContext,
            initialColors = colors,
            circleSizePx = circleSizePx,
            bottomMarginPx = bottomMarginPx
        ).apply {
            visibility = View.GONE
        }
        val lp = createWindowParams(
            width = WindowManager.LayoutParams.MATCH_PARENT,
            height = overlayHeightPx,
            touchable = false
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            x = 0
            y = 0
        }
        try {
            windowManager.addView(view, lp)
            OverlayCapturePrivacyHelper.trackView(view, "QuickTriggerDismiss")
            dismissOverlayView = view
            dismissOverlayLp = lp
            onDismissLayerAttached()
        } catch (_: Throwable) {
        }
    }

    private fun showDismissTarget() {
        val metrics = ShizukuController.getDisplayScreenMetrics(context)
        val bottomMarginPx = (56f * density).roundToInt()
        val circleSizePx = (78f * density).roundToInt()
        dismissCenterX = metrics.widthPx * 0.5f
        dismissCenterY = metrics.heightPx - bottomMarginPx - circleSizePx * 0.5f

        if (dismissOverlayView == null) {
            ensureDismissLayerAttachedBeneath()
        }
        setDismissRefreshRateBoost(true)
        dismissOverlayView?.let { view ->
            view.visibility = View.VISIBLE
            OverlayCapturePrivacyHelper.trackView(view, "QuickTriggerDismiss")
            view.animateIn()
        }
    }

    private fun hideDismissTarget(
        animated: Boolean,
        dismissed: Boolean = false,
        detachAfter: Boolean = false
    ) {
        val view = dismissOverlayView ?: return
        if (!animated) {
            view.cancelAnimations()
            if (detachAfter) {
                detachDismissLayerCompletely()
            } else {
                setDismissRefreshRateBoost(false)
                view.visibility = View.GONE
            }
            return
        }
        view.animateOut(dismissed = dismissed) {
            if (detachAfter && entries.isEmpty()) {
                detachDismissLayerCompletely()
            } else if (dismissOverlayView === view) {
                setDismissRefreshRateBoost(false)
                view.visibility = View.GONE
            }
        }
    }

    private fun detachDismissLayerCompletely() {
        val view = dismissOverlayView ?: return
        dismissOverlayView = null
        dismissOverlayLp = null
        view.cancelAnimations()
        removeViewSafely(view)
    }

    private fun createWindowParams(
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

    private fun removeViewSafely(view: View?) {
        if (view == null) return
        OverlayCapturePrivacyHelper.untrackView(view)
        try {
            windowManager.removeViewImmediate(view)
        } catch (_: Throwable) {
        }
    }
}

/**
 * Frame-accurate Android SystemUI Bubbles / PiP lower-center circular "×" dismiss target:
 * - Soft dark vertical bottom gradient scrim
 * - Large pale dynamic-tonal 78dp circle with crisp dark/light "×" (never red)
 * - Overshoot spring rise entrance
 * - Shrinks smoothly behind the dragged capsule when magnetically captured (scale -> 0.56f)
 * - Springs elastically back to 1.0f when pulled out
 * - Slides down cleanly off-screen on release
 */
@SuppressLint("ViewConstructor")
internal class BottomMagneticDismissView(
    context: Context,
    initialColors: OverlayThemeColors,
    private val circleSizePx: Int,
    bottomMarginPx: Int
) : FrameLayout(context) {

    private val density = context.resources.displayMetrics.density
    private val circleView: DismissCircleIconView
    private var colors: OverlayThemeColors = initialColors
    private var armed: Boolean = false
    private var hideToken: Int = 0

    private val transXSpring: SpringAnimation
    private val transYSpring: SpringAnimation
    private val scaleXSpring: SpringAnimation
    private val scaleYSpring: SpringAnimation

    init {
        clipChildren = false
        clipToPadding = false
        alpha = 0f
        HighRefreshRateHelper.applyHighFrameRateCategory(this)

        background = buildScrimDrawable(initialColors.isDark)

        circleView = DismissCircleIconView(context, initialColors).apply {
            elevation = 10f * density
            translationY = 136f * density
            scaleX = 1f
            scaleY = 1f
            HighRefreshRateHelper.applyHighFrameRateCategory(this)
        }
        val lp = LayoutParams(circleSizePx, circleSizePx, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = bottomMarginPx
        }
        addView(circleView, lp)

        transXSpring = SpringAnimation(circleView, DynamicAnimation.TRANSLATION_X, 0f).apply {
            spring = SpringForce(0f).apply {
                dampingRatio = 0.74f
                stiffness = 520f
            }
        }
        transYSpring = SpringAnimation(circleView, DynamicAnimation.TRANSLATION_Y, 0f).apply {
            spring = SpringForce(0f).apply {
                dampingRatio = 0.70f
                stiffness = 380f
            }
        }
        scaleXSpring = SpringAnimation(circleView, DynamicAnimation.SCALE_X, 1f).apply {
            spring = SpringForce(1f).apply {
                dampingRatio = 0.62f
                stiffness = 380f
            }
        }
        scaleYSpring = SpringAnimation(circleView, DynamicAnimation.SCALE_Y, 1f).apply {
            spring = SpringForce(1f).apply {
                dampingRatio = 0.62f
                stiffness = 380f
            }
        }
    }

    private fun buildScrimDrawable(isDark: Boolean): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(
            Color.TRANSPARENT,
            Color.argb(if (isDark) 128 else 88, 0, 0, 0)
        )
    )

    fun updateColors(newColors: OverlayThemeColors) {
        colors = newColors
        background = buildScrimDrawable(newColors.isDark)
        circleView.updateColors(newColors)
    }

    fun animateIn() {
        hideToken++
        animate().cancel()
        circleView.animate().cancel()
        transXSpring.cancel()
        transYSpring.cancel()
        scaleXSpring.cancel()
        scaleYSpring.cancel()

        armed = false
        circleView.setArmed(false)
        circleView.translationX = 0f
        circleView.translationY = 136f * density
        circleView.scaleX = 0.88f
        circleView.scaleY = 0.88f
        circleView.alpha = 1f

        animate()
            .alpha(1f)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .setListener(null)
            .start()

        transYSpring.spring.dampingRatio = 0.70f
        transYSpring.spring.stiffness = 380f
        transYSpring.animateToFinalPosition(0f)

        scaleXSpring.spring.dampingRatio = 0.72f
        scaleXSpring.spring.stiffness = 420f
        scaleYSpring.spring.dampingRatio = 0.72f
        scaleYSpring.spring.stiffness = 420f
        scaleXSpring.animateToFinalPosition(1f)
        scaleYSpring.animateToFinalPosition(1f)
    }

    fun setMagnetState(armed: Boolean, pullOffsetX: Float, pullOffsetY: Float) {
        if (this.armed != armed) {
            this.armed = armed
            circleView.setArmed(armed)
            // Exact Video 1 f31-f33 & f52-f60 physics:
            // - On magnetic capture: circle shrinks cleanly behind the bubble (0.56f)
            // - On pull-out escape: circle pops elastically back up to full 1.0f with bounce
            val targetScale = if (armed) 0.56f else 1.0f
            val damping = if (armed) 0.78f else 0.56f
            val stiffness = if (armed) 480f else 340f
            scaleXSpring.spring.dampingRatio = damping
            scaleXSpring.spring.stiffness = stiffness
            scaleYSpring.spring.dampingRatio = damping
            scaleYSpring.spring.stiffness = stiffness
            scaleXSpring.animateToFinalPosition(targetScale)
            scaleYSpring.animateToFinalPosition(targetScale)
        }
        transXSpring.animateToFinalPosition(if (armed) pullOffsetX else 0f)
        transYSpring.spring.dampingRatio = if (armed) 0.80f else 0.72f
        transYSpring.spring.stiffness = if (armed) 600f else 420f
        transYSpring.animateToFinalPosition(if (armed) pullOffsetY else 0f)
    }

    fun animateOut(dismissed: Boolean, onDone: () -> Unit) {
        val token = ++hideToken
        transXSpring.cancel()
        transYSpring.cancel()
        scaleXSpring.cancel()
        scaleYSpring.cancel()
        animate().cancel()
        circleView.animate().cancel()

        val targetScale = if (dismissed) 0.42f else 0.86f
        val durationMs = if (dismissed) 190L else 170L
        circleView.animate()
            .translationX(0f)
            .translationY(140f * density)
            .scaleX(targetScale)
            .scaleY(targetScale)
            .alpha(if (dismissed) 0.25f else 1f)
            .setDuration(durationMs)
            .setInterpolator(DecelerateInterpolator())
            .start()
        animate()
            .alpha(0f)
            .setDuration(durationMs)
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (hideToken == token) {
                        onDone()
                    }
                }
            })
            .start()
    }

    fun cancelAnimations() {
        hideToken++
        transXSpring.cancel()
        transYSpring.cancel()
        scaleXSpring.cancel()
        scaleYSpring.cancel()
        animate().cancel()
        circleView.animate().cancel()
    }
}

@SuppressLint("ViewConstructor")
private class DismissCircleIconView(
    context: Context,
    initialColors: OverlayThemeColors
) : View(context) {

    private val density = context.resources.displayMetrics.density
    private var colors: OverlayThemeColors = initialColors
    private var armed: Boolean = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * density
        strokeCap = Paint.Cap.ROUND
    }

    init {
        refreshPaints()
    }

    fun updateColors(newColors: OverlayThemeColors) {
        colors = newColors
        refreshPaints()
        invalidate()
    }

    fun setArmed(armed: Boolean) {
        if (this.armed == armed) return
        this.armed = armed
        refreshPaints()
        invalidate()
    }

    private fun refreshPaints() {
        if (armed) {
            // Solid vivid Material 3 error red when dragged into the dismiss circle
            bgPaint.color = colors.error
            crossPaint.color = Color.WHITE
        } else {
            // Opaque pale dynamic tonal surface matching Android SystemUI notification DismissCircleView
            bgPaint.color = if (colors.isDark) {
                ColorUtils.blendARGB(colors.surfaceContainerHighest, colors.secondaryContainer, 0.34f)
            } else {
                ColorUtils.blendARGB(Color.WHITE, colors.primaryContainer, 0.28f)
            }
            crossPaint.color = ColorUtils.setAlphaComponent(colors.onSurface, 224)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width * 0.5f
        val cy = height * 0.5f
        val radius = (minOf(width, height) * 0.5f).coerceAtLeast(4f)

        canvas.drawCircle(cx, cy, radius, bgPaint)

        // Delicate centered "×" matching Video 1 proportions
        val arm = radius * 0.22f
        canvas.drawLine(cx - arm, cy - arm, cx + arm, cy + arm, crossPaint)
        canvas.drawLine(cx + arm, cy - arm, cx - arm, cy + arm, crossPaint)
    }
}

/**
 * Unified LED status indicator matching ControlBarView.ExpandedHeaderView design language:
 * - Idle: subtle solid circular dot in muted dynamic tone.
 * - Running: vivid green dot + soft translucent pale-green outer halo ring.
 */
@SuppressLint("ViewConstructor")
private class StatusLedDotView(
    context: Context,
    initialColors: OverlayThemeColors,
    isRunningInitial: Boolean
) : View(context) {

    private var colors: OverlayThemeColors = initialColors
    private var running: Boolean = isRunningInitial
    private var runningFrac: Float = if (isRunningInitial) 1f else 0f
    private var fracAnimator: ValueAnimator? = null

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    fun updateColors(newColors: OverlayThemeColors) {
        colors = newColors
        invalidate()
    }

    fun setRunning(isRunning: Boolean, animate: Boolean) {
        if (this.running == isRunning && (!animate || (fracAnimator?.isRunning != true))) {
            runningFrac = if (isRunning) 1f else 0f
            invalidate()
            return
        }
        this.running = isRunning
        fracAnimator?.cancel()
        val target = if (isRunning) 1f else 0f
        if (!animate) {
            runningFrac = target
            invalidate()
            return
        }
        fracAnimator = ValueAnimator.ofFloat(runningFrac, target).apply {
            duration = 190L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                runningFrac = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        fracAnimator?.cancel()
        fracAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width * 0.5f
        val cy = height * 0.5f
        val maxR = minOf(width, height) * 0.5f
        if (maxR <= 1f) return

        // Inner dot ~54% of view radius; outer halo expands to ~96% (~1.76x inner, matching ControlBarView 6.2/3.6)
        val innerR = maxR * 0.54f
        val p = runningFrac.coerceIn(0f, 1f)

        if (p > 0.01f) {
            val haloAlpha = ((if (colors.isDark) 92f else 78f) * p).roundToInt().coerceIn(0, 255)
            val haloR = innerR + (maxR * 0.96f - innerR) * p
            haloPaint.color = ColorUtils.setAlphaComponent(colors.activeRunningGreen, haloAlpha)
            canvas.drawCircle(cx, cy, haloR, haloPaint)
        }

        val idleDotColor = ColorUtils.setAlphaComponent(
            ColorUtils.blendARGB(colors.onSurfaceVariant, colors.primary, 0.52f),
            if (colors.isDark) 175 else 155
        )
        dotPaint.color = ColorUtils.blendARGB(idleDotColor, colors.activeRunningGreen, p)
        canvas.drawCircle(cx, cy, innerR, dotPaint)
    }
}

@SuppressLint("ViewConstructor")
private class PresetTriggerBubbleView(
    context: Context,
    initialName: String,
    initialConfig: PresetQuickTriggerConfig,
    initialColors: OverlayThemeColors,
    isRunningInitial: Boolean,
    private val onTap: () -> Unit,
    private val onDragStarted: () -> Unit,
    private val onDragMove: (rawLpX: Int, rawLpY: Int, currentlyArmed: Boolean) -> Boolean,
    private val onDragEnded: (finalX: Int, finalY: Int, shouldDestroy: Boolean) -> Unit,
    private val onTouchEnded: () -> Unit = {}
) : FrameLayout(initialColors.themedContext) {

    private val density = context.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat().coerceAtLeast(8f * density)
    private val contentRow: LinearLayout
    private val statusDot: StatusLedDotView
    private val labelTv: TextView

    private var presetName: String = initialName
    private var config: PresetQuickTriggerConfig = initialConfig
    private var colors: OverlayThemeColors = initialColors
    private var isRunning: Boolean = isRunningInitial
    private var isDismissArmed: Boolean = false

    private var currentLpX: Int = 0
    private var currentLpY: Int = 0
    private var downRawX: Float = 0f
    private var downRawY: Float = 0f
    private var startLpX: Int = 0
    private var startLpY: Int = 0
    private var isDragging: Boolean = false
    private var isTouchActive: Boolean = false

    init {
        clipChildren = false
        clipToPadding = false
        elevation = 6f * density
        HighRefreshRateHelper.applyHighFrameRateCategory(this)

        contentRow = LinearLayout(initialColors.themedContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            clipChildren = false
            clipToPadding = false
        }

        statusDot = StatusLedDotView(initialColors.themedContext, initialColors, isRunningInitial).also {
            HighRefreshRateHelper.applyHighFrameRateCategory(it)
        }
        labelTv = TextView(initialColors.themedContext).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            paint.isFakeBoldText = true
            includeFontPadding = false
        }

        contentRow.addView(statusDot)
        contentRow.addView(labelTv)
        addView(contentRow, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        applyLayoutAndStyle()
    }

    fun syncWindowPosition(x: Int, y: Int) {
        currentLpX = x
        currentLpY = y
    }

    fun hasActiveTouchGesture(): Boolean = isTouchActive || isDragging

    override fun onDetachedFromWindow() {
        isTouchActive = false
        isDragging = false
        super.onDetachedFromWindow()
    }

    fun estimatedHeightPx(): Int = (config.sizeDp * density).roundToInt()

    fun estimatedWidthPx(): Int {
        val h = estimatedHeightPx()
        return if (config.shapeMode == PresetQuickTriggerConfig.SHAPE_CIRCLE) {
            h
        } else {
            (h * 2.2f).roundToInt().coerceIn(h, (132f * density).roundToInt())
        }
    }

    fun updateModel(
        name: String,
        config: PresetQuickTriggerConfig,
        colors: OverlayThemeColors,
        isRunning: Boolean
    ) {
        this.presetName = name
        this.config = config
        this.colors = colors
        this.isRunning = isRunning
        statusDot.updateColors(colors)
        statusDot.setRunning(isRunning, animate = false)
        applyLayoutAndStyle()
    }

    fun setRunning(running: Boolean) {
        if (this.isRunning == running) return
        this.isRunning = running
        statusDot.setRunning(running, animate = true)
        animate()
            .scaleX(if (running) 1.04f else 1f)
            .scaleY(if (running) 1.04f else 1f)
            .setDuration(110L)
            .withEndAction {
                if (!isDismissArmed) {
                    animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
                }
            }
            .start()
    }

    private fun applyLayoutAndStyle() {
        val hPx = (config.sizeDp * density).roundToInt()
        val isCircle = config.shapeMode == PresetQuickTriggerConfig.SHAPE_CIRCLE
        val textSp = (config.sizeDp * 0.28f).coerceIn(9.5f, 14.5f)
        // Outer halo box diameter (~11dp..16dp) so inner dot + pale-green halo ring have clean breathing room
        val dotBoxPx = (config.sizeDp * 0.28f * density).roundToInt()
            .coerceIn((11f * density).roundToInt(), (16f * density).roundToInt())

        statusDot.visibility = View.VISIBLE
        if (isCircle) {
            contentRow.orientation = LinearLayout.VERTICAL
            contentRow.layoutParams = LayoutParams(hPx, hPx, Gravity.CENTER)
            contentRow.setPadding((4f * density).roundToInt(), (3f * density).roundToInt(), (4f * density).roundToInt(), (3f * density).roundToInt())
            contentRow.minimumWidth = hPx
            val circleDotBoxPx = (dotBoxPx * 0.84f).roundToInt().coerceAtLeast((9.5f * density).roundToInt())
            statusDot.layoutParams = LinearLayout.LayoutParams(circleDotBoxPx, circleDotBoxPx).apply {
                bottomMargin = (1.5f * density).roundToInt()
            }
            labelTv.text = presetName.take(2)
            labelTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, (textSp * 0.84f).coerceAtLeast(8.5f))
            labelTv.maxWidth = (hPx - (8f * density).roundToInt()).coerceAtLeast(16)
        } else {
            val hPad = (config.sizeDp * 0.25f * density).roundToInt().coerceAtLeast((8f * density).roundToInt())
            contentRow.orientation = LinearLayout.HORIZONTAL
            contentRow.layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, hPx, Gravity.CENTER)
            contentRow.setPadding(hPad, 0, hPad, 0)
            contentRow.minimumWidth = (hPx * 1.45f).roundToInt()
            statusDot.layoutParams = LinearLayout.LayoutParams(dotBoxPx, dotBoxPx).apply {
                marginEnd = (3.5f * density).roundToInt()
            }
            labelTv.text = presetName
            labelTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
            labelTv.maxWidth = (config.sizeDp * 2.9f * density).roundToInt()
                .coerceIn((64f * density).roundToInt(), (132f * density).roundToInt())
        }

        applyVisualState()
        requestLayout()
    }

    private fun applyVisualState() {
        val hPx = (config.sizeDp * density).roundToInt()
        val cornerPx = when (config.shapeMode) {
            PresetQuickTriggerConfig.SHAPE_CIRCLE -> hPx * 0.5f
            PresetQuickTriggerConfig.SHAPE_SQUIRCLE -> hPx * 0.34f
            else -> hPx * 0.5f
        }

        // Borderless, pale & refined Monet dynamic tint (unified idle & running body; only the LED dot changes)
        val bgColor = if (colors.isDark) {
            ColorUtils.setAlphaComponent(
                ColorUtils.blendARGB(colors.surfaceContainerHigh, colors.primaryContainer, 0.20f),
                236
            )
        } else {
            ColorUtils.setAlphaComponent(
                ColorUtils.blendARGB(Color.WHITE, colors.primaryContainer, 0.32f),
                238
            )
        }
        val fgColor = ColorUtils.blendARGB(colors.onSurface, colors.onPrimaryContainer, 0.32f)

        contentRow.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerPx
            setColor(bgColor)
        }
        labelTv.setTextColor(fgColor)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isTouchActive = true
                downRawX = event.rawX
                downRawY = event.rawY
                startLpX = currentLpX
                startLpY = currentLpY
                isDragging = false
                isDismissArmed = false
                animate().scaleX(0.94f).scaleY(0.94f).setDuration(90L).start()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (!isDragging && hypot(dx.toDouble(), dy.toDouble()) >= touchSlop) {
                    isDragging = true
                    onDragStarted()
                }
                if (isDragging) {
                    val nextX = (startLpX + dx).roundToInt()
                    val nextY = (startLpY + dy).roundToInt()
                    val nowArmed = onDragMove(nextX, nextY, isDismissArmed)
                    if (nowArmed != isDismissArmed) {
                        isDismissArmed = nowArmed
                        if (nowArmed) {
                            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        } else {
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                        animate()
                            .alpha(if (nowArmed) 0.55f else 1f)
                            .scaleX(if (nowArmed) 0.92f else 0.96f)
                            .scaleY(if (nowArmed) 0.92f else 0.96f)
                            .setDuration(110L)
                            .start()
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL
                val wasDragging = isDragging
                isTouchActive = false
                isDragging = false
                if (!wasDragging && !cancelled) {
                    animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    onTap()
                } else if (wasDragging) {
                    val shouldDestroy = !cancelled && isDismissArmed
                    if (shouldDestroy) {
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    } else {
                        isDismissArmed = false
                        animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(120L).start()
                    }
                    onDragEnded(currentLpX, currentLpY, shouldDestroy)
                } else {
                    isDismissArmed = false
                    animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
                }
                onTouchEnded()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
