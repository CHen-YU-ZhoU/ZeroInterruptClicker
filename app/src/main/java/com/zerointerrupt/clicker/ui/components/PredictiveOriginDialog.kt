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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp as dpLerp
import androidx.compose.ui.util.lerp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.max

private val EmphasizedDecelerate = CubicBezierEasing(0.05f, 0.70f, 0.10f, 1.0f)
private val ReturnToOriginEasing = CubicBezierEasing(0.30f, 0.0f, 0.12f, 1.0f)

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
 * receives native Android PredictiveBackHandler events directly from the Activity, and can smoothly
 * morph/collapse back to the exact screen Rect of the triggering widget.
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

/**
 * Modifier helper to capture a widget's exact root coordinates as a popup origin anchor.
 */
@Composable
fun rememberOriginRectHolder(): androidx.compose.runtime.MutableState<Rect?> =
    remember { mutableStateOf(null) }

fun Modifier.captureOriginRect(onCaptured: (Rect) -> Unit): Modifier =
    onGloballyPositioned { coords ->
        if (coords.isAttached) {
            onCaptured(coords.boundsInRoot())
        }
    }

/**
 * Drop-in Material 3 Expressive popup dialog with:
 * - Native Android Predictive Back gesture tracking (live shrink, edge-away slide, touch-Y follow,
 *   corner expansion, scrim reveal, spring cancel bounce-back)
 * - Smooth return-to-origin Container Transform collapse on commit, scrim tap, cancel, or confirm.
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
                .padding(horizontal = 22.dp, vertical = 20.dp),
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
                CompositionLocalProvider(
                    LocalContentColor provides cs.onSurfaceVariant,
                    LocalTextStyle provides MaterialTheme.typography.bodyMedium
                ) {
                    text()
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

/**
 * Generic Predictive Back + Return-to-Origin popup host supporting both centered dialogs and
 * bottom sheets inside the root PopupOverlayContainer.
 */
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

    // Keep live content & callback updated during recompositions while open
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

