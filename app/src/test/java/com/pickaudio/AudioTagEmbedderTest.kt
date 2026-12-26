package com.pickaudio

import com.pickaudio.download.AudioFormatProbe
import com.pickaudio.download.AudioTagEmbedder
import com.pickaudio.download.EmbedTagMetadata
import com.pickaudio.online.EmbeddedLyricExtractor
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AudioTagEmbedderTest {
    @Test fun mp3EmbedWritesId3v23TagsCoverAndExtractableLyrics() {
        val input = File.createTempFile("pa_mp3_in_", ".mp3")
        val output = File.createTempFile("pa_mp3_out_", ".mp3")
        try {
            val mp3Frames = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00) + ByteArray(64) { 0x11 }
            input.writeBytes(mp3Frames)
            val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0, 0, 0, 0)
            val ok = AudioTagEmbedder.embedMp3(
                input, output,
                EmbedTagMetadata("晴天", "周杰伦", "叶惠美", png, "image/png", "[00:01.00]故事的小黄花")
            )
            assertTrue(ok)
            val bytes = output.readBytes()
            val detected = AudioFormatProbe.detect(bytes)
            assertNotNull(detected)
            assertEquals("mp3", detected!!.extension)
            assertEquals("[00:01.00]故事的小黄花", EmbeddedLyricExtractor.extractFromBytes(bytes))
            assertTrue(String(bytes, Charsets.ISO_8859_1).contains("image/png"))
        } finally {
            input.delete()
            output.delete()
        }
    }

    @Test fun flacEmbedPreservesStreamInfoAndWritesExtractableLyricsAndPicture() {
        val input = File.createTempFile("pa_flac_in_", ".flac")
        val output = File.createTempFile("pa_flac_out_", ".flac")
        try {
            val flac = ByteArray(42 + 16)
            "fLaC".toByteArray().copyInto(flac)
            flac[4] = 0x80.toByte() // isLast=true, blockType=0 (STREAMINFO)
            flac[7] = 34
            flac[21] = (15 shl 4).toByte() // 16-bit
            input.writeBytes(flac)
            val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 0)
            val ok = AudioTagEmbedder.embedFlac(
                input, output,
                EmbedTagMetadata("夜曲", "周杰伦", "十一月的萧邦", jpeg, "image/jpeg", "[00:02.00]一群嗜血的蚂蚁")
            )
            assertTrue(ok)
            val bytes = output.readBytes()
            val detected = AudioFormatProbe.detect(bytes)
            assertNotNull(detected)
            assertEquals("flac", detected!!.extension)
            assertEquals(true, detected.lossless)
            assertEquals(16, detected.bitDepth)
            assertEquals("[00:02.00]一群嗜血的蚂蚁", EmbeddedLyricExtractor.extractFromBytes(bytes))
            assertTrue(String(bytes, Charsets.ISO_8859_1).contains("image/jpeg"))
        } finally {
            input.delete()
            output.delete()
        }
    }
}
