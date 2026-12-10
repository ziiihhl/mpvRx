/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package app.gyrolet.mpvrx.danmaku

import android.content.Context
import android.net.Uri
import android.util.Log
import app.gyrolet.mpvrx.data.jellyfin.JellyfinClient
import app.gyrolet.mpvrx.database.dao.JellyfinServerDao
import app.gyrolet.mpvrx.database.entities.JellyfinServerEntity
import app.gyrolet.mpvrx.network.SharedHttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.koin.core.context.GlobalContext
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class DanmakuComment(
  val timeSec: Double,
  val mode: Int, // 1/2/3 = R2L scroll, 4 = bottom fixed, 5 = top fixed
  val colorRgb: Int, // 0xRRGGBB
  val text: String,
)

sealed interface DanmakuLoadState {
  data object Idle : DanmakuLoadState

  data class Loading(
    val itemId: String,
  ) : DanmakuLoadState

  data class Loaded(
    val itemId: String,
    val title: String,
    val episode: String,
    val source: String,
    val comments: List<DanmakuComment>,
  ) : DanmakuLoadState

  data class Empty(
    val itemId: String,
    val title: String,
  ) : DanmakuLoadState

  data class Error(
    val itemId: String,
    val message: String,
  ) : DanmakuLoadState
}

data class JellyfinStreamRef(
  val origin: String,
  val itemId: String,
  val apiKey: String,
)

private data class GatewayEndpoint(
  val baseUrl: String,
  val apiKey: String,
)

object DanmakuManager {
  private const val TAG = "DanmakuManager"
  private const val MAPPINGS_FILE_NAME = "danmaku_stream_mappings.json"
  private const val METADATA_FILE_NAME = "danmaku_metadata.json"
  private const val MAX_PERSISTED_MAPPINGS = 1000
  private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val client by lazy {
    SharedHttpClient.derive {
      connectTimeout(15, TimeUnit.SECONDS)
      readTimeout(45, TimeUnit.SECONDS)
    }
  }

  private val _state = MutableStateFlow<DanmakuLoadState>(DanmakuLoadState.Idle)
  val state: StateFlow<DanmakuLoadState> = _state.asStateFlow()

  private val _activeMetadata = MutableStateFlow<DanmakuMetadata?>(null)
  val activeMetadata: StateFlow<DanmakuMetadata?> = _activeMetadata.asStateFlow()

  private val metadataStore = DanmakuMetadataStore()

  @Volatile private var activeRawPath: String? = null
  @Volatile private var activeDisplayTitle: String? = null
  @Volatile private var activeServerOverride: String = ""
  @Volatile private var activeRef: JellyfinStreamRef? = null
  @Volatile private var activeKey: String? = null
  @Volatile private var fetchJob: Job? = null
  @Volatile private var mappingsFile: File? = null
  private val initialized = AtomicBoolean(false)
  private val diskLock = Any()

  private val streamMappings = ConcurrentHashMap<String, JellyfinStreamRef>()

  private val originRegex = Regex("^(https?://[^/]+)", RegexOption.IGNORE_CASE)
  private val itemRegex = Regex("/(?:videos|items)/([A-Fa-f0-9-]{16,64})/", RegexOption.IGNORE_CASE)
  private val apiKeyRegex = Regex("[?&](?:api_key|token)=([^&#]+)", RegexOption.IGNORE_CASE)
  private val seasonEpisodeRegex = Regex("^(.*?)[\\s._-]+S(\\d{1,2})E(\\d{1,4})(?:\\b|[\\s._-])", RegexOption.IGNORE_CASE)

  fun init(context: Context) {
    val filesDir = context.applicationContext.filesDir
    val mFile = File(filesDir, MAPPINGS_FILE_NAME)
    mappingsFile = mFile
    if (!initialized.compareAndSet(false, true)) return
    loadMappingsFromDisk(mFile)
    metadataStore.init(File(filesDir, METADATA_FILE_NAME))
  }

