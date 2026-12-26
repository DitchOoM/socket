package com.ditchoom.udp

import com.ditchoom.address.Host
import com.ditchoom.transport.ResolveFailure
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure

/** Raises that this name did not resolve, for [why]: the failure every dial of a name answers, on each platform. */
internal fun Host.Name.notResolved(why: ResolveFailure): Nothing =
    throw TransportException(TransportFailure.UnknownHost.ResolveFailed(this, why))
