package com.zerointerrupt.clicker.ui.tabs

import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDp
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.zerointerrupt.clicker.R
import com.zerointerrupt.clicker.model.ActionType
import com.zerointerrupt.clicker.model.ClickConfigStore
import com.zerointerrupt.clicker.model.ClickPreset
import com.zerointerrupt.clicker.model.ClickTarget
import com.zerointerrupt.clicker.model.ExecutionMode
import com.zerointerrupt.clicker.model.PresetQuickTriggerConfig
import com.zerointerrupt.clicker.model.RawMacroCodec
import com.zerointerrupt.clicker.ui.MainScreenCallbacks
import com.zerointerrupt.clicker.ui.MainUiState
import com.zerointerrupt.clicker.ui.components.AnimatedSwipeTrashIcon
import com.zerointerrupt.clicker.ui.components.BatchDeletePresetsDialog
import com.zerointerrupt.clicker.ui.components.CheckSwitch
import com.zerointerrupt.clicker.ui.components.ExpressiveCard
import com.zerointerrupt.clicker.ui.components.ExpressiveConnectedGroup
import com.zerointerrupt.clicker.ui.components.ExpressiveFabMenuItem
import com.zerointerrupt.clicker.ui.components.ExpressiveFloatingActionButtonMenu
import com.zerointerrupt.clicker.ui.components.ExpressiveOption
import com.zerointerrupt.clicker.ui.components.ExpressiveSlider
import com.zerointerrupt.clicker.ui.components.ExpressiveToggleFab
import com.zerointerrupt.clicker.ui.components.ImportJsonDialog
import com.zerointerrupt.clicker.ui.components.OverflowMenuAction
import com.zerointerrupt.clicker.ui.components.PresetMiniCanvas
import com.zerointerrupt.clicker.ui.components.PresetNameDialog
import com.zerointerrupt.clicker.ui.components.PresetTreeFreezeDialog
import com.zerointerrupt.clicker.ui.components.ScriptImportDialog
import com.zerointerrupt.clicker.ui.components.SmoothRoundedCornerShape
import com.zerointerrupt.clicker.ui.components.StickyBlurredPageHeader
import com.zerointerrupt.clicker.ui.components.TargetEditDialog
import com.zerointerrupt.clicker.ui.components.captureOriginRect
import androidx.compose.ui.unit.lerp as dpLerp
import com.zerointerrupt.clicker.ui.components.buildPresetTree
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin

private sealed interface PresetDeckEntry {
    val key: String

    data class Single(val preset: ClickPreset) : PresetDeckEntry {
        override val key: String get() = "p:${preset.id}"
    }

    data class Group(
        val groupName: String,
        val presets: List<ClickPreset>
    ) : PresetDeckEntry {
        override val key: String get() = "g:$groupName"
    }
}

private sealed interface DetailPanelState {
    val transitionKey: String

    data class Group(
        val groupName: String,
        val presets: List<ClickPreset>
    ) : DetailPanelState {
        override val transitionKey: String get() = "group:$groupName"
    }

