package com.ytmusic.clone.data.network

import com.ytmusic.clone.data.local.Feat
import com.ytmusic.clone.data.local.LibraryStore
import com.ytmusic.clone.data.local.RecLog
import com.ytmusic.clone.data.local.ScriptLanguage
import com.ytmusic.clone.data.local.SongFeatures
import com.ytmusic.clone.data.local.TasteProfileStore
import com.ytmusic.clone.data.local.Terms
import com.ytmusic.clone.data.local.engageHead
import com.ytmusic.clone.data.local.featureSimilarity
import com.ytmusic.clone.data.local.finalScore
import com.ytmusic.clone.data.local.graphRank
import com.ytmusic.clone.data.local.normAlbum
import com.ytmusic.clone.data.local.normalizeRelevance
import com.ytmusic.clone.data.local.shortTermSkipPenalty
import com.ytmusic.clone.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

data class SmartFeedSection(
    val title: String,
    val query: String,
    val songs: List<Song>,
    val subtitle: String = "RECOMMENDED",
    val sourceTag: String = "personalized_shelf"
)

/**
 * Normalized [0..1] ranking weights for the on-device recommender.
 */
enum class RecMode(
    val engageWeight: Double,
    val exploreWeight: Double,
    val mmrLambda: Double,
    val wildcardPer10: Int,
    val softenBurnout: Boolean
) {
    QUICK_PICKS(engageWeight = 0.55, exploreWeight = 0.15, mmrLambda = 0.70, wildcardPer10 = 1, softenBurnout = false),
    ENDLESS_RADIO(engageWeight = 0.50, exploreWeight = 0.20, mmrLambda = 0.72, wildcardPer10 = 1, softenBurnout = false),
    DISCOVERY(engageWeight = 0.35, exploreWeight = 0.40, mmrLambda = 0.58, wildcardPer10 = 3, softenBurnout = false),
    COMFORT(engageWeight = 0.25, exploreWeight = 0.05, mmrLambda = 0.85, wildcardPer10 = 0, softenBurnout = true)
}

/**
 * Multi-stage on-device music recommendation & Home feed engine:
 * 1. Candidate generation: multi-seed /next radio (with continuation), browse charts, artist & language queries.
 * 2. Two-head scoring with a decayed per-track Beta bandit and a separate novelty bonus.
 * 3. MMR diversity (artist, album, source, language, energy, duration) + variant-aware dedup.
 * 4. Personalized Home shelves + taste-aware mood chips + synchronized cache/rotation.
 */
object RecommendationEngine {

    private const val CACHE_TTL_MS = 20L * 60L * 1000L

    private data class CachedHome(
        val key: String,
        val timestampMs: Long,
        val quickPicks: List<Song>,
        val sections: List<SmartFeedSection>
    )

    @Volatile
    private var cachedHome: CachedHome? = null
    private val apiSemaphore = Semaphore(2)
    private val stateLock = Any()
    private val recentlyShownQuickPicks = LinkedHashSet<String>()
    private var refreshCounter = 0

    // Word-boundary regex prevents false positives on legitimate titles like "Reaction", "Reverb", "Trailer"
    private val JUNK_REGEX = Regex(
        """\b(?:1\s*hour|10\s*hours?|24/7|slowed\s*(?:\+|&|and)?\s*reverb|sped\s*up|nightcore|bass\s*boosted|8d\s*audio|karaoke|guitar\s*tutorial|piano\s*tutorial|full\s*album\s*reaction|podcast\s*episode)\b""",
        RegexOption.IGNORE_CASE
    )

    private val VARIANT_WORD_REGEX = Regex(
        """\b(?:live|remix|lyric(?:s|\s+video)?)\b""",
        RegexOption.IGNORE_CASE
    )

    private val VARIANT_TAG_REGEX = Regex(
        """\s*[\(\[](?:official\s*(?:music\s*)?video|official\s*audio|lyric\s*video|lyrics?|audio|hd|4k|hq|mv|visuali[sz]er)[\)\]]""",
        RegexOption.IGNORE_CASE
    )

    private val DISCOVERY_QUERIES = listOf(
        "top hits 2026 official audio",
        "viral music hits official audio",
        "indie pop hits official audio",
        "feel good pop rock hits official audio",
        "chill r&b hits official audio",
        "global top songs official audio"
    )

    fun buildDaylistTitle(): Pair<String, String> {
        val bucket = TasteProfileStore.getCurrentTimeBucket()
        val topArtist = TasteProfileStore.getTimeBucketTopArtists(bucket, 1).firstOrNull()
            ?: TasteProfileStore.getTopArtists(1).firstOrNull()
        val topLang = TasteProfileStore.getTopLanguages(1).firstOrNull()
        val langTag = if (topLang != null && topLang != ScriptLanguage.LATIN) languageLabel(topLang) else null
        val prefix = when (bucket) {
            "MORNING" -> "Morning"
            "AFTERNOON" -> "Afternoon"
            "EVENING" -> "Evening"
            else -> "Late Night"
        }
        val vibe = listOfNotNull(langTag, topArtist).joinToString(" · ").ifBlank { "Fresh Mix" }
        return "$prefix Daylist" to vibe
    }

    fun clearCache() {
        cachedHome = null
    }

