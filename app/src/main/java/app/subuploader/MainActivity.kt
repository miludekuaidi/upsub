package app.subuploader

import android.os.Bundle
import android.content.Context
import android.graphics.Color as AndroidColor
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.zIndex
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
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
    val queryTime: Long = 0L,
    val filterMatch: String = "",
    val filterExclude: String = "",
    val enabled: Boolean = true,
    val inline: Boolean = false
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

    private fun normalizedBase(value: String): String {
        val uri = URI(value.trim())
        require(uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()) { "CF管理地址必须为HTTPS" }
        require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null && (uri.path.isNullOrEmpty() || uri.path == "/")) { "请填写CF根地址，不带路径或参数" }
        return "https://" + uri.rawAuthority
    }

    private fun secureKey(): javax.crypto.SecretKey {
        val store = java.security.KeyStore.getInstance("AndroidKeyStore")
        store.load(null)
        val alias = "compose-login-v1"
        if (!store.containsAlias(alias)) {
            val generator = javax.crypto.KeyGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(android.security.keystore.KeyGenParameterSpec.Builder(alias, android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generator.generateKey()
        }
        return store.getKey(alias, null) as javax.crypto.SecretKey
    }

    private fun writeCredentials(server: String, user: String, pass: String, cookie: String) {
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, secureKey())
        val data = JSONObject().put("base", server).put("user", user).put("password", pass).put("token", cookie).toString()
        val encrypted = android.util.Base64.encodeToString(cipher.doFinal(data.toByteArray(Charsets.UTF_8)), android.util.Base64.NO_WRAP)
        val iv = android.util.Base64.encodeToString(cipher.iv, android.util.Base64.NO_WRAP)
        check(prefs.edit().putString("credentials-v1", encrypted).putString("credentials-iv-v1", iv)
            .putString("base", server).putString("username", user).remove("token").commit()) { "登录成功，但无法保存凭据" }
    }

    private fun readCredentials(): JSONObject? {
        val saved = prefs.getString("credentials-v1", null)
        if (saved != null) {
            try {
                val iv = prefs.getString("credentials-iv-v1", null) ?: throw IllegalStateException("缺少凭据加密信息")
                val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(javax.crypto.Cipher.DECRYPT_MODE, secureKey(), javax.crypto.spec.GCMParameterSpec(128, android.util.Base64.decode(iv, android.util.Base64.DEFAULT)))
                return JSONObject(String(cipher.doFinal(android.util.Base64.decode(saved, android.util.Base64.DEFAULT)), Charsets.UTF_8))
            } catch (_: Exception) {
                // Keep the encrypted value and legacy server/user fields for recovery.
                return null
            }
        }
        val oldToken = prefs.getString("token", null)
        if (!oldToken.isNullOrBlank()) {
            return JSONObject().put("base", prefs.getString("base", "").orEmpty())
                .put("user", prefs.getString("username", "").orEmpty())
                .put("password", "").put("token", oldToken)
        }
        return null
    }

    private fun hasSavedLogin(): Boolean =
        prefs.contains("credentials-v1") || !prefs.getString("token", null).isNullOrBlank()

    private fun openSession(server: String, user: String, pass: String): String {
        val connection = URL(server + "/login").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15000
            connection.readTimeout = 20000
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json;charset=utf-8")
            connection.outputStream.use { it.write(JSONObject().put("username", user).put("password", pass).toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code != 200) throw Exception("登录失败：HTTP $code")
            val result = JSONObject(connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
            check(result.optBoolean("ok")) { "用户名或密码错误" }
            val header = connection.getHeaderField("Set-Cookie") ?: error("登录响应缺少Cookie")
            val pair = header.split(';').firstOrNull { it.trim().startsWith("token=") } ?: error("登录响应缺少token")
            return pair.trim().removePrefix("token=").also { check(it.isNotBlank()) { "登录Cookie为空" } }
        } finally { connection.disconnect() }
    }

    private fun cfCacheKey(value: String): String {
        val identity = activeBase.trimEnd('/') + 0.toChar() + prefs.getString("username", "") + 0.toChar() + value
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        return "cf-traffic-v2:" + digest.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }

    private fun completeFlow(data: JSONObject?): Boolean {
        if (data == null || data.isNull("total") || data.isNull("used")) return false
        val total = data.optDouble("total", Double.NaN)
        val used = data.optDouble("used", Double.NaN)
        return total.isFinite() && total > 0 && used.isFinite() && used >= 0
    }

    // CF cache stays visible until the user explicitly refreshes the card.
    private fun readCfCache(value: String): JSONObject? {
        return try {
            val raw = prefs.getString(cfCacheKey(value), null) ?: return null
            JSONObject(raw)
        } catch (_: Exception) { null }
    }
    private fun clearCfCache() {
        prefs.all.keys.filter { it.startsWith("cf-traffic-v2:") }.forEach { prefs.edit().remove(it).apply() }
    }
    private fun clearLogin() {
        prefs.edit().clear().apply()
        activeBase = ""; activeToken = ""
    }

    private fun flowTime(data: JSONObject): Long = data.optLong("checkedAt", 0L).takeIf { it > 0 } ?: System.currentTimeMillis()
    private fun chineseTime(time: Long): String = if (time > 0) java.text.SimpleDateFormat("yyyy年MM月dd日 ahh:mm:ss", java.util.Locale.CHINA).format(java.util.Date(time)) else "尚未查询"

    private fun request(base: String, path: String, method: String, body: String? = null, token: String = ""): String {
        val connection = URL(base.trimEnd('/') + path).openConnection() as HttpURLConnection
        connection.connectTimeout = 15000
        connection.readTimeout = 30000
        connection.instanceFollowRedirects = false
        connection.requestMethod = method
        connection.setRequestProperty("Accept", "application/json")
        if (token.isNotEmpty()) {
            require(normalizedBase(base) == normalizedBase(prefs.getString("base", "").orEmpty())) { "地址已改变，请重新登录" }
            connection.setRequestProperty("Cookie", "token=$token")
        }
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json;charset=utf-8")
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = connection.responseCode
        val stream = if (code >= 400) connection.errorStream else connection.inputStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        connection.disconnect()
        if (code !in 200..299) throw Exception("HTTP $code")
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
                val cached = readCfCache(value)
                add(Source("cf-$i", value, wrapped.optString("prefix", ""), 0, 0, cached?.optJSONObject("traffic"), stored, true, cached?.optLong("time") ?: 0L, wrapped.optString("filterMatch"), wrapped.optString("filterExclude"), wrapped.optBoolean("enabled", true)))
            }
        }
    }

    private fun sourceArray(array: JSONArray, cf: Boolean): List<Source> = buildList {
        for (i in 0 until array.length()) {
            val item = array.getJSONObject(i)
            add(Source(item.optString("id"), item.optString("url"), item.optString("prefix"), item.optInt("nodeCount"), item.optLong("uploadedAt"), item.optJSONObject("traffic"), if (cf) item.toString() else "", cf, 0L, item.optString("filterMatch"), item.optString("filterExclude"), item.optBoolean("enabled", true), item.optBoolean("inline", false)))
        }
    }

    private fun addPastedSubscription(type: String, content: String, prefix: String) {
        require(content.length <= 2_000_000) { "粘贴内容不能超过200万字符" }
        val parsed = try { SubscriptionReader.parse(content) } catch (_: Exception) {
            throw IllegalArgumentException("内容解析失败，请检查 YAML、JSON、Base64 或分享链接格式")
        }
        require(parsed.nodes.isNotEmpty()) { "未识别到有效节点，未添加订阅" }
        val array = JSONArray()
        parsed.nodes.forEach { array.put(it) }
        val normalized = JSONObject().put("proxies", array).toString()
        require(normalized.length <= 2_000_000) { "转换后的内容超过上传限制，请分批添加" }
        val response = if (type == "手机订阅") {
            api("/api/mobile/import", JSONObject().put("content", normalized).put("prefix", prefix.trim()))
        } else {
            api("/api/add", JSONObject().put("link", normalized).put("prefix", prefix.trim()))
        }
        check(response.optBoolean("ok")) { "导入未确认，请刷新列表核对" }
        recordUpdate(Source("import", "", prefix, parsed.nodes.size, 0L, null),
            "粘贴导入：" + parsed.format + "，有效 " + parsed.nodes.size + "，跳过 " + parsed.skipped)
    }

    private fun sourceOrderId(source: Source): String =
        if (source.isCf) "cf:" + source.url + "\u0000" + source.prefix else "mobile:" + source.id

    private fun orderStorageKey(base: String, username: String, mode: String): String {
        val identity = base.trimEnd('/') + "\u0000" + username + "\u0000" + mode
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        return "card-order-v1:" + hash.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }

    private fun refreshExpiredMobileSources(sources: List<Source>): List<Source> {
        val now = System.currentTimeMillis()
        val threshold = java.util.concurrent.TimeUnit.HOURS.toMillis(24)
        val due = sources.filter { source -> source.enabled && !source.inline && source.url.isNotBlank() && (source.uploadedAt <= 0L || now < source.uploadedAt || now - source.uploadedAt > threshold) }
        for (source in due) runCatching { uploadMobileBest(source, prefs.getString("uas", "mihomo").orEmpty().lines()) }
        return if (due.isEmpty()) sources else runCatching { readMobileSources() }.getOrDefault(sources)
    }

    private fun addMobile(url: String, prefix: String) { api("/api/mobile/add", JSONObject().put("url", url).put("prefix", prefix)) }
    private fun addCf(url: String, prefix: String) { api("/api/add", JSONObject().put("link", url).put("prefix", prefix)) }
    private val updateLogs = mutableStateListOf<String>()
    private fun recordUpdate(source: Source, summary: String) {
        val name = source.prefix.ifBlank { runCatching { URI(source.url).host }.getOrNull() ?: "订阅" }
        val entry = chineseTime(System.currentTimeMillis()) + " · " + name + "\n" + summary
        runOnUiThread {
            updateLogs.add(0, entry)
            if (updateLogs.size > 60) updateLogs.removeAt(updateLogs.lastIndex)
        }
    }

    private fun usableHeader(header: String): Boolean {
        val fields = header.split(';').associate { part ->
            part.substringBefore('=').trim().lowercase() to part.substringAfter('=', "").trim().toLongOrNull()
        }
        return (fields["total"] ?: 0L) > 0L && (fields["upload"] ?: -1L) >= 0L && (fields["download"] ?: -1L) >= 0L
    }

    private fun uploadMobileBest(source: Source, candidates: List<String>): String {
        require(!source.inline) { "此来源为粘贴导入快照，无远程地址，不会发起网络拉取" }
        val uas = candidates.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(12).ifEmpty { listOf("mihomo") }
        val lines = mutableListOf<String>()
        var bestCount = 0
        var bestContent = ""
        var bestUa = ""
        var bestHeader = ""
        var alternateHeader = ""
        var alternateUa = ""
        for (ua in uas) {
            var connection: HttpURLConnection? = null
            try {
                val c = URL(source.url).openConnection() as HttpURLConnection
                connection = c
                c.connectTimeout = 15000
                c.readTimeout = 30000
                c.setRequestProperty("User-Agent", ua)
                c.setRequestProperty("Accept", "text/plain, text/yaml, application/json, */*")
                val code = c.responseCode
                if (code != 200) {
                    lines.add("$ua：HTTP $code")
                    continue
                }
                val header = c.getHeaderField("subscription-userinfo").orEmpty()
                if (alternateHeader.isEmpty() && usableHeader(header)) {
                    alternateHeader = header
                    alternateUa = ua
                }
                val body = c.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    val buf = CharArray(8192)
                    val result = StringBuilder()
                    while (true) {
                        val count = reader.read(buf)
                        if (count < 0) break
                        require(result.length + count <= 2_000_000)
                        result.append(buf, 0, count)
                    }
                    result.toString()
                }
                val parsed = SubscriptionReader.parse(body)
                val count = parsed.nodes.size
                val stats = parsed.nodes.groupingBy { it.optString("type") }.eachCount()
                    .filterKeys { it.matches(Regex("[a-zA-Z0-9_-]{1,24}")) }.entries.take(16)
                    .joinToString("、") { it.key + " " + it.value }
                lines.add("$ua：${parsed.format}，有效 $count，跳过 ${parsed.skipped}。$stats")
                if (count > bestCount) {
                    val array = JSONArray()
                    parsed.nodes.forEach { array.put(it) }
                    val payload = requireNotNull(JSONObject().put("proxies", array).toString())
                    if (payload.length > 2_000_000) {
                        lines.add("转换后超过上传限制，跳过此候选")
                        continue
                    }
                    bestContent = payload
                    bestCount = count
                    bestHeader = header
                    bestUa = ua
                }
            } catch (e: Exception) {
                lines.add("$ua：请求或解析失败（${e.javaClass.simpleName}）")
            } finally { connection?.disconnect() }
        }
        if (bestCount == 0) {
            recordUpdate(source, lines.joinToString("\n") + "\n没有可上传节点，未覆盖旧快照")
            error("无有效节点")
        }
        val useBest = usableHeader(bestHeader)
        val info = if (useBest) bestHeader else alternateHeader.ifEmpty { bestHeader }
        val trafficUa = if (useBest) bestUa else alternateUa.ifBlank { "无完整响应头" }
        lines.add("节点 UA：$bestUa；流量 UA：$trafficUa")
        val result = try {
            api("/api/mobile/upload", JSONObject().put("id", source.id).put("sourceURL", source.url)
                .put("content", bestContent).put("userinfo", info).put("method", "android"))
        } catch (e: Exception) {
            recordUpdate(source, lines.joinToString("\n") + "\n上传未确认，请刷新列表核对")
            throw e
        }
        val summary = "上传成功：${result.optInt("nodeCount", bestCount)} 个节点 · $bestUa"
        recordUpdate(source, lines.joinToString("\n") + "\n" + summary)
        return summary
    }

    private fun updateMobile(source: Source, url: String, prefix: String, match: String, exclude: String, enabled: Boolean = source.enabled) {
        val next = url.trim()
        val target = URI(next)
        require(target.scheme?.lowercase() in listOf("http", "https") && !target.host.isNullOrBlank() && target.rawUserInfo == null) { "订阅地址无效" }
        api("/api/mobile/update", JSONObject().put("id", source.id).put("url", next).put("prefix", prefix.trim()).put("filterMatch", match).put("filterExclude", exclude).put("enabled", enabled))
        recordUpdate(source, if (next == source.url) "手机订阅前缀已保存" else "手机订阅地址已更新，旧快照已清除")
    }

    private fun deleteMobile(source: Source) {
        api("/api/mobile/delete", JSONObject().put("id", source.id))
    }

    private fun currentCfIndex(source: Source): Int { val array=JSONArray(request(activeBase,"/api/list","GET",token=activeToken)); for(i in 0 until array.length()) if(array.optString(i)==source.stored)return i; throw Exception("CF订阅列表已变化，请先刷新") }
    private fun updateCf(source: Source, url: String, prefix: String, match: String, exclude: String, enabled: Boolean = source.enabled) {
        val next = url.trim()
        val target = URI(next)
        require(target.scheme?.lowercase() in listOf("http", "https") && !target.host.isNullOrBlank() && target.rawUserInfo == null) { "订阅地址无效" }
        val requestBody = JSONObject()
            .put("index", currentCfIndex(source))
            .put("value", source.stored)
            .put("url", next)
            .put("prefix", prefix.trim())
            .put("filterMatch", match).put("filterExclude", exclude).put("enabled", enabled)
        // Never fall back to delete-and-add, even against an older Worker.
        val reply = api("/api/update-source", requestBody)
        check(reply.has("stored") && reply.has("prefix")) {
            "Worker尚未升级完整编辑接口，请先部署新版Worker，刷新列表核对，不会删除原订阅"
        }
        if (next != source.url) {
            // The new URL must not inherit previously displayed data from either address.
            prefs.edit().remove(cfCacheKey(source.url)).remove(cfCacheKey(next)).apply()
        }
        recordUpdate(source, "CF订阅已原位保存，附加设置保留")
    }
    private fun deleteCf(source: Source) { val index=currentCfIndex(source); api("/api/delete",JSONObject().put("index",index).put("value",source.stored)) }
    private fun queryCfTraffic(source: Source): JSONObject {
        val result = api("/api/traffic", JSONObject().put("index", currentCfIndex(source)).put("value", source.stored))
        if (!completeFlow(result)) {
            recordUpdate(source, "CF 流量信息不完整，保留上次缓存")
            error("上游未提供完整流量")
        }
        recordUpdate(source, "CF 流量查询成功 · " + result.optString("selectedUA", ""))
        val time = flowTime(result)
        result.put("checkedAt", time)
        prefs.edit().putString(cfCacheKey(source.url), JSONObject().put("traffic", result).put("time", time).toString()).apply()
        return result
    }

    @Composable
    private fun AddSubscriptionDialog(
        initialType: String,
        saving: Boolean,
        error: String?,
        onClose: () -> Unit,
        onSave: (String, String, String, Boolean) -> Unit
    ) {
        var type by remember { mutableStateOf(initialType) }
        var url by remember { mutableStateOf("") }
        var pasted by remember { mutableStateOf("") }
        var pasteMode by remember { mutableStateOf(false) }
        var prefix by remember { mutableStateOf("") }
        var inputError by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { if (!saving) onClose() },
            title = { Text("添加订阅") },
            text = {
                Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("订阅类型")
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = type == "手机订阅", onClick = { type = "手机订阅"; inputError = null }, enabled = !saving, label = { Text("手机订阅") }, modifier = Modifier.weight(1f))
                        FilterChip(selected = type == "CF订阅", onClick = { type = "CF订阅"; inputError = null }, enabled = !saving, label = { Text("CF订阅") }, modifier = Modifier.weight(1f))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = !pasteMode, onClick = { pasteMode = false; inputError = null }, enabled = !saving, label = { Text("订阅地址") }, modifier = Modifier.weight(1f))
                        FilterChip(selected = pasteMode, onClick = { pasteMode = true; inputError = null }, enabled = !saving, label = { Text("粘贴内容") }, modifier = Modifier.weight(1f))
                    }
                    if (pasteMode) {
                        OutlinedTextField(value = pasted, onValueChange = { pasted = it; inputError = null }, modifier = Modifier.fillMaxWidth(), enabled = !saving,
                            label = { Text("订阅内容") }, placeholder = { Text("YAML / JSON / Base64 / vless:// 等分享链接，可多行粘贴") }, minLines = 5, maxLines = 10)
                        Text(if (type == "手机订阅") "在手机本地解析后上传静态节点快照；没有远程地址，不自动拉取更新。" else "解析后作为 CF 节点条目保存；不是远程订阅，不自动更新。", style = MaterialTheme.typography.bodySmall)
                    } else {
                        OutlinedTextField(value = url, onValueChange = { url = it; inputError = null }, modifier = Modifier.fillMaxWidth(), enabled = !saving, label = { Text("订阅地址") }, singleLine = true)
                        Text(if (type == "手机订阅") "由手机拉取，上传到CF保存快照" else "由CF直接请求上游订阅", style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedTextField(value = prefix, onValueChange = { prefix = it }, modifier = Modifier.fillMaxWidth(), enabled = !saving, label = { Text("前缀（可选）") }, singleLine = true)
                    val displayedError = inputError ?: error
                    if (!displayedError.isNullOrBlank()) Text(displayedError, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                Button(enabled = !saving, onClick = {
                    if (pasteMode) {
                        if (pasted.isBlank()) inputError = "请粘贴订阅内容"
                        else if (pasted.length > 2_000_000) inputError = "粘贴内容不能超过200万字符"
                        else onSave(type, pasted.trim(), prefix.trim(), true)
                    } else {
                        val cleanUrl = url.trim()
                        val valid = runCatching {
                            val parsed = URI(cleanUrl)
                            require(parsed.scheme?.lowercase() in listOf("http", "https") && !parsed.host.isNullOrBlank() && parsed.rawUserInfo == null)
                        }.isSuccess
                        if (!valid) inputError = "请输入有效的HTTP或HTTPS订阅链接"
                        else onSave(type, cleanUrl, prefix.trim(), false)
                    }
                }) { Text(if (saving) "保存中…" else "保存") }
            },
            dismissButton = { TextButton(enabled = !saving, onClick = onClose) { Text("取消") } }
        )
    }

    @Composable
    private fun SubscriptionUploaderApp() {
        val savedCredentials = remember { readCredentials() }
        var base by remember { mutableStateOf(savedCredentials?.optString("base")?.takeIf { it.isNotBlank() } ?: (prefs.getString("base", "") ?: "")) }
        var username by remember { mutableStateOf(savedCredentials?.optString("user")?.takeIf { it.isNotBlank() } ?: (prefs.getString("username", "") ?: "")) }
        var password by remember { mutableStateOf(savedCredentials?.optString("password", "") ?: "") }
        var passwordVisible by remember { mutableStateOf(false) }
        var token by remember { mutableStateOf(savedCredentials?.optString("token", "") ?: prefs.getString("token", "") ?: "") }
        var mode by remember { mutableStateOf("手机订阅") }
        var sources by remember { mutableStateOf(emptyList<Source>()) }
        var mobileCache by remember { mutableStateOf(emptyList<Source>()) }
        var cfCache by remember { mutableStateOf(emptyList<Source>()) }
        var uaList by remember { mutableStateOf(prefs.getString("uas", "mihomo\nclash-verge/v2.3.5\nclash.meta\nclash") ?: "mihomo") }
        var message by remember { mutableStateOf("请输入 CF Worker 地址并登录") }
        var logOpen by remember { mutableStateOf(false) }
        var searchOpen by remember { mutableStateOf(false) }
        var searchText by remember { mutableStateOf("") }
        var loading by remember { mutableStateOf(false) }
        var addOpen by remember { mutableStateOf(false) }
        var addSaving by remember { mutableStateOf(false) }
        var addError by remember { mutableStateOf<String?>(null) }
        var configVisible by remember { mutableStateOf(token.isBlank()) }
        var autoRestored by remember { mutableStateOf(false) }

        val listState = rememberLazyListState()
        val haptic = LocalHapticFeedback.current
        val orderKey = orderStorageKey(base, username, mode)
        var cardOrder by remember(orderKey, sources) { mutableStateOf(emptyList<String>()) }
        var draggedId by remember(orderKey) { mutableStateOf<String?>(null) }
        var dragStartTop by remember(orderKey) { mutableStateOf(0f) }
        var dragDistance by remember(orderKey) { mutableStateOf(0f) }
        var dragCenter by remember(orderKey) { mutableStateOf(0f) }
        val rank = cardOrder.withIndex().associate { it.value to it.index }
        val orderedSources = sources.sortedBy { rank[sourceOrderId(it)] ?: Int.MAX_VALUE }
        val visibleSources = orderedSources.filter { searchText.isBlank() || it.prefix.contains(searchText, true) }
        val currentOrdered by rememberUpdatedState(orderedSources)
        val currentVisible by rememberUpdatedState(visibleSources)
        val allowReorder by rememberUpdatedState(!loading && !addSaving)

        fun persistCardOrder() {
            val initial = sources.toList()
            val byId = initial.associateBy { sourceOrderId(it) }
            val desired = cardOrder.mapNotNull { byId[it] }
            if (desired.size != initial.size || desired == initial) return
            val requestedMode = mode
            val server = base
            val cookie = token
            val expected = JSONArray()
            val order = JSONArray()
            initial.forEach { expected.put(if (it.isCf) it.stored else it.id) }
            desired.forEach { order.put(if (it.isCf) it.stored else it.id) }
            loading = true
            executor.execute {
                try {
                    activeBase = server; activeToken = cookie
                    api("/api/reorder", JSONObject().put("kind", if (requestedMode == "CF订阅") "cf" else "mobile").put("expected", expected).put("order", order))
                    runOnUiThread {
                        if (requestedMode == "CF订阅") cfCache = desired else mobileCache = desired
                        if (mode == requestedMode) sources = desired
                        message = "排序已保存到CF，清除应用数据后重新登录仍可恢复"
                        loading = false
                    }
                } catch (_: Exception) {
                    runOnUiThread {
                        cardOrder = emptyList()
                        message = "云端排序保存失败，已恢复原顺序；请刷新列表后重试"
                        loading = false
                    }
                }
            }
        }
        fun moveDraggedCard() {
            val id = draggedId ?: return
            val target = listState.layoutInfo.visibleItemsInfo.firstOrNull { item ->
                item.key is String && item.key != id &&
                    currentVisible.any { sourceOrderId(it) == item.key } &&
                    dragCenter >= item.offset && dragCenter < item.offset + item.size
            } ?: return
            val ids = currentOrdered.map { sourceOrderId(it) }.toMutableList()
            val from = ids.indexOf(id)
            val to = ids.indexOf(target.key as? String ?: return)
            if (from >= 0 && to >= 0 && from != to) {
                ids.add(to, ids.removeAt(from))
                cardOrder = ids
            }
        }
        fun finishCardDrag() {
            if (draggedId != null) persistCardOrder()
            draggedId = null
            dragDistance = 0f
        }
        LaunchedEffect(draggedId) {
            while (isActive && draggedId != null) {
                val layout = listState.layoutInfo
                val edge = 100f
                val speed = when {
                    dragCenter < layout.viewportStartOffset + edge -> -18f
                    dragCenter > layout.viewportEndOffset - edge -> 18f
                    else -> 0f
                }
                if (speed != 0f) {
                    val consumed = listState.scrollBy(speed)
                    dragStartTop -= consumed
                    moveDraggedCard()
                }
                delay(16)
            }
        }

        fun reload(refreshTraffic: Boolean = false) {
            if (loading || addSaving) return
            if (base.isBlank() || token.isBlank()) { message = "请先登录"; return }
            val requestedMode = mode
            val server = base
            val cookie = token
            activeBase = server; activeToken = cookie; loading = true
            executor.execute {
                try {
                    if (requestedMode == "手机订阅") {
                        val current = readMobileSources()
                        if (!refreshTraffic) {
                            runOnUiThread { mobileCache = current; sources = current; loading = false; message = "手机列表已更新" }
                            return@execute
                        }
                        var ok = 0
                        var failed = 0
                        for (source in current.filter { it.enabled && !it.inline }) {
                            try { uploadMobileBest(source, uaList.lines()); ok++ } catch (_: Exception) { failed++ }
                        }
                        val latest = readMobileSources()
                        runOnUiThread { sources = latest; mobileCache = latest; message = "手机订阅刷新完成：成功 $ok，失败 $failed"; loading = false }
                        return@execute
                    }
                    val data = readCfSources()
                    runOnUiThread { if (mode == requestedMode) { sources = data; cfCache = data } }
                    var successes = 0
                    var failures = 0
                    val results = if (refreshTraffic && requestedMode == "CF订阅") {
                        data.map { source ->
                            if (!source.enabled || (!source.url.startsWith("https://") && !source.url.startsWith("http://"))) source else {
                                try {
                                    val traffic = queryCfTraffic(source)
                                    successes++
                                    val updated = source.copy(traffic = traffic, queryTime = flowTime(traffic))
                                    runOnUiThread { if (mode == requestedMode) sources = sources.map { if (it.stored == source.stored) updated else it } }
                                    updated
                                } catch (_: Exception) { failures++; source }
                            }
                        }
                    } else data
                    runOnUiThread {
                        if (mode == requestedMode) {
                            cfCache = results
                            sources = results
                            message = if (refreshTraffic && requestedMode == "CF订阅") "CF流量更新：成功 $successes，失败 $failures；失败保留原缓存" else "已切换到$requestedMode"
                        }
                        loading = false
                    }
                } catch (_: Exception) { runOnUiThread { message = "读取失败，保留现有卡片与缓存"; loading = false } }
            }
        }

        LaunchedEffect(Unit) {
            if (!autoRestored && hasSavedLogin() && base.isNotBlank()) {
                autoRestored = true
                activeBase = base
                activeToken = token
                loading = true
                executor.execute {
                    try {
                        val mobileData = refreshExpiredMobileSources(readMobileSources())
                        val cfData = readCfSources()
                        runOnUiThread { mobileCache = mobileData; cfCache = cfData; sources = mobileData; message = "已自动恢复登录，已缓存手机和CF列表"; loading = false }
                    } catch (e: Exception) {
                        if ((e.message?.contains("HTTP 401") == true || token.isBlank()) && password.isNotBlank()) {
                            try {
                                val server = normalizedBase(base)
                                val cookie = openSession(server, username, password)
                                writeCredentials(server, username, password, cookie)
                                activeBase = server; activeToken = cookie
                                val mobileData = refreshExpiredMobileSources(readMobileSources())
                                val cfData = readCfSources()
                                runOnUiThread { base = server; token = cookie; mobileCache = mobileData; cfCache = cfData; sources = mobileData; message = "已自动续期登录，已缓存手机和CF列表"; loading = false }
                            } catch (_: Exception) {
                                runOnUiThread { configVisible = false; message = "登录凭据已保留；自动恢复失败，请检查网络或在登录配置中重新输入密码"; loading = false }
                            }
                        } else {
                            runOnUiThread { message = "暂时无法读取来源，未清除保存的登录状态"; loading = false }
                        }
                    }
                }
            }
        }
        MaterialTheme(colorScheme = darkColors()) {
            if (logOpen) {
                AlertDialog(
                    onDismissRequest = { logOpen = false },
                    title = { Text("更新日志") },
                    text = {
                        LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (updateLogs.isEmpty()) item { Text("本次启动后暂无更新记录") }
                            items(updateLogs) { line -> Text(line, style = MaterialTheme.typography.bodySmall) }
                        }
                    },
                    confirmButton = { TextButton(onClick = { logOpen = false }) { Text("关闭") } }
                )
            }
            if (addOpen) {
                AddSubscriptionDialog(
                    initialType = mode,
                    saving = addSaving,
                    error = addError,
                    onClose = { if (!addSaving) { addOpen = false; addError = null } },
                    onSave = { type, url, prefix, pasteMode ->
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
                                        if (pasteMode) addPastedSubscription(targetType, url, prefix)
                                        else if (targetType == "手机订阅") addMobile(url, prefix) else addCf(url, prefix)
                                        // The write succeeded: close the form even if subsequent list refresh fails.
                                        var refreshed: List<Source>? = null
                                        try {
                                            refreshed = if (targetType == "CF订阅") readCfSources() else readMobileSources()
                                        } catch (_: Exception) { }
                                        val resultList = refreshed
                                        runOnUiThread {
                                            mode = targetType
                                            if (resultList != null) {
                                                if (targetType == "CF订阅") cfCache = resultList else mobileCache = resultList
                                            }
                                            sources = if (targetType == "CF订阅") cfCache else mobileCache
                                            addOpen = false
                                            addSaving = false
                                            loading = false
                                            message = if (resultList != null) "已添加$targetType，已切换到$targetType" else "已添加$targetType，请点击刷新读取列表（KV同步可能有延迟），不要重复添加"
                                        }
                                    } catch (e: Exception) {
                                        runOnUiThread {
                                            addError = if (e is IllegalArgumentException) e.message ?: "输入内容无效" else "添加失败或未确认，请检查网络、Worker版本并刷新列表核对后再试"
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
                topBar = {
                    TopAppBar(
                        title = { Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.CloudUpload, null)
                            Text(" 订阅上传助手", fontWeight = FontWeight.Bold)
                        } },
                        actions = {
                            IconButton(onClick = { logOpen = true }) { Icon(Icons.Outlined.Description, "更新日志") }
                            IconButton(onClick = {
                                searchOpen = !searchOpen
                                if (!searchOpen) searchText = ""
                            }) { Icon(Icons.Outlined.Search, "搜索前缀") }
                        }
                    )
                },
                bottomBar = {
                    NavigationBar(containerColor = Color(0xFF172235)) {
                        NavigationBarItem(
                            selected = mode == "手机订阅",
                            enabled = !loading && !addSaving,
                            onClick = { mode = "手机订阅"; sources = mobileCache; message = "" },
                            icon = { Icon(Icons.Outlined.CloudUpload, contentDescription = null) },
                            label = { Text("手机订阅") }
                        )
                        NavigationBarItem(
                            selected = mode == "CF订阅",
                            enabled = !loading && !addSaving,
                            onClick = { mode = "CF订阅"; sources = cfCache; message = "" },
                            icon = { Icon(Icons.Outlined.Description, contentDescription = null) },
                            label = { Text("CF订阅") }
                        )
                    }
                },
                floatingActionButtonPosition = FabPosition.End,
                floatingActionButton = {
                    FloatingActionButton(
                        onClick = { if (!loading && !addSaving) reload(refreshTraffic = true) },
                        containerColor = if (loading || addSaving) Color(0xFF465267) else Color(0xFF35D4C2),
                        contentColor = Color(0xFF0B1220)
                    ) {
                        if (loading || addSaving) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp, color = Color(0xFFB4BDCA))
                        } else {
                            Icon(Icons.Outlined.Refresh, contentDescription = "刷新当前订阅列表")
                        }
                    }
                }
            ) { padding ->
                LazyColumn(Modifier.fillMaxSize().background(Color(0xFF0B1220)).padding(padding), state = listState, contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 96.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { configVisible = !configVisible }, modifier = Modifier.fillMaxWidth()) { Text(if (configVisible) "收起登录配置" else "登录") }
                        }
                    }
                    if (configVisible) item {
                        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF172235))) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("CF / 手机订阅管理", color = Color(0xFFB4BDCA))
                                OutlinedTextField(base, { if (base != it) { password = ""; token = "" }; base = it }, Modifier.fillMaxWidth(), label = { Text("CF管理地址") }, singleLine = true)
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
                                            val server = normalizedBase(base)
                                            val cookie = openSession(server, username, password)
                                            writeCredentials(server, username, password, cookie)
                                            activeBase = server
                                            activeToken = cookie
                                            runOnUiThread { base = server; token = cookie }
                                            val data = readMobileSources()
                                            val cfData = readCfSources()
                                            runOnUiThread { sources = data; mobileCache = data; cfCache = cfData; mode = "手机订阅"; configVisible = false; message = "登录成功，已缓存手机 ${data.size} 个、CF ${cfData.size} 个订阅"; loading = false }
                                        } catch (e: Exception) { runOnUiThread { message = "登录失败：${e.message}"; loading = false } }
                                    }
                                }, Modifier.fillMaxWidth()) { Text(if (loading) "处理中…" else "登录") }
                            }
                        }
                    }
                    item { SubscriptionSummaryCard(sources) }
                    item { Text(message, color = Color(0xFF9BE7B3)) }
                    if(searchOpen) item { OutlinedTextField(searchText,{searchText=it},Modifier.fillMaxWidth(),label={Text("按前缀筛选")},singleLine=true) }
                    item { Button(enabled = !loading && !addSaving, onClick={addError=null;addOpen=true},modifier=Modifier.fillMaxWidth()){Text("添加订阅")} }
                    items(visibleSources, key = { sourceOrderId(it) }) { source ->
                        val orderId = sourceOrderId(source)
                        Box(Modifier.fillMaxWidth()
                            .zIndex(if (draggedId == orderId) 1f else 0f)
                            .graphicsLayer {
                                if (draggedId == orderId) {
                                    val itemTop = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == orderId }?.offset ?: 0
                                    translationY = dragStartTop + dragDistance - itemTop
                                    shadowElevation = 16.dp.toPx()
                                }
                            }
                            .pointerInput(orderId, orderKey, listState) {
                                detectDragGesturesAfterLongPress(
                                    onDragStart = {
                                        if (allowReorder) {
                                            val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == orderId }
                                            if (item != null) {
                                                draggedId = orderId
                                                dragStartTop = item.offset.toFloat()
                                                dragDistance = 0f
                                                dragCenter = item.offset + item.size / 2f
                                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            }
                                        }
                                    },
                                    onDrag = { change, amount ->
                                        if (draggedId == orderId && allowReorder) {
                                            change.consume()
                                            dragDistance += amount.y
                                            dragCenter += amount.y
                                            moveDraggedCard()
                                        }
                                    },
                                    onDragEnd = { finishCardDrag() },
                                    onDragCancel = { finishCardDrag() }
                                )
                            }) {
                        SourceCard(source, onUpload = {
                            if (source.inline) {
                                message = "这是粘贴导入的静态快照，无需拉取；可在添加订阅中导入新内容"
                            } else if (!loading && !addSaving) {
                                activeBase = base; activeToken = token
                                val candidates = uaList.lines()
                                val requestedMode = mode
                                loading = true
                                executor.execute {
                                    try {
                                        if (source.isCf) {
                                            val flow = queryCfTraffic(source)
                                            runOnUiThread {
                                                cfCache = cfCache.map { if (it.url == source.url) it.copy(traffic = flow, queryTime = flowTime(flow)) else it }
                                                if (mode == requestedMode) sources = cfCache
                                                message = "CF流量已更新并保存缓存"
                                            }
                                        } else {
                                            val result = uploadMobileBest(source, candidates)
                                            val data = readMobileSources()
                                            runOnUiThread { mobileCache = data; if (mode == requestedMode) sources = data; message = result }
                                        }
                                    } catch (_: Exception) {
                                        runOnUiThread { message = "更新失败，已保留上次数据；请检查网络及上游流量信息" }
                                    } finally { runOnUiThread { loading = false } }
                                }
                            }
                        }, onEdit = { url, prefix ->
                            if (!loading && !addSaving) {
                                activeBase = base; activeToken = token; loading = true
                                executor.execute {
                                    try {
                                        if (source.isCf) updateCf(source, url, prefix, source.filterMatch, source.filterExclude) else updateMobile(source, url, prefix, source.filterMatch, source.filterExclude)
                                        runOnUiThread { loading = false; reload() }
                                    } catch (_: Exception) { runOnUiThread { loading = false; message = "保存失败，请刷新列表后核对" } }
                                }
                            }
                        }, onFilter = { match, exclude ->
                            if (!loading && !addSaving) { activeBase = base; activeToken = token; loading = true; executor.execute { try { if (source.isCf) updateCf(source, source.url, source.prefix, match, exclude) else updateMobile(source, source.url, source.prefix, match, exclude); runOnUiThread { loading = false; reload() } } catch (e: Exception) { runOnUiThread { loading = false; message = "筛选保存失败：${e.message}" } } } }
                        }, onToggle = { enabled ->
                            if (!loading && !addSaving) {
                                activeBase = base; activeToken = token; loading = true
                                executor.execute { try { if (source.isCf) updateCf(source, source.url, source.prefix, source.filterMatch, source.filterExclude, enabled) else updateMobile(source, source.url, source.prefix, source.filterMatch, source.filterExclude, enabled); runOnUiThread { loading = false; reload() } } catch (e: Exception) { runOnUiThread { loading = false; message = "状态保存失败：${e.message}" } } }
                            }
                        }, onDelete = {
                            if (!loading && !addSaving) {
                                activeBase = base; activeToken = token; loading = true
                                executor.execute {
                                    try {
                                        if (source.isCf) deleteCf(source) else deleteMobile(source)
                                        runOnUiThread { loading = false; reload() }
                                    } catch (_: Exception) { runOnUiThread { loading = false; message = "删除失败，请刷新列表后核对" } }
                                }
                            }
                        })
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun SourceCard(
        source: Source,
        onUpload: () -> Unit,
        onEdit: (String, String) -> Unit,
        onFilter: (String, String) -> Unit,
        onDelete: () -> Unit,
        onToggle: (Boolean) -> Unit
    ) {
        val total = source.traffic?.optDouble("total", 0.0) ?: 0.0
        val used = source.traffic?.optDouble("used", 0.0) ?: 0.0
        val hasTraffic = total.isFinite() && used.isFinite() && total > 0 && used >= 0
        val progress = if (hasTraffic) (used / total).coerceIn(0.0, 1.0).toFloat() else 0f
        val host = try { URI(source.url).host ?: "独立节点" } catch (_: Exception) { "独立节点" }
        var editing by remember(source.id, source.url, source.prefix) { mutableStateOf(false) }
        var confirming by remember(source.id) { mutableStateOf(false) }
        val refresh = onUpload
        if (confirming) {
            AlertDialog(
                onDismissRequest = { confirming = false },
                title = { Text("删除订阅") },
                text = { Text("从聚合移除此来源？") },
                confirmButton = { TextButton(onClick = { confirming = false; onDelete() }) { Text("删除") } },
                dismissButton = { TextButton(onClick = { confirming = false }) { Text("取消") } }
            )
        }
        Card(modifier = Modifier.fillMaxWidth().alpha(if (source.enabled) 1f else 0.55f), colors = CardDefaults.cardColors(containerColor = Color(0xFF172235), contentColor = if (source.enabled) Color(0xFFF5F7FA) else Color(0xFF9299A5))) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(text = source.prefix.ifBlank { host }, modifier = Modifier.weight(1f).clickable { editing = !editing }.padding(vertical = 8.dp), fontWeight = FontWeight.Bold, color = if (source.enabled) Color(0xFFF5F7FA) else Color(0xFF9299A5))
                    Switch(checked = source.enabled, onCheckedChange = onToggle, colors = SwitchDefaults.colors(checkedThumbColor = Color(0xFF20C997), checkedTrackColor = Color(0xFF20C997).copy(alpha = 0.38f), uncheckedThumbColor = Color(0xFF686F7A), uncheckedTrackColor = Color(0xFF343B46)))
                }
                if (editing) {
                    var url by remember(source.url) { mutableStateOf(source.url) }
                    var prefix by remember(source.prefix) { mutableStateOf(source.prefix) }
                    OutlinedTextField(url, { url = it }, Modifier.fillMaxWidth(), label = { Text("订阅地址") }, singleLine = true)
                    OutlinedTextField(prefix, { prefix = it }, Modifier.fillMaxWidth(), label = { Text("前缀") }, singleLine = true)
                    Button(onClick = { onEdit(url.trim(), prefix.trim()); editing = false }, modifier = Modifier.fillMaxWidth()) { Text("保存订阅") }
                    var filterMatch by remember(source.id, source.filterMatch) { mutableStateOf(source.filterMatch) }
                    var filterExclude by remember(source.id, source.filterExclude) { mutableStateOf(source.filterExclude) }
                    OutlinedTextField(filterMatch, { filterMatch = it }, Modifier.fillMaxWidth(), label = { Text("节点筛选 · 正则匹配") }, singleLine = true)
                    OutlinedTextField(filterExclude, { filterExclude = it }, Modifier.fillMaxWidth(), label = { Text("节点筛选 · 正则排除") }, singleLine = true)
                    Button(onClick = { onFilter(filterMatch, filterExclude) }, modifier = Modifier.fillMaxWidth()) { Text("保存节点筛选") }
                    Button(onClick = { confirming = true }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7A304B))) { Text("删除订阅") }
                }
                Text(
                    if (source.isCf) "查询时间：${if (source.queryTime > 0) chineseTime(source.queryTime) else "尚未查询"}"
                    else "快照节点：${source.nodeCount} · 上传时间：${if (source.uploadedAt > 0) chineseTime(source.uploadedAt) else "尚未上传"}",
                    color = (if (source.enabled) Color(0xFFB4BDCA) else Color(0xFF9299A5)), style = MaterialTheme.typography.bodySmall
                )
                Column(
                    modifier = Modifier.fillMaxWidth().clickable(enabled = source.enabled, onClick = refresh),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    LinearProgressIndicator(
                        progress = { progress }, modifier = Modifier.fillMaxWidth(),
                        color = if (source.enabled) Color(0xFF35D4C2) else Color(0xFF555B64), trackColor = if (source.enabled) Color(0xFF465267) else Color(0xFF292E36)
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(if (hasTraffic) "${formatBytes(used)} / ${formatBytes(total)}" else "尚无完整流量信息")
                        if (hasTraffic) Text(String.format(java.util.Locale.CHINA, "%.1f%%", progress * 100), color = if (source.enabled) Color(0xFFF2A9D1) else Color(0xFF9299A5), fontWeight = FontWeight.Bold)
                    }
                    if (hasTraffic) Text("剩余：${formatBytes((total - used).coerceAtLeast(0.0))}", color = (if (source.enabled) Color(0xFFB4BDCA) else Color(0xFF9299A5)))
                    val expiry = source.traffic?.optLong("expire", 0L) ?: 0L
                    Text("到期时间：${if (expiry > 0 && expiry <= Long.MAX_VALUE / 1000) chineseTime(expiry * 1000) else "上游未提供明确时间"}", style = MaterialTheme.typography.bodySmall)

                }
            }
        }
    }

    @Composable
    private fun SubscriptionSummaryCard(sources: List<Source>) {
        val now = System.currentTimeMillis() / 1000L
        val included = sources.filter { source ->
            val expiry = source.traffic?.optLong("expire", 0L) ?: 0L
            source.enabled && completeFlow(source.traffic) && (expiry <= 0L || expiry > now)
        }
        val total = included.sumOf { it.traffic!!.optDouble("total", 0.0) }
        val used = included.sumOf { it.traffic!!.optDouble("used", 0.0) }
        val valid = total.isFinite() && used.isFinite() && total > 0.0
        val progress = if (valid) (used / total).coerceIn(0.0, 1.0).toFloat() else 0f
        val nearest = sources.filter { it.enabled }.mapNotNull { source ->
            val expiry = source.traffic?.optLong("expire", 0L) ?: 0L
            if (expiry > now && expiry <= 8640000000000L) source to expiry else null
        }.minByOrNull { it.second }
        val expiredCount = sources.filter { it.enabled }.count {
            val expiry = it.traffic?.optLong("expire", 0L) ?: 0L
            expiry > 0L && expiry <= now
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF172235))) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("总流量", color = Color(0xFFB4BDCA))
                        Text(if (valid) String.format(java.util.Locale.CHINA, "%.1f%%", used / total * 100.0) else "—")
                    }
                    Text(if (valid) "${formatBytes(used)} / ${formatBytes(total)}" else "暂无完整流量信息", style = MaterialTheme.typography.headlineSmall)
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth(), color = Color(0xFF35D4C2), trackColor = Color(0xFF465267))
                    Text(if (valid) "剩余流量：${formatBytes((total - used).coerceAtLeast(0.0))}" else "点击订阅流量区域更新数据", color = Color(0xFFB4BDCA))
                    Text("当前列表 · 已计入 ${included.size}/${sources.size} 个订阅 · 不含已到期及流量不完整项", style = MaterialTheme.typography.bodySmall, color = Color(0xFFB4BDCA))
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Card(modifier = Modifier.weight(1f), colors = CardDefaults.cardColors(containerColor = Color(0xFF172235))) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("订阅", color = Color(0xFFB4BDCA))
                        Text("${sources.count { it.enabled }} / ${sources.size}", style = MaterialTheme.typography.headlineMedium)
                        Text("已启用 / 当前列表总数", style = MaterialTheme.typography.bodySmall, color = Color(0xFFB4BDCA))
                    }
                }
                Card(modifier = Modifier.weight(1f), colors = CardDefaults.cardColors(containerColor = Color(0xFF172235))) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("最近到期", color = Color(0xFFB4BDCA))
                        Text(nearest?.let { "${(it.second - now + 86399L) / 86400L} 天" } ?: "暂无", style = MaterialTheme.typography.headlineMedium)
                        Text(nearest?.first?.let { source -> source.prefix.ifBlank { runCatching { URI(source.url).host }.getOrNull() ?: "订阅" } } ?: "无未来到期信息", style = MaterialTheme.typography.bodySmall, color = Color(0xFFB4BDCA))
                        if (expiredCount > 0) Text("已到期 $expiredCount 个", style = MaterialTheme.typography.bodySmall, color = Color(0xFFF2A9D1))
                    }
                }
            }
        }
    }

    private fun formatBytes(bytes:Double):String=if(bytes<1099511627776.0)"%.2f GB".format(bytes/1073741824.0)else"%.2f TB".format(bytes/1099511627776.0)
    private fun darkColors()=darkColorScheme(primary=Color(0xFF35D4C2),secondary=Color(0xFF6C7CFF),background=Color(0xFF0B1220),surface=Color(0xFF172235))
}

