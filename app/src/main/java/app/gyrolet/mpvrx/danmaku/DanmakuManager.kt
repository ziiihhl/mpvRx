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
import app.gyrolet.mpvrx.preferences.DanmakuPreferences
import app.gyrolet.mpvrx.repository.ai.AiService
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

data class DanmakuSourceOption(
  val id: String,
  val label: String,
  val group: String,
)

data class DanmakuSourceConfig(
  val availableSources: List<DanmakuSourceOption>,
  val enabledSources: List<String>,
  val mergeEnabled: Boolean,
  val mergePairs: String,
)

sealed interface DanmakuLoadState {
  data object Idle : DanmakuLoadState

  data class Loading(
    val itemId: String,
    val message: String = "正在拉取弹幕…",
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

  data class Skipped(
    val itemId: String,
    val reason: String,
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

private data class CommentsFetchOutcome(
  val loaded: Boolean,
  val errorMessage: String? = null,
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

  fun triggerAiMatch(serverOverride: String) {
    val rawPath = activeRawPath ?: return
    val baseMeta = _activeMetadata.value ?: DanmakuMetadataParser.parse(rawPath, activeDisplayTitle)
    activeServerOverride = serverOverride
    fetchJob?.cancel()
    fetchJob =
      scope.launch {
        val ep = resolveGatewayEndpoint(activeRef, serverOverride)
        if (ep == null) {
          _state.value = DanmakuLoadState.Error(baseMeta.mediaKey, "请先登录 Jellyfin 服务器以授权弹幕中转")
          return@launch
        }
        val aiService = runCatching { GlobalContext.getOrNull()?.get<AiService>() }.getOrNull()
        if (aiService == null || !aiService.isConfiguredForAssistant()) {
          _state.value = DanmakuLoadState.Error(baseMeta.mediaKey, "请先在设置 → AI 集成中启用并配置 API 与模型")
          return@launch
        }
        val matched = tryAiAssistedMatch(rawPath, activeDisplayTitle, baseMeta, ep, aiService, isManualTrigger = true)
        if (!matched) {
          _state.value = DanmakuLoadState.Empty(baseMeta.mediaKey, _activeMetadata.value?.title ?: baseMeta.title)
        }
      }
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

  suspend fun fetchSourceConfig(serverOverride: String): Result<DanmakuSourceConfig> =
    withContext(Dispatchers.IO) {
      runCatching {
        val ep = resolveGatewayEndpoint(activeRef, serverOverride)
          ?: error("未找到可用的弹幕服务器授权（请先登录 Jellyfin 服务器）")
        val url = "${ep.baseUrl}/sources?api_key=${URLEncoder.encode(ep.apiKey, "UTF-8")}"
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
          parseSourceConfigJson(JSONObject(body))
        }
      }
    }

  suspend fun saveSourceConfig(
    enabledSources: List<String>,
    mergeEnabled: Boolean,
    serverOverride: String,
  ): Result<DanmakuSourceConfig> =
    withContext(Dispatchers.IO) {
      runCatching {
        require(enabledSources.isNotEmpty()) { "至少需要启用 1 个弹幕源" }
        val ep = resolveGatewayEndpoint(activeRef, serverOverride)
          ?: error("未找到可用的弹幕服务器授权（请先登录 Jellyfin 服务器）")
        val url = "${ep.baseUrl}/sources?api_key=${URLEncoder.encode(ep.apiKey, "UTF-8")}"
        val payload =
          JSONObject().apply {
            put("enabled_sources", JSONArray(enabledSources))
            put("merge_enabled", mergeEnabled)
          }
        val req =
          Request
            .Builder()
            .url(url)
            .header("User-Agent", "mpvRx-Danmaku/1.0")
            .header("Accept", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        client.newCall(req).execute().use { resp ->
          val body = resp.body.string()
          if (!resp.isSuccessful) {
            val msg = runCatching { JSONObject(body).optString("error", "") }.getOrDefault("")
            error(msg.ifBlank { "HTTP ${resp.code}" })
          }
          parseSourceConfigJson(JSONObject(body))
        }
      }
    }

  private fun parseSourceConfigJson(root: JSONObject): DanmakuSourceConfig {
    if (!root.optBoolean("ok", false)) {
      error(root.optString("error", "弹幕源配置读取失败"))
    }
    val availArr = root.optJSONArray("available_sources") ?: JSONArray()
    val available =
      buildList {
        for (i in 0 until availArr.length()) {
          val o = availArr.optJSONObject(i) ?: continue
          val id = o.optString("id", "").trim()
          val label = o.optString("label", id).trim()
          val group = o.optString("group", "other").trim()
          if (id.isNotBlank()) add(DanmakuSourceOption(id = id, label = label, group = group))
        }
      }
    val enabledArr = root.optJSONArray("enabled_sources") ?: JSONArray()
    val enabledList =
      buildList {
        for (i in 0 until enabledArr.length()) {
          val id = enabledArr.optString(i, "").trim()
          if (id.isNotBlank()) add(id)
        }
      }
    return DanmakuSourceConfig(
      availableSources = available,
      enabledSources = enabledList,
      mergeEnabled = root.optBoolean("merge_enabled", false),
      mergePairs = root.optString("merge_pairs", ""),
    )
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
        aiMatched = false,
        autoMatchSkipped = false,
        skipReason = "",
        noMatchCached = false,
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
          fetchByMetadataInternal(newMeta, ep, forceRefresh = true, emitFinalState = true)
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

  private fun isAiAssistAllowed(): Boolean {
    val prefs = runCatching { GlobalContext.getOrNull()?.get<DanmakuPreferences>() }.getOrNull()
    return prefs?.aiAssistEnabled?.get() ?: true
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
        // Self-heal any corrupted cached metadata whose title was an opaque Base64/token string
        val storedItem =
          metadataStore.getItem(mediaKey)?.takeUnless {
            !it.manualOverride && DanmakuMetadataParser.looksLikeOpaqueToken(it.title)
          }

        // Priority 1: Explicit user manual override for this exact video
        if (storedItem != null && storedItem.manualOverride) {
          _activeMetadata.value = storedItem
          val ep = resolveGatewayEndpoint(parseJellyfinStream(rawPath), serverOverride)
          if (ep == null) {
            _state.value = DanmakuLoadState.Error(mediaKey, "请先登录 Jellyfin 服务器以授权弹幕中转")
            return@launch
          }
          fetchByMetadataInternal(storedItem, ep, forceRefresh = forceRefresh, emitFinalState = true)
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
          val outcome = fetchByMetadataInternal(inheritedMeta, ep, forceRefresh = forceRefresh, emitFinalState = false)
          if (!outcome.loaded) {
            handleMissWithOptionalAi(rawPath, displayTitle, inheritedMeta, ep, outcome)
          }
          return@launch
        }

        // Priority 3: Jellyfin stream (direct URL, persisted mapping, or decoded space-guard / Resume reverse lookup)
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
              title = if (DanmakuMetadataParser.looksLikeOpaqueToken(storedItem?.title.orEmpty())) parsed.title else (storedItem?.title ?: parsed.title),
              ids = (storedItem?.ids ?: DanmakuMetadataIds()).copy(jellyfinItemId = jfRef.itemId),
            )
          _activeMetadata.value = jfMeta
          val outcome = fetchByJellyfinInternal(jfRef, jfMeta, serverOverride, forceRefresh = forceRefresh, emitFinalState = false)
          if (!outcome.loaded) {
            val ep = resolveGatewayEndpoint(jfRef, serverOverride)
            if (ep != null) {
              handleMissWithOptionalAi(rawPath, displayTitle, jfMeta, ep, outcome)
            } else {
              emitFallbackMiss(jfRef.itemId, jfMeta.title, outcome)
            }
          }
          return@launch
        }

        // Priority 4: Local video or generic network stream via standardized auto-generated metadata (NO hashing)
        activeRef = null
        if (storedItem != null && storedItem.noMatchCached && !forceRefresh) {
          _activeMetadata.value = storedItem
          _state.value = DanmakuLoadState.Skipped(mediaKey, "已记录无匹配弹幕（可点刷新或手动指定）")
          return@launch
        }
        if (parsed.autoMatchSkipped) {
          _activeMetadata.value = parsed
          _state.value = DanmakuLoadState.Skipped(mediaKey, "${parsed.skipReason}，已跳过自动匹配（如需弹幕请手动指定）")
          return@launch
        }
        val autoMeta =
          if (storedItem != null && !storedItem.inheritedFromFolder) {
            if (forceRefresh && storedItem.noMatchCached) storedItem.copy(noMatchCached = false) else storedItem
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
        val outcome = fetchByMetadataInternal(autoMeta, ep, forceRefresh = forceRefresh, emitFinalState = false)
        if (!outcome.loaded) {
          handleMissWithOptionalAi(rawPath, displayTitle, autoMeta, ep, outcome)
        }
      }
  }

  private suspend fun handleMissWithOptionalAi(
    rawPath: String,
    displayTitle: String?,
    meta: DanmakuMetadata,
    endpoint: GatewayEndpoint,
    outcome: CommentsFetchOutcome,
  ) {
    if (outcome.errorMessage != null) {
      _state.value = DanmakuLoadState.Error(meta.mediaKey, outcome.errorMessage)
      return
    }
    if (isAiAssistAllowed()) {
      val aiService = runCatching { GlobalContext.getOrNull()?.get<AiService>() }.getOrNull()
      if (aiService != null && aiService.isConfiguredForAssistant()) {
        val aiOk = tryAiAssistedMatch(rawPath, displayTitle, meta, endpoint, aiService)
        if (aiOk) return
      }
    }
    emitFallbackMiss(meta.mediaKey, _activeMetadata.value?.title ?: meta.title, outcome)
  }

  private fun emitFallbackMiss(
    itemKey: String,
    title: String,
    outcome: CommentsFetchOutcome,
  ) {
    if (outcome.errorMessage != null) {
      _state.value = DanmakuLoadState.Error(itemKey, outcome.errorMessage)
    } else {
      _state.value = DanmakuLoadState.Empty(itemKey, title)
    }
  }

  /**
   * Sends episode naming context to mpvRx's built-in AiService, receives normalized anime metadata,
   * and automatically queries the danmaku gateway with the AI-resolved title(s) & episode.
   */
  private suspend fun tryAiAssistedMatch(
    rawPath: String,
    displayTitle: String?,
    currentMeta: DanmakuMetadata,
    endpoint: GatewayEndpoint,
    aiService: AiService,
    isManualTrigger: Boolean = false,
  ): Boolean {
    _state.value = DanmakuLoadState.Loading(currentMeta.mediaKey, "自动匹配无结果，正在调用 AI 辅助识别…")

    val decodedFileName = extractDecodedFileName(rawPath)
    val contextObj =
      JSONObject().apply {
        put("decoded_filename", decodedFileName)
        if (!displayTitle.isNullOrBlank()) put("display_title", displayTitle)
        if (!currentMeta.folderKey.isNullOrBlank()) {
          put("parent_folder", currentMeta.folderKey.substringAfterLast('/'))
        }
        put("parsed_title", currentMeta.title)
        put("parsed_season", currentMeta.season)
        put("parsed_episode", currentMeta.effectiveEpisode)
        if (currentMeta.year.isNotBlank()) put("parsed_year", currentMeta.year)
        put("parsed_is_movie", currentMeta.isMovie)
      }

    val instruction =
      """
      你是动画/影视弹幕匹配助手。根据提供的剧集文件名、文件夹名或标题信息，识别出对应的准确作品元数据，用于匹配弹弹play/B站弹幕库。
      必须严格只输出一个 JSON 对象（不要输出任何解释或 Markdown）：
      {
        "title": "最常用的简体中文正式译名（不含第X季后缀，尽量与B站/弹弹play一致）",
        "original_title": "日文或英文原名（未知留空）",
        "alt_titles": ["常见中文别名或含季数名称，最多2个"],
        "season": 1,
        "episode": 1,
        "year": "首播年份4位数字，未知留空",
        "is_movie": false
      }
      规则：
      1. 如果是剧场版/电影，is_movie 设为 true，episode 设为 1。
      2. 如果无法识别出有效作品名，title 返回空字符串 ""。
      """.trimIndent()

    val aiText =
      aiService
        .generateStructuredJson(instruction = instruction, userInput = contextObj.toString(), maxTokens = 400)
        .getOrElse { err ->
          Log.w(TAG, "AI danmaku match failed: ${err.message}")
          return false
        }

    val aiJson =
      runCatching {
        val start = aiText.indexOf('{')
        val end = aiText.lastIndexOf('}')
        if (start >= 0 && end > start) JSONObject(aiText.substring(start, end + 1)) else JSONObject(aiText)
      }.getOrNull() ?: return false

    val aiTitle = aiJson.optString("title", "").trim()
    val aiOrig = aiJson.optString("original_title", "").trim()
    val aiYear = aiJson.optString("year", "").trim().take(4)
    val aiSeason = aiJson.optInt("season", currentMeta.season).coerceAtLeast(1)
    val aiEpisode = aiJson.optInt("episode", currentMeta.effectiveEpisode).coerceAtLeast(1)
    val aiIsMovie = aiJson.optBoolean("is_movie", currentMeta.isMovie)

    val altTitles = mutableListOf<String>()
    val altArr = aiJson.optJSONArray("alt_titles")
    if (altArr != null) {
      for (i in 0 until altArr.length()) {
        val t = altArr.optString(i, "").trim()
        if (t.isNotBlank()) altTitles.add(t)
      }
    }

    val candidateTitles =
      listOf(aiTitle, *altTitles.toTypedArray(), aiOrig)
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .distinct()
        .take(3)
    if (candidateTitles.isEmpty()) {
      if (!isManualTrigger && currentMeta.sourceType != DanmakuMetadata.SOURCE_JELLYFIN) {
        val negMeta =
          currentMeta.copy(
            noMatchCached = true,
            updatedAt = System.currentTimeMillis() / 1000L,
          )
        _activeMetadata.value = negMeta
        metadataStore.putItem(negMeta)
      }
      return false
    }

    for (candTitle in candidateTitles) {
      _state.value = DanmakuLoadState.Loading(currentMeta.mediaKey, "AI 识别为「$candTitle」，正在拉取弹幕…")
      val aiMeta =
        currentMeta.copy(
          title = candTitle,
          originalTitle = aiOrig.ifBlank { currentMeta.originalTitle },
          season = aiSeason,
          episode = aiEpisode,
          year = aiYear.ifBlank { currentMeta.year },
          isMovie = aiIsMovie,
          episodeOffset = 0,
          ids = currentMeta.ids.copy(dandanAnimeId = null, dandanEpisodeId = null),
          manualOverride = false,
          aiMatched = true,
          autoMatchSkipped = false,
          skipReason = "",
          noMatchCached = false,
          updatedAt = System.currentTimeMillis() / 1000L,
        )
      val outcome = fetchByMetadataInternal(aiMeta, endpoint, forceRefresh = false, emitFinalState = false)
      if (outcome.loaded) {
        return true
      }
    }

    // Update activeMetadata with AI's best guess so the user sees it pre-filled in the manual picker
    val bestAiMeta =
      currentMeta.copy(
        title = candidateTitles.first(),
        originalTitle = aiOrig.ifBlank { currentMeta.originalTitle },
        season = aiSeason,
        episode = aiEpisode,
        year = aiYear.ifBlank { currentMeta.year },
        isMovie = aiIsMovie,
        aiMatched = true,
        updatedAt = System.currentTimeMillis() / 1000L,
      )
    _activeMetadata.value = bestAiMeta
    return false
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

      if (baseName.isNotEmpty() && !DanmakuMetadataParser.looksLikeOpaqueToken(baseName)) {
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
    DanmakuMetadataParser.decodeSpaceGuardMediaFileName(rawUrl)?.let { return it }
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
    emitFinalState: Boolean,
  ): CommentsFetchOutcome =
    try {
      val url = buildJellyfinCommentsUrl(ref, serverOverride, forceRefresh)
      val request =
        Request
          .Builder()
          .url(url)
          .header("User-Agent", "mpvRx-Danmaku/1.0")
          .header("Accept", "application/json")
          .build()
      executeCommentsRequest(request, ref.itemId, meta, emitFinalState)
    } catch (e: Exception) {
      Log.w(TAG, "Failed to load Jellyfin danmaku for ${ref.itemId}", e)
      val msg = e.message ?: "网络错误"
      if (emitFinalState) _state.value = DanmakuLoadState.Error(ref.itemId, msg)
      CommentsFetchOutcome(loaded = false, errorMessage = msg)
    }

  private fun fetchByMetadataInternal(
    meta: DanmakuMetadata,
    endpoint: GatewayEndpoint,
    forceRefresh: Boolean,
    emitFinalState: Boolean,
  ): CommentsFetchOutcome =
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
      executeCommentsRequest(request, meta.mediaKey, meta, emitFinalState)
    } catch (e: Exception) {
      Log.w(TAG, "Failed to match danmaku by metadata for ${meta.title}", e)
      val msg = e.message ?: "网络错误"
      if (emitFinalState) _state.value = DanmakuLoadState.Error(meta.mediaKey, msg)
      CommentsFetchOutcome(loaded = false, errorMessage = msg)
    }

  private fun executeCommentsRequest(
    request: Request,
    itemKey: String,
    meta: DanmakuMetadata,
    emitFinalState: Boolean,
  ): CommentsFetchOutcome {
    client.newCall(request).execute().use { resp ->
      val bodyStr = resp.body.string()
      if (!resp.isSuccessful) {
        val errMsg = runCatching { JSONObject(bodyStr).optString("error", "") }.getOrDefault("").ifBlank { "HTTP ${resp.code}" }
        if (emitFinalState) _state.value = DanmakuLoadState.Error(itemKey, errMsg)
        return CommentsFetchOutcome(loaded = false, errorMessage = errMsg)
      }
      val root = JSONObject(bodyStr)
      if (!root.optBoolean("ok", false)) {
        val errMsg = root.optString("error", "加载失败")
        if (emitFinalState) _state.value = DanmakuLoadState.Error(itemKey, errMsg)
        return CommentsFetchOutcome(loaded = false, errorMessage = errMsg)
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

      val arr = root.optJSONArray("comments")
      if (arr == null || arr.length() == 0) {
        _activeMetadata.value = enrichedMeta
        if (emitFinalState) _state.value = DanmakuLoadState.Empty(itemKey, enrichedMeta.title)
        return CommentsFetchOutcome(loaded = false)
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
        _activeMetadata.value = enrichedMeta
        if (emitFinalState) _state.value = DanmakuLoadState.Empty(itemKey, enrichedMeta.title)
        return CommentsFetchOutcome(loaded = false)
      }

      _activeMetadata.value = enrichedMeta
      metadataStore.putItem(enrichedMeta)
      _state.value =
        DanmakuLoadState.Loaded(
          itemId = itemKey,
          title = title,
          episode = episode,
          source = source,
          comments = list,
        )
      return CommentsFetchOutcome(loaded = true)
    }
  }
}
