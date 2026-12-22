        pendingUpdate?.let { info ->
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = YtSurface,
                border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF333333)),
                shadowElevation = 8.dp,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .fillMaxWidth()
                    .zIndex(10f)
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.SystemUpdate,
                            contentDescription = null,
                            tint = YtPrimaryRed,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isDownloadingUpdate) {
                                    if (updateProgress < 100) "Downloading ${info.tagName}… $updateProgress%"
                                    else "Verified! Opening installer…"
                                } else {
                                    "Update ${info.tagName} available"
                                },
                                color = YtTextPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                            Text(
                                text = updateError ?: if (isDownloadingUpdate) {
                                    "Checking release key signature"
                                } else {
                                    "Tap to install · notes in Settings"
                                },
                                color = if (updateError != null) Color(0xFFFF5252) else YtTextSecondary,
                                fontSize = 11.sp,
                                maxLines = 1
                            )
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        if (!isDownloadingUpdate) {
                            Button(
                                onClick = {
                                    isDownloadingUpdate = true
                                    updateError = null
                                    updateProgress = 0
                                    scope.launch {
                                        val res = AppUpdater.downloadAndVerify(context, info) { pct ->
                                            updateProgress = pct
                                        }
                                        isDownloadingUpdate = false
                                        res.onSuccess { apkFile ->
                                            when (val install = AppUpdater.launchInstall(context, apkFile)) {
                                                is AppUpdater.InstallResult.Launched -> pendingUpdate = null
                                                is AppUpdater.InstallResult.PermissionSettingsOpened -> {
                                                    android.widget.Toast.makeText(
                                                        context,
                                                        "Allow installs from this app, then tap Update again.",
                                                        android.widget.Toast.LENGTH_LONG
                                                    ).show()
                                                }
                                                is AppUpdater.InstallResult.Error -> updateError = install.message
                                            }
                                        }.onFailure { err ->
                                            updateError = err.message ?: "Update failed"
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(16.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = YtPrimaryRed),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                modifier = Modifier.height(30.dp)
                            ) {
                                Text(
                                    text = "Update",
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            IconButton(
                                onClick = {
                                    pendingUpdate = null
                                    updateError = null
                                },
                                modifier = Modifier.size(30.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Dismiss update",
                                    tint = YtTextSecondary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                    if (isDownloadingUpdate) {
                        LinearProgressIndicator(
                            progress = { (updateProgress / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(2.dp),
                            color = YtPrimaryRed,
                            trackColor = YtSurfaceVariant
                        )
                    }
                }
            }
        }package com.ytmusic.clone

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.zIndex
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.ytmusic.clone.ui.components.PanelGesture
import com.ytmusic.clone.ui.components.PanelMotion
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.core.content.ContextCompat
import com.ytmusic.clone.data.network.AppUpdater
import com.ytmusic.clone.player.MusicPlayerManager
import com.ytmusic.clone.player.MusicPlayerService
import com.ytmusic.clone.ui.components.FullPlayerSheet
import com.ytmusic.clone.ui.components.MiniPlayer
import com.ytmusic.clone.ui.screens.HomeScreen
import com.ytmusic.clone.ui.screens.LibraryScreen
import com.ytmusic.clone.ui.screens.SearchScreen
import com.ytmusic.clone.ui.theme.*

class MainActivity : ComponentActivity() {

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Force explicit title and TaskDescription so Android Recent Apps switcher displays "YT Music" instead of package name
        title = getString(R.string.app_name)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                setTaskDescription(
                    android.app.ActivityManager.TaskDescription.Builder()
                        .setLabel(getString(R.string.app_name))
                        .build()
                )
            } else {
                @Suppress("DEPRECATION")
                setTaskDescription(
                    android.app.ActivityManager.TaskDescription(
                        getString(R.string.app_name),
                        null,
                        0xFF030303.toInt()
                    )
                )
            }
        } catch (e: Exception) {
            // Ignore if OEM modifies TaskDescription
        }

        initializeUnlockedSession(intent)

        setContent {
            YTMusicTheme {
                MainApp()
            }
        }
    }

    private fun initializeUnlockedSession(launchIntent: Intent?) {
        // Initialize audio engine immediately
        MusicPlayerManager.getOrCreatePlayer(this)

        // Show the last song (paused) if nothing is playing yet
        MusicPlayerManager.restoreLastSession(this)

        // Start MusicPlayerService while in foreground so lockscreen & media session are always ready
        try {
            val serviceIntent = Intent(this, MusicPlayerService::class.java)
            startService(serviceIntent)
        } catch (e: Exception) {
            Log.w("MainActivity", "Failed to start MusicPlayerService on create", e)
        }

        // Request notification permission for playback controls on Android 13+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                requestPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (launchIntent?.getBooleanExtra("open_full_player", false) == true) {
            MusicPlayerManager.setFullPlayerExpanded(true)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("open_full_player", false)) {
            MusicPlayerManager.setFullPlayerExpanded(true)
        }
    }

    // App goes to the background (home button, recent apps, screen off): save our place.
    override fun onStart() {
        super.onStart()
        MusicPlayerManager.setVideoSurfaceActive(true)
        MusicPlayerManager.ensureNotificationIfPlaying(this)
    }

    override fun onStop() {
        super.onStop()
        MusicPlayerManager.setVideoSurfaceActive(false)
        MusicPlayerManager.saveState()
    }
}

enum class NavigationItem(val label: String, val icon: ImageVector) {
    HOME("Home", Icons.Default.Home),
    SEARCH("Search", Icons.Default.Search),
    LIBRARY("Library", Icons.Default.LibraryMusic)
}

/** v7.64: eased 0..1 curve so cross-fades start and end gently instead of linearly. */
private fun smoothStep(t: Float): Float {
    val x = t.coerceIn(0f, 1f)
    return x * x * (3f - 2f * x)
}

@Composable
fun MainApp() {
    var currentTab by remember { mutableStateOf(NavigationItem.HOME) }
    var pendingSearch by remember { mutableStateOf<String?>(null) }
    val isFullPlayerExpanded by MusicPlayerManager.isFullPlayerExpanded.collectAsState()
    val currentSong by MusicPlayerManager.currentSong.collectAsState()

    val hasSong = currentSong != null
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    var expansion by remember { mutableFloatStateOf(if (isFullPlayerExpanded && hasSong) 1f else 0f) }
    var settleTarget by remember { mutableFloatStateOf(expansion) }
    var settleJob by remember { mutableStateOf<Job?>(null) }

    var navBarHeightPx by remember { mutableFloatStateOf(with(density) { 52.dp.toPx() }) }
    var miniPlayerHeightPx by remember { mutableFloatStateOf(with(density) { 56.dp.toPx() }) }
    var screenHeightPx by remember { mutableFloatStateOf(0f) }

    // Docked position is exactly above the bottom navigation bar
    fun travelPx() = (screenHeightPx - navBarHeightPx - miniPlayerHeightPx).coerceAtLeast(1f)

    fun settle(open: Boolean, velocityPxPerSec: Float = 0f) {
        settleJob?.cancel()
        val target = if (open) 1f else 0f
        settleTarget = target
        settleJob = scope.launch {
            MusicPlayerManager.setFullPlayerExpanded(open)
            if (open && expansion <= 0f) {
                // Mount the heavy full player first and let its first composition finish, so it can't
                // eat the first frames of the animation (the clock would then skip ahead = a visible jerk).
                expansion = 0.0005f
                withFrameNanos { }
                withFrameNanos { }
            }
            val from = expansion
            val v0 = -velocityPxPerSec / travelPx()
            val toward = if (target > from) v0 else -v0
            animate(
                initialValue = from,
                targetValue = target,
                animationSpec = PanelMotion.spec(kotlin.math.abs(target - from), toward)
            ) { v, _ -> expansion = v.coerceIn(0f, 1f) }
        }
    }

    LaunchedEffect(isFullPlayerExpanded, hasSong) {
        val open = isFullPlayerExpanded && hasSong
        val target = if (open) 1f else 0f
        if (settleTarget != target) settle(open)
    }

    var isDraggingPanel by remember { mutableStateOf(false) }
    val onPanelDragStart: () -> Unit = {
        isDraggingPanel = true
        settleJob?.cancel()
    }
    val onPanelDrag: (Float) -> Unit = { dy ->
        expansion = (expansion - dy / travelPx()).coerceIn(0f, 1f)
    }
    val onPanelDragEnd: (Float) -> Unit = { vy ->
        isDraggingPanel = false
        settle(PanelGesture.settleExpanded(expansion, vy, flingVelocity = with(density) { 600.dp.toPx() }), vy)
    }

    val context = androidx.compose.ui.platform.LocalContext.current
    var lastBackPressTime by remember { mutableLongStateOf(0L) }

    var pendingUpdate by remember { mutableStateOf<AppUpdater.UpdateInfo?>(null) }
    var isDownloadingUpdate by remember { mutableStateOf(false) }
    var updateProgress by remember { mutableIntStateOf(0) }
    var updateError by remember { mutableStateOf<String?>(null) }

    // Quiet background update check once per app launch; ignores errors/offline
    LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            AppUpdater.cleanupOldUpdates(context)
        }
        val result = AppUpdater.checkForUpdate(context)
        if (result is AppUpdater.CheckResult.Available) {
            pendingUpdate = result.info
        }
    }

    // Official hierarchical back navigation:
    // 1. If player is open -> collapse player to MiniPlayer
    // 2. If on Search or Library tab -> return to Home tab
    // 3. If on Home tab -> show "Press back again to exit"
    BackHandler(enabled = true) {
        if (isFullPlayerExpanded || expansion > 0f) {
            settle(false)
        } else if (currentTab != NavigationItem.HOME) {
            currentTab = NavigationItem.HOME
        } else {
            val now = System.currentTimeMillis()
            if (now - lastBackPressTime < 2000L) {
                (context as? android.app.Activity)?.finish()
            } else {
                lastBackPressTime = now
                android.widget.Toast.makeText(context, "Press back again to exit", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { screenHeightPx = it.height.toFloat() }
            .background(YtBackground)
    ) {
        // 1. Primary Content Area (Home, Search, Library)
        val bottomBarPadding = if (hasSong) {
            with(density) { (navBarHeightPx + miniPlayerHeightPx).toDp() }
        } else {
            with(density) { navBarHeightPx.toDp() }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = bottomBarPadding)
        ) {
            when (currentTab) {
                NavigationItem.HOME -> HomeScreen(
                    onNavigateToSearch = { currentTab = NavigationItem.SEARCH },
                    onMoodSearch = { q ->
                        pendingSearch = q
                        currentTab = NavigationItem.SEARCH
                    }
                )
                NavigationItem.SEARCH -> SearchScreen(
                    onNavigateBack = { currentTab = NavigationItem.HOME },
                    initialQuery = pendingSearch,
                    onInitialQueryConsumed = { pendingSearch = null }
                )
                NavigationItem.LIBRARY -> LibraryScreen()
            }
        }

        // 2. The Unified Player Sheet
        if (hasSong) {
            // v7.66: these are derived so MainApp does NOT recompose on every animation frame
            // (that was re-running the whole player UI per frame = the jitter near the ends).
            val fullMounted by remember { derivedStateOf { expansion > 0f } }
            val miniMounted by remember { derivedStateOf { isDraggingPanel || expansion < 1f } }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        translationY = (1f - expansion) * travelPx()
                        val r = (1f - expansion) * 16.dp.toPx()
                        shape = RoundedCornerShape(
                            topStart = CornerSize(r), topEnd = CornerSize(r),
                            bottomEnd = CornerSize(0f), bottomStart = CornerSize(0f)
                        )
                        clip = true
                    }
                    .background(YtBackground) // 100% OPAQUE - NO BLACK DIM SCRIM, NO TRANSLUCENT GHOSTING
            ) {
                // FULL PLAYER CONTENT (fades in smoothly as expansion increases)
                if (fullMounted) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                alpha = smoothStep((expansion - 0.04f) / 0.26f)
                            }
                    ) {
                        FullPlayerSheet(
                            onDismiss = { settle(false) },
                            onPanelDragStart = onPanelDragStart,
                            onPanelDrag = onPanelDrag,
                            onPanelDragEnd = onPanelDragEnd
                        )
                    }
                }

                // MINI PLAYER CONTENT: stays mounted for the entire drag gesture so slow drags
                // never dispose pointerInput; only unmounts once settled at full expansion.
                if (miniMounted) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .onSizeChanged { miniPlayerHeightPx = it.height.toFloat() }
                            .graphicsLayer {
                                alpha = 1f - smoothStep((expansion - 0.04f) / 0.26f)
                            }
                    ) {
                        MiniPlayer(
                            onClick = { settle(true) },
                            onPanelDragStart = onPanelDragStart,
                            onPanelDrag = onPanelDrag,
                            onPanelDragEnd = onPanelDragEnd
                        )
                    }
                }
            }
        }

        // 3. Compact YouTube Music Bottom Navigation Bar (52dp height, matching official app)
        Surface(
            color = YtSurface,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .onSizeChanged { navBarHeightPx = it.height.toFloat() }
                .graphicsLayer {
                    translationY = (expansion * 1.25f).coerceIn(0f, 1f) * navBarHeightPx
                }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
            ) {
                // 0.5dp subtle top divider line, matching official app
                Divider(
                    color = Color(0xFF282828),
                    thickness = 0.5.dp
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    horizontalArrangement = Arrangement.SpaceAround,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    NavigationItem.values().forEach { item ->
                        val selected = currentTab == item
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null
                                ) { currentTab = item }
                        ) {
                            Icon(
                                imageVector = item.icon,
                                contentDescription = item.label,
                                tint = if (selected) Color.White else YtTextSecondary,
                                modifier = Modifier.size(24.dp)
                            )
                            Spacer(modifier = Modifier.height(3.dp))
                            Text(
                                text = item.label,
                                color = if (selected) Color.White else YtTextSecondary,
                                fontSize = 10.5.sp,
                                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal
                            )
                        }
                    }
                }
            }
        }

        pendingUpdate?.let { info ->
            AlertDialog(
                onDismissRequest = {
                    if (!isDownloadingUpdate) {
                        pendingUpdate = null
                        updateError = null
                    }
                },
                containerColor = YtSurface,
                titleContentColor = YtTextPrimary,
                textContentColor = YtTextSecondary,
                title = {
                    Text(
                        text = "Update available",
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Version ${info.tagName} is ready to install.",
                            color = YtTextPrimary,
                            fontSize = 14.sp
                        )
                        if (info.releaseNotes.isNotBlank()) {
                            Text(
                                text = info.releaseNotes.take(400),
                                color = YtTextSecondary,
                                fontSize = 12.sp,
                                lineHeight = 16.sp
                            )
                        }
                        if (isDownloadingUpdate) {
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
                        updateError?.let { err ->
                            Text(text = err, fontSize = 12.sp, color = Color(0xFFFF5252))
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = !isDownloadingUpdate,
                        onClick = {
                            isDownloadingUpdate = true
                            updateError = null
                            updateProgress = 0
                            scope.launch {
                                val res = AppUpdater.downloadAndVerify(context, info) { pct ->
                                    updateProgress = pct
                                }
                                isDownloadingUpdate = false
                                res.onSuccess { apkFile ->
                                    when (val install = AppUpdater.launchInstall(context, apkFile)) {
                                        is AppUpdater.InstallResult.Launched -> pendingUpdate = null
                                        is AppUpdater.InstallResult.PermissionSettingsOpened -> {
                                            android.widget.Toast.makeText(
                                                context,
                                                "Allow installs from this app, then tap Update again.",
                                                android.widget.Toast.LENGTH_LONG
                                            ).show()
                                        }
                                        is AppUpdater.InstallResult.Error -> updateError = install.message
                                    }
                                }.onFailure { err ->
                                    updateError = err.message ?: "Update failed"
                                }
                            }
                        }
                    ) {
                        Text(
                            text = if (isDownloadingUpdate) "Downloading…" else "Update",
                            color = YtPrimaryRed,
                            fontWeight = FontWeight.Bold
                        )
                    }
                },
                dismissButton = {
                    TextButton(
                        enabled = !isDownloadingUpdate,
                        onClick = {
                            pendingUpdate = null
                            updateError = null
                        }
                    ) {
                        Text("Later", color = YtTextPrimary)
                    }
                }
            )
        }
    }
}
