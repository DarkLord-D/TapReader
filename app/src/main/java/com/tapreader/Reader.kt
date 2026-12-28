package com.tapreader
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice

object Reader {
  private var tts: TextToSpeech? = null
  private var ready = false
  private var prefs: SharedPreferences? = null
  private val main = Handler(Looper.getMainLooper())
  private var parts = listOf<String>()
  private var index = 0
  private var run = 0
  private var queued = 0
  var rate = 1f
    private set
  var playing = false
    private set
  var onState: (() -> Unit)? = null
  var onEnd: (() -> Unit)? = null
  val paused get() = !playing && index < parts.size

  fun init(c: Context) {
    if (tts != null) return
    val p = c.applicationContext.getSharedPreferences("tapreader", Context.MODE_PRIVATE)
    prefs = p
    rate = p.getFloat("rate", 1f)
    tts = TextToSpeech(c.applicationContext) { status ->
      ready = status == TextToSpeech.SUCCESS
      if (ready) {
        applySavedVoice()
        if (playing) speak()
      }
    }
    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
      override fun onStart(id: String) = track(id, false)
      @Deprecated("Deprecated in Java")
      override fun onError(id: String) = track(id, true)
      override fun onDone(id: String) = track(id, true)
    })
  }

  // Utterance ids look like "run:index". Several sentences are queued ahead so the
  // engine never waits for us between sentences (this removes the gaps).
  private fun track(id: String, finished: Boolean) {
    val bits = id.split(":")
    val r = bits.getOrNull(0)?.toIntOrNull() ?: return
    val i = bits.getOrNull(1)?.toIntOrNull() ?: return
    main.post {
      if (r != run || !playing) return@post
      if (!finished) { index = i; return@post }
      if (i >= parts.size - 1) {
        index = parts.size
        playing = false
        onState?.invoke()
        onEnd?.invoke()
        return@post
      }
      if (queued < parts.size - 1) {
        queued++
        tts?.speak(parts[queued], TextToSpeech.QUEUE_ADD, null, "$r:$queued")
      }
    }
  }

  private fun clean(text: String): String = text
    .replace(Regex("https?://\\S+"), " ")
    .replace(Regex("[\\p{So}\\u2022|*#~^\\uFE0F\\u200D]"), " ")
    .replace(Regex("[ \\t]+"), " ")

  // Splits into sentences, then glues very short fragments (menu labels, titles)
  // onto the next piece so the voice flows instead of stopping every two words.
  private fun chunk(text: String): List<String> {
    val pieces = clean(text).split(Regex("(?<=[.!?।])\\s+|\\n+"))
      .map { it.trim() }.filter { it.isNotEmpty() }
    val out = mutableListOf<String>()
    var buf = ""
    for (p in pieces) {
      buf = when {
        buf.isEmpty() -> p
        buf.last() in ".!?।,;:" -> "$buf $p"
        else -> "$buf, $p"
      }
      if (buf.length >= 40) { out += buf; buf = "" }
    }
    if (buf.isNotEmpty()) out += buf
    return out.flatMap { it.chunked(3000) }
  }

  fun load(text: String) {
    parts = chunk(text)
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
    val r = run
    tts?.setSpeechRate(rate)
    tts?.speak(parts[index], TextToSpeech.QUEUE_FLUSH, null, "$r:$index")
    queued = index
    while (queued < parts.size - 1 && queued < index + 3) {
      queued++
      tts?.speak(parts[queued], TextToSpeech.QUEUE_ADD, null, "$r:$queued")
    }
  }

  fun pause() { playing = false; run++; tts?.stop(); onState?.invoke() }
  fun stop() { onEnd = null; pause(); parts = listOf(); index = 0; onState?.invoke() }
  fun skip(step: Int) {
    if (parts.isEmpty()) return
    index = (index + step).coerceIn(0, parts.size - 1)
    if (playing) speak()
  }
  fun speed(d: Float) {
    rate = (rate + d).coerceIn(0.5f, 3f)
    prefs?.edit()?.putFloat("rate", rate)?.apply()
    if (playing) speak()
  }

  // ---- voices ----
  fun voices(): List<Voice> =
    (tts?.voices ?: emptySet())
      .filter { !it.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
      .sortedWith(compareBy({ rank(it) }, { it.locale.displayName }, { it.name }))

  private fun rank(v: Voice) = when (v.locale.language) { "en" -> 0; "hi" -> 1; else -> 2 }

  fun currentVoiceName(): String? = tts?.voice?.name

  fun setVoice(v: Voice) {
    tts?.setVoice(v)
    prefs?.edit()?.putString("voice", v.name)?.apply()
  }

  private fun applySavedVoice() {
    val name = prefs?.getString("voice", null) ?: return
    tts?.voices?.firstOrNull { it.name == name }?.let { tts?.setVoice(it) }
  }
}
