package com.moekoe.music.player

/**
 * NativeLibrary / NativePlayerPrefs 纯逻辑回归（不依赖 Android Context / 网络 / org.json 运行时）。
 *
 * 覆盖点：
 * - 请求构造：与 `api/module/` 下对应模块 + `api/util/request.js` + `api/util/helper.js` 对齐的
 *   URL（方法 / 路径 / query 顺序与编码）、body（字段顺序 / 数字处理 / JSON 转义）、headers、
 *   lite 签名字符串；期望值由 `verify-vectors.cjs` 用真实 JS 模块 + 真实 helper 生成。
 * - data 串格式：`<artist> - <title>|<hash>|<albumId>|<albumAudioId>` 的 `,|` 清洗与空值保留。
 * - 数字处理：`Number(raw || 0)` / `Number(s)` → JSON 数值字面量（含 0x/0b/0o、空串、NaN→null）。
 * - 响应辅助纯逻辑：`isJsTruthy`（authors 跳过）、`pickText/pickStringLike/pickNumber`、
 *   翻页提前结束条件 `shouldStopTrackRefPage`。
 * - 乐观喜欢映射：`mergeLikedSnapshot` 对 pendingLikes / pendingUnlikes 的合并（对齐 store.ts）。
 * - 偏好校验：`NativePlayerPrefs.normalizeQuality / normalizeRate`。
 *
 * 不覆盖（需要 Android 环境，由构建/真机验证）：HTTP 发送与错误处理、org.json 响应解析、
 * `share` 的 Intent、`NativeLibraryModule` 的 RN 桥、SharedPreferences 读写、事件发送。
 *
 * 编译/运行方式见同目录 README.md；`TestPlayerStub.kt` 仅提供 `PlayerModule` 编译桩。
 */

// 所有测试值均为假值，不对应任何真实账号/设备。
private const val TEST_TOKEN = "test-token-abc"
private const val TEST_USERID = "10001"
private const val TEST_DFID = "test-dfid"
private const val TEST_MID = "test-mid-xyz"
private const val TEST_CLIENTTIME = 1700000000L
private const val TEST_HASH = "ABCDEF0123456789ABCDEF0123456789"
private const val TEST_LISTID = "123456"
private const val TEST_GID = "GID_ABC"
private const val TEST_UA = "Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi"
private const val TEST_ACCEPT = "application/json, text/plain, */*"

private val TEST_AUTH = LibraryAuth(token = TEST_TOKEN, userid = TEST_USERID)

// ---------------------------------------------------------------- 小工具

/** `api/module/playlist_track_all.js` 的 GET 请求（page 1..4，pagesize 300）。 */
private fun trackAllRequest(page: Int): LibraryHttpRequest {
    val beginIdx = (page - 1) * 300
    val params = linkedMapOf(
        "area_code" to "1",
        "begin_idx" to beginIdx.toString(),
        "plat" to "1",
        "type" to "1",
        "mode" to "1",
        "personal_switch" to "1",
        "extend_fields" to "abtags,hot_cmt,popularization",
        "pagesize" to "300",
        "global_collection_id" to TEST_GID,
    )
    return buildAndroidRequest(
        path = "/pubsongs/v2/get_other_list_file_nofilt",
        method = "GET",
        customParams = params,
        body = null,
        xRouter = null,
        auth = TEST_AUTH,
        clienttime = TEST_CLIENTTIME,
        dfid = TEST_DFID,
        mid = TEST_MID,
    )
}

/** `api/module/playlist_tracks_add.js` 的 POST 请求（无 x-router）。 */
private fun addSongRequest(listid: String, data: String): LibraryHttpRequest {
    val body = buildAddSongBody(TEST_USERID, TEST_TOKEN, listid, data)
    val params = linkedMapOf(
        "last_time" to TEST_CLIENTTIME.toString(),
        "last_area" to "gztx",
        "userid" to TEST_USERID,
        "token" to TEST_TOKEN,
    )
    return buildAndroidRequest(
        path = "/cloudlist.service/v6/add_song",
        method = "POST",
        customParams = params,
        body = body,
        xRouter = null,
        auth = TEST_AUTH,
        clienttime = TEST_CLIENTTIME,
        dfid = TEST_DFID,
        mid = TEST_MID,
    )
}

