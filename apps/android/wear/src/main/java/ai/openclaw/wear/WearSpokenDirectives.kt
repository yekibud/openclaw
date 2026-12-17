package ai.openclaw.wear

private val THINK_HARD_PREFIX = Regex("""^\s*(?:please\s*,?\s*)?think\s+hard(?:er)?\b[\s,.:;!-]*""", RegexOption.IGNORE_CASE)

/**
 * Turns spoken shortcuts into Gateway directives that are easy to say but awkward to dictate.
 * "Think hard, <question>" becomes an inline `/think high` hint, which applies to that message only.
 * A bare "think hard" is left as text: a directive-only message would persist the level for the session.
 */
internal fun applySpokenDirectives(message: String): String {
  val match = THINK_HARD_PREFIX.find(message) ?: return message
  val rest = message.substring(match.range.last + 1).trim()
  return if (rest.isEmpty()) message else "/think high $rest"
}

// Each pattern must end its clause (punctuation or end of utterance), so "stop the timer" or "I'm done with the report"
// never ends Talk, while lead-ins such as "Okay, you can stop now" or "No, I mean, stop talking to me" do.
private const val CLAUSE_END = """\s*(?:$|[.!?,;—-])"""

private val TALK_STOP_PATTERNS =
  listOf(
    """\bstop(?: (?:now|again|it|that|there|please|already|talking(?: to me)?|listening))*$CLAUSE_END""",
    """\b(?:turn|switch|shut) (?:it |this |talk |yourself )?(?:off|down)$CLAUSE_END""",
    """\b(?:i )?(?:don't|do not) want to talk(?: anymore| now| to you| any more)?$CLAUSE_END""",
    // The recognizer often hears "would" or "should" for "will" ("that would be all" reached Claw as a request).
    """\b(?:be quiet|shut up|go away|that's enough|that(?:'ll|'d| will| would| should) be (?:all|it)|that'll do|enough for now|leave me alone|nothing else|that's everything)$CLAUSE_END""",
    """\b(?:we're|we are|i'm|i am) (?:all )?(?:done|finished)(?: now| here| talking| for now)?$CLAUSE_END""",
    """\b(?:end|exit|close|quit|finish|stop) (?:the |this |our )?(?:talk|conversation|chat|session|call)\b""",
    """\bhang up\b""",
    """\b(?:good ?bye|bye(?: bye)?|good night|that(?:'s| is) (?:all|it)(?: for now)?)\W*$""",
  ).map { Regex(it, RegexOption.IGNORE_CASE) }

// A stop phrase must close the utterance: "Hold on, stop, stop, no stop. Can you speak more slowly" ended Talk mid-request.
private const val MAX_WORDS_AFTER_STOP = 4
private val WORD = Regex("""[\p{L}\p{N}']+""")
private val NEGATED_BEFORE = Regex("""(?:\bno|n't|\bnot|\bnever)\s+$""", RegexOption.IGNORE_CASE)

/**
 * True when a final user transcript asks to end Talk, alone or at the end of a longer sentence ("Okay, you can stop now, I
 * meant we're done"). It does not count when more than a few words follow ("stop, stop, no stop, can you ..."), when it is
 * negated ("no stop", "don't stop"), or when the stop word starts a request ("stop the timer").
 */
internal fun isTalkStopPhrase(utterance: String): Boolean {
  val text = utterance.trim().replace('’', '\'').replace('‘', '\'')
  return TALK_STOP_PATTERNS.any { pattern ->
    pattern.findAll(text).any { match ->
      WORD.findAll(text.substring(match.range.last + 1)).count() <= MAX_WORDS_AFTER_STOP &&
        !NEGATED_BEFORE.containsMatchIn(text.substring(0, match.range.first))
    }
  }
}

private val UNFINISHED_ENDING =
  Regex(
    """\b(?:a|an|the|my|your|his|her|our|their|to|for|of|with|from|at|in|on|by|about|before|after|until|between|than|and|or|but|because|if|called|named|prior)\W*$""",
    RegexOption.IGNORE_CASE,
  )

/** True when [utterance] stops on a word that needs more after it ("add an event for", "when is the"). */
internal fun soundsUnfinished(utterance: String): Boolean = UNFINISHED_ENDING.containsMatchIn(utterance)
