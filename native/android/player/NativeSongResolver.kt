package com.moekoe.music.player

import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 原生直链解析 + 歌词拉取（酷狗，概念版/lite）。
 *
 * ## 解析与 JS `resolveSongSourceRaw` 同一条链（关键：与 JS 逐行对齐）
 * 1. `privilege_lite` **只传 hash**（album_id=0）→ 拿各音质「分档 hash」；
 * 2. `song_url`（/v5/url）**只传 hash+quality**（album_id/album_audio_id 一律 0）——
 *    这两个 ID 来自歌单解析，与 hash 不匹配时服务端会判无版权/给错版本，
 *    这是之前原生「封面是 A、音频是 B」的根因；
 * 3. 按降级链（目标 → … → 128）逐档尝试，首个成功返回。
 *
 * ## 歌词
 * search_lyric + lyric 两段式；返回原始 LRC 文本，解析/缓存仍在 JS。
 *
 * 签名算法与 `api/util/helper.js` 的 `signatureAndroidParams`（lite）一致：
 *   md5(salt + 按 key 排序的 `key=value` 串 + 请求体 + salt)
 */
object NativeSongResolver {
    private const val TAG = "MoeKoeResolver"
    /*
     * **概念版（lite）平台参数** —— 与 `api/util/config.json` 的 lite 配置一致。
     *
     * 这个 App 跑的是概念版：JS 侧实际请求是 appid=3116 / clientver=11440，
     * 签名盐值是 lite 专用的 `LnT6xpN3...`。
     */
    private const val SALT = "LnT6xpN3khm36zse0QzvmgTZ3waWdRSA"
    private const val APPID = "3116"
    private const val CLIENTVER = "11440"
    private const val LYRICS_HOST = "https://lyrics.kugou.com"
    /** `/v5/url`（song_url.js）模块把 clientver 覆盖成 11430。 */
    private const val V5_CLIENTVER = "11430"
    /** 概念版 signKey 盐值（标准版是 57ae12eb...）。 */
    private const val SIGN_KEY_SALT = "185672dd44712f60bb1736df5a377e82"
    private const val GATEWAY_V5 = "http://gateway.kugou.com/v5/url"
    private const val GATEWAY_PRIVILEGE = "http://gateway.kugou.com/v2/get_res_privilege/lite"
    /** 与 audio-quality.ts 一致（升序）；降级链由此派生。 */
    private val AUDIO_QUALITIES = listOf("128", "320", "flac", "high", "viper_atmos", "viper_clear", "viper_tape")
    /** privilege_lite 上游一次请求的音质列表（与 privilege_lite.js 的 UPSTREAM_QUALITIES 一致）。 */
    private val UPSTREAM_QUALITIES = listOf("128", "320", "flac", "high", "viper_atmos", "viper_tape", "viper_clear", "super", "multitrack")

    data class Resolved(
        val uri: String,
        /** 请求档位；实际音质由 JS 侧按码率反推（服务端会静默降质）。 */
        val quality: String,
        val extName: String,
        val durationSeconds: Double,
        /** 文件体积（字节）：JS 侧用它和时长反推**实际**音质。 */
        val fileSize: Double,
    )

    /**
     * 解析结果：`resolved` 成功；`riskBlocked` 表示触发风控/安全验证。
     * 风控必须回传给 JS（原生主解析时 JS 会据此立刻中止，不再重试整条链）。
     */
    data class ResolveOutcome(val resolved: Resolved? = null, val riskBlocked: Boolean = false, val aborted: Boolean = false)

    private data class TierHash(val quality: String, val hash: String)

    /** 风控/安全验证命中：立刻中止整条解析链（对齐桌面版 riskVerify.isRiskError）。 */
    private class RiskBlocked : Exception("risk verification required")

    private fun riskEventId(text: String, ssaHeader: String?): String {
        if (!ssaHeader.isNullOrBlank()) return ssaHeader.trim()
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return ""
        val nested = root.optJSONObject("data")
        val candidates = listOf(
            root.optString("ssaCode"),
            root.optString("ssa_code"),
            nested?.optString("ssaCode").orEmpty(),
            nested?.optString("ssa_code").orEmpty(),
        )
        return candidates.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    }

