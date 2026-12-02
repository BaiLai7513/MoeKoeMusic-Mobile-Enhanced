package com.moekoe.music.player

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 原生直链解析（酷狗 `/v6/priv_url`）。
 *
 * 为什么要有它：JS 在后台可能被系统冻结，而解析（签名 + 请求）原来全在 JS 里 ——
 * 一冻结就没人能取直链，媒体卡片切歌只能卡住等 JS 醒来。
 * 把「签名 + 一次拿全音质」搬到原生后，播放服务自己就能补解析并续播，
 * 与 md3Music 把 API 放进 Rust 本地服务的思路一致。
 *
 * 签名算法与 `api/util/helper.js` 的 `signatureAndroidParams` 完全一致：
 *   md5(salt + 按 key 排序的 `key=value` 串 + 请求体 + salt)
 * 盐值：标准版 `OIlwieks28dk2k092lksi2UIkp`。
 */
object NativeSongResolver {
    private const val TAG = "MoeKoeResolver"
    private const val GATEWAY = "http://gateway.kugou.com/v6/priv_url"
    /*
     * **概念版（lite）平台参数** —— 与 `api/util/config.json` 的 lite 配置一致。
     *
     * 这个 App 跑的是概念版：JS 侧实际请求是 appid=3116 / clientver=11440，
     * 签名盐值是 lite 专用的 `LnT6xpN3...`。之前用了标准版（1005/20489 + OIlwieks...），
     * token 是 lite 账号签发的，服务端自然回 `error_code=20018 token api error`。
     */
    private const val SALT = "LnT6xpN3khm36zse0QzvmgTZ3waWdRSA"
    private const val APPID = "3116"
    private const val CLIENTVER = "11440"
    /** `/v5/url` 模块自己把 clientver 覆盖成 11430（见 song_url.js）。 */
    private const val V5_CLIENTVER = "11430"
    /** 概念版的 signKey 盐值（标准版是 57ae12eb...）。 */
    private const val SIGN_KEY_SALT = "185672dd44712f60bb1736df5a377e82"
    private const val TRACKER_SECRET = "185672dd44712f60bb1736df5a377e82"

    /** 与 `song_url_new.js` 的 qualities 顺序一致，响应 url 数组按它对齐。 */
    private val QUALITIES = listOf(
        "128", "320", "flac", "high", "multitrack",
        "viper_atmos", "viper_tape", "viper_clear", "super",
    )

    data class Resolved(
        val uri: String,
        /** 请求档位；实际音质由 JS 侧按码率反推（服务端会静默降质）。 */
        val quality: String,
        val extName: String,
        val durationSeconds: Double,
        /** 文件体积（字节）：JS 侧用它和时长反推**实际**音质（服务端会静默降质）。 */
        val fileSize: Double,
    )

