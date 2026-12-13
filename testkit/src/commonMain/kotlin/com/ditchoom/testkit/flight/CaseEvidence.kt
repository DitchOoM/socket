package com.ditchoom.testkit.flight

import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.Replay
import com.ditchoom.sansio.testkit.conformance.Split

/**
 * Files the conformance case the running recorded test plays in its flight bundle: if the test fails, `<method>.state.txt`
 * beside the recordings carries the case id, the seed that drove the link and the paste-ready replay line. Call it first in
 * a [recordedTest] / [recordedBlocking] body; nothing is read while the test passes.
 */
fun noteCase(
    id: CaseId,
    seed: Long,
) {
    StateNotes.add("conformance case") { "${id.source}\nseed = $seed\n${Replay(id, Split.Whole, seed, flightLane())}" }
}
