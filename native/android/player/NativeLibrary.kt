package com.moekoe.music.player

import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

/*
 * ============================================================================
 * 原生动作层：歌单列表 / 「我喜欢」映射 / 切换喜欢 / 加到歌单 / 分享
 * 契约：native/android/compose/PHASE1-ARCHITECTURE.md §3.3
 * ============================================================================
 *
 * ## 请求逐字段对齐的 JS 链路（不调用 Node；api/ 只是被参照的 vendored 库）
 *
 * 实际 App 的 JS 调用链：
 *   src/features/library/library-api.ts / store.ts
 *     → src/lib/kugou-api/index.ts（注入会话 cookie）
 *     → api/module/<name>.js
 *     → api/util/request.js `createRequest`（默认参数、头部、签名）
 *     → axios（baseURL 默认 `https://gateway.kugou.com`，超时 15s）
 *
 * 四个端点（均已逐个模块核对，见各私有请求函数的注释）：
 *
 * | 动作 | api 模块 | 方法 / 路径 | x-router | body |
 * |---|---|---|---|---|
 * | 歌单列表 | `user_playlist.js` | POST `/v7/get_all_list` | `cloudlist.service.kugou.com` | `{userid,token,total_ver:979,type:2,page:1,pagesize:200}` |
 * | 加歌 | `playlist_tracks_add.js` | POST `/cloudlist.service/v6/add_song` | 无 | `{userid,token,listid,list_ver:0,type:0,slow_upload:1,scene:"false;null",data:[{number:1,name,hash,size:0,sort:0,timelen:0,bitrate:0,album_id,mixsongid}]}` |
 * | 删歌 | `playlist_tracks_del.js` | POST `/v4/delete_songs` | `cloudlist.service.kugou.com` | `{listid,userid,data:[{fileid}],type:0,token,list_ver:0}` |
 * | 喜欢映射 | `playlist_track_all.js` | GET `/pubsongs/v2/get_other_list_file_nofilt` | 无 | 无 |
 *
 * 四个模块都传 `encryptType: 'android'`，且都**没有**传 `encryptKey` / `clearDefaultParams` /
 * `notSignature` / 自定义 `baseURL`。因此 `api/util/request.js` 中：
 * - 不会走 `if (options?.encryptKey) params['key'] = signKey(...)` 分支（signKey 盐值不参与）；
 * - 默认参数按 `dfid, mid, uuid, appid, clientver, clienttime, [token], [userid]` 注入，
 *   `uuid` 在 request.js 里固定为 `'-'`（不使用 cookie.uuid）；
 * - 业务 `params` 用 `Object.assign({}, defaultParams, options.params)` 覆盖（同名键保序）；
 * - 签名固定为 `signatureAndroidParams(params, data)`：lite 盐值 +
 *   `Object.keys(params).sort()` 后的 `key=value` 串 + body + 盐值，取 MD5 小写 hex；
 *   其中 POST 的 body 就是 `JSON.stringify(options.data)`（与 axios 实际发送的 JSON 完全同串），
 *   GET 的 body 为空串；
 * - 请求头：`User-Agent: Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi`（axios 默认的
 *   `Accept` 头 `application/json, text/plain` 加任意类型通配 一并带上）、`dfid`、`clienttime`、`mid`、
 *   `kg-rc: 1`、`kg-thash: 5d816a0`、`kg-rec: 1`、`kg-rf: B9EDA08A64250DEFFBCADDEE00F8F25F`，
 *   模块显式声明的 `x-router`；POST 由 axios 自动补 `Content-Type: application/json`。
 *   不发送 `Cookie` 头：request.js 从不把 `options.cookie` 拼成 Cookie 头（与 NativeSongResolver
 *   的结论一致，鉴权靠 query/body 里的 token+userid）。
 *
 * 概念版（lite）参数来自 `api/util/config.json`（liteAppid=3116、liteClientver=11440）与
 * `api/util/helper.js` 的 lite 盐值；`bootstrap.ts` 里 `process.env.platform` 固定为 `'lite'`。
 *
 * 响应解析字段（对齐 `src/features/library/library-api.ts`）：
 * - `user_playlist` → `body.data.info[]`：`listid`、`list_create_gid`、`name`、`count`、`authors`；
 *   `authors` 为 JS truthy 时跳过（收藏的专辑不算歌单）；`isLike = (name == "我喜欢")`。
 * - `playlist_track_all` → `body.data.songs[]`：`hash`、`fileid`（两者都非空才收录）；
 *   `body.data.list_info.count` 用于提前结束翻页；页大小 300、最多 4 页（同 library-api.ts）。
 * - 写操作（加歌/删歌）成功条件对齐 `ensureOk`：`status == 1` 且 `error_code` 为 0；
 *   失败文案优先取服务端 `error_msg` / `error` / `msg` / `message`。
 *
 * ## 登录态
 * `PlayerModule.resolverSession`（由 JS `song-url.ts` 的 `buildNativeSession` 同步）：
 * `token`、`userid`、`KUGOU_API_MID`、`mid`、`dfid`、`uuid`。缺失兜底与 `NativeSongResolver` 一致：
 * `dfid -> "-"`；`KUGOU_API_MID` 缺失时退 `mid`，再缺失用 `"undefined"`（JS 模板串
 * `` `${cookie.KUGOU_API_MID}` `` 的结果）；`uuid` 固定 `"-"`。
 * 未登录（无 token 或 userid 为空/"0"，同 JS `isLoggedIn`）：`load` 返回空快照，
 * `toggleLike` / `addToPlaylist` 抛 `IllegalStateException("请先登录")`。
 *
 * ## 内存快照与乐观更新（对齐 `src/features/library/store.ts`）
 * - [NativeLibrary.load] 成功后把歌单 + liked 映射放进内存；`force=false` 命中内存直接返回；
 *   网络/解析失败时若有旧快照则回退旧快照，否则抛 [NativeLibrary.LibraryException]。
 * - `toggleLike` / `addToPlaylist` 成功后同步更新内存 liked 并发出 `MoeKoeLibrary:changed`；
 *   同时维护 `pendingLikes` / `pendingUnlikes`（store.ts 的乐观确认机制）：
 *   刚加入还没回填 fileid 的曲目在后续强制刷新时不会被服务端延迟覆盖成「未喜欢」，
 *   刚取消的曲目也不会因服务端延迟又亮回红心。
 * - 本文件不记录 token/userid/dfid 或完整请求 URL；日志只记操作名、HTTP 状态码、数量与异常类名。
 */

