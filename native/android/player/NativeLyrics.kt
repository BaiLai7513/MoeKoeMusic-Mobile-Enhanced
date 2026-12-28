package com.moekoe.music.player

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * 原生歌词仓库：LRC 解析、当前行查找，以及「内存 → 磁盘 → 原生拉取」的加载与回退。
 *
 * ## 与 JS 逐行对齐（`src/features/player/lyrics.ts`）
 * - [parseLrc] 对应 JS `parseLrc`：同一时间戳正则、同一 fraction 换算、稳定排序、只去相邻重复；
 * - [activeIndex] 对应 JS `findActiveLyricIndex`：同款二分，重复时间戳取最后一个。
 * 渲染（高亮/自动滚动/点行 seek）在原生页完成，但解析口径必须和旧 React 页一致，
 * 否则同一份歌词在原生页与回退页会高亮到不同的行。
 *
 * ## [load] 的缓存与失败回退语义
 * 1. `hash` 为空（含纯空白）→ 直接返回空列表：不查缓存、不发请求。
 * 2. 内存缓存（按 hash 的 LRU，最多 [MEMORY_CACHE_MAX] 首）命中 → 直接返回。
 *    内存里既存网络成功结果，也存磁盘回退结果（离线时反复切歌不用每次都等超时）。
 * 3. 未命中内存：先把磁盘缓存（`filesDir/lyrics/<hash>.json`）读出来作为**兜底快照**，
 *    再调 [NativeSongResolver.fetchLyrics] 拉取最新 LRC。与 JS 思路一致：网络优先、缓存兜底；
 *    网络成功时用新结果覆盖磁盘，避免旧缓存永远不更新。
 * 4. 网络失败 / 无候选 / 无内容 / 解析为空 → 回退磁盘快照；磁盘也没有 → 空列表。
 *    空结果**不落盘**（可能只是这次没匹配到，缓存住会让之后永远拿不到歌词；同 JS）。
 * 5. 磁盘 JSON 损坏、字段不合法、文件超大或读失败 → 当作缓存缺失，继续走网络；
 *    落盘失败（目录/IO）只记日志，不影响本次返回。
 * 6. 全程 catch，不向调用方抛异常；日志只记 hash 前缀、行数、来源，绝不打印歌词正文或凭据。
 *
 * 调用方在 IO 线程（`Dispatchers.IO`）调用 [load]；方法已 `@Synchronized`，同一时刻只跑一个加载，
 * 后来者会直接命中内存缓存。同一 hash 的歌词不随登录态/音质变化，缓存键只按 hash。
 */
object NativeLyrics {
    data class Line(val timeMs: Long, val text: String)

    private const val TAG = "MoeKoeLyrics"
    private const val CACHE_DIR_NAME = "lyrics"

    /** 内存 LRU 上限：只保留最近播放过的若干首歌词。 */
    private const val MEMORY_CACHE_MAX = 32

    /** hash 作为文件名只接受 ASCII 字母数字/`_`/`-`（正常酷狗 hash 为十六进制），避免路径穿越。 */
    private const val MAX_HASH_LENGTH = 128

    /** 单首歌词 JSON 体积上限：正常 LRC 远小于此值，超过按损坏缓存处理。 */
    private const val MAX_CACHE_BYTES = 2L * 1024L * 1024L

