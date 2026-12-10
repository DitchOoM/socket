package com.ditchoom.transport.loop.edge

import com.ditchoom.transport.loop.InternalSocketLoopApi

/**
 * The one place the Linux seat poller says it is not written: every operation of its stub ends here. Deleted with the stub
 * (epoll_create1, epoll_ctl with the token in the event data, epoll_wait timed from the deadline, an eventfd to wake).
 */
@InternalSocketLoopApi
fun epollNotWritten(): Nothing = throw NotImplementedError()