    private fun isRiskResponse(text: String, ssaHeader: String?): Boolean {
        val root = runCatching { JSONObject(text) }.getOrNull()
        val nested = root?.optJSONObject("data")
        val code = listOf(
            root?.optInt("error_code", 0) ?: 0,
            root?.optInt("errcode", 0) ?: 0,
            nested?.optInt("error_code", 0) ?: 0,
            nested?.optInt("errcode", 0) ?: 0,
        ).firstOrNull { it != 0 } ?: 0
        val status = root?.optInt("status", -1)?.takeIf { it >= 0 } ?: nested?.optInt("status", 0) ?: 0
        val failed = status == 0
        return code == 20028 || (failed && riskEventId(text, ssaHeader).isNotEmpty())
    }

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

    /** 目标音质的降级链：目标 → 低一档 → … → 128（与 qualityFallbackChain 一致）。 */
    private fun chain(target: String): List<String> {
        val index = AUDIO_QUALITIES.indexOf(target)
        if (index < 0) return listOf("320")
        return AUDIO_QUALITIES.take(index + 1).reversed()
    }

    /**
     * 同时进行的解析上限（与 JS 预取并发 2 大致同量级，留一点余量给切歌时的当前曲）。
     *
     * 之前整个 resolve 是 `@Synchronized`：一次慢解析（弱网 / 多档降级）会把后面所有请求
     * 排队堵死 —— 用户快速切歌时，新歌的解析要等旧歌的整条降级链跑完（最坏几十秒），
     * 表现就是「点了歌一直不出声」。改成有界并发 + 可取消：旧请求在下一个检查点自行退出，
     * 新歌立刻能拿到并发名额。
     */
    private val gate = java.util.concurrent.Semaphore(3)

    /** 单次解析的总时限：超过后不再继续尝试后续档位（每档单独的 HTTP 超时另算）。 */
    private const val RESOLVE_DEADLINE_MS = 22_000L

