package com.pickaudio.data.repository

import android.content.Context
import android.net.Uri
import com.google.gson.JsonParser
import com.pickaudio.data.model.SearchSongItem
import com.pickaudio.data.model.Track
import com.pickaudio.data.model.toTrack
import com.pickaudio.network.NetworkPolicy
import com.pickaudio.network.readLimitedText
import com.pickaudio.network.withResponse
import com.pickaudio.online.NetEaseSearchAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit

data class M3uEntry(
    val location: String,
    val title: String?,
    val artist: String?,
    val durationSec: Int?
)

data class OnlinePlaylistTarget(
    val platform: String, // "wy" or "tx"
    val playlistId: String
)

data class ImportedOnlinePlaylist(
    val name: String,
    val tracks: List<Track>
)

data class PlaylistImportSummary(
    val playlistName: String,
    val importedCount: Int,
    val unmatchedCount: Int = 0
)

object PlaylistImportExport {
    private val client by lazy {
        NetworkPolicy.Default.client(
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
                .callTimeout(15, TimeUnit.SECONDS)
                .build()
        )
    }

    private val wyIdRegex = Regex("""music\.163\.com/.*[?&#/]id=(\d+)""", RegexOption.IGNORE_CASE)
    private val wyShortRegex = Regex("""^wy:(\d+)$""", RegexOption.IGNORE_CASE)
    private val txPathRegex = Regex("""y\.qq\.com/.*?playlist/(\d+)""", RegexOption.IGNORE_CASE)
    private val txQueryRegex = Regex("""y\.qq\.com/.*[?&](?:disstid|id)=(\d+)""", RegexOption.IGNORE_CASE)
    private val txShortRegex = Regex("""^tx:(\d+)$""", RegexOption.IGNORE_CASE)

    fun formatM3u8(tracks: List<Track>): String = buildString {
        appendLine("#EXTM3U")
        for (track in tracks) {
            val sec = (track.durationMs / 1000L).coerceAtLeast(0L)
            val label = if (track.artist.isNotBlank()) "${track.artist} - ${track.title}" else track.title
            appendLine("#EXTINF:$sec,$label")
            appendLine(track.localUri?.takeIf { it.isNotBlank() } ?: label)
        }
    }

