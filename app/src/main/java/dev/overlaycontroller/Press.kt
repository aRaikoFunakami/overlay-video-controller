package dev.overlaycontroller

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityWindowInfo
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/** The connected accessibility service that can press buttons in other apps: [HookService] (API 33+) or [PressService]. */
@Volatile var presser: AccessibilityService? = null

/**
 * The app in front: the topmost application window that is not picture-in-picture. A PiP window is listed above the
 * home screen as an application window, and counting it kept the control bar over the home screen (devlog 44).
 * null: no app window to see (Disney+'s full-screen player is not listed, devlog 41).
 */
fun frontApp(ws: List<AccessibilityWindowInfo>): String? =
    ws.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && !it.isInPictureInPictureMode }?.root?.packageName?.toString()

/**
 * [frontApp] as the control bar should see it: YouTube with its video shrunk to the mini player (devlog 47) is not
 * YouTube's video in front, so the bar goes, as it does over the home screen. The mini player has its own close button.
 */
fun barFront(ws: List<AccessibilityWindowInfo>): String? = frontApp(ws).let { f ->
    val mini = f == YOUTUBE && ws.any { w -> w.root?.packageName == YOUTUBE &&
        w.root?.findAccessibilityNodeInfosByViewId("com.google.android.youtube:id/modern_miniplayer_close")?.any { it.isVisibleToUser } == true }
    if (mini) "$f（ミニプレーヤー）" else f
}

/**
 * The receiving side of a Disney+ synchronized start (devlog 43): only reads the screen and presses Disney+'s play
 * button / episode row, no tap hook, so it runs on Android 9 too. Enabled only where [HookService] is not.
 * It also tells the control bar which app is in front, which the Galaxy did not know before (devlog 44).
 */
class PressService : AccessibilityService() {
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val front = Runnable { ControlPanel.setFront(barFront(windows)) }
    override fun onServiceConnected() { presser = this; Events.log("押すサービス接続"); front.run() }
    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        // Content changes too: YouTube shrinking to its mini player is one (devlog 47). Coalesced, they come in bursts.
        main.removeCallbacks(front); main.postDelayed(front, 300)
    }
    override fun onInterrupt() {}
    override fun onDestroy() { if (presser === this) presser = null; ControlPanel.setFront(null); super.onDestroy() }
}

/**
 * Presses, on the Disney+ title page that is opening, [what] the sender pressed: the row of an episode ("シーズン1、第5話",
 * scrolling the list to it) or, for anything else, the page's play button. Polls until it is there. False when it
 * could not: no service, or not found in [timeoutMs].
 */
fun pressOnTitlePage(what: String, timeoutMs: Long = 20_000): Boolean {
    val s = presser ?: return false.also { Events.log("押す: ユーザー補助（押すサービス）が無効") }
    // ponytail: a fixed wait so the page this link opens replaces the one already in front (it may be another
    // series with its own "シーズン1、第5話"). Check the page's title instead if this ever presses the wrong one.
    Thread.sleep(2000)
    val t0 = SystemClock.uptimeMillis()
    var scrolls = 0
    while (SystemClock.uptimeMillis() - t0 < timeoutMs) {
        val nodes = s.windows.filter { it.root?.packageName == DISNEY }.flatMap { w -> all(w.root) }
        val target = if (what.startsWith("シーズン")) nodes.firstOrNull { it.contentDescription?.startsWith("$what、") == true }
            else nodes.firstOrNull { it.text?.toString() in DISNEY_PLAY }
        if (target != null) {
            val ok = (generateSequence(target) { it.parent }.take(5).firstOrNull { it.isClickable } ?: target)
                .performAction(AccessibilityNodeInfo.ACTION_CLICK)
            Events.log("押す: $what → ${target.contentDescription?.take(20) ?: target.text}=$ok（${SystemClock.uptimeMillis() - t0}ms, スクロール$scrolls 回）")
            return ok
        }
        // An episode further down: scroll the title page. Its rows are not in the tree until scrolled near (Galaxy:
        // the list starts below the screen, devlog 43), so scroll the page, not the rows' parent.
        if (what.startsWith("シーズン") && scrolls < 20) nodes.firstOrNull { it.viewIdResourceName == "com.disney.disneyplus:id/detailRecyclerView" }
            ?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)?.let { if (it) scrolls++ }
        Thread.sleep(500)
    }
    Events.log("押す: $what が見つからない（スクロール$scrolls 回）")
    return false
}

private fun all(root: AccessibilityNodeInfo?): List<AccessibilityNodeInfo> {
    val out = mutableListOf<AccessibilityNodeInfo>()
    val queue = ArrayDeque(listOfNotNull(root))
    while (queue.isNotEmpty()) {
        val n = queue.removeFirst().also(out::add)
        for (i in 0 until n.childCount) n.getChild(i)?.let(queue::add)
    }
    return out
}