    data class Preset(
        val preset: ClickPreset
    ) : DetailPanelState {
        // Constant key so Preset <-> Preset switching updates in-place (preserving PresetModeControlBar
        // elastic pill-slide animation), while Group <-> Preset still uses optical blur morphing.
        override val transitionKey: String get() = "preset"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PresetsTab(
    state: MainUiState,
    callbacks: MainScreenCallbacks,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current

    var fabMenuExpanded by remember { mutableStateOf(false) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var showScriptDialog by remember { mutableStateOf(false) }
    var scriptInitialText by remember { mutableStateOf("") }
    var renameTargetPreset by remember { mutableStateOf<ClickPreset?>(null) }
    var groupTargetPreset by remember { mutableStateOf<ClickPreset?>(null) }
    var showManageGroupsDialog by remember { mutableStateOf(false) }
    var quickRenameGroup by remember { mutableStateOf<String?>(null) }
    var quickTriggerConfigPreset by remember { mutableStateOf<ClickPreset?>(null) }
    var showBatchImportDialog by remember { mutableStateOf(false) }
    var batchImportInitialText by remember { mutableStateOf("") }
    var showTreeFreezeDialog by remember { mutableStateOf(false) }
    var showBatchDeleteDialog by remember { mutableStateOf(false) }
    var editingTarget by remember { mutableStateOf<ClickTarget?>(null) }
    var showNewTargetDialog by remember { mutableStateOf(false) }
    var showLoopCountDialog by remember { mutableStateOf(false) }
    var showSpeedDialog by remember { mutableStateOf(false) }

    var searchExpanded by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    // Newline-separated collapsed group names for safe rememberSaveable persistence
    var collapsedGroupsRaw by rememberSaveable { mutableStateOf("") }
    var selectedStackedGroup by rememberSaveable { mutableStateOf<String?>(null) }

    val collapsedGroups = remember(collapsedGroupsRaw) {
        if (collapsedGroupsRaw.isEmpty()) emptySet()
        else collapsedGroupsRaw.split('\n').filter { it.isNotEmpty() }.toSet()
    }
    fun updateCollapsedGroups(next: Set<String>) {
        collapsedGroupsRaw = next.joinToString("\n")
    }
    fun collapseGroup(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        updateCollapsedGroups(collapsedGroups + trimmed)
        selectedStackedGroup = trimmed
    }
    fun expandGroup(name: String, members: List<ClickPreset>) {
        val trimmed = name.trim()
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        updateCollapsedGroups(collapsedGroups - trimmed)
        if (selectedStackedGroup == trimmed) {
            selectedStackedGroup = null
        }
        if (members.isNotEmpty() && members.none { it.id == state.activePresetId }) {
            callbacks.onSelectPreset(members.first().id)
        }
    }

    var addTargetOrigin by remember { mutableStateOf<Rect?>(null) }
    var editTargetOrigin by remember { mutableStateOf<Rect?>(null) }

    val treeNodes = remember(state.presets) { buildPresetTree(state.presets) }
    val childSubPresetIds = remember(treeNodes) {
        treeNodes.flatMap { it.children }.map { it.id }.toSet()
    }
    // Frozen top-level presets remain visible on PresetsTab (with top-left snowflake badge);
    // only internal frozen sub-preset slices stay tucked under their parent in the tree.
    val displayablePresets = remember(state.presets, childSubPresetIds) {
        ClickConfigStore.normalizeGroupedOrder(
            state.presets.filter { p -> !(p.isFrozen && p.id in childSubPresetIds) }
        )
    }
    val groupNames = remember(displayablePresets) {
        displayablePresets.mapNotNull { p -> p.groupName.trim().takeIf { it.isNotEmpty() } }
            .distinct()
            .sorted()
    }
    val visiblePresets = remember(displayablePresets, searchQuery) {
        val q = searchQuery.trim()
        if (q.isEmpty()) {
            displayablePresets
        } else {
            displayablePresets.filter { preset ->
                preset.name.contains(q, ignoreCase = true) ||
                    preset.groupName.contains(q, ignoreCase = true) ||
                    (preset.isRawMacro && ("录宏".contains(q) || "macro".contains(q, ignoreCase = true))) ||
                    preset.targets.any { t ->
                        t.actionType.label.contains(q, ignoreCase = true)
                    }
            }
        }
    }
    val visibleGroupNames = remember(visiblePresets) {
        visiblePresets.mapNotNull { p -> p.groupName.trim().takeIf { it.isNotEmpty() } }.toSet()
    }
    LaunchedEffect(visibleGroupNames, collapsedGroups, selectedStackedGroup) {
        val validCollapsed = collapsedGroups.filterTo(LinkedHashSet()) { it in visibleGroupNames }
        if (validCollapsed.size != collapsedGroups.size) {
            updateCollapsedGroups(validCollapsed)
        }
        if (selectedStackedGroup != null && selectedStackedGroup !in validCollapsed) {
            selectedStackedGroup = null
        }
    }
    // Grouped presets always stay wrapped in a persistent PresetDeckEntry.Group so
    // collapsing/expanding animates cards continuously in-place without recreating list items.
    val deckEntries = remember(visiblePresets) {
        val entries = ArrayList<PresetDeckEntry>()
        val emittedGroups = HashSet<String>()
        for (preset in visiblePresets) {
            val g = preset.groupName.trim()
            if (g.isNotEmpty()) {
                if (emittedGroups.add(g)) {
                    val members = visiblePresets.filter { it.groupName.trim() == g }
                    entries.add(PresetDeckEntry.Group(groupName = g, presets = members))
                }
            } else {
                entries.add(PresetDeckEntry.Single(preset))
            }
        }
        entries
    }
    val activeStackedGroup = remember(deckEntries, selectedStackedGroup, collapsedGroups) {
        val g = selectedStackedGroup?.takeIf { it in collapsedGroups } ?: return@remember null
        deckEntries.filterIsInstance<PresetDeckEntry.Group>().firstOrNull { it.groupName == g }
    }
    val displayedPreset = remember(visiblePresets, state.activePresetId) {
        visiblePresets.firstOrNull { it.id == state.activePresetId } ?: visiblePresets.firstOrNull()
    }
    LaunchedEffect(displayedPreset?.id, state.activePresetId, searchQuery) {
        if (displayedPreset != null && displayedPreset.id != state.activePresetId) {
            callbacks.onSelectPreset(displayedPreset.id)
        }
    }
    val detailPanelState: DetailPanelState? = remember(activeStackedGroup, displayedPreset) {
        when {
            activeStackedGroup != null -> DetailPanelState.Group(
                groupName = activeStackedGroup.groupName,
                presets = activeStackedGroup.presets
            )
            displayedPreset != null -> DetailPanelState.Preset(displayedPreset)
            else -> null
        }
    }
    val seamlessOutgoingStepIds = remember(state.presets, displayedPreset, state.screenWidthPx, state.screenHeightPx) {
        if (displayedPreset == null) emptySet()
        else ClickConfigStore.findSeamlessMergeStepIds(
            presets = state.presets,
            activePreset = displayedPreset,
            screenW = state.screenWidthPx,
            screenH = state.screenHeightPx
        )
    }

    val frozenCount = remember(state.presets) { state.presets.count { it.isFrozen } }
    val menuActions = listOf(
        OverflowMenuAction(
            label = "管理方案分组",
            badge = if (groupNames.isNotEmpty()) "${groupNames.size}组" else null,
            enabled = state.presets.isNotEmpty(),
            onClick = { showManageGroupsDialog = true }
        ),
        OverflowMenuAction(
            label = "批量导出 JSON",
            enabled = state.presets.isNotEmpty(),
            onClick = callbacks.onExportAllPresetsJson
        ),
        OverflowMenuAction(
            label = "批量导入 JSON",
            onClick = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val clip = cm?.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                batchImportInitialText = if (clip.contains("\"presets\"") || clip.contains("\"targets\"")) clip else ""
                showBatchImportDialog = true
            }
        ),
        OverflowMenuAction(
            label = "冻结 / 解冻方案",
            badge = if (frozenCount > 0) "${frozenCount}已冻" else null,
            enabled = state.presets.isNotEmpty(),
            onClick = { showTreeFreezeDialog = true }
        ),
        OverflowMenuAction(
            label = "批量删除方案",
            enabled = treeNodes.size > 1,
            isDestructive = true,
            onClick = { showBatchDeleteDialog = true }
        )
    )

    val headerSearchButton: @Composable () -> Unit = {
        val activeSearch = searchExpanded || searchQuery.isNotBlank()
        FilledTonalIconButton(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                if (searchExpanded) {
                    searchExpanded = false
                    searchQuery = ""
                } else {
                    searchExpanded = true
                }
            },
            colors = if (activeSearch) {
                IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = cs.primary,
                    contentColor = cs.onPrimary
                )
            } else {
                IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = cs.secondaryContainer,
                    contentColor = cs.onSecondaryContainer
                )
            },
            modifier = Modifier.size(34.dp)
        ) {
            Icon(
                imageVector = if (searchExpanded) Icons.Rounded.Close else Icons.Rounded.Search,
                contentDescription = if (searchExpanded) "关闭搜索" else "搜索方案",
                modifier = Modifier.size(18.dp)
            )
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val isLandscapeTwoColumn = maxWidth >= 600.dp && maxWidth > maxHeight

        if (isLandscapeTwoColumn) {
            Box(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    // Left column: landscape wide-square preset overview with continuous vertical stack physics & edge masking
                    BoxWithConstraints(
                        modifier = Modifier
                            .weight(0.36f)
                            .fillMaxHeight()
                    ) {
                        val itemHeight = (maxWidth / 1.65f).coerceIn(124.dp, 210.dp)
                        val itemGap = 10.dp

                        if (deckEntries.isNotEmpty()) {
                            val listState = rememberLazyListState()
                            val snapFling = rememberSnapFlingBehavior(
                                lazyListState = listState,
                                snapPosition = SnapPosition.Start
                            )

                            LazyColumn(
                                state = listState,
                                flingBehavior = snapFling,
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(top = 74.dp, bottom = 78.dp),
                                verticalArrangement = Arrangement.spacedBy(itemGap)
                            ) {
                                items(
                                    items = deckEntries,
                                    key = { entry -> entry.key }
                                ) { entry ->
                                    when (entry) {
                                        is PresetDeckEntry.Single -> {
                                            val preset = entry.preset
                                            PresetSingleDeckCard(
                                                entryKey = entry.key,
                                                listState = listState,
                                                isVertical = true,
                                                cardWidth = maxWidth,
                                                cardHeight = itemHeight,
                                                preset = preset,
                                                allPresets = state.presets,
                                                isSelected = selectedStackedGroup == null && preset.id == displayedPreset?.id,
                                                hasQuickTrigger = preset.id in state.activeQuickTriggerPresetIds,
                                                canDelete = treeNodes.size > 1,
                                                screenWidthPx = state.screenWidthPx,
                                                screenHeightPx = state.screenHeightPx,
                                                onSelect = {
                                                    selectedStackedGroup = null
                                                    callbacks.onSelectPreset(preset.id)
                                                },
                                                onDoubleClick = {},
                                                onToggleQuickTrigger = {
                                                    if (preset.id in state.activeQuickTriggerPresetIds) {
                                                        callbacks.onHidePresetQuickTrigger(preset.id)
                                                    } else {
                                                        quickTriggerConfigPreset = preset
                                                    }
                                                },
                                                onRename = { renameTargetPreset = preset },
                                                onSetGroup = { groupTargetPreset = preset },
                                                onExportJson = { callbacks.onExportPresetJson(preset) },
                                                onDelete = { callbacks.onDeletePreset(preset.id) },
                                                modifier = Modifier.animateItem(
                                                    fadeInSpec = tween(220),
                                                    fadeOutSpec = tween(150),
                                                    placementSpec = spring(dampingRatio = 0.86f, stiffness = 320f)
                                                )
                                            )
                                        }

                                        is PresetDeckEntry.Group -> {
                                            PresetGroupDeckUnit(
                                                entryKey = entry.key,
                                                listState = listState,
                                                isVertical = true,
                                                cardWidth = maxWidth,
                                                cardHeight = itemHeight,
                                                itemGap = itemGap,
                                                groupName = entry.groupName,
                                                groupPresets = entry.presets,
                                                allPresets = state.presets,
                                                activePresetId = displayedPreset?.id,
                                                isCollapsed = entry.groupName in collapsedGroups,
                                                isGroupSelected = entry.groupName == selectedStackedGroup,
                                                selectedPresetId = if (selectedStackedGroup == null) displayedPreset?.id else null,
                                                activeQuickTriggerPresetIds = state.activeQuickTriggerPresetIds,
                                                canDelete = treeNodes.size > 1,
                                                screenWidthPx = state.screenWidthPx,
                                                screenHeightPx = state.screenHeightPx,
                                                onSelectGroup = {
                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    selectedStackedGroup = entry.groupName
                                                },
                                                onSelectPreset = { id ->
                                                    selectedStackedGroup = null
                                                    callbacks.onSelectPreset(id)
                                                },
                                                onCollapseGroup = { collapseGroup(entry.groupName) },
                                                onExpandGroup = { expandGroup(entry.groupName, entry.presets) },
                                                onToggleQuickTrigger = { preset ->
                                                    if (preset.id in state.activeQuickTriggerPresetIds) {
                                                        callbacks.onHidePresetQuickTrigger(preset.id)
                                                    } else {
                                                        quickTriggerConfigPreset = preset
                                                    }
                                                },
                                                onRenamePreset = { preset -> renameTargetPreset = preset },
                                                onSetPresetGroup = { preset -> groupTargetPreset = preset },
                                                onExportPresetJson = { preset -> callbacks.onExportPresetJson(preset) },
                                                onDeletePreset = { preset -> callbacks.onDeletePreset(preset.id) },
                                                onRenameGroup = { quickRenameGroup = entry.groupName },
                                                onUngroup = {
                                                    updateCollapsedGroups(collapsedGroups - entry.groupName)
                                                    if (selectedStackedGroup == entry.groupName) selectedStackedGroup = null
                                                    callbacks.onDeletePresetGroup(entry.groupName)
                                                },
                                                modifier = Modifier.animateItem(
                                                    fadeInSpec = tween(220),
                                                    fadeOutSpec = tween(150),
                                                    placementSpec = spring(dampingRatio = 0.86f, stiffness = 320f)
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                        } else if (displayablePresets.isNotEmpty()) {
                            EmptyFilterPresetsCard(
                                hasQuery = searchQuery.isNotBlank(),
                                onReset = { searchQuery = "" },
                                modifier = Modifier.padding(top = 74.dp)
                            )
                        } else if (state.presets.isNotEmpty()) {
                            AllFrozenPresetsCard(modifier = Modifier.padding(top = 74.dp))
                        }
                    }

                    // Right column: search bar + smooth blur-morphing detail container
                    LazyColumn(
                        modifier = Modifier
                            .weight(0.64f)
                            .fillMaxHeight(),
                        contentPadding = PaddingValues(top = 74.dp, bottom = 84.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        item(key = "preset_detail_card") {
                            Column {
                                AnimatedVisibility(
                                    visible = searchExpanded,
                                    enter = fadeIn() + expandVertically(),
                                    exit = fadeOut() + shrinkVertically()
                                ) {
                                    PresetSearchField(
                                        query = searchQuery,
                                        onQueryChange = { searchQuery = it },
                                        onClear = { searchQuery = "" },
                                        modifier = Modifier.padding(bottom = 12.dp)
                                    )
                                }

                                detailPanelState?.let { panelState ->
                                    PresetDetailMorphCard(
                                        panelState = panelState,
                                        state = state,
                                        callbacks = callbacks,
                                        activePresetId = state.activePresetId,
                                        seamlessOutgoingStepIds = seamlessOutgoingStepIds,
                                        displayedPresetId = displayedPreset?.id,
                                        isLandscape = true,
                                        onSelectPreset = { id -> callbacks.onSelectPreset(id) },
                                        onExpandGroup = { gName, members -> expandGroup(gName, members) },
                                        onShowNewTargetDialog = { origin ->
                                            addTargetOrigin = origin
                                            showNewTargetDialog = true
                                        },
                                        onShowLoopCountDialog = { showLoopCountDialog = true },
                                        onShowSpeedDialog = { showSpeedDialog = true },
                                        onShowGroupDialog = { preset -> groupTargetPreset = preset },
                                        onEditTarget = { target, origin ->
                                            editTargetOrigin = origin
                                            editingTarget = target
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                StickyBlurredPageHeader(
                    title = "方案",
                    menuActions = menuActions,
                    trailingAction = headerSearchButton,
                    modifier = Modifier.align(Alignment.TopCenter)
                )
            }
        } else {
            Box(modifier = Modifier.fillMaxSize()) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = 68.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    item(key = "portrait_overview_block") {
                        Column {
                            AnimatedVisibility(
                                visible = searchExpanded,
                                enter = fadeIn() + expandVertically(),
                                exit = fadeOut() + shrinkVertically()
                            ) {
                                PresetSearchField(
                                    query = searchQuery,
                                    onQueryChange = { searchQuery = it },
                                    onClear = { searchQuery = "" },
                                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 6.dp)
                                )
                            }

                            if (deckEntries.isNotEmpty()) {
                                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                                    val horizontalPadding = 20.dp
                                    val itemGap = 10.dp
                                    val availableWidth = (maxWidth - horizontalPadding * 2).coerceAtLeast(240.dp)
                                    val cardWidth = if (maxWidth < 600.dp) {
                                        ((availableWidth - itemGap * 2) / 3f).coerceIn(96.dp, 136.dp)
                                    } else {
                                        136.dp
                                    }
                                    val cardHeight = 224.dp
                                    val rowState = rememberLazyListState()
                                    val snapFling = rememberSnapFlingBehavior(
                                        lazyListState = rowState,
                                        snapPosition = SnapPosition.Start
                                    )

                                    // Extra 6.dp vertical breathing room prevents clipping during mid-flight card fan arc
                                    LazyRow(
                                        state = rowState,
                                        flingBehavior = snapFling,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(cardHeight + 12.dp),
                                        contentPadding = PaddingValues(horizontal = horizontalPadding, vertical = 6.dp),
                                        horizontalArrangement = Arrangement.spacedBy(itemGap)
                                    ) {
                                        items(
                                            items = deckEntries,
                                            key = { entry -> entry.key }
                                        ) { entry ->
                                            when (entry) {
                                                is PresetDeckEntry.Single -> {
                                                    val preset = entry.preset
                                                    PresetSingleDeckCard(
                                                        entryKey = entry.key,
                                                        listState = rowState,
                                                        isVertical = false,
                                                        cardWidth = cardWidth,
                                                        cardHeight = cardHeight,
                                                        preset = preset,
                                                        allPresets = state.presets,
                                                        isSelected = selectedStackedGroup == null && preset.id == displayedPreset?.id,
                                                        hasQuickTrigger = preset.id in state.activeQuickTriggerPresetIds,
                                                        canDelete = treeNodes.size > 1,
                                                        screenWidthPx = state.screenWidthPx,
                                                        screenHeightPx = state.screenHeightPx,
                                                        onSelect = {
                                                            selectedStackedGroup = null
                                                            callbacks.onSelectPreset(preset.id)
                                                        },
                                                        onDoubleClick = {},
                                                        onToggleQuickTrigger = {
                                                            if (preset.id in state.activeQuickTriggerPresetIds) {
                                                                callbacks.onHidePresetQuickTrigger(preset.id)
                                                            } else {
                                                                quickTriggerConfigPreset = preset
                                                            }
                                                        },
                                                        onRename = { renameTargetPreset = preset },
                                                        onSetGroup = { groupTargetPreset = preset },
                                                        onExportJson = { callbacks.onExportPresetJson(preset) },
                                                        onDelete = { callbacks.onDeletePreset(preset.id) },
                                                        modifier = Modifier.animateItem(
                                                            fadeInSpec = tween(220),
                                                            fadeOutSpec = tween(150),
                                                            placementSpec = spring(dampingRatio = 0.86f, stiffness = 320f)
                                                        )
                                                    )
                                                }

                                                is PresetDeckEntry.Group -> {
                                                    PresetGroupDeckUnit(
                                                        entryKey = entry.key,
                                                        listState = rowState,
                                                        isVertical = false,
                                                        cardWidth = cardWidth,
                                                        cardHeight = cardHeight,
                                                        itemGap = itemGap,
                                                        groupName = entry.groupName,
                                                        groupPresets = entry.presets,
                                                        allPresets = state.presets,
                                                        activePresetId = displayedPreset?.id,
                                                        isCollapsed = entry.groupName in collapsedGroups,
                                                        isGroupSelected = entry.groupName == selectedStackedGroup,
                                                        selectedPresetId = if (selectedStackedGroup == null) displayedPreset?.id else null,
                                                        activeQuickTriggerPresetIds = state.activeQuickTriggerPresetIds,
                                                        canDelete = treeNodes.size > 1,
                                                        screenWidthPx = state.screenWidthPx,
                                                        screenHeightPx = state.screenHeightPx,
                                                        onSelectGroup = {
                                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                            selectedStackedGroup = entry.groupName
                                                        },
                                                        onSelectPreset = { id ->
                                                            selectedStackedGroup = null
                                                            callbacks.onSelectPreset(id)
                                                        },
                                                        onCollapseGroup = { collapseGroup(entry.groupName) },
                                                        onExpandGroup = { expandGroup(entry.groupName, entry.presets) },
                                                        onToggleQuickTrigger = { preset ->
                                                            if (preset.id in state.activeQuickTriggerPresetIds) {
                                                                callbacks.onHidePresetQuickTrigger(preset.id)
                                                            } else {
                                                                quickTriggerConfigPreset = preset
                                                            }
                                                        },
                                                        onRenamePreset = { preset -> renameTargetPreset = preset },
                                                        onSetPresetGroup = { preset -> groupTargetPreset = preset },
                                                        onExportPresetJson = { preset -> callbacks.onExportPresetJson(preset) },
                                                        onDeletePreset = { preset -> callbacks.onDeletePreset(preset.id) },
                                                        onRenameGroup = { quickRenameGroup = entry.groupName },
                                                        onUngroup = {
                                                            updateCollapsedGroups(collapsedGroups - entry.groupName)
                                                            if (selectedStackedGroup == entry.groupName) selectedStackedGroup = null
                                                            callbacks.onDeletePresetGroup(entry.groupName)
                                                        },
                                                        modifier = Modifier.animateItem(
                                                            fadeInSpec = tween(220),
                                                            fadeOutSpec = tween(150),
                                                            placementSpec = spring(dampingRatio = 0.86f, stiffness = 320f)
                                                        )
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            } else if (displayablePresets.isNotEmpty()) {
                                EmptyFilterPresetsCard(
                                    hasQuery = searchQuery.isNotBlank(),
                                    onReset = { searchQuery = "" },
                                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)
                                )
                            } else if (state.presets.isNotEmpty()) {
                                AllFrozenPresetsCard(
                                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }

                    detailPanelState?.let { panelState ->
                        item(key = "preset_detail_card") {
                            PresetDetailMorphCard(
                                panelState = panelState,
                                state = state,
                                callbacks = callbacks,
                                activePresetId = state.activePresetId,
                                seamlessOutgoingStepIds = seamlessOutgoingStepIds,
                                displayedPresetId = displayedPreset?.id,
                                isLandscape = false,
                                onSelectPreset = { id -> callbacks.onSelectPreset(id) },
                                onExpandGroup = { gName, members -> expandGroup(gName, members) },
                                onShowNewTargetDialog = { origin ->
                                    addTargetOrigin = origin
                                    showNewTargetDialog = true
                                },
                                onShowLoopCountDialog = { showLoopCountDialog = true },
                                onShowSpeedDialog = { showSpeedDialog = true },
                                onShowGroupDialog = { preset -> groupTargetPreset = preset },
                                onEditTarget = { target, origin ->
                                    editTargetOrigin = origin
                                    editingTarget = target
                                },
                                modifier = Modifier.padding(horizontal = 20.dp)
                            )
                        }
                    }

                    item { Spacer(Modifier.height(78.dp)) }
                }

                StickyBlurredPageHeader(
                    title = "方案",
                    menuActions = menuActions,
                    trailingAction = headerSearchButton,
                    modifier = Modifier.align(Alignment.TopCenter)
                )
            }
        }

        AnimatedVisibility(
            visible = fabMenuExpanded,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(150))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.28f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { fabMenuExpanded = false }
            )
        }

        PresetAddSpeedDial(
            expanded = fabMenuExpanded,
            onToggle = {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                fabMenuExpanded = !fabMenuExpanded
            },
            onRecord = {
                fabMenuExpanded = false
                callbacks.onStartMacroRecording()
            },
            onRawMacroRecord = {
                fabMenuExpanded = false
                callbacks.onStartRawMacroRecording()
            },
            onManual = {
                fabMenuExpanded = false
                showCreateDialog = true
            },
            onScript = {
                fabMenuExpanded = false
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val clip = cm?.primaryClip?.getItemAt(0)?.text?.toString().orEmpty().trim()
                scriptInitialText = if (
                    clip.contains("\"targets\"") ||
                    clip.startsWith("tap ") ||
                    clip.startsWith("hold ") ||
                    clip.startsWith("# name:")
                ) clip else ""
                showScriptDialog = true
            },
            modifier = Modifier.align(Alignment.BottomEnd)
        )
    }

    if (showCreateDialog) {
        PresetNameDialog(
            title = "手动新建方案",
            initialName = "方案 ${ClickConfigStore.nextMainPresetNumber(state.presets)}",
            confirmLabel = "创建",
            showCopySwitch = true,
            onDismiss = { showCreateDialog = false },
            onConfirm = { name, copyCurrent ->
                callbacks.onCreatePreset(name, copyCurrent)
            }
        )
    }

    if (showLoopCountDialog && displayedPreset != null) {
        var loopText by remember(displayedPreset.id, displayedPreset.presetLoopCount) {
            mutableStateOf(displayedPreset.presetLoopCount.toString())
        }
        val parsedLoop = loopText.toIntOrNull()?.coerceIn(0, ClickTarget.MAX_REPEAT_COUNT)
        val currentVal = parsedLoop ?: 0
        AlertDialog(
            onDismissRequest = { showLoopCountDialog = false },
            title = { Text("整套执行遍数", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(1 to "1遍", 3 to "3遍", 5 to "5遍", 10 to "10遍", 0 to "无限").forEach { (cnt, tag) ->
                            val picked = currentVal == cnt
                            Surface(
                                shape = CircleShape,
                                color = if (picked) cs.primary else cs.surfaceContainerHigh,
                                contentColor = if (picked) cs.onPrimary else cs.onSurfaceVariant,
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(CircleShape)
                                    .clickable { loopText = cnt.toString() }
                            ) {
                                Text(
                                    text = tag,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (picked) FontWeight.Bold else FontWeight.Medium,
                                    textAlign = TextAlign.Center,
                                    maxLines = 1,
                                    modifier = Modifier.padding(vertical = 8.dp)
                                )
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilledTonalIconButton(
                            onClick = {
                                loopText = (currentVal - 1).coerceAtLeast(0).toString()
                            },
                            modifier = Modifier.size(40.dp)
                        ) {
                            Text("−", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        }
                        OutlinedTextField(
                            value = loopText,
                            onValueChange = { raw -> loopText = raw.filter(Char::isDigit).take(4) },
                            label = { Text("自定义 (0=无限)") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                        FilledTonalIconButton(
                            onClick = {
                                loopText = (currentVal + 1).coerceAtMost(ClickTarget.MAX_REPEAT_COUNT).toString()
                            },
                            modifier = Modifier.size(40.dp)
                        ) {
                            Text("+", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        }
                    }
                    Text(
                        text = if (currentVal <= 0) "无限循环运行，直至手动停止" else "顺序跑完 $currentVal 遍后自动停止",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = parsedLoop != null,
                    onClick = {
                        callbacks.onSetPresetLoopCount(displayedPreset.id, parsedLoop ?: 0)
                        showLoopCountDialog = false
                    }
                ) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { showLoopCountDialog = false }) { Text("取消") }
            }
        )
    }

    if (showSpeedDialog && displayedPreset != null) {
        var pickedSpeed by remember(displayedPreset.id, displayedPreset.playbackSpeed) {
            mutableFloatStateOf(
                displayedPreset.playbackSpeed.coerceIn(
                    RawMacroCodec.MIN_SPEED_MULTIPLIER,
                    RawMacroCodec.MAX_SPEED_MULTIPLIER
                )
            )
        }
        val speedLabel = formatSpeedShort(pickedSpeed)
        val isNormalSpeed = abs(pickedSpeed - 1.0f) < 0.01f
        AlertDialog(
            onDismissRequest = { showSpeedDialog = false },
            title = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("播放倍速", fontWeight = FontWeight.SemiBold)
                    Surface(
                        shape = CircleShape,
                        color = if (isNormalSpeed) cs.surfaceContainerHigh else cs.primaryContainer,
                        contentColor = if (isNormalSpeed) cs.onSurfaceVariant else cs.onPrimaryContainer
                    ) {
                        Text(
                            text = speedLabel,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                        )
                    }
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val presetRows = listOf(
                        listOf(0.5f to "0.5x", 0.75f to "0.75x", 1.0f to "1x"),
                        listOf(1.25f to "1.25x", 1.5f to "1.5x", 2.0f to "2x")
                    )
                    presetRows.forEach { rowItems ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            rowItems.forEach { (spd, tag) ->
                                val picked = abs(pickedSpeed - spd) < 0.01f
                                Surface(
                                    shape = CircleShape,
                                    color = if (picked) cs.primary else cs.surfaceContainerHigh,
                                    contentColor = if (picked) cs.onPrimary else cs.onSurfaceVariant,
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(CircleShape)
                                        .clickable {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            pickedSpeed = spd
                                        }
                                ) {
                                    Text(
                                        text = tag,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (picked) FontWeight.Bold else FontWeight.Medium,
                                        textAlign = TextAlign.Center,
                                        maxLines = 1,
                                        modifier = Modifier.padding(vertical = 8.dp)
                                    )
                                }
                            }
                        }
                    }
                    ExpressiveSlider(
                        value = pickedSpeed,
                        valueRange = RawMacroCodec.MIN_SPEED_MULTIPLIER..RawMacroCodec.MAX_SPEED_MULTIPLIER,
                        onValueChange = { raw ->
                            val snapped = ((raw * 20f).roundToInt() / 20f).coerceIn(
                                RawMacroCodec.MIN_SPEED_MULTIPLIER,
                                RawMacroCodec.MAX_SPEED_MULTIPLIER
                            )
                            if (abs(snapped - pickedSpeed) >= 0.01f) {
                                if (abs(snapped - 1.0f) < 0.01f) {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                }
                                pickedSpeed = snapped
                            }
                        },
                        onValueChangeFinished = {},
                        floatingLabel = speedLabel
                    )
                    Text(
                        text = when {
                            isNormalSpeed -> "原速播放（1x），不改写步骤原始时长"
                            pickedSpeed > 1f -> "以 $speedLabel 加速运行（无损倍速，可随时切回 1x）"
                            else -> "以 $speedLabel 慢速运行（无损倍速，可随时切回 1x）"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isNormalSpeed) cs.onSurfaceVariant else cs.primary
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        callbacks.onApplyPresetSpeed(displayedPreset.id, pickedSpeed)
                        showSpeedDialog = false
                    }
                ) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { showSpeedDialog = false }) { Text("取消") }
            }
        )
    }

    groupTargetPreset?.let { preset ->
        var groupInput by remember(preset.id, preset.groupName) { mutableStateOf(preset.groupName) }
        AlertDialog(
            onDismissRequest = { groupTargetPreset = null },
            title = { Text("设置分组 · ${preset.name}", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = groupInput,
                        onValueChange = { groupInput = it.take(24) },
                        label = { Text("分组名称（留空为未分组）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (groupNames.isNotEmpty() || preset.groupName.isNotBlank()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            val ungroupedSel = groupInput.isBlank()
                            Surface(
                                shape = CircleShape,
                                color = if (ungroupedSel) cs.primary else cs.surfaceContainerHigh,
                                contentColor = if (ungroupedSel) cs.onPrimary else cs.onSurfaceVariant,
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .clickable { groupInput = "" }
                            ) {
                                Text(
                                    text = "未分组",
                                    style = MaterialTheme.typography.labelMedium,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                )
                            }
                            groupNames.forEach { g ->
                                val sel = groupInput.trim() == g
                                Surface(
                                    shape = CircleShape,
                                    color = if (sel) cs.primary else cs.surfaceContainerHigh,
                                    contentColor = if (sel) cs.onPrimary else cs.onSurfaceVariant,
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .clickable { groupInput = g }
                                ) {
                                    Text(
                                        text = g,
                                        style = MaterialTheme.typography.labelMedium,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        callbacks.onSetPresetGroup(preset.id, groupInput.trim())
                        groupTargetPreset = null
                    }
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { groupTargetPreset = null }) { Text("取消") }
            }
        )
    }

    if (showManageGroupsDialog) {
        var renamingGroup by remember { mutableStateOf<String?>(null) }
        var renameGroupText by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showManageGroupsDialog = false },
            title = { Text("管理方案分组", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (groupNames.isEmpty()) {
                        Text(
                            text = "暂无自定义分组。点击任意方案卡片右上角 ⋮ 选择「移至分组」即可创建。",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    } else {
                        groupNames.forEach { g ->
                            val count = displayablePresets.count { it.groupName == g }
                            if (renamingGroup == g) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    OutlinedTextField(
                                        value = renameGroupText,
                                        onValueChange = { renameGroupText = it.take(24) },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                    TextButton(
                                        enabled = renameGroupText.trim().isNotEmpty(),
                                        onClick = {
                                            val trimmed = renameGroupText.trim()
                                            callbacks.onRenamePresetGroup(g, trimmed)
                                            if (g in collapsedGroups) {
                                                updateCollapsedGroups((collapsedGroups - g) + trimmed)
                                            }
                                            if (selectedStackedGroup == g) selectedStackedGroup = trimmed
                                            renamingGroup = null
                                        }
                                    ) { Text("保存") }
                                }
                            } else {
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = cs.surfaceContainerHigh,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(g, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                            Text("$count 个方案", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                                        }
                                        IconButton(
                                            onClick = {
                                                renamingGroup = g
                                                renameGroupText = g
                                            },
                                            modifier = Modifier.size(34.dp)
                                        ) {
                                            Icon(Icons.Rounded.Edit, contentDescription = "重命名分组", modifier = Modifier.size(17.dp))
                                        }
                                        IconButton(
                                            onClick = {
                                                callbacks.onDeletePresetGroup(g)
                                                if (g in collapsedGroups) updateCollapsedGroups(collapsedGroups - g)
                                                if (selectedStackedGroup == g) selectedStackedGroup = null
                                            },
                                            modifier = Modifier.size(34.dp)
                                        ) {
                                            Icon(
                                                Icons.Rounded.Delete,
                                                contentDescription = "解散分组",
                                                tint = cs.error,
                                                modifier = Modifier.size(17.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = { showManageGroupsDialog = false }) { Text("完成") }
            }
        )
    }

    quickRenameGroup?.let { oldGroup ->
        var newGroupText by remember(oldGroup) { mutableStateOf(oldGroup) }
        AlertDialog(
            onDismissRequest = { quickRenameGroup = null },
            title = { Text("重命名分组", fontWeight = FontWeight.SemiBold) },
            text = {
                OutlinedTextField(
                    value = newGroupText,
                    onValueChange = { newGroupText = it.take(24) },
                    label = { Text("分组名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    enabled = newGroupText.trim().isNotEmpty(),
                    onClick = {
                        val trimmed = newGroupText.trim()
                        callbacks.onRenamePresetGroup(oldGroup, trimmed)
                        if (oldGroup in collapsedGroups) {
                            updateCollapsedGroups((collapsedGroups - oldGroup) + trimmed)
                        }
                        if (selectedStackedGroup == oldGroup) {
                            selectedStackedGroup = trimmed
                        }
                        quickRenameGroup = null
                    }
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { quickRenameGroup = null }) { Text("取消") }
            }
        )
    }

    if (showScriptDialog) {
        ScriptImportDialog(
            initialText = scriptInitialText,
            onDismiss = { showScriptDialog = false },
            onImport = { script ->
                callbacks.onImportPresetScript(script)
            }
        )
    }

    renameTargetPreset?.let { preset ->
        PresetNameDialog(
            title = "重命名方案",
            initialName = preset.name,
            confirmLabel = "保存",
            showCopySwitch = false,
            onDismiss = { renameTargetPreset = null },
            onConfirm = { newName, _ ->
                callbacks.onRenamePreset(preset.id, newName)
            }
        )
    }

    quickTriggerConfigPreset?.let { preset ->
        val initialCfg = remember(preset.id) {
            ClickConfigStore.loadQuickTriggerConfig(context, preset.id)
        }
        QuickTriggerConfigDialog(
            preset = preset,
            initialConfig = initialCfg,
            onDismiss = { quickTriggerConfigPreset = null },
            onConfirm = { config ->
                ClickConfigStore.saveQuickTriggerConfig(context, config)
                callbacks.onShowPresetQuickTrigger(config)
            }
        )
    }

    if (showBatchImportDialog) {
        ImportJsonDialog(
            initialText = batchImportInitialText,
            title = "批量导入 JSON",
            hintText = "粘贴导出的多方案 JSON 包或单方案 JSON 文本：",
            confirmLabel = "批量导入",
            onDismiss = { showBatchImportDialog = false },
            onImport = { json ->
                callbacks.onBatchImportPresetsJson(json)
            }
        )
    }

    if (showTreeFreezeDialog) {
        PresetTreeFreezeDialog(
            presets = state.presets,
            activePresetId = state.activePresetId,
            onDismiss = { showTreeFreezeDialog = false },
            onConfirm = { frozenIds ->
                callbacks.onApplyPresetFreezeStates(frozenIds)
            }
        )
    }

    if (showBatchDeleteDialog) {
        BatchDeletePresetsDialog(
            presets = state.presets,
            activePresetId = state.activePresetId,
            onDismiss = { showBatchDeleteDialog = false },
            onConfirm = { selectedIds ->
                callbacks.onBatchDeletePresets(selectedIds)
            }
        )
    }

    if (showNewTargetDialog && displayedPreset != null) {
        TargetEditDialog(
            initial = null,
            activePresetId = displayedPreset.id,
            executionMode = displayedPreset.executionMode,
            allPresets = state.presets,
            screenW = state.screenWidthPx,
            screenH = state.screenHeightPx,
            defaultIntervalMs = state.intervalMs,
            defaultPressMs = state.pressDurationMs,
            defaultJitter = state.microJitter,
            originRect = addTargetOrigin,
            onDismiss = { showNewTargetDialog = false },
            onSave = { x, y, intervalMs, pressMs, jitter, enabled, actionType, endX, endY, swipeDur, repeatCount, refPresetId, subDurationMs, triggerTargetZone ->
                callbacks.onSavePresetTarget(
                    null, x, y, intervalMs, pressMs, jitter, enabled,
                    actionType, endX, endY, swipeDur, repeatCount, refPresetId, subDurationMs, triggerTargetZone
                )
            }
        )
    }

    if (editingTarget != null && displayedPreset != null) {
        val target = editingTarget!!
        TargetEditDialog(
            initial = target,
            activePresetId = displayedPreset.id,
            executionMode = displayedPreset.executionMode,
            allPresets = state.presets,
            screenW = state.screenWidthPx,
            screenH = state.screenHeightPx,
            defaultIntervalMs = state.intervalMs,
            defaultPressMs = state.pressDurationMs,
            defaultJitter = state.microJitter,
            originRect = editTargetOrigin,
            onDismiss = { editingTarget = null },
            onSave = { x, y, intervalMs, pressMs, jitter, enabled, actionType, endX, endY, swipeDur, repeatCount, refPresetId, subDurationMs, triggerTargetZone ->
                callbacks.onSavePresetTarget(
                    target.id, x, y, intervalMs, pressMs, jitter, enabled,
                    actionType, endX, endY, swipeDur, repeatCount, refPresetId, subDurationMs, triggerTargetZone
                )
            }
        )
    }
}

@Composable
private fun AllFrozenPresetsCard(modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    ExpressiveCard(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "当前方案均已冻结",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "已冻结的方案不在主方案页展示；请点击右上角 ⋮ 菜单中的「冻结 / 解冻方案」解冻，或点击右下角新建方案。",
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun PresetSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier
) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        placeholder = { Text("搜索方案名称、分组或手势类型") },
        leadingIcon = {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
        },
        trailingIcon = if (query.isNotEmpty()) {
            {
                IconButton(onClick = onClear) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "清空",
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        } else {
            null
        },
        singleLine = true,
        shape = CircleShape,
        modifier = modifier.fillMaxWidth()
    )
}

@Composable
private fun EmptyFilterPresetsCard(
    hasQuery: Boolean,
    onReset: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    ExpressiveCard(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (hasQuery) "没有匹配的方案" else "暂无未冻结方案",
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onReset) {
                Text("查看全部", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun PresetDetailMorphCard(
    panelState: DetailPanelState,
    state: MainUiState,
    callbacks: MainScreenCallbacks,
    activePresetId: String,
    seamlessOutgoingStepIds: Set<Int>,
    displayedPresetId: String?,
    isLandscape: Boolean,
    onSelectPreset: (String) -> Unit,
    onExpandGroup: (String, List<ClickPreset>) -> Unit,
    onShowNewTargetDialog: (Rect?) -> Unit,
    onShowLoopCountDialog: () -> Unit,
    onShowSpeedDialog: () -> Unit,
    onShowGroupDialog: (ClickPreset) -> Unit,
    onEditTarget: (ClickTarget, Rect?) -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val cardSurfaceColor = cs.surfaceContainerLow

    // Single persistent ExpressiveCard keeps outer rounded frame rock-solid while height morphs
    // smoothly with critically-damped physics; inner content crossfades with optical blur + soft veil.
    ExpressiveCard(modifier = modifier) {
        AnimatedContent(
            targetState = panelState,
            contentKey = { it.transitionKey },
            contentAlignment = Alignment.TopCenter,
            transitionSpec = {
                val enter = fadeIn(
                    animationSpec = tween(
                        durationMillis = 250,
                        delayMillis = 45,
                        easing = FastOutSlowInEasing
                    )
                ) + scaleIn(
                    initialScale = 0.984f,
                    transformOrigin = TransformOrigin(0.5f, 0.14f),
                    animationSpec = tween(
                        durationMillis = 270,
                        delayMillis = 35,
                        easing = FastOutSlowInEasing
                    )
                )
                val exit = fadeOut(
                    animationSpec = tween(
                        durationMillis = 155,
                        easing = FastOutSlowInEasing
                    )
                ) + scaleOut(
                    targetScale = 0.986f,
                    transformOrigin = TransformOrigin(0.5f, 0.14f),
                    animationSpec = tween(
                        durationMillis = 155,
                        easing = FastOutSlowInEasing
                    )
                )
                (enter togetherWith exit).using(
                    SizeTransform(clip = true) { _, _ ->
                        spring(
                            dampingRatio = 0.96f,
                            stiffness = 340f
                        )
                    }
                )
            },
            label = "presetDetailMorph"
        ) { snapshot ->
            val blurRadius by transition.animateDp(
                transitionSpec = {
                    tween(durationMillis = 260, easing = FastOutSlowInEasing)
                },
                label = "detailOpticalBlur"
            ) { enterExit ->
                if (enterExit == EnterExitState.Visible) 0.dp else 9.dp
            }
            val veilAlpha by transition.animateFloat(
                transitionSpec = {
                    tween(durationMillis = 230, easing = FastOutSlowInEasing)
                },
                label = "detailVeilAlpha"
            ) { enterExit ->
                if (enterExit == EnterExitState.Visible) 0f else 0.36f
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && blurRadius > 0.25.dp) {
                            Modifier.blur(blurRadius, edgeTreatment = BlurredEdgeTreatment.Unbounded)
                        } else {
                            Modifier
                        }
                    )
                    .drawWithContent {
                        drawContent()
                        if (veilAlpha > 0.005f) {
                            drawRect(color = cardSurfaceColor.copy(alpha = veilAlpha))
                        }
                    }
            ) {
                when (snapshot) {
                    is DetailPanelState.Group -> {
                        GroupDetailContent(
                            groupName = snapshot.groupName,
                            presets = snapshot.presets,
                            activePresetId = activePresetId,
                            onSelectPreset = onSelectPreset,
                            onExpandGroup = { onExpandGroup(snapshot.groupName, snapshot.presets) }
                        )
                    }

                    is DetailPanelState.Preset -> {
                        val preset = snapshot.preset
                        PresetDetailContent(
                            activePreset = preset,
                            state = state,
                            callbacks = callbacks,
                            seamlessOutgoingStepIds = if (preset.id == displayedPresetId) {
                                seamlessOutgoingStepIds
                            } else {
                                emptySet()
                            },
                            isLandscape = isLandscape,
                            onShowNewTargetDialog = onShowNewTargetDialog,
                            onShowLoopCountDialog = onShowLoopCountDialog,
                            onShowSpeedDialog = onShowSpeedDialog,
                            onShowGroupDialog = { onShowGroupDialog(preset) },
                            onEditTarget = onEditTarget
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupDetailContent(
    groupName: String,
    presets: List<ClickPreset>,
    activePresetId: String,
    onSelectPreset: (String) -> Unit,
    onExpandGroup: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_layers),
                    contentDescription = null,
                    tint = cs.primary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = groupName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Surface(
                    shape = CircleShape,
                    color = cs.surfaceContainerHigh,
                    contentColor = cs.onSurfaceVariant
                ) {
                    Text(
                        text = "${presets.size}个方案",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
            }
            FilledTonalButton(
                onClick = onExpandGroup,
                shape = CircleShape,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                modifier = Modifier.height(34.dp)
            ) {
                Text("展开", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val lastIdx = presets.lastIndex
            presets.forEachIndexed { idx, preset ->
                key(preset.id) {
                    GroupPresetRowCard(
                        index = idx + 1,
                        preset = preset,
                        isSelected = preset.id == activePresetId,
                        isFirst = idx == 0,
                        isLast = idx == lastIdx,
                        onSelect = { onSelectPreset(preset.id) }
                    )
                }
            }
        }
    }
}

@Composable
private fun GroupPresetRowCard(
    index: Int,
    preset: ClickPreset,
    isSelected: Boolean,
    isFirst: Boolean,
    isLast: Boolean,
    onSelect: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    val topCorner by animateDpAsState(
        targetValue = if (isSelected || isFirst) 20.dp else 4.dp,
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 480f),
        label = "groupRowTopCorner"
    )
    val bottomCorner by animateDpAsState(
        targetValue = if (isSelected || isLast) 20.dp else 4.dp,
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 480f),
        label = "groupRowBottomCorner"
    )
    val cardBg by animateColorAsState(
        targetValue = if (isSelected) cs.secondaryContainer else cs.surfaceContainer,
        animationSpec = tween(200),
        label = "groupRowBg"
    )
    val badgeBg by animateColorAsState(
        targetValue = if (isSelected) cs.primary else cs.surfaceContainerHighest,
        animationSpec = tween(200),
        label = "groupRowBadgeBg"
    )
    val badgeFg by animateColorAsState(
        targetValue = if (isSelected) cs.onPrimary else cs.onSurfaceVariant,
        animationSpec = tween(200),
        label = "groupRowBadgeFg"
    )
    val cardPath = remember { Path() }
    val rawSummary = remember(preset.isRawMacro, preset.rawMacroJson) {
        if (preset.isRawMacro) RawMacroCodec.summarize(preset.rawMacroJson) else null
    }
    val subtitle = remember(preset, rawSummary) {
        val speedStr = if (abs(preset.playbackSpeed - 1.0f) > 0.01f) {
            " · ${formatSpeedShort(preset.playbackSpeed)}"
        } else ""
        when {
            preset.isRawMacro -> {
                val dur = rawSummary?.let { " · ${formatMsShort(it.totalDurationMs)}" }.orEmpty()
                val loopStr = if (preset.presetLoopCount <= 0) " · 无限" else " · ${preset.presetLoopCount}遍"
                "原始录宏$dur$loopStr$speedStr"
            }
            preset.executionMode == ExecutionMode.SEQUENTIAL -> {
                val loopStr = if (preset.presetLoopCount <= 0) " · 无限" else " · ${preset.presetLoopCount}遍"
                "顺序 · ${preset.targets.size} 步$loopStr$speedStr"
            }
            else -> "并发 · ${preset.targets.size} 步"
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .drawWithContent {
                val maxR = minOf(size.width, size.height) * 0.5f
                val topR = topCorner.toPx().coerceIn(0f, maxR)
                val bottomR = bottomCorner.toPx().coerceIn(0f, maxR)
                cardPath.reset()
                cardPath.addRoundRect(
                    RoundRect(
                        left = 0f,
                        top = 0f,
                        right = size.width,
                        bottom = size.height,
                        topLeftCornerRadius = CornerRadius(topR, topR),
                        topRightCornerRadius = CornerRadius(topR, topR),
                        bottomLeftCornerRadius = CornerRadius(bottomR, bottomR),
                        bottomRightCornerRadius = CornerRadius(bottomR, bottomR)
                    )
                )
                clipPath(cardPath) {
                    drawRect(color = cardBg)
                    this@drawWithContent.drawContent()
                }
            }
            .clickable {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onSelect()
            }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Surface(
                shape = CircleShape,
                color = badgeBg,
                modifier = Modifier.size(32.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (isSelected) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = "已选中",
                            tint = badgeFg,
                            modifier = Modifier.size(16.dp)
                        )
                    } else {
                        Text(
                            text = "$index",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = badgeFg
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Icon(
                        painter = painterResource(
                            when {
                                preset.isRawMacro -> R.drawable.ic_layers
                                preset.executionMode == ExecutionMode.SEQUENTIAL -> R.drawable.ic_mode_sequential
                                else -> R.drawable.ic_mode_concurrent
                            }
                        ),
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = if (isSelected) cs.primary else cs.onSurfaceVariant
                    )
                    if (preset.isFrozen) {
                        Icon(
                            painter = painterResource(R.drawable.ic_snowflake),
                            contentDescription = "已冻结",
                            modifier = Modifier.size(13.dp),
                            tint = cs.primary
                        )
                    }
                    Text(
                        text = preset.name,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = 14.sp,
                            lineHeight = 16.sp
                        ),
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                        color = if (isSelected) cs.onSecondaryContainer else cs.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 11.sp,
                        lineHeight = 13.sp
                    ),
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            AnimatedVisibility(
                visible = isSelected,
                enter = fadeIn(tween(150)) + scaleIn(initialScale = 0.85f, animationSpec = tween(180)),
                exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.85f, animationSpec = tween(120))
            ) {
                Surface(
                    shape = CircleShape,
                    color = cs.primary,
                    contentColor = cs.onPrimary
                ) {
                    Text(
                        text = "当前",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                    )
                }
            }
        }
    }
}

/**
 * Adaptive elastic mode bar:
 * - CONCURRENT selected: [并发] and [顺序] split the row evenly.
 * - SEQUENTIAL selected: [并发] compresses smoothly down to an icon-only capsule (dropping "并发"),
 *   [顺序] preserves its length and glides left seamlessly, and two identical-size, identical-gray
 *   capsules [循环] and [倍速] expand smoothly into the freed space on the right.
 */
@Composable
private fun PresetModeControlBar(
    executionMode: ExecutionMode,
    isRawMacro: Boolean,
    isLandscape: Boolean,
    rawDurationLabel: String,
    onSelectMode: (ExecutionMode) -> Unit,
    onLoopClick: () -> Unit,
    onSpeedClick: () -> Unit,
    modifier: Modifier = Modifier,
    height: Dp = 38.dp
) {
    val cs = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    val unifiedPillWidth = 62.dp

    if (isRawMacro) {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .height(height),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = CircleShape,
                color = cs.surfaceContainerHigh,
                contentColor = cs.onSurfaceVariant,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            ) {
                Box(
                    contentAlignment = Alignment.CenterStart,
                    modifier = Modifier.padding(horizontal = 12.dp)
                ) {
                    Text(
                        text = rawDurationLabel,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            GrayActionPill(
                label = "循环",
                onClick = onLoopClick,
                modifier = Modifier
                    .width(unifiedPillWidth)
                    .fillMaxHeight()
            )
            GrayActionPill(
                label = "倍速",
                onClick = onSpeedClick,
                modifier = Modifier
                    .width(unifiedPillWidth)
                    .fillMaxHeight()
            )
        }
        return
    }

    val isConc = executionMode == ExecutionMode.CONCURRENT
    val isSeq = executionMode == ExecutionMode.SEQUENTIAL

    val seqProgress by animateFloatAsState(
        targetValue = if (isSeq) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.82f, stiffness = 360f),
        label = "presetModeSeqProgress"
    )
    val p = seqProgress.coerceIn(0f, 1f)
    // In landscape, keep [并发] fully labeled (do not shrink to icon-only); in portrait, smoothly drop "并发"
    val concLabelFactor = if (isLandscape) 1f else (1f - p / 0.45f).coerceIn(0f, 1f)
    val pillContainerAlpha = (p / 0.30f).coerceIn(0f, 1f)
    val pillTextAlpha = ((p - 0.36f) / 0.44f).coerceIn(0f, 1f)

    val concInteraction = remember { MutableInteractionSource() }
    val seqInteraction = remember { MutableInteractionSource() }
    val concPressed by concInteraction.collectIsPressedAsState()
    val seqPressed by seqInteraction.collectIsPressedAsState()

    val concPressScale by animateFloatAsState(
        targetValue = if (concPressed) 0.96f else 1f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 560f),
        label = "concPressScale"
    )
    val seqPressScale by animateFloatAsState(
        targetValue = if (seqPressed) 0.96f else 1f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 560f),
        label = "seqPressScale"
    )

    val maxCorner = height / 2
    val concInnerCorner by animateDpAsState(
        targetValue = when {
            isConc -> maxCorner
            concPressed -> (maxCorner * 0.65f).coerceAtMost(14.dp)
            else -> 8.dp.coerceAtMost(maxCorner)
        },
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 440f),
        label = "concInnerCorner"
    )
    val seqInnerCorner by animateDpAsState(
        targetValue = when {
            isSeq -> maxCorner
            seqPressed -> (maxCorner * 0.65f).coerceAtMost(14.dp)
            else -> 8.dp.coerceAtMost(maxCorner)
        },
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 440f),
        label = "seqInnerCorner"
    )
    val concBg by animateColorAsState(
        targetValue = if (isConc) cs.primary else cs.secondaryContainer,
        animationSpec = tween(durationMillis = 180),
        label = "concBg"
    )
    val concFg by animateColorAsState(
        targetValue = if (isConc) cs.onPrimary else cs.onSecondaryContainer,
        animationSpec = tween(durationMillis = 180),
        label = "concFg"
    )
    val seqBg by animateColorAsState(
        targetValue = if (isSeq) cs.primary else cs.secondaryContainer,
        animationSpec = tween(durationMillis = 180),
        label = "seqBg"
    )
    val seqFg by animateColorAsState(
        targetValue = if (isSeq) cs.onPrimary else cs.onSecondaryContainer,
        animationSpec = tween(durationMillis = 180),
        label = "seqFg"
    )
    val concPath = remember { Path() }
    val seqPath = remember { Path() }

    Layout(
        modifier = modifier
            .fillMaxWidth()
            .height(height),
        content = {
            // Child 0: 并发 (compresses smoothly to icon-only capsule when 顺序 is selected)
            Box(
                modifier = Modifier
                    .graphicsLayer {
                        scaleX = concPressScale
                        scaleY = concPressScale
                    }
                    .drawWithContent {
                        val maxR = minOf(size.width, size.height) * 0.5f
                        val startR = maxCorner.toPx().coerceIn(0f, maxR)
                        val endR = (if (isConc) maxCorner else concInnerCorner)
                            .toPx()
                            .coerceIn(0f, maxR)
                        val isRtl = layoutDirection == LayoutDirection.Rtl
                        val leftR = if (isRtl) endR else startR
                        val rightR = if (isRtl) startR else endR
                        concPath.reset()
                        concPath.addRoundRect(
                            RoundRect(
                                left = 0f,
                                top = 0f,
                                right = size.width,
                                bottom = size.height,
                                topLeftCornerRadius = CornerRadius(leftR, leftR),
                                bottomLeftCornerRadius = CornerRadius(leftR, leftR),
                                topRightCornerRadius = CornerRadius(rightR, rightR),
                                bottomRightCornerRadius = CornerRadius(rightR, rightR)
                            )
                        )
                        clipPath(concPath) {
                            drawRect(color = concBg)
                            this@drawWithContent.drawContent()
                        }
                    }
                    .clickable(
                        interactionSource = concInteraction,
                        indication = null
                    ) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelectMode(ExecutionMode.CONCURRENT)
                    },
                contentAlignment = Alignment.Center
            ) {
                Layout(
                    content = {
                        Icon(
                            painter = painterResource(R.drawable.ic_mode_concurrent),
                            contentDescription = "并发",
                            tint = concFg,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "并发",
                            color = concFg,
                            fontSize = 12.5.sp,
                            fontWeight = if (isConc) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.graphicsLayer { alpha = concLabelFactor }
                        )
                    }
                ) { measurables, childConstraints ->
                    val loose = childConstraints.copy(minWidth = 0, minHeight = 0)
                    val iconP = measurables[0].measure(loose)
                    val textP = measurables[1].measure(loose.copy(maxWidth = Constraints.Infinity))
                    val gapPx = (4.dp.toPx() * concLabelFactor).roundToInt()
                    val textAllocW = (textP.width * concLabelFactor).roundToInt()
                    val contentW = (iconP.width + gapPx + textAllocW).coerceAtMost(childConstraints.maxWidth)
                    val contentH = maxOf(iconP.height, textP.height)
                    layout(contentW, contentH) {
                        iconP.placeRelative(0, (contentH - iconP.height) / 2)
                        if (concLabelFactor > 0.02f) {
                            textP.placeRelative(iconP.width + gapPx, (contentH - textP.height) / 2)
                        }
                    }
                }
            }

            // Child 1: 顺序 (preserves its full half-width while gliding smoothly left)
            Box(
                modifier = Modifier
                    .graphicsLayer {
                        scaleX = seqPressScale
                        scaleY = seqPressScale
                    }
                    .drawBehind {
                        val maxR = minOf(size.width, size.height) * 0.5f
                        val startR = (if (isSeq) maxCorner else seqInnerCorner)
                            .toPx()
                            .coerceIn(0f, maxR)
                        val endR = maxCorner.toPx().coerceIn(0f, maxR)
                        val isRtl = layoutDirection == LayoutDirection.Rtl
                        val leftR = if (isRtl) endR else startR
                        val rightR = if (isRtl) startR else endR
                        seqPath.reset()
                        seqPath.addRoundRect(
                            RoundRect(
                                left = 0f,
                                top = 0f,
                                right = size.width,
                                bottom = size.height,
                                topLeftCornerRadius = CornerRadius(leftR, leftR),
                                bottomLeftCornerRadius = CornerRadius(leftR, leftR),
                                topRightCornerRadius = CornerRadius(rightR, rightR),
                                bottomRightCornerRadius = CornerRadius(rightR, rightR)
                            )
                        )
                        drawPath(path = seqPath, color = seqBg)
                    }
                    .clickable(
                        interactionSource = seqInteraction,
                        indication = null
                    ) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelectMode(ExecutionMode.SEQUENTIAL)
                    },
                contentAlignment = Alignment.Center
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_mode_sequential),
                        contentDescription = null,
                        tint = seqFg,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "顺序",
                        color = seqFg,
                        fontSize = 12.5.sp,
                        fontWeight = if (isSeq) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // Child 2: 循环 (gray, identical size & color as 倍速)
            GrayActionPill(
                label = "循环",
                onClick = onLoopClick,
                containerAlpha = pillContainerAlpha,
                textAlpha = pillTextAlpha,
                enabled = p > 0.5f
            )

            // Child 3: 倍速 (gray, identical size & color as 循环)
            GrayActionPill(
                label = "倍速",
                onClick = onSpeedClick,
                containerAlpha = pillContainerAlpha,
                textAlpha = pillTextAlpha,
                enabled = p > 0.5f
            )
        }
    ) { measurables, constraints ->
        val totalW = constraints.maxWidth
        val hPx = height.roundToPx()
        val innerGapPx = 2.dp.roundToPx()
        val pillGapPx = 5.dp.roundToPx()
        val unifiedPillPx = unifiedPillWidth.roundToPx()
        val minPillPx = 46.dp.roundToPx()
        val halfW = ((totalW - innerGapPx) / 2f).coerceAtLeast(42.dp.toPx())

        val concTargetW: Float
        val seqTargetW: Float
        if (isLandscape) {
            val minLabeledConcPx = 82.dp.toPx().coerceAtMost(halfW)
            val targetPillsTotal = (unifiedPillPx * 2 + pillGapPx * 2).toFloat()
            val maxSeqForPills = (totalW - innerGapPx - minLabeledConcPx - targetPillsTotal)
            seqTargetW = minOf(halfW, maxSeqForPills).coerceAtLeast(72.dp.toPx().coerceAtMost(halfW))
            concTargetW = (totalW - innerGapPx - seqTargetW - targetPillsTotal)
                .coerceIn(minLabeledConcPx, halfW)
        } else {
            val compactConcPx = 42.dp.toPx().coerceAtMost((totalW / 3f).coerceAtLeast(32f))
            concTargetW = compactConcPx
            val maxPillsTotal = (unifiedPillPx * 2 + pillGapPx * 2).toFloat()
            val minPillsTotal = (minPillPx * 2 + pillGapPx * 2).toFloat()
            val freedAtHalf = totalW - innerGapPx - compactConcPx - halfW
            seqTargetW = if (freedAtHalf > maxPillsTotal) {
                // On wider portrait screens (e.g. vertical tablet), cap [循环]/[倍速] to unifiedPillWidth
                (totalW - innerGapPx - compactConcPx - maxPillsTotal).coerceAtLeast(halfW)
            } else {
                minOf(halfW, totalW - innerGapPx - compactConcPx - minPillsTotal)
                    .coerceAtLeast(72.dp.toPx().coerceAtMost(halfW))
            }
        }

        val concW = (halfW + (concTargetW - halfW) * p).roundToInt().coerceIn(32, totalW)
        val seqW = if (p <= 0.001f) {
            (totalW - concW - innerGapPx).coerceAtLeast(1)
        } else {
            (halfW + (seqTargetW - halfW) * p).roundToInt()
                .coerceIn(1, (totalW - concW - innerGapPx).coerceAtLeast(1))
        }
        val animatedPillGapPx = (pillGapPx * p).roundToInt()
        val availForPills = if (p <= 0.001f) {
            0
        } else {
            (totalW - concW - innerGapPx - seqW - animatedPillGapPx * 2).coerceAtLeast(0)
        }
        val loopW = availForPills / 2
        val speedW = availForPills - loopW

        val concP = measurables[0].measure(Constraints.fixed(concW, hPx))
        val seqP = measurables[1].measure(Constraints.fixed(seqW, hPx))
        val loopP = if (loopW > 1) measurables[2].measure(Constraints.fixed(loopW, hPx)) else null
        val speedP = if (speedW > 1) measurables[3].measure(Constraints.fixed(speedW, hPx)) else null

        layout(totalW, hPx) {
            var x = 0
            concP.placeRelative(x, 0)
            x += concW + innerGapPx
            seqP.placeRelative(x, 0)
            x += seqW + animatedPillGapPx
            if (loopP != null) {
                loopP.placeRelative(x, 0)
                x += loopW + animatedPillGapPx
            }
            speedP?.placeRelative(x, 0)
        }
    }
}

@Composable
private fun GrayActionPill(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    containerAlpha: Float = 1f,
    textAlpha: Float = 1f,
    enabled: Boolean = true
) {
    val cs = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (isPressed) 0.95f else 1f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 560f),
        label = "grayPillPress_$label"
    )
    Box(
        modifier = modifier
            .graphicsLayer {
                alpha = containerAlpha
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(CircleShape)
            .background(cs.surfaceContainerHigh)
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null
            ) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = cs.onSurfaceVariant,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.graphicsLayer { alpha = textAlpha }
        )
    }
}

@Composable
private fun PresetDetailContent(
    activePreset: ClickPreset,
    state: MainUiState,
    callbacks: MainScreenCallbacks,
    seamlessOutgoingStepIds: Set<Int>,
    isLandscape: Boolean,
    onShowNewTargetDialog: (Rect?) -> Unit,
    onShowLoopCountDialog: () -> Unit,
    onShowSpeedDialog: () -> Unit,
    onShowGroupDialog: () -> Unit,
    onEditTarget: (ClickTarget, Rect?) -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    var addBtnRect by remember { mutableStateOf<Rect?>(null) }
    val rawSummary = remember(activePreset.isRawMacro, activePreset.rawMacroJson) {
        if (activePreset.isRawMacro) RawMacroCodec.summarize(activePreset.rawMacroJson) else null
    }
    val rawSpeedSuffix = if (abs(activePreset.playbackSpeed - 1.0f) > 0.01f) {
        " · ${formatSpeedShort(activePreset.playbackSpeed)}"
    } else ""
    val rawDurationLabel = if (rawSummary != null) {
        "原始录宏 · ${formatMsShort(rawSummary.totalDurationMs)}$rawSpeedSuffix"
    } else {
        "原始录宏$rawSpeedSuffix"
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = activePreset.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (activePreset.groupName.isNotBlank()) {
                        Surface(
                            shape = CircleShape,
                            color = cs.tertiaryContainer,
                            contentColor = cs.onTertiaryContainer,
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable(onClick = onShowGroupDialog)
                        ) {
                            Text(
                                text = activePreset.groupName,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .widthIn(max = 86.dp)
                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                if (!activePreset.isRawMacro) {
                    FilledTonalButton(
                        onClick = { onShowNewTargetDialog(addBtnRect) },
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier
                            .height(34.dp)
                            .captureOriginRect { addBtnRect = it }
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(3.dp))
                        Text("添加", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            PresetModeControlBar(
                executionMode = activePreset.executionMode,
                isRawMacro = activePreset.isRawMacro,
                isLandscape = isLandscape,
                rawDurationLabel = rawDurationLabel,
                onSelectMode = { mode -> callbacks.onSetPresetExecutionMode(activePreset.id, mode) },
                onLoopClick = onShowLoopCountDialog,
                onSpeedClick = onShowSpeedDialog,
                height = 38.dp
            )

            if (activePreset.isRawMacro) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = cs.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "原始触控宏（不转译步骤）",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = cs.onSurface
                        )
                        Text(
                            text = if (rawSummary != null) {
                                "完整保留 ${rawSummary.strokeCount} 笔触控与 ${rawSummary.pointCount} 个采样点（基准分辨率 ${rawSummary.screenW}×${rawSummary.screenH}），播放时按原始时序与轨迹 1:1 复现。"
                            } else {
                                "播放时按原始触控时序与轨迹 1:1 复现。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }
                }
            } else if (activePreset.targets.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = cs.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "暂无步骤，点击右上角「+ 添加」配置手势或子方案",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    val isConcurrent = activePreset.executionMode == ExecutionMode.CONCURRENT
                    val lastIdx = activePreset.targets.lastIndex
                    activePreset.targets.forEachIndexed { idx, target ->
                        key(target.id) {
                            TargetRowCard(
                                target = target,
                                allPresets = state.presets,
                                isConcurrent = isConcurrent,
                                hasSeamlessHandoff = target.id in seamlessOutgoingStepIds,
                                isFirst = idx == 0,
                                isLast = idx == lastIdx,
                                onToggle = { enabled ->
                                    callbacks.onTogglePresetTargetEnabled(target.id, enabled)
                                },
                                onEdit = { origin -> onEditTarget(target, origin) },
                                onDelete = { callbacks.onDeletePresetTarget(target.id) }
                            )
                        }
                    }
                }
            }
    }
}

/**
 * Single ungrouped preset deck card supporting both portrait horizontal LazyRow
 * and landscape vertical LazyColumn with smooth M3 edge-squish pill masking.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PresetSingleDeckCard(
    entryKey: String,
    listState: LazyListState,
    isVertical: Boolean,
    cardWidth: Dp,
    cardHeight: Dp,
    preset: ClickPreset,
    allPresets: List<ClickPreset>,
    isSelected: Boolean,
    hasQuickTrigger: Boolean,
    canDelete: Boolean,
    screenWidthPx: Int,
    screenHeightPx: Int,
    onSelect: () -> Unit,
    onDoubleClick: () -> Unit,
    onToggleQuickTrigger: () -> Unit,
    onRename: () -> Unit,
    onSetGroup: () -> Unit,
    onExportJson: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val cardBg by animateColorAsState(
        targetValue = if (isSelected) cs.secondaryContainer else cs.surfaceContainerHigh,
        animationSpec = tween(220),
        label = "presetSingleCardBg"
    )
    val cornerRadius by animateDpAsState(
        targetValue = if (isSelected) 30.dp else 18.dp,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 420f),
        label = "presetSingleCorner"
    )
    val shape = SmoothRoundedCornerShape(cornerRadius)

    val fadeModifier = Modifier.graphicsLayer {
        val info = listState.layoutInfo
        val itemInfo = info.visibleItemsInfo.firstOrNull { it.key == entryKey }
        val vpSize = if (isVertical) info.viewportSize.height else info.viewportSize.width
        val visFrac = if (itemInfo != null && itemInfo.size > 4 && vpSize > 0) {
            val vpStart = info.viewportStartOffset
            val vpEnd = info.viewportEndOffset
            val start = itemInfo.offset
            val end = start + itemInfo.size
            val visible = (minOf(end, vpEnd) - maxOf(start, vpStart)).coerceAtLeast(0)
            (visible.toFloat() / itemInfo.size.toFloat()).coerceIn(0f, 1f)
        } else {
            1f
        }
        alpha = ((visFrac - 0.60f) / 0.20f).coerceIn(0f, 1f)
    }

    val outerModifier = if (isVertical) {
        modifier
            .fillMaxWidth()
            .height(cardHeight)
    } else {
        modifier
            .width(cardWidth)
            .height(cardHeight)
    }

    Box(modifier = outerModifier) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .layout { measurable, constraints ->
                    val info = listState.layoutInfo
                    val itemInfo = info.visibleItemsInfo.firstOrNull { it.key == entryKey }
                    val minPillPx = 44.dp.roundToPx()
                    if (isVertical) {
                        val fullH = constraints.maxHeight
                        val minH = minPillPx.coerceAtMost(fullH)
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
                    } else {
                        val fullW = constraints.maxWidth
                        val minW = minPillPx.coerceAtMost(fullW)
                        val targetW: Int
                        val xOffset: Int
                        if (itemInfo == null || info.viewportSize.width <= 0) {
                            targetW = fullW
                            xOffset = 0
                        } else {
                            val vpStart = info.viewportStartOffset
                            val vpEnd = info.viewportEndOffset
                            val left = itemInfo.offset
                            val right = left + itemInfo.size
                            if (left < vpStart) {
                                val visible = (right - vpStart).coerceIn(minW, fullW)
                                targetW = visible
                                xOffset = fullW - visible
                            } else if (right > vpEnd) {
                                val visible = (vpEnd - left).coerceIn(minW, fullW)
                                targetW = visible
                                xOffset = 0
                            } else {
                                targetW = fullW
                                xOffset = 0
                            }
                        }
                        val placeable = measurable.measure(
                            constraints.copy(minWidth = targetW, maxWidth = targetW)
                        )
                        layout(fullW, placeable.height) {
                            placeable.placeRelative(xOffset, 0)
                        }
                    }
                }
                .clip(shape)
                .background(cardBg)
                .clickable(onClick = onSelect)
        ) {
            PresetCardOverlayContent(
                preset = preset,
                allPresets = allPresets,
                isSelected = isSelected,
                cardCornerRadius = cornerRadius,
                hasQuickTrigger = hasQuickTrigger,
                canDelete = canDelete,
                screenWidthPx = screenWidthPx,
                screenHeightPx = screenHeightPx,
                fadeModifier = fadeModifier,
                onToggleQuickTrigger = onToggleQuickTrigger,
                onRename = onRename,
                onSetGroup = onSetGroup,
                onExportJson = onExportJson,
                onDelete = onDelete
            )
        }
    }
}

/**
 * Continuous physical card-stack group container (inspired by Framer Motion / iOS spring stacks):
 * - Portrait (`isVertical = false`): horizontal left-right stacking — lead card anchors full-height
 *   on the left while back cards peek out to the right with stepped vertical scale; expanding deals
 *   cards rightward with graduated per-card springs, subtle hand-fan rotation, and smooth neighbor glide.
 * - Landscape (`isVertical = true`): vertical top-down stacking — lead card anchors full-width at the
 *   bottom while back cards peek above; expanding deals cards smoothly along the vertical rail.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PresetGroupDeckUnit(
    entryKey: String,
    listState: LazyListState,
    isVertical: Boolean,
    cardWidth: Dp,
    cardHeight: Dp,
    itemGap: Dp,
    groupName: String,
    groupPresets: List<ClickPreset>,
    allPresets: List<ClickPreset>,
    activePresetId: String?,
    isCollapsed: Boolean,
    isGroupSelected: Boolean,
    selectedPresetId: String?,
    activeQuickTriggerPresetIds: Set<String>,
    canDelete: Boolean,
    screenWidthPx: Int,
    screenHeightPx: Int,
    onSelectGroup: () -> Unit,
    onSelectPreset: (String) -> Unit,
    onCollapseGroup: () -> Unit,
    onExpandGroup: () -> Unit,
    onToggleQuickTrigger: (ClickPreset) -> Unit,
    onRenamePreset: (ClickPreset) -> Unit,
    onSetPresetGroup: (ClickPreset) -> Unit,
    onExportPresetJson: (ClickPreset) -> Unit,
    onDeletePreset: (ClickPreset) -> Unit,
    onRenameGroup: () -> Unit,
    onUngroup: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val count = groupPresets.size
    if (count == 0) return

    val leadIdx = remember(groupPresets, activePresetId) {
        groupPresets.indexOfFirst { it.id == activePresetId }.coerceAtLeast(0)
    }
    val depthByIndex = remember(count, leadIdx) {
        IntArray(count).also { arr ->
            arr[leadIdx] = 0
            var d = 1
            for (i in 0 until count) {
                if (i != leadIdx) {
                    arr[i] = d++
                }
            }
        }
    }
    val allGroupFrozen = remember(groupPresets) {
        groupPresets.all { it.isFrozen }
    }

    val containerProgressRaw by animateFloatAsState(
        targetValue = if (isCollapsed) 0f else 1f,
        animationSpec = spring(
            dampingRatio = 0.88f,
            stiffness = 290f,
            visibilityThreshold = 0.001f
        ),
        label = "deckGroupContainer_$groupName"
    )
    val containerP = containerProgressRaw.coerceIn(0f, 1f)

    val cardWidthPx = with(density) { cardWidth.toPx() }
    val cardHeightPx = with(density) { cardHeight.toPx() }
    val gapPx = with(density) { itemGap.toPx() }
    val visibleBackLayers = (count - 1).coerceAtMost(2)
    val peekStepPx = with(density) { 7.dp.toPx() }
    val frontInsetPx = visibleBackLayers * peekStepPx

    val collapsedAxisPx = if (isVertical) cardHeightPx else cardWidthPx
    val expandedAxisPx = count * collapsedAxisPx + (count - 1).coerceAtLeast(0) * gapPx
    val currentAxisDp = with(density) {
        (collapsedAxisPx + (expandedAxisPx - collapsedAxisPx) * containerP).coerceAtLeast(collapsedAxisPx).toDp()
    }

    val groupInteraction = remember { MutableInteractionSource() }
    val isGroupPressed by groupInteraction.collectIsPressedAsState()
    val groupPressScale by animateFloatAsState(
        targetValue = if (isCollapsed && isGroupPressed) 0.972f else 1f,
        animationSpec = spring(dampingRatio = 0.88f, stiffness = 520f),
        label = "deckGroupPress_$groupName"
    )

    val groupCardBg by animateColorAsState(
        targetValue = if (isGroupSelected) cs.secondaryContainer else cs.surfaceContainerHigh,
        animationSpec = tween(220),
        label = "deckGroupBg_$groupName"
    )
    val groupCorner by animateDpAsState(
        targetValue = if (isGroupSelected) 30.dp else 18.dp,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 420f),
        label = "deckGroupCorner_$groupName"
    )
    val backLayer1Bg = lerp(groupCardBg, cs.primaryContainer, 0.24f)
    val backLayer2Bg = lerp(groupCardBg, cs.outlineVariant, 0.44f)
    val edgeBorderColor = cs.surface.copy(alpha = 0.74f)

    val isDarkSurface = cs.surface.luminance() < 0.5f
    val softBadgeBg = if (isDarkSurface) {
        lerp(cs.surfaceContainerHighest, cs.primaryContainer, 0.34f)
    } else {
        lerp(cs.surfaceContainerLowest, cs.primaryContainer, 0.50f)
    }
    val softBadgeFg = lerp(cs.onPrimaryContainer, cs.onSurfaceVariant, 0.42f)

    val outerModifier = if (isVertical) {
        modifier
            .fillMaxWidth()
            .height(currentAxisDp)
    } else {
        modifier
            .width(currentAxisDp)
            .height(cardHeight)
    }

    var lastGroupTapMs by remember(groupName) { mutableStateOf(0L) }

    Box(
        modifier = outerModifier
            .graphicsLayer {
                scaleX = groupPressScale
                scaleY = groupPressScale
            }
            .clickable(
                enabled = isCollapsed,
                interactionSource = groupInteraction,
                indication = null
            ) {
                val now = SystemClock.uptimeMillis()
                if (now - lastGroupTapMs in 1L..320L) {
                    lastGroupTapMs = 0L
                    onExpandGroup()
                } else {
                    lastGroupTapMs = now
                    onSelectGroup()
                }
            }
    ) {
        groupPresets.forEachIndexed { index, preset ->
            key(preset.id) {
                val depth = depthByIndex[index]
                val isLead = depth == 0

                // Graduated spring stiffness creates natural card-dealing & gathering follow-through
                val springSpec = remember(depth) {
                    when (depth) {
                        0 -> spring<Float>(dampingRatio = 0.86f, stiffness = 350f, visibilityThreshold = 0.001f)
                        1 -> spring<Float>(dampingRatio = 0.80f, stiffness = 280f, visibilityThreshold = 0.001f)
                        2 -> spring<Float>(dampingRatio = 0.77f, stiffness = 235f, visibilityThreshold = 0.001f)
                        else -> spring<Float>(dampingRatio = 0.76f, stiffness = 205f, visibilityThreshold = 0.001f)
                    }
                }
                val cardProgressRaw by animateFloatAsState(
                    targetValue = if (isCollapsed) 0f else 1f,
                    animationSpec = springSpec,
                    label = "deckCardP_${preset.id}"
                )
                val pClamped = cardProgressRaw.coerceIn(0f, 1f)
                val pMotion = cardProgressRaw.coerceIn(0f, 1.035f)
                val stackWeight = 1f - pClamped
                val flightArc = sin(pClamped * PI).toFloat()

                // Smoothly animate collapsed slot rank if active preset changes while collapsed
                val targetCollapsedRank = depth.coerceAtMost(visibleBackLayers).toFloat()
                val animatedRank by animateFloatAsState(
                    targetValue = targetCollapsedRank,
                    animationSpec = spring(dampingRatio = 0.85f, stiffness = 380f),
                    label = "deckRank_${preset.id}"
                )

                val isPresetSelected = !isCollapsed && preset.id == selectedPresetId
                val presetBg by animateColorAsState(
                    targetValue = if (isPresetSelected) cs.secondaryContainer else cs.surfaceContainerHigh,
                    animationSpec = tween(220),
                    label = "deckMemberBg_${preset.id}"
                )
                val presetCorner by animateDpAsState(
                    targetValue = if (isPresetSelected) 30.dp else 18.dp,
                    animationSpec = spring(dampingRatio = 0.72f, stiffness = 420f),
                    label = "deckMemberCorner_${preset.id}"
                )

                val effectiveBg = if (isLead) lerp(groupCardBg, presetBg, pClamped) else presetBg
                val stackedBackCorner = if (isGroupSelected) {
                    // When selected, back layers round with even larger curvature alongside the front card
                    groupCorner + (animatedRank * 3.5f).dp
                } else {
                    (groupCorner - (animatedRank * 2f).dp).coerceAtLeast(12.dp)
                }
                val stackedTargetCorner = if (isLead) groupCorner else stackedBackCorner
                val effectiveCorner = dpLerp(stackedTargetCorner, presetCorner, pClamped)
                val cardShape = SmoothRoundedCornerShape(effectiveCorner)

                // Compute resting collapsed coordinates & expanded coordinates
                val stridePx = collapsedAxisPx + gapPx
                val expandedLocalAxisPx = index * stridePx
                val collapsedLocalAxisPx = if (isVertical) {
                    // Landscape vertical top-down stacking: back cards peek at top, lead sits at bottom
                    (visibleBackLayers - animatedRank).coerceAtLeast(0f) * peekStepPx
                } else {
                    // Portrait horizontal left-right stacking: lead sits on left, back cards peek right
                    animatedRank * peekStepPx
                }
                val liveLocalAxisPx = collapsedLocalAxisPx + (expandedLocalAxisPx - collapsedLocalAxisPx) * pMotion

                // Collapsed card shrinks along stack axis by frontInsetPx so peeking edges stay inside slot
                val animatedMainAxisPx = (collapsedAxisPx - frontInsetPx * stackWeight).coerceAtLeast(44f)
                val drawWidthDp = if (isVertical) cardWidth else with(density) { animatedMainAxisPx.toDp() }
                val drawHeightDp = if (isVertical) with(density) { animatedMainAxisPx.toDp() } else cardHeight

                // Cross-axis depth step-down when tucked in the stack
                val collapsedCrossScale = when {
                    isLead -> 1f
                    depth == 1 -> 0.915f
                    depth == 2 -> 0.83f
                    else -> 0.77f
                }
                val liveCrossScale = collapsedCrossScale + (1f - collapsedCrossScale) * pClamped
                val leadBreathScale = if (isLead) 1f - 0.022f * flightArc else 1f

                // Mid-flight Framer-Motion fan angle & gentle lift arc
                val fanSign = when {
                    index > leadIdx -> 1f
                    index < leadIdx -> -1f
                    else -> 0f
                }
                val fanRotationDeg = if (isLead) {
                    0f
                } else {
                    val maxAngle = (depth.coerceAtMost(3) * if (isVertical) 1.7f else 2.2f)
                    flightArc * maxAngle * fanSign
                }
                val liftArcPx = if (isLead) {
                    0f
                } else {
                    with(density) { (depth.coerceAtMost(3) * 3.2f).dp.toPx() * flightArc }
                }

                // Cards beyond the 2 peeking back layers tuck invisibly behind layer 2 when collapsed
                val cardAlpha = if (depth <= 2) {
                    1f
                } else {
                    ((pClamped - 0.14f) / 0.50f).coerceIn(0f, 1f)
                }

                // Tonal veil turns back cards into clean layered deck edges when tucked behind lead
                val backVeilColor = if (depth <= 1) backLayer1Bg else backLayer2Bg
                val backVeilAlpha = if (isLead) 0f else stackWeight.pow(1.2f).coerceIn(0f, 1f)
                val borderAlpha = (stackWeight * 1.15f).coerceIn(0f, 1f)

                val edgeCompressionBlend = ((pClamped - 0.55f) / 0.45f).coerceIn(0f, 1f)

                val cardFadeModifier = Modifier.graphicsLayer {
                    val info = listState.layoutInfo
                    val groupInfo = info.visibleItemsInfo.firstOrNull { it.key == entryKey }
                    val vpSize = if (isVertical) info.viewportSize.height else info.viewportSize.width
                    val visFrac = if (groupInfo != null && vpSize > 0 && animatedMainAxisPx > 4f) {
                        val vpStart = info.viewportStartOffset
                        val vpEnd = info.viewportEndOffset
                        val cardStart = groupInfo.offset + liveLocalAxisPx
                        val cardEnd = cardStart + animatedMainAxisPx
                        val visible = (minOf(cardEnd, vpEnd.toFloat()) - maxOf(cardStart, vpStart.toFloat()))
                            .coerceAtLeast(0f)
                        (visible / animatedMainAxisPx).coerceIn(0f, 1f)
                    } else {
                        1f
                    }
                    alpha = ((visFrac - 0.60f) / 0.20f).coerceIn(0f, 1f)
                }

                val presetChromeAlpha = ((pClamped - 0.35f) / 0.65f).coerceIn(0f, 1f)
                val groupChromeAlpha = ((0.65f - pClamped) / 0.65f).coerceIn(0f, 1f)
                var lastMemberTapMs by remember(preset.id) { mutableStateOf(0L) }

                if (cardAlpha > 0.005f) {
                    Box(
                        modifier = Modifier
                            .zIndex(if (isLead) 20f else (18f - depth).coerceAtLeast(1f))
                            .width(drawWidthDp)
                            .height(drawHeightDp)
                            .graphicsLayer {
                                if (isVertical) {
                                    translationY = liveLocalAxisPx
                                    translationX = liftArcPx * fanSign
                                    scaleX = liveCrossScale * leadBreathScale
                                    scaleY = leadBreathScale
                                    // Centered at rest (flightArc == 0) so stacked edges align symmetrically;
                                    // shifts toward left spine mid-flight for natural physical fan arc.
                                    transformOrigin = TransformOrigin(0.5f - 0.30f * flightArc, 0.5f)
                                } else {
                                    translationX = liveLocalAxisPx
                                    translationY = -liftArcPx
                                    scaleX = leadBreathScale
                                    scaleY = liveCrossScale * leadBreathScale
                                    // Centered at rest (flightArc == 0) so peeking back cards stay vertically symmetric;
                                    // shifts toward bottom-left pivot mid-flight like dealing cards from a hand.
                                    transformOrigin = TransformOrigin(0.5f - 0.25f * flightArc, 0.5f + 0.32f * flightArc)
                                }
                                rotationZ = fanRotationDeg
                                alpha = cardAlpha
                            }
                            .layout { measurable, constraints ->
                                val info = listState.layoutInfo
                                val groupInfo = info.visibleItemsInfo.firstOrNull { it.key == entryKey }
                                val minPillPx = 44.dp.roundToPx()
                                if (edgeCompressionBlend <= 0.01f || groupInfo == null) {
                                    val p = measurable.measure(constraints)
                                    layout(p.width, p.height) { p.placeRelative(0, 0) }
                                } else if (isVertical) {
                                    val fullH = constraints.maxHeight
                                    val minH = minPillPx.coerceAtMost(fullH)
                                    val vpStart = info.viewportStartOffset
                                    val vpEnd = info.viewportEndOffset
                                    val top = groupInfo.offset + liveLocalAxisPx.roundToInt()
                                    val bottom = top + fullH
                                    val rawTargetH: Int
                                    val rawYOff: Int
                                    if (top < vpStart) {
                                        val vis = (bottom - vpStart).coerceIn(minH, fullH)
                                        rawTargetH = vis
                                        rawYOff = fullH - vis
                                    } else if (bottom > vpEnd) {
                                        val vis = (vpEnd - top).coerceIn(minH, fullH)
                                        rawTargetH = vis
                                        rawYOff = 0
                                    } else {
                                        rawTargetH = fullH
                                        rawYOff = 0
                                    }
                                    val targetH = (fullH + (rawTargetH - fullH) * edgeCompressionBlend)
                                        .roundToInt().coerceIn(minH, fullH)
                                    val yOff = (rawYOff * edgeCompressionBlend).roundToInt()
                                    val p = measurable.measure(
                                        constraints.copy(minHeight = targetH, maxHeight = targetH)
                                    )
                                    layout(p.width, fullH) { p.placeRelative(0, yOff) }
                                } else {
                                    val fullW = constraints.maxWidth
                                    val minW = minPillPx.coerceAtMost(fullW)
                                    val vpStart = info.viewportStartOffset
                                    val vpEnd = info.viewportEndOffset
                                    val left = groupInfo.offset + liveLocalAxisPx.roundToInt()
                                    val right = left + fullW
                                    val rawTargetW: Int
                                    val rawXOff: Int
                                    if (left < vpStart) {
                                        val vis = (right - vpStart).coerceIn(minW, fullW)
                                        rawTargetW = vis
                                        rawXOff = fullW - vis
                                    } else if (right > vpEnd) {
                                        val vis = (vpEnd - left).coerceIn(minW, fullW)
                                        rawTargetW = vis
                                        rawXOff = 0
                                    } else {
                                        rawTargetW = fullW
                                        rawXOff = 0
                                    }
                                    val targetW = (fullW + (rawTargetW - fullW) * edgeCompressionBlend)
                                        .roundToInt().coerceIn(minW, fullW)
                                    val xOff = (rawXOff * edgeCompressionBlend).roundToInt()
                                    val p = measurable.measure(
                                        constraints.copy(minWidth = targetW, maxWidth = targetW)
                                    )
                                    layout(fullW, p.height) { p.placeRelative(xOff, 0) }
                                }
                            }
                            .clip(cardShape)
                            .background(effectiveBg)
                            .then(
                                if (isLead && isCollapsed) {
                                    Modifier.indication(groupInteraction, LocalIndication.current)
                                } else {
                                    Modifier
                                }
                            )
                            .then(
                                if (!isCollapsed) {
                                    Modifier.clickable {
                                        val now = SystemClock.uptimeMillis()
                                        if (now - lastMemberTapMs in 1L..320L) {
                                            lastMemberTapMs = 0L
                                            onCollapseGroup()
                                        } else {
                                            lastMemberTapMs = now
                                            onSelectPreset(preset.id)
                                        }
                                    }
                                } else {
                                    Modifier
                                }
                            )
                            .then(
                                if (borderAlpha > 0.02f) {
                                    Modifier.border(
                                        width = if (isLead) 1.dp else 0.9.dp,
                                        color = edgeBorderColor.copy(alpha = edgeBorderColor.alpha * borderAlpha),
                                        shape = cardShape
                                    )
                                } else {
                                    Modifier
                                }
                            )
                    ) {
                        // Lead card always keeps its mini canvas live so there is zero flash on toggle;
                        // back cards mount their mini canvas as soon as they begin fanning out.
                        if (isLead || pClamped > 0.02f) {
                            PresetMiniCanvas(
                                preset = preset,
                                allPresets = allPresets,
                                screenWidthPx = screenWidthPx,
                                screenHeightPx = screenHeightPx,
                                modifier = Modifier.fillMaxSize(),
                                drawOuterFrame = false
                            )
                        }

                        // Expanded preset overlay badges (crossfade cleanly on lead card, emerge on back cards)
                        if (presetChromeAlpha > 0.01f) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .graphicsLayer { alpha = presetChromeAlpha }
                            ) {
                                PresetCardOverlayContent(
                                    preset = preset,
                                    allPresets = allPresets,
                                    isSelected = isPresetSelected,
                                    cardCornerRadius = effectiveCorner,
                                    hasQuickTrigger = preset.id in activeQuickTriggerPresetIds,
                                    canDelete = canDelete,
                                    screenWidthPx = screenWidthPx,
                                    screenHeightPx = screenHeightPx,
                                    fadeModifier = cardFadeModifier,
                                    onToggleQuickTrigger = { onToggleQuickTrigger(preset) },
                                    onRename = { onRenamePreset(preset) },
                                    onSetGroup = { onSetPresetGroup(preset) },
                                    onExportJson = { onExportPresetJson(preset) },
                                    onDelete = { onDeletePreset(preset) },
                                    drawCanvas = false
                                )
                            }
                        }

                        // Collapsed stacked group overlay badges on the lead card
                        if (isLead && groupChromeAlpha > 0.01f) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .graphicsLayer { alpha = groupChromeAlpha }
                            ) {
                                StackedGroupBadgesOverlay(
                                    groupName = groupName,
                                    memberCount = count,
                                    allGroupFrozen = allGroupFrozen,
                                    isGroupSelected = isGroupSelected,
                                    softBadgeBg = softBadgeBg,
                                    softBadgeFg = softBadgeFg,
                                    fadeModifier = cardFadeModifier,
                                    onExpandGroup = onExpandGroup,
                                    onRenameGroup = onRenameGroup,
                                    onUngroup = onUngroup
                                )
                            }
                        }

                        // Tonal depth veil washes cleanly over back cards as they tuck into the stack
                        if (!isLead && backVeilAlpha > 0.005f) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(backVeilColor.copy(alpha = backVeilAlpha))
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BoxScope.StackedGroupBadgesOverlay(
    groupName: String,
    memberCount: Int,
    allGroupFrozen: Boolean,
    isGroupSelected: Boolean,
    softBadgeBg: Color,
    softBadgeFg: Color,
    fadeModifier: Modifier,
    onExpandGroup: () -> Unit,
    onRenameGroup: () -> Unit,
    onUngroup: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    var cardMenuExpanded by remember { mutableStateOf(false) }

    // Top-left: optional circular snowflake badge (when all frozen) + stack count pill
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        modifier = Modifier
            .align(Alignment.TopStart)
            .padding(top = 9.dp, start = 9.dp, end = 40.dp)
            .then(fadeModifier)
    ) {
        if (allGroupFrozen) {
            Surface(
                shape = CircleShape,
                color = softBadgeBg,
                contentColor = softBadgeFg,
                modifier = Modifier.size(28.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(R.drawable.ic_snowflake),
                        contentDescription = "方案组已冻结",
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
        Surface(
            shape = CircleShape,
            color = softBadgeBg,
            contentColor = softBadgeFg,
            modifier = Modifier.height(28.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                modifier = Modifier.padding(horizontal = 8.dp)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_layers),
                    contentDescription = null,
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = "$memberCount",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }
        }
    }

    // Top-right 3-dot pill menu for stacked group
    Box(
        modifier = Modifier
            .align(Alignment.TopEnd)
            .padding(top = 9.dp, end = 9.dp)
            .then(fadeModifier)
    ) {
        Surface(
            shape = CircleShape,
            color = softBadgeBg,
            contentColor = softBadgeFg,
            modifier = Modifier
                .width(24.dp)
                .height(30.dp)
                .clip(CircleShape)
                .clickable { cardMenuExpanded = true }
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Rounded.MoreVert,
                    contentDescription = "分组操作",
                    modifier = Modifier.size(17.dp)
                )
            }
        }
        DropdownMenu(
            expanded = cardMenuExpanded,
            onDismissRequest = { cardMenuExpanded = false }
        ) {
            DropdownMenuItem(
                text = { Text("展开方案组") },
                onClick = {
                    cardMenuExpanded = false
                    onExpandGroup()
                }
            )
            DropdownMenuItem(
                text = { Text("重命名分组") },
                onClick = {
                    cardMenuExpanded = false
                    onRenameGroup()
                }
            )
            DropdownMenuItem(
                text = { Text("解散分组", color = cs.error) },
                onClick = {
                    cardMenuExpanded = false
                    onUngroup()
                }
            )
        }
    }

    // Bottom-right flip badge displays Group Name in place of preset name
    PresetBottomRightBadge(
        label = groupName,
        isSelected = isGroupSelected,
        softBadgeBg = softBadgeBg,
        softBadgeFg = softBadgeFg,
        fadeModifier = fadeModifier
    )
}

@Composable
private fun BoxScope.PresetCardOverlayContent(
    preset: ClickPreset,
    allPresets: List<ClickPreset>,
    isSelected: Boolean,
    cardCornerRadius: Dp,
    hasQuickTrigger: Boolean,
    canDelete: Boolean,
    screenWidthPx: Int,
    screenHeightPx: Int,
    fadeModifier: Modifier,
    onToggleQuickTrigger: () -> Unit,
    onRename: () -> Unit,
    onSetGroup: () -> Unit,
    onExportJson: () -> Unit,
    onDelete: () -> Unit,
    drawCanvas: Boolean = true
) {
    val cs = MaterialTheme.colorScheme
    var cardMenuExpanded by remember { mutableStateOf(false) }

    val isDarkSurface = cs.surface.luminance() < 0.5f
    val softBadgeBg = if (isDarkSurface) {
        lerp(cs.surfaceContainerHighest, cs.primaryContainer, 0.34f)
    } else {
        lerp(cs.surfaceContainerLowest, cs.primaryContainer, 0.50f)
    }
    val softBadgeFg = lerp(cs.onPrimaryContainer, cs.onSurfaceVariant, 0.42f)

    if (drawCanvas) {
        PresetMiniCanvas(
            preset = preset,
            allPresets = allPresets,
            screenWidthPx = screenWidthPx,
            screenHeightPx = screenHeightPx,
            modifier = Modifier.fillMaxSize(),
            drawOuterFrame = false
        )
    }

    // Top-left: frozen circular snowflake badge (first, same 28dp height & color as name capsule) + group pill
    if (preset.isFrozen || preset.groupName.isNotBlank()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(top = 9.dp, start = 9.dp, end = 40.dp)
                .then(fadeModifier)
        ) {
            if (preset.isFrozen) {
                Surface(
                    shape = CircleShape,
                    color = softBadgeBg,
                    contentColor = softBadgeFg,
                    modifier = Modifier.size(28.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(R.drawable.ic_snowflake),
                            contentDescription = "已冻结",
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
            if (preset.groupName.isNotBlank()) {
                Surface(
                    shape = CircleShape,
                    color = softBadgeBg,
                    contentColor = softBadgeFg,
                    modifier = Modifier.height(28.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                        modifier = Modifier.padding(horizontal = 8.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_layers),
                            contentDescription = null,
                            modifier = Modifier.size(12.dp)
                        )
                        Text(
                            text = preset.groupName,
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 62.dp)
                        )
                    }
                }
            }
        }
    }

    // Top-right Files-by-Google vertical oval pill 3-dot button (true CircleShape capsule, shorter height, softer tint)
    Box(
        modifier = Modifier
            .align(Alignment.TopEnd)
            .padding(top = 9.dp, end = 9.dp)
            .then(fadeModifier)
    ) {
        Surface(
            shape = CircleShape,
            color = softBadgeBg,
            contentColor = softBadgeFg,
            modifier = Modifier
                .width(24.dp)
                .height(30.dp)
                .clip(CircleShape)
                .clickable { cardMenuExpanded = true }
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Rounded.MoreVert,
                    contentDescription = "方案操作",
                    modifier = Modifier.size(17.dp)
                )
            }
        }
        DropdownMenu(
            expanded = cardMenuExpanded,
            onDismissRequest = { cardMenuExpanded = false }
        ) {
            DropdownMenuItem(
                text = {
                    Text(
                        text = if (hasQuickTrigger) "关闭悬浮触发键" else "启用悬浮触发键",
                        color = if (hasQuickTrigger) cs.primary else Color.Unspecified,
                        fontWeight = if (hasQuickTrigger) FontWeight.SemiBold else FontWeight.Normal
                    )
                },
                onClick = {
                    cardMenuExpanded = false
                    onToggleQuickTrigger()
                }
            )
            DropdownMenuItem(
                text = { Text("重命名") },
                onClick = {
                    cardMenuExpanded = false
                    onRename()
                }
            )
            DropdownMenuItem(
                text = {
                    Text(if (preset.groupName.isBlank()) "移至分组" else "分组：${preset.groupName}")
                },
                onClick = {
                    cardMenuExpanded = false
                    onSetGroup()
                }
            )
            DropdownMenuItem(
                text = { Text("导出为 JSON") },
                onClick = {
                    cardMenuExpanded = false
                    onExportJson()
                }
            )
            if (canDelete) {
                DropdownMenuItem(
                    text = { Text("删除方案", color = cs.error) },
                    onClick = {
                        cardMenuExpanded = false
                        onDelete()
                    }
                )
            }
        }
    }

    PresetBottomRightBadge(
        label = preset.name,
        isSelected = isSelected,
        softBadgeBg = softBadgeBg,
        softBadgeFg = softBadgeFg,
        fadeModifier = fadeModifier
    )
}

@Composable
private fun androidx.compose.foundation.layout.BoxScope.PresetBottomRightBadge(
    label: String,
    isSelected: Boolean,
    softBadgeBg: Color,
    softBadgeFg: Color,
    fadeModifier: Modifier
) {
    val cs = MaterialTheme.colorScheme
    val density = LocalDensity.current
    // Bottom-right Gmail-style 3D flip badge (~15% slower spring for smoother unhurried flip)
    val flipRotation by animateFloatAsState(
        targetValue = if (isSelected) 180f else 0f,
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 270f),
        label = "presetBadgeFlip"
    )
    val cjkUnits = remember(label) {
        label.sumOf { ch -> if (ch.code > 0x7F) 2 else 1 }
    }
    val isLongName = cjkUnits >= 16

    Box(
        modifier = Modifier
            .align(Alignment.BottomEnd)
            .padding(start = 9.dp, end = 9.dp, bottom = 9.dp)
            .then(fadeModifier),
        contentAlignment = Alignment.BottomEnd
    ) {
        if (flipRotation <= 90f) {
            Surface(
                shape = if (isLongName) RoundedCornerShape(12.dp) else CircleShape,
                color = softBadgeBg,
                contentColor = softBadgeFg,
                modifier = Modifier
                    .heightIn(min = 28.dp)
                    .graphicsLayer {
                        val checkHalfPx = with(density) { 16.dp.toPx() }
                        val pivotX = if (size.width > 1f) {
                            (1f - checkHalfPx / size.width).coerceIn(0.5f, 0.94f)
                        } else {
                            0.5f
                        }
                        transformOrigin = TransformOrigin(pivotX, 0.5f)
                        rotationY = flipRotation
                        cameraDistance = 12f * density.density
                    }
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.padding(
                        horizontal = if (isLongName) 8.dp else 10.dp,
                        vertical = 4.dp
                    )
                ) {
                    Text(
                        text = label,
                        style = if (isLongName) {
                            MaterialTheme.typography.labelMedium.copy(
                                fontSize = 6.5.sp,
                                lineHeight = 8.5.sp
                            )
                        } else {
                            MaterialTheme.typography.labelMedium
                        },
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        maxLines = if (isLongName) 2 else 1,
                        softWrap = isLongName,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        } else {
            Surface(
                shape = CircleShape,
                color = cs.primary,
                contentColor = cs.onPrimary,
                modifier = Modifier
                    .size(32.dp)
                    .graphicsLayer {
                        rotationY = flipRotation - 180f
                        cameraDistance = 12f * density.density
                    }
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = "已选中",
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun TargetRowCard(
    target: ClickTarget,
    allPresets: List<ClickPreset>,
    isConcurrent: Boolean,
    hasSeamlessHandoff: Boolean,
    isFirst: Boolean,
    isLast: Boolean,
    onToggle: (Boolean) -> Unit,
    onEdit: (Rect?) -> Unit,
    onDelete: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val refPreset = if (target.actionType == ActionType.SUB_PRESET) {
        allPresets.firstOrNull { it.id == target.refPresetId }
    } else null

    var cardWidthPx by remember { mutableIntStateOf(0) }
    var rowBounds by remember { mutableStateOf<Rect?>(null) }
    val offsetX = remember { Animatable(0f) }
    var isDismissing by remember { mutableStateOf(false) }

    val thresholdPx = (cardWidthPx * 0.40f).coerceAtLeast(1f)
    val absOffset = abs(offsetX.value)
    val pastThreshold = cardWidthPx > 0 && absOffset >= thresholdPx

    var wasPastThreshold by remember { mutableStateOf(false) }
    LaunchedEffect(pastThreshold) {
        if (pastThreshold && !wasPastThreshold) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        } else if (!pastThreshold && wasPastThreshold && absOffset > 8f) {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
        wasPastThreshold = pastThreshold
    }

    val capsuleBg by animateColorAsState(
        targetValue = if (pastThreshold) cs.error else cs.errorContainer,
        animationSpec = tween(160),
        label = "swipeCapsuleBg"
    )
    val capsuleIconTint by animateColorAsState(
        targetValue = if (pastThreshold) cs.onError else cs.onErrorContainer,
        animationSpec = tween(160),
        label = "swipeCapsuleTint"
    )
    val swipeProgress = if (cardWidthPx > 0) (absOffset / thresholdPx).coerceIn(0f, 1.3f) else 0f
    val iconScale by animateFloatAsState(
        targetValue = if (pastThreshold) 1.24f else (0.72f + 0.28f * swipeProgress.coerceAtMost(1f)),
        animationSpec = spring(dampingRatio = 0.48f, stiffness = 520f),
        label = "swipeIconScale"
    )
    val capsuleScaleY by animateFloatAsState(
        targetValue = if (pastThreshold) 1.0f else (0.76f + 0.18f * swipeProgress.coerceAtMost(1f)),
        animationSpec = spring(dampingRatio = 0.56f, stiffness = 480f),
        label = "swipeCapsuleScaleY"
    )
    val isSwiping = absOffset > 6f
    val topCorner by animateDpAsState(
        targetValue = if (isSwiping || isFirst) 20.dp else 4.dp,
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 480f),
        label = "swipeTopCorner"
    )
    val bottomCorner by animateDpAsState(
        targetValue = if (isSwiping || isLast) 20.dp else 4.dp,
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 480f),
        label = "swipeBottomCorner"
    )
    val cardPath = remember { Path() }
    val cardBg = cs.surfaceContainer

    val draggableState = rememberDraggableState { delta ->
        if (!isDismissing) {
            scope.launch {
                val maxSlide = cardWidthPx.toFloat().coerceAtLeast(1f)
                offsetX.snapTo((offsetX.value + delta).coerceIn(-maxSlide, maxSlide))
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .captureOriginRect { rowBounds = it }
            .onSizeChanged { cardWidthPx = it.width }
    ) {
        // Gmail / Material 3 Expressive capsule scaling delete background
        if (absOffset > 1f) {
            val swipingRight = offsetX.value > 0f
            val revealedDp = with(density) { (absOffset - 6.dp.toPx()).coerceAtLeast(0f).toDp() }
            val capsuleWidth = revealedDp.coerceAtLeast(36.dp)
            val capsuleAlpha = (swipeProgress * 3.2f).coerceIn(0f, 1f)

            Box(
                modifier = Modifier
                    .matchParentSize()
                    .padding(vertical = 2.dp),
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

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .offset { IntOffset(offsetX.value.roundToInt(), 0) }
                .drawWithContent {
                    val maxR = minOf(size.width, size.height) * 0.5f
                    val topR = topCorner.toPx().coerceIn(0f, maxR)
                    val bottomR = bottomCorner.toPx().coerceIn(0f, maxR)
                    cardPath.reset()
                    cardPath.addRoundRect(
                        RoundRect(
                            left = 0f,
                            top = 0f,
                            right = size.width,
                            bottom = size.height,
                            topLeftCornerRadius = CornerRadius(topR, topR),
                            topRightCornerRadius = CornerRadius(topR, topR),
                            bottomLeftCornerRadius = CornerRadius(bottomR, bottomR),
                            bottomRightCornerRadius = CornerRadius(bottomR, bottomR)
                        )
                    )
                    clipPath(cardPath) {
                        drawRect(color = cardBg)
                        this@drawWithContent.drawContent()
                    }
                }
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
                                val dir = if (cur >= 0f) 1f else -1f
                                offsetX.animateTo(
                                    targetValue = dir * cardWidthPx * 1.05f,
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
                .clickable(enabled = !isDismissing && absOffset < 4f) { onEdit(rowBounds) }
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = if (target.enabled) cs.primary else cs.surfaceContainerHighest,
                    modifier = Modifier.size(32.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = "${target.index}",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = if (target.enabled) cs.onPrimary else cs.onSurfaceVariant
                        )
                    }
                }

                val typeTitle = when (target.actionType) {
                    ActionType.SWIPE -> "滑动"
                    ActionType.HOLD -> if (!isConcurrent && target.pressDurationMs <= 120L && target.repeatCount >= 1) {
                        "按住点击"
                    } else {
                        "长按"
                    }
                    ActionType.SUB_PRESET -> "并发方案"
                    ActionType.TAP -> "连点"
                }
                val repeatSuffix = if (target.repeatCount > 0) " · ${target.repeatCount}次" else ""
                val detailSubtitle = when (target.actionType) {
                    ActionType.SWIPE ->
                        "(${target.x.roundToInt()}, ${target.y.roundToInt()}) → (${target.endX.roundToInt()}, ${target.endY.roundToInt()}) · ${formatMsShort(target.swipeDurationMs)}$repeatSuffix"
                    ActionType.HOLD ->
                        "(${target.x.roundToInt()}, ${target.y.roundToInt()}) · 按住 ${formatMsShort(target.pressDurationMs)}$repeatSuffix"
                    ActionType.SUB_PRESET ->
                        "${refPreset?.name ?: "未找到方案"} · ${formatMsShort(target.subDurationMs)}$repeatSuffix"
                    ActionType.TAP ->
                        "(${target.x.roundToInt()}, ${target.y.roundToInt()})$repeatSuffix"
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(1.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        when (target.actionType) {
                            ActionType.SWIPE -> Icon(
                                painter = painterResource(R.drawable.ic_swipe),
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                                tint = cs.secondary
                            )
                            ActionType.HOLD -> Icon(
                                painter = painterResource(R.drawable.ic_hold),
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                                tint = cs.tertiary
                            )
                            ActionType.SUB_PRESET -> Icon(
                                painter = painterResource(R.drawable.ic_layers),
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                                tint = cs.primary
                            )
                            ActionType.TAP -> Icon(
                                painter = painterResource(R.drawable.ic_touch_app),
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                                tint = cs.primary
                            )
                        }
                        Text(
                            text = typeTitle,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontSize = 14.sp,
                                lineHeight = 16.sp
                            ),
                            fontWeight = FontWeight.SemiBold,
                            color = cs.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text(
                        text = detailSubtitle,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 11.sp,
                            lineHeight = 13.sp
                        ),
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (hasSeamlessHandoff && !isConcurrent) {
                        Surface(
                            shape = CircleShape,
                            color = cs.secondaryContainer,
                            contentColor = cs.onSecondaryContainer,
                            modifier = Modifier.padding(top = 2.dp)
                        ) {
                            Text(
                                text = "不断触衔接下步",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }
                }

                CheckSwitch(
                    checked = target.enabled,
                    onCheckedChange = onToggle
                )
            }
        }
    }
}

@Composable
private fun QuickTriggerConfigDialog(
    preset: ClickPreset,
    initialConfig: PresetQuickTriggerConfig,
    onDismiss: () -> Unit,
    onConfirm: (PresetQuickTriggerConfig) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current

    var sizeDp by remember(preset.id) { mutableIntStateOf(initialConfig.sizeDp) }
    var shapeMode by remember(preset.id) { mutableIntStateOf(initialConfig.shapeMode) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "悬浮触发键 · ${preset.name}",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Shape selector
                ExpressiveConnectedGroup(
                    options = listOf(
                        ExpressiveOption(PresetQuickTriggerConfig.SHAPE_PILL, "胶囊"),
                        ExpressiveOption(PresetQuickTriggerConfig.SHAPE_SQUIRCLE, "圆角"),
                        ExpressiveOption(PresetQuickTriggerConfig.SHAPE_CIRCLE, "圆形")
                    ),
                    selectedValue = shapeMode,
                    onSelect = { shapeMode = it },
                    height = 38.dp
                )

                // Size slider
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "大小",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = cs.onSurface
                        )
                        Text(
                            text = "${sizeDp} dp",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = cs.primary
                        )
                    }
                    ExpressiveSlider(
                        value = sizeDp.toFloat(),
                        valueRange = PresetQuickTriggerConfig.MIN_SIZE_DP.toFloat()..
                            PresetQuickTriggerConfig.MAX_SIZE_DP.toFloat(),
                        onValueChange = { raw ->
                            val next = raw.roundToInt().coerceIn(
                                PresetQuickTriggerConfig.MIN_SIZE_DP,
                                PresetQuickTriggerConfig.MAX_SIZE_DP
                            )
                            if (next != sizeDp) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                sizeDp = next
                            }
                        },
                        onValueChangeFinished = {},
                        floatingLabel = "${sizeDp}dp"
                    )
                }

                Text(
                    text = "点按启停 · 拖动调位 · 拖入销毁",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onConfirm(
                        PresetQuickTriggerConfig(
                            presetId = preset.id,
                            sizeDp = sizeDp,
                            shapeMode = shapeMode,
                            normX = initialConfig.normX,
                            normY = initialConfig.normY
                        )
                    )
                    onDismiss()
                },
                shape = CircleShape
            ) {
                Text("确定", fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}

private fun formatMsShort(ms: Long): String {
    return if (ms >= 1000L && ms % 1000L == 0L) {
        "${ms / 1000L}秒"
    } else {
        "${ms}ms"
    }
}

private fun formatSpeedShort(speed: Float): String {
    val rounded = (speed * 100f).roundToInt() / 100f
    return if (abs(rounded - rounded.toInt()) < 0.005f) {
        "${rounded.toInt()}x"
    } else {
        "${rounded.toString().trimEnd('0').trimEnd('.')}x"
    }
}

@Composable
private fun PresetAddSpeedDial(
    expanded: Boolean,
    onToggle: () -> Unit,
    onRecord: () -> Unit,
    onRawMacroRecord: () -> Unit,
    onManual: () -> Unit,
    onScript: () -> Unit,
    modifier: Modifier = Modifier
) {
    ExpressiveFloatingActionButtonMenu(
        expanded = expanded,
        horizontalAlignment = Alignment.End,
        modifier = modifier,
        button = {
            ExpressiveToggleFab(
                checked = expanded,
                onCheckedChange = { onToggle() },
                initialSize = 58.dp,
                finalSize = 48.dp,
                initialCornerRadius = 18.dp,
                finalCornerRadius = 24.dp
            ) { progress, iconColor ->
                val p = progress()
                val iconSize = dpLerp(26.dp, 22.dp, p.coerceIn(0f, 1f))
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = if (expanded) "收起新建方式" else "新增方案",
                    tint = iconColor,
                    modifier = Modifier
                        .size(iconSize)
                        .graphicsLayer { rotationZ = p * 45f }
                )
            }
        }
    ) {
        ExpressiveFabMenuItem(
            onClick = onScript,
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_terminal),
                    contentDescription = null,
                    modifier = Modifier.size(22.dp)
                )
            },
            text = { Text("脚本", maxLines = 1) }
        )
        ExpressiveFabMenuItem(
            onClick = onManual,
            icon = {
                Icon(
                    imageVector = Icons.Rounded.Edit,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp)
                )
            },
            text = { Text("手动", maxLines = 1) }
        )
        ExpressiveFabMenuItem(
            onClick = onRawMacroRecord,
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_bolt),
                    contentDescription = null,
                    modifier = Modifier.size(22.dp)
                )
            },
            text = { Text("录宏", maxLines = 1) }
        )
        ExpressiveFabMenuItem(
            onClick = onRecord,
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_record),
                    contentDescription = null,
                    modifier = Modifier.size(22.dp)
                )
            },
            text = { Text("录制", maxLines = 1) }
        )
    }
}
