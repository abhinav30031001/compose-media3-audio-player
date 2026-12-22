package com.ytmusic.clone.data.network

/**
 * 100% On-Device Phonetic Transliterator (Romanizer) for Lyrics.
 * Converts Punjabi (Gurmukhi), Hindi (Devanagari), and Korean (Hangul) scripts
 * into readable Roman/English script with zero network calls.
 */
object LyricsRomanizer {

    fun hasNonLatinScript(text: String): Boolean {
        return text.any { ch ->
            val code = ch.code
            (code in 0x0A00..0x0A7F) || // Gurmukhi (Punjabi)
                (code in 0x0900..0x097F) || // Devanagari (Hindi)
                (code in 0xAC00..0xD7AF)    // Hangul (Korean)
        }
    }

    fun romanizeLine(line: String): String {
        if (line.isBlank()) return line
        val tokens = Regex("""(\s+|[^\s]+)""").findAll(line).map { it.value }.toList()
        return tokens.joinToString("") { tok ->
            if (tok.isBlank()) tok else romanizeWord(tok)
        }
    }

    private fun romanizeWord(word: String): String {
        return when {
            word.any { it.code in 0x0A00..0x0A7F } -> romanizeGurmukhi(word)
            word.any { it.code in 0x0900..0x097F } -> romanizeDevanagari(word)
            word.any { it.code in 0xAC00..0xD7AF } -> romanizeHangul(word)
            else -> word
        }
    }

    // --- Gurmukhi (Punjabi) ---
    private val GUR_CONS = mapOf(
        'ਕ' to "k", 'ਖ' to "kh", 'ਗ' to "g", 'ਘ' to "gh", 'ਙ' to "ng",
        'ਚ' to "ch", 'ਛ' to "chh", 'ਜ' to "j", 'ਝ' to "jh", 'ਞ' to "ny",
        'ਟ' to "t", 'ਠ' to "th", 'ਡ' to "d", 'ਢ' to "dh", 'ਣ' to "n",
        'ਤ' to "t", 'ਥ' to "th", 'ਦ' to "d", 'ਧ' to "dh", 'ਨ' to "n",
        'ਪ' to "p", 'ਫ' to "ph", 'ਬ' to "b", 'ਭ' to "bh", 'ਮ' to "m",
        'ਯ' to "y", 'ਰ' to "r", 'ਲ' to "l", 'ਵ' to "v", 'ੜ' to "r",
        'ਸ' to "s", 'ਹ' to "h",
        // Single-codepoint precomposed Gurmukhi nukta consonants
        '\u0A36' to "sh", '\u0A59' to "kh", '\u0A5A' to "gh", '\u0A5B' to "z",
        '\u0A5E' to "f", '\u0A33' to "l"
    )
    private val GUR_NUKTA_PAIRS = mapOf(
        'ਸ' to "sh", 'ਖ' to "kh", 'ਗ' to "gh", 'ਜ' to "z", 'ਫ' to "f", 'ਲ' to "l"
    )
    private val GUR_VOWELS = mapOf(
        'ਅ' to "a", 'ਆ' to "aa", 'ਇ' to "i", 'ਈ' to "ee", 'ਉ' to "u", 'ਊ' to "oo",
        'ਏ' to "e", 'ਐ' to "ai", 'ਓ' to "o", 'ਔ' to "au"
    )
    private val GUR_MATRAS = mapOf(
        'ਾ' to "aa", 'ਿ' to "i", 'ੀ' to "ee", 'ੁ' to "u", 'ੂ' to "oo",
        'ੇ' to "e", 'ੈ' to "ai", 'ੋ' to "o", 'ੌ' to "au"
    )

