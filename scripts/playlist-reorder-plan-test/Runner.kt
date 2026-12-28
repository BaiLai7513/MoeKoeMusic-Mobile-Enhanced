package com.moekoe.music.player

private fun validPermutationPlansMoves() {
    val result = PlaylistReorderPlan.create(
        existingIds = listOf("a", "b", "c", "d"),
        desiredIds = listOf("c", "a", "d", "b"),
        expectedCurrentId = "b",
        actualCurrentId = "b",
        expectedEpoch = 7,
        actualEpoch = 7,
    )
    check(result == PlaylistReorderPlan.Result.Valid(listOf(
        PlaylistReorderPlan.Move(2, 0),
        PlaylistReorderPlan.Move(3, 2),
    )))
}

private fun currentIdentityAndEpochAreRequired() {
    check(PlaylistReorderPlan.create(listOf("a", "b"), listOf("b", "a"), "a", "b", 1, 1) == PlaylistReorderPlan.Result.Invalid)
    check(PlaylistReorderPlan.create(listOf("a", "b"), listOf("b", "a"), "a", "a", 1, 2) == PlaylistReorderPlan.Result.Invalid)
    check(PlaylistReorderPlan.create(listOf("a", "b"), listOf("b", "a"), "a", "a", -1, -1) == PlaylistReorderPlan.Result.Invalid)
}

private fun malformedPermutationRejected() {
    val existing = listOf("a", "b", "c")
    check(PlaylistReorderPlan.create(existing, listOf("a", "a", "c"), "a", "a", 1, 1) == PlaylistReorderPlan.Result.Invalid)
    check(PlaylistReorderPlan.create(existing, listOf("a", "b"), "a", "a", 1, 1) == PlaylistReorderPlan.Result.Invalid)
    check(PlaylistReorderPlan.create(existing, listOf("a", "b", "x"), "a", "a", 1, 1) == PlaylistReorderPlan.Result.Invalid)
    check(PlaylistReorderPlan.create(emptyList(), emptyList(), "", null, 1, 1) == PlaylistReorderPlan.Result.Invalid)
}

fun main() {
    validPermutationPlansMoves()
    currentIdentityAndEpochAreRequired()
    malformedPermutationRejected()
    println("3/3 playlist reorder plan tests passed")
}
