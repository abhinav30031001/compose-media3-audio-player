package com.ytmusic.clone.data.local

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Pure JVM scoring math: no Android imports, no clock reads, no shared state.
 * All constants are starting points, not calibrated values.
 */

const val DAY_MS: Long = 86_400_000L
const val ARM_HALF_LIFE_MS: Long = 45L * DAY_MS
const val PICKED_PRIOR_HALF_LIFE_MS: Long = 30L * DAY_MS
const val PICKED_PRIOR = 6.0

fun decay(ageMs: Long, halfLifeMs: Long): Double =
    2.0.pow(-max(0L, ageMs).toDouble() / halfLifeMs)

// ---------- Affinity ----------

fun pickedPrior(pickedAtMs: Long?, now: Long): Double =
    if (pickedAtMs == null) 0.0 else PICKED_PRIOR * decay(now - pickedAtMs, PICKED_PRIOR_HALF_LIFE_MS)

fun affinityNorm(behaviour: Double, bucketBoost: Double, prior: Double, interactions: Double): Double {
    val boosted = if (behaviour > 0) behaviour * bucketBoost else behaviour
    val confidence = (interactions / 3.0).coerceIn(0.0, 1.0)
    val x = (prior + boosted * confidence).coerceAtLeast(-15.0)
    return 0.5 + 0.5 * tanh(x / 25.0)
}

// ---------- Playback reward ----------

fun reward(c: Double): Double = when {
    c <= 0.20 -> 0.0
    c < 0.50 -> (c - 0.20) / 0.60
    c < 0.75 -> 0.5 + (c - 0.50) * 2.0
    else -> 1.0
}

fun signedDelta(r: Double): Double = (if (r >= 0.5) 2.5 else 2.2) * (2 * r - 1)

/** Ramps negative evidence in between 5 s and 10 s so accidental taps leave no residue. */
fun gate(r: Double, listenedMs: Long): Double =
    if (r >= 0.5) 1.0 else ((listenedMs - 5_000) / 5_000.0).coerceIn(0.0, 1.0)

data class Outcome(
    val completion: Double,
    val r: Double,
    val m: Double,
    val delta: Double,
    val durationPrefDelta: Double,
    /** >= 75% listened. */
    val completed: Boolean,
    /** < 50% listened and at least 5 s: counts toward skip counters and the skip streak. */
    val skipped: Boolean,
    /** < 20% listened and at least 5 s: blocks the nostalgia bounce. */
    val earlySkip: Boolean
)

fun evaluateOutcome(
    listenedMs: Long,
    durationMs: Long,
    sleepTimerActive: Boolean,
    sessionTrackIndex: Int,
    isReplay: Boolean
): Outcome? {
    if (durationMs <= 10_000L) return null
    val c = (listenedMs.toDouble() / durationMs).coerceIn(0.0, 1.0)
    val r = reward(c)
    var m = gate(r, listenedMs) * (if (sleepTimerActive) 0.5 else 1.0)
    if (sessionTrackIndex < 2 && r < 0.5) m *= 0.5
    val replayBonus =
        if (isReplay && !sleepTimerActive) 0.5 * ((c - 0.75) / 0.15).coerceIn(0.0, 1.0) else 0.0
    val durationPrefDelta = (if (r >= 0.5) 0.6 else 0.3) * m * (2 * r - 1)
    val longEnough = listenedMs >= 5_000L
    return Outcome(
        completion = c,
        r = r,
        m = m,
        delta = signedDelta(r) * m + replayBonus,
        durationPrefDelta = durationPrefDelta,
        completed = c >= 0.75,
        skipped = c < 0.50 && longEnough,
        earlySkip = c < 0.20 && longEnough
    )
}

// ---------- Decayed Beta(1,1) bandit ----------

data class Arm(val wins: Double, val losses: Double, val lastMs: Long) {
    private fun d(now: Long) = decay(now - lastMs, ARM_HALF_LIFE_MS)

    fun update(r: Double, m: Double, now: Long): Arm =
        if (m <= 0.0) this
        else Arm(wins * d(now) + m * r, losses * d(now) + m * (1 - r), max(lastMs, now))

    fun q(now: Long): Double = (wins * d(now) + 1) / ((wins + losses) * d(now) + 2)

    fun rejected(now: Long): Boolean = losses * d(now) >= 1.5 && losses > wins
}

