package com.ytmusic.clone.data.local

import android.content.Context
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
    val notInterested: Boolean = false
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

private data class MetricsSnapshot(
    val sources: Map<String, SourceMetrics> = emptyMap(),
    val updatedAtMs: Long = 0L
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
    private var lastCompletedArtistKey: String? = null
    private var sourceMetrics = LinkedHashMap<String, SourceMetrics>()

    private data class SessionEvent(val song: Song, val isPositive: Boolean, val timestampMs: Long)
    private val sessionEvents = ArrayDeque<SessionEvent>()
    private val searchIntents = ArrayDeque<String>()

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
            sourceMetrics.clear()
            sessionEvents.clear()
            searchIntents.clear()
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
            sourceMetrics.clear()
            sessionEvents.clear()
            searchIntents.clear()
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

    fun primaryArtist(artist: String): String {
        val cleaned = artist.replace(Regex("""\s*-\s*Topic$""", RegexOption.IGNORE_CASE), "").trim()
        return cleaned.split(ARTIST_SPLIT_REGEX).firstOrNull()?.trim().orEmpty()
    }

    fun normalizeArtistKey(artist: String): String =
        primaryArtist(artist).lowercase().replace(Regex("""\s+"""), " ").trim()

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
        val primary = primaryArtist(song.artist)
        val norm = normalizeArtistKey(song.artist)
        val lang = detectScriptLanguage("${song.title} ${song.artist}")
        val bucket = durationBucket(song.durationSeconds)
        val lower = song.title.lowercase()
        val official = song.artist.endsWith(" - Topic", ignoreCase = true) ||
            lower.contains("official audio") ||
            lower.contains("official music video")
        return SongFeatures(primary, norm, lang, bucket, official)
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
                notInterested = prevT?.notInterested ?: false
            )
            // Passive start has tiny weight (+0.15) so an immediate skip (-2.2) nets strongly negative
            updateArtistLocked(song.artist, likeDelta = 0.0, listenDelta = 0.15, skipDelta = 0.0, isComplete = false, isSkip = false, bucket = bucket, now = nowMs)
            updateLanguageLocked(feat.language, delta = 0.15, isPlay = true, now = nowMs)
            tasteVersion++
            trimAndSaveLocked(nowMs)
        }
    }

    fun recordPlaybackOutcome(song: Song, positionMs: Long, durationMs: Long, nowMs: Long = System.currentTimeMillis()) {
        if (song.id.isBlank() || durationMs <= 10_000L) return
        val ratio = positionMs.toDouble() / durationMs.toDouble()
        val bucket = getCurrentTimeBucket()
        val feat = extractFeatures(song)
        synchronized(lock) {
            val prevT = tracks[song.id] ?: TrackSignal(song.id, song.title, song.artist)
            val isReplay = prevT.completeCount >= 1 && ratio >= 0.75
            when {
                ratio >= 0.75 -> {
                    val delta = if (isReplay) 3.0 else 2.5
                    tracks[song.id] = prevT.copy(completeCount = prevT.completeCount + 1, lastPlayedMs = nowMs)
                    updateArtistLocked(song.artist, likeDelta = 0.0, listenDelta = delta, skipDelta = 0.0, isComplete = true, isSkip = false, bucket = bucket, now = nowMs)
                    updateLanguageLocked(feat.language, delta = delta, isPlay = false, now = nowMs)
                    updateDurationPrefLocked(feat.durationBucket, delta = 0.6)
                    recordTransitionLocked(feat.normalizedArtist)
                    pushSessionEventLocked(song, isPositive = true, now = nowMs)
                }
                ratio < 0.20 || positionMs < 30_000L -> {
                    // Early skip: strong negative signal
                    tracks[song.id] = prevT.copy(skipCount = prevT.skipCount + 1, lastPlayedMs = nowMs)
                    updateArtistLocked(song.artist, likeDelta = 0.0, listenDelta = 0.0, skipDelta = 2.2, isComplete = false, isSkip = true, bucket = bucket, now = nowMs)
                    updateLanguageLocked(feat.language, delta = -0.5, isPlay = false, now = nowMs)
                    updateDurationPrefLocked(feat.durationBucket, delta = -0.3)
                    pushSessionEventLocked(song, isPositive = false, now = nowMs)
                }
                ratio < 0.65 -> {
                    // Mid-track skip (30s..65%): moderate negative signal (no longer ignored!)
                    tracks[song.id] = prevT.copy(skipCount = prevT.skipCount + 1, lastPlayedMs = nowMs)
                    updateArtistLocked(song.artist, likeDelta = 0.0, listenDelta = 0.0, skipDelta = 0.9, isComplete = false, isSkip = true, bucket = bucket, now = nowMs)
                    pushSessionEventLocked(song, isPositive = false, now = nowMs)
                }
                else -> return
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
                lastPlayedMs = nowMs
            )
            updateArtistLocked(
                song.artist,
                likeDelta = if (liked) 4.0 else -1.5,
                listenDelta = 0.0,
                skipDelta = 0.0,
                isComplete = false,
                isSkip = false,
                bucket = bucket,
                now = nowMs
            )
            updateLanguageLocked(feat.language, delta = if (liked) 2.5 else -0.5, isPlay = false, now = nowMs)
            pushSessionEventLocked(song, isPositive = liked, now = nowMs)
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
            updateArtistLocked(song.artist, likeDelta = 0.0, listenDelta = 0.0, skipDelta = 4.5, isComplete = false, isSkip = true, bucket = bucket, now = nowMs)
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

    private fun recordTransitionLocked(toArtistKey: String) {
        if (toArtistKey.isBlank() || toArtistKey == "unknown artist") return
        val from = lastCompletedArtistKey
        if (!from.isNullOrBlank() && from != toArtistKey) {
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
                if (normalizeArtistKey(ev.song.artist) == key) {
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
            val explore = 0.45 * sqrt(2.0 * ln(totalOutcomes.toDouble() + 2.0) / (n + 1).toDouble())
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
            return (((likeDecayed + listenDecayed - skipDecayed) * bucketBoost) + pickedPrior).coerceIn(-10.0, 30.0)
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
            var mod = sig.completeCount * 1.2 - sig.skipCount * 2.0
            val hoursSincePlay = (nowMs - sig.lastPlayedMs).coerceAtLeast(0L) / (60.0 * 60.0 * 1000.0)
            if (hoursSincePlay < 3.0) mod -= 4.5
            else if (hoursSincePlay < 12.0) mod -= 1.5
            return mod
        }
    }

    fun isBlockedTrack(songId: String): Boolean {
        synchronized(lock) {
            val sig = tracks[songId] ?: return false
            return sig.notInterested || (sig.skipCount >= 3 && sig.completeCount == 0)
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
            val playBoost = (sig?.completeCount ?: 0) * 1.5 + (sig?.playCount ?: 0) * 0.3 - (sig?.skipCount ?: 0) * 2.2
            val artistBoost = getArtistAffinity(s.artist, now) * 0.35
            likedBoost + playBoost + artistBoost
        }.take(limit)
    }

    // --- On-Device Recommendation Metrics Store (F) ---
    fun recordImpressions(source: String, count: Int = 1) {
        if (source.isBlank() || count <= 0) return
        synchronized(lock) {
            val cur = sourceMetrics[source] ?: SourceMetrics(source)
            sourceMetrics[source] = cur.copy(impressions = cur.impressions + count)
            saveMetricsLocked()
        }
    }

    fun recordTap(source: String) {
        if (source.isBlank()) return
        synchronized(lock) {
            val cur = sourceMetrics[source] ?: SourceMetrics(source)
            sourceMetrics[source] = cur.copy(taps = cur.taps + 1)
            saveMetricsLocked()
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
            timeBuckets = buckets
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
            val dropKeys = tracks.values.sortedBy { it.lastPlayedMs }.take(tracks.size - MAX_TRACKS).map { it.id }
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
            val snap = MetricsSnapshot(sources = sourceMetrics.toMap(), updatedAtMs = System.currentTimeMillis())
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
        }.onFailure {
            Log.w(TAG, "Failed loading rec metrics: ${it.javaClass.simpleName}")
        }
    }
}
