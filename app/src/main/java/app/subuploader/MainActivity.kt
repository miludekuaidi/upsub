package app.subuploader

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

private data class SubscriptionPreview(
    val title: String,
    val host: String,
    val used: String = "尚未查询流量",
    val remaining: String = "剩余：—",
    val uploadedAt: String = "尚未上传",
    val percent: Float = 0f
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { SubscriptionUploaderApp() }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SubscriptionUploaderApp() {
    val subscriptions = remember {
        mutableStateListOf(
            SubscriptionPreview("示例订阅", "example.com", "203.43 GB / 1000.00 GB", "剩余：796.57 GB", "2026年12月18日 19:34:26", .2034f)
        )
    }
    var cfAddress by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var uaList by remember { mutableStateOf("mihomo\nclash-verge/v2.3.5\nclash.meta") }
    var mode by remember { mutableStateOf("手机订阅") }
    var status by remember { mutableStateOf("填写CF地址并登录后开始管理订阅") }

    MaterialTheme(colorScheme = darkColors()) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.CloudUpload, contentDescription = null)
                            Text(" 订阅上传助手", fontWeight = FontWeight.Bold)
                        }
                    }
                )
            }
        ) { padding ->
            LazyColumn(
                modifier = Modifier.fillMaxSize().background(Color(0xFF0B1220)).padding(padding),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF172235))) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("使用手机当前网络拉取并上传CF", color = Color(0xFFB4BDCA))
                            OutlinedTextField(cfAddress, { cfAddress = it }, Modifier.fillMaxWidth(), label = { Text("CF管理地址") }, singleLine = true)
                            OutlinedTextField(username, { username = it }, Modifier.fillMaxWidth(), label = { Text("用户名") }, singleLine = true)
                            OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth(), label = { Text("密码") }, singleLine = true)
                            OutlinedTextField(uaList, { uaList = it }, Modifier.fillMaxWidth(), label = { Text("候选UA，每行一个") }, minLines = 3)
                            Button(onClick = { status = "登录逻辑将在下一步接入现有 Java 网络层" }, Modifier.fillMaxWidth()) { Text("登录") }
                        }
                    }
                }
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { mode = if (mode == "手机订阅") "CF订阅" else "手机订阅" }, Modifier.weight(1f)) { Text("管理$mode") }
                        OutlinedButton(onClick = { status = "已请求刷新" }, Modifier.weight(1f)) { Icon(Icons.Outlined.Refresh, null); Text(" 刷新") }
                    }
                }
                item { Text(status, color = Color(0xFF9BE7B3)) }
                items(subscriptions) { subscription -> SubscriptionCard(subscription) }
            }
        }
    }
}

@Composable
private fun SubscriptionCard(subscription: SubscriptionPreview) {
    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF172235))) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("${subscription.title} · ${subscription.host}", fontWeight = FontWeight.Bold, color = Color.White)
            Text("快照节点：58 · 上传时间：${subscription.uploadedAt}", color = Color(0xFFB4BDCA))
            androidx.compose.material3.LinearProgressIndicator(
                progress = { subscription.percent },
                modifier = Modifier.fillMaxWidth(),
                color = Color(0xFF35D4C2),
                trackColor = Color(0xFF465267)
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(subscription.used, color = Color.White)
                Text("${(subscription.percent * 100).toInt()}%", color = Color(0xFFF2A9D1), fontWeight = FontWeight.Bold)
            }
            Text(subscription.remaining, color = Color(0xFFB4BDCA))
            Button(onClick = {}, Modifier.fillMaxWidth()) { Icon(Icons.Outlined.CloudUpload, null); Text(" 拉取并上传") }
            OutlinedButton(onClick = {}, Modifier.fillMaxWidth()) { Text("修改地址 / 前缀") }
            Button(onClick = {}, Modifier.fillMaxWidth()) { Text("删除") }
        }
    }
}

private fun darkColors() = androidx.compose.material3.darkColorScheme(
    primary = Color(0xFF35D4C2),
    secondary = Color(0xFF6C7CFF),
    background = Color(0xFF0B1220),
    surface = Color(0xFF172235)
)