fun seedArm(
    bWins: Double?,
    bLosses: Double?,
    bLastMs: Long?,
    completes: Int,
    skips: Int,
    lastPlayMs: Long?,
    now: Long
): Arm {
    if (bWins != null && bLosses != null) return Arm(bWins, bLosses, bLastMs ?: now)
    val n = completes + skips
    val k = if (n > 10) 10.0 / n else 1.0
    return Arm(completes * k, skips * k, lastPlayMs?.takeIf { it > 0L } ?: now)
}

fun novelty(plays: Int, impressions: Int, arm: Arm, auth: Double, now: Long): Double =
    if (plays >= 3 || auth < 0.65 || arm.rejected(now)) 0.0
    else 1.0 / sqrt(1.0 + plays + 0.25 * min(impressions, 8))

// ---------- Ranking ----------

data class Terms(
    val graph: Double,
    val sessionBoost: Double,
    val affinity: Double,
    val q: Double,
    val auth: Double,
    val likeReplay: Double,
    val lang: Double
)

fun engageHead(t: Terms): Double {
    val session = ((max(t.sessionBoost, 0.0) + 6.0) / 11.0).coerceIn(0.0, 1.0)
    return (0.30 * t.graph + 0.25 * session + 0.20 * t.affinity + 0.15 * t.q + 0.10 * t.auth)
        .coerceIn(0.0, 1.0)
}

fun satisfyHead(t: Terms): Double =
    (0.25 * t.likeReplay + 0.25 * t.q + 0.25 * t.affinity + 0.15 * t.lang + 0.10 * t.auth)
        .coerceIn(0.0, 1.0)

/** The single short-term artist signal: cooldown if active, otherwise a lighter penalty for recent skips. */
fun shortTermSkipPenalty(sessionBoost: Double, coolingDown: Boolean): Double =
    if (coolingDown) -0.25 else 0.15 * (sessionBoost / 6.0).coerceIn(-1.0, 0.0)

fun clampModifiers(sum: Double): Double = sum.coerceIn(-0.35, 0.20)

fun finalScore(t: Terms, engageWeight: Double, modifiers: Double, fatigue: Double): Double {
    val base = engageWeight * engageHead(t) + (1 - engageWeight) * satisfyHead(t) + clampModifiers(modifiers)
    return if (base >= 0) base * fatigue else base
}

fun graphRank(index: Int, size: Int): Double =
    if (size <= 0) 0.5 else ((size - index).toDouble() / size).coerceIn(0.0, 1.0)

fun normalizeRelevance(score: Double, lo: Double, hi: Double): Double =
    if (hi - lo < 1e-9) 1.0 else (score - lo) / (hi - lo)

// ---------- MMR ----------

data class Feat(
    val artist: String,
    val album: String?,
    val source: String?,
    val lang: String,
    val energy: Double?,
    val duration: String
)

private val SPACES = Regex("\\s+")
private val PLACEHOLDER_ALBUMS = setOf("unknown", "unknown album", "single", "youtube", "youtube music")

fun normAlbum(album: String?): String? =
    album?.trim()?.lowercase()?.replace(SPACES, " ")
        ?.takeUnless { it.isBlank() || it in PLACEHOLDER_ALBUMS }

fun featureSimilarity(a: Feat, b: Feat): Double {
    var s = 0.0
    if (a.artist.isNotEmpty() && a.artist == b.artist) s += 0.35
    val sameAlbum = a.album != null && a.album == b.album
    if (sameAlbum) s += 0.25
    if (a.source != null && a.source == b.source) s += 0.15
    if (a.lang == b.lang) s += 0.10
    if (a.energy != null && b.energy != null) {
        s += 0.13 * (1 - abs(a.energy - b.energy) / 0.5).coerceIn(0.0, 1.0)
    }
    if (a.duration == b.duration) s += 0.02
    return if (sameAlbum) max(s, 0.8) else s
}

// ---------- Language ----------

enum class LangSource(val bit: Int, val weight: Double) {
    GURMUKHI(1, 3.0),
    DEVANAGARI(2, 2.0),
    ARABIC(4, 2.0),
    INTENT(8, 2.0),
    TAG(16, 1.5)
}

fun artistLang(evidence: Map<String, Double>?): String? {
    val top = evidence?.maxByOrNull { it.value } ?: return null
    return top.key.takeIf { top.value >= 3.0 && top.value / evidence.values.sum() >= 0.6 }
}

