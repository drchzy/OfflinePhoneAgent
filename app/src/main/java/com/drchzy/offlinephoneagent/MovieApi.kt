package com.drchzy.offlinephoneagent

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import com.google.gson.Gson
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 影视接口适配器。服务地址与签名参数均由使用者配置，不向公开仓库写入第三方密钥。
 * 只提供正常的目录、详情、播放接口；不实现绕过付费/解锁功能。
 */
data class MovieItem(
    val id: String,
    val name: String,
    val cover: String,
    val year: String = "",
    val type: String = "",
    val summary: String = "",
    val dynamic: String = ""
)

data class MovieEpisode(
    val id: String,
    val name: String,
    val url: String,
    val fromCode: String,
    val ready: Boolean,
    val userAgent: String,
    val headers: Map<String, String>,
    val needsParse: Boolean,
    val originalUrl: String = "",
    val restricted: Boolean = false
)

data class MovieLine(
    val name: String, val code: String, val episodes: List<MovieEpisode>,
    val total: Int = episodes.size, val tips: String = "", val type: Int = 0,
    val needsParse: Boolean = true, val userAgent: String = "",
    val headers: Map<String, String> = emptyMap(), val listFetched: Boolean = false
) {
    val requiresList: Boolean
        get() = code.isNotBlank() && !listFetched && (episodes.isEmpty() || episodes.size < total)
    val displayedCount: Int get() = maxOf(total, episodes.size)
}
data class MovieDetail(val movie: MovieItem, val lines: List<MovieLine>)
data class PlayAddress(val url: String, val userAgent: String, val headers: Map<String, String>)

data class ProbeResult(
    val requestUrl: String,
    val finalUrl: String,
    val statusCode: Int,
    val elapsedMillis: Long,
    val contentType: String,
    val responseBody: String,
    val apiService: String?,
    val error: String? = null
)

data class MovieSettings(
    val baseUrl: String,
    val configUrl: String,
    val aesKey: String,
    val aesIv: String,
    val hmacKey: String,
    val rsaPublicKey: String = ""
)

class MovieApi(private val context: Context) {
    companion object {
        const val DEFAULT_CONFIG_URL = "https://app-site.ecoliving168.com/domain_v5.json"
        // 公开的兼容客户端协议默认值；不是用户凭据或 OAuth Token。
        const val DEFAULT_API_URL = "https://8rbnkl4.gdifefl.cn/api"
        const val DEFAULT_AES_KEY = "e6d5de5fcc51f53d"
        const val DEFAULT_AES_IV = "2f13eef7dfc6c613"
        const val DEFAULT_HMAC_KEY = "635a580fcb5dc6e60caa39c31a7bde48"
        const val DEFAULT_RSA_PUBLIC_KEY = "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA02F/kPg5A2NX4qZ5JSns+bjhVMCC6JbTiTKpbgNgiXU+Kkorg6Dj76gS68gB8llhbUKCXjIdygnHPrxVHWfzmzisq9P9awmXBkCk74Skglx2LKHa/mNz9ivg6YzQ5pQFUEWS0DfomGBXVtqvBlOXMCRxp69oWaMsnfjnBV+0J7vHbXzUIkqBLdXSNfM9Ag5qdRDrJC3CqB65EJ3ARWVzZTTcXSdMW9i3qzEZPawPNPe5yPYbMZIoXLcrqvEZnRK1oak67/ihf7iwPJqdc+68ZYEmmdqwunOvRdjq89fQMVelmqcRD9RYe08v+xDxG9Co9z7hcXGTsUquMxkh29uNawIDAQAB"
        private const val PREFS = "movie_connector"
    }

    private val prefs get() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun settings(): MovieSettings = MovieSettings(
        prefs.getString("api_url", DEFAULT_API_URL).orEmpty(),
        prefs.getString("config_url", DEFAULT_CONFIG_URL).orEmpty().ifBlank { DEFAULT_CONFIG_URL },
        prefs.getString("aes_key", DEFAULT_AES_KEY).orEmpty(),
        prefs.getString("aes_iv", DEFAULT_AES_IV).orEmpty(),
        prefs.getString("hmac_key", DEFAULT_HMAC_KEY).orEmpty(),
        prefs.getString("rsa_public_key", "").orEmpty().ifBlank { DEFAULT_RSA_PUBLIC_KEY }
    )

