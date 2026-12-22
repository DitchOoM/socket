package com.ditchoom.udp

import com.ditchoom.io.datagram.LinkGroupReach
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily
import kotlin.native.Platform

/** macOS asks nothing of an unsandboxed application; the other systems want the multicast entitlement and the user's local network permission. */
@OptIn(ExperimentalNativeApi::class)
internal val platformGroupReach: LinkGroupReach =
    if (Platform.osFamily == OsFamily.MACOSX) LinkGroupReach.Ready else LinkGroupReach.NeedsEntitlement
