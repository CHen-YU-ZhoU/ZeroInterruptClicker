package com.zerointerrupt.clicker.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.google.android.material.switchmaterial.SwitchMaterial
import com.zerointerrupt.clicker.model.ActionType
import com.zerointerrupt.clicker.model.ClickGlobalSettings
import com.zerointerrupt.clicker.model.ClickTarget
import com.zerointerrupt.clicker.model.ExecutionMode
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Compact, draggable, scrollable, zero-flicker per-step anchor editor overlay.
 *
 * Design highlights:
 * - Single-row-per-property layout (action type, interval, swipe/hold duration, repeat count,
 *   micro-jitter, enabled). Preset-level execution mode is intentionally excluded.
 * - Switching action types or selecting another anchor updates controls IN PLACE without
 *   removing/re-adding the WindowManager view (zero flicker).
 * - Drag handle / header bar drags the panel freely so it never blocks target elements.
 * - Height-capped ScrollView guarantees usability in short landscape viewports.
 * - Each numeric field supports BOTH a Material 3 three-dot overflow preset menu AND direct
 *   tap-to-edit keyboard entry (temporarily toggling window focusability only while typing).
 */
@SuppressLint("ViewConstructor")
internal class AnchorTunePanelView(
    context: Context,
    initialColors: OverlayThemeColors,
    private val callbacks: Callbacks
) : LinearLayout(initialColors.themedContext) {

    interface Callbacks {
        fun onDragStart()
        fun onDragMove(newLpX: Int, newLpY: Int)
        fun onDragEnd()
        fun onRequestKeyboardFocus(focusable: Boolean)
        fun onActionTypeChanged(target: ClickTarget)
        fun onTargetParamsChanged(refreshVisuals: Boolean)
        fun onDismissRequested()
    }

    private data class OverflowOption(
        val label: String,
        val selected: Boolean,
        val onSelect: () -> Unit
    )

    private enum class EditField {
        INTERVAL,
        SWIPE_DURATION,
        HOLD_DURATION,
        REPEAT_COUNT
    }

    private val d = context.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private var colors: OverlayThemeColors = initialColors
    private var currentTarget: ClickTarget? = null
    private var currentExecutionMode: ExecutionMode = ExecutionMode.CONCURRENT
    private var currentSettings: ClickGlobalSettings = ClickGlobalSettings()
    private var isBinding: Boolean = false
    private var activePopup: PopupWindow? = null

    private var currentLpX: Int = 0
    private var currentLpY: Int = 0
    private var downRawX: Float = 0f
    private var downRawY: Float = 0f
    private var startLpX: Int = 0
    private var startLpY: Int = 0
    private var isDraggingHeader: Boolean = false
    private var isTouchDownOnHeader: Boolean = false

    private var activeEditField: EditField? = null

    private val dragHandleZone: FrameLayout
    private val headerBar: LinearLayout
    private val dragPillView: View
    private val titleTv: TextView
    private val doneBtn: TextView
    private val bodyScroll: CappedScrollView
    private val bodyCol: LinearLayout

    // Row 1: Action type (single compact row -> overflow menu)
    private val actionTypeLabelTv: TextView
    private val actionTypeBtn: TextView

    // Tap global cadence note
    private val tapCadenceNoteTv: TextView

    // Row 2: Interval (SWIPE / HOLD)
    private val intervalRow: ParamRowViews
    // Row 3: Swipe duration (SWIPE)
    private val swipeDurRow: ParamRowViews
    // Row 4: Hold duration (HOLD)
    private val holdDurRow: ParamRowViews
    // Row 5: Repeat count (all action types)
    private val repeatRow: ParamRowViews

    // Inline keyboard editor bar (shown on demand, zero window recreation)
    private val inlineEditorContainer: LinearLayout
    private val inlineEditorLabelTv: TextView
    private val inlineEditText: EditText
    private val inlineUnitTv: TextView
    private val inlineConfirmBtn: TextView
    private val inlineCancelBtn: TextView

    // Switches
    private val dividerView: View
    private val jitterSwitch: SwitchMaterial
    private val enabledSwitch: SwitchMaterial

    private class ParamRowViews(
        val container: LinearLayout,
        val labelTv: TextView,
        val valuePill: TextView,
        val overflowBtn: TextView
    )

    private class CappedScrollView(
        context: Context,
        var maxHeightPx: Int
    ) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val mode = MeasureSpec.getMode(heightMeasureSpec)
            val size = MeasureSpec.getSize(heightMeasureSpec)
            val cappedSpec = when (mode) {
                MeasureSpec.UNSPECIFIED -> MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
                else -> MeasureSpec.makeMeasureSpec(minOf(size, maxHeightPx), MeasureSpec.AT_MOST)
            }
            super.onMeasure(widthMeasureSpec, cappedSpec)
        }
    }

    init {
        orientation = VERTICAL
        val hPad = (12f * d).roundToInt()
        val vPad = (10f * d).roundToInt()
        setPadding(0, 0, 0, vPad)
        HighRefreshRateHelper.applyHighFrameRateCategory(this)

        // Generous full-width touch zone at the very top (y=0..26dp) so the drag handle has zero dead area
        dragHandleZone = FrameLayout(this.context).apply {
            isClickable = true
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, (26f * d).roundToInt())
            setPadding(hPad, (8f * d).roundToInt(), hPad, (4f * d).roundToInt())
        }
        dragPillView = View(this.context).apply {
            layoutParams = FrameLayout.LayoutParams(
                (44f * d).roundToInt(),
                (4.5f * d).roundToInt(),
                Gravity.CENTER
            )
        }
        dragHandleZone.addView(dragPillView)
        addView(dragHandleZone)

        // Draggable header bar spanning full width right underneath the drag handle zone
        headerBar = LinearLayout(this.context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(hPad, (2f * d).roundToInt(), hPad, (6f * d).roundToInt())
        }
        titleTv = TextView(this.context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            paint.isFakeBoldText = true
            maxLines = 1
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        doneBtn = TextView(this.context).apply {
            text = "完成"
            isClickable = true
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            paint.isFakeBoldText = true
            setPadding((11f * d).roundToInt(), (4.5f * d).roundToInt(), (11f * d).roundToInt(), (4.5f * d).roundToInt())
            setOnClickListener {
                closeInlineEditor(commit = true)
                dismissActivePopup()
                callbacks.onDismissRequested()
            }
        }
        headerBar.addView(titleTv)
        headerBar.addView(doneBtn)
        addView(headerBar)

        // Make entire top drag zone + header bar draggable (tighter slop on dedicated drag handle)
        val handleSlop = minOf(touchSlop, 5f * d)
        attachHeaderDragTouch(dragHandleZone, handleSlop)
        attachHeaderDragTouch(dragPillView, handleSlop)
        attachHeaderDragTouch(headerBar, touchSlop)
        attachHeaderDragTouch(titleTv, touchSlop)

        // Scrollable compact body
        bodyScroll = CappedScrollView(this.context, (340f * d).roundToInt()).apply {
            isVerticalScrollBarEnabled = true
            overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
            setPadding(hPad, 0, hPad, 0)
        }
        bodyCol = LinearLayout(this.context).apply {
            orientation = VERTICAL
        }

        // Row 1: Action Type (1 compact row -> overflow menu)
        val actionTypeRow = LinearLayout(this.context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (4f * d).roundToInt(), 0, (4f * d).roundToInt())
        }
        actionTypeLabelTv = TextView(this.context).apply {
            text = "手势类型"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        actionTypeBtn = TextView(this.context).apply {
            isClickable = true
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            paint.isFakeBoldText = true
            setPadding((12f * d).roundToInt(), (5.5f * d).roundToInt(), (10f * d).roundToInt(), (5.5f * d).roundToInt())
            setOnClickListener { anchor ->
                closeInlineEditor(commit = false)
                showActionTypeOverflowMenu(anchor)
            }
        }
        actionTypeRow.addView(actionTypeLabelTv)
        actionTypeRow.addView(actionTypeBtn)
        bodyCol.addView(actionTypeRow)

        // Compact global tap note (shown only for TAP)
        tapCadenceNoteTv = TextView(this.context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, (2f * d).roundToInt(), 0, (4f * d).roundToInt())
        }
        bodyCol.addView(tapCadenceNoteTv)

        // Numeric parameter rows (each strictly 1 row: Label + tap-to-type Pill + ⋮ Overflow Menu)
        intervalRow = createParamRow(
            label = "循环间隔",
            onTapValue = { openInlineEditor(EditField.INTERVAL) },
            onTapOverflow = { anchor ->
                closeInlineEditor(commit = false)
                showIntervalOverflowMenu(anchor)
            }
        )
        bodyCol.addView(intervalRow.container)

        swipeDurRow = createParamRow(
            label = "滑动耗时",
            onTapValue = { openInlineEditor(EditField.SWIPE_DURATION) },
            onTapOverflow = { anchor ->
                closeInlineEditor(commit = false)
                showSwipeDurationOverflowMenu(anchor)
            }
        )
        bodyCol.addView(swipeDurRow.container)

        holdDurRow = createParamRow(
            label = "长按时长",
            onTapValue = { openInlineEditor(EditField.HOLD_DURATION) },
            onTapOverflow = { anchor ->
                closeInlineEditor(commit = false)
                showHoldDurationOverflowMenu(anchor)
            }
        )
        bodyCol.addView(holdDurRow.container)

        repeatRow = createParamRow(
            label = "循环次数",
            onTapValue = { openInlineEditor(EditField.REPEAT_COUNT) },
            onTapOverflow = { anchor ->
                closeInlineEditor(commit = false)
                showRepeatOverflowMenu(anchor)
            }
        )
        bodyCol.addView(repeatRow.container)

        // Inline keyboard editor bar (initially GONE; appears cleanly in-place when user edits a number)
        inlineEditorContainer = LinearLayout(this.context).apply {
            orientation = VERTICAL
            visibility = View.GONE
            setPadding((10f * d).roundToInt(), (8f * d).roundToInt(), (10f * d).roundToInt(), (8f * d).roundToInt())
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = (4f * d).roundToInt()
                bottomMargin = (4f * d).roundToInt()
            }
        }
        inlineEditorLabelTv = TextView(this.context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            paint.isFakeBoldText = true
            setPadding(0, 0, 0, (4f * d).roundToInt())
        }
        val inputRow = LinearLayout(this.context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        inlineEditText = EditText(this.context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_DONE
            isSingleLine = true
            filters = arrayOf(InputFilter.LengthFilter(6))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setPadding((8f * d).roundToInt(), (5f * d).roundToInt(), (8f * d).roundToInt(), (5f * d).roundToInt())
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, event ->
                val isEnter = actionId == EditorInfo.IME_ACTION_DONE ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                if (isEnter) {
                    closeInlineEditor(commit = true)
                    true
                } else {
                    false
                }
            }
        }
        inlineUnitTv = TextView(this.context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding((5f * d).roundToInt(), 0, (6f * d).roundToInt(), 0)
        }
        inlineConfirmBtn = TextView(this.context).apply {
            text = "确定"
            isClickable = true
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            paint.isFakeBoldText = true
            setPadding((10f * d).roundToInt(), (5f * d).roundToInt(), (10f * d).roundToInt(), (5f * d).roundToInt())
            setOnClickListener { closeInlineEditor(commit = true) }
        }
        inlineCancelBtn = TextView(this.context).apply {
            text = "取消"
            isClickable = true
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding((7f * d).roundToInt(), (5f * d).roundToInt(), (4f * d).roundToInt(), (5f * d).roundToInt())
            setOnClickListener { closeInlineEditor(commit = false) }
        }
        inputRow.addView(inlineEditText)
        inputRow.addView(inlineUnitTv)
        inputRow.addView(inlineConfirmBtn)
        inputRow.addView(inlineCancelBtn)
        inlineEditorContainer.addView(inlineEditorLabelTv)
        inlineEditorContainer.addView(inputRow)
        bodyCol.addView(inlineEditorContainer)

        // Subtle divider before switches
        dividerView = View(this.context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, (1f * d).roundToInt().coerceAtLeast(1)).apply {
                topMargin = (4f * d).roundToInt()
                bottomMargin = (2f * d).roundToInt()
            }
        }
        bodyCol.addView(dividerView)

        jitterSwitch = SwitchMaterial(this.context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            minHeight = (36f * d).roundToInt()
            setOnCheckedChangeListener { _, checked ->
                if (isBinding) return@setOnCheckedChangeListener
                val target = currentTarget ?: return@setOnCheckedChangeListener
                target.microJitter = checked
                callbacks.onTargetParamsChanged(refreshVisuals = true)
            }
        }
        bodyCol.addView(jitterSwitch)

        enabledSwitch = SwitchMaterial(this.context).apply {
            text = "启用该锚点"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            minHeight = (36f * d).roundToInt()
            setOnCheckedChangeListener { _, checked ->
                if (isBinding) return@setOnCheckedChangeListener
                val target = currentTarget ?: return@setOnCheckedChangeListener
                target.enabled = checked
                callbacks.onTargetParamsChanged(refreshVisuals = true)
            }
        }
        bodyCol.addView(enabledSwitch)

        bodyScroll.addView(bodyCol)
        addView(bodyScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        applyThemeColors(initialColors)
    }

    fun syncWindowPosition(lpX: Int, lpY: Int) {
        currentLpX = lpX
        currentLpY = lpY
    }

    fun hasActiveTouchGesture(): Boolean = isTouchDownOnHeader || isDraggingHeader

    fun hasActivePopupOrKeyboard(): Boolean = activePopup != null || activeEditField != null

    fun updateMaxHeightForScreen(screenHeightPx: Int) {
        val headerReservePx = (64f * d).roundToInt()
        val maxBodyPx = ((screenHeightPx * 0.66f).roundToInt() - headerReservePx)
            .coerceAtLeast((132f * d).roundToInt())
        if (bodyScroll.maxHeightPx != maxBodyPx) {
            bodyScroll.maxHeightPx = maxBodyPx
            bodyScroll.requestLayout()
        }
    }

    fun applyThemeColors(newColors: OverlayThemeColors) {
        colors = newColors
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 20f * d
            setColor(newColors.surfaceContainerHigh)
            setStroke((1f * d).roundToInt().coerceAtLeast(1), newColors.outlineVariant)
        }
        dragPillView.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 4f * d
            setColor(ColorUtils.setAlphaComponent(newColors.onSurfaceVariant, 150))
        }
        titleTv.setTextColor(newColors.onSurface)

        doneBtn.setTextColor(newColors.onPrimaryContainer)
        doneBtn.background = newColors.createRippleDrawable(
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * d
                setColor(newColors.primaryContainer)
            }
        )

        actionTypeLabelTv.setTextColor(newColors.onSurface)
        actionTypeBtn.setTextColor(newColors.onPrimaryContainer)
        actionTypeBtn.background = newColors.createRippleDrawable(
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 11f * d
                setColor(newColors.primaryContainer)
            }
        )

        tapCadenceNoteTv.setTextColor(newColors.onSurfaceVariant)

        listOf(intervalRow, swipeDurRow, holdDurRow, repeatRow).forEach { row ->
            row.labelTv.setTextColor(newColors.onSurface)
            row.valuePill.setTextColor(newColors.onSecondaryContainer)
            row.valuePill.background = newColors.createRippleDrawable(
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 10f * d
                    setColor(newColors.secondaryContainer)
                }
            )
            row.overflowBtn.setTextColor(newColors.onSurfaceVariant)
            row.overflowBtn.background = newColors.createRippleDrawable(null, isOvalMask = true)
        }

        inlineEditorContainer.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 14f * d
            setColor(newColors.surfaceContainerHighest)
            setStroke((1f * d).roundToInt().coerceAtLeast(1), newColors.outlineVariant)
        }
        inlineEditorLabelTv.setTextColor(newColors.onSurfaceVariant)
        inlineEditText.setTextColor(newColors.onSurface)
        inlineEditText.setHintTextColor(newColors.onSurfaceVariant)
        inlineEditText.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 8f * d
            setColor(newColors.surfaceContainerHigh)
            setStroke((1f * d).roundToInt().coerceAtLeast(1), newColors.primary)
        }
        inlineUnitTv.setTextColor(newColors.onSurfaceVariant)
        inlineConfirmBtn.setTextColor(newColors.onPrimary)
        inlineConfirmBtn.background = newColors.createRippleDrawable(
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 10f * d
                setColor(newColors.primary)
            }
        )
        inlineCancelBtn.setTextColor(newColors.onSurfaceVariant)

        dividerView.setBackgroundColor(ColorUtils.setAlphaComponent(newColors.outlineVariant, 120))

        val thumbTint = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(newColors.onPrimary, newColors.onSurfaceVariant)
        )
        val trackTint = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(newColors.primary, newColors.surfaceContainerHighest)
        )
        jitterSwitch.setTextColor(newColors.onSurface)
        jitterSwitch.thumbTintList = thumbTint
        jitterSwitch.trackTintList = trackTint
        enabledSwitch.setTextColor(newColors.onSurface)
        enabledSwitch.thumbTintList = thumbTint
        enabledSwitch.trackTintList = trackTint
    }

    /**
     * Binds or refreshes the panel IN PLACE without tearing down the WindowManager window.
     */
    fun bindTarget(
        target: ClickTarget,
        executionMode: ExecutionMode,
        settings: ClickGlobalSettings
    ) {
        val targetSwitched = currentTarget?.id != target.id
        if (targetSwitched) {
            closeInlineEditor(commit = false)
            dismissActivePopup()
        }
        currentTarget = target
        currentExecutionMode = executionMode
        currentSettings = settings

        isBinding = true
        try {
            titleTv.text = "手势 #${target.index}  (${target.x.roundToInt()}, ${target.y.roundToInt()})"
            actionTypeBtn.text = "${target.actionType.label} ▾"

            val isTap = target.actionType == ActionType.TAP
            val isSwipe = target.actionType == ActionType.SWIPE
            val isHold = target.actionType == ActionType.HOLD

            tapCadenceNoteTv.visibility = if (isTap) View.VISIBLE else View.GONE
            if (isTap) {
                tapCadenceNoteTv.text =
                    "全局连点节拍：间隔 ${settings.defaultIntervalMs}ms · 按压 ${settings.defaultPressDurationMs}ms"
            }

            intervalRow.container.visibility = if (isTap) View.GONE else View.VISIBLE
            intervalRow.valuePill.text = if (target.intervalMs == 0L) "0 ms (无缝)" else "${target.intervalMs} ms"

            swipeDurRow.container.visibility = if (isSwipe) View.VISIBLE else View.GONE
            swipeDurRow.valuePill.text = "${target.swipeDurationMs} ms"

            holdDurRow.container.visibility = if (isHold) View.VISIBLE else View.GONE
            holdDurRow.valuePill.text = "${target.pressDurationMs} ms"

            repeatRow.container.visibility = View.VISIBLE
            repeatRow.valuePill.text = if (target.repeatCount <= 0) "无限 (0)" else "${target.repeatCount} 次"

            jitterSwitch.visibility = if (isTap) View.VISIBLE else View.GONE
            jitterSwitch.text = "拟人抖动 (±${settings.jitterRadiusPx.roundToInt()}px)"
            jitterSwitch.isChecked = target.microJitter

            enabledSwitch.isChecked = target.enabled
        } finally {
            isBinding = false
        }
    }

    fun dismissPopupsAndKeyboard() {
        closeInlineEditor(commit = false)
        dismissActivePopup()
    }

    override fun onDetachedFromWindow() {
        dismissActivePopup()
        super.onDetachedFromWindow()
    }

    private fun createParamRow(
        label: String,
        onTapValue: () -> Unit,
        onTapOverflow: (View) -> Unit
    ): ParamRowViews {
        val row = LinearLayout(this.context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (3.5f * d).roundToInt(), 0, (3.5f * d).roundToInt())
        }
        val labelTv = TextView(this.context).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        val valuePill = TextView(this.context).apply {
            isClickable = true
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            paint.isFakeBoldText = true
            minWidth = (68f * d).roundToInt()
            setPadding((10f * d).roundToInt(), (5f * d).roundToInt(), (10f * d).roundToInt(), (5f * d).roundToInt())
            setOnClickListener { onTapValue() }
        }
        val overflowBtn = TextView(this.context).apply {
            text = "⋮"
            isClickable = true
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            paint.isFakeBoldText = true
            val sz = (30f * d).roundToInt()
            layoutParams = LayoutParams(sz, sz).apply {
                marginStart = (4f * d).roundToInt()
            }
            setOnClickListener { onTapOverflow(it) }
        }
        row.addView(labelTv)
        row.addView(valuePill)
        row.addView(overflowBtn)
        return ParamRowViews(row, labelTv, valuePill, overflowBtn)
    }

    private fun showActionTypeOverflowMenu(anchor: View) {
        val target = currentTarget ?: return
        val options = listOf(ActionType.TAP, ActionType.SWIPE, ActionType.HOLD).map { act ->
            OverflowOption(
                label = act.label,
                selected = target.actionType == act,
                onSelect = {
                    if (target.actionType != act) {
                        target.actionType = act
                        if (act == ActionType.TAP) {
                            target.intervalMs = currentSettings.defaultIntervalMs
                            target.pressDurationMs = currentSettings.defaultPressDurationMs
                        }
                        callbacks.onActionTypeChanged(target)
                        bindTarget(target, currentExecutionMode, currentSettings)
                    }
                }
            )
        }
        showOverflowPopup(anchor, options)
    }

    private fun showIntervalOverflowMenu(anchor: View) {
        val target = currentTarget ?: return
        val presets = if (currentExecutionMode == ExecutionMode.SEQUENTIAL) {
            listOf(0L, 30L, 80L, 200L, 500L)
        } else {
            listOf(10L, 30L, 80L, 200L, 500L)
        }
        val options = presets.map { ms ->
            val label = if (ms == 0L) "无缝 (0 ms)" else "$ms ms"
            OverflowOption(
                label = label,
                selected = target.intervalMs == ms,
                onSelect = {
                    target.intervalMs = ms
                    bindTarget(target, currentExecutionMode, currentSettings)
                    callbacks.onTargetParamsChanged(refreshVisuals = false)
                }
            )
        } + OverflowOption(
            label = "自定义键盘输入…",
            selected = false,
            onSelect = { openInlineEditor(EditField.INTERVAL) }
        )
        showOverflowPopup(anchor, options)
    }

    private fun showSwipeDurationOverflowMenu(anchor: View) {
        val target = currentTarget ?: return
        val presets = listOf(150L, 320L, 600L, 1000L)
        val options = presets.map { ms ->
            OverflowOption(
                label = "$ms ms",
                selected = target.swipeDurationMs == ms,
                onSelect = {
                    target.swipeDurationMs = ms
                    bindTarget(target, currentExecutionMode, currentSettings)
                    callbacks.onTargetParamsChanged(refreshVisuals = false)
                }
            )
        } + OverflowOption(
            label = "自定义键盘输入…",
            selected = false,
            onSelect = { openInlineEditor(EditField.SWIPE_DURATION) }
        )
        showOverflowPopup(anchor, options)
    }

    private fun showHoldDurationOverflowMenu(anchor: View) {
        val target = currentTarget ?: return
        val presets = listOf(300L, 800L, 1500L, 3000L)
        val options = presets.map { ms ->
            OverflowOption(
                label = "$ms ms",
                selected = target.pressDurationMs == ms,
                onSelect = {
                    target.pressDurationMs = ms
                    bindTarget(target, currentExecutionMode, currentSettings)
                    callbacks.onTargetParamsChanged(refreshVisuals = false)
                }
            )
        } + OverflowOption(
            label = "自定义键盘输入…",
            selected = false,
            onSelect = { openInlineEditor(EditField.HOLD_DURATION) }
        )
        showOverflowPopup(anchor, options)
    }

    private fun showRepeatOverflowMenu(anchor: View) {
        val target = currentTarget ?: return
        val presets = listOf(0 to "无限 (0)", 1 to "1 次", 3 to "3 次", 5 to "5 次", 10 to "10 次")
        val options = presets.map { (count, label) ->
            OverflowOption(
                label = label,
                selected = target.repeatCount == count,
                onSelect = {
                    target.repeatCount = count
                    bindTarget(target, currentExecutionMode, currentSettings)
                    callbacks.onTargetParamsChanged(refreshVisuals = false)
                }
            )
        } + OverflowOption(
            label = "自定义键盘输入…",
            selected = false,
            onSelect = { openInlineEditor(EditField.REPEAT_COUNT) }
        )
        showOverflowPopup(anchor, options)
    }

    private fun showOverflowPopup(anchor: View, options: List<OverflowOption>) {
        dismissActivePopup()
        val theme = this.colors
        val menuRoot = LinearLayout(this.context).apply {
            orientation = VERTICAL
            setPadding((6f * d).roundToInt(), (6f * d).roundToInt(), (6f * d).roundToInt(), (6f * d).roundToInt())
            elevation = 10f * d
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 16f * d
                setColor(theme.surfaceContainerHighest)
                setStroke((1f * d).roundToInt().coerceAtLeast(1), theme.outlineVariant)
            }
        }

        val popup = PopupWindow(
            menuRoot,
            (156f * d).roundToInt(),
            LayoutParams.WRAP_CONTENT,
            false
        ).apply {
            isOutsideTouchable = true
            isTouchable = true
            elevation = 10f * d
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setOnDismissListener {
                OverlayCapturePrivacyHelper.untrackView(menuRoot)
                if (activePopup === this) {
                    activePopup = null
                }
            }
        }

        options.forEach { opt ->
            val item = TextView(this.context).apply {
                text = if (opt.selected) "✓  ${opt.label}" else opt.label
                isClickable = true
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                paint.isFakeBoldText = opt.selected
                setTextColor(if (opt.selected) theme.onPrimaryContainer else theme.onSurface)
                setPadding((12f * d).roundToInt(), (8f * d).roundToInt(), (12f * d).roundToInt(), (8f * d).roundToInt())
                val bg = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 10f * d
                    setColor(if (opt.selected) theme.primaryContainer else Color.TRANSPARENT)
                }
                background = theme.createRippleDrawable(bg)
                setOnClickListener {
                    popup.dismiss()
                    opt.onSelect()
                }
            }
            menuRoot.addView(item, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }

        activePopup = popup
        OverlayCapturePrivacyHelper.trackView(menuRoot, "TuneOverflowMenu")
        try {
            popup.showAsDropDown(anchor, -(96f * d).roundToInt(), (4f * d).roundToInt())
        } catch (_: Throwable) {
            OverlayCapturePrivacyHelper.untrackView(menuRoot)
            activePopup = null
        }
    }

    private fun dismissActivePopup() {
        val p = activePopup ?: return
        activePopup = null
        try {
            p.dismiss()
        } catch (_: Throwable) {
        }
    }

    private fun openInlineEditor(field: EditField) {
        val target = currentTarget ?: return
        dismissActivePopup()
        activeEditField = field

        val minInterval = if (currentExecutionMode == ExecutionMode.SEQUENTIAL) {
            ClickTarget.MIN_STAGE_GAP_MS
        } else {
            ClickTarget.MIN_INTERVAL_MS
        }
        when (field) {
            EditField.INTERVAL -> {
                inlineEditorLabelTv.text = "输入循环间隔 ($minInterval–${ClickTarget.MAX_INTERVAL_MS} ms)"
                inlineEditText.setText(target.intervalMs.toString())
                inlineUnitTv.text = "ms"
            }
            EditField.SWIPE_DURATION -> {
                inlineEditorLabelTv.text = "输入滑动耗时 (${ClickTarget.MIN_SWIPE_MS}–${ClickTarget.MAX_SWIPE_MS} ms)"
                inlineEditText.setText(target.swipeDurationMs.toString())
                inlineUnitTv.text = "ms"
            }
            EditField.HOLD_DURATION -> {
                inlineEditorLabelTv.text = "输入长按时长 (${ClickTarget.MIN_PRESS_MS}–${ClickTarget.MAX_PRESS_MS} ms)"
                inlineEditText.setText(target.pressDurationMs.toString())
                inlineUnitTv.text = "ms"
            }
            EditField.REPEAT_COUNT -> {
                inlineEditorLabelTv.text = "输入循环次数 (0=无限，最大 ${ClickTarget.MAX_REPEAT_COUNT})"
                inlineEditText.setText(target.repeatCount.toString())
                inlineUnitTv.text = "次"
            }
        }

        inlineEditorContainer.visibility = View.VISIBLE
        callbacks.onRequestKeyboardFocus(true)
        inlineEditText.post {
            inlineEditText.requestFocus()
            inlineEditText.setSelection(inlineEditText.text?.length ?: 0)
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(inlineEditText, InputMethodManager.SHOW_IMPLICIT)
            bodyScroll.smoothScrollTo(0, inlineEditorContainer.bottom)
        }
    }

    private fun closeInlineEditor(commit: Boolean) {
        val field = activeEditField ?: return
        activeEditField = null
        val target = currentTarget
        if (commit && target != null) {
            val raw = inlineEditText.text?.toString()?.trim()?.toLongOrNull()
            if (raw != null) {
                val minInterval = if (currentExecutionMode == ExecutionMode.SEQUENTIAL) {
                    ClickTarget.MIN_STAGE_GAP_MS
                } else {
                    ClickTarget.MIN_INTERVAL_MS
                }
                when (field) {
                    EditField.INTERVAL -> {
                        target.intervalMs = raw.coerceIn(minInterval, ClickTarget.MAX_INTERVAL_MS)
                    }
                    EditField.SWIPE_DURATION -> {
                        target.swipeDurationMs = raw.coerceIn(ClickTarget.MIN_SWIPE_MS, ClickTarget.MAX_SWIPE_MS)
                    }
                    EditField.HOLD_DURATION -> {
                        target.pressDurationMs = raw.coerceIn(ClickTarget.MIN_PRESS_MS, ClickTarget.MAX_PRESS_MS)
                    }
                    EditField.REPEAT_COUNT -> {
                        target.repeatCount = raw.toInt()
                            .coerceIn(ClickTarget.MIN_REPEAT_COUNT, ClickTarget.MAX_REPEAT_COUNT)
                    }
                }
                bindTarget(target, currentExecutionMode, currentSettings)
                callbacks.onTargetParamsChanged(refreshVisuals = false)
            }
        }
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(inlineEditText.windowToken, 0)
        inlineEditText.clearFocus()
        inlineEditorContainer.visibility = View.GONE
        callbacks.onRequestKeyboardFocus(false)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachHeaderDragTouch(handleView: View, dragSlopPx: Float) {
        handleView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isTouchDownOnHeader = true
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startLpX = currentLpX
                    startLpY = currentLpY
                    isDraggingHeader = false
                    dragPillView.animate().scaleX(1.16f).scaleY(1.15f).setDuration(90L).start()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!isDraggingHeader && hypot(dx.toDouble(), dy.toDouble()) >= dragSlopPx) {
                        isDraggingHeader = true
                        dismissActivePopup()
                        callbacks.onDragStart()
                    }
                    if (isDraggingHeader) {
                        val nx = (startLpX + dx).roundToInt()
                        val ny = (startLpY + dy).roundToInt()
                        currentLpX = nx
                        currentLpY = ny
                        callbacks.onDragMove(nx, ny)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isTouchDownOnHeader = false
                    dragPillView.animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
                    if (isDraggingHeader) {
                        isDraggingHeader = false
                        callbacks.onDragEnd()
                    }
                    true
                }
                else -> false
            }
        }
    }
}
