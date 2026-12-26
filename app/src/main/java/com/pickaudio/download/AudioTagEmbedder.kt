package com.pickaudio.download

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

data class EmbedTagMetadata(
    val title: String,
    val artist: String,
    val album: String,
    val coverBytes: ByteArray? = null,
    val coverMime: String? = null,
    val lyrics: String? = null
)

/**
 * Pure Kotlin MP3 (ID3v2.3) and FLAC (VORBIS_COMMENT + PICTURE) metadata embedder.
 * Zero external dependencies; streams audio payload verbatim after updating header blocks.
 */
object AudioTagEmbedder {
    fun embed(extension: String, input: File, output: File, metadata: EmbedTagMetadata): Boolean =
        when (extension.lowercase()) {
            "mp3" -> embedMp3(input, output, metadata)
            "flac" -> embedFlac(input, output, metadata)
            else -> false
        }

    fun embedMp3(input: File, output: File, metadata: EmbedTagMetadata): Boolean {
        val frames = ByteArrayOutputStream()
        if (metadata.title.isNotBlank()) writeId3TextFrame(frames, "TIT2", metadata.title)
        if (metadata.artist.isNotBlank()) writeId3TextFrame(frames, "TPE1", metadata.artist)
        if (metadata.album.isNotBlank()) writeId3TextFrame(frames, "TALB", metadata.album)
        if (!metadata.lyrics.isNullOrBlank()) writeId3UsltFrame(frames, metadata.lyrics)
        val cover = metadata.coverBytes?.takeIf { it.isNotEmpty() }
        if (cover != null) {
            val mime = metadata.coverMime?.takeIf { it.startsWith("image/") } ?: detectImageMime(cover)
            writeId3ApicFrame(frames, mime, cover)
        }
        val frameBytes = frames.toByteArray()
        if (frameBytes.isEmpty()) return false

        val header = ByteArray(10)
        header[0] = 'I'.code.toByte()
        header[1] = 'D'.code.toByte()
        header[2] = '3'.code.toByte()
        header[3] = 3 // ID3v2.3
        header[4] = 0
        header[5] = 0
        writeSyncsafe(header, 6, frameBytes.size)

        FileInputStream(input).use { fin ->
            val probe = ByteArray(10)
            val read = fin.read(probe)
            val skipExisting = if (read == 10 &&
                probe[0] == 'I'.code.toByte() && probe[1] == 'D'.code.toByte() && probe[2] == '3'.code.toByte() &&
                (probe[3].toInt() and 0xFF) < 0xFF &&
                (6..9).all { (probe[it].toInt() and 0x80) == 0 }
            ) {
                val size = ((probe[6].toInt() and 0x7F) shl 21) or
                    ((probe[7].toInt() and 0x7F) shl 14) or
                    ((probe[8].toInt() and 0x7F) shl 7) or
                    (probe[9].toInt() and 0x7F)
                val footer = if ((probe[5].toInt() and 0x10) != 0) 10L else 0L
                size.toLong() + footer
            } else -1L

            FileOutputStream(output).use { fout ->
                fout.write(header)
                fout.write(frameBytes)
                if (skipExisting >= 0L) {
                    var left = skipExisting
                    val discard = ByteArray(8192)
                    while (left > 0L) {
                        val n = fin.read(discard, 0, minOf(discard.size.toLong(), left).toInt())
                        if (n < 0) break
                        left -= n
                    }
                } else if (read > 0) {
                    fout.write(probe, 0, read)
                }
                val buf = ByteArray(32768)
                while (true) {
                    val n = fin.read(buf)
                    if (n < 0) break
                    fout.write(buf, 0, n)
                }
            }
        }
        return true
    }

