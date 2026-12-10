package com.zerointerrupt.clicker.ui.components

import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp as dpLerp
import androidx.compose.ui.util.lerp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private val EmphasizedDecelerate = CubicBezierEasing(0.05f, 0.70f, 0.10f, 1.0f)
private val ContainerReturnEasing = CubicBezierEasing(0.28f, 0.0f, 0.10f, 1.0f)

enum class PopupPresentation {
    DIALOG,
    BOTTOM_SHEET
}

@Stable
class PopupOverlayEntry(
    val id: Int,
    initialVisible: Boolean,
    initialOriginRect: Rect?,
    initialPresentation: PopupPresentation,
    initialCornerRadius: Dp,
    initialContent: @Composable (requestDismiss: () -> Unit) -> Unit,
    initialOnDismissed: () -> Unit
) {
    var visible by mutableStateOf(initialVisible)
    var originRect by mutableStateOf(initialOriginRect)
    var presentation by mutableStateOf(initialPresentation)
    var cornerRadius by mutableStateOf(initialCornerRadius)
    var content by mutableStateOf(initialContent)
    var onDismissed by mutableStateOf(initialOnDismissed)
}

@Stable
class PopupHostState {
    private var nextId = 1
    internal val entries = mutableStateListOf<PopupOverlayEntry>()
    var lastTouchRect by mutableStateOf<Rect?>(null)

    fun createEntry(
        visible: Boolean,
        originRect: Rect?,
        presentation: PopupPresentation,
        cornerRadius: Dp,
        content: @Composable (requestDismiss: () -> Unit) -> Unit,
        onDismissed: () -> Unit
    ): PopupOverlayEntry {
        val entry = PopupOverlayEntry(
            id = nextId++,
            initialVisible = visible,
            initialOriginRect = originRect,
            initialPresentation = presentation,
            initialCornerRadius = cornerRadius,
            initialContent = content,
            initialOnDismissed = onDismissed
        )
        entries.add(entry)
        return entry
    }

    fun removeEntry(entry: PopupOverlayEntry) {
        entries.remove(entry)
    }
}

val LocalPopupHost = compositionLocalOf<PopupHostState> {
    error("LocalPopupHost must be provided via PopupOverlayContainer")
}

val LocalPopupDismiss = compositionLocalOf<(() -> Unit)?> { null }

/**
 * Wraps the entire app root so every in-app popup renders edge-to-edge above Scaffold & NavigationBar,
 * receives native Android PredictiveBackHandler events directly from the Activity, and morphs via
 * true clip-bounds Material Container Transform from/to the exact screen Rect of the triggering widget.
 */
@Composable
fun PopupOverlayContainer(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val hostState = remember { PopupHostState() }
    val density = LocalDensity.current

    CompositionLocalProvider(LocalPopupHost provides hostState) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .pointerInput(hostState) {
                    val halfBoxPx = with(density) { 28.dp.toPx() }
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val down = event.changes.firstOrNull { it.pressed && !it.previousPressed }
                            if (down != null && hostState.entries.none { it.visible }) {
                                val p = down.position
                                hostState.lastTouchRect = Rect(
                                    left = p.x - halfBoxPx,
                                    top = p.y - halfBoxPx,
                                    right = p.x + halfBoxPx,
                                    bottom = p.y + halfBoxPx
                                )
                            }
                        }
                    }
                }
        ) {
            content()

            hostState.entries.forEach { entry ->
                androidx.compose.runtime.key(entry.id) {
                    PredictiveOriginOverlayItem(
                        entry = entry,
                        fallbackTouchRect = hostState.lastTouchRect,
                        onFullyExited = { hostState.removeEntry(entry) }
                    )
                }
            }
        }
    }
}

fun Modifier.captureOriginRect(onCaptured: (Rect) -> Unit): Modifier =
    onGloballyPositioned { coords ->
        if (coords.isAttached) {
            onCaptured(coords.boundsInRoot())
        }
    }

/**
 * Material 3 Expressive popup dialog with native Predictive Back + true clip-bounds Container
 * Transform expansion from and collapse back to its origin anchor (matching Android 15/16 Gmail).
 */
