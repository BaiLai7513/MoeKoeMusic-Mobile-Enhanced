package com.moekoe.music.player

/**
 * NativeLyrics 纯逻辑回归（不依赖 Android Context / 网络 / 磁盘）：
 * - parseLrc：与 JS `src/features/player/lyrics.ts` 的 `parseLrc` 逐行对齐
 *   （一行多时间戳、fraction 换算、稳定排序、只去相邻精确重复）；
 * - activeIndex：与 JS `findActiveLyricIndex` 同款二分（空/边界/重复时间戳/大规模对照线性扫描）；
 * - resolveLoad：`load` 的「网络优先、磁盘兜底、空结果不落盘」决策。
 *
 * 编译/运行方式见同目录 README.md。本文件只引用纯 Kotlin 与 NativeLyrics 的纯逻辑成员，
 * 不引用任何 Android API（org.json 仅存在于 NativeLyrics 的缓存 IO 私有方法里，测试不会触达）。
 */

private fun line(timeMs: Long, text: String): NativeLyrics.Line = NativeLyrics.Line(timeMs, text)

/** 用 LF 拼接多行 LRC；需要 CRLF / BOM 的用例直接写转义字符串。 */
private fun lrc(vararg lines: String): String = lines.joinToString("\n")

// ---------------------------------------------------------------- parseLrc

private fun parseBasicLrc() {
    val content = lrc(
        "[ti:Test Song]",
        "[ar:Someone]",
        "[00:00.00]First line",
        "[00:12.34]Second line",
        "[01:02.50]Third line",
    )
    check(NativeLyrics.parseLrc(content) == listOf(
        line(0, "First line"),
        line(12_340, "Second line"),   // 12 * 1000 + 34 * 10
        line(62_500, "Third line"),    // 1 * 60000 + 2 * 1000 + 50 * 10
    ))
}

private fun parseFractionWidths() {
    val content = lrc(
        "[00:00.1]one-digit",
        "[00:00.12]two-digit",
        "[00:00.123]three-digit",
        "[00:00.5]one-digit-half",
        "[00:00.05]two-digit-half",
        "[00:00.005]three-digit-half",
        "[00:01]whole-second",
        "[00:02:25]colon-fraction",
        "[1:2.3]short-fields",
    )
    check(NativeLyrics.parseLrc(content) == listOf(
        line(5, "three-digit-half"),      // 005 * 1：3 位小数直接当毫秒
        line(10, "one-digit"),            // 1 * 10
        line(50, "one-digit-half"),       // 5 * 10：JS 对 1 位小数也 ×10（不是 500ms）
        line(50, "two-digit-half"),       // 05 * 10
        line(120, "two-digit"),           // 12 * 10
        line(123, "three-digit"),         // 123 * 1
        line(1_000, "whole-second"),      // 无小数：缺省 '0' → 0 * 10
        line(2_250, "colon-fraction"),    // 2 * 1000 + 25 * 10（[.:] 都接受）
        line(62_030, "short-fields"),     // 1 * 60000 + 2 * 1000 + 3 * 10
    ))
}

private fun parseMultipleTimestampsPerLine() {
    val content = lrc(
        "[00:01.00][00:02.50][01:00.00]Chorus",
        "[00:03.00]Verse",
    )
    check(NativeLyrics.parseLrc(content) == listOf(
        line(1_000, "Chorus"),
        line(2_500, "Chorus"),
        line(3_000, "Verse"),
        line(60_000, "Chorus"),
    ))
}

private fun parseTrimsWhitespaceAndBom() {
    // BOM 在行首时间戳之前、文本两侧有空格/Tab/NBSP；JS trim 会把 BOM 与 NBSP 都去掉。
    val content = "\uFEFF[00:00.00]  hello world  \r\n[00:01.00]\t\u00A0second\u00A0\t\r\n"
    check(NativeLyrics.parseLrc(content) == listOf(
        line(0, "hello world"),
        line(1_000, "second"),
    ))
}

private fun parseSkipsEmptyAndMetadataLines() {
    check(NativeLyrics.parseLrc("") == emptyList())
    check(NativeLyrics.parseLrc("   \n\t\n") == emptyList())
    // 元数据 / 无时间戳行没有可匹配的时间戳，整行跳过。
    check(NativeLyrics.parseLrc("[ti:Title]\n[ar:Artist]\n[offset:0]") == emptyList())
    check(NativeLyrics.parseLrc("no timestamp here\nplain text") == emptyList())
    // 纯时间戳行、只有时间戳+空白、一行只有时间戳没有文本 → 文本为空，全部跳过。
    check(NativeLyrics.parseLrc("[00:00.00]") == emptyList())
    check(NativeLyrics.parseLrc("[00:00.00]\n[00:01.00]   \n[00:02.00] [00:03.00]") == emptyList())
}