    fun embedFlac(input: File, output: File, metadata: EmbedTagMetadata): Boolean {
        val cover = metadata.coverBytes?.takeIf { it.isNotEmpty() }
        FileInputStream(input).use { fin ->
            val magic = ByteArray(4)
            if (fin.read(magic) != 4 || String(magic, Charsets.ISO_8859_1) != "fLaC") return false

            val keptBlocks = mutableListOf<Pair<Int, ByteArray>>()
            var isLast = false
            while (!isLast) {
                val blockHeader = ByteArray(4)
                if (fin.read(blockHeader) != 4) return false
                val flag = blockHeader[0].toInt() and 0xFF
                isLast = (flag and 0x80) != 0
                val blockType = flag and 0x7F
                val length = ((blockHeader[1].toInt() and 0xFF) shl 16) or
                    ((blockHeader[2].toInt() and 0xFF) shl 8) or
                    (blockHeader[3].toInt() and 0xFF)
                val body = ByteArray(length)
                if (readFully(fin, body) != length) return false
                val dropVorbis = blockType == 4
                val dropPicture = blockType == 6 && cover != null
                if (!dropVorbis && !dropPicture) {
                    keptBlocks.add(blockType to body)
                }
            }
            // Append fresh VORBIS_COMMENT block (type 4)
            keptBlocks.add(4 to buildVorbisComment(metadata))
            // Append fresh PICTURE block (type 6) if cover available
            if (cover != null) {
                val mime = metadata.coverMime?.takeIf { it.startsWith("image/") } ?: detectImageMime(cover)
                keptBlocks.add(6 to buildFlacPicture(mime, cover))
            }

            FileOutputStream(output).use { fout ->
                fout.write(byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte()))
                for (i in keptBlocks.indices) {
                    val (blockType, body) = keptBlocks[i]
                    if (body.size > 0xFFFFFF) continue
                    val lastFlag = if (i == keptBlocks.lastIndex) 0x80 else 0x00
                    fout.write(byteArrayOf(
                        (lastFlag or (blockType and 0x7F)).toByte(),
                        ((body.size ushr 16) and 0xFF).toByte(),
                        ((body.size ushr 8) and 0xFF).toByte(),
                        (body.size and 0xFF).toByte()
                    ))
                    fout.write(body)
                }
                val buf = ByteArray(32768)
                while (true) {
                    val n = fin.read(buf)
                    if (n < 0) break
                    fout.write(buf, 0, n)
                }
            }
        }
        return true
    }

    private fun readFully(fin: FileInputStream, dest: ByteArray): Int {
        var offset = 0
        while (offset < dest.size) {
            val n = fin.read(dest, offset, dest.size - offset)
            if (n < 0) break
            offset += n
        }
        return offset
    }

    private fun writeId3TextFrame(out: ByteArrayOutputStream, frameId: String, text: String) {
        val textBytes = text.toByteArray(Charsets.UTF_16LE)
        val payload = ByteArrayOutputStream(3 + textBytes.size)
        payload.write(0x01) // UTF-16 with BOM
        payload.write(0xFF)
        payload.write(0xFE)
        payload.write(textBytes)
        writeId3Frame(out, frameId, payload.toByteArray())
    }

    private fun writeId3UsltFrame(out: ByteArrayOutputStream, lyrics: String) {
        val textBytes = lyrics.toByteArray(Charsets.UTF_16LE)
        val payload = ByteArrayOutputStream(8 + textBytes.size)
        payload.write(0x01) // UTF-16 with BOM
        payload.write("und".toByteArray(Charsets.ISO_8859_1))
        payload.write(0x00) // empty description terminator (UTF-16)
        payload.write(0x00)
        payload.write(0xFF) // BOM for lyrics text
        payload.write(0xFE)
        payload.write(textBytes)
        writeId3Frame(out, "USLT", payload.toByteArray())
    }

    private fun writeId3ApicFrame(out: ByteArrayOutputStream, mime: String, coverBytes: ByteArray) {
        val mimeBytes = mime.toByteArray(Charsets.ISO_8859_1)
        val payload = ByteArrayOutputStream(mimeBytes.size + 4 + coverBytes.size)
        payload.write(0x00) // ISO-8859-1 for MIME & description
        payload.write(mimeBytes)
        payload.write(0x00)
        payload.write(0x03) // Front cover
        payload.write(0x00) // empty description
        payload.write(coverBytes)
        writeId3Frame(out, "APIC", payload.toByteArray())
    }

    private fun writeId3Frame(out: ByteArrayOutputStream, frameId: String, payload: ByteArray) {
        out.write(frameId.toByteArray(Charsets.ISO_8859_1))
        out.write((payload.size ushr 24) and 0xFF)
        out.write((payload.size ushr 16) and 0xFF)
        out.write((payload.size ushr 8) and 0xFF)
        out.write(payload.size and 0xFF)
        out.write(0)
        out.write(0)
        out.write(payload)
    }

    private fun writeSyncsafe(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = ((value ushr 21) and 0x7F).toByte()
        dest[offset + 1] = ((value ushr 14) and 0x7F).toByte()
        dest[offset + 2] = ((value ushr 7) and 0x7F).toByte()
        dest[offset + 3] = (value and 0x7F).toByte()
    }

    private fun buildVorbisComment(metadata: EmbedTagMetadata): ByteArray {
        val out = ByteArrayOutputStream()
        val vendor = "PickAudio".toByteArray(Charsets.UTF_8)
        writeLe32(out, vendor.size)
        out.write(vendor)
        val comments = mutableListOf<String>()
        if (metadata.title.isNotBlank()) comments.add("TITLE=${metadata.title}")
        if (metadata.artist.isNotBlank()) comments.add("ARTIST=${metadata.artist}")
        if (metadata.album.isNotBlank()) comments.add("ALBUM=${metadata.album}")
        if (!metadata.lyrics.isNullOrBlank()) comments.add("LYRICS=${metadata.lyrics}")
        writeLe32(out, comments.size)
        for (comment in comments) {
            val cb = comment.toByteArray(Charsets.UTF_8)
            writeLe32(out, cb.size)
            out.write(cb)
        }
        return out.toByteArray()
    }

    private fun buildFlacPicture(mime: String, coverBytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val mimeBytes = mime.toByteArray(Charsets.ISO_8859_1)
        writeBe32(out, 3) // Front cover
        writeBe32(out, mimeBytes.size)
        out.write(mimeBytes)
        writeBe32(out, 0) // description length
        writeBe32(out, 0) // width
        writeBe32(out, 0) // height
        writeBe32(out, 0) // color depth
        writeBe32(out, 0) // colors used
        writeBe32(out, coverBytes.size)
        out.write(coverBytes)
        return out.toByteArray()
    }

    private fun writeLe32(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }

    private fun writeBe32(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun detectImageMime(bytes: ByteArray): String =
        if (bytes.size >= 4 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte()
        ) "image/png" else "image/jpeg"
}
