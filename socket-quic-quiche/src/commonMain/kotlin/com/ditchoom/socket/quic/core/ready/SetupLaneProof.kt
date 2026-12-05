package com.ditchoom.socket.quic.core.ready

/**
 * Proof that the code holding it runs on the setup lane, off every caller's thread. Its one maker is the lane itself
 * (`OnSetupLane`, which hands its one instance only to the blocks the lane runs), so what loads the process's native
 * stack, library or files takes one as its receiver and cannot be reached from a caller's thread: a public function's
 * body or default argument there does not compile.
 */
internal abstract class SetupLaneProof internal constructor()
