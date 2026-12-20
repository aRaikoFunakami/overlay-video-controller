package dev.overlaycontroller

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Wire protocol: sender writes one line (the link), receiver answers one line ("OK" or "REJECTED").
// ponytail: plaintext, no pairing; anyone on the LAN can send. cleanLink() on the receiver is the only guard. Pairing comes after stage 4.
const val PORT = 47300
const val SERVICE_TYPE = "_overlayctl._tcp."

/** Sends [link] to [host]; returns the receiver's answer or the error. Blocking: call off the main thread. */
fun sendLink(host: String, link: String): String = runCatching {
    connectRetry(host).use { s -> // the first connect to the Galaxy sometimes times out (devlog 17, 21)
        s.soTimeout = 3000
        s.getOutputStream().write("$link\n".toByteArray())
        s.getInputStream().bufferedReader().readLine() ?: "no answer"
    }
}.getOrElse { "error: ${it.message}" }

/**
 * Looks for receivers on the LAN and calls [found] on the main thread with each one's name and host. Returns stop.
 * Skips this device's own receiver: a receiver that resolves to one of our addresses (devlog 34).
 */
fun discoverReceivers(c: Context, found: (name: String, host: String) -> Unit): () -> Unit {
    val nsd = c.getSystemService(NsdManager::class.java)
    val main = Handler(Looper.getMainLooper())
    // resolveService takes one request at a time: a second one fails with FAILURE_ALREADY_ACTIVE (3) and that
    // device never showed (devlog 34). So resolve one by one, on the main thread, and retry 3 after a moment.
    // ponytail: retries 3 until stopped; registerServiceInfoCallback (API 34) would avoid the queue on newer devices.
    val queue = ArrayDeque<NsdServiceInfo>()
    var busy = false
    var stopped = false
    fun next() {
        if (busy || stopped) return
        val info = queue.removeFirstOrNull() ?: return
        busy = true
        @Suppress("DEPRECATION") // registerServiceInfoCallback needs API 34
        nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onServiceResolved(r: NsdServiceInfo) {
                main.post {
                    busy = false
                    val addr = r.host
                    val host = addr?.hostAddress
                    if (!stopped && host != null && addr !in ownAddresses()) found(r.serviceName, host)
                    next()
                }
            }
            override fun onResolveFailed(i: NsdServiceInfo, code: Int) {
                main.post {
                    busy = false
                    if (code == NsdManager.FAILURE_ALREADY_ACTIVE) {
                        queue.addLast(i)
                        main.postDelayed({ next() }, 300)
                    } else {
                        Events.log("解決失敗 ${i.serviceName}: $code")
                        next()
                    }
                }
            }
        })
    }
    val listener = object : NsdManager.DiscoveryListener {
        override fun onServiceFound(info: NsdServiceInfo) {
            main.post { queue.addLast(info); next() }
        }
        override fun onServiceLost(info: NsdServiceInfo) {}
        override fun onDiscoveryStarted(type: String) {}
        override fun onDiscoveryStopped(type: String) {}
        override fun onStartDiscoveryFailed(type: String, code: Int) = Events.log("探索失敗: $code")
        override fun onStopDiscoveryFailed(type: String, code: Int) {}
    }
    nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
    return {
        main.post { stopped = true; queue.clear() }
        runCatching { nsd.stopServiceDiscovery(listener) }
    }
}

private fun ownAddresses() = runCatching {
    NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }.toSet()
}.getOrDefault(emptySet())

/** In-app event log shown on the main screen, mirrored to logcat (tag OverlayCtl) for the devlog. */
object Events {
    val lines = MutableStateFlow(listOf<String>())
    private val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun log(msg: String) {
        Log.i("OverlayCtl", msg)
        lines.value = (listOf("${time.format(Date())} $msg") + lines.value).take(100)
    }
}

/** This device's name as the user set it ("Pixel Tablet"), shown to the other devices. */
fun deviceName(c: Context): String = Settings.Global.getString(c.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL

/**
 * A device name from the LAN made safe to show: no control or format characters (bidi overrides could flip how the
 * text reads), at most 32 characters (devlog 31).
 */
fun String.displayName() = filter { !it.isISOControl() && Character.getType(it) != Character.FORMAT.toInt() }.trim().take(32)
