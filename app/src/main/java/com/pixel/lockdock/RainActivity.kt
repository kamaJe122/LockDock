package com.pixel.lockdock

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 點降雨機率圓環打開的小面板。鎖定畫面上誰都看得到，所以不顯示地點 */
class RainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            LockDockTheme {
                Box(
                    Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { finish() } },
                    contentAlignment = Alignment.BottomCenter,
                ) { RainPanel(onSettings = ::openSettings, onClose = ::finish) }
            }
        }
    }

    /** 設定裡有地點和金鑰，要先解鎖 */
    private fun openSettings() {
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (!keyguard.isKeyguardLocked) return showSettings()
        keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() = showSettings()
        })
    }

    private fun showSettings() {
        startActivity(
            Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_RAIN_SETUP, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        )
        finish()
    }
}

@Composable
internal fun RainPanel(onSettings: () -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val changed by RainForecast.changes.collectAsState()
    var busy by remember { mutableStateOf(false) }
    val rain = remember(changed) { RainForecast.current(context) }
    val problem = remember(changed) { RainForecast.problem(context) }
    val ready = remember(changed) { RainForecast.isReady(context) }

    fun check(force: Boolean) {
        busy = true
        scope.launch {
            withContext(Dispatchers.IO) { RainForecast.update(context, force) }
            busy = false
        }
    }
    LaunchedEffect(Unit) { check(force = false) }

    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)).background(colors.surface)
            .pointerInput(Unit) { detectTapGestures { } } // 點面板裡面不關掉
            .navigationBarsPadding().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            when {
                rain != null -> "☔ ${rain.dayName()}降雨機率 ${rain.percent?.let { "$it%" } ?: "不明"}"
                !ready -> "☔ 還沒設定降雨機率"
                busy -> "☔ 正在查…"
                else -> "☔ 現在沒有降雨機率"
            },
            style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = colors.onSurface,
        )
        if (rain != null) {
            if (rain.more.isNotEmpty()) Text(rain.more, style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
            val time = Instant.ofEpochMilli(rain.at).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm"))
            Text(
                "$time 更新・資料來自 ${rain.source}", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                modifier = if (rain.link.isEmpty()) Modifier else Modifier.clickable { openPage(context, rain.link) },
            )
        } else if (!ready) {
            Text("填上地點、貼上免費的 Google 地圖金鑰就能用。", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        if (problem.isNotEmpty()) Text(problem, style = MaterialTheme.typography.bodyMedium, color = colors.error)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (ready) {
                Button(onClick = { check(force = true) }, enabled = !busy) { Text(if (busy) "正在查…" else "重新查") }
                OutlinedButton(onClick = onSettings) { Text("設定") }
            } else {
                Button(onClick = onSettings) { Text("去設定") }
            }
            TextButton(onClick = onClose) { Text("關閉") }
        }
    }
}

@Composable
internal fun RainSetupDialog(onClose: () -> Unit) = AlertDialog(
    onDismissRequest = onClose,
    title = { Text("☔ 降雨機率環", fontWeight = FontWeight.Bold) },
    text = { RainSetupForm() },
    confirmButton = { TextButton(onClick = onClose) { Text("關閉") } },
)

/** 填地點、貼金鑰，馬上查一次確認能用 */
@Composable
internal fun RainSetupForm() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var place by remember { mutableStateOf(RainForecast.place(context)) }
    var key by remember { mutableStateOf(RainForecast.key(context)) }
    var hasKey by remember { mutableStateOf(key.isNotEmpty()) }
    var said by remember { mutableStateOf(if (RainForecast.isReady(context)) RainForecast.usage(context) else "") }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val removing = hasKey && key.isBlank()

    fun save() {
        RainForecast.setUp(context, place, key)
        hasKey = key.isNotBlank()
        failed = false
        if (!hasKey) {
            said = "已移除金鑰"
            return
        }
        busy = true
        said = "正在查…"
        scope.launch {
            withContext(Dispatchers.IO) { RainForecast.update(context, force = true) }
            busy = false
            val rain = RainForecast.current(context)
            failed = rain == null
            said = if (rain == null) {
                RainForecast.problem(context).ifEmpty { "查不到，請再試一次。" }
            } else {
                val percent = "${rain.dayName()}降雨機率 ${rain.percent?.let { "$it%" } ?: "不明"}"
                "✅ " + listOf(percent, rain.more).filter { it.isNotEmpty() }.joinToString("・") +
                    "\n資料來自 ${rain.source}\n" + RainForecast.usage(context)
            }
        }
    }

    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = place, onValueChange = { place = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text("哪裡的天氣（例：台中市西屯區）") },
        )
        OutlinedButton(onClick = { openPage(context, RainForecast.KEY_PAGE) }, modifier = Modifier.fillMaxWidth()) { Text("🌐 取得免費金鑰（不用信用卡）") }
        OutlinedTextField(
            value = key, onValueChange = { key = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text("貼上金鑰（Maps Demo Key）") },
        )
        Button(
            onClick = ::save, modifier = Modifier.fillMaxWidth(),
            enabled = !busy && (removing || key.isNotBlank() && place.isNotBlank()),
        ) { Text(if (removing) "移除金鑰" else "儲存並查一次") }
        if (said.isNotEmpty()) {
            Text(
                said, style = MaterialTheme.typography.bodyMedium,
                color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
        }
        Text(
            "大約每 2 小時把這個地點送給 Google 查一次，晚上 8 點後改看明天。金鑰只存在這支手機，不進雲端備份。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun openPage(context: Context, url: String) {
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure {
        Toast.makeText(context.applicationContext, "沒有可以開網頁的 App", Toast.LENGTH_LONG).show()
    }
}
