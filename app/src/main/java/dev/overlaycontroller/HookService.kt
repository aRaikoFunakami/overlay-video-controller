package dev.overlaycontroller

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.TouchInteractionController
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.widget.Toast
import android.media.MediaMetadata
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.MainThread
import androidx.annotation.RequiresApi
import kotlin.concurrent.thread
import kotlin.math.hypot

/**
 * Stage 2: hooks taps on content cards in TVer / YouTube before the app sees them.
 *
 * Touch exploration (and with it the TouchInteractionController stream) is requested only while a target app is in front.
 * On finger down we hit-test the target app's node tree: anything that is not a card is handed straight to the app
 * (requestDelegating), so scrolls, long presses and other taps behave natively. A touch that starts on a card is held:
 * moving or long-pressing hands it over too; lifting the finger shows the chooser instead of opening the card.
 */
private val MENU = Regex("メニュー|その他の操作")
// Item names in each app's card menu and share panel. Not "共有" for TVer: its series page has a "共有" button for the
// whole series in the top bar, found before the menu item (devlog 10).
private val SHARE = mapOf(TVER to "シェア", YOUTUBE to "共有")
private val MORE = mapOf(TVER to "さらに表示", YOUTUBE to "その他")
private const val POLL_MS = 100L
private const val MAX_TRIES = 40 // 4 s per step

@RequiresApi(33) // disabled below API 33 via @bool/hook_supported
class HookService : AccessibilityService() {
    private lateinit var controller: TouchInteractionController
    private val main = Handler(Looper.getMainLooper())
    private val slop by lazy { ViewConfiguration.get(this).scaledTouchSlop }
    private val wm by lazy { getSystemService(WindowManager::class.java) }
    private var hooking = false
    private var targetInFront = false
    private var imeShown = false
    private var downX = 0f
    private var downY = 0f
    private var held: Pair<AccessibilityNodeInfo, Card>? = null
    private var overlay: Overlay? = null // full screen: play here or on another device
    private var picking = false // a device was chosen: the overlay stays while the fetch brings other windows up
    private var stopDiscovery = {}
    private var shot: Bitmap? = null // the screen when a card was touched, blurred behind the overlay
    private val longPress = Runnable { delegate("長押し") }
    private val callback = object : TouchInteractionController.Callback {
        override fun onMotionEvent(e: MotionEvent) = onTouch(e)
        override fun onStateChanged(state: Int) = Events.log("状態: ${TouchInteractionController.stateToString(state)}")
    }