    private fun md5(value: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** 与 `signatureAndroidParams` 一致：key 排序、值 JSON 化、盐值包裹后取 MD5。 */
    private fun sign(params: Map<String, String>, body: String): String {
        val paramsString = params.keys.sorted().joinToString("") { key ->
            "$key=${params.getValue(key)}"
        }
        return md5("$SALT$paramsString$body$SALT")
    }

    /**
     * 解析一首歌的直链。
     *
     * @param session 登录态键值（token / userid / mid / dfid / uuid / vip_token / vip_type），
     *                由 JS 侧传入；缺失时用随机设备值兜底（未登录也能拿到 128 档）。
     * @return 解析结果；失败返回 null（调用方回落：跳下一首）。
     */
    /**
     * 串行化：预取会同时发起多首解析，并发请求同一个 token 时服务端会间歇回
     * `error_code=20018 token api error`（真机实测：并发时失败、单发时成功）。
     * 解析是纯网络等待，串行化的代价远小于随机失败。
     */
    @Synchronized
    fun resolve(
        hash: String,
        albumAudioId: String?,
        quality: String,
        session: Map<String, String>,
    ): Resolved? {
        if (hash.isBlank()) {
            return null
        }

        // 优先走 /v5/url —— 与 JS 侧「快速通道」同一个接口，实测稳定可用；
        // priv_url 在部分账号上会返回 token api error(20018)。
        val v5 = resolveV5(hash, albumAudioId, quality, session)
        if (v5 != null) {
            return v5
        }

        val nowSeconds = System.currentTimeMillis() / 1000
        val nowMillis = System.currentTimeMillis()
        /*
         * 设备参数必须与 `api/util/request.js` **完全一致**：
         * - mid 取 cookie 里的 `KUGOU_API_MID`，缺失时 JS 里是字符串 "undefined"；
         * - uuid 在 JS 里是**固定字符串 "-"**（不是随机值！）；
         * - dfid 缺失时 JS 用 "-"。
         * 之前这里用了随机 mid/uuid，服务端校验设备与签名不匹配 → 一律 5xx。
         */
        val mid = session["KUGOU_API_MID"]?.ifBlank { null }
            ?: session["mid"]?.ifBlank { null }
            ?: "undefined"
        val dfid = session["dfid"]?.ifBlank { null } ?: "-"
        val uuid = "-"
        val token = session["token"].orEmpty()
        val userid = session["userid"].orEmpty().ifBlank { "0" }
        val vipToken = session["vip_token"].orEmpty()
        val vipType = session["vip_type"].orEmpty().ifBlank { "0" }

        val params = linkedMapOf(
            "dfid" to dfid,
            "mid" to mid,
            "uuid" to uuid,
            "appid" to APPID,
            "clientver" to CLIENTVER,
            "clienttime" to nowSeconds.toString(),
        )
        if (token.isNotEmpty()) {
            params["token"] = token
        }
        if (userid != "0") {
            params["userid"] = userid
        }

        val key = md5("$hash$TRACKER_SECRET$APPID$mid$userid")

        /*
         * 请求体必须**逐字节**与 JS 的 `JSON.stringify(dataMap)` 一致：
         * 键序（插入顺序）和紧凑分隔符都会进签名，`JSONObject.toString()` 是哈希序，
         * 用它签名服务端必然判失败（真机表现为一律 5xx）。
         */
        val qualitiesJson = QUALITIES.joinToString(",", "[", "]") { "\"$it\"" }
        val resourceJson = buildString {
            append("{")
            if (!albumAudioId.isNullOrBlank()) {
                append("\"album_audio_id\":").append(JSONObject.quote(albumAudioId)).append(",")
            }
            append("\"collect_list_id\":\"3\",")
            append("\"collect_time\":").append(nowMillis).append(",")
            append("\"hash\":").append(JSONObject.quote(hash)).append(",")
            append("\"id\":0,")
            append("\"page_id\":1,")
            append("\"type\":\"audio\"")
            append("}")
        }
        val trackerJson = buildString {
            append("{")
            append("\"all_m\":1,")
            append("\"auth\":\"\",")
            append("\"is_free_part\":0,")
            append("\"key\":").append(JSONObject.quote(key)).append(",")
            append("\"module_id\":0,")
            append("\"need_climax\":1,")
            append("\"need_xcdn\":1,")
            append("\"open_time\":\"\",")
            append("\"pid\":\"411\",")
            append("\"pidversion\":\"3001\",")
            append("\"priv_vip_type\":\"6\",")
            append("\"viptoken\":").append(JSONObject.quote(vipToken))
            append("}")
        }
        val body = buildString {
            append("{\"area_code\":\"1\",")
            append("\"behavior\":\"play\",")
            append("\"qualities\":").append(qualitiesJson).append(",")
            append("\"resource\":").append(resourceJson).append(",")
            append("\"token\":").append(JSONObject.quote(token)).append(",")
            append("\"tracker_param\":").append(trackerJson).append(",")
            append("\"userid\":").append(JSONObject.quote(userid)).append(",")
            // JS 侧 vip_type 来自 cookie，是**字符串**（JSON.stringify 会加引号）；
            // 这里必须同样加引号，否则签名与 JS 不一致
            append("\"vip\":").append(JSONObject.quote(vipType))
            append("}")
        }

        params["signature"] = sign(params, body)

        val query = params.entries.joinToString("&") { (k, v) ->
            "$k=${java.net.URLEncoder.encode(v, "UTF-8")}"
        }

        if (token.isEmpty()) {
            // 没登录也能拿 128 档，但更可能是凭证没同步过来：日志里必须能看出来
            Log.w(TAG, "警告：原生解析没有登录 token（未登录或会话未同步）")
        }

        /*
         * 网络类失败做**有界快速重试**：500ms → 1500ms，最多 2 次。
         * 4xx（凭证/参数问题）属于不可恢复，立即失败，绝不重试 —— 否则一首无权限的
         * 歌会白打 2 次请求、还拖慢「跳过到下一首」。
         */
        val backoff = longArrayOf(500L, 1500L)
        var lastError: Throwable? = null

        for (attempt in 0..backoff.size) {
            val outcome = requestOnce(query, body, dfid, mid, nowSeconds, token, userid, quality)
            when (outcome) {
                is Outcome.Success -> return outcome.resolved
                is Outcome.Unrecoverable -> {
                    Log.w(TAG, "priv_url ${outcome.reason}（不可恢复，直接失败）")
                    return null
                }
                is Outcome.Retryable -> {
                    lastError = outcome.error
                    if (attempt < backoff.size) {
                        Log.w(TAG, "priv_url 可重试失败(${outcome.note})，${backoff[attempt]}ms 后重试")
                        try {
                            Thread.sleep(backoff[attempt])
                        } catch (ignored: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return null
                        }
                    }
                }
            }
        }
        Log.w(TAG, "priv_url 重试耗尽: ${lastError?.message}")
        return null
    }

    /** 单次请求的结果分类：成功 / 可重试（网络） / 不可恢复（4xx、无 url）。 */
    private sealed interface Outcome {
        class Success(val resolved: Resolved) : Outcome
        class Retryable(val error: Throwable?, val note: String = "") : Outcome
        class Unrecoverable(val reason: String) : Outcome
    }

    private fun requestOnce(
        query: String,
        body: String,
        dfid: String,
        mid: String,
        nowSeconds: Long,
        token: String,
        userid: String,
        quality: String,
    ): Outcome {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL("$GATEWAY?$query").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 10000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty(
                    "User-Agent",
                    "Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi",
                )
                setRequestProperty("dfid", dfid)
                setRequestProperty("clienttime", nowSeconds.toString())
                setRequestProperty("mid", mid)
                setRequestProperty("kg-rc", "1")
                setRequestProperty("kg-thash", "5d816a0")
                setRequestProperty("kg-rec", "1")
                setRequestProperty("kg-rf", "B9EDA08A64250DEFFBCADDEE00F8F25F")
                /*
                 * 关键：网关靠这个头把请求路由到 tracker 服务。
                 * 少了它 gateway 直接回 502（真机实测），与签名无关。
                 * 对应 `api/module/song_url_new.js` 里的 headers['x-router']。
                 */
                setRequestProperty("x-router", "tracker.kugou.com")
                /*
                 * 刻意**不发 Cookie 头**。
                 *
                 * JS 侧（Node axios）不会把 cookie 对象拼成 Cookie 头，真正起作用的
                 * 是 query 里的 token/userid；之前多发一个 Cookie: token=... 反而让
                 * 服务端返回 error_code=20018「token api error」（真机实测）。
                 */
            }

            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code !in 200..299) {
                // 4xx（除 408/429）＝凭证失效或参数问题，重试没有意义
                val retryable = code >= 500 || code == 408 || code == 429
                return if (retryable) {
                    Outcome.Retryable(null, "HTTP $code")
                } else {
                    val reason = if (code == 401 || code == 403) "凭证失效($code)" else "HTTP $code"
                    Outcome.Unrecoverable(reason)
                }
            }