// ---------------------------------------------------------------- 常量（lite / request.js 口径）

private const val TAG = "MoeKoeLibrary"
private const val GATEWAY = "https://gateway.kugou.com"
private const val ROUTER_CLOUDLIST = "cloudlist.service.kugou.com"
private const val USER_AGENT = "Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi"
private const val DEFAULT_ACCEPT = "application/json, text/plain, */*"

/** 概念版（lite）参数：`api/util/config.json` 的 liteAppid / liteClientver。 */
private const val APPID = "3116"
private const val CLIENTVER = "11440"

/** lite 签名盐值：`api/util/helper.js` 的 `signatureAndroidParams`。 */
private const val SALT = "LnT6xpN3khm36zse0QzvmgTZ3waWdRSA"

private const val LIKE_PLAYLIST_NAME = "我喜欢"
private const val EVENT_LIBRARY_CHANGED = "MoeKoeLibrary:changed"

private const val CONNECT_TIMEOUT_MS = 10_000
private const val READ_TIMEOUT_MS = 15_000

private const val USER_PLAYLIST_PAGE = 1
private const val USER_PLAYLIST_PAGE_SIZE = 200
private const val TRACK_REF_PAGE_SIZE = 300
private const val TRACK_REF_MAX_PAGES = 4

/** 刚加入的歌在服务端索引就绪前的重试等待（实测约 1~2 秒后才进 playlist_track_all）。 */
private const val LIKE_INDEX_RETRY_DELAY_MS = 1400L

private const val SHARE_BASE_URL = "https://music.moekoe.cn/share/?hash="
private const val SHARE_DIALOG_TITLE = "分享歌曲"

private const val HEX_DIGITS = "0123456789abcdef"

// ---------------------------------------------------------------- 会话 / 请求（纯 Kotlin，可单测）

/** 登录态（只取接口实际需要的两项）；`loggedIn` 与 JS `isLoggedIn` 同口径。 */
internal data class LibraryAuth(val token: String, val userid: String) {
    val loggedIn: Boolean get() = token.isNotEmpty() && userid.isNotEmpty() && userid != "0"
}

/** 构造完成的 HTTP 请求；`path` 仅用于日志（完整 `url` 的 query 含凭据，禁止打印）。 */
internal data class LibraryHttpRequest(
    val method: String,
    val path: String,
    val url: String,
    val headers: Map<String, String>,
    val body: String?,
)

/** MD5 小写 hex（与 `helper.js` 的 `cryptoMd5` 一致）。手写 hex 避免 `%x` 受默认 Locale 影响。 */
internal fun md5Hex(value: String): String {
    val digest = MessageDigest.getInstance("MD5").digest(value.toByteArray(Charsets.UTF_8))
    val builder = StringBuilder(digest.size * 2)
    for (byte in digest) {
        val unsigned = byte.toInt() and 0xFF
        builder.append(HEX_DIGITS[unsigned ushr 4])
        builder.append(HEX_DIGITS[unsigned and 0x0F])
    }
    return builder.toString()
}

/**
 * `signatureAndroidParams`（lite）：
 * `md5(salt + 按 key 升序的 "key=value" 串 + body + salt)`。
 *
 * 四个端点的 params 值都是字符串/数字原始类型；调用方把数字统一转成十进制字符串后传入，
 * 与 JS 模板串 `${key}=${value}` 完全一致（对象值的 `JSON.stringify` 分支在这些端点不出现）。
 */
internal fun signAndroidRequest(params: Map<String, String>, body: String): String {
    val paramsString = params.keys.sorted().joinToString("") { key -> "$key=${params.getValue(key)}" }
    return md5Hex("$SALT$paramsString$body$SALT")
}

/**
 * 按 axios 1.20 `buildURL` 的 encode 规则编码 query 值：
 * `encodeURIComponent` 后把 `%3A`→`:`、`%24`→`$`、`%2C`→`,`（空格 `%20`→`+` 由
 * `URLEncoder` 直接给出同样的 `+`）。服务端按标准 query 解码，签名始终基于未编码原值。
 */
internal fun encodeQueryValue(value: String): String =
    URLEncoder.encode(value, "UTF-8")
        .replace("%3A", ":", ignoreCase = true)
        .replace("%24", "\$")
        .replace("%2C", ",", ignoreCase = true)

/** 把字符串写成 JSON 字符串字面量（与 `JSON.stringify` 的常规转义一致；不转义 `/` 与中文）。 */
internal fun jsonString(value: String): String {
    val builder = StringBuilder(value.length + 2)
    builder.append('"')
    for (ch in value) {
        when (ch) {
            '"' -> builder.append("\\\"")
            '\\' -> builder.append("\\\\")
            '\b' -> builder.append("\\b")
            '\u000C' -> builder.append("\\f")
            '\n' -> builder.append("\\n")
            '\r' -> builder.append("\\r")
            '\t' -> builder.append("\\t")
            else -> {
                if (ch < ' ') {
                    builder.append("\\u")
                    builder.append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    builder.append(ch)
                }
            }
        }
    }
    builder.append('"')
    return builder.toString()
}

/**
 * JS `Number(raw)` 的常用子集（用于 `playlist_tracks_add`/`playlist_tracks_del` 的
 * `Number(data[i] || 0)`）：支持十进制/指数、`0x`/`0b`/`0o`、`Infinity`；其余返回 null（NaN）。
 */
internal fun parseJsNumber(raw: String): Double? {
    if (raw == "Infinity" || raw == "+Infinity") return Double.POSITIVE_INFINITY
    if (raw == "-Infinity") return Double.NEGATIVE_INFINITY
    if (raw.startsWith("0x") || raw.startsWith("0X")) return parseUnsignedRadix(raw.substring(2), 16)
    if (raw.startsWith("0b") || raw.startsWith("0B")) return parseUnsignedRadix(raw.substring(2), 2)
    if (raw.startsWith("0o") || raw.startsWith("0O")) return parseUnsignedRadix(raw.substring(2), 8)
    if (!JS_DECIMAL_PATTERN.matches(raw)) return null
    return raw.toDoubleOrNull()
}