    /**
     * 解析一首歌的直链（与 JS resolveSongSourceRaw 对齐）。
     * 成功返回 `ResolveOutcome(resolved=…)`；风控返回 `ResolveOutcome(riskBlocked=true)`；
     * 被调用方取消返回 `ResolveOutcome(aborted=true)`；超时/其余失败为空结果。
     *
     * @param session 登录态键值（token / userid / mid / dfid / uuid / vip_token / vip_type），
     *                由 JS 侧传入；缺失时用兜底设备值（未登录也能拿 128 档）。
     * @param shouldAbort 调用方取消信号（切歌 / 更新的当前曲解析会让旧解析作废）；在每个网络
     *                    请求前检查，命中立刻返回 aborted，不再继续降级链。
     * @param timeoutMs 总时限；到点返回空结果（不是 aborted：JS 仍可走自己的兜底/提示）。
     */
    fun resolve(
        hash: String,
        albumAudioId: String?,
        quality: String,
        session: Map<String, String>,
        shouldAbort: () -> Boolean = { false },
        timeoutMs: Long = RESOLVE_DEADLINE_MS,
    ): ResolveOutcome {
        if (hash.isBlank()) return ResolveOutcome()
        if (shouldAbort()) return ResolveOutcome(aborted = true)
        var acquired = false
        try {
            // 等并发名额时只看取消信号，不把排队时间算进总时限：否则当前曲（priority）
            // 可能排了 22 秒队、一个网络请求都没发就被判超时；连续几次还会熔断原生解析。
            while (!gate.tryAcquire(150L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                if (shouldAbort()) return ResolveOutcome(aborted = true)
            }
            acquired = true
            val startedAt = SystemClock.elapsedRealtime()
            // null = 继续；非 null = 立刻返回（aborted 或超时失败）。
            fun stop(): ResolveOutcome? {
                if (shouldAbort()) return ResolveOutcome(aborted = true)
                if (SystemClock.elapsedRealtime() - startedAt > timeoutMs) {
                    Log.w(TAG, "resolve 超时（超过 ${timeoutMs}ms）: ${hash.take(10)}")
                    return ResolveOutcome()
                }
                return null
            }
            stop()?.let { return it }
            Log.i(TAG, "resolve 开始: ${hash.take(10)} 目标=$quality")
            val tiers = try {
                queryPrivilege(hash, session)
            } catch (risk: RiskBlocked) {
                Log.w(TAG, "privilege 触发风控，停止解析: ${hash.take(10)}")
                return ResolveOutcome(riskBlocked = true)
            }
            stop()?.let { return it }
            val candidates = buildCandidates(tiers, chain(quality), hash)
            for ((tierHash, candidateQuality) in candidates) {
                stop()?.let { return it }
                val resolved = try {
                    resolveUrlV5(tierHash, candidateQuality, session)
                } catch (risk: RiskBlocked) {
                    Log.w(TAG, "v5/url 触发风控，停止解析: ${hash.take(10)}")
                    return ResolveOutcome(riskBlocked = true)
                }
                if (resolved != null) {
                    // 已经拿到可用直链：即使刚好超时也返回成功，别浪费这次结果；只服从显式取消。
                    if (shouldAbort()) return ResolveOutcome(aborted = true)
                    Log.i(TAG, "resolve 成功: ${hash.take(10)} → ${resolved.quality}")
                    return ResolveOutcome(resolved = resolved)
                }
            }
            Log.w(TAG, "resolve 失败: ${hash.take(10)} 候选=${candidates.size}")
            return ResolveOutcome()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return ResolveOutcome(aborted = true)
        } finally {
            if (acquired) gate.release()
        }
    }

    /**
     * 与 buildCandidates 一致：降级链 ∩ 特权（按链序），再补「特权里实际可用」的档位（高→低）；
     * 特权为空时退化为「原 hash 把整条链试一遍」。
     */
    private fun buildCandidates(tiers: List<TierHash>, chain: List<String>, fallbackHash: String): List<Pair<String, String>> {
        if (tiers.isNotEmpty()) {
            val byQuality = tiers.associateBy { it.quality }
            val matched = chain.mapNotNull { byQuality[it] }.map { it.hash to it.quality }
            val spare = AUDIO_QUALITIES.reversed().mapNotNull { byQuality[it] }
                .filter { candidate -> matched.none { it.second == candidate.quality } }
                .map { it.hash to it.quality }
            val ordered = matched + spare
            if (ordered.isNotEmpty()) return ordered
        }
        return chain.map { fallbackHash to it }
    }

    /**
     * privilege_lite：**只传 hash**（album_id=0），取各音质分档 hash。
     * 与 extractPrivilegedQualities 一致：level≠0、hash 非空、已知档位，先到先得。
     */
    private fun queryPrivilege(hash: String, session: Map<String, String>): List<TierHash> {
        val nowSeconds = System.currentTimeMillis() / 1000
        val mid = session["KUGOU_API_MID"]?.ifBlank { null }
            ?: session["mid"]?.ifBlank { null }
            ?: "undefined"
        val dfid = session["dfid"]?.ifBlank { null } ?: "-"
        val token = session["token"].orEmpty()
        val userid = session["userid"].orEmpty().ifBlank { "0" }

        val params = linkedMapOf(
            "dfid" to dfid,
            "mid" to mid,
            "uuid" to "-",
            "appid" to APPID,
            "clientver" to CLIENTVER,
            "clienttime" to nowSeconds.toString(),
        )
        if (token.isNotEmpty()) params["token"] = token
        if (userid != "0") params["userid"] = userid

        val body = buildString {
            append("{\"appid\":").append(APPID)
            append(",\"area_code\":1,\"behavior\":\"play\",\"clientver\":").append(CLIENTVER)
            append(",\"need_hash_offset\":1,\"relate\":1,\"support_verify\":1")
            append(",\"resource\":[{\"type\":\"audio\",\"page_id\":0,\"hash\":\"")
            append(hash.lowercase()).append("\",\"album_id\":0}]")
            append(",\"qualities\":[").append(UPSTREAM_QUALITIES.joinToString(",") { "\"$it\"" }).append("]}")
        }
        params["signature"] = sign(params, body)
        val query = params.entries.joinToString("&") { (k, v) ->
            "$k=${java.net.URLEncoder.encode(v, "UTF-8")}"
        }

        var connection: HttpURLConnection? = null
        return try {
            connection = (URL("$GATEWAY_PRIVILEGE?$query").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 10000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("x-router", "media.store.kugou.com")
                setRequestProperty("User-Agent", "Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi")
            }
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "privilege HTTP $code")
                return emptyList()
            }
            val text = connection.inputStream.bufferedReader().use(BufferedReader::readText)
            if (isRiskResponse(text, connection.getHeaderField("ssa-code"))) throw RiskBlocked()
            val data = runCatching { JSONObject(text).optJSONArray("data") }.getOrNull() ?: return emptyList()
            val item = data.optJSONObject(0) ?: return emptyList()
            val goods = item.optJSONArray("relate_goods") ?: return emptyList()
            val tiers = mutableListOf<TierHash>()
            val seen = mutableSetOf<String>()
            for (i in 0 until goods.length()) {
                val good = goods.optJSONObject(i) ?: continue
                val candidateQuality = good.optString("quality")
                val tierHash = good.optString("hash")
                if (tierHash.isBlank() || good.optInt("level", 0) == 0 || candidateQuality !in AUDIO_QUALITIES || !seen.add(candidateQuality)) continue
                tiers.add(TierHash(candidateQuality, tierHash))
            }
            Log.i(TAG, "privilege 成功: ${hash.take(10)} 档位=[${tiers.joinToString(",") { it.quality }}]")
            tiers
        } catch (risk: RiskBlocked) {
            throw risk
        } catch (error: Throwable) {
            Log.w(TAG, "privilege 请求失败: ${error.message}")
            emptyList()
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * song_url（/v5/url）：**只传 hash+quality**，album_id/album_audio_id 一律 0。
     * 之前原生解析错音频的根因就是这里带上了真实的 albumAudioId。
     */
    private fun resolveUrlV5(hash: String, quality: String, session: Map<String, String>): Resolved? {
        val nowSeconds = System.currentTimeMillis() / 1000
        val mid = session["KUGOU_API_MID"]?.ifBlank { null }
            ?: session["mid"]?.ifBlank { null }
            ?: "undefined"
        val dfid = session["dfid"]?.ifBlank { null } ?: "-"
        val token = session["token"].orEmpty()
        val userid = session["userid"].orEmpty().ifBlank { "0" }
        val key = md5("${hash.lowercase()}$SIGN_KEY_SALT$APPID$mid$userid")

        val params = linkedMapOf(
            "album_id" to "0",
            "area_code" to "1",
            "hash" to hash.lowercase(),
            "ssa_flag" to "is_fromtrack",
            "version" to "11430",
            "page_id" to "967177915",
            "quality" to quality,
            "album_audio_id" to "0",
            "behavior" to "play",
            "pid" to "411",
            "cmd" to "26",
            "pidversion" to "3001",
            "IsFreePart" to "0",
            "ppage_id" to "356753938",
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
            connection = (URL("$GATEWAY_V5?$query").openConnection() as HttpURLConnection).apply {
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
            if (isRiskResponse(text, connection.getHeaderField("ssa-code"))) throw RiskBlocked()
            val root = runCatching { JSONObject(text) }.getOrNull()
            if (root == null) {
                Log.w(TAG, "v5/url 响应不是 JSON: ${text.take(200)}")
                return null
            }
            if (root.optInt("status", 0) != 1) {
                Log.w(TAG, "v5/url status=${root.optInt("status")} $quality: ${text.take(160)}")
                return null
            }
            val extName = root.optString("extName", "").lowercase()
            if (extName == "mp4") return null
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
            Log.i(TAG, "v5/url 成功: ${hash.take(10)} $quality → ${extName.ifBlank { "mp3" }}")
            Resolved(
                uri = uri,
                quality = quality,
                extName = extName.ifBlank { "mp3" },
                durationSeconds = root.optDouble("timeLength", 0.0),
                fileSize = root.optDouble("fileSize", 0.0),
            )
        } catch (risk: RiskBlocked) {
            throw risk
        } catch (error: Throwable) {
            Log.w(TAG, "v5/url 请求失败: ${error.message}")
            null
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * 歌词两段式获取：先按 hash 搜索候选拿 id/accesskey，再下载 LRC 并 base64 解码。
     * 返回**原始 LRC 文本**（解析仍由 JS 的 parseLrc 完成，保持渲染循环同步）；失败返回 null。
     *
     * 与 search_lyric.js / lyric.js 一致，跑概念版（lite）：复用上面的 SALT/APPID/CLIENTVER。
     */
    fun fetchLyrics(hash: String, albumAudioId: String?, session: Map<String, String>): String? {
        Log.i(TAG, "fetchLyrics 开始: ${hash.take(10)}")
        val nowSeconds = System.currentTimeMillis() / 1000
        val mid = session["KUGOU_API_MID"]?.ifBlank { null }
            ?: session["mid"]?.ifBlank { null }
            ?: "undefined"
        val dfid = session["dfid"]?.ifBlank { null } ?: "-"
        val token = session["token"].orEmpty()
        val userid = session["userid"].orEmpty().ifBlank { "0" }

        // ① search_lyric：clearDefaultParams，仅业务参数 + appid/clientver
        val searchParams = linkedMapOf(
            "album_audio_id" to (albumAudioId ?: "0"),
            "appid" to APPID,
            "clientver" to CLIENTVER,
            "duration" to "0",
            "hash" to hash,
            "keyword" to "",
            "lrctxt" to "1",
            "man" to "no",
        )
        searchParams["signature"] = sign(searchParams, "")
        val searchText = httpGet("/v1/search", searchParams, nowSeconds, mid, dfid) ?: return null
        val candidates = runCatching { JSONObject(searchText).optJSONArray("candidates") }.getOrNull()
        val candidate = candidates?.optJSONObject(0)
        val id = candidate?.optString("id").orEmpty()
        val accesskey = candidate?.optString("accesskey").orEmpty()
        if (id.isBlank() || accesskey.isBlank()) {
            Log.w(TAG, "歌词搜索无候选: ${searchText.take(200)}")
            return null
        }

        // ② lyric 下载：注入默认设备参数 + 业务参数
        val dlParams = linkedMapOf(
            "ver" to "1",
            "client" to "android",
            "id" to id,
            "accesskey" to accesskey,
            "fmt" to "lrc",
            "charset" to "utf8",
            "dfid" to dfid,
            "mid" to mid,
            "uuid" to "-",
            "appid" to APPID,
            "clientver" to CLIENTVER,
            "clienttime" to nowSeconds.toString(),
        )
        if (token.isNotEmpty()) dlParams["token"] = token
        if (userid != "0") dlParams["userid"] = userid
        dlParams["signature"] = sign(dlParams, "")
        val dlText = httpGet("/download", dlParams, nowSeconds, mid, dfid) ?: return null
        val content = runCatching { JSONObject(dlText).optString("content") }.getOrNull().orEmpty()
        if (content.isBlank()) {
            Log.w(TAG, "歌词下载无内容: ${dlText.take(200)}")
            return null
        }
        return try {
            val lrc = String(android.util.Base64.decode(content, android.util.Base64.DEFAULT), Charsets.UTF_8)
            Log.i(TAG, "歌词拉取成功: ${hash.take(10)} → ${lrc.length} 字符")
            lrc
        } catch (error: Throwable) {
            Log.w(TAG, "歌词 base64 解码失败: ${error.message}")
            null
        }
    }

    private fun httpGet(path: String, params: Map<String, String>, nowSeconds: Long, mid: String, dfid: String): String? {
        val query = params.entries.joinToString("&") { (k, v) ->
            "$k=${java.net.URLEncoder.encode(v, "UTF-8")}"
        }
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL("$LYRICS_HOST$path?$query").openConnection() as HttpURLConnection).apply {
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
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "$path HTTP $code")
                return null
            }
            connection.inputStream.bufferedReader().use(BufferedReader::readText)
        } catch (error: Throwable) {
            Log.w(TAG, "$path 请求失败: ${error.message}")
            null
        } finally {
            connection?.disconnect()
        }
    }
}