  private fun loadMappingsFromDisk(file: File) {
    runCatching {
      synchronized(diskLock) {
        if (!file.exists()) return
        val raw = file.readText(Charsets.UTF_8)
        if (raw.isBlank()) return
        val root = JSONObject(raw)
        val keys = root.keys()
        while (keys.hasNext()) {
          val url = keys.next()
          val obj = root.optJSONObject(url) ?: continue
          val origin = obj.optString("origin", "")
          val itemId = obj.optString("itemId", "")
          val apiKey = obj.optString("apiKey", "")
          if (url.isNotBlank() && origin.isNotBlank() && itemId.isNotBlank() && apiKey.isNotBlank()) {
            streamMappings.putIfAbsent(url, JellyfinStreamRef(origin, itemId, apiKey))
          }
        }
      }
    }.onFailure { e ->
      Log.w(TAG, "Failed to load persisted stream mappings", e)
    }
  }

  private fun persistMappingsAsync() {
    val file = mappingsFile ?: return
    scope.launch {
      runCatching {
        synchronized(diskLock) {
          val snapshot = streamMappings.entries.toList()
          val trimmed =
            if (snapshot.size > MAX_PERSISTED_MAPPINGS) {
              snapshot.takeLast(MAX_PERSISTED_MAPPINGS)
            } else {
              snapshot
            }
          val root = JSONObject()
          for ((url, ref) in trimmed) {
            val obj = JSONObject()
            obj.put("origin", ref.origin)
            obj.put("itemId", ref.itemId)
            obj.put("apiKey", ref.apiKey)
            root.put(url, obj)
          }
          val tmp = File(file.parentFile, "${file.name}.tmp")
          tmp.writeText(root.toString(), Charsets.UTF_8)
          if (!tmp.renameTo(file)) {
            file.writeText(root.toString(), Charsets.UTF_8)
            tmp.delete()
          }
        }
      }.onFailure { e ->
        Log.w(TAG, "Failed to persist stream mappings", e)
      }
    }
  }

  fun registerStreamMapping(
    streamUrl: String,
    origin: String,
    itemId: String,
    apiKey: String,
  ) {
    if (streamUrl.isBlank() || origin.isBlank() || itemId.isBlank() || apiKey.isBlank()) return
    val ref = JellyfinStreamRef(origin = origin, itemId = itemId, apiKey = apiKey)
    val prev = streamMappings.put(streamUrl, ref)
    if (prev != ref) {
      persistMappingsAsync()
    }
  }

  fun lookupStreamMapping(rawPath: String?): JellyfinStreamRef? {
    if (rawPath.isNullOrBlank()) return null
    return streamMappings[rawPath]
  }

  fun parseJellyfinStream(rawPath: String?): JellyfinStreamRef? {
    if (rawPath.isNullOrBlank()) return null
    streamMappings[rawPath]?.let { return it }
    val origin = originRegex.find(rawPath)?.groupValues?.getOrNull(1) ?: return null
    val itemId = itemRegex.find(rawPath)?.groupValues?.getOrNull(1) ?: return null
    val apiKey = apiKeyRegex.find(rawPath)?.groupValues?.getOrNull(1) ?: return null
    return JellyfinStreamRef(origin = origin, itemId = itemId, apiKey = apiKey)
  }

  fun onPlaybackPathChanged(
    rawPath: String?,
    serverOverride: String,
    displayTitle: String? = null,
  ) {
    if (rawPath.isNullOrBlank()) {
      clear()
      return
    }
    val mediaKey = DanmakuMetadataParser.normalizeMediaKey(rawPath)
    val dedupKey = "$mediaKey|${serverOverride.trim()}"
    if (dedupKey == activeKey && _state.value !is DanmakuLoadState.Error) {
      return
    }

    activeRawPath = rawPath
    activeDisplayTitle = displayTitle
    activeServerOverride = serverOverride
    activeKey = dedupKey
    startResolveAndFetch(rawPath, displayTitle, serverOverride, forceRefresh = false)
  }

