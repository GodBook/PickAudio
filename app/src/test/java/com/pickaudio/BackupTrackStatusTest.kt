package com.pickaudio

import com.pickaudio.data.db.LocalAssetEntity
import com.pickaudio.data.db.OnlineRefEntity
import com.pickaudio.data.db.TrackEntity
import com.pickaudio.data.repository.toTrack
import org.junit.Assert.*
import org.junit.Test

class BackupTrackStatusTest {
    private val track = TrackEntity("restored", "歌曲", "歌手", "专辑", 240000, null)
    private val hint = LocalAssetEntity(
        trackId = track.id, uri = "missing://backup/song", sourceType = "BACKUP_HINT",
        fileSize = 1000, mimeType = null, format = "mp3", isAvailable = false,
        unavailableReason = "备份中的文件需要重新关联"
    )
    private val ref = OnlineRefEntity(trackId = track.id, platform = "wy", platformSongId = "123", platformMetadataJson = "{}")

    @Test fun restoredOnlineTrackHasNoLocalFileWarning() {
        val restored = track.toTrack(listOf(hint), listOf(ref))
        assertNull(restored.repairReason)
        assertEquals("123", restored.platformSongId)
        assertNull(restored.localUri)
        assertFalse(restored.isAvailable)
    }

    @Test fun legacyOnlineIdentityAlsoSuppressesBackupWarning() {
        val restored = track.copy(id = "online_tx_abc").toTrack(listOf(hint), emptyList())
        assertNull(restored.repairReason)
        assertEquals("tx", restored.platform)
        assertEquals("abc", restored.platformSongId)
    }

    @Test fun localOnlyBackupStillExplainsMissingAudio() {
        assertEquals("需要关联音频文件", track.toTrack(listOf(hint), emptyList()).repairReason)
    }

    @Test fun actualDownloadFailureRemainsVisibleWithOnlineSource() {
        val failed = hint.copy(sourceType = "DOWNLOADED", unavailableReason = "下载文件不完整")
        assertEquals("下载文件不完整", track.toTrack(listOf(failed), listOf(ref)).repairReason)
    }

    @Test fun downloadedAudioTakesPrecedenceOverBackupHint() {
        val downloaded = hint.copy(id = 2, uri = "content://media/audio/1", sourceType = "DOWNLOADED", isAvailable = true, unavailableReason = null)
        val restored = track.toTrack(listOf(hint, downloaded), listOf(ref))
        assertNull(restored.repairReason)
        assertEquals(downloaded.uri, restored.localUri)
        assertTrue(restored.isAvailable)
    }
}