@Composable
private fun PredictiveOriginOverlayItem(
    entry: PopupOverlayEntry,
    fallbackTouchRect: Rect?,
    onFullyExited: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    // 0f = at origin anchor (collapsed), 1f = fully opened at resting position
    val openProgress = remember { Animatable(0f) }
    // Live predictive-back gesture state (0f..1f)
    val backProgress = remember { Animatable(0f) }
    var backSwipeEdge by remember { mutableIntStateOf(BackEventCompat.EDGE_LEFT) }
    var backTouchDeltaY by remember { mutableFloatStateOf(0f) }

    var isClosing by remember { mutableStateOf(false) }
    var collapseStartScale by remember { mutableFloatStateOf(1f) }
    var collapseStartTx by remember { mutableFloatStateOf(0f) }
    var collapseStartTy by remember { mutableFloatStateOf(0f) }
    val collapseProgress = remember { Animatable(0f) }

    var restingCardRect by remember { mutableStateOf<Rect?>(null) }
    var rootSizePx by remember { mutableStateOf(Rect.Zero) }

    fun triggerAnimatedClose(invokeDismissCallback: Boolean) {
        if (isClosing) return
        isClosing = true
        scope.launch {
            val bp = FastOutSlowInEasing.transform(backProgress.value.coerceIn(0f, 1f))
            val maxShiftPx = with(density) { 26.dp.toPx() }
            val maxShiftYPx = with(density) { 34.dp.toPx() }
            val dir = if (backSwipeEdge == BackEventCompat.EDGE_LEFT) 1f else -1f

            collapseStartScale = lerp(1f, 0.84f, bp)
            collapseStartTx = dir * maxShiftPx * bp
            collapseStartTy = (backTouchDeltaY * 0.14f).coerceIn(-maxShiftYPx, maxShiftYPx) * bp

            collapseProgress.snapTo(0f)
            collapseProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 255, easing = ReturnToOriginEasing)
            )
            if (invokeDismissCallback) {
                entry.onDismissed()
            }
            onFullyExited()
        }
    }

    // Open animation on mount; if caller sets visible=false directly, animate collapse back to origin!
    LaunchedEffect(entry.visible) {
        if (entry.visible) {
            if (openProgress.value < 1f && !isClosing) {
                openProgress.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = 275, easing = EmphasizedDecelerate)
                )
            }
        } else {
            triggerAnimatedClose(invokeDismissCallback = false)
        }
    }

    // Native Android Predictive Back gesture handler (Video 2 f25-f75 & f85-f119)
    PredictiveBackHandler(enabled = !isClosing) { progressFlow ->
        var initialY: Float? = null
        try {
            progressFlow.collect { event ->
                if (initialY == null) initialY = event.touchY
                backSwipeEdge = event.swipeEdge
                backTouchDeltaY = event.touchY - (initialY ?: event.touchY)
                backProgress.snapTo(event.progress.coerceIn(0f, 1f))
            }
            // Committed back gesture -> collapse straight back into origin rect from current shrunken pose!
            triggerAnimatedClose(invokeDismissCallback = true)
        } catch (_: CancellationException) {
            // Cancelled back gesture -> spring bounce back smoothly to full size (Video 2 f60-f75)
            scope.launch {
                backProgress.animateTo(
                    targetValue = 0f,
                    animationSpec = spring(dampingRatio = 0.72f, stiffness = 460f)
                )
                backTouchDeltaY = 0f
            }
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { coords ->
                if (coords.isAttached) {
                    rootSizePx = coords.boundsInRoot()
                }
            }
    ) {
        val bp = FastOutSlowInEasing.transform(backProgress.value.coerceIn(0f, 1f))
        val op = openProgress.value.coerceIn(0f, 1f)
        val cp = collapseProgress.value.coerceIn(0f, 1f)

        val scrimAlpha = when {
            isClosing -> lerp(lerp(0.38f, 0.12f, bp), 0f, (cp / 0.78f).coerceIn(0f, 1f))
            else -> lerp(0.38f, 0.12f, bp) * op
        }

        // Dimmed backdrop scrim
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = scrimAlpha))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = !isClosing
                ) {
                    triggerAnimatedClose(invokeDismissCallback = true)
                }
        )

        val isBottomSheet = entry.presentation == PopupPresentation.BOTTOM_SHEET
        val alignment = if (isBottomSheet) Alignment.BottomCenter else Alignment.Center
        val containerPadding = if (isBottomSheet) {
            Modifier.statusBarsPadding()
        } else {
            Modifier
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 20.dp, vertical = 20.dp)
        }

        val effectiveOrigin = entry.originRect ?: fallbackTouchRect
        val maxShiftPx = with(density) { 26.dp.toPx() }
        val maxShiftYPx = with(density) { 34.dp.toPx() }
        val edgeDir = if (backSwipeEdge == BackEventCompat.EDGE_LEFT) 1f else -1f

        val baseTopCorner = entry.cornerRadius
        val baseBottomCorner = if (isBottomSheet) 0.dp else entry.cornerRadius
        val liveTopCorner = dpLerp(baseTopCorner, 32.dp, bp)
        val liveBottomCorner = if (isBottomSheet) {
            dpLerp(0.dp, 32.dp, max(bp, cp))
        } else {
            dpLerp(baseBottomCorner, 32.dp, bp)
        }

        val cardShape = RoundedCornerShape(
            topStart = liveTopCorner,
            topEnd = liveTopCorner,
            bottomStart = liveBottomCorner,
            bottomEnd = liveBottomCorner
        )

        // Compute scale & translation so open expands from originRect and close collapses straight back into originRect
        var scaleXVal = 1f
        var scaleYVal = 1f
        var txVal = 0f
        var tyVal = 0f
        var surfaceAlpha = 1f
        var innerContentAlpha = 1f

        val rest = restingCardRect
        if (isClosing) {
            if (rest != null && effectiveOrigin != null && rest.width > 1f && rest.height > 1f) {
                val targetScaleX = (effectiveOrigin.width / rest.width).coerceIn(0.14f, 0.92f)
                val targetScaleY = (effectiveOrigin.height / rest.height).coerceIn(0.10f, 0.92f)
                val deltaCenterX = effectiveOrigin.center.x - rest.center.x
                val deltaCenterY = effectiveOrigin.center.y - rest.center.y

                scaleXVal = lerp(collapseStartScale, targetScaleX, cp)
                scaleYVal = lerp(collapseStartScale, targetScaleY, cp)
                txVal = lerp(collapseStartTx, deltaCenterX, cp)
                tyVal = lerp(collapseStartTy, deltaCenterY, cp)
            } else {
                val fallbackDropPx = with(density) { (if (isBottomSheet) 140.dp else 44.dp).toPx() }
                scaleXVal = lerp(collapseStartScale, 0.72f, cp)
                scaleYVal = lerp(collapseStartScale, 0.72f, cp)
                txVal = lerp(collapseStartTx, 0f, cp)
                tyVal = lerp(collapseStartTy, fallbackDropPx, cp)
            }
            // Exact Video 2 f114-f118 crossfade rhythm: inner content clears first, then morphing surface fades as it lands
            innerContentAlpha = (1f - cp / 0.44f).coerceIn(0f, 1f)
            surfaceAlpha = (1f - ((cp - 0.64f) / 0.36f).coerceIn(0f, 1f))
        } else if (op < 0.999f) {
            if (rest != null && effectiveOrigin != null && rest.width > 1f && rest.height > 1f) {
                val startScaleX = (effectiveOrigin.width / rest.width).coerceIn(0.24f, 0.92f)
                val startScaleY = (effectiveOrigin.height / rest.height).coerceIn(0.18f, 0.92f)
                val startDx = (effectiveOrigin.center.x - rest.center.x) * 0.85f
                val startDy = (effectiveOrigin.center.y - rest.center.y) * 0.85f

                scaleXVal = lerp(startScaleX, 1f, op)
                scaleYVal = lerp(startScaleY, 1f, op)
                txVal = lerp(startDx, 0f, op)
                tyVal = lerp(startDy, 0f, op)
            } else {
                val startY = with(density) { (if (isBottomSheet) 88.dp else 24.dp).toPx() }
                scaleXVal = lerp(0.86f, 1f, op)
                scaleYVal = lerp(0.86f, 1f, op)
                txVal = 0f
                tyVal = lerp(startY, 0f, op)
            }
            surfaceAlpha = (op / 0.24f).coerceIn(0f, 1f)
            innerContentAlpha = ((op - 0.14f) / 0.56f).coerceIn(0f, 1f)
        } else {
            // Live Predictive Back tracking (Video 2 f30-f60 & f85-f110)
            val s = lerp(1f, 0.84f, bp)
            scaleXVal = s
            scaleYVal = s
            txVal = edgeDir * maxShiftPx * bp
            tyVal = (backTouchDeltaY * 0.14f).coerceIn(-maxShiftYPx, maxShiftYPx) * bp
            surfaceAlpha = 1f
            innerContentAlpha = 1f
        }

        Box(
            modifier = Modifier
                .align(alignment)
                .then(containerPadding)
                .widthIn(max = if (isBottomSheet) 560.dp else 420.dp)
                .fillMaxWidth()
                .onGloballyPositioned { coords ->
                    if (coords.isAttached && !isClosing) {
                        restingCardRect = coords.boundsInRoot()
                    }
                }
                .graphicsLayer {
                    transformOrigin = TransformOrigin.Center
                    scaleX = scaleXVal
                    scaleY = scaleYVal
                    translationX = txVal
                    translationY = tyVal
                    alpha = surfaceAlpha
                }
                .shadow(
                    elevation = if (isBottomSheet) 10.dp else 12.dp,
                    shape = cardShape,
                    clip = false
                )
                .clip(cardShape)
                .background(cs.surfaceContainerHigh)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                )
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer { alpha = innerContentAlpha }
            ) {
                val requestDismissAction: () -> Unit = {
                    triggerAnimatedClose(invokeDismissCallback = true)
                }
                CompositionLocalProvider(LocalPopupDismiss provides requestDismissAction) {
                    entry.content(requestDismissAction)
                }
            }
        }
    }
}
