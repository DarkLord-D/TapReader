package com.tapreader
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.*

class MainActivity : Activity() {
  private lateinit var box: EditText
  private var dialog: AlertDialog? = null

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
      Reader.onEnd = null
      Reader.load(box.text.substring(box.selectionStart.coerceAtLeast(0)))
    }, "⏸ / Resume" to {
      if (Reader.playing) Reader.pause() else if (Reader.paused) Reader.resume()
    }, "■ Stop" to { Reader.stop() })
    row("Slower" to { Reader.speed(-0.25f) }, "Faster" to { Reader.speed(0.25f) })
    row("Voice" to { pickVoice() }, "Engine" to { openEngine() })
    setContentView(root)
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
        Reader.onEnd = null
        val sample = box.text.toString().trim().take(200)
        Reader.load(if (sample.isEmpty()) "Hello, this is how this voice sounds." else sample)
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
