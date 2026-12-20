package dev.overlaycontroller

import android.Manifest
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.net.Inet4Address

/** Settings and event log. The real work happens in ShareActivity (sender) and ReceiverService (receiver). */
class MainActivity : ComponentActivity() {
    private val resumed = mutableIntStateOf(0) // bumps on return from Settings, so the permission chips re-read

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        setContent { AppTheme { Screen() } }
    }

    override fun onResume() {
        super.onResume()
        resumed.intValue++
    }

    @Composable
    private fun Screen() {
        resumed.intValue
        val log by Events.lines.collectAsState()
        val receiving by ReceiverService.running.collectAsState()
        var manual by remember { mutableStateOf(ShareActivity.manualHost(this)) }
        Box(Modifier.fillMaxSize().background(UiPage), Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 720.dp).fillMaxWidth().verticalScroll(rememberScrollState()).safeDrawingPadding().padding(24.dp),
                Arrangement.spacedBy(16.dp),
            ) {
                Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Logo(52.dp)
                    Spacer(Modifier.width(16.dp))
                    Column {
                        Text("Overlay Controller", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = UiInk)
                        Text("${deviceName(this@MainActivity).displayName()} · ${myAddress()}:$PORT", fontSize = 14.sp, color = UiMuted)
                    }
                }
                Section("受信") {
                    ItemRow(
                        R.drawable.ic_tv, if (receiving) "受信中" else "停止中", "ほかの端末から送られた動画をこの端末で開きます",
                        { toggleReceiver(!receiving) },
                    ) {
                        Switch(
                            receiving, ::toggleReceiver,
                            colors = SwitchDefaults.colors(checkedTrackColor = UiBlue, uncheckedBorderColor = UiLine, uncheckedTrackColor = UiLine, uncheckedThumbColor = Color.White),
                        )
                    }
                }
                Section("許可") {
                    Permission("他のアプリの上に表示", "選ぶ画面と操作バーを出すのに使います", Settings.canDrawOverlays(this@MainActivity)) {
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    }
                    HorizontalDivider(color = UiLine)
                    Permission("通知へのアクセス", "再生中の動画を操作するのに使います", enabledIn("enabled_notification_listeners")) {
                        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    }
                    if (resources.getBoolean(R.bool.hook_supported)) {
                        HorizontalDivider(color = UiLine)
                        Permission("ユーザー補助", "番組を選んだタップを受け取るのに使います", enabledIn(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)) {
                            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        }
                    }
                }
                Section("手動の送信先") {
                    // NSD multicast does not cross the emulator's NAT, so a manually entered address is the fallback.
                    OutlinedTextField(
                        manual, { manual = it; ShareActivity.setManualHost(this@MainActivity, it) }, Modifier.fillMaxWidth(),
                        placeholder = { Text("例: 192.168.1.10") },
                        supportingText = { Text("同じネットワークで端末が見つからないときに使います") },
                        singleLine = true, shape = RoundedCornerShape(14.dp),
                    )
                }
                Section("ログ") {
                    if (log.isEmpty()) Text("まだありません", fontSize = 14.sp, color = UiMuted)
                    log.forEach { line ->
                        Row {
                            Text(line.take(12), fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = UiMuted)
                            Spacer(Modifier.width(12.dp))
                            Text(line.drop(13), fontSize = 13.sp, color = UiInk)
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun Permission(title: String, sub: String, granted: Boolean, open: () -> Unit) =
        ItemRow(null, title, sub, open) { StatusChip(granted, "許可済み", "未許可") }

    private fun toggleReceiver(on: Boolean) {
        val i = Intent(this, ReceiverService::class.java)
        if (on) startForegroundService(i) else stopService(i)
    }

    /** Whether one of this app's components is listed in a secure setting such as the enabled accessibility services. */
    private fun enabledIn(key: String) = Settings.Secure.getString(contentResolver, key).orEmpty().contains("$packageName/")

    private fun myAddress(): String {
        val cm = getSystemService(ConnectivityManager::class.java)
        return cm.getLinkProperties(cm.activeNetwork)?.linkAddresses
            ?.map { it.address }?.firstOrNull { it is Inet4Address }?.hostAddress ?: "不明"
    }
}