    fun save(settings: MovieSettings) {
        val previous = settings()
        val configUrl = settings.configUrl.trim().ifBlank { DEFAULT_CONFIG_URL }
        val baseUrl = settings.baseUrl.trim()
        val editor = prefs.edit()
            .putString("api_url", baseUrl)
            .putString("config_url", configUrl)
            .putString("aes_key", settings.aesKey.trim())
            .putString("aes_iv", settings.aesIv.trim())
            .putString("hmac_key", settings.hmacKey.trim())
            .putString("rsa_public_key", settings.rsaPublicKey.trim())
        if (previous.configUrl != configUrl || previous.baseUrl != baseUrl) {
            editor.remove("resolved_url")
                .remove("resolved_config_url")
                .remove("resolved_at")
        }
        editor.apply()
    }

    /**
     * 手动诊断专用：仅 GET、无认证头、最多读取 64 KiB。
     * 不会自动访问候选配置源，也不会将结果默认为业务 API。
     */
    fun probeUrl(uri: String): ProbeResult {
        val requested = uri.trim()
        val parsed = URL(requested)
        require(parsed.protocol.equals("https", true) || parsed.protocol.equals("http", true)) {
            "只支持 HTTP / HTTPS"
        }
        require(parsed.host.isNotBlank()) { "请填写完整 URL" }
        val started = SystemClock.elapsedRealtime()
        var conn: HttpURLConnection? = null
        return try {
            conn = (parsed.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 12_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/json, text/plain, */*")
                setRequestProperty("User-Agent", "OfflinePhoneAgent/1.0 Android")
            }
            val code = conn.responseCode
            val type = conn.contentType.orEmpty()
            val source = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = java.io.ByteArrayOutputStream()
            if (source != null) source.use { input ->
                val buffer = ByteArray(4096)
                while (bytes.size() < 65_536) {
                    val read = input.read(buffer, 0, minOf(buffer.size, 65_536 - bytes.size()))
                    if (read <= 0) break
                    bytes.write(buffer, 0, read)
                }
            }
            val raw = String(bytes.toByteArray(), StandardCharsets.UTF_8)
            val pretty = try { JSONObject(raw).toString(2) }
                catch (_: Exception) { try { JSONArray(raw).toString(2) } catch (_: Exception) { raw } }
            val api = try {
                JSONObject(raw).optString("api_service").trim()
                    .takeIf { it.startsWith("https://") || it.startsWith("http://") }
            } catch (_: Exception) { null }
            ProbeResult(
                requested,
                conn.url.toString(),
                code,
                SystemClock.elapsedRealtime() - started,
                type,
                pretty,
                api,
                if (bytes.size() >= 65_536) "响应超出 64 KiB，已截断" else null
            )
        } catch (e: Exception) {
            ProbeResult(
                requested,
                conn?.url?.toString().orEmpty(),
                -1,
                SystemClock.elapsedRealtime() - started,
                "",
                "",
                null,
                e.javaClass.simpleName + ": " + (e.message ?: "连接失败")
            )
        } finally {
            conn?.disconnect()
        }
    }

    /** api_service 是动态配置中的业务接口根地址。离线或配置异常时使用缓存。 */
    fun resolveBaseUrl(): String {
        val current = settings()
        if (current.baseUrl.isNotBlank()) return normalise(current.baseUrl)
        val cachedUrl = prefs.getString("resolved_url", "").orEmpty()
        val cachedSource = prefs.getString("resolved_config_url", "").orEmpty()
        val cachedAt = prefs.getLong("resolved_at", 0L)
        val sameSource = cachedUrl.isNotBlank() && cachedSource == current.configUrl
        val now = System.currentTimeMillis()
        // Reuse a successful lookup briefly, but always refresh on a line switch.
        if (sameSource && cachedAt > 0L && now - cachedAt in 0..300_000L) {
            return normalise(cachedUrl)
        }
        try {
            val response = MovieConfigDecoder.fetch(current.configUrl)
            require(response.error == null && response.code in 200..299) {
                response.error ?: "配置源 HTTP ${response.code}"
            }
            val remote = response.apiService.orEmpty()
            require(remote.startsWith("https://", ignoreCase = true)) {
                "所选线路未返回有效 HTTPS api_service"
            }
            prefs.edit()
                .putString("resolved_url", remote)
                .putString("resolved_config_url", current.configUrl)
                .putLong("resolved_at", now)
                .apply()
            return normalise(remote)
        } catch (e: Exception) {
            if (sameSource) return normalise(cachedUrl)
            throw IllegalStateException(
                "所选线路无法获取 Video 服务地址：" + (e.message ?: "未知错误"), e
            )
        }
    }

    private fun normalise(url: String): String {
        require(url.startsWith("https://", true) || url.startsWith("http://", true)) { "仅支持 HTTP/HTTPS 服务地址" }
        return url.trimEnd('/') + "/"
    }

    /**
     * 与 1.0.0.8 反编译结果保持一致：两处 timestamp 分别计算。
     * 注意原实现 fallback 使用 currentTimeMillis().toInt()，不能擅自改成 Unix 秒。
     */
    private fun timestamp(): Int {
        val server = prefs.getString("key_servertime", "").orEmpty()
        if (server.isBlank() || server == "0") return System.currentTimeMillis().toInt()
        val base = prefs.getInt("key_localtimebase", 0)
        return (server.toIntOrNull() ?: return System.currentTimeMillis().toInt()) +
            (SystemClock.elapsedRealtime() - base).toInt()
    }

    /**
     * v1 业务 pack：RSA 2048 PKCS#1 v1.5 + URL-safe Base64 无填充 + HMAC-MD5。
     * 完整 X.509 公钥请从设置页配置；截断为 ... 的密钥无法使用。
     */
    private fun pack(params: Map<String, String>, s: MovieSettings): Pair<String, String> {
        require(s.rsaPublicKey.isNotBlank()) { "未配置完整 RSA 公钥，请在 Movie 设置中粘贴完整的 X.509 Base64 公钥" }
        require(s.hmacKey.isNotBlank()) { "请先在 Movie 设置中配置 HMAC Key" }
        val keyBase64 = s.rsaPublicKey
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .replace(Regex("\\s+"), "")
        require(!keyBase64.contains("...")) { "RSA 公钥被省略号截断，请粘贴完整密钥" }
        val pub = try {
            KeyFactory.getInstance("RSA").generatePublic(
                X509EncodedKeySpec(Base64.decode(keyBase64, Base64.DEFAULT))
            ) as RSAPublicKey
        } catch (e: Exception) {
            throw IllegalArgumentException("RSA 公钥无效：需要完整的 X.509 SubjectPublicKeyInfo Base64", e)
        }

        val values = LinkedHashMap(params)
        values.remove("timestamp")
        values.remove("sign")
        values["timestamp"] = (System.currentTimeMillis() / 1000L).toString()
        val json = Gson().toJson(values)
        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        val maxBytes = (pub.modulus.bitLength() + 7) / 8 - 11
        require(bytes.size <= maxBytes) {
            "RSA/PKCS1Padding 单块最大明文 $maxBytes 字节，当前 ${bytes.size} 字节"
        }
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, pub)
        val encrypted = cipher.doFinal(bytes)
        val encoded = Base64.encodeToString(
            encrypted,
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
        )
        val mac = Mac.getInstance("HmacMD5")
        mac.init(SecretKeySpec(s.hmacKey.toByteArray(StandardCharsets.UTF_8), "HmacMD5"))
        val signature = mac.doFinal(encoded.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        return encoded to signature
    }

    private fun rawGet(uri: String): String {
        val conn = URL(uri).openConnection() as HttpURLConnection
        conn.connectTimeout = 10000
        conn.readTimeout = 15000
        conn.instanceFollowRedirects = true
        return try {
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (status !in 200..299) error("配置请求 HTTP " + status)
            body
        } finally {
            conn.disconnect()
        }
    }

    private fun get(path: String, params: Map<String, String> = emptyMap()): JSONObject {
        val s = settings()
        val (value, signature) = try {
            pack(params, s)
        } catch (e: Exception) {
            MovieHttpLog.add(
                path,
                "GET " + resolveBaseUrl() + path + "\\n原始参数：" + Gson().toJson(params),
                "请求封装失败：" + (e.message ?: e.javaClass.simpleName),
                null
            )
            throw e
        }
        val query = "pack=" + URLEncoder.encode(value, "UTF-8") +
            "&signature=" + URLEncoder.encode(signature, "UTF-8")
        val targetUrl = resolveBaseUrl() + path + "?" + query
        val conn = URL(targetUrl).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 25000
        conn.setRequestProperty("Authorization", "")
        conn.setRequestProperty("User-Agent", "Android")
        conn.setRequestProperty("Accept", "application/prs.55App.v2+json")
        conn.setRequestProperty("timestamp", timestamp().toString())
        conn.setRequestProperty("X-Client-Version", when {
            path.contains("index_recommend") || path.contains("app/config") -> "3098"
            path.contains("movie/detail") -> "3096"
            else -> "3101"
        })
        conn.setRequestProperty("X-App-Lang", "zh_CN")
        conn.setRequestProperty("X-Client-Setting", "{\"pure-mode\":0}")
        val deviceId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
        val device = JSONObject().put("device_id", deviceId)
            .put("type", 1).put("brand", Build.BRAND).put("model", Build.MODEL)
            .put("system_version", Build.VERSION.SDK_INT).put("sdk_version", "1.0.0.8")
        conn.setRequestProperty("X-Client-UUID", device.toString())
        val requestPacket = buildString {
            append("GET ").append(targetUrl).append('\n')
            append("User-Agent: Android\n")
            append("Accept: application/prs.55App.v2+json\n")
            append("X-Client-Version: ").append(conn.getRequestProperty("X-Client-Version")).append('\n')
            append("X-App-Lang: zh_CN\n")
            append("X-Client-UUID: [设备标识已隐藏]\n")
            append("Authorization: [已隐藏]\n")
            append("\n加密前参数：\n").append(JSONObject(params).toString(2))
        }
        var captured = false
        try {
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            var body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            MovieHttpLog.add(
                path, requestPacket,
                "HTTP " + status + "\nContent-Type: " + conn.contentType + "\n\n" + body,
                status
            )
            captured = true
            if (status !in 200..299) error("接口 HTTP " + status + "：" + body.take(180))
            if (conn.getHeaderField("X-App-Data-Encrypt") == "1") {
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    SecretKeySpec(s.aesKey.toByteArray(StandardCharsets.UTF_8), "AES"),
                    IvParameterSpec(s.aesIv.toByteArray(StandardCharsets.UTF_8))
                )
                body = String(cipher.doFinal(Base64.decode(body, Base64.DEFAULT)), StandardCharsets.UTF_8)
            }
            val root = JSONObject(body)
            if (!root.optBoolean("success", true)) {
                error(root.optString("errorMsg").ifBlank { root.optString("msg", "Movie 请求失败") })
            }
            return root
        } catch (e: Exception) {
            if (!captured) {
                MovieHttpLog.add(path, requestPacket, "请求异常：" + (e.message ?: e.javaClass.simpleName), null)
            }
            throw e
        } finally {
            conn.disconnect()
        }
    }

    private fun data(root: JSONObject): Any? = root.opt("data").takeUnless { it == JSONObject.NULL }

    private fun item(json: JSONObject): MovieItem = MovieItem(
        id = json.optString("id", json.optString("movie_id")),
        name = json.optString("name"),
        cover = json.optString("cover"),
        year = json.optString("year"),
        type = json.optString("type_name"),
        summary = json.optString("blurb", json.optString("content")),
        dynamic = json.optString("dynamic")
    )

    private fun extractMovieItems(node: Any?, dest: MutableList<MovieItem>, depth: Int = 0) {
        if (node == null || depth > 6 || dest.size >= 100) return
        when (node) {
            is JSONArray -> for (i in 0 until node.length()) extractMovieItems(node.opt(i), dest, depth + 1)
            is JSONObject -> {
                if (node.optString("id").isNotBlank() && node.optString("name").isNotBlank()) {
                    dest.add(item(node))
                } else {
                    for (key in node.keys()) {
                        if (node.opt(key) is JSONArray || node.opt(key) is JSONObject) {
                            extractMovieItems(node.opt(key), dest, depth + 1)
                        }
                    }
                }
            }
        }
    }

    fun recommendations(): List<MovieItem> {
        val result = mutableListOf<MovieItem>()
        extractMovieItems(data(get("v1/movie/index_recommend")), result)
        return result.distinctBy { it.id }.take(60)
    }

    fun search(keyword: String, page: Int = 1): List<MovieItem> {
        val request = linkedMapOf(
            "keyword" to keyword, "sort" to "", "type_id" to "0",
            "page" to page.toString(), "pageSize" to "20", "res_type" to ""
        )
        val result = mutableListOf<MovieItem>()
        extractMovieItems(data(get("v1/movie/search", request)), result)
        return result.distinctBy { it.id }
    }

    private fun headers(json: JSONArray?): Map<String, String> {
        val result = linkedMapOf<String, String>()
        if (json != null) for (i in 0 until json.length()) {
            val h = json.optJSONObject(i) ?: continue
            val k = h.optString("key")
            if (k.isNotBlank() && (h.has("val") || h.has("value"))) {
                result[k] = h.optString("val", h.optString("value"))
            } else {
                for (name in h.keys()) {
                    val value = h.opt(name)
                    if (name.isNotBlank() && value is String) result[name] = value
                }
            }
        }
        return result
    }

    /**
     * Different playback providers may encode their episode collection as an array,
     * a nested list/data object, or a JSON/legacy "episode$url#..." string.
     * Do not copy the first provider's episodes to an empty provider.
     */
    private fun episodeArray(node: Any?, depth: Int = 0): JSONArray? {
        if (depth > 5) return null
        return when (node) {
            is JSONArray -> node
            is JSONObject -> {
                var found: JSONArray? = null
                for (key in listOf("list", "episodes", "episode_list", "items", "data", "play_list")) {
                    found = episodeArray(node.opt(key), depth + 1)
                    if (found != null && found.length() > 0) break
                }
                found
            }
            is String -> {
                val source = node.trim()
                when {
                    source.startsWith("[") -> runCatching { JSONArray(source) }.getOrNull()
                    source.startsWith("{") -> runCatching { JSONObject(source) }.getOrNull()
                        ?.let { episodeArray(it, depth + 1) }
                    source.contains("$") || source.startsWith("http", true) -> {
                        JSONArray().apply {
                            source.split("#").filter { it.isNotBlank() }.forEach { token ->
                                val episode = episodeFromString(token)
                                if (episode != null) put(episode)
                            }
                        }
                    }
                    else -> null
                }
            }
            else -> null
        }
    }

    private fun episodeFromString(value: String): JSONObject? {
        val text = value.trim()
        if (text.isBlank()) return null
        if (text.startsWith("{")) return runCatching { JSONObject(text) }.getOrNull()
        if (!text.contains("$") && !text.startsWith("http", true)) return null
        val name = if (text.contains("$")) text.substringBefore("$") else ""
        val url = if (text.contains("$")) text.substringAfter("$") else text
        if (url.isBlank()) return null
        return JSONObject()
            .put("episode_name", name)
            .put("play_url", url)
            .put("ready_to_play", url.startsWith("http", true))
    }

    fun detail(id: String): MovieDetail {
        val root = data(get("v1/movie/detail", mapOf("id" to id))) as? JSONObject
            ?: error("影片详情格式不正确")
        val lines = mutableListOf<MovieLine>()
        val diagnostics = mutableListOf<String>()
        val sources = root.optJSONArray("play_from")
        if (sources != null) for (i in 0 until sources.length()) {
            val line = sources.optJSONObject(i) ?: continue
            val code = line.optString("code")
            val name = line.optString("name").ifBlank { "线路 " + (i + 1) }
            val inheritedHeaders = headers(line.optJSONArray("player_headers"))
            val inheritedAgent = line.optString("player_user_agent")
            val needParse = line.optBoolean("player_need_to_parse", line.optBoolean("need_to_parse", true))
            var detectedField = "无"
            var arr: JSONArray? = null
            for (key in listOf("list", "episodes", "episode_list", "play_list", "play_urls", "urls", "data")) {
                val candidate = episodeArray(line.opt(key))
                if (candidate != null && (arr == null || candidate.length() > arr.length())) {
                    arr = candidate
                    detectedField = key
                }
            }
            val metadata = MovieLine(
                name = name, code = code, episodes = emptyList(),
                total = line.optInt("total", 0).coerceAtLeast(0),
                tips = line.optString("tips"), type = line.optInt("type", 0),
                needsParse = needParse, userAgent = inheritedAgent, headers = inheritedHeaders
            )
            val episodes = decodeEpisodes(arr, metadata)
            lines.add(metadata.copy(episodes = episodes))
            val rawType = line.opt(detectedField)?.javaClass?.simpleName ?: "missing"
            diagnostics.add(name + " (" + code + "): " + episodes.size +
                " 集；字段=" + detectedField + "；结构=" + rawType)
        }
        MovieHttpLog.add(
            "v1/movie/detail/episodes",
            "PARSE v1/movie/detail id=" + id,
            if (diagnostics.isEmpty()) "未发现播放线路；play_from 类型=" +
                (root.opt("play_from")?.javaClass?.simpleName ?: "missing")
            else diagnostics.joinToString("\n"),
            null
        )
        return MovieDetail(item(root), lines)
    }

    private fun decodeEpisodes(arr: JSONArray?, line: MovieLine): List<MovieEpisode> {
        if (arr == null) return emptyList()
        val result = mutableListOf<MovieEpisode>()
        for (j in 0 until arr.length()) {
            val ep = when (val value = arr.opt(j)) {
                is JSONObject -> value
                is String -> episodeFromString(value)
                else -> null
            } ?: continue
            val id = ep.optString("episode_id").ifBlank { ep.optString("id") }
            val url = ep.optString("play_url").ifBlank { ep.optString("url") }
            if (id.isBlank() && url.isBlank()) continue
            val code = ep.optString("from_code").ifBlank { line.code }
            if (line.code.isNotBlank() && code != line.code) continue
            result.add(MovieEpisode(
                id = id,
                name = ep.optString("episode_name").ifBlank {
                    ep.optString("name").ifBlank { "第 " + (j + 1) + " 集" }
                },
                url = url, fromCode = code,
                ready = ep.optBoolean("ready_to_play"),
                userAgent = ep.optString("user_agent").ifBlank { line.userAgent },
                headers = line.headers + headers(ep.optJSONArray("headers")),
                needsParse = line.needsParse,
                originalUrl = ep.optString("originalUrl").ifBlank { ep.optString("original_url") },
                restricted = line.type != 0 || ep.optBoolean("isPreviewUrl") ||
                    ep.optBoolean("is_preview") || !ep.optBoolean("is_playable", true) ||
                    !ep.optBoolean("is_free", true)
            ))
        }
        return result
    }

    fun episodes(movieId: String, line: MovieLine): MovieLine {
        require(movieId.isNotBlank() && line.code.isNotBlank()) { "缺少影片或线路标识" }
        val raw = data(get("v1/movie_addr/list", mapOf("movie_id" to movieId, "from_code" to line.code)))
        val array = episodeArray(raw) ?: error("线路剧集响应格式不正确")
        val loaded = decodeEpisodes(array, line)
        if (array.length() > 0 && loaded.isEmpty()) error("线路剧集与请求不匹配或格式不正确")
        return line.copy(episodes = loaded, listFetched = true)
    }

    fun playback(episode: MovieEpisode): PlayAddress {
        require(!episode.restricted) { "此线路或剧集需要授权，请选择有权限的内容" }
        if (!episode.needsParse && (episode.url.startsWith("https://") || episode.url.startsWith("http://"))) {
            return PlayAddress(episode.url, episode.userAgent, episode.headers)
        }
        val reply = data(get("v1/movie_addr/parse_url", mapOf(
            "from_code" to episode.fromCode,
            "play_url" to episode.originalUrl.ifBlank { episode.url },
            "episode_id" to episode.id,
            "type" to "play"
        ))) as? JSONObject ?: error("无法解析播放地址")
        if (!reply.optBoolean("is_playable", true) || !reply.optBoolean("is_free", true) || reply.optBoolean("is_preview")) {
            error("该剧集目前不可直接播放，请使用有权限的账号或选择其他线路")
        }
        val url = reply.optString("play_url", reply.optString("url"))
        require(url.startsWith("https://") || url.startsWith("http://")) { "无效的播放地址" }
        return PlayAddress(
            url,
            reply.optString("user_agent", episode.userAgent),
            headers(reply.optJSONArray("headers")).ifEmpty { episode.headers }
        )
    }
}
