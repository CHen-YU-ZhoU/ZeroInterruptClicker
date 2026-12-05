package com.zerointerrupt.clicker.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zerointerrupt.clicker.logging.AppLogEntry
import com.zerointerrupt.clicker.logging.AppLogLevel
import com.zerointerrupt.clicker.ui.MainScreenCallbacks
import com.zerointerrupt.clicker.ui.MainUiState
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

@Composable
fun LogDiagnosticsSection(
    state: MainUiState,
    callbacks: MainScreenCallbacks,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    var levelMenuExpanded by remember { mutableStateOf(false) }

    val currentLevel = remember(state.logLevel) { AppLogLevel.fromCode(state.logLevel) }
    val crashCount = remember(state.logEntries) {
        state.logEntries.count { it.level == AppLogLevel.CRASH }
    }

    ExpressiveCard(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "日志与诊断",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                if (crashCount > 0) {
                    Surface(
                        shape = CircleShape,
                        color = cs.errorContainer
                    ) {
                        Text(
                            text = "$crashCount 条崩溃",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = cs.onErrorContainer,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                        )
                    }
                }
            }

            // Level selector row — ripple tightly clipped to the pill button only
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = "日志等级",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "仅记录不低于该等级的事件（崩溃始终自动落盘）",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                }
                Box {
                    Surface(
                        shape = CircleShape,
                        color = cs.surfaceContainerHigh,
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable { levelMenuExpanded = true }
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = currentLevel.label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = cs.primary
                            )
                            Icon(
                                imageVector = Icons.Rounded.KeyboardArrowDown,
                                contentDescription = "选择日志等级",
                                tint = cs.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }

                    DropdownMenu(
                        expanded = levelMenuExpanded,
                        onDismissRequest = { levelMenuExpanded = false },
                        shape = RoundedCornerShape(16.dp),
                        containerColor = cs.surfaceContainerHigh
                    ) {
                        AppLogLevel.selectableLevels.forEach { level ->
                            val isSel = level == currentLevel
                            DropdownMenuItem(
                                text = {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = level.label,
                                            fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal,
                                            color = if (isSel) cs.primary else cs.onSurface
                                        )
                                        if (isSel) {
                                            Spacer(Modifier.width(12.dp))
                                            Icon(
                                                imageVector = Icons.Rounded.Check,
                                                contentDescription = null,
                                                tint = cs.primary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                },
                                onClick = {
                                    levelMenuExpanded = false
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    callbacks.onLogLevelChange(level.code)
                                }
                            )
                        }
                    }
                }
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))

            // Capture toggle (default OFF; enabling adds the Logs tab to the navigation bar)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = "日志捕获",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "关闭后将隐藏导航栏「日志」入口；开启后在导航栏显示日志页",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                }
                CheckSwitch(
                    checked = state.logCaptureEnabled,
                    onCheckedChange = callbacks.onLogCaptureEnabledChange
                )
            }
        }
    }
}

/**
 * Mirrors ZeroInterruptPiano's SelectableSegmentedRow (Score Library style):
 * - Segmented M3 Expressive corners (24.dp outer caps, 4.dp inner joins, 20.dp on select/swipe)
 * - 2.dp tight vertical spacing
 * - Viewport-edge pill compression and fade in LazyColumn
 * - Bidirectional swipe-to-delete with animated trash capsule
 */
