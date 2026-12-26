package com.pickaudio

import com.pickaudio.online.NetEaseSearchAdapter
import org.junit.Assert.assertEquals
import org.junit.Test

class NetEaseSearchAdapterTest {
    @Test fun parsesCloudSearchSchemaAndNormalizesCoverUrl() {
        val json = """
            {
              "code": 200,
              "result": {
                "songCount": 25,
                "songs": [
                  {
                    "id": 186016,
                    "name": "晴天",
                    "ar": [{"name": "周杰伦"}],
                    "al": {"name": "叶惠美", "picUrl": "http://p1.music.126.net/abc/123.jpg"},
                    "dt": 269000
                  }
                ]
              }
            }
        """.trimIndent()
        val page = NetEaseSearchAdapter.parseSearchResponse(json, 1, 20)
        assertEquals(1, page.items.size)
        assertEquals(2, page.nextPage)
        assertEquals(25, page.total)
        val item = page.items[0]
        assertEquals("186016", item.songId)
        assertEquals("周杰伦", item.artist)
        assertEquals("叶惠美", item.album)
        assertEquals(269000L, item.durationMs)
        assertEquals("https://p1.music.126.net/abc/123.jpg?param=500y500", item.coverUrl)
    }

    @Test fun parsesLegacySearchSchemaAndSkipsMalformedEntries() {
        val json = """
            {
              "code": 200,
              "result": {
                "songCount": 1,
                "songs": [
                  {"name": "no-id"},
                  {
                    "id": 42,
                    "name": "Track",
                    "artists": [{"name": "A"}, {"name": null}],
                    "album": {"name": "Alb", "picUrl": "https://example.com/p.jpg?param=200y200"},
                    "duration": 123000
                  }
                ]
              }
            }
        """.trimIndent()
        val page = NetEaseSearchAdapter.parseSearchResponse(json, 1, 20)
        assertEquals(1, page.items.size)
        assertEquals(null, page.nextPage)
        val item = page.items[0]
        assertEquals("A", item.artist)
        assertEquals(123000L, item.durationMs)
        assertEquals("https://example.com/p.jpg?param=200y200", item.coverUrl)
    }
}
