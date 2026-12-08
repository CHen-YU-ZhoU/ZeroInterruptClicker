package com.zerointerrupt.clicker.data

import android.content.Context
import com.zerointerrupt.clicker.model.ActionType
import com.zerointerrupt.clicker.model.ClickConfigStore
import com.zerointerrupt.clicker.model.ClickPreset
import com.zerointerrupt.clicker.model.ClickTarget
import com.zerointerrupt.clicker.model.ExecutionMode

/**
 * Repository encapsulating preset & target step CRUD, import/export, and remapping operations.
 */
class PresetRepository(context: Context) {
    private val appContext: Context = context.applicationContext

    data class DeletedTargetRecord(
        val presetId: String,
        val target: ClickTarget,
        val index: Int
    )

    data class DeletedPresetsSnapshot(
        val presets: List<ClickPreset>,
        val activePresetId: String,
        val message: String
    )

    fun loadPresetsForScreen(screenWidthPx: Int, screenHeightPx: Int): List<ClickPreset> {
        val presets = ClickConfigStore.loadPresets(appContext)
        presets.forEach { preset ->
            preset.targets.forEach { target ->
                target.remapToScreen(screenWidthPx, screenHeightPx)
            }
        }
        return presets
    }

    fun loadPresets(): List<ClickPreset> = ClickConfigStore.loadPresets(appContext)

    fun getActivePresetId(): String = ClickConfigStore.getActivePresetId(appContext)

    fun setActivePresetId(presetId: String) {
        ClickConfigStore.setActivePresetId(appContext, presetId)
    }

    fun cycleActivePreset(delta: Int): Boolean {
        val presets = ClickConfigStore.loadPresets(appContext).filter { !it.isFrozen }
        if (presets.size <= 1) return false
        val activeId = ClickConfigStore.getActivePresetId(appContext)
        val idx = presets.indexOfFirst { it.id == activeId }.coerceAtLeast(0)
        val nextIdx = Math.floorMod(idx + delta, presets.size)
        ClickConfigStore.setActivePresetId(appContext, presets[nextIdx].id)
        return true
    }

    fun createPreset(name: String, copyCurrent: Boolean): ClickPreset {
        val active = ClickConfigStore.getActivePreset(appContext)
        val baseTargets = if (copyCurrent) active.targets else emptyList()
        val mode = if (copyCurrent) active.executionMode else ExecutionMode.CONCURRENT
        return ClickConfigStore.createPreset(
            context = appContext,
            name = name,
            initialTargets = baseTargets,
            executionMode = mode,
            presetLoopCount = if (copyCurrent) active.presetLoopCount else 0,
            playbackSpeed = if (copyCurrent) active.playbackSpeed else 1.0f,
            isRawMacro = copyCurrent && active.isRawMacro,
            rawMacroJson = if (copyCurrent && active.isRawMacro) active.rawMacroJson else "",
            activate = true
        )
    }

    fun renamePreset(presetId: String, newName: String) {
        ClickConfigStore.renamePreset(appContext, presetId, newName)
    }

    fun deletePreset(presetId: String): Boolean = ClickConfigStore.deletePreset(appContext, presetId)

    fun deletePresetWithSnapshot(presetId: String): DeletedPresetsSnapshot? {
        val before = ClickConfigStore.loadPresets(appContext).map { p ->
            p.copy(targets = p.targets.map { it.copy() }.toMutableList())
        }
        val activeBefore = ClickConfigStore.getActivePresetId(appContext)
        val removedName = before.firstOrNull { it.id == presetId }?.name ?: "方案"
        if (!ClickConfigStore.deletePreset(appContext, presetId)) return null
        return DeletedPresetsSnapshot(
            presets = before,
            activePresetId = activeBefore,
            message = "已删除方案「$removedName」"
        )
    }

    fun batchDeletePresetsWithSnapshot(presetIds: Set<String>): Pair<Int, DeletedPresetsSnapshot?> {
        val before = ClickConfigStore.loadPresets(appContext).map { p ->
            p.copy(targets = p.targets.map { it.copy() }.toMutableList())
        }
        val activeBefore = ClickConfigStore.getActivePresetId(appContext)
        val deleted = ClickConfigStore.deletePresetsBatch(appContext, presetIds)
        if (deleted <= 0) return 0 to null
        return deleted to DeletedPresetsSnapshot(
            presets = before,
            activePresetId = activeBefore,
            message = "已删除选中的 $deleted 个方案"
        )
    }

    fun restorePresetsSnapshot(snapshot: DeletedPresetsSnapshot): Boolean =
        ClickConfigStore.restorePresetsSnapshot(appContext, snapshot.presets, snapshot.activePresetId)

    fun setPresetGroup(presetId: String, groupName: String): Boolean =
        ClickConfigStore.setPresetGroup(appContext, presetId, groupName)

    fun renamePresetGroup(oldName: String, newName: String): Int =
        ClickConfigStore.renamePresetGroup(appContext, oldName, newName)

    fun deletePresetGroup(groupName: String): Int =
        ClickConfigStore.deletePresetGroup(appContext, groupName)

    fun applySpeedToPreset(
        presetId: String,
        speedMultiplier: Float,
        screenWidthPx: Int,
        screenHeightPx: Int
    ): Boolean = ClickConfigStore.applySpeedToPreset(appContext, presetId, speedMultiplier, screenWidthPx, screenHeightPx)

    fun setPresetExecutionMode(presetId: String, mode: ExecutionMode) {
        ClickConfigStore.setPresetExecutionMode(appContext, presetId, mode)
    }

    fun setPresetLoopCount(presetId: String, loopCount: Int) {
        ClickConfigStore.setPresetLoopCount(appContext, presetId, loopCount)
    }