  fun reload(
    serverOverride: String,
    forceRefresh: Boolean = true,
  ) {
    activeServerOverride = serverOverride
    val rawPath = activeRawPath ?: return
    activeKey = "${DanmakuMetadataParser.normalizeMediaKey(rawPath)}|${serverOverride.trim()}"
    startResolveAndFetch(rawPath, activeDisplayTitle, serverOverride, forceRefresh = forceRefresh)
  }

  fun clear() {
    fetchJob?.cancel()
    fetchJob = null
    activeRawPath = null
    activeDisplayTitle = null
    activeRef = null
    activeKey = null
    _activeMetadata.value = null
    _state.value = DanmakuLoadState.Idle
  }

  suspend fun searchAnimes(
    keyword: String,
    serverOverride: String,
  ): Result<List<DanmakuAnimeCandidate>> =
    withContext(Dispatchers.IO) {
      runCatching {
        val kw = keyword.trim()
        require(kw.isNotEmpty()) { "请输入番剧名称" }
        val ep = resolveGatewayEndpoint(activeRef, serverOverride)
          ?: error("未找到可用的弹幕服务器授权（请先登录 Jellyfin 服务器）")
        val url =
          "${ep.baseUrl}/search?keyword=${URLEncoder.encode(kw, "UTF-8")}&api_key=${URLEncoder.encode(ep.apiKey, "UTF-8")}"
        val req =
          Request
            .Builder()
            .url(url)
            .header("User-Agent", "mpvRx-Danmaku/1.0")
            .header("Accept", "application/json")
            .build()
        client.newCall(req).execute().use { resp ->
          val body = resp.body.string()
          if (!resp.isSuccessful) {
            val msg = runCatching { JSONObject(body).optString("error", "") }.getOrDefault("")
            error(msg.ifBlank { "HTTP ${resp.code}" })
          }
          val root = JSONObject(body)
          if (!root.optBoolean("ok", false)) {
            error(root.optString("error", "搜索失败"))
          }
          val arr = root.optJSONArray("animes") ?: JSONArray()
          buildList {
            for (i in 0 until arr.length()) {
              val o = arr.optJSONObject(i) ?: continue
              val id = o.optString("anime_id", "").trim()
              val title = o.optString("title", "").trim()
              if (id.isBlank() || title.isBlank()) continue
              add(
                DanmakuAnimeCandidate(
                  animeId = id,
                  title = title,
                  rawTitle = o.optString("raw_title", title),
                  year = o.optString("year", ""),
                  type = o.optString("type", ""),
                  source = o.optString("source", ""),
                  episodeCount = o.optInt("episode_count", 0),
                ),
              )
            }
          }
        }
      }
    }

  suspend fun getAnimeEpisodes(
    animeId: String,
    serverOverride: String,
  ): Result<List<DanmakuEpisodeCandidate>> =
    withContext(Dispatchers.IO) {
      runCatching {
        val aid = animeId.trim()
        require(aid.isNotEmpty()) { "无效番剧 ID" }
        val ep = resolveGatewayEndpoint(activeRef, serverOverride)
          ?: error("未找到可用的弹幕服务器授权（请先登录 Jellyfin 服务器）")
        val url =
          "${ep.baseUrl}/anime/${URLEncoder.encode(aid, "UTF-8")}/episodes?api_key=${URLEncoder.encode(ep.apiKey, "UTF-8")}"
        val req =
          Request
            .Builder()
            .url(url)
            .header("User-Agent", "mpvRx-Danmaku/1.0")
            .header("Accept", "application/json")
            .build()
        client.newCall(req).execute().use { resp ->
          val body = resp.body.string()
          if (!resp.isSuccessful) {
            val msg = runCatching { JSONObject(body).optString("error", "") }.getOrDefault("")
            error(msg.ifBlank { "HTTP ${resp.code}" })
          }
          val root = JSONObject(body)
          if (!root.optBoolean("ok", false)) {
            error(root.optString("error", "获取分集失败"))
          }
          val arr = root.optJSONArray("episodes") ?: JSONArray()
          buildList {
            for (i in 0 until arr.length()) {
              val o = arr.optJSONObject(i) ?: continue
              val eid = o.optString("episode_id", "").trim()
              if (eid.isBlank()) continue
              add(
                DanmakuEpisodeCandidate(
                  episodeId = eid,
                  episodeNumber = o.optString("episode_number", "${i + 1}"),
                  title = o.optString("title", ""),
                ),
              )
            }
          }
        }
      }
    }

