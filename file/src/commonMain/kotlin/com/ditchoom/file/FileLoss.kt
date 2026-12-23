package com.ditchoom.file

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.LossKind

/** The [LossKind]s of a stream over a file and of a file link, which carry this module's prefix (`0x000F`) above the kinds `outcome` owns. */
@ExperimentalIoApi
object FileLoss {
    /** A read of the file failed: the link cannot be read on. */
    val ReadFailed: LossKind = LossKind(0x000F_0001)

    /** The file ended earlier than it did when the stream over it was under way: somebody cut it, and the bytes behind the cut are gone. */
    val CutShort: LossKind = LossKind(0x000F_0003)

    /** A write to the file failed (the volume was full, the file closed): the link takes no more bytes. */
    val WriteFailed: LossKind = LossKind(0x000F_0002)
}
