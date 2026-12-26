package com.pickaudio.online

import androidx.compose.runtime.Immutable

@Immutable
data class LyricWord(
    val startMs: Long,
    val durationMs: Long,
    val text: String
)

@Immutable
data class LyricLine(
    val timeMs: Long,
    val text: String,
    val translation: String? = null,
    val romaji: String? = null,
    val words: List<LyricWord> = emptyList()
)

object LyricParser {
    private val timeRegex = Regex("""\[(\d{1,6}):(\d{1,2})(?:[.:](\d{1,6}))?]""")
    private val wordTagRegex = Regex("""<(\d{1,6}):(\d{1,2})(?:[.:](\d{1,6}))?>""")
    private val yrcLineRegex = Regex("""^\[(\d+),(\d+)](.*)$""")
    private val yrcWordRegex = Regex("""\((\d+),(\d+),\d+\)([^(]*)""")
    private val offsetRegex = Regex("""\[offset:([+-]?\d{1,9})]""", RegexOption.IGNORE_CASE)
    private val metadataTagPrefixes = listOf("[ti:", "[ar:", "[al:", "[by:", "[re:", "[ve:")

    private fun unescapeHtmlEntities(raw: String): String {
        if ('&' !in raw) return raw
        return raw
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&quot;", "\"")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
    }

    private fun parseTimeTagMs(minStr: String, secStr: String, fracStr: String): Long? {
        val min = minStr.toLongOrNull() ?: 0L
        val sec = secStr.toLongOrNull() ?: 0L
        if (sec !in 0..59) return null
        val millis = if (fracStr.isNotEmpty()) fracStr.take(3).padEnd(3, '0').toLong() else 0L
        return min * 60000L + sec * 1000L + millis
    }

    fun parseYrc(yrcContent: String): List<LyricLine> {
        if (yrcContent.isBlank()) return emptyList()
        val lines = mutableListOf<LyricLine>()
        for (rawLine in yrcContent.lines()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("{")) continue
            val match = yrcLineRegex.matchEntire(trimmed) ?: continue
            val lineStart = match.groupValues[1].toLongOrNull() ?: continue
            val body = match.groupValues[3]
            val words = mutableListOf<LyricWord>()
            for (wm in yrcWordRegex.findAll(body)) {
                val ws = wm.groupValues[1].toLongOrNull() ?: continue
                val wd = wm.groupValues[2].toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                val wt = unescapeHtmlEntities(wm.groupValues[3])
                if (wt.isNotEmpty()) {
                    words.add(LyricWord(startMs = ws, durationMs = wd, text = wt))
                }
            }
            if (words.isNotEmpty()) {
                lines.add(LyricLine(timeMs = lineStart, text = words.joinToString("") { it.text }.trim(), words = words))
            }
        }
        return lines.sortedBy { it.timeMs }
    }

    private fun parseEnhancedWords(rawText: String, embeddedOffset: Long): Pair<String, List<LyricWord>> {
        val matches = wordTagRegex.findAll(rawText).toList()
        if (matches.isEmpty()) return unescapeHtmlEntities(rawText.trim()) to emptyList()
        val words = mutableListOf<LyricWord>()
        val plain = StringBuilder()
        for (i in matches.indices) {
            val m = matches[i]
            val startRaw = parseTimeTagMs(m.groupValues[1], m.groupValues[2], m.groupValues[3]) ?: continue
            val startMs = (startRaw - embeddedOffset).coerceAtLeast(0L)
            val endPos = if (i + 1 < matches.size) matches[i + 1].range.first else rawText.length
            val chunk = unescapeHtmlEntities(rawText.substring(m.range.last + 1, endPos))
            val nextStartMs = if (i + 1 < matches.size) {
                parseTimeTagMs(matches[i + 1].groupValues[1], matches[i + 1].groupValues[2], matches[i + 1].groupValues[3])
                    ?.let { (it - embeddedOffset).coerceAtLeast(startMs) }
            } else null
            val dur = if (nextStartMs != null) (nextStartMs - startMs).coerceAtLeast(0L) else 500L
            if (chunk.isNotEmpty()) {
                words.add(LyricWord(startMs = startMs, durationMs = dur, text = chunk))
                plain.append(chunk)
            }
        }
        return plain.toString().trim() to words
    }

    fun parse(
        lrcContent: String,
        transContent: String? = null,
        romajiContent: String? = null,
        wordSyncedContent: String? = null
    ): List<LyricLine> {
        val baseLines = if (!wordSyncedContent.isNullOrBlank()) {
            parseYrc(wordSyncedContent).takeIf { it.isNotEmpty() } ?: parseLrcLines(lrcContent)
        } else {
            parseLrcLines(lrcContent)
        }
        if (baseLines.isEmpty()) return emptyList()
        val sorted = baseLines.toMutableList()

        fun mergeTrack(content: String?, apply: (LyricLine, String) -> LyricLine) {
            if (content.isNullOrBlank()) return
            val secondary = parseLrcLines(content)
            var index = 0
            for (item in secondary) {
                if (item.text.isBlank()) continue
                while (index + 1 < sorted.size && sorted[index + 1].timeMs <= item.timeMs) index++
                val matchIndex = listOfNotNull(
                    index.takeIf { it in sorted.indices },
                    (index + 1).takeIf { it in sorted.indices }
                )
                    .filter { kotlin.math.abs(sorted[it].timeMs - item.timeMs) < 350 }
                    .minByOrNull { kotlin.math.abs(sorted[it].timeMs - item.timeMs) }
                if (matchIndex != null) {
                    sorted[matchIndex] = apply(sorted[matchIndex], item.text)
                }
            }
        }

        mergeTrack(transContent) { line, text -> if (line.translation == null) line.copy(translation = text) else line }
        mergeTrack(romajiContent) { line, text -> if (line.romaji == null) line.copy(romaji = text) else line }
        return sorted
    }

    private fun parseLrcLines(lrcContent: String): List<LyricLine> {
        if (lrcContent.isBlank()) return emptyList()
        val lines = mutableListOf<LyricLine>()
        val embeddedOffset = offsetRegex.findAll(lrcContent).lastOrNull()?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        for (rawLine in lrcContent.lines()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue
            val lower = trimmed.lowercase()
            if (metadataTagPrefixes.any { lower.startsWith(it) }) continue

            val matches = timeRegex.findAll(trimmed).toList()
            if (matches.isEmpty()) continue

            val rawText = trimmed.substring(matches.last().range.last + 1)
            val (text, words) = parseEnhancedWords(rawText, embeddedOffset)

            for (match in matches) {
                val rawTime = parseTimeTagMs(match.groupValues[1], match.groupValues[2], match.groupValues[3]) ?: continue
                val totalMs = (rawTime - embeddedOffset).coerceAtLeast(0L)
                lines.add(LyricLine(timeMs = totalMs, text = text, words = if (matches.size == 1) words else emptyList()))
            }
        }
        return lines.sortedBy { it.timeMs }
    }

    fun findActiveIndex(lyrics: List<LyricLine>, currentPositionMs: Long, offsetMs: Long = 0L): Int {
        if (lyrics.isEmpty()) return -1
        val pos = currentPositionMs - offsetMs
        if (pos < lyrics.first().timeMs) return 0

        var low = 0
        var high = lyrics.size - 1
        var ans = 0

        while (low <= high) {
            val mid = (low + high) ushr 1
            if (lyrics[mid].timeMs <= pos) {
                ans = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return ans
    }
}