private fun checkCommonHeaders(req: LibraryHttpRequest, expectContentType: Boolean) {
    check(req.headers["User-Agent"] == TEST_UA)
    check(req.headers["Accept"] == TEST_ACCEPT)
    check(req.headers["dfid"] == TEST_DFID)
    check(req.headers["clienttime"] == TEST_CLIENTTIME.toString())
    check(req.headers["mid"] == TEST_MID)
    check(req.headers["kg-rc"] == "1")
    check(req.headers["kg-thash"] == "5d816a0")
    check(req.headers["kg-rec"] == "1")
    check(req.headers["kg-rf"] == "B9EDA08A64250DEFFBCADDEE00F8F25F")
    if (expectContentType) {
        check(req.headers["Content-Type"] == "application/json")
    } else {
        check(!req.headers.containsKey("Content-Type"))
    }
}

// ---------------------------------------------------------------- 登录态

private fun authLoggedInMatchesJs() {
    // JS: Boolean(session.userid && session.userid !== '0' && session.token)
    check(!LibraryAuth("", "").loggedIn)
    check(!LibraryAuth(TEST_TOKEN, "").loggedIn)
    check(!LibraryAuth("", TEST_USERID).loggedIn)
    check(!LibraryAuth(TEST_TOKEN, "0").loggedIn)
    check(LibraryAuth(TEST_TOKEN, TEST_USERID).loggedIn)
    check(LibraryAuth(" ", TEST_USERID).loggedIn) // JS 非空字符串为真
}

// ---------------------------------------------------------------- data 串 / body

private fun addTrackDataMatchesJs() {
    val like = NativeLibrary.Track(
        hash = TEST_HASH,
        title = "Title",
        artist = "Artist",
        albumId = "111",
        albumAudioId = "222",
    )
    check(buildAddTrackData(like) == "Artist - Title|$TEST_HASH|111|222")

    // library-api.ts: name 里的 `,` 与 `|` 替换为空格；缺省 album 字段保留空串。
    val plain = NativeLibrary.Track(hash = "HASH0001", title = "T|X,Y", artist = "A,B|C")
    check(buildAddTrackData(plain) == "A B C - T X Y|HASH0001||")

    val emptyAlbum = NativeLibrary.Track(hash = "H2", title = "T", artist = "A", albumId = "", albumAudioId = "")
    check(buildAddTrackData(emptyAlbum) == "A - T|H2||")

    val allSeparators = NativeLibrary.Track(
        hash = "H3",
        title = "a,b|c",
        artist = "x,y|z",
        albumId = "1",
        albumAudioId = "2",
    )
    check(buildAddTrackData(allSeparators) == "x y z - a b c|H3|1|2")
}

private fun addSongResourcesParseDataString() {
    val two = buildAddSongResourcesJson("A - B|H1|1|2,C - D|H2||")
    check(
        two ==
            """[{"number":1,"name":"A - B","hash":"H1","size":0,"sort":0,"timelen":0,"bitrate":0,"album_id":1,"mixsongid":2},{"number":1,"name":"C - D","hash":"H2","size":0,"sort":0,"timelen":0,"bitrate":0,"album_id":0,"mixsongid":0}]"""
    )

    // 缺第 3/4 段：JS `Number(undefined || 0)` → 0。
    val missing = buildAddSongResourcesJson("A - B|H")
    check(
        missing ==
            """[{"number":1,"name":"A - B","hash":"H","size":0,"sort":0,"timelen":0,"bitrate":0,"album_id":0,"mixsongid":0}]"""
    )
}