            val text = connection.inputStream.bufferedReader().use(BufferedReader::readText)
            val resolved = parse(text, quality)
            if (resolved == null) {
                // 200 但 url 全空：当前地区/账号下确实不可播，不可恢复
                Outcome.Unrecoverable("url 为空（无版权或地区限制）")
            } else {
                Outcome.Success(resolved)
            }
        } catch (error: Throwable) {
            Log.w(TAG, "priv_url 解析失败: ${error.message}")
            Outcome.Retryable(error)
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * `/v5/url`（GET）：完全对齐 `api/module/song_url.js`。
     *
     * 参数里 `clientver` / `pid` 等由模块覆盖默认值；`key` 用标准版盐值计算，
     * 之后把 `key` 一起纳入请求签名。返回 `{status:1, url:[...]}`。
     */
    private fun resolveV5(
        hash: String,
        albumAudioId: String?,
        quality: String,
        session: Map<String, String>,
    ): Resolved? {
        val nowSeconds = System.currentTimeMillis() / 1000
        val mid = session["KUGOU_API_MID"]?.ifBlank { null }
            ?: session["mid"]?.ifBlank { null }
            ?: "undefined"
        val dfid = session["dfid"]?.ifBlank { null } ?: "-"
        val token = session["token"].orEmpty()
        val userid = session["userid"].orEmpty().ifBlank { "0" }

        val key = md5("${hash.lowercase()}$SIGN_KEY_SALT$APPID$mid$userid")
        val params = linkedMapOf(
            "album_id" to (albumAudioId ?: "0"),
            "area_code" to "1",
            "hash" to hash.lowercase(),
            "ssa_flag" to "is_fromtrack",
            "version" to "11430",
            // 概念版的分页/来源标识，与 song_url.js 的 isLite 分支一致
            "page_id" to "967177915",
            "quality" to quality,
            "album_audio_id" to (albumAudioId ?: "0"),
            "behavior" to "play",
            "pid" to "411",
            "cmd" to "26",
            "pidversion" to "3001",
            "IsFreePart" to "0",
            "ppage_id" to "356753938,823673182,967485191",
            "cdnBackup" to "1",
            "module" to "",
            "clientver" to V5_CLIENTVER,
            "dfid" to dfid,
            "mid" to mid,
            "uuid" to "-",
            "appid" to APPID,
            "clienttime" to nowSeconds.toString(),
            "key" to key,
        )
        if (token.isNotEmpty()) params["token"] = token
        if (userid != "0") params["userid"] = userid

        params["signature"] = sign(params, "")

        val query = params.entries.joinToString("&") { (k, v) ->
            "$k=${java.net.URLEncoder.encode(v, "UTF-8")}"
        }

        var connection: HttpURLConnection? = null
        return try {
            connection = (URL("http://gateway.kugou.com/v5/url?$query").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 10000
                setRequestProperty("User-Agent", "Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi")
                setRequestProperty("dfid", dfid)
                setRequestProperty("clienttime", nowSeconds.toString())
                setRequestProperty("mid", mid)
                setRequestProperty("kg-rc", "1")
                setRequestProperty("kg-thash", "5d816a0")
                setRequestProperty("kg-rec", "1")
                setRequestProperty("kg-rf", "B9EDA08A64250DEFFBCADDEE00F8F25F")
                setRequestProperty("x-router", "trackercdn.kugou.com")
                /*
                 * 刻意**不发 Cookie 头**。
                 *
                 * JS 侧（Node axios）不会把 cookie 对象拼成 Cookie 头，真正起作用的
                 * 是 query 里的 token/userid；之前多发一个 Cookie: token=... 反而让
                 * 服务端返回 error_code=20018「token api error」（真机实测）。
                 */
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "v5/url HTTP $code")
                return null
            }
            val text = connection.inputStream.bufferedReader().use(BufferedReader::readText)
            val root = runCatching { JSONObject(text) }.getOrNull()
            if (root == null) {
                Log.w(TAG, "v5/url 响应不是 JSON: ${text.take(200)}")
                return null
            }
            if (root.optInt("status", 0) != 1) {
                Log.w(TAG, "v5/url 失败: ${text.take(200)}")
                return null
            }
            val urls = when (val value = root.opt("url")) {
                is JSONArray -> (0 until value.length()).map { value.optString(it, "") }
                is String -> listOf(value)
                else -> emptyList()
            }
            val uri = urls.firstOrNull { it.isNotBlank() }
            if (uri.isNullOrBlank()) {
                Log.w(TAG, "v5/url 无可用地址: ${text.take(200)}")
                return null
            }
            Resolved(
                uri = uri,
                quality = quality,
                extName = root.optString("extName", "").lowercase().ifBlank { "mp3" },
                durationSeconds = root.optDouble("timeLength", 0.0),
                fileSize = root.optDouble("fileSize", 0.0),
            )
        } catch (error: Throwable) {
            Log.w(TAG, "v5/url 请求失败: ${error.message}")
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun parse(text: String, quality: String): Resolved? {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null

        /*
         * 响应有两种形态（真机实测）：
         * 1) `data` 是**数组**：`{"data":[{"hash":...,"info":{...,"url":...}}]}`
         * 2) `data` 是对象（某些账号/接口版本）
         * 之前只处理了对象，数组会被判成「url 为空」。
         */
        val nested = root.opt("data")
        val data = when (nested) {
            is JSONObject -> nested
            is JSONArray -> nested.optJSONObject(0) ?: return null
            else -> root
        }

        fun collectUrls(holder: JSONObject?): List<String> {
            if (holder == null) return emptyList()
            return when (val value = holder.opt("url")) {
                is JSONArray -> (0 until value.length()).map { value.optString(it, "") }
                is String -> listOf(value)
                else -> emptyList()
            }
        }

        // url 可能在条目本身，也可能在 info 里
        val urls = collectUrls(data).ifEmpty { collectUrls(data.optJSONObject("info")) }
        if (urls.isEmpty()) {
            // 响应 200 但没有 url：把结构打到日志里，便于对照 JS 侧实际字段
            Log.w(TAG, "响应无 url，样例: ${text.take(360)}")
            return null
        }

        // 按降级链挑：请求档位 → 往低档回退 → 最后取第一个非空
        val chain = listOf("128", "320", "flac", "high", "multitrack", "viper_atmos", "viper_tape", "viper_clear", "super")
        val preferred = chain.indexOf(quality).let { if (it < 0) 0 else it }
        val order = (preferred downTo 0).toList() + (preferred + 1 until urls.size).toList()

        for (index in order) {
            if (index >= urls.size) continue
            val uri = urls[index]
            if (uri.isBlank()) continue
            return Resolved(
                uri = uri,
                quality = quality,
                extName = data.optString("extName", "").lowercase().ifBlank { "mp3" },
                durationSeconds = data.optDouble("timeLength", 0.0),
                fileSize = data.optDouble("fileSize", 0.0),
            )
        }
        return null
    }

    private fun randomString(length: Int): String {
        val chars = "abcdefghijklmnopqrstuvwxyz0123456789"
        return (1..length).map { chars.random() }.joinToString("")
    }
}
