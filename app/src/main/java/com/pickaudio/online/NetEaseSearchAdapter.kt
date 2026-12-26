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

object NetEaseSearchAdapter {
    private val client = NetworkPolicy.Default.client(OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build())

    suspend fun search(keyword: String, page: Int = 1, pageSize: Int = SEARCH_PAGE_SIZE): List<SearchSongItem> =
        searchPage(keyword, page, pageSize).items
    suspend fun searchPage(keyword: String, page: Int = 1, pageSize: Int = SEARCH_PAGE_SIZE): SearchPage = withContext(Dispatchers.IO) {
        require(page >= 1 && pageSize in 1..100)
        val offset = (page - 1) * pageSize
        val encoded = URLEncoder.encode(keyword, "UTF-8")
        val cloudUrl = "https://music.163.com/api/cloudsearch/pc?s=$encoded&type=1&offset=$offset&limit=$pageSize"
        val legacyUrl = "https://music.163.com/api/search/get/web?s=$encoded&type=1&offset=$offset&limit=$pageSize"

        suspend fun fetch(url: String): String {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
                .header("Referer", "https://music.163.com/")
                .build()
            return client.withResponse(req) { resp ->
                check(resp.isSuccessful) { "网易云服务返回 ${resp.code}" }
                resp.body?.readLimitedText(2 * 1024 * 1024) ?: error("搜索响应为空")
            }
        }

        val cloudResult = runCatching { parseSearchResponse(fetch(cloudUrl), page, pageSize) }
        if (cloudResult.isSuccess && cloudResult.getOrThrow().items.isNotEmpty()) {
            return@withContext cloudResult.getOrThrow()
        }
        val legacyBody = try {
            fetch(legacyUrl)
        } catch (e: Exception) {
            cloudResult.exceptionOrNull()?.let { throw it } ?: throw e
        }
        parseSearchResponse(legacyBody, page, pageSize)
    }

    internal fun parseSearchResponse(body: String, page: Int, pageSize: Int): SearchPage {
        val root = JsonParser.parseString(body).asJsonObject
        check(root.get("code")?.asInt == 200) { "网易云搜索服务暂不可用" }

        val songsArray = root.getAsJsonObject("result")?.getAsJsonArray("songs") ?: return SearchPage(emptyList(), null)
        val result = mutableListOf<SearchSongItem>()

        for (elem in songsArray) {
            val s = elem.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val id = s.get("id")?.takeUnless { it.isJsonNull }?.asString ?: continue
            val name = s.get("name")?.takeUnless { it.isJsonNull }?.asString ?: "未知歌曲"
            val artistArray = s.getAsJsonArray("ar") ?: s.getAsJsonArray("artists")
            val artists = mutableListOf<String>()
            artistArray?.forEach { item ->
                val artistNameItem = item.takeIf { it.isJsonObject }?.asJsonObject
                    ?.get("name")?.takeUnless { it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
                if (artistNameItem != null) artists.add(artistNameItem)
            }
            val artistName = if (artists.isEmpty()) "未知歌手" else artists.joinToString(", ")
            val albumObj = s.getAsJsonObject("al") ?: s.getAsJsonObject("album")
            val albumName = albumObj?.get("name")?.takeUnless { it.isJsonNull }?.asString ?: "未知专辑"
            val rawPicUrl = albumObj?.get("picUrl")?.takeUnless { it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
            val picUrl = rawPicUrl?.let { normalizeCoverUrl(it) }
            val duration = s.get("dt")?.takeUnless { it.isJsonNull }?.asLong
                ?: s.get("duration")?.takeUnless { it.isJsonNull }?.asLong ?: 0L

            result.add(
                SearchSongItem(
                    platform = "wy",
                    songId = id,
                    title = name,
                    artist = artistName,
                    album = albumName,
                    durationMs = duration,
                    coverUrl = picUrl,
                    metadataJson = s.toString()
                )
            )
        }
        val total = runCatching { root.getAsJsonObject("result")?.get("songCount")?.asInt }.getOrNull()
        val more = if (total != null) page.toLong() * pageSize < total else result.size >= pageSize
        return SearchPage(result, if (more) page + 1 else null, total)
    }

    internal fun normalizeCoverUrl(raw: String): String {
        val https = if (raw.startsWith("http://", ignoreCase = true)) "https://" + raw.substring(7) else raw
        return if ('?' in https) https else "$https?param=500y500"
    }

    data class RichLyricResult(
        val lrc: String,
        val translation: String? = null,
        val romaji: String? = null,
        val wordSynced: String? = null
    )

    suspend fun getRichLyric(songId: String): RichLyricResult = withContext(Dispatchers.IO) {
        val encodedId = URLEncoder.encode(songId, "UTF-8")
        val url = "https://music.163.com/api/song/lyric/v1?id=$encodedId&lv=1&kv=1&tv=-1&rv=1&yv=1&ytv=1&yrv=1"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
            .header("Referer", "https://music.163.com/")
            .build()
        try {
            val body = client.withResponse(req) { resp ->
                check(resp.isSuccessful) { "歌词服务返回 ${resp.code}" }
                resp.body?.readLimitedText(2 * 1024 * 1024) ?: error("歌词响应为空")
            }
            val root = JsonParser.parseString(body).asJsonObject
            check(root.get("code")?.asInt == 200) { "歌词服务暂不可用" }
            val lyric = root.getAsJsonObject("lrc")?.get("lyric")?.takeUnless { it.isJsonNull }?.asString.orEmpty()
            val tlyric = root.getAsJsonObject("tlyric")?.get("lyric")?.takeUnless { it.isJsonNull }?.asString
            val romalrc = root.getAsJsonObject("romalrc")?.get("lyric")?.takeUnless { it.isJsonNull }?.asString
            val yrc = root.getAsJsonObject("yrc")?.get("lyric")?.takeUnless { it.isJsonNull }?.asString
            RichLyricResult(lyric, tlyric, romalrc, yrc)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            val fallback = getLyric(songId)
            RichLyricResult(fallback.first, fallback.second)
        }
    }

    suspend fun getLyric(songId: String): Pair<String, String?> = withContext(Dispatchers.IO) {
        val url = "https://music.163.com/api/song/lyric?id=${URLEncoder.encode(songId, "UTF-8")}&lv=1&kv=1&tv=-1"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0")
            .build()
        val body = client.withResponse(req) { resp ->
            check(resp.isSuccessful) { "歌词服务返回 ${resp.code}" }
            resp.body?.readLimitedText(2 * 1024 * 1024) ?: error("歌词响应为空")
        }
        val root = JsonParser.parseString(body).asJsonObject
        check(root.get("code")?.asInt == 200) { "歌词服务暂不可用" }

        val lyric = root.getAsJsonObject("lrc")?.get("lyric")?.asString ?: ""
        val tlyric = root.getAsJsonObject("tlyric")?.get("lyric")?.asString
        Pair(lyric, tlyric)
    }
}