// Kotlin application code; YAML syntax is handled by the existing SnakeYAML dependency.
private object SubscriptionReader {
    data class Parsed(val format: String, val nodes: List<JSONObject>, val skipped: Int)
    private val schemes = setOf("ss", "vmess", "vless", "trojan", "tuic", "anytls", "hysteria2", "hy2", "mieru", "socks5", "socks")
    private val schemeLine = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*://""")
    private val b64chars = Regex("""[A-Za-z0-9+/_-]+={0,2}""")
    private fun un64(raw: String): String {
        val compact = raw.filterNot { it.isWhitespace() }
        require(compact.matches(b64chars))
        val bytes = android.util.Base64.decode(compact.replace('-', '+').replace('_', '/'), android.util.Base64.DEFAULT)
        return Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString().trim().removePrefix("\uFEFF").trim()
    }
    private fun unescape(s: String) = java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
    private fun flag(s: String): Boolean = when (s.trim().lowercase()) {
        "true", "yes", "on", "1" -> true
        "false", "no", "off", "0" -> false
        else -> error("无效布尔值")
    }
    private fun params(s: String): Map<String, String> {
        val out = linkedMapOf<String, String>()
        for (pair in s.split('&')) {
            if (pair.isBlank()) continue
            val key = unescape(pair.substringBefore('='))
            val value = unescape(pair.substringAfter('=', ""))
            out[key] = if (key == "alpn" && out.containsKey(key)) out[key].orEmpty() + "," + value else value
        }
        return out
    }
    private fun Map<String, String>.firstValue(vararg keys: String): String? =
        keys.firstNotNullOfOrNull { key -> this[key]?.takeIf { it.isNotBlank() } }

