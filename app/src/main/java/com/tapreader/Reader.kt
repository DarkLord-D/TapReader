package com.tapreader
import android.content.Context
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice

object Reader {
  // A Piece is one sentence/fragment of text plus a "tag" the caller wants back (e.g. where it is on screen).
  class Piece(val text: String, val tag: Any? = null)
  // A Part is what is actually spoken: one or more merged pieces.
  class Part(val text: String, val tags: List<Any?>)

  private var app: Context? = null
  private var tts: TextToSpeech? = null
  private var ready = false
  private var prefs: SharedPreferences? = null
  private var wake: PowerManager.WakeLock? = null
  private var focus: AudioFocusRequest? = null
  private var resumeOnGain = false
  private val main = Handler(Looper.getMainLooper())
  private var parts = listOf<Part>()
  private var index = 0
  private var run = 0
  private var queued = 0
  var rate = 1f
    private set
  var playing = false
    private set
  var onState: (() -> Unit)? = null
  var onEnd: (() -> Unit)? = null
  var onSegment: ((Part?) -> Unit)? = null
  val paused get() = !playing && index < parts.size

  private val attrs = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_MEDIA)
    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
    .build()

  private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
    when (change) {
      AudioManager.AUDIOFOCUS_LOSS -> {
        resumeOnGain = false
        if (playing) pause()
      }
      AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
        if (playing) { resumeOnGain = true; halt(true) }
      }
      AudioManager.AUDIOFOCUS_GAIN -> {
        if (resumeOnGain) { resumeOnGain = false; resume() }
      }
      else -> {}
    }
  }

  fun init(c: Context) {
    if (tts != null) return
    val ctx = c.applicationContext
    app = ctx
    val p = ctx.getSharedPreferences("tapreader", Context.MODE_PRIVATE)
    prefs = p
    rate = p.getFloat("rate", 1f)
    tts = TextToSpeech(ctx) { status ->
      ready = status == TextToSpeech.SUCCESS
      if (ready) {
        tts?.setAudioAttributes(attrs)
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
  // engine never waits for us between sentences (no gaps).
  private fun track(id: String, finished: Boolean) {
    val bits = id.split(":")
    val r = bits.getOrNull(0)?.toIntOrNull() ?: return
    val i = bits.getOrNull(1)?.toIntOrNull() ?: return
    main.post {
      if (r != run || !playing) return@post
      if (!finished) {
        if (i in parts.indices) { index = i; onSegment?.invoke(parts[i]) }
        return@post
      }
      if (i >= parts.size - 1) { finish(); return@post }
      if (queued < parts.size - 1) {
        queued++
        tts?.speak(parts[queued].text, TextToSpeech.QUEUE_ADD, null, "$r:$queued")
      }
    }
  }

  private fun clean(text: String): String = text
    .replace(Regex("https?://\\S+"), " ")
    .replace(Regex("[\\p{So}\\u2022|*#~^\\uFE0F\\u200D]"), " ")
    .replace(Regex("[ \\t]+"), " ")

  // Cleans the pieces and glues very short fragments (menu labels, titles) onto the next one
  // so the voice flows instead of stopping every two words.
  fun buildParts(pieces: List<Piece>): List<Part> {
    val out = mutableListOf<Part>()
    var buf = ""
    var tags = mutableListOf<Any?>()
    fun flush() {
      if (buf.isEmpty()) return
      val copy = tags.toList()
      for (chunk in buf.chunked(3000)) out.add(Part(chunk, copy))
      buf = ""
      tags = mutableListOf()
    }
    for (p in pieces) {
      val t = clean(p.text).trim()
      if (t.isEmpty()) continue
      buf = when {
        buf.isEmpty() -> t
        buf.last() in ".!?।,;:" -> "$buf $t"
        else -> "$buf, $t"
      }
      tags.add(p.tag)
      if (buf.length >= 40) flush()
    }
    flush()
    return out
  }

  fun loadParts(p: List<Part>) {
    if (p.isEmpty()) return
    parts = p
    index = 0
    resume()
  }

  fun speakText(t: String) {
    stop()
    loadParts(buildParts(listOf(Piece(t))))
  }

  fun resume() {
    playing = true
    gainFocus()
    acquireWake()
    speak()
    onState?.invoke()
  }

  private fun speak() {
    if (!ready) return
    if (index >= parts.size) { finish(); return }
    run++
    val r = run
    tts?.setSpeechRate(rate)
    tts?.speak(parts[index].text, TextToSpeech.QUEUE_FLUSH, null, "$r:$index")
    queued = index
    while (queued < parts.size - 1 && queued < index + 3) {
      queued++
      tts?.speak(parts[queued].text, TextToSpeech.QUEUE_ADD, null, "$r:$queued")
    }
  }

  private fun finish() {
    index = parts.size
    playing = false
    releaseWake()
    abandonFocus()
    onSegment?.invoke(null)
    onState?.invoke()
    onEnd?.invoke()
  }

  private fun halt(keepFocus: Boolean) {
    playing = false
    run++
    tts?.stop()
    releaseWake()
    if (!keepFocus) abandonFocus()
    onState?.invoke()
  }

  fun pause() = halt(false)

  fun stop() {
    onEnd = null
    halt(false)
    parts = listOf()
    index = 0
    onSegment?.invoke(null)
    onSegment = null
    onState?.invoke()
  }

  fun skip(step: Int) {
    if (parts.isEmpty()) return
    index = (index + step).coerceIn(0, parts.size - 1)
    if (playing) speak() else onSegment?.invoke(parts[index])
  }

  fun speed(d: Float) {
    rate = (rate + d).coerceIn(0.5f, 3f)
    prefs?.edit()?.putFloat("rate", rate)?.apply()
    if (playing) speak()
  }

  // ---- keep reading with the screen off ----
  private fun acquireWake() {
    val pm = app?.getSystemService(PowerManager::class.java) ?: return
    if (wake == null) {
      wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tapreader:reading").apply { setReferenceCounted(false) }
    }
    wake?.acquire(6 * 60 * 60 * 1000L)
  }

  private fun releaseWake() {
    wake?.let { if (it.isHeld) it.release() }
  }

  private fun gainFocus() {
    val am = app?.getSystemService(AudioManager::class.java) ?: return
    val req = focus ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
      .setAudioAttributes(attrs)
      .setOnAudioFocusChangeListener(focusListener, main)
      .build().also { focus = it }
    am.requestAudioFocus(req)
  }

  private fun abandonFocus() {
    val am = app?.getSystemService(AudioManager::class.java) ?: return
    focus?.let { am.abandonAudioFocusRequest(it) }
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
