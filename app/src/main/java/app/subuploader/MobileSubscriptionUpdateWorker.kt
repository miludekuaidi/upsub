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

import android.content.ContextWrapper
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.WorkManager
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.Constraints
import androidx.work.NetworkType
import java.util.concurrent.TimeUnit

private data class BackgroundSource(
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

/** Android periodic work is inexact and may be delayed by system power management. */
class MobileSubscriptionUpdateWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result {
        if (isStopped) return Result.retry()
        return try {
            val outcome = MobileBackgroundClient(applicationContext).updateDueSources { isStopped }
            if (outcome) Result.success() else Result.retry()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val task = PeriodicWorkRequestBuilder<MobileSubscriptionUpdateWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(24, TimeUnit.HOURS)
                .setConstraints(constraints)
                .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                "mobile-subscription-update-24h-v1", ExistingPeriodicWorkPolicy.KEEP, task
            )
        }
    }
}

private class MobileBackgroundClient(context: Context) : ContextWrapper(context) {
    private val prefs by lazy { getSharedPreferences("compose_session", Context.MODE_PRIVATE) }
    private var activeBase = ""
    private var activeToken = ""

    fun updateDueSources(stopped: () -> Boolean): Boolean {
        val credentials = readCredentials() ?: return true
        activeBase = normalizedBase(credentials.optString("base"))
        val username = credentials.optString("user")
        val password = credentials.optString("password")
        if (username.isBlank() || password.isBlank()) return true
        // Establish a fresh session: the old cookie can expire between daily runs.
        activeToken = openSession(activeBase, username, password)
        writeCredentials(activeBase, username, password, activeToken)
        val sources = readMobileSources().filter { it.enabled && !it.inline }
        val uas = prefs.getString("uas", "mihomo\nclash.meta").orEmpty().lines()
        var allSucceeded = true
        for (source in sources) {
            if (stopped()) return false
            val key = cfCacheKey("auto-mobile:" + source.id + ":" + source.url)
            val last = maxOf(source.uploadedAt, prefs.getLong(key, 0L))
            val now = System.currentTimeMillis()
            val refreshAfterHours = prefs.getLong("mobile-auto-refresh-hours", 24L).coerceIn(1L, 720L)
            val refreshAfterMs = TimeUnit.HOURS.toMillis(refreshAfterHours)
            if (last > 0L && now >= last && now - last < refreshAfterMs) continue
            try {
                uploadMobileBest(source, uas)
                prefs.edit().putLong(key, System.currentTimeMillis()).apply()
            } catch (_: Exception) {
                allSucceeded = false
            }
        }
        if (allSucceeded) prefs.edit().putLong("mobile-auto-last-success", System.currentTimeMillis()).apply()
        return allSucceeded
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

    private fun readCredentials(): JSONObject? = try {
        val saved = prefs.getString("credentials-v1", null)
        if (saved == null) null else {
            val iv = prefs.getString("credentials-iv-v1", null) ?: error("Missing IV")
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, secureKey(), javax.crypto.spec.GCMParameterSpec(128, android.util.Base64.decode(iv, android.util.Base64.DEFAULT)))
            JSONObject(String(cipher.doFinal(android.util.Base64.decode(saved, android.util.Base64.DEFAULT)), Charsets.UTF_8))
        }
    } catch (_: Exception) { null }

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

    private fun readMobileSources(): List<BackgroundSource> {
        val response = JSONObject(request(activeBase, "/api/mobile/list", "GET", token = activeToken))
        val array = response.optJSONArray("sources") ?: throw Exception(response.optString("message", "没有返回手机来源"))
        return sourceArray(array, false)
    }

    private fun readCfSources(): List<BackgroundSource> {
        val array = JSONArray(request(activeBase, "/api/list", "GET", token = activeToken))
        return buildList {
            for (i in 0 until array.length()) {
                val stored = array.optString(i)
                val wrapped = try { JSONObject(stored) } catch (_: Exception) { JSONObject().put("value", stored) }
                val value = wrapped.optString("value", stored)
                val cached = readCfCache(value)
                add(BackgroundSource("cf-$i", value, wrapped.optString("prefix", ""), 0, 0, cached?.optJSONObject("traffic"), stored, true, cached?.optLong("time") ?: 0L, wrapped.optString("filterMatch"), wrapped.optString("filterExclude"), wrapped.optBoolean("enabled", true)))
            }
        }
    }

