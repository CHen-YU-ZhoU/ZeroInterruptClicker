package com.zerointerrupt.clicker.shizuku

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.RemoteCallbackList
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import android.view.SurfaceControl
import androidx.annotation.Keep
import com.zerointerrupt.clicker.ClickTargetParceled
import com.zerointerrupt.clicker.ITouchMuxCallback
import com.zerointerrupt.clicker.ITouchMuxService
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Method
import java.util.Random as JavaRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.math.roundToLong

/**
 * Privileged Shizuku UserService (UID 2000 shell / UID 0 root).
 *
 * Tier 1: /dev/uinput + EVIOCGRAB (MODE_NATIVE_UINPUT = 1)
 * Tier 2: /dev/uhid 10-finger HID Digitizer + EVIOCGRAB (MODE_NATIVE_UHID = 2)
 * Tier 3: EVIOCGRAB evdev + C++ rawToLogical + zero-GC IInputManager multi-touch (MODE_HYBRID_EVDEV_INJECT = 3)
 * Tier 4: Pure in-process IInputManager inject fallback (MODE_SHIZUKU_FALLBACK = 4)
 */
@Keep
class TouchMuxUserService() : ITouchMuxService.Stub() {

    @Suppress("unused")
    @Keep
    constructor(@Suppress("UNUSED_PARAMETER") context: Context) : this()

    private val nativeLoaded = AtomicBoolean(false)
    private val callbacksRegistered = AtomicBoolean(false)
    private var nativeLoadError: String? = null

    private val currentMode = AtomicInteger(MODE_IDLE)
    private val preferredBackend = AtomicInteger(BACKEND_AUTO)
    private val clickingActive = AtomicBoolean(false)
    private val selfCheckConfirmed = AtomicBoolean(false)
    private val volumeKeyEnabled = AtomicBoolean(true)
    private val hybridTouchFeedbackEnabled = AtomicBoolean(false)
    private val lastHybridMoveFeedbackNs = AtomicLong(0L)
    private val lastInjectFailureLogNs = AtomicLong(0L)
    private var statusDetail: String = "Idle"

    private val targetTriggerCfgLock = Any()
    private var cachedTriggerMode: Int = 0
    private var cachedTriggerXs: FloatArray = FloatArray(0)
    private var cachedTriggerYs: FloatArray = FloatArray(0)
    private var cachedTriggerRadii: FloatArray = FloatArray(0)
    private var cachedTriggerDispW: Int = 1080
    private var cachedTriggerDispH: Int = 2400
    private var cachedTriggerRotation: Int = 0
    private var cachedTriggerExL: Int = 0
    private var cachedTriggerExT: Int = 0
    private var cachedTriggerExR: Int = 0
    private var cachedTriggerExB: Int = 0
    private var cachedTriggerSlopPx: Float = 48f

    private val watchdogExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val rpcFallbackExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val touchFeedbackExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var selfCheckWatchdogTask: ScheduledFuture<*>? = null
    private val nativeLifecycleLock = Any()

    // Multi-touch concurrent RPC fallback state (confined to rpcFallbackExecutor thread)
    private data class RpcFallbackPointer(
        val pointerId: Int,
        val keyTag: Int,
        var x: Float,
        var y: Float,
        var releaseTask: ScheduledFuture<*>? = null
    )
    private val rpcFallbackPointers = ArrayList<RpcFallbackPointer>(MAX_SLOTS)
    private var rpcFallbackDownTimeMs: Long = 0L
    private val rpcFbIds = IntArray(MAX_SLOTS)
    private val rpcFbXs = FloatArray(MAX_SLOTS)
    private val rpcFbYs = FloatArray(MAX_SLOTS)
    private val rpcFbPs = FloatArray(MAX_SLOTS) { 0.16f }
    private val rpcFbSs = FloatArray(MAX_SLOTS) { 0.16f }

    private val shuttingDown = AtomicBoolean(false)
    private val callbackBroadcastLock = Any()
    private val remoteCallbacks = object : RemoteCallbackList<ITouchMuxCallback>() {
        override fun onCallbackDied(callback: ITouchMuxCallback?, cookie: Any?) {
            super.onCallbackDied(callback, cookie)
            if (shuttingDown.get()) return
            val remaining = try {
                registeredCallbackCount
            } catch (_: Throwable) {
                0
            }
            if (remaining <= 0) {
                Log.w(
                    TAG,
                    "All client callbacks died (app force-stopped or crashed); releasing hardware grab and exiting."
                )
                Thread({
                    try {
                        // Brief re-check in case a client re-registered during death dispatch
                        val stillEmpty = try {
                            registeredCallbackCount <= 0
                        } catch (_: Throwable) {
                            true
                        }
                        if (stillEmpty && !shuttingDown.get()) {
                            destroy()
                        }
                    } catch (_: Throwable) {
                    }
                }, "TouchMuxClientDeathCleanup").apply {
                    isDaemon = true
                    start()
                }
            }
        }
    }

    // Zero-GC pre-allocated arrays shared by Tier 3 Hybrid & Tier 4 Fallback
    private val injectFrameLock = Any()
    private val hybridIdsBuf = IntArray(MAX_SLOTS)
    private val hybridXsBuf = FloatArray(MAX_SLOTS)
    private val hybridYsBuf = FloatArray(MAX_SLOTS)
    private val hybridPressuresBuf = FloatArray(MAX_SLOTS)
    private val hybridSizesBuf = FloatArray(MAX_SLOTS)
    private val slotStatesBuf = IntArray(MAX_SLOTS)

    private val preallocProps = Array(MAX_SLOTS) {
        MotionEvent.PointerProperties().apply { toolType = MotionEvent.TOOL_TYPE_FINGER }
    }
    private val preallocCoords = Array(MAX_SLOTS) {
        MotionEvent.PointerCoords()
    }

    // Tier 4 Fallback injector state
    private val fallbackLock = Any()
    private var fallbackTargets: List<ClickTargetParceled> = emptyList()
    private var fallbackDisplayW: Int = 1080
    private var fallbackDisplayH: Int = 2400
    private var fallbackExecutionMode: Int = 0
    private var fallbackPresetLoopCount: Int = 0
    private var fallbackJitterRadiusPx: Float = 4.0f
    private var fallbackConfigVersion: Long = 0L
    private var fallbackThread: Thread? = null
    private val fallbackRunning = AtomicBoolean(false)
    private val fallbackIsRawMacro = AtomicBoolean(false)
    private val javaRng = JavaRandom()

    private var cachedInjectMethod: Method? = null
    private var cachedInputManagerObj: Any? = null

