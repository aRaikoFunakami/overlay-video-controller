package dev.overlaycontroller

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.AnyThread
import androidx.core.app.NotificationManagerCompat
import android.service.notification.NotificationListenerService
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Being an enabled notification listener ("通知へのアクセス") is what lets this app see other apps' media sessions
 * (MediaSessionManager.getActiveSessions) and control YouTube from outside (devlog 18). The system keeps it running
 * while access is on, so it also feeds YouTube's session to the control panel (devlog 28).
 */
class MediaAccess : NotificationListenerService() {
    private val sessions by lazy { getSystemService(MediaSessionManager::class.java) }
    private val me by lazy { ComponentName(this, MediaAccess::class.java) }
    private val onChange = MediaSessionManager.OnActiveSessionsChangedListener { list ->
        ControlPanel.follow(this, list.orEmpty().pickPlayer())
    }

    override fun onListenerConnected() {
        sessions.addOnActiveSessionsChangedListener(onChange, me)
        onChange.onActiveSessionsChanged(sessions.getActiveSessions(me))
    }

    override fun onListenerDisconnected() {
        sessions.removeOnActiveSessionsChangedListener(onChange)
        ControlPanel.follow(this, null)
    }
}

/** Whether the user turned on notification access for this app (needed for [youtube]). */
fun hasMediaAccess(c: Context) = NotificationManagerCompat.getEnabledListenerPackages(c).contains(c.packageName)

/**
 * Of the video apps' sessions ([PLAYERS]): the front app's when known, else the playing one, else [syncApp]'s, else
 * the most recently active (listed first). A paused YouTube session stays listed after YouTube is left; without this
 * the panel and a Disney+ sync took it (devlog 41), and on the Galaxy, which never knows the front app, a Disney+ sync
 * paused and seeked a leftover YouTube video while both were paused (devlog 43).
 */
fun List<MediaController>.pickPlayer(): MediaController? = filter { it.packageName in PLAYERS }.let { l ->
    l.firstOrNull { it.packageName == ControlPanel.front } ?: l.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
        ?: l.firstOrNull { it.packageName == syncApp } ?: l.firstOrNull()
}

/**
 * The app of the latest synchronized playback (devlog 43), set when one starts on either side.
 * ponytail: never cleared; it only breaks a tie when no app is known in front and nothing plays.
 */
@Volatile var syncApp: String? = null

/**
 * The session of the video app in use (YouTube or Disney+, [PLAYERS]), or null (none playing, or notification access
 * not granted). The system lists the most recently active session first.
 */
fun player(c: Context): MediaController? = runCatching {
    c.getSystemService(MediaSessionManager::class.java)
        .getActiveSessions(ComponentName(c, MediaAccess::class.java))
        .pickPlayer()
}.onFailure { Events.log("MediaSession を取れない: ${it.message}") }.getOrNull()

/** Position (ms) the session reports for now: its last reported position moved on by the time since then. */
fun PlaybackState.positionNow(): Long =
    if (state == PlaybackState.STATE_PLAYING) position + ((SystemClock.elapsedRealtime() - lastPositionUpdateTime) * playbackSpeed).toLong()
    else position

/** Title of the video YouTube has now, or null. */
fun playingTitle(c: Context): String? = player(c)?.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)

/** Without any spaces: a card's label and the player's title differ in them (full-width vs ASCII, devlog 26). */
fun String.squash() = replace(Regex("[\\s\\p{Z}]+"), "")

/** Set while a video opened for a synchronized start is loading; [prepare] waits for it. */
@Volatile var opening: Thread? = null

/** Title paused by the last [opening], once it is done; null while it runs or when it gave up. For "READY" (devlog 41). */
@Volatile var opened: String? = null

/** A newer choice or send cancels a pending synchronized start. */
@Volatile var syncGen = 0

/**
 * Synchronized start for Disney+ (devlog 41), led by this device: the link only opens the title page on each device,
 * so the user presses play on both. Each pauses as soon as its player shows up; once the peer reports "READY", both
 * start together from where this device paused, and the session goes on like YouTube's ([syncPlay] with follow).
 */
