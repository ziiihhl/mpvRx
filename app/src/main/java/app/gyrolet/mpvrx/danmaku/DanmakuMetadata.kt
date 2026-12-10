/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package app.gyrolet.mpvrx.danmaku

import android.net.Uri
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap

data class DanmakuMetadataIds(
  val jellyfinItemId: String? = null,
  val dandanAnimeId: String? = null,
  val dandanEpisodeId: String? = null,
  val bangumiId: String? = null,
) {
  fun toJson(): JSONObject =
    JSONObject().apply {
      if (!jellyfinItemId.isNullOrBlank()) put("jellyfin_item_id", jellyfinItemId)
      if (!dandanAnimeId.isNullOrBlank()) put("dandan_anime_id", dandanAnimeId)
      if (!dandanEpisodeId.isNullOrBlank()) put("dandan_episode_id", dandanEpisodeId)
      if (!bangumiId.isNullOrBlank()) put("bangumi_id", bangumiId)
    }

  companion object {
    fun fromJson(obj: JSONObject?): DanmakuMetadataIds {
      if (obj == null) return DanmakuMetadataIds()
      return DanmakuMetadataIds(
        jellyfinItemId = obj.optString("jellyfin_item_id", "").ifBlank { null },
        dandanAnimeId = obj.optString("dandan_anime_id", "").ifBlank { null },
        dandanEpisodeId = obj.optString("dandan_episode_id", "").ifBlank { null },
        bangumiId = obj.optString("bangumi_id", "").ifBlank { null },
      )
    }
  }
}

/**
 * Standardized, hash-free metadata schema shared across Jellyfin streams,
 * playback history resumes, and local video files.
 */
data class DanmakuMetadata(
  val schemaVersion: Int = SCHEMA_VERSION,
  val mediaKey: String,
  val folderKey: String? = null,
  val sourceType: String = SOURCE_LOCAL, // "jellyfin" | "local" | "network"
  val title: String,
  val originalTitle: String = "",
  val season: Int = 1,
  val episode: Int = 1,
  val year: String = "",
  val isMovie: Boolean = false,
  val episodeOffset: Int = 0,
  val ids: DanmakuMetadataIds = DanmakuMetadataIds(),
  val manualOverride: Boolean = false,
  val inheritedFromFolder: Boolean = false,
  val aiMatched: Boolean = false,
  val autoMatchSkipped: Boolean = false,
  val skipReason: String = "",
  val noMatchCached: Boolean = false,
  val updatedAt: Long = System.currentTimeMillis() / 1000L,
) {
  val effectiveEpisode: Int
    get() = (episode + episodeOffset).coerceAtLeast(1)

  fun toJson(): JSONObject =
    JSONObject().apply {
      put("schema_version", schemaVersion)
      put("media_key", mediaKey)
      if (!folderKey.isNullOrBlank()) put("folder_key", folderKey)
      put("source_type", sourceType)
      put("title", title)
      if (originalTitle.isNotBlank()) put("original_title", originalTitle)
      put("season", season)
      put("episode", episode)
      if (year.isNotBlank()) put("year", year)
      put("is_movie", isMovie)
      if (episodeOffset != 0) put("episode_offset", episodeOffset)
      put("ids", ids.toJson())
      put("manual_override", manualOverride)
      put("inherited_from_folder", inheritedFromFolder)
      put("ai_matched", aiMatched)
      if (autoMatchSkipped) put("auto_match_skipped", true)
      if (skipReason.isNotBlank()) put("skip_reason", skipReason)
      if (noMatchCached) put("no_match_cached", true)
      put("updated_at", updatedAt)
    }

  companion object {
    const val SCHEMA_VERSION = 1
    const val SOURCE_JELLYFIN = "jellyfin"
    const val SOURCE_LOCAL = "local"
    const val SOURCE_NETWORK = "network"

    fun fromJson(obj: JSONObject?): DanmakuMetadata? {
      if (obj == null) return null
      val mediaKey = obj.optString("media_key", "").trim()
      val title = obj.optString("title", "").trim()
      if (mediaKey.isBlank() || title.isBlank()) return null
      return DanmakuMetadata(
        schemaVersion = obj.optInt("schema_version", SCHEMA_VERSION),
        mediaKey = mediaKey,
        folderKey = obj.optString("folder_key", "").ifBlank { null },
        sourceType = obj.optString("source_type", SOURCE_LOCAL).ifBlank { SOURCE_LOCAL },
        title = title,
        originalTitle = obj.optString("original_title", ""),
        season = obj.optInt("season", 1).coerceAtLeast(1),
        episode = obj.optInt("episode", 1).coerceAtLeast(1),
        year = obj.optString("year", ""),
        isMovie = obj.optBoolean("is_movie", false),
        episodeOffset = obj.optInt("episode_offset", 0),
        ids = DanmakuMetadataIds.fromJson(obj.optJSONObject("ids")),
        manualOverride = obj.optBoolean("manual_override", false),
        inheritedFromFolder = obj.optBoolean("inherited_from_folder", false),
        aiMatched = obj.optBoolean("ai_matched", false),
        autoMatchSkipped = obj.optBoolean("auto_match_skipped", false),
        skipReason = obj.optString("skip_reason", ""),
        noMatchCached = obj.optBoolean("no_match_cached", false),
        updatedAt = obj.optLong("updated_at", 0L),
      )
    }
  }
}

