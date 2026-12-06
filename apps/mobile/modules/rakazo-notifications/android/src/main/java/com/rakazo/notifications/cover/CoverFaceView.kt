package com.rakazo.notifications.cover

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.os.Build
import android.os.SystemClock
import android.view.View
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/**
 * The assistant's face: eyes that blink and look around while idle, widen with the voice while
 * listening, look up while working, and smile when a reply arrives. With animations turned off in
 * the system settings it only changes expression.
 */
internal class CoverFaceView(context: Context) : View(context) {
  var mood = CoverMood.IDLE
    set(value) {
      if (field == value) return
      field = value
      // A new mood picks its own gaze at once.
      nextWander = 0L
      wake()
    }

  /** Loudness of the voice heard, 0 to 1. */
  var level = 0f
    set(value) {
      field = value.coerceIn(0f, 1f)
      if (mood == CoverMood.LISTENING) wake()
    }

  private val motion = Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled()
  private val painter = FacePainter()
  private var shape = mood.shape
  private var shownLevel = 0f
  private var wanderX = 0f
  private var wanderY = 0f
  private var nextWander = 0L
  private var blinkAt = 0L
  private var lastFrame = 0L
  private var running = false
  private val tick = Runnable { frame() }

  override fun onWindowVisibilityChanged(visibility: Int) {
    super.onWindowVisibilityChanged(visibility)
    if (visibility == VISIBLE) wake() else sleep()
  }

  override fun onDetachedFromWindow() {
    sleep()
    super.onDetachedFromWindow()
  }

  override fun onDraw(canvas: Canvas) {
    val now = SystemClock.uptimeMillis()
    val drawn = shape.copy(height = shape.height * (1 + 0.15f * shownLevel))
    painter.draw(canvas, faceEyes(drawn, if (motion) openness(now) else 1f, width.toFloat(), height.toFloat()))
  }

  private fun wake() {
    if (!motion) {
      shape = mood.shape
      invalidate()
      return
    }
    if (windowVisibility != VISIBLE) return
    if (!running) lastFrame = SystemClock.uptimeMillis()
    running = true
    removeCallbacks(tick)
    postOnAnimation(tick)
  }

  private fun sleep() {
    running = false
    removeCallbacks(tick)
  }

  private fun frame() {
    if (!running) return
    val now = SystemClock.uptimeMillis()
    // At most two frames' worth, so a change after a rest still eases in.
    val elapsed = (now - lastFrame).coerceIn(0L, 34L).toFloat()
    lastFrame = now
    if (now >= nextWander) wander(now)
    if (now >= blinkAt + BLINK_MS) blinkAt = now + Random.nextLong(2_200L, 5_800L)
    val target = mood.shape.let { it.copy(gazeX = it.gazeX + wanderX, gazeY = it.gazeY + wanderY) }
    shape = shape.toward(target, 1 - exp(-elapsed / EASE_MS))
    val heard = if (mood == CoverMood.LISTENING) level else 0f
    shownLevel += (heard - shownLevel) * (1 - exp(-elapsed / LEVEL_EASE_MS))
    invalidate()
    val blinking = now in blinkAt until blinkAt + BLINK_MS
    if (blinking || !shape.near(target) || shownLevel > 0.01f || mood == CoverMood.LISTENING) {
      postOnAnimation(tick)
    } else {
      // At rest until the next blink or glance.
      postDelayed(tick, (minOf(blinkAt, nextWander) - now).coerceAtLeast(16L))
    }
  }

  /** Where the eyes drift: around the room while idle, side to side while working. */
  private fun wander(now: Long) {
    when (mood) {
      CoverMood.THINKING -> {
        wanderX = if (wanderX > 0) -0.7f else 0.7f
        wanderY = 0f
        nextWander = now + 1_400L
      }
      CoverMood.IDLE, CoverMood.ASKING -> {
        val center = Random.nextFloat() < 0.4f
        wanderX = if (center) 0f else Random.nextFloat() * 1.2f - 0.6f
        wanderY = if (center) 0f else Random.nextFloat() * 0.8f - 0.4f
        nextWander = now + Random.nextLong(1_800L, 4_500L)
      }
      else -> {
        wanderX = 0f
        wanderY = 0f
        nextWander = now + 1_000L
      }
    }
  }

  private fun openness(now: Long): Float {
    if (mood == CoverMood.HAPPY || now !in blinkAt until blinkAt + BLINK_MS) return 1f
    return 1 - sin((now - blinkAt).toFloat() / BLINK_MS * PI.toFloat())
  }

  private companion object {
    const val BLINK_MS = 160L
    const val EASE_MS = 110f
    const val LEVEL_EASE_MS = 70f
  }
}

/** Draws eyes in the ink colour; lids and smiles cut through to whatever is behind. */
internal class FacePainter {
  private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
  private val cut = Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
  private val path = Path()

  fun draw(canvas: Canvas, eyes: List<EyeShape>) {
    for (eye in eyes) {
      val layer = canvas.saveLayer(eye.left - 1, eye.top - 1, eye.right + 1, eye.bottom + 1, null)
      canvas.drawRoundRect(eye.left, eye.top, eye.right, eye.bottom, eye.radius, eye.radius, ink)
      eye.lidPolygon()?.let { points ->
        path.reset()
        path.moveTo(points[0], points[1])
        for (index in 2 until points.size step 2) path.lineTo(points[index], points[index + 1])
        path.close()
        canvas.drawPath(path, cut)
      }
      eye.smileOval()?.let { canvas.drawOval(it[0], it[1], it[2], it[3], cut) }
      canvas.restoreToCount(layer)
    }
  }
}

/** The face at rest, for the widget, which cannot animate. */
internal fun coverFaceBitmap(mood: CoverMood, width: Int, height: Int): Bitmap {
  val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
  FacePainter().draw(Canvas(bitmap), faceEyes(mood.shape, 1f, width.toFloat(), height.toFloat()))
  return bitmap
}
