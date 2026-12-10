/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package app.gyrolet.mpvrx.danmaku

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gyrolet.mpvrx.preferences.DanmakuPreferences
import app.gyrolet.mpvrx.preferences.preference.collectAsState
import app.gyrolet.mpvrx.ui.player.PlaybackSession
import org.koin.compose.koinInject
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val MAX_DANMAKU_BITMAP_WIDTH = 4096
private const val MAX_DANMAKU_BITMAP_HEIGHT = 512

private class ActiveDanmaku(
  val comment: DanmakuComment,
  val mode: Int, // 1 = R2L, 4 = BOT, 5 = TOP
  val lane: Int,
  val spawnTimeSec: Double,
  val durationSec: Double,
  val measuredWidthPx: Float,
  var cachedBitmap: Bitmap? = null,
  var bitmapPadLeftPx: Float = 0f,
  var bitmapPadTopPx: Float = 0f,
  var bitmapStyleGeneration: Int = -1,
) {
  fun recycleBitmap() {
    cachedBitmap?.let { bmp ->
      if (!bmp.isRecycled) bmp.recycle()
    }
    cachedBitmap = null
    bitmapStyleGeneration = -1
  }
}

private class DanmakuRendererState {
  val fillPaint =
    Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
      style = Paint.Style.FILL
      textAlign = Paint.Align.LEFT
    }
  val strokePaint =
    Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
      style = Paint.Style.STROKE
      strokeJoin = Paint.Join.ROUND
      strokeCap = Paint.Cap.ROUND
      textAlign = Paint.Align.LEFT
    }

  val activeItems = ArrayList<ActiveDanmaku>(96)
  val recentTextTimes = HashMap<String, Double>(256)

  var comments: List<DanmakuComment> = emptyList()
  var nextIndex: Int = 0

  // Smooth 60/120Hz playback clock interpolated between mpv time-pos emissions
  var anchorVideoSec: Double = 0.0
  var anchorFrameNanos: Long = 0L
  var smoothVideoSec: Double = 0.0
  var lastMpvPos: Double = Double.NaN
  var clockInitialized: Boolean = false

  // Track last layout/style metrics so cached bitmaps invalidate only on actual style changes
  var lastFontSizePx: Float = -1f
  var lastStrokeWidthPx: Float = -1f
  var lastOpacity: Float = -1f
  var lastTypeface: Typeface? = null
  var lastBlockColor: Boolean = false
  var styleGeneration: Int = 0
  var lastVideoRect: RectF = RectF()
  private val bitmapDrawPaint = Paint(Paint.FILTER_BITMAP_FLAG)

  fun updateComments(newComments: List<DanmakuComment>) {
    if (comments === newComments) return
    comments = newComments
    resetAt(smoothVideoSec)
  }

  fun configurePaints(
    fontSizePx: Float,
    strokeWidthPx: Float,
    opacity: Float,
    typeface: Typeface,
    blockColor: Boolean,
  ) {
    val changed =
      fontSizePx != lastFontSizePx ||
        strokeWidthPx != lastStrokeWidthPx ||
        opacity != lastOpacity ||
        typeface !== lastTypeface ||
        blockColor != lastBlockColor
    if (!changed) return

    fillPaint.textSize = fontSizePx
    fillPaint.typeface = typeface
    strokePaint.textSize = fontSizePx
    strokePaint.typeface = typeface
    strokePaint.strokeWidth = strokeWidthPx
    val fillAlpha = (opacity.coerceIn(0.15f, 1f) * 255f).roundToInt()
    val strokeAlpha = (fillAlpha * 0.72f).roundToInt().coerceIn(0, 255)
    val shadowAlpha = (fillAlpha * 0.58f).roundToInt().coerceIn(0, 255)
    strokePaint.color = AndroidColor.argb(strokeAlpha, 0, 0, 0)
    val shadowRadius = max(1.5f, fontSizePx * 0.055f)
    val shadowOffset = max(1.0f, fontSizePx * 0.032f)
    strokePaint.setShadowLayer(
      shadowRadius,
      shadowOffset,
      shadowOffset,
      AndroidColor.argb(shadowAlpha, 0, 0, 0),
    )

    lastFontSizePx = fontSizePx
    lastStrokeWidthPx = strokeWidthPx
    lastOpacity = opacity
    lastTypeface = typeface
    lastBlockColor = blockColor
    styleGeneration++
  }

  fun releaseBitmaps() {
    for (idx in 0 until activeItems.size) {
      activeItems[idx].recycleBitmap()
    }
  }

  fun resetAt(videoSec: Double) {
    releaseBitmaps()
    activeItems.clear()
    recentTextTimes.clear()
    nextIndex = findStartIndex(videoSec)
  }

  private fun ensureItemBitmap(
    item: ActiveDanmaku,
    fontSizePx: Float,
    fillAlpha: Int,
    blockColor: Boolean,
    fontMetrics: Paint.FontMetrics,
  ): Bitmap? {
    val existing = item.cachedBitmap
    if (existing != null && !existing.isRecycled && item.bitmapStyleGeneration == styleGeneration) {
      return existing
    }
    item.recycleBitmap()

    val strokePad = strokePaint.strokeWidth * 0.6f
    val shadowRadius = max(1.5f, fontSizePx * 0.055f)
    val shadowOffset = max(1.0f, fontSizePx * 0.032f)
    val padLeft = ceil(strokePad + shadowRadius + 2f)
    val padTop = ceil(strokePad + shadowRadius + 2f)
    val padRight = ceil(strokePad + shadowRadius + shadowOffset + 3f)
    val padBottom = ceil(strokePad + shadowRadius + shadowOffset + 3f)

    val textHeight = (fontMetrics.descent - fontMetrics.ascent).coerceAtLeast(fontSizePx)
    val bmpW = ceil(item.measuredWidthPx + padLeft + padRight).toInt()
    val bmpH = ceil(textHeight + padTop + padBottom).toInt()
    if (bmpW <= 0 || bmpH <= 0 || bmpW > MAX_DANMAKU_BITMAP_WIDTH || bmpH > MAX_DANMAKU_BITMAP_HEIGHT) {
      return null
    }

    return try {
      val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
      val offscreen = AndroidCanvas(bmp)
      val baselineY = padTop - fontMetrics.ascent
      val rgb = if (blockColor) 0xFFFFFF else item.comment.colorRgb
      fillPaint.color =
        AndroidColor.argb(
          fillAlpha,
          (rgb shr 16) and 0xFF,
          (rgb shr 8) and 0xFF,
          rgb and 0xFF,
        )
      if (strokePaint.strokeWidth > 0.1f) {
        offscreen.drawText(item.comment.text, padLeft, baselineY, strokePaint)
      }
      offscreen.drawText(item.comment.text, padLeft, baselineY, fillPaint)
      item.cachedBitmap = bmp
      item.bitmapPadLeftPx = padLeft
      item.bitmapPadTopPx = padTop
      item.bitmapStyleGeneration = styleGeneration
      bmp
    } catch (_: OutOfMemoryError) {
      null
    }
  }

  private fun findStartIndex(targetSec: Double): Int {
    val list = comments
    if (list.isEmpty()) return 0
    var lo = 0
    var hi = list.size
    while (lo < hi) {
      val mid = (lo + hi) ushr 1
      if (list[mid].timeSec < targetSec) lo = mid + 1 else hi = mid
    }
    return lo
  }

  fun updateClock(
    frameNanos: Long,
    mpvPosSec: Double?,
    paused: Boolean,
    speed: Double,
    timeOffsetSec: Double,
  ) {
    val effectiveSpeed = speed.coerceIn(0.25, 4.0)
    if (mpvPosSec != null && mpvPosSec.isFinite() && mpvPosSec >= 0.0) {
      val target = mpvPosSec - timeOffsetSec
      if (!clockInitialized) {
        anchorVideoSec = target
        anchorFrameNanos = frameNanos
        smoothVideoSec = target
        lastMpvPos = mpvPosSec
        clockInitialized = true
        resetAt(max(0.0, target - 1.5))
        return
      }
      val predicted =
        if (paused) {
          smoothVideoSec
        } else {
          anchorVideoSec + ((frameNanos - anchorFrameNanos) * 1e-9) * effectiveSpeed
        }
      val drift = target - predicted
      if (abs(drift) > 0.45) {
        // User seeked or playback jumped: snap immediately & re-index
        anchorVideoSec = target
        anchorFrameNanos = frameNanos
        smoothVideoSec = target
        lastMpvPos = mpvPosSec
        resetAt(max(0.0, target - 0.5))
        return
      }
      if (mpvPosSec != lastMpvPos) {
        // Gentle phase-lock prevents clock drift without causing 24Hz stutter
        val blended = predicted + drift * 0.22
        anchorVideoSec = blended
        anchorFrameNanos = frameNanos
        smoothVideoSec = blended
        lastMpvPos = mpvPosSec
      } else {
        smoothVideoSec = if (paused) anchorVideoSec else predicted
      }
    } else if (clockInitialized && !paused) {
      smoothVideoSec = anchorVideoSec + ((frameNanos - anchorFrameNanos) * 1e-9) * effectiveSpeed
    } else if (paused && clockInitialized) {
      anchorVideoSec = smoothVideoSec
      anchorFrameNanos = frameNanos
    }
  }

  fun stepAndDraw(
    canvas: android.graphics.Canvas,
    clipRect: RectF,
    fontSizePx: Float,
    opacity: Float,
    displayArea: Float,
    speedFactor: Float,
    density: Float,
    blockTop: Boolean,
    blockBottom: Boolean,
    blockColor: Boolean,
  ) {
    val width = clipRect.width()
    val height = clipRect.height()
    if (width <= 10f || height <= 10f) return

    val now = smoothVideoSec
    // Purge expired items and recycle their cached bitmaps
    var i = activeItems.size - 1
    while (i >= 0) {
      val item = activeItems[i]
      if (now < item.spawnTimeSec - 0.5 || now > item.spawnTimeSec + item.durationSec) {
        item.recycleBitmap()
        activeItems.removeAt(i)
      }
      i--
    }

    val lineHeight = max(fontSizePx * 1.26f, 24f)
    val topPadding = max(fontSizePx * 0.35f, 8f)
    val maxAreaY = height * displayArea.coerceIn(0.20f, 1.0f)
    val rawScrollLanes = max(1, ((maxAreaY - topPadding) / lineHeight).toInt())
    val numScrollLanes = max(1, (rawScrollLanes * density.coerceIn(0.25f, 1f)).roundToInt())
    val numTopLanes = min(3, numScrollLanes)
    val numBotLanes = 3
    val baseDuration = (10.5 / speedFactor.coerceIn(0.4f, 2.2f)).coerceIn(4.0, 22.0)
    val fixedDuration = 4.2
    val gapPx = max(fontSizePx * 1.35f, 32f)

    // Spawn due comments up to current smoothVideoSec
    var spawnedThisFrame = 0
    while (nextIndex < comments.size && comments[nextIndex].timeSec <= now && spawnedThisFrame < 12) {
      val c = comments[nextIndex]
      nextIndex++
      // Skip stale comments if we fell far behind
      if (now - c.timeSec > 1.2) continue

      // Light duplicate spam suppression within 1.5s
      val prevSeen = recentTextTimes[c.text]
      if (prevSeen != null && (c.timeSec - prevSeen) < 1.5) continue
      recentTextTimes[c.text] = c.timeSec
      if (recentTextTimes.size > 400) {
        val cutoff = now - 4.0
        val it = recentTextTimes.entries.iterator()
        while (it.hasNext()) {
          if (it.next().value < cutoff) it.remove()
        }
      }

      val mode =
        when (c.mode) {
          5 -> 5
          4 -> 4
          else -> 1
        }
      if (mode == 5 && blockTop) continue
      if (mode == 4 && blockBottom) continue

      val textW = fillPaint.measureText(c.text)
      if (mode == 5) {
        val lane = pickFixedLane(5, numTopLanes, now)
        if (lane >= 0) {
          activeItems.add(ActiveDanmaku(c, 5, lane, c.timeSec, fixedDuration, textW))
          spawnedThisFrame++
        }
      } else if (mode == 4) {
        val lane = pickFixedLane(4, numBotLanes, now)
        if (lane >= 0) {
          activeItems.add(ActiveDanmaku(c, 4, lane, c.timeSec, fixedDuration, textW))
          spawnedThisFrame++
        }
      } else {
        // Bilibili-style natural cadence: longer comments move slightly faster
        val dur =
          (baseDuration * (width + textW) / (width + fontSizePx * 7.5))
            .coerceIn(baseDuration * 0.85, baseDuration * 1.15)
        val lane = pickScrollLane(numScrollLanes, width, textW, dur, gapPx, now)
        if (lane >= 0) {
          activeItems.add(ActiveDanmaku(c, 1, lane, c.timeSec, dur, textW))
          spawnedThisFrame++
        }
      }
    }

    if (activeItems.isEmpty()) return

    val fillAlpha = (opacity.coerceIn(0.15f, 1f) * 255f).roundToInt()
    val fontMetrics = fillPaint.fontMetrics
    val baselineOffset = -fontMetrics.ascent

    canvas.save()
    canvas.clipRect(clipRect)

    // Draw scrolling items first (layer 1), then fixed top/bottom (layer 2)
    for (pass in 0..1) {
      val drawFixed = pass == 1
      for (idx in 0 until activeItems.size) {
        val item = activeItems[idx]
        val isFixed = item.mode == 4 || item.mode == 5
        if (isFixed != drawFixed) continue

        val elapsed = now - item.spawnTimeSec
        if (elapsed < 0.0 || elapsed > item.durationSec) continue

        val x: Float
        val yTop: Float
        if (item.mode == 5) {
          x = clipRect.left + (width - item.measuredWidthPx) * 0.5f
          yTop = clipRect.top + topPadding + item.lane * lineHeight
        } else if (item.mode == 4) {
          x = clipRect.left + (width - item.measuredWidthPx) * 0.5f
          // Keep bottom fixed danmaku cleanly above bottom bilingual subtitle zone (~20% from bottom)
          yTop = clipRect.bottom - height * 0.22f - (item.lane + 1) * lineHeight
        } else {
          val progress = (elapsed / item.durationSec).toFloat()
          val startX = clipRect.right + 8f
          val endX = clipRect.left - item.measuredWidthPx - 8f
          x = startX + (endX - startX) * progress
          yTop = clipRect.top + topPadding + item.lane * lineHeight
        }

        val cached = ensureItemBitmap(item, fontSizePx, fillAlpha, blockColor, fontMetrics)
        if (cached != null) {
          canvas.drawBitmap(cached, x - item.bitmapPadLeftPx, yTop - item.bitmapPadTopPx, bitmapDrawPaint)
        } else {
          val baselineY = yTop + baselineOffset
          val rgb = if (blockColor) 0xFFFFFF else item.comment.colorRgb
          fillPaint.color =
            AndroidColor.argb(
              fillAlpha,
              (rgb shr 16) and 0xFF,
              (rgb shr 8) and 0xFF,
              rgb and 0xFF,
            )

          if (strokePaint.strokeWidth > 0.1f) {
            canvas.drawText(item.comment.text, x, baselineY, strokePaint)
          }
          canvas.drawText(item.comment.text, x, baselineY, fillPaint)
        }
      }
    }

    canvas.restore()
  }

  private fun pickFixedLane(
    mode: Int,
    numLanes: Int,
    now: Double,
  ): Int {
    for (lane in 0 until numLanes) {
      var occupied = false
      for (idx in 0 until activeItems.size) {
        val it = activeItems[idx]
        if (it.mode == mode && it.lane == lane && now < it.spawnTimeSec + it.durationSec - 0.05) {
          occupied = true
          break
        }
      }
      if (!occupied) return lane
    }
    return -1
  }

  private fun pickScrollLane(
    numLanes: Int,
    width: Float,
    newW: Float,
    newDur: Double,
    gapPx: Float,
    now: Double,
  ): Int {
    val newSpeed = (width + newW) / newDur
    for (lane in 0 until numLanes) {
      var blocked = false
      for (idx in 0 until activeItems.size) {
        val prev = activeItems[idx]
        if (prev.mode != 1 || prev.lane != lane) continue
        val prevElapsed = now - prev.spawnTimeSec
        val prevRemain = prev.durationSec - prevElapsed
        if (prevRemain <= 0.0) continue

        val prevSpeed = (width + prev.measuredWidthPx) / prev.durationSec
        val prevTailX = width - prevSpeed * prevElapsed + prev.measuredWidthPx
        // Condition 1: previous tail + gap must be fully inside the right edge
        if (prevTailX + gapPx > width) {
          blocked = true
          break
        }
        // Condition 2: new faster comment must not catch up to previous comment before previous exits
        if (newSpeed > prevSpeed) {
          val dist = width - (prevTailX + gapPx)
          val catchSec = dist / (newSpeed - prevSpeed)
          if (catchSec < prevRemain) {
            blocked = true
            break
          }
        }
      }
      if (!blocked) return lane
    }
    return -1
  }
}

