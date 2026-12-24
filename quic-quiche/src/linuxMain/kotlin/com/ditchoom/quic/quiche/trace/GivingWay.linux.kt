package com.ditchoom.quic.quiche.trace

/** As any other thread: one that lowered its priority may not raise it again without a privilege, and this one is lent by a pool. */
internal actual inline fun givingWay(work: () -> Unit) = work()