    private fun transport(n: JSONObject, q: Map<String, String>) {
        val protocol = n.getString("type")
        val sec = q["security"].orEmpty().lowercase()
        if (protocol in setOf("vmess", "vless") && (sec in setOf("tls", "reality") || q["tls"]?.lowercase() in listOf("tls", "true", "1"))) n.put("tls", true)
        q.firstValue("sni", "servername", "peer")?.let { n.put(if (protocol in setOf("vmess", "vless")) "servername" else "sni", it) }
        q.firstValue("fp", "client-fingerprint")?.let { n.put("client-fingerprint", it) }
        q.firstValue("skip-cert-verify", "skipCertVerify", "skip_cert_verify", "allowInsecure", "allow_insecure", "insecure")?.let { n.put("skip-cert-verify", flag(it)) }
        q.firstValue("alpn")?.let { n.put("alpn", JSONArray(it.split(',').map { token -> token.trim() }.filter { token -> token.isNotEmpty() })) }
        if (protocol !in setOf("vless", "vmess", "trojan")) return
        if (protocol == "vless") {
            q["flow"]?.let { n.put("flow", it) }
            q["encryption"]?.let { n.put("encryption", it) }
        }
        if (sec == "reality" || q.containsKey("pbk")) {
            val key = q.firstValue("pbk", "public-key") ?: error("缺少Reality公钥")
            val opts = JSONObject().put("public-key", key)
            q.firstValue("sid", "short-id")?.let { opts.put("short-id", it) }
            n.put("tls", true).put("reality-opts", opts)
            if (!n.has("client-fingerprint")) n.put("client-fingerprint", "chrome")
        }
        val network = q.firstValue("type", "network", "net")?.lowercase() ?: "tcp"
        val path = q.firstValue("path") ?: "/"
        val host = q.firstValue("host")
        if (network != "tcp") n.put("network", network)
        when (network) {
            "tcp" -> require(q["headerType"].isNullOrBlank() || q["headerType"] == "none")
            "ws" -> {
                val opts = JSONObject().put("path", path)
                if (host != null) opts.put("headers", JSONObject().put("Host", host))
                q["ed"]?.toIntOrNull()?.let { opts.put("max-early-data", it) }
                q.firstValue("eh")?.let { opts.put("early-data-header-name", it) }
                n.put("ws-opts", opts)
            }
            "grpc" -> n.put("grpc-opts", JSONObject().put("grpc-service-name", q.firstValue("serviceName", "service-name", "path").orEmpty()))
            "h2", "http" -> {
                val opts = JSONObject()
                if (network == "h2") {
                    opts.put("path", path)
                    if (host != null) opts.put("host", JSONArray(host.split(',')))
                } else {
                    opts.put("path", JSONArray().put(path))
                    if (host != null) opts.put("headers", JSONObject().put("Host", JSONArray(host.split(','))))
                }
                n.put("$network-opts", opts)
            }
            "httpupgrade" -> {
                val opts = JSONObject().put("path", path).put("v2ray-http-upgrade", true)
                if (host != null) opts.put("headers", JSONObject().put("Host", host))
                n.put("network", "ws").put("ws-opts", opts)
            }
            else -> error("暂不支持的传输方式")
        }
    }

