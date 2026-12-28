package com.tapreader
import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.os.Handler
import android.os.Looper

object Reader {
  private var tts: TextToSpeech? = null
  private var ready = false
  private val main = Handler(Looper.getMainLooper())
  private var parts = listOf<String>()
  private var index = 0
  private var run = 0
  var rate = 1f
    private set
  var playing = false
    private set
  var onState: (() -> Unit)? = null
  var onEnd: (() -> Unit)? = null
  val paused get() = !playing && index < parts.size

  fun init(c: Context) {
    if (tts != null) return
    tts = TextToSpeech(c.applicationContext) {
      ready = it == TextToSpeech.SUCCESS
      if (ready && playing) speak()
    }
    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
      override fun onStart(id: String) {}
      @Deprecated("Deprecated in Java")
      override fun onError(id: String) = done(id)
      override fun onDone(id: String) = done(id)
    })
  }
  private fun done(id: String) {
    main.post {
      if (playing && id == run.toString()) { index++; speak() }
    }
  }
  fun load(text: String) {
    parts = text.split(Regex("(?<=[.!?।])\\s+|\\n+")).flatMap { it.chunked(3000) }.filter { it.isNotBlank() }
    index = 0
    resume()
  }
  fun resume() { playing = true; speak(); onState?.invoke() }
  private fun speak() {
    if (!ready) return
    if (index >= parts.size) {
      playing = false
      onState?.invoke()
      onEnd?.invoke()
      return
    }
    run++
    tts?.setSpeechRate(rate)
    tts?.speak(parts[index], TextToSpeech.QUEUE_FLUSH, null, run.toString())
  }
  fun pause() { playing = false; run++; tts?.stop(); onState?.invoke() }
  fun stop() { onEnd = null; pause(); parts = listOf(); index = 0; onState?.invoke() }
  fun skip(step: Int) {
    if (parts.isEmpty()) return
    index = (index + step).coerceIn(0, parts.size - 1)
    if (playing) speak()
  }
  fun speed(d: Float) { rate = (rate + d).coerceIn(0.5f, 3f); if (playing) speak() }
}
