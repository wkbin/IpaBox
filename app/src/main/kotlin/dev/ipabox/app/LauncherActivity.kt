// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import androidx.compose.material.icons.outlined.DesktopWindows
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipabox.app.ui.theme.IpaBoxTheme
import dev.ipabox.app.ui.theme.IpaBoxThemeTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * IpaBox Route-3 Android container home implemented with Jetpack Compose Material 3.
 * Uses standard launch mode so switching to background never clears SetupActivity or ContainerActivity.
 */
class LauncherActivity : ComponentActivity() {
    private val refreshSignal = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!isTaskRoot &&
            intent?.action == Intent.ACTION_MAIN &&
            intent.hasCategory(Intent.CATEGORY_LAUNCHER)
        ) {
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
            IpaInstaller.handle(this, incoming) {
                runOnUiThread {
                    refreshSignal.intValue++
                    startActivity(Intent(this, ContainerActivity::class.java))
                }
            }
        } else if (HomeShortcuts.ACTION_LAUNCH_APP == action) {
            val bundleId = incoming.getStringExtra(ContainerActivity.EXTRA_BUNDLE_ID)
            val appName = incoming.getStringExtra(ContainerActivity.EXTRA_APP_NAME)
            setIntent(Intent())
            if (Setup.needed(this)) {
                startActivity(Intent(this, SetupActivity::class.java))
                return
            }
            if (!bundleId.isNullOrEmpty()) {
                launchIosApp(this, bundleId, appName ?: bundleId)
            }
        }
    }

    private fun versionName(): String {
        return try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "0.2.0"
        } catch (_: PackageManager.NameNotFoundException) {
            "0.2.0"
        }
    }
}

