package com.ytmusic.clone.data.local

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.util.Log
import com.google.gson.Gson
import com.ytmusic.clone.data.model.Song
import java.io.File
import java.util.Calendar
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

enum class ScriptLanguage {
    LATIN,
    DEVANAGARI,
    ARABIC,
    HANGUL,
    KANA,
    CJK,
    CYRILLIC,
    TAMIL,
    TELUGU,
    BENGALI,
    OTHER
}

enum class DurationBucket {
    SHORT,      // < 90s
    STANDARD,   // 90s..360s
    EXTENDED,   // 360s..900s
    LONG        // > 900s
}

data class SongFeatures(
    val primaryArtist: String,
    val normalizedArtist: String,
    val language: ScriptLanguage,
    val durationBucket: DurationBucket,
    val isOfficialOrTopic: Boolean
)

data class TrackSignal(
    val id: String,
    val title: String,
    val artist: String,
    val playCount: Int = 0,
    val completeCount: Int = 0,
    val skipCount: Int = 0,
    val lastPlayedMs: Long = 0L,
    val notInterested: Boolean = false,
    // Nullable for Gson compatibility when loading Schema v2 JSON files
    val recentPlaysMs: List<Long>? = null
)

data class ArtistSignal(
    val name: String,
    val likeScore: Double = 0.0,
    val listenScore: Double = 0.0,
    val skipScore: Double = 0.0,
    val playCount: Int = 0,
    val completeCount: Int = 0,
    val skipCount: Int = 0,
    val lastLikeMs: Long = 0L,
    val lastListenMs: Long = 0L,
    val lastSkipMs: Long = 0L,
    val timeBuckets: Map<String, Int> = emptyMap(),
    // Nullable for Gson compatibility with Schema v2/v3 JSON files
    val routeBuckets: Map<String, Int>? = null,
    val dayTypeBuckets: Map<String, Int>? = null,
    // Legacy v1 compatibility field
    val rawScore: Double = 0.0,
    val lastInteractedMs: Long = 0L
)

data class LanguageSignal(
    val language: ScriptLanguage,
    val score: Double = 0.0,
    val playCount: Int = 0,
    val lastInteractedMs: Long = 0L
)

data class SourceMetrics(
    val source: String,
    val impressions: Int = 0,
    val taps: Int = 0,
    val completes: Int = 0,
    val skips: Int = 0
) {
    val hitRate: Double get() = if (impressions <= 0) 0.0 else taps.toDouble() / impressions.toDouble()
    val completionRate: Double get() = if (taps <= 0) 0.0 else completes.toDouble() / taps.toDouble()
}

private data class TasteProfileSnapshot(
    val schemaVersion: Int = 2,
    val tracks: Map<String, TrackSignal> = emptyMap(),
    val artists: Map<String, ArtistSignal> = emptyMap(),
    val languages: Map<String, LanguageSignal> = emptyMap(),
    val durationPrefs: Map<String, Double> = emptyMap(),
    val coldStartLanguages: List<String> = emptyList(),
    val coldStartArtists: List<String> = emptyList(),
    val hasCompletedOnboarding: Boolean = false,
    val transitions: Map<String, Map<String, Int>> = emptyMap(),
    val updatedAtMs: Long = 0L
)

data class SlotBucket(
    val impressions: Int = 0,
    val taps: Int = 0
)

data class SongImpression(
    val impressions: Int = 0,
    val ignoredStreak: Int = 0,
    val firstSeenMs: Long = 0L,
    val lastSessionMs: Long = 0L
)

private data class MetricsSnapshot(
    val sources: Map<String, SourceMetrics>? = emptyMap(),
    val updatedAtMs: Long = 0L,
    val rankerVersion: Int? = null,
    val slotStats: Map<String, SlotBucket>? = null,
    val songImpressions: Map<String, SongImpression>? = null
)

/**
 * Local-first behavioral taste graph (Schema v2).
 * - Proper word/delimiter-boundary artist tokenization.
 * - Per-signal exponential decay-then-add (likes 21d, listens 14d, skips 5d).
 * - Automatic Unicode-script language inference, duration bucket & time-of-day modeling.
 * - Reward-aware UCB bandit stats & on-device source metrics.
 */
object TasteProfileStore {
    private const val TAG = "TasteProfileStore"
    private const val FILE_NAME = "taste_profile.json"
    private const val METRICS_FILE_NAME = "rec_metrics.json"
    private const val LIKE_HALF_LIFE_MS = 21.0 * 24.0 * 60.0 * 60.0 * 1000.0
    private const val LISTEN_HALF_LIFE_MS = 14.0 * 24.0 * 60.0 * 60.0 * 1000.0
    private const val SKIP_HALF_LIFE_MS = 5.0 * 24.0 * 60.0 * 60.0 * 1000.0
    private const val MAX_TRACKS = 400
    private const val MAX_ARTISTS = 200

    private val ARTIST_SPLIT_REGEX = Regex(
        """(?:\s*,\s*|\s+&\s+|\s+[x×]\s+|\s+•\s+|\s+(?:feat\.?|ft\.?|with|vs\.?)\s+|\s*/\s*)""",
        RegexOption.IGNORE_CASE
    )

    private val LABEL_CHANNELS = setOf(
        "t-series", "t-series bollywood classics", "t-series bhakti sagar", "t-series apna punjab",
        "sony music india", "sony music", "sony music south", "zee music company", "yash raj films", "yrf",
        "saregama", "saregama music", "tips official", "tips films", "speed records", "aditya music",
        "lahari music", "vevo", "warner music", "universal music", "atlantic records", "republic records",
        "ultra music", "times music", "ishtar music", "white hill music", "desi melodies", "junglee music",
        "eros now", "shemaroo", "shemaroo filmy gaane", "yrf music"
    )

    private val gson = Gson()
    private val lock = Any()
    private var fileRef: File? = null
    private var metricsFileRef: File? = null

    private var tracks = LinkedHashMap<String, TrackSignal>()
    private var artists = LinkedHashMap<String, ArtistSignal>()
    private var languages = LinkedHashMap<String, LanguageSignal>()
    private var durationPrefs = LinkedHashMap<String, Double>()
    private var coldStartLanguages = mutableListOf<String>()
    private var coldStartArtists = mutableListOf<String>()
    private var hasCompletedOnboarding = false
    private var transitions = LinkedHashMap<String, MutableMap<String, Int>>()
    private const val SESSION_TRANSITION_GAP_MS = 30L * 60L * 1000L
    private var lastCompletedArtistKey: String? = null
    private var lastCompletedAtMs: Long = 0L
    private const val MAX_IMPRESSIONS = 300
    private const val IGNORE_RESET_MS = 48L * 60L * 60L * 1000L
    private const val FRESHNESS_WINDOW_MS = 7.0 * 24.0 * 60.0 * 60.0 * 1000.0
    private const val CURRENT_RANKER_VERSION = 3
    private var sourceMetrics = LinkedHashMap<String, SourceMetrics>()
    private var slotStats = LinkedHashMap<String, SlotBucket>()
    private var songImpressions = LinkedHashMap<String, SongImpression>()

    private data class SessionEvent(val song: Song, val isPositive: Boolean, val timestampMs: Long)
    private val sessionEvents = ArrayDeque<SessionEvent>()
    private val searchIntents = ArrayDeque<String>()

    // Phase 1 session-flow & vibe-pivot state (all guarded by lock except @Volatile pivotEpoch)
    private var sessionTrackIndex: Int = 0
    private var prevTrackCompleted: Boolean = true
    private var consecutiveSkipStreak: Int = 0
    private var lastSessionEventMs: Long = 0L
    private val lastSkippedArtistKeys = ArrayDeque<String>()
    private val sessionCooldownArtists = LinkedHashMap<String, Long>()

    // Phase 4 context & energy state (no Context reference retained)
    @Volatile
    var currentAudioRoute: String = "SPEAKER"
        private set
    private var lastCompletedEnergy: Double = 0.5

    private val HIGH_ENERGY_REGEX = Regex(
        """\b(?:party|dance|workout|gym|hype|banger|remix|dj|club|bhangra|edm|trap|rock|metal|rap|festival|anthem|upbeat|fast|energy|pumping)\b""",
        RegexOption.IGNORE_CASE
    )
    private val LOW_ENERGY_REGEX = Regex(
        """\b(?:sad|dard|heartbreak|alone|broken|crying|lofi|lo-fi|chill|sleep|calm|relax|ambient|acoustic|unplugged|slow|soft|peaceful|bhajan|aarti|ghazal|qawwali|meditation|piano|instrumental|rain)\b""",
        RegexOption.IGNORE_CASE
    )

