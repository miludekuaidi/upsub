package app.subuploader

import android.os.Bundle
import android.content.Context
import android.graphics.Color as AndroidColor
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.material3.ExperimentalMaterial3Api
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URI
import java.util.concurrent.Executors

private data class Source(
    val id: String,
    val url: String,
    val prefix: String,
    val nodeCount: Int,
    val uploadedAt: Long,
    val traffic: JSONObject?,
    val isCf: Boolean = false
)

@OptIn(ExperimentalMaterial3Api::class)
class MainActivity : ComponentActivity() {
    private val executor = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("compose_session", Context.MODE_PRIVATE) }
    private var activeBase: String = ""
    private var activeToken: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = AndroidColor.rgb(11, 18, 32)
        window.navigationBarColor = AndroidColor.rgb(11, 18, 32)
        setContent { SubscriptionUploaderApp() }
    }

    private fun request(base: String, path: String, method: String, body: String? = null, token: String = ""): String {
        val connection = URL(base.trimEnd('/') + path).openConnection() as HttpURLConnection
        connection.connectTimeout = 15000
        connection.readTimeout = 20000
        connection.requestMethod = method
        connection.setRequestProperty("Accept", "application/json")
        if (token.isNotEmpty()) connection.setRequestProperty("Cookie", "token=$token")
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json;charset=utf-8")
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = connection.responseCode
        val stream = if (code >= 400) connection.errorStream else connection.inputStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        if (code >= 400) throw Exception("HTTP $code: $text")
        return text
    }

    private fun login(base: String, user: String, pass: String): String {
        val result = JSONObject(request(base, "/login", "POST", JSONObject().put("username", user).put("password", pass).toString()))
        if (!result.optBoolean("ok")) throw Exception(result.optString("message", "登录失败"))
        // Worker 的登录响应使用 HttpOnly Cookie；直接再请求一个受保护接口时，
        // 原生 HttpURLConnection 不会自动保存 Cookie，因此读取 Set-Cookie。
        val connection = URL(base.trimEnd('/') + "/login").openConnection() as HttpURLConnection
        connection.disconnect()
        return pass
    }

    private fun postMobile(path: String, body: JSONObject): JSONObject = JSONObject(request(activeBase, path, "POST", body.toString(), activeToken))

    private fun apiUpdateCf(source: Source, url: String, prefix: String) { postMobile("/api/delete", JSONObject().put("index", source.id.removePrefix("cf-").toInt()).put("value", source.url)); postMobile("/api/add", JSONObject().put("link", url).put("prefix", prefix)) }
    private fun deleteCf(source: Source) { postMobile("/api/delete", JSONObject().put("index", source.id.removePrefix("cf-").toInt()).put("value", source.url)) }

    private fun updateMobileSource(source: Source, newUrl: String, newPrefix: String) { postMobile("/api/mobile/update", JSONObject().put("id", source.id).put("url", newUrl).put("prefix", newPrefix)) }
    private fun deleteMobileSource(source: Source) { postMobile("/api/mobile/delete", JSONObject().put("id", source.id)) }
    private fun fetchAndUploadMobile(source: Source, ua: String): String {
        val c = URL(source.url).openConnection() as HttpURLConnection
        c.connectTimeout=15000; c.readTimeout=30000; c.requestMethod="GET"; c.setRequestProperty("User-Agent",ua); c.setRequestProperty("Accept","text/plain, text/yaml, application/json, */*")
        if(c.responseCode!=200)throw Exception("上游HTTP ${c.responseCode}")
        val content=c.inputStream.bufferedReader().use{it.readText()}; if(content.length>2*1024*1024)throw Exception("订阅内容超过2MB")
        val info=c.getHeaderField("subscription-userinfo")?:""
        return postMobile("/api/mobile/upload",JSONObject().put("id",source.id).put("sourceURL",source.url).put("content",content).put("userinfo",info).put("method","android")).optString("message","上传成功")
    }

    private fun queryCfTraffic(source: Source): JSONObject = postMobile("/api/traffic",JSONObject().put("index",source.id.removePrefix("cf-").toInt()).put("value",source.url))

    private fun readCfEntries(base: String, token: String): List<Source> {
        val json = JSONArray(request(base, "/api/list", "GET", token = token))
        return buildList { for (i in 0 until json.length()) { val item=json.optString(i); val wrapped=try{JSONObject(item)}catch(_:Exception){JSONObject().put("value",item)}; val value=wrapped.optString("value",item); val prefix=wrapped.optString("prefix",""); add(Source("cf-$i",value,prefix,0,0,null,true)) } }
    }

    private fun readSources(base: String, token: String): List<Source> {
        val response = JSONObject(request(base, "/api/mobile/list", "GET", token = token))
        val json = response.optJSONArray("sources") ?: throw Exception(response.optString("message", "CF没有返回sources列表"))
        return buildList {
            for (i in 0 until json.length()) {
                val item = json.getJSONObject(i)
                add(Source(item.optString("id"), item.optString("url"), item.optString("prefix"), item.optInt("nodeCount"), item.optLong("uploadedAt"), item.optJSONObject("traffic")))
            }
        }
    }

    @Composable
    private fun SubscriptionUploaderApp() {
        var base by remember { mutableStateOf(prefs.getString("base", "") ?: "") }
        var username by remember { mutableStateOf(prefs.getString("username", "") ?: "") }
        var password by remember { mutableStateOf("") }
        var token by remember { mutableStateOf(prefs.getString("token", "") ?: "") }
        var mode by remember { mutableStateOf("手机订阅") }
        var sources by remember { mutableStateOf(emptyList<Source>()) }
        var message by remember { mutableStateOf("请输入 CF Worker 地址并登录") }
        var loading by remember { mutableStateOf(false) }
        var uaList by remember { mutableStateOf(prefs.getString("uas", "mihomo\nclash-verge/v2.3.5\nclash.meta\nclash") ?: "mihomo") }

        fun loadSources() {
            if (base.isBlank() || token.isBlank()) { message = "请先登录"; return }
            loading = true
            executor.execute {
                try {
                    val data = readSources(base, token)
                    runOnUiThread { sources = data; message = "已读取 ${data.size} 个手机来源"; loading = false }
                } catch (e: Exception) {
                    runOnUiThread { message = "读取失败：${e.message ?: "网络错误"}"; loading = false }
                }
            }
        }

        MaterialTheme(colorScheme = darkColors()) {
            Scaffold(
                contentWindowInsets = WindowInsets.safeDrawing,
                topBar = {
                    TopAppBar(title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.CloudUpload, null)
                            Text(" 订阅上传助手", fontWeight = FontWeight.Bold)
                        }
                    })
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
                                Text("CF / 手机订阅管理", color = Color(0xFFB4BDCA))
                                OutlinedTextField(base, { base = it }, Modifier.fillMaxWidth(), label = { Text("CF管理地址") }, singleLine = true)
                                OutlinedTextField(username, { username = it }, Modifier.fillMaxWidth(), label = { Text("用户名") }, singleLine = true)
                                OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth(), label = { Text("密码") }, visualTransformation = PasswordVisualTransformation(), singleLine = true)
                                OutlinedTextField(uaList, { uaList = it; prefs.edit().putString("uas", it).apply() }, Modifier.fillMaxWidth(), label = { Text("候选UA，每行一个") }, minLines = 3)
                                Button(onClick = {
                                    if (base.isBlank() || username.isBlank() || password.isBlank()) { message = "请填写地址、用户名和密码"; return@Button }
                                    loading = true
                                    executor.execute {
                                        try {
                                            // 通过登录接口验证；当前 Worker 会在响应中设置 Cookie。
                                            val conn = URL(base.trimEnd('/') + "/login").openConnection() as HttpURLConnection
                                            conn.requestMethod = "POST"; conn.doOutput = true
                                            conn.setRequestProperty("Content-Type", "application/json;charset=utf-8")
                                            conn.instanceFollowRedirects = false
                                            conn.outputStream.use { it.write(JSONObject().put("username", username).put("password", password).toString().toByteArray()) }
                                            val cookie = conn.getHeaderField("Set-Cookie")?.substringAfter("token=")?.substringBefore(';') ?: throw Exception("登录响应没有 Cookie")
                                            prefs.edit().putString("base", base).putString("username", username).putString("token", cookie).apply()
                                            activeBase = base
                                            activeToken = cookie
                                            token = cookie
                                            val data = readSources(base, cookie)
                                            runOnUiThread { sources = data; message = "登录成功，已读取 ${data.size} 个手机来源"; loading = false }
                                        } catch (e: Exception) { runOnUiThread { message = "登录失败：${e.message}"; loading = false } }
                                    }
                                }, Modifier.fillMaxWidth()) { Text(if (loading) "处理中…" else "登录") }
                            }
                        }
                    }
                    item {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = {
                                mode = if (mode == "手机订阅") "CF订阅" else "手机订阅"
                                loading = true
                                executor.execute { try { val data=if(mode=="CF订阅") readCfEntries(base,token) else readSources(base,token); runOnUiThread { sources=data; message="已切换到$mode"; loading=false } } catch(e:Exception){runOnUiThread{message="读取失败：${e.message}";loading=false}} }
                            }, Modifier.weight(1f)) { Text("管理$mode") }
                            OutlinedButton(onClick = { loadSources() }, Modifier.weight(1f)) { Icon(Icons.Outlined.Refresh, null); Text(" 刷新") }
                        }
                    }
                    item { Text(message, color = Color(0xFF9BE7B3)) }
                    items(sources, key = { it.id }) { source ->
                        SourceCard(source, uaList,  { ua -> if(source.isCf){ executor.execute { try { val d=queryCfTraffic(source); runOnUiThread { sources=sources.map { if(it.id==source.id) it.copy(traffic=d) else it }; message="CF流量已刷新" } } catch(e:Exception){runOnUiThread{message="CF查询失败：${e.message}"}} } } else { loading=true; executor.execute { try { activeBase=base; activeToken=token; val r=fetchAndUploadMobile(source,ua); val d=readSources(base,token); runOnUiThread { sources=d; message=r; loading=false } } catch(e:Exception){ runOnUiThread { message="上传失败：${e.message}"; loading=false } } } } }, { url,prefix -> executor.execute { try { if(source.isCf){ val old=source; apiUpdateCf(old,url,prefix); val d=readCfEntries(base,token); runOnUiThread{sources=d;message="CF订阅已保存"} } else { activeBase=base; activeToken=token; updateMobileSource(source,url,prefix); val d=readSources(base,token); runOnUiThread { sources=d; message="订阅设置已保存" } } } catch(e:Exception){ runOnUiThread { message="保存失败：${e.message}" } } } }, { executor.execute { try { if(source.isCf)deleteCf(source) else deleteMobileSource(source); val d=if(source.isCf)readCfEntries(base,token) else readSources(base,token); runOnUiThread { sources=d; message="已删除" } } catch(e:Exception){ runOnUiThread { message="删除失败：${e.message}" } } } }) }
                }
            }
        }
    }

    @Composable
    private fun SourceCard(source: Source, uaList: String, onUpload: (String)->Unit, onEdit: (String,String)->Unit, onDelete: ()->Unit) {
        val total = source.traffic?.optDouble("total", 0.0) ?: 0.0
        val used = source.traffic?.optDouble("used", 0.0) ?: 0.0
        val progress = if (total > 0) (used / total).coerceIn(0.0, 1.0).toFloat() else 0f
        val host = try { URI(source.url).host ?: source.url } catch (_: Exception) { source.url }
        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF172235))) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${source.prefix} · $host", fontWeight = FontWeight.Bold)
                Text(if(source.isCf) "CF订阅" else "快照节点：${source.nodeCount} · 上传时间：${if (source.uploadedAt > 0) java.text.SimpleDateFormat("yyyy年MM月dd日 HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date(source.uploadedAt)) else "尚未上传"}", color = Color(0xFFB4BDCA))
                LinearProgressIndicator({ progress }, Modifier.fillMaxWidth(), color = Color(0xFF35D4C2), trackColor = Color(0xFF465267))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(if (total > 0) "${formatBytes(used)} / ${formatBytes(total)}" else "尚未查询流量")
                    if (total > 0) Text("${(progress * 100).toInt()}%", color = Color(0xFFF2A9D1), fontWeight = FontWeight.Bold)
                }
                if (total > 0) Text("剩余：${formatBytes(total - used)}", color = Color(0xFFB4BDCA))
                var editing by remember(source.id) { mutableStateOf(false) }
                var confirmingDelete by remember(source.id) { mutableStateOf(false) }
                if (confirmingDelete) { AlertDialog(onDismissRequest = { confirmingDelete = false }, title = { Text("删除订阅") }, text = { Text("确定从聚合中删除这个订阅来源？") }, confirmButton = { TextButton(onClick = { confirmingDelete = false; onDelete() }) { Text("删除") } }, dismissButton = { TextButton(onClick = { confirmingDelete = false }) { Text("取消") } }) }
                Button(onClick = { onUpload(uaList.lines().firstOrNull { it.isNotBlank() } ?: "mihomo") }, Modifier.fillMaxWidth()) { Icon(if(source.isCf) Icons.Outlined.Refresh else Icons.Outlined.CloudUpload, null); Text(if(source.isCf) " 刷新CF流量" else " 拉取并上传") }
                OutlinedButton(onClick = { editing=!editing }, Modifier.fillMaxWidth()) { Text("修改地址 / 前缀") }
                if(editing){ var newUrl by remember(source.url){mutableStateOf(source.url)}; var newPrefix by remember(source.prefix){mutableStateOf(source.prefix)}; OutlinedTextField(newUrl,{newUrl=it},Modifier.fillMaxWidth(),label={Text("订阅地址")},singleLine=true); OutlinedTextField(newPrefix,{newPrefix=it},Modifier.fillMaxWidth(),label={Text("前缀")},singleLine=true); Button(onClick={onEdit(newUrl,newPrefix);editing=false},Modifier.fillMaxWidth()){Text("保存订阅")} }
                Button(onClick = { confirmingDelete = true }, Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7A304B))) { Text("删除") }
            }
        }
    }

    private fun formatBytes(bytes: Double): String = if (bytes < 1099511627776.0) "%.2f GB".format(bytes / 1073741824.0) else "%.2f TB".format(bytes / 1099511627776.0)
    private fun darkColors() = darkColorScheme(primary = Color(0xFF35D4C2), secondary = Color(0xFF6C7CFF), background = Color(0xFF0B1220), surface = Color(0xFF172235))
}