    fun parseM3u8(content: String): List<M3uEntry> {
        val entries = mutableListOf<M3uEntry>()
        var pendingDuration: Int? = null
        var pendingArtist: String? = null
        var pendingTitle: String? = null
        for (raw in content.removePrefix("\uFEFF").lines()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTINF:", ignoreCase = true)) {
                val info = line.substringAfter(':')
                val comma = info.indexOf(',')
                val durPart = if (comma >= 0) info.substring(0, comma).trim() else info.trim()
                pendingDuration = durPart.toIntOrNull()?.takeIf { it >= 0 }
                val label = if (comma >= 0) info.substring(comma + 1).trim() else ""
                val sep = label.indexOf(" - ")
                if (sep > 0) {
                    pendingArtist = label.substring(0, sep).trim().ifBlank { null }
                    pendingTitle = label.substring(sep + 3).trim().ifBlank { null }
                } else {
                    pendingArtist = null
                    pendingTitle = label.ifBlank { null }
                }
            } else if (line.startsWith("#")) {
                continue
            } else {
                entries.add(M3uEntry(line, pendingTitle, pendingArtist, pendingDuration))
                pendingDuration = null
                pendingArtist = null
                pendingTitle = null
            }
        }
        return entries
    }

    fun parseOnlinePlaylistLink(input: String): OnlinePlaylistTarget? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null
        wyShortRegex.find(trimmed)?.groupValues?.get(1)?.let { return OnlinePlaylistTarget("wy", it) }
        txShortRegex.find(trimmed)?.groupValues?.get(1)?.let { return OnlinePlaylistTarget("tx", it) }
        wyIdRegex.find(trimmed)?.groupValues?.get(1)?.let { return OnlinePlaylistTarget("wy", it) }
        txPathRegex.find(trimmed)?.groupValues?.get(1)?.let { return OnlinePlaylistTarget("tx", it) }
        txQueryRegex.find(trimmed)?.groupValues?.get(1)?.let { return OnlinePlaylistTarget("tx", it) }
        return null
    }

    internal fun parseNetEasePlaylistJson(body: String): ImportedOnlinePlaylist {
        val root = JsonParser.parseString(body).asJsonObject
        val code = root.get("code")?.asInt ?: -1
        check(code == 200) { "网易云歌单接口返回异常（code=$code）" }
        val container = root.getAsJsonObject("playlist") ?: root.getAsJsonObject("result")
            ?: error("未读取到网易云歌单数据，请确认歌单为公开状态")
        val name = container.get("name")?.takeUnless { it.isJsonNull }?.asString?.trim()
            ?.takeIf { it.isNotEmpty() } ?: "导入的网易云歌单"
        val songs = container.getAsJsonArray("tracks") ?: error("该网易云歌单为空或无访问权限")
        val tracks = mutableListOf<Track>()
        for (elem in songs) {
            val s = elem.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val id = s.get("id")?.takeUnless { it.isJsonNull }?.asString ?: continue
            val title = s.get("name")?.takeUnless { it.isJsonNull }?.asString ?: "未知歌曲"
            val artistsArr = s.getAsJsonArray("ar") ?: s.getAsJsonArray("artists")
            val artist = artistsArr?.mapNotNull {
                it.takeIf { item -> item.isJsonObject }?.asJsonObject
                    ?.get("name")?.takeUnless { n -> n.isJsonNull }?.asString?.takeIf { n -> n.isNotBlank() }
            }?.joinToString(", ").orEmpty().ifBlank { "未知歌手" }
            val albumObj = s.getAsJsonObject("al") ?: s.getAsJsonObject("album")
            val album = albumObj?.get("name")?.takeUnless { it.isJsonNull }?.asString.orEmpty()
            val rawPic = albumObj?.get("picUrl")?.takeUnless { it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
            val cover = rawPic?.let { NetEaseSearchAdapter.normalizeCoverUrl(it) }
            val duration = s.get("dt")?.takeUnless { it.isJsonNull }?.asLong
                ?: s.get("duration")?.takeUnless { it.isJsonNull }?.asLong ?: 0L
            tracks.add(
                SearchSongItem(
                    platform = "wy",
                    songId = id,
                    title = title,
                    artist = artist,
                    album = album,
                    durationMs = duration,
                    coverUrl = cover,
                    metadataJson = s.toString()
                ).toTrack()
            )
        }
        require(tracks.isNotEmpty()) { "未解析到可导入的歌曲" }
        return ImportedOnlinePlaylist(name, tracks)
    }

    internal fun parseQqPlaylistJson(body: String): ImportedOnlinePlaylist {
        val root = JsonParser.parseString(body).asJsonObject
        val code = root.get("code")?.asInt ?: -1
        check(code == 0) { "QQ 歌单接口返回异常（code=$code）" }
        val cdlist = root.getAsJsonArray("cdlist")
        val first = cdlist?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
            ?: error("未读取到 QQ 歌单数据，请确认歌单为公开状态")
        val name = first.get("dissname")?.takeUnless { it.isJsonNull }?.asString?.trim()
            ?.takeIf { it.isNotEmpty() } ?: "导入的 QQ 歌单"
        val songs = first.getAsJsonArray("songlist") ?: error("该 QQ 歌单为空或无访问权限")
        val tracks = mutableListOf<Track>()
        for (elem in songs) {
            val s = elem.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val mid = s.get("songmid")?.takeUnless { it.isJsonNull }?.asString ?: continue
            val title = s.get("songname")?.takeUnless { it.isJsonNull }?.asString ?: "未知歌曲"
            val artist = s.getAsJsonArray("singer")?.mapNotNull {
                it.takeIf { item -> item.isJsonObject }?.asJsonObject
                    ?.get("name")?.takeUnless { n -> n.isJsonNull }?.asString?.takeIf { n -> n.isNotBlank() }
            }?.joinToString(", ").orEmpty().ifBlank { "未知歌手" }
            val album = s.get("albumname")?.takeUnless { it.isJsonNull }?.asString.orEmpty()
            val albumMid = s.get("albummid")?.takeUnless { it.isJsonNull }?.asString
            val cover = albumMid?.takeIf { it.isNotBlank() }?.let { "https://y.qq.com/music/photo_new/T002R500x500M000$it.jpg" }
            val duration = (s.get("interval")?.takeUnless { it.isJsonNull }?.asLong ?: 0L) * 1000L
            tracks.add(
                SearchSongItem(
                    platform = "tx",
                    songId = mid,
                    title = title,
                    artist = artist,
                    album = album,
                    durationMs = duration,
                    coverUrl = cover,
                    metadataJson = s.toString()
                ).toTrack()
            )
        }
        require(tracks.isNotEmpty()) { "未解析到可导入的歌曲" }
        return ImportedOnlinePlaylist(name, tracks)
    }

    suspend fun importOnlinePlaylist(input: String, playlistRepository: PlaylistRepository): PlaylistImportSummary =
        withContext(Dispatchers.IO) {
            val target = parseOnlinePlaylistLink(input)
                ?: throw IllegalArgumentException("未识别的歌单链接，请输入网易云或 QQ 音乐公开歌单链接（或 wy:ID / tx:ID）")
            val parsed = when (target.platform) {
                "wy" -> {
                    val url = "https://music.163.com/api/v6/playlist/detail?id=${target.playlistId}&n=1000"
                    val req = Request.Builder()
                        .url(url)
                        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
                        .header("Referer", "https://music.163.com/")
                        .build()
                    val body = client.withResponse(req) { resp ->
                        check(resp.isSuccessful) { "网易云歌单请求失败（HTTP ${resp.code}）" }
                        resp.body?.readLimitedText(6 * 1024 * 1024) ?: error("歌单响应为空")
                    }
                    parseNetEasePlaylistJson(body)
                }
                "tx" -> {
                    val url = "https://c.y.qq.com/qzone/fcg-bin/fcg_ucc_getcdinfo_byids_cp.fcg?type=1&json=1&utf8=1&onlysong=0&disstid=${target.playlistId}&format=json"
                    val req = Request.Builder()
                        .url(url)
                        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
                        .header("Referer", "https://y.qq.com/")
                        .build()
                    val body = client.withResponse(req) { resp ->
                        check(resp.isSuccessful) { "QQ 歌单请求失败（HTTP ${resp.code}）" }
                        resp.body?.readLimitedText(6 * 1024 * 1024) ?: error("歌单响应为空")
                    }
                    parseQqPlaylistJson(body)
                }
                else -> error("不支持的平台")
            }
            val (_, report) = playlistRepository.createAndAddWithReport(parsed.name, parsed.tracks)
            PlaylistImportSummary(parsed.name, report.added, 0)
        }

    suspend fun importM3u8(
        context: Context,
        uri: Uri,
        fallbackName: String,
        libraryTracks: List<Track>,
        playlistRepository: PlaylistRepository
    ): PlaylistImportSummary = withContext(Dispatchers.IO) {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readNBytes(2 * 1024 * 1024 + 1) }
            ?: error("无法读取歌单文件")
        require(bytes.size <= 2 * 1024 * 1024) { "歌单文件超过 2MB" }
        val text = runCatching {
            Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        }.getOrElse { String(bytes, charset("GB18030")) }
        val entries = parseM3u8(text)
        require(entries.isNotEmpty()) { "未在文件中找到任何曲目" }

        val byUri = libraryTracks.mapNotNull { t -> t.localUri?.let { it to t } }.toMap()
        val byFileName = libraryTracks.mapNotNull { t ->
            t.localUri?.substringAfterLast('/')?.substringAfterLast("%2F")?.lowercase(Locale.ROOT)?.let { it to t }
        }.toMap()
        val byTitleArtist = libraryTracks.associateBy { normalize(it.artist) + "\u0000" + normalize(it.title) }
        val byTitle = libraryTracks.associateBy { normalize(it.title) }

        val matched = mutableListOf<Track>()
        var unmatched = 0
        for (entry in entries) {
            val fileKey = entry.location.substringAfterLast('/').substringAfterLast('\\').substringAfterLast("%2F").lowercase(Locale.ROOT)
            val hit = byUri[entry.location]
                ?: byFileName[fileKey]
                ?: (entry.title?.let { title ->
                    if (!entry.artist.isNullOrBlank()) byTitleArtist[normalize(entry.artist) + "\u0000" + normalize(title)]
                    else null
                })
                ?: entry.title?.let { byTitle[normalize(it)] }
            if (hit != null) matched.add(hit) else unmatched++
        }
        require(matched.isNotEmpty()) { "曲库中没有匹配到该 M3U8 中的歌曲（共 ${entries.size} 条未匹配）" }
        val (_, report) = playlistRepository.createAndAddWithReport(fallbackName, matched)
        PlaylistImportSummary(fallbackName, report.added, unmatched)
    }

    private fun normalize(value: String): String =
        value.lowercase(Locale.ROOT).replace(Regex("[\\s\\p{Punct}]"), "")
}
