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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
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
    val stored: String = "",
    val isCf: Boolean = false,
    val queryTime: Long = 0L
)

@OptIn(ExperimentalMaterial3Api::class)
class MainActivity : ComponentActivity() {
    private val executor = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("compose_session", Context.MODE_PRIVATE) }
    private var activeBase = ""
    private var activeToken = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = AndroidColor.rgb(11, 18, 32)
        window.navigationBarColor = AndroidColor.rgb(11, 18, 32)
        setContent { SubscriptionUploaderApp() }
    }

    private fun request(base: String, path: String, method: String, body: String? = null, token: String = ""): String {
        val connection = URL(base.trimEnd('/') + path).openConnection() as HttpURLConnection
        connection.connectTimeout = 15000
        connection.readTimeout = 30000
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

    private fun api(path: String, body: JSONObject? = null): JSONObject {
        val result = JSONObject(request(activeBase, path, if (body == null) "GET" else "POST", body?.toString(), activeToken))
        if (result.has("ok") && !result.optBoolean("ok")) throw Exception(result.optString("message", "操作失败"))
        return result
    }

    private fun readMobileSources(): List<Source> {
        val response = JSONObject(request(activeBase, "/api/mobile/list", "GET", token = activeToken))
        val array = response.optJSONArray("sources") ?: throw Exception(response.optString("message", "没有返回手机来源"))
        return sourceArray(array, false)
    }

    private fun readCfSources(): List<Source> {
        val array = JSONArray(request(activeBase, "/api/list", "GET", token = activeToken))
        return buildList {
            for (i in 0 until array.length()) {
                val stored = array.optString(i)
                val wrapped = try { JSONObject(stored) } catch (_: Exception) { JSONObject().put("value", stored) }
                val value = wrapped.optString("value", stored)
                val cached = prefs.getString("cf-cache:$i", null)?.let { try { JSONObject(it) } catch (_: Exception) { null } }
                add(Source("cf-$i", value, wrapped.optString("prefix", ""), 0, 0, cached?.optJSONObject("traffic"), stored, true, cached?.optLong("time") ?: 0L))
            }
        }
    }

    private fun sourceArray(array: JSONArray, cf: Boolean): List<Source> = buildList {
        for (i in 0 until array.length()) {
            val item = array.getJSONObject(i)
            add(Source(item.optString("id"), item.optString("url"), item.optString("prefix"), item.optInt("nodeCount"), item.optLong("uploadedAt"), item.optJSONObject("traffic"), "", cf))
        }
    }

    private fun uploadMobile(source: Source, ua: String): String {
        val connection = URL(source.url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15000
        connection.readTimeout = 30000
        connection.requestMethod = "GET"
        connection.setRequestProperty("User-Agent", ua)
        connection.setRequestProperty("Accept", "text/plain, text/yaml, application/json, */*")
        if (connection.responseCode != 200) throw Exception("上游HTTP ${connection.responseCode}")
        val content = connection.inputStream.bufferedReader().use { it.readText() }
        if (content.length > 2 * 1024 * 1024) throw Exception("订阅内容超过2MB")
        val info = connection.getHeaderField("subscription-userinfo") ?: ""
        val result = api("/api/mobile/upload", JSONObject().put("id", source.id).put("sourceURL", source.url).put("content", content).put("userinfo", info).put("method", "android"))
        return result.optString("message", "上传成功")
    }

    private fun addMobile(url: String, prefix: String) { api("/api/mobile/add", JSONObject().put("url", url).put("prefix", prefix)) }
    private fun addCf(url: String, prefix: String) { api("/api/add", JSONObject().put("link", url).put("prefix", prefix)) }
    private fun estimateNodes(content: String): Int {
        val decoded = try {
            if (content.contains("://")) content else String(android.util.Base64.decode(content.replace(Regex("""\s+"""), ""), android.util.Base64.DEFAULT or android.util.Base64.URL_SAFE))
        } catch (_: Exception) { content }
        val links = Regex("""(?m)^(?:vless|vmess|trojan|ss|tuic|hysteria2|hy2|anytls)://""").findAll(decoded).count()
        val yamlNodes = Regex("""(?m)^\s*-\s*(?:\{|name\s*:|type\s*:)""").findAll(decoded).count()
        return links + yamlNodes
    }
    private fun uploadMobileBest(source: Source, candidates: List<String>): String {
        val uaCandidates = candidates.map { it.trim() }
            .filter { it.isNotEmpty() }.distinct().take(12)
            .ifEmpty { listOf("mihomo") }
        var bestContent: String? = null
        var bestInfo = ""
        var bestUa = ""
        var bestCount = -1
        val report = StringBuilder()
        val newline = 10.toChar()

        for (ua in uaCandidates) {
            var connection: HttpURLConnection? = null
            try {
                val current = URL(source.url).openConnection() as HttpURLConnection
                connection = current
                current.connectTimeout = 15000
                current.readTimeout = 30000
                current.setRequestProperty("User-Agent", ua)
                current.setRequestProperty("Accept", "text/plain, text/yaml, application/json, */*")
                val status = current.responseCode
                if (status != 200) {
                    report.append(ua).append("：HTTP ").append(status).append(newline)
                    continue
                }
                val body = current.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                if (body.length > 2 * 1024 * 1024) {
                    report.append(ua).append("：内容超过2MB，已跳过").append(newline)
                    continue
                }
                val count = estimateNodes(body)
                report.append(ua).append("：估算 ").append(count).append(" 个节点").append(newline)
                if (count > bestCount) {
                    bestCount = count
                    bestContent = body
                    bestInfo = current.getHeaderField("subscription-userinfo") ?: ""
                    bestUa = ua
                }
            } catch (_: Exception) {
                report.append(ua).append("：请求或解析失败").append(newline)
            } finally {
                connection?.disconnect()
            }
        }

        val content = bestContent
        if (content == null || bestCount <= 0) {
            throw Exception("候选UA均未解析到节点" + newline + report.toString())
        }
        val result = api(
            "/api/mobile/upload",
            JSONObject()
                .put("id", source.id)
                .put("sourceURL", source.url)
                .put("content", content)
                .put("userinfo", bestInfo)
                .put("method", "android")
        )
        return "采用UA：" + bestUa + newline + report.toString() + result.optString("message", "上传成功")
    }

    private fun updateMobile(source: Source, url: String, prefix: String) {
        api("/api/mobile/update", JSONObject().put("id", source.id).put("url", url).put("prefix", prefix))
    }

    private fun deleteMobile(source: Source) {
        api("/api/mobile/delete", JSONObject().put("id", source.id))
    }

    private fun currentCfIndex(source: Source): Int { val array=JSONArray(request(activeBase,"/api/list","GET",token=activeToken)); for(i in 0 until array.length()) if(array.optString(i)==source.stored)return i; throw Exception("CF订阅列表已变化，请先刷新") }
    private fun updateCf(source: Source, url: String, prefix: String) { val index=currentCfIndex(source); api("/api/delete",JSONObject().put("index",index).put("value",source.stored)); api("/api/add",JSONObject().put("link",url).put("prefix",prefix)) }
    private fun deleteCf(source: Source) { val index=currentCfIndex(source); api("/api/delete",JSONObject().put("index",index).put("value",source.stored)) }
    private fun queryCfTraffic(source: Source): JSONObject {
        return try {
            val result = api("/api/traffic", JSONObject().put("index", currentCfIndex(source)).put("value", source.stored))
            prefs.edit().putString("cf-cache:${source.id.removePrefix("cf-")}", JSONObject().put("traffic", result).put("time", System.currentTimeMillis()).toString()).apply()
            result
        try {
            api("/api/traffic", JSONObject().put("index", currentCfIndex(source)).put("value", source.stored))
        } catch (error: Exception) {
            if (error.message?.contains("HTTP 409") == true || error.message?.contains("列表已变化") == true) {
                throw Exception("CF订阅列表已变化，请点击顶部刷新后再查询")
            }
            throw error
        }
    }

    @Composable
    private fun AddSubscriptionDialog(
        initialType: String,
        saving: Boolean,
        error: String?,
        onClose: () -> Unit,
        onSave: (String, String, String) -> Unit
    ) {
        var type by remember { mutableStateOf(initialType) }
        var url by remember { mutableStateOf("") }
        var prefix by remember { mutableStateOf("") }
        var inputError by remember { mutableStateOf<String?>(null) }

        AlertDialog(
            onDismissRequest = { if (!saving) onClose() },
            title = { Text("添加订阅") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("订阅类型")
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = type == "手机订阅",
                            onClick = { type = "手机订阅"; inputError = null },
                            enabled = !saving,
                            label = { Text("手机订阅") },
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = type == "CF订阅",
                            onClick = { type = "CF订阅"; inputError = null },
                            enabled = !saving,
                            label = { Text("CF订阅") },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it; inputError = null },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !saving,
                        label = { Text("订阅地址") },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = prefix,
                        onValueChange = { prefix = it },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !saving,
                        label = { Text("前缀（可选）") },
                        singleLine = true
                    )
                    Text(
                        text = if (type == "手机订阅") "由手机拉取，上传到CF保存快照" else "由CF直接请求上游订阅",
                        style = MaterialTheme.typography.bodySmall
                    )
                    val displayedError = inputError ?: error
                    if (!displayedError.isNullOrBlank()) {
                        Text(displayedError, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !saving,
                    onClick = {
                        val cleanUrl = url.trim()
                        if (cleanUrl.isEmpty()) {
                            inputError = "请填写订阅地址"
                        } else {
                            try {
                                val parsed = URI(cleanUrl)
                                require(parsed.scheme?.lowercase() in listOf("http", "https"))
                                require(!parsed.host.isNullOrBlank())
                                require(parsed.rawUserInfo == null)
                                onSave(type, cleanUrl, prefix.trim())
                            } catch (_: Exception) {
                                inputError = "请输入有效的HTTP或HTTPS订阅链接"
                            }
                        }
                    }
                ) { Text(if (saving) "保存中…" else "保存") }
            },
            dismissButton = {
                TextButton(enabled = !saving, onClick = onClose) { Text("取消") }
            }
        )
    }

    @Composable
    private fun SubscriptionUploaderApp() {
        var base by remember { mutableStateOf(prefs.getString("base", "") ?: "") }
        var username by remember { mutableStateOf(prefs.getString("username", "") ?: "") }
        var password by remember { mutableStateOf("") }
        var passwordVisible by remember { mutableStateOf(false) }
        var token by remember { mutableStateOf(prefs.getString("token", "") ?: "") }
        var mode by remember { mutableStateOf("手机订阅") }
        var sources by remember { mutableStateOf(emptyList<Source>()) }
        var uaList by remember { mutableStateOf(prefs.getString("uas", "mihomo\nclash-verge/v2.3.5\nclash.meta\nclash") ?: "mihomo") }
        var message by remember { mutableStateOf("请输入 CF Worker 地址并登录") }
        var loading by remember { mutableStateOf(false) }
        var addOpen by remember { mutableStateOf(false) }
        var addSaving by remember { mutableStateOf(false) }
        var addError by remember { mutableStateOf<String?>(null) }
        var configVisible by remember { mutableStateOf(token.isBlank()) }
        var autoRestored by remember { mutableStateOf(false) }

        fun reload() {
            if (base.isBlank() || token.isBlank()) { message = "请先登录"; return }
            activeBase = base; activeToken = token; loading = true
            executor.execute {
                try {
                    val data = if (mode == "CF订阅") readCfSources() else readMobileSources()
                    runOnUiThread { sources = data; message = "已刷新$mode"; loading = false }
                } catch (e: Exception) { runOnUiThread { message = "刷新失败：${e.message}"; loading = false } }
            }
        }

        LaunchedEffect(Unit) {
            if (!autoRestored && base.isNotBlank() && token.isNotBlank()) {
                autoRestored = true
                activeBase = base
                activeToken = token
                loading = true
                executor.execute {
                    try {
                        val data = readMobileSources()
                        runOnUiThread { sources = data; message = "已自动恢复登录，读取 ${data.size} 个手机来源"; loading = false }
                    } catch (e: Exception) {
                        runOnUiThread { token = ""; configVisible = true; message = "登录已失效，请重新登录"; loading = false }
                    }
                }
            }
        }
        MaterialTheme(colorScheme = darkColors()) {
            if (addOpen) {
                AddSubscriptionDialog(
                    initialType = mode,
                    saving = addSaving,
                    error = addError,
                    onClose = { if (!addSaving) { addOpen = false; addError = null } },
                    onSave = { type, url, prefix ->
                        if (!addSaving) {
                            if (base.isBlank() || token.isBlank()) {
                                addError = "请先登录"
                            } else {
                                val targetType = type
                                val savedBase = base
                                val savedToken = token
                                addSaving = true
                                addError = null
                                loading = true
                                executor.execute {
                                    try {
                                        activeBase = savedBase
                                        activeToken = savedToken
                                        if (targetType == "手机订阅") addMobile(url, prefix) else addCf(url, prefix)
                                        // The write succeeded: close the form even if subsequent list refresh fails.
                                        var refreshed: List<Source>? = null
                                        try {
                                            refreshed = if (targetType == "CF订阅") readCfSources() else readMobileSources()
                                        } catch (_: Exception) { }
                                        val resultList = refreshed
                                        runOnUiThread {
                                            mode = targetType
                                            sources = resultList ?: emptyList()
                                            addOpen = false
                                            addSaving = false
                                            loading = false
                                            message = if (resultList != null) "已添加$targetType，已切换到$targetType" else "已添加$targetType，请点击刷新读取列表（KV同步可能有延迟），不要重复添加"
                                        }
                                    } catch (_: Exception) {
                                        runOnUiThread {
                                            addError = "添加失败，请检查登录状态、网络或重复来源；确认列表后再重试"
                                            addSaving = false
                                            loading = false
                                        }
                                    }
                                }
                            }
                        }
                    }
                )
            }
            Scaffold(
                contentWindowInsets = WindowInsets.safeDrawing,
                topBar = { TopAppBar(title = { Row(verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Outlined.CloudUpload, null); Text(" 订阅上传助手", fontWeight = FontWeight.Bold) } }) }
            ) { padding ->
                LazyColumn(Modifier.fillMaxSize().background(Color(0xFF0B1220)).padding(padding), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item {
                        OutlinedButton(onClick = { configVisible = !configVisible }, Modifier.fillMaxWidth()) {
                            Text(if (configVisible) "隐藏登录配置" else "显示登录配置")
                        }
                    }
                    if (configVisible) item {
                        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF172235))) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("CF / 手机订阅管理", color = Color(0xFFB4BDCA))
                                OutlinedTextField(base, { base = it }, Modifier.fillMaxWidth(), label = { Text("CF管理地址") }, singleLine = true)
                                OutlinedTextField(username, { username = it }, Modifier.fillMaxWidth(), label = { Text("用户名") }, singleLine = true)
                                OutlinedTextField(
                                    value = password,
                                    onValueChange = { password = it },
                                    modifier = Modifier.fillMaxWidth(),
                                    label = { Text("密码") },
                                    visualTransformation = if (passwordVisible) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
                                    trailingIcon = {
                                        IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                            Icon(if (passwordVisible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility, contentDescription = if (passwordVisible) "隐藏密码" else "显示密码")
                                        }
                                    },
                                    singleLine = true
                                )
                                OutlinedTextField(uaList, { uaList = it; prefs.edit().putString("uas", it).apply() }, Modifier.fillMaxWidth(), label = { Text("候选UA，每行一个") }, minLines = 3)
                                Button(onClick = {
                                    if (base.isBlank() || username.isBlank() || password.isBlank()) { message = "请填写地址、用户名和密码"; return@Button }
                                    loading = true
                                    executor.execute {
                                        try {
                                            val connection = URL(base.trimEnd('/') + "/login").openConnection() as HttpURLConnection
                                            connection.requestMethod = "POST"; connection.doOutput = true; connection.instanceFollowRedirects = false
                                            connection.setRequestProperty("Content-Type", "application/json;charset=utf-8")
                                            connection.outputStream.use { it.write(JSONObject().put("username", username).put("password", password).toString().toByteArray()) }
                                            val cookie = connection.getHeaderField("Set-Cookie")?.substringAfter("token=")?.substringBefore(';') ?: throw Exception("登录响应没有Cookie")
                                            prefs.edit().putString("base", base).putString("username", username).putString("token", cookie).apply()
                                            activeBase = base; activeToken = cookie; token = cookie
                                            val data = readMobileSources()
                                            runOnUiThread { sources = data; mode = "手机订阅"; configVisible = false; message = "登录成功，已读取 ${data.size} 个手机来源"; loading = false }
                                        } catch (e: Exception) { runOnUiThread { message = "登录失败：${e.message}"; loading = false } }
                                    }
                                }, Modifier.fillMaxWidth()) { Text(if (loading) "处理中…" else "登录") }
                            }
                        }
                    }
                    item {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { mode = if (mode == "手机订阅") "CF订阅" else "手机订阅"; reload() }, Modifier.weight(1f)) { Text("管理${if (mode == "手机订阅") "CF订阅" else "手机订阅"}") }
                            OutlinedButton(onClick = { reload() }, Modifier.weight(1f)) { Icon(Icons.Outlined.Refresh, null); Text(" 刷新") }
                        }
                    }
                    item { Text(message, color = Color(0xFF9BE7B3)) }
                    item { Button(enabled = !loading && !addSaving, onClick={addError=null;addOpen=true},modifier=Modifier.fillMaxWidth()){Text("添加订阅")} }
                    items(sources, key = { it.id }) { source -> SourceCard(source, uaList, onUpload = { ua ->
                        activeBase=base; activeToken=token; loading=true; executor.execute { try { if(source.isCf) { val d=queryCfTraffic(source); runOnUiThread { sources=sources.map { if(it.id==source.id)it.copy(traffic=d)else it }; message="CF流量已刷新";loading=false } } else { val r=uploadMobileBest(source,uaList.lines());val d=readMobileSources();runOnUiThread{sources=d;message=r;loading=false} } }catch(e:Exception){runOnUiThread{message="操作失败：${e.message}";loading=false}} }
                    }, onEdit = { url,prefix -> activeBase=base;activeToken=token;executor.execute{try{if(source.isCf)updateCf(source,url,prefix)else updateMobile(source,url,prefix);reload()}catch(e:Exception){runOnUiThread{message="保存失败：${e.message}"}}} }, onDelete = { activeBase=base;activeToken=token;executor.execute{try{if(source.isCf)deleteCf(source)else deleteMobile(source);reload()}catch(e:Exception){runOnUiThread{message="删除失败：${e.message}"}}} }) }
                }
            }
        }
    }

    @Composable
    private fun SourceCard(source: Source, uaList: String, onUpload: (String)->Unit, onEdit: (String,String)->Unit, onDelete: ()->Unit) {
        val total=source.traffic?.optDouble("total",0.0)?:0.0;val used=source.traffic?.optDouble("used",0.0)?:0.0;val progress=if(total>0)(used/total).coerceIn(0.0,1.0).toFloat()else 0f
        val host=try{URI(source.url).host?:source.url}catch(_:Exception){source.url};var editing by remember(source.id){mutableStateOf(false)};var confirming by remember(source.id){mutableStateOf(false)}
        if(confirming)AlertDialog(onDismissRequest={confirming=false},title={Text("删除订阅")},text={Text("确定从聚合中删除这个订阅来源？")},confirmButton={TextButton(onClick={confirming=false;onDelete()}){Text("删除")}},dismissButton={TextButton(onClick={confirming=false}){Text("取消")}})
        Card(colors=CardDefaults.cardColors(containerColor=Color(0xFF172235))){Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
            Text("${source.prefix} · $host",fontWeight=FontWeight.Bold);Text(if(source.isCf)"CF订阅 · 查询时间：${if(source.queryTime>0)java.text.SimpleDateFormat("yyyy年MM月dd日 HH:mm:ss",java.util.Locale.CHINA).format(java.util.Date(source.queryTime))else"尚未查询"}" else "快照节点：${source.nodeCount} · 上传时间：${if(source.uploadedAt>0)java.text.SimpleDateFormat("yyyy年MM月dd日 HH:mm:ss",java.util.Locale.CHINA).format(java.util.Date(source.uploadedAt))else"尚未上传"}",color=Color(0xFFB4BDCA));LinearProgressIndicator({progress},Modifier.fillMaxWidth(),color=Color(0xFF35D4C2),trackColor=Color(0xFF465267));Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){Text(if(total>0)"${formatBytes(used)} / ${formatBytes(total)}"else"尚未查询流量");if(total>0)Text("${(progress*100).toInt()}%",color=Color(0xFFF2A9D1),fontWeight=FontWeight.Bold)};if(total>0)Text("剩余：${formatBytes(total-used)}",color=Color(0xFFB4BDCA))
            Button(onClick={onUpload(uaList.lines().firstOrNull{it.isNotBlank()}?:"mihomo")},Modifier.fillMaxWidth()){Icon(if(source.isCf)Icons.Outlined.Refresh else Icons.Outlined.CloudUpload,null);Text(if(source.isCf)" 刷新CF流量"else" 拉取并上传")};OutlinedButton(onClick={editing=!editing},Modifier.fillMaxWidth()){Text("修改地址 / 前缀")};if(editing){var u by remember(source.url){mutableStateOf(source.url)};var p by remember(source.prefix){mutableStateOf(source.prefix)};OutlinedTextField(u,{u=it},Modifier.fillMaxWidth(),label={Text("订阅地址")},singleLine=true);OutlinedTextField(p,{p=it},Modifier.fillMaxWidth(),label={Text("前缀")},singleLine=true);Button(onClick={onEdit(u,p);editing=false},Modifier.fillMaxWidth()){Text("保存订阅")}};Button(onClick={confirming=true},Modifier.fillMaxWidth(),colors=ButtonDefaults.buttonColors(containerColor=Color(0xFF7A304B))){Text("删除")}
        }}
    }

    private fun formatBytes(bytes:Double):String=if(bytes<1099511627776.0)"%.2f GB".format(bytes/1073741824.0)else"%.2f TB".format(bytes/1099511627776.0)
    private fun darkColors()=darkColorScheme(primary=Color(0xFF35D4C2),secondary=Color(0xFF6C7CFF),background=Color(0xFF0B1220),surface=Color(0xFF172235))
}
