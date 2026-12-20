package dev.overlaycontroller

import android.animation.ObjectAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView
import androidx.annotation.RequiresApi

internal const val ACCENT_FROM = 0xFF7C4DFF.toInt()
internal const val ACCENT_TO = 0xFF00B8D4.toInt()
private const val OK = 0xFF5EEAD4.toInt()
private const val ERROR = 0xFFFF8A80.toInt()
internal const val MUTED = 0xFF9A9AA5.toInt()

/**
 * The full-screen overlay shown over a target app: a dark glass card over a blurred shot of the screen as it was when
 * the card was touched, so the app's own screen stays in view while the URL fetch opens menus behind it (devlog 14).
 * One screen: play here or on one of the devices found. System fonts only (Noto Sans CJK / Roboto), set by weight.
 * Only builds views: what the buttons do is up to HookService.
 */
@RequiresApi(33)
class Overlay(private val c: Context, shot: Bitmap?, card: Card, onOutside: () -> Unit) {
    private val bold = Typeface.create(Typeface.SANS_SERIF, 700, false)
    private val medium = Typeface.create(Typeface.SANS_SERIF, 500, false)
    private val body = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
    private val head = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        addView(text(when (card.app) { TVER -> "TVer"; DISNEY -> "Disney+"; else -> "YouTube" }, 12f, MUTED, medium).apply { letterSpacing = 0.12f })
        addView(text(card.title, 21f, Color.WHITE, bold).apply {
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(6), 0, dp(20))
        })
    }
    private val status = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(16), 0, 0) }
    private val panel = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(28), dp(26), dp(28), dp(16))
        background = GradientDrawable().apply {
            cornerRadius = dp(28).toFloat(); setColor(0xF2151519.toInt()); setStroke(dp(1), 0x1FFFFFFF)
        }
        elevation = dp(24).toFloat()
        isClickable = true // taps on the card are not "outside"
        addView(head); addView(body)
    }

    val root: View = FrameLayout(c).apply {
        addView(ImageView(c).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            shot?.let { setImageBitmap(it) }
            setRenderEffect(RenderEffect.createBlurEffect(dp(20).toFloat(), dp(20).toFloat(), Shader.TileMode.CLAMP))
        }, match())
        addView(View(c).apply { setBackgroundColor(if (shot != null) 0x8C000000.toInt() else 0xF0101014.toInt()) }, match())
        setOnClickListener { onOutside() }
        addView(panel, FrameLayout.LayoutParams(minOf(dp(520), c.resources.displayMetrics.widthPixels - dp(48)), -2, Gravity.CENTER))
        alpha = 0f
        panel.scaleX = 0.94f; panel.scaleY = 0.94f
        animate().alpha(1f).setDuration(160).start()
        panel.animate().scaleX(1f).scaleY(1f).setDuration(220).start()
    }

    /**
     * The whole choice on one screen (devlog 15): play here, or one of the devices below, filled in by [addDevice]
     * as receivers are found.
     */
    /** On: the chosen device and this one start the video together (devlog 19). Shown for YouTube only. */
    val sync = Switch(c).apply {
        text = "この端末でも同時に再生"; textSize = 15f; setTextColor(Color.WHITE); typeface = medium
        thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(ACCENT_TO, 0xFFBDBDC6.toInt()))
        trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(0x8000B8D4.toInt(), 0x40FFFFFF))
        setPadding(dp(4), dp(14), 0, 0)
    }

    /** [syncable]: offer [sync]; [syncReady]: notification access is on, else the switch is off with a hint. */
    fun showChoices(here: () -> Unit, cancel: () -> Unit, syncable: Boolean, syncReady: Boolean) = swap {
        addView(row(R.drawable.ic_play, "この端末で再生", null, primary = true) { here() })
        addView(text("別の端末で再生", 13f, MUTED, medium).apply { letterSpacing = 0.06f; setPadding(dp(4), dp(22), 0, 0) })
        if (syncable) {
            addView(sync.apply { isEnabled = syncReady; isChecked = syncReady }) // on by default (devlog 47)
            addView(text(if (syncReady) "2台で同じ場面から再生を始めます（少しずれることがあります）" else "使うには「通知へのアクセス」を許可してください",
                12f, MUTED, null).apply { setPadding(dp(4), dp(4), 0, 0) })
        }
        addView(LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(14), 0, dp(4)); tag = "searching"
            addView(spinner(MUTED)); addView(text("同じネットワークの端末を探しています", 14f, MUTED, null).apply { setPadding(dp(10), 0, 0, 0) })
        })
        addView(status)
        addView(cancelButton(cancel))
    }

    fun addDevice(name: String, host: String, onClick: (View) -> Unit) {
        body.findViewWithTag<View>("searching")?.let { body.removeView(it) }
        body.addView(row(R.drawable.ic_tv, name, host, primary = false, onClick = onClick), body.indexOfChild(status), gap())
    }

    /** One line under the list: what the overlay is waiting for or what went wrong. */
    fun setStatus(msg: String, busy: Boolean = false, ok: Boolean = false, error: Boolean = false) {
        status.removeAllViews()
        val color = if (ok) OK else if (error) ERROR else MUTED
        if (busy) status.addView(spinner(color))
        if (ok) status.addView(icon(R.drawable.ic_check, color, 18))
        status.addView(text(msg, 14f, color, medium).apply { setPadding(if (busy || ok) dp(10) else 0, 0, 0, 0) })
    }

    /** Marks the chosen device's row as busy. */
    fun sending(row: View) {
        (row as ViewGroup).addView(spinner(Color.WHITE))
        for (i in 0 until body.childCount) body.getChildAt(i).takeIf { it.tag != "cancel" }?.isEnabled = false // cancel stays usable (devlog 20)
    }

    fun showDone(name: String, together: Boolean = false) = swap {
        gravity = Gravity.CENTER_HORIZONTAL
        head.visibility = View.GONE
        addView(FrameLayout(c).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(ACCENT_FROM, ACCENT_TO)).apply { shape = GradientDrawable.OVAL }
            addView(icon(R.drawable.ic_check, Color.WHITE, 36), FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER))
        }, LinearLayout.LayoutParams(dp(72), dp(72)).apply { topMargin = dp(12) })
        addView(text(if (together) "$name とこの端末で同時に再生します" else "$name で再生します", 18f, Color.WHITE, bold).apply { gravity = Gravity.CENTER; setPadding(0, dp(18), 0, dp(20)) })
    }

    private fun swap(fill: LinearLayout.() -> Unit) {
        body.removeAllViews()
        body.fill()
        ObjectAnimator.ofFloat(body, View.ALPHA, 0f, 1f).setDuration(180).start()
    }

    private fun row(iconRes: Int, title: String, sub: String?, primary: Boolean, onClick: (View) -> Unit) = LinearLayout(c).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(68)
        setPadding(dp(14), dp(12), dp(18), dp(12))
        val bg = if (primary) GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(ACCENT_FROM, ACCENT_TO))
        else GradientDrawable().apply { setColor(0x14FFFFFF); setStroke(dp(1), 0x1FFFFFFF) }
        background = ripple(bg.apply { cornerRadius = dp(18).toFloat() })
        addView(FrameLayout(c).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (primary) 0x33FFFFFF else 0x1FFFFFFF) }
            addView(icon(iconRes, Color.WHITE, 22), FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        }, LinearLayout.LayoutParams(dp(40), dp(40)))
        addView(LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
            addView(text(title, 17f, Color.WHITE, bold))
            sub?.let { addView(text(it, 13f, if (primary) 0xCCFFFFFF.toInt() else MUTED, null)) }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        setOnClickListener { onClick(it) }
    }

    private fun cancelButton(cancel: () -> Unit) = text("キャンセル", 15f, MUTED, medium).apply {
        gravity = Gravity.CENTER
        setPadding(0, dp(14), 0, dp(10))
        background = ripple(GradientDrawable().apply { cornerRadius = dp(14).toFloat() })
        setOnClickListener { cancel() }
        tag = "cancel"
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
    }

    private fun text(s: String, sp: Float, color: Int, face: Typeface?) = TextView(c).apply {
        text = s; textSize = sp; setTextColor(color); face?.let { typeface = it }; includeFontPadding = false
        setLineSpacing(0f, 1.15f)
    }

    private fun icon(res: Int, color: Int, sizeDp: Int) = ImageView(c).apply {
        setImageResource(res); imageTintList = ColorStateList.valueOf(color)
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    private fun spinner(color: Int) = ProgressBar(c).apply {
        isIndeterminate = true; indeterminateTintList = ColorStateList.valueOf(color)
        layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
    }

    private fun ripple(d: Drawable) = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), d, null)
    private fun gap() = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
    private fun match() = FrameLayout.LayoutParams(-1, -1)
    private fun dp(v: Int) = (v * c.resources.displayMetrics.density).toInt()
}
