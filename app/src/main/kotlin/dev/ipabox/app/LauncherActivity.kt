// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.AddToHomeScreen
import androidx.compose.material.icons.outlined.Calculate
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipabox.app.ui.theme.IpaBoxTheme
import dev.ipabox.app.ui.theme.IpaBoxThemeTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * iOS app container manager built with Jetpack Compose Material 3:
 * IPA import/install, container start/stop, per-app launch/pin/clear-data/uninstall.
 */
class LauncherActivity : ComponentActivity() {
    private val refreshSignal = mutableIntStateOf(0)
    private val pendingOtaUrl = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!isTaskRoot &&
            intent?.action == Intent.ACTION_MAIN &&
            intent.hasCategory(Intent.CATEGORY_LAUNCHER)
        ) {
            finish()
            return
        }
        if (savedInstanceState == null && intent?.action == HomeShortcuts.ACTION_LAUNCH_APP) {
            handleShortcutLaunch(intent)
            finish()
            return
        }
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            handleIncomingIntent(intent)
        }
        setContent {
            IpaBoxTheme {
                LauncherScreen(
                    activity = this,
                    refreshTick = refreshSignal.intValue,
                    version = versionName(),
                    incomingOtaUrl = pendingOtaUrl.value,
                    onConsumeIncomingOta = { pendingOtaUrl.value = null },
                    onTriggerRefresh = { refreshSignal.intValue++ },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(incoming: Intent?) {
        if (incoming == null) return
        val action = incoming.action
        if (IpaInstaller.ACTION == action) {
            setIntent(Intent())
            handleIpaInstall(incoming)
        } else if (OtaInstaller.ACTION_OTA == action) {
            val raw = incoming.dataString ?: incoming.getStringExtra(Intent.EXTRA_TEXT)
            setIntent(Intent())
            if (Setup.needed(this)) {
                Toast.makeText(this, R.string.ipa_no_ios, Toast.LENGTH_LONG).show()
                startActivity(Intent(this, SetupActivity::class.java))
                return
            }
            pendingOtaUrl.value = raw ?: ""
        } else if (HomeShortcuts.ACTION_LAUNCH_APP == action) {
            handleShortcutLaunch(incoming)
        }
    }

    private fun handleShortcutLaunch(incoming: Intent) {
        val bundleId = incoming.getStringExtra(ContainerActivity.EXTRA_BUNDLE_ID)
        val appName = incoming.getStringExtra(ContainerActivity.EXTRA_APP_NAME)
        setIntent(Intent())
        if (Setup.needed(this)) {
            startActivity(Intent(this, SetupActivity::class.java))
            return
        }
        if (!bundleId.isNullOrEmpty()) {
            if (!AppRegistry.isInstalled(this, bundleId)) {
                HomeShortcuts.removeForApp(this, bundleId)
                Toast.makeText(this, R.string.shortcut_app_uninstalled, Toast.LENGTH_LONG).show()
                return
            }
            launchIosApp(this, bundleId, appName ?: bundleId)
        }
    }

    internal fun handleIpaInstall(installIntent: Intent) {
        val appCtx = applicationContext
        IpaInstaller.handle(this, installIntent) {
            val bootState = Kernel.boot(appCtx)
            runOnUiThread {
                val msg = if (bootState == Kernel.State.FAILED) R.string.status_failed else R.string.ipa_installed_bg
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                refreshSignal.intValue++
            }
            for (delayMs in longArrayOf(2000L, 3000L, 5000L)) {
                try {
                    Thread.sleep(delayMs)
                } catch (_: InterruptedException) {
                    break
                }
                runOnUiThread { refreshSignal.intValue++ }
            }
        }
    }

    internal fun scheduleDelayedRefresh() {
        val appCtx = applicationContext
        Thread({
            for (delayMs in longArrayOf(2000L, 3000L, 5000L)) {
                try {
                    Thread.sleep(delayMs)
                } catch (_: InterruptedException) {
                    break
                }
                if (isDestroyed) break
                runOnUiThread { refreshSignal.intValue++ }
            }
            if (!Kernel.isRunning(appCtx)) Kernel.boot(appCtx)
        }, "ota-refresh").start()
    }

    private fun versionName(): String {
        return try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "0.2.1"
        } catch (_: PackageManager.NameNotFoundException) {
            "0.2.1"
        }
    }
}

private enum class AppConfirmAction { CLEAR_DATA, UNINSTALL }

private data class SetupDownloadProgress(
    val active: Boolean,
    val indeterminate: Boolean,
    val fraction: Float,
    val headline: String,
    val detail: String,
)

private fun readSetupDownloadProgress(c: Context): SetupDownloadProgress? {
    val running = DownloadService.running()
    val local = DownloadService.localRunning()
    if (!running && !local) return null

    if (DownloadService.installing() || local) {
        val inst = FirmwareInstall.status
        val total = FirmwareInstall.total().toFloat().coerceAtLeast(1f)
        val fraction = (inst.done.toFloat() / total).coerceIn(0f, 1f)
        val pct = (fraction * 100f).toInt()
        val detail = if (inst.rate > 0.0) {
            c.getString(R.string.time_left, Setup.duration(c, ((FirmwareInstall.total() - inst.done) / inst.rate).toLong()))
        } else {
            c.getString(R.string.install_keep_open)
        }
        return SetupDownloadProgress(
            active = true,
            indeterminate = false,
            fraction = fraction,
            headline = "${SetupActivity.installStep(c)} · $pct%",
            detail = detail,
        )
    }

    val dl = FirmwareDownload.status
    val totalStr = Setup.bytes(FirmwareDownload.TOTAL)
    val fraction = (dl.done.toFloat() / FirmwareDownload.TOTAL.toFloat()).coerceIn(0f, 1f)
    val pct = String.format(Locale.ROOT, "%.1f%%", fraction * 100f)
    val headline = "${c.getString(R.string.firmware_progress, Setup.bytes(dl.done), totalStr)} · $pct"
    val detail = when (dl.phase) {
        FirmwareDownload.Phase.CONNECTING -> c.getString(R.string.firmware_connecting)
        FirmwareDownload.Phase.VERIFYING -> c.getString(R.string.firmware_verifying)
        FirmwareDownload.Phase.WAITING -> c.getString(R.string.firmware_waiting, dl.retryIn)
        FirmwareDownload.Phase.DOWNLOADING -> if (dl.speed > 0.0) {
            c.getString(
                R.string.firmware_speed,
                Setup.bytes(dl.speed.toLong()),
                Setup.duration(c, ((FirmwareDownload.TOTAL - dl.done) / dl.speed).toLong()),
            )
        } else ""
        else -> ""
    }
    val indet = dl.phase == FirmwareDownload.Phase.CONNECTING || dl.phase == FirmwareDownload.Phase.VERIFYING
    return SetupDownloadProgress(
        active = true,
        indeterminate = indet,
        fraction = fraction,
        headline = headline,
        detail = detail,
    )
}

private data class LauncherSnapshot(
    val loaded: Boolean = false,
    val setupNeeded: Boolean = false,
    val running: Boolean = false,
    val gpuEnabled: Boolean = true,
    val showSystemTools: Boolean = true,
    val userApps: List<AppRegistry.AppInfo> = emptyList(),
    val systemApps: List<AppRegistry.AppInfo> = emptyList(),
)

private fun launchIosApp(context: Context, bundleId: String, displayName: String) {
    if (!ContainerBridge.hasDirectLaunchDaemon(context)) {
        Toast.makeText(
            context,
            context.getString(R.string.direct_launch_fallback, displayName),
            Toast.LENGTH_LONG,
        ).show()
    }
    val i = Intent(context, ContainerActivity::class.java)
        .putExtra(ContainerActivity.EXTRA_BUNDLE_ID, bundleId)
        .putExtra(ContainerActivity.EXTRA_APP_NAME, displayName)
    context.startActivity(i)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LauncherScreen(
    activity: LauncherActivity,
    refreshTick: Int,
    version: String,
    incomingOtaUrl: String?,
    onConsumeIncomingOta: () -> Unit,
    onTriggerRefresh: () -> Unit,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var state by remember { mutableStateOf(LauncherSnapshot()) }
    var resumeCount by remember { mutableIntStateOf(0) }
    var statusTick by remember { mutableIntStateOf(0) }
    var containerRunning by remember { mutableStateOf(false) }
    var setupProgress by remember { mutableStateOf<SetupDownloadProgress?>(null) }
    var selectedAppMenu by remember { mutableStateOf<AppRegistry.AppInfo?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var pendingConfirm by remember { mutableStateOf<Pair<AppRegistry.AppInfo, AppConfirmAction>?>(null) }
    var showOtaDialog by remember { mutableStateOf(false) }
    var otaInitialUrl by remember { mutableStateOf("") }
    var availableUpdate by remember { mutableStateOf<UpdateChecker.ReleaseInfo?>(null) }
    var userStoppedThisSession by remember { mutableStateOf(false) }
    var prewarmAttempted by remember { mutableStateOf(false) }
    var lastShortcutSig by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        if (!prewarmAttempted && ContainerSettings.isAutoPrewarmEnabled(appContext)) {
            prewarmAttempted = true
            val booted = withContext(Dispatchers.IO) {
                if (Setup.needed(appContext) || Kernel.isRunning(appContext)) false
                else Kernel.boot(appContext) == Kernel.State.RUNNING
            }
            if (booted) statusTick++
        }
    }

    LaunchedEffect(Unit) {
        if (!ContainerSettings.isAutoCheckUpdateEnabled(appContext)) return@LaunchedEffect
        delay(800)
        val info = withContext(Dispatchers.IO) {
            if (!UpdateChecker.shouldAutoCheck(appContext)) return@withContext null
            try {
                val rel = UpdateChecker.check(appContext)
                UpdateChecker.markAutoChecked(appContext)
                if (rel.isNewer && !UpdateChecker.isIgnored(appContext, rel.tag)) rel else null
            } catch (_: Exception) {
                null
            }
        }
        if (info != null) availableUpdate = info
    }

    LaunchedEffect(incomingOtaUrl) {
        if (incomingOtaUrl != null) {
            otaInitialUrl = incomingOtaUrl
            showOtaDialog = true
            onConsumeIncomingOta()
        }
    }

    LaunchedEffect(state.loaded, state.setupNeeded, resumeCount) {
        if (!state.loaded || !state.setupNeeded) {
            setupProgress = null
            return@LaunchedEffect
        }
        while (isActive) {
            val nextProg = readSetupDownloadProgress(appContext)
            setupProgress = nextProg
            if (nextProg == null && Kernel.hasFirmware(appContext)) {
                onTriggerRefresh()
                break
            }
            delay(500)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeCount++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(resumeCount, refreshTick, statusTick) {
        containerRunning = withContext(Dispatchers.IO) {
            !Setup.needed(appContext) && Kernel.isRunning(appContext)
        }
    }

    LaunchedEffect(resumeCount, refreshTick) {
        val prevSig = lastShortcutSig
        val result = withContext(Dispatchers.IO) {
            val setupNeeded = Setup.needed(appContext)
            val gpu = ContainerSettings.isGpuEnabled(appContext)
            val showSystemTools = ContainerSettings.isShowSystemToolsEnabled(appContext)
            val userApps = if (setupNeeded) emptyList() else AppRegistry.scanUserApps(appContext)
            val systemApps = if (setupNeeded || !showSystemTools) emptyList() else AppRegistry.scanSystemApps(appContext)
            val sig = if (setupNeeded) {
                null
            } else {
                (userApps + systemApps).joinToString("|") { "${it.bundleId}=${it.displayName}" }
            }
            if (!setupNeeded && sig != prevSig) {
                HomeShortcuts.syncShortcuts(appContext, userApps, systemApps)
            }
            LauncherSnapshot(
                loaded = true,
                setupNeeded = setupNeeded,
                gpuEnabled = gpu,
                showSystemTools = showSystemTools,
                userApps = userApps,
                systemApps = systemApps,
            ) to sig
        }
        lastShortcutSig = result.second
        state = result.first
    }

    val pickIpaLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val name = IpaInstaller.displayName(context, uri)
        if (name != null && !name.lowercase(Locale.ROOT).endsWith(".ipa")) {
            Toast.makeText(context, context.getString(R.string.ipa_not_ipa, name), Toast.LENGTH_LONG).show()
            return@rememberLauncherForActivityResult
        }
        Toast.makeText(
            context,
            context.getString(R.string.ipa_installing, name ?: "IPA"),
            Toast.LENGTH_SHORT,
        ).show()
        val inst = Intent(IpaInstaller.ACTION).apply {
            clipData = ClipData.newRawUri(null, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        activity.handleIpaInstall(inst)
    }

    val notifPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { }

    fun ensureKeepAliveNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContainerSettings.isKeepAliveEnabled(appContext) &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.app_name),
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "${stringResource(R.string.launcher_subtitle)} · v$version",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    if (state.loaded && !state.setupNeeded) {
                        IconButton(onClick = {
                            context.startActivity(Intent(context, FilesActivity::class.java))
                        }) {
                            Icon(
                                imageVector = Icons.Outlined.FolderOpen,
                                contentDescription = stringResource(R.string.files_title),
                            )
                        }
                    }
                    IconButton(onClick = {
                        context.startActivity(Intent(context, SettingsActivity::class.java))
                    }) {
                        Icon(
                            imageVector = Icons.Outlined.Settings,
                            contentDescription = stringResource(R.string.settings_title),
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
    ) { innerPadding ->
        val trimmedQuery = searchQuery.trim()
        val filteredUserApps = remember(state.userApps, trimmedQuery) {
            if (trimmedQuery.isEmpty()) state.userApps
            else state.userApps.filter {
                it.displayName.contains(trimmedQuery, ignoreCase = true) ||
                    it.bundleId.contains(trimmedQuery, ignoreCase = true)
            }
        }
        val filteredSystemApps = remember(state.systemApps, trimmedQuery) {
            if (trimmedQuery.isEmpty()) state.systemApps
            else state.systemApps.filter {
                it.displayName.contains(trimmedQuery, ignoreCase = true) ||
                    it.bundleId.contains(trimmedQuery, ignoreCase = true)
            }
        }

        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 74.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                ContainerStatusCard(
                    state = state.copy(running = containerRunning),
                    onImportIpa = {
                        ensureKeepAliveNotificationPermission()
                        pickIpaLauncher.launch(arrayOf("*/*"))
                    },
                    onInstallUrl = {
                        otaInitialUrl = ""
                        showOtaDialog = true
                    },
                    onStopContainer = {
                        userStoppedThisSession = true
                        Toast.makeText(context, R.string.container_stopping, Toast.LENGTH_SHORT).show()
                        scope.launch(Dispatchers.IO) {
                            Kernel.shutdown(appContext)
                            withContext(Dispatchers.Main) { statusTick++ }
                        }
                    },
                )
            }

            if (state.loaded && state.setupNeeded) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    SetupRequiredCard(
                        progress = setupProgress,
                        onStartSetup = {
                            context.startActivity(Intent(context, SetupActivity::class.java))
                        },
                    )
                }
            } else if (state.loaded) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        singleLine = true,
                        shape = RoundedCornerShape(28.dp),
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Outlined.Search,
                                contentDescription = null,
                            )
                        },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { searchQuery = "" }) {
                                    Icon(
                                        imageVector = Icons.Outlined.Close,
                                        contentDescription = stringResource(R.string.cancel),
                                    )
                                }
                            }
                        },
                        placeholder = { Text(stringResource(R.string.search_apps_hint)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (trimmedQuery.isNotEmpty() && filteredUserApps.isEmpty() && (!state.showSystemTools || filteredSystemApps.isEmpty())) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(
                            text = stringResource(R.string.search_apps_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 24.dp),
                        )
                    }
                } else {
                    if (trimmedQuery.isEmpty() || filteredUserApps.isNotEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            SectionHeader(
                                title = stringResource(R.string.section_installed_apps),
                                trailingHint = if (filteredUserApps.isNotEmpty()) stringResource(R.string.section_hint_long_press) else null,
                            )
                        }
                        if (filteredUserApps.isEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                EmptyAppsCard()
                            }
                        } else {
                            items(filteredUserApps, key = { "user_${it.bundleId}" }) { app ->
                                IosAppTile(
                                    app = app,
                                    onLaunch = { launchIosApp(context, app.bundleId, app.displayName) },
                                    onManage = { selectedAppMenu = app },
                                )
                            }
                        }
                    }
                    if (state.showSystemTools && filteredSystemApps.isNotEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            SectionHeader(stringResource(R.string.section_system_tools))
                        }
                        items(filteredSystemApps, key = { "sys_${it.bundleId}" }) { app ->
                            IosAppTile(
                                app = app,
                                onLaunch = { launchIosApp(context, app.bundleId, app.displayName) },
                                onManage = { selectedAppMenu = app },
                            )
                        }
                    }
                }
            }
        }
    }

    selectedAppMenu?.let { app ->
        var dataBytes by remember(app.bundleId) { mutableStateOf<Long?>(null) }
        LaunchedEffect(app.bundleId) {
            dataBytes = withContext(Dispatchers.IO) { AppRegistry.dataSize(appContext, app.bundleId) }
        }

        AlertDialog(
            onDismissRequest = { selectedAppMenu = null },
            title = {
                Text(
                    text = app.displayName,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = buildString {
                            append(app.bundleId)
                            if (app.version.isNotEmpty()) {
                                append('\n')
                                append(stringResource(R.string.app_info_version, app.version))
                            }
                            dataBytes?.let { bytes ->
                                append('\n')
                                append(stringResource(R.string.app_data_size, Setup.bytes(bytes)))
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Button(
                        onClick = {
                            selectedAppMenu = null
                            launchIosApp(context, app.bundleId, app.displayName)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.app_launch))
                    }
                    FilledTonalButton(
                        onClick = {
                            selectedAppMenu = null
                            HomeShortcuts.pinToHomeScreen(activity, app)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.AddToHomeScreen,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.app_pin_home_detail))
                    }
                    if (!app.system || app.bundleId == "com.apple.DocumentsApp") {
                        FilledTonalButton(
                            onClick = {
                                selectedAppMenu = null
                                val intent = Intent(context, FilesActivity::class.java)
                                if (!app.system) {
                                    intent.putExtra(FilesActivity.EXTRA_BUNDLE_ID, app.bundleId)
                                    intent.putExtra(FilesActivity.EXTRA_APP_NAME, app.displayName)
                                }
                                context.startActivity(intent)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.FolderOpen,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.app_manage_files))
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            selectedAppMenu = null
                            pendingConfirm = app to AppConfirmAction.CLEAR_DATA
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.CleaningServices,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.app_clear_data))
                    }
                    if (!app.system) {
                        OutlinedButton(
                            onClick = {
                                selectedAppMenu = null
                                pendingConfirm = app to AppConfirmAction.UNINSTALL
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.DeleteOutline,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.app_uninstall),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { selectedAppMenu = null }) {
                    Text(stringResource(R.string.update_close))
                }
            },
        )
    }

    pendingConfirm?.let { (target, action) ->
        val isUninstall = action == AppConfirmAction.UNINSTALL
        AlertDialog(
            onDismissRequest = { pendingConfirm = null },
            title = {
                Text(stringResource(if (isUninstall) R.string.app_uninstall else R.string.app_clear_data))
            },
            text = {
                Text(
                    stringResource(
                        if (isUninstall) R.string.app_uninstall_confirm else R.string.app_clear_data_confirm,
                        target.displayName,
                    ),
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingConfirm = null
                        scope.launch(Dispatchers.IO) {
                            if (isUninstall) {
                                AppRegistry.uninstallApp(appContext, target)
                            } else {
                                AppRegistry.clearAppData(appContext, target.bundleId)
                            }
                            withContext(Dispatchers.Main) {
                                val toastText = context.getString(
                                    if (isUninstall) R.string.app_uninstalled_done else R.string.app_data_cleared,
                                    target.displayName,
                                )
                                Toast.makeText(context, toastText, Toast.LENGTH_SHORT).show()
                                onTriggerRefresh()
                            }
                        }
                    },
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirm = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showOtaDialog) {
        OtaInstallDialog(
            initialUrl = otaInitialUrl,
            onDismiss = { showOtaDialog = false },
            onInstalled = {
                showOtaDialog = false
                Toast.makeText(context, R.string.ipa_installed_bg, Toast.LENGTH_LONG).show()
                onTriggerRefresh()
                activity.scheduleDelayedRefresh()
            },
        )
    }

    availableUpdate?.let { info ->
        UpdateDialog(
            info = info,
            currentVersion = version,
            allowSkip = true,
            onDismiss = { availableUpdate = null },
            onSkipVersion = { UpdateChecker.ignoreTag(appContext, it) },
        )
    }
}

@Composable
private fun OtaInstallDialog(
    initialUrl: String,
    onDismiss: () -> Unit,
    onInstalled: () -> Unit,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()

    var urlText by remember(initialUrl) { mutableStateOf(initialUrl) }
    var manualTlsToggle by remember { mutableStateOf(false) }
    var allowSelfSigned by remember(initialUrl) {
        val extracted = OtaInstaller.extractDownloadUrl(initialUrl)
        mutableStateOf(OtaInstaller.isPrivateLanUrl(extracted))
    }
    var running by remember { mutableStateOf(false) }
    var indeterminate by remember { mutableStateOf(true) }
    var fraction by remember { mutableStateOf(0f) }
    var phaseText by remember { mutableStateOf("") }
    var errorText by remember { mutableStateOf<String?>(null) }
    var tlsUntrusted by remember { mutableStateOf(false) }

    fun startOta(trustSelfSigned: Boolean) {
        if (running) return
        running = true
        indeterminate = true
        fraction = 0f
        phaseText = context.getString(R.string.ota_fetching_manifest)
        errorText = null
        tlsUntrusted = false

        scope.launch(Dispatchers.IO) {
            val res = OtaInstaller.downloadAndInstall(appContext, urlText, trustSelfSigned) { phase, done, total ->
                val text = when (phase) {
                    "manifest" -> context.getString(R.string.ota_fetching_manifest)
                    "installing" -> context.getString(R.string.ota_installing)
                    else -> if (total > 0) {
                        val pct = (done * 100f / total).toInt().coerceIn(0, 100)
                        context.getString(R.string.ota_downloading, Setup.bytes(done), Setup.bytes(total), pct)
                    } else {
                        Setup.bytes(done)
                    }
                }
                val isIndet = phase != "downloading" || total <= 0L
                val frac = if (total > 0L) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                scope.launch(Dispatchers.Main) {
                    indeterminate = isIndet
                    fraction = frac
                    phaseText = text
                }
            }
            withContext(Dispatchers.Main) {
                running = false
                if (res.ok) {
                    onInstalled()
                } else {
                    tlsUntrusted = res.tlsUntrusted
                    errorText = if (res.tlsUntrusted) {
                        context.getString(R.string.ota_tls_untrusted_hint)
                    } else {
                        context.getString(R.string.ota_failed, res.error ?: "unknown")
                    }
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!running) onDismiss() },
        title = { Text(stringResource(R.string.ota_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = urlText,
                    onValueChange = { next ->
                        urlText = next
                        errorText = null
                        tlsUntrusted = false
                        if (!manualTlsToggle) {
                            allowSelfSigned = OtaInstaller.isPrivateLanUrl(OtaInstaller.extractDownloadUrl(next))
                        }
                    },
                    enabled = !running,
                    placeholder = { Text(stringResource(R.string.ota_url_placeholder)) },
                    singleLine = false,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    TextButton(
                        enabled = !running,
                        onClick = {
                            val clip = context.getSystemService(ClipboardManager::class.java)
                                ?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                            if (!clip.isNullOrBlank()) {
                                urlText = clip.trim()
                                errorText = null
                                tlsUntrusted = false
                                if (!manualTlsToggle) {
                                    allowSelfSigned = OtaInstaller.isPrivateLanUrl(OtaInstaller.extractDownloadUrl(urlText))
                                }
                            }
                        },
                    ) {
                        Text(stringResource(R.string.ota_paste))
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Checkbox(
                        checked = allowSelfSigned,
                        enabled = !running,
                        onCheckedChange = { checked ->
                            manualTlsToggle = true
                            allowSelfSigned = checked
                        },
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.ota_trust_self_signed),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                }

                if (running) {
                    if (indeterminate) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                    }
                    Text(
                        text = phaseText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                errorText?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = IpaBoxThemeTokens.status.error,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !running && OtaInstaller.extractDownloadUrl(urlText) != null,
                onClick = {
                    val trustNow = if (tlsUntrusted) true else allowSelfSigned
                    if (tlsUntrusted) {
                        allowSelfSigned = true
                        manualTlsToggle = true
                    }
                    startOta(trustNow)
                },
            ) {
                Text(
                    stringResource(
                        if (tlsUntrusted) R.string.ota_trust_and_retry else R.string.ota_start_install,
                    ),
                )
            }
        },
        dismissButton = {
            if (!running) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.cancel))
                }
            }
        },
    )
}