private fun addSongResourceNumberCoercion() {
    val json = buildAddSongResourcesJson("n|h| 42 |007,m|h|0x10|1.5,k|h|abc|-0,q|h|  -12.50 |1e3")
    val expected =
        """[{"number":1,"name":"n","hash":"h","size":0,"sort":0,"timelen":0,"bitrate":0,"album_id":42,"mixsongid":7},""" +
            """{"number":1,"name":"m","hash":"h","size":0,"sort":0,"timelen":0,"bitrate":0,"album_id":16,"mixsongid":1.5},""" +
            """{"number":1,"name":"k","hash":"h","size":0,"sort":0,"timelen":0,"bitrate":0,"album_id":null,"mixsongid":0},""" +
            """{"number":1,"name":"q","hash":"h","size":0,"sort":0,"timelen":0,"bitrate":0,"album_id":-12.5,"mixsongid":1000}]"""
    check(json == expected)

    // JS `Number(raw || 0)` → JSON.stringify 的逐项边界（与 node 对照）。
    check(jsNumberJsonLiteral(null) == "0")
    check(jsNumberJsonLiteral("") == "0")
    check(jsNumberJsonLiteral("   ") == "0")
    check(jsNumberJsonLiteral("+5") == "5")
    check(jsNumberJsonLiteral(".5") == "0.5")
    check(jsNumberJsonLiteral("5.") == "5")
    check(jsNumberJsonLiteral("0b101") == "5")
    check(jsNumberJsonLiteral("0o17") == "15")
    check(jsNumberJsonLiteral("-0x10") == "null") // JS Number("-0x10") 是 NaN
    check(jsNumberJsonLiteral("1_000") == "null")
    check(jsNumberJsonLiteral("Infinity") == "null") // JSON.stringify(Infinity) → null
    check(jsNumberJsonLiteral("-Infinity") == "null")
    check(jsNumberJsonLiteral("NaN") == "null")
    check(jsNumberJsonLiteral("9007199254740993") == "9007199254740992") // 按 IEEE-754 双精度取整
}

private fun deleteSongsFileidCoercion() {
    val body = buildDeleteSongsBody("u", "t", "1", " 42 , 007 ")
    check(
        body ==
            """{"listid":"1","userid":"u","data":[{"fileid":42},{"fileid":7}],"type":0,"token":"t","list_ver":0}"""
    )

    val bad = buildDeleteSongsBody("u", "t", "1", "abc")
    check(
        bad ==
            """{"listid":"1","userid":"u","data":[{"fileid":null}],"type":0,"token":"t","list_ver":0}"""
    )
}

// ---------------------------------------------------------------- JSON / MD5 / 签名

private fun jsonStringMatchesJsonStringify() {
    check(jsonString("a/b") == "\"a/b\"") // JS JSON.stringify 不转义 `/`
    check(jsonString("《歌》") == "\"《歌》\"")
    check(jsonString("line1\nline2") == "\"line1\\nline2\"")

    // 与 node `JSON.stringify` 对照：引号、反斜杠、换行/Tab/CR/退格/换页、控制字符、斜杠、中文。
    val input = "a\"b\\c\nd\te\rf\bg\u0001h/i《歌》"
    val expected = "\"a\\\"b\\\\c\\nd\\te\\rf\\bg\\u0001h/i《歌》\""
    check(jsonString(input) == expected)

    // 0x00/0x1f 转 \u00xx；0x7f（DEL）不转义（同 JS）。
    check(jsonString("\u0000\u001f\u007f") == "\"\\u0000\\u001f\u007f\"")
    check(jsonString("\u000C") == "\"\\f\"")
}

private fun md5KnownVectors() {
    check(md5Hex("") == "d41d8cd98f00b204e9800998ecf8427e")
    check(md5Hex("abc") == "900150983cd24fb0d6963f7d28e17f72")
    check(md5Hex("中文") == "a7bac2239fcdcb3a067903d8077c4a07")
}

private fun signAndroidRequestMatchesHelper() {
    // 期望值由 verify-vectors.cjs 调用真实 api/util/helper.js（process.env.platform='lite'）生成。
    val body = buildUserPlaylistBody(TEST_USERID, TEST_TOKEN, 1, 200)
    val params = linkedMapOf(
        "dfid" to TEST_DFID,
        "mid" to TEST_MID,
        "uuid" to "-",
        "appid" to "3116",
        "clientver" to "11440",
        "clienttime" to TEST_CLIENTTIME.toString(),
        "token" to TEST_TOKEN,
        "userid" to TEST_USERID,
        "plat" to "1",
    )
    val expected = "4c8c514bef9cc1c9313c6e9ca5f989d4"
    check(signAndroidRequest(params, body) == expected)

    // 签名字典序：参数插入顺序不影响结果。
    val reversed = LinkedHashMap<String, String>()
    for (key in params.keys.reversed()) reversed[key] = params.getValue(key)
    check(signAndroidRequest(reversed, body) == expected)

    // body 参与签名：差一个空格就不同。
    check(signAndroidRequest(params, "$body ") != expected)

    // GET（body 为空串）的向量：playlist_track_all page 1。
    val getParams = linkedMapOf(
        "dfid" to TEST_DFID,
        "mid" to TEST_MID,
        "uuid" to "-",
        "appid" to "3116",
        "clientver" to "11440",
        "clienttime" to TEST_CLIENTTIME.toString(),
        "token" to TEST_TOKEN,
        "userid" to TEST_USERID,
        "area_code" to "1",
        "begin_idx" to "0",
        "plat" to "1",
        "type" to "1",
        "mode" to "1",
        "personal_switch" to "1",
        "extend_fields" to "abtags,hot_cmt,popularization",
        "pagesize" to "300",
        "global_collection_id" to TEST_GID,
    )
    check(signAndroidRequest(getParams, "") == "909ccf12c2f920b43e94ba91c5fb0a91")
}

