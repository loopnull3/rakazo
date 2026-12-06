package com.rakazo.notifications.cover

import kotlin.math.max
import kotlin.math.min

/** How the cover screen's face looks for what the assistant is doing. */
internal enum class CoverMood(val shape: FaceShape) {
  IDLE(FaceShape()),
  LISTENING(FaceShape(width = 1.06f, height = 1.12f, radius = 0.48f)),
  THINKING(FaceShape(height = 0.62f, leftScale = 0.94f, gazeY = -0.75f)),
  HAPPY(FaceShape(width = 1.12f, height = 0.92f, smile = 1f, gazeY = -0.2f)),
  ASKING(FaceShape(leftScale = 0.84f, rightScale = 1.12f, gazeY = -0.2f)),
  SAD(FaceShape(height = 0.9f, lid = 1f, gazeY = 0.45f)),
}

/**
 * Two eyes, in proportions of their resting size. [lid] droops the outer corners, [smile] hollows
 * the eyes into arcs, and the gaze runs from -1 to 1 across and down.
 */
internal data class FaceShape(
  val width: Float = 1f,
  val height: Float = 1f,
  val radius: Float = 0.38f,
  val lid: Float = 0f,
  val smile: Float = 0f,
  val leftScale: Float = 1f,
  val rightScale: Float = 1f,
  val gazeX: Float = 0f,
  val gazeY: Float = 0f,
) {
  fun toward(target: FaceShape, t: Float) = FaceShape(
    width = mix(width, target.width, t),
    height = mix(height, target.height, t),
    radius = mix(radius, target.radius, t),
    lid = mix(lid, target.lid, t),
    smile = mix(smile, target.smile, t),
    leftScale = mix(leftScale, target.leftScale, t),
    rightScale = mix(rightScale, target.rightScale, t),
    gazeX = mix(gazeX, target.gazeX, t),
    gazeY = mix(gazeY, target.gazeY, t),
  )

  fun near(other: FaceShape): Boolean = listOf(
    width - other.width, height - other.height, radius - other.radius, lid - other.lid,
    smile - other.smile, leftScale - other.leftScale, rightScale - other.rightScale,
    gazeX - other.gazeX, gazeY - other.gazeY,
  ).all { it in -0.005f..0.005f }
}

private fun mix(from: Float, to: Float, t: Float) = from + (to - from) * t

/** One eye on the screen, with the parts its lid and smile hide. */
internal data class EyeShape(
  val left: Float,
  val top: Float,
  val right: Float,
  val bottom: Float,
  val radius: Float,
  val lid: Float,
  val smile: Float,
  val outerOnLeft: Boolean,
) {
  /**
   * Above a line from the inner top corner down to the outer side, as x, y pairs. The line runs
   * on past both sides, so no sliver of the eye's edge is left above it.
   */
  fun lidPolygon(): FloatArray? {
    if (lid < 0.01f) return null
    val width = right - left
    val height = bottom - top
    val inner = if (outerOnLeft) right else left
    val outer = if (outerOnLeft) left else right
    val innerY = top + height * 0.06f * lid
    val outerY = top + height * 0.42f * lid
    val slope = (outerY - innerY) / (outer - inner)
    val step = if (outerOnLeft) -width / 2 else width / 2
    return floatArrayOf(
      inner - step, top - height,
      inner - step, innerY - slope * step,
      outer + step, outerY + slope * step,
      outer + step, top - height,
    )
  }

  /** The oval below that leaves an arc, as left, top, right, bottom. */
  fun smileOval(): FloatArray? {
    if (smile < 0.01f) return null
    val width = right - left
    val height = bottom - top
    val centerX = (left + right) / 2
    val centerY = bottom + height * 0.25f
    val radiusX = width * 0.85f
    val radiusY = height * 0.9f * smile
    return floatArrayOf(centerX - radiusX, centerY - radiusY, centerX + radiusX, centerY + radiusY)
  }
}

/** Where the eyes go in a [width] by [height] area; [open] closes them for a blink. */
internal fun faceEyes(shape: FaceShape, open: Float, width: Float, height: Float): List<EyeShape> {
  val baseWidth = min(width * 0.2f, height * 0.42f)
  val baseHeight = baseWidth * 1.3f
  val spacing = baseWidth * 1.75f
  val centerX = width / 2 + shape.gazeX.coerceIn(-1f, 1f) * baseWidth * 0.45f
  val centerY = height / 2 + shape.gazeY.coerceIn(-1f, 1f) * baseHeight * 0.22f
  return listOf(true, false).map { leftEye ->
    val scale = if (leftEye) shape.leftScale else shape.rightScale
    val eyeWidth = baseWidth * shape.width * scale
    // A closed eye is a short bar, never nothing.
    val eyeHeight = max(baseHeight * shape.height * scale * open.coerceIn(0f, 1f), baseHeight * 0.1f)
    val x = centerX + if (leftEye) -spacing / 2 else spacing / 2
    EyeShape(
      left = x - eyeWidth / 2,
      top = centerY - eyeHeight / 2,
      right = x + eyeWidth / 2,
      bottom = centerY + eyeHeight / 2,
      radius = min(eyeWidth, eyeHeight) * shape.radius.coerceIn(0f, 0.5f),
      lid = shape.lid,
      smile = shape.smile,
      outerOnLeft = leftEye,
    )
  }
}
