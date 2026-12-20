package dev.overlaycontroller

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.concurrent.thread

/** Stage 1 sender: receives a link from a streaming app's share sheet and asks where to play it. */
class ShareActivity : ComponentActivity() {
    private val devices = mutableStateListOf<Pair<String, String>>() // name to host
    private val status = mutableStateOf("")
    private val together = mutableStateOf(true) // synchronized playback (Disney+ only here, devlog 41), on by default (devlog 47)
    private var stopDiscovery = {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val shared = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        val link = cleanLink(shared)
        Events.log("共有を受信: ${shared.take(200)} → ${link ?: "対象外"}")
        stopDiscovery = discoverReceivers(this) { name, host -> if (devices.none { it.second == host }) devices += name to host }
        val manual = manualHost(this)

        window.setBackgroundDrawableResource(android.R.color.transparent) // the card below draws its own rounded white
        setContent {
            AppTheme {
                Column(
                    Modifier.widthIn(min = 360.dp, max = 460.dp).clip(RoundedCornerShape(28.dp)).background(Color.White).padding(28.dp),
                    Arrangement.spacedBy(14.dp),
                ) {
                    if (link == null) {
                        Text("対応していないリンクです", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = UiInk)
                        Text(shared, fontSize = 13.sp, color = UiMuted, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        return@Column
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Logo(44.dp)
                        Spacer(Modifier.width(14.dp))
                        Column {
                            Text("どこで再生しますか？", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = UiInk)
                            Text(link, fontSize = 13.sp, color = UiMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    AccentButton("この端末で再生", R.drawable.ic_play) { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link))); finish() }
                    if (link.startsWith("https://www.disneyplus.com/")) Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("同期再生", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = UiInk)
                            Text("両方の端末で「再生」を押すと、同時に始まります", fontSize = 13.sp, color = UiMuted)
                        }
                        Switch(together.value, { together.value = it }, colors = SwitchDefaults.colors(checkedTrackColor = UiBlue, uncheckedTrackColor = UiLine, uncheckedThumbColor = UiMuted, uncheckedBorderColor = UiMuted))
                    }
                    Text("ほかの端末", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = UiMuted, letterSpacing = 0.5.sp)
                    devices.forEach { (name, host) -> ItemRow(R.drawable.ic_tv, name, host, { send(host, link) }) { Go() } }
                    if (manual.isNotBlank()) ItemRow(R.drawable.ic_tv, manual, "手動で指定した送信先", { send(manual, link) }) { Go() }
                    if (devices.isEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(16.dp), UiBlue, strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text("同じネットワークの端末を探しています…", fontSize = 14.sp, color = UiMuted)
                    }
                    if (status.value.isNotEmpty()) Text(status.value, fontSize = 14.sp, color = if (status.value.startsWith("失敗")) Color(0xFFDC2626) else UiBlue)
                }
            }
        }
    }

    @Composable
    private fun Go() = Text("›", fontSize = 26.sp, color = UiMuted)

    private fun send(host: String, link: String) {
        status.value = "$host に送信中…"
        thread {
            val sync = together.value && link.startsWith("https://www.disneyplus.com/") // the switch shows for Disney+ only
            val answer = sendLink(host, if (sync) "SYNC $link" else link)
            Events.log("送信 to $host: $link${if (sync) "（同期再生）" else ""} → $answer")
            runOnUiThread {
                if (answer != "OK") return@runOnUiThread run { status.value = "失敗: $answer" }
                if (sync) { // open it here too; the badge then asks for play on both devices
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).setPackage(DISNEY)) }
                    startByHand(applicationContext, host, devices.firstOrNull { it.second == host }?.first ?: host)
                }
                finish()
            }
        }
    }

    override fun onDestroy() {
        stopDiscovery()
        super.onDestroy()
    }

    companion object {
        fun manualHost(c: Context): String = c.getSharedPreferences("p", MODE_PRIVATE).getString("manual", "").orEmpty()
        fun setManualHost(c: Context, v: String) = c.getSharedPreferences("p", MODE_PRIVATE).edit().putString("manual", v.trim()).apply()
    }
}