@Composable
fun LogSegmentedRow(
    indexNumber: Int,
    entry: AppLogEntry,
    selected: Boolean,
    isFirst: Boolean,
    isLast: Boolean,
    onSelect: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    listState: LazyListState? = null,
    listIndex: Int = -1,
    itemHeight: Dp = 64.dp,
    startMargin: Dp = 20.dp,
    endMargin: Dp = 20.dp
) {
    val cs = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val offsetX = remember(entry.id) { Animatable(0f) }
    var slotWidthPx by remember { mutableIntStateOf(0) }
    var isDismissing by remember(entry.id) { mutableStateOf(false) }

    val viewportCornerRadius = 24.dp
    val startMarginPx = with(density) { startMargin.toPx() }
    val endMarginPx = with(density) { endMargin.toPx() }
    val cardWidthPx = (slotWidthPx - startMarginPx - endMarginPx).coerceAtLeast(0f)
    val maxSlideLeft = (cardWidthPx + startMarginPx).coerceAtLeast(1f)
    val maxSlideRight = (cardWidthPx + endMarginPx).coerceAtLeast(1f)
    val thresholdPx = cardWidthPx * 0.40f
    val absOffset = abs(offsetX.value)
    val pastThreshold = cardWidthPx > 0 && absOffset >= thresholdPx

    var wasPastThreshold by remember(entry.id) { mutableStateOf(false) }
    LaunchedEffect(pastThreshold) {
        if (pastThreshold != wasPastThreshold) {
            wasPastThreshold = pastThreshold
            if (absOffset > 12f) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
        }
    }

    val capsuleBg by animateColorAsState(
        targetValue = if (pastThreshold) cs.error else cs.errorContainer,
        animationSpec = tween(160),
        label = "logSwipeBg"
    )
    val capsuleIconTint by animateColorAsState(
        targetValue = if (pastThreshold) cs.onError else cs.onErrorContainer,
        animationSpec = tween(160),
        label = "logSwipeTint"
    )
    val swipeProgress = if (cardWidthPx > 0) (absOffset / thresholdPx).coerceIn(0f, 1.3f) else 0f
    val iconScale by animateFloatAsState(
        targetValue = if (pastThreshold) 1.24f else (0.72f + 0.28f * swipeProgress.coerceAtMost(1f)),
        animationSpec = spring(dampingRatio = 0.48f, stiffness = 520f),
        label = "logIconScale"
    )
    val capsuleScaleY by animateFloatAsState(
        targetValue = if (pastThreshold) 1.0f else (0.76f + 0.18f * swipeProgress.coerceAtMost(1f)),
        animationSpec = spring(dampingRatio = 0.56f, stiffness = 480f),
        label = "logCapsuleScaleY"
    )

    val isSwiping = absOffset > 6f
    val topCorner by animateDpAsState(
        targetValue = when {
            isFirst -> viewportCornerRadius
            isSwiping || selected -> 20.dp
            else -> 4.dp
        },
        animationSpec = spring(dampingRatio = 0.74f, stiffness = 440f),
        label = "logTopCorner"
    )
    val bottomCorner by animateDpAsState(
        targetValue = when {
            isLast -> viewportCornerRadius
            isSwiping || selected -> 20.dp
            else -> 4.dp
        },
        animationSpec = spring(dampingRatio = 0.74f, stiffness = 440f),
        label = "logBottomCorner"
    )
    val cardShape = RoundedCornerShape(
        topStart = topCorner,
        topEnd = topCorner,
        bottomStart = bottomCorner,
        bottomEnd = bottomCorner
    )
    val isUrgent = entry.level == AppLogLevel.CRASH || entry.level == AppLogLevel.ERROR
    val cardBg by animateColorAsState(
        targetValue = when {
            selected -> cs.secondaryContainer
            entry.level == AppLogLevel.CRASH -> cs.errorContainer.copy(alpha = 0.42f)
            else -> cs.surfaceContainer
        },
        animationSpec = tween(200),
        label = "logCardBg"
    )

    val draggableState = rememberDraggableState { delta ->
        if (!isDismissing) {
            scope.launch {
                offsetX.snapTo((offsetX.value + delta).coerceIn(-maxSlideLeft, maxSlideRight))
            }
        }
    }

    val edgeCompressModifier = if (listState != null && listIndex >= 0) {
        Modifier.layout { measurable, constraints ->
            val fullH = constraints.maxHeight
            val info = listState.layoutInfo
            val itemInfo = info.visibleItemsInfo.firstOrNull { it.index == listIndex }
            val minH = 30.dp.roundToPx().coerceAtMost(fullH)
            val targetH: Int
            val yOffset: Int
            if (itemInfo == null || info.viewportSize.height <= 0) {
                targetH = fullH
                yOffset = 0
            } else {
                val vpStart = info.viewportStartOffset
                val vpEnd = info.viewportEndOffset
                val top = itemInfo.offset
                val bottom = top + itemInfo.size
                if (top < vpStart) {
                    val visible = (bottom - vpStart).coerceIn(minH, fullH)
                    targetH = visible
                    yOffset = fullH - visible
                } else if (bottom > vpEnd) {
                    val visible = (vpEnd - top).coerceIn(minH, fullH)
                    targetH = visible
                    yOffset = 0
                } else {
                    targetH = fullH
                    yOffset = 0
                }
            }
            val placeable = measurable.measure(
                constraints.copy(minHeight = targetH, maxHeight = targetH)
            )
            layout(placeable.width, fullH) {
                placeable.placeRelative(0, yOffset)
            }
        }
    } else {
        Modifier
    }

    val contentFadeModifier = if (listState != null && listIndex >= 0) {
        Modifier.graphicsLayer {
            val info = listState.layoutInfo
            val itemInfo = info.visibleItemsInfo.firstOrNull { it.index == listIndex }
            val visFrac = if (itemInfo != null && itemInfo.size > 4 && info.viewportSize.height > 0) {
                val vpStart = info.viewportStartOffset
                val vpEnd = info.viewportEndOffset
                val top = itemInfo.offset
                val bottom = top + itemInfo.size
                val visible = (minOf(bottom, vpEnd) - maxOf(top, vpStart)).coerceAtLeast(0)
                (visible.toFloat() / itemInfo.size.toFloat()).coerceIn(0f, 1f)
            } else {
                1f
            }
            alpha = ((visFrac - 0.55f) / 0.25f).coerceIn(0f, 1f)
        }
    } else {
        Modifier
    }

    val viewportClipPath = remember { Path() }
    val viewportCornerPx = with(density) { viewportCornerRadius.toPx() }
    val viewportClipModifier = if (listState != null && listIndex >= 0) {
        Modifier.drawWithContent {
            val info = listState.layoutInfo
            val itemInfo = info.visibleItemsInfo.firstOrNull { it.index == listIndex }
            if (itemInfo != null && info.viewportSize.height > 0) {
                val vpTop = (info.viewportStartOffset - itemInfo.offset).toFloat()
                val vpBottom = (info.viewportEndOffset - itemInfo.offset).toFloat()
                val swipingNow = abs(offsetX.value) > 1f
                val clipLeft = if (swipingNow) 0f else startMarginPx
                val clipRight = if (swipingNow) size.width else (size.width - endMarginPx)
                val r = if (swipingNow) 0f else viewportCornerPx
                viewportClipPath.reset()
                viewportClipPath.addRoundRect(
                    RoundRect(
                        left = clipLeft,
                        top = vpTop,
                        right = clipRight.coerceAtLeast(clipLeft + 1f),
                        bottom = vpBottom.coerceAtLeast(vpTop + 1f),
                        cornerRadius = CornerRadius(r, r)
                    )
                )
                clipPath(viewportClipPath) {
                    this@drawWithContent.drawContent()
                }
            } else {
                drawContent()
            }
        }
    } else {
        Modifier
    }

    val outerSlotModifier = if (listState != null && listIndex >= 0) {
        modifier
            .fillMaxWidth()
            .height(itemHeight)
    } else {
        modifier.fillMaxWidth()
    }

    Box(
        modifier = outerSlotModifier
            .onSizeChanged { slotWidthPx = it.width }
            .then(viewportClipModifier)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(edgeCompressModifier)
        ) {
            if (absOffset > 1f) {
                val swipingRight = offsetX.value > 0f
                val maxCapsuleW = with(density) {
                    (cardWidthPx - 8.dp.toPx()).coerceAtLeast(36.dp.toPx()).toDp()
                }
                val revealedDp = with(density) { (absOffset - 6.dp.toPx()).coerceAtLeast(0f).toDp() }
                val capsuleWidth = revealedDp.coerceIn(36.dp, maxCapsuleW)
                val capsuleAlpha = (swipeProgress * 3.2f).coerceIn(0f, 1f)

                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .padding(start = startMargin, end = endMargin)
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    contentAlignment = if (swipingRight) Alignment.CenterStart else Alignment.CenterEnd
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .width(capsuleWidth)
                            .graphicsLayer {
                                scaleY = capsuleScaleY
                                alpha = capsuleAlpha
                            }
                            .clip(CircleShape)
                            .background(capsuleBg),
                        contentAlignment = Alignment.Center
                    ) {
                        AnimatedSwipeTrashIcon(
                            swipeProgress = swipeProgress,
                            pastThreshold = pastThreshold,
                            swipingRight = swipingRight,
                            tint = capsuleIconTint,
                            cutoutColor = capsuleBg,
                            size = 22.dp,
                            modifier = Modifier.graphicsLayer {
                                scaleX = iconScale
                                scaleY = iconScale
                            }
                        )
                    }
                }
            }

            Surface(
                shape = cardShape,
                color = cardBg,
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (listState != null && listIndex >= 0) Modifier.fillMaxHeight() else Modifier)
                    .offset { IntOffset(offsetX.value.roundToInt(), 0) }
                    .padding(start = startMargin, end = endMargin)
                    .clip(cardShape)
                    .draggable(
                        state = draggableState,
                        orientation = Orientation.Horizontal,
                        enabled = !isDismissing,
                        onDragStopped = { velocity ->
                            val cur = offsetX.value
                            val absCur = abs(cur)
                            val shouldDismiss = cardWidthPx > 0 && (
                                absCur >= thresholdPx ||
                                    (absCur >= cardWidthPx * 0.28f && sign(velocity) == sign(cur) && abs(velocity) > 1300f)
                                )
                            scope.launch {
                                if (shouldDismiss) {
                                    isDismissing = true
                                    val target = if (cur >= 0f) maxSlideRight * 1.05f else -maxSlideLeft * 1.05f
                                    offsetX.animateTo(
                                        targetValue = target,
                                        animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing)
                                    )
                                    onDelete()
                                } else {
                                    offsetX.animateTo(
                                        targetValue = 0f,
                                        animationSpec = spring(dampingRatio = 0.72f, stiffness = 460f)
                                    )
                                }
                            }
                        }
                    )
                    .clickable(enabled = !isDismissing && absOffset < 4f) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelect()
                    }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                        .then(contentFadeModifier),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val (circleBg, circleFg) = when {
                        entry.level == AppLogLevel.CRASH -> cs.error to cs.onError
                        entry.level == AppLogLevel.ERROR -> cs.errorContainer to cs.onErrorContainer
                        entry.level == AppLogLevel.WARNING -> cs.tertiaryContainer to cs.onTertiaryContainer
                        else -> cs.surfaceContainerHighest to cs.onSurfaceVariant
                    }
                    Surface(
                        shape = CircleShape,
                        color = circleBg,
                        modifier = Modifier.size(32.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = if (isUrgent) "!" else "$indexNumber",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = circleFg
                            )
                        }
                    }

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = entry.message,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontSize = 14.sp,
                                lineHeight = 17.sp
                            ),
                            fontWeight = FontWeight.SemiBold,
                            color = if (selected) cs.onSecondaryContainer else cs.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${entry.formattedShortTime()} · ${entry.tag}",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 11.5.sp,
                                lineHeight = 14.sp
                            ),
                            color = if (selected) {
                                cs.onSecondaryContainer.copy(alpha = 0.78f)
                            } else {
                                cs.onSurfaceVariant
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    LogLevelBadge(entry.level)
                }
            }
        }
    }
}

