package com.zerointerrupt.clicker.overlay

import android.app.Activity
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.View
import android.view.WindowManager

/**
 * Coordinates display refresh-rate voting across Android 8–15 so both the main Compose UI
 * and actively animating WindowManager overlays run at the panel's peak native refresh rate
 * (90 / 120 / 144 Hz) without keeping idle overlays pinned at high refresh rates.
 */
object HighRefreshRateHelper {

    fun findHighestRefreshRateMode(context: Context): Display.Mode? {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return null
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        val current = display.mode ?: return null
        val sameResModes = display.supportedModes.filter {
            it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight
        }
        return sameResModes.maxByOrNull { it.refreshRate } ?: current
    }

    fun maxRefreshRateHz(context: Context): Float =
        findHighestRefreshRateMode(context)?.refreshRate ?: 60f

    fun applyToActivityWindow(activity: Activity) {
        val window = activity.window ?: return
        val bestMode = findHighestRefreshRateMode(activity)
        val attrs = window.attributes
        var changed = false
        if (bestMode != null) {
            if (attrs.preferredDisplayModeId != bestMode.modeId) {
                attrs.preferredDisplayModeId = bestMode.modeId
                changed = true
            }
            if (attrs.preferredRefreshRate != bestMode.refreshRate) {
                attrs.preferredRefreshRate = bestMode.refreshRate
                changed = true
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            try {
                window.setFrameRateBoostOnTouchEnabled(true)
            } catch (_: Throwable) {
            }
            applyHighFrameRateCategory(window.decorView)
        }
        if (changed) {
            try {
                window.attributes = attrs
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Requests peak refresh rate on an overlay window while an animation/drag is active,
     * and releases the vote back to system default (0f) at rest.
     */
    fun applyOverlayAnimationBoost(
        context: Context,
        lp: WindowManager.LayoutParams,
        boost: Boolean
    ): Boolean {
        val targetHz = if (boost) {
            maxRefreshRateHz(context).takeIf { it > 60.5f } ?: 0f
        } else {
            0f
        }
        if (lp.preferredRefreshRate != targetHz) {
            lp.preferredRefreshRate = targetHz
            return true
        }
        return false
    }

    fun applyHighFrameRateCategory(view: View?) {
        if (view == null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            try {
                view.requestedFrameRate = View.REQUESTED_FRAME_RATE_CATEGORY_HIGH
            } catch (_: Throwable) {
            }
        }
    }
}