/**
 * Folder-level anime binding so manually binding one episode automatically
 * generates standardized metadata for all sibling episodes in the same folder.
 */
data class DanmakuFolderRule(
  val folderKey: String,
  val title: String,
  val originalTitle: String = "",
  val season: Int = 1,
  val year: String = "",
  val isMovie: Boolean = false,
  val episodeOffset: Int = 0,
  val dandanAnimeId: String,
  val updatedAt: Long = System.currentTimeMillis() / 1000L,
) {
  fun toJson(): JSONObject =
    JSONObject().apply {
      put("folder_key", folderKey)
      put("title", title)
      if (originalTitle.isNotBlank()) put("original_title", originalTitle)
      put("season", season)
      if (year.isNotBlank()) put("year", year)
      put("is_movie", isMovie)
      if (episodeOffset != 0) put("episode_offset", episodeOffset)
      put("dandan_anime_id", dandanAnimeId)
      put("updated_at", updatedAt)
    }

  companion object {
    fun fromJson(obj: JSONObject?): DanmakuFolderRule? {
      if (obj == null) return null
      val folderKey = obj.optString("folder_key", "").trim()
      val title = obj.optString("title", "").trim()
      val animeId = obj.optString("dandan_anime_id", "").trim()
      if (folderKey.isBlank() || title.isBlank() || animeId.isBlank()) return null
      return DanmakuFolderRule(
        folderKey = folderKey,
        title = title,
        originalTitle = obj.optString("original_title", ""),
        season = obj.optInt("season", 1).coerceAtLeast(1),
        year = obj.optString("year", ""),
        isMovie = obj.optBoolean("is_movie", false),
        episodeOffset = obj.optInt("episode_offset", 0),
        dandanAnimeId = animeId,
        updatedAt = obj.optLong("updated_at", 0L),
      )
    }
  }
}

data class DanmakuAnimeCandidate(
  val animeId: String,
  val title: String,
  val rawTitle: String,
  val year: String,
  val type: String,
  val source: String,
  val episodeCount: Int,
)

data class DanmakuEpisodeCandidate(
  val episodeId: String,
  val episodeNumber: String,
  val title: String,
) {
  val parsedNumber: Int?
    get() = Regex("\\d+").find(episodeNumber)?.value?.toIntOrNull()
}