    private fun romanizeGurmukhi(word: String): String {
        val sb = StringBuilder()
        var i = 0
        var geminateNext = false
        val n = word.length

        while (i < n) {
            val ch = word[i]
            val next = word.getOrNull(i + 1)

            if (ch == 'ੱ') { // Addak: doubles next consonant
                geminateNext = true
                i++
                continue
            }
            if (ch == 'ੰ' || ch == 'ਂ') { // Tippi / Bindi
                sb.append("n")
                i++
                continue
            }
            if (ch == '੍') { // Virama
                i++
                continue
            }
            if (GUR_VOWELS.containsKey(ch)) {
                sb.append(GUR_VOWELS[ch])
                i++
                continue
            }
            if (ch == 'ੲ' || ch == 'ੳ') {
                if (next != null && GUR_MATRAS.containsKey(next)) {
                    sb.append(GUR_MATRAS[next])
                    i += 2
                } else {
                    sb.append(if (ch == 'ੲ') "i" else "u")
                    i++
                }
                continue
            }

            val hasNukta = next == '\u0A3C'
            val consBase = if (hasNukta) (GUR_NUKTA_PAIRS[ch] ?: GUR_CONS[ch]) else GUR_CONS[ch]
            if (consBase != null) {
                if (geminateNext) {
                    sb.append(consBase.first())
                    geminateNext = false
                }
                sb.append(consBase)
                val afterIdx = i + if (hasNukta) 2 else 1
                val after = word.getOrNull(afterIdx)
                when {
                    after != null && GUR_MATRAS.containsKey(after) -> {
                        sb.append(GUR_MATRAS[after])
                        i = afterIdx + 1
                    }
                    after == '੍' -> {
                        i = afterIdx + 1
                    }
                    else -> {
                        val isLastGurmukhi = (afterIdx >= n) ||
                            (!GUR_CONS.containsKey(after) && !GUR_VOWELS.containsKey(after) && after != 'ੱ' && after != 'ੰ' && after != 'ਂ')
                        if (!isLastGurmukhi) {
                            sb.append('a')
                        }
                        i = afterIdx
                    }
                }
                continue
            }

            if (GUR_MATRAS.containsKey(ch)) {
                sb.append(GUR_MATRAS[ch])
                i++
                continue
            }

            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    // --- Devanagari (Hindi) ---
    private val DEV_CONS = mapOf(
        'क' to "k", 'ख' to "kh", 'ग' to "g", 'घ' to "gh", 'ङ' to "ng",
        'च' to "ch", 'छ' to "chh", 'ज' to "j", 'झ' to "jh", 'ञ' to "ny",
        'ट' to "t", 'ठ' to "th", 'ड' to "d", 'ढ' to "dh", 'ण' to "n",
        'त' to "t", 'थ' to "th", 'द' to "d", 'ध' to "dh", 'न' to "n",
        'प' to "p", 'फ' to "ph", 'ब' to "b", 'भ' to "bh", 'म' to "m",
        'य' to "y", 'र' to "r", 'ल' to "l", 'व' to "v",
        'श' to "sh", 'ष' to "sh", 'स' to "s", 'ह' to "h",
        // Single-codepoint precomposed Devanagari nukta consonants
        '\u0958' to "q", '\u0959' to "kh", '\u095A' to "gh", '\u095B' to "z",
        '\u095C' to "r", '\u095D' to "rh", '\u095E' to "f"
    )
    private val DEV_NUKTA_PAIRS = mapOf(
        'क' to "q", 'ख' to "kh", 'ग' to "gh", 'ज' to "z", 'ड' to "r", 'ढ' to "rh", 'फ' to "f"
    )
    private val DEV_VOWELS = mapOf(
        'अ' to "a", 'आ' to "aa", 'इ' to "i", 'ई' to "ee", 'उ' to "u", 'ऊ' to "oo",
        'ए' to "e", 'ऐ' to "ai", 'ओ' to "o", 'औ' to "au", 'ऋ' to "ri"
    )
    private val DEV_MATRAS = mapOf(
        'ा' to "aa", 'ि' to "i", 'ी' to "ee", 'ु' to "u", 'ू' to "oo",
        'े' to "e", 'ै' to "ai", 'ो' to "o", 'ौ' to "au", 'ृ' to "ri"
    )

    private fun romanizeDevanagari(word: String): String {
        val sb = StringBuilder()
        var i = 0
        val n = word.length
        while (i < n) {
            val ch = word[i]
            val nextChar = word.getOrNull(i + 1)
            if (ch == 'ं' || ch == 'ँ') {
                sb.append('n')
                i++
                continue
            }
            if (ch == '्') {
                i++
                continue
            }
            if (DEV_VOWELS.containsKey(ch)) {
                sb.append(DEV_VOWELS[ch])
                i++
                continue
            }
            val hasNukta = nextChar == '\u093C'
            val cons = if (hasNukta) (DEV_NUKTA_PAIRS[ch] ?: DEV_CONS[ch]) else DEV_CONS[ch]
            if (cons != null) {
                sb.append(cons)
                val nextIdx = i + if (hasNukta) 2 else 1
                val next = word.getOrNull(nextIdx)
                when {
                    next != null && DEV_MATRAS.containsKey(next) -> {
                        sb.append(DEV_MATRAS[next])
                        i = nextIdx + 1
                    }
                    next == '्' -> {
                        i = nextIdx + 1
                    }
                    else -> {
                        val isEnd = nextIdx >= n || (!DEV_CONS.containsKey(next) && !DEV_VOWELS.containsKey(next) && next != 'ं' && next != 'ँ')
                        if (!isEnd) sb.append('a')
                        i = nextIdx
                    }
                }
                continue
            }
            if (DEV_MATRAS.containsKey(ch)) {
                sb.append(DEV_MATRAS[ch])
                i++
                continue
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    // --- Hangul (Korean) Revised Romanization ---
    private val CHO = arrayOf("g", "kk", "n", "d", "tt", "r", "m", "b", "pp", "s", "ss", "", "j", "jj", "ch", "k", "t", "p", "h")
    private val JUNG = arrayOf("a", "ae", "ya", "yae", "eo", "e", "yeo", "ye", "o", "wa", "wae", "oe", "yo", "u", "wo", "we", "wi", "yu", "eu", "ui", "i")
    private val JONG = arrayOf("", "k", "k", "k", "n", "n", "n", "t", "l", "l", "l", "l", "l", "l", "l", "l", "m", "p", "p", "t", "t", "ng", "t", "t", "k", "t", "p", "t")

    private fun romanizeHangul(word: String): String {
        val sb = StringBuilder()
        for (ch in word) {
            val code = ch.code
            if (code in 0xAC00..0xD7A3) {
                val base = code - 0xAC00
                val c = base / 588
                val v = (base % 588) / 28
                val f = base % 28
                sb.append(CHO[c]).append(JUNG[v]).append(JONG[f])
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }
}