    // JNI declarations matching jni_bridge.cpp
    private external fun nativeProbeCapabilities(): String
    private external fun nativeCleanupOrphans(processName: String): Int
    private external fun nativeRegisterCallbacks(
        hybIds: IntArray,
        hybXs: FloatArray,
        hybYs: FloatArray,
        hybPressures: FloatArray,
        hybSizes: FloatArray,
        slotBuf: IntArray
    )
    private external fun nativeSetVolumeKeyEnabled(enabled: Boolean)
    private external fun nativeSetTargetTriggerConfig(
        mode: Int,
        zoneXs: FloatArray,
        zoneYs: FloatArray,
        zoneRadii: FloatArray,
        displayW: Int,
        displayH: Int,
        rotation: Int,
        excludeLeft: Int,
        excludeTop: Int,
        excludeRight: Int,
        excludeBottom: Int,
        touchSlopPx: Float
    )
    private external fun nativeInitAndGrab(
        displayW: Int,
        displayH: Int,
        rotation: Int,
        selfCheckTimeoutMs: Int,
        preferredBackend: Int
    ): Int
    private external fun nativeConfirmSelfCheck(): Boolean
    private external fun nativeSetTargetsAndRunning(
        ids: IntArray,
        xs: FloatArray,
        ys: FloatArray,
        intervalsMs: LongArray,
        pressDurationsMs: LongArray,
        jitters: BooleanArray,
        enabledFlags: BooleanArray,
        actionTypes: IntArray,
        endXs: FloatArray,
        endYs: FloatArray,
        swipeDurationsMs: LongArray,
        repeatCounts: IntArray,
        stageIndices: IntArray,
        stageDurationsMs: LongArray,
        stageGapsMs: LongArray,
        stageRepeatCounts: IntArray,
        holdInIds: IntArray,
        holdOutIds: IntArray,
        running: Boolean,
        displayW: Int,
        displayH: Int,
        rotation: Int,
        jitterRadiusPx: Float,
        executionMode: Int,
        presetLoopCount: Int,
        forceReset: Boolean
    )
    private external fun nativeUpdateDisplayMetrics(displayW: Int, displayH: Int, rotation: Int)
    private external fun nativeSetRawMacroAndRunning(
        timesMs: LongArray,
        fingerIds: IntArray,
        eventKinds: IntArray,
        normXs: FloatArray,
        normYs: FloatArray,
        totalDurationMs: Long,
        loopCount: Int,
        running: Boolean,
        displayW: Int,
        displayH: Int,
        rotation: Int
    )
    private external fun nativeStopClicking()
    private external fun nativeShutdown()
    private external fun nativeDestroyEngine()
    private external fun nativeGetState(): Int
    private external fun nativeGetBackendMode(): Int
    private external fun nativeDidRollback(): Boolean
    private external fun nativeGetLastError(): String
    private external fun nativeGetTouchDeviceInfo(): String
    private external fun nativeGetSlotStates(): IntArray
    private external fun nativeInjectRpcTap(x: Float, y: Float, durationMs: Long)
    private external fun nativeInjectRpcSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long)
    private external fun nativeSetRpcHold(holdId: Int, down: Boolean, x: Float, y: Float)
    private external fun nativeStartRecording(
        displayW: Int,
        displayH: Int,
        rotation: Int,
        excludeLeft: Int,
        excludeTop: Int,
        excludeRight: Int,
        excludeBottom: Int
    ): Boolean
    private external fun nativeUpdateRecordingExcludeRect(
        excludeLeft: Int,
        excludeTop: Int,
        excludeRight: Int,
        excludeBottom: Int
    )
    private external fun nativeGetRecordingStats(): LongArray
    private external fun nativeStopRecording(): String
    private external fun nativeCancelRecording()

    init {
        exemptHiddenApisIfNeeded()
    }

    private fun exemptHiddenApisIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        try {
            val vmRuntimeClass = Class.forName("dalvik.system.VMRuntime")
            val getRuntime = vmRuntimeClass.getDeclaredMethod("getRuntime")
            val runtime = getRuntime.invoke(null)
            val setExemptions = vmRuntimeClass.getDeclaredMethod(
                "setHiddenApiExemptions",
                Array<String>::class.java
            )
            setExemptions.invoke(runtime, arrayOf("L"))
        } catch (t: Throwable) {
            Log.w(TAG, "Hidden API exemption notice: ${t.message}")
        }
    }

    private fun ensureNativeLoaded(nativeLibDir: String?): Boolean {
        if (!nativeLoaded.get()) {
            if (nativeLibDir.isNullOrBlank()) {
                nativeLoadError = "nativeLibDir is empty"
                return false
            }
            val soFile = File(nativeLibDir, "libtouch_mux.so")
            if (!soFile.exists()) {
                nativeLoadError = "libtouch_mux.so not found at ${soFile.absolutePath}"
                return false
            }
            try {
                // Preload libc++_shared.so so standalone app_process (Root daemon) resolves DT_NEEDED reliably
                val cppShared = File(nativeLibDir, "libc++_shared.so")
                if (cppShared.exists()) {
                    try {
                        System.load(cppShared.absolutePath)
                    } catch (preloadErr: Throwable) {
                        Log.w(TAG, "Preload libc++_shared.so notice: ${preloadErr.message}")
                    }
                }
                System.load(soFile.absolutePath)
                nativeLoaded.set(true)
                nativeLoadError = null
            } catch (t: Throwable) {
                nativeLoadError = "System.load failed: ${t.message}"
                Log.e(TAG, nativeLoadError, t)
                return false
            }
        }

        if (callbacksRegistered.compareAndSet(false, true)) {
            ensureFallbackInjectorReady()
            try {
                nativeRegisterCallbacks(
                    hybridIdsBuf,
                    hybridXsBuf,
                    hybridYsBuf,
                    hybridPressuresBuf,
                    hybridSizesBuf,
                    slotStatesBuf
                )
                nativeSetVolumeKeyEnabled(volumeKeyEnabled.get())
                synchronized(targetTriggerCfgLock) {
                    if (cachedTriggerMode != 0) {
                        nativeSetTargetTriggerConfig(
                            cachedTriggerMode,
                            cachedTriggerXs,
                            cachedTriggerYs,
                            cachedTriggerRadii,
                            cachedTriggerDispW,
                            cachedTriggerDispH,
                            cachedTriggerRotation,
                            cachedTriggerExL,
                            cachedTriggerExT,
                            cachedTriggerExR,
                            cachedTriggerExB,
                            cachedTriggerSlopPx
                        )
                    }
                }
            } catch (t: Throwable) {
                callbacksRegistered.set(false)
                Log.w(TAG, "nativeRegisterCallbacks failed: ${t.message}")
            }
        }
        return true
    }

    private fun ensureFallbackInjectorReady(): Boolean {
        if (cachedInjectMethod != null && cachedInputManagerObj != null) {
            return true
        }
        try {
            val serviceManager = Class.forName("android.os.ServiceManager")
            val getService = serviceManager.getDeclaredMethod("getService", String::class.java)
            val binder = getService.invoke(null, "input") as? IBinder
            if (binder != null) {
                val stubClass = Class.forName("android.hardware.input.IInputManager\$Stub")
                val asInterface = stubClass.getDeclaredMethod("asInterface", IBinder::class.java)
                val im = asInterface.invoke(null, binder)
                val inject = im.javaClass.getMethod(
                    "injectInputEvent",
                    InputEvent::class.java,
                    Int::class.javaPrimitiveType
                )
                cachedInputManagerObj = im
                cachedInjectMethod = inject
                return true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "IInputManager reflection fallback: ${t.message}")
        }

        return try {
            val imClass = Class.forName("android.hardware.input.InputManager")
            val getInstance = imClass.getDeclaredMethod("getInstance")
            val im = getInstance.invoke(null)
            val inject = imClass.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Int::class.javaPrimitiveType
            )
            cachedInputManagerObj = im
            cachedInjectMethod = inject
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to initialize InputManager fallback: ${t.message}", t)
            false
        }
    }

    @Keep
    @Suppress("unused")
    fun onNativeHybridMotionFrame(downTimeMs: Long, eventTimeMs: Long, action: Int, pointerCount: Int) {
        if (pointerCount <= 0 || pointerCount > MAX_SLOTS) return
        injectMotionFrameZeroGc(
            downTimeMs = downTimeMs,
            eventTimeMs = eventTimeMs,
            action = action,
            pointerCount = pointerCount,
            ids = hybridIdsBuf,
            xs = hybridXsBuf,
            ys = hybridYsBuf,
            pressures = hybridPressuresBuf,
            sizes = hybridSizesBuf
        )
        if (hybridTouchFeedbackEnabled.get()) {
            dispatchHybridTouchFeedbackAsync(action, pointerCount)
        }
    }

    private fun dispatchHybridTouchFeedbackAsync(action: Int, pointerCount: Int) {
        val masked = action and MotionEvent.ACTION_MASK
        if (masked == MotionEvent.ACTION_MOVE) {
            val nowNs = System.nanoTime()
            val prevNs = lastHybridMoveFeedbackNs.get()
            if (nowNs - prevNs < HYBRID_MOVE_FEEDBACK_MIN_INTERVAL_NS) return
            lastHybridMoveFeedbackNs.set(nowNs)
        }

        val outIds: IntArray
        val outXs: FloatArray
        val outYs: FloatArray
        when (masked) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                outIds = EMPTY_INT_ARRAY
                outXs = EMPTY_FLOAT_ARRAY
                outYs = EMPTY_FLOAT_ARRAY
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val upIdx = (action and MotionEvent.ACTION_POINTER_INDEX_MASK) shr MotionEvent.ACTION_POINTER_INDEX_SHIFT
                val remain = (pointerCount - 1).coerceAtLeast(0)
                if (remain == 0) {
                    outIds = EMPTY_INT_ARRAY
                    outXs = EMPTY_FLOAT_ARRAY
                    outYs = EMPTY_FLOAT_ARRAY
                } else {
                    outIds = IntArray(remain)
                    outXs = FloatArray(remain)
                    outYs = FloatArray(remain)
                    var dst = 0
                    for (i in 0 until pointerCount) {
                        if (i == upIdx || dst >= remain) continue
                        outIds[dst] = hybridIdsBuf[i]
                        outXs[dst] = hybridXsBuf[i]
                        outYs[dst] = hybridYsBuf[i]
                        dst++
                    }
                }
            }
            else -> {
                outIds = IntArray(pointerCount)
                outXs = FloatArray(pointerCount)
                outYs = FloatArray(pointerCount)
                for (i in 0 until pointerCount) {
                    outIds[i] = hybridIdsBuf[i]
                    outXs[i] = hybridXsBuf[i]
                    outYs[i] = hybridYsBuf[i]
                }
            }
        }

        try {
            touchFeedbackExecutor.execute {
                notifyRemoteCallbacks { it.onHybridTouchPoints(outIds, outXs, outYs) }
            }
        } catch (_: Throwable) {
        }
    }

    private fun clearHybridTouchFeedbackAsync() {
        try {
            touchFeedbackExecutor.execute {
                notifyRemoteCallbacks {
                    it.onHybridTouchPoints(EMPTY_INT_ARRAY, EMPTY_FLOAT_ARRAY, EMPTY_FLOAT_ARRAY)
                }
            }
        } catch (_: Throwable) {
        }
    }

    @Keep
    @Suppress("unused")
    fun onNativeVolumeKeyDoubleTap() {
        notifyRemoteCallbacks { it.onVolumeKeyToggleRequested() }
    }

    @Keep
    @Suppress("unused")
    fun onNativeEmergencyUngrab() {
        clickingActive.set(false)
        selfCheckConfirmed.set(false)
        currentMode.set(MODE_IDLE)
        statusDetail = "Volume-Down 3s emergency rollback released EVIOCGRAB."
        notifyRemoteCallbacks { it.onEmergencyUngrabTriggered() }
    }

    @Keep
    @Suppress("unused")
    fun onNativeSlotStatesChanged() {
        val copy = slotStatesBuf.copyOf()
        notifyRemoteCallbacks { it.onSlotStatesChanged(copy) }
    }

    @Keep
    @Suppress("unused")
    fun onNativeClickingCompleted() {
        clickingActive.set(false)
        statusDetail = "Armed (${backendLabel(currentMode.get())})"
        notifyRemoteCallbacks { it.onClickingCompleted() }
    }

    @Keep
    @Suppress("unused")
    fun onNativeTargetTriggerEvent(eventType: Int) {
        when (eventType) {
            TARGET_EVENT_NATIVE_TAP_STARTED,
            TARGET_EVENT_NATIVE_HOLD_STARTED -> {
                clickingActive.set(true)
                statusDetail = "Running (${backendLabel(currentMode.get())})"
            }
            TARGET_EVENT_NATIVE_TAP_STOPPED,
            TARGET_EVENT_NATIVE_HOLD_STOPPED -> {
                clickingActive.set(false)
                statusDetail = "Armed (${backendLabel(currentMode.get())})"
            }
        }
        notifyRemoteCallbacks { it.onTargetTriggerEvent(eventType) }
    }

    private inline fun notifyRemoteCallbacks(action: (ITouchMuxCallback) -> Unit) {
        synchronized(callbackBroadcastLock) {
            val count = remoteCallbacks.beginBroadcast()
            try {
                for (i in 0 until count) {
                    try {
                        action(remoteCallbacks.getBroadcastItem(i))
                    } catch (_: Throwable) {
                    }
                }
            } finally {
                remoteCallbacks.finishBroadcast()
            }
        }
    }

    override fun registerCallback(callback: ITouchMuxCallback?) {
        if (callback == null) return
        synchronized(callbackBroadcastLock) {
            remoteCallbacks.register(callback)
        }
    }

    override fun probeCapabilities(nativeLibDir: String?): String {
        val obj = JSONObject()
        val loaded = ensureNativeLoaded(nativeLibDir)
        obj.put("nativeLibLoaded", loaded)
        obj.put("nativeLoadError", nativeLoadError ?: "")
        obj.put("uid", android.os.Process.myUid())
        obj.put("pid", android.os.Process.myPid())

        if (loaded) {
            try {
                // Pure read-only probing: NEVER blindly kill sibling processes here
                val nativeJson = JSONObject(nativeProbeCapabilities())
                val keys = nativeJson.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    obj.put(key, nativeJson.get(key))
                }
            } catch (t: Throwable) {
                obj.put("nativeProbeError", t.message ?: "unknown")
            }
        } else {
            obj.put("uinputWritable", false)
            obj.put("uinputErrno", -1)
            obj.put("uhidWritable", false)
            obj.put("uhidErrno", -1)
            obj.put("touchDeviceReadable", false)
            obj.put("touchDeviceErrno", -1)
        }

        val fallbackReady = ensureFallbackInjectorReady()
        obj.put("fallbackInjectorReady", fallbackReady)
        obj.put("currentMode", currentMode.get())
        obj.put("preferredBackend", preferredBackend.get())
        obj.put("statusDetail", statusDetail)
        return obj.toString()
    }

    override fun cleanupOrphanProcesses(): Int = synchronized(nativeLifecycleLock) {
        if (!nativeLoaded.get()) return@synchronized 0
        try {
            nativeCleanupOrphans("")
        } catch (_: Throwable) {
            0
        }
    }

    override fun setPreferredBackend(backend: Int) {
        preferredBackend.set(backend.coerceIn(BACKEND_AUTO, BACKEND_FALLBACK))
    }

    override fun setVolumeKeyControlEnabled(enabled: Boolean) {
        volumeKeyEnabled.set(enabled)
        if (nativeLoaded.get()) {
            try {
                nativeSetVolumeKeyEnabled(enabled)
            } catch (_: Throwable) {
            }
        }
    }

    override fun setHybridTouchFeedbackEnabled(enabled: Boolean) {
        val prev = hybridTouchFeedbackEnabled.getAndSet(enabled)
        if (prev && !enabled) {
            clearHybridTouchFeedbackAsync()
        }
    }

    override fun setTargetTriggerConfig(
        mode: Int,
        zoneXs: FloatArray?,
        zoneYs: FloatArray?,
        zoneRadii: FloatArray?,
        displayWidth: Int,
        displayHeight: Int,
        rotation: Int,
        excludeLeft: Int,
        excludeTop: Int,
        excludeRight: Int,
        excludeBottom: Int,
        touchSlopPx: Float
    ) {
        val xs = zoneXs ?: FloatArray(0)
        val ys = zoneYs ?: FloatArray(0)
        val rs = zoneRadii ?: FloatArray(0)
        val safeW = displayWidth.coerceAtLeast(1)
        val safeH = displayHeight.coerceAtLeast(1)
        val safeSlop = touchSlopPx.coerceIn(12f, 160f)
        synchronized(targetTriggerCfgLock) {
            cachedTriggerMode = mode
            cachedTriggerXs = xs.copyOf()
            cachedTriggerYs = ys.copyOf()
            cachedTriggerRadii = rs.copyOf()
            cachedTriggerDispW = safeW
            cachedTriggerDispH = safeH
            cachedTriggerRotation = rotation
            cachedTriggerExL = excludeLeft
            cachedTriggerExT = excludeTop
            cachedTriggerExR = excludeRight
            cachedTriggerExB = excludeBottom
            cachedTriggerSlopPx = safeSlop
        }
        if (nativeLoaded.get()) {
            try {
                nativeSetTargetTriggerConfig(
                    mode,
                    xs,
                    ys,
                    rs,
                    safeW,
                    safeH,
                    rotation,
                    excludeLeft,
                    excludeTop,
                    excludeRight,
                    excludeBottom,
                    safeSlop
                )
            } catch (_: Throwable) {
            }
        }
    }

    private fun getSystemProperty(key: String): String {
        return try {
            val cls = Class.forName("android.os.SystemProperties")
            val get = cls.getMethod("get", String::class.java, String::class.java)
            (get.invoke(null, key, "") as? String).orEmpty().trim()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun isXiaomiThpTouchSystem(): Boolean {
        val hasXiaomiTouchNode = File("/dev/xiaomi-touch").exists() || File("/dev/xiaomi-thp").exists()
        if (!hasXiaomiTouchNode) return false
        if (getSystemProperty("init.svc.touchfeature-service") == "running") return true
        return getSystemProperty("ro.vendor.touchfeature.type").isNotEmpty()
    }

    private fun isHybridInjectPermittedOnXiaomi(): Boolean {
        if (android.os.Process.myUid() == 0) return true
        return getSystemProperty("persist.security.adbinput") == "1"
    }

    /**
     * Resolves the effective native backend passed to TouchMuxEngine::initAndGrab.
     * On Xiaomi THP devices (vendor.xiaomi.hw.touchfeature-service / libtouchreport_hal),
     * the THP daemon scans /dev/input/event* by multi-touch capabilities on restart and can
     * mis-bind to any uinput/uhid virtual touchscreen node, permanently breaking physical touch
     * once that virtual node is later destroyed. Preferring Tier 3 Hybrid (EVIOCGRAB + zero-GC
     * IInputManager.injectInputEvent) creates zero /dev/input/event* nodes and eliminates this
     * conflict completely, provided MIUI ADB input injection is permitted (or running as UID 0).
     */
    private fun resolveEffectiveNativeBackend(prefBackend: Int): Int {
        if (prefBackend == BACKEND_HYBRID) {
            return if (ensureFallbackInjectorReady()) BACKEND_HYBRID else -1003
        }
        if (prefBackend == BACKEND_AUTO) {
            val hybridReady = ensureFallbackInjectorReady()
            if (hybridReady && isXiaomiThpTouchSystem() && isHybridInjectPermittedOnXiaomi()) {
                Log.i(
                    TAG,
                    "Detected Xiaomi THP touch subsystem; selecting Tier 3 Hybrid backend in AUTO mode to avoid /dev/input THP mis-binding."
                )
                return BACKEND_HYBRID
            }
        }
        return prefBackend
    }

    override fun initNativeEngine(
        nativeLibDir: String?,
        displayWidth: Int,
        displayHeight: Int,
        rotation: Int,
        prefBackend: Int
    ): Int = synchronized(nativeLifecycleLock) {
        preferredBackend.set(prefBackend.coerceIn(BACKEND_AUTO, BACKEND_FALLBACK))
        if (prefBackend == BACKEND_FALLBACK) {
            stopNativeSilently()
            val ready = ensureFallbackInjectorReady()
            currentMode.set(if (ready) MODE_SHIZUKU_FALLBACK else MODE_IDLE)
            selfCheckConfirmed.set(ready)
            statusDetail = if (ready) "Fallback InputManager Ready" else "Fallback InputManager unavailable"
            return@synchronized if (ready) 0 else -1003
        }
        if (!ensureNativeLoaded(nativeLibDir)) {
            statusDetail = nativeLoadError ?: "Native load failed"
            return@synchronized -1001
        }
        val effectivePref = resolveEffectiveNativeBackend(prefBackend)
        if (effectivePref < 0) {
            statusDetail = "Tier 3 Hybrid InputManager unavailable"
            return@synchronized effectivePref
        }
        val rc = nativeInitAndGrab(displayWidth, displayHeight, rotation, 0, effectivePref)
        if (rc == 0) {
            selfCheckConfirmed.set(true)
            val mode = resolveNativeMode()
            currentMode.set(mode)
            statusDetail = "${backendLabel(mode)}: ${nativeGetTouchDeviceInfo()}"
        } else {
            statusDetail = nativeGetLastError().ifBlank { "Native init failed ($rc)" }
        }
        rc
    }

    override fun startSelfCheckGrab(
        nativeLibDir: String?,
        displayWidth: Int,
        displayHeight: Int,
        rotation: Int,
        timeoutMs: Int,
        prefBackend: Int
    ): Int = synchronized(nativeLifecycleLock) {
        preferredBackend.set(prefBackend.coerceIn(BACKEND_AUTO, BACKEND_FALLBACK))
        if (prefBackend == BACKEND_FALLBACK) {
            stopNativeSilently()
            val ready = ensureFallbackInjectorReady()
            currentMode.set(if (ready) MODE_SHIZUKU_FALLBACK else MODE_IDLE)
            selfCheckConfirmed.set(ready)
            statusDetail = if (ready) "Forced Fallback Mode Ready" else "Fallback unavailable"
            return@synchronized if (ready) 0 else -1003
        }
        if (!ensureNativeLoaded(nativeLibDir)) {
            statusDetail = nativeLoadError ?: "Native load failed"
            return@synchronized -1001
        }
        val effectivePref = resolveEffectiveNativeBackend(prefBackend)
        if (effectivePref < 0) {
            statusDetail = "Tier 3 Hybrid InputManager unavailable"
            return@synchronized effectivePref
        }
        stopFallbackThread()
        selfCheckConfirmed.set(false)
        cancelWatchdogTask()

        val safeTimeout = timeoutMs.coerceIn(2000, 15000)
        val rc = nativeInitAndGrab(displayWidth, displayHeight, rotation, safeTimeout, effectivePref)
        if (rc != 0) {
            currentMode.set(MODE_IDLE)
            statusDetail = nativeGetLastError().ifBlank { "Native grab failed ($rc)" }
            return@synchronized rc
        }

        val mode = resolveNativeMode()
        currentMode.set(mode)
        statusDetail = "5s Touch Self-Check Pending [${backendLabel(mode)}]..."

        selfCheckWatchdogTask = watchdogExecutor.schedule({
            synchronized(nativeLifecycleLock) {
                if (!selfCheckConfirmed.get() && nativeLoaded.get()) {
                    Log.w(TAG, "JVM watchdog enforcing self-check rollback.")
                    try {
                        nativeShutdown()
                    } catch (_: Throwable) {
                    }
                    if (isNativeMode(currentMode.get())) {
                        currentMode.set(MODE_IDLE)
                        statusDetail = "Self-check timed out; safely rolled back."
                    }
                }
            }
        }, safeTimeout.toLong() + 150L, TimeUnit.MILLISECONDS)

        0
    }

    override fun confirmSelfCheck(): Boolean = synchronized(nativeLifecycleLock) {
        cancelWatchdogTask()
        if (preferredBackend.get() == BACKEND_FALLBACK && currentMode.get() == MODE_SHIZUKU_FALLBACK) {
            selfCheckConfirmed.set(true)
            return@synchronized true
        }
        if (!nativeLoaded.get()) return@synchronized false
        val ok = nativeConfirmSelfCheck()
        if (ok) {
            selfCheckConfirmed.set(true)
            val mode = resolveNativeMode()
            currentMode.set(mode)
            statusDetail = "${backendLabel(mode)} Verified: ${nativeGetTouchDeviceInfo()}"
        } else {
            selfCheckConfirmed.set(false)
            currentMode.set(MODE_IDLE)
            statusDetail = if (nativeDidRollback()) {
                "Self-check expired and rolled back automatically."
            } else {
                nativeGetLastError().ifBlank { "Native TouchMux not active." }
            }
        }
        ok
    }

    override fun cancelSelfCheckAndUngrab() = synchronized(nativeLifecycleLock) {
        cancelWatchdogTask()
        selfCheckConfirmed.set(false)
        clickingActive.set(false)
        stopFallbackThread()
        stopNativeSilently()
        currentMode.set(MODE_IDLE)
        statusDetail = "Exclusive grab released; physical touch restored."
    }

    private fun stopNativeSilently() {
        if (nativeLoaded.get()) {
            try {
                nativeShutdown()
            } catch (_: Throwable) {
            }
        }
    }

    private fun cancelWatchdogTask() {
        selfCheckWatchdogTask?.cancel(false)
        selfCheckWatchdogTask = null
    }

    private fun resolveNativeMode(): Int {
        val m = if (nativeLoaded.get()) nativeGetBackendMode() else 0
        return when (m) {
            1 -> MODE_NATIVE_UINPUT
            2 -> MODE_NATIVE_UHID
            3 -> MODE_HYBRID_EVDEV_INJECT
            else -> MODE_IDLE
        }
    }

    override fun startClicking(
        targets: MutableList<ClickTargetParceled>?,
        displayWidth: Int,
        displayHeight: Int,
        rotation: Int,
        allowFallback: Boolean,
        executionMode: Int,
        presetLoopCount: Int,
        jitterRadiusPx: Float,
        prefBackend: Int
    ): Int {
        val list = targets ?: emptyList()
        preferredBackend.set(prefBackend.coerceIn(BACKEND_AUTO, BACKEND_FALLBACK))

        if (prefBackend == BACKEND_FALLBACK) {
            stopNativeSilently()
            return startFallbackInternal(
                list = list,
                displayWidth = displayWidth,
                displayHeight = displayHeight,
                executionMode = executionMode,
                presetLoopCount = presetLoopCount,
                jitterRadiusPx = jitterRadiusPx
            )
        }

        val nativeActive = nativeLoaded.get() && nativeGetState() == NATIVE_STATE_RUNNING_GRABBED
        if (nativeActive) {
            stopFallbackThread()
            val mode = resolveNativeMode()
            pushTargetsToNative(
                list = list,
                running = true,
                displayW = displayWidth,
                displayH = displayHeight,
                rotation = rotation,
                jitterRadiusPx = jitterRadiusPx,
                executionMode = executionMode,
                presetLoopCount = presetLoopCount,
                forceReset = true
            )
            currentMode.set(mode)
            clickingActive.set(true)
            statusDetail = "Running (${backendLabel(mode)})"
            return mode
        }

        if (!allowFallback) {
            statusDetail = "Native TouchMux not active and fallback disabled."
            return -1002
        }

        return startFallbackInternal(
            list = list,
            displayWidth = displayWidth,
            displayHeight = displayHeight,
            executionMode = executionMode,
            presetLoopCount = presetLoopCount,
            jitterRadiusPx = jitterRadiusPx
        )
    }

    private fun startFallbackInternal(
        list: List<ClickTargetParceled>,
        displayWidth: Int,
        displayHeight: Int,
        executionMode: Int,
        presetLoopCount: Int,
        jitterRadiusPx: Float
    ): Int {
        if (!ensureFallbackInjectorReady()) {
            statusDetail = "Fallback InputManager injector unavailable."
            return -1003
        }
        if (fallbackIsRawMacro.getAndSet(false)) {
            stopFallbackThread()
        }
        synchronized(fallbackLock) {
            fallbackTargets = list.toList()
            fallbackDisplayW = displayWidth.coerceAtLeast(1)
            fallbackDisplayH = displayHeight.coerceAtLeast(1)
            fallbackExecutionMode = executionMode
            fallbackPresetLoopCount = presetLoopCount.coerceIn(0, 9999)
            fallbackJitterRadiusPx = jitterRadiusPx.coerceIn(0f, 16f)
            fallbackConfigVersion++
        }
        clickingActive.set(true)
        currentMode.set(MODE_SHIZUKU_FALLBACK)
        startOrWakeFallbackThread()
        statusDetail = "Running (UID ${android.os.Process.myUid()} Fallback)"
        return MODE_SHIZUKU_FALLBACK
    }

    override fun updateTargets(
        targets: MutableList<ClickTargetParceled>?,
        displayWidth: Int,
        displayHeight: Int,
        rotation: Int,
        executionMode: Int,
        presetLoopCount: Int,
        jitterRadiusPx: Float
    ) {
        val list = targets ?: emptyList()
        val running = clickingActive.get()
        if (isNativeMode(currentMode.get()) && nativeLoaded.get()) {
            pushTargetsToNative(
                list = list,
                running = running,
                displayW = displayWidth,
                displayH = displayHeight,
                rotation = rotation,
                jitterRadiusPx = jitterRadiusPx,
                executionMode = executionMode,
                presetLoopCount = presetLoopCount,
                forceReset = false
            )
        } else {
            synchronized(fallbackLock) {
                fallbackTargets = list.toList()
                fallbackDisplayW = displayWidth.coerceAtLeast(1)
                fallbackDisplayH = displayHeight.coerceAtLeast(1)
                fallbackExecutionMode = executionMode
                fallbackPresetLoopCount = presetLoopCount.coerceIn(0, 9999)
                fallbackJitterRadiusPx = jitterRadiusPx.coerceIn(0f, 16f)
                fallbackConfigVersion++
            }
        }
    }

    override fun updateDisplayMetrics(displayWidth: Int, displayHeight: Int, rotation: Int) {
        if (nativeLoaded.get()) {
            nativeUpdateDisplayMetrics(displayWidth, displayHeight, rotation)
        }
        synchronized(fallbackLock) {
            fallbackDisplayW = displayWidth.coerceAtLeast(1)
            fallbackDisplayH = displayHeight.coerceAtLeast(1)
        }
    }

    override fun stopClicking() {
        clickingActive.set(false)
        clearRpcFallbackPointers()
        if (isNativeMode(currentMode.get()) && nativeLoaded.get()) {
            nativeStopClicking()
            statusDetail = "Armed (${backendLabel(currentMode.get())})"
        } else {
            stopFallbackThread()
            if (currentMode.get() == MODE_SHIZUKU_FALLBACK) {
                statusDetail = "Ready (Shizuku Fallback)"
            }
        }
    }

    override fun shutdownEngine() = synchronized(nativeLifecycleLock) {
        cancelWatchdogTask()
        clickingActive.set(false)
        selfCheckConfirmed.set(false)
        clearRpcFallbackPointers()
        stopFallbackThread()
        stopNativeSilently()
        currentMode.set(MODE_IDLE)
        statusDetail = "Engine stopped."
        if (hybridTouchFeedbackEnabled.get()) {
            clearHybridTouchFeedbackAsync()
        }
    }

    override fun getEngineMode(): Int = currentMode.get()

    override fun getStatusDetail(): String = statusDetail

    override fun getSlotStates(): IntArray {
        return if (isNativeMode(currentMode.get()) && nativeLoaded.get()) {
            try {
                nativeGetSlotStates()
            } catch (_: Throwable) {
                slotStatesBuf.copyOf()
            }
        } else {
            slotStatesBuf.copyOf()
        }
    }

    private fun rpcFallbackAllocPointerId(): Int {
        for (pid in 0 until MAX_SLOTS) {
            if (rpcFallbackPointers.none { it.pointerId == pid }) {
                return pid
            }
        }
        val victim = rpcFallbackPointers.firstOrNull { it.keyTag == -1 } ?: rpcFallbackPointers.first()
        val freedId = victim.pointerId
        rpcFallbackReleasePointer(victim)
        return freedId
    }

    private fun rpcFallbackPressDown(keyTag: Int, x: Float, y: Float): RpcFallbackPointer {
        val pid = rpcFallbackAllocPointerId()
        val now = SystemClock.uptimeMillis()
        val wasEmpty = rpcFallbackPointers.isEmpty()
        if (wasEmpty) {
            rpcFallbackDownTimeMs = now
        }
        val ptr = RpcFallbackPointer(pointerId = pid, keyTag = keyTag, x = x, y = y)
        rpcFallbackPointers.add(ptr)
        val count = rpcFallbackPointers.size
        for (i in 0 until count) {
            val p = rpcFallbackPointers[i]
            rpcFbIds[i] = p.pointerId
            rpcFbXs[i] = p.x
            rpcFbYs[i] = p.y
            rpcFbPs[i] = 0.16f
            rpcFbSs[i] = 0.16f
        }
        val action = if (wasEmpty) {
            MotionEvent.ACTION_DOWN
        } else {
            MotionEvent.ACTION_POINTER_DOWN or ((count - 1) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        }
        injectMotionFrameZeroGc(rpcFallbackDownTimeMs, now, action, count, rpcFbIds, rpcFbXs, rpcFbYs, rpcFbPs, rpcFbSs)
        return ptr
    }

    private fun rpcFallbackReleasePointer(ptr: RpcFallbackPointer) {
        val idx = rpcFallbackPointers.indexOf(ptr)
        if (idx < 0) return
        ptr.releaseTask?.cancel(false)
        ptr.releaseTask = null
        val now = SystemClock.uptimeMillis()
        val count = rpcFallbackPointers.size
        for (i in 0 until count) {
            val p = rpcFallbackPointers[i]
            rpcFbIds[i] = p.pointerId
            rpcFbXs[i] = p.x
            rpcFbYs[i] = p.y
            rpcFbPs[i] = 0.16f
            rpcFbSs[i] = 0.16f
        }
        val action = if (count == 1) {
            MotionEvent.ACTION_UP
        } else {
            MotionEvent.ACTION_POINTER_UP or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        }
        injectMotionFrameZeroGc(rpcFallbackDownTimeMs, now, action, count, rpcFbIds, rpcFbXs, rpcFbYs, rpcFbPs, rpcFbSs)
        rpcFallbackPointers.removeAt(idx)
        if (rpcFallbackPointers.isEmpty()) {
            rpcFallbackDownTimeMs = 0L
        }
    }

    private fun clearRpcFallbackPointers() {
        try {
            rpcFallbackExecutor.execute {
                while (rpcFallbackPointers.isNotEmpty()) {
                    rpcFallbackReleasePointer(rpcFallbackPointers.last())
                }
            }
        } catch (_: Throwable) {
        }
    }

    override fun injectRpcTap(x: Float, y: Float, durationMs: Long) {
        val dur = durationMs.coerceIn(8L, 10_000L)
        if (isNativeMode(currentMode.get()) && nativeLoaded.get() && nativeGetState() == NATIVE_STATE_RUNNING_GRABBED) {
            nativeInjectRpcTap(x, y, dur)
            return
        }
        if (!ensureFallbackInjectorReady()) return
        rpcFallbackExecutor.execute {
            val ptr = rpcFallbackPressDown(keyTag = -1, x = x, y = y)
            ptr.releaseTask = rpcFallbackExecutor.schedule(
                { rpcFallbackReleasePointer(ptr) },
                dur,
                TimeUnit.MILLISECONDS
            )
        }
    }

    override fun injectRpcSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val dur = durationMs.coerceIn(8L, 15_000L)
        if (isNativeMode(currentMode.get()) && nativeLoaded.get() && nativeGetState() == NATIVE_STATE_RUNNING_GRABBED) {
            nativeInjectRpcSwipe(x1, y1, x2, y2, dur)
            return
        }
        if (!ensureFallbackInjectorReady()) return
        rpcFallbackExecutor.execute {
            val downTime = SystemClock.uptimeMillis()
            val ids = IntArray(1) { 9 }
            val xs = FloatArray(1) { x1 }
            val ys = FloatArray(1) { y1 }
            val ps = FloatArray(1) { 0.16f }
            val ss = FloatArray(1) { 0.16f }
            injectMotionFrameZeroGc(downTime, downTime, MotionEvent.ACTION_DOWN, 1, ids, xs, ys, ps, ss)
            val steps = (dur / 8L).toInt().coerceAtLeast(2)
            for (s in 1..steps) {
                try {
                    Thread.sleep(8L)
                } catch (_: InterruptedException) {
                    break
                }
                val t = s.toFloat() / steps.toFloat()
                xs[0] = x1 + (x2 - x1) * t
                ys[0] = y1 + (y2 - y1) * t
                injectMotionFrameZeroGc(
                    downTime,
                    SystemClock.uptimeMillis(),
                    MotionEvent.ACTION_MOVE,
                    1,
                    ids,
                    xs,
                    ys,
                    ps,
                    ss
                )
            }
            injectMotionFrameZeroGc(
                downTime,
                SystemClock.uptimeMillis(),
                MotionEvent.ACTION_UP,
                1,
                ids,
                xs,
                ys,
                ps,
                ss
            )
        }
    }

    override fun setRpcHold(holdId: Int, down: Boolean, x: Float, y: Float) {
        if (isNativeMode(currentMode.get()) && nativeLoaded.get() && nativeGetState() == NATIVE_STATE_RUNNING_GRABBED) {
            nativeSetRpcHold(holdId, down, x, y)
            return
        }
        if (!ensureFallbackInjectorReady()) return
        rpcFallbackExecutor.execute {
            val existing = rpcFallbackPointers.firstOrNull { it.keyTag == holdId }
            if (down) {
                if (existing != null) {
                    rpcFallbackReleasePointer(existing)
                }
                rpcFallbackPressDown(keyTag = holdId, x = x, y = y)
            } else if (existing != null) {
                rpcFallbackReleasePointer(existing)
            }
        }
    }

    override fun startTouchRecording(
        displayWidth: Int,
        displayHeight: Int,
        rotation: Int,
        excludeLeft: Int,
        excludeTop: Int,
        excludeRight: Int,
        excludeBottom: Int
    ): Boolean = synchronized(nativeLifecycleLock) {
        if (!nativeLoaded.get()) return@synchronized false
        try {
            cancelWatchdogTask()
            stopFallbackThread()
            clickingActive.set(false)
            selfCheckConfirmed.set(false)
            currentMode.set(MODE_IDLE)
            val ok = nativeStartRecording(
                displayWidth,
                displayHeight,
                rotation,
                excludeLeft,
                excludeTop,
                excludeRight,
                excludeBottom
            )
            statusDetail = if (ok) {
                "Recording Touch..."
            } else {
                nativeGetLastError().ifBlank { "Touch recording start failed." }
            }
            ok
        } catch (t: Throwable) {
            Log.e(TAG, "startTouchRecording failed", t)
            false
        }
    }

    override fun updateRecordingExcludeRect(excludeLeft: Int, excludeTop: Int, excludeRight: Int, excludeBottom: Int) {
        if (!nativeLoaded.get()) return
        try {
            nativeUpdateRecordingExcludeRect(excludeLeft, excludeTop, excludeRight, excludeBottom)
        } catch (_: Throwable) {
        }
    }

    override fun getTouchRecordingStats(): LongArray {
        if (!nativeLoaded.get()) return longArrayOf(0L, 0L, 0L, 0L)
        return try {
            nativeGetRecordingStats()
        } catch (_: Throwable) {
            longArrayOf(0L, 0L, 0L, 0L)
        }
    }

    override fun stopTouchRecording(): String = synchronized(nativeLifecycleLock) {
        if (!nativeLoaded.get()) return@synchronized ""
        return try {
            val res = nativeStopRecording()
            statusDetail = "Recording stopped."
            res
        } catch (t: Throwable) {
            Log.e(TAG, "stopTouchRecording failed", t)
            ""
        }
    }

    override fun cancelTouchRecording() = synchronized(nativeLifecycleLock) {
        if (!nativeLoaded.get()) return@synchronized
        try {
            nativeCancelRecording()
        } catch (_: Throwable) {
        }
    }

    override fun startRawMacroFromFd(
        dataFd: android.os.ParcelFileDescriptor?,
        eventCount: Int,
        totalDurationMs: Long,
        loopCount: Int,
        displayWidth: Int,
        displayHeight: Int,
        rotation: Int,
        allowFallback: Boolean,
        prefBackend: Int
    ): Int {
        if (dataFd == null || eventCount <= 0 || eventCount > 2_000_000) {
            try {
                dataFd?.close()
            } catch (_: Throwable) {
            }
            statusDetail = "Raw macro FD payload invalid."
            return -1004
        }
        val tArr = LongArray(eventCount)
        val fArr = IntArray(eventCount)
        val kArr = IntArray(eventCount)
        val xArr = FloatArray(eventCount)
        val yArr = FloatArray(eventCount)
        try {
            java.io.DataInputStream(
                java.io.BufferedInputStream(
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(dataFd),
                    16 * 1024
                )
            ).use { input ->
                for (i in 0 until eventCount) {
                    tArr[i] = input.readLong()
                    fArr[i] = input.readInt()
                    kArr[i] = input.readInt()
                    xArr[i] = input.readFloat()
                    yArr[i] = input.readFloat()
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to read raw macro stream from FD", t)
            statusDetail = "Raw macro FD read error: ${t.message}"
            return -1005
        }
        return startRawMacro(
            timesMs = tArr,
            fingerIds = fArr,
            eventKinds = kArr,
            normXs = xArr,
            normYs = yArr,
            totalDurationMs = totalDurationMs,
            loopCount = loopCount,
            displayWidth = displayWidth,
            displayHeight = displayHeight,
            rotation = rotation,
            allowFallback = allowFallback,
            prefBackend = prefBackend
        )
    }

    override fun startRawMacro(
        timesMs: LongArray?,
        fingerIds: IntArray?,
        eventKinds: IntArray?,
        normXs: FloatArray?,
        normYs: FloatArray?,
        totalDurationMs: Long,
        loopCount: Int,
        displayWidth: Int,
        displayHeight: Int,
        rotation: Int,
        allowFallback: Boolean,
        prefBackend: Int
    ): Int {
        val tArr = timesMs ?: return -1004
        val fArr = fingerIds ?: return -1004
        val kArr = eventKinds ?: return -1004
        val xArr = normXs ?: return -1004
        val yArr = normYs ?: return -1004
        if (tArr.isEmpty() || fArr.size != tArr.size || kArr.size != tArr.size || xArr.size != tArr.size || yArr.size != tArr.size) {
            statusDetail = "Raw macro event stream is empty or invalid."
            return -1004
        }

        val safeLoop = loopCount.coerceIn(0, 9999)
        val safeTotalDur = totalDurationMs.coerceAtLeast(8L)
        preferredBackend.set(prefBackend.coerceIn(BACKEND_AUTO, BACKEND_FALLBACK))

        if (prefBackend == BACKEND_FALLBACK) {
            stopNativeSilently()
            return startFallbackRawMacroInternal(
                timesMs = tArr,
                fingerIds = fArr,
                eventKinds = kArr,
                normXs = xArr,
                normYs = yArr,
                totalDurationMs = safeTotalDur,
                loopCount = safeLoop,
                displayWidth = displayWidth,
                displayHeight = displayHeight
            )
        }

        val nativeActive = nativeLoaded.get() && nativeGetState() == NATIVE_STATE_RUNNING_GRABBED
        if (nativeActive) {
            stopFallbackThread()
            fallbackIsRawMacro.set(false)
            val mode = resolveNativeMode()
            nativeSetRawMacroAndRunning(
                tArr,
                fArr,
                kArr,
                xArr,
                yArr,
                safeTotalDur,
                safeLoop,
                true,
                displayWidth.coerceAtLeast(1),
                displayHeight.coerceAtLeast(1),
                rotation
            )
            currentMode.set(mode)
            clickingActive.set(true)
            statusDetail = "Running Raw Macro (${backendLabel(mode)})"
            return mode
        }

        if (!allowFallback) {
            statusDetail = "Native TouchMux not active and fallback disabled."
            return -1002
        }

        return startFallbackRawMacroInternal(
            timesMs = tArr,
            fingerIds = fArr,
            eventKinds = kArr,
            normXs = xArr,
            normYs = yArr,
            totalDurationMs = safeTotalDur,
            loopCount = safeLoop,
            displayWidth = displayWidth,
            displayHeight = displayHeight
        )
    }

    override fun launchActivityViaShell(
        packageName: String?,
        className: String?,
        openTab: String?
    ): Boolean {
        val pkg = packageName?.trim().orEmpty()
        val cls = className?.trim().orEmpty()
        if (pkg.isEmpty() || cls.isEmpty()) return false
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_SINGLE_TOP or
            Intent.FLAG_ACTIVITY_CLEAR_TOP or
            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        val cmd = ArrayList<String>(12).apply {
            add("/system/bin/am")
            add("start")
            add("-n")
            add("$pkg/$cls")
            add("-f")
            add(flags.toString())
            if (!openTab.isNullOrBlank()) {
                add("--es")
                add("open_tab")
                add(openTab.trim())
            }
        }
        return try {
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val finished = proc.waitFor(3, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                false
            } else {
                proc.exitValue() == 0
            }
        } catch (t: Throwable) {
            Log.w(TAG, "launchActivityViaShell failed: ${t.message}")
            false
        }
    }

    override fun captureTouchEvents(
        durationSec: Int,
        touchNodeHint: String?,
        compact: Boolean
    ): String {
        val safeSec = durationSec.coerceIn(2, 8)
        val nativeInfo = if (nativeLoaded.get()) {
            try { nativeGetTouchDeviceInfo() } catch (_: Throwable) { "" }
        } else ""
        val effectiveInfo = touchNodeHint?.trim().orEmpty().ifBlank { nativeInfo }
        val nodePath = Regex("/dev/input/event\\d+").find(effectiveInfo)?.value

        val sb = StringBuilder(if (compact) 512 else 4096)
        if (compact) {
            sb.appendLine("D:${Build.MANUFACTURER} ${Build.MODEL} A${Build.VERSION.RELEASE}")
            sb.appendLine("N:${effectiveInfo.ifBlank { nodePath ?: "?" }}")
        } else {
            sb.appendLine("=== ZeroInterrupt Touch Capture ===")
            sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
            sb.appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            val hwVer = getSystemProperty("hw_sc.build.platform.version")
                .ifBlank { getSystemProperty("ro.build.version.emui") }
                .ifBlank { getSystemProperty("ro.build.version.magic") }
            if (hwVer.isNotBlank()) sb.appendLine("ROM: $hwVer")
            sb.appendLine("TouchNode: ${effectiveInfo.ifBlank { "<unknown>" }}")
        }

        // 1. Capture capabilities
        try {
            val lpCmd = if (nodePath != null) listOf("/system/bin/getevent", "-lp", nodePath)
            else listOf("/system/bin/getevent", "-lp")
            val proc = ProcessBuilder(lpCmd).redirectErrorStream(true).start()
            val rawCaps = ArrayList<String>(64)
            val reader = Thread {
                try {
                    proc.inputStream.bufferedReader().useLines { seq ->
                        for (line in seq) {
                            if (rawCaps.size < 80) rawCaps.add(line)
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            reader.start()
            if (!proc.waitFor(2, TimeUnit.SECONDS)) proc.destroyForcibly()
            reader.join(500)

            if (compact) {
                fun findMax(token: String): String? {
                    val line = rawCaps.firstOrNull { it.contains(token) } ?: return null
                    return Regex("max\\s+(\\d+)").find(line)?.groupValues?.getOrNull(1) ?: "Y"
                }
                val capsParts = ArrayList<String>(6)
                findMax("ABS_MT_SLOT")?.let { capsParts.add("S=$it") }
                findMax("ABS_MT_TRACKING_ID")?.let { capsParts.add("T=$it") }
                findMax("ABS_MT_POSITION_X")?.let { capsParts.add("X=$it") }
                findMax("ABS_MT_POSITION_Y")?.let { capsParts.add("Y=$it") }
                if (rawCaps.any { it.contains("BTN_TOUCH") }) capsParts.add("BTN=1")
                if (rawCaps.any { it.contains("INPUT_PROP_DIRECT") }) capsParts.add("DIR=1")
                sb.appendLine("C:${capsParts.joinToString(" ").ifBlank { "none" }}")
            } else {
                sb.appendLine("--- Capabilities ---")
                rawCaps.forEach { sb.appendLine(it) }
            }
        } catch (t: Throwable) {
            sb.appendLine("Caps err: ${t.message}")
        }

        // 2. Capture live raw evdev events
        try {
            val ltCmd = if (nodePath != null) listOf("/system/bin/getevent", "-lt", nodePath)
            else listOf("/system/bin/getevent", "-lt")
            val proc = ProcessBuilder(ltCmd).redirectErrorStream(true).start()
            val rawLines = ArrayList<String>(200)
            val maxRaw = if (compact) 260 else 160
            val reader = Thread {
                try {
                    proc.inputStream.bufferedReader().useLines { seq ->
                        for (line in seq) {
                            if (rawLines.size < maxRaw) {
                                rawLines.add(line)
                            } else {
                                break
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            reader.start()
            proc.waitFor(safeSec.toLong(), TimeUnit.SECONDS)
            proc.destroyForcibly()
            reader.join(600)

            if (compact) {
                sb.appendLine("E:")
                val frameTokens = ArrayList<String>(8)
                var moveOnlyStreak = 0
                var framesEmitted = 0
                for (raw in rawLines) {
                    val cleaned = raw
                        .replace(Regex("^\\[\\s*[0-9.]+\\]\\s*"), "")
                        .replace(Regex("/dev/input/event\\d+:\\s*"), "")
                        .trim()
                    val parts = cleaned.split(Regex("\\s+"))
                    if (parts.size < 3) continue
                    val code = parts[1]
                    val value = parts[2]
                    when (code) {
                        "ABS_MT_SLOT" -> frameTokens.add("S${value.toIntOrNull(16) ?: value}")
                        "ABS_MT_TRACKING_ID" -> {
                            val tid = if (value.equals("ffffffff", ignoreCase = true)) "-1"
                            else (value.toIntOrNull(16)?.toString() ?: value)
                            frameTokens.add("T$tid")
                        }
                        "ABS_MT_POSITION_X" -> frameTokens.add("X${value.toIntOrNull(16) ?: value}")
                        "ABS_MT_POSITION_Y" -> frameTokens.add("Y${value.toIntOrNull(16) ?: value}")
                        "BTN_TOUCH" -> frameTokens.add(if (value.equals("DOWN", true) || value == "00000001") "BD" else "BU")
                        "SYN_MT_REPORT" -> frameTokens.add("MT")
                        "SYN_REPORT" -> {
                            if (frameTokens.isNotEmpty()) {
                                val isImportant = frameTokens.any {
                                    it.startsWith("T") || it.startsWith("B") || it == "MT" || it.startsWith("S")
                                }
                                if (isImportant) {
                                    moveOnlyStreak = 0
                                } else {
                                    moveOnlyStreak++
                                }
                                if (isImportant || moveOnlyStreak <= 2) {
                                    val lineStr = frameTokens.joinToString(" ")
                                    if (sb.length + lineStr.length + 2 <= 465) {
                                        sb.appendLine(lineStr)
                                        framesEmitted++
                                    }
                                }
                                frameTokens.clear()
                            }
                        }
                    }
                }
                if (framesEmitted == 0) {
                    sb.appendLine("<no events>")
                }
            } else {
                sb.appendLine("--- Events (${safeSec}s, ${rawLines.size} lines) ---")
                if (rawLines.isEmpty()) {
                    sb.appendLine("<no events - swipe screen during capture>")
                } else {
                    rawLines.forEach { sb.appendLine(it) }
                }
            }
        } catch (t: Throwable) {
            sb.appendLine("Capture err: ${t.message}")
        }
        return if (compact && sb.length > 480) sb.substring(0, 480) else sb.toString()
    }

    @android.annotation.SuppressLint("BlockedPrivateApi")
    private fun resolveSkipScreenshotFlag(): Int {
        return try {
            val f = SurfaceControl::class.java.getDeclaredField("SKIP_SCREENSHOT")
            f.isAccessible = true
            f.getInt(null)
        } catch (_: Throwable) {
            DEFAULT_LAYER_SKIP_SCREENSHOT_FLAG
        }
    }

    @android.annotation.SuppressLint("BlockedPrivateApi")
    override fun setSurfaceSkipScreenshot(surfaceBundle: Bundle?, skip: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || surfaceBundle == null) {
            return false
        }
        var sc: SurfaceControl? = null
        return try {
            surfaceBundle.classLoader = SurfaceControl::class.java.classLoader
            sc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                surfaceBundle.getParcelable(KEY_SURFACE_CONTROL, SurfaceControl::class.java)
            } else {
                @Suppress("DEPRECATION")
                surfaceBundle.getParcelable(KEY_SURFACE_CONTROL)
            }
            if (sc == null || !sc.isValid) {
                return false
            }
            val tx = SurfaceControl.Transaction()
            try {
                val flag = resolveSkipScreenshotFlag()
                val flagVal = if (skip) flag else 0
                var applied = false

                // Path 1: Android 12/13+ hidden Transaction.setSkipScreenshot(SurfaceControl, boolean)
                try {
                    val setSkipMethod = SurfaceControl.Transaction::class.java.getDeclaredMethod(
                        "setSkipScreenshot",
                        SurfaceControl::class.java,
                        Boolean::class.javaPrimitiveType
                    )
                    setSkipMethod.isAccessible = true
                    setSkipMethod.invoke(tx, sc, skip)
                    applied = true
                } catch (_: Throwable) {
                }

                // Path 2: Transaction.setFlags(SurfaceControl, int, int)
                if (!applied) {
                    try {
                        val setFlagsMethod = SurfaceControl.Transaction::class.java.getDeclaredMethod(
                            "setFlags",
                            SurfaceControl::class.java,
                            Int::class.javaPrimitiveType,
                            Int::class.javaPrimitiveType
                        )
                        setFlagsMethod.isAccessible = true
                        setFlagsMethod.invoke(tx, sc, flagVal, flag)
                        applied = true
                    } catch (_: Throwable) {
                    }
                }

                // Path 3: Direct SurfaceControl.nativeSetFlags(long txNativeObj, long scNativeObj, int flags, int mask)
                if (!applied) {
                    val txNativeField = SurfaceControl.Transaction::class.java.getDeclaredField("mNativeObject")
                    txNativeField.isAccessible = true
                    val scNativeField = SurfaceControl::class.java.getDeclaredField("mNativeObject")
                    scNativeField.isAccessible = true
                    val txNativeObj = txNativeField.getLong(tx)
                    val scNativeObj = scNativeField.getLong(sc)
                    if (txNativeObj != 0L && scNativeObj != 0L) {
                        val nativeSetFlags = SurfaceControl::class.java.getDeclaredMethod(
                            "nativeSetFlags",
                            Long::class.javaPrimitiveType,
                            Long::class.javaPrimitiveType,
                            Int::class.javaPrimitiveType,
                            Int::class.javaPrimitiveType
                        )
                        nativeSetFlags.isAccessible = true
                        nativeSetFlags.invoke(null, txNativeObj, scNativeObj, flagVal, flag)
                        applied = true
                    }
                }

                if (!applied) {
                    Log.w(TAG, "setSurfaceSkipScreenshot(skip=$skip): no supported SurfaceControl API path")
                    return false
                }
                tx.apply()
                true
            } finally {
                try {
                    tx.close()
                } catch (_: Throwable) {
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "setSurfaceSkipScreenshot(skip=$skip) failed: ${t.message}")
            false
        } finally {
            try {
                sc?.release()
            } catch (_: Throwable) {
            }
        }
    }

    override fun destroy() {
        if (!shuttingDown.compareAndSet(false, true)) {
            return
        }
        if (nativeLoaded.get()) {
            try {
                nativeCancelRecording()
            } catch (_: Throwable) {
            }
        }
        shutdownEngine()
        if (nativeLoaded.get()) {
            try {
                nativeDestroyEngine()
            } catch (_: Throwable) {
            }
        }
        remoteCallbacks.kill()
        watchdogExecutor.shutdownNow()
        rpcFallbackExecutor.shutdownNow()
        touchFeedbackExecutor.shutdownNow()
        System.exit(0)
    }

    private fun pushTargetsToNative(
        list: List<ClickTargetParceled>,
        running: Boolean,
        displayW: Int,
        displayH: Int,
        rotation: Int,
        jitterRadiusPx: Float,
        executionMode: Int,
        presetLoopCount: Int,
        forceReset: Boolean
    ) {
        val n = list.size
        val ids = IntArray(n)
        val xs = FloatArray(n)
        val ys = FloatArray(n)
        val intervals = LongArray(n)
        val presses = LongArray(n)
        val jitters = BooleanArray(n)
        val enabled = BooleanArray(n)
        val actionTypes = IntArray(n)
        val endXs = FloatArray(n)
        val endYs = FloatArray(n)
        val swipeDurs = LongArray(n)
        val repeatCounts = IntArray(n)
        val stageIndices = IntArray(n)
        val stageDurs = LongArray(n)
        val stageGaps = LongArray(n)
        val stageReps = IntArray(n)
        val holdInIds = IntArray(n)
        val holdOutIds = IntArray(n)
        for (i in 0 until n) {
            val t = list[i]
            ids[i] = t.id
            xs[i] = t.x
            ys[i] = t.y
            intervals[i] = t.intervalMs
            presses[i] = t.pressDurationMs
            jitters[i] = t.microJitter
            enabled[i] = t.enabled
            actionTypes[i] = t.actionType
            endXs[i] = t.endX
            endYs[i] = t.endY
            swipeDurs[i] = t.swipeDurationMs
            repeatCounts[i] = t.repeatCount.coerceIn(0, 9999)
            stageIndices[i] = t.stageIndex.coerceAtLeast(0)
            stageDurs[i] = t.stageDurationMs.coerceAtLeast(0L)
            stageGaps[i] = t.stageGapMs.coerceIn(0L, 60_000L)
            stageReps[i] = t.stageRepeatCount.coerceIn(0, 9999)
            holdInIds[i] = t.holdInId.coerceAtLeast(0)
            holdOutIds[i] = t.holdOutId.coerceAtLeast(0)
        }
        nativeSetTargetsAndRunning(
            ids,
            xs,
            ys,
            intervals,
            presses,
            jitters,
            enabled,
            actionTypes,
            endXs,
            endYs,
            swipeDurs,
            repeatCounts,
            stageIndices,
            stageDurs,
            stageGaps,
            stageReps,
            holdInIds,
            holdOutIds,
            running,
            displayW,
            displayH,
            rotation,
            jitterRadiusPx.coerceIn(0f, 16f),
            executionMode,
            presetLoopCount.coerceIn(0, 9999),
            forceReset
        )
    }

    private class FallbackTargetState(
        var config: ClickTargetParceled,
        var pressed: Boolean = false,
        var holdLockedDown: Boolean = false,
        var swipeFinalReached: Boolean = false,
        var pointerId: Int = -1,
        var nextDeadlineNs: Long = 0L,
        var swipeStartNs: Long = 0L,
        var swipeEndNs: Long = 0L,
        var startX: Float = 0f,
        var startY: Float = 0f,
        var endX: Float = 0f,
        var endY: Float = 0f,
        var completedCycles: Int = 0,
        var finishedRounds: Boolean = false
    )

    private class FallbackStageState(
        val stageIndex: Int,
        val durationMs: Long,
        val gapMs: Long,
        val repeatCount: Int,
        val targets: MutableList<FallbackTargetState> = mutableListOf(),
        var completedRepeats: Int = 0,
        var startDelayUntilNs: Long = 0L,
        var stageDeadlineNs: Long = 0L,
        var inGap: Boolean = false,
        var gapDeadlineNs: Long = 0L
    )

    private class ActivePointer(
        var targetId: Int,
        val pointerId: Int,
        var x: Float,
        var y: Float
    )

    private fun startOrWakeFallbackThread() {
        synchronized(fallbackLock) {
            if (fallbackRunning.get() && fallbackThread?.isAlive == true) {
                return
            }
            fallbackRunning.set(true)
            val thread = Thread({ runFallbackLoop() }, "ShizukuFallbackInjector")
            thread.priority = Thread.MAX_PRIORITY
            fallbackThread = thread
            thread.start()
        }
    }

    private fun stopFallbackThread() {
        fallbackRunning.set(false)
        val t: Thread?
        synchronized(fallbackLock) {
            t = fallbackThread
            fallbackThread = null
        }
        if (t != null && t !== Thread.currentThread()) {
            LockSupport.unpark(t)
            try {
                t.join(350)
            } catch (_: InterruptedException) {
            }
        }
    }

    private fun sampleGaussianOffset(radius: Float): Float {
        if (radius <= 0f) return 0f
        return (javaRng.nextGaussian().toFloat() * radius * 0.45f).coerceIn(-radius, radius)
    }

    private fun sampleGaussianMs(baseMs: Long, microJitter: Boolean, minMs: Long, maxMs: Long): Long {
        val base = baseMs.coerceIn(minMs, maxMs)
        if (!microJitter) return base
        val factor = (1.0 + javaRng.nextGaussian() * 0.04).coerceIn(0.90, 1.10)
        return (base.toDouble() * factor).roundToLong().coerceIn(minMs, maxMs)
    }

    private fun runFallbackLoop() {
        val runtimeMap = LinkedHashMap<Int, FallbackTargetState>()
        val stagesList = ArrayList<FallbackStageState>()
        val activePointers = ArrayList<ActivePointer>(MAX_SLOTS)
        val fbIds = IntArray(MAX_SLOTS)
        val fbXs = FloatArray(MAX_SLOTS)
        val fbYs = FloatArray(MAX_SLOTS)
        val fbPressures = FloatArray(MAX_SLOTS)
        val fbSizes = FloatArray(MAX_SLOTS)
        var downTimeMs = 0L
        var activeStageIdx = 0
        var seqCompletedLoops = 0
        var lastConfigVersion = -1L
        var lastExecMode = -1
        var completedNaturally = false

        fun emitActiveFrame(action: Int, eventTimeMs: Long) {
            val cnt = activePointers.size.coerceAtMost(MAX_SLOTS)
            if (cnt <= 0) return
            for (i in 0 until cnt) {
                val p = activePointers[i]
                fbIds[i] = p.pointerId
                fbXs[i] = p.x
                fbYs[i] = p.y
                fbPressures[i] = 0.16f
                fbSizes[i] = 0.16f
            }
            injectMotionFrameZeroGc(downTimeMs, eventTimeMs, action, cnt, fbIds, fbXs, fbYs, fbPressures, fbSizes)
        }

        fun allocPointerId(): Int {
            for (pid in 0 until 10) {
                if (activePointers.none { it.pointerId == pid }) {
                    return pid
                }
            }
            return -1
        }

        fun liftPointer(targetId: Int) {
            val idx = activePointers.indexOfFirst { it.targetId == targetId }
            if (idx < 0) return
            val nowMs = SystemClock.uptimeMillis()
            val action = if (activePointers.size == 1) {
                MotionEvent.ACTION_UP
            } else {
                MotionEvent.ACTION_POINTER_UP or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            }
            emitActiveFrame(action, nowMs)
            activePointers.removeAt(idx)
        }

        fun pressPointer(targetId: Int, x: Float, y: Float): Int {
            val pid = allocPointerId()
            if (pid < 0) return -1
            val nowMs = SystemClock.uptimeMillis()
            if (activePointers.isEmpty()) {
                downTimeMs = nowMs
            }
            activePointers.add(ActivePointer(targetId, pid, x, y))
            val idx = activePointers.size - 1
            val action = if (activePointers.size == 1) {
                MotionEvent.ACTION_DOWN
            } else {
                MotionEvent.ACTION_POINTER_DOWN or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            }
            emitActiveFrame(action, nowMs)
            return pid
        }

        fun movePointer(targetId: Int, x: Float, y: Float) {
            val ptr = activePointers.firstOrNull { it.targetId == targetId } ?: return
            ptr.x = x
            ptr.y = y
            emitActiveFrame(MotionEvent.ACTION_MOVE, SystemClock.uptimeMillis())
        }

        try {
            while (fallbackRunning.get() && clickingActive.get()) {
                val snapshot: List<ClickTargetParceled>
                val dispW: Int
                val dispH: Int
                val execMode: Int
                val loopCount: Int
                val jitterRad: Float
                val configVersion: Long
                synchronized(fallbackLock) {
                    snapshot = fallbackTargets
                    dispW = fallbackDisplayW
                    dispH = fallbackDisplayH
                    execMode = fallbackExecutionMode
                    loopCount = fallbackPresetLoopCount
                    jitterRad = fallbackJitterRadiusPx
                    configVersion = fallbackConfigVersion
                }

                val nowNs = System.nanoTime()
                val isSeq = execMode == 1
                val configChanged = (lastConfigVersion != configVersion) || (lastExecMode != execMode)

                if (isSeq) {
                    if (configChanged) {
                        lastConfigVersion = configVersion
                        lastExecMode = execMode
                        runtimeMap.clear()
                        while (activePointers.isNotEmpty()) {
                            liftPointer(activePointers.last().targetId)
                        }
                        stagesList.clear()
                        activeStageIdx = 0
                        seqCompletedLoops = 0
                        for (t in snapshot) {
                            if (!t.enabled) continue
                            if (stagesList.isEmpty() || stagesList.last().stageIndex != t.stageIndex) {
                                stagesList += FallbackStageState(
                                    stageIndex = t.stageIndex,
                                    durationMs = t.stageDurationMs.coerceAtLeast(0L),
                                    gapMs = t.stageGapMs.coerceIn(0L, 60_000L),
                                    repeatCount = t.stageRepeatCount.coerceIn(0, 9999),
                                    startDelayUntilNs = nowNs
                                )
                            }
                            stagesList.last().targets += FallbackTargetState(
                                config = t,
                                nextDeadlineNs = nowNs
                            )
                        }
                    }
                } else {
                    if (lastExecMode == 1) {
                        stagesList.clear()
                        activeStageIdx = 0
                        while (activePointers.isNotEmpty()) {
                            liftPointer(activePointers.last().targetId)
                        }
                    }
                    lastConfigVersion = configVersion
                    lastExecMode = execMode

                    val enabledIds = HashSet<Int>(snapshot.size)
                    for (t in snapshot) {
                        if (!t.enabled) continue
                        enabledIds.add(t.id)
                        val existing = runtimeMap[t.id]
                        if (existing == null) {
                            runtimeMap[t.id] = FallbackTargetState(
                                config = t,
                                nextDeadlineNs = nowNs + runtimeMap.size * 500_000L
                            )
                        } else {
                            existing.config = t
                            if (t.repeatCount == 0 && existing.finishedRounds) {
                                existing.finishedRounds = false
                                existing.completedCycles = 0
                                if (!existing.pressed) existing.nextDeadlineNs = nowNs
                            } else if (t.repeatCount > 0 && existing.completedCycles < t.repeatCount && existing.finishedRounds) {
                                existing.finishedRounds = false
                                if (!existing.pressed) existing.nextDeadlineNs = nowNs
                            }
                        }
                    }

                    val iter = runtimeMap.entries.iterator()
                    while (iter.hasNext()) {
                        val entry = iter.next()
                        if (!enabledIds.contains(entry.key)) {
                            if (entry.value.pressed) {
                                liftPointer(entry.key)
                            }
                            iter.remove()
                        }
                    }
                }

                var earliestNs = Long.MAX_VALUE
                fun stepState(st: FallbackTargetState): Boolean {
                    if (st.holdLockedDown || st.finishedRounds) return false
                    if (st.nextDeadlineNs > nowNs) return false

                    val maxX = (dispW - 1).coerceAtLeast(1).toFloat()
                    val maxY = (dispH - 1).coerceAtLeast(1).toFloat()
                    val act = st.config.actionType
                    val useTapJitter = (act == ACTION_TAP) && st.config.microJitter

                    if (!st.pressed) {
                        val carriedPtr = if (st.config.holdInId > 0) {
                            val keyId = -30_000 - st.config.holdInId
                            activePointers.firstOrNull { it.targetId == keyId }
                        } else null
                        val pid = if (carriedPtr != null) {
                            carriedPtr.targetId = st.config.id
                            st.startX = carriedPtr.x
                            st.startY = carriedPtr.y
                            if (act == ACTION_SWIPE) {
                                st.endX = st.config.endX.coerceIn(0f, maxX)
                                st.endY = st.config.endY.coerceIn(0f, maxY)
                            }
                            carriedPtr.pointerId
                        } else {
                            val sx = (st.config.x + if (useTapJitter) sampleGaussianOffset(jitterRad) else 0f).coerceIn(0f, maxX)
                            val sy = (st.config.y + if (useTapJitter) sampleGaussianOffset(jitterRad) else 0f).coerceIn(0f, maxY)
                            st.startX = sx
                            st.startY = sy
                            if (act == ACTION_SWIPE) {
                                st.endX = st.config.endX.coerceIn(0f, maxX)
                                st.endY = st.config.endY.coerceIn(0f, maxY)
                            }
                            pressPointer(st.config.id, sx, sy)
                        }
                        if (pid >= 0) {
                            st.pressed = true
                            st.pointerId = pid
                            st.swipeFinalReached = false
                            when {
                                act == ACTION_SWIPE -> {
                                    val durMs = sampleGaussianMs(st.config.swipeDurationMs, false, 8L, 15_000L)
                                    st.swipeStartNs = nowNs
                                    st.swipeEndNs = nowNs + durMs * 1_000_000L
                                    st.nextDeadlineNs = minOf(st.swipeEndNs, nowNs + 4_000_000L)
                                }
                                act == ACTION_HOLD && st.config.repeatCount == 0 -> {
                                    st.holdLockedDown = true
                                    st.nextDeadlineNs = Long.MAX_VALUE
                                }
                                else -> {
                                    val pressMs = sampleGaussianMs(
                                        st.config.pressDurationMs,
                                        useTapJitter && st.config.pressDurationMs >= 2L,
                                        0L,
                                        if (act == ACTION_HOLD) 30_000L else 5_000L
                                    )
                                    val pressNs = if (pressMs > 0L) pressMs * 1_000_000L else 500_000L
                                    st.nextDeadlineNs = nowNs + pressNs
                                }
                            }
                        } else {
                            st.nextDeadlineNs = nowNs + 5_000_000L
                        }
                        return false
                    }

                    if (act == ACTION_SWIPE && !st.swipeFinalReached) {
                        if (nowNs < st.swipeEndNs) {
                            val total = (st.swipeEndNs - st.swipeStartNs).coerceAtLeast(1L).toDouble()
                            val t = ((nowNs - st.swipeStartNs).toDouble() / total).coerceIn(0.0, 1.0).toFloat()
                            movePointer(
                                st.config.id,
                                st.startX + (st.endX - st.startX) * t,
                                st.startY + (st.endY - st.startY) * t
                            )
                            st.nextDeadlineNs = minOf(st.swipeEndNs, nowNs + 4_000_000L)
                            return false
                        } else {
                            movePointer(st.config.id, st.endX, st.endY)
                            st.swipeFinalReached = true
                            val curStage = if (isSeq && stagesList.isNotEmpty()) stagesList[activeStageIdx] else null
                            val advancingStage = curStage != null &&
                                st.config.holdOutId > 0 &&
                                curStage.repeatCount >= 1 &&
                                (curStage.completedRepeats + 1) >= curStage.repeatCount
                            if (advancingStage && curStage!!.durationMs > 0L) {
                                st.holdLockedDown = true
                                st.nextDeadlineNs = Long.MAX_VALUE
                                return false
                            }
                            if (advancingStage && curStage!!.durationMs == 0L && curStage.targets.size == 1) {
                                val ptr = activePointers.firstOrNull { it.targetId == st.config.id }
                                if (ptr != null) {
                                    ptr.targetId = -30_000 - st.config.holdOutId
                                } else {
                                    liftPointer(st.config.id)
                                }
                                st.pressed = false
                                st.swipeFinalReached = false
                                st.pointerId = -1
                                st.nextDeadlineNs = nowNs
                                return true
                            }
                            st.nextDeadlineNs = nowNs + 4_000_000L
                            return false
                        }
                    }

                    val curStage = if (isSeq && stagesList.isNotEmpty()) stagesList[activeStageIdx] else null
                    val handoffOut = curStage != null &&
                        st.config.holdOutId > 0 &&
                        curStage.durationMs == 0L &&
                        curStage.targets.size == 1 &&
                        curStage.repeatCount >= 1 &&
                        (curStage.completedRepeats + 1) >= curStage.repeatCount
                    if (handoffOut) {
                        val ptr = activePointers.firstOrNull { it.targetId == st.config.id }
                        if (ptr != null) {
                            ptr.targetId = -30_000 - st.config.holdOutId
                        } else {
                            liftPointer(st.config.id)
                        }
                    } else {
                        liftPointer(st.config.id)
                    }
                    st.pressed = false
                    st.swipeFinalReached = false
                    st.pointerId = -1
                    val intervalMs = if (handoffOut) {
                        0L
                    } else {
                        sampleGaussianMs(
                            st.config.intervalMs,
                            useTapJitter && st.config.intervalMs >= 2L,
                            0L,
                            60_000L
                        )
                    }
                    val intervalNs = if (!handoffOut && intervalMs <= 0L && st.config.pressDurationMs <= 0L) {
                        500_000L
                    } else {
                        intervalMs * 1_000_000L
                    }
                    st.nextDeadlineNs = nowNs + intervalNs
                    return true
                }

                fun resetStageTargets(stage: FallbackStageState, readyAtNs: Long, preserveHeld: Boolean = false) {
                    stage.stageDeadlineNs = 0L
                    stage.startDelayUntilNs = readyAtNs
                    stage.inGap = false
                    stage.targets.forEachIndexed { i, vt ->
                        if (preserveHeld && vt.pressed && vt.holdLockedDown && vt.pointerId >= 0) {
                            vt.completedCycles = 0
                            vt.finishedRounds = false
                            return@forEachIndexed
                        }
                        vt.pressed = false
                        vt.holdLockedDown = false
                        vt.swipeFinalReached = false
                        vt.pointerId = -1
                        vt.completedCycles = 0
                        vt.finishedRounds = false
                        vt.nextDeadlineNs = if (vt.config.holdInId > 0) readyAtNs else (readyAtNs + i * 500_000L)
                    }
                }

                if (isSeq && stagesList.isNotEmpty()) {
                    for (pass in 0 until 2) {
                        if (activeStageIdx >= stagesList.size) activeStageIdx = 0
                        val stage = stagesList[activeStageIdx]
                        if (stage.targets.isEmpty()) break

                        if (stage.inGap) {
                            if (nowNs < stage.gapDeadlineNs) {
                                earliestNs = minOf(earliestNs, stage.gapDeadlineNs)
                                break
                            }
                            stage.inGap = false
                            val nextStageIdx = (activeStageIdx + 1) % stagesList.size
                            if (nextStageIdx == 0) {
                                seqCompletedLoops++
                                if (loopCount >= 1 && seqCompletedLoops >= loopCount) {
                                    completedNaturally = true
                                    break
                                }
                            }
                            activeStageIdx = nextStageIdx
                            resetStageTargets(stagesList[activeStageIdx], nowNs, preserveHeld = false)
                            continue
                        }
                        if (stage.startDelayUntilNs > nowNs) {
                            earliestNs = minOf(earliestNs, stage.startDelayUntilNs)
                            break
                        }

                        if (stage.durationMs > 0L || stage.targets.size > 1) {
                            if (stage.stageDeadlineNs == 0L) {
                                resetStageTargets(stage, nowNs, preserveHeld = true)
                                stage.stageDeadlineNs = if (stage.repeatCount == 0) {
                                    Long.MAX_VALUE
                                } else {
                                    nowNs + stage.durationMs * 1_000_000L
                                }
                            }
                            if (nowNs >= stage.stageDeadlineNs) {
                                val advancing = (stage.completedRepeats + 1 >= stage.repeatCount)
                                val gapMs = sampleGaussianMs(stage.gapMs, false, 0L, 60_000L)
                                for (vt in stage.targets) {
                                    val isHoldInf = (vt.config.actionType == ACTION_HOLD && vt.config.repeatCount == 0)
                                    if (advancing && vt.pressed && vt.config.holdOutId > 0) {
                                        if (vt.config.actionType == ACTION_SWIPE && !vt.swipeFinalReached) {
                                            movePointer(vt.config.id, vt.endX, vt.endY)
                                        }
                                        val ptr = activePointers.firstOrNull { it.targetId == vt.config.id }
                                        if (ptr != null) {
                                            ptr.targetId = -30_000 - vt.config.holdOutId
                                        } else {
                                            liftPointer(vt.config.id)
                                        }
                                        vt.pressed = false
                                        vt.holdLockedDown = false
                                        vt.swipeFinalReached = false
                                        vt.pointerId = -1
                                    } else if (!advancing && gapMs <= 80L && vt.pressed && isHoldInf) {
                                        vt.completedCycles = 0
                                        vt.finishedRounds = false
                                    } else {
                                        if (vt.pressed) {
                                            liftPointer(vt.config.id)
                                        }
                                        vt.pressed = false
                                        vt.holdLockedDown = false
                                        vt.swipeFinalReached = false
                                        vt.pointerId = -1
                                    }
                                }
                                stage.stageDeadlineNs = 0L
                                stage.completedRepeats++
                                if (!advancing) {
                                    resetStageTargets(stage, nowNs + gapMs * 1_000_000L, preserveHeld = true)
                                    if (gapMs == 0L) {
                                        continue
                                    }
                                    earliestNs = minOf(earliestNs, stage.startDelayUntilNs)
                                } else {
                                    stage.completedRepeats = 0
                                    val nextStageIdx = (activeStageIdx + 1) % stagesList.size
                                    if (nextStageIdx == 0 && loopCount >= 1 && (seqCompletedLoops + 1) >= loopCount) {
                                        seqCompletedLoops++
                                        completedNaturally = true
                                        break
                                    }
                                    if (gapMs == 0L) {
                                        activeStageIdx = nextStageIdx
                                        resetStageTargets(stagesList[activeStageIdx], nowNs, preserveHeld = false)
                                        if (stagesList.size > 1) {
                                            continue
                                        }
                                    } else {
                                        stage.inGap = true
                                        stage.gapDeadlineNs = nowNs + gapMs * 1_000_000L
                                        earliestNs = minOf(earliestNs, stage.gapDeadlineNs)
                                    }
                                }
                                break
                            }

                            if (stage.stageDeadlineNs != Long.MAX_VALUE) {
                                earliestNs = minOf(earliestNs, stage.stageDeadlineNs)
                            }
                            for (vt in stage.targets) {
                                if (!vt.config.enabled || vt.finishedRounds) continue
                                val completed = stepState(vt)
                                if (completed && vt.config.repeatCount >= 1) {
                                    vt.completedCycles++
                                    if (vt.completedCycles >= vt.config.repeatCount) {
                                        vt.finishedRounds = true
                                        vt.nextDeadlineNs = Long.MAX_VALUE
                                    }
                                }
                                if (!vt.holdLockedDown && !vt.finishedRounds) {
                                    earliestNs = minOf(earliestNs, vt.nextDeadlineNs)
                                }
                            }
                            break
                        } else {
                            val vt = stage.targets[0]
                            val completed = stepState(vt)
                            if (completed && stage.repeatCount >= 1) {
                                stage.completedRepeats++
                                val isTapStage = vt.config.actionType == ACTION_TAP
                                if (stage.completedRepeats < stage.repeatCount) {
                                    val waitMs = sampleGaussianMs(vt.config.intervalMs, isTapStage && vt.config.microJitter, 5L, 60_000L)
                                    vt.nextDeadlineNs = nowNs + waitMs * 1_000_000L
                                } else {
                                    stage.completedRepeats = 0
                                    val nextStageIdx = (activeStageIdx + 1) % stagesList.size
                                    if (nextStageIdx == 0) {
                                        seqCompletedLoops++
                                        if (loopCount >= 1 && seqCompletedLoops >= loopCount) {
                                            completedNaturally = true
                                            break
                                        }
                                    }
                                    val waitMs = sampleGaussianMs(stage.gapMs, isTapStage && vt.config.microJitter && stage.gapMs >= 5L, 0L, 60_000L)
                                    activeStageIdx = nextStageIdx
                                    resetStageTargets(stagesList[activeStageIdx], nowNs + waitMs * 1_000_000L, preserveHeld = false)
                                    if (waitMs == 0L && stagesList.size > 1) {
                                        continue
                                    }
                                }
                            }
                            val nextStage = stagesList[activeStageIdx]
                            if (nextStage.startDelayUntilNs > nowNs) {
                                earliestNs = minOf(earliestNs, nextStage.startDelayUntilNs)
                            } else if (nextStage.targets.isNotEmpty() && !nextStage.targets[0].holdLockedDown) {
                                earliestNs = minOf(earliestNs, nextStage.targets[0].nextDeadlineNs)
                            }
                            break
                        }
                    }
                    if (completedNaturally) {
                        break
                    }
                } else if (!isSeq && runtimeMap.isNotEmpty()) {
                    var allFinite = true
                    var allDone = true
                    for (st in runtimeMap.values) {
                        if (st.config.repeatCount <= 0) allFinite = false
                        val completed = stepState(st)
                        if (completed && st.config.repeatCount >= 1) {
                            st.completedCycles++
                            if (st.completedCycles >= st.config.repeatCount) {
                                st.finishedRounds = true
                                st.nextDeadlineNs = Long.MAX_VALUE
                            }
                        }
                        if (st.config.repeatCount >= 1 && !st.finishedRounds) {
                            allDone = false
                        }
                        if (!st.holdLockedDown && !st.finishedRounds) {
                            earliestNs = minOf(earliestNs, st.nextDeadlineNs)
                        }
                    }
                    if (allFinite && allDone) {
                        completedNaturally = true
                        break
                    }
                }

                val sleepNs = if (earliestNs == Long.MAX_VALUE) {
                    20_000_000L
                } else {
                    (earliestNs - System.nanoTime()).coerceIn(500_000L, 50_000_000L)
                }
                LockSupport.parkNanos(sleepNs)
            }
        } finally {
            while (activePointers.isNotEmpty()) {
                liftPointer(activePointers.last().targetId)
            }
            fallbackRunning.set(false)
            synchronized(fallbackLock) {
                if (fallbackThread === Thread.currentThread()) {
                    fallbackThread = null
                }
            }
            if (completedNaturally && clickingActive.compareAndSet(true, false)) {
                if (currentMode.get() == MODE_SHIZUKU_FALLBACK) {
                    statusDetail = "Ready (UID ${android.os.Process.myUid()} Fallback)"
                }
                notifyRemoteCallbacks { it.onClickingCompleted() }
            }
        }
    }

    private fun startFallbackRawMacroInternal(
        timesMs: LongArray,
        fingerIds: IntArray,
        eventKinds: IntArray,
        normXs: FloatArray,
        normYs: FloatArray,
        totalDurationMs: Long,
        loopCount: Int,
        displayWidth: Int,
        displayHeight: Int
    ): Int {
        if (!ensureFallbackInjectorReady()) {
            statusDetail = "Fallback InputManager injector unavailable."
            return -1003
        }
        stopFallbackThread()
        synchronized(fallbackLock) {
            fallbackDisplayW = displayWidth.coerceAtLeast(1)
            fallbackDisplayH = displayHeight.coerceAtLeast(1)
        }
        fallbackIsRawMacro.set(true)
        clickingActive.set(true)
        currentMode.set(MODE_SHIZUKU_FALLBACK)
        synchronized(fallbackLock) {
            fallbackRunning.set(true)
            val thread = Thread(
                {
                    runFallbackRawMacroLoop(
                        timesMs = timesMs.copyOf(),
                        fingerIds = fingerIds.copyOf(),
                        eventKinds = eventKinds.copyOf(),
                        normXs = normXs.copyOf(),
                        normYs = normYs.copyOf(),
                        totalDurationMs = totalDurationMs,
                        loopCount = loopCount
                    )
                },
                "ShizukuFallbackRawMacro"
            )
            thread.priority = Thread.MAX_PRIORITY
            fallbackThread = thread
            thread.start()
        }
        statusDetail = "Running Raw Macro (Shizuku UID ${android.os.Process.myUid()} Fallback)"
        return MODE_SHIZUKU_FALLBACK
    }

    private fun runFallbackRawMacroLoop(
        timesMs: LongArray,
        fingerIds: IntArray,
        eventKinds: IntArray,
        normXs: FloatArray,
        normYs: FloatArray,
        totalDurationMs: Long,
        loopCount: Int
    ) {
        val activePointers = ArrayList<ActivePointer>(MAX_SLOTS)
        val fbIds = IntArray(MAX_SLOTS)
        val fbXs = FloatArray(MAX_SLOTS)
        val fbYs = FloatArray(MAX_SLOTS)
        val fbPressures = FloatArray(MAX_SLOTS)
        val fbSizes = FloatArray(MAX_SLOTS)
        var downTimeMs = 0L
        var completedLoops = 0
        var completedNaturally = false

        fun emitActiveFrame(action: Int, eventTimeMs: Long) {
            val cnt = activePointers.size.coerceAtMost(MAX_SLOTS)
            if (cnt <= 0) return
            for (i in 0 until cnt) {
                val p = activePointers[i]
                fbIds[i] = p.pointerId
                fbXs[i] = p.x
                fbYs[i] = p.y
                fbPressures[i] = 0.16f
                fbSizes[i] = 0.16f
            }
            injectMotionFrameZeroGc(downTimeMs, eventTimeMs, action, cnt, fbIds, fbXs, fbYs, fbPressures, fbSizes)
        }

        fun allocPointerId(): Int {
            for (pid in 0 until 10) {
                if (activePointers.none { it.pointerId == pid }) {
                    return pid
                }
            }
            return -1
        }

        fun liftPointer(fingerId: Int) {
            val idx = activePointers.indexOfFirst { it.targetId == fingerId }
            if (idx < 0) return
            val nowMs = SystemClock.uptimeMillis()
            val action = if (activePointers.size == 1) {
                MotionEvent.ACTION_UP
            } else {
                MotionEvent.ACTION_POINTER_UP or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            }
            emitActiveFrame(action, nowMs)
            activePointers.removeAt(idx)
        }

        fun pressPointer(fingerId: Int, x: Float, y: Float) {
            val existing = activePointers.firstOrNull { it.targetId == fingerId }
            if (existing != null) {
                existing.x = x
                existing.y = y
                emitActiveFrame(MotionEvent.ACTION_MOVE, SystemClock.uptimeMillis())
                return
            }
            val pid = allocPointerId()
            if (pid < 0) return
            val nowMs = SystemClock.uptimeMillis()
            if (activePointers.isEmpty()) {
                downTimeMs = nowMs
            }
            activePointers.add(ActivePointer(fingerId, pid, x, y))
            val idx = activePointers.size - 1
            val action = if (activePointers.size == 1) {
                MotionEvent.ACTION_DOWN
            } else {
                MotionEvent.ACTION_POINTER_DOWN or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            }
            emitActiveFrame(action, nowMs)
        }

        fun movePointer(fingerId: Int, x: Float, y: Float) {
            val ptr = activePointers.firstOrNull { it.targetId == fingerId } ?: return
            ptr.x = x
            ptr.y = y
            emitActiveFrame(MotionEvent.ACTION_MOVE, SystemClock.uptimeMillis())
        }

        fun waitUntilNs(targetNs: Long): Boolean {
            while (fallbackRunning.get() && clickingActive.get()) {
                val remain = targetNs - System.nanoTime()
                if (remain <= 0L) return true
                LockSupport.parkNanos(remain.coerceAtMost(20_000_000L))
            }
            return false
        }

        try {
            val totalCount = timesMs.size
            while (fallbackRunning.get() && clickingActive.get()) {
                val loopStartNs = System.nanoTime()
                for (i in 0 until totalCount) {
                    val dueNs = loopStartNs + timesMs[i] * 1_000_000L
                    if (!waitUntilNs(dueNs)) break

                    val dispW: Int
                    val dispH: Int
                    synchronized(fallbackLock) {
                        dispW = fallbackDisplayW
                        dispH = fallbackDisplayH
                    }
                    val maxX = (dispW - 1).coerceAtLeast(1).toFloat()
                    val maxY = (dispH - 1).coerceAtLeast(1).toFloat()
                    val px = (normXs[i].coerceIn(0f, 1f) * maxX)
                    val py = (normYs[i].coerceIn(0f, 1f) * maxY)
                    val fid = fingerIds[i]

                    when (eventKinds[i]) {
                        0 -> pressPointer(fid, px, py)
                        1 -> movePointer(fid, px, py)
                        2 -> liftPointer(fid)
                    }
                }
                if (!fallbackRunning.get() || !clickingActive.get()) break

                val loopEndNs = loopStartNs + totalDurationMs * 1_000_000L
                if (!waitUntilNs(loopEndNs)) break

                while (activePointers.isNotEmpty()) {
                    liftPointer(activePointers.last().targetId)
                }

                completedLoops++
                if (loopCount >= 1 && completedLoops >= loopCount) {
                    completedNaturally = true
                    break
                }

                if (!waitUntilNs(System.nanoTime() + 120_000_000L)) break
            }
        } finally {
            while (activePointers.isNotEmpty()) {
                liftPointer(activePointers.last().targetId)
            }
            fallbackRunning.set(false)
            fallbackIsRawMacro.set(false)
            synchronized(fallbackLock) {
                if (fallbackThread === Thread.currentThread()) {
                    fallbackThread = null
                }
            }
            if (completedNaturally && clickingActive.compareAndSet(true, false)) {
                if (currentMode.get() == MODE_SHIZUKU_FALLBACK) {
                    statusDetail = "Ready (UID ${android.os.Process.myUid()} Fallback)"
                }
                notifyRemoteCallbacks { it.onClickingCompleted() }
            }
        }
    }

    private fun injectMotionFrameZeroGc(
        downTimeMs: Long,
        eventTimeMs: Long,
        action: Int,
        pointerCount: Int,
        ids: IntArray,
        xs: FloatArray,
        ys: FloatArray,
        pressures: FloatArray,
        sizes: FloatArray
    ) {
        val im = cachedInputManagerObj ?: return
        val method = cachedInjectMethod ?: return
        val count = pointerCount.coerceIn(1, MAX_SLOTS)

        synchronized(injectFrameLock) {
            for (i in 0 until count) {
                preallocProps[i].id = ids[i]
                preallocProps[i].toolType = MotionEvent.TOOL_TYPE_FINGER
                preallocCoords[i].x = xs[i]
                preallocCoords[i].y = ys[i]
                preallocCoords[i].pressure = pressures[i]
                preallocCoords[i].size = sizes[i]
            }

            val event = MotionEvent.obtain(
                downTimeMs,
                eventTimeMs,
                action,
                count,
                preallocProps,
                preallocCoords,
                0,
                0,
                1.0f,
                1.0f,
                VIRTUAL_INJECT_DEVICE_ID,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0
            )
            try {
                val ok = method.invoke(im, event, INJECT_INPUT_EVENT_MODE_ASYNC)
                if (ok == false) {
                    val nowNs = System.nanoTime()
                    val prevNs = lastInjectFailureLogNs.get()
                    if (nowNs - prevNs > 2_000_000_000L && lastInjectFailureLogNs.compareAndSet(prevNs, nowNs)) {
                        Log.w(TAG, "injectInputEvent returned false (action=$action, count=$count)")
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "injectInputEvent failed: ${t.message}")
            } finally {
                event.recycle()
            }
        }
    }

    companion object {
        private const val TAG = "TouchMuxUserService"
        private const val MAX_SLOTS = 16
        private const val INJECT_INPUT_EVENT_MODE_ASYNC = 0
        private const val VIRTUAL_INJECT_DEVICE_ID = -1
        private const val NATIVE_STATE_RUNNING_GRABBED = 2
        private const val HYBRID_MOVE_FEEDBACK_MIN_INTERVAL_NS = 8_000_000L
        private const val DEFAULT_LAYER_SKIP_SCREENSHOT_FLAG = 0x00000040
        const val KEY_SURFACE_CONTROL = "sc"
        private val EMPTY_INT_ARRAY = IntArray(0)
        private val EMPTY_FLOAT_ARRAY = FloatArray(0)

        private const val ACTION_TAP = 0
        private const val ACTION_SWIPE = 1
        private const val ACTION_HOLD = 2

        const val BACKEND_AUTO = 0
        const val BACKEND_UINPUT = 1
        const val BACKEND_UHID = 2
        const val BACKEND_HYBRID = 3
        const val BACKEND_FALLBACK = 4

        const val MODE_IDLE = 0
        const val MODE_NATIVE_UINPUT = 1
        const val MODE_NATIVE_UHID = 2
        const val MODE_HYBRID_EVDEV_INJECT = 3
        const val MODE_SHIZUKU_FALLBACK = 4

        const val TARGET_EVENT_TAP = 1
        const val TARGET_EVENT_HOLD_START = 2
        const val TARGET_EVENT_HOLD_END = 3
        const val TARGET_EVENT_NATIVE_TAP_STARTED = 4
        const val TARGET_EVENT_NATIVE_TAP_STOPPED = 5
        const val TARGET_EVENT_NATIVE_HOLD_STARTED = 6
        const val TARGET_EVENT_NATIVE_HOLD_STOPPED = 7

        fun isNativeMode(mode: Int): Boolean =
            mode == MODE_NATIVE_UINPUT || mode == MODE_NATIVE_UHID || mode == MODE_HYBRID_EVDEV_INJECT

        fun backendLabel(mode: Int): String = when (mode) {
            MODE_NATIVE_UINPUT -> "Tier 1 UInput 合流"
            MODE_NATIVE_UHID -> "Tier 2 UHID Digitizer"
            MODE_HYBRID_EVDEV_INJECT -> "Tier 3 Hybrid 零GC合流"
            MODE_SHIZUKU_FALLBACK -> "Tier 4 降级注入"
            else -> "空闲未激活"
        }
    }
}
