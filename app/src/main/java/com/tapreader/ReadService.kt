package com.tapreader
import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.*
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.*
import kotlin.math.abs

private const val CH = 20000

// Full-screen, untouchable overlay that draws the yellow highlight boxes.
class HighlightView(c: Context) : View(c) {
  var rects: List<RectF> = emptyList()
  private val d = resources.displayMetrics.density
  private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x55FFD60A }
  private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    color = 0xCCFFD60A.toInt(); style = Paint.Style.STROKE; strokeWidth = 2f * d
  }
  override fun onDraw(canvas: Canvas) {
    val loc = IntArray(2)
    getLocationOnScreen(loc)
    val rad = 6f * d
    for (r in rects) {
      val rr = RectF(r.left - loc[0], r.top - loc[1], r.right - loc[0], r.bottom - loc[1])
      canvas.drawRoundRect(rr, rad, rad, fill)
      canvas.drawRoundRect(rr, rad, rad, line)
    }
  }
}

// One piece of on-screen text: its words, where it is, and the accessibility node it came from.
class NT(val text: String, val bounds: Rect, val node: AccessibilityNodeInfo) {
  val hasText = node.text != null
  val chunks = HashMap<Int, Array<RectF?>?>()
  var gen = 0
  var dead = false
}
class PieceRef(val nt: NT, val a: Int, val b: Int)
class Hit(val rects: List<RectF>, val below: Boolean)

class ReadService : AccessibilityService() {
  private lateinit var wm: WindowManager
  private lateinit var bar: LinearLayout
  private lateinit var hl: HighlightView
  private lateinit var play: ImageView
  private lateinit var playBg: GradientDrawable
  private lateinit var speedTxt: TextView
  private lateinit var extrasBox: LinearLayout
  private lateinit var barLp: WindowManager.LayoutParams
  private var picker: View? = null
  private val main = Handler(Looper.getMainLooper())
  private val seen = HashSet<String>()
  private val splitter = Regex("(?<=[.!?।])\\s+|\\n+")
  private var current: Reader.Part? = null
  private var follows = 0
  private var cacheGen = 0
  private var readPkg: String? = null
  private val refreshHl = Runnable { draw() }
  private val dim = Runnable { if (::bar.isInitialized) bar.animate().alpha(0.55f).setDuration(300).start() }

  private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()

  private fun params(w: Int, h: Int, flags: Int = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) =
    WindowManager.LayoutParams(w, h, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, flags, PixelFormat.TRANSLUCENT)

  // ------------------------------------------------------------------ floating bar

  private fun circle(fill: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(fill) }