    @Volatile
    var pivotEpoch: Int = 0
        private set

    @Volatile
    var tasteVersion: Int = 1
        private set

    fun init(context: Context) {
        synchronized(lock) {
            if (fileRef != null) return
            val dir = context.applicationContext.filesDir
            val f = File(dir, FILE_NAME)
            val mf = File(dir, METRICS_FILE_NAME)
            fileRef = f
            metricsFileRef = mf
            loadFromDisk(f)
            loadMetricsFromDisk(mf)
        }
    }

    fun clearAll() {
        synchronized(lock) {
            tracks.clear()
            artists.clear()
            languages.clear()
            durationPrefs.clear()
            coldStartLanguages.clear()
            coldStartArtists.clear()
            hasCompletedOnboarding = false
            transitions.clear()
            lastCompletedArtistKey = null
            lastCompletedAtMs = 0L
            sourceMetrics.clear()
            slotStats.clear()
            songImpressions.clear()
            sessionEvents.clear()
            searchIntents.clear()
            sessionTrackIndex = 0
            prevTrackCompleted = true
            consecutiveSkipStreak = 0
            lastSessionEventMs = 0L
            lastSkippedArtistKeys.clear()
            sessionCooldownArtists.clear()
            lastCompletedEnergy = 0.5
            pivotEpoch = 0
            tasteVersion++
            runCatching { fileRef?.delete() }
            runCatching { metricsFileRef?.delete() }
        }
    }

    fun resetForTest() {
        synchronized(lock) {
            fileRef = null
            metricsFileRef = null
            tracks.clear()
            artists.clear()
            languages.clear()
            durationPrefs.clear()
            coldStartLanguages.clear()
            coldStartArtists.clear()
            hasCompletedOnboarding = false
            transitions.clear()
            lastCompletedArtistKey = null
            lastCompletedAtMs = 0L
            sourceMetrics.clear()
            slotStats.clear()
            songImpressions.clear()
            sessionEvents.clear()
            searchIntents.clear()
            sessionTrackIndex = 0
            prevTrackCompleted = true
            consecutiveSkipStreak = 0
            lastSessionEventMs = 0L
            lastSkippedArtistKeys.clear()
            sessionCooldownArtists.clear()
            lastCompletedEnergy = 0.5
            pivotEpoch = 0
            tasteVersion = 1
        }
    }

    fun setColdStartPriors(langs: List<ScriptLanguage>, artistsList: List<String>) {
        synchronized(lock) {
            coldStartLanguages.clear()
            coldStartLanguages.addAll(langs.map { it.name }.distinct().take(4))
            coldStartArtists.clear()
            hasCompletedOnboarding = false
            coldStartArtists.addAll(artistsList.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(8))
            hasCompletedOnboarding = true
            tasteVersion++
            trimAndSaveLocked(System.currentTimeMillis())
        }
    }

    fun hasCompletedTasteOnboarding(): Boolean = synchronized(lock) {
        hasCompletedOnboarding || artists.isNotEmpty() || coldStartArtists.isNotEmpty() || coldStartLanguages.isNotEmpty()
    }

    fun markTasteOnboardingCompleted() {
        synchronized(lock) {
            if (!hasCompletedOnboarding) {
                hasCompletedOnboarding = true
                trimAndSaveLocked(System.currentTimeMillis())
            }
        }
    }

    fun getColdStartArtists(): List<String> = synchronized(lock) { coldStartArtists.toList() }

    fun getColdStartLanguages(): List<ScriptLanguage> = synchronized(lock) {
        coldStartLanguages.mapNotNull { runCatching { ScriptLanguage.valueOf(it) }.getOrNull() }
    }

