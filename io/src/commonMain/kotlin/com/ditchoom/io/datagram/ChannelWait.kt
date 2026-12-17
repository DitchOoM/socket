package com.ditchoom.io.datagram

import com.ditchoom.io.InternalIoApi

/**
 * The platform's own channel a loop's selector watches for a link (the [LinkWaits.Channel] case): on the JVM and Android a
 * `java.nio.channels.SelectableChannel`. It exists only there: on every other platform no value of it can be made, so a
 * link there names a descriptor ([LinkWaits.Readiness]) or calls back ([LinkWaits.Callbacks]) instead.
 */
@InternalIoApi
expect class ChannelWait