@Composable
private fun ContainerStatusCard(
    state: LauncherSnapshot,
    onImportIpa: () -> Unit,
    onInstallUrl: () -> Unit,
    onStopContainer: () -> Unit,
) {
    val statusColors = IpaBoxThemeTokens.status
    val modeLabel = stringResource(
        if (state.gpuEnabled) R.string.container_mode_gpu else R.string.container_mode_cpu,
    )
    val dotColor = when {
        !state.loaded -> MaterialTheme.colorScheme.outline
        state.setupNeeded -> statusColors.warning
        state.running -> statusColors.ok
        else -> MaterialTheme.colorScheme.outline
    }
    val statusLine = when {
        !state.loaded -> stringResource(R.string.gpu_checking)
        state.setupNeeded -> stringResource(R.string.container_need_setup)
        state.running -> stringResource(R.string.container_running, modeLabel)
        else -> stringResource(R.string.container_stopped, modeLabel)
    }

    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = statusLine,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (state.loaded && !state.setupNeeded && state.running) {
                    Spacer(modifier = Modifier.width(8.dp))
                    OutlinedButton(
                        onClick = onStopContainer,
                        modifier = Modifier.height(32.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.PowerSettingsNew,
                            contentDescription = null,
                            tint = statusColors.error,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.btn_stop_short),
                            color = statusColors.error,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }

            if (state.loaded && !state.setupNeeded) {
                Spacer(modifier = Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = onImportIpa,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.FileOpen,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.btn_import_ipa),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    OutlinedButton(
                        onClick = onInstallUrl,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Link,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.btn_install_url_short),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SetupRequiredCard(
    progress: SetupDownloadProgress?,
    onStartSetup: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.setup_card_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.setup_card_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (progress != null && progress.active) {
                Spacer(modifier = Modifier.height(12.dp))
                if (progress.indeterminate) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(
                        progress = { progress.fraction },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = progress.headline,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                )
                if (progress.detail.isNotEmpty()) {
                    Text(
                        text = progress.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(modifier = Modifier.height(14.dp))
            Button(onClick = onStartSetup) {
                Icon(
                    imageVector = Icons.Outlined.Download,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    stringResource(
                        if (progress != null && progress.active) R.string.btn_view_progress else R.string.btn_start_setup,
                    ),
                )
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String, trailingHint: String? = null) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.SemiBold,
        )
        if (!trailingHint.isNullOrEmpty()) {
            Text(
                text = trailingHint,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun EmptyAppsCard() {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.no_ipa_apps_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.no_ipa_apps_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun IosAppTile(
    app: AppRegistry.AppInfo,
    onLaunch: () -> Unit,
    onManage: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .combinedClickable(
                onClick = onLaunch,
                onLongClick = onManage,
            )
            .padding(vertical = 4.dp, horizontal = 2.dp),
    ) {
        Box(modifier = Modifier.size(64.dp)) {
            val bmp = app.icon
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = app.displayName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(58.dp)
                        .align(Alignment.BottomCenter)
                        .clip(RoundedCornerShape(14.dp)),
                )
            } else if (app.system) {
                val sysIcon = systemToolVectorIcon(app.bundleId)
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(58.dp)
                        .align(Alignment.BottomCenter)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(HomeShortcuts.tileColor(app.bundleId))),
                ) {
                    if (sysIcon != null) {
                        Icon(
                            imageVector = sysIcon,
                            contentDescription = app.displayName,
                            tint = Color.White,
                            modifier = Modifier.size(28.dp),
                        )
                    } else {
                        val initial = if (app.displayName.isEmpty()) "?" else app.displayName.take(1).uppercase()
                        Text(
                            text = initial,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                        )
                    }
                }
            } else {
                val initial = if (app.displayName.isEmpty()) "?" else app.displayName.take(1).uppercase()
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(58.dp)
                        .align(Alignment.BottomCenter)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(HomeShortcuts.tileColor(app.bundleId))),
                ) {
                    Text(
                        text = initial,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    )
                }
            }

            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(6.dp),
                modifier = Modifier.align(Alignment.TopEnd),
            ) {
                Text(
                    text = "iOS",
                    fontSize = 9.sp,
                    lineHeight = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                )
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        Text(
            text = app.displayName,
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            lineHeight = 15.sp,
        )
    }
}

private fun systemToolVectorIcon(bundleId: String): ImageVector? = when (bundleId) {
    "com.apple.Preferences" -> Icons.Outlined.Settings
    "com.apple.mobilesafari" -> Icons.Outlined.Language
    "com.apple.DocumentsApp" -> Icons.Outlined.Folder
    "com.apple.mobileslideshow" -> Icons.Outlined.PhotoLibrary
    "com.apple.camera" -> Icons.Outlined.PhotoCamera
    "com.apple.mobilenotes" -> Icons.Outlined.EditNote
    "com.apple.mobiletimer" -> Icons.Outlined.Schedule
    "com.apple.calculator" -> Icons.Outlined.Calculate
    "com.apple.mobilecal" -> Icons.Outlined.CalendarMonth
    else -> null
}
