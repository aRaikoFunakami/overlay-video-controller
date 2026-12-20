package dev.overlaycontroller

import android.accessibilityservice.AccessibilityService
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.AnyThread
import androidx.annotation.MainThread

/**
 * "同期中" card in the middle of the screen while a synchronized start is being set up (devlog 22): two dots, one per
 * device, pulsing in turn. It goes when play() is called, on any touch (on it, or anywhere else: the touch still reaches
 * the app below), or after 30 s. Same look as the chooser; system fonts only. Call from any thread.
 */
object SyncBadge {
    private val main = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var view: View? = null
    private var title: TextView? = null
    private val dots = mutableListOf<View>()
    private val pulses = mutableListOf<ObjectAnimator>()
    private val timeout = Runnable { hide() }

    /** [sub]: who we are syncing with. A service with accessibility uses its own overlay type; others need "display over other apps". */
    @AnyThread
    fun show(c: Context, sub: String) = main.post {
        remove(now = true)
        val a11y = c is AccessibilityService
        if (!a11y && !Settings.canDrawOverlays(c)) return@post Events.log("同期中の表示: 重ね表示の許可がない")
        val d = c.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        dots.clear()
        val pair = FrameLayout(c).apply {
            listOf(ACCENT_FROM to 0, ACCENT_TO to dp(30)).forEach { (color, x) ->
                addView(View(c).apply {
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color); setStroke(dp(3), 0xFF151519.toInt()) }
                    dots += this
                }, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER_VERTICAL).apply { leftMargin = x })
            }
        }
        fun label(s: String, sp: Float, color: Int, weight: Int, top: Int) = TextView(c).apply {
            text = s; textSize = sp; setTextColor(color); includeFontPadding = false; gravity = Gravity.CENTER
            typeface = Typeface.create(Typeface.SANS_SERIF, weight, false); setPadding(0, dp(top), 0, 0)
        }
        val t = label("同期中", 34f, Color.WHITE, 700, 22)
        // A card in the middle of the screen (devlog 23: the user wanted it bigger and centered)
        val v = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(44), dp(36), dp(44), dp(26))
            background = GradientDrawable().apply { cornerRadius = dp(32).toFloat(); setColor(0xEB151519.toInt()); setStroke(dp(1), 0x26FFFFFF) }
            elevation = dp(24).toFloat()
            addView(pair, LinearLayout.LayoutParams(dp(78), dp(48)))
            addView(t)
            addView(label(sub, 16f, 0xFFD0D0D8.toInt(), 500, 12))
            addView(label("タップで閉じる", 12f, MUTED, 400, 22))
            // Any touch: on the card, or ACTION_OUTSIDE for a touch elsewhere, which still goes to the app below
            setOnTouchListener { _, _ -> hide(); false }
            alpha = 0f; scaleX = 0.9f; scaleY = 0.9f
            animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(260).start()
        }
        pulses.forEach { it.cancel() }; pulses.clear()
        dots.forEachIndexed { i, dot ->
            listOf(View.ALPHA to 0.35f, View.SCALE_X to 0.8f, View.SCALE_Y to 0.8f).forEach { (prop, to) ->
                pulses += ObjectAnimator.ofFloat(dot, prop, 1f, to).apply {
                    duration = 700; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE; startDelay = i * 700L
                    start()
                }
            }
        }
        val w = c.getSystemService(WindowManager::class.java)
        w.addView(v, WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            if (a11y) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.CENTER
            width = minOf(dp(440), c.resources.displayMetrics.widthPixels - dp(48)) // fixed: WRAP_CONTENT cut the subtitle short
        })
        wm = w; view = v; title = t
        main.postDelayed(timeout, 30_000)
    }

    /** The start time is set: both dots light up together. */
    @AnyThread
    fun soon() = main.post {
        title?.text = "まもなく再生"
        pulses.forEach { it.cancel() }; pulses.clear()
        dots.forEach { it.alpha = 1f; it.scaleX = 1f; it.scaleY = 1f }
    }

    /**
     * The session is over (devlog 29): the same card, still dots, "同期を終了しました" and [why], gone after 4 s.
     * Each device plays on by itself: one leaving does not stop the other, as with casting or watch-together apps.
     */
    @AnyThread
    fun ended(c: Context, why: String) = main.post {
        // A card already up belongs to the next sync (its SYNC can come before the old link closes): keep it.
        // ponytail: also keeps a "再生位置を合わせています" card whose restart the link drop cut short; it goes in 30 s
        if (view != null) return@post Events.log("同期の終了表示: ほかのカードが出ているので出さない")
        Events.log("同期の終了表示: $why")
        show(c, why)
        main.post {
            title?.text = "同期を終了しました"
            pulses.forEach { it.cancel() }; pulses.clear()
            dots.forEach { it.alpha = 0.35f; it.scaleX = 1f; it.scaleY = 1f }
            main.removeCallbacks(timeout); main.postDelayed(timeout, 4000)
        }
    }

    @AnyThread
    fun hide(now: Boolean = false) {
        main.post { remove(now) }
    }

    @MainThread
    private fun remove(now: Boolean) {
        main.removeCallbacks(timeout)
        pulses.forEach { it.cancel() }; pulses.clear()
        val v = view ?: return
        val w = wm
        view = null; title = null; wm = null
        if (now) w?.removeView(v)
        else v.animate().alpha(0f).scaleX(0.94f).scaleY(0.94f).setDuration(200).withEndAction { runCatching { w?.removeView(v) } }.start()
    }
}
