/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package app.gyrolet.mpvrx.danmaku

import android.util.Log
import app.gyrolet.mpvrx.network.SharedHttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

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

object DanmakuManager {
  private const val TAG = "DanmakuManager"
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val client by lazy {
    SharedHttpClient.derive {
      connectTimeout(15, TimeUnit.SECONDS)
      readTimeout(45, TimeUnit.SECONDS)
    }
  }

  private val _state = MutableStateFlow<DanmakuLoadState>(DanmakuLoadState.Idle)
  val state: StateFlow<DanmakuLoadState> = _state.asStateFlow()

  @Volatile private var activeRef: JellyfinStreamRef? = null
  @Volatile private var activeKey: String? = null
  @Volatile private var fetchJob: Job? = null

  private val streamMappings = ConcurrentHashMap<String, JellyfinStreamRef>()

  private val originRegex = Regex("^(https?://[^/]+)", RegexOption.IGNORE_CASE)
  private val itemRegex = Regex("/(?:videos|items)/([A-Fa-f0-9-]{16,64})/", RegexOption.IGNORE_CASE)
  private val apiKeyRegex = Regex("[?&](?:api_key|token)=([^&#]+)", RegexOption.IGNORE_CASE)

  fun registerStreamMapping(
    streamUrl: String,
    origin: String,
    itemId: String,
    apiKey: String,
  ) {
    if (streamUrl.isBlank() || origin.isBlank() || itemId.isBlank() || apiKey.isBlank()) return
    if (streamMappings.size > 512) {
      streamMappings.clear()
    }
    streamMappings[streamUrl] = JellyfinStreamRef(origin = origin, itemId = itemId, apiKey = apiKey)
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
  ) {
    val ref = parseJellyfinStream(rawPath)
    if (ref == null) {
      if (rawPath.isNullOrBlank()) {
        clear()
      }
      return
    }
    val key = "${ref.itemId}|${serverOverride.trim()}"
    if (key == activeKey && _state.value !is DanmakuLoadState.Error) {
      return
    }
    activeRef = ref
    activeKey = key
    fetch(ref, serverOverride, forceRefresh = false)
  }

  fun reload(
    serverOverride: String,
    forceRefresh: Boolean = true,
  ) {
    val ref = activeRef ?: return
    activeKey = "${ref.itemId}|${serverOverride.trim()}"
    fetch(ref, serverOverride, forceRefresh = forceRefresh)
  }

  fun clear() {
    fetchJob?.cancel()
    fetchJob = null
    activeRef = null
    activeKey = null
    _state.value = DanmakuLoadState.Idle
  }

  private fun buildCommentsUrl(
    ref: JellyfinStreamRef,
    serverOverride: String,
    forceRefresh: Boolean,
  ): String {
    val custom = serverOverride.trim().trimEnd('/')
    val base =
      if (custom.isNotEmpty()) {
        custom
      } else {
        "${ref.origin}/manage/danmaku"
      }
    val encodedKey = URLEncoder.encode(ref.apiKey, "UTF-8")
    val refreshParam = if (forceRefresh) "&refresh=1" else ""
    return "$base/jellyfin/${ref.itemId}/comments.json?api_key=$encodedKey$refreshParam"
  }

  private fun fetch(
    ref: JellyfinStreamRef,
    serverOverride: String,
    forceRefresh: Boolean,
  ) {
    fetchJob?.cancel()
    _state.value = DanmakuLoadState.Loading(ref.itemId)
    fetchJob =
      scope.launch {
        try {
          val url = buildCommentsUrl(ref, serverOverride, forceRefresh)
          val request =
            Request
              .Builder()
              .url(url)
              .header("User-Agent", "mpvRx-Danmaku/1.0")
              .header("Accept", "application/json")
              .build()
          client.newCall(request).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
              _state.value = DanmakuLoadState.Error(ref.itemId, "HTTP ${resp.code}")
              return@launch
            }
            val root = JSONObject(bodyStr)
            if (!root.optBoolean("ok", false)) {
              _state.value = DanmakuLoadState.Error(ref.itemId, root.optString("error", "加载失败"))
              return@launch
            }
            val title = root.optString("title", "")
            val episode = root.optString("episode", "")
            val source = root.optString("source", "")
            val arr = root.optJSONArray("comments")
            if (arr == null || arr.length() == 0) {
              _state.value = DanmakuLoadState.Empty(ref.itemId, title)
              return@launch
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
              _state.value = DanmakuLoadState.Empty(ref.itemId, title)
            } else {
              _state.value =
                DanmakuLoadState.Loaded(
                  itemId = ref.itemId,
                  title = title,
                  episode = episode,
                  source = source,
                  comments = list,
                )
            }
          }
        } catch (e: Exception) {
          Log.w(TAG, "Failed to load danmaku for ${ref.itemId}", e)
          _state.value = DanmakuLoadState.Error(ref.itemId, e.message ?: "网络错误")
        }
      }
  }
}