internal object DanmakuMetadataParser {
  private val videoExtRegex = Regex("\\.(mkv|mp4|m4v|mov|avi|ts|m2ts|webm|flv|wmv|rmvb|strm)$", RegexOption.IGNORE_CASE)
  private val sxeRegex = Regex("(?:^|[\\s._\\-\\[(【])S(\\d{1,2})[\\s._-]*E(\\d{1,4})(?:v\\d+)?(?:\\b|[\\s._\\-\\])】]|$)", RegexOption.IGNORE_CASE)
  private val seasonWordRegex = Regex("(?:Season|Series|S)\\s*0*(\\d{1,2})\\b|第\\s*0*(\\d{1,2})\\s*[季期部]", RegexOption.IGNORE_CASE)
  private val zhEpRegex = Regex("第\\s*0*(\\d{1,4})\\s*[话話集回]")
  private val epTagRegex = Regex("(?:^|[\\s._\\-\\[(【])(?:EP?|#)\\s*0*(\\d{1,4})(?:v\\d+)?(?:\\b|[\\s._\\-\\])】]|$)", RegexOption.IGNORE_CASE)
  private val bracketEpRegex = Regex("[\\[【]\\s*0*(\\d{1,4})(?:v\\d+)?(?:\\s*(?:END|FIN|完))?\\s*[\\]】]", RegexOption.IGNORE_CASE)
  private val dashEpRegex = Regex("[\\s_]+[-–—][\\s_]+0*(\\d{1,4})(?:v\\d+)?(?:\\b|[\\s._\\-\\[(【]|$)")
  private val trailingEpRegex = Regex("[\\s._-]+0*(\\d{1,4})(?:v\\d+)?$")
  private val pureNumRegex = Regex("^0*(\\d{1,4})(?:v\\d+)?$")
  private val yearRegex = Regex("(?:^|[\\s._\\-\\[(（【])(19\\d\\d|20\\d\\d)(?:\\b|[\\s._\\-\\])）】]|$)")
  private val movieHintRegex = Regex("(?:剧场版|劇場版|電影版|电影版|\\b(?:the\\s+)?movie\\b|\\bfilm\\b)", RegexOption.IGNORE_CASE)
  private val bracketGroupRegex = Regex("^\\s*(?:\\[[^\\]]*\\]|【[^】]*】)\\s*")
  private val anyBracketRegex = Regex("\\[[^\\]]*\\]|【[^】]*】")
  private val techNoiseRegex =
    Regex(
      "(?i)(?:^|[\\s._\\-\\[(（【])(?:2160p|1080p|720p|480p|4k|uhd|fhd|hd|bdrip|bdremux|remux|bluray|blu-ray|webrip|web-dl|webdl|hdtv|dvdrip|hevc|av1|x265|x264|h\\.?265|h\\.?264|avc|10bit|8bit|hi10p?|ma10p|hdr10\\+?|hdr|sdr|dovi|dv|flac|opus|aac|ac3|eac3|dts(?:-hd)?|truehd|atmos|chs|cht|jpn|jap|eng|gb|big5|tc|sc|简繁|繁简|繁日|简日|双语|雙語|内封|內封|内嵌|內嵌|v\\d)(?:\\b|[\\s._\\-\\])）】]|$)",
    )
  private val genericFolders =
    setOf(
      "0",
      "emulated",
      "storage",
      "primary",
      "movies",
      "movie",
      "video",
      "videos",
      "download",
      "downloads",
      "anime",
      "animes",
      "bangumi",
      "tv",
      "series",
      "media",
      "dcim",
      "documents",
      "files",
      "file",
      "番剧",
      "番劇",
      "动画",
      "動畫",
      "动漫",
      "動漫",
      "电影",
      "電影",
      "视频",
      "視頻",
      "下载",
      "下載",
    )
  private val personalFolders =
    setOf(
      "dcim",
      "camera",
      "screenshots",
      "screenshot",
      "screenrecorder",
      "screenrecords",
      "screenrecord",
      "pictures",
      "wechat",
      "weixin",
      "micromsg",
      "qq",
      "qq_images",
      "qqfile_recv",
      "telegram",
      "recordings",
      "voicerecorder",
      "soundrecorder",
      "douyin",
      "tiktok",
      "kuaishou",
      "capcut",
      "jianying",
      "inshot",
      "vllo",
      "whatsapp",
      "line",
      "相机",
      "相機",
      "相册",
      "相冊",
      "截屏",
      "截圖",
      "录屏",
      "錄屏",
      "屏幕录制",
      "螢幕錄製",
      "微信",
      "图片",
      "圖片",
    )
  private val personalFileRegex =
    Regex(
      "(?i)^(?:(?:VID|IMG|PXL|MVIMG|DSC|MVI|MOV|REC|SCR|SVID|SL_MO|C360|B612|BeautyPlus|Snapchat|Insta)[_-]?\\d|" +
        "(?:wx_camera|mmexport|micromsg|wechat|screen[_-]?record(?:er|ing)?|screen[_-]?capture|rpreplay)[_-]?|" +
        "(?:19|20)\\d{6}[_-]\\d{4,6}|" +
        "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$|" +
        "[0-9a-f]{16,}$|" +
        "[\\d\\s._-]+$)",
    )