// ---------------------------------------------------------------- 四个端点请求向量（与 JS 逐字段对照）

private fun userPlaylistRequestMatchesJsVector() {
    val body = buildUserPlaylistBody(TEST_USERID, TEST_TOKEN, 1, 200)
    check(
        body ==
            """{"userid":"10001","token":"test-token-abc","total_ver":979,"type":2,"page":1,"pagesize":200}"""
    )
    val req = buildAndroidRequest(
        path = "/v7/get_all_list",
        method = "POST",
        customParams = linkedMapOf(
            "plat" to "1",
            "userid" to TEST_USERID,
            "token" to TEST_TOKEN,
        ),
        body = body,
        xRouter = "cloudlist.service.kugou.com",
        auth = TEST_AUTH,
        clienttime = TEST_CLIENTTIME,
        dfid = TEST_DFID,
        mid = TEST_MID,
    )
    check(req.method == "POST")
    check(req.path == "/v7/get_all_list")
    check(req.body == body)
    check(
        req.url ==
            "https://gateway.kugou.com/v7/get_all_list?dfid=test-dfid&mid=test-mid-xyz&uuid=-&appid=3116&clientver=11440&clienttime=1700000000&token=test-token-abc&userid=10001&plat=1&signature=4c8c514bef9cc1c9313c6e9ca5f989d4"
    )
    check(req.headers["x-router"] == "cloudlist.service.kugou.com")
    check(req.headers.size == 11)
    checkCommonHeaders(req, expectContentType = true)
}

private fun addSongLikeRequestMatchesJsVector() {
    val track = NativeLibrary.Track(
        hash = TEST_HASH,
        title = "Title",
        artist = "Artist",
        albumId = "111",
        albumAudioId = "222",
    )
    val data = buildAddTrackData(track)
    check(data == "Artist - Title|$TEST_HASH|111|222")
    val req = addSongRequest(TEST_LISTID, data)
    check(req.method == "POST")
    check(req.path == "/cloudlist.service/v6/add_song")
    check(
        req.body ==
            """{"userid":"10001","token":"test-token-abc","listid":"123456","list_ver":0,"type":0,"slow_upload":1,"scene":"false;null","data":[{"number":1,"name":"Artist - Title","hash":"ABCDEF0123456789ABCDEF0123456789","size":0,"sort":0,"timelen":0,"bitrate":0,"album_id":111,"mixsongid":222}]}"""
    )
    check(
        req.url ==
            "https://gateway.kugou.com/cloudlist.service/v6/add_song?dfid=test-dfid&mid=test-mid-xyz&uuid=-&appid=3116&clientver=11440&clienttime=1700000000&token=test-token-abc&userid=10001&last_time=1700000000&last_area=gztx&signature=8419e57ee044d64bb4a955b993c6781c"
    )
    check(!req.headers.containsKey("x-router")) // playlist_tracks_add.js 未声明 x-router
    check(req.headers.size == 10)
    checkCommonHeaders(req, expectContentType = true)
}

private fun addSongPlainRequestMatchesJsVector() {
    val track = NativeLibrary.Track(
        hash = "HASH0001",
        title = "T|X,Y",
        artist = "A,B|C",
        albumId = null,
        albumAudioId = null,
    )
    val req = addSongRequest("654321", buildAddTrackData(track))
    check(
        req.body ==
            """{"userid":"10001","token":"test-token-abc","listid":"654321","list_ver":0,"type":0,"slow_upload":1,"scene":"false;null","data":[{"number":1,"name":"A B C - T X Y","hash":"HASH0001","size":0,"sort":0,"timelen":0,"bitrate":0,"album_id":0,"mixsongid":0}]}"""
    )
    check(
        req.url ==
            "https://gateway.kugou.com/cloudlist.service/v6/add_song?dfid=test-dfid&mid=test-mid-xyz&uuid=-&appid=3116&clientver=11440&clienttime=1700000000&token=test-token-abc&userid=10001&last_time=1700000000&last_area=gztx&signature=47fb83889adf6c821376f22c156e9644"
    )
    checkCommonHeaders(req, expectContentType = true)
}