private fun parseKeepsBracketTextAndInnerSpaces() {
    val content = lrc(
        "[00:01.00]  hello   world  ",
        "[00:02.00][Chorus] la la",
        "[00:03.00]a [b] c",
    )
    check(NativeLyrics.parseLrc(content) == listOf(
        line(1_000, "hello   world"),      // 只裁两端，内部空格原样保留
        line(2_000, "[Chorus] la la"),     // 非时间戳方括号是普通文本
        line(3_000, "a [b] c"),
    ))
}

private fun parseTextKeepsInnerTimestampsRemoved() {
    // JS 先对整行 replace 掉所有时间戳得到 text，再对每个时间戳各推一行：两行文本都是 "hello world"。
    val content = "[00:01.00]hello [00:02.00]world"
    check(NativeLyrics.parseLrc(content) == listOf(
        line(1_000, "hello world"),
        line(2_000, "hello world"),
    ))
}

private fun parseSortsStablyAndDedupsAdjacent() {
    val content = lrc(
        "[00:03.00]C",
        "[00:01.00]A",
        "[00:02.00]B",
        "[00:01.00]A",
        "[00:02.00]B",
    )
    check(NativeLyrics.parseLrc(content) == listOf(
        line(1_000, "A"),
        line(2_000, "B"),
        line(3_000, "C"),
    ))
}

private fun parseDedupsOnlyAdjacentExactDuplicates() {
    // 同一时间下 A、B、A：排序后相邻的 A、A 去重，但第三个 A 与 B 相邻，必须保留（同 JS 的 filter）。
    // 若误用 distinctBy 会只剩 A、B 两行。
    val content = lrc(
        "[00:01.00]same",
        "[00:01.00]same",
        "[00:01.00]other",
        "[00:01.00]same",
    )
    check(NativeLyrics.parseLrc(content) == listOf(
        line(1_000, "same"),
        line(1_000, "other"),
        line(1_000, "same"),
    ))
}

private fun parseStableSortForEqualTimestamps() {
    // 同 timeMs 不同文本不能被去重；稳定排序必须保持输入顺序（a1 在 a0 前、b 在 a2 前）。
    val content = lrc(
        "[00:02.00]b",
        "[00:01.00]a1",
        "[00:02.00]a2",
        "[00:01.00]a0",
    )
    check(NativeLyrics.parseLrc(content) == listOf(
        line(1_000, "a1"),
        line(1_000, "a0"),
        line(2_000, "b"),
        line(2_000, "a2"),
    ))
}

private fun parseDedupsRepeatedTimestampOnSameLine() {
    // 同一行写两次相同时间戳：推入两行相同的 (1000, "echo")，排序后相邻去重 → 只剩一行。
    check(NativeLyrics.parseLrc("[00:01.00][00:01.00]echo") == listOf(line(1_000, "echo")))
}

private fun parseKeepsLoneCarriageReturnLikeJs() {
    // JS 用 /\r?\n/ 拆行：孤立 \r 不是换行符，整段仍是一行；两个时间戳命中同一段文本 "c\rd"。
    val content = "[00:02.00]c\r[00:03.00]d"
    check(NativeLyrics.parseLrc(content) == listOf(
        line(2_000, "c\rd"),
        line(3_000, "c\rd"),
    ))
}

private fun parseTimeBoundaries() {
    val content = lrc(
        "[999:59.999]max",
        "[0:00]zero",
        "[00:99.99]seconds-overflow",
        "[123:45.678]big",
        "[000:00]zero-padded",
    )
    check(NativeLyrics.parseLrc(content) == listOf(
        line(0, "zero"),                    // [0:00]
        line(0, "zero-padded"),             // [000:00]；稳定排序保持输入顺序
        line(99_990, "seconds-overflow"),   // 99 * 1000 + 99 * 10；JS 不校验秒范围，原生同样照算
        line(7_425_678, "big"),             // 123 * 60000 + 45 * 1000 + 678
        line(59_999_999, "max"),            // 999 * 60000 + 59 * 1000 + 999
    ))
}

private fun parseRejectsMalformedTimestamps() {
    // 正则要求括号完整且字段位数受限：位数越界 / 括号不闭合都不会被部分识别，整行（无有效时间戳）跳过。
    check(NativeLyrics.parseLrc("[0000:00]minutes-4\n[00:000]seconds-3\n[00:00.1234]fraction-4") == emptyList())
    // 行内只有一个合法时间戳时，不合法片段只当普通文本保留。
    check(NativeLyrics.parseLrc("[00:01.00]keep [0000:00] raw") == listOf(line(1_000, "keep [0000:00] raw")))
}

// ---------------------------------------------------------------- activeIndex

