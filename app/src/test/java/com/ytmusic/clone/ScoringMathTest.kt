package com.ytmusic.clone

import com.ytmusic.clone.data.local.*
import com.ytmusic.clone.data.model.Song
import com.ytmusic.clone.data.network.RecommendationEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ScoringMathTest {

    private val now = 1_700_000_000_000L

    @Before
    fun setup() = TasteProfileStore.resetForTest()

    private fun song(id: String, title: String = "Track $id", artist: String = "Artist $id") =
        Song(id = id, title = title, artist = artist, durationSeconds = 200)

    private fun play(s: Song, listenedMs: Long, at: Long) =
        TasteProfileStore.recordPlaybackOutcome(s, listenedMs, 200_000L, nowMs = at)

    @Test
    fun `affinityNorm is monotone and continuous across zero`() {
        var prev = affinityNorm(-50.0, 1.15, 0.0, 3.0)
        for (i in -4999..5000) {
            val x = affinityNorm(i / 100.0, 1.15, 0.0, 3.0)
            assertTrue(x >= prev)
            assertTrue(x - prev < 0.001)
            prev = x
        }
    }

    @Test
    fun `reward is monotone and continuous`() {
        var prev = reward(0.0)
        for (i in 1..1000) {
            val x = reward(i / 1000.0)
            assertTrue(x >= prev && x - prev <= 0.0021)
            prev = x
        }
    }

    @Test
    fun `quality never falls on completion or rises on skip`() {
        for (w in 0..20) for (l in 0..20) {
            val a = Arm(w.toDouble(), l.toDouble(), now)
            assertTrue(a.update(1.0, 1.0, now).q(now) >= a.q(now))
            assertTrue(a.update(0.0, 1.0, now).q(now) <= a.q(now))
        }
    }

    @Test
    fun `novelty needs two skips to reject and recovers after 20 days`() {
        assertTrue(novelty(1, 0, Arm(0.0, 1.0, now), 1.0, now) > 0.0)
        assertEquals(0.0, novelty(2, 0, Arm(0.0, 2.0, now), 1.0, now), 0.0)
        assertTrue(novelty(2, 0, Arm(0.0, 2.0, now - 20 * DAY_MS), 1.0, now) > 0.0)
        assertEquals(0.0, novelty(3, 0, Arm(3.0, 0.0, now), 1.0, now), 0.0)
    }

    @Test
    fun `accidental tap carries no evidence`() {
        assertEquals(0.0, evaluateOutcome(4_999L, 200_000L, false, 5, false)!!.m, 0.0)
        assertEquals(1.0, evaluateOutcome(10_000L, 200_000L, false, 5, false)!!.m, 0.0)
    }

    @Test
    fun `recordPlayStart leaves affinities unchanged`() {
        val lang = TasteProfileStore.getLanguageAffinity(ScriptLanguage.LATIN, now)
        TasteProfileStore.recordPlayStart(song("a"), nowMs = now)
        assertEquals(0.0, TasteProfileStore.getArtistAffinity("Artist a", now), 0.0)
        assertEquals(lang, TasteProfileStore.getLanguageAffinity(ScriptLanguage.LATIN, now), 0.0)
    }

    @Test
    fun `newer early skip blocks the nostalgia bounce`() {
        val loved = song("n")
        play(loved, 190_000L, now - 40 * DAY_MS)
        play(loved, 190_000L, now - 39 * DAY_MS)
        assertEquals(1.10, TasteProfileStore.getFatigueMultiplier("n", 200, now), 1e-9)
        play(loved, 12_000L, now - 25 * DAY_MS)
        assertTrue(TasteProfileStore.getFatigueMultiplier("n", 200, now) <= 1.0)
    }

    @Test
    fun `short-term skip penalty is graded and replaced by cooldown`() {
        assertEquals(0.0, shortTermSkipPenalty(3.0, false), 0.0)
        assertEquals(-0.0875, shortTermSkipPenalty(-3.5, false), 1e-9)
        assertEquals(-0.15, shortTermSkipPenalty(-6.0, false), 1e-9)
        assertEquals(-0.25, shortTermSkipPenalty(-6.0, true), 0.0)
    }

    @Test
    fun `modifiers are clamped`() {
        val t = Terms(0.5, 0.0, 0.5, 0.5, 0.5, 0.5, 0.5)
        val base = finalScore(t, 0.5, 0.0, 1.0)
        assertEquals(base - 0.35, finalScore(t, 0.5, -5.0, 1.0), 1e-9)
        assertEquals(base + 0.20, finalScore(t, 0.5, 5.0, 1.0), 1e-9)
    }

    @Test
    fun `dedupKey keeps distinct versions and collapses upload tags`() {
        fun key(title: String) = RecommendationEngine.dedupKey(song("x", title, "Band"))
        assertNotEquals(key("Song"), key("Song (Remix)"))
        assertNotEquals(key("Song"), key("Song (Live)"))
        assertNotEquals(key("Song"), key("Song (feat. Guest) [Remix]"))
        assertEquals(key("Song"), key("Song (Official Audio)"))
        assertEquals(key("Song"), key("Song ft. Guest"))
        assertNotEquals(key("Left Behind"), key("Le"))
    }

    @Test
    fun `duos stay whole and collaborations still split`() {
        assertEquals("Vishal & Shekhar", TasteProfileStore.primaryArtist("Vishal & Shekhar"))
        assertEquals("Simon & Garfunkel", TasteProfileStore.primaryArtist("Simon & Garfunkel"))
        assertEquals("Arijit Singh", TasteProfileStore.primaryArtist("Arijit Singh & Shreya Ghoshal"))
    }

    @Test
    fun `seeding does not count the current outcome twice`() {
        TasteProfileStore.importBackupJson(
            """{"tasteProfile":{"schemaVersion":2,"tracks":{"s":{"id":"s","title":"T","artist":"A","completeCount":2,"skipCount":1}},
               "artists":{},"languages":{},"durationPrefs":{},"coldStartLanguages":[],"coldStartArtists":[],"transitions":{}}}"""
        )
        play(song("s"), 190_000L, now)
        val arm = TasteProfileStore.getTrackArm("s", now)
        assertEquals(3.0, arm.wins, 1e-9)
        assertEquals(1.0, arm.losses, 1e-9)
    }

    @Test
    fun `v2 profile and v3 metrics load and pickedAtMs stays stable`() {
        val legacy = """{"tasteProfile":{"schemaVersion":2,"tracks":{},
            "artists":{"old":{"name":"Old","listenScore":2.0,"timeBuckets":{}}},"languages":{},"durationPrefs":{},
            "coldStartLanguages":[],"coldStartArtists":["Diljit Dosanjh"],"hasCompletedOnboarding":true,"transitions":{}},
            "metrics":{"rankerVersion":3,"sources":{"home":{"source":"home","impressions":7}}}}"""
        assertTrue(TasteProfileStore.importBackupJson(legacy))
        assertEquals(7, TasteProfileStore.getAllSourceMetrics().single().impressions)
        fun stamp(json: String) = Regex(""""pickedAtMs":\{"diljit dosanjh":(\d+)""").find(json)!!.groupValues[1]
        val first = TasteProfileStore.exportBackupJson()
        Thread.sleep(5)
        assertTrue(TasteProfileStore.importBackupJson(first))
        assertEquals(stamp(first), stamp(TasteProfileStore.exportBackupJson()))
    }

    @Test
    fun `import with explicit null collections does not wipe halfway`() {
        assertTrue(TasteProfileStore.importBackupJson("""{"tasteProfile":{"schemaVersion":2,"tracks":null,"artists":null}}"""))
    }

    @Test
    fun `rafi spellings merge`() {
        TasteProfileStore.importBackupJson(
            """{"tasteProfile":{"schemaVersion":2,"tracks":{},"artists":{
               "mohd rafi":{"name":"Mohd Rafi","completeCount":2,"timeBuckets":{}},
               "mohammed rafi":{"name":"Mohammed Rafi","completeCount":3,"timeBuckets":{}}},
               "languages":{},"durationPrefs":{},"coldStartLanguages":[],"coldStartArtists":[],"transitions":{}}}"""
        )
        assertEquals(5, TasteProfileStore.getArtistInteractionCount("Mohd Rafi"))
        assertEquals(5, TasteProfileStore.getArtistInteractionCount("Mohammed Rafi"))
    }

    @Test
    fun `liked unplayed artist is above neutral`() {
        TasteProfileStore.recordLike(song("l"), true, nowMs = now)
        assertTrue(TasteProfileStore.getArtistAffinityNorm("Artist l", now) > 0.5)
    }

    @Test
    fun `romanized title follows the artist's learned language`() {
        play(song("g", "ਸੋਹਣਾ", "Singer"), 190_000L, now)
        val features = TasteProfileStore.extractFeatures(song("r", "Sohna", "Singer"))
        assertEquals(ScriptLanguage.GURMUKHI, features.language)
    }

    @Test
    fun `half-listens do not trigger 30-day block but three early skips do`() {
        val half = song("half", "Half Song", "Artist H")
        repeat(3) { play(half, 90_000L, now + it * 1_000L) } // 45% of 200s
        assertFalse(TasteProfileStore.isBlockedTrack("half", now + 10_000L))
        val early = song("early", "Early Song", "Artist E")
        repeat(3) { play(early, 15_000L, now + it * 1_000L) } // 7.5% of 200s
        assertTrue(TasteProfileStore.isBlockedTrack("early", now + 10_000L))
    }

    @Test
    fun `getTrackModifier has no negative recency penalty`() {
        val s = song("tm", "Track Mod", "Artist TM")
        play(s, 190_000L, now)
        assertTrue(TasteProfileStore.getTrackModifier("tm", now + 60_000L) > 0.0)
    }

    @Test
    fun `seedArm falls back to lastPlayedMs for skip-only legacy tracks`() {
        val oldSkip = now - 60L * DAY_MS
        TasteProfileStore.importBackupJson(
            """{"tasteProfile":{"schemaVersion":2,"tracks":{"sk":{"id":"sk","title":"T","artist":"A","completeCount":0,"skipCount":2,"lastPlayedMs":$oldSkip}},""" +
                """"artists":{},"languages":{},"durationPrefs":{},"coldStartLanguages":[],"coldStartArtists":[],"transitions":{}}}"""
        )
        assertFalse(TasteProfileStore.getTrackArm("sk", now).rejected(now))
    }

    @Test
    fun `secondary collab artist receives positive credit`() {
        play(song("col", "Collab Hit", "Pritam, Arijit Singh"), 190_000L, now)
        assertTrue(TasteProfileStore.getArtistAffinity("Arijit Singh", now) > 0.0)
        assertTrue(TasteProfileStore.getArtistAffinity("Pritam", now) > TasteProfileStore.getArtistAffinity("Arijit Singh", now))
    }

    @Test
    fun `like clears prior short-term skip penalty`() {
        val s = song("lk", "Bounce", "Artist LK")
        play(s, 15_000L, now)
        assertTrue(TasteProfileStore.getSessionArtistBoost("Artist LK") < 0.0)
        TasteProfileStore.recordLike(s, true, nowMs = now + 1_000L)
        assertTrue(TasteProfileStore.getSessionArtistBoost("Artist LK") >= 0.0)
    }

    @Test
    fun `learningPaused blocks taste updates until resumed`() {
        val s = song("pz1", "Kids Rhyme", "Nursery Band")
        TasteProfileStore.setLearningPaused(true)
        try {
            assertTrue(TasteProfileStore.isLearningPaused())
            TasteProfileStore.recordPlayStart(s, now)
            play(s, 190_000L, now)
            TasteProfileStore.recordLike(s, true, now)
            TasteProfileStore.recordSearchIntent("nursery rhymes")
            assertEquals(0.0, TasteProfileStore.getArtistAffinity("Nursery Band", now), 1e-9)
            assertTrue(TasteProfileStore.getSearchIntents().isEmpty())
        } finally {
            TasteProfileStore.setLearningPaused(false)
        }
        assertFalse(TasteProfileStore.isLearningPaused())
        play(s, 190_000L, now)
        assertTrue(TasteProfileStore.getArtistAffinity("Nursery Band", now) > 0.0)
    }

    @Test
    fun `loudnessDb shifts estimateEnergyHint for neutral titles`() {
        val quiet = song("ld1", "Midnight Walk", "Artist L").copy(loudnessDb = -9.0f)
        val loud = song("ld2", "Midnight Walk", "Artist L").copy(loudnessDb = 2.0f)
        val neutral = song("ld3", "Midnight Walk", "Artist L")
        assertTrue(TasteProfileStore.estimateEnergyHint(quiet) < TasteProfileStore.estimateEnergyHint(neutral))
        assertTrue(TasteProfileStore.estimateEnergyHint(loud) > TasteProfileStore.estimateEnergyHint(neutral))
    }

    @Test
    fun `ignorePenalty decays smoothly over 48h and debounces within session`() {
        val t0 = now
        val hour = 60L * 60L * 1000L
        TasteProfileStore.recordShelfImpressions(listOf("QUICK" to listOf("ig1")), t0)
        // Same session refresh should not increment streak
        TasteProfileStore.recordShelfImpressions(listOf("QUICK" to listOf("ig1")), t0 + 5L * 60_000L)
        TasteProfileStore.recordShelfImpressions(listOf("QUICK" to listOf("ig1")), t0 + hour)
        assertEquals(0.0, TasteProfileStore.getIgnorePenalty("ig1", t0 + hour), 1e-9)

        val t3 = t0 + 2 * hour
        TasteProfileStore.recordShelfImpressions(listOf("QUICK" to listOf("ig1")), t3)
        val pImmediate = TasteProfileStore.getIgnorePenalty("ig1", t3)
        val pHalfDay = TasteProfileStore.getIgnorePenalty("ig1", t3 + 24 * hour)
        val pExpired = TasteProfileStore.getIgnorePenalty("ig1", t3 + 48 * hour)
        assertTrue(pImmediate < pHalfDay)
        assertTrue(pHalfDay < 0.0)
        assertEquals(0.0, pExpired, 1e-9)
    }

    @Test
    fun `artistBrowseId merges renamed solo artist affinity without wiping legacy key`() {
        val bid = "UC_TEST_SHREYA_123"
        val s1 = song("bid1", "Track One", "Shreya Ghoshal").copy(artistBrowseId = bid)
        val s2 = song("bid2", "Track Two", "Shreya G").copy(artistBrowseId = bid)
        play(s1, 190_000L, now)
        val before = TasteProfileStore.getArtistAffinity("Shreya Ghoshal", now, browseId = bid)
        play(s2, 190_000L, now + 60_000L)
        val afterByNewName = TasteProfileStore.getArtistAffinity("Shreya G", now + 60_000L, browseId = bid)
        assertTrue(afterByNewName > before)
    }

    @Test
    fun `importBackupJson skips null entries in artists tracks transitions and metrics`() {
        val raw = """{"tasteProfile":{"schemaVersion":2,"tracks":{"ok":null},"artists":{"bad":null},"languages":{"l":null},"durationPrefs":{"d":null},"coldStartLanguages":[null],"coldStartArtists":[null],"transitions":{"a":{"b":null}}},"metrics":{"sources":{"qp":null},"slotStats":{"TOP":null},"songImpressions":{"s":null}}}"""
        assertTrue(TasteProfileStore.importBackupJson(raw))
        assertEquals(0.0, TasteProfileStore.getArtistAffinity("bad", now), 1e-9)
    }

    @Test
    fun `explicit like clears 30-day early skip block`() {
        val s = song("eb1", "Retry Song", "Artist EB")
        repeat(3) { i -> play(s, 15_000L, now + i * 1_000L) }
        assertTrue(TasteProfileStore.isBlockedTrack("eb1", now + 5_000L))
        TasteProfileStore.recordLike(s, true, nowMs = now + 6_000L)
        assertFalse(TasteProfileStore.isBlockedTrack("eb1", now + 6_000L))
    }

    @Test
    fun `unlike does not inject negative session penalty`() {
        val s = song("ul1", "Library Track", "Artist UL")
        TasteProfileStore.recordLike(s, true, nowMs = now)
        TasteProfileStore.recordLike(s, false, nowMs = now + 1_000L)
        assertTrue(TasteProfileStore.getSessionArtistBoost("Artist UL") >= 0.0)
    }

    @Test
    fun `notInterested softens artist penalty via browseId for renamed loved artist`() {
        val bid = "UC_LOVED_999"
        val loved = song("lv1", "Favorite", "Shreya Ghoshal").copy(artistBrowseId = bid)
        val disliked = song("lv2", "Not This One", "Shreya G").copy(artistBrowseId = bid)
        TasteProfileStore.recordLike(loved, true, nowMs = now)
        val before = TasteProfileStore.getArtistAffinity("Shreya Ghoshal", now, browseId = bid)
        TasteProfileStore.recordNotInterested(disliked, nowMs = now + 1_000L)
        val after = TasteProfileStore.getArtistAffinity("Shreya Ghoshal", now + 1_000L, browseId = bid)
        // Softened penalty (1.0) leaves affinity net positive instead of dropping sharply (-4.5)
        assertTrue(after > 0.0 && before - after <= 1.2)
    }

    @Test
    fun `label channel browseId is never bound to extracted artist`() {
        val labelBid = "UC_TSERIES_LABEL"
        val s1 = song("lb1", "Kesariya | Arijit Singh", "T-Series").copy(artistBrowseId = labelBid)
        val s2 = song("lb2", "Rowdy Baby | Dhanush", "T-Series").copy(artistBrowseId = labelBid)
        play(s1, 190_000L, now)
        val arijitBefore = TasteProfileStore.getArtistAffinity("Arijit Singh", now, browseId = labelBid)
        play(s2, 190_000L, now + 60_000L)
        val dhanushWithLabelBid = TasteProfileStore.getArtistAffinity("Dhanush", now + 60_000L, browseId = labelBid)
        val arijitAfter = TasteProfileStore.getArtistAffinity("Arijit Singh", now + 60_000L, browseId = labelBid)
        assertEquals(arijitBefore, arijitAfter, 1e-3)
        assertTrue(dhanushWithLabelBid > 0.0)
    }
}
