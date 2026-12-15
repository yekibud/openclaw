package ai.openclaw.wear

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.UUID

internal class WearReplySpeaker(
  context: Context,
  voiceName: String? = null,
  private val diag: WearDiagFile? = (context.applicationContext as? WearApplication)?.diagFile,
) {
  // TTS can wait for its initialization lock or Binder. Keep its entire lifecycle
  // and callbacks on one queue; UI callers never acquire a lock held by the engine.
  private val worker = HandlerThread("WearReplySpeaker").apply { start() }
  private val handler = Handler(worker.looper)
  private val _isSpeaking = MutableStateFlow(false)
  val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()
  private val _failed = MutableStateFlow(false)
  val failed: StateFlow<Boolean> = _failed.asStateFlow()

  /** Installed English voices (Indian English first), by engine voice name. Empty until the engine is ready. */
  private val _availableVoices = MutableStateFlow<List<String>>(emptyList())
  val availableVoices: StateFlow<List<String>> = _availableVoices.asStateFlow()
  private var preferredVoice: String? = voiceName
  private val audioFocus = WearAudioFocusController(context, ::stop)
  private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)

  // Debug builds: where a reply goes and how loud, to tell a silent reply (muted speaker after earbuds disconnect,
  // engine error, focus refused) from one never sent; logcat rotates before a report away from adb can be read.
  private fun log(message: String) {
    diag?.append("speaker: $message")
  }

  private fun outputs(): String {
    val manager = audioManager ?: return "unknown"
    val devices = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).joinToString(",") { outputName(it.type) }
    val volume = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
    return "outputs=$devices media_volume=$volume/${manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}"
  }

  private val deviceCallback =
    object : AudioDeviceCallback() {
      override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = log("output added ${added.filter { it.isSink }.joinToString(",") { outputName(it.type) }}; ${outputs()}")

      override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = log("output removed ${removed.filter { it.isSink }.joinToString(",") { outputName(it.type) }}; ${outputs()}")
    }

  private var engine: TextToSpeech? = null
  private var ready = false
  private var initializationFailed = false
  private var closed = false
  private var pendingText: String? = null
  private var pendingPace: WearSpeechPace = WearSpeechPace.Default
  private var activeUtterance: String? = null
  private var onFinished: (() -> Unit)? = null

  // The reply being read, kept to repeat it with an on-watch voice when the chosen network voice fails or stays silent
  // (a network voice depends on the watch's data link, which drops when the phone's Bluetooth link loses DNS).
  private var replyText: String? = null
  private var replyPace: WearSpeechPace = WearSpeechPace.Default
  private var usingLocalVoice = false
  private val replyUtterances = mutableSetOf<String>()
  private var replyStarted = false
  private val silentNetworkVoice = Runnable { onNetworkVoiceSilent() }

  private val appContext = context.applicationContext
  private var engineGeneration = 0
  private var engineReplaced = false // at most once per reply

  private val progressListener =
    object : UtteranceProgressListener() {
      override fun onStart(utteranceId: String) {
        handler.post {
          if (utteranceId in replyUtterances && !replyStarted) {
            replyStarted = true
            log("started")
          }
          if (!closed && activeUtterance == utteranceId) _isSpeaking.value = true
        }
      }

      override fun onDone(utteranceId: String) = finish(utteranceId, failed = false)

      @Suppress("OVERRIDE_DEPRECATION")
      override fun onError(utteranceId: String) = finish(utteranceId, failed = true)

      override fun onError(
        utteranceId: String,
        errorCode: Int,
      ) {
        log("engine error $errorCode")
        finish(utteranceId, failed = true)
      }

      override fun onStop(
        utteranceId: String,
        interrupted: Boolean,
      ) = finish(utteranceId, failed = false)
    }

  init {
    if (diag != null) audioManager?.registerAudioDeviceCallback(deviceCallback, handler)
    handler.post { createEngine() }
  }

  private fun createEngine() {
    val generation = ++engineGeneration
    ready = false
    initializationFailed = false
    engine =
      TextToSpeech(appContext) { status ->
        handler.post {
          if (!closed && generation == engineGeneration) {
            ready = status == TextToSpeech.SUCCESS
            initializationFailed = !ready
            if (ready) {
              configureEngine()
            } else if (pendingText != null) {
              fail()
            }
          }
        }
      }.also { it.setOnUtteranceProgressListener(progressListener) }
  }

  /**
   * Read [text] with a new engine. The engine's service can die under a running app (a Play Store update of Google's
   * speech package kills it, 2026-12-14); the old handle still looks ready but refuses every text from then on.
   */
  private fun replaceEngine(
    text: String,
    pace: WearSpeechPace,
  ) {
    log("replacing the engine")
    engineReplaced = true
    handler.removeCallbacks(silentNetworkVoice)
    activeUtterance = null
    pendingText = text
    pendingPace = pace
    engine?.shutdown()
    createEngine()
  }

  private fun configureEngine() {
    val currentEngine = engine ?: return
    currentEngine.language = Locale.getDefault()
    currentEngine.setAudioAttributes(wearSpeechAudioAttributes)
    val all = runCatching { currentEngine.voices.orEmpty() }.getOrDefault(emptySet()).filter { it.locale.language == "en" }
    // Network voices are fine on a watch with LTE; voices whose data is not installed cannot be selected here.
    // Google TTS flags whole language packs as not installed, but its network voices still synthesize without the
    // pack (the engine accepted them), so keep network voices; drop only local voices whose data is missing.
    val voices =
      all
        .filter { it.isNetworkConnectionRequired || !it.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
        .sortedWith(compareBy({ it.locale.country != "IN" }, { it.isNetworkConnectionRequired }, { it.locale.toLanguageTag() }, { it.name }))
    _availableVoices.value = voices.map { it.name }
    applyPreferredVoice()
    pendingText?.let { text -> speakReady(text, pendingPace, takeFinished()) }
  }

  private fun applyPreferredVoice() {
    val currentEngine = engine ?: return
    val wanted = preferredVoice ?: return
    val voice = runCatching { currentEngine.voices.orEmpty() }.getOrDefault(emptySet()).firstOrNull { it.name == wanted } ?: return
    currentEngine.setVoice(voice)
  }

  /** Switch the reading voice by engine voice name (null = engine default); takes effect on the next utterance. */
  fun setVoice(name: String?) {
    handler.post {
      if (closed) return@post
      preferredVoice = name
      if (name == null) engine?.language = Locale.getDefault() else applyPreferredVoice()
    }
  }

  fun speak(text: String) = speak(text, WearSpeechPace.Default, onDone = null)

  /**
   * Read [text] at [pace]: sentence by sentence with exact silences between them when it asks for pauses. [onDone] runs
   * once, after the last sentence or when the speech fails or is stopped (on the speaker's worker thread).
   */
  fun speak(
    text: String,
    pace: WearSpeechPace,
    onDone: (() -> Unit)?,
  ) {
    val normalized = text.trim().takeIf(String::isNotEmpty)
    if (normalized == null) {
      onDone?.invoke()
      return
    }
    handler.post {
      if (closed) return@post
      engineReplaced = false
      speakReady(normalized, pace, onDone)
    }
  }

  private fun speakReady(
    text: String,
    pace: WearSpeechPace = WearSpeechPace.Default,
    onDone: (() -> Unit)? = null,
  ) {
    stopSpeaking() // ends (and reports) any earlier reply first
    onFinished = onDone
    log("speak chars=${text.length} ready=$ready ${outputs()}")
    if (initializationFailed) {
      log("engine failed to initialize")
      if (engineReplaced) fail() else replaceEngine(text, pace)
      return
    }
    if (!ready) {
      pendingText = text
      pendingPace = pace
      return
    }
    if (!audioFocus.request()) {
      log("audio focus refused")
      fail()
      return
    }
    replyText = text
    replyPace = pace
    startUtterances(text, pace, localVoice = false)
  }

  private fun startUtterances(
    text: String,
    pace: WearSpeechPace,
    localVoice: Boolean,
  ) {
    val currentEngine = engine ?: return
    val afterFallback = usingLocalVoice
    usingLocalVoice = localVoice
    when {
      localVoice -> useLocalVoice()

      // The engine default (no chosen voice) comes back only through the language once a fallback replaced it.
      preferredVoice == null && afterFallback -> currentEngine.language = Locale.getDefault()

      else -> applyPreferredVoice()
    }
    val network = !localVoice && currentEngine.voice?.isNetworkConnectionRequired == true
    val params =
      Bundle().apply {
        if (network) putString(TextToSpeech.Engine.KEY_FEATURE_NETWORK_TIMEOUT_MS, NETWORK_VOICE_TIMEOUT_MS.toString())
      }
    currentEngine.setSpeechRate(pace.rate)
    replyUtterances.clear()
    replyStarted = false
    val sentences = if (pace.pauseMillis > 0) splitSentences(text) else listOf(text)
    // Only the last utterance id is "active": earlier sentences and silences finishing do not end the reply.
    var last = ""
    var result = TextToSpeech.SUCCESS
    sentences.forEachIndexed { index, sentence ->
      if (index > 0) {
        val gap = UUID.randomUUID().toString()
        replyUtterances += gap
        result = result.coerceAtMost(currentEngine.playSilentUtterance(pace.pauseMillis, TextToSpeech.QUEUE_ADD, gap))
      }
      last = UUID.randomUUID().toString()
      replyUtterances += last
      val mode = if (index == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
      result = result.coerceAtMost(currentEngine.speak(sentence, mode, params, last))
    }
    activeUtterance = last
    handler.removeCallbacks(silentNetworkVoice)
    if (network) handler.postDelayed(silentNetworkVoice, NETWORK_VOICE_START_MS)
    log("voice=${currentEngine.voice?.name} local=$localVoice")
    if (result != TextToSpeech.SUCCESS) {
      log("engine refused the text: $result")
      if (engineReplaced) finish(last, failed = true) else replaceEngine(text, pace)
    }
  }

  private fun finish(
    utteranceId: String,
    failed: Boolean,
  ) {
    handler.post {
      // A flushed/stopped request cannot clear a replacement request's focus or error.
      if (closed || activeUtterance != utteranceId) return@post
      handler.removeCallbacks(silentNetworkVoice)
      if (failed && !usingLocalVoice && engine?.voice?.isNetworkConnectionRequired == true) {
        restartWithLocalVoice("network voice failed")
        return@post
      }
      log(if (failed) "finished with error" else "finished")
      activeUtterance = null
      _isSpeaking.value = false
      _failed.value = failed
      audioFocus.abandon()
      takeFinished()?.invoke()
    }
  }

  private fun takeFinished(): (() -> Unit)? = onFinished.also { onFinished = null }

  private fun onNetworkVoiceSilent() {
    if (closed || activeUtterance == null || replyStarted || usingLocalVoice) return
    restartWithLocalVoice("network voice silent for ${NETWORK_VOICE_START_MS / 1000} s")
  }

  /** Reads the current reply again from the start with an on-watch voice; the caller's onDone still runs once. */
  private fun restartWithLocalVoice(reason: String) {
    val text = replyText ?: return
    log("$reason: repeating with an on-watch voice")
    activeUtterance = null // the stopped network utterance must not end this reply
    engine?.stop()
    startUtterances(text, replyPace, localVoice = true)
  }

  private fun useLocalVoice() {
    val currentEngine = engine ?: return
    val wanted = currentEngine.voice?.locale ?: Locale.getDefault()
    val local =
      runCatching { currentEngine.voices.orEmpty() }
        .getOrDefault(emptySet())
        .filter { !it.isNetworkConnectionRequired && !it.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
        .sortedWith(compareBy({ it.locale != wanted }, { it.locale.language != wanted.language }, { it.name }))
        .firstOrNull()
    if (local != null) currentEngine.setVoice(local) else currentEngine.language = Locale.getDefault()
  }

  private fun fail() {
    pendingText = null
    activeUtterance = null
    _isSpeaking.value = false
    _failed.value = true
    audioFocus.abandon()
    takeFinished()?.invoke()
  }

  fun stop() {
    handler.post {
      if (!closed) stopSpeaking()
    }
  }

  private fun stopSpeaking() {
    handler.removeCallbacks(silentNetworkVoice)
    pendingText = null
    activeUtterance = null
    _isSpeaking.value = false
    _failed.value = false
    audioFocus.abandon()
    engine?.stop()
    takeFinished()?.invoke()
  }

  fun shutdown() {
    handler.post {
      if (closed) return@post
      closed = true
      audioManager?.unregisterAudioDeviceCallback(deviceCallback)
      try {
        stopSpeaking()
        engine?.shutdown()
        engine = null
        ready = false
      } finally {
        // Late callbacks and calls are harmless: post() rejects them after the queue exits.
        worker.quitSafely()
      }
    }
  }
}

// Google TTS gives up on a network voice after this long; then the reply repeats with an on-watch voice.
private const val NETWORK_VOICE_TIMEOUT_MS = 2_500L

// A network voice that has not started after this long (no error either) counts as silent.
private const val NETWORK_VOICE_START_MS = 5_000L

private fun outputName(type: Int): String =
  when (type) {
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bt_a2dp"
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bt_sco"
    AudioDeviceInfo.TYPE_BLE_HEADSET -> "ble_headset"
    AudioDeviceInfo.TYPE_BLE_SPEAKER -> "ble_speaker"
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired"
    else -> "type$type"
  }

/** How a reply is read: engine speech rate (1.0 = normal) and the silence between sentences. */
internal data class WearSpeechPace(
  val rate: Float,
  val pauseMillis: Long,
) {
  companion object {
    val Default = WearSpeechPace(rate = 1.0f, pauseMillis = 0L)
  }
}

// Not after "Dr." / "e.g." / an initial ("J. Smith"): a pause there would split a name or phrase.
private val SENTENCE_END =
  Regex("""(?<!\b(?:Dr|Mr|Mrs|Ms|St|Jr|Sr|vs|e\.g|i\.e|[A-Z])\.)(?<=[.!?…])\s+(?=\S)""")

/** Sentences of a reply, for reading with pauses; a reply without sentence punctuation stays one piece. */
internal fun splitSentences(text: String): List<String> = text.split(SENTENCE_END).map(String::trim).filter(String::isNotEmpty)