private fun activeIndexBoundaries() {
    val lines = listOf(line(1_000, "a"), line(2_000, "b"), line(3_000, "c"))
    check(NativeLyrics.activeIndex(emptyList(), 0) == -1)
    check(NativeLyrics.activeIndex(emptyList(), 5_000) == -1)
    check(NativeLyrics.activeIndex(emptyList(), Long.MAX_VALUE) == -1)
    check(NativeLyrics.activeIndex(lines, -1) == -1)
    check(NativeLyrics.activeIndex(lines, 0) == -1)
    check(NativeLyrics.activeIndex(lines, 999) == -1)         // 早于首行
    check(NativeLyrics.activeIndex(lines, 1_000) == 0)        // 正好等于首行
    check(NativeLyrics.activeIndex(lines, 1_001) == 0)
    check(NativeLyrics.activeIndex(lines, 1_999) == 0)
    check(NativeLyrics.activeIndex(lines, 2_000) == 1)        // 正好等于中间行
    check(NativeLyrics.activeIndex(lines, 2_500) == 1)        // 两行之间
    check(NativeLyrics.activeIndex(lines, 2_999) == 1)
    check(NativeLyrics.activeIndex(lines, 3_000) == 2)        // 正好等于末行
    check(NativeLyrics.activeIndex(lines, 3_001) == 2)        // 晚于末行
    check(NativeLyrics.activeIndex(lines, 999_999) == 2)
    check(NativeLyrics.activeIndex(lines, Long.MIN_VALUE) == -1)
    check(NativeLyrics.activeIndex(lines, Long.MAX_VALUE) == 2)
}

private fun activeIndexSingleLineAndZeroStart() {
    val single = listOf(line(500, "only"))
    check(NativeLyrics.activeIndex(single, 499) == -1)
    check(NativeLyrics.activeIndex(single, 500) == 0)
    check(NativeLyrics.activeIndex(single, 501) == 0)

    val zero = listOf(line(0, "start"), line(1_500, "next"))
    check(NativeLyrics.activeIndex(zero, -1) == -1)
    check(NativeLyrics.activeIndex(zero, 0) == 0)
    check(NativeLyrics.activeIndex(zero, 1_499) == 0)
    check(NativeLyrics.activeIndex(zero, 1_500) == 1)
}

private fun activeIndexDuplicateTimestampsReturnLast() {
    // 与 JS 二分一致：相同 timeMs 有多行时返回最后一个。
    val lines = listOf(line(1_000, "a"), line(1_000, "b"), line(2_000, "c"))
    check(NativeLyrics.activeIndex(lines, 999) == -1)
    check(NativeLyrics.activeIndex(lines, 1_000) == 1)
    check(NativeLyrics.activeIndex(lines, 1_999) == 1)
    check(NativeLyrics.activeIndex(lines, 2_000) == 2)

    val allSame = listOf(line(500, "a"), line(500, "b"), line(500, "c"))
    check(NativeLyrics.activeIndex(allSame, 499) == -1)
    check(NativeLyrics.activeIndex(allSame, 500) == 2)
}

private fun activeIndexMatchesLinearScanOnParsedLrc() {
    // 40 行、乱序、每个秒桶出现两次（重复时间戳）→ 解析后排序，再与线性扫描逐毫秒对照。
    val raw = List(40) { index ->
        val bucket = (index * 37) % 20
        val seconds = bucket.toString().padStart(2, '0')
        "[00:${seconds}.00]line-$index"
    }.joinToString("\n")
    val lines = NativeLyrics.parseLrc(raw)
    check(lines.size == 40)
    check(lines.zipWithNext().all { (left, right) -> left.timeMs <= right.timeMs })

    // JS findActiveLyricIndex 的线性等价：满足 timeMs <= positionMs 的最大下标（重复取最后一个），否则 -1。
    fun reference(positionMs: Long): Int {
        var result = -1
        for (index in lines.indices) {
            if (lines[index].timeMs <= positionMs) result = index else break
        }
        return result
    }

    for (positionMs in -1_000L..41_000L) {
        check(NativeLyrics.activeIndex(lines, positionMs) == reference(positionMs)) {
            "positionMs=$positionMs 二分与线性扫描不一致"
        }
    }
    check(NativeLyrics.activeIndex(lines, Long.MAX_VALUE) == lines.size - 1)
    check(NativeLyrics.activeIndex(lines, Long.MIN_VALUE) == -1)
}