    fun normalizeTitle(title: String): String {
        return title
            .replace(VARIANT_TAG_REGEX, "")
            // Drop only the featured-artist credit, keeping any later "(Remix)"/"(Live)" marker.
            // \b stops "Left Behind" from being cut at the "ft" inside "Left".
            .replace(Regex("""[\(\[]\s*(?:ft|feat)\b\.?[^\)\]]*[\)\]]""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\b(?:ft|feat)\b\.?\s+(?:(?!\s[-–—]\s*(?:live|remix|acoustic|unplugged|slowed|instrumental|reprise|lo-?fi)\b)[^\(\[])*""", RegexOption.IGNORE_CASE), "")
            .lowercase()
            .replace(Regex("""[^\p{L}\p{N}\s]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    fun dedupKey(song: Song): String {
        val normTitle = normalizeTitle(song.title)
        val normArtist = TasteProfileStore.normalizeArtistKey(song.artist, song.title)
        return if (normTitle.isNotEmpty()) "$normArtist|$normTitle" else song.id
    }

    /**
     * Normalized authenticity score in [0.0..1.0], or -1.0 if hard-filtered spam.
     * Uses word-boundary spam detection and soft duration preference (does not penalize long classical/live works).
     */
    fun authenticityScore(song: Song): Double {
        if (JUNK_REGEX.containsMatchIn(song.title)) return -1.0
        if (song.durationSeconds in 1L..45L) return -0.5

        val durationScore = when {
            song.durationSeconds == 0L -> 0.65 // unknown duration (e.g., browse charts)
            song.durationSeconds in 110L..420L -> 1.0
            song.durationSeconds in 60L..109L || song.durationSeconds in 421L..900L -> 0.75
            else -> 0.55 // > 900s: soft score, never excluded
        }

        val lower = song.title.lowercase()
        val isStudioOfficial = song.artist.endsWith(" - Topic", ignoreCase = true) ||
            lower.contains("official audio") ||
            lower.contains("official music video")
        val isVariant = VARIANT_WORD_REGEX.containsMatchIn(song.title)

        val officialBonus = when {
            isStudioOfficial -> 0.25
            isVariant -> -0.10
            else -> 0.05
        }
        return (durationScore * 0.75 + officialBonus).coerceIn(0.0, 1.0)
    }

    /**
     * Ranks candidates with normalized [0..1] multi-task scoring + a decayed bandit,
     * deduplicates variants (preferring official/Topic versions), and applies feature-based MMR diversity.
     */
    fun rankAndDiversify(
        candidates: List<Song>,
        seedArtist: String? = null,
        maxPerArtist: Int = 2,
        limit: Int = 25,
        nowMs: Long = System.currentTimeMillis(),
        useGraphRank: Boolean = true,
        applyImpressionPenalty: Boolean = false,
        mode: RecMode = RecMode.QUICK_PICKS,
        graphBySong: Map<String, Double>? = null,
        sourceBySong: Map<String, String>? = null,
        scoreSink: MutableMap<String, Double>? = null
    ): List<Song> {
        val seenIds = HashSet<String>()
        val bestByDedupKey = LinkedHashMap<String, Pair<Song, Double>>()
        val featuresById = HashMap<String, SongFeatures>()
        val wildcardCandidates = LinkedHashMap<String, Pair<Song, Double>>()
        val likedIds = LibraryStore.liked.value.map { it.id }.toHashSet()
        val topLangs = TasteProfileStore.getTopLanguages(limit = 3, nowMs = nowMs).toHashSet()

        val normSeed = seedArtist?.let { TasteProfileStore.normalizeArtistKey(it) }.orEmpty()
        val intents = TasteProfileStore.getSearchIntents()
        val intentRegexes = intents.map { q -> Regex("\\b${Regex.escape(q)}\\b", RegexOption.IGNORE_CASE) }
        val intentTokens = intents.flatMap { it.lowercase().split(Regex("""\s+""")) }.filter { it.length >= 3 }.toSet()
        val intentLangHints = buildSet {
            if ("hindi" in intentTokens || "bollywood" in intentTokens) add(ScriptLanguage.DEVANAGARI)
            if ("tamil" in intentTokens) add(ScriptLanguage.TAMIL)
            if ("telugu" in intentTokens) add(ScriptLanguage.TELUGU)
            if ("bengali" in intentTokens || "bangla" in intentTokens) add(ScriptLanguage.BENGALI)
            if ("korean" in intentTokens || "kpop" in intentTokens) add(ScriptLanguage.HANGUL)
            if ("japanese" in intentTokens || "jpop" in intentTokens || "anime" in intentTokens) add(ScriptLanguage.KANA)
            if ("arabic" in intentTokens) add(ScriptLanguage.ARABIC)
            if ("punjabi" in intentTokens) add(ScriptLanguage.GURMUKHI)
        }
        val moodKeywords = setOf("sad", "chill", "lofi", "lo-fi", "workout", "gym", "party", "focus", "study", "sleep", "romantic", "love", "happy", "punjabi", "bhajan", "acoustic", "unplugged", "devotional", "rock", "pop", "rap", "hip", "jazz", "dance", "bhangra", "edm")
        val activeMoodHints = intentTokens.intersect(moodKeywords)
        val prevEnergy = TasteProfileStore.getLastCompletedEnergy()
        val explicitlyCalmSearch = activeMoodHints.any { it in setOf("sad", "chill", "lofi", "lo-fi", "sleep", "acoustic", "bhajan") }
        val explicitlyHighEnergySearch = activeMoodHints.any { it in setOf("party", "workout", "gym", "happy", "rock", "rap", "dance", "bhangra", "edm") }

        for ((idx, song) in candidates.withIndex()) {
            if (song.id.isBlank() || !seenIds.add(song.id)) continue
            if (TasteProfileStore.isBlockedTrack(song.id, nowMs)) continue

            val auth = authenticityScore(song)
            if (auth < 0.0) continue

            val feat = TasteProfileStore.extractFeatures(song)
            featuresById[song.id] = feat

            val graphNorm = graphBySong?.get(song.id)
                ?: if (useGraphRank) graphRank(idx, candidates.size) else 0.5
            val artistKey = feat.primaryArtist
            val sessionBoost = if (artistKey.isNotBlank()) TasteProfileStore.getSessionArtistBoost(artistKey) else 0.0
            val titleLower = song.title.lowercase()
            val literalIntent = intentRegexes.any { rx -> rx.containsMatchIn(song.artist) || rx.containsMatchIn(song.title) }
            val moodIntent = activeMoodHints.isNotEmpty() && activeMoodHints.any { kw -> titleLower.contains(kw) }
            val langIntent = feat.language in intentLangHints
            val intentBoost = when {
                literalIntent -> 0.08
                moodIntent && langIntent -> 0.08
                moodIntent || langIntent -> 0.04
                else -> 0.0
            }
            val affinity = if (artistKey.isNotBlank()) TasteProfileStore.getArtistAffinityNorm(artistKey, nowMs, browseId = song.artistBrowseId) else 0.5
            val interactions = if (artistKey.isNotBlank()) TasteProfileStore.getArtistInteractionCount(artistKey) else 0
            val q = TasteProfileStore.getTrackQuality(song.id, nowMs)
            val novelty = TasteProfileStore.getNovelty(song.id, auth, nowMs)
            val rawLang = TasteProfileStore.getTrackLanguageAffinity(song, feat.language, nowMs)
            val langNorm = (kotlin.math.tanh((rawLang - 4.0) / 10.0) * 0.5 + 0.5).coerceIn(0.0, 1.0)
            val trackModNorm = (TasteProfileStore.getTrackModifier(song.id, nowMs) / 10.0).coerceIn(-1.0, 0.3)
            val sameAsSeedPenalty = if (normSeed.isNotEmpty() && feat.normalizedArtist == normSeed) -0.15 else 0.0
            val rawTransition = if (seedArtist != null && artistKey.isNotBlank()) TasteProfileStore.getTransitionBoost(seedArtist, artistKey) else 0.0
            val transitionBoost = if (TasteProfileStore.isPrevTrackCompleted()) rawTransition * 1.25 else rawTransition * 0.5
            val cooldownPenalty = shortTermSkipPenalty(
                sessionBoost, TasteProfileStore.isArtistInSessionCooldown(feat.normalizedArtist, nowMs)
            )
            val freshnessBoost = if (auth >= 0.65) TasteProfileStore.getFreshnessBoost(song.id, nowMs) else 0.0
            val ignorePenalty = if (applyImpressionPenalty) TasteProfileStore.getIgnorePenalty(song.id, nowMs) else 0.0
            val fatigueMult = TasteProfileStore.getFatigueMultiplier(
                song.id, song.durationSeconds, nowMs, softenBurnout = mode.softenBurnout
            )
            val isLiked = song.id in likedIds
            val completes = TasteProfileStore.getTrackCompleteCount(song.id)
            val likeReplayNorm = when {
                isLiked && completes >= 2 -> 1.0
                isLiked -> 0.85
                completes >= 2 -> 0.75
                completes == 1 -> 0.60
                else -> 0.40
            }

            val terms = Terms(graphNorm, sessionBoost, affinity, q, auth, likeReplayNorm, langNorm)
            val exploreBonus = mode.exploreWeight * 0.25 * novelty
            val contextBonus = if (artistKey.isNotBlank()) TasteProfileStore.getContextBonus(artistKey, nowMs) else 0.0
            val candEnergy = TasteProfileStore.estimateEnergyHint(song)
            val isNight = TasteProfileStore.getCurrentTimeBucket() == "NIGHT"
            val loudToCalm = !explicitlyCalmSearch && prevEnergy >= 0.72 && candEnergy <= 0.30
            val calmToLoudNight = isNight && !explicitlyHighEnergySearch && prevEnergy <= 0.30 && candEnergy >= 0.72
            val whiplashPenalty = if (
                mode != RecMode.COMFORT &&
                (loudToCalm || calmToLoudNight)
            ) -0.12 else 0.0

            val modifiers = exploreBonus + contextBonus + intentBoost + trackModNorm + transitionBoost +
                sameAsSeedPenalty + cooldownPenalty + freshnessBoost + ignorePenalty + whiplashPenalty
            val score = finalScore(terms, mode.engageWeight, modifiers, fatigueMult)

            if (mode.wildcardPer10 > 0 && interactions <= 1 && auth >= 0.65 && (topLangs.isEmpty() || feat.language in topLangs ||
                    TasteProfileStore.detectScriptLanguage("${song.title} ${song.artist}") in topLangs)
            ) {
                val wScore = engageHead(terms) * 0.5 + novelty * 0.5
                val prevW = wildcardCandidates[song.id]
                if (prevW == null || wScore > prevW.second) {
                    wildcardCandidates[song.id] = song to wScore
                }
            }

            val dKey = dedupKey(song)
            val existing = bestByDedupKey[dKey]
            // Prefer higher score; on near-tie prefer official/Topic studio version
            if (existing == null || score > existing.second + 0.05 ||
                (kotlin.math.abs(score - existing.second) <= 0.05 && feat.isOfficialOrTopic && !(featuresById[existing.first.id]?.isOfficialOrTopic ?: false))
            ) {
                bestByDedupKey[dKey] = song to score
            }
        }

        // Best first, so ties and the backfill below follow score rather than input order
        val pool = bestByDedupKey.values.sortedByDescending { it.second }.toMutableList()
        pool.forEach { (s, score) -> scoreSink?.put(s.id, score) }
        val winnerIds = pool.map { it.first.id }.toHashSet()
        wildcardCandidates.keys.retainAll(winnerIds)
        val lo = pool.minOfOrNull { it.second } ?: 0.0
        val hi = pool.maxOfOrNull { it.second } ?: 0.0
        val mmrFeats = pool.associate { (s, _) ->
            val f = featuresById.getValue(s.id)
            s.id to Feat(
                artist = f.normalizedArtist,
                album = normAlbum(s.album),
                source = sourceBySong?.get(s.id),
                lang = f.language.name,
                energy = TasteProfileStore.estimateEnergyHint(s),
                duration = f.durationBucket.name
            )
        }
        val selected = mutableListOf<Song>()
        val artistCounts = HashMap<String, Int>()

        val wildcardQuota = if (limit >= 4 && mode.wildcardPer10 > 0) {
            ((limit * mode.wildcardPer10) / 10).coerceAtLeast(1).coerceAtMost(limit / 2)
        } else 0
        val mainLimit = (limit - wildcardQuota).coerceAtLeast(1)

        // Feature-based Maximal Marginal Relevance (MMR) on min-max normalized relevance
        while (selected.size < mainLimit && pool.isNotEmpty()) {
            var bestIdx = -1
            var bestMmr = Double.NEGATIVE_INFINITY

            for (i in pool.indices) {
                val (cand, score) = pool[i]
                val candFeat = mmrFeats.getValue(cand.id)
                val aKey = candFeat.artist.ifBlank { cand.id }
                if ((artistCounts[aKey] ?: 0) >= maxPerArtist) continue

                val maxSim = if (selected.isEmpty()) 0.0 else selected.maxOf { chosen ->
                    featureSimilarity(candFeat, mmrFeats.getValue(chosen.id))
                }
                val mmr = mode.mmrLambda * normalizeRelevance(score, lo, hi) - (1.0 - mode.mmrLambda) * maxSim
                if (mmr > bestMmr) {
                    bestMmr = mmr
                    bestIdx = i
                }
            }

            if (bestIdx < 0) break
            val chosen = pool.removeAt(bestIdx).first
            val aKey = mmrFeats.getValue(chosen.id).artist.ifBlank { chosen.id }
            selected.add(chosen)
            artistCounts[aKey] = (artistCounts[aKey] ?: 0) + 1
        }

        // Non-colliding wildcard selection from remaining pool (never placed at slot #1)
        val pickedWildcards = mutableListOf<Song>()
        if (wildcardQuota > 0 && wildcardCandidates.isNotEmpty()) {
            val selectedIds = selected.map { it.id }.toHashSet()
            val selectedDedupKeys = selected.map { dedupKey(it) }.toHashSet()
            val sortedWild = wildcardCandidates.values.sortedByDescending { it.second }
            for ((cand, _) in sortedWild) {
                if (pickedWildcards.size >= wildcardQuota) break
                val dKey = dedupKey(cand)
                if (cand.id in selectedIds || dKey in selectedDedupKeys) continue
                val aKey = (featuresById[cand.id]?.normalizedArtist ?: TasteProfileStore.normalizeArtistKey(cand.artist, cand.title)).ifBlank { cand.id }
                if ((artistCounts[aKey] ?: 0) >= maxPerArtist) continue
                pickedWildcards.add(cand)
                selectedIds.add(cand.id)
                selectedDedupKeys.add(dKey)
                artistCounts[aKey] = (artistCounts[aKey] ?: 0) + 1
                pool.removeAll { it.first.id == cand.id || dedupKey(it.first) == dKey }
            }
        }

        // Backfill from remaining MMR pool if wildcard quota wasn't fully met
        while (selected.size + pickedWildcards.size < limit && pool.isNotEmpty()) {
            val nextIdx = pool.indexOfFirst { (cand, _) ->
                val aKey = (featuresById[cand.id]?.normalizedArtist ?: TasteProfileStore.normalizeArtistKey(cand.artist, cand.title)).ifBlank { cand.id }
                (artistCounts[aKey] ?: 0) < maxPerArtist
            }
            if (nextIdx < 0) break
            val chosen = pool.removeAt(nextIdx).first
            val aKey = (featuresById[chosen.id]?.normalizedArtist ?: TasteProfileStore.normalizeArtistKey(chosen.artist, chosen.title)).ifBlank { chosen.id }
            selected.add(chosen)
            artistCounts[aKey] = (artistCounts[aKey] ?: 0) + 1
        }

        if (pickedWildcards.isEmpty()) return selected
        if (selected.isEmpty()) return pickedWildcards.take(limit)
        val result = selected.toMutableList()
        val step = (result.size / (pickedWildcards.size + 1)).coerceAtLeast(2)
        for ((idx, wc) in pickedWildcards.withIndex()) {
            val insertPos = ((idx + 1) * step + idx).coerceIn(1, result.size)
            result.add(insertPos, wc)
        }
        return result.take(limit)
    }

    /**
     * Opt-in 5-track Iso-Principle Mood Lift progression (Match -> Hold -> Bridge -> Lift -> Target).
     * Never drops below available non-blocked candidates and never duplicates song IDs or dedupKeys.
     */
    fun buildMoodLiftQueue(candidates: List<Song>, limit: Int = 5): List<Song> {
        val targets = listOf(0.25, 0.35, 0.50, 0.68, 0.85)
        val ranked = rankAndDiversify(candidates, maxPerArtist = 2, limit = (limit * 4).coerceAtLeast(20), mode = RecMode.COMFORT)
        if (ranked.isEmpty()) return emptyList()
        val chosen = mutableListOf<Song>()
        val usedIds = HashSet<String>()
        val usedDedup = HashSet<String>()
        val stepTargets = targets.take(limit)
        for (target in stepTargets) {
            val best = ranked
                .filter { it.id !in usedIds && dedupKey(it) !in usedDedup }
                .minByOrNull { kotlin.math.abs(TasteProfileStore.estimateEnergyHint(it) - target) }
                ?: break
            chosen.add(best)
            usedIds.add(best.id)
            usedDedup.add(dedupKey(best))
        }
        return chosen
    }

    /**
     * Multi-seed /next radio (with playlist continuation) + recent-play anti-loop + MMR ranking.
     */
    suspend fun buildSmartRadio(
        seedSong: Song,
        excludedIds: Set<String> = emptySet(),
        limit: Int = 25
    ): List<Song> = withContext(Dispatchers.IO) {
        val primary = apiSemaphore.withPermit {
            YouTubeExtractor.fetchSimilarSongs(seedSong.id, seedSong.artist, maxPages = 2)
        }
        val playlistSongs = LibraryStore.playlists.value.flatMap { it.songs }
        val seedEnergy = TasteProfileStore.estimateEnergyHint(seedSong)
        val extraSeed = (listOfNotNull(TasteProfileStore.getSessionAnchorSeed()) +
            TasteProfileStore.getTopSeedSongs(
                liked = (LibraryStore.liked.value + playlistSongs).distinctBy { it.id },
                history = LibraryStore.history.value,
                limit = 3
            )).firstOrNull {
            it.id != seedSong.id && kotlin.math.abs(TasteProfileStore.estimateEnergyHint(it) - seedEnergy) <= 0.35
        }

        val secondary = if (extraSeed != null && primary.size < 20) {
            runCatching {
                apiSemaphore.withPermit {
                    delay(120L)
                    YouTubeExtractor.fetchSimilarSongs(extraSeed.id, extraSeed.artist, maxPages = 1).take(10)
                }
            }.getOrDefault(emptyList())
        } else emptyList()

        val recentPlayed = LibraryStore.history.value.take(6).map { it.id }.toSet()
        val combined = (primary + secondary).filter {
            it.id != seedSong.id && !excludedIds.contains(it.id) && !recentPlayed.contains(it.id)
        }
        val ranked = rankAndDiversify(
            candidates = combined,
            seedArtist = seedSong.artist,
            maxPerArtist = 2,
            limit = limit,
            mode = RecMode.ENDLESS_RADIO
        )
        if (ranked.isNotEmpty()) ranked else primary.filter { it.id != seedSong.id && !excludedIds.contains(it.id) }.take(limit)
    }

    private fun languageQueryHint(lang: ScriptLanguage): String = when (lang) {
        ScriptLanguage.DEVANAGARI -> "hindi bollywood top songs official audio"
        ScriptLanguage.HANGUL -> "kpop top hits official audio"
        ScriptLanguage.KANA -> "jpop anime hits official audio"
        ScriptLanguage.ARABIC -> "arabic pop hits official audio"
        ScriptLanguage.TAMIL -> "tamil top hits official audio"
        ScriptLanguage.TELUGU -> "telugu top hits official audio"
        ScriptLanguage.BENGALI -> "bengali top songs official audio"
        ScriptLanguage.GURMUKHI -> "punjabi top songs official audio"
        ScriptLanguage.CJK -> "mandopop cantopop hits official audio"
        ScriptLanguage.CYRILLIC -> "russian pop hits official audio"
        else -> "top hits 2026 official audio"
    }

    private fun languageLabel(lang: ScriptLanguage): String = when (lang) {
        ScriptLanguage.DEVANAGARI -> "Hindi"
        ScriptLanguage.HANGUL -> "K-Pop"
        ScriptLanguage.KANA -> "J-Pop"
        ScriptLanguage.ARABIC -> "Arabic"
        ScriptLanguage.TAMIL -> "Tamil"
        ScriptLanguage.TELUGU -> "Telugu"
        ScriptLanguage.BENGALI -> "Bengali"
        ScriptLanguage.GURMUKHI -> "Punjabi"
        ScriptLanguage.CJK -> "Mandopop"
        ScriptLanguage.CYRILLIC -> "Eastern Pop"
        else -> "Global"
    }

    suspend fun loadPersonalizedHome(
        selectedMood: String?,
        forceRefresh: Boolean = false,
        mode: RecMode = RecMode.QUICK_PICKS
    ): Pair<List<Song>, List<SmartFeedSection>> = withContext(Dispatchers.IO) {
        val timeBucket = TasteProfileStore.getCurrentTimeBucket()
        val cacheKey = "${selectedMood ?: "__DEFAULT__"}|$timeBucket|v${TasteProfileStore.tasteVersion}|p${TasteProfileStore.pivotEpoch}|m${mode.name}"
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            val c = cachedHome
            if (c != null && c.key == cacheKey && (now - c.timestampMs) < CACHE_TTL_MS && c.quickPicks.isNotEmpty()) {
                return@withContext c.quickPicks to c.sections
            }
        }

        val (rotation, recentBlock) = synchronized(stateLock) {
            val rot = if (forceRefresh) ++refreshCounter else refreshCounter
            val block = if (forceRefresh) recentlyShownQuickPicks.toSet() else emptySet()
            rot to block
        }

        val liked = LibraryStore.liked.value
        val playlistSongs = LibraryStore.playlists.value.flatMap { it.songs }
        val history = LibraryStore.history.value
        val seedPool = TasteProfileStore.getTopSeedSongs((liked + playlistSongs).distinctBy { it.id }, history, limit = 8)
        val topArtists = TasteProfileStore.getTopArtists(limit = 4, nowMs = now)
        val topLangs = TasteProfileStore.getTopLanguages(limit = 2, nowMs = now)

        val (quickPicks, sections) = coroutineScope {
            val sessionAnchor = TasteProfileStore.getSessionAnchorSeed()
            val anchorSeed = if (sessionAnchor != null && rotation % 2 == 0) {
                sessionAnchor
            } else if (seedPool.isNotEmpty()) {
                seedPool[rotation % seedPool.size]
            } else sessionAnchor

            val pinnedArtists = TasteProfileStore.getColdStartArtists()
            val dynamicDiscovery = buildList {
                pinnedArtists.take(3).forEach { art -> add("$art official audio") }
                TasteProfileStore.getSearchIntents().take(2).forEach { q -> add("$q official audio") }
                topLangs.forEach { l -> add(languageQueryHint(l)) }
                topArtists.drop(1).forEach { art -> add("$art similar artists official audio") }
                addAll(DISCOVERY_QUERIES)
            }.distinct()

            // 1. Quick Picks (4-bucket exploration/exploitation + taste-aware mood blend)
            val qpDeferred = async {
                if (selectedMood != null) {
                    val moodQuery = "${selectedMood.lowercase()} top music hits official audio"
                    val moodPool = apiSemaphore.withPermit { YouTubeExtractor.searchSongs(moodQuery) }
                    val personalPool = if (anchorSeed != null) {
                        runCatching {
                            apiSemaphore.withPermit {
                                delay(130L)
                                YouTubeExtractor.fetchSimilarSongs(anchorSeed.id, anchorSeed.artist, maxPages = 1).take(10)
                            }
                        }.getOrDefault(emptyList())
                    } else emptyList()
                    val combined = (moodPool + personalPool).filter { !recentBlock.contains(it.id) }
                    val ranked = rankAndDiversify(combined, maxPerArtist = 1, limit = 20, nowMs = now, mode = mode)
                    if (ranked.isNotEmpty()) ranked else rankAndDiversify(moodPool, maxPerArtist = 1, limit = 20, nowMs = now, mode = mode)
                } else if (anchorSeed != null) {
                    val discoveryQuery = dynamicDiscovery[rotation % dynamicDiscovery.size]
                    val radioDeferred = async {
                        runCatching {
                            apiSemaphore.withPermit {
                                YouTubeExtractor.fetchSimilarSongs(anchorSeed.id, anchorSeed.artist, maxPages = 1)
                            }
                        }.getOrDefault(emptyList())
                    }
                    val discoveryDeferred = async {
                        runCatching {
                            if (pinnedArtists.isNotEmpty()) {
                                val sampled = List(minOf(2, pinnedArtists.size)) { i ->
                                    pinnedArtists[(rotation + i) % pinnedArtists.size]
                                }
                                val pools = sampled.map { art ->
                                    async {
                                        apiSemaphore.withPermit {
                                            delay(120L)
                                            YouTubeExtractor.searchSongs(art)
                                                .filter { TasteProfileStore.isColdStartArtist(it.artist) }
                                                .take(6)
                                        }
                                    }
                                }.map { it.await() }
                                val interleaved = mutableListOf<Song>()
                                val maxP = pools.maxOfOrNull { it.size } ?: 0
                                for (idx in 0 until maxP) {
                                    pools.forEach { pool -> pool.getOrNull(idx)?.let { interleaved.add(it) } }
                                }
                                if (interleaved.size >= 4) interleaved
                                else apiSemaphore.withPermit { delay(120L); YouTubeExtractor.searchSongs(discoveryQuery) }
                            } else {
                                apiSemaphore.withPermit {
                                    delay(140L)
                                    val browse = if (rotation % 3 == 1) YouTubeExtractor.fetchBrowseCharts() else emptyList()
                                    if (browse.size >= 8) browse else YouTubeExtractor.searchSongs(discoveryQuery)
                                }
                            }
                        }.getOrDefault(emptyList())
                    }

                    val radioTracks = rankAndDiversify(
                        candidates = radioDeferred.await().filter { !recentBlock.contains(it.id) },
                        seedArtist = anchorSeed.artist,
                        maxPerArtist = 1,
                        limit = 10,
                        nowMs = now,
                        mode = mode
                    )
                    val discoveryTracks = rankAndDiversify(
                        candidates = discoveryDeferred.await().filter { !recentBlock.contains(it.id) },
                        maxPerArtist = 1,
                        limit = 10,
                        nowMs = now,
                        mode = mode
                    )
                    val recentHistIds = history.take(6).map { it.id }.toSet()
                    val libraryGems = liked
                        .filter { !recentHistIds.contains(it.id) && !recentBlock.contains(it.id) && !TasteProfileStore.isBlockedTrack(it.id) }
                        .shuffled()
                        .take(3)

                    val blended = mutableListOf<Song>()
                    val maxLen = maxOf(radioTracks.size, discoveryTracks.size, libraryGems.size)
                    for (i in 0 until maxLen) {
                        radioTracks.getOrNull(i)?.let { blended.add(it) }
                        discoveryTracks.getOrNull(i)?.let { blended.add(it) }
                        if (i % 2 == 0) libraryGems.getOrNull(i / 2)?.let { blended.add(it) }
                    }
                    val graphBySong = HashMap<String, Double>()
                    val sourceBySong = HashMap<String, String>()
                    fun addSource(name: String, songs: List<Song>, rank: (Int) -> Double) {
                        songs.forEachIndexed { i, s ->
                            val g = rank(i)
                            val best = graphBySong[s.id]
                            if (best == null || g > best) {
                                graphBySong[s.id] = g
                                sourceBySong[s.id] = name
                            }
                        }
                    }
                    addSource("radio", radioTracks) { graphRank(it, radioTracks.size) }
                    addSource("discovery", discoveryTracks) { graphRank(it, discoveryTracks.size) }
                    addSource("library", libraryGems) { 0.5 }
                    val scores = HashMap<String, Double>()
                    val finalQp = rankAndDiversify(
                        blended, maxPerArtist = 1, limit = 20, nowMs = now, useGraphRank = false,
                        applyImpressionPenalty = true, mode = mode, graphBySong = graphBySong,
                        sourceBySong = sourceBySong, scoreSink = scores
                    )
                    if (finalQp.size >= 6) {
                        synchronized(stateLock) {
                            finalQp.forEach {
                                recentlyShownQuickPicks.remove(it.id)
                                recentlyShownQuickPicks.add(it.id)
                            }
                            val it = recentlyShownQuickPicks.iterator()
                            while (recentlyShownQuickPicks.size > 48 && it.hasNext()) {
                                it.next()
                                it.remove()
                            }
                        }
                        TasteProfileStore.logRecommendations(
                            finalQp.mapIndexed { slot, s ->
                                RecLog(
                                    list = "qp-$now", t = now, mode = mode.name, slot = slot,
                                    src = sourceBySong[s.id], song = s.id, score = scores[s.id]?.toFloat()
                                )
                            }
                        )
                        finalQp
                    } else {
                        rankAndDiversify(YouTubeExtractor.searchSongs(discoveryQuery), maxPerArtist = 1, limit = 20, nowMs = now, applyImpressionPenalty = true, mode = mode)
                    }
                } else {
                    val discoveryQuery = dynamicDiscovery[rotation % dynamicDiscovery.size]
                    val fresh = rankAndDiversify(
                        apiSemaphore.withPermit { YouTubeExtractor.searchSongs(discoveryQuery) }.filter { !recentBlock.contains(it.id) },
                        maxPerArtist = 1,
                        limit = 20,
                        nowMs = now,
                        mode = mode
                    )
                    if (fresh.isNotEmpty()) fresh else rankAndDiversify(YouTubeExtractor.searchSongs(discoveryQuery), maxPerArtist = 1, limit = 20, nowMs = now, applyImpressionPenalty = true, mode = mode)
                }
            }

            // 2. Personalized Shelves (with stable primary order & taste-aware mood support)
            val builtSections = mutableListOf<SmartFeedSection>()
            if (selectedMood == null) {
                // Rediscover (Forgotten Favorites)
                val recentIds = history.take(6).map { it.id }.toSet()
                val forgotten = TasteProfileStore.getRediscoverCandidates(
                    liked = liked,
                    excludedIds = recentIds,
                    nowMs = now,
                    limit = 12
                )
                if (forgotten.size >= 3) {
                    builtSections.add(
                        SmartFeedSection(
                            title = "Rediscover",
                            query = "",
                            songs = forgotten,
                            subtitle = "FORGOTTEN FAVORITES",
                            sourceTag = "rediscover"
                        )
                    )
                }

                // Dedicated "Your Chosen Artists" shelf (strictly songs by user's picked artists)
                val chosenArtistsTask = if (pinnedArtists.isNotEmpty()) {
                    async {
                        val picks = List(minOf(3, pinnedArtists.size)) { i ->
                            pinnedArtists[(rotation + i) % pinnedArtists.size]
                        }
                        val perArtistPools = picks.map { art ->
                            async {
                                runCatching {
                                    apiSemaphore.withPermit {
                                        delay(120L)
                                        YouTubeExtractor.searchSongs("$art official audio")
                                            .filter { s -> TasteProfileStore.matchesSongArtist(s, art) }
                                            .filter { !TasteProfileStore.isBlockedTrack(it.id) }
                                    }
                                }.getOrDefault(emptyList())
                            }
                        }.map { it.await() }

                        val interleaved = mutableListOf<Song>()
                        val maxLen = perArtistPools.maxOfOrNull { it.size } ?: 0
                        for (i in 0 until maxLen) {
                            perArtistPools.forEach { pool -> pool.getOrNull(i)?.let { interleaved.add(it) } }
                        }
                        val nonEmptyPools = perArtistPools.count { it.isNotEmpty() }.coerceAtLeast(1)
                        val perArtistCap = (32 / nonEmptyPools).coerceIn(8, 20)
                        val clean = rankAndDiversify(interleaved, maxPerArtist = perArtistCap, limit = 32, nowMs = now)
                        if (clean.isNotEmpty()) {
                            SmartFeedSection(
                                title = "Your Chosen Artists",
                                query = picks.first(),
                                songs = clean,
                                subtitle = "PICKED BY YOU",
                                sourceTag = "chosen_artists"
                            )
                        } else null
                    }
                } else null

                // Spotify-style Artist Mix (50% featured artist + 50% similar artists)
                val featuredArtist = topArtists.getOrNull(rotation % topArtists.size.coerceAtLeast(1))
                val artistTask = if (featuredArtist != null) {
                    async {
                        val ownRaw = apiSemaphore.withPermit { delay(130L); YouTubeExtractor.searchSongs("$featuredArtist official audio") }
                        val simRaw = apiSemaphore.withPermit { delay(130L); YouTubeExtractor.searchSongs("$featuredArtist similar artists official audio") }
                        val combined = mutableListOf<Song>()
                        val maxLen = maxOf(ownRaw.size, simRaw.size)
                        for (i in 0 until maxLen) {
                            ownRaw.getOrNull(i)?.let { combined.add(it) }
                            simRaw.getOrNull(i)?.let { combined.add(it) }
                        }
                        val clean = rankAndDiversify(combined, maxPerArtist = 3, limit = 18, nowMs = now, mode = RecMode.COMFORT)
                        if (clean.isNotEmpty()) {
                            SmartFeedSection(
                                title = "$featuredArtist Mix",
                                query = "$featuredArtist official audio",
                                songs = clean,
                                subtitle = "ARTIST MIX",
                                sourceTag = "artist_shelf"
                            )
                        } else null
                    }
                } else null

                // Language / Script Mix (auto-inferred from listening history)
                val dominantLang = topLangs.firstOrNull { it != ScriptLanguage.LATIN }
                val langTask = if (dominantLang != null) {
                    async {
                        val q = languageQueryHint(dominantLang)
                        val raw = apiSemaphore.withPermit { delay(140L); YouTubeExtractor.searchSongs(q) }
                        val clean = rankAndDiversify(raw, maxPerArtist = 2, limit = 18, nowMs = now, applyImpressionPenalty = true)
                        if (clean.isNotEmpty()) {
                            SmartFeedSection(
                                title = "${languageLabel(dominantLang)} Mix",
                                query = q,
                                songs = clean,
                                subtitle = "LANGUAGE MIX",
                                sourceTag = "language_shelf"
                            )
                        } else null
                    }
                } else null

                // Time-of-Day Mix derived from the user's own listening history at this hour
                val hourArtists = TasteProfileStore.getTimeBucketTopArtists(timeBucket, limit = 2, nowMs = now)
                val (todTitle, todQuery, todSub) = if (hourArtists.isNotEmpty()) {
                    val a = hourArtists.first()
                    when (timeBucket) {
                        "MORNING" -> Triple("Your Morning Mix", "$a morning songs official audio", "BASED ON YOUR MORNINGS")
                        "AFTERNOON" -> Triple("Your Afternoon Flow", "$a songs official audio", "BASED ON YOUR AFTERNOONS")
                        "EVENING" -> Triple("Your Evening Unwind", "$a chill songs official audio", "BASED ON YOUR EVENINGS")
                        else -> Triple("Your Late Night Mix", "$a late night songs official audio", "BASED ON YOUR NIGHTS")
                    }
                } else {
                    when (timeBucket) {
                        "MORNING" -> Triple("Morning Boost", "feel good acoustic pop morning songs", "MORNING VIBE")
                        "AFTERNOON" -> Triple("Afternoon Focus", "chill indie focus music", "DAYTIME FLOW")
                        "EVENING" -> Triple("Evening Unwind", "chill r&b acoustic evening music", "WIND DOWN")
                        else -> Triple("Late Night Vibes", "late night chill r&b synthwave", "AFTER HOURS")
                    }
                }
                val todTask = async {
                    val clean = rankAndDiversify(apiSemaphore.withPermit { delay(150L); YouTubeExtractor.searchSongs(todQuery) }, maxPerArtist = 2, limit = 18, nowMs = now, applyImpressionPenalty = true)
                    if (clean.isNotEmpty()) SmartFeedSection(todTitle, todQuery, clean, todSub, "time_of_day") else null
                }

                val moreLikeTask = if (anchorSeed != null) {
                    async {
                        runCatching {
                            val sim = apiSemaphore.withPermit {
                                delay(160L)
                                YouTubeExtractor.fetchSimilarSongs(anchorSeed.id, anchorSeed.artist, maxPages = 1)
                            }.filter { it.id != anchorSeed.id }
                            val clean = rankAndDiversify(sim, seedArtist = anchorSeed.artist, maxPerArtist = 2, limit = 16, nowMs = now, applyImpressionPenalty = true)
                            if (clean.size >= 4) {
                                SmartFeedSection(
                                    title = "More like ${anchorSeed.title.take(26)}",
                                    query = anchorSeed.title,
                                    songs = clean,
                                    subtitle = "BECAUSE YOU PLAYED",
                                    sourceTag = "more_like"
                                )
                            } else null
                        }.getOrNull()
                    }
                } else null

                val secondArtist = if (topArtists.size >= 2) topArtists[(rotation + 1) % topArtists.size] else null
                val secondArtistTask = if (secondArtist != null && secondArtist != featuredArtist) {
                    async {
                        runCatching {
                            val ownRaw = apiSemaphore.withPermit { delay(170L); YouTubeExtractor.searchSongs("$secondArtist official audio") }
                            val clean = rankAndDiversify(ownRaw, maxPerArtist = 3, limit = 18, nowMs = now, mode = RecMode.COMFORT)
                            if (clean.size >= 4) {
                                SmartFeedSection(
                                    title = "$secondArtist Mix",
                                    query = "$secondArtist official audio",
                                    songs = clean,
                                    subtitle = "ARTIST MIX",
                                    sourceTag = "artist_shelf_2"
                                )
                            } else null
                        }.getOrNull()
                    }
                } else null

                chosenArtistsTask?.await()?.let { builtSections.add(0, it) }
                moreLikeTask?.await()?.let { builtSections.add(it) }
                artistTask?.await()?.let { builtSections.add(it) }
                secondArtistTask?.await()?.let { builtSections.add(it) }
                langTask?.await()?.let { builtSections.add(it) }
                todTask.await()?.let { builtSections.add(it) }

                if (builtSections.size < 4) {
                    runCatching {
                        val charts = apiSemaphore.withPermit { YouTubeExtractor.fetchBrowseCharts() }
                        val clean = rankAndDiversify(charts, maxPerArtist = 2, limit = 18, nowMs = now, applyImpressionPenalty = true)
                        if (clean.size >= 4) {
                            builtSections.add(
                                SmartFeedSection(
                                    title = "Trending Now",
                                    query = "top hits official audio",
                                    songs = clean,
                                    subtitle = "CHARTS",
                                    sourceTag = "trending_charts"
                                )
                            )
                        }
                    }
                }
            } else {
                // Taste-aware Mood shelf: blend mood with user's top artist
                val moodArtist = topArtists.firstOrNull()
                if (moodArtist != null) {
                    val q = "$moodArtist ${selectedMood.lowercase()} songs official audio"
                    val raw = apiSemaphore.withPermit { delay(130L); YouTubeExtractor.searchSongs(q) }
                    val clean = rankAndDiversify(raw, maxPerArtist = 3, limit = 12, nowMs = now)
                    if (clean.isNotEmpty()) {
                        builtSections.add(
                            SmartFeedSection(
                                title = "$selectedMood · $moodArtist & Similar",
                                query = q,
                                songs = clean,
                                subtitle = "TASTE-AWARE MOOD",
                                sourceTag = "mood_chip"
                            )
                        )
                    }
                }
            }

            val qp = qpDeferred.await()
            qp to builtSections
        }

        if (quickPicks.isNotEmpty()) {
            cachedHome = CachedHome(cacheKey, now, quickPicks, sections)
        }
        quickPicks to sections
    }
}
