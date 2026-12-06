package com.copilot.android.core.tts

/**
 * Converts raw agent output into text that sounds natural when spoken by
 * Android's TTS engine. Strips markdown syntax, code fences, URLs, emoji and
 * other symbols the model emits for readers but a voice should never say
 * aloud ("asterisk", "underscore", "hashtag", …).
 */
object SpeechSanitizer {

    fun sanitize(text: String): String {
        if (text.isBlank()) return ""
        var s = text
        // Code blocks and inline code: keep the code text itself.
        s = s.replace(Regex("```[^`]*```", RegexOption.DOT_MATCHES_ALL), " ")
        s = s.replace(Regex("`([^`]*)`"), "$1")
        // Markdown links/images: keep the visible label, drop the URL.
        s = s.replace(Regex("!\\[[^\\]]*\\]\\([^)]*\\)"), " ")
        s = s.replace(Regex("\\[([^\\]]*)\\]\\([^)]*\\)"), "$1")
        // Bare URLs have no label — speak them as "link".
        s = s.replace(Regex("https?://\\S+"), "link")
        // Heading markers, blockquotes, list bullets, horizontal rules.
        s = s.replace(Regex("(?m)^\\s{0,3}#{1,6}\\s*"), "")
        s = s.replace(Regex("(?m)^\\s*>\\s?"), "")
        // List bullets: only strip a leading dash/asterisk/plus/bullet that is
        // immediately followed by whitespace (a real bullet), not a leading dash
        // that is part of a number or word (e.g. "-5 degrees" should be preserved).
        s = s.replace(Regex("(?m)^\\s*[-*•+](?=\\s)|\\s*[-*_]{3,}\\s*$"), " ")
        s = s.replace(Regex("(?m)^\\s*\\d{1,3}[.)]\\s+"), "")
        // Keep only letters, numbers, whitespace and speakable punctuation;
        // this drops markdown symbols, emoji, and other non-speech glyphs.
        s = s.replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s.,!?;:'\"()\\-–—%$€£/+&]"), " ")
        s = s.replace(Regex("\\s+"), " ").trim()
        return s
    }
}