private fun parsedLinesDriveActiveIndex() {
    // parseLrc 与 activeIndex 串联：乱序输入 + 一行多时间戳 → 排序后的高亮边界。
    val content = lrc(
        "[00:10.00][00:30.00]Chorus",
        "[00:05.00]Intro",
        "[00:20.50]Verse",
    )
    val lines = NativeLyrics.parseLrc(content)
    check(lines == listOf(
        line(5_000, "Intro"),
        line(10_000, "Chorus"),
        line(20_500, "Verse"),
        line(30_000, "Chorus"),
    ))
    check(NativeLyrics.activeIndex(lines, 0) == -1)
    check(NativeLyrics.activeIndex(lines, 4_999) == -1)
    check(NativeLyrics.activeIndex(lines, 5_000) == 0)
    check(NativeLyrics.activeIndex(lines, 10_000) == 1)
    check(NativeLyrics.activeIndex(lines, 20_499) == 1)
    check(NativeLyrics.activeIndex(lines, 20_500) == 2)
    check(NativeLyrics.activeIndex(lines, 29_999) == 2)
    check(NativeLyrics.activeIndex(lines, 30_000) == 3)
    check(NativeLyrics.activeIndex(lines, 300_000) == 3)
}

// ---------------------------------------------------------------- resolveLoad（缓存/回退策略）

private fun resolveLoadPrefersFreshNetworkResult() {
    val disk = listOf(line(0, "old"), line(1_000, "old-2"))
    val decision = NativeLyrics.resolveLoad("[00:02.00]new", disk)
    check(decision.persist) // 网络成功 → 应覆盖落盘并刷新内存
    check(decision.lines == listOf(line(2_000, "new")))

    // 网络返回同一份内容也算成功：重新落盘覆盖（保持磁盘为最新口径）。
    val same = listOf(line(1_000, "same"))
    val again = NativeLyrics.resolveLoad("[00:01.00]same", same)
    check(again.persist && again.lines == same)
}

private fun resolveLoadFallsBackToDiskWhenNetworkFails() {
    val disk = listOf(line(500, "cached"), line(1_500, "cached-2"))
    val unusable = listOf(
        null,                                          // fetchLyrics 返回 null：无候选/网络失败/解码失败
        "",                                            // 空内容
        "   \n\t ",                                    // 纯空白
        "[ti:only metadata]\nno timestamps",           // 有内容但解析为空
        "[00:01.00]\n[00:02.00]   ",                   // 只有空时间戳行，解析为空
    )
    for (fetched in unusable) {
        val decision = NativeLyrics.resolveLoad(fetched, disk)
        check(!decision.persist) { "无效网络结果不应触发落盘（length=${fetched?.length}）" }
        check(decision.lines == disk) { "应回退磁盘缓存（length=${fetched?.length}）" }
    }
}

private fun resolveLoadReturnsEmptyWhenNothingUsable() {
    val unusable = listOf(null, "", "   ", "no timestamps", "[00:00.00]", "[ti:meta]")
    val noDisk: List<NativeLyrics.Line>? = null
    val emptyDisk: List<NativeLyrics.Line> = emptyList()
    for (fetched in unusable) {
        for (disk in listOf(noDisk, emptyDisk)) {
            val decision = NativeLyrics.resolveLoad(fetched, disk)
            check(!decision.persist)
            check(decision.lines.isEmpty())
        }
    }
}

private fun resolveLoadPersistsWhenNetworkSucceedsWithoutDisk() {
    // 网络 LRC 与 parseLrc 同口径：乱序输入先排序，再作为落盘/返回结果。
    val decision = NativeLyrics.resolveLoad("[00:02.00]fresh-2\n[00:01.00]fresh", null)
    check(decision.persist)
    check(decision.lines == listOf(line(1_000, "fresh"), line(2_000, "fresh-2")))
}

fun main() {
    val tests = listOf(
        ::parseBasicLrc,
        ::parseFractionWidths,
        ::parseMultipleTimestampsPerLine,
        ::parseTrimsWhitespaceAndBom,
        ::parseSkipsEmptyAndMetadataLines,
        ::parseKeepsBracketTextAndInnerSpaces,
        ::parseTextKeepsInnerTimestampsRemoved,
        ::parseSortsStablyAndDedupsAdjacent,
        ::parseDedupsOnlyAdjacentExactDuplicates,
        ::parseStableSortForEqualTimestamps,
        ::parseDedupsRepeatedTimestampOnSameLine,
        ::parseKeepsLoneCarriageReturnLikeJs,
        ::parseTimeBoundaries,
        ::parseRejectsMalformedTimestamps,
        ::activeIndexBoundaries,
        ::activeIndexSingleLineAndZeroStart,
        ::activeIndexDuplicateTimestampsReturnLast,
        ::activeIndexMatchesLinearScanOnParsedLrc,
        ::parsedLinesDriveActiveIndex,
        ::resolveLoadPrefersFreshNetworkResult,
        ::resolveLoadFallsBackToDiskWhenNetworkFails,
        ::resolveLoadReturnsEmptyWhenNothingUsable,
        ::resolveLoadPersistsWhenNetworkSucceedsWithoutDisk,
    )
    for (test in tests) {
        test()
        println("PASS ${test.name}")
    }
    println("${tests.size}/${tests.size} passed")
}
