package dev.overlaycontroller

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.AnyThread
import androidx.annotation.MainThread
import kotlin.math.abs

/**
 * Small see-through bar over YouTube while it has a video (devlog 28): back, -60 / -10 s, play / pause, +10 / +60 s,
 * a seek bar with the times, and a fold button. While synchronized, a row above names the other device and has a
 * button to end the session (devlog 31). Drag it anywhere by the grip at its left end, or any other part that is not
 * a button; tap the grip to fold the bar down to the grip alone and back. It drives YouTube's media session, so
 * during a synchronized session the other device follows what is done here like any other pause or seek (devlog 26).
 * No speed button: YouTube ignores setPlaybackSpeed (devlog 27). Back needs the accessibility service, so the
 * Galaxy (Android 9, no HookService) shows no back button. Fed by [MediaAccess].
 * Hidden when HookService / PressService sees another app in front (devlog 44). ponytail: with neither on, the bar
 * stays while a session is paused, even over the home screen: knowing what is in front needs accessibility.
 */
object ControlPanel {
    private val main = Handler(Looper.getMainLooper())
    private var yt: MediaController? = null // held here: a MediaController keeps its callbacks only weakly
    private var ctx: Context? = null
    private var view: LinearLayout? = null
    private var lp: WindowManager.LayoutParams? = null // kept across hide / show so the bar stays where it was dragged
    private var full = 0 // the bar's width unfolded
    private lateinit var play: ImageView
    private lateinit var seek: SeekBar
    private lateinit var time: TextView
    private lateinit var back: View
    private lateinit var syncButton: View
    private var pick: (Boolean) -> Unit = {} // opens / closes the device list under the bar (devlog 46)
    private lateinit var grip: View
    private lateinit var controls: List<View> // all but the grip: hidden when folded
    private lateinit var syncRow: View
    private lateinit var syncText: TextView
    private var dragging = false
    private var folded = false
    private var peer: String? = null // the device we are synchronized with, or null
    /** The running accessibility service, which can press back; set by HookService. */
    @Volatile var backer: AccessibilityService? = null
    @Volatile var front: String? = null // the app in front, as HookService / PressService sees it; null: unknown
        private set

    /**
     * From HookService / PressService: the app in front, or null when that is not known. The bar shows only over the app whose
     * session it drives: over Disney+ it showed a paused YouTube video before (devlog 41).
     */
    @MainThread
    fun setFront(pkg: String?) { if (pkg != front) { front = pkg; Events.log("前面のアプリ: $pkg"); ctx?.let { follow(it, player(it)) } } }

    private var peerOwner: Any? = null // the session that set [peer]: only it clears it

    /**
     * A synchronized session ([owner], any object unique to it) with [name] started, or (null) ended. An ending session
     * clears the row only if it is still the one shown: this device can lead one session and receive another.
     */
    @AnyThread
    fun syncWith(name: String?, owner: Any) = main.post {
        if (name == null && owner !== peerOwner) return@post
        peer = name?.displayName(); peerOwner = owner.takeIf { name != null }
        if (view != null) refresh()
    }

