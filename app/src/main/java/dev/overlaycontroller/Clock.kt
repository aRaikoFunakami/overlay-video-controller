package dev.overlaycontroller

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.provider.Settings
import android.view.Choreographer
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.abs

/**
 * Clock shared by the devices for synchronized playback (devlog 17): System.nanoTime of the device that started
 * the sync. Each device keeps the offset to add to its own System.nanoTime (monotonic, the same clock Choreographer
 * frame times use).
 */
object SyncClock {
    @Volatile var offsetNs = 0L
    fun now() = System.nanoTime() + offsetNs
}

data class ClockSample(val offsetNs: Long, val rttNs: Long)

/**
 * NTP-style sync with the receiver at [host]: [n] exchanges over one connection, each "?" answered with the peer's
 * System.nanoTime. The peer's clock is assumed read halfway through the round trip, so the error is at most rtt / 2;
 * the fastest exchange wins. Then tells the peer its offset to our clock. Blocking: call off the main thread.
 * [then] may send more lines (PREP / START) over the same connection: a new connect to the Galaxy sometimes takes
 * seconds (devlog 18). Returns all samples (sorted by rtt) for the devlog.
 */
fun syncPeerClock(host: String, n: Int = 100, show: Boolean = false, then: ((String) -> String) -> Unit = {}): List<ClockSample> = connectRetry(host).use { s ->
    s.tcpNoDelay = true
    s.soTimeout = 3000
    val out = s.getOutputStream()
    val inp = BufferedReader(InputStreamReader(s.getInputStream()))
    out.write(if (show) "CLOCK SHOW\n".toByteArray() else "CLOCK\n".toByteArray()) // SHOW: peer shows the shared time (measuring)
    val samples = (1..n).map {
        val t0 = System.nanoTime()
        out.write("?\n".toByteArray())
        val peer = inp.readLine().toLong()
        val t2 = System.nanoTime()
        Thread.sleep(10) // spread the samples over ~1 s: Wi-Fi delays come in bursts
        ClockSample(offsetNs = peer - (t0 + t2) / 2, rttNs = t2 - t0)
    }.sortedBy { it.rttNs }
    out.write("OFFSET ${-samples.first().offsetNs}\n".toByteArray()) // peer adds this to reach our clock
    inp.readLine()
    then { line -> out.write("$line\n".toByteArray()); inp.readLine() ?: "no answer" }
    samples
}

/** The first connect to the Galaxy sometimes times out and the next one works (devlog 17, 18). */
fun connectRetry(host: String, tries: Int = 3): Socket {
    repeat(tries - 1) { runCatching { return Socket().apply { connect(InetSocketAddress(host, PORT), 3000) } } }
    return Socket().apply { connect(InetSocketAddress(host, PORT), 3000) }
}

/** Receiver side of [syncPeerClock], after the "CLOCK" line, until the peer closes the connection. */
fun answerClock(c: Context, inp: BufferedReader, out: java.io.OutputStream) {
    var watching = false
    try {
        while (true) {
            val line = inp.readLine() ?: break
            val parts = line.split(' ')
            val arg = parts.getOrNull(1)?.toLongOrNull() ?: 0
            val reply = when (parts[0]) {
                "?" -> "${System.nanoTime()}"
                "OFFSET" -> { SyncClock.offsetNs = arg; Events.log("時計合わせ: 差 ${arg / 1e6} ms"); "OK" }
                "PREP" -> { // pause and seek to arg ms; "1": a restart during the session follows (devlog 26)
                    if (parts.getOrNull(2) == "1") SyncBadge.show(c, "再生位置を合わせています")
                    if (arg >= 0 && prepare(c, arg)) "OK" else "NG"
                }
                // The rest of the line: the leader's name, for the control panel (devlog 31). Shown as given, cleaned.
                // ponytail: no pairing, so any device on the LAN may name itself anything (devlog 18)
                "WATCH" -> {
                    Watch.start(c); watching = true; ControlPanel.syncWith(line.substringAfter(' ', "").displayName().ifBlank { "相手の端末" }, out); "OK"
                } // the session goes on after the start (devlog 26)
                "EV" -> Watch.take() ?: "-" // what our user did since the last ask
                // Automatic correction (devlog 53): state and position at shared time arg
                "POS" -> positionAt(c, arg)?.let { "${it.first} ${it.second}" } ?: "-"
                // play at shared time arg ns; only near now, so a bad or hostile line cannot park threads for hours.
                // ponytail: no auth on the LAN, like the link receiver (devlog 18); pairing if this leaves the prototype
                "START" -> if (abs(arg - SyncClock.now()) < 10_000_000_000L) { playAt(c, arg); "OK" } else "NG"
                else -> "?"
            }
            out.write("$reply\n".toByteArray())
        }
    } finally {
        Watch.stop() // the leader closed the session, or the link dropped
        // ponytail: the receiver is not told why the leader ended it
        if (watching) { ControlPanel.syncWith(null, out); SyncBadge.ended(c, "それぞれの端末で再生を続けます") }
    }
}

/**
 * Shared time in ms in the top left corner, redrawn every frame from the frame's vsync time. A screen recording then
 * shows on every frame both the video and when (on the shared clock) that frame was drawn, whatever the recording's
 * own delay (devlog 17). Needs "display over other apps".
 * ponytail: the text is drawn for this vsync but reaches the screen a frame or two later, like any app content;
 * assumed the same on both devices. The final check is a camera, not this.
 */
class ClockOverlay(private val c: Context) {
    private val wm = c.getSystemService(WindowManager::class.java)
    private var view: TextView? = null
    private val tick = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            val v = view ?: return
            v.text = "%07d".format((frameTimeNanos + SyncClock.offsetNs) / 1_000_000 % 10_000_000)
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    /** Call on the main thread. */
    fun show() {
        if (view != null) return
        if (!Settings.canDrawOverlays(c)) return Events.log("時刻表示: 重ね表示の許可がない")
        view = TextView(c).apply {
            typeface = Typeface.MONOSPACE; textSize = 28f; setTextColor(Color.WHITE); setBackgroundColor(Color.BLACK)
            setPadding(16, 8, 16, 8)
        }
        wm.addView(view, WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.OPAQUE,
        ).apply { gravity = Gravity.TOP or Gravity.START })
        Choreographer.getInstance().postFrameCallback(tick)
    }

    fun hide() {
        view?.let { wm.removeView(it) }
        view = null
    }
}