/** JS 的 `0x`/`0b`/`0o` 字面量不允许符号位（`Number("0x-10")` 是 NaN）。 */
private fun parseUnsignedRadix(digits: String, radix: Int): Double? {
    if (digits.isEmpty() || digits.startsWith("+") || digits.startsWith("-")) return null
    return digits.toLongOrNull(radix)?.toDouble()
}

/** `Regex.matches` 本身就是整串匹配，无需 `^`/`$` 锚点。 */
private val JS_DECIMAL_PATTERN = Regex("""[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?""")

/** 把 Double 按 JS `String(number)` 的常见形态输出（整数不带 `.0`）。 */
internal fun jsNumberToString(number: Double): String {
    if (number.isNaN()) return "NaN"
    if (number.isInfinite()) return if (number > 0) "Infinity" else "-Infinity"
    if (number == Math.floor(number) && Math.abs(number) < 9.223372036854776E18) {
        return number.toLong().toString()
    }
    return number.toString()
}

/**
 * 把 `Number(raw || 0)` 的结果写成 JSON 数值字面量（与 `JSON.stringify` 一致）：
 * 空/缺失 → `0`；非数字/NaN/Infinity → `null`；`-0` → `0`；整数不带小数点。
 */
internal fun jsNumberJsonLiteral(raw: String?): String {
    if (raw == null || raw.isEmpty()) return "0"
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return "0"
    val number = parseJsNumber(trimmed)
    if (number == null || number.isNaN() || number.isInfinite()) return "null"
    if (number == 0.0) return "0"
    if (number == Math.floor(number) && Math.abs(number) < 9.223372036854776E18) {
        return number.toLong().toString()
    }
    return jsNumberToString(number)
}

/** JS `pickText`：取第一个非空（trim 后）的字符串。 */
internal fun pickText(vararg values: Any?): String {
    for (value in values) {
        if (value is String) {
            val trimmed = value.trim()
            if (trimmed.isNotEmpty()) return trimmed
        }
    }
    return ""
}

/** JS `pickStringLike`：非空字符串（trim）或非 0 有限数字（转字符串）。 */
internal fun pickStringLike(vararg values: Any?): String {
    for (value in values) {
        if (value is String) {
            val trimmed = value.trim()
            if (trimmed.isNotEmpty()) return trimmed
            continue
        }
        if (value is Number) {
            val doubleValue = value.toDouble()
            if (doubleValue.isFinite() && doubleValue != 0.0) {
                return when (value) {
                    is Int, is Long, is Short, is Byte -> value.toString()
                    else -> jsNumberToString(doubleValue)
                }
            }
        }
    }
    return ""
}

/** JS `pickNumber`：有限数字或可解析为有限数字的字符串，否则 0。 */
internal fun pickNumber(vararg values: Any?): Double {
    for (value in values) {
        if (value is Number) {
            val parsed = value.toDouble()
            if (parsed.isFinite()) return parsed
        }
        if (value is String) {
            val trimmed = value.trim()
            if (trimmed.isNotEmpty()) {
                val parsed = trimmed.toDoubleOrNull()
                if (parsed != null && parsed.isFinite()) return parsed
            }
        }
    }
    return 0.0
}

/**
 * JS 真值判断（用于 `item.authors`）：
 * `null/false/0/NaN/""` 为假；对象/数组（含空数组、空对象）为真。
 * 调用方已把 `JSONObject.NULL` 归一成 null 再传入。
 */
internal fun isJsTruthy(value: Any?): Boolean = when (value) {
    null -> false
    is Boolean -> value
    is Number -> {
        val doubleValue = value.toDouble()
        doubleValue != 0.0 && !doubleValue.isNaN()
    }
    is String -> value.isNotEmpty()
    else -> true
}

/**
 * 把服务端 liked 映射与本地待确认集合合并（对齐 `store.ts` 的 `refreshLikedMap`）：
 * - `pendingLikes`：服务端已有该 hash → 清 pending（保留服务端 fileid）；否则保留/补成 `""`；
 * - `pendingUnlikes`：服务端仍有该 hash → 从结果删掉（pending 保留，等下次确认）；否则清 pending。
 */
internal fun mergeLikedSnapshot(
    serverLiked: Map<String, String>,
    pendingLikes: MutableSet<String>,
    pendingUnlikes: MutableSet<String>,
): LinkedHashMap<String, String> {
    val liked = LinkedHashMap(serverLiked)
    for (hash in pendingLikes.toList()) {
        if (liked.containsKey(hash)) {
            pendingLikes.remove(hash)
        } else {
            liked[hash] = ""
        }
    }
    for (hash in pendingUnlikes.toList()) {
        if (liked.containsKey(hash)) {
            liked.remove(hash)
        } else {
            pendingUnlikes.remove(hash)
        }
    }
    return liked
}

/**
 * 喜欢歌单翻页是否提前结束（对齐 `library-api.ts` 的 `fetchPlaylistTrackRefs`）：
 * `songs.length < pagesize || (total > 0 && page * pagesize >= total)`。
 */
internal fun shouldStopTrackRefPage(songCount: Int, total: Double, page: Int, pageSize: Int): Boolean =
    songCount < pageSize || (total > 0.0 && page.toDouble() * pageSize >= total)

/** `user_playlist` 请求体：`{userid, token, total_ver: 979, type: 2, page, pagesize}`。 */
internal fun buildUserPlaylistBody(userid: String, token: String, page: Int, pagesize: Int): String =
    buildString {
        append('{')
        append("\"userid\":").append(jsonString(userid))
        append(",\"token\":").append(jsonString(token))
        append(",\"total_ver\":979")
        append(",\"type\":2")
        append(",\"page\":").append(page)
        append(",\"pagesize\":").append(pagesize)
        append('}')
    }

/**
 * `library-api.ts` 的 `addTracksToPlaylist` data 串（单曲）：
 * `"<artist> - <title>|<hash>|<albumId>|<albumAudioId>"`，其中歌名里的 `,` 与 `|` 替换成空格
 * （`replace(/[,|]/g, ' ')`）；空的 albumId / albumAudioId 保留为空串。
 */
internal fun buildAddTrackData(track: NativeLibrary.Track): String {
    val name = "${track.artist} - ${track.title}".replace(',', ' ').replace('|', ' ')
    return listOf(
        name,
        track.hash,
        track.albumId.orEmpty(),
        track.albumAudioId.orEmpty(),
    ).joinToString("|")
}

