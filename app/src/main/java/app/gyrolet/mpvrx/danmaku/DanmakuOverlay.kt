/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package app.gyrolet.mpvrx.danmaku

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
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

private data class DanmakuStyleConfig(
  val fontSizePx: Float,
  val strokeWidthPx: Float,
  val opacity: Float,
  val typeface: Typeface,
  val displayArea: Float,
  val speedFactor: Float,
  val density: Float,
  val timeOffsetSec: Double,
  val blockTop: Boolean,
  val blockBottom: Boolean,
  val blockColor: Boolean,
)

/**
 * Pure standalone Android View for 60/120Hz danmaku rendering.
 *
 * Key design invariants so playback A/V sync is NEVER disturbed:
 * 1. Never registers new libmpv property observers (especially never `time-pos` as DOUBLE).
 *    Instead reads only the existing 1Hz `propInt["time-pos"]` and Kotlin-side `PlaybackSession.state`.
 * 2. Drives animation purely via `postInvalidateOnAnimation()` inside this View — zero Compose
 *    recompositions per frame and zero invalidation of `PlayerControls`.
 * 3. Pre-renders each active danmaku into a cached Bitmap once on spawn so per-frame draw is just
 *    `canvas.drawBitmap(...)`.
 */
private class DanmakuCanvasView(
  context: Context,
) : View(context) {
  private val fillPaint =
    Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
      style = Paint.Style.FILL
      textAlign = Paint.Align.LEFT
    }
  private val strokePaint =
    Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
      style = Paint.Style.STROKE
      strokeJoin = Paint.Join.ROUND
      strokeCap = Paint.Cap.ROUND
      textAlign = Paint.Align.LEFT
    }
  private val bitmapDrawPaint = Paint(Paint.FILTER_BITMAP_FLAG)

  private val activeItems = ArrayList<ActiveDanmaku>(96)
  private val recentTextTimes = HashMap<String, Double>(256)

  private var comments: List<DanmakuComment> = emptyList()
  private var nextIndex: Int = 0

  // Smooth wall-clock interpolation anchored solely to 1Hz integer time-pos ticks
  private var anchorVideoSec: Double = 0.0
  private var anchorWallNanos: Long = 0L
  private var smoothVideoSec: Double = 0.0
  private var lastIntPosSec: Int = Int.MIN_VALUE
  private var lastTickWallNanos: Long = 0L
  private var estimatedSpeed: Double = 1.0
  private var clockInitialized: Boolean = false
  private var paused: Boolean = true

  private var style: DanmakuStyleConfig? = null
  private var lastFontSizePx: Float = -1f
  private var lastStrokeWidthPx: Float = -1f
  private var lastOpacity: Float = -1f
  private var lastTypeface: Typeface? = null
  private var lastBlockColor: Boolean = false
  private var styleGeneration: Int = 0

  init {
    isClickable = false
    isFocusable = false
    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    setWillNotDraw(false)
  }

  fun updateComments(newComments: List<DanmakuComment>) {
    if (comments === newComments) return
    comments = newComments
    resetAt(smoothVideoSec)
    postInvalidateOnAnimation()
  }

  fun updateStyle(newStyle: DanmakuStyleConfig) {
    val prevOffset = style?.timeOffsetSec
    style = newStyle
    val paintChanged =
      newStyle.fontSizePx != lastFontSizePx ||
        newStyle.strokeWidthPx != lastStrokeWidthPx ||
        newStyle.opacity != lastOpacity ||
        newStyle.typeface !== lastTypeface ||
        newStyle.blockColor != lastBlockColor
    if (paintChanged) {
      fillPaint.textSize = newStyle.fontSizePx
      fillPaint.typeface = newStyle.typeface
      strokePaint.textSize = newStyle.fontSizePx
      strokePaint.typeface = newStyle.typeface
      strokePaint.strokeWidth = newStyle.strokeWidthPx
      val fillAlpha = (newStyle.opacity.coerceIn(0.15f, 1f) * 255f).roundToInt()
      val strokeAlpha = (fillAlpha * 0.72f).roundToInt().coerceIn(0, 255)
      val shadowAlpha = (fillAlpha * 0.58f).roundToInt().coerceIn(0, 255)
      strokePaint.color = Color.argb(strokeAlpha, 0, 0, 0)
      val shadowRadius = max(1.5f, newStyle.fontSizePx * 0.055f)
      val shadowOffset = max(1.0f, newStyle.fontSizePx * 0.032f)
      strokePaint.setShadowLayer(
        shadowRadius,
        shadowOffset,
        shadowOffset,
        Color.argb(shadowAlpha, 0, 0, 0),
      )
      lastFontSizePx = newStyle.fontSizePx
      lastStrokeWidthPx = newStyle.strokeWidthPx
      lastOpacity = newStyle.opacity
      lastTypeface = newStyle.typeface
      lastBlockColor = newStyle.blockColor
      styleGeneration++
    }
    if (prevOffset != null && abs(prevOffset - newStyle.timeOffsetSec) > 0.01 && clockInitialized) {
      val shifted = smoothVideoSec + (prevOffset - newStyle.timeOffsetSec)
      anchorVideoSec = shifted
      anchorWallNanos = SystemClock.elapsedRealtimeNanos()
      smoothVideoSec = shifted
      resetAt(max(0.0, shifted - 0.5))
    }
    postInvalidateOnAnimation()
  }

  fun updatePlaybackTick(
    intPosSec: Int?,
    isPausedOrBuffering: Boolean,
  ) {
    val nowNanos = SystemClock.elapsedRealtimeNanos()
    val offset = style?.timeOffsetSec ?: 0.0

    if (isPausedOrBuffering != paused) {
      if (isPausedOrBuffering && clockInitialized) {
        smoothVideoSec = anchorVideoSec + ((nowNanos - anchorWallNanos) * 1e-9) * estimatedSpeed
        anchorVideoSec = smoothVideoSec
        anchorWallNanos = nowNanos
        lastTickWallNanos = 0L
      } else if (!isPausedOrBuffering && clockInitialized) {
        anchorWallNanos = nowNanos
        lastTickWallNanos = 0L
      }
      paused = isPausedOrBuffering
    }

    if (intPosSec != null && intPosSec >= 0 && intPosSec != lastIntPosSec) {
      val target = intPosSec.toDouble() - offset
      if (!clockInitialized) {
        anchorVideoSec = target
        anchorWallNanos = nowNanos
        smoothVideoSec = target
        lastIntPosSec = intPosSec
        lastTickWallNanos = nowNanos
        clockInitialized = true
        resetAt(max(0.0, target - 1.5))
      } else {
        val predicted =
          if (paused) {
            smoothVideoSec
          } else {
            anchorVideoSec + ((nowNanos - anchorWallNanos) * 1e-9) * estimatedSpeed
          }
        val deltaSec = intPosSec - lastIntPosSec
        val drift = target - predicted

        if (abs(drift) > 1.8 || deltaSec < 0 || deltaSec > 4) {
          // Seek or jump: snap cleanly and re-index
          anchorVideoSec = target
          anchorWallNanos = nowNanos
          smoothVideoSec = target
          lastTickWallNanos = 0L
          resetAt(max(0.0, target - 0.5))
        } else {
          // Track playback speed purely from 1Hz integer-second tick cadence
          if (!paused && lastTickWallNanos > 0L && deltaSec in 1..3) {
            val wallDeltaSec = (nowNanos - lastTickWallNanos) * 1e-9
            if (wallDeltaSec in 0.2..4.5) {
              val instantSpeed = (deltaSec / wallDeltaSec).coerceIn(0.25, 4.0)
              val blendedSpeed = estimatedSpeed * 0.65 + instantSpeed * 0.35
              estimatedSpeed = if (abs(blendedSpeed - 1.0) < 0.08) 1.0 else blendedSpeed
            }
          }
          // Gentle phase-lock without stepping backwards
          val locked = predicted + drift * 0.35
          anchorVideoSec = locked
          anchorWallNanos = nowNanos
          smoothVideoSec = locked
          lastTickWallNanos = nowNanos
        }
        lastIntPosSec = intPosSec
      }
    }

    if (!paused || activeItems.isNotEmpty()) {
      postInvalidateOnAnimation()
    }
  }

  fun releaseBitmaps() {
    for (idx in 0 until activeItems.size) {
      activeItems[idx].recycleBitmap()
    }
  }

  private fun resetAt(videoSec: Double) {
    releaseBitmaps()
    activeItems.clear()
    recentTextTimes.clear()
    nextIndex = findStartIndex(videoSec)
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
      val offscreen = Canvas(bmp)
      val baselineY = padTop - fontMetrics.ascent
      val rgb = if (blockColor) 0xFFFFFF else item.comment.colorRgb
      fillPaint.color =
        Color.argb(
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

  override fun onDraw(canvas: Canvas) {
    val cfg = style ?: return
    val w = width.toFloat()
    val h = height.toFloat()
    if (w <= 10f || h <= 10f || comments.isEmpty() || !clockInitialized) return

    if (!paused) {
      val nowNanos = SystemClock.elapsedRealtimeNanos()
      smoothVideoSec = anchorVideoSec + ((nowNanos - anchorWallNanos) * 1e-9) * estimatedSpeed
    }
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

    val fontSizePx = cfg.fontSizePx
    val lineHeight = max(fontSizePx * 1.26f, 24f)
    val topPadding = max(fontSizePx * 0.35f, 8f)
    val maxAreaY = h * cfg.displayArea.coerceIn(0.20f, 1.0f)
    val rawScrollLanes = max(1, ((maxAreaY - topPadding) / lineHeight).toInt())
    val numScrollLanes = max(1, (rawScrollLanes * cfg.density.coerceIn(0.25f, 1f)).roundToInt())
    val numTopLanes = min(3, numScrollLanes)
    val numBotLanes = 3
    val baseDuration = (10.5 / cfg.speedFactor.coerceIn(0.4f, 2.2f)).coerceIn(4.0, 22.0)
    val fixedDuration = 4.2
    val gapPx = max(fontSizePx * 1.35f, 32f)

    // Spawn due comments up to current smoothVideoSec
    var spawnedThisFrame = 0
    while (nextIndex < comments.size && comments[nextIndex].timeSec <= now && spawnedThisFrame < 12) {
      val c = comments[nextIndex]
      nextIndex++
      if (now - c.timeSec > 1.2) continue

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
      if (mode == 5 && cfg.blockTop) continue
      if (mode == 4 && cfg.blockBottom) continue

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
        val dur =
          (baseDuration * (w + textW) / (w + fontSizePx * 7.5))
            .coerceIn(baseDuration * 0.85, baseDuration * 1.15)
        val lane = pickScrollLane(numScrollLanes, w, textW, dur, gapPx, now)
        if (lane >= 0) {
          activeItems.add(ActiveDanmaku(c, 1, lane, c.timeSec, dur, textW))
          spawnedThisFrame++
        }
      }
    }

    if (activeItems.isNotEmpty()) {
      val fillAlpha = (cfg.opacity.coerceIn(0.15f, 1f) * 255f).roundToInt()
      val fontMetrics = fillPaint.fontMetrics
      val baselineOffset = -fontMetrics.ascent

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
            x = (w - item.measuredWidthPx) * 0.5f
            yTop = topPadding + item.lane * lineHeight
          } else if (item.mode == 4) {
            x = (w - item.measuredWidthPx) * 0.5f
            yTop = h - h * 0.22f - (item.lane + 1) * lineHeight
          } else {
            val progress = (elapsed / item.durationSec).toFloat()
            val startX = w + 8f
            val endX = -item.measuredWidthPx - 8f
            x = startX + (endX - startX) * progress
            yTop = topPadding + item.lane * lineHeight
          }

          val cached = ensureItemBitmap(item, fontSizePx, fillAlpha, cfg.blockColor, fontMetrics)
          if (cached != null) {
            canvas.drawBitmap(cached, x - item.bitmapPadLeftPx, yTop - item.bitmapPadTopPx, bitmapDrawPaint)
          } else {
            val baselineY = yTop + baselineOffset
            val rgb = if (cfg.blockColor) 0xFFFFFF else item.comment.colorRgb
            fillPaint.color =
              Color.argb(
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
    }

    if (!paused && (activeItems.isNotEmpty() || nextIndex < comments.size)) {
      postInvalidateOnAnimation()
    }
  }

  override fun onDetachedFromWindow() {
    releaseBitmaps()
    super.onDetachedFromWindow()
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
        if (prevTailX + gapPx > width) {
          blocked = true
          break
        }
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

@Composable
fun DanmakuOverlay(
  modifier: Modifier = Modifier,
) {
  val prefs = koinInject<DanmakuPreferences>()
  val enabled by prefs.enabled.collectAsState()
  // Strict short-circuit when disabled: zero PlaybackSession observers, zero network fetches,
  // zero Views, zero Compose recompositions.
  if (!enabled) return

  DanmakuOverlayActive(prefs = prefs, modifier = modifier)
}

@Composable
private fun DanmakuOverlayActive(
  prefs: DanmakuPreferences,
  modifier: Modifier = Modifier,
) {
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

  // Read ONLY pure-Kotlin PlaybackSession.state and the existing 1Hz propInt["time-pos"].
  // Never register new libmpv property observers (especially never propDouble["time-pos"]).
  val sessionState by PlaybackSession.state.collectAsState()
  val mpvPosSec by PlaybackSession.propInt["time-pos"].collectAsState()
  val loadState by DanmakuManager.state.collectAsState()

  val context = LocalContext.current
  val activePath =
    remember(sessionState.currentItem?.playableUri, sessionState.currentItem?.originalUri) {
      val playable = sessionState.currentItem?.playableUri
      val original = sessionState.currentItem?.originalUri
      when {
        DanmakuManager.parseJellyfinStream(playable) != null -> playable
        !original.isNullOrBlank() -> original
        else -> playable
      }
    }
  val activeTitle = sessionState.currentItem?.title

  LaunchedEffect(activePath, activeTitle, serverUrl) {
    DanmakuManager.init(context)
    DanmakuManager.onPlaybackPathChanged(
      rawPath = activePath,
      serverOverride = serverUrl,
      displayTitle = activeTitle,
    )
  }

  val loadedComments = (loadState as? DanmakuLoadState.Loaded)?.comments.orEmpty()
  if (loadedComments.isEmpty()) return

  val density = LocalDensity.current
  val fontSizePx = with(density) { fontSizeSp.sp.toPx() }
  val strokeWidthPx = with(density) { strokeWidthDp.dp.toPx() }
  val activeTypeface =
    remember(fontFamily, boldText) {
      DanmakuFonts.resolve(context, fontFamily, boldText)
    }

  val styleConfig =
    remember(
      fontSizePx,
      strokeWidthPx,
      opacity,
      activeTypeface,
      displayArea,
      speedFactor,
      densityPref,
      timeOffsetSec,
      blockTop,
      blockBottom,
      blockColor,
    ) {
      DanmakuStyleConfig(
        fontSizePx = fontSizePx,
        strokeWidthPx = strokeWidthPx,
        opacity = opacity,
        typeface = activeTypeface,
        displayArea = displayArea,
        speedFactor = speedFactor,
        density = densityPref,
        timeOffsetSec = timeOffsetSec.toDouble(),
        blockTop = blockTop,
        blockBottom = blockBottom,
        blockColor = blockColor,
      )
    }

  val isPausedOrBuffering = sessionState.paused || sessionState.isBuffering

  AndroidView(
    modifier = modifier.fillMaxSize(),
    factory = { ctx -> DanmakuCanvasView(ctx) },
    update = { view ->
      view.updateStyle(styleConfig)
      view.updateComments(loadedComments)
      view.updatePlaybackTick(
        intPosSec = mpvPosSec,
        isPausedOrBuffering = isPausedOrBuffering,
      )
    },
    onRelease = { view ->
      view.releaseBitmaps()
    },
  )
}