private fun deleteSongsRequestMatchesJsVector() {
    val body = buildDeleteSongsBody(TEST_USERID, TEST_TOKEN, TEST_LISTID, "987654321")
    check(
        body ==
            """{"listid":"123456","userid":"10001","data":[{"fileid":987654321}],"type":0,"token":"test-token-abc","list_ver":0}"""
    )
    val req = buildAndroidRequest(
        path = "/v4/delete_songs",
        method = "POST",
        customParams = emptyMap(),
        body = body,
        xRouter = "cloudlist.service.kugou.com",
        auth = TEST_AUTH,
        clienttime = TEST_CLIENTTIME,
        dfid = TEST_DFID,
        mid = TEST_MID,
    )
    check(req.method == "POST")
    check(req.path == "/v4/delete_songs")
    check(req.body == body)
    check(
        req.url ==
            "https://gateway.kugou.com/v4/delete_songs?dfid=test-dfid&mid=test-mid-xyz&uuid=-&appid=3116&clientver=11440&clienttime=1700000000&token=test-token-abc&userid=10001&signature=a7816b1fdb1782cde1492a33d215a2d0"
    )
    check(req.headers["x-router"] == "cloudlist.service.kugou.com")
    check(req.headers.size == 11)
    checkCommonHeaders(req, expectContentType = true)
}

private fun trackAllRequestP1MatchesJsVector() {
    val req = trackAllRequest(1)
    check(req.method == "GET")
    check(req.path == "/pubsongs/v2/get_other_list_file_nofilt")
    check(req.body == null)
    check(
        req.url ==
            "https://gateway.kugou.com/pubsongs/v2/get_other_list_file_nofilt?dfid=test-dfid&mid=test-mid-xyz&uuid=-&appid=3116&clientver=11440&clienttime=1700000000&token=test-token-abc&userid=10001&area_code=1&begin_idx=0&plat=1&type=1&mode=1&personal_switch=1&extend_fields=abtags,hot_cmt,popularization&pagesize=300&global_collection_id=GID_ABC&signature=909ccf12c2f920b43e94ba91c5fb0a91"
    )
    check(!req.headers.containsKey("x-router")) // playlist_track_all.js 的 x-router 被注释掉
    check(req.headers.size == 9)
    checkCommonHeaders(req, expectContentType = false)
}

private fun trackAllRequestP2MatchesJsVector() {
    val req = trackAllRequest(2)
    check(
        req.url ==
            "https://gateway.kugou.com/pubsongs/v2/get_other_list_file_nofilt?dfid=test-dfid&mid=test-mid-xyz&uuid=-&appid=3116&clientver=11440&clienttime=1700000000&token=test-token-abc&userid=10001&area_code=1&begin_idx=300&plat=1&type=1&mode=1&personal_switch=1&extend_fields=abtags,hot_cmt,popularization&pagesize=300&global_collection_id=GID_ABC&signature=57fe76f3b6e525ae9458b3da9458b5f0"
    )
    check(req.body == null)
    checkCommonHeaders(req, expectContentType = false)
}

// ---------------------------------------------------------------- 响应辅助逻辑

private fun likedPaginationMatchesJs() {
    // JS: songs.length < pagesize || (total > 0 && page * pagesize >= total)
    check(shouldStopTrackRefPage(0, 0.0, 1, 300))
    check(shouldStopTrackRefPage(299, 0.0, 1, 300))
    check(!shouldStopTrackRefPage(300, 0.0, 1, 300))
    check(!shouldStopTrackRefPage(300, 0.0, 3, 300))
    check(shouldStopTrackRefPage(300, 300.0, 1, 300))
    check(!shouldStopTrackRefPage(300, 900.0, 2, 300))
    check(shouldStopTrackRefPage(300, 900.0, 3, 300))
    check(!shouldStopTrackRefPage(300, 1000.0, 3, 300))
    check(shouldStopTrackRefPage(300, 1000.0, 4, 300))
    check(!shouldStopTrackRefPage(300, -5.0, 4, 300))
}

