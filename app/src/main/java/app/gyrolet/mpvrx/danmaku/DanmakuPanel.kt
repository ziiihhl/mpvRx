/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package app.gyrolet.mpvrx.danmaku

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.gyrolet.mpvrx.preferences.DanmakuPreferences
import app.gyrolet.mpvrx.preferences.preference.collectAsState
import app.gyrolet.mpvrx.presentation.components.SliderItem
import app.gyrolet.mpvrx.ui.components.IconSwitch
import app.gyrolet.mpvrx.ui.icons.Icon
import app.gyrolet.mpvrx.ui.icons.Icons
import app.gyrolet.mpvrx.ui.player.controls.components.panels.PlaybackPanel
import app.gyrolet.mpvrx.ui.player.controls.components.panels.PlaybackPanelHeader
import app.gyrolet.mpvrx.ui.player.controls.panelCardsColors
import app.gyrolet.mpvrx.ui.theme.AppConnectedShapeTokens
import app.gyrolet.mpvrx.ui.theme.ConnectedLayout
import app.gyrolet.mpvrx.ui.theme.rememberConnectedShape
import app.gyrolet.mpvrx.ui.theme.spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DanmakuPanel(
  onDismissRequest: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current
  val prefs = koinInject<DanmakuPreferences>()
  val enabled by prefs.enabled.collectAsState()
  val serverUrl by prefs.serverUrl.collectAsState()
  val fontFamily by prefs.fontFamily.collectAsState()
  val fontSizeSp by prefs.fontSizeSp.collectAsState()
  val opacity by prefs.opacity.collectAsState()
  val displayArea by prefs.displayArea.collectAsState()
  val speedFactor by prefs.speedFactor.collectAsState()
  val density by prefs.density.collectAsState()
  val strokeWidthDp by prefs.strokeWidthDp.collectAsState()
  val timeOffsetSec by prefs.timeOffsetSec.collectAsState()
  val boldText by prefs.boldText.collectAsState()
  val blockTop by prefs.blockTop.collectAsState()
  val blockBottom by prefs.blockBottom.collectAsState()
  val blockColor by prefs.blockColor.collectAsState()
  val aiAssistEnabled by prefs.aiAssistEnabled.collectAsState()

  val loadState by DanmakuManager.state.collectAsState()
  val activeMeta by DanmakuManager.activeMetadata.collectAsState()
  val scope = rememberCoroutineScope()
  var matcherExpanded by remember { mutableStateOf(false) }
  var searchQuery by remember(activeMeta?.mediaKey) { mutableStateOf(activeMeta?.title.orEmpty()) }
  var searching by remember { mutableStateOf(false) }
  var searchError by remember { mutableStateOf<String?>(null) }
  var searchResults by remember { mutableStateOf<List<DanmakuAnimeCandidate>>(emptyList()) }
  var selectedAnime by remember { mutableStateOf<DanmakuAnimeCandidate?>(null) }
  var loadingEpisodes by remember { mutableStateOf(false) }
  var episodeResults by remember { mutableStateOf<List<DanmakuEpisodeCandidate>>(emptyList()) }
  var applyToFolder by remember { mutableStateOf(true) }

  var sourcesExpanded by remember { mutableStateOf(false) }
  var sourceConfig by remember { mutableStateOf<DanmakuSourceConfig?>(null) }
  var selectedSources by remember { mutableStateOf<List<String>>(emptyList()) }
  var loadingSources by remember { mutableStateOf(false) }
  var savingSources by remember { mutableStateOf(false) }
  var sourceStatusMsg by remember { mutableStateOf<String?>(null) }

  LaunchedEffect(serverUrl) {
    loadingSources = true
    sourceStatusMsg = null
    DanmakuManager
      .fetchSourceConfig(serverUrl)
      .onSuccess { cfg ->
        sourceConfig = cfg
        selectedSources = cfg.enabledSources
      }.onFailure { err ->
        sourceStatusMsg = err.message
      }
    loadingSources = false
  }

  var fontListVersion by remember { mutableIntStateOf(0) }
  var fontImportMessage by remember { mutableStateOf<String?>(null) }
  val fontOptions = remember(context, fontListVersion) { DanmakuFonts.listAvailableOptions(context) }
  val fontPickerLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
      if (uris.isEmpty()) return@rememberLauncherForActivityResult
      scope.launch {
        fontImportMessage = "正在导入字体…"
        val imported =
          withContext(Dispatchers.IO) {
            DanmakuFonts.importFontsFromUris(context, uris)
          }
        if (imported.isNotEmpty()) {
          fontListVersion++
          prefs.fontFamily.set(imported.first().key)
          fontImportMessage = "已导入 ${imported.size} 款弹幕字体（独立目录，不影响内封字幕）"
        } else {
          fontImportMessage = "未导入有效字体（请选择 .ttf / .otf / .ttc 文件）"
        }
      }
    }
  var serverDraft by remember(serverUrl) { mutableStateOf(serverUrl) }

  PlaybackPanel(
    onDismissRequest = onDismissRequest,
    modifier = modifier,
    header = {
      PlaybackPanelHeader(
        title = "弹幕设置",
        onDismissRequest = onDismissRequest,
      )
    },
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.medium),
      verticalArrangement = Arrangement.spacedBy(AppConnectedShapeTokens.spacing),
    ) {
      // Card 0: Master switch + live status + reload
      Card(
        shape = rememberConnectedShape(0, 6, ConnectedLayout.Vertical),
        colors = panelCardsColors(),
      ) {
        Column(
          modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.medium),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = "原生弹幕渲染",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
              )
              val statusText =
                when (val st = loadState) {
                  DanmakuLoadState.Idle -> "支持 Jellyfin、播放记录与本地视频自动匹配"
                  is DanmakuLoadState.Loading -> st.message
                  is DanmakuLoadState.Loaded -> {
                    val ep = if (st.episode.isNotBlank()) " #${st.episode}" else ""
                    val src = if (st.source.isNotBlank()) " · ${st.source}" else ""
                    "${st.title}$ep · ${st.comments.size} 条$src"
                  }
                  is DanmakuLoadState.Empty -> "未找到本集弹幕（${st.title}）"
                  is DanmakuLoadState.Skipped -> st.reason
                  is DanmakuLoadState.Error -> "加载失败：${st.message}"
                }
              Text(
                text = statusText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
              )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
              IconButton(onClick = { DanmakuManager.reload(serverUrl, forceRefresh = true) }) {
                Icon(Icons.RoundedFilled.Refresh, contentDescription = "刷新弹幕")
              }
              IconSwitch(
                checked = enabled,
                onCheckedChange = { prefs.enabled.set(it) },
              )
            }
          }
        }
      }

      // Card 1: Standardized Metadata & Manual Anime Matcher (hash-free, local + Jellyfin)
      Card(
        shape = rememberConnectedShape(1, 6, ConnectedLayout.Vertical),
        colors = panelCardsColors(),
      ) {
        Column(
          modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.medium),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = "番剧匹配（规范元数据）",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
              )
              val metaSummary =
                activeMeta?.let { m ->
                  val modeLabel =
                    when {
                      m.manualOverride -> "手动指定"
                      m.inheritedFromFolder -> "目录继承"
                      m.aiMatched -> "AI 辅助识别"
                      m.autoMatchSkipped -> "已跳过自动匹配"
                      m.noMatchCached -> "已记录无匹配"
                      m.sourceType == DanmakuMetadata.SOURCE_JELLYFIN -> "Jellyfin"
                      else -> "本地自动解析"
                    }
                  val epLabel = if (m.isMovie) "剧场版" else "S${m.season}E${m.effectiveEpisode}"
                  val yearPart = if (m.year.isNotBlank()) " (${m.year})" else ""
                  "${m.title}$yearPart · $epLabel · $modeLabel"
                } ?: "尚未生成当前视频元数据"
              Text(
                text = metaSummary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
              )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
              TextButton(
                onClick = { DanmakuManager.triggerAiMatch(serverUrl) },
                enabled = enabled && loadState !is DanmakuLoadState.Loading,
              ) {
                Text("AI 识别")
              }
              TextButton(
                onClick = {
                  matcherExpanded = !matcherExpanded
                  if (matcherExpanded && searchQuery.isBlank()) {
                    searchQuery = activeMeta?.title.orEmpty()
                  }
                },
                enabled = enabled,
              ) {
                Text(if (matcherExpanded) "收起" else "指定番剧")
              }
            }
          }

          DanmakuToggleRow("无结果时自动启用 AI 辅助匹配", aiAssistEnabled, enabled) {
            prefs.aiAssistEnabled.set(it)
          }

          if (
            activeMeta?.manualOverride == true ||
              activeMeta?.inheritedFromFolder == true ||
              activeMeta?.aiMatched == true ||
              activeMeta?.noMatchCached == true
          ) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.End,
            ) {
              TextButton(
                onClick = {
                  DanmakuManager.resetManualMatch(serverUrl)
                  selectedAnime = null
                  episodeResults = emptyList()
                },
                enabled = enabled,
              ) {
                Text("恢复自动匹配")
              }
            }
          }

          if (matcherExpanded) {
            HorizontalDivider()
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("输入番剧名称搜索") },
                singleLine = true,
                modifier = Modifier.weight(1f),
              )
              Button(
                onClick = {
                  val kw = searchQuery.trim()
                  if (kw.isEmpty()) return@Button
                  scope.launch {
                    searching = true
                    searchError = null
                    selectedAnime = null
                    episodeResults = emptyList()
                    DanmakuManager
                      .searchAnimes(kw, serverUrl)
                      .onSuccess { list ->
                        searchResults = list
                        if (list.isEmpty()) searchError = "未找到匹配番剧"
                      }.onFailure { err ->
                        searchError = err.message ?: "搜索失败"
                      }
                    searching = false
                  }
                },
                enabled = enabled && !searching,
              ) {
                Text(if (searching) "搜索中" else "搜索")
              }
            }

            if (!searchError.isNullOrBlank()) {
              Text(
                text = searchError!!,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
              )
            }

            if (searchResults.isNotEmpty()) {
              Text(
                text = "1. 选择番剧（共 ${searchResults.size} 个结果）",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
              FlowRow(
                modifier =
                  Modifier
                    .fillMaxWidth()
                    .heightIn(max = 180.dp)
                    .verticalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
              ) {
                searchResults.forEach { anime ->
                  val yearSuffix = if (anime.year.isNotBlank()) " (${anime.year})" else ""
                  val typeSuffix = if (anime.type.isNotBlank()) " · ${anime.type}" else ""
                  FilterChip(
                    selected = selectedAnime?.animeId == anime.animeId,
                    onClick = {
                      selectedAnime = anime
                      scope.launch {
                        loadingEpisodes = true
                        searchError = null
                        episodeResults = emptyList()
                        DanmakuManager
                          .getAnimeEpisodes(anime.animeId, serverUrl)
                          .onSuccess { eps ->
                            episodeResults = eps
                            if (eps.isEmpty()) searchError = "该番剧暂无分集列表"
                          }.onFailure { err ->
                            searchError = err.message ?: "获取分集失败"
                          }
                        loadingEpisodes = false
                      }
                    },
                    label = {
                      Text(
                        text = "${anime.title}$yearSuffix$typeSuffix",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                      )
                    },
                  )
                }
              }
            }

            val pickedAnime = selectedAnime
            if (pickedAnime != null) {
              if (!activeMeta?.folderKey.isNullOrBlank()) {
                DanmakuToggleRow(
                  label = "套用到同文件夹全部集数",
                  checked = applyToFolder,
                  enabled = enabled,
                ) { applyToFolder = it }
              }
              if (loadingEpisodes) {
                Text(
                  text = "正在加载分集列表…",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              } else if (episodeResults.isNotEmpty()) {
                val targetEp = activeMeta?.effectiveEpisode
                Text(
                  text = "2. 选择对应集数（点选后自动生成规范元数据并重载弹幕）",
                  style = MaterialTheme.typography.labelMedium,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                  modifier =
                    Modifier
                      .fillMaxWidth()
                      .heightIn(max = 180.dp)
                      .verticalScroll(rememberScrollState()),
                  horizontalArrangement = Arrangement.spacedBy(6.dp),
                  verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                  episodeResults.forEach { ep ->
                    val isCurrent = targetEp != null && ep.parsedNumber == targetEp
                    FilterChip(
                      selected = isCurrent,
                      onClick = {
                        DanmakuManager.applyManualMatch(
                          anime = pickedAnime,
                          episode = ep,
                          applyToFolder = applyToFolder,
                          serverOverride = serverUrl,
                        )
                        matcherExpanded = false
                      },
                      label = {
                        Text(
                          text = "第${ep.episodeNumber}集",
                          maxLines = 1,
                        )
                      },
                    )
                  }
                }
              }
            }
          }
        }
      }

      // Card 2: Danmaku Sources & Multi-Source Merge
      Card(
        shape = rememberConnectedShape(2, 6, ConnectedLayout.Vertical),
        colors = panelCardsColors(),
      ) {
        Column(
          modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.medium),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = "弹幕源配置",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
              )
              val srcSummary =
                when {
                  loadingSources -> "正在读取服务器弹幕源…"
                  sourceConfig != null -> {
                    val modeText = if (selectedSources.size > 1) "自动合并" else "单源模式"
                    "已选 ${selectedSources.size} 个源 · $modeText"
                  }
                  !sourceStatusMsg.isNullOrBlank() -> sourceStatusMsg!!
                  else -> "点此展开选择弹幕源"
                }
              Text(
                text = srcSummary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
              )
            }
            TextButton(
              onClick = { sourcesExpanded = !sourcesExpanded },
              enabled = enabled,
            ) {
              Text(if (sourcesExpanded) "收起" else "选择源")
            }
          }

          if (sourcesExpanded) {
            HorizontalDivider()
            val cfg = sourceConfig
            if (cfg == null) {
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Text(
                  text = sourceStatusMsg ?: "未能读取服务器弹幕源列表",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.error,
                  modifier = Modifier.weight(1f),
                )
                TextButton(
                  onClick = {
                    scope.launch {
                      loadingSources = true
                      sourceStatusMsg = null
                      DanmakuManager
                        .fetchSourceConfig(serverUrl)
                        .onSuccess { loaded ->
                          sourceConfig = loaded
                          selectedSources = loaded.enabledSources
                        }.onFailure { err ->
                          sourceStatusMsg = err.message
                        }
                      loadingSources = false
                    }
                  },
                ) {
                  Text("重试")
                }
              }
            } else {
              Text(
                text = "多选时自动合并去重，单选时仅拉取该源",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
              FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
              ) {
                cfg.availableSources.forEach { src ->
                  val isSelected = src.id in selectedSources
                  FilterChip(
                    selected = isSelected,
                    onClick = {
                      selectedSources =
                        if (isSelected) {
                          if (selectedSources.size > 1) selectedSources - src.id else selectedSources
                        } else {
                          val nextSet = (selectedSources + src.id).toSet()
                          cfg.availableSources.map { it.id }.filter { it in nextSet }
                        }
                    },
                    enabled = enabled && !savingSources,
                    label = {
                      Text(
                        text = src.label,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                      )
                    },
                  )
                }
              }
              if (!sourceStatusMsg.isNullOrBlank()) {
                Text(
                  text = sourceStatusMsg!!,
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.primary,
                )
              }
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
              ) {
                OutlinedButton(
                  onClick = {
                    selectedSources = listOf("bilibili", "bahamut", "dandan", "animeko", "tencent", "iqiyi", "youku", "douban", "renren", "360")
                  },
                  enabled = enabled && !savingSources,
                ) {
                  Text("推荐组合")
                }
                Button(
                  onClick = {
                    scope.launch {
                      savingSources = true
                      sourceStatusMsg = "正在保存并热重载弹幕源…"
                      DanmakuManager
                        .saveSourceConfig(selectedSources, selectedSources.size > 1, serverUrl)
                        .onSuccess { updated ->
                          sourceConfig = updated
                          selectedSources = updated.enabledSources
                          // Wait briefly for danmu-api .env hot-reload before refreshing current episode
                          delay(1200)
                          DanmakuManager.reload(serverUrl, forceRefresh = true)
                          sourceStatusMsg = "已保存并重载弹幕（${updated.enabledSources.size} 个源）"
                        }.onFailure { err ->
                          sourceStatusMsg = "保存失败：${err.message}"
                        }
                      savingSources = false
                    }
                  },
                  enabled = enabled && !savingSources && selectedSources.isNotEmpty(),
                ) {
                  Text(if (savingSources) "应用中…" else "保存并重载")
                }
              }
            }
          }
        }
      }

      // Card 3: Real-time Visual & Motion Sliders (0ms instant response)
      Card(
        shape = rememberConnectedShape(3, 6, ConnectedLayout.Vertical),
        colors = panelCardsColors(),
      ) {
        Column(
          modifier = Modifier.fillMaxWidth().padding(vertical = MaterialTheme.spacing.small),
        ) {
          SliderItem(
            label = "字号大小",
            value = fontSizeSp,
            valueText = "${fontSizeSp.roundToInt()} sp",
            onChange = { prefs.fontSizeSp.set((it * 2f).roundToInt() / 2f) },
            min = 12f,
            max = 30f,
            steps = 35,
            enabled = enabled,
            icon = { Icon(Icons.RoundedFilled.FormatSize, contentDescription = null) },
          )
          SliderItem(
            label = "不透明度",
            value = opacity,
            valueText = "${(opacity * 100f).roundToInt()}%",
            onChange = { prefs.opacity.set((it * 20f).roundToInt() / 20f) },
            min = 0.20f,
            max = 1.00f,
            steps = 15,
            enabled = enabled,
            icon = { Icon(Icons.RoundedFilled.Opacity, contentDescription = null) },
          )
          SliderItem(
            label = "显示区域",
            value = displayArea,
            valueText = "上半屏 ${(displayArea * 100f).roundToInt()}%",
            onChange = { prefs.displayArea.set((it * 20f).roundToInt() / 20f) },
            min = 0.20f,
            max = 1.00f,
            steps = 15,
            enabled = enabled,
            icon = { Icon(Icons.RoundedFilled.AspectRatio, contentDescription = null) },
          )
          SliderItem(
            label = "滚动速度",
            value = speedFactor,
            valueText = String.format("%.2fx", speedFactor),
            onChange = { prefs.speedFactor.set((it * 20f).roundToInt() / 20f) },
            min = 0.50f,
            max = 2.00f,
            steps = 29,
            enabled = enabled,
            icon = { Icon(Icons.RoundedFilled.Speed, contentDescription = null) },
          )
          SliderItem(
            label = "同屏密度",
            value = density,
            valueText = "${(density * 100f).roundToInt()}%",
            onChange = { prefs.density.set((it * 20f).roundToInt() / 20f) },
            min = 0.25f,
            max = 1.00f,
            steps = 14,
            enabled = enabled,
            icon = { Icon(Icons.RoundedFilled.ViewList, contentDescription = null) },
          )
          SliderItem(
            label = "描边粗细",
            value = strokeWidthDp,
            valueText = String.format("%.1f dp", strokeWidthDp),
            onChange = { prefs.strokeWidthDp.set((it * 10f).roundToInt() / 10f) },
            min = 0.0f,
            max = 3.0f,
            steps = 29,
            enabled = enabled,
            icon = { Icon(Icons.RoundedFilled.BorderColor, contentDescription = null) },
          )
          SliderItem(
            label = "时间轴偏移",
            value = timeOffsetSec,
            valueText = String.format("%+.1f s", timeOffsetSec),
            onChange = { prefs.timeOffsetSec.set((it * 2f).roundToInt() / 2f) },
            min = -15f,
            max = 15f,
            steps = 59,
            enabled = enabled,
            icon = { Icon(Icons.RoundedFilled.Timer, contentDescription = null) },
          )
          if (timeOffsetSec != 0f) {
            Row(
              modifier = Modifier.fillMaxWidth().padding(horizontal = MaterialTheme.spacing.medium),
              horizontalArrangement = Arrangement.End,
            ) {
              TextButton(onClick = { prefs.timeOffsetSec.set(0f) }) {
                Text("偏移归零")
              }
            }
          }
        }
      }

      // Card 4: Font picker + Filters & Typography toggles
      Card(
        shape = rememberConnectedShape(4, 6, ConnectedLayout.Vertical),
        colors = panelCardsColors(),
      ) {
        Column(
          modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.medium),
          verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Text(
              text = "弹幕字体",
              style = MaterialTheme.typography.titleSmall,
              fontWeight = FontWeight.Medium,
            )
            TextButton(
              onClick = { fontPickerLauncher.launch(arrayOf("*/*")) },
              enabled = enabled,
            ) {
              Text("+ 导入字体")
            }
          }
          if (!fontImportMessage.isNullOrBlank()) {
            Text(
              text = fontImportMessage!!,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.primary,
            )
          }
          FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            fontOptions.forEach { opt ->
              FilterChip(
                selected = fontFamily == opt.key,
                onClick = { prefs.fontFamily.set(opt.key) },
                enabled = enabled,
                label = {
                  Text(
                    text = opt.label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                  )
                },
              )
            }
          }
          DanmakuToggleRow("粗体文字（B站风格）", boldText, enabled) { prefs.boldText.set(it) }
          DanmakuToggleRow("屏蔽顶部固定弹幕", blockTop, enabled) { prefs.blockTop.set(it) }
          DanmakuToggleRow("屏蔽底部固定弹幕", blockBottom, enabled) { prefs.blockBottom.set(it) }
          DanmakuToggleRow("屏蔽彩色弹幕（统一白色）", blockColor, enabled) { prefs.blockColor.set(it) }
        }
      }

      // Card 5: Custom server URL + Reset defaults
      Card(
        shape = rememberConnectedShape(5, 6, ConnectedLayout.Vertical),
        colors = panelCardsColors(),
      ) {
        Column(
          modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.medium),
          verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Text(
            text = "弹幕服务器地址",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Medium,
          )
          OutlinedTextField(
            value = serverDraft,
            onValueChange = { serverDraft = it },
            placeholder = { Text("默认 https://danmaku.nihilhhl.lol（留空则走 Jellyfin 同源）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
          )
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
          ) {
            OutlinedButton(onClick = { prefs.resetVisualDefaults() }) {
              Text("恢复默认样式")
            }
            OutlinedButton(
              onClick = {
                val cleaned = serverDraft.trim()
                prefs.serverUrl.set(cleaned)
                DanmakuManager.reload(cleaned, forceRefresh = false)
              },
            ) {
              Text("保存并重载")
            }
          }
        }
      }
    }
  }
}

@Composable
private fun DanmakuToggleRow(
  label: String,
  checked: Boolean,
  enabled: Boolean,
  onCheckedChange: (Boolean) -> Unit,
) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.bodyMedium,
      color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    IconSwitch(
      checked = checked,
      onCheckedChange = onCheckedChange,
      enabled = enabled,
    )
  }
}
