package com.rakazo.notifications.wake

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WakeWordTest {
  @Test
  fun findsTheWordAndWhatFollowsIt() {
    assertEquals("엄마한테 늦는다고 문자 보내줘.", WakeWord.command("루프니", "루프니, 엄마한테 늦는다고 문자 보내줘."))
    assertEquals("", WakeWord.command("루프니", "루프니."))
    assertEquals("call the restaurant", WakeWord.command("Rakazo", "Hey Rakazo, call the restaurant"))
  }

  @Test
  fun toleratesHowARecognizerSpellsAMadeUpName() {
    assertEquals("날씨 알려줘", WakeWord.command("루프니", "루피니 날씨 알려줘"))
    assertEquals("날씨 알려줘", WakeWord.command("루프니", "누프니야 날씨 알려줘"))
    assertEquals("날씨 알려줘", WakeWord.command("루 프니", "야 루프 니 날씨 알려줘"))
  }

  @Test
  fun ignoresSpeechThatIsNotAddressedToIt() {
    assertNull(WakeWord.command("루프니", "부르니까 왔지"))
    assertNull(WakeWord.command("루프니", "오늘 회의에서 루프니 얘기가 나왔어"))
    assertNull(WakeWord.command("", "루프니"))
  }
}