    private val tick = object : Runnable {
        override fun run() { refresh(); if (view != null) main.postDelayed(this, 500) }
    }
    private val cb = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = refresh()
        override fun onMetadataChanged(metadata: MediaMetadata?) = refresh()
        override fun onSessionDestroyed() { follow(ctx ?: return, null) }
    }

    /** YouTube's session now, or null when it has none. */
    @MainThread
    fun follow(c: Context, controller: MediaController?) {
        ctx = c
        if (controller?.sessionToken == yt?.sessionToken) return refresh()
        yt?.unregisterCallback(cb)
        yt = controller?.also { it.registerCallback(cb, main) }
        refresh()
    }

    @MainThread
    private fun refresh() {
        val st = yt?.playbackState
        val showing = st != null && st.state in setOf(PlaybackState.STATE_PLAYING, PlaybackState.STATE_PAUSED, PlaybackState.STATE_BUFFERING)
        if (!showing || front.let { it != null && it != yt?.packageName }) return remove()
        val c = ctx ?: return
        if (view == null && !add(c)) return
        controls.forEach { it.visibility = if (folded) View.GONE else View.VISIBLE }
        back.visibility = if (!folded && backer != null) View.VISIBLE else View.GONE
        // Switching to synchronized playback needs HookService to fetch the link (devlog 46): not on the Galaxy
        syncButton.visibility = if (!folded && backer is HookService && peer == null) View.VISIBLE else View.GONE
        syncRow.visibility = if (!folded && peer != null) View.VISIBLE else View.GONE
        syncText.text = "${peer} と同期中"
        grip.invalidate() // its dots turn to the accent color while synchronized
        val playing = st!!.state != PlaybackState.STATE_PAUSED
        play.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        play.contentDescription = if (playing) "一時停止" else "再生"
        val dur = duration()
        val pos = st.positionNow().coerceIn(0, dur)
        if (!dragging) { seek.max = dur.toInt().coerceAtLeast(1); seek.progress = pos.toInt() }
        time.text = "${clock(if (dragging) seek.progress.toLong() else pos)} / ${clock(dur)}"
    }

    private fun duration() = (yt?.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0).coerceAtLeast(0)

    /** Seeks [ms] from where the video is now. */
    private fun jump(ms: Long) {
        val st = yt?.playbackState ?: return
        val dur = duration()
        yt?.transportControls?.seekTo((st.positionNow() + ms).coerceIn(0, if (dur > 0) dur else Long.MAX_VALUE))
    }

    @MainThread
    private fun fold(on: Boolean) {
        folded = on
        val v = view ?: return
        val p = lp ?: return
        p.width = if (on) WindowManager.LayoutParams.WRAP_CONTENT else full
        refresh()
        v.context.getSystemService(WindowManager::class.java).updateViewLayout(v, p)
        Events.log("操作パネル: ${if (on) "畳んだ" else "広げた"}")
    }

    private fun clock(ms: Long) = (ms / 1000).let { if (it >= 3600) "%d:%02d:%02d".format(it / 3600, it / 60 % 60, it % 60) else "%d:%02d".format(it / 60, it % 60) }

    @MainThread
    private fun add(c: Context): Boolean {
        val a11y = c is AccessibilityService
        if (!a11y && !Settings.canDrawOverlays(c)) { Events.log("操作パネル: 重ね表示の許可がない"); return false }
        val d = c.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        fun ripple(shape: GradientDrawable) = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), shape, null)
        fun params(size: Int) = LinearLayout.LayoutParams(dp(size), dp(size)).apply { marginEnd = dp(8) }
        fun button(res: Int, desc: String, size: Int, bg: GradientDrawable, onClick: () -> Unit) = ImageView(c).apply {
            setImageResource(res); contentDescription = desc
            scaleType = ImageView.ScaleType.CENTER_INSIDE; setPadding(dp(size / 4), dp(size / 4), dp(size / 4), dp(size / 4))
            background = ripple(bg.apply { shape = GradientDrawable.OVAL })
            setOnClickListener { onClick() }
            layoutParams = params(size)
        }
        fun label(s: String, sp: Float, color: Int, weight: Int) = TextView(c).apply {
            text = s; textSize = sp; setTextColor(color); includeFontPadding = false
            typeface = Typeface.create(Typeface.SANS_SERIF, weight, false)
        }
        // -60 / -10 / +10 / +60: written out, as Material has icons only for 5, 10 and 30 s
        fun skip(sec: Int) = label(if (sec < 0) "−${-sec}" else "+$sec", 12f, Color.WHITE, 700).apply {
            gravity = Gravity.CENTER; fontFeatureSettings = "tnum"
            contentDescription = "${abs(sec)}秒${if (sec < 0) "戻る" else "進む"}"
            background = ripple(GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x1FFFFFFF) })
            setOnClickListener { jump(sec * 1000L) }
            layoutParams = params(40)
        }
        val darkGlass = GradientDrawable().apply { setColor(0x1FFFFFFF) }
        back = button(R.drawable.ic_back, "前の画面に戻る", 44, darkGlass) {
            backer?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        }
        play = button(R.drawable.ic_play, "再生", 52, GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(ACCENT_FROM, ACCENT_TO))) {
            val tc = yt?.transportControls ?: return@button
            if (yt?.playbackState?.state == PlaybackState.STATE_PAUSED) tc.play() else tc.pause()
        }
        seek = SeekBar(c).apply {
            progressTintList = ColorStateList.valueOf(ACCENT_TO)
            progressBackgroundTintList = ColorStateList.valueOf(0x40FFFFFF)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { if (fromUser) refresh() }
                override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
                override fun onStopTrackingTouch(s: SeekBar) { dragging = false; yt?.transportControls?.seekTo(s.progress.toLong()) }
            })
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        time = label("", 13f, 0xFFD0D0D8.toInt(), 500).apply {
            fontFeatureSettings = "tnum" // digits keep their width
            setPadding(0, 0, dp(10), 0)
        }
        // Sync button (devlog 46): pick a device, and what plays here goes on as a synchronized playback with it
        val picker = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(4), dp(4), dp(4)); visibility = View.GONE }
        var stopFind = {}
        pick = { on ->
            stopFind(); stopFind = {}
            picker.removeAllViews()
            picker.visibility = if (on) View.VISIBLE else View.GONE
            if (on) {
                picker.addView(label("どの端末と同期しますか", 13f, 0xFFD0D0D8.toInt(), 500).apply { setPadding(0, dp(10), 0, dp(6)) })
                picker.addView(label("やめる", 13f, 0xFF5EEAD4.toInt(), 700).apply {
                    setPadding(dp(16), dp(10), dp(16), dp(10)); setOnClickListener { pick(false) }
                })
                val seen = mutableSetOf<String>()
                val add = { name: String, host: String ->
                    if (seen.add(host)) picker.addView(label(name.displayName(), 15f, Color.WHITE, 700).apply {
                        setPadding(dp(16), dp(12), dp(16), dp(12))
                        background = ripple(GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(0x14FFFFFF); setStroke(dp(1), 0x1FFFFFFF) })
                        setOnClickListener {
                            Events.log("操作パネル: 途中から同期 → $name")
                            pick(false)
                            if (Build.VERSION.SDK_INT >= 33) (backer as? HookService)?.syncFromHere(host, name)
                        }
                    }, picker.childCount - 1, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) }) // above やめる
                }
                stopFind = discoverReceivers(c, add)
                ShareActivity.manualHost(c).takeIf { it.isNotBlank() }?.let { add(it, it) }
            }
        }
        syncButton = button(R.drawable.ic_sync, "別の端末と同期する", 40, GradientDrawable().apply { setColor(0x1FFFFFFF) }) { pick(picker.visibility != View.VISIBLE) }
        val foldButton = button(R.drawable.ic_minimize, "バーを畳む", 36, GradientDrawable()) { fold(true) }
            .apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = 0 }
        // Grip at the left end (devlog 30): 2 x 3 dots, the usual sign for "drag here". Tap it to fold / unfold.
        grip = object : View(c) {
            private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas: Canvas) {
                dot.color = if (peer != null) ACCENT_TO else Color.WHITE
                val r = dp(2).toFloat(); val gap = dp(7).toFloat()
                for (i in 0..1) for (j in 0..2) canvas.drawCircle(width / 2f + (i - 0.5f) * gap, height / 2f + (j - 1) * gap, r, dot)
            }
        }.apply { contentDescription = "持ち手（動かす・タップで畳む）"; alpha = 0.55f; layoutParams = LinearLayout.LayoutParams(dp(28), dp(52)) }
        val gripGap = View(c).apply { layoutParams = LinearLayout.LayoutParams(dp(6), 1) }
        // The row above the controls while synchronized (devlog 31): the accent dot, who, and how to stop
        syncText = label("", 13f, Color.WHITE, 500)
        syncRow = LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(2), 0, dp(6))
            addView(View(c).apply {
                background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(ACCENT_FROM, ACCENT_TO)).apply { shape = GradientDrawable.OVAL }
            }, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })
            addView(syncText, LinearLayout.LayoutParams(0, -2, 1f))
            addView(label("同期を終える", 13f, 0xFF5EEAD4.toInt(), 700).apply {
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = ripple(GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(0x14FFFFFF); setStroke(dp(1), 0x1FFFFFFF) })
                setOnClickListener { Events.log("操作パネル: 同期を終えるを押した"); Watch.quit() }
            })
        }
        controls = listOf(gripGap, play, seek, time, foldButton) + listOf(-60, -10, 10, 60).map(::skip)
        val (m60, m10, p10, p60) = controls.takeLast(4)
        val row = LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL
            listOf(grip, gripGap, back, m60, m10, play, p10, p60, seek, time, syncButton, foldButton).forEach(::addView)
        }
        val wm = c.getSystemService(WindowManager::class.java)
        full = minOf(dp(820), c.resources.displayMetrics.widthPixels - dp(32))
        val p = lp ?: WindowManager.LayoutParams(
            full, WindowManager.LayoutParams.WRAP_CONTENT,
            if (a11y) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = dp(84) } // under YouTube's title row, clear of its buttons below
        p.width = if (folded) WindowManager.LayoutParams.WRAP_CONTENT else full
        val slop = ViewConfiguration.get(c).scaledTouchSlop
        val v = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(10), dp(12), dp(10))
            // Same dark glass as the chooser and the sync card, lighter so the video shows through
            background = GradientDrawable().apply { cornerRadius = dp(36).toFloat(); setColor(0xB3151519.toInt()); setStroke(dp(1), 0x26FFFFFF) }
            elevation = dp(12).toFloat()
            addView(syncRow); addView(row); addView(picker)
            // Drag by anything that is not a button or the seek bar (those take their own touches); a tap on the grip folds
            var sx = 0f; var sy = 0f; var x0 = 0; var y0 = 0; var moved = false; var onGrip = false
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = e.rawX; sy = e.rawY; x0 = p.x; y0 = p.y; moved = false
                        val at = IntArray(2).also { grip.getLocationOnScreen(it) }
                        onGrip = e.rawX - at[0] in -dp(8).toFloat()..grip.width + dp(8).toFloat() // the grip's column, with some slack
                        grip.animate().alpha(1f).setDuration(120).start()
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (abs(e.rawX - sx) > slop || abs(e.rawY - sy) > slop) moved = true
                        if (moved) { p.x = x0 + (e.rawX - sx).toInt(); p.y = y0 + (e.rawY - sy).toInt(); wm.updateViewLayout(this, p) }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        grip.animate().alpha(0.55f).setDuration(200).start()
                        if (e.actionMasked == MotionEvent.ACTION_UP && !moved && onGrip) fold(!folded)
                    }
                }
                true
            }
            alpha = 0f; animate().alpha(1f).setDuration(200).start()
        }
        view = v; lp = p
        refresh()
        wm.addView(v, p)
        main.postDelayed(tick, 500)
        Events.log("操作パネル: 表示")
        return true
    }

    @MainThread
    private fun remove() {
        val v = view ?: return
        view = null
        pick(false) // stop looking for devices
        main.removeCallbacks(tick)
        runCatching { v.context.getSystemService(WindowManager::class.java).removeView(v) }
        Events.log("操作パネル: 非表示")
    }
}