  /**
   * User manually selects an anime + episode: auto-generates and persists standardized
   * DanmakuMetadata (and optionally a folder-level rule so sibling episodes auto-match).
   */
  fun applyManualMatch(
    anime: DanmakuAnimeCandidate,
    episode: DanmakuEpisodeCandidate,
    applyToFolder: Boolean,
    serverOverride: String,
  ) {
    val rawPath = activeRawPath ?: return
    val baseParsed = DanmakuMetadataParser.parse(rawPath, activeDisplayTitle)
    val prevMeta = _activeMetadata.value ?: baseParsed
    val chosenEpNum = episode.parsedNumber ?: prevMeta.episode
    val computedOffset = chosenEpNum - baseParsed.episode
    val isMovieType =
      anime.type.contains("剧场版") ||
        anime.type.contains("电影") ||
        anime.type.equals("movie", ignoreCase = true)

    val newMeta =
      prevMeta.copy(
        mediaKey = baseParsed.mediaKey,
        folderKey = prevMeta.folderKey ?: baseParsed.folderKey,
        title = anime.title,
        year = anime.year.ifBlank { prevMeta.year },
        episode = chosenEpNum,
        isMovie = isMovieType,
        episodeOffset = 0,
        ids =
          prevMeta.ids.copy(
            dandanAnimeId = anime.animeId,
            dandanEpisodeId = episode.episodeId,
          ),
        manualOverride = true,
        inheritedFromFolder = false,
        updatedAt = System.currentTimeMillis() / 1000L,
      )

    scope.launch {
      metadataStore.putItem(newMeta)
      val folderKey = newMeta.folderKey
      if (applyToFolder && !folderKey.isNullOrBlank() && !isMovieType) {
        metadataStore.putFolderRule(
          DanmakuFolderRule(
            folderKey = folderKey,
            title = anime.title,
            season = newMeta.season,
            year = anime.year,
            isMovie = false,
            episodeOffset = computedOffset,
            dandanAnimeId = anime.animeId,
          ),
        )
      }
      _activeMetadata.value = newMeta
      activeServerOverride = serverOverride
      fetchJob?.cancel()
      _state.value = DanmakuLoadState.Loading(newMeta.mediaKey)
      fetchJob =
        scope.launch {
          val ep = resolveGatewayEndpoint(activeRef, serverOverride)
          if (ep == null) {
            _state.value = DanmakuLoadState.Error(newMeta.mediaKey, "请先在 Jellyfin 页登录服务器以授权弹幕中转")
            return@launch
          }
          fetchByMetadataInternal(newMeta, ep, forceRefresh = true)
        }
    }
  }

  fun resetManualMatch(serverOverride: String) {
    val rawPath = activeRawPath ?: return
    val mediaKey = DanmakuMetadataParser.normalizeMediaKey(rawPath)
    val folderKey = DanmakuMetadataParser.extractFolderKey(rawPath)
    scope.launch {
      metadataStore.removeItem(mediaKey)
      metadataStore.removeFolderRule(folderKey)
      activeKey = null
      onPlaybackPathChanged(rawPath, serverOverride, activeDisplayTitle)
    }
  }

