package com.ytmusic.clone.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.ytmusic.clone.data.local.LibraryStore
import com.ytmusic.clone.data.model.Song
import com.ytmusic.clone.data.network.YouTubeExtractor
import com.ytmusic.clone.player.MusicPlayerManager
import com.ytmusic.clone.ui.components.SongListItem
import com.ytmusic.clone.ui.theme.*
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

data class HomeFeedSection(
    val title: String,
    val query: String,
    val songs: List<Song>,
    val categoryTag: String? = null,
    val sourceTag: String = "catalog_shelf"
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
    onNavigateToSearch: () -> Unit,
    onMoodSearch: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val history by LibraryStore.history.collectAsState()
    val liked by LibraryStore.liked.collectAsState()
    val listState = rememberLazyListState()
    val quickPicksState = rememberLazyListState()
    val snapFlingBehavior = rememberSnapFlingBehavior(lazyListState = quickPicksState)

    // YouTube Music Mood Categories
    val moods = remember {
        listOf(
            "Energize" to "energetic upbeat songs",
            "Workout" to "workout gym music",
            "Relax" to "relaxing chill music",
            "Focus" to "focus study music",
            "Commute" to "driving commute songs"
        )
    }

    var selectedMood by remember { mutableStateOf<String?>(null) }
    var showTuneTasteDialog by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!com.ytmusic.clone.data.local.TasteProfileStore.hasCompletedTasteOnboarding()) {
            showTuneTasteDialog = true
        }
    }
    var refreshTrigger by remember { mutableIntStateOf(0) }
    var chosenArtistFilter by remember(refreshTrigger) { mutableStateOf<String?>(null) }
    var isRefreshing by remember { mutableStateOf(false) }

    // Curated fallback tracks for instant offline/cold start play
    val initialFallbackSongs = remember {
        listOf(
            Song("jfKfPfyJRdk", "lofi hip hop radio - beats to relax/study to", "Lofi Girl", 0, "https://i.ytimg.com/vi/jfKfPfyJRdk/sddefault.jpg"),
            Song("fJ9rUzIMcZQ", "Bohemian Rhapsody", "Queen", 359, "https://i.ytimg.com/vi/fJ9rUzIMcZQ/sddefault.jpg"),
            Song("kJQP7kiw5Fk", "Despacito", "Luis Fonsi ft. Daddy Yankee", 281, "https://i.ytimg.com/vi/kJQP7kiw5Fk/sddefault.jpg"),
            Song("JGwWNGJdvx8", "Shape of You", "Ed Sheeran", 233, "https://i.ytimg.com/vi/JGwWNGJdvx8/sddefault.jpg"),
            Song("hT_nvWreIhg", "Counting Stars", "OneRepublic", 257, "https://i.ytimg.com/vi/hT_nvWreIhg/sddefault.jpg"),
            Song("3JZ_D3ELwOQ", "Radioactive", "Imagine Dragons", 187, "https://i.ytimg.com/vi/3JZ_D3ELwOQ/sddefault.jpg"),
            Song("kXYiU_JCYtU", "Numb", "Linkin Park", 186, "https://i.ytimg.com/vi/kXYiU_JCYtU/sddefault.jpg"),
            Song("09R8_2nJtjg", "Sugar", "Maroon 5", 235, "https://i.ytimg.com/vi/09R8_2nJtjg/sddefault.jpg"),
            Song("OPf0YbXqDm0", "Uptown Funk", "Mark Ronson ft. Bruno Mars", 270, "https://i.ytimg.com/vi/OPf0YbXqDm0/sddefault.jpg"),
            Song("CevxZvSJLk8", "Roar", "Katy Perry", 223, "https://i.ytimg.com/vi/CevxZvSJLk8/sddefault.jpg"),
            Song("YQHsXMglC9A", "Hello", "Adele", 295, "https://i.ytimg.com/vi/YQHsXMglC9A/sddefault.jpg"),
            Song("450p7goxZqg", "All of Me", "John Legend", 269, "https://i.ytimg.com/vi/450p7goxZqg/sddefault.jpg")
        )
    }

    var quickPicks by remember { mutableStateOf(initialFallbackSongs) }

    // Catalog of general sections
    val generalSectionCatalog = remember {
        listOf(
            Triple("Trending Now", "trending music songs", "GLOBAL CHARTS"),
            Triple("Chill & Relax", "chill acoustic relax music", "CHILL VIBES"),
            Triple("Energy Boost", "high energy workout gym music", "POWER UP"),
            Triple("Focus & Study", "focus study beats lofi", "FLOW STATE"),
            Triple("Feel-Good Pop", "feel good upbeat pop hits", "POP SPOTLIGHT"),
            Triple("Global Top Hits", "global top hits 2026", "TOP 50"),
            Triple("Hip-Hop & R&B", "top hip hop and r&b hits", "STREET BEATS"),
            Triple("Rock Classics", "rock alternative hits", "TIMELESS ROCK"),
            Triple("Late Night Drive", "night synthwave drive songs", "AFTER DARK"),
            Triple("Acoustic Coffeehouse", "acoustic guitar coffee songs", "COFFEEHOUSE")
        )
    }

    // Mood-specific curated section maps
    val moodSectionCatalog = remember(selectedMood) {
        when (selectedMood) {
            "Energize" -> listOf(
                Triple("High Energy Hits", "high energy pop dance hits", "PARTY PULSE"),
                Triple("Club & Electronic", "electronic dance music party", "CLUB NIGHT"),
                Triple("Upbeat Anthems", "upbeat feel good songs", "FEEL GOOD"),
                Triple("Bass & Beats", "bass heavy dance songs", "HEAVY BASS")
            )
            "Workout" -> listOf(
                Triple("Gym Motivation", "gym motivation workout songs", "PUSH HARDER"),
                Triple("Cardio & Running", "running bpm cardio music", "CARDIO RHYTHM"),
                Triple("Power Hip-Hop", "workout trap hip hop", "HEAVY WEIGHTS"),
                Triple("Hard Rock Training", "heavy rock workout songs", "ROCK ENERGY")
            )
            "Relax" -> listOf(
                Triple("Peaceful Acoustic", "peaceful acoustic guitar songs", "TRANQUILITY"),
                Triple("Lofi & Chillout", "lofi chill beats relax", "LOFI LOUNGE"),
                Triple("Ambient Evening", "ambient relaxing music sleep", "SLOW DOWN"),
                Triple("Soft Piano Melodies", "soft calming piano music", "MEDITATION")
            )
            "Focus" -> listOf(
                Triple("Deep Focus & Study", "deep focus study beats", "CONCENTRATION"),
                Triple("Coding & Flow State", "synthwave coding focus beats", "SYNTH FLOW"),
                Triple("Instrumental Focus", "instrumental study background music", "NO WORDS"),
                Triple("Brainwave Beats", "binaural focus ambient music", "DEEP WORK")
            )
            "Commute" -> listOf(
                Triple("Late Night Drive", "night drive synthwave songs", "HIGHWAY CRUISING"),
                Triple("Road Trip Classics", "road trip rock pop classics", "SING ALONG"),
                Triple("Morning Commute Hits", "morning radio commute songs", "ON THE ROAD"),
                Triple("City Lights Beats", "chill hip hop commute vibes", "CITY NIGHTS")
            )
            else -> generalSectionCatalog
        }
    }

    var loadedSections by remember { mutableStateOf<List<HomeFeedSection>>(emptyList()) }
    var catalogOffset by remember { mutableIntStateOf(2) }
    var isLoadingMore by remember { mutableStateOf(false) }

    // Smart Personalized Feed Fetcher: triggers on launch, on manual refresh, or on mood filter change
    LaunchedEffect(selectedMood, refreshTrigger) {
        isRefreshing = true
        catalogOffset = 2
        if (refreshTrigger > 0) {
            com.ytmusic.clone.data.network.RecommendationEngine.clearCache()
        }
        try {
            coroutineScope {
                val (qpResult, smartSections) = com.ytmusic.clone.data.network.RecommendationEngine.loadPersonalizedHome(
                    selectedMood = selectedMood,
                    forceRefresh = refreshTrigger > 0
                )
                if (qpResult.isNotEmpty()) {
                    quickPicks = qpResult
                }

                val mappedSmart = smartSections.map { HomeFeedSection(it.title, it.query, it.songs, it.subtitle, it.sourceTag) }
                val shelfBatch = buildList {
                    if (qpResult.isNotEmpty()) add("quick_picks" to qpResult.map { it.id })
                    mappedSmart.forEach { add(it.sourceTag to it.songs.map { s -> s.id }) }
                }
                if (shelfBatch.isNotEmpty()) {
                    com.ytmusic.clone.data.local.TasteProfileStore.recordShelfImpressions(shelfBatch)
                }
                val secResults = if (mappedSmart.size < 2) {
                    val item = moodSectionCatalog.firstOrNull()
                    catalogOffset = if (item != null) 1 else 0
                    if (item != null) {
                        val raw = YouTubeExtractor.searchSongs(item.second)
                        val songs = com.ytmusic.clone.data.network.RecommendationEngine.rankAndDiversify(raw, maxPerArtist = 2, limit = 14)
                        if (songs.isNotEmpty()) listOf(HomeFeedSection(item.first, item.second, songs, item.third)) else emptyList()
                    } else emptyList()
                } else {
                    catalogOffset = 0
                    emptyList()
                }
                loadedSections = (mappedSmart + secResults).distinctBy { it.title }
            }
        } catch (_: Exception) {
        } finally {
            isRefreshing = false
        }
    }

    // Continuous scroll detection: loads 2 more sections at a time without skipping or stalling
    val shouldLoadMore by remember {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val total = layoutInfo.totalItemsCount
            val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            total > 0 && lastVisible >= total - 2 && catalogOffset < moodSectionCatalog.size && !isLoadingMore && !isRefreshing
        }
    }

    LaunchedEffect(shouldLoadMore) {
        if (shouldLoadMore && catalogOffset < moodSectionCatalog.size && !isLoadingMore && !isRefreshing) {
            isLoadingMore = true
            val item = moodSectionCatalog.getOrNull(catalogOffset)
            catalogOffset += 1
            try {
                if (item != null) {
                    kotlinx.coroutines.delay(350L)
                    val raw = YouTubeExtractor.searchSongs(item.second)
                    val songs = com.ytmusic.clone.data.network.RecommendationEngine.rankAndDiversify(raw, maxPerArtist = 2, limit = 14)
                    if (songs.isNotEmpty()) {
                        loadedSections = (loadedSections + HomeFeedSection(item.first, item.second, songs, item.third)).distinctBy { it.title }
                    }
                }
            } catch (_: Exception) {
            } finally {
                isLoadingMore = false
            }
        }
    }

    val currentSong by MusicPlayerManager.currentSong.collectAsState()
    val currentSongId = currentSong?.id
    val jumpBackIn = remember(history, liked, selectedMood) {
        if (selectedMood == null) (history + liked).distinctBy { it.id }.take(4) else emptyList()
    }
    val liftQueue = remember(quickPicks, liked, loadedSections, selectedMood) {
        if (selectedMood == null) {
            val pool = (quickPicks + liked + loadedSections.flatMap { it.songs }).distinctBy { it.id }
            com.ytmusic.clone.data.network.RecommendationEngine.buildMoodLiftQueue(pool, limit = 5)
        } else emptyList()
    }

    val topMoodTint = remember(selectedMood) {
        when (selectedMood) {
            "Energize" -> Color(0xFF3A1A10)
            "Workout" -> Color(0xFF3A0F14)
            "Relax" -> Color(0xFF102A2E)
            "Focus" -> Color(0xFF142038)
            "Commute" -> Color(0xFF281B36)
            "Sad" -> Color(0xFF171C2E)
            else -> {
                when (com.ytmusic.clone.data.local.TasteProfileStore.getCurrentTimeBucket()) {
                    "MORNING" -> Color(0xFF2F2112)
                    "AFTERNOON" -> Color(0xFF11252B)
                    "EVENING" -> Color(0xFF2A1828)
                    else -> Color(0xFF1D1530)
                }
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(YtBackground)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(260.dp)
                .background(
                    androidx.compose.ui.graphics.Brush.verticalGradient(
                        colors = listOf(topMoodTint, Color.Transparent)
                    )
                )
        )
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 16.dp)
        ) {
        // App Bar
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(YtPrimaryRed),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .clip(CircleShape)
                                .border(1.5.dp, Color.White.copy(alpha = 0.45f), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = "Logo",
                                tint = Color.White,
                                modifier = Modifier
                                    .size(11.dp)
                                    .offset(x = 0.8.dp)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Music",
                        color = YtTextPrimary,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { refreshTrigger++ }) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Refresh Feed",
                            tint = if (isRefreshing) YtPrimaryRed else YtTextPrimary
                        )
                    }
                    IconButton(onClick = onNavigateToSearch) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = "Search",
                            tint = YtTextPrimary
                        )
                    }
                }
            }
        }

        // Mood Chips Row (In-Place Dynamic Filtering)
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                // "All" filter chip
                val isAllSelected = selectedMood == null
                Box(
                    modifier = Modifier
                        .padding(end = 8.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (isAllSelected) YtPrimaryRed else YtChipBackground.copy(alpha = 0.82f))
                        .border(0.75.dp, if (isAllSelected) Color.Transparent else Color.White.copy(alpha = 0.10f), RoundedCornerShape(8.dp))
                        .clickable { selectedMood = null }
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = "All",
                        color = YtTextPrimary,
                        fontSize = 13.sp,
                        fontWeight = if (isAllSelected) FontWeight.Bold else FontWeight.Medium
                    )
                }

                moods.forEach { (label, _) ->
                    val isSelected = selectedMood == label
                    Box(
                        modifier = Modifier
                            .padding(end = 8.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (isSelected) YtPrimaryRed else YtChipBackground.copy(alpha = 0.82f))
                            .border(0.75.dp, if (isSelected) Color.Transparent else Color.White.copy(alpha = 0.10f), RoundedCornerShape(8.dp))
                            .clickable {
                                selectedMood = if (isSelected) null else label
                            }
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = label,
                            color = YtTextPrimary,
                            fontSize = 13.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .padding(end = 8.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(YtChipBackground)
                        .border(1.dp, YtPrimaryRed.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                        .clickable { showTuneTasteDialog = true }
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = "Tune Taste",
                        color = YtTextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        // Live Daylist Hero Card (updates dynamically with hour + learned vibe)
        if (selectedMood == null && quickPicks.isNotEmpty()) {
            item(key = "daylist_hero") {
                val (dayTitle, dayVibe) = remember(refreshTrigger, quickPicks) {
                    com.ytmusic.clone.data.network.RecommendationEngine.buildDaylistTitle()
                }
                val daylistSongs = remember(quickPicks, loadedSections) {
                    val tod = loadedSections.firstOrNull { it.sourceTag == "time_of_day" }?.songs.orEmpty()
                    (tod + quickPicks).distinctBy { it.id }.take(15)
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(
                            androidx.compose.ui.graphics.Brush.linearGradient(
                                colors = listOf(Color(0xFF231D3B), Color(0xFF171E30), Color(0xFF121212))
                            )
                        )
                        .clickable {
                            if (daylistSongs.isNotEmpty()) {
                                com.ytmusic.clone.data.local.TasteProfileStore.recordTap("daylist")
                                MusicPlayerManager.setActivePlaySource("daylist")
                                MusicPlayerManager.playSong(context, daylistSongs.first(), daylistSongs)
                                MusicPlayerManager.setFullPlayerExpanded(true)
                            }
                        }
                        .padding(16.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                text = "YOUR LIVE DAYLIST",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = YtPrimaryRed,
                                letterSpacing = 0.8.sp
                            )
                            Spacer(modifier = Modifier.height(3.dp))
                            Text(
                                text = dayTitle,
                                fontSize = 19.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                            Text(
                                text = "$dayVibe · ${daylistSongs.size} tracks",
                                fontSize = 12.sp,
                                color = Color.White.copy(alpha = 0.78f),
                                maxLines = 1
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(YtPrimaryRed),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = "Play Daylist",
                                tint = Color.White,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                }
            }
        }

        // Subtle loading indicator when refreshing feed
        if (isRefreshing) {
            item {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp),
                    color = YtPrimaryRed,
                    trackColor = Color.Transparent
                )
            }
        }

        // Jump Back In (2x2 instant local compact tile grid)
        if (jumpBackIn.size >= 2) {
            item(key = "jump_back_in") {
                JumpBackInGrid(
                    songs = jumpBackIn,
                    currentSongId = currentSongId,
                    onPlay = { song ->
                        com.ytmusic.clone.data.local.TasteProfileStore.recordTap("jump_back_in", song.id, jumpBackIn.indexOfFirst { it.id == song.id })
                        MusicPlayerManager.setActivePlaySource("jump_back_in")
                        MusicPlayerManager.playSong(context, song, jumpBackIn)
                        MusicPlayerManager.setFullPlayerExpanded(true)
                    }
                )
            }
        }

        // Quick Picks Header (YT Music Style)
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = if (selectedMood != null) "START RADIO • ${selectedMood!!.uppercase()}" else "START RADIO FROM A SONG",
                        fontSize = 11.sp,
                        color = YtTextSecondary,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.5.sp
                    )
                    Text(
                        text = if (selectedMood != null) "Quick picks • $selectedMood" else "Quick picks",
                        fontSize = 22.sp,
                        color = YtTextPrimary,
                        fontWeight = FontWeight.Bold
                    )
                }

                Button(
                    onClick = {
                        if (quickPicks.isNotEmpty()) {
                            com.ytmusic.clone.data.local.TasteProfileStore.recordTap("quick_picks")
                            MusicPlayerManager.setActivePlaySource("quick_picks")
                            MusicPlayerManager.playSong(context, quickPicks.first(), quickPicks)
                            MusicPlayerManager.setFullPlayerExpanded(true)
                        }
                    },
                    shape = RoundedCornerShape(20.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.height(32.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = YtChipBackground)
                ) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = null,
                        tint = YtTextPrimary,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(text = "Play all", fontSize = 12.sp, color = YtTextPrimary, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        // YouTube Music Quick Picks: Horizontal swipeable carousel with 4 stacked songs per column & page snapping
        item {
            val columns = remember(quickPicks) { quickPicks.chunked(4) }
            val currentColumnIndex by remember {
                derivedStateOf {
                    val firstVisible = quickPicksState.firstVisibleItemIndex
                    val offset = quickPicksState.firstVisibleItemScrollOffset
                    if (offset > 240) minOf(columns.size - 1, firstVisible + 1) else firstVisible
                }
            }

            Column(modifier = Modifier.fillMaxWidth()) {
                LazyRow(
                    state = quickPicksState,
                    flingBehavior = snapFlingBehavior,
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    items(columns) { columnSongs ->
                        Column(
                            modifier = Modifier.fillParentMaxWidth(0.88f)
                        ) {
                            columnSongs.forEach { song ->
                                SongListItem(
                                    song = song,
                                    onClick = {
                                        val qpSlot = quickPicks.indexOfFirst { it.id == song.id }
                                        com.ytmusic.clone.data.local.TasteProfileStore.recordTap("quick_picks", song.id, qpSlot)
                                        MusicPlayerManager.setActivePlaySource("quick_picks")
                                        MusicPlayerManager.playSong(context, song, quickPicks)
                                        MusicPlayerManager.setFullPlayerExpanded(true)
                                    },
                                    horizontalPadding = 0.dp,
                                    swipeToQueue = false // carousel owns horizontal gestures
                                )
                            }
                        }
                    }
                }

                // Official YouTube Music pagination dots indicating current carousel page
                if (columns.size > 1) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp, bottom = 4.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        repeat(columns.size) { index ->
                            val isSelected = index == currentColumnIndex
                            Box(
                                modifier = Modifier
                                    .padding(horizontal = 3.dp)
                                    .size(width = if (isSelected) 16.dp else 6.dp, height = 5.dp)
                                    .clip(RoundedCornerShape(2.5.dp))
                                    .background(if (isSelected) YtPrimaryRed else YtTextSecondary.copy(alpha = 0.35f))
                            )
                        }
                    }
                }
            }
        }

        // Listen again (recently played)
        if (history.isNotEmpty() && selectedMood == null) {
            item {
                SectionHeader(
                    title = "Listen again",
                    categoryTag = "RECENT ACTIVITY",
                    onPlayAll = {
                        MusicPlayerManager.playSong(context, history.first(), history)
                        MusicPlayerManager.setFullPlayerExpanded(true)
                    }
                )
            }
            item {
                CompactSongGridRow(history, currentSongId = currentSongId) { song ->
                    MusicPlayerManager.playSong(context, song, history)
                    MusicPlayerManager.setFullPlayerExpanded(true)
                }
            }
        }

        // Lift Your Mood (5-track energy bridge using existing buildMoodLiftQueue)
        if (liftQueue.size >= 5) {
            item(key = "mood_lift_card") {
                MoodLiftCard(
                    songs = liftQueue,
                    onPlay = {
                        com.ytmusic.clone.data.local.TasteProfileStore.recordTap("mood_lift")
                        MusicPlayerManager.setActivePlaySource("mood_lift")
                        MusicPlayerManager.playSong(context, liftQueue.first(), liftQueue)
                        MusicPlayerManager.setFullPlayerExpanded(true)
                    }
                )
            }
        }

        // Liked songs
        if (liked.isNotEmpty() && selectedMood == null) {
            item {
                SectionHeader(
                    title = "Your liked songs",
                    categoryTag = "YOUR FAVORITES",
                    onPlayAll = {
                        MusicPlayerManager.playSong(context, liked.first(), liked)
                        MusicPlayerManager.setFullPlayerExpanded(true)
                    }
                )
            }
            item {
                CompactSongGridRow(liked, currentSongId = currentSongId) { song ->
                    MusicPlayerManager.playSong(context, song, liked)
                    MusicPlayerManager.setFullPlayerExpanded(true)
                }
            }
        }

        // Dynamically loaded infinite-scroll sections
        loadedSections.forEach { section ->
            val isChosenSection = section.sourceTag == "chosen_artists"
            val sectionDisplaySongs = if (isChosenSection && chosenArtistFilter != null) {
                section.songs.filter { s ->
                    com.ytmusic.clone.data.local.TasteProfileStore.matchesSongArtist(s, chosenArtistFilter!!)
                }.ifEmpty { section.songs }
            } else {
                section.songs
            }

            item(key = section.title) {
                SectionHeader(
                    title = section.title,
                    categoryTag = section.categoryTag,
                    onPlayAll = {
                        if (sectionDisplaySongs.isNotEmpty()) {
                            com.ytmusic.clone.data.local.TasteProfileStore.recordTap(section.sourceTag)
                            MusicPlayerManager.setActivePlaySource(section.sourceTag)
                            MusicPlayerManager.playSong(context, sectionDisplaySongs.first(), sectionDisplaySongs)
                            MusicPlayerManager.setFullPlayerExpanded(true)
                        }
                    }
                )
            }
            item(key = "${section.title}_row") {
                if (isChosenSection) {
                    val pickedArtists = remember(section.songs, refreshTrigger) {
                        com.ytmusic.clone.data.local.TasteProfileStore.getColdStartArtists().filter { art ->
                            section.songs.any { s -> com.ytmusic.clone.data.local.TasteProfileStore.matchesSongArtist(s, art) }
                        }
                    }
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (pickedArtists.size > 1) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(horizontal = 16.dp, vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                val pills = listOf<String?>(null) + pickedArtists
                                pills.forEach { artistName ->
                                    val selected = chosenArtistFilter == artistName
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(if (selected) YtPrimaryRed else YtChipBackground.copy(alpha = 0.82f))
                                            .border(0.75.dp, if (selected) Color.Transparent else Color.White.copy(alpha = 0.10f), RoundedCornerShape(8.dp))
                                            .clickable { chosenArtistFilter = artistName }
                                            .padding(horizontal = 12.dp, vertical = 6.dp)
                                    ) {
                                        Text(
                                            text = artistName ?: "All",
                                            color = Color.White,
                                            fontSize = 12.sp,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                        )
                                    }
                                }
                            }
                        }
                        CompactSongGridRow(sectionDisplaySongs, currentSongId = currentSongId) { song ->
                            val slot = sectionDisplaySongs.indexOfFirst { it.id == song.id }
                            com.ytmusic.clone.data.local.TasteProfileStore.recordTap(section.sourceTag, song.id, slot)
                            MusicPlayerManager.setActivePlaySource(section.sourceTag)
                            MusicPlayerManager.playSong(context, song, sectionDisplaySongs)
                            MusicPlayerManager.setFullPlayerExpanded(true)
                        }
                    }
                } else if (section.sourceTag == "more_like") {
                    SongRow(section.songs, currentSongId = currentSongId) { song ->
                        val slot = section.songs.indexOfFirst { it.id == song.id }
                        com.ytmusic.clone.data.local.TasteProfileStore.recordTap(section.sourceTag, song.id, slot)
                        MusicPlayerManager.setActivePlaySource(section.sourceTag)
                        MusicPlayerManager.playSong(context, song, section.songs)
                        MusicPlayerManager.setFullPlayerExpanded(true)
                    }
                } else {
                    CompactSongGridRow(section.songs, currentSongId = currentSongId) { song ->
                        val slot = section.songs.indexOfFirst { it.id == song.id }
                        com.ytmusic.clone.data.local.TasteProfileStore.recordTap(section.sourceTag, song.id, slot)
                        MusicPlayerManager.setActivePlaySource(section.sourceTag)
                        MusicPlayerManager.playSong(context, song, section.songs)
                        MusicPlayerManager.setFullPlayerExpanded(true)
                    }
                }
            }
        }

        // Loading spinner when fetching more sections
        if (isLoadingMore) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(
                        color = YtPrimaryRed,
                        modifier = Modifier.size(28.dp),
                        strokeWidth = 2.5.dp
                    )
                }
            }
        }
        }
    }

    if (showTuneTasteDialog) {
        val langChoices = remember {
            listOf(
                com.ytmusic.clone.data.local.ScriptLanguage.LATIN to "English / Global",
                com.ytmusic.clone.data.local.ScriptLanguage.DEVANAGARI to "Hindi / Punjabi",
                com.ytmusic.clone.data.local.ScriptLanguage.HANGUL to "K-Pop",
                com.ytmusic.clone.data.local.ScriptLanguage.KANA to "J-Pop",
                com.ytmusic.clone.data.local.ScriptLanguage.TAMIL to "Tamil",
                com.ytmusic.clone.data.local.ScriptLanguage.TELUGU to "Telugu",
                com.ytmusic.clone.data.local.ScriptLanguage.BENGALI to "Bengali",
                com.ytmusic.clone.data.local.ScriptLanguage.ARABIC to "Arabic"
            )
        }
        var selectedLangs by remember {
            mutableStateOf(com.ytmusic.clone.data.local.TasteProfileStore.getColdStartLanguages().toSet())
        }
        var selectedArtists by remember {
            mutableStateOf(com.ytmusic.clone.data.local.TasteProfileStore.getColdStartArtists().toSet())
        }
        var customArtistInput by remember { mutableStateOf("") }
        var remoteArtistSuggestions by remember { mutableStateOf<List<String>>(emptyList()) }
        val activeArtistQuery = customArtistInput.substringAfterLast(",").trim()
        LaunchedEffect(activeArtistQuery) {
            if (activeArtistQuery.length < 2) {
                remoteArtistSuggestions = emptyList()
            } else {
                kotlinx.coroutines.delay(200)
                remoteArtistSuggestions = YouTubeExtractor.getArtistSuggestions(activeArtistQuery)
            }
        }

        val suggestedArtists = remember(selectedLangs, liked, history) {
            val fromTaste = com.ytmusic.clone.data.local.TasteProfileStore.getTopArtists(8)
            val fromLibrary = (liked + history)
                .map { com.ytmusic.clone.data.local.TasteProfileStore.primaryArtist(it.artist, it.title) }
                .filter { it.isNotBlank() && !it.equals("Unknown Artist", ignoreCase = true) }
                .distinct()
                .take(8)
            val curatedByLang = buildList {
                if (selectedLangs.contains(com.ytmusic.clone.data.local.ScriptLanguage.DEVANAGARI) || selectedLangs.isEmpty()) {
                    addAll(listOf("Arijit Singh", "Diljit Dosanjh", "AP Dhillon", "Karan Aujla", "Sidhu Moose Wala", "Shreya Ghoshal", "Pritam"))
                }
                if (selectedLangs.contains(com.ytmusic.clone.data.local.ScriptLanguage.LATIN) || selectedLangs.isEmpty()) {
                    addAll(listOf("The Weeknd", "Taylor Swift", "Drake", "Imagine Dragons", "Coldplay", "Ed Sheeran", "Dua Lipa", "Billie Eilish"))
                }
                if (selectedLangs.contains(com.ytmusic.clone.data.local.ScriptLanguage.HANGUL)) {
                    addAll(listOf("BTS", "BLACKPINK", "NewJeans", "Stray Kids", "Jungkook"))
                }
                if (selectedLangs.contains(com.ytmusic.clone.data.local.ScriptLanguage.KANA)) {
                    addAll(listOf("YOASOBI", "Kenshi Yonezu", "Fujii Kaze", "Ado"))
                }
                if (selectedLangs.contains(com.ytmusic.clone.data.local.ScriptLanguage.TAMIL)) {
                    addAll(listOf("Anirudh Ravichander", "A.R. Rahman", "Yuvan Shankar Raja"))
                }
                if (selectedLangs.contains(com.ytmusic.clone.data.local.ScriptLanguage.TELUGU)) {
                    addAll(listOf("Sid Sriram", "Thaman S", "Devi Sri Prasad"))
                }
                if (selectedLangs.contains(com.ytmusic.clone.data.local.ScriptLanguage.BENGALI)) {
                    addAll(listOf("Anupam Roy", "Arijit Singh", "Fossils"))
                }
                if (selectedLangs.contains(com.ytmusic.clone.data.local.ScriptLanguage.ARABIC)) {
                    addAll(listOf("Amr Diab", "Saad Lamjarred", "Nancy Ajram"))
                }
            }
            (selectedArtists.toList() + fromTaste + fromLibrary + curatedByLang)
                .distinctBy { it.lowercase() }
                .take(24)
        }

        AlertDialog(
            onDismissRequest = {
                com.ytmusic.clone.data.local.TasteProfileStore.markTasteOnboardingCompleted()
                showTuneTasteDialog = false
            },
            containerColor = YtSurface,
            title = { Text("Tune Your Taste", color = YtTextPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("1. Languages", color = YtTextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        langChoices.forEach { (lang, label) ->
                            val on = selectedLangs.contains(lang)
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(if (on) YtPrimaryRed else YtChipBackground)
                                    .clickable {
                                        selectedLangs = if (on) selectedLangs - lang else selectedLangs + lang
                                    }
                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Text(label, color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.Medium)
                            }
                        }
                    }

                    Text("2. Tap your favorite artists (${selectedArtists.size} selected)", color = YtTextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val displayArtists = (suggestedArtists + selectedArtists.filter { s ->
                            suggestedArtists.none { it.equals(s, ignoreCase = true) }
                        }).distinctBy { it.lowercase() }
                        displayArtists.forEach { artist ->
                            val isOn = selectedArtists.any { it.equals(artist, ignoreCase = true) }
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(if (isOn) YtPrimaryRed else YtChipBackground)
                                    .clickable {
                                        selectedArtists = if (isOn) {
                                            selectedArtists.filterNot { it.equals(artist, ignoreCase = true) }.toSet()
                                        } else {
                                            selectedArtists + artist
                                        }
                                    }
                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = if (isOn) "✓ $artist" else artist,
                                    color = Color.White,
                                    fontSize = 11.5.sp,
                                    fontWeight = if (isOn) FontWeight.Bold else FontWeight.Medium
                                )
                            }
                        }
                    }

                    val commitTypedArtist: (String) -> Unit = { artistToAdd ->
                        val clean = artistToAdd.trim()
                        if (clean.isNotEmpty() && selectedArtists.none { it.equals(clean, ignoreCase = true) }) {
                            selectedArtists = selectedArtists + clean
                        }
                        val prefix = if (customArtistInput.contains(",")) {
                            customArtistInput.substringBeforeLast(",").trim()
                        } else {
                            ""
                        }
                        customArtistInput = if (prefix.isNotEmpty()) "$prefix, " else ""
                    }

                    val typedArtistSuggestions = remember(activeArtistQuery, remoteArtistSuggestions, selectedArtists, suggestedArtists) {
                        if (activeArtistQuery.isEmpty()) {
                            emptyList()
                        } else {
                            val localPool = (
                                suggestedArtists +
                                    com.ytmusic.clone.data.local.TasteProfileStore.getTopArtists(25) +
                                    (liked + history).map { com.ytmusic.clone.data.local.TasteProfileStore.primaryArtist(it.artist, it.title) } +
                                    listOf(
                                        "Arijit Singh", "Diljit Dosanjh", "AP Dhillon", "Karan Aujla", "Sidhu Moose Wala",
                                        "Shreya Ghoshal", "Pritam", "Atif Aslam", "Neha Kakkar", "Badshah", "Honey Singh",
                                        "Guru Randhawa", "B Praak", "Jubin Nautiyal", "KK", "Sonu Nigam", "A.R. Rahman",
                                        "Anirudh Ravichander", "Sid Sriram", "Shubh", "Talwiinder", "Anuv Jain",
                                        "The Weeknd", "Taylor Swift", "Drake", "Imagine Dragons", "Coldplay", "Ed Sheeran",
                                        "Dua Lipa", "Billie Eilish", "Post Malone", "Justin Bieber", "Ariana Grande",
                                        "Bruno Mars", "Eminem", "Kendrick Lamar", "SZA", "Travis Scott", "Olivia Rodrigo",
                                        "BTS", "BLACKPINK", "NewJeans", "Stray Kids", "Jungkook", "YOASOBI", "Fujii Kaze"
                                    )
                                ).filter { it.isNotBlank() && !it.equals("Unknown Artist", ignoreCase = true) }
                                .distinctBy { it.lowercase() }

                            val localMatches = localPool
                                .filter { it.contains(activeArtistQuery, ignoreCase = true) }
                                .sortedByDescending { it.startsWith(activeArtistQuery, ignoreCase = true) }

                            (localMatches + remoteArtistSuggestions)
                                .distinctBy { it.lowercase() }
                                .filterNot { cand -> selectedArtists.any { it.equals(cand, ignoreCase = true) } }
                                .take(6)
                        }
                    }

                    OutlinedTextField(
                        value = customArtistInput,
                        onValueChange = { customArtistInput = it },
                        label = { Text("Add another artist (optional)", fontSize = 11.sp) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = {
                            if (activeArtistQuery.isNotEmpty()) {
                                commitTypedArtist(activeArtistQuery)
                            }
                        }),
                        trailingIcon = {
                            if (activeArtistQuery.isNotEmpty()) {
                                IconButton(onClick = { commitTypedArtist(activeArtistQuery) }) {
                                    Icon(Icons.Default.Add, contentDescription = "Add artist", tint = YtPrimaryRed)
                                }
                            }
                        },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = YtTextPrimary,
                            unfocusedTextColor = YtTextPrimary,
                            focusedBorderColor = YtPrimaryRed,
                            unfocusedBorderColor = YtTextSecondary
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )

                    if (typedArtistSuggestions.isNotEmpty()) {
                        @OptIn(ExperimentalLayoutApi::class)
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            typedArtistSuggestions.forEach { suggestion ->
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(YtChipBackground)
                                        .border(1.dp, YtTextSecondary.copy(alpha = 0.3f), RoundedCornerShape(14.dp))
                                        .clickable { commitTypedArtist(suggestion) }
                                        .padding(horizontal = 10.dp, vertical = 5.dp)
                                ) {
                                    Text(
                                        text = "+ $suggestion",
                                        color = YtTextPrimary,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val extras = customArtistInput.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    val finalArtists = (selectedArtists.toList() + extras).distinctBy { it.lowercase() }
                    com.ytmusic.clone.data.local.TasteProfileStore.setColdStartPriors(selectedLangs.toList(), finalArtists)
                    com.ytmusic.clone.data.network.RecommendationEngine.clearCache()
                    showTuneTasteDialog = false
                    refreshTrigger++
                }) {
                    Text("Apply & Optimize", color = YtPrimaryRed, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    com.ytmusic.clone.data.local.TasteProfileStore.markTasteOnboardingCompleted()
                    showTuneTasteDialog = false
                }) {
                    Text("Skip", color = YtTextSecondary)
                }
            }
        )
    }
}

