package com.ditchoom.tcp

import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.isNodeJs
import com.ditchoom.transport.nodeModule

@OptIn(InternalSocketApi::class)
internal actual fun startIdleChild(): IdleChild? {
    if (!isNodeJs) return null
    val options = js("({stdio: 'ignore'})")
    val child = nodeModule("child_process").spawn("sleep", arrayOf("600"), options)
    // spawn reports a missing program by an `error` event, not a throw; nobody needs the answer past that.
    child.on("error") { _: dynamic -> }
    return IdleChild { child.kill("SIGKILL") }
}
