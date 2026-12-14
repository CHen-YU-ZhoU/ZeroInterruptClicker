package com.zerointerrupt.clicker.overlay

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.SurfaceControl
import android.view.View
import android.view.ViewTreeObserver
import com.zerointerrupt.clicker.logging.AppLogStore
import com.zerointerrupt.clicker.shizuku.ShizukuController
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap

/**
 * Coordinates SurfaceFlinger `eLayerSkipScreenshot` (0x40) privacy marking on all overlay windows
 * so overlays remain 100% visible on the physical display while being completely omitted from
 * screenshots and screen recordings (zero black boxes).
 *
 * Uses [HiddenApiBypass] in the app process to obtain each overlay's `ViewRootImpl` [SurfaceControl],
 * then forwards the `SurfaceControl` handle over Binder to the privileged Root daemon
 * ([com.zerointerrupt.clicker.shizuku.TouchMuxUserService.setSurfaceSkipScreenshot]) which commits
 * the `SKIP_SCREENSHOT` transaction under UID 0 (`ACCESS_SURFACE_FLINGER`).
 */
object OverlayCapturePrivacyHelper {

    private class TrackedWindow(
        val tag: String,
        var lastAppliedScKey: String? = null,
        var lastAppliedSkip: Boolean? = null,
        var wasEverMarkedHidden: Boolean = false,
        var attachListener: View.OnAttachStateChangeListener? = null,
        var layoutListener: View.OnLayoutChangeListener? = null,
        var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val tracked = WeakHashMap<View, TrackedWindow>()

    @Volatile
    private var privacyEnabled: Boolean = false
    private var hiddenApiInitialized: Boolean = false
    private var cachedGetViewRootImpl: Method? = null
    private var cachedGetSurfaceControl: Method? = null
    private var cachedSurfaceControlField: Field? = null
    private var loggedReflectionError: Boolean = false
    private var loggedApplyResult: Boolean? = null

    fun isEnabled(): Boolean = privacyEnabled

    fun setEnabled(enabled: Boolean) {
        val changed = (privacyEnabled != enabled)
        privacyEnabled = enabled
        if (changed) {
            loggedApplyResult = null
            reapplyAll()
        }
    }

    fun reapplyAll() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        mainHandler.post {
            val snapshot = tracked.entries.toList()
            for ((view, info) in snapshot) {
                if (view.isAttachedToWindow) {
                    syncViewSurface(view, info, force = true)
                } else {
                    info.lastAppliedScKey = null
                    info.lastAppliedSkip = null
                }
            }
        }
    }

    fun trackView(view: View?, tag: String = "") {
        if (view == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val existing = tracked[view]
        if (existing != null) {
            if (view.isAttachedToWindow) {
                syncViewSurface(view, existing, force = false)
            }
            return
        }

        val info = TrackedWindow(tag = tag.ifBlank { view.javaClass.simpleName })
        tracked[view] = info

        val layoutListener = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            if (v.isAttachedToWindow && (privacyEnabled || info.wasEverMarkedHidden)) {
                syncViewSurface(v, info, force = false)
            }
        }
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                info.lastAppliedScKey = null
                info.lastAppliedSkip = null
                if (privacyEnabled || info.wasEverMarkedHidden) {
                    scheduleInitialSync(v, info)
                }
            }