private fun mergeLikedSnapshotAppliesPending() {
    val server = linkedMapOf("a" to "11", "b" to "22")
    val pendingLikes = mutableSetOf("c")
    val pendingUnlikes = mutableSetOf("a")
    val merged = mergeLikedSnapshot(server, pendingLikes, pendingUnlikes)
    // a：服务端仍有但本地刚取消 → 从结果移除、pending 保留；
    // b：保持服务端 fileid；c：刚加入未确认 → ""、pending 保留。
    check(merged.keys.toList() == listOf("b", "c"))
    check(merged["b"] == "22")
    check(merged["c"] == "")
    check(!merged.containsKey("a"))
    check(pendingLikes == setOf("c"))
    check(pendingUnlikes == setOf("a"))
    check(server.keys.toList() == listOf("a", "b")) // 不修改传入的 server map
}

private fun mergeLikedSnapshotConfirmsPending() {
    val server = linkedMapOf("x" to "1", "y" to "2")
    val pendingLikes = mutableSetOf("x", "unseen")
    val pendingUnlikes = mutableSetOf("y", "gone")
    val merged = mergeLikedSnapshot(server, pendingLikes, pendingUnlikes)
    // x：服务端已确认 → 清 pendingLikes；unseen：仍无 → ""、pending 保留；
    // y：服务端仍有残留 → 从结果移除、pending 保留；gone：服务端已无 → 清 pendingUnlikes。
    check(merged == mapOf("x" to "1", "unseen" to ""))
    check(merged.keys.toList() == listOf("x", "unseen"))
    check(pendingLikes == setOf("unseen"))
    check(pendingUnlikes == setOf("y"))
}

private fun mergeLikedSnapshotFollowsJsOrderWhenHashInBothSets() {
    // 同一 hash 同时在两个集合里（正常流程不会出现，这里锁定与 store.ts 相同的处理顺序）。
    val server = linkedMapOf("h" to "7")
    val pendingLikes = mutableSetOf("h")
    val pendingUnlikes = mutableSetOf("h")
    val merged = mergeLikedSnapshot(server, pendingLikes, pendingUnlikes)
    // pendingLikes 先：服务端有 h → 清 pendingLikes；pendingUnlikes 后：从结果删 h、pendingUnlikes 保留。
    check(merged.isEmpty())
    check(pendingLikes.isEmpty())
    check(pendingUnlikes == setOf("h"))
}

private fun mergeLikedSnapshotAllConfirmed() {
    val server = linkedMapOf("a" to "1")
    val pendingLikes = mutableSetOf("a")
    val pendingUnlikes = mutableSetOf("z")
    val merged = mergeLikedSnapshot(server, pendingLikes, pendingUnlikes)
    check(merged == mapOf("a" to "1"))
    check(pendingLikes.isEmpty())
    check(pendingUnlikes.isEmpty())
}

private fun pickHelpersMatchJs() {
    // pickText：仅接受非空（trim 后）字符串
    check(pickText(null, "", "  ", "  a ", "b") == "a")
    check(pickText(123, "x") == "x")
    check(pickText() == "")

    // pickStringLike：非空字符串或非 0 有限数字（JS String(number)）
    check(pickStringLike("  ", " x ") == "x")
    check(pickStringLike(0, 12345) == "12345")
    check(pickStringLike(0.0, 1.5) == "1.5")
    check(pickStringLike(0, 0.0) == "")
    check(pickStringLike(-2) == "-2")
    check(pickStringLike(Double.NaN, Double.POSITIVE_INFINITY, 5.0) == "5")
    check(pickStringLike(10001L) == "10001")
    check(pickStringLike(1234567890123L) == "1234567890123")
    check(pickStringLike(5) == "5")

    // pickNumber：有限数字或可解析为有限数字的字符串
    check(pickNumber(" 12 ") == 12.0)
    check(pickNumber("abc", "3.5") == 3.5)
    check(pickNumber(null) == 0.0)
    check(pickNumber(Double.NaN, "7") == 7.0)
    check(pickNumber(1) == 1.0)
    check(pickNumber(" ") == 0.0)

    // isJsTruthy：authors 的跳过口径（空数组/空对象为真；NaN/0/""/null 为假）
    check(!isJsTruthy(null))
    check(!isJsTruthy(""))
    check(isJsTruthy("0"))
    check(isJsTruthy("x"))
    check(!isJsTruthy(0))
    check(!isJsTruthy(0.0))
    check(!isJsTruthy(Double.NaN))
    check(isJsTruthy(-1))
    check(isJsTruthy(1))
    check(!isJsTruthy(false))
    check(isJsTruthy(true))
    check(isJsTruthy(emptyList<Any>()))
    check(isJsTruthy(emptyMap<String, String>()))
}

