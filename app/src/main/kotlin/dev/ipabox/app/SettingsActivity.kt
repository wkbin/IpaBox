// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipabox.app.ui.theme.AppThemeState
import dev.ipabox.app.ui.theme.IpaBoxTheme
import dev.ipabox.app.ui.theme.IpaBoxThemeTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Container settings, graphics/performance toggles, diagnostics ZIP export,
 * and GPL-3.0-or-later attribution screen built with Jetpack Compose Material 3.
 */
class SettingsActivity : ComponentActivity() {
    enum class Page { MAIN, ABOUT, LICENSES, TEXT }

    companion object {
        @JvmStatic
        fun device(c: Context): String {
            val s = StringBuilder()
            s.append("- IpaBox: ").append(versionOf(c)).append('\n')
            s.append("- Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" (").append(Build.DEVICE).append(")\n")
            if (Build.VERSION.SDK_INT >= 31) {
                s.append("- SoC: ").append(Build.SOC_MANUFACTURER).append(' ').append(Build.SOC_MODEL).append('\n')
            } else {
                s.append("- Hardware: ").append(Build.HARDWARE).append('\n')
            }
            s.append("- Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
            s.append("- ROM: ").append(Build.DISPLAY).append('\n')
            s.append("- Kernel: ").append(Setup.kernelRelease()).append('\n')
            s.append("- Memory: ").append(Setup.bytes(Setup.totalMemory(c))).append('\n')
            s.append("- GPU: ").append(if (ContainerSettings.isGpuEnabled(c)) "on" else "off")
                .append(", 120Hz: ").append(if (ContainerSettings.isHighRefreshEnabled(c)) "on" else "off")
                .append(", DisableBackdropCompute: ")
                .append(if (ContainerSettings.isDisableBackdropCompute(c)) "on" else "off").append('\n')
            s.append("- Setup: ").append(if (Setup.needed(c)) "not done" else "done")
                .append(", runtime ").append(if (Kernel.hasFirmware(c)) "installed" else "not installed").append('\n')
            return s.toString()
        }

        private fun versionOf(c: Context): String {
            return try {
                c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: "0.2.0"
            } catch (_: PackageManager.NameNotFoundException) {
                "0.2.0"
            }
        }
    }

    private val currentPage = mutableStateOf(Page.MAIN)
    private val currentAsset = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState != null) {
            currentPage.value = Page.valueOf(savedInstanceState.getString("page", Page.MAIN.name))
            currentAsset.value = savedInstanceState.getString("text")
        }

        setContent {
            IpaBoxTheme {
                SettingsScreen(
                    page = currentPage.value,
                    textAsset = currentAsset.value,
                    version = versionOf(this),
                    onNavigate = { target, asset ->
                        currentAsset.value = asset
                        currentPage.value = target
                    },
                    onExit = { finish() },
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("page", currentPage.value.name)
        outState.putString("text", currentAsset.value)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(
    page: SettingsActivity.Page,
    textAsset: String?,
    version: String,
    onNavigate: (SettingsActivity.Page, String?) -> Unit,
    onExit: () -> Unit,
) {
    val context = LocalContext.current
    val activity = context as SettingsActivity
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()

    val handleBack = {
        when (page) {
            SettingsActivity.Page.MAIN -> onExit()
            SettingsActivity.Page.TEXT -> onNavigate(SettingsActivity.Page.LICENSES, null)
            else -> onNavigate(SettingsActivity.Page.MAIN, null)
        }
    }

    BackHandler(enabled = page != SettingsActivity.Page.MAIN) {
        handleBack()
    }

    LaunchedEffect(page, textAsset) {
        scrollState.scrollTo(0)
    }

    val title = when (page) {
        SettingsActivity.Page.MAIN -> stringResource(R.string.settings_title)
        SettingsActivity.Page.ABOUT -> stringResource(R.string.settings_about)
        SettingsActivity.Page.LICENSES -> stringResource(R.string.settings_licenses)
        SettingsActivity.Page.TEXT -> stringResource(
            if (textAsset == "LICENSE") R.string.licenses_gpl else R.string.licenses_notices,
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = handleBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = stringResource(R.string.back),
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
    ) { innerPadding ->
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(scrollState)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            when (page) {
                SettingsActivity.Page.MAIN -> {
                    var keepAlive by remember { mutableStateOf(ContainerSettings.isKeepAliveEnabled(context)) }
                    var autoPrewarm by remember { mutableStateOf(ContainerSettings.isAutoPrewarmEnabled(context)) }
                    var showSystemTools by remember { mutableStateOf(ContainerSettings.isShowSystemToolsEnabled(context)) }
                    var storageStats by remember { mutableStateOf<AppRegistry.StorageStats?>(null) }
                    var gpuEnabled by remember { mutableStateOf(ContainerSettings.isGpuEnabled(context)) }
                    var hzEnabled by remember { mutableStateOf(ContainerSettings.isHighRefreshEnabled(context)) }
                    var disableBackdrop by remember {
                        mutableStateOf(ContainerSettings.isDisableBackdropCompute(context))
                    }
                    var floatingBar by remember {
                        mutableStateOf(ContainerSettings.isFloatingBarEnabled(context))
                    }
                    var fillScreen by remember {
                        mutableStateOf(ContainerSettings.isFillScreenEnabled(context))
                    }
                    var collectingLogs by remember { mutableStateOf(false) }
                    var logError by remember { mutableStateOf<String?>(null) }
                    var devBridgeEnabled by remember {
                        mutableStateOf(ContainerSettings.isDevBridgeEnabled(context) || DevBridgeService.isRunning())
                    }
                    var devLanAllowed by remember {
                        mutableStateOf(ContainerSettings.isDevBridgeLanAllowed(context))
                    }
                    var devToken by remember { mutableStateOf(ContainerSettings.getDevBridgeToken(context)) }
                    var devEndpoint by remember { mutableStateOf(DevBridgeService.bindSummary(context)) }
                    var devRunning by remember { mutableStateOf(DevBridgeService.isRunning()) }
                    var checkingUpdate by remember { mutableStateOf(false) }
                    var updateDetail by remember { mutableStateOf<String?>(null) }
                    var updateError by remember { mutableStateOf<String?>(null) }
                    var availableUpdate by remember { mutableStateOf<UpdateChecker.ReleaseInfo?>(null) }
                    var autoCheckUpdate by remember {
                        mutableStateOf(ContainerSettings.isAutoCheckUpdateEnabled(context))
                    }
                    val lifecycleOwner = LocalLifecycleOwner.current

                    val notifLauncher = rememberLauncherForActivityResult(
                        contract = ActivityResultContracts.RequestPermission(),
                    ) { }

                    DisposableEffect(lifecycleOwner) {
                        val observer = LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_RESUME) {
                                devBridgeEnabled = ContainerSettings.isDevBridgeEnabled(context) || DevBridgeService.isRunning()
                                devRunning = DevBridgeService.isRunning()
                                devEndpoint = DevBridgeService.bindSummary(context)
                            }
                        }
                        lifecycleOwner.lifecycle.addObserver(observer)
                        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                    }

                    LaunchedEffect(Unit) {
                        storageStats = withContext(Dispatchers.IO) {
                            AppRegistry.computeStorageStats(appContext)
                        }
                        if (ContainerSettings.isDevBridgeEnabled(context) && !DevBridgeService.isRunning()) {
                            DevBridgeService.start(context)
                            delay(250)
                        }
                        devRunning = DevBridgeService.isRunning()
                        devEndpoint = DevBridgeService.bindSummary(context)
                    }

                    val themeMode = AppThemeState.current(context)
                    val themeOptions = listOf(
                        ContainerSettings.THEME_SYSTEM to R.string.theme_system,
                        ContainerSettings.THEME_LIGHT to R.string.theme_light,
                        ContainerSettings.THEME_DARK to R.string.theme_dark,
                    )
                    SettingsSectionLabel(stringResource(R.string.settings_appearance_group))
                    SettingsGroupCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.settings_theme_title),
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Text(
                                text = stringResource(R.string.settings_theme_detail),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                themeOptions.forEachIndexed { index, (mode, labelRes) ->
                                    SegmentedButton(
                                        selected = themeMode == mode,
                                        onClick = { AppThemeState.setMode(appContext, mode) },
                                        shape = SegmentedButtonDefaults.itemShape(
                                            index = index,
                                            count = themeOptions.size,
                                        ),
                                    ) {
                                        Text(
                                            text = stringResource(labelRes),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    SettingsSectionLabel(stringResource(R.string.settings_runtime_group))
                    SettingsGroupCard {
                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_keep_alive),
                            detail = stringResource(R.string.settings_keep_alive_detail),
                            checked = keepAlive,
                            onCheckedChange = { on ->
                                keepAlive = on
                                ContainerSettings.setKeepAliveEnabled(context, on)
                                if (on) {
                                    if (Build.VERSION.SDK_INT >= 33 &&
                                        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                                    ) {
                                        notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    }
                                    scope.launch(Dispatchers.IO) {
                                        if (Kernel.isRunning(appContext)) ContainerKeepAliveService.start(appContext)
                                    }
                                } else {
                                    ContainerKeepAliveService.stop(context)
                                }
                            },
                        )
                        HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_auto_prewarm),
                            detail = stringResource(R.string.settings_auto_prewarm_detail),
                            checked = autoPrewarm,
                            onCheckedChange = { on ->
                                autoPrewarm = on
                                ContainerSettings.setAutoPrewarmEnabled(context, on)
                            },
                        )
                        HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_show_system_tools),
                            detail = stringResource(R.string.settings_show_system_tools_detail),
                            checked = showSystemTools,
                            onCheckedChange = { on ->
                                showSystemTools = on
                                ContainerSettings.setShowSystemToolsEnabled(context, on)
                            },
                        )
                        HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
                        val statsText = storageStats?.let { st ->
                            stringResource(
                                R.string.settings_storage_detail,
                                Setup.bytes(st.runtimeBytes),
                                Setup.bytes(st.appsBytes),
                                Setup.bytes(st.dataBytes),
                                Setup.bytes(st.cacheBytes),
                            )
                        } ?: stringResource(R.string.settings_storage_calculating)
                        SettingsClickRow(
                            title = stringResource(R.string.settings_storage_label),
                            detail = statsText,
                            onClick = {
                                scope.launch {
                                    storageStats = withContext(Dispatchers.IO) {
                                        AppRegistry.computeStorageStats(appContext)
                                    }
                                }
                            },
                        )
                        HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
                        SettingsClickRow(
                            title = stringResource(R.string.settings_clear_cache),
                            detail = stringResource(R.string.settings_clear_cache_detail),
                            onClick = {
                                scope.launch(Dispatchers.IO) {
                                    val freed = AppRegistry.clearContainerCache(appContext)
                                    val updatedStats = AppRegistry.computeStorageStats(appContext)
                                    withContext(Dispatchers.Main) {
                                        storageStats = updatedStats
                                        Toast.makeText(
                                            context,
                                            context.getString(R.string.settings_cache_cleared, Setup.bytes(freed)),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                }
                            },
                        )
                        HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
                        SettingsClickRow(
                            title = stringResource(R.string.settings_app_permissions),
                            detail = stringResource(R.string.settings_app_permissions_detail),
                            onClick = {
                                try {
                                    context.startActivity(
                                        Intent(
                                            AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                            Uri.fromParts("package", context.packageName, null),
                                        ),
                                    )
                                } catch (_: RuntimeException) {
                                    context.startActivity(Intent(AndroidSettings.ACTION_SETTINGS))
                                }
                            },
                        )
                    }

                    SettingsSectionLabel(stringResource(R.string.settings_gpu_group))
                    SettingsGroupCard {
                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_gpu_enable),
                            detail = stringResource(R.string.settings_gpu_enable_detail),
                            checked = gpuEnabled,
                            onCheckedChange = {
                                gpuEnabled = it
                                ContainerSettings.setGpuEnabled(context, it)
                            },
                        )
                        HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_hz_enable),
                            detail = stringResource(R.string.settings_hz_enable_detail),
                            checked = hzEnabled,
                            onCheckedChange = {
                                hzEnabled = it
                                ContainerSettings.setHighRefreshEnabled(context, it)
                            },
                        )
                        HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_backdrop_disable),
                            detail = stringResource(R.string.settings_backdrop_disable_detail),
                            checked = disableBackdrop,
                            onCheckedChange = {
                                disableBackdrop = it
                                ContainerSettings.setDisableBackdropCompute(context, it)
                            },
                        )
                        HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_floating_bar),
                            detail = stringResource(R.string.settings_floating_bar_detail),
                            checked = floatingBar,
                            onCheckedChange = {
                                floatingBar = it
                                ContainerSettings.setFloatingBarEnabled(context, it)
                            },
                        )
                        HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_fill_screen),
                            detail = stringResource(R.string.settings_fill_screen_detail),
                            checked = fillScreen,
                            onCheckedChange = {
                                fillScreen = it
                                ContainerSettings.setFillScreenEnabled(context, it)
                            },
                        )
                    }

                    SettingsSectionLabel(stringResource(R.string.settings_dev_group))
                    SettingsGroupCard {
                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_dev_bridge),
                            detail = stringResource(R.string.settings_dev_bridge_detail),
                            checked = devBridgeEnabled,
                            onCheckedChange = { on ->
                                devBridgeEnabled = on
                                ContainerSettings.setDevBridgeEnabled(context, on)
                                if (on) {
                                    if (Build.VERSION.SDK_INT >= 33 &&
                                        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                                    ) {
                                        notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    }
                                    DevBridgeService.start(context)
                                    scope.launch {
                                        delay(250)
                                        devRunning = DevBridgeService.isRunning()
                                        devEndpoint = DevBridgeService.bindSummary(context)
                                    }
                                } else {
                                    DevBridgeService.stop(context)
                                    devRunning = false
                                    devEndpoint = DevBridgeService.bindSummary(context)
                                }
                            },
                        )
                        HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_dev_lan),
                            detail = stringResource(R.string.settings_dev_lan_detail),
                            checked = devLanAllowed,
                            onCheckedChange = { allowed ->
                                devLanAllowed = allowed
                                ContainerSettings.setDevBridgeLanAllowed(context, allowed)
                                DevBridgeService.restartIfRunning(context)
                                scope.launch {
                                    delay(250)
                                    devRunning = DevBridgeService.isRunning()
                                    devEndpoint = DevBridgeService.bindSummary(context)
                                }
                            },
                        )
                    }

                    if (devBridgeEnabled || devRunning) {
                        val hostOnly = devEndpoint.substringBefore(':')
                        val port = ContainerSettings.DEV_BRIDGE_PORT
                        val consoleUrl = if (devLanAllowed) "http://$devEndpoint" else "http://127.0.0.1:$port"
                        val cmdSnippet = if (devLanAllowed) {
                            "curl -fsSL $consoleUrl/tools/ipabox-dev -o ~/.local/bin/ipabox-dev && chmod +x ~/.local/bin/ipabox-dev\n" +
                                "ipabox-dev --host $hostOnly --token $devToken build-run --project App.xcodeproj --scheme App"
                        } else {
                            "adb forward tcp:$port tcp:$port\n" +
                                "curl -fsSL $consoleUrl/tools/ipabox-dev -o ~/.local/bin/ipabox-dev && chmod +x ~/.local/bin/ipabox-dev\n" +
                                "ipabox-dev build-run --project App.xcodeproj --scheme App"
                        }
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.padding(16.dp),
                            ) {
                                Text(
                                    text = stringResource(
                                        R.string.settings_dev_endpoint,
                                        if (devRunning) devEndpoint else stringResource(R.string.gpu_checking),
                                    ),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = IpaBoxThemeTokens.status.ok,
                                )
                                Text(
                                    text = stringResource(R.string.settings_dev_console_url, consoleUrl),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = stringResource(R.string.settings_dev_token_label, devToken),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                    FilledTonalButton(onClick = {
                                        context.getSystemService(ClipboardManager::class.java)
                                            ?.setPrimaryClip(ClipData.newPlainText("ipabox-token", devToken))
                                        Toast.makeText(context, R.string.settings_dev_token_copied, Toast.LENGTH_SHORT).show()
                                    }) {
                                        Text(stringResource(R.string.settings_dev_copy_token))
                                    }
                                }
                                SelectionContainer {
                                    Text(
                                        text = cmdSnippet,
                                        fontFamily = FontFamily.Monospace,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FilledTonalButton(onClick = {
                                        context.getSystemService(ClipboardManager::class.java)
                                            ?.setPrimaryClip(ClipData.newPlainText("ipabox-dev", cmdSnippet))
                                        Toast.makeText(context, R.string.phantom_copied, Toast.LENGTH_SHORT).show()
                                    }) {
                                        Text(stringResource(R.string.settings_dev_copy))
                                    }
                                    OutlinedButton(onClick = {
                                        devToken = ContainerSettings.regenerateDevBridgeToken(context)
                                        DevBridgeService.restartIfRunning(context)
                                        Toast.makeText(context, R.string.settings_dev_token_regenerated, Toast.LENGTH_SHORT).show()
                                    }) {
                                        Text(stringResource(R.string.settings_dev_regen_token))
                                    }
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))
                    SettingsGroupCard {
                        val detail = when {
                            collectingLogs -> stringResource(R.string.logs_collecting)
                            logError != null -> stringResource(R.string.logs_failed, logError ?: "")
                            else -> stringResource(R.string.settings_logs_detail)
                        }
                        val detailColor = if (logError != null) {
                            IpaBoxThemeTokens.status.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        SettingsClickRow(
                            title = stringResource(R.string.settings_logs),
                            detail = detail,
                            detailColor = detailColor,
                            onClick = {
                                if (collectingLogs) return@SettingsClickRow
                                collectingLogs = true
                                logError = null
                                scope.launch(Dispatchers.IO) {
                                    try {
                                        val zip = LogShare.collect(appContext)
                                        withContext(Dispatchers.Main) {
                                            collectingLogs = false
                                            LogShare.share(activity, zip)
                                        }
                                    } catch (e: Exception) {
                                        withContext(Dispatchers.Main) {
                                            collectingLogs = false
                                            logError = e.message ?: e.javaClass.simpleName
                                        }
                                    }
                                }
                            },
                        )
                    }

                    SettingsGroupCard {
                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_auto_check_update),
                            detail = stringResource(R.string.settings_auto_check_update_detail),
                            checked = autoCheckUpdate,
                            onCheckedChange = {
                                autoCheckUpdate = it
                                ContainerSettings.setAutoCheckUpdateEnabled(context, it)
                            },
                        )
                        HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
                        val updDetail = when {
                            checkingUpdate -> stringResource(R.string.update_checking)
                            updateError != null -> stringResource(R.string.update_check_failed, updateError ?: "")
                            updateDetail != null -> updateDetail
                            else -> stringResource(R.string.settings_check_update_detail, version)
                        }
                        val updColor = if (updateError != null) {
                            IpaBoxThemeTokens.status.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        SettingsClickRow(
                            title = stringResource(R.string.settings_check_update),
                            detail = updDetail,
                            detailColor = updColor,
                            onClick = {
                                if (checkingUpdate) return@SettingsClickRow
                                checkingUpdate = true
                                updateError = null
                                scope.launch {
                                    try {
                                        val rel = withContext(Dispatchers.IO) { UpdateChecker.check(appContext) }
                                        checkingUpdate = false
                                        if (rel.isNewer) {
                                            updateDetail = context.getString(R.string.update_found_short, rel.tag)
                                            availableUpdate = rel
                                        } else {
                                            val msg = context.getString(R.string.update_up_to_date, version)
                                            updateDetail = msg
                                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                        }
                                    } catch (e: Exception) {
                                        checkingUpdate = false
                                        updateError = e.message ?: e.javaClass.simpleName
                                    }
                                }
                            },
                        )
                        HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
                        SettingsClickRow(
                            title = stringResource(R.string.settings_about),
                            detail = stringResource(R.string.settings_version, version),
                            onClick = { onNavigate(SettingsActivity.Page.ABOUT, null) },
                        )
                        HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
                        SettingsClickRow(
                            title = stringResource(R.string.settings_licenses),
                            detail = "GPL-3.0-or-later",
                            onClick = { onNavigate(SettingsActivity.Page.LICENSES, null) },
                        )
                    }

                    availableUpdate?.let { info ->
                        UpdateDialog(
                            info = info,
                            currentVersion = version,
                            allowSkip = false,
                            onDismiss = { availableUpdate = null },
                        )
                    }
                }

                SettingsActivity.Page.ABOUT -> {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 12.dp),
                    ) {
                        AndroidView(
                            factory = { ctx ->
                                ImageView(ctx).apply {
                                    setImageDrawable(ctx.applicationInfo.loadIcon(ctx.packageManager))
                                }
                            },
                            modifier = Modifier.size(88.dp),
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = stringResource(R.string.app_name),
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = stringResource(R.string.settings_version, version),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = stringResource(R.string.about_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(R.string.about_firmware),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                SettingsActivity.Page.LICENSES -> {
                    Text(
                        text = stringResource(R.string.licenses_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SettingsGroupCard {
                        SettingsClickRow(
                            title = stringResource(R.string.licenses_gpl),
                            detail = "GPL-3.0-or-later",
                            onClick = { onNavigate(SettingsActivity.Page.TEXT, "LICENSE") },
                        )
                        if (hasAsset(context, "NOTICES.txt")) {
                            HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
                            SettingsClickRow(
                                title = stringResource(R.string.licenses_notices),
                                detail = null,
                                onClick = { onNavigate(SettingsActivity.Page.TEXT, "NOTICES.txt") },
                            )
                        }
                    }

                    SettingsSectionLabel(stringResource(R.string.licenses_components))
                    SettingsGroupCard {
                        SettingsClickRow(
                            title = "iDroid (tiann/iDroid)",
                            detail = "GPL-3.0-or-later",
                            onClick = { openUrl(context, "https://github.com/tiann/iDroid") },
                        )
                        HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
                        SettingsClickRow(
                            title = "reims-vgpu",
                            detail = "GPL-2.0-or-later OR LGPL-3.0-or-later",
                            onClick = { openUrl(context, "https://github.com/steelbrain/reims-vgpu") },
                        )
                        HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
                        SettingsClickRow(
                            title = "metal2vulkan",
                            detail = "GPL-2.0-or-later OR LGPL-3.0-or-later",
                            onClick = { openUrl(context, "https://github.com/steelbrain/metal2vulkan") },
                        )
                    }
                }

                SettingsActivity.Page.TEXT -> {
                    val assetName = textAsset ?: "LICENSE"
                    val content = remember(assetName) { readAsset(context, assetName) }
                    SelectionContainer {
                        Text(
                            text = content,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsSectionLabel(label: String) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 6.dp, top = 6.dp),
    )
}

@Composable
private fun SettingsGroupCard(content: @Composable () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            content()
        }
    }
}

@Composable
private fun SettingsClickRow(
    title: String,
    detail: String?,
    detailColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            if (detail != null) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(text = detail, style = MaterialTheme.typography.bodySmall, color = detailColor)
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        Icon(
            imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    detail: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

private fun hasAsset(context: Context, name: String): Boolean {
    return try {
        context.assets.open(name).close()
        true
    } catch (_: IOException) {
        false
    }
}

private fun readAsset(context: Context, name: String): String {
    return try {
        context.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }
    } catch (_: IOException) {
        context.getString(R.string.licenses_missing, name)
    }
}

private fun openUrl(context: Context, url: String) {
    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
}
