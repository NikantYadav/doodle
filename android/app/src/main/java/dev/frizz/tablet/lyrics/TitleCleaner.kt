package dev.frizz.tablet.lyrics

import java.text.Normalizer
import java.util.Locale

/** Title / artist clean-up and normalisation for matching against lrclib. Keeps non-Latin scripts intact. */
object TitleCleaner {
    private const val DECOR = "feat\\.?|ft\\.?|featuring|with|from|remaster(?:ed)?|re-?master|version|edit|mix|live|acoustic|deluxe|mono|stereo|bonus|" +
        "explicit|clean|radio|single|soundtrack|ost|motion picture|\\d{4}"
    private val decorWord = Regex("(?i)\\b(?:$DECOR)\\b")
    private val bracket = Regex("""\s*[(\[{]([^)\]}]*)[)\]}]""")
    private val dashSplit = Regex("""\s+[-–—]\s+""")
    private val trailingFeat = Regex("""(?i)\s+(?:feat\.?|ft\.?|featuring)\s+.*$""")
    private val artistSep = Regex("""\s*(?:,|;|/|&|\+|×|\s(?:feat\.?|ft\.?|featuring|with)\s)\s*""", RegexOption.IGNORE_CASE)
    private val spaces = Regex("\\s+")

    /** Removes "(feat. X)", "- Remastered 2011", "(From "Movie")", "- From "Movie"" ... Never returns an empty string for a non-empty title. */
    fun clean(title: String): String {
        var t = title.trim()
        if (t.isEmpty()) return t
        t = bracket.replace(t) { m -> if (decorWord.containsMatchIn(m.groupValues[1])) "" else m.value }
        val parts = t.split(dashSplit)
        if (parts.size > 1) {
            val kept = ArrayList<String>()
            kept += parts[0]
            for (p in parts.drop(1)) if (!decorWord.containsMatchIn(p)) kept += p
            t = kept.joinToString(" - ")
        }
        t = trailingFeat.replace(t, "")
        t = spaces.replace(t, " ").trim().trim('-', '–', '—').trim()
        return t.ifEmpty { title.trim() }
    }

    /** Lower-case comparison form: Latin diacritics and punctuation removed; Devanagari, Gurmukhi etc. are kept as they are. */
    fun normalize(s: String): String {
        if (s.isBlank()) return ""
        val nfd = Normalizer.normalize(s.replace("&", " and "), Normalizer.Form.NFD)
        val sb = StringBuilder(nfd.length)
        var baseLatin = false
        for (ch in nfd) {
            val type = Character.getType(ch)
            val isMark = type == Character.NON_SPACING_MARK.toInt() || type == Character.COMBINING_SPACING_MARK.toInt() || type == Character.ENCLOSING_MARK.toInt()
            when {
                isMark -> if (!baseLatin) sb.append(ch)       // marks of Latin letters are accents: drop; others are vowel signs: keep
                Character.isLetterOrDigit(ch) -> {
                    sb.append(ch.lowercaseChar())
                    baseLatin = Character.UnicodeScript.of(ch.code) == Character.UnicodeScript.LATIN
                }
                else -> { sb.append(' '); baseLatin = false }
            }
        }
        return spaces.replace(Normalizer.normalize(sb.toString(), Normalizer.Form.NFC).lowercase(Locale.ROOT), " ").trim()
    }

    fun artistParts(artist: String): List<String> =
        artist.split(artistSep).map { it.trim() }.filter { it.isNotEmpty() }

    /** "Arijit Singh, Shreya Ghoshal" -> "Arijit Singh". Matters for Indian film songs, where credits differ between services. */
    fun firstArtist(artist: String): String = artistParts(artist).firstOrNull() ?: artist.trim()
}
