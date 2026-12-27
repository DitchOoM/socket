package com.ditchoom.transport

import platform.posix.SOCK_CLOEXEC
import platform.posix.SOCK_DGRAM
import platform.posix.socket

/** A datagram socket to ask the routes with, or -1. No program this process starts gets it: it is never open without the flag. */
internal fun routeProbe(family: Int): Int = socket(family, SOCK_DGRAM or SOCK_CLOEXEC, 0)
