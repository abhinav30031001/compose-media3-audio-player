package com.ytmusic.clone

import com.ytmusic.clone.data.network.LyricsRomanizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsRomanizerTest {

    @Test
    fun `hasNonLatinScript detects Gurmukhi Devanagari and Hangul`() {
        assertTrue(LyricsRomanizer.hasNonLatinScript("ਦਿਲ ਦੀਆਂ ਗੱਲਾਂ"))
        assertTrue(LyricsRomanizer.hasNonLatinScript("तुम ही हो"))
        assertTrue(LyricsRomanizer.hasNonLatinScript("사랑해"))
        assertFalse(LyricsRomanizer.hasNonLatinScript("Just plain English lyrics"))
    }

    @Test
    fun `romanizeLine converts Punjabi Gurmukhi words to readable Roman script`() {
        val out = LyricsRomanizer.romanizeLine("ਦਿਲ ਦੀਆਂ ਗੱਲਾਂ")
        assertTrue(out.contains("dil", ignoreCase = true))
        assertTrue(out.contains("gall", ignoreCase = true))
    }

    @Test
    fun `romanizeLine converts Hindi Devanagari and Korean Hangul`() {
        assertEquals("dil", LyricsRomanizer.romanizeLine("दिल"))
        assertEquals("saranghae", LyricsRomanizer.romanizeLine("사랑해"))
    }
}
