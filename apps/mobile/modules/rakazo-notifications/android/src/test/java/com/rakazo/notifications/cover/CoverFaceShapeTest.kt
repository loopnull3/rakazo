package com.rakazo.notifications.cover

import org.junit.Assert.assertTrue
import org.junit.Test

class CoverFaceShapeTest {
  @Test
  fun `keeps both eyes inside the face in every mood, gaze and loudness`() {
    for ((width, height) in listOf(320f to 96f, 320f to 72f, 200f to 200f)) {
      for (mood in CoverMood.values()) {
        for (gazeX in listOf(-1f, 1f)) {
          for (gazeY in listOf(-1f, 1f)) {
            val loudest = mood.shape.copy(height = mood.shape.height * 1.15f, gazeX = gazeX, gazeY = gazeY)
            for (eye in faceEyes(loudest, 1f, width, height)) {
              assertTrue("$mood at $gazeX, $gazeY in $width x $height", eye.left >= 0 && eye.right <= width)
              assertTrue("$mood at $gazeX, $gazeY in $width x $height", eye.top >= 0 && eye.bottom <= height)
            }
          }
        }
      }
    }
  }
}
