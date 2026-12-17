package be.miro.onecast.feed

import androidx.core.text.HtmlCompat
import org.json.JSONObject

/** One passage of a transcript. [startMs] is -1 when the transcript carries no timings. */
data class TranscriptLine(
    val startMs: Long,
    val endMs: Long,
    val speaker: String?,
    val text: String,
)

/** A parsed transcript; [timed] when its lines carry timings the player can follow and seek to. */
data class Transcript(val lines: List<TranscriptLine>) {
    val timed: Boolean get() = lines.isNotEmpty() && lines.all { it.startMs >= 0 }

    /** The line playing at [positionMs], or -1 before the first one (or for an untimed transcript). */
    fun indexAt(positionMs: Long): Int {
        if (!timed) return -1
        var low = 0
        var high = lines.size - 1
        var found = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (lines[mid].startMs <= positionMs) {
                found = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return found
    }
}

/**
 * Reads the Podcasting 2.0 transcript formats: WebVTT, SRT, the podcastindex JSON format, and HTML or
 * plain text (which have no timings, so they're shown to read but can't follow playback).
 */
object TranscriptParser {

    fun parse(body: String, type: String?, url: String): Transcript {
        val t = type.orEmpty().lowercase()
        val path = url.substringBefore('?').lowercase()
        val trimmed = body.trimStart('﻿', ' ', '\n', '\r', '\t')
        val lines = when {
            trimmed.startsWith("WEBVTT") || t.contains("vtt") || path.endsWith(".vtt") -> parseCues(trimmed)
            t.contains("srt") || t.contains("subrip") || path.endsWith(".srt") -> parseCues(trimmed)
            t.contains("json") || path.endsWith(".json") || trimmed.startsWith("{") -> parseJson(trimmed)
            t.contains("html") || trimmed.startsWith("<") -> parseText(htmlToText(trimmed))
            // Untyped and unrecognised: a cue file is still recognisable by its timing arrows.
            CUE_TIMING.containsMatchIn(trimmed) -> parseCues(trimmed)
            else -> parseText(trimmed)
        }
        return Transcript(lines)
    }

    // ── VTT / SRT ──────────────────────────────────────────────────────────

    private val CUE_TIMING = Regex("""((?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3})\s*-->\s*((?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3})""")
    private val VOICE_TAG = Regex("""<v(?:\.[^\s>]*)?\s+([^>]+)>""")
    private val ANY_TAG = Regex("""<[^>]+>""")

    /**
     * Both formats are blocks separated by blank lines, each with a "start --> end" line followed by
     * the text; VTT puts the speaker in a `<v Name>` tag, SRT often as a "Name:" prefix.
     */
    private fun parseCues(body: String): List<TranscriptLine> {
        val result = mutableListOf<TranscriptLine>()
        // Speakers are usually named only where they change; a cue without a name continues the last.
        var lastSpeaker: String? = null
        val blocks = body.replace("\r\n", "\n").replace('\r', '\n').split(Regex("""\n\s*\n"""))
        for (block in blocks) {
            val rows = block.lines()
            val timingIndex = rows.indexOfFirst { CUE_TIMING.containsMatchIn(it) }
            if (timingIndex < 0) continue
            val match = CUE_TIMING.find(rows[timingIndex]) ?: continue
            val start = timecode(match.groupValues[1])
            val end = timecode(match.groupValues[2])
            val raw = rows.drop(timingIndex + 1).joinToString(" ").trim()
            if (raw.isEmpty()) continue
            var speaker = VOICE_TAG.find(raw)?.groupValues?.get(1)?.trim()
            var text = decodeEntities(raw.replace(ANY_TAG, "")).replace(Regex("""\s+"""), " ").trim()
            if (speaker == null) {
                // "Jane Doe: Hello" — only a short leading name counts, not any sentence with a colon.
                val colon = text.indexOf(": ")
                if (colon in 1..40 && text.substring(0, colon).split(' ').size <= 4) {
                    speaker = text.substring(0, colon)
                    text = text.substring(colon + 2)
                }
            }
            if (text.isEmpty()) continue
            if (speaker == null) speaker = lastSpeaker else lastSpeaker = speaker
            result += TranscriptLine(start, end, speaker, text)
        }
        return mergeShort(result.sortedBy { it.startMs })
    }