private fun parseVideoRect(
  rectProp: String?,
  canvasW: Float,
  canvasH: Float,
  out: RectF,
) {
  if (!rectProp.isNullOrBlank()) {
    val parts = rectProp.split(",")
    if (parts.size == 4) {
      val l = parts[0].trim().toFloatOrNull()
      val t = parts[1].trim().toFloatOrNull()
      val r = parts[2].trim().toFloatOrNull()
      val b = parts[3].trim().toFloatOrNull()
      if (l != null && t != null && r != null && b != null && r - l > 100f && b - t > 100f) {
        out.set(
          l.coerceIn(0f, canvasW),
          t.coerceIn(0f, canvasH),
          r.coerceIn(0f, canvasW),
          b.coerceIn(0f, canvasH),
        )
        return
      }
    }
  }
  out.set(0f, 0f, canvasW, canvasH)
}

@Composable
fun DanmakuOverlay(
  modifier: Modifier = Modifier,
) {
  val prefs = koinInject<DanmakuPreferences>()
  val enabled by prefs.enabled.collectAsState()
  val serverUrl by prefs.serverUrl.collectAsState()
  val fontFamily by prefs.fontFamily.collectAsState()
  val fontSizeSp by prefs.fontSizeSp.collectAsState()
  val opacity by prefs.opacity.collectAsState()
  val displayArea by prefs.displayArea.collectAsState()
  val speedFactor by prefs.speedFactor.collectAsState()
  val densityPref by prefs.density.collectAsState()
  val strokeWidthDp by prefs.strokeWidthDp.collectAsState()
  val timeOffsetSec by prefs.timeOffsetSec.collectAsState()
  val boldText by prefs.boldText.collectAsState()
  val blockTop by prefs.blockTop.collectAsState()
  val blockBottom by prefs.blockBottom.collectAsState()
  val blockColor by prefs.blockColor.collectAsState()

  val streamPath by PlaybackSession.propString["path"].collectAsState()
  val origPath by PlaybackSession.propString["user-data/mpvrx/original-path"].collectAsState()
  val mpvPos by PlaybackSession.propDouble["time-pos"].collectAsState()
  val paused by PlaybackSession.propBoolean["pause"].collectAsState()
  val playbackSpeed by PlaybackSession.propDouble["speed"].collectAsState()
  val videoRectProp by PlaybackSession.propString["android-video-rect"].collectAsState()

  val loadState by DanmakuManager.state.collectAsState()
  val renderer = remember { DanmakuRendererState() }

  // Auto-load danmaku whenever Jellyfin playback path or server URL changes
  LaunchedEffect(streamPath, origPath, serverUrl) {
    val activePath = if (DanmakuManager.parseJellyfinStream(streamPath) != null) streamPath else origPath
    DanmakuManager.onPlaybackPathChanged(activePath, serverUrl)
  }

  val loadedComments = (loadState as? DanmakuLoadState.Loaded)?.comments.orEmpty()
  LaunchedEffect(loadedComments) {
    renderer.updateComments(loadedComments)
  }

  DisposableEffect(renderer) {
    onDispose {
      renderer.releaseBitmaps()
    }
  }

  if (!enabled || loadedComments.isEmpty()) return

  val context = LocalContext.current
  val density = LocalDensity.current
  val fontSizePx = with(density) { fontSizeSp.sp.toPx() }
  val strokeWidthPx = with(density) { strokeWidthDp.dp.toPx() }
  val activeTypeface =
    remember(fontFamily, boldText) {
      DanmakuFonts.resolve(context, fontFamily, boldText)
    }

  val currentMpvPos by rememberUpdatedState(mpvPos)
  val currentPaused by rememberUpdatedState(paused ?: false)
  val currentSpeed by rememberUpdatedState(playbackSpeed ?: 1.0)
  val currentOffset by rememberUpdatedState(timeOffsetSec.toDouble())

  // Drive smooth 60/120Hz animation loop synced to Android Choreographer
  var frameTick by remember { mutableLongStateOf(0L) }
  LaunchedEffect(enabled, loadedComments) {
    while (true) {
      withFrameNanos { frameNanos ->
        renderer.updateClock(
          frameNanos = frameNanos,
          mpvPosSec = currentMpvPos,
          paused = currentPaused,
          speed = currentSpeed,
          timeOffsetSec = currentOffset,
        )
        frameTick = frameNanos
      }
    }
  }

  Canvas(modifier = modifier.fillMaxSize()) {
    // Read frameTick so Compose redraws on every Choreographer tick
    if (frameTick == 0L) return@Canvas
    renderer.configurePaints(
      fontSizePx = fontSizePx,
      strokeWidthPx = strokeWidthPx,
      opacity = opacity,
      typeface = activeTypeface,
      blockColor = blockColor,
    )
    parseVideoRect(videoRectProp, size.width, size.height, renderer.lastVideoRect)
    drawIntoCanvas { composeCanvas ->
      renderer.stepAndDraw(
        canvas = composeCanvas.nativeCanvas,
        clipRect = renderer.lastVideoRect,
        fontSizePx = fontSizePx,
        opacity = opacity,
        displayArea = displayArea,
        speedFactor = speedFactor,
        density = densityPref,
        blockTop = blockTop,
        blockBottom = blockBottom,
        blockColor = blockColor,
      )
    }
  }
}