  private fun startResolveAndFetch(
    rawPath: String,
    displayTitle: String?,
    serverOverride: String,
    forceRefresh: Boolean,
  ) {
    fetchJob?.cancel()
    val mediaKey = DanmakuMetadataParser.normalizeMediaKey(rawPath)
    _state.value = DanmakuLoadState.Loading(mediaKey)

    fetchJob =
      scope.launch {
        val parsed = DanmakuMetadataParser.parse(rawPath, displayTitle)
        val storedItem = metadataStore.getItem(mediaKey)

        // Priority 1: Explicit user manual override for this exact video
        if (storedItem != null && storedItem.manualOverride) {
          _activeMetadata.value = storedItem
          val ep = resolveGatewayEndpoint(parseJellyfinStream(rawPath), serverOverride)
          if (ep == null) {
            _state.value = DanmakuLoadState.Error(mediaKey, "请先登录 Jellyfin 服务器以授权弹幕中转")
            return@launch
          }
          fetchByMetadataInternal(storedItem, ep, forceRefresh = forceRefresh)
          return@launch
        }

        // Priority 2: Folder-level manual anime rule (sibling episodes inherit anime_id + offset)
        val folderRule = metadataStore.getFolderRule(parsed.folderKey)
        if (folderRule != null) {
          val inheritedMeta =
            parsed.copy(
              title = folderRule.title,
              originalTitle = folderRule.originalTitle,
              season = folderRule.season,
              year = folderRule.year,
              isMovie = folderRule.isMovie,
              episodeOffset = folderRule.episodeOffset,
              ids =
                (storedItem?.ids ?: DanmakuMetadataIds()).copy(
                  dandanAnimeId = folderRule.dandanAnimeId,
                  dandanEpisodeId = null,
                ),
              manualOverride = false,
              inheritedFromFolder = true,
              updatedAt = System.currentTimeMillis() / 1000L,
            )
          _activeMetadata.value = inheritedMeta
          metadataStore.putItem(inheritedMeta)
          val ep = resolveGatewayEndpoint(parseJellyfinStream(rawPath), serverOverride)
          if (ep == null) {
            _state.value = DanmakuLoadState.Error(mediaKey, "请先登录 Jellyfin 服务器以授权弹幕中转")
            return@launch
          }
          fetchByMetadataInternal(inheritedMeta, ep, forceRefresh = forceRefresh)
          return@launch
        }

        // Priority 3: Jellyfin stream (direct URL, persisted mapping, or legacy history reverse lookup)
        var jfRef = parseJellyfinStream(rawPath)
        if (jfRef == null && (rawPath.startsWith("http://", ignoreCase = true) || rawPath.startsWith("https://", ignoreCase = true))) {
          jfRef = resolveFromSavedJellyfinServers(rawPath)
          if (jfRef != null) {
            registerStreamMapping(rawPath, jfRef.origin, jfRef.itemId, jfRef.apiKey)
          }
        }
        if (jfRef != null) {
          activeRef = jfRef
          val jfMeta =
            (storedItem ?: parsed).copy(
              sourceType = DanmakuMetadata.SOURCE_JELLYFIN,
              ids = (storedItem?.ids ?: DanmakuMetadataIds()).copy(jellyfinItemId = jfRef.itemId),
            )
          _activeMetadata.value = jfMeta
          fetchByJellyfinInternal(jfRef, jfMeta, serverOverride, forceRefresh = forceRefresh)
          return@launch
        }

        // Priority 4: Local video or generic network stream via standardized auto-generated metadata (NO hashing)
        activeRef = null
        val autoMeta =
          if (storedItem != null && !storedItem.inheritedFromFolder) {
            storedItem
          } else {
            parsed
          }
        _activeMetadata.value = autoMeta
        metadataStore.putItem(autoMeta)
        val ep = resolveGatewayEndpoint(null, serverOverride)
        if (ep == null) {
          _state.value = DanmakuLoadState.Error(mediaKey, "请先登录 Jellyfin 服务器以授权弹幕中转")
          return@launch
        }
        fetchByMetadataInternal(autoMeta, ep, forceRefresh = forceRefresh)
      }
  }

