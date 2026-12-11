// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.DateFormat
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FileUpload
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipabox.app.ui.theme.IpaBoxTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Date

/**
 * In-app Material 3 file manager for iOS container directories (app Documents, Files.app
 * On My iPhone, Media/Downloads, and Media/DCIM) with multi-file import, export, and sharing.
 */
class FilesActivity : ComponentActivity() {
    companion object {
        const val EXTRA_BUNDLE_ID = "dev.ipabox.app.FILES_BUNDLE_ID"
        const val EXTRA_APP_NAME = "dev.ipabox.app.FILES_APP_NAME"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val targetBundleId = intent?.getStringExtra(EXTRA_BUNDLE_ID)
        val targetAppName = intent?.getStringExtra(EXTRA_APP_NAME)
        setContent {
            IpaBoxTheme {
                FilesScreen(
                    targetBundleId = targetBundleId,
                    targetAppName = targetAppName,
                    onFinish = { finish() },
                )
            }
        }
    }
}

private data class SpaceItemMeta(
    val space: ContainerFiles.Space,
    val itemCount: Int,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilesScreen(
    targetBundleId: String?,
    targetAppName: String?,
    onFinish: () -> Unit,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()

    var currentSpace by remember { mutableStateOf<ContainerFiles.Space?>(null) }
    var currentDir by remember { mutableStateOf<File?>(null) }
    var missingAppContainer by remember { mutableStateOf(false) }

    var spacesLoading by remember { mutableStateOf(true) }
    var spaces by remember { mutableStateOf<List<SpaceItemMeta>>(emptyList()) }
    var entriesLoading by remember { mutableStateOf(false) }
    var entries by remember { mutableStateOf<List<ContainerFiles.Entry>>(emptyList()) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }

    var selectedEntry by remember { mutableStateOf<ContainerFiles.Entry?>(null) }
    var showNewFolderDialog by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<ContainerFiles.Entry?>(null) }
    var deleteTarget by remember { mutableStateOf<ContainerFiles.Entry?>(null) }
    var savedDirectory by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingImportDir by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingExportFile by rememberSaveable { mutableStateOf<String?>(null) }

    fun currentDocId(space: ContainerFiles.Space, file: File): String {
        val base = "space/" + Uri.encode(space.id)
        val rel = file.relativeTo(space.dir).invariantSeparatorsPath
        return if (rel.isEmpty()) base else "$base/$rel"
    }

    fun showDirectory(space: ContainerFiles.Space, dir: File) {
        savedDirectory = currentDocId(space, dir)
        currentSpace = space
        currentDir = dir
    }

    LaunchedEffect(targetBundleId, refreshTick) {
        val saved = savedDirectory
        if (currentSpace == null && saved != null) {
            val doc = withContext(Dispatchers.IO) {
                runCatching { ContainerDocumentsProvider.resolveDoc(appContext, saved) }.getOrNull()
            }
            if (doc != null && doc.file.isDirectory) {
                showDirectory(doc.space, doc.file)
                spacesLoading = false
                return@LaunchedEffect
            }
            savedDirectory = null
        }
        if (!targetBundleId.isNullOrEmpty()) {
            if (currentSpace == null) {
                spacesLoading = true
                val resolved = withContext(Dispatchers.IO) {
                    ContainerFiles.resolveSpace(appContext, "app:$targetBundleId")
                }
                spacesLoading = false
                if (resolved != null) {
                    missingAppContainer = false
                    showDirectory(resolved, resolved.dir)
                } else {
                    missingAppContainer = true
                }
            }
        } else if (currentSpace == null) {
            spacesLoading = true
            val list = withContext(Dispatchers.IO) {
                ContainerFiles.listSpaces(appContext).map { s ->
                    SpaceItemMeta(s, ContainerFiles.listEntries(s.dir).size)
                }
            }
            spaces = list
            spacesLoading = false
        }
    }

    LaunchedEffect(currentSpace, currentDir, refreshTick) {
        val dir = currentDir
        if (currentSpace != null && dir != null) {
            entriesLoading = true
            entries = withContext(Dispatchers.IO) { ContainerFiles.listEntries(dir) }
            entriesLoading = false
        }
    }

    fun navigateUp() {
        val space = currentSpace
        val dir = currentDir
        if (space == null || dir == null) {
            onFinish()
            return
        }
        val atSpaceRoot = runCatching {
            dir.canonicalFile == space.dir.canonicalFile
        }.getOrDefault(true)
        if (!atSpaceRoot) {
            val parent = dir.parentFile
            if (parent != null && ContainerFiles.isInside(parent, space.dir)) {
                showDirectory(space, parent)
                return
            }
        }
        if (!targetBundleId.isNullOrEmpty()) {
            onFinish()
        } else {
            savedDirectory = null
            currentSpace = null
            currentDir = null
            entries = emptyList()
            refreshTick++
        }
    }

    BackHandler { navigateUp() }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        val target = pendingImportDir
        pendingImportDir = null
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val (okCount, failCount) = withContext(Dispatchers.IO) {
                val doc = runCatching {
                    ContainerDocumentsProvider.resolveDoc(appContext, target)
                }.getOrNull()
                if (doc == null || doc.file?.isDirectory != true) return@withContext 0 to uris.size
                val dir = doc.file
                var ok = 0
                var fail = 0
                for (uri in uris) {
                    try {
                        ContainerFiles.importFromUri(appContext, uri, dir)
                        ok++
                    } catch (_: Exception) {
                        fail++
                    }
                }
                if (ok > 0) {
                    ContainerDocumentsProvider.notifyParentChanged(appContext, target)
                }
                ok to fail
            }
            busy = false
            refreshTick++
            if (okCount > 0) {
                Toast.makeText(
                    context,
                    context.getString(R.string.files_imported_count, okCount),
                    Toast.LENGTH_SHORT,
                ).show()
            }
            if (failCount > 0) {
                Toast.makeText(
                    context,
                    context.getString(R.string.files_import_failed),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    fun pickImportFiles() {
        pendingImportDir = savedDirectory ?: return
        importLauncher.launch(arrayOf("*/*"))
    }

    val saveAsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("*/*"),
    ) { destUri ->
        val source = pendingExportFile
        pendingExportFile = null
        if (destUri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val error = withContext(Dispatchers.IO) {
                try {
                    val src = ContainerDocumentsProvider.resolveDoc(appContext, source).file
                    ContainerFiles.exportToUri(appContext, src, destUri)
                    null
                } catch (e: Exception) {
                    e.message ?: "error"
                }
            }
            busy = false
            Toast.makeText(
                context,
                if (error == null) {
                    context.getString(R.string.files_exported_to, source?.substringAfterLast('/'))
                } else {
                    context.getString(R.string.files_export_failed, error)
                },
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    fun relativePathLabel(space: ContainerFiles.Space, dir: File): String {
        val base = if (space.isApp) "Documents" else space.subtitle
        val rootCanon = runCatching { space.dir.canonicalPath }.getOrNull() ?: return base
        val dirCanon = runCatching { dir.canonicalPath }.getOrNull() ?: return base
        if (dirCanon == rootCanon || !dirCanon.startsWith(rootCanon + File.separator)) return base
        val rel = dirCanon.substring(rootCanon.length + 1).replace(File.separatorChar, '/')
        return "$base/$rel"
    }

    val topTitle = when {
        currentSpace != null && currentDir != null -> {
            val sp = currentSpace!!
            val dir = currentDir!!
            val atRoot = runCatching { dir.canonicalFile == sp.dir.canonicalFile }.getOrDefault(true)
            if (atRoot) sp.title else dir.name
        }
        !targetAppName.isNullOrEmpty() -> targetAppName
        else -> stringResource(R.string.files_title)
    }

    val topSubtitle = currentSpace?.let { sp ->
        currentDir?.let { dir -> relativePathLabel(sp, dir) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = { navigateUp() }) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = stringResource(R.string.back),
                        )
                    }
                },
                title = {
                    Column {
                        Text(
                            text = topTitle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (topSubtitle != null) {
                            Text(
                                text = topSubtitle,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                },
                actions = {
                    if (currentSpace != null && currentDir != null) {
                        IconButton(
                            onClick = { showNewFolderDialog = true },
                            enabled = !busy,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.CreateNewFolder,
                                contentDescription = stringResource(R.string.files_new_folder),
                            )
                        }
                        IconButton(
                            onClick = { pickImportFiles() },
                            enabled = !busy,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.FileUpload,
                                contentDescription = stringResource(R.string.files_import),
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            if (busy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            if (missingAppContainer && !targetBundleId.isNullOrEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        ),
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.FolderOpen,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(40.dp),
                            )
                            Text(
                                text = stringResource(R.string.files_need_first_launch),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Button(onClick = {
                                val launch = Intent(context, ContainerActivity::class.java)
                                    .putExtra(ContainerActivity.EXTRA_BUNDLE_ID, targetBundleId)
                                    .putExtra(ContainerActivity.EXTRA_APP_NAME, targetAppName ?: targetBundleId)
                                context.startActivity(launch)
                                onFinish()
                            }) {
                                Icon(
                                    imageVector = Icons.Outlined.PlayArrow,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(stringResource(R.string.files_launch_to_init))
                            }
                        }
                    }
                }
            } else if (currentSpace == null) {
                if (spacesLoading) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                } else {
                    val sharedSpaces = spaces.filter { !it.space.isApp }
                    val appSpaces = spaces.filter { it.space.isApp }
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (sharedSpaces.isNotEmpty()) {
                            item {
                                Text(
                                    text = stringResource(R.string.files_section_shared),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(vertical = 4.dp),
                                )
                            }
                            items(sharedSpaces, key = { it.space.id }) { item ->
                                SpaceRowCard(
                                    item = item,
                                    onClick = {
                                        showDirectory(item.space, item.space.dir)
                                    },
                                )
                            }
                        }

                        if (appSpaces.isNotEmpty()) {
                            item {
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = stringResource(R.string.files_section_apps),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(vertical = 4.dp),
                                )
                            }
                            items(appSpaces, key = { it.space.id }) { item ->
                                SpaceRowCard(
                                    item = item,
                                    onClick = {
                                        showDirectory(item.space, item.space.dir)
                                    },
                                )
                            }
                        }

                        if (spaces.isEmpty()) {
                            item {
                                Text(
                                    text = stringResource(R.string.files_empty_spaces),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(vertical = 24.dp),
                                )
                            }
                        }

                        item {
                            Spacer(modifier = Modifier.height(4.dp))
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(14.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Info,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.files_saf_tip),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                val space = currentSpace!!
                val dir = currentDir!!
                if (entriesLoading) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                } else if (entries.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.FolderOpen,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(44.dp),
                            )
                            Text(
                                text = stringResource(R.string.files_empty_dir),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FilledTonalButton(
                                onClick = { pickImportFiles() },
                                enabled = !busy,
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.FileUpload,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(stringResource(R.string.files_import))
                            }
                        }
                    }
                } else {
                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        items(entries, key = { it.file.absolutePath }) { entry ->
                            EntryRow(
                                entry = entry,
                                onClick = {
                                    if (entry.directory) {
                                        showDirectory(space, entry.file)
                                    } else {
                                        selectedEntry = entry
                                    }
                                },
                                onMore = { selectedEntry = entry },
                            )
                            HorizontalDivider(modifier = Modifier.padding(start = 56.dp))
                        }
                    }
                }
                // Keep unused variable warning clear; space/dir used inside closures above.
                @Suppress("UNUSED_EXPRESSION")
                space to dir
            }
        }
    }

    selectedEntry?.let { entry ->
        val space = currentSpace ?: return@let
        AlertDialog(
            onDismissRequest = { selectedEntry = null },
            title = {
                Text(
                    text = entry.name,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!entry.directory) {
                        Text(
                            text = "${Setup.bytes(entry.size)} · ${formatTimestamp(entry.lastModified)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(
                            onClick = {
                                selectedEntry = null
                                busy = true
                                scope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        try {
                                            Result.success(ContainerFiles.exportToDownloads(appContext, entry.file))
                                        } catch (u: UnsupportedOperationException) {
                                            Result.failure<String>(u)
                                        } catch (e: Exception) {
                                            Result.failure<String>(e)
                                        }
                                    }
                                    busy = false
                                    result.onSuccess { dest ->
                                        Toast.makeText(
                                            context,
                                            context.getString(R.string.files_exported_to, dest),
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    }.onFailure { err ->
                                        if (err is UnsupportedOperationException) {
                                            pendingExportFile = currentDocId(space, entry.file)
                                            saveAsLauncher.launch(entry.name)
                                        } else {
                                            Toast.makeText(
                                                context,
                                                context.getString(
                                                    R.string.files_export_failed,
                                                    err.message ?: "error",
                                                ),
                                                Toast.LENGTH_LONG,
                                            ).show()
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Download,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.files_export_downloads))
                        }
                        FilledTonalButton(
                            onClick = {
                                selectedEntry = null
                                pendingExportFile = currentDocId(space, entry.file)
                                saveAsLauncher.launch(entry.name)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.SaveAlt,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.files_save_as))
                        }
                        FilledTonalButton(
                            onClick = {
                                selectedEntry = null
                                try {
                                    ContainerFiles.shareFile(context, entry.file)
                                } catch (e: Exception) {
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.files_action_failed, e.message ?: "error"),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Share,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.files_share))
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            selectedEntry = null
                            renameTarget = entry
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Edit,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.files_rename))
                    }
                    OutlinedButton(
                        onClick = {
                            selectedEntry = null
                            deleteTarget = entry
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
                            text = stringResource(R.string.files_delete),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { selectedEntry = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showNewFolderDialog) {
        var folderName by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showNewFolderDialog = false },
            title = { Text(stringResource(R.string.files_new_folder)) },
            text = {
                OutlinedTextField(
                    value = folderName,
                    onValueChange = { folderName = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.files_folder_name_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val space = currentSpace
                        val dir = currentDir
                        val name = folderName
                        showNewFolderDialog = false
                        if (space != null && dir != null) {
                            scope.launch {
                                val error = withContext(Dispatchers.IO) {
                                    try {
                                        ContainerFiles.requireRuntime(appContext)
                                        ContainerFiles.createFolder(dir, space.dir, name)
                                        ContainerDocumentsProvider.notifyParentChanged(
                                            appContext,
                                            currentDocId(space, dir),
                                        )
                                        null
                                    } catch (e: Exception) {
                                        e.message ?: "error"
                                    }
                                }
                                if (error != null) {
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.files_action_failed, error),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                } else {
                                    refreshTick++
                                }
                            }
                        }
                    },
                    enabled = folderName.isNotBlank(),
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showNewFolderDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    renameTarget?.let { entry ->
        var nextName by remember(entry.file.absolutePath) { mutableStateOf(entry.name) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text(stringResource(R.string.files_rename)) },
            text = {
                OutlinedTextField(
                    value = nextName,
                    onValueChange = { nextName = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.files_rename_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val space = currentSpace
                        val dir = currentDir
                        renameTarget = null
                        if (space != null && dir != null) {
                            scope.launch {
                                val error = withContext(Dispatchers.IO) {
                                    try {
                                        ContainerFiles.requireRuntime(appContext)
                                        ContainerFiles.renameEntry(entry.file, space.dir, nextName)
                                        ContainerDocumentsProvider.notifyParentChanged(
                                            appContext,
                                            currentDocId(space, dir),
                                        )
                                        null
                                    } catch (e: Exception) {
                                        e.message ?: "error"
                                    }
                                }
                                if (error != null) {
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.files_action_failed, error),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                } else {
                                    refreshTick++
                                }
                            }
                        }
                    },
                    enabled = nextName.isNotBlank() && nextName != entry.name,
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    deleteTarget?.let { entry ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text(stringResource(R.string.files_delete)) },
            text = { Text(stringResource(R.string.files_delete_confirm, entry.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        val space = currentSpace
                        val dir = currentDir
                        deleteTarget = null
                        if (space != null && dir != null) {
                            scope.launch {
                                val error = withContext(Dispatchers.IO) {
                                    try {
                                        ContainerFiles.requireRuntime(appContext)
                                        ContainerFiles.deleteEntry(entry.file, space.dir)
                                        null
                                    } catch (e: Exception) {
                                        e.message ?: "error"
                                    } finally {
                                        ContainerDocumentsProvider.notifyParentChanged(
                                            appContext,
                                            currentDocId(space, dir),
                                        )
                                    }
                                }
                                refreshTick++
                                if (error != null) {
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.files_action_failed, error),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                        }
                    },
                ) {
                    Text(
                        text = stringResource(R.string.confirm),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun SpaceRowCard(
    item: SpaceItemMeta,
    onClick: () -> Unit,
) {
    Card(
        onClick = onClick,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.FolderOpen,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.space.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = item.space.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = item.itemCount.toString(),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun EntryRow(
    entry: ContainerFiles.Entry,
    onClick: () -> Unit,
    onMore: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 16.dp, end = 6.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            imageVector = if (entry.directory) Icons.Outlined.Folder else Icons.Outlined.Description,
            contentDescription = null,
            tint = if (entry.directory) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(26.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = entry.name,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = if (entry.directory) {
                formatTimestamp(entry.lastModified)
            } else {
                "${Setup.bytes(entry.size)} · ${formatTimestamp(entry.lastModified)}"
            }
            Text(
                text = meta,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onMore) {
            Icon(
                imageVector = Icons.Outlined.MoreVert,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun formatTimestamp(millis: Long): String {
    if (millis <= 0L) return ""
    return DateFormat.format("yyyy-MM-dd HH:mm", Date(millis)).toString()
}
