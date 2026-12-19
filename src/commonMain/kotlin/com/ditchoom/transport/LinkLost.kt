package com.ditchoom.transport

import com.ditchoom.outcome.LossKind

/** The link was lost for [kind], a reason a link itself can give; what a test's `MemoryLink.lose` makes. */
@InternalSocketApi
class LinkLost(
    val kind: LossKind,
) : SocketException() {
    override val message: String get() = "The link was lost: $kind"
}