  private suspend fun resolveGatewayEndpoint(
    jfRef: JellyfinStreamRef?,
    serverOverride: String,
  ): GatewayEndpoint? {
    val custom = serverOverride.trim().trimEnd('/')
    if (jfRef != null) {
      val base = if (custom.isNotEmpty()) custom else "${jfRef.origin}/manage/danmaku"
      return GatewayEndpoint(baseUrl = base, apiKey = jfRef.apiKey)
    }
    val dao = runCatching { GlobalContext.getOrNull()?.get<JellyfinServerDao>() }.getOrNull() ?: return null
    val servers = runCatching { dao.getAllServers().first() }.getOrDefault(emptyList())
    val primary = servers.firstOrNull { it.serverUrl.isNotBlank() && it.accessToken.isNotBlank() } ?: return null
    val origin = JellyfinClient.normalizeUrl(primary.serverUrl)
    val base = if (custom.isNotEmpty()) custom else "$origin/manage/danmaku"
    return GatewayEndpoint(baseUrl = base, apiKey = primary.accessToken)
  }

  private suspend fun resolveFromSavedJellyfinServers(streamUrl: String): JellyfinStreamRef? {
    val dao = runCatching { GlobalContext.getOrNull()?.get<JellyfinServerDao>() }.getOrNull() ?: return null
    val servers = runCatching { dao.getAllServers().first() }.getOrDefault(emptyList())
    if (servers.isEmpty()) return null

    val targetFileName = extractDecodedFileName(streamUrl)
    val baseName = targetFileName.substringBeforeLast('.').trim()
    val seMatch = seasonEpisodeRegex.find(baseName)
    val parsedSeries = seMatch?.groupValues?.getOrNull(1)?.trim().orEmpty()
    val parsedSeason = seMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
    val parsedEpisode = seMatch?.groupValues?.getOrNull(3)?.toIntOrNull()

    for (server in servers) {
      val origin = JellyfinClient.normalizeUrl(server.serverUrl)
      if (origin.isBlank() || server.userId.isBlank() || server.accessToken.isBlank()) continue

      val resumeUrl =
        "$origin/Users/${server.userId}/Items/Resume?Limit=50&MediaTypes=Video&Fields=MediaSources,Path"
      findMatchingItemId(
        url = resumeUrl,
        server = server,
        streamUrl = streamUrl,
        targetFileName = targetFileName,
        parsedSeason = parsedSeason,
        parsedEpisode = parsedEpisode,
        allowEpisodeFallback = false,
      )?.let { itemId ->
        return JellyfinStreamRef(origin = origin, itemId = itemId, apiKey = server.accessToken)
      }

      if (parsedSeries.isNotEmpty() && parsedEpisode != null) {
        val encodedSeries = URLEncoder.encode(parsedSeries, "UTF-8")
        val seriesSearchUrl =
          "$origin/Users/${server.userId}/Items?Recursive=true&IncludeItemTypes=Series&SearchTerm=$encodedSeries&Limit=10"
        val seriesItems = fetchJellyfinItemsArray(seriesSearchUrl, server)
        for (i in 0 until seriesItems.length()) {
          val seriesObj = seriesItems.optJSONObject(i) ?: continue
          val seriesId = seriesObj.optString("Id", "")
          if (seriesId.isBlank()) continue
          val seasonParam = if (parsedSeason != null) "&Season=$parsedSeason" else ""
          val episodesUrl =
            "$origin/Shows/$seriesId/Episodes?UserId=${server.userId}$seasonParam&Fields=MediaSources,Path"
          findMatchingItemId(
            url = episodesUrl,
            server = server,
            streamUrl = streamUrl,
            targetFileName = targetFileName,
            parsedSeason = parsedSeason,
            parsedEpisode = parsedEpisode,
            allowEpisodeFallback = true,
          )?.let { itemId ->
            return JellyfinStreamRef(origin = origin, itemId = itemId, apiKey = server.accessToken)
          }
        }
      }

      if (baseName.isNotEmpty()) {
        val searchTerm = URLEncoder.encode(if (parsedSeries.isNotEmpty()) parsedSeries else baseName, "UTF-8")
        val searchUrl =
          "$origin/Users/${server.userId}/Items?Recursive=true&IncludeItemTypes=Movie,Episode&SearchTerm=$searchTerm&Fields=MediaSources,Path&Limit=25"
        findMatchingItemId(
          url = searchUrl,
          server = server,
          streamUrl = streamUrl,
          targetFileName = targetFileName,
          parsedSeason = parsedSeason,
          parsedEpisode = parsedEpisode,
          allowEpisodeFallback = false,
        )?.let { itemId ->
          return JellyfinStreamRef(origin = origin, itemId = itemId, apiKey = server.accessToken)
        }
      }
    }
    return null
  }

