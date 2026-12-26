package com.ditchoom.http.h3

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/**
 * Test double for [QpackDecoderStream] that records what would have reached the wire.
 *
 * It overrides only [write] — the accounting (which instruction advances the acknowledged count, and
 * by how much) comes from the real base class. That is the point of the base being abstract over the
 * write rather than taking an emit lambda: a double that reimplemented the delta rule would agree
 * with itself no matter what the production path did.
 *
 * [onWrite] is `suspend` so a test can inject scheduling — `yield()` inside it reproduces the
 * interleaving a real, suspending stream write produces.
 */
internal class RecordingQpackDecoderStream(
    scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined),
    private val onWrite: suspend (QpackDecoderInstruction) -> Unit = {},
) : QpackDecoderStream(scope) {
    val written = mutableListOf<QpackDecoderInstruction>()

    /** The violations it would have ended its connection with. */
    val endedWith = mutableListOf<Http3Violation>()

    override suspend fun ends(violation: Http3Violation) {
        endedWith += violation
    }

    override suspend fun write(instruction: QpackDecoderInstruction): DecoderStreamWrite {
        onWrite(instruction)
        written += instruction
        return DecoderStreamWrite.Sent
    }
}