  private fun grad(a: Long, b: Long) =
    GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(a.toInt(), b.toInt())).apply { shape = GradientDrawable.OVAL }

  private fun icon(res: Int, size: Int, bg: GradientDrawable, act: () -> Unit) = ImageView(this).apply {
    setImageResource(res)
    setColorFilter(-1)
    background = bg
    scaleType = ImageView.ScaleType.CENTER_INSIDE
    setPadding(dp(size / 4), dp(size / 4), dp(size / 4), dp(size / 4))
    layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
    setOnClickListener { wake(); act() }
  }

  private fun label(t: String, size: Int, bg: GradientDrawable, act: () -> Unit) = TextView(this).apply {
    text = t
    textSize = 18f
    setTextColor(-1)
    gravity = Gravity.CENTER
    background = bg
    layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
    setOnClickListener { wake(); act() }
  }

  private fun row(vararg v: View) = LinearLayout(this).apply {
    gravity = Gravity.CENTER
    v.forEach { addView(it) }
  }

  private fun wake() {
    main.removeCallbacks(dim)
    bar.animate().cancel()
    bar.alpha = 1f
    main.postDelayed(dim, 4000)
  }

  private fun toggle() {
    if (extrasBox.visibility == View.VISIBLE) {
      extrasBox.animate().alpha(0f).setDuration(150).withEndAction { extrasBox.visibility = View.GONE }.start()
    } else {
      extrasBox.alpha = 0f
      extrasBox.visibility = View.VISIBLE
      extrasBox.animate().alpha(1f).setDuration(150).start()
    }
  }

  private fun snap() {
    val sw = resources.displayMetrics.widthPixels
    val sh = resources.displayMetrics.heightPixels
    val target = if (barLp.x + bar.width / 2 < sw / 2) dp(6) else sw - bar.width - dp(6)
    barLp.y = barLp.y.coerceAtLeast(0).coerceAtMost((sh - bar.height).coerceAtLeast(0))
    ValueAnimator.ofInt(barLp.x, target).apply {
      duration = 180
      addUpdateListener {
        barLp.x = it.animatedValue as Int
        try { wm.updateViewLayout(bar, barLp) } catch (e: Exception) {}
      }
      start()
    }
  }

  private fun updateButtons() {
    play.setImageResource(if (Reader.playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play)
    playBg.setStroke(if (Reader.playing) dp(3) else 0, 0xFF00E5FF.toInt())
    speedTxt.text = "${Math.round(Reader.rate * 100) / 100f}×"
  }

  private fun buildBar() {
    bar = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      gravity = Gravity.CENTER_HORIZONTAL
      setPadding(dp(6), dp(2), dp(6), dp(8))
      background = GradientDrawable().apply {
        cornerRadius = dp(30).toFloat()
        setColor(0xF2101018.toInt())
        setStroke(dp(1), 0x55FFFFFF)
      }
    }
    barLp = params(-2, -2).apply { gravity = Gravity.TOP or Gravity.START; x = dp(8); y = dp(220) }

    // drag handle: drag to move, tap to fold / unfold
    val grip = FrameLayout(this).apply { setPadding(dp(16), dp(10), dp(16), dp(8)) }
    grip.addView(
      View(this).apply {
        background = GradientDrawable().apply { cornerRadius = dp(2).toFloat(); setColor(0x88FFFFFF.toInt()) }
      },
      FrameLayout.LayoutParams(dp(28), dp(4), Gravity.CENTER)
    )
    var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false
    grip.setOnTouchListener { _, e ->
      when (e.action) {
        MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = barLp.x; oy = barLp.y; moved = false; wake() }
        MotionEvent.ACTION_MOVE -> {
          if (abs(e.rawX - sx) > 10 || abs(e.rawY - sy) > 10) moved = true
          if (moved) {
            barLp.x = ox + (e.rawX - sx).toInt()
            barLp.y = oy + (e.rawY - sy).toInt()
            wm.updateViewLayout(bar, barLp)
          }
        }
        MotionEvent.ACTION_UP -> { if (moved) snap() else toggle() }
      }
      true
    }

    playBg = grad(0xFF8E2DE2, 0xFF4A00E0)
    play = icon(android.R.drawable.ic_media_play, 52, playBg) {
      when {
        Reader.playing -> Reader.pause()
        Reader.paused -> Reader.resume()
        else -> pick()
      }
    }
    speedTxt = TextView(this).apply {
      textSize = 11f
      setTextColor(0xCCFFFFFF.toInt())
      gravity = Gravity.CENTER
      setPadding(0, dp(4), 0, dp(2))
    }
    val prev = icon(android.R.drawable.ic_media_previous, 38, circle(0x22FFFFFF)) { Reader.skip(-1) }
    val next = icon(android.R.drawable.ic_media_next, 38, circle(0x22FFFFFF)) { Reader.skip(1) }
    val minus = label("−", 38, circle(0x22FFFFFF)) { Reader.speed(-0.25f); updateButtons() }
    val plus = label("+", 38, circle(0x22FFFFFF)) { Reader.speed(0.25f); updateButtons() }
    val sel = label("◎", 38, grad(0xFF00C6FF, 0xFF0072FF)) { Reader.stop(); pick() }
    val stop = label("■", 38, circle(0x55FF5252)) { unpick(); Reader.stop() }

    extrasBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
    extrasBox.addView(row(prev, next))
    extrasBox.addView(speedTxt)
    extrasBox.addView(row(minus, plus))
    extrasBox.addView(row(sel, stop))

    bar.addView(grip)
    bar.addView(play)
    bar.addView(extrasBox)
    wm.addView(bar, barLp)
    updateButtons()
    wake()
  }

  override fun onServiceConnected() {
    Reader.init(this)
    wm = getSystemService(WindowManager::class.java)
    hl = HighlightView(this)
    val hp = params(
      -1, -1,
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
    )
    if (Build.VERSION.SDK_INT >= 28) {
      hp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }
    wm.addView(hl, hp)
    buildBar()
    Reader.onState = { updateButtons() }
  }

  // ------------------------------------------------------------------ picking where to start

  private fun unpick() {
    picker?.let { try { wm.removeView(it) } catch (e: Exception) {} }
    picker = null
  }

  private fun pick() {
    if (picker != null) return
    val v = View(this).apply { setBackgroundColor(0x22007AFF) }
    v.setOnTouchListener { _, e ->
      if (e.action == MotionEvent.ACTION_UP) {
        val x = e.rawX.toInt()
        val y = e.rawY.toInt()
        unpick()
        main.postDelayed({ readFrom(x, y) }, 250)
      }
      true
    }
    picker = v
    wm.addView(v, params(-1, -1))
    wm.removeView(bar)
    wm.addView(bar, barLp)
    Toast.makeText(this, "Tap where reading should start", Toast.LENGTH_SHORT).show()
  }

  // ------------------------------------------------------------------ reading the screen

  private fun collect(n: AccessibilityNodeInfo?, out: MutableList<NT>) {
    if (n == null || !n.isVisibleToUser || n.isPassword) return
    val raw = (n.text ?: n.contentDescription)?.toString() ?: ""
    if (raw.isNotBlank()) {
      out.add(NT(raw, Rect().also { n.getBoundsInScreen(it) }, n).also { it.gen = cacheGen })
    }
    for (i in 0 until n.childCount) collect(n.getChild(i), out)
  }

  private fun sentences(text: String): List<IntRange> {
    val out = mutableListOf<IntRange>()
    var pos = 0
    for (m in splitter.findAll(text)) {
      if (m.range.first > pos) out.add(pos until m.range.first)
      pos = m.range.last + 1
    }
    if (pos < text.length) out.add(pos until text.length)
    return out
  }

  private fun piecesOf(items: List<NT>, from: Int = 0, off: Int = 0): List<Reader.Piece> {
    val out = mutableListOf<Reader.Piece>()
    for (k in from until items.size) {
      val nt = items[k]
      for (r in sentences(nt.text)) {
        if (k == from && r.last < off) continue
        out.add(Reader.Piece(nt.text.substring(r.first, r.last + 1), PieceRef(nt, r.first, r.last + 1)))
      }
    }
    return out
  }

  // Refresh a node's cached position after the page moved.
  private fun fresh(nt: NT) {
    if (nt.gen == cacheGen) return
    nt.gen = cacheGen
    nt.chunks.clear()
    try {
      if (nt.node.refresh()) nt.node.getBoundsInScreen(nt.bounds) else nt.dead = true
    } catch (e: Exception) {
      nt.dead = true
    }
  }

  // Per-character screen rectangles (only some apps provide them).
  private fun fetchChars(nt: NT, start: Int): Array<RectF?>? {
    if (!nt.hasText) return null
    return try {
      val n = nt.node
      val key = AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY
      if (!n.availableExtraData.contains(key)) return null
      val args = Bundle()
      args.putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, start)
      args.putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, minOf(CH, nt.text.length - start))
      if (!n.refreshWithExtraData(key, args)) return null
      val raw = n.extras.getParcelableArray(key) ?: return null
      Array(raw.size) { raw[it] as? RectF }
    } catch (e: Exception) {
      null
    }
  }

  private fun chunk(nt: NT, c: Int): Array<RectF?>? {
    fresh(nt)
    if (nt.chunks.containsKey(c)) return nt.chunks[c]
    val arr = fetchChars(nt, c * CH)
    nt.chunks[c] = arr
    return arr
  }

  private fun charRect(nt: NT, i: Int): RectF? {
    if (i < 0 || i >= nt.text.length) return null
    val arr = chunk(nt, i / CH) ?: return null
    return arr.getOrNull(i % CH)
  }

  private fun supportsChars(nt: NT) = nt.hasText && chunk(nt, 0) != null

  private fun lastVisible(nt: NT): Int {
    var last = -1
    val n = minOf((nt.text.length + CH - 1) / CH, 6)
    for (c in 0 until n) {
      val arr = chunk(nt, c) ?: continue
      for (k in arr.indices) if (arr[k] != null) last = c * CH + k
    }
    return last
  }

  // Which character of this node is under the finger?
  private fun offsetAt(nt: NT, x: Int, y: Int): Int {
    val len = nt.text.length
    if (len <= 1) return 0
    val fx = x.toFloat()
    val fy = y.toFloat()
    var best = -1
    var bestD = Float.MAX_VALUE
    if (supportsChars(nt)) {
      val n = minOf((len + CH - 1) / CH, 6)
      for (c in 0 until n) {
        val arr = chunk(nt, c) ?: continue
        for (k in arr.indices) {
          val r = arr[k] ?: continue
          if (r.width() <= 0f || r.height() <= 0f) continue
          val dx = if (fx < r.left) r.left - fx else if (fx > r.right) fx - r.right else 0f
          val dy = if (fy < r.top) r.top - fy else if (fy > r.bottom) fy - r.bottom else 0f
          val d = dy * 1000f + dx
          if (d < bestD) { bestD = d; best = c * CH + k }
        }
      }
    }
    if (best >= 0) return best
    // App gives no character positions: estimate from how far down the block the tap is.
    val h = nt.bounds.height().coerceAtLeast(1)
    return ((y - nt.bounds.top).toFloat() / h * len).toInt().coerceIn(0, len - 1)
  }

  private fun lineRects(nt: NT, a: Int, b: Int, sh: Int): List<RectF> {
    val lines = mutableListOf<RectF>()
    var cur: RectF? = null
    for (i in a until minOf(b, nt.text.length)) {
      val r = charRect(nt, i) ?: continue
      if (r.width() <= 0f || r.height() <= 0f) continue
      if (r.bottom <= 0f || r.top >= sh) continue
      val c = cur
      if (c == null) {
        cur = RectF(r)
      } else if (r.centerY() > c.bottom || r.centerY() < c.top) {
        lines.add(c)
        cur = RectF(r)
      } else {
        c.union(r)
      }
    }
    cur?.let { lines.add(it) }
    lines.forEach { it.inset(-dp(3).toFloat(), -dp(1).toFloat()) }
    return lines
  }

  private fun estRect(nt: NT, a: Int, b: Int): RectF {
    val bd = nt.bounds
    val len = nt.text.length.coerceAtLeast(1)
    if (bd.height() <= dp(260) || len < 200) return RectF(bd)
    val h = bd.height().toFloat()
    val top = bd.top + h * a / len
    val bottom = (bd.top + h * b / len).coerceAtLeast(top + dp(28))
    return RectF(bd.left.toFloat(), top, bd.right.toFloat(), bottom)
  }

  private fun rectsFor(ref: PieceRef): Hit {
    val nt = ref.nt
    fresh(nt)
    if (nt.dead) return Hit(emptyList(), false)
    val sh = resources.displayMetrics.heightPixels
    if (supportsChars(nt)) {
      val lines = lineRects(nt, ref.a, ref.b, sh)
      if (lines.isNotEmpty()) return Hit(lines, false)
      val r0 = charRect(nt, ref.a)
      val below = if (r0 != null) r0.top >= sh else lastVisible(nt).let { it >= 0 && it < ref.a }
      return Hit(emptyList(), below)
    }
    val r = estRect(nt, ref.a, ref.b)
    return when {
      r.top >= sh -> Hit(emptyList(), true)
      r.bottom <= 0 -> Hit(emptyList(), false)
      else -> Hit(listOf(r), false)
    }
  }

  // ------------------------------------------------------------------ highlight

  private fun onSeg(p: Reader.Part?) {
    current = p
    follows = 0
    draw()
  }

  private fun draw() {
    if (!::hl.isInitialized) return
    val part = current
    if (part == null) { hl.rects = emptyList(); hl.invalidate(); return }
    val active = rootInActiveWindow?.packageName?.toString()
    if (readPkg != null && active != null && active != readPkg) {
      hl.rects = emptyList(); hl.invalidate(); return
    }
    var below = false
    val all = mutableListOf<RectF>()
    for (t in part.tags) {
      val ref = t as? PieceRef ?: continue
      val h = rectsFor(ref)
      all.addAll(h.rects)
      if (h.below) below = true
    }
    hl.rects = all
    hl.invalidate()
    // The sentence being read is further down the page: scroll so it comes into view.
    if (all.isEmpty() && below && follows < 3 && scrollForward()) follows++
  }

  // ------------------------------------------------------------------ start reading / auto-scroll

  private fun readFrom(x: Int, y: Int) {
    val root = rootInActiveWindow
    readPkg = root?.packageName?.toString()
    val items = mutableListOf<NT>()
    collect(root, items)

    // The tapped block is the SMALLEST one under the finger (not a big container around it).
    var start = -1
    var bestArea = Long.MAX_VALUE
    items.forEachIndexed { i, nt ->
      if (nt.bounds.contains(x, y)) {
        val area = nt.bounds.width().toLong() * nt.bounds.height()
        if (area < bestArea) { bestArea = area; start = i }
      }
    }
    var off = 0
    if (start >= 0) off = offsetAt(items[start], x, y)
    else start = items.indexOfFirst { it.bounds.top >= y }
    if (start < 0) {
      Toast.makeText(this, "No readable text there", Toast.LENGTH_SHORT).show()
      return
    }

    val parts = Reader.buildParts(piecesOf(items, start, off))
    if (parts.isEmpty()) {
      Toast.makeText(this, "No readable text there", Toast.LENGTH_SHORT).show()
      return
    }
    seen.clear()
    seen.addAll(items.map { it.text })
    Reader.stop()
    Reader.onEnd = { scrollOn() }
    Reader.onSegment = { onSeg(it) }
    Reader.loadParts(parts)
    Toast.makeText(this, "Reading: " + parts[0].text.take(40), Toast.LENGTH_SHORT).show()
  }

  private fun scrollable(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
    if (n == null) return null
    if (n.isScrollable && n.isVisibleToUser) return n
    for (i in 0 until n.childCount) scrollable(n.getChild(i))?.let { return it }
    return null
  }

  private fun scrollForward(): Boolean {
    val s = scrollable(rootInActiveWindow) ?: return false
    return s.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
  }

  private fun scrollOn() {
    if (!scrollForward()) return
    main.postDelayed({
      val items = mutableListOf<NT>()
      collect(rootInActiveWindow, items)
      val fresh = items.filter { seen.add(it.text) }
      if (fresh.isEmpty() || Reader.onEnd == null) return@postDelayed
      val parts = Reader.buildParts(piecesOf(fresh))
      if (parts.isEmpty()) return@postDelayed
      Reader.loadParts(parts)
    }, 700)
  }

  override fun onAccessibilityEvent(e: AccessibilityEvent?) {
    val t = e?.eventType ?: return
    if (t == AccessibilityEvent.TYPE_VIEW_SCROLLED || t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
      cacheGen++
      if (current != null) {
        main.removeCallbacks(refreshHl)
        main.postDelayed(refreshHl, 200)
      }
    }
  }

  override fun onInterrupt() { Reader.pause() }

  override fun onDestroy() {
    main.removeCallbacksAndMessages(null)
    Reader.onEnd = null
    Reader.onState = null
    Reader.onSegment = null
    Reader.stop()
    unpick()
    try { wm.removeView(bar) } catch (e: Exception) {}
    try { wm.removeView(hl) } catch (e: Exception) {}
    super.onDestroy()
  }
}
