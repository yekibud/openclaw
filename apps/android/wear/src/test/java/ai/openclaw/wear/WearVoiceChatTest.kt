package ai.openclaw.wear

import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WearVoiceChatTest {
  private val voiceChat = WearVoiceChat(RuntimeEnvironment.getApplication(), diag = null) {}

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
}
