/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package app.gyrolet.mpvrx.danmaku

import android.content.Context
import android.graphics.Typeface
import android.os.Build
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class DanmakuFontOption(
  val key: String,
  val label: String,
  val isCustom: Boolean = false,
)

object DanmakuFonts {
  const val KEY_SANS_BOLD = "sans_bold"
  const val KEY_SANS_MEDIUM = "sans_medium"
  const val KEY_SANS_REGULAR = "sans_regular"
  const val KEY_SERIF = "serif"
  const val KEY_MONOSPACE = "monospace"
  private const val FILE_PREFIX = "file:"

  val builtInOptions: List<DanmakuFontOption> =
    listOf(
      DanmakuFontOption(KEY_SANS_BOLD, "默认黑体"),
      DanmakuFontOption(KEY_SANS_MEDIUM, "柔和中黑"),
      DanmakuFontOption(KEY_SANS_REGULAR, "纤细黑体"),
      DanmakuFontOption(KEY_SERIF, "宋体 / 衬线"),
      DanmakuFontOption(KEY_MONOSPACE, "等宽字体"),
    )

  private val fontExtensions = setOf("ttf", "otf", "ttc")
  private val cache = ConcurrentHashMap<String, Typeface>()

  fun listAvailableOptions(context: Context): List<DanmakuFontOption> {
    val result = ArrayList<DanmakuFontOption>(builtInOptions.size + 8)
    result.addAll(builtInOptions)
    val fontsDir = File(context.filesDir, "fonts")
    if (fontsDir.isDirectory) {
      val files =
        fontsDir
          .listFiles()
          ?.filter { it.isFile && it.extension.lowercase() in fontExtensions }
          ?.sortedBy { it.name.lowercase() }
          .orEmpty()
      for (f in files) {
        result.add(
          DanmakuFontOption(
            key = "$FILE_PREFIX${f.name}",
            label = f.nameWithoutExtension,
            isCustom = true,
          ),
        )
      }
    }
    return result
  }

  fun resolve(
    context: Context,
    fontKey: String,
    boldToggle: Boolean,
  ): Typeface {
    val cacheKey = "$fontKey|$boldToggle"
    cache[cacheKey]?.let { return it }

    val resolved =
      when {
        fontKey.startsWith(FILE_PREFIX) -> {
          val name = fontKey.removePrefix(FILE_PREFIX)
          val file = File(File(context.filesDir, "fonts"), name)
          val base =
            if (file.isFile && file.canRead()) {
              runCatching { Typeface.createFromFile(file) }.getOrNull()
            } else {
              null
            } ?: Typeface.SANS_SERIF
          if (boldToggle) Typeface.create(base, Typeface.BOLD) else base
        }

        fontKey == KEY_SANS_MEDIUM -> {
          val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
          if (boldToggle && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Typeface.create(medium, 600, false)
          } else {
            medium
          }
        }

        fontKey == KEY_SANS_REGULAR -> {
          if (boldToggle) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.SANS_SERIF
        }

        fontKey == KEY_SERIF -> {
          if (boldToggle) Typeface.create(Typeface.SERIF, Typeface.BOLD) else Typeface.SERIF
        }

        fontKey == KEY_MONOSPACE -> {
          if (boldToggle) Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) else Typeface.MONOSPACE
        }

        else -> {
          // KEY_SANS_BOLD (classic Bilibili bold sans)
          if (boldToggle) Typeface.DEFAULT_BOLD else Typeface.SANS_SERIF
        }
      }

    cache[cacheKey] = resolved
    return resolved
  }
}
