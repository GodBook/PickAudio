package com.pickaudio

import com.pickaudio.data.model.Track
import com.pickaudio.data.repository.PlaylistImportExport
import org.junit.Assert.*
import org.junit.Test

class PlaylistImportExportTest {
    @Test fun m3u8FormatAndParseRoundTrip() {
        val tracks = listOf(
            Track("t1", "晴天", "周杰伦", "叶惠美", 269000, localUri = "content://media/external_primary/audio/media/1"),
            Track("t2", "夜曲", "周杰伦", "十一月的萧邦", 226000)
        )
        val m3u = PlaylistImportExport.formatM3u8(tracks)
        assertTrue(m3u.startsWith("#EXTM3U"))
        val parsed = PlaylistImportExport.parseM3u8(m3u)
        assertEquals(2, parsed.size)
        assertEquals("content://media/external_primary/audio/media/1", parsed[0].location)
        assertEquals("周杰伦", parsed[0].artist)
        assertEquals("晴天", parsed[0].title)
        assertEquals(269, parsed[0].durationSec)
        assertEquals("夜曲", parsed[1].title)
    }

    @Test fun parsesNetEaseAndQqPlaylistLinks() {
        val wy1 = PlaylistImportExport.parseOnlinePlaylistLink("https://music.163.com/#/playlist?id=3778678")
        assertEquals("wy", wy1?.platform); assertEquals("3778678", wy1?.playlistId)
        val wy2 = PlaylistImportExport.parseOnlinePlaylistLink("wy:12345")
        assertEquals("wy", wy2?.platform); assertEquals("12345", wy2?.playlistId)
        val tx1 = PlaylistImportExport.parseOnlinePlaylistLink("https://y.qq.com/n/ryqq/playlist/7654321")
        assertEquals("tx", tx1?.platform); assertEquals("7654321", tx1?.playlistId)
        val tx2 = PlaylistImportExport.parseOnlinePlaylistLink("https://i.y.qq.com/n2/m/share/details/taoge.html?id=99887766")
        assertEquals("tx", tx2?.platform); assertEquals("99887766", tx2?.playlistId)
        assertNull(PlaylistImportExport.parseOnlinePlaylistLink("https://example.com/nope"))
    }

    @Test fun parsesNetEaseAndQqPlaylistJson() {
        val wyJson = """
            {"code":200,"playlist":{"name":"华语精选","tracks":[
              {"id":186016,"name":"晴天","ar":[{"name":"周杰伦"}],"al":{"name":"叶惠美","picUrl":"http://p1.music.126.net/a.jpg"},"dt":269000}
            ]}}
        """.trimIndent()
        val wy = PlaylistImportExport.parseNetEasePlaylistJson(wyJson)
        assertEquals("华语精选", wy.name)
        assertEquals(1, wy.tracks.size)
        assertEquals("https://p1.music.126.net/a.jpg?param=500y500", wy.tracks[0].coverUri)

        val qqJson = """
            {"code":0,"cdlist":[{"dissname":"周杰伦歌单","songlist":[
              {"songmid":"0039MnYb0qxYhV","songname":"晴天","singer":[{"name":"周杰伦"}],"albumname":"叶惠美","albummid":"000MkMni19ClKG","interval":269}
            ]}]}
        """.trimIndent()
        val qq = PlaylistImportExport.parseQqPlaylistJson(qqJson)
        assertEquals("周杰伦歌单", qq.name)
        assertEquals(1, qq.tracks.size)
        assertEquals(269000L, qq.tracks[0].durationMs)
        assertEquals("https://y.qq.com/music/photo_new/T002R500x500M000000MkMni19ClKG.jpg", qq.tracks[0].coverUri)
    }
}
