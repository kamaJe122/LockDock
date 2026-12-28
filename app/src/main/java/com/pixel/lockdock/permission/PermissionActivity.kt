package com.pixel.lockdock.permission

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.pixel.lockdock.LockDockTheme

/** 還沒開的權限一次列出來，每一項都有「開啟」（清單和規則見 [AppPermissions]）。 */
class PermissionActivity : ComponentActivity() {
    private var items by mutableStateOf<List<AppPermissions.Item>?>(null)
    private var asked: String? = null
    private var askedAt = 0L

    private val request = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val key = asked
        asked = null
        // 拒絕過兩次之後，手機不再跳視窗、馬上回答「不允許」，這時只能到設定頁開
        val silent = result.isNotEmpty() && SystemClock.elapsedRealtime() - askedAt <= 500
        refresh { list -> if (silent) list.firstOrNull { it.key == key && !it.on }?.let(::openSettings) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        AppPermissions.markSeen(this)
        setContent {
            LockDockTheme {
                Box(
                    Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { finish() } }.statusBarsPadding(),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    items?.let { list ->
                        PermissionPanel(list, onAllow = ::allow, onClose = ::finish) {
                            AppPermissions.setIgnored(this@PermissionActivity, it.key, true)
                            refresh()
                        }
                    }
                }
            }
        }
    }

    /** 從系統設定頁回來時重新檢查 */
    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh(then: (List<AppPermissions.Item>) -> Unit = {}) {
        val list = AppPermissions.all(this)
        items = list
        then(list)
    }

    private fun allow(item: AppPermissions.Item) {
        AppPermissions.setIgnored(this, item.key, false)
        if (item.ask.isEmpty()) return openSettings(item)
        if (asked != null) return // 手機還在問
        asked = item.key
        askedAt = SystemClock.elapsedRealtime()
        request.launch(item.ask.toTypedArray())
    }

    private fun openSettings(item: AppPermissions.Item) {
        runCatching { startActivity(item.settings) }.onFailure {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }
}

/** 沒開的在上面，開好的只列名稱。 */
@Composable
private fun PermissionPanel(
    items: List<AppPermissions.Item>,
    onAllow: (AppPermissions.Item) -> Unit,
    onClose: () -> Unit,
    onIgnore: (AppPermissions.Item) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val (on, off) = items.partition { it.on }
    val wanted = off.count { !it.ignored }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)).background(colors.surface)
            .pointerInput(Unit) { detectTapGestures { } } // 點面板裡面不關掉
            .verticalScroll(rememberScrollState()).navigationBarsPadding().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            when {
                wanted > 0 -> "🔐 有 $wanted 個權限要開啟"
                off.isEmpty() -> "✅ 權限都開好了"
                else -> "✅ 需要的權限都開好了"
            },
            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = colors.onSurface,
        )
        if (wanted > 0) {
            Text("每次更新後會檢查一次。打開開關後返回，這裡會自動更新。", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        off.forEach { item ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(item.title, style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
                    Text(item.why, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    if (item.ignored) {
                        Text("以後不提醒這一項", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    } else {
                        TextButton(onClick = { onIgnore(item) }, contentPadding = PaddingValues(0.dp)) { Text("我不需要，以後不用提醒") }
                    }
                }
                Button(onClick = { onAllow(item) }, modifier = Modifier.semantics { contentDescription = "開啟：${item.title}" }) { Text("開啟") }
            }
        }
        if (on.isNotEmpty()) {
            Text("已開啟：${on.joinToString("、") { it.title }}", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        OutlinedButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text(if (wanted > 0) "稍後再說" else "完成") }
    }
}