    fun exportPresetToJson(preset: ClickPreset): String =
        ClickConfigStore.exportPresetToJson(preset)

    fun importPresetFromJson(rawJson: String, screenWidthPx: Int, screenHeightPx: Int): ClickPreset? =
        ClickConfigStore.importPresetFromJson(appContext, rawJson, screenWidthPx, screenHeightPx)

    fun importPresetFromScript(rawScript: String, screenWidthPx: Int, screenHeightPx: Int): ClickPreset? =
        ClickConfigStore.importPresetFromScript(appContext, rawScript, screenWidthPx, screenHeightPx)

    fun exportAllPresetsBundle(): Pair<Int, String> {
        val presets = ClickConfigStore.loadPresets(appContext)
        val activeId = ClickConfigStore.getActivePresetId(appContext)
        return presets.size to ClickConfigStore.exportPresetsBundleToJson(presets, activeId)
    }

    fun batchImportPresetsFromJson(rawJson: String, screenWidthPx: Int, screenHeightPx: Int): List<ClickPreset> =
        ClickConfigStore.importPresetsBatchFromJson(appContext, rawJson, screenWidthPx, screenHeightPx)

    fun batchDeletePresets(presetIds: Set<String>): Int =
        ClickConfigStore.deletePresetsBatch(appContext, presetIds)

    fun applyPresetFreezeStates(frozenIds: Set<String>): Int =
        ClickConfigStore.applyPresetFreezeStates(appContext, frozenIds)

    fun savePresetTarget(
        existingId: Int?,
        x: Float,
        y: Float,
        intervalMs: Long,
        pressMs: Long,
        jitter: Boolean,
        enabled: Boolean,
        actionType: ActionType,
        endX: Float,
        endY: Float,
        swipeDurationMs: Long,
        repeatCount: Int,
        refPresetId: String,
        subDurationMs: Long,
        triggerTargetZone: Boolean,
        screenWidthPx: Int,
        screenHeightPx: Int
    ) {
        val settings = ClickConfigStore.loadSettings(appContext)
        val current = ClickConfigStore.loadTargetsForScreen(appContext, screenWidthPx, screenHeightPx)
        val nextId = (current.maxOfOrNull { it.id } ?: 0) + 1
        val resolvedInterval = if (actionType == ActionType.TAP) settings.defaultIntervalMs else intervalMs
        val resolvedPress = if (actionType == ActionType.TAP) settings.defaultPressDurationMs else pressMs
        val safeRepeat = repeatCount.coerceIn(ClickTarget.MIN_REPEAT_COUNT, ClickTarget.MAX_REPEAT_COUNT)
        val safeSubDur = subDurationMs.coerceIn(ClickTarget.MIN_SUB_DURATION_MS, ClickTarget.MAX_SUB_DURATION_MS)
        if (existingId == null) {
            val target = ClickTarget(
                id = nextId,
                index = current.size + 1,
                x = x,
                y = y,
                intervalMs = resolvedInterval,
                pressDurationMs = resolvedPress,
                microJitter = jitter,
                enabled = enabled,
                actionType = actionType,
                endX = endX,
                endY = endY,
                swipeDurationMs = swipeDurationMs,
                repeatCount = safeRepeat,
                refPresetId = refPresetId,
                subDurationMs = safeSubDur,
                triggerTargetZone = triggerTargetZone
            ).apply {
                if (actionType != ActionType.SUB_PRESET) {
                    setStartPixel(x, y, screenWidthPx, screenHeightPx)
                    setEndPixel(endX, endY, screenWidthPx, screenHeightPx)
                }
            }
            current += target
        } else {
            val idx = current.indexOfFirst { it.id == existingId }
            if (idx >= 0) {
                val updated = current[idx].copy(
                    intervalMs = resolvedInterval,
                    pressDurationMs = resolvedPress,
                    microJitter = jitter,
                    enabled = enabled,
                    actionType = actionType,
                    swipeDurationMs = swipeDurationMs,
                    repeatCount = safeRepeat,
                    refPresetId = refPresetId,
                    subDurationMs = safeSubDur,
                    triggerTargetZone = triggerTargetZone
                ).apply {
                    if (actionType != ActionType.SUB_PRESET) {
                        setStartPixel(x, y, screenWidthPx, screenHeightPx)
                        setEndPixel(endX, endY, screenWidthPx, screenHeightPx)
                    }
                }
                current[idx] = updated
            }
        }
        ClickConfigStore.saveTargets(appContext, current)
    }

    fun togglePresetTargetEnabled(
        targetId: Int,
        enabled: Boolean,
        screenWidthPx: Int,
        screenHeightPx: Int
    ): Boolean {
        val current = ClickConfigStore.loadTargetsForScreen(appContext, screenWidthPx, screenHeightPx)
        val idx = current.indexOfFirst { it.id == targetId }
        if (idx < 0) return false
        current[idx] = current[idx].copy(enabled = enabled)
        ClickConfigStore.saveTargets(appContext, current)
        return true
    }

    fun deletePresetTarget(
        targetId: Int,
        screenWidthPx: Int,
        screenHeightPx: Int
    ): DeletedTargetRecord? {
        val presetId = ClickConfigStore.getActivePresetId(appContext)
        val current = ClickConfigStore.loadTargetsForScreen(appContext, screenWidthPx, screenHeightPx)
        val removedIdx = current.indexOfFirst { it.id == targetId }
        if (removedIdx < 0) return null
        val removedTarget = current.removeAt(removedIdx).copy()
        ClickConfigStore.saveTargets(appContext, current)
        return DeletedTargetRecord(presetId = presetId, target = removedTarget, index = removedIdx)
    }

    fun restoreTarget(record: DeletedTargetRecord): Boolean =
        ClickConfigStore.restoreTargetAt(appContext, record.presetId, record.target, record.index)
}