fun startByHand(c: Context, host: String, name: String, at: Long? = null, playHere: (() -> Boolean)? = null) = thread {
    val gen = ++syncGen
    syncApp = DISNEY
    // [playHere]: the chooser's own tap starts it here (devlog 42); only the peer's user still has to press play
    if (playHere != null) Events.log("同期再生: この端末で再生ボタンを押す=${playHere()}")
    SyncBadge.show(c, if (playHere != null) "$name で再生が始まるのを待っています" else "両方の端末で「再生」を押してください")
    val mine = pauseOnOpen(c, 120_000, DISNEY)
    if (mine == null || gen != syncGen) return@thread SyncBadge.hide().also { Events.log("同期再生: この端末で再生が始まらなかった") }
    startWhenPeerReady(c, host, name, gen, at, "$name の「再生」を待っています")
}

/**
 * Switching what plays here to a synchronized playback, from the control bar (devlog 46): the video is paused here at
 * [at] and was sent to the peer; start both from there once the peer has it paused too.
 */
fun startMidway(c: Context, host: String, name: String, app: String, at: Long) = thread {
    val gen = ++syncGen
    syncApp = app
    startWhenPeerReady(c, host, name, gen, at, "$name で開くのを待っています")
}

/** Polls the peer's "READY" (devlog 41), then starts both from [at] (null: where this device is now) and follows. */
private fun startWhenPeerReady(c: Context, host: String, name: String, gen: Int, at: Long?, waiting: String) {
    SyncBadge.show(c, waiting)
    val ready = (1..120).any { sendLink(host, "READY") == "1" || run { Thread.sleep(1000); false } } // up to ~2 min
    if (!ready || gen != syncGen) return SyncBadge.hide().also { Events.log("同期再生: 相手の準備ができなかった（$ready）") }
    val pos = at ?: player(c)?.playbackState?.positionNow() ?: 0
    Events.log("同期再生: 両方そろった。${pos}ms から始める")
    val err = syncPlay(c, host, pos, peerName = name, follow = { gen == syncGen })
    Events.log("同期再生: ${err ?: "おわり"}")
    if (err != null) SyncBadge.hide()
}

/**
 * Pauses YouTube as soon as it has a video for which [wanted] holds, so the video does not play on while the
 * synchronized start is being set up (devlog 21), and keeps it paused for 3 s in case the player starts late.
 * Gives up after 15 s. Returns the title it paused, or null.
 */