    private fun vmess(raw: String): JSONObject {
        val d = JSONObject(un64(unescape(raw)))
        val n = JSONObject().put("type", "vmess").put("name", d.optString("ps"))
            .put("server", d.getString("add")).put("port", d.getInt("port"))
            .put("uuid", d.getString("id")).put("alterId", d.optInt("aid", 0))
            .put("cipher", d.optString("scy").ifBlank { "auto" }).put("udp", true)
        val q = mutableMapOf<String, String>()
        for (key in d.keys().asSequence()) if (!d.isNull(key)) q[key] = d.optString(key)
        q["type"] = d.optString("net").ifBlank { "tcp" }
        d.optJSONArray("alpn")?.let { array -> q["alpn"] = (0 until array.length()).joinToString(",") { array.optString(it) } }
        transport(n, q)
        return n
    }

    private fun parseLink(line: String): JSONObject {
        val scheme = line.substringBefore("://").lowercase()
        require(scheme in schemes)
        val body = line.substringAfter("://")
        val label = unescape(body.substringAfter('#', ""))
        val plain = body.substringBefore('#')
        val q = params(plain.substringAfter('?', ""))
        var authority = plain.substringBefore('?')
        if (scheme == "vmess" && '@' !in authority) {
            val n = vmess(authority)
            if (label.isNotBlank()) n.put("name", label)
            return n
        }
        if (scheme == "ss" && '@' !in authority) authority = un64(unescape(authority))
        val serverPort = authority.substringAfterLast('@').substringBefore('/')
        val endpoint = URI("proxy://$serverPort")
        val server = endpoint.host?.removeSurrounding("[", "]") ?: error("无效地址")
        val port = if (endpoint.port == -1 && scheme !in setOf("ss", "mieru", "socks", "socks5")) 443 else endpoint.port
        val type = when (scheme) { "hy2" -> "hysteria2"; "socks" -> "socks5"; else -> scheme }
        val n = JSONObject().put("name", label).put("type", type).put("server", server).put("port", port).put("udp", true)
        val auth = authority.substringBeforeLast('@', "")
        val user = unescape(auth.substringBefore(':'))
        val pass = unescape(auth.substringAfter(':', ""))
        when (type) {
            "ss" -> {
                var value = unescape(auth)
                if (':' !in value) value = un64(value)
                require(':' in value)
                n.put("cipher", value.substringBefore(':')).put("password", value.substringAfter(':'))
                q.firstValue("plugin")?.let { plugin ->
                    val parts = plugin.split(';')
                    val kind = parts.first()
                    val opts = JSONObject()
                    for (piece in parts.drop(1)) {
                        if (piece.isEmpty()) continue
                        val key = piece.substringBefore('=')
                        val mapped = when (key) { "obfs" -> "mode"; "obfs-host" -> "host"; else -> key }
                        if ('=' in piece) opts.put(mapped, piece.substringAfter('=')) else opts.put(mapped, true)
                    }
                    val name = when (kind) { "simple-obfs", "obfs-local", "obfs" -> "obfs"; "v2ray-plugin" -> kind; else -> error("未知SS插件") }
                    n.put("plugin", name).put("plugin-opts", opts)
                }
                return n
            }
            "vless", "vmess" -> {
                n.put("uuid", user)
                if (type == "vmess") n.put("alterId", q["aid"]?.toIntOrNull() ?: 0).put("cipher", q["scy"] ?: "auto")
            }
            "trojan", "anytls", "hysteria2" -> {
                n.put("password", unescape(auth))
                if (type == "hysteria2") {
                    q.firstValue("obfs")?.takeUnless { it == "none" }?.let { n.put("obfs", it) }
                    q.firstValue("obfs-password", "obfsParam")?.let { n.put("obfs-password", it) }
                    q.firstValue("mport", "ports")?.let { n.put("ports", it) }
                    for (key in listOf("up", "down")) q.firstValue(key)?.let { n.put(key, it) }
                }
            }
            "tuic", "mieru", "socks5" -> {
                val userKey = if (type == "tuic") "uuid" else "username"
                if (auth.isNotBlank()) n.put(userKey, user).put("password", pass)
                if (type == "mieru") n.put("transport", (q["transport"] ?: "TCP").uppercase())
                if (type == "tuic") {
                    q.firstValue("congestion_control", "congestion-controller", "congestion_controller")?.let { n.put("congestion-controller", it) }
                    q.firstValue("udp_relay_mode", "udp-relay-mode")?.let { n.put("udp-relay-mode", it) }
                    for (key in listOf("disable-sni", "reduce-rtt", "fast-open")) q.firstValue(key, key.replace('-', '_'))?.let { n.put(key, flag(it)) }
                }
            }
        }
        transport(n, q)
        return n
    }