private val LANG_TAG = Regex(
    """[(\[|]\s*(hindi|punjabi|urdu)\b|\b(hindi|punjabi|urdu)\s+songs?\b""",
    RegexOption.IGNORE_CASE
)

fun titleTagLang(title: String): String? {
    val match = LANG_TAG.find(title) ?: return null
    return when (match.groupValues.drop(1).first { it.isNotEmpty() }.lowercase()) {
        "hindi" -> "hi"
        "punjabi" -> "pa"
        else -> "ur"
    }
}

fun scriptCode(script: ScriptLanguage): String? = when (script) {
    ScriptLanguage.GURMUKHI -> "pa"
    ScriptLanguage.DEVANAGARI -> "hi"
    ScriptLanguage.ARABIC -> "ur"
    else -> null
}

/** "ur" is deliberately unmapped: a romanized Urdu song must not turn into an Arabic-language one. */
fun codeScript(code: String?): ScriptLanguage? = when (code) {
    "hi" -> ScriptLanguage.DEVANAGARI
    "pa" -> ScriptLanguage.GURMUKHI
    else -> null
}

fun langAffinity(code: String, scriptKey: String, outcomes: Int, get: (String) -> Double): Double {
    if (code == scriptKey) return get(code)
    val k = min(1.0, outcomes / 5.0)
    return k * get(code) + (1 - k) * get(scriptKey)
}

// ---------- Artist names ----------

val NAME_ALIASES: Map<String, String> = mapOf(
    "mohd rafi" to "mohammed rafi",
    "mohd. rafi" to "mohammed rafi",
    "mohammad rafi" to "mohammed rafi",
    "muhammad rafi" to "mohammed rafi",
    "vishal and shekhar" to "vishal & shekhar",
    "vishal-shekhar" to "vishal & shekhar",
    "salim-sulaiman" to "salim & sulaiman",
    "salim and sulaiman" to "salim & sulaiman",
    "ajay-atul" to "ajay & atul",
    "sachet-parampara" to "sachet & parampara",
    "jatin-lalit" to "jatin & lalit",
    "jatin and lalit" to "jatin & lalit",
    "shankar-ehsaan-loy" to "shankar ehsaan loy",
    "shankar & ehsaan & loy" to "shankar ehsaan loy",
    "shankar ehsaan & loy" to "shankar ehsaan loy",
    "shankar ehsaan and loy" to "shankar ehsaan loy",
    "shankar, ehsaan, loy" to "shankar ehsaan loy",
    "shankar, ehsaan & loy" to "shankar ehsaan loy",
    "simon and garfunkel" to "simon & garfunkel"
)

fun canonical(key: String): String = NAME_ALIASES[key] ?: key

fun keysFor(canon: String): List<String> =
    listOf(canon) + NAME_ALIASES.filterValues { it == canon }.keys

internal val ARTIST_SPLIT_REGEX = Regex(
    """(?:\s*,\s*|\s+&\s+|\s+[x×]\s+|\s+•\s+|\s+(?:feat\.?|ft\.?|with|vs\.?)\s+|\s*/\s*)""",
    RegexOption.IGNORE_CASE
)

private fun duo(pattern: String) =
    Regex("(?<![\\p{L}])(?:$pattern)(?![\\p{L}])", RegexOption.IGNORE_CASE)

private val PROTECTED = listOf(
    duo("""simon\s*(&|and)\s*garfunkel"""),
    duo("""vishal\s*(&|and)\s*shekhar"""),
    duo("""salim\s*(&|and)\s*sulaiman"""),
    duo("""ajay\s*(&|and)\s*atul"""),
    duo("""sachet\s*(&|and)\s*parampara"""),
    duo("""jatin\s*(&|and)\s*lalit"""),
    duo("""shankar\s*,?\s*ehsaan\s*(,|&|and)?\s*loy""")
)

private val HELD_SLOT = Regex("\u0001(\\d+)\u0001")

fun splitArtists(raw: String, splitter: Regex = ARTIST_SPLIT_REGEX): List<String> {
    val held = mutableListOf<String>()
    var masked = raw
    for (p in PROTECTED) {
        masked = p.replace(masked) { held.add(it.value); "\u0001${held.lastIndex}\u0001" }
    }
    return masked.split(splitter)
        .map { part -> HELD_SLOT.replace(part) { held[it.groupValues[1].toInt()] }.trim() }
        .filter { it.isNotEmpty() }
}