fun pauseOnOpen(c: Context, timeoutMs: Long = 15_000, starts: String? = null, wanted: (String) -> Boolean = { true }): String? {
    val until = SystemClock.uptimeMillis() + timeoutMs
    while (SystemClock.uptimeMillis() < until) {
        // [starts]: wait for that app to start playing, whatever its title. Disney+'s title is the series name, the same
        // for every episode and for a session left from before, so a title change says nothing (devlog 43).
        val t = if (starts == null) playingTitle(c) else player(c)?.takeIf { it.packageName == starts && it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?.let { it.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: starts }
        if (!t.isNullOrBlank() && wanted(t)) {
            val t0 = SystemClock.uptimeMillis()
            repeat(30) {
                val yt = player(c) ?: return@repeat
                if (yt.playbackState?.state != PlaybackState.STATE_PAUSED) yt.transportControls.pause()
                Thread.sleep(100)
            }
            Events.log("同期再生: 開いてすぐ止めた（${t.take(40)}、開いたと分かってから ${SystemClock.uptimeMillis() - t0 - 3000}ms 以内）")
            return t
        }
        Thread.sleep(50)
    }
    return null
}

/** Step 1 of a synchronized start: pause and seek to [ms], so both devices wait at the same frame. */
fun prepare(c: Context, ms: Long): Boolean {
    opening?.join(20_000) // the video sent with "SYNC" may still be loading
    val yt = player(c) ?: return false.also { Events.log("準備: 動画アプリのセッションがない") }
    val was = yt.playbackState
    quiet(1500, PlaybackState.STATE_PAUSED) // what YouTube reports now is our doing
    yt.transportControls.pause()
    yt.transportControls.seekTo(ms)
    Events.log("準備: 一時停止して ${ms}ms へ（それまで 状態 ${was?.state} 位置 ${was?.positionNow()}ms）")
    return true
}

/**
 * Step 2: play() when the shared clock reaches [sharedNs]. Sleeps until 20 ms before (sleep overshot 3 ms on the Pixel, devlog 18), then spins, so the call goes
 * out within microseconds of the target (what YouTube does with it after that is what we measure).
 */
fun playAt(c: Context, sharedNs: Long) = thread(priority = Thread.MAX_PRIORITY) {
    val yt = player(c) ?: return@thread Events.log("開始: 動画アプリのセッションがない").also { SyncBadge.hide() }
    SyncBadge.soon()
    val target = sharedNs - SyncClock.offsetNs // in this device's System.nanoTime
    val wait = target - System.nanoTime() - 20_000_000
    quiet(wait / 1_000_000 + 1500, PlaybackState.STATE_PLAYING)
    if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
    while (System.nanoTime() < target) { /* spin */ }
    val late = System.nanoTime() - target
    yt.transportControls.play()
    val called = System.nanoTime() - target
    SyncBadge.hide()
    Events.log("開始: play() 予定から ${late / 1000} µs 後に呼び、${called / 1000} µs で戻った")
    Thread.sleep(2000)
    yt.playbackState?.let { Events.log("開始2秒後: 状態 ${it.state} 位置 ${it.positionNow()}ms（報告 ${it.position}ms）") }
}

/**
 * Synchronized start led by this device (devlog 18): sync the peer's clock to ours, have both pause at [pos],
 * give YouTube time to buffer there, then both play() at the same shared time. Both must show the same video.
 * Blocking. Returns null when both were started, else what went wrong.
 * ponytail: open loop. The screens still differ by 130-175 ms, varying per run (devlog 18); correcting that needs a way
 * to see which frame is on screen, not found yet.
 */
fun syncPlay(c: Context, peer: String, pos: Long, showClock: Boolean = false, peerName: String = "相手の端末", follow: (() -> Boolean)? = null, waitMs: Int = startWaitMs(c)): String? = runCatching {
    SyncClock.offsetNs = 0 // this device is the reference
    var err: String? = null
    val best = syncPeerClock(peer, show = showClock) { send ->
        val them = send("PREP $pos")
        val me = prepare(c, pos)
        Events.log("同期再生: 準備 相手=$them 自分=$me")
        if (!me || them != "OK") { err = if (!me) "この端末の動画を操作できません" else "相手の動画を操作できません"; return@syncPeerClock }
        // Wait for buffering at the new position, keeping the link busy: after 3 s idle, START took 6 s to
        // reach the Galaxy (Wi-Fi power saving, devlog 18)
        repeat(waitMs / 20) { send("?"); Thread.sleep(20) }
        val at = SyncClock.now() + 1_000_000_000L // far enough ahead for the command to arrive
        val t0 = System.nanoTime()
        Events.log("同期再生: 開始時刻を送る 相手=${send("START $at")} 往復 ${(System.nanoTime() - t0) / 1e6} ms")
        playAt(c, at)
        if (follow != null) followPeer(c, send, peerName, follow)
    }.first()
    Events.log("同期再生: 時計合わせ 往復 ${best.rttNs / 1e6} ms")
    err
}.getOrElse { "相手につながりません（${it.message}）" }

/**
 * How long both wait paused before START (ms). The player is then stopped for this + 1 s. Android puts the audio output
 * on standby after 3 s of silence, and the Galaxy wakes it later than the Pixel: stopped 4 s, the Galaxy's YouTube
 * screen lagged 100-145 ms; stopped 2.5 s, −69 to +62 ms (devlog 54). Disney+ keeps 3 s: it needs the time to load
 * the new position, and 1.5 s made the lag larger (devlog 54).
 */
fun startWaitMs(c: Context) = if (player(c)?.packageName == YOUTUBE) 1500 else 3000

/** Until when (uptimeMillis) YouTube's reports are echoes of our own pause / seek / play, not the user's. */
@Volatile private var quietUntil = 0L
@Volatile private var quietState = 0

/**
 * For the next [ms], YouTube reporting [state] is the echo of our own command, not the user. A report of another state
 * is still the user's: ignoring every report for 1.5 s missed a play pressed right after a seek (devlog 28).
 * ponytail: a seek while paused inside those 1.5 s is still taken for our echo (the pause echo comes at the old
 * position first, so the position cannot tell them apart).
 */
private fun quiet(ms: Long, state: Int) {
    quietState = state; quietUntil = SystemClock.uptimeMillis() + ms; Watch.clear()
}

/**
 * State and position (ms) of the player here at shared time [sharedNs] (devlog 53), for comparing two devices at one
 * instant. YouTube reports its position only when the state changes (devlog 16), so it is projected from the last report.
 * elapsedRealtime and nanoTime differ by a constant while the device is awake.
 */
fun positionAt(c: Context, sharedNs: Long): Pair<Int, Long>? {
    val st = player(c)?.playbackState ?: return null
    val elapsedNs = SystemClock.elapsedRealtimeNanos() + (sharedNs - SyncClock.offsetNs - System.nanoTime())
    val p = if (st.state != PlaybackState.STATE_PLAYING) st.position
        else st.position + ((elapsedNs / 1_000_000 - st.lastPositionUpdateTime) * st.playbackSpeed).toLong()
    return st.state to p
}

/** How far ahead the leader's screen is when both report the same position (ms, devlog 53). Measured per device pair with devlog 17's rig. */
fun calibMs(c: Context) = c.getSharedPreferences("sync", Context.MODE_PRIVATE).getLong("calib_ms", 0)

/**
 * Counts for the log, so how often corrections come can be checked (devlog 53). Every correction is logged as it
 * happens, and a summary line once a minute and at the end: `adb logcat -s OverlayCtl:I | grep 自動補正`.
 */
private class AutoStats {
    private val begin = SystemClock.uptimeMillis()
    private var lastReport = begin
    private val skews = mutableListOf<Pair<Long, Long>>() // (when, e)
    private val fixes = mutableListOf<Pair<Long, String>>() // (when, kind)
    val lastFix get() = fixes.lastOrNull()?.first ?: Long.MIN_VALUE / 2
    fun measured(e: Long) { skews += SystemClock.uptimeMillis() to e }
    fun fixed(kind: String) { fixes += SystemClock.uptimeMillis() to kind }
    fun report(force: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastReport < 60_000 || skews.isEmpty()) return
        lastReport = now
        val s = skews.filter { now - it.first < 60_000 }; val f = fixes.filter { now - it.first < 60_000 }
        fun kinds(l: List<Pair<Long, String>>) = l.groupingBy { it.second }.eachCount().entries.joinToString("・") { "${it.key} ${it.value}" }.ifEmpty { "なし" }
        Events.log("自動補正の集計: 直近1分 測定 ${s.size} 回・補正 ${f.size} 回（${kinds(f)}）・最大ずれ ${s.maxOfOrNull { abs(it.second) } ?: 0}ms ／ " +
            "開始から ${(now - begin) / 60_000} 分 ${(now - begin) / 1000 % 60} 秒で 測定 ${skews.size} 回・補正 ${fixes.size} 回（${kinds(fixes)}）・最大ずれ ${skews.maxOf { abs(it.second) }}ms")
    }
}