// ---------------------------------------------------------------- URL 编码 / 偏好校验

private fun encodeQueryValueMatchesAxios() {
    // 与 axios 1.20 buildURL 的 encode 同口径（空格 `+`，`,` `:` `$` 还原）。
    check(encodeQueryValue("a b") == "a+b")
    check(encodeQueryValue("x,y") == "x,y")
    check(encodeQueryValue("a:b") == "a:b")
    check(encodeQueryValue("\$1") == "\$1")
    check(encodeQueryValue("a&b=c") == "a%26b%3Dc")
    check(encodeQueryValue("a+b") == "a%2Bb")
    check(encodeQueryValue("中文") == "%E4%B8%AD%E6%96%87")
    check(encodeQueryValue("a/b") == "a%2Fb")
    check(encodeQueryValue("100%") == "100%25")
}

private fun prefsNormalizeQuality() {
    val valid = listOf("128", "320", "flac", "high", "viper_atmos", "viper_clear", "viper_tape")
    for (quality in valid) {
        check(NativePlayerPrefs.normalizeQuality(quality) == quality)
    }
    check(NativePlayerPrefs.normalizeQuality(null) == "320")
    check(NativePlayerPrefs.normalizeQuality("") == "320")
    check(NativePlayerPrefs.normalizeQuality("flac ") == "320") // 不去空格，非法回退默认
    check(NativePlayerPrefs.normalizeQuality("FLAC") == "320")
    check(NativePlayerPrefs.normalizeQuality("super") == "320")
    check(NativePlayerPrefs.normalizeQuality("multitrack") == "320")
}

private fun prefsNormalizeRate() {
    val valid = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
    for (rate in valid) {
        check(NativePlayerPrefs.normalizeRate(rate) == rate)
    }
    // JS 侧 Double → Float 后的合法档位仍命中（0.75/1.25 等二进制精确）。
    check(NativePlayerPrefs.normalizeRate(0.75.toFloat()) == 0.75f)
    check(NativePlayerPrefs.normalizeRate(1.25.toFloat()) == 1.25f)
    check(NativePlayerPrefs.normalizeRate(0f) == 1f)
    check(NativePlayerPrefs.normalizeRate(-1.5f) == 1f)
    check(NativePlayerPrefs.normalizeRate(0.3f) == 1f)
    check(NativePlayerPrefs.normalizeRate(1.1f) == 1f)
    check(NativePlayerPrefs.normalizeRate(3f) == 1f)
    check(NativePlayerPrefs.normalizeRate(Float.NaN) == 1f)
    check(NativePlayerPrefs.normalizeRate(Float.POSITIVE_INFINITY) == 1f)
    check(NativePlayerPrefs.normalizeRate(0.75f + 0.00005f) == 0.75f) // 容差内归一到合法档位
}

fun main() {
    val tests = listOf(
        ::authLoggedInMatchesJs,
        ::addTrackDataMatchesJs,
        ::addSongResourcesParseDataString,
        ::addSongResourceNumberCoercion,
        ::deleteSongsFileidCoercion,
        ::jsonStringMatchesJsonStringify,
        ::md5KnownVectors,
        ::signAndroidRequestMatchesHelper,
        ::userPlaylistRequestMatchesJsVector,
        ::addSongLikeRequestMatchesJsVector,
        ::addSongPlainRequestMatchesJsVector,
        ::deleteSongsRequestMatchesJsVector,
        ::trackAllRequestP1MatchesJsVector,
        ::trackAllRequestP2MatchesJsVector,
        ::likedPaginationMatchesJs,
        ::mergeLikedSnapshotAppliesPending,
        ::mergeLikedSnapshotConfirmsPending,
        ::mergeLikedSnapshotFollowsJsOrderWhenHashInBothSets,
        ::mergeLikedSnapshotAllConfirmed,
        ::pickHelpersMatchJs,
        ::encodeQueryValueMatchesAxios,
        ::prefsNormalizeQuality,
        ::prefsNormalizeRate,
    )
    for (test in tests) {
        test()
        println("PASS ${test.name}")
    }
    println("${tests.size}/${tests.size} passed")
}