@Composable
private fun SectionHeader(
    title: String,
    categoryTag: String? = null,
    onPlayAll: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            if (categoryTag != null) {
                Text(
                    text = categoryTag.uppercase(),
                    fontSize = 11.sp,
                    color = YtTextSecondary,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.5.sp
                )
            }
            Text(
                text = title,
                fontSize = 22.sp,
                color = YtTextPrimary,
                fontWeight = FontWeight.Bold
            )
        }
        if (onPlayAll != null) {
            Button(
                onClick = onPlayAll,
                shape = RoundedCornerShape(20.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                modifier = Modifier.height(32.dp),
                colors = ButtonDefaults.buttonColors(containerColor = YtChipBackground)
            ) {
                Icon(
                    imageVector = Icons.Default.PlayArrow,
                    contentDescription = null,
                    tint = YtTextPrimary,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(text = "Play all", fontSize = 12.sp, color = YtTextPrimary, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SongRow(songs: List<Song>, currentSongId: String? = null, onPlay: (Song) -> Unit) {
    val homeThumbReqCtx = androidx.compose.ui.platform.LocalContext.current
    LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        items(songs) { song ->
            val isCurrent = currentSongId != null && currentSongId == song.id
            var showMenu by remember(song.id) { mutableStateOf(false) }
            Box(modifier = Modifier.width(140.dp)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .combinedClickable(
                            onClick = { onPlay(song) },
                            onLongClick = { showMenu = true }
                        )
                ) {
                    val homeThumbReq = androidx.compose.runtime.remember(song.thumbnailUrl) {
                        coil.request.ImageRequest.Builder(homeThumbReqCtx)
                            .data(song.thumbnailUrl)
                            .size(420, 420)
                            .allowRgb565(true)
                            .build()
                    }
                    AsyncImage(
                        model = homeThumbReq,
                        contentDescription = song.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(140.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .border(
                                width = if (isCurrent) 1.dp else 0.75.dp,
                                color = if (isCurrent) YtPrimaryRed else Color.White.copy(alpha = 0.08f),
                                shape = RoundedCornerShape(8.dp)
                            )
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = song.title,
                        color = if (isCurrent) YtPrimaryRed else YtTextPrimary,
                        fontSize = 14.sp,
                        fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = song.artist,
                        color = YtTextSecondary,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                SongQuickMenu(
                    expanded = showMenu,
                    onDismiss = { showMenu = false },
                    song = song,
                    context = homeThumbReqCtx
                )
            }
        }
    }
}

@Composable
private fun JumpBackInGrid(songs: List<Song>, currentSongId: String? = null, onPlay: (Song) -> Unit) {
    val rows = remember(songs) { songs.chunked(2) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "Jump back in",
            fontSize = 16.sp,
            color = YtTextPrimary,
            fontWeight = FontWeight.Bold
        )
        rows.forEach { rowSongs ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                rowSongs.forEach { song ->
                    val isCurrent = currentSongId != null && currentSongId == song.id
                    val ctx = androidx.compose.ui.platform.LocalContext.current
                    val thumbReq = remember(song.thumbnailUrl) {
                        coil.request.ImageRequest.Builder(ctx)
                            .data(song.thumbnailUrl)
                            .size(160, 160)
                            .allowRgb565(true)
                            .build()
                    }
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .height(52.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(YtChipBackground)
                            .border(
                                width = if (isCurrent) 1.dp else 0.75.dp,
                                color = if (isCurrent) YtPrimaryRed else Color.White.copy(alpha = 0.07f),
                                shape = RoundedCornerShape(8.dp)
                            )
                            .clickable { onPlay(song) }
                            .padding(end = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AsyncImage(
                            model = thumbReq,
                            contentDescription = song.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(52.dp)
                                .clip(RoundedCornerShape(topStart = 8.dp, bottomStart = 8.dp))
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = song.title,
                            color = if (isCurrent) YtPrimaryRed else YtTextPrimary,
                            fontSize = 12.sp,
                            fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            lineHeight = 15.sp
                        )
                    }
                }
                if (rowSongs.size == 1) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun MoodLiftCard(songs: List<Song>, onPlay: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val gradient = androidx.compose.ui.graphics.Brush.horizontalGradient(
        colors = listOf(Color(0xFF3A1412), Color(0xFF181414))
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 22.dp, bottom = 2.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(gradient)
            .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(14.dp))
            .clickable { onPlay() }
            .padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "5-TRACK ENERGY BRIDGE",
                fontSize = 10.sp,
                color = YtPrimaryRed,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.6.sp
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "Lift Your Mood",
                fontSize = 18.sp,
                color = YtTextPrimary,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "Smooth climb from calm to upbeat",
                fontSize = 11.sp,
                color = YtTextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                songs.take(5).forEach { song ->
                    val req = remember(song.thumbnailUrl) {
                        coil.request.ImageRequest.Builder(ctx)
                            .data(song.thumbnailUrl)
                            .size(120, 120)
                            .allowRgb565(true)
                            .build()
                    }
                    AsyncImage(
                        model = req,
                        contentDescription = song.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(32.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .border(0.75.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(6.dp))
                    )
                }
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(CircleShape)
                .background(YtPrimaryRed),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.PlayArrow,
                contentDescription = "Play Mood Lift",
                tint = Color.White,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CompactSongGridRow(songs: List<Song>, currentSongId: String? = null, onPlay: (Song) -> Unit) {
    val columns = remember(songs) { songs.chunked(2) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(columns) { colSongs ->
            Column(
                modifier = Modifier.width(112.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                colSongs.forEach { song ->
                    val isCurrent = currentSongId != null && currentSongId == song.id
                    var showMenu by remember(song.id) { mutableStateOf(false) }
                    val req = remember(song.thumbnailUrl) {
                        coil.request.ImageRequest.Builder(ctx)
                            .data(song.thumbnailUrl)
                            .size(336, 336)
                            .allowRgb565(true)
                            .build()
                    }
                    Box(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .combinedClickable(
                                    onClick = { onPlay(song) },
                                    onLongClick = { showMenu = true }
                                )
                        ) {
                            AsyncImage(
                                model = req,
                                contentDescription = song.title,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(112.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .border(
                                        width = if (isCurrent) 1.dp else 0.75.dp,
                                        color = if (isCurrent) YtPrimaryRed else Color.White.copy(alpha = 0.08f),
                                        shape = RoundedCornerShape(8.dp)
                                    )
                            )
                            Spacer(modifier = Modifier.height(5.dp))
                            Text(
                                text = song.title,
                                color = if (isCurrent) YtPrimaryRed else YtTextPrimary,
                                fontSize = 12.sp,
                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = song.artist,
                                color = YtTextSecondary,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        SongQuickMenu(
                            expanded = showMenu,
                            onDismiss = { showMenu = false },
                            song = song,
                            context = ctx
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SongQuickMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    song: Song,
    context: android.content.Context
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = Modifier.background(YtChipBackground)
    ) {
        DropdownMenuItem(
            text = { Text("Play next", color = YtTextPrimary) },
            onClick = {
                onDismiss()
                MusicPlayerManager.playNextInQueue(song)
                Toast.makeText(context, "Playing next", Toast.LENGTH_SHORT).show()
            }
        )
        DropdownMenuItem(
            text = { Text("Add to queue", color = YtTextPrimary) },
            onClick = {
                onDismiss()
                val added = MusicPlayerManager.addToQueue(song)
                Toast.makeText(context, if (added) "Added to queue" else "Already in queue", Toast.LENGTH_SHORT).show()
            }
        )
        DropdownMenuItem(
            text = { Text("Not interested", color = YtPrimaryRed) },
            onClick = {
                onDismiss()
                com.ytmusic.clone.data.local.TasteProfileStore.recordNotInterested(song)
                Toast.makeText(context, "Hidden from recommendations", Toast.LENGTH_SHORT).show()
            }
        )
    }
}