    private fun valid(node: JSONObject): Boolean {
        fun present(key: String) = !node.isNull(key) && node.optString(key).isNotBlank()
        if (!present("server") || !present("type") || node.optInt("port") !in 1..65535) return false
        return when (node.optString("type").lowercase()) {
            "ss" -> present("cipher") && present("password")
            "vless", "vmess" -> present("uuid")
            "anytls", "trojan", "hysteria2" -> present("password")
            "tuic" -> present("token") || (present("uuid") && present("password"))
            "mieru" -> present("username") && present("password")
            else -> true
        }
    }

    private fun yamlEntries(text: String): List<*> {
        val opts = org.yaml.snakeyaml.LoaderOptions().apply {
            setAllowDuplicateKeys(false)
            setMaxAliasesForCollections(30)
            setNestingDepthLimit(48)
            setCodePointLimit(2_000_000)
        }
        val dump = org.yaml.snakeyaml.DumperOptions()
        val yaml = org.yaml.snakeyaml.Yaml(org.yaml.snakeyaml.constructor.SafeConstructor(opts),
            org.yaml.snakeyaml.representer.Representer(dump), dump, opts)
        val root = yaml.load<Any?>(text)
        val items = if (root is Map<*, *>) root["proxies"] ?: (if (root.containsKey("type")) listOf(root) else null) else root
        return items as? List<*> ?: error("没有节点列表")
    }