  fun normalizeMediaKey(rawPath: String): String = rawPath.trim()

  /**
   * Decodes signed space-guard gateway URLs such as:
   * `https://.../space-guard/media/<base64url(["objects/sha256/...", "黑色五叶草 S01E39.mkv"])>.<sig>`
   * so we recover the real filename without any network call or file hash.
   */
  fun decodeSpaceGuardMediaFileName(rawUrl: String): String? {
    val trimmed = rawUrl.trim()
    if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) {
      return null
    }
    val lastSeg =
      runCatching { Uri.parse(trimmed).lastPathSegment }.getOrNull()
        ?: trimmed.substringBefore('?').substringBefore('#').substringAfterLast('/')
    if (lastSeg.isBlank()) return null
    val payload = lastSeg.substringBefore('.')
    if (payload.length < 16 || !payload.startsWith("WyJ")) return null
    return runCatching {
      val decodedBytes = Base64.decode(payload, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
      val decodedStr = String(decodedBytes, Charsets.UTF_8).trim()
      if (!decodedStr.startsWith("[")) return null
      val arr = JSONArray(decodedStr)
      if (arr.length() >= 2) {
        arr.optString(1, "").trim().ifBlank { null }
      } else {
        null
      }
    }.getOrNull()
  }

  /** Detects opaque Base64/hex tokens that are not human-readable media titles. */
  fun looksLikeOpaqueToken(name: String): Boolean {
    val s = name.trim()
    if (s.length < 28) return false
    if (videoExtRegex.containsMatchIn(s)) return false
    if (s.any { it.isWhitespace() || it.code > 127 }) return false
    val nonTokenChars = s.count { !(it.isLetterOrDigit() || it == '_' || it == '-' || it == '.') }
    return nonTokenChars == 0 && s.startsWith("WyJ") || (nonTokenChars == 0 && s.length >= 40 && !s.contains(' '))
  }