@Composable
fun LogLevelBadge(level: AppLogLevel) {
    val cs = MaterialTheme.colorScheme
    val (bg, fg) = when (level) {
        AppLogLevel.CRASH -> cs.error to cs.onError
        AppLogLevel.ERROR -> cs.errorContainer to cs.onErrorContainer
        AppLogLevel.WARNING -> cs.tertiaryContainer to cs.onTertiaryContainer
        AppLogLevel.INFO -> cs.secondaryContainer to cs.onSecondaryContainer
        AppLogLevel.DEBUG, AppLogLevel.SILENT -> cs.surfaceContainerHighest to cs.onSurfaceVariant
    }
    Surface(shape = CircleShape, color = bg) {
        Text(
            text = level.label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = fg,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@Composable
fun LogEntryDetailDialog(
    entry: AppLogEntry,
    onCopy: () -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LogLevelBadge(entry.level)
                Text(
                    text = entry.tag,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = entry.formattedTimestamp(),
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace
                )
                SelectionContainer {
                    Text(
                        text = entry.message,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurface
                    )
                }
                if (entry.detail.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = cs.surfaceContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        SelectionContainer {
                            Text(
                                text = entry.detail,
                                style = MaterialTheme.typography.labelSmall.copy(lineHeight = 16.sp),
                                fontFamily = FontFamily.Monospace,
                                color = cs.onSurfaceVariant,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onCopy()
                    onDismiss()
                },
                shape = CircleShape
            ) {
                Text("复制日志", fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭")
            }
        }
    )
}