    override fun onServiceConnected() {
        controller = getTouchInteractionController(Display.DEFAULT_DISPLAY)
        Events.log("横取りサービス接続")
        presser = this // presses Disney+'s play on this device when it receives (devlog 43)
        ControlPanel.backer = this
        // Start hooking right away if a target app is already in front. Right after a (re)connect the window list can
        // still be empty and no window event follows while the screen stays put (devlog 11), so look again shortly.
        update()
        main.postDelayed(::update, 500)
        // devlog 38 probed Prime Video's player controls from here (DEBUG_NODE, since removed): the 10 s buttons and the
        // progress bar show up only while the controls are visible, offer no click or set-progress action, and a
        // dispatchGesture tap on the button did not move playback although an adb tap on the same spot did.
        // Debug entry for the devlog: `adb shell am broadcast -a dev.overlaycontroller.DEBUG_HIT --ei x 300 --ei y 560`
        // runs the hit test without a finger (adb-injected taps bypass the hook). Only senders holding DUMP (adb shell).
        registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val (x, y) = i.getIntExtra("x", 0) to i.getIntExtra("y", 0)
                // --ez fetch true: run "別の端末で再生" on the card there (stage 3 check without a finger)
                when {
                    i.getBooleanExtra("fetch", false) -> cardAt(x, y)?.let { fetchLink(it.first) {} }
                    // --ez choose true: just show the chooser for that card (screenshots for the devlog)
                    i.getBooleanExtra("choose", false) -> cardAt(x, y)?.let { takeShot(); main.postDelayed({ showChooser(it.first, it.second) }, 300) }
                    else -> debugHit(x, y)
                }
            }
        }, IntentFilter("dev.overlaycontroller.DEBUG_HIT"), "android.permission.DUMP", null, RECEIVER_EXPORTED)
    }

    private fun debugHit(x: Int, y: Int) {
        val r = Rect()
        windows.forEach { w ->
            w.getBoundsInScreen(r)
            Events.log("窓: type=${w.type} layer=${w.layer} ${r.toShortString()} contains=${r.contains(x, y)} pkg=${w.root?.packageName}")
        }
        Events.log("判定 ($x, $y): ${cardAt(x, y)?.second}")
        // Who holds focus, for the green frame (devlog 45)
        for ((k, f) in listOf("ユーザー補助" to AccessibilityNodeInfo.FOCUS_ACCESSIBILITY, "入力" to AccessibilityNodeInfo.FOCUS_INPUT))
            findFocus(f)?.let { n -> n.getBoundsInScreen(r); Events.log("フォーカス($k): ${n.packageName} ${n.className} id=${n.viewIdResourceName} ${r.toShortString()}") }
                ?: Events.log("フォーカス($k): なし")
        fun dump(n: AccessibilityNodeInfo, depth: Int) {
            n.getBoundsInScreen(r)
            if (!r.contains(x, y)) return
            Events.log("${"  ".repeat(depth)}${n.className?.toString()?.substringAfterLast('.')} draw=${n.drawingOrder} vis=${n.isVisibleToUser} click=${n.isClickable} af=${n.isAccessibilityFocused} 子=${n.childCount} ${r.toShortString()} '${(n.text ?: n.contentDescription)?.take(20)}'")
            // Everything else a node carries, to look for a video id without opening menus (devlog 12)
            val extras = n.extras.keySet().joinToString { k -> "$k=${n.extras.get(k)}" }
            val actions = n.actionList.filter { it.id !in STD_ACTIONS }.joinToString { "${it.id}:${it.label}" }
            Events.log("${"  ".repeat(depth)}  id=${n.viewIdResourceName} uid=${n.uniqueId} tip=${n.tooltipText} hint=${n.hintText} state=${n.stateDescription} pane=${n.paneTitle} extras={$extras} actions=[$actions]")
            for (i in 0 until n.childCount) n.getChild(i)?.let { dump(it, depth + 1) } ?: Events.log("${"  ".repeat(depth + 1)}getChild($i)=null")
        }
        windows.firstOrNull { it.root?.packageName?.toString() in TARGET_APPS }?.root?.let { dump(it, 0) }
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        if (e.eventType == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED) return clearA11yFocus()
        // Content changes only for the bar (YouTube's mini player, devlog 47): coalesced, as they come in bursts
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return main.removeCallbacks(updater).let { main.postDelayed(updater, 300) }.let {}
        update()
        if (hooking) { main.removeCallbacks(clearFocus); main.postDelayed(clearFocus, 1500) }
    }

    /**
     * Touch exploration (while hooking) makes apps think a screen reader runs: Disney+ puts accessibility focus on its
     * home banner by itself, and the system draws a green frame around it (devlog 45). No screen reader here uses that
     * focus, so take it away. The focus event did not reach this service and findFocus did not find it, so look at
     * every node, shortly after the screen changed (the page builds after its window event).
     */
    private val clearFocus = Runnable { clearA11yFocus() }
    private fun clearA11yFocus() {
        nodes().filter { it.isAccessibilityFocused }.forEach {
            Events.log("ユーザー補助のフォーカスを消す: ${it.className} =${it.performAction(AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS)}")
        }
    }

    // Front app = topmost application window. Taking the package of each window-state event was wrong: the keyboard
    // and other apps' windows send those too, and one from the keyboard switched hooking off for good (devlog 09).
    private val updater = Runnable { update() }
    private fun update() {
        val ws = windows
        val front = frontApp(ws)
        targetInFront = front in TARGET_APPS
        // null: no app window to see. Disney+'s player is not among the windows this service gets (only system UI's
        // are, devlog 41), so the front app is unknown there and the bar shows, as on the Galaxy.
        ControlPanel.setFront(barFront(ws))
        // Keyboards switch to TalkBack-style typing while touch exploration is on and ignore plain taps (devlog 09),
        // so stop hooking whenever an input method window is shown. No cards sit under the keyboard anyway.
        imeShown = ws.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        setHooking(targetInFront && !imeShown)
    }

    private fun setHooking(on: Boolean) {
        if (on == hooking) return
        hooking = on
        serviceInfo = serviceInfo.apply {
            flags = if (on) flags or AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE
            else flags and AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE.inv()
        }
        // The callback only takes effect if registered after touch exploration is requested (devlog 09: registering
        // in onServiceConnected left the stock touch explorer in charge and every touch was swallowed).
        if (on) controller.registerCallback(mainExecutor, callback) else { controller.unregisterAllCallbacks(); if (!picking) close() }
        Events.log("横取り ${if (on) "開始" else "終了"}（対象アプリ前面=$targetInFront, キーボード表示=$imeShown）")
    }

    private fun onTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.rawX; downY = e.rawY
                Events.log("DOWN (${downX.toInt()}, ${downY.toInt()})")
                SyncBadge.hide() // the 同期中 pill goes on any touch (devlog 22)
                if (overlay != null) return delegate("自分の画面") // full screen: every touch is for it
                val t0 = SystemClock.uptimeMillis()
                val hit = cardAt(downX.toInt(), downY.toInt())
                val ms = SystemClock.uptimeMillis() - t0
                if (hit == null) {
                    delegate("カード以外 判定${ms}ms")
                    return
                }
                held = hit
                takeShot()
                main.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                Events.log("カード上で保持: ${hit.second.title} 判定${ms}ms")
            }
            MotionEvent.ACTION_MOVE ->
                if (held != null && hypot(e.rawX - downX, e.rawY - downY) > slop) delegate("指が動いた")
            MotionEvent.ACTION_POINTER_DOWN -> if (held != null) delegate("2本指")
            MotionEvent.ACTION_UP -> {
                main.removeCallbacks(longPress)
                held?.let { showChooser(it.first, it.second) }
                held = null
            }
        }
    }

    private fun delegate(reason: String) {
        main.removeCallbacks(longPress)
        held = null
        val state = controller.state
        if (state != TouchInteractionController.STATE_TOUCH_INTERACTING) {
            Events.log("委譲できない状態: ${TouchInteractionController.stateToString(state)}（$reason）")
            return
        }
        runCatching { controller.requestDelegating() }
            .onSuccess { Events.log("下のアプリへ委譲: $reason") }
            .onFailure { Events.log("委譲失敗: ${it.message}（$reason）") }
    }

    /** The card under (x, y) in a target app, or null for anything else (other windows, buttons, empty space). */
    private fun cardAt(x: Int, y: Int): Pair<AccessibilityNodeInfo, Card>? {
        val r = Rect()
        val window = windows.firstOrNull { it.getBoundsInScreen(r); r.contains(x, y) } ?: return null // z-order, top first
        val root = window.root ?: return null
        val app = root.packageName?.toString() ?: return null
        if (app !in TARGET_APPS) return null
        val node = hit(root, x, y) ?: return null.also { Events.log("クリック可能な要素なし: root=${root.className} 子=${root.childCount}") }
        val texts = texts(node)
        val card = classifyCard(app, node.contentDescription?.toString(), texts)
        if (card == null) Events.log("カードではない: desc=${node.contentDescription?.take(40)} texts=${texts.take(4).map { it.take(20) }}")
        return card?.let { node to it }
    }

    /**
     * The node a tap at (x, y) would land on, found the way touch dispatch does: try the children under the finger
     * topmost first (highest drawing order, which includes elevation; later index on ties) and fall back to the next
     * one down when a child has nothing clickable there. Picking a single topmost path failed both ways (devlog 09):
     * by index it grabbed cards under YouTube's mini player, by drawing order it got stuck in transparent full-screen
     * containers.
     */
    private fun hit(n: AccessibilityNodeInfo, x: Int, y: Int): AccessibilityNodeInfo? {
        val r = Rect()
        val under = (0 until n.childCount).mapNotNull { i -> n.getChild(i)?.let { i to it } }
            // No isVisibleToUser here: TVer's Compose interop container (ViewFactoryHolder) reports false while its
            // children are on screen (devlog 09). Visibility is checked only on the node we return.
            .filter { (_, c) -> c.getBoundsInScreen(r).let { r.contains(x, y) } }
            .sortedWith(compareByDescending<Pair<Int, AccessibilityNodeInfo>> { it.second.drawingOrder }.thenByDescending { it.first })
        for ((_, c) in under) hit(c, x, y)?.let { return it }
        return n.takeIf { it.isClickable && it.isVisibleToUser }
    }

    private fun texts(node: AccessibilityNodeInfo): List<String> {
        val out = mutableListOf<String>()
        val queue = ArrayDeque(listOf(node))
        while (queue.isNotEmpty() && out.size < 30) {
            val n = queue.removeFirst()
            listOfNotNull(n.text, n.contentDescription).forEach { out += it.toString() }
            for (i in 0 until n.childCount) n.getChild(i)?.let(queue::add)
        }
        return out
    }

    /** Screenshot for the overlay's backdrop, taken while the finger rests on a card so it is ready on lift. */
    private fun takeShot() {
        shot = null
        // Throws SecurityException if the service was enabled before canTakeScreenshot was added (devlog 14)
        runCatching {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(r: ScreenshotResult) { shot = Bitmap.wrapHardwareBuffer(r.hardwareBuffer, r.colorSpace) }
                override fun onFailure(code: Int) = Events.log("スクリーンショット失敗: $code") // plain dark backdrop
            })
        }.onFailure { Events.log("スクリーンショット不可: ${it.message}") }
    }

    private fun showChooser(node: AccessibilityNodeInfo, card: Card) {
        val shownAt = SystemClock.uptimeMillis()
        syncGen++
        close()
        var pre: Prefetch? = null
        // A fetch in progress has menus open behind the overlay: close once it has closed them (devlog 48)
        fun cancel(why: String) { Events.log(why); pre?.then { close() } ?: close() } // this overlay is still up: it covers the screen until then
        val o = Overlay(this, shot, card) { cancel("選択画面の外をタップ → キャンセル") }
        o.showChoices(
            here = {
                // YouTube (devlog 47): a tap on the card opens the watch page, not full screen. Get the link as a send
                // does, under the overlay, and open it with force_fullscreen like a received link. Shorts play full
                // screen anyway; tap those, and anything whose link could not be had.
                fun tap() {
                    close()
                    val ok = node.refresh() && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    Events.log("この端末で再生: ACTION_CLICK=$ok（表示から${SystemClock.uptimeMillis() - shownAt}ms）")
                }
                val p = pre
                if (p == null) tap()
                else {
                    stopDiscovery(); stopDiscovery = {}
                    o.setStatus("全画面で開く準備中", busy = true)
                    p.then { link ->
                        if (overlay !== o) return@then
                        if (link == null || "/shorts/" in link) return@then tap()
                        close()
                        val ok = runCatching { startActivity(videoIntent(link)) }.isSuccess
                        Events.log("この端末で再生: 全画面で開く=$ok（表示から${SystemClock.uptimeMillis() - shownAt}ms）")
                    }
                }
            },
            cancel = { cancel("キャンセル") },
            syncable = card.app in PLAYERS, // TVer has no media session to control (devlog 16)
            syncReady = hasMediaAccess(this),
        )
        val seen = mutableSetOf<String>()
        stopDiscovery = discoverReceivers(this) { name, h -> if (seen.add(h)) o.addDevice(name, h) { row -> sendTo(o, node, name, h, row, pre) } }
        ShareActivity.manualHost(this).takeIf { it.isNotBlank() }?.let { h -> if (seen.add(h)) o.addDevice(h, h) { row -> sendTo(o, node, h, h, row, pre) } }
        wm.addView(o.root, WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ))
        overlay = o
        Events.log("選択画面を表示: ${card.title}（背景=${if (shot != null) "スクリーンショット" else "なし"}）")
        if (card.app == YOUTUBE) pre = Prefetch(node).also { it.then { l -> l?.let { remember(card.title, it) } } } // after the overlay is up: it hides the menus the fetch opens
    }

    /**
     * YouTube links this service has had, by video title (devlog 49): YouTube's media session has the title but no
     * link, so a mid-play sync of a video opened from the chooser, or synced before, need not go through 共有.
     * ponytail: matched by title (a card's may be cut at " - ", hence the prefix); two videos with one title mix up.
     */
    private val linkByTitle = LinkedHashMap<String, String>()
    private fun remember(title: String, link: String) {
        if (title.isBlank()) return
        linkByTitle.remove(title); linkByTitle[title] = link
        if (linkByTitle.size > 20) linkByTitle.remove(linkByTitle.keys.first())
    }
    private fun knownLink(title: String) = linkByTitle.entries.lastOrNull { (k, _) -> title == k || k.length >= 10 && title.startsWith(k) }?.value

    /**
     * The card's link, fetched behind the overlay as soon as the chooser opens (YouTube, devlog 48), so a choice made
     * after a second or two need not wait the 1.5 s the menus take. Every way out ([then]) waits for it, so no menu
     * is left open behind (devlog 15's reason for fetching only after a choice).
     */
    private inner class Prefetch(node: AccessibilityNodeInfo) {
        private var link: String? = null
        private var done = false
        private val waiting = mutableListOf<(String?) -> Unit>()
        init {
            picking = true // keep the overlay while the share sheet is in front
            fetchLink(node) { l -> link = l; done = true; waiting.toList().forEach { it(l) }; waiting.clear() }
        }
        fun then(f: (String?) -> Unit) { if (done) f(link) else waiting += f }
    }

    /**
     * Stage 3: gets the card's URL without opening it, the way a user would: the card's own menu → 共有 / シェア →
     * その他 / さらに表示 → the system share sheet, whose preview shows the URL (devlog 03, 10). Then closes the sheet and
     * hands the URL to [done] (null on failure). Each step polls until its button appears.
     */
    private fun fetchLink(card: AccessibilityNodeInfo, scrolled: Boolean = false, done: (String?) -> Unit) {
        val t0 = SystemClock.uptimeMillis()
        val cardBounds = Rect().also { card.refresh(); card.getBoundsInScreen(it) }
        val app = card.packageName?.toString()
        val r = Rect()
        fun label(n: AccessibilityNodeInfo) = (n.text ?: n.contentDescription)?.toString().orEmpty()
        if (app == DISNEY) { // the title page's share button opens the system share sheet directly (devlog 42)
            val share = find { it.viewIdResourceName == "com.disney.disneyplus:id/detailShareButton" }
            Events.log("URL取得: Disney+ のシェアを押す=${share?.performAction(AccessibilityNodeInfo.ACTION_CLICK)}")
            return if (share == null) done(null) else readPreview(t0, 0, done)
        }
        // Open the card's menu: its menu button (TVer: "メニュー" / "メニューを開く", YouTube: "<title> の操作メニュー",
        // shorts: "その他の操作"), or a long press where there is none (TVer home cards, devlog 10).
        // A watch page has its own 共有 button under the video: only a 共有 that the card's menu brought up counts (devlog 19)
        val shareBefore = nodes().filter { label(it) == SHARE[app] }.map { Rect().also(it::getBoundsInScreen) }.toSet()
        val menu = find { it.isClickable && MENU.containsMatchIn(label(it)) && it.getBoundsInScreen(r).let { cardBounds.contains(r) } }
        if (menu == null && !scrolled) {
            // A card cut off at the screen edge has its menu button off screen, and takes no long press either
            // (YouTube home, bottom row, devlog 24): bring the whole card onto the screen, then look again
            val ok = card.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
            Events.log("URL取得: メニューが見えないのでカードを画面に出す=$ok")
            if (ok) return main.postDelayed({ fetchLink(card, scrolled = true, done) }, 500).let {}
        }
        val opened = menu?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            ?: card.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
        Events.log("URL取得: メニューを開く（${if (menu != null) "ボタン" else "長押し"}）=$opened")
        if (opened == false) Events.log("URL取得: カードの中身 ${describe(card)}") // for cards with neither (devlog 21)
        val steps: List<Pair<String, () -> AccessibilityNodeInfo?>> = listOf(
            "共有" to { find { label(it) == SHARE[app] && Rect().also(it::getBoundsInScreen) !in shareBefore }?.clickableSelf() },
            "その他" to { find { label(it) == MORE[app] }?.clickableSelf() },
        )
        fun step(i: Int, tries: Int) {
            if (i == steps.size) return readPreview(t0, 0, done)
            val (name, finder) = steps[i]
            val n = finder()
            when {
                n != null -> {
                    val ok = n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    Events.log("URL取得: $name を押す=$ok（${SystemClock.uptimeMillis() - t0}ms）")
                    main.postDelayed({ step(i + 1, 0) }, POLL_MS)
                }
                tries < MAX_TRIES -> main.postDelayed({ step(i, tries + 1) }, POLL_MS)
                else -> { Events.log("URL取得失敗: $name が見つからない（${SystemClock.uptimeMillis() - t0}ms）"); done(null) }
            }
        }
        step(0, 0)
    }

    private fun readPreview(t0: Long, tries: Int, done: (String?) -> Unit) {
        val text = windows.firstNotNullOfOrNull { w ->
            w.root?.findAccessibilityNodeInfosByViewId("com.android.intentresolver:id/content_preview_text")?.firstOrNull()?.text
        }?.toString()
        if (text == null) {
            if (tries < MAX_TRIES) main.postDelayed({ readPreview(t0, tries + 1, done) }, POLL_MS)
            else { Events.log("URL取得失敗: 共有画面のプレビューが見つからない（${SystemClock.uptimeMillis() - t0}ms）"); done(null) }
            return
        }
        performGlobalAction(GLOBAL_ACTION_BACK) // close the share sheet; the list stays as it was
        val link = cleanLink(text)
        Events.log("URL取得: ${link ?: "対象外 $text"}（${SystemClock.uptimeMillis() - t0}ms）")
        done(link)
    }

    /** First node, windows top first and breadth first within each, that matches. */
    private fun find(match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? = nodes().firstOrNull(match)

    /** Visible nodes of every window but our own overlay, breadth first. */
    private fun nodes(): Sequence<AccessibilityNodeInfo> = sequence {
        for (w in windows) {
            if (w.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue // our own overlay
            val queue = ArrayDeque(listOfNotNull(w.root))
            while (queue.isNotEmpty()) {
                val n = queue.removeFirst()
                if (n.isVisibleToUser) yield(n)
                for (i in 0 until n.childCount) n.getChild(i)?.let(queue::add)
            }
        }
    }

    /**
     * A device was chosen: fetch the card's URL underneath the overlay, hidden behind the blurred screenshot, then send
     * it. No activity of ours comes to the front (stage 4 opened ShareActivity). YouTube's was started when the overlay
     * opened ([Prefetch], devlog 48); the others' start only now, so cancel never leaves their menus open (devlog 15).
     */
    private fun sendTo(o: Overlay, card: AccessibilityNodeInfo, name: String, host: String, row: View, pre: Prefetch?) {
        picking = true // keep the overlay while the fetch brings the share sheet to the front
        stopDiscovery(); stopDiscovery = {}
        o.sending(row)
        o.setStatus("リンクを準備中", busy = true)
        Events.log("送り先: $name（$host）")
        // Not o.sync.isEnabled: sending() above has just disabled every control (devlog 50). Checked only where it shows.
        var together = o.sync.isChecked && card.packageName?.toString() in PLAYERS
        // Disney+: what the peer presses on its title page, read before the fetch opens the share sheet (devlog 43).
        // The episode for a series (the row pressed, else the page's next-up line), the play button for a movie.
        val press = if (card.packageName != DISNEY) null else disneyEpisode(card.contentDescription?.toString())
            ?: find { it.viewIdResourceName == "com.disney.disneyplus:id/detailDescriptionTitleTextView" }?.contentDescription?.toString()?.let(::disneyEpisode)
            ?: "PLAY"
        val fetch: ((String?) -> Unit) -> Unit = pre?.let { p -> { f -> p.then(f) } } ?: { f -> fetchLink(card, done = f) }
        fetch { link ->
            if (overlay !== o) return@fetch // cancelled meanwhile
            if (link == null) { picking = false; return@fetch o.setStatus("リンクを取得できませんでした", error = true) }
            o.setStatus("$name に送信中", busy = true)
            // Shorts have no media session to control: send, but not together (devlog 21)
            val short = together && "/shorts/" in link
            if (short) together = false
            thread {
                // "SYNC <link> <card label>": the receiver stops the video once its title shows up in the label
                val label = card.contentDescription?.toString().orEmpty().replace(Regex("\\s+"), " ")
                // Disney+'s title is the series name, not the episode row's label: wait for any new title (devlog 42),
                // and tell the peer what to press instead (devlog 43)
                val answer = sendLink(host, if (!together) link else if (press != null) "SYNC $link $press" else "SYNC $link $label")
                Events.log("送信 to $host: $link → $answer")
                main.post {
                    if (overlay !== o) return@post
                    if (answer != "OK") { picking = false; return@post o.setStatus("送信できませんでした（$answer）", error = true) }
                    o.showDone(name, together)
                    if (short) Toast.makeText(this, "ショート動画は同期再生できません。${name} だけで再生します", Toast.LENGTH_LONG).show()
                    main.postDelayed({ if (overlay === o) close()
                        // Disney+ links open the title page only: press play here, and the peer presses it there (devlog 41-43)
                        if (together && press != null) startByHand(this, host, name) { card.refresh() && card.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                        else if (together) startTogether(card, host, link, name)
                    }, 1200)
                }
            }
        }
    }

    /**
     * The control bar's sync button (devlog 46): switch the video playing here to a synchronized playback with [name].
     * Neither app's session tells its link, so get it the way a person would, with the video paused: Disney+ goes back
     * from its player to the title page and shares from there (the episode comes from the session's subtitle); YouTube
     * shares from its watch page, leaving full screen first when its 共有 button is not on screen. Then send the link,
     * Disney+ plays the same episode here again, and both start from where this device paused.
     */
    @MainThread
    fun syncFromHere(host: String, name: String) {
        val p = player(this) ?: return Events.log("途中から同期: 動画のセッションがない")
        val app = p.packageName
        p.transportControls.pause()
        val title = p.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val press = if (app == DISNEY) disneyEpisode(p.metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)) ?: "PLAY" else null
        SyncBadge.show(this, "$name と同期する準備をしています")
        Events.log("途中から同期: $name へ（$app, 押すもの=$press）")
        main.postDelayed({
            val at = p.playbackState?.positionNow() ?: 0
            val t0 = SystemClock.uptimeMillis()
            fun label(n: AccessibilityNodeInfo) = (n.text ?: n.contentDescription)?.toString().orEmpty()
            val shareOf: (AccessibilityNodeInfo) -> Boolean = if (app == DISNEY) { n -> n.viewIdResourceName == "com.disney.disneyplus:id/detailShareButton" }
                else { n -> n.contentDescription?.toString() == SHARE[YOUTUBE] && n.packageName == YOUTUBE }
            val failed: (String) -> Unit = { why -> Events.log("途中から同期: $why"); SyncBadge.hide(); Toast.makeText(this, "同期を始められませんでした（$why）", Toast.LENGTH_LONG).show() }
            // Polls [find] every POLL_MS, up to MAX_TRIES, then [then] with what it found (null: not found)
            fun poll(find: () -> AccessibilityNodeInfo?, tries: Int = 0, then: (AccessibilityNodeInfo?) -> Unit) {
                val n = find()
                if (n != null || tries >= MAX_TRIES) then(n) else main.postDelayed({ poll(find, tries + 1, then) }, POLL_MS).let {}
            }
            val sent: (String?) -> Unit = { link ->
                if (link == null) failed("リンクを取れない")
                else thread {
                    if (app == YOUTUBE) main.post { remember(title, link) }
                    val answer = sendLink(host, "SYNC $link ${press ?: title.replace(Regex("\\s+"), " ")}")
                    Events.log("途中から同期: 送信 $link → $answer（${SystemClock.uptimeMillis() - t0}ms）")
                    if (answer != "OK") return@thread main.post { failed("送信できない: $answer") }.let {}
                    // Disney+ left its player to share: play the same episode here again (devlog 43's press)
                    if (press != null) startByHand(this, host, name, at) { pressOnTitlePage(press) }
                    else startMidway(this, host, name, app, at)
                }.let {}
            }
            val share: (AccessibilityNodeInfo?) -> Unit = { n ->
                when {
                    n == null -> failed("共有ボタンがない")
                    app == DISNEY -> { Events.log("途中から同期: シェアを押す=${n.clickableSelf()?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: n.performAction(AccessibilityNodeInfo.ACTION_CLICK)}"); readPreview(t0, 0, sent) }
                    else -> {
                        Events.log("途中から同期: 共有を押す=${(n.clickableSelf() ?: n).performAction(AccessibilityNodeInfo.ACTION_CLICK)}")
                        poll({ find { label(it) == MORE[YOUTUBE] }?.clickableSelf() }) { more ->
                            if (more == null) failed("その他がない")
                            else { more.performAction(AccessibilityNodeInfo.ACTION_CLICK); readPreview(t0, 0, sent) }
                        }
                    }
                }
            }
            if (app == YOUTUBE) knownLink(title)?.let { Events.log("途中から同期: 覚えていたリンクを使う"); return@postDelayed sent(it) }
            // Disney+'s player has no share button: always back to the title page. YouTube: back only out of full screen.
            if (app == DISNEY || find(shareOf) == null) Events.log("途中から同期: 戻る=${performGlobalAction(GLOBAL_ACTION_BACK)}")
            main.postDelayed({ poll({ find(shareOf) }, then = share) }, 500)
        }, 500) // the pause takes effect first, so the position stays put
    }

    /**
     * Synchronized playback (devlog 19): the receiver is opening the video; open it here too, wait until this device's
     * YouTube has it, then start both from the beginning at the same moment ([syncPlay]).
     */
    private fun startTogether(card: AccessibilityNodeInfo, host: String, link: String, name: String) {
        val gen = ++syncGen
        syncApp = YOUTUBE
        SyncBadge.show(this, "$name と再生を合わせています")
        val title = card.contentDescription?.toString().orEmpty()
        val before = playingTitle(this)
        // The card node can be stale after the share sheet (a short failed here, devlog 20): then open the link instead
        // Open the link in full screen ("force_fullscreen", devlog 24); "oc" makes it a new intent even for the video
        // YouTube showed last (devlog 13). The card is the fallback: it also failed for shorts (devlog 20).
        val uri = Uri.parse(link).buildUpon().appendQueryParameter("oc", "${System.currentTimeMillis()}").build()
        val opened = runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, uri).setPackage(YOUTUBE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("force_fullscreen", true))
        }.onFailure { Events.log("同期再生: リンクを開けない: ${it.message}") }.isSuccess
        val clicked = !opened && card.refresh() && card.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        Events.log("同期再生: この端末でも開く（${if (opened) "全画面でリンクを開く" else "カードを押す=$clicked"}）")
        thread {
            // Stop it as soon as it opens; the receiver does the same ("SYNC"), and PREP waits for that there
            val opened = pauseOnOpen(this) { title.contains(it) || it != before }
            Events.log("同期再生: この端末で動画が開いた=${opened != null}")
            val err = when {
                opened == null -> "この端末で動画を開けませんでした"
                gen != syncGen -> return@thread Events.log("同期再生: 次の選択が始まったので中止")
                // Goes on after the start: pause, play and seeks on either device are mirrored (devlog 26)
                else -> syncPlay(this, host, 0, peerName = name, follow = { gen == syncGen })
            }
            Events.log("同期再生: ${err ?: "おわり"}")
            if (err != null) SyncBadge.hide()
            if (err != null) main.post { Toast.makeText(this, "同期再生できませんでした: $err", Toast.LENGTH_LONG).show() }
        }
    }

    /** The labels and flags under [n], for the log. */
    private fun describe(n: AccessibilityNodeInfo): String = buildList {
        val queue = ArrayDeque(listOf(n))
        while (queue.isNotEmpty() && size < 25) {
            val m = queue.removeFirst()
            add("${m.className?.toString()?.substringAfterLast('.')}${if (m.isClickable) "*" else ""}${if (m.isLongClickable) "L" else ""}" +
                ((m.text ?: m.contentDescription)?.let { ":" + it.toString().take(30) } ?: ""))
            for (i in 0 until m.childCount) m.getChild(i)?.let(queue::add)
        }
    }.joinToString(" | ")

    private fun close() {
        stopDiscovery(); stopDiscovery = {}
        overlay?.let { wm.removeView(it.root) }
        overlay = null
        picking = false
    }

    private fun AccessibilityNodeInfo.clickableSelf(): AccessibilityNodeInfo? =
        generateSequence(this) { it.parent }.take(5).firstOrNull { it.isClickable }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (::controller.isInitialized) controller.unregisterAllCallbacks()
        close()
        ControlPanel.backer = null
        ControlPanel.setFront(null)
        if (presser === this) presser = null
        super.onDestroy()
    }
}

private val STD_ACTIONS = setOf(
    AccessibilityNodeInfo.ACTION_FOCUS, AccessibilityNodeInfo.ACTION_CLEAR_FOCUS, AccessibilityNodeInfo.ACTION_SELECT,
    AccessibilityNodeInfo.ACTION_CLEAR_SELECTION, AccessibilityNodeInfo.ACTION_CLICK, AccessibilityNodeInfo.ACTION_LONG_CLICK,
    AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS,
    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,
)