/**
 * `playlist_tracks_add.js` 的 `resource` 数组（由 data 串按 `,` / `|` 拆分）：
 * 每项 `{number:1, name, hash, size:0, sort:0, timelen:0, bitrate:0, album_id, mixsongid}`，
 * 其中 `album_id = Number(data[2] || 0)`、`mixsongid = Number(data[3] || 0)`。
 */
internal fun buildAddSongResourcesJson(data: String): String = buildString {
    append('[')
    val resources = data.split(",")
    for ((index, resource) in resources.withIndex()) {
        if (index > 0) append(',')
        val fields = resource.split("|")
        val name = fields.getOrNull(0).orEmpty()
        val hash = fields.getOrNull(1).orEmpty()
        val albumId = jsNumberJsonLiteral(fields.getOrNull(2))
        val mixsongid = jsNumberJsonLiteral(fields.getOrNull(3))
        append('{')
        append("\"number\":1")
        append(",\"name\":").append(jsonString(name))
        append(",\"hash\":").append(jsonString(hash))
        append(",\"size\":0")
        append(",\"sort\":0")
        append(",\"timelen\":0")
        append(",\"bitrate\":0")
        append(",\"album_id\":").append(albumId)
        append(",\"mixsongid\":").append(mixsongid)
        append('}')
    }
    append(']')
}

/** `playlist_tracks_add` 请求体（键顺序与 `playlist_tracks_add.js` 的 `dataMap` 完全一致）。 */
internal fun buildAddSongBody(userid: String, token: String, listid: String, data: String): String =
    buildString {
        append('{')
        append("\"userid\":").append(jsonString(userid))
        append(",\"token\":").append(jsonString(token))
        append(",\"listid\":").append(jsonString(listid))
        append(",\"list_ver\":0")
        append(",\"type\":0")
        append(",\"slow_upload\":1")
        append(",\"scene\":").append(jsonString("false;null"))
        append(",\"data\":").append(buildAddSongResourcesJson(data))
        append('}')
    }

/**
 * `playlist_tracks_del` 请求体（键顺序与 `playlist_tracks_del.js` 的 `dataMap` 一致）：
 * `{listid, userid, data:[{fileid}], type:0, token, list_ver:0}`，`fileid = Number(s)`。
 */
internal fun buildDeleteSongsBody(userid: String, token: String, listid: String, fileids: String): String =
    buildString {
        append('{')
        append("\"listid\":").append(jsonString(listid))
        append(",\"userid\":").append(jsonString(userid))
        append(",\"data\":[")
        val parts = fileids.split(",")
        for ((index, raw) in parts.withIndex()) {
            if (index > 0) append(',')
            append("{\"fileid\":").append(jsNumberJsonLiteral(raw)).append('}')
        }
        append(']')
        append(",\"type\":0")
        append(",\"token\":").append(jsonString(token))
        append(",\"list_ver\":0")
        append('}')
    }

/**
 * 按 `api/util/request.js` 的 `createRequest` 组装请求（lite，无 encryptKey）：
 * 1. 默认参数：`dfid, mid, uuid:'-', appid:3116, clientver:11440, clienttime`，登录时再追加
 *    `token`、`userid`（`userid` 为 `"0"` 时不追加，同 request.js 的 `userid && userid !== 0`）；
 * 2. 业务 `customParams` 覆盖/追加（`LinkedHashMap.putAll` 与 `Object.assign` 同序）；
 * 3. 若还没有 `signature`，计算 `signatureAndroidParams(params, body || '')` 并追加到末尾；
 * 4. 查询串按参数插入顺序编码；头部按 request.js 的合并结果构造。
 *
 * `clienttime`、`dfid`、`mid` 由调用方显式传入，方便单测用固定时钟/假设备值与 JS 向量对照。
 */
internal fun buildAndroidRequest(
    path: String,
    method: String,
    customParams: Map<String, String>,
    body: String?,
    xRouter: String?,
    auth: LibraryAuth,
    clienttime: Long,
    dfid: String,
    mid: String,
): LibraryHttpRequest {
    val params = LinkedHashMap<String, String>()
    params["dfid"] = dfid
    params["mid"] = mid
    params["uuid"] = "-"
    params["appid"] = APPID
    params["clientver"] = CLIENTVER
    params["clienttime"] = clienttime.toString()
    if (auth.token.isNotEmpty()) params["token"] = auth.token
    if (auth.userid.isNotEmpty() && auth.userid != "0") params["userid"] = auth.userid
    params.putAll(customParams)
    if (!params.containsKey("signature")) {
        params["signature"] = signAndroidRequest(params, body ?: "")
    }

    val query = params.entries.joinToString("&") { (name, value) ->
        "${encodeQueryValue(name)}=${encodeQueryValue(value)}"
    }

    val headers = LinkedHashMap<String, String>()
    headers["User-Agent"] = USER_AGENT
    headers["Accept"] = DEFAULT_ACCEPT
    if (xRouter != null) headers["x-router"] = xRouter
    headers["dfid"] = dfid
    headers["clienttime"] = params.getValue("clienttime")
    headers["mid"] = mid
    headers["kg-rc"] = "1"
    headers["kg-thash"] = "5d816a0"
    headers["kg-rec"] = "1"
    headers["kg-rf"] = "B9EDA08A64250DEFFBCADDEE00F8F25F"
    if (body != null) headers["Content-Type"] = "application/json"

    return LibraryHttpRequest(
        method = method,
        path = path,
        url = "$GATEWAY$path?$query",
        headers = headers,
        body = body,
    )
}

/** 取 JSON 字段并把 `JSONObject.NULL` 归一成 Kotlin null（与 JS `undefined/null` 同为 falsy）。 */
private fun jsonValue(obj: JSONObject?, key: String): Any? {
    if (obj == null) return null
    val value = obj.opt(key)
    return if (value == null || value == JSONObject.NULL) null else value
}

private fun nowSeconds(): Long = System.currentTimeMillis() / 1000L

// ---------------------------------------------------------------- 对外的 NativeLibrary

/**
 * 原生动作层入口（契约 §3.3）。
 *
 * 阻塞式网络调用：调用方在 IO 线程执行 [load] / [toggleLike] / [addToPlaylist]；
 * [share] 只拉起系统分享面板，可在主线程调用。所有会改内存状态的方法都 `@Synchronized`，
 * 同一时刻只跑一个加载/写操作，避免并发刷新与乐观更新互相覆盖。
 */
