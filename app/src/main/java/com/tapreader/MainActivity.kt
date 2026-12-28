package com.tapreader
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.view.Gravity
import android.widget.*

class MainActivity : Activity() {
  private lateinit var box: EditText
  private var dialog: AlertDialog? = null
  private var hlSpan: Any? = null

  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    Reader.init(this)
    box = EditText(this).apply { hint = "Paste or type text. Tap in it to choose where to start."; gravity = Gravity.TOP }
    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32) }
    root.addView(box, LinearLayout.LayoutParams(-1, 0, 1f))
    fun row(vararg items: Pair<String, () -> Unit>) {
      val r = LinearLayout(this)
      items.forEach { (label, act) ->
        r.addView(Button(this).apply { text = label; setOnClickListener { act() } }, LinearLayout.LayoutParams(0, -2, 1f))
      }
      root.addView(r)
    }
    row("Paste" to {
      val clip = getSystemService(ClipboardManager::class.java).primaryClip
      if (clip != null && clip.itemCount > 0) box.setText(clip.getItemAt(0).coerceToText(this))
    }, "Clear" to { Reader.stop(); box.setText("") })
    row("▶ Play" to {
      val text = box.text.toString()
      val parts = Reader.buildParts(pieces(text, box.selectionStart.coerceAtLeast(0)))
      Reader.stop()
      Reader.onSegment = { showBox(it) }
      Reader.loadParts(parts)
    }, "⏸ / Resume" to {
      if (Reader.playing) Reader.pause() else if (Reader.paused) Reader.resume()
    }, "■ Stop" to { Reader.stop() })
    row("Slower" to { Reader.speed(-0.25f) }, "Faster" to { Reader.speed(0.25f) })
    row("Voice" to { pickVoice() }, "Engine" to { openEngine() })
    setContentView(root)
  }

  private fun pieces(text: String, from: Int): List<Reader.Piece> {
    val out = mutableListOf<Reader.Piece>()
    var pos = from
    for (m in Regex("(?<=[.!?।])\\s+|\\n+").findAll(text, from)) {
      if (m.range.first > pos) out.add(Reader.Piece(text.substring(pos, m.range.first), Pair(pos, m.range.first)))
      pos = m.range.last + 1
    }
    if (pos < text.length) out.add(Reader.Piece(text.substring(pos), Pair(pos, text.length)))
    return out
  }

  // Highlights the sentence being read inside the text box.
  private fun showBox(part: Reader.Part?) {
    val sp = box.text
    hlSpan?.let { sp.removeSpan(it) }
    hlSpan = null
    if (part == null) return
    val a = (part.tags.firstOrNull() as? Pair<*, *>)?.first as? Int ?: return
    val b = (part.tags.lastOrNull() as? Pair<*, *>)?.second as? Int ?: return
    val s = a.coerceIn(0, sp.length)
    val e = b.coerceIn(0, sp.length)
    if (s >= e) return
    val span = BackgroundColorSpan(0x66FFD60A)
    sp.setSpan(span, s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    hlSpan = span
    try { box.bringPointIntoView(s) } catch (ex: Exception) {}
  }

  private fun pickVoice() {
    val list = Reader.voices()
    if (list.isEmpty()) {
      Toast.makeText(this, "No voices found. Tap Engine to install one.", Toast.LENGTH_LONG).show()
      return
    }
    val labels = list.map {
      "${it.locale.displayName} · ${it.name}" + if (it.isNetworkConnectionRequired) " (online)" else ""
    }.toTypedArray()
    val current = list.indexOfFirst { it.name == Reader.currentVoiceName() }
    AlertDialog.Builder(this)
      .setTitle("Choose voice (tap to hear it)")
      .setSingleChoiceItems(labels, current) { _, which ->
        Reader.setVoice(list[which])
        val sample = box.text.toString().trim().take(200)
        Reader.speakText(if (sample.isEmpty()) "Hello, this is how this voice sounds." else sample)
      }
      .setPositiveButton("Done") { _, _ -> Reader.stop() }
      .show()
  }

  private fun openEngine() {
    try {
      startActivity(Intent("com.android.settings.TTS_SETTINGS"))
    } catch (e: Exception) {
      startActivity(Intent(Settings.ACTION_SETTINGS))
    }
  }

  override fun onResume() {
    super.onResume()
    dialog?.dismiss()
    val on = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
      ?.contains("$packageName/") == true
    if (!on) dialog = AlertDialog.Builder(this)
      .setTitle("Turn on the floating button")
      .setMessage("Tap Reader needs Accessibility access to show the button and read the text on your screen. Nothing leaves this app except to your phone's speech engine.\n\nOpen settings, choose Tap Reader, and switch it on.")
      .setPositiveButton("Open settings") { _, _ -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
      .setNegativeButton("Only paste text", null)
      .show()
  }
}