    /** "01:02:03.456", "02:03,4" or "2:03.456" → milliseconds. */
    private fun timecode(value: String): Long {
        val (clock, fraction) = value.replace(',', '.').split('.').let { it[0] to it.getOrElse(1) { "0" } }
        val parts = clock.split(':').map { it.toLongOrNull() ?: 0L }
        var seconds = 0L
        for (p in parts) seconds = seconds * 60 + p
        val millis = fraction.padEnd(3, '0').take(3).toLongOrNull() ?: 0L
        return seconds * 1000 + millis
    }

    private fun decodeEntities(text: String): String =
        if ('&' in text) HtmlCompat.fromHtml(text, HtmlCompat.FROM_HTML_MODE_LEGACY).toString() else text

    // ── JSON ───────────────────────────────────────────────────────────────

    /**
     * `{"segments":[{"speaker":"…","startTime":0.0,"endTime":1.2,"body":"…"}]}`. Plenty of feeds emit
     * one segment per *word*, which would make a list nobody can read — so segments are stitched
     * into sentence-sized lines (see [mergeShort]).
     */
    private fun parseJson(body: String): List<TranscriptLine> {
        val segments = JSONObject(body).optJSONArray("segments") ?: return emptyList()
        val result = mutableListOf<TranscriptLine>()
        for (i in 0 until segments.length()) {
            val s = segments.optJSONObject(i) ?: continue
            val text = s.optString("body").trim()
            if (text.isEmpty()) continue
            val start = (s.optDouble("startTime", 0.0) * 1000).toLong()
            val end = (s.optDouble("endTime", s.optDouble("startTime", 0.0)) * 1000).toLong()
            val speaker = s.optString("speaker").trim().ifEmpty { null }
            result += TranscriptLine(start, end, speaker, text)
        }
        return mergeShort(result.sortedBy { it.startMs })
    }

    /**
     * Joins fragments into readable lines: consecutive pieces by the same speaker are joined until
     * a sentence ends and the line is long enough, a pause is long, or the line gets long. Cues that
     * are already sentences pass through untouched.
     */
    private fun mergeShort(lines: List<TranscriptLine>): List<TranscriptLine> {
        if (lines.isEmpty()) return lines
        val result = mutableListOf<TranscriptLine>()
        var current: TranscriptLine? = null
        for (line in lines) {
            val c = current
            if (c == null) {
                current = line
                continue
            }
            val sameSpeaker = c.speaker == line.speaker
            val gap = line.startMs - c.endMs
            val sentenceDone = c.text.last() in ".?!…" && c.text.length >= MIN_LINE_CHARS
            val tooLong = c.text.length + line.text.length > MAX_LINE_CHARS
            if (sameSpeaker && !sentenceDone && !tooLong && gap < MAX_JOIN_GAP_MS) {
                current = c.copy(endMs = maxOf(c.endMs, line.endMs), text = joinText(c.text, line.text))
            } else {
                result += c
                current = line
            }
        }
        current?.let { result += it }
        return result
    }

    /** Word-level segments sometimes carry their own spacing or punctuation; join without doubling it. */
    private fun joinText(a: String, b: String): String = when {
        b.first() in ",.;:!?…)'’" -> a + b
        else -> "$a $b"
    }

    // ── Untimed ────────────────────────────────────────────────────────────

    private fun htmlToText(html: String): String =
        HtmlCompat.fromHtml(html, HtmlCompat.FROM_HTML_MODE_LEGACY).toString()

    /** One line per paragraph; there are no timings, so nothing to follow or seek to. */
    private fun parseText(text: String): List<TranscriptLine> =
        text.replace("\r\n", "\n")
            .split(Regex("""\n\s*\n|\n"""))
            .map { it.replace(Regex("""\s+"""), " ").trim() }
            .filter { it.isNotEmpty() }
            .map { TranscriptLine(-1, -1, null, it) }

    private const val MIN_LINE_CHARS = 40
    private const val MAX_LINE_CHARS = 280
    private const val MAX_JOIN_GAP_MS = 1_500L
}
