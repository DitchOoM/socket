@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.SendOptions

/**
 * Whether a datagram [to] an address of one interface (its scope) asks with [options] to leave by another. Systems differ in what they make of
 * it (Linux calls it an invalid argument, as it does a broken socket; macOS sends it out of one of the two), so no link hands it to one: that
 * datagram is refused, and the link goes on.
 */
internal fun namesTwoInterfaces(
    to: PeerKey,
    options: SendOptions,
): Boolean = to.scope != 0 && options.via().fold(known = { it.value != to.scope.toLong() }, unknown = { false })