private data class LauncherSnapshot(
    val loaded: Boolean = false,
    val setupNeeded: Boolean = false,
    val running: Boolean = false,
    val gpuEnabled: Boolean = true,
    val userApps: List<AppRegistry.AppInfo> = emptyList(),
    val sysApps: List<AppRegistry.AppInfo> = emptyList(),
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
    onTriggerRefresh: () -> Unit,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var state by remember { mutableStateOf(LauncherSnapshot()) }
    var resumeCount by remember { mutableIntStateOf(0) }
    var selectedAppMenu by remember { mutableStateOf<AppRegistry.AppInfo?>(null) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeCount++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    androidx.compose.runtime.LaunchedEffect(resumeCount, refreshTick) {
        val next = withContext(Dispatchers.IO) {
            val setupNeeded = Setup.needed(appContext)
            val running = !setupNeeded && Kernel.isRunning()
            val gpu = ContainerSettings.isGpuEnabled(appContext)
            val userApps = if (setupNeeded) emptyList() else AppRegistry.scanUserApps(appContext)
            val sysApps = if (setupNeeded) emptyList() else AppRegistry.scanSystemApps(appContext)
            if (!setupNeeded) {
                HomeShortcuts.syncShortcuts(appContext, userApps, sysApps)
            }
            LauncherSnapshot(
                loaded = true,
                setupNeeded = setupNeeded,
                running = running,
                gpuEnabled = gpu,
                userApps = userApps,
                sysApps = sysApps,
            )
        }
        state = next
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
        val inst = Intent(context, ContainerActivity::class.java)
            .setAction(IpaInstaller.ACTION)
            .apply {
                clipData = ClipData.newRawUri(null, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        context.startActivity(inst)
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
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 160.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                ContainerStatusCard(
                    state = state,
                    onImportIpa = { pickIpaLauncher.launch(arrayOf("*/*")) },
                    onOpenDesktop = { context.startActivity(Intent(context, ContainerActivity::class.java)) },
                    onPowerOff = {
                        Toast.makeText(context, R.string.container_stopping, Toast.LENGTH_SHORT).show()
                        scope.launch(Dispatchers.IO) {
                            Kernel.shutdown()
                            withContext(Dispatchers.Main) { onTriggerRefresh() }
                        }
                    },
                )
            }

            if (state.loaded && state.setupNeeded) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    SetupRequiredCard(
                        onStartSetup = {
                            context.startActivity(Intent(context, SetupActivity::class.java))
                        },
                    )
                }
            } else if (state.loaded) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    SectionHeader(stringResource(R.string.section_installed_apps))
                }
                if (state.userApps.isEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        EmptyAppsCard()
                    }
                } else {
                    items(state.userApps, key = { "user_${it.bundleId}" }) { app ->
                        IosAppCard(
                            app = app,
                            onLaunch = { launchIosApp(context, app.bundleId, app.displayName) },
                            onPinHome = { HomeShortcuts.pinToHomeScreen(activity, app) },
                            onLongClick = { selectedAppMenu = app },
                        )
                    }
                }

                if (state.sysApps.isNotEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        SectionHeader(stringResource(R.string.section_system_apps))
                    }
                    items(state.sysApps, key = { "sys_${it.bundleId}" }) { app ->
                        IosAppCard(
                            app = app,
                            onLaunch = { launchIosApp(context, app.bundleId, app.displayName) },
                            onPinHome = { HomeShortcuts.pinToHomeScreen(activity, app) },
                            onLongClick = { selectedAppMenu = app },
                        )
                    }
                }
            }
        }
    }

    selectedAppMenu?.let { app ->
        val canUninstall = !app.system && ContainerBridge.hasDirectLaunchDaemon(context)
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
                    if (canUninstall) {
                        OutlinedButton(
                            onClick = {
                                selectedAppMenu = null
                                scope.launch(Dispatchers.IO) {
                                    ContainerBridge.requestUninstall(appContext, app.bundleId)
                                    withContext(Dispatchers.Main) {
                                        Toast.makeText(
                                            context,
                                            context.getString(R.string.app_uninstalled, app.displayName),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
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
                    Text(stringResource(R.string.back))
                }
            },
        )
    }
}

@Composable
private fun ContainerStatusCard(
    state: LauncherSnapshot,
    onImportIpa: () -> Unit,
    onOpenDesktop: () -> Unit,
    onPowerOff: () -> Unit,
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
            Row(verticalAlignment = Alignment.CenterVertically) {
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
                )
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

                    FilledTonalButton(
                        onClick = onOpenDesktop,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DesktopWindows,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.btn_open_desktop),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                if (state.running) {
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = onPowerOff,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.PowerSettingsNew,
                            contentDescription = null,
                            tint = statusColors.error,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.btn_stop_container),
                            color = statusColors.error,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SetupRequiredCard(onStartSetup: () -> Unit) {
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
            Spacer(modifier = Modifier.height(14.dp))
            Button(onClick = onStartSetup) {
                Icon(
                    imageVector = Icons.Outlined.Download,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.btn_start_setup))
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp),
    )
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
private fun IosAppCard(
    app: AppRegistry.AppInfo,
    onLaunch: () -> Unit,
    onPinHome: () -> Unit,
    onLongClick: () -> Unit,
) {
    ElevatedCard(
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.medium)
                .combinedClickable(
                    onClick = onLaunch,
                    onLongClick = onLongClick,
                )
                .padding(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(modifier = Modifier.size(46.dp)) {
                    val bmp = app.icon
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = app.displayName,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(44.dp)
                                .align(Alignment.BottomStart)
                                .clip(RoundedCornerShape(11.dp)),
                        )
                    } else {
                        val initial = if (app.displayName.isEmpty()) "?" else app.displayName.take(1).uppercase()
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(44.dp)
                                .align(Alignment.BottomStart)
                                .clip(RoundedCornerShape(11.dp))
                                .background(Color(HomeShortcuts.tileColor(app.bundleId))),
                        ) {
                            Text(
                                text = initial,
                                style = MaterialTheme.typography.titleMedium,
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
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                        )
                    }
                }

                Spacer(modifier = Modifier.width(10.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = app.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (app.version.isEmpty()) app.bundleId else "v${app.version}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            FilledTonalButton(
                onClick = onPinHome,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(34.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.AddToHomeScreen,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.app_pin_home),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