            override fun onViewDetachedFromWindow(v: View) {
                info.lastAppliedScKey = null
                info.lastAppliedSkip = null
                detachPreDrawListener(v, info)
            }
        }
        info.layoutListener = layoutListener
        info.attachListener = attachListener
        view.addOnLayoutChangeListener(layoutListener)
        view.addOnAttachStateChangeListener(attachListener)

        if (view.isAttachedToWindow && (privacyEnabled || info.wasEverMarkedHidden)) {
            scheduleInitialSync(view, info)
        }
    }

    fun untrackView(view: View?) {
        if (view == null) return
        val info = tracked.remove(view) ?: return
        info.attachListener?.let { view.removeOnAttachStateChangeListener(it) }
        info.layoutListener?.let { view.removeOnLayoutChangeListener(it) }
        detachPreDrawListener(view, info)
    }

    private fun detachPreDrawListener(view: View, info: TrackedWindow) {
        val listener = info.preDrawListener ?: return
        info.preDrawListener = null
        val vto = view.viewTreeObserver
        if (vto.isAlive) {
            vto.removeOnPreDrawListener(listener)
        }
    }

    private fun scheduleInitialSync(view: View, info: TrackedWindow) {
        syncViewSurface(view, info, force = false)
        if (info.lastAppliedScKey != null && info.lastAppliedSkip == privacyEnabled) return

        // SurfaceControl is created during ViewRootImpl.relayoutWindow() right before the first draw.
        detachPreDrawListener(view, info)
        val preDraw = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (view.isAttachedToWindow) {
                    syncViewSurface(view, info, force = false)
                }
                if (!view.isAttachedToWindow ||
                    (info.lastAppliedScKey != null && info.lastAppliedSkip == privacyEnabled)
                ) {
                    detachPreDrawListener(view, info)
                }
                return true
            }
        }
        info.preDrawListener = preDraw
        if (view.viewTreeObserver.isAlive) {
            view.viewTreeObserver.addOnPreDrawListener(preDraw)
        }

        // Fallback retry after first layout/frame commit
        view.post {
            if (view.isAttachedToWindow) {
                syncViewSurface(view, info, force = false)
            }
        }
        view.postDelayed({
            if (view.isAttachedToWindow) {
                syncViewSurface(view, info, force = false)
            }
        }, 120L)
    }

    private fun syncViewSurface(view: View, info: TrackedWindow, force: Boolean) {
        val wantSkip = privacyEnabled
        if (!wantSkip && !info.wasEverMarkedHidden && !force) return
        if (!ShizukuController.isServiceConnected()) return

        val sc = extractSurfaceControl(view) ?: return
        if (!sc.isValid) return

        val scKey = "${System.identityHashCode(sc)}:${sc}"
        if (!force && info.lastAppliedScKey == scKey && info.lastAppliedSkip == wantSkip) {
            return
        }

        info.lastAppliedScKey = scKey
        info.lastAppliedSkip = wantSkip
        if (wantSkip) {
            info.wasEverMarkedHidden = true
        }

        ShizukuController.setSurfaceSkipScreenshotAsync(sc, wantSkip) { ok ->
            if (!ok) {
                // Allow retry on next layout/reapply if SurfaceControl wasn't ready or IPC failed
                mainHandler.post {
                    if (info.lastAppliedScKey == scKey && info.lastAppliedSkip == wantSkip) {
                        info.lastAppliedScKey = null
                    }
                }
            }
            if (loggedApplyResult != ok) {
                loggedApplyResult = ok
                if (ok) {
                    AppLogStore.i(
                        "PRIVACY",
                        if (wantSkip) "录屏隐身已生效 (${info.tag})" else "录屏隐身已关闭 (${info.tag})"
                    )
                } else if (wantSkip) {
                    AppLogStore.w("PRIVACY", "录屏隐身写入未成功 (${info.tag})，请确认已使用 Root 通道")
                }
            }
        }
    }

    private fun ensureHiddenApiExempted() {
        if (hiddenApiInitialized) return
        hiddenApiInitialized = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("Landroid/view/")
            } catch (t: Throwable) {
                AppLogStore.w("PRIVACY", "HiddenApiBypass 初始化提示: ${t.message}")
            }
        }
    }

    private fun extractSurfaceControl(view: View): SurfaceControl? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        ensureHiddenApiExempted()
        return try {
            val viewRoot: Any = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                view.rootSurfaceControl ?: invokeGetViewRootImpl(view)
            } else {
                invokeGetViewRootImpl(view)
            } ?: return null

            val cls = viewRoot.javaClass
            val getter = cachedGetSurfaceControl?.takeIf { it.declaringClass.isAssignableFrom(cls) }
                ?: run {
                    try {
                        cls.getDeclaredMethod("getSurfaceControl").apply { isAccessible = true }
                    } catch (_: Throwable) {
                        null
                    }
                }.also { if (it != null) cachedGetSurfaceControl = it }

            if (getter != null) {
                val res = getter.invoke(viewRoot) as? SurfaceControl
                if (res != null && res.isValid) return res
            }

            val field = cachedSurfaceControlField?.takeIf { it.declaringClass.isAssignableFrom(cls) }
                ?: run {
                    try {
                        cls.getDeclaredField("mSurfaceControl").apply { isAccessible = true }
                    } catch (_: Throwable) {
                        null
                    }
                }.also { if (it != null) cachedSurfaceControlField = it }

            (field?.get(viewRoot) as? SurfaceControl)?.takeIf { it.isValid }
        } catch (t: Throwable) {
            if (!loggedReflectionError) {
                loggedReflectionError = true
                AppLogStore.w("PRIVACY", "获取悬浮窗 SurfaceControl 失败: ${t.message}")
            }
            null
        }
    }

    private fun invokeGetViewRootImpl(view: View): Any? {
        val m = cachedGetViewRootImpl ?: try {
            View::class.java.getDeclaredMethod("getViewRootImpl").apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        }.also { cachedGetViewRootImpl = it }
        return m?.invoke(view)
    }
}
