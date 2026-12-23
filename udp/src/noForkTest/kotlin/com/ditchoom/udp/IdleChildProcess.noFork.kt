package com.ditchoom.udp

/** tvOS and watchOS have neither fork nor exec: no program starts there, so none can inherit a descriptor. */
internal actual fun startIdleChild(): IdleChild? = null
