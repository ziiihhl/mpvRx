/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package app.gyrolet.mpvrx.danmaku

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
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
  private const val DANMAKU_FONTS_DIR = "danmaku_fonts"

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

  fun customFontsDir(context: Context): File =
    File(context.filesDir, DANMAKU_FONTS_DIR).apply {
      if (!exists()) mkdirs()
    }

  fun listAvailableOptions(context: Context): List<DanmakuFontOption> {
    val result = ArrayList<DanmakuFontOption>(builtInOptions.size + 12)
    result.addAll(builtInOptions)
    val seenNames = HashSet<String>()

    // Primary isolated directory for danmaku fonts (never scanned by mpv/libass sub-fonts-dir).
    val isolatedDir = File(context.filesDir, DANMAKU_FONTS_DIR)
    if (isolatedDir.isDirectory) {
      val files =
        isolatedDir
          .listFiles()
          ?.filter { it.isFile && it.extension.lowercase() in fontExtensions }
          ?.sortedBy { it.name.lowercase() }
          .orEmpty()
      for (f in files) {
        if (seenNames.add(f.name)) {
          result.add(
            DanmakuFontOption(
              key = "$FILE_PREFIX${f.name}",
              label = f.nameWithoutExtension,
              isCustom = true,
            ),
          )
        }
      }
    }
    return result
  }

  /**
   * Imports user-selected font files into the isolated `filesDir/danmaku_fonts` directory so
   * large Pan-CJK danmaku fonts never pollute mpv/libass `sub-fonts-dir`.
   */
  fun importFontsFromUris(
    context: Context,
    uris: List<Uri>,
  ): List<DanmakuFontOption> {
    val destDir = customFontsDir(context)
    val imported = ArrayList<DanmakuFontOption>()
    val resolver = context.contentResolver

    for (uri in uris) {
      val rawName = queryDisplayName(context, uri) ?: continue
      val safeName = rawName.substringAfterLast('/').substringAfterLast('\\').trim()
      val ext = safeName.substringAfterLast('.', "").lowercase()
      if (safeName.isBlank() || ext !in fontExtensions) continue

      val tempFile = File(destDir, ".import_${System.nanoTime()}.$ext")
      val targetFile = File(destDir, safeName)
      val copied =
        runCatching {
          resolver.openInputStream(uri)?.use { input ->
            tempFile.outputStream().use { output -> input.copyTo(output) }
          } ?: return@runCatching false
          // Verify Android can parse the typeface before keeping it.
          Typeface.createFromFile(tempFile)
          if (targetFile.exists()) targetFile.delete()
          tempFile.renameTo(targetFile)
        }.getOrDefault(false)

      if (copied && targetFile.isFile) {
        val key = "$FILE_PREFIX${targetFile.name}"
        cache.remove("$key|true")
        cache.remove("$key|false")
        imported.add(
          DanmakuFontOption(
            key = key,
            label = targetFile.nameWithoutExtension,
            isCustom = true,
          ),
        )
      } else {
        tempFile.delete()
      }
    }
    return imported
  }

  private fun queryDisplayName(
    context: Context,
    uri: Uri,
  ): String? {
    runCatching {
      context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (idx >= 0 && cursor.moveToFirst()) {
          val name = cursor.getString(idx)
          if (!name.isNullOrBlank()) return name
        }
      }
    }
    return uri.lastPathSegment?.substringAfterLast('/')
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
          val isolated = File(File(context.filesDir, DANMAKU_FONTS_DIR), name)
          // Graceful read-only fallback for fonts copied before v4 into legacy filesDir/fonts.
          val legacy = File(File(context.filesDir, "fonts"), name)
          val file = if (isolated.isFile && isolated.canRead()) isolated else legacy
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