  fun extractFolderKey(rawPath: String): String? {
    val trimmed = rawPath.trim()
    if (trimmed.isBlank()) return null
    // Signed space-guard media URLs share /space-guard/media/ across ALL series, so never bind at that folder level!
    if (decodeSpaceGuardMediaFileName(trimmed) != null) return null
    if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
      val noQuery = trimmed.substringBefore('?').substringBefore('#')
      val lastSlash = noQuery.lastIndexOf('/')
      return if (lastSlash > 8) noQuery.substring(0, lastSlash) else null
    }
    val decodedPath = extractDecodedPath(trimmed) ?: return null
    val slashIdx = decodedPath.lastIndexOf('/')
    return if (slashIdx > 0) decodedPath.substring(0, slashIdx) else null
  }

  fun parse(
    rawPath: String,
    displayTitle: String? = null,
    sourceTypeOverride: String? = null,
  ): DanmakuMetadata {
    val trimmed = rawPath.trim()
    val sourceType =
      sourceTypeOverride ?: when {
        trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true) ->
          DanmakuMetadata.SOURCE_NETWORK
        else -> DanmakuMetadata.SOURCE_LOCAL
      }

    val spaceGuardFileName = decodeSpaceGuardMediaFileName(trimmed)
    val decodedPath = extractDecodedPath(trimmed)
    val pathSegments =
      decodedPath
        ?.split('/')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        .orEmpty()

    val rawFileNameFromPath = pathSegments.lastOrNull().orEmpty()
    val rawFileName =
      when {
        !spaceGuardFileName.isNullOrBlank() -> spaceGuardFileName
        rawFileNameFromPath.isNotBlank() &&
          !rawFileNameFromPath.all { it.isDigit() } &&
          !looksLikeOpaqueToken(rawFileNameFromPath) -> rawFileNameFromPath
        !displayTitle.isNullOrBlank() && !looksLikeOpaqueToken(displayTitle) -> displayTitle.trim()
        else -> rawFileNameFromPath
      }
    val stem = videoExtRegex.replace(rawFileName, "").trim()

    val parentFolders =
      if (pathSegments.size >= 2) {
        pathSegments.dropLast(1).takeLast(3).reversed()
      } else {
        emptyList()
      }

    // 1. Detect season & episode from filename first, then parent folder hints
    var season = 1
    var episode: Int? = null
    var titleCandidate = stem

    val sxe = sxeRegex.find(stem)
    if (sxe != null) {
      season = sxe.groupValues[1].toIntOrNull()?.coerceAtLeast(1) ?: 1
      episode = sxe.groupValues[2].toIntOrNull()
      titleCandidate = stem.substring(0, sxe.range.first).trim()
    } else {
      val zhEp = zhEpRegex.find(stem)
      val epTag = epTagRegex.find(stem)
      val dashEp = dashEpRegex.find(stem)
      val brkEp = bracketEpRegex.find(stem)
      val pureNum = pureNumRegex.find(stem)

      val match = zhEp ?: epTag ?: dashEp ?: brkEp
      if (match != null) {
        episode = match.groupValues[1].toIntOrNull()
        titleCandidate = stem.substring(0, match.range.first).trim()
      } else if (pureNum != null) {
        episode = pureNum.groupValues[1].toIntOrNull()
        titleCandidate = ""
      }
    }

    // Check season hints in filename or parent folder (e.g., "Season 2")
    var seasonFolderSkipped = false
    for (folder in parentFolders) {
      val sm = seasonWordRegex.find(folder)
      if (sm != null && season == 1) {
        val parsedS = (sm.groupValues[1].ifBlank { sm.groupValues[2] }).toIntOrNull()
        if (parsedS != null && parsedS in 1..30) {
          season = parsedS
          if (folder.replace(sm.value, "").trim().isEmpty()) {
            seasonFolderSkipped = true
          }
        }
      }
    }

    // Extract year from stem or parent folders
    var year = yearRegex.find(stem)?.groupValues?.getOrNull(1).orEmpty()
    if (year.isBlank()) {
      for (folder in parentFolders) {
        val ym = yearRegex.find(folder)?.groupValues?.getOrNull(1)
        if (!ym.isNullOrBlank()) {
          year = ym
          break
        }
      }
    }

    // Clean candidate title
    var cleanedTitle = cleanTitle(titleCandidate)

    // If episode not yet found, try trailing episode number after stripping brackets/tech tags
    if (episode == null && cleanedTitle.isNotEmpty()) {
      val tr = trailingEpRegex.find(cleanedTitle)
      val num = tr?.groupValues?.getOrNull(1)?.toIntOrNull()
      if (tr != null && num != null && num in 1..1900 && num.toString() != year) {
        val before = cleanedTitle.substring(0, tr.range.first).trim()
        if (before.length >= 2) {
          episode = num
          cleanedTitle = cleanTitle(before)
        }
      }
    }

    // If filename yielded no usable series title (e.g. "01.mkv", "S01E39.mkv"), derive from parent folders
    if (cleanedTitle.length < 2) {
      for (folder in parentFolders) {
        val normalized = folder.lowercase()
        if (normalized in genericFolders) continue
        if (seasonWordRegex.matches(folder.trim())) continue
        val cand = cleanTitle(folder)
        if (cand.length >= 2 && cand.lowercase() !in genericFolders) {
          cleanedTitle = cand
          break
        }
      }
    }

    // Also try displayTitle if still blank (common for opaque content:// media URIs)
    if (cleanedTitle.length < 2 && !displayTitle.isNullOrBlank()) {
      val dtStem = videoExtRegex.replace(displayTitle.trim(), "").trim()
      val dtSxe = sxeRegex.find(dtStem)
      if (dtSxe != null) {
        if (season == 1) season = dtSxe.groupValues[1].toIntOrNull()?.coerceAtLeast(1) ?: 1
        if (episode == null) episode = dtSxe.groupValues[2].toIntOrNull()
        cleanedTitle = cleanTitle(dtStem.substring(0, dtSxe.range.first))
      } else {
        cleanedTitle = cleanTitle(dtStem)
      }
    }

    // Extract season from cleanedTitle if present (e.g. "某番 第二季")
    if (season == 1 && cleanedTitle.isNotEmpty()) {
      val sm = seasonWordRegex.find(cleanedTitle)
      if (sm != null) {
        val sVal = (sm.groupValues[1].ifBlank { sm.groupValues[2] }).toIntOrNull()
        if (sVal != null && sVal in 2..30) {
          season = sVal
        }
      }
    }

    val isMovie =
      (episode == null && (movieHintRegex.containsMatchIn(stem) || parentFolders.any { movieHintRegex.containsMatchIn(it) })) ||
        (episode == null && !seasonFolderSkipped && season == 1 && year.isNotBlank() && cleanedTitle.isNotBlank())

    // Guard against personal/camera/screen-recording videos and unparseable filenames so we
    // never waste gateway requests or leak private filenames to AI.
    val isTrustedMediaSource =
      sourceType == DanmakuMetadata.SOURCE_JELLYFIN || !spaceGuardFileName.isNullOrBlank()
    val inPersonalFolder =
      !isTrustedMediaSource &&
        sourceType == DanmakuMetadata.SOURCE_LOCAL &&
        parentFolders.any { it.lowercase() in personalFolders }
    val isPersonalFileName =
      !isTrustedMediaSource &&
        (personalFileRegex.containsMatchIn(stem) || (cleanedTitle.isNotBlank() && personalFileRegex.containsMatchIn(cleanedTitle)))
    val isUnparseableTitle =
      !isTrustedMediaSource &&
        (
          cleanedTitle.length < 2 ||
            cleanedTitle == "未知影片" ||
            looksLikeOpaqueToken(cleanedTitle) ||
            cleanedTitle.all { it.isDigit() || it.isWhitespace() || it == '-' || it == '_' }
        )

    val (autoMatchSkipped, skipReason) =
      when {
        inPersonalFolder || isPersonalFileName -> true to "疑似私人/录屏视频"
        isUnparseableTitle -> true to "未识别出有效剧名"
        else -> false to ""
      }

    return DanmakuMetadata(
      mediaKey = normalizeMediaKey(trimmed),
      folderKey = extractFolderKey(trimmed),
      sourceType = sourceType,
      title = cleanedTitle.ifBlank { stem.ifBlank { "未知影片" } },
      season = season,
      episode = (episode ?: 1).coerceAtLeast(1),
      year = year,
      isMovie = isMovie,
      autoMatchSkipped = autoMatchSkipped,
      skipReason = skipReason,
    )
  }

  private fun extractDecodedPath(rawPath: String): String? {
    if (rawPath.startsWith("http://", ignoreCase = true) || rawPath.startsWith("https://", ignoreCase = true)) {
      val uriPath = runCatching { Uri.parse(rawPath).path }.getOrNull() ?: rawPath.substringBefore('?')
      return runCatching { URLDecoder.decode(uriPath, "UTF-8") }.getOrDefault(uriPath)
    }
    if (rawPath.startsWith("content://", ignoreCase = true)) {
      val decoded = runCatching { URLDecoder.decode(rawPath, "UTF-8") }.getOrDefault(rawPath)
      // Android DocumentsProvider URIs look like content://com.android.externalstorage.documents/document/primary:Movies/Anime/ep01.mkv
      val colonIdx = decoded.lastIndexOf(':')
      if (colonIdx > 10 && colonIdx + 1 < decoded.length) {
        return "/" + decoded.substring(colonIdx + 1).trimStart('/')
      }
      val uriPath = runCatching { Uri.parse(rawPath).path }.getOrNull()
      return uriPath?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
    }
    if (rawPath.startsWith("file://", ignoreCase = true)) {
      val uriPath = runCatching { Uri.parse(rawPath).path }.getOrNull() ?: rawPath.removePrefix("file://")
      return runCatching { URLDecoder.decode(uriPath, "UTF-8") }.getOrDefault(uriPath)
    }
    return rawPath
  }

  private fun cleanTitle(raw: String): String {
    var s = raw.trim()
    // Strip leading fansub tags like [LoliHouse] or 【字幕组】
    while (true) {
      val next = bracketGroupRegex.replaceFirst(s, "")
      if (next == s) break
      s = next
    }
    s = anyBracketRegex.replace(s, " ")
    s = techNoiseRegex.replace(s, " ")
    s = yearRegex.replace(s, " ")
    s = s.replace('_', ' ').replace('.', ' ')
    s = s.replace(Regex("\\s*[-–—]+\\s*$"), "")
    s = s.replace(Regex("\\s+"), " ").trim()
    return s
  }
}