object NativeLibrary {
    data class Playlist(
        val listid: String,
        val gid: String,
        val name: String,
        val count: Int,
        val isLike: Boolean,
    )

    data class Track(
        val hash: String,
        val title: String,
        val artist: String,
        val albumId: String? = null,
        val albumAudioId: String? = null,
    )

    data class Snapshot(
        val playlists: List<Playlist>,
        val liked: Map<String, String>,
    )

    /**
     * 网络/解析/服务端业务失败。`message` 可直接展示给用户（优先服务端 `error_msg`/`msg`，
     * 否则用「歌单加载失败」「收藏失败」「移除失败」等兜底文案）。
     * 未登录与本地状态错误仍按契约抛 [IllegalStateException]。
     */
    class LibraryException(message: String, cause: Throwable? = null) : Exception(message, cause)

    /** 最近一次成功加载/更新后的内存快照；只在 `@Synchronized` 方法内读写。 */
    private var snapshot: Snapshot? = null

    /** 快照归属的 userid：换账号/登出后旧快照与待确认集合一律作废。 */
    private var snapshotOwner: String? = null

    /** 已乐观标记为「喜欢」但服务端映射尚未确认的 hash（fileid 记为 ""）。 */
    private val pendingLikes = mutableSetOf<String>()

    /** 已乐观标记为「取消喜欢」但服务端映射可能仍有残留的 hash。 */
    private val pendingUnlikes = mutableSetOf<String>()

    /**
     * 读取歌单列表与「我喜欢」映射（阻塞；调用方在 IO 线程）。
     *
     * - 未登录：清空内存状态并返回 `Snapshot(emptyList(), emptyMap())`（不抛异常，同契约 §3.3）。
     * - `force = false` 且同一账号已有内存快照：直接返回快照，不发请求。
     * - 否则重新拉取 `user_playlist` + like 歌单的 `playlist_track_all`；
     *   成功写入内存快照并返回。
     * - 失败：有同一账号的旧快照则回退旧快照；否则抛异常（[LibraryException] 或原异常）。
     *
     * `context` 目前不参与请求/缓存（保留契约签名，便于后续接本地缓存）。
     */
    @Synchronized
    fun load(context: Context, force: Boolean = false): Snapshot {
        val auth = currentAuth()
        if (!auth.loggedIn) {
            clearState()
            return Snapshot(emptyList(), emptyMap())
        }
        if (snapshotOwner != auth.userid) {
            // 换了账号：旧快照与待确认集合不能复用。
            clearState()
        }
        val cached = snapshot
        if (!force && cached != null) return cached
        return try {
            val fresh = fetchSnapshot(auth)
            snapshot = fresh
            snapshotOwner = auth.userid
            Log.i(TAG, "load 成功: 歌单=${fresh.playlists.size} 已喜欢=${fresh.liked.size}")
            fresh
        } catch (error: Exception) {
            Log.w(TAG, "load 失败: ${error.javaClass.simpleName}")
            if (cached != null) return cached
            throw if (error is LibraryException) error else LibraryException("歌单加载失败", error)
        }
    }

    /**
     * 切换「喜欢」（阻塞；调用方在 IO 线程）。返回切换后的状态：`true`=已喜欢，`false`=已移出。
     *
     * 语义对齐 `src/features/library/store.ts` 的 `toggleLike`：
     * - 未登录 → `IllegalStateException("请先登录")`；
     * - 找到「我喜欢」歌单（必要时强制刷新一次列表）；
     * - 已喜欢：用 liked 映射里的 fileid 调 `playlist_tracks_del`（fileid 为空时先强制刷新映射）；
     * - 未喜欢：调 `playlist_tracks_add`，data 串见 [buildAddTrackData]；
     * - 成功后更新内存 liked / 歌单 count 并 emit `MoeKoeLibrary:changed`。
     */
    @Synchronized
    fun toggleLike(context: Context, track: Track): Boolean {
        val auth = currentAuth()
        if (!auth.loggedIn) throw IllegalStateException("请先登录")
        if (track.hash.isBlank()) throw IllegalStateException("缺少歌曲信息，无法操作")

        var current = load(context, force = false)
        var likePlaylist = current.playlists.firstOrNull { it.isLike }
        if (likePlaylist == null) {
            // 缓存里没有「我喜欢」（列表过期/刚创建）：强制刷新一次再判断。
            current = load(context, force = true)
            likePlaylist = current.playlists.firstOrNull { it.isLike }
        }
        val like = likePlaylist ?: throw IllegalStateException("没有找到\"我喜欢\"歌单")

        val existing = current.liked[track.hash]
        if (existing != null) {
            var fileid = existing
            var target = like
            if (fileid.isEmpty()) {
                // 刚加入、服务端还没回填 fileid：强制刷新一次映射（对齐 refreshLikedMap）。
                current = load(context, force = true)
                target = current.playlists.firstOrNull { it.isLike } ?: target
                fileid = current.liked[track.hash].orEmpty()
            }
            if (fileid.isEmpty()) {
                // 服务端索引有延迟（实测新加的歌约 1~2 秒后才出现在 playlist_track_all）：
                // 刚点完喜欢马上点取消时，等一小会儿再强制刷新一次，避免误报「暂时无法移出」。
                runCatching { Thread.sleep(LIKE_INDEX_RETRY_DELAY_MS) }
                current = load(context, force = true)
                target = current.playlists.firstOrNull { it.isLike } ?: target
                fileid = current.liked[track.hash].orEmpty()
            }
            if (fileid.isEmpty()) throw IllegalStateException("暂时无法移出，请稍后再试")

            deleteSongs(auth, target.listid, fileid, "移除失败")

            pendingUnlikes.add(track.hash)
            pendingLikes.remove(track.hash)
            val liked = LinkedHashMap(current.liked)
            liked.remove(track.hash)
            replaceSnapshot(
                playlists = bumpPlaylistCount(current.playlists, target.listid, -1),
                liked = liked,
                owner = auth.userid,
            )
            emitChanged()
            Log.i(TAG, "toggleLike 成功: 已移出")
            return false
        }

        addSong(auth, like.listid, buildAddTrackData(track), "收藏失败")

        pendingLikes.add(track.hash)
        pendingUnlikes.remove(track.hash)
        val liked = LinkedHashMap(current.liked)
        // 服务端索引有延迟：先记成已喜欢、fileid 待回填（""），后续取消喜欢时会先强制刷新映射。
        liked[track.hash] = ""
        replaceSnapshot(
            playlists = bumpPlaylistCount(current.playlists, like.listid, 1),
            liked = liked,
            owner = auth.userid,
        )
        emitChanged()
        Log.i(TAG, "toggleLike 成功: 已喜欢")
        return true
    }

