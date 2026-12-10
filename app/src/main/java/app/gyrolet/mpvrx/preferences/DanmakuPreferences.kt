/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package app.gyrolet.mpvrx.preferences

import app.gyrolet.mpvrx.preferences.preference.PreferenceStore

class DanmakuPreferences(
  preferenceStore: PreferenceStore,
) {
  val enabled = preferenceStore.getBoolean("danmaku_enabled", true)
  // Default to the dedicated danmaku gateway; clear to blank to auto-use "<jellyfin_origin>/manage/danmaku"
  val serverUrl = preferenceStore.getString("danmaku_server_url", "https://danmaku.nihilhhl.lol")
  val fontFamily = preferenceStore.getString("danmaku_font_family", "sans_bold")
  val fontSizeSp = preferenceStore.getFloat("danmaku_font_size_sp", 18f)
  val opacity = preferenceStore.getFloat("danmaku_opacity", 0.84f)
  val displayArea = preferenceStore.getFloat("danmaku_display_area", 0.45f)
  val speedFactor = preferenceStore.getFloat("danmaku_speed_factor", 1.0f)
  val density = preferenceStore.getFloat("danmaku_density", 1.0f)
  val strokeWidthDp = preferenceStore.getFloat("danmaku_stroke_width_dp", 1.1f)
  val timeOffsetSec = preferenceStore.getFloat("danmaku_time_offset_sec", 0f)
  val boldText = preferenceStore.getBoolean("danmaku_bold_text", true)
  val blockTop = preferenceStore.getBoolean("danmaku_block_top", false)
  val blockBottom = preferenceStore.getBoolean("danmaku_block_bottom", false)
  val blockColor = preferenceStore.getBoolean("danmaku_block_color", false)
  val aiAssistEnabled = preferenceStore.getBoolean("danmaku_ai_assist_enabled", true)

  fun resetVisualDefaults() {
    fontFamily.delete()
    fontSizeSp.delete()
    opacity.delete()
    displayArea.delete()
    speedFactor.delete()
    density.delete()
    strokeWidthDp.delete()
    timeOffsetSec.delete()
    boldText.delete()
    blockTop.delete()
    blockBottom.delete()
    blockColor.delete()
  }
}
