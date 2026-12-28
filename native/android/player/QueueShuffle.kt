package com.moekoe.music.player

/**
 * 路线 A Phase 2：固定随机队列的**原生**规划（与旧 JS `shuffleQueueHashes` 逐位一致）。
 *
 * 为什么要搬到原生：随机模式切换原本由 JS 算顺序 → 调 `reorderItems` → 再自己重排元数据，
 * 中途 JS 线程慢/事件晚到都会让「JS 顺序」与「原生顺序」对不上。现在由原生算好、验证并原子
 * 重排，JS 只照返回的 hash 顺序重排元数据。
 *
 * 算法必须与 JS 旧实现**完全一致**（同 seed 同结果）：
 * - 当前曲锚定在原下标；其余曲目用 mulberry32 风格的 32 位 PRNG 做 Fisher–Yates；
 * - 输出是一轮完整排列（无重复、无遗漏）。
 * 这样老版本/旧测试的确定性预期仍然成立，回退也安全。
 */
internal object QueueShuffle {
    /** seed 必须是非负 32 位可表示整数（与旧 JS `Number.isSafeInteger(seed) && seed >= 0` 对齐）。 */
    fun isValidSeed(seed: Long): Boolean = seed in 0..0xFFFFFFFFL

    /**
     * @param baseHashes 歌单原始顺序（必须唯一、非空）
     * @param currentHash 当前曲（必须属于 baseHashes；随机后仍在其原下标）
     * @param seed 固定随机种子
     * @return 新的完整顺序
     * @throws IllegalArgumentException 输入不合法（调用方应拒绝切换，而不是默默换歌）
     */
    fun shuffleHashes(baseHashes: List<String>, currentHash: String, seed: Long): List<String> {
        require(isValidSeed(seed)) { "seed must be a non-negative 32-bit integer" }
        require(baseHashes.isNotEmpty() && baseHashes.all { it.isNotEmpty() }) { "base order must contain non-empty ids" }
        require(baseHashes.toSet().size == baseHashes.size) { "base order must contain unique ids" }
        val currentIndex = baseHashes.indexOf(currentHash)
        require(currentIndex >= 0) { "current id is outside base order" }

        var state = seed.toInt() // seed >>> 0（seed 已限定在 [0, 2^32)）
        fun random(): Double {
            // JavaScript: state = (state + 0x6D2B79F5) | 0;
            state += 0x6D2B79F5
            var t = state
            // t = Math.imul(t ^ (t >>> 15), t | 1);
            t = (t xor (t ushr 15)) * (t or 1)
            // t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
            t = t xor (t + (t xor (t ushr 7)) * (t or 61))
            // return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
            return ((t xor (t ushr 14)).toLong() and 0xFFFFFFFFL).toDouble() / 4294967296.0
        }

        val ids = baseHashes.toMutableList()
        val indexes = ids.indices.filter { it != currentIndex }
        val tail = indexes.map { ids[it] }.toMutableList()
        for (i in tail.size - 1 downTo 1) {
            // Math.floor(random() * (i + 1))；random() ∈ [0,1)，结果非负 → toInt 即 floor。
            val j = (random() * (i + 1)).toInt()
            val tmp = tail[i]
            tail[i] = tail[j]
            tail[j] = tmp
        }
        indexes.forEachIndexed { i, index -> ids[index] = tail[i] }
        return ids
    }

    /**
     * 恢复原始顺序（关闭随机）：要求 base 与当前队列是同一组唯一 id，且当前曲在 base 中。
     * 不满足返回 null（调用方应拒绝切换，保持原状态）。
     */
    fun restoreBase(baseHashes: List<String>, currentHash: String): List<String>? {
        if (baseHashes.isEmpty() || baseHashes.any { it.isEmpty() } || baseHashes.toSet().size != baseHashes.size) return null
        if (currentHash !in baseHashes) return null
        return baseHashes.toList()
    }
}