    /**
     * 把歌曲加到指定歌单（阻塞；调用方在 IO 线程）。成功返回 `true`。
     *
     * 语义对齐 `store.ts` 的 `addToPlaylist`：调用 `playlist_tracks_add({listid, data})`；
     * 成功后 emit `MoeKoeLibrary:changed`。若目标正是「我喜欢」且内存快照可用，
     * 同步把该曲标记为已喜欢（`pendingLikes`）并更新歌单 count；其它歌单只更新 count。
     */
    @Synchronized
    fun addToPlaylist(context: Context, listid: String, track: Track): Boolean {
        val auth = currentAuth()
        if (!auth.loggedIn) throw IllegalStateException("请先登录")
        if (track.hash.isBlank()) throw IllegalStateException("缺少歌曲信息，无法操作")
        if (listid.isBlank()) throw IllegalStateException("缺少歌单信息，无法操作")

        // 仅用于成功后同步内存快照；快照缺失时不额外发请求（调用方通常已 load 过）。
        val current = snapshot?.takeIf { snapshotOwner == auth.userid }

        addSong(auth, listid, buildAddTrackData(track), "收藏失败")

        if (current != null) {
            val targetsLikePlaylist = current.playlists.any { it.isLike && it.listid == listid }
            val liked = LinkedHashMap(current.liked)
            if (targetsLikePlaylist) {
                pendingLikes.add(track.hash)
                pendingUnlikes.remove(track.hash)
                if (!liked.containsKey(track.hash)) liked[track.hash] = ""
            }
            replaceSnapshot(
                playlists = bumpPlaylistCount(current.playlists, listid, 1),
                liked = liked,
                owner = auth.userid,
            )
        }
        emitChanged()
        Log.i(TAG, "addToPlaylist 成功: 已加入歌单")
        return true
    }