/**
 * One round of automatic correction (devlog 52, 53), YouTube only: Disney+'s reported position is off by hundreds of
 * ms (devlog 51). Both positions at one shared instant; e = mine − theirs + [calibMs] (+: this screen ahead).
 * |e| < 50 ms: nothing. 50 ms to 1.5 s: logged only ("止めるはず"). Pausing the device ahead for |e| (devlog 53) helped
 * the screens once, but YouTube's reported position after a pause and play is off by 170-390 ms more than the pause,
 * so the next round "corrected" that and the two swung further apart each time. Beyond 1.5 s: [restart] both from
 * here, after which the reports are right again (devlog 18). At most one correction per 10 s. Returns when to measure next (ms).
 */
private fun autoCorrect(c: Context, send: (String) -> String, s: AutoStats, restart: (Long) -> Unit): Long {
    fun skip(why: String, next: Long) = next.also { Events.log("自動補正: 測らない（$why）") }
    player(c)?.packageName.let { if (it != YOUTUBE) return skip("この端末の動画アプリ: $it", 60_000) }
    val t = SyncClock.now()
    val mine = positionAt(c, t) ?: return skip("この端末の位置がない", 5000)
    val reply = send("POS $t")
    val theirs = reply.split(' ').takeIf { it.size == 2 }?.let { it[0].toInt() to it[1].toLong() } ?: return skip("相手の答え: $reply", 5000)
    if (mine.first != PlaybackState.STATE_PLAYING || theirs.first != PlaybackState.STATE_PLAYING) return skip("再生中でない: この端末 ${mine.first} / 相手 ${theirs.first}", 5000)
    val calib = calibMs(c)
    val e = mine.second - theirs.second + calib
    s.measured(e)
    val since = SystemClock.uptimeMillis() - s.lastFix
    val what = when {
        abs(e) < 50 -> "何もしない"
        since < 10_000 -> "見送り（前の補正から ${since / 1000} 秒）"
        abs(e) < 1500 -> "${if (e > 0) "この端末" else "相手"}を ${abs(e)}ms 止めるはず（記録だけ）".also { s.fixed("止めるはず") }
        else -> "両方止めて合わせ直す".also { s.fixed("合わせ直す"); restart(mine.second) }
    }
    Events.log("自動補正: ずれ ${e}ms（位置の差 ${mine.second - theirs.second}ms + 校正 ${calib}ms）→ $what")
    return if (what.startsWith("何もしない") || what.startsWith("見送り")) 5000 else 3000
}