internal class DanmakuMetadataStore {
  companion object {
    private const val TAG = "DanmakuMetadataStore"
    private const val MAX_ITEMS = 1500
    private const val MAX_FOLDERS = 300
  }

  private val items = ConcurrentHashMap<String, DanmakuMetadata>()
  private val folders = ConcurrentHashMap<String, DanmakuFolderRule>()
  private val diskLock = Any()

  @Volatile private var storeFile: File? = null

  fun init(file: File) {
    storeFile = file
    loadFromDisk(file)
  }

  fun getItem(mediaKey: String): DanmakuMetadata? = items[mediaKey]

  fun getFolderRule(folderKey: String?): DanmakuFolderRule? =
    if (folderKey.isNullOrBlank()) null else folders[folderKey]

  fun putItem(meta: DanmakuMetadata) {
    items[meta.mediaKey] = meta
    saveToDisk()
  }

  fun removeItem(mediaKey: String) {
    if (items.remove(mediaKey) != null) {
      saveToDisk()
    }
  }

  fun putFolderRule(rule: DanmakuFolderRule) {
    folders[rule.folderKey] = rule
    saveToDisk()
  }

  fun removeFolderRule(folderKey: String?) {
    if (!folderKey.isNullOrBlank() && folders.remove(folderKey) != null) {
      saveToDisk()
    }
  }