  private fun fetchJellyfinItemsArray(
    url: String,
    server: JellyfinServerEntity,
  ): JSONArray =
    runCatching {
      val req =
        Request
          .Builder()
          .url(url)
          .header("X-Emby-Token", server.accessToken)
          .header("Accept", "application/json")
          .build()
      client.newCall(req).execute().use { resp ->
        if (!resp.isSuccessful) return JSONArray()
        val body = resp.body.string()
        if (body.isBlank()) return JSONArray()
        JSONObject(body).optJSONArray("Items") ?: JSONArray()
      }
    }.getOrDefault(JSONArray())

  private fun findMatchingItemId(
    url: String,
    server: JellyfinServerEntity,
    streamUrl: String,
    targetFileName: String,
    parsedSeason: Int?,
    parsedEpisode: Int?,
    allowEpisodeFallback: Boolean,
  ): String? {
    val items = fetchJellyfinItemsArray(url, server)
    var episodeFallbackId: String? = null
    for (i in 0 until items.length()) {
      val obj = items.optJSONObject(i) ?: continue
      val id = obj.optString("Id", "")
      if (id.isBlank()) continue

      val sources = obj.optJSONArray("MediaSources")
      if (sources != null) {
        for (j in 0 until sources.length()) {
          val msPath = sources.optJSONObject(j)?.optString("Path", "").orEmpty().trim()
          if (msPath == streamUrl) return id
          if (targetFileName.isNotEmpty() && extractDecodedFileName(msPath).equals(targetFileName, ignoreCase = true)) {
            return id
          }
        }
      }

      val itemPath = obj.optString("Path", "")
      if (itemPath.isNotBlank() && targetFileName.isNotEmpty()) {
        val targetStem = targetFileName.substringBeforeLast('.')
        val itemStem = itemPath.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
        if (targetStem.isNotEmpty() && itemStem.equals(targetStem, ignoreCase = true)) {
          return id
        }
      }

      if (allowEpisodeFallback && episodeFallbackId == null && parsedEpisode != null) {
        val epNum = obj.optInt("IndexNumber", -1)
        val seasonNum = obj.optInt("ParentIndexNumber", -1)
        if (epNum == parsedEpisode && (parsedSeason == null || seasonNum == -1 || seasonNum == parsedSeason)) {
          episodeFallbackId = id
        }
      }
    }
    return episodeFallbackId
  }

  private fun extractDecodedFileName(rawUrl: String): String {
    if (rawUrl.isBlank()) return ""
    val lastSeg =
      runCatching { Uri.parse(rawUrl).lastPathSegment }.getOrNull()
        ?: rawUrl.substringBefore('?').substringAfterLast('/')
    return runCatching { URLDecoder.decode(lastSeg, "UTF-8") }.getOrDefault(lastSeg).trim()
  }

  private fun buildJellyfinCommentsUrl(
    ref: JellyfinStreamRef,
    serverOverride: String,
    forceRefresh: Boolean,
  ): String {
    val custom = serverOverride.trim().trimEnd('/')
    val base = if (custom.isNotEmpty()) custom else "${ref.origin}/manage/danmaku"
    val encodedKey = URLEncoder.encode(ref.apiKey, "UTF-8")
    val refreshParam = if (forceRefresh) "&refresh=1" else ""
    return "$base/jellyfin/${ref.itemId}/comments.json?api_key=$encodedKey$refreshParam"
  }