/**
 * Watches this device's YouTube during a synchronized session for what the user does (devlog 26): pause, play, or a
 * seek (double tap ±10 s, the seek bar), which YouTube reports only as a jump in position. Keeps the state it
 * settles on 400 ms after the last change: dragging the seek bar reports pause, play, then the new position.
 * "END" when another video comes up (autoplay, an ad, the user's choice: devlog 26 leaves those out) or YouTube closes.
 */
object Watch {
    private val main = Handler(Looper.getMainLooper())
    private var yt: MediaController? = null // held here: a MediaController keeps its callbacks only weakly
    private var last: PlaybackState? = null
    private var title: String? = null
    @Volatile private var pending: String? = null
    @Volatile private var quitting = false // "同期を終える" pressed on the control panel (devlog 31)
    private val settle = Runnable {
        pending = yt?.playbackState?.let { "${if (it.state == PlaybackState.STATE_PLAYING) "PLAY" else "PAUSE"} ${it.positionNow()}" }
    }
    private val cb = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(st: PlaybackState?) {
            if (st == null || st.state != PlaybackState.STATE_PLAYING && st.state != PlaybackState.STATE_PAUSED) return
            val prev = last.also { last = st } ?: return
            if (SystemClock.uptimeMillis() < quietUntil && st.state == quietState) return
            if (st.state == prev.state && abs(st.positionNow() - prev.positionNow()) < 1000) return // a repeat
            Events.log("同期中の操作: 状態 ${prev.state}→${st.state} 位置 ${prev.positionNow()}→${st.positionNow()}ms")
            main.removeCallbacks(settle); main.postDelayed(settle, 400)
        }
        override fun onMetadataChanged(m: MediaMetadata?) {
            val t = m?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: return
            if (title != null && t != title) { pending = "END"; Events.log("同期中: 別の動画になった（${t.take(30)}）") }
        }
        override fun onSessionDestroyed() { pending = "END" }
    }

    @AnyThread fun start(c: Context) = main.post {
        stopNow()
        yt = player(c)?.also { it.registerCallback(cb, main); last = it.playbackState; title = it.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) }
        if (yt == null) pending = "END"
    }
    @AnyThread fun stop() = main.post { stopNow() }
    private fun stopNow() { yt?.unregisterCallback(cb); yt = null; last = null; title = null; quitting = false; clear() }
    /** The user's latest action not handed out yet, or null. */
    @AnyThread fun take(): String? = if (quitting) "QUIT".also { quitting = false } else pending?.also { pending = null }
    /** The user ends the session: "QUIT" goes out with the next [take], before anything else. */
    @AnyThread fun quit() { quitting = true }
    @AnyThread fun clear() { main.removeCallbacks(settle); pending = null }
}

