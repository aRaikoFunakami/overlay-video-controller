package dev.overlaycontroller

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.net.ServerSocket
import kotlin.concurrent.thread

/** Stage 1 receiver: listens on the LAN, advertises itself over NSD, and opens received links. */
class ReceiverService : Service() {
    private lateinit var server: ServerSocket
    private val nsd by lazy { getSystemService(NsdManager::class.java) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val main = Handler(Looper.getMainLooper())
    private val slots = java.util.concurrent.Semaphore(4)
    private val session = java.util.concurrent.atomic.AtomicBoolean(false)
    private val clock by lazy { ClockOverlay(this) }
    // Debug entry for the devlog (devlog 17), only from adb shell (DUMP):
    //   am broadcast -a dev.overlaycontroller.CLOCK_SYNC --es peer 192.168.1.6   sync the peer to this clock, show time
    //   am broadcast -a dev.overlaycontroller.CLOCK_HIDE
    //   am broadcast -a dev.overlaycontroller.SYNC_PLAY --es peer 192.168.1.6 --ei pos 30000 [--ez follow true]   synchronized start
    //   am broadcast -a dev.overlaycontroller.SYNC_CALIB --el ms 150   leader's screen lead when positions agree (devlog 53)
    //   am broadcast -a dev.overlaycontroller.MEDIA_PROBE --es pkg <package> --es cmd pause|play|stop|seek|key [--el ms 60000 (key: key code)]
    //     sends one transport control to that app's session, as this app would, and logs the state (devlog 35)
    private val debug = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == "dev.overlaycontroller.CLOCK_HIDE") return clock.hide()
            if (i.action == "dev.overlaycontroller.MEDIA_PROBE") return probe(i.getStringExtra("pkg").orEmpty(), i.getStringExtra("cmd"), i.getLongExtra("ms", 0))
            if (i.action == "dev.overlaycontroller.SYNC_CALIB") return i.getLongExtra("ms", 0).let { ms ->
                getSharedPreferences("sync", MODE_PRIVATE).edit().putLong("calib_ms", ms).apply(); Events.log("自動補正: 校正値を ${ms}ms にした")
            }
            val peer = i.getStringExtra("peer") ?: return
            if (i.action == "dev.overlaycontroller.SYNC_PLAY") {
                clock.show()
                val pos = i.getIntExtra("pos", 30_000).toLong()
                val gen = ++syncGen // "--ez follow true": the session goes on, with automatic correction (devlog 53)
                val follow: (() -> Boolean)? = if (i.getBooleanExtra("follow", false)) ({ gen == syncGen }) else null
                thread { syncPlay(this@ReceiverService, peer, pos, showClock = true, follow = follow, waitMs = i.getIntExtra("wait", startWaitMs(this@ReceiverService)))?.let { Events.log("同期再生 失敗: $it") } }
                return
            }
            SyncClock.offsetNs = 0 // this device is the reference
            clock.show()
            thread {
                val r = runCatching { syncPeerClock(peer, show = true) }
                r.onFailure { Events.log("時計合わせ失敗 $peer: ${it.message}") }
                r.onSuccess { s ->
                    val best = s.first()
                    val top = s.take(10).map { it.offsetNs }
                    Events.log("時計合わせ to $peer: 差 ${best.offsetNs / 1e6} ms, 往復 最短 ${best.rttNs / 1e6} / 中央 ${s[s.size / 2].rttNs / 1e6} ms, " +
                        "速い10回の差のばらつき ${(top.max() - top.min()) / 1e6} ms")
                }
            }
        }
    }
    private val registration = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(info: NsdServiceInfo) = Events.log("NSD 登録: ${info.serviceName}")
        override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) = Events.log("NSD 登録失敗: $code")
        override fun onServiceUnregistered(info: NsdServiceInfo) {}
        override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {}
    }

    override fun onCreate() {
        super.onCreate()
        running.value = true
        notifications.createNotificationChannel(NotificationChannel(CH_STATUS, "受信待ち", NotificationManager.IMPORTANCE_LOW))
        notifications.createNotificationChannel(NotificationChannel(CH_LINK, "受信したリンク", NotificationManager.IMPORTANCE_HIGH))
        Notification.Builder(this, CH_STATUS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("別の端末からの再生を待っています")
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .build().let { n ->
                if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                else startForeground(1, n)
            }

        server = ServerSocket(PORT)
        nsd.registerService(NsdServiceInfo().apply {
            serviceName = deviceName(this@ReceiverService)
            serviceType = SERVICE_TYPE
            port = PORT
        }, NsdManager.PROTOCOL_DNS_SD, registration)
        thread(name = "receiver") { acceptLoop() }
        val filter = IntentFilter("dev.overlaycontroller.CLOCK_SYNC").apply {
            addAction("dev.overlaycontroller.CLOCK_HIDE"); addAction("dev.overlaycontroller.SYNC_PLAY"); addAction("dev.overlaycontroller.MEDIA_PROBE"); addAction("dev.overlaycontroller.SYNC_CALIB")
        }
        ContextCompat.registerReceiver(this, debug, filter, "android.permission.DUMP", null, ContextCompat.RECEIVER_EXPORTED)
        Events.log("受信を開始: ポート $PORT")
    }

    private fun acceptLoop() {
        while (!server.isClosed) {
            val socket = runCatching { server.accept() }.getOrNull() ?: break
            // Its own thread: a synchronized session holds its connection for the whole video (devlog 26).
            // At most 4 at once, so a flood of connections cannot pile up threads.
            if (!slots.tryAcquire()) { runCatching { socket.close() }; continue }
            thread { try { socket.use { s ->
                s.soTimeout = 3000
                s.tcpNoDelay = true
                val inp = s.getInputStream().bufferedReader()
                val raw = runCatching { inp.readLine() }.getOrNull().orEmpty()
                if (raw == "CLOCK" || raw == "CLOCK SHOW") { // clock sync, then synchronized start commands (devlog 17, 18)
                    // One session at a time: a second one must not take over or stop the first one's Watch (devlog 26)
                    if (!session.compareAndSet(false, true)) return@use Events.log("時計合わせ: 別のセッション中なので断った")
                    Events.log("時計合わせ from ${s.inetAddress.hostAddress}")
                    if (raw == "CLOCK SHOW") main.post { clock.show() }
                    s.soTimeout = 15_000
                    try { runCatching { answerClock(this, inp, s.getOutputStream()) } } finally { session.set(false) }
                    // ponytail: any LAN peer can hold the one session (no pairing, devlog 18); pairing if this leaves the prototype
                    return@use
                }
                if (raw == "READY") return@use s.getOutputStream().write("${if (opened != null) 1 else 0}\n".toByteArray()) // devlog 41
                val link = cleanLink(raw)
                Events.log("受信 from ${s.inetAddress.hostAddress}: ${raw.take(200)} → ${link ?: "拒否"}")
                if (link != null && raw.startsWith("SYNC ")) opened = null // before the answer
                // (devlog 49): READY right after OK must not see the last sync's video. With a remembered link the sender
                // asked at once and got "1" from before; opening takes the Galaxy ~0.4 s and its start then timed out.
                s.getOutputStream().write("${if (link != null) "OK" else "REJECTED"}\n".toByteArray())
                if (link == null) return@use
                val before = playingTitle(this)
                open(link)
                // "SYNC <link>": a synchronized start follows; stop the video as soon as it opens (devlog 21)
                if (raw.startsWith("SYNC ")) {
                    val arg = raw.split(' ', limit = 3).getOrNull(2)?.takeIf { it.isNotBlank() }
                    // Disney+ opens the title page only (devlog 41): press what the sender says ("シーズン1、第5話" / "PLAY",
                    // devlog 43), else (a share-menu start, or no accessibility service here) the user presses play
                    val byHand = link.startsWith("https://www.disneyplus.com/")
                    val label = arg.takeUnless { byHand }
                    // Anyone on the LAN can send this (no pairing yet), so accept only these two forms: the press can then
                    // only be Disney+'s play button or an episode row (devlog 43)
                    val press = arg?.takeIf { byHand && PRESSABLE.matches(it) }
                    SyncBadge.show(this, if (byHand && press == null) "「再生」を押すと、ほかの端末と同時に始まります" else "ほかの端末と再生を合わせています")
                    if (press != null) thread {
                        if (!pressOnTitlePage(press)) SyncBadge.show(this, "「再生」を押すと、ほかの端末と同時に始まります")
                    }
                    opened = null
                    syncApp = if (byHand) DISNEY else YOUTUBE
                    opening = thread {
                        opened = if (byHand) pauseOnOpen(this, 120_000, DISNEY) else pauseOnOpen(this) { if (label != null) label.squash().contains(it.squash()) else it != before }
                        if (opened == null) SyncBadge.hide() else if (byHand) SyncBadge.show(this, "ほかの端末を待っています")
                    }
                }
            } } finally { slots.release() } }
        }
    }

    /** YouTube opens in full screen ("force_fullscreen": devlog 24 for synchronized playback, devlog 25 for every send). */
    private fun open(link: String) {
        val view = videoIntent(link)
        val uri = view.data!!
        val power = getSystemService(PowerManager::class.java)
        Events.log("起動を試行: 画面${if (power.isInteractive) "オン" else "オフ"} / 重ね表示許可=${Settings.canDrawOverlays(this)}")
        // Android 10+ silently drops activity starts from the background unless an exemption applies.
        // The result is not reported back to us; check logcat for "Background activity launch blocked".
        // Disney+ links are not verified app links before Android 12 (the Galaxy asked Disney+ or Chrome, devlog 41)
        if (uri.host == "www.disneyplus.com") runCatching { startActivity(Intent(view).setPackage(DISNEY)) }.onFailure { startActivity(view) }
        else startActivity(view)
        if (Build.VERSION.SDK_INT < 29) return // no background launch limits before Android 10: the start above works
        // Fallback the user can always use: a notification that opens the link on tap.
        notifications.notify(link.hashCode(), Notification.Builder(this, CH_LINK)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("タップして再生")
            .setContentText(link)
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(this, link.hashCode(), view, PendingIntent.FLAG_IMMUTABLE))
            .build())
    }


    override fun onDestroy() {
        runCatching { nsd.unregisterService(registration) }
        server.close()
        unregisterReceiver(debug)
        clock.hide()
        Events.log("受信を停止")
        running.value = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Investigation only (devlog 35): what another app's media sessions report and do with one command. */
    private fun probe(pkg: String, cmd: String?, ms: Long) {
        val all = runCatching {
            getSystemService(android.media.session.MediaSessionManager::class.java)
                .getActiveSessions(android.content.ComponentName(this, MediaAccess::class.java)).filter { it.packageName == pkg }
        }.getOrDefault(emptyList())
        if (all.isEmpty()) return Events.log("調査: $pkg のセッションがない")
        fun show(tag: String) = all.forEachIndexed { n, m ->
            val st = m.playbackState
            Events.log("調査 $pkg #$n $tag: 状態 ${st?.state} 位置 ${st?.position}（今の推定 ${st?.positionNow()}、" +
                "${st?.let { android.os.SystemClock.elapsedRealtime() - it.lastPositionUpdateTime }}ms 前の報告） 速度 ${st?.playbackSpeed} " +
                "actions ${st?.actions} 長さ ${m.metadata?.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION)} " +
                "題名 ${m.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE)}")
        }
        show("前")
        // Everything a session tells about its item, to find the video's link without opening menus (devlog 46)
        if (cmd == "meta") all.forEachIndexed { n, m ->
            val md = m.metadata
            Events.log("調査 $pkg #$n メタデータ: ${md?.keySet()?.joinToString { k -> "$k=${(md.getText(k) ?: md.getLong(k)).toString().take(80)}" }}")
            Events.log("調査 $pkg #$n extras=${m.extras?.keySet()?.joinToString { k -> "$k=${m.extras?.get(k)}" }} queue=${m.queue?.size} " +
                "queueTitle=${m.queueTitle} item=${m.playbackState?.activeQueueItemId} sessionActivity=${m.sessionActivity}")
            m.queue?.take(3)?.forEach { q -> Events.log("調査 $pkg #$n queue: ${q.queueId} ${q.description.mediaId} ${q.description.mediaUri} ${q.description.title}") }
            Events.log("調査 $pkg #$n description: id=${md?.description?.mediaId} uri=${md?.description?.mediaUri} extras=${md?.description?.extras?.keySet()}")
        }
        // "ticks" (devlog 51): Disney+'s player cannot be captured (black, devlog 40), so time its own clock instead: for
        // [ms] ms, read the player's time text every 5 ms and log the shared-clock time (SyncClock) of each change, with
        // the session's position at that moment. The same second turning over on two devices gives their skew.
        if (cmd == "ticks") return run {
            val s = presser ?: return Events.log("調査: ユーザー補助のサービスがない")
            thread {
                val until = android.os.SystemClock.uptimeMillis() + ms
                var last: String? = null
                var nextClick = 0L
                while (android.os.SystemClock.uptimeMillis() < until) {
                    val root = s.windows.firstNotNullOfOrNull { w -> w.root?.takeIf { it.packageName == pkg } }
                    val text = root?.findAccessibilityNodeInfosByViewId("$pkg:id/currentTimeTextView")?.firstOrNull()?.text?.toString()
                    val at = SyncClock.now() / 1_000_000
                    // The time shows only with the controls: bring them up with a click on the player, at most every 1 s
                    if (text == null && android.os.SystemClock.uptimeMillis() > nextClick) {
                        nextClick = android.os.SystemClock.uptimeMillis() + 1000
                        listOf("playerChrome", "playbackRoot", "videoView").firstNotNullOfOrNull { id ->
                            root?.findAccessibilityNodeInfosByViewId("$pkg:id/$id")?.firstOrNull()?.takeIf { it.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) }?.let { id }
                        }.let { Events.log("表示の時刻: 操作を出す（$it）") }
                    }
                    if (text != last) { Events.log("表示の時刻: ${last ?: "-"} → $text 共有時刻 $at ms セッション ${all.first().playbackState?.positionNow()}"); last = text }
                    Thread.sleep(5)
                }
                Events.log("表示の時刻: おわり")
            }
        }
        val t = all.first().transportControls // the first one is what this app's panel would pick
        when (cmd) {
            "pause" -> t.pause()
            "play" -> t.play()
            "stop" -> t.stop()
            "seek" -> t.seekTo(ms)
            "key" -> listOf(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP)
                .forEach { all.first().dispatchMediaButtonEvent(android.view.KeyEvent(it, ms.toInt())) } // ms = key code
            else -> return
        }
        Events.log("調査 $pkg #0 に $cmd ${if (cmd == "seek") ms else ""}")
        android.os.Handler(mainLooper).postDelayed({ show("$cmd の 1.5 秒後") }, 1500)
    }

    // devlog 37 also connected with media3's own MediaController (androidx.media3:media3-session): Prime Video's
    // player offers other apps only PLAY_PAUSE and RELEASE. That probe was removed with the library (+18 MB).

    companion object {
        /** For the main screen's switch. */
        val running = kotlinx.coroutines.flow.MutableStateFlow(false)
        private const val CH_STATUS = "status"
        private const val CH_LINK = "link"
    }
}

private val PRESSABLE = Regex("^(PLAY|シーズン\\d+、第\\d+話)$")

/**
 * The intent that opens [link], YouTube in full screen ("force_fullscreen": devlog 24, 25, and "この端末で再生", devlog 47).
 * YouTube ignores a VIEW intent equal to the last one it got, even after it has moved on to another video (autoplay,
 * a tap): "delivered to currently running top-most instance" and nothing changes (devlog 13). A throwaway parameter
 * makes every one a new intent; YouTube ignores unknown parameters.
 */
fun videoIntent(link: String): Intent {
    val yt = Uri.parse(link).host?.contains("youtube") == true
    val uri = Uri.parse(link).let { u -> if (yt) u.buildUpon().appendQueryParameter("oc", "${System.currentTimeMillis()}").build() else u }
    return Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).apply { if (yt) putExtra("force_fullscreen", true) }
}
