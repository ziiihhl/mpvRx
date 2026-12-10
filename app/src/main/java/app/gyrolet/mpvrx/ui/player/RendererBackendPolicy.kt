/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.gyrolet.mpvrx.ui.player

internal object RendererBackendPolicy {
  fun canUseVulkan(
    buildIncludesVulkan: Boolean,
    deviceSupportsVulkan: Boolean,
    userEnabledVulkan: Boolean,
    forceOpenGlFallback: Boolean,
  ): Boolean =
    buildIncludesVulkan &&
      deviceSupportsVulkan &&
      userEnabledVulkan &&
      !forceOpenGlFallback

  fun canUseDirectMediaCodec(
    usesVulkan: Boolean,
    buildSupportsMediaCodecVulkan: Boolean,
  ): Boolean = !usesVulkan || buildSupportsMediaCodecVulkan

  fun preferredHwdecMode(
    hardwareDecodingEnabled: Boolean,
    usesVulkan: Boolean,
    buildSupportsMediaCodecVulkan: Boolean,
  ): String {
    if (!hardwareDecodingEnabled) return "no"

    // Default to mediacodec-copy (matching NipaPlay / media_kit) to avoid direct zero-copy
    // SurfaceTexture/AImageReader MediaCodec timestamp stalls and A/V drift on AV1/HEVC.
    // Users can still switch manually to HW+ (mediacodec) or SW (no) from the decoder sheet.
    return "mediacodec-copy,no"
  }
}
