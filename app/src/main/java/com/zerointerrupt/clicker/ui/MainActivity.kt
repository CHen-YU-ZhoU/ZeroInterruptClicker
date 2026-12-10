package com.zerointerrupt.clicker.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.StatusBarManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.zerointerrupt.clicker.BuildConfig
import com.zerointerrupt.clicker.QuickTileService
import com.zerointerrupt.clicker.R
import com.zerointerrupt.clicker.model.ClickGlobalSettings
import com.zerointerrupt.clicker.overlay.HighRefreshRateHelper
import com.zerointerrupt.clicker.ui.components.PopupOverlayContainer
import com.zerointerrupt.clicker.ui.theme.ZeroInterruptTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()
    private lateinit var snackbarHostState: SnackbarHostState

    private val overlayPermLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        viewModel.syncFromStorageAndSystem()
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        viewModel.syncFromStorageAndSystem()
    }

    private val batteryOptLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        viewModel.syncFromStorageAndSystem()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        HighRefreshRateHelper.applyToActivityWindow(this)
        handleOpenTabIntent(intent)
        reconcileLauncherIconMode()

        setContent {
            val state by viewModel.uiState.collectAsState()
            val requestedTab by viewModel.requestedTab.collectAsState()
            val pendingUpdateRelease by viewModel.pendingUpdateRelease.collectAsState()
            val scope = rememberCoroutineScope()
            snackbarHostState = remember { SnackbarHostState() }

            LaunchedEffect(viewModel) {
                viewModel.effects.collect { effect ->
                    handleUiEffect(scope, effect)
                }
            }

            val darkTheme = when (state.themeMode) {
                ClickGlobalSettings.THEME_DARK -> true
                ClickGlobalSettings.THEME_LIGHT -> false
                else -> isSystemInDarkTheme()
            }

            LaunchedEffect(darkTheme) {
                enableEdgeToEdge(
                    statusBarStyle = if (darkTheme) {
                        SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                    },
                    navigationBarStyle = if (darkTheme) {
                        SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                    }
                )
            }

            ZeroInterruptTheme(
                darkTheme = darkTheme,
                dynamicColor = state.dynamicColor
            ) {
                PopupOverlayContainer {
                    MainScreen(
                        state = state,
                        callbacks = viewModel.callbacks,
                        snackbarHostState = snackbarHostState,
                        requestedTab = requestedTab,
                        onConsumeRequestedTab = viewModel::consumeRequestedTab,
                        onCurrentTabChanged = viewModel::onCurrentTabChanged
                    )

                    pendingUpdateRelease?.let { release ->
                        val cs = MaterialTheme.colorScheme
                        AlertDialog(
                            onDismissRequest = viewModel::dismissUpdateDialog,
                            title = {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        text = "发现新版本 ${release.tagName}",
                                        style = MaterialTheme.typography.titleLarge,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Surface(
                                        shape = CircleShape,
                                        color = cs.secondaryContainer
                                    ) {
                                        Text(
                                            text = if (release.viaMirror) {
                                                "v${BuildConfig.VERSION_NAME} → ${release.tagName} · 镜像加速"
                                            } else {
                                                "v${BuildConfig.VERSION_NAME} → ${release.tagName}"
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = cs.onSecondaryContainer,
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                                        )
                                    }
                                }
                            },
                            text = {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 260.dp)
                                        .verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    if (release.releaseName.isNotBlank() && release.releaseName != release.tagName) {
                                        Text(
                                            text = release.releaseName,
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                    Text(
                                        text = release.body.ifBlank { "包含最新功能优化与问题修复，点击下方按钮即可下载安装。" },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant
                                    )
                                }
                            },
                            confirmButton = {
                                Button(
                                    onClick = { viewModel.downloadUpdateRelease(release) },
                                    shape = CircleShape
                                ) {
                                    Text(
                                        text = if (release.apkDownloadUrl != null) "下载 APK" else "前往下载",
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            },
                            dismissButton = {
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    TextButton(onClick = { viewModel.ignoreUpdateRelease(release.tagName) }) {
                                        Text("忽略此版")
                                    }
                                    TextButton(onClick = viewModel::dismissUpdateDialog) {
                                        Text("稍后")
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOpenTabIntent(intent)
    }

    private fun handleOpenTabIntent(intent: Intent?) {
        val tabName = intent?.getStringExtra(EXTRA_OPEN_TAB) ?: return
        val match = MainTab.entries.firstOrNull { it.name == tabName } ?: return
        viewModel.requestTab(match)
        intent.removeExtra(EXTRA_OPEN_TAB)
    }

    override fun onResume() {
        super.onResume()
        isResumedInForeground = true
        HighRefreshRateHelper.applyToActivityWindow(this)
        viewModel.onActivityResume()
    }

    override fun onPause() {
        isResumedInForeground = false
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        HighRefreshRateHelper.applyToActivityWindow(this)
        viewModel.onConfigurationChanged()
    }

    private fun handleUiEffect(scope: CoroutineScope, effect: MainUiEffect) {
        when (effect) {
            is MainUiEffect.ShowMessage -> showMessage(scope, effect.message)
            is MainUiEffect.CopyToClipboard -> copyToClipboard(scope, effect.label, effect.text)
            is MainUiEffect.ShowUndoDeleteTarget -> {
                if (!::snackbarHostState.isInitialized) return
                scope.launch {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    val res = snackbarHostState.showSnackbar(
                        message = "已删除一个步骤",
                        actionLabel = "撤销",
                        duration = SnackbarDuration.Short
                    )
                    if (res == SnackbarResult.ActionPerformed) {
                        viewModel.undoDeleteTarget(effect.record)
                    }
                }
            }
            is MainUiEffect.ShowUndoDeletePresets -> {
                if (!::snackbarHostState.isInitialized) return
                scope.launch {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    val res = snackbarHostState.showSnackbar(
                        message = effect.snapshot.message,
                        actionLabel = "撤销",
                        duration = SnackbarDuration.Long
                    )
                    if (res == SnackbarResult.ActionPerformed) {
                        viewModel.undoDeletePresets(effect.snapshot)
                    }
                }
            }
            MainUiEffect.OpenOverlayPermissionSettings -> openOverlayPermissionSettings()
            MainUiEffect.RequestNotificationPermission -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            MainUiEffect.OpenBatteryOptimizationSettings -> openBatteryOptimizationSettings(scope)
            MainUiEffect.RequestAddQuickTile -> requestAddQuickSettingsTile(scope)
            is MainUiEffect.SwitchLauncherIcon -> switchLauncherIcon(scope, effect.mode)
            is MainUiEffect.OpenExternalUrl -> openExternalUrl(scope, effect.url)
            MainUiEffect.DismissCurrentSnackbar -> {
                if (::snackbarHostState.isInitialized) {
                    snackbarHostState.currentSnackbarData?.dismiss()
                }
            }
        }
    }

    private fun showMessage(scope: CoroutineScope, message: String) {
        if (!::snackbarHostState.isInitialized) return
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message)
        }
    }

    private fun copyToClipboard(scope: CoroutineScope, label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        showMessage(scope, "已复制 $label")
    }

    private fun resolveActiveAliasFromPackageManager(): Int {
        return try {
            val candidates = listOf(
                "$packageName.LauncherLightAlias" to ClickGlobalSettings.LAUNCHER_LIGHT,
                "$packageName.LauncherDarkAlias" to ClickGlobalSettings.LAUNCHER_DARK,
                "$packageName.LauncherSystemAlias" to ClickGlobalSettings.LAUNCHER_SYSTEM
            )
            for ((cls, mode) in candidates) {
                val st = packageManager.getComponentEnabledSetting(ComponentName(this, cls))
                if (st == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                    return mode
                }
            }
            ClickGlobalSettings.LAUNCHER_SYSTEM
        } catch (_: Throwable) {
            ClickGlobalSettings.LAUNCHER_SYSTEM
        }
    }

    private fun reconcileLauncherIconMode() {
        val repo = viewModel.settingsRepository
        val currentSettings = repo.loadSettings()
        val resolvedMode = if (repo.hasLauncherIconModePref()) {
            currentSettings.launcherIconMode
        } else {
            val detected = resolveActiveAliasFromPackageManager()
            repo.saveSettings(currentSettings.copy(launcherIconMode = detected))
            detected
        }
        applyLauncherIconComponents(resolvedMode)
    }

    private fun applyLauncherIconComponents(mode: Int) {
        val entries = listOf(
            ClickGlobalSettings.LAUNCHER_SYSTEM to ComponentName(this, "$packageName.LauncherSystemAlias"),
            ClickGlobalSettings.LAUNCHER_DARK to ComponentName(this, "$packageName.LauncherDarkAlias"),
            ClickGlobalSettings.LAUNCHER_LIGHT to ComponentName(this, "$packageName.LauncherLightAlias")
        )
        val safeMode = mode.coerceIn(
            ClickGlobalSettings.LAUNCHER_SYSTEM,
            ClickGlobalSettings.LAUNCHER_LIGHT
        )
        for ((entryMode, component) in entries) {
            val desiredState = if (entryMode == safeMode) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            if (packageManager.getComponentEnabledSetting(component) != desiredState) {
                packageManager.setComponentEnabledSetting(
                    component,
                    desiredState,
                    PackageManager.DONT_KILL_APP
                )
            }
        }
    }

    private fun switchLauncherIcon(scope: CoroutineScope, mode: Int) {
        val safeMode = mode.coerceIn(
            ClickGlobalSettings.LAUNCHER_SYSTEM,
            ClickGlobalSettings.LAUNCHER_LIGHT
        )
        try {
            applyLauncherIconComponents(safeMode)
            viewModel.saveLauncherIconMode(safeMode)
            val modeLabel = when (safeMode) {
                ClickGlobalSettings.LAUNCHER_DARK -> "深色"
                ClickGlobalSettings.LAUNCHER_LIGHT -> "浅色"
                else -> "跟随系统"
            }
            showMessage(scope, "桌面图标已设为「$modeLabel」，返回桌面后生效")
        } catch (t: Throwable) {
            showMessage(scope, "切换图标失败: ${t.message ?: "未知错误"}")
        }
    }

    private fun openExternalUrl(scope: CoroutineScope, url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            showMessage(scope, "无法打开下载链接")
        }
    }

    private fun openOverlayPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        overlayPermLauncher.launch(intent)
    }

    @SuppressLint("BatteryLife")
    private fun openBatteryOptimizationSettings(scope: CoroutineScope) {
        try {
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            batteryOptLauncher.launch(intent)
        } catch (_: Throwable) {
            try {
                batteryOptLauncher.launch(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Throwable) {
                showMessage(scope, "请在系统应用信息中将本应用设为「无限制」省电策略")
            }
        }
    }

    @SuppressLint("WrongConstant")
    private fun requestAddQuickSettingsTile(scope: CoroutineScope) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val sbm = getSystemService(StatusBarManager::class.java)
            if (sbm == null) {
                showMessage(scope, "当前系统不支持自动添加磁贴，请在下拉栏手动编辑添加")
                return
            }
            try {
                sbm.requestAddTileService(
                    ComponentName(this, QuickTileService::class.java),
                    getString(R.string.tile_label),
                    Icon.createWithResource(this, R.drawable.ic_tile),
                    mainExecutor
                ) { resultCode ->
                    val msg = when (resultCode) {
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "已添加到下拉快捷设置磁贴"
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "磁贴已在状态栏中"
                        else -> "已取消添加（或可在下拉栏手工添加）"
                    }
                    showMessage(scope, msg)
                }
            } catch (_: Throwable) {
                showMessage(scope, "请在系统下拉通知栏点击编辑，添加「零断触悬浮窗」磁贴")
            }
        } else {
            showMessage(scope, "请下拉系统状态栏点击编辑，添加「零断触悬浮窗」快捷磁贴")
        }
    }

    companion object {
        const val EXTRA_OPEN_TAB = "open_tab"

        @Volatile
        var isResumedInForeground: Boolean = false
    }
}
