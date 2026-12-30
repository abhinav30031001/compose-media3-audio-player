package com.ytmusic.clone.ui.components

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.ytmusic.clone.player.MusicPlayerManager
import com.ytmusic.clone.data.local.LibraryStore
import com.ytmusic.clone.data.local.PlayerStateStore
import com.ytmusic.clone.data.local.DownloadManager
import com.ytmusic.clone.player.AudioCache
import com.ytmusic.clone.data.local.ExtractorPrefs
import com.ytmusic.clone.data.network.AppUpdater
import com.ytmusic.clone.player.PrefetchManager
import kotlinx.coroutines.launch
import com.ytmusic.clone.ui.theme.*

@Composable
fun AppSettingsDialog(
    onDismiss: () -> Unit,
    onOpenStorageManager: () -> Unit,
    onOpenBackupDialog: () -> Unit,
    onOpenEqualizer: () -> Unit,
    onOpenPitchSpeed: () -> Unit
) {
    val context = LocalContext.current
    var showTasteBackupDialog by remember { mutableStateOf(false) }
    var learningPaused by remember { mutableStateOf(com.ytmusic.clone.data.local.TasteProfileStore.isLearningPaused()) }
    val exportTasteLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            runCatching {
                val json = com.ytmusic.clone.data.local.TasteProfileStore.exportBackupJson()
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(json.toByteArray(Charsets.UTF_8))
                }
                Toast.makeText(context, "Taste profile exported", Toast.LENGTH_SHORT).show()
            }.onFailure {
                Toast.makeText(context, "Export failed", Toast.LENGTH_SHORT).show()
            }
        }
    }
    val importTasteLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                val raw = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                val ok = com.ytmusic.clone.data.local.TasteProfileStore.importBackupJson(raw)
                if (ok) {
                    com.ytmusic.clone.data.network.RecommendationEngine.clearCache()
                    Toast.makeText(context, "Taste profile restored", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "Invalid taste backup file", Toast.LENGTH_SHORT).show()
                }
            }.onFailure {
                Toast.makeText(context, "Import failed", Toast.LENGTH_SHORT).show()
            }
        }
    }
    var showDeveloperDiagnostics by remember { mutableStateOf(false) }

    val isNormEnabled by MusicPlayerManager.isNormalizationEnabledFlow.collectAsState()
    val autoplayEnabled by MusicPlayerManager.autoplayEnabled.collectAsState()
    val crossfadeSec by MusicPlayerManager.crossfadeSeconds.collectAsState()
    var lyricsEnabled by remember { mutableStateOf(ExtractorPrefs.isLyricsLookupEnabled()) }
    var showRecMetrics by remember { mutableStateOf(false) }
    var showEraseAllConfirm by remember { mutableStateOf(false) }
    val coroutineScope = rememberCoroutineScope()
    val currentAppVersion = remember { AppUpdater.getCurrentVersionName(context) }
    var isCheckingUpdate by remember { mutableStateOf(false) }
    var availableUpdate by remember { mutableStateOf<AppUpdater.UpdateInfo?>(null) }
    var isDownloadingUpdate by remember { mutableStateOf(false) }
    var updateProgress by remember { mutableIntStateOf(0) }
    var updateStatusError by remember { mutableStateOf<String?>(null) }

    if (showDeveloperDiagnostics) {
        ClientSettingsDialog(onDismiss = { showDeveloperDiagnostics = false })
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = YtSurface,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 16.dp)
        ) {
            Column(
                modifier = Modifier
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = null,
                        tint = YtPrimaryRed,
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = "Settings",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = YtTextPrimary,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Default.Close, contentDescription = "Close", tint = YtTextSecondary)
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                // SECTION 1: Playback & Sound
                SettingsSectionHeader("Playback & Sound")

                SettingsRowItem(
                    icon = Icons.Default.GraphicEq,
                    title = "Equalizer & Sound Effects",
                    subtitle = "5-band studio EQ, Bass Boost & 3D Virtualizer",
                    onClick = onOpenEqualizer
                )

                SettingsRowItem(
                    icon = Icons.Default.Speed,
                    title = "Pitch & Speed Studio",
                    subtitle = "Semitone pitch shifting and variable speed",
                    onClick = onOpenPitchSpeed
                )

                SettingsToggleRow(
                    icon = Icons.Default.VolumeUp,
                    title = "Volume Normalization",
                    subtitle = "Even out volume differences across songs",
                    checked = isNormEnabled,
                    onCheckedChange = { MusicPlayerManager.setVolumeNormalizationEnabled(it) }
                )

                SettingsToggleRow(
                    icon = Icons.Default.Refresh,
                    title = "Infinite Autoplay",
                    subtitle = "Keep music playing with similar songs at end of queue",
                    checked = autoplayEnabled,
                    onCheckedChange = { MusicPlayerManager.setAutoplayEnabled(it) }
                )

                SettingsRowItem(
                    icon = Icons.Default.SwapHoriz,
                    title = "Crossfade Duration",
                    subtitle = if (crossfadeSec == 0) "Gapless (0s)" else "${crossfadeSec}s smooth transition",
                    onClick = {
                        val nextSec = when (crossfadeSec) {
                            0 -> 3
                            3 -> 5
                            5 -> 8
                            8 -> 12
                            else -> 0
                        }
                        MusicPlayerManager.setCrossfadeSeconds(nextSec)
                    }
                )

                SettingsToggleRow(
                    icon = Icons.Default.MusicNote,
                    title = "Online Synced Lyrics",
                    subtitle = "Fetch synchronized karaoke lyrics from LRCLIB",
                    checked = lyricsEnabled,
                    onCheckedChange = {
                        lyricsEnabled = it
                        ExtractorPrefs.setLyricsLookupEnabled(it)
                    }
                )

                Spacer(modifier = Modifier.height(16.dp))

                // SECTION 2: Storage & Data Portability
                SettingsSectionHeader("Storage & Data")

                SettingsRowItem(
                    icon = Icons.Default.Storage,
                    title = "Storage & Memory Manager",
                    subtitle = "Manage offline downloads, audio cache & artwork",
                    onClick = onOpenStorageManager
                )

                SettingsRowItem(
                    icon = Icons.Default.Info,
                    title = "Recommendation Metrics",
                    subtitle = "On-device hit rate, taps & completion stats per feed source",
                    onClick = { showRecMetrics = true }
                )

                SettingsRowItem(
                    icon = Icons.Default.SaveAlt,
                    title = "Backup & Restore Library",
                    subtitle = "Export or restore playlists and liked songs via JSON",
                    onClick = onOpenBackupDialog
                )

                SettingsRowItem(
                    icon = Icons.Default.Tune,
                    title = "Backup & Restore Taste Profile",
                    subtitle = "Export or restore taste history & rec metrics via JSON",
                    onClick = { showTasteBackupDialog = true }
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable {
                            val next = !learningPaused
                            learningPaused = next
                            com.ytmusic.clone.data.local.TasteProfileStore.setLearningPaused(next)
                            Toast.makeText(
                                context,
                                if (next) "Taste learning paused" else "Taste learning resumed",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        .padding(horizontal = 4.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (learningPaused) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = null,
                        tint = if (learningPaused) Color(0xFFFFB74D) else YtTextSecondary,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Pause Taste Learning",
                            color = YtTextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = if (learningPaused) "Paused — plays won't update recommendations" else "Listen privately without changing your recommendations",
                            color = YtTextSecondary,
                            fontSize = 11.sp
                        )
                    }
                    Switch(
                        checked = learningPaused,
                        onCheckedChange = { next ->
                            learningPaused = next
                            com.ytmusic.clone.data.local.TasteProfileStore.setLearningPaused(next)
                            Toast.makeText(
                                context,
                                if (next) "Taste learning paused" else "Taste learning resumed",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                // SECTION 3: Privacy & Security
                SettingsSectionHeader("Privacy & Security")

                Card(
                    shape = RoundedCornerShape(10.dp),
                    colors = CardDefaults.cardColors(containerColor = YtSurfaceVariant.copy(alpha = 0.5f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Security, contentDescription = null, tint = Color(0xFF4CAF50), modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Defensive Protection Active", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = YtTextPrimary)
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "• Keystore AES-256-GCM AEAD encryption at rest\n• SafeDNS private IP & SSRF blocking\n• Zero telemetry, zero third-party analytics",
                            fontSize = 11.sp,
                            color = YtTextSecondary,
                            lineHeight = 16.sp
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    ExtractorPrefs.clearVisitorData()
                                    PrefetchManager.clearCache()
                                    Toast.makeText(context, "Anonymous identity token reset", Toast.LENGTH_SHORT).show()
                                },
                                shape = RoundedCornerShape(16.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.weight(1f).height(32.dp)
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(12.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Reset Identity", fontSize = 11.sp, color = YtTextPrimary)
                            }
                            OutlinedButton(
                                onClick = {
                                    LibraryStore.clearHistory()
                                    com.ytmusic.clone.data.network.RecommendationEngine.clearCache()
                                    Toast.makeText(context, "Listening history cleared", Toast.LENGTH_SHORT).show()
                                },
                                shape = RoundedCornerShape(16.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.weight(1f).height(32.dp)
                            ) {
                                Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(12.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Clear History", fontSize = 11.sp, color = YtTextPrimary)
                            }
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(
                            onClick = { showEraseAllConfirm = true },
                            shape = RoundedCornerShape(16.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.fillMaxWidth().height(32.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB71C1C))
                        ) {
                            Icon(Icons.Default.DeleteForever, contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Erase All App Data", fontSize = 11.sp, color = Color.White, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))
                // SECTION 4: Developer Labs & Network Diagnostics (Organized testing area)
                SettingsSectionHeader("Developer Labs & Diagnostics")

                Card(
                    shape = RoundedCornerShape(10.dp),
                    colors = CardDefaults.cardColors(containerColor = YtSurfaceVariant.copy(alpha = 0.5f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.BugReport, contentDescription = null, tint = YtTextSecondary, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Diagnostic Testing Suite", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = YtTextPrimary)
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "InnerTube client tiers, circuit breaker status, synthetic stream probes, and live network retry logs.",
                            fontSize = 11.sp,
                            color = YtTextSecondary
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(
                            onClick = { showDeveloperDiagnostics = true },
                            shape = RoundedCornerShape(16.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = YtSurfaceVariant),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.height(32.dp)
                        ) {
                            Icon(Icons.Default.Tune, contentDescription = null, tint = YtPrimaryRed, modifier = Modifier.size(14.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Open Diagnostic Tools", fontSize = 11.sp, color = YtTextPrimary, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                SettingsSectionHeader("App Updates")

                SettingsRowItem(
                    icon = Icons.Default.SystemUpdate,
                    title = "Check for updates",
                    subtitle = if (isCheckingUpdate) {
                        "Checking GitHub Releases…"
                    } else {
                        "Current version v$currentAppVersion · Tap to check"
                    },
                    onClick = {
                        if (!isCheckingUpdate && !isDownloadingUpdate) {
                            isCheckingUpdate = true
                            coroutineScope.launch {
                                when (val result = AppUpdater.checkForUpdate(context)) {
                                    is AppUpdater.CheckResult.Available -> {
                                        updateStatusError = null
                                        updateProgress = 0
                                        availableUpdate = result.info
                                    }
                                    is AppUpdater.CheckResult.UpToDate -> {
                                        Toast.makeText(
                                            context,
                                            "You're on the latest version (v${result.currentVersion})",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                    is AppUpdater.CheckResult.Error -> {
                                        Toast.makeText(
                                            context,
                                            result.message,
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                }
                                isCheckingUpdate = false
                            }
                        }
                    }
                )

                Spacer(modifier = Modifier.height(20.dp))

                // Close
                Button(
                    onClick = onDismiss,
                    colors = ButtonDefaults.buttonColors(containerColor = YtSurfaceVariant),
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Close", color = YtTextPrimary, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
    if (showTasteBackupDialog) {
        AlertDialog(
            onDismissRequest = { showTasteBackupDialog = false },
            containerColor = YtSurface,
            titleContentColor = YtTextPrimary,
            textContentColor = YtTextSecondary,
            title = { Text("Taste Profile Backup") },
            text = { Text("Save or restore your local taste history and recommendation metrics as a single JSON file.") },
            confirmButton = {
                TextButton(onClick = {
                    showTasteBackupDialog = false
                    exportTasteLauncher.launch("ytmusic-taste-backup.json")
                }) {
                    Text("Export JSON", color = YtTextPrimary, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showTasteBackupDialog = false
                    importTasteLauncher.launch(arrayOf("application/json", "text/plain"))
                }) {
                    Text("Import JSON", color = YtTextPrimary)
                }
            }
        )
    }

    if (showEraseAllConfirm) {
        AlertDialog(
            onDismissRequest = { showEraseAllConfirm = false },
            containerColor = YtSurface,
            titleContentColor = YtTextPrimary,
            textContentColor = YtTextSecondary,
            title = { Text("Erase All App Data?") },
            text = { Text("This will permanently delete all playlists, liked tracks, listening history, downloaded offline files, audio caches, and reset your anonymous device identity.") },
            confirmButton = {
                TextButton(onClick = {
                    LibraryStore.clearAll()
                    PlayerStateStore.clear()
                    DownloadManager.clearAllDownloads(context)
                    AudioCache.clear(context)
                    PrefetchManager.clearCache()
                    ExtractorPrefs.clearVisitorData()
                    com.ytmusic.clone.data.local.TasteProfileStore.clearAll()
                    com.ytmusic.clone.data.network.RecommendationEngine.clearCache()
                    showEraseAllConfirm = false
                    Toast.makeText(context, "All app data, library, and downloads erased", Toast.LENGTH_LONG).show()
                }) {
                    Text("Erase Everything", color = Color(0xFFFF5252), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showEraseAllConfirm = false }) {
                    Text("Cancel", color = YtTextPrimary)
                }
            }
        )
    }

    availableUpdate?.let { info ->
        AlertDialog(
            onDismissRequest = {
                if (!isDownloadingUpdate) {
                    availableUpdate = null
                    updateStatusError = null
                }
            },
            containerColor = YtSurface,
            titleContentColor = YtTextPrimary,
            textContentColor = YtTextSecondary,
            title = {
                Text(
                    text = "Update available (v${info.versionName})",
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val sizeText = if (info.apkSizeBytes > 0L) {
                        val mb = info.apkSizeBytes / (1024.0 * 1024.0)
                        String.format(java.util.Locale.US, "%.1f MB", mb)
                    } else {
                        "Verified APK"
                    }
                    Text(
                        text = "Installed: v$currentAppVersion  •  New: ${info.tagName} ($sizeText)",
                        fontSize = 12.sp,
                        color = YtTextSecondary
                    )
                    if (info.releaseNotes.isNotBlank()) {
                        Text(
                            text = info.releaseNotes,
                            fontSize = 12.sp,
                            color = YtTextPrimary,
                            lineHeight = 17.sp
                        )
                    }
                    if (isDownloadingUpdate) {
                        Spacer(modifier = Modifier.height(4.dp))
                        LinearProgressIndicator(
                            progress = { (updateProgress / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                            color = YtPrimaryRed,
                            trackColor = YtSurfaceVariant
                        )
                        Text(
                            text = if (updateProgress < 100) "Downloading & verifying… $updateProgress%" else "Verified! Opening installer…",
                            fontSize = 11.sp,
                            color = YtTextSecondary
                        )
                    }
                    updateStatusError?.let { err ->
                        Text(
                            text = err,
                            fontSize = 12.sp,
                            color = Color(0xFFFF5252)
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !isDownloadingUpdate,
                    onClick = {
                        if (!AppUpdater.canInstallPackages(context)) {
                            AppUpdater.openInstallPermissionSettings(context)
                            Toast.makeText(
                                context,
                                "Allow 'Install unknown apps', then tap Update Now again.",
                                Toast.LENGTH_LONG
                            ).show()
                            return@TextButton
                        }
                        isDownloadingUpdate = true
                        updateStatusError = null
                        updateProgress = 0
                        coroutineScope.launch {
                            val result = AppUpdater.downloadAndVerify(context, info) { pct ->
                                updateProgress = pct
                            }
                            isDownloadingUpdate = false
                            result.onSuccess { apkFile ->
                                when (val install = AppUpdater.launchInstall(context, apkFile)) {
                                    is AppUpdater.InstallResult.Launched -> {
                                        availableUpdate = null
                                    }
                                    is AppUpdater.InstallResult.PermissionSettingsOpened -> {
                                        Toast.makeText(
                                            context,
                                            "Allow installs from this app, then tap Update Now again.",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                    is AppUpdater.InstallResult.Error -> {
                                        updateStatusError = install.message
                                    }
                                }
                            }.onFailure { err ->
                                updateStatusError = err.message ?: "Update failed"
                            }
                        }
                    }
                ) {
                    Text(
                        text = if (isDownloadingUpdate) "Downloading…" else "Update Now",
                        color = YtPrimaryRed,
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isDownloadingUpdate,
                    onClick = {
                        availableUpdate = null
                        updateStatusError = null
                    }
                ) {
                    Text("Later", color = YtTextPrimary)
                }
            }
        )
    }

    if (showRecMetrics) {
        val metrics = remember { com.ytmusic.clone.data.local.TasteProfileStore.getAllSourceMetrics() }
        AlertDialog(
            onDismissRequest = { showRecMetrics = false },
            containerColor = YtSurface,
            title = { Text("Recommendation Metrics", color = YtTextPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (metrics.isEmpty()) {
                        Text(
                            "No impressions recorded yet. Browse Home and play songs to populate local metrics.",
                            color = YtTextSecondary,
                            fontSize = 13.sp
                        )
                    } else {
                        metrics.forEach { m ->
                            val hitPct = (m.hitRate * 100).toInt()
                            val compPct = (m.completionRate * 100).toInt()
                            Text(
                                text = "${m.source}: ${m.impressions} impr · ${m.taps} taps (${hitPct}%) · ${m.completes}✓ / ${m.skips}✕ (${compPct}%)",
                                color = YtTextPrimary,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showRecMetrics = false }) { Text("Close", color = YtPrimaryRed) }
            },
            dismissButton = {
                if (metrics.isNotEmpty()) {
                    TextButton(onClick = {
                        com.ytmusic.clone.data.local.TasteProfileStore.clearSourceMetrics()
                        showRecMetrics = false
                    }) { Text("Reset", color = YtTextSecondary) }
                }
            }
        )
    }

}

@Composable
private fun SettingsSectionHeader(title: String) {
    Text(
        text = title.uppercase(),
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        color = YtPrimaryRed,
        letterSpacing = 0.5.sp,
        modifier = Modifier.padding(vertical = 6.dp)
    )
}

@Composable
private fun SettingsRowItem(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = YtTextSecondary, modifier = Modifier.size(20.dp))
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = YtTextPrimary)
            Text(subtitle, fontSize = 11.sp, color = YtTextSecondary)
        }
        Icon(Icons.Default.ChevronRight, contentDescription = null, tint = YtTextSecondary, modifier = Modifier.size(16.dp))
    }
}

@Composable
private fun SettingsToggleRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = YtTextSecondary, modifier = Modifier.size(20.dp))
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = YtTextPrimary)
            Text(subtitle, fontSize = 11.sp, color = YtTextSecondary)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = YtPrimaryRed,
                uncheckedThumbColor = YtTextSecondary,
                uncheckedTrackColor = YtBackground
            )
        )
    }

}
