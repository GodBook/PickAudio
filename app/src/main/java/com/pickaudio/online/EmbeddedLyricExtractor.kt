package com.pickaudio.online

import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset

/** Pure Kotlin embedded lyric reader for MP3 (ID3v2 USLT), FLAC (Vorbis Comment), and MP4/M4A (©lyr). */
object EmbeddedLyricExtractor {
    private const val MAX_SCAN_BYTES = 2 * 1024 * 1024

    fun extract(context: Context, uri: Uri): String? = runCatching {
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16384)
            while (out.size() < MAX_SCAN_BYTES) {
                val read = input.read(buf, 0, minOf(buf.size, MAX_SCAN_BYTES - out.size()))
                if (read < 0) break
                out.write(buf, 0, read)
            }
            out.toByteArray()
        } ?: return@runCatching null
        extractFromBytes(bytes)
    }.getOrNull()

    fun extractFromBytes(bytes: ByteArray): String? {
        if (bytes.size < 10) return null
        return when {
            magic(bytes, 0, "ID3") -> parseId3Uslt(bytes)
            magic(bytes, 0, "fLaC") -> parseFlacVorbisLyrics(bytes)
            bytes.size >= 12 && magic(bytes, 4, "ftyp") -> parseMp4Lyrics(bytes)
            else -> null
        }?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun magic(bytes: ByteArray, offset: Int, text: String): Boolean =
        bytes.size >= offset + text.length && text.indices.all { (bytes[offset + it].toInt() and 0xFF) == text[it].code }

    private fun readSyncsafe(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0x7F) shl 21) or
            ((bytes[offset + 1].toInt() and 0x7F) shl 14) or
            ((bytes[offset + 2].toInt() and 0x7F) shl 7) or
            (bytes[offset + 3].toInt() and 0x7F)

    private fun readBe32(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun readBe24(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            (bytes[offset + 2].toInt() and 0xFF)

    private fun readLe32(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun parseId3Uslt(bytes: ByteArray): String? {
        val version = bytes[3].toInt() and 0xFF
        val tagSize = readSyncsafe(bytes, 6)
        val limit = minOf(bytes.size, 10 + tagSize)
        var pos = 10
        while (pos + 10 <= limit) {
            if (bytes[pos].toInt() == 0) break
            val frameId = String(bytes, pos, 4, Charsets.ISO_8859_1)
            val frameSize = if (version == 4) readSyncsafe(bytes, pos + 4) else readBe32(bytes, pos + 4)
            if (frameSize <= 0 || pos + 10 + frameSize > limit) break
            if (frameId == "USLT" && frameSize > 5) {
                val start = pos + 10
                val end = start + frameSize
                val encoding = bytes[start].toInt() and 0xFF
                // Skip encoding (1) + language (3)
                var textStart = start + 4
                val isWide = encoding == 1 || encoding == 2
                if (isWide) {
                    while (textStart + 1 < end && !(bytes[textStart].toInt() == 0 && bytes[textStart + 1].toInt() == 0)) {
                        textStart += 2
                    }
                    textStart += 2
                } else {
                    while (textStart < end && bytes[textStart].toInt() != 0) textStart++
                    textStart += 1
                }
                if (textStart < end) {
                    return decodeId3Text(bytes, textStart, end - textStart, encoding)
                }
            }
            pos += 10 + frameSize
        }
        return null
    }

    private fun decodeId3Text(bytes: ByteArray, offset: Int, length: Int, encoding: Int): String {
        val charset: Charset = when (encoding) {
            0 -> Charsets.ISO_8859_1
            1 -> Charsets.UTF_16
            2 -> Charsets.UTF_16BE
            3 -> Charsets.UTF_8
            else -> Charsets.UTF_8
        }
        return String(bytes, offset, length, charset).trim('\u0000', '\uFEFF')
    }

    private fun parseFlacVorbisLyrics(bytes: ByteArray): String? {
        var pos = 4
        while (pos + 4 <= bytes.size) {
            val header = bytes[pos].toInt() and 0xFF
            val isLast = (header and 0x80) != 0
            val blockType = header and 0x7F
            val length = readBe24(bytes, pos + 1)
            val dataStart = pos + 4
            val dataEnd = dataStart + length
            if (dataEnd > bytes.size || length < 0) break
            if (blockType == 4 && length >= 8) {
                var c = dataStart
                val vendorLen = readLe32(bytes, c)
                c += 4 + vendorLen
                if (c + 4 <= dataEnd) {
                    val count = readLe32(bytes, c)
                    c += 4
                    var fallback: String? = null
                    repeat(count.coerceIn(0, 1024)) {
                        if (c + 4 > dataEnd) return fallback
                        val entryLen = readLe32(bytes, c)
                        c += 4
                        if (entryLen < 0 || c + entryLen > dataEnd) return fallback
                        val entry = String(bytes, c, entryLen, Charsets.UTF_8)
                        c += entryLen
                        val sep = entry.indexOf('=')
                        if (sep > 0) {
                            val key = entry.substring(0, sep).uppercase()
                            val value = entry.substring(sep + 1)
                            if (key == "LYRICS") return value
                            if (key == "UNSYNCEDLYRICS" && fallback == null) fallback = value
                        }
                    }
                    if (fallback != null) return fallback
                }
            }
            pos = dataEnd
            if (isLast) break
        }
        return null
    }

    private fun parseMp4Lyrics(bytes: ByteArray): String? {
        val marker = byteArrayOf(0xA9.toByte(), 'l'.code.toByte(), 'y'.code.toByte(), 'r'.code.toByte())
        var i = 0
        while (i + 16 < bytes.size) {
            if (bytes[i] == marker[0] && bytes[i + 1] == marker[1] && bytes[i + 2] == marker[2] && bytes[i + 3] == marker[3]) {
                val atomStart = i - 4
                if (atomStart >= 0) {
                    val atomSize = readBe32(bytes, atomStart)
                    if (atomSize in 16..(bytes.size - atomStart)) {
                        val dataPos = i + 4
                        if (dataPos + 16 <= atomStart + atomSize && magic(bytes, dataPos + 4, "data")) {
                            val dataSize = readBe32(bytes, dataPos)
                            val payloadStart = dataPos + 16
                            val payloadLen = dataSize - 16
                            if (payloadLen > 0 && payloadStart + payloadLen <= bytes.size) {
                                return String(bytes, payloadStart, payloadLen, Charsets.UTF_8)
                            }
                        }
                    }
                }
            }
            i++
        }
        return null
    }
}
