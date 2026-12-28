package com.moekoe.music.player

/** Pure validation and move planning for the Media3 playlist reorder command. */
internal object PlaylistReorderPlan {
    data class Move(val from: Int, val to: Int)

    sealed interface Result {
        data class Valid(val moves: List<Move>) : Result
        data object Invalid : Result
    }

    /** Validates an exact queue permutation before touching the live Media3 timeline. */
    fun create(
        existingIds: List<String>,
        desiredIds: List<String>,
        expectedCurrentId: String,
        actualCurrentId: String?,
        expectedEpoch: Int,
        actualEpoch: Int,
    ): Result {
        if (expectedEpoch < 0 || expectedEpoch != actualEpoch || existingIds.isEmpty()) return Result.Invalid
        if (existingIds.size != desiredIds.size) return Result.Invalid
        if (existingIds.any(String::isEmpty) || desiredIds.any(String::isEmpty)) return Result.Invalid
        if (existingIds.toSet().size != existingIds.size || desiredIds.toSet().size != desiredIds.size) return Result.Invalid
        if (existingIds.toSet() != desiredIds.toSet()) return Result.Invalid
        if (actualCurrentId == null || actualCurrentId != expectedCurrentId || actualCurrentId !in existingIds) return Result.Invalid

        val working = existingIds.toMutableList()
        val moves = mutableListOf<Move>()
        desiredIds.forEachIndexed { target, id ->
            val from = working.indexOf(id)
            if (from < 0) return Result.Invalid
            if (from != target) {
                moves += Move(from, target)
                working.add(target, working.removeAt(from))
            }
        }
        if (working != desiredIds) return Result.Invalid
        return Result.Valid(moves)
    }
}