    private fun sourceArray(array: JSONArray, cf: Boolean): List<BackgroundSource> = buildList {
        for (i in 0 until array.length()) {
            val item = array.getJSONObject(i)
            add(BackgroundSource(item.optString("id"), item.optString("url"), item.optString("prefix"), item.optInt("nodeCount"), item.optLong("uploadedAt"), item.optJSONObject("traffic"), if (cf) item.toString() else "", cf, 0L, item.optString("filterMatch"), item.optString("filterExclude"), item.optBoolean("enabled", true), item.optBoolean("inline", false)))
        }
    }

    private fun addPastedSubscription(type: String, content: String, prefix: String) {
        require(content.length <= 2_000_000) { "粘贴内容不能超过200万字符" }
        val parsed = try { BackgroundSubscriptionReader.parse(content) } catch (_: Exception) {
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
        recordUpdate(BackgroundSource("import", "", prefix, parsed.nodes.size, 0L, null),
            "粘贴导入：" + parsed.format + "，有效 " + parsed.nodes.size + "，跳过 " + parsed.skipped)
    }

    private fun addMobile(url: String, prefix: String) { api("/api/mobile/add", JSONObject().put("url", url).put("prefix", prefix)) }
    private fun addCf(url: String, prefix: String) { api("/api/add", JSONObject().put("link", url).put("prefix", prefix)) }
    private fun recordUpdate(source: BackgroundSource, summary: String) {
        // Persist only a generic status; never store subscription URLs or credentials in background logs.
        prefs.edit().putLong("mobile-auto-last-event", System.currentTimeMillis()).apply()
    }

    private fun usableHeader(header: String): Boolean {
        val fields = header.split(';').associate { part ->
            part.substringBefore('=').trim().lowercase() to part.substringAfter('=', "").trim().toLongOrNull()
        }
        return (fields["total"] ?: 0L) > 0L && (fields["upload"] ?: -1L) >= 0L && (fields["download"] ?: -1L) >= 0L
    }

    private fun uploadMobileBest(source: BackgroundSource, candidates: List<String>): String {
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
                val parsed = BackgroundSubscriptionReader.parse(body)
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

    private fun updateMobile(source: BackgroundSource, url: String, prefix: String, match: String, exclude: String, enabled: Boolean = source.enabled) {
        val next = url.trim()
        val target = URI(next)
        require(target.scheme?.lowercase() in listOf("http", "https") && !target.host.isNullOrBlank() && target.rawUserInfo == null) { "订阅地址无效" }
        api("/api/mobile/update", JSONObject().put("id", source.id).put("url", next).put("prefix", prefix.trim()).put("filterMatch", match).put("filterExclude", exclude).put("enabled", enabled))
        recordUpdate(source, if (next == source.url) "手机订阅前缀已保存" else "手机订阅地址已更新，旧快照已清除")
    }

    private fun deleteMobile(source: BackgroundSource) {
        api("/api/mobile/delete", JSONObject().put("id", source.id))
    }

    private fun currentCfIndex(source: BackgroundSource): Int { val array=JSONArray(request(activeBase,"/api/list","GET",token=activeToken)); for(i in 0 until array.length()) if(array.optString(i)==source.stored)return i; throw Exception("CF订阅列表已变化，请先刷新") }
    private fun updateCf(source: BackgroundSource, url: String, prefix: String, match: String, exclude: String, enabled: Boolean = source.enabled) {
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
    private fun deleteCf(source: BackgroundSource) { val index=currentCfIndex(source); api("/api/delete",JSONObject().put("index",index).put("value",source.stored)) }
    private fun queryCfTraffic(source: BackgroundSource): JSONObject {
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

}

private object BackgroundSubscriptionReader {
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
            val encoded = requireNotNull(node.toString())
            if (seen.add(encoded)) nodes.add(node)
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
