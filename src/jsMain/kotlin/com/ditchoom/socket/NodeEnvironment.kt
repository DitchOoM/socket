package com.ditchoom.socket

/** Whether this is Node.js: a browser has no `window`-less global, no sockets and no resolver. */
val isNodeJs = nodeJs()

private fun nodeJs(): Boolean = js("global.window") == null