    /**
     * 与 JS `/\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?\]/g` 完全一致：
     * 分钟 1–3 位、秒 1–2 位、可选 `[.:]` + 1–3 位小数；一行可出现多处。
     */
    private val TIMESTAMP = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?\]""")

    /** 与 JS `content.split(/\r?\n/)` 一致：只在 `\n`（可带前导 `\r`）处分行，孤立 `\r` 不拆。 */
    private val LINE_BREAK = Regex("""\r?\n""")

    /** 按 hash 的 LRU 内存缓存（`accessOrder = true`）；只在 [load] 的同步区内访问。 */
    private val memoryCache = LinkedHashMap<String, List<Line>>(16, 0.75f, true)
    /** 只保护内存 LRU；网络/磁盘 IO 一律在锁外（旧实现把两段网络请求包进 @Synchronized，慢歌词会堵住下一首）。 */
    private val cacheLock = Any()

    /**
     * 纯函数：解析 LRC（与 JS `parseLrc` 逐行对齐）。
     *
     * 语义：
     * - 按 `\r?\n` 拆行；每行文本 = 去掉该行**所有**时间戳后 trim（含 BOM，与 JS trim 一致）；
     *   文本为空（空行、纯时间戳行、`[ti:...]` 这类无时间戳行）则整行跳过。
     * - 每个时间戳：`minutes * 60000 + seconds * 1000 + fraction`，其中
     *   `fraction = 数字 * (3 位 ? 1 : 10)`：1/2 位与无小数都 ×10
     *   （`.5` → 50ms、`.25` → 250ms、`.125` → 125ms、缺省 → 0ms）。这是 JS 的既有口径，原生不做「修正」。
     * - 一行多个时间戳 → 每个时间戳各生成一行、文本相同；结果按 `timeMs` **稳定**排序
     *   （相等时保持输入顺序，同 JS 稳定排序），再只去掉**相邻**的完全重复项（同 timeMs 且同 text）。
     * - 正则保证 minutes/seconds 一定是数字，JS 的 `Number.isFinite` 检查恒真；这里仍用
     *   `toLongOrNull()` 兜底，非法值跳过。
     */
    fun parseLrc(content: String): List<Line> {
        val parsed = ArrayList<Line>()
        for (rawLine in LINE_BREAK.split(content)) {
            val text = trimJs(TIMESTAMP.replace(rawLine, ""))
            if (text.isEmpty()) continue
            for (match in TIMESTAMP.findAll(rawLine)) {
                val minutes = match.groupValues[1].toLongOrNull() ?: continue
                val seconds = match.groupValues[2].toLongOrNull() ?: continue
                // JS: const fractionRaw = match[3] ?? '0'；未参与匹配的组在 groupValues 里是空串。
                val rawFraction = match.groupValues[3]
                val fractionRaw = if (rawFraction.isEmpty()) "0" else rawFraction
                val fraction = (fractionRaw.toLongOrNull() ?: continue) * (if (fractionRaw.length == 3) 1L else 10L)
                parsed.add(Line(minutes * 60_000L + seconds * 1_000L + fraction, text))
            }
        }
        // 稳定排序：与 JS Array.prototype.sort（ES2019+ 稳定）一致；相等 timeMs 保持输入顺序。
        val sorted = parsed.sortedBy { it.timeMs }
        // 只去掉相邻的 (timeMs, text) 完全重复项（同 JS 的 filter 语义；不能用 distinctBy，
        // 否则同一时间戳下 A、B、A 的第三个 A 会被误删）。
        val result = ArrayList<Line>(sorted.size)
        for (line in sorted) {
            val previous = result.lastOrNull()
            if (previous == null || previous.timeMs != line.timeMs || previous.text != line.text) {
                result.add(line)
            }
        }
        return result
    }

    /**
     * 纯函数：给定播放位置返回当前行下标（与 JS `findActiveLyricIndex` 逐行对齐）。
     *
     * 返回满足 `lines[i].timeMs <= positionMs` 的**最大**下标；无命中（空列表或早于首行）返回 -1。
     * 相同 timeMs 的多行取最后一个（与 JS 二分结果一致）。要求 [lines] 按 timeMs 升序（[parseLrc] 保证）。
     */
    fun activeIndex(lines: List<Line>, positionMs: Long): Int {
        if (lines.isEmpty()) return -1
        var low = 0
        var high = lines.size - 1
        var result = -1
        while (low <= high) {
            val middle = (low + high) ushr 1
            if (lines[middle].timeMs <= positionMs) {
                result = middle
                low = middle + 1
            } else {
                high = middle - 1
            }
        }
        return result
    }

    /**
     * 阻塞加载歌词（网络 + 缓存）；调用方在 IO 线程调用。
     *
     * 返回的列表已按 [parseLrc] 口径排序/去重；任何失败路径都返回兜底结果或空列表，不抛异常。
     * 并发：锁只保护内存 LRU，不再对整次加载加锁 —— 原先 @Synchronized 包住两段网络请求时，
     * 旧歌词的慢请求会把下一首的歌词加载堵住最多几十秒；现在同一 hash 的并发加载最多多拉
     * 一次网络，后续直接命中内存缓存。
     */
    fun load(context: Context, hash: String, albumAudioId: String? = null): List<Line> {
        if (hash.isBlank()) return emptyList()
        return try {
            loadLocked(context, hash, albumAudioId)
        } catch (error: Throwable) {
            Log.w(TAG, "歌词加载异常，按无歌词处理: ${hash.take(10)} (${error.javaClass.simpleName})")
            emptyList()
        }
    }

    /** [load] 的同步区主体；所有网络/磁盘 IO 都在这里，异常由 [load] 统一兜底。 */
    private fun loadLocked(context: Context, hash: String, albumAudioId: String?): List<Line> {
        synchronized(cacheLock) { memoryCache[hash] }?.let { return it }

        // 先读磁盘作为失败兜底快照；读到不代表直接返回（网络优先，成功会覆盖旧缓存）。
        val diskCached = readDiskCache(context, hash)

        val fetchedLrc = runCatching {
            NativeSongResolver.fetchLyrics(hash, albumAudioId, PlayerModule.resolverSession)
        }.onFailure { error ->
            Log.w(TAG, "歌词网络拉取异常: ${hash.take(10)} (${error.javaClass.simpleName})")
        }.getOrNull()

        val decision = resolveLoad(fetchedLrc, diskCached)
        if (decision.lines.isEmpty()) {
            // 网络无结果且无磁盘缓存：不写空结果、不进内存缓存，下次仍可重试拉取。
            return emptyList()
        }
        if (decision.persist) {
            // 网络成功：先落盘再进内存；落盘失败不影响本次返回。
            writeDiskCache(context, hash, decision.lines)
        }
        remember(hash, decision.lines)
        Log.i(
            TAG,
            "歌词加载完成: ${hash.take(10)} lines=${decision.lines.size} source=${if (decision.persist) "network" else "disk"}",
        )
        return decision.lines
    }

    /**
     * 纯函数：合并「本次网络拉取结果」与「磁盘缓存快照」，决定 [load] 的最终返回及是否落盘。
     *
     * 抽成 `internal` 是为了让无 Android 环境的 Runner 直接覆盖缓存/回退策略；[load] 与测试共用同一份逻辑。
     * - 网络有内容且解析非空 → 用新结果，`persist = true`（覆盖磁盘 + 进内存）；
     * - 否则（null / 空白 / 解析为空）→ 回退非空磁盘快照，`persist = false`（不覆盖磁盘）；
     * - 两边都没有 → 空列表，`persist = false`。
     */
    internal data class LoadDecision(val lines: List<Line>, val persist: Boolean)

    internal fun resolveLoad(fetchedLrc: String?, diskCached: List<Line>?): LoadDecision {
        if (!fetchedLrc.isNullOrBlank()) {
            val parsed = parseLrc(fetchedLrc)
            if (parsed.isNotEmpty()) return LoadDecision(parsed, persist = true)
        }
        if (!diskCached.isNullOrEmpty()) return LoadDecision(diskCached, persist = false)
        return LoadDecision(emptyList(), persist = false)
    }

    /** 写入内存 LRU；超出上限时淘汰最久未访问的一首（`accessOrder = true`，迭代器头部即最旧）。 */
    private fun remember(hash: String, lines: List<Line>) {
        synchronized(cacheLock) {
            memoryCache[hash] = lines
            while (memoryCache.size > MEMORY_CACHE_MAX) {
                val iterator = memoryCache.keys.iterator()
                if (!iterator.hasNext()) break
                iterator.next()
                iterator.remove()
            }
        }
    }

    /**
     * `filesDir/lyrics/<hash>.json`；hash 含白名单外字符（如 `/`、`..`）或超长时返回 null：
     * 只跳过磁盘缓存，内存缓存与网络拉取仍照常工作。
     */
    private fun cacheFile(context: Context, hash: String): File? {
        if (hash.isEmpty() || hash.length > MAX_HASH_LENGTH) return null
        for (ch in hash) {
            val safe = ch in '0'..'9' || ch in 'a'..'z' || ch in 'A'..'Z' || ch == '_' || ch == '-'
            if (!safe) return null
        }
        val base = context.filesDir ?: return null
        return File(File(base, CACHE_DIR_NAME), "$hash.json")
    }

    /** 读取磁盘缓存；缺失 / 损坏 / 超大 / IO 失败一律返回 null（按未命中处理，不抛异常）。 */
    private fun readDiskCache(context: Context, hash: String): List<Line>? {
        return try {
            val file = cacheFile(context, hash) ?: return null
            if (!file.isFile) return null
            val size = file.length()
            if (size <= 0L) return null
            if (size > MAX_CACHE_BYTES) {
                Log.w(TAG, "歌词磁盘缓存过大，按未命中处理: ${hash.take(10)}")
                return null
            }
            val lines = decodeCache(file.readText(Charsets.UTF_8))
            if (lines == null) Log.w(TAG, "歌词磁盘缓存损坏，按未命中处理: ${hash.take(10)}")
            lines
        } catch (error: Throwable) {
            Log.w(TAG, "读取歌词磁盘缓存失败: ${hash.take(10)} (${error.javaClass.simpleName})")
            null
        }
    }

    /**
     * 落盘：先写 `<hash>.json.tmp` 并 `sync`，再 rename 覆盖目标（崩溃时不会留下半截 JSON）。
     * 目录按需 `mkdirs`；Android/Linux 上 rename 可原子覆盖已有目标，个别文件系统不支持时
     * 删旧文件后重试一次。任何失败只记日志，不抛异常；`finally` 清理残留临时文件。
     */
    private fun writeDiskCache(context: Context, hash: String, lines: List<Line>) {
        var temp: File? = null
        try {
            val target = cacheFile(context, hash) ?: return
            val directory = target.parentFile ?: return
            if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) {
                Log.w(TAG, "创建歌词缓存目录失败")
                return
            }
            if (!directory.isDirectory) {
                Log.w(TAG, "歌词缓存目录不可用")
                return
            }
            val payload = encodeCache(lines).toByteArray(Charsets.UTF_8)
            val tempFile = File(directory, target.name + ".tmp")
            temp = tempFile
            FileOutputStream(tempFile).use { stream ->
                stream.write(payload)
                stream.flush()
                stream.fd.sync()
            }
            if (tempFile.renameTo(target)) return
            // 目标已存在且当前文件系统不支持 rename 覆盖：删旧文件后重试一次。
            if (target.exists() && !target.delete()) {
                Log.w(TAG, "覆盖歌词缓存失败: ${hash.take(10)}")
                return
            }
            if (!tempFile.renameTo(target)) {
                Log.w(TAG, "替换歌词缓存失败: ${hash.take(10)}")
                return
            }
        } catch (error: Throwable) {
            Log.w(TAG, "写入歌词缓存失败: ${hash.take(10)} (${error.javaClass.simpleName})")
        } finally {
            val leftover = temp
            if (leftover != null && leftover.exists()) {
                runCatching { leftover.delete() }
            }
        }
    }

    /** 缓存格式：顶层 JSON 数组 `[{"timeMs":0,"text":"..."}]`（仅缓存非空解析结果）。 */
    private fun encodeCache(lines: List<Line>): String {
        val array = JSONArray()
        for (line in lines) {
            array.put(JSONObject().put("timeMs", line.timeMs).put("text", line.text))
        }
        return array.toString()
    }

    /**
     * 解码磁盘缓存；任何结构/类型不合法都返回 null（按缓存缺失处理，让 [load] 走网络并覆盖修复）。
     * 合法结果重新按 timeMs 稳定排序，保证磁盘文件被外部改乱时 [activeIndex] 的二分前提仍成立。
     */
    private fun decodeCache(raw: String): List<Line>? {
        return try {
            val array = JSONArray(raw)
            if (array.length() == 0) return null
            val parsed = ArrayList<Line>(array.length())
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: return null
                val timeValue = item.opt("timeMs") as? Number ?: return null
                // 只接受整数型 JSON 数字（我们自己写入 Long；org.json 解析成 Int 或 Long）。
                if (timeValue !is Int && timeValue !is Long) return null
                val timeMs = timeValue.toLong()
                if (timeMs < 0L) return null
                val textValue = item.opt("text") as? String ?: return null
                if (textValue.isEmpty()) return null
                parsed.add(Line(timeMs, textValue))
            }
            parsed.sortedBy { it.timeMs }
        } catch (error: Throwable) {
            null
        }
    }

    /**
     * 与 JS `String.prototype.trim()` 对齐的 trim：JS 把 BOM（U+FEFF）也算空白，而 Kotlin `String.trim()`
     * 不会；带 BOM 的 LRC 若直接 `trim()`，首行文本会残留 `\uFEFF`，与旧 React 页不一致。
     * 这里按 ECMAScript 的 WhiteSpace + LineTerminator 集合逐字符裁剪（不依赖 locale）。
     */
    private fun trimJs(value: String): String {
        var start = 0
        var end = value.length
        while (start < end && isJsWhitespace(value[start])) start++
        while (end > start && isJsWhitespace(value[end - 1])) end--
        return if (start == 0 && end == value.length) value else value.substring(start, end)
    }

    /** ECMAScript `String.prototype.trim()` 会裁剪的空白字符集合。 */
    private fun isJsWhitespace(ch: Char): Boolean =
        ch == '\t' || ch == '\n' || ch == '\u000B' || ch == '\u000C' || ch == '\r' || ch == ' ' ||
            ch == '\u00A0' || ch == '\u1680' || ch in '\u2000'..'\u200A' ||
            ch == '\u2028' || ch == '\u2029' || ch == '\u202F' || ch == '\u205F' ||
            ch == '\u3000' || ch == '\uFEFF'
}
