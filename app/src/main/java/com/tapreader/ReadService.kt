package com.tapreader
import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.*
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.*
import kotlin.math.abs

class ReadService : AccessibilityService() {
  private lateinit var wm: WindowManager
  private lateinit var bar: LinearLayout
  private lateinit var play: TextView
  private var picker: View? = null
  private val main = Handler(Looper.getMainLooper())
  private val seen = HashSet<String>()

  private fun params(w: Int, h: Int) = WindowManager.LayoutParams(w, h,
    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)

  override fun onServiceConnected() {
    Reader.init(this)
    wm = getSystemService(WindowManager::class.java)
    bar = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xEE222222.toInt()) }
    val lp = params(-2, -2).apply { gravity = Gravity.TOP or Gravity.START; x = 20; y = 400 }
    val extras = mutableListOf<View>()
    fun button(label: String, act: () -> Unit) = TextView(this).apply {
      text = label; textSize = 22f; setTextColor(-1); gravity = Gravity.CENTER
      setPadding(32, 24, 32, 24); setOnClickListener { act() }; bar.addView(this)
    }
    val handle = button("≡") {}
    var sx = 0f; var sy = 0f; var ox = 0; var oy = 0
    handle.setOnTouchListener { _, e ->
      if (e.action == MotionEvent.ACTION_DOWN) { sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y }
      if (e.action == MotionEvent.ACTION_MOVE) {
        lp.x = ox + (e.rawX - sx).toInt(); lp.y = oy + (e.rawY - sy).toInt()
        wm.updateViewLayout(bar, lp)
      }
      if (e.action == MotionEvent.ACTION_UP && abs(e.rawX - sx) < 10 && abs(e.rawY - sy) < 10)
        extras.forEach { it.visibility = if (it.visibility == View.GONE) View.VISIBLE else View.GONE }
      true
    }
    play = button("▶") {
      when {
        Reader.playing -> Reader.pause()
        Reader.paused -> Reader.resume()
        else -> pick()
      }
    }
    extras += button("◎") { Reader.stop(); pick() }
    extras += button("⏮") { Reader.skip(-1) }
    extras += button("⏭") { Reader.skip(1) }
    extras += button("+") { Reader.speed(0.25f) }
    extras += button("−") { Reader.speed(-0.25f) }
    extras += button("■") { unpick(); Reader.stop() }
    Reader.onState = { play.text = if (Reader.playing) "⏸" else "▶" }
    wm.addView(bar, lp)
  }

  private fun unpick() { picker?.let { wm.removeView(it) }; picker = null }

  private fun pick() {
    if (picker != null) return
    val v = View(this).apply { setBackgroundColor(0x22007AFF) }
    v.setOnTouchListener { _, e ->
      if (e.action == MotionEvent.ACTION_UP) {
        val x = e.rawX.toInt(); val y = e.rawY.toInt()
        unpick()
        main.postDelayed({ readFrom(x, y) }, 200)
      }
      true
    }
    picker = v
    wm.addView(v, params(-1, -1))
    wm.removeView(bar); wm.addView(bar, bar.layoutParams)
    Toast.makeText(this, "Tap where reading should start", Toast.LENGTH_SHORT).show()
  }

  private fun collect(n: AccessibilityNodeInfo?, out: MutableList<Pair<String, Rect>>) {
    if (n == null || !n.isVisibleToUser || n.isPassword) return
    val t = (n.text ?: n.contentDescription)?.toString()?.trim()
    if (!t.isNullOrEmpty()) out += t to Rect().also { n.getBoundsInScreen(it) }
    for (i in 0 until n.childCount) collect(n.getChild(i), out)
  }

  private fun readFrom(x: Int, y: Int) {
    val items = mutableListOf<Pair<String, Rect>>()
    collect(rootInActiveWindow, items)
    var start = items.indexOfFirst { it.second.contains(x, y) }
    if (start < 0) start = items.indexOfFirst { it.second.top >= y }
    if (start < 0) {
      Toast.makeText(this, "No readable text there", Toast.LENGTH_SHORT).show()
      return
    }
    seen.clear()
    seen.addAll(items.map { it.first })
    Reader.onEnd = { scrollOn() }
    Reader.load(items.drop(start).joinToString("\n") { it.first })
  }

  private fun scrollable(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
    if (n == null) return null
    if (n.isScrollable && n.isVisibleToUser) return n
    for (i in 0 until n.childCount) scrollable(n.getChild(i))?.let { return it }
    return null
  }

  private fun scrollOn() {
    val s = scrollable(rootInActiveWindow) ?: return
    if (!s.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return
    main.postDelayed({
      val items = mutableListOf<Pair<String, Rect>>()
      collect(rootInActiveWindow, items)
      val fresh = items.map { it.first }.filter { seen.add(it) }
      if (fresh.isNotEmpty() && Reader.onEnd != null) Reader.load(fresh.joinToString("\n"))
    }, 700)
  }

  override fun onAccessibilityEvent(e: AccessibilityEvent?) {}
  override fun onInterrupt() { Reader.pause() }
  override fun onDestroy() {
    Reader.onEnd = null; Reader.onState = null; Reader.stop()
    unpick(); wm.removeView(bar)
    super.onDestroy()
  }
}
