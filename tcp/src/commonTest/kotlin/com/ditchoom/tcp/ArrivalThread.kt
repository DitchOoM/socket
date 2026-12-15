package com.ditchoom.tcp

/**
 * Whether this target's transport reads on a thread of its own (the owned loop, the ring's poller, Network.framework's queue),
 * where a receive's small frame is decoded in the pass that read it. JavaScript has one thread, and decodes where the reader does.
 */
internal expect val framesArriveOnAThreadOfTheirOwn: Boolean
