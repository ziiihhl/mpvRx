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
import android.view.Choreographer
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
 * Pure standalone Android View for silky 60/90/120Hz danmaku rendering.
 *
 * Key design invariants:
 * 1. Never registers high-frequency libmpv property observers (never `propDouble["time-pos"]`).
 *    Reads only existing `propInt["time-pos"]` (1Hz), `propFloat["speed"]` (event-driven on speed
 *    changes only), and `PlaybackSession.state`.
 * 2. Advances time strictly via hardware VSync `Choreographer.FrameCallback` (`frameTimeNanos`)
 *    multiplied by exact `playbackSpeed` and a jump-free PLL rate nudge (±5% max outside a ±180ms
 *    deadband) so danmaku NEVER jump, step backwards, or overshoot after cancelling speed.
 * 3. Pre-renders each active danmaku into a cached Bitmap using fast stroke + offset shadow
 *    (zero CPU Gaussian blur) and caps per-frame spawns so dense barrages never drop VSync frames.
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
  private val shadowPaint =
    Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
      style = Paint.Style.FILL
      textAlign = Paint.Align.LEFT
    }
  private val bitmapDrawPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

  private val choreographer: Choreographer = Choreographer.getInstance()
  private var attachedToWindow: Boolean = false
  private var frameCallbackScheduled: Boolean = false
  private var lastFrameNanos: Long = 0L

  private val activeItems = ArrayList<ActiveDanmaku>(96)
  private val recentTextTimes = HashMap<String, Double>(256)

  private var comments: List<DanmakuComment> = emptyList()
  private var nextIndex: Int = 0

  // VSync-integrated monotonic clock with exact playbackSpeed + jump-free PLL rate correction
  private var smoothVideoSec: Double = 0.0
  private var lastIntPosSec: Int = Int.MIN_VALUE
  private var playbackSpeed: Double = 1.0
  private var driftRateMultiplier: Double = 1.0
  private var clockInitialized: Boolean = false
  private var awaitingFirstTransition: Boolean = false
  private var paused: Boolean = true

  private var style: DanmakuStyleConfig? = null
  private var lastFontSizePx: Float = -1f
  private var lastStrokeWidthPx: Float = -1f
  private var lastOpacity: Float = -1f
  private var lastTypeface: Typeface? = null
  private var lastBlockColor: Boolean = false
  private var styleGeneration: Int = 0
  private var pendingRelayout: Boolean = false

  private val frameCallback =
    Choreographer.FrameCallback { frameTimeNanos ->
      frameCallbackScheduled = false
      if (!attachedToWindow || paused || !clockInitialized || comments.isEmpty()) {
        lastFrameNanos = 0L
        return@FrameCallback
      }
      if (lastFrameNanos > 0L) {
        val rawDt = (frameTimeNanos - lastFrameNanos) * 1e-9
        if (rawDt > 0.0) {
          val dtSec = rawDt.coerceAtMost(0.05)
          smoothVideoSec += dtSec * playbackSpeed * driftRateMultiplier
        }
      }
      lastFrameNanos = frameTimeNanos
      invalidate()
      if (activeItems.isNotEmpty() || nextIndex < comments.size || pendingRelayout) {
        scheduleNextFrame()
      } else {
        lastFrameNanos = 0L
      }
    }

  init {
    isClickable = false
    isFocusable = false
    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    setWillNotDraw(false)
  }

  private fun scheduleNextFrame() {
    if (!attachedToWindow || frameCallbackScheduled || paused || !clockInitialized || comments.isEmpty()) {
      return
    }
    frameCallbackScheduled = true
    choreographer.postFrameCallback(frameCallback)
  }

  private fun stopFrameLoop() {
    if (frameCallbackScheduled) {
      choreographer.removeFrameCallback(frameCallback)
      frameCallbackScheduled = false
    }
    lastFrameNanos = 0L
  }

  fun updateComments(newComments: List<DanmakuComment>) {
    if (comments === newComments) return
    comments = newComments
    if (clockInitialized) {
      pendingRelayout = true
      invalidate()
      if (!paused) scheduleNextFrame()
    } else {
      resetAt(smoothVideoSec)
      invalidate()
    }
  }

  fun updateStyle(newStyle: DanmakuStyleConfig) {
    val prev = style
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
      shadowPaint.textSize = newStyle.fontSizePx
      shadowPaint.typeface = newStyle.typeface
      val fillAlpha = (newStyle.opacity.coerceIn(0.15f, 1f) * 255f).roundToInt()
      val strokeAlpha = (fillAlpha * 0.78f).roundToInt().coerceIn(0, 255)
      val shadowAlpha = (fillAlpha * 0.45f).roundToInt().coerceIn(0, 255)
      strokePaint.color = Color.argb(strokeAlpha, 0, 0, 0)
      shadowPaint.color = Color.argb(shadowAlpha, 0, 0, 0)
      lastFontSizePx = newStyle.fontSizePx
      lastStrokeWidthPx = newStyle.strokeWidthPx
      lastOpacity = newStyle.opacity
      lastTypeface = newStyle.typeface
      lastBlockColor = newStyle.blockColor
      styleGeneration++
    }

    val offsetChanged = prev != null && abs(prev.timeOffsetSec - newStyle.timeOffsetSec) > 0.01
    if (offsetChanged && clockInitialized) {
      smoothVideoSec += (prev!!.timeOffsetSec - newStyle.timeOffsetSec)
      driftRateMultiplier = 1.0
    }

    val layoutChanged =
      prev != null &&
        (
          offsetChanged ||
            prev.displayArea != newStyle.displayArea ||
            prev.density != newStyle.density ||
            prev.fontSizePx != newStyle.fontSizePx ||
            prev.speedFactor != newStyle.speedFactor ||
            prev.typeface !== newStyle.typeface ||
            prev.blockTop != newStyle.blockTop ||
            prev.blockBottom != newStyle.blockBottom
        )
    if (layoutChanged && clockInitialized) {
      pendingRelayout = true
    }
    if (paintChanged || layoutChanged) {
      invalidate()
      if (!paused) scheduleNextFrame()
    }
  }

  fun updatePlaybackTick(
    intPosSec: Int?,
    isPausedOrBuffering: Boolean,
    speed: Double,
  ) {
    val offset = style?.timeOffsetSec ?: 0.0
    val cleanSpeed = speed.coerceIn(0.25, 8.0)

    // 1. Exact playback speed from mpv: immediate response on enter AND cancel (zero overshoot)
    if (abs(cleanSpeed - playbackSpeed) > 0.005) {
      playbackSpeed = cleanSpeed
      driftRateMultiplier = 1.0
    }

    // 2. Pause / buffering state transitions
    if (isPausedOrBuffering != paused) {
      paused = isPausedOrBuffering
      if (paused) {
        stopFrameLoop()
        driftRateMultiplier = 1.0
        invalidate()
      } else {
        lastFrameNanos = 0L
        scheduleNextFrame()
      }
    }

    // 3. 1Hz integer time-pos synchronization (strictly jump-free during normal playback)
    if (intPosSec != null && intPosSec >= 0 && intPosSec != lastIntPosSec) {
      val target = intPosSec.toDouble() - offset
      if (!clockInitialized) {
        val exactInitSec =
          PlaybackSession
            .getPropertyDouble("time-pos")
            ?.takeIf { it.isFinite() && it >= 0.0 && abs(it - intPosSec.toDouble()) <= 2.5 }
        smoothVideoSec = (exactInitSec ?: intPosSec.toDouble()) - offset
        lastIntPosSec = intPosSec
        driftRateMultiplier = 1.0
        clockInitialized = true
        awaitingFirstTransition = exactInitSec == null
        // Immediately restore all mid-flight danmaku at their exact in-place screen coordinates
        // (both when toggling danmaku OFF -> ON while playing and when paused).
        pendingRelayout = true
        lastFrameNanos = 0L
        invalidate()
        if (!paused) {
          scheduleNextFrame()
        }
      } else {
        val deltaSec = intPosSec - lastIntPosSec
        lastIntPosSec = intPosSec
        val drift = target - smoothVideoSec
        val maxNormalJump = max(4, ceil(playbackSpeed * 3.5).toInt())

        if (deltaSec < 0 || deltaSec > maxNormalJump || abs(drift) > 2.2) {
          // Real seek or timeline discontinuity: snap cleanly and immediately restore mid-flight danmaku
          val exactSeekSec =
            PlaybackSession
              .getPropertyDouble("time-pos")
              ?.takeIf { it.isFinite() && it >= 0.0 && abs(it - intPosSec.toDouble()) <= 2.5 }
          smoothVideoSec = (exactSeekSec ?: intPosSec.toDouble()) - offset
          driftRateMultiplier = 1.0
          awaitingFirstTransition = false
          pendingRelayout = true
          lastFrameNanos = 0L
          invalidate()
          if (!paused) {
            scheduleNextFrame()
          }
        } else if (awaitingFirstTransition && deltaSec == 1 && activeItems.isEmpty()) {
          // First integer boundary right after init (screen still empty): align exact fractional phase
          smoothVideoSec = target
          driftRateMultiplier = 1.0
          awaitingFirstTransition = false
        } else {
          awaitingFirstTransition = false
          // Jump-free PLL rate adjustment:
          // - Inside +-180ms deadband: pure constant 1.000x velocity (zero 1Hz stutter!)
          // - Outside deadband: gentle +-5% rate nudge so drift dissolves smoothly without any jump
          driftRateMultiplier =
            when {
              paused -> 1.0
              abs(drift) <= 0.18 -> 1.0
              drift > 0.0 -> (1.0 + (drift - 0.12) * 0.12).coerceIn(1.0, 1.05)
              else -> (1.0 + (drift + 0.12) * 0.12).coerceIn(0.95, 1.0)
            }
        }
      }
    }

    if (!paused && clockInitialized && comments.isNotEmpty() && !frameCallbackScheduled) {
      if (activeItems.isNotEmpty() || nextIndex < comments.size || pendingRelayout) {
        scheduleNextFrame()
      }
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

    val strokePad = strokePaint.strokeWidth * 0.65f
    val shadowOffset = max(1.2f, fontSizePx * 0.045f)
    val padLeft = ceil(strokePad + 2f)
    val padTop = ceil(strokePad + 2f)
    val padRight = ceil(strokePad + shadowOffset + 3f)
    val padBottom = ceil(strokePad + shadowOffset + 3f)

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
      // Fast non-blurred drop shadow + crisp stroke + colored fill (eliminates Skia CPU blur jank)
      offscreen.drawText(item.comment.text, padLeft + shadowOffset, baselineY + shadowOffset, shadowPaint)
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
    val numTopLanes = numScrollLanes
    val rawBotLanes = max(4, ((h * 0.78f - topPadding) / lineHeight).toInt().coerceAtMost(8))
    val numBotLanes = max(3, (rawBotLanes * cfg.density.coerceIn(0.25f, 1f)).roundToInt())
    val baseDuration = (10.5 / cfg.speedFactor.coerceIn(0.4f, 2.2f)).coerceIn(4.0, 22.0)
    val fixedDuration = 4.2
    val gapPx = max(fontSizePx * 1.35f, 32f)

    if (pendingRelayout) {
      pendingRelayout = false
      relayoutAt(
        now = now,
        width = w,
        fontSizePx = fontSizePx,
        numScrollLanes = numScrollLanes,
        numTopLanes = numTopLanes,
        numBotLanes = numBotLanes,
        baseDuration = baseDuration,
        fixedDuration = fixedDuration,
        gapPx = gapPx,
        blockTop = cfg.blockTop,
        blockBottom = cfg.blockBottom,
      )
    }

    // Spawn due comments up to current smoothVideoSec (capped to 5/frame to prevent VSync spikes)
    var spawnedThisFrame = 0
    while (nextIndex < comments.size && comments[nextIndex].timeSec <= now && spawnedThisFrame < 5) {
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
      val shadowOffset = max(1.2f, fontSizePx * 0.045f)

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
            canvas.drawText(item.comment.text, x + shadowOffset, baselineY + shadowOffset, shadowPaint)
            if (strokePaint.strokeWidth > 0.1f) {
              canvas.drawText(item.comment.text, x, baselineY, strokePaint)
            }
            canvas.drawText(item.comment.text, x, baselineY, fillPaint)
          }
        }
      }
    }
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    attachedToWindow = true
    if (!paused && clockInitialized && comments.isNotEmpty()) {
      scheduleNextFrame()
    }
  }

  override fun onDetachedFromWindow() {
    attachedToWindow = false
    stopFrameLoop()
    releaseBitmaps()
    super.onDetachedFromWindow()
  }

  /**
   * Immediately re-populates visible danmaku around [now] using the updated displayArea, density,
   * fontSize, speed, typeface, and top/bottom filter settings (works both while playing and paused).
   */
  private fun relayoutAt(
    now: Double,
    width: Float,
    fontSizePx: Float,
    numScrollLanes: Int,
    numTopLanes: Int,
    numBotLanes: Int,
    baseDuration: Double,
    fixedDuration: Double,
    gapPx: Float,
    blockTop: Boolean,
    blockBottom: Boolean,
  ) {
    releaseBitmaps()
    activeItems.clear()
    recentTextTimes.clear()

    val maxLookback = max(baseDuration * 1.15, fixedDuration)
    val startIdx = findStartIndex(max(0.0, now - maxLookback))
    var idx = startIdx
    var added = 0
    while (idx < comments.size && comments[idx].timeSec <= now && added < 96) {
      val c = comments[idx]
      idx++

      val prevSeen = recentTextTimes[c.text]
      if (prevSeen != null && (c.timeSec - prevSeen) < 1.5) continue
      recentTextTimes[c.text] = c.timeSec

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
        if (now > c.timeSec + fixedDuration) continue
        val lane = pickFixedLane(5, numTopLanes, c.timeSec)
        if (lane >= 0) {
          activeItems.add(ActiveDanmaku(c, 5, lane, c.timeSec, fixedDuration, textW))
          added++
        }
      } else if (mode == 4) {
        if (now > c.timeSec + fixedDuration) continue
        val lane = pickFixedLane(4, numBotLanes, c.timeSec)
        if (lane >= 0) {
          activeItems.add(ActiveDanmaku(c, 4, lane, c.timeSec, fixedDuration, textW))
          added++
        }
      } else {
        val dur =
          (baseDuration * (width + textW) / (width + fontSizePx * 7.5))
            .coerceIn(baseDuration * 0.85, baseDuration * 1.15)
        if (now > c.timeSec + dur) continue
        val lane = pickScrollLane(numScrollLanes, width, textW, dur, gapPx, c.timeSec)
        if (lane >= 0) {
          activeItems.add(ActiveDanmaku(c, 1, lane, c.timeSec, dur, textW))
          added++
        }
      }
    }
    while (idx < comments.size && comments[idx].timeSec <= now) {
      idx++
    }
    nextIndex = idx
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

  // Read ONLY pure-Kotlin PlaybackSession.state, existing 1Hz propInt["time-pos"],
  // and existing event-driven propFloat["speed"] (zero new libmpv observers).
  val sessionState by PlaybackSession.state.collectAsState()
  val mpvPosSec by PlaybackSession.propInt["time-pos"].collectAsState()
  val mpvSpeed by PlaybackSession.propFloat["speed"].collectAsState()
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
  val effectivePlaybackSpeed = (mpvSpeed ?: 1f).toDouble().coerceIn(0.25, 8.0)

  AndroidView(
    modifier = modifier.fillMaxSize(),
    factory = { ctx -> DanmakuCanvasView(ctx) },
    update = { view ->
      view.updateStyle(styleConfig)
      view.updateComments(loadedComments)
      view.updatePlaybackTick(
        intPosSec = mpvPosSec,
        isPausedOrBuffering = isPausedOrBuffering,
        speed = effectivePlaybackSpeed,
      )
    },
    onRelease = { view ->
      view.releaseBitmaps()
    },
  )
}