  private fun loadFromDisk(file: File) {
    runCatching {
      synchronized(diskLock) {
        if (!file.exists()) return
        val raw = file.readText(Charsets.UTF_8)
        if (raw.isBlank()) return
        val root = JSONObject(raw)
        val itemsObj = root.optJSONObject("items")
        if (itemsObj != null) {
          val keys = itemsObj.keys()
          while (keys.hasNext()) {
            val k = keys.next()
            DanmakuMetadata.fromJson(itemsObj.optJSONObject(k))?.let { items.putIfAbsent(k, it) }
          }
        }
        val foldersObj = root.optJSONObject("folders")
        if (foldersObj != null) {
          val keys = foldersObj.keys()
          while (keys.hasNext()) {
            val k = keys.next()
            DanmakuFolderRule.fromJson(foldersObj.optJSONObject(k))?.let { folders.putIfAbsent(k, it) }
          }
        }
      }
    }.onFailure { e ->
      Log.w(TAG, "Failed to load danmaku metadata store", e)
    }
  }

  private fun saveToDisk() {
    val file = storeFile ?: return
    runCatching {
      synchronized(diskLock) {
        val root = JSONObject()
        root.put("schema_version", DanmakuMetadata.SCHEMA_VERSION)

        val itemsJson = JSONObject()
        val sortedItems = items.values.sortedByDescending { it.updatedAt }.take(MAX_ITEMS)
        for (m in sortedItems) {
          itemsJson.put(m.mediaKey, m.toJson())
        }
        root.put("items", itemsJson)

        val foldersJson = JSONObject()
        val sortedFolders = folders.values.sortedByDescending { it.updatedAt }.take(MAX_FOLDERS)
        for (f in sortedFolders) {
          foldersJson.put(f.folderKey, f.toJson())
        }
        root.put("folders", foldersJson)

        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(root.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
          file.writeText(root.toString(), Charsets.UTF_8)
          tmp.delete()
        }
      }
    }.onFailure { e ->
      Log.w(TAG, "Failed to save danmaku metadata store", e)
    }
  }
}
