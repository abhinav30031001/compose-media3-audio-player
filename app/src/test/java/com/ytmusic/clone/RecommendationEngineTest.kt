package com.ytmusic.clone

import com.ytmusic.clone.data.local.ScriptLanguage
import com.ytmusic.clone.data.local.TasteProfileStore
import com.ytmusic.clone.data.model.Song
import com.ytmusic.clone.data.network.RecommendationEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RecommendationEngineTest {

    @Before
    fun setup() {
        TasteProfileStore.resetForTest()
    }

    private fun song(
        id: String,
        title: String,
        artist: String = "Artist $id",
        durationSec: Long = 210L
    ) = Song(id = id, title = title, artist = artist, durationSeconds = durationSec)

    @Test
    fun `primaryArtist regression table preserves names and splits only on delimiters`() {
        assertEquals("Taylor Swift", TasteProfileStore.primaryArtist("Taylor Swift"))
        assertEquals("Daft Punk", TasteProfileStore.primaryArtist("Daft Punk"))
        assertEquals("Alexandra", TasteProfileStore.primaryArtist("Alexandra"))
        assertEquals("Maxwell", TasteProfileStore.primaryArtist("Maxwell"))
        assertEquals("Drake", TasteProfileStore.primaryArtist("Drake x Future"))
        assertEquals("A", TasteProfileStore.primaryArtist("A, B & C"))
        assertEquals("Arijit Singh", TasteProfileStore.primaryArtist("Arijit Singh feat. Shreya Ghoshal"))
        assertEquals("Imagine Dragons", TasteProfileStore.primaryArtist("Imagine Dragons - Topic"))
    }

    @Test
    fun `playStart followed by early skip nets negative on artist affinity`() {
        val t0 = 1_700_000_000_000L
        val s = song("skip1", "Bad Track", "Skipped Artist", 200)
        TasteProfileStore.recordPlayStart(s, nowMs = t0)
        TasteProfileStore.recordPlaybackOutcome(s, positionMs = 12_000L, durationMs = 200_000L, nowMs = t0 + 12_000L)
        assertTrue(TasteProfileStore.getArtistAffinity("Skipped Artist", nowMs = t0 + 12_000L) < 0.0)
    }

    @Test
    fun `mid-track skip at 60s is penalized instead of ignored`() {
        val t0 = 1_700_000_000_000L
        val s = song("mid1", "Meh Track", "MidSkip Artist", 240)
        TasteProfileStore.recordPlayStart(s, nowMs = t0)
        TasteProfileStore.recordPlaybackOutcome(s, positionMs = 60_000L, durationMs = 240_000L, nowMs = t0 + 60_000L)
        assertTrue(TasteProfileStore.getArtistAffinity("MidSkip Artist", nowMs = t0 + 60_000L) < 0.0)
    }

    @Test
    fun `decay-then-add decays old score before adding new delta`() {
        val t0 = 1_700_000_000_000L
        val s = song("d1", "Track", "Decay Artist", 200)
        TasteProfileStore.recordLike(s, liked = true, nowMs = t0) // +4.0
        val twentyOneDaysMs = 21L * 24L * 60L * 60L * 1000L
        // After 1 like half-life (21d), old 4.0 decays to ~2.0; adding another +4.0 gives ~6.0,
        // and 2 interactions in the same time bucket apply the 1.15x bucketBoost -> ~6.90 (not 9.20)
        TasteProfileStore.recordLike(s, liked = true, nowMs = t0 + twentyOneDaysMs)
        val after = TasteProfileStore.getArtistAffinity("Decay Artist", nowMs = t0 + twentyOneDaysMs)
        assertTrue("Expected ~6.9 after decay-then-add with 1.15x bucketBoost, got $after", after in 6.5..7.3)
    }

    @Test
    fun `bandit penalizes skipped arms below unseen arms and rewards completed arms`() {
        val t0 = 1_700_000_000_000L
        val skipped = song("sk", "Skip", "Bad Arm", 200)
        val good = song("gd", "Good", "Good Arm", 200)
        repeat(3) { i ->
            TasteProfileStore.recordPlaybackOutcome(skipped, 10_000L, 200_000L, nowMs = t0 + i * 1000L)
            TasteProfileStore.recordPlaybackOutcome(good, 190_000L, 200_000L, nowMs = t0 + i * 1000L)
        }
        val badScore = TasteProfileStore.getArmBanditScore("Bad Arm")
        val unseenScore = TasteProfileStore.getArmBanditScore("Unseen Arm")
        val goodScore = TasteProfileStore.getArmBanditScore("Good Arm")
        assertTrue("Expected bad($badScore) < unseen($unseenScore)", badScore < unseenScore)
        assertTrue("Expected bad($badScore) < good($goodScore)", badScore < goodScore)
    }

    @Test
    fun `word-boundary junk filter avoids false positives and allows long legitimate tracks`() {
        assertTrue(RecommendationEngine.authenticityScore(song("1", "Lofi Beats 1 Hour", durationSec = 3600)) < 0.0)
        assertTrue(RecommendationEngine.authenticityScore(song("2", "Track (Slowed + Reverb)", durationSec = 240)) < 0.0)
        assertTrue(RecommendationEngine.authenticityScore(song("3", "Chain Reaction", durationSec = 210)) > 0.0)
        assertTrue(RecommendationEngine.authenticityScore(song("4", "Reverb Nation Anthem", durationSec = 220)) > 0.0)
        assertTrue(RecommendationEngine.authenticityScore(song("5", "Mahler Symphony No 5", durationSec = 1400)) > 0.0)
    }

    @Test
    fun `detectScriptLanguage identifies non-Latin scripts accurately`() {
        assertEquals(ScriptLanguage.DEVANAGARI, TasteProfileStore.detectScriptLanguage("तुम ही हो - Arijit Singh"))
        assertEquals(ScriptLanguage.HANGUL, TasteProfileStore.detectScriptLanguage("봄날 - BTS"))
        assertEquals(ScriptLanguage.KANA, TasteProfileStore.detectScriptLanguage("夜に駆ける - YOASOBI"))
        assertEquals(ScriptLanguage.LATIN, TasteProfileStore.detectScriptLanguage("Blinding Lights - The Weeknd"))
    }

    @Test
    fun `rankAndDiversify deduplicates variants preferring official and enforces MMR diversity`() {
        val candidates = listOf(
            song("a_plain", "Hit Song", "Taylor Swift", 220),
            song("a_off", "Hit Song (Official Audio)", "Taylor Swift - Topic", 210),
            song("a2", "Second Song", "Taylor Swift", 200),
            song("a3", "Third Song", "Taylor Swift", 195),
            song("b1", "Other Track", "Daft Punk", 205),
            song("c1", "Fresh Track", "Maxwell", 220),
            song("spam", "Hit Song 10 Hours", "Spammer", 36000)
        )
        val ranked = RecommendationEngine.rankAndDiversify(candidates, maxPerArtist = 2, limit = 10)
        assertTrue(ranked.none { it.id == "spam" })
        assertTrue(ranked.any { it.id == "a_off" })
        assertTrue(ranked.none { it.id == "a_plain" })
        assertEquals(2, ranked.count { TasteProfileStore.primaryArtist(it.artist) == "Taylor Swift" })
    }

    @Test
    fun `offline replay harness scores preferred tracks above skipped tracks`() {
        val t0 = 1_700_000_000_000L
        // Synthetic listening history: user loves Arijit Singh & Daft Punk, skips Noise Artist
        val likedSeed = song("h1", "Tum Hi Ho", "Arijit Singh", 260)
        val likedSeed2 = song("h2", "Instant Crush", "Daft Punk", 337)
        val hatedSeed = song("h3", "Annoying Noise", "Noise Artist", 180)
        TasteProfileStore.recordLike(likedSeed, true, nowMs = t0)
        TasteProfileStore.recordPlaybackOutcome(likedSeed, 250_000L, 260_000L, nowMs = t0 + 1000L)
        TasteProfileStore.recordPlaybackOutcome(likedSeed2, 320_000L, 337_000L, nowMs = t0 + 2000L)
        repeat(2) {
            TasteProfileStore.recordPlaybackOutcome(hatedSeed, 8_000L, 180_000L, nowMs = t0 + 3000L)
        }

        // Candidate pool with 2 ground-truth positives, 2 neutral, 2 negatives
        val positives = setOf("p1", "p2")
        val negatives = setOf("n1", "n2")
        val pool = listOf(
            song("n1", "Noise Two", "Noise Artist", 190),
            song("u1", "Neutral One", "Indigo", 200),
            song("p1", "Kesariya", "Arijit Singh", 268),
            song("n2", "Noise Three", "Noise Artist", 200),
            song("u2", "Neutral Two", "Solstice", 215),
            song("p2", "Get Lucky", "Daft Punk", 248)
        )

        val ranked = RecommendationEngine.rankAndDiversify(pool, maxPerArtist = 2, limit = 6, nowMs = t0 + 5000L)
        val top3Ids = ranked.take(3).map { it.id }.toSet()
        val hitsAt3 = positives.count { top3Ids.contains(it) }
        val negInTop3 = negatives.count { top3Ids.contains(it) }
        assertEquals("Both positive tracks should rank in Top 3", 2, hitsAt3)
        assertEquals("Zero skipped-artist tracks should appear in Top 3", 0, negInTop3)
    }

    @Test
    fun `co-listen transition graph boosts artists that follow seed artist`() {
        val t0 = 1_700_000_000_000L
        val seed = song("s1", "Track A", "Artist Alpha", 200)
        val nextGood = song("s2", "Track B", "Artist Beta", 200)
        repeat(2) { i ->
            TasteProfileStore.recordPlaybackOutcome(seed, 190_000L, 200_000L, nowMs = t0 + i * 5000L)
            TasteProfileStore.recordPlaybackOutcome(nextGood, 190_000L, 200_000L, nowMs = t0 + i * 5000L + 1000L)
        }
        assertTrue(TasteProfileStore.getTransitionBoost("Artist Alpha", "Artist Beta") > 0.0)
        val (dayTitle, _) = RecommendationEngine.buildDaylistTitle()
        assertTrue(dayTitle.contains("Daylist"))
    }

    @Test
    fun `chosen cold-start artists boost affinity and match collaborations`() {
        val t0 = 1_700_000_000_000L
        TasteProfileStore.setColdStartPriors(emptyList(), listOf("Diljit Dosanjh", "Arijit Singh"), nowMs = t0)
        assertTrue(TasteProfileStore.getArtistAffinity("Diljit Dosanjh", t0) > 5.0)
        // Unplayed pick: 0.5 + 0.5 * tanh(6 / 25)
        assertEquals(0.6177, TasteProfileStore.getArtistAffinityNorm("Diljit Dosanjh", t0), 1e-3)
        assertEquals(0.5, TasteProfileStore.getArtistAffinityNorm("Random Unknown Singer", t0), 1e-9)
        assertTrue(TasteProfileStore.isColdStartArtist("Diljit Dosanjh & Sia"))
        assertFalse(TasteProfileStore.isColdStartArtist("Random Unknown Singer"))
        assertFalse(TasteProfileStore.matchesSongArtist(song("f1", "Back to the Future", "Huey Lewis"), "Future"))
        assertTrue(TasteProfileStore.matchesSongArtist(song("f2", "Kesariya (feat. Arijit Singh)", "Pritam"), "Arijit Singh"))

        val picked = song("c1", "Lover", "Diljit Dosanjh", 200)
        val other = song("o1", "Other Song", "Random Unknown Singer", 200)
        // Use a realistic 10-track candidate window so the adjacent graph delta (~0.017) doesn't mask cold-start affinity (~0.026)
        val fillers = (1..8).map { i -> song("f_$i", "Filler $i", "Filler Artist $i", 200) }
        val ranked = RecommendationEngine.rankAndDiversify(listOf(other, picked) + fillers, maxPerArtist = 2, limit = 10, nowMs = t0)
        assertTrue("Expected cold-start artist c1 to rank ahead of adjacent unknown o1",
            ranked.indexOfFirst { it.id == "c1" } < ranked.indexOfFirst { it.id == "o1" })
    }

    @Test
    fun `normalizeTitle preserves dash-separated variant after feat`() {
        val studio = RecommendationEngine.normalizeTitle("Song Name feat. Guest")
        val live = RecommendationEngine.normalizeTitle("Song Name feat. Guest - Live")
        assertNotEquals(studio, live)
    }

    @Test
    fun `normalizeTitle preserves slowed instrumental reprise and lofi after feat`() {
        val studio = RecommendationEngine.normalizeTitle("Night Drive feat. Guest")
        assertNotEquals(studio, RecommendationEngine.normalizeTitle("Night Drive feat. Guest - Slowed"))
        assertNotEquals(studio, RecommendationEngine.normalizeTitle("Night Drive feat. Guest - Instrumental"))
        assertNotEquals(studio, RecommendationEngine.normalizeTitle("Night Drive feat. Guest - Reprise"))
        assertNotEquals(studio, RecommendationEngine.normalizeTitle("Night Drive feat. Guest - Lo-Fi"))
        assertNotEquals(studio, RecommendationEngine.normalizeTitle("Night Drive (Slowed + Reverb)"))
    }
}