    private class YamlJson {
        var budget = 100000
        fun convert(v: Any?, depth: Int = 0): Any {
            budget -= 1
            require(depth <= 40 && budget >= 0)
            return when (v) {
                null -> JSONObject.NULL
                is Map<*, *> -> JSONObject().also { out ->
                    for ((key, value) in v) {
                        require(key is String)
                        out.put(key, convert(value, depth + 1))
                    }
                }
                is List<*> -> JSONArray().also { out -> for (item in v) out.put(convert(item, depth + 1)) }
                is Number, is String, is Boolean -> requireNotNull(v)
                else -> error("不支持的YAML值")
            }
        }
    }

    // Full canonical content is the fingerprint; no short-hash collision risk.
    private fun contentFingerprint(node: JSONObject): String {
        fun canonical(value: Any?): String = when (value) {
            null, JSONObject.NULL -> "null"
            is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") { key ->
                JSONObject.quote(key) + ":" + canonical(value.get(key))
            }
            is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
            is String -> JSONObject.quote(value)
            else -> value.toString()
        }
        val content = JSONObject()
        for (key in node.keys()) {
            if (key != "name") content.put(key, if (key == "port") node.getInt(key) else node.get(key))
        }
        return canonical(content)
    }

    fun parse(input: String, level: Int = 0): Parsed {
        require(level <= 2 && input.length <= 2_000_000)
        val text = input.trim().removePrefix("\uFEFF").trim()
        require(text.isNotEmpty() && !text.startsWith('<'))
        val nodes = mutableListOf<JSONObject>()
        val seen = hashSetOf<String>()
        var skipped = 0
        fun collect(node: JSONObject) {
            require(valid(node))
            node.put("port", node.getInt("port"))
            if (node.isNull("name") || node.optString("name").isBlank()) node.put("name", node.getString("type") + "-" + node.getString("server"))
            val fingerprint = contentFingerprint(node)
            if (seen.add(fingerprint)) nodes.add(node)
        }
        val format: String
        val compact = text.filterNot { it.isWhitespace() }
        if (level < 2 && compact.isNotBlank() && compact.matches(b64chars)) {
            val inner = parse(un64(compact), level + 1)
            return inner.copy(format = "Base64 / " + inner.format)
        }
        val links = text.lineSequence().map { it.trim() }.filter { schemeLine.containsMatchIn(it) }.toList()
        if (links.isNotEmpty() && !Regex("""(?m)^\s*proxies\s*:""").containsMatchIn(text) && !text.startsWith('{') && !text.startsWith('[')) {
            format = "分享链接"
            for (link in links) try { collect(parseLink(link)) } catch (_: Exception) { skipped++ }
        } else {
            val jsonItems = try {
                when (text.first()) {
                    '{' -> JSONObject(text).let { it.optJSONArray("proxies") ?: if (it.has("type")) JSONArray().put(it) else null }
                    '[' -> JSONArray(text)
                    else -> null
                }
            } catch (_: Exception) { null }
            if (jsonItems != null) {
                format = "JSON"
                for (i in 0 until jsonItems.length()) try { collect(jsonItems.getJSONObject(i)) } catch (_: Exception) { skipped++ }
            } else {
                format = "YAML"
                val converter = YamlJson()
                for (item in yamlEntries(text)) {
                    try { collect(converter.convert(item) as JSONObject) } catch (_: Exception) { skipped++ }
                }
            }
        }
        return Parsed(format, nodes, skipped)
    }
}