@Composable
fun PredictiveOriginDialog(
    visible: Boolean,
    onDismissRequest: () -> Unit,
    originRect: Rect? = null,
    cornerRadius: Dp = 28.dp,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    confirmButton: (@Composable () -> Unit)? = null,
    dismissButton: (@Composable () -> Unit)? = null
) {
    PredictiveOriginCustomPopup(
        visible = visible,
        onDismissRequest = onDismissRequest,
        originRect = originRect,
        presentation = PopupPresentation.DIALOG,
        cornerRadius = cornerRadius
    ) { _ ->
        val cs = MaterialTheme.colorScheme
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (title != null) {
                CompositionLocalProvider(
                    LocalContentColor provides cs.onSurface,
                    LocalTextStyle provides MaterialTheme.typography.titleLarge
                ) {
                    title()
                }
            }
            if (text != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                ) {
                    CompositionLocalProvider(
                        LocalContentColor provides cs.onSurfaceVariant,
                        LocalTextStyle provides MaterialTheme.typography.bodyMedium
                    ) {
                        text()
                    }
                }
            }
            if (dismissButton != null || confirmButton != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    dismissButton?.invoke()
                    confirmButton?.invoke()
                }
            }
        }
    }
}

@Composable
fun PredictiveOriginCustomPopup(
    visible: Boolean,
    onDismissRequest: () -> Unit,
    originRect: Rect? = null,
    presentation: PopupPresentation = PopupPresentation.DIALOG,
    cornerRadius: Dp = 28.dp,
    content: @Composable (requestDismiss: () -> Unit) -> Unit
) {
    val host = LocalPopupHost.current
    val latestOnDismiss by rememberUpdatedState(onDismissRequest)
    val latestContent by rememberUpdatedState(content)
    var entry by remember { mutableStateOf<PopupOverlayEntry?>(null) }

    LaunchedEffect(visible, originRect, presentation, cornerRadius) {
        if (visible) {
            val existing = entry
            if (existing == null || existing !in host.entries) {
                entry = host.createEntry(
                    visible = true,
                    originRect = originRect ?: host.lastTouchRect,
                    presentation = presentation,
                    cornerRadius = cornerRadius,
                    content = { req -> latestContent(req) },
                    onDismissed = { latestOnDismiss() }
                )
            } else {
                existing.visible = true
                if (originRect != null) existing.originRect = originRect
                existing.presentation = presentation
                existing.cornerRadius = cornerRadius
                existing.content = { req -> latestContent(req) }
                existing.onDismissed = { latestOnDismiss() }
            }
        } else {
            entry?.visible = false
        }
    }

    val currentEntry = entry
    if (currentEntry != null && currentEntry in host.entries) {
        currentEntry.content = { req -> latestContent(req) }
        currentEntry.onDismissed = { latestOnDismiss() }
    }

    DisposableEffect(Unit) {
        onDispose {
            entry?.let { host.removeEntry(it) }
            entry = null
        }
    }
}

private fun lerpRect(start: Rect, end: Rect, fraction: Float): Rect = Rect(
    left = lerp(start.left, end.left, fraction),
    top = lerp(start.top, end.top, fraction),
    right = lerp(start.right, end.right, fraction),
    bottom = lerp(start.bottom, end.bottom, fraction)
)