  private fun fetchByJellyfinInternal(
    ref: JellyfinStreamRef,
    meta: DanmakuMetadata,
    serverOverride: String,
    forceRefresh: Boolean,
  ) {
    try {
      val url = buildJellyfinCommentsUrl(ref, serverOverride, forceRefresh)
      val request =
        Request
          .Builder()
          .url(url)
          .header("User-Agent", "mpvRx-Danmaku/1.0")
          .header("Accept", "application/json")
          .build()
      executeCommentsRequest(request, ref.itemId, meta)
    } catch (e: Exception) {
      Log.w(TAG, "Failed to load Jellyfin danmaku for ${ref.itemId}", e)
      _state.value = DanmakuLoadState.Error(ref.itemId, e.message ?: "网络错误")
    }
  }

  private fun fetchByMetadataInternal(
    meta: DanmakuMetadata,
    endpoint: GatewayEndpoint,
    forceRefresh: Boolean,
  ) {
    try {
      val encodedKey = URLEncoder.encode(endpoint.apiKey, "UTF-8")
      val url = "${endpoint.baseUrl}/match/comments.json?api_key=$encodedKey"
      val payload =
        meta.toJson().apply {
          if (forceRefresh) put("refresh", true)
        }
      val request =
        Request
          .Builder()
          .url(url)
          .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
          .header("User-Agent", "mpvRx-Danmaku/1.0")
          .header("Accept", "application/json")
          .build()
      executeCommentsRequest(request, meta.mediaKey, meta)
    } catch (e: Exception) {
      Log.w(TAG, "Failed to match danmaku by metadata for ${meta.title}", e)
      _state.value = DanmakuLoadState.Error(meta.mediaKey, e.message ?: "网络错误")
    }
  }

  private fun executeCommentsRequest(
    request: Request,
    itemKey: String,
    meta: DanmakuMetadata,
  ) {
    client.newCall(request).execute().use { resp ->
      val bodyStr = resp.body.string()
      if (!resp.isSuccessful) {
        val errMsg = runCatching { JSONObject(bodyStr).optString("error", "") }.getOrDefault("")
        _state.value = DanmakuLoadState.Error(itemKey, errMsg.ifBlank { "HTTP ${resp.code}" })
        return
      }
      val root = JSONObject(bodyStr)
      if (!root.optBoolean("ok", false)) {
        _state.value = DanmakuLoadState.Error(itemKey, root.optString("error", "加载失败"))
        return
      }
      val title = root.optString("title", meta.title)
      val episode = root.optString("episode", meta.effectiveEpisode.toString())
      val source = root.optString("source", "")
      val matchedAnimeId = root.optString("anime_id", "").ifBlank { null }
      val matchedEpisodeId = root.optString("episode_id", "").ifBlank { null }

      val enrichedMeta =
        meta.copy(
          title = title.ifBlank { meta.title },
          ids =
            meta.ids.copy(
              dandanAnimeId = matchedAnimeId ?: meta.ids.dandanAnimeId,
              dandanEpisodeId = matchedEpisodeId ?: meta.ids.dandanEpisodeId,
            ),
          updatedAt = System.currentTimeMillis() / 1000L,
        )
      _activeMetadata.value = enrichedMeta
      metadataStore.putItem(enrichedMeta)

      val arr = root.optJSONArray("comments")
      if (arr == null || arr.length() == 0) {
        _state.value = DanmakuLoadState.Empty(itemKey, enrichedMeta.title)
        return
      }
      val list = ArrayList<DanmakuComment>(arr.length())
      for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val text = obj.optString("s", "").trim()
        if (text.isEmpty()) continue
        val t = obj.optDouble("t", -1.0)
        if (t < 0.0) continue
        val m = obj.optInt("m", 1)
        val c = obj.optInt("c", 0xFFFFFF) and 0xFFFFFF
        list.add(DanmakuComment(timeSec = t, mode = m, colorRgb = c, text = text))
      }
      list.sortBy { it.timeSec }
      if (list.isEmpty()) {
        _state.value = DanmakuLoadState.Empty(itemKey, enrichedMeta.title)
      } else {
        _state.value =
          DanmakuLoadState.Loaded(
            itemId = itemKey,
            title = title,
            episode = episode,
            source = source,
            comments = list,
          )
      }
    }
  }
}
