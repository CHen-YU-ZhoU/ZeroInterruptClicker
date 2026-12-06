package com.zerointerrupt.clicker.ui.tabs

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.zerointerrupt.clicker.logging.AppLogEntry
import com.zerointerrupt.clicker.logging.AppLogLevel
import com.zerointerrupt.clicker.logging.AppLogStore
import com.zerointerrupt.clicker.ui.MainScreenCallbacks
import com.zerointerrupt.clicker.ui.MainUiState
import com.zerointerrupt.clicker.ui.components.LogEntryDetailDialog
import com.zerointerrupt.clicker.ui.components.LogSegmentedRow
import com.zerointerrupt.clicker.ui.components.OverflowMenuAction
import com.zerointerrupt.clicker.ui.components.StickyBlurredPageHeader

@Composable
fun LogsTab(
    state: MainUiState,
    callbacks: MainScreenCallbacks,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    val listState = rememberLazyListState()

    var searchExpanded by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    // null means show ALL levels
    var filterLevelCode by rememberSaveable { mutableStateOf<Int?>(null) }
    var selectedLogEntry by remember { mutableStateOf<AppLogEntry?>(null) }

    val filteredLogs = remember(state.logEntries, searchQuery, filterLevelCode) {
        val q = searchQuery.trim()
        state.logEntries.filter { entry ->
            val levelOk = filterLevelCode == null || entry.level.code == filterLevelCode
            val queryOk = q.isEmpty() ||
                entry.message.contains(q, ignoreCase = true) ||
                entry.tag.contains(q, ignoreCase = true) ||
                entry.detail.contains(q, ignoreCase = true)
            levelOk && queryOk
        }
    }

    val menuActions = listOf(
        OverflowMenuAction(
            label = "抓诊断快照",
            onClick = callbacks.onCaptureDiagnosticSnapshot
        ),
        OverflowMenuAction(
            label = "复制导出",
            badge = if (filteredLogs.isNotEmpty()) "${filteredLogs.size}" else null,
            enabled = filteredLogs.isNotEmpty(),
            onClick = { callbacks.onExportLogs(filteredLogs) }
        ),
        OverflowMenuAction(
            label = "清空日志",
            enabled = state.logEntries.isNotEmpty(),
            isDestructive = true,
            onClick = callbacks.onClearAllLogs
        )
    )

    val filterItems: List<Pair<Int?, String>> = remember {
        listOf(
            null to "全部",
            AppLogLevel.CRASH.code to "crash",
            AppLogLevel.ERROR.code to "error",
            AppLogLevel.WARNING.code to "warning",
            AppLogLevel.INFO.code to "info",
            AppLogLevel.DEBUG.code to "debug"
        )
    }

    Box(modifier = modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalOverscrollFactory provides null) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Spacer(Modifier.height(64.dp))

            // Top filter pills + search button row (consistent with reference video & ZeroInterruptPiano)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    filterItems.forEach { (code, label) ->
                        val selected = filterLevelCode == code
                        Surface(
                            shape = CircleShape,
                            color = if (selected) cs.primary else cs.surfaceContainerHigh,
                            contentColor = if (selected) cs.onPrimary else cs.onSurfaceVariant,
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    filterLevelCode = code
                                }
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                            )
                        }
                    }
                }

                FilledTonalIconButton(
                    onClick = {
                        if (searchExpanded) {
                            searchExpanded = false
                            searchQuery = ""
                        } else {
                            searchExpanded = true
                        }
                    },
                    colors = if (searchExpanded || searchQuery.isNotBlank()) {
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
                        contentDescription = "搜索日志",
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            AnimatedVisibility(
                visible = searchExpanded,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("搜索日志内容、模块或崩溃堆栈") },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.Search,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    trailingIcon = if (searchQuery.isNotEmpty()) {
                        {
                            IconButton(onClick = { searchQuery = "" }) {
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
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp)
                )
            }

            if (filteredLogs.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = cs.surfaceContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp)
                ) {
                    Text(
                        text = if (searchQuery.isNotBlank() || filterLevelCode != null) {
                            "未找到匹配的日志条目"
                        } else {
                            "暂无日志记录；执行连接通道、触控校准、启动悬浮窗/连点，或在右上角菜单点击「抓诊断快照」后将显示在此"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(18.dp)
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(bottom = 20.dp),
                    contentPadding = PaddingValues(0.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    val lastIdx = filteredLogs.lastIndex
                    itemsIndexed(
                        items = filteredLogs,
                        key = { _, item -> item.id }
                    ) { idx, entry ->
                        LogSegmentedRow(
                            indexNumber = idx + 1,
                            entry = entry,
                            selected = selectedLogEntry?.id == entry.id,
                            isFirst = idx == 0,
                            isLast = idx == lastIdx,
                            onSelect = { selectedLogEntry = entry },
                            onDelete = { callbacks.onDeleteLogEntry(entry.id) },
                            listState = listState,
                            listIndex = idx,
                            itemHeight = 64.dp,
                            startMargin = 20.dp,
                            endMargin = 20.dp
                        )
                    }
                }
            }
        }
        }

        StickyBlurredPageHeader(
            title = "日志",
            menuActions = menuActions,
            modifier = Modifier.align(Alignment.TopCenter)
        )
    }

    selectedLogEntry?.let { entry ->
        LogEntryDetailDialog(
            entry = entry,
            onCopy = {
                callbacks.onCopyText("诊断日志", AppLogStore.formatSingleEntry(entry))
            },
            onDismiss = { selectedLogEntry = null }
        )
    }
}
