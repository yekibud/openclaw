package ai.openclaw.wear

import android.os.Bundle
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WearVoiceChatTest {
  private val sent = mutableListOf<String>()
  private val voiceChat = WearVoiceChat(RuntimeEnvironment.getApplication(), diag = null) { sent += it }

  @Test
  fun noAnswerClosesAWaitingVoiceChat() = verifyNoAnswer(from = WearVoiceChatState.Sending, to = WearVoiceChatState.Off)

  @Test
  fun noAnswerReturnsPushToTalkToWaitingForAHold() = verifyNoAnswer(from = WearVoiceChatState.Sending, to = WearVoiceChatState.Waiting, pushToTalk = true)

  @Test
  fun noAnswerNeverInterruptsANewUtteranceOrAReply() {
    verifyNoAnswer(from = WearVoiceChatState.Listening, to = WearVoiceChatState.Listening)
    verifyNoAnswer(from = WearVoiceChatState.Speaking, to = WearVoiceChatState.Speaking)
  }

  private fun verifyNoAnswer(
    from: WearVoiceChatState,
    to: WearVoiceChatState,
    pushToTalk: Boolean = false,
  ) {
    @Suppress("UNCHECKED_CAST")
    (voiceChat.talkTestField("_state") as MutableStateFlow<WearVoiceChatState>).value = from
    voiceChat.setTalkTestField("pushToTalkOnly", pushToTalk)
    voiceChat.noAnswer()
    shadowOf(Looper.getMainLooper()).idle()
    assertEquals(to, voiceChat.state.value)
  }

  @Test
  fun unclearSpeechAfterAnUnfinishedPieceDoesNotSendIt() {
    startListening()
    hear("add an event for")
    fail(spoke = true)
    assertEquals(emptyList<String>(), sent)
    pass(1_000)
    hear("Nori two days before the stay ends")
    pass(2_000)
    assertEquals(listOf("add an event for Nori two days before the stay ends"), sent)
  }

  @Test
  fun anUnfinishedPieceWaitsLongerThanAWholeRequest() {
    startListening()
    hear("when is the")
    pass(4_500)
    assertEquals(emptyList<String>(), sent)
    pass(1_000)
    assertEquals(listOf("when is the"), sent)
  }

  @Test
  fun aWholeRequestIsStillSentAfterTheShortPause() {
    startListening()
    hear("next")
    fail(spoke = false)
    assertEquals(emptyList<String>(), sent)
    pass(1_600)
    assertEquals(listOf("next"), sent)
  }

  @Test
  fun wordsReportedBeforeAnErrorAreKept() {
    startListening()
    hear("look through the")
    recognizer().triggerOnPartialResults(words("Claw reports room"))
    pass(6_000) // still speaking: nothing is sent yet
    assertEquals(emptyList<String>(), sent)
    fail(spoke = false)
    pass(1_600)
    assertEquals(listOf("look through the Claw reports room"), sent)
  }

  @Test
  fun constantNoiseCannotHoldARequestBack() {
    startListening()
    hear("when is the")
    repeat(4) {
      fail(spoke = true)
      pass(400)
    }
    assertEquals(listOf("when is the"), sent)
  }

  @Test
  fun releasingAHoldSendsAtOnceEvenWhenUnfinished() {
    startListening()
    voiceChat.holdStart()
    pass(0)
    hear("add an event for")
    voiceChat.holdEnd()
    pass(0)
    assertEquals(listOf("add an event for"), sent)
  }

  private fun startListening() {
    voiceChat.start(greeting = false)
    pass(0)
  }

  private fun recognizer(): ShadowSpeechRecognizer = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())

  private fun beginSpeech() = (voiceChat.talkTestField("listener") as RecognitionListener).onBeginningOfSpeech()

  private fun words(text: String) = Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text)) }

  private fun hear(text: String) {
    beginSpeech()
    recognizer().triggerOnResults(words(text))
    pass(0)
  }

  private fun fail(spoke: Boolean) {
    if (spoke) beginSpeech()
    recognizer().triggerOnError(SpeechRecognizer.ERROR_NO_MATCH)
    pass(0)
  }

  private fun pass(millis: Long) = shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)
}
