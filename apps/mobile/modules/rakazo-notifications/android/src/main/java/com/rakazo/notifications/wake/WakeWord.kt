package com.rakazo.notifications.wake

/**
 * Finds the wake word at the start of what the recognizer heard. A made-up name comes back spelled
 * many ways ("루프니" as "루피니" or "누프니"), so Hangul is compared letter by letter (jamo) and a
 * little difference is allowed. A short lead such as "야" or "hey" before the word is skipped.
 */
internal object WakeWord {
  /** What follows [word] in [heard], "" when the word came alone, or null when it was not said. */
  fun command(word: String, heard: String): String? {
    val target = letters(word).map { it.letter }
    if (target.isEmpty()) return null
    val said = letters(heard)
    val allowed = maxOf(1, target.size / 4)
    val starts = said.indices.filter { it == 0 || said[it].char != said[it - 1].char }.take(MAX_LEAD + 1)
    for (index in starts) {
      val length = match(target, said, index, allowed) ?: continue
      val end = said[index + length - 1].char + 1
      return heard.substring(end).trimStart(::separator).let(::dropVocative).trim()
    }
    return null
  }

  /** The length of the shortest stretch of [said] from [from] within [allowed] edits of [target]. */
  private fun match(target: List<Char>, said: List<Letter>, from: Int, allowed: Int): Int? {
    val longest = minOf(said.size - from, target.size + allowed)
    if (longest < target.size - allowed) return null
    // previous[i]: edits between the first i letters of target and the stretch one letter shorter.
    var previous = IntArray(target.size + 1) { it }
    var best: Pair<Int, Int>? = null
    for (j in 1..longest) {
      val current = IntArray(target.size + 1)
      current[0] = j
      for (i in 1..target.size) {
        val swap = if (target[i - 1] == said[from + j - 1].letter) 0 else 1
        current[i] = minOf(previous[i - 1] + swap, previous[i] + 1, current[i - 1] + 1)
      }
      val distance = current[target.size]
      if (distance <= allowed && (best == null || distance < best.second)) best = j to distance
      previous = current
    }
    return best?.first
  }

  private fun dropVocative(rest: String): String {
    val vocative = VOCATIVES.firstOrNull { rest.startsWith(it) && rest.drop(it.length).firstOrNull()?.let(::separator) != false }
    return if (vocative == null) rest else rest.drop(vocative.length).trimStart(::separator)
  }

  private fun separator(char: Char) = !char.isLetterOrDigit()

  /** One letter of [text], with the index of the character it came from. */
  private data class Letter(val letter: Char, val char: Int)

  private fun letters(text: String): List<Letter> = buildList {
    for ((index, char) in text.withIndex()) {
      if (!char.isLetterOrDigit()) continue
      if (char in '가'..'힣') {
        val syllable = char - '가'
        add(Letter(INITIALS[syllable / (21 * 28)], index))
        add(Letter(MEDIALS[syllable % (21 * 28) / 28], index))
        if (syllable % 28 != 0) add(Letter(FINALS[syllable % 28 - 1], index))
      } else {
        add(Letter(char.lowercaseChar(), index))
      }
    }
  }

  /** Characters that may come before the word. */
  private const val MAX_LEAD = 3
  private val VOCATIVES = listOf("야", "아")
  private const val INITIALS = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
  private const val MEDIALS = "ㅏㅐㅑㅒㅓㅔㅕㅖㅗㅘㅙㅚㅛㅜㅝㅞㅟㅠㅡㅢㅣ"
  private const val FINALS = "ㄱㄲㄳㄴㄵㄶㄷㄹㄺㄻㄼㄽㄾㄿㅀㅁㅂㅄㅅㅆㅇㅈㅊㅋㅌㅍㅎ"
}