/**
 * The leading device's side of a synchronized session after the start (devlog 26), until [keepGoing] turns false,
 * either device shows another video, or the link drops. Whichever device the user operates, this device redoes it on
 * both: a pause pauses both at that position; a play or a seek pauses both there and starts them together again,
 * the same way as the first start. Asks the peer for its user's action every 100 ms, which also keeps the
 * Galaxy's Wi-Fi awake (devlog 18). If both are operated at once, the first one seen here wins.
 * While nobody does anything, the skew is checked every 5 s and corrected ([autoCorrect], devlog 53).
 * ponytail: each restart adds a new 130-175 ms skew like the first start (devlog 18), and freezes the video ~2.5 s.
 */
private fun followPeer(c: Context, send: (String) -> String, peerName: String, keepGoing: () -> Boolean) {
    var why: String? = null // null: a new sync replaced this one, which shows its own card
    runCatching {
        Watch.start(c)
        send("WATCH ${deviceName(c)}") // the peer's control panel shows whom it is synchronized with (devlog 31)
        ControlPanel.syncWith(peerName, send)
        var away = 0L // since when another app is in front here
        val stats = AutoStats()
        var nextMeasure = SystemClock.uptimeMillis() + 3000
        fun restart(p: Long) {
            SyncBadge.show(c, "再生位置を合わせています")
            send("PREP $p 1")
            prepare(c, p)
            repeat(75) { send("?"); Thread.sleep(20) } // let both buffer at p
            val at = SyncClock.now() + 1_000_000_000L
            send("START $at")
            playAt(c, at)
            nextMeasure = SystemClock.uptimeMillis() + 3000 // the reports settle after the start
        }
        while (keepGoing()) {
            Thread.sleep(100)
            // Leaving YouTube ends the session (devlog 29): YouTube itself goes on reporting "playing" after it is
            // closed. Only where HookService sees the front app (the Pixel); 2 s so a passing window does not count.
            away = if (ControlPanel.front.let { it != null && it !in PLAYERS }) away.takeIf { it > 0 } ?: SystemClock.uptimeMillis() else 0
            if (away > 0 && SystemClock.uptimeMillis() - away > 2000) { why = "この端末で動画アプリを閉じました"; break }
            val mine = Watch.take()
            val ev = mine ?: send("EV").takeIf { it != "-" }
            if (ev == null) { // nobody did anything: time to check the skew? (devlog 53)
                if (SystemClock.uptimeMillis() >= nextMeasure) nextMeasure = SystemClock.uptimeMillis() + autoCorrect(c, send, stats, ::restart)
                stats.report()
                continue
            }
            Events.log("同期中: 合わせる $ev")
            if (ev == "QUIT") { why = if (mine != null) "同期を終えました" else "相手が同期を終えました"; break }
            if (ev == "END") { why = if (mine != null) "この端末の動画が終わったか、切り替わりました" else "相手の動画が終わったか、切り替わりました"; break }
            val (kind, p) = ev.split(' ').let { it[0] to it[1].toLong() }
            if (kind == "PLAY") restart(p) else { send("PREP $p 0"); prepare(c, p) }
        }
        stats.report(force = true)
    }.onFailure { why = "相手との接続が切れました"; Events.log("同期中: 相手との接続が切れた（${it.message}）") }
    Watch.stop()
    ControlPanel.syncWith(null, send)
    why?.let { SyncBadge.ended(c, it) }
    Events.log("同期中: おわり（${why ?: "次の同期に替わった"}）")
}
