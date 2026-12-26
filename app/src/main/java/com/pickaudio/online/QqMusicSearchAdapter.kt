package com.pickaudio.online

import com.google.gson.JsonParser
import com.pickaudio.data.model.SearchSongItem
import com.pickaudio.network.NetworkPolicy
import com.pickaudio.network.readLimitedText
import com.pickaudio.network.withResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

object QqMusicSearchAdapter {
    private val client = NetworkPolicy.Default.client(OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build())

    suspend fun search(keyword: String, page: Int = 1, pageSize: Int = SEARCH_PAGE_SIZE): List<SearchSongItem> =
        searchPage(keyword, page, pageSize).items
    suspend fun searchPage(keyword: String, page: Int = 1, pageSize: Int = SEARCH_PAGE_SIZE): SearchPage = withContext(Dispatchers.IO) {
        require(page >= 1 && pageSize in 1..100)
        val encoded = URLEncoder.encode(keyword, "UTF-8")
        val url = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?p=$page&n=$pageSize&w=$encoded&format=json"

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
            .header("Referer", "https://y.qq.com/")
            .build()

        val body = client.withResponse(req) { resp ->
            check(resp.isSuccessful) { "QQ 音乐服务返回 ${resp.code}" }
            resp.body?.readLimitedText(2 * 1024 * 1024) ?: error("搜索响应为空")
        }
        val root = JsonParser.parseString(body).asJsonObject
        check(root.get("code")?.asInt == 0) { "QQ 音乐搜索服务暂不可用" }

        val songList = root.getAsJsonObject("data")
            ?.getAsJsonObject("song")
            ?.getAsJsonArray("list") ?: return@withContext SearchPage(emptyList(), null)

        val result = mutableListOf<SearchSongItem>()
        for (elem in songList) {
            val s = elem.asJsonObject
            val songmid = s.get("songmid")?.asString ?: continue
            val songname = s.get("songname")?.asString ?: "未知歌曲"
            val singers = mutableListOf<String>()
            s.getAsJsonArray("singer")?.forEach { item ->
                val singer = item.takeIf { it.isJsonObject }?.asJsonObject
                    ?.get("name")?.takeUnless { it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
                if (singer != null) singers.add(singer)
            }
            val singerName = if (singers.isEmpty()) "未知歌手" else singers.joinToString(", ")
            val albumname = s.get("albumname")?.takeUnless { it.isJsonNull }?.asString ?: "未知专辑"
            val albummid = s.get("albummid")?.takeUnless { it.isJsonNull }?.asString
            val durationSec = s.get("interval")?.takeUnless { it.isJsonNull }?.asLong ?: 0L

            val coverUrl = if (!albummid.isNullOrEmpty()) {
                "https://y.qq.com/music/photo_new/T002R500x500M000${albummid}.jpg"
            } else null

            result.add(
                SearchSongItem(
                    platform = "tx",
                    songId = songmid,
                    title = songname,
                    artist = singerName,
                    album = albumname,
                    durationMs = durationSec * 1000L,
                    coverUrl = coverUrl,
                    metadataJson = s.toString()
                )
            )
        }
        val total = runCatching { root.getAsJsonObject("data")?.getAsJsonObject("song")?.get("totalnum")?.asInt }.getOrNull()
        val more = if (total != null) page.toLong() * pageSize < total else result.size >= pageSize
        SearchPage(result, if (more) page + 1 else null, total)
    }

    internal suspend fun getSongMetadata(songMid: String, requestClient: OkHttpClient = client): String = withContext(Dispatchers.IO) {
        val url = "https://c.y.qq.com/v8/fcg-bin/fcg_play_single_song.fcg?songmid=${URLEncoder.encode(songMid, "UTF-8")}&tpl=yqq_song_detail&format=json"
        val request = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").header("Referer", "https://y.qq.com/").build()
        val body = requestClient.withResponse(request) { response ->
            check(response.isSuccessful) { "QQ 歌曲信息服务返回 ${response.code}" }
            response.body?.readLimitedText(256 * 1024) ?: error("QQ 歌曲信息为空")
        }
        parseSongMetadata(body, songMid)
    }

    internal fun parseSongMetadata(body: String, songMid: String): String {
        val root = JsonParser.parseString(body).asJsonObject
        check(root.get("code")?.asInt == 0) { "QQ 歌曲信息服务暂不可用" }
        val item = root.getAsJsonArray("data")?.firstOrNull {
            it.asJsonObject.get("mid")?.asString == songMid || it.asJsonObject.get("songmid")?.asString == songMid
        } ?: error("QQ 没有返回该歌曲的信息")
        return item.toString()
    }

    suspend fun getLyric(songmid: String): Pair<String, String?> = withContext(Dispatchers.IO) {
        val url = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=${URLEncoder.encode(songmid, "UTF-8")}&format=json&nobase64=1"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0")
            .header("Referer", "https://y.qq.com/")
            .build()
        val body = client.withResponse(req) { resp ->
            check(resp.isSuccessful) { "歌词服务返回 ${resp.code}" }
            resp.body?.readLimitedText(2 * 1024 * 1024) ?: error("歌词响应为空")
        }
        val root = JsonParser.parseString(body).asJsonObject
        check(root.get("code")?.asInt == 0) { "歌词服务暂不可用" }

        val lyric = root.get("lyric")?.asString ?: ""
        val trans = root.get("trans")?.asString
        Pair(lyric, trans)
    }
}