    /**
     * 系统分享面板：`ACTION_SEND` + `text/plain` + `createChooser(..., "分享歌曲")`。
     * 文案与 JS `src/lib/share.ts` 完全一致：
     * `分享歌曲《<artist> - <title>》,快来听听吧! https://music.moekoe.cn/share/?hash=<hash>`。
     *
     * 用 applicationContext + `FLAG_ACTIVITY_NEW_TASK` 启动，主线程/RN 模块线程/IO 线程均可调用。
     */
    fun share(context: Context, track: Track) {
        val url = "$SHARE_BASE_URL${track.hash}"
        val message = "分享歌曲《${track.artist} - ${track.title}》,快来听听吧! $url"
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, message)
        }
        val chooser = Intent.createChooser(send, SHARE_DIALOG_TITLE).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val host: Context = context.applicationContext ?: context
        host.startActivity(chooser)
    }

    /** 清空内存快照与待确认集合（例如登出/切换账号/JS 侧要求重新加载时）。下次 load 会重新请求。 */
    @Synchronized
    fun invalidate() {
        clearState()
        Log.i(TAG, "invalidate: 已清空歌单/喜欢内存快照")
    }

    // ------------------------------------------------------------ 内部状态

    private fun clearState() {
        snapshot = null
        snapshotOwner = null
        pendingLikes.clear()
        pendingUnlikes.clear()
    }

    private fun replaceSnapshot(playlists: List<Playlist>, liked: Map<String, String>, owner: String) {
        snapshot = Snapshot(playlists, liked)
        snapshotOwner = owner
    }

    private fun bumpPlaylistCount(playlists: List<Playlist>, listid: String, delta: Int): List<Playlist> =
        if (listid.isEmpty()) {
            playlists
        } else {
            playlists.map { playlist ->
                if (playlist.listid == listid) {
                    playlist.copy(count = maxOf(0, playlist.count + delta))
                } else {
                    playlist
                }
            }
        }

    // ------------------------------------------------------------ 会话读取

    private fun currentAuth(): LibraryAuth {
        val session = PlayerModule.resolverSession
        return LibraryAuth(
            token = session["token"].orEmpty(),
            userid = session["userid"].orEmpty(),
        )
    }

    /** request.js：`dfid = options?.cookie?.dfid || '-'`。 */
    private fun currentDfid(): String =
        PlayerModule.resolverSession["dfid"]?.takeIf { it.isNotEmpty() } ?: "-"

    /**
     * request.js：`mid = `${options?.cookie?.KUGOU_API_MID}``（缺失时 JS 得到 "undefined"）。
     * 这里与 NativeSongResolver 一致：`KUGOU_API_MID` 缺失且 `mid` 存在时优先用 `mid`。
     */
    private fun currentMid(): String {
        val session = PlayerModule.resolverSession
        val kugouMid = session["KUGOU_API_MID"]?.takeIf { it.isNotEmpty() }
        val legacyMid = session["mid"]?.takeIf { it.isNotEmpty() }
        return kugouMid ?: legacyMid ?: "undefined"
    }

    // ------------------------------------------------------------ 业务请求

    /** `user_playlist({ page: 1, pagesize: 200 })` → `data.info[]` → 歌单列表。 */
    private fun fetchSnapshot(auth: LibraryAuth): Snapshot {
        val playlists = fetchPlaylists(auth)
        val like = playlists.firstOrNull { it.isLike }
        val liked: Map<String, String> = if (like == null) {
            emptyMap()
        } else {
            mergeLikedSnapshot(fetchLikedRefs(auth, like.gid), pendingLikes, pendingUnlikes)
        }
        return Snapshot(playlists, liked)
    }

    /**
     * `api/module/user_playlist.js`：
     * POST `/v7/get_all_list`，x-router `cloudlist.service.kugou.com`；
     * query 业务参数 `{plat:1, userid:Number(userid), token}`；body 见 [buildUserPlaylistBody]。
     */
    private fun fetchPlaylists(auth: LibraryAuth): List<Playlist> {
        val customParams = linkedMapOf(
            "plat" to "1",
            "userid" to auth.userid,
            "token" to auth.token,
        )
        val body = buildUserPlaylistBody(auth.userid, auth.token, USER_PLAYLIST_PAGE, USER_PLAYLIST_PAGE_SIZE)
        val request = buildAndroidRequest(
            path = "/v7/get_all_list",
            method = "POST",
            customParams = customParams,
            body = body,
            xRouter = ROUTER_CLOUDLIST,
            auth = auth,
            clienttime = nowSeconds(),
            dfid = currentDfid(),
            mid = currentMid(),
        )
        val root = execute(request, "歌单加载失败")
        checkReadResponse(root, "歌单加载失败", "info")
        return parsePlaylists(root)
    }

    /**
     * `playlist_track_all`（gid，page 1..4，pagesize 300）→ `hash -> fileid` 映射。
     * 对齐 `library-api.ts` 的 `fetchPlaylistTrackRefs`：每页 `songs.length < 300` 或已取满
     * `list_info.count` 就提前结束；hash 与 fileid 都非空才收录。
     */
    private fun fetchLikedRefs(auth: LibraryAuth, gid: String): Map<String, String> {
        val liked = LinkedHashMap<String, String>()
        for (page in 1..TRACK_REF_MAX_PAGES) {
            val root = fetchTrackRefPage(auth, gid, page)
            val data = root.optJSONObject("data")
            val songs = data?.optJSONArray("songs")
            val count = songs?.length() ?: 0
            if (songs != null) {
                for (index in 0 until songs.length()) {
                    val item = songs.optJSONObject(index) ?: continue
                    val hash = pickText(jsonValue(item, "hash"))
                    val fileid = pickStringLike(jsonValue(item, "fileid"))
                    if (hash.isNotEmpty() && fileid.isNotEmpty()) liked[hash] = fileid
                }
            }
            val total = pickNumber(jsonValue(data?.optJSONObject("list_info"), "count"))
            if (shouldStopTrackRefPage(count, total, page, TRACK_REF_PAGE_SIZE)) break
        }
        return liked
    }

    /**
     * `api/module/playlist_track_all.js`：
     * GET `/pubsongs/v2/get_other_list_file_nofilt`（无 x-router，走网关默认）；
     * query `{area_code:1, begin_idx:(page-1)*pagesize, plat:1, type:1, mode:1,
     * personal_switch:1, extend_fields:'abtags,hot_cmt,popularization', pagesize,
     * global_collection_id:gid}`；无 body。
     */
    private fun fetchTrackRefPage(auth: LibraryAuth, gid: String, page: Int): JSONObject {
        val beginIdx = (page - 1) * TRACK_REF_PAGE_SIZE
        val params = linkedMapOf(
            "area_code" to "1",
            "begin_idx" to beginIdx.toString(),
            "plat" to "1",
            "type" to "1",
            "mode" to "1",
            "personal_switch" to "1",
            "extend_fields" to "abtags,hot_cmt,popularization",
            "pagesize" to TRACK_REF_PAGE_SIZE.toString(),
            "global_collection_id" to gid,
        )
        val request = buildAndroidRequest(
            path = "/pubsongs/v2/get_other_list_file_nofilt",
            method = "GET",
            customParams = params,
            body = null,
            xRouter = null,
            auth = auth,
            clienttime = nowSeconds(),
            dfid = currentDfid(),
            mid = currentMid(),
        )
        val root = execute(request, "喜欢列表加载失败")
        checkReadResponse(root, "喜欢列表加载失败", "songs")
        return root
    }

    /**
     * `api/module/playlist_tracks_add.js`：
     * POST `/cloudlist.service/v6/add_song`（无 x-router）；query `{last_time, last_area:'gztx', userid, token}`；
     * body 见 [buildAddSongBody]。成功条件：`status == 1`（对齐 `ensureOk`）。
     */
    private fun addSong(auth: LibraryAuth, listid: String, data: String, fallbackMessage: String) {
        val clienttime = nowSeconds()
        val body = buildAddSongBody(auth.userid, auth.token, listid, data)
        val customParams = linkedMapOf(
            "last_time" to clienttime.toString(),
            "last_area" to "gztx",
            "userid" to auth.userid,
            "token" to auth.token,
        )
        val request = buildAndroidRequest(
            path = "/cloudlist.service/v6/add_song",
            method = "POST",
            customParams = customParams,
            body = body,
            xRouter = null,
            auth = auth,
            clienttime = clienttime,
            dfid = currentDfid(),
            mid = currentMid(),
        )
        val root = execute(request, fallbackMessage)
        checkWriteResponse(root, fallbackMessage)
    }

    /**
     * `api/module/playlist_tracks_del.js`：
     * POST `/v4/delete_songs`，x-router `cloudlist.service.kugou.com`；无业务 query（仅默认参数）；
     * body 见 [buildDeleteSongsBody]。成功条件：`status == 1`（对齐 `ensureOk`）。
     */
    private fun deleteSongs(auth: LibraryAuth, listid: String, fileids: String, fallbackMessage: String) {
        val body = buildDeleteSongsBody(auth.userid, auth.token, listid, fileids)
        val request = buildAndroidRequest(
            path = "/v4/delete_songs",
            method = "POST",
            customParams = emptyMap(),
            body = body,
            xRouter = ROUTER_CLOUDLIST,
            auth = auth,
            clienttime = nowSeconds(),
            dfid = currentDfid(),
            mid = currentMid(),
        )
        val root = execute(request, fallbackMessage)
        checkWriteResponse(root, fallbackMessage)
    }

    // ------------------------------------------------------------ 响应解析

    /**
     * `library-api.ts` 的 `fetchLibraryPlaylists` 字段解析：
     * `data.info[]`，跳过缺 listid/gid/name 或 `authors` 为 JS truthy（收藏的专辑）的项；
     * `isLike = name == "我喜欢"`；`count = pickNumber(count)`。
     */
    private fun parsePlaylists(root: JSONObject): List<Playlist> {
        val data = root.optJSONObject("data") ?: return emptyList()
        val info = data.optJSONArray("info") ?: return emptyList()
        val result = ArrayList<Playlist>(info.length())
        for (index in 0 until info.length()) {
            val item = info.optJSONObject(index) ?: continue
            val listid = pickStringLike(jsonValue(item, "listid"))
            val gid = pickStringLike(jsonValue(item, "list_create_gid"))
            val name = pickText(jsonValue(item, "name"))
            // authors 字段存在（JS truthy）说明是收藏的专辑，不算歌单 —— 同 library-api.ts。
            if (listid.isEmpty() || gid.isEmpty() || name.isEmpty() || isJsTruthy(jsonValue(item, "authors"))) {
                continue
            }
            result.add(
                Playlist(
                    listid = listid,
                    gid = gid,
                    name = name,
                    count = normalizeCount(pickNumber(jsonValue(item, "count"))),
                    isLike = name == LIKE_PLAYLIST_NAME,
                )
            )
        }
        return result
    }

    /** JS `count` 是 number；契约里是 Int，负值/越界收敛到安全范围。 */
    private fun normalizeCount(value: Double): Int = when {
        !value.isFinite() || value <= 0.0 -> 0
        value >= Int.MAX_VALUE.toDouble() -> Int.MAX_VALUE
        else -> value.toInt()
    }

    // ------------------------------------------------------------ HTTP

    /**
     * 发送请求并解析 JSON。资源关闭：`outputStream`/`reader` 用 `use`，连接在 finally 里 `disconnect`。
     *
     * 错误处理：
     * - 非 2xx：优先取响应体里的服务端 message，否则 `"$fallbackMessage（HTTP $code）"`；
     * - 2xx 但不是 JSON：`"$fallbackMessage（响应解析失败）"`；
     * - 网络/IO 异常：`"$fallbackMessage：网络异常，请稍后重试"`（不把底层异常/URL 拼进用户文案）。
     */
    private fun execute(request: LibraryHttpRequest, fallbackMessage: String): JSONObject {
        var connection: HttpURLConnection? = null
        try {
            val conn = (URL(request.url).openConnection() as HttpURLConnection).apply {
                requestMethod = request.method
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                useCaches = false
                for ((name, value) in request.headers) {
                    setRequestProperty(name, value)
                }
            }
            connection = conn
            val body = request.body
            if (body != null) {
                conn.doOutput = true
                conn.outputStream.use { stream ->
                    stream.write(body.toByteArray(Charsets.UTF_8))
                    stream.flush()
                }
            }
            val code = conn.responseCode
            val text: String = if (code in 200..299) {
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } else {
                runCatching {
                    conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                }.getOrDefault("")
            }
            if (code !in 200..299) {
                Log.w(TAG, "HTTP $code ${request.method} ${request.path}")
                val parsed = runCatching { JSONObject(text) }.getOrNull()
                throw LibraryException(serverMessage(parsed) ?: "$fallbackMessage（HTTP $code）")
            }
            val root = runCatching { JSONObject(text) }.getOrNull()
            if (root == null) {
                Log.w(TAG, "响应不是 JSON: ${request.method} ${request.path} (${text.length} chars)")
                throw LibraryException("$fallbackMessage（响应解析失败）")
            }
            return root
        } catch (error: LibraryException) {
            throw error
        } catch (error: Exception) {
            // 不打印异常消息（可能含 URL/主机信息以外的东西），只记类名。
            Log.w(TAG, "请求异常 ${request.method} ${request.path}: ${error.javaClass.simpleName}")
            throw LibraryException("$fallbackMessage：网络异常，请稍后重试", error)
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * 读接口成功判定：对齐 request.js（`status === 0` 或 `error_code` 非 0 即失败）并补一层保护：
     * 若 `status` 存在且非 1，且拿不到可解析的列表（[listKey] 数组），也按失败处理，
     * 避免把服务端错误静默当成「空歌单」。正常成功响应为 `status = 1 + data.{info|songs}`。
     */
    private fun checkReadResponse(root: JSONObject, fallbackMessage: String, listKey: String) {
        if (isErrorCodeNonZero(root)) {
            throw LibraryException(serverMessage(root) ?: fallbackMessage)
        }
        val hasStatus = root.has("status")
        val status = root.optInt("status", -1)
        val data = root.optJSONObject("data")
        if (hasStatus && status != 1) {
            val list = data?.optJSONArray(listKey)
            if (status == 0 || list == null) {
                throw LibraryException(serverMessage(root) ?: fallbackMessage)
            }
            return
        }
        if (!hasStatus && data == null) {
            val message = serverMessage(root)
            if (message != null) throw LibraryException(message)
        }
    }

    /** 写接口成功判定：对齐 request.js 的失败条件 + `ensureOk`（`status == 1`）。 */
    private fun checkWriteResponse(root: JSONObject, fallbackMessage: String) {
        val status = if (root.has("status")) root.optInt("status", 0) else 0
        if (status != 1 || isErrorCodeNonZero(root)) {
            throw LibraryException(serverMessage(root) ?: fallbackMessage)
        }
    }

    /** 对齐 request.js：`error_code` 为 truthy 且 `!== 0` 即失败（空串/0/false/缺失不算）。 */
    private fun isErrorCodeNonZero(root: JSONObject): Boolean {
        val raw = root.opt("error_code") ?: return false
        if (raw == JSONObject.NULL) return false
        return when (raw) {
            is Number -> raw.toDouble() != 0.0
            is String -> raw.isNotEmpty()
            is Boolean -> raw
            else -> true
        }
    }

    /** 服务端错误文案：`error_msg` / `error` / `msg` / `message` / `errmsg`（含 `data.*` 兜底）。 */
    private fun serverMessage(root: JSONObject?): String? {
        if (root == null) return null
        val data = root.optJSONObject("data")
        val text = pickText(
            jsonValue(root, "error_msg"),
            jsonValue(root, "error"),
            jsonValue(root, "msg"),
            jsonValue(root, "message"),
            jsonValue(root, "errmsg"),
            jsonValue(data, "error_msg"),
            jsonValue(data, "error"),
            jsonValue(data, "msg"),
            jsonValue(data, "message"),
        )
        return text.ifEmpty { null }
    }

    // ------------------------------------------------------------ 事件

    /**
     * 通知 JS 侧歌单/喜欢状态变化（`native-player-bridge.ts` 去抖后 `libraryActions.refresh()`）。
     * 经 `PlayerModule.sleepObserver` 的弱引用发出；弱引用为空或 React 上下文已销毁时静默忽略，
     * 绝不让一次事件发送影响动作结果。
     */
    private fun emitChanged() {
        runCatching {
            PlayerModule.sleepObserver.get()?.emitNativeEvent(EVENT_LIBRARY_CHANGED, null)
        }.onFailure { error ->
            Log.w(TAG, "emit $EVENT_LIBRARY_CHANGED 失败: ${error.javaClass.simpleName}")
        }
    }
}