@Composable
private fun PredictiveOriginOverlayItem(
    entry: PopupOverlayEntry,
    fallbackTouchRect: Rect?,
    onFullyExited: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val openProgress = remember { Animatable(0f) }
    val backProgress = remember { Animatable(0f) }
    var backSwipeEdge by remember { mutableIntStateOf(BackEventCompat.EDGE_LEFT) }
    var backTouchDeltaY by remember { mutableFloatStateOf(0f) }

    var isClosing by remember { mutableStateOf(false) }
    var closeStartRect by remember { mutableStateOf<Rect?>(null) }
    var closeStartScale by remember { mutableFloatStateOf(1f) }
    var closeStartTopCorner by remember { mutableStateOf(entry.cornerRadius) }
    var closeStartBottomCorner by remember { mutableStateOf(entry.cornerRadius) }
    var closeStartScrim by remember { mutableFloatStateOf(0.38f) }
    val collapseProgress = remember { Animatable(0f) }

    // Natural resting dimensions (captured on frame 0 and updated only at rest, never corrupted during morph!)
    var naturalRestWidthPx by remember { mutableIntStateOf(0) }
    var naturalRestHeightPx by remember { mutableIntStateOf(0) }
    var naturalMaxHeightPx by remember { mutableIntStateOf(0) }

    // Actual current on-screen rect/scale/corners so closing starts seamlessly from any mid-flight pose
    var latestLiveRect by remember { mutableStateOf<Rect?>(null) }
    var latestLiveScale by remember { mutableFloatStateOf(1f) }
    var latestLiveTopCorner by remember { mutableStateOf(entry.cornerRadius) }
    var latestLiveBottomCorner by remember { mutableStateOf(entry.cornerRadius) }
    var latestLiveScrim by remember { mutableFloatStateOf(0.38f) }

    val statusBarTopPx = WindowInsets.statusBars.getTop(density)
    val navBarBottomPx = WindowInsets.navigationBars.getBottom(density)
    val imeBottomPx = WindowInsets.ime.getBottom(density)

    fun triggerAnimatedClose(invokeDismissCallback: Boolean) {
        if (isClosing) return
        isClosing = true
        closeStartRect = latestLiveRect
        closeStartScale = latestLiveScale
        closeStartTopCorner = latestLiveTopCorner
        closeStartBottomCorner = latestLiveBottomCorner
        closeStartScrim = latestLiveScrim

        scope.launch {
            collapseProgress.snapTo(0f)
            collapseProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 275, easing = ContainerReturnEasing)
            )
            if (invokeDismissCallback) {
                entry.onDismissed()
            }
            onFullyExited()
        }
    }

    LaunchedEffect(entry.visible) {
        if (entry.visible) {
            if (openProgress.value < 1f && !isClosing) {
                openProgress.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = 285, easing = EmphasizedDecelerate)
                )
            }
        } else {
            triggerAnimatedClose(invokeDismissCallback = false)
        }
    }

    PredictiveBackHandler(enabled = !isClosing) { progressFlow ->
        var initialY: Float? = null
        try {
            progressFlow.collect { event ->
                if (initialY == null) initialY = event.touchY
                backSwipeEdge = event.swipeEdge
                backTouchDeltaY = event.touchY - (initialY ?: event.touchY)
                backProgress.snapTo(event.progress.coerceIn(0f, 1f))
            }
            // Committed predictive back -> true clip-bounds morph straight back to originRect (Video 2 f113-f118)
            triggerAnimatedClose(invokeDismissCallback = true)
        } catch (_: CancellationException) {
            // Cancelled predictive back -> spring bounce back cleanly to resting pose (Video 2 f60-f75)
            scope.launch {
                backProgress.animateTo(
                    targetValue = 0f,
                    animationSpec = spring(dampingRatio = 0.72f, stiffness = 460f)
                )
                backTouchDeltaY = 0f
            }
        }
    }

    val isBottomSheet = entry.presentation == PopupPresentation.BOTTOM_SHEET
    val containerColor = if (isBottomSheet) cs.surfaceContainerLow else cs.surfaceContainerHigh
    val effectiveOrigin = entry.originRect ?: fallbackTouchRect

    val bp = FastOutSlowInEasing.transform(backProgress.value.coerceIn(0f, 1f))
    val op = openProgress.value.coerceIn(0f, 1f)
    val cp = collapseProgress.value.coerceIn(0f, 1f)

    val scrimAlpha = when {
        isClosing -> lerp(closeStartScrim, 0f, (cp / 0.65f).coerceIn(0f, 1f))
        else -> lerp(0.36f, 0.11f, bp) * op
    }
    if (!isClosing) {
        latestLiveScrim = scrimAlpha
    }

    val baseTopCorner = entry.cornerRadius
    val baseBottomCorner = if (isBottomSheet) 0.dp else entry.cornerRadius
    val originCornerDp = if (effectiveOrigin != null) {
        with(density) { (min(effectiveOrigin.width, effectiveOrigin.height) * 0.36f).toDp() }
            .coerceIn(14.dp, 24.dp)
    } else {
        22.dp
    }

    val curTopCorner: Dp
    val curBottomCorner: Dp
    val surfaceAlpha: Float
    val innerContentAlpha: Float

    when {
        isClosing -> {
            curTopCorner = dpLerp(closeStartTopCorner, originCornerDp, cp)
            curBottomCorner = dpLerp(closeStartBottomCorner, originCornerDp, cp)
            // Exact Video 2 f113-f118 rhythm:
            // Inner content fades out cleanly first (f113->f115) with ZERO text squashing;
            // then the clean solid morphing card fades smoothly as it lands flush on originRect (f115->f118).
            innerContentAlpha = (1f - cp / 0.42f).coerceIn(0f, 1f)
            surfaceAlpha = (1f - ((cp - 0.52f) / 0.48f).coerceIn(0f, 1f))
        }
        op < 0.999f -> {
            curTopCorner = dpLerp(originCornerDp, baseTopCorner, op)
            curBottomCorner = dpLerp(originCornerDp, baseBottomCorner, op)
            surfaceAlpha = (op / 0.22f).coerceIn(0f, 1f)
            innerContentAlpha = ((op - 0.16f) / 0.56f).coerceIn(0f, 1f)
        }
        else -> {
            curTopCorner = dpLerp(baseTopCorner, 30.dp, bp)
            curBottomCorner = if (isBottomSheet) dpLerp(0.dp, 30.dp, bp) else dpLerp(baseBottomCorner, 30.dp, bp)
            surfaceAlpha = 1f
            innerContentAlpha = 1f
        }
    }
    if (!isClosing) {
        latestLiveTopCorner = curTopCorner
        latestLiveBottomCorner = curBottomCorner
    }

    val cardShape = RoundedCornerShape(
        topStart = curTopCorner,
        topEnd = curTopCorner,
        bottomStart = curBottomCorner,
        bottomEnd = curBottomCorner
    )

    val maxShiftPx = with(density) { 24.dp.toPx() }
    val maxShiftYPx = with(density) { 30.dp.toPx() }
    val dialogHorizMarginPx = with(density) { 38.dp.roundToPx() }
    val dialogVertMarginPx = with(density) { 24.dp.roundToPx() }
    val dialogMaxWidthPx = with(density) { (if (isBottomSheet) 560.dp else 336.dp).roundToPx() }
    val edgeDir = if (backSwipeEdge == BackEventCompat.EDGE_LEFT) 1f else -1f

    Box(modifier = Modifier.fillMaxSize()) {
        // Dimmed backdrop scrim
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind { drawRect(Color.Black.copy(alpha = scrimAlpha)) }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = !isClosing
                ) {
                    triggerAnimatedClose(invokeDismissCallback = true)
                }
        )

        val requestDismissAction: () -> Unit = {
            triggerAnimatedClose(invokeDismissCallback = true)
        }

        // True Material Container Transform Layout:
        // Measures inner dialog content at its fixed natural resting size, then clips & morphs the
        // outer rounded container's 4 edges (left, top, right, bottom) independently from/to originRect
        // while keeping inner content strictly UNIFORMLY scaled (never squashed/stretched!).
        Layout(
            modifier = Modifier.fillMaxSize(),
            content = {
                // Child 0: Real morphing rounded container background + shadow + clip
                Box(
                    modifier = Modifier
                        .graphicsLayer { alpha = surfaceAlpha }
                        .shadow(
                            elevation = if (isBottomSheet) 10.dp else 12.dp,
                            shape = cardShape,
                            clip = false
                        )
                        .clip(cardShape)
                        .background(containerColor)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {}
                        )
                ) {
                    // Child content lives inside the real clipped rounded box so top/bottom/side edges
                    // cleanly crop it during container morph just like Video 2 f114!
                    Layout(
                        content = {
                            Box(
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                CompositionLocalProvider(LocalPopupDismiss provides requestDismissAction) {
                                    entry.content(requestDismissAction)
                                }
                            }
                        }
                    ) { innerMeasurables, boxConstraints ->
                        // Measure inner content at FIXED natural resting width & finite max height
                        // so verticalScroll never sees Infinity and text never reflows during morph!
                        val restW = naturalRestWidthPx.takeIf { it > 0 } ?: boxConstraints.maxWidth
                        val finiteMaxH = naturalMaxHeightPx.takeIf { it > 0 } ?: boxConstraints.maxHeight.coerceAtLeast(1)
                        val p = innerMeasurables[0].measure(
                            Constraints(
                                minWidth = restW,
                                maxWidth = restW,
                                minHeight = 0,
                                maxHeight = finiteMaxH
                            )
                        )
                        val clipW = if (boxConstraints.hasFixedWidth) {
                            boxConstraints.maxWidth
                        } else {
                            p.width.coerceAtMost(boxConstraints.maxWidth)
                        }
                        val clipH = if (boxConstraints.hasFixedHeight) {
                            boxConstraints.maxHeight
                        } else {
                            p.height.coerceAtMost(boxConstraints.maxHeight)
                        }
                        // Pure UNIFORM scale (same X and Y) — never distorts text or buttons!
                        val uniformScale = when {
                            isClosing -> {
                                val targetUniform = (clipW.toFloat() / restW.toFloat()).coerceIn(0.84f, closeStartScale)
                                lerp(closeStartScale, targetUniform, cp)
                            }
                            op < 0.999f -> (clipW.toFloat() / restW.toFloat()).coerceIn(0.86f, 1f)
                            else -> lerp(1f, 0.86f, bp)
                        }
                        layout(clipW, clipH) {
                            val placeX = ((clipW - p.width) * 0.5f).roundToInt()
                            // Top-aligned inside the morphing clip box when taller than clipH (exact Video 2 f114!),
                            // centered when clipH matches resting height.
                            val scaledH = p.height * uniformScale
                            val placeY = if (clipH >= scaledH) {
                                ((clipH - p.height) * 0.5f).roundToInt()
                            } else {
                                ((p.height * (uniformScale - 1f)) * 0.5f).roundToInt()
                            }
                            p.placeWithLayer(placeX, placeY) {
                                transformOrigin = TransformOrigin.Center
                                scaleX = uniformScale
                                scaleY = uniformScale
                                alpha = innerContentAlpha
                            }
                        }
                    }
                }
            }
        ) { measurables, rootConstraints ->
            val screenW = rootConstraints.maxWidth
            val screenH = rootConstraints.maxHeight
            val bottomInset = max(navBarBottomPx, imeBottomPx)
            val isCompactLandscape = !isBottomSheet && screenW > screenH && screenH < with(density) { 540.dp.roundToPx() }
            val effectiveVertMarginPx = if (isCompactLandscape) with(density) { 10.dp.roundToPx() } else dialogVertMarginPx
            val effectiveMaxWidthPx = if (isCompactLandscape) with(density) { 460.dp.roundToPx() } else dialogMaxWidthPx

            val contentMaxW = if (isBottomSheet) {
                min(screenW, effectiveMaxWidthPx)
            } else {
                min(screenW - dialogHorizMarginPx * 2, effectiveMaxWidthPx).coerceAtLeast(1)
            }
            val contentMaxH = if (isBottomSheet) {
                (screenH - statusBarTopPx).coerceAtLeast(1)
            } else {
                (screenH - statusBarTopPx - bottomInset - effectiveVertMarginPx * 2).coerceAtLeast(1)
            }
            naturalRestWidthPx = contentMaxW
            naturalMaxHeightPx = contentMaxH

            val restW = contentMaxW
            val cachedRestH = naturalRestHeightPx.takeIf { it > 0 }

            if (cachedRestH == null) {
                // Frame 0: measure naturally to capture exact resting dimensions
                val p = measurables[0].measure(
                    Constraints(
                        minWidth = restW,
                        maxWidth = restW,
                        minHeight = 0,
                        maxHeight = contentMaxH
                    )
                )
                val restH = p.height.coerceAtLeast(1)
                naturalRestHeightPx = restH
                val restLeft = (screenW - restW) * 0.5f
                val restTop = if (isBottomSheet) {
                    (screenH - restH).toFloat()
                } else {
                    val availH = screenH - statusBarTopPx - bottomInset
                    statusBarTopPx + ((availH - restH) * 0.5f).coerceAtLeast(effectiveVertMarginPx.toFloat())
                }
                val restRect = Rect(restLeft, restTop, restLeft + restW, restTop + restH)
                latestLiveRect = restRect
                latestLiveScale = 1f

                layout(screenW, screenH) {
                    p.placeWithLayer(restRect.left.roundToInt(), restRect.top.roundToInt()) {
                        alpha = if (op <= 0.001f) 0f else 1f
                    }
                }
            } else {
                val restH = cachedRestH.coerceIn(1, contentMaxH)
                val restLeft = (screenW - restW) * 0.5f
                val restTop = if (isBottomSheet) {
                    (screenH - restH).toFloat()
                } else {
                    val availH = screenH - statusBarTopPx - bottomInset
                    statusBarTopPx + ((availH - restH) * 0.5f).coerceAtLeast(effectiveVertMarginPx.toFloat())
                }
                val restRect = Rect(restLeft, restTop, restLeft + restW, restTop + restH)

                val fallbackTarget = if (isBottomSheet) {
                    Rect(restRect.left, screenH.toFloat(), restRect.right, screenH.toFloat() + 48f)
                } else {
                    val cx = restRect.center.x
                    val cy = restRect.center.y + with(density) { 28.dp.toPx() }
                    val w = restRect.width * 0.72f
                    val h = restRect.height * 0.72f
                    Rect(cx - w * 0.5f, cy - h * 0.5f, cx + w * 0.5f, cy + h * 0.5f)
                }
                val origin = effectiveOrigin?.let { r ->
                    val minSz = with(density) { 28.dp.toPx() }
                    val w = max(r.width, minSz)
                    val h = max(r.height, minSz)
                    Rect(r.center.x - w * 0.5f, r.center.y - h * 0.5f, r.center.x + w * 0.5f, r.center.y + h * 0.5f)
                } ?: fallbackTarget

                val activeRect: Rect = when {
                    isClosing -> {
                        val startR = closeStartRect ?: restRect
                        lerpRect(startR, origin, cp)
                    }
                    op < 0.999f -> {
                        lerpRect(origin, restRect, op)
                    }
                    bp > 0.001f -> {
                        val s = lerp(1f, 0.86f, bp)
                        val w = restRect.width * s
                        val h = restRect.height * s
                        val cx = restRect.center.x + edgeDir * maxShiftPx * bp
                        val cy = restRect.center.y + (backTouchDeltaY * 0.14f).coerceIn(-maxShiftYPx, maxShiftYPx) * bp
                        Rect(cx - w * 0.5f, cy - h * 0.5f, cx + w * 0.5f, cy + h * 0.5f)
                    }
                    else -> restRect
                }

                if (!isClosing) {
                    if (op >= 0.999f && bp <= 0.001f) {
                        // Allow natural height updates (e.g. switching action type, keyboard IME, or pager tab) when at rest!
                        val p = measurables[0].measure(
                            Constraints(
                                minWidth = restW,
                                maxWidth = restW,
                                minHeight = 0,
                                maxHeight = contentMaxH
                            )
                        )
                        val liveH = p.height.coerceAtLeast(1)
                        naturalRestHeightPx = liveH
                        val liveTop = if (isBottomSheet) {
                            (screenH - liveH).toFloat()
                        } else {
                            val availH = screenH - statusBarTopPx - bottomInset
                            statusBarTopPx + ((availH - liveH) * 0.5f).coerceAtLeast(dialogVertMarginPx.toFloat())
                        }
                        val liveRestRect = Rect(restLeft, liveTop, restLeft + restW, liveTop + liveH)
                        latestLiveRect = liveRestRect
                        latestLiveScale = 1f
                        layout(screenW, screenH) {
                            p.place(liveRestRect.left.roundToInt(), liveRestRect.top.roundToInt())
                        }
                    } else {
                        latestLiveRect = activeRect
                        latestLiveScale = if (op < 0.999f) {
                            (activeRect.width / restW).coerceIn(0.86f, 1f)
                        } else {
                            lerp(1f, 0.86f, bp)
                        }
                        val boxW = activeRect.width.roundToInt().coerceAtLeast(1)
                        val boxH = activeRect.height.roundToInt().coerceAtLeast(1)
                        val p = measurables[0].measure(Constraints.fixed(boxW, boxH))
                        layout(screenW, screenH) {
                            p.place(activeRect.left.roundToInt(), activeRect.top.roundToInt())
                        }
                    }
                } else {
                    val boxW = activeRect.width.roundToInt().coerceAtLeast(1)
                    val boxH = activeRect.height.roundToInt().coerceAtLeast(1)
                    val p = measurables[0].measure(Constraints.fixed(boxW, boxH))
                    layout(screenW, screenH) {
                        p.place(activeRect.left.roundToInt(), activeRect.top.roundToInt())
                    }
                }
            }
        }
    }
}