    fun getCurrentTimeBucket(hourOfDay: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)): String =
        when (hourOfDay) {
            in 5..11 -> "MORNING"
            in 12..16 -> "AFTERNOON"
            in 17..21 -> "EVENING"
            else -> "LATE_NIGHT"
        }

    private fun isLabelChannel(name: String): Boolean {
        val lower = name.lowercase().replace(Regex("""\s+"""), " ").trim()
        if (lower.isEmpty()) return false
        if (lower in LABEL_CHANNELS) return true
        return lower.endsWith(" vevo") || lower.endsWith("music company") || lower.endsWith("records")
    }

    fun primaryArtist(artist: String, fallbackTitle: String = ""): String {
        val cleaned = artist.replace(Regex("""\s*-\s*Topic$""", RegexOption.IGNORE_CASE), "").trim()
        val first = cleaned.split(ARTIST_SPLIT_REGEX).firstOrNull()?.trim().orEmpty()
        if (!isLabelChannel(first)) return first
        // Channel is a record label: try extracting "Artist - Title" or "Title | Artist"
        if (fallbackTitle.isNotBlank()) {
            val dashParts = fallbackTitle.split(Regex("""\s+[–—-]\s+"""))
            if (dashParts.size >= 2) {
                val cand = dashParts[0].split(ARTIST_SPLIT_REGEX).firstOrNull()?.trim().orEmpty()
                if (cand.length in 2..40 && !isLabelChannel(cand)) return cand
            }
            val pipeParts = fallbackTitle.split("|").map { it.trim() }.filter { it.isNotEmpty() }
            if (pipeParts.size >= 2) {
                val last = pipeParts.last().split(ARTIST_SPLIT_REGEX).firstOrNull()?.trim().orEmpty()
                if (last.length in 2..40 && !isLabelChannel(last)) return last
            }
        }
        return ""
    }

    fun normalizeArtistKey(artist: String, fallbackTitle: String = ""): String =
        primaryArtist(artist, fallbackTitle).lowercase().replace(Regex("""\s+"""), " ").trim()

    fun detectScriptLanguage(text: String): ScriptLanguage {
        val counts = HashMap<ScriptLanguage, Int>()
        for (ch in text) {
            if (!ch.isLetter()) continue
            val block = Character.UnicodeBlock.of(ch)
            val lang = when (block) {
                Character.UnicodeBlock.DEVANAGARI, Character.UnicodeBlock.DEVANAGARI_EXTENDED -> ScriptLanguage.DEVANAGARI
                Character.UnicodeBlock.ARABIC, Character.UnicodeBlock.ARABIC_SUPPLEMENT -> ScriptLanguage.ARABIC
                Character.UnicodeBlock.HANGUL_SYLLABLES, Character.UnicodeBlock.HANGUL_JAMO -> ScriptLanguage.HANGUL
                Character.UnicodeBlock.HIRAGANA, Character.UnicodeBlock.KATAKANA -> ScriptLanguage.KANA
                Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS -> ScriptLanguage.CJK
                Character.UnicodeBlock.CYRILLIC -> ScriptLanguage.CYRILLIC
                Character.UnicodeBlock.TAMIL -> ScriptLanguage.TAMIL
                Character.UnicodeBlock.TELUGU -> ScriptLanguage.TELUGU
                Character.UnicodeBlock.BENGALI -> ScriptLanguage.BENGALI
                Character.UnicodeBlock.BASIC_LATIN, Character.UnicodeBlock.LATIN_1_SUPPLEMENT,
                Character.UnicodeBlock.LATIN_EXTENDED_A, Character.UnicodeBlock.LATIN_EXTENDED_B -> ScriptLanguage.LATIN
                else -> ScriptLanguage.OTHER
            }
            counts[lang] = (counts[lang] ?: 0) + 1
        }
        if (counts.isEmpty()) return ScriptLanguage.LATIN
        // Prefer non-Latin script if >= 25% of letters are in that script (handles "Title (Hindi)" or mixed artist names)
        val total = counts.values.sum().coerceAtLeast(1)
        val nonLatin = counts.filterKeys { it != ScriptLanguage.LATIN && it != ScriptLanguage.OTHER }
            .maxByOrNull { it.value }
        if (nonLatin != null && nonLatin.value * 4 >= total) return nonLatin.key
        return counts.maxByOrNull { it.value }?.key ?: ScriptLanguage.LATIN
    }

    fun durationBucket(durationSeconds: Long): DurationBucket = when {
        durationSeconds in 1L..89L -> DurationBucket.SHORT
        durationSeconds in 90L..360L -> DurationBucket.STANDARD
        durationSeconds in 361L..900L -> DurationBucket.EXTENDED
        durationSeconds > 900L -> DurationBucket.LONG
        else -> DurationBucket.STANDARD
    }

    fun extractFeatures(song: Song): SongFeatures {
        val primary = primaryArtist(song.artist, song.title)
        val norm = normalizeArtistKey(song.artist, song.title)
        val lang = detectScriptLanguage("${song.title} ${song.artist}")
        val bucket = durationBucket(song.durationSeconds)
        val lower = song.title.lowercase()
        val official = song.artist.endsWith(" - Topic", ignoreCase = true) ||
            lower.contains("official audio") ||
            lower.contains("official music video")
        return SongFeatures(primary, norm, lang, bucket, official)
    }

    private fun touchSessionLocked(nowMs: Long) {
        val gap = (nowMs - lastSessionEventMs).coerceAtLeast(0L)
        if (lastSessionEventMs <= 0L || gap > SESSION_TRANSITION_GAP_MS) {
            sessionTrackIndex = 0
            prevTrackCompleted = true
            consecutiveSkipStreak = 0
            lastSkippedArtistKeys.clear()
            sessionCooldownArtists.clear()
            lastCompletedEnergy = 0.5
        } else {
            val expired = sessionCooldownArtists.entries
                .filter { (nowMs - it.value).coerceAtLeast(0L) > SESSION_TRANSITION_GAP_MS }
                .map { it.key }
            expired.forEach { sessionCooldownArtists.remove(it) }
        }
        lastSessionEventMs = nowMs
    }

    fun updateAudioRoute(context: Context) {
        currentAudioRoute = runCatching {
            val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val outputs = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()
            val hasHeadphones = outputs.any { dev ->
                when (dev.type) {
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_USB_HEADSET -> true
                    else -> false
                }
            }
            if (hasHeadphones) "HEADPHONES" else "SPEAKER"
        }.getOrDefault("SPEAKER")
    }

    fun getCurrentDayType(dayOfWeek: Int = Calendar.getInstance().get(Calendar.DAY_OF_WEEK)): String =
        if (dayOfWeek == Calendar.SATURDAY || dayOfWeek == Calendar.SUNDAY) "WEEKEND" else "WEEKDAY"

    fun estimateEnergyHint(song: Song): Double {
        val text = song.title
        val hasHigh = HIGH_ENERGY_REGEX.containsMatchIn(text)
        val hasLow = LOW_ENERGY_REGEX.containsMatchIn(text)
        return when {
            hasHigh && !hasLow -> 0.80
            hasLow && !hasHigh -> 0.25
            hasHigh && hasLow -> 0.55
            else -> 0.50
        }
    }

    fun getLastCompletedEnergy(): Double = synchronized(lock) { lastCompletedEnergy }

    fun getContextBonus(artist: String, nowMs: Long = System.currentTimeMillis()): Double {
        val key = normalizeArtistKey(artist)
        if (key.isEmpty()) return 0.0
        val timeBucket = getCurrentTimeBucket()
        val route = currentAudioRoute
        val dayType = getCurrentDayType()
        synchronized(lock) {
            val sig = artists[key] ?: return 0.0
            val decay = if (sig.lastListenMs > 0L) decayValue(1.0, sig.lastListenMs, nowMs, LISTEN_HALF_LIFE_MS) else 0.0
            if (decay <= 0.01) return 0.0
            val timeHits = sig.timeBuckets[timeBucket] ?: 0
            val routeHits = sig.routeBuckets.orEmpty()[route] ?: 0
            val dayHits = sig.dayTypeBuckets.orEmpty()[dayType] ?: 0
            val timeBonus = (timeHits * 0.015).coerceAtMost(0.06)
            val routeBonus = (routeHits * 0.012).coerceAtMost(0.05)
            val dayBonus = (dayHits * 0.010).coerceAtMost(0.04)
            return ((timeBonus + routeBonus + dayBonus) * decay).coerceIn(0.0, 0.15)
        }
    }

    fun isPrevTrackCompleted(): Boolean = synchronized(lock) { prevTrackCompleted }

    fun getSessionTrackIndex(): Int = synchronized(lock) { sessionTrackIndex }

    fun isArtistInSessionCooldown(artistKey: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val k = artistKey.lowercase().trim()
        if (k.isEmpty()) return false
        synchronized(lock) {
            val ts = sessionCooldownArtists[k] ?: return false
            val elapsed = (nowMs - ts).coerceAtLeast(0L)
            if (elapsed > SESSION_TRANSITION_GAP_MS) {
                sessionCooldownArtists.remove(k)
                return false
            }
            return true
        }
    }

    fun getFatigueMultiplier(
        songId: String,
        durationSeconds: Long = 0L,
        nowMs: Long = System.currentTimeMillis(),
        softenBurnout: Boolean = false
    ): Double {
        val dayMs = 24.0 * 60.0 * 60.0 * 1000.0
        synchronized(lock) {
            val sig = tracks[songId] ?: return 1.0
            val plays = sig.recentPlaysMs.orEmpty()
                .filter { it > 0L }
                .map { (nowMs - it).coerceAtLeast(0L) / dayMs }
            if (plays.isEmpty()) return 1.0

            val daysSinceLast = plays.minOrNull() ?: 999.0
            // 21-day nostalgia bounce (second wind) for genuinely loved tracks
            if (daysSinceLast >= 21.0 && sig.completeCount >= 2) return 1.10

            val recent24h = plays.count { it <= 1.0 }
            val recent7d = plays.count { it <= 7.0 }
            val bucket = durationBucket(durationSeconds)
            val lengthAdj = when (bucket) {
                DurationBucket.SHORT -> -0.05
                DurationBucket.EXTENDED, DurationBucket.LONG -> 0.10
                else -> 0.0
            }
            var mult = when {
                recent24h >= 3 -> 0.45 + lengthAdj
                recent24h == 2 -> 0.70 + lengthAdj
                recent24h == 1 -> 0.88 + (lengthAdj * 0.5)
                recent7d >= 5 -> 0.88
                recent7d >= 3 -> 0.95
                else -> 1.0
            }
            if (softenBurnout && mult < 1.0) {
                mult = 1.0 - (1.0 - mult) * 0.5
                return mult.coerceIn(0.70, 1.10)
            }
            return mult.coerceIn(0.40, 1.10)
        }
    }

    fun recordPlayStart(song: Song, nowMs: Long = System.currentTimeMillis()) {
        if (song.id.isBlank()) return
        val bucket = getCurrentTimeBucket()
        val feat = extractFeatures(song)
        synchronized(lock) {
            val prevT = tracks[song.id]
            tracks[song.id] = TrackSignal(
                id = song.id,
                title = song.title,
                artist = song.artist,
                playCount = (prevT?.playCount ?: 0) + 1,
                completeCount = prevT?.completeCount ?: 0,
                skipCount = prevT?.skipCount ?: 0,
                lastPlayedMs = nowMs,
                notInterested = prevT?.notInterested ?: false,
                recentPlaysMs = prevT?.recentPlaysMs
            )
            // Passive start has tiny weight (+0.15) so an immediate skip (-2.2) nets strongly negative
            if (feat.primaryArtist.isNotBlank()) {
                updateArtistLocked(feat.primaryArtist, likeDelta = 0.0, listenDelta = 0.15, skipDelta = 0.0, isComplete = false, isSkip = false, bucket = bucket, now = nowMs)
            }
            updateLanguageLocked(feat.language, delta = 0.15, isPlay = true, now = nowMs)
            tasteVersion++
            trimAndSaveLocked(nowMs)
        }
    }

    fun recordPlaybackOutcome(song: Song, positionMs: Long, durationMs: Long, nowMs: Long = System.currentTimeMillis(), sleepTimerActive: Boolean = false) {
        if (song.id.isBlank() || durationMs <= 10_000L) return
        val ratio = positionMs.toDouble() / durationMs.toDouble()
        val bucket = getCurrentTimeBucket()
        val feat = extractFeatures(song)
        synchronized(lock) {
            if (positionMs in 0L..4_999L && ratio < 0.75) {
                // Accidental tap (< 5s): ignore so fat-finger skips don't poison taste, streak, or nostalgia bounce
                return
            }
            touchSessionLocked(nowMs)
            val prevT = tracks[song.id] ?: TrackSignal(song.id, song.title, song.artist)
            val existingRecent = prevT.recentPlaysMs.orEmpty()
            val lastMeaningfulMs = existingRecent.lastOrNull() ?: 0L
            val isReplay = !sleepTimerActive && prevT.completeCount >= 1 && lastMeaningfulMs > 0L && (nowMs - lastMeaningfulMs) in 0L..SESSION_TRANSITION_GAP_MS && ratio >= 0.75
            val sleepMult = if (sleepTimerActive) 0.5 else 1.0
            val earlySessionSkipMult = if (sessionTrackIndex < 2) 0.5 else 1.0
            val updatedRecent = if (!sleepTimerActive) (existingRecent + nowMs).takeLast(5) else existingRecent
            val artistForCredit = feat.primaryArtist
            when {
                ratio >= 0.75 -> {
                    val delta = (if (isReplay) 3.0 else 2.5) * sleepMult
                    tracks[song.id] = prevT.copy(
                        completeCount = prevT.completeCount + 1,
                        lastPlayedMs = nowMs,
                        recentPlaysMs = updatedRecent
                    )
                    if (artistForCredit.isNotBlank()) {
                        updateArtistLocked(artistForCredit, likeDelta = 0.0, listenDelta = delta, skipDelta = 0.0, isComplete = true, isSkip = false, bucket = bucket, now = nowMs)
                    }
                    updateLanguageLocked(feat.language, delta = delta, isPlay = false, now = nowMs)
                    updateDurationPrefLocked(feat.durationBucket, delta = 0.6 * sleepMult)
                    if (!sleepTimerActive) {
                        recordTransitionLocked(feat.normalizedArtist, nowMs)
                    }
                    pushSessionEventLocked(song, isPositive = true, now = nowMs)
                    lastCompletedEnergy = estimateEnergyHint(song)
                    prevTrackCompleted = true
                    consecutiveSkipStreak = 0
                    lastSkippedArtistKeys.clear()
                    sessionTrackIndex++
                }
                ratio < 0.20 || positionMs < 30_000L -> {
                    // Early skip: strong negative signal (softened 0.5x on session track #1-2)
                    tracks[song.id] = prevT.copy(skipCount = prevT.skipCount + 1, lastPlayedMs = nowMs)
                    if (artistForCredit.isNotBlank()) {
                        updateArtistLocked(artistForCredit, likeDelta = 0.0, listenDelta = 0.0, skipDelta = 2.2 * earlySessionSkipMult, isComplete = false, isSkip = true, bucket = bucket, now = nowMs)
                    }
                    updateLanguageLocked(feat.language, delta = -0.5 * earlySessionSkipMult, isPlay = false, now = nowMs)
                    updateDurationPrefLocked(feat.durationBucket, delta = -0.3 * earlySessionSkipMult)
                    pushSessionEventLocked(song, isPositive = false, now = nowMs)
                    prevTrackCompleted = false
                    consecutiveSkipStreak++
                    if (feat.normalizedArtist.isNotBlank()) {
                        lastSkippedArtistKeys.addLast(feat.normalizedArtist)
                        while (lastSkippedArtistKeys.size > 3) lastSkippedArtistKeys.removeFirst()
                    }
                    if (consecutiveSkipStreak >= 3) {
                        lastSkippedArtistKeys.forEach { sessionCooldownArtists[it] = nowMs }
                        lastSkippedArtistKeys.clear()
                        consecutiveSkipStreak = 0
                        pivotEpoch++
                    }
                    sessionTrackIndex++
                }
                ratio < 0.65 -> {
                    // Mid-track skip (30s..65%): moderate negative signal (softened 0.5x on session track #1-2)
                    tracks[song.id] = prevT.copy(skipCount = prevT.skipCount + 1, lastPlayedMs = nowMs)
                    if (artistForCredit.isNotBlank()) {
                        updateArtistLocked(artistForCredit, likeDelta = 0.0, listenDelta = 0.0, skipDelta = 0.9 * earlySessionSkipMult, isComplete = false, isSkip = true, bucket = bucket, now = nowMs)
                    }
                    pushSessionEventLocked(song, isPositive = false, now = nowMs)
                    prevTrackCompleted = false
                    consecutiveSkipStreak++
                    if (feat.normalizedArtist.isNotBlank()) {
                        lastSkippedArtistKeys.addLast(feat.normalizedArtist)
                        while (lastSkippedArtistKeys.size > 3) lastSkippedArtistKeys.removeFirst()
                    }
                    if (consecutiveSkipStreak >= 3) {
                        lastSkippedArtistKeys.forEach { sessionCooldownArtists[it] = nowMs }
                        lastSkippedArtistKeys.clear()
                        consecutiveSkipStreak = 0
                        pivotEpoch++
                    }
                    sessionTrackIndex++
                }
                else -> {
                    // 65%..75% listen: gentle positive signal, keeps session momentum and resets skip streak
                    tracks[song.id] = prevT.copy(lastPlayedMs = nowMs, recentPlaysMs = updatedRecent)
                    if (artistForCredit.isNotBlank()) {
                        updateArtistLocked(artistForCredit, likeDelta = 0.0, listenDelta = 0.8 * sleepMult, skipDelta = 0.0, isComplete = false, isSkip = false, bucket = bucket, now = nowMs)
                    }
                    updateLanguageLocked(feat.language, delta = 0.6 * sleepMult, isPlay = false, now = nowMs)
                    pushSessionEventLocked(song, isPositive = true, now = nowMs)
                    lastCompletedEnergy = estimateEnergyHint(song)
                    prevTrackCompleted = true
                    consecutiveSkipStreak = 0
                    lastSkippedArtistKeys.clear()
                    sessionTrackIndex++
                }
            }
            tasteVersion++
            trimAndSaveLocked(nowMs)
        }
    }

    fun recordLike(song: Song, liked: Boolean, nowMs: Long = System.currentTimeMillis()) {
        if (song.id.isBlank()) return
        val bucket = getCurrentTimeBucket()
        val feat = extractFeatures(song)
        synchronized(lock) {
            val prevT = tracks[song.id] ?: TrackSignal(song.id, song.title, song.artist)
            tracks[song.id] = prevT.copy(
                notInterested = if (liked) false else prevT.notInterested,
                lastPlayedMs = prevT.lastPlayedMs
            )
            if (feat.primaryArtist.isNotBlank()) {
                updateArtistLocked(
                    feat.primaryArtist,
                    likeDelta = if (liked) 4.0 else -1.5,
                    listenDelta = 0.0,
                    skipDelta = 0.0,
                    isComplete = false,
                    isSkip = false,
                    bucket = bucket,
                    now = nowMs
                )
            }
            updateLanguageLocked(feat.language, delta = if (liked) 2.5 else -0.5, isPlay = false, now = nowMs)
            pushSessionEventLocked(song, isPositive = liked, now = nowMs)
            if (liked) {
                consecutiveSkipStreak = 0
                lastSkippedArtistKeys.clear()
            }
            tasteVersion++
            trimAndSaveLocked(nowMs)
        }
    }

    fun recordNotInterested(song: Song, nowMs: Long = System.currentTimeMillis()) {
        if (song.id.isBlank()) return
        val bucket = getCurrentTimeBucket()
        val feat = extractFeatures(song)
        synchronized(lock) {
            val prevT = tracks[song.id] ?: TrackSignal(song.id, song.title, song.artist)
            tracks[song.id] = prevT.copy(notInterested = true, skipCount = prevT.skipCount + 2, lastPlayedMs = nowMs)
            if (feat.primaryArtist.isNotBlank()) {
                updateArtistLocked(feat.primaryArtist, likeDelta = 0.0, listenDelta = 0.0, skipDelta = 4.5, isComplete = false, isSkip = true, bucket = bucket, now = nowMs)
            }
            updateLanguageLocked(feat.language, delta = -1.2, isPlay = false, now = nowMs)
            pushSessionEventLocked(song, isPositive = false, now = nowMs)
            tasteVersion++
            trimAndSaveLocked(nowMs)
        }
    }

    private fun pushSessionEventLocked(song: Song, isPositive: Boolean, now: Long) {
        sessionEvents.addLast(SessionEvent(song, isPositive, now))
        while (sessionEvents.size > 6) sessionEvents.removeFirst()
    }

    fun recordSearchIntent(query: String) {
        val clean = query.trim()
        if (clean.length < 3 || clean.contains("http", ignoreCase = true)) return
        synchronized(lock) {
            searchIntents.removeAll { it.equals(clean, ignoreCase = true) }
            searchIntents.addLast(clean)
            while (searchIntents.size > 4) searchIntents.removeFirst()
            tasteVersion++
        }
    }

    fun getSearchIntents(): List<String> = synchronized(lock) { searchIntents.toList().reversed() }

    private fun recordTransitionLocked(toArtistKey: String, nowMs: Long) {
        if (toArtistKey.isBlank() || toArtistKey == "unknown artist") return
        val from = lastCompletedArtistKey
        val withinSession = lastCompletedAtMs > 0L && (nowMs - lastCompletedAtMs) in 0L..SESSION_TRANSITION_GAP_MS
        if (withinSession && !from.isNullOrBlank() && from != toArtistKey) {
            val row = transitions.getOrPut(from) { LinkedHashMap() }
            row[toArtistKey] = ((row[toArtistKey] ?: 0) + 1).coerceAtMost(50)
            if (row.size > 16) {
                val drop = row.entries.minByOrNull { it.value }?.key
                if (drop != null) row.remove(drop)
            }
            if (transitions.size > 100) {
                transitions.keys.firstOrNull()?.let { transitions.remove(it) }
            }
        }
        lastCompletedArtistKey = toArtistKey
        lastCompletedAtMs = nowMs
    }

    fun getTransitionBoost(fromArtist: String, toArtist: String): Double {
        val fromKey = normalizeArtistKey(fromArtist)
        val toKey = normalizeArtistKey(toArtist)
        if (fromKey.isBlank() || toKey.isBlank() || fromKey == toKey) return 0.0
        synchronized(lock) {
            val count = transitions[fromKey]?.get(toKey) ?: 0
            return (count * 0.06).coerceAtMost(0.25)
        }
    }

    fun getSessionAnchorSeed(): Song? = synchronized(lock) {
        sessionEvents.lastOrNull { it.isPositive }?.song
    }

    fun getSessionArtistBoost(artist: String): Double {
        val key = normalizeArtistKey(artist)
        if (key.isBlank()) return 0.0
        synchronized(lock) {
            var boost = 0.0
            for (ev in sessionEvents) {
                if (normalizeArtistKey(ev.song.artist, ev.song.title) == key) {
                    boost += if (ev.isPositive) 3.0 else -3.5
                }
            }
            return boost.coerceIn(-6.0, 5.0)
        }
    }

    /**
     * Proper UCB1-style bandit score combining empirical reward (completes / (completes + skips))
     * with bounded exploration so heavily-skipped artists are penalized instead of over-explored.
     */
    fun getArmBanditScore(artist: String): Double {
        val key = normalizeArtistKey(artist)
        synchronized(lock) {
            val totalOutcomes = artists.values.sumOf { it.completeCount + it.skipCount }.coerceAtLeast(1)
            val sig = if (key.isBlank()) null else artists[key]
            val wins = sig?.completeCount ?: 0
            val losses = sig?.skipCount ?: 0
            val n = wins + losses
            val meanReward = (wins + 1.0) / (n + 2.0) // Beta(1,1) prior: 0.5 for unseen, <0.5 for skipped, >0.5 for completed
            val explore = (0.35 * sqrt(2.0 * ln(totalOutcomes.toDouble() + 2.0) / (n + 1).toDouble())).coerceAtMost(0.45)
            return (meanReward + explore).coerceIn(0.0, 1.5)
        }
    }

    fun getUcbExplorationBonus(artist: String): Double = getArmBanditScore(artist)

    fun matchesArtistName(songArtist: String, targetArtist: String): Boolean {
        val tKey = normalizeArtistKey(targetArtist)
        if (tKey.isBlank()) return false
        val sKey = normalizeArtistKey(songArtist)
        if (sKey == tKey) return true
        val normFull = songArtist.lowercase().replace(Regex("""\s+"""), " ").trim()
        if (normFull.isBlank()) return false
        return Regex("\\b${Regex.escape(tKey)}\\b").containsMatchIn(normFull)
    }

    fun matchesSongArtist(song: com.ytmusic.clone.data.model.Song, targetArtist: String): Boolean {
        if (matchesArtistName(song.artist, targetArtist)) return true
        val tKey = normalizeArtistKey(targetArtist)
        if (tKey.isBlank()) return false
        val titleLower = song.title.lowercase().replace(Regex("""\s+"""), " ").trim()
        val featRegex = Regex("(?:feat\\.?|ft\\.?|featuring|with)\\s+[^()\\[\\]]*\\b${Regex.escape(tKey)}\\b")
        if (featRegex.containsMatchIn(titleLower)) return true
        if (tKey.contains(' ') && Regex("\\b${Regex.escape(tKey)}\\b").containsMatchIn(titleLower)) return true
        return false
    }

    fun isColdStartArtist(artist: String): Boolean {
        synchronized(lock) {
            return coldStartArtists.any { picked -> matchesArtistName(artist, picked) }
        }
    }

    fun getArtistSkipRisk(artist: String): Double {
        val key = normalizeArtistKey(artist)
        if (key.isEmpty()) return 0.0
        synchronized(lock) {
            val sig = artists[key] ?: return 0.0
            val denom = (sig.completeCount + sig.skipCount).toDouble() + 3.0
            return (sig.skipCount.toDouble() / denom).coerceIn(0.0, 0.60)
        }
    }

    fun getTrackFinishRate(songId: String): Double {
        if (songId.isBlank()) return 0.5
        synchronized(lock) {
            val sig = tracks[songId] ?: return 0.5
            return ((sig.completeCount + 1.0) / (sig.completeCount + sig.skipCount + 2.0)).coerceIn(0.0, 1.0)
        }
    }

    fun getTrackCompleteCount(songId: String): Int {
        if (songId.isBlank()) return 0
        synchronized(lock) {
            return tracks[songId]?.completeCount ?: 0
        }
    }

    fun getArtistInteractionCount(artist: String): Int {
        val key = normalizeArtistKey(artist)
        if (key.isEmpty()) return 0
        synchronized(lock) {
            val sig = artists[key] ?: return 0
            return sig.completeCount + sig.skipCount + (if (sig.likeScore != 0.0) 1 else 0)
        }
    }

    private data class TasteBackupBundle(
        val backupVersion: Int = 1,
        val tasteProfile: TasteProfileSnapshot? = null,
        val metrics: MetricsSnapshot? = null
    )

    fun exportBackupJson(): String {
        synchronized(lock) {
            val profile = TasteProfileSnapshot(
                schemaVersion = 2,
                tracks = tracks.toMap(),
                artists = artists.toMap(),
                languages = languages.toMap(),
                durationPrefs = durationPrefs.toMap(),
                coldStartLanguages = coldStartLanguages.toList(),
                coldStartArtists = coldStartArtists.toList(),
                hasCompletedOnboarding = hasCompletedOnboarding,
                transitions = transitions.mapValues { it.value.toMap() },
                updatedAtMs = System.currentTimeMillis()
            )
            val metrics = MetricsSnapshot(
                sources = sourceMetrics.toMap(),
                updatedAtMs = System.currentTimeMillis(),
                rankerVersion = CURRENT_RANKER_VERSION,
                slotStats = slotStats.toMap(),
                songImpressions = songImpressions.toMap()
            )
            return gson.toJson(TasteBackupBundle(1, profile, metrics))
        }
    }

    fun importBackupJson(rawJson: String): Boolean {
        if (rawJson.isBlank() || rawJson.length > 2_000_000) return false
        return runCatching {
            val bundle = gson.fromJson(rawJson, TasteBackupBundle::class.java) ?: return false
            val profile = bundle.tasteProfile ?: return false
            synchronized(lock) {
                tracks.clear()
                tracks.putAll(profile.tracks)
                artists.clear()
                artists.putAll(profile.artists)
                languages.clear()
                languages.putAll(profile.languages)
                durationPrefs.clear()
                durationPrefs.putAll(profile.durationPrefs)
                coldStartLanguages.clear()
                coldStartLanguages.addAll(profile.coldStartLanguages)
                coldStartArtists.clear()
                coldStartArtists.addAll(profile.coldStartArtists)
                hasCompletedOnboarding = profile.hasCompletedOnboarding
                transitions.clear()
                profile.transitions.forEach { (k, v) -> transitions[k] = v.toMutableMap() }
                bundle.metrics?.let { m ->
                    sourceMetrics.clear()
                    m.sources?.let { sourceMetrics.putAll(it) }
                    slotStats.clear()
                    m.slotStats?.let { slotStats.putAll(it) }
                    songImpressions.clear()
                    m.songImpressions?.let { songImpressions.putAll(it) }
                    saveMetricsLocked()
                }
                tasteVersion++
                trimAndSaveLocked(System.currentTimeMillis())
            }
            true
        }.getOrDefault(false)
    }

    fun getArtistAffinity(artist: String, nowMs: Long = System.currentTimeMillis()): Double {
        val key = normalizeArtistKey(artist)
        if (key.isBlank()) return 0.0
        synchronized(lock) {
            val pickedPrior = if (coldStartArtists.any { normalizeArtistKey(it) == key }) 6.0 else 0.0
            val sig = artists[key]
            if (sig == null) return pickedPrior
            val likeDecayed = decayValue(sig.likeScore, sig.lastLikeMs, nowMs, LIKE_HALF_LIFE_MS)
            val listenDecayed = decayValue(sig.listenScore, sig.lastListenMs, nowMs, LISTEN_HALF_LIFE_MS)
            val skipDecayed = decayValue(sig.skipScore, sig.lastSkipMs, nowMs, SKIP_HALF_LIFE_MS)
            val bucketBoost = if ((sig.timeBuckets[getCurrentTimeBucket()] ?: 0) >= 2) 1.15 else 1.0
            return (((likeDecayed + listenDecayed - skipDecayed) * bucketBoost) + pickedPrior).coerceAtLeast(-15.0)
        }
    }

    fun getLanguageAffinity(lang: ScriptLanguage, nowMs: Long = System.currentTimeMillis()): Double {
        synchronized(lock) {
            val sig = languages[lang.name]
            val decayed = if (sig != null) decayValue(sig.score, sig.lastInteractedMs, nowMs, LISTEN_HALF_LIFE_MS) else 0.0
            val priorBoost = if (coldStartLanguages.contains(lang.name)) 2.0 else 0.0
            return (decayed + priorBoost).coerceIn(-4.0, 15.0)
        }
    }

    fun getTopLanguages(limit: Int = 2, nowMs: Long = System.currentTimeMillis()): List<ScriptLanguage> {
        synchronized(lock) {
            val ranked = ScriptLanguage.entries
                .map { it to getLanguageAffinity(it, nowMs) }
                .filter { it.second > 0.4 }
                .sortedByDescending { it.second }
                .map { it.first }
                .take(limit)
            if (ranked.isNotEmpty()) return ranked
            return coldStartLanguages.mapNotNull { runCatching { ScriptLanguage.valueOf(it) }.getOrNull() }.take(limit)
        }
    }

    fun getTrackModifier(songId: String, nowMs: Long = System.currentTimeMillis()): Double {
        synchronized(lock) {
            val sig = tracks[songId] ?: return 0.0
            if (sig.notInterested) return -100.0
            var mod = ln(1.0 + sig.completeCount.toDouble()) * 2.0 - sig.skipCount * 2.0
            val hoursSincePlay = (nowMs - sig.lastPlayedMs).coerceAtLeast(0L) / (60.0 * 60.0 * 1000.0)
            if (hoursSincePlay < 3.0) mod -= 4.5
            else if (hoursSincePlay < 12.0) mod -= 1.5
            return mod
        }
    }

    fun isBlockedTrack(songId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        synchronized(lock) {
            val sig = tracks[songId] ?: return false
            if (sig.notInterested) return true
            if (sig.skipCount >= 3 && sig.completeCount == 0) {
                val ageMs = (nowMs - sig.lastPlayedMs).coerceAtLeast(0L)
                return sig.lastPlayedMs <= 0L || ageMs < 30L * 24L * 60L * 60L * 1000L
            }
            return false
        }
    }

    /**
     * Picks genuine forgotten favorites: liked/completed tracks that haven't been played recently.
     * Prefers tracks older than 14 days, falling back to older-than-1-day tracks if the library is new.
     */
    fun getRediscoverCandidates(
        liked: List<Song>,
        excludedIds: Set<String>,
        nowMs: Long = System.currentTimeMillis(),
        limit: Int = 12
    ): List<Song> {
        val dayMs = 24L * 60L * 60L * 1000L
        synchronized(lock) {
            val eligible = liked.distinctBy { it.id }.filter { song ->
                !excludedIds.contains(song.id) && !(tracks[song.id]?.let { it.notInterested || (it.skipCount >= 3 && it.completeCount == 0) } ?: false)
            }
            val aged = eligible.mapNotNull { song ->
                val sig = tracks[song.id]
                val lastPlayed = sig?.lastPlayedMs ?: 0L
                val daysSince = if (lastPlayed > 0L) ((nowMs - lastPlayed).coerceAtLeast(0L) / dayMs) else 30L
                val completes = sig?.completeCount ?: 0
                if (daysSince >= 14L) {
                    val weight = (completes + 1.0) * (daysSince.coerceAtMost(180L).toDouble() / 14.0)
                    song to weight
                } else null
            }
            if (aged.size >= 3) {
                return aged.sortedByDescending { it.second }.take(limit).map { it.first }
            }
            // Soft fallback for newer profiles: exclude tracks played within the last 24h
            return eligible.mapNotNull { song ->
                val sig = tracks[song.id]
                val lastPlayed = sig?.lastPlayedMs ?: 0L
                val daysSince = if (lastPlayed > 0L) ((nowMs - lastPlayed).coerceAtLeast(0L) / dayMs) else 7L
                if (daysSince >= 1L) song to ((sig?.completeCount ?: 0) * 2.0 + daysSince) else null
            }.sortedByDescending { it.second }.take(limit).map { it.first }
        }
    }

    fun getTopArtists(limit: Int = 5, nowMs: Long = System.currentTimeMillis()): List<String> {
        synchronized(lock) {
            val learned = artists.values
                .map { it.name to getArtistAffinity(it.name, nowMs) }
                .filter { it.second > 0.5 && !it.first.equals("Unknown Artist", ignoreCase = true) }
                .sortedByDescending { it.second }
                .map { it.first }
            // Blend user-pinned Tune Taste artists with learned artists (pinned first for immediate feed optimization)
            return (coldStartArtists + learned)
                .distinctBy { normalizeArtistKey(it) }
                .take(limit)
        }
    }

    fun getTimeBucketTopArtists(bucket: String = getCurrentTimeBucket(), limit: Int = 3, nowMs: Long = System.currentTimeMillis()): List<String> {
        synchronized(lock) {
            return artists.values
                .filter { (it.timeBuckets[bucket] ?: 0) >= 1 && getArtistAffinity(it.name, nowMs) > 0.2 }
                .sortedByDescending { (it.timeBuckets[bucket] ?: 0) * 2.0 + getArtistAffinity(it.name, nowMs) }
                .map { it.name }
                .take(limit)
        }
    }

    fun getTopSeedSongs(liked: List<Song>, history: List<Song>, limit: Int = 4): List<Song> {
        val now = System.currentTimeMillis()
        val pool = (liked + history).distinctBy { it.id }
            .filter { !isBlockedTrack(it.id) && it.id.isNotBlank() }
        return pool.sortedByDescending { s ->
            val likedBoost = if (liked.any { it.id == s.id }) 4.0 else 0.0
            val sig = synchronized(lock) { tracks[s.id] }
            val rawPlay = (sig?.completeCount ?: 0) * 1.5 + (sig?.playCount ?: 0) * 0.3 - (sig?.skipCount ?: 0) * 2.2
            val decayedPlay = if (sig != null && sig.lastPlayedMs > 0L) {
                decayValue(rawPlay, sig.lastPlayedMs, now, LIKE_HALF_LIFE_MS)
            } else rawPlay
            val hoursSince = if (sig != null && sig.lastPlayedMs > 0L) {
                (now - sig.lastPlayedMs).coerceAtLeast(0L) / (60.0 * 60.0 * 1000.0)
            } else 999.0
            val cooldown = if (hoursSince < 6.0) -3.0 else 0.0
            val resolvedArtist = primaryArtist(s.artist, s.title)
            val artistBoost = if (resolvedArtist.isNotBlank()) getArtistAffinity(resolvedArtist, now) * 0.35 else 0.0
            likedBoost + decayedPlay + artistBoost + cooldown
        }.take(limit)
    }

    // --- On-Device Recommendation Metrics Store (F + Phase 2) ---
    private fun slotBucketName(slotIndex: Int): String = when {
        slotIndex in 0..2 -> "TOP"
        slotIndex in 3..6 -> "MID"
        else -> "DEEP"
    }

    fun recordShelfImpressions(
        shelves: List<Pair<String, List<String>>>,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (shelves.isEmpty()) return
        synchronized(lock) {
            for ((source, songIds) in shelves) {
                if (source.isBlank() || songIds.isEmpty()) continue
                val cur = sourceMetrics[source] ?: SourceMetrics(source)
                sourceMetrics[source] = cur.copy(impressions = cur.impressions + songIds.size)

                for ((idx, songId) in songIds.withIndex()) {
                    val bName = slotBucketName(idx)
                    val sb = slotStats[bName] ?: SlotBucket()
                    slotStats[bName] = sb.copy(impressions = sb.impressions + 1)

                    if (songId.isBlank()) continue
                    val prev = songImpressions[songId]
                    if (prev == null) {
                        songImpressions[songId] = SongImpression(
                            impressions = 1,
                            ignoredStreak = 1,
                            firstSeenMs = nowMs,
                            lastSessionMs = nowMs
                        )
                    } else {
                        val elapsed = (nowMs - prev.lastSessionMs).coerceAtLeast(0L)
                        val baseStreak = if (elapsed >= IGNORE_RESET_MS) 0 else prev.ignoredStreak
                        val isNewSession = elapsed >= SESSION_TRANSITION_GAP_MS
                        songImpressions[songId] = prev.copy(
                            impressions = prev.impressions + 1,
                            ignoredStreak = if (isNewSession) baseStreak + 1 else baseStreak,
                            firstSeenMs = if (prev.firstSeenMs > 0L) prev.firstSeenMs else nowMs,
                            lastSessionMs = if (isNewSession) nowMs else prev.lastSessionMs
                        )
                    }
                }
            }
            if (songImpressions.size > MAX_IMPRESSIONS) {
                val dropCount = songImpressions.size - MAX_IMPRESSIONS
                val dropKeys = songImpressions.entries
                    .sortedBy { it.value.lastSessionMs }
                    .take(dropCount)
                    .map { it.key }
                dropKeys.forEach { songImpressions.remove(it) }
            }
            saveMetricsLocked()
        }
    }

    fun recordImpressions(source: String, count: Int = 1) {
        if (source.isBlank() || count <= 0) return
        synchronized(lock) {
            val cur = sourceMetrics[source] ?: SourceMetrics(source)
            sourceMetrics[source] = cur.copy(impressions = cur.impressions + count)
            saveMetricsLocked()
        }
    }

    fun recordTap(source: String, songId: String = "", slotIndex: Int = -1, nowMs: Long = System.currentTimeMillis()) {
        if (source.isBlank()) return
        synchronized(lock) {
            val cur = sourceMetrics[source] ?: SourceMetrics(source)
            sourceMetrics[source] = cur.copy(taps = cur.taps + 1)
            if (slotIndex >= 0) {
                val bName = slotBucketName(slotIndex)
                val sb = slotStats[bName] ?: SlotBucket()
                slotStats[bName] = sb.copy(taps = sb.taps + 1)
            }
            if (songId.isNotBlank()) {
                val prev = songImpressions[songId]
                if (prev != null) {
                    songImpressions[songId] = prev.copy(ignoredStreak = 0, lastSessionMs = nowMs)
                }
            }
            saveMetricsLocked()
        }
    }

    fun getSlotRewardMultiplier(slotIndex: Int): Double {
        if (slotIndex < 0) return 1.0
        synchronized(lock) {
            val top = slotStats["TOP"] ?: SlotBucket()
            val mid = slotStats["MID"] ?: SlotBucket()
            val deep = slotStats["DEEP"] ?: SlotBucket()
            val totalImp = (top.impressions + mid.impressions + deep.impressions).toDouble()
            val totalTaps = (top.taps + mid.taps + deep.taps).toDouble()
            if (totalImp < 20.0 || totalTaps < 1.0) return 1.0
            val pGlobal = (totalTaps / totalImp).coerceIn(0.01, 0.99)
            val priorWeight = 10.0

            fun smoothedRate(b: SlotBucket): Double =
                (b.taps + pGlobal * priorWeight) / (b.impressions + priorWeight)

            val rTop = (pGlobal / smoothedRate(top)).coerceIn(0.80, 1.35)
            val rMid = (pGlobal / smoothedRate(mid)).coerceIn(0.80, 1.35)
            val rDeep = (pGlobal / smoothedRate(deep)).coerceIn(0.80, 1.35)
            // Monotonicity invariant: TOP <= MID <= DEEP, else return neutral 1.0
            if (!(rTop <= rMid && rMid <= rDeep)) return 1.0
            return when (slotBucketName(slotIndex)) {
                "TOP" -> rTop
                "MID" -> rMid
                else -> rDeep
            }
        }
    }

    fun getIgnorePenalty(songId: String, nowMs: Long = System.currentTimeMillis()): Double {
        if (songId.isBlank()) return 0.0
        synchronized(lock) {
            val sig = songImpressions[songId] ?: return 0.0
            val elapsed = (nowMs - sig.lastSessionMs).coerceAtLeast(0L)
            if (elapsed >= IGNORE_RESET_MS || sig.ignoredStreak < 3) return 0.0
            return (-0.12 * (sig.ignoredStreak - 2)).coerceIn(-0.30, 0.0)
        }
    }

    fun getFreshnessBoost(songId: String, nowMs: Long = System.currentTimeMillis()): Double {
        if (songId.isBlank()) return 0.0
        synchronized(lock) {
            if (tracks.containsKey(songId)) return 0.0
            val sig = songImpressions[songId] ?: return 0.0
            if (sig.firstSeenMs <= 0L) return 0.0
            val age = (nowMs - sig.firstSeenMs).coerceAtLeast(0L).toDouble()
            if (age >= FRESHNESS_WINDOW_MS) return 0.0
            return (0.06 * (1.0 - age / FRESHNESS_WINDOW_MS)).coerceIn(0.0, 0.06)
        }
    }

    fun recordSourceOutcome(source: String, completed: Boolean) {
        if (source.isBlank()) return
        synchronized(lock) {
            val cur = sourceMetrics[source] ?: SourceMetrics(source)
            sourceMetrics[source] = if (completed) {
                cur.copy(completes = cur.completes + 1)
            } else {
                cur.copy(skips = cur.skips + 1)
            }
            saveMetricsLocked()
        }
    }

    fun getAllSourceMetrics(): List<SourceMetrics> = synchronized(lock) {
        sourceMetrics.values.sortedByDescending { it.impressions }
    }

    fun clearSourceMetrics() {
        synchronized(lock) {
            sourceMetrics.clear()
            slotStats.clear()
            songImpressions.clear()
            saveMetricsLocked()
        }
    }

    private fun decayValue(value: Double, lastMs: Long, nowMs: Long, halfLifeMs: Double): Double {
        if (value == 0.0 || lastMs <= 0L) return value
        val age = (nowMs - lastMs).coerceAtLeast(0L).toDouble()
        return value * exp(-0.693 * age / halfLifeMs)
    }

    private fun updateArtistLocked(
        artist: String,
        likeDelta: Double,
        listenDelta: Double,
        skipDelta: Double,
        isComplete: Boolean,
        isSkip: Boolean,
        bucket: String,
        now: Long
    ) {
        val primary = primaryArtist(artist)
        val key = normalizeArtistKey(primary)
        if (key.isBlank() || key == "unknown artist" || key == "various artists") return
        val prev = artists[key]
        val buckets = (prev?.timeBuckets ?: emptyMap()).toMutableMap()
        if (!isSkip && (isComplete || likeDelta > 0.0)) {
            buckets[bucket] = (buckets[bucket] ?: 0) + 1
        }
        // Decay-then-add for every signal channel
        val decayedLike = decayValue(prev?.likeScore ?: 0.0, prev?.lastLikeMs ?: now, now, LIKE_HALF_LIFE_MS)
        val decayedListen = decayValue(prev?.listenScore ?: 0.0, prev?.lastListenMs ?: now, now, LISTEN_HALF_LIFE_MS)
        val decayedSkip = decayValue(prev?.skipScore ?: 0.0, prev?.lastSkipMs ?: now, now, SKIP_HALF_LIFE_MS)

        val newLike = (decayedLike + likeDelta).coerceIn(-5.0, 25.0)
        val newListen = (decayedListen + listenDelta).coerceIn(0.0, 30.0)
        val newSkip = (decayedSkip + skipDelta).coerceIn(0.0, 25.0)

        val routes = prev?.routeBuckets.orEmpty().toMutableMap()
        val dayTypes = prev?.dayTypeBuckets.orEmpty().toMutableMap()
        if (!isSkip && listenDelta > 0.0) {
            val rKey = currentAudioRoute
            routes[rKey] = (routes[rKey] ?: 0) + 1
            val dKey = getCurrentDayType()
            dayTypes[dKey] = (dayTypes[dKey] ?: 0) + 1
        }
        artists[key] = ArtistSignal(
            name = prev?.name ?: primary,
            likeScore = newLike,
            listenScore = newListen,
            skipScore = newSkip,
            playCount = (prev?.playCount ?: 0) + if (isSkip) 0 else 1,
            completeCount = (prev?.completeCount ?: 0) + if (isComplete) 1 else 0,
            skipCount = (prev?.skipCount ?: 0) + if (isSkip) 1 else 0,
            lastLikeMs = if (likeDelta != 0.0) now else (prev?.lastLikeMs ?: now),
            lastListenMs = if (listenDelta != 0.0) now else (prev?.lastListenMs ?: now),
            lastSkipMs = if (skipDelta != 0.0) now else (prev?.lastSkipMs ?: now),
            timeBuckets = buckets,
            routeBuckets = routes,
            dayTypeBuckets = dayTypes
        )
    }

    private fun updateLanguageLocked(lang: ScriptLanguage, delta: Double, isPlay: Boolean, now: Long) {
        val prev = languages[lang.name]
        val decayed = decayValue(prev?.score ?: 0.0, prev?.lastInteractedMs ?: now, now, LISTEN_HALF_LIFE_MS)
        languages[lang.name] = LanguageSignal(
            language = lang,
            score = (decayed + delta).coerceIn(-4.0, 20.0),
            playCount = (prev?.playCount ?: 0) + if (isPlay) 1 else 0,
            lastInteractedMs = now
        )
    }

    private fun updateDurationPrefLocked(bucket: DurationBucket, delta: Double) {
        val prev = durationPrefs[bucket.name] ?: 0.0
        durationPrefs[bucket.name] = (prev + delta).coerceIn(-3.0, 5.0)
    }

    private fun trimAndSaveLocked(now: Long) {
        if (tracks.size > MAX_TRACKS) {
            val dropCount = tracks.size - MAX_TRACKS
            val droppable = tracks.values.filter { !it.notInterested }.sortedBy { it.lastPlayedMs }
            val dropKeys = (if (droppable.size >= dropCount) droppable else droppable + tracks.values.filter { it.notInterested }.sortedBy { it.lastPlayedMs })
                .take(dropCount)
                .map { it.id }
            dropKeys.forEach { tracks.remove(it) }
        }
        if (artists.size > MAX_ARTISTS) {
            val dropKeys = artists.entries.sortedBy { maxOf(it.value.lastLikeMs, it.value.lastListenMs) }.take(artists.size - MAX_ARTISTS).map { it.key }
            dropKeys.forEach { artists.remove(it) }
        }
        val f = fileRef ?: return
        runCatching {
            val snap = TasteProfileSnapshot(
                schemaVersion = 2,
                tracks = tracks.toMap(),
                artists = artists.toMap(),
                languages = languages.toMap(),
                durationPrefs = durationPrefs.toMap(),
                coldStartLanguages = coldStartLanguages.toList(),
                coldStartArtists = coldStartArtists.toList(),
                hasCompletedOnboarding = hasCompletedOnboarding,
                transitions = transitions.mapValues { it.value.toMap() },
                updatedAtMs = now
            )
            SafeAtomicFile.writeBytes(f, LocalCrypto.encrypt(gson.toJson(snap), "taste_profile"))
        }.onFailure {
            Log.w(TAG, "Failed saving taste profile: ${it.javaClass.simpleName}")
        }
    }

    private fun saveMetricsLocked() {
        val mf = metricsFileRef ?: return
        runCatching {
            val snap = MetricsSnapshot(
                sources = sourceMetrics.toMap(),
                updatedAtMs = System.currentTimeMillis(),
                rankerVersion = CURRENT_RANKER_VERSION,
                slotStats = slotStats.toMap(),
                songImpressions = songImpressions.toMap()
            )
            SafeAtomicFile.writeBytes(mf, LocalCrypto.encrypt(gson.toJson(snap), "taste_metrics"))
        }.onFailure {
            Log.w(TAG, "Failed saving rec metrics: ${it.javaClass.simpleName}")
        }
    }

    private fun loadFromDisk(f: File) {
        if (!f.exists()) return
        runCatching {
            val bytes = SafeAtomicFile.readBytes(f)
            val raw = when (val dec = LocalCrypto.decryptResult(bytes, "taste_profile")) {
                is DecryptResult.Success -> {
                    if (dec.needsReencrypt) {
                        runCatching { SafeAtomicFile.writeBytes(f, LocalCrypto.encrypt(dec.plainText, "taste_profile")) }
                    }
                    dec.plainText
                }
                else -> return
            }
            val snap = gson.fromJson(raw, TasteProfileSnapshot::class.java) ?: return
            tracks.clear()
            tracks.putAll(snap.tracks ?: emptyMap())
            artists.clear()
            if (snap.schemaVersion < 2) {
                // Migrate v1 snapshot cleanly: re-key using fixed primaryArtist & move rawScore into listenScore
                (snap.artists ?: emptyMap()).values.forEach { old ->
                    val fixedName = primaryArtist(old.name).ifBlank { old.name }
                    val fixedKey = normalizeArtistKey(fixedName)
                    if (fixedKey.isNotBlank()) {
                        val ts = old.lastInteractedMs.takeIf { it > 0L } ?: snap.updatedAtMs
                        artists[fixedKey] = ArtistSignal(
                            name = fixedName,
                            listenScore = old.rawScore.coerceIn(0.0, 25.0),
                            playCount = old.playCount,
                            skipCount = old.skipCount,
                            lastListenMs = ts,
                            timeBuckets = old.timeBuckets
                        )
                    }
                }
            } else {
                artists.putAll(snap.artists ?: emptyMap())
            }
            languages.clear()
            languages.putAll(snap.languages ?: emptyMap())
            durationPrefs.clear()
            durationPrefs.putAll(snap.durationPrefs ?: emptyMap())
            coldStartLanguages.clear()
            coldStartLanguages.addAll(snap.coldStartLanguages ?: emptyList())
            coldStartArtists.clear()
            hasCompletedOnboarding = false
            coldStartArtists.addAll(snap.coldStartArtists ?: emptyList())
            hasCompletedOnboarding = snap.hasCompletedOnboarding
            transitions.clear()
            (snap.transitions ?: emptyMap()).forEach { (k, v) ->
                if (v != null) transitions[k] = v.toMutableMap()
            }
        }.onFailure {
            Log.w(TAG, "Failed loading taste profile: ${it.javaClass.simpleName}")
        }
    }

    private fun loadMetricsFromDisk(mf: File) {
        if (!mf.exists()) return
        runCatching {
            val bytes = SafeAtomicFile.readBytes(mf)
            val raw = when (val dec = LocalCrypto.decryptResult(bytes, "taste_metrics")) {
                is DecryptResult.Success -> {
                    if (dec.needsReencrypt) {
                        runCatching { SafeAtomicFile.writeBytes(mf, LocalCrypto.encrypt(dec.plainText, "taste_metrics")) }
                    }
                    dec.plainText
                }
                else -> return
            }
            val snap = gson.fromJson(raw, MetricsSnapshot::class.java) ?: return
            sourceMetrics.clear()
            sourceMetrics.putAll(snap.sources ?: emptyMap())
            slotStats.clear()
            snap.slotStats?.let { slotStats.putAll(it) }
            songImpressions.clear()
            snap.songImpressions?.let { songImpressions.putAll(it) }
        }.onFailure {
            Log.w(TAG, "Failed loading rec metrics: ${it.javaClass.simpleName}")
        }
    }
}
