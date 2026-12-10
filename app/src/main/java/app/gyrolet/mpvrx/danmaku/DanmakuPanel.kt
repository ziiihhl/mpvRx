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
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import app.gyrolet.mpvrx.ui.player.controls.components.panels.DraggablePanel
import app.gyrolet.mpvrx.ui.player.controls.components.panels.DraggablePanelHeader
import app.gyrolet.mpvrx.ui.player.controls.panelCardsColors
import app.gyrolet.mpvrx.ui.theme.AppConnectedShapeTokens
import app.gyrolet.mpvrx.ui.theme.ConnectedLayout
import app.gyrolet.mpvrx.ui.theme.rememberConnectedShape
import app.gyrolet.mpvrx.ui.theme.spacing
import kotlinx.coroutines.Dispatchers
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

  val loadState by DanmakuManager.state.collectAsState()
  val scope = rememberCoroutineScope()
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

  DraggablePanel(
    modifier = modifier,
    header = {
      DraggablePanelHeader(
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
        shape = rememberConnectedShape(0, 4, ConnectedLayout.Vertical),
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
                  DanmakuLoadState.Idle -> "播放 Jellyfin 视频时自动加载"
                  is DanmakuLoadState.Loading -> "正在拉取弹幕…"
                  is DanmakuLoadState.Loaded -> {
                    val ep = if (st.episode.isNotBlank()) " #${st.episode}" else ""
                    val src = if (st.source.isNotBlank()) " · ${st.source}" else ""
                    "${st.title}$ep · ${st.comments.size} 条$src"
                  }
                  is DanmakuLoadState.Empty -> "未找到本集弹幕（${st.title}）"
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

      // Card 1: Real-time Visual & Motion Sliders (0ms instant response)
      Card(
        shape = rememberConnectedShape(1, 4, ConnectedLayout.Vertical),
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

      // Card 2: Font picker + Filters & Typography toggles
      Card(
        shape = rememberConnectedShape(2, 4, ConnectedLayout.Vertical),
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

      // Card 3: Custom server URL + Reset defaults
      Card(
        shape = rememberConnectedShape(3, 4, ConnectedLayout.Vertical),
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
            placeholder = { Text("留空自动使用当前 Jellyfin /manage/danmaku") },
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
